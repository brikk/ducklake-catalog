package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

internal class TestLegacyActiveFilePages {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })
    @Nested inner class MySql : Contract({ LegacyWriteFixture.MySql() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun pagedPlanRetainsHistoricalAssociationsAndRequiresPinnedVisibleSnapshot() {
            fixture().use { f ->
                f.native("CALL lake.set_option('data_inlining_row_limit', 0); CREATE TABLE lake.t(i INTEGER)")
                f.reader().use { c ->
                    val table = c.getTable("main", "t", c.currentSnapshotId)!!.tableId
                    c.commitInsert(table, (1..3).map { DucklakeWriteFragment("$it.parquet", 80, 0, 4, emptyList()) })
                    val before = c.currentSnapshotId
                    val id = c.getDataFiles(table, before).first().dataFileId
                    c.commitDelete(table, listOf(DucklakeDeleteFragment(id, "del.parquet", 1, 60, 0, 1)), before)
                    assertThatThrownBy { c.getDataFilesPage(table, before, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    c.readSession {
                        for (snapshot in listOf(before, c.currentSnapshotId)) {
                            val first = c.getDataFilesPage(table, snapshot, null, 2)
                            val second = c.getDataFilesPage(table, snapshot, first.last().cursor, 2)
                            assertThat(first).hasSize(2)
                            assertThat(second).hasSize(1)
                            assertThat(c.getDataFilesPage(table, snapshot, second.last().cursor, 2)).isEmpty()
                            assertThat((first + second).map { it.dataFile })
                                .containsExactlyElementsOf(c.getDataFiles(table, snapshot))
                            assertThat(first.first().cursor.deleteFileId != null).isEqualTo(snapshot != before)
                        }
                        assertThatThrownBy { c.getDataFilesPage(table, c.currentSnapshotId + 1, null, 2) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        Unit
                    }
                }
            }
        }
    }

    @Test
    fun associationsSharingADataIdResumeByDeleteIdAndRejectMalformedOwnership() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE TABLE lake.t AS SELECT i FROM range(10000) r(i); DELETE FROM lake.t WHERE i < 5000")
            f.metadata(
                "INSERT INTO ducklake_delete_file BY NAME SELECT * REPLACE(delete_file_id + 100 AS delete_file_id) " +
                    "FROM ducklake_delete_file",
            )
            fun readAssociations() = f.reader().use { c ->
                c.readSession {
                    val s = c.currentSnapshotId
                    val id = c.getTable("main", "t", s)!!.tableId
                    val first = c.getDataFilesPage(id, s, null, 1).single().cursor
                    val next = c.getDataFilesPage(id, s, first, 1).single().cursor
                    assertThat(next.dataFileId).isEqualTo(first.dataFileId)
                    assertThat(next.deleteFileId).isEqualTo(requireNotNull(first.deleteFileId) + 100)
                    assertThat(c.getDataFilesPage(id, s, next, 1)).isEmpty()
                }
            }
            readAssociations()
            f.metadata("UPDATE ducklake_delete_file SET table_id = table_id + 1")
            assertThatThrownBy { readAssociations() }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            f.metadata("UPDATE ducklake_delete_file SET table_id = table_id - 1, path_is_relative = NULL")
            assertThatThrownBy { readAssociations() }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
    }

    @Test
    fun ambiguousPageBoundaryAndOversizedPathFailRatherThanReturningAPrefix() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE TABLE lake.t AS SELECT * FROM range(10000)")
            fun assertRejected(type: Class<out Exception>) {
                f.reader().use { c ->
                    assertThatThrownBy {
                        c.readSession {
                            val s = c.currentSnapshotId
                            c.getDataFilesPage(c.getTable("main", "t", s)!!.tableId, s, null, 1)
                        }
                    }.isInstanceOf(type)
                }
            }
            f.metadata("UPDATE ducklake_data_file SET path = repeat('x', 16385)")
            assertRejected(DucklakeInvalidOperationException::class.java)
            // A damaged import without the native primary key must not lose a tie at LIMIT 1.
            f.metadata(
                "ALTER TABLE ducklake_data_file RENAME TO original_files; " +
                    "CREATE TABLE ducklake_data_file AS SELECT * REPLACE ('x' AS path) FROM original_files; " +
                    "INSERT INTO ducklake_data_file SELECT * FROM ducklake_data_file",
            )
            assertRejected(DucklakeCatalogCorruptionException::class.java)
        }
    }
}
