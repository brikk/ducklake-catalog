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
import java.util.Locale

/**
 * Coherent representation of a column version's current INSERT default metadata from
 * `ducklake_column` (`default_value`, `default_value_type`, `default_value_dialect`).
 *
 * This is distinct from [DucklakeColumn.initialDefault] (the historical value projected for rows
 * written before the column existed). `ALTER TABLE ... SET/DROP DEFAULT` evolves the current
 * default without changing `initial_default`.
 *
 * Classification checks [rawType] before inspecting [rawValue] so unrecognized default kinds fail
 * closed as [DucklakeColumnDefaultKind.UNKNOWN] rather than being misread as no default or as a
 * plain literal.
 */
@JvmRecord
@JacksonSerializedInternalJavaCompatibleClass
@JsonInclude(JsonInclude.Include.NON_NULL)
data class DucklakeColumnDefault(
    val kind: DucklakeColumnDefaultKind,
    val rawValue: String?,
    val rawType: String?,
    val dialect: String?,
) {
    init {
        when (kind) {
            DucklakeColumnDefaultKind.LITERAL -> {
                require(rawValue != null && rawValue != LITERAL_NULL_SENTINEL) {
                    "LITERAL column default requires a non-null value distinct from the NULL sentinel"
                }
            }
            DucklakeColumnDefaultKind.EXPRESSION -> {
                require(rawValue != null) {
                    "EXPRESSION column default requires non-null expression text"
                }
            }
            DucklakeColumnDefaultKind.NONE, DucklakeColumnDefaultKind.UNKNOWN -> Unit
        }
    }

    /** Plain unquoted literal value text when [kind] is [DucklakeColumnDefaultKind.LITERAL]; null otherwise. */
    @JsonIgnore
    fun literalValue(): String? = if (kind == DucklakeColumnDefaultKind.LITERAL) rawValue else null

    /** Raw SQL expression text when [kind] is [DucklakeColumnDefaultKind.EXPRESSION]; null otherwise. */
    @JsonIgnore
    fun expression(): String? = if (kind == DucklakeColumnDefaultKind.EXPRESSION) rawValue else null

    companion object {
        /**
         * DuckLake's four-character uppercase sentinel in `ducklake_column.default_value` denoting
         * no default / SQL NULL for literal-typed defaults. Lowercase `"null"` is a plain string
         * literal, not this sentinel.
         */
        const val LITERAL_NULL_SENTINEL: String = "NULL"

        /**
         * Interprets raw `ducklake_column` default metadata coherently without evaluating SQL.
         *
         * - `defaultValueType` in `{null, "", "literal"}` (case-insensitive):
         *   `defaultValue == null || defaultValue == "NULL"` -> [DucklakeColumnDefaultKind.NONE];
         *   any other value (including `""` and `"null"`) -> [DucklakeColumnDefaultKind.LITERAL].
         * - `defaultValueType` equal to `"expression"` (case-insensitive):
         *   non-null `defaultValue` -> [DucklakeColumnDefaultKind.EXPRESSION];
         *   null `defaultValue` -> [DucklakeColumnDefaultKind.UNKNOWN].
         * - Any other `defaultValueType` -> [DucklakeColumnDefaultKind.UNKNOWN].
         */
        @JvmStatic
        fun fromMetadata(
            defaultValue: String?,
            defaultValueType: String?,
            defaultValueDialect: String?,
        ): DucklakeColumnDefault {
            val kind = when (defaultValueType?.lowercase(Locale.ROOT)) {
                null, "", "literal" ->
                    if (defaultValue == null || defaultValue == LITERAL_NULL_SENTINEL) {
                        DucklakeColumnDefaultKind.NONE
                    } else {
                        DucklakeColumnDefaultKind.LITERAL
                    }
                "expression" ->
                    if (defaultValue == null) {
                        DucklakeColumnDefaultKind.UNKNOWN
                    } else {
                        DucklakeColumnDefaultKind.EXPRESSION
                    }
                else -> DucklakeColumnDefaultKind.UNKNOWN
            }
            return DucklakeColumnDefault(kind, defaultValue, defaultValueType, defaultValueDialect)
        }
    }
}

/** Classification of a column version's current INSERT default metadata. */
enum class DucklakeColumnDefaultKind {
    /** No current INSERT default (SQL NULL or DuckLake's literal `"NULL"` sentinel). */
    NONE,

    /** Plain unquoted literal value text in [DucklakeColumnDefault.literalValue]. */
    LITERAL,

    /** Raw SQL expression text in [DucklakeColumnDefault.expression], in [DucklakeColumnDefault.dialect]. */
    EXPRESSION,

    /** Unrecognized `default_value_type` or malformed expression metadata; callers must not guess. */
    UNKNOWN,
}
