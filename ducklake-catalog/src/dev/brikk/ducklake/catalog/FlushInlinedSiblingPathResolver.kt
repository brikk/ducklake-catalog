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
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.NON_CANONICAL_QUEUE_BUDGET
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.OutputPath
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.PREVIEW_LENGTH
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.TablePathContext
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.hasRowMatching
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.rejectFirstChunkMatch
import dev.brikk.ducklake.catalog.FlushPathIdentity.canonicalDir
import dev.brikk.ducklake.catalog.FlushPathIdentity.computeRelativeToRoot
import dev.brikk.ducklake.catalog.FlushPathIdentity.escapeLike
import dev.brikk.ducklake.catalog.FlushPathIdentity.hasLeadingParentTraversal
import dev.brikk.ducklake.catalog.FlushPathIdentity.joinNormalized
import dev.brikk.ducklake.catalog.FlushPathIdentity.localComparisonIdentity
import dev.brikk.ducklake.catalog.FlushPathIdentity.mixedCaseFileUriCondition
import dev.brikk.ducklake.catalog.FlushPathIdentity.nonCanonicalPathCondition
import dev.brikk.ducklake.catalog.FlushPathIdentity.normalizePath
import dev.brikk.ducklake.catalog.FlushPathIdentity.parentTraversalCondition
import dev.brikk.ducklake.catalog.FlushPathIdentity.remoteFileAuthorityPrefixes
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
import org.jooq.Field
import org.jooq.Table
import org.jooq.impl.DSL

/**
 * Bounded sibling-table and parent-traversal path collision checks for [FlushInlinedPathValidator].
 *
 * Every catalog probe and candidate/predicate expansion charges the flush's cumulative
 * [FlushPathWorkBudget] and fails closed before any snapshot, drain, or queue mutation if exceeded.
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

    private data class OwnerTableDirs(
        val normAbsDir: String?,
        val normRelDir: String?,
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

    /**
     * Resolves registered relative paths containing `..` parent traversal (e.g., `../b/out.parquet`
     * registered on sibling table A) against their owning table's canonical directory before comparing
     * with candidate outputs, for both `ducklake_data_file` and `ducklake_delete_file`.
     */
    fun rejectParentTraversalRelativeCollisions(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        tableId: Long,
        pathCtx: TablePathContext,
        outputs: List<OutputPath>,
        candidateAbsPaths: Set<String>,
        candidateRootRelPaths: Set<String>,
        budget: FlushPathWorkBudget,
    ) {
        val normAbs = candidateAbsPaths.mapTo(HashSet(candidateAbsPaths.size)) { localComparisonIdentity(it) }
        val normRootRel = candidateRootRelPaths.mapTo(HashSet(candidateRootRelPaths.size)) { normalizePath(it) }
        val leaves = LinkedHashSet<String>()
        for (output in outputs) {
            leaves.add(normalizePath(output.rawPath).substringAfterLast('/'))
        }
        if (leaves.isEmpty()) return

        val ownerDirCache = HashMap<Long, OwnerTableDirs?>()
        ownerDirCache[tableId] = OwnerTableDirs(
            pathCtx.normTableAbsDir?.let(::localComparisonIdentity),
            pathCtx.normTableRelToRoot,
        )
        rejectParentTraversalInTable(
            ctx, reads, DUCKLAKE_DATA_FILE, DUCKLAKE_DATA_FILE.TABLE_ID, DUCKLAKE_DATA_FILE.PATH,
            DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE, "ducklake_data_file", pathCtx.rawDataRoot,
            normAbs, normRootRel, leaves, ownerDirCache, budget,
        )
        rejectParentTraversalInTable(
            ctx, reads, DUCKLAKE_DELETE_FILE, DUCKLAKE_DELETE_FILE.TABLE_ID, DUCKLAKE_DELETE_FILE.PATH,
            DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE, "ducklake_delete_file", pathCtx.rawDataRoot,
            normAbs, normRootRel, leaves, ownerDirCache, budget,
        )
    }

    private fun rejectParentTraversalInTable(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        table: Table<*>,
        tableIdField: Field<Long?>,
        pathField: Field<String?>,
        relativeField: Field<Boolean?>,
        tableLabel: String,
        rawDataRoot: String?,
        normAbsCandidates: Set<String>,
        normRootRelCandidates: Set<String>,
        leaves: Set<String>,
        ownerDirCache: MutableMap<Long, OwnerTableDirs?>,
        budget: FlushPathWorkBudget,
    ) {
        val relCond = relativeField.eq(true).or(relativeField.isNull)
        val traversalCond = parentTraversalCondition(pathField)
        if (!hasRowMatching(ctx, reads, table, relCond.and(traversalCond), budget)) return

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
                ctx.select(tableIdField, boundedPath)
                    .from(table)
                    .where(relCond)
                    .and(traversalCond)
                    .and(leafCond)
                    .limit(NON_CANONICAL_QUEUE_BUDGET + 1),
            ) { r -> r.get(0, Long::class.javaObjectType) to r.get(1, String::class.java) }
            if (rows.size > NON_CANONICAL_QUEUE_BUDGET) {
                invalid(
                    "flushInlinedDataWithSnapshots: more than $NON_CANONICAL_QUEUE_BUDGET relative " +
                        "parent-traversal rows in $tableLabel match candidate outputs; cannot safely verify path freshness",
                )
            }
            budget.consumeWork(rows.size)
            for ((ownerId, rawPath) in rows) {
                if (rawPath == null || rawPath.length > DucklakeCleanupLimits.MAX_PATH_LENGTH) {
                    invalid("flushInlinedDataWithSnapshots: invalid parent-traversal path in $tableLabel; cannot safely verify path freshness")
                }
                val resolvedOwner = ownerId?.let { id ->
                    ownerDirCache.getOrPut(id) { loadOwnerTableDirs(ctx, reads, id, rawDataRoot, budget) }
                } ?: invalid(
                    "flushInlinedDataWithSnapshots: cannot resolve relative parent-traversal path " +
                        "${rawPath.take(PREVIEW_LENGTH)} in $tableLabel for unknown table_id $ownerId",
                )
                val collides = when {
                    resolvedOwner.normAbsDir != null -> {
                        val resolved = joinNormalized(resolvedOwner.normAbsDir, rawPath)
                        if (hasLeadingParentTraversal(resolved)) {
                            invalid(
                                "flushInlinedDataWithSnapshots: relative parent-traversal path " +
                                    "${rawPath.take(PREVIEW_LENGTH)} in $tableLabel escapes non-absolute table directory",
                            )
                        }
                        localComparisonIdentity(resolved) in normAbsCandidates
                    }
                    resolvedOwner.normRelDir != null -> {
                        val rel = if (resolvedOwner.normRelDir.isEmpty()) normalizePath(rawPath) else joinNormalized(resolvedOwner.normRelDir, rawPath)
                        if (hasLeadingParentTraversal(rel)) {
                            invalid(
                                "flushInlinedDataWithSnapshots: relative parent-traversal path " +
                                    "${rawPath.take(PREVIEW_LENGTH)} in $tableLabel cannot be resolved without catalog data_path",
                            )
                        }
                        rel in normRootRelCandidates
                    }
                    else -> invalid(
                        "flushInlinedDataWithSnapshots: cannot resolve relative parent-traversal path " +
                            "${rawPath.take(PREVIEW_LENGTH)} in $tableLabel without table directory",
                    )
                }
                if (collides) {
                    invalid("flushInlinedDataWithSnapshots: output path ${rawPath.take(PREVIEW_LENGTH)} is already registered in $tableLabel")
                }
            }
        }
    }

    private fun loadOwnerTableDirs(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        ownerTableId: Long,
        rawDataRoot: String?,
        budget: FlushPathWorkBudget,
    ): OwnerTableDirs? {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        budget.consumeQuery()
        val tableRow = reads.metadata.fetch(
            ctx,
            ctx.select(
                tab.SCHEMA_ID,
                DSL.substring(tab.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("tp"),
                tab.PATH_IS_RELATIVE,
            ).from(tab).where(tab.TABLE_ID.eq(ownerTableId)).orderBy(tab.BEGIN_SNAPSHOT.desc()).limit(1),
        ) { r -> Triple(r.get(0, Long::class.javaObjectType), r.get(1, String::class.java), r.get(2, Boolean::class.javaObjectType)) }
            .firstOrNull() ?: return null
        val (schemaId, tablePath, tablePathRel) = tableRow
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val schemaRow = schemaId?.let { sid ->
            budget.consumeQuery()
            reads.metadata.fetch(
                ctx,
                ctx.select(
                    DSL.substring(sch.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("sp"),
                    sch.PATH_IS_RELATIVE,
                ).from(sch).where(sch.SCHEMA_ID.eq(sid)).orderBy(sch.BEGIN_SNAPSHOT.desc()).limit(1),
            ) { r -> r.get(0, String::class.java) to r.get(1, Boolean::class.javaObjectType) }.firstOrNull()
        }
        val row = SiblingTablePathRow(ownerTableId, tablePath, tablePathRel, schemaRow?.first, schemaRow?.second)
        validateBoundedSiblingRow(row)
        return OwnerTableDirs(
            normAbsDir = resolveTableCanonicalDir(row, rawDataRoot),
            normRelDir = resolveTableCanonicalRelDir(row),
        )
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

        val externalSchemaDirs = fetchExternalSchemaDirs(ctx, reads, sch, absSch, allVariants, budget)
        if (externalSchemaDirs.isNotEmpty()) {
            val relTabVariants = LinkedHashSet<String>()
            for (schDir in externalSchemaDirs.values) {
                for (targetDir in allAbsDirs.keys) {
                    budget.consumeWork(1)
                    stripDirectoryPrefix(targetDir, schDir)?.let { relTabVariants.addAll(dirVariants(it)) }
                }
            }
            for (chunk in relTabVariants.chunked(PAGE_SIZE)) {
                val cond = tab.SCHEMA_ID.`in`(externalSchemaDirs.keys)
                    .and(tab.PATH_IS_RELATIVE.eq(true))
                    .and(tab.PATH.`in`(chunk))
                val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, cond, "external schema sibling tables", budget)
                collectResolvedDirMatches(rows, rawDataRoot, allAbsDirs.keys, matchedByDir)
            }
        }
        for ((dir, siblingIds) in matchedByDir) {
            rejectRegisteredPathsForTables(ctx, reads, siblingIds.toList(), allAbsDirs.getValue(dir), dir, budget)
        }
    }

    private fun fetchExternalSchemaDirs(
        ctx: DSLContext,
        reads: JdbcDucklakeReadContext,
        sch: DucklakeSchemaTable,
        absSch: Condition,
        allVariants: Set<String>,
        budget: FlushPathWorkBudget,
    ): Map<Long, String> {
        val result = LinkedHashMap<Long, String>()
        for (chunk in allVariants.chunked(PAGE_SIZE)) {
            budget.consumeQuery()
            val schRows = reads.metadata.fetch(
                ctx,
                ctx.selectDistinct(
                    sch.SCHEMA_ID,
                    DSL.substring(sch.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1).`as`("sp"),
                ).from(sch).where(absSch).and(sch.PATH.`in`(chunk)).limit(SIBLING_LOOKUP_LIMIT + 1),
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
                result[sid] = localComparisonIdentity(canonicalDir(sp))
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
        budget.consumeQuery()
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
        budget.consumeWork(rows.size)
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
        budget: FlushPathWorkBudget,
    ) {
        val remotePrefixes = remoteFileAuthorityPrefixes(fileRelsByAbsDir.keys)
        budget.consumeWork(remotePrefixes.size)
        val nonCanonical = nonCanonicalPathCondition(tab.PATH)
            .or(nonCanonicalPathCondition(sch.PATH))
            .or(mixedCaseFileUriCondition(tab.PATH, remotePrefixes))
            .or(mixedCaseFileUriCondition(sch.PATH, remotePrefixes))
        val rows = fetchSiblingTableRows(ctx, reads, tab, sch, tableId, nonCanonical, "non-canonical table/schema paths", budget)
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
        rejectFirstChunkMatch(
            ctx, reads, DUCKLAKE_DATA_FILE, DUCKLAKE_DATA_FILE.PATH,
            DUCKLAKE_DATA_FILE.TABLE_ID.`in`(tableIds)
                .and(DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE.eq(true).or(DUCKLAKE_DATA_FILE.PATH_IS_RELATIVE.isNull)),
            candidates, preflightMultiChunk = false, checkNonCanonicalAliases = true,
            aliasBaseDir = siblingAbsDir, budget = budget,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in ducklake_data_file" }
        rejectFirstChunkMatch(
            ctx, reads, DUCKLAKE_DELETE_FILE, DUCKLAKE_DELETE_FILE.PATH,
            DUCKLAKE_DELETE_FILE.TABLE_ID.`in`(tableIds)
                .and(DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE.eq(true).or(DUCKLAKE_DELETE_FILE.PATH_IS_RELATIVE.isNull)),
            candidates, preflightMultiChunk = false, checkNonCanonicalAliases = true,
            aliasBaseDir = siblingAbsDir, budget = budget,
        ) { found -> "flushInlinedDataWithSnapshots: output path $found is already registered in ducklake_delete_file" }
    }

    private fun validateBoundedSiblingRow(row: SiblingTablePathRow) {
        if ((row.tablePath?.length ?: 0) > DucklakeCleanupLimits.MAX_PATH_LENGTH ||
            (row.schemaPath?.length ?: 0) > DucklakeCleanupLimits.MAX_PATH_LENGTH
        ) {
            invalid("flushInlinedDataWithSnapshots: oversized path in ducklake_table/ducklake_schema; cannot safely verify path freshness")
        }
    }

    private fun resolveTableCanonicalDir(row: SiblingTablePathRow, rawDataRoot: String?): String? {
        val schemaDir = resolveScoped(row.schemaPath, row.schemaPathRel, rawDataRoot)
        return resolveScoped(row.tablePath, row.tablePathRel, schemaDir)?.let { localComparisonIdentity(canonicalDir(it)) }
    }

    private fun resolveTableCanonicalRelDir(row: SiblingTablePathRow): String? {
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
