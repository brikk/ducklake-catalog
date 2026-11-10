package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.function.Supplier

internal class TestLiveRowCountSql {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })
    @Nested inner class MySql : Contract({ LegacyWriteFixture.MySql() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun sqlCountsDistinctVisiblePositionsOnlyOnActiveOwnedFiles() {
            fixture().use { f ->
                f.seed()
                val (table, snapshot, files) = f.reader().use { c ->
                    // Metadata arithmetic fixture, deliberately independent of native MySQL writes.
                    c.createTable("main", "t", listOf(TableColumnSpec.leaf("i", "int32", true)), null, null)
                    val table = c.getTable("main", "t", c.currentSnapshotId)!!.tableId
                    c.commitInsert(table, listOf(
                        DucklakeWriteFragment("first.parquet", 1, 0, 100, emptyList()),
                        DucklakeWriteFragment("second.parquet", 1, 0, 10, emptyList()),
                    ))
                    val files = c.getDataFiles(table, c.currentSnapshotId)
                    c.commitDelete(table, listOf(DucklakeDeleteFragment(
                        files.single { it.recordCount == 100L }.dataFileId, "delete.parquet", 10, 1, 0, 1,
                    )), c.currentSnapshotId)
                    val snapshot = c.currentSnapshotId
                    val version = c.getSnapshot(snapshot)!!.schemaVersion
                    val inline = "ducklake_inlined_data_${table}_$version"
                    f.metadata("CREATE TABLE $inline(row_id BIGINT,begin_snapshot BIGINT,end_snapshot BIGINT,i INTEGER)")
                    f.metadata("INSERT INTO $inline VALUES (110,$snapshot,NULL,1000),(111,$snapshot,NULL,1001)")
                    f.metadata("INSERT INTO ducklake_inlined_data_tables(table_id,table_name,schema_version) " +
                        "VALUES ($table,'$inline',$version)")
                    assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(102)
                    Triple(table, snapshot, files)
                }
                val active = files.single { it.recordCount == 100L }.dataFileId
                val retired = files.single { it.recordCount == 10L }.dataFileId
                // Deliberately authored position metadata, not a claim of a physical native DELETE.
                val name = "ducklake_inlined_delete_$table"
                f.metadata("CREATE TABLE $name(file_id BIGINT,row_id BIGINT,begin_snapshot BIGINT)")
                f.metadata("INSERT INTO $name VALUES ($active,1,$snapshot),($active,1,$snapshot)," +
                    "($active,1,${snapshot - 1}),($active,2,$snapshot),($active,3,${snapshot + 1})," +
                    "($retired,1,$snapshot),(9223372036854775807,0,$snapshot)," +
                    "(NULL,4,$snapshot),($active,NULL,$snapshot)")
                f.metadata("UPDATE ducklake_data_file SET end_snapshot=$snapshot WHERE data_file_id=$retired")
                f.reader().use { c ->
                    // 100 active file rows - 10 Parquet deletes - 2 distinct inline positions + 2 inline rows.
                    assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(90)
                    c.readSession(Supplier {
                        assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(90)
                        assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(90)
                    })
                    assertThat(c.getLiveRowCount(table, snapshot - 1)).isEqualTo(109)
                }
            }
        }

        @Test
        fun countsNeverSurviveTheirReadSessionEvenIfMaintenanceKeepsTheSnapshotId() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(i INTEGER); INSERT INTO lake.t VALUES (1),(2)")
                f.reader().use { c ->
                    val snapshot = c.currentSnapshotId
                    val table = c.getTable("main", "t", snapshot)!!.tableId
                    val inline = c.getInlinedDataInfos(table, snapshot).single()
                    c.readSession(Supplier {
                        assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(2)
                        f.metadata("UPDATE ${inline.tableName} SET end_snapshot=$snapshot WHERE i=2")
                        assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(2)
                    })
                    assertThat(c.currentSnapshotId).isEqualTo(snapshot)
                    c.readSession(Supplier { assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(1) })
                    assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(1)
                    f.metadata("UPDATE ${inline.tableName} SET end_snapshot=NULL WHERE i=2")
                    assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(2)
                }
            }
        }
    }
}
