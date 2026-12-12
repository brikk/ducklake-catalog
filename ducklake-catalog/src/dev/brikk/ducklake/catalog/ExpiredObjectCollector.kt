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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_COLUMN_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_PARTITION_VALUE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_VARIANT_STATS
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.SQLDialect
import org.jooq.Table
import org.jooq.conf.SettingsTools
import org.jooq.impl.DSL
import java.util.Locale

/** The catalog's maintenance transactions: each commits on its own and creates no snapshot. */
internal interface MaintenanceTransactions {
    /** Runs [action] in one catalog transaction; a failure rolls back this transaction only. */
    fun <T> inTransaction(operation: String, action: (DSLContext) -> T): T

    /** Runs [action] on an autocommit connection, for DDL that must stay out of metadata transactions. */
    fun autocommit(action: (DSLContext) -> Unit)
}

/**
 * Pages through dead catalog objects (see [JdbcDucklakeExpiredObjects]). Each page commits on its own,
 * so an interrupted or capped run is completed by the next. At most [maxFiles] files are scheduled for
 * deletion; [onlyTable] restricts file cleanup to one table. Every SQL result is bounded by [GC_PAGE];
 * file paths are copied in SQL, never fetched.
 */
internal class ExpiredObjectCollector(
    private val maxFiles: Int,
    private val onlyTable: Long?,
    private val transactions: MaintenanceTransactions,
    private val metadata: MetadataQuery,
) {
    /** Files scheduled by committed pages only. */
    var scheduled = 0
        private set
    private var processed = 0
    // Counted inside the current page's transaction; folded into the totals only after it commits.
    private var pageScheduled = 0
    private var pageProcessed = 0
    private val tableDataPaths = HashMap<Long, String?>()

    /** Highest data file id removed by the latest [removeDataFiles] page; keyset cursors resume after it. */
    private var lastRemovedDataFile: Long? = null

    private fun <T> inMaintenanceTransaction(operation: String, action: (DSLContext) -> T): T =
        transactions.inTransaction(operation, action)

    private fun expired(ctx: DSLContext) = JdbcDucklakeExpiredObjects(ctx, metadata)

    /** One cleanup page: its counters reach [scheduled]/[processed] only if the transaction commits. */
    private fun <T> inPage(operation: String, action: (DSLContext) -> T): T {
        pageScheduled = 0
        pageProcessed = 0
        try {
            val result = inMaintenanceTransaction(operation, action)
            scheduled += pageScheduled
            processed += pageProcessed
            return result
        }
        finally {
            pageScheduled = 0
            pageProcessed = 0
        }
    }

    private fun budgetLeft(): Int = (maxFiles - processed - pageProcessed).coerceAtLeast(0)

    fun runCatalogWide(): Boolean =
        deadTables() &&
            deadDataFiles() &&
            deadDeleteFiles() &&
            deadViews() &&
            deadMacros() &&
            deadTags() &&
            orphanNameMappings() &&
            deadSchemas()

    private fun inScope(tableId: Field<Long?>): Condition = onlyTable?.let { tableId.eq(it) } ?: DSL.trueCondition()

    /** Fully-expired dropped tables: their files, then their metadata rows, then their physical inlined tables. */
    fun deadTables(): Boolean {
        var after = -1L
        while (true) {
            if (budgetLeft() == 0) return deadTablePage(after, 1).isEmpty()
            val page = deadTablePage(after, minOf(GC_PAGE, budgetLeft()))
            if (page.isEmpty()) return true
            if (!page.all(::expireTable)) return false
            after = page.last()
        }
    }

    private fun deadTablePage(after: Long, limit: Int): List<Long> =
        inMaintenanceTransaction("find expired tables") { ctx ->
            if (onlyTable == null) expired(ctx).findDeadTableIds(after, limit)
            else expired(ctx).findDeadTableIds(onlyTable - 1, 1).filter { it == onlyTable && it > after }
        }

    /** False when the budget runs out before all of the table's files and metadata are processed. */
    private fun expireTable(tableId: Long): Boolean {
        if (!tableFiles(tableId)) return false
        if (budgetLeft() == 0) return false
        val inlined = inPage("expire table metadata") { ctx ->
            val expired = expired(ctx)
            // Re-check inside the transaction that deletes the metadata.
            if (expired.findDeadTableIds(tableId - 1, 1) != listOf(tableId)) return@inPage emptyList()
            expired.deadInlinedTableNames(listOf(tableId))
                .also {
                    expired.deleteDeadTableMetadata(listOf(tableId))
                    pageProcessed += 1
                }
        }
        transactions.autocommit { ctx -> expired(ctx).dropDeadInlinedTables(inlined) }
        return true
    }

    private fun tableFiles(tableId: Long): Boolean {
        val data = DUCKLAKE_DATA_FILE
        val delete = DUCKLAKE_DELETE_FILE
        while (true) {
            if (budgetLeft() == 0) return false
            val handled = inPage("expire table files") { ctx ->
                val ids = ctx.select(data.DATA_FILE_ID).from(data).where(data.TABLE_ID.eq(tableId))
                    .orderBy(data.DATA_FILE_ID).limit(minOf(GC_PAGE, budgetLeft())).fetch(data.DATA_FILE_ID)
                if (ids.isNotEmpty()) removeDataFiles(ctx, ids)
                else {
                    val del = ctx.select(delete.DELETE_FILE_ID).from(delete).where(delete.TABLE_ID.eq(tableId))
                        .orderBy(delete.DELETE_FILE_ID).limit(minOf(GC_PAGE, budgetLeft()))
                        .fetch(delete.DELETE_FILE_ID)
                    if (del.isNotEmpty()) removeDeleteFiles(ctx, del)
                    del.size
                }
            }
            if (handled == 0) return true
        }
    }

    /** End-snapshotted data files with no surviving snapshot, keyset-paged by id. */
    fun deadDataFiles(): Boolean {
        var after = -1L
        while (true) {
            if (budgetLeft() == 0) return !hasDeadDataFile(after)
            val last = inPage("expire data files") { ctx ->
                val file = DUCKLAKE_DATA_FILE.`as`("df")
                val dead = expired(ctx).noSurvivor(file.BEGIN_SNAPSHOT, file.END_SNAPSHOT)
                val ids = ctx.select(file.DATA_FILE_ID).from(file)
                    .where(file.DATA_FILE_ID.gt(after)).and(inScope(file.TABLE_ID)).and(dead)
                    .orderBy(file.DATA_FILE_ID).limit(minOf(GC_PAGE, budgetLeft())).fetch(file.DATA_FILE_ID)
                if (ids.isEmpty()) return@inPage null
                lastRemovedDataFile = null
                removeDataFiles(ctx, ids)
                // Resume after the last file actually removed; a budget cut must not skip the rest of the page.
                lastRemovedDataFile ?: after
            } ?: return true
            after = last
        }
    }

    private fun hasDeadDataFile(after: Long): Boolean =
        inMaintenanceTransaction("probe expired data files") { ctx ->
            val file = DUCKLAKE_DATA_FILE.`as`("df")
            ctx.fetchExists(ctx.selectOne().from(file).where(file.DATA_FILE_ID.gt(after)).and(inScope(file.TABLE_ID))
                .and(expired(ctx).noSurvivor(file.BEGIN_SNAPSHOT, file.END_SNAPSHOT)).limit(1))
        }

    /** End-snapshotted delete files with no surviving snapshot, keyset-paged by id. */
    fun deadDeleteFiles(): Boolean {
        var after = -1L
        while (true) {
            val file = DUCKLAKE_DELETE_FILE.`as`("delf")
            if (budgetLeft() == 0) {
                return !inMaintenanceTransaction("probe expired delete files") { ctx ->
                    val dead = expired(ctx).noSurvivor(file.BEGIN_SNAPSHOT, file.END_SNAPSHOT)
                    ctx.fetchExists(ctx.selectOne().from(file).where(file.DELETE_FILE_ID.gt(after))
                        .and(inScope(file.TABLE_ID)).and(dead).limit(1))
                }
            }
            val last = inPage("expire delete files") { ctx ->
                val dead = expired(ctx).noSurvivor(file.BEGIN_SNAPSHOT, file.END_SNAPSHOT)
                val ids = ctx.select(file.DELETE_FILE_ID).from(file)
                    .where(file.DELETE_FILE_ID.gt(after)).and(inScope(file.TABLE_ID)).and(dead)
                    .orderBy(file.DELETE_FILE_ID).limit(minOf(GC_PAGE, budgetLeft())).fetch(file.DELETE_FILE_ID)
                if (ids.isNotEmpty()) removeDeleteFiles(ctx, ids)
                ids.lastOrNull()
            } ?: return true
            after = last
        }
    }

    fun deadViews(): Boolean = pageMetadata(
        operation = "expire view metadata",
        findPage = { expired, after, limit -> expired.findDeadViewIds(after, limit) },
        deletePage = { expired, ids -> expired.deleteDeadViews(ids) },
    )

    fun deadMacros(): Boolean = pageMetadata(
        operation = "expire macro metadata",
        findPage = { expired, after, limit -> expired.findDeadMacroIds(after, limit) },
        deletePage = { expired, ids -> expired.deleteDeadMacros(ids) },
    )

    fun deadTags(): Boolean = pageMetadata(
        operation = "expire tag metadata",
        findPage = { expired, after, limit -> expired.findDeadTagKeys(after, limit) },
        deletePage = { expired, keys -> expired.deleteDeadTags(keys) },
    )

    fun orphanNameMappings(): Boolean = pageMetadata(
        operation = "expire name-mapping metadata",
        findPage = { expired, after, limit -> expired.findOrphanNameMappingIds(after, limit) },
        deletePage = { expired, ids -> expired.deleteOrphanNameMappings(ids) },
    )

    fun deadSchemas(): Boolean = pageMetadata(
        operation = "expire schema metadata",
        findPage = { expired, after, limit -> expired.findRemovableDeadSchemaIds(after, limit) },
        deletePage = { expired, ids -> expired.deleteRemovableDeadSchemas(ids) },
    )

    private fun <K> pageMetadata(
        operation: String,
        findPage: (JdbcDucklakeExpiredObjects, K?, Int) -> List<K>,
        deletePage: (JdbcDucklakeExpiredObjects, List<K>) -> Unit,
    ): Boolean {
        var after: K? = null
        while (true) {
            if (budgetLeft() == 0) {
                return inMaintenanceTransaction("probe $operation") { ctx ->
                    findPage(expired(ctx), after, 1).isEmpty()
                }
            }
            val last = inPage(operation) { ctx ->
                val expired = expired(ctx)
                val keys = findPage(expired, after, minOf(GC_PAGE, budgetLeft()))
                if (keys.isEmpty()) return@inPage null
                deletePage(expired, keys)
                pageProcessed += keys.size
                keys.last()
            } ?: return true
            after = last
        }
    }

    /**
     * Schedules and removes a budget-sized prefix of [candidates] (dead data files, ascending) together
     * with the delete files that reference them, never exceeding the remaining budget. When even the
     * first file's delete files exceed it, only those delete files are removed (they are dead with
     * their data file); the data file follows on a later call. Returns the number of files handled.
     */
    private fun removeDataFiles(ctx: DSLContext, candidates: List<Long>): Int {
        val data = DUCKLAKE_DATA_FILE
        val budget = budgetLeft()
        if (candidates.isEmpty() || budget == 0) return 0
        val del = DUCKLAKE_DELETE_FILE
        // Bounded: at most `budget` referencing delete files are read.
        val rows = ctx.select(del.DELETE_FILE_ID, del.DATA_FILE_ID).from(del).where(del.DATA_FILE_ID.`in`(candidates))
            .orderBy(del.DATA_FILE_ID, del.DELETE_FILE_ID).limit(budget).fetch()
        val refs = rows.groupBy({ it.value2() }, { it.value1() })
        // A truncated read only proves the full delete list of data files below its last data file id.
        val truncated = rows.size == budget
        val lastKey = refs.keys.lastOrNull()
        val ids = ArrayList<Long>()
        val orphanDeletes = ArrayList<Long>()
        var used = 0
        for (id in candidates) {
            val deletes = refs[id].orEmpty()
            val complete = !truncated || (lastKey != null && id < lastKey)
            val cost = 1 + deletes.size
            if (!complete || used + cost > budget) {
                if (ids.isEmpty()) {
                    // Not even one data file fits: take as many of its delete files as allowed.
                    orphanDeletes += deletes.take(budget - used)
                }
                break
            }
            ids += id
            orphanDeletes += deletes
            used += cost
        }
        if (orphanDeletes.isNotEmpty()) removeDeleteFiles(ctx, orphanDeletes)
        if (ids.isEmpty()) return orphanDeletes.size
        schedule(ctx, data, data.DATA_FILE_ID, data.TABLE_ID, data.PATH, data.PATH_IS_RELATIVE, ids)
        deleteInlinedFileDeletes(ctx, ids)
        deleteByDataFileId(ctx, DUCKLAKE_FILE_COLUMN_STATS, DUCKLAKE_FILE_COLUMN_STATS.DATA_FILE_ID, ids)
        deleteByDataFileId(ctx, DUCKLAKE_FILE_VARIANT_STATS, DUCKLAKE_FILE_VARIANT_STATS.DATA_FILE_ID, ids)
        deleteByDataFileId(ctx, DUCKLAKE_FILE_PARTITION_VALUE, DUCKLAKE_FILE_PARTITION_VALUE.DATA_FILE_ID, ids)
        deleteByDataFileId(ctx, data, data.DATA_FILE_ID, ids)
        pageProcessed += ids.size
        lastRemovedDataFile = ids.last()
        return ids.size + orphanDeletes.size
    }

    /**
     * Removes `ducklake_inlined_delete_<tableId>` ledger rows whose `file_id` is in [ids] (the
     * dead data files being removed in this page transaction). Runs before `ducklake_data_file`
     * deletion in the same transaction, resolves the namespace owning `ducklake_data_file` so
     * `search_path` cannot target an unrelated schema's ledger, qualifies the `DELETE` with
     * `renderSchema = true` (catalog settings strip schemas by default), transfers only
     * `(table_id, data_file_id)` for [ids], and never reads raw rows from any inlined-delete ledger.
     */
    private fun deleteInlinedFileDeletes(ctx: DSLContext, ids: List<Long>) {
        val data = DUCKLAKE_DATA_FILE
        val fileIdsByTable = metadata.fetch(
            ctx,
            ctx.select(data.TABLE_ID, data.DATA_FILE_ID).from(data).where(data.DATA_FILE_ID.`in`(ids)),
        ) { row ->
            val tableId = row.get(data.TABLE_ID)
            val fileId = row.get(data.DATA_FILE_ID)
            if (tableId != null && fileId != null) tableId to fileId else null
        }.filterNotNull().groupBy({ it.first }, { it.second })
        if (fileIdsByTable.isEmpty()) return

        val ownerSchema = resolveDataFileOwnerSchema(ctx)
            ?: throw DucklakeCatalogCorruptionException(
                "Cannot resolve catalog namespace owning ducklake_data_file for inlined-delete cleanup",
            )
        val qualifiedCtx = DSL.using(
            ctx.configuration().derive(SettingsTools.clone(ctx.settings()).withRenderSchema(true)),
        )
        val fileIdField = DSL.field(DSL.name("file_id"), Long::class.javaObjectType)
        for ((tableId, tableFileIds) in fileIdsByTable) {
            val ledgerName = "ducklake_inlined_delete_$tableId"
            if (!ledgerExistsInSchema(ctx, ownerSchema, ledgerName)) continue
            metadata.execute(
                qualifiedCtx,
                qualifiedCtx.deleteFrom(DSL.table(DSL.quotedName(ownerSchema, ledgerName)))
                    .where(fileIdField.`in`(tableFileIds)),
            )
        }
    }

    private fun resolveDataFileOwnerSchema(ctx: DSLContext): String? = when (ctx.dialect().family()) {
        SQLDialect.POSTGRES -> metadata.fetchOne(
            ctx,
            ctx.resultQuery(
                "SELECT n.nspname FROM pg_catalog.pg_class c " +
                    "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                    "WHERE c.oid = to_regclass('ducklake_data_file') LIMIT 1",
            ),
        )?.get(0, String::class.java)
        SQLDialect.MYSQL -> metadata.fetchOne(
            ctx,
            ctx.resultQuery("SELECT DATABASE()"),
        )?.get(0, String::class.java)
        else -> metadata.fetchOne(
            ctx,
            ctx.resultQuery(
                "SELECT t.table_schema FROM information_schema.tables t " +
                    "LEFT JOIN (SELECT unnest(current_schemas(false)) AS s, " +
                    "unnest(range(1, len(current_schemas(false)) + 1)) AS pos) sp " +
                    "ON lower(t.table_schema) = lower(sp.s) " +
                    "WHERE t.table_catalog = CURRENT_CATALOG() " +
                    "AND lower(t.table_name) = 'ducklake_data_file' " +
                    "AND (sp.pos IS NOT NULL OR lower(t.table_schema) = lower(CURRENT_SCHEMA())) " +
                    "ORDER BY coalesce(sp.pos, 2147483647) LIMIT 1",
            ),
        )?.get(0, String::class.java)
    }

    private fun ledgerExistsInSchema(ctx: DSLContext, ownerSchema: String, ledgerName: String): Boolean =
        when (ctx.dialect().family()) {
            SQLDialect.POSTGRES -> metadata.fetchOne(
                ctx,
                ctx.selectOne()
                    .from(DSL.table(DSL.sql("pg_catalog.pg_class")).`as`("c"))
                    .join(DSL.table(DSL.sql("pg_catalog.pg_namespace")).`as`("n"))
                    .on(DSL.condition("n.oid = c.relnamespace"))
                    .where(DSL.field(DSL.sql("n.nspname"), String::class.java).eq(ownerSchema))
                    .and(DSL.field(DSL.sql("c.relname"), String::class.java).eq(ledgerName))
                    .and(DSL.condition("c.relkind IN ('r', 'p')"))
                    .limit(1),
            ) != null
            SQLDialect.MYSQL -> {
                val tables = DSL.table(DSL.sql("information_schema.tables"))
                val name = DSL.field(DSL.sql("table_name"), String::class.java)
                val schema = DSL.field(DSL.sql("table_schema"), String::class.java)
                metadata.fetchOne(
                    ctx,
                    ctx.selectOne().from(tables)
                        .where(schema.eq(ownerSchema))
                        .and(DSL.lower(name).eq(ledgerName.lowercase(Locale.ROOT)))
                        .limit(1),
                ) != null
            }
            else -> {
                val tables = DSL.table(DSL.sql("information_schema.tables"))
                val name = DSL.field(DSL.sql("table_name"), String::class.java)
                val schema = DSL.field(DSL.sql("table_schema"), String::class.java)
                val catalog = DSL.field(DSL.sql("table_catalog"), String::class.java)
                metadata.fetchOne(
                    ctx,
                    ctx.selectOne().from(tables)
                        .where(catalog.eq(DSL.field("CURRENT_CATALOG()", String::class.java)))
                        .and(DSL.lower(schema).eq(ownerSchema.lowercase(Locale.ROOT)))
                        .and(DSL.lower(name).eq(ledgerName.lowercase(Locale.ROOT)))
                        .limit(1),
                ) != null
            }
        }

    private fun deleteByDataFileId(ctx: DSLContext, table: Table<*>, dataFileId: Field<Long?>, ids: List<Long>) {
        metadata.execute(ctx, ctx.deleteFrom(table).where(dataFileId.`in`(ids)))
    }

    private fun removeDeleteFiles(ctx: DSLContext, ids: List<Long>): Int {
        val delete = DUCKLAKE_DELETE_FILE
        schedule(ctx, delete, delete.DELETE_FILE_ID, delete.TABLE_ID, delete.PATH, delete.PATH_IS_RELATIVE, ids)
        metadata.execute(ctx, ctx.deleteFrom(delete).where(delete.DELETE_FILE_ID.`in`(ids)))
        pageProcessed += ids.size
        return ids.size
    }

    /**
     * `INSERT … SELECT` into the deletion queue as absolute paths (cross-engine readable). Relative
     * paths are prefixed with their table's resolved data directory in SQL; a table whose directory
     * cannot be resolved is not scheduled (its files become orphans for remove_orphan_files).
     */
    @Suppress("LongParameterList")
    private fun schedule(
        ctx: DSLContext, source: Table<*>, id: Field<Long?>, tableId: Field<Long?>,
        path: Field<String?>, relative: Field<Boolean?>, ids: List<Long>,
    ) {
        val queue = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        val now = DSL.field("CURRENT_TIMESTAMP", queue.SCHEDULE_START.dataType)
        fun insert(pathExpr: Field<String?>, scope: Condition): Int {
            val rows = ctx.select(id, pathExpr, DSL.inline(false), now).from(source).where(id.`in`(ids)).and(scope)
            val target = ctx.insertInto(
                queue, queue.DATA_FILE_ID, queue.PATH, queue.PATH_IS_RELATIVE, queue.SCHEDULE_START,
            )
            return metadata.execute(ctx, target.select(rows))
        }
        pageScheduled += insert(path, relative.isNull.or(relative.isFalse))
        val relativeTables = ctx.selectDistinct(tableId).from(source).where(id.`in`(ids)).and(relative.isTrue)
            .fetch(tableId).filterNotNull()
        val queries = JdbcDucklakeCleanupQueries(ctx, metadata)
        for (table in relativeTables) {
            val dir = tableDataPaths.getOrPut(table) { queries.resolveTableDataPath(table) } ?: continue
            val prefix = if (dir.endsWith("/")) dir else "$dir/"
            pageScheduled += insert(DSL.concat(DSL.inline(prefix), path), tableId.eq(table).and(relative.isTrue))
        }
    }

    private companion object {
        /** Rows per expired-object cleanup page (one transaction, bounded `IN` lists). */
        const val GC_PAGE = 1000
    }
}
