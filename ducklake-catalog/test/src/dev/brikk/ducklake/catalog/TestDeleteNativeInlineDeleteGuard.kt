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
import java.util.concurrent.atomic.AtomicInteger

/**
 * DELETE and MERGE must fence newer native inlined file deletions on touched data files,
 * while preserving intentional prior ledger entries and disjoint files.
 */
internal class TestDeleteNativeInlineDeleteGuard {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun staleDeleteAndMergeRejectNewerNativeInlineDeleteOnSameFile(): Unit = fixture().use { f ->
            val plan = seed(f)
            // Native inline delete on fileA after plan.snapshot (baseline ledger {fileA=[row]}).
            f.native("DELETE FROM lake.t WHERE id = 2")
            f.reader().use { c ->
                val before = c.currentSnapshotId
                val ledgerBefore = c.getInlinedDeletes(plan.tableId, before)
                assertThat(ledgerBefore).containsKey(plan.fileA.dataFileId)
                val filesBefore = c.getDataFiles(plan.tableId, before)
                val statsBefore = c.getTableStats(plan.tableId)

                val staleDel = DucklakeDeleteFragment(plan.fileA.dataFileId, "stale-del.parquet", 1, 100, 0, 1)
                val mergeIns = DucklakeWriteFragment(
                    "merge-ins.parquet", 100L, 0L, 1L,
                    listOf(DucklakeFileColumnStats(plan.colId, 4L, 1L, 0L, "99", "99", false)),
                )

                assertThatThrownBy { c.commitDelete(plan.tableId, listOf(staleDel), plan.snapshot) }
                    .isInstanceOf(LogicalConflictException::class.java)
                    .hasMessageContaining(plan.fileA.dataFileId.toString())
                    .hasMessageContaining("inlined deletion")
                    .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })

                assertThatThrownBy { c.commitMerge(plan.tableId, listOf(staleDel), listOf(mergeIns), plan.snapshot) }
                    .isInstanceOf(LogicalConflictException::class.java)
                    .hasMessageContaining(plan.fileA.dataFileId.toString())
                    .hasMessageContaining("inlined deletion")
                    .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })

                assertThat(c.currentSnapshotId).isEqualTo(before)
                assertThat(c.getDataFiles(plan.tableId, before)).isEqualTo(filesBefore)
                assertThat(c.getTableStats(plan.tableId)).isEqualTo(statsBefore)
                assertThat(c.getInlinedDeletes(plan.tableId, before)).isEqualTo(ledgerBefore)
            }
            assertThat(f.native("SELECT id FROM lake.t ORDER BY id"))
                .containsExactly(listOf("1"), listOf("3"), listOf("4"), listOf("5"), listOf("6"))
        }

        @Test
        fun priorNativeInlineDeleteAtOrBeforeReadSnapshotRemainsAllowed(): Unit = fixture().use { f ->
            val plan = seed(f)
            f.native("DELETE FROM lake.t WHERE id = 2")
            val afterInline = f.reader().use { it.currentSnapshotId }
            f.reader().use { c ->
                val ledger = c.getInlinedDeletes(plan.tableId, afterInline)
                assertThat(ledger).containsKey(plan.fileA.dataFileId)
                val table = c.getTable("main", "t", afterInline)!!
                val schema = c.listSchemas(afterInline).single { it.schemaId == table.schemaId }
                val tableDir = Path.of(requireNotNull(c.getDataPath())).resolve(schema.path).resolve(table.path)
                val dataPathA = tableDir.resolve(plan.fileA.path).toString()
                val delPath = tableDir.resolve("after-prior-inline.parquet")
                val delSize = writePlainDeleteFile(f, delPath, dataPathA, listOf(0L))

                c.commitDelete(
                    plan.tableId,
                    listOf(DucklakeDeleteFragment(plan.fileA.dataFileId, "after-prior-inline.parquet", 1, delSize, 0, 1)),
                    afterInline,
                )
                assertThat(c.currentSnapshotId).isEqualTo(afterInline + 1)
                assertThat(c.getInlinedDeletes(plan.tableId, c.currentSnapshotId)).isEqualTo(ledger)
            }
            assertThat(f.native("SELECT id FROM lake.t ORDER BY id"))
                .containsExactly(listOf("3"), listOf("4"), listOf("5"), listOf("6"))
        }

        @Test
        fun newerNativeInlineDeleteOnDisjointFileDoesNotConflict(): Unit = fixture().use { f ->
            val plan = seed(f)
            // Native inline delete touches fileB (id = 5), while JVM deletes from fileA using older plan.snapshot.
            f.native("DELETE FROM lake.t WHERE id = 5")
            f.reader().use { c ->
                val before = c.currentSnapshotId
                val ledger = c.getInlinedDeletes(plan.tableId, before)
                assertThat(ledger).containsKey(plan.fileB.dataFileId).doesNotContainKey(plan.fileA.dataFileId)
                val table = c.getTable("main", "t", before)!!
                val schema = c.listSchemas(before).single { it.schemaId == table.schemaId }
                val tableDir = Path.of(requireNotNull(c.getDataPath())).resolve(schema.path).resolve(table.path)
                val dataPathA = tableDir.resolve(plan.fileA.path).toString()
                val delSize = writePlainDeleteFile(f, tableDir.resolve("disjoint-del-a.parquet"), dataPathA, listOf(0L))

                c.commitDelete(
                    plan.tableId,
                    listOf(DucklakeDeleteFragment(plan.fileA.dataFileId, "disjoint-del-a.parquet", 1, delSize, 0, 1)),
                    plan.snapshot,
                )
                assertThat(c.currentSnapshotId).isEqualTo(before + 1)
            }
            assertThat(f.native("SELECT id FROM lake.t ORDER BY id"))
                .containsExactly(listOf("2"), listOf("3"), listOf("4"), listOf("6"))
        }

        @Test
        fun malformedInlineDeleteLedgerRejectsDeleteFailClosed(): Unit = fixture().use { f ->
            val plan = seed(f)
            f.native("DELETE FROM lake.t WHERE id = 2")
            val deletedSnap = f.reader().use { it.currentSnapshotId }
            for ((column, invalid) in listOf(
                "begin_snapshot" to "NULL",
                "begin_snapshot" to "-1",
                "file_id" to "NULL",
                "file_id" to "-1",
            )) {
                f.metadata("UPDATE ducklake_inlined_delete_${plan.tableId} SET $column = $invalid")
                try {
                    f.reader().use { c ->
                        val before = c.currentSnapshotId
                        assertThatThrownBy {
                            c.commitDelete(
                                plan.tableId,
                                listOf(DucklakeDeleteFragment(plan.fileA.dataFileId, "bad-ledger.parquet", 1, 100, 0, 1)),
                                deletedSnap,
                            )
                        }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("inlined")
                        assertThat(c.currentSnapshotId).isEqualTo(before)
                    }
                } finally {
                    val restored = if (column == "file_id") plan.fileA.dataFileId else deletedSnap
                    f.metadata("UPDATE ducklake_inlined_delete_${plan.tableId} SET $column = $restored")
                }
            }
        }
    }

    @Test
    fun retryAttemptRechecksNewerNativeInlineDeleteBeforePublishing(): Unit = LegacyWriteFixture.Postgres().use { f ->
        val plan = seed(f)
        f.reader().use { c ->
            val attempts = AtomicInteger()
            val publications = AtomicInteger()
            c.beforeWriteTransactionAction = Runnable {
                if (attempts.incrementAndGet() == 2) {
                    f.native("DELETE FROM lake.t WHERE id = 2")
                }
            }
            c.beforeSnapshotInsertAction = Runnable {
                if (publications.getAndIncrement() == 0) {
                    throw TransactionConflictException("forced retry before publication", null)
                }
            }
            try {
                assertThatThrownBy {
                    c.commitDelete(
                        plan.tableId,
                        listOf(DucklakeDeleteFragment(plan.fileA.dataFileId, "retry-del.parquet", 1, 100, 0, 1)),
                        plan.snapshot,
                    )
                }
                    .isInstanceOf(LogicalConflictException::class.java)
                    .hasMessageContaining("inlined deletion")
                    .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
            } finally {
                c.beforeWriteTransactionAction = Runnable {}
                c.beforeSnapshotInsertAction = Runnable {}
            }
            assertThat(attempts.get()).isEqualTo(2)
            assertThat(publications.get()).isEqualTo(1)
            assertThat(c.getDataFiles(plan.tableId, c.currentSnapshotId).single { it.dataFileId == plan.fileA.dataFileId }
                .deleteFilePath).isNull()
        }
        assertThat(f.native("SELECT id FROM lake.t ORDER BY id"))
            .containsExactly(listOf("1"), listOf("3"), listOf("4"), listOf("5"), listOf("6"))
    }

    private data class Plan(
        val tableId: Long,
        val colId: Long,
        val fileA: DucklakeDataFile,
        val fileB: DucklakeDataFile,
        val snapshot: Long,
    )

    companion object {
        private fun seed(f: LegacyWriteFixture): Plan {
            f.native(
                "CALL lake.set_option('data_inlining_row_limit',0); " +
                    "CREATE TABLE lake.t(id INTEGER); " +
                    "INSERT INTO lake.t VALUES(1),(2),(3); " +
                    "INSERT INTO lake.t VALUES(4),(5),(6); " +
                    "CALL lake.set_option('data_inlining_row_limit',10)",
            )
            return f.reader().use { c ->
                val s = c.currentSnapshotId
                val tableId = c.getTable("main", "t", s)!!.tableId
                val colId = c.getTableColumns(tableId, s).single().columnId
                val files = c.getDataFiles(tableId, s).sortedBy { it.rowIdStart }
                assertThat(files).hasSize(2)
                Plan(tableId, colId, files[0], files[1], s)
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
    }
}
