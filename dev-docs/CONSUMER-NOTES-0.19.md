# Consumer notes for 0.19.0-SNAPSHOT

Next snapshot candidate; not a published coordinate or consumer-rollout certification.
Catalog/test fixtures, replay and SLT retain the aligned `0.19.0-SNAPSHOT` version.
The original count/history increment changed only catalog implementation/tests/docs.
The subsequent [2.0.1 preparation](UPGRADE-DUCKDB-2.0.1.md) updates DuckDB/JDBC,
server/CI fixtures and runtime provenance; the corpus source remains unchanged.

## Engine upgrade is not ready for publication

DuckDB/JDBC are staged at `2.0.1 / 2.0.1.0`. The owner confirmed that the existing
Java Quack JDBC `0.14.0` is verified without a driver change and approved adopting
that pin/provenance in this catalog. Native Quack's opt-in final-1.1
metadata-only `READ_ONLY` attachment is rejected by the shipped extension. The owner
approved excluding that optional reader from 0.19: native opt-in with the flag true
now fails with an actionable domain error before pool/network initialization. Java
Quack is preferred; explicit native legacy 1.0 read/write remains available. Former
native 1.1 positive axes are replaced by an explicit unsupported-route contract, not
assumption skips; shared assertions remain on supported routes. Finish qualification before
publishing or promoting this snapshot. No 1.1 writes/migration or connector rollout.
Focused 2.0.1 evidence: 67 catalog and 28 getter/replay cases pass; the unchanged
R02/R04 native tasks now pass (3/3 and 1/1). Interval precision, MySQL native gates
and the positive native-Quack READ_ONLY reader remain failing. These are separate
results, not an all-green upgrade. The Java 17 public-getter smoke passes; complete
upgrade/consumer qualification remains pending. Java Quack adoption results are
recorded separately in the linked upgrade report.
The 0.14.0 adoption passes 20 integrated catalog cases and 95 independent Quack
cases on actual Java 17, with no embedded DuckDB JDBC in that reading JVM. Driver
provenance is pinned by SHA-256. No driver implementation or catalog production
guard changed. Native upgrade fixture setup now reflects repaired producer behavior
while retaining explicitly authored old-metadata safety regressions; pristine
upstream goldens remain unchanged. This does not resolve the native READ_ONLY route
or certify either connector's rollout. Both must review any explicit native URL/
read-opt-in combination before adopting this intentional 0.19 support narrowing.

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

No record/interface/constructor/JSON changes, no 1.1 writes/migration, no snapshot tags
and no new physical cleanup permission. Neither Trino nor Doris is changed here; both
should exercise their own count/planning/history adoption against the exact candidate.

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
