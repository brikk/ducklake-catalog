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

import com.fasterxml.jackson.annotation.JsonInclude

/**
 * Represents a data file from the ducklake_data_file table.
 */
@JvmRecord
@JacksonSerializedInternalJavaCompatibleClass
@JsonInclude(JsonInclude.Include.NON_NULL)
data class DucklakeDataFile(
    val dataFileId: Long,
    val tableId: Long,
    val beginSnapshot: Long,
    val endSnapshot: Long?,
    val fileOrder: Long,
    val path: String,
    val pathIsRelative: Boolean,
    val fileFormat: String,
    val recordCount: Long,
    val fileSizeBytes: Long,
    val footerSize: Long,
    /**
     * Optional contiguous row-ID fallback. When the Parquet schema has the reserved row-ID
     * field, its embedded absolute IDs take precedence, even when this value is present.
     * Otherwise a row's ID is this start plus its physical file position (before filtering).
     * NULL is valid for rewrites with embedded lineage; it MUST NOT be replaced with zero.
     * A reader needing row IDs must reject a file with neither source of identity.
     */
    val rowIdStart: Long?,
    val partitionId: Long?,
    val deleteFilePath: String?,
    val deleteFilePathIsRelative: Boolean?,
    val deleteFileFooterSize: Long?,
    val deleteFileFormat: String?,
    val mappingId: Long?,
    /**
     * `ducklake_data_file.partial_max` — the MAX `_ducklake_internal_snapshot_id` in a
     * cross-snapshot compacted ("partial") DATA file (`begin_snapshot` is the implicit MIN). NULL
     * for ordinary files. A read at snapshot S must drop the file's rows whose internal snapshot id
     * exceeds S; upstream skips the filter when `partial_max <= S` (every row qualifies) — that
     * shortcut is valid for data files because upstream always records `partial_max` when it
     * writes the embedded column (`ducklake_metadata_manager.cpp` `SetSnapshotFilter`).
     */
    val partialMax: Long? = null,
    /**
     * `ducklake_delete_file.partial_max` for the joined delete file — the MAX
     * `_ducklake_internal_snapshot_id` upstream recorded for a consolidated delete file. NULL for
     * ordinary delete files (or none).
     *
     * **Advisory only: do NOT decide the read-side snapshot filter from it.** Upstream applies
     * `_ducklake_internal_snapshot_id <= S` to every delete file that physically carries that
     * column, unconditionally (`ducklake_multi_file_reader.cpp` `SetSnapshotFilter(read snapshot)`,
     * `ducklake_delete_filter.cpp` `check_snapshots`), and never consults `partial_max` for delete
     * files. It also writes delete files whose embedded ids span several snapshots while leaving
     * `partial_max` NULL: `flush_inlined_data` emits one per data file with
     * `begin_snapshot = MIN(embedded)` and no max (`ducklake_flush_inlined_data.cpp`,
     * `DeleteFileSource::FLUSH`). A reader that filters only when `partial_max > S` therefore
     * applies FUTURE deletions on a time-travel read between two embedded snapshots and loses
     * rows. The correct rule: when the delete file has the column, keep only positions with
     * `_ducklake_internal_snapshot_id <= S`; when it doesn't (2-column file), apply all positions.
     * `begin_snapshot <= S` (already guaranteed by [DucklakeCatalog.getDataFiles]) is the only
     * catalog-level filter. These column rules describe Parquet. Puffin may be a bare single
     * vector or a container of cumulative vectors tagged with `ducklake-snapshot-id`; select
     * the applicable blob for S. NULL partial_max never proves that a Puffin file is single-snapshot.
     */
    val deleteFilePartialMax: Long? = null,
) {
    /**
     * Backwards-compatible constructor for call sites that don't carry a name-map id.
     */
    constructor(
        dataFileId: Long,
        tableId: Long,
        beginSnapshot: Long,
        endSnapshot: Long?,
        fileOrder: Long,
        path: String,
        pathIsRelative: Boolean,
        fileFormat: String,
        recordCount: Long,
        fileSizeBytes: Long,
        footerSize: Long,
        rowIdStart: Long?,
        partitionId: Long?,
        deleteFilePath: String?,
        deleteFilePathIsRelative: Boolean?,
        deleteFileFooterSize: Long?,
        deleteFileFormat: String?,
    ) : this(
        dataFileId, tableId, beginSnapshot, endSnapshot, fileOrder, path, pathIsRelative,
        fileFormat, recordCount, fileSizeBytes, footerSize, rowIdStart, partitionId,
        deleteFilePath, deleteFilePathIsRelative, deleteFileFooterSize, deleteFileFormat,
        null,
    )
}

/**
 * A raw storage-path reference held by the catalog (relative or absolute per [pathIsRelative]).
 * Its containing API defines the base directory; this value has no namespace discriminator.
 * In [DucklakeReferencedFiles.scheduledFiles], relative paths use the catalog root. The deprecated
 * [DucklakeCatalog.listReferencedFilePaths] mixes catalog-root and table-relative references and
 * cannot safely serve as an orphan-detection known set.
 */
data class DucklakeFilePathRef(
    val path: String,
    val pathIsRelative: Boolean,
)

/**
 * A data/delete file reference together with its complete owning path hierarchy. A relative
 * [path] is relative to [tablePath]; a relative [tablePath] is relative to [schemaPath]; a relative
 * [schemaPath] is relative to the catalog-global `data_path`. The table/schema rows are retained
 * whether active or dropped: files of dropped-but-unexpired objects remain catalog-owned and must
 * not be classified as orphans.
 */
data class DucklakeTableFilePathRef(
    val schemaId: Long,
    val schemaPath: String?,
    val schemaPathIsRelative: Boolean?,
    val tableId: Long,
    val tablePath: String?,
    val tablePathIsRelative: Boolean?,
    val path: String,
    val pathIsRelative: Boolean,
)

/**
 * Catalog-wide known files for orphan detection.
 *
 * [tableFiles] are resolved against each entry's table path. [scheduledFiles] are deliberately
 * separate: DuckLake defines their relative paths against the catalog-global `data_path`, never a
 * table directory. Combining both into one per-table list can resolve a scheduled path twice and
 * delete a still-owned file (P-H1/P-M1).
 */
data class DucklakeReferencedFiles(
    val tableFiles: List<DucklakeTableFilePathRef>,
    val scheduledFiles: List<DucklakeFilePathRef>,
)

/**
 * A file row from `ducklake_files_scheduled_for_deletion`. NOTE: per the DuckLake spec the
 * relative paths in this table are relative to the **catalog global `data_path` root** (not a
 * per-table directory — that's why the table carries no `table_id`). [dataFileId] is the id of the
 * data- or delete-file row that was retired (used only to delete the schedule row after the
 * physical file is removed).
 */
data class DucklakeScheduledFile(
    val dataFileId: Long,
    val path: String,
    val pathIsRelative: Boolean,
)

/**
 * Outcome of [DucklakeCatalog.expireSnapshots] / [DucklakeCatalog.cleanUpExpiredObjects].
 * [cleanupComplete] is false when a file budget stopped cleanup early; dead objects that remain are
 * still dead and are completed by the next [DucklakeCatalog.cleanUpExpiredObjects] or expiry.
 */
data class ExpireSnapshotsResult(
    val expiredSnapshotCount: Int,
    val scheduledFileCount: Int,
    val cleanupComplete: Boolean,
) {
    /** 0.14 signature: a completed cleanup. */
    constructor(expiredSnapshotCount: Int, scheduledFileCount: Int) :
        this(expiredSnapshotCount, scheduledFileCount, true)

    /** 0.14 binary signature of the data-class `copy`; keeps [cleanupComplete]. */
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(expiredSnapshotCount: Int, scheduledFileCount: Int): ExpireSnapshotsResult =
        ExpireSnapshotsResult(expiredSnapshotCount, scheduledFileCount, cleanupComplete)

    companion object {
        /** 0.14 binary signature of the synthetic default-argument `copy` bridge used by Kotlin callers. */
        @Suppress("FunctionName", "UNUSED_PARAMETER")
        @JvmStatic
        @JvmName("copy\$default")
        @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
        fun copyDefault014(
            self: ExpireSnapshotsResult,
            expired: Int,
            scheduled: Int,
            mask: Int,
            marker: Any?,
        ): ExpireSnapshotsResult =
            ExpireSnapshotsResult(
                if (mask and 1 != 0) self.expiredSnapshotCount else expired,
                if (mask and 2 != 0) self.scheduledFileCount else scheduled,
                self.cleanupComplete,
            )
    }
}

/**
 * [DucklakeCatalog.expireSnapshots] committed the snapshot deletion, but the cleanup that followed failed.
 * The snapshots stay expired: do not retry the same expiry; call [DucklakeCatalog.cleanUpExpiredObjects]
 * (dead objects stay dead, so it finishes the job). [scheduledFileCount] files were scheduled before the failure.
 */
open class DucklakeExpiryCleanupIncompleteException(
    val expiredSnapshotCount: Int,
    val scheduledFileCount: Int,
    cause: Throwable,
) : DucklakeException(
    "Expired $expiredSnapshotCount snapshot(s), but cleanup failed after scheduling $scheduledFileCount file(s): " +
        "${cause.message}. The expiry is committed; finish with cleanUpExpiredObjects.",
    cause,
)

/**
 * One output file of a partial-emitting compaction ([DucklakeCatalog.rewriteDataFilesPartial]):
 * the registration [fragment] plus the back-dated [beginSnapshot] (= MIN of the source
 * begin_snapshots of the rows it holds) and [partialMax] (= MAX). The merged file physically
 * carries a per-row `_ducklake_internal_snapshot_id` column so a read at S keeps rows whose value
 * is `<= S`; these bounds are persisted onto the `ducklake_data_file` row.
 * It must also embed each row's original absolute `_ducklake_internal_row_id`. Registration uses
 * NULL `row_id_start`; output order, gaps and partitioning cannot be described by a source minimum.
 * The caller is responsible for materializing both internal columns in every output file.
 */
data class PartialMergedFile(
    val fragment: DucklakeWriteFragment,
    val beginSnapshot: Long,
    val partialMax: Long,
)

/**
 * One output file of an upstream-shaped flush ([DucklakeCatalog.flushInlinedDataWithSnapshots]): the
 * registration [fragment] (ALL rows of one inlined table, live and deleted, with embedded
 * `_ducklake_internal_row_id` / `_ducklake_internal_snapshot_id`), the file's [beginSnapshot] /
 * [partialMax] (MIN / MAX embedded insert snapshot), that file's own [rowIdStart] (MIN embedded
 * `_ducklake_internal_row_id`), and — when some of those rows had been deleted while inlined — the
 * 3-column [deleteFragment] for them, tagged with each row's original deletion snapshot. Its
 * [DucklakeDeleteFragment.dataFileId] is ignored: the delete file is attached to the data file
 * registered from [fragment] (upstream attaches flush delete files by path too).
 */
data class FlushedInlinedFile(
    val fragment: DucklakeWriteFragment,
    val beginSnapshot: Long,
    val partialMax: Long,
    val rowIdStart: Long,
    val deleteFragment: DucklakeDeleteFragment? = null,
)
