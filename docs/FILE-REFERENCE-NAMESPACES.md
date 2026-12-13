# File-reference namespaces

`listReferencedFilePaths(tableId)` is a deprecated, unbounded compatibility API,
**not an orphan-detection known set**. Its result intentionally retains the old raw
values and JVM descriptor:

- Data/delete paths belong to the requested table, including historical rows.
  Relative paths resolve against that table's storage directory.
- Scheduled paths belong to the whole catalog, not that table. Relative paths
  resolve against the catalog-global `data_path`.
- `DucklakeFilePathRef` does not identify which namespace an entry came from.
  There is no generally correct common base for this mixed list. Do not infer a
  namespace from the path text or resolve every entry against a table directory.

For example, a scheduled `main/t/a.parquet` belongs at
`<data_path>/main/t/a.parquet`, not
`<data_path>/main/t/main/t/a.parquet`. Absolute paths stay absolute.

## Bounded maintenance APIs

Use `listRetainedFileReferencePage(kind, afterFileId, limit)` for retained
data/delete references. Each entry carries its full schema/table/file hierarchy,
including dropped-but-unexpired owners. Use a pinned `readSession` for related
pages. Relative file → table → schema paths ultimately resolve against the
catalog root. Preserve absolute components; do not guess missing hierarchy.
Retained pages fail closed on `NULL`, negative, or duplicate file IDs (including
duplicates straddling page boundaries) rather than silently skipping rows.

Use `listScheduledFileReferencePage(after, limit)` for bounded full-queue
scheduled **ownership** (`DucklakeScheduledFileReference(dataFileId, path,
pathIsRelative)`). It returns all queued ownership in
`ducklake_files_scheduled_for_deletion`, including young/future and undated
(`schedule_start IS NULL`) rows, using a deterministic exclusive keyset cursor
across repeated `data_file_id`s. Comparison, deduplication of identical triples,
and ordering are byte-sensitive on exact UTF-8 path bytes (preserving case,
Unicode normalization, and trailing spaces regardless of database collation) and
use a fixed-width SHA-256 tie-breaker so MySQL's `max_sort_length` prefix
truncation cannot drop long shared-prefix paths across pages. Relative paths
always resolve against the catalog root (`getCleanupDataPath()`), never against
a table directory. `NULL`, negative, empty, or oversized ownership rows fail
closed.

Use `listScheduledFilePage(olderThan, after, limit)` for paginated
age-eligible scheduled-deletion planning (`schedule_start` strictly before
`olderThan`), returning distinct exact `(scheduleStart, dataFileId, path,
pathIsRelative)` tuples via a deterministic exclusive keyset cursor. It enables
full planning, dry-run equivalence, and starvation-free continuation without
mutating between pages, reusing the same byte-sensitive UTF-8/SHA-256 identity
ordering and primary group-window bounding as `listScheduledFileReferencePage`.

Use `listProtectedScheduledFileReferencePage(olderThan, after, limit)` for
queued ownership still protected at `olderThan` (`schedule_start IS NULL` or
`schedule_start >=` the exact cutoff). Never compute protected scheduled paths
by subtracting `listScheduledFilePage` from all-age distinct
`listScheduledFileReferencePage`: when an older eligible row and a younger or
undated row share the same path (even with the same `data_file_id`), distinct
all-age subtraction drops the protected identity. Pass the **same** stable
`olderThan` cutoff across all pages of a sweep and across paired
`listScheduledFilePage` + `listProtectedScheduledFileReferencePage` reads inside
one pinned `readSession`.

Use `listScheduledFileBatch(olderThan, limit)` for a single age-eligible
scheduled-deletion batch. Its relative paths always resolve against the catalog
root. This is a bounded candidate batch with timestamps for
`removeSelectedScheduledFiles`, **not a paginated listing of the whole queue**:
repeating it without removing rows returns the same candidates and omits younger
or undated entries.

All bounded maintenance APIs bound SQL rows (`1..DucklakeCleanupLimits.MAX_BATCH_SIZE`)
and transferred path lengths (`<= DucklakeCleanupLimits.MAX_PATH_LENGTH` = 16,384
**Unicode code points** / scalar values, matching SQL `CHAR_LENGTH`/`SUBSTRING`
and JVM `String.codePointCount`, <= 65,536 UTF-8 bytes, rejecting unpaired UTF-16
surrogates), and reject MySQL `TINYINT(1)` boolean flags outside `0..1`. Multi-stage
public page APIs automatically pin even a single unpinned call in a short
`readSession` (while preserving the opt-in 1.1 requirement that callers explicitly
open `readSession`). Global invalidity probes run once per pinned `readSession`
and always run on unpinned direct/resumed calls; scheduled keyset queries first
bound primary `(data_file_id)` or `(schedule_start, data_file_id)` groups before
hashing paths. Legacy cleanup reads also remain subject to catalog format
admission (default readers refuse stored 1.1; opt-in 1.1 legacy readers refuse
nested-schema history and require the dedicated `DucklakeHierarchyReader` API).
Consumers must still run related pages inside a pinned `readSession`, enforce
aggregate traversal budgets, validate resolved identities before any physical
deletion, and coordinate concurrent writers/imports separately. Do not replace a
bounded query with an unbounded fetch followed by an in-memory limit.

`listAllReferencedFiles()` separates table and scheduled namespaces correctly and
includes dropped-but-unexpired owners, but remains an **unbounded** compatibility
API. Connector migration from `listAllReferencedFiles()` to bounded retained and
scheduled-ownership pages remains separate follow-up work.

## Known consumer source audit

At Trino `3385429` and Doris `4efd9bc`, neither production orphan implementation
calls `listReferencedFilePaths`. Both use `listAllReferencedFiles`, resolving
scheduled paths against the catalog root separately from table files.

Trino queued cleanup uses `listScheduledFileBatch` and retained-reference pages.
Doris queued cleanup still uses the old unbounded scheduled-file listing. Both
orphan implementations still use the unbounded catalog-wide listing. These are
explicit bounded-maintenance adoption follow-ups, not resolved by deprecating the
per-table API. This catalog change neither edits connectors nor qualifies a new
dependency bundle, performs physical cleanup, or enables DuckLake 1.1 writes.
