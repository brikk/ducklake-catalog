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

internal class TestFlushInlinedPathFollowupUnit {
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

            // Excess '..' past POSIX root: data_path = /tmp, queue ../../tmp/schema/table/out.parquet
            // clamps at / -> /tmp/schema/table/out.parquet and must reject, while ../../other/... succeeds.
            ctx.execute("UPDATE ducklake_metadata SET value = '/tmp' WHERE key = 'data_path'")
            ctx.execute("UPDATE ducklake_schema SET path = 'schema/', path_is_relative = true WHERE schema_id = 1")
            ctx.execute("UPDATE ducklake_table SET path = 'table/', path_is_relative = true WHERE table_id = 1")
            ctx.execute("DELETE FROM ducklake_files_scheduled_for_deletion")
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion VALUES " +
                    "(510, '../../tmp/schema/table/out.parquet', true), " +
                    "(511, '../../../tmp/schema/table/del.parquet', true), " +
                    "(512, '../../other/schema/table/unrelated.parquet', true)",
            )
            for (badFile in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("out.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(absFrag("/tmp/schema/table/out.parquet"), 1L, 1L, 0L, freshDel),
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
            assertThat(
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment("unrelated.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                ).inlineTablesToDrain,
            ).hasSize(1)

            // Single-slash file:/ URI data_path clamps excess '..' at file:/ as well.
            ctx.execute("UPDATE ducklake_metadata SET value = 'file:/tmp' WHERE key = 'data_path'")
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment("out.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("scheduled for deletion (aliased)")

            // Non-absolute catalog data_path with excess '..' in relative queue must fail closed.
            ctx.execute("UPDATE ducklake_metadata SET value = 'tmp' WHERE key = 'data_path'")
            assertThatThrownBy {
                FlushInlinedDataValidator.validateInTransaction(
                    ctx, reads, tableId = 1L,
                    files = listOf(FlushedInlinedFile(DucklakeWriteFragment("out.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel)),
                    existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                )
            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("ducklake_files_scheduled_for_deletion")
        }

    @Test
    fun fileSingleSlashAndNonAbsoluteDataRootsEnforceSiblingDataAndDeleteCollisions() =
        database { ctx, reads, _ ->
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")
            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())
            fun absFrag(path: String) = DucklakeWriteFragment(
                path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
                footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
                partitionId = null, nameMap = null,
            )

            // 1. Single-slash file:/tmp root: sibling table sharing file:/tmp/main/t and external file:/ext/archive.
            ctx.execute("UPDATE ducklake_metadata SET value = 'file:/tmp' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 't/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 1, 'sib-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (21, 2, 1, NULL, 20, 1, 1, 'sib-del.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (3, 1, 0, 'file:/ext/archive/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (30, 3, 1, NULL, 1, 'p/ext-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (31, 3, 1, NULL, 30, 1, 1, 'p/ext-del.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (4, 1, 0, 'other/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (40, 4, 1, NULL, 1, 'other-local.parquet', true)")

            for ((badFile, expectedTable) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("sib-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("file:/tmp/main/t/sib-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "sib-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(absFrag("file:/ext/archive/p/ext-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("file:/ext/archive/p/ext-del.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_delete_file",
            )) {
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(badFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(expectedTable)
            }
            for (validFrag in listOf(
                freshData,
                DucklakeWriteFragment("other-local.parquet", 100L, 0L, 1L, emptyList()),
                absFrag("file:/ext/archive/p/fresh.parquet"),
            )) {
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(validFrag, 1L, 1L, 0L, freshDel)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
            }

            // 2. Non-absolute 'tmp' data_path: sibling tables sharing tmp/main/t (relative, non-relative, and
            //    current-directory path='.') must reject data/delete collisions while preserving table-local outputs.
            ctx.execute("UPDATE ducklake_metadata SET value = 'tmp' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_table VALUES (5, 1, 0, 'tmp/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (50, 5, 1, NULL, 1, 'tmp-abs-tab.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (6, 1, 0, '.', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (60, 6, 1, NULL, 1, 'tmp/main/t/dot-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (61, 6, 1, NULL, 1, 'tmp//main/t/dot-alias.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (62, 6, 1, NULL, 60, 1, 1, 'tmp/main/t/dot-del.parquet', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (63, 6, 1, NULL, 1, 'tmp/main/other/dot-other.parquet', true)")
            assertThat(FlushInlinedPathValidator.joinNormalized("", "tmp/main/t/out.parquet"))
                .isEqualTo("tmp/main/t/out.parquet")
            for ((badFile, expectedTable) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("sib-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "sib-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("tmp-abs-tab.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(DucklakeWriteFragment("dot-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(DucklakeWriteFragment("dot-alias.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "dot-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
            )) {
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(badFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(expectedTable)
            }
            for (validName in listOf("fresh.parquet", "other-local.parquet", "dot-other.parquet")) {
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
    fun authoritylessFileUriRootPreservesPrefixForSiblingAndQueuedDataAndDeleteCollisions() =
        database { ctx, reads, _ ->
            assertThat(FlushInlinedPathValidator.canonicalDir("file:///")).isEqualTo("file:///")
            ctx.execute("UPDATE ducklake_metadata SET value = 'file:///' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 't/', true), (3, 1, 0, 'other/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 1, 'sib-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (21, 2, 1, NULL, 20, 1, 1, 'sib-del.parquet', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (30, 3, 1, NULL, 1, 'other-local.parquet', true)")
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion VALUES " +
                    "(600, 'main/t/queued-rel.parquet', true), " +
                    "(601, 'main/t/sub/../queued-alias.parquet', true), " +
                    "(602, '../main/t/queued-esc.parquet', true), " +
                    "(603, 'file:///main/t/sub/../queued-abs.parquet', false)",
            )
            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())
            fun absFrag(path: String) = DucklakeWriteFragment(
                path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
                footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
                partitionId = null, nameMap = null,
            )

            for ((badFile, expectedMsg) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("sib-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("file:///main/t/sib-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "sib-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("queued-rel.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(DucklakeWriteFragment("queued-alias.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "scheduled for deletion (aliased)",
                FlushedInlinedFile(DucklakeWriteFragment("queued-esc.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "scheduled for deletion (aliased)",
                FlushedInlinedFile(absFrag("file:///main/t/queued-esc.parquet"), 1L, 1L, 0L, freshDel) to "scheduled for deletion (aliased)",
                FlushedInlinedFile(DucklakeWriteFragment("queued-abs.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "scheduled for deletion (aliased)",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "queued-alias.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "scheduled for deletion (aliased)",
            )) {
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(badFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(expectedMsg)
            }

            for (validName in listOf("fresh.parquet", "other-local.parquet")) {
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
    fun equivalentLocalFileUriSpellingsCollideAcrossSiblingTablesAndDeletionQueue() =
        database { ctx, reads, _ ->
            ctx.execute("UPDATE ducklake_metadata SET value = 'file:///' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // Sibling tables using equivalent local spellings (file:/main/t/, /main/t/, schema file:/main + t/).
            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 'file:/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 1, 'sib-file1-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (21, 2, 1, NULL, 20, 1, 1, 'sib-file1-del.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (3, 1, 0, '/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (30, 3, 1, NULL, 1, 'sib-posix-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (31, 3, 1, NULL, 30, 1, 1, 'sib-posix-del.parquet', true)")
            ctx.execute("INSERT INTO ducklake_schema VALUES (4, 0, 'file:/main', false)")
            ctx.execute("INSERT INTO ducklake_table VALUES (4, 4, 0, 't/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (40, 4, 1, NULL, 1, 'sib-sch-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (5, 1, 0, 'file:/main/other/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (50, 5, 1, NULL, 1, 'other-local.parquet', true)")
            // Registered absolute data/delete paths using alternate local spellings.
            ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 1, 'file:/main/t/abs-data.parquet', false)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (11, 1, 1, NULL, 10, 1, 1, '/main/t/abs-del.parquet', false)")
            // Deletion queue entries using mixed local spellings (exact, aliased, POSIX, root-relative).
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion VALUES " +
                    "(700, 'file:/main/t/q-exact.parquet', false), " +
                    "(701, 'file:/main/t/sub/../q-alias.parquet', false), " +
                    "(702, '/main/t/q-posix.parquet', false), " +
                    "(703, 'main/t/q-rel.parquet', true)",
            )
            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())
            fun absFrag(path: String) = DucklakeWriteFragment(
                path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
                footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
                partitionId = null, nameMap = null,
            )

            for ((badFile, expectedMsg) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("sib-file1-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("file:///main/t/sib-file1-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "sib-file1-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("sib-posix-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "sib-posix-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("sib-sch-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(DucklakeWriteFragment("abs-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("file:///main/t/abs-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "abs-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("q-exact.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(absFrag("file:///main/t/q-exact.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(DucklakeWriteFragment("q-posix.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(absFrag("file:/main/t/q-rel.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(DucklakeWriteFragment("q-alias.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "scheduled for deletion (aliased)",
                FlushedInlinedFile(absFrag("file:///main/t/q-alias.parquet"), 1L, 1L, 0L, freshDel) to "scheduled for deletion (aliased)",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "q-alias.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "scheduled for deletion (aliased)",
                FlushedInlinedFile(absFrag("file:/main/t/same-flush.parquet"), 1L, 1L, 0L, DucklakeDeleteFragment(0L, "same-flush.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "collides with another output",
            )) {
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(badFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(expectedMsg)
            }

            for (validFrag in listOf(
                freshData,
                absFrag("file:/main/t/fresh.parquet"),
                DucklakeWriteFragment("other-local.parquet", 100L, 0L, 1L, emptyList()),
            )) {
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(FlushedInlinedFile(validFrag, 1L, 1L, 0L, freshDel)),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
            }
        }

    @Test
    fun localhostFileUriAuthorityMatchesLocalPathsWhileOtherAuthoritiesStayDistinct() =
        database { ctx, reads, _ ->
            ctx.execute("UPDATE ducklake_metadata SET value = '/lake' WHERE key = 'data_path'")
            ctx.execute("INSERT INTO ducklake_inlined_data_tables VALUES (1, 'ducklake_inlined_data_1_0', 0)")
            ctx.execute("CREATE TABLE ducklake_inlined_data_1_0 (row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT)")
            ctx.execute("INSERT INTO ducklake_inlined_data_1_0 VALUES (0, 1, 2)")

            // Sibling tables with file://localhost authority (equivalent to local /lake/main/t) vs file://otherhost (distinct).
            ctx.execute("INSERT INTO ducklake_table VALUES (2, 1, 0, 'file://localhost/lake/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (20, 2, 1, NULL, 1, 'lh-sib-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (21, 2, 1, NULL, 20, 1, 1, 'lh-sib-del.parquet', true)")
            ctx.execute("INSERT INTO ducklake_schema VALUES (3, 0, 'file://localhost/lake/main', false)")
            ctx.execute("INSERT INTO ducklake_table VALUES (3, 3, 0, 't/', true)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (30, 3, 1, NULL, 1, 'lh-sch-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_table VALUES (4, 1, 0, 'file://otherhost/lake/main/t/', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (40, 4, 1, NULL, 1, 'otherhost-data.parquet', true)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (41, 4, 1, NULL, 40, 1, 1, 'otherhost-del.parquet', true)")
            // Registered absolute data/delete paths using file://localhost vs file://otherhost.
            ctx.execute("INSERT INTO ducklake_data_file VALUES (10, 1, 1, NULL, 1, 'file://localhost/lake/main/t/lh-abs-data.parquet', false)")
            ctx.execute("INSERT INTO ducklake_delete_file VALUES (11, 1, 1, NULL, 10, 1, 1, 'file://localhost/lake/main/t/lh-abs-del.parquet', false)")
            ctx.execute("INSERT INTO ducklake_data_file VALUES (12, 1, 1, NULL, 1, 'file://otherhost/lake/main/t/otherhost-abs.parquet', false)")
            // Deletion queue entries using file://localhost (exact, aliased), root-relative, and file://otherhost.
            ctx.execute(
                "INSERT INTO ducklake_files_scheduled_for_deletion VALUES " +
                    "(800, 'file://localhost/lake/main/t/lh-q-exact.parquet', false), " +
                    "(801, 'file://localhost/lake/main/t/sub/../lh-q-alias.parquet', false), " +
                    "(802, 'main/t/lh-q-rel.parquet', true), " +
                    "(803, 'file://otherhost/lake/main/t/otherhost-q.parquet', false)",
            )
            val freshDel = DucklakeDeleteFragment(0L, "fresh-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)
            val freshData = DucklakeWriteFragment("fresh.parquet", 100L, 0L, 1L, emptyList())
            fun absFrag(path: String) = DucklakeWriteFragment(
                path = path, pathIsRelative = false, fileFormat = "parquet", fileSizeBytes = 100L,
                footerSize = 0L, recordCount = 1L, columnStats = emptyList(), partitionValues = emptyMap(),
                partitionId = null, nameMap = null,
            )

            for ((badFile, expectedMsg) in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("lh-sib-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("file:///lake/main/t/lh-sib-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "lh-sib-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("lh-sch-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(DucklakeWriteFragment("lh-abs-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(absFrag("file:/lake/main/t/lh-abs-data.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_data_file",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "lh-abs-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "ducklake_delete_file",
                FlushedInlinedFile(DucklakeWriteFragment("lh-q-exact.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(absFrag("file://localhost/lake/main/t/lh-q-rel.parquet"), 1L, 1L, 0L, freshDel) to "ducklake_files_scheduled_for_deletion",
                FlushedInlinedFile(DucklakeWriteFragment("lh-q-alias.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel) to "scheduled for deletion (aliased)",
                FlushedInlinedFile(freshData, 1L, 1L, 0L, DucklakeDeleteFragment(0L, "lh-q-alias.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "scheduled for deletion (aliased)",
                FlushedInlinedFile(absFrag("file://localhost/lake/main/t/same.parquet"), 1L, 1L, 0L, DucklakeDeleteFragment(0L, "same.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)) to "collides with another output",
            )) {
                assertThatThrownBy {
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(badFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining(expectedMsg)
            }

            // Other authority (file://otherhost/...) stays distinct from local /lake/main/t, and fresh localhost path succeeds.
            for (validFile in listOf(
                FlushedInlinedFile(DucklakeWriteFragment("otherhost-data.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, DucklakeDeleteFragment(0L, "otherhost-del.parquet", 1L, 50L, 0L, 1L, "parquet", 2L, 2L)),
                FlushedInlinedFile(DucklakeWriteFragment("otherhost-abs.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(DucklakeWriteFragment("otherhost-q.parquet", 100L, 0L, 1L, emptyList()), 1L, 1L, 0L, freshDel),
                FlushedInlinedFile(absFrag("file://localhost/lake/main/t/fresh.parquet"), 1L, 1L, 0L, freshDel),
            )) {
                assertThat(
                    FlushInlinedDataValidator.validateInTransaction(
                        ctx, reads, tableId = 1L, files = listOf(validFile),
                        existingFileDeletes = emptyList(), readSnapshotId = 2L, currentSnapshotId = 2L,
                    ).inlineTablesToDrain,
                ).hasSize(1)
            }
        }
}
