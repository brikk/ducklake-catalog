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

import dev.brikk.ducklake.catalog.SnapshotRange.overlapping
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.util.UUID

/**
 * SQL-bounded keyset pages for table, schema and column version history overlapping an inclusive
 * snapshot window `[fromSnapshot, toSnapshot]`. Shared by legacy 1.0/0.4 [JdbcDucklakeCatalog]
 * reads and final-1.1 [Spec11PlanningMetadata] reads; callers validate format admission, session
 * ownership and snapshot visibility before invoking these queries.
 */
internal class JdbcDucklakeVersionHistoryQueries(private val ctx: DSLContext) {
    fun tableVersionsPage(
        tableId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        afterBeginSnapshot: Long?,
        limit: Int,
    ): List<DucklakeTable> {
        val t = DUCKLAKE_TABLE.`as`("tv")
        val selected = listOf<Field<*>>(
            t.TABLE_ID,
            t.TABLE_UUID,
            t.BEGIN_SNAPSHOT,
            t.END_SNAPSHOT,
            t.SCHEMA_ID,
            t.TABLE_NAME,
            t.PATH,
            t.PATH_IS_RELATIVE,
        )
        val textMaximum = textLimit(selected, limit)
        val seek = afterBeginSnapshot?.let { t.BEGIN_SNAPSHOT.gt(it) } ?: DSL.trueCondition()
        val rows = ctx.select(boundedFields(selected, textMaximum))
            .from(t)
            .where(t.TABLE_ID.eq(tableId))
            .and(overlapping(t.BEGIN_SNAPSHOT, t.END_SNAPSHOT, fromSnapshot, toSnapshot))
            .and(seek)
            .orderBy(t.BEGIN_SNAPSHOT)
            .limit(limit + 1)
            .fetch()
        return checkedPage(rows, limit, textMaximum, "table-version") { id(it, t.BEGIN_SNAPSHOT) }.map { r ->
            val begin = id(r, t.BEGIN_SNAPSHOT)
            DucklakeTable(
                id(r, t.TABLE_ID),
                required(r, t.TABLE_UUID),
                begin,
                optionalEnd(r, t.END_SNAPSHOT, begin),
                id(r, t.SCHEMA_ID),
                required(r, t.TABLE_NAME),
                r.get(t.PATH),
                r.get(t.PATH_IS_RELATIVE),
            )
        }
    }

    fun schemaVersionsPage(
        schemaId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        afterBeginSnapshot: Long?,
        limit: Int,
    ): List<DucklakeSchema> {
        val schemaUuid = resolveSchemaUuid(schemaId) ?: return emptyList()
        val s = DUCKLAKE_SCHEMA.`as`("sv")
        val selected = listOf<Field<*>>(
            s.SCHEMA_ID,
            s.SCHEMA_UUID,
            s.BEGIN_SNAPSHOT,
            s.END_SNAPSHOT,
            s.SCHEMA_NAME,
            s.PATH,
            s.PATH_IS_RELATIVE,
        )
        val textMaximum = textLimit(selected, limit)
        val seek = afterBeginSnapshot?.let { s.BEGIN_SNAPSHOT.gt(it) } ?: DSL.trueCondition()
        val rows = ctx.select(boundedFields(selected, textMaximum))
            .from(s)
            .where(schemaUuidEquals(s.SCHEMA_UUID, schemaUuid))
            .and(overlapping(s.BEGIN_SNAPSHOT, s.END_SNAPSHOT, fromSnapshot, toSnapshot))
            .and(seek)
            .orderBy(s.BEGIN_SNAPSHOT)
            .limit(limit + 1)
            .fetch()
        return checkedPage(rows, limit, textMaximum, "schema-version") { id(it, s.BEGIN_SNAPSHOT) }.map { r ->
            val begin = id(r, s.BEGIN_SNAPSHOT)
            DucklakeSchema(
                id(r, s.SCHEMA_ID),
                required(r, s.SCHEMA_UUID),
                begin,
                optionalEnd(r, s.END_SNAPSHOT, begin),
                required(r, s.SCHEMA_NAME),
                r.get(s.PATH),
                r.get(s.PATH_IS_RELATIVE),
            )
        }
    }

    private fun resolveSchemaUuid(schemaId: Long): UUID? {
        val s = DUCKLAKE_SCHEMA.`as`("su")
        val uuids = ctx.selectDistinct(s.SCHEMA_UUID)
            .from(s)
            .where(s.SCHEMA_ID.eq(schemaId))
            .limit(2)
            .fetch(s.SCHEMA_UUID)
        if (uuids.isEmpty()) return null
        if (uuids.any { it == null }) corrupt("NULL required schema_uuid")
        val distinct = uuids.distinct()
        if (distinct.size > 1) corrupt("Ambiguous schema_uuid for schema_id $schemaId")
        return distinct.single()
    }

    private fun schemaUuidEquals(field: Field<UUID>, schemaUuid: UUID): Condition {
        if (ctx.dialect().family() != SQLDialect.MYSQL) return field.eq(schemaUuid)
        // MySQL stores schema_uuid as TEXT, which may use a case-sensitive collation (e.g. utf8mb4_bin)
        // with uppercase or mixed-case hex; fold ASCII hex A-F only and compare exact canonical bytes.
        var folded: Field<String> = field.coerce(String::class.java)
        for (hex in 'A'..'F') {
            folded = DSL.replace(folded, DSL.`val`(hex.toString()), DSL.`val`(hex.lowercaseChar().toString()))
        }
        return Spec11SqlBackend.bytes(ctx, folded)
            .eq(Spec11SqlBackend.bytes(ctx, DSL.`val`(schemaUuid.toString())))
    }

    fun columnVersionsPage(
        tableId: Long,
        fromSnapshot: Long,
        toSnapshot: Long,
        after: DucklakeColumnVersionCursor?,
        limit: Int,
        defaultLayout: ColumnDefaultLayout = ColumnDefaultLayout.FULL,
    ): List<DucklakeColumn> {
        val c = DUCKLAKE_COLUMN.`as`("cv")
        val selected = listOf<Field<*>>(
            c.COLUMN_ID,
            c.BEGIN_SNAPSHOT,
            c.END_SNAPSHOT,
            c.TABLE_ID,
            c.COLUMN_ORDER,
            c.COLUMN_NAME,
            c.COLUMN_TYPE,
            c.NULLS_ALLOWED,
            c.PARENT_COLUMN,
            c.INITIAL_DEFAULT,
            c.DEFAULT_VALUE,
            c.DEFAULT_VALUE_TYPE,
            c.DEFAULT_VALUE_DIALECT,
        )
        val textMaximum = textLimit(selected, limit)
        val projected = selected.map { field ->
            when {
                field.name == c.DEFAULT_VALUE_TYPE.name && !defaultLayout.hasDefaultValueType ->
                    DSL.castNull(SQLDataType.VARCHAR).`as`(field.name)
                field.name == c.DEFAULT_VALUE_DIALECT.name && !defaultLayout.hasDefaultValueDialect ->
                    DSL.castNull(SQLDataType.VARCHAR).`as`(field.name)
                field.dataType.isString ->
                    DSL.substring(field.coerce(String::class.java), 1, textMaximum + 1).`as`(field.name)
                else -> field
            }
        }
        val seek = after?.let {
            c.BEGIN_SNAPSHOT.gt(it.beginSnapshot)
                .or(c.BEGIN_SNAPSHOT.eq(it.beginSnapshot).and(c.COLUMN_ID.gt(it.columnId)))
        } ?: DSL.trueCondition()
        val rows = ctx.select(projected)
            .from(c)
            .where(c.TABLE_ID.eq(tableId))
            .and(overlapping(c.BEGIN_SNAPSHOT, c.END_SNAPSHOT, fromSnapshot, toSnapshot))
            .and(seek)
            .orderBy(c.BEGIN_SNAPSHOT, c.COLUMN_ID)
            .limit(limit + 1)
            .fetch()
        val checked = checkedPage(rows, limit, textMaximum, "column-version") { r ->
            DucklakeColumnVersionCursor(id(r, c.BEGIN_SNAPSHOT), id(r, c.COLUMN_ID))
        }
        return checked.map { r ->
            val begin = id(r, c.BEGIN_SNAPSHOT)
            DucklakeColumn(
                id(r, c.COLUMN_ID),
                begin,
                optionalEnd(r, c.END_SNAPSHOT, begin),
                id(r, c.TABLE_ID),
                id(r, c.COLUMN_ORDER),
                required(r, c.COLUMN_NAME),
                required(r, c.COLUMN_TYPE),
                required(r, c.NULLS_ALLOWED),
                optionalId(r, c.PARENT_COLUMN),
                r.get(c.INITIAL_DEFAULT),
                r.get(c.DEFAULT_VALUE),
                r.get(c.DEFAULT_VALUE_TYPE),
                r.get(c.DEFAULT_VALUE_DIALECT),
            )
        }
    }

    private fun boundedFields(fields: List<Field<*>>, textMaximum: Int): List<Field<*>> = fields.map { field ->
        if (!field.dataType.isString) field
        else DSL.substring(field.coerce(String::class.java), 1, textMaximum + 1).`as`(field.name)
    }

    private fun textLimit(fields: List<Field<*>>, limit: Int): Int {
        val stringColumns = fields.count { it.dataType.isString }.coerceAtLeast(1)
        return minOf(Spec11ReadMetadataQueries.MAX_TEXT, MAX_PAGE_TEXT / ((limit + 1) * stringColumns))
    }

    private fun <R : Record, K> checkedPage(
        rows: List<R>,
        limit: Int,
        textMaximum: Int,
        kind: String,
        key: (R) -> K,
    ): List<R> {
        if (rows.any { r -> r.intoArray().any { it is String && it.length > textMaximum } }) {
            throw DucklakeInvalidOperationException("Metadata page text exceeds the per-cell text budget")
        }
        if (rows.zipWithNext().any { (left, right) -> key(left) == key(right) }) {
            corrupt("Duplicate $kind page cursor")
        }
        return rows.take(limit)
    }

    private fun id(row: Record, field: Field<Long>): Long = nonNegative(required(row, field))

    private fun optionalId(row: Record, field: Field<Long>): Long? = row.get(field)?.let(::nonNegative)

    private fun optionalEnd(row: Record, field: Field<Long>, begin: Long): Long? {
        val end = optionalId(row, field) ?: return null
        if (end <= begin) corrupt("Version end_snapshot does not follow begin_snapshot")
        return end
    }

    private fun <T : Any> required(row: Record, field: Field<T>): T =
        row.get(field) ?: corrupt("NULL required ${field.name}")

    private fun nonNegative(value: Long): Long = value.also { if (it < 0) corrupt("Negative metadata page identity") }

    private fun corrupt(detail: String): Nothing = throw DucklakeCatalogCorruptionException(detail)

    companion object {
        const val MAX_PAGE_SIZE = 1024
        private const val MAX_PAGE_TEXT = 16_777_216

        fun requireRangeAndLimit(scopeId: Long, fromSnapshot: Long, toSnapshot: Long, limit: Int) {
            require(limit in 1..MAX_PAGE_SIZE) { "Version-history page requires limit in 1..$MAX_PAGE_SIZE" }
            require(scopeId >= 0) { "Version-history page requires nonnegative scope ID" }
            require(fromSnapshot >= 0 && toSnapshot >= fromSnapshot) {
                "Version-history page requires 0 <= fromSnapshot <= toSnapshot"
            }
        }

        fun requireBeginCursor(afterBeginSnapshot: Long?) {
            require(afterBeginSnapshot == null || afterBeginSnapshot >= 0) {
                "Version-history page requires nonnegative cursor"
            }
        }

        fun requireColumnCursor(after: DucklakeColumnVersionCursor?) {
            require(after == null || (after.beginSnapshot >= 0 && after.columnId >= 0)) {
                "Column-version page requires nonnegative cursor"
            }
        }
    }
}
