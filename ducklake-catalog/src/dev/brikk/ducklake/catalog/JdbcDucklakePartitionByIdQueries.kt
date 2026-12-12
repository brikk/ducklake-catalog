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
 * SQL-bounded keyset pages for partition specs (by `partition_id`) and file partition values (by
 * `data_file_id`) without an active-at snapshot filter so retired specs and retired/deleted data
 * files remain resolvable for CDC. Shared by legacy 1.0/0.4 [JdbcDucklakeCatalog] reads and
 * final-1.1 [Spec11PlanningMetadata] reads; callers validate format admission, session ownership
 * and layout before invoking these queries.
 */
internal class JdbcDucklakePartitionByIdQueries(
    private val ctx: DSLContext,
    private val metadata: MetadataQuery,
) {
    fun partitionFieldsByIdsPage(
        tableId: Long,
        partitionIds: Collection<Long>,
        after: DucklakePartitionFieldCursor?,
        limit: Int,
    ): List<DucklakePartitionFieldPageEntry> {
        val ids = partitionIds.distinct().sorted()
        if (ids.isEmpty()) return emptyList()
        val textMaximum = textLimit(limit)
        val p = DUCKLAKE_PARTITION_INFO.`as`("p")
        val f = DUCKLAKE_PARTITION_COLUMN.`as`("f")
        val transform = DSL.substring(f.TRANSFORM, 1, textMaximum + 1).`as`("partition_transform")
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
        val entries = metadata.fetch(ctx, query) { r ->
            val rawTransform = r.get(transform)
            if (rawTransform != null && rawTransform.length > textMaximum) {
                throw DucklakeInvalidOperationException("Metadata page text exceeds the per-cell text budget")
            }
            val partitionId = id(r, p.PARTITION_ID)
            val rowTableId = id(r, p.TABLE_ID)
            if (rowTableId != tableId) corrupt("Partition field table_id disagrees with requested scope")
            val keyIndex = index(id(r, f.PARTITION_KEY_INDEX))
            val columnId = id(r, f.COLUMN_ID)
            val parsed = DucklakePartitionTransform.parseCatalogTransform(rawTransform ?: corrupt("NULL required transform"))
            val arity = if (parsed.arity.isPresent) parsed.arity.asInt else null
            DucklakePartitionFieldPageEntry(
                DucklakePartitionFieldCursor(partitionId, keyIndex),
                rowTableId,
                DucklakePartitionField(keyIndex, columnId, parsed.transform, arity),
            )
        }
        if (entries.zipWithNext().any { (left, right) -> left.cursor == right.cursor }) {
            corrupt("Duplicate partition-field page cursor")
        }
        return entries.take(limit)
    }

    fun filePartitionValuesByFileIdsPage(
        tableId: Long,
        dataFileIds: Collection<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue> {
        val ids = dataFileIds.distinct().sorted()
        if (ids.isEmpty()) return emptyList()
        val textMaximum = textLimit(limit)
        val p = DUCKLAKE_FILE_PARTITION_VALUE.`as`("p")
        val f = DUCKLAKE_DATA_FILE.`as`("f")
        val value = DSL.substring(p.PARTITION_VALUE, 1, textMaximum + 1).`as`("partition_value")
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
            .and(seek)
            .orderBy(p.DATA_FILE_ID, p.PARTITION_KEY_INDEX)
            .limit(limit + 1)
        val entries = metadata.fetch(ctx, query) { r ->
            val rawValue = r.get(value)
            if (rawValue != null && rawValue.length > textMaximum) {
                throw DucklakeInvalidOperationException("Metadata page text exceeds the per-cell text budget")
            }
            val dataFileId = id(r, p.DATA_FILE_ID)
            val partitionId = id(r, f.PARTITION_ID)
            val keyIndex = index(id(r, p.PARTITION_KEY_INDEX))
            DucklakeFilePartitionValue(dataFileId, keyIndex, rawValue, partitionId)
        }
        if (entries.zipWithNext().any { (left, right) ->
                left.dataFileId == right.dataFileId && left.partitionKeyIndex == right.partitionKeyIndex
            }
        ) {
            corrupt("Duplicate file-partition-value page cursor")
        }
        return entries.take(limit)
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
