# Consumer notes for 0.19.0

Use `0.19.0` together for catalog/test fixtures, replay and SLT. The maintained
corpus is DuckLake `1f386d51`. See the [release notes](../docs/releases/RELEASE-0.19.0.md)
for write validation, the Quack reader boundary, and the TIME24 release exception.
Trino 483/484 and Doris qualified the local snapshot. Verify the Central artifacts
separately before changing consumer pins. This is an adoption milestone, not a
connector release.

## Published artifact receipt

Tag [`v0.19.0`](https://github.com/brikk/ducklake-catalog/releases/tag/v0.19.0),
commit `33ecd86b450d8a835c696e2c0b5d8d2a7262354f`,
[publication run](https://github.com/brikk/ducklake-catalog/actions/runs/49035064184).
On 2026-12-13 the [Central repository](https://repo.maven.apache.org/maven2/dev/brikk/ducklake/)
listed 0.19.0 for all three modules. POM and Gradle coordinates matched the
release, and the four downloads matched both their Gradle SHA-256 entries
and the JARs built locally from the tag:

```text
aaeda4c691e236252d4670f690a6410e4db5d266b859726198877107c4aa32ac  ducklake-catalog-0.19.0.jar
2103160396b6e8f1f9f5db856eb29d8e0af2c933c9e70a38e8689f972be96d85  ducklake-catalog-0.19.0-test-fixtures.jar
2b55d2ffcb0f41718f5fec5356ec106213fa622aa93922680fd64030e67d06f9  ducklake-test-corpus-replay-0.19.0.jar
d48d254b5b422e44e64b21e90902e53f5fd372f0df9dc2da8633985776c5a3d1  slt-format-0.19.0.jar
```

## Engine upgrade and verification

DuckDB/JDBC are at `2.0.1 / 2.0.1.0`. The owner confirmed that the existing
Java Quack JDBC `0.14.0` is verified without a driver change and approved adopting
that pin/provenance in this catalog. Native Quack's opt-in final-1.1
metadata-only `READ_ONLY` attachment is rejected by the shipped extension. The owner
approved excluding that optional reader from 0.19: native opt-in with the flag true
now fails with an actionable domain error before pool/network initialization. Java
Quack is preferred; explicit native legacy 1.0 read/write remains available. Former
native 1.1 positive axes are replaced by an explicit unsupported-route contract, not
assumption skips; shared assertions remain on supported routes. No 1.1 writes or migration.
The initial preparation passed 67 catalog and 28 getter/replay cases; the
unchanged R02/R04 native tasks pass (3/3 and 1/1). The later independent Java Quack
suite passes **95/95 on both Java 17 and 25**, without native DuckDB JDBC in its
reading JVM. Driver provenance is pinned by SHA-256; no driver implementation
change was needed. Native upgrade fixtures retain explicitly authored old-metadata
safety regressions and all pristine upstream goldens remain unchanged.

Publication requires exact-revision verification, evaluated root/module/Maven
version agreement and a matching release tag. The full local corpus ran 947
files: 19,881 record passes, 12 record skips and the six known native JDBC
TIME24 conversion failures. Only this release permits this exact failure set.
The upstream row-group test now checks the actual Parquet footer. Interval
persistence and deferred native MySQL gates remain outside the supported scope.
The [candidate report](UPGRADE-DUCKDB-2.0.1.md) records the exact evidence.
Neither connector's rollout is certified. Both must review explicit native URL/
read-opt-in combinations before adopting the intentional 0.19 support narrowing.

Current read-side fixes admit the native 2.0.1 MySQL DATETIME(6) metadata and
TIMESTAMP_S storage without broadening the logical payload scope: scheduling
microseconds stay exact, while nonzero TIMESTAMP_S fractions still reject before
raw formatting. PostgreSQL wide numeric promotions now match 2.0.1's direct
target-mantissa rounding. The broad affected run passed 332/333; its sole new
test-message assertion was corrected, followed by **27/27 focused passes**.
Java 17 numeric witnesses pass 2/2; lint and Java 17 bytecode checks pass.
No all-green full-project or full-corpus run is claimed.

## Adoption

- `getLiveRowCount` now uses SQL aggregates instead of transferring active file descriptors
  and inline-delete positions. Duplicate inline positions count once per active owned file.
  Counts are cached only in an owned read session, for at most 1,024 table/snapshot keys.
  Preserve the existing final-1.1 unknown/historical count refusals. This is not a new
  exact-count capability for scans or a change to gross `getTableStats.recordCount`.
- Existing concrete `JdbcDucklakeCatalog.listSnapshotsPage` and
  `listSnapshotChangesPage` now admit legacy 1.0/0.4. Use them inside `readSession` with
  caller total budgets rather than materializing all history. Ascending exclusive cursors
  differ from the old newest-first lists. Expired conflict history stays visible.
  [Exact contract](../docs/HISTORY-PAGES.md).
- A native whole-file-delete regression covers absent global bounds, file-ledger counts,
  subsequent library insert, explicit ANALYZE and rewrite against native scans/aggregates.
  Missing bounds must trigger unknown/fallback behavior, never empty-table or exact MIN/MAX
  answers. Do not automatically repair metadata on reader attach or add dummy bounds for
  DuckDB 1.5 readers. The maintained engine lane remains DuckDB 2.0.
  Repeated keyed replacements, reader non-mutation, conservative current/historical
  behavior and explicit CHECKPOINT/legacy ANALYZE boundaries now pass 11 focused
  cases. This never enables 1.1 ANALYZE or automatic statistics repair.

The count/history increment itself did not change record shapes. The subsequent
CDC additions expose the backing data-file ID. Verify connector planning and
history behavior against the exact published artifacts.

## Count/history increment verification (before the 2.0.1 preparation)

Only affected catalog tests were run locally at the owner's request: **66 tests,
zero failures/errors/skips**. These cover the new five-route count/history contracts,
four-route native whole-file-delete regression, 64-bit scalar query shape, bounded
session-cache behavior/cancellation, existing gross/mixed statistics, format admission,
final-1.1 unknown counts, and tagged Parquet/Puffin historical-count refusals. MySQL's
count arithmetic uses explicitly authored metadata, not a passing native file-write claim.

Catalog Detekt passes with the owner's existing working-tree advisory-policy edits;
those policy/baseline edits are separate and not included in this implementation change.
The Java 17 bytecode-floor check passes. Full sweep/corpus and independent snapshot
publication remain CI responsibilities. No upstream native bug fix, old-reader
compatibility, connector rollout or published snapshot coordinate is claimed.
