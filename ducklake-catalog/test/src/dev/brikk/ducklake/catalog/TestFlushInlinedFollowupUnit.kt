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
    fun mixedCaseFileUriSchemeAndAuthorityRespectCaseSensitivityOfPathPayload() =
        database { ctx, reads, recording ->
            ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // Mixed-case local URI sibling tables (FILE://LOCALHOST, file://LOCALHOST) + remote FILE://OTHERHOST.
            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 'FILE://LOCALHOST/lake/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 1, 'SibData.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (21, 2, 1, NULL, 20, 1, 1, 'SibDel.parquet', true)")
            ctx.execute("INSERT INTO ducklake_schema VALUES (3, 0, 'file://LOCALHOST/lake/main', false)")
            ctx.execute("INSERT INTO ducklake_table VALUES (3, 3, 0, 't/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (30, 3, 1, NULL, 1, 'SchData.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (4, 1, 0, 'FILE://OTHERHOST/lake/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (40, 4, 1, NULL, 1, 'RemoteData.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (41, 4, 1, NULL, 40, 1, 1, 'RemoteDel.parquet', true)")
            // Mixed-case registered absolute data/delete paths and queue entries.
            ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 1, 'FILE://LOCALHOST/lake/main/t/AbsData.parquet', false)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (11, 1, 1, NULL, 10, 1, 1, 'FiLe:/lake/main/t/AbsDel.parquet', false)")
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion VALUES " +
                    "(810, 'FILE://LOCALHOST/lake/main/t/QExact.parquet', false), " +
                    "(811, 'file://LocalHost/lake/main/t/sub/../QAlias.parquet', false), " +
                    "(812, 'FILE:///lake/main/t/QTriple.parquet', false), " +
                    "(813, 'FILE://OTHERHOST/lake/main/t/RemoteQ.parquet', false)",
            )
            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())
            fun absFrag(path: String) = DucklakeWriteFragment(
                path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
                footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
                partitionId = null, nameMap = null,
            )

            // 1. Mixed-case scheme/authority collisions with exact path payload case must reject (bounded SQL).
            for ((badFile, expectedMsg) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("SibData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "SibDel.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("SchData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(DucklakeWriteFragment("AbsData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "AbsDel.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("QExact.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(DucklakeWriteFragment("QAlias.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(DucklakeWriteFragment("QTriple.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(absFrag("file://otherhost/lake/main/t/RemoteData.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("file://otherhost/lake/main/t/RemoteDel.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_delete_file",
                FlushedInlinedFile(absFrag("file://otherhost/lake/main/t/RemoteQ.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
            )) {
                recording.reset()
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(badFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(expectedMsg)
                assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)
            }

            // 2. Path payload remains case-sensitive AND otherhost remains distinct from local.
            for (validFile in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("sibdata.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(DucklakeWriteFragment("absdata.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(DucklakeWriteFragment("qexact.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(DucklakeWriteFragment("RemoteData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, DucklakeDeleteFragment(0L, "RemoteDel.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)),
                FlushedInlinedFile(DucklakeWriteFragment("RemoteQ.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(absFrag("file://otherhost/lake/main/t/remotedata.parquet"), 1L, 1L, 0L, freshDel),
            )) {
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(validFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
            }
        }

    @Test
    fun unrelatedMixedCaseFileUriSiblingTablesDoNotBlockValidFlushWhileRealCollisionRejects() =
        database { ctx, reads, recording ->
            ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // 65 unrelated mixed-case sibling tables + 65 unrelated tables under a matching mixed-case schema +
            // 65 unrelated mixed-case queued paths with the SAME leaf filename 'fresh.parquet'.
            ctx.execute(
                "INSERT INTO ducklake_table " +
                    "SELECT 100 + i, 1, 0, 'FILE://LOCALHOST/unrelated/t' || i || '/', false FROM range(65) t(i)",
            )
            ctx.execute("INSERT INTO ducklake_schema VALUES (5, 0, 'file://LOCALHOST/lake/main', false)")
            ctx.execute(
                "INSERT INTO ducklake_table " +
                    "SELECT 200 + i, 5, 0, 'other_' || i || '/', true FROM range(65) t(i)",
            )
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion " +
                    "SELECT 900 + i, 'FILE://LOCALHOST/unrelated/t' || i || '/fresh.parquet', false FROM range(65) t(i)",
            )

            // Actual colliding siblings + case-distinct sibling (/Lake vs /lake) + actual colliding queued entry.
            ctx.execute("INSERT INTO ducklake_table VALUES (300, 1, 0, 'FILE://LOCALHOST/lake/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (300, 300, 1, NULL, 1, 'RealData.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (301, 300, 1, NULL, 300, 1, 1, 'RealDel.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (301, 5, 0, 't/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (302, 301, 1, NULL, 1, 'SchReal.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (302, 1, 0, 'FILE://LOCALHOST/Lake/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (303, 302, 1, NULL, 1, 'CaseOnly.parquet', true)")
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion VALUES " +
                    "(999, 'FILE://LOCALHOST/lake/main/t/QueuedReal.parquet', false)",
            )

            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())

            // 1. Valid fresh output and case-distinct /Lake path must NOT be blocked by the 65+ unrelated FILE tables/queue entries.
            for (validName in listOf("fresh.parquet", "CaseOnly.parquet")) {
                recording.reset()
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L,
                        files = listOf(FlushedInlinedFile(DucklakeWriteFragment(validName, 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
                assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)
            }

            // 2. Actual mixed-case alias collisions still reject for sibling data/delete, schema+table, and queue.
            for ((badFile, expectedMsg) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("RealData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "RealDel.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("SchReal.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(DucklakeWriteFragment("QueuedReal.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
            )) {
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(badFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(expectedMsg)
            }
        }

    @Test
    fun twoMixedCaseAncestorSchemasPairRelativeVariantsPerSchemaBeforeCap() = database { ctx, reads, recording ->
        ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
        ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
        ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
        ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

        // Two mixed-case ancestor schemas: /lake/main (expects relative 't/') and /lake (expects 'main/t/' or 'main/').
        ctx.execute("INSERT INTO ducklake_schema VALUES (5, 0, 'file://LOCALHOST/lake/main', false)")
        ctx.execute("INSERT INTO ducklake_schema VALUES (6, 0, 'FILE://LOCALHOST/lake', false)")
        // 65 unrelated tables under /lake with relative 't/' resolve to /lake/t (NOT /lake/main/t).
        ctx.execute("INSERT INTO ducklake_table SELECT 200 + i, 6, 0, 't/', true FROM range(65) t(i)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (200, 200, 1, NULL, 1, 'UnrelatedLakeT.parquet', true)")

        // Actual colliding tables under both schemas.
        ctx.execute("INSERT INTO ducklake_table VALUES (400, 5, 0, 't/', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (400, 400, 1, NULL, 1, 'Sch5Coll.parquet', true)")
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (401, 400, 1, NULL, 400, 1, 1, 'Sch5Del.parquet', true)")
        ctx.execute("INSERT INTO ducklake_table VALUES (401, 6, 0, 'main/t/', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (402, 401, 1, NULL, 1, 'Sch6Coll.parquet', true)")
        ctx.execute("INSERT INTO ducklake_table VALUES (402, 6, 0, 'main/', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (403, 402, 1, NULL, 1, 't/Sch6AncColl.parquet', true)")

        val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
        val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())

        for (validName in listOf("fresh.parquet", "UnrelatedLakeT.parquet")) {
            recording.reset()
            assertThat(
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment(validName, 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                ).inlineTablesToDrain,
            ).hasSize(1)
            assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)
        }

        for ((badFile, expectedMsg) in listOf(
            FlushedInlinedFile(DucklakeWriteFragment("Sch5Coll.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
            FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "Sch5Del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
            FlushedInlinedFile(DucklakeWriteFragment("Sch6Coll.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
            FlushedInlinedFile(DucklakeWriteFragment("Sch6AncColl.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
        )) {
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(badFile),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining(expectedMsg)
        }
    }

    @Test
    fun unrelatedNonCanonicalSiblingTablesDoNotBlockValidFlushWhileRealAliasesReject() = database { ctx, reads, recording ->
        ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
        ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
        ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
        ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

        // 65 unrelated './archive/' tables with no files, plus 65 unrelated tables under './archive_sch/' and '/lake/archive//old_i/'.
        ctx.execute("INSERT INTO ducklake_table SELECT 100 + i, 1, 0, './archive/', true FROM range(65) t(i)")
        ctx.execute("INSERT INTO ducklake_schema VALUES (7, 0, './archive_sch/', true)")
        ctx.execute("INSERT INTO ducklake_table SELECT 200 + i, 7, 0, 't/', true FROM range(65) t(i)")
        ctx.execute("INSERT INTO ducklake_table SELECT 300 + i, 1, 0, '/lake/archive//old_' || i || '/', false FROM range(65) t(i)")

        // Real colliding non-canonical siblings + case-distinct './T/' sibling.
        ctx.execute("INSERT INTO ducklake_table VALUES (400, 1, 0, './t/', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (400, 400, 1, NULL, 1, 'DotSlashData.parquet', true)")
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (401, 400, 1, NULL, 400, 1, 1, 'DotSlashDel.parquet', true)")
        ctx.execute("INSERT INTO ducklake_table VALUES (401, 1, 0, '/lake/main//t/', false)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (402, 401, 1, NULL, 1, 'DoubleSlashData.parquet', true)")
        ctx.execute("INSERT INTO ducklake_schema VALUES (8, 0, './main/', true)")
        ctx.execute("INSERT INTO ducklake_table VALUES (402, 8, 0, 't/', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (403, 402, 1, NULL, 1, 'NonCanonSchData.parquet', true)")
        ctx.execute("INSERT INTO ducklake_schema VALUES (9, 0, 'other/', true)")
        ctx.execute("INSERT INTO ducklake_table VALUES (403, 9, 0, '../main/t/', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (404, 403, 1, NULL, 1, 'ParentTabData.parquet', true)")
        ctx.execute("INSERT INTO ducklake_table VALUES (404, 1, 0, './T/', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (405, 404, 1, NULL, 1, 'CaseDistinct.parquet', true)")

        val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
        val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())

        for (validName in listOf("fresh.parquet", "CaseDistinct.parquet")) {
            recording.reset()
            assertThat(
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment(validName, 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                ).inlineTablesToDrain,
            ).hasSize(1)
            assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)
        }

        for ((badFile, expectedMsg) in listOf(
            FlushedInlinedFile(DucklakeWriteFragment("DotSlashData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
            FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "DotSlashDel.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
            FlushedInlinedFile(DucklakeWriteFragment("DoubleSlashData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
            FlushedInlinedFile(DucklakeWriteFragment("NonCanonSchData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
            FlushedInlinedFile(DucklakeWriteFragment("ParentTabData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
        )) {
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(badFile),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining(expectedMsg)
        }
    }
}
