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

import org.jooq.Condition
import org.jooq.Field
import org.jooq.SQLDialect
import org.jooq.impl.DSL

/**
 * Pure path normalization, local `file:` URI comparison identity, and bounded SQL path-alias
 * predicates shared by [FlushInlinedPathValidator] and [FlushInlinedSiblingPathResolver].
 */
internal object FlushPathIdentity {
    private const val LEADING_SCHEME_REGEX = "^[A-Za-z][A-Za-z0-9+.-]*://"

    fun canonicalDir(path: String): String {
        val norm = normalizePath(path)
        val (prefix, body) = splitAbsolutePrefix(norm)
        if (body.isEmpty()) {
            val lower = prefix.lowercase()
            return when {
                lower == "/" || lower == "file:/" || lower.endsWith(":///") -> prefix
                else -> prefix.trimEnd('/')
            }
        }
        return norm.trimEnd('/')
    }

    /**
     * Maps equivalent local filesystem path spellings (`/a/b`, `file:/a/b`, `file:///a/b`,
     * `file://localhost/a/b`, case-insensitively on scheme and authority) to a shared POSIX
     * comparison identity (`/a/b`). Non-localhost `file://` URIs lowercase only scheme and host
     * while preserving path payload case; other schemes and relative paths stay intact.
     */
    fun localComparisonIdentity(raw: String): String {
        val norm = normalizePath(raw)
        val (prefix, body) = splitAbsolutePrefix(norm)
        if (prefix.isEmpty()) return norm
        val lowerPrefix = prefix.lowercase()
        return when {
            lowerPrefix == "/" -> norm
            lowerPrefix == "file:/" || lowerPrefix == "file:///" ||
                lowerPrefix == "file://localhost" || lowerPrefix == "file://localhost/" -> "/$body"
            lowerPrefix.startsWith("file://") ->
                if (body.isEmpty()) lowerPrefix.trimEnd('/') else "$lowerPrefix$body"
            else -> norm
        }
    }

    fun equivalentLocalPathVariants(raw: String): List<String> {
        val norm = normalizePath(raw)
        val id = localComparisonIdentity(norm)
        if (!id.startsWith("/")) {
            return if (id == norm) listOf(norm) else listOf(norm, id)
        }
        val variants = linkedSetOf(id, "file:$id", "file://$id", "file://localhost$id")
        if (id == "/") variants.add("file://localhost")
        variants.add(norm)
        return variants.toList()
    }

    /**
     * Matches rows whose `file:` scheme/authority has mixed case (case-insensitive) AND whose
     * path payload matches one of the exact case-sensitive [identities] (plus trailing `/` variants
     * when [includeTrailingSlash] is true). Excludes canonical all-lowercase prefixes already
     * covered by exact `IN` probes, and never lowercases the path payload.
     */
    fun mixedCaseFileUriExactCondition(
        pathField: Field<String?>,
        identities: Collection<String>,
        includeTrailingSlash: Boolean,
        budget: FlushPathWorkBudget,
    ): Condition? {
        val localPayloads = LinkedHashSet<String>()
        var hasLocalRoot = false
        val remoteByHost = LinkedHashMap<String, MutableSet<String>>()
        val remoteRoots = LinkedHashSet<String>()
        for (id in identities) {
            when {
                id == "/" -> hasLocalRoot = true
                id.startsWith("/") -> {
                    val trimmed = id.trimEnd('/')
                    localPayloads.add(trimmed)
                    if (includeTrailingSlash) localPayloads.add("$trimmed/")
                }
                id.startsWith("file://") -> {
                    val (prefix, body) = splitAbsolutePrefix(id)
                    val lowerHost = prefix.trimEnd('/').lowercase()
                    if (body.isEmpty()) {
                        remoteRoots.add(lowerHost)
                        remoteRoots.add("$lowerHost/")
                    } else {
                        val suffix = "/" + body.trimEnd('/')
                        val sink = remoteByHost.getOrPut(lowerHost) { LinkedHashSet() }
                        sink.add(suffix)
                        if (includeTrailingSlash) sink.add("$suffix/")
                    }
                }
            }
        }
        val maxTail = DucklakeCleanupLimits.MAX_PATH_LENGTH + 1
        var cond: Condition? = null
        fun addOr(c: Condition) {
            cond = cond?.or(c) ?: c
        }
        if (hasLocalRoot) {
            budget.consumeWork(1)
            val localRoots = listOf("file:/", "file:///", "file://localhost", "file://localhost/")
            addOr(DSL.lower(pathField).`in`(localRoots).and(pathField.notIn(localRoots)))
        }
        if (localPayloads.isNotEmpty()) {
            budget.consumeWork(localPayloads.size)
            val p5 = DSL.substring(pathField, 1, 5)
            val p7 = DSL.substring(pathField, 1, 7)
            val p16 = DSL.substring(pathField, 1, 16)
            val tailAfter5 = DSL.substring(pathField, 6, maxTail)
            val tailAfter7 = DSL.substring(pathField, 8, maxTail)
            val tailAfter16 = DSL.substring(pathField, 17, maxTail)
            addOr(DSL.lower(p5).eq("file:").and(p5.ne("file:")).and(tailAfter5.`in`(localPayloads)))
            addOr(DSL.lower(p7).eq("file://").and(p7.ne("file://")).and(tailAfter7.`in`(localPayloads)))
            addOr(DSL.lower(p16).eq("file://localhost").and(p16.ne("file://localhost")).and(tailAfter16.`in`(localPayloads)))
        }
        if (remoteRoots.isNotEmpty()) {
            budget.consumeWork(remoteRoots.size)
            addOr(DSL.lower(pathField).`in`(remoteRoots).and(pathField.notIn(remoteRoots)))
        }
        for ((lowerHost, suffixes) in remoteByHost) {
            budget.consumeWork(suffixes.size)
            val hostSlice = DSL.substring(pathField, 1, lowerHost.length)
            val tailSlice = DSL.substring(pathField, lowerHost.length + 1, maxTail)
            addOr(DSL.lower(hostSlice).eq(lowerHost).and(hostSlice.ne(lowerHost)).and(tailSlice.`in`(suffixes)))
        }
        return cond
    }

    data class CandidateDirTargets(
        val leaves: List<String>,
        val hasLocalRoot: Boolean,
        val hasEmptyRelRoot: Boolean,
        val fileRootHosts: Set<String>,
        val otherRootPrefixes: Set<String>,
    )

    fun extractCandidateDirTargets(
        absDirs: Set<String>,
        relDirs: Set<String>,
    ): CandidateDirTargets {
        val leaves = LinkedHashSet<String>()
        var hasLocalRoot = false
        val fileRootHosts = LinkedHashSet<String>()
        val otherRootPrefixes = LinkedHashSet<String>()
        for (dir in absDirs) {
            val (prefix, body) = splitAbsolutePrefix(dir)
            val trimmedBody = body.trimEnd('/')
            if (trimmedBody.isNotEmpty()) {
                leaves.add(trimmedBody.substringAfterLast('/'))
            } else {
                val lower = prefix.lowercase()
                when {
                    lower == "/" || lower == "file:/" || lower == "file:///" ||
                        lower == "file://localhost" || lower == "file://localhost/" -> hasLocalRoot = true
                    lower.startsWith("file://") -> fileRootHosts.add(lower.trimEnd('/'))
                    prefix.isNotEmpty() -> otherRootPrefixes.add(prefix.trimEnd('/'))
                }
            }
        }
        var hasEmptyRelRoot = false
        for (dir in relDirs) {
            val trimmed = dir.trimEnd('/')
            if (trimmed.isEmpty()) hasEmptyRelRoot = true
            else leaves.add(trimmed.substringAfterLast('/'))
        }
        return CandidateDirTargets(leaves.toList(), hasLocalRoot, hasEmptyRelRoot, fileRootHosts, otherRootPrefixes)
    }

    /**
     * Narrows an absolute directory path column to rows containing every segment of a candidate
     * directory in [absDirChunk] (with the final segment at the end ignoring trailing `/` or
     * followed by trailing `.`/`..`), matching each candidate root in its containing chunk.
     */
    fun absDirTargetCondition(
        pathField: Field<String?>,
        absDirChunk: Collection<String>,
        budget: FlushPathWorkBudget,
    ): Condition? {
        val stripped = DSL.field("TRIM(TRAILING '/' FROM {0})", String::class.java, pathField)
        val trailingDotOrParent = stripped.like("%/.", '!').or(stripped.like("%/..", '!'))
        var cond: Condition? = null
        fun addOr(c: Condition) {
            cond = cond?.or(c) ?: c
        }
        for (dir in absDirChunk) {
            val (prefix, body) = splitAbsolutePrefix(dir)
            val unprefixed = prefix.isEmpty()
            val segs = body.split('/').filter { it.isNotEmpty() }
            if (segs.isEmpty()) {
                budget.consumeWork(1)
                val lower = prefix.lowercase()
                when {
                    unprefixed ->
                        addOr(stripped.eq(".").or(stripped.eq("..")).or(trailingDotOrParent))
                    lower == "/" || lower == "file:/" || lower == "file:///" ||
                        lower == "file://localhost" || lower == "file://localhost/" ->
                        addOr(
                            pathField.like("/%").and(stripped.eq(""))
                                .or(DSL.lower(stripped).eq("file:"))
                                .or(DSL.lower(stripped).eq("file://localhost"))
                                .or(trailingDotOrParent),
                        )
                    lower.startsWith("file://") ->
                        addOr(DSL.lower(stripped).eq(lower.trimEnd('/')).or(trailingDotOrParent))
                    else ->
                        addOr(stripped.eq(prefix.trimEnd('/')).or(trailingDotOrParent))
                }
            } else {
                budget.consumeWork(segs.size)
                val last = escapeLike(segs.last(), '!')
                val lastExact = if (unprefixed && segs.size == 1) {
                    stripped.eq(segs.last()).or(stripped.like("%/$last", '!'))
                } else {
                    stripped.like("%/$last", '!')
                }
                val lastPrefix = if (unprefixed && segs.size == 1) {
                    pathField.like("$last/%", '!').or(pathField.like("%/$last/%", '!'))
                } else {
                    pathField.like("%/$last/%", '!')
                }
                var dirCond: Condition = lastExact.or(lastPrefix.and(trailingDotOrParent))
                for (i in 0 until segs.size - 1) {
                    val seg = escapeLike(segs[i], '!')
                    val segCond = if (unprefixed && i == 0) {
                        pathField.like("$seg/%", '!').or(pathField.like("%/$seg/%", '!'))
                    } else {
                        pathField.like("%/$seg/%", '!')
                    }
                    dirCond = dirCond.and(segCond)
                }
                addOr(dirCond)
            }
        }
        return cond
    }

    /**
     * Narrows a directory path column to rows whose final non-empty segment (ignoring trailing `/`)
     * could normalize to one of [targets] (ending in `.` or `..`, matching a candidate root, or
     * matching a case-sensitive candidate leaf segment in [leafChunk]).
     */
    fun dirTargetSuffixCondition(
        pathField: Field<String?>,
        targets: CandidateDirTargets,
        leafChunk: List<String>,
        includeRootsAndDotSegments: Boolean,
        budget: FlushPathWorkBudget,
    ): Condition? {
        val stripped = DSL.field("TRIM(TRAILING '/' FROM {0})", String::class.java, pathField)
        var cond: Condition? = null
        fun addOr(c: Condition) {
            cond = cond?.or(c) ?: c
        }
        if (includeRootsAndDotSegments) {
            budget.consumeWork(2)
            addOr(
                stripped.eq(".").or(stripped.like("%/.", '!'))
                    .or(stripped.eq("..")).or(stripped.like("%/..", '!')),
            )
            if (targets.hasLocalRoot) {
                budget.consumeWork(1)
                addOr(
                    pathField.like("/%").and(stripped.eq(""))
                        .or(DSL.lower(stripped).eq("file:"))
                        .or(DSL.lower(stripped).eq("file://localhost")),
                )
            }
            if (targets.hasEmptyRelRoot) {
                budget.consumeWork(1)
                addOr(pathField.like("/%").and(stripped.eq("")))
            }
            if (targets.fileRootHosts.isNotEmpty()) {
                budget.consumeWork(targets.fileRootHosts.size)
                addOr(DSL.lower(stripped).`in`(targets.fileRootHosts))
            }
            if (targets.otherRootPrefixes.isNotEmpty()) {
                budget.consumeWork(targets.otherRootPrefixes.size)
                addOr(stripped.`in`(targets.otherRootPrefixes))
            }
        }
        if (leafChunk.isNotEmpty()) {
            budget.consumeWork(leafChunk.size)
            addOr(stripped.`in`(leafChunk))
            for (leaf in leafChunk) {
                addOr(stripped.like("%/${escapeLike(leaf, '!')}", '!'))
            }
        }
        return cond
    }

    private fun leadingSchemeCondition(dialect: SQLDialect, pathField: Field<String?>): Condition =
        when (dialect.family()) {
            SQLDialect.POSTGRES -> DSL.condition("{0} ~ {1}", pathField, DSL.inline(LEADING_SCHEME_REGEX))
            SQLDialect.DUCKDB -> DSL.condition("regexp_matches({0}, {1})", pathField, DSL.inline(LEADING_SCHEME_REGEX))
            SQLDialect.MYSQL -> DSL.condition("regexp_like({0}, {1}, 'c')", pathField, DSL.inline(LEADING_SCHEME_REGEX))
            else -> pathField.likeRegex(LEADING_SCHEME_REGEX)
        }

    fun nonCanonicalPathCondition(dialect: SQLDialect, pathField: Field<String?>): Condition {
        val schemePos = DSL.position(pathField, DSL.inline("://"))
        val hasLeadingScheme = leadingSchemeCondition(dialect, pathField)
        val afterScheme = DSL.substring(pathField, schemePos.plus(3), DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        val repeatedSlash = hasLeadingScheme.and(afterScheme.like("%//%"))
            .or(hasLeadingScheme.not().and(pathField.like("%//%")))
        return pathField.like("%/../%")
            .or(pathField.like("%/./%"))
            .or(pathField.like("./%"))
            .or(pathField.like("../%"))
            .or(pathField.like("%/."))
            .or(pathField.like("%/.."))
            .or(pathField.eq("."))
            .or(pathField.eq(".."))
            .or(repeatedSlash)
    }

    fun parentTraversalCondition(pathField: Field<String?>): Condition =
        pathField.like("../%", '!')
            .or(pathField.like("%/../%", '!'))
            .or(pathField.like("%/..", '!'))
            .or(pathField.eq(".."))

    fun escapeLike(value: String, escape: Char): String = buildString(value.length) {
        for (ch in value) {
            if (ch == escape || ch == '%' || ch == '_') append(escape)
            append(ch)
        }
    }

    fun resolveScoped(path: String?, isRelative: Boolean?, parent: String?): String? = when {
        path.isNullOrBlank() -> parent
        isRelative == true -> parent?.let { joinPaths(it, path) }
        else -> path
    }

    fun computeRelativeToRoot(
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

    fun stripDirectoryPrefix(path: String, dir: String?): String? {
        if (dir == null) return null
        if (dir.isEmpty()) return if (splitAbsolutePrefix(path).first.isEmpty() && path.isNotEmpty()) path else null
        val prefix = if (dir.endsWith("/")) dir else "$dir/"
        return if (path.startsWith(prefix) && path.length > prefix.length) path.substring(prefix.length) else null
    }

    fun joinPaths(parent: String, child: String): String = when {
        parent.isEmpty() -> child
        parent.endsWith("/") -> "$parent$child"
        else -> "$parent/$child"
    }

    fun joinNormalized(parent: String, child: String): String =
        normalizePath(joinPaths(parent, child))

    fun hasLeadingParentTraversal(normalizedPath: String): Boolean =
        normalizedPath == ".." || normalizedPath.startsWith("../")

    private fun isValidSchemeChar(ch: Char): Boolean = when (ch) {
        in 'a'..'z', in 'A'..'Z', in '0'..'9', '+', '-', '.' -> true
        else -> false
    }

    private fun hasValidLeadingScheme(raw: String, schemeIdx: Int): Boolean {
        if (schemeIdx <= 0) return false
        val first = raw[0]
        if (first !in 'a'..'z' && first !in 'A'..'Z') return false
        for (i in 1 until schemeIdx) {
            if (!isValidSchemeChar(raw[i])) return false
        }
        return true
    }

    fun splitAbsolutePrefix(raw: String): Pair<String, String> {
        val schemeIdx = raw.indexOf("://")
        return when {
            hasValidLeadingScheme(raw, schemeIdx) -> {
                val slashAfterAuthority = raw.indexOf('/', schemeIdx + 3)
                if (slashAfterAuthority < 0) raw.trimEnd('/') to ""
                else raw.substring(0, slashAfterAuthority + 1) to raw.substring(slashAfterAuthority + 1)
            }
            raw.startsWith("file:/", ignoreCase = true) -> raw.substring(0, 6) to raw.substring(6)
            raw.startsWith("/") -> "/" to raw.substring(1)
            else -> "" to raw
        }
    }

    fun normalizePath(raw: String): String {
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
