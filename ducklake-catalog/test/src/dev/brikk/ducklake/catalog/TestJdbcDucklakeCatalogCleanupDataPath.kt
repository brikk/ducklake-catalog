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
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Instant

/** Actual file scheduling resolves relative paths against the global `data_path` (`scope IS NULL`) only. */
internal class TestJdbcDucklakeCatalogCleanupDataPath {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })
    @Nested inner class MySql : Contract({ LegacyWriteFixture.MySql() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun expiryAndTaggedDeleteSchedulingUseGlobalDataPathAndIgnoreScopedSettings() {
            fixture().use { f ->
            f.seed()
            f.reader().use { c ->
                val globalRoot = requireNotNull(c.getDataPath())
                val rootPrefix = if (globalRoot.endsWith("/")) globalRoot else "$globalRoot/"

                c.createSchema("cleanup_s")
                val schema = c.getSchema("cleanup_s", c.currentSnapshotId)!!
                c.createTable("cleanup_s", "t", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                val table = c.getTable("cleanup_s", "t", c.currentSnapshotId)!!

                // Add schema- and table-scoped data_path overrides, including an oversized scoped value.
                f.metadata(
                    "INSERT INTO ducklake_metadata VALUES('data_path','/scoped/schema-root/','schema',${schema.schemaId})",
                )
                f.metadata(
                    "INSERT INTO ducklake_metadata VALUES('data_path','${"x".repeat(32000)}','table',${table.tableId})",
                )

                // Insert two files, retire the first via rewrite, and attach a delete file to the live one.
                c.commitInsert(table.tableId, listOf(fragment("retired.parquet")))
                val liveSnap1 = c.currentSnapshotId
                c.commitInsert(table.tableId, listOf(fragment("live.parquet")))
                val liveSnap2 = c.currentSnapshotId
                val retiredId = c.getDataFiles(table.tableId, liveSnap1).single().dataFileId
                val liveFile = c.getDataFiles(table.tableId, liveSnap2).single { it.dataFileId != retiredId }
                c.rewriteDataFiles(table.tableId, setOf(retiredId), listOf(fragment("compacted.parquet")), liveSnap2)
                val rewriteSnap = c.currentSnapshotId

                // Attach an initial plain delete file, then replace it via a snapshot-tagged delete (calls scheduleFile).
                c.commitDelete(
                    table.tableId,
                    listOf(DucklakeDeleteFragment(liveFile.dataFileId, "old-del.parquet", 1L, 100L, 10L, 1L)),
                    rewriteSnap,
                )
                val delSnap1 = c.currentSnapshotId
                val expectedCommitSnap = delSnap1 + 1
                c.commitDelete(
                    table.tableId,
                    listOf(
                        DucklakeDeleteFragment(
                            dataFileId = liveFile.dataFileId,
                            path = "new-del.parquet",
                            deleteCount = 2L,
                            fileSizeBytes = 120L,
                            footerSize = 10L,
                            newDeleteCount = 1L,
                            embeddedSnapshotMin = delSnap1,
                            embeddedSnapshotMax = expectedCommitSnap,
                        ),
                    ),
                    delSnap1,
                )
                val delSnap2 = c.currentSnapshotId

                val future = Instant.now().plusSeconds(3600)
                val afterTaggedDelete = c.listScheduledFileBatch(future, 10)
                assertThat(afterTaggedDelete).hasSize(1)
                assertThat(afterTaggedDelete.single().pathIsRelative).isFalse()
                assertThat(afterTaggedDelete.single().path)
                    .startsWith(rootPrefix)
                    .endsWith("/old-del.parquet")
                    .doesNotContain("/scoped/")

                // Now expire the pre-rewrite snapshots so retired.parquet becomes dead and is scheduled via collector.
                val expirable = c.listExpirableSnapshots(null, null).filter { it < rewriteSnap }.toSet()
                assertThat(expirable).isNotEmpty()
                val expired = c.expireSnapshots(expirable)
                assertThat(expired).isEqualTo(ExpireSnapshotsResult(expirable.size, 1, true))

                val scheduled = c.listScheduledFileBatch(future, 10)
                assertThat(scheduled).hasSize(2)
                assertThat(scheduled.map { it.path }).allSatisfy { path ->
                    assertThat(path).startsWith(rootPrefix).doesNotContain("/scoped/")
                }
                assertThat(scheduled.any { it.path.endsWith("/retired.parquet") }).isTrue()
                assertThat(scheduled.all { !it.pathIsRelative }).isTrue()

                // Negative assertions: live data files and the replacement delete file remain active and unscheduled.
                val activeFiles = c.getDataFiles(table.tableId, delSnap2)
                assertThat(activeFiles.map { it.path }).containsExactlyInAnyOrder("live.parquet", "compacted.parquet")
                assertThat(activeFiles.single { it.path == "live.parquet" }.deleteFilePath).isEqualTo("new-del.parquet")
            }
            }
        }

        @Test
        fun scopedOnlyDataPathDoesNotScheduleRelativeFilesAndDuplicateGlobalRootsFailLoudly() {
            fixture().use { f ->
            f.seed()
            f.reader().use { c ->
                val globalRoot = requireNotNull(c.getDataPath())
                c.createSchema("orphan_s")
                val schema = c.getSchema("orphan_s", c.currentSnapshotId)!!
                c.createTable("orphan_s", "t", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                val table = c.getTable("orphan_s", "t", c.currentSnapshotId)!!

                c.commitInsert(table.tableId, listOf(fragment("dead-scoped-only.parquet")))
                val s1 = c.currentSnapshotId
                val deadId = c.getDataFiles(table.tableId, s1).single().dataFileId
                c.rewriteDataFiles(table.tableId, setOf(deadId), listOf(fragment("live.parquet")), s1)
                val s2 = c.currentSnapshotId

                // Remove the global data_path root and leave only scoped data_path rows.
                val escapedRoot = globalRoot.replace("'", "''")
                f.metadata("DELETE FROM ducklake_metadata WHERE scope IS NULL AND value = '$escapedRoot'")
                f.metadata(
                    "INSERT INTO ducklake_metadata VALUES('data_path','/scoped/only-schema/','schema',${schema.schemaId})",
                )
                f.metadata(
                    "INSERT INTO ducklake_metadata VALUES('data_path','/scoped/only-table/','table',${table.tableId})",
                )

                val expirable = c.listExpirableSnapshots(null, null).filter { it < s2 }.toSet()
                val res = c.expireSnapshots(expirable)
                assertThat(res).isEqualTo(ExpireSnapshotsResult(expirable.size, 0, true))
                val future = Instant.now().plusSeconds(3600)
                assertThat(c.listScheduledFileBatch(future, 10)).isEmpty()
                assertThat(c.getDataFiles(table.tableId, c.currentSnapshotId).map { it.path })
                    .containsExactly("live.parquet")

                // Duplicate global roots must fail scheduling loudly without adding to the deletion queue.
                val liveId = c.getDataFiles(table.tableId, c.currentSnapshotId).single().dataFileId
                c.rewriteDataFiles(table.tableId, setOf(liveId), listOf(fragment("live2.parquet")), c.currentSnapshotId)
                val s3 = c.currentSnapshotId
                f.metadata("INSERT INTO ducklake_metadata VALUES('data_path','/dup-root-a/',NULL,NULL)")
                f.metadata("INSERT INTO ducklake_metadata VALUES('data_path','/dup-root-b/',NULL,NULL)")

                val moreExpirable = c.listExpirableSnapshots(null, null).filter { it < s3 }.toSet()
                assertThatThrownBy { c.expireSnapshots(moreExpirable) }
                    .isInstanceOf(DucklakeExpiryCleanupIncompleteException::class.java)
                    .hasCauseInstanceOf(DucklakeCatalogCorruptionException::class.java)
                assertThat(c.listScheduledFileBatch(future, 10)).isEmpty()
                assertThat(c.getDataFiles(table.tableId, c.currentSnapshotId).map { it.path })
                    .containsExactly("live2.parquet")
            }
            }
        }

        private fun fragment(path: String): DucklakeWriteFragment =
            DucklakeWriteFragment(path, 100L, 10L, 1L, emptyList())
    }
}
