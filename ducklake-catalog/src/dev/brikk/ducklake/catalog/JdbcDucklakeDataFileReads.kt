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

import dev.brikk.ducklake.catalog.ReadPageText.associationLimit
import dev.brikk.ducklake.catalog.ReadPageText.boundedRecordFields
import dev.brikk.ducklake.catalog.ReadPageText.pageText
import dev.brikk.ducklake.catalog.ReadPageText.recordSlice
import dev.brikk.ducklake.catalog.ReadPageText.requirePageText
import dev.brikk.ducklake.catalog.SnapshotRange.activeAt
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeDataFileRecord
import org.jooq.Record
import org.jooq.impl.DSL

/** Data-file reads: the active files with their delete files, files added in a window, and lookups by id. */
internal class JdbcDucklakeDataFileReads(private val reads: JdbcDucklakeReadContext) {
    private val dsl get() = reads.dsl

    fun getDataFiles(tableId: Long, snapshotId: Long): List<DucklakeDataFile> =
        fetchDataFilePageEntries(tableId, snapshotId, null, null).map { it.dataFile }

    fun getDataFilesPage(
        tableId: Long,
        snapshotId: Long,
        after: DucklakeDataFileCursor?,
        limit: Int,
    ): List<DucklakeDataFilePageEntry> {
        reads.requireReadPage(tableId, snapshotId, limit, allowLegacy = true)
        require(after == null || (after.dataFileId >= 0 && (after.deleteFileId == null || after.deleteFileId >= 0))) {
            "Invalid active-file cursor"
        }
        // One lookahead catches a repeated association key even at the page boundary.
        val rows = fetchDataFilePageEntries(tableId, snapshotId, after, limit + 1)
        if ((1 until rows.size).any { rows[it - 1].cursor == rows[it].cursor }) {
            throw DucklakeCatalogCorruptionException("Duplicate active data/delete file association")
        }
        return rows.take(limit)
    }

    private fun fetchDataFilePageEntries(
        tableId: Long, snapshotId: Long, after: DucklakeDataFileCursor?, limit: Int?,
    ): List<DucklakeDataFilePageEntry> {
        val fields = DataFilePageFields(limit)
        val file = fields.file
        val delfile = fields.delfile
        val deleteOrder = DSL.coalesce(delfile.DELETE_FILE_ID, DSL.inline(-1L))
        val afterCondition = if (after == null) DSL.trueCondition() else file.DATA_FILE_ID.gt(after.dataFileId)
            .or(file.DATA_FILE_ID.eq(after.dataFileId).and(deleteOrder.gt(after.deleteFileId ?: -1L)))
        // Multi-table JOIN: routed through `metadata` for Quack compatibility.
        val ctx = dsl
        val query = ctx.select(fields.projection).from(file).leftJoin(delfile)
            .on(file.DATA_FILE_ID.eq(delfile.DATA_FILE_ID)).and(activeAt(delfile, snapshotId))
            .where(file.TABLE_ID.eq(tableId)).and(activeAt(file, snapshotId)).and(afterCondition)
            .orderBy(file.DATA_FILE_ID.asc().nullsFirst(), deleteOrder)
        return reads.metadata.fetch(ctx, if (limit == null) query else query.limit(limit)) { r ->
            if (limit != null) requirePageText(r)
            fields.entry(r)
        }
    }

    private inner class DataFilePageFields(limit: Int?) {
        private val paged = limit != null
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")

        // PATH / PATH_IS_RELATIVE / FOOTER_SIZE exist on both sides of the LEFT JOIN, and jOOQ's Record
        // field lookup is name-based: without aliases r.get(delfile.PATH) returns the data file's PATH.
        // PostgreSQL's qualifier-aware result metadata hides this; the Quack wrapper's coerced records
        // do not. Every duplicated name is aliased and read through these aliased fields.
        val dataFilePath = pageText(file.PATH, limit).`as`("data_file_path")
        val dataFilePathIsRelative = file.PATH_IS_RELATIVE.`as`("data_file_path_is_relative")
        val dataFileFooterSize = file.FOOTER_SIZE.`as`("data_file_footer_size")
        val deleteFilePath = pageText(delfile.PATH, limit).`as`("delete_file_path")
        val deleteFilePathIsRelative = delfile.PATH_IS_RELATIVE.`as`("delete_file_path_is_relative")
        val deleteFileFooterSize = delfile.FOOTER_SIZE.`as`("delete_file_footer_size")
        val deleteFilePartialMax = delfile.PARTIAL_MAX.`as`("delete_file_partial_max")
        val deleteTableId = delfile.TABLE_ID.`as`("delete_table_id")
        val deleteTarget = delfile.DATA_FILE_ID.`as`("delete_target")
        val projection = listOf(
            file.DATA_FILE_ID,
            file.TABLE_ID,
            file.BEGIN_SNAPSHOT,
            file.END_SNAPSHOT,
            file.FILE_ORDER,
            dataFilePath,
            dataFilePathIsRelative,
            pageText(file.FILE_FORMAT, limit).`as`(file.FILE_FORMAT.name),
            file.RECORD_COUNT,
            file.FILE_SIZE_BYTES,
            dataFileFooterSize,
            file.ROW_ID_START,
            file.PARTITION_ID,
            file.MAPPING_ID,
            file.PARTIAL_MAX,
            deleteFilePath,
            deleteFilePathIsRelative,
            deleteFileFooterSize,
            pageText(delfile.FORMAT, limit).`as`(delfile.FORMAT.name),
            deleteFilePartialMax,
            delfile.DELETE_FILE_ID,
            deleteTableId,
            deleteTarget,
        )

        fun entry(r: Record): DucklakeDataFilePageEntry {
            requireDescriptors(r)
            val descriptor = DucklakeDataFile(
                orZero(r.get(file.DATA_FILE_ID)),
                orZero(r.get(file.TABLE_ID)),
                orZero(r.get(file.BEGIN_SNAPSHOT)),
                r.get(file.END_SNAPSHOT),
                orZero(r.get(file.FILE_ORDER)),
                r.get(dataFilePath),
                r.get(dataFilePathIsRelative) == true,
                CatalogFileFormat.fromStoredRequired(r.get(file.FILE_FORMAT)),
                orZero(r.get(file.RECORD_COUNT)),
                orZero(r.get(file.FILE_SIZE_BYTES)),
                orZero(r.get(dataFileFooterSize)),
                r.get(file.ROW_ID_START),
                r.get(file.PARTITION_ID),
                r.get(deleteFilePath),
                r.get(deleteFilePathIsRelative),
                r.get(deleteFileFooterSize),
                r.get(delfile.FORMAT),
                r.get(file.MAPPING_ID),
                r.get(file.PARTIAL_MAX),
                r.get(deleteFilePartialMax),
            )
            val cursor = DucklakeDataFileCursor(descriptor.dataFileId, r.get(delfile.DELETE_FILE_ID))
            return DucklakeDataFilePageEntry(cursor, descriptor)
        }

        private fun requireDescriptors(r: Record) {
            reads.requireReadDescriptor(
                listOf(
                    r.get(file.DATA_FILE_ID), r.get(file.TABLE_ID), r.get(file.BEGIN_SNAPSHOT),
                    r.get(dataFilePath), r.get(dataFilePathIsRelative), r.get(file.FILE_FORMAT),
                    r.get(file.RECORD_COUNT), r.get(file.FILE_SIZE_BYTES),
                ),
                optionalNonNegative = listOf(r.get(dataFileFooterSize)),
                paged = paged,
            )
            if (r.get(deleteTarget) != null) {
                if (paged && r.get(deleteTableId) != r.get(file.TABLE_ID)) {
                    throw DucklakeCatalogCorruptionException("Active delete file belongs to a different table")
                }
                reads.requireReadDescriptor(
                    listOf(
                        r.get(delfile.DELETE_FILE_ID), r.get(deleteFilePath), r.get(deleteFilePathIsRelative),
                        r.get(delfile.FORMAT),
                    ),
                    optionalNonNegative = listOf(r.get(deleteFileFooterSize)),
                    paged = paged,
                )
            }
            if (paged) {
                requirePagedDataIdentity(
                    r.get(file.BEGIN_SNAPSHOT)!!,
                    r.get(file.END_SNAPSHOT),
                    listOf(r.get(file.ROW_ID_START), r.get(file.PARTITION_ID), r.get(file.MAPPING_ID),
                        r.get(file.PARTIAL_MAX)),
                )
            }
        }
    }

    /** SQL-limited CDC insertion candidates; embedded DATA tags still require row filtering. */
    fun getDataFilesAddedBetweenPage(
        tableId: Long, startSnapshot: Long, endSnapshot: Long, after: DucklakeAddedFileCursor?, limit: Int,
    ): List<DucklakeAddedFilePageEntry> {
        reads.requireReadPage(tableId, endSnapshot, limit)
        require(startSnapshot in 0..endSnapshot) { "Invalid added-file snapshot window" }
        require(after == null || (after.beginSnapshot >= 0 && after.dataFileId >= 0)) { "Invalid added-file cursor" }
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val afterCondition = if (after == null) DSL.trueCondition() else file.BEGIN_SNAPSHOT.gt(after.beginSnapshot)
            .or(file.BEGIN_SNAPSHOT.eq(after.beginSnapshot).and(file.DATA_FILE_ID.gt(after.dataFileId)))
        val fields = file.fields().map { field ->
            if (field.dataType.isString) pageText(field.coerce(String::class.java), limit).`as`(field.name) else field
        }
        return dsl.select(fields).from(file).where(file.TABLE_ID.eq(tableId))
            .and(file.BEGIN_SNAPSHOT.le(endSnapshot))
            .and(file.BEGIN_SNAPSHOT.ge(startSnapshot).or(file.PARTIAL_MAX.ge(startSnapshot)))
            .and(afterCondition).orderBy(file.BEGIN_SNAPSHOT, file.DATA_FILE_ID).limit(limit).fetch { row ->
                requirePageText(row)
                val descriptor = toPagedDataFileNoDelete(row.into(file))
                val cursor = DucklakeAddedFileCursor(descriptor.beginSnapshot, descriptor.dataFileId)
                DucklakeAddedFilePageEntry(cursor, descriptor)
            }
    }

    /**
     * Files that could hold a row whose origin snapshot falls in `[start, end]`: `begin_snapshot <= end`
     * and (`begin_snapshot >= start` or `partial_max >= start`). For an ordinary file `begin_snapshot` is
     * the row origin. A cross-snapshot compacted (partial) file records only the minimum origin in
     * `begin_snapshot` and the maximum in `partial_max`, so it can begin before the window yet carry
     * in-window rows; the page source then reads `_ducklake_internal_snapshot_id` and drops rows outside
     * the window. Mirrors upstream DuckLake / datafusion-ducklake #185. Delete-file columns are left null:
     * the insert side reads every row of each file.
     */
    fun getDataFilesAddedBetween(tableId: Long, startSnapshot: Long, endSnapshot: Long): List<DucklakeDataFile> {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        return dsl.selectFrom(file)
            .where(file.TABLE_ID.eq(tableId))
            .and(file.BEGIN_SNAPSHOT.le(endSnapshot))
            .and(file.BEGIN_SNAPSHOT.ge(startSnapshot).or(file.PARTIAL_MAX.ge(startSnapshot)))
            .orderBy(file.BEGIN_SNAPSHOT, file.DATA_FILE_ID)
            .fetch { r -> toDataFileNoDelete(r) }
    }

    /** Exact bounded lookup; the caller has validated the read page. */
    fun getDataFilesByIdsBatch(tableId: Long, ids: Set<Long>): List<DucklakeDataFile> {
        val file = DUCKLAKE_DATA_FILE.`as`("lookup_file")
        val maximum = associationLimit(ids.size)
        val rows = dsl.select(boundedRecordFields(file, "f", maximum)).from(file).where(file.TABLE_ID.eq(tableId))
            .and(file.DATA_FILE_ID.`in`(ids)).orderBy(file.DATA_FILE_ID).limit(ids.size + 1).fetch { row ->
                requirePageText(row, maximum)
                toPagedDataFileNoDelete(recordSlice(dsl, file, row, 0))
            }
        if (rows.size != ids.size || rows.map { it.dataFileId }.toSet() != ids) {
            throw DucklakeCatalogCorruptionException("File lookup batch has missing/duplicate required identities")
        }
        return rows
    }

    fun getDataFilesByIds(tableId: Long, dataFileIds: Collection<Long>): List<DucklakeDataFile> {
        if (dataFileIds.isEmpty()) {
            return emptyList()
        }
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        return dsl.selectFrom(file)
            .where(file.TABLE_ID.eq(tableId))
            .and(file.DATA_FILE_ID.`in`(dataFileIds))
            .fetch { r -> toDataFileNoDelete(r) }
    }

    fun toPagedDataFileNoDelete(row: DucklakeDataFileRecord): DucklakeDataFile {
        val descriptor = toDataFileNoDelete(row)
        requirePagedDataIdentity(descriptor.beginSnapshot, descriptor.endSnapshot,
            listOf(descriptor.rowIdStart, descriptor.partitionId, descriptor.mappingId, descriptor.partialMax))
        return descriptor
    }

    private fun requirePagedDataIdentity(begin: Long, end: Long?, optional: List<Long?>) {
        if (optional.filterNotNull().any { it < 0 } || (end != null && end < begin)) {
            throw DucklakeCatalogCorruptionException("Invalid paged data-file identity/lifetime")
        }
    }

    private fun toDataFileNoDelete(r: DucklakeDataFileRecord): DucklakeDataFile {
        reads.requireReadDescriptor(
            listOf(
                r.dataFileId, r.tableId, r.beginSnapshot, r.path, r.pathIsRelative,
                r.fileFormat, r.recordCount, r.fileSizeBytes,
            ),
            optionalNonNegative = listOf(r.footerSize),
        )
        return DucklakeDataFile(
            orZero(r.dataFileId),
            orZero(r.tableId),
            orZero(r.beginSnapshot),
            r.endSnapshot,
            orZero(r.fileOrder),
            r.path!!,
            r.pathIsRelative == true,
            CatalogFileFormat.fromStoredRequired(r.fileFormat),
            orZero(r.recordCount),
            orZero(r.fileSizeBytes),
            orZero(r.footerSize),
            r.rowIdStart,
            r.partitionId,
            null,
            null,
            null,
            null,
            r.mappingId,
            r.partialMax,
            null,
        )
    }
}
