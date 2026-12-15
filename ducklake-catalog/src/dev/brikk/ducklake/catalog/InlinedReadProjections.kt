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

import org.jooq.Field
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.util.Locale

/**
 * How each requested column is read from an inlined-data table written under an older schema version:
 * the SQL expression, the type tree used to decode it, and an optional value transform for evolved
 * or missing columns.
 */
internal class InlinedReadProjections(
    private val reads: JdbcDucklakeReadContext,
    private val columns: JdbcDucklakeColumnReads,
) {
    /**
     * The per-column projection for an inlined read, resolved against the source schema version's
     * column tree. Top-level `time` / `time_ns` / `timetz` columns are projected as `VARCHAR` text
     * in both raw and decoded legacy reads so JDBC drivers never lose subseconds through
     * `java.sql.Time` or expose packed `timetz` encodings; when decoding, `interval` is also read
     * as text on non-DuckDB backends. Decoded native timestamps use calendar-independent projections,
     * and composite MAP keys bypass JDBC's Java-equality maps. Absent columns use a checked
     * initial-default projection when supplied; unplanned missing fields (including legacy CDC) read as SQL NULL.
     */
    class Projection(
        val fields: List<Field<*>>,
        val types: List<InlinedTypeNode?>,
        val transforms: List<((Any?, Boolean) -> Any?)?>,
        private val strict: Boolean = false,
    ) {
        fun changeRow(row: Record, decode: Boolean): DucklakeInlinedChangeRow =
            DucklakeInlinedChangeRow(
                orZero(row.get(0, Long::class.java)),
                orZero(row.get(1, Long::class.java)),
                // Boxed so SQL NULL does not look like deletion at snapshot zero.
                row.get(2, Long::class.javaObjectType),
                fields.indices.map { value(it, row.get(InlinedDataTables.METADATA_COLUMN_COUNT + it), decode) },
            )

        fun value(index: Int, raw: Any?, decode: Boolean): Any? {
            val transform = transforms[index]
            if (transform != null) return transform(raw, decode)
            val type = types[index] ?: return raw
            // Raw final-1.1 temporal text still passes value validation: no edge-value bypass.
            val value = if (strict) InlinedValues.decodeStrict(raw, type) else InlinedValues.decode(raw, type)
            return if (decode) value else raw
        }
    }

    fun projection(
        allSourceColumns: List<DucklakeColumn>,
        columnIds: List<Long>,
        decode: Boolean,
        readProjections: Map<Long, Spec11InlineProjection.Projection>,
    ): Projection {
        val sourceColumnsById = allSourceColumns.filter { it.parentColumn == null }.associateBy { it.columnId }
        val columnReads = columnIds.map { id ->
            columnRead(readProjections[id], sourceColumnsById[id], allSourceColumns, decode)
        }
        return Projection(
            columnReads.mapIndexed { index, read -> read.field.`as`("c$index") },
            columnReads.map { it.type },
            columnIds.map { readProjections[it]?.transform },
            reads.strictReads,
        )
    }

    private class ColumnRead(val field: Field<*>, val type: InlinedTypeNode?)

    private fun columnRead(
        evolved: Spec11InlineProjection.Projection?,
        sourceColumn: DucklakeColumn?,
        allSourceColumns: List<DucklakeColumn>,
        decode: Boolean,
    ): ColumnRead = when {
        evolved != null -> ColumnRead(evolved.field, if (decode || evolved.losslessText) evolved.type else null)
        sourceColumn == null -> ColumnRead(DSL.inline(null as Any?), null)
        else -> sourceColumnRead(sourceColumn, allSourceColumns, decode)
    }

    private fun sourceColumnRead(
        sourceColumn: DucklakeColumn,
        allSourceColumns: List<DucklakeColumn>,
        decode: Boolean,
    ): ColumnRead {
        val field = DSL.field(DSL.quotedName(sourceColumn.columnName))
        val type = sourceColumn.columnType.trim().lowercase(Locale.ROOT)
        if (!decode) return ColumnRead(textCastIfNeeded(field, type, decode = false), null)
        val node = InlinedValues.typeTree(sourceColumn, allSourceColumns)
        val physical = textCastIfNeeded(field, node.type, decode = true)
        val projected = if (reads.dialect == SQLDialect.DUCKDB) {
            NativeDecodedInlineProjection(legacy = true).project(physical, node)
        } else {
            physical
        }
        return ColumnRead(projected, node)
    }

    private fun textCastIfNeeded(field: Field<*>, type: String, decode: Boolean): Field<*> = when {
        type in TIME_TEXT_TYPES -> DSL.cast(field, SQLDataType.VARCHAR)
        decode && type == "interval" && reads.dialect != SQLDialect.DUCKDB -> DSL.cast(field, SQLDataType.VARCHAR)
        else -> field
    }

    /** Spec 1.1 type-evolution projections; empty unless the opt-in reader reads a 1.1 catalog. */
    fun spec11Projections(
        tableName: String, tableId: Long, snapshotId: Long, source: List<DucklakeColumn>, ids: List<Long>,
        decode: Boolean,
    ): Map<Long, Spec11InlineProjection.Projection> {
        val ctx = reads.dsl
        if (!reads.readsSpec11Catalog(ctx)) return emptyMap()
        val allTargetColumns = columns.columnsWithParentage(tableId, snapshotId)
        if (reads.spec11ReadRoute == Spec11ReadRoute.POSTGRES) {
            val origin = Spec11InlineSchema(source)
            return Spec11PostgresProjection(ctx, origin, Spec11InlineSchema(allTargetColumns)).plan(tableName, ids)
        }
        if (reads.spec11ReadRoute == Spec11ReadRoute.MYSQL) {
            val origin = Spec11InlineSchema(source)
            return Spec11MySqlProjection(ctx, origin, Spec11InlineSchema(allTargetColumns)).plan(tableName, ids)
        }
        return Spec11ReadCompatibility.projections(ctx, tableName, source, allTargetColumns, ids, decode)
    }

    fun requireMySqlPayloadTypes(tableId: Long, snapshot: Long, ids: List<Long>) {
        if (reads.spec11ReadRoute == Spec11ReadRoute.MYSQL && reads.readsSpec11Catalog(reads.dsl)) {
            val target = Spec11InlineSchema(columns.columnsWithParentage(tableId, snapshot))
            Spec11MySqlProjection.requireTargetTypes(target, ids)
        }
    }

    /** Only ordinary legacy reads fill missing roots; legacy CDC deliberately keeps NULL-fill. */
    fun ordinaryProjections(
        tableName: String, tableId: Long, snapshot: Long, source: List<DucklakeColumn>, ids: List<Long>,
        decode: Boolean,
    ): Map<Long, Spec11InlineProjection.Projection> {
        if (reads.readsSpec11Catalog(reads.dsl)) return spec11Projections(tableName, tableId, snapshot, source, ids, decode)
        val roots = source.filter { it.parentColumn == null }.map { it.columnId }.toSet()
        val missing = ids.distinct().filter { it !in roots }
        if (missing.isEmpty()) return emptyMap()
        // Fetch the requested snapshot's real defaults/types, never trust caller-supplied DTO values.
        val target = Spec11InlineSchema(columns.columnsWithParentage(tableId, snapshot, bounded = true))
        val origin = Spec11InlineSchema(source)
        val dialect = reads.dialect
        return when (dialect) {
            SQLDialect.DUCKDB -> Spec11InlineProjection(reads.dsl, origin, target).plan(tableName, missing, decode)
            SQLDialect.POSTGRES -> Spec11PostgresProjection(reads.dsl, origin, target).plan(tableName, missing)
            else -> {
                val backend = if (dialect == SQLDialect.MYSQL) "MySQL" else dialect.name
                throw DucklakeInvalidOperationException(
                    "Legacy missing-column defaults are not supported on $backend catalogs",
                )
            }
        }
    }

    private companion object {
        /** Top-level time types whose native JDBC mappings lose subseconds, offsets or text form. */
        val TIME_TEXT_TYPES: Set<String> = setOf("time", "time_ns", "timetz")
    }
}

/**
 * Project timestamp leaves before JDBC/ICU can reinterpret them using a session or JVM calendar.
 * Legacy keeps surrounding containers native so other leaves (including VARIANT) retain their values.
 */
internal class NativeDecodedInlineProjection(private val legacy: Boolean) {
    private var variable = 0

    fun project(field: Field<*>, node: InlinedTypeNode): Field<*> = when {
        node.type in DucklakeTypeNames.ZONED_TIMESTAMP_UNITS -> utcTimestamp(field, node.type)
        legacy && node.type in DucklakeTypeNames.LOCAL_TIMESTAMP_UNITS -> DSL.cast(field, SQLDataType.VARCHAR)
        !needsProjection(node) -> field
        node.type == "struct" -> structure(field, node)
        node.type == "list" -> transform(field) { element -> project(element, node.children.single()) }
        node.type == "map" -> map(field, node)
        else -> field
    }

    private fun needsProjection(node: InlinedTypeNode): Boolean =
        node.type in DucklakeTypeNames.ZONED_TIMESTAMP_UNITS ||
            (legacy && (node.type in DucklakeTypeNames.LOCAL_TIMESTAMP_UNITS || needsMapEntries(node))) ||
            node.children.any(::needsProjection)

    private fun needsMapEntries(node: InlinedTypeNode): Boolean =
        node.type == "map" && DucklakeTypeNames.isNested(node.children[0].type)

    private fun utcTimestamp(field: Field<*>, type: String): Field<*> {
        // A zoned VARCHAR cast uses ICU's calendar. Rebuild an unzoned UTC timestamp from exact ticks
        // before rendering; plain TIMESTAMP(_NS) formatting is independent of ICU. Epoch extraction
        // returns NULL for infinities, whose unchanged text the decoder rejects explicitly.
        val utc = if (type == "timestamptz_ns") {
            DSL.field("make_timestamp_ns(epoch_ns({0}))", field)
        } else {
            DSL.field("make_timestamp(epoch_us({0}))", field)
        }
        return DSL.field(
            "coalesce({0} || '+00', {1})",
            DSL.cast(utc, SQLDataType.VARCHAR), DSL.cast(field, SQLDataType.VARCHAR),
        )
    }

    private fun structure(field: Field<*>, node: InlinedTypeNode): Field<*> {
        val updates = node.children.filter(::needsProjection).map { child ->
            val value = project(extract(field, child.name), child)
            DSL.field("{0} := {1}", DSL.quotedName(child.name), value)
        }
        val updated = DSL.field("struct_update({0}, {1})", field, DSL.list(updates))
        // struct_update otherwise turns a NULL struct into a struct of NULLs.
        return DSL.field("CASE WHEN {0} IS NULL THEN NULL ELSE {1} END", field, updated)
    }

    private fun map(field: Field<*>, node: InlinedTypeNode): Field<*> {
        val entries = transform(DSL.field("map_entries({0})", field)) { entry ->
            val key = project(extract(entry, "key"), node.children[0])
            val value = project(extract(entry, "value"), node.children[1])
            DSL.field("struct_pack(key := {0}, value := {1})", key, value)
        }
        // JDBC may fold two order-distinct MAP keys into one before the decoder sees them.
        return if (legacy && needsMapEntries(node)) entries else DSL.field("map_from_entries({0})", entries)
    }

    private fun transform(field: Field<*>, body: (Field<*>) -> Field<*>): Field<*> {
        val name = DSL.quotedName("_catalog_timestamp_${variable++}")
        return DSL.field("list_transform({0}, lambda {1}: {2})", field, name, body(DSL.field(name)))
    }

    private fun extract(field: Field<*>, name: String): Field<*> =
        DSL.field("struct_extract({0}, {1})", field, DSL.inline(name))
}
