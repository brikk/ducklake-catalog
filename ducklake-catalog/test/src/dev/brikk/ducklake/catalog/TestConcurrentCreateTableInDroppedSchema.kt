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

/** Creating a table in a concurrently dropped schema must fail, whether target lookup or conflict checks reject it. */
class TestConcurrentCreateTableInDroppedSchema {
    companion object {
        private lateinit var server: TestingDucklakePostgreSqlCatalogServer
        private lateinit var catalog: JdbcDucklakeCatalog

        @BeforeAll
        @JvmStatic
        @Throws(Exception::class)
        fun setUpClass() {
            server = TestingDucklakePostgreSqlCatalogServer()
            val isolated = JdbcDucklakeCatalogTestDataGenerator.generateIsolatedCatalog(
                server, "concurrent-create-table-in-dropped-schema")

            val config = isolated.config(5)
            catalog = JdbcDucklakeCatalog(config)

            // The dropped schema must be empty for dropSchema to succeed; create
            // it as a fresh, table-free schema in this test's setup.
            catalog.createSchema("about_to_be_dropped")
        }

        @AfterAll
        @JvmStatic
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
    fun createTableRacingDropSchemaConflicts() {
        val columns = listOf(
            TableColumnSpec.leaf("id", "int32", false))

        val result = ConcurrentWriterHarness.runWinnerWhileLoserParked(
            catalog,
            Runnable { catalog.dropSchema("about_to_be_dropped") },
            Runnable { catalog.createTable("about_to_be_dropped", "racing_table", columns, null, null) })

        assertThat(result.loserException)
            .`as`("loser's createTable in a concurrently-dropped schema must abort")
            .isNotNull()

        assertThat(result.loserAttemptCount)
            .`as`("loser tried at least twice (parked, then retry)")
            .isGreaterThanOrEqualTo(2)

        val latestSnapshot = catalog.currentSnapshotId
        assertThat(catalog.getSchema("about_to_be_dropped", latestSnapshot))
            .`as`("winner's dropSchema must be visible at the latest snapshot")
            .isNull()
        assertThat(catalog.listSchemas(latestSnapshot))
            .extracting(java.util.function.Function<DucklakeSchema, String> { it.schemaName })
            .`as`("no resurrected schema; loser did not re-create it")
            .doesNotContain("about_to_be_dropped")
    }
}
