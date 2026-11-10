# Consumer notes for 0.19.0-SNAPSHOT

Next snapshot candidate; not a published coordinate or consumer-rollout certification.
Catalog/test fixtures, replay and SLT retain the aligned `0.19.0-SNAPSHOT` version.
Only catalog implementation/tests/docs change; native dependencies and corpus pins do not.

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

## Verification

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
