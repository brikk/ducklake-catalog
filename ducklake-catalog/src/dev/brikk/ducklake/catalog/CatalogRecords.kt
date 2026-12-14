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

import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeColumnRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeSchemaRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeSnapshotChangesRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeSnapshotRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableRecord
import dev.brikk.ducklake.catalog.schema.tables.records.DucklakeTableStatsRecord

/**
 * DuckLake declares most BIGINT columns without NOT NULL, so the generated accessors return `Long?`.
 * Optional columns such as `file_order` read as zero when NULL, matching `ResultSet.getLong()`.
 */
internal fun orZero(value: Long?): Long = value ?: 0L

internal fun toDucklakeColumn(r: DucklakeColumnRecord): DucklakeColumn {
    return DucklakeColumn(
        orZero(r.columnId),
        orZero(r.beginSnapshot),
        r.endSnapshot,
        orZero(r.tableId),
        orZero(r.columnOrder),
        r.columnName!!,
        r.columnType!!,
        r.nullsAllowed == true,
        r.parentColumn,
        r.initialDefault,
        r.defaultValue,
        r.defaultValueType,
        r.defaultValueDialect,
    )
}

internal fun toDucklakeSnapshot(r: DucklakeSnapshotRecord): DucklakeSnapshot {
    return DucklakeSnapshot(
        r.snapshotId,
        checkNotNull(r.snapshotTime) { "snapshot_time is null for snapshot_id=${r.snapshotId}" }.toInstant(),
        orZero(r.schemaVersion),
        orZero(r.nextCatalogId),
        orZero(r.nextFileId),
    )
}

internal fun toDucklakeSnapshotChange(r: DucklakeSnapshotChangesRecord): DucklakeSnapshotChange {
    return DucklakeSnapshotChange(
        r.snapshotId,
        r.changesMade,
        r.author,
        r.commitMessage,
        r.commitExtraInfo,
    )
}

internal fun toDucklakeSchema(r: DucklakeSchemaRecord): DucklakeSchema {
    return DucklakeSchema(
        r.schemaId,
        r.schemaUuid!!,
        orZero(r.beginSnapshot),
        r.endSnapshot,
        r.schemaName!!,
        r.path,
        r.pathIsRelative,
    )
}

internal fun toDucklakeTable(r: DucklakeTableRecord): DucklakeTable {
    return DucklakeTable(
        orZero(r.tableId),
        r.tableUuid!!,
        orZero(r.beginSnapshot),
        r.endSnapshot,
        orZero(r.schemaId),
        r.tableName!!,
        r.path,
        r.pathIsRelative,
    )
}

internal fun toDucklakeTableStats(r: DucklakeTableStatsRecord): DucklakeTableStats {
    return DucklakeTableStats(
        orZero(r.tableId),
        orZero(r.recordCount),
        orZero(r.fileSizeBytes),
    )
}
