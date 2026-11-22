# Conservative DuckLake 1.1 reads

**Current development upgrade:** DuckDB 2.0.1/JDBC 2.0.1.0 preparation is not a
new certification of this tier. Native Quack rejects its `READ_ONLY` metadata
attachment; the 0.19 opt-in reader rejects that native route before pool/network
initialization. Direct Java Quack
now targets the owner-verified 0.14.0, which does not remove that native limitation.
[Candidate status](../dev-docs/UPGRADE-DUCKDB-2.0.1.md).

**Implementation milestone complete, October 25, 2026**, for the declared opt-in
development scope below. The [closeout checkpoint](../dev-docs/R07-SCOPE-AND-QUALITY-CHECKPOINT.md)
records accepted library/connector revisions, final-code checks, reused evidence
and specific pending upstream tests. This does not enable default-on reads or writes.

Available from **0.13.0**, not 0.12.0. The original qualification was an
explicit, limited read tier over **direct Java Quack**, read-only local DuckDB files
and native Quack, qualified
against official DuckDB **2.0.0**, DuckLake `417a9117f5` and Quack `f96420ed46`
(protocol v3). It is not full 1.1 support,
blanket PostgreSQL/MySQL certification or permission to write/migrate a catalog.
See [qualified backend routes and restrictions](READ-BACKENDS.md) and the
[current implementation/verification checkpoint](../dev-docs/R07-SCOPE-AND-QUALITY-CHECKPOINT.md);
R07's broad acceptance/rollout remains separate from completed scoped implementation.
Direct PostgreSQL additionally has an explicit [narrower projection subset](READ-POSTGRES-1.1.md),
not the full DuckDB-backed tier described below.
MySQL has a separate [existing-catalog read-only subset](READ-MYSQL-1.1.md), not
native creation/upgrade/write support. Its 0.4/1.0 lane remains available.

## Enable and use an owned read session

```kotlin
val catalog = JdbcDucklakeCatalog(DucklakeCatalogConfig().apply {
    catalogDatabaseUrl = "jdbc:quack://host:9494"
    catalogDatabasePassword = token
    dataPath = "/shared/lake"
    enableFinal11Reads = true
})

catalog.use { c ->
    val plan = c.readSession(java.util.function.Supplier {
        val snapshot = c.currentSnapshotId
        val table = c.getTable("main", "events", snapshot) ?: error("Table not found")
        val columns = c.getTableColumns(table.tableId, snapshot)
        val files = c.getDataFiles(table.tableId, snapshot)
        val inline = c.getInlinedDataInfos(table.tableId, snapshot)
            .filter { it.hasLiveRows }
            .flatMap { c.readInlinedDataDecoded(table.tableId, it.schemaVersion, snapshot, columns) }
        files to inline
    })
    // The engine must scan plan.first with the catalog's lineage/delete/schema rules.
    // plan.second contains only inline rows, not the whole table.
}
```

The flag defaults to **false**. Use **`readSession` for all catalog reads**;
metadata access outside it fails explicitly. This makes layout/hierarchy
validation and the data queries see the same metadata snapshot. Validation is
repeated for each new session, never cached across migrations or native commits.
The current DuckDB-backed tier uses `jdbc:quack:` and existing-file `jdbc:duckdb:`.
`jdbc:duckdb:quack:` remains an explicit native legacy read/write opt-in, not a
supported `enableFinal11Reads` reader. Applications supply the selected driver; direct Java Quack
still requires no embedded DuckDB JDBC. Local readers are database-level read-only.
The former native metadata-only initializer is not a supported 0.19 reader. Other transports
remain rejected except the separately documented `jdbc:postgresql:` and existing-`jdbc:mysql:` subsets.
Read the route-specific restrictions above before enabling.

## Supported scope and deliberate fallbacks

- Real final **`1.1`** inline names, scalar/nested STRUCT/LIST/MAP values, NULLs,
  row IDs, begin/end snapshots, historical versions and CDC candidates.
- File/delete descriptors, partitions, schema/column metadata, snapshot listings,
  timestamp lookup and existing count APIs. Gross/advisory statistics are not a
  new exact `COUNT(*)` optimization contract. The opt-in 1.1 live-count API rejects
  historical file-backed counts and unknown active delete counts: a snapshot-aware
  scan is required, not a zero default or assumed bound. Negative net counts fail
  as corruption. Legacy 0.4/1.0 behavior is unchanged.
- Existing public records, Java constructors and fragment JSON remain unchanged.
  Advisory 1.1 row-group counts are omitted, not fabricated as zero.
  The optional [rich metadata companion](READ-METADATA.md) exposes parent IDs,
  nullable exactness/row-group counts and actual layout/peer provenance without
  changing these legacy values or qualifying pruning/aggregates. The separate
  [parent-aware hierarchy reader](SCHEMA-HIERARCHY.md) qualifies bounded names and
  storage references without unlocking legacy flat APIs or physical scans.
- Missing columns in older inline schemas project their **qualified scalar initial
  defaults**, using the target snapshot's metadata. Ordinary raw/decoded reads and
  CDC share the same projection. This never replaces an existing stored NULL or
  substitutes a later insert default for the original initial default.
- Guarded inline evolution maps fields by stable IDs through add/drop/rename/reorder,
  including STRUCTs inside LISTs/MAPs. Same-named replacement fields do not reuse old
  values. NULL parents/elements and empty containers are preserved. Physical STRUCT
  field order may differ; names and leaf types must still match the source metadata.
- Qualified scalar promotions use native numeric widening and non-timezone-dependent
  DATE/timestamp precision promotions. Raw/decoded reads and CDC use the target
  snapshot's schema; historical reads retain their historical names/types.
- Finite TIME/TIME_NS/TIMETZ, INTERVAL, TIMESTAMPTZ_NS and SQL NULL-typed values,
  recursively within STRUCT/LIST/MAP. Nanoseconds, offset seconds and independent
  interval month/day/microsecond components are preserved. Finite BCE/large native
  dates and timestamps decode without Java driver sentinel values.
- Legacy column statistics expose **NULL MIN/MAX endpoints**, even when a native
  exactness flag is true. Range-pruning requests return all active file IDs. The
  old DTOs cannot carry exactness, so this sacrifices optimization rather than rows.
- Legacy reads of catalogs with **any nested-schema history** are rejected, including retired child
  rows. Missing `parent_schema_id` is an error, not an assumption that every schema
  is a root. Use the explicit parent-aware companion instead of flattening names.
  Raw parent-ID inspection is available through the rich metadata companion;
  parent-aware qualification/path resolution is provided by R05, not a relaxed legacy guard.

### Missing global statistics after native replacement

Native keyed DELETE+INSERT can leave global column-statistics rows absent.
Absence is not an empty table or evidence for exact pruning. The guarded reader
still returns current live counts from qualified file/inline/delete metadata,
exposes no invented global bounds, and retains all active files for range requests.
Historical file counts and reader-side ANALYZE remain explicitly unsupported.
Opening or repeating a read never repairs the metadata.

The 2.0.1 regressions cover two successive replacements with smaller/negative
extrema on local files, Java Quack and PostgreSQL. The separate legacy 1.0 contract
also covers native Quack, native CHECKPOINT and explicitly requested library
ANALYZE: CHECKPOINT does not restore the missing global rows; only explicit ANALYZE
rebuilds them and advances the snapshot. **11 focused tests pass**, zero skips.
This does not qualify native MySQL mutation or enable 1.1 maintenance/writes.

## Explicitly unsupported inline projections

The reader rejects these rather than silently returning wrong values:

- Missing source columns with unqualified initial-default types, including whole
  STRUCT/LIST/MAP defaults (also rejected by native column-default DDL). Qualified
  literal scalar defaults on added nested fields are supported under the rules above.
- Narrowing, text-to-number casts, container-kind changes and timezone-dependent
  promotions without a qualified session-zone contract. These are not arbitrary
  user-supplied ALTER expressions or a generic coercion engine.
- Physical leaf-type drift or missing/extra/renamed physical fields. Reordering alone
  is allowed, but the reader never casts mismatched physical payloads into apparent
  validity. Column/depth/type/projection budgets fail explicitly when exceeded.
- Recorded non-literal or unknown initial-default histories for missing fields.
  In particular, shipping DuckLake may wrongly accept a non-literal added STRUCT
  field; this reader rejects that history rather than returning invented NULLs.
- VARIANT (including nested/NULL-valued VARIANT), temporal infinities and TIME 24:00
  (also TIME_NS/TIMETZ). These have no qualified canonical Java representation here;
  raw payload reads reject them too. This is not a conversion to midnight, a finite
  sentinel or a driver-internal VARIANT storage map.
  Qualified scalar families are Boolean, signed/unsigned integers, floating point,
  decimal, VARCHAR/JSON/BLOB, UUID, finite date/time/timestamp/interval families and
  SQL NULL, recursively within STRUCT/LIST/MAP. Native-disallowed TIME → TIME_NS
  ALTER is not treated as a supported promotion.
- Opt-in empty ordinary projections through the legacy list API: use `countInlinedRows`
  for counts. The [decoded page API](READ-INLINE-PAGES-1.1.md) instead supports
  identity-only empty projections; CDC can also use its row/snapshot metadata.

Requested columns must come from the target snapshot's metadata. Stored NULLs
remain NULL; a literal default string `NULL` is not an SQL NULL sentinel. The adapter
never evaluates arbitrary default expressions: initial-default text is one bound
VARCHAR value strictly cast to a whitelisted target type, not SQL source. Malformed
values, invalid casts and overflow fail instead of becoming NULL. Native
query failures and missing physical system columns propagate instead of becoming
empty reads. Raw-value reads do not bypass these safety checks.

## R07 acceptance and rollout boundary

For missing physical file fields, the additive
[decoded initial-default API](FILE-INITIAL-DEFAULTS-1.1.md) exposes the same literal
history/type validation used by inline evolution. Callers must independently prove
physical absence and preserve stored/parent NULLs; the library does not scan files.
MySQL missing-field evolution is still rejected.

The [R07 acceptance report](../dev-docs/FINAL-1.1-R07-READ-ACCEPTANCE.md) records the
passing five-route library matrix and unchanged full corpus/ABI/wire/JVM controls,
alongside the still-failing strict native gates. This is not a blanket native or
connector release. File/inline row-ID allocation is not SQL insertion order;
embedded absolute IDs take precedence and nullable starts stay NULL. Historical
merge output can include later rows, so data snapshot tags still need filtering.

Parquet delete files with embedded snapshots need per-position filtering even
when `partial_max` is NULL. Puffin may be a bare deletion-vector-v1 blob or a
container of snapshot-tagged cumulative blobs; consumers must select/window the
applicable vectors, not blindly self-cancel an identical current/previous path.
Geometry file metadata is qualified, not a library inline or connector decoder.

Use bounded companion pages and caller total budgets where complete enumeration
is needed; legacy list-returning APIs are not advertised as streaming. A read
session is not a physical-file lease or cleanup permission. Both connector agents
must qualify their own scans/CDC/worker rollout; read defaults, 1.1 writes and
automatic migration remain unchanged.

## Temporal value contract and consumer handoff

Decoded reads and decoded CDC use `LocalTime`, `OffsetTime`, `LocalDate`,
`LocalDateTime`, UTC `OffsetDateTime` and `DucklakeInterval(months, days, micros)`.
Intervals do not collapse months into days or elapsed hours into calendar days.
Malformed interval tokens, partial matches and component overflow fail as corruption.

**Intentional opt-in raw contract change in 0.13.0:** every final-1.1
projected root containing a temporal leaf returns native VARCHAR text, including
the entire STRUCT/LIST/MAP root. Raw CDC uses the same rule. Even DATE/timestamp
roots formerly returned as driver objects now return text; non-temporal roots and
legacy-format raw paths are unchanged. Physical type validation and native schema
evolution happen before text projection. Raw text is decoded for validation, so
unsupported edges cannot bypass the guards by requesting raw values.

Trino/Doris agents must use decoded APIs or explicitly adopt this text contract
before enabling the opt-in reader; neither plugin is claimed updated or verified
by this library increment. Published records, constructors and fragment JSON do
not change. See the [consumer handoff](../dev-docs/DUCKLAKE-1.1-CONSUMER-CONTRACT.md).

## No writes, migration or connector rollout implied

**Shipping-native gaps remain.** The original 2.0.0 strict upstream R02 gates failed
for legacy STRUCT read/flush, non-literal added-field rejection and a same-transaction
STRUCT crash. The unchanged task now passes 3/3 on the 2.0.1 candidate; that scoped
upstream progress does not qualify all native writer/maintenance behavior.
See the [current candidate record](../dev-docs/UPGRADE-DUCKDB-2.0.1.md) before rollout.
The separate R03 interval persistence gate also fails: native flush changes
`1 day 100:00:00.123456` to `5 days 04:00:00.123`, losing sub-millisecond precision
and changing day/microsecond components. Qualified inline reads do not repair
native Parquet persistence. Negative/extreme component reader fixtures are not a
claim that native INSERT/flush accepts them.
The original R04 retyped-bounds migration gate now passes unchanged on 2.0.1 (1/1).
Rich metadata still exposes raw values and flags only; passing that native case
does not enable exact aggregates/pruning or certify every historical bound.

All **1.1 mutations remain blocked**, including file registration, DDL, ANALYZE,
expiry and cleanup acknowledgements. The reader never bootstraps or migrates a
catalog. Coordinate native migration externally and retain a tested backup; older
engines cannot necessarily reopen a `.db` after a newer engine writes it.

The catalog is metadata/inline access, not a Parquet query engine. Trino/Doris agents
must adopt the flag/session and projection contracts and independently qualify
their physical scans, CDC filtering and worker/coordinator behavior.
The session is not a physical-file lease after planning; existing retention/grace
and cleanup coordination obligations still apply.

See [read verification](../dev-docs/FINAL-1.1-READ-RESULTS.md),
[compatibility](COMPATIBILITY.md) and the
[COMMIT outcome contract](COMMIT-OUTCOME-CONTRACT.md).
