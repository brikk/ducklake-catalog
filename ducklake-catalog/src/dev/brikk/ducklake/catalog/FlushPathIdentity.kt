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
import org.jooq.impl.DSL

/**
 * Pure path normalization, local `file:` URI comparison identity, and bounded SQL path-alias
 * predicates shared by [FlushInlinedPathValidator] and [FlushInlinedSiblingPathResolver].
 */
internal object FlushPathIdentity {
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
        val posix = localComparisonIdentity(norm)
        if (!posix.startsWith("/")) return listOf(norm)
        val variants = linkedSetOf(posix, "file:$posix", "file://$posix", "file://localhost$posix")
        if (posix == "/") variants.add("file://localhost")
        variants.add(norm)
        return variants.toList()
    }

    fun remoteFileAuthorityPrefixes(identities: Iterable<String>): Set<String> {
        val prefixes = LinkedHashSet<String>()
        for (id in identities) {
            if (!id.startsWith("file://")) continue
            val (prefix, _) = splitAbsolutePrefix(id)
            if (prefix.isNotEmpty()) {
                val lower = prefix.lowercase()
                prefixes.add(lower)
                prefixes.add(lower.trimEnd('/'))
            }
        }
        return prefixes
    }

    fun mixedCaseFileUriCondition(
        pathField: Field<String?>,
        remoteFilePrefixes: Set<String> = emptySet(),
    ): Condition {
        val scheme5 = DSL.substring(pathField, 1, 5)
        val host17 = DSL.substring(pathField, 1, 17)
        val host16 = DSL.substring(pathField, 1, 16)
        var cond: Condition = DSL.lower(scheme5).eq("file:").and(scheme5.ne("file:"))
            .or(DSL.lower(host17).eq("file://localhost/").and(host17.ne("file://localhost/")))
            .or(DSL.lower(host16).eq("file://localhost").and(host16.ne("file://localhost")))
        for (lowerPrefix in remoteFilePrefixes) {
            val slice = DSL.substring(pathField, 1, lowerPrefix.length)
            cond = cond.or(DSL.lower(slice).eq(lowerPrefix).and(slice.ne(lowerPrefix)))
        }
        return cond
    }

    fun nonCanonicalPathCondition(pathField: Field<String?>): Condition {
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

    fun splitAbsolutePrefix(raw: String): Pair<String, String> {
        val schemeIdx = raw.indexOf("://")
        return when {
            schemeIdx > 0 -> {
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
