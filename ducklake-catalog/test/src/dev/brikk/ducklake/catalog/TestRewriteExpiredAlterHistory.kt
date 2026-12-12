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
 * Regression tests for schema/partition alters whose `ducklake_snapshot_changes` entry was removed
 * by native DuckDB snapshot expiry (`ducklake_expire_snapshots`) while the planning snapshot `S`
 * and its source files remain retained. Compaction must verify target-table schema history
 * (`ducklake_column`, `ducklake_partition_info`, `ducklake_schema_versions`) independently of the
 * change log.
 */
internal class TestRewriteExpiredAlterHistory {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun ordinaryRewriteAfterNativeExpiryOfFloatToDoubleAlterConflictsWithoutMutation(@TempDir root: Path) {
            verifyNativeExpiredFloatToDoubleAlter(root, partial = false)
        }

        @Test
        fun partialRewriteAfterNativeExpiryOfFloatToDoubleAlterConflictsWithoutMutation(@TempDir root: Path) {
            verifyNativeExpiredFloatToDoubleAlter(root, partial = true)
        }

        @Test
        fun rewritesAfterNativeExpiryOfPartitionAlterConflictWithoutMutation(@TempDir root: Path) {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 0); " +
                        "CREATE TABLE lake.p(x INTEGER); " +
                        "INSERT INTO lake.p VALUES (7)"
                )
                val seed = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val tid = c.getTable("main", "p", s)!!.tableId
                    val cid = c.getTableColumns(tid, s).single().columnId
                    SingleSeed(tid, cid, s, c.getDataFiles(tid, s).single())
                }
                val staleFrag = materializeSingleRowOutput(f, root.resolve("stale-unpartitioned.parquet"), seed)

                // S+1: native partition alter (writes ducklake_partition_info + ducklake_schema_versions,
                // leaves ducklake_column untouched). S+2: unrelated commit so S+1 is expirable.
                f.native("ALTER TABLE lake.p SET PARTITIONED BY (x)")
                val partAlterSnap = f.reader().use { it.currentSnapshotId }
                val afterUnrelated = f.reader().use { c ->
                    c.createSchema("unrelated_after_part")
                    c.currentSnapshotId
                }
                assertThat(partAlterSnap).isEqualTo(seed.readSnapshot + 1)
                assertThat(afterUnrelated).isEqualTo(seed.readSnapshot + 2)

                // Expire ONLY S+1 natively, and remove its snapshot_changes row (modeling pre-#1472
                // native expiry / older writers that drop expired change-log rows).
                f.native("CALL ducklake_expire_snapshots('lake', versions => [$partAlterSnap])")
                f.metadata("DELETE FROM ducklake_snapshot_changes WHERE snapshot_id = $partAlterSnap")

                f.reader().use { c ->
                    assertThat(c.getSnapshot(partAlterSnap)).isNull()
                    assertThat(c.listSnapshotChanges().map { it.snapshotId }).doesNotContain(partAlterSnap)
                    assertThat(c.getSnapshot(seed.readSnapshot)).isNotNull()

                    val plan = RewritePlan(
                        seed.tableId, listOf(seed.source), staleFrag, seed.readSnapshot, afterUnrelated,
                    )
                    assertRejectedWithoutMutation(c, plan, partial = false, expectedTable = "ducklake_partition_info")
                    assertRejectedWithoutMutation(c, plan, partial = true, expectedTable = "ducklake_partition_info")
                }
                assertThat(f.native("SELECT rowid, x FROM lake.p ORDER BY rowid"))
                    .containsExactly(listOf("0", "7"))
            }
        }

        private fun verifyNativeExpiredFloatToDoubleAlter(root: Path, partial: Boolean): Unit = fixture().use { f ->
            f.native(
                "CALL lake.set_option('data_inlining_row_limit', 0); " +
                    "CREATE TABLE lake.t(x FLOAT); " +
                    "INSERT INTO lake.t VALUES (1.5::FLOAT); " +
                    "INSERT INTO lake.t VALUES (2.5::FLOAT)"
            )
            val seed = f.reader().use { c ->
                val s = c.currentSnapshotId
                val tid = c.getTable("main", "t", s)!!.tableId
                val cid = c.getTableColumns(tid, s).single().columnId
                val files = c.getDataFiles(tid, s).sortedBy { it.beginSnapshot }
                assertThat(files).hasSize(2)
                FloatSeed(tid, cid, s, files)
            }
            val plan = FloatPlan(
                seed.tableId,
                seed.columnId,
                seed.readSnapshot,
                seed.sources,
                materializeFloatOutput(f, root.resolve("stale-float.parquet"), seed.columnId, seed.sources),
            )

            // S+1: FLOAT -> DOUBLE alter. S+2: unrelated commit.
            val alterSnap = f.reader().use { c ->
                c.setColumnType(plan.tableId, plan.columnId, "float64")
                c.currentSnapshotId
            }
            val afterUnrelated = f.reader().use { c ->
                c.createSchema("unrelated_after_alter")
                c.currentSnapshotId
            }
            assertThat(alterSnap).isEqualTo(plan.readSnapshot + 1)
            assertThat(afterUnrelated).isEqualTo(plan.readSnapshot + 2)

            // Expire ONLY S+1 natively via DuckDB and remove its snapshot_changes row (modeling
            // pre-#1472 native expiry / older writers) while keeping snapshot S and sources retained.
            f.native("CALL ducklake_expire_snapshots('lake', versions => [$alterSnap])")
            f.metadata("DELETE FROM ducklake_snapshot_changes WHERE snapshot_id = $alterSnap")

            f.reader().use { c ->
                assertThat(c.getSnapshot(alterSnap)).isNull()
                assertThat(c.listSnapshotChanges().map { it.snapshotId }).doesNotContain(alterSnap)
                assertThat(c.getSnapshot(plan.readSnapshot)).isNotNull()

                val stalePlan = RewritePlan(
                    plan.tableId, plan.sources, plan.output, plan.readSnapshot, afterUnrelated,
                )
                assertRejectedWithoutMutation(c, stalePlan, partial, expectedTable = "ducklake_column")
            }

            // Native DuckDB still reads all rows cleanly as DOUBLE with original rowids and history intact.
            assertThat(f.native("SELECT rowid, x FROM lake.t ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))
            assertThat(f.native("SELECT rowid, x FROM lake.t AT (VERSION => ${plan.readSnapshot}) ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))

            // Valid post-alter re-plan at S+2 (after S+1 was expired) with DOUBLE-typed output succeeds.
            val freshOutput = materializeFloatOutput(
                f, root.resolve("fresh-double.parquet"), plan.columnId, plan.sources,
            )
            f.reader().use { c ->
                val freshPlan = RewritePlan(plan.tableId, plan.sources, freshOutput, afterUnrelated, afterUnrelated)
                executeRewrite(c, freshPlan, partial)
                assertThat(c.currentSnapshotId).isEqualTo(afterUnrelated + 1)
                assertThat(c.getDataFiles(plan.tableId, c.currentSnapshotId).map { it.path })
                    .containsExactly(freshOutput.path)
            }
            assertThat(f.native("SELECT rowid, x FROM lake.t ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))
            assertThat(f.native("SELECT rowid, x FROM lake.t AT (VERSION => ${plan.readSnapshot}) ORDER BY rowid"))
                .containsExactly(listOf("0", "1.5"), listOf("1", "2.5"))
        }
    }

    @Test
    fun schemaVersionsGuardCatchesMissingChangeLogAndPreservesUnrelatedTableAlters() {
        TestingDucklakePostgreSqlCatalogServer().use { server ->
            val isolated = JdbcDucklakeCatalogTestDataGenerator.generateIsolatedCatalog(server, "rewrite-exp-sv")
            JdbcDucklakeCatalog(isolated.config(5)).use { catalog ->
                verifySchemaVersionsOnlyRejection(isolated, catalog, partial = false)
                verifySchemaVersionsOnlyRejection(isolated, catalog, partial = true)
                verifyUnrelatedTableExpiredAlterAllowed(isolated, catalog, partial = false)
                verifyUnrelatedTableExpiredAlterAllowed(isolated, catalog, partial = true)
            }
        }
    }

    private fun verifySchemaVersionsOnlyRejection(
        isolated: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog,
        catalog: JdbcDucklakeCatalog,
        partial: Boolean,
    ) {
        // renameTable writes ducklake_schema_versions (not ducklake_column or ducklake_partition_info).
        // Deleting its snapshot_changes row proves ducklake_schema_versions alone blocks both paths.
        val tag = if (partial) "partial" else "ordinary"
        catalog.createTable(
            "test_schema", "sv_target_$tag", listOf(TableColumnSpec.leaf("x", "float32", true)), null, null,
        )
        val sCreate = catalog.currentSnapshotId
        val tid = catalog.getTable("test_schema", "sv_target_$tag", sCreate)!!.tableId
        val cid = catalog.getTableColumns(tid, sCreate).single().columnId
        catalog.commitInsert(tid, listOf(syntheticFragment(cid, "sv-src-$tag.parquet")))
        val readSnap = catalog.currentSnapshotId
        val src = catalog.getDataFiles(tid, readSnap).single()

        catalog.renameTable(tid, "test_schema", "sv_target_renamed_$tag")
        val renameSnap = catalog.currentSnapshotId
        catalog.createSchema("sv_unrelated_$tag")
        val afterUnrelated = catalog.currentSnapshotId
        deleteSnapshotChange(isolated, renameSnap)

        val outPath = "sv-stale-$tag.parquet"
        val plan = RewritePlan(tid, listOf(src), syntheticFragment(cid, outPath), readSnap, afterUnrelated)
        assertRejectedWithoutMutation(catalog, plan, partial, expectedTable = "ducklake_schema_versions")
        assertThat(totalDataFileRowsByPath(isolated, outPath)).isZero()
    }

    private fun verifyUnrelatedTableExpiredAlterAllowed(
        isolated: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog,
        catalog: JdbcDucklakeCatalog,
        partial: Boolean,
    ) {
        val tag = if (partial) "partial" else "ordinary"
        catalog.createTable(
            "test_schema", "sv_other_$tag", listOf(TableColumnSpec.leaf("x", "float32", true)), null, null,
        )
        val otherTid = catalog.getTable("test_schema", "sv_other_$tag", catalog.currentSnapshotId)!!.tableId
        catalog.createTable(
            "test_schema", "sv_ctrl_$tag", listOf(TableColumnSpec.leaf("x", "float32", true)), null, null,
        )
        val tid = catalog.getTable("test_schema", "sv_ctrl_$tag", catalog.currentSnapshotId)!!.tableId
        val cid = catalog.getTableColumns(tid, catalog.currentSnapshotId).single().columnId
        catalog.commitInsert(tid, listOf(syntheticFragment(cid, "ctrl-src-$tag.parquet")))
        val readSnap = catalog.currentSnapshotId
        val src = catalog.getDataFiles(tid, readSnap).single()

        catalog.addColumn(otherTid, TableColumnSpec.leaf("extra", "int32", true))
        deleteSnapshotChange(isolated, catalog.currentSnapshotId)

        val out = syntheticFragment(cid, "ctrl-out-$tag.parquet")
        val plan = RewritePlan(tid, listOf(src), out, readSnap, catalog.currentSnapshotId)
        executeRewrite(catalog, plan, partial)
        assertThat(catalog.getDataFiles(tid, catalog.currentSnapshotId).map { it.path }).containsExactly(out.path)
    }

    private data class SingleSeed(
        val tableId: Long,
        val columnId: Long,
        val readSnapshot: Long,
        val source: DucklakeDataFile,
    )

    private data class FloatSeed(
        val tableId: Long,
        val columnId: Long,
        val readSnapshot: Long,
        val sources: List<DucklakeDataFile>,
    )

    private data class FloatPlan(
        val tableId: Long,
        val columnId: Long,
        val readSnapshot: Long,
        val sources: List<DucklakeDataFile>,
        val output: DucklakeWriteFragment,
    )

    private data class RewritePlan(
        val tableId: Long,
        val sources: List<DucklakeDataFile>,
        val output: DucklakeWriteFragment,
        val readSnapshotId: Long,
        val expectedSnapshotId: Long,
    ) {
        val sourceIds: Set<Long> get() = sources.mapTo(linkedSetOf()) { it.dataFileId }
        val minBegin: Long get() = sources.minOf { it.beginSnapshot }
        val maxBegin: Long get() = sources.maxOf { it.beginSnapshot }
    }

    companion object {
        private val FUTURE: Instant = Instant.now().plusSeconds(3600)

        private fun executeRewrite(catalog: JdbcDucklakeCatalog, plan: RewritePlan, partial: Boolean) {
            if (partial) {
                catalog.rewriteDataFilesPartial(
                    plan.tableId,
                    plan.sourceIds,
                    listOf(PartialMergedFile(plan.output, plan.minBegin, plan.maxBegin)),
                    plan.readSnapshotId,
                )
            } else {
                catalog.rewriteDataFiles(plan.tableId, plan.sourceIds, listOf(plan.output), plan.readSnapshotId)
            }
        }

        private fun assertRejectedWithoutMutation(
            catalog: JdbcDucklakeCatalog,
            plan: RewritePlan,
            partial: Boolean,
            expectedTable: String,
        ) {
            val filesBefore = catalog.getDataFiles(plan.tableId, plan.expectedSnapshotId)
            val statsBefore = catalog.getTableStats(plan.tableId)
            val colStatsBefore = catalog.getColumnStats(plan.tableId, plan.expectedSnapshotId)
            val scheduledBefore = catalog.listScheduledFileBatch(FUTURE, 100)
            val attempts = AtomicInteger()
            catalog.beforeWriteTransactionAction = Runnable { attempts.incrementAndGet() }
            try {
                assertThatThrownBy { executeRewrite(catalog, plan, partial) }
                    .isInstanceOf(LogicalConflictException::class.java)
                    .hasMessageContaining("compact table")
                    .hasMessageContaining("id=${plan.tableId}")
                    .hasMessageContaining(expectedTable)
                    .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
            } finally {
                catalog.beforeWriteTransactionAction = Runnable {}
            }
            assertThat(attempts.get()).isEqualTo(1)
            assertThat(catalog.currentSnapshotId).isEqualTo(plan.expectedSnapshotId)
            assertThat(catalog.getDataFiles(plan.tableId, plan.expectedSnapshotId)).isEqualTo(filesBefore)
            assertThat(catalog.getDataFiles(plan.tableId, plan.expectedSnapshotId).map { it.path })
                .doesNotContain(plan.output.path)
            assertThat(catalog.getDataFilesByIds(plan.tableId, plan.sourceIds)).hasSize(plan.sources.size)
            assertThat(catalog.getTableStats(plan.tableId)).isEqualTo(statsBefore)
            assertThat(catalog.getColumnStats(plan.tableId, plan.expectedSnapshotId)).isEqualTo(colStatsBefore)
            assertThat(catalog.listScheduledFileBatch(FUTURE, 100)).isEqualTo(scheduledBefore)
        }

        private fun materializeSingleRowOutput(
            f: LegacyWriteFixture,
            path: Path,
            seed: SingleSeed,
        ): DucklakeWriteFragment {
            f.native(
                "COPY (SELECT x, rowid AS _ducklake_internal_row_id, " +
                    "${seed.source.beginSnapshot}::BIGINT AS _ducklake_internal_snapshot_id " +
                    "FROM lake.p) TO '$path' (FORMAT PARQUET, FIELD_IDS {" +
                    "x: ${seed.columnId}, _ducklake_internal_row_id: 2147483540, " +
                    "_ducklake_internal_snapshot_id: 2147483539})"
            )
            return DucklakeWriteFragment(
                path.toString(),
                false,
                "parquet",
                Files.size(path),
                0L,
                1L,
                listOf(DucklakeFileColumnStats(seed.columnId, 4L, 1L, 0L, "7", "7", false)),
                emptyMap(),
                null,
                null,
            )
        }

        private fun materializeFloatOutput(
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

        private fun syntheticFragment(colId: Long, path: String) = DucklakeWriteFragment(
            path,
            64L,
            32L,
            2L,
            listOf(DucklakeFileColumnStats(colId, 8L, 2L, 0L, "1.5", "2.5", false)),
        )

        private fun deleteSnapshotChange(
            isolated: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog,
            snapshotId: Long,
        ) {
            DriverManager.getConnection(isolated.jdbcUrl, isolated.user, isolated.password).use { conn ->
                val chg = DUCKLAKE_SNAPSHOT_CHANGES.`as`("chg")
                CatalogTestSupport.dsl(conn).deleteFrom(chg).where(chg.SNAPSHOT_ID.eq(snapshotId)).execute()
            }
        }

        private fun totalDataFileRowsByPath(
            isolated: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog,
            path: String,
        ): Long = DriverManager.getConnection(isolated.jdbcUrl, isolated.user, isolated.password).use { conn ->
            val f = DUCKLAKE_DATA_FILE.`as`("f")
            CatalogTestSupport.dsl(conn).selectCount().from(f).where(f.PATH.eq(path))
                .fetchOne(0, Long::class.java) ?: 0L
        }
    }
}
