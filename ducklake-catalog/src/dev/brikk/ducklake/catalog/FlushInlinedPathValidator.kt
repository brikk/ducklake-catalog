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
 * Validates path well-formedness, cross-role uniqueness (data files, attached delete files, and
 * existing-file delete replacements), and non-reuse of registered or deletion-queued paths for
 * `flushInlinedDataWithSnapshots`.
 *
 * All catalog probes use bounded existence preflights and chunked `IN` predicates with `LIMIT 1`
 * (or a small bounded budget for non-canonical deletion-queue entries, failing closed if exceeded)
 * so SQL transfer stays bounded regardless of catalog size.
 */
internal object FlushInlinedPathValidator {
    private const val PREVIEW_LENGTH = 256
    private const val SIBLING_LOOKUP_LIMIT = 64
    private const val NON_CANONICAL_QUEUE_BUDGET = 64

    private data class OutputPath(val rawPath: String, val pathIsRelative: Boolean)

    private data class TablePathContext(
        val normDataRoot: String?,
        val rawTableAbsDir: String?,
        val normTableAbsDir: String?,
        val rawTableRelToRoot: String?,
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
            require(!raw.startsWith("/") && "://" !in raw) {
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
        val pathCtx = loadTablePathContext(ctx, reads, tableId)
        validateResolvedOutputUniqueness(outputs, pathCtx)

        val candidateTableRelPaths = LinkedHashSet<String>()
        val candidateAbsPaths = LinkedHashSet<String>()
        val candidateRootRelPaths = LinkedHashSet<String>()
        val absoluteUnderOtherTable = LinkedHashSet<String>()
        for (output in outputs) {
            addCandidatePaths(
                output, pathCtx, candidateTableRelPaths, candidateAbsPaths,
                candidateRootRelPaths, absoluteUnderOtherTable,
            )
        }

        rejectExistingTableFilePaths(
            ctx, reads, tableId, DUCKLAKE_DATA_FILE, DUCKLAKE_DATA_FILE.TABLE_ID,
            DUCKLAKE_DATA_FILE.PATH, DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE,
            "ducklake_data_file", candidateTableRelPaths, candidateAbsPaths,
        )
        rejectExistingTableFilePaths(
            ctx, reads, tableId, DUCKLAKE_DELETE_FILE, DUCKLAKE_DELETE_FILE.TABLE_ID,
            DUCKLAKE_DELETE_FILE.PATH, DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE,
            "ducklake_delete_file", candidateTableRelPaths, candidateAbsPaths,
        )
        if (absoluteUnderOtherTable.isNotEmpty()) {
            rejectSiblingTableRelativeCollisions(ctx, reads, tableId, absoluteUnderOtherTable)
        }
        rejectScheduledDeletionPaths(ctx, reads, candidateAbsPaths, candidateRootRelPaths)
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
                    CanonicalIdentity.Resolved(joinNormalized(pathCtx.normTableAbsDir, output.rawPath))
                } else {
                    CanonicalIdentity.Relative(normalizePath(output.rawPath))
                }
            } else {
                CanonicalIdentity.Resolved(normalizePath(output.rawPath))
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
        absoluteUnderOtherTable: MutableSet<String>,
    ) {
        val raw = output.rawPath
        val norm = normalizePath(raw)
        if (output.pathIsRelative) {
            candidateTableRelPaths.add(raw)
            candidateTableRelPaths.add(norm)
            candidateTableRelPaths.add("./$norm")
            if (pathCtx.rawTableAbsDir != null) {
                candidateAbsPaths.add(joinPaths(pathCtx.rawTableAbsDir, raw))
                val normAbs = joinNormalized(pathCtx.rawTableAbsDir, raw)
                candidateAbsPaths.add(normAbs)
                stripDirectoryPrefix(normAbs, pathCtx.normDataRoot)?.let { candidateRootRelPaths.add(it) }
            }
            if (pathCtx.rawTableRelToRoot != null) {
                candidateRootRelPaths.add(joinPaths(pathCtx.rawTableRelToRoot, raw))
                candidateRootRelPaths.add(joinNormalized(pathCtx.rawTableRelToRoot, raw))
            } else if (pathCtx.normTableAbsDir != null && pathCtx.normTableAbsDir == pathCtx.normDataRoot) {
                candidateRootRelPaths.add(raw)
                candidateRootRelPaths.add(norm)
            }
            return
        }
        candidateAbsPaths.add(raw)
        candidateAbsPaths.add(norm)
        val tableRel = stripDirectoryPrefix(norm, pathCtx.normTableAbsDir)
        if (tableRel != null) {
            candidateTableRelPaths.add(tableRel)
            if (!tableRel.startsWith("..")) candidateTableRelPaths.add("./$tableRel")
        }
        stripDirectoryPrefix(raw, pathCtx.rawTableAbsDir)?.let { candidateTableRelPaths.add(it) }
        val rootRel = stripDirectoryPrefix(norm, pathCtx.normDataRoot)
        if (rootRel != null) {
            candidateRootRelPaths.add(rootRel)
            if (tableRel == null) absoluteUnderOtherTable.add(rootRel)
        }
    }

    private fun rejectExistingTableFilePaths(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        table: Table<*>,
        tableIdField: Field<Long?>,
        pathField: Field<String?>,
        relativeField: Field<Boolean?>,
        tableLabel: String,
        candidateTableRelPaths: Set<String>,
        candidateAbsPaths: Set<String>,
    ) {
        rejectFirstChunkMatch(
            ctx, reads, table, pathField,
            tableIdField.eq(tableId).and(relativeField.eq(true).or(relativeField.isNull)),
            candidateTableRelPaths, preflightMultiChunk = false,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in $tableLabel" }
        rejectFirstChunkMatch(
            ctx, reads, table, pathField,
            relativeField.eq(false),
            candidateAbsPaths, preflightMultiChunk = true,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in $tableLabel" }
    }

    /**
     * Checks the common DuckLake `<data_path>/<schema.path>/<table.path>/<file>` (and empty-schema
     * `<data_path>/<table.path>/<file>`) layouts when an absolute output under the catalog root
     * points outside this table's directory, without scanning all tables globally.
     */
    private fun rejectSiblingTableRelativeCollisions(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        rootRelPaths: Set<String>,
    ) {
        val bySchemaTable = LinkedHashMap<Pair<String, String>, MutableSet<String>>()
        val byDirectTable = LinkedHashMap<String, MutableSet<String>>()
        for (rootRel in rootRelPaths) {
            val parts = rootRel.split('/')
            if (parts.size >= 3) {
                bySchemaTable.getOrPut(parts[0] to parts[1]) { LinkedHashSet() }
                    .add(parts.drop(2).joinToString("/"))
            }
            if (parts.size >= 2) {
                byDirectTable.getOrPut(parts[0]) { LinkedHashSet() }
                    .add(parts.drop(1).joinToString("/"))
            }
        }
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val tab = DUCKLAKE_TABLE.`as`("tab")
        for ((key, fileRels) in bySchemaTable) {
            val (schemaSeg, tableSeg) = key
            val schemaIds = reads.metadata.fetch(
                ctx,
                ctx.selectDistinct(sch.SCHEMA_ID).from(sch)
                    .where(sch.PATH.`in`(listOf(schemaSeg, "$schemaSeg/")))
                    .limit(SIBLING_LOOKUP_LIMIT),
            ) { it.get(0, Long::class.javaObjectType) }.filterNotNull()
            if (schemaIds.isEmpty()) continue
            val siblingIds = reads.metadata.fetch(
                ctx,
                ctx.selectDistinct(tab.TABLE_ID).from(tab)
                    .where(tab.SCHEMA_ID.`in`(schemaIds)).and(tab.TABLE_ID.ne(tableId))
                    .and(tab.PATH.`in`(listOf(tableSeg, "$tableSeg/")))
                    .limit(SIBLING_LOOKUP_LIMIT),
            ) { it.get(0, Long::class.javaObjectType) }.filterNotNull()
            if (siblingIds.isNotEmpty()) rejectRegisteredPathsForTables(ctx, reads, siblingIds, fileRels)
        }
        for ((tableSeg, fileRels) in byDirectTable) {
            val siblingIds = reads.metadata.fetch(
                ctx,
                ctx.selectDistinct(tab.TABLE_ID).from(tab)
                    .where(tab.TABLE_ID.ne(tableId))
                    .and(tab.PATH.`in`(listOf(tableSeg, "$tableSeg/")))
                    .limit(SIBLING_LOOKUP_LIMIT),
            ) { it.get(0, Long::class.javaObjectType) }.filterNotNull()
            if (siblingIds.isNotEmpty()) rejectRegisteredPathsForTables(ctx, reads, siblingIds, fileRels)
        }
    }

    private fun rejectRegisteredPathsForTables(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableIds: List<Long>,
        fileRels: Set<String>,
    ) {
        val candidates = LinkedHashSet<String>(fileRels.size * 2)
        for (rel in fileRels) {
            candidates.add(rel)
            candidates.add("./$rel")
        }
        rejectFirstChunkMatch(
            ctx, reads, DUCKLAKE_DATA_FILE, DUCKLAKE_DATA_FILE.PATH,
            DUCKLAKE_DATA_FILE.TABLE_ID.`in`(tableIds)
                .and(DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE.eq(true).or(DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE.isNull)),
            candidates, preflightMultiChunk = false,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in ducklake_data_file" }
        rejectFirstChunkMatch(
            ctx, reads, DUCKLAKE_DELETE_FILE, DUCKLAKE_DELETE_FILE.PATH,
            DUCKLAKE_DELETE_FILE.TABLE_ID.`in`(tableIds)
                .and(DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE.eq(true).or(DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE.isNull)),
            candidates, preflightMultiChunk = false,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in ducklake_delete_file" }
    }

    /** Rewrites and deletes supply both raw and table-resolved paths. Queue paths are relative to the lake root. */
    fun rejectQueuedOutputs(ctx: DSLContext, reads: JdbcDucklakeReadContext, candidates: Set<String>) {
        if (candidates.isEmpty()) return
        val root = reads.globalMetadataValue("data_path", ctx)?.let(::normalizePath)
        val absolute = candidates.toMutableSet()
        val relative = linkedSetOf<String>()
        for (path in candidates) {
            val normalized = normalizePath(path)
            absolute.add(normalized)
            stripDirectoryPrefix(normalized, root)?.let(relative::add)
            if (root == null) relative.add(normalized)
        }
        rejectScheduledDeletionPaths(ctx, reads, absolute, relative)
    }

    private fun rejectScheduledDeletionPaths(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        candidateAbsPaths: Set<String>,
        candidateRootRelPaths: Set<String>,
    ) {
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION.`as`("sched")
        // One bounded preflight skips all queue probes when the deletion queue is empty.
        if (!hasRowMatching(ctx, reads, sched, DSL.trueCondition())) return
        rejectFirstChunkMatch(
            ctx, reads, sched, sched.PATH,
            sched.PATH_IS_RELATIVE.eq(false).or(sched.PATH_IS_RELATIVE.isNull),
            candidateAbsPaths, preflightMultiChunk = true,
        ) { found ->
            "Output path $found is already scheduled for deletion " +
                "in ducklake_files_scheduled_for_deletion"
        }
        rejectFirstChunkMatch(
            ctx, reads, sched, sched.PATH,
            sched.PATH_IS_RELATIVE.eq(true),
            candidateRootRelPaths, preflightMultiChunk = true,
        ) { found ->
            "Output path $found is already scheduled for deletion " +
                "in ducklake_files_scheduled_for_deletion"
        }
        rejectNonCanonicalScheduledAliases(ctx, reads, candidateAbsPaths, candidateRootRelPaths)
    }

    private fun rejectFirstChunkMatch(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        table: Table<*>,
        pathField: Field<String?>,
        scopeCondition: Condition,
        candidates: Set<String>,
        preflightMultiChunk: Boolean,
        message: (String) -> String,
    ) {
        if (candidates.isEmpty()) return
        // On all-relative catalogs with multi-chunk batches, a single LIMIT 1 preflight avoids
        // repeating global scans for every chunk.
        if (preflightMultiChunk && candidates.size > PAGE_SIZE &&
            !hasRowMatching(ctx, reads, table, scopeCondition)
        ) {
            return
        }
        val preview = DSL.substring(pathField, 1, PREVIEW_LENGTH).`as`("p")
        for (chunk in candidates.chunked(PAGE_SIZE)) {
            val found = reads.metadata.fetch(
                ctx,
                ctx.select(preview).from(table).where(scopeCondition).and(pathField.`in`(chunk)).limit(1),
            ) { it.get(0, String::class.java) }.firstOrNull()
            if (found != null) invalid(message(found))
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
    ) {
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION.`as`("sched")
        val schemeStripped = DSL.replace(sched.PATH, DSL.inline("://"), DSL.inline("_"))
        val nonCanonical = sched.PATH.like("%/../%")
            .or(sched.PATH.like("%/./%"))
            .or(sched.PATH.like("./%"))
            .or(sched.PATH.like("../%"))
            .or(schemeStripped.like("%//%"))
        val boundedPath = DSL.substring(sched.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("p")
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
        val normAbsCandidates = candidateAbsPaths.mapTo(HashSet(candidateAbsPaths.size)) { normalizePath(it) }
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
            val collides = if (isRel == true) normalizedQueued in normRelCandidates else normalizedQueued in normAbsCandidates
            if (collides) {
                invalid(
                    "flushInlinedDataWithSnapshots: output path ${queuedPath.take(PREVIEW_LENGTH)} is already " +
                        "scheduled for deletion (aliased) in ducklake_files_scheduled_for_deletion",
                )
            }
        }
    }

    private fun hasRowMatching(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        table: Table<*>,
        condition: Condition,
    ): Boolean = reads.metadata.fetchOne(ctx, ctx.selectOne().from(table).where(condition).limit(1)) != null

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
            return TablePathContext(dataRoot?.let(::normalizePath), null, null, null)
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
            normDataRoot = dataRoot?.let(::normalizePath),
            rawTableAbsDir = rawTableAbsDir,
            normTableAbsDir = rawTableAbsDir?.let(::normalizePath),
            rawTableRelToRoot = rawTableRelToRoot,
        )
    }

    private fun resolveScoped(path: String?, isRelative: Boolean?, parent: String?): String? = when {
        path.isNullOrBlank() -> parent
        isRelative == true -> parent?.let { joinPaths(it, path) }
        else -> path
    }

    private fun computeRelativeToRoot(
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

    private fun stripDirectoryPrefix(path: String, dir: String?): String? {
        if (dir.isNullOrEmpty()) return null
        val prefix = if (dir.endsWith("/")) dir else "$dir/"
        return if (path.startsWith(prefix) && path.length > prefix.length) path.substring(prefix.length) else null
    }

    internal fun joinPaths(parent: String, child: String): String =
        if (parent.endsWith("/")) "$parent$child" else "$parent/$child"

    internal fun joinNormalized(parent: String, child: String): String =
        normalizePath(joinPaths(parent, child))

    internal fun normalizePath(raw: String): String {
        val schemeIdx = raw.indexOf("://")
        val (prefix, body) = if (schemeIdx > 0) {
            val slashAfterAuthority = raw.indexOf('/', schemeIdx + 3)
            if (slashAfterAuthority < 0) return raw.trimEnd('/')
            raw.substring(0, slashAfterAuthority + 1) to raw.substring(slashAfterAuthority + 1)
        } else if (raw.startsWith("/")) {
            "/" to raw.substring(1)
        } else {
            "" to raw
        }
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
