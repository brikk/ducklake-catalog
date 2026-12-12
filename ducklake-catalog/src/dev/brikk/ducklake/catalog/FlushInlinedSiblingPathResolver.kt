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
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.LEAF_ALIAS_CHUNK_SIZE
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.OutputPath
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.PREVIEW_LENGTH
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.TablePathContext
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.hasRowMatching
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.rejectFirstChunkMatch
import dev.brikk.ducklake.catalog.FlushPathIdentity.absDirTargetCondition
import dev.brikk.ducklake.catalog.FlushPathIdentity.canonicalDir
import dev.brikk.ducklake.catalog.FlushPathIdentity.computeRelativeToRoot
import dev.brikk.ducklake.catalog.FlushPathIdentity.dirTargetSuffixCondition
import dev.brikk.ducklake.catalog.FlushPathIdentity.extractCandidateDirTargets
import dev.brikk.ducklake.catalog.FlushPathIdentity.joinNormalized
import dev.brikk.ducklake.catalog.FlushPathIdentity.localComparisonIdentity
import dev.brikk.ducklake.catalog.FlushPathIdentity.mixedCaseFileUriExactCondition
import dev.brikk.ducklake.catalog.FlushPathIdentity.nonCanonicalPathCondition
import dev.brikk.ducklake.catalog.FlushPathIdentity.normalizePath
import dev.brikk.ducklake.catalog.FlushPathIdentity.parentTraversalCondition
import dev.brikk.ducklake.catalog.FlushPathIdentity.resolveScoped
import dev.brikk.ducklake.catalog.FlushPathIdentity.splitAbsolutePrefix
import dev.brikk.ducklake.catalog.FlushPathIdentity.stripDirectoryPrefix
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
 * Every catalog probe and candidate/predicate expansion charges the flush's cumulative
 * [FlushPathWorkBudget] and fails closed before any snapshot, drain, or queue mutation if exceeded.
 */
internal object FlushInlinedSiblingPathResolver {
    private const val SIBLING_LOOKUP_LIMIT = 64

    internal data class SiblingTablePathRow(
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
        budget: FlushPathWorkBudget,
    ) {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        if (!hasRowMatching(ctx, reads, tab, tab.TABLE_ID.ne(tableId), budget)) return

        val underRootDirs = LinkedHashMap<String, MutableSet<String>>()
        val externalDirs = LinkedHashMap<String, MutableSet<String>>()
        val fileRelsByRelDir = LinkedHashMap<String, MutableSet<String>>()
        collectDirectoryCandidates(outputs, pathCtx, underRootDirs, externalDirs, fileRelsByRelDir, budget)
        if (underRootDirs.isEmpty() && externalDirs.isEmpty() && fileRelsByRelDir.isEmpty()) return

        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val normDataRootId = pathCtx.normDataRoot?.let(::localComparisonIdentity)
        for ((targetDir, fileRels) in underRootDirs) {
            val dirCond = canonicalAbsDirCondition(tab, sch, targetDir, normDataRootId, budget)
            val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, dirCond, targetDir, budget)
            val siblingIds = matchingSiblingIds(rows) { resolveTableCanonicalDir(it, pathCtx.rawDataRoot) == targetDir }
            if (siblingIds.isNotEmpty()) {
                rejectRegisteredPathsForTables(ctx, reads, siblingIds, fileRels, targetDir, budget)
            }
        }
        val allAbsDirs = LinkedHashMap<String, Set<String>>(underRootDirs.size + externalDirs.size)
        allAbsDirs.putAll(underRootDirs)
        allAbsDirs.putAll(externalDirs)
        rejectExternalDirSiblingCollisions(ctx, reads, tab, sch, tableId, pathCtx.rawDataRoot, externalDirs, allAbsDirs, budget)
        rejectMixedCaseFileUriSiblingCollisions(ctx, reads, tab, sch, tableId, pathCtx.rawDataRoot, allAbsDirs, budget)
        for ((targetRelDir, fileRels) in fileRelsByRelDir) {
            val dirCond = canonicalRelDirCondition(tab, sch, targetRelDir, budget)
            val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, dirCond, targetRelDir.ifEmpty { "<root>" }, budget)
            val siblingIds = matchingSiblingIds(rows) { resolveTableCanonicalRelDir(it) == targetRelDir }
            if (siblingIds.isNotEmpty()) {
                rejectRegisteredPathsForTables(ctx, reads, siblingIds, fileRels, null, budget)
            }
        }
        rejectNonCanonicalSiblingTableCollisions(ctx, reads, tab, sch, tableId, pathCtx, allAbsDirs, fileRelsByRelDir, budget)
    }

    private fun collectDirectoryCandidates(
        outputs: List<OutputPath>,
        pathCtx: TablePathContext,
        underRootDirs: MutableMap<String, MutableSet<String>>,
        externalDirs: MutableMap<String, MutableSet<String>>,
        fileRelsByRelDir: MutableMap<String, MutableSet<String>>,
        budget: FlushPathWorkBudget,
    ) {
        val normDataRootId = pathCtx.normDataRoot?.let(::localComparisonIdentity)
        val tableDirId = pathCtx.normTableAbsDir?.let(::localComparisonIdentity)
        for (output in outputs) {
            when {
                !output.pathIsRelative ->
                    addDirectoryCandidates(localComparisonIdentity(output.rawPath), normDataRootId, underRootDirs, externalDirs, budget)
                tableDirId == null -> {
                    val baseRel = pathCtx.normTableRelToRoot.orEmpty()
                    val combined = if (baseRel.isEmpty()) normalizePath(output.rawPath) else joinNormalized(baseRel, output.rawPath)
                    addRelativeDirectoryCandidates(combined, fileRelsByRelDir, budget)
                }
                else -> {
                    val resolved = localComparisonIdentity(joinNormalized(tableDirId, output.rawPath))
                    addDirectoryCandidates(resolved, normDataRootId, underRootDirs, externalDirs, budget)
                    if (output.rawPath != normalizePath(output.rawPath)) {
                        budget.consumeWork(1)
                        val bucket = if (isUnderOrEqualRoot(tableDirId, normDataRootId)) underRootDirs else externalDirs
                        bucket.getOrPut(tableDirId) { LinkedHashSet() }.add(output.rawPath)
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
        allAbsDirs: Map<String, Set<String>>,
        budget: FlushPathWorkBudget,
    ) {
        if (externalDirs.isEmpty()) return
        val absTab = tab.PATH_IS_RELATIVE.eq(false).or(tab.PATH_IS_RELATIVE.isNull)
        val absSch = sch.PATH_IS_RELATIVE.eq(false).or(sch.PATH_IS_RELATIVE.isNull)
        val blankTab = tab.PATH.isNull.or(tab.PATH.eq(""))
        val allVariants = LinkedHashSet<String>(externalDirs.size * 2)
        for (dir in externalDirs.keys) {
            allVariants.addAll(dirVariants(dir))
        }
        budget.consumeWork(allVariants.size)

        val matchedByDir = LinkedHashMap<String, MutableSet<Long>>()
        for (chunk in allVariants.chunked(PAGE_SIZE)) {
            val cond = absTab.and(tab.PATH.`in`(chunk)).or(blankTab.and(absSch).and(sch.PATH.`in`(chunk)))
            val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, cond, "external ancestor directories", budget)
            collectResolvedDirMatches(rows, rawDataRoot, externalDirs.keys, matchedByDir)
        }

        val externalSchemaDirs = fetchSchemasMatching(ctx, reads, sch, absSch, allVariants.chunked(PAGE_SIZE).map { sch.PATH.`in`(it) }, budget)
        matchRelativeTablesUnderSchemas(ctx, reads, tab, sch, tableId, rawDataRoot, externalSchemaDirs, allAbsDirs, matchedByDir, budget)
        for ((dir, siblingIds) in matchedByDir) {
            rejectRegisteredPathsForTables(ctx, reads, siblingIds.toList(), allAbsDirs.getValue(dir), dir, budget)
        }
    }

    /**
     * Narrowed mixed-case `file:` URI sibling lookup: constrains both `ducklake_table.path` and
     * `ducklake_schema.path` to exact case-sensitive candidate directory/ancestor payloads BEFORE the
     * bounded `LIMIT` so unrelated `FILE://...` tables never trip [SIBLING_LOOKUP_LIMIT].
     */
    private fun rejectMixedCaseFileUriSiblingCollisions(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        tableId: Long,
        rawDataRoot: String?,
        allAbsDirs: Map<String, Set<String>>,
        budget: FlushPathWorkBudget,
    ) {
        if (allAbsDirs.isEmpty()) return
        val absTab = tab.PATH_IS_RELATIVE.eq(false).or(tab.PATH_IS_RELATIVE.isNull)
        val absSch = sch.PATH_IS_RELATIVE.eq(false).or(sch.PATH_IS_RELATIVE.isNull)
        val blankTab = tab.PATH.isNull.or(tab.PATH.eq(""))
        val matchedByDir = LinkedHashMap<String, MutableSet<Long>>()
        val schemaConditions = mutableListOf<Condition>()
        for (dirChunk in allAbsDirs.keys.chunked(PAGE_SIZE)) {
            val tabMixed = mixedCaseFileUriExactCondition(tab.PATH, dirChunk, includeTrailingSlash = true, budget = budget)
            val schMixed = mixedCaseFileUriExactCondition(sch.PATH, dirChunk, includeTrailingSlash = true, budget = budget)
            if (tabMixed != null && schMixed != null) {
                val cond = absTab.and(tabMixed).or(blankTab.and(absSch).and(schMixed))
                val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, cond, "mixed-case file URI sibling directories", budget)
                collectResolvedDirMatches(rows, rawDataRoot, allAbsDirs.keys, matchedByDir)
                schemaConditions.add(schMixed)
            }
        }
        val matchedSchemaDirs = fetchSchemasMatching(ctx, reads, sch, absSch, schemaConditions, budget)
        matchRelativeTablesUnderSchemas(ctx, reads, tab, sch, tableId, rawDataRoot, matchedSchemaDirs, allAbsDirs, matchedByDir, budget)
        for ((dir, siblingIds) in matchedByDir) {
            rejectRegisteredPathsForTables(ctx, reads, siblingIds.toList(), allAbsDirs.getValue(dir), dir, budget)
        }
    }

    private fun matchRelativeTablesUnderSchemas(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        tableId: Long,
        rawDataRoot: String?,
        schemaIdsByDir: Map<String, Set<Long>>,
        allAbsDirs: Map<String, Set<String>>,
        matchedByDir: MutableMap<String, MutableSet<Long>>,
        budget: FlushPathWorkBudget,
    ) {
        if (schemaIdsByDir.isEmpty()) return
        for ((schDir, schemaIds) in schemaIdsByDir) {
            val relTabVariants = LinkedHashSet<String>()
            for (targetDir in allAbsDirs.keys) {
                budget.consumeWork(1)
                stripDirectoryPrefix(targetDir, schDir)?.let { relTabVariants.addAll(dirVariants(it)) }
            }
            if (relTabVariants.isEmpty()) continue
            for (idChunk in schemaIds.chunked(PAGE_SIZE)) {
                for (pathChunk in relTabVariants.chunked(PAGE_SIZE)) {
                    val cond = tab.SCHEMA_ID.`in`(idChunk)
                        .and(tab.PATH_IS_RELATIVE.eq(true))
                        .and(tab.PATH.`in`(pathChunk))
                    val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, cond, "external schema sibling tables", budget)
                    collectResolvedDirMatches(rows, rawDataRoot, allAbsDirs.keys, matchedByDir)
                }
            }
        }
    }

    private fun fetchSchemasMatching(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        sch: DucklakeSchemaTable,
        absSch: Condition,
        conditions: List<Condition>,
        budget: FlushPathWorkBudget,
    ): Map<String, Set<Long>> {
        val result = LinkedHashMap<String, MutableSet<Long>>()
        for (cond in conditions) {
            budget.consumeQuery()
            val schRows = reads.metadata.fetch(
                ctx,
                ctx.selectDistinct(
                    sch.SCHEMA_ID,
                    DSL.substring(sch.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("sp"),
                ).from(sch).where(absSch).and(cond).limit(SIBLING_LOOKUP_LIMIT + 1),
            ) { r -> r.get(0, Long::class.javaObjectType) to r.get(1, String::class.java) }
            if (schRows.size > SIBLING_LOOKUP_LIMIT) {
                invalid(
                    "flushInlinedDataWithSnapshots: more than $SIBLING_LOOKUP_LIMIT external schemas match " +
                        "ancestor directories; cannot safely verify path freshness",
                )
            }
            budget.consumeWork(schRows.size)
            for ((sid, sp) in schRows) {
                if (sid == null || sp.isNullOrBlank()) continue
                if (sp.length > DucklakeCleanupLimits.MAX_PATH_LENGTH) {
                    invalid("flushInlinedDataWithSnapshots: oversized path in ducklake_schema; cannot safely verify path freshness")
                }
                val schDir = localComparisonIdentity(canonicalDir(sp))
                result.getOrPut(schDir) { LinkedHashSet() }.add(sid)
            }
        }
        return result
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
            if (matches(row)) siblingIds.add(tid)
        }
        return siblingIds.toList()
    }

    private fun fetchSiblingPage(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        tableId: Long,
        condition: Condition,
        cursor: Long?,
        ordered: Boolean,
        budget: FlushPathWorkBudget,
    ): List<SiblingTablePathRow> {
        budget.consumeQuery()
        val where = tab.TABLE_ID.ne(tableId)
            .and(cursor?.let { tab.TABLE_ID.gt(it) } ?: DSL.trueCondition())
            .and(condition)
        val base = ctx.selectDistinct(
            tab.TABLE_ID,
            DSL.substring(tab.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("tp"),
            tab.PATH_IS_RELATIVE,
            DSL.substring(sch.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("sp"),
            sch.PATH_IS_RELATIVE,
        ).from(tab).leftJoin(sch).on(sch.SCHEMA_ID.eq(tab.SCHEMA_ID)).where(where)
        val query = if (ordered) base.orderBy(tab.TABLE_ID.asc()).limit(SIBLING_LOOKUP_LIMIT + 1)
        else base.limit(SIBLING_LOOKUP_LIMIT + 1)
        return reads.metadata.fetch(ctx, query) { r ->
            SiblingTablePathRow(
                tableId = r.get(0, Long::class.javaObjectType),
                tablePath = r.get(1, String::class.java),
                tablePathRel = r.get(2, Boolean::class.javaObjectType),
                schemaPath = r.get(3, String::class.java),
                schemaPathRel = r.get(4, Boolean::class.javaObjectType),
            )
        }
    }

    private fun fetchSiblingTableRows(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        tableId: Long,
        condition: Condition,
        label: String,
        budget: FlushPathWorkBudget,
    ): List<SiblingTablePathRow> {
        val rows = fetchSiblingPage(ctx, reads, tab, sch, tableId, condition, cursor = null, ordered = false, budget = budget)
        if (rows.size > SIBLING_LOOKUP_LIMIT) {
            invalid(
                "flushInlinedDataWithSnapshots: more than $SIBLING_LOOKUP_LIMIT sibling table metadata rows " +
                    "match ${label.take(PREVIEW_LENGTH)}; cannot safely verify path freshness",
            )
        }
        budget.consumeWork(rows.size)
        return rows
    }

    private fun processPagedSiblingRows(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        tableId: Long,
        condition: Condition,
        budget: FlushPathWorkBudget,
        onRow: (SiblingTablePathRow) -> Unit,
    ) {
        var cursor: Long? = null
        while (true) {
            val rows = fetchSiblingPage(ctx, reads, tab, sch, tableId, condition, cursor = cursor, ordered = true, budget = budget)
            if (rows.size <= SIBLING_LOOKUP_LIMIT) {
                budget.consumeWork(rows.size)
                rows.forEach(onRow)
                return
            }
            val lastTid = rows.last().tableId
            val complete = rows.filter { it.tableId != null && it.tableId != lastTid }
            if (complete.isEmpty()) {
                invalid(
                    "flushInlinedDataWithSnapshots: sibling table_id $lastTid has more than " +
                        "$SIBLING_LOOKUP_LIMIT non-canonical metadata rows; cannot safely verify path freshness",
                )
            }
            budget.consumeWork(complete.size)
            complete.forEach(onRow)
            cursor = complete.last().tableId
        }
    }

    /**
     * Narrowed, keyset-paged non-canonical sibling lookup: filters absolute non-canonical paths by
     * full candidate directory segments, narrows relative paths by candidate leaf/ancestor targets,
     * and pages ambiguous matches by `table_id` within [FlushPathWorkBudget] before rejecting so
     * unrelated non-canonical tables (e.g. `./archive/`, `/archive-i//t/`) never block valid flushes.
     */
    private fun rejectNonCanonicalSiblingTableCollisions(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        tableId: Long,
        pathCtx: TablePathContext,
        fileRelsByAbsDir: Map<String, Set<String>>,
        fileRelsByRelDir: Map<String, Set<String>>,
        budget: FlushPathWorkBudget,
    ) {
        val targets = extractCandidateDirTargets(fileRelsByAbsDir.keys, fileRelsByRelDir.keys)
        val nonCanonTab = nonCanonicalPathCondition(reads.dialect, tab.PATH)
        val nonCanonSch = nonCanonicalPathCondition(reads.dialect, sch.PATH)
        val absChunks = fileRelsByAbsDir.keys.chunked(LEAF_ALIAS_CHUNK_SIZE)
        val leafChunks = targets.leaves.chunked(LEAF_ALIAS_CHUNK_SIZE).ifEmpty { listOf(emptyList()) }
        val multiChunk = absChunks.size > 1 || leafChunks.size > 1
        if (multiChunk &&
            !hasRowMatching(ctx, reads, tab, tab.TABLE_ID.ne(tableId).and(nonCanonTab), budget) &&
            !hasRowMatching(ctx, reads, sch, nonCanonSch, budget)
        ) {
            return
        }
        val blankTab = tab.PATH.isNull.or(tab.PATH.eq(""))
        val blankSch = sch.PATH.isNull.or(sch.PATH.eq(""))
        val absTab = tab.PATH_IS_RELATIVE.eq(false).or(tab.PATH_IS_RELATIVE.isNull)
        val absSch = sch.PATH_IS_RELATIVE.eq(false).or(sch.PATH_IS_RELATIVE.isNull)
        val relTab = tab.PATH_IS_RELATIVE.eq(true)
        val relSch = sch.PATH_IS_RELATIVE.eq(true)
        val tabHasParent = parentTraversalCondition(tab.PATH)
        val matchedByDir = LinkedHashMap<Pair<Boolean, String>, MutableSet<Long>>()

        val onRow: (SiblingTablePathRow) -> Unit = { row ->
            val tid = row.tableId
            if (tid != null) {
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
        }

        // 1. Absolute non-canonical table paths or blank-table + absolute non-canonical schema paths,
        // narrowed by full candidate directory segments (each candidate root matched in its chunk).
        for (absChunk in absChunks) {
            val tabAbs = absDirTargetCondition(tab.PATH, absChunk, budget)
            val schAbs = absDirTargetCondition(sch.PATH, absChunk, budget)
            val cond = listOfNotNull(
                tabAbs?.let { absTab.and(nonCanonTab).and(it) },
                schAbs?.let { blankTab.and(absSch).and(nonCanonSch).and(it) },
            ).reduceOrNull(Condition::or) ?: continue
            processPagedSiblingRows(ctx, reads, tab, sch, tableId, cond, budget, onRow)
        }

        // 2. Relative non-canonical table/schema paths (and blank-table + relative non-canonical schema).
        for ((tabIdx, tabLeaves) in leafChunks.withIndex()) {
            val tabTarget = dirTargetSuffixCondition(tab.PATH, targets, tabLeaves, tabIdx == 0, budget)
            val schSelfTarget = dirTargetSuffixCondition(sch.PATH, targets, tabLeaves, tabIdx == 0, budget)
            val parts = mutableListOf<Condition>()
            if (tabTarget != null) parts.add(relTab.and(tabHasParent).and(tabTarget))
            if (schSelfTarget != null) parts.add(blankTab.and(relSch).and(nonCanonSch).and(schSelfTarget))
            if (leafChunks.size == 1 && tabTarget != null) {
                val schMatch = if (schSelfTarget != null) blankSch.or(schSelfTarget) else blankSch
                parts.add(relTab.and(nonCanonTab.or(nonCanonSch)).and(tabTarget).and(schMatch))
            }
            parts.reduceOrNull(Condition::or)?.let { cond ->
                processPagedSiblingRows(ctx, reads, tab, sch, tableId, cond, budget, onRow)
            }
            if (leafChunks.size > 1 && tabTarget != null) {
                for ((schIdx, schLeaves) in leafChunks.withIndex()) {
                    val schTarget = dirTargetSuffixCondition(sch.PATH, targets, schLeaves, schIdx == 0, budget)
                    val schMatch = when {
                        schIdx == 0 && schTarget != null -> blankSch.or(schTarget)
                        schIdx == 0 -> blankSch
                        else -> schTarget
                    } ?: continue
                    val relCond = relTab.and(nonCanonTab.or(nonCanonSch)).and(tabTarget).and(schMatch)
                    processPagedSiblingRows(ctx, reads, tab, sch, tableId, relCond, budget, onRow)
                }
            }
        }
        for ((key, siblingIds) in matchedByDir) {
            val (isAbs, dir) = key
            val fileRels = if (isAbs) fileRelsByAbsDir.getValue(dir) else fileRelsByRelDir.getValue(dir)
            rejectRegisteredPathsForTables(ctx, reads, siblingIds.toList(), fileRels, if (isAbs) dir else null, budget)
        }
    }

    private fun canonicalAbsDirCondition(
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        targetDir: String,
        normDataRoot: String?,
        budget: FlushPathWorkBudget,
    ): Condition {
        val absTab = tab.PATH_IS_RELATIVE.eq(false).or(tab.PATH_IS_RELATIVE.isNull)
        val absSch = sch.PATH_IS_RELATIVE.eq(false).or(sch.PATH_IS_RELATIVE.isNull)
        val blankTab = tab.PATH.isNull.or(tab.PATH.eq(""))
        val blankSch = sch.PATH.isNull.or(sch.PATH.eq(""))
        val targetVariants = dirVariants(targetDir)

        budget.consumeWork(2)
        var cond: Condition = absTab.and(tab.PATH.`in`(targetVariants))
            .or(blankTab.and(absSch).and(sch.PATH.`in`(targetVariants)))

        val dirRel = when {
            normDataRoot == null -> null
            targetDir == normDataRoot -> ""
            else -> stripDirectoryPrefix(targetDir, normDataRoot)
        } ?: return cond
        if (dirRel.isEmpty()) {
            return cond.or(blankTab.and(blankSch))
        }
        cond = cond.or(blankTab.and(sch.PATH_IS_RELATIVE.eq(true)).and(sch.PATH.`in`(dirVariants(dirRel))))
        val segs = dirRel.split('/')
        if (segs.size > FlushPathWorkBudget.MAX_SPLITS_PER_DIR) {
            invalid(
                "flushInlinedDataWithSnapshots: path validation work budget exceeded " +
                    "(directory depth ${segs.size} exceeds ${FlushPathWorkBudget.MAX_SPLITS_PER_DIR}); cannot safely verify path freshness",
            )
        }
        for (k in 0 until segs.size) {
            budget.consumeWork(1)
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
        return cond
    }

    private fun canonicalRelDirCondition(
        tab: DucklakeTableTable,
        sch: DucklakeSchemaTable,
        targetRelDir: String,
        budget: FlushPathWorkBudget,
    ): Condition {
        val blankTab = tab.PATH.isNull.or(tab.PATH.eq(""))
        val blankSch = sch.PATH.isNull.or(sch.PATH.eq(""))
        if (targetRelDir.isEmpty()) {
            budget.consumeWork(1)
            return blankTab.and(blankSch)
        }
        var cond: Condition = blankTab.and(sch.PATH_IS_RELATIVE.eq(true)).and(sch.PATH.`in`(dirVariants(targetRelDir)))
        val segs = targetRelDir.split('/')
        if (segs.size > FlushPathWorkBudget.MAX_SPLITS_PER_DIR) {
            invalid(
                "flushInlinedDataWithSnapshots: path validation work budget exceeded " +
                    "(directory depth ${segs.size} exceeds ${FlushPathWorkBudget.MAX_SPLITS_PER_DIR}); cannot safely verify path freshness",
            )
        }
        for (k in 0 until segs.size) {
            budget.consumeWork(1)
            val tableSeg = segs.subList(k, segs.size).joinToString("/")
            val schemaSeg = segs.subList(0, k).joinToString("/")
            val schemaMatch = if (schemaSeg.isEmpty()) blankSch else sch.PATH_IS_RELATIVE.eq(true).and(sch.PATH.`in`(dirVariants(schemaSeg)))
            cond = cond.or(tab.PATH_IS_RELATIVE.eq(true).and(tab.PATH.`in`(dirVariants(tableSeg))).and(schemaMatch))
        }
        return cond
    }

    private fun rejectRegisteredPathsForTables(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableIds: List<Long>,
        fileRels: Set<String>,
        siblingAbsDir: String?,
        budget: FlushPathWorkBudget,
    ) {
        val candidates = LinkedHashSet<String>(fileRels.size * 2)
        for (rel in fileRels) {
            candidates.add(rel)
            candidates.add("./$rel")
        }
        for (idChunk in tableIds.chunked(PAGE_SIZE)) {
            rejectFirstChunkMatch(
                ctx, reads, DUCKLAKE_DATA_FILE, DUCKLAKE_DATA_FILE.PATH,
                DUCKLAKE_DATA_FILE.TABLE_ID.`in`(idChunk)
                    .and(DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE.eq(true).or(DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE.isNull)),
                candidates, preflightMultiChunk = false, checkNonCanonicalAliases = true,
                aliasBaseDir = siblingAbsDir, budget = budget,
            ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in ducklake_data_file" }
            rejectFirstChunkMatch(
                ctx, reads, DUCKLAKE_DELETE_FILE, DUCKLAKE_DELETE_FILE.PATH,
                DUCKLAKE_DELETE_FILE.TABLE_ID.`in`(idChunk)
                    .and(DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE.eq(true).or(DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE.isNull)),
                candidates, preflightMultiChunk = false, checkNonCanonicalAliases = true,
                aliasBaseDir = siblingAbsDir, budget = budget,
            ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in ducklake_delete_file" }
        }
    }

    internal fun validateBoundedSiblingRow(row: SiblingTablePathRow) {
        if ((row.tablePath?.length ?: 0) > DucklakeCleanupLimits.MAX_PATH_LENGTH ||
            (row.schemaPath?.length ?: 0) > DucklakeCleanupLimits.MAX_PATH_LENGTH
        ) {
            invalid("flushInlinedDataWithSnapshots: oversized path in ducklake_table/ducklake_schema; cannot safely verify path freshness")
        }
    }

    internal fun resolveTableCanonicalDir(row: SiblingTablePathRow, rawDataRoot: String?): String? {
        val schemaDir = resolveScoped(row.schemaPath, row.schemaPathRel, rawDataRoot)
        return resolveScoped(row.tablePath, row.tablePathRel, schemaDir)?.let { localComparisonIdentity(canonicalDir(it)) }
    }

    internal fun resolveTableCanonicalRelDir(row: SiblingTablePathRow): String? {
        if (row.schemaPath?.isNotBlank() == true && row.schemaPathRel != true) return null
        if (row.tablePath?.isNotBlank() == true && row.tablePathRel != true) return null
        return computeRelativeToRoot(row.schemaPath, row.schemaPathRel, row.tablePath, row.tablePathRel)
            ?.let(::normalizePath).orEmpty()
    }

    private fun addDirectoryCandidates(
        resolvedPath: String,
        normDataRoot: String?,
        underRootDirs: MutableMap<String, MutableSet<String>>,
        externalDirs: MutableMap<String, MutableSet<String>>,
        budget: FlushPathWorkBudget,
    ) {
        val (prefix, body) = splitAbsolutePrefix(resolvedPath)
        if (prefix.isNotEmpty() && !prefix.endsWith("/")) return
        val segs = body.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return
        budget.consumeWork(segs.size)
        for (idx in (segs.size - 1) downTo 0) {
            val dir = localComparisonIdentity(canonicalDir(if (idx == 0) prefix else prefix + segs.subList(0, idx).joinToString("/")))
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
        budget: FlushPathWorkBudget,
    ) {
        val segs = combinedRelPath.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return
        budget.consumeWork(segs.size)
        for (idx in (segs.size - 1) downTo 0) {
            val dir = segs.subList(0, idx).joinToString("/")
            val rel = segs.subList(idx, segs.size).joinToString("/")
            target.getOrPut(dir) { LinkedHashSet() }.add(rel)
        }
    }

    private fun dirVariants(dir: String): List<String> = when {
        dir.isEmpty() -> listOf(".", "./")
        dir == "/" -> listOf("/", "file:/", "file:///", "file://localhost", "file://localhost/")
        dir.startsWith("/") -> {
            val trimmed = dir.trimEnd('/')
            listOf(
                trimmed, "$trimmed/",
                "file:$trimmed", "file:$trimmed/",
                "file://$trimmed", "file://$trimmed/",
                "file://localhost$trimmed", "file://localhost$trimmed/",
            )
        }
        dir == "file:/" || dir.endsWith(":///") -> listOf(dir)
        else -> {
            val trimmed = dir.trimEnd('/')
            listOf(trimmed, "$trimmed/")
        }
    }
}
