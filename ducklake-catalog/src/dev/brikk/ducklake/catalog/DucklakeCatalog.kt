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

import java.time.Instant

/**
 * Interface for Ducklake SQL-based catalog operations.
 * Abstracts access to the 28 Ducklake metadata tables.
 *
 * Snapshot-producing writes reject catalog-scoped `require_commit_message=true` with
 * [DucklakeInvalidOperationException]: these APIs cannot supply author/message information.
 * Non-snapshot maintenance does not acquire this additional requirement.
 */
interface DucklakeCatalog : AutoCloseable {
    /**
     * Get the current (maximum) snapshot ID
     */
    val currentSnapshotId: Long

    /**
     * Get a specific snapshot ID (for time travel queries)
     */
    fun getSnapshot(snapshotId: Long): DucklakeSnapshot?

    /**
     * Get the latest snapshot with snapshot_time <= timestamp.
     */
    fun getSnapshotAtOrBefore(timestamp: Instant): DucklakeSnapshot?

    /**
     * List all snapshots in the catalog, newest first.
     */
    fun listSnapshots(): List<DucklakeSnapshot>

    /**
     * List all snapshot change records, newest first, including retained conflict history
     * for expired snapshots (whose [getSnapshot] result is null).
     */
    fun listSnapshotChanges(): List<DucklakeSnapshotChange>

    /**
     * List all schemas visible at the given snapshot
     */
    fun listSchemas(snapshotId: Long): List<DucklakeSchema>

    /**
     * Get a specific schema by name at the given snapshot. JDBC rejects owner text
     * (including names and paths) longer than [DucklakeCleanupLimits.MAX_PATH_LENGTH]
     * UTF-16 code units rather than returning a truncated storage root.
     */
    fun getSchema(schemaName: String, snapshotId: Long): DucklakeSchema?

    /**
     * List all tables in a schema at the given snapshot
     */
    fun listTables(schemaId: Long, snapshotId: Long): List<DucklakeTable>

    /**
     * Get a specific table by name at the given snapshot. The JDBC text limits of
     * [getSchema] apply to both the schema and the table.
     */
    fun getTable(schemaName: String, tableName: String, snapshotId: Long): DucklakeTable?

    /**
     * Get table by ID at the given snapshot. The JDBC text limits of [getSchema] apply.
     */
    fun getTableById(tableId: Long, snapshotId: Long): DucklakeTable?

    /**
     * Get top-level columns for a table at the given snapshot (nested types resolved into type strings).
     * Non-ASCII-identifier STRUCT field names are double-quoted, with embedded quotes doubled.
     * Use [DucklakeTypeSignature.parse] instead of splitting or lowercasing the whole type string.
     */
    fun getTableColumns(tableId: Long, snapshotId: Long): List<DucklakeColumn>

    /**
     * Get all columns (including nested) for a table at the given snapshot as a flat list.
     * Each column retains its `parentColumn` reference. Used for Parquet field_id mapping.
     */
    fun getAllColumnsWithParentage(tableId: Long, snapshotId: Long): List<DucklakeColumn>

    /**
     * Resolves the table's column-tree snapshot for the requested schema version (bounded by
     * [snapshotId]), or null when it cannot be determined. Unrelated global versions use the
     * table's latest preceding change; legacy inline versions can resolve to their committing
     * schema. Lets readers of schema-versioned
     * artifacts (e.g. `ducklake_inlined_data_<t>_<sv>` tables) load the column tree AS OF that
     * version for identity-based field mapping across nested schema evolution.
     */
    fun resolveSchemaVersionSnapshot(tableId: Long, schemaVersion: Long, snapshotId: Long): Long?

    /**
     * Get data files for a table at the given snapshot
     */
    fun getDataFiles(tableId: Long, snapshotId: Long): List<DucklakeDataFile>

    /**
     * Candidate data files whose row-origin ranges overlap the inclusive snapshot window
     * `[startSnapshot, endSnapshot]`.
     * The change-feed insert side (`table_insertions` / the insert half of `table_changes`): every
     * ordinary file was inserted at its `begin_snapshot`; partial files are also candidates when
     * their embedded snapshot range overlaps the window, and must be filtered per row. Row IDs
     * follow [DucklakeDataFile.rowIdStart], including its nullable embedded-lineage case.
     * Delete-file columns are left null (the feed reads ALL rows of
     * the file regardless of any later deletions — those are separate delete events). Ordered by
     * `begin_snapshot`, then `data_file_id` (upstream files may leave `file_order` NULL).
     */
    fun getDataFilesAddedBetween(tableId: Long, startSnapshot: Long, endSnapshot: Long): List<DucklakeDataFile>

    /**
     * Deletion events in the inclusive snapshot window `[startSnapshot, endSnapshot]` — the
     * change-feed delete side (`table_deletions` / the delete half of `table_changes`). Each
     * [DucklakeChangeFeedDeletion] captures, per data file, the rows retired at one snapshot as the
     * difference between the delete state at that snapshot and the state just before it (see that
     * class for the two shapes: incremental delete file vs. full-file retire). The caller reads the
     * actual deleted positions from the current/previous delete files and subtracts.
     *
     * Candidate delete files are every file with `begin_snapshot <= endSnapshot` that was not retired
     * before the window (mirrors upstream `GetTableDeletions`), so incremental events may carry a
     * `snapshotId` BEFORE [startSnapshot]: multi-snapshot (3-column) delete files hold deletions newer
     * than their `begin_snapshot`. The caller windows those per embedded
     * `_ducklake_internal_snapshot_id`; see [DucklakeChangeFeedDeletion] for the full contract.
     */
    fun getDeletionsBetween(tableId: Long, startSnapshot: Long, endSnapshot: Long): List<DucklakeChangeFeedDeletion>

    /**
     * True only if the table has an active DELETE file at [snapshotId] in a format the reader cannot
     * snapshot-filter (anything other than PARQUET or PUFFIN). Parquet tags are filtered per position;
     * Puffin may be a bare single vector OR a container of snapshot-tagged cumulative vectors, which
     * requires selecting the applicable blob by `ducklake-snapshot-id`. Format recognition alone
     * does not certify a connector's implementation. Such a file may hold
     * deletions recorded after [snapshotId] that the reader would wrongly apply. This does not consult
     * `partial_max`: upstream leaves it NULL on multi-snapshot delete files written by
     * `flush_inlined_data`, so its absence proves nothing (see
     * [DucklakeDataFile.deleteFilePartialMax]). Engines already reject unknown delete-file formats
     * up front, so this repeats that check; [DucklakeChangeFeedDeletion] defines the reader contract.
     */
    fun hasPartialDeleteFilesRequiringSnapshotFilter(tableId: Long, snapshotId: Long): Boolean

    /**
     * Unbounded compatibility listing with mixed namespaces, NOT an orphan-detection known set.
     * Data/delete rows for this table include historical rows; their relative paths resolve against
     * the table directory. ALL scheduled rows are also included, but their relative paths resolve
     * against the catalog-global `data_path`. Entries carry no discriminator for these namespaces,
     * so callers cannot safely resolve this list against a common base. Raw results are retained
     * for compatibility only. See docs/FILE-REFERENCE-NAMESPACES.md.
     *
     * Bounded maintenance uses [listRetainedFileReferencePage], [listScheduledFileReferencePage],
     * and [listScheduledFileBatch]. The latter lists age-eligible cleanup candidates, while
     * [listScheduledFileReferencePage] paginates all queued ownership including young/undated rows.
     */
    @Deprecated(
        "Mixed path namespaces; unsafe for orphan detection. " +
            "Use bounded retained-reference pages and scheduled cleanup batches for maintenance",
    )
    fun listReferencedFilePaths(tableId: Long): List<DucklakeFilePathRef>

    /**
     * Every storage path referenced anywhere in the catalog, regardless of table/snapshot
     * liveness. Unlike [listReferencedFilePaths], this includes dropped-but-unexpired tables and
     * carries each file's full schema-path → table-path → file-path hierarchy, and keeps scheduled
     * paths in their catalog-root namespace instead of mixing them with paths relative to a table
     * directory. Namespace-correct, but unbounded: this compatibility API does not establish
     * bounded or concurrency-safe orphan collection. See docs/FILE-REFERENCE-NAMESPACES.md.
     */
    fun listAllReferencedFiles(): DucklakeReferencedFiles

    /**
     * Snapshot ids eligible for expiry — every snapshot EXCEPT the latest (which is never
     * expirable), optionally narrowed to those older than [olderThan] or to an explicit [versions]
     * set. [olderThan] and [versions] are mutually exclusive; pass both null to list all
     * non-latest snapshots. Returned ascending. Read-only (used by both the dry-run and the op).
     * @throws IllegalArgumentException if both criteria are supplied, even when [versions] is empty.
     */
    fun listExpirableSnapshots(olderThan: java.time.Instant?, versions: Set<Long>?): List<Long>

    /**
     * Expire [snapshotIds] (must NOT include the latest snapshot). Deletes the snapshot rows,
     * but retains their `ducklake_snapshot_changes` conflict history for open/retrying writers.
     * [listSnapshotChanges] therefore includes changes of expired snapshots; retaining a change
     * does not make its snapshot available for time travel. There is no safe conflict-history
     * pruning watermark shared with other engines, so expiry never removes those rows.
     * Before deleting snapshot evidence, preserves resolvable legacy inline schema-version
     * boundaries in the standard schema-version ledger. Ambiguous nonempty inline layouts
     * reject expiry instead of guessing a column tree.
     * Then cascade-deletes the now-dead data/delete files (+ their column
     * stats, variant stats, and partition values), **scheduling** those files into
     * `ducklake_files_scheduled_for_deletion` (stored as absolute paths) for a later age-limited
     * [physical cleanup][listFilesScheduledForDeletion]. Liveness uses the half-open
     * `[begin_snapshot, end_snapshot)` survivor test against the snapshots that REMAIN; files of a
     * fully-expired dropped table are caught via that table's id too, so no data file leaks.
     * No new snapshot or `changes_made` entry; expiry is destructive GC, not a forward commit
     * (unlike statistics publication).
     *
     * Also GCs the dead *metadata* rows of fully-expired dropped tables/views/macros/schemas
     * (`ducklake_table` + column/stats/partition/sort/mapping rows; `ducklake_view`;
     * `ducklake_macro`/`_impl`/`_parameters`; `ducklake_schema`) and name-mapping rows orphaned by
     * that cleanup — a full catalog sweep so a long-lived warehouse doesn't accumulate dead
     * metadata.
     *
     * **Not one transaction.** The snapshot rows are removed in one short transaction;
     * cleanup then runs in bounded pages, each committed on its own, until done (see
     * [cleanUpExpiredObjects]). Readers may briefly see the snapshots gone while some of their
     * already-unreachable files are not yet scheduled; no live file is ever scheduled. A failure
     * mid-cleanup leaves the snapshots expired; rerun [cleanUpExpiredObjects] to finish.
     */
    fun expireSnapshots(snapshotIds: Set<Long>): ExpireSnapshotsResult

    /**
     * As [expireSnapshots], but stops cleanup after about [maxCleanupFiles] data/delete files and
     * reports [ExpireSnapshotsResult.cleanupComplete] = false; finish with [cleanUpExpiredObjects].
     */
    fun expireSnapshots(snapshotIds: Set<Long>, maxCleanupFiles: Int): ExpireSnapshotsResult

    /**
     * Resumable cleanup of objects with no surviving snapshot, without expiring anything new:
     * schedules dead data/delete files into `ducklake_files_scheduled_for_deletion` and removes their
     * metadata, then dead table/view/macro/schema metadata. Bounded pages, one transaction each;
     * stops after about [maxFiles] files (`cleanupComplete = false`). Idempotent: running it again
     * only finds what is still left.
     */
    fun cleanUpExpiredObjects(maxFiles: Int): ExpireSnapshotsResult

    /**
     * [cleanUpExpiredObjects] scoped to one table: schedules only [tableId]'s dead data/delete files
     * and, if the table itself is fully expired, removes its metadata rows. Lets maintenance run
     * table by table after a catalog-wide `expireSnapshots(ids, 0)`. Catalog-wide view/macro/schema
     * metadata GC is left to the unscoped cleanup. Same paging, budget and idempotency.
     */
    fun cleanUpExpiredObjects(tableId: Long, maxFiles: Int): ExpireSnapshotsResult

    /**
     * Ascending page (ids after [afterTableId], at most [limit] <= 1000) of tables that still have dead
     * data/delete files or are themselves fully expired, for driving [cleanUpExpiredObjects] per table.
     * Bounded in SQL; a scheduler can resume from the last id returned.
     */
    fun listTablesWithExpiredFiles(afterTableId: Long?, limit: Int): List<Long>

    /**
     * Create the secondary indexes in [DucklakeRecommendedIndexes.ALL] that are missing from the
     * metadata database. Idempotent; concurrent callers are safe. Intended to run once, right
     * after a new catalog has been bootstrapped — the library never applies indexes implicitly
     * when opening an existing catalog, and never drops or alters anything.
     *
     * Each index is created in its own autocommit statement outside any snapshot transaction.
     * Backends without index support in this library (embedded DuckDB, Quack) return a result
     * with [DucklakeRecommendedIndexesResult.skippedReason] set and change nothing.
     */
    fun ensureRecommendedIndexes(): DucklakeRecommendedIndexesResult

    /**
     * Files due for physical deletion: `ducklake_files_scheduled_for_deletion` rows whose
     * `schedule_start` is strictly before [olderThan] (the grace period). Paths are returned raw;
     * relative ones are resolved by the caller against the catalog `data_path` ROOT (NOT a table
     * dir — see [DucklakeScheduledFile]).
     */
    fun listFilesScheduledForDeletion(olderThan: java.time.Instant): List<DucklakeScheduledFile>

    /** Delete the schedule rows for [dataFileIds] (after their physical files were removed). */
    fun removeScheduledFileRows(dataFileIds: Collection<Long>)

    /**
     * One bounded batch with schedule_start strictly before [olderThan], oldest first. Returns raw
     * queue identities for exact cancellation; this is not a cursor over a changing queue.
     * [limit] must be in 1..[DucklakeCleanupLimits.MAX_BATCH_SIZE].
     */
    fun listScheduledFileBatch(olderThan: java.time.Instant, limit: Int): List<DucklakeScheduledFileEntry>

    /**
     * Keyset page of all age-eligible scheduled-deletion tuples (`schedule_start` strictly before
     * [olderThan]), returning distinct exact `(scheduleStart, dataFileId, path, pathIsRelative)`
     * identities ordered deterministically strictly after [after] when supplied. Comparison and
     * ordering are byte-sensitive for path case, Unicode form, and trailing spaces, and reject
     * invalid flags/IDs/paths (including paths exceeding [DucklakeCleanupLimits.MAX_PATH_LENGTH]
     * Unicode code points or unpaired UTF-16 surrogates). Supports full-plan dry-run and
     * starvation-free continuation without mutating between pages. Callers must pass the same
     * [olderThan] cutoff across all pages (and any paired [listProtectedScheduledFileReferencePage]
     * sweep inside one pinned [readSession]).
     * [limit] must be in 1..[DucklakeCleanupLimits.MAX_BATCH_SIZE]. Use [readSession] for a pinned view.
     */
    fun listScheduledFilePage(
        olderThan: java.time.Instant,
        after: DucklakeScheduledFileEntry?,
        limit: Int,
    ): List<DucklakeScheduledFileEntry> =
        throw UnsupportedOperationException("listScheduledFilePage is not implemented")

    /**
     * Keyset page of queued file ownership still protected at [olderThan] — rows in
     * `ducklake_files_scheduled_for_deletion` whose `schedule_start` is `NULL` or `>=` the exact
     * cutoff used by [listScheduledFilePage]. Distinct exact `(dataFileId, path, pathIsRelative)`
     * identities are returned in the same deterministic, byte-sensitive order as
     * [listScheduledFileReferencePage], strictly after [after] when supplied. Unlike subtracting
     * eligible entries from [listScheduledFileReferencePage], this preserves paths that carry both
     * an age-eligible row and a younger/undated row (even under the same `data_file_id`). Callers
     * must pass the same [olderThan] cutoff across all pages and paired [listScheduledFilePage]
     * calls inside one pinned [readSession].
     * [limit] must be in 1..[DucklakeCleanupLimits.MAX_BATCH_SIZE]. Use [readSession] for a pinned view.
     */
    fun listProtectedScheduledFileReferencePage(
        olderThan: java.time.Instant,
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> =
        throw UnsupportedOperationException("listProtectedScheduledFileReferencePage is not implemented")

    /**
     * Bounded catalog-root lookup for cleanup, with the same key/scope selection as [getDataPath].
     * Returns null for an absent or null root; rejects duplicate roots and paths exceeding
     * [DucklakeCleanupLimits.MAX_PATH_LENGTH]. Call only when a scheduled batch needs its root.
     * Honors [readSession] and does not normalize the stored path.
     */
    fun getCleanupDataPath(): String?

    /**
     * Keyset page of all queued file ownership in `ducklake_files_scheduled_for_deletion`,
     * including young/future and undated (`schedule_start IS NULL`) rows. Distinct exact
     * `(dataFileId, path, pathIsRelative)` identities are returned in a deterministic,
     * byte-sensitive order (preserving case, Unicode form, and trailing spaces) strictly after
     * [after] when supplied. Relative paths resolve against the catalog `data_path` root, never a
     * table directory. Fails closed on null, invalid, or oversized ownership metadata.
     * [limit] must be in 1..[DucklakeCleanupLimits.MAX_BATCH_SIZE]. Use [readSession] for a pinned view.
     */
    fun listScheduledFileReferencePage(
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> =
        throw UnsupportedOperationException("listScheduledFileReferencePage is not implemented")

    /**
     * Keyset page of all remaining data or delete references, including historical/dropped owners,
     * but never the deletion queue. Ordered by file ID, strictly after [afterFileId] if supplied.
     * Resolves only this page's latest table/schema hierarchy; does not normalize paths.
     * Fails closed on null, negative, or duplicate file IDs.
     * [limit] must be in 1..[DucklakeCleanupLimits.MAX_BATCH_SIZE]. Use [readSession] for a pinned view.
     */
    fun listRetainedFileReferencePage(
        kind: DucklakeFileKind,
        afterFileId: Long?,
        limit: Int,
    ): List<DucklakeRetainedFileReference>

    /**
     * Removes only the exact raw id/path/relative/timestamp tuples selected by the caller, including
     * identical duplicates. At most [DucklakeCleanupLimits.MAX_BATCH_SIZE] entries, in small mutation
     * chunks inside one guarded catalog transaction. Forbidden inside [readSession]. This does not lock owners or
     * coordinate concurrent file registration with physical cleanup.
     */
    fun removeSelectedScheduledFiles(entries: Collection<DucklakeScheduledFileEntry>)

    /**
     * Get the `file_format` of the most recent active data file for this table at the given
     * snapshot. Used by INSERT (and the insert leg of MERGE/UPDATE) to inherit the format of the
     * existing data when neither a session property nor a statement-level override is in play.
     * Returns empty when the table has no data files yet.
     */
    fun getLatestDataFileFormat(tableId: Long, snapshotId: Long): String?

    /**
     * The table's DECLARED data file format: the table-scoped `data_file_format` setting in
     * `ducklake_metadata` (scope = 'table', scope_id = tableId), persisted when the table was
     * created with an explicit `WITH (data_file_format = ...)`. Null when the table never
     * declared a format — writes then fall back to latest-data-file inheritance. Settings rows
     * are unversioned (no snapshot range), matching upstream's table-scoped option semantics.
     */
    fun getTableDataFileFormat(tableId: Long): String?

    /**
     * Find data file IDs whose column statistics overlap with the given range.
     * Used for predicate pushdown; unknown bounds retain candidates, so this is not an exact
     * matching-row set. The opt-in reader on a final-1.1 catalog prunes nothing and returns all active
     * file IDs.
     */
    fun findDataFileIdsInRange(tableId: Long, snapshotId: Long, predicate: ColumnRangePredicate): List<Long>

    /**
     * Get table-level statistics from `ducklake_table_stats`. NOTE: [DucklakeTableStats.recordCount]
     * is the GROSS row count (rows ever written into the table's active files; deletes never subtract
     * — upstream semantics, which DuckDB relies on to decide whether the cached column bounds are
     * exact). For a live row count use [getLiveRowCount].
     */
    fun getTableStats(tableId: Long): DucklakeTableStats?

    /**
     * The number of live rows at [snapshotId], computed from the catalog the way upstream's
     * `GetNetDataFileRowCount` + `GetNetInlinedRowCount` do: Σ `record_count` of the active data
     * files − Σ `delete_count` of their active delete files − inlined file deletions on them + live
     * inlined rows. Exact at the latest snapshot; this is what an engine should report as the table's
     * row count (not [DucklakeTableStats.recordCount]) when its counts are known. Historical physical
     * files may include later rows or deletes, so metadata totals can overcount OR undercount;
     * they are not a guaranteed bound. The opt-in final-1.1 reader explicitly rejects historical
     * file-backed counts and unknown delete counts: a snapshot-aware scan is required. Legacy
     * format behavior is unchanged; inline-only historical counts can still be computed directly.
     * The JDBC implementation uses SQL counts rather than transferring inline positions, and may
     * memoize successful table/snapshot counts within the owning [readSession], never across sessions.
     */
    fun getLiveRowCount(tableId: Long, snapshotId: Long): Long

    /**
     * Get aggregated column statistics across all active data files.
     * Min/max values are compared using typed comparison (numeric, not lexicographic)
     * based on column types resolved internally. Missing statistics rows in nonempty files make
     * that column's counts and bounds unknown, including older files without an added column's
     * statistics; absence is not proof of an all-NULL value or a particular default. Empty files
     * are neutral. Columns with no statistics rows in any active file are omitted. The opt-in
     * final-1.1 reader omits both endpoints because these records cannot carry 1.1 exactness.
     */
    fun getColumnStats(tableId: Long, snapshotId: Long): List<DucklakeColumnStats>

    /**
     * O(columns) gross bounds for the LATEST snapshot, from `ducklake_table_column_stats`, instead
     * of [getColumnStats]' O(files × columns) aggregation. Must be called inside [readSession]: the
     * rows are valid for the snapshot that is latest in that consistent view (DuckLake 1.1 spec,
     * "Snapshot Validity"); use [currentSnapshotId] in the same session to know which one.
     *
     * A column with no row is omitted: its bounds are unknown (e.g. after ALTER TYPE, or while
     * inlined values are uncovered), so fall back to [getColumnStats]. There are no value/NULL counts;
     * use [getColumnStats] for those. For time travel always use [getColumnStats]. The opt-in final-1.1
     * reader omits both endpoints, as [getColumnStats] does.
     */
    fun getCurrentColumnBounds(tableId: Long): List<DucklakeColumnBounds>

    /**
     * Recompute the cached table-level statistics for a table from ground truth — the
     * connector's `ANALYZE` entry point.
     *
     * DuckLake maintains [DucklakeTableStats] (`ducklake_table_stats`) and the per-column
     * aggregates (`ducklake_table_column_stats`) incrementally on every write. Incremental
     * maintenance widens reliable bounds and removes global column-stat rows when bounds become
     * unreliable. Removed rows are not recreated by later incremental inserts into an initialized
     * table: their new files cannot prove coverage of earlier data. A full refresh can restore them
     * when the active file statistics are complete, and tighten bounds left loose after DELETE/expiry:
     *  - `record_count` is recomputed as the GROSS row count — Σ `record_count` of the active data
     *    files plus every row still present in the table's inlined-data tables (deleted or not).
     *    That is upstream's definition: DuckDB folds `SELECT MIN/MAX` to the cached bounds exactly
     *    when `record_count` equals the live count, i.e. when no row was ever deleted. `next_row_id`
     *    (the row-id allocator high-water mark) is preserved.
     *  - `file_size_bytes` is recomputed from the active data files.
     *  - the per-column aggregates are rebuilt from the authoritative per-file stats
     *    (`ducklake_file_column_stats`) of the currently-active data files, tightening any bounds
     *    that incremental maintenance left stale. Columns with missing coverage or incomplete bounds
     *    are omitted rather than published as partial global statistics. While live inlined rows
     *    remain, all global column-stat rows are removed because their values are not in per-file
     *    statistics. Empty or deleted-only inlined tables do not prevent a file-based rebuild.
     *
     * Native DuckDB operations that require global column statistics, such as `SET NOT NULL`, may
     * refuse a column while its row is absent. A rebuild helps only when complete statistics exist;
     * publishing ambiguous NULL bounds merely to retain that operation would permit wrong query results.
     *
     * These mutable, non-snapshot-versioned side tables participate in the standard snapshot
     * commit/retry protocol: successful ANALYZE mints a metadata-only snapshot with an empty
     * `changes_made` ledger row (no invented stats change-type). Data files, schema version and
     * allocation high-water marks do not change. If another writer advances the head, all
     * computed statistics are rolled back and recomputed against the new snapshot. This fences
     * native writers that cached statistics before ANALYZE as well as this library's writers.
     * A dropped target is rejected; ordinary retry exhaustion and uncertain-commit rules apply.
     */
    fun analyzeTable(tableId: Long)

    /** Legacy form of [analyzeTable]; [rowCount] is ignored (`record_count` is gross, not the live count). */
    @Deprecated("record_count is the gross row count and is recomputed from the catalog; use analyzeTable(tableId)")
    fun analyzeTable(tableId: Long, rowCount: Long)

    /**
     * Get partition specs for a table at the given snapshot. JDBC rejects layouts with
     * more than 4,096 active fields or transform strings over 256 UTF-16 code units.
     */
    fun getPartitionSpecs(tableId: Long, snapshotId: Long): List<DucklakePartitionSpec>

    /**
     * Get partition specs for [tableId] matching [partitionIds], regardless of snapshot liveness
     * (active and retired specs are both returned; no `begin_snapshot`/`end_snapshot` active-at
     * filter). Missing IDs and IDs belonging to other tables are omitted. Returned specs are
     * ordered ascending by `partitionId`, with each spec's fields ordered ascending by
     * `partitionKeyIndex`. Bounded by SQL page limits plus cumulative row and text budgets; refuses
     * explicitly with [DucklakeInvalidOperationException] if exceeded.
     */
    fun getPartitionSpecsByIds(tableId: Long, partitionIds: Collection<Long>): List<DucklakePartitionSpec> =
        throw UnsupportedOperationException("getPartitionSpecsByIds is not implemented")

    /**
     * Read the table's sort spec at the given snapshot, ordered by
     * `sort_key_index`. Returns an empty list when the table has no
     * `ducklake_sort_info` row active at the snapshot (which is the
     * common case — sorted tables are opt-in). The catalog stores expression
     * text in the writer's dialect (typically `"duckdb"`); callers
     * choosing to translate the expression are responsible for downgrading
     * to "no sort property" silently when interpretation fails, rather than
     * misreporting an order.
     */
    fun getSortKeys(tableId: Long, snapshotId: Long): List<DucklakeSortKey>

    /**
     * Load every non-partition entry of one or more name maps, flattened across all nested levels.
     * Returns a map keyed by
     * `mapping_id` where each value maps `target_field_id → source_name`
     * for top-level and nested STRUCT/LIST/MAP fields. Target field ids are globally sufficient to
     * reconstruct the hierarchy when combined with [getAllColumnsWithParentage]. Used by the
     * read path to find the parquet column corresponding to a table field id when the
     * file's column names don't match the table's (e.g. case-difference, registered
     * via `add_files`). Returns an empty map for the empty input set. Bounded by SQL page limits
     * plus cumulative row and text budgets; refuses explicitly with
     * [DucklakeInvalidOperationException] if exceeded.
     */
    fun getNameMaps(mappingIds: Set<Long>): Map<Long, Map<Long, String>>

    /**
     * Load the HIVE-PARTITION entries of one or more name maps. Returns a map keyed by
     * `mapping_id` where each value maps `target_field_id → source_name`
     * for top-level entries (`parent_column` NULL) whose `is_partition`
     * flag is set. These columns have NO parquet column in the file body — their value
     * lives in the file PATH (`key=value/` layout, `source_name` being the path key).
     * The read path parses the value out of the data-file path and constant-fills the
     * column. Mirrors DuckDB's `ducklake_add_data_files(..., hive_partitioning => true)`,
     * which records partition columns this way (not as a partition spec /
     * `ducklake_file_partition_value` rows). Returns an empty map for the empty input set. Bounded
     * by SQL page limits plus cumulative row and text budgets; refuses explicitly with
     * [DucklakeInvalidOperationException] if exceeded.
     */
    fun getPartitionNameMaps(mappingIds: Set<Long>): Map<Long, Map<Long, String>>

    /**
     * Resolve column name mappings matching [mappingIds] regardless of data-file snapshot liveness
     * (mappings referenced by active and retired data files are both returned).
     *
     * Distinguishes name-map presence from empty mappings via `ducklake_column_mapping`:
     * - Missing `mapping_id`s are omitted from the returned map.
     * - Present registered mappings appear in the returned map even when they have zero rows in
     *   `ducklake_name_mapping` (empty mapping), only regular entries (`partitionNames` empty), or
     *   only hive-partition entries (`columnNames` empty).
     * - Unknown `ducklake_column_mapping.type` values (anything other than `"map_by_name"`) fail
     *   explicitly with [DucklakeInvalidOperationException].
     *
     * Returned entries are ordered ascending by `mappingId`. Bounded by SQL page limits plus
     * cumulative row and text budgets across both tables and all ID batches; refuses explicitly
     * with [DucklakeInvalidOperationException] if exceeded.
     */
    fun getNameMapsByIds(mappingIds: Collection<Long>): Map<Long, DucklakeResolvedNameMap> =
        throw UnsupportedOperationException("getNameMapsByIds is not implemented")

    /**
     * Get partition values for all active data files of a table at the given snapshot
     */
    fun getFilePartitionValues(tableId: Long, snapshotId: Long): Map<Long, List<DucklakeFilePartitionValue>>

    /**
     * Get partition values for [tableId] matching [dataFileIds], regardless of snapshot liveness
     * (active and retired data files are both returned; no `begin_snapshot`/`end_snapshot`
     * active-at filter). Each returned [DucklakeFilePartitionValue] carries its backing file's
     * [DucklakeFilePartitionValue.partitionId] (spec identity) so callers can resolve
     * `partitionKeyIndex` against the exact spec under which the file was written. Missing IDs,
     * unpartitioned files, and IDs belonging to other tables are omitted. Bounded by SQL page
     * limits plus cumulative row and text budgets; refuses explicitly with
     * [DucklakeInvalidOperationException] if exceeded.
     */
    fun getFilePartitionValuesByFileIds(
        tableId: Long,
        dataFileIds: Collection<Long>,
    ): Map<Long, List<DucklakeFilePartitionValue>> =
        throw UnsupportedOperationException("getFilePartitionValuesByFileIds is not implemented")

    /**
     * List inlined data table descriptors for a table at the given snapshot.
     * A table can have multiple inlined data tables (one per schema_version).
     * Descriptors whose physical table is missing (stale catalog metadata for a
     * dropped/non-materialized table) are filtered out; each returned descriptor
     * carries [DucklakeInlinedDataInfo.hasLiveRows] so callers can distinguish a
     * real inlined split from the empty-table synthetic split without a second
     * per-table probe.
     */
    fun getInlinedDataInfos(tableId: Long, snapshotId: Long): List<DucklakeInlinedDataInfo>

    /**
     * Check if an inlined data table has any live rows at a given snapshot.
     */
    fun hasInlinedRows(tableId: Long, schemaVersion: Long, snapshotId: Long): Boolean

    /**
     * Count the rows of an inlined data table live at a given snapshot via a
     * `SELECT COUNT(*)`, without materialising the row payload. Returns 0 when
     * the physical table does not exist.
     */
    fun countInlinedRows(tableId: Long, schemaVersion: Long, snapshotId: Long): Long

    /**
     * Check whether this table has an inlined-delete metadata table
     * (`ducklake_inlined_delete_<tableId>`) populated with deletions
     * visible at the given snapshot. Returns `false` when the table
     * doesn't exist (the common case — DuckDB only creates it the first
     * time `DATA_INLINING_ROW_LIMIT` causes a deletion to be inlined).
     *
     * Used by readers to decide whether file-level statistics still describe exactly the live rows
     * (they also count rows deleted inline) and to short-circuit the more expensive
     * [getInlinedDeletes] when no inlined deletions are present.
     */
    fun hasInlinedDeletes(tableId: Long, snapshotId: Long): Boolean

    /**
     * Read all inlined-delete rows visible at the given snapshot, grouped by
     * `data_file_id`. Each value is the set of file-local row positions
     * that the writer recorded as deleted (`row_id` in
     * `ducklake_inlined_delete_<tableId>`).
     *
     * Snapshot filter: `begin_snapshot <= snapshotId`. There is no
     * `end_snapshot` — once a row is inlined-deleted it stays deleted; the rows are physically
     * removed when compaction rewrites the data file or `flush_inlined_data` folds them into a
     * delete file.
     *
     * Returns an empty map when the per-table inlined-delete metadata table
     * does not exist (the common case for tables DuckDB never inlined deletes
     * for) or when no rows match the snapshot filter.
     */
    fun getInlinedDeletes(tableId: Long, snapshotId: Long): Map<Long, Set<Long>>

    /**
     * Inlined rows (in `ducklake_inlined_data_<tableId>_<schemaVersion>`) that CHANGED in the
     * inclusive window — inserted (`begin_snapshot ∈ [start,end]`) or deleted
     * (`end_snapshot ∈ [start,end]`) — for the change feed. [columnIds] are the feed's requested
     * columns (by id) as of the end snapshot; each row's [DucklakeInlinedChangeRow.values] are
     * projected to them in order. Legacy feeds remain null-filled where a column didn't exist in
     * the row's schema version; opt-in final-1.1 feeds substitute the column's validated initial default.
     * Empty when the inlined table doesn't exist. Empty payload projections retain row/snapshot identity.
     * Candidate API: a version with equal begin/end snapshots never existed in a committed
     * state and must not produce either CDC image. Consumers filter it before pairing images.
     * Opt-in final-1.1 raw temporal values follow [readInlinedData]'s validated text contract.
     */
    fun getInlinedChangesBetween(
        tableId: Long,
        schemaVersion: Long,
        startSnapshot: Long,
        endSnapshot: Long,
        columnIds: List<Long>,
    ): List<DucklakeInlinedChangeRow>

    /** [getInlinedChangesBetween] with [DucklakeInlinedChangeRow.values] decoded as in [readInlinedDataDecoded]. */
    fun getInlinedChangesBetweenDecoded(
        tableId: Long,
        schemaVersion: Long,
        startSnapshot: Long,
        endSnapshot: Long,
        columnIds: List<Long>,
    ): List<DucklakeInlinedChangeRow>

    /**
     * Inlined DELETEs of data-file rows (`ducklake_inlined_delete_<tableId>`) with
     * `begin_snapshot ∈ [start,end]` — the change-feed delete side for small DELETEs DuckDB records
     * inline instead of as positional delete files. Empty when the inlined-delete table is absent.
     */
    fun getInlinedFileDeletesBetween(
        tableId: Long,
        startSnapshot: Long,
        endSnapshot: Long,
    ): List<DucklakeInlinedFileDelete>

    /**
     * Data files by id (regardless of snapshot liveness) — used to read rows at inline-deleted
     * positions ([getInlinedFileDeletesBetween]). Delete-file columns are left null.
     */
    fun getDataFilesByIds(tableId: Long, dataFileIds: Collection<Long>): List<DucklakeDataFile>

    /**
     * Read inlined data rows for a table at a given snapshot.
     * Queries ducklake_inlined_data_{tableId}_{schemaVersion} with snapshot filtering.
     * Returns RAW JDBC values for each row, one List per row, ordered by column — i.e. the
     * backend's PHYSICAL representation (on PostgreSQL `varchar` arrives as `byte[]`, `date` /
     * `timestamp*` and nested values as DuckDB text, …; see [InlinedValues]), except that
     * top-level `time` / `time_ns` / `timetz` columns are projected as lossless `VARCHAR` text
     * so JDBC drivers never truncate subseconds through `java.sql.Time` or expose packed `timetz`
     * encodings. Nested columns and `timestamp*` columns retain their legacy backend mapping. Prefer
     * [readInlinedDataDecoded], which normalises them; this form is kept for consumers that carry
     * their own converter.
     * Ordinary legacy reads supply scalar initial defaults for requested root IDs absent from the
     * physical schema, using metadata at [snapshotId], not caller-supplied defaults/types.
     * Existing stored NULLs remain NULL. Missing-column defaults on MySQL and default types/history
     * that cannot be decoded reject explicitly. Synthesized defaults use the shared typed projection's
     * text/byte representations; present non-time columns retain their original raw JDBC representation.
     * Without final-1.1 opt-in, an empty projection returns one empty list per live row.
     * With [DucklakeCatalogConfig.enableFinal11Reads], reads require an owned [readSession] and
     * default, type-evolution or payload projections that cannot be decoded exactly are rejected, not
     * guessed as NULL.
     * In that opt-in tier, each root containing temporal leaves (including a whole nested root)
     * is returned as validated native VARCHAR text, not a JDBC temporal/container object. Raw CDC
     * uses the same contract; unsupported infinities/TIME 24:00 still fail. Other legacy raw paths are unchanged.
     */
    fun readInlinedData(
        tableId: Long,
        schemaVersion: Long,
        snapshotId: Long,
        columns: List<DucklakeColumn>,
    ): List<List<Any?>>

    /**
     * [readInlinedData] with every value decoded to its canonical Java representation per DuckLake
     * type — the table in [InlinedValues] — independent of the metadata backend. `time` / `timetz` /
     * `interval` are read as text on backends whose drivers would otherwise truncate them, so
     * microseconds and zone offsets survive. Nested values are fully structured
     * (`LinkedHashMap` / `List`) using the column tree of the row's schema version.
     */
    fun readInlinedDataDecoded(
        tableId: Long,
        schemaVersion: Long,
        snapshotId: Long,
        columns: List<DucklakeColumn>,
    ): List<List<Any?>>

    /**
     * Per-row `begin_snapshot` for the inlined rows live at [snapshotId], ordered by `row_id`
     * — the SAME order [readInlinedData] returns, so the lists align positionally. Inlined rows
     * are versioned catalog rows that each carry their own begin_snapshot, so this is the source
     * for the `$snapshot_id` virtual column on inlined data. Returns empty when the inlined table
     * is absent (never created / already flushed to Parquet).
     */
    fun readInlinedBeginSnapshots(tableId: Long, schemaVersion: Long, snapshotId: Long): List<Long>

    /**
     * Per-row DuckLake global `row_id` for the inlined rows live at [snapshotId], ordered by
     * `row_id` — the SAME order [readInlinedData] returns, so the lists align positionally. Used by
     * `flush_inlined_data` to preserve row identity: the materialized Parquet file embeds each
     * row's original id as `_ducklake_internal_row_id` and is registered at the original row-id
     * start (so a flush is an identity-preserving storage move, not a re-insert). Returns empty
     * when the inlined table is absent (never created / already flushed).
     */
    fun readInlinedRowIds(tableId: Long, schemaVersion: Long, snapshotId: Long): List<Long>

    /**
     * Get the base data path from ducklake_metadata
     */
    fun getDataPath(): String?

    /**
     * `ducklake_metadata.version` — the stored DuckLake spec version of this catalog (null if the row is missing).
     * Safe for diagnostics and lane selection: it is not subject to format admission, so it also reports formats
     * this client refuses to read (see [DucklakeCatalogConfig.requiredCatalogFormat]).
     */
    fun getSpecVersion(): String?

    /**
     * Whether `ducklake_metadata.encrypted = 'true'`. Every data / delete file of an encrypted lake
     * carries a per-file `encryption_key`; this library neither writes nor exposes them, so
     * file-writing operations throw [DucklakeEncryptedCatalogUnsupportedException] on such a catalog
     * and readers should not attempt to open its files without a key.
     */
    fun isEncrypted(): Boolean

    // ==================== Schema DDL ====================

    /**
     * Create a new schema. Creates a new snapshot atomically.
     */
    fun createSchema(schemaName: String)

    /**
     * Drop a schema. Throws [DucklakeSchemaNotEmptyException] if the schema still owns any active
     * table, view, or macro (no CASCADE — same rule as upstream `DROP SCHEMA`; a live view/macro whose
     * schema row is gone makes DuckDB refuse to load the catalog). Creates a new snapshot atomically.
     */
    fun dropSchema(schemaName: String)

    // ==================== Table DDL ====================

    /**
     * Create a new empty table with columns and optional partition spec.
     * Creates a new snapshot atomically.
     *
     * Column types must use the DuckLake vocabulary ([DucklakeTypeNames]: `int32`, `varchar`,
     * `decimal(w,s)`, `struct`/`list`/`map` with children, ...). They are validated and stored in
     * canonical lowercase form; a name DuckDB cannot parse is rejected with
     * [DucklakeInvalidOperationException] because it would make the catalog unloadable for DuckDB.
     *
     * `location`, when present, lands in `ducklake_table.path`
     * (and `path_is_relative`) instead of the default
     * `<tableName>/` relative path. The catalog stores it verbatim;
     * callers (e.g. the Trino connector's `DucklakeTableProperties`)
     * are responsible for trailing-slash, traversal, and scheme normalization.
     *
     * `dataFileFormat`, when present, is persisted as the table-scoped
     * `data_file_format` setting in `ducklake_metadata` (same transaction), so later
     * INSERTs into the still-empty table resolve the declared format instead of falling
     * back to the connector default. Upstream DuckDB loads table-scoped settings into an
     * untyped options map at ATTACH, so the extra key is interop-safe.
     */
    fun createTable(
        schemaName: String,
        tableName: String,
        columns: List<TableColumnSpec>,
        partitionSpec: List<PartitionFieldSpec>?,
        location: TableLocationSpec?,
        dataFileFormat: String? = null,
    )

    /**
     * Drop a table. Sets end_snapshot on the table and all its columns,
     * data files, delete files, and partition info.
     * Creates a new snapshot atomically.
     *
     * The table's unversioned rows — table-scoped settings in `ducklake_metadata`, and its
     * `ducklake_table_stats` / `ducklake_table_column_stats` rows — are deleted in the same
     * transaction rather than left for [expireSnapshots]. They describe only the latest state of
     * a live table, so time travel to the dropped table is unaffected ([getTableStats] returns
     * `null` for it, which the spec permits).
     */
    fun dropTable(schemaName: String, tableName: String)

    /**
     * Truncate a table: remove all rows but keep the table, its columns, partition spec, and
     * settings. End-snapshots every active data file, delete file, and inlined-data row for the
     * table at a new snapshot — a bulk metadata clear, NOT merge-on-read (so it also empties
     * inlined rows, which positional DELETE cannot, and costs O(1) writes regardless of row
     * count). The schema version is NOT bumped (data change, not schema). Recorded as
     * `deleted_from_table`. Creates a new snapshot atomically.
     */
    fun truncateTable(schemaName: String, tableName: String)

    /**
     * Legacy live-row flush, kept so compiled callers still link; it always rejects: without the
     * caller's read snapshot it could retire rows inserted after materialization.
     * [JdbcDucklakeCatalog] rejects before mutation, including empty payloads.
     * Use the four-argument [flushInlinedDataWithSnapshots] with original row/snapshot tags,
     * per-file origins, complete delete coverage and the snapshot captured BEFORE materialization.
     */
    @Deprecated("Use flushInlinedDataWithSnapshots with the caller's readSnapshotId")
    fun flushInlinedData(tableId: Long, fragments: List<DucklakeWriteFragment>, preservedRowIdStart: Long)

    /**
     * Upstream-shaped flush (`ducklake_flush_inlined_data`, v1.5). Each [files] entry holds ALL
     * inlined rows of one inlined table — live AND already-deleted — with per-row
     * `_ducklake_internal_row_id` and `_ducklake_internal_snapshot_id` (each row's original insert
     * snapshot); the entry's [FlushedInlinedFile.beginSnapshot] / [FlushedInlinedFile.partialMax] are
     * the MIN / MAX of that column, and the data file is registered BACK-DATED to them so a
     * time-travel read at any earlier snapshot still sees exactly the rows that were live then
     * (filtered by the embedded column). An entry's [FlushedInlinedFile.deleteFragment] is the
     * 3-column delete file for the rows that had been deleted while inlined, each position tagged
     * with its original deletion snapshot ([DucklakeDeleteFragment.embeddedSnapshotMin] / `Max` set;
     * the max need NOT equal the commit snapshot — no new deletion happens). The inlined rows with
     * `begin_snapshot <=` the base snapshot are then physically DELETED from the inlined tables, as
     * upstream does — their history lives on in the back-dated files.
     *
     * Each entry has its own [FlushedInlinedFile.rowIdStart]: one file is written per physical
     * inlined table/schema version, and their row-id ranges must not overlap. Combining schema
     * versions loses dropped historical fields after the inlined rows are physically removed and
     * breaks old-schema time travel. No schema-version bump; recorded as `inline_flush`.
     *
     * [existingFileDeletes] contains one snapshot-tagged replacement per existing data file with
     * inlined deletions through [readSnapshotId]. Each replacement must merge those inlined
     * positions with the file's active delete file; the catalog supersedes/schedules that old file
     * and drains matching `ducklake_inlined_delete_<tableId>` rows. Replacements for retired data
     * files (e.g. post-TRUNCATE) with no overlapping ended delete history are registered
     * end-snapshotted at the data file's `end_snapshot`. Rows newer than the caller's snapshot are
     * never drained. Any conflicting inlined insert/delete, table deletion (including TRUNCATE),
     * alteration/flush, or newer active delete file committed after [readSnapshotId] aborts the
     * operation so the caller can rematerialize from a fresh read.
     *
     * **Validation boundary:** the catalog verifies completeness, row/delete counts, row-id origins,
     * snapshot bounds, path freshness/uniqueness (across data files, delete files, and deletion-queue
     * entries), and safe delete-file history using bounded metadata queries only. It does not inspect
     * physical Parquet files, so it cannot verify embedded row payloads, per-row IDs/tags, or
     * physical delete-position sets. Because metadata summaries alone cannot distinguish true
     * position overlap between an active delete file and `ducklake_inlined_delete_<tableId>` (which
     * can arise under concurrent writers) from an omitted deletion, replacements whose `deleteCount`
     * is not equal to `prior.delete_count + inlinedDistinctPositions` (or whose active prior has a
     * `NULL` `delete_count`) fail closed with [DucklakeInvalidOperationException], leaving the
     * catalog and inline sources unchanged. Duplicate `(file_id, row_id)` entries in
     * `ducklake_inlined_delete_<tableId>` are coalesced to each position's earliest `begin_snapshot`
     * before validating extrema. Replacements targeting a data file that already has ended
     * (`end_snapshot IS NOT NULL`) delete-file history also fail closed: backdating across an ended
     * interval duplicates historical descriptors, and even adjacent promotion of a cumulative plain
     * successor into a snapshot-tagged file would re-tag positions inherited from ended predecessors
     * and break CDC (`table_deletions`) attribution. Relative output paths must stay within the
     * table's own data directory (no `..` traversal, leading `/`, or URI scheme). Bounded path
     * probes also reject common sibling-table relative collisions for absolute outputs under
     * `data_path` and non-canonical deletion-queue aliases (such as `sub/../file.parquet`, failing
     * closed if the queue holds more than 64 non-canonical paths); callers supplying custom external
     * locations or non-standard multi-segment directories, or catalogs containing pre-existing
     * non-canonical rows in `ducklake_data_file` / `ducklake_delete_file`, remain outside bounded
     * path equivalence and are the caller's responsibility.
     */
    fun flushInlinedDataWithSnapshots(
        tableId: Long,
        files: List<FlushedInlinedFile>,
        existingFileDeletes: List<DucklakeDeleteFragment>,
        readSnapshotId: Long,
    )

    /**
     * Older overload kept so compiled callers still link; it always rejects rather than inventing a
     * materialization snapshot.
     */
    @Deprecated("Pass existingFileDeletes and the caller's readSnapshotId")
    fun flushInlinedDataWithSnapshots(tableId: Long, files: List<FlushedInlinedFile>): Unit =
        throw DucklakeInvalidOperationException(
            "flushInlinedDataWithSnapshots requires the caller's readSnapshotId and existingFileDeletes",
        )

    /**
     * Older overload kept so compiled callers still link; it always rejects rather than inventing a
     * materialization snapshot. Use the four-argument overload and each [FlushedInlinedFile.rowIdStart].
     */
    @Deprecated("Use per-file FlushedInlinedFile.rowIdStart")
    fun flushInlinedDataWithSnapshots(
        tableId: Long,
        files: List<FlushedInlinedFile>,
        preservedRowIdStart: Long,
    ): Unit = throw DucklakeInvalidOperationException(
        "flushInlinedDataWithSnapshots requires the caller's readSnapshotId and per-file rowIdStart",
    )

    /**
     * Rename a table within its schema. End-snapshots the current `ducklake_table` row and
     * inserts a new version with the same table_id, uuid, and path — data files and history
     * are untouched; the table's data directory keeps its original name. Recorded as
     * `created_table:"schema"."new_name"` (upstream's vocabulary for renames, which makes a
     * concurrent CREATE of the same name a detectable collision) plus `altered_table`. Creates a new
     * snapshot atomically.
     * Fails when the target name is already taken, and rejects a `targetSchemaName` other
     * than the table's own — table data paths are schema-relative, so a cross-schema move
     * would leave the data unreachable.
     */
    fun renameTable(tableId: Long, targetSchemaName: String, newTableName: String)

    /**
     * Rename a schema. `ducklake_schema` carries a PRIMARY KEY on schema_id, so the renamed
     * schema gets a NEW schema_id (old row end-snapshotted — time travel keeps the old name)
     * and every active table/view/macro row is re-pointed to it via versioned-row
     * replacement. The new schema row keeps the OLD path, so schema-relative table paths
     * resolve unchanged and no data moves. Recorded as `dropped_schema` + `created_schema` —
     * upstream's change-type vocabulary has no schema-rename entry, and that pair yields the
     * right conflict surface. Creates a new snapshot atomically. Fails when the target name
     * is already taken.
     */
    fun renameSchema(schemaName: String, newName: String)

    /**
     * Set (or clear, with null) a table's comment: the versioned `comment` tag in
     * `ducklake_tag` keyed by the table id — the same storage upstream's COMMENT ON uses,
     * so comments round-trip cross-engine. Recorded as `altered_table`.
     */
    fun setTableComment(tableId: Long, comment: String?)

    /** The table's `comment` tag active at the snapshot, or null. */
    fun getTableComment(tableId: Long, snapshotId: Long): String?

    /**
     * Set (or clear, with null) a column's comment: the versioned `comment` tag in
     * `ducklake_column_tag` keyed by (table id, column id). Recorded as `altered_table`.
     */
    fun setColumnComment(tableId: Long, columnId: Long, comment: String?)

    /** Active column `comment` tags at the snapshot, keyed by column id. */
    fun getColumnComments(tableId: Long, snapshotId: Long): Map<Long, String>

    /**
     * Add a column to a table. Creates a new ducklake_column row with a new column_id.
     * Increments schema version. Creates a new snapshot atomically.
     * Column/field schema changes on MySQL tables with registered inline storage reject before
     * mutation: creating the next physical inline table cannot participate in the transaction.
     */
    fun addColumn(tableId: Long, column: TableColumnSpec)

    /**
     * Drop a top-level column from a table (use [dropField] for nested STRUCT fields).
     * Sets end_snapshot on the column's current row and on every
     * transitive descendant row (nested struct/list/map children at any depth), so no active row is
     * left with a dangling `parent_column`. Fails if the column is not active at the current
     * snapshot. Increments schema version. Creates a new snapshot atomically.
     * Subject to the MySQL inline-storage restriction documented on [addColumn].
     */
    fun dropColumn(tableId: Long, columnId: Long)

    /**
     * Rename a column. End-snapshots the current column row and inserts a new row
     * with the same column_id but updated column_name.
     * Supported DuckDB sort expressions are versioned with rewritten column references; unknown
     * dialects/syntax refuse before mutation. Nested renames of a sort-dependent root also refuse.
     * Increments schema version. Creates a new snapshot atomically.
     * Subject to the MySQL inline-storage restriction documented on [addColumn].
     */
    fun renameColumn(tableId: Long, columnId: Long, newName: String)

    /**
     * Change a top-level column's type (`ALTER TABLE ... ALTER COLUMN c SET DATA TYPE …`).
     * End-snapshots the current column row and inserts a new row with the same column_id but the
     * updated [newColumnType] (a DuckLake type string). Only the type changes; name, order,
     * nullability, and default are preserved. Increments schema version; creates a new snapshot
     * atomically. Widening-compatibility is validated by the caller (connector) before this runs —
     * the catalog records the change as given. Nested (struct-field) type changes are not supported.
     * Subject to the MySQL inline-storage restriction documented on [addColumn].
     */
    fun setColumnType(tableId: Long, columnId: Long, newColumnType: String)

    /**
     * Change a nested struct-FIELD's type (`ALTER TABLE ... ALTER COLUMN s.child SET DATA TYPE …`).
     *
     * [fieldPath] is the dotted path to the field, INCLUDING the top-level column name (e.g.
     * `[s, child]` for `s.child`, `[s, inner, child]` deeper). The target child column_id is resolved
     * by walking `parent_column` from the top-level column down the path (same as [dropField]).
     * End-snapshots the current child row and inserts a new row with the same column_id / order /
     * name / parent_column / nullability but the updated [newColumnType] (a DuckLake type string);
     * the "no default" sentinel is preserved. Increments schema version; creates a new snapshot
     * atomically. Widening-compatibility is validated by the caller (connector) before this runs.
     * Subject to the MySQL inline-storage restriction documented on [addColumn].
     */
    fun setFieldType(tableId: Long, fieldPath: List<String>, newColumnType: String)

    /**
     * Add a nested field to a struct column (`ALTER TABLE ... ADD COLUMN parent.child <type>`).
     *
     * [parentPath] is the dotted path to the containing struct, INCLUDING the top-level column name
     * (e.g. `[s]` for `s.child`, `[s, inner]` for `s.inner.child`). [field] is the new subfield
     * subtree (itself possibly nested). The field is inserted as a new `ducklake_column` row with
     * `parent_column` = the struct's column_id and a fresh column_id; the struct row is unchanged.
     * Increments schema version, creates a new snapshot atomically. When [ignoreExisting] is true and
     * the struct already has an active field of that name, this is a no-op (no snapshot).
     * Mutations are subject to the MySQL inline-storage restriction documented on [addColumn].
     */
    fun addField(tableId: Long, parentPath: List<String>, field: TableColumnSpec, ignoreExisting: Boolean)

    /**
     * Drop a nested field from a struct column (`ALTER TABLE ... DROP COLUMN parent.child`).
     *
     * [fieldPath] is the dotted path to the field, INCLUDING the top-level column name (e.g.
     * `[s, child]`). End-snapshots the field's `ducklake_column` row and all of its descendants.
     * Refuses the last STRUCT field, required LIST/MAP children, root-only paths and fields under
     * a partition/sort-dependent root. No snapshot or partial mutation is published on refusal.
     * Increments schema version, creates a new snapshot atomically.
     * Subject to the MySQL inline-storage restriction documented on [addColumn].
     */
    fun dropField(tableId: Long, fieldPath: List<String>)

    /**
     * Commit inserted data files to a table.
     * Creates a new snapshot with data file rows, file column stats,
     * and updated table stats.
     */
    fun commitInsert(tableId: Long, fragments: List<DucklakeWriteFragment>)

    /**
     * Register pre-existing parquet files as DuckLake data files of a table.
     * The catalog inserts `ducklake_data_file` + `ducklake_file_column_stats`
     * + `ducklake_column_mapping` / `ducklake_name_mapping` rows for each
     * fragment, dedupes identical name maps within the call (multiple files with the
     * same parquet schema share one `mapping_id`), and records a
     * `tables_inserted_into` snapshot change — same as a normal INSERT, so the
     * existing conflict matrix catches add_files × dropTable / × dropColumn races
     * for free.
     *
     * Fragments are expected to carry `pathIsRelative=false` and an absolute
     * file path. Mirrors upstream's `ducklake_add_data_files` (its
     * `created_by_ducklake=false` flag has no on-disk column in our schema —
     * the difference is observable only via the presence of a name-map row).
     */
    fun commitAddFiles(tableId: Long, fragments: List<DucklakeWriteFragment>)

    /**
     * Commit delete files for a table. Creates a new snapshot with `ducklake_delete_file` rows.
     * `ducklake_table_stats.record_count` is NOT decremented — it is the gross row count (see
     * [getTableStats]); live counts come from [getLiveRowCount].
     *
     * Each fragment's delete file is **cumulative** for its data file: the caller unioned the
     * positions of the delete file that was active when it planned the DELETE (at [readSnapshotId])
     * with the newly deleted positions, and this commit end-snapshots that prior file. A delete file
     * committed by ANOTHER writer for the same data file between [readSnapshotId] and this commit
     * would therefore be superseded by a file that does NOT contain its positions — resurrecting
     * those rows. The commit aborts with a non-retryable [LogicalConflictException] if any touched
     * data file has a delete file with `begin_snapshot > readSnapshotId` (or a recorded
     * `partial_max > readSnapshotId`, upstream's consolidated shape); the caller must re-plan from
     * the current snapshot. Mirrors upstream, whose delete conflict check runs against the
     * transaction's read snapshot (`ducklake_transaction_state.cpp` `transaction_snapshot`).
     *
     * @param readSnapshotId the snapshot the caller read the data files and their active delete
     *   files at (the table handle's snapshot in an engine).
     */
    fun commitDelete(tableId: Long, deleteFragments: List<DucklakeDeleteFragment>, readSnapshotId: Long)

    /**
     * Legacy form kept so compiled callers still link. [JdbcDucklakeCatalog] rejects it before mutation because
     * a commit-time snapshot cannot detect deletes committed after the caller materialized its files.
     * Supply the actual planning snapshot to the three-argument [commitDelete].
     */
    @Deprecated("Pass the planning read snapshot so concurrent deletes on the same data file are detected")
    fun commitDelete(tableId: Long, deleteFragments: List<DucklakeDeleteFragment>)

    /**
     * Atomically commit both delete files and inserted data files in a single snapshot. Used for
     * UPDATE (delete old rows + insert new rows) and MERGE operations. The delete half carries the
     * same newer-delete guard as [commitDelete] against [readSnapshotId].
     */
    fun commitMerge(
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        insertFragments: List<DucklakeWriteFragment>,
        readSnapshotId: Long,
    )

    /**
     * Legacy form kept so compiled callers still link; [JdbcDucklakeCatalog] rejects it, as it does the
     * snapshotless [commitDelete]. Supply the actual planning snapshot to the four-argument overload.
     */
    @Deprecated("Pass the planning read snapshot so concurrent deletes on the same data file are detected")
    fun commitMerge(
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        insertFragments: List<DucklakeWriteFragment>,
    )

    /**
     * Compaction primitive: atomically register the merged [fragments] (begin = the new snapshot)
     * and **end-snapshot** the source data files in [sourceDataFileIds] (and any active delete file
     * attached to them) at that same new snapshot — the non-partial / Iceberg-style `optimize` /
     * `rewrite_data_files` shape. The materialization and history contract follows below.
     *
     * Contract: the merged fragments must hold **exactly the live rows** of the retired sources
     * (deletes already applied) and carry each row's original DuckLake row id in an embedded
     * `_ducklake_internal_row_id` column (upstream `rewrite_data_files` always writes it, since
     * applied deletes leave gaps). Row identity is therefore PRESERVED: the merged files are
     * registered with NULL `row_id_start` and `next_row_id` is NOT advanced — a
     * compaction allocates no new row ids. `ducklake_table_stats` is brought in line with the new
     * file set: gross `record_count` and `file_size_bytes` change by (Σmerged − Σretired) — the
     * retired sources' deleted rows leave the gross count here — and the per-column global bounds
     * are rebuilt from the surviving files' per-file stats (upstream `RecomputeGlobalStatsAfterRewrite`).
     * If live inlined rows remain, all global column-stat rows are removed instead of publishing
     * incomplete bounds or retaining stale extrema that DuckDB might now treat as exact. The retired
     * source/delete files are NOT physically
     * removed here; time-travel still resolves them via `[begin,end)` liveness until
     * `expire_snapshots` → `cleanup_old_files` reclaims them.
     *
     * Recorded as `DeletedFromTable(sourceDataFileIds)` + `InsertedIntoTable(mergedColumnIds)`, so
     * the existing conflict machinery applies with no spec-locked changes: a concurrent commit that
     * end-snapshotted any source between the caller's read and this commit aborts non-retryably
     * (the read is stale), and a concurrent drop/alter of the table aborts too.
     *
     * [readSnapshotId] is the snapshot the caller read the source rows at. A concurrent DELETE/MERGE
     * adds a delete file to a source **without** end-snapshotting the data file, so the active-file
     * check alone would NOT catch it — the merged file (built before that delete) would resurrect
     * the deleted rows. We therefore additionally abort non-retryably if any delete file referencing
     * a source has `begin_snapshot > readSnapshotId` (or a newer `partial_max`), or a native
     * *inlined* file deletion on a source has `begin_snapshot > readSnapshotId`. The lazy dynamic
     * delete table is checked in bounded queries before mutation on every attempt. Unknown owner/
     * snapshot identities reject rather than claim the output is safe. Deletions already included
     * in the planning snapshot remain supported; the caller must apply them to the output.
     *
     * No-op if [sourceDataFileIds] or [fragments] is empty.
     */
    fun rewriteDataFiles(
        tableId: Long,
        sourceDataFileIds: Set<Long>,
        fragments: List<DucklakeWriteFragment>,
        readSnapshotId: Long,
    )

    /**
     * Partial-emitting ("merge_adjacent") compaction primitive — the variant that reclaims sources
     * IMMEDIATELY. Each [mergedFiles] entry physically carries a
     * per-row `_ducklake_internal_snapshot_id` column (each row tagged with its source file's
     * begin_snapshot), so it serves time-travel reads across `[beginSnapshot, now]` on its own; it is
     * registered **back-dated** to that entry's `beginSnapshot` with its `partialMax`. The source
     * files are **deleted from the catalog entirely** (their `ducklake_data_file` + stats +
     * delete-file + partition-value + variant-stats rows) and scheduled for physical deletion — NOT
     * end-snapshotted. Mirrors upstream `DuckLakeMetadataManager::WriteMergeAdjacent`.
     *
     * Multiple merged files cover partitioned tables (one+ per partition) and size-bounded output.
     * Outputs must also embed each row's original absolute `_ducklake_internal_row_id`; they are
     * registered with NULL `row_id_start`, since a source minimum cannot describe arbitrary output
     * order or gaps. Both rewrite variants require the existing `next_row_id` allocator.
     * Contract: every source must be NON-partial (`partial_max IS NULL`) so each source's rows share
     * one origin snapshot (its begin), and have NO delete-file history or inlined deletions. The merged
     * files must preserve every source row; live-only output from a delete-bearing source would erase
     * pre-delete history. Use [rewriteDataFiles] to apply deletes while retaining historical sources.
     * Active-source, non-partial, and delete-free eligibility are checked before mutations on every
     * attempt. Ineligible sources are rejected without retry; a delete file committed after
     * [readSnapshotId] is a non-retryable logical conflict. No-op if either argument is empty.
     */
    fun rewriteDataFilesPartial(
        tableId: Long,
        sourceDataFileIds: Set<Long>,
        mergedFiles: List<PartialMergedFile>,
        readSnapshotId: Long,
    )

    // ==================== View operations ====================

    /**
     * List all views in a schema at the given snapshot, each with its active tags.
     * One catalog query (view rows LEFT JOIN `ducklake_tag`), never one per view.
     */
    fun listViews(schemaId: Long, snapshotId: Long): List<DucklakeView>

    /**
     * Get a specific view by name at the given snapshot, with its active tags.
     */
    fun getView(schemaName: String, viewName: String, snapshotId: Long): DucklakeView?

    /**
     * Create a new view. One snapshot: the `ducklake_view` row (with `column_aliases`
     * encoded as the spec quoted list via [DucklakeQuotedList]) and one `ducklake_tag`
     * row per entry of [tags] (`object_id = view_id`), all beginning at the new snapshot.
     *
     * @param columnAliases output column names; may be empty. Never pass engine-specific
     *   payloads here — upstream parses this column at catalog load and fails the whole
     *   catalog if it isn't a quoted list.
     * @param tags engine metadata to attach. Use [DucklakeView.COMMENT_TAG_KEY] for the
     *   view comment (interoperable with upstream `COMMENT ON VIEW`); namespace everything
     *   else (e.g. `trino.column_types`). Null values are skipped.
     */
    fun createView(
        schemaName: String,
        viewName: String,
        sql: String,
        dialect: String,
        columnAliases: List<String>,
        tags: Map<String, String?>,
    )

    /**
     * Rename an existing view, optionally moving it across schemas.
     * Preserves view identity (view_id/view_uuid) — and therefore its tags — and
     * creates a new snapshot atomically.
     */
    fun renameView(sourceSchemaName: String, sourceViewName: String, targetSchemaName: String, targetViewName: String)

    /**
     * Replace the active view definition while preserving view identity. The view row is
     * end-snapshotted and re-inserted with the new sql/dialect/aliases, and the view's
     * tags are replaced wholesale by [tags] (existing tags absent from [tags] are
     * end-snapshotted; null values are skipped). One snapshot.
     */
    fun replaceViewMetadata(
        schemaName: String,
        viewName: String,
        sql: String,
        dialect: String,
        columnAliases: List<String>,
        tags: Map<String, String?>,
    )

    /**
     * Versioned compare-and-set form of [replaceViewMetadata]. Replaces the view definition and
     * tags only if `(schemaName, viewName)` still satisfies [precondition]: it must resolve to
     * [ViewMetadataPrecondition.expectedViewId], retain [ViewMetadataPrecondition.expectedBeginSnapshot]
     * when supplied, and have no view-row, tag, or `altered_view` change after
     * [ViewMetadataPrecondition.readSnapshotId].
     *
     * Throws [DucklakeEntityNotFoundException] when the schema or view name is absent at the
     * current snapshot. Throws non-retryable [LogicalConflictException] on any precondition
     * mismatch. Throws [DucklakeInvalidOperationException] when
     * [ViewMetadataPrecondition.readSnapshotId] is newer than the current snapshot. Unrelated
     * concurrent commits that advance the catalog snapshot without modifying this view succeed
     * normally.
     */
    fun replaceViewMetadata(
        schemaName: String,
        viewName: String,
        sql: String,
        dialect: String,
        columnAliases: List<String>,
        tags: Map<String, String?>,
        precondition: ViewMetadataPrecondition,
    )

    /**
     * Atomically set (or clear, when [tagValue] is null) a single tag [tagKey] on an existing view
     * while retaining its current SQL, dialect, column aliases, and all other tags.
     *
     * Enforces [precondition] inside the write transaction before modifying `ducklake_tag`:
     * `(schemaName, viewName)` must still resolve to [ViewMetadataPrecondition.expectedViewId],
     * retain [ViewMetadataPrecondition.expectedBeginSnapshot] when supplied, and have no view-row,
     * tag, or `altered_view` change after [ViewMetadataPrecondition.readSnapshotId].
     *
     * Only the requested [tagKey] row in `ducklake_tag` is end-snapshotted and (when [tagValue] is
     * non-null) re-inserted at the new snapshot; the `ducklake_view` row and all other tags remain
     * untouched. Bumps `schema_version` and records `altered_view`, matching upstream
     * `COMMENT ON VIEW`.
     *
     * Throws [DucklakeEntityNotFoundException] when the schema or view name is absent at the
     * current snapshot. Throws non-retryable [LogicalConflictException] on any precondition
     * mismatch. Throws [DucklakeInvalidOperationException] when
     * [ViewMetadataPrecondition.readSnapshotId] is newer than the current snapshot. Unrelated
     * concurrent commits that advance the catalog snapshot without modifying this view succeed
     * normally.
     */
    fun setViewTag(
        schemaName: String,
        viewName: String,
        tagKey: String,
        tagValue: String?,
        precondition: ViewMetadataPrecondition,
    )

    /**
     * Drop an existing view. One snapshot: end-snapshots the view row and all of its
     * active tags.
     */
    fun dropView(schemaName: String, viewName: String)

    /**
     * Runs [action] with every read on the CURRENT THREAD pinned to one catalog connection holding a
     * read-only, snapshot-isolated transaction (REPEATABLE READ on PostgreSQL / MySQL; DuckDB
     * transactions are snapshot-isolated by nature), then releases it. Without this, each read
     * method checks out its own pooled connection in autocommit mode, so a planning pass such as
     * `currentSnapshotId` → [getDataFiles] → [findDataFileIdsInRange] → [getFilePartitionValues] can
     * straddle a concurrent commit. Row versioning makes that harmless for ordinary commits, but
     * physically destructive ones — [expireSnapshots], [rewriteDataFilesPartial] (which deletes its
     * source rows), a snapshot-tagged DELETE (which deletes the superseded delete-file row), an
     * upstream-shaped flush (which deletes inlined rows) — can make two reads disagree on the file
     * set and drop a file from a plan. Upstream reads all metadata of a transaction on one
     * connection (`DuckLakeTransaction`); this is the equivalent envelope.
     *
     * Semantics:
     *  - the snapshot is taken at the first statement inside [action]; everything the block reads
     *    afterwards (on this thread) reflects that instant, so read `currentSnapshotId` first and pass
     *    it to the other reads;
     *  - nested calls reuse the outer session;
     *  - PostgreSQL / MySQL must establish read-only REPEATABLE READ before [action] is invoked,
     *    including legacy-format sessions. A failed/unsupported setting propagates; the action
     *    is not run with weaker isolation. The owned connection is returned on setup failure;
     *  - **writes are refused** inside a session with [DucklakeInvalidOperationException]: a read
     *    session is for planning, and a write's own reads must see the latest state;
     *  - the returned objects are plain values and remain valid after the block.
     */
    fun <T> readSession(action: java.util.function.Supplier<T>): T

    /**
     * Close any resources (JDBC connections, etc)
     */
    override fun close()
}
