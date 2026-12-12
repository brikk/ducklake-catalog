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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_INLINED_DATA_TABLES
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SNAPSHOT
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL

/**
 * Validates `flushInlinedDataWithSnapshots` payloads against the catalog's physical inline tables
 * and (via [FlushInlinedDeleteValidator]) inlined file-delete ledger before any metadata is
 * registered or inlined rows are physically deleted.
 *
 * Every catalog check uses bounded aggregate or paged queries (never transferring raw inlined data
 * rows or individual deleted positions) and runs fresh inside each write-transaction attempt so
 * retries against concurrent unrelated commits stay consistent.
 */
internal object FlushInlinedDataValidator {
    internal const val PAGE_SIZE = 256
    internal const val MAX_TRAVERSAL_BUDGET = 65_536

    internal data class ValidatedFlush(
        val inlineTablesToDrain: List<InlinedDataTable>,
        val hasInlinedFileDeletesToDrain: Boolean,
        val retiredDeleteEndSnapshots: Map<Long, Long> = emptyMap(),
    )

    internal data class ExpectedInlineTable(
        val table: InlinedDataTable,
        val recordCount: Long,
        val minBeginSnapshot: Long,
        val maxBeginSnapshot: Long,
        val minRowId: Long,
        val deletedCount: Long,
        val minDeleteSnapshot: Long?,
        val maxDeleteSnapshot: Long?,
    ) {
        fun signature(): InlineTableSignature = InlineTableSignature(
            minRowId = minRowId,
            recordCount = recordCount,
            minBeginSnapshot = minBeginSnapshot,
            maxBeginSnapshot = maxBeginSnapshot,
            deletedCount = deletedCount,
            minDeleteSnapshot = minDeleteSnapshot,
            maxDeleteSnapshot = maxDeleteSnapshot,
        )
    }

    internal data class InlineTableSignature(
        val minRowId: Long,
        val recordCount: Long,
        val minBeginSnapshot: Long,
        val maxBeginSnapshot: Long,
        val deletedCount: Long,
        val minDeleteSnapshot: Long?,
        val maxDeleteSnapshot: Long?,
    )

    private fun FlushedInlinedFile.signature(): InlineTableSignature = InlineTableSignature(
        minRowId = rowIdStart,
        recordCount = fragment.recordCount,
        minBeginSnapshot = beginSnapshot,
        maxBeginSnapshot = partialMax,
        deletedCount = deleteFragment?.deleteCount ?: 0L,
        minDeleteSnapshot = deleteFragment?.embeddedSnapshotMin,
        maxDeleteSnapshot = deleteFragment?.embeddedSnapshotMax,
    )

    private data class InlineAggregate(
        val corruptCount: Long,
        val newerBeginCount: Long,
        val newerEndCount: Long,
        val totalCount: Long,
        val minBegin: Long?,
        val maxBegin: Long?,
        val minRowId: Long?,
        val deletedCount: Long,
        val minEnd: Long?,
        val maxEnd: Long?,
    )

    fun validateInputs(
        files: List<FlushedInlinedFile>,
        existingFileDeletes: List<DucklakeDeleteFragment>,
        readSnapshotId: Long,
    ) {
        require(readSnapshotId >= 0) {
            "flushInlinedDataWithSnapshots: negative read snapshot $readSnapshotId"
        }
        validateFlushedRowIdRanges(files)
        for (f in files) {
            validateFlushedFileInput(f, readSnapshotId)
        }
        val seenFileIds = HashSet<Long>(existingFileDeletes.size)
        for (deletion in existingFileDeletes) {
            validateExistingFileDeleteInput(deletion, readSnapshotId, seenFileIds)
        }
        FlushInlinedPathValidator.validateDistinctInputPaths(files, existingFileDeletes)
    }

    private fun validateFlushedFileInput(
        f: FlushedInlinedFile,
        readSnapshotId: Long,
    ) {
        FlushInlinedPathValidator.validateInputPath(f.fragment.path, f.fragment.pathIsRelative, "output file")
        require(f.fragment.fileSizeBytes >= 0 && f.fragment.footerSize >= 0) {
            "flushInlinedDataWithSnapshots: negative size/footer for ${f.fragment.path}"
        }
        require(f.beginSnapshot >= 0) {
            "flushInlinedDataWithSnapshots: negative begin_snapshot ${f.beginSnapshot} for ${f.fragment.path}"
        }
        require(f.beginSnapshot <= f.partialMax) {
            "flushInlinedDataWithSnapshots: begin > partial_max for ${f.fragment.path}"
        }
        require(f.fragment.recordCount > 1L || f.beginSnapshot == f.partialMax) {
            "flushInlinedDataWithSnapshots: single-row output ${f.fragment.path} cannot span " +
                "[${f.beginSnapshot}, ${f.partialMax}]"
        }
        require(f.partialMax <= readSnapshotId) {
            "flushInlinedDataWithSnapshots: partial_max ${f.partialMax} exceeds read snapshot " +
                "$readSnapshotId for ${f.fragment.path}"
        }
        f.deleteFragment?.let { del ->
            FlushInlinedPathValidator.validateInputPath(del.path, pathIsRelative = true, "delete fragment")
            require(del.format.isNotBlank()) {
                "flushInlinedDataWithSnapshots: delete fragment format for ${del.path} must not be blank"
            }
            require(del.hasEmbeddedSnapshots) {
                "flushInlinedDataWithSnapshots: delete fragment for ${f.fragment.path} must carry embedded snapshot ids"
            }
            val delMin = del.embeddedSnapshotMin!!
            val delMax = del.embeddedSnapshotMax!!
            require(del.deleteCount > 0 && del.deleteCount <= f.fragment.recordCount) {
                "flushInlinedDataWithSnapshots: delete fragment count ${del.deleteCount} out of range " +
                    "1..${f.fragment.recordCount} for ${f.fragment.path}"
            }
            require(del.fileSizeBytes >= 0 && del.footerSize >= 0) {
                "flushInlinedDataWithSnapshots: negative size/footer on delete fragment ${del.path}"
            }
            require(delMin >= 0 && delMin <= delMax) {
                "flushInlinedDataWithSnapshots: invalid embedded snapshot range [$delMin, $delMax] on ${del.path}"
            }
            require(del.deleteCount > 1L || delMin == delMax) {
                "flushInlinedDataWithSnapshots: single-position delete fragment ${del.path} cannot span " +
                    "[$delMin, $delMax]"
            }
            require(delMin >= f.beginSnapshot) {
                "flushInlinedDataWithSnapshots: delete fragment ${del.path} embeddedSnapshotMin $delMin " +
                    "precedes file beginSnapshot ${f.beginSnapshot}"
            }
            require(delMax <= readSnapshotId) {
                "flushInlinedDataWithSnapshots: delete fragment ${del.path} contains a snapshot newer than " +
                    "read snapshot $readSnapshotId"
            }
        }
    }

    private fun validateExistingFileDeleteInput(
        deletion: DucklakeDeleteFragment,
        readSnapshotId: Long,
        seenFileIds: MutableSet<Long>,
    ) {
        FlushInlinedPathValidator.validateInputPath(deletion.path, pathIsRelative = true, "existing-file delete")
        require(deletion.format.isNotBlank()) {
            "flushInlinedDataWithSnapshots: existing-file delete format for ${deletion.path} must not be blank"
        }
        require(deletion.dataFileId >= 0) {
            "flushInlinedDataWithSnapshots: negative data_file_id ${deletion.dataFileId} on ${deletion.path}"
        }
        require(seenFileIds.add(deletion.dataFileId)) {
            "flushInlinedDataWithSnapshots: duplicate existing-file delete for data_file_id ${deletion.dataFileId}"
        }
        require(deletion.deleteCount > 0) {
            "flushInlinedDataWithSnapshots: non-positive deleteCount ${deletion.deleteCount} on ${deletion.path}"
        }
        require(deletion.fileSizeBytes >= 0 && deletion.footerSize >= 0) {
            "flushInlinedDataWithSnapshots: negative size/footer on existing-file delete ${deletion.path}"
        }
        require(deletion.hasEmbeddedSnapshots) {
            "flushInlinedDataWithSnapshots: existing-file delete ${deletion.path} must carry embedded snapshot ids"
        }
        val min = deletion.embeddedSnapshotMin!!
        val max = deletion.embeddedSnapshotMax!!
        require(min >= 0 && min <= max) {
            "flushInlinedDataWithSnapshots: invalid embedded snapshot range [$min, $max] on ${deletion.path}"
        }
        require(deletion.deleteCount > 1L || min == max) {
            "flushInlinedDataWithSnapshots: single-position existing-file delete ${deletion.path} cannot span " +
                "[$min, $max]"
        }
        require(max <= readSnapshotId) {
            "flushInlinedDataWithSnapshots: delete ${deletion.path} contains a snapshot newer than " +
                "read snapshot $readSnapshotId"
        }
    }

    /**
     * Each flushed file must have positive recordCount, nonnegative row_id_start, and no overflow.
     * When no flushed file carries deleted rows (`deleteFragment == null` on all files), every row
     * across every physical inline table is live and was allocated monotonically without cross-schema
     * updates, so physical `[rowIdStart, rowIdStart + recordCount)` ranges cannot overlap. When any
     * file carries deleted rows, repeated inline UPDATEs and cross-schema UPDATEs can share the same
     * `row_id` (and even the same `rowIdStart`) across physical inline tables; in-transaction
     * validation matches outputs 1-to-1 against each physical inline table's validated signature.
     */
    private fun validateFlushedRowIdRanges(files: List<FlushedInlinedFile>) {
        val ordered = files.sortedBy { it.rowIdStart }
        ordered.forEach { file ->
            require(file.fragment.recordCount > 0) {
                "flushInlinedDataWithSnapshots: non-positive recordCount ${file.fragment.recordCount} " +
                    "for ${file.fragment.path}"
            }
            require(file.rowIdStart >= 0) { "flush: negative row_id_start for ${file.fragment.path}" }
            require(file.fragment.recordCount <= Long.MAX_VALUE - file.rowIdStart) {
                "flush: row-id range overflows for ${file.fragment.path}"
            }
        }
        if (ordered.none { it.deleteFragment != null }) {
            ordered.zipWithNext().forEach { (left, right) ->
                val leftEnd = left.rowIdStart + left.fragment.recordCount
                require(right.rowIdStart >= leftEnd) {
                    "flush: row-id ranges overlap for ${left.fragment.path} and ${right.fragment.path}"
                }
            }
        }
    }

    fun validateInTransaction(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        files: List<FlushedInlinedFile>,
        existingFileDeletes: List<DucklakeDeleteFragment>,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ): ValidatedFlush {
        val tablesToDrain = validateInlinedDataTables(
            ctx, reads, tableId, files, readSnapshotId, currentSnapshotId,
        )
        val deleteValidation = FlushInlinedDeleteValidator.validate(
            ctx, reads, tableId, existingFileDeletes, readSnapshotId, currentSnapshotId,
        )
        FlushInlinedPathValidator.validateFreshPathsInTransaction(
            ctx, reads, tableId, files, existingFileDeletes,
        )
        return ValidatedFlush(
            tablesToDrain,
            deleteValidation.hasInlinedFileDeletesToDrain,
            deleteValidation.retiredEndSnapshots,
        )
    }

    private fun validateInlinedDataTables(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        files: List<FlushedInlinedFile>,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ): List<InlinedDataTable> {
        val expectedTables = loadNonemptyInlineTables(ctx, reads, tableId, readSnapshotId, currentSnapshotId)
        requireValid(files.size == expectedTables.size) {
            "flushInlinedDataWithSnapshots: expected ${expectedTables.size} output file(s) for nonempty physical " +
                "inline table(s) ${expectedTables.map { it.table.name }} through read snapshot $readSnapshotId, " +
                "got ${files.size}"
        }
        if (expectedTables.isEmpty()) {
            return emptyList()
        }
        return matchOutputsToExpectedTables(files, expectedTables, readSnapshotId)
    }

    /**
     * Matches supplied outputs 1-to-1 against physical inline tables in O(N) time via a multiset
     * keyed by full [InlineTableSignature], supporting cross-schema UPDATEs that share `min(row_id)`
     * across schema versions without quadratic scans at [MAX_TRAVERSAL_BUDGET].
     */
    internal fun matchOutputsToExpectedTables(
        files: List<FlushedInlinedFile>,
        expectedTables: List<ExpectedInlineTable>,
        readSnapshotId: Long,
    ): List<InlinedDataTable> {
        val filesBySignature = HashMap<InlineTableSignature, ArrayDeque<FlushedInlinedFile>>(files.size * 2)
        for (file in files) {
            filesBySignature.getOrPut(file.signature()) { ArrayDeque(1) }.addLast(file)
        }
        var firstUnmatched: ExpectedInlineTable? = null
        for (expected in expectedTables) {
            val sig = expected.signature()
            val bucket = filesBySignature[sig]
            if (bucket != null && bucket.isNotEmpty()) {
                bucket.removeFirst()
                if (bucket.isEmpty()) {
                    filesBySignature.remove(sig)
                }
            } else if (firstUnmatched == null) {
                firstUnmatched = expected
            }
        }
        if (firstUnmatched == null) {
            return expectedTables.map { it.table }
        }
        val remainingFiles = filesBySignature.values.asSequence().flatten()
        val candidate = remainingFiles.firstOrNull {
            it.rowIdStart == firstUnmatched.minRowId &&
                (it.beginSnapshot == firstUnmatched.minBeginSnapshot || it.partialMax == firstUnmatched.maxBeginSnapshot)
        } ?: remainingFiles.firstOrNull { it.rowIdStart == firstUnmatched.minRowId }
        if (candidate != null) {
            validateFileMatchesInlineTable(candidate, firstUnmatched, readSnapshotId)
        }
        val previewStarts = files.asSequence().map { it.rowIdStart }.take(16).sorted().toList()
        invalid(
            "flushInlinedDataWithSnapshots: missing output file with rowIdStart=${firstUnmatched.minRowId} for " +
                "${firstUnmatched.table.name} (supplied rowIdStarts=$previewStarts)",
        )
    }

    private fun validateFileMatchesInlineTable(
        supplied: FlushedInlinedFile,
        expected: ExpectedInlineTable,
        readSnapshotId: Long,
    ) {
        val tableName = expected.table.name
        requireValid(supplied.fragment.recordCount == expected.recordCount) {
            "flushInlinedDataWithSnapshots: output ${supplied.fragment.path} for $tableName has recordCount " +
                "${supplied.fragment.recordCount}, expected ${expected.recordCount} through read snapshot $readSnapshotId"
        }
        requireValid(supplied.beginSnapshot == expected.minBeginSnapshot) {
            "flushInlinedDataWithSnapshots: output ${supplied.fragment.path} for $tableName has beginSnapshot " +
                "${supplied.beginSnapshot}, expected ${expected.minBeginSnapshot}"
        }
        requireValid(supplied.partialMax == expected.maxBeginSnapshot) {
            "flushInlinedDataWithSnapshots: output ${supplied.fragment.path} for $tableName has partialMax " +
                "${supplied.partialMax}, expected ${expected.maxBeginSnapshot}"
        }
        if (expected.deletedCount == 0L) {
            requireValid(supplied.deleteFragment == null) {
                "flushInlinedDataWithSnapshots: unexpected deleteFragment on ${supplied.fragment.path} for " +
                    "$tableName which has no deleted rows through read snapshot $readSnapshotId"
            }
            return
        }
        val del = supplied.deleteFragment
            ?: invalid(
                "flushInlinedDataWithSnapshots: missing deleteFragment on ${supplied.fragment.path} for $tableName " +
                    "which has ${expected.deletedCount} deleted row(s) through read snapshot $readSnapshotId",
            )
        requireValid(del.deleteCount == expected.deletedCount) {
            "flushInlinedDataWithSnapshots: deleteFragment ${del.path} for $tableName has deleteCount " +
                "${del.deleteCount}, expected ${expected.deletedCount}"
        }
        requireValid(del.embeddedSnapshotMin == expected.minDeleteSnapshot) {
            "flushInlinedDataWithSnapshots: deleteFragment ${del.path} for $tableName has embeddedSnapshotMin " +
                "${del.embeddedSnapshotMin}, expected ${expected.minDeleteSnapshot}"
        }
        requireValid(del.embeddedSnapshotMax == expected.maxDeleteSnapshot) {
            "flushInlinedDataWithSnapshots: deleteFragment ${del.path} for $tableName has embeddedSnapshotMax " +
                "${del.embeddedSnapshotMax}, expected ${expected.maxDeleteSnapshot}"
        }
    }

    private fun loadNonemptyInlineTables(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ): List<ExpectedInlineTable> {
        if (!reads.dynamicTableExists(ctx, "ducklake_inlined_data_tables")) {
            return emptyList()
        }
        val registry = DUCKLAKE_INLINED_DATA_TABLES.`as`("inlined")
        val corruptRegistry = try {
            reads.metadata.fetchOne(
                ctx,
                ctx.selectOne()
                    .from(registry)
                    .where(registry.TABLE_ID.eq(tableId))
                    .and(registry.SCHEMA_VERSION.isNull.or(registry.SCHEMA_VERSION.lt(0L)))
                    .limit(1),
            ) != null
        } catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, "ducklake_inlined_data_tables", "validate flush inline registry")
            return emptyList()
        }
        if (corruptRegistry) {
            corrupt("Corrupt schema_version in ducklake_inlined_data_tables for table $tableId; cannot safely flush")
        }
        val expected = mutableListOf<ExpectedInlineTable>()
        var after: Long? = null
        var inspected = 0
        var hasMore = true
        while (hasMore) {
            val page = reads.metadata.fetch(
                ctx,
                ctx.selectDistinct(registry.SCHEMA_VERSION)
                    .from(registry)
                    .where(registry.TABLE_ID.eq(tableId))
                    .and(after?.let { registry.SCHEMA_VERSION.gt(it) } ?: DSL.noCondition())
                    .orderBy(registry.SCHEMA_VERSION)
                    .limit(PAGE_SIZE),
            ) { it.get(0, Long::class.javaObjectType) }.filterNotNull()
            inspected += page.size
            requireValid(inspected <= MAX_TRAVERSAL_BUDGET) {
                "flushInlinedDataWithSnapshots: inline-schema traversal budget exceeded for table $tableId"
            }
            for (schemaVersion in page) {
                summarizeInlineTable(ctx, reads, tableId, schemaVersion, readSnapshotId, currentSnapshotId)
                    ?.let { expected.add(it) }
            }
            hasMore = page.size == PAGE_SIZE
            if (hasMore) {
                after = page.last()
            }
        }
        return expected
    }

    private fun summarizeInlineTable(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        schemaVersion: Long,
        readSnapshotId: Long,
        currentSnapshotId: Long,
    ): ExpectedInlineTable? {
        val inlined = reads.inlinedDataTable(ctx, tableId, schemaVersion)
        if (!reads.dynamicTableExists(ctx, inlined.name)) {
            return null
        }
        val row = fetchInlineAggregate(ctx, reads, inlined, readSnapshotId) ?: return null
        if (row.corruptCount > 0) {
            corrupt("Corrupt row identity or snapshot metadata in ${inlined.name}; cannot safely flush")
        }
        if (row.newerEndCount > 0) {
            staleOrCorrupt(
                ctx,
                reads.metadata,
                readSnapshotId,
                currentSnapshotId,
                "Transaction conflict - inlined rows in ${inlined.name} were deleted after read snapshot " +
                    "$readSnapshotId. Re-materialize from the current snapshot; this conflict is not retried.",
                "Inlined rows in ${inlined.name} carry end_snapshot newer than current snapshot $readSnapshotId",
            )
        }
        if (row.newerBeginCount > 0) {
            staleOrCorrupt(
                ctx,
                reads.metadata,
                readSnapshotId,
                currentSnapshotId,
                "Transaction conflict - inlined rows were inserted into ${inlined.name} after read snapshot " +
                    "$readSnapshotId. Re-materialize from the current snapshot; this conflict is not retried.",
                "Inlined rows in ${inlined.name} carry begin_snapshot newer than current snapshot $readSnapshotId",
            )
        }
        if (row.totalCount == 0L) {
            return null
        }
        val minBegin = row.minBegin ?: corrupt("Missing min begin_snapshot in nonempty ${inlined.name}")
        val maxBegin = row.maxBegin ?: corrupt("Missing max begin_snapshot in nonempty ${inlined.name}")
        val minRowId = row.minRowId ?: corrupt("Missing min row_id in nonempty ${inlined.name}")
        if (row.deletedCount > 0 && (row.minEnd == null || row.maxEnd == null)) {
            corrupt("Missing end_snapshot bounds for deleted rows in ${inlined.name}")
        }
        return ExpectedInlineTable(
            table = inlined,
            recordCount = row.totalCount,
            minBeginSnapshot = minBegin,
            maxBeginSnapshot = maxBegin,
            minRowId = minRowId,
            deletedCount = row.deletedCount,
            minDeleteSnapshot = if (row.deletedCount > 0) row.minEnd else null,
            maxDeleteSnapshot = if (row.deletedCount > 0) row.maxEnd else null,
        )
    }

    private fun fetchInlineAggregate(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        inlined: InlinedDataTable,
        readSnapshotId: Long,
    ): InlineAggregate? {
        val rowId = inlined.rowId
        val begin = inlined.beginSnapshot
        val end = inlined.endSnapshot
        val corruptCond = rowId.isNull.or(rowId.lt(0L))
            .or(begin.isNull).or(begin.lt(0L))
            .or(end.isNotNull.and(end.lt(begin)))
        val inScope = begin.isNotNull.and(begin.ge(0L)).and(begin.le(readSnapshotId))
        val newerBegin = begin.isNotNull.and(begin.gt(readSnapshotId))
        val newerEnd = inScope.and(end.isNotNull).and(end.gt(readSnapshotId))
        val deletedInScope = inScope.and(end.isNotNull).and(end.le(readSnapshotId))
        val one = DSL.inline(1)
        val query = ctx.select(
            DSL.count(DSL.`when`(corruptCond, one)).cast(Long::class.javaObjectType).`as`("corrupt_count"),
            DSL.count(DSL.`when`(newerBegin, one)).cast(Long::class.javaObjectType).`as`("newer_begin_count"),
            DSL.count(DSL.`when`(newerEnd, one)).cast(Long::class.javaObjectType).`as`("newer_end_count"),
            DSL.count(DSL.`when`(inScope, one)).cast(Long::class.javaObjectType).`as`("total_count"),
            DSL.min(DSL.`when`(inScope, begin)).`as`("min_begin"),
            DSL.max(DSL.`when`(inScope, begin)).`as`("max_begin"),
            DSL.min(DSL.`when`(inScope, rowId)).`as`("min_row_id"),
            DSL.count(DSL.`when`(deletedInScope, one)).cast(Long::class.javaObjectType).`as`("deleted_count"),
            DSL.min(DSL.`when`(deletedInScope, end)).`as`("min_end"),
            DSL.max(DSL.`when`(deletedInScope, end)).`as`("max_end"),
        ).from(inlined.table)

        return try {
            reads.metadata.fetch(ctx, query) { r ->
                InlineAggregate(
                    corruptCount = r.get(0, Long::class.javaObjectType) ?: 0L,
                    newerBeginCount = r.get(1, Long::class.javaObjectType) ?: 0L,
                    newerEndCount = r.get(2, Long::class.javaObjectType) ?: 0L,
                    totalCount = r.get(3, Long::class.javaObjectType) ?: 0L,
                    minBegin = r.get(4, Long::class.javaObjectType),
                    maxBegin = r.get(5, Long::class.javaObjectType),
                    minRowId = r.get(6, Long::class.javaObjectType),
                    deletedCount = r.get(7, Long::class.javaObjectType) ?: 0L,
                    minEnd = r.get(8, Long::class.javaObjectType),
                    maxEnd = r.get(9, Long::class.javaObjectType),
                )
            }.singleOrNull()
        } catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlined.name, "summarize inlined data table for flush")
            null
        }
    }

    internal fun invalid(message: String): Nothing = throw DucklakeInvalidOperationException(message)

    internal inline fun requireValid(condition: Boolean, lazyMessage: () -> String) {
        if (!condition) {
            invalid(lazyMessage())
        }
    }

    internal fun corrupt(message: String): Nothing = throw DucklakeCatalogCorruptionException(message)

    internal fun conflict(message: String): Nothing = throw LogicalConflictException(message)

    internal fun staleOrCorrupt(
        ctx: DSLContext,
        metadata: MetadataQuery,
        readSnapshotId: Long,
        currentSnapshotId: Long,
        conflictMessage: String,
        corruptMessage: String,
    ): Nothing {
        // Under PostgreSQL READ COMMITTED, a concurrent commit after baseSnapshotId was loaded can
        // already be visible inside this attempt before currentSnapshotId advances on retry.
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        val hasNewerCommittedSnapshot = currentSnapshotId > readSnapshotId || metadata.fetchOne(
            ctx,
            ctx.selectOne().from(snap).where(snap.SNAPSHOT_ID.gt(readSnapshotId)).limit(1),
        ) != null
        if (hasNewerCommittedSnapshot) {
            conflict(conflictMessage)
        }
        corrupt(corruptMessage)
    }
}
