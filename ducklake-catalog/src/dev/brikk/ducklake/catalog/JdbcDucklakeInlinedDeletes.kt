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
import org.jooq.Field
import org.jooq.Table
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import java.util.Locale

/**
 * Reads of `ducklake_inlined_delete_<tableId>(file_id, row_id, begin_snapshot)` (upstream
 * data_inlining.md): `file_id` is the data file, `row_id` the deleted row's file-local position. The
 * table has no end_snapshot: rows accumulate until compaction rewrites the data file. DuckDB creates it
 * lazily the first time DATA_INLINING_ROW_LIMIT inlines a deletion, so its absence is the common case.
 */
internal class JdbcDucklakeInlinedDeletes(private val reads: JdbcDucklakeReadContext) {
    private val dsl get() = reads.dsl

    fun hasInlinedDeletes(tableId: Long, snapshotId: Long): Boolean {
        val inlinedDeleteName = tableName(tableId)
        if (!reads.dynamicTableExists(dsl, inlinedDeleteName)) return false
        val tab: Table<*> = DSL.table(DSL.name(inlinedDeleteName))
        val beginSnapshot: Field<Long> = DSL.field(DSL.name("begin_snapshot"), Long::class.java)
        return try {
            dsl.fetchExists(
                DSL.selectOne()
                    .from(tab)
                    .where(beginSnapshot.le(snapshotId)),
            )
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlinedDeleteName, "probe inlined deletions")
            false
        }
    }

    fun getInlinedDeletes(tableId: Long, snapshotId: Long): Map<Long, Set<Long>> {
        val inlinedDeleteName = tableName(tableId)
        if (!reads.dynamicTableExists(dsl, inlinedDeleteName)) return emptyMap()
        val tab: Table<*> = DSL.table(DSL.name(inlinedDeleteName))
        val fileId: Field<Long> = DSL.field(DSL.name("file_id"), Long::class.java)
        val rowId: Field<Long> = DSL.field(DSL.name("row_id"), Long::class.java)
        val beginSnapshot: Field<Long> = DSL.field(DSL.name("begin_snapshot"), Long::class.java)
        return try {
            val result = dsl.select(fileId, rowId)
                .from(tab)
                .where(beginSnapshot.le(snapshotId))
                .fetch()
            val grouped: MutableMap<Long, MutableSet<Long>> = mutableMapOf()
            for (rec in result) {
                val fid = rec.get(fileId)
                val rid = rec.get(rowId)
                if (fid == null || rid == null) {
                    continue
                }
                grouped.getOrPut(fid) { mutableSetOf() }.add(rid)
            }
            grouped
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlinedDeleteName, "read inlined deletions")
            emptyMap()
        }
    }

    /** Same distinct file/position semantics as getInlinedDeletes, without transferring positions. */
    fun countActiveFileDeletes(tableId: Long, snapshotId: Long): Long {
        val ctx = dsl
        val name = tableName(tableId)
        if (!reads.dynamicTableExists(ctx, name)) return 0L
        val deleted = DSL.table(DSL.name(name)).`as`("deleted")
        fun id(column: String) = DSL.field(DSL.name("deleted", column), Long::class.javaObjectType)
        val fileId = id("file_id")
        val position = id("row_id")
        val file = DUCKLAKE_DATA_FILE.`as`("active_file")
        val positions = ctx.selectDistinct(fileId, position).from(deleted)
            .where(id("begin_snapshot").le(snapshotId))
            .and(fileId.isNotNull).and(position.isNotNull)
            .andExists(ctx.selectOne().from(file).where(file.TABLE_ID.eq(tableId))
                .and(file.DATA_FILE_ID.eq(fileId)).and(activeAt(file, snapshotId)))
            .asTable("positions")
        return try {
            reads.metadata.fetchOne(ctx, ctx.select(DSL.count().cast(Long::class.javaObjectType)).from(positions))
                ?.value1() ?: 0L
        } catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, name, "count inlined file deletions")
            0L
        }
    }

    fun getInlinedFileDeletesBetween(
        tableId: Long,
        startSnapshot: Long,
        endSnapshot: Long,
    ): List<DucklakeInlinedFileDelete> {
        val inlinedDeleteName = tableName(tableId)
        if (!reads.dynamicTableExists(dsl, inlinedDeleteName)) return emptyList()
        val tab: Table<*> = DSL.table(DSL.name(inlinedDeleteName))
        val fileId: Field<Long> = DSL.field(DSL.name("file_id"), Long::class.java)
        val rowId: Field<Long> = DSL.field(DSL.name("row_id"), Long::class.java)
        val beginSnapshot: Field<Long> = DSL.field(DSL.name("begin_snapshot"), Long::class.java)
        return try {
            dsl.select(fileId, rowId, beginSnapshot)
                .from(tab)
                .where(beginSnapshot.between(startSnapshot, endSnapshot))
                .fetch()
                .mapNotNull { rec ->
                    val fid = rec.get(fileId)
                    val pos = rec.get(rowId)
                    val snap = rec.get(beginSnapshot)
                    if (fid == null || pos == null || snap == null) null else DucklakeInlinedFileDelete(fid, pos, snap)
                }
        }
        catch (e: DataAccessException) {
            reads.rethrowUnlessMissingTable(e, inlinedDeleteName, "read inlined file-deletes")
            emptyList()
        }
    }

    fun getInlinedFileDeletesBetweenPage(
        tableId: Long, startSnapshot: Long, endSnapshot: Long, after: DucklakeInlinedFileDeleteCursor?, limit: Int,
    ): List<DucklakeInlinedFileDelete> {
        val spec11 = reads.requireReadPage(tableId, endSnapshot, limit, legacyVersion = "1.0")
        require(startSnapshot in 0..endSnapshot) { "Invalid inlined file-delete window" }
        require(after == null || listOf(after.dataFileId, after.position, after.snapshotId).all { it >= 0 }) {
            "Invalid inlined file-delete cursor"
        }
        val namespace = InlinedDeleteLedgerNamespace(dsl, reads.metadata)
        val ledger = namespace.findLedger(tableName(tableId), requireMySqlInnoDb = reads.strictReads) ?: return emptyList()
        val ctx = namespace.qualifiedContext
        requirePositionDeleteLayout(namespace, ledger.name)
        val file = DSL.field(DSL.quotedName("file_id"), Long::class.javaObjectType)
        val position = DSL.field(DSL.quotedName("row_id"), Long::class.javaObjectType)
        val snapshot = DSL.field(DSL.quotedName("begin_snapshot"), Long::class.javaObjectType)
        val seek = after?.let {
            file.gt(it.dataFileId)
                .or(file.eq(it.dataFileId).and(position.gt(it.position)))
                .or(file.eq(it.dataFileId).and(position.eq(it.position)).and(snapshot.gt(it.snapshotId)))
        } ?: DSL.trueCondition()
        // The unpaged legacy API ignores incomplete positional records; filter before LIMIT.
        val complete = if (spec11) DSL.noCondition() else file.isNotNull.and(position.isNotNull)
        val rows = ctx.select(file, position, snapshot).from(ledger)
            .where(snapshot.between(startSnapshot, endSnapshot)).and(complete).and(seek)
            .orderBy(file, position, snapshot).limit(limit + 1)
            .fetch { r ->
                reads.requireReadDescriptor(listOf(r.value1(), r.value2(), r.value3()), paged = true)
                DucklakeInlinedFileDelete(r.value1()!!, r.value2()!!, r.value3()!!)
            }
        var previous = after
        for (row in rows) {
            val key = DucklakeInlinedFileDeleteCursor(row.dataFileId, row.position, row.snapshotId)
            if (previous != null && compareValuesBy(previous, key, { it.dataFileId }, { it.position }, { it.snapshotId }) >= 0) {
                throw DucklakeCatalogCorruptionException("Non-increasing inlined file-delete cursor")
            }
            previous = key
        }
        return rows.take(limit)
    }

    private fun requirePositionDeleteLayout(namespace: InlinedDeleteLedgerNamespace, table: String) {
        val ctx = namespace.qualifiedContext
        val c = DSL.table(DSL.sql("information_schema.columns")).`as`("c")
        fun text(name: String) = DSL.field(DSL.name("c", name), String::class.java)
        val rows = ctx.select(DSL.substring(text("column_name"), 1, 129), DSL.substring(text("data_type"), 1, 129))
            .from(c)
            .where(namespace.informationSchemaScope(table))
            .orderBy(text("column_name")).limit(4)
            .fetch { it.value1() to it.value2()?.uppercase(Locale.ROOT) }
        if (rows != listOf("begin_snapshot" to "BIGINT", "file_id" to "BIGINT", "row_id" to "BIGINT")) {
            invalidRichMetadata("Unsupported positional inline-delete physical layout")
        }
    }

    private fun tableName(tableId: Long) = "ducklake_inlined_delete_$tableId"
}
