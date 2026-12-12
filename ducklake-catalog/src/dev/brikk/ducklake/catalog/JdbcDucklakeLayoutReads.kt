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
import org.jooq.DSLContext
import org.jooq.impl.DSL

/** How a table's files are laid out: partition specs, sort keys, file partition values and name maps. */
internal class JdbcDucklakeLayoutReads(private val reads: JdbcDucklakeReadContext) {
    private val dsl get() = reads.dsl
    private val metadata get() = reads.metadata

    fun getPartitionSpecs(tableId: Long, snapshotId: Long): List<DucklakePartitionSpec> {
        val fieldsByPartition: MutableMap<Long, MutableList<DucklakePartitionField>> = linkedMapOf()
        val tableIdByPartition: MutableMap<Long, Long> = mutableMapOf()

        val partinfo = DUCKLAKE_PARTITION_INFO.`as`("partinfo")
        val partcol = DUCKLAKE_PARTITION_COLUMN.`as`("partcol")
        // Multi-table JOIN: routed through `metadata` for Quack compatibility.
        metadata.fetch(
            dsl,
            dsl.select(
                partinfo.PARTITION_ID,
                partinfo.TABLE_ID,
                partcol.PARTITION_KEY_INDEX,
                partcol.COLUMN_ID,
                partcol.TRANSFORM,
            )
                .from(partinfo)
                .innerJoin(partcol)
                .on(partinfo.PARTITION_ID.eq(partcol.PARTITION_ID))
                .and(partinfo.TABLE_ID.eq(partcol.TABLE_ID))
                .where(partinfo.TABLE_ID.eq(tableId))
                .and(activeAt(partinfo, snapshotId))
                .orderBy(partinfo.PARTITION_ID, partcol.PARTITION_KEY_INDEX),
        ) { r ->
            val partitionId = orZero(r.get(partinfo.PARTITION_ID))
            tableIdByPartition[partitionId] = orZero(r.get(partinfo.TABLE_ID))
            val parsed = DucklakePartitionTransform.parseCatalogTransform(r.get(partcol.TRANSFORM))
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

    fun getPartitionSpecsByIds(
        ctx: DSLContext,
        tableId: Long,
        partitionIds: Collection<Long>,
    ): List<DucklakePartitionSpec> {
        val ids = partitionIds.distinct().sorted()
        if (ids.isEmpty()) return emptyList()
        val strict = reads.strictReads
        val fieldsByPartition: MutableMap<Long, MutableList<DucklakePartitionField>> = linkedMapOf()
        val tableIdByPartition: MutableMap<Long, Long> = mutableMapOf()
        val partinfo = DUCKLAKE_PARTITION_INFO.`as`("partinfo")
        val partcol = DUCKLAKE_PARTITION_COLUMN.`as`("partcol")
        val transformField = if (strict) {
            DSL.substring(partcol.TRANSFORM, 1, Spec11ReadMetadataQueries.MAX_TEXT + 1).`as`("partition_transform")
        } else {
            partcol.TRANSFORM
        }

        for (batch in ids.chunked(ID_LOOKUP_BATCH_SIZE)) {
            // Multi-table JOIN: routed through `metadata` for Quack compatibility.
            metadata.fetch(
                ctx,
                ctx.select(
                    partinfo.PARTITION_ID,
                    partinfo.TABLE_ID,
                    partcol.PARTITION_KEY_INDEX,
                    partcol.COLUMN_ID,
                    transformField,
                )
                    .from(partinfo)
                    .innerJoin(partcol)
                    .on(partinfo.PARTITION_ID.eq(partcol.PARTITION_ID))
                    .and(partinfo.TABLE_ID.eq(partcol.TABLE_ID))
                    .where(partinfo.TABLE_ID.eq(tableId))
                    .and(partinfo.PARTITION_ID.`in`(batch))
                    .and(partcol.TABLE_ID.eq(tableId))
                    .and(partcol.PARTITION_ID.`in`(batch))
                    .orderBy(partinfo.PARTITION_ID, partcol.PARTITION_KEY_INDEX),
            ) { r ->
                val rawTransform = r.get(transformField)
                checkStrictText(strict, rawTransform)
                val rawPartitionId = r.get(partinfo.PARTITION_ID)
                val rawTableId = r.get(partinfo.TABLE_ID)
                val rawKeyIndex = r.get(partcol.PARTITION_KEY_INDEX)
                val rawColumnId = r.get(partcol.COLUMN_ID)
                reads.requireReadDescriptor(listOf(rawPartitionId, rawTableId, rawKeyIndex, rawColumnId, rawTransform))
                val keyIndex = toPartitionKeyIndex(strict, orZero(rawKeyIndex))
                val partitionId = orZero(rawPartitionId)
                tableIdByPartition[partitionId] = orZero(rawTableId)
                val parsed = DucklakePartitionTransform.parseCatalogTransform(requireTransform(rawTransform))
                fieldsByPartition.getOrPut(partitionId) { mutableListOf() }
                    .add(
                        DucklakePartitionField(
                            keyIndex,
                            orZero(rawColumnId),
                            parsed.transform,
                            if (parsed.arity.isPresent) parsed.arity.asInt else null,
                        ),
                    )
                null
            }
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

    fun getFilePartitionValuesByFileIds(
        ctx: DSLContext,
        tableId: Long,
        dataFileIds: Collection<Long>,
    ): Map<Long, List<DucklakeFilePartitionValue>> {
        val ids = dataFileIds.distinct().sorted()
        if (ids.isEmpty()) return emptyMap()
        val strict = reads.strictReads
        val result: MutableMap<Long, MutableList<DucklakeFilePartitionValue>> = linkedMapOf()
        val partval = DUCKLAKE_FILE_PARTITION_VALUE.`as`("partval")
        val file = DUCKLAKE_DATA_FILE.`as`("file")
        val valueField = if (strict) {
            DSL.substring(partval.PARTITION_VALUE, 1, Spec11ReadMetadataQueries.MAX_TEXT + 1).`as`("partition_value")
        } else {
            partval.PARTITION_VALUE
        }

        for (batch in ids.chunked(ID_LOOKUP_BATCH_SIZE)) {
            // Multi-table JOIN: routed through `metadata` for Quack compatibility.
            metadata.fetch(
                ctx,
                ctx.select(
                    partval.DATA_FILE_ID,
                    file.PARTITION_ID,
                    partval.PARTITION_KEY_INDEX,
                    valueField,
                )
                    .from(partval)
                    .innerJoin(file)
                    .on(partval.DATA_FILE_ID.eq(file.DATA_FILE_ID))
                    .and(partval.TABLE_ID.eq(file.TABLE_ID))
                    .where(partval.TABLE_ID.eq(tableId))
                    .and(partval.DATA_FILE_ID.`in`(batch))
                    .and(file.TABLE_ID.eq(tableId))
                    .and(file.DATA_FILE_ID.`in`(batch))
                    .orderBy(partval.DATA_FILE_ID, partval.PARTITION_KEY_INDEX),
            ) { r ->
                val rawValue = r.get(valueField)
                checkStrictText(strict, rawValue)
                val rawDataFileId = r.get(partval.DATA_FILE_ID)
                val rawPartitionId = r.get(file.PARTITION_ID)
                val rawKeyIndex = r.get(partval.PARTITION_KEY_INDEX)
                reads.requireReadDescriptor(listOf(rawDataFileId, rawPartitionId, rawKeyIndex))
                val keyIndex = toPartitionKeyIndex(strict, orZero(rawKeyIndex))
                val dataFileId = orZero(rawDataFileId)
                result.getOrPut(dataFileId) { mutableListOf() }
                    .add(
                        DucklakeFilePartitionValue(
                            dataFileId,
                            keyIndex,
                            rawValue,
                            rawPartitionId,
                        ),
                    )
                null
            }
        }

        return result
    }

    fun getNameMaps(mappingIds: Set<Long>): Map<Long, Map<Long, String>> {
        if (mappingIds.isEmpty()) {
            return emptyMap()
        }
        val nm = DUCKLAKE_NAME_MAPPING.`as`("nm")
        val result: MutableMap<Long, MutableMap<Long, String>> = mutableMapOf()
        dsl.select(nm.MAPPING_ID, nm.TARGET_FIELD_ID, nm.SOURCE_NAME)
            .from(nm)
            .where(nm.MAPPING_ID.`in`(mappingIds))
            // Every nesting level: upstream reconstructs parent/child entries and maps recursively
            // by target_field_id. This flattened API preserves the same information because target
            // field ids are global and callers already have getAllColumnsWithParentage().
            // Exclude hive partition entries — those have no parquet column to find.
            .and(nm.IS_PARTITION.isFalse.or(nm.IS_PARTITION.isNull))
            .forEach { r ->
                val mappingId = r.get(nm.MAPPING_ID)
                val fieldId = r.get(nm.TARGET_FIELD_ID)
                val sourceName = r.get(nm.SOURCE_NAME)
                if (mappingId != null && fieldId != null && sourceName != null) {
                    result.getOrPut(mappingId) { mutableMapOf() }[fieldId] = sourceName
                }
            }
        return result
    }

    fun getPartitionNameMaps(mappingIds: Set<Long>): Map<Long, Map<Long, String>> {
        if (mappingIds.isEmpty()) {
            return emptyMap()
        }
        val nm = DUCKLAKE_NAME_MAPPING.`as`("nm")
        val result: MutableMap<Long, MutableMap<Long, String>> = mutableMapOf()
        dsl.select(nm.MAPPING_ID, nm.TARGET_FIELD_ID, nm.SOURCE_NAME)
            .from(nm)
            .where(nm.MAPPING_ID.`in`(mappingIds))
            // Top-level entries only — a hive partition column is never nested.
            .and(nm.PARENT_COLUMN.isNull)
            // Only the hive-partition entries: their value comes from the file path, not a
            // parquet column (the inverse of getNameMaps, which excludes them).
            .and(nm.IS_PARTITION.isTrue)
            .forEach { r ->
                val mappingId = r.get(nm.MAPPING_ID)
                val fieldId = r.get(nm.TARGET_FIELD_ID)
                val sourceName = r.get(nm.SOURCE_NAME)
                if (mappingId != null && fieldId != null && sourceName != null) {
                    result.getOrPut(mappingId) { mutableMapOf() }[fieldId] = sourceName
                }
            }
        return result
    }

    private fun checkStrictText(strict: Boolean, value: String?) {
        if (strict && value != null && value.length > Spec11ReadMetadataQueries.MAX_TEXT) {
            throw DucklakeInvalidOperationException("Partition metadata text exceeds the per-cell text budget")
        }
    }

    private fun toPartitionKeyIndex(strict: Boolean, keyIndex: Long): Int {
        if (strict && keyIndex > Int.MAX_VALUE) {
            throw DucklakeCatalogCorruptionException("Partition key index overflow")
        }
        return keyIndex.toInt()
    }

    private fun requireTransform(value: String?): String =
        value ?: throw DucklakeCatalogCorruptionException("NULL required transform")

    private companion object {
        const val ID_LOOKUP_BATCH_SIZE = 512
    }
}
