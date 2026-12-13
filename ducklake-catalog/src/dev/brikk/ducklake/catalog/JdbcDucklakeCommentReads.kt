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

import dev.brikk.ducklake.catalog.SnapshotRange.activeAt
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN_TAG
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TAG
import org.jooq.DSLContext
import org.jooq.impl.DSL

/**
 * Bounded table and column comment reads on the caller's consistent read context.
 *
 * Enforces explicit SQL `LIMIT` and `SUBSTRING(..., 1, cap + 1)` bounds, exact case- and
 * trailing-space-sensitive `key = 'comment'` matching, cumulative row and character budgets,
 * duplicate/NULL corruption detection, and per-page cancellation checks.
 */
internal class JdbcDucklakeCommentReads(
    private val ctx: DSLContext,
    private val metadata: MetadataQuery,
    private val limits: CommentReadLimits = CommentReadLimits.DEFAULT,
    private val checkActive: () -> Unit = {},
) {
    fun getTableComment(tableId: Long, snapshotId: Long): String? {
        checkActive()
        val maxChars = minOf(limits.maxCommentChars, limits.maxTotalTextChars)
        val tag = DUCKLAKE_TAG.`as`("tag")
        val commentValue = CatalogTagKeys.boundedTextField(ctx, tag.VALUE, maxChars, "comment_value")
        val query = ctx.select(commentValue)
            .from(tag)
            .where(tag.OBJECT_ID.eq(tableId))
            .and(CatalogTagKeys.equalsExact(ctx, tag.KEY, JdbcDucklakeTableDdl.COMMENT_TAG_KEY))
            .and(activeAt(tag, snapshotId))
            .limit(2)
        val rows = metadata.fetch(ctx, query) { r ->
            CatalogTagKeys.readBoundedText(r, commentValue, "ducklake_tag.value")
        }
        if (rows.size > 1) {
            corrupt(
                "Catalog corruption: multiple active table comment rows for " +
                    "table_id=$tableId at snapshot $snapshotId",
            )
        }
        val value = rows.firstOrNull() ?: return null
        if (value.length > maxChars) {
            budgetExceeded("Table comment for table $tableId exceeds the $maxChars character text budget")
        }
        return value
    }

    fun getColumnComments(tableId: Long, snapshotId: Long): Map<Long, String> {
        val result = LinkedHashMap<Long, String>()
        var totalRows = 0
        var totalTextChars = 0L
        var afterColumnId: Long? = null
        var hasMore = true
        while (hasMore) {
            checkActive()
            val remainingRows = limits.maxColumnComments - totalRows
            val pageLimit = minOf(limits.pageSize, remainingRows)
            val remainingChars = (limits.maxTotalTextChars.toLong() - totalTextChars).coerceAtLeast(0L)
            val sqlCellCap = minOf(limits.maxCommentChars.toLong(), remainingChars).toInt()
            val rows = fetchColumnCommentPage(tableId, snapshotId, afterColumnId, pageLimit, sqlCellCap)
            if (rows.isEmpty()) {
                hasMore = false
            } else {
                checkColumnCommentOrderAndProgress(rows, afterColumnId, tableId, snapshotId)
                if (remainingRows == 0 || rows.size > remainingRows) {
                    budgetExceeded(
                        "Column comments for table $tableId exceed the ${limits.maxColumnComments} row budget",
                    )
                }
                hasMore = rows.size > pageLimit
                val batch = if (hasMore) rows.subList(0, pageLimit) else rows
                for ((columnId, value) in batch) {
                    if (value != null) {
                        totalTextChars = chargeColumnCommentText(tableId, columnId, value, totalTextChars)
                        result[columnId] = value
                    }
                }
                totalRows += batch.size
                if (hasMore) {
                    afterColumnId = batch.last().first
                }
            }
        }
        return result
    }

    private fun fetchColumnCommentPage(
        tableId: Long,
        snapshotId: Long,
        afterColumnId: Long?,
        pageLimit: Int,
        sqlCellCap: Int,
    ): List<Pair<Long, String?>> {
        val ctag = DUCKLAKE_COLUMN_TAG.`as`("ctag")
        val commentValue = CatalogTagKeys.boundedTextField(ctx, ctag.VALUE, sqlCellCap, "comment_value")
        val seek = afterColumnId?.let { ctag.COLUMN_ID.gt(it) } ?: DSL.trueCondition()
        val query = ctx.select(ctag.COLUMN_ID, commentValue)
            .from(ctag)
            .where(ctag.TABLE_ID.eq(tableId))
            .and(CatalogTagKeys.equalsExact(ctx, ctag.KEY, JdbcDucklakeTableDdl.COMMENT_TAG_KEY))
            .and(activeAt(ctag, snapshotId))
            .and(seek)
            .orderBy(ctag.COLUMN_ID.asc().nullsFirst())
            .limit(pageLimit + 1)
        return metadata.fetch(ctx, query) { r ->
            val columnId = r.get(ctag.COLUMN_ID)
            if (columnId == null || columnId < 0) {
                corrupt(
                    "Catalog corruption: missing or negative column_id in ducklake_column_tag for " +
                        "table_id=$tableId at snapshot $snapshotId",
                )
            }
            columnId to CatalogTagKeys.readBoundedText(r, commentValue, "ducklake_column_tag.value")
        }
    }

    private fun checkColumnCommentOrderAndProgress(
        rows: List<Pair<Long, String?>>,
        afterColumnId: Long?,
        tableId: Long,
        snapshotId: Long,
    ) {
        if (afterColumnId != null && rows[0].first <= afterColumnId) {
            corrupt(
                "Catalog corruption: column comment page cursor did not advance past column_id=$afterColumnId " +
                    "(got ${rows[0].first}) for table_id=$tableId at snapshot $snapshotId",
            )
        }
        val dup = rows.zipWithNext().firstOrNull { (left, right) -> left.first >= right.first }
        if (dup != null) {
            corrupt(
                "Catalog corruption: duplicate or unordered active column comment for " +
                    "table_id=$tableId, column_id=${dup.first.first} at snapshot $snapshotId",
            )
        }
    }

    private fun chargeColumnCommentText(
        tableId: Long,
        columnId: Long,
        value: String,
        currentTextChars: Long,
    ): Long {
        if (value.length > limits.maxCommentChars) {
            budgetExceeded(
                "Column comment for table $tableId, column $columnId exceeds the " +
                    "${limits.maxCommentChars} character per-cell text budget",
            )
        }
        val updated = currentTextChars + value.length
        if (updated > limits.maxTotalTextChars) {
            budgetExceeded(
                "Column comments for table $tableId exceed the " +
                    "${limits.maxTotalTextChars} character cumulative text budget",
            )
        }
        return updated
    }

    private fun corrupt(message: String): Nothing = throw DucklakeCatalogCorruptionException(message)

    private fun budgetExceeded(message: String): Nothing = throw DucklakeInvalidOperationException(message)
}

/** Internal SQL paging and cumulative resource limits for bounded table and column comment reads. */
internal data class CommentReadLimits(
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    val maxColumnComments: Int = DEFAULT_MAX_COLUMN_COMMENTS,
    val maxCommentChars: Int = DEFAULT_MAX_COMMENT_CHARS,
    val maxTotalTextChars: Int = DEFAULT_MAX_TOTAL_TEXT_CHARS,
) {
    init {
        require(pageSize >= 1) { "pageSize must be positive" }
        require(maxColumnComments >= 1) { "maxColumnComments must be positive" }
        require(maxCommentChars >= 0) { "maxCommentChars must be nonnegative" }
        require(maxTotalTextChars >= 0) { "maxTotalTextChars must be nonnegative" }
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 256
        const val DEFAULT_MAX_COLUMN_COMMENTS = 65_536
        const val DEFAULT_MAX_COMMENT_CHARS = 65_536
        const val DEFAULT_MAX_TOTAL_TEXT_CHARS = 16_777_216
        val DEFAULT = CommentReadLimits()

        internal fun validateComment(label: String, comment: String?) {
            if (comment != null && comment.length > DEFAULT_MAX_COMMENT_CHARS) {
                throw DucklakeInvalidOperationException(
                    "$label length (${comment.length} chars) exceeds the $DEFAULT_MAX_COMMENT_CHARS character limit",
                )
            }
        }
    }
}
