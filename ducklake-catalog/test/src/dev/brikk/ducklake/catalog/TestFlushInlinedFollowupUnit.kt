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
import org.jooq.impl.DSL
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

        // Unchanged rejection: delete-free files whose physical ranges overlap (or share start) still reject.
        val noDelLeft = FlushedInlinedFile(DucklakeWriteFragment("nodel0.parquet", 64L, 0L, 3L, emptyList()), 1L, 1L, 0L)
        val noDelRight = FlushedInlinedFile(DucklakeWriteFragment("nodel1.parquet", 64L, 0L, 1L, emptyList()), 2L, 2L, 2L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(listOf(noDelLeft, noDelRight), emptyList(), 4L)
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("row-id ranges overlap")
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(listOf(noDelLeft, noDelRight.copy(rowIdStart = 0L)), emptyList(), 4L)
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

    @Test
    fun sharedRowIdStartAcrossUpdatedSchemaVersionsMatchesOneToOneByValidatedSignature() = database { ctx, reads, _ ->
        ctx.execute("INSERT INTO ducklake_snapshot VALUES (3), (4), (5)")
        ctx.execute(
            "INSERT INTO ducklake_inlined_data_tables VALUES " +
                "(1, 'ducklake_inlined_data_1_0', 0), (1, 'ducklake_inlined_data_1_1', 1)",
        )
        ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
        ctx.execute("CREATE TABLE ducklake_inlined_data_1_1 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
        // Native shape after UPDATE in sv0 -> ALTER TABLE -> repeated UPDATE of row_id 0 in sv1:
        // sv0 has row_ids [0, 1, 0], sv1 has row_ids [0, 0] -> both have min(row_id) == 0.
        ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2), (1, 1, NULL), (0, 2, 4)")
        ctx.execute("INSERT INTO ducklake_inlined_data_1_1 VALUES (0, 4, 5), (0, 5, NULL)")

        val sv0 = FlushedInlinedFile(
            DucklakeWriteFragment("sv0.parquet", 128L, 0L, 3L, emptyList()),
            beginSnapshot = 1L, partialMax = 2L, rowIdStart = 0L,
            deleteFragment = DucklakeDeleteFragment(0L, "sv0-del.parquet", 2L, 64L, 0L, 2L, "parquet", 2L, 4L),
        )
        val sv1 = FlushedInlinedFile(
            DucklakeWriteFragment("sv1.parquet", 128L, 0L, 2L, emptyList()),
            beginSnapshot = 4L, partialMax = 5L, rowIdStart = 0L,
            deleteFragment = DucklakeDeleteFragment(0L, "sv1-del.parquet", 1L, 64L, 0L, 1L, "parquet", 5L, 5L),
        )

        // Both orderings pass input validation and match 1-to-1 in transaction.
        for (pair in listOf(listOf(sv0, sv1), listOf(sv1, sv0))) {
            FlushInlinedDataValidator.validateInputs(pair, emptyList(), 5L)
            val validated = FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = pair, existingFileDeletes = emptyList(),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            )
            assertThat(validated.inlineTablesToDrain.map { it.name })
                .containsExactly("ducklake_inlined_data_1_0", "ducklake_inlined_data_1_1")
        }

        // Duplicate sv0 signature (omitting sv1) must reject.
        val dupSv0 = sv0.copy(
            fragment = sv0.fragment.copy(path = "dup-sv0.parquet"),
            deleteFragment = sv0.deleteFragment!!.copy(path = "dup-sv0-del.parquet"),
        )
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = listOf(sv0, dupSv0), existingFileDeletes = emptyList(),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("recordCount")

        // Wrong deleteCount on sv1 must reject.
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L,
                files = listOf(sv0, sv1.copy(deleteFragment = sv1.deleteFragment!!.copy(deleteCount = 2L))),
                existingFileDeletes = emptyList(), readSnapshotId = 5L, currentSnapshotId = 5L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("deleteCount")
    }

    @Test
    fun siblingAndSameTableSeparatorAliasCollisionsRejectAtomicallyForDataAndDeleteFiles() =
        database { ctx, reads, recording ->
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // Sibling table 2 shares /data/lake/main/t with separator-aliased data & delete paths.
            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 't/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 1, 'sub//out.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (21, 2, 1, NULL, 20, 1, 1, 'sub///del.parquet', true)")
            // Same table 1 also has a separator-aliased data path.
            ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 1, 'same//data.parquet', true)")

            val freshDel = DucklakeDeleteFragment(0L, "sub/fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("sub/fresh.parquet", 100L, 0L, 1L, emptyList())

            // 1. Output sub/out.parquet collides with sibling sub//out.parquet in ducklake_data_file.
            recording.reset()
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment("sub/out.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_data_file")
            assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)

            // 2. Attached delete sub/del.parquet collides with sibling sub///del.parquet in ducklake_delete_file.
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(
                        FlushedInlinedFile(
                            freshData, 1L, 1L, 0L,
                            DucklakeDeleteFragment(0L, "sub/del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L),
                        ),
                    ),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_delete_file")

            // 3. Output same/data.parquet collides with same-table same//data.parquet.
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment("same/data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_data_file")

            // 4. Valid controls: same filename in a different subdirectory (other/out.parquet) and fresh name succeed.
            for (validPath in listOf("other/out.parquet", "sub/fresh.parquet")) {
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L,
                        files = listOf(FlushedInlinedFile(DucklakeWriteFragment(validPath, 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
            }
        }

    @Test
    fun externalAbsoluteOutputMatchesSiblingTableAncestorRootAndAllowsFreshExternalPaths() =
        database { ctx, reads, recording ->
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, NULL)")

            // Sibling table 2 lives at external root /external/archive with relative files under p/.
            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, '/external/archive', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 1, 'p/out.parquet', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (21, 2, 1, NULL, 1, 'p//alias.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (22, 2, 1, NULL, 20, 1, 1, 'p/del.parquet', true)")

            // Sibling table 3 lives under external absolute schema /external_s + relative table arch/.
            ctx.execute("INSERT INTO ducklake_schema VALUES (2, 0, '/external_s/', false)")
            ctx.execute("INSERT INTO ducklake_table VALUES (3, 2, 0, 'arch/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (30, 3, 1, NULL, 1, 'nested/q/out.parquet', true)")

            fun absFrag(path: String) = DucklakeWriteFragment(
                path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
                footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
                partitionId = null, nameMap = null,
            )

            // 1. Absolute outputs under sibling's external ancestor root must reject (data, delete, separator alias, schema+table).
            val collisions = listOf(
                "/external/archive/p/out.parquet" to "ducklake_data_file",
                "/external/archive/p/alias.parquet" to "ducklake_data_file",
                "/external/archive/p/del.parquet" to "ducklake_delete_file",
                "/external_s/arch/nested/q/out.parquet" to "ducklake_data_file",
            )
            for ((path, expectedTable) in collisions) {
                recording.reset()
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(absFrag(path), 1L, 1L, 0L)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(expectedTable)
                assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)
            }

            // 2. Valid controls: fresh path under /external/archive/p/ and unrelated external path succeed.
            for (fresh in listOf("/external/archive/p/fresh.parquet", "/external/other/p/out.parquet")) {
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(absFrag(fresh), 1L, 1L, 0L)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
            }

            // 3. Sibling absolute schema ABOVE data_path (/warehouse) + relative table (lake/a) landing under
            //    data_path (/warehouse/lake/a) must reject collisions and allow fresh outputs.
            ctx.execute("UPDATE ducklake_metadata SET value = '/warehouse/lake' WHERE key = 'data_path'")
            ctx.execute("UPDATE ducklake_schema SET path = '', path_is_relative = true WHERE schema_id = 1")
            ctx.execute("UPDATE ducklake_table SET path = 'a/', path_is_relative = true WHERE table_id = 1")
            ctx.execute("INSERT INTO ducklake_schema VALUES (4, 0, '/warehouse', false)")
            ctx.execute("INSERT INTO ducklake_table VALUES (4, 4, 0, 'lake/a', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (40, 4, 1, NULL, 1, 'out.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (41, 4, 1, NULL, 40, 1, 1, 'del.parquet', true)")
            for (bad in listOf(
                DucklakeWriteFragment("out.parquet", 100L, 0L, 1L, emptyList()) to "ducklake_data_file",
                absFrag("/warehouse/lake/a/out.parquet") to "ducklake_data_file",
                DucklakeWriteFragment("del.parquet", 100L, 0L, 1L, emptyList()) to "ducklake_delete_file",
            )) {
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(bad.first, 1L, 1L, 0L)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(bad.second)
            }
            val freshUnderRoot = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())
            assertThat(
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(freshUnderRoot, 1L, 1L, 0L)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                ).inlineTablesToDrain,
            ).hasSize(1)
        }

    @Test
    fun siblingRelativeParentTraversalResolvesAgainstSiblingDirectoryForDataAndDeleteFiles() =
        database { ctx, reads, recording ->
            // Re-point table 1 to main/b/, add sibling table 2 at main/a/ and table 3 at main/c/.
            ctx.execute("UPDATE ducklake_table SET path = 'b/' WHERE table_id = 1")
            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 'a/', true), (3, 1, 0, 'c/', true)")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // Sibling table 2 (main/a/) registers relative '../b/out.parquet' (data), '../b/del.parquet' (delete),
            // and '../c/other.parquet' (resolves to main/c/, NOT main/b/).
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 1, '../b/out.parquet', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (21, 2, 1, NULL, 1, '../c/other.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (22, 2, 1, NULL, 20, 1, 1, '../b/del.parquet', true)")
            // Same table 1 (main/b/) registers relative '../b/self.parquet'.
            ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 1, '../b/self.parquet', true)")

            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())
            val absCollision = DucklakeWriteFragment(
                path = "/data/lake/main/b/out.parquet", pathIsRelative = false, fileFormat = "parquet",
                fileSizeBytes = 100L, footerSize = 0L, recordCount = 1L, columnStats = emptyList(),
                partitionValues = emptyMap(), partitionId = null, nameMap = null,
            )

            // 1. Relative and absolute outputs on table 1 colliding with sibling's '../b/out.parquet' must reject.
            for (frag in listOf(DucklakeWriteFragment("out.parquet", 100L, 0L, 1L, emptyList()), absCollision)) {
                recording.reset()
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(frag, 1L, 1L, 0L, freshDel)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("ducklake_data_file")
                assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)
            }

            // 2. Delete output colliding with sibling's '../b/del.parquet' in ducklake_delete_file must reject.
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(
                        FlushedInlinedFile(
                            freshData, 1L, 1L, 0L,
                            DucklakeDeleteFragment(0L, "del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L),
                        ),
                    ),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_delete_file")

            // 3. Same-table '../b/self.parquet' collides with 'self.parquet'.
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment("self.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_data_file")

            // 4. Valid controls: 'fresh.parquet' and 'other.parquet' (sibling's '../c/other.parquet' is in main/c/) succeed.
            for (validName in listOf("fresh.parquet", "other.parquet")) {
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L,
                        files = listOf(FlushedInlinedFile(DucklakeWriteFragment(validName, 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
            }
        }

    @Test
    fun deepPathWorkExplosionHitsCumulativePathBudgetBeforeSqlExplosion() = database { ctx, reads, recording ->
        ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 'other/', true)")
        ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
        ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
        ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, NULL)")

        // Single deep path (~3.8 KiB, ~1900 segments under data_path) and multi-file ~16 KiB deep paths
        // must hit the cumulative path work budget without exploding into thousands of queries or predicates.
        val deepPrefix = "a/".repeat(1900)
        val deepFrag = DucklakeWriteFragment("${deepPrefix}out.parquet", 100L, 0L, 1L, emptyList())
        assertThat(deepFrag.path.length).isLessThanOrEqualTo(DucklakeCleanupLimits.MAX_PATH_LENGTH)
        recording.reset()
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(deepFrag, 1L, 1L, 0L)),
                existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("work budget")
        assertThat(recording.sql.size).isLessThan(32)

        // 4 files (~16 KiB total) of moderate depth also stop at the cumulative per-flush budget before destructive work.
        val fourDeep = (0 until 4).map { idx ->
            val path = "d$idx/" + "s/".repeat(1900) + "f$idx.parquet"
            FlushedInlinedFile(DucklakeWriteFragment(path, 100L, 0L, 1L, emptyList()), 1L, 1L, idx.toLong())
        }
        recording.reset()
        assertThatThrownBy {
            FlushInlinedPathValidator.validateFreshPathsInTransaction(ctx, reads, 1L, fourDeep, emptyList())
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("work budget")
        assertThat(recording.sql.size).isLessThan(32)
    }

    @Test
    fun signatureMatchingRemainsLinearAtMaxTraversalCap() {
        val n = FlushInlinedDataValidator.MAX_TRAVERSAL_BUDGET
        val dummyTable = DSL.table(DSL.name("t"))
        val dummyField = DSL.field(DSL.name("c"), Long::class.java)
        val expected = ArrayList<FlushInlinedDataValidator.ExpectedInlineTable>(n)
        val files = ArrayList<FlushedInlinedFile>(n)
        for (i in 0 until n) {
            val snap = i.toLong() + 1L
            expected.add(
                FlushInlinedDataValidator.ExpectedInlineTable(
                    table = InlinedDataTable("ducklake_inlined_data_1_$i", dummyTable, dummyField, dummyField, dummyField),
                    recordCount = 2L, minBeginSnapshot = snap, maxBeginSnapshot = snap,
                    minRowId = 0L, deletedCount = 1L, minDeleteSnapshot = snap, maxDeleteSnapshot = snap,
                ),
            )
            files.add(
                FlushedInlinedFile(
                    fragment = DucklakeWriteFragment("f-$i.parquet", 64L, 0L, 2L, emptyList()),
                    beginSnapshot = snap, partialMax = snap, rowIdStart = 0L,
                    deleteFragment = DucklakeDeleteFragment(0L, "d-$i.parquet", 1L, 32L, 0L, 1L, "parquet", snap, snap),
                ),
            )
        }
        val startNanos = System.nanoTime()
        val matched = FlushInlinedDataValidator.matchOutputsToExpectedTables(files.asReversed(), expected, n.toLong() + 1L)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertThat(matched).hasSize(n)
        assertThat(elapsedMs).isLessThan(5_000L)

        // A single mismatched file at the 65,536 cap still rejects cleanly and quickly.
        val badFiles = files.toMutableList()
        badFiles[n - 1] = badFiles[n - 1].copy(fragment = badFiles[n - 1].fragment.copy(recordCount = 3L))
        assertThatThrownBy {
            FlushInlinedDataValidator.matchOutputsToExpectedTables(badFiles, expected, n.toLong() + 1L)
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("recordCount")
    }

    @Test
    fun relativeScheduledQueueEscapeReenterResolvesAgainstCatalogRootAndAllowsUnrelatedPaths() =
        database { ctx, reads, _ ->
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")
            // Relative queue entries escaping /data/lake and re-entering /data/lake/main/t or /data/external,
            // plus an unrelated escape to /data/other/main/t/unrelated.parquet.
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion VALUES " +
                    "(500, '../lake/main/t/out.parquet', true), " +
                    "(501, '../lake/main/t/del.parquet', true), " +
                    "(502, '../external/ext.parquet', true), " +
                    "(503, '../other/main/t/unrelated.parquet', true)",
            )
            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            fun absFrag(path: String) = DucklakeWriteFragment(
                path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
                footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
                partitionId = null, nameMap = null,
            )

            // Escaped-and-reentered relative queue entries collide with both relative and absolute outputs.
            for (badFile in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("out.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(absFrag("/data/lake/main/t/out.parquet"), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(absFrag("/data/external/ext.parquet"), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(
                    DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L,
                    DucklakeDeleteFragment(0L, "del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L),
                ),
            )) {
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(badFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("scheduled for deletion (aliased)")
            }

            // Valid unrelated path: ../other/main/t/unrelated.parquet resolves to /data/other/..., not /data/lake/...
            for (validFrag in listOf(
                DucklakeWriteFragment("unrelated.parquet", 100L, 0L, 1L, emptyList()),
                absFrag("/data/lake/main/t/unrelated.parquet"),
            )) {
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(validFrag, 1L, 1L, 0L, freshDel)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
            }
        }
}
