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

/**
 * Root-schema metadata for query planning, read in pages bounded in SQL. Every call must run inside
 * the owning catalog's readSession with final-1.1 reads enabled. Drain each scope within that same
 * session, with the caller enforcing total budgets on work, nodes, paths and bytes. An empty page
 * means the end; a partial column, name-mapping or partition-spec page does not prove that the tree
 * is complete or valid. This interface provides no writes, cleanup, file lease or scan capability.
 */
interface DucklakePlanningMetadata {
    fun listSchemasPage(snapshotId: Long, afterSchemaId: Long?, limit: Int): List<DucklakeSchema>
    fun listTablesPage(schemaId: Long, snapshotId: Long, afterTableId: Long?, limit: Int): List<DucklakeTable>
    fun getColumnsPage(tableId: Long, snapshotId: Long, afterColumnId: Long?, limit: Int): List<DucklakeColumn>
    fun getPartitionFieldsPage(
        tableId: Long,
        snapshotId: Long,
        after: DucklakePartitionFieldCursor?,
        limit: Int,
    ): List<DucklakePartitionFieldPageEntry>

    /**
     * SQL-bounded keyset page of partition fields for [tableId] matching [partitionIds], regardless
     * of snapshot liveness (active and retired specs are both returned; no active-at snapshot
     * filter). Ordered ascending by `(partitionId, partitionKeyIndex)` strictly after [after], with
     * at most [limit] (`1..1024`) rows and at most `1024` input IDs per call. Missing IDs and IDs
     * belonging to other tables produce no rows.
     */
    fun getPartitionFieldsByIdsPage(
        tableId: Long,
        partitionIds: Collection<Long>,
        after: DucklakePartitionFieldCursor?,
        limit: Int,
    ): List<DucklakePartitionFieldPageEntry> =
        throw UnsupportedOperationException("getPartitionFieldsByIdsPage is not implemented")

    fun getFilePartitionValuesPage(
        tableId: Long,
        snapshotId: Long,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue>

    /**
     * SQL-bounded keyset page of file partition values for [tableId] matching [dataFileIds],
     * regardless of snapshot liveness (active and retired data files are both returned; no
     * active-at snapshot filter). Each returned [DucklakeFilePartitionValue] carries its backing
     * file's [DucklakeFilePartitionValue.partitionId] (spec identity). Ordered ascending by
     * `(dataFileId, partitionKeyIndex)` strictly after [after], with at most [limit] (`1..1024`)
     * rows and at most `1024` input IDs per call. Missing IDs, unpartitioned files, and IDs
     * belonging to other tables produce no rows.
     */
    fun getFilePartitionValuesByFileIdsPage(
        tableId: Long,
        dataFileIds: Collection<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue> =
        throw UnsupportedOperationException("getFilePartitionValuesByFileIdsPage is not implemented")

    /** Immutable mapping rows by registry column_id, not target field ID; preserve unknown flags. */
    fun getNameMappingPage(mappingId: Long, afterMappingColumnId: Long?, limit: Int): List<DucklakeNameMappingRow>

    /**
     * SQL-bounded keyset page of registered column-mapping headers (`ducklake_column_mapping`)
     * matching [mappingIds], regardless of data-file snapshot liveness (mappings referenced by
     * active and retired data files are both returned). Ordered ascending by `mappingId` strictly
     * after [afterMappingId], with at most [limit] (`1..1024`) rows and at most `1024` input IDs
     * per call. Missing IDs produce no rows; registered empty mappings still appear here so callers
     * can distinguish presence from absence. Preserves the raw stored `type` string.
     */
    fun getColumnMappingsByIdsPage(
        mappingIds: Collection<Long>,
        afterMappingId: Long?,
        limit: Int,
    ): List<DucklakeColumnMapping> =
        throw UnsupportedOperationException("getColumnMappingsByIdsPage is not implemented")

    /**
     * SQL-bounded keyset page of name-mapping rows (`ducklake_name_mapping`) matching [mappingIds],
     * regardless of data-file snapshot liveness (mappings referenced by active and retired data
     * files are both returned). Ordered ascending by `(mappingId, mappingColumnId)` strictly after
     * [after], with at most [limit] (`1..1024`) rows and at most `1024` input IDs per call.
     * Preserves registry `column_id`, `parent_column`, and raw `is_partition` flags. Missing IDs
     * and empty mappings produce no rows; pair with [getColumnMappingsByIdsPage] to distinguish a
     * present empty mapping from a missing ID.
     */
    fun getNameMappingsByIdsPage(
        mappingIds: Collection<Long>,
        after: DucklakeNameMappingCursor?,
        limit: Int,
    ): List<DucklakeNameMappingPageEntry> =
        throw UnsupportedOperationException("getNameMappingsByIdsPage is not implemented")

    /**
     * Registry versions including absent physical tables (hasLiveRows=false), so a page never hides
     * its seek position.
     */
    fun getInlineVersionsPage(
        tableId: Long,
        snapshotId: Long,
        afterSchemaVersion: Long?,
        limit: Int,
    ): List<DucklakeInlinedDataInfo>

    /**
     * Table versions for [tableId] whose non-empty `[beginSnapshot, endSnapshot)` lifetime overlaps
     * inclusive `[fromSnapshot, toSnapshot]`, ordered ascending by `beginSnapshot`.
     * [toSnapshot] must not exceed the owned session's head snapshot, and may refer to an expired
     * snapshot gap below head.
     */
    fun listTableVersionsPage(
        tableId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        afterBeginSnapshot: Long?,
        limit: Int,
    ): List<DucklakeTable> = throw UnsupportedOperationException("listTableVersionsPage is not implemented")

    /**
     * Schema versions for the logical schema identified by any version [schemaId] (resolved via its
     * stable `schemaUuid`, returning each version's stored `schemaId`) whose non-empty
     * `[beginSnapshot, endSnapshot)` lifetime overlaps inclusive `[fromSnapshot, toSnapshot]`,
     * ordered ascending by `beginSnapshot`.
     * [toSnapshot] must not exceed the owned session's head snapshot, and may refer to an expired
     * snapshot gap below head.
     */
    fun listSchemaVersionsPage(
        schemaId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        afterBeginSnapshot: Long?,
        limit: Int,
    ): List<DucklakeSchema> = throw UnsupportedOperationException("listSchemaVersionsPage is not implemented")

    /**
     * Column versions for [tableId] (including nested child rows, preserving `parentColumn` and
     * stored `columnType`) whose non-empty `[beginSnapshot, endSnapshot)` lifetime overlaps
     * inclusive `[fromSnapshot, toSnapshot]`, ordered ascending by `(beginSnapshot, columnId)`.
     * [toSnapshot] must not exceed the owned session's head snapshot, and may refer to an expired
     * snapshot gap below head.
     */
    fun listColumnVersionsPage(
        tableId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        after: DucklakeColumnVersionCursor?,
        limit: Int,
    ): List<DucklakeColumn> = throw UnsupportedOperationException("listColumnVersionsPage is not implemented")

    /**
     * Metadata-only registrations from `ducklake_inlined_data_tables` for [tableId] with
     * `schema_version <=` the schema version of [snapshotId], ordered ascending by `schema_version`
     * strictly after [afterSchemaVersion], without probing physical inline tables or row liveness.
     * Includes registrations across table renames and expired snapshots; resolve column-tree
     * snapshots separately via [DucklakeCatalog.resolveSchemaVersionSnapshot].
     */
    fun listInlinedDataTableRegistrationsPage(
        tableId: Long,
        snapshotId: Long,
        afterSchemaVersion: Long?,
        limit: Int,
    ): List<DucklakeInlinedDataTableRegistration>
}

@JvmRecord
data class DucklakeColumnVersionCursor(val beginSnapshot: Long, val columnId: Long)

@JvmRecord
data class DucklakePartitionFieldCursor(val partitionId: Long, val partitionKeyIndex: Int)

@JvmRecord
data class DucklakePartitionFieldPageEntry(
    val cursor: DucklakePartitionFieldCursor,
    val tableId: Long,
    val field: DucklakePartitionField,
)

@JvmRecord
data class DucklakeFilePartitionCursor(val dataFileId: Long, val partitionKeyIndex: Int)

@JvmRecord
data class DucklakeNameMappingRow(
    val mappingColumnId: Long,
    val sourceName: String,
    val targetFieldId: Long,
    val parentMappingColumnId: Long?,
    val isPartition: Boolean?,
)

@JvmRecord
data class DucklakeColumnMapping(
    val mappingId: Long,
    val tableId: Long,
    val type: String,
)

@JvmRecord
data class DucklakeNameMappingCursor(
    val mappingId: Long,
    val mappingColumnId: Long,
)

@JvmRecord
data class DucklakeNameMappingPageEntry(
    val cursor: DucklakeNameMappingCursor,
    val row: DucklakeNameMappingRow,
)
