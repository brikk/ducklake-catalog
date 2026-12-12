# DuckLake catalog 0.19.0

Upgrade the catalog, its test fixtures, `ducklake-test-corpus-replay` and
`slt-format` together. Applications supply their JDBC drivers. Published
libraries target Java 17; use JDK 25 to build this repository.

## Known limitation: end-of-day TIME

DuckDB JDBC 2.0.1.0 cannot convert `24:00:00` to Java `LocalTime`
([duckdb-java#448](https://github.com/duckdb/duckdb-java/issues/448)).
Do not treat this value as midnight. Six records in the full upstream corpus
still fail in `data_inlining/data_inlining_types.test` and `types/all_types.test`.
For this experimental release only, publication accepts those exact failures.
Replay still executes and reports them as failures; no values or upstream
expectations are replaced. Regular checks and later releases remain strict.

## Before upgrading

- The maintained engine is DuckDB **2.0.1** (JDBC **2.0.1.0**). Replay brings
  this driver to the test runtime. Check the resolved version in each connector.
- Initialize writable lakes with `DUCKLAKE_VERSION '1.0', AUTOMATIC_MIGRATION FALSE`.
  The limited [1.1 reader](../READING-1.1.md) remains opt-in. This release does
  not enable 1.1 writes or migrate existing catalogs.
- Prefer Java Quack JDBC **0.14.0** (`jdbc:quack://`). The native Quack route
  (`jdbc:duckdb:quack://`) supports legacy access, but rejects opt-in 1.1
  reads before connecting because native metadata-only READ_ONLY is unavailable.

## Data integrity

Flush checks per-schema materialization, including historical row versions and
delete coverage, before draining inline data. A replacement that cannot preserve
deletion history is refused. Rewrites check source visibility and partial-output
coverage. DELETE and MERGE reject duplicate targets, incomplete embedded snapshot
pairs and newer inline deletions on touched files. INSERT and ANALYZE guard
against missing allocator state and collisions with retained row-ID ranges.
See [materialization requirements](../MATERIALIZATION-SNAPSHOTS.md) for the
writer's obligations and when to replan.

## Reads and maintenance

- Live counts use SQL aggregates and session-local caching. Bounded history,
  registration and partition metadata lookups support incremental planning.
  Change-feed deletion records expose the backing data-file ID.
- Strict nested reads preserve explicit NULLs and reject malformed or duplicate
  keys. Absent footer hints are valid. TIMETZ bounds use DuckDB's offset
  tie-breaker, and contradictory ranges disable pruning.
- Expiry reports actual deleted snapshots, retains conflict history, and
  cleans up expired inline deletion records with their owning files. Check
  `cleanupComplete` and resume bounded maintenance until it returns true.

See [consumer notes](../../dev-docs/CONSUMER-NOTES-0.19.md) and
[compatibility](../COMPATIBILITY.md) for the supported read and transport scope.
