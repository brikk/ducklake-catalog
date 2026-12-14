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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude

/**
 * Represents a column from the ducklake_column table.
 * [DucklakeCatalog.getTableColumns] resolves nested [columnType] values into catalog signatures;
 * parent-aware APIs instead retain stored type tags and separate parent/child rows.
 */
@JvmRecord
@JacksonSerializedInternalJavaCompatibleClass
@JsonInclude(JsonInclude.Include.NON_NULL)
data class DucklakeColumn(
    val columnId: Long,
    val beginSnapshot: Long,
    val endSnapshot: Long?,
    val tableId: Long,
    val columnOrder: Long,
    val columnName: String,
    val columnType: String,
    val nullsAllowed: Boolean,
    val parentColumn: Long?,
    /**
     * `ducklake_column.initial_default`: the value rows written BEFORE this
     * column existed must project (plain value text, not SQL-quoted — e.g.
     * `42` or `hi 'there'`). Null = no default (project SQL NULL).
     */
    val initialDefault: String? = null,
    /**
     * `ducklake_column.default_value`: raw current INSERT default metadata for this column
     * version, interpreted together with [defaultValueType] and [defaultValueDialect] via
     * [currentDefault]. Distinct from [initialDefault]: `ALTER TABLE ... SET/DROP DEFAULT`
     * evolves this value without changing [initialDefault].
     *
     * For literal defaults, uppercase `"NULL"` (like SQL `null`) is DuckLake's no-default
     * sentinel; other values are plain unquoted text (including `""`, `"null"`, and strings
     * containing quotes). For expression defaults (including DuckDB's encoding of
     * `VARCHAR DEFAULT 'NULL'` as `"'NULL'"` with `default_value_type = "expression"`), this holds
     * raw SQL expression text in [defaultValueDialect].
     */
    val defaultValue: String? = null,
    /**
     * `ducklake_column.default_value_type`: raw classification for [defaultValue] (typically
     * `"literal"`, `"expression"`, `""` on composite parents, or `null` on legacy/omitted rows).
     */
    val defaultValueType: String? = null,
    /**
     * `ducklake_column.default_value_dialect`: raw SQL dialect for [defaultValue] (for example
     * `"duckdb"`, or `null` when unspecified).
     */
    val defaultValueDialect: String? = null,
) {
    /**
     * Backwards-compatible constructor for call sites that predate current default metadata.
     */
    constructor(
        columnId: Long,
        beginSnapshot: Long,
        endSnapshot: Long?,
        tableId: Long,
        columnOrder: Long,
        columnName: String,
        columnType: String,
        nullsAllowed: Boolean,
        parentColumn: Long?,
        initialDefault: String?,
    ) : this(
        columnId,
        beginSnapshot,
        endSnapshot,
        tableId,
        columnOrder,
        columnName,
        columnType,
        nullsAllowed,
        parentColumn,
        initialDefault,
        null,
        null,
        null,
    )

    /**
     * Coherent view of this column version's current INSERT default metadata
     * ([defaultValue], [defaultValueType], [defaultValueDialect]), independent of [initialDefault].
     */
    @JsonIgnore
    fun currentDefault(): DucklakeColumnDefault =
        DucklakeColumnDefault.fromMetadata(defaultValue, defaultValueType, defaultValueDialect)
}
