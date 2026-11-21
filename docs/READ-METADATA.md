# Rich final-1.1 read metadata

Available from **0.13.0**, through
`JdbcDucklakeCatalog.readMetadata(): DucklakeReadMetadata`. This is an additive,
read-only companion; existing `DucklakeCatalog` methods, records, constructors and
fragment JSON are unchanged. It requires **`enableFinal11Reads=true`**, a
[qualified DuckDB-backed, PostgreSQL or existing-MySQL route](READ-BACKENDS.md) and an owned `readSession`.
Other formats/routes fail explicitly, rather than
claiming missing metadata is known. See [setup and reader limits](READING-1.1.md).

```kotlin
catalog.readSession(java.util.function.Supplier {
    val metadata = catalog.readMetadata()
    val profile = catalog.readBackendProfile()
    val snapshot = profile.snapshotId
    val schemas = metadata.listSchemaMetadata(snapshot)
    // Choose a table ID from the same pinned session's qualified table discovery.
    val files = metadata.getFileReadMetadata(tableId, snapshot)
    val fileStats = metadata.getFileColumnMetadata(tableId, snapshot)
    // This API deliberately has no historical snapshot parameter:
    val currentNativeTableStats = metadata.getTableColumnMetadata(tableId)
    // Consume raw metadata only under the rules below; this is not a query engine.
})
```

## Capabilities describe this session, not a version guess

On DuckDB-backed routes, `getReadMetadataCapabilities()` returns the visible head snapshot, actual engine
version/source ID, loaded DuckLake/Quack extension revisions (NULL if not loaded),
the unsigned-extension setting, JDBC driver version, access route/backend and
observed physical columns/types. This is **observed peer provenance**, not proof of
which historical writer produced a file, a checksum attestation or universal backend
certification. No advertised metadata feature is inferred from `1.1-dev1`.
The route identifies whether SQL executes remotely or locally; the JDBC driver's
advertised version is not an artifact checksum or necessarily its Maven version.
PostgreSQL/MySQL are not described by these DuckDB-specific facts: this one method rejects
that route instead of inventing a source ID or primitive unsigned-extension flag.
Use `readBackendProfile()` for SQL-server provenance and metadata/hierarchy API
availability; the other rich-metadata operations are qualified under the
[PostgreSQL](READ-POSTGRES-1.1.md) and [existing-MySQL](READ-MYSQL-1.1.md) contracts. Existing capability
records/constructors/JSON are unchanged.

The reader verifies the required native columns/types for schema parentage, data
and delete row groups, file exactness and table exactness. Missing/wrong-type columns
fail; they do not become false capabilities or synthesized NULL rows. Layout reads
and data reads share the owned transaction. Validation is repeated, never cached
across sessions/migrations.

The four metadata-presence flags are true only after validation. R05 additionally
sets `qualifiedNestedSchemaResolution=true` for the explicit
[hierarchy companion](SCHEMA-HIERARCHY.md), not legacy flat APIs. The separate
`qualifiedRangePruning`, `qualifiedExactAggregates` and `qualifiedWrites` flags
remain **false**. Accessing raw metadata does not relax any existing guards.

## Value semantics

- **Parent IDs:** `listSchemaMetadata(snapshot)` returns active schema records with
  `parentSchemaId`. NULL denotes root under this session's validated parent-ID
  capability, never schema ID 0. It preserves names and physical path flags; it does
  not flatten hierarchy, resolve qualifications or construct nested paths. Legacy
  APIs still reject any nested-schema history. Use the R05 hierarchy companion for
  validated graph/name/path resolution.
- **File metadata:** `getFileReadMetadata(tableId, snapshot)` returns active data/delete
  associations by IDs, with independent `rowGroupCount` and `deleteRowGroupCount`.
  NULL = unknown, including migrated files and Puffin deletes; 0 stays 0. Counts are
  advisory and never replace footer validation or invent splits. `recordCount` is
  gross physical data rows, not live rows; `deleteCount` belongs to the joined delete
  file, not a new CDC delta. NULL `deleteFileId` means no joined active delete file.
- **File bounds:** `getFileColumnMetadata(tableId, snapshot)` returns stored stats for
  active files, preserving independent nullable `minIsExact`/`maxIsExact`: NULL
  unknown, false inexact, true exact **as recorded**. A missing bound remains missing
  even with a true flag. No values/flags/counts/NaN flags are filled in or normalized.
- **Native table bounds:** `getTableColumnMetadata(tableId)` returns the native
  unversioned rows visible to this transaction. These are **not historical aggregate
  statistics**, and are not recomputed from files or substituted for historical rows.

Bound strings are raw metadata, **not cast to the snapshot's logical column type**.
The catalog does not record the original file type. Old/migrated bounds can describe
an earlier type, and even a true exactness flag does not establish type compatibility,
live-row exactness after deletes, missing-column defaults or NaN safety. Do not use
these APIs for exact MIN/MAX or range exclusion without a separately qualified
algorithm. Existing legacy MIN/MAX suppression and retain-all 1.1 range pruning
remain unchanged. Unknown counts/flags are never zero/false/exact.

`getLiveRowCount` on the opt-in final-1.1 tier now refuses historical file-backed
counts and unknown active delete counts. Physical merge output may contain later
rows and consolidated deletes may contain later deletions, so historical metadata
totals can overcount **or** undercount; they are not a guaranteed lower bound. Use
a snapshot-aware scan. Negative net counts fail rather than clamp to zero. This
development-tier safety narrowing does not change old record/JSON shapes or legacy
format behavior. See [R07 acceptance](../dev-docs/FINAL-1.1-R07-READ-ACCEPTANCE.md).

Every new companion record uses explicit JSON NULLs for its nullable fields. The
nested legacy `DucklakeSchema`/`DucklakeFileColumnStats` records keep their existing
omit-NULL JSON shapes. No new fields are added to existing writer fragments.

Reads reject invisible/invalid requested snapshots, negative stored counts, NULL
required fields, results above 65,536 rows, and transferred text above 16,384
characters. SQL limits and bounded text projections apply before transfer; they
fail explicitly rather than silently truncate the returned metadata. There is no
cross-session capability cache or permission to query without an owned session.

## Native acceptance and consumer handoff

The original 2.0.0 peer failed pristine `v10_retyped_bounds.test`: migration retained
suspect timestamp/float bounds. The unchanged strict task now passes on the 2.0.1
candidate. This does not qualify every stored bound's historical writer/type,
delete/default semantics or an optimizer algorithm. The companion still exposes
raw values only; conservative reader tests retain an explicitly authored unconverted
bound to ensure it never becomes trusted typed pruning. See the
[current qualification record](../dev-docs/UPGRADE-DUCKDB-2.0.1.md).

Trino/Doris agents must explicitly adopt this optional API and its nullability,
snapshot and raw-bound semantics before relying on it. Their implementations and
physical scans are not certified here. All 1.1 writes and automatic migration stay
disabled. [Support/evidence](../dev-docs/TODO-DUCKLAKE-1.1-SUPPORT.md) and
[consumer contract](../dev-docs/DUCKLAKE-1.1-CONSUMER-CONTRACT.md) define the remaining
backend/rollout and write work. Parent-aware schema/path semantics and their limits
are in [Schema hierarchy](SCHEMA-HIERARCHY.md).
