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

internal class TestFlushInlinedDataValidation {
    @Nested inner class Local : FullContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : FullContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : FullContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : FullContract({ LegacyWriteFixture.Postgres() })

    @Nested
    inner class MySql {
        @Test
        fun mysqlEnforcesInlineTableAndInlinedDeleteValidationEndToEnd() {
            LegacyWriteFixture.MySql().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER); INSERT INTO lake.t VALUES (1), (2)")
                val s1 = snap(f)
                val (tableId, sv, dir) = f.reader().use { c ->
                    val table = c.getTable("main", "t", s1)!!
                    val version = c.getInlinedDataInfos(table.tableId, s1).single().schemaVersion
                    Triple(table.tableId, version, tableDir(c, table, s1))
                }
                // Empty output rejects and preserves inlined rows on MySQL.
                f.reader().use { c ->
                    assertThatThrownBy {
                        c.flushInlinedDataWithSnapshots(tableId, emptyList(), emptyList(), s1)
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("expected 1 output file")
                    assertThat(c.currentSnapshotId).isEqualTo(s1)
                    assertThat(c.countInlinedRows(tableId, sv, s1)).isEqualTo(2L)
                }

                // Mark row 0 deleted in the MySQL inline table (at s1) to exercise deleted-row validation on MySQL.
                f.metadata("UPDATE ducklake_inlined_data_${tableId}_$sv SET end_snapshot = $s1 WHERE row_id = 0")
                val dataFrag = DucklakeWriteFragment("mysql-flushed.parquet", 128L, 0L, 2L, emptyList())
                val delFrag = DucklakeDeleteFragment(0L, "mysql-del.parquet", 1L, 64L, 0L, 1L, "parquet", s1, s1)
                f.reader().use { c ->
                    // Missing deleteFragment must reject.
                    assertThatThrownBy {
                        c.flushInlinedDataWithSnapshots(
                            tableId, listOf(FlushedInlinedFile(dataFrag, s1, s1, 0L)), emptyList(), s1,
                        )
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("missing deleteFragment")
                    // Valid flush with matching count, bounds, and deleteFragment succeeds on MySQL.
                    c.flushInlinedDataWithSnapshots(
                        tableId, listOf(FlushedInlinedFile(dataFrag, s1, s1, 0L, delFrag)), emptyList(), s1,
                    )
                    assertThat(c.countInlinedRows(tableId, sv, c.currentSnapshotId)).isZero()
                    assertThat(c.getDataFiles(tableId, c.currentSnapshotId)).hasSize(1)
                }

                // Seed an inlined delete on the flushed data file and verify delete-only flush validation on MySQL.
                val flushedSnap = snap(f)
                val dataFileId = f.reader().use { it.getDataFiles(tableId, flushedSnap).single().dataFileId }
                f.metadata(
                    "CREATE TABLE ducklake_inlined_delete_$tableId " +
                        "(file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)",
                )
                f.metadata("INSERT INTO ducklake_inlined_delete_$tableId VALUES ($dataFileId, 1, $flushedSnap)")
                val badRep = DucklakeDeleteFragment(
                    dataFileId, "mysql-rep-bad.parquet", 1L, 64L, 0L, 1L, "parquet", flushedSnap, flushedSnap,
                )
                val goodRep = DucklakeDeleteFragment(
                    dataFileId, "mysql-rep.parquet", 2L, 64L, 0L, 1L, "parquet", s1, flushedSnap,
                )
                f.reader().use { c ->
                    // Missing prior delete count (1 instead of 2) rejects on MySQL.
                    assertThatThrownBy {
                        c.flushInlinedDataWithSnapshots(tableId, emptyList(), listOf(badRep), flushedSnap)
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("deleteCount")
                    // Valid delete-only flush merges prior + inlined and drains ledger on MySQL.
                    c.flushInlinedDataWithSnapshots(tableId, emptyList(), listOf(goodRep), flushedSnap)
                    assertThat(c.getInlinedDeletes(tableId, c.currentSnapshotId)).isEmpty()
                    assertThat(c.getLiveRowCount(tableId, c.currentSnapshotId)).isZero()
                }
                assertThat(dir).exists()
            }
        }
    }

    abstract class FullContract(protected val fixture: () -> LegacyWriteFixture) {
        @Test
        fun emptyOutputAtCurrentSnapshotRejectsAndPreservesLiveInlinedRows() = withDir("flush-empty-live-") { _ ->
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER); INSERT INTO lake.t VALUES (1), (2)")
                val readSnap = snap(f)
                f.reader().use { c ->
                    val table = c.getTable("main", "t", readSnap)!!
                    val sv = c.getInlinedDataInfos(table.tableId, readSnap).single().schemaVersion
                    assertThatThrownBy {
                        c.flushInlinedDataWithSnapshots(table.tableId, emptyList(), emptyList(), readSnap)
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("expected 1 output file")
                    assertThat(c.currentSnapshotId).isEqualTo(readSnap)
                    assertThat(c.getDataFiles(table.tableId, readSnap)).isEmpty()
                    assertThat(c.countInlinedRows(table.tableId, sv, readSnap)).isEqualTo(2L)
                }
                assertThat(f.native("SELECT id, rowid FROM lake.t ORDER BY id"))
                    .containsExactly(listOf("1", "0"), listOf("2", "1"))
            }
        }

        @Test
        fun emptyOutputRejectsAllDeletedInlineTableAndValidFlushPreservesHistory() = withDir("flush-all-del-") { root ->
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER); INSERT INTO lake.t VALUES (1), (2)")
                val insertSnap = snap(f)
                f.native("DELETE FROM lake.t")
                val deleteSnap = snap(f)
                val plan = capture(f, "t")
                assertThat(plan.rows).hasSize(2)
                assertThat(plan.rows.all { it.endSnapshot == deleteSnap }).isTrue()

                f.reader().use { c ->
                    // Empty output must NOT physically delete historical already-deleted rows.
                    assertThatThrownBy {
                        c.flushInlinedDataWithSnapshots(plan.tableId, emptyList(), emptyList(), deleteSnap)
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("expected 1 output file")
                    assertThat(c.currentSnapshotId).isEqualTo(deleteSnap)
                }
                assertThat(f.native("SELECT id FROM lake.t AT (VERSION => $insertSnap) ORDER BY id"))
                    .containsExactly(listOf("1"), listOf("2"))

                val valid = materialize(f, root, "all-deleted", plan)
                f.reader().use { c ->
                    // Omitting deleteFragment would resurrect deleted rows and must be rejected.
                    assertThatThrownBy {
                        c.flushInlinedDataWithSnapshots(
                            plan.tableId,
                            listOf(valid.copy(deleteFragment = null)),
                            emptyList(),
                            deleteSnap,
                        )
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("missing deleteFragment")
                    assertThat(c.currentSnapshotId).isEqualTo(deleteSnap)

                    // Valid flush with matching deleteFragment drains the inline table and preserves time travel.
                    c.flushInlinedDataWithSnapshots(plan.tableId, listOf(valid), emptyList(), deleteSnap)
                    assertThat(c.getLiveRowCount(plan.tableId, c.currentSnapshotId)).isZero()
                }
                assertThat(f.native("SELECT id FROM lake.t ORDER BY id")).isEmpty()
                assertThat(f.native("SELECT id FROM lake.t AT (VERSION => $deleteSnap) ORDER BY id")).isEmpty()
                assertThat(f.native("SELECT id FROM lake.t AT (VERSION => $insertSnap) ORDER BY id"))
                    .containsExactly(listOf("1"), listOf("2"))
            }
        }

        @Test
        fun inconsistentRowIdentitySnapshotBoundsAndDeleteMetadataRejectWithoutMutation() =
            withDir("flush-bad-meta-") { root ->
                fixture().use { f ->
                    f.native("CREATE TABLE lake.t(id INTEGER)")
                    f.native("INSERT INTO lake.t VALUES (1), (2)")
                    val s1 = snap(f)
                    f.native("INSERT INTO lake.t VALUES (3)")
                    val s2 = snap(f)
                    f.native("DELETE FROM lake.t WHERE id = 2")
                    val s3 = snap(f)
                    val plan = capture(f, "t")
                    val valid = materialize(f, root, "valid", plan)
                    val validDel = requireNotNull(valid.deleteFragment)

                    f.reader().use { c ->
                        fun assertRejected(bad: FlushedInlinedFile, expectedMsg: String) {
                            assertThatThrownBy {
                                c.flushInlinedDataWithSnapshots(plan.tableId, listOf(bad), emptyList(), s3)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining(expectedMsg)
                            assertThat(c.currentSnapshotId).isEqualTo(s3)
                        }

                        // Live-only file (recordCount=2 instead of 3, no deleteFragment)
                        assertRejected(
                            valid.copy(fragment = valid.fragment.copy(recordCount = 2L), deleteFragment = null),
                            "recordCount",
                        )
                        // Wrong rowIdStart
                        assertRejected(valid.copy(rowIdStart = valid.rowIdStart + 1), "rowIdStart")
                        // Wrong beginSnapshot / partialMax
                        assertRejected(valid.copy(beginSnapshot = s2), "beginSnapshot")
                        assertRejected(valid.copy(partialMax = s1), "partialMax")
                        // Missing deleteFragment
                        assertRejected(valid.copy(deleteFragment = null), "missing deleteFragment")
                        // Wrong deleteCount / delete snapshot bounds
                        assertRejected(valid.copy(deleteFragment = validDel.copy(deleteCount = 2L)), "deleteCount")
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                plan.tableId,
                                listOf(valid.copy(deleteFragment = validDel.copy(embeddedSnapshotMin = s2))),
                                emptyList(),
                                s3,
                            )
                        }.isInstanceOf(IllegalArgumentException::class.java)
                            .hasMessageContaining("single-position")
                        assertThat(c.currentSnapshotId).isEqualTo(s3)
                        assertRejected(
                            valid.copy(
                                deleteFragment = validDel.copy(embeddedSnapshotMin = s2, embeddedSnapshotMax = s2),
                            ),
                            "embeddedSnapshotMin",
                        )

                        // Valid flush succeeds after all rejections.
                        c.flushInlinedDataWithSnapshots(plan.tableId, listOf(valid), emptyList(), s3)
                    }
                    assertThat(f.native("SELECT id, rowid FROM lake.t ORDER BY id"))
                        .containsExactly(listOf("1", "0"), listOf("3", "2"))
                    assertThat(f.native("SELECT id FROM lake.t AT (VERSION => $s1) ORDER BY id"))
                        .containsExactly(listOf("1"), listOf("2"))
                    assertThat(f.native("SELECT id FROM lake.t AT (VERSION => $s2) ORDER BY id"))
                        .containsExactly(listOf("1"), listOf("2"), listOf("3"))
                }
            }

        @Test
        fun inlinedUpdatesValidateVersionCountAndUnexpectedDeleteFragmentRejects() =
            withDir("flush-updates-") { root ->
                fixture().use { f ->
                    f.native("CREATE TABLE lake.t(id INTEGER, v VARCHAR)")
                    f.native("INSERT INTO lake.t VALUES (1, 'a'), (2, 'x')")
                    val s1 = snap(f)
                    // First verify unexpected deleteFragment on a delete-free table is rejected.
                    val cleanPlan = capture(f, "t")
                    val cleanFile = materialize(f, root, "clean", cleanPlan)
                    val bogusDel = DucklakeDeleteFragment(0L, "bogus.parquet", 1L, 10L, 0L, 1L, "parquet", s1, s1)
                    f.reader().use { c ->
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                cleanPlan.tableId,
                                listOf(cleanFile.copy(deleteFragment = bogusDel)),
                                emptyList(),
                                s1,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("unexpected deleteFragment")
                        assertThat(c.currentSnapshotId).isEqualTo(s1)
                    }

                    // Now update inlined rows: 2 distinct row_ids -> 4 row versions (2 deleted versions).
                    f.native("UPDATE lake.t SET v = 'b' WHERE id = 1")
                    val s2 = snap(f)
                    f.native("UPDATE lake.t SET v = 'c' WHERE id = 1")
                    val s3 = snap(f)
                    val updatedPlan = capture(f, "t")
                    assertThat(updatedPlan.rows).hasSize(4)
                    val updatedFile = materialize(f, root, "updated", updatedPlan)
                    f.reader().use { c ->
                        // Distinct-row count (2) instead of physical version count (4) must reject.
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                updatedPlan.tableId,
                                listOf(updatedFile.copy(fragment = updatedFile.fragment.copy(recordCount = 2L))),
                                emptyList(),
                                s3,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("recordCount")

                        c.flushInlinedDataWithSnapshots(updatedPlan.tableId, listOf(updatedFile), emptyList(), s3)
                    }
                    assertThat(f.native("SELECT id, v FROM lake.t AT (VERSION => $s1) ORDER BY id"))
                        .containsExactly(listOf("1", "a"), listOf("2", "x"))
                    assertThat(f.native("SELECT id, v FROM lake.t AT (VERSION => $s2) ORDER BY id"))
                        .containsExactly(listOf("1", "b"), listOf("2", "x"))
                    assertThat(f.native("SELECT id, v FROM lake.t ORDER BY id"))
                        .containsExactly(listOf("1", "c"), listOf("2", "x"))
                }
            }

        @Test
        fun deleteOnlyFlushPreservedWhenNoInlinedRowsExistAndRejectedWhenInlinedRowsExist() =
            withDir("flush-del-only-") { root ->
                fixture().use { f ->
                    f.native(
                        "CREATE TABLE lake.t(id INTEGER);" +
                            "INSERT INTO lake.t VALUES (1), (2), (3), (4);" +
                            "CALL ducklake_flush_inlined_data('lake', table_name => 't')",
                    )
                    val base = snap(f)
                    f.native("DELETE FROM lake.t WHERE id = 1")
                    val del1 = snap(f)
                    val (dataFile, dir) = f.reader().use { c ->
                        val table = c.getTable("main", "t", del1)!!
                        c.getDataFiles(table.tableId, del1).single() to tableDir(c, table, del1)
                    }
                    val fullDataPath = dir.resolve(dataFile.path).toString()
                    val del1Path = dir.resolve("del1.parquet")
                    val del1Size = writeTaggedDelete(f, del1Path, fullDataPath, mapOf(0L to del1))
                    val del1Frag = DucklakeDeleteFragment(
                        dataFile.dataFileId, "del1.parquet", 1L, del1Size, 0L, 1L, "parquet", del1, del1,
                    )

                    f.reader().use { c ->
                        // Wrong deleteCount (2 instead of 1) and wrong snapshot bound must reject.
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                dataFile.tableId, emptyList(), listOf(del1Frag.copy(deleteCount = 2L)), del1,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("deleteCount")
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                dataFile.tableId,
                                emptyList(),
                                listOf(del1Frag.copy(embeddedSnapshotMin = base, embeddedSnapshotMax = base)),
                                del1,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("embeddedSnapshotMin")

                        // Valid delete-only flush succeeds when no inlined data rows exist.
                        c.flushInlinedDataWithSnapshots(dataFile.tableId, emptyList(), listOf(del1Frag), del1)
                        assertThat(c.getInlinedDeletes(dataFile.tableId, c.currentSnapshotId)).isEmpty()
                    }

                    // Now create BOTH a second inlined file delete AND a new inlined data row.
                    f.native("DELETE FROM lake.t WHERE id = 2")
                    val del2 = snap(f)
                    f.native("INSERT INTO lake.t VALUES (5)")
                    val insSnap = snap(f)
                    val del2Path = dir.resolve("del2.parquet")
                    val del2Size = writeTaggedDelete(f, del2Path, fullDataPath, mapOf(0L to del1, 1L to del2))
                    val del2Frag = DucklakeDeleteFragment(
                        dataFile.dataFileId, "del2.parquet", 2L, del2Size, 0L, 1L, "parquet", del1, del2,
                    )

                    val plan = capture(f, "t")
                    val dataOut = materialize(f, root, "row5", plan)
                    f.reader().use { c ->
                        // Delete-only flush MUST reject when an inlined data row also exists!
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(dataFile.tableId, emptyList(), listOf(del2Frag), insSnap)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("expected 1 output file")
                        assertThat(c.currentSnapshotId).isEqualTo(insSnap)

                        // Incomplete merge dropping prior delete file (deleteCount=1 instead of 2) MUST reject!
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                dataFile.tableId,
                                listOf(dataOut),
                                listOf(del2Frag.copy(deleteCount = 1L, embeddedSnapshotMin = del2)),
                                insSnap,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("deleteCount")
                        assertThat(c.currentSnapshotId).isEqualTo(insSnap)

                        // Complete flush (data file + merged existing-file delete) succeeds.
                        c.flushInlinedDataWithSnapshots(dataFile.tableId, listOf(dataOut), listOf(del2Frag), insSnap)
                        assertThat(c.getInlinedDeletes(dataFile.tableId, c.currentSnapshotId)).isEmpty()
                    }
                    assertThat(f.native("SELECT id FROM lake.t AT (VERSION => $base) ORDER BY id"))
                        .containsExactly(listOf("1"), listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t AT (VERSION => $del1) ORDER BY id"))
                        .containsExactly(listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id FROM lake.t ORDER BY id"))
                        .containsExactly(listOf("3"), listOf("4"), listOf("5"))
                }
            }

        @Test
        fun multiSchemaVersionContractRequiresOneFilePerNonemptyPhysicalTableAndIgnoresEmptyTables() =
            withDir("flush-multi-sv-") { root ->
                fixture().use { f ->
                    f.native("CREATE TABLE lake.t(id INTEGER, old_val INTEGER)")
                    f.native("INSERT INTO lake.t VALUES (1, 10), (2, 20)")
                    val s0 = snap(f)
                    val tableId = f.reader().use { it.getTable("main", "t", s0)!!.tableId }
                    val oldValCol = f.reader().use { c ->
                        c.getTableColumns(tableId, s0).single { it.columnName == "old_val" }.columnId
                    }
                    f.reader().use { it.dropColumn(tableId, oldValCol) }
                    f.native("INSERT INTO lake.t VALUES (3), (4)")
                    val s1 = snap(f)
                    // Add a third column -> creates a 3rd physical inline table that stays EMPTY.
                    f.reader().use { it.addColumn(tableId, TableColumnSpec.leaf("extra", "int32", true)) }
                    val readSnap = snap(f)

                    val plans = captureAll(f, "t")
                    assertThat(plans).hasSize(2) // Only the 2 nonempty physical tables
                    val out0 = materialize(f, root, "sv0", plans[0])
                    val out1 = materialize(f, root, "sv1", plans[1])

                    f.reader().use { c ->
                        // Omitting one nonempty schema version must reject.
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(tableId, listOf(out0), emptyList(), readSnap)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("expected 2 output file")
                        // Combining both tables into one output file must reject.
                        val combined = out0.copy(
                            fragment = out0.fragment.copy(recordCount = 4L),
                            partialMax = out1.partialMax,
                        )
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(tableId, listOf(combined), emptyList(), readSnap)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("expected 2 output file")
                        // Extra output file for the empty 3rd physical inline table must reject.
                        val extra = out1.copy(
                            fragment = out1.fragment.copy(path = "extra.parquet", recordCount = 1L),
                            rowIdStart = out1.rowIdStart + 10L,
                        )
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(tableId, listOf(out0, out1, extra), emptyList(), readSnap)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("expected 2 output file")
                        assertThat(c.currentSnapshotId).isEqualTo(readSnap)

                        // Exact 2 outputs for the 2 nonempty physical tables succeed.
                        c.flushInlinedDataWithSnapshots(tableId, listOf(out0, out1), emptyList(), readSnap)
                    }
                    assertThat(f.native("SELECT old_val FROM lake.t AT (VERSION => $s0) ORDER BY id"))
                        .containsExactly(listOf("10"), listOf("20"))
                    assertThat(f.native("SELECT id FROM lake.t AT (VERSION => $s1) ORDER BY id"))
                        .containsExactly(listOf("1"), listOf("2"), listOf("3"), listOf("4"))
                    assertThat(f.native("SELECT id, rowid FROM lake.t ORDER BY id"))
                        .containsExactly(listOf("1", "0"), listOf("2", "1"), listOf("3", "2"), listOf("4", "3"))
                }
            }

        @Test
        fun multiSchemaRepeatedInlineUpdatesEvolutionAndInsertFlushesOneFilePerPhysicalTable() =
            withDir("flush-multi-upd-ev-") { root ->
                fixture().use { f ->
                    f.native("CREATE TABLE lake.t_upd_ev(id INTEGER, v VARCHAR)")
                    f.native("INSERT INTO lake.t_upd_ev VALUES (1, 'a'), (2, 'x')")
                    val s1 = snap(f)
                    f.native("UPDATE lake.t_upd_ev SET v = 'b' WHERE id = 1")
                    val s2 = snap(f)
                    f.native("UPDATE lake.t_upd_ev SET v = 'c' WHERE id = 1")
                    val s3 = snap(f)
                    f.native("ALTER TABLE lake.t_upd_ev ADD COLUMN extra INTEGER")
                    f.native("INSERT INTO lake.t_upd_ev VALUES (3, 'y', 100)")
                    val s4 = snap(f)
                    val tableId = f.reader().use { it.getTable("main", "t_upd_ev", s4)!!.tableId }

                    val plans = captureAll(f, "t_upd_ev")
                    assertThat(plans).hasSize(2)
                    assertThat(plans[0].rows).hasSize(4)
                    assertThat(plans[0].rows.minOf { it.rowId }).isEqualTo(0L)
                    assertThat(plans[1].rows).hasSize(1)
                    assertThat(plans[1].rows.minOf { it.rowId }).isEqualTo(2L)
                    val out0 = materialize(f, root, "sv0-upd", plans[0])
                    val out1 = materialize(f, root, "sv1-ins", plans[1])
                    // Physical recordCount (4) exceeds logical row-ID span (0..1), so 0 + 4 > 2.
                    assertThat(out0.rowIdStart + out0.fragment.recordCount).isGreaterThan(out1.rowIdStart)

                    f.reader().use { c ->
                        val queuedBefore = scheduledPaths(c)
                        // Combining both physical tables into one output must still reject.
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(tableId, listOf(out0), emptyList(), s4)
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("expected 2 output file")
                        // Duplicate rowIdStart must still reject.
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                tableId, listOf(out0, out1.copy(rowIdStart = out0.rowIdStart)), emptyList(), s4,
                            )
                        }.isInstanceOf(IllegalArgumentException::class.java)
                            .hasMessageContaining("row-id ranges overlap")
                        // Wrong rowIdStart on second table must reject against physical min(row_id).
                        assertThatThrownBy {
                            c.flushInlinedDataWithSnapshots(
                                tableId, listOf(out0, out1.copy(rowIdStart = 1L)), emptyList(), s4,
                            )
                        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("rowIdStart")
                        assertThat(c.currentSnapshotId).isEqualTo(s4)
                        assertThat(c.getDataFiles(tableId, s4)).isEmpty()
                        assertThat(scheduledPaths(c)).isEqualTo(queuedBefore)

                        // Valid flush of one output per physical inline table succeeds.
                        c.flushInlinedDataWithSnapshots(tableId, listOf(out0, out1), emptyList(), s4)
                        assertThat(c.getDataFiles(tableId, c.currentSnapshotId)).hasSize(2)
                        assertThat(c.countInlinedRows(tableId, plans[0].schemaVersion, c.currentSnapshotId)).isZero()
                        assertThat(c.countInlinedRows(tableId, plans[1].schemaVersion, c.currentSnapshotId)).isZero()
                    }
                    assertThat(f.native("SELECT id, v FROM lake.t_upd_ev AT (VERSION => $s1) ORDER BY id"))
                        .containsExactly(listOf("1", "a"), listOf("2", "x"))
                    assertThat(f.native("SELECT id, v FROM lake.t_upd_ev AT (VERSION => $s2) ORDER BY id"))
                        .containsExactly(listOf("1", "b"), listOf("2", "x"))
                    assertThat(f.native("SELECT id, v FROM lake.t_upd_ev AT (VERSION => $s3) ORDER BY id"))
                        .containsExactly(listOf("1", "c"), listOf("2", "x"))
                    assertThat(f.native("SELECT id, v, extra, rowid FROM lake.t_upd_ev ORDER BY id"))
                        .containsExactly(
                            listOf("1", "c", null, "0"),
                            listOf("2", "x", null, "1"),
                            listOf("3", "y", "100", "2"),
                        )
                }
            }

    }

    @Test
    fun retrySafetyRetriesUnrelatedCommitAndRejectsConflictingInlinedInsertOnRetry() =
        withDir("flush-retry-") { root ->
            val server = TestingDucklakePostgreSqlCatalogServer()
            val dataDir = root.resolve("pg-data").also { Files.createDirectories(it) }
            try {
                NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                    .withConnection { conn ->
                        conn.createStatement().use { st ->
                            st.execute("CREATE TABLE lake.t(id INTEGER)")
                            st.execute("INSERT INTO lake.t VALUES (1), (2)")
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
                    val readSnap = catalog.currentSnapshotId
                    val table = catalog.getTable("main", "t", readSnap)!!
                    val col = catalog.getTableColumns(table.tableId, readSnap).single()
                    val sv = catalog.getInlinedDataInfos(table.tableId, readSnap).single().schemaVersion
                    val rows = catalog.getInlinedChangesBetweenDecoded(
                        table.tableId, sv, 0, readSnap, listOf(col.columnId),
                    )
                    val outPath = dataDir.resolve("main/t/retry-flush.parquet").also {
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
                    val file = FlushedInlinedFile(
                        DucklakeWriteFragment(outPath.fileName.toString(), Files.size(outPath), 0L, 2L, emptyList()),
                        rows.minOf { it.beginSnapshot },
                        rows.maxOf { it.beginSnapshot },
                        rows.minOf { it.rowId },
                    )

                    // 1. Concurrent unrelated commit forces retry; flush re-validates and succeeds.
                    val retryResult = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                        catalog,
                        Runnable { catalog.createSchema("unrelated_schema") },
                        Runnable {
                            catalog.flushInlinedDataWithSnapshots(table.tableId, listOf(file), emptyList(), readSnap)
                        },
                    )
                    assertThat(retryResult.loserException).isNull()
                    assertThat(retryResult.loserAttemptCount).isEqualTo(2)
                    assertThat(catalog.countInlinedRows(table.tableId, sv, catalog.currentSnapshotId)).isZero()
                    assertThat(catalog.getDataFiles(table.tableId, catalog.currentSnapshotId)).hasSize(1)

                    // 2. Concurrent conflicting inlined insert while parked aborts non-retryably.
                    NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                        .withConnection { conn ->
                            conn.createStatement().use { st -> st.execute("INSERT INTO lake.t VALUES (3)") }
                        }
                    val snap2 = catalog.currentSnapshotId
                    val rows2 = catalog.getInlinedChangesBetweenDecoded(
                        table.tableId, sv, 0, snap2, listOf(col.columnId),
                    )
                    val outPath2 = dataDir.resolve("main/t/retry-flush-2.parquet")
                    NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                        .withConnection { conn ->
                            conn.createStatement().use { st ->
                                val sql = rows2.joinToString(" UNION ALL ") {
                                    "SELECT ${it.values.single()}::INTEGER AS id, " +
                                        "${it.rowId}::BIGINT AS _ducklake_internal_row_id, " +
                                        "${it.beginSnapshot}::BIGINT AS _ducklake_internal_snapshot_id"
                                }
                                st.execute(
                                    "COPY ($sql ORDER BY _ducklake_internal_row_id) TO '$outPath2' (FORMAT PARQUET, " +
                                        "FIELD_IDS {id: ${col.columnId}, _ducklake_internal_row_id: 2147483540, " +
                                        "_ducklake_internal_snapshot_id: 2147483539})",
                                )
                            }
                        }
                    val file2 = FlushedInlinedFile(
                        DucklakeWriteFragment(outPath2.fileName.toString(), Files.size(outPath2), 0L, 1L, emptyList()),
                        rows2.minOf { it.beginSnapshot },
                        rows2.maxOf { it.beginSnapshot },
                        rows2.minOf { it.rowId },
                    )
                    val conflictResult = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                        catalog,
                        Runnable {
                            NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                                .withConnection { conn ->
                                    conn.createStatement().use { st -> st.execute("INSERT INTO lake.t VALUES (4)") }
                                }
                        },
                        Runnable {
                            catalog.flushInlinedDataWithSnapshots(table.tableId, listOf(file2), emptyList(), snap2)
                        },
                    )
                    assertThat(conflictResult.loserException)
                        .isInstanceOf(LogicalConflictException::class.java)
                        .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
                    assertThat(catalog.countInlinedRows(table.tableId, sv, catalog.currentSnapshotId)).isEqualTo(2L)
                }
            } finally {
                server.close()
            }
        }


    companion object {
        internal data class TablePlan(
            val tableId: Long,
            val tableDir: Path,
            val columns: List<DucklakeColumn>,
            val snapshot: Long,
            val schemaVersion: Long,
            val rows: List<DucklakeInlinedChangeRow>,
        )

        internal fun tableDir(c: JdbcDucklakeCatalog, table: DucklakeTable, snapshot: Long): Path {
            val schema = c.listSchemas(snapshot).single { it.schemaId == table.schemaId }
            return Files.createDirectories(
                Path.of(requireNotNull(c.getDataPath())).resolve(schema.path).resolve(table.path),
            )
        }

        internal fun snap(f: LegacyWriteFixture): Long = f.reader().use { it.currentSnapshotId }

        internal fun capture(f: LegacyWriteFixture, tableName: String): TablePlan = captureAll(f, tableName).single()

        internal fun captureAll(f: LegacyWriteFixture, tableName: String): List<TablePlan> =
            f.reader().use { c ->
                val snapshot = c.currentSnapshotId
                val table = c.getTable("main", tableName, snapshot)!!
                val dir = tableDir(c, table, snapshot)
                c.getInlinedDataInfos(table.tableId, snapshot).sortedBy { it.schemaVersion }.mapNotNull { info ->
                    val schemaSnap = c.resolveSchemaVersionSnapshot(table.tableId, info.schemaVersion, snapshot)!!
                    val cols = c.getTableColumns(table.tableId, schemaSnap)
                    val rows = c.getInlinedChangesBetweenDecoded(
                        table.tableId, info.schemaVersion, 0L, snapshot, cols.map { it.columnId },
                    ).sortedWith(compareBy<DucklakeInlinedChangeRow> { it.rowId }.thenBy { it.beginSnapshot })
                    if (rows.isEmpty()) null else TablePlan(table.tableId, dir, cols, snapshot, info.schemaVersion, rows)
                }
            }

        internal fun materialize(
            f: LegacyWriteFixture,
            @Suppress("UNUSED_PARAMETER") root: Path,
            stem: String,
            plan: TablePlan,
        ): FlushedInlinedFile {
            val dataFileName = "$stem.parquet"
            val dataPath = plan.tableDir.resolve(dataFileName)
            val selectCols = plan.rows.joinToString(" UNION ALL ") { row ->
                val dataExprs = plan.columns.mapIndexed { idx, col ->
                    val value = row.values[idx]
                    val sqlLit = when {
                        value == null -> "NULL"
                        col.columnType.equals("varchar", ignoreCase = true) ->
                            "'${value.toString().replace("'", "''")}'"
                        else -> value.toString()
                    }
                    val duckType = if (col.columnType.equals("varchar", ignoreCase = true)) "VARCHAR" else "INTEGER"
                    "$sqlLit::$duckType AS \"${col.columnName}\""
                }
                "SELECT ${(dataExprs + listOf(
                    "${row.rowId}::BIGINT AS _ducklake_internal_row_id",
                    "${row.beginSnapshot}::BIGINT AS _ducklake_internal_snapshot_id",
                )).joinToString(", ")}"
            }
            val fieldIds = (plan.columns.map { "\"${it.columnName}\": ${it.columnId}" } + listOf(
                "_ducklake_internal_row_id: 2147483540",
                "_ducklake_internal_snapshot_id: 2147483539",
            )).joinToString(", ")
            f.native(
                "COPY ($selectCols ORDER BY _ducklake_internal_row_id, _ducklake_internal_snapshot_id) " +
                    "TO '$dataPath' (FORMAT PARQUET, FIELD_IDS {$fieldIds})",
            )
            val fragment = DucklakeWriteFragment(
                path = dataFileName,
                pathIsRelative = true,
                fileFormat = "parquet",
                fileSizeBytes = Files.size(dataPath),
                footerSize = 0L,
                recordCount = plan.rows.size.toLong(),
                columnStats = emptyList(),
                partitionValues = emptyMap(),
                partitionId = null,
                nameMap = null,
            )
            val deletedPositions = plan.rows.mapIndexedNotNull { idx, row ->
                row.endSnapshot?.let { idx.toLong() to it }
            }.toMap()
            val deleteFragment = if (deletedPositions.isEmpty()) {
                null
            } else {
                val delFileName = "$stem-deletes.parquet"
                val delPath = plan.tableDir.resolve(delFileName)
                val delSize = writeTaggedDelete(f, delPath, dataPath.toString(), deletedPositions)
                DucklakeDeleteFragment(
                    0L,
                    delFileName,
                    deletedPositions.size.toLong(),
                    delSize,
                    0L,
                    deletedPositions.size.toLong(),
                    "parquet",
                    deletedPositions.values.min(),
                    deletedPositions.values.max(),
                )
            }
            return FlushedInlinedFile(
                fragment = fragment,
                beginSnapshot = plan.rows.minOf { it.beginSnapshot },
                partialMax = plan.rows.maxOf { it.beginSnapshot },
                rowIdStart = plan.rows.minOf { it.rowId },
                deleteFragment = deleteFragment,
            )
        }

        internal fun writePlainDelete(
            f: LegacyWriteFixture,
            deletePath: Path,
            dataFilePath: String,
            positions: List<Long>,
        ): Long {
            val escaped = dataFilePath.replace("'", "''")
            val values = positions.sorted().joinToString(" UNION ALL ") { pos ->
                "SELECT '$escaped'::VARCHAR AS file_path, $pos::BIGINT AS pos"
            }
            f.native(
                "COPY ($values ORDER BY pos) TO '$deletePath' (FORMAT PARQUET, " +
                    "FIELD_IDS {file_path: 2147483546, pos: 2147483545})",
            )
            return Files.size(deletePath)
        }

        internal fun scheduledPaths(c: JdbcDucklakeCatalog): List<String> =
            c.listScheduledFileBatch(Instant.now().plusSeconds(3600), 100).map { it.path }.sorted()

        internal fun writeTaggedDelete(
            f: LegacyWriteFixture,
            deletePath: Path,
            dataFilePath: String,
            posToSnapshot: Map<Long, Long>,
        ): Long {
            val escaped = dataFilePath.replace("'", "''")
            val values = posToSnapshot.toSortedMap().entries.joinToString(" UNION ALL ") { (pos, snap) ->
                "SELECT '$escaped'::VARCHAR AS file_path, $pos::BIGINT AS pos, " +
                    "$snap::BIGINT AS _ducklake_internal_snapshot_id"
            }
            f.native(
                "COPY ($values ORDER BY pos) TO '$deletePath' (FORMAT PARQUET, " +
                    "FIELD_IDS {file_path: 2147483546, pos: 2147483545, _ducklake_internal_snapshot_id: 2147483539})",
            )
            return Files.size(deletePath)
        }

        internal fun withDir(prefix: String, block: (Path) -> Unit) {
            val root = Files.createTempDirectory(
                Path.of(System.getProperty("ducklake.testing.tmpdir", "/tmp/opencode")),
                prefix,
            )
            try {
                block(root)
            } finally {
                Files.walk(root).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }
}
