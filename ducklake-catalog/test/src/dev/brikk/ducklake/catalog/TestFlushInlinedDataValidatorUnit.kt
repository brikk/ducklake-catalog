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

        // Matching 300 distinct file_ids must page the grouped ledger and chunk data/delete lookups at <= 256.
        ctx.execute("DELETE FROM ducklake_inlined_delete_1 WHERE file_id >= 300")
        ctx.execute(
            "INSERT INTO ducklake_data_file (data_file_id, table_id, begin_snapshot, end_snapshot, record_count) " +
                "SELECT f, 1, 1, NULL, 10 FROM range(300) t(f)",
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
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(256)
        assertThat(recording.sql.filter { it.contains("ducklake_inlined_delete_1") && it.contains("group by") })
            .hasSize(2)
            .allSatisfy { sql -> assertThat(sql).contains("limit ") }
        assertThat(recording.sql.filter { it.contains("ducklake_data_file") }).hasSize(2)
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
        ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 5)")
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 1, NULL, 10, 1, 1)")
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (101, 1, 1, NULL, 10, 1, 1)")
        val rep = DucklakeDeleteFragment(10L, "rep.parquet", 2L, 100L, 0L, 1L, "parquet", 1L, 2L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(rep),
                readSnapshotId = 2L, currentSnapshotId = 2L,
            )
        }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("Multiple active delete files")
    }

    @Test
    fun priorActiveDeleteWithNullPartialMaxAcceptsValidUpperBoundAndRejectsOutsideRange() = database { ctx, reads, _ ->
        ctx.execute("INSERT INTO ducklake_snapshot VALUES (3), (4), (5)")
        ctx.execute(
            "CREATE TABLE ducklake_inlined_delete_1 (file_id BIGINT, row_id BIGINT, begin_snapshot BIGINT)",
        )
        ctx.execute("INSERT INTO ducklake_inlined_delete_1 VALUES (10, 2, 2)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 5)")
        // Upstream flush delete file or 2-column plain delete file: begin=3, partial_max=NULL, delete_count=1.
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (100, 1, 3, NULL, 10, NULL, 1)")

        // readSnapshot = 5: min must be min(3, 2) = 2; max must be in [max(3, 2)=3, 5]; deleteCount must be 2.
        val validAt4 = DucklakeDeleteFragment(10L, "rep4.parquet", 2L, 100L, 0L, 1L, "parquet", 2L, 4L)
        assertThat(
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(validAt4),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            ).hasInlinedFileDeletesToDrain,
        ).isTrue()

        val tooLowMax = DucklakeDeleteFragment(10L, "rep2.parquet", 2L, 100L, 0L, 1L, "parquet", 2L, 2L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(tooLowMax),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("embeddedSnapshotMax")

        val wrongCount = DucklakeDeleteFragment(10L, "rep1.parquet", 1L, 100L, 0L, 1L, "parquet", 2L, 3L)
        assertThatThrownBy {
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = listOf(wrongCount),
                readSnapshotId = 5L, currentSnapshotId = 5L,
            )
        }.isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("deleteCount")
    }

    @Test
    fun inputValidationRejectsMalformedCountsPathsSnapshotsAndDuplicateIds() {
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
    }

    private class RecordingMetadataQuery : MetadataQuery {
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

    private fun database(block: (DSLContext, JdbcDucklakeReadContext, RecordingMetadataQuery) -> Unit) {
        DriverManager.getConnection("jdbc:duckdb:").use { connection ->
            val ctx = DSL.using(connection, SQLDialect.DUCKDB, Settings().withRenderSchema(false))
            ctx.execute("CREATE TABLE ducklake_metadata (key VARCHAR, value VARCHAR, scope VARCHAR)")
            ctx.execute("INSERT INTO ducklake_metadata VALUES ('version', '1.0', NULL)")
            ctx.execute("CREATE TABLE ducklake_snapshot (snapshot_id BIGINT)")
            ctx.execute("INSERT INTO ducklake_snapshot VALUES (0), (1), (2)")
            ctx.execute(
                "CREATE TABLE ducklake_inlined_data_tables (table_id BIGINT, table_name VARCHAR, schema_version BIGINT)",
            )
            ctx.execute(
                "CREATE TABLE ducklake_data_file " +
                    "(data_file_id BIGINT, table_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT, record_count BIGINT)",
            )
            ctx.execute(
                "CREATE TABLE ducklake_delete_file " +
                    "(delete_file_id BIGINT, table_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT, " +
                    "data_file_id BIGINT, partial_max BIGINT, delete_count BIGINT)",
            )
            val recording = RecordingMetadataQuery()
            val reads = JdbcDucklakeReadContext(
                SQLDialect.DUCKDB, recording, ctx, DucklakeFormatAdmission("jdbc:duckdb:", null, false), null,
            ) { true }
            block(ctx, reads, recording)
        }
    }
}
