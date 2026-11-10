package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.function.Supplier

/** duckdb/ducklake#1924: missing globals are unknown, not an empty table or exact bounds. */
internal class TestNativeWholeFileDeleteStatistics {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun countsAndBoundsSurviveNativeWholeFileDeletionAndAnalyzeRepairsAccounting(@TempDir root: Path) {
            fixture().use { f ->
                f.native("CALL lake.set_option('data_inlining_row_limit',0); CREATE TABLE lake.t(i INTEGER)")
                f.native("INSERT INTO lake.t SELECT i FROM range(100) r(i)")
                f.native("INSERT INTO lake.t VALUES (1000)")
                val before = f.reader().use { it.currentSnapshotId }
                f.native("DELETE FROM lake.t WHERE i < 100")

                val (table, column) = f.reader().use { c ->
                    val snapshot = c.currentSnapshotId
                    val table = c.getTable("main", "t", snapshot)!!.tableId
                    val column = c.getTableColumns(table, snapshot).single().columnId
                    assertThat(c.getSpecVersion()).isEqualTo("1.0")
                    assertThat(c.getLiveRowCount(table, before)).isEqualTo(101)
                    assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(1)
                    c.readSession(Supplier {
                        // Pinned 2.0 removes all global bounds, even though one file remains.
                        assertThat(c.getCurrentColumnBounds(table)).isEmpty()
                        val stats = c.getColumnStats(table, snapshot).single()
                        assertThat(stats.minValue to stats.maxValue).isEqualTo("1000" to "1000")
                    })
                    table to column
                }
                assertNative(f, 1, 1000, 1000)

                val append = root.resolve("append.parquet")
                f.native("COPY (SELECT 2000::INTEGER AS i) TO '$append' (FORMAT PARQUET,FIELD_IDS {i:$column})")
                f.reader().use { c ->
                    c.commitInsert(table, listOf(fragment(append, column, 1, "2000", "2000")))
                    assertThat(c.getLiveRowCount(table, c.currentSnapshotId)).isEqualTo(2)
                    c.readSession(Supplier { assertThat(c.getCurrentColumnBounds(table)).isEmpty() })
                }
                assertNative(f, 2, 1000, 2000)

                val (readSnapshot, sources) = f.reader().use { c ->
                    // Explicit repair, never a mutation performed merely by opening a reader.
                    c.analyzeTable(table)
                    assertAccounting(c, table, 2)
                    c.currentSnapshotId to c.getDataFiles(table, c.currentSnapshotId)
                }
                assertNative(f, 2, 1000, 2000)

                val output = root.resolve("rewritten.parquet")
                f.native(
                    "COPY (SELECT i,rowid AS _ducklake_internal_row_id FROM lake.t ORDER BY i) TO '$output' " +
                        "(FORMAT PARQUET,FIELD_IDS {i:$column,_ducklake_internal_row_id:2147483540})",
                )
                f.reader().use { c ->
                    c.rewriteDataFiles(table, sources.mapTo(mutableSetOf()) { it.dataFileId },
                        listOf(fragment(output, column, 2, "1000", "2000")), readSnapshot)
                    assertAccounting(c, table, 2)
                    assertThat(c.getLiveRowCount(table, before)).isEqualTo(101)
                }
                assertNative(f, 2, 1000, 2000)
                assertThat(f.native("SELECT rowid FROM lake.t ORDER BY i"))
                    .containsExactly(listOf("100"), listOf("101"))
            }
        }
    }

    companion object {
        private fun fragment(path: Path, column: Long, rows: Long, minimum: String, maximum: String) =
            DucklakeWriteFragment(path.toString(), false, "parquet", Files.size(path), 0, rows,
                listOf(DucklakeFileColumnStats(column, rows * 4, rows, 0, minimum, maximum, false)),
                emptyMap(), null, null)

        private fun assertAccounting(c: JdbcDucklakeCatalog, table: Long, rows: Long) {
            val files = c.getDataFiles(table, c.currentSnapshotId)
            val stats = c.getTableStats(table)!!
            assertThat(stats.recordCount).isEqualTo(rows)
            assertThat(stats.fileSizeBytes).isEqualTo(files.sumOf { it.fileSizeBytes })
            assertThat(c.getLiveRowCount(table, c.currentSnapshotId)).isEqualTo(rows)
        }

        private fun assertNative(f: LegacyWriteFixture, rows: Long, minimum: Int, maximum: Int) {
            assertThat(f.native("SELECT count(*),min(i),max(i) FROM lake.t"))
                .containsExactly(listOf(rows.toString(), minimum.toString(), maximum.toString()))
            assertThat(f.native("SELECT i FROM lake.t ORDER BY i"))
                .containsExactlyElementsOf(listOf(minimum, maximum).distinct().map { listOf(it.toString()) })
        }
    }
}
