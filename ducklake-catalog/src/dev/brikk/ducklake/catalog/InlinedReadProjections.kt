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
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType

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
     * column tree. When decoding, types whose native JDBC mapping loses information on text-backed
     * backends (`time` → `java.sql.Time` drops microseconds, `timetz` also its offset, `interval` → a
     * driver class) are read as text and parsed by [InlinedValues]. Absent columns use a checked
     * initial-default projection when one is supplied; unplanned missing fields (including legacy CDC)
     * read as SQL NULL.
     */
    class Projection(
        val fields: List<Field<*>>,
        val types: List<InlinedTypeNode?>,
        val transforms: List<((Any?, Boolean) -> Any?)?>,
        private val strict: Boolean = false,
    ) {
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
        if (!decode) return ColumnRead(field, null)
        val node = InlinedValues.typeTree(sourceColumn, allSourceColumns)
        return ColumnRead(textCastIfNeeded(field, node.type), node)
    }

    private fun textCastIfNeeded(field: Field<*>, type: String): Field<*> {
        val lossy = reads.dialect != SQLDialect.DUCKDB && type in TEXT_CAST_TYPES
        return if (lossy) DSL.cast(field, SQLDataType.VARCHAR) else field
    }

    /** Spec 1.1 type-evolution projections; empty unless the opt-in reader reads a 1.1 catalog. */
    fun spec11Projections(
        tableName: String, tableId: Long, snapshotId: Long, source: List<DucklakeColumn>, ids: List<Long>,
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
        return Spec11ReadCompatibility.projections(ctx, tableName, source, allTargetColumns, ids)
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
    ): Map<Long, Spec11InlineProjection.Projection> {
        if (reads.readsSpec11Catalog(reads.dsl)) return spec11Projections(tableName, tableId, snapshot, source, ids)
        val roots = source.filter { it.parentColumn == null }.map { it.columnId }.toSet()
        val missing = ids.distinct().filter { it !in roots }
        if (missing.isEmpty()) return emptyMap()
        // Fetch the requested snapshot's real defaults/types, never trust caller-supplied DTO values.
        val target = Spec11InlineSchema(columns.columnsWithParentage(tableId, snapshot, bounded = true))
        val origin = Spec11InlineSchema(source)
        val dialect = reads.dialect
        return when (dialect) {
            SQLDialect.DUCKDB -> Spec11InlineProjection(reads.dsl, origin, target).plan(tableName, missing)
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
        /** Inlined types whose native JDBC mapping loses information on text-backed backends. */
        val TEXT_CAST_TYPES: Set<String> = setOf("time", "time_ns", "timetz", "interval")
    }
}
