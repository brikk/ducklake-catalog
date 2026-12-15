# DuckLake catalog 0.23.0 — bounded legacy inline CDC

Use `0.23.0` together for `ducklake-catalog`, its `test-fixtures`,
`ducklake-test-corpus-replay`, and `slt-format`. The libraries target Java 17
or newer and use application-supplied JDBC drivers. Building requires JDK 25.
The maintained versions remain DuckDB 2.0.1, DuckDB JDBC 2.0.1.0, and optional
direct Java Quack JDBC 0.14.0.

## DuckLake 1.0 change pages

- `getInlinedChangesBetweenDecodedPage` now supports stored format 1.0. It uses
  SQL-limited keyset pages ordered by `(rowId, beginSnapshot)` for one physical
  inline schema version. The inclusive window covers row versions whose begin
  or end snapshot falls within it, including versions inserted and deleted
  within the window. It retains legacy CDC's source-era values and NULL fill
  for columns absent from that source schema. An empty column list returns
  identities and lifetimes without payload.
- `getInlinedFileDeletesBetweenPage` now supports stored format 1.0. It uses
  SQL-limited pages ordered by `(dataFileId, position, snapshotId)`. Ledger
  discovery, layout validation and reads follow the schema that owns
  `ducklake_data_file`, including when the catalog is found through a search
  path. A same-named ledger elsewhere cannot shadow it. Expiry cleanup uses
  the same owning-schema lookup.
- Both APIs require an owned `readSession`. Continue with the last returned
  key and the same window and projection. See the [paging contract](../COMPATIBILITY.md#sql-limited-legacy-cdc-and-positional-inline-deletes-0230)
  for limits and termination.

## Contracts carried forward

`DucklakeColumn.currentDefault()` classifies current INSERT defaults as
`NONE`, `LITERAL`, `EXPRESSION`, or `UNKNOWN`, separately from historical
`initialDefault`. Expression SQL and dialect are returned without evaluation.
The bounded pre-0.4 fallback for missing default type and dialect fields
remains in place. The 10-argument compatibility constructor is retained;
callers built against 0.20.0 or earlier that use `copy(...)`, `copy$default(...)`,
or the Kotlin default-argument constructor must recompile.

The [0.22 decoded-value contract](RELEASE-0.22.0.md#decoded-inline-values)
also applies to the new legacy CDC pages. Null and DuckDB-equal duplicate map
keys fail as corruption; map entry order participates in equality even within
composite keys. On native DuckDB-backed paths, decoded local timestamps keep
their wall-clock fields and decoded zoned timestamps use exact UTC ticks at the
supported precision, including nested values. Strict nested BLOB decoding,
signed NaN support and direct binary32 `REAL` parsing carry forward. Legacy
raw JDBC representations are unchanged.

## Verification and rollout scope

The local release-preparation checks cover the maintained JVM suites, default
starter corpus replay, Java 17 classfile compatibility, and local publication
metadata. Full-corpus and publication gates are part of the separate
[release workflow](../../dev-docs/RELEASING.md).

DuckLake 1.0 remains the write format. The [limited opt-in final-1.1 reader](../READING-1.1.md)
retains its existing admission boundaries. Final-1.1 writes and automatic
migration remain disabled. This release does not qualify a final-1.1 rollout.

See the [consumer upgrade notes](../../dev-docs/CONSUMER-NOTES-0.23.md) for
adoption details.
