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
import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidation.Companion.writeTaggedDelete
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

internal class TestFlushInlinedFollowupContract {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    abstract class Contract(protected val fixture: () -> LegacyWriteFixture) {
        @Test
        fun relativeSingleSegmentCollisionAcrossTableIdsSharingDirectoryRejectsBeforeMutation() =
            withDir("flush-shared-dir-") { root ->
                fixture().use { f ->
                    // 1. Create t_shared, flush a relative data file + attached delete file, then drop & recreate
                    //    t_shared so a new table_id shares the exact same canonical directory (main/t_shared/).
                    f.native("CREATE TABLE lake.t_shared(id INTEGER); INSERT INTO lake.t_shared VALUES (1), (2)")
                    f.native("DELETE FROM lake.t_shared WHERE id = 1")
                    val firstSnap = snap(f)
                    val firstPlan = capture(f, "t_shared")
                    val firstOut = materialize(f, root, "shared-v1", firstPlan)
                    val priorDataPath = firstOut.fragment.path
                    val priorDelPath = requireNotNull(firstOut.deleteFragment).path
                    f.reader().use { c ->
                        c.flushInlinedDataWithSnapshots(firstPlan.tableId, listOf(firstOut), emptyList(), firstSnap)
                    }
                    f.native("DROP TABLE lake.t_shared")
                    f.native("CREATE TABLE lake.t_shared(id INTEGER); INSERT INTO lake.t_shared VALUES (10), (20)")
                    f.native("DELETE FROM lake.t_shared WHERE id = 10")
                    val secondSnap = snap(f)
                    val secondPlan = capture(f, "t_shared")
                    assertThat(secondPlan.tableId).isNotEqualTo(firstPlan.tableId)
                    val secondOut = materialize(f, root, "shared-v2", secondPlan)
                    val secondDel = requireNotNull(secondOut.deleteFragment)

                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        // Reusing dropped table's single-segment relative data filename must reject atomically.
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                secondPlan.tableId,
                                listOf(secondOut.copy(fragment = secondOut.fragment.copy(path = priorDataPath))),
                                emptyList(),
                                secondSnap,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_data_file")
                        assertThat(c.currentSnapshotId).isEqualTo(secondSnap)
                        assertThat(c.getDataFiles(secondPlan.tableId, secondSnap)).isEmpty()
                        assertThat(c.countInlinedRows(secondPlan.tableId, secondPlan.schemaVersion, secondSnap))
                            .isEqualTo(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Reusing dropped table's single-segment relative delete filename must also reject atomically.
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                secondPlan.tableId,
                                listOf(secondOut.copy(deleteFragment = secondDel.copy(path = priorDelPath))),
                                emptyList(),
                                secondSnap,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_delete_file")
                        assertThat(c.currentSnapshotId).isEqualTo(secondSnap)
                        assertThat(c.getDataFiles(secondPlan.tableId, secondSnap)).isEmpty()
                        assertThat(c.countInlinedRows(secondPlan.tableId, secondPlan.schemaVersion, secondSnap))
                            .isEqualTo(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Valid control 1: fresh table-local filenames in the shared directory succeed.
                        c.flushInlinedDataWithSnapshots(secondPlan.tableId, listOf(secondOut), emptyList(), secondSnap)
                        assertThat(c.getDataFiles(secondPlan.tableId, c.currentSnapshotId)).hasSize(1)
                        assertThat(c.countInlinedRows(secondPlan.tableId, secondPlan.schemaVersion, c.currentSnapshotId))
                            .isZero()
                    }
                    assertThat(f.native("SELECT id FROM lake.t_shared ORDER BY id")).containsExactly(listOf("20"))

                    // Valid control 2: another table in a DIFFERENT directory may reuse the same relative filename.
                    f.native("CREATE TABLE lake.t_other_dir(id INTEGER); INSERT INTO lake.t_other_dir VALUES (7), (8)")
                    f.native("DELETE FROM lake.t_other_dir WHERE id = 7")
                    val otherSnap = snap(f)
                    val otherPlan = capture(f, "t_other_dir")
                    val otherOut = materialize(f, root, "shared-v1", otherPlan)
                    assertThat(otherOut.fragment.path).isEqualTo(priorDataPath)
                    assertThat(requireNotNull(otherOut.deleteFragment).path).isEqualTo(priorDelPath)
                    f.reader().use { c ->
                        c.flushInlinedDataWithSnapshots(otherPlan.tableId, listOf(otherOut), emptyList(), otherSnap)
                        assertThat(c.getDataFiles(otherPlan.tableId, c.currentSnapshotId)).hasSize(1)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_other_dir ORDER BY id")).containsExactly(listOf("8"))
                }
            }

        @Test
        fun duplicateActiveDeleteDescriptorsRejectAtomicallyBeforeDrainOrQueueMutation() =
            withDir("flush-dup-active-del-") { _ ->
                fixture().use { f ->
                    f.native(
                        "CREATE TABLE lake.t_dup_del(id INTEGER);" +
                            "INSERT INTO lake.t_dup_del VALUES (1), (2), (3), (4);" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_dup_del')",
                    )
                    f.native(
                        "DELETE FROM lake.t_dup_del WHERE id = 1;" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't_dup_del')",
                    )
                    val del1Snap = snap(f) - 1
                    f.native("DELETE FROM lake.t_dup_del WHERE id = 2")
                    val del2Snap = snap(f)
                    val (df, dir) = f.reader().use { c ->
                        val table = c.getTable("main", "t_dup_del", del2Snap)!!
                        c.getDataFiles(table.tableId, del2Snap).single() to tableDir(c, table, del2Snap)
                    }
                    val fullDataPath = dir.resolve(df.path).toString()
                    val repSize = writeTaggedDelete(
                        f, dir.resolve("dup-active-rep.parquet"), fullDataPath, mapOf(0L to del1Snap, 1L to del2Snap),
                    )
                    val rep = DucklakeDeleteFragment(
                        df.dataFileId, "dup-active-rep.parquet", 2L, repSize, 0L, 1L, "parquet", del1Snap, del2Snap,
                    )

                    // Inject duplicate active delete descriptors for df.dataFileId and verify fail-closed rejection.
                    for (dupId in 900_000L until 900_010L) {
                        f.metadata(
                            "INSERT INTO ducklake_delete_file " +
                                "(delete_file_id, table_id, begin_snapshot, end_snapshot, data_file_id, path, " +
                                "path_is_relative, format, delete_count, file_size_bytes, footer_size) " +
                                "VALUES ($dupId, ${df.tableId}, $del1Snap, NULL, ${df.dataFileId}, " +
                                "'corrupt-dup-$dupId.parquet', true, 'parquet', 1, 64, 0)",
                        )
                    }
                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(df.tableId, emptyList(), listOf(rep), del2Snap)
                        }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("Multiple active delete files")
                        assertThat(c.currentSnapshotId).isEqualTo(del2Snap)
                        assertThat(c.getInlinedDeletes(df.tableId, del2Snap)[df.dataFileId]).containsExactly(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)
                    }

                    // Removing the corrupt duplicates restores normal valid flush behavior.
                    f.metadata("DELETE FROM ducklake_delete_file WHERE delete_file_id >= 900000")
                    f.reader().use { c ->
                        c.flushInlinedDataWithSnapshots(df.tableId, emptyList(), listOf(rep), del2Snap)
                        assertThat(c.getInlinedDeletes(df.tableId, c.currentSnapshotId)).isEmpty()
                    }
                    assertThat(f.native("SELECT id FROM lake.t_dup_del ORDER BY id"))
                        .containsExactly(listOf("3"), listOf("4"))
                }
            }

        @Test
        fun crossSchemaUpdatesSharingRowIdStartFlushOneFilePerPhysicalTablePreservingHistory() =
            withDir("flush-shared-start-") { root ->
                fixture().use { f ->
                    // Native cross-schema UPDATEs produce two physical inline tables BOTH starting at row_id 0:
                    // sv0 row_ids = [0, 1, 0], sv1 row_ids = [0, 0].
                    f.native("CREATE TABLE lake.t_shared_start(id INTEGER, v VARCHAR)")
                    f.native("INSERT INTO lake.t_shared_start VALUES (1, 'a'), (2, 'x')")
                    val s1 = snap(f)
                    f.native("UPDATE lake.t_shared_start SET v = 'b' WHERE id = 1")
                    val s2 = snap(f)
                    f.native("ALTER TABLE lake.t_shared_start ADD COLUMN extra INTEGER")
                    f.native("UPDATE lake.t_shared_start SET v = 'c', extra = 10 WHERE id = 1")
                    val s4 = snap(f)
                    f.native("UPDATE lake.t_shared_start SET v = 'd', extra = 20 WHERE id = 1")
                    val s5 = snap(f)
                    val tableId = f.reader().use { it.getTable("main", "t_shared_start", s5)!!.tableId }

                    val plans = TestFlushInlinedDataValidation.captureAll(f, "t_shared_start")
                    assertThat(plans).hasSize(2)
                    assertThat(plans[0].rows.map { it.rowId }).containsExactlyInAnyOrder(0L, 1L, 0L)
                    assertThat(plans[1].rows.map { it.rowId }).containsExactlyInAnyOrder(0L, 0L)
                    val out0 = materialize(f, root, "shared-start-sv0", plans[0])
                    val out1 = materialize(f, root, "shared-start-sv1", plans[1])
                    assertThat(out0.rowIdStart).isEqualTo(0L)
                    assertThat(out1.rowIdStart).isEqualTo(0L)

                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        // Omitting one physical table must reject atomically.
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(tableId, listOf(out0), emptyList(), s5)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("expected 2 output file")
                        // Duplicating sv0's signature instead of covering sv1 must reject atomically.
                        val dupSv0 = out0.copy(
                            fragment = out0.fragment.copy(path = "dup-sv0.parquet"),
                            deleteFragment = requireNotNull(out0.deleteFragment).copy(path = "dup-sv0-del.parquet"),
                        )
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(tableId, listOf(out0, dupSv0), emptyList(), s5)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("recordCount")
                        assertThat(c.currentSnapshotId).isEqualTo(s5)
                        assertThat(c.getDataFiles(tableId, s5)).isEmpty()
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Valid flush of both physical tables (both rowIdStart=0) succeeds and drains both tables.
                        c.flushInlinedDataWithSnapshots(tableId, listOf(out0, out1), emptyList(), s5)
                        assertThat(c.getDataFiles(tableId, c.currentSnapshotId)).hasSize(2)
                        assertThat(c.countInlinedRows(tableId, plans[0].schemaVersion, c.currentSnapshotId)).isZero()
                        assertThat(c.countInlinedRows(tableId, plans[1].schemaVersion, c.currentSnapshotId)).isZero()
                    }
                    assertThat(f.native("SELECT id, v FROM lake.t_shared_start AT (VERSION => $s1) ORDER BY id"))
                        .containsExactly(listOf("1", "a"), listOf("2", "x"))
                    assertThat(f.native("SELECT id, v FROM lake.t_shared_start AT (VERSION => $s2) ORDER BY id"))
                        .containsExactly(listOf("1", "b"), listOf("2", "x"))
                    assertThat(f.native("SELECT id, v, extra FROM lake.t_shared_start AT (VERSION => $s4) ORDER BY id"))
                        .containsExactly(listOf("1", "c", "10"), listOf("2", "x", null))
                    assertThat(f.native("SELECT id, v, extra, rowid FROM lake.t_shared_start ORDER BY id"))
                        .containsExactly(listOf("1", "d", "20", "0"), listOf("2", "x", null, "1"))
                }
            }

        @Test
        fun separatorAliasesAndExternalAncestorSiblingCollisionsRejectAtomicallyPreservingValidOutputs() =
            withDir("flush-sep-ext-") { root ->
                fixture().use { f ->
                    // Part A: sibling table sharing canonical directory with sub//out.parquet and sub//del.parquet.
                    f.native("CREATE TABLE lake.t_sep(id INTEGER); INSERT INTO lake.t_sep VALUES (1), (2)")
                    f.native("DELETE FROM lake.t_sep WHERE id = 1")
                    val s1 = snap(f)
                    val p1 = capture(f, "t_sep")
                    val o1 = materialize(f, root, "sep-v1", p1)
                    f.reader().use { c ->
                        c.flushInlinedDataWithSnapshots(p1.tableId, listOf(o1), emptyList(), s1)
                    }
                    // Register separator-aliased sibling data & delete paths under the dropped table_id.
                    f.metadata(
                        "UPDATE ducklake_data_file SET path = 'sub//out.parquet' WHERE table_id = ${p1.tableId}",
                    )
                    f.metadata(
                        "UPDATE ducklake_delete_file SET path = 'sub//del.parquet' WHERE table_id = ${p1.tableId}",
                    )
                    f.native("DROP TABLE lake.t_sep")
                    f.native("CREATE TABLE lake.t_sep(id INTEGER); INSERT INTO lake.t_sep VALUES (10), (20)")
                    f.native("DELETE FROM lake.t_sep WHERE id = 10")
                    val s2 = snap(f)
                    val p2 = capture(f, "t_sep")
                    val subDir = java.nio.file.Files.createDirectories(p2.tableDir.resolve("sub"))
                    val o2 = materialize(f, root, "sub/fresh", p2)
                    val o2Del = requireNotNull(o2.deleteFragment)
                    assertThat(subDir).exists()

                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                p2.tableId,
                                listOf(o2.copy(fragment = o2.fragment.copy(path = "sub/out.parquet"))),
                                emptyList(),
                                s2,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_data_file")
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                p2.tableId,
                                listOf(o2.copy(deleteFragment = o2Del.copy(path = "sub/del.parquet"))),
                                emptyList(),
                                s2,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_delete_file")
                        assertThat(c.currentSnapshotId).isEqualTo(s2)
                        assertThat(c.getDataFiles(p2.tableId, s2)).isEmpty()
                        assertThat(c.countInlinedRows(p2.tableId, p2.schemaVersion, s2)).isEqualTo(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Valid fresh output in sub/ succeeds.
                        c.flushInlinedDataWithSnapshots(p2.tableId, listOf(o2), emptyList(), s2)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_sep ORDER BY id")).containsExactly(listOf("20"))

                    // Part B: sibling table at external root <root>/external/archive with relative p/out.parquet.
                    val extArchive = java.nio.file.Files.createDirectories(root.resolve("external/archive/p"))
                    val extRootStr = root.resolve("external/archive").toAbsolutePath().toString().replace("'", "''")
                    f.native("CREATE TABLE lake.t_ext_sib(id INTEGER); INSERT INTO lake.t_ext_sib VALUES (1)")
                    val sibSnap = snap(f)
                    val sibPlan = capture(f, "t_ext_sib")
                    val sibOut = materialize(f, root, "ext-sib-tmp", sibPlan)
                    f.reader().use { c ->
                        c.flushInlinedDataWithSnapshots(sibPlan.tableId, listOf(sibOut), emptyList(), sibSnap)
                    }
                    f.metadata(
                        "UPDATE ducklake_table SET path = '$extRootStr', path_is_relative = false " +
                            "WHERE table_id = ${sibPlan.tableId}",
                    )
                    f.metadata(
                        "UPDATE ducklake_data_file SET path = 'p/out.parquet', path_is_relative = true " +
                            "WHERE table_id = ${sibPlan.tableId}",
                    )

                    f.native("CREATE TABLE lake.t_ext_target(id INTEGER); INSERT INTO lake.t_ext_target VALUES (42)")
                    val targetSnap = snap(f)
                    val targetPlan = capture(f, "t_ext_target")
                    val freshAbsPath = extArchive.resolve("fresh.parquet")
                    val baseOut = materialize(f, root, "ext-target-src", targetPlan)
                    java.nio.file.Files.copy(targetPlan.tableDir.resolve(baseOut.fragment.path), freshAbsPath)
                    val collidingAbsPath = extArchive.resolve("out.parquet").toAbsolutePath().toString()
                    val collidingOut = baseOut.copy(
                        fragment = baseOut.fragment.copy(path = collidingAbsPath, pathIsRelative = false),
                    )
                    val freshOut = baseOut.copy(
                        fragment = baseOut.fragment.copy(
                            path = freshAbsPath.toAbsolutePath().toString(),
                            pathIsRelative = false,
                        ),
                    )

                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(targetPlan.tableId, listOf(collidingOut), emptyList(), targetSnap)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_data_file")
                        assertThat(c.currentSnapshotId).isEqualTo(targetSnap)
                        assertThat(c.getDataFiles(targetPlan.tableId, targetSnap)).isEmpty()
                        assertThat(c.countInlinedRows(targetPlan.tableId, targetPlan.schemaVersion, targetSnap))
                            .isEqualTo(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Fresh absolute path under /external/archive/p/ succeeds and reads cleanly.
                        c.flushInlinedDataWithSnapshots(targetPlan.tableId, listOf(freshOut), emptyList(), targetSnap)
                        assertThat(c.getDataFiles(targetPlan.tableId, c.currentSnapshotId)).hasSize(1)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_ext_target ORDER BY id")).containsExactly(listOf("42"))
                }
            }

        @Test
        fun siblingRelativeParentTraversalDataAndDeleteRejectAtomicallyBeforeMutation() =
            withDir("flush-parent-trav-") { root ->
                fixture().use { f ->
                    // Sibling table t_trav_a registers relative '../t_trav_b/out.parquet' (data) and
                    // '../t_trav_b/del.parquet' (delete), which resolve into t_trav_b's directory.
                    f.native("CREATE TABLE lake.t_trav_a(id INTEGER); INSERT INTO lake.t_trav_a VALUES (1), (2)")
                    f.native("DELETE FROM lake.t_trav_a WHERE id = 1")
                    val sa = snap(f)
                    val pa = capture(f, "t_trav_a")
                    val oa = materialize(f, root, "trav-a", pa)
                    f.reader().use { c ->
                        c.flushInlinedDataWithSnapshots(pa.tableId, listOf(oa), emptyList(), sa)
                    }
                    f.metadata(
                        "UPDATE ducklake_data_file SET path = '../t_trav_b/out.parquet', path_is_relative = true " +
                            "WHERE table_id = ${pa.tableId}",
                    )
                    f.metadata(
                        "UPDATE ducklake_delete_file SET path = '../t_trav_b/del.parquet', path_is_relative = true " +
                            "WHERE table_id = ${pa.tableId}",
                    )

                    f.native("CREATE TABLE lake.t_trav_b(id INTEGER); INSERT INTO lake.t_trav_b VALUES (10), (20)")
                    f.native("DELETE FROM lake.t_trav_b WHERE id = 10")
                    val sb = snap(f)
                    val pb = capture(f, "t_trav_b")
                    val ob = materialize(f, root, "trav-b-fresh", pb)
                    val obDel = requireNotNull(ob.deleteFragment)
                    val absOutPath = pb.tableDir.resolve("out.parquet").toAbsolutePath().toString()

                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        for (badData in listOf(
                            ob.copy(fragment = ob.fragment.copy(path = "out.parquet", pathIsRelative = true)),
                            ob.copy(fragment = ob.fragment.copy(path = absOutPath, pathIsRelative = false)),
                        )) {
                            assertThatThrownBy {
                                c.flushInlinedDataWithSnapshots(pb.tableId, listOf(badData), emptyList(), sb)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining("ducklake_data_file")
                        }
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                pb.tableId,
                                listOf(ob.copy(deleteFragment = obDel.copy(path = "del.parquet"))),
                                emptyList(),
                                sb,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_delete_file")
                        assertThat(c.currentSnapshotId).isEqualTo(sb)
                        assertThat(c.getDataFiles(pb.tableId, sb)).isEmpty()
                        assertThat(c.countInlinedRows(pb.tableId, pb.schemaVersion, sb)).isEqualTo(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Valid fresh flush on t_trav_b succeeds.
                        c.flushInlinedDataWithSnapshots(pb.tableId, listOf(ob), emptyList(), sb)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_trav_b ORDER BY id")).containsExactly(listOf("20"))
                }
            }

        @Test
        fun absoluteSchemaAboveDataPathLandingUnderRootRejectsBeforeMutationAndAllowsFreshOutput() =
            withDir("flush-above-root-") { root ->
                fixture().use { f ->
                    // Create sibling table in its own schema, then point that schema to data_path's parent
                    // (above data_path) and the sibling table to <data_path_name>/main/t_under_root/ so it lands
                    // on the exact same directory under data_path as t_under_root.
                    f.native("CREATE SCHEMA lake.above_sch")
                    f.native("CREATE TABLE lake.above_sch.t_sib(id INTEGER); INSERT INTO lake.above_sch.t_sib VALUES (1), (2)")
                    f.native("DELETE FROM lake.above_sch.t_sib WHERE id = 1")
                    val sibSnap = snap(f)
                    val (sibTableId, sibSchemaId, dataRoot) = f.reader().use { c ->
                        val tab = c.getTable("above_sch", "t_sib", sibSnap)!!
                        Triple(tab.tableId, tab.schemaId, java.nio.file.Path.of(requireNotNull(c.getDataPath())).normalize())
                    }
                    val sibDir = f.reader().use { c ->
                        val tab = c.getTable("above_sch", "t_sib", sibSnap)!!
                        tableDir(c, tab, sibSnap)
                    }
                    val sibSv = f.reader().use { it.getInlinedDataInfos(sibTableId, sibSnap).single().schemaVersion }
                    val sibCols = f.reader().use { it.getTableColumns(sibTableId, sibSnap) }
                    val sibRows = f.reader().use {
                        it.getInlinedChangesBetweenDecoded(sibTableId, sibSv, 0L, sibSnap, sibCols.map { col -> col.columnId })
                            .sortedWith(compareBy<DucklakeInlinedChangeRow> { r -> r.rowId }.thenBy { r -> r.beginSnapshot })
                    }
                    val sibPlan = TestFlushInlinedDataValidation.Companion.TablePlan(sibTableId, sibDir, sibCols, sibSnap, sibSv, sibRows)
                    val sibOut = materialize(f, root, "above-sib", sibPlan)
                    f.reader().use { c ->
                        c.flushInlinedDataWithSnapshots(sibTableId, listOf(sibOut), emptyList(), sibSnap)
                    }

                    val parentAboveRoot = dataRoot.parent.toString().replace("'", "''")
                    val rootDirName = dataRoot.fileName.toString().replace("'", "''")
                    f.metadata(
                        "UPDATE ducklake_schema SET path = '$parentAboveRoot', path_is_relative = false " +
                            "WHERE schema_id = $sibSchemaId",
                    )
                    f.metadata(
                        "UPDATE ducklake_table SET path = '$rootDirName/main/t_under_root/', path_is_relative = true " +
                            "WHERE table_id = $sibTableId",
                    )
                    f.metadata(
                        "UPDATE ducklake_data_file SET path = 'out.parquet', path_is_relative = true " +
                            "WHERE table_id = $sibTableId",
                    )
                    f.metadata(
                        "UPDATE ducklake_delete_file SET path = 'del.parquet', path_is_relative = true " +
                            "WHERE table_id = $sibTableId",
                    )

                    f.native("CREATE TABLE lake.t_under_root(id INTEGER); INSERT INTO lake.t_under_root VALUES (10), (20)")
                    f.native("DELETE FROM lake.t_under_root WHERE id = 10")
                    val targetSnap = snap(f)
                    val targetPlan = capture(f, "t_under_root")
                    val targetOut = materialize(f, root, "fresh-under-root", targetPlan)
                    val targetDel = requireNotNull(targetOut.deleteFragment)
                    val absOutPath = targetPlan.tableDir.resolve("out.parquet").toAbsolutePath().toString()

                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        for (badData in listOf(
                            targetOut.copy(fragment = targetOut.fragment.copy(path = "out.parquet", pathIsRelative = true)),
                            targetOut.copy(fragment = targetOut.fragment.copy(path = absOutPath, pathIsRelative = false)),
                        )) {
                            assertThatThrownBy {
                                c.flushInlinedDataWithSnapshots(targetPlan.tableId, listOf(badData), emptyList(), targetSnap)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining("ducklake_data_file")
                        }
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                targetPlan.tableId,
                                listOf(targetOut.copy(deleteFragment = targetDel.copy(path = "del.parquet"))),
                                emptyList(),
                                targetSnap,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_delete_file")
                        assertThat(c.currentSnapshotId).isEqualTo(targetSnap)
                        assertThat(c.getDataFiles(targetPlan.tableId, targetSnap)).isEmpty()
                        assertThat(c.countInlinedRows(targetPlan.tableId, targetPlan.schemaVersion, targetSnap))
                            .isEqualTo(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Valid fresh control succeeds.
                        c.flushInlinedDataWithSnapshots(targetPlan.tableId, listOf(targetOut), emptyList(), targetSnap)
                        assertThat(c.getDataFiles(targetPlan.tableId, c.currentSnapshotId)).hasSize(1)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_under_root ORDER BY id")).containsExactly(listOf("20"))
                }
            }

        @Test
        fun relativeQueuedEscapeReenterRejectsAtomicallyBeforeMutationAndAllowsUnrelatedPath() =
            withDir("flush-queue-esc-") { root ->
                fixture().use { f ->
                    f.native("CREATE TABLE lake.t_q_esc(id INTEGER); INSERT INTO lake.t_q_esc VALUES (10), (20)")
                    f.native("DELETE FROM lake.t_q_esc WHERE id = 10")
                    val snapId = snap(f)
                    val plan = capture(f, "t_q_esc")
                    val dataRoot = f.reader().use {
                        java.nio.file.Path.of(requireNotNull(it.getDataPath())).normalize()
                    }
                    val dataRootName = dataRoot.fileName.toString().replace("'", "''")
                    val rootDepth = dataRoot.nameCount
                    val rootWithoutLeadingSlash = dataRoot.toString().trimStart('/').replace("'", "''")
                    val excessUp = "../".repeat(rootDepth + 2)
                    f.metadata(
                        "INSERT INTO ducklake_files_scheduled_for_deletion " +
                            "(data_file_id, path, path_is_relative, schedule_start) VALUES " +
                            "(910001, '../$dataRootName/main/t_q_esc/out.parquet', true, CURRENT_TIMESTAMP), " +
                            "(910002, '../$dataRootName/main/t_q_esc/del.parquet', true, CURRENT_TIMESTAMP), " +
                            "(910003, '../unrelated_lake/main/t_q_esc/unrelated.parquet', true, CURRENT_TIMESTAMP), " +
                            "(910004, '$excessUp$rootWithoutLeadingSlash/main/t_q_esc/excess-out.parquet', true, CURRENT_TIMESTAMP), " +
                            "(910005, '${excessUp}unrelated_root/main/t_q_esc/unrelated.parquet', true, CURRENT_TIMESTAMP)",
                    )
                    val validOut = materialize(f, root, "unrelated", plan)
                    val validDel = requireNotNull(validOut.deleteFragment)
                    val absOutPath = plan.tableDir.resolve("out.parquet").toAbsolutePath().toString()
                    val absExcessOutPath = plan.tableDir.resolve("excess-out.parquet").toAbsolutePath().toString()

                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        for (bad in listOf(
                            validOut.copy(fragment = validOut.fragment.copy(path = "out.parquet", pathIsRelative = true)),
                            validOut.copy(fragment = validOut.fragment.copy(path = absOutPath, pathIsRelative = false)),
                            validOut.copy(fragment = validOut.fragment.copy(path = "excess-out.parquet", pathIsRelative = true)),
                            validOut.copy(fragment = validOut.fragment.copy(path = absExcessOutPath, pathIsRelative = false)),
                            validOut.copy(deleteFragment = validDel.copy(path = "del.parquet")),
                        )) {
                            assertThatThrownBy {
                                c.flushInlinedDataWithSnapshots(plan.tableId, listOf(bad), emptyList(), snapId)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining("scheduled for deletion (aliased)")
                        }
                        assertThat(c.currentSnapshotId).isEqualTo(snapId)
                        assertThat(c.getDataFiles(plan.tableId, snapId)).isEmpty()
                        assertThat(c.countInlinedRows(plan.tableId, plan.schemaVersion, snapId)).isEqualTo(1L)
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Valid control: unrelated.parquet does NOT collide with ../unrelated_lake/...
                        c.flushInlinedDataWithSnapshots(plan.tableId, listOf(validOut), emptyList(), snapId)
                        assertThat(c.getDataFiles(plan.tableId, c.currentSnapshotId)).hasSize(1)
                    }
                    assertThat(f.native("SELECT id FROM lake.t_q_esc ORDER BY id")).containsExactly(listOf("20"))
                }
            }
    }
}
