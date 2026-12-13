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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_PARTITION_VALUE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_INFO
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.impl.DSL

/**
 * SQL-bounded keyset queries for partition specs (by `partition_id`) and file partition values (by
 * `data_file_id`) without an active-at snapshot filter so retired specs and retired/deleted data
 * files remain resolvable for CDC. Shared by legacy 1.0/0.4 [JdbcDucklakeCatalog] reads and
 * final-1.1 [Spec11PlanningMetadata] reads; callers validate format admission, session ownership
 * and layout before invoking these queries.
 */
internal class JdbcDucklakePartitionByIdQueries(
    private val ctx: DSLContext,
    private val metadata: MetadataQuery,
) {
    private data class RawPartitionFieldRow(
        val cursor: DucklakePartitionFieldCursor,
        val tableId: Long,
        val columnId: Long,
        val rawTransform: String,
    )

    fun partitionSpecsByIds(
        tableId: Long,
        partitionIds: Collection<Long>,
        maxRows: Int = MAX_NONPAGED_ROWS,
        maxTextChars: Int = MAX_NONPAGED_TEXT,
    ): List<DucklakePartitionSpec> {
        val fieldsByPartition: MutableMap<Long, MutableList<DucklakePartitionField>> = linkedMapOf()
        val tableIdByPartition: MutableMap<Long, Long> = mutableMapOf()
        drainBoundedBatches<RawPartitionFieldRow, DucklakePartitionFieldCursor>(
            ids = partitionIds,
            maxRows = maxRows,
            maxTextChars = maxTextChars,
            rowBudgetMessage = "Partition-spec lookup exceeds the $maxRows row budget; use getPartitionFieldsByIdsPage",
            fetchSlice = { batch, after, limit, sqlCellCap ->
                fetchPartitionFieldSlice(tableId, batch, after, limit, sqlCellCap)
            },
            cursorOf = { it.cursor },
            textOf = { it.rawTransform },
            consume = { row ->
                val parsed = DucklakePartitionTransform.parseCatalogTransform(row.rawTransform)
                val arity = if (parsed.arity.isPresent) parsed.arity.asInt else null
                val partitionId = row.cursor.partitionId
                tableIdByPartition[partitionId] = row.tableId
                fieldsByPartition.getOrPut(partitionId) { mutableListOf() }
                    .add(DucklakePartitionField(row.cursor.partitionKeyIndex, row.columnId, parsed.transform, arity))
            },
        )
        val specs: MutableList<DucklakePartitionSpec> = mutableListOf()
        for ((partitionId, fields) in fieldsByPartition) {
            specs.add(DucklakePartitionSpec(partitionId, tableIdByPartition.getValue(partitionId), fields))
        }
        return specs
    }

    fun partitionFieldsByIdsPage(
        tableId: Long,
        partitionIds: Collection<Long>,
        after: DucklakePartitionFieldCursor?,
        limit: Int,
    ): List<DucklakePartitionFieldPageEntry> {
        val ids = partitionIds.distinct().sorted()
        if (ids.isEmpty()) return emptyList()
        val textMaximum = textLimit(limit)
        val fetched = fetchPartitionFieldSlice(tableId, ids, after, limit, textMaximum)
        if (fetched.any { it.rawTransform.length > textMaximum }) {
            throw DucklakeInvalidOperationException("Metadata page text exceeds the per-cell text budget")
        }
        return fetched.take(limit).map { row ->
            val parsed = DucklakePartitionTransform.parseCatalogTransform(row.rawTransform)
            val arity = if (parsed.arity.isPresent) parsed.arity.asInt else null
            DucklakePartitionFieldPageEntry(
                row.cursor,
                row.tableId,
                DucklakePartitionField(row.cursor.partitionKeyIndex, row.columnId, parsed.transform, arity),
            )
        }
    }

    fun filePartitionValuesByFileIds(
        tableId: Long,
        dataFileIds: Collection<Long>,
        maxRows: Int = MAX_NONPAGED_ROWS,
        maxTextChars: Int = MAX_NONPAGED_TEXT,
    ): Map<Long, List<DucklakeFilePartitionValue>> {
        val result: MutableMap<Long, MutableList<DucklakeFilePartitionValue>> = linkedMapOf()
        drainBoundedBatches<DucklakeFilePartitionValue, DucklakeFilePartitionCursor>(
            ids = dataFileIds,
            maxRows = maxRows,
            maxTextChars = maxTextChars,
            rowBudgetMessage = "File-partition-value lookup exceeds the $maxRows row budget; " +
                "use getFilePartitionValuesByFileIdsPage",
            fetchSlice = { batch, after, limit, sqlCellCap ->
                fetchFilePartitionValueSlice(tableId, batch, after, limit, sqlCellCap)
            },
            cursorOf = { DucklakeFilePartitionCursor(it.dataFileId, it.partitionKeyIndex) },
            textOf = { it.partitionValue },
            consume = { entry ->
                result.getOrPut(entry.dataFileId) { mutableListOf() }.add(entry)
            },
        )
        return result
    }

    private fun <T, C> drainBoundedBatches(
        ids: Collection<Long>,
        maxRows: Int,
        maxTextChars: Int,
        rowBudgetMessage: String,
        fetchSlice: (batch: List<Long>, after: C?, limit: Int, sqlCellCap: Int) -> List<T>,
        cursorOf: (T) -> C,
        textOf: (T) -> String?,
        consume: (T) -> Unit,
    ) {
        val sortedIds = ids.distinct().sorted()
        if (sortedIds.isEmpty()) return
        var totalRows = 0
        var totalTextChars = 0L
        for (batch in sortedIds.chunked(ID_LOOKUP_BATCH_SIZE)) {
            var after: C? = null
            var hasMore = true
            while (hasMore) {
                val remainingRows = maxRows - totalRows
                val pageLimit = minOf(NONPAGED_SQL_PAGE_SIZE, remainingRows)
                val remainingText = (maxTextChars.toLong() - totalTextChars).coerceAtLeast(0L)
                val sqlCellCap = minOf(Spec11ReadMetadataQueries.MAX_TEXT.toLong(), remainingText).toInt()
                val fetched = fetchSlice(batch, after, pageLimit, sqlCellCap)
                if (fetched.isEmpty()) {
                    hasMore = false
                } else {
                    if (remainingRows == 0 || fetched.size > remainingRows) {
                        throw DucklakeInvalidOperationException(rowBudgetMessage)
                    }
                    hasMore = fetched.size > pageLimit
                    val page = if (hasMore) fetched.subList(0, pageLimit) else fetched
                    page.forEach { item ->
                        totalTextChars = chargeTextBudget(textOf(item), totalTextChars, maxTextChars)
                        consume(item)
                    }
                    totalRows += page.size
                    if (hasMore) after = cursorOf(page.last())
                }
            }
        }
    }

    fun filePartitionValuesByFileIdsPage(
        tableId: Long,
        dataFileIds: Collection<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
        activeSnapshot: Long? = null,
        preserveMissingPartitionId: Boolean = false,
    ): List<DucklakeFilePartitionValue> {
        val ids = dataFileIds.distinct().sorted()
        if (ids.isEmpty()) return emptyList()
        val textMaximum = textLimit(limit)
        val fetched = fetchFilePartitionValueSlice(
            tableId, ids, after, limit, textMaximum, activeSnapshot, preserveMissingPartitionId,
        )
        if (fetched.any { (it.partitionValue?.length ?: 0) > textMaximum }) {
            throw DucklakeInvalidOperationException("Metadata page text exceeds the per-cell text budget")
        }
        return fetched.take(limit)
    }

    private fun fetchPartitionFieldSlice(
        tableId: Long,
        ids: List<Long>,
        after: DucklakePartitionFieldCursor?,
        limit: Int,
        sqlCellCap: Int,
    ): List<RawPartitionFieldRow> {
        val p = DUCKLAKE_PARTITION_INFO.`as`("p")
        val f = DUCKLAKE_PARTITION_COLUMN.`as`("f")
        val transform = DSL.substring(f.TRANSFORM, 1, sqlCellCap + 1).`as`("partition_transform")
        val seek = after?.let {
            p.PARTITION_ID.gt(it.partitionId)
                .or(p.PARTITION_ID.eq(it.partitionId).and(f.PARTITION_KEY_INDEX.gt(it.partitionKeyIndex.toLong())))
        } ?: DSL.trueCondition()
        val query = ctx.select(p.PARTITION_ID, p.TABLE_ID, f.PARTITION_KEY_INDEX, f.COLUMN_ID, transform)
            .from(p)
            .innerJoin(f)
            .on(p.PARTITION_ID.eq(f.PARTITION_ID))
            .and(p.TABLE_ID.eq(f.TABLE_ID))
            .where(p.TABLE_ID.eq(tableId))
            .and(p.PARTITION_ID.`in`(ids))
            .and(f.TABLE_ID.eq(tableId))
            .and(f.PARTITION_ID.`in`(ids))
            .and(seek)
            .orderBy(p.PARTITION_ID, f.PARTITION_KEY_INDEX)
            .limit(limit + 1)
        val rows = metadata.fetch(ctx, query) { r ->
            val partitionId = id(r, p.PARTITION_ID)
            val rowTableId = id(r, p.TABLE_ID)
            if (rowTableId != tableId) corrupt("Partition field table_id disagrees with requested scope")
            val keyIndex = index(id(r, f.PARTITION_KEY_INDEX))
            val columnId = id(r, f.COLUMN_ID)
            val rawTransform = r.get(transform) ?: corrupt("NULL required transform")
            RawPartitionFieldRow(DucklakePartitionFieldCursor(partitionId, keyIndex), rowTableId, columnId, rawTransform)
        }
        if (rows.zipWithNext().any { (left, right) -> left.cursor == right.cursor }) {
            corrupt("Duplicate partition-field page cursor")
        }
        return rows
    }

    @Suppress("LongParameterList")
    private fun fetchFilePartitionValueSlice(
        tableId: Long,
        ids: List<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
        sqlCellCap: Int,
        activeSnapshot: Long? = null,
        preserveMissingPartitionId: Boolean = false,
    ): List<DucklakeFilePartitionValue> {
        val p = DUCKLAKE_FILE_PARTITION_VALUE.`as`("p")
        val f = DUCKLAKE_DATA_FILE.`as`("f")
        val value = DSL.substring(p.PARTITION_VALUE, 1, sqlCellCap + 1).`as`("partition_value")
        val seek = after?.let {
            p.DATA_FILE_ID.gt(it.dataFileId)
                .or(p.DATA_FILE_ID.eq(it.dataFileId).and(p.PARTITION_KEY_INDEX.gt(it.partitionKeyIndex.toLong())))
        } ?: DSL.trueCondition()
        val query = ctx.select(p.DATA_FILE_ID, f.PARTITION_ID, p.PARTITION_KEY_INDEX, value)
            .from(p)
            .innerJoin(f)
            .on(p.DATA_FILE_ID.eq(f.DATA_FILE_ID))
            .and(p.TABLE_ID.eq(f.TABLE_ID))
            .where(p.TABLE_ID.eq(tableId))
            .and(p.DATA_FILE_ID.`in`(ids))
            .and(f.TABLE_ID.eq(tableId))
            .and(f.DATA_FILE_ID.`in`(ids))
            .and(activeSnapshot?.let { SnapshotRange.activeAt(f, it) } ?: DSL.noCondition())
            .and(seek)
            .orderBy(p.DATA_FILE_ID, p.PARTITION_KEY_INDEX.asc().nullsFirst())
            .limit(limit + 1)
        val entries = metadata.fetch(ctx, query) { r ->
            val dataFileId = id(r, p.DATA_FILE_ID)
            val partitionId = if (preserveMissingPartitionId && r.get(f.PARTITION_ID) == null) null else id(r, f.PARTITION_ID)
            val keyIndex = index(id(r, p.PARTITION_KEY_INDEX))
            DucklakeFilePartitionValue(dataFileId, keyIndex, r.get(value), partitionId)
        }
        if (entries.zipWithNext().any { (left, right) ->
                left.dataFileId == right.dataFileId && left.partitionKeyIndex == right.partitionKeyIndex
            }
        ) {
            corrupt("Duplicate file-partition-value page cursor")
        }
        return entries
    }

    private fun chargeTextBudget(value: String?, currentChars: Long, maxTextChars: Int): Long {
        if (value == null) return currentChars
        if (value.length > Spec11ReadMetadataQueries.MAX_TEXT) {
            throw DucklakeInvalidOperationException("Partition metadata text exceeds the per-cell text budget")
        }
        val updated = currentChars + value.length
        if (updated > maxTextChars) {
            throw DucklakeInvalidOperationException(
                "Partition metadata text exceeds the $maxTextChars character cumulative text budget",
            )
        }
        return updated
    }

    private fun textLimit(limit: Int): Int =
        minOf(Spec11ReadMetadataQueries.MAX_TEXT, MAX_PAGE_TEXT / (limit + 1))

    private fun id(row: Record, field: Field<Long>): Long =
        nonNegative(row.get(field) ?: corrupt("NULL required ${field.name}"))

    private fun nonNegative(value: Long): Long =
        value.also { if (it < 0) corrupt("Negative metadata page identity") }

    private fun index(value: Long): Int =
        if (value <= Int.MAX_VALUE) value.toInt() else corrupt("Partition key index overflow")

    private fun corrupt(detail: String): Nothing = throw DucklakeCatalogCorruptionException(detail)

    companion object {
        const val MAX_PAGE_SIZE = 1024
        const val MAX_ID_BATCH_SIZE = 1024
        const val ID_LOOKUP_BATCH_SIZE = 512
        const val NONPAGED_SQL_PAGE_SIZE = 512
        const val MAX_NONPAGED_ROWS = 16_384
        const val MAX_NONPAGED_TEXT = 16_777_216
        private const val MAX_PAGE_TEXT = 16_777_216

        fun requirePartitionFieldPageArgs(
            tableId: Long,
            partitionIds: Collection<Long>,
            after: DucklakePartitionFieldCursor?,
            limit: Int,
        ) {
            require(limit in 1..MAX_PAGE_SIZE && tableId >= 0) {
                "Partition-field page requires limit in 1..$MAX_PAGE_SIZE and nonnegative table ID"
            }
            require(partitionIds.size <= MAX_ID_BATCH_SIZE && partitionIds.all { it >= 0 }) {
                "Partition-field page requires at most $MAX_ID_BATCH_SIZE nonnegative partition IDs"
            }
            require(after == null || (after.partitionId >= 0 && after.partitionKeyIndex >= 0)) {
                "Negative partition field cursor"
            }
        }

        fun requireFilePartitionValuePageArgs(
            tableId: Long,
            dataFileIds: Collection<Long>,
            after: DucklakeFilePartitionCursor?,
            limit: Int,
        ) {
            require(limit in 1..MAX_PAGE_SIZE && tableId >= 0) {
                "File-partition-value page requires limit in 1..$MAX_PAGE_SIZE and nonnegative table ID"
            }
            require(dataFileIds.size <= MAX_ID_BATCH_SIZE && dataFileIds.all { it >= 0 }) {
                "File-partition-value page requires at most $MAX_ID_BATCH_SIZE nonnegative data file IDs"
            }
            require(after == null || (after.dataFileId >= 0 && after.partitionKeyIndex >= 0)) {
                "Negative file partition cursor"
            }
        }
    }
}
