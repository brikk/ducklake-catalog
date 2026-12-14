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

import com.fasterxml.jackson.databind.ObjectMapper
import io.airlift.json.JsonCodec
import io.airlift.json.JsonCodecFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** Constructor compatibility, Airlift/Jackson wire format, and classification rules for column defaults. */
class TestDucklakeColumnDefaultWireAndCompat {
    private fun <T> codec(type: Class<T>): JsonCodec<T> = JsonCodecFactory().jsonCodec(type)

    private fun <T> assertJson(type: Class<T>, instance: T, golden: String) {
        assertThat(codec(type).toJson(instance)).isEqualTo(golden)
    }

    private fun <T> assertRoundTrip(type: Class<T>, instance: T) {
        val c = codec(type)
        assertThat(c.fromJson(c.toJsonBytes(instance))).isEqualTo(instance)
    }

    @Test
    fun columnCurrentDefaultsPreserveLegacyConstructorsAndWireFormat() {
        val legacyPositional9 = DucklakeColumn(7L, 1L, 9L, 3L, 0L, "id", "BIGINT", true, 2L)
        val legacyPositional10 = DucklakeColumn(7L, 1L, 9L, 3L, 0L, "id", "BIGINT", true, 2L, "42")
        val legacyNamed10 = DucklakeColumn(
            columnId = 7L,
            beginSnapshot = 1L,
            endSnapshot = 9L,
            tableId = 3L,
            columnOrder = 0L,
            columnName = "id",
            columnType = "BIGINT",
            nullsAllowed = true,
            parentColumn = 2L,
            initialDefault = "42",
        )
        assertThat(legacyPositional10).isEqualTo(legacyNamed10)
        assertThat(legacyPositional9.defaultValue).isNull()
        assertThat(legacyPositional9.defaultValueType).isNull()
        assertThat(legacyPositional9.defaultValueDialect).isNull()
        assertThat(legacyPositional10.defaultValue).isNull()
        assertThat(legacyPositional10.currentDefault())
            .isEqualTo(DucklakeColumnDefault(DucklakeColumnDefaultKind.NONE, null, null, null))

        // Java binary compatibility: both the 10-arg compatibility constructor and 13-arg canonical record constructor exist.
        val legacyParamTypes = arrayOf<Class<*>>(
            Long::class.javaPrimitiveType!!,
            Long::class.javaPrimitiveType!!,
            Long::class.javaObjectType,
            Long::class.javaPrimitiveType!!,
            Long::class.javaPrimitiveType!!,
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType!!,
            Long::class.javaObjectType,
            String::class.java,
        )
        val legacyCtor = DucklakeColumn::class.java.getConstructor(*legacyParamTypes)
        val canonicalCtor = DucklakeColumn::class.java.getConstructor(
            *legacyParamTypes,
            String::class.java,
            String::class.java,
            String::class.java,
        )
        val fromLegacyJava = legacyCtor.newInstance(7L, 1L, 9L, 3L, 0L, "id", "BIGINT", true, 2L, "42")
        val fromCanonicalJava = canonicalCtor.newInstance(
            7L, 1L, 9L, 3L, 0L, "id", "BIGINT", true, 2L, "42", "99", "literal", "duckdb",
        )
        assertThat(fromLegacyJava).isEqualTo(legacyPositional10)
        assertThat(fromCanonicalJava).isEqualTo(
            legacyPositional10.copy(defaultValue = "99", defaultValueType = "literal", defaultValueDialect = "duckdb"),
        )
        assertThat(fromCanonicalJava.copy(columnName = "renamed").defaultValue).isEqualTo("99")
        assertThat(fromCanonicalJava.copy(columnName = "renamed").defaultValueType).isEqualTo("literal")
        assertThat(fromCanonicalJava.copy(columnName = "renamed").defaultValueDialect).isEqualTo("duckdb")
        assertThat(DucklakeColumn::class.java.recordComponents.map { it.name })
            .containsExactly(
                "columnId",
                "beginSnapshot",
                "endSnapshot",
                "tableId",
                "columnOrder",
                "columnName",
                "columnType",
                "nullsAllowed",
                "parentColumn",
                "initialDefault",
                "defaultValue",
                "defaultValueType",
                "defaultValueDialect",
            )

        val airlift = codec(DucklakeColumn::class.java)
        val jackson = ObjectMapper()
        val legacyJson =
            """{"columnId":7,"beginSnapshot":1,"endSnapshot":9,"tableId":3,"columnOrder":0,""" +
                """"columnName":"id","columnType":"BIGINT","nullsAllowed":true,"parentColumn":2,"initialDefault":"42"}"""
        assertJson(DucklakeColumn::class.java, legacyPositional10, legacyJson)
        assertThat(jackson.writeValueAsString(legacyPositional10)).isEqualTo(legacyJson)
        assertThat(jackson.readValue(legacyJson, DucklakeColumn::class.java)).isEqualTo(legacyPositional10)
        val explicitNullJson = legacyJson.removeSuffix("}") +
            ""","defaultValue":null,"defaultValueType":null,"defaultValueDialect":null}"""
        assertThat(airlift.fromJson(explicitNullJson)).isEqualTo(legacyPositional10)
        assertThat(jackson.readValue(explicitNullJson, DucklakeColumn::class.java)).isEqualTo(legacyPositional10)

        val withDefaultJson = legacyJson.removeSuffix("}") +
            ""","defaultValue":"99","defaultValueType":"literal","defaultValueDialect":"duckdb"}"""
        assertJson(DucklakeColumn::class.java, fromCanonicalJava, withDefaultJson)
        assertRoundTrip(DucklakeColumn::class.java, fromCanonicalJava)
        assertThat(jackson.writeValueAsString(fromCanonicalJava)).isEqualTo(withDefaultJson)
        assertThat(jackson.readValue(withDefaultJson, DucklakeColumn::class.java)).isEqualTo(fromCanonicalJava)

        val emptyLiteral = legacyPositional9.copy(
            initialDefault = "",
            defaultValue = "",
            defaultValueType = "literal",
            defaultValueDialect = "duckdb",
        )
        assertRoundTrip(DucklakeColumn::class.java, emptyLiteral)
        assertThat(emptyLiteral.currentDefault().kind).isEqualTo(DucklakeColumnDefaultKind.LITERAL)
        assertThat(emptyLiteral.currentDefault().literalValue()).isEmpty()
    }

    @Test
    fun columnDefaultClassificationAndWireFormatEnforceInvariants() {
        assertThat(DucklakeColumnDefault.fromMetadata(null, null, null))
            .isEqualTo(DucklakeColumnDefault(DucklakeColumnDefaultKind.NONE, null, null, null))
        assertThat(DucklakeColumnDefault.fromMetadata(null, "literal", "duckdb").kind)
            .isEqualTo(DucklakeColumnDefaultKind.NONE)
        assertThat(DucklakeColumnDefault.fromMetadata("NULL", "literal", "duckdb").kind)
            .isEqualTo(DucklakeColumnDefaultKind.NONE)
        assertThat(DucklakeColumnDefault.fromMetadata("NULL", "", "duckdb").kind)
            .isEqualTo(DucklakeColumnDefaultKind.NONE)
        assertThat(DucklakeColumnDefault.fromMetadata("NULL", null, null).kind)
            .isEqualTo(DucklakeColumnDefaultKind.NONE)
        assertThat(DucklakeColumnDefault.fromMetadata("NULL", "LITERAL", null).literalValue()).isNull()

        val literalNullLower = DucklakeColumnDefault.fromMetadata("null", "literal", "duckdb")
        assertThat(literalNullLower.kind).isEqualTo(DucklakeColumnDefaultKind.LITERAL)
        assertThat(literalNullLower.literalValue()).isEqualTo("null")
        assertThat(literalNullLower.expression()).isNull()

        val literalQuotes = DucklakeColumnDefault.fromMetadata("hi 'there'", "literal", "duckdb")
        assertThat(literalQuotes.kind).isEqualTo(DucklakeColumnDefaultKind.LITERAL)
        assertThat(literalQuotes.literalValue()).isEqualTo("hi 'there'")

        val legacyUntypedLiteral = DucklakeColumnDefault.fromMetadata("42", null, null)
        assertThat(legacyUntypedLiteral.kind).isEqualTo(DucklakeColumnDefaultKind.LITERAL)
        assertThat(legacyUntypedLiteral.literalValue()).isEqualTo("42")

        val exprNullString = DucklakeColumnDefault.fromMetadata("'NULL'", "expression", "duckdb")
        assertThat(exprNullString.kind).isEqualTo(DucklakeColumnDefaultKind.EXPRESSION)
        assertThat(exprNullString.literalValue()).isNull()
        assertThat(exprNullString.expression()).isEqualTo("'NULL'")
        assertThat(exprNullString.dialect).isEqualTo("duckdb")

        val exprNullKeyword = DucklakeColumnDefault.fromMetadata("NULL", "EXPRESSION", "trino")
        assertThat(exprNullKeyword.kind).isEqualTo(DucklakeColumnDefaultKind.EXPRESSION)
        assertThat(exprNullKeyword.expression()).isEqualTo("NULL")
        assertThat(exprNullKeyword.dialect).isEqualTo("trino")

        for (unknown in listOf(
            DucklakeColumnDefault.fromMetadata(null, "expression", "duckdb"),
            DucklakeColumnDefault.fromMetadata("42", "unknown", "duckdb"),
            DucklakeColumnDefault.fromMetadata("NULL", "unknown", "duckdb"),
            DucklakeColumnDefault.fromMetadata(null, "unknown", null),
            DucklakeColumnDefault.fromMetadata("42", " literal ", "duckdb"),
        )) {
            assertThat(unknown.kind).isEqualTo(DucklakeColumnDefaultKind.UNKNOWN)
            assertThat(unknown.literalValue()).isNull()
            assertThat(unknown.expression()).isNull()
        }

        assertRoundTrip(DucklakeColumnDefault::class.java, exprNullString)
        assertJson(
            DucklakeColumnDefault::class.java,
            exprNullString,
            """{"kind":"EXPRESSION","rawValue":"'NULL'","rawType":"expression","dialect":"duckdb"}""",
        )
        assertThatThrownBy { DucklakeColumnDefault(DucklakeColumnDefaultKind.LITERAL, null, "literal", "duckdb") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { DucklakeColumnDefault(DucklakeColumnDefaultKind.LITERAL, "NULL", "literal", "duckdb") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { DucklakeColumnDefault(DucklakeColumnDefaultKind.EXPRESSION, null, "expression", "duckdb") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
