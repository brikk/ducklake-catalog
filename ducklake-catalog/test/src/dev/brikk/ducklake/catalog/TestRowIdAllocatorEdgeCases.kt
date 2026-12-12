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
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Regression tests for row-ID allocator edge cases:
 * - Newly created native tables with empty inline registrations and no `ducklake_table_stats` row
 *   vs real historical inline/flushed/corrupt data.
 * - Active files with overlapping synthetic `row_id_start` values (embedded Parquet lineage)
 *   vs genuine stale-positive allocator corruption in INSERT/MERGE and ANALYZE.
 */
internal class TestRowIdAllocatorEdgeCases {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun allowsFreshNativeTablesWithEmptyInlineRegistrationsWhileRejectingRealInlineHistory(): Unit =
            fixture().use { f ->
                // 1. Fresh native table with data_inlining_row_limit > 0 (plus ALTER TABLE SET SORTED BY)
                // registers an empty inline table without creating a ducklake_table_stats row.
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 10); " +
                        "CREATE TABLE lake.fresh_sorted_inlined(id INTEGER, name VARCHAR); " +
                        "ALTER TABLE lake.fresh_sorted_inlined SET SORTED BY (id ASC)",
                )
                val (sortedId, sortedCol) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "fresh_sorted_inlined", s)!!.tableId
                    assertThat(c.getTableStats(tid)).isNull()
                    tid to c.getTableColumns(tid, s).first().columnId
                }
                val regCount = f.native(
                    "SELECT count(*) FROM ${f.nativeMetadataName}.ducklake_inlined_data_tables WHERE table_id = $sortedId",
                ).single().single()!!.toLong()
                assertThat(regCount).isGreaterThan(0L)

                f.reader().use { c ->
                    c.commitInsert(sortedId, listOf(frag("first-sorted.parquet", sortedCol, 3L)))
                    assertThat(c.getDataFiles(sortedId, c.currentSnapshotId).single().rowIdStart).isEqualTo(0L)
                }
                assertThat(nextRowId(f, sortedId)).isEqualTo("3")

                // 2. Fresh native table with multiple empty inline schema versions (ALTER TABLE ADD COLUMN)
                // also allows analyzeTable (seeding 0) and first insert starting at 0.
                f.native(
                    "CREATE TABLE lake.fresh_altered_inlined(id INTEGER); " +
                        "ALTER TABLE lake.fresh_altered_inlined ADD COLUMN extra VARCHAR",
                )
                val (alteredId, alteredCol) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "fresh_altered_inlined", s)!!.tableId
                    assertThat(c.getTableStats(tid)).isNull()
                    c.analyzeTable(tid)
                    assertThat(c.getTableStats(tid)!!.recordCount).isZero()
                    assertThat(nextRowId(f, tid)).isEqualTo("0")
                    tid to c.getTableColumns(tid, s).first().columnId
                }
                f.reader().use { c ->
                    c.commitInsert(alteredId, listOf(frag("first-altered.parquet", alteredCol, 2L)))
                    assertThat(c.getDataFiles(alteredId, c.currentSnapshotId).single().rowIdStart).isEqualTo(0L)
                }
                assertThat(nextRowId(f, alteredId)).isEqualTo("2")

                // 3. Historical ended inline rows (all deleted, 0 live rows) + missing stats MUST fail closed.
                f.native(
                    "CREATE TABLE lake.deleted_inlined_hist(id INTEGER); " +
                        "INSERT INTO lake.deleted_inlined_hist VALUES (1), (2); " +
                        "DELETE FROM lake.deleted_inlined_hist",
                )
                val (delHistId, delHistCol) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "deleted_inlined_hist", s)!!.tableId
                    tid to c.getTableColumns(tid, s).single().columnId
                }
                f.metadata("DELETE FROM ducklake_table_stats WHERE table_id = $delHistId")
                assertMissingAllocatorRejected(f, delHistId, delHistCol, "after-del-inlined.parquet")

                // 4. Flushed inline table (now empty inline table + data file history) + missing stats MUST fail closed.
                f.native(
                    "CREATE TABLE lake.flushed_inlined_hist(id INTEGER); " +
                        "INSERT INTO lake.flushed_inlined_hist VALUES (1), (2); " +
                        "CALL ducklake_flush_inlined_data('lake', schema_name => 'main', table_name => 'flushed_inlined_hist')",
                )
                val (flHistId, flHistCol) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "flushed_inlined_hist", s)!!.tableId
                    tid to c.getTableColumns(tid, s).single().columnId
                }
                f.metadata("DELETE FROM ducklake_table_stats WHERE table_id = $flHistId")
                assertMissingAllocatorRejected(f, flHistId, flHistCol, "after-flush-hist.parquet")

                // 5. Missing physical table for a registered inline table + missing stats MUST fail closed.
                f.native("CREATE TABLE lake.missing_phys_inline(id INTEGER)")
                val (missId, missCol) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "missing_phys_inline", s)!!.tableId
                    tid to c.getTableColumns(tid, s).single().columnId
                }
                val physName = f.native(
                    "SELECT table_name FROM ${f.nativeMetadataName}.ducklake_inlined_data_tables WHERE table_id = $missId",
                ).single().single()!!
                f.metadata("DROP TABLE $physName")
                assertMissingAllocatorRejected(f, missId, missCol, "after-drop-phys.parquet")

                // 6. Corrupt schema_version in ducklake_inlined_data_tables + missing stats MUST fail closed.
                f.native("CREATE TABLE lake.corrupt_reg_inline(id INTEGER)")
                val (corruptId, corruptCol) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "corrupt_reg_inline", s)!!.tableId
                    tid to c.getTableColumns(tid, s).single().columnId
                }
                for (badVersion in listOf("-1", "NULL")) {
                    f.metadata(
                        "UPDATE ducklake_inlined_data_tables SET schema_version = $badVersion WHERE table_id = $corruptId",
                    )
                    assertMissingAllocatorRejected(f, corruptId, corruptCol, "after-corrupt-reg.parquet")
                }
            }

        @Test
        fun allowsOverlappingSyntheticRowIdStartsWhilePreservingStalePositiveAllocatorGuard(): Unit =
            fixture().use { f ->
                // Replicates TestDucklakeNullableRowIds.embeddedLineageWinsEvenWithOverlappingNonNullStarts:
                // two partitioned rewritten files carry embedded row IDs, then both get row_id_start = 777
                // while the real next_row_id allocator stays 16.
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 0); " +
                        "CREATE TABLE lake.ci02_present(id BIGINT, val BIGINT, bucket BIGINT); " +
                        "ALTER TABLE lake.ci02_present SET PARTITIONED BY (bucket); " +
                        "INSERT INTO lake.ci02_present SELECT i, i, 0 FROM range(8) t(i); " +
                        "INSERT INTO lake.ci02_present SELECT i, i, 1 FROM range(8, 16) t(i); " +
                        "DELETE FROM lake.ci02_present WHERE id IN (1, 3, 9, 11); " +
                        "CALL ducklake_rewrite_data_files('lake', 'ci02_present', schema => 'main', delete_threshold => 0)",
                )
                val (tableId, colId, partitionId) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "ci02_present", s)!!.tableId
                    val files = c.getDataFiles(tid, s)
                    assertThat(files).hasSize(2)
                    assertThat(files.all { it.rowIdStart == null }).isTrue()
                    assertThat(files.map { it.recordCount }).containsExactly(6L, 6L)
                    Triple(tid, c.getTableColumns(tid, s).first().columnId, files.first().partitionId)
                }
                assertThat(nextRowId(f, tableId)).isEqualTo("16")

                f.metadata(
                    "UPDATE ducklake_data_file SET row_id_start = 777 " +
                        "WHERE end_snapshot IS NULL AND table_id = $tableId",
                )

                // Both analyzeTable and commitMerge/commitInsert must succeed without inflating or lowering next_row_id.
                f.reader().use { c ->
                    c.analyzeTable(tableId)
                    assertThat(nextRowId(f, tableId)).isEqualTo("16")

                    val beforeMerge = c.currentSnapshotId
                    val mergeFrag = DucklakeWriteFragment(
                        "update-out.parquet",
                        100L,
                        0L,
                        2L,
                        listOf(DucklakeFileColumnStats(colId, 16L, 2L, 0L, "4", "12", false)),
                        mapOf(0 to "0"),
                        partitionId,
                    )
                    c.commitMerge(tableId, emptyList(), listOf(mergeFrag), beforeMerge)
                    val added = c.getDataFiles(tableId, c.currentSnapshotId).single { it.path == "update-out.parquet" }
                    assertThat(added.rowIdStart).isEqualTo(16L)
                    assertThat(nextRowId(f, tableId)).isEqualTo("18")
                }

                // A genuine stale-positive allocator below the non-overlapping file [16, 18) or below
                // active non-partial record_count (6) MUST still fail closed in both commitInsert and analyzeTable.
                for (badNext in listOf("17", "5", "0")) {
                    f.metadata("UPDATE ducklake_table_stats SET next_row_id = $badNext WHERE table_id = $tableId")
                    f.reader().use { c ->
                        val before = c.currentSnapshotId
                        val nextFrag = DucklakeWriteFragment(
                            "stale-after-overlap.parquet",
                            100L,
                            0L,
                            1L,
                            listOf(DucklakeFileColumnStats(colId, 8L, 1L, 0L, "1", "1", false)),
                            mapOf(0 to "0"),
                            partitionId,
                        )
                        assertThatThrownBy { c.commitInsert(tableId, listOf(nextFrag)) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThatThrownBy { c.analyzeTable(tableId) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThat(c.currentSnapshotId).isEqualTo(before)
                    }
                }

                // Restoring valid next_row_id = 18 allows subsequent ANALYZE and INSERT.
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 18 WHERE table_id = $tableId")
                f.reader().use { c ->
                    c.analyzeTable(tableId)
                    val nextFrag = DucklakeWriteFragment(
                        "valid-after-restore.parquet",
                        100L,
                        0L,
                        1L,
                        listOf(DucklakeFileColumnStats(colId, 8L, 1L, 0L, "100", "100", false)),
                        mapOf(0 to "0"),
                        partitionId,
                    )
                    c.commitInsert(tableId, listOf(nextFrag))
                    val added = c.getDataFiles(tableId, c.currentSnapshotId).single { it.path == "valid-after-restore.parquet" }
                    assertThat(added.rowIdStart).isEqualTo(18L)
                }
                assertThat(nextRowId(f, tableId)).isEqualTo("19")

                // Adjacent (non-overlapping) files [0, 5) and [5, 10) with stale next_row_id = 7 MUST fail closed.
                val (adjId, adjCol) = f.reader().use { c ->
                    c.createTable("main", "adj_stale", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "adj_stale", s)!!.tableId
                    val cid = c.getTableColumns(tid, s).single().columnId
                    c.commitInsert(tid, listOf(frag("a.parquet", cid, 5L)))
                    c.commitInsert(tid, listOf(frag("b.parquet", cid, 5L)))
                    tid to cid
                }
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 7 WHERE table_id = $adjId")
                assertMissingAllocatorRejected(f, adjId, adjCol, "c.parquet")

                // Two partial files sharing row_id_start = 10 do NOT exempt each other when next_row_id <= 10.
                f.metadata(
                    "UPDATE ducklake_data_file SET row_id_start = 10, partial_max = begin_snapshot " +
                        "WHERE end_snapshot IS NULL AND table_id = $adjId",
                )
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 10 WHERE table_id = $adjId")
                assertMissingAllocatorRejected(f, adjId, adjCol, "d.parquet")
            }

        private fun assertMissingAllocatorRejected(
            f: LegacyWriteFixture,
            tableId: Long,
            colId: Long,
            path: String,
        ) {
            f.reader().use { c ->
                val before = c.currentSnapshotId
                assertThatThrownBy { c.commitInsert(tableId, listOf(frag(path, colId, 1L))) }
                    .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                    .hasMessageContaining("next_row_id")
                assertThatThrownBy { c.analyzeTable(tableId) }
                    .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                    .hasMessageContaining("next_row_id")
                assertThat(c.currentSnapshotId).isEqualTo(before)
            }
        }
    }

    companion object {
        private fun frag(path: String, colId: Long, records: Long) = DucklakeWriteFragment(
            path,
            100L,
            0L,
            records,
            listOf(DucklakeFileColumnStats(colId, records * 4L, records, 0L, "1", "9", false)),
        )

        private fun nextRowId(f: LegacyWriteFixture, tableId: Long): String? =
            if (f is LegacyWriteFixture.Duck) f.nextRowId(tableId)
            else f.native("SELECT next_row_id FROM ${f.nativeMetadataName}.ducklake_table_stats WHERE table_id = $tableId")
                .single()
                .single()
    }
}
