# ducklake-catalog

The shared **DuckLake catalog layer** for JVM engines — a JDBC/jOOQ client for the
`ducklake_*` metadata schema that DuckDB's `ducklake` extension writes to a SQL catalog
backend (Postgres, MySQL, DuckDB). It is the common dependency consumed by the
[Trino](https://github.com/brikk/trino-ducklake) and
[Doris](https://github.com/brikk/doris-ducklake) DuckLake connectors.

Published to **Maven Central** under the `dev.brikk.ducklake` group.

## Modules

| Artifact | Coordinates | Purpose |
| --- | --- | --- |
| Catalog | `dev.brikk.ducklake:ducklake-catalog` | Kotlin/jOOQ client for the DuckLake catalog metadata schema (main library). |
| Catalog test fixtures | `dev.brikk.ducklake:ducklake-catalog` (`test-fixtures` variant) | `TestingDucklake*CatalogServer` + testing helpers for downstream test suites. |
| Corpus replay | `dev.brikk.ducklake:ducklake-test-corpus-replay` | Engine-agnostic replay harness (DuckDB oracle, SLT parser/driver, `ReplayReadEngine` seam) for the upstream DuckLake sqllogictest corpus. Test-only; ships **no** corpus SQL. |
| SLT format | `dev.brikk.ducklake:slt-format` | Standalone, dependency-free (stdlib-only) parser, model, and expander for the DuckDB-dialect sqllogictest (`.test`) format. `SltParser` (skip-don't-throw), `SltModel`, and the pure `SltExpander` that flattens loops/foreach/conditionals/templates into concrete SQL. Consumed by corpus replay; usable on its own. |

`jooq-custom-naming` is a codegen-time-only helper and is **not** published.

## Using it as a dependency

Latest release version: **0.23.0**

See [user documentation](docs/README.md) for compatibility, producer contracts and
[release notes](docs/releases/RELEASE-0.23.0.md). This version adds SQL-limited
keyset pages for DuckLake 1.0 decoded inline CDC and positional inline deletes,
and resolves the positional ledger in the schema that owns `ducklake_data_file`.
It retains decoded map-key identity, exact native inlined timestamps, current
column defaults with a pre-0.4 read fallback,
strict nested BLOB validation, signed `NaN` support, and direct binary32 `REAL`
decoding. Callers compiled against 0.20.0 or earlier that use `DucklakeColumn.copy`
or Kotlin constructor default arguments must recompile.
Since 0.14.0 the default reader refuses final 1.1 catalogs.
Upgrading from 0.12.x? Read the [0.13.0 upgrade guidance](docs/SNAPSHOT-UPGRADE.md) first. Consumers upgrading from before
0.10.0 must adopt its [nullable row-ID contract](docs/releases/RELEASE-0.10.0.md).

### Gradle (Kotlin DSL)

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("dev.brikk.ducklake:ducklake-catalog:0.23.0")

    // Optional: shared Testcontainers-based catalog fixtures for your tests
    testImplementation(testFixtures("dev.brikk.ducklake:ducklake-catalog:0.23.0"))

    // Optional: the DuckLake corpus replay harness (test-only)
    testImplementation("dev.brikk.ducklake:ducklake-test-corpus-replay:0.23.0")

    // Optional: the standalone SLT (.test) format parser/model/expander (dependency-free)
    implementation("dev.brikk.ducklake:slt-format:0.23.0")
}
```

> The `test-fixtures` variant is resolved via Gradle Module Metadata, so consuming it with
> `testFixtures(...)` requires Gradle (Maven consumers use the classifier directly, below).

### Gradle (Groovy DSL)

```groovy
dependencies {
    implementation 'dev.brikk.ducklake:ducklake-catalog:0.23.0'
    testImplementation testFixtures('dev.brikk.ducklake:ducklake-catalog:0.23.0')
    testImplementation 'dev.brikk.ducklake:ducklake-test-corpus-replay:0.23.0'
    implementation 'dev.brikk.ducklake:slt-format:0.23.0'
}
```

### Maven

```xml
<dependency>
  <groupId>dev.brikk.ducklake</groupId>
  <artifactId>ducklake-catalog</artifactId>
  <version>0.23.0</version>
</dependency>

<!-- Test fixtures (classifier) -->
<dependency>
  <groupId>dev.brikk.ducklake</groupId>
  <artifactId>ducklake-catalog</artifactId>
  <version>0.23.0</version>
  <classifier>test-fixtures</classifier>
  <scope>test</scope>
</dependency>

<!-- Standalone SLT (.test) format library -->
<dependency>
  <groupId>dev.brikk.ducklake</groupId>
  <artifactId>slt-format</artifactId>
  <version>0.23.0</version>
</dependency>
```

### Snapshots

Development snapshots are published from `main` to the Central Portal snapshots repo. Add:

```kotlin
repositories {
    mavenCentral()
    maven {
        url = uri("https://central.sonatype.com/repository/maven-snapshots/")
        mavenContent { snapshotsOnly() }
        content { includeGroup("dev.brikk.ducklake") }
    }
}
// then depend on e.g. dev.brikk.ducklake:ducklake-catalog:<version>-SNAPSHOT
```

## Bounded Cleanup API

Version `0.9.0` adds bounded cleanup APIs:

- `listScheduledFileBatch(cutoff, limit)`: at most 1024 selected raw queue tuples, including
  their timestamps for exact acknowledgement. Identical tuples describe equivalent requests.
- `listRetainedFileReferencePage(kind, afterFileId, limit)`: SQL-limited, ascending keyset pages
  of data or delete references, with page-local latest table/schema hierarchy. Includes retired
  and dropped owners; excludes the deletion queue.
- `getCleanupDataPath()`: bounded catalog-root projection, including duplicate detection.
- `removeSelectedScheduledFiles(entries)`: exact raw tuple equality, independent of supported
  path collations, in chunks of 64 predicates inside one guarded catalog transaction. At most 1024 input entries.

Path fields are limited to 16,384 characters, with SQL overflow sentinels so oversized metadata
is not first materialized in full. Consumers should plan within `readSession`, cap total inspected
references, and perform mutations afterward. These methods do not acquire ownership locks or
coordinate simultaneous import/deletion. Old APIs remain available for existing consumers;
new bulk maintenance must not use their unbounded fetches as a paging fallback.

Update consumers to matching published artifacts before deployment.

## Large catalogs

- `ensureRecommendedIndexes()` creates the [recommended secondary indexes](docs/RECOMMENDED-INDEXES.md)
  on a PostgreSQL or MySQL metadata database. Run it once after bootstrapping a new
  catalog; the library never changes an existing catalog's schema on open.
- `dropTable` deletes the table's `ducklake_table_stats` / `ducklake_table_column_stats`
  rows in the drop transaction, so create/drop-heavy workloads do not accumulate dead
  stats rows between expiry passes.
- `0.19.0` counts live rows with SQL aggregates and read-session-local
  memoization, and opens [bounded history pages](docs/HISTORY-PAGES.md) to the legacy 1.0 lane.
  See [consumer notes](dev-docs/CONSUMER-NOTES-0.19.md).
- `DucklakeCatalogConfig` exposes the metadata pool's `minIdleCatalogConnections`,
  `catalogConnectionIdleTimeout`, `catalogConnectionMaxLifetime` and
  `catalogConnectionTimeout` next to `maxCatalogConnections`, for shared database servers
  where every connection has a cost.

## DuckDB catalog transports

0.23.0 uses DuckDB JDBC **2.0.1.0** and a matching DuckDB **2.0.1**
Quack server, with Java Quack JDBC **0.14.0**. The 0.19 reader contract uses Java Quack by default and rejects the
unsupported native metadata-only `READ_ONLY` route early. An explicit native URL
still selects the legacy 1.0 read/write path with the read opt-in flag off.
See [candidate status and verification](dev-docs/UPGRADE-DUCKDB-2.0.1.md).
Published 0.18.0 artifacts retain their original runtime lane.
For an initialized DuckLake 1.0 metadata catalog:

| Route | `DucklakeCatalogConfig.catalogDatabaseUrl` | Required runtime driver |
|---|---|---|
| Local DuckDB file | `jdbc:duckdb:/path/catalog.db` | `org.duckdb:duckdb_jdbc:2.0.1.0` |
| Native Quack client (explicit opt-in) | `jdbc:duckdb:quack://host:9494?metadata_catalog=lake_meta` | JDBC 2.0.1.0; legacy 1.0 read/write only, opt-in metadata reader rejected before connecting |
| Direct Java Quack client | `jdbc:quack://host:9494` (optionally `/existing-server-catalog`) | `dev.brikk.duckdb:quack-jdbc:0.14.0` |

For both remote routes, pass the token in `catalogDatabasePassword`, not in shared
URLs. The direct Java route uses ordinary remote JDBC transactions and does not
need embedded DuckDB in the client process. Native clients/servers are
matched to 2.0.1; the owner verified the existing Java driver 0.14.0 without a new
driver implementation or release.
Applications supply their JDBC drivers. Local/direct JDBC routes expect initialized
metadata; the native Quack route uses DuckLake `ATTACH`, which can bootstrap missing
metadata through the native extension. No 1.1 migration is enabled by this library.
Quack serves metadata here; engines still need access to the actual Parquet data location.
DuckDB 2.0 defaults new lakes to 1.1. For read/write access, initialize them with
`DUCKLAKE_VERSION '1.0', AUTOMATIC_MIGRATION FALSE`; native Quack bootstrap does this
explicitly. Direct Java Quack 0.14.0 uses protocol v3 on the official 2.0 server; 0.12.0 and older
can abort read transactions after an early result close ([diagnosis](dev-docs/archive/QUACK-TRANSACTION-DIAGNOSIS-2026-11-03.md)).
See [compatibility](docs/COMPATIBILITY.md) and [shipping qualification](dev-docs/UPGRADE-DUCKDB-2.0.0.md).
The [current driver adoption](dev-docs/UPGRADE-DUCKDB-2.0.1.md) is separate from the
earlier full engine/corpus qualification.

## Compatibility status

- **0.23.0:** DuckLake **1.0** writes,
  DuckDB/JDBC **2.0.1 / 2.0.1.0**, with Java Quack JDBC **0.14.0**.
  The unsupported native READ_ONLY path is now an
  explicit early-rejection contract rather than a supported reader. The catalog library targets Java 17;
  building it requires JDK 25.
- **DuckLake 1.1 / DuckDB 2.0:** a [limited opt-in read tier](docs/READING-1.1.md)
  is available through direct Java Quack for root-schema catalogs. It is not full
  1.1 schema/type/statistics support. The limited reader is tested on official 2.0
  artifacts; all 1.1 writes
  remain disabled.
- Version 0.13.0 moves to the DuckDB 2.0 lane, adds the opt-in 1.1 reader, and
  includes behavior changes for writers; see the [release notes](docs/releases/RELEASE-0.13.0.md).
- Passing JVM tests or pinned native-preview CI does not qualify every native
  correctness case. Source merges are not proof a fix is in a shipping binary.
- **Rollback requires a tested backup:** the preview write/checkpoint rehearsal made
  local metadata unreadable by 1.5.6 even while the DuckLake format stayed 1.0.
  See [compatibility and rollback limits](docs/COMPATIBILITY.md).

Before adopting 0.13.0, read the
[upgrade guidance](docs/SNAPSHOT-UPGRADE.md), including uncertain
COMMIT handling and ANALYZE's intentional metadata-only snapshots.

## Development

[Developer documentation](dev-docs/README.md) contains build/test instructions,
release procedures, active work and the historical archive. It is separate from
the public [user guides](docs/README.md).

## License

Apache License 2.0 — see [LICENSE](LICENSE).
