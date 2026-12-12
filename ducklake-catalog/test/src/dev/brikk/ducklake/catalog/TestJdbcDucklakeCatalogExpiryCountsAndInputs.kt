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
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.jooq.DSLContext
import org.jooq.Query
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager

/**
 * Verifies `expireSnapshots` actual committed counts (including incomplete cleanup), stale/nonexistent
 * and negative input handling, latest-snapshot safety, and chunked snapshot-ID sets.
 */
internal class TestJdbcDucklakeCatalogExpiryCountsAndInputs {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })
    @Nested inner class MySql : Contract({ LegacyWriteFixture.MySql() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun staleAndNonexistentIdsReportActualDeletedCountAndPreserveLatestAndHistory() {
            fixture().use { f ->
            f.seed()
            f.reader().use { c ->
                c.createSchema("exp_s1")
                val s1 = c.currentSnapshotId
                c.createSchema("exp_s2")
                val s2 = c.currentSnapshotId
                c.createSchema("exp_s3")
                val s3 = c.currentSnapshotId
                c.createSchema("exp_latest")
                val latest = c.currentSnapshotId
                val historyBefore = c.listSnapshotChanges()

                // Negative snapshot IDs fail before any mutation.
                assertThatThrownBy { c.expireSnapshots(setOf(-1L)) }
                    .isInstanceOf(IllegalArgumentException::class.java)
                assertThatThrownBy { c.expireSnapshots(setOf(s1, -5L)) }
                    .isInstanceOf(IllegalArgumentException::class.java)
                assertThat(c.getSnapshot(s1)).isNotNull()

                // Latest snapshot mixed with valid/stale/nonexistent IDs fails before any mutation.
                assertThatThrownBy { c.expireSnapshots(setOf(s1, latest, 99999L)) }
                    .isInstanceOf(IllegalArgumentException::class.java)
                    .hasMessageContaining("latest snapshot")
                assertThat(c.getSnapshot(s1)).isNotNull()
                assertThat(c.getSnapshot(latest)).isNotNull()

                // Valid ID + nonexistent future ID deletes only the valid row.
                val first = c.expireSnapshots(setOf(s1, 99999L))
                assertThat(first).isEqualTo(ExpireSnapshotsResult(1, 0, true))
                assertThat(c.getSnapshot(s1)).isNull()
                assertThat(c.getSnapshot(s2)).isNotNull()

                // Re-expiring already-expired ID + nonexistent future ID is an idempotent no-op with count 0.
                val repeat = c.expireSnapshots(setOf(s1, 88888L))
                assertThat(repeat).isEqualTo(ExpireSnapshotsResult(0, 0, true))

                // Mix of stale (s1), valid (s2), and nonexistent (77777L) reports 1.
                val mixed = c.expireSnapshots(setOf(s1, s2, 77777L))
                assertThat(mixed).isEqualTo(ExpireSnapshotsResult(1, 0, true))
                assertThat(c.getSnapshot(s2)).isNull()
                assertThat(c.getSnapshot(s3)).isNotNull()
                assertThat(c.getSnapshot(latest)).isNotNull()

                // Conflict history is preserved intact across all calls.
                assertThat(c.listSnapshotChanges()).isEqualTo(historyBefore)
            }
            }
        }
    }

    @Test
    fun incompleteCleanupExceptionReportsActualCommittedExpiredCount(@TempDir directory: Path) {
        val file = directory.resolve("lake.db")
        NativeDucklake("ducklake:$file", directory.resolve("data"), version = "1.0").withConnection { }
        val url = "jdbc:duckdb:$file"
        JdbcDucklakeCatalog(DucklakeCatalogConfig().apply { catalogDatabaseUrl = url }).use { catalog ->
            exec(url, "INSERT INTO ducklake_snapshot (snapshot_id, snapshot_time, schema_version, next_catalog_id, " +
                "next_file_id) SELECT range, CURRENT_TIMESTAMP, 0, 100, 100 FROM range(1, 11)")
            exec(url, "INSERT INTO ducklake_table (table_id, schema_id, begin_snapshot, end_snapshot, path, path_is_relative) " +
                "VALUES (20, 0, 1, NULL, 'live/', true)")
            exec(url, "INSERT INTO ducklake_data_file (data_file_id, table_id, begin_snapshot, end_snapshot, path, " +
                "path_is_relative, file_format) VALUES (1, 20, 1, 5, 'dead.parquet', true, 'parquet')")

            // Expire snapshot 1 first so it becomes stale.
            assertThat(catalog.expireSnapshots(setOf(1L), 0).expiredSnapshotCount).isEqualTo(1)

            // Park the deletion queue so Phase 2 fails after Phase 1 commits.
            exec(url, "ALTER TABLE ducklake_files_scheduled_for_deletion RENAME TO parked_queue")
            val failure = catchThrowableOfType(DucklakeExpiryCleanupIncompleteException::class.java) {
                catalog.expireSnapshots(setOf(1L, 2L, 3L, 4L, 9999L))
            }
            assertThat(failure).isNotNull()
            assertThat(failure.expiredSnapshotCount).isEqualTo(3)
            assertThat(failure.scheduledFileCount).isEqualTo(0)
            assertThat(catalog.getSnapshot(2L)).isNull()
            assertThat(catalog.getSnapshot(4L)).isNull()
            assertThat(catalog.getSnapshot(5L)).isNotNull()
            assertThat(catalog.getSnapshot(10L)).isNotNull()

            exec(url, "ALTER TABLE parked_queue RENAME TO ducklake_files_scheduled_for_deletion")
            val finish = catalog.cleanUpExpiredObjects(Int.MAX_VALUE)
            assertThat(finish).isEqualTo(ExpireSnapshotsResult(0, 1, true))
        }
    }

    @Test
    fun largeSnapshotSetsChunkSafelyAndRejectLatestBeforeMutatingAnyChunk(@TempDir directory: Path) {
        val file = directory.resolve("lake.db")
        NativeDucklake("ducklake:$file", directory.resolve("data"), version = "1.0").withConnection { }
        val url = "jdbc:duckdb:$file"
        JdbcDucklakeCatalog(DucklakeCatalogConfig().apply { catalogDatabaseUrl = url }).use { catalog ->
            exec(url, "INSERT INTO ducklake_snapshot (snapshot_id, snapshot_time, schema_version, next_catalog_id, " +
                "next_file_id) SELECT range, CURRENT_TIMESTAMP, 0, 100, 100 FROM range(1, 1301)")
            assertThat(catalog.currentSnapshotId).isEqualTo(1300L)

            val querySet = (1L..1300L).toSet() + setOf(5000L, 5001L)
            assertThat(catalog.listExpirableSnapshots(null, querySet))
                .containsExactlyElementsOf((1L..1299L).toList())

            // Latest snapshot in a multi-chunk set must reject without deleting earlier chunks.
            assertThatThrownBy { catalog.expireSnapshots((1L..1300L).toSet()) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("latest snapshot")
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_snapshot")).isEqualTo(1301L)

            // Multi-chunk expiry with nonexistent future IDs reports exact deleted count.
            val first = catalog.expireSnapshots((1L..1200L).toSet() + setOf(9000L, 9001L), 0)
            assertThat(first.expiredSnapshotCount).isEqualTo(1200)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_snapshot")).isEqualTo(101L)

            // Overlapping multi-chunk expiry (1200 stale + 50 live + 2 nonexistent) reports only 50.
            val second = catalog.expireSnapshots((1L..1250L).toSet() + setOf(9000L, 9001L), 0)
            assertThat(second.expiredSnapshotCount).isEqualTo(50)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_snapshot")).isEqualTo(51L)
            assertThat(catalog.getSnapshot(1300L)).isNotNull()
        }
    }

    @Test
    fun snapshotDeleteStatementsAreChunkedAndGuardedBelowMaxSnapshot(@TempDir directory: Path) {
        val file = directory.resolve("lake.db")
        NativeDucklake("ducklake:$file", directory.resolve("data"), version = "1.0").withConnection { }
        val url = "jdbc:duckdb:$file"
        JdbcDucklakeCatalog(DucklakeCatalogConfig().apply { catalogDatabaseUrl = url }).use { catalog ->
            exec(url, "INSERT INTO ducklake_snapshot (snapshot_id, schema_version, next_catalog_id, next_file_id) " +
                "SELECT range, 0, 100, 100 FROM range(1, 1101)")
            val executedSql = mutableListOf<String>()
            val delegate = DirectMetadataQuery()
            val recording = object : MetadataQuery by delegate {
                override fun execute(dsl: DSLContext, mutation: Query): Int {
                    executedSql += dsl.renderInlined(mutation)
                    return delegate.execute(dsl, mutation)
                }
            }
            DriverManager.getConnection(url).use { conn ->
                val ctx = catalog.forConnection(conn)
                // 1050 candidates < maxId (1100) + 1 future ID (1101) -> 3 chunks (512, 512, 26), never touching 1100+.
                val deleted = JdbcDucklakeCatalog.deleteSnapshotRows(
                    ctx,
                    recording,
                    (1L..1050L).toSet() + setOf(1100L, 1101L),
                    1100L,
                )
                assertThat(deleted).isEqualTo(1050)
            }
            assertThat(executedSql).hasSize(3)
            executedSql.forEach { sql ->
                assertThat(sql).contains("snapshot_id < 1100")
                assertThat(sql).doesNotContain("1101")
            }
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_snapshot WHERE snapshot_id = 1100")).isEqualTo(1L)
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
}
