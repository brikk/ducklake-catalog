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
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_COLUMN_STATS
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.OptionalInt

/** Data-file pruning by per-file column statistics (`ducklake_file_column_stats`). */
internal class JdbcDucklakeRangePruning(private val reads: JdbcDucklakeReadContext) {
    private val dsl get() = reads.dsl

    fun findDataFileIdsInRange(
        tableId: Long,
        snapshotId: Long,
        predicate: ColumnRangePredicate,
        pageSize: Int = FILE_PAGE_SIZE,
    ): List<Long> {
        require(pageSize in 1..FILE_PAGE_SIZE) { "Range-pruning page size must be in 1..$FILE_PAGE_SIZE" }
        val ctx = dsl
        if (reads.readsSpec11Catalog(ctx)) {
            // The legacy predicate has no endpoint exactness, so no 1.1 bound may exclude a file
            // (including defaults, NaNs and unknowns).
            return activeDataFileIds(ctx, tableId, snapshotId, pageSize)
        }
        val columnId = predicate.columnId
        val column = loadColumnSchema(ctx, tableId, snapshotId, columnId) ?: return emptyList()
        val columnType = column.type ?: return emptyList()
        val requiredColumn = isRequiredColumn(ctx, tableId, snapshotId, column)

        val lowerBound: Comparable<*>? = parseStatValue(columnType, predicate.minValue)
        val upperBound: Comparable<*>? = parseStatValue(columnType, predicate.maxValue)

        val colstats = DUCKLAKE_FILE_COLUMN_STATS.`as`("colstats")
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val retained = mutableListOf<Long>()
        var after: Long? = null
        var inspected = 0
        var more = true
        while (more) {
            // LEFT JOIN: a file with no stats row for this column (it predates an ADD COLUMN, upstream
            // issue 1135, or its stats were never recorded) must be retained. Pruning may only exclude
            // files whose stats prove no row can match.
            val page = reads.metadata.fetch(
                ctx,
                ctx.select(
                    file.DATA_FILE_ID,
                    colstats.DATA_FILE_ID,
                    colstats.VALUE_COUNT,
                    colstats.NULL_COUNT,
                    colstats.MIN_VALUE,
                    colstats.MAX_VALUE,
                    colstats.CONTAINS_NAN,
                )
                    .from(file)
                    .leftJoin(colstats)
                    .on(
                        colstats.DATA_FILE_ID.eq(file.DATA_FILE_ID)
                            .and(colstats.TABLE_ID.eq(tableId))
                            .and(colstats.COLUMN_ID.eq(columnId)),
                    )
                    .where(file.TABLE_ID.eq(tableId))
                    .and(activeAt(file, snapshotId))
                    .and(after?.let { file.DATA_FILE_ID.gt(it) } ?: DSL.noCondition())
                    .orderBy(file.DATA_FILE_ID)
                    .limit(pageSize + 1),
            ) { r ->
                val dataFileId = r.get(file.DATA_FILE_ID)
                    ?: throw DucklakeCatalogCorruptionException(
                        "NULL data_file_id in ducklake_data_file for table $tableId",
                    )
                FileColumnStatRow(
                    dataFileId = dataFileId,
                    hasStatsRow = r.get(colstats.DATA_FILE_ID) != null,
                    valueCount = r.get(colstats.VALUE_COUNT),
                    nullCount = r.get(colstats.NULL_COUNT),
                    rawMin = r.get(colstats.MIN_VALUE),
                    rawMax = r.get(colstats.MAX_VALUE),
                    containsNan = r.get(colstats.CONTAINS_NAN),
                )
            }
            if (page.zipWithNext().any { (left, right) -> left.dataFileId >= right.dataFileId }) {
                throw DucklakeCatalogCorruptionException(
                    "Duplicate or unordered file-column statistics for table $tableId column $columnId",
                )
            }
            val batch = page.take(pageSize)
            inspected += batch.size
            require(inspected <= MAX_INSPECTED_FILES) {
                "Range-pruning file traversal budget exceeded for table $tableId"
            }
            for (row in batch) {
                if (rangePruneRetainsFile(columnType, requiredColumn, columnId, row, lowerBound, upperBound)) {
                    retained.add(row.dataFileId)
                }
            }
            after = batch.lastOrNull()?.dataFileId
            more = page.size > pageSize
        }
        return retained
    }

    private fun activeDataFileIds(
        ctx: DSLContext,
        tableId: Long,
        snapshotId: Long,
        pageSize: Int,
    ): List<Long> {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val ids = mutableListOf<Long>()
        var after: Long? = null
        var more = true
        while (more) {
            val page = reads.metadata.fetch(
                ctx,
                ctx.select(file.DATA_FILE_ID)
                    .from(file)
                    .where(file.TABLE_ID.eq(tableId))
                    .and(activeAt(file, snapshotId))
                    .and(after?.let { file.DATA_FILE_ID.gt(it) } ?: DSL.noCondition())
                    .orderBy(file.DATA_FILE_ID)
                    .limit(pageSize + 1),
            ) { r ->
                r.get(file.DATA_FILE_ID)
                    ?: throw DucklakeCatalogCorruptionException(
                        "NULL data_file_id in ducklake_data_file for table $tableId",
                    )
            }
            if (page.zipWithNext().any { (left, right) -> left >= right }) {
                throw DucklakeCatalogCorruptionException(
                    "Duplicate or unordered data_file_id in ducklake_data_file for table $tableId",
                )
            }
            val batch = page.take(pageSize)
            require(ids.size + batch.size <= MAX_INSPECTED_FILES) {
                "Range-pruning file traversal budget exceeded for table $tableId"
            }
            ids.addAll(batch)
            after = batch.lastOrNull()
            more = page.size > pageSize
        }
        return ids
    }

    private fun loadColumnSchema(
        ctx: DSLContext,
        tableId: Long,
        snapshotId: Long,
        columnId: Long,
    ): ColumnSchema? {
        val col = DUCKLAKE_COLUMN.`as`("col")
        val typeField = DSL.substring(col.COLUMN_TYPE, 1, MAX_TYPE_TEXT + 1).`as`(col.COLUMN_TYPE)
        val rows = reads.metadata.fetch(
            ctx,
            ctx.select(typeField, col.NULLS_ALLOWED, col.PARENT_COLUMN)
                .from(col)
                .where(col.TABLE_ID.eq(tableId))
                .and(col.COLUMN_ID.eq(columnId))
                .and(activeAt(col, snapshotId))
                .limit(2),
        ) { r ->
            val type = r.get(col.COLUMN_TYPE)
            if (type != null && type.length > MAX_TYPE_TEXT) {
                throw DucklakeCatalogCorruptionException(
                    "Invalid active column type for column $columnId in table $tableId",
                )
            }
            ColumnSchema(
                type = type,
                nullsAllowed = r.get(col.NULLS_ALLOWED),
                parentColumn = r.get(col.PARENT_COLUMN),
            )
        }
        if (rows.isEmpty()) {
            return null
        }
        if (rows.size > 1) {
            throw DucklakeCatalogCorruptionException(
                "Duplicate active column $columnId for table $tableId at snapshot $snapshotId",
            )
        }
        return rows.single()
    }

    /**
     * True only when the column is known to be non-nullable at every enclosing level: a top-level
     * `nulls_allowed = false` column, or a nested `nulls_allowed = false` column whose ancestors
     * are all required `struct` columns. Lists, maps, and nullable ancestors can legitimately record
     * `null_count > 0` on leaf columns in Parquet.
     */
    private fun isRequiredColumn(
        ctx: DSLContext,
        tableId: Long,
        snapshotId: Long,
        column: ColumnSchema,
    ): Boolean {
        if (column.nullsAllowed != false) {
            return false
        }
        var parentId = column.parentColumn ?: return true
        val visited = hashSetOf<Long>()
        var depth = 0
        while (depth < MAX_COLUMN_ANCESTOR_DEPTH) {
            if (!visited.add(parentId)) {
                return false
            }
            val parent = loadColumnSchema(ctx, tableId, snapshotId, parentId) ?: return false
            if (parent.nullsAllowed != false || !isStructType(parent.type)) {
                return false
            }
            parentId = parent.parentColumn ?: return true
            depth++
        }
        return false
    }

    /**
     * Whether a data file survives range pruning for one column predicate. A file is retained
     * (returns true) when it has no stats row for the column (unknown → cannot prove exclusion),
     * when its stored stats are provably contradictory or corrupt, or when its `[min, max]`
     * overlaps the predicate's `[lower, upper]`. Pruning may only exclude files whose stats prove
     * no row can match.
     *
     * Contradictory per-file stats fail open across all column types:
     * - negative `value_count` or `null_count`;
     * - `null_count > 0` on a column whose schema is known to forbid NULLs (e.g. legacy `add_files`
     *   persisting `null_count = num_values` on required leaves);
     * - `value_count == 0` paired with a non-null `min_value` / `max_value` or `contains_nan = true`
     *   (e.g. legacy `add_files` persisting `value_count = 0` with `min/max = 0`);
     * - swapped bounds (`min > max` under the active type comparator), including DuckDB <= 1.5.4's
     *   swapped 128-bit `DECIMAL` `RETURN_STATS`.
     *
     * Genuine all-null files (`value_count == 0`, `null_count > 0`, `min_value == null`,
     * `max_value == null` on a nullable column) have null bounds and are retained without pruning
     * or error.
     *
     * Float `NaN`: DuckLake/Parquet float `min`/`max` exclude `NaN`, and `NaN` sorts above every
     * non-NaN value. So for a `FLOAT`/`DOUBLE` column whose `contains_nan` is not explicitly
     * `FALSE`, the stored `max` is not a valid upper bound and is treated as unbounded; the stored
     * `min` still is a valid lower bound. This mirrors upstream DuckLake, which appends
     * `OR contains_nan` to the pushed-down `> / >=` filter (`ducklake_metadata_manager.cpp`).
     */
    @Suppress("LongParameterList")
    private fun rangePruneRetainsFile(
        columnType: String,
        requiredColumn: Boolean,
        columnId: Long,
        row: FileColumnStatRow,
        lowerBound: Comparable<*>?,
        upperBound: Comparable<*>?,
    ): Boolean {
        if (!row.hasStatsRow) {
            return true
        }
        val minStat = parseStatValue(columnType, row.rawMin)
        val maxStat = parseStatValue(columnType, row.rawMax)
        val contradiction = statContradiction(requiredColumn, row, minStat, maxStat)
        if (contradiction != null) {
            log.log(
                System.Logger.Level.DEBUG,
                "Skipping range prune for data_file {0} column {1}: {2}",
                row.dataFileId,
                columnId,
                contradiction,
            )
            return true
        }
        val nanInvalidatesMax = DucklakeStatTypes.isFloatType(columnType) && row.containsNan != false
        val effectiveMax: Comparable<*>? = if (nanInvalidatesMax) null else maxStat
        if (DucklakeStatTypes.isInvertedTimeTzPair(minStat, effectiveMax)) {
            return true
        }
        return isWithinBounds(lowerBound, upperBound, minStat, effectiveMax)
    }

    private fun statContradiction(
        requiredColumn: Boolean,
        row: FileColumnStatRow,
        minStat: Comparable<*>?,
        maxStat: Comparable<*>?,
    ): String? {
        if (hasNegativeCount(row)) {
            return "negative counts value_count=${row.valueCount} null_count=${row.nullCount}"
        }
        if (requiredColumn && isPositive(row.nullCount)) {
            return "required column has null_count=${row.nullCount}"
        }
        if (row.valueCount == 0L && hasNonNullBoundOrNan(row)) {
            return "zero value_count with non-null bounds/nan min=${row.rawMin} max=${row.rawMax}"
        }
        val minVsMax = compareValues(minStat, maxStat)
        if (minVsMax.isPresent && minVsMax.asInt > 0) {
            return "swapped bounds min=${row.rawMin} max=${row.rawMax}"
        }
        return null
    }

    private fun hasNegativeCount(row: FileColumnStatRow): Boolean =
        isNegative(row.valueCount) || isNegative(row.nullCount)

    private fun isNegative(count: Long?): Boolean = count != null && count < 0L

    private fun isPositive(count: Long?): Boolean = count != null && count > 0L

    private fun hasNonNullBoundOrNan(row: FileColumnStatRow): Boolean =
        row.rawMin != null || row.rawMax != null || row.containsNan == true

    private fun isStructType(type: String?): Boolean =
        type != null && type.trim().equals("struct", ignoreCase = true)

    private fun parseStatValue(columnType: String, value: String?): Comparable<*>? =
        DucklakeStatTypes.parseStat(columnType, value)

    private fun isWithinBounds(
        lowerBound: Comparable<*>?,
        upperBound: Comparable<*>?,
        minStat: Comparable<*>?,
        maxStat: Comparable<*>?,
    ): Boolean {
        val lowerVsMax = compareValues(lowerBound, maxStat)
        if (lowerVsMax.isPresent && lowerVsMax.asInt > 0) {
            return false
        }

        val upperVsMin = compareValues(upperBound, minStat)
        return upperVsMin.isEmpty || upperVsMin.asInt >= 0
    }

    @Suppress("UNCHECKED_CAST")
    private fun compareValues(left: Comparable<*>?, right: Comparable<*>?): OptionalInt {
        if (left == null || right == null) {
            return OptionalInt.empty()
        }
        return try {
            OptionalInt.of((left as Comparable<Any>).compareTo(right))
        }
        catch (_: RuntimeException) {
            // Type mismatch or non-comparable values: never prune on them.
            OptionalInt.empty()
        }
    }

    private data class ColumnSchema(
        val type: String?,
        val nullsAllowed: Boolean?,
        val parentColumn: Long?,
    )

    private data class FileColumnStatRow(
        val dataFileId: Long,
        val hasStatsRow: Boolean,
        val valueCount: Long?,
        val nullCount: Long?,
        val rawMin: String?,
        val rawMax: String?,
        val containsNan: Boolean?,
    )

    private companion object {
        val log: System.Logger = System.getLogger(JdbcDucklakeCatalog::class.java.name)
        const val FILE_PAGE_SIZE = 1024
        const val MAX_INSPECTED_FILES = 4_194_304
        const val MAX_COLUMN_ANCESTOR_DEPTH = 64
        const val MAX_TYPE_TEXT = 256
    }
}
