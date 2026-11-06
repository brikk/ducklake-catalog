/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.brikk.ducklake.catalog

import org.jooq.Field
import org.jooq.Record
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType

/** SQL-bound physical cells followed by the same stable-ID/domain projection used by existing reads. */
internal class Spec11InlinePage(
    private val projections: List<Spec11InlineProjection.Projection>,
    source: Spec11InlineSchema,
    ids: List<Long>,
    route: Spec11ReadRoute,
    private val limit: Int,
) {
    private val cellLimit = minOf(Spec11InlineValues.MAX_BYTES, MAX_BYTES / ((limit + 1) * ids.size.coerceAtLeast(1)))

    val fields: List<Field<*>> = projections.mapIndexed { index, projection ->
        requirePageType(projection.type)
        val origin = source.roots[ids[index]]
        val field = when (route) {
            Spec11ReadRoute.POSTGRES -> Spec11PostgresProjection.boundedPageField(projection.field, origin, cellLimit)
            Spec11ReadRoute.MYSQL -> Spec11MySqlProjection.boundedPageField(projection.field, origin, cellLimit)
            else -> DSL.substring(DSL.cast(projection.field, SQLDataType.VARCHAR), 1, cellLimit + 1)
        }
        field.`as`("page_c$index")
    }

    fun decode(rows: List<Record>): List<DucklakeInlinedChangeRow> {
        rows.forEach(::requireBoundedRow)
        if (rows.zipWithNext().any { (left, right) -> key(left) == key(right) }) {
            corrupt("Duplicate inline row-version cursor")
        }
        val budget = Budget()
        return rows.take(limit).map { decodeRow(it, budget) }
    }

    private fun requireBoundedRow(row: Record) {
        val begin = key(row).beginSnapshot
        val end = row.get(END_SNAPSHOT, Long::class.javaObjectType)
        if (end != null && end < begin) corrupt("Inline row end precedes begin")
        for (index in projections.indices) {
            if (size(row.get(index + FIRST_VALUE)) > cellLimit) {
                invalid("Inline page cell exceeds its text/byte budget; reduce page size")
            }
        }
    }

    private fun decodeRow(row: Record, budget: Budget): DucklakeInlinedChangeRow {
        val identity = key(row)
        val values = projections.mapIndexed { index, projection ->
            decodeCell(row.get(index + FIRST_VALUE), projection, budget.remainingBytes).also(budget::spend)
        }
        val end = row.get(END_SNAPSHOT, Long::class.javaObjectType)
        budget.spend(identity.rowId)
        budget.spend(identity.beginSnapshot)
        budget.spend(end)
        return DucklakeInlinedChangeRow(identity.rowId, identity.beginSnapshot, end, values)
    }

    private fun decodeCell(raw: Any?, projection: Spec11InlineProjection.Projection, remainingBytes: Int): Any? {
        val pageTransform = projection.pageTransform
        val transform = projection.transform
        return when {
            pageTransform != null -> pageTransform(raw, remainingBytes)
            transform != null -> transform(raw, true)
            else -> Spec11InlineValues.decode(raw, projection.type)
        }
    }

    private fun key(row: Record): DucklakeInlineCursor {
        val id = row.get(ROW_ID, Long::class.javaObjectType) ?: corrupt("NULL inline row ID")
        val begin = row.get(BEGIN_SNAPSHOT, Long::class.javaObjectType) ?: corrupt("NULL inline begin snapshot")
        if (id < 0 || begin < 0) corrupt("Negative inline identity")
        return DucklakeInlineCursor(id, begin)
    }

    private class Budget {
        private var nodes = 0
        private var bytes = 0L
        val remainingBytes: Int get() = (MAX_BYTES - bytes).toInt()

        fun spend(value: Any?) = spend(value, 0)

        private fun spend(value: Any?, depth: Int) {
            if (++nodes > MAX_NODES || depth > MAX_DEPTH) invalid("Decoded inline page exceeds its node/depth budget")
            bytes += when (value) {
                is String -> 4L * value.length
                is ByteArray -> value.size.toLong()
                else -> 32L
            }
            if (bytes > MAX_BYTES) invalid("Decoded inline page exceeds its logical byte budget; reduce page size")
            when (value) {
                is Map<*, *> -> value.forEach { (key, item) -> spend(key, depth + 1); spend(item, depth + 1) }
                is List<*> -> value.forEach { spend(it, depth + 1) }
            }
        }
    }

    companion object {
        private const val MAX_BYTES = 16_777_216
        private const val MAX_NODES = 65536
        private const val MAX_DEPTH = 64
        private const val ROW_ID = 0
        private const val BEGIN_SNAPSHOT = 1
        private const val END_SNAPSHOT = 2
        private const val FIRST_VALUE = 3

        private fun size(raw: Any?): Int = when (raw) {
            is String -> raw.length
            is ByteArray -> raw.size
            else -> 0
        }

        private fun requirePageType(type: InlinedTypeNode) {
            Spec11InlineTypes.validate(type)
            if (Spec11InlineTypes.hasCompositeMapKey(type)) {
                invalid("Paged inline composite MAP keys have no Java equality that matches DuckDB")
            }
        }

        private fun invalid(detail: String): Nothing = throw DucklakeInvalidOperationException(detail)

        private fun corrupt(detail: String): Nothing = throw DucklakeCatalogCorruptionException(detail)
    }
}
