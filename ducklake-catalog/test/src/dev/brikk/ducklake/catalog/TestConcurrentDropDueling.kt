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

/** A second concurrent drop must fail; its retry may report a missing target before reaching the conflict matrix. */
class TestConcurrentDropDueling {
    companion object {
        private lateinit var server: TestingDucklakePostgreSqlCatalogServer
        private lateinit var catalog: JdbcDucklakeCatalog

        @JvmStatic
        @BeforeAll
        @Throws(Exception::class)
        fun setUpClass() {
            server = TestingDucklakePostgreSqlCatalogServer()
            val isolated = JdbcDucklakeCatalogTestDataGenerator.generateIsolatedCatalog(
                server,
                "concurrent-drop-dueling",
            )

            val config = isolated.config(5)
            catalog = JdbcDucklakeCatalog(config)
        }

        @JvmStatic
        @AfterAll
        fun tearDownClass() {
            if (::catalog.isInitialized) {
                catalog.close()
            }
            if (::server.isInitialized) {
                server.close()
            }
        }
    }

    @Test
    @Throws(Exception::class)
    fun duelingDropTableLoserFails() {
        catalog.createTable(
            "test_schema", "drop_dueling_table",
            listOf(TableColumnSpec.leaf("id", "int32", false)),
            null,
            null,
        )

        val result = ConcurrentWriterHarness.runWinnerWhileLoserParked(
            catalog,
            Runnable { catalog.dropTable("test_schema", "drop_dueling_table") },
            Runnable { catalog.dropTable("test_schema", "drop_dueling_table") },
        )

        assertThat(result.loserException)
            .`as`("loser must fail when the table is already dropped")
            .isNotNull()
        assertThat(result.loserAttemptCount)
            .`as`("loser tried at least twice (parked, then retry)")
            .isGreaterThanOrEqualTo(2)

        val latestSnapshot = catalog.currentSnapshotId
        assertThat(catalog.getTable("test_schema", "drop_dueling_table", latestSnapshot))
            .`as`("table is dropped at the latest snapshot — winner's drop landed exactly once")
            .isNull()
    }

    @Test
    @Throws(Exception::class)
    fun duelingDropSchemaLoserFails() {
        catalog.createSchema("drop_dueling_schema")

        val result = ConcurrentWriterHarness.runWinnerWhileLoserParked(
            catalog,
            Runnable { catalog.dropSchema("drop_dueling_schema") },
            Runnable { catalog.dropSchema("drop_dueling_schema") },
        )

        assertThat(result.loserException)
            .`as`("loser must fail when the schema is already dropped")
            .isNotNull()

        val latestSnapshot = catalog.currentSnapshotId
        assertThat(catalog.getSchema("drop_dueling_schema", latestSnapshot))
            .`as`("schema is dropped at the latest snapshot — winner's drop landed exactly once")
            .isNull()
    }

    @Test
    @Throws(Exception::class)
    fun duelingDropViewLoserFails() {
        catalog.createView(
            "test_schema", "drop_dueling_view",
            "SELECT 1 AS x", "trino", listOf("x"), emptyMap(),
        )

        val result = ConcurrentWriterHarness.runWinnerWhileLoserParked(
            catalog,
            Runnable { catalog.dropView("test_schema", "drop_dueling_view") },
            Runnable { catalog.dropView("test_schema", "drop_dueling_view") },
        )

        assertThat(result.loserException)
            .`as`("loser must fail when the view is already dropped")
            .isNotNull()

        val latestSnapshot = catalog.currentSnapshotId
        assertThat(catalog.getView("test_schema", "drop_dueling_view", latestSnapshot))
            .`as`("view is dropped at the latest snapshot — winner's drop landed exactly once")
            .isNull()
    }
}
