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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_INLINED_DATA_TABLES
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SNAPSHOT
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL

/**
 * Reads of the per-schema-version inlined-data tables `ducklake_inlined_data_<tableId>_<schemaVersion>`.
 * Rows written under an older schema version are projected onto the requested columns by
 * [InlinedReadProjections].
 */
internal class JdbcDucklakeInlinedRows(
    private val reads: JdbcDucklakeReadContext,
    private val columns: JdbcDucklakeColumnReads,
) {
    private val projections = InlinedReadProjections(reads, columns)
    private val dsl get() = reads.dsl

    fun getInlinedDataInfos(tableId: Long, snapshotId: Long): List<DucklakeInlinedDataInfo> {
        if (!reads.dynamicTableExists(dsl, "ducklake_inlined_data_tables")) return emptyList()
        // A table has one inlined data table per schema version.
        val inlined = DUCKLAKE_INLINED_DATA_TABLES.`as`("inlined")
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        try {
            val visibleVersion = DSL.select(snap.SCHEMA_VERSION).from(snap).where(snap.SNAPSHOT_ID.eq(snapshotId))
            return dsl.select(inlined.TABLE_ID, inlined.TABLE_NAME, inlined.SCHEMA_VERSION)
                .from(inlined)
                .where(inlined.TABLE_ID.eq(tableId))
                .and(inlined.SCHEMA_VERSION.le(visibleVersion))
                .orderBy(inlined.SCHEMA_VERSION)
                .fetch()
                .asSequence()
                .mapNotNull { r ->
                    val rowTableId = orZero(r.get(inlined.TABLE_ID))
                    val rowSchemaVersion = orZero(r.get(inlined.SCHEMA_VERSION))
                    val hasLiveRows = probeLiveRows(rowTableId, rowSchemaVersion, snapshotId)
                        ?: return@mapNotNull null
                    DucklakeInlinedDataInfo(rowTableId, r.get(inlined.TABLE_NAME), rowSchemaVersion, hasLiveRows)
                }
                .toList()
        }
        catch (e: DataAccessException) {
            // ducklake_inlined_data_tables may not exist in pre-0.3 catalogs that never used inlining.
            reads.rethrowUnlessMissingTable(e, "ducklake_inlined_data_tables", "list inlined data tables")
            return emptyList()
        }
    }

    /**
     * Whether rows are live at [snapshotId], or null when the physical table does not exist. Expected
     * absence is probed without failing SQL, so it cannot abort a read session; unexpected failures
     * (including a concurrent disappearance) propagate there.
     */
    private fun probeLiveRows(tableId: Long, schemaVersion: Long, snapshotId: Long): Boolean? {
        val inlinedTable = reads.inlinedDataTable(dsl, tableId, schemaVersion)
        if (!reads.dynamicTableExists(dsl, inlinedTable.name)) return null
        return try {
            dsl.fetchExists(
                DSL.selectOne()
                    .from(inlinedTable.table)
                    .where(inlinedTable.activeAt(snapshotId)),
            )
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlinedTable.name, "probe inlined data table")
            null
        }
    }

    fun hasInlinedRows(tableId: Long, schemaVersion: Long, snapshotId: Long): Boolean {
        val inlined = reads.inlinedDataTable(dsl, tableId, schemaVersion)
        if (!reads.dynamicTableExists(dsl, inlined.name)) return false
        return try {
            dsl.fetchExists(
                DSL.selectOne()
                    .from(inlined.table)
                    .where(inlined.activeAt(snapshotId)),
            )
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlined.name, "probe inlined rows")
            false
        }
    }

    fun countInlinedRows(tableId: Long, schemaVersion: Long, snapshotId: Long): Long {
        val inlined = reads.inlinedDataTable(dsl, tableId, schemaVersion)
        if (!reads.dynamicTableExists(dsl, inlined.name)) return 0
        return try {
            reads.metadata.fetchOne(dsl, dsl.select(DSL.count().cast(Long::class.javaObjectType))
                .from(inlined.table).where(inlined.activeAt(snapshotId)))?.value1() ?: 0L
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlined.name, "count inlined rows")
            0L
        }
    }

    /** Count directly: no per-table live-row probe before the COUNT, and bounded registry pages. */
    fun countLiveRows(tableId: Long, snapshotId: Long): Long {
        val ctx = dsl
        if (!reads.dynamicTableExists(ctx, "ducklake_inlined_data_tables")) return 0L
        val registry = DUCKLAKE_INLINED_DATA_TABLES
        val snapshot = DUCKLAKE_SNAPSHOT
        val ceiling = ctx.select(snapshot.SCHEMA_VERSION).from(snapshot).where(snapshot.SNAPSHOT_ID.eq(snapshotId))
        var after: Long? = null
        var inspected = 0
        var count = 0L
        while (true) {
            val page = try {
                ctx.selectDistinct(registry.SCHEMA_VERSION).from(registry)
                    .where(registry.TABLE_ID.eq(tableId)).and(registry.SCHEMA_VERSION.le(ceiling))
                    .and(after?.let { registry.SCHEMA_VERSION.gt(it) } ?: DSL.noCondition())
                    .orderBy(registry.SCHEMA_VERSION).limit(256).fetch(registry.SCHEMA_VERSION).filterNotNull()
            } catch (e: DataAccessException) {
                reads.rethrowUnlessMissingTable(e, "ducklake_inlined_data_tables", "count inlined data tables")
                return 0L
            }
            if (page.isEmpty()) return count
            inspected += page.size
            require(inspected <= 65536) { "Row-count inline-schema traversal budget exceeded" }
            count += page.sumOf { countInlinedRows(tableId, it, snapshotId) }
            if (page.size < 256) return count
            after = page.last()
        }
    }

    /** Live rows at [snapshot] (null [start]) or row versions inserted/deleted in `[start, snapshot]`. */
    fun decodedPage(
        tableId: Long, schemaVersion: Long, snapshot: Long, start: Long?, ids: List<Long>,
        after: DucklakeInlineCursor?, limit: Int,
    ): List<DucklakeInlinedChangeRow> {
        val spec11 = reads.requireReadPage(tableId, snapshot, limit, legacyVersion = if (start != null) "1.0" else null)
        val validIds = ids.size <= Spec11InlineTypes.MAX_NODES && ids.all { it >= 0 } && ids.distinct().size == ids.size
        require(schemaVersion >= 0 && validIds) {
            "Invalid inline schema/projection IDs"
        }
        require(after == null || (after.rowId >= 0 && after.beginSnapshot >= 0)) { "Negative inline page cursor" }
        if (spec11 && schemaVersion > Spec11ReadCompatibility.visibleSchemaVersion(dsl, snapshot)) {
            invalidRichMetadata("Inline schema version is not visible at the target snapshot")
        }
        projections.requireMySqlPayloadTypes(tableId, snapshot, ids)
        val inlined = reads.inlinedDataTable(dsl, tableId, schemaVersion)
        if (!reads.dynamicTableExists(dsl, inlined.name)) return emptyList()
        val sourceSnapshot = sourceSchemaSnapshot(inlined, tableId, schemaVersion, snapshot) ?: return emptyList()
        val source = columns.columnsWithParentage(tableId, sourceSnapshot, bounded = true)
        val seek = after?.let {
            inlined.rowId.gt(it.rowId).or(inlined.rowId.eq(it.rowId).and(inlined.beginSnapshot.gt(it.beginSnapshot)))
        } ?: DSL.trueCondition()
        val window = if (start == null) inlined.activeAt(snapshot) else inlined.beginSnapshot.between(start, snapshot)
            .or(inlined.endSnapshot.between(start, snapshot))
        val identityFields = listOf(inlined.rowId, inlined.beginSnapshot, inlined.endSnapshot)
        if (!spec11) {
            // Legacy CDC uses the source-era types and NULL-fills absent fields, including fields with
            // initial defaults. Ordinary reads and final-1.1 CDC deliberately use different projections.
            val projection = projections.projection(source, ids, decode = true, readProjections = emptyMap())
            // A NULL identity cannot be resumed. Expose malformed keys for validation instead of
            // letting the seek predicate silently filter them out.
            val legacySeek = seek.or(inlined.rowId.isNull).or(inlined.beginSnapshot.isNull)
            val candidates = dsl.select(identityFields + projection.fields)
                .from(inlined.table).where(window).and(legacySeek)
                .orderBy(inlined.rowId.asc().nullsFirst(), inlined.beginSnapshot.asc().nullsFirst()).limit(limit + 1)
                .asTable("inline_candidates")
            return LegacyInlineCdcPage(projection, after, limit).fetch(dsl, candidates)
        }
        val projected = projections.spec11Projections(inlined.name, tableId, snapshot, source, ids, decode = true)
        val route = requireNotNull(reads.spec11ReadRoute)
        val page = Spec11InlinePage(ids.map { projected.getValue(it) }, Spec11InlineSchema(source), ids, route, limit)
        val rows = dsl.select(identityFields + page.fields)
            .from(inlined.table).where(window).and(seek)
            .orderBy(inlined.rowId, inlined.beginSnapshot).limit(limit + 1)
            .fetch()
        return page.decode(rows)
    }

    fun changesBetween(
        tableId: Long,
        schemaVersion: Long,
        startSnapshot: Long,
        endSnapshot: Long,
        columnIds: List<Long>,
        decode: Boolean,
    ): List<DucklakeInlinedChangeRow> {
        projections.requireMySqlPayloadTypes(tableId, endSnapshot, columnIds)
        val inlined = reads.inlinedDataTable(dsl, tableId, schemaVersion)
        if (!reads.dynamicTableExists(dsl, inlined.name)) return emptyList()
        val sourceSchemaSnapshot = sourceSchemaSnapshot(inlined, tableId, schemaVersion, endSnapshot)
            ?: return emptyList()
        val allSourceColumns = columns.columnsWithParentage(tableId, sourceSchemaSnapshot)
        val readProjections =
            projections.spec11Projections(inlined.name, tableId, endSnapshot, allSourceColumns, columnIds, decode)
        val rowIdField = inlined.rowId
        val projection = projections.projection(allSourceColumns, columnIds, decode, readProjections)

        val projected: MutableList<Field<*>> = ArrayList(columnIds.size + 3)
        projected.add(rowIdField)
        projected.add(inlined.beginSnapshot)
        projected.add(inlined.endSnapshot)
        projected.addAll(projection.fields)
        return try {
            dsl.select(projected)
                .from(inlined.table)
                .where(inlined.beginSnapshot.between(startSnapshot, endSnapshot)
                    .or(inlined.endSnapshot.between(startSnapshot, endSnapshot)))
                .orderBy(rowIdField)
                .fetch()
                .map { rec -> projection.changeRow(rec, decode) }
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlined.name, "read inlined changes")
            emptyList()
        }
    }

    fun readInlinedData(
        tableId: Long,
        schemaVersion: Long,
        snapshotId: Long,
        requested: List<DucklakeColumn>,
        decode: Boolean,
    ): List<List<Any?>> {
        if (requested.isEmpty() && reads.strictReads) {
            throw DucklakeInvalidOperationException(
                "Opt-in reader requires a nonempty projection; use countInlinedRows for counts",
            )
        }
        val ids = requested.map { it.columnId }
        projections.requireMySqlPayloadTypes(tableId, snapshotId, ids)

        val inlined = reads.inlinedDataTable(dsl, tableId, schemaVersion)

        if (!reads.dynamicTableExists(dsl, inlined.name)) return emptyList()
        val sourceSchemaSnapshot = sourceSchemaSnapshot(inlined, tableId, schemaVersion, snapshotId)
            ?: return emptyList()

        val allSourceColumns = columns.columnsWithParentage(tableId, sourceSchemaSnapshot)
        val readProjections = projections.ordinaryProjections(inlined.name, tableId, snapshotId, allSourceColumns, ids, decode)
        val projection = projections.projection(allSourceColumns, ids, decode, readProjections)

        return try {
            // A zero-column legacy projection still selects row identity to preserve cardinality.
            val result = dsl.select(projection.fields.ifEmpty { listOf(inlined.rowId) })
                .from(inlined.table)
                .where(inlined.activeAt(snapshotId))
                .orderBy(inlined.rowId)
                .fetch()

            val columnCount = requested.size
            val rows: MutableList<List<Any?>> = ArrayList(result.size)
            for (rec in result) {
                val row: MutableList<Any?> = ArrayList(columnCount)
                for (i in 0 until columnCount) {
                    row.add(projection.value(i, rec.get(i), decode))
                }
                rows.add(row)
            }
            rows
        }
        catch (e: DataAccessException) {
            // The table may not exist if it never received data or its rows were flushed to Parquet.
            // Only that case is "no rows".
            reads.rethrowUnlessMissingTable(e, inlined.name, "read inlined data")
            emptyList()
        }
    }

    /** Same filter and row_id order as [readInlinedData], so the values line up with its rows. */
    fun readInlinedBeginSnapshots(tableId: Long, schemaVersion: Long, snapshotId: Long): List<Long> {
        val inlined = reads.inlinedDataTable(dsl, tableId, schemaVersion)
        if (!reads.dynamicTableExists(dsl, inlined.name)) return emptyList()
        return try {
            dsl.select(inlined.beginSnapshot)
                .from(inlined.table)
                .where(inlined.activeAt(snapshotId))
                .orderBy(inlined.rowId)
                .fetch()
                .map { it.get(inlined.beginSnapshot) }
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlined.name, "read inlined begin_snapshots")
            emptyList()
        }
    }

    /** Same filter and row_id order as [readInlinedData], so the ids line up with its rows. */
    fun readInlinedRowIds(tableId: Long, schemaVersion: Long, snapshotId: Long): List<Long> {
        val inlined = reads.inlinedDataTable(dsl, tableId, schemaVersion)
        if (!reads.dynamicTableExists(dsl, inlined.name)) return emptyList()
        val rowId = inlined.rowId
        return try {
            dsl.select(rowId)
                .from(inlined.table)
                .where(inlined.activeAt(snapshotId))
                .orderBy(rowId)
                .fetch()
                .map { it.get(rowId) }
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlined.name, "read inlined row_ids")
            emptyList()
        }
    }

    private fun sourceSchemaSnapshot(inlined: InlinedDataTable, tableId: Long, version: Long, snapshot: Long): Long? {
        val resolved = JdbcDucklakeSchemaVersionQueries(dsl, reads.metadata).resolve(tableId, version, snapshot)
        if (resolved == null && reads.metadata.fetchOne(dsl, dsl.selectOne().from(inlined.table).limit(1)) != null) {
            throw DucklakeCatalogCorruptionException(
                "Cannot resolve inline schema $version for table $tableId: snapshot boundary evidence is missing",
            )
        }
        return resolved
    }

    /**
     * Metadata-only keyset page of `ducklake_inlined_data_tables` registrations for [tableId] with
     * `schema_version <=` the schema version of [snapshotId], ascending by `schema_version`, without
     * probing physical inline tables or row liveness.
     */
    fun listInlinedDataTableRegistrationsPage(
        ctx: DSLContext,
        tableId: Long,
        snapshotId: Long,
        afterSchemaVersion: Long?,
        limit: Int,
    ): List<DucklakeInlinedDataTableRegistration> {
        require(
            limit in 1..MAX_REGISTRATION_PAGE_SIZE &&
                tableId >= 0 &&
                snapshotId >= 0 &&
                (afterSchemaVersion == null || afterSchemaVersion >= 0),
        ) {
            "Invalid inline registration page scope/cursor/limit"
        }
        val visibleVersion = visibleSchemaVersion(ctx, snapshotId)
        if (!reads.dynamicTableExists(ctx, "ducklake_inlined_data_tables")) return emptyList()
        val textMaximum = minOf(Spec11ReadMetadataQueries.MAX_TEXT, MAX_REGISTRATION_PAGE_TEXT / (limit + 1))
        val inlined = DUCKLAKE_INLINED_DATA_TABLES.`as`("inlined")
        val tableName = DSL.substring(inlined.TABLE_NAME, 1, textMaximum + 1).`as`("table_name")
        val rows = try {
            ctx.select(inlined.TABLE_ID, tableName, inlined.SCHEMA_VERSION)
                .from(inlined)
                .where(inlined.TABLE_ID.eq(tableId))
                .and(inlined.SCHEMA_VERSION.le(visibleVersion))
                .and(afterSchemaVersion?.let { inlined.SCHEMA_VERSION.gt(it) } ?: DSL.trueCondition())
                .orderBy(inlined.SCHEMA_VERSION)
                .limit(limit + 1)
                .fetch()
        }
        catch (e: DataAccessException) {
            // ducklake_inlined_data_tables may not exist in pre-0.3 catalogs that never used inlining.
            reads.rethrowUnlessMissingTable(e, "ducklake_inlined_data_tables", "list inlined data table registrations")
            return emptyList()
        }
        if (rows.any { r -> (r.get(tableName)?.length ?: 0) > textMaximum }) {
            throw DucklakeInvalidOperationException("Metadata page text exceeds the per-cell text budget")
        }
        val keys = rows.map { r -> nonNegativeId(r, inlined.SCHEMA_VERSION) }
        if (keys.zipWithNext().any { (left, right) -> left == right }) {
            corrupt("Duplicate metadata page cursor")
        }
        return rows.take(limit).mapIndexed { index, r ->
            val rowTableId = nonNegativeId(r, inlined.TABLE_ID)
            val version = keys[index]
            val name = requiredField(r, tableName)
            if (rowTableId != tableId || name != InlinedDataTables.tableName(tableId, version)) {
                corrupt("Inline registry name disagrees with stable identity")
            }
            DucklakeInlinedDataTableRegistration(rowTableId, name, version)
        }
    }

    private fun visibleSchemaVersion(ctx: DSLContext, snapshotId: Long): Long {
        val snap = DUCKLAKE_SNAPSHOT.`as`("snap")
        val rows = ctx.select(snap.SCHEMA_VERSION).from(snap).where(snap.SNAPSHOT_ID.eq(snapshotId)).limit(2).fetch()
        if (rows.isEmpty()) {
            throw DucklakeInvalidOperationException("Metadata page snapshot is not visible in this owned view")
        }
        if (rows.size > 1) corrupt("Duplicate metadata snapshot row")
        return nonNegativeId(rows.single(), snap.SCHEMA_VERSION)
    }

    private fun nonNegativeId(row: Record, field: Field<Long>): Long =
        requiredField(row, field).also { if (it < 0) corrupt("Negative metadata page identity") }

    private fun <T : Any> requiredField(row: Record, field: Field<T>): T =
        row.get(field) ?: corrupt("NULL required ${field.name}")

    private fun corrupt(detail: String): Nothing = throw DucklakeCatalogCorruptionException(detail)

    companion object {
        const val MAX_REGISTRATION_PAGE_SIZE = 1024
        const val MAX_REGISTRATION_PAGE_TEXT = 16_777_216
    }
}
