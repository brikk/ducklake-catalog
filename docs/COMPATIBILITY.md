# Compatibility and transports

## Supported lane

- Latest catalog release version: **0.23.0** ([notes and verification scope](releases/RELEASE-0.23.0.md)).
- Catalog format: **DuckLake 1.0**; a [limited final-1.1 reader](READING-1.1.md) is
  explicit opt-in. Final-1.1 writes and automatic migration remain disabled;
  0.23.0 does not qualify a final-1.1 rollout.
- Maintained engine: **DuckDB 2.0.1 / JDBC 2.0.1.0**. See the
  [upgrade record](../dev-docs/UPGRADE-DUCKDB-2.0.1.md). Published
  0.18.0 and earlier artifacts retain their original dependencies/qualification.
- Optional direct Java Quack JDBC: **0.14.0**; see the [current adoption record](../dev-docs/UPGRADE-DUCKDB-2.0.1.md).
  It fixes read transactions aborting after a result is closed early ([diagnosis](../dev-docs/archive/QUACK-TRANSACTION-DIAGNOSIS-2026-11-03.md)). Do not use 0.12.0 or older for direct read sessions.
- Published libraries target **Java 17**. Building the repository requires JDK 25.
- Applications supply their JDBC drivers and access to the data-file location.

| Metadata route | `DucklakeCatalogConfig.catalogDatabaseUrl` | Notes |
|---|---|---|
| PostgreSQL | `jdbc:postgresql://host/catalog` | Supply the PostgreSQL JDBC driver and separate credentials |
| MySQL | `jdbc:mysql://host/catalog` | Supply the MySQL JDBC driver; transactional-DDL limits still apply |
| Local DuckDB | `jdbc:duckdb:/path/catalog.db` | Candidate DuckDB JDBC 2.0.1.0 |
| Native Quack | `jdbc:duckdb:quack://host:9494?metadata_catalog=lake_meta` | Candidate JDBC 2.0.1.0; opt-in metadata-only READ_ONLY initialization is blocked |
| Direct Java Quack | `jdbc:quack://host:9494` | `dev.brikk.duckdb:quack-jdbc:0.14.0`; optional `/existing-server-catalog` |

Pass Quack tokens in `catalogDatabasePassword`, not shared URLs. The direct Java
route uses ordinary remote JDBC transactions and does not require embedded DuckDB
in the client process. Quack serves metadata, not Parquet data access.

**0.19 supported-route decision:** use `jdbc:quack://` (our Java driver) for remote
reads by default. `jdbc:duckdb:quack://` is an explicit native-client opt-in; URLs
are never silently rewritten or retried through a different client.
Native Quack cannot enforce the metadata `READ_ONLY` attachment required by
`enableFinal11Reads=true`. That combination now throws an actionable
`DucklakeInvalidOperationException` **before opening the pool or connecting**.
Use Java Quack or another qualified reader instead. The native legacy 0.4/1.0
read/write route with the flag off remains available and tested.

This is an intentional narrowing of the previously declared optional native reader
in 0.19.0. Its former positive 1.1
axis is no longer part of the supported matrix; explicit rejection tests replace
that route contract, not skipped tests or a READ_WRITE fallback. The shared positive
query/value assertions remain on supported routes, including Java Quack. Both owned
connectors must review their chosen URL/flag before adopting 0.19.0.
See the [upgrade record](../dev-docs/UPGRADE-DUCKDB-2.0.1.md).

Catalog-owned logs and diagnostic exceptions redact URLs containing user-info or
options, including their diagnostic URL getters. Options are omitted conservatively,
not matched against a password-name allowlist. The configured connection URL is
unchanged; a redacted diagnostic value must not be reused to connect. Driver/pool
logging remains governed by those components' own settings.

Local/direct JDBC routes expect initialized metadata. The native Quack route uses
DuckLake ATTACH and can bootstrap missing metadata. This library does not enable
automatic 1.1 migration. Native Quack bootstrap explicitly selects 1.0; when creating
other read/write lakes with native DuckDB 2.0, pass
`DUCKLAKE_VERSION '1.0', AUTOMATIC_MIGRATION FALSE` to ATTACH, because the engine's
default for new lakes is 1.1. Full per-file encryption support is not provided; file
registration into encrypted catalogs is rejected.

When an initialization query finds missing DuckLake metadata tables or an empty
`ducklake_snapshot`, read planning, CREATE and file registration report
`DucklakeCatalogNotInitializedException` with bootstrap guidance. File preflight
also checks for a snapshot before accepting empty fragment lists. No metadata is
initialized by these guards. Missing columns, permission/connection failures and
unsupported catalog versions are not reclassified as initialization failures;
existing read-session write rejection and uncertain-COMMIT classifications remain
unchanged. Native Quack's legacy ATTACH/bootstrap remains a separate boundary.

## Catalog format admission (0.14.0)

Reads are admitted by the catalog's **stored** `ducklake_metadata.version`, checked in the
reader's own view before any layout-dependent read: once per `readSession`, or per pooled
read outside one, so a later native migration is noticed. It is one bounded key lookup,
not a catalog scan. Nothing is migrated and no version string is written.

| Configuration | Admitted stored formats |
|---|---|
| default (`enableFinal11Reads = false`) | 1.0 / 0.4 and older known legacy layouts; **final 1.1 and unknown formats are refused up front** |
| `enableFinal11Reads = true` | qualified 1.0 and final 1.1 reader rules (unchanged) |
| `requiredCatalogFormat = DucklakeCatalogFormat.V1_0` | 1.0 (and layout-identical 0.4) only, for reads **and** writes |
| `requiredCatalogFormat = DucklakeCatalogFormat.V1_1` | final 1.1 only; requires `enableFinal11Reads`; 1.1 writes stay disabled |

A refusal throws `DucklakeCatalogFormatNotAdmittedException` (stored `version`, `requiredFormat`).
Before 0.14.0 the default reader admitted a final 1.1 catalog: Parquet-only tables read and
inline tables failed late with `Unknown inlined metadata layout`. Use `getSpecVersion()`, which
is not subject to admission, to inspect a catalog's format and choose a lane.

## Limits and safe operation

- A backend smoke test does not establish every operation/type combination.
  MySQL column/field add, drop, rename and type changes reject with
  `DucklakeInvalidOperationException` before metadata mutation when the table has
  registered inline storage, including empty or previously flushed inline tables.
  MySQL physical inline DDL implicitly commits; supporting these changes requires
  a safe table-preparation/publication protocol and qualified MySQL type rendering.
  Tables without inline registrations retain their metadata-only mutation path.
  An existing-field `addField(..., ignoreExisting=true)` remains a no-op.
- Use snapshot-aware materialization APIs. In 0.13, snapshotless flush/DELETE/MERGE
  forms explicitly reject before mutation while retaining their linking signatures.
  Follow the [materialization-snapshot migration](MATERIALIZATION-SNAPSHOTS.md);
  consumers must capture the read boundary before preparing complete, lineage-preserving output.
- Prefer bounded cleanup pages and exact acknowledgements. Metadata read sessions
  are not ownership leases or protection against physical deletion after planning.
  Enforce traversal budgets, age/reference checks and writer coordination before
  deleting files.
- Do not use the deprecated per-table `listReferencedFilePaths` for orphan detection:
  it mixes table-relative and catalog-root-relative paths without a discriminator.
  See [file-reference namespaces and bounded-maintenance limits](FILE-REFERENCE-NAMESPACES.md).
- Read the [COMMIT outcome contract](COMMIT-OUTCOME-CONTRACT.md) before adopting
  0.13.0. An uncertain commit is not permission to retry or delete output.

## Snapshot expiry and cleanup (0.15.0)

`expireSnapshots` is **no longer one transaction**. The snapshot rows are removed in one
short transaction. Dead data/delete files are then scheduled and their metadata removed in
bounded pages, each committed on its own, followed by dead table/view/macro/schema metadata.
Readers can briefly see snapshots gone while some unreachable files are not yet scheduled;
no live file is ever scheduled. If cleanup fails or is capped, the snapshots stay expired
and the remaining dead objects stay dead.

- `expireSnapshots(ids)` cleans up to completion, as before.
- `expireSnapshots(ids, maxCleanupFiles)` stops after about that many files.
- `cleanUpExpiredObjects(maxFiles)` resumes cleanup without expiring anything new and is idempotent.
- `ExpireSnapshotsResult.cleanupComplete` reports whether cleanup finished. The old two-argument
  constructor still means a completed cleanup.
- `cleanUpExpiredObjects(tableId, maxFiles)` cleans up one table (snapshots stay catalog-wide), and
  `listTablesWithExpiredFiles(afterTableId, limit)` pages through tables that still need it.

## PgBouncer and other transaction-pooling proxies (0.16.0)

The PostgreSQL metadata route works behind PgBouncer in **transaction** pooling mode, qualified
with PgBouncer 1.23.1. One of these is required:

- PgBouncer ≥ 1.21 with `max_prepared_statements` > 0 (the default is 200 since 1.22). This is
  protocol-level prepared statement support; the JDBC URL needs no change.
- Or `prepareThreshold=0` on the JDBC URL, if the proxy cannot track prepared statements.

With neither, pgjdbc's named statements, including its own `BEGIN`/`COMMIT`, fail with
`prepared statement "S_n" already exists`. Writes then report `DucklakeCommitOutcomeUnknownException`.
The failure is loud, never wrong data.

Before 0.16, `readSession` set REPEATABLE READ with a session-level statement outside the
transaction. Behind a transaction-pooling proxy that could run on a different server connection,
silently leaving the session at READ COMMITTED (a pinned snapshot could move mid-session) and
leaking the setting to other clients. It is now the first statement of the session's own
transaction. Session pooling and direct connections were never affected.

The pool settings (`maxCatalogConnections`, `minIdleCatalogConnections`,
`catalogConnectionIdleTimeout`, `catalogConnectionMaxLifetime`, `catalogConnectionTimeout`)
size the client side; set the proxy's `max_client_conn` and `default_pool_size` for the server side.

## Statistics and pruning

In `0.19.0`, `getLiveRowCount(tableId, snapshotId)` counts active inline-delete
positions in SQL (distinct file/position pairs, excluding retired and foreign files),
without fetching file descriptors or transferring positions just to count them. Inline
registrations are read in bounded pages and live rows are counted without preliminary
live-row probes. Successful counts are memoized only inside the owning `readSession`,
keyed by table and snapshot, with at most 1,024 entries. No cache survives session exit;
pooled/autocommit reads are not cached. Unknown-delete-count and historical final-1.1
refusals remain unchanged.

Native DuckLake 2.0 can remove all global column-stat rows when a DELETE retires a whole
data file ([upstream #1924](https://github.com/duckdb/ducklake/issues/1924)), and can leave
incorrect table counters. Missing global bounds remain unknown, never proof of an empty
table or exact MIN/MAX. Live counts use the file/inline ledger, not `getTableStats`.
`analyzeTable` is an explicit write that recomputes counters and safe bounds; opening a
reader never repairs metadata. Mixed DuckDB 1.5/2.0 access is not qualified, even when
the stored DuckLake version is 1.0. Do not insert dummy bounds for old readers: native
incremental writes can mistake unknown bounds for an empty column and revive unsafe extrema.

`getCurrentColumnBounds(tableId)` (0.17.0) reads `ducklake_table_column_stats` in
O(columns) for the latest snapshot inside a `readSession`. The bounds are a gross superset
(deleted rows can keep them wide) with `containsNull`/`containsNan`, and no counts. A missing
column means unknown: fall back to `getColumnStats`, which remains the exact, per-snapshot
O(files × columns) aggregation and the only choice for time travel.

ANALYZE, insert and rewrite statistics use the column types visible at their logical
snapshot, not the physical ordering of historical column rows. Current FLOAT/DOUBLE
precision must not be replaced by a retired type during bound aggregation.
Type lookup uses bounded SQL pages/text and refuses duplicate/malformed active
metadata, type strings above 256 characters or more than 65,536 active identities.

Legacy min/max pruning interprets FLOAT/DOUBLE statistics and predicate bounds at
the declared binary precision. Equivalent decimal spellings compare equally;
adjacent values remain distinct. Non-finite, malformed or binary-overflowing float
bounds remain unknown, and the existing `contains_nan` checks still apply.
Integer/decimal comparisons retain arbitrary-precision decimal keys.

TIME/TIME_NS `24:00:00` has an end-of-day statistics key above the last tick before
midnight. It is not normalized to `00:00:00`; malformed clocks fail open. The shared
bound accumulator and numeric swapped-bound detection use the same typed comparison.
This is a statistics correction, not a new Java value representation for TIME 24:00
or permission to enable min/max pruning in the conservative final-1.1 tier.

## Legacy inline reads

Ordinary legacy `readInlinedData` / `readInlinedDataDecoded` reads apply qualified
scalar **initial** defaults to root column IDs absent from an older physical inline
schema on DuckDB, native/direct-Java Quack and PostgreSQL. Defaults and types come
from catalog metadata at the requested snapshot. Later INSERT defaults and caller
DTO values cannot replace them; stored SQL NULLs stay NULL. This reuses the checked
1.1 literal projection/decoder, without evaluating SQL expressions or changing
present-column/nested evolution behavior. Synthesized raw defaults use its typed
text/byte representations; existing raw payloads keep their JDBC representation.

Non-NULL whole-container defaults, malformed/unknown histories and unsupported
types fail explicitly. MySQL missing-column default projection also rejects; its
qualified schema-evolution/producer work remains separate. Existing-column MySQL
reads remain available.

With final-1.1 opt-in disabled, empty ordinary projections preserve cardinality:
one empty value list per live row, with the same snapshot filtering. Use
`countInlinedRows` when only the count is needed. Opt-in ordinary list reads retain
their existing empty-projection rejection; the decoded page API supports
identity-only pages.

**Legacy CDC keeps its documented NULL-fill contract** for fields absent from a
source schema, and empty payload projections preserve CDC identity. The final-1.1
CDC tier retains its separate qualified initial-default behavior.

### SQL-limited legacy CDC and positional inline deletes (0.23.0)

For catalogs with stored format `1.0`, call these APIs inside an owned
`readSession` with a visible end snapshot, an inclusive snapshot window, and a
page size from 1 to 1,024. The first call uses a null cursor. Resume strictly
after the last returned key with the same window and projection; a short page
ends the scan.

- `getInlinedChangesBetweenDecodedPage` orders row versions by `(rowId,
  beginSnapshot)` and includes a version when its begin or end snapshot falls
  inside the window, including rows inserted and deleted within it. Each page
  targets one physical inline schema version, uses source-era types, and
  NULL-fills missing fields. An empty column list returns identities and
  lifetimes. SQL limits candidates before fetching payload, and oversized
  page payloads and invalid cursors fail explicitly.
- `getInlinedFileDeletesBetweenPage` orders positional records by `(dataFileId,
  position, snapshotId)`. Positions are file-relative. The ledger lookup,
  layout check and read use the schema that owns the resolved
  `ducklake_data_file`; a same-named table in another schema is ignored.
  Legacy incomplete positional rows are filtered before the SQL limit.

The existing unpaged APIs remain available. The final-1.1 page APIs retain
their separate opt-in support and admission rules.

Since `0.21.0`, decoded inline reads, decoded CDC, and flush-history reads validate
both outer quote escapes (`readQuotedBlob`) and byte escapes (`decodeBlobText`)
for nested `BLOB` leaves: malformed or truncated `\xHH` escapes, uppercase `\X`,
trailing backslashes, and unknown escapes fail loudly with
`DucklakeCatalogCorruptionException` while preserving valid `\\`, `\'`, and
`\xHH` sequences (including DuckDB's `\x5Cx0` encoding of literal `\x0`).
Float32 and float64 text decoding accepts case-insensitive signed `NaN`
spellings (`+nan`, `-nan`), and `REAL`/float32 text parses directly at IEEE
binary32 precision without double-rounding through `Double`.

## Decoded inline key and timestamp integrity (0.22.0)

Decoded inline rows, CDC and flush history reject null map keys and duplicate
keys under DuckDB equality with `DucklakeCatalogCorruptionException`. Composite
keys compare recursively: lists by position, structs by schema field, and maps
by ordered entries. A map used as a key can therefore differ from another key
solely in entry order, including when nested in a list or struct. Copying these
keys into a plain Java/Kotlin map can collapse distinct entries.

On native DuckDB-backed read paths, decoded timestamps preserve local
wall-clock values and reconstruct zoned timestamps from exact UTC epoch ticks,
bypassing JDBC and ICU calendar reinterpretation. The projection preserves
supported microsecond and nanosecond precision in scalar and nested values.
These changes apply to legacy and admitted opt-in 1.1 decoded reads; they do not
expand 1.1 admission or change the legacy raw JDBC contract.

## Current column defaults (since 0.21.0)

`DucklakeColumn` exposes current INSERT default metadata (`defaultValue`,
`defaultValueType`, `defaultValueDialect`) and `currentDefault(): DucklakeColumnDefault`
(`NONE`, `LITERAL`, `EXPRESSION`, `UNKNOWN`), distinct from `initialDefault`
(historical backfill for rows written before the column existed). Unrecognized
`default_value_type` values or null expression text fail closed as `UNKNOWN`;
expression defaults return raw SQL text and dialect without evaluating SQL.
With literal, empty, or absent type metadata, SQL NULL and uppercase `"NULL"`
mean `NONE`; lowercase `"null"` and empty text remain literals.

Admitted pre-0.4 catalogs (`0.1`, `0.2`, `0.3-dev1`, `0.3`) perform one bounded
metadata probe (cached per pinned `readSession`) and project NULL when
`default_value_type` or `default_value_dialect` is absent while still reading
`default_value`. Maintained `0.4+`, `1.0`, and `1.1` catalogs require the
physical columns directly without probing.

`DucklakeColumn` keeps its 10-argument compatibility constructor. The reader
accepts older JSON, and null default fields are omitted on serialization.
The three trailing `data class` properties added in 0.21.0 changed the JVM
signatures of `copy(...)`, `copy$default(...)`, and the synthetic constructor used
for Kotlin default arguments. Recompile callers of those signatures built
against 0.20.0 or earlier when adopting 0.23.0. The 0.20.0 bounded cleanup,
active-file paging, and planning limits remain in place; final-1.1 writes and
automatic migration remain disabled.

## Replay comparison and watchdog integrity

The development replay lane uses [DuckDB 2.0.1 / JDBC 2.0.1.0](../dev-docs/UPGRADE-DUCKDB-2.0.1.md).
Native TUPLE getters require the [fix shipped in JDBC 2.0.0.1](../dev-docs/archive/UPGRADE-DUCKDB-JDBC-2.0.0.1-2026-11-02.md)
or later. Do not force the driver back to 2.0.0.0: that version can
crash the JVM on `ResultSet.getString()` for tuple lists. TUPLEs remain positional
`(…)` values, not named STRUCTs merely because the new driver exposes `DuckDBStruct`.
Native tuple-containing cells preserve their typed text, including nested geometry
WKT; scalar temporal/floating rendering and SQL-type-aware Boolean hashes retain
their existing contracts. This does not expand VARIANT/1.1 reader admission or
change the already-published candidate artifacts and consumer/default pins.

The 0.13 replay driver carries JDBC SQL types and column count into golden
validation, including empty SELECT and hash results. Integers and DECIMAL use
exact numeric equality (equivalent scales/spellings remain accepted); only SQL
FLOAT/DOUBLE use floating tolerance. Boolean aliases require SQL BOOLEAN metadata,
not a VARCHAR value that happens to spell `true` or `false`. Expected and actual
ordinary-query row widths must match the declaration before sorting or hashing.
Upstream label letters are placeholders: the first occurrence records actual width
alongside its hash, and later occurrences must preserve it (including empty results).
Labels still ignore ordinary golden text, as upstream specifies. VALUESORT keeps
each actual cell's original SQL type; ROWSORT compares cell boundaries, not joined
delimiter strings. Original corpus goldens and exclusions are not changed.

Replay setup format (0.13.1+): DuckDB 2.0 creates DuckLake **1.1** lakes by default.
Engines that read only 1.0 (no final-1.1 planning) pass
`setupFormat = ReplaySetupFormat.DUCKLAKE_1_0` to `CorpusRunner` or `ReplayDriver`.
The oracle then sets DuckLake's native `ducklake_default_version` for its session.
An explicit `DUCKLAKE_VERSION` in a corpus ATTACH still wins, a file's own
`SET`/`RESET ducklake_default_version` keeps its meaning, and attaching an existing
newer catalog fails loudly ("Cannot downgrade"). Corpus SQL, goldens and mirror
gating (snapshot-pinned, multiple lakes) are unchanged. The default (`null`) keeps
the native default. The pinned `general` directory replays identically either way.

Independent lanes (0.14.0): `mirrorFormatScope = setOf(ReplaySetupFormat.DUCKLAKE_1_0)` on
`CorpusRunner`/`ReplayDriver` mirrors only lakes whose stored format (read natively in the
oracle after each successful ATTACH) is in scope. Others, such as explicit 1.1 nested-schema
fixtures or lakes migrated mid-file, are measured mirror skips `format-out-of-scope:<version>`.
Only a single, positively read global version (`scope IS NULL`) can skip; a failing inspection,
missing or ambiguous version fails that ATTACH record loudly with its diagnostic. The oracle still validates every record against its golden;
earlier mirror outcomes stand and a later in-scope lake can reconnect. This is separate from
`setupFormat`, which never overrides explicit versions.
`metadataRewriteScope = MetadataRewriteScope.CONNECTION_ENV_ONLY` applies the
`metadataRewriter` backend axis only to lakes derived from the file's `DUCKLAKE_CONNECTION`,
like upstream backend configs. Hardcoded local fixtures (e.g. `view/view_null_column_aliases.test`,
which edits `__ducklake_metadata_dl.main.ducklake_view`) stay local; their mirrors are measured
`backend-local-fixture` skips. To keep such a fixture on the backend instead, pass an
`oracleSqlBinder` (`ReplayOracleSqlBinder`): it receives every oracle statement and query on
every named connection, plus the live lakes (alias, original/rewritten target, metadata
catalog, explicit `METADATA_SCHEMA`, `rewritten`), and returns the SQL to execute. For
example, it can rebind `__ducklake_metadata_dl.main.ducklake_view` to `public` for a lake
rewritten to PostgreSQL. Corpus files, goldens and expected errors are unchanged, and
mirrors receive the unbound SQL.
`executionFormatScope = setOf(ReplaySetupFormat.DUCKLAKE_1_0)` halts a file after a
successful ATTACH whose positively read stored format is outside the scope
(`format-out-of-scope: …`, reported as a format-scope halt). Its remaining SQL never runs,
earlier outcomes and failures stand, and the file never counts as ran-to-end. A 1.0 lane
therefore does not depend on native 1.1 goldens. All defaults keep 0.13 behavior, and every
0.13.x constructor remains binary-compatible.

With an execution scope of exactly `{DUCKLAKE_1_0}`, an unexpected oracle `SQLException`
whose first line exactly matches DuckDB's `Invalid Input Error: DuckLake 1.0 does not support
<feature> - attach with AUTOMATIC_MIGRATION set to TRUE to migrate the catalog to a newer version`
also halts the file. The refusing statement or query records one skip with reason
`format-out-of-scope: catalog pinned at DuckLake 1.0; file requires 1.1 feature <feature>`
and its source line. Remaining records and loop iterations never execute or contribute counts;
earlier outcomes and measured mirror coverage remain. The file is halted, not a passed 1.0 file.
A refusal satisfying `statement error` or `statement maybe` still passes and execution continues.
Unrestricted and 1.1-admitting scopes retain unexpected refusals as failures. Mirror errors,
SQL-binding callback failures and native refusals without that exact migration suffix are
not classified this way. Stored-format inspection failures remain failures.

Golden cells retain their raw expected text and may additionally match an exact,
keyword-expanded version of that same cell. Expansion is lazy, env/keyword-only
(never loop-bound), and happens after raw layout/shape validation. Expanded text
cannot become new regex/hash syntax, numeric/Boolean coercion or column boundaries.
Raw regex/coercion rules remain in force; given expected positions are checked
before the existing raw-expected sorting fallback. Golden-file paths still use
env then ordered loop frames; loaded CSV data uses the same per-cell alternatives.
See the [golden-keyword contract/evidence](../dev-docs/archive/FIX-H16-GOLDEN-KEYWORDS-2026-11-02.md).

JDBC's genuine NOTHING/no-result command is represented separately, not as an empty
SELECT with lost metadata. It accepts an empty expectation (or zero-value hash)
with the existing single-letter command placeholder; nonempty goldens and wider
ordinary declarations fail. No native column type/schema is invented for this
non-tabular JDBC result. Execution remains direct and single-shot: preparing again
to obtain metadata can rebind side-effecting table functions and alter lake state.

`GoldenComparator.compare(query, rows)` keeps its descriptor, with conservative
declared-letter behavior: exact I, tolerant R, literal T, no guessed Boolean type.
Use the new `compare(query, rows, sqlTypes)` overload for typed coercions and empty
result arity. The old row-only entry point cannot infer an empty result's metadata.
`compare(query, rows, sqlTypes, expandExpected)` adds the literal keyword alternative;
the old two-/three-argument descriptors retain their no-expansion behavior.
SQL NULL and empty-value golden tokens (and upstream hash serialization) remain
golden-format conventions, not an injective encoding of live data. Scalar Boolean
hashes use retained SQL types and native1/0 before sorting; the legacy untyped hash
entry point remains raw-text-only. See [typed corpus hashes](CORPUS-HASHES.md).

Engine mirrors compare **multisets of structured nullable rows**, not golden tokens
or delimiter-joined rows. SQL NULL, literal `NULL`, empty text, literal `(empty)`,
embedded separators, column boundaries and duplicate counts remain distinct. Typed
geometry normalization remains the only live-value normalization; mirror equality
has no numeric tolerance. The row-only engine API cannot report an empty result's
column metadata; no stronger engine-side empty-schema guarantee is claimed.

A file watchdog timeout freezes completed outcomes, interrupts its worker and
waits up to one second for termination. Timeout remains a file-skip, but earlier
failures, passes and record-skips remain counted. Later files and later `run` calls
on that runner are BLOCKED, even after a cooperative worker exits: its engine or
metadata backend may already have changed. Caller interruption also cancels and
quarantines the runner, restores the caller's interrupt flag and propagates the
interruption. A crash retains its completed prefix as well.

This is conservative quarantine, not forcibly killable native execution. A worker
ignoring interruption can remain active with its owned oracle/resources until it
returns or the JVM exits. The runner does not close an engine under such a worker;
the caller still owns engine lifecycle and must not reuse/close shared engine or
rewriter state via another runner while it is active. Recoverable continuation
requires genuinely isolated processes/backends, not merely another ReplayDriver.
Public constructor, engine and FileResult descriptors are unchanged; no sibling
source changes are required, and no connector artifact adoption is implied.

### Measured replay coverage and failure stages

The six known end-of-day conversion failures in the pinned JDBC driver remain
visible in raw corpus results. They are a nonblocking [upstream watch](../dev-docs/TODO-UPSTREAM-FOLLOWUPS-2026-10-13.md#end-of-day-time-watch).
No records are skipped or values fabricated for this limitation.

`FileResult.queryCoverage` is additive, supplementary runtime evidence. It separates
oracle/golden query passes from actual mirror attempts, passes, failures, explicit
engine query skips and gate skips (not attached, transaction open, cap or rejected
dialect). Pending attempts after a timeout/crash and acceptance-gate failures are
reported separately. `CorpusReport` aggregates those measurements and skip reasons.
Legacy `passed` / `totalPassed` remain record totals, including setup and oracle-only
validation; they do **not** establish engine conformance. Gate skips are measured
mirror skips, not additional legacy record outcomes. A real `ReplayEngineSkip` during
execution remains a legacy record skip and a measured attempted mirror skip.

Conformance suites must check failures/crashes and call
`report.requireMirrorPasses(positiveMinimum)` with a meaningful aggregate threshold.
Identity control remains explicitly labelled and intentionally has no engine passes.
Existing constructors, data components, copy/equality and engine method descriptors
are retained. Manually created or data-copied FileResults have null/unmeasured
coverage rather than fabricated success; aggregate reports expose that count. Copies
therefore must not be used to carry measured conformance evidence. Catalog wire DTOs
are unchanged; this is an additive replay diagnostic, not a new catalog wire format.
Owned connector suites need to adopt the new artifact/threshold separately; their
existing oracle/record totals are not retrospectively upgraded into mirror evidence.

JDBC getter/renderer failures propagate as contextual conversion errors before a
query can reach regex comparison, label/hash registration or the engine. The old
`<jdbc-unreadable>` sentinel is not synthesized; a genuine SQL string with that
spelling remains ordinary data. No broad regex or repeated error hash can validate
an unreadable value. Later records still run after a failed query.

Oracle statement expectations are determined before adapter setup. A successful
`statement error` fails without invoking the adapter; a real expected oracle SQL
error never invokes it either. After an accepted oracle success, any adapter-connect
exception is an explicit setup failure, never an expected SQL error or query-only
engine skip. The driver marks the engine unavailable after setup failure; normal
successful setup and ordinary oracle error matching are retained.

## Replay temporary-directory ownership

In 0.13, `DuckDbOracle(testDirRoot = parent)` creates a fresh owned child under the
existing parent. Use `oracle.testDir` for the actual per-oracle directory; it is
not the supplied parent. Closing removes only that child without following file
or directory symlinks, including a child root replaced with a symlink. Parent
contents and symlink targets remain unowned. The no-argument constructor still
creates and owns a temporary directory. Constructor descriptors are unchanged;
the old behavior of deleting a supplied parent is intentionally not retained.

## DuckDB 2.0 / DuckLake 1.1

The [conservative final-1.1 reader](READING-1.1.md) requires an owned read session
on a [qualified DuckDB-backed route](READ-BACKENDS.md): direct Java Quack, read-only
local DuckDB or native Quack. Direct PostgreSQL has a separate
[guarded evolution tier](READ-POSTGRES-1.1.md). MySQL separately qualifies
[read-only existing-1.1 catalogs](READ-MYSQL-1.1.md) under its narrower scalar/layout
contract; native creation, upgrades, writes and scanner SQL remain unqualified.
Legacy APIs still reject nested-schema history and suppress bounds/pruning; the
explicit [hierarchy companion](SCHEMA-HIERARCHY.md) handles bounded names/paths.
This is qualified on official 2.0 artifacts, **not blanket 1.1 or connector support**.
Passing pinned native-preview CI is not passing every strict correctness gate.

The original [shipping qualification](../dev-docs/UPGRADE-DUCKDB-2.0.0.md) covers maintained
2.0 JDBC/local/native-Quack and Java Quack 0.8.0 routes separately, including protocol
v3 without embedded DuckDB in the direct Java reader. Default-off final inline reads
and all 1.1 writes remain guarded. Existing constructors and wire shapes are unchanged.
The subsequent driver scans/verifications through 0.13.0 are recorded separately; they do not
relabel that earlier full engine/corpus run as having used the newer driver.

Native probes have reproduced CDC, inline-flush, statistics, BLOB, lineage and
bucket-pruning failures on specific sampled engines. Results depend on actual
core/extension hashes, not just a version string or a main-branch merge. See the
[developer acceptance runbook](../dev-docs/DUCKLAKE-1.1-ACCEPTANCE.md) for qualification.

**Rollback requires a tested, consistent backup of metadata and data.** A 2.0
write/checkpoint can upgrade local `.db` storage even while the DuckLake format
remains 1.0. Swapping JDBC versions or editing a catalog-version string is not a
supported downgrade. Upgrade native Quack peers together; use normal remote TLS
configuration, not the loopback-only plaintext Docker test fixture settings.
