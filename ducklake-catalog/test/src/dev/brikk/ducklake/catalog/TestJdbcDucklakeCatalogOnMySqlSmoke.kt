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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

/** MySQL stores booleans as tinyint(1) and UUIDs as text; direct JDBC catalog operations must handle both. */
class TestJdbcDucklakeCatalogOnMySqlSmoke {
    companion object {
        private var server: TestingDucklakeMySqlCatalogServer? = null
        private var catalog: JdbcDucklakeCatalog? = null
        private lateinit var dataDir: Path

        @JvmStatic
        @BeforeAll
        @Throws(Exception::class)
        fun setUpClass() {
            server = TestingDucklakeMySqlCatalogServer()
            dataDir = Files.createTempDirectory("mysql-smoke-data")

            NativeDucklake(server!!.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
                .withConnection { }

            val config = DucklakeCatalogConfig().apply {
                catalogDatabaseUrl = server!!.getJdbcUrl()
                catalogDatabaseUser = server!!.getUser()
                catalogDatabasePassword = server!!.getPassword()
                dataPath = dataDir.toAbsolutePath().toString()
                maxCatalogConnections = 3
            }
            catalog = JdbcDucklakeCatalog(config)
        }

        @JvmStatic
        @AfterAll
        fun tearDownClass() {
            catalog?.close()
            server?.close()
        }
    }

    @Test
    fun listSchemasReturnsTheBootstrappedDefault() {
        val catalog = catalog!!
        val snapshotId = catalog.currentSnapshotId
        assertThat(catalog.listSchemas(snapshotId))
            .extracting(java.util.function.Function<DucklakeSchema, String> { it.schemaName })
            .contains("main")
    }

    @Test
    fun createSchemaTableDropTableDropSchemaRoundTrip() {
        val catalog = catalog!!
        val schemaName = "smoke_sch"
        catalog.createSchema(schemaName)

        val schema = catalog.listSchemas(catalog.currentSnapshotId).stream()
            .filter { it.schemaName == schemaName }
            .findFirst()
            .orElseThrow { AssertionError("schema not visible after createSchema") }

        val cols = listOf(
            TableColumnSpec.leaf("id", "int32", false),
            TableColumnSpec.leaf("name", "VARCHAR", true),
            TableColumnSpec.leaf("active", "BOOLEAN", true),
            TableColumnSpec.leaf("event_date", "DATE", true),
        )
        catalog.createTable(schemaName, "smoke_tbl", cols, null, null)

        val snapshotId = catalog.currentSnapshotId
        assertThat(catalog.listTables(schema.schemaId, snapshotId))
            .extracting(java.util.function.Function<DucklakeTable, String> { it.tableName })
            .containsExactly("smoke_tbl")

        // One insert so the table owns ducklake_table_stats / ducklake_table_column_stats rows,
        // which dropTable must DELETE on this backend (they are unversioned, so time travel
        // never reads them).
        val tableId = catalog.getTable(schemaName, "smoke_tbl", snapshotId)!!.tableId
        val idColumn = catalog.getTableColumns(tableId, snapshotId).single { it.columnName == "id" }.columnId
        catalog.commitInsert(
            tableId,
            listOf(DucklakeWriteFragment("smoke.parquet", 100L, 0L, 2L,
                listOf(DucklakeFileColumnStats(idColumn, 8L, 2L, 0L, "1", "2", false)))),
        )
        assertThat(catalog.getTableStats(tableId)).isNotNull()

        catalog.dropTable(schemaName, "smoke_tbl")
        assertThat(catalog.getTableStats(tableId)).`as`("dropTable removes ducklake_table_stats").isNull()
        assertThat(catalog.listTables(schema.schemaId, catalog.currentSnapshotId))
            .`as`("dropTable must end-snapshot the row (UPDATE on ducklake_table) and listTables must respect it")
            .isEmpty()

        catalog.dropSchema(schemaName)
        assertThat(catalog.listSchemas(catalog.currentSnapshotId))
            .extracting(java.util.function.Function<DucklakeSchema, String> { it.schemaName })
            .doesNotContain(schemaName)
    }

    @Test
    fun partialRewriteIgnoresInlinedDeleteTablesInAnotherDatabase() {
        val catalog = catalog!!
        val server = server!!
        catalog.createTable("main", "partial_scope", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
        val tableId = catalog.getTable("main", "partial_scope", catalog.currentSnapshotId)!!.tableId
        val columnId = catalog.getTableColumns(tableId, catalog.currentSnapshotId).single().columnId
        val fragment =
            DucklakeWriteFragment(
                "source.parquet",
                100L,
                0L,
                2L,
                listOf(DucklakeFileColumnStats(columnId, 8L, 2L, 0L, "1", "2", false)),
            )
        catalog.commitInsert(tableId, listOf(fragment))
        val before = catalog.currentSnapshotId
        val source = catalog.getDataFiles(tableId, before).single()
        DriverManager.getConnection(server.getJdbcUrl(), "root", server.getPassword()).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE DATABASE unrelated_partial")
                statement.execute(
                    "CREATE TABLE unrelated_partial.ducklake_inlined_delete_$tableId " +
                        "(file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)"
                )
                statement.execute(
                    ("INSERT INTO unrelated_partial.ducklake_inlined_delete_$tableId VALUES (" +
                        "${source.dataFileId}, 0, $before)")
                )
                statement.execute("GRANT SELECT ON unrelated_partial.* TO '${server.getUser()}'@'%'")
            }
        }

        catalog.rewriteDataFilesPartial(
            tableId,
            setOf(source.dataFileId),
            listOf(PartialMergedFile(fragment.copy(path = "merged.parquet"), before, before)),
            before,
        )

        assertThat(catalog.currentSnapshotId).isEqualTo(before + 1)
        assertThat(catalog.getDataFiles(tableId, before).single().path).isEqualTo("merged.parquet")
        assertThat(catalog.getDataFilesByIds(tableId, listOf(source.dataFileId))).isEmpty()
    }

    @Test
    fun readSessionWorksOnThisBackend() {
        val catalog = catalog!!
        val pinned = catalog.readSession(
            java.util.function.Supplier {
                val s = catalog.currentSnapshotId
                catalog.listSchemas(s) // exercise a second read on the pinned connection
                s
            },
        )
        assertThat(pinned).isEqualTo(catalog.currentSnapshotId)
    }

    @Test
    fun ensureRecommendedIndexesIsIdempotentOnMySql() {
        val catalog = catalog!!
        val expected = DucklakeRecommendedIndexes.ALL.map { it.name }
        // MySQL has no CREATE INDEX IF NOT EXISTS: existence comes from information_schema, and a
        // repeat must report everything as existing without issuing failing DDL.
        val first = catalog.ensureRecommendedIndexes()
        assertThat(first.skippedReason).isNull()
        assertThat(first.created + first.existing).containsExactlyElementsOf(expected)
        val second = catalog.ensureRecommendedIndexes()
        assertThat(second.created).isEmpty()
        assertThat(second.existing).containsExactlyElementsOf(expected)

        val server = server!!
        DriverManager.getConnection(server.getJdbcUrl(), server.getUser(), server.getPassword()).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT DISTINCT index_name FROM information_schema.statistics " +
                        "WHERE table_schema = DATABASE() AND index_name LIKE 'idx\\_ducklake\\_%'",
                ).use { rs ->
                    val names = generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                    assertThat(names).containsExactlyInAnyOrderElementsOf(expected)
                }
            }
        }

        catalog.createTable("main", "indexed_smoke", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
        val tableId = catalog.getTable("main", "indexed_smoke", catalog.currentSnapshotId)!!.tableId
        val columnId = catalog.getTableColumns(tableId, catalog.currentSnapshotId).single().columnId
        catalog.commitInsert(tableId, listOf(DucklakeWriteFragment("indexed.parquet", 100L, 0L, 2L,
            listOf(DucklakeFileColumnStats(columnId, 8L, 2L, 0L, "1", "2", false)))))
        assertThat(catalog.getDataFiles(tableId, catalog.currentSnapshotId)).hasSize(1)
        assertThat(catalog.getTableStats(tableId)!!.recordCount).isEqualTo(2L)
    }
}
