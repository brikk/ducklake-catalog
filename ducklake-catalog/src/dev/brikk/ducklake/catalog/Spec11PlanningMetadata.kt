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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_PARTITION_VALUE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_INLINED_DATA_TABLES
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_NAME_MAPPING
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_INFO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SNAPSHOT
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.Table
import org.jooq.impl.DSL

internal class Spec11PlanningMetadata(
    private val session: () -> DSLContext,
    private val metadata: MetadataQuery,
    private val inlineRegistryExists: () -> Boolean,
    private val inlineLiveness: (Long, Long, Long) -> Boolean,
    private val validateInlineRegistry: (DSLContext) -> Unit,
) : DucklakePlanningMetadata {
    override fun listSchemasPage(snapshotId: Long, afterSchemaId: Long?, limit: Int): List<DucklakeSchema> {
        val ctx = context(snapshotId, 0, afterSchemaId, limit)
        val s = DUCKLAKE_SCHEMA.`as`("s")
        val rows = ctx.select(fields(s, limit)).from(s).where(active("s", snapshotId))
            .and(after(s.SCHEMA_ID, afterSchemaId))
            .orderBy(s.SCHEMA_ID).limit(limit + 1).fetch()
        return page(rows, limit, textLimit(s, limit)) { id(it, s.SCHEMA_ID) }.map { r ->
            DucklakeSchema(
                id(r, s.SCHEMA_ID), required(r, s.SCHEMA_UUID), id(r, s.BEGIN_SNAPSHOT), optionalId(r, s.END_SNAPSHOT),
                required(r, s.SCHEMA_NAME), r.get(s.PATH), r.get(s.PATH_IS_RELATIVE),
            )
        }
    }

    override fun listTablesPage(
        schemaId: Long,
        snapshotId: Long,
        afterTableId: Long?,
        limit: Int,
    ): List<DucklakeTable> {
        val ctx = context(snapshotId, schemaId, afterTableId, limit)
        val t = DUCKLAKE_TABLE.`as`("t")
        val rows = ctx.select(fields(t, limit)).from(t).where(t.SCHEMA_ID.eq(schemaId)).and(active("t", snapshotId))
            .and(after(t.TABLE_ID, afterTableId)).orderBy(t.TABLE_ID).limit(limit + 1).fetch()
        return page(rows, limit, textLimit(t, limit)) { id(it, t.TABLE_ID) }.map { r ->
            DucklakeTable(
                id(r, t.TABLE_ID), required(r, t.TABLE_UUID), id(r, t.BEGIN_SNAPSHOT), optionalId(r, t.END_SNAPSHOT),
                id(r, t.SCHEMA_ID), required(r, t.TABLE_NAME), r.get(t.PATH), r.get(t.PATH_IS_RELATIVE),
            )
        }
    }

    override fun getColumnsPage(
        tableId: Long,
        snapshotId: Long,
        afterColumnId: Long?,
        limit: Int,
    ): List<DucklakeColumn> {
        val ctx = context(snapshotId, tableId, afterColumnId, limit)
        val c = DUCKLAKE_COLUMN.`as`("c")
        val rows = ctx.select(fields(c, limit)).from(c).where(c.TABLE_ID.eq(tableId)).and(active("c", snapshotId))
            .and(after(c.COLUMN_ID, afterColumnId)).orderBy(c.COLUMN_ID).limit(limit + 1).fetch()
        return page(rows, limit, textLimit(c, limit)) { id(it, c.COLUMN_ID) }.map { r ->
            DucklakeColumn(
                id(r, c.COLUMN_ID), id(r, c.BEGIN_SNAPSHOT), optionalId(r, c.END_SNAPSHOT), id(r, c.TABLE_ID),
                id(r, c.COLUMN_ORDER), required(r, c.COLUMN_NAME), required(r, c.COLUMN_TYPE),
                required(r, c.NULLS_ALLOWED), optionalId(r, c.PARENT_COLUMN), r.get(c.INITIAL_DEFAULT),
                r.get(c.DEFAULT_VALUE), r.get(c.DEFAULT_VALUE_TYPE), r.get(c.DEFAULT_VALUE_DIALECT),
            )
        }
    }

    override fun getPartitionFieldsPage(
        tableId: Long,
        snapshotId: Long,
        after: DucklakePartitionFieldCursor?,
        limit: Int,
    ): List<DucklakePartitionFieldPageEntry> {
        val ctx = context(snapshotId, tableId, after?.partitionId, limit)
        require(after == null || after.partitionKeyIndex >= 0) { "Negative partition field cursor" }
        val p = DUCKLAKE_PARTITION_INFO.`as`("p")
        val f = DUCKLAKE_PARTITION_COLUMN.`as`("f")
        val transform = text(f.TRANSFORM).`as`("partition_transform")
        val seek = after?.let {
            p.PARTITION_ID.gt(it.partitionId)
                .or(p.PARTITION_ID.eq(it.partitionId).and(f.PARTITION_KEY_INDEX.gt(it.partitionKeyIndex.toLong())))
        } ?: DSL.trueCondition()
        val rows = ctx.select(p.PARTITION_ID, p.TABLE_ID, f.PARTITION_KEY_INDEX, f.COLUMN_ID, transform).from(p).join(f)
            .on(p.PARTITION_ID.eq(f.PARTITION_ID)).and(p.TABLE_ID.eq(f.TABLE_ID))
            .where(p.TABLE_ID.eq(tableId)).and(active("p", snapshotId)).and(seek)
            .orderBy(p.PARTITION_ID, f.PARTITION_KEY_INDEX).limit(limit + 1).fetch()
        return page(rows, limit) { id(it, p.PARTITION_ID) to id(it, f.PARTITION_KEY_INDEX) }.map { r ->
            val index = index(id(r, f.PARTITION_KEY_INDEX))
            val parsed = DucklakePartitionTransform.parseCatalogTransform(required(r, transform))
            val arity = if (parsed.arity.isPresent) parsed.arity.asInt else null
            DucklakePartitionFieldPageEntry(
                DucklakePartitionFieldCursor(id(r, p.PARTITION_ID), index), id(r, p.TABLE_ID),
                DucklakePartitionField(index, id(r, f.COLUMN_ID), parsed.transform, arity),
            )
        }
    }

    override fun getPartitionFieldsByIdsPage(
        tableId: Long,
        partitionIds: Collection<Long>,
        after: DucklakePartitionFieldCursor?,
        limit: Int,
    ): List<DucklakePartitionFieldPageEntry> {
        JdbcDucklakePartitionByIdQueries.requirePartitionFieldPageArgs(tableId, partitionIds, after, limit)
        val ctx = session()
        return JdbcDucklakePartitionByIdQueries(ctx, metadata)
            .partitionFieldsByIdsPage(tableId, partitionIds, after, limit)
    }

    override fun getFilePartitionValuesPage(
        tableId: Long,
        snapshotId: Long,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue> {
        val ctx = context(snapshotId, tableId, after?.dataFileId, limit)
        require(after == null || after.partitionKeyIndex >= 0) { "Negative file partition cursor" }
        val p = DUCKLAKE_FILE_PARTITION_VALUE.`as`("p")
        val f = DUCKLAKE_DATA_FILE.`as`("f")
        val value = text(p.PARTITION_VALUE).`as`("partition_value")
        val seek = after?.let {
            p.DATA_FILE_ID.gt(it.dataFileId)
                .or(p.DATA_FILE_ID.eq(it.dataFileId).and(p.PARTITION_KEY_INDEX.gt(it.partitionKeyIndex.toLong())))
        } ?: DSL.trueCondition()
        val rows = ctx.select(p.DATA_FILE_ID, f.PARTITION_ID, p.PARTITION_KEY_INDEX, value).from(p).join(f)
            .on(p.DATA_FILE_ID.eq(f.DATA_FILE_ID)).and(p.TABLE_ID.eq(f.TABLE_ID))
            .where(p.TABLE_ID.eq(tableId)).and(active("f", snapshotId)).and(seek)
            .orderBy(p.DATA_FILE_ID, p.PARTITION_KEY_INDEX).limit(limit + 1).fetch()
        return page(rows, limit) { id(it, p.DATA_FILE_ID) to id(it, p.PARTITION_KEY_INDEX) }.map { r ->
            DucklakeFilePartitionValue(
                id(r, p.DATA_FILE_ID),
                index(id(r, p.PARTITION_KEY_INDEX)),
                r.get(value),
                id(r, f.PARTITION_ID),
            )
        }
    }

    override fun getFilePartitionValuesByFileIdsPage(
        tableId: Long,
        dataFileIds: Collection<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue> {
        JdbcDucklakePartitionByIdQueries.requireFilePartitionValuePageArgs(tableId, dataFileIds, after, limit)
        val ctx = session()
        return JdbcDucklakePartitionByIdQueries(ctx, metadata)
            .filePartitionValuesByFileIdsPage(tableId, dataFileIds, after, limit)
    }

    override fun getNameMappingPage(
        mappingId: Long,
        afterMappingColumnId: Long?,
        limit: Int,
    ): List<DucklakeNameMappingRow> {
        val ctx = context(null, mappingId, afterMappingColumnId, limit)
        val n = DUCKLAKE_NAME_MAPPING.`as`("n")
        val rows = ctx.select(fields(n, limit)).from(n).where(n.MAPPING_ID.eq(mappingId))
            .and(after(n.COLUMN_ID, afterMappingColumnId)).orderBy(n.COLUMN_ID).limit(limit + 1).fetch()
        return page(rows, limit, textLimit(n, limit)) { id(it, n.COLUMN_ID) }.map { r ->
            DucklakeNameMappingRow(
                id(r, n.COLUMN_ID), required(r, n.SOURCE_NAME), id(r, n.TARGET_FIELD_ID),
                optionalId(r, n.PARENT_COLUMN), r.get(n.IS_PARTITION),
            )
        }
    }

    override fun getColumnMappingsByIdsPage(
        mappingIds: Collection<Long>,
        afterMappingId: Long?,
        limit: Int,
    ): List<DucklakeColumnMapping> {
        JdbcDucklakeNameMapByIdQueries.requireColumnMappingPageArgs(mappingIds, afterMappingId, limit)
        val ctx = session()
        return JdbcDucklakeNameMapByIdQueries(ctx).columnMappingsByIdsPage(mappingIds, afterMappingId, limit)
    }

    override fun getNameMappingsByIdsPage(
        mappingIds: Collection<Long>,
        after: DucklakeNameMappingCursor?,
        limit: Int,
    ): List<DucklakeNameMappingPageEntry> {
        JdbcDucklakeNameMapByIdQueries.requireNameMappingPageArgs(mappingIds, after, limit)
        val ctx = session()
        return JdbcDucklakeNameMapByIdQueries(ctx).nameMappingsByIdsPage(mappingIds, after, limit)
    }

    override fun getInlineVersionsPage(
        tableId: Long,
        snapshotId: Long,
        afterSchemaVersion: Long?,
        limit: Int,
    ): List<DucklakeInlinedDataInfo> {
        val ctx = context(snapshotId, tableId, afterSchemaVersion, limit)
        val visibleVersion = Spec11ReadCompatibility.visibleSchemaVersion(ctx, snapshotId)
        if (!inlineRegistryExists()) return emptyList()
        validateInlineRegistry(ctx)
        val i = DUCKLAKE_INLINED_DATA_TABLES.`as`("i")
        val rows = ctx.select(fields(i, limit)).from(i).where(i.TABLE_ID.eq(tableId))
            .and(i.SCHEMA_VERSION.le(visibleVersion))
            .and(after(i.SCHEMA_VERSION, afterSchemaVersion))
            .orderBy(i.SCHEMA_VERSION).limit(limit + 1).fetch()
        return page(rows, limit, textLimit(i, limit)) { id(it, i.SCHEMA_VERSION) }.map { r ->
            val version = id(r, i.SCHEMA_VERSION)
            val name = required(r, i.TABLE_NAME)
            if (name != InlinedDataTables.tableName(tableId, version)) {
                corrupt("Inline registry name disagrees with stable identity")
            }
            DucklakeInlinedDataInfo(id(r, i.TABLE_ID), name, version, inlineLiveness(tableId, version, snapshotId))
        }
    }

    override fun listTableVersionsPage(
        tableId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        afterBeginSnapshot: Long?,
        limit: Int,
    ): List<DucklakeTable> {
        JdbcDucklakeVersionHistoryQueries.requireRangeAndLimit(tableId, fromSnapshot, toSnapshot, limit)
        JdbcDucklakeVersionHistoryQueries.requireBeginCursor(afterBeginSnapshot)
        val ctx = versionContext(toSnapshot)
        return JdbcDucklakeVersionHistoryQueries(ctx)
            .tableVersionsPage(tableId, fromSnapshot, toSnapshot, afterBeginSnapshot, limit)
    }

    override fun listSchemaVersionsPage(
        schemaId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        afterBeginSnapshot: Long?,
        limit: Int,
    ): List<DucklakeSchema> {
        JdbcDucklakeVersionHistoryQueries.requireRangeAndLimit(schemaId, fromSnapshot, toSnapshot, limit)
        JdbcDucklakeVersionHistoryQueries.requireBeginCursor(afterBeginSnapshot)
        val ctx = versionContext(toSnapshot)
        return JdbcDucklakeVersionHistoryQueries(ctx)
            .schemaVersionsPage(schemaId, fromSnapshot, toSnapshot, afterBeginSnapshot, limit)
    }

    override fun listColumnVersionsPage(
        tableId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        after: DucklakeColumnVersionCursor?,
        limit: Int,
    ): List<DucklakeColumn> {
        JdbcDucklakeVersionHistoryQueries.requireRangeAndLimit(tableId, fromSnapshot, toSnapshot, limit)
        JdbcDucklakeVersionHistoryQueries.requireColumnCursor(after)
        val ctx = versionContext(toSnapshot)
        return JdbcDucklakeVersionHistoryQueries(ctx)
            .columnVersionsPage(tableId, fromSnapshot, toSnapshot, after, limit)
    }

    private fun versionContext(toSnapshot: Long): DSLContext {
        val ctx = session()
        val s = DUCKLAKE_SNAPSHOT
        val head = ctx.select(DSL.max(s.SNAPSHOT_ID)).from(s).fetchOne(0, Long::class.javaObjectType)
            ?: throw DucklakeInvalidOperationException("Metadata page snapshot is not visible in this owned view")
        if (head < 0) corrupt("Negative metadata page identity")
        if (toSnapshot > head) {
            throw DucklakeInvalidOperationException("Metadata page snapshot exceeds this owned view head")
        }
        return ctx
    }

    override fun listInlinedDataTableRegistrationsPage(
        tableId: Long,
        snapshotId: Long,
        afterSchemaVersion: Long?,
        limit: Int,
    ): List<DucklakeInlinedDataTableRegistration> {
        require(snapshotId >= 0) { "Invalid metadata page snapshot" }
        val ctx = context(null, tableId, afterSchemaVersion, limit)
        val visibleVersion = visibleSchemaVersion(ctx, snapshotId)
        if (!inlineRegistryExists()) return emptyList()
        validateInlineRegistry(ctx)
        val i = DUCKLAKE_INLINED_DATA_TABLES.`as`("i")
        val rows = ctx.select(fields(i, limit)).from(i).where(i.TABLE_ID.eq(tableId))
            .and(i.SCHEMA_VERSION.le(visibleVersion))
            .and(after(i.SCHEMA_VERSION, afterSchemaVersion))
            .orderBy(i.SCHEMA_VERSION).limit(limit + 1).fetch()
        return page(rows, limit, textLimit(i, limit)) { id(it, i.SCHEMA_VERSION) }.map { r ->
            val rowTableId = id(r, i.TABLE_ID)
            val version = id(r, i.SCHEMA_VERSION)
            val name = required(r, i.TABLE_NAME)
            if (rowTableId != tableId || name != InlinedDataTables.tableName(tableId, version)) {
                corrupt("Inline registry name disagrees with stable identity")
            }
            DucklakeInlinedDataTableRegistration(rowTableId, name, version)
        }
    }

    private fun visibleSchemaVersion(ctx: DSLContext, snapshotId: Long): Long {
        val s = DUCKLAKE_SNAPSHOT.`as`("s")
        val rows = ctx.select(s.SCHEMA_VERSION).from(s).where(s.SNAPSHOT_ID.eq(snapshotId)).limit(2).fetch()
        if (rows.isEmpty()) {
            throw DucklakeInvalidOperationException("Metadata page snapshot is not visible in this owned view")
        }
        if (rows.size > 1) corrupt("Duplicate metadata snapshot row")
        return id(rows.single(), s.SCHEMA_VERSION)
    }

    private fun context(snapshot: Long?, scopeId: Long, after: Long?, limit: Int): DSLContext {
        require(limit in 1..MAX_PAGE_SIZE && scopeId >= 0 && (after == null || after >= 0)) {
            "Invalid metadata page scope/cursor/limit"
        }
        val ctx = session()
        if (snapshot != null) {
            val s = DUCKLAKE_SNAPSHOT
            if (snapshot < 0 || !ctx.fetchExists(ctx.selectOne().from(s).where(s.SNAPSHOT_ID.eq(snapshot)).limit(1))) {
                throw DucklakeInvalidOperationException("Metadata page snapshot is not visible in this owned view")
            }
        }
        return ctx
    }

    private fun after(field: Field<Long>, cursor: Long?): Condition =
        cursor?.let { field.gt(it) } ?: DSL.trueCondition()

    private fun fields(table: Table<*>, limit: Int): List<Field<*>> = table.fields().map { field ->
        if (!field.dataType.isString) field
        else text(field.coerce(String::class.java), textLimit(table, limit)).`as`(field.name)
    }

    private fun textLimit(table: Table<*>, limit: Int): Int {
        val stringColumns = table.fields().count { it.dataType.isString }.coerceAtLeast(1)
        return minOf(Spec11ReadMetadataQueries.MAX_TEXT, MAX_PAGE_TEXT / ((limit + 1) * stringColumns))
    }

    private fun text(field: Field<String>, maximum: Int = Spec11ReadMetadataQueries.MAX_TEXT): Field<String> =
        DSL.substring(field, 1, maximum + 1)

    private fun active(alias: String, snapshot: Long): Condition {
        val begin = DSL.field(DSL.name(alias, "begin_snapshot"), Long::class.javaObjectType)
        val end = DSL.field(DSL.name(alias, "end_snapshot"), Long::class.javaObjectType)
        return begin.le(snapshot).and(end.isNull.or(end.gt(snapshot)))
    }

    private fun <R : Record, K> page(
        rows: List<R>,
        limit: Int,
        textMaximum: Int = Spec11ReadMetadataQueries.MAX_TEXT,
        key: (R) -> K,
    ): List<R> {
        if (rows.any { r -> r.intoArray().any { it is String && it.length > textMaximum } }) {
            throw DucklakeInvalidOperationException("Metadata page text exceeds the per-cell text budget")
        }
        if (rows.zipWithNext().any { (left, right) -> key(left) == key(right) }) {
            corrupt("Duplicate metadata page cursor")
        }
        return rows.take(limit) // SQL already limited to limit+1; lookahead detects duplicate keys across the boundary.
    }

    private fun id(row: Record, field: Field<Long>): Long = nonNegative(required(row, field))

    private fun optionalId(row: Record, field: Field<Long>): Long? = row.get(field)?.let(::nonNegative)

    private fun <T : Any> required(row: Record, field: Field<T>): T =
        row.get(field) ?: corrupt("NULL required ${field.name}")

    private fun nonNegative(value: Long): Long = value.also { if (it < 0) corrupt("Negative metadata page identity") }

    private fun index(value: Long): Int =
        if (value <= Int.MAX_VALUE) value.toInt() else corrupt("Partition key index overflow")

    private fun corrupt(detail: String): Nothing = throw DucklakeCatalogCorruptionException(detail)

    private companion object {
        const val MAX_PAGE_SIZE = 1024
        const val MAX_PAGE_TEXT = 16_777_216
    }
}
