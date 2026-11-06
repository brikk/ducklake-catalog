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

import dev.brikk.ducklake.catalog.SnapshotRange.activeAt
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_COLUMN_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_INFO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE_COLUMN_STATS
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeColumnRecord
import org.jooq.DSLContext
import java.util.OptionalLong

/** Column and nested-field DDL inside one write transaction, as versioned `ducklake_column` rows. */
internal class JdbcDucklakeColumnChanges(
    private val tx: DucklakeWriteTransaction,
    private val metadata: MetadataQuery,
) {

    fun addColumn(tableId: Long, column: TableColumnSpec) {
        tx.recordChange(WriteChange.AlteredTable(tableId))
        tx.namespaces.requireColumnAvailable(tableId, null, column.name)
        CatalogNamespaces.requireDistinctColumns(listOf(column))
        insertColumnTree(tableId, column, OptionalLong.empty())
        tx.recordColumnSchemaChange(tableId)
    }

    fun dropColumn(tableId: Long, columnId: Long) {
        val ctx = tx.dsl()
        val columns = activeColumnRows(ctx, tableId, tx.getCurrentSnapshotId())
        if (columns.none { it.columnId == columnId }) {
            throw DucklakeEntityNotFoundException("column", columnId.toString())
        }
        CatalogColumnTree(columns).requireRoot(columnId)
        // End-snapshot the column and every transitive descendant. Nested types nest arbitrarily
        // (struct<struct<...>>, list<struct<...>>, map<k, struct<...>>); a one-level cascade leaves
        // grandchildren active with a dangling parent, and upstream's loader then fails the whole catalog
        // with "Could not find parent column for column ...". Mirrors DuckLakeTableEntry::RemoveColumns.
        val subtree = collectSubtreeIds(columns, columnId)
        validateColumnCanBeDropped(tableId, columns, columnId, subtree)
        endSnapshotColumns(tableId, subtree)

        tx.recordColumnSchemaChange(tableId)
        tx.recordChange(WriteChange.AlteredTable(tableId))
    }

    fun renameColumn(tableId: Long, columnId: Long, newName: String) {
        val columns = CatalogColumnTree(activeColumnRows(tx.dsl(), tableId, tx.getCurrentSnapshotId()))
        val current = columns.column(columnId)
        if (current.parentColumn == null) {
            InlinedDataTables.requireNonSystemColumn(newName)
        }
        tx.recordChange(WriteChange.AlteredTable(tableId))
        tx.namespaces.requireColumnAvailable(tableId, current.parentColumn, newName, columnId)
        val sort = CatalogSortChanges(tx, metadata, tableId)
        if (current.parentColumn == null) sort.rename(current.columnName, newName)
        else sort.requireUnreferenced(columns.root(current).columnName)
        replaceColumnVersion(tableId, columnId, topLevelOnly = false) { next ->
            next.setColumnName(newName)
        }
        tx.recordColumnSchemaChange(tableId)
    }

    /** Top-level column only (nested fields go through [setFieldType]); everything but the type is kept. */
    fun setColumnType(tableId: Long, columnId: Long, newColumnType: String) {
        val canonicalType = DucklakeTypeNames.canonical(newColumnType)
        val previous = replaceColumnVersion(tableId, columnId, topLevelOnly = true) { next ->
            next.setColumnType(canonicalType)
        }
        invalidateStatBoundsIfComparisonClassChanged(tx.dsl(), tableId, columnId, previous.columnType, canonicalType)
        tx.recordColumnSchemaChange(tableId)
        tx.recordChange(WriteChange.AlteredTable(tableId))
    }

    fun setFieldType(tableId: Long, fieldPath: List<String>, newColumnType: String) {
        val ctx = tx.dsl()
        // The replacement keeps parent_column and defaults intact.
        val columns = activeColumnRows(ctx, tableId, tx.getCurrentSnapshotId())
        val columnId = resolveColumnIdByPath(columns, fieldPath)
        val canonicalType = DucklakeTypeNames.canonical(newColumnType)
        val previous = replaceColumnVersion(tableId, columnId, topLevelOnly = false) { next ->
            next.setColumnType(canonicalType)
        }
        invalidateStatBoundsIfComparisonClassChanged(ctx, tableId, columnId, previous.columnType, canonicalType)
        tx.recordColumnSchemaChange(tableId)
        tx.recordChange(WriteChange.AlteredTable(tableId))
    }

    fun addField(tableId: Long, parentPath: List<String>, field: TableColumnSpec) {
        val columns = activeColumnRows(tx.dsl(), tableId, tx.getCurrentSnapshotId())
        val parentId = resolveColumnIdByPath(columns, parentPath)
        val parent = columns.first { it.columnId == parentId }
        if (!parent.columnType.equals("struct", ignoreCase = true)) {
            throw DucklakeInvalidOperationException(
                "Cannot add a field to non-struct column ${parentPath.joinToString(".")} (type=${parent.columnType})",
            )
        }
        val displayName = (parentPath + field.name).joinToString(".")
        tx.recordChange(WriteChange.AlteredTable(tableId))
        tx.namespaces.requireColumnAvailable(tableId, parentId, field.name, displayName = displayName)
        CatalogNamespaces.requireDistinctColumns(listOf(field))
        DucklakeTypeNames.validate(field, displayName)
        insertColumnTree(tableId, field, OptionalLong.of(parentId))
        tx.recordColumnSchemaChange(tableId)
    }

    fun dropField(tableId: Long, fieldPath: List<String>) {
        if (fieldPath.size < 2) throw DucklakeInvalidOperationException("dropField requires a nested STRUCT field path")
        val ctx = tx.dsl()
        val columns = activeColumnRows(ctx, tableId, tx.getCurrentSnapshotId())
        val targetId = resolveColumnIdByPath(columns, fieldPath)
        val root = CatalogColumnTree(columns).requireDroppableField(targetId)
        // The field and every transitive descendant, as in dropColumn.
        val subtree = collectSubtreeIds(columns, targetId)
        requireColumnNotPartitioned(ctx, tableId, root, subtree + root.columnId)
        CatalogSortChanges(tx, metadata, tableId).requireUnreferenced(root.columnName)
        endSnapshotColumns(tableId, subtree)
        tx.recordColumnSchemaChange(tableId)
        tx.recordChange(WriteChange.AlteredTable(tableId))
    }

    /** Inserts [column] and its children into ducklake_column; returns the new column_id. */
    fun insertColumnTree(tableId: Long, column: TableColumnSpec, parentColumnId: OptionalLong): Long {
        if (!parentColumnId.isPresent) {
            // Validate the whole subtree once at the root: a type DuckDB cannot parse makes the
            // catalog unloadable for every DuckDB reader (DucklakeTypeNames).
            DucklakeTypeNames.validate(column)
        }
        val columnId = tx.allocateCatalogId()

        // `default_value = 'NULL'` (the four-char string, not SQL NULL) is upstream's "no default"
        // sentinel; `default_value_type = 'literal'` is mandatory per upstream's migration
        // (ducklake_metadata_manager.cpp backfills NULL → 'literal'). `initial_default` stays SQL NULL.
        val col = DUCKLAKE_COLUMN.`as`("col")
        tx.dsl().insertInto(col)
            .set(col.COLUMN_ID, columnId)
            .set(col.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
            .set(col.TABLE_ID, tableId)
            // Upstream stores the globally unique field id here, not a sibling ordinal.
            .set(col.COLUMN_ORDER, columnId)
            .set(col.COLUMN_NAME, column.name)
            .set(col.COLUMN_TYPE, DucklakeTypeNames.canonical(column.ducklakeType))
            .set(col.DEFAULT_VALUE, "NULL")
            .set(col.NULLS_ALLOWED, column.nullable)
            .set(col.PARENT_COLUMN, if (parentColumnId.isPresent) parentColumnId.asLong else null)
            .set(col.DEFAULT_VALUE_TYPE, "literal")
            // Upstream writes 'duckdb' on every column row it creates; the 'NULL' sentinel is a
            // literal in any dialect, so this only matches upstream's row shape.
            .set(col.DEFAULT_VALUE_DIALECT, "duckdb")
            .execute()

        for (child in column.children) {
            insertColumnTree(tableId, child, OptionalLong.of(columnId))
        }

        return columnId
    }

    private fun endSnapshotColumns(tableId: Long, columnIds: Set<Long>) {
        val col = DUCKLAKE_COLUMN.`as`("col")
        val ctx = tx.dsl()
        metadata.execute(
            ctx,
            ctx.update(col)
                .set(col.END_SNAPSHOT, tx.getNewSnapshotId())
                .where(col.TABLE_ID.eq(tableId))
                .and(col.COLUMN_ID.`in`(columnIds))
                .and(col.END_SNAPSHOT.isNull),
        )
    }

    private fun validateColumnCanBeDropped(
        tableId: Long,
        columns: List<DucklakeColumn>,
        columnId: Long,
        subtree: Set<Long>,
    ) {
        val column = columns.first { it.columnId == columnId }
        if (column.parentColumn == null && columns.count { it.parentColumn == null } == 1) {
            throw DucklakeInvalidOperationException(
                "Cannot drop column '${column.columnName}': table only has one column remaining",
            )
        }
        requireColumnNotPartitioned(tx.dsl(), tableId, column, subtree)
        CatalogSortChanges(tx, metadata, tableId).requireUnreferenced(column.columnName)
    }

    private fun requireColumnNotPartitioned(
        ctx: DSLContext,
        tableId: Long,
        column: DucklakeColumn,
        subtree: Set<Long>,
    ) {
        val partinfo = DUCKLAKE_PARTITION_INFO.`as`("partinfo")
        val partcol = DUCKLAKE_PARTITION_COLUMN.`as`("partcol")
        val match = metadata.fetchOne(
            ctx,
            ctx.selectOne().from(partinfo)
                .innerJoin(partcol)
                .on(partinfo.PARTITION_ID.eq(partcol.PARTITION_ID))
                .and(partinfo.TABLE_ID.eq(partcol.TABLE_ID))
                .where(partinfo.TABLE_ID.eq(tableId))
                .and(activeAt(partinfo, tx.getCurrentSnapshotId()))
                .and(partcol.COLUMN_ID.`in`(subtree))
                .limit(1),
        )
        if (match != null) {
            throw DucklakeInvalidOperationException(
                "Cannot drop column '${column.columnName}': the table is partitioned by this column",
            )
        }
    }

    /**
     * Versioned-row replacement for one `ducklake_column` row: end-snapshots the row active at the
     * transaction's base snapshot and inserts a copy that begins at the new snapshot with [mutate]
     * applied. Every other column is carried over verbatim, in particular `initial_default`,
     * `default_value`, `default_value_type`, `default_value_dialect` and `parent_column`. Upstream
     * does the same (`DuckLakeTableEntry` alter paths re-emit the full column info); dropping the
     * defaults would change what readers substitute for the column in files written before an
     * `ADD COLUMN ... DEFAULT x` (`initial_default`) and what DuckDB fills on INSERT (`default_value`).
     *
     * @param topLevelOnly when true, only a root column (`parent_column IS NULL`) matches; nested
     *   fields are addressed by path via [setFieldType] / [dropField].
     */
    private fun replaceColumnVersion(
        tableId: Long,
        columnId: Long,
        topLevelOnly: Boolean,
        mutate: (DucklakeColumnRecord) -> Unit,
    ): DucklakeColumnRecord {
        val col = DUCKLAKE_COLUMN.`as`("col")
        val ctx = tx.dsl()
        var query = ctx.selectFrom(col)
            .where(col.TABLE_ID.eq(tableId))
            .and(col.COLUMN_ID.eq(columnId))
            .and(activeAt(col, tx.getCurrentSnapshotId()))
        if (topLevelOnly) {
            query = query.and(col.PARENT_COLUMN.isNull)
        }
        val existing: DucklakeColumnRecord = query.fetchOne()
            ?: throw DucklakeEntityNotFoundException("column", columnId.toString())

        metadata.execute(
            ctx,
            ctx.update(col)
                .set(col.END_SNAPSHOT, tx.getNewSnapshotId())
                .where(col.TABLE_ID.eq(tableId))
                .and(col.COLUMN_ID.eq(columnId))
                .and(col.END_SNAPSHOT.isNull),
        )

        val next = DucklakeColumnRecord()
        next.from(existing)
        next.setBeginSnapshot(tx.getNewSnapshotId())
        next.setEndSnapshot(null)
        mutate(next)
        ctx.insertInto(col).set(next).execute()
        return existing
    }

    /**
     * On an `ALTER COLUMN ... TYPE` that changes a column's comparison class
     * ([DucklakeStatTypes.comparisonClass]: numeric / temporal / boolean / text / uncomparable),
     * NULLs the per-file (`ducklake_file_column_stats`) and global (`ducklake_table_column_stats`)
     * `min_value`/`max_value` for that column.
     *
     * DuckLake only permits widening promotions, but "widen to VARCHAR" is one of them: numeric bounds
     * like `min="5"`, `max="100"` would then compare lexically (`"5" > "100"`), so `col = '7'` would be
     * wrongly pruned. Unknown bounds make pruning retain the file, which is always safe. Numeric
     * widenings (`INT`→`BIGINT`, `DECIMAL(10,2)`→`DECIMAL(20,4)`, `FLOAT`→`DOUBLE`) stay numeric on both
     * sides, so their bounds stay valid and are kept, as in upstream DuckLake.
     *
     * The update mutates committed stats rows in place: time travel to a pre-ALTER snapshot then finds
     * NULL bounds and retains the file, which is correct but less selective.
     */
    private fun invalidateStatBoundsIfComparisonClassChanged(
        ctx: DSLContext,
        tableId: Long,
        columnId: Long,
        oldColumnType: String?,
        newColumnType: String,
    ) {
        if (DucklakeStatTypes.comparisonClass(oldColumnType) == DucklakeStatTypes.comparisonClass(newColumnType)) {
            return
        }
        val fcs = DUCKLAKE_FILE_COLUMN_STATS.`as`("fcs")
        metadata.execute(
            ctx,
            ctx.update(fcs)
                .set(fcs.MIN_VALUE, null as String?)
                .set(fcs.MAX_VALUE, null as String?)
                .where(fcs.TABLE_ID.eq(tableId))
                .and(fcs.COLUMN_ID.eq(columnId)),
        )
        val tcs = DUCKLAKE_TABLE_COLUMN_STATS.`as`("tcs")
        metadata.execute(
            ctx,
            ctx.update(tcs)
                .set(tcs.MIN_VALUE, null as String?)
                .set(tcs.MAX_VALUE, null as String?)
                .where(tcs.TABLE_ID.eq(tableId))
                .and(tcs.COLUMN_ID.eq(columnId)),
        )
    }

    /** [rootId] plus every transitive descendant via `parent_column`. */
    private fun collectSubtreeIds(columns: List<DucklakeColumn>, rootId: Long): Set<Long> {
        val byParent: Map<Long, List<DucklakeColumn>> = columns
            .filter { it.parentColumn != null }
            .groupBy { it.parentColumn!! }
        val result: MutableSet<Long> = linkedSetOf()
        val stack: ArrayDeque<Long> = ArrayDeque()
        stack.addLast(rootId)
        while (stack.isNotEmpty()) {
            val id = stack.removeLast()
            if (result.add(id)) {
                byParent[id]?.forEach { stack.addLast(it.columnId) }
            }
        }
        return result
    }

    companion object {
        /** Active `ducklake_column` rows for a table at [snapshotId], flat (children keep parent_column). */
        fun activeColumnRows(ctx: DSLContext, tableId: Long, snapshotId: Long): List<DucklakeColumn> {
            val col = DUCKLAKE_COLUMN.`as`("col")
            return ctx.selectFrom(col)
                .where(col.TABLE_ID.eq(tableId))
                .and(activeAt(col, snapshotId))
                .orderBy(col.COLUMN_ORDER, col.COLUMN_ID)
                .fetch { toDucklakeColumn(it) }
        }

        /**
         * Walks a dotted field [path] (top-level column name first, then nested field names) through the
         * `parent_column` links of [columns] and returns the leaf's column_id. Throws if any step misses.
         */
        fun resolveColumnIdByPath(columns: List<DucklakeColumn>, path: List<String>): Long {
            if (path.isEmpty()) {
                throw DucklakeInvalidOperationException("Empty field path")
            }
            var parentId: Long? = null
            var currentId: Long? = null
            for (name in path) {
                val match = CatalogNamespaces.findColumn(columns, parentId, name)
                    ?: throw DucklakeEntityNotFoundException("field", "${path.joinToString(".")} (no '$name')")
                currentId = match.columnId
                parentId = match.columnId
            }
            return currentId!!
        }
    }
}
