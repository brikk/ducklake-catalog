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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.testing.CatalogTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.sql.DriverManager

/** Replacing a cumulative delete file leaves one active row and preserves gross counts. Files are not scanned. */
class TestApplyDeleteFragmentsEndSnapshotsPrior {
    companion object {
        private lateinit var server: TestingDucklakePostgreSqlCatalogServer
        private lateinit var isolated: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog
        private var catalog: JdbcDucklakeCatalog? = null
        private var tableId: Long = 0
        private var dataFileId: Long = 0
        private var initialRecordCount: Long = 0

        @BeforeAll
        @JvmStatic
        @Throws(Exception::class)
        fun setUpClass() {
            server = TestingDucklakePostgreSqlCatalogServer()
            isolated =
                JdbcDucklakeCatalogTestDataGenerator.generateIsolatedCatalog(
                    server,
                    "apply-delete-fragments-end-snapshot",
                )

            val config = isolated.config(5)
            val cat = JdbcDucklakeCatalog(config)
            catalog = cat

            val snapshotId = cat.currentSnapshotId
            val table = cat.getTable("test_schema", "simple_table", snapshotId)!!
            tableId = table.tableId
            dataFileId = cat.getDataFiles(tableId, snapshotId).first().dataFileId
            initialRecordCount = cat.getTableStats(tableId)!!.recordCount

            assertThat(initialRecordCount).isEqualTo(5L)
        }

        @AfterAll
        @JvmStatic
        fun tearDownClass() {
            catalog?.close()
            if (::server.isInitialized) {
                server.close()
            }
        }
    }

    @Test
    @Throws(Exception::class)
    fun twoCommitsOnSameDataFileLeaveExactlyOneActiveDeleteFile() {

        val first = DucklakeDeleteFragment(
            dataFileId,
            "test_data/apply_delete_end_snapshot_first.parquet",
             1L,
             256L,
             64L,
             1L,
        )
        catalog!!.commitDelete(tableId, listOf(first), catalog!!.currentSnapshotId)

        val activeAfterFirst = countActiveDeleteFiles(dataFileId)
        val recordCountAfterFirst = catalog!!.getTableStats(tableId)!!.recordCount
        assertThat(activeAfterFirst)
            .`as`("exactly one active delete file after the first commit")
            .isEqualTo(1L)
        assertThat(recordCountAfterFirst)
            .`as`("record_count is gross: a DELETE leaves it unchanged")
            .isEqualTo(initialRecordCount)
        assertThat(catalog!!.getLiveRowCount(tableId, catalog!!.currentSnapshotId))
            .`as`("live count = gross - active delete_count")
            .isEqualTo(initialRecordCount - 1L)

        // Second DELETE — sink would have unioned the prior position with one new one,
        // so the new file's deleteCount is 2 (total in file) but newDeleteCount is 1 (delta).
        val second = DucklakeDeleteFragment(
            dataFileId,
            "test_data/apply_delete_end_snapshot_second.parquet",
             2L,
             256L,
             64L,
             1L,
        )
        catalog!!.commitDelete(tableId, listOf(second), catalog!!.currentSnapshotId)

        val activeAfterSecond = countActiveDeleteFiles(dataFileId)
        val recordCountAfterSecond = catalog!!.getTableStats(tableId)!!.recordCount

        assertThat(activeAfterSecond)
            .`as`(
                "DuckLake spec: ≤1 active delete file per data_file_id per snapshot — " +
                    "prior file must be end-snapshotted in the same transaction " +
                    "the new (union) file is inserted",
            )
            .isEqualTo(1L)
        assertThat(recordCountAfterSecond)
            .`as`("record_count is gross: still unchanged after the second DELETE")
            .isEqualTo(initialRecordCount)
        assertThat(catalog!!.getLiveRowCount(tableId, catalog!!.currentSnapshotId))
            .`as`(
                "live count subtracts only the ACTIVE delete file's delete_count (the union total, 2) — " +
                    "the superseded file's count must not be double-counted",
            )
            .isEqualTo(initialRecordCount - 2L)
    }

    @Throws(Exception::class)
    private fun countActiveDeleteFiles(forDataFileId: Long): Long {
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        DriverManager.getConnection(isolated.jdbcUrl, isolated.user, isolated.password).use { conn ->
            val dsl = CatalogTestSupport.dsl(conn)
            val count: Long? = dsl.selectCount()
                .from(delfile)
                .where(delfile.DATA_FILE_ID.eq(forDataFileId))
                .and(delfile.END_SNAPSHOT.isNull())
                .fetchOne(0, Long::class.java)
            return count ?: 0L
        }
    }
}
