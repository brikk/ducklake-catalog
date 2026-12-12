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

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Type-coverage matrix for the canonical stat comparator. The bug this guards
 * against is lexical comparison of numeric stats: lexically `"12" < "8"`
 * and `"-3" > "-10"`, which corrupts cross-file min/max merges and silently
 * mis-prunes data files. Every numeric canonical type must compare numerically;
 * every non-numeric type keeps (correct) lexical order.
 */
internal class TestDucklakeStatTypes {
    @Test
    fun floatingBoundsUseLogicalPrecisionIncludingSwapDetection() {
        assertThat(DucklakeStatTypes.compareOrNull("0.1", "0.10000000149011612", "float32")).isZero()
        assertThat(DucklakeStatTypes.compareOrNull("0.1", "0.1000000000000000055511151231257827", "float64")).isZero()
        assertThat(DucklakeStatTypes.numericStatsSwapped("float32", "0.10000000149011612", "0.1")).isFalse()
        assertThat(DucklakeStatTypes.compareOrNull("0.1", "0.10000001", "float32")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("-0.0", "0.0", "float32")).isZero()
    }

    @Test
    fun nonfiniteAndOverflowingFloatStatisticsStayUnknown() {
        for (type in listOf("float32", "float64")) {
            for (text in listOf("NaN", "Infinity", "-Infinity", "1e1000", "junk")) {
                assertThat(DucklakeStatTypes.parseStat(type, text)).describedAs("$type $text").isNull()
            }
        }
        assertThat(DucklakeStatTypes.parseStat("float32", "1e40")).isNull()
        assertThat(DucklakeStatTypes.parseStat("decimal(38,0)", "170141183460469231731687303715884105727"))
            .isEqualTo(BigDecimal("170141183460469231731687303715884105727"))
    }

    @Test
    fun timeTzOrderingMatchesDuckDbOffsetTieBreakAndShortSpellings() {
        // Sol #3: equal normalized UTC clock breaks ties by reverse-ordered offset (dtime_tz_t::sort_key).
        assertThat(DucklakeStatTypes.compareOrNull("13:00:00+01", "12:00:00+00", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("12:00:00+00", "11:00:00-01", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("13:00:00+01", "11:00:00-01", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("12:00:00+00:00:01", "11:59:59+00", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("13:05:11+00", "12:34:56-00:30:15", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("24:00:00+01", "23:00:00+00", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("00:00:00+02", "22:00:00+00", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("01:00:00+03", "00:00:00+02", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("24:00:00-02", "02:00:00+00", "timetz")).isPositive()
        assertThat(DucklakeStatTypes.compareOrNull("00:00:00+15:59:59", "24:00:00-15:59:59", "timetz")).isNegative()

        val seeded = DucklakeStatTypes.BoundsAccumulator("timetz").seed("12:00:00+00", "12:00:00+00")
        seeded.merge("13:00:00+01", "13:00:00+01")
        assertThat(seeded.min).isEqualTo("13:00:00+01")
        assertThat(seeded.max).isEqualTo("12:00:00+00")
        seeded.merge("11:00:00-01", "11:00:00-01")
        assertThat(seeded.min).isEqualTo("13:00:00+01")
        assertThat(seeded.max).isEqualTo("11:00:00-01")

        // Neon #1.8: short valid zoned-time spellings with seconds and equivalent zero-offset forms.
        for (utcSpelling in listOf(
            "12:34:56Z", "12:34:56 Z", "12:34:56+00", "12:34:56-00",
            "12:34:56+0000", "12:34:56+00:00", "12:34:56-00:00:00",
            "12:34:56.000000Z", "12:34:56.000000000Z",
        )) {
            assertThat(DucklakeStatTypes.compareOrNull(utcSpelling, "12:34:56+00", "timetz"))
                .describedAs(utcSpelling)
                .isZero()
        }
        for (plusTwoSpelling in listOf(
            "12:34:56+02", "12:34:56 +02", "12:34:56+0200", "12:34:56+02:00", "12:34:56+02:00:00",
        )) {
            assertThat(DucklakeStatTypes.compareOrNull(plusTwoSpelling, "12:34:56+02", "timetz"))
                .describedAs(plusTwoSpelling)
                .isZero()
        }
        assertThat(DucklakeStatTypes.compareOrNull("13:34:56+01", "12:34:56Z", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("12:34:56Z", "11:34:56-01", "timetz")).isNegative()
        assertThat(DucklakeStatTypes.compareOrNull("9:30:00Z", "09:30:00+00", "timetz")).isZero()
        assertThat(DucklakeStatTypes.compareOrNull("24:00:00Z", "24:00:00+00", "timetz")).isZero()
        assertThat(DucklakeStatTypes.parseTemporal("12:34:56Z")).isEqualByComparingTo("45296000000000")
        assertThat(DucklakeStatTypes.parseTemporal("2024-01-01"))
            .isEqualByComparingTo(BigDecimal(java.time.LocalDate.of(2024, 1, 1).toEpochDay()).multiply(BigDecimal("86400000000000")))

        val shortBounds = DucklakeStatTypes.BoundsAccumulator("timetz")
        shortBounds.merge("12:34:56Z", "12:34:56Z")
        shortBounds.merge("13:34:56+01", "13:34:56+01")
        assertThat(shortBounds.min).isEqualTo("13:34:56+01")
        assertThat(shortBounds.max).isEqualTo("12:34:56Z")
    }

    @Test
    fun timeTzUnknownsAndAmbiguousSpellingsFailOpen() {
        // Native DuckDB rejects seconds-omitted zoned TIMETZ, out-of-range offsets, non-finite values, and invalid
        // clocks; bare times depend on session timezone; non-zero sub-microsecond fractions disagree with DuckDB's
        // microsecond truncation. All must return null (unknown) rather than prune unsoundly.
        val unknowns = listOf(
            "12:34Z", "12:34+02", "12:34+02:00", "12:34+0200", "24:00+00", "24:00Z",
            "12:34:56", "12:34",
            "12:34:56.1234565+00", "12:34:56.0000001+00", "24:00:00.0000005+00",
            "00:00:00+16:00:00", "00:00:00-16:00:00", "12:00:00+18:00",
            "12:00:00+02:60", "12:00:00+02:00:60", "12:34:56+023015", "12:34:56+0230:15",
            "12:34:56z", "12:34:56UTC",
            "24:00:00.000001+00", "24:01:00+00", "25:00:00+00", "12:34:56.+00",
            "infinity", "-infinity", "+infinity", "epoch",
            "2024-01-01 12:00:00+02", "Z", "+02",
        )
        for (text in unknowns) {
            assertThat(DucklakeStatTypes.parseStat("timetz", text)).describedAs("timetz $text").isNull()
            assertThat(DucklakeStatTypes.compareOrNull(text, "12:00:00+00", "timetz")).describedAs("timetz $text").isNull()
        }
        val acc = DucklakeStatTypes.BoundsAccumulator("timetz")
        acc.merge("12:00:00+00", "12:00:00+00")
        acc.merge("12:34Z", "12:34+02")
        assertThat(acc.min).isNull()
        assertThat(acc.max).isNull()
        // Negative control: numericStatsSwapped remains restricted to numeric types.
        assertThat(DucklakeStatTypes.numericStatsSwapped("timetz", "11:00:00-01", "13:00:00+01")).isFalse()
    }

    @Test
    fun invertedTimeTzPairPermanentlyInvalidatesBothBounds() {
        // Inverted pair first, then valid singleton: must NOT collapse to [12:00:00+00, 12:00:00+00].
        val invFirst = DucklakeStatTypes.BoundsAccumulator("timetz")
        invFirst.merge("11:00:00-01", "13:00:00+01")
        assertThat(invFirst.min).isNull()
        assertThat(invFirst.max).isNull()
        invFirst.merge("12:00:00+00", "12:00:00+00")
        invFirst.merge("00:00:00+00", "23:00:00+00")
        assertThat(invFirst.min).isNull()
        assertThat(invFirst.max).isNull()

        // Valid singleton first, then inverted pair, then another valid file.
        val validFirst = DucklakeStatTypes.BoundsAccumulator("timetz")
        validFirst.merge("12:00:00+00", "12:00:00+00")
        validFirst.merge("11:00:00-01", "13:00:00+01")
        validFirst.merge("00:00:00+00", "23:00:00+00")
        assertThat(validFirst.min).isNull()
        assertThat(validFirst.max).isNull()

        // Seeded from an existing inverted global row, then merged with a valid singleton.
        val seeded = DucklakeStatTypes.BoundsAccumulator("timetz").seed("11:00:00-01", "13:00:00+01")
        seeded.merge("12:00:00+00", "12:00:00+00")
        assertThat(seeded.min).isNull()
        assertThat(seeded.max).isNull()

        // AggregatedColumnStats.mergeExisting with an inverted existing global record.
        val existing = dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableColumnStatsRecord().apply {
            minValue = "11:00:00-01"
            maxValue = "13:00:00+01"
            containsNull = false
            containsNan = null
        }
        val aggAfterFile = AggregatedColumnStats("timetz")
        aggAfterFile.merge(DucklakeFileColumnStats(1L, 8L, 1L, 0L, "12:00:00+00", "12:00:00+00", false), 1L)
        aggAfterFile.mergeExisting(existing)
        assertThat(aggAfterFile.minValue).isNull()
        assertThat(aggAfterFile.maxValue).isNull()
        assertThat(aggAfterFile.canPublish).isFalse()

        val aggBeforeFile = AggregatedColumnStats("timetz")
        aggBeforeFile.mergeExisting(existing)
        aggBeforeFile.merge(DucklakeFileColumnStats(1L, 8L, 1L, 0L, "12:00:00+00", "12:00:00+00", false), 1L)
        assertThat(aggBeforeFile.minValue).isNull()
        assertThat(aggBeforeFile.maxValue).isNull()
        assertThat(aggBeforeFile.canPublish).isFalse()
    }

    @Test
    fun timeTzPairwiseOrderMatchesNativeDuckDb() {
        val values = listOf(
            "00:00:00+15:59:59",
            "01:00:00+03",
            "00:00:00+02",
            "09:30:00Z",
            "9:30:00+00",
            "13:00:00+01",
            "12:00:00+00",
            "12:00:00Z",
            "12:00:00-00:00:00",
            "11:00:00-01",
            "12:00:00+00:00:01",
            "11:59:59+00",
            "12:34:56.123456+05:30:15",
            "12:34:56.123456000+05:30:15",
            "12:34:56-00:30:15",
            "13:05:11+00",
            "24:00:00+01",
            "23:00:00+00",
            "24:00:00Z",
            "24:00:00-15:59:59",
        )
        java.sql.DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            for (left in values) {
                for (right in values) {
                    val nativeCmp = nativeTimeTzCompare(conn, left, right)
                    val actualCmp = DucklakeStatTypes.compareOrNull(left, right, "timetz")
                    assertThat(actualCmp).describedAs("$left vs $right").isNotNull()
                    assertThat(Integer.signum(actualCmp!!)).describedAs("$left vs $right").isEqualTo(nativeCmp)
                }
            }
        }
    }

    private fun nativeTimeTzCompare(conn: java.sql.Connection, left: String, right: String): Int =
        conn.prepareStatement(
            "SELECT CASE WHEN CAST(? AS TIMETZ) < CAST(? AS TIMETZ) THEN -1 " +
                "WHEN CAST(? AS TIMETZ) > CAST(? AS TIMETZ) THEN 1 ELSE 0 END",
        ).use { ps ->
            ps.setString(1, left)
            ps.setString(2, right)
            ps.setString(3, left)
            ps.setString(4, right)
            ps.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    @Test
    fun endOfDayStatisticsHaveTheirOwnKeyAndMalformedClocksFailOpen() {
        assertThat(DucklakeStatTypes.parseTemporal("24:00:00")).isEqualByComparingTo("86400000000000")
        assertThat(DucklakeStatTypes.compareOrNull("24:00:00.000000000", "24:00", "time_ns")).isZero()
        for (text in listOf("24:00:00.000001", "24:01:00", "25:00:00", "23:60:00")) {
            assertThat(DucklakeStatTypes.parseStat("time", text)).describedAs(text).isNull()
        }
        val bounds = DucklakeStatTypes.BoundsAccumulator("time")
        bounds.merge("24:00:00", "24:00:00")
        bounds.merge("23:00:00", "23:00:00")
        assertThat(bounds.min).isEqualTo("23:00:00")
        assertThat(bounds.max).isEqualTo("24:00:00")
    }

    @Test
    fun numericTypesAreRecognized() {
        for (type in NUMERIC_TYPES) {
            assertThat(DucklakeStatTypes.isNumericType(type)).`as`(type).isTrue()
        }
    }

    @Test
    fun nonNumericTypesAreNotNumeric() {
        for (type in NON_NUMERIC_TYPES) {
            assertThat(DucklakeStatTypes.isNumericType(type)).`as`(type).isFalse()
        }
    }

    @Test
    fun int128AndUint128AreNumeric() {
        // Regression: the old isNumericType omitted these, so 128-bit columns
        // were parsed as raw strings and hard-pruned by lexical comparison.
        assertThat(DucklakeStatTypes.isNumericType("int128")).isTrue()
        assertThat(DucklakeStatTypes.isNumericType("uint128")).isTrue()
    }

    @Test
    fun numericCrossFileMergeIsNumeric() {

        for (type in NUMERIC_TYPES) {
            assertThat(DucklakeStatTypes.max("8", "12", type)).`as`(type).isEqualTo("12")
            assertThat(DucklakeStatTypes.min("8", "12", type)).`as`(type).isEqualTo("8")
        }
    }

    @Test
    fun negativeNumericMergeIsNumeric() {

        for (type in INTEGER_TYPES) {
            assertThat(DucklakeStatTypes.min("-3", "-10", type)).`as`(type).isEqualTo("-10")
            assertThat(DucklakeStatTypes.max("-3", "-10", type)).`as`(type).isEqualTo("-3")
        }
    }

    @Test
    fun floatMergeIsNumeric() {
        for (type in FLOAT_TYPES) {
            assertThat(DucklakeStatTypes.max("9.5", "12.25", type)).`as`(type).isEqualTo("12.25")
            assertThat(DucklakeStatTypes.min("9.5", "12.25", type)).`as`(type).isEqualTo("9.5")
        }
    }

    @Test
    fun int128FullRangeDoesNotOverflow() {
        val big = "170141183460469231731687303715884105727" // 2^127 - 1
        val bigger = "170141183460469231731687303715884105728" // would overflow long
        assertThat(DucklakeStatTypes.max(big, bigger, "int128")).isEqualTo(bigger)
    }

    @Test
    fun booleanComparesLexicallyButCorrectly() {

        assertThat(DucklakeStatTypes.min("true", "false", "boolean")).isEqualTo("false")
        assertThat(DucklakeStatTypes.max("true", "false", "boolean")).isEqualTo("true")
    }

    @Test
    fun isoDatesAndTimestampsCompareAsValues() {
        assertThat(DucklakeStatTypes.max("2024-01-15", "2024-12-01", "date")).isEqualTo("2024-12-01")
        assertThat(DucklakeStatTypes.max("2024-01-15T08:00", "2024-01-15T17:30", "timestamp"))
                .isEqualTo("2024-01-15T17:30")
    }

    @Test
    fun temporalSpellingsFromDuckDbAndIsoCompareCorrectly() {
        // DuckDB writes `2024-01-01 00:00:00`, ISO writers `2024-01-01T00:00:00`: lexically ' ' < 'T'
        // would make the ISO value the larger one regardless of the instant.
        assertThat(DucklakeStatTypes.compare("2024-01-01 12:00:00", "2024-01-01T09:00:00", "timestamp")).isPositive()
        assertThat(DucklakeStatTypes.max("2024-01-01 12:00:00", "2024-01-01T09:00:00", "timestamp"))
                .isEqualTo("2024-01-01 12:00:00")

        assertThat(DucklakeStatTypes.compare("2024-01-01 12:00:00.5+00", "2024-01-01T13:00:00+02:00", "timestamptz"))
                .`as`("12:00:00.5Z is later than 11:00Z").isPositive()
        assertThat(DucklakeStatTypes.compare("2024-01-01 12:00:00+00", "2024-01-01T12:00:00Z", "timestamptz")).isZero()
        assertThat(DucklakeStatTypes.compare("09:30:00", "9:30:00.000001".padStart(15, '0'), "time")).isNegative()
        assertThat(DucklakeStatTypes.compare("infinity", "2999-12-31 23:59:59", "timestamp")).isPositive()
        assertThat(DucklakeStatTypes.compare("-infinity", "0001-01-01", "date")).isNegative()

        assertThat(DucklakeStatTypes.parseStat("date", "yesterday")).isNull()
        assertThat(DucklakeStatTypes.compareOrNull("yesterday", "2024-01-01", "date")).isNull()
    }

    @Test
    fun everyTimestampPrecisionComparesAsAValue() {
        // Upstream maps timestamp_us to the same TIMESTAMP type as timestamp, so its stats prune too.
        for (type in DucklakeTypeNames.TEMPORAL_TYPES) {
            assertThat(DucklakeStatTypes.comparisonClass(type)).`as`(type)
                    .isEqualTo(DucklakeStatTypes.ComparisonClass.TEMPORAL)
        }
        assertThat(DucklakeStatTypes.compare("2024-01-01 12:00:00", "2024-01-01T09:00:00", "timestamp_us")).isPositive()
        val nanos = "2024-01-01 12:00:00.123456789"
        assertThat(DucklakeStatTypes.compare(nanos, "2024-01-01 12:00:00.123456", "timestamp_ns")).isPositive()
    }

    @Test
    fun blobAndIntervalAreNeverPrunedOrMerged() {
        assertThat(DucklakeStatTypes.comparisonClass("blob")).isEqualTo(DucklakeStatTypes.ComparisonClass.UNCOMPARABLE)
        assertThat(DucklakeStatTypes.parseStat("blob", "\\x00\\xFF")).isNull()
        assertThat(DucklakeStatTypes.parseStat("interval", "1 year")).isNull()
        val acc = DucklakeStatTypes.BoundsAccumulator("blob")
        acc.merge("a", "b")
        assertThat(acc.min).isNull()
        assertThat(acc.max).isNull()
    }

    @Test
    fun varcharComparesByCodePointNotUtf16Unit() {
        // U+FF5E (BMP, one UTF-16 unit) vs U+1F600 (supplementary, surrogate pair 0xD83D 0xDE00):
        // UTF-16 unit order says U+1F600 < U+FF5E; code point / UTF-8 order says the opposite.
        val bmp = "\uFF5E"
        val supplementary = "\uD83D\uDE00"
        assertThat(bmp.compareTo(supplementary)).`as`("String.compareTo (UTF-16) disagrees").isPositive()
        assertThat(DucklakeStatTypes.compare(bmp, supplementary, "varchar")).isNegative()
        assertThat(DucklakeStatTypes.max(bmp, supplementary, "varchar")).isEqualTo(supplementary)
    }

    @Test
    fun boundsAccumulatorFollowsUpstreamMergeStats() {

        val acc = DucklakeStatTypes.BoundsAccumulator("int64")
        acc.merge(null, null, 0L, 3L)
        assertThat(acc.min).isNull()
        acc.merge("10", "20")
        assertThat(acc.min).isEqualTo("10")
        assertThat(acc.max).isEqualTo("20")

        acc.merge("9", "100")
        assertThat(acc.min).isEqualTo("9")
        assertThat(acc.max).isEqualTo("100")

        acc.merge(null, null, 0L, 2L)
        assertThat(acc.min).isEqualTo("9")
        // A file with a max but no min poisons min — and it never comes back.
        acc.merge(null, "5")
        assertThat(acc.min).isNull()
        assertThat(acc.max).isEqualTo("100")
        acc.merge("1", "2")
        assertThat(acc.min).`as`("unknown does not recover").isNull()
        assertThat(acc.max).isEqualTo("100")

        val acc2 = DucklakeStatTypes.BoundsAccumulator("int64")
        acc2.merge("1", "2")
        acc2.merge("not-a-number", "3")
        assertThat(acc2.min).isNull()
        assertThat(acc2.max).isEqualTo("3")
        // A stored row has no counts, so NULL bounds cannot prove the existing column is all NULL.
        val seeded = DucklakeStatTypes.BoundsAccumulator("int64").seed(null, null)
        seeded.merge("4", "6")
        assertThat(seeded.min).isNull()
        val seeded2 = DucklakeStatTypes.BoundsAccumulator("int64").seed("0", "50")
        seeded2.merge(null, "60")
        assertThat(seeded2.min).isNull()
        assertThat(seeded2.max).isEqualTo("60")
    }

    @Test
    fun nonNullCountEqualToNullCountDoesNotMeanAllNull() {
        val acc = DucklakeStatTypes.BoundsAccumulator("int64")
        acc.merge(null, null, 1L, 1L)
        acc.merge("4", "6", 2L, 0L)
        assertThat(acc.min).isNull()
        assertThat(acc.max).isNull()
    }

    @Test
    fun incompleteCountsCannotProveAllNull() {
        val acc = DucklakeStatTypes.BoundsAccumulator("int64")
        acc.merge(null, null, 0L, null)
        acc.merge("4", "6", 2L, 0L)
        assertThat(acc.min).isNull()
        assertThat(acc.max).isNull()
    }

    @Test
    fun boundsAccumulatorUnknownFirstAbsorbsKnownBounds() {
        val acc = DucklakeStatTypes.BoundsAccumulator("int64")
        acc.merge(null, null)
        acc.merge("10", "20")
        assertThat(acc.min).isNull()
        assertThat(acc.max).isNull()
    }

    @Test
    fun boundsAccumulatorUnknownAfterKnownAbsorbsBounds() {
        val acc = DucklakeStatTypes.BoundsAccumulator("int64")
        acc.merge("10", "20")
        acc.merge(null, null)
        assertThat(acc.min).isNull()
        assertThat(acc.max).isNull()
        acc.merge("1", "100")
        assertThat(acc.min).isNull()
        assertThat(acc.max).isNull()
    }

    @Test
    fun boundsAccumulatorUnknownSeedDoesNotRecover() {
        val acc = DucklakeStatTypes.BoundsAccumulator("int64").seed(null, null)
        acc.merge("4", "6")
        assertThat(acc.min).isNull()
        assertThat(acc.max).isNull()
    }

    @Test
    fun boundsAccumulatorValidatesFirstMalformedMinimum() {
        val acc = DucklakeStatTypes.BoundsAccumulator("int64")
        acc.merge("not-a-number", "20")
        assertThat(acc.min).isNull()
        assertThat(acc.max).isEqualTo("20")
        acc.merge("1", "100")
        assertThat(acc.min).isNull()
        assertThat(acc.max).isEqualTo("100")
    }

    @Test
    fun boundsAccumulatorValidatesFirstMalformedMaximum() {
        val acc = DucklakeStatTypes.BoundsAccumulator("int64")
        acc.merge("10", "not-a-number")
        assertThat(acc.max).isNull()
        assertThat(acc.min).isEqualTo("10")
        acc.merge("1", "100")
        assertThat(acc.max).isNull()
        assertThat(acc.min).isEqualTo("1")
    }

    @Test
    fun varcharSortsLexically() {
        assertThat(DucklakeStatTypes.min("alpha", "delta", "varchar")).isEqualTo("alpha")
        assertThat(DucklakeStatTypes.max("alpha", "delta", "varchar")).isEqualTo("delta")
    }

    @Test
    fun parseStatRoundTrip() {
        assertThat(DucklakeStatTypes.parseStat("int64", "42")).isEqualTo(BigDecimal("42"))
        assertThat(DucklakeStatTypes.parseStat("int128", "170141183460469231731687303715884105727"))
            .isEqualTo(BigDecimal("170141183460469231731687303715884105727"))
        assertThat(DucklakeStatTypes.parseStat("decimal(10,2)", "3.14")).isEqualTo(BigDecimal("3.14"))
        assertThat(DucklakeStatTypes.parseStat("boolean", "true")).isEqualTo(java.lang.Boolean.TRUE)
        assertThat(DucklakeStatTypes.parseStat("varchar", "hello"))
            .isEqualTo(DucklakeStatTypes.CodePointString("hello"))
        assertThat(DucklakeStatTypes.parseStat("int64", null)).isNull()
        assertThat(DucklakeStatTypes.parseStat("int64", "not-a-number")).isNull()
    }

    @Test
    fun typeNamesNormalizeCaseAndWhitespace() {
        assertThat(DucklakeStatTypes.isNumericType("  INT64 ")).isTrue()
        assertThat(DucklakeStatTypes.isNumericType("DECIMAL(10,2)")).isTrue()
    }

    @Test
    fun numericStatsSwappedDetectsInvertedNumericBounds() {
        // The read-side guard case. Lexically "100" < "20", so a lexical merge can persist
        // min=100, max=20 for a wide numeric — provably corrupt (min > max).
        assertThat(DucklakeStatTypes.numericStatsSwapped("decimal(38,0)", "100", "20")).isTrue()
        assertThat(DucklakeStatTypes.numericStatsSwapped("int32", "100", "20")).isTrue()

        val hugeMax = "170141183460469231731687303715884105727" // 2^127 - 1
        assertThat(DucklakeStatTypes.numericStatsSwapped("int128", hugeMax, "20")).isTrue()

        assertThat(DucklakeStatTypes.numericStatsSwapped("int64", "-3", "-10")).isTrue()
    }

    @Test
    fun numericStatsNotSwappedWhenOrdered() {
        assertThat(DucklakeStatTypes.numericStatsSwapped("decimal(38,0)", "20", "100")).isFalse()
        assertThat(DucklakeStatTypes.numericStatsSwapped("int64", "-10", "-3")).isFalse()

        assertThat(DucklakeStatTypes.numericStatsSwapped("int128", "42", "42")).isFalse()
    }

    @Test
    fun numericStatsSwappedIgnoresNonNumericTypes() {
        // Critical false-positive guard: for text, min="b" > max="az" in code-point order is a
        // LEGITIMATE surface form (collations differ), so it must NOT be flagged as corrupt.
        assertThat(DucklakeStatTypes.numericStatsSwapped("varchar", "b", "az")).isFalse()
        assertThat(DucklakeStatTypes.numericStatsSwapped("blob", "b", "az")).isFalse()
        // Temporal/boolean are stored as lexically-ordered strings; leave them unchanged.
        assertThat(DucklakeStatTypes.numericStatsSwapped("date", "2024-12-01", "2024-01-15")).isFalse()
        assertThat(DucklakeStatTypes.numericStatsSwapped("boolean", "true", "false")).isFalse()
    }

    @Test
    fun numericStatsSwappedFailSafeOnNullOrUnparseable() {

        assertThat(DucklakeStatTypes.numericStatsSwapped("int64", null, "10")).isFalse()
        assertThat(DucklakeStatTypes.numericStatsSwapped("int64", "10", null)).isFalse()
        assertThat(DucklakeStatTypes.numericStatsSwapped(null, "10", "1")).isFalse()

        assertThat(DucklakeStatTypes.numericStatsSwapped("float64", "Infinity", "1")).isFalse()
        assertThat(DucklakeStatTypes.numericStatsSwapped("int64", "not-a-number", "1")).isFalse()
    }

    companion object {
        private val INTEGER_TYPES = arrayOf(
                "int8", "int16", "int32", "int64", "int128",
                "uint8", "uint16", "uint32", "uint64", "uint128",
        )
        private val FLOAT_TYPES = arrayOf("float32", "float64")
        private val NUMERIC_TYPES = arrayOf(
                "int8", "int16", "int32", "int64", "int128",
                "uint8", "uint16", "uint32", "uint64", "uint128",
                "float32", "float64", "decimal(10,2)", "decimal(38,0)", "decimal(18,4)",
        )
        private val NON_NUMERIC_TYPES = arrayOf(
                "boolean", "date", "time", "timestamp", "timestamptz", "varchar", "blob", "uuid",
        )
    }
}
