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
 * One deletion event in the change feed: the rows of a single data file that were retired at
 * [snapshotId], expressed as the difference between the delete state *at* [snapshotId] and the
 * delete state *immediately before* it. Produced by [DucklakeCatalog.getDeletionsBetween].
 *
 * DuckLake writes a fresh, **cumulative** positional delete file per delete operation (the read
 * path only ever applies the single latest active delete file per data file — see
 * `getDataFiles`), so the rows newly deleted at [snapshotId] are:
 *
 * ```
 * positions(currentDelete)  −  positions(previousDelete)
 * ```
 *
 * Two shapes:
 *  - **incremental** ([fullFileDelete] = false): a delete file with `begin_snapshot = snapshotId`
 *    exists. [currentDelete*] point at it; [previousDelete*] point at the delete file that was
 *    active just before (null when this is the file's first deletion).
 *  - **full-file** ([fullFileDelete] = true): the whole data file was retired at [snapshotId]
 *    (`end_snapshot = snapshotId` — a TRUNCATE/DROP, a DELETE that removed the last live rows, or
 *    compaction). Every position NOT already in [previousDelete*] is deleted; [currentDelete*] are
 *    null. (Compaction moves rows rather than deleting them; per the DuckLake spec, compaction can
 *    therefore limit what the change feed reports — such files still surface here as deletions.)
 *
 * **Multi-snapshot delete files.** `begin_snapshot` is only a LOWER bound on the deletion snapshots
 * a delete file holds. Upstream writes 3-column files `(file_path, pos,
 * _ducklake_internal_snapshot_id)` — from delete consolidation and from `flush_inlined_data`, the
 * latter with `partial_max` left NULL — whose rows span several snapshots. Consumers MUST therefore
 * inspect the current delete file's schema, not [currentDeletePartialMax] (advisory only; see
 * [DucklakeDataFile.deleteFilePartialMax]):
 *  - column present → group positions by their embedded snapshot id, keep the groups inside the
 *    feed window `[start, end]`, and ignore [previousDelete*] (the embedded ids already window the
 *    folded-in earlier deletions);
 *  - column absent (2-column file) → every position was recorded at [snapshotId]; report
 *    `current − previous` at [snapshotId].
 * Because a multi-snapshot file can begin BEFORE the feed window yet hold in-window deletions,
 * [DucklakeCatalog.getDeletionsBetween] also emits incremental events with `snapshotId < start`
 * for every delete file with `begin_snapshot <= end` that was not retired before the window. For
 * those, [previousDelete*] is the current file itself, so a 2-column file yields `current − previous
 * = ∅` (nothing in-window) without any special-casing, while a 3-column file is windowed per row.
 *
 * **Puffin is format-specific.** A bare deletion-vector-v1 blob is a single cumulative vector at
 * the metadata begin snapshot; a Puffin container may carry several cumulative vectors with
 * `ducklake-snapshot-id` properties. Select/difference those vectors for the requested window.
 * Do not apply Parquet's two-column self-cancellation rule to an entire multi-snapshot container:
 * [previousDeletePath] may equal [currentDeletePath] while its blobs still contain in-window deletes.
 *
 * Resolve a deleted position's row ID from the data file's embedded row-ID field when present;
 * otherwise use `rowIdStart + pos`. [rowIdStart] may be NULL for embedded lineage, exactly as in
 * [DucklakeDataFile.rowIdStart]. Delete-file positions are physical positions, not absolute row IDs.
 *
 * Candidates are not final CDC rows. A position inserted AND deleted in the same snapshot
 * never existed in a committed state: suppress it on BOTH insertion/deletion sides before
 * pairing updates. Compare the per-row origin and deletion snapshot (including embedded tags),
 * not merely file begin snapshots. Later deletions must remain visible. Do not drop an entire
 * candidate file because only some positions are transient.
 *
 * [dataFileId] is the backing `ducklake_data_file.data_file_id` populated by catalog reads
 * (`getDeletionsBetween` and `getDeletionsBetweenPage`); it is nullable only for compatibility
 * with legacy 20-argument constructors and wire payloads that predate the field.
 */
@JvmRecord
data class DucklakeChangeFeedDeletion(
    val snapshotId: Long,
    val dataFileBeginSnapshot: Long,
    val dataFilePath: String,
    val dataFilePathIsRelative: Boolean,
    val dataFileFormat: String,
    val dataFileFooterSize: Long,
    val dataFileSizeBytes: Long,
    val rowIdStart: Long?,
    val recordCount: Long,
    val fullFileDelete: Boolean,
    val currentDeletePath: String?,
    val currentDeletePathIsRelative: Boolean?,
    val currentDeleteFormat: String?,
    val currentDeleteFooterSize: Long?,
    val currentDeletePartialMax: Long?,
    val previousDeletePath: String?,
    val previousDeletePathIsRelative: Boolean?,
    val previousDeleteFormat: String?,
    val previousDeleteFooterSize: Long?,
    val previousDeletePartialMax: Long?,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val dataFileId: Long? = null,
) {
    /** Backwards-compatible constructor for call sites that do not carry a backing data-file ID. */
    constructor(
        snapshotId: Long,
        dataFileBeginSnapshot: Long,
        dataFilePath: String,
        dataFilePathIsRelative: Boolean,
        dataFileFormat: String,
        dataFileFooterSize: Long,
        dataFileSizeBytes: Long,
        rowIdStart: Long?,
        recordCount: Long,
        fullFileDelete: Boolean,
        currentDeletePath: String?,
        currentDeletePathIsRelative: Boolean?,
        currentDeleteFormat: String?,
        currentDeleteFooterSize: Long?,
        currentDeletePartialMax: Long?,
        previousDeletePath: String?,
        previousDeletePathIsRelative: Boolean?,
        previousDeleteFormat: String?,
        previousDeleteFooterSize: Long?,
        previousDeletePartialMax: Long?,
    ) : this(
        snapshotId,
        dataFileBeginSnapshot,
        dataFilePath,
        dataFilePathIsRelative,
        dataFileFormat,
        dataFileFooterSize,
        dataFileSizeBytes,
        rowIdStart,
        recordCount,
        fullFileDelete,
        currentDeletePath,
        currentDeletePathIsRelative,
        currentDeleteFormat,
        currentDeleteFooterSize,
        currentDeletePartialMax,
        previousDeletePath,
        previousDeletePathIsRelative,
        previousDeleteFormat,
        previousDeleteFooterSize,
        previousDeletePartialMax,
        null,
    )
}
