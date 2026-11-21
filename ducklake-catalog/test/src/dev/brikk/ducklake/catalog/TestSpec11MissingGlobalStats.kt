package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.function.Supplier

/** Real 2.0.1 producer, guarded 1.1 reader; MySQL native mutation is the separate M01 gate. */
internal class TestSpec11MissingGlobalStats {
    @Nested inner class Local : Contract({ ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class JavaQuack : Contract({ ReadAcceptanceFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ ReadAcceptanceFixture.Postgres() })

    abstract class Contract(private val fixture: () -> ReadAcceptanceFixture) {
        @Test
        fun repeatedNativeReplacementWithAbsentGlobalsCannotBecomeAnEmptyOrExactlyPrunedTable() {
            fixture().use { f ->
                f.native("CALL lake.set_option('data_inlining_row_limit',0); CREATE TABLE lake.t(k INTEGER,v INTEGER)")
                f.native("INSERT INTO lake.t SELECT 0,i FROM range(100) r(i)")
                f.native("INSERT INTO lake.t VALUES (1,1000)")
                val (table, original, column) = f.reader().use { c -> c.readSession(Supplier {
                    val snapshot = c.currentSnapshotId
                    val table = c.getTable("main", "t", snapshot)!!.tableId
                    Triple(table, snapshot, c.getTableColumns(table, snapshot).single { it.columnName == "v" }.columnId)
                }) }
                for (value in listOf(500, -5)) {
                    f.native("BEGIN; DELETE FROM lake.t WHERE k=1; INSERT INTO lake.t VALUES(1,$value); COMMIT")
                    assertThat(f.metadataRows("SELECT count(*) FROM ducklake_table_column_stats WHERE table_id=$table"))
                        .containsExactly(listOf("0"))
                    f.reader().use { c -> c.readSession(Supplier {
                        val snapshot = c.currentSnapshotId
                        val before = c.getTableStats(table)
                        val files = c.getDataFiles(table, snapshot)
                        assertThat(files).isNotEmpty()
                        assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(101)
                        assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(101)
                        assertThat(c.getCurrentColumnBounds(table)).isEmpty()
                        assertThat(c.readMetadata().getTableColumnMetadata(table)).isEmpty()
                        assertThat(c.getColumnStats(table, snapshot).map { it.minValue }).containsOnlyNulls()
                        assertThat(c.findDataFileIdsInRange(table, snapshot,
                            ColumnRangePredicate(column, "10000", "20000")))
                            .containsExactlyInAnyOrderElementsOf(files.map { it.dataFileId })
                        assertThatThrownBy { c.getLiveRowCount(table, original) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("historical file row counts")
                        assertThatThrownBy { c.analyzeTable(table) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        assertThat(c.currentSnapshotId).isEqualTo(snapshot)
                        assertThat(c.getTableStats(table)).isEqualTo(before)
                    }) }
                    assertThat(f.metadataRows("SELECT count(*) FROM ducklake_table_column_stats WHERE table_id=$table"))
                        .containsExactly(listOf("0"))
                    assertThat(f.native("SELECT count(*),sum(v),min(v),max(v) FROM lake.t"))
                        .containsExactly(listOf("101", (4950 + value).toString(),
                            minOf(0, value).toString(), maxOf(99, value).toString()))
                }
            }
        }
    }
}
