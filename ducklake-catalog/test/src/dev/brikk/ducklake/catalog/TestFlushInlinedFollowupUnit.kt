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

import dev.brikk.ducklake.catalog.TestFlushInlinedDataValidatorUnit.Companion.database
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

internal class TestFlushInlinedFollowupUnit {
    @Test
    fun activeDeleteMetaLookupBoundsSqlTransferEvenWithManyDuplicateDescriptors() = database { ctx, reads, recording ->
        ctx.execute(
            "CREATE TABLE ducklake_inlined_delete_1 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)",
        )
        ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 2, 2)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 5, 'd10.parquet', true)")
        // Seed 600 duplicate active delete descriptors for one data_file_id.
        ctx.execute(
            "INSERT INTO ducklake_delete_file " +
                "SELECT 100 + i, 1, 1, NULL, 10, 1, 1, 'dup-del-' || i || '.parquet', true FROM range(600) t(i)",
        )
        val rep = DucklakeDeleteFragment(10L, "rep.parquet", 2L, 100L, 0L, 1L, "parquet", 1L, 2L)
        recording.reset()
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("Multiple active delete files")
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(1)
        assertThat(recording.sql.filter { it.contains("ducklake_delete_file") })
            .isNotEmpty
            .allSatisfy { sql -> assertThat(sql).contains("limit ") }

        // Many duplicate newer delete descriptors must also stay SQL-bounded before dedup.
        ctx.execute("DELETE FROM ducklake_delete_file")
        ctx.execute(
            "INSERT INTO ducklake_delete_file " +
                "SELECT 100 + i, 1, 3, NULL, 10, 3, 1, 'newer-del-' || i || '.parquet', true FROM range(600) t(i)",
        )
        recording.reset()
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
                readSnapshotId = 2L, currentSnapshotId = 3L,
            )
        }.isInstanceOf(LogicalConflictException::class.java)
            .hasMessageContaining("another transaction wrote delete files")
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(1)
        assertThat(recording.sql.filter { it.contains("ducklake_delete_file") })
            .isNotEmpty
            .allSatisfy { sql -> assertThat(sql).contains("limit ") }

        // Many duplicate ducklake_data_file rows for one data_file_id must also fail closed with bounded SQL.
        ctx.execute("DELETE FROM ducklake_delete_file")
        ctx.execute(
            "INSERT INTO ducklake_data_file " +
                "SELECT 10, 1, 1, NULL, 5, 'd10-dup-' || i || '.parquet', true FROM range(600) t(i)",
        )
        recording.reset()
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("ducklake_data_file")
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(1)
        assertThat(recording.sql.filter { it.contains("ducklake_data_file") && it.contains("\"data_file_id\" in") })
            .isNotEmpty
            .allSatisfy { sql -> assertThat(sql).contains("limit ") }

        // Valid control: single data file + single active delete file passes with bounded SQL.
        ctx.execute("DELETE FROM ducklake_data_file")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 5, 'd10.parquet', true)")
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 1, NULL, 10, 1, 1, 'prior.parquet', true)")
        recording.reset()
        val validated = FlushInlinedDataValidator.validateInTransaction(
            ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
            readSnapshotId = 2L, currentSnapshotId = 2L,
        )
        assertThat(validated.hasInlinedFileDeletesToDrain).isTrue()
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(1)
    }

    @Test
    fun repeatedInlineUpdateVersionsDoNotFalselyOverlapNextSchemaRowIdStart() = database { ctx, reads, _ ->
        ctx.execute("INSERT INTO ducklake_snapshot VALUES (3), (4)")
        val sv0Frag = DucklakeWriteFragment("sv0.parquet", 128L, 0L, 4L, emptyList())
        val sv0Del = DucklakeDeleteFragment(0L, "sv0-del.parquet", 2L, 64L, 0L, 2L, "parquet", 2L, 3L)
        val sv1Frag = DucklakeWriteFragment("sv1.parquet", 64L, 0L, 1L, emptyList())
        val sv0File = FlushedInlinedFile(sv0Frag, 1L, 3L, 0L, sv0Del)
        val sv1File = FlushedInlinedFile(sv1Frag, 4L, 4L, 2L)

        // Valid repeated UPDATE case: sv0 has 4 physical versions across row_ids {0, 1}, sv1 starts at row_id 2.
        FlushInlinedDataValidator.validateInputs(listOf(sv0File, sv1File), emptyList(), 4L)

        // Unchanged rejection: delete-free files whose physical ranges overlap still reject.
        val noDelLeft = FlushedInlinedFile(DucklakeWriteFragment("nodel0.parquet", 64L, 0L, 3L, emptyList()), 1L, 1L, 0L)
        val noDelRight = FlushedInlinedFile(DucklakeWriteFragment("nodel1.parquet", 64L, 0L, 1L, emptyList()), 2L, 2L, 2L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(listOf(noDelLeft, noDelRight), emptyList(), 4L)
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("row-id ranges overlap")

        // Unchanged rejection: duplicate rowIdStart still rejects even when left has a deleteFragment.
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(listOf(sv0File, sv1File.copy(rowIdStart = 0L)), emptyList(), 4L)
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("row-id ranges overlap")

        // In-transaction validation accepts one output per physical table and still rejects merged/mismatched outputs.
        ctx.execute(
            "INSERT INTO ducklake_inlined_data_tables VALUES " +
                "(1, 'ducklake_inlined_data_1_0', 0), (1, 'ducklake_inlined_data_1_1', 1)",
        )
        ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
        ctx.execute("CREATE TABLE ducklake_inlined_data_1_1 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
        ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2), (1, 1, NULL), (0, 2, 3), (0, 3, NULL)")
        ctx.execute("INSERT INTO ducklake_inlined_data_1_1 VALUES (2, 4, NULL)")

        val validated = FlushInlinedDataValidator.validateInTransaction(
            ctx, reads, tableId = 1L, files = listOf(sv0File, sv1File), existingFileDeletes = emptyList(),
            readSnapshotId = 4L, currentSnapshotId = 4L,
        )
        assertThat(validated.inlineTablesToDrain.map { it.name })
            .containsExactly("ducklake_inlined_data_1_0", "ducklake_inlined_data_1_1")

        // Merging both physical tables into 1 output still rejects.
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = listOf(sv0File), existingFileDeletes = emptyList(),
                readSnapshotId = 4L, currentSnapshotId = 4L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("expected 2 output file")

        // Wrong rowIdStart on sv1 still rejects against the physical table's min(row_id).
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = listOf(sv0File, sv1File.copy(rowIdStart = 1L)),
                existingFileDeletes = emptyList(), readSnapshotId = 4L, currentSnapshotId = 4L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("rowIdStart=2")
    }

    @Test
    fun relativeSingleSegmentCollisionAcrossTableIdsSharingCanonicalDirectoryRejectsWhilePreservingTableLocalOutputs() =
        database { ctx, reads, recording ->
            // Table 1 (current target) lives at /data/lake/main/t (schema 1 'main/', table 1 't/').
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // Table 2 shares canonical directory /data/lake/main/t (e.g., dropped table recreated at same path).
            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 't', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 1, 'shared-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (21, 2, 1, NULL, 20, 1, 1, 'shared-del.parquet', true)")

            // Table 3 lives in a DIFFERENT canonical directory (/data/lake/main/other), with 'other-local.parquet'.
            ctx.execute("INSERT INTO ducklake_table VALUES (3, 1, 0, 'other/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (30, 3, 1, NULL, 1, 'other-local.parquet', true)")

            // Table 4 has the SAME table path 't/' in a DIFFERENT schema (/data/lake/other_schema/t).
            ctx.execute("INSERT INTO ducklake_schema VALUES (2, 0, 'other_schema/', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (4, 2, 0, 't/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (40, 4, 1, NULL, 1, 'other-schema-local.parquet', true)")

            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)

            // 1. Relative single-segment data file colliding with table 2's relative data file must reject.
            val collidingData = DucklakeWriteFragment("shared-data.parquet", 100L, 0L, 1L, emptyList())
            recording.reset()
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(collidingData, 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_data_file")
            assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)

            // 2. Relative single-segment attached delete colliding with table 2's relative delete file must reject.
            val freshData = DucklakeWriteFragment("fresh-data.parquet", 100L, 0L, 1L, emptyList())
            val collidingDel = DucklakeDeleteFragment(0L, "shared-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(freshData, 1L, 1L, 0L, collidingDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_delete_file")

            // 3. Different path encoding resolving to the SAME canonical directory (/data/lake/main/t):
            //    table 5 has empty schema + table.path='main/t/', table 6 has absolute table.path='/data/lake/main/t/',
            //    table 7 has non-canonical table.path='./t/'.
            ctx.execute("INSERT INTO ducklake_schema VALUES (3, 0, '', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (5, 3, 0, 'main/t/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (50, 5, 1, NULL, 1, 'split-shared.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (6, 1, 0, '/data/lake/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (60, 6, 1, NULL, 1, 'abs-dir-shared.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (7, 1, 0, './t/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (70, 7, 1, NULL, 1, 'noncanon-dir-shared.parquet', true)")
            for (name in listOf("split-shared.parquet", "abs-dir-shared.parquet", "noncanon-dir-shared.parquet")) {
                val frag = DucklakeWriteFragment(name, 100L, 0L, 1L, emptyList())
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(frag, 1L, 1L, 0L, freshDel)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("ducklake_data_file")
            }

            // 4. Valid controls: table-local relative outputs sharing filenames with tables in OTHER directories
            //    (table 3 in main/other, table 4 in other_schema/t) and fresh filenames in the shared directory succeed.
            for (validName in listOf("fresh-data.parquet", "other-local.parquet", "other-schema-local.parquet")) {
                val frag = DucklakeWriteFragment(validName, 100L, 0L, 1L, emptyList())
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(frag, 1L, 1L, 0L, freshDel)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
            }

            // 5. Shared external absolute directory (/external/shared/) and shared root (empty schema + table)
            //    both catch relative single-segment collisions across table IDs.
            ctx.execute("INSERT INTO ducklake_table VALUES (8, 3, 0, '', true), (9, 3, 0, '', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (80, 8, 1, NULL, 1, 'root-shared.parquet', true)")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (9, 'ducklake_inlined_data_9_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_9_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_9_0 VALUES (0, 1, NULL)")
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 9L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment("root-shared.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_data_file")

            ctx.execute("INSERT INTO ducklake_table VALUES (10, 1, 0, '/external/shared/', false), (11, 1, 0, '/external/shared', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (100, 10, 1, NULL, 1, 'ext-shared.parquet', true)")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (11, 'ducklake_inlined_data_11_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_11_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_11_0 VALUES (0, 1, NULL)")
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 11L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment("ext-shared.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_data_file")

            // 6. Exceeding sibling lookup budget (> 64 sibling tables sharing one directory) fails closed.
            ctx.execute("INSERT INTO ducklake_table SELECT 200 + i, 1, 0, 't/', true FROM range(65) t(i)")
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(freshData, 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("sibling table metadata rows")
        }
}
