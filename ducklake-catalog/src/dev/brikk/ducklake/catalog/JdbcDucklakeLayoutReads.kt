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
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_PARTITION_VALUE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_NAME_MAPPING
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_INFO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SORT_EXPRESSION
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SORT_INFO
import org.jooq.impl.DSL

// Active layout is one logical unit: unlike file values it cannot be planned from a prefix.
private const val MAX_ACTIVE_FIELDS = 4096
private const val MAX_TRANSFORM_CHARS = 256
private const val MAPPING_PAGE = 256
private const val MAX_MAPPING_ROWS = 65_536
private const val MAX_MAPPING_CHARS = 16_777_216

/** How a table's files are laid out: partition specs, sort keys, file partition values and name maps. */
internal class JdbcDucklakeLayoutReads(private val reads: JdbcDucklakeReadContext) {
    private val dsl get() = reads.dsl
    private val metadata get() = reads.metadata

    fun getPartitionSpecs(tableId: Long, snapshotId: Long): List<DucklakePartitionSpec> {
        val fieldsByPartition: MutableMap<Long, MutableList<DucklakePartitionField>> = linkedMapOf()
        val tableIdByPartition: MutableMap<Long, Long> = mutableMapOf()

        val partinfo = DUCKLAKE_PARTITION_INFO.`as`("partinfo")
        val partcol = DUCKLAKE_PARTITION_COLUMN.`as`("partcol")
        val ctx = dsl
        val transform = DSL.substring(partcol.TRANSFORM, 1, MAX_TRANSFORM_CHARS + 1).`as`("transform")
        var fieldCount = 0
        // Multi-table JOIN: routed through `metadata` for Quack compatibility.
        metadata.fetch(
            ctx,
            ctx.select(
                partinfo.PARTITION_ID,
                partinfo.TABLE_ID,
                partcol.PARTITION_KEY_INDEX,
                partcol.COLUMN_ID,
                transform,
            )
                .from(partinfo)
                .innerJoin(partcol)
                .on(partinfo.PARTITION_ID.eq(partcol.PARTITION_ID))
                .and(partinfo.TABLE_ID.eq(partcol.TABLE_ID))
                .where(partinfo.TABLE_ID.eq(tableId))
                .and(activeAt(partinfo, snapshotId))
                .orderBy(partinfo.PARTITION_ID, partcol.PARTITION_KEY_INDEX)
                .limit(MAX_ACTIVE_FIELDS + 1),
        ) { r ->
            if (++fieldCount > MAX_ACTIVE_FIELDS) invalidRichMetadata("Active partition layout exceeds $MAX_ACTIVE_FIELDS fields")
            ReadPageText.requirePageText(r, MAX_TRANSFORM_CHARS)
            val partitionId = orZero(r.get(partinfo.PARTITION_ID))
            tableIdByPartition[partitionId] = orZero(r.get(partinfo.TABLE_ID))
            val parsed = DucklakePartitionTransform.parseCatalogTransform(r.get(transform))
            fieldsByPartition.getOrPut(partitionId) { mutableListOf() }
                .add(
                    DucklakePartitionField(
                        orZero(r.get(partcol.PARTITION_KEY_INDEX)).toInt(),
                        orZero(r.get(partcol.COLUMN_ID)),
                        parsed.transform,
                        if (parsed.arity.isPresent) parsed.arity.asInt else null,
                    ),
                )
            null // the mapper only folds rows into the maps
        }

        val specs: MutableList<DucklakePartitionSpec> = mutableListOf()
        for ((partitionId, fields) in fieldsByPartition) {
            specs.add(DucklakePartitionSpec(partitionId, tableIdByPartition[partitionId]!!, fields))
        }
        return specs
    }

    fun getSortKeys(tableId: Long, snapshotId: Long): List<DucklakeSortKey> {
        val sortinfo = DUCKLAKE_SORT_INFO.`as`("sortinfo")
        val sortexpr = DUCKLAKE_SORT_EXPRESSION.`as`("sortexpr")
        // Multi-table JOIN: routed through `metadata` so the Quack RPC optimizer's
        // multi-streaming-scan check does not fire.
        return metadata.fetch(
            dsl,
            dsl.select(
                sortexpr.SORT_KEY_INDEX,
                sortexpr.EXPRESSION,
                sortexpr.DIALECT,
                sortexpr.SORT_DIRECTION,
                sortexpr.NULL_ORDER,
            )
                .from(sortinfo)
                .innerJoin(sortexpr)
                .on(sortinfo.SORT_ID.eq(sortexpr.SORT_ID))
                .and(sortinfo.TABLE_ID.eq(sortexpr.TABLE_ID))
                .where(sortinfo.TABLE_ID.eq(tableId))
                .and(activeAt(sortinfo, snapshotId))
                .orderBy(sortexpr.SORT_KEY_INDEX),
        ) { r ->
            DucklakeSortKey(
                orZero(r.get(sortexpr.SORT_KEY_INDEX)).toInt(),
                r.get(sortexpr.EXPRESSION),
                r.get(sortexpr.DIALECT),
                DucklakeSortDirection.fromCatalog(r.get(sortexpr.SORT_DIRECTION)),
                DucklakeNullOrder.fromCatalog(r.get(sortexpr.NULL_ORDER)),
            )
        }
    }

    fun getFilePartitionValues(tableId: Long, snapshotId: Long): Map<Long, List<DucklakeFilePartitionValue>> {
        val result: MutableMap<Long, MutableList<DucklakeFilePartitionValue>> = mutableMapOf()

        val partval = DUCKLAKE_FILE_PARTITION_VALUE.`as`("partval")
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        // Multi-table JOIN: routed through `metadata` for Quack compatibility.
        metadata.fetch(
            dsl,
            dsl.select(
                partval.DATA_FILE_ID,
                file.PARTITION_ID,
                partval.PARTITION_KEY_INDEX,
                partval.PARTITION_VALUE,
            )
                .from(partval)
                .innerJoin(file)
                .on(partval.DATA_FILE_ID.eq(file.DATA_FILE_ID))
                .and(partval.TABLE_ID.eq(file.TABLE_ID))
                .where(partval.TABLE_ID.eq(tableId))
                .and(activeAt(file, snapshotId)),
        ) { r ->
            val rawDataFileId = r.get(partval.DATA_FILE_ID)
            val rawPartitionId = r.get(file.PARTITION_ID)
            val rawKeyIndex = r.get(partval.PARTITION_KEY_INDEX)
            reads.requireReadDescriptor(listOf(rawDataFileId, rawPartitionId, rawKeyIndex))
            val dataFileId = orZero(rawDataFileId)
            result.getOrPut(dataFileId) { mutableListOf() }
                .add(
                    DucklakeFilePartitionValue(
                        dataFileId,
                        orZero(rawKeyIndex).toInt(),
                        r.get(partval.PARTITION_VALUE),
                        rawPartitionId,
                    ),
                )
            null
        }

        return result
    }

    fun getNameMaps(mappingIds: Set<Long>) = mappings(mappingIds, partition = false)

    fun getPartitionNameMaps(mappingIds: Set<Long>) = mappings(mappingIds, partition = true)

    private data class MappingEntry(val id: Long, val column: Long, val fieldId: Long?, val name: String?)

    /** Mapping IDs are immutable. Page the entries too: a single file can have a very wide schema. */
    private fun mappings(mappingIds: Set<Long>, partition: Boolean): Map<Long, Map<Long, String>> {
        if (mappingIds.isEmpty()) return emptyMap()
        if (mappingIds.size > MAX_MAPPING_ROWS) invalidRichMetadata("Too many name mapping IDs")
        val ctx = dsl
        val nm = DUCKLAKE_NAME_MAPPING.`as`("nm")
        val source = ReadPageText.pageText(nm.SOURCE_NAME, MAPPING_PAGE).`as`("source_name")
        // Hive partition entries are always top-level. Parquet mappings include nested fields.
        val filter = if (partition) nm.PARENT_COLUMN.isNull.and(nm.IS_PARTITION.isTrue)
        else nm.IS_PARTITION.isFalse.or(nm.IS_PARTITION.isNull)
        val result = mutableMapOf<Long, MutableMap<Long, String>>()
        var rowsLeft = MAX_MAPPING_ROWS
        var charsLeft = MAX_MAPPING_CHARS
        for (ids in mappingIds.chunked(MAPPING_PAGE)) {
            var seek = DSL.noCondition()
            while (true) {
                val page = metadata.fetch(
                    ctx,
                    ctx.select(nm.MAPPING_ID, nm.COLUMN_ID, nm.TARGET_FIELD_ID, source).from(nm)
                        .where(nm.MAPPING_ID.`in`(ids)).and(filter).and(seek)
                        .orderBy(nm.MAPPING_ID, nm.COLUMN_ID.asc().nullsFirst()).limit(MAPPING_PAGE + 1),
                ) { row ->
                    ReadPageText.requirePageText(row)
                    val id = row.get(nm.MAPPING_ID) ?: invalidRichMetadata("Missing mapping ID")
                    val column = row.get(nm.COLUMN_ID) ?: invalidRichMetadata("Missing mapping column ID")
                    MappingEntry(id, column, row.get(nm.TARGET_FIELD_ID), row.get(source))
                }
                if ((1 until page.size).any { page[it - 1].id == page[it].id && page[it - 1].column == page[it].column }) {
                    throw DucklakeCatalogCorruptionException("Duplicate name mapping column ID")
                }
                for (entry in page.take(MAPPING_PAGE)) {
                    rowsLeft--
                    charsLeft -= entry.name?.length ?: 0
                    if (rowsLeft < 0 || charsLeft < 0) invalidRichMetadata("Name mapping planning budget exceeded")
                    if (entry.fieldId != null && entry.name != null) {
                        result.getOrPut(entry.id) { mutableMapOf() }[entry.fieldId] = entry.name
                    }
                }
                if (page.size <= MAPPING_PAGE) break
                val (id, column) = page[MAPPING_PAGE - 1]
                seek = nm.MAPPING_ID.gt(id).or(nm.MAPPING_ID.eq(id).and(nm.COLUMN_ID.gt(column)))
            }
        }
        return result
    }
}
