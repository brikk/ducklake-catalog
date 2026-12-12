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
import java.util.Locale
import java.util.OptionalInt

/** Data-file pruning by per-file column statistics (`ducklake_file_column_stats`). */
internal class JdbcDucklakeRangePruning(private val reads: JdbcDucklakeReadContext) {
    private val dsl get() = reads.dsl

    fun findDataFileIdsInRange(tableId: Long, snapshotId: Long, predicate: ColumnRangePredicate): List<Long> {
        val ctx = dsl
        if (reads.readsSpec11Catalog(ctx)) {
            // The legacy predicate has no endpoint exactness, so no 1.1 bound may exclude a file
            // (including defaults, NaNs and unknowns).
            val file = DUCKLAKE_DATA_FILE.`as`("file")
            return ctx.select(file.DATA_FILE_ID).from(file).where(file.TABLE_ID.eq(tableId))
                .and(activeAt(file, snapshotId)).orderBy(file.DATA_FILE_ID).fetch(file.DATA_FILE_ID)
        }
        val columnId = predicate.columnId

        val col = DUCKLAKE_COLUMN.`as`("col")
        val columnType: String? = dsl.select(col.COLUMN_TYPE)
            .from(col)
            .where(col.TABLE_ID.eq(tableId))
            .and(col.COLUMN_ID.eq(columnId))
            .and(activeAt(col, snapshotId))
            .fetchOne(col.COLUMN_TYPE)
        if (columnType == null) {
            return emptyList()
        }

        val lowerBound: Comparable<*>? = parseStatValue(columnType, predicate.minValue)
        val upperBound: Comparable<*>? = parseStatValue(columnType, predicate.maxValue)

        val colstats = DUCKLAKE_FILE_COLUMN_STATS.`as`("colstats")
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        // LEFT JOIN: a file with no stats row for this column (it predates an ADD COLUMN, upstream
        // issue 1135, or its stats were never recorded) must be retained. Pruning may only exclude
        // files whose stats prove no row can match.
        return reads.metadata.fetch(
            dsl,
            dsl.select(
                file.DATA_FILE_ID,
                colstats.DATA_FILE_ID,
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
                .and(activeAt(file, snapshotId)),
        ) { r -> r }
            .asSequence()
            .filter { r ->
                rangePruneRetainsFile(
                    columnType,
                    columnId,
                    r.get(file.DATA_FILE_ID),
                    hasStatsRow = r.get(colstats.DATA_FILE_ID) != null,
                    lowerBound,
                    upperBound,
                    r.get(colstats.MIN_VALUE),
                    r.get(colstats.MAX_VALUE),
                    r.get(colstats.CONTAINS_NAN),
                )
            }
            .map { r -> r.get(file.DATA_FILE_ID) }
            .toList()
    }

    /**
     * Whether a data file survives range pruning for one column predicate. A file is retained
     * (returns true) when it has no stats row for the column (unknown → cannot prove exclusion),
     * when its stored bounds are provably corrupt, or when its `[min, max]` overlaps the
     * predicate's `[lower, upper]`. Pruning may only exclude files whose stats prove no row can
     * match.
     *
     * Corrupt bounds (`min > max`, type-aware) are treated as unreliable and never prune: the
     * known source is DuckDB <= 1.5.4's swapped 128-bit `DECIMAL` `RETURN_STATS` (fixed upstream
     * in 1.5.5, commit `7adf7a70b`), whose bad bounds persist in already-written
     * `ducklake_file_column_stats` until those files are rewritten.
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
        columnId: Long,
        dataFileId: Long?,
        hasStatsRow: Boolean,
        lowerBound: Comparable<*>?,
        upperBound: Comparable<*>?,
        rawMin: String?,
        rawMax: String?,
        containsNan: Boolean?,
    ): Boolean {
        if (!hasStatsRow) {
            return true
        }
        if (DucklakeStatTypes.numericStatsSwapped(columnType, rawMin, rawMax)) {
            log.log(
                System.Logger.Level.DEBUG,
                "Skipping range prune for data_file {0} column {1}: swapped stats min={2} max={3}",
                dataFileId,
                columnId,
                rawMin,
                rawMax,
            )
            return true
        }
        val nanInvalidatesMax = DucklakeStatTypes.isFloatType(columnType) && containsNan != false
        val effectiveMax: String? = if (nanInvalidatesMax) null else rawMax
        val minStat = parseStatValue(columnType, rawMin)
        val maxStat = parseStatValue(columnType, effectiveMax)
        if (isInvertedTimeTzBounds(columnType, minStat, maxStat)) {
            return true
        }
        return isWithinBounds(lowerBound, upperBound, minStat, maxStat)
    }

    private fun isInvertedTimeTzBounds(columnType: String, minStat: Comparable<*>?, maxStat: Comparable<*>?): Boolean {
        if (columnType.trim().lowercase(Locale.ROOT) != "timetz") {
            return false
        }
        val minVsMax = compareValues(minStat, maxStat)
        return minVsMax.isPresent && minVsMax.asInt > 0
    }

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

    private companion object {
        val log: System.Logger = System.getLogger(JdbcDucklakeCatalog::class.java.name)
    }
}
