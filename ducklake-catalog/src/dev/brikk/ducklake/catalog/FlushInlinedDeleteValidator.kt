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

import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.MAX_TRAVERSAL_BUDGET
import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.PAGE_SIZE
import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.conflict
import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.corrupt
import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.invalid
import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.requireValid
import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.staleOrCorrupt
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import java.util.TreeSet

/**
 * Validates `existingFileDeletes` replacements supplied to `flushInlinedDataWithSnapshots` against
 * `ducklake_inlined_delete_<tableId>`, `ducklake_data_file`, and active `ducklake_delete_file` rows
 * using bounded aggregate/paged queries (never transferring individual deleted positions).
 */
internal object FlushInlinedDeleteValidator {
    private data class ExpectedInlinedFileDelete(
        val dataFileId: Long,
        val distinctPositions: Long,
        val minSnapshot: Long,
        val maxSnapshot: Long,
        val maxPosition: Long,
    )

    private data class DataFileMeta(
        val dataFileId: Long,
        val beginSnapshot: Long?,
        val endSnapshot: Long?,
        val recordCount: Long?,
    )

    private data class ActiveDeleteMeta(
        val dataFileId: Long,
        val beginSnapshot: Long?,
        val partialMax: Long?,
        val deleteCount: Long?,
    )

    fun validate(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        replacements: List<DucklakeDeleteFragment>,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ): Boolean {
        val suppliedByFileId = replacements.associateBy { it.dataFileId }
        val name = "ducklake_inlined_delete_$tableId"
        if (!reads.dynamicTableExists(ctx, name)) {
            requireValid(suppliedByFileId.isEmpty()) {
                "flushInlinedDataWithSnapshots: existingFileDeletes cover data_file_ids ${suppliedByFileId.keys}, " +
                    "expected [] through read snapshot $readSnapshotId"
            }
            return false
        }
        val expectedByFileId = loadExpectedInlinedFileDeletes(
            ctx, reads, name, suppliedByFileId.keys, readSnapshotId, currentSnapshotId,
        )
        requireValid(suppliedByFileId.keys == expectedByFileId.keys) {
            "flushInlinedDataWithSnapshots: existingFileDeletes cover data_file_ids ${suppliedByFileId.keys}, " +
                "expected ${expectedByFileId.keys} through read snapshot $readSnapshotId"
        }
        if (expectedByFileId.isEmpty()) {
            return false
        }
        for (chunk in expectedByFileId.keys.chunked(PAGE_SIZE)) {
            validateReplacementChunk(
                ctx, reads.metadata, tableId, chunk, suppliedByFileId, expectedByFileId,
                readSnapshotId, currentSnapshotId,
            )
        }
        return true
    }

    private fun loadExpectedInlinedFileDeletes(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableName: String,
        suppliedFileIds: Set<Long>,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ): Map<Long, ExpectedInlinedFileDelete> {
        val table = DSL.table(DSL.name(tableName))
        val fileId = DSL.field(DSL.name("file_id"), Long::class.javaObjectType)
        val rowId = DSL.field(DSL.name("row_id"), Long::class.javaObjectType)
        val begin = DSL.field(DSL.name("begin_snapshot"), Long::class.javaObjectType)

        if (!probeDeleteLedgerSanity(ctx, reads, tableName, readSnapshotId, currentSnapshotId)) {
            return emptyMap()
        }
        val expected = LinkedHashMap<Long, ExpectedInlinedFileDelete>()
        var after: Long? = null
        var hasMore = true
        while (hasMore) {
            val remainingBudget = suppliedFileIds.size - expected.size + 1
            val pageLimit = minOf(PAGE_SIZE, maxOf(1, remainingBudget))
            val query = ctx.select(
                fileId.`as`("fid"),
                DSL.countDistinct(rowId).cast(Long::class.javaObjectType).`as`("pos_count"),
                DSL.min(begin).`as`("min_snap"),
                DSL.max(begin).`as`("max_snap"),
                DSL.max(rowId).`as`("max_pos"),
            )
                .from(table)
                .where(begin.le(readSnapshotId))
                .and(after?.let { fileId.gt(it) } ?: DSL.noCondition())
                .groupBy(fileId)
                .orderBy(fileId)
                .limit(pageLimit)
            val page = reads.metadata.fetch(ctx, query) { r ->
                val fid = r.get(0, Long::class.javaObjectType) ?: corrupt("NULL file_id in $tableName")
                val count = r.get(1, Long::class.javaObjectType) ?: 0L
                val minSnap = r.get(2, Long::class.javaObjectType)
                    ?: corrupt("NULL begin_snapshot in $tableName for file_id $fid")
                val maxSnap = r.get(3, Long::class.javaObjectType)
                    ?: corrupt("NULL begin_snapshot in $tableName for file_id $fid")
                val maxPos = r.get(4, Long::class.javaObjectType)
                    ?: corrupt("NULL row_id in $tableName for file_id $fid")
                ExpectedInlinedFileDelete(fid, count, minSnap, maxSnap, maxPos)
            }
            for (entry in page) {
                expected[entry.dataFileId] = entry
                requireValid(entry.dataFileId in suppliedFileIds) {
                    "flushInlinedDataWithSnapshots: existingFileDeletes cover data_file_ids $suppliedFileIds, " +
                        "missing inlined-deleted data_file_id ${entry.dataFileId} through read snapshot $readSnapshotId"
                }
            }
            requireValid(expected.size <= MAX_TRAVERSAL_BUDGET) {
                "flushInlinedDataWithSnapshots: inlined file-delete traversal budget exceeded for $tableName"
            }
            hasMore = page.size == pageLimit && expected.size <= suppliedFileIds.size
            if (hasMore) {
                after = page.last().dataFileId
            }
        }
        return expected
    }

    private fun probeDeleteLedgerSanity(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableName: String,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ): Boolean {
        val table = DSL.table(DSL.name(tableName))
        val fileId = DSL.field(DSL.name("file_id"), Long::class.javaObjectType)
        val rowId = DSL.field(DSL.name("row_id"), Long::class.javaObjectType)
        val begin = DSL.field(DSL.name("begin_snapshot"), Long::class.javaObjectType)
        val invalidRow = fileId.isNull.or(fileId.lt(0L))
            .or(rowId.isNull).or(rowId.lt(0L))
            .or(begin.isNull).or(begin.lt(0L))
        val hasCorrupt = try {
            reads.metadata.fetchOne(ctx, ctx.selectOne().from(table).where(invalidRow).limit(1)) != null
        } catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, tableName, "probe corrupt inlined file-deletes")
            return false
        }
        if (hasCorrupt) {
            corrupt("Invalid inlined file-delete metadata in $tableName; cannot safely flush")
        }
        val hasNewer = reads.metadata.fetchOne(
            ctx,
            ctx.selectOne().from(table).where(begin.gt(readSnapshotId)).limit(1),
        ) != null
        if (hasNewer) {
            staleOrCorrupt(
                ctx,
                reads.metadata,
                readSnapshotId,
                currentSnapshotId,
                "Transaction conflict - inlined file deletions in $tableName were committed after read " +
                    "snapshot $readSnapshotId. Re-materialize from the current snapshot; this conflict is not retried.",
                "Inlined file deletions in $tableName carry begin_snapshot newer than current snapshot $readSnapshotId",
            )
        }
        return true
    }

    private fun validateReplacementChunk(
        ctx: DSLContext,
        metadata: MetadataQuery,
        tableId: Long,
        fileIds: List<Long>,
        suppliedByFileId: Map<Long, DucklakeDeleteFragment>,
        expectedByFileId: Map<Long, ExpectedInlinedFileDelete>,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ) {
        assertNoDeleteNewerThanRead(ctx, metadata, fileIds, readSnapshotId)
        val dataFiles = loadDataFileMeta(ctx, metadata, tableId, fileIds)
        val activeDeletesGrouped = loadActiveDeleteMeta(ctx, metadata, tableId, fileIds)

        for (id in fileIds) {
            val df = dataFiles[id]
                ?: invalid(
                    "flushInlinedDataWithSnapshots: existing-file delete targets unknown data_file_id $id for table $tableId",
                )
            val (dfBegin, dfRecordCount) = validateDataFileMeta(ctx, metadata, df, tableId, readSnapshotId, currentSnapshotId)
            val expected = expectedByFileId.getValue(id)
            if (expected.maxPosition >= dfRecordCount) {
                corrupt(
                    "Inlined delete position ${expected.maxPosition} exceeds record_count $dfRecordCount " +
                        "for data_file_id $id",
                )
            }
            val activeDeletes = activeDeletesGrouped[id].orEmpty()
            if (activeDeletes.size > 1) {
                corrupt("Multiple active delete files found for data_file_id $id on table $tableId")
            }
            val prior = activeDeletes.singleOrNull()
            if (df.endSnapshot != null && prior == null) {
                requireNoEndedDeleteHistory(ctx, metadata, tableId, id)
            }
            validateReplacementAgainstPrior(
                suppliedByFileId.getValue(id),
                dfBegin,
                dfRecordCount,
                expected,
                prior,
                readSnapshotId,
            )
        }
    }

    private fun loadDataFileMeta(
        ctx: DSLContext,
        metadata: MetadataQuery,
        tableId: Long,
        fileIds: List<Long>,
    ): Map<Long, DataFileMeta> {
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        return metadata.fetch(
            ctx,
            ctx.select(file.DATA_FILE_ID, file.BEGIN_SNAPSHOT, file.END_SNAPSHOT, file.RECORD_COUNT)
                .from(file)
                .where(file.TABLE_ID.eq(tableId))
                .and(file.DATA_FILE_ID.`in`(fileIds)),
        ) { r ->
            val id = r.get(0, Long::class.javaObjectType) ?: corrupt("NULL data_file_id in ducklake_data_file")
            DataFileMeta(
                dataFileId = id,
                beginSnapshot = r.get(1, Long::class.javaObjectType),
                endSnapshot = r.get(2, Long::class.javaObjectType),
                recordCount = r.get(3, Long::class.javaObjectType),
            )
        }.associateBy { it.dataFileId }
    }

    private fun loadActiveDeleteMeta(
        ctx: DSLContext,
        metadata: MetadataQuery,
        tableId: Long,
        fileIds: List<Long>,
    ): Map<Long, List<ActiveDeleteMeta>> {
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        return metadata.fetch(
            ctx,
            ctx.select(delfile.DATA_FILE_ID, delfile.BEGIN_SNAPSHOT, delfile.PARTIAL_MAX, delfile.DELETE_COUNT)
                .from(delfile)
                .where(delfile.TABLE_ID.eq(tableId))
                .and(delfile.DATA_FILE_ID.`in`(fileIds))
                .and(delfile.END_SNAPSHOT.isNull),
        ) { r ->
            val id = r.get(0, Long::class.javaObjectType) ?: corrupt("NULL data_file_id in ducklake_delete_file")
            ActiveDeleteMeta(
                dataFileId = id,
                beginSnapshot = r.get(1, Long::class.javaObjectType),
                partialMax = r.get(2, Long::class.javaObjectType),
                deleteCount = r.get(3, Long::class.javaObjectType),
            )
        }.groupBy { it.dataFileId }
    }

    private fun validateDataFileMeta(
        ctx: DSLContext,
        metadata: MetadataQuery,
        df: DataFileMeta,
        tableId: Long,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ): Pair<Long, Long> {
        val dfBegin = df.beginSnapshot
        val dfRecordCount = df.recordCount
        if (dfBegin == null || dfBegin < 0) {
            corrupt("Invalid ducklake_data_file begin_snapshot for data_file_id ${df.dataFileId} on table $tableId")
        }
        if (dfRecordCount == null || dfRecordCount < 0) {
            corrupt("Invalid ducklake_data_file record_count for data_file_id ${df.dataFileId} on table $tableId")
        }
        val begin = dfBegin
        val recordCount = dfRecordCount
        if (begin > readSnapshotId) {
            staleOrCorrupt(
                ctx,
                metadata,
                readSnapshotId,
                currentSnapshotId,
                "Transaction conflict - data_file_id ${df.dataFileId} was created after read snapshot $readSnapshotId",
                "data_file_id ${df.dataFileId} has begin_snapshot $begin newer than current snapshot $readSnapshotId",
            )
        }
        if (df.endSnapshot != null && df.endSnapshot > readSnapshotId) {
            conflict(
                "Transaction conflict - data_file_id ${df.dataFileId} was retired after read snapshot $readSnapshotId. " +
                    "Re-materialize from the current snapshot; this conflict is not retried.",
            )
        }
        return begin to recordCount
    }

    private fun requireNoEndedDeleteHistory(
        ctx: DSLContext,
        metadata: MetadataQuery,
        tableId: Long,
        dataFileId: Long,
    ) {
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val hasEndedDelete = metadata.fetchOne(
            ctx,
            ctx.selectOne()
                .from(delfile)
                .where(delfile.TABLE_ID.eq(tableId))
                .and(delfile.DATA_FILE_ID.eq(dataFileId))
                .and(delfile.END_SNAPSHOT.isNotNull)
                .limit(1),
        ) != null
        if (hasEndedDelete) {
            invalid(
                "flushInlinedDataWithSnapshots: cannot safely replace inlined deletes for retired " +
                    "data_file_id $dataFileId that already has end-snapshotted delete-file history",
            )
        }
    }

    private fun validateReplacementAgainstPrior(
        rep: DucklakeDeleteFragment,
        dataFileBeginSnapshot: Long,
        dataFileRecordCount: Long,
        expected: ExpectedInlinedFileDelete,
        prior: ActiveDeleteMeta?,
        readSnapshotId: Long,
    ) {
        val id = rep.dataFileId
        val repMin = rep.embeddedSnapshotMin!!
        val repMax = rep.embeddedSnapshotMax!!
        requireValid(rep.deleteCount <= dataFileRecordCount) {
            "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                "deleteCount ${rep.deleteCount} exceeding data file record_count $dataFileRecordCount"
        }
        requireValid(repMin >= dataFileBeginSnapshot) {
            "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                "embeddedSnapshotMin $repMin preceding data file begin_snapshot $dataFileBeginSnapshot"
        }
        if (prior == null) {
            requireValid(rep.deleteCount == expected.distinctPositions) {
                "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                    "deleteCount ${rep.deleteCount}, expected ${expected.distinctPositions} inlined position(s)"
            }
            requireValid(repMin == expected.minSnapshot) {
                "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                    "embeddedSnapshotMin $repMin, expected ${expected.minSnapshot}"
            }
            requireValid(repMax == expected.maxSnapshot) {
                "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                    "embeddedSnapshotMax $repMax, expected ${expected.maxSnapshot}"
            }
            return
        }
        val priorBegin = prior.beginSnapshot
        if (priorBegin == null || priorBegin < 0) {
            corrupt("Invalid active delete file begin_snapshot for data_file_id $id")
        }
        val priorPartialMax = prior.partialMax
        if (priorPartialMax != null && priorPartialMax < priorBegin) {
            corrupt(
                "Invalid active delete file partial_max $priorPartialMax < begin_snapshot $priorBegin " +
                    "for data_file_id $id",
            )
        }
        val priorCount = prior.deleteCount
        if (priorCount != null && priorCount < 0) {
            corrupt("Negative active delete file delete_count $priorCount for data_file_id $id")
        }
        if (priorCount != null) {
            if (priorCount > Long.MAX_VALUE - expected.distinctPositions) {
                corrupt("Active delete file delete_count $priorCount overflows with inlined deletes for data_file_id $id")
            }
            val expectedTotal = priorCount + expected.distinctPositions
            requireValid(rep.deleteCount == expectedTotal) {
                "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                    "deleteCount ${rep.deleteCount}, expected $expectedTotal " +
                    "(prior $priorCount + inlined ${expected.distinctPositions})"
            }
        } else {
            requireValid(rep.deleteCount >= expected.distinctPositions) {
                "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                    "deleteCount ${rep.deleteCount}, expected at least ${expected.distinctPositions}"
            }
        }
        val expectedMin = minOf(priorBegin, expected.minSnapshot)
        requireValid(repMin == expectedMin) {
            "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                "embeddedSnapshotMin $repMin, expected $expectedMin"
        }
        if (priorPartialMax != null) {
            val expectedMax = maxOf(priorPartialMax, expected.maxSnapshot)
            requireValid(repMax == expectedMax) {
                "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                    "embeddedSnapshotMax $repMax, expected $expectedMax"
            }
        } else {
            // A prior delete file with NULL partial_max may be either a 2-column plain file at
            // priorBegin or an upstream multi-snapshot flush delete file spanning [priorBegin, readSnapshotId].
            val minExpectedMax = maxOf(priorBegin, expected.maxSnapshot)
            requireValid(repMax in minExpectedMax..readSnapshotId) {
                "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                    "embeddedSnapshotMax $repMax outside [$minExpectedMax, $readSnapshotId]"
            }
        }
    }

    private fun assertNoDeleteNewerThanRead(
        ctx: DSLContext,
        metadata: MetadataQuery,
        dataFileIds: List<Long>,
        readSnapshotId: Long,
    ) {
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val contended = metadata.fetch(
            ctx,
            ctx.select(delfile.DATA_FILE_ID)
                .from(delfile)
                .where(delfile.DATA_FILE_ID.`in`(dataFileIds))
                .and(delfile.BEGIN_SNAPSHOT.gt(readSnapshotId).or(delfile.PARTIAL_MAX.gt(readSnapshotId))),
        ) { it.get(0, Long::class.javaObjectType) }.filterNotNull().toSet()
        if (contended.isNotEmpty()) {
            conflict(
                "Transaction conflict - attempting to delete from data_file_id(s) " + TreeSet(contended) +
                    " - but another transaction wrote delete files for the same data files after this " +
                    "operation read them (read snapshot $readSnapshotId). Committing would supersede " +
                    "those deletions with a delete file that does not contain them; re-plan from the " +
                    "current snapshot. This conflict is not retried.",
            )
        }
    }
}
