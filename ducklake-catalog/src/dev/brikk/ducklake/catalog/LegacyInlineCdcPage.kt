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

import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.Table
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType

/** Bounds JDBC payload transfer without changing the physical value that the legacy decoder receives. */
internal class LegacyInlineCdcPage(
    private val projection: InlinedReadProjections.Projection,
    private val after: DucklakeInlineCursor?,
    private val limit: Int,
) {
    fun fetch(ctx: DSLContext, candidates: Table<*>): List<DucklakeInlinedChangeRow> {
        val identity = candidates.fields().take(InlinedDataTables.METADATA_COLUMN_COUNT)
        val payload = candidates.fields().drop(identity.size)
        val cells = (limit + 1) * (identity.size + payload.size)
        if (cells > MAX_CELLS) invalidRichMetadata("Inline CDC page exceeds its cell budget; reduce page size")
        val cellLimit = minOf(Spec11InlineValues.MAX_BYTES, MAX_BYTES / cells)
        val tooLarge = payload.map { byteSize(ctx.dialect(), it).gt(cellLimit) }
        val bounded = payload.mapIndexed { index, field ->
            DSL.field("case when {0} then null else {1} end", field.dataType, tooLarge[index], field)
        }
        // Oversized cells are masked before JDBC sees them, with a separate flag to distinguish SQL NULL.
        val overflow = DSL.field(if (tooLarge.isEmpty()) DSL.falseCondition() else DSL.or(tooLarge)).`as`("inline_overflow")
        val rows = ctx.select(identity + bounded + overflow).from(candidates).orderBy(identity.take(2)).fetch()
        var previous = after
        for (row in rows) {
            val key = cursor(row)
            if (previous != null && compareValuesBy(previous, key, { it.rowId }, { it.beginSnapshot }) >= 0) {
                throw DucklakeCatalogCorruptionException("Non-increasing legacy inline CDC cursor")
            }
            previous = key
            if (row.get(overflow) == true) {
                invalidRichMetadata("Inline CDC page cell exceeds its byte budget; reduce page size")
            }
        }
        return rows.take(limit).map { projection.changeRow(it, decode = true) }
    }

    private fun cursor(row: Record): DucklakeInlineCursor {
        val id = row.get(0, Long::class.javaObjectType)
        val begin = row.get(1, Long::class.javaObjectType)
        if (id == null || begin == null) throw DucklakeCatalogCorruptionException("NULL legacy inline CDC cursor")
        val end = row.get(2, Long::class.javaObjectType)
        val validLifetime = end == null || end >= begin
        if (id < 0 || begin < 0 || !validLifetime) {
            throw DucklakeCatalogCorruptionException("Invalid legacy inline CDC row identity or lifetime")
        }
        return DucklakeInlineCursor(id, begin)
    }

    private fun byteSize(dialect: SQLDialect, field: Field<*>): Field<Int> = when (dialect.family()) {
        SQLDialect.MYSQL -> DSL.field("octet_length({0})", SQLDataType.INTEGER, field)
        SQLDialect.DUCKDB -> DSL.field("octet_length(encode(cast({0} as varchar)))", SQLDataType.INTEGER, field)
        else -> DSL.field("octet_length(cast({0} as varchar))", SQLDataType.INTEGER, field)
    }

    private companion object {
        const val MAX_BYTES = 16_777_216
        const val MAX_CELLS = 65_536
    }
}
