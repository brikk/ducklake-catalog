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
import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.invalid
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.OutputPath
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.PREVIEW_LENGTH
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.TablePathContext
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.canonicalDir
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.computeRelativeToRoot
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.hasRowMatching
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.joinNormalized
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.nonCanonicalPathCondition
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.normalizePath
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.rejectFirstChunkMatch
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.resolveScoped
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.stripDirectoryPrefix
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import dev.brikk.ducklake.catalog.schema.tables.DucklakeSchemaTable
import dev.brikk.ducklake.catalog.schema.tables.DucklakeTableTable
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL

/**
 * Bounded sibling-table path collision checks for [FlushInlinedPathValidator].
 *
 * Resolves other `table_id`s whose canonical directory matches any output's parent or ancestor
 * directory (including tables sharing the target table's canonical directory, such as dropped and
 * recreated tables or tables sharing an explicit location) so single-segment relative outputs
 * cannot collide with another table's registered relative data or delete files, while preserving
 * valid table-local outputs in distinct canonical directories.
 */
internal object FlushInlinedSiblingPathResolver {
    private const val SIBLING_LOOKUP_LIMIT = 64

    private data class SiblingTablePathRow(
        val tableId: Long?,
        val tablePath: String?,
        val tablePathRel: Boolean?,
        val schemaPath: String?,
        val schemaPathRel: Boolean?,
    )

    fun rejectSiblingTableRelativeCollisions(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        outputs: List<OutputPath>,
        pathCtx: TablePathContext,
    ) {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        if (!hasRowMatching(ctx, reads, tab, tab.TABLE_ID.ne(tableId))) return

        val underRootDirs = LinkedHashMap<String, MutableSet<String>>()
        val externalDirs = LinkedHashMap<String, MutableSet<String>>()
        val fileRelsByRelDir = LinkedHashMap<String, MutableSet<String>>()
        collectDirectoryCandidates(outputs, pathCtx, underRootDirs, externalDirs, fileRelsByRelDir)
        if (underRootDirs.isEmpty() && externalDirs.isEmpty() && fileRelsByRelDir.isEmpty()) return

        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        for ((targetDir, fileRels) in underRootDirs) {
            val dirCond = canonicalAbsDirCondition(tab, sch, targetDir, pathCtx.normDataRoot)
            val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, dirCond, targetDir)
            val siblingIds = matchingSiblingIds(rows) { resolveTableCanonicalDir(it, pathCtx.rawDataRoot) == targetDir }
            if (siblingIds.isNotEmpty()) {
                rejectRegisteredPathsForTables(ctx, reads, siblingIds, fileRels)
            }
        }
        rejectExternalDirSiblingCollisions(ctx, reads, tab, sch, tableId, pathCtx.rawDataRoot, externalDirs)
        for ((targetRelDir, fileRels) in fileRelsByRelDir) {
            val dirCond = canonicalRelDirCondition(tab, sch, targetRelDir)
            val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, dirCond, targetRelDir.ifEmpty { "<root>" })
            val siblingIds = matchingSiblingIds(rows) { resolveTableCanonicalRelDir(it) == targetRelDir }
            if (siblingIds.isNotEmpty()) {
                rejectRegisteredPathsForTables(ctx, reads, siblingIds, fileRels)
            }
        }
        val allAbsDirs = LinkedHashMap<String, Set<String>>(underRootDirs.size + externalDirs.size)
        allAbsDirs.putAll(underRootDirs)
        allAbsDirs.putAll(externalDirs)
        rejectNonCanonicalSiblingTableCollisions(ctx, reads, tab, sch, tableId, pathCtx, allAbsDirs, fileRelsByRelDir)
    }

    private fun collectDirectoryCandidates(
        outputs: List<OutputPath>,
        pathCtx: TablePathContext,
        underRootDirs: MutableMap<String, MutableSet<String>>,
        externalDirs: MutableMap<String, MutableSet<String>>,
        fileRelsByRelDir: MutableMap<String, MutableSet<String>>,
    ) {
        for (output in outputs) {
            val tableDir = pathCtx.normTableAbsDir
            when {
                !output.pathIsRelative ->
                    addDirectoryCandidates(normalizePath(output.rawPath), pathCtx.normDataRoot, underRootDirs, externalDirs)
                tableDir == null -> {
                    val baseRel = pathCtx.normTableRelToRoot.orEmpty()
                    val combined = if (baseRel.isEmpty()) normalizePath(output.rawPath) else joinNormalized(baseRel, output.rawPath)
                    addRelativeDirectoryCandidates(combined, fileRelsByRelDir)
                }
                else -> {
                    val resolved = joinNormalized(tableDir, output.rawPath)
                    addDirectoryCandidates(resolved, pathCtx.normDataRoot, underRootDirs, externalDirs)
                    if (output.rawPath != normalizePath(output.rawPath)) {
                        val bucket = if (isUnderOrEqualRoot(tableDir, pathCtx.normDataRoot)) underRootDirs else externalDirs
                        bucket.getOrPut(tableDir) { LinkedHashSet() }.add(output.rawPath)
                    }
                }
            }
        }
    }

    private fun rejectExternalDirSiblingCollisions(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        tableId: Long,
        rawDataRoot: String?,
        externalDirs: Map<String, Set<String>>,
    ) {
        if (externalDirs.isEmpty()) return
        val absTab = tab.PATH_IS_RELATIVE.eq(false).or(tab.PATH_IS_RELATIVE.isNull)
        val absSch = sch.PATH_IS_RELATIVE.eq(false).or(sch.PATH_IS_RELATIVE.isNull)
        val blankTab = tab.PATH.isNull.or(tab.PATH.eq(""))
        val allVariants = LinkedHashSet<String>(externalDirs.size * 2)
        for (dir in externalDirs.keys) {
            allVariants.addAll(dirVariants(dir))
        }

        val matchedByDir = LinkedHashMap<String, MutableSet<Long>>()
        for (chunk in allVariants.chunked(PAGE_SIZE)) {
            val cond = absTab.and(tab.PATH.`in`(chunk))
                .or(blankTab.and(absSch).and(sch.PATH.`in`(chunk)))
            val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, cond, "external ancestor directories")
            collectResolvedDirMatches(rows, rawDataRoot, externalDirs.keys, matchedByDir)
        }

        val externalSchemaDirs = LinkedHashMap<Long, String>()
        for (chunk in allVariants.chunked(PAGE_SIZE)) {
            val schRows = reads.metadata.fetch(
                ctx,
                ctx.selectDistinct(
                    sch.SCHEMA_ID,
                    DSL.substring(sch.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("sp"),
                )
                    .from(sch)
                    .where(absSch)
                    .and(sch.PATH.`in`(chunk))
                    .limit(SIBLING_LOOKUP_LIMIT + 1),
            ) { r -> r.get(0, Long::class.javaObjectType) to r.get(1, String::class.java) }
            if (schRows.size > SIBLING_LOOKUP_LIMIT) {
                invalid(
                    "flushInlinedDataWithSnapshots: more than $SIBLING_LOOKUP_LIMIT external schemas match " +
                        "ancestor directories; cannot safely verify path freshness",
                )
            }
            for ((sid, sp) in schRows) {
                if (sid == null || sp.isNullOrBlank()) continue
                if (sp.length > DucklakeCleanupLimits.MAX_PATH_LENGTH) {
                    invalid(
                        "flushInlinedDataWithSnapshots: oversized path in ducklake_schema; " +
                            "cannot safely verify path freshness",
                    )
                }
                externalSchemaDirs[sid] = canonicalDir(sp)
            }
        }
        if (externalSchemaDirs.isNotEmpty()) {
            val relTabVariants = LinkedHashSet<String>()
            for (schDir in externalSchemaDirs.values) {
                for (targetDir in externalDirs.keys) {
                    stripDirectoryPrefix(targetDir, schDir)?.let { relSeg ->
                        relTabVariants.addAll(dirVariants(relSeg))
                    }
                }
            }
            for (chunk in relTabVariants.chunked(PAGE_SIZE)) {
                val cond = tab.SCHEMA_ID.`in`(externalSchemaDirs.keys)
                    .and(tab.PATH_IS_RELATIVE.eq(true))
                    .and(tab.PATH.`in`(chunk))
                val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, cond, "external schema sibling tables")
                collectResolvedDirMatches(rows, rawDataRoot, externalDirs.keys, matchedByDir)
            }
        }
        for ((dir, siblingIds) in matchedByDir) {
            rejectRegisteredPathsForTables(ctx, reads, siblingIds.toList(), externalDirs.getValue(dir))
        }
    }

    private fun collectResolvedDirMatches(
        rows: List<SiblingTablePathRow>,
        rawDataRoot: String?,
        targetDirs: Set<String>,
        matchedByDir: MutableMap<String, MutableSet<Long>>,
    ) {
        for (row in rows) {
            val tid = row.tableId ?: continue
            validateBoundedSiblingRow(row)
            val resolved = resolveTableCanonicalDir(row, rawDataRoot)
            if (resolved != null && resolved in targetDirs) {
                matchedByDir.getOrPut(resolved) { LinkedHashSet() }.add(tid)
            }
        }
    }

    private fun matchingSiblingIds(
        rows: List<SiblingTablePathRow>,
        matches: (SiblingTablePathRow) -> Boolean,
    ): List<Long> {
        val siblingIds = LinkedHashSet<Long>()
        for (row in rows) {
            val tid = row.tableId ?: continue
            validateBoundedSiblingRow(row)
            if (matches(row)) {
                siblingIds.add(tid)
            }
        }
        return siblingIds.toList()
    }

    private fun fetchSiblingTableRows(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        tableId: Long,
        condition: Condition,
        label: String,
    ): List<SiblingTablePathRow> {
        val rows = reads.metadata.fetch(
            ctx,
            ctx.selectDistinct(
                tab.TABLE_ID,
                DSL.substring(tab.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("tp"),
                tab.PATH_IS_RELATIVE,
                DSL.substring(sch.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("sp"),
                sch.PATH_IS_RELATIVE,
            )
                .from(tab)
                .leftJoin(sch).on(sch.SCHEMA_ID.eq(tab.SCHEMA_ID))
                .where(tab.TABLE_ID.ne(tableId))
                .and(condition)
                .limit(SIBLING_LOOKUP_LIMIT + 1),
        ) { r ->
            SiblingTablePathRow(
                tableId = r.get(0, Long::class.javaObjectType),
                tablePath = r.get(1, String::class.java),
                tablePathRel = r.get(2, Boolean::class.javaObjectType),
                schemaPath = r.get(3, String::class.java),
                schemaPathRel = r.get(4, Boolean::class.javaObjectType),
            )
        }
        if (rows.size > SIBLING_LOOKUP_LIMIT) {
            invalid(
                "flushInlinedDataWithSnapshots: more than $SIBLING_LOOKUP_LIMIT sibling table metadata rows " +
                    "match ${label.take(PREVIEW_LENGTH)}; cannot safely verify path freshness",
            )
        }
        return rows
    }

    private fun rejectNonCanonicalSiblingTableCollisions(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        tableId: Long,
        pathCtx: TablePathContext,
        fileRelsByAbsDir: Map<String, Set<String>>,
        fileRelsByRelDir: Map<String, Set<String>>,
    ) {
        val nonCanonical = nonCanonicalPathCondition(tab.PATH).or(nonCanonicalPathCondition(sch.PATH))
        val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, nonCanonical, "non-canonical table/schema paths")
        if (rows.isEmpty()) return
        val matchedByDir = LinkedHashMap<Pair<Boolean, String>, MutableSet<Long>>()
        for (row in rows) {
            val tid = row.tableId ?: continue
            validateBoundedSiblingRow(row)
            val absDir = resolveTableCanonicalDir(row, pathCtx.rawDataRoot)
            if (absDir != null && absDir in fileRelsByAbsDir) {
                matchedByDir.getOrPut(true to absDir) { LinkedHashSet() }.add(tid)
            }
            if (fileRelsByRelDir.isNotEmpty()) {
                val relDir = resolveTableCanonicalRelDir(row)
                if (relDir != null && relDir in fileRelsByRelDir) {
                    matchedByDir.getOrPut(false to relDir) { LinkedHashSet() }.add(tid)
                }
            }
        }
        for ((key, siblingIds) in matchedByDir) {
            val (isAbs, dir) = key
            val fileRels = if (isAbs) fileRelsByAbsDir.getValue(dir) else fileRelsByRelDir.getValue(dir)
            rejectRegisteredPathsForTables(ctx, reads, siblingIds.toList(), fileRels)
        }
    }

    private fun canonicalAbsDirCondition(
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        targetDir: String,
        normDataRoot: String?,
    ): Condition {
        val absTab = tab.PATH_IS_RELATIVE.eq(false).or(tab.PATH_IS_RELATIVE.isNull)
        val absSch = sch.PATH_IS_RELATIVE.eq(false).or(sch.PATH_IS_RELATIVE.isNull)
        val blankTab = tab.PATH.isNull.or(tab.PATH.eq(""))
        val blankSch = sch.PATH.isNull.or(sch.PATH.eq(""))
        val targetVariants = dirVariants(targetDir)

        var cond: Condition = absTab.and(tab.PATH.`in`(targetVariants))
        cond = cond.or(blankTab.and(absSch).and(sch.PATH.`in`(targetVariants)))

        val dirRel = when {
            normDataRoot == null -> null
            targetDir == normDataRoot -> ""
            else -> stripDirectoryPrefix(targetDir, normDataRoot)
        }
        if (dirRel != null) {
            if (dirRel.isEmpty()) {
                cond = cond.or(blankTab.and(blankSch))
            } else {
                cond = cond.or(blankTab.and(sch.PATH_IS_RELATIVE.eq(true)).and(sch.PATH.`in`(dirVariants(dirRel))))
                val segs = dirRel.split('/')
                for (k in 0 until segs.size) {
                    val tableSeg = segs.subList(k, segs.size).joinToString("/")
                    val schemaSeg = segs.subList(0, k).joinToString("/")
                    val absSchemaDir = if (schemaSeg.isEmpty()) normDataRoot!! else joinNormalized(normDataRoot!!, schemaSeg)
                    val relSchemaMatch = if (schemaSeg.isEmpty()) {
                        blankSch
                    } else {
                        sch.PATH_IS_RELATIVE.eq(true).and(sch.PATH.`in`(dirVariants(schemaSeg)))
                    }
                    val absSchemaMatch = absSch.and(sch.PATH.`in`(dirVariants(absSchemaDir)))
                    cond = cond.or(
                        tab.PATH_IS_RELATIVE.eq(true)
                            .and(tab.PATH.`in`(dirVariants(tableSeg)))
                            .and(relSchemaMatch.or(absSchemaMatch)),
                    )
                }
            }
        } else {
            val split = splitAbsPath(targetDir)
            if (split != null) {
                val (prefix, segs) = split
                for (k in 0 until segs.size) {
                    val absSchemaDir = canonicalDir(if (k == 0) prefix else prefix + segs.subList(0, k).joinToString("/"))
                    val tableSeg = segs.subList(k, segs.size).joinToString("/")
                    cond = cond.or(
                        tab.PATH_IS_RELATIVE.eq(true)
                            .and(tab.PATH.`in`(dirVariants(tableSeg)))
                            .and(absSch)
                            .and(sch.PATH.`in`(dirVariants(absSchemaDir))),
                    )
                }
            }
        }
        return cond
    }

    private fun canonicalRelDirCondition(
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        targetRelDir: String,
    ): Condition {
        val blankTab = tab.PATH.isNull.or(tab.PATH.eq(""))
        val blankSch = sch.PATH.isNull.or(sch.PATH.eq(""))
        if (targetRelDir.isEmpty()) {
            return blankTab.and(blankSch)
        }
        var cond: Condition = blankTab.and(sch.PATH_IS_RELATIVE.eq(true)).and(sch.PATH.`in`(dirVariants(targetRelDir)))
        val segs = targetRelDir.split('/')
        for (k in 0 until segs.size) {
            val tableSeg = segs.subList(k, segs.size).joinToString("/")
            val schemaSeg = segs.subList(0, k).joinToString("/")
            val schemaMatch = if (schemaSeg.isEmpty()) {
                blankSch
            } else {
                sch.PATH_IS_RELATIVE.eq(true).and(sch.PATH.`in`(dirVariants(schemaSeg)))
            }
            cond = cond.or(
                tab.PATH_IS_RELATIVE.eq(true)
                    .and(tab.PATH.`in`(dirVariants(tableSeg)))
                    .and(schemaMatch),
            )
        }
        return cond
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
            candidates, preflightMultiChunk = false, checkNonCanonicalAliases = true,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in ducklake_data_file" }
        rejectFirstChunkMatch(
            ctx, reads, DUCKLAKE_DELETE_FILE, DUCKLAKE_DELETE_FILE.PATH,
            DUCKLAKE_DELETE_FILE.TABLE_ID.`in`(tableIds)
                .and(DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE.eq(true).or(DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE.isNull)),
            candidates, preflightMultiChunk = false, checkNonCanonicalAliases = true,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in ducklake_delete_file" }
    }

    private fun validateBoundedSiblingRow(row: SiblingTablePathRow) {
        if ((row.tablePath?.length ?: 0) > DucklakeCleanupLimits.MAX_PATH_LENGTH ||
            (row.schemaPath?.length ?: 0) > DucklakeCleanupLimits.MAX_PATH_LENGTH
        ) {
            invalid(
                "flushInlinedDataWithSnapshots: oversized path in ducklake_table/ducklake_schema; " +
                    "cannot safely verify path freshness",
            )
        }
    }

    private fun resolveTableCanonicalDir(row: SiblingTablePathRow, rawDataRoot: String?): String? {
        val schemaDir = resolveScoped(row.schemaPath, row.schemaPathRel, rawDataRoot)
        return resolveScoped(row.tablePath, row.tablePathRel, schemaDir)?.let(::canonicalDir)
    }

    private fun resolveTableCanonicalRelDir(row: SiblingTablePathRow): String? {
        if (row.schemaPath?.isNotBlank() == true && row.schemaPathRel != true) return null
        if (row.tablePath?.isNotBlank() == true && row.tablePathRel != true) return null
        return computeRelativeToRoot(row.schemaPath, row.schemaPathRel, row.tablePath, row.tablePathRel)
            ?.let(::normalizePath)
            .orEmpty()
    }

    private fun addDirectoryCandidates(
        resolvedPath: String,
        normDataRoot: String?,
        underRootDirs: MutableMap<String, MutableSet<String>>,
        externalDirs: MutableMap<String, MutableSet<String>>,
    ) {
        val split = splitAbsPath(resolvedPath) ?: return
        val (prefix, segs) = split
        if (segs.isEmpty()) return
        for (idx in (segs.size - 1) downTo 0) {
            val dir = canonicalDir(if (idx == 0) prefix else prefix + segs.subList(0, idx).joinToString("/"))
            val rel = segs.subList(idx, segs.size).joinToString("/")
            val bucket = if (isUnderOrEqualRoot(dir, normDataRoot)) underRootDirs else externalDirs
            bucket.getOrPut(dir) { LinkedHashSet() }.add(rel)
        }
    }

    private fun isUnderOrEqualRoot(dir: String, normDataRoot: String?): Boolean =
        normDataRoot != null && (dir == normDataRoot || stripDirectoryPrefix(dir, normDataRoot) != null)

    private fun addRelativeDirectoryCandidates(
        combinedRelPath: String,
        target: MutableMap<String, MutableSet<String>>,
    ) {
        val segs = combinedRelPath.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return
        for (idx in (segs.size - 1) downTo 0) {
            val dir = segs.subList(0, idx).joinToString("/")
            val rel = segs.subList(idx, segs.size).joinToString("/")
            target.getOrPut(dir) { LinkedHashSet() }.add(rel)
        }
    }

    private fun dirVariants(dir: String): List<String> {
        val trimmed = dir.trimEnd('/')
        return if (trimmed.isEmpty()) listOf("/") else listOf(trimmed, "$trimmed/")
    }

    private fun splitAbsPath(path: String): Pair<String, List<String>>? {
        val schemeIdx = path.indexOf("://")
        val (prefix, body) = when {
            schemeIdx > 0 -> {
                val slashAfterAuthority = path.indexOf('/', schemeIdx + 3)
                if (slashAfterAuthority < 0) return null
                path.substring(0, slashAfterAuthority + 1) to path.substring(slashAfterAuthority + 1)
            }
            path.startsWith("/") -> "/" to path.substring(1)
            else -> return null
        }
        return prefix to body.split('/').filter { it.isNotEmpty() }
    }
}
