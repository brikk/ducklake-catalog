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

import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidation.Companion.capture
import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidation.Companion.materialize
import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidation.Companion.scheduledPaths
import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidation.Companion.snap
import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidation.Companion.tableDir
import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidation.Companion.withDir
import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidation.Companion.writePlainDelete
import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidation.Companion.writeTaggedDelete
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.nio.file.Files

internal class TestFlushInlinedHistoryAndPaths {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    abstract class Contract(protected val fixture: () -> LegacyWriteFixture) {
        @Test
        fun crossRolePathCollisionsAndRegisteredOrScheduledPathReuseRejectWithoutMutation() =
            withDir("flush-paths-") { root ->
                fixture().use { f ->
                    // 1. Cross-role collision: data file and attached delete file share the same relative path.
                    f.native("CREATE TABLE lake.t_role(id INTEGER); INSERT INTO lake.t_role VALUES (1), (2)")
                    f.native("DELETE FROM lake.t_role WHERE id = 1")
                    val roleSnap = snap(f)
                    val rolePlan = capture(f, "t_role")
                    val roleOut = materialize(f, root, "role", rolePlan)
                    val samePathDel = requireNotNull(roleOut.deleteFragment).copy(path = roleOut.fragment.path)
                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                rolePlan.tableId,
                                listOf(roleOut.copy(deleteFragment = samePathDel)),
                                emptyList(),
                                roleSnap,
                            )
                        }.isInstanceOf(IllegalArgumentException::class.java)
                            .hasMessageContaining("duplicate output file path")
                        assertThat(c.currentSnapshotId).isEqualTo(roleSnap)
                        assertThat(c.getDataFiles(rolePlan.tableId, roleSnap)).isEmpty()
                        assertThat(c.countInlinedRows(rolePlan.tableId, rolePlan.schemaVersion, roleSnap)).isEqualTo(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)
                    }

                    // 2. Reuse of registered data path, active delete path, and deletion-queued path.
                    f.native(
                        "CREATE TABLE lake.t_reuse(id INTEGER);" +
                            "INSERT INTO lake.t_reuse VALUES (1), (2), (3), (4);" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_reuse')",
                    )
                    f.native("DELETE FROM lake.t_reuse WHERE id = 1")
                    val del1 = snap(f)
                    val (dataFile, dir) = f.reader().use { c ->
                        val table = c.getTable("main", "t_reuse", del1)!!
                        c.getDataFiles(table.tableId, del1).single() to tableDir(c, table, del1)
                    }
                    val fullDataPath = dir.resolve(dataFile.path).toString()
                    val del1Size = writeTaggedDelete(f, dir.resolve("del1.parquet"), fullDataPath, mapOf(0L to del1))
                    val del1Frag = DucklakeDeleteFragment(
                        dataFile.dataFileId, "del1.parquet", 1L, del1Size, 0L, 1L, "parquet", del1, del1,
                    )
                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        // Reusing target data file's own path must reject before mutation.
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                dataFile.tableId, emptyList(), listOf(del1Frag.copy(path = dataFile.path)), del1,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_data_file")
                        assertThat(c.currentSnapshotId).isEqualTo(del1)
                        assertThat(c.getInlinedDeletes(dataFile.tableId, del1)).containsKey(dataFile.dataFileId)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Valid flush 1 registers del1.parquet.
                        c.flushInlinedDataWithSnapshots(dataFile.tableId, emptyList(), listOf(del1Frag), del1)
                    }

                    // Flush 2: inline-delete id = 2. Reusing active del1.parquet must reject; del2.parquet succeeds
                    // and supersedes/queues del1.parquet in ducklake_files_scheduled_for_deletion.
                    f.native("DELETE FROM lake.t_reuse WHERE id = 2")
                    val del2 = snap(f)
                    val del2Size = writeTaggedDelete(
                        f, dir.resolve("del2.parquet"), fullDataPath, mapOf(0L to del1, 1L to del2),
                    )
                    val del2Frag = DucklakeDeleteFragment(
                        dataFile.dataFileId, "del2.parquet", 2L, del2Size, 0L, 1L, "parquet", del1, del2,
                    )
                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                dataFile.tableId, emptyList(), listOf(del2Frag.copy(path = "del1.parquet")), del2,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_delete_file")
                        assertThat(c.currentSnapshotId).isEqualTo(del2)
                        assertThat(c.getInlinedDeletes(dataFile.tableId, del2)).containsKey(dataFile.dataFileId)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        c.flushInlinedDataWithSnapshots(dataFile.tableId, emptyList(), listOf(del2Frag), del2)
                        assertThat(scheduledPaths(c)).anyMatch { it.endsWith("del1.parquet") }
                    }

                    // Flush 3: inline-delete id = 3. del1.parquet is no longer in ducklake_delete_file, but is
                    // still pending in ducklake_files_scheduled_for_deletion; reusing it MUST reject!
                    f.native("DELETE FROM lake.t_reuse WHERE id = 3")
                    val del3 = snap(f)
                    val del3Size = writeTaggedDelete(
                        f, dir.resolve("del3.parquet"), fullDataPath, mapOf(0L to del1, 1L to del2, 2L to del3),
                    )
                    val del3Frag = DucklakeDeleteFragment(
                        dataFile.dataFileId, "del3.parquet", 3L, del3Size, 0L, 1L, "parquet", del1, del3,
                    )
                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                dataFile.tableId, emptyList(), listOf(del3Frag.copy(path = "del1.parquet")), del3,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_files_scheduled_for_deletion")
                        assertThat(c.currentSnapshotId).isEqualTo(del3)
                        assertThat(c.getInlinedDeletes(dataFile.tableId, del3)).containsKey(dataFile.dataFileId)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Fresh filename succeeds and preserves real-file current and historical scans.
                        c.flushInlinedDataWithSnapshots(dataFile.tableId, emptyList(), listOf(del3Frag), del3)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_reuse AT (VERSION => $del1) ORDER BY id"))
                        .containsExactly(listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_reuse AT (VERSION => $del2) ORDER BY id"))
                        .containsExactly(listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_reuse ORDER BY id"))
                        .containsExactly(listOf("4"))
                }
            }

        @Test
        fun omittedDisjointDeleteAndOverlappingPositionSetBothFailClosedPreservingState() =
            withDir("flush-union-") { _ ->
                fixture().use { f ->
                    // Fixture A: demonstrated omitted disjoint delete must reject (prevents row resurrection).
                    f.native(
                        "CREATE TABLE lake.t_disjoint(id INTEGER);" +
                            "INSERT INTO lake.t_disjoint VALUES (1), (2), (3), (4);" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_disjoint')",
                    )
                    val base = snap(f)
                    f.native(
                        "DELETE FROM lake.t_disjoint WHERE id = 1;" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_disjoint')",
                    )
                    val flushedDel1 = snap(f)
                    val del1Snap = flushedDel1 - 1
                    f.native("DELETE FROM lake.t_disjoint WHERE id = 3")
                    val del2Snap = snap(f)
                    val (df, dir) = f.reader().use { c ->
                        val table = c.getTable("main", "t_disjoint", del2Snap)!!
                        c.getDataFiles(table.tableId, del2Snap).single() to tableDir(c, table, del2Snap)
                    }
                    val fullDataPath = dir.resolve(df.path).toString()
                    val onlyPriorSize = writeTaggedDelete(
                        f, dir.resolve("only-prior.parquet"), fullDataPath, mapOf(0L to del1Snap),
                    )
                    val onlyPrior = DucklakeDeleteFragment(
                        df.dataFileId, "only-prior.parquet", 1L, onlyPriorSize, 0L, 0L, "parquet", del1Snap, del1Snap,
                    )
                    val onlyInlineSize = writeTaggedDelete(
                        f, dir.resolve("only-inline.parquet"), fullDataPath, mapOf(2L to del2Snap),
                    )
                    val onlyInline = DucklakeDeleteFragment(
                        df.dataFileId, "only-inline.parquet", 1L, onlyInlineSize, 0L, 1L, "parquet", del2Snap, del2Snap,
                    )
                    val mergedSize = writeTaggedDelete(
                        f, dir.resolve("merged-ok.parquet"), fullDataPath, mapOf(0L to del1Snap, 2L to del2Snap),
                    )
                    val mergedOk = DucklakeDeleteFragment(
                        df.dataFileId, "merged-ok.parquet", 2L, mergedSize, 0L, 1L, "parquet", del1Snap, del2Snap,
                    )
                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        val deletePathBefore = c.getDataFiles(df.tableId, del2Snap).single().deleteFilePath
                        for (bad in listOf(onlyPrior, onlyInline)) {
                            assertThatThrownBy {
                                c.flushInlinedDataWithSnapshots(df.tableId, emptyList(), listOf(bad), del2Snap)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining("deleteCount")
                            assertThat(c.currentSnapshotId).isEqualTo(del2Snap)
                            assertThat(c.getDataFiles(df.tableId, del2Snap).single().deleteFilePath)
                                .isEqualTo(deletePathBefore)
                            assertThat(c.getInlinedDeletes(df.tableId, del2Snap)[df.dataFileId])
                                .containsExactly(2L)
                            assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)
                        }
                        // Valid 2-position merge succeeds and preserves current and historical scans.
                        c.flushInlinedDataWithSnapshots(df.tableId, emptyList(), listOf(mergedOk), del2Snap)
                        assertThat(c.getInlinedDeletes(df.tableId, c.currentSnapshotId)).isEmpty()
                        assertThat(c.getLiveRowCount(df.tableId, c.currentSnapshotId)).isEqualTo(2L)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_disjoint AT (VERSION => $base) ORDER BY id"))
                        .containsExactly(listOf("1"), listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_disjoint AT (VERSION => $flushedDel1) ORDER BY id"))
                        .containsExactly(listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_disjoint ORDER BY id"))
                        .containsExactly(listOf("2"), listOf("4"))

                    // Fixture B: overlapping prior (4..15) + inlined (0..4) fails closed with
                    // DucklakeInvalidOperationException (not corruption) because metadata-only validation
                    // cannot distinguish overlap coalescing from an omitted deletion.
                    f.native(
                        "CREATE TABLE lake.t_overlap(id INTEGER);" +
                            "INSERT INTO lake.t_overlap SELECT * FROM range(20);" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_overlap')",
                    )
                    f.native("DELETE FROM lake.t_overlap WHERE id < 5")
                    val inlineSnap = snap(f)
                    val (ovFile, ovDir) = f.reader().use { c ->
                        val table = c.getTable("main", "t_overlap", inlineSnap)!!
                        c.getDataFiles(table.tableId, inlineSnap).single() to tableDir(c, table, inlineSnap)
                    }
                    val ovDataPath = ovDir.resolve(ovFile.path).toString()
                    val priorSnap = inlineSnap + 1
                    val priorPositions = (4L..15L).associateWith { priorSnap }
                    val priorSize = writeTaggedDelete(f, ovDir.resolve("ov-prior.parquet"), ovDataPath, priorPositions)
                    f.reader().use { c ->
                        c.commitDelete(
                            ovFile.tableId,
                            listOf(
                                DucklakeDeleteFragment(
                                    ovFile.dataFileId, "ov-prior.parquet", 12L, priorSize, 0L, 12L, "parquet",
                                    priorSnap, priorSnap,
                                ),
                            ),
                            inlineSnap,
                        )
                        // Metadata arithmetic reflects the disjointness contract (20 - 12 - 5 = 3 vs 4 scanned).
                        assertThat(c.getLiveRowCount(ovFile.tableId, priorSnap)).isEqualTo(3L)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_overlap ORDER BY id"))
                        .containsExactly(listOf("16"), listOf("17"), listOf("18"), listOf("19"))

                    val coalescedPositions = priorPositions + (0L..4L).associateWith { inlineSnap }
                    assertThat(coalescedPositions).hasSize(16)
                    val coalescedSize = writeTaggedDelete(
                        f, ovDir.resolve("ov-coalesced.parquet"), ovDataPath, coalescedPositions,
                    )
                    val coalescedFrag = DucklakeDeleteFragment(
                        ovFile.dataFileId, "ov-coalesced.parquet", 16L, coalescedSize, 0L, 4L, "parquet",
                        inlineSnap, priorSnap,
                    )
                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                ovFile.tableId, emptyList(), listOf(coalescedFrag), priorSnap,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("metadata-only validation")
                        assertThat(c.currentSnapshotId).isEqualTo(priorSnap)
                        assertThat(c.getDataFiles(ovFile.tableId, priorSnap).single().deleteFilePath)
                            .isEqualTo("ov-prior.parquet")
                        assertThat(c.getInlinedDeletes(ovFile.tableId, priorSnap)[ovFile.dataFileId]).hasSize(5)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)
                    }
                }
            }

        @Test
        fun backdatingAcrossEndedDeleteHistoryRejectsOnActiveFileAndAllowsNonOverlappingMerge() =
            withDir("flush-ended-del-") { _ ->
                fixture().use { f ->
                    // 1. Unsafe backdating: plain [s2, s4), inlined at s3, plain [s4, NULL) -> replacement [s3, s4]
                    // would overlap [s2, s4) at s3 and produce duplicate descriptors on historical reads.
                    f.native(
                        "CREATE TABLE lake.t_ended(id INTEGER);" +
                            "INSERT INTO lake.t_ended VALUES (1), (2), (3), (4);" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_ended')",
                    )
                    val s1 = snap(f)
                    val (df, dir) = f.reader().use { c ->
                        val table = c.getTable("main", "t_ended", s1)!!
                        c.getDataFiles(table.tableId, s1).single() to tableDir(c, table, s1)
                    }
                    val fullDataPath = dir.resolve(df.path).toString()
                    val plain1Size = writePlainDelete(f, dir.resolve("plain1.parquet"), fullDataPath, listOf(0L))
                    f.reader().use { c ->
                        c.commitDelete(
                            df.tableId,
                            listOf(DucklakeDeleteFragment(df.dataFileId, "plain1.parquet", 1L, plain1Size, 0L, 1L)),
                            s1,
                        )
                    }
                    val s2 = snap(f)
                    f.native("DELETE FROM lake.t_ended WHERE id = 2")
                    val s3 = snap(f)
                    val plain2Size = writePlainDelete(f, dir.resolve("plain2.parquet"), fullDataPath, listOf(0L, 2L))
                    f.reader().use { c ->
                        c.commitDelete(
                            df.tableId,
                            listOf(DucklakeDeleteFragment(df.dataFileId, "plain2.parquet", 2L, plain2Size, 0L, 1L)),
                            s3,
                        )
                    }
                    val s4 = snap(f)
                    val badRepSize = writeTaggedDelete(
                        f, dir.resolve("bad-backdate.parquet"), fullDataPath,
                        mapOf(0L to s2, 1L to s3, 2L to s4),
                    )
                    val badRep = DucklakeDeleteFragment(
                        df.dataFileId, "bad-backdate.parquet", 3L, badRepSize, 0L, 1L, "parquet", s3, s4,
                    )
                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(df.tableId, emptyList(), listOf(badRep), s4)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("overlaps ended delete-file history")
                        assertThat(c.currentSnapshotId).isEqualTo(s4)
                        assertThat(c.getInlinedDeletes(df.tableId, s4)[df.dataFileId]).containsExactly(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)
                        for (snapId in listOf(s1, s2, s3, s4)) {
                            assertThat(c.getDataFiles(df.tableId, snapId)).hasSize(1)
                        }
                    }
                    assertThat(f.native("SELECT id FROM lake.t_ended AT (VERSION => $s1) ORDER BY id"))
                        .containsExactly(listOf("1"), listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_ended AT (VERSION => $s2) ORDER BY id"))
                        .containsExactly(listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_ended AT (VERSION => $s3) ORDER BY id"))
                        .containsExactly(listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_ended AT (VERSION => $s4) ORDER BY id"))
                        .containsExactly(listOf("4"))

                    // 2. Safe non-overlapping ended history: plain [a2, a3), plain [a3, NULL), inlined at a4 ->
                    // replacement [a3, a4] begins where [a2, a3) ended, keeping <=1 descriptor at every snapshot.
                    f.native(
                        "CREATE TABLE lake.t_ended_ok(id INTEGER);" +
                            "INSERT INTO lake.t_ended_ok VALUES (1), (2), (3), (4);" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_ended_ok')",
                    )
                    val a1 = snap(f)
                    val (dfOk, dirOk) = f.reader().use { c ->
                        val table = c.getTable("main", "t_ended_ok", a1)!!
                        c.getDataFiles(table.tableId, a1).single() to tableDir(c, table, a1)
                    }
                    val okDataPath = dirOk.resolve(dfOk.path).toString()
                    val okP1Size = writePlainDelete(f, dirOk.resolve("ok-p1.parquet"), okDataPath, listOf(0L))
                    f.reader().use { c ->
                        c.commitDelete(
                            dfOk.tableId,
                            listOf(DucklakeDeleteFragment(dfOk.dataFileId, "ok-p1.parquet", 1L, okP1Size, 0L, 1L)),
                            a1,
                        )
                    }
                    val a2 = snap(f)
                    val okP2Size = writePlainDelete(f, dirOk.resolve("ok-p2.parquet"), okDataPath, listOf(0L, 1L))
                    f.reader().use { c ->
                        c.commitDelete(
                            dfOk.tableId,
                            listOf(DucklakeDeleteFragment(dfOk.dataFileId, "ok-p2.parquet", 2L, okP2Size, 0L, 1L)),
                            a2,
                        )
                    }
                    val a3 = snap(f)
                    f.native("DELETE FROM lake.t_ended_ok WHERE id = 3")
                    val a4 = snap(f)
                    val okRepSize = writeTaggedDelete(
                        f, dirOk.resolve("ok-rep.parquet"), okDataPath,
                        mapOf(0L to a3, 1L to a3, 2L to a4),
                    )
                    val okRep = DucklakeDeleteFragment(
                        dfOk.dataFileId, "ok-rep.parquet", 3L, okRepSize, 0L, 1L, "parquet", a3, a4,
                    )
                    f.reader().use { c ->
                        c.flushInlinedDataWithSnapshots(dfOk.tableId, emptyList(), listOf(okRep), a4)
                        assertThat(c.getInlinedDeletes(dfOk.tableId, c.currentSnapshotId)).isEmpty()
                        for (snapId in listOf(a1, a2, a3, a4, c.currentSnapshotId)) {
                            assertThat(c.getDataFiles(dfOk.tableId, snapId)).hasSize(1)
                        }
                    }
                    assertThat(f.native("SELECT id FROM lake.t_ended_ok AT (VERSION => $a1) ORDER BY id"))
                        .containsExactly(listOf("1"), listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_ended_ok AT (VERSION => $a2) ORDER BY id"))
                        .containsExactly(listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_ended_ok AT (VERSION => $a3) ORDER BY id"))
                        .containsExactly(listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_ended_ok AT (VERSION => $a4) ORDER BY id"))
                        .containsExactly(listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_ended_ok ORDER BY id"))
                        .containsExactly(listOf("4"))
                }
            }

        @Test
        fun truncateWithRetainedLedgerSupportsSafeRetiredFlushAndRejectsEndedDeleteOverlap() =
            withDir("flush-truncate-") { _ ->
                fixture().use { f ->
                    // 1. Safe TRUNCATE (no prior delete file): replacement must succeed, bound end_snapshot = s3,
                    // drain ledger, and preserve historical and current DuckDB scans.
                    f.native(
                        "CREATE TABLE lake.t_trunc_ok(id INTEGER);" +
                            "INSERT INTO lake.t_trunc_ok VALUES (1), (2), (3), (4);" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_trunc_ok')",
                    )
                    val s1 = snap(f)
                    f.native("DELETE FROM lake.t_trunc_ok WHERE id = 1")
                    val s2 = snap(f)
                    val (dfOk, dirOk) = f.reader().use { c ->
                        val table = c.getTable("main", "t_trunc_ok", s2)!!
                        c.getDataFiles(table.tableId, s2).single() to tableDir(c, table, s2)
                    }
                    f.reader().use { c -> c.truncateTable("main", "t_trunc_ok") }
                    val s3 = snap(f)
                    val repOkSize = writeTaggedDelete(
                        f, dirOk.resolve("trunc-ok-del.parquet"), dirOk.resolve(dfOk.path).toString(), mapOf(0L to s2),
                    )
                    val repOk = DucklakeDeleteFragment(
                        dfOk.dataFileId, "trunc-ok-del.parquet", 1L, repOkSize, 0L, 1L, "parquet", s2, s2,
                    )
                    f.reader().use { c ->
                        c.flushInlinedDataWithSnapshots(dfOk.tableId, emptyList(), listOf(repOk), s3)
                        assertThat(c.getInlinedDeletes(dfOk.tableId, c.currentSnapshotId)).isEmpty()
                        assertThat(c.getDataFiles(dfOk.tableId, s2).single().deleteFilePath)
                            .isEqualTo("trunc-ok-del.parquet")
                        assertThat(c.getDataFiles(dfOk.tableId, s3)).isEmpty()
                        assertThat(c.getLiveRowCount(dfOk.tableId, c.currentSnapshotId)).isZero()
                        // Replacement must be end-snapshotted at s3 so post-truncate incremental windows prune it.
                        assertThat(c.getDeletionsBetween(dfOk.tableId, s3, s3).filter { !it.fullFileDelete }).isEmpty()
                    }
                    assertThat(f.native("SELECT id FROM lake.t_trunc_ok AT (VERSION => $s1) ORDER BY id"))
                        .containsExactly(listOf("1"), listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_trunc_ok AT (VERSION => $s2) ORDER BY id"))
                        .containsExactly(listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_trunc_ok AT (VERSION => $s3) ORDER BY id")).isEmpty()
                    assertThat(f.native("SELECT id FROM lake.t_trunc_ok ORDER BY id")).isEmpty()

                    // 2. Unsafe TRUNCATE (prior plain delete at b2, inlined delete at b3, truncate at b4):
                    // replacement at [b3, b4) overlaps ended [b2, b4) and must reject atomically.
                    f.native(
                        "CREATE TABLE lake.t_trunc_bad(id INTEGER);" +
                            "INSERT INTO lake.t_trunc_bad VALUES (1), (2), (3), (4);" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_trunc_bad')",
                    )
                    val b1 = snap(f)
                    val (dfBad, dirBad) = f.reader().use { c ->
                        val table = c.getTable("main", "t_trunc_bad", b1)!!
                        c.getDataFiles(table.tableId, b1).single() to tableDir(c, table, b1)
                    }
                    val badDataPath = dirBad.resolve(dfBad.path).toString()
                    val plainSize = writePlainDelete(f, dirBad.resolve("trunc-plain.parquet"), badDataPath, listOf(0L))
                    f.reader().use { c ->
                        c.commitDelete(
                            dfBad.tableId,
                            listOf(
                                DucklakeDeleteFragment(dfBad.dataFileId, "trunc-plain.parquet", 1L, plainSize, 0L, 1L),
                            ),
                            b1,
                        )
                    }
                    val b2 = snap(f)
                    f.native("DELETE FROM lake.t_trunc_bad WHERE id = 2")
                    val b3 = snap(f)
                    f.reader().use { c -> c.truncateTable("main", "t_trunc_bad") }
                    val b4 = snap(f)
                    val badRepSize = writeTaggedDelete(
                        f, dirBad.resolve("trunc-bad-rep.parquet"), badDataPath, mapOf(1L to b3),
                    )
                    val badRep = DucklakeDeleteFragment(
                        dfBad.dataFileId, "trunc-bad-rep.parquet", 1L, badRepSize, 0L, 1L, "parquet", b3, b3,
                    )
                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(dfBad.tableId, emptyList(), listOf(badRep), b4)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("overlaps ended delete-file history")
                        assertThat(c.currentSnapshotId).isEqualTo(b4)
                        assertThat(c.getInlinedDeletes(dfBad.tableId, b4)[dfBad.dataFileId]).containsExactly(1L)
                        assertThat(c.getDataFiles(dfBad.tableId, b3)).hasSize(1)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_trunc_bad AT (VERSION => $b1) ORDER BY id"))
                        .containsExactly(listOf("1"), listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_trunc_bad AT (VERSION => $b2) ORDER BY id"))
                        .containsExactly(listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_trunc_bad AT (VERSION => $b3) ORDER BY id"))
                        .containsExactly(listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t_trunc_bad AT (VERSION => $b4) ORDER BY id")).isEmpty()
                }
            }
    }

    @Test
    fun concurrentDrainDuringValidationRetriesAndReportsStaleFlushConflictOnPostgres() =
        withDir("flush-drain-race-") { root ->
            val server = TestingDucklakePostgreSqlCatalogServer()
            val dataDir = root.resolve("pg-data").also { Files.createDirectories(it) }
            try {
                NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                    .withConnection { conn ->
                        conn.createStatement().use { st ->
                            st.execute("CREATE TABLE lake.t_data(id INTEGER); INSERT INTO lake.t_data VALUES (1), (2)")
                            st.execute(
                                "CREATE TABLE lake.t_del(id INTEGER); INSERT INTO lake.t_del VALUES (1), (2), (3);" +
                                    "CALL ducklake_flush_inlined_data('lake', table_name => 't_del');" +
                                    "DELETE FROM lake.t_del WHERE id = 1",
                            )
                        }
                    }
                val config = DucklakeCatalogConfig().apply {
                    catalogDatabaseUrl = server.getJdbcUrl()
                    catalogDatabaseUser = server.getUser()
                    catalogDatabasePassword = server.getPassword()
                    dataPath = dataDir.toAbsolutePath().toString()
                    maxCatalogConnections = 3
                }
                JdbcDucklakeCatalog(config).use { catalog ->
                    // 1. Concurrent native flush drains inlined rows while attempt 1 is parked under READ COMMITTED.
                    val snap1 = catalog.currentSnapshotId
                    val tData = catalog.getTable("main", "t_data", snap1)!!
                    val col = catalog.getTableColumns(tData.tableId, snap1).single()
                    val sv = catalog.getInlinedDataInfos(tData.tableId, snap1).single().schemaVersion
                    val rows = catalog.getInlinedChangesBetweenDecoded(
                        tData.tableId, sv, 0, snap1, listOf(col.columnId),
                    )
                    val outPath = dataDir.resolve("main/t_data/stale-data-flush.parquet").also {
                        Files.createDirectories(it.parent)
                    }
                    NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                        .withConnection { conn ->
                            conn.createStatement().use { st ->
                                val sql = rows.joinToString(" UNION ALL ") {
                                    "SELECT ${it.values.single()}::INTEGER AS id, " +
                                        "${it.rowId}::BIGINT AS _ducklake_internal_row_id, " +
                                        "${it.beginSnapshot}::BIGINT AS _ducklake_internal_snapshot_id"
                                }
                                st.execute(
                                    "COPY ($sql ORDER BY _ducklake_internal_row_id) TO '$outPath' (FORMAT PARQUET, " +
                                        "FIELD_IDS {id: ${col.columnId}, _ducklake_internal_row_id: 2147483540, " +
                                        "_ducklake_internal_snapshot_id: 2147483539})",
                                )
                            }
                        }
                    val dataFileOut = FlushedInlinedFile(
                        DucklakeWriteFragment(outPath.fileName.toString(), Files.size(outPath), 0L, 2L, emptyList()),
                        rows.minOf { it.beginSnapshot },
                        rows.maxOf { it.beginSnapshot },
                        rows.minOf { it.rowId },
                    )
                    val drainDataResult = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                        catalog,
                        Runnable {
                            NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                                .withConnection { conn ->
                                    conn.createStatement().use { st ->
                                        st.execute("CALL ducklake_flush_inlined_data('lake', table_name => 't_data')")
                                    }
                                }
                        },
                        Runnable {
                            catalog.flushInlinedDataWithSnapshots(
                                tData.tableId, listOf(dataFileOut), emptyList(), snap1,
                            )
                        },
                    )
                    assertThat(drainDataResult.loserAttemptCount).isEqualTo(2)
                    assertThat(drainDataResult.loserException)
                        .isInstanceOf(LogicalConflictException::class.java)
                        .hasMessageContaining("flushed")
                        .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
                    assertThat(catalog.getDataFiles(tData.tableId, catalog.currentSnapshotId)).hasSize(1)

                    // 2. Concurrent native flush drains inlined file deletes while attempt 1 is parked.
                    val snap2 = catalog.currentSnapshotId
                    val tDel = catalog.getTable("main", "t_del", snap2)!!
                    val targetDf = catalog.getDataFiles(tDel.tableId, snap2).single()
                    val delSnap = catalog.getInlinedFileDeletesBetween(tDel.tableId, 0, snap2).single().snapshotId
                    val delFrag = DucklakeDeleteFragment(
                        targetDf.dataFileId, "stale-del-flush.parquet", 1L, 64L, 0L, 1L, "parquet", delSnap, delSnap,
                    )
                    val drainDelResult = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                        catalog,
                        Runnable {
                            NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                                .withConnection { conn ->
                                    conn.createStatement().use { st ->
                                        st.execute("CALL ducklake_flush_inlined_data('lake', table_name => 't_del')")
                                    }
                                }
                        },
                        Runnable {
                            catalog.flushInlinedDataWithSnapshots(tDel.tableId, emptyList(), listOf(delFrag), snap2)
                        },
                    )
                    assertThat(drainDelResult.loserAttemptCount).isEqualTo(2)
                    assertThat(drainDelResult.loserException)
                        .isInstanceOf(LogicalConflictException::class.java)
                        .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
                    assertThat(catalog.getInlinedDeletes(tDel.tableId, catalog.currentSnapshotId)).isEmpty()

                    // 3. Concurrent unrelated commit while payload is genuinely invalid retries and still rejects
                    // with DucklakeInvalidOperationException (not misclassified as a conflict).
                    NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                        .withConnection { conn ->
                            conn.createStatement().use { st -> st.execute("INSERT INTO lake.t_data VALUES (99)") }
                        }
                    val snap3 = catalog.currentSnapshotId
                    val invalidResult = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                        catalog,
                        Runnable { catalog.createSchema("unrelated_for_invalid_flush") },
                        Runnable {
                            catalog.flushInlinedDataWithSnapshots(tData.tableId, emptyList(), emptyList(), snap3)
                        },
                    )
                    assertThat(invalidResult.loserAttemptCount).isEqualTo(2)
                    assertThat(invalidResult.loserException)
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("expected 1 output file")
                }
            } finally {
                server.close()
            }
        }
}
