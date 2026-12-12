package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Actual native 1.0 Parquet production, not just authored metadata or comparator self-consistency. */
internal class TestTypedPruningNativeFiles {
    @Test fun localNativeFilesRetainMatchingFloatAndEndOfDayRows() {
        verify { LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) }
    }

    @Test fun postgresNativeFilesRetainMatchingFloatAndEndOfDayRows() {
        verify { LegacyWriteFixture.Postgres() }
    }

    @Test fun localNativeTimeTzFilesAndInlinedStatsMatchNativeOrdering() {
        verifyTimeTz { LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) }
    }

    @Test fun postgresNativeTimeTzFilesAndInlinedStatsMatchNativeOrdering() {
        verifyTimeTz { LegacyWriteFixture.Postgres() }
    }

    private fun verifyTimeTz(fixture: () -> LegacyWriteFixture) =
        fixture().use { f ->
            f.native(
                "CALL lake.set_option('data_inlining_row_limit',0); CREATE TABLE lake.tz_files(id INTEGER,tz TIMETZ); " +
                    "INSERT INTO lake.tz_files VALUES(1,TIMETZ '12:00:00+00')"
            )
            val first =
                f.reader().use { c ->
                    c.getDataFiles(c.getTable("main", "tz_files", c.currentSnapshotId)!!.tableId, c.currentSnapshotId)
                        .single()
                        .dataFileId
                }
            f.native("INSERT INTO lake.tz_files VALUES(2,TIMETZ '15:00:00+00')")
            assertThat(f.native("SELECT id FROM lake.tz_files WHERE tz=CAST('12:00:00Z' AS TIMETZ)"))
                .containsExactly(listOf("1"))
            assertThat(
                f.native("SELECT id FROM lake.tz_files WHERE tz>=TIMETZ '13:00:00+01' AND tz<=TIMETZ '11:00:00-01'"),
            ).containsExactly(listOf("1"))
            assertThat(f.native("SELECT id FROM lake.tz_files WHERE tz=TIMETZ '13:00:00+01'")).isEmpty()

            f.native(
                "CALL lake.set_option('data_inlining_row_limit',100); CREATE TABLE lake.tz_inlined(id INTEGER,tz TIMETZ); " +
                    "INSERT INTO lake.tz_inlined VALUES(1,TIMETZ '12:00:00+00');" +
                    "INSERT INTO lake.tz_inlined VALUES(2,TIMETZ '13:00:00+01');" +
                    "INSERT INTO lake.tz_inlined VALUES(3,TIMETZ '11:00:00-01')"
            )
            val nativeMinMax =
                f.native("SELECT CAST(MIN(tz) AS VARCHAR), CAST(MAX(tz) AS VARCHAR) FROM lake.tz_inlined").single()
            assertThat(nativeMinMax).containsExactly("13:00:00+01", "11:00:00-01")

            f.reader().use { c ->
                val snapshot = c.currentSnapshotId
                val fileTable = c.getTable("main", "tz_files", snapshot)!!.tableId
                val tzCol = c.getTableColumns(fileTable, snapshot).first { it.columnName == "tz" }.columnId
                assertThat(c.getDataFiles(fileTable, snapshot)).hasSize(2)
                assertThat(c.findDataFileIdsInRange(fileTable, snapshot, ColumnRangePredicate(tzCol, "12:00:00Z", "12:00:00Z")))
                    .containsExactly(first)
                assertThat(c.findDataFileIdsInRange(fileTable, snapshot, ColumnRangePredicate(tzCol, "13:00:00+01", "11:00:00-01")))
                    .containsExactly(first)
                assertThat(c.findDataFileIdsInRange(fileTable, snapshot, ColumnRangePredicate(tzCol, "13:00:00+01", "13:00:00+01")))
                    .isEmpty()

                val inlinedTable = c.getTable("main", "tz_inlined", snapshot)!!.tableId
                val inlinedCol = c.getTableColumns(inlinedTable, snapshot).first { it.columnName == "tz" }.columnId
                val inlinedBounds = c.readSession { c.getCurrentColumnBounds(inlinedTable) }.first { it.columnId == inlinedCol }
                assertThat(inlinedBounds.minValue).isEqualTo("13:00:00+01")
                assertThat(inlinedBounds.maxValue).isEqualTo("11:00:00-01")
            }
        }

    private fun verify(fixture: () -> LegacyWriteFixture) =
        fixture().use { f ->
            f.native(
                "CALL lake.set_option('data_inlining_row_limit',0); CREATE TABLE lake.t(id INTEGER,f FLOAT,t TIME); " +
                    "INSERT INTO lake.t VALUES(1,0.1,TIME '24:00:00')"
            )
            val first =
                f.reader().use { c ->
                    c.getDataFiles(c.getTable("main", "t", c.currentSnapshotId)!!.tableId, c.currentSnapshotId)
                        .single()
                        .dataFileId
                }
            f.native("INSERT INTO lake.t VALUES(2,0.2,TIME '12:00:00')")
            assertThat(
                    f.native(
                        ("SELECT id FROM lake.t WHERE f=CAST('0.10000000149011612' AS FLOAT) AND " +
                            "t>=TIME '23:00:00'")
                    )
                )
                .containsExactly(listOf("1"))
            f.reader().use { c ->
                val snapshot = c.currentSnapshotId
                val table = c.getTable("main", "t", snapshot)!!.tableId
                val columns = c.getTableColumns(table, snapshot).associateBy { it.columnName }
                assertThat(c.getDataFiles(table, snapshot)).hasSize(2)
                assertThat(
                        c.findDataFileIdsInRange(
                            table,
                            snapshot,
                            ColumnRangePredicate(
                                columns.getValue("f").columnId,
                                "0.10000000149011612",
                                "0.10000000149011612",
                            ),
                        )
                    )
                    .containsExactly(first)
                assertThat(
                        c.findDataFileIdsInRange(
                            table,
                            snapshot,
                            ColumnRangePredicate(
                                columns.getValue("t").columnId,
                                "23:00:00",
                                null,
                            ),
                        )
                    )
                    .containsExactly(first)
            }
        }
}
