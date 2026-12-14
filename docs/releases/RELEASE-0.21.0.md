# DuckLake catalog 0.21.0 — current column defaults and strict inlined decoding

Use `0.21.0` together for `ducklake-catalog`, its `test-fixtures`,
`ducklake-test-corpus-replay` and `slt-format`. The runtime remains Java 17 or
newer with application-supplied JDBC drivers, and building this repository
requires JDK 25. The maintained engine remains DuckDB 2.0.1 / JDBC 2.0.1.0 with
optional direct Java Quack JDBC 0.14.0.

## Current column default metadata

- `DucklakeColumn` now exposes `defaultValue`, `defaultValueType` and
  `defaultValueDialect`, together with `currentDefault(): DucklakeColumnDefault`
  (`DucklakeColumnDefaultKind`: `NONE`, `LITERAL`, `EXPRESSION`, `UNKNOWN`),
  populated coherently across `getTableColumns`, `getAllColumnsWithParentage`,
  `listColumnVersionsPage`, and opt-in 1.1 planning reads.
- `currentDefault()` is distinct from `initialDefault`: `initialDefault`
  remains the historical backfill projected for rows written before the column
  existed, whereas `ALTER TABLE ... SET/DROP DEFAULT` updates current INSERT
  default metadata without changing `initial_default`.
- Classification fails closed on unrecognized `default_value_type` values or
  null expression text (`UNKNOWN`). With literal, empty, or absent type
  metadata, uppercase `"NULL"` and SQL NULL mean `NONE`; lowercase `"null"`
  and `""` remain `LITERAL`. `EXPRESSION` returns raw SQL text plus `dialect`
  without evaluating SQL.
- **Pre-0.4 fallback:** admitted pre-0.4 catalogs (`0.1`, `0.2`, `0.3-dev1`,
  `0.3`) perform a single bounded catalog-metadata probe (cached per pinned
  `readSession`) and project NULL when `default_value_type` or
  `default_value_dialect` is absent while still reading `default_value`.
  Maintained `0.4+`, `1.0`, and `1.1` catalogs require the physical columns
  directly without probing.

## Upgrading and Kotlin binary compatibility

- `DucklakeColumn` retains its 10-argument Java/Kotlin compatibility
  constructor and omits null default fields in JSON (`@JsonInclude(NON_NULL)`),
  preserving legacy JSON wire shapes when default metadata is absent. The
  0.21.0 reader accepts older JSON; older consumers of populated 0.21.0 JSON
  need to tolerate the new fields.
- Adding three trailing properties to the `DucklakeColumn` Kotlin `data class`
  changes Kotlin's generated `copy(...)`, `copy$default(...)`, and primary
  constructor `$default(...)` synthetic JVM signatures. **Kotlin callers that
  use `DucklakeColumn.copy(...)` or omitted default arguments compiled against
  `0.20.0` or earlier must be recompiled against `0.21.0`.** The `copy(...)`
  signature change also affects Java callers of that method. Deploy matching
  catalog and connector builds on every coordinator and worker.

## Strict nested BLOB, signed NaN, and binary32 REAL decoding

- **Strict nested BLOB validation:** both outer quote parsing
  (`readQuotedBlob`) and byte decoding (`InlinedValues.decodeBlobText`) reject
  malformed BLOB escapes (truncated `\x0`, bare `\x`, trailing `\`, non-hex or
  signed `\xNN`, uppercase `\X`, and unknown escapes) with
  `DucklakeCatalogCorruptionException` across `readInlinedDataDecoded`,
  `getInlinedChangesBetweenDecoded`, and flush-history reads. Valid `\\`, `\'`,
  printable ASCII, and `\xHH` payloads (including DuckDB's `\x5Cx0` encoding of
  literal `\x0` bytes) remain preserved.
- **Signed NaN:** float32 (`REAL`) and float64 (`DOUBLE`) text decoding accepts
  case-insensitive DuckDB signed NaN spellings (`+nan`, `-nan`) alongside `nan`.
- **Binary32 REAL parsing:** float32 text now parses directly at IEEE binary32
  precision via `String.toFloat()` instead of parsing to `Double` and casting,
  avoiding double-rounding while retaining finite and overflow checks.

## Retained 0.20 behavior and verification boundaries

- All `0.20.0` [bounded cleanup](../FILE-REFERENCE-NAMESPACES.md),
  [active-file paging](../READ-FILE-PAGES-1.1.md), snapshot-scoped partition
  pages, bounded by-ID name maps, and view/tag/comment/layout limits are
  retained unchanged. Read-session cancellation checks now also guard column
  and version-history reads.
- This release does **not** claim final DuckLake 1.1 rollout readiness:
  DuckLake 1.1 writes and automatic migration remain disabled, and the opt-in
  [final-1.1 reader](../READING-1.1.md) remains limited.

## Approved exact TIME24 exception

The owner approved the same narrow conversion exception for this release. The
aligned full upstream corpus passed **19,881 records** and had exactly these six
failures, all caused by DuckDB JDBC 2.0.1.0 rejecting `TIME '24:00:00'` during
native result conversion:

- `data_inlining/data_inlining_types.test:36`
- `data_inlining/data_inlining_types.test:46`
- `data_inlining/data_inlining_types.test:53`
- `types/all_types.test:32`
- `types/all_types.test:42`
- `types/all_types.test:49`

Twelve records were skipped by existing harness rules, and no other failures
were accepted. No corpus data or expected values were skipped or rewritten. The
production `LocalTime` contract still rejects the endpoint; this exception does
not claim lossless TIME24 support or provide a waiver for any other failure.
See [duckdb-java#448](https://github.com/duckdb/duckdb-java/issues/448) for the
upstream representation issue.

See the [consumer notes](../../dev-docs/CONSUMER-NOTES-0.21.md) and
[compatibility guide](../COMPATIBILITY.md) for adoption details.
