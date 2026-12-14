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
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeColumnRecord
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.util.Locale

/** `ducklake_column` reads at a snapshot, as flat rows or as top-level columns with composite type strings. */
internal class JdbcDucklakeColumnReads(private val reads: JdbcDucklakeReadContext) {

    fun tableColumns(tableId: Long, snapshotId: Long): List<DucklakeColumn> {
        val allColumns = columnsWithParentage(tableId, snapshotId)

        val childrenByParent: MutableMap<Long, MutableList<DucklakeColumn>> = mutableMapOf()
        for (column in allColumns) {
            column.parentColumn?.let { parent ->
                childrenByParent.getOrPut(parent) { mutableListOf() }.add(column)
            }
        }

        val topLevelColumns: MutableList<DucklakeColumn> = mutableListOf()
        for (column in allColumns) {
            if (column.parentColumn == null) {
                topLevelColumns.add(
                    column.copy(
                        columnType = resolveColumnType(column, childrenByParent),
                        parentColumn = null,
                    ),
                )
            }
        }

        return topLevelColumns
    }

    /**
     * Every active column row, children keeping their `parent_column`. [bounded] length-checks text and
     * caps the row count; it defaults to on when the opt-in reader reads a 1.1 catalog.
     */
    fun columnsWithParentage(
        tableId: Long,
        snapshotId: Long,
        bounded: Boolean = reads.readsSpec11Catalog(reads.dsl),
    ): List<DucklakeColumn> {
        val col = DUCKLAKE_COLUMN.`as`("col")
        val ctx = reads.dsl
        val defaultLayout = reads.columnDefaultLayout(ctx)
        val maxText = Spec11ReadMetadataQueries.MAX_TEXT
        val fields = col.fields().map { field ->
            when {
                field.name == col.DEFAULT_VALUE_TYPE.name && !defaultLayout.hasDefaultValueType ->
                    DSL.castNull(SQLDataType.VARCHAR).`as`(field.name)
                field.name == col.DEFAULT_VALUE_DIALECT.name && !defaultLayout.hasDefaultValueDialect ->
                    DSL.castNull(SQLDataType.VARCHAR).`as`(field.name)
                bounded && field.dataType.isString ->
                    DSL.substring(field.coerce(String::class.java), 1, maxText + 1).`as`(field.name)
                else -> field
            }
        }
        val query = ctx.select(fields).from(col)
            .where(col.TABLE_ID.eq(tableId))
            .and(activeAt(col, snapshotId))
            .orderBy(col.COLUMN_ORDER, col.COLUMN_ID)
        val rows = if (bounded) query.limit(Spec11InlineTypes.MAX_NODES + 1).fetch { row ->
            if (row.intoArray().any { it is String && it.length > maxText }) {
                invalidRichMetadata("Final-1.1 column text exceeds $maxText characters")
            }
            val record = row.into(col)
            requireSpec11ColumnIdentity(record)
            toDucklakeColumn(record)
        }
            else query.fetch { toDucklakeColumn(it.into(col)) }
        // Validate before legacy type-string reconstruction can recurse through corrupt metadata.
        if (bounded) Spec11InlineSchema(rows)
        return rows
    }

    private fun requireSpec11ColumnIdentity(row: DucklakeColumnRecord) {
        val required = listOf(
            row.columnId, row.tableId, row.beginSnapshot, row.columnOrder, row.columnName, row.columnType,
            row.nullsAllowed,
        )
        if (required.any { it == null }) {
            throw DucklakeCatalogCorruptionException(
                "NULL required identity/type/nullability in final-1.1 column metadata",
            )
        }
    }

    private fun resolveColumnType(column: DucklakeColumn, childrenByParent: Map<Long, List<DucklakeColumn>>): String {
        val columnType = column.columnType
        val children = childrenByParent.getOrDefault(column.columnId, emptyList())
        return when (columnType.lowercase(Locale.ROOT)) {
            "list" -> {
                if (children.size != 1) {
                    throw DucklakeCatalogCorruptionException(
                        "List column must have exactly one child column: ${column.columnName}",
                    )
                }
                "list<" + resolveColumnType(children[0], childrenByParent) + ">"
            }
            "struct" -> {
                val fields = children.joinToString(",") { child ->
                    DucklakeTypeSignature.fieldName(child.columnName) + ":" + resolveColumnType(child, childrenByParent)
                }
                "struct<$fields>"
            }
            "map" -> {
                if (children.size != 2) {
                    throw DucklakeCatalogCorruptionException(
                        "Map column must have exactly two child columns: ${column.columnName}",
                    )
                }
                val key = resolveColumnType(children[0], childrenByParent)
                val value = resolveColumnType(children[1], childrenByParent)
                "map<$key,$value>"
            }
            else -> columnType
        }
    }
}
