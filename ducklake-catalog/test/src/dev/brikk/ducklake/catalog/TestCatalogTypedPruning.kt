package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager

/** Actual pruning APIs over authored point-file stats, with independent DuckDB logical comparisons. */
internal class TestCatalogTypedPruning {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })
    @Nested inner class MySql : Contract({ LegacyWriteFixture.MySql() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test fun floatingPointPredicatesUseTheirDeclaredBinaryPrecision(): Unit = fixture().use { f ->
            f.seed()
            f.reader().use { c -> DriverManager.getConnection("jdbc:duckdb:").use { oracle ->
                verify(c, oracle, "float32",
                    listOf("0.1", "-0.1", "0.2", "0.10000001", "-0.0", "1.0E-45", "16777216.0", "3.4028235E38"),
                    listOf(
                        "0.10000000149011612" to "0.10000000149011612",
                        "-0.10000000149011612" to "-0.10000000149011612",
                        "0.10000000894069672" to "0.10000000894069672",
                        "0.0" to "0.0", "1.401298464324817E-45" to "1.401298464324817E-45",
                        "16777217" to "16777217", "3.4028234663852886E38" to "3.4028234663852886E38",
                        "0.10000000149011612" to null, null to "-0.10000000149011612",
                    ))
                verify(c, oracle, "float64", listOf("0.1", "0.10000000000000002", "-0.0", "0.2"),
                    listOf("0.1000000000000000055511151231257827021181583404541015625" to "0.1",
                        "0.10000000000000002" to "0.10000000000000002", "0.0" to "0.0"))
            } }
        }

        @Test fun endOfDayTimeIsAboveLateEveningAndDistinctFromMidnight(): Unit = fixture().use { f ->
            f.seed()
            f.reader().use { c -> DriverManager.getConnection("jdbc:duckdb:").use { oracle ->
                for ((type, lastTick) in listOf("time" to "23:59:59.999999", "time_ns" to "23:59:59.999999999")) {
                    verify(c, oracle, type, listOf("00:00:00", "12:00:00", lastTick, "24:00:00"),
                        listOf("23:00:00" to null, "24:00:00" to "24:00:00", null to "00:00:00",
                            "00:00:00" to "00:00:00", lastTick to lastTick, "24:00:00.000000000" to null))
                    val table = c.getTable("main", "t_$type", c.currentSnapshotId)!!.tableId
                    val merged = c.getColumnStats(table, c.currentSnapshotId).single()
                    assertThat(merged.minValue).isEqualTo("00:00:00")
                    assertThat(merged.maxValue).isEqualTo("24:00:00")
                }
            } }
        }

        @Test fun timeTzPredicatesMatchNativeOffsetTieBreaksAndFailOpenOnUnknowns(): Unit = fixture().use { f ->
            f.seed()
            f.reader().use { c -> DriverManager.getConnection("jdbc:duckdb:").use { oracle ->
                val values = listOf(
                    "00:00:00+15:59:59",
                    "13:00:00+01",
                    "12:00:00+00",
                    "11:00:00-01",
                    "12:34:56Z",
                    "12:34:56.123456+05:30:15",
                    "24:00:00+01",
                    "24:00:00-15:59:59",
                )
                verify(
                    c, oracle, "timetz", values,
                    listOf(
                        "13:00:00+01" to "13:00:00+01",
                        "12:00:00+00" to "12:00:00+00",
                        "11:00:00-01" to "11:00:00-01",
                        null to "12:00:00+00",
                        "12:00:00+00" to null,
                        "13:00:00+01" to "11:00:00-01",
                        "12:34:56Z" to "12:34:56+00",
                        "12:34:56+00" to "12:34:56Z",
                        null to "00:00:00+15:59:59",
                        "24:00:00-15:59:59" to null,
                    ),
                )
                val table = c.getTable("main", "t_timetz", c.currentSnapshotId)!!.tableId
                val column = c.getTableColumns(table, c.currentSnapshotId).single().columnId
                val snapshot = c.currentSnapshotId
                val merged = c.getColumnStats(table, snapshot).single()
                assertThat(merged.minValue).isEqualTo("00:00:00+15:59:59")
                assertThat(merged.maxValue).isEqualTo("24:00:00-15:59:59")

                // Unknown / native-rejected predicate spellings fail open and retain every file.
                val allFileIds = c.getDataFiles(table, snapshot).map { it.dataFileId }.toSet()
                for (unknown in listOf("12:34Z", "12:34+02", "12:34+02:00", "12:34:56", "12:34:56.0000005+00")) {
                    assertThat(c.findDataFileIdsInRange(table, snapshot, ColumnRangePredicate(column, unknown, unknown)).toSet())
                        .describedAs("unknown timetz predicate $unknown")
                        .isEqualTo(allFileIds)
                }

                // Equal-UTC tie-break merge order (Sol #3) + fail-open on unknown/swapped file bounds.
                c.createTable("main", "t_timetz_tie", listOf(TableColumnSpec.leaf("v", "timetz", true)), null, null)
                val tieTable = c.getTable("main", "t_timetz_tie", c.currentSnapshotId)!!.tableId
                val tieCol = c.getTableColumns(tieTable, c.currentSnapshotId).single().columnId
                c.commitInsert(
                    tieTable,
                    listOf("12:00:00+00", "13:00:00+01", "11:00:00-01").mapIndexed { index, value ->
                        DucklakeWriteFragment(
                            "c07/timetz_tie/$index.parquet",
                            100L, 0L, 1L,
                            listOf(DucklakeFileColumnStats(tieCol, 8L, 1L, 0L, value, value, false)),
                        )
                    },
                )
                val tieStats = c.getColumnStats(tieTable, c.currentSnapshotId).single()
                assertThat(tieStats.minValue).isEqualTo("13:00:00+01")
                assertThat(tieStats.maxValue).isEqualTo("11:00:00-01")

                // File with unknown or inverted timetz bounds must never be pruned.
                c.createTable("main", "t_timetz_guard", listOf(TableColumnSpec.leaf("v", "timetz", true)), null, null)
                val guardTable = c.getTable("main", "t_timetz_guard", c.currentSnapshotId)!!.tableId
                val guardCol = c.getTableColumns(guardTable, c.currentSnapshotId).single().columnId
                c.commitInsert(
                    guardTable,
                    listOf(
                        "11:00:00-01" to "13:00:00+01", // inverted under DuckDB tie-break order
                        "12:34Z" to "12:34Z", // native-rejected short spelling
                        "12:34:56" to "12:34:56", // missing explicit offset
                    ).mapIndexed { index, (minVal, maxVal) ->
                        DucklakeWriteFragment(
                            "c07/timetz_guard/$index.parquet",
                            100L, 0L, 1L,
                            listOf(DucklakeFileColumnStats(guardCol, 8L, 1L, 0L, minVal, maxVal, false)),
                        )
                    },
                )
                val guardSnap = c.currentSnapshotId
                val guardFiles = c.getDataFiles(guardTable, guardSnap).map { it.dataFileId }.toSet()
                assertThat(c.findDataFileIdsInRange(guardTable, guardSnap, ColumnRangePredicate(guardCol, "12:00:00+00", "12:00:00+00")).toSet())
                    .isEqualTo(guardFiles)
                val guardStats = c.getColumnStats(guardTable, guardSnap).single()
                assertThat(guardStats.minValue).isNull()
                assertThat(guardStats.maxValue).isNull()

                // Isolated inverted TIMETZ file + valid singleton (no other malformed files): must invalidate both bounds.
                c.createTable("main", "t_timetz_inverted", listOf(TableColumnSpec.leaf("v", "timetz", true)), null, null)
                val invTable = c.getTable("main", "t_timetz_inverted", c.currentSnapshotId)!!.tableId
                val invCol = c.getTableColumns(invTable, c.currentSnapshotId).single().columnId
                c.commitInsert(
                    invTable,
                    listOf(
                        "11:00:00-01" to "13:00:00+01",
                        "12:00:00+00" to "12:00:00+00",
                    ).mapIndexed { index, (minVal, maxVal) ->
                        DucklakeWriteFragment(
                            "c07/timetz_inverted/$index.parquet",
                            100L, 0L, 1L,
                            listOf(DucklakeFileColumnStats(invCol, 8L, 1L, 0L, minVal, maxVal, false)),
                        )
                    },
                )
                val invSnap = c.currentSnapshotId
                val invStats = c.getColumnStats(invTable, invSnap).single()
                assertThat(invStats.minValue).isNull()
                assertThat(invStats.maxValue).isNull()
                assertThat(c.readSession { c.getCurrentColumnBounds(invTable) }).isEmpty()
                val invFiles = c.getDataFiles(invTable, invSnap).associate {
                    it.path.substringAfterLast('/').removeSuffix(".parquet").toInt() to it.dataFileId
                }
                assertThat(c.findDataFileIdsInRange(invTable, invSnap, ColumnRangePredicate(invCol, "13:00:00+01", "13:00:00+01")))
                    .containsExactly(invFiles.getValue(0))
                assertThat(c.findDataFileIdsInRange(invTable, invSnap, ColumnRangePredicate(invCol, "11:00:00-01", "11:00:00-01")))
                    .containsExactly(invFiles.getValue(0))
                assertThat(c.findDataFileIdsInRange(invTable, invSnap, ColumnRangePredicate(invCol, "12:00:00+00", "12:00:00+00")).toSet())
                    .isEqualTo(invFiles.values.toSet())

                // Isolated AggregatedColumnStats.mergeExisting path: existing inverted global row + valid singleton insert.
                c.createTable("main", "t_timetz_existing_inv", listOf(TableColumnSpec.leaf("v", "timetz", true)), null, null)
                val existTable = c.getTable("main", "t_timetz_existing_inv", c.currentSnapshotId)!!.tableId
                val existCol = c.getTableColumns(existTable, c.currentSnapshotId).single().columnId
                c.commitInsert(
                    existTable,
                    listOf(
                        DucklakeWriteFragment(
                            "c07/timetz_existing_inv/0.parquet",
                            100L, 0L, 1L,
                            listOf(DucklakeFileColumnStats(existCol, 8L, 1L, 0L, "12:00:00+00", "12:00:00+00", false)),
                        ),
                    ),
                )
                f.metadata(
                    "UPDATE ducklake_table_column_stats SET min_value = '11:00:00-01', max_value = '13:00:00+01' " +
                        "WHERE table_id = $existTable AND column_id = $existCol",
                )
                c.commitInsert(
                    existTable,
                    listOf(
                        DucklakeWriteFragment(
                            "c07/timetz_existing_inv/1.parquet",
                            100L, 0L, 1L,
                            listOf(DucklakeFileColumnStats(existCol, 8L, 1L, 0L, "12:00:00+00", "12:00:00+00", false)),
                        ),
                    ),
                )
                assertThat(c.readSession { c.getCurrentColumnBounds(existTable) }).isEmpty()
            } }
        }

        private fun verify(
            c: JdbcDucklakeCatalog,
            oracle: Connection,
            type: String,
            values: List<String>,
            predicates: List<Pair<String?, String?>>,
        ) {
            val sqlType =
                when (type) {
                    "float32" -> "FLOAT"
                    "float64" -> "DOUBLE"
                    "time_ns" -> "TIME_NS"
                    "timetz" -> "TIMETZ"
                    else -> "TIME"
                }
            c.createTable("main", "t_$type", listOf(TableColumnSpec.leaf("v", type, true)), null, null)
            val table = c.getTable("main", "t_$type", c.currentSnapshotId)!!.tableId
            val column = c.getTableColumns(table, c.currentSnapshotId).single().columnId
            c.commitInsert(
                table,
                values.mapIndexed { index, value ->
                    DucklakeWriteFragment(
                        "c07/$type/$index.parquet",
                        100L,
                        0L,
                        1L,
                        listOf(DucklakeFileColumnStats(column, 8L, 1L, 0L, value, value, false)),
                    )
                },
            )
            val snapshot = c.currentSnapshotId
            val files =
                c.getDataFiles(table, snapshot).associate {
                    it.path.substringAfterLast('/').removeSuffix(".parquet").toInt() to it.dataFileId
                }
            for ((lower, upper) in predicates) {
                val expected =
                    values
                        .mapIndexedNotNull { index, value ->
                            if (matches(oracle, sqlType, value, lower, upper)) files.getValue(index) else null
                        }
                        .toSet()
                val actual =
                    c.findDataFileIdsInRange(table, snapshot, ColumnRangePredicate(column, lower, upper)).toSet()
                assertThat(actual).describedAs("$type [$lower,$upper]; typed DuckDB comparison").isEqualTo(expected)
            }
        }

        private fun matches(c: Connection, type: String, value: String, lower: String?, upper: String?): Boolean {
            val conditions =
                listOfNotNull(lower?.let { "v >= CAST(? AS $type)" }, upper?.let { "v <= CAST(? AS $type)" })
                    .joinToString(" AND ")
            return c.prepareStatement("SELECT $conditions FROM (SELECT CAST(? AS $type) AS v)").use { statement ->
                val bounds = listOfNotNull(lower, upper)
                (bounds + value).forEachIndexed { index, text -> statement.setString(index + 1, text) }
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    rows.getBoolean(1)
                }
            }
        }
    }
}
