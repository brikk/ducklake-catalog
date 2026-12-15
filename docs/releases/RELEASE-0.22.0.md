# DuckLake catalog 0.22.0 — decoded map keys and exact inline timestamps

Use `0.22.0` together for `ducklake-catalog`, its `test-fixtures`,
`ducklake-test-corpus-replay`, and `slt-format`. The libraries still target Java
17 or newer with application-supplied JDBC drivers; building requires JDK 25.
The maintained versions remain DuckDB 2.0.1, DuckDB JDBC 2.0.1.0, and optional
direct Java Quack JDBC 0.14.0.

## Decoded inline values

- **Map keys:** Decoded inline reads, including change data capture (CDC) and
  flush history, reject null keys and duplicate keys under DuckDB equality with
  `DucklakeCatalogCorruptionException`. Equivalent keys include BLOBs with the
  same bytes, numerically equal DECIMALs, floating-point signed zero and NaN,
  and intervals that DuckDB compares as equal. Equality is recursive for lists,
  structs, and maps. Map entry order participates in key equality even inside
  composite keys: two maps with the same entries in different orders can both
  be distinct keys. Native legacy projections bypass JDBC map materialization
  where it would collapse those keys.
- **Timestamps:** Native DuckDB-backed decoded reads project local timestamps as
  calendar-independent wall-clock values. Zoned timestamps are projected from
  exact UTC epoch ticks rather than the session calendar's formatted timestamp.
  Decoded values preserve their supported microsecond or nanosecond precision,
  including nested leaves, historical dates and values in JVM daylight-saving
  gaps. The legacy raw JDBC representations are unchanged.
- **Retained from 0.21:** Nested BLOB leaves validate escapes at both the outer
  quote and byte decoding layers. Malformed or truncated escapes fail with
  `DucklakeCatalogCorruptionException`; valid byte escapes such as `\x5Cx0`
  still decode to the literal bytes of `\x0`. Both float widths accept
  case-insensitive `+nan` and `-nan`. `REAL` text parses directly at binary32
  precision, avoiding double-rounding through `Double` and retaining overflow
  checks.

## Current defaults and upgrading

The [0.21 current-default contract](RELEASE-0.21.0.md#current-column-default-metadata)
is retained. `DucklakeColumn.currentDefault()` classifies current INSERT
defaults as `NONE`, `LITERAL`, `EXPRESSION`, or `UNKNOWN`, separately from
historical `initialDefault`. Expressions are returned as SQL with their dialect,
without evaluation. Admitted pre-0.4 catalogs use a bounded metadata probe to
project NULL for missing default type or dialect columns; 0.4 and later require
those columns. The three properties are available in ordinary column reads,
column history and opt-in 1.1 planning reads.

`DucklakeColumn` retains the 10-argument compatibility constructor and omits
null default fields in JSON. The `copy(...)`, `copy$default(...)`, and Kotlin
default-argument constructor signatures changed in 0.21. **Recompile callers
of those signatures built against 0.20.0 or earlier before adopting 0.22.0.**
The `copy(...)` change also applies to Java callers. Match catalog and connector
builds on coordinators and workers.

## Verification and rollout scope

The [release workflow](https://github.com/brikk/ducklake-catalog/actions/runs/49462909598)
passed the full upstream corpus gate (`-Dducklake.corpus.dirs=all`) on the tagged
revision after local preparation.
The default six-directory starter replay discovered 147 files, ran 128, and
skipped 19 under existing harness rules. It passed 2,666 records with zero
record failures or skips.
The [0.21 result](RELEASE-0.21.0.md#known-upstream-jdbc-limitation) of 19,881
passes, 12 harness skips, and six native JDBC `TIME '24:00:00'` conversion
failures is historical. The existing coordinate-and-diagnostic-specific
[upstream watch](../../dev-docs/TODO-UPSTREAM-FOLLOWUPS-2026-10-13.md#end-of-day-time-watch)
for [duckdb-java#448](https://github.com/duckdb/duckdb-java/issues/448) is
unchanged. Passing the gate does not imply lossless endpoint support.

DuckLake 1.0 remains the write format. The [limited opt-in final-1.1
reader](../READING-1.1.md) keeps its existing admission boundaries. Final-1.1
writes and automatic migration remain disabled; this release does not qualify a
final-1.1 rollout.

See the [consumer notes](../../dev-docs/CONSUMER-NOTES-0.22.md) and
[compatibility guide](../COMPATIBILITY.md) for adoption details.
