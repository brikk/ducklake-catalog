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

import dev.brikk.ducklake.catalog.FlushInlinedDataValidator.invalid
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.LEAF_ALIAS_CHUNK_SIZE
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.NON_CANONICAL_QUEUE_BUDGET
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.OutputPath
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.PREVIEW_LENGTH
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.TablePathContext
import dev.brikk.ducklake.catalog.FlushInlinedPathValidator.hasRowMatching
import dev.brikk.ducklake.catalog.FlushInlinedSiblingPathResolver.SiblingTablePathRow
import dev.brikk.ducklake.catalog.FlushInlinedSiblingPathResolver.resolveTableCanonicalDir
import dev.brikk.ducklake.catalog.FlushInlinedSiblingPathResolver.resolveTableCanonicalRelDir
import dev.brikk.ducklake.catalog.FlushInlinedSiblingPathResolver.validateBoundedSiblingRow
import dev.brikk.ducklake.catalog.FlushPathIdentity.escapeLike
import dev.brikk.ducklake.catalog.FlushPathIdentity.hasLeadingParentTraversal
import dev.brikk.ducklake.catalog.FlushPathIdentity.joinNormalized
import dev.brikk.ducklake.catalog.FlushPathIdentity.localComparisonIdentity
import dev.brikk.ducklake.catalog.FlushPathIdentity.normalizePath
import dev.brikk.ducklake.catalog.FlushPathIdentity.parentTraversalCondition
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Table
import org.jooq.impl.DSL

/**
 * Bounded cross-table `..` parent-traversal relative path collision checks for
 * [FlushInlinedPathValidator].
 */
internal object FlushInlinedParentTraversalResolver {
    private data class OwnerTableDirs(
        val normAbsDir: String?,
        val normRelDir: String?,
    )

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
}
