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
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_INLINED_DATA_TABLES
import dev.brikk.ducklake.catalog.schema.tables.DucklakeDataFileTable
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableStatsRecord
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL

/**
 * Shared fail-closed validation for `ducklake_table_stats.next_row_id` across inserts, rewrites,
 * and ANALYZE. Prevents missing, NULL, or negative allocator state on populated or historical
 * tables from restarting or lowering the row-ID high-water mark.
 */
internal object TableRowIdAllocator {
    private const val INLINE_REGISTRY_PAGE_SIZE = 256
    private const val MAX_INLINE_REGISTRY_BUDGET = 65536

    /**
     * True if [tableId] has any data-file history (active or ended), any inlined-delete ledger
     * rows, or any registered inlined-data table with historical rows (live or ended) or
     * unprovable emptiness (missing physical table, corrupt registry row, or budget exceeded).
     *
     * Native DuckDB registers an empty inlined table in `ducklake_inlined_data_tables` on
     * `CREATE TABLE` when `data_inlining_row_limit > 0`, without creating `ducklake_table_stats`.
     * Bounded keyset pagination and `LIMIT 1` probes distinguish fresh empty registrations from
     * real historical rows.
     */
    fun hasPriorTableData(ctx: DSLContext, reads: JdbcDucklakeReadContext, tableId: Long): Boolean {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        if (reads.metadata.fetchOne(
                ctx,
                ctx.selectOne().from(file).where(file.TABLE_ID.eq(tableId)).limit(1),
            ) != null
        ) {
            return true
        }
        val inlinedDeleteName = "ducklake_inlined_delete_$tableId"
        if (reads.dynamicTableExists(ctx, inlinedDeleteName) &&
            reads.metadata.fetchOne(
                ctx,
                ctx.selectOne().from(DSL.table(DSL.name(inlinedDeleteName))).limit(1),
            ) != null
        ) {
            return true
        }
        return hasPriorInlinedData(ctx, reads, tableId)
    }

    private fun hasPriorInlinedData(ctx: DSLContext, reads: JdbcDucklakeReadContext, tableId: Long): Boolean {
        if (!reads.dynamicTableExists(ctx, "ducklake_inlined_data_tables")) {
            return false
        }
        val registry = DUCKLAKE_INLINED_DATA_TABLES.`as`("inlined")
        val corruptRegistry = reads.metadata.fetchOne(
            ctx,
            ctx.selectOne()
                .from(registry)
                .where(registry.TABLE_ID.eq(tableId))
                .and(registry.SCHEMA_VERSION.isNull.or(registry.SCHEMA_VERSION.lt(0L)))
                .limit(1),
        ) != null
        if (corruptRegistry) {
            return true
        }
        var after: Long? = null
        var inspected = 0
        while (true) {
            val page = reads.metadata.fetch(
                ctx,
                ctx.selectDistinct(registry.SCHEMA_VERSION)
                    .from(registry)
                    .where(registry.TABLE_ID.eq(tableId))
                    .and(after?.let { registry.SCHEMA_VERSION.gt(it) } ?: DSL.noCondition())
                    .orderBy(registry.SCHEMA_VERSION)
                    .limit(INLINE_REGISTRY_PAGE_SIZE),
            ) { it.get(0, Long::class.javaObjectType) }.filterNotNull()
            if (page.isEmpty()) {
                return false
            }
            inspected += page.size
            if (inspected > MAX_INLINE_REGISTRY_BUDGET) {
                return true
            }
            for (schemaVersion in page) {
                val inlined = reads.inlinedDataTable(ctx, tableId, schemaVersion)
                if (!reads.dynamicTableExists(ctx, inlined.name)) {
                    // A registered inline table whose physical table is absent cannot be proven empty.
                    return true
                }
                if (reads.metadata.fetchOne(ctx, ctx.selectOne().from(inlined.table).limit(1)) != null) {
                    return true
                }
            }
            if (page.size < INLINE_REGISTRY_PAGE_SIZE) {
                return false
            }
            after = page.last()
        }
    }

    /**
     * Bounded active-file check proving the proposed allocation interval `[nextRowId, nextRowId +
     * batchRecords)` (or `[nextRowId, nextRowId + 1)` when [batchRecords] is `0`, as in ANALYZE)
     * does not conflict with any active data file.
     *
     * - Independent count floor: any non-empty active non-partial file (`partial_max IS NULL`)
     *   contains `record_count` distinct row IDs, so `next_row_id` must be at least
     *   `record_count`; any non-empty partial file requires `next_row_id >= 1` (repeated inlined
     *   UPDATE versions can duplicate row IDs, so `record_count` is not a valid floor there).
     * - Claimed contiguous range intersection: a non-partial file claims `[row_id_start,
     *   row_id_start + record_count)` and a partial file conservatively claims `[row_id_start,
     *   row_id_start + 1)`. Any active file whose claimed range intersects or is straddled by the
     *   proposed allocation interval is rejected without overlap exemptions. A start strictly
     *   above the proposed last allocated ID cannot collide now and may be an overridden
     *   embedded-lineage hint rather than proof of stale state.
     */
    fun assertAllocatorNotBelowActiveFiles(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        nextRowId: Long,
        batchRecords: Long = 0L,
        operation: String = "insert into",
        activeAtSnapshotId: Long? = null,
    ) {
        require(batchRecords >= 0L) { "batchRecords must be nonnegative ($batchRecords)" }
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val fileActive = activeCondition(file, activeAtSnapshotId)
        val fileSpan = activeRangeSpan(file)
        val allocStart = DSL.inline(nextRowId)
        val allocSpan = DSL.inline(if (batchRecords > 0L) batchRecords else 1L)

        val rangeConflicts = file.ROW_ID_START.isNotNull
            .and(file.ROW_ID_START.ge(0L))
            .and(startsBeforeEnd(allocStart, file.ROW_ID_START, fileSpan))
            .and(startsBeforeEnd(file.ROW_ID_START, allocStart, allocSpan))

        val hasConflict = reads.metadata.fetchOne(
            ctx,
            ctx.selectOne()
                .from(file)
                .where(file.TABLE_ID.eq(tableId))
                .and(fileActive)
                .and(file.RECORD_COUNT.gt(0L))
                .and(fileSpan.gt(nextRowId).or(rangeConflicts))
                .limit(1),
        ) != null
        if (hasConflict) {
            corrupt(
                "Cannot $operation table $tableId: next_row_id allocator ($nextRowId) is below " +
                    "an active data file's allocated row-ID range",
            )
        }
    }

    private fun activeCondition(file: DucklakeDataFileTable, activeAtSnapshotId: Long?): Condition =
        if (activeAtSnapshotId == null) file.END_SNAPSHOT.isNull else SnapshotRange.activeAt(file, activeAtSnapshotId)

    private fun activeRangeSpan(file: DucklakeDataFileTable): Field<Long?> =
        DSL.`when`(file.PARTIAL_MAX.isNull, file.RECORD_COUNT).otherwise(DSL.inline(1L))

    /**
     * Overflow-safe SQL condition for `a < b + bSpan` assuming `a >= 0`, `b >= 0`, `bSpan >= 1`.
     * When `a >= b >= 0`, `a - b` lies in `[0, Long.MAX_VALUE]` and never overflows 64-bit BIGINT.
     */
    private fun startsBeforeEnd(a: Field<Long?>, b: Field<Long?>, bSpan: Field<Long?>): Condition {
        val diff = DSL.`when`(a.ge(b).and(b.ge(0L)), a.minus(b)).otherwise(DSL.inline(0L))
        return a.lt(b).or(a.ge(b).and(b.ge(0L)).and(bSpan.gt(diff)))
    }

    /**
     * Returns the validated `next_row_id` allocator for [tableId], or `0L` only when
     * [allowFreshEmpty] is true and [tableId] has no prior data-file or inlined-table history.
     */
    fun requireNextRowId(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        existingStats: DucklakeTableStatsRecord?,
        operation: String,
        allowFreshEmpty: Boolean,
    ): Long {
        if (existingStats != null) {
            val nextRowId = existingStats.nextRowId
                ?: corrupt("Cannot $operation table $tableId: next_row_id allocator is NULL")
            if (nextRowId < 0) {
                corrupt("Cannot $operation table $tableId: next_row_id allocator is negative ($nextRowId)")
            }
            return nextRowId
        }
        if (!allowFreshEmpty || hasPriorTableData(ctx, reads, tableId)) {
            corrupt("Cannot $operation table $tableId without its next_row_id allocator")
        }
        return 0L
    }

    private fun corrupt(message: String): Nothing = throw DucklakeCatalogCorruptionException(message)
}
