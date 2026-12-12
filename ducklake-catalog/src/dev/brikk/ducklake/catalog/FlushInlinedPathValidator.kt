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
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL

/**
 * Validates path well-formedness, cross-role uniqueness (data files, attached delete files, and
 * existing-file delete replacements), and non-reuse of registered or deletion-queued paths for
 * `flushInlinedDataWithSnapshots`.
 *
 * All catalog probes use chunked `IN` predicates with `LIMIT 1` and bounded path previews so SQL
 * transfer stays bounded regardless of catalog size.
 */
internal object FlushInlinedPathValidator {
    private const val PREVIEW_LENGTH = 256

    private data class OutputPath(
        val rawPath: String,
        val pathIsRelative: Boolean,
    )

    private data class TablePathContext(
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

    fun validateInputPath(raw: String, role: String) {
        require(raw.isNotBlank()) {
            "flushInlinedDataWithSnapshots: $role path must not be blank"
        }
        require(raw.length <= DucklakeCleanupLimits.MAX_PATH_LENGTH) {
            "flushInlinedDataWithSnapshots: $role path exceeds maximum length ${DucklakeCleanupLimits.MAX_PATH_LENGTH}"
        }
        require('\u0000' !in raw) {
            "flushInlinedDataWithSnapshots: $role path must not contain NUL bytes"
        }
        require(!raw.endsWith("/")) {
            "flushInlinedDataWithSnapshots: $role path must name a file, not a directory: $raw"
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
            val normalized = normalizePath(output.rawPath)
            val seen = if (output.pathIsRelative) seenRelative else seenAbsolute
            require(seen.add(normalized)) {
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
        if (outputs.isEmpty()) {
            return
        }
        val pathCtx = loadTablePathContext(ctx, reads, tableId)
        validateResolvedOutputUniqueness(outputs, pathCtx)

        val candidateTableRelPaths = LinkedHashSet<String>()
        val candidateAbsPaths = LinkedHashSet<String>()
        val candidateRootRelPaths = LinkedHashSet<String>()
        for (output in outputs) {
            addCandidatePaths(output, pathCtx, candidateTableRelPaths, candidateAbsPaths, candidateRootRelPaths)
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
        rejectScheduledDeletionPaths(ctx, reads, candidateAbsPaths, candidateRootRelPaths)
    }

    private fun collectOutputs(
        files: List<FlushedInlinedFile>,
        existingFileDeletes: List<DucklakeDeleteFragment>,
    ): List<OutputPath> {
        val outputs = ArrayList<OutputPath>(files.size * 2 + existingFileDeletes.size)
        for (f in files) {
            outputs.add(OutputPath(f.fragment.path, f.fragment.pathIsRelative))
            f.deleteFragment?.let { del ->
                outputs.add(OutputPath(del.path, pathIsRelative = true))
            }
        }
        for (del in existingFileDeletes) {
            outputs.add(OutputPath(del.path, pathIsRelative = true))
        }
        return outputs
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
    ) {
        val raw = output.rawPath
        val norm = normalizePath(raw)
        if (output.pathIsRelative) {
            candidateTableRelPaths.add(raw)
            candidateTableRelPaths.add(norm)
            if (!norm.startsWith("..") && !norm.startsWith("/") && !norm.contains("://")) {
                candidateTableRelPaths.add("./$norm")
            }
            if (pathCtx.rawTableAbsDir != null) {
                candidateAbsPaths.add(joinPaths(pathCtx.rawTableAbsDir, raw))
                val normAbs = joinNormalized(pathCtx.rawTableAbsDir, raw)
                candidateAbsPaths.add(normAbs)
                stripDirectoryPrefix(normAbs, pathCtx.normDataRoot)?.let { candidateRootRelPaths.add(it) }
            }
            if (raw.startsWith("/") || raw.contains("://")) {
                candidateAbsPaths.add(raw)
                candidateAbsPaths.add(norm)
            }
            if (pathCtx.rawTableRelToRoot != null) {
                candidateRootRelPaths.add(joinPaths(pathCtx.rawTableRelToRoot, raw))
                candidateRootRelPaths.add(joinNormalized(pathCtx.rawTableRelToRoot, raw))
            } else if (pathCtx.normTableAbsDir != null && pathCtx.normTableAbsDir == pathCtx.normDataRoot) {
                candidateRootRelPaths.add(raw)
                candidateRootRelPaths.add(norm)
            }
        } else {
            candidateAbsPaths.add(raw)
            candidateAbsPaths.add(norm)
            stripDirectoryPrefix(norm, pathCtx.normTableAbsDir)?.let { rel ->
                candidateTableRelPaths.add(rel)
                if (!rel.startsWith("..")) {
                    candidateTableRelPaths.add("./$rel")
                }
            }
            stripDirectoryPrefix(raw, pathCtx.rawTableAbsDir)?.let { rel ->
                candidateTableRelPaths.add(rel)
            }
            stripDirectoryPrefix(norm, pathCtx.normDataRoot)?.let { rootRel ->
                candidateRootRelPaths.add(rootRel)
            }
        }
    }

    private fun rejectExistingTableFilePaths(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        table: org.jooq.Table<*>,
        tableIdField: Field<Long?>,
        pathField: Field<String?>,
        relativeField: Field<Boolean?>,
        tableLabel: String,
        candidateTableRelPaths: Set<String>,
        candidateAbsPaths: Set<String>,
    ) {
        val preview = DSL.substring(pathField, 1, PREVIEW_LENGTH).`as`("p")
        for (chunk in candidateTableRelPaths.chunked(PAGE_SIZE)) {
            val found = reads.metadata.fetch(
                ctx,
                ctx.select(preview)
                    .from(table)
                    .where(tableIdField.eq(tableId))
                    .and(relativeField.eq(true).or(relativeField.isNull))
                    .and(pathField.`in`(chunk))
                    .limit(1),
            ) { it.get(0, String::class.java) }.firstOrNull()
            if (found != null) {
                invalid(
                    "flushInlinedDataWithSnapshots: output path $found is already registered in $tableLabel",
                )
            }
        }
        for (chunk in candidateAbsPaths.chunked(PAGE_SIZE)) {
            val found = reads.metadata.fetch(
                ctx,
                ctx.select(preview)
                    .from(table)
                    .where(relativeField.eq(false))
                    .and(pathField.`in`(chunk))
                    .limit(1),
            ) { it.get(0, String::class.java) }.firstOrNull()
            if (found != null) {
                invalid(
                    "flushInlinedDataWithSnapshots: output path $found is already registered in $tableLabel",
                )
            }
        }
    }

    private fun rejectScheduledDeletionPaths(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        candidateAbsPaths: Set<String>,
        candidateRootRelPaths: Set<String>,
    ) {
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION.`as`("sched")
        val preview = DSL.substring(sched.PATH, 1, PREVIEW_LENGTH).`as`("p")
        for (chunk in candidateAbsPaths.chunked(PAGE_SIZE)) {
            val found = reads.metadata.fetch(
                ctx,
                ctx.select(preview)
                    .from(sched)
                    .where(sched.PATH_IS_RELATIVE.eq(false).or(sched.PATH_IS_RELATIVE.isNull))
                    .and(sched.PATH.`in`(chunk))
                    .limit(1),
            ) { it.get(0, String::class.java) }.firstOrNull()
            if (found != null) {
                invalid(
                    "flushInlinedDataWithSnapshots: output path $found is already scheduled for deletion " +
                        "in ducklake_files_scheduled_for_deletion",
                )
            }
        }
        for (chunk in candidateRootRelPaths.chunked(PAGE_SIZE)) {
            val found = reads.metadata.fetch(
                ctx,
                ctx.select(preview)
                    .from(sched)
                    .where(sched.PATH_IS_RELATIVE.eq(true))
                    .and(sched.PATH.`in`(chunk))
                    .limit(1),
            ) { it.get(0, String::class.java) }.firstOrNull()
            if (found != null) {
                invalid(
                    "flushInlinedDataWithSnapshots: output path $found is already scheduled for deletion " +
                        "in ducklake_files_scheduled_for_deletion",
                )
            }
        }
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
                .from(meta)
                .where(meta.KEY.eq("data_path"))
                .and(meta.SCOPE.isNull)
                .limit(2),
        ) { it.get(0, String::class.java) }.filterNotNull()
        if (dataRoots.size > 1) {
            corrupt("Duplicate global data_path rows in ducklake_metadata")
        }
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
            )
                .from(tab)
                .where(tab.TABLE_ID.eq(tableId))
                .orderBy(tab.BEGIN_SNAPSHOT.desc())
                .limit(1),
        ) { r ->
            Triple(
                r.get(0, Long::class.javaObjectType),
                r.get(1, String::class.java),
                r.get(2, Boolean::class.javaObjectType),
            )
        }.firstOrNull()

        if (tableRow == null) {
            return TablePathContext(
                normDataRoot = dataRoot?.let(::normalizePath),
                rawTableAbsDir = null,
                normTableAbsDir = null,
                rawTableRelToRoot = null,
                normTableRelToRoot = null,
            )
        }
        val (schemaId, tablePath, tablePathRel) = tableRow
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val schemaRow = schemaId?.let { sid ->
            reads.metadata.fetch(
                ctx,
                ctx.select(
                    DSL.substring(sch.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("p"),
                    sch.PATH_IS_RELATIVE,
                )
                    .from(sch)
                    .where(sch.SCHEMA_ID.eq(sid))
                    .orderBy(sch.BEGIN_SNAPSHOT.desc())
                    .limit(1),
            ) { r ->
                r.get(0, String::class.java) to r.get(1, Boolean::class.javaObjectType)
            }.firstOrNull()
        }
        val schemaPath = schemaRow?.first
        val schemaPathRel = schemaRow?.second

        val rawSchemaAbsDir = resolveScoped(schemaPath, schemaPathRel, dataRoot)
        val rawTableAbsDir = resolveScoped(tablePath, tablePathRel, rawSchemaAbsDir)
        val rawTableRelToRoot = computeRelativeToRoot(schemaPath, schemaPathRel, tablePath, tablePathRel)

        return TablePathContext(
            normDataRoot = dataRoot?.let(::normalizePath),
            rawTableAbsDir = rawTableAbsDir,
            normTableAbsDir = rawTableAbsDir?.let(::normalizePath),
            rawTableRelToRoot = rawTableRelToRoot,
            normTableRelToRoot = rawTableRelToRoot?.let(::normalizePath),
        )
    }

    private fun resolveScoped(path: String?, isRelative: Boolean?, parent: String?): String? {
        if (path.isNullOrBlank()) {
            return parent
        }
        return if (isRelative == true) {
            parent?.let { joinPaths(it, path) }
        } else {
            path
        }
    }

    private fun computeRelativeToRoot(
        schemaPath: String?,
        schemaRel: Boolean?,
        tablePath: String?,
        tableRel: Boolean?,
    ): String? {
        if (schemaPath?.isNotBlank() == true && schemaRel == false) {
            return null
        }
        if (tablePath?.isNotBlank() == true && tableRel == false) {
            return null
        }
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
        if (dir.isNullOrEmpty()) {
            return null
        }
        val prefix = if (dir.endsWith("/")) dir else "$dir/"
        if (!path.startsWith(prefix) || path.length == prefix.length) {
            return null
        }
        return path.substring(prefix.length)
    }

    internal fun joinPaths(parent: String, child: String): String =
        if (parent.endsWith("/")) "$parent$child" else "$parent/$child"

    internal fun joinNormalized(parent: String, child: String): String =
        normalizePath(joinPaths(parent, child))

    /**
     * Normalizes redundant slashes and `.` / `..` segments without altering case or URI
     * scheme/authority.
     */
    internal fun normalizePath(raw: String): String {
        val schemeIdx = raw.indexOf("://")
        val (prefix, body) = if (schemeIdx > 0) {
            val afterScheme = schemeIdx + 3
            val slashAfterAuthority = raw.indexOf('/', afterScheme)
            if (slashAfterAuthority < 0) {
                return raw.trimEnd('/')
            }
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
                ".." -> {
                    if (segments.isNotEmpty() && segments.last() != "..") {
                        segments.removeLast()
                    } else if (!isAbsolute) {
                        segments.addLast("..")
                    }
                }
                else -> segments.addLast(part)
            }
        }
        return prefix + segments.joinToString("/")
    }
}
