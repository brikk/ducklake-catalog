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

import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL

/** Lossless scalar forms actually emitted by the maintained native MySQL backend. */
internal class Spec11MySqlProjection(
    private val ctx: DSLContext,
    private val source: Spec11InlineSchema,
    private val target: Spec11InlineSchema,
) {
    fun plan(table: String, ids: List<Long>): Map<Long, Spec11InlineProjection.Projection> =
        ids.distinct().associateWith { projection(table, it) }

    private fun projection(table: String, id: Long): Spec11InlineProjection.Projection {
        val destination = target.roots[id] ?: invalid("unknown requested field $id")
        supported(destination.type)
        val origin = source.roots[id] ?: invalid(MISSING_COLUMN)
        supported(origin.type)
        if (origin.type.type != destination.type.type || origin.column.columnName != destination.column.columnName) {
            invalid("scalar schema evolution (type or name change) is not supported on MySQL")
        }
        val storage = physical(table, origin)
        val values = Values(origin, storage)
        val losslessText = Spec11InlineTypes.requiresText(destination.type)
        return Spec11InlineProjection.Projection(select(origin, storage), destination.type, losslessText, values::apply)
    }

    private class Values(private val origin: Spec11InlineSchema.Node, private val storage: String) {
        fun apply(raw: Any?, decoded: Boolean): Any? {
            val physical = if (storage == "text") Spec11InlineValues.decode(raw, UTF8_TEXT) else raw
            if (origin.type.type == "boolean" && physical != null && physical !in listOf(0L, 1L)) {
                throw DucklakeCatalogCorruptionException("MySQL inline boolean outside 0/1 domain")
            }
            val value = Spec11InlineValues.decode(physical, origin.type)
            if (nonFinite(value)) invalid("non-finite floating inline storage is not supported")
            // The select casts FLOAT to DOUBLE, so the raw cell is not the stored float32.
            return when {
                decoded || origin.type.type == "float32" -> value
                // DATETIME(6) adds zero fraction digits; validate first, then preserve TIMESTAMP_S's raw text.
                origin.type.type == "timestamp_s" && value != null -> Spec11PostgresText().encode(value, origin.type)
                else -> physical
            }
        }
    }

    private fun select(origin: Spec11InlineSchema.Node, storage: String): Field<*> {
        val field = DSL.field(DSL.quotedName(origin.column.columnName))
        val type = origin.type.type
        return when {
            storage in BYTE_STORAGE -> DSL.field(
                "substring(cast({0} as binary),1,{1})", field, DSL.inline(Spec11InlineValues.MAX_BYTES + 1),
            )
            type == "boolean" -> DSL.field("cast({0} as signed)", Long::class.javaObjectType, field)
            type == "float32" -> DSL.field("cast({0} as double)", Double::class.javaObjectType, field)
            type in CHAR_CAST_TYPES -> DSL.field("cast({0} as char)", String::class.java, field)
            else -> field
        }
    }

    private fun physical(table: String, origin: Spec11InlineSchema.Node): String {
        val name = origin.column.columnName
        val row = ctx.fetch(
            "SELECT column_type,character_set_name,datetime_precision FROM information_schema.columns " +
                "WHERE table_schema=binary database() AND binary table_name=binary ? AND binary column_name=binary ? " +
                "AND ordinal_position>=${InlinedDataTables.FIRST_PAYLOAD_ORDINAL} LIMIT 2",
            table, name,
        ).singleOrNull() ?: invalid("missing/ambiguous physical payload column")
        val expected = storage(origin.type.type)
        val actual = row.get(0, String::class.java)
        val precision = row.get(2, Int::class.javaObjectType)
        val microsecondStorage = expected == "datetime" && actual == "datetime(6)" && precision == 6
        if (actual != expected && !microsecondStorage) {
            invalid("physical payload mismatch for $name: expected $expected")
        }
        if (expected == "text" && row.get(1, String::class.java) != "utf8mb4") invalid("inline text requires utf8mb4")
        if (expected == "datetime" && !microsecondStorage && precision != 0) {
            invalid("TIMESTAMP_S storage precision mismatch")
        }
        return expected
    }

    companion object {
        private const val MISSING_COLUMN = "missing-column/schema evolution is not supported on MySQL"
        private val UTF8_TEXT = InlinedTypeNode("varchar", "utf8")
        private val BYTE_STORAGE = setOf("text", "blob")
        private val CHAR_CAST_TYPES = setOf("date", "timestamp_s")

        /** `information_schema.columns.column_type` of each type the native writer stores losslessly. */
        private val STORAGE: Map<String, String> = mapOf(
            "boolean" to "tinyint(1)", "int8" to "tinyint", "int16" to "smallint", "int32" to "int",
            "int64" to "bigint", "uint8" to "tinyint unsigned", "uint16" to "smallint unsigned",
            "uint32" to "int unsigned", "uint64" to "bigint unsigned", "float32" to "float", "float64" to "double",
            "blob" to "blob", "date" to "date", "timestamp_s" to "datetime",
        ) + setOf("varchar", "uuid", "uint128", "time", "time_ns", "timetz", "interval", "null", "timestamptz_ns")
            .associateWith { "text" }

        fun boundedPageField(field: Field<*>, origin: Spec11InlineSchema.Node?, maximum: Int): Field<*> {
            val type = origin?.type?.type ?: invalid(MISSING_COLUMN)
            val variable = storage(type) in BYTE_STORAGE || type in CHAR_CAST_TYPES
            return if (variable) DSL.field("substring({0},1,{1})", field, DSL.inline(maximum + 1)) else field
        }

        fun requireTargetTypes(target: Spec11InlineSchema, ids: List<Long>) {
            ids.distinct().forEach { supported(target.roots[it]?.type ?: invalid("unknown requested field $it")) }
        }

        private fun supported(type: InlinedTypeNode) {
            Spec11InlineTypes.validate(type)
            if (type.type !in STORAGE && !type.type.startsWith("decimal")) {
                invalid("inline type ${type.type} has no lossless native MySQL storage")
            }
            if (Spec11InlineTypes.isReservedName(type.name)) invalid("reserved metadata payload name")
        }

        private fun nonFinite(value: Any?): Boolean = when (value) {
            is Float -> !value.isFinite()
            is Double -> !value.isFinite()
            else -> false
        }

        private fun storage(type: String): String =
            if (type.startsWith("decimal")) type.replace(" ", "") else STORAGE[type] ?: type

        private fun invalid(message: String): Nothing =
            throw DucklakeInvalidOperationException("Final-1.1 MySQL $message")
    }
}
