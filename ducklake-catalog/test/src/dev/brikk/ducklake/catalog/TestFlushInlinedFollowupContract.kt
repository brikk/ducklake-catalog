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
    }
}
