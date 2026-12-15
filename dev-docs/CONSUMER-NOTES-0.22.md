# 0.22 consumer upgrade notes

Upgrade `ducklake-catalog`, its `test-fixtures`, `ducklake-test-corpus-replay`,
and `slt-format` together to `0.22.0`. Deploy matching catalog and connector
builds on every coordinator and worker. See the [release notes](../docs/releases/RELEASE-0.22.0.md)
for the supported engine versions and verification scope.

## Recompile and keep current defaults separate

- If upgrading from 0.20.0 or earlier, recompile Kotlin callers of
  `DucklakeColumn.copy` or the primary constructor with omitted arguments, and
  Java callers of `copy(...)`. 0.21.0 changed those generated JVM signatures.
  The explicit 10-argument constructor remains available. Older JSON is accepted,
  null default fields are omitted, and readers of populated JSON must tolerate
  the three additional fields.
- Use `currentDefault()` for current INSERT defaults and `initialDefault` for
  historical backfill. Handle `NONE`, `LITERAL`, `EXPRESSION`, and `UNKNOWN`
  explicitly; fail closed on `UNKNOWN` and validate an expression's dialect
  before using its SQL. SQL NULL and uppercase `"NULL"` mean `NONE` with literal,
  empty, or absent type metadata; lowercase `"null"` and empty text remain
  literals. The [0.21 metadata and pre-0.4 fallback
  contract](CONSUMER-NOTES-0.21.md#current-column-default-contract) still applies.

## Preserve decoded payload semantics

- Treat a null or duplicate decoded map key as corruption. Key comparison uses
  DuckDB equality recursively: list positions and schema-defined struct fields
  participate, and entry order matters for a map anywhere in a composite key.
  Preserve the returned map's iteration and lookup semantics. Re-keying with
  Java/Kotlin's ordinary `Map.equals` can silently merge order-distinct keys.
- On the native DuckDB-backed decoded path, local timestamps retain their
  wall-clock fields and zoned timestamps are returned at UTC from exact
  microsecond or nanosecond ticks, including nested values. Avoid round trips
  through the JVM default zone or a session-calendar-formatted timestamp.
  Existing legacy raw reads retain their JDBC representations.
- Strict nested BLOB decoding, signed NaN for both float widths, and direct
  binary32 `REAL` parsing carry forward from 0.21. Propagate
  `DucklakeCatalogCorruptionException` on invalid BLOB escapes rather than
  substituting a value.

## Qualification

Local 0.22.0 release preparation did not run the full upstream corpus. The 0.21
full-corpus counts are not 0.22 results and no new TIME24 waiver applies. The
bounded legacy APIs and opt-in final-1.1 read scope remain in place; final-1.1
writes, automatic migration and final-1.1 rollout qualification remain out of
scope.
