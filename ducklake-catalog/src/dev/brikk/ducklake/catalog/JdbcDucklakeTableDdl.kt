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
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN_TAG
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_INLINED_DATA_TABLES
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_METADATA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_INFO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SORT_INFO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE_COLUMN_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TAG
import org.jooq.Condition
import org.jooq.Field
import org.jooq.Table
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.UUID

/** Table DDL and table/column comments inside one write transaction. */
internal class JdbcDucklakeTableDdl(
    private val tx: DucklakeWriteTransaction,
    private val reads: JdbcDucklakeReadContext,
) {
    private val ctx get() = tx.dsl()
    private val metadata get() = reads.metadata

    fun createTable(schemaName: String, tableName: String, definition: TableDefinition) {
        val schemaId = tx.resolveSchemaId(schemaName)
        tx.recordChange(WriteChange.CreatedTable(schemaId, schemaName, tableName))
        tx.namespaces.requireRelationAvailable(schemaId, tableName)
        CatalogNamespaces.requireDistinctColumns(definition.columns)
        val tableId = tx.allocateCatalogId()
        val tableUuid = UUID.fromString(JdbcDucklakeCatalog.newCatalogUuid())
        val location = definition.location
        val tab = DUCKLAKE_TABLE.`as`("tab")
        ctx.insertInto(tab)
            .set(tab.TABLE_ID, tableId)
            .set(tab.TABLE_UUID, tableUuid)
            .set(tab.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
            .set(tab.SCHEMA_ID, schemaId)
            .set(tab.TABLE_NAME, tableName)
            .set(tab.PATH, location?.path ?: pathFromName(tableUuid, tableName))
            .set(tab.PATH_IS_RELATIVE, location?.isRelative ?: true)
            .execute()

        val columnChanges = JdbcDucklakeColumnChanges(tx, metadata)
        val topLevelColumnIds: MutableMap<String, Long> = linkedMapOf()
        for (column in definition.columns) {
            val columnId = columnChanges.insertColumnTree(tableId, column, OptionalLong.empty())
            topLevelColumnIds[Spec11InlineTypes.identifierKey(column.name)] = columnId
        }

        // No table stats yet: DuckDB creates them on first insert, and a zero row makes its
        // GetGlobalTableStats crash (GetValueInternal on NULL).

        val partitionSpec = definition.partitionSpec
        if (partitionSpec != null && partitionSpec.isNotEmpty()) {
            insertPartitionSpec(tableId, partitionSpec, topLevelColumnIds)
        }
        definition.dataFileFormat?.let { insertDataFileFormat(tableId, it) }

        tx.incrementSchemaVersion(tableId)
    }

    private fun insertPartitionSpec(
        tableId: Long,
        partitionSpec: List<PartitionFieldSpec>,
        topLevelColumnIds: Map<String, Long>,
    ) {
        val partinfo = DUCKLAKE_PARTITION_INFO.`as`("partinfo")
        val partcol = DUCKLAKE_PARTITION_COLUMN.`as`("partcol")
        val partitionId = tx.allocateCatalogId()

        ctx.insertInto(partinfo)
            .set(partinfo.PARTITION_ID, partitionId)
            .set(partinfo.TABLE_ID, tableId)
            .set(partinfo.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
            .execute()

        var keyIndex: Long = 0
        for (field in partitionSpec) {
            val columnId = topLevelColumnIds[Spec11InlineTypes.identifierKey(field.columnName)]
                ?: throw DucklakeEntityNotFoundException("partition column", field.columnName)
            val arity = field.arity?.let { OptionalInt.of(it) } ?: OptionalInt.empty()
            ctx.insertInto(partcol)
                .set(partcol.PARTITION_ID, partitionId)
                .set(partcol.TABLE_ID, tableId)
                .set(partcol.PARTITION_KEY_INDEX, keyIndex++)
                .set(partcol.COLUMN_ID, columnId)
                .set(partcol.TRANSFORM, field.transform.toCatalogString(arity))
                .execute()
        }
    }

    /**
     * The declared data file format, as a table-scoped setting. Unversioned (no snapshot range) like
     * upstream's set_option rows; DuckDB loads table-scoped settings into an untyped options map at
     * ATTACH, so the key is safe for DuckDB even though only this connector reads it.
     */
    private fun insertDataFileFormat(tableId: Long, dataFileFormat: String) {
        val meta = DUCKLAKE_METADATA.`as`("meta")
        ctx.insertInto(meta)
            .set(meta.KEY, TABLE_DATA_FILE_FORMAT_KEY)
            .set(meta.VALUE, CatalogFileFormat.toStored(dataFileFormat))
            .set(meta.SCOPE, TABLE_SETTING_SCOPE)
            .set(meta.SCOPE_ID, tableId)
            .execute()
    }

    fun dropTable(schemaName: String, tableName: String) {
        val schemaId = tx.resolveSchemaId(schemaName)
        val tableId = tx.resolveTableId(schemaId, tableName)

        endSnapshotTableObjects(tableId)

        // Table-scoped settings rows are unversioned, so remove them outright (table ids are never
        // reused; a leftover row would be junk, not a time-travel artifact).
        val meta = DUCKLAKE_METADATA.`as`("meta")
        metadata.execute(
            ctx,
            ctx.deleteFrom(meta)
                .where(meta.SCOPE.eq(TABLE_SETTING_SCOPE))
                .and(meta.SCOPE_ID.eq(tableId)),
        )

        // Table-level statistics are likewise unversioned ("describe the latest committed snapshot"
        // per the spec); a dropped table has no latest state, time travel never reads these rows, and
        // the spec allows them to be absent. Removing them now rather than at snapshot expiry keeps
        // dropped-table rows from dominating the stats tables under create/drop-heavy workloads, where
        // every insert's per-table stats probe would scan them until the next expiry.
        val tabstats = DUCKLAKE_TABLE_STATS.`as`("tabstats")
        metadata.execute(ctx, ctx.deleteFrom(tabstats).where(tabstats.TABLE_ID.eq(tableId)))
        val tabcolst = DUCKLAKE_TABLE_COLUMN_STATS.`as`("tabcolst")
        metadata.execute(ctx, ctx.deleteFrom(tabcolst).where(tabcolst.TABLE_ID.eq(tableId)))

        tx.incrementSchemaVersion() // dropped: upstream writes ducklake_schema_versions rows for new/altered only
        tx.recordChange(WriteChange.DroppedTable(tableId))
    }

    /**
     * End-snapshots the table row and its columns, data files, delete files and partition info, plus
     * the tags, column tags and sort spec that upstream DropTables also retires. Routed through
     * `metadata` because the Quack RPC binder rejects UPDATE on attached-metadata tables with "Can
     * only update base table".
     */
    private fun endSnapshotTableObjects(tableId: Long) {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val col = DUCKLAKE_COLUMN.`as`("col")
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val partinfo = DUCKLAKE_PARTITION_INFO.`as`("partinfo")
        val tag = DUCKLAKE_TAG.`as`("tag")
        val coltag = DUCKLAKE_COLUMN_TAG.`as`("coltag")
        val sortinfo = DUCKLAKE_SORT_INFO.`as`("sortinfo")
        endSnapshotActive(tab, tab.END_SNAPSHOT, tab.TABLE_ID.eq(tableId))
        endSnapshotActive(col, col.END_SNAPSHOT, col.TABLE_ID.eq(tableId))
        endSnapshotActive(file, file.END_SNAPSHOT, file.TABLE_ID.eq(tableId))
        val tableFiles = DSL.select(file.DATA_FILE_ID).from(file).where(file.TABLE_ID.eq(tableId))
        endSnapshotActive(delfile, delfile.END_SNAPSHOT, delfile.DATA_FILE_ID.`in`(tableFiles))
        endSnapshotActive(partinfo, partinfo.END_SNAPSHOT, partinfo.TABLE_ID.eq(tableId))
        endSnapshotActive(tag, tag.END_SNAPSHOT, tag.OBJECT_ID.eq(tableId))
        endSnapshotActive(coltag, coltag.END_SNAPSHOT, coltag.TABLE_ID.eq(tableId))
        endSnapshotActive(sortinfo, sortinfo.END_SNAPSHOT, sortinfo.TABLE_ID.eq(tableId))
    }

    /** Sets `end_snapshot` to the new snapshot on the rows of [table] matching [condition] that are still active. */
    private fun endSnapshotActive(table: Table<*>, endSnapshot: Field<Long?>, condition: Condition) {
        metadata.execute(
            ctx,
            ctx.update(table)
                .set(endSnapshot, tx.getNewSnapshotId())
                .where(condition)
                .and(endSnapshot.isNull),
        )
    }

    fun truncateTable(schemaName: String, tableName: String) {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val schemaId = tx.resolveSchemaId(schemaName)
        val tableId = tx.resolveTableId(schemaId, tableName)
        val newSnapshotId = tx.getNewSnapshotId()

        // The active data-file ids before clearing, for the conflict matrix's deleted_from_table entry.
        val clearedFileIds: Set<Long> = ctx.select(file.DATA_FILE_ID)
            .from(file)
            .where(file.TABLE_ID.eq(tableId))
            .and(activeAt(file, tx.getCurrentSnapshotId()))
            .fetchSet(file.DATA_FILE_ID)
            .filterNotNull()
            .toSet()

        // Delete files first (they reference data files), then the data files.
        val tableFiles = DSL.select(file.DATA_FILE_ID).from(file).where(file.TABLE_ID.eq(tableId))
        endSnapshotActive(delfile, delfile.END_SNAPSHOT, delfile.DATA_FILE_ID.`in`(tableFiles))
        endSnapshotActive(file, file.END_SNAPSHOT, file.TABLE_ID.eq(tableId))

        endSnapshotLiveInlinedRows(tableId, newSnapshotId, "truncate")

        // A data change, not a schema change: the schema version stays (as for DELETE/MERGE).
        tx.recordChange(WriteChange.DeletedFromTable(tableId, clearedFileIds))
    }

    /**
     * End-snapshots every live inlined row across all of a table's per-schema-version inlined tables.
     * A registered table that does not exist physically (dropped or never materialized) is skipped.
     */
    private fun endSnapshotLiveInlinedRows(tableId: Long, newSnapshotId: Long, operation: String) {
        val inlinedTables = DUCKLAKE_INLINED_DATA_TABLES.`as`("inlined")
        val schemaVersions: List<Long> = ctx.select(inlinedTables.SCHEMA_VERSION)
            .from(inlinedTables)
            .where(inlinedTables.TABLE_ID.eq(tableId))
            .fetch(inlinedTables.SCHEMA_VERSION)
            .filterNotNull()
        for (schemaVersion in schemaVersions) {
            val inlined = reads.inlinedDataTable(ctx, tableId, schemaVersion)
            if (!reads.dynamicTableExists(ctx, inlined.name)) continue
            try {
                metadata.execute(
                    ctx,
                    ctx.update(inlined.table)
                        .set(inlined.endSnapshot, newSnapshotId)
                        .where(inlined.endSnapshot.isNull),
                )
            }
            catch (e: DataAccessException) {
                reads.rethrowUnlessMissingTable(e, inlined.name, "end-snapshot inlined rows during $operation")
            }
        }
    }

    fun renameTable(tableId: Long, targetSchemaName: String, newTableName: String) {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val existing = metadata.fetchOne(
            ctx,
            ctx.selectFrom(tab)
                .where(tab.TABLE_ID.eq(tableId))
                .and(activeAt(tab, tx.getCurrentSnapshotId())),
        ) ?: throw DucklakeEntityNotFoundException("table", tableId.toString())

        val targetSchemaId = tx.resolveSchemaId(targetSchemaName)
        if (targetSchemaId != existing.get(tab.SCHEMA_ID)) {
            // Table data paths are schema-relative (schemaPath + tablePath), so re-pointing schema_id
            // would leave the data files unreachable. Upstream has no cross-schema rename either.
            throw DucklakeInvalidOperationException(
                "Renaming a table across schemas is not supported: table data paths are schema-relative")
        }
        tx.recordChange(WriteChange.CreatedTable(targetSchemaId, targetSchemaName, newTableName))
        tx.namespaces.requireRelationAvailable(targetSchemaId, newTableName)

        // Re-insert under the same table_id/uuid/path: data files and history stay put.
        endSnapshotActive(tab, tab.END_SNAPSHOT, tab.TABLE_ID.eq(tableId))
        ctx.insertInto(tab)
            .set(tab.TABLE_ID, tableId)
            .set(tab.TABLE_UUID, existing.get(tab.TABLE_UUID))
            .set(tab.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
            .set(tab.SCHEMA_ID, targetSchemaId)
            .set(tab.TABLE_NAME, newTableName)
            .set(tab.PATH, existing.get(tab.PATH))
            .set(tab.PATH_IS_RELATIVE, existing.get(tab.PATH_IS_RELATIVE))
            .execute()

        tx.incrementSchemaVersion(tableId)
        // Upstream records a renamed table as `created_table:"schema"."new_name"` (no drop, no alter;
        // ducklake_transaction.cpp GetTransactionTableChanges, LocalChangeType::RENAMED), so a concurrent
        // `CREATE TABLE schema.new_name` is detected as a name collision. altered_table is recorded as
        // well, so a concurrent INSERT that resolved the table by its old name re-plans.
        tx.recordChange(WriteChange.AlteredTable(tableId))
    }

    fun setTableComment(tableId: Long, comment: String?) {
        val tag = DUCKLAKE_TAG.`as`("tag")
        val keyField = DSL.field(DSL.quotedName("tag", "key"), String::class.java)
        endSnapshotActive(tag, tag.END_SNAPSHOT, tag.OBJECT_ID.eq(tableId).and(CatalogTagKeys.equalsExact(ctx, keyField, COMMENT_TAG_KEY)))
        if (comment != null) {
            ctx.insertInto(tag)
                .set(tag.OBJECT_ID, tableId)
                .set(tag.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
                .set(DSL.field(DSL.quotedName("key"), String::class.java), COMMENT_TAG_KEY)
                .set(tag.VALUE, comment)
                .execute()
        }
        // Any ALTER bumps schema_version upstream; DuckDB caches the catalog per schema_version, so
        // without the bump it would show the stale comment until the next DDL.
        tx.incrementSchemaVersion(tableId)
        tx.recordChange(WriteChange.AlteredTable(tableId))
    }

    fun setColumnComment(tableId: Long, columnId: Long, comment: String?) {
        val ctag = DUCKLAKE_COLUMN_TAG.`as`("ctag")
        val keyField = DSL.field(DSL.quotedName("ctag", "key"), String::class.java)
        val columnComment = ctag.TABLE_ID.eq(tableId)
            .and(ctag.COLUMN_ID.eq(columnId))
            .and(CatalogTagKeys.equalsExact(ctx, keyField, COMMENT_TAG_KEY))
        endSnapshotActive(ctag, ctag.END_SNAPSHOT, columnComment)
        if (comment != null) {
            ctx.insertInto(ctag)
                .set(ctag.TABLE_ID, tableId)
                .set(ctag.COLUMN_ID, columnId)
                .set(ctag.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
                .set(DSL.field(DSL.quotedName("key"), String::class.java), COMMENT_TAG_KEY)
                .set(ctag.VALUE, comment)
                .execute()
        }
        tx.incrementSchemaVersion(tableId)
        tx.recordChange(WriteChange.AlteredTable(tableId))
    }

    companion object {
        /** Table-scoped `ducklake_metadata` setting holding the declared data file format. */
        const val TABLE_DATA_FILE_FORMAT_KEY = "data_file_format"
        const val TABLE_SETTING_SCOPE = "table"

        /** Tag key upstream COMMENT ON writes into ducklake_tag / ducklake_column_tag. */
        const val COMMENT_TAG_KEY = "comment"
    }
}

/** What CREATE TABLE stores besides the name: columns, partitioning, storage location and file format. */
internal data class TableDefinition(
    val columns: List<TableColumnSpec>,
    val partitionSpec: List<PartitionFieldSpec>?,
    val location: TableLocationSpec?,
    val dataFileFormat: String?,
)
