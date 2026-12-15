# 0.21 current column defaults and strict inlined decoding

Upgrade `ducklake-catalog`, its `test-fixtures`, `ducklake-test-corpus-replay`
and `slt-format` together to `0.21.0`, and deploy matching builds on every
coordinator and worker before using the new APIs. Qualify published artifacts
independently of local release preparation. DuckLake 1.1 writes and automatic
migration remain disabled; this release makes no final-1.1 rollout readiness
claim and no full upstream corpus claim.

## Maven Central receipt

[Release workflow](https://github.com/brikk/ducklake-catalog/actions/runs/49426423695)
for `v0.21.0` at `4af8374c0d7217ad16f2fde3c1ea682c4b4a3e43`.
On 2026-12-15 all three Maven Central POMs and Gradle module descriptors
matched the release coordinates. The four downloaded JARs matched the staged
build byte-for-byte and their published SHA-256 entries:

```text
4f67a80b94d1405cb498d221d2f3960252a1ac4e24f7f6ed567602ae7066821d  ducklake-catalog-0.21.0.jar
2103160396b6e8f1f9f5db856eb29d8e0af2c933c9e70a38e8689f972be96d85  ducklake-catalog-0.21.0-test-fixtures.jar
2b55d2ffcb0f41718f5fec5356ec106213fa622aa93922680fd64030e67d06f9  ducklake-test-corpus-replay-0.21.0.jar
d48d254b5b422e44e64b21e90902e53f5fd372f0df9dc2da8633985776c5a3d1  slt-format-0.21.0.jar
```

Focused staged compatibility checks passed on Doris (19 tests) and Trino 483
and 484 (29 tests each). These were isolated recompilations, not deployments.

## Kotlin recompile and wire compatibility

- `DucklakeColumn` adds three trailing optional properties (`defaultValue`,
  `defaultValueType`, `defaultValueDialect`) to the `@JvmRecord data class`.
- Java call sites using the explicit 10-argument constructor keep binary
  compatibility. The 0.21.0 Airlift/Jackson reader accepts older JSON, and
  `@JsonInclude(NON_NULL)` omits null default fields. When those fields are
  populated, older readers must tolerate the additional properties.
- Because adding properties to a Kotlin `data class` changes the generated
  `copy(...)`, `copy$default(...)`, and primary constructor `$default(...)`
  synthetic JVM signatures, **Kotlin consumers that call `DucklakeColumn.copy`
  or construct `DucklakeColumn` with default arguments must be recompiled
  against `0.21.0`**. The `copy(...)` signature change also affects Java callers
  of that method. Do not mix `0.20.0`-compiled Kotlin connectors with a `0.21.0`
  catalog JAR at runtime.

## Current column default contract

- Read current INSERT defaults via `DucklakeColumn.currentDefault()` (or
  `DucklakeColumnDefault.fromMetadata(defaultValue, defaultValueType,
  defaultValueDialect)`), never by reusing `initialDefault`:
  - `DucklakeColumnDefaultKind.NONE`: no current default (SQL NULL or uppercase
    `"NULL"` with literal, empty, or absent type metadata).
  - `DucklakeColumnDefaultKind.LITERAL`: plain unquoted literal text in
    `literalValue()` (including `""`, lowercase `"null"`, and strings
    containing quotes).
  - `DucklakeColumnDefaultKind.EXPRESSION`: raw SQL expression text in
    `expression()` with `dialect` (for example `"duckdb"`). The catalog library
    does not evaluate SQL; engines must validate dialect and expression support
    themselves.
  - `DucklakeColumnDefaultKind.UNKNOWN`: unrecognized `default_value_type` or
    null expression text. Callers must fail closed rather than guessing no
    default or treating the value as a plain literal.
- `defaultValue`, `defaultValueType` and `defaultValueDialect` are populated
  coherently across `getTableColumns`, `getAllColumnsWithParentage`,
  `listColumnVersionsPage` and opt-in 1.1 planning reads.
- **Pre-0.4 fallback:** admitted pre-0.4 catalogs (`0.1`, `0.2`, `0.3-dev1`,
  `0.3`) run one bounded catalog-metadata probe (cached per pinned
  `readSession`, never per row or across unpinned reads) and project NULL for
  missing `default_value_type` / `default_value_dialect` columns while still
  reading `default_value`. Maintained `0.4+`, `1.0`, and `1.1` catalogs always
  require the physical columns directly without probing.
- Active read-session cancellation checks now also run at entry to
  `getTableColumns`, `getAllColumnsWithParentage`, and version-history pages.

## Inlined value decoding

- **Strict nested BLOB leaves:** `InlinedValues.decodeBlobText` and quoted
  nested BLOB parsing (`readQuotedBlob`) validate backslash escapes at both the
  outer quote layer and byte-decoding layer. Truncated `\x0`, bare `\x`,
  trailing `\`, non-hex/signed `\xNN`, uppercase `\X`, and unknown escapes fail
  loudly with `DucklakeCatalogCorruptionException` across
  `readInlinedDataDecoded`, `getInlinedChangesBetweenDecoded`, and
  flush-history reads. Legitimate `\\`, `\'`, printable ASCII, and `\xHH`
  sequences (including DuckDB's `\x5Cx0` for bytes `5C 78 30`) are preserved.
- **Signed NaN:** float32 and float64 text decoding accepts case-insensitive
  `+nan` and `-nan` alongside `nan`.
- **Binary32 REAL precision:** float32 text parses directly via
  `String.toFloat()` rather than routing through `Double` and narrowing,
  preventing double-rounding while retaining strict overflow and non-finite
  checks.

## Retained 0.20 behavior and scope limits

- All `0.20.0` bounded cleanup projections, exact tuple acknowledgements,
  legacy active-file paging, snapshot-scoped partition pages, bounded by-ID
  name maps, and view/tag/comment/layout size limits remain unchanged; see
  [0.20 consumer notes](CONSUMER-NOTES-0.20.md).
- The aligned full upstream corpus passed 19,881 records and had exactly the
  six tracked upstream conversion cases documented in the release notes:
  `data_inlining/data_inlining_types.test:36,46,53` and
  `types/all_types.test:32,42,49`. Twelve records were skipped by existing
  harness rules, and no other failures were accepted. No values were skipped or
  rewritten, and the production `LocalTime` endpoint contract is unchanged.
- Final DuckLake 1.1 writes, automatic migration, and blanket 1.1 rollout
  readiness remain out of scope; the opt-in final-1.1 reader keeps its
  documented [compatibility boundaries](../docs/COMPATIBILITY.md).
