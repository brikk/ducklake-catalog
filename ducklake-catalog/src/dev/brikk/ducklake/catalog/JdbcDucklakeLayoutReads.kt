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
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_INFO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SORT_EXPRESSION
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SORT_INFO
import org.jooq.impl.DSL

// Active layout is one logical unit: unlike file values it cannot be planned from a prefix.
private const val MAX_ACTIVE_FIELDS = 4096
private const val MAX_TRANSFORM_CHARS = 256

/** How a table's files are laid out: partition specs, sort keys and file partition values. */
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
}
