# Consumer notes for 0.18.0 — trino-ducklake and doris-ducklake

Released as 0.18.0 ([release notes](../docs/releases/RELEASE-0.18.0.md)), using the implementation
from `a4332aa` / snapshot `0.18.0-20261109.223927-4`. Catalog test fixtures, replay and SLT use
the same release version. Consumers can adopt 0.18.0 directly; no separate snapshot trial is needed.
Neither plugin has adopted it yet.

All four final JARs downloaded from Maven Central are byte-identical to that snapshot.
Existing snapshot validation carries forward; consumers should run their adoption checks
once against the final release. Exact coordinates and SHA-256s:

```text
dev.brikk.ducklake:ducklake-catalog:0.18.0
33a6c410e21d5c54c0d2a7cf24155876b10d97c113f2ead8b1101b4488e47c4b

dev.brikk.ducklake:ducklake-catalog:0.18.0:test-fixtures
dd8eea0415dfa9a0c7f02ed270e4aa66d87c329d03469579f91c2d5361f0a9bd

dev.brikk.ducklake:ducklake-test-corpus-replay:0.18.0
72146c7e5c5c10e6a4f828d76e6507e92eacb3f1db21c8d8072375fe67a2577f

dev.brikk.ducklake:slt-format:0.18.0
d48d254b5b422e44e64b21e90902e53f5fd372f0df9dc2da8633985776c5a3d1
```

## Should consider

### Replay stops at implicit 1.1 requirements in a 1.0-only execution scope

Included in `0.18.0-20261109.223927-4`; the earlier `0.18.0-20261109.212506-3` does not contain this fix.

When `executionFormatScope = setOf(ReplaySetupFormat.DUCKLAKE_1_0)`, a native oracle
SQL error with DuckDB's exact `DuckLake 1.0 does not support <feature>` diagnostic and
`AUTOMATIC_MIGRATION` suffix now records one `format-out-of-scope:` skip and halts the
file, including nested loops. Earlier failures and measured mirror coverage remain;
unexecuted records contribute nothing, and the file is not counted as ran-to-end.

Expected-error/maybe matches still pass and continue. Unrestricted/1.1-admitting scopes,
mirror errors, SQL-binding callbacks, inspection errors and bare unsupported-feature
messages retain their existing behavior. No API, corpus SQL, golden or skip-list change.
See the [replay contract](../docs/COMPATIBILITY.md) for the exact diagnostic and accounting.

### Statistics pruning now covers `timestamp_us` columns

Behaviour change, no API change. `timestamp_us` was missing from the list of temporal types whose
min/max statistics are compared as values, so files were never skipped on bounds of such columns.
It is now treated like `timestamp` (upstream maps both to the same type). Expect fewer files
planned for queries filtering on `timestamp_us` columns; nothing to do on the consumer side.

### Exception message wording

No exception types changed. Around 45 messages were reworded to state the concrete failing
condition instead of the internal "qualified"/"gate" vocabulary, for example:

- `… is not qualified` → `… is not supported`
- `… exceeds the qualification budget` → `… exceeds <n> characters`
- `has no qualified native MySQL path` → `… is not supported on MySQL`
- `Opt-in final-1.1 reader cannot qualify catalog version V` → `… does not support catalog version V`
- MySQL format refusal: `… is not qualified for this reader` → `… cannot be read: this reader reads
  MySQL catalogs of format 0.4 and 1.0, and existing final 1.1 catalogs with enableFinal11Reads and
  readSession`

Neither plugin's source asserts on any of the changed substrings (checked against trino-ducklake
`3b4f292` and doris-ducklake `0c9f26e`), so this only matters for user-facing error text.

## Not affecting consumers

- Internal `Final11*` classes are now `Spec11*`. All were `internal`; the public
  `DucklakeCatalogConfig.enableFinal11Reads` and the `final11MySqlNativeTest` Gradle task keep
  their names.
- `JdbcDucklakeCatalog` was split into focused collaborators. Public API, ABI (`checkAbi`) and
  JSON shapes are unchanged.
- detekt is stricter (`MaxLineLength` 120, `CognitiveComplexMethod` and `ReturnCount` enabled).
  Relevant only if a plugin copies `config/detekt/detekt.yml`.
