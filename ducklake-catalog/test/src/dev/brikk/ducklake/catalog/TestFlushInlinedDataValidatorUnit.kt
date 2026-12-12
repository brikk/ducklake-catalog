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
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.RecordMapper
import org.jooq.ResultQuery
import org.jooq.SQLDialect
import org.jooq.conf.Settings
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import java.sql.DriverManager

internal class TestFlushInlinedDataValidatorUnit {
    @Test
    fun inlineTableValidationUsesSingleRowAggregateWithoutTransferringRows() = database { ctx, reads, recording ->
        ctx.execute(
            "INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)",
        )
        ctx.execute(
            "CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT, id INT)",
        )
        ctx.execute(
            "INSERT INTO ducklake_inlined_data_1_0 " +
                "SELECT i, 1, CASE WHEN i < 10 THEN 2 ELSE NULL END, i::INT FROM range(1000) t(i)",
        )
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = emptyList(),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("expected 1 output file")

        val dataTableQueries = recording.sql.filter { it.contains("from \"ducklake_inlined_data_1_0\"") }
        assertThat(dataTableQueries).hasSize(1)
        assertThat(dataTableQueries.single()).doesNotContain("select *").contains("count(")
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(1)
    }

    @Test
    fun inlinedFileDeletesStopEarlyWhenCoverageIsMissingAndChunkCatalogLookups() = database { ctx, reads, recording ->
        ctx.execute(
            "CREATE TABLE ducklake_inlined_delete_1 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)",
        )
        ctx.execute(
            "INSERT INTO ducklake_inlined_delete_1 " +
                "SELECT f, p, 1 FROM range(600) t(f), range(5) r(p)",
        )

        // Empty existingFileDeletes must stop after transferring at most 1 grouped row.
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = emptyList(),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("missing inlined-deleted data_file_id")
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(1)

        // Matching 300 distinct file_ids must page the grouped ledger and chunk data/delete/path lookups at <= 256.
        ctx.execute("DELETE FROM ducklake_inlined_delete_1 WHERE file_id >= 300")
        ctx.execute(
            "INSERT INTO ducklake_data_file " +
                "(data_file_id, table_id, begin_snapshot, end_snapshot, record_count, path, path_is_relative) " +
                "SELECT f, 1, 1, NULL, 10, 'data-' || f || '.parquet', true FROM range(300) t(f)",
        )
        recording.reset()
        val replacements = (0L until 300L).map { fid ->
            DucklakeDeleteFragment(fid, "del-$fid.parquet", 5L, 100L, 0L, 5L, "parquet", 1L, 1L)
        }
        val validated = FlushInlinedDataValidator.validateInTransaction(
            ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = replacements,
            readSnapshotId = 2L, currentSnapshotId = 2L,
        )
        assertThat(validated.hasInlinedFileDeletesToDrain).isTrue()
        assertThat(validated.retiredDeleteEndSnapshots).isEmpty()
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(256)
        assertThat(recording.sql.filter { it.contains("ducklake_inlined_delete_1") && it.contains("group by") })
            .hasSize(2)
            .allSatisfy { sql -> assertThat(sql).contains("limit ") }
        assertThat(recording.sql.filter { it.contains("ducklake_data_file") && it.contains("\"data_file_id\" in") })
            .hasSize(2)
        // All-relative catalog with >256 candidates runs 1 preflight instead of repeating global scans per chunk.
        assertThat(recording.sql.filter { it.contains("ducklake_data_file") && it.contains("\"path_is_relative\" = false") })
            .hasSize(1)
        assertThat(recording.sql.filter { it.contains("ducklake_files_scheduled_for_deletion") })
            .hasSize(1)
            .allSatisfy { sql -> assertThat(sql).contains("limit 1") }
    }

    @Test
    fun corruptInlineMetadataRejectsWithCorruptionAndConcurrentCommitWithLogicalConflict() = database { ctx, reads, _ ->
        ctx.execute(
            "INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)",
        )
        ctx.execute(
            "CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)",
        )
        val cases = listOf(
            "INSERT INTO ducklake_inlined_data_1_0 VALUES (NULL, 1, NULL)",
            "INSERT INTO ducklake_inlined_data_1_0 VALUES (-1, 1, NULL)",
            "INSERT INTO ducklake_inlined_data_1_0 VALUES (0, NULL, NULL)",
            "INSERT INTO ducklake_inlined_data_1_0 VALUES (0, -1, NULL)",
            "INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 2, 1)",
            "INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 3, NULL)",
            "INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 3)",
        )
        for (insert in cases) {
            ctx.execute("DELETE FROM ducklake_inlined_data_1_0")
            ctx.execute(insert)
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = emptyList(),
                    readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }

        // Under READ COMMITTED, if snapshot 3 actually committed concurrently, seeing begin/end=3
        // while tx.currentSnapshotId is still 2 must raise non-retryable LogicalConflictException.
        ctx.execute("INSERT INTO ducklake_snapshot VALUES (3)")
        ctx.execute("DELETE FROM ducklake_inlined_data_1_0")
        ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 3)")
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = emptyList(),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(LogicalConflictException::class.java)
    }

    @Test
    fun corruptInlinedDeleteLedgerAndPriorDeleteFilesRejectSafely() = database { ctx, reads, _ ->
        ctx.execute(
            "CREATE TABLE ducklake_inlined_delete_1 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)",
        )
        for (insert in listOf(
            "INSERT INTO ducklake_inlined_delete_1 VALUES (NULL, 0, 1)",
            "INSERT INTO ducklake_inlined_delete_1 VALUES (-1, 0, 1)",
            "INSERT INTO ducklake_inlined_delete_1 VALUES (10, NULL, 1)",
            "INSERT INTO ducklake_inlined_delete_1 VALUES (10, -1, 1)",
            "INSERT INTO ducklake_inlined_delete_1 VALUES (10, 0, NULL)",
            "INSERT INTO ducklake_inlined_delete_1 VALUES (10, 0, -1)",
            "INSERT INTO ducklake_inlined_delete_1 VALUES (10, 0, 5)",
        )) {
            ctx.execute("DELETE FROM ducklake_inlined_delete_1")
            ctx.execute(insert)
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = emptyList(),
                    readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }

        // Duplicate active delete files for one data_file_id must reject as corruption.
        ctx.execute("DELETE FROM ducklake_inlined_delete_1")
        ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 2, 2)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 5, 'd10.parquet', true)")
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 1, NULL, 10, 1, 1, 'del100.parquet', true)")
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (101, 1, 1, NULL, 10, 1, 1, 'del101.parquet', true)")
        val rep = DucklakeDeleteFragment(10L, "rep.parquet", 2L, 100L, 0L, 1L, "parquet", 1L, 2L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("Multiple active delete files")

        // NULL prior delete_count fails closed (not catalog corruption) so unknown prior deletes cannot be dropped.
        ctx.execute("DELETE FROM ducklake_delete_file")
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 1, NULL, 10, 1, NULL, 'del100.parquet', true)")
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("NULL delete_count")

        // Non-positive prior delete_count rejects as corruption.
        ctx.execute("UPDATE ducklake_delete_file SET delete_count = 0 WHERE delete_file_id = 100")
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("Non-positive active delete file delete_count")
    }

    @Test
    fun priorActiveDeleteWithNullPartialMaxHandlesSingletonAndMultiPositionBounds() = database { ctx, reads, _ ->
        ctx.execute("INSERT INTO ducklake_snapshot VALUES (3), (4), (5)")
        ctx.execute(
            "CREATE TABLE ducklake_inlined_delete_1 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)",
        )
        ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 2, 2)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 5, 'd10.parquet', true)")

        // Singleton prior (delete_count=1, begin=3, partial_max=NULL): its only position is at 3, so max must be 3.
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 3, NULL, 10, NULL, 1, 'prior.parquet', true)")
        val singletonAt3 = DucklakeDeleteFragment(10L, "rep3.parquet", 2L, 100L, 0L, 1L, "parquet", 2L, 3L)
        assertThat(
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(singletonAt3),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            ).hasInlinedFileDeletesToDrain,
        ).isTrue()
        val singletonAt4 = DucklakeDeleteFragment(10L, "rep4.parquet", 2L, 100L, 0L, 1L, "parquet", 2L, 4L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(singletonAt4),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("embeddedSnapshotMax")

        // Multi-position prior (delete_count=2, begin=3, partial_max=NULL): upstream flush file may span [3, 5].
        ctx.execute("UPDATE ducklake_delete_file SET delete_count = 2 WHERE delete_file_id = 100")
        val validAt4 = DucklakeDeleteFragment(10L, "rep4.parquet", 3L, 100L, 0L, 1L, "parquet", 2L, 4L)
        assertThat(
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(validAt4),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            ).hasInlinedFileDeletesToDrain,
        ).isTrue()

        val tooLowMax = DucklakeDeleteFragment(10L, "rep2.parquet", 3L, 100L, 0L, 1L, "parquet", 2L, 2L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(tooLowMax),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("embeddedSnapshotMax")

        val wrongCount = DucklakeDeleteFragment(10L, "rep2c.parquet", 2L, 100L, 0L, 1L, "parquet", 2L, 3L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(wrongCount),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("deleteCount")
            .hasMessageContaining("metadata-only validation")
    }

    @Test
    fun pathFreshnessRejectsRegisteredScheduledAndAliasedPathsWithBoundedQueries() = database { ctx, reads, recording ->
        ctx.execute(
            "CREATE TABLE ducklake_inlined_delete_1 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)",
        )
        ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 0, 1)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 5, 'existing-data.parquet', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (11, 1, 1, NULL, 5, 'other-data.parquet', true)")
        ctx.execute(
            "INSERT INTO ducklake_delete_file VALUES (100, 1, 1, 1, 11, 1, 1, 'ended-del.parquet', true)",
        )
        ctx.execute(
            "INSERT INTO ducklake_files_scheduled_for_deletion VALUES (200, '/data/lake/main/t/queued-abs.parquet', false)",
        )
        ctx.execute(
            "INSERT INTO ducklake_files_scheduled_for_deletion VALUES (201, 'main/t/queued-rel.parquet', true)",
        )

        // 1. Reusing registered data file path (including ./ alias) rejects.
        for (path in listOf("existing-data.parquet", "./existing-data.parquet")) {
            val rep = DucklakeDeleteFragment(10L, path, 1L, 100L, 0L, 1L, "parquet", 1L, 1L)
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
                    readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_data_file")
        }

        // 2. Reusing historical/ended delete file path rejects.
        val reuseEnded = DucklakeDeleteFragment(10L, "ended-del.parquet", 1L, 100L, 0L, 1L, "parquet", 1L, 1L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(reuseEnded),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("ducklake_delete_file")

        // 3. Reusing pending deletion-queue paths (both absolute and catalog-root-relative) rejects.
        for (path in listOf("queued-abs.parquet", "./queued-abs.parquet", "queued-rel.parquet")) {
            val rep = DucklakeDeleteFragment(10L, path, 1L, 100L, 0L, 1L, "parquet", 1L, 1L)
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
                    readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_files_scheduled_for_deletion")
        }

        // 4. Relative vs absolute alias between data and attached delete file rejects inside transaction.
        ctx.execute("DELETE FROM ducklake_inlined_delete_1")
        ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
        ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
        ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")
        val absDataFrag = DucklakeWriteFragment(
            path = "/data/lake/main/t/shared.parquet",
            pathIsRelative = false,
            fileFormat = "parquet",
            fileSizeBytes = 100L,
            footerSize = 0L,
            recordCount = 1L,
            columnStats = emptyList(),
            partitionValues = emptyMap(),
            partitionId = null,
            nameMap = null,
        )
        val relDelFrag = DucklakeDeleteFragment(0L, "shared.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
        recording.reset()
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(absDataFrag, 1L, 1L, 0L, relDelFrag)),
                existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("collides with another output")
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(1)
    }

    @Test
    fun endedDeleteHistoryRejectsBackdatingOnActiveAndRetiredFilesAndBoundsRetiredVisibility() =
        database { ctx, reads, _ ->
            ctx.execute("INSERT INTO ducklake_snapshot VALUES (3), (4)")
            ctx.execute(
                "CREATE TABLE ducklake_inlined_delete_1 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)",
            )
            ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 10, 'd10.parquet', true)")

            // Active file with ended delete [2, 4), active delete [4, NULL), and inlined delete at 3:
            // replacement min=3 overlaps [2, 4) and must reject.
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 2, 4, 10, NULL, 1, 'plain1.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (101, 1, 4, NULL, 10, NULL, 2, 'plain2.parquet', true)")
            ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 5, 3)")
            val backdated = DucklakeDeleteFragment(10L, "rep-bad.parquet", 3L, 100L, 0L, 1L, "parquet", 3L, 4L)
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(backdated),
                    readSnapshotId = 4L, currentSnapshotId = 4L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("overlaps ended delete-file history")

            // Adjacent ended history [2, 3), active [3, NULL), inlined at 4: promoting cumulative active
            // plain delete to tagged [3, 4] would re-tag positions inherited from [2, 3) at 3 and corrupt CDC.
            ctx.execute("DELETE FROM ducklake_delete_file")
            ctx.execute("DELETE FROM ducklake_inlined_delete_1")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 2, 3, 10, NULL, 1, 'plain1.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (101, 1, 3, NULL, 10, NULL, 2, 'plain2.parquet', true)")
            ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 5, 4)")
            val cumulativePromo = DucklakeDeleteFragment(10L, "rep-promo.parquet", 3L, 100L, 0L, 1L, "parquet", 3L, 4L)
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(cumulativePromo),
                    readSnapshotId = 4L, currentSnapshotId = 4L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("CDC")

            // Single active plain delete [2, NULL) with NO ended predecessor + inlined at 4 -> allowed.
            ctx.execute("DELETE FROM ducklake_delete_file WHERE delete_file_id = 100")
            ctx.execute("UPDATE ducklake_delete_file SET begin_snapshot = 2 WHERE delete_file_id = 101")
            val singlePlainPromo = DucklakeDeleteFragment(10L, "rep-ok.parquet", 3L, 100L, 0L, 1L, "parquet", 2L, 4L)
            assertThat(
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(singlePlainPromo),
                    readSnapshotId = 4L, currentSnapshotId = 4L,
                ).retiredDeleteEndSnapshots,
            ).isEmpty()

            // Retired file [1, 4) with NO ended delete history and inlined delete at 2 -> allowed, bounded by end=4.
            ctx.execute("DELETE FROM ducklake_delete_file")
            ctx.execute("DELETE FROM ducklake_inlined_delete_1")
            ctx.execute("UPDATE ducklake_data_file SET end_snapshot = 4 WHERE data_file_id = 10")
            ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 5, 2)")
            val retiredValid = DucklakeDeleteFragment(10L, "rep-ret.parquet", 1L, 100L, 0L, 1L, "parquet", 2L, 2L)
            val validated = FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(retiredValid),
                readSnapshotId = 4L, currentSnapshotId = 4L,
            )
            assertThat(validated.retiredDeleteEndSnapshots).containsExactlyEntriesOf(mapOf(10L to 4L))

            // Retired file [1, 4) WITH ended delete [2, 4) and inlined delete at 3 -> must reject!
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 2, 4, 10, NULL, 1, 'plain1.parquet', true)")
            ctx.execute("DELETE FROM ducklake_inlined_delete_1")
            ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 5, 3)")
            val retiredOverlap = DucklakeDeleteFragment(10L, "rep-ret-bad.parquet", 1L, 100L, 0L, 1L, "parquet", 3L, 3L)
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(retiredOverlap),
                    readSnapshotId = 4L, currentSnapshotId = 4L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("overlaps ended delete-file history")
        }

    @Test
    fun inputValidationRejectsMalformedCountsPathsSnapshotsSingletonsAndCrossRoleDuplicates() {
        val frag = DucklakeWriteFragment("a.parquet", 10L, 0L, 2L, emptyList())
        val zeroFrag = DucklakeWriteFragment("zero.parquet", 10L, 0L, 0L, emptyList())
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(listOf(FlushedInlinedFile(zeroFrag, 1L, 1L, 0L)), emptyList(), 1L)
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("recordCount")

        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(listOf(FlushedInlinedFile(frag, 1L, 3L, 0L)), emptyList(), 2L)
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("partial_max")

        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(
                listOf(FlushedInlinedFile(frag, 1L, 1L, 0L), FlushedInlinedFile(frag, 1L, 1L, 5L)),
                emptyList(),
                2L,
            )
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("duplicate output file path")

        // Cross-role collision: data file and attached delete file share path (raw and ./ alias).
        val sameDel = DucklakeDeleteFragment(0L, "a.parquet", 1L, 10L, 0L, 1L, "parquet", 1L, 1L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(
                listOf(FlushedInlinedFile(frag, 1L, 1L, 0L, sameDel)),
                emptyList(),
                2L,
            )
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("duplicate output file path")

        val aliasDel = DucklakeDeleteFragment(7L, "./a.parquet", 1L, 10L, 0L, 1L, "parquet", 1L, 1L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(
                listOf(FlushedInlinedFile(frag, 1L, 1L, 0L)),
                listOf(aliasDel),
                2L,
            )
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("duplicate output file path")

        // Singleton outputs cannot carry distinct min/max snapshot bounds.
        val oneRowFrag = DucklakeWriteFragment("one.parquet", 10L, 0L, 1L, emptyList())
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(listOf(FlushedInlinedFile(oneRowFrag, 1L, 2L, 0L)), emptyList(), 2L)
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("single-row output")

        val badSingletonDel = DucklakeDeleteFragment(7L, "d1.parquet", 1L, 10L, 0L, 1L, "parquet", 1L, 2L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(emptyList(), listOf(badSingletonDel), 2L)
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("single-position")

        val dupDel1 = DucklakeDeleteFragment(7L, "d1.parquet", 1L, 10L, 0L, 1L, "parquet", 1L, 1L)
        val dupDel2 = DucklakeDeleteFragment(7L, "d2.parquet", 1L, 10L, 0L, 1L, "parquet", 1L, 1L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(emptyList(), listOf(dupDel1, dupDel2), 2L)
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("duplicate existing-file delete")

        val badDelMin = DucklakeDeleteFragment(0L, "d.parquet", 1L, 10L, 0L, 1L, "parquet", 1L, 1L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInputs(
                listOf(FlushedInlinedFile(frag, 2L, 2L, 0L, badDelMin)),
                emptyList(),
                2L,
            )
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("precedes file beginSnapshot")

        // Relative paths must not traverse via '..' or masquerade as absolute/URI paths.
        for (badRel in listOf("../sibling/a.parquet", "sub/../a.parquet", "/abs.parquet", "s3://b/a.parquet")) {
            val badFrag = DucklakeWriteFragment(badRel, 10L, 0L, 2L, emptyList())
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInputs(listOf(FlushedInlinedFile(badFrag, 1L, 1L, 0L)), emptyList(), 2L)
            }.isInstanceOf(IllegalArgumentException::class.java)
            val badDel = DucklakeDeleteFragment(7L, badRel, 1L, 10L, 0L, 1L, "parquet", 1L, 1L)
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInputs(emptyList(), listOf(badDel), 2L)
            }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun duplicateLedgerPositionsCoalesceToPerPositionEarliestSnapshotBeforeExtrema() = database { ctx, reads, _ ->
        ctx.execute("INSERT INTO ducklake_snapshot VALUES (3), (4), (5)")
        ctx.execute("CREATE TABLE ducklake_inlined_delete_1 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 10, 'd10.parquet', true)")
        // Position 0 appears twice (snapshots 2 and 5); position 1 appears at 3.
        // Coalescing per (file_id, row_id) with minOf yields pos 0 -> 2, pos 1 -> 3, so extrema are [2, 3].
        ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 0, 2), (10, 0, 5), (10, 1, 3)")

        val trinoCoalesced = DucklakeDeleteFragment(10L, "coalesced.parquet", 2L, 100L, 0L, 2L, "parquet", 2L, 3L)
        assertThat(
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(trinoCoalesced),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            ).hasInlinedFileDeletesToDrain,
        ).isTrue()

        val rawMaxClaim = DucklakeDeleteFragment(10L, "rawmax.parquet", 2L, 100L, 0L, 2L, "parquet", 2L, 5L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rawMaxClaim),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("embeddedSnapshotMax")

        // With a prior active delete file [1, 1], merged max is max(1, 3) = 3, not 5.
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 1, NULL, 10, 1, 1, 'prior.parquet', true)")
        val mergedCoalesced = DucklakeDeleteFragment(10L, "merged-ok.parquet", 3L, 100L, 0L, 2L, "parquet", 1L, 3L)
        assertThat(
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(mergedCoalesced),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            ).hasInlinedFileDeletesToDrain,
        ).isTrue()
    }

    @Test
    fun pathValidatorHandlesSiblingAbsoluteCollisionsExternalOutputsAndNonCanonicalQueueAliases() =
        database { ctx, reads, _ ->
            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 'sibling/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 5, 'sib.parquet', true)")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, NULL)")

            // 1. Absolute path under catalog root colliding with sibling table's relative file rejects.
            val siblingCollision = DucklakeWriteFragment(
                path = "/data/lake/main/sibling/sib.parquet",
                pathIsRelative = false,
                fileFormat = "parquet",
                fileSizeBytes = 100L,
                footerSize = 0L,
                recordCount = 1L,
                columnStats = emptyList(),
                partitionValues = emptyMap(),
                partitionId = null,
                nameMap = null,
            )
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(siblingCollision, 1L, 1L, 0L)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_data_file")

            // 2. Legitimate absolute path outside catalog root succeeds (even with unrelated URI in queue).
            ctx.execute("INSERT INTO ducklake_files_scheduled_for_deletion VALUES (300, 'file:///other/unrelated.parquet', false)")
            ctx.execute("INSERT INTO ducklake_files_scheduled_for_deletion VALUES (301, '/data/lake/main/sibling/sub/../other.parquet', false)")
            val externalAbs = siblingCollision.copy(path = "/external/stage/out.parquet")
            assertThat(
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(externalAbs, 1L, 1L, 0L)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                ).inlineTablesToDrain,
            ).hasSize(1)

            // 3. Non-canonical deletion-queue alias (sub/../out.parquet) collides with canonical out.parquet.
            ctx.execute("INSERT INTO ducklake_files_scheduled_for_deletion VALUES (302, '/data/lake/main/t/sub/../out.parquet', false)")
            val relOut = DucklakeWriteFragment("out.parquet", 100L, 0L, 1L, emptyList())
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(relOut, 1L, 1L, 0L)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("scheduled for deletion (aliased)")

            // 4. Exceeding non-canonical queue budget (> 64 rows) fails closed rather than scanning unboundedly.
            ctx.execute("DELETE FROM ducklake_files_scheduled_for_deletion")
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion " +
                    "SELECT 400 + i, '/data/lake/main/other/sub/../f' || i || '.parquet', false FROM range(65) t(i)",
            )
            val freshOut = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(freshOut, 1L, 1L, 0L)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("non-canonical paths")
        }

    companion object {
        internal class RecordingMetadataQuery : MetadataQuery {
            private val delegate = DirectMetadataQuery()
            val sql = mutableListOf<String>()
            var maxRowsReturned: Int = 0

            fun reset() {
                sql.clear()
                maxRowsReturned = 0
            }

            override fun <R : Record> fetchOne(dsl: DSLContext, query: ResultQuery<R>): R? {
                sql += dsl.renderInlined(query).lowercase()
                val row = delegate.fetchOne(dsl, query)
                if (row != null) maxRowsReturned = maxOf(maxRowsReturned, 1)
                return row
            }

            override fun <R : Record> fetch(dsl: DSLContext, query: ResultQuery<R>): List<R> {
                sql += dsl.renderInlined(query).lowercase()
                return delegate.fetch(dsl, query).also { maxRowsReturned = maxOf(maxRowsReturned, it.size) }
            }

            override fun <T> fetch(dsl: DSLContext, query: ResultQuery<*>, mapper: RecordMapper<in Record, T>): List<T> {
                sql += dsl.renderInlined(query).lowercase()
                return delegate.fetch(dsl, query, mapper).also { maxRowsReturned = maxOf(maxRowsReturned, it.size) }
            }

            override fun execute(dsl: DSLContext, mutation: org.jooq.Query): Int = delegate.execute(dsl, mutation)
        }

        internal fun database(block: (DSLContext, JdbcDucklakeReadContext, RecordingMetadataQuery) -> Unit) {
            DriverManager.getConnection("jdbc:duckdb:").use { connection ->
                val ctx = DSL.using(connection, SQLDialect.DUCKDB, Settings().withRenderSchema(false))
                ctx.execute("CREATE TABLE ducklake_metadata (key VARCHAR, value VARCHAR, scope VARCHAR)")
                ctx.execute("INSERT INTO ducklake_metadata VALUES ('version', '1.0', NULL), ('data_path', '/data/lake', NULL)")
                ctx.execute("CREATE TABLE ducklake_snapshot (snapshot_id BIGINT)")
                ctx.execute("INSERT INTO ducklake_snapshot VALUES (0), (1), (2)")
                ctx.execute(
                    "CREATE TABLE ducklake_schema " +
                        "(schema_id BIGINT, begin_snapshot BIGINT, path VARCHAR, path_is_relative BOOLEAN)",
                )
                ctx.execute("INSERT INTO ducklake_schema VALUES (1, 0, 'main/', true)")
                ctx.execute(
                    "CREATE TABLE ducklake_table " +
                        "(table_id BIGINT, schema_id BIGINT, begin_snapshot BIGINT, path VARCHAR, path_is_relative BOOLEAN)",
                )
                ctx.execute("INSERT INTO ducklake_table VALUES (1, 1, 0, 't/', true)")
                ctx.execute(
                    "CREATE TABLE ducklake_inlined_data_tables (table_id BIGINT, table_name VARCHAR, schema_version BIGINT)",
                )
                ctx.execute(
                    "CREATE TABLE ducklake_data_file " +
                        "(data_file_id BIGINT, table_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT, " +
                        "record_count BIGINT, path VARCHAR, path_is_relative BOOLEAN)",
                )
                ctx.execute(
                    "CREATE TABLE ducklake_delete_file " +
                        "(delete_file_id BIGINT, table_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT, " +
                        "data_file_id BIGINT, partial_max BIGINT, delete_count BIGINT, path VARCHAR, path_is_relative BOOLEAN)",
                )
                ctx.execute(
                    "CREATE TABLE ducklake_files_scheduled_for_deletion " +
                        "(data_file_id BIGINT, path VARCHAR, path_is_relative BOOLEAN)",
                )
                val recording = RecordingMetadataQuery()
                val reads = JdbcDucklakeReadContext(
                    SQLDialect.DUCKDB, recording, ctx, DucklakeFormatAdmission("jdbc:duckdb:", null, false), null,
                ) { true }
                block(ctx, reads, recording)
            }
        }
    }
}
