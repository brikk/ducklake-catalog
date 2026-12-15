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
import org.jooq.QueryPart
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType

/** Pure read expressions: identity mapping first, strict casts only after physical validation. */
internal class Spec11InlineProjection(
    private val ctx: DSLContext,
    private val source: Spec11InlineSchema,
    private val target: Spec11InlineSchema,
) {
    data class Projection(
        val field: Field<*>,
        val type: InlinedTypeNode,
        val losslessText: Boolean,
        val transform: ((Any?, Boolean) -> Any?)? = null,
        val pageTransform: ((Any?, Int) -> Any?)? = null,
    )

    private var variable = 0

    fun plan(tableName: String, ids: List<Long>, decode: Boolean = false): Map<Long, Projection> =
        ids.distinct().associateWith { projection(tableName, it, decode) }

    private fun projection(tableName: String, id: Long, decode: Boolean): Projection {
        val destination = target.roots[id]
            ?: throw DucklakeInvalidOperationException("Unknown final-1.1 requested column $id")
        Spec11InlineTypes.validate(destination.type)
        requireUnreserved(destination)
        val origin = source.roots[id]
        if (origin != null) {
            requireUnreserved(origin)
            Spec11InlineTypes.validate(origin.type)
            requirePhysical(tableName, origin)
        }
        val evolved = evolve(origin, destination, origin?.let { DSL.field(DSL.quotedName(it.column.columnName)) })
        val field = if (decode) NativeDecodedInlineProjection(legacy = false).project(evolved, destination.type) else evolved
        val losslessText = Spec11InlineTypes.requiresText(destination.type) ||
            (decode && Spec11InlineTypes.hasCompositeMapKey(destination.type))
        val projected = if (losslessText) DSL.cast(field, SQLDataType.VARCHAR) else field
        if (ctx.render(projected).length > MAX_PROJECTION_LENGTH) {
            invalid("inline projection SQL exceeds the $MAX_PROJECTION_LENGTH-character budget")
        }
        return Projection(projected, destination.type, losslessText)
    }

    private fun requireUnreserved(node: Spec11InlineSchema.Node) {
        if (Spec11InlineTypes.isReservedName(node.column.columnName)) {
            invalid("inline payload column uses a reserved metadata name")
        }
    }

    private fun evolve(
        origin: Spec11InlineSchema.Node?,
        destination: Spec11InlineSchema.Node,
        field: Field<*>?,
    ): Field<*> {
        if (origin == null) {
            if (destination.column.columnId in source.byId) invalid("field identity moved between parents")
            return missing(destination)
        }
        val value = requireNotNull(field)
        val oldType = origin.type.type
        val newType = destination.type.type
        if (DucklakeTypeNames.isNested(oldType) || DucklakeTypeNames.isNested(newType)) {
            if (oldType != newType) invalid("container-kind conversion $oldType to $newType is not supported")
            return when (oldType) {
                "struct" -> structure(origin, destination, value)
                "list" -> list(origin, destination, value)
                else -> map(origin, destination, value)
            }
        }
        Spec11InlineTypes.requireConversion(oldType, newType)
        return if (oldType == newType) value else cast(value, destination.type)
    }

    private fun missing(destination: Spec11InlineSchema.Node): Field<*> {
        val value = Spec11InlineDefaults.value(ctx, destination)
        // The decoded projection can apply overloaded epoch/extract functions to a missing column.
        // Give a NULL default the destination type so those functions bind unambiguously.
        return cast(if (value == null) DSL.inline(null as Any?) else DSL.`val`(value), destination.type)
    }

    private fun structure(
        origin: Spec11InlineSchema.Node,
        destination: Spec11InlineSchema.Node,
        field: Field<*>,
    ): Field<*> {
        val old = origin.children.associateBy { it.column.columnId }
        val arguments = mutableListOf<QueryPart>()
        val members = destination.children.map { child ->
            val previous = old[child.column.columnId]
            val nested = previous?.let { extract(field, it.column.columnName) }
            val offset = arguments.size
            arguments.add(DSL.quotedName(child.column.columnName))
            arguments.add(evolve(previous, child, nested))
            "{$offset} := {${offset + 1}}"
        }
        val packed = DSL.field("struct_pack(${members.joinToString(", ")})", *arguments.toTypedArray())
        return cast(DSL.field("CASE WHEN {0} IS NULL THEN NULL ELSE {1} END", field, packed), destination.type)
    }

    private fun list(origin: Spec11InlineSchema.Node, destination: Spec11InlineSchema.Node, field: Field<*>): Field<*> {
        val old = origin.children.single()
        val child = destination.children.single()
        requireRole(old, child)
        val name = "_catalog_read_element_${variable++}"
        val converted = evolve(old, child, DSL.field(DSL.quotedName(name)))
        val transformed = DSL.field("list_transform({0}, lambda {1}: {2})", field, DSL.quotedName(name), converted)
        return cast(transformed, destination.type)
    }

    private fun map(origin: Spec11InlineSchema.Node, destination: Spec11InlineSchema.Node, field: Field<*>): Field<*> {
        origin.children.zip(destination.children).forEach { (a, b) -> requireRole(a, b) }
        val name = "_catalog_read_entry_${variable++}"
        val entry = DSL.field(DSL.quotedName(name))
        val key = evolve(origin.children[0], destination.children[0], extract(entry, "key"))
        val value = evolve(origin.children[1], destination.children[1], extract(entry, "value"))
        val entries = DSL.field(
            "list_transform(map_entries({0}), lambda {1}: struct_pack(key := {2}, value := {3}))",
            field, DSL.quotedName(name), key, value,
        )
        return cast(DSL.field("map_from_entries({0})", entries), destination.type)
    }

    private fun requireRole(origin: Spec11InlineSchema.Node, destination: Spec11InlineSchema.Node) {
        if (origin.column.columnId != destination.column.columnId) invalid("list/map element identity changed")
    }

    private fun requirePhysical(tableName: String, origin: Spec11InlineSchema.Node) {
        val name = origin.column.columnName
        val columns = DSL.table(DSL.sql("information_schema.columns")).`as`("payload_columns")
        fun text(column: String) = DSL.field(DSL.name("payload_columns", column), String::class.java)
        val ordinal = DSL.field(DSL.name("payload_columns", "ordinal_position"), Int::class.javaObjectType)
        val rows = ctx.select(DSL.substring(text("data_type"), 1, Spec11InlineTypes.MAX_TYPE_LENGTH + 1))
            .from(columns).where(text("table_catalog").eq(DSL.field("current_database()", String::class.java)))
            .and(text("table_schema").eq(DSL.field("current_schema()", String::class.java)))
            .and(text("table_name").eq(tableName)).and(text("column_name").eq(name))
            .and(ordinal.ge(InlinedDataTables.FIRST_PAYLOAD_ORDINAL))
            .limit(2).fetch { it.value1() }
        val physical = rows.singleOrNull()?.let(Spec11InlineTypes::parsePhysical)
        if (physical == null || !Spec11InlineTypes.samePhysical(origin.type, physical)) {
            invalid("unsupported physical payload type for column $name")
        }
    }

    private fun extract(field: Field<*>, name: String): Field<*> =
        DSL.field("struct_extract({0}, {1})", field, DSL.inline(name))

    private fun cast(field: Field<*>, type: InlinedTypeNode): Field<*> =
        DSL.field("CAST({0} AS {1})", field, DSL.sql(Spec11InlineTypes.physicalSql(type)))

    private fun invalid(detail: String): Nothing = throw DucklakeInvalidOperationException("Final-1.1 $detail")

    companion object {
        private const val MAX_PROJECTION_LENGTH = 1_048_576
    }
}
