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

Use `listScheduledFileBatch(olderThan, limit)` for age-eligible scheduled-deletion
candidates. Its relative paths always resolve against the catalog root. This
is a bounded candidate batch with timestamps for `removeSelectedScheduledFiles`,
**not a paginated listing of the whole queue**: repeating it without removing
rows returns the same candidates and omits younger or undated entries.

All bounded maintenance APIs bound SQL rows (`1..DucklakeCleanupLimits.MAX_BATCH_SIZE`)
and transferred path lengths (`<= DucklakeCleanupLimits.MAX_PATH_LENGTH`).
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
