/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.brikk.ducklake.catalog

import io.airlift.json.JsonCodecFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.DriverManager
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.ZoneOffset
import javax.sql.rowset.serial.SerialBlob

class TestSpec11InlineValues {
    class DuckDBStruct(private val fields: Map<Any?, Any?>) {
        fun getMap(): Map<Any?, Any?> = fields
    }

    private fun jdbcStruct(values: Array<Any?>): java.sql.Struct = object : java.sql.Struct {
        override fun getSQLTypeName() = "STRUCT"
        override fun getAttributes(): Array<Any?> = values.clone()
        override fun getAttributes(map: MutableMap<String, Class<*>>?): Array<Any?> = values.clone()
    }

    private fun leaf(type: String) = InlinedTypeNode(type, "v")
    private fun decode(raw: Any?, type: String) = Spec11InlineValues.decode(raw, leaf(type))

    @Test
    fun strictStructTextIsByNameCompleteAndDuplicateFree() {
        val type =
            InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("int32", "a"), InlinedTypeNode("varchar", "b")))
        assertThat(Spec11InlineValues.decode("{'B':'NULL','A':1}", type))
            .isEqualTo(linkedMapOf("a" to 1, "b" to "NULL"))
        for (text in
            listOf("{}", "{'a':1}", "{'a':1,'b':NULL,'a':2}", "{'a':1,'A':2,'b':NULL}", "{'a':1,'b':NULL,'extra':9}")) {
            assertThatThrownBy { Spec11InlineValues.decode(text, type) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
    }

    @Test
    fun strictNativeStructMatchesTextValidationCaseFoldingAndNullPreservation() {
        val type =
            InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("int32", "a"), InlinedTypeNode("varchar", "b")))

        // Reordered ASCII case-folded keys match text decoding and preserve declared key order.
        val expected = Spec11InlineValues.decode("{'B':'NULL','A':1}", type) as Map<*, *>
        for (native in listOf(
            linkedMapOf<Any?, Any?>("B" to "NULL", "A" to 1),
            DuckDBStruct(linkedMapOf("B" to "NULL", "A" to 1)),
        )) {
            val decoded = Spec11InlineValues.decode(native, type) as Map<*, *>
            assertThat(decoded).isEqualTo(expected)
            assertThat(decoded.keys.toList()).containsExactly("a", "b")
        }

        // Explicit NULL field values remain NULL.
        val expectedNull = Spec11InlineValues.decode("{'A':1,'B':NULL}", type)
        assertThat(Spec11InlineValues.decode(linkedMapOf<Any?, Any?>("A" to 1, "B" to null), type))
            .isEqualTo(expectedNull)
        assertThat(Spec11InlineValues.decode(DuckDBStruct(linkedMapOf("A" to null, "B" to null)), type))
            .isEqualTo(linkedMapOf("a" to null, "b" to null))
        assertThat(Spec11InlineValues.decode(jdbcStruct(arrayOf(1, null)), type))
            .isEqualTo(expectedNull)

        // Missing, extra, case-folded duplicate (including null-valued), and non-string keys fail.
        for (bad in listOf<Map<Any?, Any?>>(
            emptyMap(),
            linkedMapOf("a" to 1),
            linkedMapOf("a" to 1, "b" to null, "extra" to 9),
            linkedMapOf("a" to 1, "A" to 2, "b" to null),
            linkedMapOf("a" to null, "A" to 2, "b" to "x"),
            linkedMapOf(null to 1, "b" to "x"),
            linkedMapOf(1 to 1, "b" to "x"),
        )) {
            assertThatThrownBy { Spec11InlineValues.decode(bad, type) }
                .`as`("native map $bad")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { Spec11InlineValues.decode(DuckDBStruct(bad), type) }
                .`as`("DuckDBStruct $bad")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }

        // Structural validation runs before child value decoding/reconstruction.
        assertThatThrownBy {
            Spec11InlineValues.decode(linkedMapOf<Any?, Any?>("a" to "not-an-int"), type)
        }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("missing STRUCT fields")
        assertThatThrownBy {
            Spec11InlineValues.decode(
                linkedMapOf<Any?, Any?>("a" to 1, "b" to byteArrayOf(0xff.toByte()), "extra" to 9),
                type,
            )
        }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("not declared")

        // Established DuckDB ASCII-only case folding: non-ASCII characters are not folded.
        val unicodeSingle = InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("int32", "ä")))
        assertThat(Spec11InlineValues.decode(mapOf("ä" to 7), unicodeSingle))
            .isEqualTo(Spec11InlineValues.decode("{'ä':7}", unicodeSingle))
        assertThatThrownBy { Spec11InlineValues.decode(mapOf("Ä" to 7), unicodeSingle) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode("{'Ä':7}", unicodeSingle) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

        val unicodeBoth =
            InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("int32", "ä"), InlinedTypeNode("varchar", "Ä")))
        assertThat(Spec11InlineValues.decode(mapOf("ä" to 7, "Ä" to "ok"), unicodeBoth))
            .isEqualTo(Spec11InlineValues.decode("{'ä':7,'Ä':'ok'}", unicodeBoth))
    }

    @Test
    fun strictNativeContainersPropagateStrictLeafAndNestedChecks() {
        val listVarchar = InlinedTypeNode("list", "l", listOf(leaf("varchar")))
        val listBlob = InlinedTypeNode("list", "l", listOf(leaf("blob")))
        val structVarchar = InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("varchar", "v")))
        val mapVarchar = InlinedTypeNode("map", "m", listOf(leaf("varchar"), leaf("varchar")))

        // Invalid UTF-8 rejected in native LIST / STRUCT / MAP / java.sql.Struct, while BLOB bytes remain intact.
        val invalidUtf8 = byteArrayOf(0xff.toByte())
        assertThatThrownBy { Spec11InlineValues.decode(listOf(invalidUtf8), listVarchar) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(mapOf("v" to invalidUtf8), structVarchar) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(jdbcStruct(arrayOf(invalidUtf8)), structVarchar) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(mapOf(invalidUtf8 to "ok"), mapVarchar) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(mapOf("ok" to invalidUtf8), mapVarchar) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThat((Spec11InlineValues.decode(listOf(invalidUtf8, null), listBlob) as List<*>)[0] as ByteArray)
            .containsExactly(0xff.toByte())

        // Finite float text overflow rejected inside native containers; explicit infinities remain valid.
        val listFloat = InlinedTypeNode("list", "l", listOf(leaf("float32")))
        val structDouble = InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("float64", "f")))
        assertThatThrownBy { Spec11InlineValues.decode(listOf("1e100"), listFloat) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(mapOf("f" to "1e1000"), structDouble) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThat(Spec11InlineValues.decode(listOf("inf", null), listFloat))
            .isEqualTo(listOf(Float.POSITIVE_INFINITY, null))

        // Zoned temporals without explicit offset rejected inside native containers; explicit offsets match text.
        val listTimeTz = InlinedTypeNode("list", "l", listOf(leaf("timetz")))
        val structTsTz = InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("timestamptz_ns", "ts")))
        assertThatThrownBy { Spec11InlineValues.decode(listOf("12:34:56"), listTimeTz) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(mapOf("ts" to "2020-01-01 00:00:00"), structTsTz) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThat(Spec11InlineValues.decode(listOf("12:34:56+02"), listTimeTz))
            .isEqualTo(listOf(OffsetTime.of(12, 34, 56, 0, ZoneOffset.ofHours(2))))
        assertThat(Spec11InlineValues.decode(mapOf("ts" to "2020-01-01 00:00:00+00"), structTsTz))
            .isEqualTo(mapOf("ts" to OffsetDateTime.of(2020, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)))

        // Non-null values in logical NULL storage rejected inside native LIST / STRUCT / MAP; NULL preserved.
        val listNull = InlinedTypeNode("list", "l", listOf(leaf("null")))
        val structNull = InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("null", "n")))
        val mapNull = InlinedTypeNode("map", "m", listOf(leaf("varchar"), leaf("null")))
        assertThat(Spec11InlineValues.decode(listOf(null), listNull)).isEqualTo(listOf(null))
        assertThat(Spec11InlineValues.decode(mapOf("n" to null), structNull)).isEqualTo(mapOf("n" to null))
        assertThat(Spec11InlineValues.decode(mapOf("k" to null), mapNull)).isEqualTo(mapOf("k" to null))
        assertThatThrownBy { Spec11InlineValues.decode(listOf(0), listNull) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(mapOf("n" to 0), structNull) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(mapOf("k" to 0), mapNull) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

        // Nested struct inside native list (native and text) keeps strictness; mismatched native containers fail.
        val innerStruct =
            InlinedTypeNode("struct", "element", listOf(InlinedTypeNode("int32", "a"), InlinedTypeNode("varchar", "b")))
        val listOfStruct = InlinedTypeNode("list", "l", listOf(innerStruct))
        assertThat(Spec11InlineValues.decode(listOf(mapOf("B" to null, "A" to 3), null), listOfStruct))
            .isEqualTo(Spec11InlineValues.decode("[{'B':NULL,'A':3},NULL]", listOfStruct))
        assertThatThrownBy { Spec11InlineValues.decode(listOf(mapOf("a" to 1)), listOfStruct) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(listOf("{'a':1,'b':'x','a':2}"), listOfStruct) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(mapOf("a" to 1), listVarchar) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(listOf("a"), structVarchar) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(DuckDBStruct(mapOf("k" to "v")), mapVarchar) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
    }

    @Test
    fun strictNativeMapsRejectNullAndDuplicateKeysBeforeNormalization() {
        val mapVarcharInt = InlinedTypeNode("map", "m", listOf(leaf("varchar"), leaf("int32")))
        assertThat(Spec11InlineValues.decode(linkedMapOf("NULL" to null, "k" to 2), mapVarcharInt))
            .isEqualTo(Spec11InlineValues.decode("{'NULL'=NULL,'k'=2}", mapVarcharInt))
        assertThatThrownBy { Spec11InlineValues.decode(linkedMapOf<Any?, Any?>(null to 1), mapVarcharInt) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

        // Distinct raw Java keys that decode to the same logical key must not overwrite each other.
        val mapIntInt = InlinedTypeNode("map", "m", listOf(leaf("int32"), leaf("int32")))
        assertThatThrownBy { Spec11InlineValues.decode(linkedMapOf<Any?, Any?>("1" to 10, 1 to 20), mapIntInt) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

        val mapDecimal = InlinedTypeNode("map", "m", listOf(leaf("decimal(4,2)"), leaf("int32")))
        assertThatThrownBy { Spec11InlineValues.decode(linkedMapOf("1.0" to 1, "1.00" to 2), mapDecimal) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy {
            Spec11InlineValues.decode(linkedMapOf(BigDecimal("1.0") to 1, BigDecimal("1.00") to 2), mapDecimal)
        }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

        val mapBlob = InlinedTypeNode("map", "m", listOf(leaf("blob"), leaf("int32")))
        assertThatThrownBy {
            Spec11InlineValues.decode(linkedMapOf(byteArrayOf(1) to 1, byteArrayOf(1) to 2), mapBlob)
        }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

        val mapDouble = InlinedTypeNode("map", "m", listOf(leaf("float64"), leaf("int32")))
        assertThatThrownBy { Spec11InlineValues.decode(linkedMapOf(-0.0 to 1, 0.0 to 2), mapDouble) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
    }

    @Test
    fun duplicateAndNullMapKeysCannotDisappearDuringDecodeOrDecimalNormalization() {
        val map = InlinedTypeNode("map", "m", listOf(leaf("varchar"), leaf("int32")))
        assertThat(Spec11InlineValues.decode("{'NULL'=1}", map)).isEqualTo(mapOf("NULL" to 1))
        for (text in listOf("{NULL=1}", "{x=1,x=2}")) {
            assertThatThrownBy { Spec11InlineValues.decode(text, map) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
        val decimal = InlinedTypeNode("map", "m", listOf(leaf("decimal(4,2)"), leaf("int32")))
        assertThatThrownBy { Spec11InlineValues.decode("{1.0=1,1.00=2}", decimal) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
    }

    @Test
    fun byteaTextIsStrictUtf8ButBlobBytesRemainUninterpretedAndNullIsNeverAStringSentinel() {
        assertThat(decode("A\u0000NULL".toByteArray(Charsets.UTF_8), "varchar")).isEqualTo("A\u0000NULL")
        assertThat(decode(byteArrayOf(0xff.toByte()), "blob") as ByteArray).containsExactly(0xff.toByte())
        assertThatThrownBy { decode(byteArrayOf(0xff.toByte()), "varchar") }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThat(decode(null, "varchar")).isNull()
        assertThat(decode("NULL".toByteArray(), "varchar")).isEqualTo("NULL")
        assertThatThrownBy { decode(0, "null") }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
    }

    @Test
    fun widerSqlStorageCannotHideIntegerDecimalOrTemporalDomainCorruption() {
        assertThatThrownBy { decode(128, "int8") }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { decode("1e100", "float32") }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { decode("1e1000", "float64") }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThat(decode("inf", "float32")).isEqualTo(Float.POSITIVE_INFINITY)
        assertThat(decode("1.2", "decimal(4,2)")).isEqualTo(BigDecimal("1.20"))
        for (value in listOf("1.234", "100.00")) {
            assertThatThrownBy { decode(value, "decimal(4,2)") }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
        for ((value, type) in
            listOf(
                "10000000-01-01" to "date",
                "2262-04-12 00:00:00" to "timestamp_ns",
                "2020-01-01 00:00:00.1234567" to "timestamp",
                "2020-01-01 00:00:00.1" to "timestamp_s",
            )) {
            assertThatThrownBy { decode(value, type) }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
        assertThat(decode("0001-01-01 (BC)", "date")).isEqualTo(LocalDate.of(0, 1, 1))
        assertThatThrownBy { decode("1000000-01-01 00:00:00", "timestamp_s") }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
    }

    @Test
    fun zonedValuesNeedExplicitOffsetsAndNativeSpecialValuesStayUnsupported() {
        for ((value, type) in listOf("12:34:56" to "timetz", "2020-01-01 00:00:00" to "timestamptz_ns")) {
            assertThatThrownBy { decode(value, type) }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
        assertThatThrownBy { decode("24:00:00", "time") }.isInstanceOf(DucklakeInvalidOperationException::class.java)
        assertThatThrownBy { decode("infinity", "date") }.isInstanceOf(DucklakeInvalidOperationException::class.java)
        assertThatThrownBy { decode("-infinity", "timestamptz_ns") }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
        for (value in listOf("01:02:03.123456789+00", "01:02:03+17")) {
            assertThatThrownBy { decode(value, "timetz") }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
    }

    @Test
    fun jsonRemainsExactTextButMustBeOneValidBoundedValue() {
        val json = " { \"n\" : null, \"literal\" : \"NULL\" } "
        assertThat(decode(json.toByteArray(), "json")).isEqualTo(json)
        assertThat(decode("null", "json")).isEqualTo("null")
        for (value in listOf("", "NULL", "{} []", "{broken}")) {
            assertThatThrownBy { decode(value, "json") }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
        assertThatThrownBy { decode("[".repeat(65) + "0" + "]".repeat(65), "json") }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
    }

    @Test
    fun realDuckDbNativeObjectsMatchDuckDbTextInStrictDecoding() {
        val structType =
            InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("int32", "a"), InlinedTypeNode("varchar", "b")))
        val listVarchar = InlinedTypeNode("list", "l", listOf(leaf("varchar")))
        val listFloat = InlinedTypeNode("list", "l", listOf(leaf("float32")))
        val mapInt = InlinedTypeNode("map", "m", listOf(leaf("int32"), leaf("int32")))
        val mapVarchar = InlinedTypeNode("map", "m", listOf(leaf("varchar"), leaf("int32")))
        val structNull = InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("null", "n")))

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            fun pair(expr: String): Pair<Any?, String> = conn.createStatement().use { st ->
                st.executeQuery("SELECT $expr, CAST($expr AS VARCHAR)").use { rs ->
                    assertThat(rs.next()).isTrue()
                    rs.getObject(1) to rs.getString(2)
                }
            }

            // Real org.duckdb.DuckDBStruct with ASCII case-folded keys & explicit NULL matches text.
            val (foldedObj, foldedText) = pair("{'B': 'NULL', 'A': 1}::STRUCT(B VARCHAR, A INTEGER)")
            val (nullObj, nullText) = pair("{'A': 2, 'B': NULL}::STRUCT(A INTEGER, B VARCHAR)")
            assertThat(foldedObj!!.javaClass.simpleName).isEqualTo("DuckDBStruct")
            val decodedFolded = Spec11InlineValues.decode(foldedObj, structType) as Map<*, *>
            assertThat(decodedFolded).isEqualTo(Spec11InlineValues.decode(foldedText, structType))
            assertThat(decodedFolded).isEqualTo(linkedMapOf("a" to 1, "b" to "NULL"))
            assertThat(decodedFolded.keys.toList()).containsExactly("a", "b")
            assertThat(Spec11InlineValues.decode(nullObj, structType))
                .isEqualTo(Spec11InlineValues.decode(nullText, structType))
                .isEqualTo(linkedMapOf("a" to 2, "b" to null))

            // Real DuckDBStruct missing/extra fields and logical NULL non-null values fail just like text.
            val (missingObj, missingText) = pair("{'a': 1}")
            val (extraObj, extraText) = pair("{'a': 1, 'b': 'x', 'extra': 9}")
            val (badNullObj, badNullText) = pair("{'n': 0}")
            for ((obj, text, type) in listOf(
                Triple(missingObj, missingText, structType),
                Triple(extraObj, extraText, structType),
                Triple(badNullObj, badNullText, structNull),
            )) {
                assertThatThrownBy { Spec11InlineValues.decode(obj, type) }
                    .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                assertThatThrownBy { Spec11InlineValues.decode(text, type) }
                    .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            }

            // Real DuckDBArray with invalid UTF-8 BLOB element and overflowing float text fail strictly.
            val (badBlobArray, _) = pair("['\\xFF'::BLOB]")
            assertThatThrownBy { Spec11InlineValues.decode(badBlobArray, listVarchar) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            val (overflowArray, overflowText) = pair("['1e100']::VARCHAR[]")
            assertThatThrownBy { Spec11InlineValues.decode(overflowArray, listFloat) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { Spec11InlineValues.decode(overflowText, listFloat) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

            // Real DuckDB MAP: valid NULL string key/null value matches text; distinct raw keys collapsing to
            // duplicate decoded integer keys fail just like text.
            val (validMapObj, validMapText) = pair("MAP {'NULL': NULL, 'k': 2}")
            assertThat(Spec11InlineValues.decode(validMapObj, mapVarchar))
                .isEqualTo(Spec11InlineValues.decode(validMapText, mapVarchar))
                .isEqualTo(linkedMapOf("NULL" to null, "k" to 2))

            val (dupMapObj, dupMapText) = pair("MAP {'1': 10, '01': 20}")
            assertThatThrownBy { Spec11InlineValues.decode(dupMapObj, mapInt) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { Spec11InlineValues.decode(dupMapText, mapInt) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
    }

    @Test
    fun strictBudgetRejectsOversizedCollectionsBeforeAllocationAndCountsTextMapScalarKeys() {
        val listInt = InlinedTypeNode("list", "l", listOf(leaf("int32")))
        val mapInt = InlinedTypeNode("map", "m", listOf(leaf("int32"), leaf("int32")))

        // Huge virtual list/map whose size would OOM if preallocated before checking the 65536-node budget.
        val impossibleList = object : AbstractList<Any?>() {
            override val size: Int = Int.MAX_VALUE
            override fun get(index: Int): Any? = throw AssertionError("must reject before reading elements")
        }
        val impossibleMap = object : AbstractMap<Any?, Any?>() {
            override val size: Int = Int.MAX_VALUE
            override val entries: MutableSet<MutableMap.MutableEntry<Any?, Any?>>
                get() = throw AssertionError("must reject before iterating entries")
        }
        assertThatThrownBy { Spec11InlineValues.decode(impossibleList, listInt) }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("budget")
        assertThatThrownBy { Spec11InlineValues.decode(impossibleMap, mapInt) }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("budget")

        // JDBC java.sql.Array exceeding budget must fail without copying.
        val oversizedJdbcArray = object : java.sql.Array {
            private val backing = arrayOfNulls<Any?>(65537)
            override fun getBaseTypeName(): String = "INTEGER"
            override fun getBaseType(): Int = java.sql.Types.INTEGER
            override fun getArray(): Any = backing
            override fun getArray(map: MutableMap<String, Class<*>>?): Any = backing
            override fun getArray(index: Long, count: Int): Any = throw UnsupportedOperationException()
            override fun getArray(index: Long, count: Int, map: MutableMap<String, Class<*>>?): Any =
                throw UnsupportedOperationException()
            override fun getResultSet(): java.sql.ResultSet = throw UnsupportedOperationException()
            override fun getResultSet(map: MutableMap<String, Class<*>>?): java.sql.ResultSet =
                throw UnsupportedOperationException()
            override fun getResultSet(index: Long, count: Int): java.sql.ResultSet =
                throw UnsupportedOperationException()
            override fun getResultSet(index: Long, count: Int, map: MutableMap<String, Class<*>>?): java.sql.ResultSet =
                throw UnsupportedOperationException()
            override fun free() {
                // No resources held by the in-memory test array.
            }
        }
        assertThatThrownBy { InlinedValues.decodeStrict(oversizedJdbcArray, listInt) }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("budget")

        // Invalid UTF-8 ByteArray/Blob rejected on non-blob textual leaves too.
        val invalidUtf8 = byteArrayOf(0xff.toByte())
        for (raw in listOf<Any>(invalidUtf8, SerialBlob(invalidUtf8))) {
            assertThatThrownBy { decode(raw, "timetz") }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { decode(raw, "float32") }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }

        // Scalar map keys must be counted in NestedTextParser.parseMap just like native maps:
        // 32768 entries = 1 root + 32768 keys + 32768 values = 65537 > 65536.
        val overBudgetMapText = (0 until 32768).joinToString(",", "{", "}") { "$it=0" }
        assertThatThrownBy { InlinedValues.decodeStrict(overBudgetMapText, mapInt) }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("budget")

        val atBudgetMapText = (0 until 32767).joinToString(",", "{", "}") { "$it=0" }
        assertThat((InlinedValues.decodeStrict(atBudgetMapText, mapInt) as Map<*, *>).size).isEqualTo(32767)
    }

    @Test
    fun strictByteArrayAndBlobTextualLeavesEnforceDomainChecksWhilePreservingActualBlobs() {
        fun blob(text: String): java.sql.Blob = SerialBlob(text.toByteArray(Charsets.UTF_8))

        // Zoned temporals without explicit offset must fail for ByteArray and Blob (top-level and nested).
        val listTimeTz = InlinedTypeNode("list", "l", listOf(leaf("timetz")))
        val structTsTz = InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("timestamptz_ns", "ts")))
        for (raw in listOf<Any>("12:34:56".toByteArray(), blob("12:34:56"))) {
            assertThatThrownBy { decode(raw, "timetz") }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { Spec11InlineValues.decode(listOf(raw), listTimeTz) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
        for (raw in listOf<Any>("2020-01-01 00:00:00".toByteArray(), blob("2020-01-01 00:00:00"))) {
            assertThatThrownBy { decode(raw, "timestamptz") }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { decode(raw, "timestamptz_ns") }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { Spec11InlineValues.decode(mapOf("ts" to raw), structTsTz) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }

        // Valid explicit offsets and unsupported infinities keep their exact behavior for ByteArray/Blob.
        for (raw in listOf<Any>("12:34:56+02".toByteArray(), blob("12:34:56+02"))) {
            assertThat(decode(raw, "timetz")).isEqualTo(OffsetTime.of(12, 34, 56, 0, ZoneOffset.ofHours(2)))
        }
        assertThatThrownBy { decode("infinity".toByteArray(), "timestamptz") }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)

        // Finite float text overflow must fail for ByteArray and Blob (top-level and nested).
        val listFloat = InlinedTypeNode("list", "l", listOf(leaf("float32")))
        for (raw in listOf<Any>("1e100".toByteArray(), blob("1e100"))) {
            assertThatThrownBy { decode(raw, "float32") }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { Spec11InlineValues.decode(listOf(raw), listFloat) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
        for (raw in listOf<Any>("1e1000".toByteArray(), blob("1e1000"))) {
            assertThatThrownBy { decode(raw, "float64") }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
        for (raw in listOf<Any>("inf".toByteArray(), blob("inf"))) {
            assertThat(decode(raw, "float32")).isEqualTo(Float.POSITIVE_INFINITY)
        }

        // Actual BLOB leaves (top-level and nested) preserve arbitrary non-UTF-8 bytes untouched.
        val rawBinary = byteArrayOf(0x00, 0xff.toByte(), 0x7f)
        assertThat(decode(rawBinary, "blob") as ByteArray).containsExactly(0x00, 0xff.toByte(), 0x7f)
        assertThat(decode(SerialBlob(rawBinary), "blob") as ByteArray).containsExactly(0x00, 0xff.toByte(), 0x7f)
        val listBlob = InlinedTypeNode("list", "l", listOf(leaf("blob")))
        val decodedBlobs = Spec11InlineValues.decode(listOf(rawBinary, SerialBlob(rawBinary)), listBlob) as List<*>
        assertThat(decodedBlobs[0] as ByteArray).containsExactly(0x00, 0xff.toByte(), 0x7f)
        assertThat(decodedBlobs[1] as ByteArray).containsExactly(0x00, 0xff.toByte(), 0x7f)
    }

    @Test
    fun directStrictDecodeRejectsDecimalAndNormalizedDuplicateMapKeysAcrossNativeAndTextPaths() {
        val mapDecimal = InlinedTypeNode("map", "m", listOf(leaf("decimal(4,2)"), leaf("int32")))
        assertThatThrownBy { InlinedValues.decodeStrict("{1.0=1,1.00=2}", mapDecimal) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { InlinedValues.decodeStrict(linkedMapOf("1.0" to 1, "1.00" to 2), mapDecimal) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy {
            InlinedValues.decodeStrict(linkedMapOf(BigDecimal("1.0") to 1, BigDecimal("1.00") to 2), mapDecimal)
        }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy {
            InlinedValues.decodeStrict(linkedMapOf(BigDecimal("0.0") to 1, BigDecimal("-0.00") to 2), mapDecimal)
        }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThat(
            InlinedValues.decodeStrict(linkedMapOf(BigDecimal("1.00") to 1, BigDecimal("1.10") to 2), mapDecimal)
        ).isEqualTo(linkedMapOf(BigDecimal("1.00") to 1, BigDecimal("1.10") to 2))

        // Direct strict projection path (InlinedReadProjections) also rejects decimal duplicates.
        val projection = InlinedReadProjections.Projection(
            fields = emptyList(),
            types = listOf(mapDecimal),
            transforms = listOf(null),
            strict = true,
        )
        assertThatThrownBy {
            projection.value(0, linkedMapOf(BigDecimal("1.0") to 1, BigDecimal("1.00") to 2), decode = true)
        }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

        // Text maps also enforce keyIdentity normalization directly in decodeStrict.
        val mapDouble = InlinedTypeNode("map", "m", listOf(leaf("float64"), leaf("int32")))
        assertThatThrownBy { InlinedValues.decodeStrict("{-0.0=1,0.0=2}", mapDouble) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        val mapBlob = InlinedTypeNode("map", "m", listOf(leaf("blob"), leaf("int32")))
        assertThatThrownBy { InlinedValues.decodeStrict("{\\x01=1,\\x01=2}", mapBlob) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
    }

    @Test
    fun valueAndNodeBudgetsRejectRatherThanTruncate() {
        assertThatThrownBy { decode("x".repeat(Spec11InlineValues.MAX_BYTES + 1), "varchar") }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
        val list = InlinedTypeNode("list", "l", listOf(leaf("int32")))
        assertThatThrownBy { Spec11InlineValues.decode(List(65537) { "0" }.joinToString(",", "[", "]"), list) }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
        assertThatThrownBy { Spec11InlineValues.decode(List(65537) { 0 }, list) }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
    }

    @Test
    fun backendProfileJsonUsesExplicitNullForUnavailableProvenanceWithoutChangingOldCaps() {
        val value =
            DucklakeReadBackendProfile(
                "1.1",
                7,
                "postgresql",
                "postgres-jdbc",
                "PostgreSQL 18",
                null,
                "PostgreSQL JDBC Driver",
                "42",
                null,
                null,
                null,
                "postgres-same-shape-integer-widening",
                false,
                false,
                false,
            )
        val codec = JsonCodecFactory().jsonCodec(DucklakeReadBackendProfile::class.java)
        assertThat(codec.toJson(value))
            .contains(
                "\"sqlEngineSourceId\":null",
                "\"unsignedExtensionsAllowed\":null",
                "\"ducklakeExtensionVersion\":null",
                "\"quackExtensionVersion\":null",
                "\"qualifiedWrites\":false",
            )
        assertThat(codec.fromJson(codec.toJsonBytes(value))).isEqualTo(value)
    }
}
