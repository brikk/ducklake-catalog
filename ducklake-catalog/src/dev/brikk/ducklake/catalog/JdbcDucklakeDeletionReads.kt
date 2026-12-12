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
import dev.brikk.ducklake.catalog.ReadPageText.recordSlice
import dev.brikk.ducklake.catalog.ReadPageText.requirePageText
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeDataFileRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeDeleteFileRecord
import org.jooq.impl.DSL

/**
 * Change-feed deletion candidates in a snapshot window: delete files that may hold deletions in the
 * window (incremental arm) and data files retired in it (full-file arm), each with the delete file the
 * caller subtracts as "already deleted before".
 */
internal class JdbcDucklakeDeletionReads(
    private val reads: JdbcDucklakeReadContext,
    private val dataFiles: JdbcDucklakeDataFileReads,
) {
    private val dsl get() = reads.dsl

    fun getDeletionsBetween(tableId: Long, startSnapshot: Long, endSnapshot: Long): List<DucklakeChangeFeedDeletion> {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val delf = DUCKLAKE_DELETE_FILE.`as`("delf")
        // Every data and delete file of the table, of any snapshot. Bounded by the table's file history;
        // the supersession diff is computed in memory, which needs no lateral join (Quack-safe) and keeps
        // the SQL to two single-table scans.
        val dataFilesById: Map<Long, DucklakeDataFileRecord> = dsl.selectFrom(file)
            .where(file.TABLE_ID.eq(tableId))
            .fetch()
            .associateBy { orZero(it.dataFileId) }
        val deletesByDataFileId: Map<Long, List<DucklakeDeleteFileRecord>> = dsl.selectFrom(delf)
            .where(delf.TABLE_ID.eq(tableId))
            .fetch()
            .groupBy { orZero(it.dataFileId) }
            .mapValues { (_, rows) -> rows.sortedBy { orZero(it.beginSnapshot) } }

        val window = startSnapshot..endSnapshot
        val result = mutableListOf<DucklakeChangeFeedDeletion>()
        result.addAll(incrementalDeletions(window, deletesByDataFileId, dataFilesById))
        result.addAll(fullFileDeletions(window, deletesByDataFileId, dataFilesById))
        return result.sortedWith(compareBy({ it.snapshotId }, { it.dataFilePath }))
    }

    fun getDeletionsBetweenPage(
        tableId: Long, startSnapshot: Long, endSnapshot: Long, after: DucklakeDeletionCursor?, limit: Int,
    ): List<DucklakeDeletionPageEntry> {
        reads.requireReadPage(tableId, endSnapshot, limit)
        require(startSnapshot in 0..endSnapshot) { "Invalid deletion candidate window" }
        require(after == null || validCursor(after)) {
            "Invalid deletion candidate cursor"
        }
        return DeletionPageQueries(tableId, startSnapshot, endSnapshot).page(after, limit)
    }

    private fun validCursor(after: DucklakeDeletionCursor): Boolean {
        val deleteFileId = after.deleteFileId
        val deleteFileValid =
            if (after.fullFileDelete) deleteFileId == null else deleteFileId != null && deleteFileId >= 0
        return after.snapshotId >= 0 && after.dataFileId >= 0 && deleteFileValid
    }

    private inner class DeletionPageQueries(private val tableId: Long, private val start: Long, private val end: Long) {
        private val ctx = dsl
        private val file = DUCKLAKE_DATA_FILE.`as`("candidate_file")
        private val delete = DUCKLAKE_DELETE_FILE.`as`("candidate_delete")

        fun page(after: DucklakeDeletionCursor?, limit: Int): List<DucklakeDeletionPageEntry> {
            val maximum = associationLimit(limit)
            val incremental = if (after?.fullFileDelete == true) emptyList() else incremental(after, limit, maximum)
            if (incremental.size == limit) return incremental
            return incremental + full(after?.takeIf { it.fullFileDelete }, limit - incremental.size, maximum)
        }

        private fun incremental(
            after: DucklakeDeletionCursor?,
            limit: Int,
            maximum: Int,
        ): List<DucklakeDeletionPageEntry> {
            val seek = after?.let {
                val sameSnapshot = delete.BEGIN_SNAPSHOT.eq(it.snapshotId)
                val sameFile = sameSnapshot.and(delete.DATA_FILE_ID.eq(it.dataFileId))
                delete.BEGIN_SNAPSHOT.gt(it.snapshotId)
                    .or(sameSnapshot.and(delete.DATA_FILE_ID.gt(it.dataFileId)))
                    .or(sameFile.and(delete.DELETE_FILE_ID.gt(it.deleteFileId)))
            } ?: DSL.trueCondition()
            val fields = boundedRecordFields(file, "f", maximum) + boundedRecordFields(delete, "d", maximum)
            val query = ctx.select(fields).from(delete).leftJoin(file)
                .on(file.DATA_FILE_ID.eq(delete.DATA_FILE_ID)).where(delete.TABLE_ID.eq(tableId))
                .and(delete.BEGIN_SNAPSHOT.le(end)).and(delete.END_SNAPSHOT.isNull.or(delete.END_SNAPSHOT.gt(start)))
                .and(delete.PARTIAL_MAX.isNull.or(delete.PARTIAL_MAX.ge(start))).and(seek)
                .orderBy(delete.BEGIN_SNAPSHOT, delete.DATA_FILE_ID, delete.DELETE_FILE_ID).limit(limit + 1)
            val rows = reads.metadata.fetch(ctx, query) { row ->
                requirePageText(row, maximum)
                val data = recordSlice(ctx, file, row, 0)
                val current = recordSlice(ctx, delete, row, file.fields().size)
                validateData(data)
                validateDelete(current, data.dataFileId)
                data to current
            }
            val keys = rows.map { (data, current) ->
                DucklakeDeletionCursor(false, current.beginSnapshot!!, data.dataFileId, current.deleteFileId)
            }
            rejectDuplicateKeys(keys)
            return rows.take(limit).mapIndexed { index, (data, current) ->
                val begin = current.beginSnapshot!!
                val previous = if (begin < start) current else previous(data.dataFileId, begin, maximum)
                DucklakeDeletionPageEntry(keys[index], buildDeletion(begin, data, false, current, previous))
            }
        }

        private fun full(after: DucklakeDeletionCursor?, limit: Int, maximum: Int): List<DucklakeDeletionPageEntry> {
            val seek = after?.let {
                file.END_SNAPSHOT.gt(it.snapshotId)
                    .or(file.END_SNAPSHOT.eq(it.snapshotId).and(file.DATA_FILE_ID.gt(it.dataFileId)))
            } ?: DSL.trueCondition()
            val query = ctx.select(boundedRecordFields(file, "f", maximum)).from(file).where(file.TABLE_ID.eq(tableId))
                .and(file.END_SNAPSHOT.between(start, end)).and(seek)
                .orderBy(file.END_SNAPSHOT, file.DATA_FILE_ID).limit(limit + 1)
            val rows = reads.metadata.fetch(ctx, query) { row ->
                requirePageText(row, maximum)
                recordSlice(ctx, file, row, 0).also(::validateData)
            }
            val keys = rows.map { DucklakeDeletionCursor(true, requireNotNull(it.endSnapshot), it.dataFileId, null) }
            rejectDuplicateKeys(keys)
            return rows.take(limit).mapIndexed { index, data ->
                val snapshot = requireNotNull(data.endSnapshot)
                val previous = previous(data.dataFileId, snapshot, maximum)
                DucklakeDeletionPageEntry(keys[index], buildDeletion(snapshot, data, true, null, previous))
            }
        }

        private fun previous(dataFileId: Long, before: Long, maximum: Int): DucklakeDeleteFileRecord? {
            val query = ctx.select(boundedRecordFields(delete, "p", maximum)).from(delete)
                .where(delete.TABLE_ID.eq(tableId)).and(delete.DATA_FILE_ID.eq(dataFileId))
                .and(delete.BEGIN_SNAPSHOT.lt(before))
                .orderBy(delete.BEGIN_SNAPSHOT.desc(), delete.DELETE_FILE_ID.desc()).limit(2)
            val rows = reads.metadata.fetch(ctx, query) { row ->
                requirePageText(row, maximum)
                recordSlice(ctx, delete, row, 0).also { validateDelete(it, dataFileId) }
            }
            if (rows.size == 2 && rows[0].beginSnapshot == rows[1].beginSnapshot) {
                corrupt("Ambiguous previous delete snapshot")
            }
            return rows.firstOrNull()
        }

        private fun validateData(row: DucklakeDataFileRecord) {
            dataFiles.toPagedDataFileNoDelete(row)
            if (row.tableId != tableId) corrupt("Deletion candidate has a foreign data-file owner")
        }

        private fun validateDelete(row: DucklakeDeleteFileRecord, dataFileId: Long) {
            requireDeleteDescriptor(row)
            if (row.tableId != tableId || row.dataFileId != dataFileId) {
                corrupt("Deletion candidate has a foreign delete-file owner")
            }
            val negative = listOf(row.endSnapshot, row.deleteCount, row.fileSizeBytes, row.partialMax)
                .filterNotNull().any { it < 0 }
            if (negative || (row.endSnapshot != null && row.endSnapshot!! < row.beginSnapshot!!)) {
                corrupt("Invalid delete-file identity/count/lifetime")
            }
        }

        private fun rejectDuplicateKeys(keys: List<DucklakeDeletionCursor>) {
            if (keys.zipWithNext().any { (left, right) -> left == right }) {
                corrupt("Duplicate deletion candidate cursor")
            }
        }

        private fun corrupt(detail: String): Nothing = throw DucklakeCatalogCorruptionException(detail)
    }

    /** The delete file of [dataFileId] active just before [before] (largest begin < before). */
    private fun previousDelete(
        deletesByDataFileId: Map<Long, List<DucklakeDeleteFileRecord>>,
        dataFileId: Long,
        before: Long,
    ): DucklakeDeleteFileRecord? =
        deletesByDataFileId[dataFileId]?.lastOrNull { orZero(it.beginSnapshot) < before }

    /**
     * Incremental arm: delete files that may hold deletions recorded within [window].
     *
     * A delete file's `begin_snapshot` is only a lower bound on the deletion snapshots it holds:
     * upstream writes 3-column files `(file_path, pos, _ducklake_internal_snapshot_id)` whose rows
     * span several snapshots (delete consolidation and `flush_inlined_data`, the latter leaving
     * `partial_max` NULL), so neither `begin_snapshot in window` nor a `partial_max` filter is safe
     * (see [DucklakeDataFile.deleteFilePartialMax]). Like upstream `GetTableDeletions`
     * (`begin_snapshot <= end`), every file that began at or before the window end is a candidate;
     * the caller then attributes each position to its true deletion snapshot from the embedded
     * column, or, for a 2-column file, takes `current − previous`. Two prunings are sound at the
     * catalog level: a file retired before the window (`end_snapshot <= start`; all its deletions
     * predate its retirement) and a recorded `partial_max < start` (upstream's max embedded id).
     *
     * For a file that began before the window, [DucklakeChangeFeedDeletion.previousDelete*] is the
     * file itself: a 2-column file then contributes `current − previous = ∅` (all of its deletions
     * predate the window, the same self-cancellation upstream's `previous_delete` lateral yields),
     * while a 3-column file is windowed per row regardless of `previous`. Files that begin inside
     * the window keep the per-file predecessor (largest `begin < begin_snapshot`).
     */
    private fun incrementalDeletions(
        window: LongRange,
        deletesByDataFileId: Map<Long, List<DucklakeDeleteFileRecord>>,
        dataFilesById: Map<Long, DucklakeDataFileRecord>,
    ): List<DucklakeChangeFeedDeletion> =
        deletesByDataFileId.values.flatten()
            .filter { deleteFileMayHoldDeletionsInWindow(it, window) }
            .mapNotNull { current ->
                val dataFile = dataFilesById[orZero(current.dataFileId)] ?: return@mapNotNull null
                val begin = orZero(current.beginSnapshot)
                val previous =
                    if (begin < window.first) current
                    else previousDelete(deletesByDataFileId, orZero(current.dataFileId), begin)
                buildDeletion(begin, dataFile, fullFileDelete = false, current = current, previous = previous)
            }

    /**
     * Whether a delete file can hold a deletion whose snapshot falls in [window]; see
     * [incrementalDeletions] for why `begin_snapshot` alone cannot decide this.
     */
    private fun deleteFileMayHoldDeletionsInWindow(delete: DucklakeDeleteFileRecord, window: LongRange): Boolean {
        val begin = orZero(delete.beginSnapshot)
        if (begin > window.last) {
            return false
        }
        val end = delete.endSnapshot
        if (end != null && end <= window.first) {
            return false // retired before the window: every embedded deletion snapshot < end <= start
        }
        val partialMax = delete.partialMax
        if (partialMax != null && partialMax < window.first) {
            return false // upstream-recorded max embedded snapshot predates the window
        }
        return true
    }

    /**
     * Full-file arm: data files retired within [window] (TRUNCATE, DROP, a DELETE that removed the last
     * live rows, compaction); every position not already deleted is retired.
     */
    private fun fullFileDeletions(
        window: LongRange,
        deletesByDataFileId: Map<Long, List<DucklakeDeleteFileRecord>>,
        dataFilesById: Map<Long, DucklakeDataFileRecord>,
    ): List<DucklakeChangeFeedDeletion> =
        dataFilesById.values
            .filter { (it.endSnapshot ?: return@filter false) in window }
            .map { dataFile ->
                val end = orZero(dataFile.endSnapshot)
                buildDeletion(end, dataFile, fullFileDelete = true, current = null,
                    previous = previousDelete(deletesByDataFileId, orZero(dataFile.dataFileId), end))
            }

    private fun requireDeleteDescriptor(row: DucklakeDeleteFileRecord) {
        reads.requireReadDescriptor(
            listOf(
                row.deleteFileId, row.tableId, row.dataFileId, row.beginSnapshot,
                row.path, row.pathIsRelative, row.format,
            ),
            optionalNonNegative = listOf(row.footerSize),
        )
    }

    private fun buildDeletion(
        snapshotId: Long,
        dataFile: DucklakeDataFileRecord,
        fullFileDelete: Boolean,
        current: DucklakeDeleteFileRecord?,
        previous: DucklakeDeleteFileRecord?,
    ): DucklakeChangeFeedDeletion {
        reads.requireReadDescriptor(
            listOf(
                dataFile.dataFileId, dataFile.tableId, dataFile.beginSnapshot, dataFile.path,
                dataFile.pathIsRelative, dataFile.fileFormat, dataFile.recordCount, dataFile.fileSizeBytes,
            ),
            optionalNonNegative = listOf(dataFile.footerSize),
        )
        current?.let(::requireDeleteDescriptor)
        previous?.let(::requireDeleteDescriptor)
        return DucklakeChangeFeedDeletion(
            snapshotId,
            orZero(dataFile.beginSnapshot),
            dataFile.path!!,
            dataFile.pathIsRelative == true,
            CatalogFileFormat.fromStoredRequired(dataFile.fileFormat),
            orZero(dataFile.footerSize),
            orZero(dataFile.fileSizeBytes),
            dataFile.rowIdStart,
            orZero(dataFile.recordCount),
            fullFileDelete,
            current?.path,
            current?.pathIsRelative,
            current?.format,
            current?.footerSize,
            current?.partialMax,
            previous?.path,
            previous?.pathIsRelative,
            previous?.format,
            previous?.footerSize,
            previous?.partialMax,
            dataFile.dataFileId,
        )
    }
}
