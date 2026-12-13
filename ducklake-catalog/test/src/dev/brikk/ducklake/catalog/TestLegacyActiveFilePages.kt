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
        fun activePartitionPagesPreserveLegacyMissingSpecAndEnforceSnapshotVisibility() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(i INTEGER)")
                val (table, file, snapshot) = f.reader().use { c ->
                    val id = c.getTable("main", "t", c.currentSnapshotId)!!.tableId
                    c.commitInsert(id, listOf(DucklakeWriteFragment("data.parquet", 80, 0, 4, emptyList())))
                    Triple(id, c.getDataFiles(id, c.currentSnapshotId).single().dataFileId, c.currentSnapshotId)
                }
                f.metadata(
                    "INSERT INTO ducklake_file_partition_value(table_id,data_file_id,partition_key_index,partition_value) " +
                        "VALUES ($table,$file,0,'old'), ($table,$file,1,NULL)",
                )
                f.reader().use { c ->
                    c.truncateTable("main", "t")
                    c.readSession {
                        val ids = listOf(file)
                        val first = c.getActiveFilePartitionValuesPage(table, snapshot, ids, null, 1).single()
                        assertThat(first.partitionId).isNull()
                        assertThat(first.partitionValue).isEqualTo("old")
                        val after = DucklakeFilePartitionCursor(file, first.partitionKeyIndex)
                        val second = c.getActiveFilePartitionValuesPage(table, snapshot, ids, after, 1).single()
                        assertThat(second.partitionValue).isNull()
                        assertThat(c.getActiveFilePartitionValuesPage(table, c.currentSnapshotId, ids, null, 2)).isEmpty()
                        assertThatThrownBy { c.getFilePartitionValuesByFileIdsPage(table, ids, null, 1) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        Unit
                    }
                }
            }
        }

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
    fun wideNameMapPagesKeepNestedNamesSeparateFromHiveAndRejectOversizedNames() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.seed()
            f.metadata(
                "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id,parent_column,is_partition) " +
                    "SELECT 1,i,'field_' || i,1000+i,CASE WHEN i > 0 THEN 0 END,false FROM range(513) r(i); " +
                    "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id,is_partition) " +
                    "VALUES (1,513,'dt',1513,true), (2,0,'tail',2000,false)",
            )
            f.reader().use { c ->
                val ids = setOf(1L, 2L)
                val names = c.getNameMaps(ids)
                assertThat(names[1L]).hasSize(513).containsEntry(1512L, "field_512")
                assertThat(names[2L]).containsEntry(2000L, "tail")
                assertThat(c.getPartitionNameMaps(ids)).isEqualTo(mapOf(1L to mapOf(1513L to "dt")))
            }
            f.metadata("UPDATE ducklake_name_mapping SET source_name = repeat('z', 16385) WHERE mapping_id = 2")
            f.reader().use { c ->
                assertThatThrownBy { c.getNameMaps(setOf(1L, 2L)) }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            }
        }
    }

    @Test
    fun activePartitionLayoutCannotReturnAPrefixWhenThePlanningBudgetIsExceeded() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER)")
            val (s, id) = f.reader().use { c ->
                val snapshot = c.currentSnapshotId
                snapshot to c.getTable("main", "t", snapshot)!!.tableId
            }
            f.metadata(
                "INSERT INTO ducklake_partition_info(partition_id,table_id,begin_snapshot) VALUES (1,$id,$s); " +
                    "INSERT INTO ducklake_partition_column(partition_id,table_id,partition_key_index,column_id,transform) " +
                    "SELECT 1,$id,i,i+1,'identity' FROM range(4097) r(i)",
            )
            f.reader().use { c ->
                assertThatThrownBy { c.getPartitionSpecs(id, s) }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("4096")
            }
            f.metadata("DELETE FROM ducklake_partition_column WHERE partition_key_index >= 1")
            f.reader().use { c -> assertThat(c.getPartitionSpecs(id, s)).hasSize(1) }
            f.metadata("UPDATE ducklake_partition_column SET transform = repeat('t', 257)")
            f.reader().use { c ->
                assertThatThrownBy { c.getPartitionSpecs(id, s) }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("256")
            }
        }
    }

    @Test
    fun cleanupScopeLookupsNeverReturnClippedOwnerPaths() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE SCHEMA lake.s; CREATE TABLE lake.s.t(id INTEGER)")
            val (s, id) = f.reader().use { c ->
                val snapshot = c.currentSnapshotId
                snapshot to c.getTable("s", "t", snapshot)!!.tableId
            }
            f.metadata("UPDATE ducklake_table SET path = repeat('x', 16385) WHERE table_id = $id")
            f.reader().use { c ->
                assertThatThrownBy { c.getTable("s", "t", s) }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                assertThatThrownBy { c.getTableById(id, s) }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            }
            f.metadata("UPDATE ducklake_schema SET path = repeat('y', 16385) WHERE schema_name = 's'")
            f.reader().use { c ->
                assertThatThrownBy { c.getSchema("s", s) }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            }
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
