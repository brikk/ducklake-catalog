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
import org.jooq.Condition
import org.jooq.Field
import org.jooq.Table
import org.jooq.impl.DSL

/**
 * A dynamic `ducklake_inlined_data_{tableId}_{schemaVersion}` table, which jOOQ codegen does not know,
 * with its row-identity and snapshot-range fields.
 */
internal data class InlinedDataTable(
    val name: String,
    val table: Table<*>,
    val beginSnapshot: Field<Long>,
    val endSnapshot: Field<Long>,
    val rowId: Field<Long>,
) {
    fun activeAt(snapshotId: Long): Condition {
        return activeAt(beginSnapshot, endSnapshot, snapshotId)
    }

    companion object {
        fun of(tableId: Long, schemaVersion: Long, columns: InlinedDataTables.MetadataColumns): InlinedDataTable {
            val name = "ducklake_inlined_data_${tableId}_$schemaVersion"
            return InlinedDataTable(
                name,
                DSL.table(DSL.name(name)),
                DSL.field(DSL.name(columns.beginSnapshot), Long::class.java),
                DSL.field(DSL.name(columns.endSnapshot), Long::class.java),
                DSL.field(DSL.name(columns.rowId), Long::class.java),
            )
        }
    }
}
