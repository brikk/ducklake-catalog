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
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableStatsRecord
import org.jooq.DSLContext

/**
 * Shared fail-closed validation for `ducklake_table_stats.next_row_id` across inserts, rewrites,
 * and ANALYZE. Prevents missing, NULL, or negative allocator state on populated or historical
 * tables from restarting or lowering the row-ID high-water mark.
 */
internal object TableRowIdAllocator {
    /** True if [tableId] has any data-file history (active or ended) or registered inlined tables. */
    fun hasPriorTableData(ctx: DSLContext, reads: JdbcDucklakeReadContext, tableId: Long): Boolean {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        if (ctx.fetchExists(ctx.selectOne().from(file).where(file.TABLE_ID.eq(tableId)))) {
            return true
        }
        if (!reads.dynamicTableExists(ctx, "ducklake_inlined_data_tables")) {
            return false
        }
        val inlined = DUCKLAKE_INLINED_DATA_TABLES.`as`("inlined")
        return ctx.fetchExists(ctx.selectOne().from(inlined).where(inlined.TABLE_ID.eq(tableId)))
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
