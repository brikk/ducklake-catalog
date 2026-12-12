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

/**
 * Verifies bounded, resumable, NULL-safe metadata maintenance across views, macros, tags,
 * orphaned name mappings, dead schemas, and chunked scheduled-file row removal.
 */
internal class TestJdbcDucklakeCatalogBoundedMetadataMaintenance {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })
    @Nested inner class MySql : Contract({ LegacyWriteFixture.MySql() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun zeroBudgetDefersMetadataCleanupAndResumableCleanupHandlesNullOrphansAndReferencedSchemas() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    // Create snapshots so we have a closed dead interval [s1, s2) with no surviving snapshot.
                    c.createSchema("live_s")
                    val liveSchema = c.getSchema("live_s", c.currentSnapshotId)!!
                    c.createTable("live_s", "live_t", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val liveTable = c.getTable("live_s", "live_t", c.currentSnapshotId)!!

                    c.createSchema("drop_me")
                    val s1 = c.currentSnapshotId
                    val droppedSchema = c.getSchema("drop_me", s1)!!
                    c.dropSchema("drop_me")
                    val s2 = c.currentSnapshotId
                    c.createSchema("marker_latest")
                    val latest = c.currentSnapshotId
                    val historyBefore = c.listSnapshotChanges()

                    // Seed dead and live metadata objects across all catalog-wide metadata categories:
                    // - 2 dead views + 1 live view (positional VALUES avoids MySQL reserved column name `sql`)
                    f.metadata(
                        "INSERT INTO ducklake_view VALUES " +
                            "(7001, '00000000-0000-0000-0000-000000007001', $s1, $s2, ${droppedSchema.schemaId}, 'dv1', 'duckdb', 'SELECT 1', ''), " +
                            "(7002, '00000000-0000-0000-0000-000000007002', $s1, $s2, ${droppedSchema.schemaId}, 'dv2', 'duckdb', 'SELECT 2', ''), " +
                            "(7003, '00000000-0000-0000-0000-000000007003', $s1, NULL, ${liveSchema.schemaId}, 'lv1', 'duckdb', 'SELECT 3', '')",
                    )
                    // - 2 dead macros (+ impl + params) + 1 live macro
                    f.metadata(
                        "INSERT INTO ducklake_macro VALUES " +
                            "(${droppedSchema.schemaId}, 7101, 'dm1', $s1, $s2), " +
                            "(${droppedSchema.schemaId}, 7102, 'dm2', $s1, $s2), " +
                            "(${liveSchema.schemaId}, 7103, 'lm1', $s1, NULL)",
                    )
                    f.metadata(
                        "INSERT INTO ducklake_macro_impl VALUES " +
                            "(7101, 1, 'duckdb', 'x + 1', 'scalar'), " +
                            "(7102, 1, 'duckdb', 'x + 2', 'scalar'), " +
                            "(7103, 1, 'duckdb', 'x + 3', 'scalar')",
                    )
                    f.metadata(
                        "INSERT INTO ducklake_macro_parameters VALUES " +
                            "(7101, 1, 0, 'x', 'int32', NULL, NULL), " +
                            "(7102, 1, 0, 'x', 'int32', NULL, NULL), " +
                            "(7103, 1, 0, 'x', 'int32', NULL, NULL)",
                    )
                    // - 2 dead tags + 1 live tag (positional VALUES avoids MySQL reserved column name `key`)
                    f.metadata(
                        "INSERT INTO ducklake_tag VALUES " +
                            "(${liveTable.tableId}, $s1, $s2, 'comment', 'old1'), " +
                            "(${liveTable.tableId}, $s2, $latest, 'comment', 'still_live'), " +
                            "(${droppedSchema.schemaId}, $s1, $s2, 'comment', 'old2')",
                    )
                    // - Live column mapping + a NULL mapping_id row (traps SQL NOT IN!) + 2 orphan name mappings + 1 live name mapping
                    f.metadata(
                        "INSERT INTO ducklake_column_mapping (mapping_id, table_id, type) VALUES " +
                            "(8001, ${liveTable.tableId}, 'map_by_name'), " +
                            "(NULL, ${liveTable.tableId}, 'map_by_name')",
                    )
                    f.metadata(
                        "INSERT INTO ducklake_name_mapping (mapping_id, column_id, source_name, target_field_id, parent_column, is_partition) VALUES " +
                            "(8001, 1, 'id', 1, NULL, false), " +
                            "(8002, 1, 'orphan1', 1, NULL, false), " +
                            "(8003, 1, 'orphan2', 1, NULL, false)",
                    )
                    // - A dead schema that is STILL referenced by a surviving table row (must NOT be deleted and must NOT starve later dead schemas)
                    val referencedDeadSchemaId = 500001L
                    val removableDeadSchemaId = 500002L
                    f.metadata(
                        "INSERT INTO ducklake_schema (schema_id, schema_uuid, begin_snapshot, end_snapshot, schema_name, path, path_is_relative) VALUES " +
                            "($referencedDeadSchemaId, '00000000-0000-0000-0000-000000500001', $s1, $s2, 'ref_dead', 'ref_dead/', true), " +
                            "($removableDeadSchemaId, '00000000-0000-0000-0000-000000500002', $s1, $s2, 'free_dead', 'free_dead/', true)",
                    )
                    f.metadata(
                        "INSERT INTO ducklake_table (table_id, table_uuid, begin_snapshot, end_snapshot, schema_id, table_name, path, path_is_relative) VALUES " +
                            "(500010, '00000000-0000-0000-0000-000000500010', $s1, NULL, $referencedDeadSchemaId, 'pin', 'pin/', true)",
                    )

                    // Expire s1 with maxCleanupFiles = 0: must defer ALL metadata cleanup (0 dead tables/files exist!).
                    val zeroResult = c.expireSnapshots(setOf(s1), 0)
                    assertThat(zeroResult).isEqualTo(ExpireSnapshotsResult(1, 0, false))
                    assertThat(c.cleanUpExpiredObjects(0)).isEqualTo(ExpireSnapshotsResult(0, 0, false))
                    assertThat(c.getNameMaps(setOf(8001L, 8002L, 8003L)).keys)
                        .containsExactlyInAnyOrder(8001L, 8002L, 8003L)
                    assertThat(c.getSchema("free_dead", s1)).isNotNull()
                    assertThat(c.getSchema("drop_me", s1)).isNotNull()
                    assertThat(c.getView("drop_me", "dv1", s1)).isNotNull()
                    assertThat(c.getTableComment(liveTable.tableId, s1)).isEqualTo("old1")

                    // Resume in small steps (budget = 2): must make steady progress and converge to cleanupComplete = true.
                    var rounds = 0
                    while (true) {
                        val step = c.cleanUpExpiredObjects(2)
                        assertThat(step.scheduledFileCount).isZero()
                        rounds++
                        if (step.cleanupComplete) break
                        check(rounds < 50) { "metadata cleanup did not converge (possible starvation on referenced schema)" }
                    }
                    assertThat(rounds).isGreaterThan(2)

                    // Idempotent once complete (even with budget 0).
                    assertThat(c.cleanUpExpiredObjects(0)).isEqualTo(ExpireSnapshotsResult(0, 0, true))
                    assertThat(c.cleanUpExpiredObjects(10)).isEqualTo(ExpireSnapshotsResult(0, 0, true))

                    // Verify live objects, referenced dead schema, and conflict history survived; dead/orphan objects are gone.
                    assertThat(c.getNameMaps(setOf(8001L, 8002L, 8003L)).keys).containsExactly(8001L)
                    assertThat(c.getSchema("drop_me", s1)).isNull()
                    assertThat(c.getSchema("free_dead", s1)).isNull()
                    assertThat(c.getSchema("ref_dead", s1)).isNotNull()
                    assertThat(c.getView("drop_me", "dv1", s1)).isNull()
                    assertThat(c.getView("live_s", "lv1", latest)).isNotNull()
                    assertThat(c.getTableComment(liveTable.tableId, s1)).isNull()
                    assertThat(c.getTableComment(liveTable.tableId, s2)).isEqualTo("still_live")
                    assertThat(c.getSchema("live_s", latest)).isNotNull()
                    assertThat(c.getTableById(500010, latest)).isNotNull()
                    assertThat(c.listSnapshotChanges()).isEqualTo(historyBefore)
                }
            }
        }
    }

    @Test
    fun metadataMaintenanceQueriesAreSqlBoundedAndNullSafeAtScale(@TempDir directory: Path) {
        val file = directory.resolve("lake.db")
        NativeDucklake("ducklake:$file", directory.resolve("data"), version = "1.0").withConnection { }
        val url = "jdbc:duckdb:$file"
        JdbcDucklakeCatalog(DucklakeCatalogConfig().apply { catalogDatabaseUrl = url }).use { catalog ->
            exec(
                url,
                "INSERT INTO ducklake_snapshot (snapshot_id, snapshot_time, schema_version, next_catalog_id, next_file_id) " +
                    "SELECT range, CURRENT_TIMESTAMP, 0, 100000, 100000 FROM range(1, 20)",
            )
            exec(
                url,
                "INSERT INTO ducklake_table (table_id, table_uuid, begin_snapshot, end_snapshot, schema_id, table_name, path, path_is_relative) " +
                    "VALUES (20, '00000000-0000-0000-0000-000000000020', 1, NULL, 0, 'live', 'live/', true)",
            )
            // Seed 1,150 dead views, 1,150 dead macros, 1,150 dead tags (all on one object_id!),
            // 1,150 orphaned name mappings (with a NULL mapping_id in ducklake_column_mapping),
            // 20 referenced dead schemas (lower IDs) + 1,150 removable dead schemas (higher IDs).
            exec(
                url,
                "INSERT INTO ducklake_view (view_id, view_uuid, begin_snapshot, end_snapshot, schema_id, view_name, dialect, sql, column_aliases) " +
                    "SELECT range, '00000000-0000-0000-0000-' || lpad(range::VARCHAR, 12, '0'), 2, 5, 0, 'v' || range, 'duckdb', 'SELECT 1', '' FROM range(1, 1151)",
            )
            exec(
                url,
                "INSERT INTO ducklake_view (view_id, view_uuid, begin_snapshot, end_snapshot, schema_id, view_name, dialect, sql, column_aliases) " +
                    "VALUES (9000, '00000000-0000-0000-0000-000000009000', 2, NULL, 0, 'live_v', 'duckdb', 'SELECT 1', '')",
            )
            exec(
                url,
                "INSERT INTO ducklake_macro (schema_id, macro_id, macro_name, begin_snapshot, end_snapshot) " +
                    "SELECT 0, range, 'm' || range, 2, 5 FROM range(1, 1151)",
            )
            exec(
                url,
                "INSERT INTO ducklake_macro (schema_id, macro_id, macro_name, begin_snapshot, end_snapshot) VALUES (0, 9000, 'live_m', 2, NULL)",
            )
            exec(
                url,
                "INSERT INTO ducklake_macro_impl (macro_id, impl_id, dialect, sql, type) " +
                    "SELECT range, 1, 'duckdb', 'x', 'scalar' FROM range(1, 1151)",
            )
            exec(
                url,
                "INSERT INTO ducklake_macro_parameters (macro_id, impl_id, column_id, parameter_name, parameter_type, default_value, default_value_type) " +
                    "SELECT range, 1, 0, 'x', 'int32', NULL, NULL FROM range(1, 1151)",
            )
            // 1,150 dead tags sharing the same object_id=20 across snapshots [2..1151] (all < 19 except live tag).
            exec(
                url,
                "INSERT INTO ducklake_tag (object_id, begin_snapshot, end_snapshot, key, value) " +
                    "SELECT 20, 10000 + range, 10001 + range, 'comment', 'v' || range FROM range(1, 1151)",
            )
            exec(
                url,
                "INSERT INTO ducklake_tag (object_id, begin_snapshot, end_snapshot, key, value) VALUES (20, 2, NULL, 'comment', 'live')",
            )
            exec(
                url,
                "INSERT INTO ducklake_column_mapping (mapping_id, table_id, type) VALUES (9000, 20, 'map_by_name'), (NULL, 20, 'map_by_name')",
            )
            exec(
                url,
                "INSERT INTO ducklake_name_mapping (mapping_id, column_id, source_name, target_field_id, parent_column, is_partition) " +
                    "SELECT range, 1, 'c' || range, 1, NULL, false FROM range(1, 1151)",
            )
            exec(
                url,
                "INSERT INTO ducklake_name_mapping (mapping_id, column_id, source_name, target_field_id, parent_column, is_partition) " +
                    "VALUES (9000, 1, 'live_c', 1, NULL, false)",
            )
            // 20 referenced dead schemas (1..20) + 1,150 removable dead schemas (101..1250).
            exec(
                url,
                "INSERT INTO ducklake_schema (schema_id, schema_uuid, begin_snapshot, end_snapshot, schema_name, path, path_is_relative) " +
                    "SELECT range, '00000000-0000-0000-0001-' || lpad(range::VARCHAR, 12, '0'), 2, 5, 'rs' || range, 'rs' || range || '/', true FROM range(1, 21)",
            )
            exec(
                url,
                "INSERT INTO ducklake_table (table_id, table_uuid, begin_snapshot, end_snapshot, schema_id, table_name, path, path_is_relative) " +
                    "SELECT 1000 + range, '00000000-0000-0000-0002-' || lpad(range::VARCHAR, 12, '0'), 2, NULL, range, 'rt' || range, 'rt' || range || '/', true FROM range(1, 21)",
            )
            exec(
                url,
                "INSERT INTO ducklake_schema (schema_id, schema_uuid, begin_snapshot, end_snapshot, schema_name, path, path_is_relative) " +
                    "SELECT range, '00000000-0000-0000-0003-' || lpad(range::VARCHAR, 12, '0'), 2, 5, 'ds' || range, 'ds' || range || '/', true FROM range(101, 1251)",
            )

            // Expire all non-latest snapshots (1..18) with 0 budget first.
            val expired = catalog.expireSnapshots((1L..18L).toSet(), 0)
            assertThat(expired).isEqualTo(ExpireSnapshotsResult(18, 0, false))

            // Verify with RecordingMetadata: zero-budget run performs ZERO mutations and bounded probes (<= 1 row).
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

            val zeroRecorder = RecordingMetadata(DirectMetadataQuery())
            assertThat(ExpiredObjectCollector(0, null, tx, zeroRecorder).runCatalogWide()).isFalse()
            assertThat(zeroRecorder.mutations).isEmpty()
            assertThat(zeroRecorder.fetchRowCounts).allMatch { it <= 1 }

            // Bounded small-budget pass (maxFiles = 200): every fetch returns <= 200 rows; partial progress only.
            val smallRecorder = RecordingMetadata(DirectMetadataQuery())
            assertThat(ExpiredObjectCollector(200, null, tx, smallRecorder).runCatalogWide()).isFalse()
            assertThat(smallRecorder.fetchRowCounts).allMatch { it <= 200 }
            assertThat(smallRecorder.mutations).isNotEmpty()
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_view")).isEqualTo(951L) // 1150 - 200 + 1 live

            // Uncapped completion pass (maxFiles = Int.MAX_VALUE): every fetch is STILL bounded by GC_PAGE (1000).
            val fullRecorder = RecordingMetadata(DirectMetadataQuery())
            assertThat(ExpiredObjectCollector(Int.MAX_VALUE, null, tx, fullRecorder).runCatalogWide()).isTrue()
            assertThat(fullRecorder.fetchRowCounts).allMatch { it <= 1000 }
            assertThat(fullRecorder.fetchSql).allSatisfy { sql ->
                assertThat(sql.lowercase()).contains("limit ")
            }

            // Final exact state: all dead/orphan metadata removed, all live + referenced dead schemas preserved.
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_view")).isEqualTo(1L)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_macro")).isEqualTo(1L)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_macro_impl")).isZero()
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_macro_parameters")).isZero()
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_tag")).isEqualTo(1L)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_name_mapping")).isEqualTo(1L)
            // Schema 0 (main) + 20 referenced dead schemas (1..20) remain; all 1,150 removable dead schemas (101..1250) are gone.
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_schema")).isEqualTo(21L)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_schema WHERE schema_id BETWEEN 1 AND 20")).isEqualTo(20L)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_schema WHERE schema_id BETWEEN 101 AND 1250")).isZero()
        }
    }

    @Test
    fun removeScheduledFileRowsChunksLargeCallerInput(@TempDir directory: Path) {
        val file = directory.resolve("lake.db")
        NativeDucklake("ducklake:$file", directory.resolve("data"), version = "1.0").withConnection { }
        val url = "jdbc:duckdb:$file"
        JdbcDucklakeCatalog(DucklakeCatalogConfig().apply { catalogDatabaseUrl = url }).use { catalog ->
            exec(
                url,
                "INSERT INTO ducklake_files_scheduled_for_deletion (data_file_id, path, path_is_relative, schedule_start) " +
                    "SELECT range, 'f' || range || '.parquet', true, CURRENT_TIMESTAMP FROM range(1, 601)",
            )
            val recorder = RecordingMetadata(DirectMetadataQuery())
            DriverManager.getConnection(url).use { conn ->
                val queries = JdbcDucklakeCleanupQueries(catalog.forConnection(conn), recorder)
                // 600 distinct IDs + 50 duplicates -> chunked into 2 DELETE statements (512 + 88).
                queries.removeScheduledFileRows((1L..600L).toList() + (1L..50L).toList())
            }
            assertThat(recorder.mutations).hasSize(2)
            assertThat(scalar(url, "SELECT count(*) FROM ducklake_files_scheduled_for_deletion")).isZero()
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
        val fetchRowCounts = mutableListOf<Int>()
        val mutations = mutableListOf<String>()

        override fun <T> fetch(dsl: DSLContext, query: ResultQuery<*>, mapper: RecordMapper<in Record, T>): List<T> {
            fetchSql += dsl.renderInlined(query)
            val rows = delegate.fetch(dsl, query, mapper)
            fetchRowCounts += rows.size
            return rows
        }

        override fun execute(dsl: DSLContext, mutation: Query): Int {
            mutations += dsl.renderInlined(mutation)
            return delegate.execute(dsl, mutation)
        }
    }
}
