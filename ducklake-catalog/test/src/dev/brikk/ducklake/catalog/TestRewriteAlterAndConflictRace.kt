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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SNAPSHOT_CHANGES
import dev.brikk.ducklake.catalog.testing.CatalogTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic catalog tests for the rewrite stale-read conflict race:
 * - [DucklakeCatalog.rewriteDataFiles] and [DucklakeCatalog.rewriteDataFilesPartial] must run
 *   [ConflictMatrix] over `(readSnapshotId, currentSnapshotId]` on every attempt (including
 *   attempt 1), and [ConflictMatrix.checkCompaction] must reject intervening `altered_table`.
 * - Covers the real-Parquet `FLOAT -> DOUBLE` widen-after-read race, exact no-mutation /
 *   no-output-registration guarantees, valid no-alter & post-alter controls, unrelated commits
 *   (first-attempt and parked-retry), concurrent alter while parked, and other conflict matrix
 *   entries (`dropped_table`, `deleted_from_table`, `rewrite_delete`, `merge_adjacent`, unknown).
 */
internal class TestRewriteAlterAndConflictRace {
    @Nested inner class Local : RealFileContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class Postgres : RealFileContract({ LegacyWriteFixture.Postgres() })

    abstract class RealFileContract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun ordinaryRewriteAfterFloatToDoubleAlterConflictsWithoutMutation(@TempDir root: Path) {
            verifyFloatToDoubleAlterRace(root, partial = false)
        }

        @Test
        fun partialRewriteAfterFloatToDoubleAlterConflictsWithoutMutation(@TempDir root: Path) {
            verifyFloatToDoubleAlterRace(root, partial = true)
        }

        @Test
        fun ordinaryRewriteValidNoAlterControlSucceeds(@TempDir root: Path) {
            verifyNoAlterControl(root, partial = false)
        }

        @Test
        fun partialRewriteValidNoAlterControlSucceeds(@TempDir root: Path) {
            verifyNoAlterControl(root, partial = true)
        }

        private fun verifyFloatToDoubleAlterRace(root: Path, partial: Boolean): Unit = fixture().use { f ->
            val plan = prepareFloatTableAndPlan(f, root, "stale-float.parquet")

            // Intervening FLOAT -> DOUBLE alter commits AFTER source read, BEFORE rewrite begins.
            val afterAlter = f.reader().use { c ->
                c.setColumnType(plan.tableId, plan.columnId, "float64")
                c.currentSnapshotId
            }
            assertThat(afterAlter).isGreaterThan(plan.readSnapshot)

            f.reader().use { c ->
                val filesBefore = c.getDataFiles(plan.tableId, afterAlter)
                val statsBefore = c.getTableStats(plan.tableId)
                val colStatsBefore = c.getColumnStats(plan.tableId, afterAlter)
                val scheduledBefore = c.listScheduledFileBatch(FUTURE, 100)
                val attempts = AtomicInteger()
                c.beforeWriteTransactionAction = Runnable { attempts.incrementAndGet() }
                try {
                    assertThatThrownBy {
                        if (partial) {
                            c.rewriteDataFilesPartial(
                                plan.tableId,
                                plan.sourceIds,
                                listOf(PartialMergedFile(plan.output, plan.minBegin, plan.maxBegin)),
                                plan.readSnapshot,
                            )
                        } else {
                            c.rewriteDataFiles(plan.tableId, plan.sourceIds, listOf(plan.output), plan.readSnapshot)
                        }
                    }
                        .isInstanceOf(LogicalConflictException::class.java)
                        .hasMessageContaining("compact table")
                        .hasMessageContaining("id=${plan.tableId}")
                        .hasMessageContaining("altered it")
                        .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
                } finally {
                    c.beforeWriteTransactionAction = Runnable {}
                }

                assertThat(attempts.get()).`as`("fails on first attempt without burning retries").isEqualTo(1)
                assertThat(c.currentSnapshotId).isEqualTo(afterAlter)
                assertThat(c.getDataFiles(plan.tableId, afterAlter)).isEqualTo(filesBefore)
                assertThat(c.getDataFiles(plan.tableId, afterAlter).map { it.path }).doesNotContain(plan.output.path)
                assertThat(c.getTableStats(plan.tableId)).isEqualTo(statsBefore)
                assertThat(c.getColumnStats(plan.tableId, afterAlter)).isEqualTo(colStatsBefore)
                assertThat(c.listScheduledFileBatch(FUTURE, 100)).isEqualTo(scheduledBefore)
            }

            // Native DuckDB still reads all rows cleanly as DOUBLE with original rowids and history intact.
            assertThat(f.native("SELECT rowid, x FROM lake.t ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))
            assertThat(f.native("SELECT rowid, x FROM lake.t AT (VERSION => ${plan.readSnapshot}) ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))

            // Control: re-planning AFTER the alter with DOUBLE-typed output at afterAlter succeeds cleanly.
            val freshOutput = materializeOutput(f, root.resolve("fresh-double.parquet"), plan.columnId, plan.sources)
            f.reader().use { c ->
                if (partial) {
                    c.rewriteDataFilesPartial(
                        plan.tableId,
                        plan.sourceIds,
                        listOf(PartialMergedFile(freshOutput, plan.minBegin, plan.maxBegin)),
                        afterAlter,
                    )
                } else {
                    c.rewriteDataFiles(plan.tableId, plan.sourceIds, listOf(freshOutput), afterAlter)
                }
                assertThat(c.currentSnapshotId).isEqualTo(afterAlter + 1)
                assertThat(c.getDataFiles(plan.tableId, c.currentSnapshotId).map { it.path })
                    .containsExactly(freshOutput.path)
            }
            assertThat(f.native("SELECT rowid, x FROM lake.t ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))
            assertThat(f.native("SELECT rowid, x FROM lake.t AT (VERSION => ${plan.readSnapshot}) ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))
        }

        private fun verifyNoAlterControl(root: Path, partial: Boolean): Unit = fixture().use { f ->
            val plan = prepareFloatTableAndPlan(f, root, "valid-float.parquet")
            f.reader().use { c ->
                if (partial) {
                    c.rewriteDataFilesPartial(
                        plan.tableId,
                        plan.sourceIds,
                        listOf(PartialMergedFile(plan.output, plan.minBegin, plan.maxBegin)),
                        plan.readSnapshot,
                    )
                } else {
                    c.rewriteDataFiles(plan.tableId, plan.sourceIds, listOf(plan.output), plan.readSnapshot)
                }
                assertThat(c.currentSnapshotId).isEqualTo(plan.readSnapshot + 1)
                assertThat(c.getDataFiles(plan.tableId, c.currentSnapshotId).map { it.path })
                    .containsExactly(plan.output.path)
            }
            assertThat(f.native("SELECT rowid, x FROM lake.t ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))
            assertThat(f.native("SELECT rowid, x FROM lake.t AT (VERSION => ${plan.readSnapshot}) ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))
        }
    }

    @Test
    fun unrelatedCommitsBeforeStartAndWhileParkedPreserveCompactionAndRetries() = withPostgresCatalog("unrelated") { ctx ->
        for (partial in listOf(false, true)) {
            val tag = if (partial) "partial" else "ordinary"
            val target = ctx.createFloatTable("rw_unrelated_$tag")
            val other = ctx.createFloatTable("rw_other_$tag")
            val srcA = ctx.insertFile(target, "src-a-$tag.parquet", 2L)
            val srcB = ctx.insertFile(target, "src-b-$tag.parquet", 2L)
            val readSnap = ctx.catalog.currentSnapshotId

            // 1. Unrelated commits BEFORE rewrite starts (first attempt sees currentSnapshotId > readSnap):
            //    new schema, alter on a DIFFERENT table, and INSERT on the SAME table.
            ctx.catalog.createSchema("unrelated_schema_$tag")
            ctx.catalog.setColumnType(other.tableId, other.columnId, "float64")
            val concurrentInsert = ctx.insertFile(target, "concurrent-ins-$tag.parquet", 3L)
            val beforeRewrite = ctx.catalog.currentSnapshotId
            assertThat(beforeRewrite).isGreaterThan(readSnap)

            val out1 = ctx.fragment(target.columnId, "out-unrelated-$tag.parquet", 4L)
            ctx.rewrite(RewriteRequest(target.tableId, listOf(srcA, srcB), out1, readSnap, partial))
            assertThat(ctx.catalog.currentSnapshotId).isEqualTo(beforeRewrite + 1)
            assertThat(ctx.catalog.getDataFiles(target.tableId, ctx.catalog.currentSnapshotId).map { it.path })
                .containsExactlyInAnyOrder(out1.path, concurrentInsert.path)

            // 2. Concurrent unrelated commit WHILE rewrite is parked -> retries and succeeds on attempt 2.
            val srcC = ctx.insertFile(target, "src-c-$tag.parquet", 2L)
            val readSnap2 = ctx.catalog.currentSnapshotId
            val out2 = ctx.fragment(target.columnId, "out-parked-ok-$tag.parquet", 2L)
            val winnerPath = "winner-ins-$tag.parquet"
            val retryResult = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                ctx.catalog,
                Runnable {
                    ctx.catalog.createSchema("parked_unrelated_schema_$tag")
                    ctx.insertFile(target, winnerPath, 1L)
                },
                Runnable {
                    ctx.rewrite(RewriteRequest(target.tableId, listOf(srcC), out2, readSnap2, partial))
                },
            )
            assertThat(retryResult.loserException).isNull()
            assertThat(retryResult.loserAttemptCount).isEqualTo(2)
            assertThat(ctx.catalog.getDataFiles(target.tableId, ctx.catalog.currentSnapshotId).map { it.path })
                .contains(out2.path, winnerPath)
                .doesNotContain(srcC.path)
        }
    }

    @Test
    fun concurrentAlterWhileParkedConflictsOnRetryWithoutOutputRegistration() = withPostgresCatalog("parked-alter") { ctx ->
        for (partial in listOf(false, true)) {
            val tag = if (partial) "partial" else "ordinary"
            val target = ctx.createFloatTable("rw_parked_alter_$tag")
            val src = ctx.insertFile(target, "src-parked-$tag.parquet", 2L)
            val readSnap = ctx.catalog.currentSnapshotId
            val out = ctx.fragment(target.columnId, "out-parked-alter-$tag.parquet", 2L)

            val result = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                ctx.catalog,
                Runnable { ctx.catalog.setColumnType(target.tableId, target.columnId, "float64") },
                Runnable {
                    ctx.rewrite(RewriteRequest(target.tableId, listOf(src), out, readSnap, partial))
                },
            )

            assertThat(result.loserException)
                .isInstanceOf(LogicalConflictException::class.java)
                .hasMessageContaining("compact table")
                .hasMessageContaining("id=${target.tableId}")
                .hasMessageContaining("altered it")
            assertThat((result.loserException as TransactionConflictException).retryable()).isFalse()
            assertThat(result.loserAttemptCount)
                .`as`("schema-history guard catches committed alter immediately under READ COMMITTED without mutating")
                .isEqualTo(1)

            val latest = ctx.catalog.currentSnapshotId
            assertThat(ctx.catalog.getTableColumns(target.tableId, latest).single().columnType).isEqualTo("float64")
            assertThat(ctx.catalog.getDataFiles(target.tableId, latest).map { it.path }).containsExactly(src.path)
            assertThat(ctx.totalDataFileRowsByPath(out.path)).isZero()
            assertThat(ctx.totalDataFileRowsById(src.dataFileId)).isEqualTo(1L)
            assertThat(ctx.catalog.listScheduledFileBatch(FUTURE, 100)).isEmpty()
        }
    }

    @Test
    fun firstAttemptConflictMatrixCatchesDropDeleteCompactionAndUnknownChanges() = withPostgresCatalog("other-conflicts") { ctx ->
        for (partial in listOf(false, true)) {
            val tag = if (partial) "partial" else "ordinary"

            // 1. Intervening DELETE on a DIFFERENT file in the same table -> deleted_from_table.
            run {
                val t = ctx.createFloatTable("rw_del_$tag")
                val targetSrc = ctx.insertFile(t, "del-target-$tag.parquet", 2L)
                val otherSrc = ctx.insertFile(t, "del-other-$tag.parquet", 2L)
                val readSnap = ctx.catalog.currentSnapshotId
                ctx.catalog.commitDelete(
                    t.tableId,
                    listOf(DucklakeDeleteFragment(otherSrc.dataFileId, "other-del-$tag.parquet", 1L, 64L, 0L, 1L)),
                    readSnap,
                )
                val req = RewriteRequest(t.tableId, listOf(targetSrc), ctx.fragment(t.columnId, "out-del-$tag.parquet", 2L), readSnap, partial)
                ctx.assertFirstAttemptConflict(req, "deleted from it")
            }

            // 2. Intervening ordinary compaction (rewrite_delete) on a DIFFERENT file in the same table.
            run {
                val t = ctx.createFloatTable("rw_ordcomp_$tag")
                val targetSrc = ctx.insertFile(t, "ord-target-$tag.parquet", 2L)
                val otherSrc = ctx.insertFile(t, "ord-other-$tag.parquet", 2L)
                val readSnap = ctx.catalog.currentSnapshotId
                ctx.catalog.rewriteDataFiles(
                    t.tableId,
                    setOf(otherSrc.dataFileId),
                    listOf(ctx.fragment(t.columnId, "ord-other-merged-$tag.parquet", 2L)),
                    readSnap,
                )
                val req = RewriteRequest(t.tableId, listOf(targetSrc), ctx.fragment(t.columnId, "out-ordcomp-$tag.parquet", 2L), readSnap, partial)
                ctx.assertFirstAttemptConflict(req, "compacted it")
            }

            // 3. Intervening partial compaction (merge_adjacent) on a DIFFERENT file in the same table.
            run {
                val t = ctx.createFloatTable("rw_partcomp_$tag")
                val targetSrc = ctx.insertFile(t, "part-target-$tag.parquet", 2L)
                val otherSrc = ctx.insertFile(t, "part-other-$tag.parquet", 2L)
                val readSnap = ctx.catalog.currentSnapshotId
                ctx.catalog.rewriteDataFilesPartial(
                    t.tableId,
                    setOf(otherSrc.dataFileId),
                    listOf(
                        PartialMergedFile(
                            ctx.fragment(t.columnId, "part-other-merged-$tag.parquet", 2L),
                            otherSrc.beginSnapshot,
                            otherSrc.beginSnapshot,
                        )
                    ),
                    readSnap,
                )
                val req = RewriteRequest(t.tableId, listOf(targetSrc), ctx.fragment(t.columnId, "out-partcomp-$tag.parquet", 2L), readSnap, partial)
                ctx.assertFirstAttemptConflict(req, "compacted it")
            }

            // 4. Intervening DROP TABLE -> dropped_table.
            run {
                val name = "rw_drop_$tag"
                val t = ctx.createFloatTable(name)
                val targetSrc = ctx.insertFile(t, "drop-target-$tag.parquet", 2L)
                val readSnap = ctx.catalog.currentSnapshotId
                ctx.catalog.dropTable("test_schema", name)
                val req = RewriteRequest(t.tableId, listOf(targetSrc), ctx.fragment(t.columnId, "out-drop-$tag.parquet", 2L), readSnap, partial)
                ctx.assertFirstAttemptConflict(req, "dropped it", expectSourceActive = false)
            }

            // 5. Intervening unknown change kind in ducklake_snapshot_changes.
            run {
                val t = ctx.createFloatTable("rw_unknown_$tag")
                val targetSrc = ctx.insertFile(t, "unk-target-$tag.parquet", 2L)
                val readSnap = ctx.catalog.currentSnapshotId
                ctx.catalog.createSchema("unk_marker_$tag")
                val markerSnap = ctx.catalog.currentSnapshotId
                ctx.setChangesMade(markerSnap, "brand_new_kind:999")
                val req = RewriteRequest(t.tableId, listOf(targetSrc), ctx.fragment(t.columnId, "out-unk-$tag.parquet", 2L), readSnap, partial)
                ctx.assertFirstAttemptConflict(req, "does not understand")
            }
        }
    }

    private data class FloatPlan(
        val tableId: Long,
        val columnId: Long,
        val readSnapshot: Long,
        val sources: List<DucklakeDataFile>,
        val output: DucklakeWriteFragment,
    ) {
        val sourceIds: Set<Long> get() = sources.mapTo(linkedSetOf()) { it.dataFileId }
        val minBegin: Long get() = sources.minOf { it.beginSnapshot }
        val maxBegin: Long get() = sources.maxOf { it.beginSnapshot }
    }

    private data class TableRef(val tableId: Long, val columnId: Long)

    private data class RewriteRequest(
        val tableId: Long,
        val sources: List<DucklakeDataFile>,
        val output: DucklakeWriteFragment,
        val readSnapshotId: Long,
        val partial: Boolean,
    )

    private class PgContext(
        private val isolated: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog,
        val catalog: JdbcDucklakeCatalog,
    ) {
        fun createFloatTable(name: String): TableRef {
            catalog.createTable("test_schema", name, listOf(TableColumnSpec.leaf("x", "float32", true)), null, null)
            val snap = catalog.currentSnapshotId
            val tableId = catalog.getTable("test_schema", name, snap)!!.tableId
            val colId = catalog.getTableColumns(tableId, snap).single().columnId
            return TableRef(tableId, colId)
        }

        fun fragment(columnId: Long, path: String, rows: Long): DucklakeWriteFragment =
            DucklakeWriteFragment(
                path,
                rows * 32L,
                64L,
                rows,
                listOf(DucklakeFileColumnStats(columnId, rows * 4L, rows, 0L, "1.5", "2.5", false)),
            )

        fun insertFile(table: TableRef, path: String, rows: Long): DucklakeDataFile {
            catalog.commitInsert(table.tableId, listOf(fragment(table.columnId, path, rows)))
            return catalog.getDataFiles(table.tableId, catalog.currentSnapshotId).single { it.path == path }
        }

        fun rewrite(req: RewriteRequest) {
            val sourceIds = req.sources.mapTo(linkedSetOf()) { it.dataFileId }
            if (req.partial) {
                val minBegin = req.sources.minOf { it.beginSnapshot }
                val maxBegin = req.sources.maxOf { it.beginSnapshot }
                catalog.rewriteDataFilesPartial(
                    req.tableId,
                    sourceIds,
                    listOf(PartialMergedFile(req.output, minBegin, maxBegin)),
                    req.readSnapshotId,
                )
            } else {
                catalog.rewriteDataFiles(req.tableId, sourceIds, listOf(req.output), req.readSnapshotId)
            }
        }

        fun assertFirstAttemptConflict(
            req: RewriteRequest,
            expectedMessage: String,
            expectSourceActive: Boolean = true,
        ) {
            val snapshotBefore = catalog.currentSnapshotId
            val filesBefore = catalog.getDataFiles(req.tableId, snapshotBefore)
            val statsBefore = catalog.getTableStats(req.tableId)
            val scheduledBefore = catalog.listScheduledFileBatch(FUTURE, 100)
            val attempts = AtomicInteger()
            catalog.beforeWriteTransactionAction = Runnable { attempts.incrementAndGet() }
            try {
                assertThatThrownBy { rewrite(req) }
                    .isInstanceOf(LogicalConflictException::class.java)
                    .hasMessageContaining(expectedMessage)
                    .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
            } finally {
                catalog.beforeWriteTransactionAction = Runnable {}
            }

            assertThat(attempts.get()).isEqualTo(1)
            assertThat(catalog.currentSnapshotId).isEqualTo(snapshotBefore)
            assertThat(catalog.getDataFiles(req.tableId, snapshotBefore)).isEqualTo(filesBefore)
            assertThat(catalog.getTableStats(req.tableId)).isEqualTo(statsBefore)
            assertThat(catalog.listScheduledFileBatch(FUTURE, 100)).isEqualTo(scheduledBefore)
            assertThat(totalDataFileRowsByPath(req.output.path)).isZero()
            if (expectSourceActive) {
                for (source in req.sources) {
                    assertThat(totalDataFileRowsById(source.dataFileId)).isEqualTo(1L)
                    assertThat(catalog.getDataFiles(req.tableId, snapshotBefore).map { it.dataFileId })
                        .contains(source.dataFileId)
                }
            }
        }

        fun totalDataFileRowsByPath(path: String): Long =
            DriverManager.getConnection(isolated.jdbcUrl, isolated.user, isolated.password).use { conn ->
                val f = DUCKLAKE_DATA_FILE.`as`("f")
                CatalogTestSupport.dsl(conn).selectCount().from(f).where(f.PATH.eq(path))
                    .fetchOne(0, Long::class.java) ?: 0L
            }

        fun totalDataFileRowsById(dataFileId: Long): Long =
            DriverManager.getConnection(isolated.jdbcUrl, isolated.user, isolated.password).use { conn ->
                val f = DUCKLAKE_DATA_FILE.`as`("f")
                CatalogTestSupport.dsl(conn).selectCount().from(f).where(f.DATA_FILE_ID.eq(dataFileId))
                    .fetchOne(0, Long::class.java) ?: 0L
            }

        fun setChangesMade(snapshotId: Long, changesMade: String) {
            DriverManager.getConnection(isolated.jdbcUrl, isolated.user, isolated.password).use { conn ->
                val chg = DUCKLAKE_SNAPSHOT_CHANGES.`as`("chg")
                CatalogTestSupport.dsl(conn).update(chg)
                    .set(chg.CHANGES_MADE, changesMade)
                    .where(chg.SNAPSHOT_ID.eq(snapshotId))
                    .execute()
            }
        }
    }

    companion object {
        private val FUTURE: Instant = Instant.now().plusSeconds(3600)

        private fun withPostgresCatalog(name: String, block: (PgContext) -> Unit) {
            TestingDucklakePostgreSqlCatalogServer().use { server ->
                val isolated = JdbcDucklakeCatalogTestDataGenerator.generateIsolatedCatalog(server, "rewrite-race-$name")
                JdbcDucklakeCatalog(isolated.config(5)).use { catalog ->
                    block(PgContext(isolated, catalog))
                }
            }
        }

        private fun prepareFloatTableAndPlan(f: LegacyWriteFixture, root: Path, outputName: String): FloatPlan {
            f.native(
                "CALL lake.set_option('data_inlining_row_limit', 0); " +
                    "CREATE TABLE lake.t(x FLOAT); " +
                    "INSERT INTO lake.t VALUES (1.5::FLOAT); " +
                    "INSERT INTO lake.t VALUES (2.5::FLOAT)"
            )
            val seed = f.reader().use { c ->
                val snap = c.currentSnapshotId
                val tid = c.getTable("main", "t", snap)!!.tableId
                val cid = c.getTableColumns(tid, snap).single().columnId
                val files = c.getDataFiles(tid, snap).sortedBy { it.beginSnapshot }
                assertThat(files).hasSize(2)
                Quad(tid, cid, snap, files)
            }
            val output = materializeOutput(f, root.resolve(outputName), seed.columnId, seed.sources)
            return FloatPlan(seed.tableId, seed.columnId, seed.readSnapshot, seed.sources, output)
        }

        private fun materializeOutput(
            f: LegacyWriteFixture,
            path: Path,
            columnId: Long,
            sources: List<DucklakeDataFile>,
        ): DucklakeWriteFragment {
            val snap0 = sources[0].beginSnapshot
            val snap1 = sources[1].beginSnapshot
            f.native(
                "COPY (" +
                    "SELECT x, rowid AS _ducklake_internal_row_id, " +
                    "CASE WHEN rowid = 0 THEN $snap0::BIGINT ELSE $snap1::BIGINT END AS _ducklake_internal_snapshot_id " +
                    "FROM lake.t ORDER BY rowid" +
                    ") TO '$path' (FORMAT PARQUET, FIELD_IDS {" +
                    "x: $columnId, _ducklake_internal_row_id: 2147483540, _ducklake_internal_snapshot_id: 2147483539})"
            )
            return DucklakeWriteFragment(
                path.toString(),
                false,
                "parquet",
                Files.size(path),
                0L,
                2L,
                listOf(DucklakeFileColumnStats(columnId, 16L, 2L, 0L, "1.5", "2.5", false)),
                emptyMap(),
                null,
                null,
            )
        }

        private data class Quad(
            val tableId: Long,
            val columnId: Long,
            val readSnapshot: Long,
            val sources: List<DucklakeDataFile>,
        )
    }
}
