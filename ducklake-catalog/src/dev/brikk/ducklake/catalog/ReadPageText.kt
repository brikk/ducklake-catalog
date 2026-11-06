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
import org.jooq.Table
import org.jooq.impl.DSL

/**
 * Bounds the metadata text an SQL-paged read transfers: text columns are truncated one character past
 * the limit in SQL, and a value that reaches past the limit fails the read instead of being cut.
 */
internal object ReadPageText {
    private const val MAX_PAGE_TEXT_CHARACTERS = 16_777_216
    private const val TEXT_COLUMNS_PER_ROW = 6

    /** Per-value limit for a page of [limit] rows, so one page stays within a fixed character total. */
    fun associationLimit(limit: Int): Int =
        minOf(Spec11ReadMetadataQueries.MAX_TEXT, MAX_PAGE_TEXT_CHARACTERS / ((limit + 1) * TEXT_COLUMNS_PER_ROW))

    /** Every field of [table], text truncated past [maximum] and aliased `<prefix>_<index>`. */
    fun boundedRecordFields(table: Table<*>, prefix: String, maximum: Int): List<Field<*>> =
        table.fields().mapIndexed { index, field ->
            val bounded = when {
                // Not in these DTOs; never transfer unused secret material.
                field.name == "encryption_key" -> DSL.inline(null as String?)
                field.dataType.isString -> DSL.substring(field.coerce(String::class.java), 1, maximum + 1)
                else -> field
            }
            bounded.`as`("${prefix}_$index")
        }

    /** The [table] record held by [row]'s values starting at [offset] (see [boundedRecordFields]). */
    fun <R : Record> recordSlice(ctx: DSLContext, table: Table<R>, row: Record, offset: Int): R =
        ctx.newRecord(table).apply { fromArray(*row.intoArray().copyOfRange(offset, offset + table.fields().size)) }

    fun pageText(field: Field<String>, limit: Int?): Field<String> =
        if (limit == null) field else DSL.substring(field, 1, Spec11ReadMetadataQueries.MAX_TEXT + 1)

    fun requirePageText(row: Record, maximum: Int = Spec11ReadMetadataQueries.MAX_TEXT) {
        if (row.intoArray().any { it is String && it.length > maximum }) {
            invalidRichMetadata("Read-page text exceeds the qualification budget")
        }
    }
}
