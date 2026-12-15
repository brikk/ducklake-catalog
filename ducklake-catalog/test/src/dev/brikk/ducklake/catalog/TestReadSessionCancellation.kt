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
import org.jooq.exception.DataAccessException
import org.jooq.ExecuteContext
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.sql.SQLFeatureNotSupportedException
import java.sql.PreparedStatement
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

class TestReadSessionCancellation {
    @Test
    fun cachedRowCountsStillHonorCancellationAndTheNextSessionRecovers() {
        LegacyWriteFixture.Postgres().use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER); INSERT INTO lake.t VALUES(1)")
            f.reader().use { c ->
                val snapshot = c.currentSnapshotId
                val table = c.getTable("main", "t", snapshot)!!.tableId
                val control = DucklakeReadSessionControl(30)
                assertThatThrownBy {
                    c.readSession(control, Supplier {
                        assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(1)
                        assertThat(control.cancel()).isFalse()
                        assertThatThrownBy { c.getLiveRowCount(table, snapshot) }
                            .isInstanceOf(CancellationException::class.java)
                    })
                }.isInstanceOf(CancellationException::class.java)
                c.readSession(Supplier { assertThat(c.getLiveRowCount(table, snapshot)).isEqualTo(1) })
            }
        }
    }

    @Test
    fun controlsRequirePositiveBoundedTimeoutsAndAreSingleUse() {
        for (seconds in listOf(-1, 0, 3601)) {
            assertThatThrownBy { DucklakeReadSessionControl(seconds) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        Spec11PostgresFixture().use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER); INSERT INTO lake.t VALUES(1)")
            f.reader(maxConnections = 1).use { c ->
                val control = DucklakeReadSessionControl(30)
                assertThat(control.cancel()).isFalse()
                assertThat(control.isCancelled).isTrue()
                assertThatThrownBy { c.readSession(control, Supplier { c.currentSnapshotId }) }
                    .isInstanceOf(CancellationException::class.java)
                assertThatThrownBy { c.readSession(control, Supplier { c.currentSnapshotId }) }
                    .isInstanceOf(IllegalStateException::class.java)
                val second = DucklakeReadSessionControl(30)
                assertThatThrownBy {
                        c.readSession(
                            second,
                            Supplier {
                                val snapshot = c.currentSnapshotId
                                assertThat(c.readSession(second, Supplier { c.currentSnapshotId })).isEqualTo(snapshot)
                                assertThat(c.readSession(Supplier { c.currentSnapshotId })).isEqualTo(snapshot)
                                assertThatThrownBy {
                                        c.readSession(DucklakeReadSessionControl(30), Supplier { c.currentSnapshotId })
                                    }
                                    .isInstanceOf(IllegalArgumentException::class.java)
                                assertThat(second.cancel())
                                    .isFalse() // A completed statement must already be unpublished.
                                Unit
                            },
                        )
                    }
                    .isInstanceOf(CancellationException::class.java)
                assertThat(second.cancel())
                    .isFalse() // Must not cancel a statement subsequently using the pooled connection.
                val failure = IllegalStateException("original caller failure")
                assertThatThrownBy {
                        c.readSession(
                            DucklakeReadSessionControl(30),
                            Supplier {
                                c.currentSnapshotId
                                throw failure
                            },
                        )
                    }
                    .isSameAs(failure)
                c.readSession(Supplier { assertThat(c.getTable("main", "t", c.currentSnapshotId)).isNotNull() })
            }
        }
    }

    @Test
    fun unsupportedJdbcTimeoutCannotSilentlyBecomeAnUnboundedQuery() {
        val control = DucklakeReadSessionControl(30)
        control.claim()
        val statement =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PreparedStatement::class.java)) { _, method, _ ->
                if (method.name == "setQueryTimeout") throw SQLFeatureNotSupportedException("test unsupported timeout")
                null
            } as PreparedStatement
        val context =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ExecuteContext::class.java)) { _, method, _ ->
                if (method.name == "statement") statement else null
            } as ExecuteContext
        assertThatThrownBy { control.listener().executeStart(context) }
            .isInstanceOf(SQLFeatureNotSupportedException::class.java)
            .hasMessageContaining("unsupported timeout")
        control.finish()
        assertThat(control.cancel()).isFalse()
    }

    @Test
    fun postgresStatementCancelStopsTheActualLockedQueryBeforeTheFixtureUnlocksAndPoolRecovers() {
        lockedQuery(cancel = true)
    }

    @Test
    fun postgresJdbcTimeoutStopsTheActualLockedQueryBeforeTheFixtureUnlocksAndPoolRecovers() {
        lockedQuery(cancel = false)
    }

    @Test
    fun postgresLegacyInlinePagesCancelBlockedStatementsAndReleaseTheirSession() {
        Spec11PostgresFixture(formatVersion = "1.0").use { f ->
            f.native(
                "CALL lake.set_option('data_inlining_row_limit',0); CREATE TABLE lake.t(i INTEGER); " +
                    "INSERT INTO lake.t VALUES(1),(2); CALL lake.set_option('data_inlining_row_limit',10); " +
                    "INSERT INTO lake.t VALUES(3); DELETE FROM lake.t WHERE i=2"
            )
            f.reader(enableFinal11Reads = false, maxConnections = 1).use { c ->
                val snapshot = c.currentSnapshotId
                val table = c.getTable("main", "t", snapshot)!!.tableId
                val version = c.getInlinedDataInfos(table, snapshot).single().schemaVersion
                val ids = c.getTableColumns(table, snapshot).map { it.columnId }
                val changes = InlinedDataTables.tableName(table, version)
                val deletes = "ducklake_inlined_delete_$table"
                assertBlockedRead(f, c, cancel = true, relation = changes) {
                    c.getInlinedChangesBetweenDecodedPage(table, version, 0, snapshot, ids, null, 1)
                }
                assertBlockedRead(f, c, cancel = true, relation = deletes) {
                    c.getInlinedFileDeletesBetweenPage(table, 0, snapshot, null, 1)
                }
                c.readSession(Supplier {
                    assertThat(c.getInlinedChangesBetweenDecodedPage(table, version, 0, snapshot, ids, null, 1)).hasSize(1)
                    assertThat(c.getInlinedFileDeletesBetweenPage(table, 0, snapshot, null, 1)).hasSize(1)
                })
            }
        }
    }

    @Test
    fun mysqlActiveFilePagesHonorCancellationAndDeadlineBeforeUnlockAndRecover() {
        Spec11MySqlFixture().use { f ->
            f.native("CREATE TABLE lake.t AS SELECT i FROM range(10000) r(i)", version = "1.0")
            val config = f.readerConfig().apply {
                enableFinal11Reads = false
                maxCatalogConnections = 1
            }
            JdbcDucklakeCatalog(config).use { c ->
                val snapshot = c.currentSnapshotId
                val table = c.getTable("main", "t", snapshot)!!.tableId
                fun page(control: DucklakeReadSessionControl) =
                    c.readSession(control, Supplier { c.getDataFilesPage(table, snapshot, null, 1) })

                val expected = page(DucklakeReadSessionControl(30))
                assertThat(expected).hasSize(1)
                for (cancel in listOf(true, false)) {
                    assertBlockedMySqlRead(f, config, cancel) { page(it) }
                    assertThat(page(DucklakeReadSessionControl(30))).isEqualTo(expected)
                }
            }
        }
    }

    private fun assertBlockedMySqlRead(
        f: Spec11MySqlFixture,
        config: DucklakeCatalogConfig,
        cancel: Boolean,
        read: (DucklakeReadSessionControl) -> Unit,
    ) {
        val control = DucklakeReadSessionControl(if (cancel) 30 else 5)
        val executor = Executors.newSingleThreadExecutor()
        try {
            java.sql.DriverManager.getConnection(
                config.catalogDatabaseUrl, config.catalogDatabaseUser, config.catalogDatabasePassword,
            ).use { lock ->
                lock.createStatement().use { it.execute("LOCK TABLES ducklake_data_file WRITE") }
                val query = executor.submit { read(control) }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                while (!query.isDone && System.nanoTime() < deadline && !mysqlPageWaiting(f)) {
                    TimeUnit.MILLISECONDS.sleep(25)
                }
                assertThat(mysqlPageWaiting(f)).isTrue()
                if (cancel) assertThat(control.cancel()).isTrue()
                assertThatThrownBy { query.get(10, TimeUnit.SECONDS) }
                    .isInstanceOf(ExecutionException::class.java)
                    .hasCauseInstanceOf(DataAccessException::class.java)
                assertThat(mysqlPageWaiting(f)).isFalse()
            }
        } finally {
            executor.shutdownNow()
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
        }
    }

    private fun mysqlPageWaiting(f: Spec11MySqlFixture): Boolean = f.rows(
        "SELECT COUNT(*) FROM information_schema.processlist WHERE id <> CONNECTION_ID() " +
            "AND db = DATABASE() AND state LIKE 'Waiting for table%' AND info LIKE '%ducklake_data_file%'",
    ).single().single() != "0"

    private fun lockedQuery(cancel: Boolean) {
        Spec11PostgresFixture().use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER); INSERT INTO lake.t VALUES(7)")
            f.reader(maxConnections = 1).use { c ->
                val before = c.readSession(Supplier { c.currentSnapshotId })
                assertBlockedRead(f, c, cancel)
                c.readSession(Supplier {
                    assertThat(c.currentSnapshotId).isEqualTo(before)
                    assertThat(c.getTable("main", "t", before)).isNotNull()
                })
            }
        }
    }

    private fun assertBlockedRead(
        f: Spec11PostgresFixture,
        c: JdbcDucklakeCatalog,
        cancel: Boolean,
        relation: String = "ducklake_snapshot",
        read: () -> Any = { c.currentSnapshotId },
    ) {
        f.metadataConnection().use { lock ->
            lock.autoCommit = false
            lock.createStatement().use { it.execute("LOCK TABLE $relation IN ACCESS EXCLUSIVE MODE") }
            val executor = Executors.newSingleThreadExecutor()
            val control = DucklakeReadSessionControl(if (cancel) 30 else 3)
            try {
                val query = executor.submit<Any> { c.readSession(control, Supplier { read() }) }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                var waiting = false
                while (System.nanoTime() < deadline && !waiting) {
                    waiting = waitingQueries(f, relation) > 0
                    if (!waiting) TimeUnit.MILLISECONDS.sleep(20)
                }
                assertThat(waiting).isTrue()
                if (cancel) assertThat(control.cancel()).isTrue()
                assertThatThrownBy { query.get(6, TimeUnit.SECONDS) }.isInstanceOf(ExecutionException::class.java)
                    .hasCauseInstanceOf(DataAccessException::class.java)
                // The lock is STILL HELD: completion must come from actual cancel/timeout, not fixture release.
                assertThat(waitingQueries(f, relation)).isZero()
            } finally {
                lock.rollback()
                executor.shutdownNow()
                assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
            }
        }
    }

    private fun waitingQueries(f: Spec11PostgresFixture, relation: String): Long = f.rows(
        "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() " +
            "AND wait_event_type='Lock' AND query LIKE '%$relation%'",
    ).single().single()!!.toLong()
}
