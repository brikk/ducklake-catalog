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

import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.PAGE_SIZE
import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.corrupt
import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.invalid
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_METADATA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Table
import org.jooq.impl.DSL

/**
 * Cumulative per-flush work budget guarding path-freshness validation against deep-path or
 * high-fanout predicate/query explosions. Every bound violation fails closed before any snapshot,
 * drain, or deletion-queue mutation.
 */
internal class FlushPathWorkBudget(
    private val maxQueries: Int = MAX_PATH_QUERIES,
    private val maxWorkUnits: Int = MAX_PATH_WORK_UNITS,
) {
    private var queriesUsed: Int = 0
    private var workUnitsUsed: Int = 0

    fun consumeQuery() {
        queriesUsed++
        if (queriesUsed > maxQueries) {
            invalid(
                "flushInlinedDataWithSnapshots: path validation work budget exceeded " +
                    "(more than $maxQueries catalog probes); cannot safely verify path freshness",
            )
        }
    }

    fun consumeWork(units: Int) {
        if (units <= 0) return
        workUnitsUsed += units
        if (workUnitsUsed > maxWorkUnits) {
            invalid(
                "flushInlinedDataWithSnapshots: path validation work budget exceeded " +
                    "(more than $maxWorkUnits candidate/predicate work units); cannot safely verify path freshness",
            )
        }
    }

    companion object {
        internal const val MAX_PATH_QUERIES = 512
        internal const val MAX_PATH_WORK_UNITS = 4_096
        internal const val MAX_SPLITS_PER_DIR = 64
    }
}

/**
 * Validates path well-formedness, cross-role uniqueness (data files, attached delete files, and
 * existing-file delete replacements), and non-reuse of registered or deletion-queued paths for
 * `flushInlinedDataWithSnapshots`.
 *
 * All catalog probes use bounded existence preflights, chunked `IN` predicates with `LIMIT 1`,
 * bounded non-canonical alias budgets, and a cumulative [FlushPathWorkBudget] so SQL and CPU work
 * stay bounded regardless of catalog size or path depth.
 */
internal object FlushInlinedPathValidator {
    internal const val PREVIEW_LENGTH = 256
    internal const val NON_CANONICAL_QUEUE_BUDGET = 64
    internal const val LEAF_ALIAS_CHUNK_SIZE = 32

    internal data class OutputPath(val rawPath: String, val pathIsRelative: Boolean)

    internal data class TablePathContext(
        val rawDataRoot: String?,
        val normDataRoot: String?,
        val rawTableAbsDir: String?,
        val normTableAbsDir: String?,
        val rawTableRelToRoot: String?,
        val normTableRelToRoot: String?,
    )

    private sealed interface CanonicalIdentity {
        data class Resolved(val path: String) : CanonicalIdentity
        data class Relative(val path: String) : CanonicalIdentity
    }

    fun validateInputPath(raw: String, pathIsRelative: Boolean, role: String) {
        require(raw.isNotBlank()) { "flushInlinedDataWithSnapshots: $role path must not be blank" }
        require(raw.length <= DucklakeCleanupLimits.MAX_PATH_LENGTH) {
            "flushInlinedDataWithSnapshots: $role path exceeds maximum length ${DucklakeCleanupLimits.MAX_PATH_LENGTH}"
        }
        require('\u0000' !in raw) { "flushInlinedDataWithSnapshots: $role path must not contain NUL bytes" }
        require(!raw.endsWith("/")) {
            "flushInlinedDataWithSnapshots: $role path must name a file, not a directory: $raw"
        }
        if (pathIsRelative) {
            require(splitAbsolutePrefix(raw).first.isEmpty()) {
                "flushInlinedDataWithSnapshots: relative $role path must not be absolute or a URI: $raw"
            }
            require(raw.split('/').none { it == ".." }) {
                "flushInlinedDataWithSnapshots: relative $role path must not contain '..' traversal: $raw"
            }
        }
        val normalized = normalizePath(raw)
        require(normalized.isNotEmpty() && normalized != "." && normalized != "..") {
            "flushInlinedDataWithSnapshots: $role path is invalid: $raw"
        }
    }

    fun validateDistinctInputPaths(
        files: List<FlushedInlinedFile>,
        existingFileDeletes: List<DucklakeDeleteFragment>,
    ) {
        val seenRelative = HashSet<String>(files.size * 2 + existingFileDeletes.size)
        val seenAbsolute = HashSet<String>()
        for (output in collectOutputs(files, existingFileDeletes)) {
            val seen = if (output.pathIsRelative) seenRelative else seenAbsolute
            require(seen.add(normalizePath(output.rawPath))) {
                "flushInlinedDataWithSnapshots: duplicate output file path ${output.rawPath}"
            }
        }
    }

    fun validateFreshPathsInTransaction(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        files: List<FlushedInlinedFile>,
        existingFileDeletes: List<DucklakeDeleteFragment>,
    ) {
        val outputs = collectOutputs(files, existingFileDeletes)
        if (outputs.isEmpty()) return
        val budget = FlushPathWorkBudget()
        val pathCtx = loadTablePathContext(ctx, reads, tableId)
        validateResolvedOutputUniqueness(outputs, pathCtx)

        val candidateTableRelPaths = LinkedHashSet<String>()
        val candidateAbsPaths = LinkedHashSet<String>()
        val candidateRootRelPaths = LinkedHashSet<String>()
        for (output in outputs) {
            addCandidatePaths(output, pathCtx, candidateTableRelPaths, candidateAbsPaths, candidateRootRelPaths)
        }

        rejectExistingTableFilePaths(
            ctx, reads, tableId, pathCtx.normTableAbsDir, DUCKLAKE_DATA_FILE, DUCKLAKE_DATA_FILE.TABLE_ID,
            DUCKLAKE_DATA_FILE.PATH, DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE,
            "ducklake_data_file", candidateTableRelPaths, candidateAbsPaths, budget,
        )
        rejectExistingTableFilePaths(
            ctx, reads, tableId, pathCtx.normTableAbsDir, DUCKLAKE_DELETE_FILE, DUCKLAKE_DELETE_FILE.TABLE_ID,
            DUCKLAKE_DELETE_FILE.PATH, DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE,
            "ducklake_delete_file", candidateTableRelPaths, candidateAbsPaths, budget,
        )
        FlushInlinedSiblingPathResolver.rejectSiblingTableRelativeCollisions(ctx, reads, tableId, outputs, pathCtx, budget)
        FlushInlinedSiblingPathResolver.rejectParentTraversalRelativeCollisions(
            ctx, reads, tableId, pathCtx, outputs, candidateAbsPaths, candidateRootRelPaths, budget,
        )
        rejectScheduledDeletionPaths(ctx, reads, candidateAbsPaths, candidateRootRelPaths, pathCtx.normDataRoot, budget)
    }

    private fun collectOutputs(
        files: List<FlushedInlinedFile>,
        existingFileDeletes: List<DucklakeDeleteFragment>,
    ): List<OutputPath> = buildList(files.size * 2 + existingFileDeletes.size) {
        for (f in files) {
            add(OutputPath(f.fragment.path, f.fragment.pathIsRelative))
            f.deleteFragment?.let { add(OutputPath(it.path, pathIsRelative = true)) }
        }
        for (del in existingFileDeletes) {
            add(OutputPath(del.path, pathIsRelative = true))
        }
    }

    private fun validateResolvedOutputUniqueness(outputs: List<OutputPath>, pathCtx: TablePathContext) {
        val seen = HashSet<CanonicalIdentity>(outputs.size)
        for (output in outputs) {
            val identity: CanonicalIdentity = if (output.pathIsRelative) {
                if (pathCtx.normTableAbsDir != null) {
                    CanonicalIdentity.Resolved(
                        localComparisonIdentity(joinNormalized(pathCtx.normTableAbsDir, output.rawPath)),
                    )
                } else {
                    CanonicalIdentity.Relative(normalizePath(output.rawPath))
                }
            } else {
                CanonicalIdentity.Resolved(localComparisonIdentity(output.rawPath))
            }
            if (!seen.add(identity)) {
                invalid(
                    "flushInlinedDataWithSnapshots: output file path ${output.rawPath} collides with " +
                        "another output in the same flush",
                )
            }
        }
    }

    private fun addCandidatePaths(
        output: OutputPath,
        pathCtx: TablePathContext,
        candidateTableRelPaths: MutableSet<String>,
        candidateAbsPaths: MutableSet<String>,
        candidateRootRelPaths: MutableSet<String>,
    ) {
        val raw = output.rawPath
        val norm = normalizePath(raw)
        val normDataRootId = pathCtx.normDataRoot?.let(::localComparisonIdentity)
        val normTableDirId = pathCtx.normTableAbsDir?.let(::localComparisonIdentity)
        if (output.pathIsRelative) {
            candidateTableRelPaths.add(raw)
            candidateTableRelPaths.add(norm)
            candidateTableRelPaths.add("./$norm")
            if (pathCtx.rawTableAbsDir != null) {
                candidateAbsPaths.add(joinPaths(pathCtx.rawTableAbsDir, raw))
                val normAbs = joinNormalized(pathCtx.rawTableAbsDir, raw)
                candidateAbsPaths.addAll(equivalentLocalPathVariants(normAbs))
                stripDirectoryPrefix(localComparisonIdentity(normAbs), normDataRootId)?.let {
                    candidateRootRelPaths.add(it)
                }
            }
            if (pathCtx.rawTableRelToRoot != null) {
                candidateRootRelPaths.add(joinPaths(pathCtx.rawTableRelToRoot, raw))
                candidateRootRelPaths.add(joinNormalized(pathCtx.rawTableRelToRoot, raw))
            } else if (normTableDirId != null && normTableDirId == normDataRootId) {
                candidateRootRelPaths.add(raw)
                candidateRootRelPaths.add(norm)
            }
            return
        }
        candidateAbsPaths.add(raw)
        candidateAbsPaths.addAll(equivalentLocalPathVariants(norm))
        val normId = localComparisonIdentity(norm)
        val tableRel = stripDirectoryPrefix(normId, normTableDirId)
        if (tableRel != null) {
            candidateTableRelPaths.add(tableRel)
            if (!tableRel.startsWith("..")) candidateTableRelPaths.add("./$tableRel")
        }
        stripDirectoryPrefix(raw, pathCtx.rawTableAbsDir)?.let { candidateTableRelPaths.add(it) }
        stripDirectoryPrefix(normId, normDataRootId)?.let { candidateRootRelPaths.add(it) }
    }

    private fun rejectExistingTableFilePaths(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        tableAbsDir: String?,
        table: Table<*>,
        tableIdField: Field<Long?>,
        pathField: Field<String?>,
        relativeField: Field<Boolean?>,
        tableLabel: String,
        candidateTableRelPaths: Set<String>,
        candidateAbsPaths: Set<String>,
        budget: FlushPathWorkBudget,
    ) {
        rejectFirstChunkMatch(
            ctx, reads, table, pathField,
            tableIdField.eq(tableId).and(relativeField.eq(true).or(relativeField.isNull)),
            candidateTableRelPaths, preflightMultiChunk = false, checkNonCanonicalAliases = true,
            aliasBaseDir = tableAbsDir, budget = budget,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in $tableLabel" }
        rejectFirstChunkMatch(
            ctx, reads, table, pathField,
            relativeField.eq(false),
            candidateAbsPaths, preflightMultiChunk = true, checkNonCanonicalAliases = true,
            aliasBaseDir = null, budget = budget,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in $tableLabel" }
    }

    internal fun canonicalDir(path: String): String {
        val norm = normalizePath(path)
        val (prefix, body) = splitAbsolutePrefix(norm)
        if (body.isEmpty()) {
            return when {
                prefix == "/" || prefix == "file:/" || prefix.endsWith(":///") -> prefix
                else -> prefix.trimEnd('/')
            }
        }
        return norm.trimEnd('/')
    }

    internal fun nonCanonicalPathCondition(pathField: Field<String?>): Condition {
        val schemeStripped = DSL.replace(pathField, DSL.inline("://"), DSL.inline("_"))
        return pathField.like("%/../%")
            .or(pathField.like("%/./%"))
            .or(pathField.like("./%"))
            .or(pathField.like("../%"))
            .or(pathField.like("%/."))
            .or(pathField.like("%/.."))
            .or(pathField.eq("."))
            .or(pathField.eq(".."))
            .or(schemeStripped.like("%//%"))
    }

    internal fun parentTraversalCondition(pathField: Field<String?>): Condition =
        pathField.like("../%", '!')
            .or(pathField.like("%/../%", '!'))
            .or(pathField.like("%/..", '!'))
            .or(pathField.eq(".."))

    /** Rewrites and deletes supply both raw and table-resolved paths. Queue paths are relative to the lake root. */
    fun rejectQueuedOutputs(ctx: DSLContext, reads: JdbcDucklakeReadContext, candidates: Set<String>) {
        if (candidates.isEmpty()) return
        val root = reads.globalMetadataValue("data_path", ctx)?.let(::canonicalDir)
        val rootId = root?.let(::localComparisonIdentity)
        val absolute = candidates.toMutableSet()
        val relative = linkedSetOf<String>()
        for (path in candidates) {
            val normalized = normalizePath(path)
            absolute.addAll(equivalentLocalPathVariants(normalized))
            stripDirectoryPrefix(localComparisonIdentity(normalized), rootId)?.let(relative::add)
            if (root == null) relative.add(normalized)
        }
        rejectScheduledDeletionPaths(ctx, reads, absolute, relative, root, FlushPathWorkBudget())
    }

    private fun rejectScheduledDeletionPaths(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        candidateAbsPaths: Set<String>,
        candidateRootRelPaths: Set<String>,
        normDataRoot: String?,
        budget: FlushPathWorkBudget,
    ) {
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION.`as`("sched")
        // One bounded preflight skips all queue probes when the deletion queue is empty.
        if (!hasRowMatching(ctx, reads, sched, DSL.trueCondition(), budget)) return
        rejectFirstChunkMatch(
            ctx, reads, sched, sched.PATH,
            sched.PATH_IS_RELATIVE.eq(false).or(sched.PATH_IS_RELATIVE.isNull),
            candidateAbsPaths, preflightMultiChunk = true, budget = budget,
        ) { found ->
            "Output path $found is already scheduled for deletion " +
                "in ducklake_files_scheduled_for_deletion"
        }
        rejectFirstChunkMatch(
            ctx, reads, sched, sched.PATH,
            sched.PATH_IS_RELATIVE.eq(true),
            candidateRootRelPaths, preflightMultiChunk = true, budget = budget,
        ) { found ->
            "Output path $found is already scheduled for deletion " +
                "in ducklake_files_scheduled_for_deletion"
        }
        rejectNonCanonicalScheduledAliases(ctx, reads, candidateAbsPaths, candidateRootRelPaths, normDataRoot, budget)
    }

    internal fun rejectFirstChunkMatch(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        table: Table<*>,
        pathField: Field<String?>,
        scopeCondition: Condition,
        candidates: Set<String>,
        preflightMultiChunk: Boolean,
        checkNonCanonicalAliases: Boolean = false,
        aliasBaseDir: String? = null,
        budget: FlushPathWorkBudget = FlushPathWorkBudget(),
        message: (String) -> String,
    ) {
        if (candidates.isEmpty()) return
        // On all-relative catalogs with multi-chunk batches, a single LIMIT 1 preflight avoids
        // repeating global scans for every chunk.
        if (preflightMultiChunk && candidates.size > PAGE_SIZE &&
            !hasRowMatching(ctx, reads, table, scopeCondition, budget)
        ) {
            return
        }
        val preview = DSL.substring(pathField, 1, PREVIEW_LENGTH).`as`("p")
        for (chunk in candidates.chunked(PAGE_SIZE)) {
            budget.consumeQuery()
            val found = reads.metadata.fetch(
                ctx,
                ctx.select(preview).from(table).where(scopeCondition).and(pathField.`in`(chunk)).limit(1),
            ) { it.get(0, String::class.java) }.firstOrNull()
            if (found != null) invalid(message(found))
        }
        if (checkNonCanonicalAliases) {
            rejectNonCanonicalTablePathAliases(
                ctx, reads, table, pathField, scopeCondition, candidates, aliasBaseDir, budget, message,
            )
        }
    }

    /**
     * Checks bounded non-canonical registered paths (e.g. `sub//out.parquet`, `sub/./out.parquet`,
     * `../b/out.parquet`) within [scopeCondition] by preflighting non-canonical rows, narrowing to
     * candidate leaf filenames, resolving against [aliasBaseDir] when known, and failing closed if
     * the bounded alias or work budget is exceeded.
     */
    private fun rejectNonCanonicalTablePathAliases(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        table: Table<*>,
        pathField: Field<String?>,
        scopeCondition: Condition,
        candidates: Set<String>,
        aliasBaseDir: String?,
        budget: FlushPathWorkBudget,
        message: (String) -> String,
    ) {
        val nonCanonical = nonCanonicalPathCondition(pathField)
        if (!hasRowMatching(ctx, reads, table, scopeCondition.and(nonCanonical), budget)) return
        val normCandidates = candidates.mapTo(HashSet(candidates.size)) {
            localComparisonIdentity(if (aliasBaseDir != null) joinNormalized(aliasBaseDir, it) else it)
        }
        val leaves = normCandidates.mapTo(LinkedHashSet()) { it.substringAfterLast('/') }
        val boundedPath = DSL.substring(pathField, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("p")
        for (leafChunk in leaves.chunked(LEAF_ALIAS_CHUNK_SIZE)) {
            budget.consumeWork(leafChunk.size + 2)
            budget.consumeQuery()
            var leafCond: Condition = pathField.like("%/.", '!').or(pathField.like("%/..", '!'))
            for (leaf in leafChunk) {
                leafCond = leafCond.or(pathField.like("%/${escapeLike(leaf, '!')}", '!'))
            }
            val rows = reads.metadata.fetch(
                ctx,
                ctx.select(boundedPath)
                    .from(table)
                    .where(scopeCondition)
                    .and(nonCanonical)
                    .and(leafCond)
                    .limit(NON_CANONICAL_QUEUE_BUDGET + 1),
            ) { it.get(0, String::class.java) }
            if (rows.size > NON_CANONICAL_QUEUE_BUDGET) {
                invalid(
                    "flushInlinedDataWithSnapshots: more than $NON_CANONICAL_QUEUE_BUDGET non-canonical " +
                        "registered paths match candidate outputs; cannot safely verify path freshness",
                )
            }
            budget.consumeWork(rows.size)
            for (registered in rows) {
                if (registered.length > DucklakeCleanupLimits.MAX_PATH_LENGTH) {
                    invalid(
                        "flushInlinedDataWithSnapshots: oversized non-canonical registered path; " +
                            "cannot safely verify path freshness",
                    )
                }
                val resolved = localComparisonIdentity(
                    if (aliasBaseDir != null) joinNormalized(aliasBaseDir, registered) else registered,
                )
                if (resolved in normCandidates) {
                    invalid(message(registered.take(PREVIEW_LENGTH)))
                }
            }
        }
    }

    internal fun escapeLike(value: String, escape: Char): String = buildString(value.length) {
        for (ch in value) {
            if (ch == escape || ch == '%' || ch == '_') append(escape)
            append(ch)
        }
    }

    /**
     * Checks bounded non-canonical deletion-queue entries (`sub/../out.parquet`, `/./`, or
     * non-scheme `//`) by normalizing up to [NON_CANONICAL_QUEUE_BUDGET] rows and comparing against
     * canonicalized output paths; fails closed if more non-canonical queued paths exist.
     */
    private fun rejectNonCanonicalScheduledAliases(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        candidateAbsPaths: Set<String>,
        candidateRootRelPaths: Set<String>,
        normDataRoot: String?,
        budget: FlushPathWorkBudget,
    ) {
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION.`as`("sched")
        val nonCanonical = nonCanonicalPathCondition(sched.PATH)
        val boundedPath = DSL.substring(sched.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("p")
        budget.consumeQuery()
        val rows = reads.metadata.fetch(
            ctx,
            ctx.select(boundedPath, sched.PATH_IS_RELATIVE)
                .from(sched).where(nonCanonical).limit(NON_CANONICAL_QUEUE_BUDGET + 1),
        ) { r -> r.get(0, String::class.java) to r.get(1, Boolean::class.javaObjectType) }
        if (rows.isEmpty()) return
        if (rows.size > NON_CANONICAL_QUEUE_BUDGET) {
            invalid(
                "flushInlinedDataWithSnapshots: ducklake_files_scheduled_for_deletion contains more than " +
                    "$NON_CANONICAL_QUEUE_BUDGET non-canonical paths; cannot safely verify path freshness",
            )
        }
        budget.consumeWork(rows.size)
        val normAbsCandidates = candidateAbsPaths.mapTo(HashSet(candidateAbsPaths.size)) { localComparisonIdentity(it) }
        val normRelCandidates = candidateRootRelPaths.mapTo(HashSet(candidateRootRelPaths.size)) { normalizePath(it) }
        for ((queuedPath, isRel) in rows) {
            if (queuedPath == null) continue
            if (queuedPath.length > DucklakeCleanupLimits.MAX_PATH_LENGTH) {
                invalid(
                    "flushInlinedDataWithSnapshots: oversized non-canonical path in " +
                        "ducklake_files_scheduled_for_deletion; cannot safely verify path freshness",
                )
            }
            val normalizedQueued = normalizePath(queuedPath)
            val collides = if (isRel == true) {
                if (normDataRoot != null) {
                    val resolvedAbs = joinNormalized(normDataRoot, queuedPath)
                    if (hasLeadingParentTraversal(resolvedAbs)) {
                        invalid(
                            "flushInlinedDataWithSnapshots: relative parent-traversal path " +
                                "${queuedPath.take(PREVIEW_LENGTH)} in ducklake_files_scheduled_for_deletion " +
                                "escapes non-absolute catalog data_path",
                        )
                    }
                    localComparisonIdentity(resolvedAbs) in normAbsCandidates || normalizedQueued in normRelCandidates
                } else {
                    if (hasLeadingParentTraversal(normalizedQueued)) {
                        invalid(
                            "flushInlinedDataWithSnapshots: relative parent-traversal path " +
                                "${queuedPath.take(PREVIEW_LENGTH)} in ducklake_files_scheduled_for_deletion " +
                                "cannot be resolved without catalog data_path",
                        )
                    }
                    normalizedQueued in normRelCandidates
                }
            } else {
                if (hasLeadingParentTraversal(normalizedQueued)) {
                    invalid(
                        "flushInlinedDataWithSnapshots: non-absolute parent-traversal path " +
                            "${queuedPath.take(PREVIEW_LENGTH)} in ducklake_files_scheduled_for_deletion " +
                            "cannot be resolved safely",
                    )
                }
                localComparisonIdentity(normalizedQueued) in normAbsCandidates
            }
            if (collides) {
                invalid(
                    "flushInlinedDataWithSnapshots: output path ${queuedPath.take(PREVIEW_LENGTH)} is already " +
                        "scheduled for deletion (aliased) in ducklake_files_scheduled_for_deletion",
                )
            }
        }
    }

    internal fun hasRowMatching(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        table: Table<*>,
        condition: Condition,
        budget: FlushPathWorkBudget = FlushPathWorkBudget(),
    ): Boolean {
        budget.consumeQuery()
        return reads.metadata.fetchOne(ctx, ctx.selectOne().from(table).where(condition).limit(1)) != null
    }

    private fun loadTablePathContext(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
    ): TablePathContext {
        val meta = DUCKLAKE_METADATA.`as`("meta")
        val dataRoots = reads.metadata.fetch(
            ctx,
            ctx.select(DSL.substring(meta.VALUE, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("v"))
                .from(meta).where(meta.KEY.eq("data_path")).and(meta.SCOPE.isNull).limit(2),
        ) { it.get(0, String::class.java) }.filterNotNull()
        if (dataRoots.size > 1) corrupt("Duplicate global data_path rows in ducklake_metadata")
        val dataRoot = dataRoots.singleOrNull()?.takeIf { it.isNotBlank() }
        if (dataRoot != null && dataRoot.length > DucklakeCleanupLimits.MAX_PATH_LENGTH) {
            corrupt("Catalog data_path exceeds ${DucklakeCleanupLimits.MAX_PATH_LENGTH} characters")
        }
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val tableRow = reads.metadata.fetch(
            ctx,
            ctx.select(
                tab.SCHEMA_ID,
                DSL.substring(tab.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("p"),
                tab.PATH_IS_RELATIVE,
            ).from(tab).where(tab.TABLE_ID.eq(tableId)).orderBy(tab.BEGIN_SNAPSHOT.desc()).limit(1),
        ) { r -> Triple(r.get(0, Long::class.javaObjectType), r.get(1, String::class.java), r.get(2, Boolean::class.javaObjectType)) }
            .firstOrNull()
        if (tableRow == null) {
            return TablePathContext(dataRoot, dataRoot?.let(::canonicalDir), null, null, null, null)
        }
        val (schemaId, tablePath, tablePathRel) = tableRow
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val schemaRow = schemaId?.let { sid ->
            reads.metadata.fetch(
                ctx,
                ctx.select(
                    DSL.substring(sch.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("p"),
                    sch.PATH_IS_RELATIVE,
                ).from(sch).where(sch.SCHEMA_ID.eq(sid)).orderBy(sch.BEGIN_SNAPSHOT.desc()).limit(1),
            ) { r -> r.get(0, String::class.java) to r.get(1, Boolean::class.javaObjectType) }.firstOrNull()
        }
        val rawSchemaAbsDir = resolveScoped(schemaRow?.first, schemaRow?.second, dataRoot)
        val rawTableAbsDir = resolveScoped(tablePath, tablePathRel, rawSchemaAbsDir)
        val rawTableRelToRoot = computeRelativeToRoot(schemaRow?.first, schemaRow?.second, tablePath, tablePathRel)
        return TablePathContext(
            rawDataRoot = dataRoot,
            normDataRoot = dataRoot?.let(::canonicalDir),
            rawTableAbsDir = rawTableAbsDir,
            normTableAbsDir = rawTableAbsDir?.let(::canonicalDir),
            rawTableRelToRoot = rawTableRelToRoot,
            normTableRelToRoot = rawTableRelToRoot?.let(::normalizePath),
        )
    }

    internal fun resolveScoped(path: String?, isRelative: Boolean?, parent: String?): String? = when {
        path.isNullOrBlank() -> parent
        isRelative == true -> parent?.let { joinPaths(it, path) }
        else -> path
    }

    internal fun computeRelativeToRoot(
        schemaPath: String?,
        schemaRel: Boolean?,
        tablePath: String?,
        tableRel: Boolean?,
    ): String? {
        if (schemaPath?.isNotBlank() == true && schemaRel == false) return null
        if (tablePath?.isNotBlank() == true && tableRel == false) return null
        val schemaPart = schemaPath?.takeIf { it.isNotBlank() }
        val tablePart = tablePath?.takeIf { it.isNotBlank() }
        return when {
            schemaPart != null && tablePart != null -> joinPaths(schemaPart, tablePart)
            schemaPart != null -> schemaPart
            tablePart != null -> tablePart
            else -> null
        }
    }

    internal fun stripDirectoryPrefix(path: String, dir: String?): String? {
        if (dir == null) return null
        if (dir.isEmpty()) return if (splitAbsolutePrefix(path).first.isEmpty() && path.isNotEmpty()) path else null
        val prefix = if (dir.endsWith("/")) dir else "$dir/"
        return if (path.startsWith(prefix) && path.length > prefix.length) path.substring(prefix.length) else null
    }

    internal fun joinPaths(parent: String, child: String): String = when {
        parent.isEmpty() -> child
        parent.endsWith("/") -> "$parent$child"
        else -> "$parent/$child"
    }

    internal fun joinNormalized(parent: String, child: String): String =
        normalizePath(joinPaths(parent, child))

    /**
     * Maps equivalent local filesystem path spellings (`/a/b`, `file:/a/b`, `file:///a/b`,
     * `file://localhost/a/b`) to a shared POSIX comparison identity (`/a/b`), leaving non-local
     * authorities (e.g. `file://otherhost/...`, `s3://...`) and relative paths intact.
     */
    internal fun localComparisonIdentity(raw: String): String {
        val norm = normalizePath(raw)
        return when {
            norm.startsWith("file:///") -> "/" + norm.substring(8)
            norm.equals("file://localhost", ignoreCase = true) -> "/"
            norm.startsWith("file://localhost/", ignoreCase = true) -> "/" + norm.substring(17)
            norm.startsWith("file:/") && !norm.startsWith("file://") -> "/" + norm.substring(6)
            else -> norm
        }
    }

    internal fun equivalentLocalPathVariants(raw: String): List<String> {
        val norm = normalizePath(raw)
        val posix = localComparisonIdentity(norm)
        if (!posix.startsWith("/")) return listOf(norm)
        val variants = linkedSetOf(posix, "file:$posix", "file://$posix", "file://localhost$posix")
        if (posix == "/") variants.add("file://localhost")
        variants.add(norm)
        return variants.toList()
    }

    internal fun hasLeadingParentTraversal(normalizedPath: String): Boolean =
        normalizedPath == ".." || normalizedPath.startsWith("../")

    internal fun splitAbsolutePrefix(raw: String): Pair<String, String> {
        val schemeIdx = raw.indexOf("://")
        return when {
            schemeIdx > 0 -> {
                val slashAfterAuthority = raw.indexOf('/', schemeIdx + 3)
                if (slashAfterAuthority < 0) raw.trimEnd('/') to ""
                else raw.substring(0, slashAfterAuthority + 1) to raw.substring(slashAfterAuthority + 1)
            }
            raw.startsWith("file:/") -> "file:/" to raw.substring(6)
            raw.startsWith("/") -> "/" to raw.substring(1)
            else -> "" to raw
        }
    }

    internal fun normalizePath(raw: String): String {
        val (prefix, body) = splitAbsolutePrefix(raw)
        if (prefix.isNotEmpty() && !prefix.endsWith("/") && body.isEmpty()) return prefix
        val segments = ArrayDeque<String>()
        val isAbsolute = prefix.isNotEmpty()
        for (part in body.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty() && segments.last() != "..") {
                    segments.removeLast()
                } else if (!isAbsolute) {
                    segments.addLast("..")
                }
                else -> segments.addLast(part)
            }
        }
        return prefix + segments.joinToString("/")
    }
}
