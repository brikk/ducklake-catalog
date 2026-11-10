# Bounded snapshot history

`0.19.0-SNAPSHOT` opens the existing concrete `JdbcDucklakeCatalog` history-page
methods to the maintained legacy 1.0/0.4 lane, without enabling final-1.1 reads:

- `listSnapshotsPage(afterSnapshotId, limit)` returns retained snapshots.
- `listSnapshotChangesPage(afterSnapshotId, limit)` returns change/conflict history,
  including rows whose snapshots have expired. It never joins those rows away.

Both use SQL keyset/LIMIT, ascending snapshot IDs and an exclusive cursor. Start with
`null`, then pass the last returned snapshot ID; an empty page terminates traversal.
Limits are 1..1024, cursors are nonnegative, and one SQL lookahead row detects duplicate
keys. Enforce a total page/row budget and traverse inside `readSession` for one consistent
view. Outside a legacy read session, individual pages are allowed but do not pin the
history across calls.

Required snapshot IDs, timestamps and counters cannot silently become zero. Change
author/message/extra fields preserve SQL NULL. Text is bounded in SQL, at most 16,384
characters per value, reduced for large pages against the existing logical text budget;
oversize raises an error instead of returning truncated content.

Stored-format admission still applies. Final 1.1 still requires its explicit opt-in,
owned session and existing physical-layout checks. Development snapshot-tag catalogs
(`2.0-dev1`) remain unsupported; these APIs do not add tag retention or expiry semantics.
The old newest-first materialized `listSnapshots`/`listSnapshotChanges` methods, public
record constructors and wire shapes are unchanged. Other final-1.1 file/CDC page APIs
are not opened to legacy callers by this change.
