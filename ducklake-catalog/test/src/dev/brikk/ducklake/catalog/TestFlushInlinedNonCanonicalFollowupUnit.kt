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

internal class TestFlushInlinedNonCanonicalFollowupUnit {
    @Test
    fun unrelatedSameLeafNonCanonicalSiblingDirsDoNotBlockValidFlushWhileRealCollisionRejects() =
        database { ctx, reads, recording ->
            ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // 65 unrelated '/archive-i//t/' (same leaf 't'), 65 unrelated '/lake/main/other-i//t/'
            // (same ancestors + leaf 't'), and 65 unrelated '/archive-i/sub/..' (trailing '..').
            ctx.execute(
                "INSERT INTO ducklake_table " +
                    "SELECT 100 + i, 1, 0, '/archive-' || i || '//t/', false FROM range(65) t(i)",
            )
            ctx.execute(
                "INSERT INTO ducklake_table " +
                    "SELECT 200 + i, 1, 0, '/lake/main/other-' || i || '//t/', false FROM range(65) t(i)",
            )
            ctx.execute(
                "INSERT INTO ducklake_table " +
                    "SELECT 300 + i, 1, 0, '/archive-' || i || '/sub/..', false FROM range(65) t(i)",
            )
            // Register a file on one of the unrelated '/archive-0//t/' tables to confirm distinct dirs stay allowed.
            ctx.execute("INSERT INTO ducklake_data_file VALUES (100, 100, 1, NULL, 1, 'ArchiveOnly.parquet', true)")

            // Real colliding siblings placed AFTER the 65+ unrelated rows in table_id order.
            ctx.execute("INSERT INTO ducklake_table VALUES (500, 1, 0, '/lake/main//t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (500, 500, 1, NULL, 1, 'RealAbsData.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (501, 500, 1, NULL, 500, 1, 1, 'RealAbsDel.parquet', true)")
            ctx.execute("INSERT INTO ducklake_schema VALUES (8, 0, 'other/', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (501, 8, 0, '../main/t/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (502, 501, 1, NULL, 1, 'RealRelData.parquet', true)")

            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("out.parquet", 100L, 0L, 1L, emptyList())

            // 1. Fresh output and unrelated-dir filename must NOT be blocked, with every query strictly bounded.
            for (validName in listOf("out.parquet", "ArchiveOnly.parquet")) {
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

            // 2. Real collisions past the 65+ unrelated rows still reject for data and delete files.
            for ((badFile, expectedMsg) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("RealAbsData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "RealAbsDel.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("RealRelData.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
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
    fun deepDirectoryOutputPast32DirsMatchesRootSiblingInLaterChunk() = database { ctx, reads, recording ->
        ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
        ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
        ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
        ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

        // 33 nested segments (/a01/../a33) push candidate root '/' into the 2nd chunk (> 32 dirs and > 32 leaves).
        val deepPrefix = (1..33).joinToString("/") { "a%02d".format(it) }
        val tailAfterA01 = (2..33).joinToString("/") { "a%02d".format(it) }

        // Sibling table with non-canonical root path '/archive/..' (normalizes to '/').
        ctx.execute("INSERT INTO ducklake_table VALUES (500, 1, 0, '/archive/..', false)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (500, 500, 1, NULL, 1, '$deepPrefix/out.parquet', true)")
        ctx.execute("INSERT INTO ducklake_delete_file VALUES (501, 500, 1, NULL, 500, 1, 1, '$deepPrefix/del.parquet', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (504, 500, 1, NULL, 1, '$deepPrefix/sub/../alias-out.parquet', true)")

        // Blank-table sibling inheriting non-canonical root schema '/archive/..', plus relative table under it.
        ctx.execute("INSERT INTO ducklake_schema VALUES (8, 0, '/archive/..', false)")
        ctx.execute("INSERT INTO ducklake_table VALUES (501, 8, 0, '', false)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (502, 501, 1, NULL, 1, '$deepPrefix/sch-out.parquet', true)")
        ctx.execute("INSERT INTO ducklake_table VALUES (502, 8, 0, 'a01/', true)")
        ctx.execute("INSERT INTO ducklake_data_file VALUES (503, 502, 1, NULL, 1, '$tailAfterA01/rel-out.parquet', true)")

        fun absFrag(path: String) = DucklakeWriteFragment(
            path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
            footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
            partitionId = null, nameMap = null,
        )
        val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)

        // Fresh deep output succeeds and remains bounded.
        recording.reset()
        assertThat(
            FlushInlinedDataValidator.validateInTransaction(
                ctx, reads, tableId = 1L,
                files = listOf(FlushedInlinedFile(absFrag("/$deepPrefix/fresh.parquet"), 1L, 1L, 0L, freshDel)),
                existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
            ).inlineTablesToDrain,
        ).hasSize(1)
        assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)

        // Colliding absolute deep outputs must match root sibling '/archive/..' in the 2nd chunk and reject.
        for ((badPath, expectedMsg) in listOf(
            "/$deepPrefix/out.parquet" to "ducklake_data_file",
            "/$deepPrefix/del.parquet" to "ducklake_delete_file",
            "/$deepPrefix/alias-out.parquet" to "ducklake_data_file",
            "/$deepPrefix/sch-out.parquet" to "ducklake_data_file",
            "/$deepPrefix/rel-out.parquet" to "ducklake_data_file",
        )) {
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(absFrag(badPath), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining(expectedMsg)
        }
    }

    @Test
    fun rejectQueuedOutputsAllowsOver4096ReplacementPathsWhileStillRejectingQueuedCollisions() =
        database { ctx, reads, recording ->
            ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
            // One unrelated absolute queue entry ensures multi-chunk absolute probes actually run.
            ctx.execute("INSERT INTO ducklake_files_scheduled_for_deletion VALUES (1, '/unrelated/old.parquet', false)")

            val candidates = (0 until 4_097).mapTo(LinkedHashSet(4_097)) { "/lake/main/t/rep_$it.parquet" }
            recording.reset()
            FlushInlinedPathValidator.rejectQueuedOutputs(ctx, reads, candidates)
            assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(1)
            assertThat(recording.sql.filter { it.contains("ducklake_files_scheduled_for_deletion") })
                .isNotEmpty
                .allSatisfy { sql -> assertThat(sql).contains("limit ") }

            // Real mixed-case queued collision on the 4097th replacement path still rejects.
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion VALUES " +
                    "(2, 'FILE://LOCALHOST/lake/main/t/rep_4096.parquet', false)",
            )
            assertThatThrownBy {
                FlushInlinedPathValidator.rejectQueuedOutputs(ctx, reads, candidates)
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_files_scheduled_for_deletion")
        }

    @Test
    fun embeddedSchemeDelimiterInPosixPathNormalizesAndRejectsAliasesInDuckDb() =
        database { ctx, reads, _ ->
            ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // Registered paths with embedded '://' in POSIX / file: / relative payloads.
            ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 1, '/lake/foo://bar/abs-data.parquet', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (11, 1, 1, NULL, 1, 'file:/lake/foo://bar/file1-data.parquet', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (12, 1, 1, NULL, 1, 'file:///lake/foo://bar/file3-data.parquet', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (13, 1, 1, NULL, 1, 'sub/foo://bar/rel-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (14, 1, 1, NULL, 10, 1, 1, '/lake/foo://bar/abs-del.parquet', false)")
            ctx.execute("INSERT INTO ducklake_table VALUES (500, 1, 0, '/lake/foo://bar/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (15, 500, 1, NULL, 1, 'sib-data.parquet', true)")
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion VALUES " +
                    "(20, '/lake/foo://bar/queued.parquet', false), " +
                    "(21, 'file:///lake/foo://bar/queued3.parquet', false)",
            )

            fun absFrag(path: String) = DucklakeWriteFragment(
                path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
                footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
                partitionId = null, nameMap = null,
            )
            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)

            // Fresh path with single ':' succeeds.
            assertThat(
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(absFrag("/lake/foo:/bar/fresh.parquet"), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                ).inlineTablesToDrain,
            ).hasSize(1)

            // Every POSIX single-slash spelling must collide with its embedded '://' alias in DuckDB.
            for ((badFile, expectedMsg) in listOf(
                FlushedInlinedFile(absFrag("/lake/foo:/bar/abs-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("/lake/foo:/bar/file1-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("/lake/foo:/bar/file3-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(DucklakeWriteFragment("sub/foo:/bar/rel-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("/lake/foo:/bar/abs-del.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_delete_file",
                FlushedInlinedFile(absFrag("/lake/foo:/bar/sib-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("/lake/foo:/bar/queued.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(absFrag("/lake/foo:/bar/queued3.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
            )) {
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(badFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(expectedMsg)
            }

            // Same-flush collision between embedded '://' and collapsed ':/' rejects, and rejectQueuedOutputs rejects too.
            assertThatThrownBy {
                FlushInlinedPathValidator.validateFreshPathsInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(
                        FlushedInlinedFile(absFrag("/lake/foo://bar/same.parquet"), 1L, 1L, 0L, null),
                        FlushedInlinedFile(absFrag("/lake/foo:/bar/same.parquet"), 1L, 1L, 0L, null),
                    ),
                    existingFileDeletes = emptyList(),
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("collides with another output in the same flush")

            assertThatThrownBy {
                FlushInlinedPathValidator.rejectQueuedOutputs(ctx, reads, setOf("/lake/foo:/bar/queued.parquet"))
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_files_scheduled_for_deletion")
        }

    @Test
    fun inlineFlushChargesOutputCountBeforeExpandingCandidatesEvenWithEmptyQueue() =
        database { ctx, reads, recording ->
            ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
            val deletes = (0L until 4_097L).map { i ->
                DucklakeDeleteFragment(i, "del_$i.parquet", 1L, 50L, 0L, 1L, "parquet", 1L, 1L)
            }
            recording.reset()
            assertThatThrownBy {
                FlushInlinedPathValidator.validateFreshPathsInTransaction(
                    ctx, reads, tableId = 1L, files = emptyList(), existingFileDeletes = deletes,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("path validation work budget exceeded")
            // Budget must be charged BEFORE loading table context or expanding/probing candidates.
            assertThat(recording.sql).isEmpty()
        }

    @Test
    fun invalidSchemeCharactersMatchBetweenSqlAndKotlinWhileValidRfc3986SchemesStayCanonical() =
        database { ctx, reads, _ ->
            ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // Underscore is NOT a valid RFC 3986 scheme char: 'a_b://nest/...' normalizes to 'a_b:/nest/...'.
            ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 1, 'a_b://nest/rel-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (11, 1, 1, NULL, 10, 1, 1, 'a_b://nest/rel-del.parquet', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (12, 1, 1, NULL, 1, 'a_b://nest/abs-data.parquet', false)")
            ctx.execute("INSERT INTO ducklake_files_scheduled_for_deletion VALUES (20, 'a_b://nest/queued.parquet', false)")
            // 65 valid RFC 3986 custom-scheme queued entries must NOT be treated as non-canonical (would trip 64 cap).
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion " +
                    "SELECT 100 + i, 'custom+v2-a.1://bucket/other_' || i || '.parquet', false FROM range(65) t(i)",
            )

            fun absFrag(path: String) = DucklakeWriteFragment(
                path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
                footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
                partitionId = null, nameMap = null,
            )
            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())

            // Fresh flush succeeds despite 65 valid RFC 3986 custom-scheme rows in the deletion queue.
            assertThat(
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(freshData, 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                ).inlineTablesToDrain,
            ).hasSize(1)

            // Normalized 'a_b:/nest/...' outputs must collide with registered/queued 'a_b://nest/...' in DuckDB.
            for ((badFile, expectedMsg) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("a_b:/nest/rel-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "a_b:/nest/rel-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(absFrag("a_b:/nest/abs-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("a_b:/nest/queued.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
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
    fun unprefixedDataPathMatchesNonCanonicalSiblingStartingWithFirstSegmentInDuckDb() =
        database { ctx, reads, recording ->
            ctx.execute("UPDATE ducklake_metadata SET value = 'tmp' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // Unrelated unprefixed siblings must not block a fresh flush.
            ctx.execute("INSERT INTO ducklake_table SELECT 100 + i, 1, 0, 'other-' || i || '//main/t', false FROM range(65) t(i)")

            // Real colliding unprefixed non-canonical siblings starting with 'tmp' (no leading '/').
            ctx.execute("INSERT INTO ducklake_table VALUES (500, 1, 0, 'tmp//main/t', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (500, 500, 1, NULL, 1, 'sib-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (501, 500, 1, NULL, 500, 1, 1, 'sib-del.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (501, 1, 0, 'tmp//', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (502, 501, 1, NULL, 1, 'main/t/root-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (502, 1, 0, 'sub/..', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (503, 502, 1, NULL, 1, 'tmp/main/t/empty-root.parquet', true)")

            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())

            recording.reset()
            assertThat(
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(freshData, 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                ).inlineTablesToDrain,
            ).hasSize(1)
            assertThat(recording.maxRowsReturned).isLessThanOrEqualTo(65)

            for ((badFile, expectedMsg) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("sib-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "sib-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("root-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(DucklakeWriteFragment("empty-root.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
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
