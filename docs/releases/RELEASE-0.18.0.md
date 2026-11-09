# 0.18.0 — replay format-scope halts and catalog cleanup

All three modules and catalog test fixtures use 0.18.0. The implementation is the same as
`a4332aab275f7bbdbfbf3be17a296cb7fa4fbffb`, published and verified as snapshot
`0.18.0-20261109.223927-4`. Release preparation changes only versions and documentation.
Runtime dependency pins and existing public API/JSON shapes are unchanged.

## Fixed

- `timestamp_us` min/max statistics now participate in temporal comparisons and file pruning,
  like `timestamp`. The parser already supports their values; the type was missing from the
  comparison classification.
- A replay execution scope of exactly `{DUCKLAKE_1_0}` now halts a file at an unexpected native
  SQL refusal of a feature requiring 1.1. Matching requires DuckDB's exact migration-refusal
  diagnostic. The refusing statement or query records one `format-out-of-scope:` skip; all
  remaining records and loop iterations stop. Earlier failures and measured mirror coverage
  remain, and the file does not count as ran-to-end. Expected-error/maybe matches still pass
  and continue. Unrestricted/1.1-admitting scopes, mirror errors, binding callbacks, inspection
  errors and bare unsupported-feature messages keep their existing behavior.

## Changed

- Split the JDBC catalog implementation into focused collaborators, consolidated type handling,
  and renamed internal `Final11*` types to `Spec11*`. Public `enableFinal11Reads` keeps its name.
- Error messages describe the failing condition instead of internal terminology such as
  "not qualified". Exception types are unchanged.
- Shared test setup and stricter lint rules keep source lines and control flow readable.

## Verification carried forward

- Standard repository `check`: 1,216 catalog, 322 replay and 133 SLT tests, zero failures/skips;
  detekt and Java 17 classfile checks pass. Includes 14 new format-refusal regressions.
- PostgreSQL oracle audit: 948 files. Exactly the 16 identified implicit-1.1 files now halt;
  all 330 failure records outside them remain. The 17 bare view-column-comment refusals stay
  failures. No crashes, timeouts or blocked files. The separate 1.1-enabled four-file oracle
  run remains 137 record passes and 42 golden-query passes.
- Exhaustive unrestricted replay still reports the six documented JDBC TIME-conversion
  failures: 17,596 passes, 6 failures, 12 record skips. This limitation is not waived or hidden.

Consumers should adopt the final release directly and run their integration checks once.
See [consumer notes](../../dev-docs/CONSUMER-NOTES-0.18.md).
