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

import dev.brikk.ducklake.catalog.SnapshotRange.activeAt
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_COLUMN_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_INLINED_DATA_TABLES
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SNAPSHOT
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE_COLUMN_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE_STATS
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableColumnStatsRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableStatsRecord
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.ResultQuery
import org.jooq.impl.DSL

/**
 * Table and column statistics: reads, and the ANALYZE / post-rewrite recomputation that runs inside
 * the caller's write transaction. [beforePublication] runs after the counts are read and before the
 * table statistics are written.
 */
internal class JdbcDucklakeStatistics(
    private val reads: JdbcDucklakeReadContext,
    private val beforePublication: () -> Unit,
) {
    private val dsl get() = reads.dsl
    private val metadata get() = reads.metadata

    fun getTableStats(tableId: Long): DucklakeTableStats? {
        val tabstats = DUCKLAKE_TABLE_STATS.`as`("tabstats")
        // No PK on table_id; upstream reads `WHERE record_count IS NOT NULL` and takes what it gets.
        // Prefer a populated row and never fail on a stray duplicate.
        return dsl.selectFrom(tabstats)
            .where(tabstats.TABLE_ID.eq(tableId))
            .and(tabstats.RECORD_COUNT.isNotNull)
            .orderBy(tabstats.RECORD_COUNT.desc())
            .limit(1)
            .fetchOne()
            ?.let { toDucklakeTableStats(it) }
    }

    fun getColumnStats(tableId: Long, snapshotId: Long): List<DucklakeColumnStats> =
        aggregateFileColumnStats(dsl, tableId, snapshotId).map { (columnId, stats) ->
            DucklakeColumnStats(
                columnId, stats.valueCount, stats.nullCount, stats.sizeBytes, stats.minValue, stats.maxValue,
            )
        }

    fun getCurrentColumnBounds(tableId: Long): List<DucklakeColumnBounds> {
        if (reads.session == null) {
            throw DucklakeInvalidOperationException(
                "getCurrentColumnBounds requires readSession: the rows are valid only for its latest snapshot",
            )
        }
        val ctx = dsl
        val withholdBounds = reads.readsSpec11Catalog(ctx)
        val tcs = DUCKLAKE_TABLE_COLUMN_STATS.`as`("bounds")
        // One row per (table, column) by writer convention; bounded by the table's column count.
        val query = ctx.select(tcs.COLUMN_ID, tcs.CONTAINS_NULL, tcs.CONTAINS_NAN, tcs.MIN_VALUE, tcs.MAX_VALUE)
            .from(tcs).where(tcs.TABLE_ID.eq(tableId)).orderBy(tcs.COLUMN_ID)
        return metadata.fetch(ctx, query) { r ->
            DucklakeColumnBounds(
                columnId = orZero(r.get(tcs.COLUMN_ID)),
                containsNull = r.get(tcs.CONTAINS_NULL),
                containsNan = r.get(tcs.CONTAINS_NAN),
                minValue = if (withholdBounds) null else r.get(tcs.MIN_VALUE),
                maxValue = if (withholdBounds) null else r.get(tcs.MAX_VALUE),
            )
        }.also { rows ->
            if (rows.map { it.columnId }.toSet().size != rows.size) {
                throw DucklakeCatalogCorruptionException(
                    "Duplicate ducklake_table_column_stats rows for table $tableId",
                )
            }
        }
    }

    private fun hasLiveInlinedRows(ctx: DSLContext, tableId: Long, snapshotId: Long, schemaVersion: Long): Boolean =
        inlinedTablesForStats(ctx, tableId, schemaVersion).any { inlined ->
            reads.dynamicTableExists(ctx, inlined.name) &&
                ctx.fetchExists(ctx.selectOne().from(inlined.table).where(inlined.activeAt(snapshotId)))
        }

    /** A rewrite's new snapshot row does not exist yet, so its schema ceiling must come from the transaction. */
    private fun inlinedTablesForStats(ctx: DSLContext, tableId: Long, schemaVersion: Long): List<InlinedDataTable> {
        if (!reads.dynamicTableExists(ctx, "ducklake_inlined_data_tables")) return emptyList()
        val inlined = DUCKLAKE_INLINED_DATA_TABLES
        val versions = mutableListOf<Long>()
        var after: Long? = null
        while (true) {
            val page = ctx.selectDistinct(inlined.SCHEMA_VERSION).from(inlined)
                .where(inlined.TABLE_ID.eq(tableId)).and(inlined.SCHEMA_VERSION.le(schemaVersion))
                .and(after?.let { inlined.SCHEMA_VERSION.gt(it) } ?: DSL.noCondition())
                .orderBy(inlined.SCHEMA_VERSION).limit(256).fetch(inlined.SCHEMA_VERSION).filterNotNull()
            if (page.isEmpty()) break
            require(versions.size + page.size <= 65536) { "Statistics inline-schema traversal budget exceeded" }
            versions.addAll(page)
            after = page.last()
        }
        return versions.map { reads.inlinedDataTable(ctx, tableId, it) }
    }

    /**
     * `ducklake_table_stats`: recompute `record_count` as the gross row count (every row of every
     * active data file plus every row ever inlined into the table's live inlined-data tables,
     * deleted or not: upstream `MergeFileStats` / inlined-insert accounting; deletes never subtract),
     * recompute `file_size_bytes` from the active data files, and preserve `next_row_id` (the
     * row-id allocator high-water mark). No PK/UNIQUE on table_id → explicit probe + INSERT-or-UPDATE,
     * as on the write path.
     */
    fun recomputeTableStats(ctx: DSLContext, tableId: Long, snapshotId: Long, schemaVersion: Long) {
        val tabstats = DUCKLAKE_TABLE_STATS.`as`("tabstats")
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        // Non-partial files allocate contiguous [row_id_start, row_id_start + record_count);
        // partial (flushed) files can carry multiple physical UPDATE versions of the same row_id,
        // so only row_id_start + 1 (when nonempty) is a safe lower bound on next_row_id.
        val knownActiveEnd = DSL.`when`(file.PARTIAL_MAX.isNull, file.ROW_ID_START.plus(file.RECORD_COUNT))
            .`when`(file.RECORD_COUNT.gt(0L), file.ROW_ID_START.plus(1L))
            .otherwise(DSL.castNull(Long::class.javaObjectType))
        val counts = ctx.select(
            DSL.sum(file.RECORD_COUNT),
            DSL.sum(file.FILE_SIZE_BYTES),
            DSL.max(knownActiveEnd),
        )
            .from(file)
            .where(file.TABLE_ID.eq(tableId))
            .and(activeAt(file, snapshotId))
            .fetchOne()!!
        val fileRecordCount = counts.get(0, Long::class.java) ?: 0L
        val inlined = summarizeGrossInlinedRows(ctx, tableId, snapshotId, schemaVersion)
        val grossRecordCount = fileRecordCount + inlined.grossCount
        val totalFileSize = counts.get(1, Long::class.java) ?: 0L
        val maxActiveFileEnd = counts.get(2, Long::class.java)
        val minRequiredNextRowId = maxOf(
            maxActiveFileEnd ?: 0L,
            inlined.maxRowId?.let { if (it < Long.MAX_VALUE) it + 1L else Long.MAX_VALUE } ?: 0L,
        )

        beforePublication()

        // Under READ COMMITTED, a concurrent DROP TABLE during analyze removes ducklake_table_stats
        // while advancing ducklake_snapshot. Retry on snapshot advancement instead of misclassifying
        // a dropped table's removed stats row as allocator corruption.
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        val latestSnapshot = metadata.fetchOne(ctx, ctx.select(DSL.max(snap.SNAPSHOT_ID)).from(snap))?.value1()
        if (latestSnapshot != null && latestSnapshot != snapshotId) {
            throw TransactionConflictException(
                "Concurrent commit advanced snapshot from $snapshotId to $latestSnapshot during analyze of table $tableId",
                null,
            )
        }

        val existing: DucklakeTableStatsRecord? = ctx.selectFrom(tabstats)
            .where(tabstats.TABLE_ID.eq(tableId))
            .limit(2)
            .fetchOne()
        val nextRowId = TableRowIdAllocator.requireNextRowId(
            ctx, reads, tableId, existing, "analyze", allowFreshEmpty = grossRecordCount == 0L,
        )
        if (existing != null) {
            if (nextRowId < minRequiredNextRowId) {
                throw DucklakeCatalogCorruptionException(
                    "Cannot analyze table $tableId: next_row_id allocator ($nextRowId) is below " +
                        "active row-ID high-water mark ($minRequiredNextRowId)",
                )
            }
            metadata.execute(
                ctx,
                ctx.update(tabstats)
                    .set(tabstats.RECORD_COUNT, grossRecordCount)
                    .set(tabstats.FILE_SIZE_BYTES, totalFileSize)
                    .where(tabstats.TABLE_ID.eq(tableId)),
            )
        }
        else {
            ctx.insertInto(tabstats)
                .set(tabstats.TABLE_ID, tableId)
                .set(tabstats.RECORD_COUNT, 0L)
                // Fresh empty table with no prior data history: seed the allocator at 0.
                .set(tabstats.NEXT_ROW_ID, 0L)
                .set(tabstats.FILE_SIZE_BYTES, 0L)
                .execute()
        }
    }

    private data class InlinedStatsSummary(val grossCount: Long, val maxRowId: Long?)

    /**
     * Rows ever inserted into the table's inlined-data tables that are still there (`begin_snapshot <=
     * S`, deleted or not) plus their highest `row_id`. Flushed rows have been physically removed and
     * are counted through the Parquet file they were flushed into instead.
     */
    private fun summarizeGrossInlinedRows(
        ctx: DSLContext,
        tableId: Long,
        snapshotId: Long,
        schemaVersion: Long,
    ): InlinedStatsSummary {
        var total = 0L
        var maxRowId: Long? = null
        for (inlined in inlinedTablesForStats(ctx, tableId, schemaVersion)) {
            if (!reads.dynamicTableExists(ctx, inlined.name)) continue
            val row = ctx.select(DSL.count(), DSL.max(inlined.rowId))
                .from(inlined.table)
                .where(inlined.beginSnapshot.le(snapshotId))
                .fetchOne()
            if (row != null) {
                total += row.get(0, Long::class.java) ?: 0L
                val tableMax = row.get(1, Long::class.java)
                if (tableMax != null && (maxRowId == null || tableMax > maxRowId)) {
                    maxRowId = tableMax
                }
            }
        }
        return InlinedStatsSummary(total, maxRowId)
    }

    /**
     * `ducklake_table_column_stats`: full replace with aggregates freshly recomputed from the
     * active data files' per-file stats. Live inlined values are not covered, so all global rows
     * are suppressed rather than publishing file-only bounds or retaining stale extrema.
     */
    fun recomputeTableColumnStats(ctx: DSLContext, tableId: Long, snapshotId: Long, schemaVersion: Long) {
        val tabcolst = DUCKLAKE_TABLE_COLUMN_STATS.`as`("tabcolst")
        val rows = if (hasLiveInlinedRows(ctx, tableId, snapshotId, schemaVersion)) emptyList()
        else aggregateActiveColumnStats(ctx, tableId, snapshotId)
        metadata.execute(
            ctx,
            ctx.deleteFrom(tabcolst).where(tabcolst.TABLE_ID.eq(tableId)),
        )
        if (rows.isNotEmpty()) {
            ctx.batchInsert(rows).execute()
        }
    }

    /**
     * Folds the active data files' per-file column stats (`ducklake_file_column_stats`) into one
     * `ducklake_table_column_stats` row per column, comparing min/max by type (numeric, not
     * lexicographic). Missing coverage or unreliable bounds suppress the global row; a later upstream
     * INSERT could otherwise mistake NULL bounds for an empty column and resurrect them.
     */
    private fun aggregateActiveColumnStats(
        ctx: DSLContext,
        tableId: Long,
        snapshotId: Long,
    ): List<DucklakeTableColumnStatsRecord> {
        val tabcolst = DUCKLAKE_TABLE_COLUMN_STATS.`as`("tabcolst")
        val aggregates = aggregateFileColumnStats(ctx, tableId, snapshotId).filterValues { it.canPublish }
        return aggregates.map { (columnId, stats) ->
            ctx.newRecord(tabcolst).apply {
                setTableId(tableId)
                setColumnId(columnId)
                setContainsNull(stats.containsNull)
                setContainsNan(stats.containsNan)
                setMinValue(stats.minValue)
                setMaxValue(stats.maxValue)
            }
        }
    }

    /** Tracks file coverage in the same query as the stats: an omitted row is not an all-NULL column. */
    private fun aggregateFileColumnStats(
        ctx: DSLContext,
        tableId: Long,
        snapshotId: Long,
    ): Map<Long, AggregatedColumnStats> {
        val columnTypes: Map<Long, String> = CatalogColumnTypes.load(ctx, tableId, snapshotId)
        val colstats = DUCKLAKE_FILE_COLUMN_STATS.`as`("colstats")
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val nonemptyFiles = mutableSetOf<Long>()
        val coveredFiles = mutableMapOf<Long, MutableSet<Long>>()
        val aggregates = linkedMapOf<Long, AggregatedColumnStats>()
        forEachFileColumnStatistic(ctx, tableId, snapshotId) { r ->
            val fileId = orZero(r.get(file.DATA_FILE_ID))
            val recordCount = r.get(file.RECORD_COUNT)
            if (recordCount != 0L) nonemptyFiles.add(fileId)
            r.get(colstats.COLUMN_ID)?.let { columnId ->
                coveredFiles.getOrPut(columnId) { mutableSetOf() }.add(fileId)
                aggregates.getOrPut(columnId) { AggregatedColumnStats(columnTypes[columnId]) }.merge(
                    DucklakeFileColumnStats(columnId, orZero(r.get(colstats.COLUMN_SIZE_BYTES)),
                        r.get(colstats.VALUE_COUNT), r.get(colstats.NULL_COUNT), r.get(colstats.MIN_VALUE),
                        r.get(colstats.MAX_VALUE), r.get(colstats.CONTAINS_NAN)),
                    recordCount,
                )
            }
        }
        for ((columnId, stats) in aggregates) {
            if (!coveredFiles.getValue(columnId).containsAll(nonemptyFiles)) stats.merge(null, null)
        }
        return aggregates
    }

    /** The planning query for one page of file column statistics. */
    fun fileColumnStatisticsQuery(
        ctx: DSLContext, tableId: Long, snapshotId: Long, after: Pair<Long, Long>? = null,
    ): ResultQuery<*> {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val stats = DUCKLAKE_FILE_COLUMN_STATS.`as`("colstats")
        val withholdBounds = reads.readsSpec11Catalog(ctx)
        val nullText = DSL.field("NULL", String::class.java)
        val minValue = if (withholdBounds) nullText.`as`(stats.MIN_VALUE) else stats.MIN_VALUE
        val maxValue = if (withholdBounds) nullText.`as`(stats.MAX_VALUE) else stats.MAX_VALUE
        val columnKey = DSL.coalesce(stats.COLUMN_ID, DSL.inline(-1L))
        val cursor = after?.let { (id, column) ->
            file.DATA_FILE_ID.gt(id).or(file.DATA_FILE_ID.eq(id).and(columnKey.gt(column)))
        } ?: DSL.noCondition()
        return ctx.select(file.DATA_FILE_ID, file.RECORD_COUNT, stats.COLUMN_ID, stats.COLUMN_SIZE_BYTES,
            stats.VALUE_COUNT, stats.NULL_COUNT, stats.CONTAINS_NAN, minValue, maxValue)
            .from(file).leftJoin(stats).on(stats.DATA_FILE_ID.eq(file.DATA_FILE_ID).and(stats.TABLE_ID.eq(tableId)))
            .where(file.TABLE_ID.eq(tableId)).and(activeAt(file, snapshotId)).and(cursor)
            .orderBy(file.DATA_FILE_ID, columnKey).limit(STATISTICS_PAGE + 1)
    }

    private fun forEachFileColumnStatistic(
        ctx: DSLContext,
        tableId: Long,
        snapshotId: Long,
        consume: (Record) -> Unit,
    ) {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val stats = DUCKLAKE_FILE_COLUMN_STATS.`as`("colstats")
        fun key(row: Record): Pair<Long, Long> =
            requireNotNull(row.get(file.DATA_FILE_ID)) to (row.get(stats.COLUMN_ID) ?: -1L)
        var after: Pair<Long, Long>? = null
        var inspected = 0
        var more = true
        while (more) {
            val page = metadata.fetch(ctx, fileColumnStatisticsQuery(ctx, tableId, snapshotId, after))
            if (page.zipWithNext().any { (left, right) -> key(left) == key(right) }) {
                throw DucklakeCatalogCorruptionException("Duplicate file-column statistics for table $tableId")
            }
            // One bounded lookahead row detects duplicates at a page boundary; never cap an unbounded fetch.
            val batch = page.take(STATISTICS_PAGE)
            inspected += batch.size
            require(inspected <= 4_194_304) { "Statistics file/column traversal budget exceeded" }
            batch.forEach(consume)
            after = batch.lastOrNull()?.let { key(it) }
            more = page.size > STATISTICS_PAGE
        }
    }

    private companion object {
        const val STATISTICS_PAGE = 1024
    }
}
