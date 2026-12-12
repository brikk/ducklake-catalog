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
    internal data class DeleteValidationResult(
        val hasInlinedFileDeletesToDrain: Boolean,
        val retiredEndSnapshots: Map<Long, Long> = emptyMap(),
    )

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
        val activeCount: Long,
        val foreignTableCount: Long,
        val beginSnapshot: Long?,
        val partialMax: Long?,
        val deleteCount: Long?,
    )

    private data class EndedDeleteMeta(
        val dataFileId: Long,
        val corruptCount: Long,
        val newerEndCount: Long,
        val foreignTableCount: Long,
        val maxEndSnapshot: Long?,
    )

    fun validate(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        replacements: List<DucklakeDeleteFragment>,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ): DeleteValidationResult {
        val suppliedByFileId = replacements.associateBy { it.dataFileId }
        val name = "ducklake_inlined_delete_$tableId"
        if (!reads.dynamicTableExists(ctx, name)) {
            requireValid(suppliedByFileId.isEmpty()) {
                "flushInlinedDataWithSnapshots: existingFileDeletes cover data_file_ids ${suppliedByFileId.keys}, " +
                    "expected [] through read snapshot $readSnapshotId"
            }
            return DeleteValidationResult(hasInlinedFileDeletesToDrain = false)
        }
        val expectedByFileId = loadExpectedInlinedFileDeletes(
            ctx, reads, name, suppliedByFileId.keys, readSnapshotId, currentSnapshotId,
        )
        requireValid(suppliedByFileId.keys == expectedByFileId.keys) {
            "flushInlinedDataWithSnapshots: existingFileDeletes cover data_file_ids ${suppliedByFileId.keys}, " +
                "expected ${expectedByFileId.keys} through read snapshot $readSnapshotId"
        }
        if (expectedByFileId.isEmpty()) {
            return DeleteValidationResult(hasInlinedFileDeletesToDrain = false)
        }
        val retiredEndSnapshots = LinkedHashMap<Long, Long>()
        for (chunk in expectedByFileId.keys.chunked(PAGE_SIZE)) {
            validateReplacementChunk(
                ctx, reads.metadata, tableId, chunk, suppliedByFileId, expectedByFileId,
                readSnapshotId, currentSnapshotId, retiredEndSnapshots,
            )
        }
        return DeleteValidationResult(
            hasInlinedFileDeletesToDrain = true,
            retiredEndSnapshots = retiredEndSnapshots,
        )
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
            // Coalesce duplicate (file_id, row_id) entries to each position's earliest deletion
            // snapshot before taking file-level min/max, matching Trino's minOf coalescing.
            val dedup = ctx.select(
                fileId.`as`("fid"),
                rowId.`as`("rid"),
                DSL.min(begin).`as`("earliest_snap"),
            )
                .from(table)
                .where(begin.le(readSnapshotId))
                .and(after?.let { fileId.gt(it) } ?: DSL.noCondition())
                .groupBy(fileId, rowId)
                .asTable("dedup")
            val dedupFid = DSL.field(DSL.name("dedup", "fid"), Long::class.javaObjectType)
            val dedupRid = DSL.field(DSL.name("dedup", "rid"), Long::class.javaObjectType)
            val dedupSnap = DSL.field(DSL.name("dedup", "earliest_snap"), Long::class.javaObjectType)
            val query = ctx.select(
                dedupFid.`as`("fid"),
                DSL.count().cast(Long::class.javaObjectType).`as`("pos_count"),
                DSL.min(dedupSnap).`as`("min_snap"),
                DSL.max(dedupSnap).`as`("max_snap"),
                DSL.max(dedupRid).`as`("max_pos"),
            )
                .from(dedup)
                .groupBy(dedupFid)
                .orderBy(dedupFid)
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
        retiredEndSnapshots: MutableMap<Long, Long>,
    ) {
        assertNoDeleteNewerThanRead(ctx, metadata, fileIds, readSnapshotId)
        val dataFiles = loadDataFileMeta(ctx, metadata, tableId, fileIds)
        val activeDeletesByFileId = loadActiveDeleteMeta(ctx, metadata, tableId, fileIds)
        val endedDeletesByFileId = loadEndedDeleteMeta(ctx, metadata, tableId, fileIds, readSnapshotId)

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
            val prior = activeDeletesByFileId[id]
            if (prior != null) {
                if (prior.foreignTableCount > 0L) {
                    corrupt("Active delete file for data_file_id $id belongs to a foreign table instead of $tableId")
                }
                if (prior.activeCount > 1L) {
                    corrupt("Multiple active delete files found for data_file_id $id on table $tableId")
                }
            }
            val rep = suppliedByFileId.getValue(id)
            val repMin = rep.embeddedSnapshotMin!!
            val repMax = rep.embeddedSnapshotMax!!
            if (df.endSnapshot != null) {
                if (prior != null) {
                    corrupt("Retired data_file_id $id on table $tableId still has an active delete file")
                }
                if (df.endSnapshot <= dfBegin) {
                    corrupt("Invalid retired data_file_id $id lifetime [$dfBegin, ${df.endSnapshot}) on table $tableId")
                }
                if (expected.maxSnapshot >= df.endSnapshot) {
                    corrupt(
                        "Inlined delete snapshot ${expected.maxSnapshot} is not before retirement snapshot " +
                            "${df.endSnapshot} of data_file_id $id",
                    )
                }
                requireValid(repMax < df.endSnapshot) {
                    "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for retired data_file_id $id " +
                        "has embeddedSnapshotMax $repMax at or after data file end_snapshot ${df.endSnapshot}"
                }
                retiredEndSnapshots[id] = df.endSnapshot
            }
            validateNoEndedDeleteHistory(
                ctx, metadata, id, rep.path, repMin, endedDeletesByFileId[id], readSnapshotId, currentSnapshotId,
            )
            validateReplacementAgainstPrior(
                rep,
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
        val query = ctx.select(
            file.DATA_FILE_ID.`as`("fid"),
            DSL.count().cast(Long::class.javaObjectType).`as`("row_count"),
            DSL.min(file.BEGIN_SNAPSHOT).`as`("begin_snapshot"),
            DSL.min(file.END_SNAPSHOT).`as`("end_snapshot"),
            DSL.min(file.RECORD_COUNT).`as`("record_count"),
        )
            .from(file)
            .where(file.TABLE_ID.eq(tableId))
            .and(file.DATA_FILE_ID.`in`(fileIds))
            .groupBy(file.DATA_FILE_ID)
            .orderBy(file.DATA_FILE_ID)
            .limit(fileIds.size)
        return metadata.fetch(ctx, query) { r ->
            val id = r.get(0, Long::class.javaObjectType) ?: corrupt("NULL data_file_id in ducklake_data_file")
            val rowCount = r.get(1, Long::class.javaObjectType) ?: 0L
            if (rowCount > 1L) {
                corrupt("Multiple ducklake_data_file rows found for data_file_id $id on table $tableId")
            }
            DataFileMeta(
                dataFileId = id,
                beginSnapshot = r.get(2, Long::class.javaObjectType),
                endSnapshot = r.get(3, Long::class.javaObjectType),
                recordCount = r.get(4, Long::class.javaObjectType),
            )
        }.associateBy { it.dataFileId }
    }

    private fun loadActiveDeleteMeta(
        ctx: DSLContext,
        metadata: MetadataQuery,
        tableId: Long,
        fileIds: List<Long>,
    ): Map<Long, ActiveDeleteMeta> {
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val foreignTable = delfile.TABLE_ID.isNull.or(delfile.TABLE_ID.ne(tableId))
        val one = DSL.inline(1)
        val query = ctx.select(
            delfile.DATA_FILE_ID.`as`("fid"),
            DSL.count().cast(Long::class.javaObjectType).`as`("active_count"),
            DSL.count(DSL.`when`(foreignTable, one)).cast(Long::class.javaObjectType).`as`("foreign_table_count"),
            DSL.min(delfile.BEGIN_SNAPSHOT).`as`("begin_snapshot"),
            DSL.min(delfile.PARTIAL_MAX).`as`("partial_max"),
            DSL.min(delfile.DELETE_COUNT).`as`("delete_count"),
        )
            .from(delfile)
            .where(delfile.DATA_FILE_ID.`in`(fileIds))
            .and(delfile.END_SNAPSHOT.isNull)
            .groupBy(delfile.DATA_FILE_ID)
            .orderBy(delfile.DATA_FILE_ID)
            .limit(fileIds.size)
        return metadata.fetch(ctx, query) { r ->
            val id = r.get(0, Long::class.javaObjectType) ?: corrupt("NULL data_file_id in ducklake_delete_file")
            ActiveDeleteMeta(
                dataFileId = id,
                activeCount = r.get(1, Long::class.javaObjectType) ?: 0L,
                foreignTableCount = r.get(2, Long::class.javaObjectType) ?: 0L,
                beginSnapshot = r.get(3, Long::class.javaObjectType),
                partialMax = r.get(4, Long::class.javaObjectType),
                deleteCount = r.get(5, Long::class.javaObjectType),
            )
        }.associateBy { it.dataFileId }
    }

    private fun loadEndedDeleteMeta(
        ctx: DSLContext,
        metadata: MetadataQuery,
        tableId: Long,
        fileIds: List<Long>,
        readSnapshotId: Long,
    ): Map<Long, EndedDeleteMeta> {
        val delfile = DUCKLAKE_DELETE_FILE.`as`("delfile")
        val corruptCond = delfile.BEGIN_SNAPSHOT.isNull
            .or(delfile.BEGIN_SNAPSHOT.lt(0L))
            .or(delfile.END_SNAPSHOT.lt(delfile.BEGIN_SNAPSHOT))
        val newerEnd = delfile.END_SNAPSHOT.gt(readSnapshotId)
        val foreignTable = delfile.TABLE_ID.isNull.or(delfile.TABLE_ID.ne(tableId))
        val one = DSL.inline(1)
        val query = ctx.select(
            delfile.DATA_FILE_ID.`as`("fid"),
            DSL.count(DSL.`when`(corruptCond, one)).cast(Long::class.javaObjectType).`as`("corrupt_count"),
            DSL.count(DSL.`when`(newerEnd, one)).cast(Long::class.javaObjectType).`as`("newer_end_count"),
            DSL.count(DSL.`when`(foreignTable, one)).cast(Long::class.javaObjectType).`as`("foreign_table_count"),
            DSL.max(delfile.END_SNAPSHOT).`as`("max_end_snapshot"),
        )
            .from(delfile)
            .where(delfile.DATA_FILE_ID.`in`(fileIds))
            .and(delfile.END_SNAPSHOT.isNotNull)
            .groupBy(delfile.DATA_FILE_ID)
            .orderBy(delfile.DATA_FILE_ID)
            .limit(fileIds.size)
        return metadata.fetch(ctx, query) { r ->
            val id = r.get(0, Long::class.javaObjectType) ?: corrupt("NULL data_file_id in ducklake_delete_file")
            EndedDeleteMeta(
                dataFileId = id,
                corruptCount = r.get(1, Long::class.javaObjectType) ?: 0L,
                newerEndCount = r.get(2, Long::class.javaObjectType) ?: 0L,
                foreignTableCount = r.get(3, Long::class.javaObjectType) ?: 0L,
                maxEndSnapshot = r.get(4, Long::class.javaObjectType),
            )
        }.associateBy { it.dataFileId }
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
        if (df.endSnapshot != null && df.endSnapshot < begin) {
            corrupt(
                "Invalid ducklake_data_file end_snapshot ${df.endSnapshot} < begin_snapshot $begin " +
                    "for data_file_id ${df.dataFileId} on table $tableId",
            )
        }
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

    private fun validateNoEndedDeleteHistory(
        ctx: DSLContext,
        metadata: MetadataQuery,
        dataFileId: Long,
        replacementPath: String,
        replacementMinSnapshot: Long,
        ended: EndedDeleteMeta?,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ) {
        if (ended == null) {
            return
        }
        if (ended.corruptCount > 0 || ended.foreignTableCount > 0) {
            corrupt("Corrupt ended delete-file metadata for data_file_id $dataFileId; cannot safely flush")
        }
        if (ended.newerEndCount > 0) {
            staleOrCorrupt(
                ctx,
                metadata,
                readSnapshotId,
                currentSnapshotId,
                "Transaction conflict - a delete file for data_file_id $dataFileId was superseded after " +
                    "read snapshot $readSnapshotId. Re-materialize from the current snapshot; " +
                    "this conflict is not retried.",
                "Ended delete file for data_file_id $dataFileId carries end_snapshot newer than current snapshot " +
                    "$readSnapshotId",
            )
        }
        val maxEnded = ended.maxEndSnapshot
            ?: corrupt("Missing max end_snapshot for ended delete files on data_file_id $dataFileId")
        if (maxEnded > replacementMinSnapshot) {
            invalid(
                "flushInlinedDataWithSnapshots: existing-file delete $replacementPath for data_file_id $dataFileId " +
                    "with embeddedSnapshotMin $replacementMinSnapshot overlaps ended delete-file history ending at " +
                    "snapshot $maxEnded",
            )
        }
        // Even when maxEnded <= replacementMinSnapshot, promoting a cumulative plain delete file into
        // a snapshot-tagged replacement while an ended predecessor remains would re-tag positions
        // inherited from the predecessor at replacementMinSnapshot; CDC planners trust embedded tags
        // and skip predecessor subtraction, double-emitting and shifting those earlier deletions.
        invalid(
            "flushInlinedDataWithSnapshots: cannot promote existing-file delete $replacementPath for " +
                "data_file_id $dataFileId to a snapshot-tagged replacement while ended delete-file history exists " +
                "(ended at snapshot $maxEnded): cumulative positions inherited from ended predecessors would be " +
                "re-tagged at $replacementMinSnapshot and corrupt CDC change-feed attribution",
        )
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
            ?: invalid(
                "flushInlinedDataWithSnapshots: active delete file for data_file_id $id has NULL delete_count; " +
                    "cannot verify replacement coverage from metadata alone",
            )
        if (priorCount <= 0) {
            corrupt("Non-positive active delete file delete_count $priorCount for data_file_id $id")
        }
        if (priorPartialMax != null && priorCount == 1L && priorPartialMax != priorBegin) {
            corrupt(
                "Single-position active delete file for data_file_id $id cannot span [$priorBegin, $priorPartialMax]",
            )
        }
        if (priorCount > Long.MAX_VALUE - expected.distinctPositions) {
            corrupt("Active delete file delete_count $priorCount overflows with inlined deletes for data_file_id $id")
        }
        val expectedTotal = priorCount + expected.distinctPositions
        requireValid(rep.deleteCount == expectedTotal) {
            "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                "deleteCount ${rep.deleteCount}, expected $expectedTotal " +
                "(prior $priorCount + inlined ${expected.distinctPositions}); metadata-only validation cannot " +
                "distinguish overlapping delete positions from omitted deletions"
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
        } else if (priorCount == 1L) {
            // A single-position prior delete file can carry only one snapshot (priorBegin).
            val expectedMax = maxOf(priorBegin, expected.maxSnapshot)
            requireValid(repMax == expectedMax) {
                "flushInlinedDataWithSnapshots: existing-file delete ${rep.path} for data_file_id $id has " +
                    "embeddedSnapshotMax $repMax, expected $expectedMax"
            }
        } else {
            // A multi-position prior delete file with NULL partial_max may be either a 2-column plain file at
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
            ctx.selectDistinct(delfile.DATA_FILE_ID)
                .from(delfile)
                .where(delfile.DATA_FILE_ID.`in`(dataFileIds))
                .and(delfile.BEGIN_SNAPSHOT.gt(readSnapshotId).or(delfile.PARTIAL_MAX.gt(readSnapshotId)))
                .orderBy(delfile.DATA_FILE_ID)
                .limit(dataFileIds.size),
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
