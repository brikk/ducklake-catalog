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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN_MAPPING
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_NAME_MAPPING
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.impl.DSL
import java.util.Collections

/**
 * SQL-bounded keyset queries for column-mapping headers (`ducklake_column_mapping`) and
 * name-mapping rows (`ducklake_name_mapping`) by explicit `mapping_id` sets. Neither table carries
 * snapshot bounds, so mappings referenced by both active and retired data files remain resolvable.
 * Shared by legacy 1.0/0.4 [JdbcDucklakeCatalog] reads and final-1.1 [Spec11PlanningMetadata]
 * reads; callers validate format admission, session ownership and layout before invoking these
 * queries.
 */
internal class JdbcDucklakeNameMapByIdQueries(private val ctx: DSLContext) {
    private class CumulativeBudget(
        val maxRows: Int,
        val maxTextChars: Int,
    ) {
        var totalRows: Int = 0
        var totalTextChars: Long = 0L
    }

    fun nameMaps(
        mappingIds: Collection<Long>,
        maxRows: Int = MAX_NONPAGED_ROWS,
        maxTextChars: Int = MAX_NONPAGED_TEXT,
    ): Map<Long, Map<Long, String>> {
        val n = DUCKLAKE_NAME_MAPPING.`as`("n")
        val filter = n.IS_PARTITION.isFalse.or(n.IS_PARTITION.isNull)
        val result: MutableMap<Long, MutableMap<Long, String>> = linkedMapOf()
        val budget = CumulativeBudget(maxRows, maxTextChars)
        drainBoundedBatches<DucklakeNameMappingPageEntry, DucklakeNameMappingCursor>(
            ids = mappingIds,
            budget = budget,
            rowBudgetMessage = "Name-map lookup exceeds the $maxRows row budget; use getNameMappingsByIdsPage",
            fetchSlice = { batch, after, limit, sqlCellCap ->
                fetchNameMappingSlice(batch, after, limit, sqlCellCap, filter)
            },
            cursorOf = { it.cursor },
            textOf = { it.row.sourceName },
            consume = { entry ->
                result.getOrPut(entry.cursor.mappingId) { linkedMapOf() }[entry.row.targetFieldId] =
                    entry.row.sourceName
            },
        )
        return result
    }

    fun partitionNameMaps(
        mappingIds: Collection<Long>,
        maxRows: Int = MAX_NONPAGED_ROWS,
        maxTextChars: Int = MAX_NONPAGED_TEXT,
    ): Map<Long, Map<Long, String>> {
        val n = DUCKLAKE_NAME_MAPPING.`as`("n")
        val filter = n.PARENT_COLUMN.isNull.and(n.IS_PARTITION.isTrue)
        val result: MutableMap<Long, MutableMap<Long, String>> = linkedMapOf()
        val budget = CumulativeBudget(maxRows, maxTextChars)
        drainBoundedBatches<DucklakeNameMappingPageEntry, DucklakeNameMappingCursor>(
            ids = mappingIds,
            budget = budget,
            rowBudgetMessage = "Partition name-map lookup exceeds the $maxRows row budget; " +
                "use getNameMappingsByIdsPage",
            fetchSlice = { batch, after, limit, sqlCellCap ->
                fetchNameMappingSlice(batch, after, limit, sqlCellCap, filter)
            },
            cursorOf = { it.cursor },
            textOf = { it.row.sourceName },
            consume = { entry ->
                result.getOrPut(entry.cursor.mappingId) { linkedMapOf() }[entry.row.targetFieldId] =
                    entry.row.sourceName
            },
        )
        return result
    }

    fun nameMapsByIds(
        mappingIds: Collection<Long>,
        maxRows: Int = MAX_NONPAGED_ROWS,
        maxTextChars: Int = MAX_NONPAGED_TEXT,
    ): Map<Long, DucklakeResolvedNameMap> {
        val sortedIds = mappingIds.distinct().sorted()
        if (sortedIds.isEmpty()) return emptyMap()
        val budget = CumulativeBudget(maxRows, maxTextChars)
        val headers: MutableMap<Long, DucklakeColumnMapping> = linkedMapOf()
        val columnNamesById: MutableMap<Long, MutableMap<Long, String>> = linkedMapOf()
        val partitionNamesById: MutableMap<Long, MutableMap<Long, String>> = linkedMapOf()

        // Phase 1: resolve present column-mapping headers (distinguishes registered empty mappings
        // from missing IDs and validates mapping type before reading entries).
        drainBoundedBatches<DucklakeColumnMapping, Long>(
            ids = sortedIds,
            budget = budget,
            rowBudgetMessage = "Name-map lookup exceeds the $maxRows row budget; " +
                "use getColumnMappingsByIdsPage and getNameMappingsByIdsPage",
            fetchSlice = { batch, after, limit, sqlCellCap ->
                fetchColumnMappingSlice(batch, after, limit, sqlCellCap)
            },
            cursorOf = { it.mappingId },
            textOf = { it.type },
            consume = { mapping ->
                if (mapping.type != MAP_BY_NAME) {
                    throw DucklakeInvalidOperationException("Unsupported column mapping type: ${mapping.type}")
                }
                headers[mapping.mappingId] = mapping
                columnNamesById[mapping.mappingId] = linkedMapOf()
                partitionNamesById[mapping.mappingId] = linkedMapOf()
            },
        )
        if (headers.isEmpty()) return emptyMap()

        // Phase 2: drain all name-mapping rows for present mappings under the same cumulative
        // row and text budget (never resetting across phases or ID batches).
        drainBoundedBatches<DucklakeNameMappingPageEntry, DucklakeNameMappingCursor>(
            ids = headers.keys,
            budget = budget,
            rowBudgetMessage = "Name-map lookup exceeds the $maxRows row budget; " +
                "use getColumnMappingsByIdsPage and getNameMappingsByIdsPage",
            fetchSlice = { batch, after, limit, sqlCellCap ->
                fetchNameMappingSlice(batch, after, limit, sqlCellCap, DSL.trueCondition())
            },
            cursorOf = { it.cursor },
            textOf = { it.row.sourceName },
            consume = { entry ->
                val mappingId = entry.cursor.mappingId
                val row = entry.row
                if (row.isPartition == true) {
                    if (row.parentMappingColumnId == null) {
                        partitionNamesById.getValue(mappingId)[row.targetFieldId] = row.sourceName
                    }
                } else {
                    columnNamesById.getValue(mappingId)[row.targetFieldId] = row.sourceName
                }
            },
        )

        val resolved: MutableMap<Long, DucklakeResolvedNameMap> = linkedMapOf()
        for ((mappingId, header) in headers) {
            val cols = columnNamesById.getValue(mappingId)
            val parts = partitionNamesById.getValue(mappingId)
            resolved[mappingId] = DucklakeResolvedNameMap(
                mappingId = mappingId,
                tableId = header.tableId,
                type = header.type,
                columnNames = if (cols.isEmpty()) emptyMap() else Collections.unmodifiableMap(cols),
                partitionNames = if (parts.isEmpty()) emptyMap() else Collections.unmodifiableMap(parts),
            )
        }
        return resolved
    }

    fun columnMappingsByIdsPage(
        mappingIds: Collection<Long>,
        afterMappingId: Long?,
        limit: Int,
    ): List<DucklakeColumnMapping> {
        val ids = mappingIds.distinct().sorted().let { sorted ->
            if (afterMappingId == null) sorted else sorted.filter { it > afterMappingId }
        }
        if (ids.isEmpty()) return emptyList()
        val textMaximum = textLimit(limit)
        val fetched = fetchColumnMappingSlice(ids, afterMappingId, limit, textMaximum)
        if (fetched.any { it.type.length > textMaximum }) {
            throw DucklakeInvalidOperationException("Metadata page text exceeds the per-cell text budget")
        }
        return fetched.take(limit)
    }

    fun nameMappingsByIdsPage(
        mappingIds: Collection<Long>,
        after: DucklakeNameMappingCursor?,
        limit: Int,
    ): List<DucklakeNameMappingPageEntry> {
        val ids = mappingIds.distinct().sorted().let { sorted ->
            if (after == null) sorted else sorted.filter { it >= after.mappingId }
        }
        if (ids.isEmpty()) return emptyList()
        val textMaximum = textLimit(limit)
        val fetched = fetchNameMappingSlice(ids, after, limit, textMaximum, DSL.trueCondition())
        if (fetched.any { it.row.sourceName.length > textMaximum }) {
            throw DucklakeInvalidOperationException("Metadata page text exceeds the per-cell text budget")
        }
        return fetched.take(limit)
    }

    private fun <T, C> drainBoundedBatches(
        ids: Collection<Long>,
        budget: CumulativeBudget,
        rowBudgetMessage: String,
        fetchSlice: (batch: List<Long>, after: C?, limit: Int, sqlCellCap: Int) -> List<T>,
        cursorOf: (T) -> C,
        textOf: (T) -> String,
        consume: (T) -> Unit,
    ) {
        val sortedIds = ids.distinct().sorted()
        if (sortedIds.isEmpty()) return
        for (batch in sortedIds.chunked(ID_LOOKUP_BATCH_SIZE)) {
            var after: C? = null
            var hasMore = true
            while (hasMore) {
                val remainingRows = budget.maxRows - budget.totalRows
                val pageLimit = minOf(NONPAGED_SQL_PAGE_SIZE, remainingRows)
                val remainingText = (budget.maxTextChars.toLong() - budget.totalTextChars).coerceAtLeast(0L)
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
                        budget.totalTextChars =
                            chargeTextBudget(textOf(item), budget.totalTextChars, budget.maxTextChars)
                        consume(item)
                    }
                    budget.totalRows += page.size
                    if (hasMore) after = cursorOf(page.last())
                }
            }
        }
    }

    private fun fetchColumnMappingSlice(
        ids: List<Long>,
        afterMappingId: Long?,
        limit: Int,
        sqlCellCap: Int,
    ): List<DucklakeColumnMapping> {
        val cm = DUCKLAKE_COLUMN_MAPPING.`as`("cm")
        val type = DSL.substring(cm.TYPE, 1, sqlCellCap + 1).`as`("mapping_type")
        val seek = afterMappingId?.let { cm.MAPPING_ID.gt(it) } ?: DSL.trueCondition()
        val rows = ctx.select(cm.MAPPING_ID, cm.TABLE_ID, type)
            .from(cm)
            .where(cm.MAPPING_ID.`in`(ids))
            .and(seek)
            .orderBy(cm.MAPPING_ID)
            .limit(limit + 1)
            .fetch { r ->
                val mappingId = id(r, cm.MAPPING_ID)
                val tableId = id(r, cm.TABLE_ID)
                val rawType = r.get(type) ?: corrupt("NULL required type")
                DucklakeColumnMapping(mappingId, tableId, rawType)
            }
        if (rows.zipWithNext().any { (left, right) -> left.mappingId == right.mappingId }) {
            corrupt("Duplicate column-mapping page cursor")
        }
        return rows
    }

    private fun fetchNameMappingSlice(
        ids: List<Long>,
        after: DucklakeNameMappingCursor?,
        limit: Int,
        sqlCellCap: Int,
        filter: Condition,
    ): List<DucklakeNameMappingPageEntry> {
        val n = DUCKLAKE_NAME_MAPPING.`as`("n")
        val sourceName = DSL.substring(n.SOURCE_NAME, 1, sqlCellCap + 1).`as`("source_name")
        val seek = after?.let {
            n.MAPPING_ID.gt(it.mappingId)
                .or(n.MAPPING_ID.eq(it.mappingId).and(n.COLUMN_ID.gt(it.mappingColumnId)))
        } ?: DSL.trueCondition()
        val entries = ctx.select(n.MAPPING_ID, n.COLUMN_ID, sourceName, n.TARGET_FIELD_ID, n.PARENT_COLUMN, n.IS_PARTITION)
            .from(n)
            .where(n.MAPPING_ID.`in`(ids))
            .and(filter)
            .and(seek)
            .orderBy(n.MAPPING_ID, n.COLUMN_ID)
            .limit(limit + 1)
            .fetch { r ->
                val mappingId = id(r, n.MAPPING_ID)
                val columnId = id(r, n.COLUMN_ID)
                val rawSourceName = r.get(sourceName) ?: corrupt("NULL required source_name")
                val targetFieldId = id(r, n.TARGET_FIELD_ID)
                val parentColumnId = optionalId(r, n.PARENT_COLUMN)
                val isPartition = r.get(n.IS_PARTITION)
                DucklakeNameMappingPageEntry(
                    DucklakeNameMappingCursor(mappingId, columnId),
                    DucklakeNameMappingRow(columnId, rawSourceName, targetFieldId, parentColumnId, isPartition),
                )
            }
        if (entries.zipWithNext().any { (left, right) -> left.cursor == right.cursor }) {
            corrupt("Duplicate name-mapping page cursor")
        }
        return entries
    }

    private fun chargeTextBudget(value: String, currentChars: Long, maxTextChars: Int): Long {
        if (value.length > Spec11ReadMetadataQueries.MAX_TEXT) {
            throw DucklakeInvalidOperationException("Name-mapping metadata text exceeds the per-cell text budget")
        }
        val updated = currentChars + value.length
        if (updated > maxTextChars) {
            throw DucklakeInvalidOperationException(
                "Name-mapping metadata text exceeds the $maxTextChars character cumulative text budget",
            )
        }
        return updated
    }

    private fun textLimit(limit: Int): Int =
        minOf(Spec11ReadMetadataQueries.MAX_TEXT, MAX_PAGE_TEXT / (limit + 1))

    private fun id(row: Record, field: Field<Long>): Long =
        nonNegative(row.get(field) ?: corrupt("NULL required ${field.name}"))

    private fun optionalId(row: Record, field: Field<Long>): Long? = row.get(field)?.let(::nonNegative)

    private fun nonNegative(value: Long): Long =
        value.also { if (it < 0) corrupt("Negative metadata page identity") }

    private fun corrupt(detail: String): Nothing = throw DucklakeCatalogCorruptionException(detail)

    companion object {
        const val MAX_PAGE_SIZE = 1024
        const val MAX_ID_BATCH_SIZE = 1024
        const val ID_LOOKUP_BATCH_SIZE = 512
        const val NONPAGED_SQL_PAGE_SIZE = 512
        const val MAX_NONPAGED_ROWS = 16_384
        const val MAX_NONPAGED_TEXT = 16_777_216
        const val MAP_BY_NAME = "map_by_name"
        private const val MAX_PAGE_TEXT = 16_777_216

        fun requireColumnMappingPageArgs(
            mappingIds: Collection<Long>,
            afterMappingId: Long?,
            limit: Int,
        ) {
            require(limit in 1..MAX_PAGE_SIZE) {
                "Column-mapping page requires limit in 1..$MAX_PAGE_SIZE"
            }
            require(mappingIds.size <= MAX_ID_BATCH_SIZE && mappingIds.all { it >= 0 }) {
                "Column-mapping page requires at most $MAX_ID_BATCH_SIZE nonnegative mapping IDs"
            }
            require(afterMappingId == null || afterMappingId >= 0) {
                "Negative column mapping cursor"
            }
        }

        fun requireNameMappingPageArgs(
            mappingIds: Collection<Long>,
            after: DucklakeNameMappingCursor?,
            limit: Int,
        ) {
            require(limit in 1..MAX_PAGE_SIZE) {
                "Name-mapping page requires limit in 1..$MAX_PAGE_SIZE"
            }
            require(mappingIds.size <= MAX_ID_BATCH_SIZE && mappingIds.all { it >= 0 }) {
                "Name-mapping page requires at most $MAX_ID_BATCH_SIZE nonnegative mapping IDs"
            }
            require(after == null || (after.mappingId >= 0 && after.mappingColumnId >= 0)) {
                "Negative name mapping cursor"
            }
        }
    }
}
