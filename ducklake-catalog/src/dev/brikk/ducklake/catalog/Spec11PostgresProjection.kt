/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.brikk.ducklake.catalog

import dev.brikk.ducklake.catalog.InlinedDataTables.PostgresStorage
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType

/** Validate native physical storage, then evolve decoded values by stable field identity. */
internal class Spec11PostgresProjection(
    private val ctx: DSLContext,
    private val source: Spec11InlineSchema,
    private val target: Spec11InlineSchema,
) {
    fun plan(table: String, ids: List<Long>): Map<Long, Spec11InlineProjection.Projection> =
        ids.distinct().associateWith { projection(table, it) }

    private fun projection(table: String, id: Long): Spec11InlineProjection.Projection {
        val destination = target.roots[id] ?: invalid("unknown requested field $id")
        supportedType(destination.type)
        val origin = source.roots[id]
        if (origin == null && id in source.byId) invalid("field identity moved between parents")
        if (origin != null) supportedType(origin.type)
        val plan = Spec11PostgresEvolution(ctx, source).plan(origin, destination)
        val field = if (origin == null) DSL.inline(null as Any?) else selectValue(origin, physical(table, origin))
        val values = Values(origin, destination, plan)
        val losslessText = Spec11InlineTypes.requiresText(destination.type)
        return Spec11InlineProjection.Projection(field, destination.type, losslessText, values::apply, values::page)
    }

    private class Values(
        private val origin: Spec11InlineSchema.Node?,
        private val destination: Spec11InlineSchema.Node,
        private val plan: Spec11PostgresEvolution.Plan,
    ) {
        fun page(raw: Any?, maximumDefaultBytes: Int): Any? = plan.applyPage(decodeOrigin(raw), maximumDefaultBytes)

        fun apply(raw: Any?, decode: Boolean): Any? {
            val value = plan.apply(decodeOrigin(raw))
            val type = destination.type
            return when {
                decode -> value
                value == null -> null
                plan.unchanged -> raw
                storage(type.type) == PostgresStorage.TEXT || Spec11InlineTypes.requiresText(type) ->
                    Spec11PostgresText().encode(value, type)
                else -> storageValue(value, type.type)
            }
        }

        private fun decodeOrigin(raw: Any?): Any? = origin?.let { Spec11InlineValues.decode(raw, it.type) }
    }

    private fun selectValue(origin: Spec11InlineSchema.Node, storage: PostgresStorage?): Field<*> {
        val raw = DSL.field(DSL.quotedName(origin.column.columnName))
        return when {
            storage == PostgresStorage.BYTES || storage == PostgresStorage.TEXT ->
                substring(raw, Spec11InlineValues.MAX_BYTES)
            Spec11InlineTypes.requiresText(origin.type) -> DSL.cast(raw, SQLDataType.VARCHAR)
            else -> raw
        }
    }

    private fun physical(table: String, origin: Spec11InlineSchema.Node): PostgresStorage? {
        val name = origin.column.columnName
        val row = physicalColumns(table, name).singleOrNull()
            ?: invalid("missing/ambiguous physical payload column $name")
        val storage = storage(origin.type.type)
        if (row.domain != null) invalid("domain-typed PostgreSQL inline storage is not supported")
        if (row.dataType != dataType(origin.type.type)) invalid("mismatched PostgreSQL physical payload type for $name")
        if (storage == PostgresStorage.TEXT && row.maximumLength != null) {
            invalid("bounded VARCHAR is not native PostgreSQL inline storage")
        }
        if (storage in MICROSECOND_STORAGE && row.datetimePrecision != 6) invalid("temporal storage precision mismatch")
        val decimal = DucklakeTypeNames.parseDecimal(origin.type.type)
        if (decimal != null && (row.precision != decimal.precision || row.scale != decimal.scale)) {
            invalid("decimal storage precision/scale mismatch")
        }
        return storage
    }

    private fun physicalColumns(table: String, column: String): List<PhysicalColumn> {
        val columns = DSL.table(DSL.sql("information_schema.columns")).`as`("p")
        fun text(name: String) = DSL.field(DSL.name("p", name), String::class.java)
        fun number(name: String) = DSL.field(DSL.name("p", name), Int::class.javaObjectType)
        return ctx.select(
            text("data_type"), number("numeric_precision"), number("numeric_scale"), number("datetime_precision"),
            number("character_maximum_length"), text("domain_name"),
        ).from(columns)
            .where(text("table_catalog").eq(DSL.field("current_database()", String::class.java)))
            .and(text("table_schema").eq(DSL.field("current_schema()", String::class.java)))
            .and(text("table_name").eq(table)).and(text("column_name").eq(column))
            .and(number("ordinal_position").ge(InlinedDataTables.FIRST_PAYLOAD_ORDINAL))
            .limit(2)
            .fetch { PhysicalColumn(it.value1(), it.value2(), it.value3(), it.value4(), it.value5(), it.value6()) }
    }

    private data class PhysicalColumn(
        val dataType: String?,
        val precision: Int?,
        val scale: Int?,
        val datetimePrecision: Int?,
        val maximumLength: Int?,
        val domain: String?,
    )

    private fun supportedType(type: InlinedTypeNode) {
        Spec11InlineTypes.validate(type)
        if (Spec11InlineTypes.isReservedName(type.name)) invalid("reserved metadata payload name")
        if (Spec11InlineTypes.hasCompositeMapKey(type)) {
            invalid("composite MAP keys have no Java equality that matches DuckDB")
        }
    }

    companion object {
        private val MICROSECOND_STORAGE = setOf(PostgresStorage.TIME, PostgresStorage.TIMETZ, PostgresStorage.INTERVAL)

        /** Bound the physical representation without changing the evolution transform's bytea/text contract. */
        fun boundedPageField(field: Field<*>, origin: Spec11InlineSchema.Node?, maximum: Int): Field<*> {
            if (origin == null) return field // Missing fields are decoded by the already-validated literal plan.
            val storage = storage(origin.type.type)
            val variable = storage == PostgresStorage.TEXT || storage == PostgresStorage.BYTES ||
                Spec11InlineTypes.requiresText(origin.type)
            return if (variable) substring(field, maximum) else field
        }

        private fun substring(field: Field<*>, maximum: Int): Field<*> =
            DSL.field("substring({0} from 1 for {1})", field, DSL.inline(maximum + 1))

        private fun storage(type: String): PostgresStorage? = InlinedDataTables.postgresStorage(type)

        /** The `information_schema.columns.data_type` PostgreSQL reports for the inline column. */
        private fun dataType(type: String): String = when {
            DucklakeTypeNames.parseDecimal(type) != null -> "numeric"
            else -> storage(type)?.dataType ?: type
        }

        private fun storageValue(value: Any, type: String): Any = when (storage(type)) {
            PostgresStorage.BYTES -> if (value is String) value.toByteArray(Charsets.UTF_8) else value
            PostgresStorage.SMALLINT -> (value as Number).toShort()
            PostgresStorage.INTEGER -> (value as Number).toInt()
            else -> value
        }

        private fun invalid(message: String): Nothing =
            throw DucklakeInvalidOperationException("Final-1.1 PostgreSQL $message")
    }
}
