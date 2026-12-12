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
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.function.Supplier

/**
 * Verifies that [DucklakeChangeFeedDeletion.dataFileId] carries the exact backing `data_file_id`
 * on both legacy [DucklakeCatalog.getDeletionsBetween] and 1.1
 * [JdbcDucklakeCatalog.getDeletionsBetweenPage], without duplicates or catalog-wide retained-ref
 * interference.
 */
internal class TestChangeFeedDeletionDataFileId {
    @Nested
    inner class LegacyLocal : LegacyContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })

    @Nested
    inner class LegacyPostgres : LegacyContract({ LegacyWriteFixture.Postgres() })

    @Nested
    inner class Spec11Local : Spec11Contract({ ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })

    abstract class LegacyContract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun smallTargetDeletionIsUnaffectedByHugeUnrelatedRetainedRefsAndReturnsExactUniqueIds() {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 0); " +
                        "CREATE TABLE lake.target(i INTEGER); " +
                        "INSERT INTO lake.target VALUES (1), (2); " +
                        "INSERT INTO lake.target VALUES (3), (4); " +
                        "INSERT INTO lake.target VALUES (5), (6); " +
                        "CREATE TABLE lake.unrelated(i INTEGER); " +
                        "INSERT INTO lake.unrelated VALUES (100)",
                )
                val targetTableId: Long
                val unrelatedTableId: Long
                val filesByRange: Map<Long, DucklakeDataFile>
                f.reader().use { c ->
                    val snap = c.currentSnapshotId
                    targetTableId = c.getTable("main", "target", snap)!!.tableId
                    unrelatedTableId = c.getTable("main", "unrelated", snap)!!.tableId
                    val targetFiles = c.getDataFiles(targetTableId, snap).sortedBy { it.rowIdStart }
                    assertThat(targetFiles).hasSize(3)
                    filesByRange = targetFiles.associateBy { it.dataFileId }
                }

                // Delete one row from each of the first two files in one snapshot, then retire all three files.
                f.native("DELETE FROM lake.target WHERE i IN (1, 3)")
                val delSnapshot = headSnapshot(f)
                f.native("TRUNCATE lake.target")
                val truncSnapshot = headSnapshot(f)

                // Seed a huge number of unrelated retained data/delete/scheduled refs across the catalog.
                seedHugeUnrelatedRetainedRefs(
                    metadata = f::metadata,
                    unrelatedTableId = unrelatedTableId,
                    snapshotId = delSnapshot,
                    count = UNRELATED_RETAINED_REFS,
                )

                f.reader().use { c ->
                    val incremental = c.getDeletionsBetween(targetTableId, delSnapshot, delSnapshot)
                    assertThat(incremental).hasSize(2)
                    assertThat(incremental).allSatisfy { deletion ->
                        assertThat(deletion.fullFileDelete).isFalse()
                        assertThat(deletion.snapshotId).isEqualTo(delSnapshot)
                        assertThat(deletion.dataFileId).isNotNull()
                        val backing = filesByRange[deletion.dataFileId]
                        assertThat(backing).isNotNull()
                        assertThat(deletion.dataFilePath).isEqualTo(backing!!.path)
                        assertThat(deletion.dataFileBeginSnapshot).isEqualTo(backing.beginSnapshot)
                    }
                    val incrementalIds = incremental.map { it.dataFileId!! }
                    assertThat(incrementalIds).doesNotHaveDuplicates()
                    assertThat(incrementalIds).isSubsetOf(filesByRange.keys)

                    // Direct ID lookup resolves the exact backing files without scanning retained refs.
                    val resolvedIncremental = c.getDataFilesByIds(targetTableId, incrementalIds)
                    assertThat(resolvedIncremental.map { it.dataFileId })
                        .containsExactlyInAnyOrderElementsOf(incrementalIds)

                    val atTrunc = c.getDeletionsBetween(targetTableId, truncSnapshot, truncSnapshot)
                    val fullRetirements = atTrunc.filter { it.fullFileDelete }
                    val carriedIncremental = atTrunc.filter { !it.fullFileDelete }
                    assertThat(carriedIncremental).hasSize(2)
                    assertThat(carriedIncremental.map { it.dataFileId })
                        .containsExactlyInAnyOrderElementsOf(incrementalIds)
                    assertThat(fullRetirements).hasSize(3)
                    assertThat(fullRetirements).allSatisfy { deletion ->
                        assertThat(deletion.fullFileDelete).isTrue()
                        assertThat(deletion.snapshotId).isEqualTo(truncSnapshot)
                        assertThat(deletion.dataFileId).isNotNull()
                        assertThat(deletion.dataFilePath).isEqualTo(filesByRange.getValue(deletion.dataFileId!!).path)
                    }
                    val retiredIds = fullRetirements.map { it.dataFileId!! }
                    assertThat(retiredIds).doesNotHaveDuplicates()
                    assertThat(retiredIds).containsExactlyInAnyOrderElementsOf(filesByRange.keys)

                    // Combined window keeps both phases, exact non-null IDs, no duplicate (phase, dataFileId) pairs,
                    // and existing public sort order (snapshotId, dataFilePath).
                    val combined = c.getDeletionsBetween(targetTableId, delSnapshot, truncSnapshot)
                    assertThat(combined).hasSize(5)
                    assertThat(combined.map { it.dataFileId }).doesNotContainNull()
                    assertThat(combined.map { it.fullFileDelete to it.dataFileId!! }).doesNotHaveDuplicates()
                    assertThat(combined)
                        .containsExactlyElementsOf(
                            combined.sortedWith(compareBy({ it.snapshotId }, { it.dataFilePath })),
                        )
                }
            }
        }

        @Test
        fun duplicatePathsInSameTableRetainDistinctExactDataFileIdsWithoutDuplicates() {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 0); " +
                        "CREATE TABLE lake.dup(i INTEGER); " +
                        "INSERT INTO lake.dup VALUES (1), (2); " +
                        "DELETE FROM lake.dup WHERE i = 1",
                )
                val delSnapshot = headSnapshot(f)
                val tableId: Long
                val firstFileId: Long
                val sharedPath: String
                f.reader().use { c ->
                    tableId = c.getTable("main", "dup", delSnapshot)!!.tableId
                    val file = c.getDataFiles(tableId, delSnapshot).single()
                    firstFileId = file.dataFileId
                    sharedPath = file.path
                }

                // Authored metadata fixture: a second data file in the same table with a distinct data_file_id
                // and an identical path, plus its own delete file at delSnapshot.
                val secondFileId = firstFileId + 10_000L
                val secondDeleteId = secondFileId + 1L
                val escapedPath = sharedPath.replace("'", "''")
                f.metadata(
                    "INSERT INTO ducklake_data_file(data_file_id, table_id, begin_snapshot, end_snapshot, " +
                        "file_order, path, path_is_relative, file_format, record_count, file_size_bytes, " +
                        "footer_size, row_id_start, partition_id, encryption_key, mapping_id, partial_max) " +
                        "SELECT $secondFileId, table_id, begin_snapshot, $delSnapshot, file_order + 1, " +
                        "'$escapedPath', path_is_relative, file_format, record_count, file_size_bytes, " +
                        "footer_size, row_id_start + 100, partition_id, encryption_key, mapping_id, partial_max " +
                        "FROM ducklake_data_file WHERE data_file_id = $firstFileId",
                )
                f.metadata(
                    "INSERT INTO ducklake_delete_file(delete_file_id, table_id, begin_snapshot, end_snapshot, " +
                        "data_file_id, path, path_is_relative, format, delete_count, file_size_bytes, " +
                        "footer_size, encryption_key, partial_max) " +
                        "SELECT $secondDeleteId, table_id, begin_snapshot, end_snapshot, $secondFileId, " +
                        "path, path_is_relative, format, delete_count, file_size_bytes, " +
                        "footer_size, encryption_key, partial_max " +
                        "FROM ducklake_delete_file WHERE data_file_id = $firstFileId",
                )

                f.reader().use { c ->
                    val deletions = c.getDeletionsBetween(tableId, delSnapshot, delSnapshot)
                    val incremental = deletions.filter { !it.fullFileDelete }
                    val full = deletions.filter { it.fullFileDelete }
                    assertThat(incremental).hasSize(2)
                    assertThat(incremental.map { it.dataFilePath }).containsOnly(sharedPath)
                    assertThat(incremental.map { it.dataFileId })
                        .containsExactlyInAnyOrder(firstFileId, secondFileId)
                    assertThat(full).hasSize(1)
                    assertThat(full.single().dataFileId).isEqualTo(secondFileId)
                    assertThat(full.single().dataFilePath).isEqualTo(sharedPath)
                }
            }
        }

        private fun headSnapshot(f: LegacyWriteFixture): Long =
            f.metadataRows("SELECT max(snapshot_id) FROM ducklake_snapshot").single().single()!!.toLong()
    }

    abstract class Spec11Contract(private val fixture: () -> ReadAcceptanceFixture) {
        @Test
        fun pagedAndLegacyDeletionsKeepExactCursorDataFileIdParityUnderHugeUnrelatedRetainedRefs() {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit', 0); " +
                        "CALL lake.set_option('write_deletion_vectors', true); " +
                        "BEGIN; " +
                        "CREATE TABLE lake.target(i INTEGER); " +
                        "INSERT INTO lake.target VALUES (1), (2); " +
                        "INSERT INTO lake.target VALUES (3), (4); " +
                        "CREATE TABLE lake.unrelated(i INTEGER); " +
                        "INSERT INTO lake.unrelated VALUES (100); " +
                        "COMMIT; " +
                        "DELETE FROM lake.target WHERE i IN (1, 3)",
                )
                val delSnapshot =
                    f.metadataRows("SELECT max(snapshot_id) FROM ducklake_snapshot").single().single()!!.toLong()
                f.native("TRUNCATE lake.target")
                val truncSnapshot =
                    f.metadataRows("SELECT max(snapshot_id) FROM ducklake_snapshot").single().single()!!.toLong()

                val targetTableId: Long
                val unrelatedTableId: Long
                f.reader().use { c ->
                    val ids = c.readSession(
                        Supplier {
                            val target = c.getTable("main", "target", truncSnapshot)!!.tableId
                            val unrelated = c.getTable("main", "unrelated", truncSnapshot)!!.tableId
                            target to unrelated
                        },
                    )
                    targetTableId = ids.first
                    unrelatedTableId = ids.second
                }

                seedHugeUnrelatedRetainedRefs(
                    metadata = f::metadata,
                    unrelatedTableId = unrelatedTableId,
                    snapshotId = delSnapshot,
                    count = UNRELATED_RETAINED_REFS,
                )

                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val paged = mutableListOf<DucklakeDeletionPageEntry>()
                            var after: DucklakeDeletionCursor? = null
                            while (true) {
                                val page = c.getDeletionsBetweenPage(targetTableId, delSnapshot, truncSnapshot, after, 1)
                                if (page.isEmpty()) break
                                paged.addAll(page)
                                after = page.last().cursor
                            }
                            val legacy = c.getDeletionsBetween(targetTableId, delSnapshot, truncSnapshot)
                            assertThat(paged).hasSize(4)
                            assertThat(paged.map { it.cursor }).doesNotHaveDuplicates()
                            assertThat(paged).allSatisfy { entry ->
                                assertThat(entry.deletion.dataFileId).isEqualTo(entry.cursor.dataFileId)
                            }
                            assertThat(paged.map { it.deletion }).containsExactlyInAnyOrderElementsOf(legacy)
                            assertThat(legacy.map { it.dataFileId }).doesNotContainNull()
                            assertThat(legacy.map { it.fullFileDelete to it.dataFileId!! }).doesNotHaveDuplicates()
                        },
                    )
                }
            }
        }
    }

    companion object {
        private const val UNRELATED_RETAINED_REFS = 5_000

        private fun seedHugeUnrelatedRetainedRefs(
            metadata: (String) -> Unit,
            unrelatedTableId: Long,
            snapshotId: Long,
            count: Int,
        ) {
            val dataIdBase = 1_000_000L
            val deleteIdBase = 2_000_000L
            val scheduledIdBase = 3_000_000L
            metadata(
                "INSERT INTO ducklake_data_file(data_file_id, table_id, begin_snapshot, end_snapshot, " +
                    "file_order, path, path_is_relative, file_format, record_count, file_size_bytes, " +
                    "footer_size, row_id_start, partition_id, encryption_key, mapping_id, partial_max) " +
                    "SELECT $dataIdBase + i, $unrelatedTableId, $snapshotId, $snapshotId, i, " +
                    "'unrelated-' || CAST(i AS VARCHAR) || '.parquet', true, 'parquet', 10, 512, 64, " +
                    "i * 10, NULL, NULL, NULL, NULL " +
                    "FROM generate_series(1, $count) AS s(i)",
            )
            metadata(
                "INSERT INTO ducklake_delete_file(delete_file_id, table_id, begin_snapshot, end_snapshot, " +
                    "data_file_id, path, path_is_relative, format, delete_count, file_size_bytes, " +
                    "footer_size, encryption_key, partial_max) " +
                    "SELECT $deleteIdBase + i, $unrelatedTableId, $snapshotId, NULL, $dataIdBase + i, " +
                    "'unrelated-del-' || CAST(i AS VARCHAR) || '.parquet', true, 'parquet', 1, 256, 32, NULL, NULL " +
                    "FROM generate_series(1, $count) AS s(i)",
            )
            metadata(
                "INSERT INTO ducklake_files_scheduled_for_deletion(data_file_id, path, path_is_relative, " +
                    "schedule_start) " +
                    "SELECT $scheduledIdBase + i, 'scheduled-' || CAST(i AS VARCHAR) || '.parquet', true, " +
                    "CURRENT_TIMESTAMP " +
                    "FROM generate_series(1, $count) AS s(i)",
            )
        }
    }
}
