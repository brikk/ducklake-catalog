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
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression suite for Step 3: row-ID allocator fail-closed guards (missing/NULL/negative),
 * negative count and Long.MAX_VALUE overflow guards, rewrite/partial-rewrite planning boundary
 * checks, and real-file row-ID gap/identity preservation.
 */
internal class TestRowIdentityAndRewriteGuards {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun missingNullAndNegativeAllocatorFailClosedOnPopulatedTablesWhilePreservingFreshFirstInsert() =
            fixture().use { f ->
                f.seed()
                val (freshId, freshCol) = f.reader().use { c ->
                    c.createTable("main", "fresh_t", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "fresh_t", s)!!.tableId
                    val cid = c.getTableColumns(tid, s).single().columnId

                    // Legitimate first insert on a brand-new table starts at 0 and advances next_row_id.
                    c.commitInsert(tid, listOf(frag("first.parquet", cid, 3L)))
                    assertThat(c.getDataFiles(tid, c.currentSnapshotId).single().rowIdStart).isEqualTo(0L)
                    c.commitInsert(tid, listOf(frag("second.parquet", cid, 2L)))
                    val files = c.getDataFiles(tid, c.currentSnapshotId).sortedBy { it.rowIdStart }
                    assertThat(files.map { it.rowIdStart }).containsExactly(0L, 3L)
                    tid to cid
                }
                assertThat(nextRowId(f, freshId)).isEqualTo("5")

                // 1. Missing ducklake_table_stats row on populated table (active files starting at 0).
                f.metadata("DELETE FROM ducklake_table_stats WHERE table_id = $freshId")
                f.reader().use { c ->
                    val before = c.currentSnapshotId
                    val filesBefore = c.getDataFiles(freshId, before)
                    assertThatThrownBy { c.commitInsert(freshId, listOf(frag("reuse.parquet", freshCol, 1L))) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThatThrownBy { c.commitAddFiles(freshId, listOf(frag("add.parquet", freshCol, 1L))) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThatThrownBy {
                        c.commitMerge(freshId, emptyList(), listOf(frag("merge.parquet", freshCol, 1L)), before)
                    }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThat(c.currentSnapshotId).isEqualTo(before)
                    assertThat(c.getDataFiles(freshId, before)).isEqualTo(filesBefore)
                }

                // 2. NULL and negative next_row_id on insert, addFiles, rewrite, and partial rewrite.
                f.metadata(
                    "INSERT INTO ducklake_table_stats (table_id, record_count, next_row_id, file_size_bytes) " +
                        "VALUES ($freshId, 5, NULL, 200)",
                )
                for (badAllocator in listOf("NULL", "-1")) {
                    f.metadata("UPDATE ducklake_table_stats SET next_row_id = $badAllocator WHERE table_id = $freshId")
                    f.reader().use { c ->
                        val before = c.currentSnapshotId
                        val source = c.getDataFiles(freshId, before).first()
                        assertThatThrownBy { c.commitInsert(freshId, listOf(frag("bad-alloc.parquet", freshCol, 1L))) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThatThrownBy {
                            c.rewriteDataFiles(
                                freshId, setOf(source.dataFileId), listOf(frag("rw.parquet", freshCol, 3L)), before,
                            )
                        }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThatThrownBy {
                            c.rewriteDataFilesPartial(
                                freshId,
                                setOf(source.dataFileId),
                                listOf(
                                    PartialMergedFile(
                                        frag("prw.parquet", freshCol, 3L), source.beginSnapshot, source.beginSnapshot,
                                    ),
                                ),
                                before,
                            )
                        }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThat(c.currentSnapshotId).isEqualTo(before)
                    }
                }

                // 3. Missing stats row after TRUNCATE (no active files, only historical data files) still fails closed.
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 5 WHERE table_id = $freshId")
                f.reader().use { c -> c.truncateTable("main", "fresh_t") }
                f.metadata("DELETE FROM ducklake_table_stats WHERE table_id = $freshId")
                f.reader().use { c ->
                    val before = c.currentSnapshotId
                    assertThatThrownBy { c.commitInsert(freshId, listOf(frag("after-trunc.parquet", freshCol, 1L))) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThat(c.currentSnapshotId).isEqualTo(before)
                }

                // 4. Missing stats row on a table populated only with native inlined rows also fails closed.
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 10); " +
                        "CREATE TABLE lake.inlined_t(id INTEGER); " +
                        "INSERT INTO lake.inlined_t VALUES (1), (2)",
                )
                val (inlinedTableId, inlinedCol) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "inlined_t", s)!!.tableId
                    tid to c.getTableColumns(tid, s).single().columnId
                }
                f.metadata("DELETE FROM ducklake_table_stats WHERE table_id = $inlinedTableId")
                f.reader().use { c ->
                    val before = c.currentSnapshotId
                    assertThatThrownBy {
                        c.commitInsert(inlinedTableId, listOf(frag("after-inline.parquet", inlinedCol, 1L)))
                    }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThat(c.currentSnapshotId).isEqualTo(before)
                }
            }

        @Test
        fun rejectsNegativeCountsAndAllocatorOverflowWhileAllowingExactBoundary() = fixture().use { f ->
            f.seed()
            val seed = f.reader().use { c ->
                c.createTable("main", "bounds_t", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                val s = c.currentSnapshotId
                val tid = c.getTable("main", "bounds_t", s)!!.tableId
                val cid = c.getTableColumns(tid, s).single().columnId
                c.commitInsert(tid, listOf(frag("seed.parquet", cid, 5L)))
                val src = c.getDataFiles(tid, c.currentSnapshotId).single()
                listOf(tid, cid, src.dataFileId, src.beginSnapshot)
            }
            val tableId = seed[0]
            val colId = seed[1]
            val sourceId = seed[2]
            val sourceBegin = seed[3]

            // Negative recordCount and fileSizeBytes rejected across insert, merge, rewrite, partial rewrite.
            f.reader().use { c ->
                val before = c.currentSnapshotId
                for (bad in listOf(
                    DucklakeWriteFragment("neg-rec.parquet", 100L, 0L, -5L, emptyList()),
                    DucklakeWriteFragment("neg-size.parquet", -1L, 0L, 1L, emptyList()),
                )) {
                    assertThatThrownBy { c.commitInsert(tableId, listOf(bad)) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("nonnegative")
                    assertThatThrownBy { c.commitMerge(tableId, emptyList(), listOf(bad), before) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("nonnegative")
                    assertThatThrownBy { c.rewriteDataFiles(tableId, setOf(sourceId), listOf(bad), before) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("nonnegative")
                    assertThatThrownBy {
                        c.rewriteDataFilesPartial(
                            tableId,
                            setOf(sourceId),
                            listOf(PartialMergedFile(bad, sourceBegin, sourceBegin)),
                            before,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("nonnegative")
                }
                assertThat(c.currentSnapshotId).isEqualTo(before)
            }
            assertThat(nextRowId(f, tableId)).isEqualTo("5")

            // Legacy negative footerSize hint is treated as absent and persisted as SQL NULL on write.
            f.reader().use { c ->
                val negFooterInsert = DucklakeWriteFragment("neg-footer-hint.parquet", 100L, -1L, 1L, emptyList())
                c.commitInsert(tableId, listOf(negFooterInsert))
                val written = c.getDataFiles(tableId, c.currentSnapshotId).single { it.path == "neg-footer-hint.parquet" }
                assertThat(written.footerSize).isEqualTo(0L)
                assertThat(
                    f.native(
                        "SELECT footer_size FROM __ducklake_metadata_lake.ducklake_data_file " +
                            "WHERE data_file_id = ${written.dataFileId}",
                    ),
                ).containsExactly(listOf(null))

                val snap = c.currentSnapshotId
                c.commitDelete(
                    tableId,
                    listOf(DucklakeDeleteFragment(written.dataFileId, "neg-del-footer.parquet", 1, 64, -1, 1)),
                    snap,
                )
                assertThat(
                    c.getDataFiles(tableId, c.currentSnapshotId).single { it.dataFileId == written.dataFileId }
                        .deleteFileFooterSize,
                ).isNull()
                assertThat(
                    f.native(
                        "SELECT footer_size FROM __ducklake_metadata_lake.ducklake_delete_file " +
                            "WHERE data_file_id = ${written.dataFileId}",
                    ),
                ).containsExactly(listOf(null))
            }
            assertThat(nextRowId(f, tableId)).isEqualTo("6")

            // Long.MAX_VALUE allocator + 2 (and + 1) rejected without mutation.
            f.metadata("UPDATE ducklake_table_stats SET next_row_id = ${Long.MAX_VALUE} WHERE table_id = $tableId")
            f.reader().use { c ->
                val before = c.currentSnapshotId
                assertThatThrownBy { c.commitInsert(tableId, listOf(frag("ovf2.parquet", colId, 2L))) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("overflow")
                assertThatThrownBy { c.commitInsert(tableId, listOf(frag("ovf1.parquet", colId, 1L))) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("overflow")
                assertThat(c.currentSnapshotId).isEqualTo(before)
            }
            assertThat(nextRowId(f, tableId)).isEqualTo(Long.MAX_VALUE.toString())

            // Batch overflow (Long.MAX_VALUE + 1 within one call) rejected on a fresh table.
            f.reader().use { c ->
                c.createTable("main", "ovf_batch", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                val s = c.currentSnapshotId
                val tid = c.getTable("main", "ovf_batch", s)!!.tableId
                val cid = c.getTableColumns(tid, s).single().columnId
                assertThatThrownBy {
                    c.commitInsert(tid, listOf(frag("b1.parquet", cid, Long.MAX_VALUE), frag("b2.parquet", cid, 1L)))
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("overflow")
                assertThat(c.currentSnapshotId).isEqualTo(s)
            }

            // Long.MAX_VALUE - 1: +2 overflows, +1 succeeds exactly at Long.MAX_VALUE.
            f.metadata("UPDATE ducklake_table_stats SET next_row_id = ${Long.MAX_VALUE - 1} WHERE table_id = $tableId")
            f.reader().use { c ->
                val before = c.currentSnapshotId
                assertThatThrownBy {
                    c.commitInsert(tableId, listOf(frag("m1.parquet", colId, 1L), frag("m2.parquet", colId, 1L)))
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("overflow")
                assertThat(c.currentSnapshotId).isEqualTo(before)

                c.commitInsert(tableId, listOf(frag("exact-max.parquet", colId, 1L)))
                val inserted = c.getDataFiles(tableId, c.currentSnapshotId).single { it.path == "exact-max.parquet" }
                assertThat(inserted.rowIdStart).isEqualTo(Long.MAX_VALUE - 1)
            }
            assertThat(nextRowId(f, tableId)).isEqualTo(Long.MAX_VALUE.toString())
        }

        @Test
        fun validatesRewriteReadSnapshotsAndPartialRewritePlanningBoundary() = fixture().use { f ->
            f.seed()
            f.reader().use { c ->
                c.createTable("main", "prw_t", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                val s0 = c.currentSnapshotId
                val tableId = c.getTable("main", "prw_t", s0)!!.tableId
                val colId = c.getTableColumns(tableId, s0).single().columnId

                c.commitInsert(tableId, listOf(frag("src-a.parquet", colId, 2L)))
                val sA = c.currentSnapshotId
                c.commitInsert(tableId, listOf(frag("src-b.parquet", colId, 2L)))
                val sB = c.currentSnapshotId
                // Advance currentSnapshotId beyond planning snapshot sB via an unrelated commit.
                c.createSchema("unrelated_bump")
                val sUnrelated = c.currentSnapshotId
                assertThat(sUnrelated).isGreaterThan(sB)

                val files = c.getDataFiles(tableId, sUnrelated).sortedBy { it.beginSnapshot }
                val fileA = files[0]
                val fileB = files[1]
                val statsBefore = c.getTableStats(tableId)
                val scheduledBefore = c.listScheduledFileBatch(Instant.now().plusSeconds(3600), 100)
                val sourceIds = setOf(fileA.dataFileId, fileB.dataFileId)
                val outFrag = frag("merged.parquet", colId, 4L)

                // Invalid readSnapshotId on ordinary and partial rewrites.
                assertThatThrownBy { c.rewriteDataFiles(tableId, sourceIds, listOf(outFrag), sUnrelated + 100) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSnapshotId")
                assertThatThrownBy { c.rewriteDataFiles(tableId, sourceIds, listOf(outFrag), -1L) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSnapshotId")
                assertThatThrownBy {
                    c.rewriteDataFilesPartial(
                        tableId, sourceIds, listOf(PartialMergedFile(outFrag, sA, sB)), sUnrelated + 100,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSnapshotId")
                assertThatThrownBy {
                    c.rewriteDataFilesPartial(tableId, sourceIds, listOf(PartialMergedFile(outFrag, sA, sB)), -1L)
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSnapshotId")

                // Negative, inverted, and beyond-planning-boundary snapshot ranges on partial rewrite.
                assertThatThrownBy {
                    c.rewriteDataFilesPartial(tableId, sourceIds, listOf(PartialMergedFile(outFrag, -1L, sB)), sB)
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("invalid snapshot range")
                assertThatThrownBy {
                    c.rewriteDataFilesPartial(tableId, sourceIds, listOf(PartialMergedFile(outFrag, sB, sA)), sB)
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("invalid snapshot range")
                // partialMax == sUnrelated == currentSnapshotId, yet exceeds the actual planning boundary sB.
                assertThatThrownBy {
                    c.rewriteDataFilesPartial(
                        tableId, sourceIds, listOf(PartialMergedFile(outFrag, sA, sUnrelated)), sB,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("planning readSnapshotId")
                // Source fileB (created at sB) cannot be rewritten (ordinary or partial) using earlier planning snapshot sA.
                assertThatThrownBy {
                    c.rewriteDataFiles(tableId, setOf(fileB.dataFileId), listOf(frag("ord-early.parquet", colId, 2L)), sA)
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("begin_snapshot")
                assertThatThrownBy {
                    c.rewriteDataFilesPartial(
                        tableId, setOf(fileB.dataFileId), listOf(PartialMergedFile(outFrag, sA, sA)), sA,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("planning readSnapshotId")

                assertThat(c.currentSnapshotId).isEqualTo(sUnrelated)
                assertThat(c.getDataFiles(tableId, sUnrelated)).isEqualTo(files)
                assertThat(c.getTableStats(tableId)).isEqualTo(statsBefore)
                assertThat(c.listScheduledFileBatch(Instant.now().plusSeconds(3600), 100)).isEqualTo(scheduledBefore)

                // Valid control: partial rewrite planned at sB (with sA..sB <= sB < sUnrelated) succeeds cleanly.
                c.rewriteDataFilesPartial(tableId, sourceIds, listOf(PartialMergedFile(outFrag, sA, sB)), sB)
                val rewritten = c.getDataFiles(tableId, c.currentSnapshotId).single()
                assertThat(rewritten.path).isEqualTo("merged.parquet")
                assertThat(rewritten.beginSnapshot).isEqualTo(sA)
                assertThat(rewritten.partialMax).isEqualTo(sB)
                assertThat(rewritten.rowIdStart).isNull()
            }
        }

        @Test
        fun preservesValidRowIdGapsThroughDeleteRewriteAndSubsequentInsert() = fixture().use { f ->
            f.native(
                "CALL lake.set_option('data_inlining_row_limit', 0); " +
                    "CREATE TABLE lake.gaps(id INTEGER); " +
                    "INSERT INTO lake.gaps VALUES (1), (2), (3); " +
                    "INSERT INTO lake.gaps VALUES (4), (5); " +
                    "DELETE FROM lake.gaps WHERE id = 2",
            )
            val expectedBefore = f.native("SELECT rowid, id FROM lake.gaps ORDER BY rowid")
            assertThat(expectedBefore)
                .containsExactly(listOf("0", "1"), listOf("2", "3"), listOf("3", "4"), listOf("4", "5"))

            val seed = f.reader().use { c ->
                val s = c.currentSnapshotId
                val table = c.getTable("main", "gaps", s)!!
                val schema = c.listSchemas(s).single { it.schemaId == table.schemaId }
                val dir = Path.of(requireNotNull(c.getDataPath())).resolve(schema.path).resolve(table.path)
                val cid = c.getTableColumns(table.tableId, s).single().columnId
                val ids = c.getDataFiles(table.tableId, s).mapTo(linkedSetOf()) { it.dataFileId }
                RewriteSeed(table.tableId, cid, dir, s, ids)
            }
            val tableId = seed.tableId
            val colId = seed.colId
            val tableDir = seed.tableDir
            val readSnap = seed.readSnap
            val sourceIds = seed.sourceIds
            assertThat(nextRowId(f, tableId)).isEqualTo("5")

            // Write real rewritten Parquet with embedded row IDs preserving the gap at row_id=1.
            val mergedPath = tableDir.resolve("rewritten-gaps.parquet")
            f.native(
                "COPY (SELECT 1::INTEGER AS id, 0::BIGINT AS _ducklake_internal_row_id " +
                    "UNION ALL SELECT 3::INTEGER, 2::BIGINT " +
                    "UNION ALL SELECT 4::INTEGER, 3::BIGINT " +
                    "UNION ALL SELECT 5::INTEGER, 4::BIGINT) " +
                    "TO '$mergedPath' (FORMAT PARQUET, FIELD_IDS {id: $colId, _ducklake_internal_row_id: 2147483540})",
            )
            val nextPath = tableDir.resolve("next-insert.parquet")
            f.native(
                "COPY (SELECT 6::INTEGER AS id) TO '$nextPath' (FORMAT PARQUET, FIELD_IDS {id: $colId})",
            )

            f.reader().use { c ->
                val mergedFrag = DucklakeWriteFragment(
                    "rewritten-gaps.parquet",
                    Files.size(mergedPath),
                    0L,
                    4L,
                    listOf(DucklakeFileColumnStats(colId, 16L, 4L, 0L, "1", "5", false)),
                )
                c.rewriteDataFiles(tableId, sourceIds, listOf(mergedFrag), readSnap)
                assertThat(c.getDataFiles(tableId, c.currentSnapshotId).single().rowIdStart).isNull()
                assertThat(nextRowId(f, tableId)).isEqualTo("5")

                val insertFrag = DucklakeWriteFragment(
                    "next-insert.parquet",
                    Files.size(nextPath),
                    0L,
                    1L,
                    listOf(DucklakeFileColumnStats(colId, 4L, 1L, 0L, "6", "6", false)),
                )
                c.commitInsert(tableId, listOf(insertFrag))
                val inserted = c.getDataFiles(tableId, c.currentSnapshotId).single { it.path == "next-insert.parquet" }
                assertThat(inserted.rowIdStart).isEqualTo(5L)
            }
            assertThat(nextRowId(f, tableId)).isEqualTo("6")
            assertThat(f.native("SELECT rowid, id FROM lake.gaps ORDER BY rowid"))
                .containsExactly(
                    listOf("0", "1"), listOf("2", "3"), listOf("3", "4"), listOf("4", "5"), listOf("5", "6"),
                )
        }

        @Test
        fun analyzeAndFlushFailClosedOnMissingInvalidOrStaleAllocatorWhilePreservingFreshEmptyAnalyze() =
            fixture().use { f ->
                // Confirmed real-file repro: 10000 rows -> truncate -> 10000 more (rowids 10000..19999)
                // -> remove ducklake_table_stats -> analyzeTable MUST NOT seed next_row_id = 10000.
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 0); " +
                        "CREATE TABLE lake.trunc_an AS SELECT * FROM range(10000) t(id)",
                )
                f.reader().use { it.truncateTable("main", "trunc_an") }
                f.native("INSERT INTO lake.trunc_an SELECT * FROM range(10000, 20000)")
                assertThat(f.native("SELECT min(rowid), max(rowid) FROM lake.trunc_an"))
                    .containsExactly(listOf("10000", "19999"))

                val (tableId, colId) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "trunc_an", s)!!.tableId
                    tid to c.getTableColumns(tid, s).single().columnId
                }
                assertThat(nextRowId(f, tableId)).isEqualTo("20000")

                f.metadata("DELETE FROM ducklake_table_stats WHERE table_id = $tableId")
                f.reader().use { c ->
                    val before = c.currentSnapshotId
                    assertThatThrownBy { c.analyzeTable(tableId) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThat(c.currentSnapshotId).isEqualTo(before)
                    assertThat(c.getTableStats(tableId)).isNull()
                    assertThatThrownBy { c.commitInsert(tableId, listOf(frag("collide.parquet", colId, 1L))) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                }

                // Stale positive, NULL, and negative next_row_id fail closed in analyzeTable AND commitInsert.
                f.metadata(
                    "INSERT INTO ducklake_table_stats (table_id, record_count, next_row_id, file_size_bytes) " +
                        "VALUES ($tableId, 10000, 10000, 100)",
                )
                for (badNext in listOf("10000", "15000", "NULL", "-1")) {
                    f.metadata("UPDATE ducklake_table_stats SET next_row_id = $badNext WHERE table_id = $tableId")
                    f.reader().use { c ->
                        val before = c.currentSnapshotId
                        assertThatThrownBy { c.analyzeTable(tableId) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThatThrownBy { c.commitInsert(tableId, listOf(frag("stale-ins.parquet", colId, 1L))) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThat(c.currentSnapshotId).isEqualTo(before)
                    }
                }
                // Restoring valid next_row_id = 20000 allows analyzeTable and preserves next_row_id.
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = 20000 WHERE table_id = $tableId")
                f.reader().use { c -> c.analyzeTable(tableId) }
                assertThat(nextRowId(f, tableId)).isEqualTo("20000")

                // Fresh empty table retains valid analyzeTable behavior (seeds 0, 0, 0) and first insert starts at 0.
                f.reader().use { c ->
                    c.createTable("main", "empty_an", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val s = c.currentSnapshotId
                    val emptyId = c.getTable("main", "empty_an", s)!!.tableId
                    val emptyCol = c.getTableColumns(emptyId, s).single().columnId
                    c.analyzeTable(emptyId)
                    assertThat(c.getTableStats(emptyId)!!.recordCount).isZero()
                    assertThat(nextRowId(f, emptyId)).isEqualTo("0")
                    c.commitInsert(emptyId, listOf(frag("first-after-an.parquet", emptyCol, 2L)))
                    assertThat(c.getDataFiles(emptyId, c.currentSnapshotId).single().rowIdStart).isEqualTo(0L)
                    assertThat(nextRowId(f, emptyId)).isEqualTo("2")
                }

                // Truncated-now-empty table with deleted stats fails closed on analyzeTable (does not seed 0).
                f.reader().use { it.truncateTable("main", "empty_an") }
                val truncatedEmptyId = f.reader().use { it.getTable("main", "empty_an", it.currentSnapshotId)!!.tableId }
                f.metadata("DELETE FROM ducklake_table_stats WHERE table_id = $truncatedEmptyId")
                f.reader().use { c ->
                    val before = c.currentSnapshotId
                    assertThatThrownBy { c.analyzeTable(truncatedEmptyId) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThat(c.currentSnapshotId).isEqualTo(before)
                }

                // FLUSH with missing, NULL, or negative allocator fails closed instead of seeding from first file.
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 20); " +
                        "CREATE TABLE lake.fl_alloc(id INTEGER); " +
                        "INSERT INTO lake.fl_alloc VALUES (1), (2); " +
                        "UPDATE lake.fl_alloc SET id = 10 WHERE id = 1; " +
                        "UPDATE lake.fl_alloc SET id = 20 WHERE id = 10",
                )
                val (flTableId, flColId, flSnap) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "fl_alloc", s)!!.tableId
                    Triple(tid, c.getTableColumns(tid, s).single().columnId, s)
                }
                val savedAllocator = nextRowId(f, flTableId)!!
                val flushFile = FlushedInlinedFile(frag("fl.parquet", flColId, 4L), flSnap - 2, flSnap, 0L)

                f.metadata("DELETE FROM ducklake_table_stats WHERE table_id = $flTableId")
                f.reader().use { c ->
                    assertThatThrownBy {
                        c.flushInlinedDataWithSnapshots(flTableId, listOf(flushFile), emptyList(), flSnap)
                    }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("next_row_id")
                    assertThat(c.currentSnapshotId).isEqualTo(flSnap)
                    assertThat(c.getTableStats(flTableId)).isNull()
                }
                f.metadata(
                    "INSERT INTO ducklake_table_stats (table_id, record_count, next_row_id, file_size_bytes) " +
                        "VALUES ($flTableId, 4, NULL, 0)",
                )
                for (badAlloc in listOf("NULL", "-1")) {
                    f.metadata("UPDATE ducklake_table_stats SET next_row_id = $badAlloc WHERE table_id = $flTableId")
                    f.reader().use { c ->
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(flTableId, listOf(flushFile), emptyList(), flSnap)
                        }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("next_row_id")
                        assertThat(c.currentSnapshotId).isEqualTo(flSnap)
                    }
                }
                // Restoring valid allocator allows repeated-UPDATE non-contiguous flush without advancing next_row_id.
                f.metadata("UPDATE ducklake_table_stats SET next_row_id = $savedAllocator WHERE table_id = $flTableId")
                f.reader().use { c ->
                    c.flushInlinedDataWithSnapshots(flTableId, listOf(flushFile), emptyList(), flSnap)
                    assertThat(c.currentSnapshotId).isEqualTo(flSnap + 1)
                }
                assertThat(nextRowId(f, flTableId)).isEqualTo(savedAllocator)

                // Valid native repeated inlined UPDATEs -> native flush -> JVM analyzeTable + commitInsert:
                // flushed partial file has record_count > next_row_id due to repeated UPDATE row versions,
                // so neither analyzeTable nor commitInsert may treat row_id_start + record_count as an upper bound.
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 20); " +
                        "CREATE TABLE lake.native_rep_upd(id INTEGER); " +
                        "INSERT INTO lake.native_rep_upd VALUES (1), (2); " +
                        "UPDATE lake.native_rep_upd SET id = 10 WHERE id = 1; " +
                        "UPDATE lake.native_rep_upd SET id = 20 WHERE id = 10; " +
                        "UPDATE lake.native_rep_upd SET id = 30 WHERE id = 20; " +
                        "CALL ducklake_flush_inlined_data('lake', schema_name => 'main', table_name => 'native_rep_upd')",
                )
                val (repId, repCol) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "native_rep_upd", s)!!.tableId
                    val flushed = c.getDataFiles(tid, s).single()
                    assertThat(flushed.partialMax).isNotNull()
                    assertThat(flushed.rowIdStart).isEqualTo(0L)
                    assertThat(flushed.recordCount).isGreaterThan(nextRowId(f, tid)!!.toLong())
                    tid to c.getTableColumns(tid, s).single().columnId
                }
                val expectedAlloc = nextRowId(f, repId)!!.toLong()
                f.reader().use { c ->
                    c.analyzeTable(repId)
                    assertThat(nextRowId(f, repId)!!.toLong()).isEqualTo(expectedAlloc)
                    c.commitInsert(repId, listOf(frag("after-rep-upd.parquet", repCol, 1L)))
                    val added = c.getDataFiles(repId, c.currentSnapshotId).single { it.path == "after-rep-upd.parquet" }
                    assertThat(added.rowIdStart).isEqualTo(expectedAlloc)
                }
                assertThat(nextRowId(f, repId)!!.toLong()).isEqualTo(expectedAlloc + 1L)
            }
    }

    @Test
    fun partialRewriteRetryRechecksNewerNativeInlineDeleteBeforePublishing() = LegacyWriteFixture.Postgres().use { f ->
        f.native(
            "CALL lake.set_option('data_inlining_row_limit', 0); " +
                "CREATE TABLE lake.prw_retry(id INTEGER); " +
                "INSERT INTO lake.prw_retry VALUES (1), (2); " +
                "CALL lake.set_option('data_inlining_row_limit', 10)",
        )
        f.reader().use { c ->
            val readSnap = c.currentSnapshotId
            val tableId = c.getTable("main", "prw_retry", readSnap)!!.tableId
            val colId = c.getTableColumns(tableId, readSnap).single().columnId
            val source = c.getDataFiles(tableId, readSnap).single()
            val merged = PartialMergedFile(
                frag("retry-merged.parquet", colId, 2L), source.beginSnapshot, source.beginSnapshot,
            )
            val attempts = AtomicInteger()
            val publications = AtomicInteger()
            c.beforeWriteTransactionAction = Runnable {
                if (attempts.incrementAndGet() == 2) {
                    f.native("DELETE FROM lake.prw_retry WHERE id = 2")
                }
            }
            c.beforeSnapshotInsertAction = Runnable {
                if (publications.getAndIncrement() == 0) {
                    throw TransactionConflictException("forced retry before publication", null)
                }
            }
            try {
                assertThatThrownBy {
                    c.rewriteDataFilesPartial(tableId, setOf(source.dataFileId), listOf(merged), readSnap)
                }
                    .isInstanceOf(LogicalConflictException::class.java)
                    .hasMessageContaining("inlined")
                    .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
            } finally {
                c.beforeWriteTransactionAction = Runnable {}
                c.beforeSnapshotInsertAction = Runnable {}
            }
            assertThat(attempts.get()).isEqualTo(2)
            assertThat(publications.get()).isEqualTo(1)
            assertThat(c.getDataFiles(tableId, c.currentSnapshotId).map { it.dataFileId })
                .containsExactly(source.dataFileId)
            assertThat(c.listScheduledFileBatch(Instant.now().plusSeconds(3600), 100)).isEmpty()
        }
        assertThat(f.native("SELECT id FROM lake.prw_retry ORDER BY id")).containsExactly(listOf("1"))
    }

    private data class RewriteSeed(
        val tableId: Long,
        val colId: Long,
        val tableDir: Path,
        val readSnap: Long,
        val sourceIds: Set<Long>,
    )

    companion object {
        private fun frag(path: String, colId: Long, records: Long) = DucklakeWriteFragment(
            path,
            100L,
            0L,
            records,
            listOf(DucklakeFileColumnStats(colId, records * 4L, records, 0L, "1", "9", false)),
        )

        private fun nextRowId(f: LegacyWriteFixture, tableId: Long): String? =
            f.native("SELECT next_row_id FROM __ducklake_metadata_lake.ducklake_table_stats WHERE table_id = $tableId")
                .single()
                .single()
    }
}
