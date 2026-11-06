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

import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableColumnStatsRecord

/** One column's table-level statistics, folded from per-file statistics (`ducklake_table_column_stats`). */
internal class AggregatedColumnStats(private val columnType: String?) {
    private val nullFlag = TriStateFlag()
    private val nanFlag = TriStateFlag()

    /** Table-level `contains_null` for the merged files; `null` when a file lacks a null count. */
    val containsNull: Boolean? get() = nullFlag.value

    /** Table-level `contains_nan` for the merged files; `null` when a file lacks the flag. */
    val containsNan: Boolean? get() = globalContainsNan(columnType, nanFlag.value)
    private val bounds = DucklakeStatTypes.BoundsAccumulator(columnType)
    val minValue: String? get() = bounds.min
    val maxValue: String? get() = bounds.max

    /** Global numeric stats must not expose a one-sided bound or an unknown-as-empty row. */
    val canPublish: Boolean get() = !bounds.hasValues || (minValue != null && maxValue != null)
    var valueCount: Long? = 0L
        private set
    var nullCount: Long? = 0L
        private set
    var sizeBytes: Long = 0L
        private set

    fun mergeExisting(stats: DucklakeTableColumnStatsRecord) {
        nullFlag.merge(stats.containsNull)
        nanFlag.merge(stats.containsNan)
        bounds.merge(statText(stats.minValue), statText(stats.maxValue))
    }

    fun merge(stats: DucklakeFileColumnStats?, recordCount: Long?) {
        sizeBytes += stats?.columnSizeBytes ?: 0L
        if (recordCount == 0L) return
        val countsKnown = stats?.hasCounts == true && stats.valueCount!! >= 0L && stats.nullCount!! >= 0L
        val values = if (countsKnown) stats.valueCount else null
        val nulls = if (countsKnown) stats.nullCount else null
        if (countsKnown) {
            valueCount = valueCount?.plus(stats.valueCount)
            nullCount = nullCount?.plus(stats.nullCount)
        }
        else {
            valueCount = null
            nullCount = null
        }
        nullFlag.merge(nulls?.let { it > 0 })
        nanFlag.merge(stats?.containsNan)
        val nanFile = DucklakeStatTypes.isFloatType(columnType) && stats?.containsNan == true
        val fileMin = if (nanFile) null else statText(stats?.minValue)
        val fileMax = if (nanFile) null else statText(stats?.maxValue)
        bounds.merge(fileMin, fileMax, values, nulls)
    }
}

/**
 * Upstream `MergeStats` for a boolean statistic: any file that does not carry it makes the
 * merged value unknown (`null`), otherwise it is the OR of the files' values.
 */
private class TriStateFlag {
    private var unknown = false
    private var set = false

    fun merge(fileValue: Boolean?) {
        when (fileValue) {
            null -> unknown = true
            true -> set = true
            false -> Unit
        }
    }

    /** `null` = unknown. */
    val value: Boolean? get() = if (unknown) null else set
}

/** A stat bound as stored: NULL when it contains a NUL byte (upstream `StatsToString`). */
internal fun statText(value: String?): String? = if (value != null && value.indexOf('\u0000') >= 0) null else value

/**
 * `ducklake_table_column_stats.contains_nan` per upstream: for FLOAT/DOUBLE columns an explicit
 * boolean (`false` when no file has NaN: DuckDB only builds float global stats when
 * `has_contains_nan && !contains_nan`, so NULL would leave it with no stats at all,
 * `ducklake_stats.cpp`); for every other type SQL NULL (NaN is not representable).
 */
private fun globalContainsNan(columnType: String?, containsNan: Boolean?): Boolean? =
    when {
        !DucklakeStatTypes.isFloatType(columnType) -> null
        else -> containsNan // TRUE / FALSE / NULL (some file did not report it)
    }
