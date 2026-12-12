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
 * - Proposed allocation interval collision checks (`[next, next + batchRecords)`) against active
 *   file ranges without overlap exemptions, exact exclusive-end boundaries, partial-file
 *   conservatism, independent count floors, and `Long.MAX_VALUE` overflow safety.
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
                assertInsertAndAnalyzeCorrupt(f, delHistId, delHistCol, "after-del-inlined.parquet")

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
                assertInsertAndAnalyzeCorrupt(f, flHistId, flHistCol, "after-flush-hist.parquet")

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
                assertInsertAndAnalyzeCorrupt(f, missId, missCol, "after-drop-phys.parquet")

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
                    assertInsertAndAnalyzeCorrupt(f, corruptId, corruptCol, "after-corrupt-reg.parquet")
                }
            }

        @Test
        fun allowsHigherSyntheticStartsUntilProposedIntervalReachesThemAndEnforcesCountFloor(): Unit =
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

                // Both analyzeTable and commitMerge succeed when proposed [16, 18) stays strictly below 777.
                f.reader().use { c ->
                    c.analyzeTable(tableId)
                    assertThat(nextRowId(f, tableId)).isEqualTo("16")

                    val beforeMerge = c.currentSnapshotId
                    c.commitMerge(
                        tableId,
                        emptyList(),
                        listOf(partFrag("update-out.parquet", colId, 2L, partitionId)),
                        beforeMerge,
                    )
                    val added = c.getDataFiles(tableId, c.currentSnapshotId).single { it.path == "update-out.parquet" }
                    assertThat(added.rowIdStart).isEqualTo(16L)
                    assertThat(nextRowId(f, tableId)).isEqualTo("18")
                }

                // Stale-positive allocator inside [16, 18) or below independent count floor (6) MUST fail closed.
                for (badNext in listOf("17", "5", "0")) {
                    f.metadata("UPDATE ducklake_table_stats SET next_row_id = $badNext WHERE table_id = $tableId")
                    f.reader().use { c ->
                        val before = c.currentSnapshotId
                        assertThatThrownBy {
                            c.commitInsert(tableId, listOf(partFrag("stale.parquet", colId, 1L, partitionId)))
                        }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThatThrownBy { c.analyzeTable(tableId) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThat(c.currentSnapshotId).isEqualTo(before)
                    }
                }

                // Upcoming allocation reaching or crossing higher start 777 is rejected, while exact exclusive end
                // [775, 777) succeeds and subsequent allocation/ANALYZE at 777 fails closed.
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 775 WHERE table_id = $tableId")
                f.reader().use { c ->
                    c.analyzeTable(tableId)
                    assertThat(nextRowId(f, tableId)).isEqualTo("775")

                    val before = c.currentSnapshotId
                    for (crossingRows in listOf(3L, 20L)) {
                        assertThatThrownBy {
                            c.commitInsert(tableId, listOf(partFrag("cross-$crossingRows.parquet", colId, crossingRows, partitionId)))
                        }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                    }
                    assertThat(c.currentSnapshotId).isEqualTo(before)

                    // Exact exclusive end: [775, 777) allocates 775 and 776, stopping right before 777.
                    c.commitInsert(tableId, listOf(partFrag("exact-before-777.parquet", colId, 2L, partitionId)))
                    val exact = c.getDataFiles(tableId, c.currentSnapshotId)
                        .single { it.path == "exact-before-777.parquet" }
                    assertThat(exact.rowIdStart).isEqualTo(775L)
                    assertThat(nextRowId(f, tableId)).isEqualTo("777")

                    // Now next_row_id == 777 itself conflicts with [777, 783) in both ANALYZE and INSERT.
                    val at777 = c.currentSnapshotId
                    assertThatThrownBy { c.analyzeTable(tableId) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThatThrownBy {
                        c.commitInsert(tableId, listOf(partFrag("collide-777.parquet", colId, 1L, partitionId)))
                    }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThat(c.currentSnapshotId).isEqualTo(at777)
                }
            }

        @Test
        fun rejectsUnequalOverlappingRangesEnforcesPartialConservatismAndGuardsOverflowBoundaries(): Unit =
            fixture().use { f ->
                f.seed()
                // 1. Unequal overlapping files [0, 5) and [4, 9): MUST NOT exempt each other at next = 7 or 4.
                val (ovId, ovCol) = f.reader().use { c ->
                    c.createTable("main", "unequal_overlap", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "unequal_overlap", s)!!.tableId
                    val cid = c.getTableColumns(tid, s).single().columnId
                    c.commitInsert(tid, listOf(frag("f1.parquet", cid, 5L)))
                    c.commitInsert(tid, listOf(frag("f2.parquet", cid, 5L)))
                    tid to cid
                }
                val f2Id = f.reader().use { c ->
                    c.getDataFiles(ovId, c.currentSnapshotId).single { it.path == "f2.parquet" }.dataFileId
                }
                f.metadata("UPDATE ducklake_data_file SET row_id_start = 4 WHERE data_file_id = $f2Id")
                for (badNext in listOf("7", "4")) {
                    f.metadata("UPDATE ducklake_table_stats SET next_row_id = $badNext WHERE table_id = $ovId")
                    assertInsertAndAnalyzeCorrupt(f, ovId, ovCol, "ov-$badNext.parquet")
                }
                // Once next_row_id = 9 (strictly at the end of [4, 9)), ANALYZE and INSERT succeed.
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 9 WHERE table_id = $ovId")
                f.reader().use { c ->
                    c.analyzeTable(ovId)
                    assertThat(nextRowId(f, ovId)).isEqualTo("9")
                    c.commitInsert(ovId, listOf(frag("after-ov.parquet", ovCol, 1L)))
                    val added = c.getDataFiles(ovId, c.currentSnapshotId).single { it.path == "after-ov.parquet" }
                    assertThat(added.rowIdStart).isEqualTo(9L)
                }
                assertThat(nextRowId(f, ovId)).isEqualTo("10")

                // 2. Partial-file conservatism: partial file (partial_max IS NOT NULL) with row_id_start = 10,
                // record_count = 5 claims [10, 11) and count floor 1.
                val (pId, pCol) = f.reader().use { c ->
                    c.createTable("main", "partial_cons", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "partial_cons", s)!!.tableId
                    val cid = c.getTableColumns(tid, s).single().columnId
                    c.commitInsert(tid, listOf(frag("p1.parquet", cid, 5L)))
                    tid to cid
                }
                f.metadata(
                    "UPDATE ducklake_data_file SET row_id_start = 10, partial_max = begin_snapshot " +
                        "WHERE end_snapshot IS NULL AND table_id = $pId",
                )
                // Count floor 1 rejects next = 0.
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 0 WHERE table_id = $pId")
                assertInsertAndAnalyzeCorrupt(f, pId, pCol, "p-zero.parquet")

                // At next = 8: reaching 10 ([8, 11)) is rejected; exact exclusive end [8, 10) succeeds -> next = 10.
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 8 WHERE table_id = $pId")
                f.reader().use { c ->
                    val before = c.currentSnapshotId
                    assertThatThrownBy { c.commitInsert(pId, listOf(frag("p-cross.parquet", pCol, 3L))) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThat(c.currentSnapshotId).isEqualTo(before)

                    c.commitInsert(pId, listOf(frag("p-exact.parquet", pCol, 2L)))
                    assertThat(nextRowId(f, pId)).isEqualTo("10")
                }
                // At next = 10: conflicts with partial file's row_id_start = 10 in both ANALYZE and INSERT.
                assertInsertAndAnalyzeCorrupt(f, pId, pCol, "p-at-10.parquet")

                // At next = 11: succeeds even though 10 + 5 = 15 > 11 (repeated UPDATE versions in partial file).
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 11 WHERE table_id = $pId")
                f.reader().use { c ->
                    c.analyzeTable(pId)
                    c.commitInsert(pId, listOf(frag("p-after-10.parquet", pCol, 1L)))
                    val added = c.getDataFiles(pId, c.currentSnapshotId).single { it.path == "p-after-10.parquet" }
                    assertThat(added.rowIdStart).isEqualTo(11L)
                }
                assertThat(nextRowId(f, pId)).isEqualTo("12")

                // 3. Long.MAX_VALUE boundary safety (no SQL BIGINT overflow in INSERT or ANALYZE).
                val (maxId, maxCol) = f.reader().use { c ->
                    c.createTable("main", "max_bound", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "max_bound", s)!!.tableId
                    val cid = c.getTableColumns(tid, s).single().columnId
                    c.commitInsert(tid, listOf(frag("m1.parquet", cid, 1L)))
                    tid to cid
                }
                f.metadata(
                    "UPDATE ducklake_data_file SET row_id_start = ${Long.MAX_VALUE - 1} WHERE table_id = $maxId",
                )
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = ${Long.MAX_VALUE - 1} WHERE table_id = $maxId")
                assertInsertAndAnalyzeCorrupt(f, maxId, maxCol, "m-collide.parquet")

                f.metadata("UPDATE ducklake_table_stats SET next_row_id = ${Long.MAX_VALUE} WHERE table_id = $maxId")
                f.reader().use { c ->
                    // Exact exclusive end at Long.MAX_VALUE passes ANALYZE; INSERT(+1) hits overflow guard.
                    c.analyzeTable(maxId)
                    assertThatThrownBy { c.commitInsert(maxId, listOf(frag("m-ovf.parquet", maxCol, 1L))) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("overflow")
                }

                f.metadata("UPDATE ducklake_data_file SET row_id_start = ${Long.MAX_VALUE} WHERE table_id = $maxId")
                f.reader().use { c ->
                    assertThatThrownBy { c.analyzeTable(maxId) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                }
            }

        @Test
        fun rejectsCollisionsWithRetainedEndedHistoricalFileRangesInInsertAndAnalyze(): Unit =
            fixture().use { f ->
                f.seed()
                // 1. Ended [0, 10) + active [10, 12): stale next = 5 (or 9 or 10) MUST fail closed
                // in both INSERT ([5, 6)) and ANALYZE, even though active file alone has count 2 and start 10.
                val (histId, histCol) = f.reader().use { c ->
                    c.createTable("main", "retained_hist", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "retained_hist", s)!!.tableId
                    val cid = c.getTableColumns(tid, s).single().columnId
                    c.commitInsert(tid, listOf(frag("ended-10.parquet", cid, 10L)))
                    c.truncateTable("main", "retained_hist")
                    c.commitInsert(tid, listOf(frag("active-2.parquet", cid, 2L)))
                    tid to cid
                }
                assertThat(nextRowId(f, histId)).isEqualTo("12")

                for (badNext in listOf("5", "9", "10")) {
                    f.metadata("UPDATE ducklake_table_stats SET next_row_id = $badNext WHERE table_id = $histId")
                    assertInsertAndAnalyzeCorrupt(f, histId, histCol, "reuse-$badNext.parquet")
                }

                // Restoring valid next = 12 allows both ANALYZE and INSERT.
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 12 WHERE table_id = $histId")
                f.reader().use { c ->
                    c.analyzeTable(histId)
                    assertThat(nextRowId(f, histId)).isEqualTo("12")
                    c.commitInsert(histId, listOf(frag("valid-12.parquet", histCol, 1L)))
                    val added = c.getDataFiles(histId, c.currentSnapshotId).single { it.path == "valid-12.parquet" }
                    assertThat(added.rowIdStart).isEqualTo(12L)
                }
                assertThat(nextRowId(f, histId)).isEqualTo("13")

                // 2. Truncated table with ONLY ended [0, 10) (no active files): stale next = 5 fails closed
                // in both INSERT and ANALYZE, while valid next = 10 succeeds.
                val (truncId, truncCol) = f.reader().use { c ->
                    c.createTable("main", "retained_trunc", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "retained_trunc", s)!!.tableId
                    val cid = c.getTableColumns(tid, s).single().columnId
                    c.commitInsert(tid, listOf(frag("tr-10.parquet", cid, 10L)))
                    c.truncateTable("main", "retained_trunc")
                    tid to cid
                }
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 5 WHERE table_id = $truncId")
                assertInsertAndAnalyzeCorrupt(f, truncId, truncCol, "tr-reuse.parquet")

                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 10 WHERE table_id = $truncId")
                f.reader().use { c ->
                    c.analyzeTable(truncId)
                    assertThat(nextRowId(f, truncId)).isEqualTo("10")
                    c.commitInsert(truncId, listOf(frag("tr-after.parquet", truncCol, 1L)))
                    val added = c.getDataFiles(truncId, c.currentSnapshotId).single { it.path == "tr-after.parquet" }
                    assertThat(added.rowIdStart).isEqualTo(10L)
                }
                assertThat(nextRowId(f, truncId)).isEqualTo("11")

                // 3. Proposed allocation crossing into a higher retained ended range [20, 25) fails closed,
                // while exact exclusive end [18, 20) succeeds and subsequent ANALYZE/INSERT at 20 fails closed.
                val endedFileId = f.native(
                    "SELECT data_file_id FROM ${f.nativeMetadataName}.ducklake_data_file " +
                        "WHERE table_id = $truncId AND end_snapshot IS NOT NULL",
                ).single().single()!!.toLong()
                f.metadata(
                    "UPDATE ducklake_data_file SET row_id_start = 20, record_count = 5 " +
                        "WHERE data_file_id = $endedFileId",
                )
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 18 WHERE table_id = $truncId")
                f.reader().use { c ->
                    val before = c.currentSnapshotId
                    assertThatThrownBy { c.commitInsert(truncId, listOf(frag("cross-ended.parquet", truncCol, 3L))) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThat(c.currentSnapshotId).isEqualTo(before)

                    c.commitInsert(truncId, listOf(frag("exact-ended.parquet", truncCol, 2L)))
                    assertThat(nextRowId(f, truncId)).isEqualTo("20")
                }
                assertInsertAndAnalyzeCorrupt(f, truncId, truncCol, "at-ended-20.parquet")
            }

        private fun assertInsertAndAnalyzeCorrupt(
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

        private fun partFrag(path: String, colId: Long, records: Long, partitionId: Long?) = DucklakeWriteFragment(
            path,
            100L,
            0L,
            records,
            listOf(DucklakeFileColumnStats(colId, records * 8L, records, 0L, "1", "100", false)),
            mapOf(0 to "0"),
            partitionId,
        )

        private fun nextRowId(f: LegacyWriteFixture, tableId: Long): String? =
            if (f is LegacyWriteFixture.Duck) f.nextRowId(tableId)
            else f.native("SELECT next_row_id FROM ${f.nativeMetadataName}.ducklake_table_stats WHERE table_id = $tableId")
                .single()
                .single()
    }
}
