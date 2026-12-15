/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.brikk.ducklake.catalog

import com.fasterxml.uuid.Generators
import com.fasterxml.uuid.impl.TimeBasedEpochGenerator
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.brikk.ducklake.catalog.SnapshotRange.activeAt
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_COLUMN_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_PARTITION_VALUE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_VARIANT_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_INLINED_DATA_TABLES
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_METADATA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_INFO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA_VERSIONS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SNAPSHOT
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SNAPSHOT_CHANGES
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE_COLUMN_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE_STATS
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeColumnMappingRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeDataFileRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeDeleteFileRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeFileColumnStatsRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeFilePartitionValueRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeNameMappingRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeSnapshotRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableColumnStatsRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableStatsRecord
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.SQLDialect
import org.jooq.Table
import org.jooq.conf.RenderQuotedNames
import org.jooq.conf.Settings
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import org.jooq.tools.jdbc.JDBCUtils
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.TreeMap
import java.util.TreeSet
import javax.sql.DataSource

/**
 * JDBC implementation of [DucklakeCatalog] over the DuckLake metadata tables. Reads delegate to query
 * collaborators sharing one [JdbcDucklakeReadContext]; every mutation runs in this class's write
 * transaction ([executeWriteTransaction]) or maintenance transactions.
 */
class JdbcDucklakeCatalog(config: DucklakeCatalogConfig) : DucklakeCatalog {

    private val dataSource: DataSource
    internal val hikariDataSource: HikariDataSource
    private val dialect: SQLDialect
    private val jooqSettings: Settings
    /** jOOQ configuration template (dialect, settings, Quack read-wrapping listener); derived per connection. */
    private val jooqConfiguration: org.jooq.Configuration
    private val metadata: MetadataQuery

    /** Pool-backed context: each statement checks out a connection and autocommits. */
    private val pooledDsl: DSLContext
    private val formatAdmission: DucklakeFormatAdmission
    private val reads: JdbcDucklakeReadContext
    private val columnReads: JdbcDucklakeColumnReads
    private val inlinedRows: JdbcDucklakeInlinedRows
    private val inlinedDeletes: JdbcDucklakeInlinedDeletes
    private val statistics: JdbcDucklakeStatistics
    private val rangePruning: JdbcDucklakeRangePruning
    private val dataFiles: JdbcDucklakeDataFileReads
    private val deletions: JdbcDucklakeDeletionReads
    private val layout: JdbcDucklakeLayoutReads
    private val readSessionControl: ThreadLocal<DucklakeReadSessionControl?> = ThreadLocal()

    /** The context reads use: the thread's read session if one is open, else the pool. */
    private val dsl: DSLContext get() = reads.dsl

    /** Redacted; used only in diagnostics. The pool holds the URL it connects with. */
    private val catalogDatabaseUrl: String = JdbcUrlDiagnostics.redact(config.catalogDatabaseUrl ?: "<unset>")

    init {
        @Suppress("SENSELESS_COMPARISON")
        if (config == null) throw NullPointerException("config is null")

        val strictReads = config.enableFinal11Reads
        this.formatAdmission = DucklakeFormatAdmission(catalogDatabaseUrl, config.requiredCatalogFormat, strictReads)

        val hikariConfig = HikariConfig()
        val configuredUrl: String = requireNotNull(config.catalogDatabaseUrl) {
            "DucklakeCatalogConfig.catalogDatabaseUrl is required " +
                "(jdbc:quack://… for the preferred remote Quack driver, jdbc:postgresql://…, jdbc:duckdb:…)"
        }
        val spec11ReadRoute = if (strictReads) Spec11ReadRoute.forUrl(configuredUrl) else null
        if (spec11ReadRoute == Spec11ReadRoute.LOCAL_DUCKDB) {
            hikariConfig.addDataSourceProperty("duckdb.read_only", "true")
            hikariConfig.isReadOnly = true // Hikari must not try to flip the driver's database-level access mode.
        }
        if (spec11ReadRoute == Spec11ReadRoute.MYSQL) {
            hikariConfig.addDataSourceProperty("connectionTimeZone", "UTC")
            hikariConfig.addDataSourceProperty("forceConnectionTimeZoneToSession", "true")
            hikariConfig.addDataSourceProperty("preserveInstants", "true")
        }
        val dialectInferenceUrl: String
        val metadataQuery: MetadataQuery
        if (QuackBackedDuckDbCatalogUrl.matches(configuredUrl)) {
            // `jdbc:duckdb:quack://host:port[?metadata_catalog=name]`: an in-memory DuckDB connection whose
            // init script loads quack + ducklake, creates the Quack secret, ATTACHes the remote catalog
            // and USEs its metadata schema, so bare `ducklake_*` references resolve to remote metadata.
            // The opt-in reader attaches the metadata only. The token goes into CREATE SECRET, not the
            // JDBC user/password.
            val password = config.catalogDatabasePassword
            val quack = if (strictReads) {
                QuackBackedDuckDbCatalogUrl.parseRead(configuredUrl, password)
            } else {
                QuackBackedDuckDbCatalogUrl.parse(configuredUrl, password, config.dataPath)
            }
            hikariConfig.jdbcUrl = QuackBackedDuckDbCatalogUrl.UNDERLYING_JDBC_URL
            hikariConfig.connectionInitSql =
                if (strictReads) quack.readConnectionInitSql() else quack.connectionInitSql()
            dialectInferenceUrl = QuackBackedDuckDbCatalogUrl.UNDERLYING_JDBC_URL
            // Quack RPC's optimizer rejects shapes the local binder plans against the attached catalog
            // (same-table multi-scan, multi-table JOINs); those queries run server-side through
            // quack_query_by_name.
            metadataQuery = QuackWrappedMetadataQuery(quack.metadataCatalog())
        }
        else {
            hikariConfig.jdbcUrl = configuredUrl
            if (config.catalogDatabaseUser != null) {
                hikariConfig.username = config.catalogDatabaseUser
            }
            if (config.catalogDatabasePassword != null) {
                hikariConfig.password = config.catalogDatabasePassword
            }
            // The Java Quack driver executes DuckDB SQL, but jOOQ does not recognise jdbc:quack URLs and
            // its DEFAULT dialect renders invalid INSERT aliases and cleanup predicates.
            dialectInferenceUrl = if (configuredUrl.startsWith("jdbc:quack:")) "jdbc:duckdb:" else configuredUrl
            metadataQuery = DirectMetadataQuery()
        }
        hikariConfig.maximumPoolSize = config.maxCatalogConnections
        hikariConfig.minimumIdle = config.minIdleCatalogConnections
        hikariConfig.connectionTimeout = config.catalogConnectionTimeout.toMillis()
        config.catalogConnectionIdleTimeout?.let { hikariConfig.idleTimeout = it.toMillis() }
        config.catalogConnectionMaxLifetime?.let { hikariConfig.maxLifetime = it.toMillis() }
        // A per-catalog pool name keeps several catalogs in one JVM apart in logs and metrics. Every
        // catalog operation holds a connection for at most seconds; anything past 2 minutes is a leak.
        hikariConfig.poolName = "ducklake-catalog-" + Integer.toHexString(configuredUrl.hashCode())
        hikariConfig.leakDetectionThreshold = LEAK_DETECTION_THRESHOLD_MS

        this.hikariDataSource = HikariDataSource(hikariConfig)
        this.dataSource = hikariDataSource

        // An unrecognised URL falls back to SQLDialect.DEFAULT (portable SQL).
        this.dialect = JDBCUtils.dialect(dialectInferenceUrl)
        this.jooqSettings = Settings()
            // The ducklake_* tables use lowercase identifiers and none collides with a reserved word.
            .withRenderQuotedNames(RenderQuotedNames.EXPLICIT_DEFAULT_UNQUOTED)
            // Codegen hardcodes the `public` schema. On the Quack-backed path the metadata lives at
            // <metadata_catalog>.main and only unqualified names resolve (via the connection's USE).
            .withRenderSchema(false)
        if (metadataQuery is QuackWrappedMetadataQuery) {
            // Every SELECT runs server-side through quack_query_by_name (see ReadWrappingListener);
            // STATIC_STATEMENT inlines the bind values so the rendered SQL is self-contained.
            jooqSettings.withStatementType(org.jooq.conf.StatementType.STATIC_STATEMENT)
        }
        val configuration = org.jooq.impl.DefaultConfiguration().set(dialect).set(jooqSettings) // clones the settings
        if (metadataQuery is QuackWrappedMetadataQuery) {
            configuration.set(
                org.jooq.impl.DefaultExecuteListenerProvider(
                    QuackWrappedMetadataQuery.ReadWrappingListener(metadataQuery.metadataCatalogName),
                ),
            )
        }
        this.jooqConfiguration = configuration
        this.pooledDsl = DSL.using(configuration.derive(dataSource))
        this.metadata = metadataQuery
        this.reads = JdbcDucklakeReadContext(dialect, metadataQuery, pooledDsl, formatAdmission, spec11ReadRoute) {
            getSnapshot(it) != null
        }
        this.columnReads = JdbcDucklakeColumnReads(reads)
        this.inlinedRows = JdbcDucklakeInlinedRows(reads, columnReads)
        this.inlinedDeletes = JdbcDucklakeInlinedDeletes(reads)
        this.statistics = JdbcDucklakeStatistics(reads) { beforeAnalyzePublicationAction.run() }
        this.rangePruning = JdbcDucklakeRangePruning(reads)
        this.dataFiles = JdbcDucklakeDataFileReads(reads)
        this.deletions = JdbcDucklakeDeletionReads(reads, dataFiles)
        this.layout = JdbcDucklakeLayoutReads(reads)

        log.log(
            System.Logger.Level.INFO,
            "Initialized Ducklake JDBC catalog: {0} (jOOQ dialect: {1})",
            catalogDatabaseUrl, dialect)
    }

    /**
     * Returns a [DSLContext] scoped to a caller-supplied [Connection].
     * Writes routed through this context run on the caller's transaction rather
     * than checking out a fresh pool connection, so commits and rollbacks on the
     * caller's connection apply to every jOOQ-issued statement.
     *
     * Used by [DucklakeWriteTransaction] to keep all mutations on a
     * single transactional connection.
     */
    internal fun forConnection(connection: Connection): DSLContext =
        DSL.using(jooqConfiguration.derive(connection))

    /**
     * Statement cancellation/deadline opt-in; Supplier-only callers still have no deadline by default.
     * [control] must be unique to this outer session. Nested reads reuse it; attempting to replace
     * an existing session's control rejects rather than silently ignore a deadline/cancellation.
     */
    fun <T> readSession(control: DucklakeReadSessionControl, action: java.util.function.Supplier<T>): T {
        if (reads.session != null) {
            require(readSessionControl.get() === control) { "Cannot replace the control of an owned read session" }
            control.checkActive()
            return action.get()
        }
        control.claim()
        readSessionControl.set(control)
        try {
            control.checkActive()
            return readSession(action)
        } finally {
            readSessionControl.remove()
            control.finish()
        }
    }

    override fun <T> readSession(action: java.util.function.Supplier<T>): T {
        val control = readSessionControl.get()
        control?.checkActive()
        if (reads.session != null) {
            return action.get() // nested: reuse the outer session
        }
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            // SQL-server read sessions require both settings, independently of the format opt-in.
            // Never invoke an action under weaker isolation after a failed setup. DuckDB owns its
            // snapshot isolation regardless and retains best-effort unsupported setter handling.
            // HikariCP resets tracked connection state on return.
            if (dialect == SQLDialect.POSTGRES) {
                conn.isReadOnly = true
                // Inside the session's own transaction, not pgjdbc's session-level SET SESSION
                // CHARACTERISTICS: behind a transaction-pooling proxy (PgBouncer) that statement can run on
                // another server connection, leaving the session READ COMMITTED and leaking the setting to
                // other clients.
                conn.createStatement().use { it.execute(POSTGRES_READ_SESSION_ISOLATION) }
            } else if (dialect == SQLDialect.MYSQL) {
                conn.isReadOnly = true
                conn.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            } else {
                trySetting("read-only") { conn.isReadOnly = true }
                trySetting("REPEATABLE READ") { conn.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ }
            }
            val rawDsl = forConnection(conn)
            val sessionDsl = if (control == null) rawDsl else DSL.using(rawDsl.configuration().deriveAppending(
                org.jooq.impl.DefaultExecuteListenerProvider(control.listener()),
            ))
            reads.enterSession(sessionDsl)
            try {
                metadata.begin(sessionDsl)
                if (reads.spec11ReadRoute == Spec11ReadRoute.POSTGRES) {
                    sessionDsl.execute("SET LOCAL intervalstyle='postgres'")
                }
                if (reads.spec11ReadRoute == Spec11ReadRoute.MYSQL) Spec11MySqlLayout.requireSession(sessionDsl)
                control?.checkActive()
                return action.get().also { control?.checkActive() }
            }
            finally {
                reads.exitSession()
                try {
                    metadata.rollback(sessionDsl, conn) // nothing to commit; release the snapshot
                }
                catch (e: SQLException) {
                    log.log(System.Logger.Level.DEBUG, "readSession: rollback failed: {0}", e.message)
                }
            }
        }
    }

    private inline fun trySetting(what: String, set: () -> Unit) {
        try {
            set()
        }
        catch (e: SQLException) {
            log.log(System.Logger.Level.DEBUG, "readSession: backend does not support {0} ({1})", what, e.message)
        }
    }

    /** Writes must not run inside [readSession]: their own reads would see the pinned, stale snapshot. */
    private fun requireNotInReadSession(operation: String) {
        if (reads.session != null) {
            throw DucklakeInvalidOperationException(
                "Cannot $operation inside readSession: a read session pins a read-only snapshot for planning; " +
                    "run writes outside it",
            )
        }
    }

    /**
     * Runs a catalog initialization read and, if it fails because the `ducklake_*` metadata schema does not
     * exist (a reachable-but-un-bootstrapped catalog), rethrows a clear
     * [DucklakeCatalogNotInitializedException] instead of the opaque low-level SQL error. Any
     * other failure propagates unchanged.
     */
    private inline fun <T> guardInitialized(block: () -> T): T {
        try {
            return block()
        }
        catch (e: DataAccessException) {
            val sqlException = findSqlException(e)
            if (sqlException != null && isMissingCatalogSchema(sqlException)) {
                throw catalogNotInitialized("has no metadata schema (the ducklake_* tables are missing)", e)
            }
            throw e
        }
    }

    private fun catalogNotInitialized(detail: String, cause: Throwable? = null) =
        DucklakeCatalogNotInitializedException(
            "DuckLake catalog at \"$catalogDatabaseUrl\" $detail. Initialize the catalog once before " +
                "using it — e.g. attach it from DuckDB: INSTALL ducklake; LOAD ducklake; " +
                "ATTACH 'ducklake:<backend-connection>' AS lake (DATA_PATH '<data-path>'); " +
                "DETACH lake; — then retry.",
            cause,
        )

    private fun readLatestSnapshotId(ctx: DSLContext): Long = guardInitialized {
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        // A primitive long.class conversion turns SQL NULL into zero in jOOQ. Snapshot 0 is valid;
        // preserve the boxed NULL so an empty catalog cannot masquerade as initialized.
        val maxId: Long? = ctx.select(DSL.max(snap.SNAPSHOT_ID)).from(snap).fetchOne(0, Long::class.javaObjectType)
        maxId ?: throw catalogNotInitialized("has no initialized snapshot: ducklake_snapshot has no rows")
    }

    override val currentSnapshotId: Long
        get() = guardInitialized { readLatestSnapshotId(dsl) }

    override fun getSnapshot(snapshotId: Long): DucklakeSnapshot? = guardInitialized {
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        dsl.selectFrom(snap)
            .where(snap.SNAPSHOT_ID.eq(snapshotId))
            .fetchOne()
            ?.let { toDucklakeSnapshot(it) }
    }

    override fun getSnapshotAtOrBefore(timestamp: Instant): DucklakeSnapshot? = guardInitialized {
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        // Upstream (`AT (TIMESTAMP => ...)`): `WHERE snapshot_time <= ts ORDER BY snapshot_time DESC
        // LIMIT 1` — the LATEST-TIMED snapshot at or before the instant, which differs from the
        // highest-id one only when writers' clocks were not monotonic. snapshot_id DESC breaks ties
        // deterministically. SNAPSHOT_TIME is an OffsetDateTime column; compare at UTC.
        dsl.selectFrom(snap)
            .where(snap.SNAPSHOT_TIME.le(snapshotTimestampParameter(timestamp)))
            .orderBy(snap.SNAPSHOT_TIME.desc(), snap.SNAPSHOT_ID.desc())
            .limit(1)
            .fetchOne()
            ?.let { toDucklakeSnapshot(it) }
    }

    private fun snapshotTimestampParameter(timestamp: Instant): Field<OffsetDateTime> {
        if (dialect != SQLDialect.DUCKDB) return DSL.`val`(timestamp.atOffset(ZoneOffset.UTC))
        // jOOQ 3.19 renders TIMESTAMP(6) WITH TIME ZONE for bound OffsetDateTime values;
        // DuckDB rejects precision on this type (including via direct Java Quack).
        // Bind ISO-8601 text and use DuckDB's supported type spelling, without dropping UTC.
        return DSL.field("CAST({0} AS TIMESTAMPTZ)", DUCKLAKE_SNAPSHOT.SNAPSHOT_TIME.dataType,
            DSL.`val`(timestamp.toString())) // Instant includes seconds, even at an exact minute.
    }

    override fun listSnapshots(): List<DucklakeSnapshot> = guardInitialized {
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        dsl.selectFrom(snap)
            .orderBy(snap.SNAPSHOT_ID.desc())
            .fetch { toDucklakeSnapshot(it) }
    }

    override fun listSnapshotChanges(): List<DucklakeSnapshotChange> {
        val snapchg = DUCKLAKE_SNAPSHOT_CHANGES.`as`("snapchg")
        return dsl.selectFrom(snapchg)
            .orderBy(snapchg.SNAPSHOT_ID.desc())
            .fetch { toDucklakeSnapshotChange(it) }
    }

    /** SQL-paged retained snapshots, ascending by ID; legacy and opt-in final-1.1 formats. */
    fun listSnapshotsPage(afterSnapshotId: Long?, limit: Int): List<DucklakeSnapshot> {
        require(afterSnapshotId == null || afterSnapshotId >= 0) { "Invalid snapshot page cursor" }
        requireHistoryPage(limit)
        val s = DUCKLAKE_SNAPSHOT.`as`("snapshot_page")
        val rows = dsl.selectFrom(s).where(afterSnapshotId?.let { s.SNAPSHOT_ID.gt(it) } ?: DSL.trueCondition())
            .orderBy(s.SNAPSHOT_ID).limit(limit + 1).fetch { row ->
                requireHistoryDescriptor(
                    listOf(row.snapshotId, row.snapshotTime, row.schemaVersion, row.nextCatalogId, row.nextFileId))
                toDucklakeSnapshot(row)
            }
        if (rows.zipWithNext().any { (left, right) -> left.snapshotId == right.snapshotId }) {
            throw DucklakeCatalogCorruptionException("Duplicate snapshot page cursor")
        }
        return rows.take(limit)
    }

    /** SQL-paged legacy/final-1.1 history; not joined to snapshots, so expired conflict rows remain visible. */
    fun listSnapshotChangesPage(afterSnapshotId: Long?, limit: Int): List<DucklakeSnapshotChange> {
        require(afterSnapshotId == null || afterSnapshotId >= 0) { "Invalid snapshot-change page cursor" }
        requireHistoryPage(limit)
        val s = DUCKLAKE_SNAPSHOT_CHANGES.`as`("change_page")
        val maximum = ReadPageText.associationLimit(limit)
        val rows = dsl.select(ReadPageText.boundedRecordFields(s, "c", maximum)).from(s)
            .where(afterSnapshotId?.let { s.SNAPSHOT_ID.gt(it) } ?: DSL.trueCondition())
            .orderBy(s.SNAPSHOT_ID).limit(limit + 1)
            .fetch { row ->
                ReadPageText.requirePageText(row, maximum)
                val record = ReadPageText.recordSlice(dsl, s, row, 0)
                requireHistoryDescriptor(listOf(record.snapshotId))
                toDucklakeSnapshotChange(record)
            }
        if (rows.zipWithNext().any { (left, right) -> left.snapshotId == right.snapshotId }) {
            throw DucklakeCatalogCorruptionException("Duplicate snapshot-change page cursor")
        }
        return rows.take(limit)
    }

    private fun requireHistoryPage(limit: Int) {
        require(limit in 1..1024) { "History page requires limit in 1..1024" }
        val head = currentSnapshotId // Admission and initialization in the executing read view.
        if (reads.readsSpec11Catalog(dsl)) reads.requireReadPage(0, head, limit)
    }

    /**
     * SQL-paged table versions for [tableId] overlapping inclusive `[fromSnapshot, toSnapshot]`,
     * ascending by `beginSnapshot`; admits legacy 1.0/0.4 and opt-in final-1.1 formats.
     * Final-1.1 requires `toSnapshot <= head` of the owned `readSession` (expired gaps allowed).
     */
    fun listTableVersionsPage(
        tableId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        afterBeginSnapshot: Long?,
        limit: Int,
    ): List<DucklakeTable> {
        JdbcDucklakeVersionHistoryQueries.requireRangeAndLimit(tableId, fromSnapshot, toSnapshot, limit)
        JdbcDucklakeVersionHistoryQueries.requireBeginCursor(afterBeginSnapshot)
        val ctx = requireVersionHistoryPage(toSnapshot)
        return JdbcDucklakeVersionHistoryQueries(ctx)
            .tableVersionsPage(tableId, fromSnapshot, toSnapshot, afterBeginSnapshot, limit)
    }

    /**
     * SQL-paged schema versions for the logical schema identified by any version [schemaId]
     * (resolved via its stable `schemaUuid`, returning each version's stored `schemaId`)
     * overlapping inclusive `[fromSnapshot, toSnapshot]`, ascending by `beginSnapshot`; admits
     * legacy 1.0/0.4 and opt-in final-1.1 formats.
     * Final-1.1 requires `toSnapshot <= head` of the owned `readSession` (expired gaps allowed).
     */
    fun listSchemaVersionsPage(
        schemaId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        afterBeginSnapshot: Long?,
        limit: Int,
    ): List<DucklakeSchema> {
        JdbcDucklakeVersionHistoryQueries.requireRangeAndLimit(schemaId, fromSnapshot, toSnapshot, limit)
        JdbcDucklakeVersionHistoryQueries.requireBeginCursor(afterBeginSnapshot)
        val ctx = requireVersionHistoryPage(toSnapshot)
        return JdbcDucklakeVersionHistoryQueries(ctx)
            .schemaVersionsPage(schemaId, fromSnapshot, toSnapshot, afterBeginSnapshot, limit)
    }

    /**
     * SQL-paged column versions for [tableId] (including nested child rows) overlapping inclusive
     * `[fromSnapshot, toSnapshot]`, ascending by `(beginSnapshot, columnId)`; admits legacy
     * 1.0/0.4 and opt-in final-1.1 formats.
     * Final-1.1 requires `toSnapshot <= head` of the owned `readSession` (expired gaps allowed).
     */
    fun listColumnVersionsPage(
        tableId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        after: DucklakeColumnVersionCursor?,
        limit: Int,
    ): List<DucklakeColumn> {
        JdbcDucklakeVersionHistoryQueries.requireRangeAndLimit(tableId, fromSnapshot, toSnapshot, limit)
        JdbcDucklakeVersionHistoryQueries.requireColumnCursor(after)
        val ctx = requireVersionHistoryPage(toSnapshot)
        return JdbcDucklakeVersionHistoryQueries(ctx)
            .columnVersionsPage(tableId, fromSnapshot, toSnapshot, after, limit, reads.columnDefaultLayout(ctx))
    }

    private fun requireVersionHistoryPage(toSnapshot: Long): DSLContext {
        readSessionControl.get()?.checkActive()
        val head = currentSnapshotId // Admission, initialization and session head in the executing read view.
        val ctx = dsl
        if (reads.readsSpec11Catalog(ctx)) {
            reads.requirePlanningLayout(ctx)
            if (head < 0) throw DucklakeCatalogCorruptionException("Negative snapshot head identity")
            if (toSnapshot > head) {
                invalidRichMetadata("Version-history upper bound exceeds the owned session head snapshot")
            }
        }
        return ctx
    }

    private fun requireHistoryDescriptor(values: List<Any?>) {
        if (values.any { it == null } || values.filterIsInstance<Long>().any { it < 0 }) {
            throw DucklakeCatalogCorruptionException("Missing/negative required snapshot-history metadata")
        }
    }

    private fun richMetadata(): Spec11ReadMetadataQueries {
        if (!reads.strictReads) invalidRichMetadata("Rich metadata requires enableFinal11Reads")
        val ctx = reads.session ?: invalidRichMetadata("Rich metadata requires readSession")
        if (reads.globalMetadataValue("version", ctx) != "1.1") {
            invalidRichMetadata("Rich metadata is available only for final 1.1 catalogs")
        }
        // Leaves the legacy hierarchy check unmarked: raw parent IDs do not make the flat APIs safe.
        return Spec11ReadMetadataQueries(ctx, requireNotNull(reads.spec11ReadRoute))
    }

    /** Read-only rich metadata companion; each operation requires this catalog's owned readSession. */
    fun readMetadata(): DucklakeReadMetadata = Spec11ReadMetadataReader(::richMetadata)

    /** Observed, nullable backend provenance; not DuckDB-specific capability or historical-writer attestation. */
    fun readBackendProfile(): DucklakeReadBackendProfile {
        if (!reads.strictReads) invalidRichMetadata("Backend profile requires enableFinal11Reads")
        val ctx = reads.session ?: invalidRichMetadata("Backend profile requires readSession")
        if (reads.globalMetadataValue("version", ctx) != "1.1") {
            invalidRichMetadata("Backend profile requires final 1.1")
        }
        return Spec11BackendProfileQueries(ctx, requireNotNull(reads.spec11ReadRoute)).profile()
    }

    /** Parent-aware names and storage references; legacy flat APIs keep their hierarchy rejection. */
    fun readHierarchy(): DucklakeHierarchyReader = Spec11HierarchyReader { richMetadata().hierarchy() }

    /** Root-schema planning pages; validates the current owned view on every call, never caches a pooled context. */
    fun readPlanningMetadata(): DucklakePlanningMetadata = Spec11PlanningMetadata(
        {
            readSessionControl.get()?.checkActive()
            val ctx = dsl
            if (!reads.readsSpec11Catalog(ctx)) {
                invalidRichMetadata("Planning metadata pages require an owned opt-in final-1.1 session")
            }
            reads.requirePlanningLayout(ctx)
            ctx
        },
        metadata,
        { reads.dynamicTableExists(dsl, "ducklake_inlined_data_tables") },
        ::hasInlinedRows,
        { ctx ->
            Spec11ReadMetadataQueries.requireInlineRegistryLayout(ctx, requireNotNull(reads.spec11ReadRoute))
        },
    )

    override fun listSchemas(snapshotId: Long): List<DucklakeSchema> {
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        return dsl.selectFrom(sch)
            .where(activeAt(sch, snapshotId))
            .fetch { toDucklakeSchema(it) }
    }

    override fun getSchema(schemaName: String, snapshotId: Long): DucklakeSchema? {
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val ctx = dsl
        val match = CatalogIdentifiers.matches(ctx, sch.SCHEMA_NAME, schemaName)
        return boundedOwner(ctx, sch, match.and(activeAt(sch, snapshotId)))?.let(::toDucklakeSchema)
    }

    /** Orphan scans use these single-owner lookups to choose a filesystem root. Never return a clipped path. */
    private fun <R : org.jooq.Record> boundedOwner(ctx: DSLContext, owner: Table<R>, condition: Condition): R? {
        val max = DucklakeCleanupLimits.MAX_PATH_LENGTH
        val row = ctx.select(ReadPageText.boundedRecordFields(owner, "owner", max)).from(owner)
            .where(condition).limit(2).fetchOne() ?: return null
        ReadPageText.requirePageText(row, max)
        return ReadPageText.recordSlice(ctx, owner, row, 0)
    }

    override fun listTables(schemaId: Long, snapshotId: Long): List<DucklakeTable> {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        return dsl.selectFrom(tab)
            .where(tab.SCHEMA_ID.eq(schemaId))
            .and(activeAt(tab, snapshotId))
            .fetch { toDucklakeTable(it) }
    }

    override fun getTable(schemaName: String, tableName: String, snapshotId: Long): DucklakeTable? {
        val schema = getSchema(schemaName, snapshotId) ?: return null

        val tab = DUCKLAKE_TABLE.`as`("tab")
        val ctx = dsl
        val match = tab.SCHEMA_ID.eq(schema.schemaId)
            .and(CatalogIdentifiers.matches(ctx, tab.TABLE_NAME, tableName))
        return boundedOwner(ctx, tab, match.and(activeAt(tab, snapshotId)))?.let(::toDucklakeTable)
    }

    override fun getTableById(tableId: Long, snapshotId: Long): DucklakeTable? {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        return boundedOwner(dsl, tab, tab.TABLE_ID.eq(tableId).and(activeAt(tab, snapshotId)))?.let(::toDucklakeTable)
    }

    override fun getTableColumns(tableId: Long, snapshotId: Long): List<DucklakeColumn> {
        readSessionControl.get()?.checkActive()
        return columnReads.tableColumns(tableId, snapshotId)
    }

    override fun getAllColumnsWithParentage(tableId: Long, snapshotId: Long): List<DucklakeColumn> {
        readSessionControl.get()?.checkActive()
        return columnReads.columnsWithParentage(tableId, snapshotId)
    }

    override fun resolveSchemaVersionSnapshot(tableId: Long, schemaVersion: Long, snapshotId: Long): Long? {
        return getSnapshotIdForSchemaVersion(tableId, schemaVersion, snapshotId)
    }

    /**
     * Decoded initial default for a field genuinely absent from a physical file, addressed by its
     * stable ID in the target snapshot. Never replaces a present field's stored NULL. This is
     * literal metadata, not executable SQL or proof that a field is physically absent. Supported only
     * in an owned opt-in final-1.1 session on DuckDB/Quack/PostgreSQL; MySQL catalogs and non-NULL
     * whole-container defaults are rejected. SQL NULL returns null, literal NULL VARCHAR remains
     * "NULL", and BLOB returns bytes. No caller-supplied defaults/types are trusted.
     */
    fun getMissingFileColumnDefaultDecoded(tableId: Long, columnId: Long, snapshotId: Long): Any? {
        val ctx = dsl
        if (!reads.readsSpec11Catalog(ctx)) {
            invalidRichMetadata("File initial defaults require enableFinal11Reads and final 1.1")
        }
        if (reads.spec11ReadRoute == Spec11ReadRoute.MYSQL) {
            invalidRichMetadata("File initial defaults are not supported on MySQL catalogs")
        }
        reads.requirePlanningLayout(ctx)
        if (getSnapshot(snapshotId) == null || getTableById(tableId, snapshotId) == null) {
            invalidRichMetadata("File initial-default target table/snapshot is not visible in this read session")
        }
        val target = Spec11InlineSchema(columnReads.columnsWithParentage(tableId, snapshotId))
        val field = target.byId[columnId]
            ?: invalidRichMetadata("Unknown file initial-default field $columnId at target snapshot")
        return Spec11PostgresEvolution(ctx, Spec11InlineSchema(emptyList())).plan(null, field).apply(null)
    }

    override fun getDataFiles(tableId: Long, snapshotId: Long): List<DucklakeDataFile> =
        dataFiles.getDataFiles(tableId, snapshotId)

    /**
     * SQL-limited active associations for legacy and opt-in 1.1 catalogs. Drain in one
     * [readSession] using the last returned cursor and a fixed visible snapshot. A page
     * contains at most [limit] entries (1..1024). An empty page means the end, not a
     * file lease. Consumers must bound the combined plan and retain physical files.
     */
    fun getDataFilesPage(
        tableId: Long,
        snapshotId: Long,
        after: DucklakeDataFileCursor?,
        limit: Int,
    ): List<DucklakeDataFilePageEntry> = dataFiles.getDataFilesPage(tableId, snapshotId, after, limit)

    /** SQL-limited CDC insertion candidates; embedded DATA tags still require row filtering. */
    fun getDataFilesAddedBetweenPage(
        tableId: Long, startSnapshot: Long, endSnapshot: Long, after: DucklakeAddedFileCursor?, limit: Int,
    ): List<DucklakeAddedFilePageEntry> =
        dataFiles.getDataFilesAddedBetweenPage(tableId, startSnapshot, endSnapshot, after, limit)

    override fun getDataFilesAddedBetween(
        tableId: Long,
        startSnapshot: Long,
        endSnapshot: Long,
    ): List<DucklakeDataFile> = dataFiles.getDataFilesAddedBetween(tableId, startSnapshot, endSnapshot)

    override fun getDeletionsBetween(
        tableId: Long,
        startSnapshot: Long,
        endSnapshot: Long,
    ): List<DucklakeChangeFeedDeletion> = deletions.getDeletionsBetween(tableId, startSnapshot, endSnapshot)

    /** SQL-bounded deletion candidates; drain both cursor phases in one owned view before declaring completeness. */
    fun getDeletionsBetweenPage(
        tableId: Long, startSnapshot: Long, endSnapshot: Long, after: DucklakeDeletionCursor?, limit: Int,
    ): List<DucklakeDeletionPageEntry> =
        deletions.getDeletionsBetweenPage(tableId, startSnapshot, endSnapshot, after, limit)

    override fun hasPartialDeleteFilesRequiringSnapshotFilter(tableId: Long, snapshotId: Long): Boolean {
        val delf = DUCKLAKE_DELETE_FILE.`as`("delf")
        return dsl.selectOne().from(delf)
            .where(delf.TABLE_ID.eq(tableId))
            .and(activeAt(delf, snapshotId))
            // Not filtered on partial_max: upstream writes multi-snapshot delete files with
            // partial_max NULL (flush_inlined_data), so a NULL/low partial_max does not mean
            // "no deletions newer than S". PARQUET files are snapshot-filtered on read via
            // _ducklake_internal_snapshot_id; PUFFIN deletion vectors carry no per-position
            // snapshot, but Puffin containers can hold snapshot-tagged cumulative blobs; readers
            // must select by the blob's ducklake-snapshot-id. Recognizing a format does not certify
            // a connector decoder. Engines already reject any other format; this repeats that check.
            .and(delf.FORMAT.isNotNull)
            .and(DSL.lower(delf.FORMAT).ne("parquet"))
            .and(DSL.lower(delf.FORMAT).ne("puffin"))
            .limit(1)
            .fetch().isNotEmpty
    }

    @Deprecated(
        "Mixed path namespaces; unsafe for orphan detection. " +
            "Use bounded retained-reference pages and scheduled cleanup batches for maintenance",
    )
    override fun listReferencedFilePaths(tableId: Long): List<DucklakeFilePathRef> =
        JdbcDucklakeCleanupQueries(dsl, metadata).listReferencedFilePaths(tableId)

    override fun listAllReferencedFiles(): DucklakeReferencedFiles =
        JdbcDucklakeCleanupQueries(dsl, metadata).listAllReferencedFiles()

    override fun listExpirableSnapshots(olderThan: Instant?, versions: Set<Long>?): List<Long> {
        require(olderThan == null || versions == null) { "olderThan and versions are mutually exclusive" }
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        val ctx = dsl
        val maxId: Long = ctx.select(DSL.max(snap.SNAPSHOT_ID)).from(snap)
            .fetchOne(0, Long::class.javaObjectType) ?: return emptyList()
        if (versions != null) {
            val candidates = versions.asSequence().filter { it >= 0 && it < maxId }.sorted().toList()
            if (candidates.isEmpty()) return emptyList()
            return candidates.chunked(SNAPSHOT_ID_CHUNK_SIZE).flatMap { chunk ->
                ctx.select(snap.SNAPSHOT_ID).from(snap)
                    .where(snap.SNAPSHOT_ID.lt(maxId))
                    .and(snap.SNAPSHOT_ID.`in`(chunk))
                    .orderBy(snap.SNAPSHOT_ID.asc())
                    .fetch(snap.SNAPSHOT_ID)
            }
        }
        var cond: Condition = snap.SNAPSHOT_ID.ne(maxId) // the latest is never expirable
        if (olderThan != null) {
            cond = cond.and(snap.SNAPSHOT_TIME.lt(snapshotTimestampParameter(olderThan)))
        }
        return ctx.select(snap.SNAPSHOT_ID).from(snap).where(cond)
            .orderBy(snap.SNAPSHOT_ID.asc())
            .fetch(snap.SNAPSHOT_ID)
    }

    override fun expireSnapshots(snapshotIds: Set<Long>): ExpireSnapshotsResult =
        expireSnapshots(snapshotIds, Int.MAX_VALUE)

    override fun expireSnapshots(snapshotIds: Set<Long>, maxCleanupFiles: Int): ExpireSnapshotsResult {
        require(maxCleanupFiles >= 0) { "maxCleanupFiles must be >= 0" }
        requireNotInReadSession("expire snapshots")
        require(snapshotIds.all { it >= 0 }) { "snapshotIds must be non-negative" }
        if (snapshotIds.isEmpty()) {
            return ExpireSnapshotsResult(0, 0)
        }
        // Phase 1: one short catalog transaction removes the snapshots (no new snapshot is minted).
        val expiredCount = inMaintenanceTransaction("expire snapshots") { ctx ->
            val maxId = readLatestSnapshotId(ctx)
            require(maxId !in snapshotIds) { "cannot expire the latest snapshot ($maxId)" }
            if (snapshotIds.none { it < maxId }) {
                return@inMaintenanceTransaction 0
            }
            JdbcDucklakeSchemaVersionQueries(ctx, metadata).preserveInlineBoundaries(maxId) { tableId, version ->
                val inlined = reads.inlinedDataTable(ctx, tableId, version)
                reads.dynamicTableExists(ctx, inlined.name) &&
                    metadata.fetchOne(ctx, ctx.selectOne().from(inlined.table).limit(1)) != null
            }
            // Conflict history outlives snapshot/time-travel retention. A native open writer
            // or our retry loop may still be based on an older snapshot and needs every
            // intervening change, even one whose snapshot was expired. Without a shared
            // active-writer watermark it is unsafe to prune ducklake_snapshot_changes here
            // (upstream duckdb/ducklake#1472).
            deleteSnapshotRows(ctx, metadata, snapshotIds, maxId)
        }
        // Phase 2: bounded, resumable cleanup of everything that no longer has a surviving snapshot.
        val gc = expiredObjectCollector(maxCleanupFiles, null)
        val complete = try {
            gc.runCatalogWide()
        } catch (e: Exception) {
            throw DucklakeExpiryCleanupIncompleteException(expiredCount, gc.scheduled, e)
        }
        return ExpireSnapshotsResult(expiredCount, gc.scheduled, complete)
    }

    override fun cleanUpExpiredObjects(maxFiles: Int): ExpireSnapshotsResult {
        require(maxFiles >= 0) { "maxFiles must be >= 0" }
        requireNotInReadSession("clean up expired objects")
        val gc = expiredObjectCollector(maxFiles, null)
        val complete = gc.runCatalogWide()
        return ExpireSnapshotsResult(0, gc.scheduled, complete)
    }

    override fun cleanUpExpiredObjects(tableId: Long, maxFiles: Int): ExpireSnapshotsResult {
        require(maxFiles >= 0) { "maxFiles must be >= 0" }
        requireNotInReadSession("clean up expired table objects")
        // Only this table's files and, if the table itself is fully expired, its metadata rows.
        // Catalog-wide view/macro/schema cleanup is left to the unscoped cleanup.
        val gc = expiredObjectCollector(maxFiles, tableId)
        val complete = gc.deadTables() && gc.deadDataFiles() && gc.deadDeleteFiles()
        return ExpireSnapshotsResult(0, gc.scheduled, complete)
    }

    override fun listTablesWithExpiredFiles(afterTableId: Long?, limit: Int): List<Long> {
        require(limit in 1..MAX_EXPIRED_TABLE_PAGE) { "limit must be in 1..$MAX_EXPIRED_TABLE_PAGE" }
        return JdbcDucklakeExpiredObjects(dsl, metadata).tablesWithExpiredFiles(afterTableId ?: -1L, limit)
    }

    /** One catalog maintenance transaction: no snapshot is minted; failures roll back this page only. */
    private fun <T> inMaintenanceTransaction(operation: String, action: (DSLContext) -> T): T =
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            val ctx = forConnection(conn)
            metadata.begin(ctx)
            try {
                requireCatalogWritesSupported(ctx)
                action(ctx).also { commitMetadata(ctx, conn, operation) }
            }
            catch (e: Exception) {
                rollbackQuietly(ctx, conn, e)
                throw e
            }
        }

    private val maintenance = object : MaintenanceTransactions {
        override fun <T> inTransaction(operation: String, action: (DSLContext) -> T): T =
            inMaintenanceTransaction(operation, action)

        override fun autocommit(action: (DSLContext) -> Unit) {
            dataSource.connection.use { conn ->
                conn.autoCommit = true
                action(forConnection(conn))
            }
        }
    }

    private fun expiredObjectCollector(maxFiles: Int, onlyTable: Long?) =
        ExpiredObjectCollector(maxFiles, onlyTable, maintenance, metadata)

    override fun ensureRecommendedIndexes(): DucklakeRecommendedIndexesResult {
        requireNotInReadSession("ensure recommended indexes")
        if (!DucklakeRecommendedIndexes.supports(dialect)) {
            return DucklakeRecommendedIndexesResult(
                created = emptyList(),
                existing = emptyList(),
                skippedReason = "recommended indexes are not applied on the $dialect backend",
            )
        }
        val ifNotExists = DucklakeRecommendedIndexes.supportsIfNotExists(dialect)
        val created = ArrayList<String>()
        val existing = ArrayList<String>()
        dataSource.connection.use { conn ->
            // DDL only: one autocommit statement per index, never inside a snapshot transaction.
            conn.autoCommit = true
            guardInitialized { readLatestSnapshotId(forConnection(conn)) }
            for (index in DucklakeRecommendedIndexes.ALL) {
                if (indexExists(conn, index)) {
                    existing.add(index.name)
                    continue
                }
                try {
                    conn.createStatement().use { it.execute(index.createStatement(ifNotExists)) }
                    created.add(index.name)
                }
                catch (e: SQLException) {
                    // Lost a race with another caller: PostgreSQL's IF NOT EXISTS absorbs it, MySQL
                    // reports ER_DUP_KEYNAME.
                    val lostRace = e.errorCode == MYSQL_ER_DUP_KEYNAME || indexExists(conn, index)
                    if (lostRace) existing.add(index.name) else throw e
                }
            }
        }
        return DucklakeRecommendedIndexesResult(created, existing)
    }

    private fun indexExists(conn: Connection, index: DucklakeRecommendedIndexes.RecommendedIndex): Boolean {
        // DatabaseMetaData is the portable lookup across PostgreSQL and MySQL. The catalog argument
        // scopes MySQL to the connection's database (null would mean every database there); the
        // schema argument scopes PostgreSQL to the connection's current schema (MySQL reports none).
        conn.metaData.getIndexInfo(conn.catalog, conn.schema, index.table, false, true).use { rs ->
            while (rs.next()) {
                if (index.name.equals(rs.getString("INDEX_NAME"), ignoreCase = true)) return true
            }
        }
        return false
    }

    private fun cleanupQueries(): JdbcDucklakeCleanupQueries {
        val ctx = dsl
        val sessionRunner: ((Any, () -> Unit) -> Unit)? =
            if (reads.session != null) reads::runOncePerReadSession else null
        return JdbcDucklakeCleanupQueries(ctx, metadata, sessionRunner)
    }

    private fun <T> withPinnedCleanupQueries(action: (JdbcDucklakeCleanupQueries) -> T): T {
        if (reads.session != null) {
            return action(cleanupQueries())
        }
        if (reads.strictReads) {
            // Preserve the opt-in final-1.1 guard: callers must explicitly open a readSession.
            throw DucklakeInvalidOperationException(
                "enableFinal11Reads requires readSession for validation and reads on one snapshot",
            )
        }
        return readSession(java.util.function.Supplier { action(cleanupQueries()) })
    }

    override fun listScheduledFileBatch(olderThan: Instant, limit: Int): List<DucklakeScheduledFileEntry> =
        cleanupQueries().listScheduledFileBatch(olderThan, limit)

    override fun listScheduledFilePage(
        olderThan: Instant,
        after: DucklakeScheduledFileEntry?,
        limit: Int,
    ): List<DucklakeScheduledFileEntry> =
        withPinnedCleanupQueries { it.listScheduledFilePage(olderThan, after, limit) }

    override fun listProtectedScheduledFileReferencePage(
        olderThan: Instant,
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> =
        withPinnedCleanupQueries { it.listProtectedScheduledFileReferencePage(olderThan, after, limit) }

    override fun listScheduledFileReferencePage(
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> =
        withPinnedCleanupQueries { it.listScheduledFileReferencePage(after, limit) }

    override fun getCleanupDataPath(): String? = cleanupQueries().getCleanupDataPath()

    override fun listRetainedFileReferencePage(
        kind: DucklakeFileKind,
        afterFileId: Long?,
        limit: Int,
    ): List<DucklakeRetainedFileReference> =
        withPinnedCleanupQueries { it.listRetainedFileReferencePage(kind, afterFileId, limit) }

    override fun removeSelectedScheduledFiles(entries: Collection<DucklakeScheduledFileEntry>) {
        requireNotInReadSession("remove selected scheduled files")
        withMaintenanceWriteContext { ctx ->
            JdbcDucklakeCleanupQueries(ctx, metadata).removeSelectedScheduledFiles(entries)
        }
    }

    override fun listFilesScheduledForDeletion(olderThan: Instant): List<DucklakeScheduledFile> =
        JdbcDucklakeCleanupQueries(dsl, metadata).listFilesScheduledForDeletion(olderThan)

    override fun removeScheduledFileRows(dataFileIds: Collection<Long>) {
        requireNotInReadSession("remove scheduled file rows")
        if (dataFileIds.isEmpty()) {
            return
        }
        withMaintenanceWriteContext { ctx ->
            JdbcDucklakeCleanupQueries(ctx, metadata).removeScheduledFileRows(dataFileIds)
        }
    }

    override fun getLatestDataFileFormat(tableId: Long, snapshotId: Long): String? {
        // "Latest" = highest data_file_id among rows still active at the requested snapshot.
        // data_file_id is allocated from a monotonic catalog sequence at insert time, so DESC
        // order on it picks the most recently committed file (cross-snapshot, cross-partition).
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        return CatalogFileFormat.fromStored(
            dsl.select(file.FILE_FORMAT)
                .from(file)
                .where(file.TABLE_ID.eq(tableId))
                .and(activeAt(file, snapshotId))
                .orderBy(file.DATA_FILE_ID.desc())
                .limit(1)
                .fetchOne(file.FILE_FORMAT))
    }

    override fun findDataFileIdsInRange(
        tableId: Long,
        snapshotId: Long,
        predicate: ColumnRangePredicate,
    ): List<Long> = rangePruning.findDataFileIdsInRange(tableId, snapshotId, predicate)

    internal fun findDataFileIdsInRange(
        tableId: Long,
        snapshotId: Long,
        predicate: ColumnRangePredicate,
        pageSize: Int,
    ): List<Long> = rangePruning.findDataFileIdsInRange(tableId, snapshotId, predicate, pageSize)

    override fun getTableStats(tableId: Long): DucklakeTableStats? = statistics.getTableStats(tableId)

    override fun getColumnStats(tableId: Long, snapshotId: Long): List<DucklakeColumnStats> =
        statistics.getColumnStats(tableId, snapshotId)

    override fun getCurrentColumnBounds(tableId: Long): List<DucklakeColumnBounds> =
        statistics.getCurrentColumnBounds(tableId)

    @Deprecated("record_count is the gross row count and is recomputed from the catalog; use analyzeTable(tableId)")
    override fun analyzeTable(tableId: Long, rowCount: Long) {
        analyzeTable(tableId)
    }

    override fun analyzeTable(tableId: Long) {
        // Mutable statistics must join the SAME publication protocol as external/native writers.
        // A metadata-only snapshot fences writers that prepared their absolute stats before us;
        // row locks or a repeatable-read snapshot alone cannot invalidate those cached writes.
        executeWriteTransaction("analyze table $tableId", recordEmptyChange = true) { tx ->
            val ctx = tx.dsl()
            val table = DUCKLAKE_TABLE
            if (!ctx.fetchExists(ctx.selectOne().from(table).where(table.TABLE_ID.eq(tableId))
                    .and(activeAt(table, tx.getCurrentSnapshotId())))) {
                throw DucklakeEntityNotFoundException("table", tableId.toString())
            }
            statistics.recomputeTableStats(ctx, tableId, tx.getCurrentSnapshotId(), tx.getSchemaVersion())
            statistics.recomputeTableColumnStats(ctx, tableId, tx.getCurrentSnapshotId(), tx.getSchemaVersion())
        }
    }

    override fun getLiveRowCount(tableId: Long, snapshotId: Long): Long {
        readSessionControl.get()?.checkActive()
        // Validate admission before consulting the session-local cache, including after native migration.
        val ctx = dsl
        return reads.liveRowCount(tableId, snapshotId) { computeLiveRowCount(ctx, tableId, snapshotId) }
    }

    private fun computeLiveRowCount(ctx: DSLContext, tableId: Long, snapshotId: Long): Long {
        val strict = reads.readsSpec11Catalog(ctx)
        if (strict) requireSpec11CountMetadata(tableId, snapshotId)
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        // Upstream GetNetDataFileRowCountSql: sum(record_count) of active data files, minus
        // sum(delete_count) of active delete files whose data file is itself active (a TRUNCATE /
        // DROP end-snapshots the data file and its deletes must then not double-subtract), minus
        // inlined file deletions on active data files; plus the live rows of the inlined tables.
        val grossParquet: Long = ctx.select(DSL.coalesce(DSL.sum(file.RECORD_COUNT), DSL.inline(0)))
            .from(file)
            .where(file.TABLE_ID.eq(tableId))
            .and(activeAt(file, snapshotId))
            .fetchOne(0, Long::class.java) ?: 0L
        val deletedByFiles: Long = metadata.fetchOne(
            ctx,
            ctx.select(DSL.coalesce(DSL.sum(delfile.DELETE_COUNT), DSL.inline(0)))
                .from(delfile)
                .innerJoin(file).on(delfile.DATA_FILE_ID.eq(file.DATA_FILE_ID))
                .where(delfile.TABLE_ID.eq(tableId))
                .and(activeAt(delfile, snapshotId))
                .and(activeAt(file, snapshotId)),
        )?.get(0, Long::class.java) ?: 0L
        val inlinedFileDeletes = inlinedDeletes.countActiveFileDeletes(tableId, snapshotId)
        val liveInlined = inlinedRows.countLiveRows(tableId, snapshotId)
        val count = grossParquet - deletedByFiles - inlinedFileDeletes + liveInlined
        if (strict && count < 0) {
            throw DucklakeCatalogCorruptionException("Negative final-1.1 net row count; cannot fabricate zero")
        }
        return count.coerceAtLeast(0L)
    }

    private fun requireSpec11CountMetadata(tableId: Long, snapshot: Long) {
        val ctx = dsl
        val head = currentSnapshotId
        if (snapshot < 0 || snapshot > head) {
            unsupportedSpec11RowCount("Row-count snapshot is outside this owned read view")
        }
        val file = DUCKLAKE_DATA_FILE.`as`("count_file")
        val active = file.TABLE_ID.eq(tableId).and(activeAt(file, snapshot))
        if (snapshot != head && ctx.fetchExists(ctx.selectOne().from(file).where(active).limit(1))) {
            unsupportedSpec11RowCount(
                "Final-1.1 historical file row counts require a scan of snapshot-tagged rows/deletes",
            )
        }
        if (ctx.fetchExists(ctx.selectOne().from(file).where(active)
                .and(file.RECORD_COUNT.isNull.or(file.RECORD_COUNT.lt(0L))).limit(1))) {
            throw DucklakeCatalogCorruptionException("Missing/negative required final-1.1 data-file record count")
        }
        val delete = DUCKLAKE_DELETE_FILE.`as`("count_delete")
        val activeDeletes = active.and(delete.TABLE_ID.eq(tableId)).and(activeAt(delete, snapshot))
        val unknown = ctx.selectOne().from(delete).join(file).on(delete.DATA_FILE_ID.eq(file.DATA_FILE_ID))
            .where(activeDeletes).and(delete.DELETE_COUNT.isNull).limit(1)
        if (ctx.fetchExists(unknown)) {
            unsupportedSpec11RowCount("Unknown final-1.1 delete count requires a scan; cannot assume zero")
        }
        val negative = ctx.selectOne().from(delete).join(file).on(delete.DATA_FILE_ID.eq(file.DATA_FILE_ID))
            .where(activeDeletes).and(delete.DELETE_COUNT.lt(0L)).limit(1)
        if (ctx.fetchExists(negative)) {
            throw DucklakeCatalogCorruptionException("Negative final-1.1 delete count")
        }
    }

    private fun unsupportedSpec11RowCount(message: String): Nothing = throw DucklakeInvalidOperationException(message)

    internal fun fileColumnStatisticsQuery(
        ctx: DSLContext, tableId: Long, snapshotId: Long, after: Pair<Long, Long>? = null,
    ): org.jooq.ResultQuery<*> = statistics.fileColumnStatisticsQuery(ctx, tableId, snapshotId, after)

    override fun getPartitionSpecs(tableId: Long, snapshotId: Long): List<DucklakePartitionSpec> =
        layout.getPartitionSpecs(tableId, snapshotId)

    override fun getPartitionSpecsByIds(tableId: Long, partitionIds: Collection<Long>): List<DucklakePartitionSpec> {
        require(tableId >= 0 && partitionIds.all { it >= 0 }) {
            "Partition-spec lookup requires nonnegative table and partition IDs"
        }
        readSessionControl.get()?.checkActive()
        val ctx = guardInitialized { dsl }
        if (reads.readsSpec11Catalog(ctx)) reads.requirePlanningLayout(ctx)
        return JdbcDucklakePartitionByIdQueries(ctx, metadata).partitionSpecsByIds(tableId, partitionIds)
    }

    /**
     * SQL-bounded keyset page of partition fields for [tableId] matching [partitionIds], regardless
     * of snapshot liveness (active and retired specs are both returned; no active-at snapshot
     * filter). Admits maintained legacy (0.4/1.0) catalogs and opt-in final-1.1 catalogs (which
     * require an owned [readSession]).
     */
    fun getPartitionFieldsByIdsPage(
        tableId: Long,
        partitionIds: Collection<Long>,
        after: DucklakePartitionFieldCursor?,
        limit: Int,
    ): List<DucklakePartitionFieldPageEntry> {
        JdbcDucklakePartitionByIdQueries.requirePartitionFieldPageArgs(tableId, partitionIds, after, limit)
        readSessionControl.get()?.checkActive()
        val ctx = guardInitialized { dsl }
        if (reads.readsSpec11Catalog(ctx)) {
            return readPlanningMetadata().getPartitionFieldsByIdsPage(tableId, partitionIds, after, limit)
        }
        return JdbcDucklakePartitionByIdQueries(ctx, metadata)
            .partitionFieldsByIdsPage(tableId, partitionIds, after, limit)
    }

    override fun getSortKeys(tableId: Long, snapshotId: Long): List<DucklakeSortKey> =
        layout.getSortKeys(tableId, snapshotId)

    override fun getFilePartitionValues(tableId: Long, snapshotId: Long): Map<Long, List<DucklakeFilePartitionValue>> =
        layout.getFilePartitionValues(tableId, snapshotId)

    override fun getFilePartitionValuesByFileIds(
        tableId: Long,
        dataFileIds: Collection<Long>,
    ): Map<Long, List<DucklakeFilePartitionValue>> {
        require(tableId >= 0 && dataFileIds.all { it >= 0 }) {
            "File-partition-value lookup requires nonnegative table and data file IDs"
        }
        readSessionControl.get()?.checkActive()
        val ctx = guardInitialized { dsl }
        if (reads.readsSpec11Catalog(ctx)) reads.requirePlanningLayout(ctx)
        return JdbcDucklakePartitionByIdQueries(ctx, metadata).filePartitionValuesByFileIds(tableId, dataFileIds)
    }

    /**
     * SQL-bounded keyset page of file partition values for [tableId] matching [dataFileIds],
     * regardless of snapshot liveness (active and retired data files are both returned; no
     * active-at snapshot filter). Each returned [DucklakeFilePartitionValue] carries its backing
     * file's [DucklakeFilePartitionValue.partitionId] (spec identity). Admits maintained legacy
     * (0.4/1.0) catalogs and opt-in final-1.1 catalogs (which require an owned [readSession]).
     */
    fun getFilePartitionValuesByFileIdsPage(
        tableId: Long,
        dataFileIds: Collection<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue> {
        JdbcDucklakePartitionByIdQueries.requireFilePartitionValuePageArgs(tableId, dataFileIds, after, limit)
        readSessionControl.get()?.checkActive()
        val ctx = guardInitialized { dsl }
        if (reads.readsSpec11Catalog(ctx)) {
            return readPlanningMetadata().getFilePartitionValuesByFileIdsPage(tableId, dataFileIds, after, limit)
        }
        return JdbcDucklakePartitionByIdQueries(ctx, metadata)
            .filePartitionValuesByFileIdsPage(tableId, dataFileIds, after, limit)
    }

    /**
     * Snapshot-scoped counterpart to [getFilePartitionValuesByFileIdsPage]. For legacy scans
     * preserve absent partition IDs exactly as [getFilePartitionValues] does; never infer a
     * spec from a different snapshot. Strict readers still require the recorded partition ID.
     * Use a fixed set of at most 1,024 IDs and drain pages (1..1,024) in one [readSession].
     */
    fun getActiveFilePartitionValuesPage(
        tableId: Long,
        snapshotId: Long,
        dataFileIds: Collection<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue> {
        JdbcDucklakePartitionByIdQueries.requireFilePartitionValuePageArgs(tableId, dataFileIds, after, limit)
        readSessionControl.get()?.checkActive()
        reads.requireReadPage(tableId, snapshotId, limit, allowLegacy = true)
        return JdbcDucklakePartitionByIdQueries(dsl, metadata).filePartitionValuesByFileIdsPage(
            tableId, dataFileIds, after, limit, snapshotId, preserveMissingPartitionId = !reads.strictReads,
        )
    }

    override fun getNameMaps(mappingIds: Set<Long>): Map<Long, Map<Long, String>> {
        require(mappingIds.all { it >= 0 }) { "Name-map lookup requires nonnegative mapping IDs" }
        return inNonPagedReadView { ctx -> JdbcDucklakeNameMapByIdQueries(ctx).nameMaps(mappingIds) }
    }

    override fun getPartitionNameMaps(mappingIds: Set<Long>): Map<Long, Map<Long, String>> {
        require(mappingIds.all { it >= 0 }) { "Partition name-map lookup requires nonnegative mapping IDs" }
        return inNonPagedReadView { ctx -> JdbcDucklakeNameMapByIdQueries(ctx).partitionNameMaps(mappingIds) }
    }

    override fun getNameMapsByIds(mappingIds: Collection<Long>): Map<Long, DucklakeResolvedNameMap> {
        require(mappingIds.all { it >= 0 }) { "Name-map lookup requires nonnegative mapping IDs" }
        return inNonPagedReadView { ctx -> JdbcDucklakeNameMapByIdQueries(ctx).nameMapsByIds(mappingIds) }
    }

    /**
     * Runs a multi-statement non-paged lookup inside one snapshot-isolated read view.
     * - Opt-in final-1.1 (`strictReads`) is unchanged and still requires the caller's own [readSession].
     * - Legacy callers already inside [readSession] reuse that session without opening a second connection.
     * - Legacy callers outside [readSession] run all slices/phases in a single [readSession] so concurrent
     *   expiry cannot split headers from entries or return partial flattened maps.
     */
    private fun <T> inNonPagedReadView(action: (DSLContext) -> T): T {
        readSessionControl.get()?.checkActive()
        if (reads.strictReads || reads.session != null) {
            return guardInitialized {
                val ctx = dsl
                if (reads.readsSpec11Catalog(ctx)) reads.requirePlanningLayout(ctx)
                action(ctx)
            }
        }
        return readSession(
            java.util.function.Supplier {
                guardInitialized {
                    action(dsl)
                }
            },
        )
    }

    /**
     * SQL-bounded keyset page of registered column-mapping headers (`ducklake_column_mapping`)
     * matching [mappingIds], regardless of data-file snapshot liveness (mappings referenced by
     * active and retired data files are both returned). Admits maintained legacy (0.4/1.0)
     * catalogs and opt-in final-1.1 catalogs (which require an owned [readSession]).
     */
    fun getColumnMappingsByIdsPage(
        mappingIds: Collection<Long>,
        afterMappingId: Long?,
        limit: Int,
    ): List<DucklakeColumnMapping> {
        JdbcDucklakeNameMapByIdQueries.requireColumnMappingPageArgs(mappingIds, afterMappingId, limit)
        readSessionControl.get()?.checkActive()
        val ctx = guardInitialized { dsl }
        if (reads.readsSpec11Catalog(ctx)) {
            return readPlanningMetadata().getColumnMappingsByIdsPage(mappingIds, afterMappingId, limit)
        }
        return JdbcDucklakeNameMapByIdQueries(ctx).columnMappingsByIdsPage(mappingIds, afterMappingId, limit)
    }

    /**
     * SQL-bounded keyset page of name-mapping rows (`ducklake_name_mapping`) matching
     * [mappingIds], regardless of data-file snapshot liveness (mappings referenced by active and
     * retired data files are both returned). Admits maintained legacy (0.4/1.0) catalogs and
     * opt-in final-1.1 catalogs (which require an owned [readSession]).
     */
    fun getNameMappingsByIdsPage(
        mappingIds: Collection<Long>,
        after: DucklakeNameMappingCursor?,
        limit: Int,
    ): List<DucklakeNameMappingPageEntry> {
        JdbcDucklakeNameMapByIdQueries.requireNameMappingPageArgs(mappingIds, after, limit)
        readSessionControl.get()?.checkActive()
        val ctx = guardInitialized { dsl }
        if (reads.readsSpec11Catalog(ctx)) {
            return readPlanningMetadata().getNameMappingsByIdsPage(mappingIds, after, limit)
        }
        return JdbcDucklakeNameMapByIdQueries(ctx).nameMappingsByIdsPage(mappingIds, after, limit)
    }

    override fun getInlinedDataInfos(tableId: Long, snapshotId: Long): List<DucklakeInlinedDataInfo> =
        inlinedRows.getInlinedDataInfos(tableId, snapshotId)

    /**
     * Metadata-only keyset page of `ducklake_inlined_data_tables` registrations for [tableId] with
     * `schema_version <=` the schema version of [snapshotId], ordered ascending by `schema_version`
     * strictly after [afterSchemaVersion], with [limit] in `1..1024`.
     *
     * Never probes or reads physical inline tables (no `SELECT EXISTS` or payload read). Includes
     * registrations across table renames and expired snapshots; resolve column-tree snapshots
     * separately via [resolveSchemaVersionSnapshot]. Supports maintained legacy (0.4/1.0) catalogs
     * and opt-in final-1.1 catalogs (which require an owned [readSession]).
     */
    fun listInlinedDataTableRegistrationsPage(
        tableId: Long,
        snapshotId: Long,
        afterSchemaVersion: Long?,
        limit: Int,
    ): List<DucklakeInlinedDataTableRegistration> {
        require(
            limit in 1..JdbcDucklakeInlinedRows.MAX_REGISTRATION_PAGE_SIZE &&
                tableId >= 0 &&
                snapshotId >= 0 &&
                (afterSchemaVersion == null || afterSchemaVersion >= 0),
        ) {
            "Invalid inline registration page scope/cursor/limit"
        }
        readSessionControl.get()?.checkActive()
        val ctx = guardInitialized { dsl }
        if (reads.readsSpec11Catalog(ctx)) {
            return readPlanningMetadata()
                .listInlinedDataTableRegistrationsPage(tableId, snapshotId, afterSchemaVersion, limit)
        }
        return inlinedRows.listInlinedDataTableRegistrationsPage(ctx, tableId, snapshotId, afterSchemaVersion, limit)
    }

    override fun hasInlinedRows(tableId: Long, schemaVersion: Long, snapshotId: Long): Boolean =
        inlinedRows.hasInlinedRows(tableId, schemaVersion, snapshotId)

    override fun countInlinedRows(tableId: Long, schemaVersion: Long, snapshotId: Long): Long =
        inlinedRows.countInlinedRows(tableId, schemaVersion, snapshotId)

    override fun hasInlinedDeletes(tableId: Long, snapshotId: Long): Boolean =
        inlinedDeletes.hasInlinedDeletes(tableId, snapshotId)

    override fun getInlinedDeletes(tableId: Long, snapshotId: Long): Map<Long, Set<Long>> =
        inlinedDeletes.getInlinedDeletes(tableId, snapshotId)

    override fun getInlinedChangesBetween(
        tableId: Long,
        schemaVersion: Long,
        startSnapshot: Long,
        endSnapshot: Long,
        columnIds: List<Long>,
    ): List<DucklakeInlinedChangeRow> =
        inlinedRows.changesBetween(tableId, schemaVersion, startSnapshot, endSnapshot, columnIds, decode = false)

    override fun getInlinedChangesBetweenDecoded(
        tableId: Long,
        schemaVersion: Long,
        startSnapshot: Long,
        endSnapshot: Long,
        columnIds: List<Long>,
    ): List<DucklakeInlinedChangeRow> =
        inlinedRows.changesBetween(tableId, schemaVersion, startSnapshot, endSnapshot, columnIds, decode = true)

    /**
     * SQL-paged decoded CDC row versions in an owned [readSession], including rows both inserted and
     * deleted in the inclusive window. Resume strictly after `(rowId, beginSnapshot)`. Format 1.0
     * uses source-era values and NULL-fills missing columns as in [getInlinedChangesBetweenDecoded].
     */
    fun getInlinedChangesBetweenDecodedPage(
        tableId: Long, schemaVersion: Long, startSnapshot: Long, endSnapshot: Long, columnIds: List<Long>,
        after: DucklakeInlineCursor?, limit: Int,
    ): List<DucklakeInlinedChangeRow> {
        require(startSnapshot in 0..endSnapshot) { "Invalid inline CDC snapshot window" }
        readSessionControl.get()?.checkActive()
        return inlinedRows.decodedPage(tableId, schemaVersion, endSnapshot, startSnapshot, columnIds, after, limit)
            .also { readSessionControl.get()?.checkActive() }
    }

    /** SQL-paged live rows with their identity and metadata; an empty projection reads identity only. */
    fun readInlinedDataDecodedPage(
        tableId: Long, schemaVersion: Long, snapshotId: Long, columnIds: List<Long>,
        after: DucklakeInlineCursor?, limit: Int,
    ): List<DucklakeInlinedChangeRow> =
        inlinedRows.decodedPage(tableId, schemaVersion, snapshotId, null, columnIds, after, limit)

    override fun getInlinedFileDeletesBetween(
        tableId: Long,
        startSnapshot: Long,
        endSnapshot: Long,
    ): List<DucklakeInlinedFileDelete> =
        inlinedDeletes.getInlinedFileDeletesBetween(tableId, startSnapshot, endSnapshot)

    /**
     * SQL-limited positional metadata for format 1.0 or opt-in final 1.1, in an owned [readSession].
     * The snapshot window is inclusive; resume strictly after `(dataFileId, position, snapshotId)`.
     */
    fun getInlinedFileDeletesBetweenPage(
        tableId: Long, startSnapshot: Long, endSnapshot: Long, after: DucklakeInlinedFileDeleteCursor?, limit: Int,
    ): List<DucklakeInlinedFileDelete> {
        readSessionControl.get()?.checkActive()
        return inlinedDeletes.getInlinedFileDeletesBetweenPage(tableId, startSnapshot, endSnapshot, after, limit)
            .also { readSessionControl.get()?.checkActive() }
    }

    /**
     * Exact bounded lookup of retained file identities used by positional CDC; absence is incomplete
     * metadata, not a dropped event.
     */
    fun getDataFilesByIdsBatch(tableId: Long, dataFileIds: Collection<Long>): List<DucklakeDataFile> {
        require(dataFileIds.size <= 1024 && dataFileIds.all { it >= 0 }) {
            "File lookup batch requires at most 1024 nonnegative IDs"
        }
        reads.requireReadPage(tableId, currentSnapshotId, dataFileIds.size.coerceAtLeast(1))
        if (dataFileIds.isEmpty()) return emptyList()
        return dataFiles.getDataFilesByIdsBatch(tableId, dataFileIds.toSet())
    }

    override fun getDataFilesByIds(tableId: Long, dataFileIds: Collection<Long>): List<DucklakeDataFile> =
        dataFiles.getDataFilesByIds(tableId, dataFileIds)

    override fun readInlinedData(
        tableId: Long,
        schemaVersion: Long,
        snapshotId: Long,
        columns: List<DucklakeColumn>,
    ): List<List<Any?>> = inlinedRows.readInlinedData(tableId, schemaVersion, snapshotId, columns, decode = false)

    override fun readInlinedDataDecoded(
        tableId: Long,
        schemaVersion: Long,
        snapshotId: Long,
        columns: List<DucklakeColumn>,
    ): List<List<Any?>> = inlinedRows.readInlinedData(tableId, schemaVersion, snapshotId, columns, decode = true)

    override fun readInlinedBeginSnapshots(tableId: Long, schemaVersion: Long, snapshotId: Long): List<Long> =
        inlinedRows.readInlinedBeginSnapshots(tableId, schemaVersion, snapshotId)

    override fun readInlinedRowIds(tableId: Long, schemaVersion: Long, snapshotId: Long): List<Long> =
        inlinedRows.readInlinedRowIds(tableId, schemaVersion, snapshotId)

    private fun getSnapshotIdForSchemaVersion(tableId: Long, schemaVersion: Long, snapshotId: Long): Long? {
        return JdbcDucklakeSchemaVersionQueries(dsl, metadata).resolve(tableId, schemaVersion, snapshotId)
    }

    override fun getDataPath(): String? = reads.globalMetadataValue("data_path")

    /** For diagnostics and choosing a reader: the stored version, read without format admission. */
    override fun getSpecVersion(): String? = reads.globalMetadataValue("version", reads.session ?: pooledDsl)

    override fun isEncrypted(): Boolean =
        reads.globalMetadataValue("encrypted")?.equals("true", ignoreCase = true) == true

    /** Fresh per attempt: another engine can migrate while this instance remains attached. */
    private fun requireCatalogWritesSupported(
        ctx: DSLContext, registersFiles: Boolean = false, prefetched: Map<String, String?>? = null,
    ) = guardInitialized {
        fun value(key: String) = if (prefetched != null) prefetched[key] else lockedGlobalMetadataValue(ctx, key)
        val version = value("version")
        formatAdmission.requireWritable(version)
        if (version !in DucklakeSpecVersions.WRITABLE) {
            throw DucklakeUnsupportedCatalogVersionException(catalogDatabaseUrl, version)
        }
        if (registersFiles && value("encrypted")?.equals("true", ignoreCase = true) == true) {
            throw DucklakeEncryptedCatalogUnsupportedException(catalogDatabaseUrl)
        }
    }

    private fun requireFileWritesSupported() {
        // Reject before borrowing a pooled connection: a one-connection read session owns it.
        requireNotInReadSession("register catalog files")
        readLatestSnapshotId(pooledDsl)
        requireCatalogWritesSupported(pooledDsl, registersFiles = true)
    }

    /** Snapshot APIs cannot author commit information; never silently bypass the native policy. */
    private fun requireSnapshotCommitInformationSupported(ctx: DSLContext, prefetched: Map<String, String?>? = null) {
        val key = "require_commit_message"
        val required = if (prefetched != null) prefetched[key] else lockedGlobalMetadataValue(ctx, key)
        if (required == "true") {
            throw DucklakeInvalidOperationException(
                "Snapshot-producing writes are unsupported when require_commit_message=true: " +
                    "these catalog APIs cannot supply snapshot author/message information",
            )
        }
    }

    /** The write-guard keys in one bounded locking read; same semantics as per-key [lockedGlobalMetadataValue]. */
    private fun lockedGlobalMetadataValues(ctx: DSLContext, keys: List<String>): Map<String, String?> {
        val meta = DUCKLAKE_METADATA
        val query = ctx.select(meta.KEY, meta.VALUE).from(meta)
            .where(meta.KEY.`in`(keys)).and(meta.SCOPE.isNull)
            .limit(keys.size * 2)
        val locking = dialect == SQLDialect.POSTGRES || dialect == SQLDialect.MYSQL
        val rows = if (locking) query.forShare().fetch() else query.fetch()
        val byKey = rows.groupBy({ it.value1() }, { it.value2() })
        byKey.forEach { (key, values) ->
            if (values.size > 1) throw DucklakeCatalogCorruptionException("Duplicate catalog $key metadata")
        }
        return keys.associateWith { byKey[it]?.single() }
    }

    private fun lockedGlobalMetadataValue(ctx: DSLContext, key: String): String? {
        val meta = DUCKLAKE_METADATA
        val query = ctx.select(meta.VALUE).from(meta).where(meta.KEY.eq(key)).and(meta.SCOPE.isNull).limit(2)
        // PG/MySQL locking reads see the current row and prevent its update until this owned
        // transaction completes. DuckDB/Quack have no FOR SHARE: migrations there must still be
        // coordinated externally; this guard is not a cross-engine migration protocol.
        val values = if (dialect == SQLDialect.POSTGRES || dialect == SQLDialect.MYSQL) {
            query.forShare().fetch(meta.VALUE)
        } else query.fetch(meta.VALUE)
        if (values.size > 1) throw DucklakeCatalogCorruptionException("Duplicate catalog $key metadata")
        return values.singleOrNull()
    }

    private fun withMaintenanceWriteContext(action: (DSLContext) -> Unit) {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            val ctx = forConnection(conn)
            metadata.begin(ctx)
            try {
                requireCatalogWritesSupported(ctx)
                action(ctx)
                commitMetadata(ctx, conn, "catalog maintenance")
            } catch (e: Exception) {
                rollbackQuietly(ctx, conn, e)
                throw e
            }
        }
    }

    @Volatile
    internal var viewReadLimits: ViewReadLimits = ViewReadLimits.DEFAULT

    @Volatile
    internal var commentReadLimits: CommentReadLimits = CommentReadLimits.DEFAULT

    private fun checkReadActive() {
        readSessionControl.get()?.checkActive()
    }

    private fun <T> inConsistentReadView(action: (DSLContext) -> T): T {
        checkReadActive()
        if (reads.session != null) {
            return action(guardInitialized { dsl })
        }
        if (reads.strictReads) {
            // Preserve the strictReads contract ("enableFinal11Reads requires readSession...").
            dsl
        }
        return readSession(java.util.function.Supplier {
            action(guardInitialized { dsl })
        })
    }

    override fun listViews(schemaId: Long, snapshotId: Long): List<DucklakeView> =
        inConsistentReadView { ctx ->
            JdbcDucklakeViewReads(ctx, metadata, viewReadLimits, ::checkReadActive)
                .listViews(schemaId, snapshotId)
        }

    override fun getView(schemaName: String, viewName: String, snapshotId: Long): DucklakeView? =
        inConsistentReadView { ctx ->
            val schema = getSchema(schemaName, snapshotId) ?: return@inConsistentReadView null
            JdbcDucklakeViewReads(ctx, metadata, viewReadLimits, ::checkReadActive)
                .getView(schema.schemaId, schemaName, viewName, snapshotId)
        }

    internal fun interface WriteTransactionAction {
        @Throws(SQLException::class)
        fun execute(transaction: DucklakeWriteTransaction)
    }

    /**
     * Test seam: invoked once per attempt, after this attempt has read the
     * current snapshot but before any of its mutations run. Tests assign a
     * barrier-aware Runnable here to deterministically park one writer while
     * a competing writer commits, so the parked writer's lineage check fails
     * on resume and triggers retry. Positioned pre-mutation so the parked
     * transaction holds no row locks and can't deadlock with the competitor.
     * No-op in production.
     */
    @Volatile
    internal var beforeWriteTransactionAction: Runnable = Runnable {}

    /**
     * Test seam: invoked once per attempt after every conflict check has passed and immediately
     * before the `ducklake_snapshot` INSERT. Parking a writer here (while a competitor commits)
     * makes both writers pass their lineage checks and race on the snapshot primary key — the
     * collision the retry loop must classify as a retryable [TransactionConflictException].
     * No-op in production.
     */
    @Volatile
    internal var beforeSnapshotInsertAction: Runnable = Runnable {}

    /** Test seam: parks ANALYZE after it reads the counts and before it writes the statistics. */
    @Volatile
    internal var beforeAnalyzePublicationAction: Runnable = Runnable {}

    /** Internal fault seam at the actual backend COMMIT boundary; never a consumer extension point. */
    internal var backendCommitAction: ((MetadataQuery, DSLContext, Connection) -> Unit)? = null

    private fun commitMetadata(ctx: DSLContext, connection: Connection, operation: String, snapshotId: Long? = null) {
        CatalogCommitOutcomes.commit(operation, snapshotId) {
            val action = backendCommitAction
            if (action == null) metadata.commit(ctx, connection) else action(metadata, ctx, connection)
        }
    }

    /**
     * Executes a write operation within an atomic snapshot transaction.
     * Handles connection management, snapshot creation, change tracking,
     * and commit/rollback. The caller provides a callback that performs
     * its mutations using the transaction context.
     *
     * On a [TransactionConflictException] (PK collision on
     * `ducklake_snapshot` or detected lineage advance), the operation
     * is retried with exponential backoff up to [MAX_RETRY_COUNT]
     * times. After exhaustion, the most recent conflict is rethrown wrapped
     * with an "exceeded retry count" message. This matches upstream DuckLake's
     * retry semantics so that low-rate contention is absorbed transparently.
     */
    private fun executeWriteTransaction(
        operationDescription: String,
        registersFiles: Boolean = false,
        recordEmptyChange: Boolean = false,
        action: WriteTransactionAction,
    ) {
        requireNotInReadSession(operationDescription)
        // Captured once on attempt 1, propagated across retries so the
        // change-vs-change conflict matrix on retry can ask "what committed
        // since this transaction started?" — mirrors upstream's
        // `transaction_snapshot` captured outside the retry loop in
        // ducklake_transaction.cpp:2455.
        val transactionStartSnapshotId = longArrayOf(-1L)
        WriteTransactionRetry.retryOnConflict(
            MAX_RETRY_COUNT,
            INITIAL_RETRY_WAIT_MS,
            RETRY_BACKOFF_MULTIPLIER,
            { millis -> Thread.sleep(millis) },
            operationDescription,
            WriteTransactionRetry.RANDOM_JITTER,
        ) {
            attemptWriteTransaction(
                operationDescription, action, transactionStartSnapshotId, registersFiles, recordEmptyChange,
            )
        }
    }

    private fun attemptWriteTransaction(
        operationDescription: String,
        action: WriteTransactionAction,
        transactionStartSnapshotId: LongArray,
        registersFiles: Boolean,
        recordEmptyChange: Boolean,
    ) {
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        val schver = DUCKLAKE_SCHEMA_VERSIONS.`as`("schver")
        val snapchg = DUCKLAKE_SNAPSHOT_CHANGES.`as`("snapchg")
        var committed = false
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                val txDsl = forConnection(conn)
                metadata.begin(txDsl)
                var baseSnapshotId: Long = -1
                try {
                    // 1. Read current snapshot state. Routed through `metadata` because
                    // this is a same-table multi-scan (`WHERE id = (SELECT max(id) FROM
                    // same_table)`), which the Quack RPC optimizer rejects on attached
                    // metadata catalogs. On PG / local DuckDB the helper is a pass-through.
                    val snapshotRow: DucklakeSnapshotRecord = guardInitialized {
                        metadata.fetchOne(
                            txDsl,
                            txDsl.selectFrom(snap)
                                .where(snap.SNAPSHOT_ID.eq(DSL.select(DSL.max(snap.SNAPSHOT_ID)).from(snap))),
                        ) ?: throw catalogNotInitialized("has no initialized snapshot: ducklake_snapshot has no rows")
                    }
                    val currentSnapshotId: Long = snapshotRow.snapshotId
                    baseSnapshotId = currentSnapshotId
                    if (transactionStartSnapshotId[0] == -1L) {
                        transactionStartSnapshotId[0] = currentSnapshotId
                    }
                    val schemaVersion = orZero(snapshotRow.schemaVersion)
                    val nextCatalogId = orZero(snapshotRow.nextCatalogId)
                    val nextFileId = orZero(snapshotRow.nextFileId)

                    // 2. Execute the caller's mutations
                    val tx = DucklakeWriteTransaction(
                        conn, txDsl, currentSnapshotId, schemaVersion, nextCatalogId, nextFileId,
                    )

                    // Test seam: lets concurrency tests park this attempt before it
                    // does any writes, so a competing committer can advance the
                    // snapshot without deadlocking on row locks this tx would hold.
                    beforeWriteTransactionAction.run()

                    val guards = guardInitialized { lockedGlobalMetadataValues(txDsl, WRITE_GUARD_KEYS) }
                    requireCatalogWritesSupported(txDsl, registersFiles, guards)
                    requireSnapshotCommitInformationSupported(txDsl, guards)

                    executeWriteAction(tx, action, transactionStartSnapshotId[0])

                    // 3. Strict optimistic conflict check: if snapshot lineage advanced, abort.
                    ensureSnapshotLineageUnchanged(txDsl, tx.getCurrentSnapshotId(), operationDescription)

                    // 3b. Logical conflict check: validate the action's payload still
                    // references entities that are active at the current snapshot. This
                    // catches the case the strict lineage check + retry alone misses:
                    // the retry's action re-runs with stale per-call args (table IDs,
                    // fragment column / data-file IDs) captured before any prior
                    // attempt. Throws non-retryable LogicalConflictException on a
                    // mismatch so the retry loop bails out instead of burning the
                    // retry budget on a guaranteed-fail.
                    LogicalConflictCheck.run(tx, operationDescription)

                    // 3c. Change-vs-change conflict matrix (port of upstream
                    // CheckForConflicts at ducklake_transaction.cpp:1184-1314). Only
                    // runs when an earlier attempt of THIS transaction's retry loop
                    // saw an older snapshot — i.e. when other transactions committed
                    // between transactionStartSnapshotId (captured on attempt 1) and
                    // currentSnapshotId. Catches dueling-name commits the state-based
                    // check above can't see (no UNIQUE on (schema_id, name) — see
                    // ducklake_metadata_manager.cpp:198-200).
                    if (currentSnapshotId > transactionStartSnapshotId[0]) {
                        runConflictMatrix(
                            txDsl, tx.getChanges(),
                            transactionStartSnapshotId[0], currentSnapshotId,
                        )
                    }

                    // 3d. Column-schema changes on tables with inlined data need a physical inlined
                    // table for the new schema version (upstream WriteNewInlinedTables).
                    registerInlinedTablesForColumnChanges(txDsl, tx)

                    // 4. Create new snapshot row (with final allocated IDs)
                    beforeSnapshotInsertAction.run()
                    insertSnapshotRow(txDsl, tx)

                    // 5. ducklake_schema_versions: one row per table created/altered in this commit
                    // (upstream InsertNewSchema). View/schema DDL and DROP TABLE bump schema_version
                    // on the snapshot row only.
                    if (tx.getSchemaVersion() != schemaVersion) {
                        for (schemaVersionTableId in tx.getSchemaVersionTableIds()) {
                            txDsl.insertInto(schver)
                                .set(schver.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
                                .set(schver.SCHEMA_VERSION, tx.getSchemaVersion())
                                .set(schver.TABLE_ID, schemaVersionTableId)
                                .execute()
                        }
                    }

                    // 6. Insert snapshot changes (comma-separated per spec, one row per snapshot)
                    if (tx.getChanges().isNotEmpty() || recordEmptyChange) {
                        txDsl.insertInto(snapchg)
                            .set(snapchg.SNAPSHOT_ID, tx.getNewSnapshotId())
                            .set(snapchg.CHANGES_MADE, WriteChange.formatChangesMade(tx.getChanges()))
                            .execute()
                    }

                    commitMetadata(txDsl, conn, operationDescription, tx.getNewSnapshotId())
                    committed = true
                }
                catch (e: Exception) {
                    rollbackQuietly(txDsl, conn, e)
                    // Typed catalog exceptions (conflicts, not-found, already-exists, invalid
                    // operation, guards) propagate as themselves so engines can map them; only
                    // genuinely unexpected failures are wrapped.
                    findDucklakeException(e)?.let { throw it }
                    if (isMetadataPrimaryKeyConflict(e)) {
                        throw snapshotConflictAfterRollback(txDsl, baseSnapshotId, operationDescription, e)
                    }
                    throw DucklakeException("Failed to $operationDescription", e)
                }
            }
        }
        catch (e: SQLException) {
            if (committed) throw DucklakePostCommitException(operationDescription, e)
            throw DucklakeException("Failed to $operationDescription", e)
        }
    }

    private fun executeWriteAction(tx: DucklakeWriteTransaction, action: WriteTransactionAction, start: Long) {
        try {
            action.execute(tx)
        } catch (e: DucklakeEntityAlreadyExistsException) {
            // Preserve logical-conflict diagnostics for a name committed since this operation began.
            if (tx.getCurrentSnapshotId() > start) {
                runConflictMatrix(tx.dsl(), tx.getChanges(), start, tx.getCurrentSnapshotId())
            }
            throw e
        }
    }

    /**
     * For every table whose columns this transaction changed and that already has rows in
     * `ducklake_inlined_data_tables`: create `ducklake_inlined_data_<t>_<newSchemaVersion>` with the
     * post-change columns (backend physical types) and register it. DuckDB inserts inlined rows into
     * the registered table with the highest schema version, so without this its next inlined INSERT
     * would target the old-schema table (upstream `column_schema_change` → `WriteNewInlinedTables`).
     * A table with NO inlined tables yet is left alone — DuckDB creates the first one on demand.
     */
    private fun registerInlinedTablesForColumnChanges(ctx: DSLContext, tx: DucklakeWriteTransaction) {
        tx.getColumnSchemaChangedTableIds()
            .filter { hasInlinedTables(ctx, it) }
            .forEach { tableId -> registerInlinedTable(ctx, tx, tableId) }
    }

    private fun hasInlinedTables(ctx: DSLContext, tableId: Long): Boolean {
        val inlined = DUCKLAKE_INLINED_DATA_TABLES.`as`("inlined")
        return try {
            ctx.fetchExists(ctx.selectOne().from(inlined).where(inlined.TABLE_ID.eq(tableId)))
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, "ducklake_inlined_data_tables", "register inlined table")
            false
        }
    }

    private fun registerInlinedTable(ctx: DSLContext, tx: DucklakeWriteTransaction, tableId: Long) {
        // Backstop for future mutation entry points: never run implicitly committing DDL here.
        InlinedDataTables.requireTransactionalDdl(dialect)
        // Columns as they stand AFTER this transaction: rows added here begin at the new snapshot,
        // rows dropped here end at it.
        val columns = JdbcDucklakeColumnChanges.activeColumnRows(ctx, tableId, tx.getNewSnapshotId())
        val trees = columns.filter { it.parentColumn == null }.map { InlinedValues.typeTree(it, columns) }
        if (!InlinedDataTables.canInline(trees, dialect)) {
            return
        }
        val inlined = DUCKLAKE_INLINED_DATA_TABLES.`as`("inlined")
        val name = InlinedDataTables.tableName(tableId, tx.getSchemaVersion())
        val version = requireNotNull(reads.globalMetadataValue("version", ctx))
        metadata.execute(ctx, ctx.query(InlinedDataTables.createTableSql(name, trees, dialect, version)))
        metadata.execute(
            ctx,
            ctx.insertInto(inlined)
                .set(inlined.TABLE_ID, tableId)
                .set(inlined.TABLE_NAME, name)
                .set(inlined.SCHEMA_VERSION, tx.getSchemaVersion()),
        )
    }

    /**
     * Roll back after a failed statement WITHOUT letting a failing rollback replace the original
     * error. DuckDB auto-aborts the transaction on a constraint or conflict error, so the
     * subsequent `rollback()` throws "cannot rollback - no transaction is active"; if that escaped
     * the catch block the conflict classification above would never see the real exception and
     * the commit would surface as an opaque failure instead of being retried.
     */
    private fun rollbackQuietly(dsl: DSLContext, conn: java.sql.Connection, original: Throwable) {
        try {
            metadata.rollback(dsl, conn)
        }
        catch (e: SQLException) {
            original.addSuppressed(e)
            log.log(System.Logger.Level.DEBUG, "rollback after failure itself failed: {0}", e.message)
        }
        catch (e: DataAccessException) {
            original.addSuppressed(e)
            log.log(System.Logger.Level.DEBUG, "rollback after failure itself failed: {0}", e.message)
        }
    }

    private fun ensureSnapshotLineageUnchanged(
        ctx: DSLContext,
        expectedSnapshotId: Long,
        operationDescription: String,
    ) {
        val currentSnapshotId = readLatestSnapshotId(ctx)
        if (currentSnapshotId != expectedSnapshotId) {
            throw transactionConflictException(ctx, expectedSnapshotId, currentSnapshotId, operationDescription, null)
        }
    }

    private fun insertSnapshotRow(ctx: DSLContext, tx: DucklakeWriteTransaction) {
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        ctx.insertInto(snap)
            .set(snap.SNAPSHOT_ID, tx.getNewSnapshotId())
            // Upstream uses database NOW(). A raw CURRENT_TIMESTAMP field is portable across
            // PostgreSQL, DuckDB/Quack and MySQL (unlike jOOQ's timestamptz cast rendering).
            .set(snap.SNAPSHOT_TIME, DSL.field("CURRENT_TIMESTAMP", snap.SNAPSHOT_TIME.dataType))
            .set(snap.SCHEMA_VERSION, tx.getSchemaVersion())
            .set(snap.NEXT_CATALOG_ID, tx.getFinalNextCatalogId())
            .set(snap.NEXT_FILE_ID, tx.getFinalNextFileId())
            .execute()
    }

    /**
     * A [TransactionConflictException] for a snapshot-id collision, with the current snapshot and the
     * intervening-changes summary read on the owned connection AFTER rollback. Never borrow a
     * second pool connection while holding the first (a one-connection catalog must retry too).
     */
    private fun snapshotConflictAfterRollback(
        ctx: DSLContext,
        expectedSnapshotId: Long,
        operationDescription: String,
        cause: Throwable,
    ): TransactionConflictException {
        return try {
            val currentSnapshotId = readLatestSnapshotId(ctx)
            transactionConflictException(ctx, expectedSnapshotId, currentSnapshotId, operationDescription, cause)
        }
        catch (diagnostic: DataAccessException) {
            // A broken connection must not replace the actual publication conflict with a diagnostic error.
            cause.addSuppressed(diagnostic)
            TransactionConflictException("Concurrent DuckLake commit while attempting to $operationDescription " +
                "from snapshot $expectedSnapshotId (diagnostics unavailable after rollback)", cause)
        }
    }

    private fun transactionConflictException(
        ctx: DSLContext,
        expectedSnapshotId: Long,
        currentSnapshotId: Long,
        operationDescription: String,
        cause: Throwable?,
    ): TransactionConflictException {
        val interveningChanges = getInterveningChangesSummary(ctx, expectedSnapshotId, currentSnapshotId)
        val message = "Concurrent DuckLake commit while attempting to $operationDescription" +
            ": expected base snapshot $expectedSnapshotId" +
            ", but current snapshot is $currentSnapshotId" +
            ". Intervening changes: $interveningChanges"
        return TransactionConflictException(message, cause)
    }

    private fun getInterveningChangesSummary(
        ctx: DSLContext,
        fromSnapshotExclusive: Long,
        toSnapshotInclusive: Long,
    ): String {
        if (toSnapshotInclusive <= fromSnapshotExclusive) {
            return "none"
        }

        val snapchg = DUCKLAKE_SNAPSHOT_CHANGES.`as`("snapchg")
        val changes: List<String> = ctx.select(
            snapchg.SNAPSHOT_ID,
            snapchg.CHANGES_MADE,
        )
            .from(snapchg)
            .where(snapchg.SNAPSHOT_ID.gt(fromSnapshotExclusive))
            .and(snapchg.SNAPSHOT_ID.le(toSnapshotInclusive))
            .orderBy(snapchg.SNAPSHOT_ID)
            .limit(CONFLICT_CHANGE_SUMMARY_LIMIT)
            .fetch()
            .map { r -> r.get(snapchg.SNAPSHOT_ID).toString() + ":" + r.get(snapchg.CHANGES_MADE) }

        if (changes.isEmpty()) {
            return "snapshot advanced without snapshot_changes rows"
        }
        return changes.joinToString("; ")
    }

    override fun createView(
        schemaName: String,
        viewName: String,
        sql: String,
        dialect: String,
        columnAliases: List<String>,
        tags: Map<String, String?>,
    ) {
        JdbcDucklakeViewChanges.validateViewName(viewName)
        val definition = ViewDefinition(sql, dialect, columnAliases)
        JdbcDucklakeViewChanges.validateViewDefinition(definition)
        JdbcDucklakeViewChanges.validateViewTags(tags)
        executeWriteTransaction("create view $schemaName.$viewName") { tx ->
            JdbcDucklakeViewChanges(tx, metadata).createView(schemaName, viewName, definition, tags)
        }
    }

    override fun dropView(schemaName: String, viewName: String) {
        executeWriteTransaction("drop view $schemaName.$viewName") { tx ->
            JdbcDucklakeViewChanges(tx, metadata).dropView(schemaName, viewName)
        }
    }

    override fun renameView(
        sourceSchemaName: String,
        sourceViewName: String,
        targetSchemaName: String,
        targetViewName: String,
    ) {
        JdbcDucklakeViewChanges.validateViewName(targetViewName)
        executeWriteTransaction(
            "rename view $sourceSchemaName.$sourceViewName to $targetSchemaName.$targetViewName",
        ) { tx ->
            JdbcDucklakeViewChanges(tx, metadata)
                .renameView(sourceSchemaName, sourceViewName, targetSchemaName, targetViewName)
        }
    }

    override fun replaceViewMetadata(
        schemaName: String,
        viewName: String,
        sql: String,
        dialect: String,
        columnAliases: List<String>,
        tags: Map<String, String?>,
    ) {
        val definition = ViewDefinition(sql, dialect, columnAliases)
        JdbcDucklakeViewChanges.validateViewDefinition(definition)
        JdbcDucklakeViewChanges.validateViewTags(tags)
        executeWriteTransaction("alter view $schemaName.$viewName") { tx ->
            JdbcDucklakeViewChanges(tx, metadata).replaceViewMetadata(schemaName, viewName, definition, tags)
        }
    }

    override fun replaceViewMetadata(
        schemaName: String,
        viewName: String,
        sql: String,
        dialect: String,
        columnAliases: List<String>,
        tags: Map<String, String?>,
        precondition: ViewMetadataPrecondition,
    ) {
        val definition = ViewDefinition(sql, dialect, columnAliases)
        JdbcDucklakeViewChanges.validateViewDefinition(definition)
        JdbcDucklakeViewChanges.validateViewTags(tags)
        executeWriteTransaction("alter view $schemaName.$viewName") { tx ->
            JdbcDucklakeViewChanges(tx, metadata)
                .replaceViewMetadata(schemaName, viewName, definition, tags, precondition)
        }
    }

    override fun setViewTag(
        schemaName: String,
        viewName: String,
        tagKey: String,
        tagValue: String?,
        precondition: ViewMetadataPrecondition,
    ) {
        require(tagKey.isNotEmpty()) { "View tag key must not be empty" }
        JdbcDucklakeViewChanges.validateViewTag(tagKey, tagValue)
        executeWriteTransaction("alter view $schemaName.$viewName") { tx ->
            JdbcDucklakeViewChanges(tx, metadata)
                .setViewTag(schemaName, viewName, tagKey, tagValue, precondition)
        }
    }

    override fun createSchema(schemaName: String) {
        executeWriteTransaction("create schema $schemaName") { tx ->
            JdbcDucklakeSchemaDdl(tx, metadata).createSchema(schemaName)
        }
    }

    override fun dropSchema(schemaName: String) {
        executeWriteTransaction("drop schema $schemaName") { tx ->
            JdbcDucklakeSchemaDdl(tx, metadata).dropSchema(schemaName)
        }
    }

    override fun renameSchema(schemaName: String, newName: String) {
        executeWriteTransaction("rename schema $schemaName to $newName") { tx ->
            JdbcDucklakeSchemaDdl(tx, metadata).renameSchema(schemaName, newName)
        }
    }

    override fun createTable(
        schemaName: String,
        tableName: String,
        columns: List<TableColumnSpec>,
        partitionSpec: List<PartitionFieldSpec>?,
        location: TableLocationSpec?,
        dataFileFormat: String?,
    ) {
        columns.forEach { InlinedDataTables.requireNonSystemColumn(it.name) }
        val definition = TableDefinition(columns, partitionSpec, location, dataFileFormat)
        executeWriteTransaction("create table $schemaName.$tableName") { tx ->
            JdbcDucklakeTableDdl(tx, reads).createTable(schemaName, tableName, definition)
        }
    }

    override fun getTableDataFileFormat(tableId: Long): String? {
        val meta = DUCKLAKE_METADATA.`as`("meta")
        return CatalogFileFormat.fromStored(
            dsl.select(meta.VALUE)
                .from(meta)
                .where(meta.KEY.eq(JdbcDucklakeTableDdl.TABLE_DATA_FILE_FORMAT_KEY))
                .and(meta.SCOPE.eq(JdbcDucklakeTableDdl.TABLE_SETTING_SCOPE))
                .and(meta.SCOPE_ID.eq(tableId))
                .fetchOne(meta.VALUE))
    }

    override fun dropTable(schemaName: String, tableName: String) {
        executeWriteTransaction("drop table $schemaName.$tableName") { tx ->
            JdbcDucklakeTableDdl(tx, reads).dropTable(schemaName, tableName)
        }
    }

    override fun truncateTable(schemaName: String, tableName: String) {
        executeWriteTransaction("truncate table $schemaName.$tableName") { tx ->
            JdbcDucklakeTableDdl(tx, reads).truncateTable(schemaName, tableName)
        }
    }

    @Deprecated("Use flushInlinedDataWithSnapshots with the caller's readSnapshotId")
    override fun flushInlinedData(tableId: Long, fragments: List<DucklakeWriteFragment>, preservedRowIdStart: Long) {
        throw DucklakeInvalidOperationException(
            "flushInlinedData requires a materialization snapshot; " +
                "use flushInlinedDataWithSnapshots with readSnapshotId",
        )
    }

    override fun flushInlinedDataWithSnapshots(
        tableId: Long,
        files: List<FlushedInlinedFile>,
        existingFileDeletes: List<DucklakeDeleteFragment>,
        readSnapshotId: Long,
    ) {
        requireFileWritesSupported()
        FlushInlinedDataValidator.validateInputs(files, existingFileDeletes, readSnapshotId)
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val operationDescription = "flush inlined data (with snapshots) for table $tableId"
        executeWriteTransaction(operationDescription, registersFiles = true) { tx ->
            val ctx = tx.dsl()
            val currentSnapshotId = tx.getCurrentSnapshotId()
            require(readSnapshotId <= currentSnapshotId) {
                "flushInlinedDataWithSnapshots: read snapshot $readSnapshotId is newer than " +
                    "current snapshot $currentSnapshotId"
            }
            val flushChange = WriteChange.FlushedInlinedData(tableId)
            if (currentSnapshotId > readSnapshotId) {
                // The materialised files/deletes describe readSnapshotId. Re-run the upstream
                // conflict matrix across the caller's read→commit gap, not merely this attempt's
                // transaction start (which is after materialisation).
                runConflictMatrix(ctx, listOf(flushChange), readSnapshotId, currentSnapshotId)
            }
            val validated = try {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId, files, existingFileDeletes, readSnapshotId, currentSnapshotId,
                )
            } catch (e: DucklakeInvalidOperationException) {
                // Under PostgreSQL READ COMMITTED, a concurrent flush or write after baseSnapshotId was
                // captured can drain inlined tables/deletes or mutate delete files before validation
                // finishes. Recheck snapshot lineage so a stale attempt retries into the conflict matrix
                // rather than misreporting a concurrent drain as malformed output.
                ensureSnapshotLineageUnchanged(ctx, currentSnapshotId, operationDescription)
                throw e
            }
            for (flushed in files) {
                // Register the materialised file, then back-date it: begin = MIN embedded insert
                // snapshot, partial_max = MAX — what upstream's insert path derives from the written
                // file's _ducklake_internal_snapshot_id stats (ducklake_insert.cpp).
                applyInsertFragments(tx, tableId, listOf(flushed.fragment), InsertMode.FLUSH, flushed.rowIdStart)
                val dataFileId: Long = ctx.select(file.DATA_FILE_ID).from(file)
                    .where(file.TABLE_ID.eq(tableId))
                    .and(file.PATH.eq(flushed.fragment.path))
                    .and(file.BEGIN_SNAPSHOT.eq(tx.getNewSnapshotId()))
                    .fetchOne(file.DATA_FILE_ID) ?: throw DucklakeCatalogCorruptionException(
                    "flush: registered data file ${flushed.fragment.path} not found",
                )
                metadata.execute(ctx, ctx.update(file)
                    .set(file.BEGIN_SNAPSHOT, flushed.beginSnapshot)
                    .set(file.PARTIAL_MAX, flushed.partialMax)
                    .where(file.DATA_FILE_ID.eq(dataFileId))
                    )
                // Delete file for the rows that were already deleted while inlined. The data file is
                // brand new, so there is nothing to supersede; `embeddedSnapshotMax` is the last
                // ORIGINAL deletion snapshot, not this commit's (no new deletion happens here).
                flushed.deleteFragment?.let { del ->
                    val deletion = del.copy(dataFileId = dataFileId)
                    insertDeleteFileRows(tx, tableId, listOf(deletion), requireCommitSnapshotMatch = false)
                }
            }
            if (existingFileDeletes.isNotEmpty()) {
                replaceDeleteFiles(
                    tx,
                    tableId,
                    existingFileDeletes,
                    requireCommitSnapshotMatch = false,
                    retiredEndSnapshots = validated.retiredDeleteEndSnapshots,
                )
            }
            // Upstream DeleteFlushedInlinedData: the rows now live in the back-dated files.
            deleteFlushedInlinedRows(ctx, validated.inlineTablesToDrain, readSnapshotId)
            if (validated.hasInlinedFileDeletesToDrain) {
                deleteFlushedInlinedFileDeletes(ctx, tableId, readSnapshotId)
            }
            tx.recordChange(flushChange)
        }
    }

    /** Upstream drains only delete rows that were included in the caller's materialisation. */
    private fun deleteFlushedInlinedFileDeletes(ctx: DSLContext, tableId: Long, readSnapshotId: Long) {
        val name = "ducklake_inlined_delete_$tableId"
        val table = DSL.table(DSL.name(name))
        val begin = DSL.field(DSL.name("begin_snapshot"), Long::class.javaObjectType)
        metadata.execute(ctx, ctx.deleteFrom(table).where(begin.le(readSnapshotId)))
    }

    /**
     * Physically remove every inlined row with `begin_snapshot <= [upToSnapshot]` from the
     * validated nonempty inlined tables (upstream `DeleteFlushedInlinedData`) — used only when the
     * flushed files were registered back-dated, so time travel still resolves those rows through Parquet.
     */
    private fun deleteFlushedInlinedRows(
        ctx: DSLContext,
        tables: List<InlinedDataTable>,
        upToSnapshot: Long,
    ) {
        for (inlined in tables) {
            try {
                metadata.execute(ctx, ctx.deleteFrom(inlined.table).where(inlined.beginSnapshot.le(upToSnapshot)))
            }
            catch (e: DataAccessException) {
                reads.rethrowUnlessMissingTable(e, inlined.name, "delete flushed inlined rows")
            }
        }
    }

    override fun renameTable(tableId: Long, targetSchemaName: String, newTableName: String) {
        executeWriteTransaction("rename table $tableId to $targetSchemaName.$newTableName") { tx ->
            JdbcDucklakeTableDdl(tx, reads).renameTable(tableId, targetSchemaName, newTableName)
        }
    }

    override fun setTableComment(tableId: Long, comment: String?) {
        CommentReadLimits.validateComment("Table comment", comment)
        executeWriteTransaction("set comment on table $tableId") { tx ->
            JdbcDucklakeTableDdl(tx, reads).setTableComment(tableId, comment)
        }
    }

    override fun getTableComment(tableId: Long, snapshotId: Long): String? {
        checkReadActive()
        val ctx = guardInitialized { dsl }
        return JdbcDucklakeCommentReads(ctx, metadata, commentReadLimits, ::checkReadActive)
            .getTableComment(tableId, snapshotId)
    }

    override fun setColumnComment(tableId: Long, columnId: Long, comment: String?) {
        CommentReadLimits.validateComment("Column comment", comment)
        executeWriteTransaction("set comment on column $columnId of table $tableId") { tx ->
            JdbcDucklakeTableDdl(tx, reads).setColumnComment(tableId, columnId, comment)
        }
    }

    override fun getColumnComments(tableId: Long, snapshotId: Long): Map<Long, String> =
        inConsistentReadView { ctx ->
            JdbcDucklakeCommentReads(ctx, metadata, commentReadLimits, ::checkReadActive)
                .getColumnComments(tableId, snapshotId)
        }

    /** Fresh per attempt, before any column/sort/stat mutation; registration can change on retry. */
    private fun executeColumnSchemaChange(operation: String, tableId: Long, action: WriteTransactionAction) {
        executeWriteTransaction(operation) { tx ->
            if (dialect == SQLDialect.MYSQL && hasInlinedTables(tx.dsl(), tableId)) {
                InlinedDataTables.requireTransactionalDdl(dialect)
            }
            action.execute(tx)
        }
    }

    override fun addColumn(tableId: Long, column: TableColumnSpec) {
        InlinedDataTables.requireNonSystemColumn(column.name)
        executeColumnSchemaChange("add column to table $tableId", tableId) { tx ->
            JdbcDucklakeColumnChanges(tx, metadata).addColumn(tableId, column)
        }
    }

    override fun dropColumn(tableId: Long, columnId: Long) {
        executeColumnSchemaChange("drop column from table $tableId", tableId) { tx ->
            JdbcDucklakeColumnChanges(tx, metadata).dropColumn(tableId, columnId)
        }
    }

    override fun renameColumn(tableId: Long, columnId: Long, newName: String) {
        executeColumnSchemaChange("rename column in table $tableId", tableId) { tx ->
            JdbcDucklakeColumnChanges(tx, metadata).renameColumn(tableId, columnId, newName)
        }
    }

    override fun setColumnType(tableId: Long, columnId: Long, newColumnType: String) {
        executeColumnSchemaChange("set column type in table $tableId", tableId) { tx ->
            JdbcDucklakeColumnChanges(tx, metadata).setColumnType(tableId, columnId, newColumnType)
        }
    }

    override fun setFieldType(tableId: Long, fieldPath: List<String>, newColumnType: String) {
        executeColumnSchemaChange("set field type ${fieldPath.joinToString(".")} in table $tableId", tableId) { tx ->
            JdbcDucklakeColumnChanges(tx, metadata).setFieldType(tableId, fieldPath, newColumnType)
        }
    }

    override fun addField(tableId: Long, parentPath: List<String>, field: TableColumnSpec, ignoreExisting: Boolean) {
        // IF NOT EXISTS pre-check (advisory) so the no-op case doesn't mint an empty snapshot.
        if (ignoreExisting) {
            val current = JdbcDucklakeColumnChanges.activeColumnRows(dsl, tableId, currentSnapshotId)
            val parentId = JdbcDucklakeColumnChanges.resolveColumnIdByPath(current, parentPath)
            if (CatalogNamespaces.findColumn(current, parentId, field.name) != null) {
                return
            }
        }
        val operation = "add field ${(parentPath + field.name).joinToString(".")} to table $tableId"
        executeColumnSchemaChange(operation, tableId) { tx ->
            JdbcDucklakeColumnChanges(tx, metadata).addField(tableId, parentPath, field)
        }
    }

    override fun dropField(tableId: Long, fieldPath: List<String>) {
        executeColumnSchemaChange("drop field ${fieldPath.joinToString(".")} from table $tableId", tableId) { tx ->
            JdbcDucklakeColumnChanges(tx, metadata).dropField(tableId, fieldPath)
        }
    }

    override fun commitInsert(tableId: Long, fragments: List<DucklakeWriteFragment>) {
        requireFileWritesSupported()
        if (fragments.isEmpty()) {
            return
        }

        executeWriteTransaction("insert into table $tableId", registersFiles = true) { tx ->
            applyInsertFragments(tx, tableId, fragments)
            tx.recordChange(WriteChange.InsertedIntoTable(tableId, referencedColumnIds(fragments)))
        }
    }

    override fun commitAddFiles(tableId: Long, fragments: List<DucklakeWriteFragment>) {
        requireFileWritesSupported()
        if (fragments.isEmpty()) {
            return
        }

        executeWriteTransaction("add files to table $tableId", registersFiles = true) { tx ->
            applyInsertFragments(tx, tableId, fragments)
            tx.recordChange(WriteChange.InsertedIntoTable(tableId, referencedColumnIds(fragments)))
        }
    }

    /**
     * How [applyInsertFragments] treats row ids and table-level counts.
     *  - [INSERT]: allocate fresh row ids from `next_row_id` and advance it; add the rows to gross
     *    `record_count`.
     *  - [FLUSH]: register at [preservedRowIdStart] (the flushed rows' original ids; per-row ids are
     *    embedded in the file) and leave `next_row_id` AND `record_count` alone — the rows were
     *    counted and allocated when they were inlined.
     *  - [REWRITE]: register with NULL `row_id_start` (the merged files embed absolute
     *    `_ducklake_internal_row_id` values), do not advance `next_row_id`, but DO add the
     *    merged rows to gross `record_count` — [netRewriteStats] then subtracts the retired sources.
     */
    private enum class InsertMode { INSERT, FLUSH, REWRITE }

    private fun applyInsertFragments(
        tx: DucklakeWriteTransaction,
        tableId: Long,
        fragments: List<DucklakeWriteFragment>,
        mode: InsertMode = InsertMode.INSERT,
        preservedRowIdStart: Long? = null,
    ): List<Long> {
        require(mode != InsertMode.FLUSH || preservedRowIdStart != null) { "FLUSH requires preservedRowIdStart" }
        val (batchRecords, batchFileSize) = validateWriteFragments(tableId, fragments)
        val ctx = tx.dsl()
        val partitions = PartitionWriteValidation(ctx, metadata, tableId, tx.getCurrentSnapshotId())
        fragments.forEach(partitions::validate)
        val tabstats = DUCKLAKE_TABLE_STATS.`as`("tabstats")
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val partval = DUCKLAKE_FILE_PARTITION_VALUE.`as`("partval")
        val colstats = DUCKLAKE_FILE_COLUMN_STATS.`as`("colstats")
        val tabcolst = DUCKLAKE_TABLE_COLUMN_STATS.`as`("tabcolst")

        // Read current table stats (may not exist yet — DuckDB creates them on first insert).
        // Note: ducklake_table_stats has no PK/UNIQUE on table_id, so Postgres `ON CONFLICT`
        // isn't usable here; we do an explicit existence probe + INSERT-or-UPDATE.
        val existingStats: DucklakeTableStatsRecord? = ctx.selectFrom(tabstats)
            .where(tabstats.TABLE_ID.eq(tableId))
            .fetchOne()
        val initialRowId = try {
            resolveRowIdStartAndValidateStats(
                ctx, tableId, mode, preservedRowIdStart, existingStats, batchRecords, batchFileSize,
            )
        } catch (e: DucklakeCatalogCorruptionException) {
            // DROP removes statistics. Under READ COMMITTED a concurrent writer can also
            // advance the allocator between the stats read and the active-file check.
            val snapshot = tx.getCurrentSnapshotId()
            val operation = "register files on table $tableId"
            ensureSnapshotLineageUnchanged(ctx, snapshot, operation)
            LogicalConflictCheck.checkTableActive(ctx, snapshot, tableId, "file registration", operation)
            throw e
        }
        val initializeColumnStats = existingStats == null && !ctx.fetchExists(
            ctx.selectOne().from(file).where(file.TABLE_ID.eq(tableId)).and(activeAt(file, tx.getCurrentSnapshotId())),
        ) && !hasInlinedTables(ctx, tableId)

        var runningRowId: Long = initialRowId
        var totalRecords: Long = 0
        var totalFileSize: Long = 0
        val partitionValueRecords: MutableList<DucklakeFilePartitionValueRecord> = mutableListOf()
        val fileColumnStatsRecords: MutableList<DucklakeFileColumnStatsRecord> = mutableListOf()
        val dataFileRecords: MutableList<DucklakeDataFileRecord> = mutableListOf()
        // Dedupe identical NameMap structures within this call. Upstream's
        // ducklake_add_data_files writes one ducklake_column_mapping row per
        // unique parquet schema seen in a batch; matching that here lets a
        // glob over homogeneous parquet files share one mapping_id.
        val nameMapToId: MutableMap<DucklakeNameMap, Long> = mutableMapOf()
        val columnMappingRecords: MutableList<DucklakeColumnMappingRecord> = mutableListOf()
        val nameMappingRecords: MutableList<DucklakeNameMappingRecord> = mutableListOf()

        // Loaded once up front: needed both when writing per-file stats (to decide the
        // float-only `contains_nan` convention and to drop NaN-invalidated float min/max) and
        // when merging the per-column aggregates into ducklake_table_column_stats below.
        val columnTypes: Map<Long, String> = loadColumnTypes(tx, tableId)

        for (fragment in fragments) {
            val dataFileId = tx.allocateFileId()

            val dataFile = ctx.newRecord(file)
            dataFile.setDataFileId(dataFileId)
            dataFile.setTableId(tableId)
            dataFile.setBeginSnapshot(tx.getNewSnapshotId())
            // file_order: NULL matches DuckDB convention
            dataFile.setPath(fragment.path)
            dataFile.setPathIsRelative(fragment.pathIsRelative)
            dataFile.setFileFormat(CatalogFileFormat.toStored(fragment.fileFormat))
            dataFile.setRecordCount(fragment.recordCount)
            dataFile.setFileSizeBytes(fragment.fileSizeBytes)
            // footer_size is a hint column: SQL NULL means "no hint" and the reader
            // falls back to a blind tail read. A literal 0 is wrong and crashes DuckDB's
            // reader ("Invalid footer length"). Callers that don't compute the size
            // (today: add_files) pass 0; map it to NULL here.
            if (fragment.footerSize > 0) {
                dataFile.setFooterSize(fragment.footerSize)
            }
            dataFile.setRowIdStart(if (mode == InsertMode.REWRITE) null else runningRowId)
            fragment.partitionId?.let { dataFile.setPartitionId(it) }
            fragment.nameMap?.let { nameMap ->
                var mappingId = nameMapToId[nameMap]
                if (mappingId == null) {
                    // mapping_id comes from the FILE id space, not the catalog id space: upstream
                    // allocates it from next_file_id (ducklake_transaction_state.cpp GetNewNameMaps)
                    // and its incremental name-map cache only reloads mapping_id >= the
                    // next_file_id watermark it last saw (ducklake_catalog.cpp LoadNameMaps). A
                    // catalog-space id would (a) never be reloaded by a long-lived DuckDB session,
                    // making add_files'd files unreadable ("Unknown name map id"), and (b) collide
                    // with a mapping DuckDB later allocates from next_file_id, merging two maps.
                    mappingId = tx.allocateFileId()
                    nameMapToId[nameMap] = mappingId
                    val cm = DucklakeColumnMappingRecord()
                    cm.setMappingId(mappingId)
                    cm.setTableId(tableId)
                    cm.setType("map_by_name")
                    columnMappingRecords.add(cm)
                    addNameMappingRows(nameMappingRecords, mappingId, nameMap.entries, null)
                }
                dataFile.setMappingId(mappingId)
            }
            dataFileRecords.add(dataFile)

            for ((key, value) in fragment.partitionValues) {
                val r = ctx.newRecord(partval)
                r.setTableId(tableId)
                r.setDataFileId(dataFileId)
                r.setPartitionKeyIndex(key.toLong())
                r.setPartitionValue(value)
                partitionValueRecords.add(r)
            }

            for (columnStats in fragment.columnStats) {
                val r = ctx.newRecord(colstats)
                r.setDataFileId(dataFileId)
                r.setTableId(tableId)
                r.setColumnId(columnStats.columnId)
                r.setColumnSizeBytes(columnStats.columnSizeBytes)
                // Upstream FromColumnStats: the two counts are stored together or not at all.
                r.setValueCount(if (columnStats.hasCounts) columnStats.valueCount else null)
                r.setNullCount(if (columnStats.hasCounts) columnStats.nullCount else null)

                // contains_nan is a float-only concept. Mirror upstream DuckLake exactly
                // (ducklake_transaction_state.cpp: has_contains_nan == is_float):
                //  - FLOAT/DOUBLE column: write the writer's boolean — TRUE, FALSE, or NULL when
                //    it did not inspect the values. An explicit FALSE — not NULL — is what lets a
                //    reader keep max-side range pruning (unknown makes the NaN guard fail open).
                //  - non-float column: contains_nan is not applicable → SQL NULL.
                val isFloat = DucklakeStatTypes.isFloatType(columnTypes[columnStats.columnId])
                r.setContainsNan(if (isFloat) columnStats.containsNan else null)

                // Float min/max EXCLUDE NaN, and NaN sorts above every value. When a float file
                // contains NaN its recorded max is not a true upper bound, so — like upstream —
                // we do not persist min/max at all for that file/column (leave them SQL NULL);
                // the bound is genuinely unknown rather than a misleading finite value.
                if (isFloat && columnStats.containsNan == true) {
                    r.setMinValue(null)
                    r.setMaxValue(null)
                }
                else {
                    // Upstream StatsToString: a value containing NUL is stored as NULL (PostgreSQL
                    // rejects NUL in text; the bound is simply unknown then).
                    r.setMinValue(statText(columnStats.minValue))
                    r.setMaxValue(statText(columnStats.maxValue))
                }
                fileColumnStatsRecords.add(r)
            }

            runningRowId += fragment.recordCount
            totalRecords += fragment.recordCount
            totalFileSize += fragment.fileSizeBytes
        }

        // Name-map rows must land before the data_file rows that reference them via
        // mapping_id (no FK in upstream's schema, but kept in order for readability
        // and to make crash recovery deterministic).
        if (columnMappingRecords.isNotEmpty()) {
            ctx.batchInsert(columnMappingRecords).execute()
        }
        if (nameMappingRecords.isNotEmpty()) {
            ctx.batchInsert(nameMappingRecords).execute()
        }
        if (dataFileRecords.isNotEmpty()) {
            ctx.batchInsert(dataFileRecords).execute()
        }
        if (partitionValueRecords.isNotEmpty()) {
            ctx.batchInsert(partitionValueRecords).execute()
        }
        if (fileColumnStatsRecords.isNotEmpty()) {
            ctx.batchInsert(fileColumnStatsRecords).execute()
        }

        // Insert or update ducklake_table_stats (no PK/UNIQUE → can't use ON CONFLICT). See
        // InsertMode for which counters each mode touches.
        val countRecords = mode != InsertMode.FLUSH
        val advanceRowIds = mode == InsertMode.INSERT
        if (existingStats != null) {
            // Relative (`col = col + n`) rather than read-modify-write with the values loaded above:
            // the snapshot PK forces a retry on a concurrent commit anyway, but relative updates
            // also make the row correct under REPEATABLE READ (MySQL) and against an analyzeTable
            // running in parallel. next_row_id is the exception — the allocated row_id_start values
            // above were derived from the read value, so it MUST stay consistent with them.
            val fileSize = DSL.coalesce(tabstats.FILE_SIZE_BYTES, DSL.inline(0L))
            var upd = ctx.update(tabstats)
                .set(tabstats.FILE_SIZE_BYTES, fileSize.plus(totalFileSize))
            if (countRecords) {
                val recordCount = DSL.coalesce(tabstats.RECORD_COUNT, DSL.inline(0L))
                upd = upd.set(tabstats.RECORD_COUNT, recordCount.plus(totalRecords))
            }
            if (advanceRowIds) {
                upd = upd.set(tabstats.NEXT_ROW_ID, initialRowId + totalRecords)
            }
            metadata.execute(ctx, upd.where(tabstats.TABLE_ID.eq(tableId)))
        }
        else {
            // No prior stats. For a flush this is unexpected (existing rows imply stats
            // exist), but stay safe: record the rows once and set the allocator past their ids.
            ctx.insertInto(tabstats)
                .set(tabstats.TABLE_ID, tableId)
                .set(tabstats.RECORD_COUNT, totalRecords)
                .set(tabstats.NEXT_ROW_ID, initialRowId + totalRecords)
                .set(tabstats.FILE_SIZE_BYTES, totalFileSize)
                .execute()
        }

        // Include stored columns even when the new files omit their statistics. Otherwise their
        // old bounds would silently describe only a subset of the resulting table.
        val existingColumnStats = loadExistingColumnStats(tx, tableId)
        val columnIds = existingColumnStats.keys + fragments.flatMap { it.columnStats.map { stats -> stats.columnId } }
        val columnAggregates = columnIds.associateWith { AggregatedColumnStats(columnTypes[it]) }
        for (fragment in fragments) {
            val statsByColumn = fragment.columnStats.groupBy { it.columnId }
            for ((columnId, aggregate) in columnAggregates) {
                val contributions = statsByColumn[columnId]
                if (contributions == null) aggregate.merge(null, fragment.recordCount)
                else contributions.forEach { aggregate.merge(it, fragment.recordCount) }
            }
        }

        val insertRecords: MutableList<DucklakeTableColumnStatsRecord> = mutableListOf()
        for ((columnId, agg) in columnAggregates) {
            val existing = existingColumnStats[columnId]
            if (existing != null) {
                agg.mergeExisting(existing)
                val key = tabcolst.TABLE_ID.eq(tableId).and(tabcolst.COLUMN_ID.eq(columnId))
                if (!agg.canPublish) {
                    // NULL bounds reload as empty in upstream FromGlobalStats. Omit the row so
                    // neither a native INSERT nor a later JVM INSERT can reseed it from new data.
                    metadata.execute(ctx, ctx.deleteFrom(tabcolst).where(key))
                }
                else {
                    metadata.execute(ctx, ctx.update(tabcolst)
                        .set(tabcolst.MIN_VALUE, agg.minValue)
                        .set(tabcolst.MAX_VALUE, agg.maxValue)
                        .set(tabcolst.CONTAINS_NULL, agg.containsNull)
                        .set(tabcolst.CONTAINS_NAN, agg.containsNan)
                        .where(key))
                }
            }
            else if (initializeColumnStats && agg.canPublish) {
                // Only the first table insert proves this batch covers all prior data. For an
                // initialized table, ANALYZE/rewrite must prove full coverage before recreating a row.
                val r = ctx.newRecord(tabcolst)
                r.setTableId(tableId)
                r.setColumnId(columnId)
                r.setContainsNull(agg.containsNull)
                r.setContainsNan(agg.containsNan)
                r.setMinValue(agg.minValue)
                r.setMaxValue(agg.maxValue)
                insertRecords.add(r)
            }
        }
        if (insertRecords.isNotEmpty()) {
            ctx.batchInsert(insertRecords).execute()
        }
        return dataFileRecords.map { it.dataFileId }
    }

    private fun corrupt(message: String): Nothing =
        throw DucklakeCatalogCorruptionException(message)

    private fun validateWriteFragments(tableId: Long, fragments: List<DucklakeWriteFragment>): Pair<Long, Long> {
        var totalRecords = 0L
        var totalFileSize = 0L
        for (fragment in fragments) {
            if (fragment.recordCount < 0 || fragment.fileSizeBytes < 0) {
                invalidOperation(
                    "Write fragment ${fragment.path}: recordCount (${fragment.recordCount}) and " +
                        "fileSizeBytes (${fragment.fileSizeBytes}) must be nonnegative",
                )
            }
            if (fragment.recordCount > Long.MAX_VALUE - totalRecords) {
                invalidOperation("Write batch for table $tableId overflows record_count at ${fragment.path}")
            }
            if (fragment.fileSizeBytes > Long.MAX_VALUE - totalFileSize) {
                invalidOperation("Write batch for table $tableId overflows file_size_bytes at ${fragment.path}")
            }
            totalRecords += fragment.recordCount
            totalFileSize += fragment.fileSizeBytes
        }
        return totalRecords to totalFileSize
    }

    private fun resolveRowIdStartAndValidateStats(
        ctx: DSLContext,
        tableId: Long,
        mode: InsertMode,
        preservedRowIdStart: Long?,
        existingStats: DucklakeTableStatsRecord?,
        batchRecords: Long,
        batchFileSize: Long,
    ): Long {
        if (mode == InsertMode.FLUSH) {
            val start = requireNotNull(preservedRowIdStart) { "FLUSH requires preservedRowIdStart" }
            TableRowIdAllocator.requireNextRowId(ctx, reads, tableId, existingStats, "flush", allowFreshEmpty = false)
            if (start < 0 || batchRecords > Long.MAX_VALUE - start) {
                invalidOperation("Flush for table $tableId overflows row_id range starting at $start")
            }
            checkExistingStatsOverflow(tableId, existingStats!!, batchRecords, batchFileSize, countRecords = false)
            return start
        }
        val operation = if (mode == InsertMode.REWRITE) "rewrite" else "insert into"
        val baseNextRowId = TableRowIdAllocator.requireNextRowId(
            ctx, reads, tableId, existingStats, operation, allowFreshEmpty = mode == InsertMode.INSERT,
        )
        if (mode == InsertMode.INSERT && batchRecords > Long.MAX_VALUE - baseNextRowId) {
            invalidOperation(
                "Cannot insert $batchRecords row(s) into table $tableId: " +
                    "next_row_id allocator ($baseNextRowId) would overflow Long.MAX_VALUE",
            )
        }
        if (existingStats != null) {
            checkExistingStatsOverflow(tableId, existingStats, batchRecords, batchFileSize, countRecords = true)
            if (mode == InsertMode.INSERT) {
                TableRowIdAllocator.assertAllocatorNotConflictingWithKnownFiles(
                    ctx, reads, tableId, baseNextRowId, batchRecords = batchRecords,
                )
            }
        }
        return baseNextRowId
    }

    private fun checkExistingStatsOverflow(
        tableId: Long,
        existingStats: DucklakeTableStatsRecord,
        batchRecords: Long,
        batchFileSize: Long,
        countRecords: Boolean,
    ) {
        if (countRecords) {
            val existingRecords = existingStats.recordCount
            if (existingRecords != null && existingRecords >= 0 && batchRecords > Long.MAX_VALUE - existingRecords) {
                invalidOperation(
                    "Write batch for table $tableId overflows record_count ($existingRecords + $batchRecords)",
                )
            }
        }
        val existingFileSize = existingStats.fileSizeBytes
        if (existingFileSize != null && existingFileSize >= 0 && batchFileSize > Long.MAX_VALUE - existingFileSize) {
            invalidOperation(
                "Write batch for table $tableId overflows file_size_bytes ($existingFileSize + $batchFileSize)",
            )
        }
    }

    /**
     * Walks a [DucklakeNameMap] entry tree and emits one
     * `ducklake_name_mapping` row per node. Children point at their parent's
     * column_id (allocated here) so a reader can reconstruct the tree from the flat
     * rows. Mirrors upstream's `DuckLakeNameMapEntry` → row flattening in
     * `DuckLakeTransaction::AppendFiles` (via `WriteNameMap`).
     *
     * `column_id` is per-`mapping_id` (not global), so each top-level
     * invocation starts a fresh `long[1]` counter.
     */
    private fun addNameMappingRows(
        sink: MutableList<DucklakeNameMappingRecord>,
        mappingId: Long,
        entries: List<DucklakeNameMapEntry>,
        parentColumnId: Long?,
    ) {
        appendNameMappingRows(sink, mappingId, entries, parentColumnId, longArrayOf(1L))
    }

    private fun appendNameMappingRows(
        sink: MutableList<DucklakeNameMappingRecord>,
        mappingId: Long,
        entries: List<DucklakeNameMapEntry>,
        parentColumnId: Long?,
        nextColumnId: LongArray,
    ) {
        for (entry in entries) {
            val columnId = nextColumnId[0]++
            val r = DucklakeNameMappingRecord()
            r.setMappingId(mappingId)
            r.setColumnId(columnId)
            r.setSourceName(entry.sourceName)
            r.setTargetFieldId(entry.targetFieldId)
            r.setParentColumn(parentColumnId)
            // DuckDB's GetColumnMappings reader crashes on SQL NULL for is_partition —
            // the column's DDL has DEFAULT false, and upstream always writes a literal bool.
            // Mirror that contract: TRUE for hive-partition entries, FALSE for regular ones.
            r.setIsPartition(entry.isPartition)
            sink.add(r)
            if (entry.children.isNotEmpty()) {
                appendNameMappingRows(sink, mappingId, entry.children, columnId, nextColumnId)
            }
        }
    }

    override fun commitDelete(tableId: Long, deleteFragments: List<DucklakeDeleteFragment>, readSnapshotId: Long) {
        commitDeleteInternal(tableId, deleteFragments, readSnapshotId)
    }

    @Deprecated("Pass the planning read snapshot so concurrent deletes on the same data file are detected")
    override fun commitDelete(tableId: Long, deleteFragments: List<DucklakeDeleteFragment>) {
        throw DucklakeInvalidOperationException("commitDelete requires the caller's readSnapshotId")
    }

    private fun commitDeleteInternal(
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        readSnapshotId: Long,
    ) {
        requireFileWritesSupported()
        if (deleteFragments.isEmpty()) {
            return
        }

        executeWriteTransaction("delete from table $tableId", registersFiles = true) { tx ->
            applyDeleteFragments(tx, tableId, deleteFragments, readSnapshotId)
            tx.recordChange(WriteChange.DeletedFromTable(tableId, referencedDataFileIds(deleteFragments)))
        }
    }

    override fun commitMerge(
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        insertFragments: List<DucklakeWriteFragment>,
        readSnapshotId: Long,
    ) {
        commitMergeInternal(tableId, deleteFragments, insertFragments, readSnapshotId)
    }

    @Deprecated("Pass the planning read snapshot so concurrent deletes on the same data file are detected")
    override fun commitMerge(
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        insertFragments: List<DucklakeWriteFragment>,
    ) {
        throw DucklakeInvalidOperationException("commitMerge requires the caller's readSnapshotId")
    }

    private fun commitMergeInternal(
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        insertFragments: List<DucklakeWriteFragment>,
        readSnapshotId: Long,
    ) {
        requireFileWritesSupported()
        if (deleteFragments.isEmpty() && insertFragments.isEmpty()) {
            return
        }

        executeWriteTransaction("merge into table $tableId", registersFiles = true) { tx ->
            assertValidReadSnapshot(tx, readSnapshotId, "merge into table $tableId")
            if (deleteFragments.isNotEmpty()) {
                applyDeleteFragments(tx, tableId, deleteFragments, readSnapshotId)
                tx.recordChange(WriteChange.DeletedFromTable(tableId, referencedDataFileIds(deleteFragments)))
            }
            if (insertFragments.isNotEmpty()) {
                applyInsertFragments(tx, tableId, insertFragments)
                tx.recordChange(WriteChange.InsertedIntoTable(tableId, referencedColumnIds(insertFragments)))
            }
        }
    }

    override fun rewriteDataFiles(
        tableId: Long,
        sourceDataFileIds: Set<Long>,
        fragments: List<DucklakeWriteFragment>,
        readSnapshotId: Long,
    ) {
        requireFileWritesSupported()
        if (sourceDataFileIds.isEmpty() || fragments.isEmpty()) {
            return
        }
        executeWriteTransaction("rewrite data files for table $tableId", registersFiles = true) { tx ->
            val ctx = tx.dsl()
            val currentSnapshotId = tx.getCurrentSnapshotId()
            assertValidReadSnapshot(tx, readSnapshotId, "rewrite data files for table $tableId")
            assertActiveDataFilesVisibleAtRead(
                tx,
                tableId,
                sourceDataFileIds,
                readSnapshotId,
                "rewrite data files for table $tableId",
                checkPartialMax = true,
            )
            val rewriteChange = WriteChange.RewriteDelete(tableId, sourceDataFileIds)
            if (currentSnapshotId > readSnapshotId) {
                // Rewritten files and stats describe readSnapshotId. Run the conflict matrix across
                // the caller's read→commit gap on every attempt, not merely from
                // transactionStartSnapshotId (captured after materialization).
                runConflictMatrix(ctx, listOf(rewriteChange), readSnapshotId, currentSnapshotId)
            }
            assertNoSchemaChangeAfterRead(tx, tableId, readSnapshotId)
            assertNoNewerDeleteOnRewriteSources(tx, sourceDataFileIds, readSnapshotId)
            val inlined = "ducklake_inlined_delete_$tableId"
            if (reads.dynamicTableExists(ctx, inlined)) {
                RewriteInlinedDeleteGuard.check(ctx, metadata, inlined, sourceDataFileIds, readSnapshotId)
            }
            val retired = sumActiveSourceStats(tx, tableId, sourceDataFileIds)

            // Register the merged file(s): begin = newSnapshotId, ordinary (no partial_max), with
            // NULL row_id_start. Embedded absolute IDs preserve gaps and reordered source rows;
            // the source minima cannot describe a contiguous range in these output files.
            // This also bumps table_stats record_count/file_size UP by the merged amounts and widens
            // the per-column table stats (a no-op since merged ⊆ source range).
            applyInsertFragments(tx, tableId, fragments, InsertMode.REWRITE)
            endSnapshotRewriteSources(tx, tableId, sourceDataFileIds)
            netRewriteStats(tx, tableId, retired)

            // Upstream's `rewrite_delete` compaction kind: LogicalConflictCheck verifies the sources
            // are still active at commit (stale-read aborts non-retryably); ConflictMatrix aborts on a
            // concurrent drop / alter / delete / compaction of the table.
            tx.recordChange(rewriteChange)
        }
    }

    override fun rewriteDataFilesPartial(
        tableId: Long,
        sourceDataFileIds: Set<Long>,
        mergedFiles: List<PartialMergedFile>,
        readSnapshotId: Long,
    ) {
        requireFileWritesSupported()
        if (sourceDataFileIds.isEmpty() || mergedFiles.isEmpty()) {
            return
        }
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        executeWriteTransaction("partial-rewrite data files for table $tableId", registersFiles = true) { tx ->
            val ctx = tx.dsl()
            val currentSnapshotId = tx.getCurrentSnapshotId()
            assertValidReadSnapshot(tx, readSnapshotId, "partial-rewrite data files for table $tableId")
            validatePartialMergedFiles(tableId, mergedFiles, readSnapshotId)
            val mergeChange = WriteChange.MergeAdjacent(tableId, sourceDataFileIds)
            if (currentSnapshotId > readSnapshotId) {
                // Rewritten files and stats describe readSnapshotId. Run the conflict matrix across
                // the caller's read→commit gap on every attempt, not merely from
                // transactionStartSnapshotId (captured after materialization).
                runConflictMatrix(ctx, listOf(mergeChange), readSnapshotId, currentSnapshotId)
            }
            assertNoSchemaChangeAfterRead(tx, tableId, readSnapshotId)
            // Recheck eligibility on every attempt before registering output or deleting history.
            // Applying deletes requires the ordinary, end-snapshotting rewrite instead.
            assertNoNewerDeleteOnRewriteSources(tx, sourceDataFileIds, readSnapshotId)
            val inlined = "ducklake_inlined_delete_$tableId"
            if (reads.dynamicTableExists(ctx, inlined)) {
                RewriteInlinedDeleteGuard.check(ctx, metadata, inlined, sourceDataFileIds, readSnapshotId)
            }
            val eligibleSources = assertPartialRewriteSourcesEligible(tx, tableId, sourceDataFileIds, readSnapshotId)
            validatePartialRewriteOutputs(ctx, tableId, eligibleSources, mergedFiles)
            val retired = sumActiveSourceStats(tx, tableId, sourceDataFileIds)

            for (merged in mergedFiles) {
                val insertedId = applyInsertFragments(tx, tableId, listOf(merged.fragment), InsertMode.REWRITE).single()
                // Back-date the just-registered merged file to begin = MIN row snapshot + tag it
                // partial (partial_max = MAX row snapshot); rows newer than a time-travel read are
                // filtered via the file's _ducklake_internal_snapshot_id column.
                metadata.execute(ctx, ctx.update(file)
                    .set(file.BEGIN_SNAPSHOT, merged.beginSnapshot)
                    .set(file.PARTIAL_MAX, merged.partialMax)
                    .where(file.DATA_FILE_ID.eq(insertedId))
                    )
            }

            scheduleAndDeleteRewriteSources(tx, sourceDataFileIds)
            netRewriteStats(tx, tableId, retired)
            // Upstream's `merge_adjacent` compaction kind (see rewriteDataFiles for the conflict surface).
            tx.recordChange(mergeChange)
        }
    }

    private fun validatePartialMergedFiles(
        tableId: Long,
        mergedFiles: List<PartialMergedFile>,
        readSnapshotId: Long,
    ) {
        validateWriteFragments(tableId, mergedFiles.map { it.fragment })
        for (merged in mergedFiles) {
            if (merged.beginSnapshot < 0 || merged.beginSnapshot > merged.partialMax) {
                invalidOperation(
                    "Partial rewrite output ${merged.fragment.path}: invalid snapshot range " +
                        "[${merged.beginSnapshot}, ${merged.partialMax}]",
                )
            }
            if (merged.partialMax > readSnapshotId) {
                invalidOperation(
                    "Partial rewrite output ${merged.fragment.path}: partialMax (${merged.partialMax}) " +
                        "exceeds planning readSnapshotId ($readSnapshotId)",
                )
            }
        }
    }

    private data class PartialSourceInfo(
        val dataFileId: Long,
        val beginSnapshot: Long,
        val recordCount: Long,
        val path: String,
        val pathIsRelative: Boolean,
    )

    private fun validatePartialRewriteOutputs(
        ctx: DSLContext,
        tableId: Long,
        sources: List<PartialSourceInfo>,
        mergedFiles: List<PartialMergedFile>,
    ) {
        var sourceTotalRecords = 0L
        val rowsBySourceBegin = linkedMapOf<Long, Long>()
        for (source in sources) {
            if (source.recordCount > Long.MAX_VALUE - sourceTotalRecords) {
                corrupt("Source record_count overflows Long.MAX_VALUE for table $tableId")
            }
            sourceTotalRecords += source.recordCount
            rowsBySourceBegin[source.beginSnapshot] = (rowsBySourceBegin[source.beginSnapshot] ?: 0L) + source.recordCount
        }
        val outputTotalRecords = mergedFiles.sumOf { it.fragment.recordCount }
        if (outputTotalRecords != sourceTotalRecords) {
            invalidOperation(
                "Partial rewrite for table $tableId: output record count ($outputTotalRecords) must equal " +
                    "source record count ($sourceTotalRecords)",
            )
        }
        val nonEmptyBegins = rowsBySourceBegin.filterValues { it > 0L }.keys
        val allowedEndpoints = if (nonEmptyBegins.isNotEmpty()) nonEmptyBegins else rowsBySourceBegin.keys
        validatePartialOutputRangesAndCardinalities(tableId, mergedFiles, rowsBySourceBegin, nonEmptyBegins, allowedEndpoints)
        validatePartialOutputPaths(ctx, tableId, sources, mergedFiles)
    }

    private data class PartialOutputDemand(val begin: Long, val end: Long, val remaining: Long)

    private fun validatePartialOutputRangesAndCardinalities(
        tableId: Long,
        mergedFiles: List<PartialMergedFile>,
        rowsBySourceBegin: Map<Long, Long>,
        nonEmptyBegins: Set<Long>,
        allowedEndpoints: Set<Long>,
    ) {
        for (merged in mergedFiles) {
            val count = merged.fragment.recordCount
            if (nonEmptyBegins.isNotEmpty() && count <= 0L) {
                invalidOperation(
                    "Partial rewrite output ${merged.fragment.path}: recordCount ($count) must be positive",
                )
            }
            if (merged.beginSnapshot !in allowedEndpoints || merged.partialMax !in allowedEndpoints) {
                invalidOperation(
                    "Partial rewrite output ${merged.fragment.path}: snapshot endpoints " +
                        "[${merged.beginSnapshot}, ${merged.partialMax}] must derive from source begin_snapshots $allowedEndpoints",
                )
            }
            if (merged.beginSnapshot < merged.partialMax && count < 2L) {
                invalidOperation(
                    "Partial rewrite output ${merged.fragment.path}: multi-snapshot range " +
                        "[${merged.beginSnapshot}, ${merged.partialMax}] requires at least 2 rows, got $count",
                )
            }
        }
        if (nonEmptyBegins.isEmpty()) return

        val supply = TreeMap<Long, Long>()
        for ((begin, rows) in rowsBySourceBegin) {
            if (rows > 0L) supply[begin] = rows
        }
        val demands = ArrayList<PartialOutputDemand>(mergedFiles.size)
        for (merged in mergedFiles) {
            val endpoints = if (merged.beginSnapshot == merged.partialMax) 1L else 2L
            reserveEndpointSupply(tableId, supply, merged.beginSnapshot)
            if (endpoints == 2L) {
                reserveEndpointSupply(tableId, supply, merged.partialMax)
            }
            val remaining = merged.fragment.recordCount - endpoints
            if (remaining > 0L) {
                demands.add(PartialOutputDemand(merged.beginSnapshot, merged.partialMax, remaining))
            }
        }
        demands.sortWith(compareBy<PartialOutputDemand>({ it.end }, { it.begin }))
        for (demand in demands) {
            consumeSupplyForInterval(tableId, supply, demand)
        }
    }

    private fun reserveEndpointSupply(tableId: Long, supply: TreeMap<Long, Long>, endpoint: Long) {
        val available = supply[endpoint] ?: 0L
        if (available < 1L) {
            invalidOperation(
                "Partial rewrite for table $tableId: insufficient source rows at begin_snapshot $endpoint " +
                    "to satisfy output endpoints",
            )
        }
        if (available == 1L) supply.remove(endpoint) else supply[endpoint] = available - 1L
    }

    private fun consumeSupplyForInterval(tableId: Long, supply: TreeMap<Long, Long>, demand: PartialOutputDemand) {
        var need = demand.remaining
        while (need > 0L) {
            val entry = supply.ceilingEntry(demand.begin)
            if (entry == null || entry.key > demand.end) {
                invalidOperation(
                    "Partial rewrite for table $tableId: output intervals cannot be feasibly assigned " +
                        "from source row counts (unmet demand in [${demand.begin}, ${demand.end}])",
                )
            }
            val take = minOf(need, entry.value)
            need -= take
            if (take == entry.value) supply.remove(entry.key) else supply[entry.key] = entry.value - take
        }
    }

    private fun validatePartialOutputPaths(
        ctx: DSLContext,
        tableId: Long,
        sources: List<PartialSourceInfo>,
        mergedFiles: List<PartialMergedFile>,
    ) {
        val tableDataPath = resolveTableDataPathSafe(ctx, tableId)
        val sourceCandidates = sources
            .flatMap { candidateFilePaths(it.path, it.pathIsRelative, tableDataPath) }
            .toSet()
        val seenOutputs = linkedSetOf<String>()
        for (merged in mergedFiles) {
            val candidates = candidateFilePaths(merged.fragment.path, merged.fragment.pathIsRelative, tableDataPath)
            if (candidates.any { it in sourceCandidates }) {
                invalidOperation("Partial rewrite output ${merged.fragment.path} reuses a retired source path")
            }
            if (candidates.any { it in seenOutputs }) {
                invalidOperation("Duplicate partial rewrite output path ${merged.fragment.path}")
            }
            seenOutputs.addAll(candidates)
        }
        FlushInlinedPathValidator.rejectQueuedOutputs(ctx, reads, seenOutputs)
    }

    /** Partial output replaces all source history, so its sources must be active, non-partial and delete-free. */
    private fun assertPartialRewriteSourcesEligible(
        tx: DucklakeWriteTransaction,
        tableId: Long,
        sourceDataFileIds: Set<Long>,
        readSnapshotId: Long,
    ): List<PartialSourceInfo> {
        val ctx = tx.dsl()
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val sources = ctx.select(
            file.DATA_FILE_ID,
            file.BEGIN_SNAPSHOT,
            file.PARTIAL_MAX,
            file.RECORD_COUNT,
            file.PATH,
            file.PATH_IS_RELATIVE,
        )
            .from(file)
            .where(file.TABLE_ID.eq(tableId))
            .and(file.DATA_FILE_ID.`in`(sourceDataFileIds))
            .and(activeAt(file, tx.getCurrentSnapshotId()))
            .fetch()
        val active = sources.mapNotNull { it.get(file.DATA_FILE_ID) }.toSet()
        val missing = sourceDataFileIds.filterNot { it in active }
        if (missing.isNotEmpty()) {
            throw LogicalConflictException(
                "Failed to partial-rewrite data files for table $tableId: source data_file_id(s) $missing " +
                    "are no longer active (a concurrent DROP/compaction removed them). Not retried.")
        }
        val sourceInfos = sources.map { row ->
            val id = row.get(file.DATA_FILE_ID) ?: corrupt("Missing data_file_id on partial-rewrite source")
            val begin = row.get(file.BEGIN_SNAPSHOT)
            if (begin == null || begin < 0) {
                corrupt("Invalid begin_snapshot ($begin) on partial-rewrite source $id for table $tableId")
            }
            val records = row.get(file.RECORD_COUNT)
            if (records == null || records < 0) {
                corrupt("Invalid record_count ($records) on partial-rewrite source $id for table $tableId")
            }
            val path = row.get(file.PATH) ?: corrupt("Missing path on partial-rewrite source $id for table $tableId")
            PartialSourceInfo(id, begin, records, path, row.get(file.PATH_IS_RELATIVE) == true)
        }
        if (sourceInfos.any { it.beginSnapshot > readSnapshotId }) {
            invalidOperation(
                "Cannot partial-rewrite table $tableId: source data file begin_snapshot exceeds " +
                    "planning readSnapshotId $readSnapshotId",
            )
        }
        // Any delete-file history matters, not only the currently active delete file (upstream
        // merge-adjacent eligibility). A live-only replacement cannot represent earlier deleted rows.
        val deleteFile = DUCKLAKE_DELETE_FILE.`as`("del")
        val inlinedName = "ducklake_inlined_delete_$tableId"
        val inlinedFileId = DSL.field(DSL.name("file_id"), Long::class.javaObjectType)
        val ineligibleReason = when {
            sources.any { it.get(file.PARTIAL_MAX) != null } -> "sources must be non-partial (partial_max IS NULL)"
            ctx.fetchExists(
                ctx.selectOne().from(deleteFile).where(deleteFile.DATA_FILE_ID.`in`(sourceDataFileIds)),
            ) -> "sources have delete-file history"
            reads.dynamicTableExists(ctx, inlinedName) && ctx.fetchExists(
                ctx.selectOne().from(DSL.table(DSL.name(inlinedName))).where(inlinedFileId.`in`(sourceDataFileIds)),
            ) -> "sources have inlined deletions"
            else -> null
        }
        if (ineligibleReason != null) {
            invalidOperation(
                "Cannot partial-rewrite table $tableId: $ineligibleReason. " +
                    "Use rewriteDataFiles instead to preserve snapshot history.",
            )
        }
        return sourceInfos
    }

    /**
     * Schedule the source data files AND their delete files for physical deletion (immediate
     * reclaim, age-limited cleanup), then delete every catalog row keyed by the source data_file_ids
     * (data file, column/variant stats, partition values, delete files). Mirrors WriteMergeAdjacent.
     */
    private fun scheduleAndDeleteRewriteSources(tx: DucklakeWriteTransaction, sourceDataFileIds: Set<Long>) {
        val ctx = tx.dsl()
        val cache = HashMap<Long, String?>()
        val cleanup = JdbcDucklakeCleanupQueries(ctx, metadata)
        val dataFiles = findRewriteSourceFiles(ctx, DUCKLAKE_DATA_FILE.DATA_FILE_ID, DUCKLAKE_DATA_FILE.TABLE_ID,
            DUCKLAKE_DATA_FILE.PATH, DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE, sourceDataFileIds)
        val delFiles = findRewriteSourceFiles(ctx, DUCKLAKE_DELETE_FILE.DELETE_FILE_ID, DUCKLAKE_DELETE_FILE.TABLE_ID,
            DUCKLAKE_DELETE_FILE.PATH, DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE,
            sourceDataFileIds, DUCKLAKE_DELETE_FILE.DATA_FILE_ID)
        for (f in dataFiles + delFiles) {
            cleanup.scheduleFile(f, cache)
        }
        fun deleteRows(table: Table<*>, dataFileId: Field<Long?>) {
            metadata.execute(ctx, ctx.deleteFrom(table).where(dataFileId.`in`(sourceDataFileIds)))
        }
        deleteRows(DUCKLAKE_FILE_COLUMN_STATS, DUCKLAKE_FILE_COLUMN_STATS.DATA_FILE_ID)
        deleteRows(DUCKLAKE_FILE_VARIANT_STATS, DUCKLAKE_FILE_VARIANT_STATS.DATA_FILE_ID)
        deleteRows(DUCKLAKE_FILE_PARTITION_VALUE, DUCKLAKE_FILE_PARTITION_VALUE.DATA_FILE_ID)
        deleteRows(DUCKLAKE_DELETE_FILE, DUCKLAKE_DELETE_FILE.DATA_FILE_ID)
        deleteRows(DUCKLAKE_DATA_FILE, DUCKLAKE_DATA_FILE.DATA_FILE_ID)
    }

    private fun findRewriteSourceFiles(
        ctx: DSLContext,
        idField: org.jooq.TableField<*, Long>,
        tableIdField: org.jooq.TableField<*, Long>,
        pathField: org.jooq.TableField<*, String>,
        pathRelField: org.jooq.TableField<*, Boolean>,
        sourceDataFileIds: Set<Long>,
        keyField: org.jooq.TableField<*, Long> = idField,
    ): List<DeadFile> =
        ctx.select(idField, tableIdField, pathField, pathRelField)
            .from(idField.table)
            .where(keyField.`in`(sourceDataFileIds))
            .fetch { DeadFile(it.value1(), it.value2(), it.value3(), it.value4() ?: false) }

    /**
     * Aborts (non-retryably) if any of [dataFileIds] has a delete file the caller could not have seen
     * at [readSnapshotId]: `begin_snapshot > readSnapshotId`, or — upstream's consolidated shape,
     * which keeps the OLD begin and re-points the row at a new file — `partial_max > readSnapshotId`.
     * The caller's cumulative delete file would supersede it and resurrect its deletions. Not
     * retried: the fragments were built from the stale read and would fail identically.
     */
    private fun assertNoDeleteNewerThanRead(ctx: DSLContext, dataFileIds: Set<Long>, readSnapshotId: Long) {
        if (dataFileIds.isEmpty()) {
            return
        }
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val contended: Set<Long> = ctx.select(delfile.DATA_FILE_ID)
            .from(delfile)
            .where(delfile.DATA_FILE_ID.`in`(dataFileIds))
            .and(delfile.BEGIN_SNAPSHOT.gt(readSnapshotId).or(delfile.PARTIAL_MAX.gt(readSnapshotId)))
            .fetchSet(delfile.DATA_FILE_ID)
        if (contended.isNotEmpty()) {
            throw LogicalConflictException(
                "Transaction conflict - attempting to delete from data_file_id(s) " + TreeSet(contended) +
                    " - but another transaction wrote delete files for the same data files after this " +
                    "operation read them (read snapshot $readSnapshotId). Committing would supersede " +
                    "those deletions with a delete file that does not contain them; re-plan from the " +
                    "current snapshot. This conflict is not retried.",
            )
        }
    }

    /**
     * Independent schema-history guard for compaction ([rewriteDataFiles] /
     * [rewriteDataFilesPartial]): native DuckDB's `ducklake_expire_snapshots` deletes
     * `ducklake_snapshot_changes` rows for expired snapshots, so an expired `ALTER TABLE` marker in
     * `(readSnapshotId, currentSnapshotId]` would otherwise slip past [ConflictMatrix]. Bounded
     * `LIMIT 1` probes on `ducklake_column`, `ducklake_partition_info`, and
     * `ducklake_schema_versions` catch any schema or partition evolution for [tableId] after
     * [readSnapshotId] regardless of change-log retention.
     */
    private fun assertNoSchemaChangeAfterRead(tx: DucklakeWriteTransaction, tableId: Long, readSnapshotId: Long) {
        val ctx = tx.dsl()
        val col = DUCKLAKE_COLUMN.`as`("col")
        val part = DUCKLAKE_PARTITION_INFO.`as`("part")
        val schver = DUCKLAKE_SCHEMA_VERSIONS.`as`("schver")
        val changedTable = when {
            metadata.fetchOne(
                ctx,
                ctx.selectOne()
                    .from(col)
                    .where(col.TABLE_ID.eq(tableId))
                    .and(col.BEGIN_SNAPSHOT.gt(readSnapshotId).or(col.END_SNAPSHOT.gt(readSnapshotId)))
                    .limit(1),
            ) != null -> "ducklake_column"
            metadata.fetchOne(
                ctx,
                ctx.selectOne()
                    .from(part)
                    .where(part.TABLE_ID.eq(tableId))
                    .and(part.BEGIN_SNAPSHOT.gt(readSnapshotId).or(part.END_SNAPSHOT.gt(readSnapshotId)))
                    .limit(1),
            ) != null -> "ducklake_partition_info"
            metadata.fetchOne(
                ctx,
                ctx.selectOne()
                    .from(schver)
                    .where(schver.TABLE_ID.eq(tableId))
                    .and(schver.BEGIN_SNAPSHOT.gt(readSnapshotId))
                    .limit(1),
            ) != null -> "ducklake_schema_versions"
            else -> null
        }
        if (changedTable != null) {
            throw LogicalConflictException(
                "Transaction conflict - attempting to compact table (id=$tableId) - but another " +
                    "transaction altered its schema/partition metadata ($changedTable) after read " +
                    "snapshot $readSnapshotId. This conflict is not retried (re-running with the " +
                    "same payload would fail identically).",
            )
        }
    }

    /**
     * Stale-read guard for [rewriteDataFiles]: a concurrent DELETE/MERGE attaches a delete file to a
     * source WITHOUT end-snapshotting the data file, so the `DeletedFromTable` active-file check
     * would miss it and the pre-built merged file (which didn't apply that delete) would resurrect
     * the deleted rows. Abort non-retryably if any delete file on a source is newer than the
     * snapshot the caller read at. Runs inside the action so it re-checks on every retry.
     */
    private fun assertNoNewerDeleteOnRewriteSources(
        tx: DucklakeWriteTransaction,
        sourceDataFileIds: Set<Long>,
        readSnapshotId: Long,
    ) {
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        // Same predicate as assertNoDeleteNewerThanRead: begin_snapshot alone misses upstream's
        // consolidated delete files, which keep the OLD begin and record the newest deletion
        // snapshot in partial_max.
        val hasNewerDelete: Boolean = tx.dsl().fetchExists(
            DSL.selectOne()
                .from(delfile)
                .where(delfile.DATA_FILE_ID.`in`(sourceDataFileIds))
                .and(delfile.BEGIN_SNAPSHOT.gt(readSnapshotId).or(delfile.PARTIAL_MAX.gt(readSnapshotId))),
        )
        if (hasNewerDelete) {
            throw LogicalConflictException(
                "Failed to rewrite data files: a concurrent commit added a delete file to a " +
                    "compaction source after this operation read it (read snapshot $readSnapshotId). " +
                    "The merged file would resurrect the newly-deleted rows; re-running with the " +
                    "same merged payload would fail identically, so this conflict is not retried.",
            )
        }
    }

    /**
     * Gross `record_count` and `file_size_bytes` of the active source files
     * about to be retired.
     */
    private data class RetiredSourceStats(val recordCount: Long, val fileSizeBytes: Long)

    private fun sumActiveSourceStats(
        tx: DucklakeWriteTransaction,
        tableId: Long,
        sourceDataFileIds: Set<Long>,
    ): RetiredSourceStats {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        var records = 0L
        var bytes = 0L
        tx.dsl().select(file.RECORD_COUNT, file.FILE_SIZE_BYTES)
            .from(file)
            .where(file.TABLE_ID.eq(tableId))
            .and(file.DATA_FILE_ID.`in`(sourceDataFileIds))
            .and(file.END_SNAPSHOT.isNull)
            .fetch()
            .forEach { r ->
                records += orZero(r.get(file.RECORD_COUNT))
                bytes += orZero(r.get(file.FILE_SIZE_BYTES))
            }
        return RetiredSourceStats(records, bytes)
    }

    private fun endSnapshotRewriteSources(tx: DucklakeWriteTransaction, tableId: Long, sourceDataFileIds: Set<Long>) {
        val ctx = tx.dsl()
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val newSnapshotId = tx.getNewSnapshotId()
        metadata.execute(
            ctx,
            ctx.update(delfile)
                .set(delfile.END_SNAPSHOT, newSnapshotId)
                .where(delfile.DATA_FILE_ID.`in`(sourceDataFileIds))
                .and(delfile.END_SNAPSHOT.isNull),
        )
        metadata.execute(
            ctx,
            ctx.update(file)
                .set(file.END_SNAPSHOT, newSnapshotId)
                .where(file.TABLE_ID.eq(tableId))
                .and(file.DATA_FILE_ID.`in`(sourceDataFileIds))
                .and(file.END_SNAPSHOT.isNull),
        )
    }

    /**
     * Bring `ducklake_table_stats` in line with the post-rewrite file set: `record_count` is the GROSS
     * row count of the active data files (see [applyDeleteFragments]), so it drops by the retired
     * sources' gross rows ([applyInsertFragments] already added the merged files' rows), and
     * `file_size_bytes` drops by the retired bytes. Then the per-column global stats are rebuilt from
     * the surviving files' per-file stats — the retired sources may have held the only rows at a
     * bound, and a rewrite that dropped their deleted rows can leave `record_count == net`, at which
     * point DuckDB trusts those bounds as exact. With live inlined rows, suppress global column
     * stats instead: unlike upstream RecomputeGlobalStatsAfterRewrite, this client cannot fold
     * their values into the file aggregate. GREATEST(0, …) defends against underflow if stats were
     * ever inconsistent with the file ledger.
     */
    private fun netRewriteStats(tx: DucklakeWriteTransaction, tableId: Long, retired: RetiredSourceStats) {
        val tabstats = DUCKLAKE_TABLE_STATS.`as`("tabstats")
        metadata.execute(tx.dsl(), tx.dsl().update(tabstats)
            .set(
                tabstats.RECORD_COUNT,
                DSL.greatest(DSL.inline(0L), tabstats.RECORD_COUNT.minus(retired.recordCount)),
            )
            .set(
                tabstats.FILE_SIZE_BYTES,
                DSL.greatest(DSL.inline(0L), tabstats.FILE_SIZE_BYTES.minus(retired.fileSizeBytes)),
            )
            .where(tabstats.TABLE_ID.eq(tableId))
            )
        statistics.recomputeTableColumnStats(tx.dsl(), tableId, tx.getNewSnapshotId(), tx.getSchemaVersion())
    }

    /**
     * Writes [deleteFragments] as the new active delete files of their data files, superseding the
     * prior active ones. [readSnapshotId] is the snapshot the caller planned against: the union the
     * caller built only covers delete files active at THAT snapshot, so any delete file that appeared
     * on a touched data file afterwards must abort the commit (see [DucklakeCatalog.commitDelete]).
     *
     * Two shapes per fragment (see [DucklakeDeleteFragment]):
     *  - snapshot-tagged (3-column): upstream v1.5 — the superseded row is DELETED and its file
     *    scheduled for removal; the new row is back-dated to the MIN embedded snapshot with
     *    `partial_max` = MAX, which must be THIS commit's snapshot;
     *  - plain (2-column): the superseded row is end-snapshotted and the new row begins now.
     *
     * `ducklake_table_stats.record_count` is deliberately NOT touched: it is the GROSS row count of
     * the table's data files (upstream MergeFileStats only ever adds; a DELETE writes no stats).
     * DuckDB treats `record_count == net live count` as "no row was ever deleted, so the cached
     * global min/max are exact" and folds SELECT MIN/MAX to them; decrementing here would keep that
     * equality true after the row holding a bound was deleted -> wrong MIN/MAX in DuckDB.
     */
    private fun assertValidReadSnapshot(tx: DucklakeWriteTransaction, readSnapshotId: Long, operation: String) {
        val current = tx.getCurrentSnapshotId()
        if (readSnapshotId < 0 || readSnapshotId > current) {
            throw DucklakeInvalidOperationException(
                "Failed to $operation: readSnapshotId $readSnapshotId is outside committed snapshot range 0..$current",
            )
        }
    }

    private fun assertActiveDataFilesVisibleAtRead(
        tx: DucklakeWriteTransaction,
        tableId: Long,
        dataFileIds: Set<Long>,
        readSnapshotId: Long,
        operation: String,
        checkPartialMax: Boolean = false,
    ) {
        if (dataFileIds.isEmpty()) return
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        for (chunk in dataFileIds.asSequence().chunked(256)) {
            val rows = tx.dsl().select(file.DATA_FILE_ID, file.BEGIN_SNAPSHOT, file.PARTIAL_MAX)
                .from(file)
                .where(file.TABLE_ID.eq(tableId))
                .and(file.DATA_FILE_ID.`in`(chunk))
                .and(activeAt(file, tx.getCurrentSnapshotId()))
                .fetch()
            for (row in rows) {
                val id = row.value1() ?: corrupt("Missing data_file_id in ducklake_data_file for table $tableId")
                val begin = row.value2() ?: corrupt("Missing begin_snapshot on data_file_id $id for table $tableId")
                if (begin < 0) {
                    corrupt("Negative begin_snapshot ($begin) on data_file_id $id for table $tableId")
                }
                if (begin > readSnapshotId) {
                    invalidOperation(
                        "Failed to $operation: data_file_id $id begin_snapshot ($begin) exceeds " +
                            "planning readSnapshotId $readSnapshotId",
                    )
                }
                if (checkPartialMax) {
                    val partialMax = row.value3()
                    if (partialMax != null && partialMax < begin) {
                        corrupt(
                            "Invalid partial_max ($partialMax < begin_snapshot $begin) " +
                                "on data_file_id $id for table $tableId",
                        )
                    }
                    if (partialMax != null && partialMax > readSnapshotId) {
                        invalidOperation(
                            "Failed to $operation: partial source data_file_id $id partial_max ($partialMax) " +
                                "exceeds planning readSnapshotId $readSnapshotId",
                        )
                    }
                }
            }
        }
    }

    private fun resolveTableDataPathSafe(ctx: DSLContext, tableId: Long): String? {
        val root = reads.globalMetadataValue("data_path", ctx) ?: return null
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val tableRow = ctx.select(tab.SCHEMA_ID, tab.PATH, tab.PATH_IS_RELATIVE).from(tab)
            .where(tab.TABLE_ID.eq(tableId)).orderBy(tab.BEGIN_SNAPSHOT.desc()).limit(1).fetchOne()
            ?: return null
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val schemaRow = ctx.select(sch.PATH, sch.PATH_IS_RELATIVE).from(sch)
            .where(sch.SCHEMA_ID.eq(tableRow.value1())).orderBy(sch.BEGIN_SNAPSHOT.desc()).limit(1).fetchOne()
        val schemaPath = resolveRelativePath(schemaRow?.value1(), schemaRow?.value2(), root)
        return resolveRelativePath(tableRow.value2(), tableRow.value3(), schemaPath)
    }

    private fun resolveRelativePath(path: String?, isRelative: Boolean?, parentPath: String): String {
        if (path.isNullOrBlank()) return parentPath
        return if (isRelative == true) joinPath(parentPath, path) else path
    }

    private fun joinPath(parent: String, child: String): String =
        if (parent.endsWith("/")) "$parent$child" else "$parent/$child"

    private fun candidateFilePaths(path: String, pathIsRelative: Boolean, tableDataPath: String?): Set<String> =
        if (pathIsRelative && tableDataPath != null) linkedSetOf(path, joinPath(tableDataPath, path))
        else linkedSetOf(path)

    private fun applyDeleteFragments(
        tx: DucklakeWriteTransaction,
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        readSnapshotId: Long,
    ) {
        assertValidReadSnapshot(tx, readSnapshotId, "delete from table $tableId")
        validateDeleteFragments(deleteFragments, tx.getNewSnapshotId(), requireCommitSnapshotMatch = false)
        val ctx = tx.dsl()
        val touchedDataFileIds: Set<Long> = deleteFragments.mapTo(HashSet()) { it.dataFileId }
        assertActiveDataFilesVisibleAtRead(
            tx, tableId, touchedDataFileIds, readSnapshotId, "delete from table $tableId",
        )
        assertNoDeleteNewerThanRead(ctx, touchedDataFileIds, readSnapshotId)
        val inlined = "ducklake_inlined_delete_$tableId"
        if (reads.dynamicTableExists(ctx, inlined)) {
            RewriteInlinedDeleteGuard.checkForDelete(ctx, metadata, inlined, touchedDataFileIds, readSnapshotId)
        }
        replaceDeleteFiles(tx, tableId, deleteFragments, requireCommitSnapshotMatch = true)
    }

    private fun replaceDeleteFiles(
        tx: DucklakeWriteTransaction,
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        requireCommitSnapshotMatch: Boolean,
        retiredEndSnapshots: Map<Long, Long> = emptyMap(),
    ) {
        validateDeleteFragments(deleteFragments, tx.getNewSnapshotId(), requireCommitSnapshotMatch)
        val ctx = tx.dsl()
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val activeByFile = validateDeleteHistoryAndPaths(tx, tableId, deleteFragments, requireCommitSnapshotMatch)
        // DuckLake's invariant is <=1 active delete file per data_file_id per snapshot; the sink
        // unions the prior-active positions with this commit's new positions into the new file, so
        // superseding the prior is correct PROVIDED the prior is the one the caller unioned (the
        // guard above).
        val (tagged, plain) = deleteFragments.partition { it.hasEmbeddedSnapshots }
        if (tagged.isNotEmpty()) {
            // Upstream DeleteOverwrittenDeleteFiles: drop the superseded rows outright and schedule
            // their files — the new back-dated file carries their positions with their snapshots.
            val cache = HashMap<Long, String?>()
            val cleanup = JdbcDucklakeCleanupQueries(ctx, metadata)
            for (superseded in tagged.mapNotNull { activeByFile[it.dataFileId] }.chunked(FlushInlinedDataValidator.PAGE_SIZE)) {
                for (old in superseded) {
                    cleanup.scheduleFile(
                        DeadFile(orZero(old.deleteFileId), tableId, old.path!!, old.pathIsRelative == true),
                        cache,
                    )
                }
                metadata.execute(
                    ctx,
                    ctx.deleteFrom(delfile)
                        .where(delfile.TABLE_ID.eq(tableId))
                        .and(delfile.DELETE_FILE_ID.`in`(superseded.map { it.deleteFileId!! })),
                )
            }
        }
        if (plain.isNotEmpty()) {
            for (chunk in plain.mapTo(LinkedHashSet()) { it.dataFileId }.chunked(FlushInlinedDataValidator.PAGE_SIZE)) {
                metadata.execute(ctx, ctx.update(delfile)
                    .set(delfile.END_SNAPSHOT, tx.getNewSnapshotId())
                    .where(delfile.TABLE_ID.eq(tableId))
                    .and(delfile.DATA_FILE_ID.`in`(chunk))
                    .and(delfile.END_SNAPSHOT.isNull)
                    )
            }
        }
        insertDeleteFileRows(tx, tableId, deleteFragments, requireCommitSnapshotMatch, retiredEndSnapshots)
    }

    private fun validateDeleteHistoryAndPaths(
        tx: DucklakeWriteTransaction,
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        requireCommitSnapshotMatch: Boolean,
    ): Map<Long, DucklakeDeleteFileRecord> {
        val ctx = tx.dsl()
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val touchedIds = deleteFragments.mapTo(HashSet()) { it.dataFileId }
        val activeByFile = linkedMapOf<Long, DucklakeDeleteFileRecord>()
        for (chunk in touchedIds.chunked(FlushInlinedDataValidator.PAGE_SIZE)) {
            val activeRows = ctx.selectFrom(delfile)
                .where(delfile.TABLE_ID.eq(tableId))
                .and(delfile.DATA_FILE_ID.`in`(chunk))
                .and(delfile.END_SNAPSHOT.isNull)
                .limit(chunk.size + 1)
                .fetch()
            for (row in activeRows) {
                val fid = row.dataFileId ?: corrupt("Missing data_file_id on active delete file for table $tableId")
                if (row.deleteFileId == null || row.path == null) corrupt("Missing delete file identity for data_file_id $fid")
                if (activeByFile.put(fid, row) != null) {
                    corrupt("Multiple active delete files exist for data_file_id $fid on table $tableId")
                }
            }
        }
        // The flush validator already checked ended intervals, retired targets and resolved paths.
        if (!requireCommitSnapshotMatch) return activeByFile
        val maxEndedByFile = mutableMapOf<Long, Long>()
        for (chunk in touchedIds.chunked(FlushInlinedDataValidator.PAGE_SIZE)) {
            maxEndedByFile.putAll(loadMaxEndedDeleteSnapshots(ctx, tableId, chunk.toSet()))
        }
        val tableDataPath = resolveTableDataPathSafe(ctx, tableId)
        val supersededPaths = activeByFile.values
            .flatMap { candidateFilePaths(it.path ?: "", it.pathIsRelative == true, tableDataPath) }
            .toSet()
        val replacementCandidates = linkedSetOf<String>()
        val commitSnapshotId = tx.getNewSnapshotId()
        for (fragment in deleteFragments) {
            val priorActive = activeByFile[fragment.dataFileId]
            validateDeleteHistoryBounds(fragment, priorActive, maxEndedByFile[fragment.dataFileId], commitSnapshotId, requireCommitSnapshotMatch)
            val candidates = candidateFilePaths(fragment.path, pathIsRelative = true, tableDataPath)
            if (candidates.any { it in supersededPaths }) {
                invalidOperation("Delete file ${fragment.path} reuses a superseded delete-file path")
            }
            replacementCandidates.addAll(candidates)
        }
        FlushInlinedPathValidator.rejectQueuedOutputs(ctx, reads, replacementCandidates)
        return activeByFile
    }

    private fun loadMaxEndedDeleteSnapshots(
        ctx: DSLContext,
        tableId: Long,
        touchedIds: Set<Long>,
    ): Map<Long, Long> {
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val badEnded = ctx.fetchExists(
            ctx.selectOne().from(delfile)
                .where(delfile.TABLE_ID.eq(tableId))
                .and(delfile.DATA_FILE_ID.`in`(touchedIds))
                .and(delfile.END_SNAPSHOT.isNotNull)
                .and(
                    delfile.BEGIN_SNAPSHOT.isNull
                        .or(delfile.BEGIN_SNAPSHOT.lt(0L))
                        .or(delfile.END_SNAPSHOT.lt(delfile.BEGIN_SNAPSHOT)),
                ),
        )
        if (badEnded) {
            corrupt("Invalid ended delete-file interval for table $tableId")
        }
        return ctx.select(delfile.DATA_FILE_ID, DSL.max(delfile.END_SNAPSHOT))
            .from(delfile)
            .where(delfile.TABLE_ID.eq(tableId))
            .and(delfile.DATA_FILE_ID.`in`(touchedIds))
            .and(delfile.END_SNAPSHOT.isNotNull)
            .groupBy(delfile.DATA_FILE_ID)
            .fetch()
            .associate { r ->
                val fid = r.value1() ?: corrupt("Missing data_file_id on ended delete file for table $tableId")
                val maxEnd = r.value2() ?: corrupt("Missing end_snapshot on ended delete file for data_file_id $fid")
                if (maxEnd < 0) corrupt("Negative end_snapshot ($maxEnd) on ended delete file for data_file_id $fid")
                fid to maxEnd
            }
    }

    private fun validateDeleteHistoryBounds(
        fragment: DucklakeDeleteFragment,
        priorActive: DucklakeDeleteFileRecord?,
        maxEndedSnapshot: Long?,
        commitSnapshotId: Long,
        requireCommitSnapshotMatch: Boolean,
    ) {
        if (fragment.hasEmbeddedSnapshots && requireCommitSnapshotMatch) {
            val min = fragment.embeddedSnapshotMin!!
            if (priorActive != null) {
                val priorBegin = priorActive.beginSnapshot
                if (priorBegin == null || priorBegin < 0) {
                    corrupt("Invalid begin_snapshot ($priorBegin) on active delete file for data_file_id ${fragment.dataFileId}")
                }
                if (min != priorBegin) {
                    invalidOperation(
                        "Delete file ${fragment.path}: embeddedSnapshotMin ($min) must match prior active " +
                            "delete begin_snapshot ($priorBegin) for data_file_id ${fragment.dataFileId}",
                    )
                }
            }
            else if (min != commitSnapshotId) {
                invalidOperation(
                    "Delete file ${fragment.path}: embeddedSnapshotMin ($min) must equal commit snapshot " +
                        "($commitSnapshotId) when data_file_id ${fragment.dataFileId} has no prior active delete file",
                )
            }
        }
        val newBegin = fragment.embeddedSnapshotMin ?: commitSnapshotId
        if (maxEndedSnapshot != null && fragment.hasEmbeddedSnapshots && requireCommitSnapshotMatch) {
            invalidOperation(
                "Delete file ${fragment.path}: cannot promote delete file at begin_snapshot ($newBegin) " +
                    "to snapshot-tagged format when ended delete-file history exists (ended at $maxEndedSnapshot) " +
                    "for data_file_id ${fragment.dataFileId}",
            )
        }
        if (maxEndedSnapshot != null && maxEndedSnapshot > newBegin) {
            invalidOperation(
                "Delete file ${fragment.path}: begin_snapshot ($newBegin) intersects ended delete-file " +
                    "history ending at $maxEndedSnapshot for data_file_id ${fragment.dataFileId}",
            )
        }
    }

    private fun validateDeleteFragments(
        deleteFragments: List<DucklakeDeleteFragment>,
        commitSnapshotId: Long,
        requireCommitSnapshotMatch: Boolean,
    ) {
        val seenTargets = HashSet<Long>(deleteFragments.size)
        val duplicateTargets = linkedSetOf<Long>()
        val seenPaths = HashSet<String>(deleteFragments.size)
        val duplicatePaths = linkedSetOf<String>()
        for (fragment in deleteFragments) {
            if (!seenTargets.add(fragment.dataFileId)) {
                duplicateTargets.add(fragment.dataFileId)
            }
            if (!seenPaths.add(fragment.path)) {
                duplicatePaths.add(fragment.path)
            }
        }
        if (duplicateTargets.isNotEmpty()) {
            invalidOperation(
                "Duplicate delete fragments for data_file_id(s) $duplicateTargets: " +
                    "at most one delete file per data file may be committed per snapshot",
            )
        }
        if (duplicatePaths.isNotEmpty()) {
            invalidOperation("Duplicate delete file path(s) $duplicatePaths in delete batch")
        }
        for (fragment in deleteFragments) {
            validateDeleteFragment(fragment, commitSnapshotId, requireCommitSnapshotMatch)
        }
    }

    private fun invalidOperation(message: String): Nothing =
        throw DucklakeInvalidOperationException(message)

    private fun validateDeleteFragment(
        fragment: DucklakeDeleteFragment,
        commitSnapshotId: Long,
        requireCommitSnapshotMatch: Boolean,
    ) {
        if (fragment.deleteCount < 0 || fragment.fileSizeBytes < 0) {
            invalidOperation(
                "Delete file ${fragment.path}: deleteCount (${fragment.deleteCount}) and " +
                    "fileSizeBytes (${fragment.fileSizeBytes}) must be nonnegative",
            )
        }
        val min = fragment.embeddedSnapshotMin
        val max = fragment.embeddedSnapshotMax
        if ((min == null) != (max == null)) {
            invalidOperation(
                "Delete file ${fragment.path}: embeddedSnapshotMin ($min) and embeddedSnapshotMax ($max) " +
                    "must both be set or both be null",
            )
        }
        if (min != null && max != null) {
            if (min < 0 || min > max || max > commitSnapshotId) {
                invalidOperation(
                    "Delete file ${fragment.path}: embedded snapshot range [$min, $max] is invalid " +
                        "for commit snapshot $commitSnapshotId",
                )
            }
            if (requireCommitSnapshotMatch && max != commitSnapshotId) {
                throw LogicalConflictException(
                    "Delete file ${fragment.path} tags its new deletions with snapshot $max but this commit " +
                        "lands at snapshot $commitSnapshotId (another writer committed in between). " +
                        "The file must be rewritten from a fresh read; this conflict is not retried.",
                )
            }
        }
    }

    /**
     * Inserts the `ducklake_delete_file` rows for [deleteFragments]. A snapshot-tagged fragment is
     * registered at `begin_snapshot = embeddedSnapshotMin`, `partial_max = embeddedSnapshotMax`;
     * when [requireCommitSnapshotMatch] (a DELETE / MERGE, whose new positions were tagged with the
     * writer's guess of the commit snapshot) the max must equal this commit's snapshot — otherwise
     * a time-travel read between the two would apply the deletions early or late, so the commit is
     * aborted non-retryably and the caller re-plans. A plain fragment begins at the commit snapshot.
     */
    private fun insertDeleteFileRows(
        tx: DucklakeWriteTransaction,
        tableId: Long,
        deleteFragments: List<DucklakeDeleteFragment>,
        requireCommitSnapshotMatch: Boolean,
        retiredEndSnapshots: Map<Long, Long> = emptyMap(),
    ) {
        val ctx = tx.dsl()
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val deleteFileRecords: MutableList<DucklakeDeleteFileRecord> = mutableListOf()
        for (fragment in deleteFragments) {
            validateDeleteFragment(fragment, tx.getNewSnapshotId(), requireCommitSnapshotMatch)
            val r = ctx.newRecord(delfile)
            r.setDeleteFileId(tx.allocateFileId())
            r.setTableId(tableId)
            r.setBeginSnapshot(fragment.embeddedSnapshotMin ?: tx.getNewSnapshotId())
            retiredEndSnapshots[fragment.dataFileId]?.let { r.setEndSnapshot(it) }
            r.setPartialMax(fragment.embeddedSnapshotMax)
            r.setDataFileId(fragment.dataFileId)
            r.setPath(fragment.path)
            r.setPathIsRelative(true)
            r.setFormat(fragment.format)
            r.setDeleteCount(fragment.deleteCount)
            r.setFileSizeBytes(fragment.fileSizeBytes)
            // footer_size is a hint column: SQL NULL means "no hint" and the reader falls back
            // to a blind tail read; a literal 0 crashes DuckDB ("Invalid footer length"). The
            // merge sink sets footerSize=0 when footer serialization throws (writeDeleteFile),
            // so guard exactly as the insert path above does and map 0 to NULL.
            if (fragment.footerSize > 0) {
                r.setFooterSize(fragment.footerSize)
            }
            deleteFileRecords.add(r)
        }
        if (deleteFileRecords.isNotEmpty()) {
            ctx.batchInsert(deleteFileRecords).execute()
        }
    }

    override fun close() {
        hikariDataSource.close()
    }

    companion object {
        private val log: System.Logger = System.getLogger(JdbcDucklakeCatalog::class.java.name)
        private const val CONFLICT_CHANGE_SUMMARY_LIMIT = 10
        internal const val CONFLICT_CHANGE_PAGE_SIZE = 64
        private const val LEAK_DETECTION_THRESHOLD_MS: Long = 120_000

        /** First statement of a PostgreSQL read session's transaction (pgjdbc opens it implicitly). */
        internal const val POSTGRES_READ_SESSION_ISOLATION = "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"
        private val WRITE_GUARD_KEYS = listOf("version", "encrypted", "require_commit_message")
        private const val MAX_EXPIRED_TABLE_PAGE = 1000
        internal const val SNAPSHOT_ID_CHUNK_SIZE = 512

        internal fun deleteSnapshotRows(
            ctx: DSLContext,
            metadata: MetadataQuery,
            snapshotIds: Set<Long>,
            maxId: Long,
        ): Int {
            val candidates = snapshotIds.asSequence().filter { it < maxId }.sorted().toList()
            if (candidates.isEmpty()) return 0
            val snapshots = DUCKLAKE_SNAPSHOT
            var deleted = 0
            for (chunk in candidates.chunked(SNAPSHOT_ID_CHUNK_SIZE)) {
                deleted += metadata.execute(
                    ctx,
                    ctx.deleteFrom(snapshots)
                        .where(snapshots.SNAPSHOT_ID.`in`(chunk))
                        .and(snapshots.SNAPSHOT_ID.lt(maxId)),
                )
            }
            return deleted
        }

        /** MySQL "Duplicate key name", raised by `CREATE INDEX` when the index already exists. */
        private const val MYSQL_ER_DUP_KEYNAME = 1061

        // Optimistic-retry tuning. Defaults match the upstream DuckLake C++ extension
        // (`ducklake_max_retry_count` / `retry_wait_ms` / `retry_backoff` in
        // src/storage/ducklake_transaction.cpp), so behavior under contention matches upstream.
        private const val MAX_RETRY_COUNT = 10
        private const val INITIAL_RETRY_WAIT_MS: Long = 100
        private const val RETRY_BACKOFF_MULTIPLIER: Double = 1.5

        private val V7_UUIDS: TimeBasedEpochGenerator = Generators.timeBasedEpochGenerator()

        /** A new UUIDv7 (time-ordered) for catalog object identities. */
        fun newCatalogUuid(): String =
            V7_UUIDS.generate().toString()

        private fun referencedColumnIds(fragments: List<DucklakeWriteFragment>): Set<Long> =
            fragments.flatMap { it.columnStats }.mapTo(HashSet()) { it.columnId }

        private fun referencedDataFileIds(fragments: List<DucklakeDeleteFragment>): Set<Long> =
            fragments.mapTo(HashSet()) { it.dataFileId }

        /**
         * Reads `ducklake_snapshot_changes` in `(fromSnapshotExclusive, toSnapshotInclusive]` in
         * SQL-bounded keyset pages (`ORDER BY snapshot_id LIMIT pageSize`). Stops early when
         * [onPage] returns `false`. Avoids unbounded coordinator memory and avoids collation-
         * sensitive SQL string prefilters on `changes_made`.
         */
        internal fun forEachSnapshotChangePage(
            ctx: DSLContext,
            fromSnapshotExclusive: Long,
            toSnapshotInclusive: Long,
            pageSize: Int = CONFLICT_CHANGE_PAGE_SIZE,
            onPage: (List<String>) -> Boolean,
        ) {
            require(pageSize > 0) { "pageSize must be positive: $pageSize" }
            val snapchg = DUCKLAKE_SNAPSHOT_CHANGES.`as`("snapchg")
            var afterSnapshotId = fromSnapshotExclusive
            while (afterSnapshotId < toSnapshotInclusive) {
                val page = ctx.select(snapchg.SNAPSHOT_ID, snapchg.CHANGES_MADE)
                    .from(snapchg)
                    .where(snapchg.SNAPSHOT_ID.gt(afterSnapshotId))
                    .and(snapchg.SNAPSHOT_ID.le(toSnapshotInclusive))
                    .orderBy(snapchg.SNAPSHOT_ID)
                    .limit(pageSize)
                    .fetch()
                if (page.isEmpty()) {
                    return
                }
                val keepGoing = onPage(page.mapNotNull { it.get(snapchg.CHANGES_MADE) })
                if (!keepGoing || page.size < pageSize) {
                    return
                }
                afterSnapshotId = nextSnapshotChangeCursor(afterSnapshotId, page.last().get(snapchg.SNAPSHOT_ID))
            }
        }

        private fun nextSnapshotChangeCursor(afterSnapshotId: Long, lastSnapshotId: Long?): Long {
            if (lastSnapshotId == null || lastSnapshotId <= afterSnapshotId) {
                throw DucklakeCatalogCorruptionException(
                    "Invalid snapshot_id cursor in ducklake_snapshot_changes: $lastSnapshotId",
                )
            }
            return lastSnapshotId
        }

        internal fun runConflictMatrix(
            ctx: DSLContext,
            myChanges: List<WriteChange>,
            fromSnapshotExclusive: Long,
            toSnapshotInclusive: Long,
            pageSize: Int = CONFLICT_CHANGE_PAGE_SIZE,
        ) {
            val myDeletedTableIds = myChanges
                .filterIsInstance<WriteChange.DeletedFromTable>()
                .mapTo(HashSet()) { it.tableId }
            val contendedDeleteTables = HashSet<Long>()
            forEachSnapshotChangePage(ctx, fromSnapshotExclusive, toSnapshotInclusive, pageSize) { pageRows ->
                val pageOther = InterveningChanges.parseAll(pageRows)
                ConflictMatrix.check(myChanges, pageOther)
                if (myDeletedTableIds.isNotEmpty()) {
                    contendedDeleteTables.addAll(myDeletedTableIds.filter { it in pageOther.tablesDeletedFrom })
                }
                true
            }

            // Finer-grained delete-vs-delete file-overlap check. Two transactions
            // that each write a delete file for the SAME data_file_id silently lose
            // one set of deletions (the second transaction's INSERT into
            // ducklake_delete_file end-snapshots the first). Upstream catches this
            // at ducklake_transaction.cpp:1259-1283 by intersecting MY new
            // delete-file data_file_ids with the set returned by
            // GetFilesDeletedOrDroppedAfterSnapshot.
            if (contendedDeleteTables.isNotEmpty()) {
                checkDeleteFileOverlap(
                    ctx, myChanges, contendedDeleteTables, fromSnapshotExclusive, toSnapshotInclusive,
                )
            }
        }

        private fun checkDeleteFileOverlap(
            ctx: DSLContext,
            myChanges: List<WriteChange>,
            contendedDeleteTables: Set<Long>,
            fromSnapshotExclusive: Long,
            toSnapshotInclusive: Long,
        ) {
            // Collect my data_file_ids whose tables also had intervening deletes.
            // Outside that overlap, no contention is possible.
            val myFileIds: MutableSet<Long> = mutableSetOf()
            for (c in myChanges) {
                if (c is WriteChange.DeletedFromTable && c.tableId in contendedDeleteTables) {
                    myFileIds.addAll(c.referencedDataFileIds)
                }
            }
            if (myFileIds.isEmpty()) {
                return
            }

            // Any delete file inserted in the intervening snapshot range that
            // targets one of my data_file_ids is a conflict. Use begin_snapshot
            // (when the row was inserted) to find intervening deletes.
            // begin_snapshot alone misses upstream's consolidated delete files, which keep the OLD
            // begin and record the newest folded deletion in partial_max — test both.
            val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
            val inWindow = { f: org.jooq.Field<Long?> -> f.gt(fromSnapshotExclusive).and(f.le(toSnapshotInclusive)) }
            val contendedFileIds: Set<Long> = ctx.select(delfile.DATA_FILE_ID)
                .from(delfile)
                .where(inWindow(delfile.BEGIN_SNAPSHOT).or(inWindow(delfile.PARTIAL_MAX)))
                .and(delfile.DATA_FILE_ID.`in`(myFileIds))
                .fetchSet(delfile.DATA_FILE_ID)
            if (contendedFileIds.isNotEmpty()) {
                throw LogicalConflictException(
                    "Transaction conflict - attempting to delete from data_file_id(s) " +
                        TreeSet(contendedFileIds) +
                        " - but another transaction also wrote delete files for the same" +
                        " data files. The second-committing delete would silently end-snapshot" +
                        " the first transaction's deletions, so this conflict is not retried.",
                )
            }
        }

        /** The first [DucklakeException] in the cause chain (typed conflicts, not-found, ...), if any. */
        private fun findDucklakeException(throwable: Throwable): DucklakeException? {
            var current: Throwable? = throwable
            while (current != null) {
                if (current is DucklakeException) {
                    return current
                }
                current = current.cause
            }
            return null
        }

        /**
         * Whether [throwable] is a concurrent-commit conflict that the optimistic retry loop should
         * re-run: a duplicate-key violation (two writers allocated the same `ducklake_snapshot` /
         * catalog / file id from the same base snapshot) or the backend's own write-write conflict
         * error. Every table touched inside a write transaction is a `ducklake_*` table, so any such
         * error inside one IS a metadata conflict, so the table name is not checked (DuckDB's and MySQL's
         * messages do not name the table the way PostgreSQL's `<table>_pkey` does). Mirrors upstream
         * `DuckLakeTransaction::RetryOnError`, which retries on "primary key" / "unique" / "conflict"
         * / "concurrent".
         */
        private fun isMetadataPrimaryKeyConflict(throwable: Throwable): Boolean {
            val sqlException = findSqlException(throwable) ?: return false
            return isDuplicateKeyViolation(sqlException) || isWriteWriteConflict(sqlException)
        }

        /**
         * Backend-reported concurrency conflicts that are not duplicate keys: DuckDB's optimistic
         * transaction errors (raised on the statement or on `commit()`), PostgreSQL serialization
         * failure / deadlock, MySQL deadlock / lock-wait timeout.
         */
        private fun isWriteWriteConflict(exception: SQLException): Boolean {
            val sqlState = exception.sqlState
            if (sqlState == "40001" || sqlState == "40P01") {
                return true // PostgreSQL serialization_failure / deadlock_detected (also MySQL 40001)
            }
            if (exception.errorCode == 1213 || exception.errorCode == 1205) {
                return true // MySQL ER_LOCK_DEADLOCK / ER_LOCK_WAIT_TIMEOUT
            }
            val message = exception.message?.lowercase(Locale.ENGLISH) ?: return false
            // DuckDB: "TransactionContext Error: Conflict on update!"
            return message.contains("conflict on update") ||
                message.contains("write-write conflict") || // DuckDB
                message.contains("transaction conflict") ||
                (message.contains("failed to commit") && message.contains("conflict"))
        }

        /**
         * Recognizes the "the `ducklake_snapshot` metadata table does not exist" error across
         * backends — i.e. the catalog database is reachable but its DuckLake schema was never
         * created. Requires the backend's relation-not-found diagnostic naming a `ducklake_`
         * table; contradictory SQLStates, column errors and echoed SQL cannot establish absence.
         */
        internal fun isMissingCatalogSchema(exception: SQLException): Boolean =
            MissingCatalogTable.matches(exception)

        private fun isDuplicateKeyViolation(exception: SQLException): Boolean {
            val sqlState = exception.sqlState
            return when {
                "23505" == sqlState -> true // PostgreSQL unique_violation.
                exception.errorCode == 19 -> true // SQLite SQLITE_CONSTRAINT.
                // MySQL/MariaDB duplicate entry. SQLState 23000 is the generic integrity-constraint
                // class (too broad on its own), so pair it with vendor error code 1062 (ER_DUP_ENTRY).
                // The optimistic-concurrency retry depends on it: a PK collision on ducklake_snapshot
                // must be recognized as a retryable conflict, not a raw failure.
                "23000" == sqlState && exception.errorCode == 1062 -> true
                else -> isDuplicateKeyMessage(exception.message?.lowercase(Locale.ENGLISH).orEmpty())
            }
        }

        // DuckDB JDBC reports SQLState null / errorCode 0, so only the message identifies it:
        //   same connection:   Constraint Error: Duplicate key "snapshot_id: 7" violates primary key
        //                      constraint.
        //   concurrent commit: TransactionContext Error: Failed to commit: PRIMARY KEY or UNIQUE
        //                      constraint violation: duplicate key "7"
        private fun isDuplicateKeyMessage(message: String): Boolean =
            message.contains("duplicate key value violates unique constraint") || // PostgreSQL
                message.contains("unique constraint failed") || // SQLite
                message.contains("duplicate entry") || // MySQL
                message.contains("violates primary key constraint") || // DuckDB
                message.contains("violates unique constraint") || // DuckDB
                message.contains("primary key or unique constraint violation") // DuckDB commit

        // Read every existing column so a new file with an omitted statistics row invalidates it.
        private fun loadExistingColumnStats(
            tx: DucklakeWriteTransaction,
            tableId: Long,
        ): Map<Long, DucklakeTableColumnStatsRecord> {
            val tabcolst = DUCKLAKE_TABLE_COLUMN_STATS.`as`("tabcolst")
            return tx.dsl().selectFrom(tabcolst)
                .where(tabcolst.TABLE_ID.eq(tableId))
                .fetch()
                .asSequence()
                .mapNotNull { r ->
                    val id = r.get(tabcolst.COLUMN_ID) ?: return@mapNotNull null
                    id to r
                }
                .toMap()
        }

        // The publication view includes this transaction's staged column versions, if any.
        // A column_id can change type across history; never let physical row order choose it.
        private fun loadColumnTypes(tx: DucklakeWriteTransaction, tableId: Long): Map<Long, String> =
            loadColumnTypes(tx.dsl(), tableId, tx.getNewSnapshotId())

        /** Snapshot-specific types include nested identities without loading retired/future versions. */
        private fun loadColumnTypes(ctx: DSLContext, tableId: Long, snapshotId: Long): Map<Long, String> =
            CatalogColumnTypes.load(ctx, tableId, snapshotId)
    }
}
