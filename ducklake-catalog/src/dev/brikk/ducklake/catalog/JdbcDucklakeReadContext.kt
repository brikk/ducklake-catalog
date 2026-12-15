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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_METADATA
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import java.util.Locale

/**
 * Chooses the [DSLContext] reads run on and checks the stored catalog format for it. Shared by the
 * catalog and its query collaborators so every read on a thread uses that thread's read session.
 *
 * [spec11ReadRoute] is non-null exactly when `enableFinal11Reads` is set.
 */
internal class JdbcDucklakeReadContext(
    val dialect: SQLDialect,
    val metadata: MetadataQuery,
    private val pooledDsl: DSLContext,
    private val formatAdmission: DucklakeFormatAdmission,
    val spec11ReadRoute: Spec11ReadRoute?,
    private val snapshotVisible: (Long) -> Boolean,
) {
    /**
     * `enableFinal11Reads`: the opt-in reader admits spec 1.1 catalogs and, on every stored version,
     * refuses to substitute zero/false for NULL required metadata.
     */
    val strictReads: Boolean = spec11ReadRoute != null

    private val sessionDsl: ThreadLocal<DSLContext?> = ThreadLocal()
    private val validatedSession: ThreadLocal<DSLContext?> = ThreadLocal()
    private val validatedSessionVersion: ThreadLocal<String?> = ThreadLocal()
    private val sessionColumnDefaultLayout: ThreadLocal<Pair<DSLContext, ColumnDefaultLayout>?> = ThreadLocal()
    private val validatedPlanning: ThreadLocal<DSLContext?> = ThreadLocal()
    private val validatedCleanup = ThreadLocal<MutableSet<Any>>()
    private val rowCounts = ThreadLocal<MutableMap<Pair<Long, Long>, Long>>()

    /** The thread's open read session, if any. */
    val session: DSLContext? get() = sessionDsl.get()

    /** The context reads use: the thread's read session if one is open, else the pool. */
    val dsl: DSLContext
        get() {
            val session = sessionDsl.get()
            if (strictReads && session == null) {
                throw DucklakeInvalidOperationException(
                    "enableFinal11Reads requires readSession for validation and reads on one snapshot",
                )
            }
            val ctx = session ?: pooledDsl
            if (validatedSession.get() !== ctx) {
                // Reads the stored version in the same view the reads use: once per read session, on every
                // access outside one, so a later native migration is never cached away.
                val version = globalMetadataValue("version", ctx)
                // MySQL's narrower policy refuses first; then the general admission.
                if (dialect == SQLDialect.MYSQL) DucklakeReadBackendPolicy.requireMySqlFormat(version, strictReads)
                formatAdmission.requireReadable(version)
                if (strictReads) Spec11ReadCompatibility.requireReadableLayout(ctx, version)
                if (session != null) {
                    validatedSession.set(ctx)
                    validatedSessionVersion.set(version)
                }
            }
            return ctx
        }

    fun enterSession(ctx: DSLContext) {
        sessionDsl.set(ctx)
    }

    fun exitSession() {
        rowCounts.remove()
        validatedCleanup.remove()
        validatedSession.remove()
        validatedSessionVersion.remove()
        sessionColumnDefaultLayout.remove()
        validatedPlanning.remove()
        sessionDsl.remove()
    }

    /**
     * Runs a read-only validation check at most once per pinned [readSession] for [key]. Outside a
     * read session, runs [check] immediately without caching across unpinned queries.
     */
    fun runOncePerReadSession(key: Any, check: () -> Unit) {
        if (session == null) {
            check()
            return
        }
        val seen = validatedCleanup.get() ?: mutableSetOf<Any>().also { validatedCleanup.set(it) }
        if (key in seen) return
        check()
        if (seen.size < MAX_CLEANUP_VALIDATIONS) seen.add(key)
    }

    /** Only memoize inside the pinned transaction; never retain a count across maintenance/publication. */
    fun liveRowCount(tableId: Long, snapshotId: Long, compute: () -> Long): Long {
        if (session == null) return compute()
        val counts = rowCounts.get() ?: linkedMapOf<Pair<Long, Long>, Long>().also { rowCounts.set(it) }
        val key = tableId to snapshotId
        return counts[key] ?: compute().also { count ->
            if (counts.size == MAX_ROW_COUNTS) counts.remove(counts.keys.first())
            counts[key] = count
        }
    }

    /** A catalog-scoped `ducklake_metadata` value (`scope IS NULL`; table/schema-scoped rows are settings). */
    fun globalMetadataValue(key: String, ctx: DSLContext = dsl): String? {
        val meta = DUCKLAKE_METADATA.`as`("meta")
        return ctx.select(meta.VALUE)
            .from(meta)
            .where(meta.KEY.eq(key))
            .and(meta.SCOPE.isNull)
            .fetchOne(meta.VALUE)
    }

    /**
     * The opt-in reader is reading a stored 1.1 catalog: legacy APIs withhold statistics bounds and
     * length-check metadata text.
     */
    fun readsSpec11Catalog(ctx: DSLContext): Boolean =
        strictReads && globalMetadataValue("version", ctx) == "1.1"

    fun requirePlanningLayout(ctx: DSLContext) {
        if (validatedPlanning.get() !== ctx) {
            Spec11ReadMetadataQueries.requirePlanningLayout(ctx, requireNotNull(spec11ReadRoute))
            validatedPlanning.set(ctx)
        }
    }

    /** Returns true for the final-1.1 route; a legacy route must be explicitly admitted by the caller. */
    fun requireReadPage(
        tableId: Long, snapshotId: Long, limit: Int, allowLegacy: Boolean = false, legacyVersion: String? = null,
    ): Boolean {
        require(limit in 1..MAX_PAGE && tableId >= 0 && snapshotId >= 0) {
            "Read page requires limit in 1..$MAX_PAGE and nonnegative table/snapshot IDs"
        }
        if (session == null) invalidRichMetadata("SQL-paged reads require an owned readSession")
        val ctx = dsl
        val version = validatedSessionVersion.get()
        val spec11 = strictReads && version == "1.1"
        if (spec11) {
            requirePlanningLayout(ctx)
        } else if (!allowLegacy && (legacyVersion == null || version != legacyVersion)) {
            val legacy = legacyVersion?.let { "a format $it catalog or " }.orEmpty()
            invalidRichMetadata("SQL-paged reads require ${legacy}an owned opt-in final-1.1 session")
        }
        if (!snapshotVisible(snapshotId)) invalidRichMetadata("Read-page snapshot is not visible in this owned view")
        return spec11
    }

    fun requireReadDescriptor(values: List<Any?>, optionalNonNegative: List<Long?> = emptyList(), paged: Boolean = false) {
        if (!strictReads && !paged) return
        if (values.any { it == null }) {
            throw DucklakeCatalogCorruptionException(
                "NULL required opt-in file descriptor value; cannot fabricate zero/false",
            )
        }
        if (values.filterIsInstance<Long>().any { it < 0 } || optionalNonNegative.filterNotNull().any { it < 0 }) {
            throw DucklakeCatalogCorruptionException("Negative opt-in file descriptor count/identity")
        }
    }

    /**
     * Resolves which post-0.3 default metadata columns (`default_value_type`, `default_value_dialect`)
     * exist on `ducklake_column`. Maintained 0.4+/1.0/1.1 catalogs always require the physical columns
     * without probing; only admitted pre-0.4 catalogs run a single bounded metadata probe (cached per
     * pinned [readSession], never per row or across unpinned reads).
     */
    fun columnDefaultLayout(ctx: DSLContext): ColumnDefaultLayout {
        if (session === ctx) {
            val cached = sessionColumnDefaultLayout.get()
            if (cached != null && cached.first === ctx) return cached.second
        }
        val version = if (session === ctx && validatedSession.get() === ctx) {
            validatedSessionVersion.get()
        } else {
            globalMetadataValue("version", ctx)
        }
        val layout = if (version in PRE_04_VERSIONS) {
            probePre04ColumnDefaultLayout(ctx)
        } else {
            ColumnDefaultLayout.FULL
        }
        if (session === ctx) sessionColumnDefaultLayout.set(ctx to layout)
        return layout
    }

    private fun probePre04ColumnDefaultLayout(ctx: DSLContext): ColumnDefaultLayout {
        val present: Set<String> = if (dialect == SQLDialect.POSTGRES) {
            val attr = DSL.table(DSL.sql("pg_catalog.pg_attribute"))
            val attname = DSL.field(DSL.sql("attname"), String::class.java)
            val query = ctx.select(attname)
                .from(attr)
                .where(DSL.condition("attrelid = to_regclass({0})", DSL.`val`("ducklake_column")))
                .and(attname.`in`(OPTIONAL_COLUMN_DEFAULT_FIELDS))
                .and(DSL.condition("NOT attisdropped"))
                .limit(OPTIONAL_COLUMN_DEFAULT_FIELDS.size)
            metadata.fetch(ctx, query).mapNotNull { it.value1()?.lowercase(Locale.ROOT) }.toSet()
        } else {
            val columns = DSL.table(DSL.sql("information_schema.columns"))
            val tableName = DSL.field(DSL.sql("table_name"), String::class.java)
            val columnName = DSL.field(DSL.sql("column_name"), String::class.java)
            val schema = DSL.field(DSL.sql("table_schema"), String::class.java)
            val namespace = if (dialect == SQLDialect.MYSQL) {
                schema.eq(DSL.field("DATABASE()", String::class.java))
            } else {
                val catalog = DSL.field(DSL.sql("table_catalog"), String::class.java)
                schema.eq(DSL.field("CURRENT_SCHEMA()", String::class.java))
                    .and(catalog.eq(DSL.field("CURRENT_CATALOG()", String::class.java)))
            }
            val query = ctx.select(DSL.lower(columnName))
                .from(columns)
                .where(DSL.lower(tableName).eq("ducklake_column"))
                .and(DSL.lower(columnName).`in`(OPTIONAL_COLUMN_DEFAULT_FIELDS))
                .and(namespace)
                .limit(OPTIONAL_COLUMN_DEFAULT_FIELDS.size)
            metadata.fetch(ctx, query).mapNotNull { it.value1()?.lowercase(Locale.ROOT) }.toSet()
        }
        return ColumnDefaultLayout(
            hasDefaultValueType = "default_value_type" in present,
            hasDefaultValueDialect = "default_value_dialect" in present,
        )
    }

    fun dynamicTableExists(ctx: DSLContext, tableName: String): Boolean {
        if (dialect == SQLDialect.DUCKDB) return duckDbInlineTableExists(ctx, tableName)
        if (dialect == SQLDialect.MYSQL && strictReads) return Spec11MySqlLayout.dynamicTableExists(ctx, tableName)
        if (dialect == SQLDialect.POSTGRES) {
            // Resolve exactly as the subsequent unqualified query does, across the search_path.
            val visible = DSL.condition("to_regclass({0}) IS NOT NULL", DSL.`val`(tableName))
            return ctx.selectOne().where(visible).limit(1).fetchOne() != null
        }
        // Raw qualified names: this catalog's jOOQ settings strip generated schema qualifiers,
        // which must not turn `information_schema.tables` into plain `tables` here.
        val tables = DSL.table(DSL.sql("information_schema.tables"))
        val name = DSL.field(DSL.sql("table_name"), String::class.java)
        val schema = DSL.field(DSL.sql("table_schema"), String::class.java)
        val namespace = schema.eq(DSL.field("DATABASE()", String::class.java))
        return metadata.fetchOne(
            ctx,
            ctx.selectOne().from(tables)
                .where(DSL.lower(name).eq(tableName.lowercase(Locale.ENGLISH)))
                .and(namespace)
                .limit(1),
        ) != null
    }

    private fun duckDbInlineTableExists(ctx: DSLContext, tableName: String): Boolean {
        // Unqualified DuckDB reads search the configured schemas, then main. Check both names
        // in one probe so an unrelated inline table cannot stand in for the catalog's table.
        val query = ctx.resultQuery(
            """
            WITH visible AS (
                SELECT lower(table_name) AS name,
                       list_position(list_transform(list_append(current_schemas(false), 'main'),
                                                    lambda s: lower(s)), lower(table_schema)) AS pos
                FROM information_schema.tables
                WHERE table_catalog = current_catalog()
                  AND lower(table_name) IN ('ducklake_data_file', ?)
            )
            SELECT min(pos) FILTER (WHERE name = 'ducklake_data_file'), min(pos) FILTER (WHERE name = ?)
            FROM visible
            """.trimIndent(),
            tableName, tableName,
        )
        val row = metadata.fetchOne(ctx, query) ?: return false
        val position = row.get(1) ?: return false
        if (position != row.get(0)) {
            throw DucklakeCatalogCorruptionException("Inline table $tableName resolves outside the catalog schema")
        }
        return true
    }

    /**
     * Rethrows [e] unless it is the backend's "table does not exist" error. The per-table inlined
     * data / inlined delete tables (`ducklake_inlined_data_<t>_<sv>`, `ducklake_inlined_delete_<t>`)
     * are created lazily by DuckDB and dropped on flush / expire, so their absence is the common
     * case and callers treat it as "no rows". Any other failure (connection loss, timeout,
     * permission, a mis-rendered identifier) must propagate: swallowing it would silently drop rows
     * from query results (upstream throws for inlined-data query errors,
     * `ducklake_metadata_manager.cpp` ReadInlinedData).
     */
    fun rethrowUnlessMissingTable(e: DataAccessException, tableName: String, what: String) {
        val sqlException = findSqlException(e)
        if (sqlException == null || !MissingCatalogTable.matches(sqlException, tableName)) {
            throw e
        }
        // A missing-table error has already aborted a read session's transaction, so expected absence
        // is probed without failing SQL beforehand and a race must escape. The opt-in reader also
        // fails after a successful existence probe: a binder diagnostic naming a ducklake_* column
        // must never read as an empty result.
        if (sessionDsl.get() != null || strictReads) throw e
        log.log(System.Logger.Level.DEBUG, "{0}: {1} does not exist ({2})", what, tableName, sqlException.message)
    }

    fun inlinedDataTable(ctx: DSLContext, tableId: Long, schemaVersion: Long): InlinedDataTable {
        val version = globalMetadataValue("version", ctx)
        val columns = InlinedDataTables.readMetadataColumns(version, strictReads)
        val table = InlinedDataTable.of(tableId, schemaVersion, columns)
        if (strictReads && version == "1.1") Spec11ReadCompatibility.requireInlineLayout(ctx, table.name)
        return table
    }

    private companion object {
        val log: System.Logger = System.getLogger(JdbcDucklakeCatalog::class.java.name)
        const val MAX_PAGE = 1024
        const val MAX_ROW_COUNTS = 1024
        const val MAX_CLEANUP_VALIDATIONS = 128
        val PRE_04_VERSIONS: Set<String> = setOf("0.1", "0.2", "0.3-dev1", "0.3")
        val OPTIONAL_COLUMN_DEFAULT_FIELDS: List<String> = listOf("default_value_type", "default_value_dialect")
    }
}

/**
 * Physical availability of the `ducklake_column` default metadata columns introduced in 0.4.
 * Maintained 0.4+/1.0/1.1 layouts always use [FULL]; pre-0.4 catalogs may omit them while still
 * carrying `default_value`.
 */
internal data class ColumnDefaultLayout(
    val hasDefaultValueType: Boolean,
    val hasDefaultValueDialect: Boolean,
) {
    companion object {
        val FULL = ColumnDefaultLayout(hasDefaultValueType = true, hasDefaultValueDialect = true)
    }
}

internal fun invalidRichMetadata(message: String): Nothing = throw DucklakeInvalidOperationException(message)
