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

/**
 * Regression suite for Step 2: duplicate delete targets, malformed embedded snapshot bounds,
 * negative delete metrics, and invalid planning readSnapshotId on DELETE and MERGE.
 */
internal class TestDeleteAndMergeValidationGuards {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    @Test
    fun deleteFragmentConstructorRejectsHalfPopulatedNegativeAndInvertedBounds() {
        assertThatThrownBy { DucklakeDeleteFragment(1L, "a.parquet", 1, 10, 0, 1, "parquet", 2L, null) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("both be set or both be null")
        assertThatThrownBy { DucklakeDeleteFragment(1L, "a.parquet", 1, 10, 0, 1, "parquet", null, 2L) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("both be set or both be null")
        assertThatThrownBy { DucklakeDeleteFragment(1L, "a.parquet", 1, 10, 0, 1, "parquet", -1L, 2L) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("nonnegative")
        assertThatThrownBy { DucklakeDeleteFragment(1L, "a.parquet", 1, 10, 0, 1, "parquet", -3L, -1L) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("nonnegative")
        assertThatThrownBy { DucklakeDeleteFragment(1L, "a.parquet", 1, 10, 0, 1, "parquet", 5L, 3L) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("<=")

        val plain = DucklakeDeleteFragment(1L, "plain.parquet", 1, 10, 0, 1)
        assertThat(plain.hasEmbeddedSnapshots).isFalse()
        val zero = DucklakeDeleteFragment(1L, "zero.parquet", 1, 10, 0, 1, "parquet", 0L, 0L)
        assertThat(zero.hasEmbeddedSnapshots).isTrue()
        val tagged = DucklakeDeleteFragment(1L, "tagged.parquet", 1, 10, 0, 1, "parquet", 2L, 5L)
        assertThat(tagged.hasEmbeddedSnapshots).isTrue()
    }

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun rejectsDuplicateTargetsAcrossPlainAndTaggedOnDeleteAndMerge(): Unit = fixture().use { f ->
            val (tableId, colId, files) = seedTwoFiles(f)
            val targetId = files[0].dataFileId
            f.reader().use { c ->
                val baseSnap = c.currentSnapshotId
                val nextSnap = baseSnap + 1
                // Seed one existing plain delete so we also prove rejection does not retire or schedule it.
                c.commitDelete(
                    tableId,
                    listOf(DucklakeDeleteFragment(targetId, "seed-del.parquet", 1, 100, 0, 1)),
                    baseSnap,
                )
                val before = c.currentSnapshotId
                val filesBefore = c.getDataFiles(tableId, before)
                val statsBefore = c.getTableStats(tableId)
                val deletionsBefore = c.getDeletionsBetween(tableId, 0, before)
                val scheduledBefore = c.listScheduledFileBatch(Instant.now().plusSeconds(3600), 100)
                val commitSnap = before + 1
                val plainA = DucklakeDeleteFragment(targetId, "dup-plain-a.parquet", 2, 100, 0, 1)
                val plainB = DucklakeDeleteFragment(targetId, "dup-plain-b.parquet", 2, 100, 0, 1)
                val taggedA = DucklakeDeleteFragment(
                    targetId, "dup-tagged-a.parquet", 2, 100, 0, 1, "parquet", nextSnap, commitSnap,
                )
                val taggedB = DucklakeDeleteFragment(
                    targetId, "dup-tagged-b.parquet", 2, 100, 0, 1, "parquet", nextSnap, commitSnap,
                )
                val insertFrag = DucklakeWriteFragment(
                    "merge-ins.parquet", 100L, 0L, 1L,
                    listOf(DucklakeFileColumnStats(colId, 4L, 1L, 0L, "99", "99", false)),
                )

                val duplicateBatches = listOf(
                    listOf(plainA, plainB),
                    listOf(taggedA, taggedB),
                    listOf(plainA, taggedA),
                    listOf(taggedA, plainA),
                )
                for (batch in duplicateBatches) {
                    assertThatThrownBy { c.commitDelete(tableId, batch, before) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("Duplicate delete fragments")
                        .hasMessageContaining(targetId.toString())
                    assertThatThrownBy { c.commitMerge(tableId, batch, listOf(insertFrag), before) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("Duplicate delete fragments")
                        .hasMessageContaining(targetId.toString())
                }

                assertThat(c.currentSnapshotId).isEqualTo(before)
                assertThat(c.getDataFiles(tableId, before)).isEqualTo(filesBefore)
                assertThat(c.getDataFiles(tableId, before).filter { it.dataFileId == targetId }).hasSize(1)
                assertThat(c.getTableStats(tableId)).isEqualTo(statsBefore)
                assertThat(c.getDeletionsBetween(tableId, 0, before)).isEqualTo(deletionsBefore)
                assertThat(c.listScheduledFileBatch(Instant.now().plusSeconds(3600), 100)).isEqualTo(scheduledBefore)
            }
            assertThat(deleteFileRows(f, tableId)).hasSize(1)
        }

        @Test
        fun rejectsInvalidReadSnapshotFutureTagNegativeMetricsAndStaleTagWithoutRetiringPrior(): Unit = fixture().use { f ->
            val (tableId, colId, files) = seedTwoFiles(f)
            val targetId = files[0].dataFileId
            f.reader().use { c ->
                val initial = c.currentSnapshotId
                c.commitDelete(
                    tableId,
                    listOf(DucklakeDeleteFragment(targetId, "active-del.parquet", 1, 100, 0, 1)),
                    initial,
                )
                val before = c.currentSnapshotId
                val filesBefore = c.getDataFiles(tableId, before)
                val scheduledBefore = c.listScheduledFileBatch(Instant.now().plusSeconds(3600), 100)
                val plain = DucklakeDeleteFragment(targetId, "next-del.parquet", 2, 100, 0, 1)
                val insertFrag = DucklakeWriteFragment(
                    "ins.parquet", 100L, 0L, 1L,
                    listOf(DucklakeFileColumnStats(colId, 4L, 1L, 0L, "99", "99", false)),
                )

                // Future readSnapshotId (baseline accepted current+100 and bypassed newer-delete conflict check).
                assertThatThrownBy { c.commitDelete(tableId, listOf(plain), before + 100) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSnapshotId")
                assertThatThrownBy { c.commitDelete(tableId, listOf(plain), -1L) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSnapshotId")
                assertThatThrownBy { c.commitMerge(tableId, listOf(plain), listOf(insertFrag), before + 100) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSnapshotId")
                assertThatThrownBy { c.commitMerge(tableId, emptyList(), listOf(insertFrag), before + 100) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSnapshotId")
                assertThatThrownBy { c.commitMerge(tableId, emptyList(), listOf(insertFrag), -1L) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSnapshotId")

                // Future embeddedSnapshotMax > commitSnapshotId.
                val futureTag = DucklakeDeleteFragment(
                    targetId, "future-tag.parquet", 2, 100, 0, 1, "parquet", before, before + 2,
                )
                assertThatThrownBy { c.commitDelete(tableId, listOf(futureTag), before) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("embedded snapshot range")

                // Negative delete counts/sizes are rejected.
                for (bad in listOf(
                    DucklakeDeleteFragment(targetId, "neg-cnt.parquet", -1, 100, 0, 1),
                    DucklakeDeleteFragment(targetId, "neg-size.parquet", 1, -100, 0, 1),
                )) {
                    assertThatThrownBy { c.commitDelete(tableId, listOf(bad), before) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("nonnegative")
                }

                // Stale tagged delete (max == before < commitSnapshotId == before + 1): non-retryable LogicalConflictException.
                val staleTag = DucklakeDeleteFragment(
                    targetId, "stale-tag.parquet", 2, 100, 0, 1, "parquet", before, before,
                )
                assertThatThrownBy { c.commitDelete(tableId, listOf(staleTag), before) }
                    .isInstanceOf(LogicalConflictException::class.java)
                    .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
                    .hasMessageContaining("lands at snapshot")

                assertThat(c.currentSnapshotId).isEqualTo(before)
                assertThat(c.getDataFiles(tableId, before)).isEqualTo(filesBefore)
                assertThat(c.listScheduledFileBatch(Instant.now().plusSeconds(3600), 100)).isEqualTo(scheduledBefore)
            }
            assertThat(deleteFileRows(f, tableId)).hasSize(1)
        }

        @Test
        fun preservesValidLegacyTaggedMixedDistinctTargetsAndOlderReadSnapshotInterop(): Unit = fixture().use { f ->
            val (tableId, _, files) = seedTwoFiles(f)
            val fileA = files[0]
            val fileB = files[1]
            val snapshots = f.reader().use { c ->
                val s0 = c.currentSnapshotId
                val table = c.getTable("main", "t", s0)!!
                val schema = c.listSchemas(s0).single { it.schemaId == table.schemaId }
                val dataRoot = Path.of(requireNotNull(c.getDataPath()))
                val tableDir = dataRoot.resolve(schema.path).resolve(table.path)
                val pathA = tableDir.resolve(fileA.path).toString()
                val pathB = tableDir.resolve(fileB.path).toString()

                // 1. Mixed plain (fileA) + tagged (fileB) on DISTINCT targets in one commitDelete.
                val s1 = s0 + 1
                val plainDelA = writePlainDeleteFile(f, tableDir.resolve("del-a1.parquet"), pathA, listOf(0L))
                val taggedDelB = writeTaggedDeleteFile(f, tableDir.resolve("del-b1.parquet"), pathB, mapOf(0L to s1))
                c.commitDelete(
                    tableId,
                    listOf(
                        DucklakeDeleteFragment(fileA.dataFileId, "del-a1.parquet", 1, plainDelA, 0, 1),
                        DucklakeDeleteFragment(fileB.dataFileId, "del-b1.parquet", 1, taggedDelB, 0, 1, "parquet", s1, s1),
                    ),
                    s0,
                )
                assertThat(c.currentSnapshotId).isEqualTo(s1)
                assertThat(c.getDataFiles(tableId, s1)).hasSize(2)

                // 2. Replace fileA (plain) and fileB (tagged consolidated) in subsequent commits.
                val s2 = s1 + 1
                val plainDelA2 = writePlainDeleteFile(f, tableDir.resolve("del-a2.parquet"), pathA, listOf(0L, 1L))
                c.commitDelete(
                    tableId,
                    listOf(DucklakeDeleteFragment(fileA.dataFileId, "del-a2.parquet", 2, plainDelA2, 0, 1)),
                    s1,
                )
                assertThat(c.currentSnapshotId).isEqualTo(s2)

                // FileB was not modified at s2, so planning at older valid readSnapshotId = s1 is still allowed.
                val s3 = s2 + 1
                val taggedDelB2 = writeTaggedDeleteFile(
                    f, tableDir.resolve("del-b2.parquet"), pathB, mapOf(0L to s1, 1L to s3),
                )
                c.commitDelete(
                    tableId,
                    listOf(
                        DucklakeDeleteFragment(fileB.dataFileId, "del-b2.parquet", 2, taggedDelB2, 0, 1, "parquet", s1, s3),
                    ),
                    s1,
                )
                assertThat(c.currentSnapshotId).isEqualTo(s3)

                // Exactly one active delete descriptor per target.
                val active = c.getDataFiles(tableId, s3)
                assertThat(active).hasSize(2)
                assertThat(active.single { it.dataFileId == fileA.dataFileId }.deleteFilePath)
                    .isEqualTo("del-a2.parquet")
                assertThat(active.single { it.dataFileId == fileB.dataFileId }.deleteFilePath)
                    .isEqualTo("del-b2.parquet")
                assertThat(c.getLiveRowCount(tableId, s3)).isEqualTo(2L)
                listOf(s0, s1, s2, s3)
            }

            // Native DuckDB reads current and historical snapshots accurately.
            assertThat(f.native("SELECT id FROM lake.t AT(VERSION=>${snapshots[0]}) ORDER BY id"))
                .containsExactly(listOf("1"), listOf("2"), listOf("3"), listOf("4"), listOf("5"), listOf("6"))
            assertThat(f.native("SELECT id FROM lake.t AT(VERSION=>${snapshots[1]}) ORDER BY id"))
                .containsExactly(listOf("2"), listOf("3"), listOf("5"), listOf("6"))
            assertThat(f.native("SELECT id FROM lake.t AT(VERSION=>${snapshots[2]}) ORDER BY id"))
                .containsExactly(listOf("3"), listOf("5"), listOf("6"))
            assertThat(f.native("SELECT id FROM lake.t ORDER BY id"))
                .containsExactly(listOf("3"), listOf("6"))
        }

        @Test
        fun rejectsTaggedHistoryResurrectionEndedOverlapTargetBeginAfterReadAndPathReuse(): Unit = fixture().use { f ->
            f.native(
                "CALL lake.set_option('data_inlining_row_limit', 0); " +
                    "CREATE TABLE lake.del_hist(id INTEGER); " +
                    "INSERT INTO lake.del_hist VALUES (1), (2), (3)",
            )
            val sA = f.reader().use { it.currentSnapshotId }
            f.native("INSERT INTO lake.del_hist VALUES (4), (5), (6)")
            val sB = f.reader().use { it.currentSnapshotId }

            val (tableId, colId, files) = f.reader().use { c ->
                val tid = c.getTable("main", "del_hist", sB)!!.tableId
                val cid = c.getTableColumns(tid, sB).single().columnId
                Triple(tid, cid, c.getDataFiles(tid, sB).sortedBy { it.beginSnapshot })
            }
            val fileA = files[0]
            val fileB = files[1]
            val tableDir = f.reader().use { c ->
                val table = c.getTable("main", "del_hist", sB)!!
                val schema = c.listSchemas(sB).single { it.schemaId == table.schemaId }
                Path.of(requireNotNull(c.getDataPath())).resolve(schema.path).resolve(table.path)
            }
            val pathA = tableDir.resolve(fileA.path).toString()

            // 1. Target begin_snapshot > readSnapshotId rejected on commitDelete and commitMerge.
            f.reader().use { c ->
                val ins = DucklakeWriteFragment(
                    "m-ins.parquet", 64L, 0L, 1L,
                    listOf(DucklakeFileColumnStats(colId, 4L, 1L, 0L, "9", "9", false)),
                )
                assertThatThrownBy {
                    c.commitDelete(tableId, listOf(DucklakeDeleteFragment(fileB.dataFileId, "d-early.parquet", 1, 64, 0, 1)), sA)
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("begin_snapshot")
                assertThatThrownBy {
                    c.commitMerge(
                        tableId,
                        listOf(DucklakeDeleteFragment(fileB.dataFileId, "m-early.parquet", 1, 64, 0, 1)),
                        listOf(ins),
                        sA,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("begin_snapshot")
                assertThat(c.currentSnapshotId).isEqualTo(sB)
            }

            // 2. First tagged delete (no prior active row) must have min == commitSnapshot (cannot backdate).
            f.reader().use { c ->
                val commitSnap = c.currentSnapshotId + 1
                val backdatedFirst = DucklakeDeleteFragment(
                    fileB.dataFileId, "backdated-first.parquet", 1, 64, 0, 1, "parquet", sA, commitSnap,
                )
                assertThatThrownBy { c.commitDelete(tableId, listOf(backdatedFirst), sB) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("no prior active delete file")
                assertThat(c.currentSnapshotId).isEqualTo(sB)
            }

            // 3. Sol's repro: plain delete at sDel1, bump at sBump, tagged replacement [sCommit, sCommit] MUST fail
            // (otherwise deleting prior row resurrects sDel1..sBump). Tagged [sDel1, sCommit] succeeds.
            val delA1Size = writePlainDeleteFile(f, tableDir.resolve("plain-a1.parquet"), pathA, listOf(0L))
            val (sDel1, sBump) = f.reader().use { c ->
                c.commitDelete(
                    tableId,
                    listOf(DucklakeDeleteFragment(fileA.dataFileId, "plain-a1.parquet", 1, delA1Size, 0, 1)),
                    sB,
                )
                val firstDelSnap = c.currentSnapshotId
                c.createSchema("bump_after_plain_del")
                firstDelSnap to c.currentSnapshotId
            }
            f.reader().use { c ->
                val commitSnap = sBump + 1
                // Duplicate path across two distinct targets rejected.
                assertThatThrownBy {
                    c.commitDelete(
                        tableId,
                        listOf(
                            DucklakeDeleteFragment(fileA.dataFileId, "same-path.parquet", 2, 64, 0, 1),
                            DucklakeDeleteFragment(fileB.dataFileId, "same-path.parquet", 1, 64, 0, 1),
                        ),
                        sBump,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("Duplicate delete file path")

                // Reusing superseded active delete path rejected.
                assertThatThrownBy {
                    c.commitDelete(
                        tableId,
                        listOf(
                            DucklakeDeleteFragment(
                                fileA.dataFileId, "plain-a1.parquet", 2, 64, 0, 1, "parquet", sDel1, commitSnap,
                            ),
                        ),
                        sBump,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("superseded")

                // Tagged min == commitSnap != prior active begin (sDel1) rejected!
                assertThatThrownBy {
                    c.commitDelete(
                        tableId,
                        listOf(
                            DucklakeDeleteFragment(
                                fileA.dataFileId, "resurrect.parquet", 2, 64, 0, 1, "parquet", commitSnap, commitSnap,
                            ),
                        ),
                        sBump,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("must match prior active delete begin_snapshot")
                assertThat(c.currentSnapshotId).isEqualTo(sBump)
            }
            // Prior delete row at sDel1 still intact across sDel1 and sBump.
            assertThat(f.native("SELECT id FROM lake.del_hist AT(VERSION=>$sDel1) ORDER BY id"))
                .containsExactly(listOf("2"), listOf("3"), listOf("4"), listOf("5"), listOf("6"))
            assertThat(f.native("SELECT id FROM lake.del_hist AT(VERSION=>$sBump) ORDER BY id"))
                .containsExactly(listOf("2"), listOf("3"), listOf("4"), listOf("5"), listOf("6"))

            // Valid tagged replacement [sDel1, sBump + 1] succeeds and schedules plain-a1.parquet.
            val sTagged = sBump + 1
            val taggedSize = writeTaggedDeleteFile(
                f, tableDir.resolve("tagged-a2.parquet"), pathA, mapOf(0L to sDel1, 1L to sTagged),
            )
            f.reader().use { c ->
                c.commitDelete(
                    tableId,
                    listOf(
                        DucklakeDeleteFragment(
                            fileA.dataFileId, "tagged-a2.parquet", 2, taggedSize, 0, 1, "parquet", sDel1, sTagged,
                        ),
                    ),
                    sBump,
                )
                assertThat(c.currentSnapshotId).isEqualTo(sTagged)
            }
            assertThat(f.native("SELECT id FROM lake.del_hist AT(VERSION=>$sDel1) ORDER BY id"))
                .containsExactly(listOf("2"), listOf("3"), listOf("4"), listOf("5"), listOf("6"))
            assertThat(f.native("SELECT id FROM lake.del_hist AT(VERSION=>$sBump) ORDER BY id"))
                .containsExactly(listOf("2"), listOf("3"), listOf("4"), listOf("5"), listOf("6"))
            assertThat(f.native("SELECT id FROM lake.del_hist AT(VERSION=>$sTagged) ORDER BY id"))
                .containsExactly(listOf("3"), listOf("4"), listOf("5"), listOf("6"))

            // 4. Reusing plain-a1.parquet (now in ducklake_files_scheduled_for_deletion) is rejected!
            fun assertQueuedPathRejected() = f.reader().use { c ->
                val before = c.currentSnapshotId
                assertThatThrownBy {
                    c.commitDelete(
                        tableId,
                        listOf(
                            DucklakeDeleteFragment(
                                fileB.dataFileId, "plain-a1.parquet", 1, 64, 0, 1, "parquet", before + 1, before + 1,
                            ),
                        ),
                        before,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("already scheduled for deletion")
                assertThat(c.currentSnapshotId).isEqualTo(before)
            }
            assertQueuedPathRejected()
            // Native queue entries may spell this same file relative to data_path, not the table.
            f.metadata(
                "UPDATE ducklake_files_scheduled_for_deletion SET path_is_relative = TRUE, " +
                    "path = REPLACE(path, (SELECT value FROM ducklake_metadata " +
                    "WHERE key = 'data_path' AND scope IS NULL), '') WHERE path LIKE '%plain-a1.parquet'",
            )
            assertQueuedPathRejected()

            // 5. Repeated plain history (plain-b1 -> plain-b2): promoting cumulative plain-b2 to tagged
            // is rejected (both overlapping and adjacent ended predecessor), while plain -> plain remains valid.
            val plainB1Snap = f.reader().use { c ->
                val cur = c.currentSnapshotId
                c.commitDelete(
                    tableId, listOf(DucklakeDeleteFragment(fileB.dataFileId, "plain-b1.parquet", 1, 64, 0, 1)), cur,
                )
                c.currentSnapshotId
            }
            val plainB2Snap = f.reader().use { c ->
                c.commitDelete(
                    tableId, listOf(DucklakeDeleteFragment(fileB.dataFileId, "plain-b2.parquet", 2, 64, 0, 1)), plainB1Snap,
                )
                c.currentSnapshotId
            }
            // Adjacent ended predecessor (end_snapshot == plainB2Snap): tagged promotion [plainB2Snap, plainB2Snap + 1]
            // would re-report plain-b1's deletions at plainB2Snap -> MUST be rejected.
            f.reader().use { c ->
                assertThatThrownBy {
                    c.commitDelete(
                        tableId,
                        listOf(
                            DucklakeDeleteFragment(
                                fileB.dataFileId, "promote-b3.parquet", 3, 64, 0, 1, "parquet", plainB2Snap, plainB2Snap + 1,
                            ),
                        ),
                        plainB2Snap,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("ended delete-file history")
                assertThat(c.currentSnapshotId).isEqualTo(plainB2Snap)

                // Plain -> plain replacement remains valid when ended history exists.
                c.commitDelete(
                    tableId,
                    listOf(DucklakeDeleteFragment(fileB.dataFileId, "plain-b3.parquet", 3, 64, 0, 1)),
                    plainB2Snap,
                )
                assertThat(c.currentSnapshotId).isEqualTo(plainB2Snap + 1)
            }
        }

        private fun deleteFileRows(f: LegacyWriteFixture, tableId: Long): List<List<String?>> =
            f.native(
                "SELECT delete_file_id, path, begin_snapshot, end_snapshot, partial_max " +
                    "FROM ${f.nativeMetadataName}.ducklake_delete_file " +
                    "WHERE table_id = $tableId ORDER BY delete_file_id",
            )

        private fun seedTwoFiles(f: LegacyWriteFixture): Triple<Long, Long, List<DucklakeDataFile>> {
            f.native(
                "CALL lake.set_option('data_inlining_row_limit',0); " +
                    "CREATE TABLE lake.t(id INTEGER); " +
                    "INSERT INTO lake.t VALUES(1),(2),(3); " +
                    "INSERT INTO lake.t VALUES(4),(5),(6)",
            )
            return f.reader().use { c ->
                val s = c.currentSnapshotId
                val tableId = c.getTable("main", "t", s)!!.tableId
                val colId = c.getTableColumns(tableId, s).single().columnId
                val files = c.getDataFiles(tableId, s).sortedBy { it.rowIdStart }
                assertThat(files).hasSize(2)
                Triple(tableId, colId, files)
            }
        }

        private fun writePlainDeleteFile(
            f: LegacyWriteFixture,
            dest: Path,
            dataFilePath: String,
            positions: List<Long>,
        ): Long {
            val rows = positions.sorted().joinToString(" UNION ALL ") { pos ->
                "SELECT '${dataFilePath.replace("'", "''")}' AS file_path, ${pos}::BIGINT AS pos"
            }
            f.writeParquet("COPY (SELECT * FROM ($rows) ORDER BY pos) TO '$dest' (FORMAT PARQUET)")
            return Files.size(dest)
        }

        private fun writeTaggedDeleteFile(
            f: LegacyWriteFixture,
            dest: Path,
            dataFilePath: String,
            positions: Map<Long, Long>,
        ): Long {
            val rows = positions.entries.sortedBy { it.key }.joinToString(" UNION ALL ") { (pos, snap) ->
                "SELECT '${dataFilePath.replace("'", "''")}' AS file_path, ${pos}::BIGINT AS pos, " +
                    "${snap}::BIGINT AS _ducklake_internal_snapshot_id"
            }
            f.writeParquet("COPY (SELECT * FROM ($rows) ORDER BY pos) TO '$dest' (FORMAT PARQUET)")
            return Files.size(dest)
        }
    }
}
