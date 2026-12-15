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
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.jooq.DSLContext
import org.jooq.Query
import org.jooq.Record
import org.jooq.RecordMapper
import org.jooq.ResultQuery
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException

/**
 * Verifies that removing dead data files during expiry/cleanup transactionally deletes their
 * `ducklake_inlined_delete_<tableId>` ledger rows while preserving live and historically retained
 * files' ledger rows, respecting cleanup budgets, probing dynamic existence safely, and transferring
 * no raw ledger rows.
 */
internal class TestJdbcDucklakeCatalogExpiredInlinedDeleteLedger {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    @Test
    fun mysqlInlinedDeleteLedgerCleanupRetainsHistoricalAndLiveRowsThenUnblocksFlush() {
        // Native DuckDB MySQL fails on subsequent native writes with `UPDATE syntax not supported`,
        // so exercise the exact MySQL metadata/dynamic-table existence/cleanup/flush path via JVM catalog APIs.
        LegacyWriteFixture.MySql().use { f ->
            f.seed()
            f.reader().use { c ->
                c.createSchema("mysql_inlined")
                c.createTable("mysql_inlined", "t", listOf(TableColumnSpec.leaf("id", "int64", true)), null, null)
                val table = c.getTable("mysql_inlined", "t", c.currentSnapshotId)!!
                val tableId = table.tableId

                c.commitInsert(tableId, listOf(DucklakeWriteFragment("f1.parquet", 100L, 10L, 50L, emptyList())))
                val s1 = c.currentSnapshotId
                val f1Id = c.getDataFiles(tableId, s1).single().dataFileId

                // Materialize MySQL's dynamic ducklake_inlined_delete_<tableId> ledger and record an inline delete on f1.
                f.metadata("CREATE TABLE ducklake_inlined_delete_$tableId (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
                f.metadata("INSERT INTO ducklake_inlined_delete_$tableId VALUES ($f1Id, 7, $s1)")
                assertThat(c.hasInlinedDeletes(tableId, s1)).isTrue()

                // TRUNCATE end-snapshots f1; insert a new live file f2 and record an inline delete on f2 too.
                c.truncateTable("mysql_inlined", "t")
                val truncSnap = c.currentSnapshotId
                c.commitInsert(tableId, listOf(DucklakeWriteFragment("f2.parquet", 100L, 10L, 50L, emptyList())))
                val s2 = c.currentSnapshotId
                val f2Id = c.getDataFiles(tableId, s2).single().dataFileId
                f.metadata("INSERT INTO ducklake_inlined_delete_$tableId VALUES ($f2Id, 12, $s2)")

                // Before expiring s1: f1 is historically retained and both ledger rows remain.
                val beforeS1 = c.listExpirableSnapshots(null, null).filter { it < s1 }.toSet()
                if (beforeS1.isNotEmpty()) {
                    assertThat(c.expireSnapshots(beforeS1).cleanupComplete).isTrue()
                }
                assertThat(c.getInlinedDeletes(tableId, s2).keys).containsExactlyInAnyOrder(f1Id, f2Id)

                // Expire s1 and truncSnap: f1 is dead -> f1 ledger row removed, live f2 ledger row preserved.
                val expired = c.expireSnapshots(setOf(s1, truncSnap))
                assertThat(expired).isEqualTo(ExpireSnapshotsResult(2, 1, true))
                assertThat(c.getInlinedDeletes(tableId, s2).keys).containsExactly(f2Id)
                assertThat(c.getDataFiles(tableId, s2).map { it.dataFileId }).containsExactly(f2Id)

                // A table without a ducklake_inlined_delete_<tableId> ledger also expires dead files cleanly on MySQL.
                c.createTable("mysql_inlined", "no_ledger", listOf(TableColumnSpec.leaf("id", "int64", true)), null, null)
                val otherTable = c.getTable("mysql_inlined", "no_ledger", c.currentSnapshotId)!!
                c.commitInsert(otherTable.tableId, listOf(DucklakeWriteFragment("other.parquet", 100L, 10L, 10L, emptyList())))
                val otherSnap = c.currentSnapshotId
                c.truncateTable("mysql_inlined", "no_ledger")
                assertThat(c.expireSnapshots(setOf(otherSnap)).cleanupComplete).isTrue()
                assertThat(c.getDataFiles(otherTable.tableId, c.currentSnapshotId)).isEmpty()
            }
        }
    }

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun inlineDeleteThenTruncateRetainsHistoricalLedgerUntilExpiryThenUnblocksFlush() {
            fixture().use { f ->
                // 50 rows (> default inlining limit 10) -> Parquet data file; 1-row delete -> inlined delete ledger.
                f.native("CREATE TABLE lake.t(id BIGINT)")
                f.native("INSERT INTO lake.t SELECT range FROM range(50)")
                f.native("DELETE FROM lake.t WHERE id = 7")
                val setup = f.reader().use { c ->
                    val snap = c.currentSnapshotId
                    val table = c.getTable("main", "t", snap)!!
                    val fileId = c.getDataFiles(table.tableId, snap).single().dataFileId
                    assertThat(c.hasInlinedDeletes(table.tableId, snap)).isTrue()
                    assertThat(c.getInlinedDeletes(table.tableId, snap)).containsKey(fileId)

                    // TRUNCATE end-snapshots the file; historical snapshot delSnap still retains file + ledger rows.
                    c.truncateTable("main", "t")
                    val afterTrunc = c.currentSnapshotId
                    val beforeDelSnap = c.listExpirableSnapshots(null, null).filter { it < snap }.toSet()
                    if (beforeDelSnap.isNotEmpty()) {
                        assertThat(c.expireSnapshots(beforeDelSnap).cleanupComplete).isTrue()
                    }
                    assertThat(c.getDataFiles(table.tableId, snap).map { it.dataFileId })
                        .containsExactly(fileId)
                    assertThat(c.getInlinedDeletes(table.tableId, snap)).containsKey(fileId)
                    Setup(table.tableId, snap, fileId, afterTrunc)
                }
                assertThat(f.native("SELECT count(*) FROM lake.t AT (VERSION => ${setup.delSnap})"))
                    .containsExactly(listOf("49"))

                f.reader().use { c ->
                    // Expiring delSnap with zero budget defers both file removal and ledger cleanup.
                    val deferred = c.expireSnapshots(setOf(setup.delSnap), 0)
                    assertThat(deferred).isEqualTo(ExpireSnapshotsResult(1, 0, false))
                    assertThat(c.getInlinedDeletes(setup.tableId, setup.truncSnap)).containsKey(setup.retiredFileId)

                    // Completing cleanup removes the dead data file and its ledger row transactionally.
                    val cleaned = c.cleanUpExpiredObjects(10)
                    assertThat(cleaned).isEqualTo(ExpireSnapshotsResult(0, 1, true))
                    assertThat(c.hasInlinedDeletes(setup.tableId, setup.truncSnap)).isFalse()
                    assertThat(c.getInlinedDeletes(setup.tableId, setup.truncSnap)).isEmpty()
                }

                // A subsequent inlined insert + flush must succeed instead of failing on the dead file's ledger.
                f.native("INSERT INTO lake.t VALUES (100), (101)")
                f.reader().use { c ->
                    val readSnap = c.currentSnapshotId
                    val flushed = FlushedInlinedFile(
                        fragment = DucklakeWriteFragment("flushed-after-expiry.parquet", 100L, 10L, 2L, emptyList()),
                        beginSnapshot = readSnap,
                        partialMax = readSnap,
                        rowIdStart = 50L,
                    )
                    c.flushInlinedDataWithSnapshots(setup.tableId, listOf(flushed), emptyList(), readSnap)
                    assertThat(c.getDataFiles(setup.tableId, c.currentSnapshotId).map { it.path })
                        .containsExactly("flushed-after-expiry.parquet")
                    assertThat(c.hasInlinedDeletes(setup.tableId, c.currentSnapshotId)).isFalse()
                }
            }
        }

        @Test
        fun liveFileLedgerRowsSurviveWhenDeadFileOnSameTableIsExpired() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t2(id BIGINT)")
                f.native("INSERT INTO lake.t2 SELECT range FROM range(50)")
                f.native("DELETE FROM lake.t2 WHERE id = 7")
                val (tableId, delSnap1, deadFileId) = f.reader().use { c ->
                    val snap = c.currentSnapshotId
                    val table = c.getTable("main", "t2", snap)!!
                    val fileId = c.getDataFiles(table.tableId, snap).single().dataFileId
                    c.truncateTable("main", "t2")
                    Triple(table.tableId, snap, fileId)
                }

                f.native("INSERT INTO lake.t2 SELECT range FROM range(100, 150)")
                f.native("DELETE FROM lake.t2 WHERE id = 112")
                f.reader().use { c ->
                    val latest = c.currentSnapshotId
                    val liveFileId = c.getDataFiles(tableId, latest).single().dataFileId
                    assertThat(liveFileId).isNotEqualTo(deadFileId)
                    assertThat(c.getInlinedDeletes(tableId, latest).keys)
                        .containsExactlyInAnyOrder(deadFileId, liveFileId)

                    // Expire every snapshot before the live file's insert: only deadFileId is dead.
                    val expirable = c.listExpirableSnapshots(null, null).filter { it <= delSnap1 }.toSet()
                    val expired = c.expireSnapshots(expirable)
                    assertThat(expired).isEqualTo(ExpireSnapshotsResult(expirable.size, 1, true))

                    assertThat(c.getInlinedDeletes(tableId, latest).keys).containsExactly(liveFileId)
                    assertThat(c.getDataFiles(tableId, latest).map { it.dataFileId }).containsExactly(liveFileId)
                }
                assertThat(f.native("SELECT count(*) FROM lake.t2")).containsExactly(listOf("49"))
            }
        }

        private data class Setup(val tableId: Long, val delSnap: Long, val retiredFileId: Long, val truncSnap: Long)
    }

    @Test
    fun ledgerCleanupRespectsBudgetsRollsBackAtomicallyAndTransfersNoLedgerRows(@TempDir directory: Path) {
        val file = directory.resolve("lake.db")
        NativeDucklake("ducklake:$file", directory.resolve("data"), version = "1.0").withConnection { }
        val url = "jdbc:duckdb:$file"
        JdbcDucklakeCatalog(DucklakeCatalogConfig().apply { catalogDatabaseUrl = url }).use { catalog ->
            exec(
                url,
                "INSERT INTO ducklake_snapshot (snapshot_id, snapshot_time, schema_version, next_catalog_id, next_file_id) " +
                    "SELECT range, CURRENT_TIMESTAMP, 0, 100, 100 FROM range(1, 11)",
            )
            // Table 20 has an inlined-delete ledger with 2 dead files (1, 2) and 1 live file (3).
            // Table 21 has NO inlined-delete ledger and 1 dead file (4).
            exec(
                url,
                "INSERT INTO ducklake_table (table_id, schema_id, begin_snapshot, end_snapshot, path, path_is_relative) " +
                    "VALUES (20, 0, 1, NULL, 't20/', true), (21, 0, 1, NULL, 't21/', true)",
            )
            exec(
                url,
                "INSERT INTO ducklake_data_file (data_file_id, table_id, begin_snapshot, end_snapshot, path, path_is_relative, file_format) VALUES " +
                    "(1, 20, 1, 5, 'd1.parquet', true, 'parquet'), " +
                    "(2, 20, 1, 5, 'd2.parquet', true, 'parquet'), " +
                    "(3, 20, 1, NULL, 'live.parquet', true, 'parquet'), " +
                    "(4, 21, 1, 5, 't21-d4.parquet', true, 'parquet')",
            )
            exec(url, "CREATE TABLE ducklake_inlined_delete_20 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
            exec(
                url,
                "INSERT INTO ducklake_inlined_delete_20 VALUES (1, 0, 2), (1, 1, 2), (2, 5, 3), (3, 9, 4)",
            )

            // Zero budget defers everything: all files and all 4 ledger rows stay intact.
            val zero = catalog.expireSnapshots((1L..9L).toSet(), 0)
            assertThat(zero).isEqualTo(ExpireSnapshotsResult(9, 0, false))
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_inlined_delete_20")).isEqualTo(4L)

            // Budget 1 removes ONLY file 1 and file 1's 2 ledger rows; files 2, 3, 4 and ledger rows 2, 3 remain.
            val step1 = catalog.cleanUpExpiredObjects(1)
            assertThat(step1).isEqualTo(ExpireSnapshotsResult(0, 1, false))
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_inlined_delete_20 WHERE file_id = 1")).isZero()
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_inlined_delete_20 WHERE file_id = 2")).isEqualTo(1L)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_inlined_delete_20 WHERE file_id = 3")).isEqualTo(1L)

            // An injected commit failure on file 2's page rolls back BOTH the data file and its ledger row atomically.
            var commits = 0
            catalog.backendCommitAction = { metadata, ctx, conn ->
                commits++
                // Commit 1: deadTablePage (empty); Commit 2: expire data files (file 2) -> fail!
                if (commits == 2) throw SQLException("injected page commit failure")
                metadata.commit(ctx, conn)
            }
            val failure = catchThrowableOfType(DucklakeCommitOutcomeUnknownException::class.java) {
                catalog.cleanUpExpiredObjects(1)
            }
            catalog.backendCommitAction = null
            assertThat(failure).isNotNull()
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_data_file WHERE data_file_id = 2")).isEqualTo(1L)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_inlined_delete_20 WHERE file_id = 2")).isEqualTo(1L)

            // Run the final completion through RecordingMetadata to verify NO raw rows are ever read from the ledger.
            val tx = object : MaintenanceTransactions {
                override fun <T> inTransaction(operation: String, action: (DSLContext) -> T): T =
                    DriverManager.getConnection(url).use { conn ->
                        conn.autoCommit = false
                        val ctx = catalog.forConnection(conn)
                        try {
                            action(ctx).also { conn.commit() }
                        } catch (e: Exception) {
                            conn.rollback()
                            throw e
                        }
                    }

                override fun autocommit(action: (DSLContext) -> Unit) {
                    DriverManager.getConnection(url).use { conn ->
                        conn.autoCommit = true
                        action(catalog.forConnection(conn))
                    }
                }
            }
            val recorder = RecordingMetadata(DirectMetadataQuery())
            val collector = ExpiredObjectCollector(10, null, tx, recorder)
            assertThat(collector.runCatalogWide()).isTrue()
            assertThat(collector.scheduled).isEqualTo(2) // files 2 and 4

            // No SELECT ever reads rows from ducklake_inlined_delete_20; only a DELETE targets it.
            assertThat(recorder.fetchSql).allSatisfy { sql ->
                assertThat(sql.lowercase()).doesNotContain("from \"ducklake_inlined_delete_")
                assertThat(sql.lowercase()).doesNotContain("from ducklake_inlined_delete_")
            }
            assertThat(recorder.mutations.any { it.lowercase().contains("delete from") && it.lowercase().contains("ducklake_inlined_delete_20") })
                .isTrue()
            assertThat(recorder.mutations.none { it.lowercase().contains("ducklake_inlined_delete_21") }).isTrue()

            // Final state: dead files 2 and 4 removed, ledger row 2 removed, live file 3 and its ledger row preserved.
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_data_file")).isEqualTo(1L)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_inlined_delete_20")).isEqualTo(1L)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_inlined_delete_20 WHERE file_id = 3")).isEqualTo(1L)
        }
    }

    @Test
    fun postgresSearchPathShadowLedgersAreNeverDeletedAndActualCatalogLedgerIsQualified(@TempDir directory: Path) {
        TestingDucklakePostgreSqlCatalogServer().use { server ->
            // Create three schemas in one database:
            // - shadow_before: ahead of the catalog on search_path, holds unrelated shadow ledgers
            // - cat_schema: owns the actual DuckLake metadata tables (ducklake_data_file, etc.)
            // - shadow_after: behind the catalog on search_path, holds unrelated shadow ledgers
            DriverManager.getConnection(server.getJdbcUrl(), server.getUser(), server.getPassword()).use { c ->
                c.createStatement().use { st ->
                    st.execute("CREATE SCHEMA shadow_before")
                    st.execute("CREATE SCHEMA cat_schema")
                    st.execute("CREATE SCHEMA shadow_after")
                }
            }

            // Bootstrap DuckLake metadata tables inside cat_schema (not public).
            NativeDucklake(
                server.getDuckDbAttachUri(),
                directory.resolve("data"),
                version = "1.0",
                options = listOf("METADATA_SCHEMA 'cat_schema'"),
            ).withConnection { }

            fun pgScalar(sql: String): Long =
                DriverManager.getConnection(server.getJdbcUrl(), server.getUser(), server.getPassword()).use { c ->
                    c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getLong(1) } }
                }

            fun pgExec(sql: String) {
                DriverManager.getConnection(server.getJdbcUrl(), server.getUser(), server.getPassword()).use { c ->
                    c.createStatement().use { st -> st.execute(sql) }
                }
            }

            // Configure catalog connections with search_path = shadow_before,cat_schema,shadow_after.
            val sep = if (server.getJdbcUrl().contains("?")) "&" else "?"
            val searchPathUrl = "${server.getJdbcUrl()}${sep}options=-c%20search_path%3Dshadow_before,cat_schema,shadow_after"
            val config = DucklakeCatalogConfig().apply {
                catalogDatabaseUrl = searchPathUrl
                catalogDatabaseUser = server.getUser()
                catalogDatabasePassword = server.getPassword()
                maxCatalogConnections = 2
            }

            JdbcDucklakeCatalog(config).use { catalog ->
                catalog.createSchema("app")
                catalog.createTable("app", "no_ledger", listOf(TableColumnSpec.leaf("id", "int64", true)), null, null)
                catalog.createTable("app", "shadow_after_only", listOf(TableColumnSpec.leaf("id", "int64", true)), null, null)
                catalog.createTable("app", "real_ledger", listOf(TableColumnSpec.leaf("id", "int64", true)), null, null)
                val tNoLedger = catalog.getTable("app", "no_ledger", catalog.currentSnapshotId)!!.tableId
                val tShadowAfterOnly = catalog.getTable("app", "shadow_after_only", catalog.currentSnapshotId)!!.tableId
                val tRealLedger = catalog.getTable("app", "real_ledger", catalog.currentSnapshotId)!!.tableId

                // Sub-case 1: tNoLedger has NO ledger in cat_schema, but shadow_before and shadow_after both do.
                catalog.commitInsert(tNoLedger, listOf(DucklakeWriteFragment("f1.parquet", 100L, 10L, 10L, emptyList())))
                val s1 = catalog.currentSnapshotId
                val f1Id = catalog.getDataFiles(tNoLedger, s1).single().dataFileId
                catalog.truncateTable("app", "no_ledger")

                pgExec("CREATE TABLE shadow_before.ducklake_inlined_delete_$tNoLedger (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
                pgExec("INSERT INTO shadow_before.ducklake_inlined_delete_$tNoLedger VALUES ($f1Id, 0, 1)")
                pgExec("CREATE TABLE shadow_after.ducklake_inlined_delete_$tNoLedger (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
                pgExec("INSERT INTO shadow_after.ducklake_inlined_delete_$tNoLedger VALUES ($f1Id, 0, 1)")

                // Sub-case 2: tShadowAfterOnly has NO ledger in cat_schema or shadow_before, only a fallback shadow in shadow_after.
                catalog.commitInsert(tShadowAfterOnly, listOf(DucklakeWriteFragment("f1b.parquet", 100L, 10L, 10L, emptyList())))
                val s1b = catalog.currentSnapshotId
                val f1bId = catalog.getDataFiles(tShadowAfterOnly, s1b).single().dataFileId
                catalog.truncateTable("app", "shadow_after_only")

                pgExec("CREATE TABLE shadow_after.ducklake_inlined_delete_$tShadowAfterOnly (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
                pgExec("INSERT INTO shadow_after.ducklake_inlined_delete_$tShadowAfterOnly VALUES ($f1bId, 0, 1)")

                // Sub-case 3: tRealLedger HAS a ledger in cat_schema AND shadow_before/shadow_after also have shadow ledgers.
                catalog.commitInsert(tRealLedger, listOf(DucklakeWriteFragment("f2.parquet", 100L, 10L, 10L, emptyList())))
                val s2 = catalog.currentSnapshotId
                val f2Id = catalog.getDataFiles(tRealLedger, s2).single().dataFileId
                catalog.truncateTable("app", "real_ledger")
                catalog.commitInsert(tRealLedger, listOf(DucklakeWriteFragment("f3-live.parquet", 100L, 10L, 10L, emptyList())))
                val s3 = catalog.currentSnapshotId
                val f3Id = catalog.getDataFiles(tRealLedger, s3).single().dataFileId

                pgExec("CREATE TABLE cat_schema.ducklake_inlined_delete_$tRealLedger (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
                pgExec("INSERT INTO cat_schema.ducklake_inlined_delete_$tRealLedger VALUES ($f2Id, 7, $s2), ($f3Id, 9, $s3)")
                pgExec("CREATE TABLE shadow_before.ducklake_inlined_delete_$tRealLedger (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
                pgExec("INSERT INTO shadow_before.ducklake_inlined_delete_$tRealLedger VALUES ($f2Id, 999, 1)")
                pgExec("CREATE TABLE shadow_after.ducklake_inlined_delete_$tRealLedger (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
                pgExec("INSERT INTO shadow_after.ducklake_inlined_delete_$tRealLedger VALUES ($f2Id, 888, 1)")

                catalog.readSession {
                    assertThat(catalog.getInlinedFileDeletesBetweenPage(tNoLedger, 0, s3, null, 2)).isEmpty()
                    assertThat(catalog.getInlinedFileDeletesBetweenPage(tShadowAfterOnly, 0, s3, null, 2)).isEmpty()
                    val expected = listOf(DucklakeInlinedFileDelete(f2Id, 7, s2), DucklakeInlinedFileDelete(f3Id, 9, s3))
                        .sortedBy { it.dataFileId }
                    val first = catalog.getInlinedFileDeletesBetweenPage(tRealLedger, 0, s3, null, 1).single()
                    assertThat(first).isEqualTo(expected[0])
                    val after = DucklakeInlinedFileDeleteCursor(first.dataFileId, first.position, first.snapshotId)
                    assertThat(catalog.getInlinedFileDeletesBetweenPage(tRealLedger, 0, s3, after, 1))
                        .containsExactly(expected[1])
                }

                // Expire snapshots with 0 budget first, then run ExpiredObjectCollector with RecordingMetadata to inspect SQL.
                val expirable = catalog.listExpirableSnapshots(null, null).filter { it < s3 }.toSet()
                assertThat(catalog.expireSnapshots(expirable, 0).cleanupComplete).isFalse()

                val tx = object : MaintenanceTransactions {
                    override fun <T> inTransaction(operation: String, action: (DSLContext) -> T): T =
                        DriverManager.getConnection(searchPathUrl, server.getUser(), server.getPassword()).use { conn ->
                            conn.autoCommit = false
                            val ctx = catalog.forConnection(conn)
                            try {
                                action(ctx).also { conn.commit() }
                            } catch (e: Exception) {
                                conn.rollback()
                                throw e
                            }
                        }

                    override fun autocommit(action: (DSLContext) -> Unit) {
                        DriverManager.getConnection(searchPathUrl, server.getUser(), server.getPassword()).use { conn ->
                            conn.autoCommit = true
                            action(catalog.forConnection(conn))
                        }
                    }
                }
                val recorder = RecordingMetadata(DirectMetadataQuery())
                assertThat(ExpiredObjectCollector(10, null, tx, recorder).runCatalogWide()).isTrue()

                // Dead data files removed from cat_schema; live file preserved.
                assertThat(catalog.getDataFiles(tNoLedger, s3)).isEmpty()
                assertThat(catalog.getDataFiles(tShadowAfterOnly, s3)).isEmpty()
                assertThat(catalog.getDataFiles(tRealLedger, s3).map { it.dataFileId }).containsExactly(f3Id)

                // Sub-case 1 & 2: none of the shadow ledgers for tables lacking a cat_schema ledger were touched.
                assertThat(pgScalar("SELECT count(*) FROM shadow_before.ducklake_inlined_delete_$tNoLedger")).isEqualTo(1L)
                assertThat(pgScalar("SELECT count(*) FROM shadow_after.ducklake_inlined_delete_$tNoLedger")).isEqualTo(1L)
                assertThat(pgScalar("SELECT count(*) FROM shadow_after.ducklake_inlined_delete_$tShadowAfterOnly"))
                    .isEqualTo(1L)

                // Sub-case 3: ONLY cat_schema's dead f2 row was deleted; live f3 row and both shadows survived intact.
                assertThat(pgScalar("SELECT count(*) FROM cat_schema.ducklake_inlined_delete_$tRealLedger WHERE file_id = $f2Id"))
                    .isZero()
                assertThat(pgScalar("SELECT count(*) FROM cat_schema.ducklake_inlined_delete_$tRealLedger WHERE file_id = $f3Id"))
                    .isEqualTo(1L)
                assertThat(pgScalar("SELECT count(*) FROM shadow_before.ducklake_inlined_delete_$tRealLedger")).isEqualTo(1L)
                assertThat(pgScalar("SELECT count(*) FROM shadow_after.ducklake_inlined_delete_$tRealLedger")).isEqualTo(1L)

                // Verify jOOQ rendered the actual schema qualification on DELETE (not stripped by withRenderSchema(false)).
                assertThat(
                    recorder.mutations.any {
                        it.contains("\"cat_schema\".\"ducklake_inlined_delete_$tRealLedger\"")
                    },
                ).isTrue()
                assertThat(recorder.mutations.none { it.contains("ducklake_inlined_delete_$tNoLedger") }).isTrue()
                assertThat(recorder.mutations.none { it.contains("ducklake_inlined_delete_$tShadowAfterOnly") }).isTrue()
            }
        }
    }

    @Test
    fun duckDbSearchPathShadowLedgersAreNeverDeletedAndActualCatalogLedgerIsQualified(@TempDir directory: Path) {
        val file = directory.resolve("lake.db")
        NativeDucklake("ducklake:$file", directory.resolve("data"), version = "1.0").withConnection { }
        val url = "jdbc:duckdb:$file"
        JdbcDucklakeCatalog(DucklakeCatalogConfig().apply { catalogDatabaseUrl = url }).use { catalog ->
            exec(url, "CREATE SCHEMA shadow_before")
            exec(url, "CREATE SCHEMA shadow_after")
            exec(
                url,
                "INSERT INTO ducklake_snapshot (snapshot_id, snapshot_time, schema_version, next_catalog_id, next_file_id) " +
                    "SELECT range, CURRENT_TIMESTAMP, 0, 100, 100 FROM range(1, 11)",
            )
            exec(
                url,
                "INSERT INTO ducklake_table (table_id, schema_id, begin_snapshot, end_snapshot, path, path_is_relative) " +
                    "VALUES (20, 0, 1, NULL, 't20/', true), (21, 0, 1, NULL, 't21/', true)",
            )
            exec(
                url,
                "INSERT INTO ducklake_data_file (data_file_id, table_id, begin_snapshot, end_snapshot, path, path_is_relative, file_format) VALUES " +
                    "(1, 20, 1, 5, 'd1.parquet', true, 'parquet'), " +
                    "(2, 21, 1, 5, 'd2.parquet', true, 'parquet')",
            )
            // Table 20 has NO ledger in main, only shadow ledgers before and after main on search_path.
            exec(url, "CREATE TABLE shadow_before.ducklake_inlined_delete_20 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
            exec(url, "INSERT INTO shadow_before.ducklake_inlined_delete_20 VALUES (1, 0, 2)")
            exec(url, "CREATE TABLE shadow_after.ducklake_inlined_delete_20 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
            exec(url, "INSERT INTO shadow_after.ducklake_inlined_delete_20 VALUES (1, 0, 2)")

            // Table 21 HAS a real ledger in main AND a shadow ledger ahead of main on search_path.
            exec(url, "CREATE TABLE main.ducklake_inlined_delete_21 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
            exec(url, "INSERT INTO main.ducklake_inlined_delete_21 VALUES (2, 7, 2)")
            exec(url, "CREATE TABLE shadow_before.ducklake_inlined_delete_21 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
            exec(url, "INSERT INTO shadow_before.ducklake_inlined_delete_21 VALUES (2, 999, 2)")

            assertThat(catalog.expireSnapshots((1L..9L).toSet(), 0).cleanupComplete).isFalse()

            val tx = object : MaintenanceTransactions {
                override fun <T> inTransaction(operation: String, action: (DSLContext) -> T): T =
                    DriverManager.getConnection(url).use { conn ->
                        conn.createStatement().use { it.execute("SET search_path = 'shadow_before,main,shadow_after'") }
                        conn.autoCommit = false
                        val ctx = catalog.forConnection(conn)
                        try {
                            action(ctx).also { conn.commit() }
                        } catch (e: Exception) {
                            conn.rollback()
                            throw e
                        }
                    }

                override fun autocommit(action: (DSLContext) -> Unit) {
                    DriverManager.getConnection(url).use { conn ->
                        conn.autoCommit = true
                        action(catalog.forConnection(conn))
                    }
                }
            }
            val recorder = RecordingMetadata(DirectMetadataQuery())
            assertThat(ExpiredObjectCollector(10, null, tx, recorder).runCatalogWide()).isTrue()

            assertThat(scalar(url, "SELECT count(*) FROM shadow_before.ducklake_inlined_delete_20")).isEqualTo(1L)
            assertThat(scalar(url, "SELECT count(*) FROM shadow_after.ducklake_inlined_delete_20")).isEqualTo(1L)
            assertThat(scalar(url, "SELECT count(*) FROM main.ducklake_inlined_delete_21")).isZero()
            assertThat(scalar(url, "SELECT count(*) FROM shadow_before.ducklake_inlined_delete_21")).isEqualTo(1L)
            assertThat(
                recorder.mutations.any { it.contains("\"main\".\"ducklake_inlined_delete_21\"") },
            ).isTrue()
            assertThat(recorder.mutations.none { it.contains("ducklake_inlined_delete_20") }).isTrue()
        }
    }

    private fun exec(url: String, sql: String) {
        DriverManager.getConnection(url).use { c ->
            c.createStatement().use { it.execute(sql) }
        }
    }

    private fun scalar(url: String, sql: String): Long = DriverManager.getConnection(url).use { c ->
        c.createStatement().use { s -> s.executeQuery(sql).use { r -> r.next(); r.getLong(1) } }
    }

    private class RecordingMetadata(private val delegate: MetadataQuery) : MetadataQuery by delegate {
        val fetchSql = mutableListOf<String>()
        val mutations = mutableListOf<String>()

        override fun <R : Record> fetchOne(dsl: DSLContext, query: ResultQuery<R>): R? {
            fetchSql += dsl.renderInlined(query)
            return delegate.fetchOne(dsl, query)
        }

        override fun <T> fetch(dsl: DSLContext, query: ResultQuery<*>, mapper: RecordMapper<in Record, T>): List<T> {
            fetchSql += dsl.renderInlined(query)
            return delegate.fetch(dsl, query, mapper)
        }

        override fun execute(dsl: DSLContext, mutation: Query): Int {
            mutations += dsl.renderInlined(mutation)
            return delegate.execute(dsl, mutation)
        }
    }
}
