# 0.23 consumer upgrade notes

Upgrade `ducklake-catalog`, its `test-fixtures`, `ducklake-test-corpus-replay`,
and `slt-format` together to `0.23.0`. Deploy matching catalog and connector
builds on each coordinator and worker. See the [release notes](../docs/releases/RELEASE-0.23.0.md)
for the maintained engine versions and rollout scope.

## Consume 1.0 CDC in one read session

- Hold one owned `readSession` for the traversal. Pin the table, inclusive
  snapshot window and projection across pages. Start with `after = null`,
  cap the requested page size at 1,024, and resume strictly after the last
  returned key. A short page ends the scan; a full page needs another call.
  Keep an overall traversal budget as well as a per-page limit. SQL limits
  candidate rows before JDBC transfers them; an inline payload exceeding the
  cell or byte budget fails explicitly. Reduce page size or narrow projections
  when the request exceeds that budget.
- For `getInlinedChangesBetweenDecodedPage`, loop over the relevant physical
  schema versions separately. Use `DucklakeInlineCursor(rowId, beginSnapshot)`;
  a row ID alone does not identify a row version. Missing fields are NULL
  even when they have an initial default. Use an empty projection for row
  identities and lifetimes alone.
- For `getInlinedFileDeletesBetweenPage`, use
  `DucklakeInlinedFileDeleteCursor(dataFileId, position, snapshotId)`.
  The ledger belongs to the schema resolving `ducklake_data_file`. Its
  positions are relative to the referenced data files; retain the file
  identities when mapping deletes to connector rows. The legacy page filters
  incomplete positional records before applying the SQL limit.

## Keep defaults and decoded values intact

- Use `currentDefault()` for current INSERT defaults and `initialDefault` for
  historical backfill. Handle `NONE`, `LITERAL`, `EXPRESSION`, and `UNKNOWN`
  explicitly, fail closed on `UNKNOWN`, and validate the dialect before using
  expression SQL. The [0.21 metadata and pre-0.4 fallback contract](CONSUMER-NOTES-0.21.md#current-column-default-contract)
  still applies. Recompile callers built against 0.20.0 or earlier that use
  `DucklakeColumn.copy(...)` (including Java callers), Kotlin `copy` defaults,
  or the Kotlin constructor with omitted arguments. Older JSON is accepted,
  and null default fields are omitted.
- Keep decoded maps in the representation returned by the library. Ordinary
  Java/Kotlin map equality can merge order-distinct composite keys. Propagate
  `DucklakeCatalogCorruptionException` for invalid decoded keys or malformed
  BLOB escapes. Preserve decoded local timestamp fields and the exact UTC
  precision of zoned values; avoid conversions through the system default
  zone. See [0.22 decoded value guidance](CONSUMER-NOTES-0.22.md#preserve-decoded-payload-semantics).

Final-1.1 read admission is still opt-in and limited. Final-1.1 writes,
automatic migration and final-1.1 rollout qualification remain out of scope.
