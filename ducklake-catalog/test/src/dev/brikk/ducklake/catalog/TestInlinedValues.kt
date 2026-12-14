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

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Pure decoding rules of [InlinedValues] (the backend round-trips live in the *Interop tests). */
class TestInlinedValues {
    @Test
    fun quotedCastStringsRetainTheirLiteralProvenanceInLegacyNestedValues() {
        val type = InlinedTypeNode("list", "v", listOf(InlinedTypeNode("varchar", "element")))
        assertThat(InlinedValues.decode("['CAST(\\'hello\\' AS VARCHAR)']", type))
            .isEqualTo(listOf("CAST('hello' AS VARCHAR)"))
    }

    private fun leaf(type: String, name: String = "c") = InlinedTypeNode(type, name)

    @Test
    fun scalarsFromTextAndFromNativeTypes() {
        assertThat(InlinedValues.decode("2024-02-29T12:34:56.5Z", leaf("timestamptz")))
            .isEqualTo(OffsetDateTime.of(2024, 2, 29, 12, 34, 56, 500_000_000, ZoneOffset.UTC))
        assertThat(InlinedValues.decode("2024-02-29 14:34:56+02", leaf("timestamptz")))
            .isEqualTo(OffsetDateTime.of(2024, 2, 29, 12, 34, 56, 0, ZoneOffset.UTC))
        assertThat(InlinedValues.decode("2024-02-29", leaf("timestamp"))).isEqualTo(LocalDateTime.of(2024, 2, 29, 0, 0))
        assertThat(InlinedValues.decode("2024-02-29".toByteArray(), leaf("varchar"))).isEqualTo("2024-02-29")
        assertThat(InlinedValues.decode(java.sql.Date.valueOf("2024-02-29"), leaf("date")))
            .isEqualTo(LocalDate.of(2024, 2, 29))
        assertThat(InlinedValues.decode(7, leaf("int64"))).isEqualTo(7L)
        assertThat(InlinedValues.decode("7", leaf("int8"))).isEqualTo(7)
        assertThat(InlinedValues.decode("18446744073709551615", leaf("uint64")))
            .isEqualTo(BigInteger("18446744073709551615"))
        assertThat(InlinedValues.decode("t", leaf("boolean"))).isEqualTo(true)
        assertThat(InlinedValues.decode("inf", leaf("float64"))).isEqualTo(Double.POSITIVE_INFINITY)
        assertThat(InlinedValues.decode("\\x00A\\\\", leaf("blob")) as ByteArray)
            .containsExactly(0, 'A'.code.toByte(), '\\'.code.toByte())
        assertThat(InlinedValues.decode(null, leaf("int32"))).isNull()
        assertThat(InlinedValues.decode("whatever", leaf("geometry")))
            .`as`("unknown types pass through")
            .isEqualTo("whatever")
    }

    @Test
    fun intervalsInDuckDbAndPostgresSpellings() {
        val expected = DucklakeInterval(14, 3, 4 * 3_600_000_000L + 5 * 60_000_000L + 6_007_000L)
        assertThat(InlinedValues.decode("1 year 2 months 3 days 04:05:06.007", leaf("interval"))).isEqualTo(expected)
        assertThat(InlinedValues.decode("1 year 2 mons 3 days 04:05:06.007", leaf("interval"))).isEqualTo(expected)
        assertThat(InlinedValues.decode("-00:00:01.5", leaf("interval"))).isEqualTo(DucklakeInterval(0, 0, -1_500_000L))
        assertThat(InlinedValues.decode("00:00:00", leaf("interval"))).isEqualTo(DucklakeInterval(0, 0, 0))
    }

    @Test
    fun nestedTextFollowsDuckDbQuotingRules() {
        val list = InlinedTypeNode("list", "l", listOf(leaf("varchar", "element")))
        assertThat(InlinedValues.decode("[plain, 'it\\'s', '', NULL, 'a,b', sp ace, 'NULL', '[x]']", list))
            .isEqualTo(listOf("plain", "it's", "", null, "a,b", "sp ace", "NULL", "[x]"))
        assertThat(InlinedValues.decode("[]", list)).isEqualTo(emptyList<Any?>())

        val struct =
            InlinedTypeNode(
                "struct",
                "s",
                listOf(
                    leaf("int32", "a"),
                    leaf("varchar", "b"),
                    InlinedTypeNode("struct", "mid", listOf(leaf("date", "x"))),
                ),
            )
        assertThat(InlinedValues.decode("{'a': 1, 'b': 'x, y', 'mid': {'x': 2000-01-02}}", struct))
            .isEqualTo(linkedMapOf("a" to 1, "b" to "x, y", "mid" to linkedMapOf("x" to LocalDate.of(2000, 1, 2))))
        // DuckDB's postgres writer wraps non-native nested leaves in CAST('…' AS VARCHAR) — recoverable.
        assertThat(InlinedValues.decode("{'a': 1, 'b': NULL, 'mid': {'x': CAST('2000-01-02' AS VARCHAR)}}", struct))
            .isEqualTo(linkedMapOf("a" to 1, "b" to null, "mid" to linkedMapOf("x" to LocalDate.of(2000, 1, 2))))

        val map = InlinedTypeNode("map", "m", listOf(leaf("varchar", "key"), leaf("int32", "value")))
        assertThat(InlinedValues.decode("{k1=1, k2=NULL, 'has space'=3}", map))
            .isEqualTo(linkedMapOf("k1" to 1, "k2" to null, "has space" to 3))
        val nestedList =
            InlinedTypeNode("list", "ll", listOf(InlinedTypeNode("list", "element", listOf(leaf("int32", "element")))))
        assertThat(InlinedValues.decode("[[1, 2], [], NULL]", nestedList))
            .isEqualTo(listOf(listOf(1, 2), emptyList<Any?>(), null))
    }

    @Test
    fun standardJdbcStructsPreserveFieldOrderNestedValuesAndNulls() {
        val type = InlinedTypeNode("struct", "s", listOf(
            leaf("int32", "a"), InlinedTypeNode("struct", "child", listOf(leaf("varchar", "v"))),
        ))
        assertThat(InlinedValues.decode(jdbcStruct(arrayOf(7, jdbcStruct(arrayOf("x")))), type))
            .isEqualTo(linkedMapOf("a" to 7, "child" to linkedMapOf("v" to "x")))
        assertThat(InlinedValues.decode(jdbcStruct(arrayOf(7, null)), type))
            .isEqualTo(linkedMapOf("a" to 7, "child" to null))
    }

    @Test
    fun malformedStandardJdbcStructsFailInsteadOfDroppingAttributes() {
        val type = InlinedTypeNode("struct", "s", listOf(leaf("int32", "a")))
        assertThatThrownBy { InlinedValues.decode(jdbcStruct(arrayOf(1, 2)), type) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java).hasMessageContaining("attribute count")
    }

    private fun jdbcStruct(values: Array<Any?>): java.sql.Struct = object : java.sql.Struct {
        override fun getSQLTypeName() = "STRUCT"
        override fun getAttributes(): Array<Any?> = values.clone()
        override fun getAttributes(map: MutableMap<String, Class<*>>?): Array<Any?> = values.clone()
    }

    @Test
    fun undecodableValuesSurfaceAsCorruptionNotAsWrongValues() {
        assertThatThrownBy { InlinedValues.decode("not-a-date", leaf("date")) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("date")
        assertThatThrownBy {
                InlinedValues.decode("[1, 2", InlinedTypeNode("list", "l", listOf(leaf("int32", "element"))))
            }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { InlinedValues.decode("300", leaf("int8")) }
            .`as`("out of range for the declared width")
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
    }

    @Test
    fun blobTextValidationRejectsMalformedEscapesAndPreservesValidBackslashesQuotesAndBinary() {
        val blobLeaf = leaf("blob")
        val structBlob = InlinedTypeNode("struct", "s", listOf(leaf("blob", "b")))
        val listBlob = InlinedTypeNode("list", "l", listOf(leaf("blob", "element")))
        val mapBlob = InlinedTypeNode("map", "m", listOf(leaf("blob", "key"), leaf("blob", "value")))

        // Valid scalar blob text: hex escapes (lower/upper), escaped backslashes, quotes, and literal 5C7830.
        assertThat(InlinedValues.decode("\\x00\\x0a\\xFF", blobLeaf) as ByteArray)
            .containsExactly(0x00, 0x0a, 0xff.toByte())
        assertThat(InlinedValues.decode("\\x5Cx0", blobLeaf) as ByteArray)
            .containsExactly(0x5c, 0x78, 0x30)
        assertThat(InlinedValues.decode("\\x5C\\x78\\x30", blobLeaf) as ByteArray)
            .containsExactly(0x5c, 0x78, 0x30)
        assertThat(InlinedValues.decode("\\\\x0", blobLeaf) as ByteArray)
            .containsExactly(0x5c, 0x78, 0x30)
        assertThat(InlinedValues.decode("a'b\\\\c\\x27\\x5C", blobLeaf) as ByteArray)
            .containsExactly(0x61, 0x27, 0x62, 0x5c, 0x63, 0x27, 0x5c)
        assertThat(InlinedValues.decode("", blobLeaf) as ByteArray).isEmpty()

        // Valid nested STRUCT / LIST / MAP blob encodings, including DuckDB's {'b': '\\x5Cx0'} for bytes 5C7830,
        // single-layer '\xHH' preserved to the BLOB decoder, and escaped quotes/backslashes inside quoted tokens.
        val decodedStruct = InlinedValues.decode("{'b': '\\\\x5Cx0'}", structBlob) as Map<*, *>
        assertThat(decodedStruct["b"] as ByteArray).containsExactly(0x5c, 0x78, 0x30)
        val decodedStructStrict = InlinedValues.decodeStrict("{'b': '\\\\x5Cx0'}", structBlob) as Map<*, *>
        assertThat(decodedStructStrict["b"] as ByteArray).containsExactly(0x5c, 0x78, 0x30)
        val decodedStructSingleHex = InlinedValues.decode("{'b': '\\x5Cx0'}", structBlob) as Map<*, *>
        assertThat(decodedStructSingleHex["b"] as ByteArray).containsExactly(0x5c, 0x78, 0x30)
        val decodedStructHex = InlinedValues.decode("{'b': '\\\\x00\\\\x5C\\\\xFF\\\\x27'}", structBlob) as Map<*, *>
        assertThat(decodedStructHex["b"] as ByteArray).containsExactly(0x00, 0x5c, 0xff.toByte(), 0x27)
        val decodedStructEscaped = InlinedValues.decode("{'b': 'a\\'b\\\\\\\\c'}", structBlob) as Map<*, *>
        assertThat(decodedStructEscaped["b"] as ByteArray).containsExactly(0x61, 0x27, 0x62, 0x5c, 0x63)

        val decodedList =
            InlinedValues.decode("['\\\\x5Cx0', '\\\\x00\\\\x5C\\\\xFF', 'a\\'b', NULL]", listBlob) as List<*>
        assertThat(decodedList[0] as ByteArray).containsExactly(0x5c, 0x78, 0x30)
        assertThat(decodedList[1] as ByteArray).containsExactly(0x00, 0x5c, 0xff.toByte())
        assertThat(decodedList[2] as ByteArray).containsExactly(0x61, 0x27, 0x62)
        assertThat(decodedList[3]).isNull()

        val decodedMap =
            InlinedValues.decode("{'\\\\x5Cx0'='\\\\x5C', '\\\\x00\\\\xFF'='a\\'b'}", mapBlob) as Map<*, *>
        assertThat(decodedMap.entries.map { (k, v) -> (k as ByteArray).toList() to (v as ByteArray).toList() })
            .containsExactly(
                listOf(0x5c.toByte(), 0x78.toByte(), 0x30.toByte()) to listOf(0x5c.toByte()),
                listOf(0x00.toByte(), 0xff.toByte()) to listOf(0x61.toByte(), 0x27.toByte(), 0x62.toByte()),
            )

        // Malformed blob escapes: truncated, odd/single-digit, non-hex, signed, uppercase X, bare trailing backslash.
        val malformedBlobs = listOf(
            "\\x0",
            "\\x",
            "\\",
            "\\x00\\x0",
            "\\x00\\x",
            "\\x00\\",
            "\\x0G",
            "\\xG0",
            "\\xZZ",
            "\\x+1",
            "\\x-1",
            "\\x 1",
            "\\X41",
            "\\a",
            "a\\nb",
        )
        for (bad in malformedBlobs) {
            assertThatThrownBy { InlinedValues.decode(bad, blobLeaf) }
                .`as`("scalar legacy decode($bad)")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { InlinedValues.decodeStrict(bad, blobLeaf) }
                .`as`("scalar strict decode($bad)")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

            val doubleEscaped = bad.replace("\\", "\\\\").replace("'", "\\'")
            val nestedCases = buildList {
                // Double-escaped outer quote layer (e.g. {'b': '\\x0'}): outer \\ -> \, inner rejects.
                add("{'b': '$doubleEscaped'}" to structBlob)
                add("['$doubleEscaped']" to listBlob)
                add("{'$doubleEscaped'='\\\\x01'}" to mapBlob)
                add("{'\\\\x01'='$doubleEscaped'}" to mapBlob)
                // Single-backslash outer quote layer (e.g. {'b': '\x0'}, {'b': '\x'}, {'b': '\a'}):
                // outer quote parser must reject instead of stripping the backslash.
                if (!bad.endsWith("\\")) {
                    add("{'b': '$bad'}" to structBlob)
                    add("['$bad']" to listBlob)
                    add("{'$bad'='\\\\x01'}" to mapBlob)
                    add("{'\\\\x01'='$bad'}" to mapBlob)
                }
            }
            for ((payload, type) in nestedCases) {
                assertThatThrownBy { InlinedValues.decode(payload, type) }
                    .`as`("nested legacy decode($payload)")
                    .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                assertThatThrownBy { InlinedValues.decodeStrict(payload, type) }
                    .`as`("nested strict decode($payload)")
                    .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            }
        }
        // Single-backslash truncated/unknown outer escapes in quoted BLOB leaves (exact Sol review case {'b': '\x0'}).
        for ((payload, type) in listOf(
            "{'b': '\\x0'}" to structBlob,
            "{'b': '\\x'}" to structBlob,
            "{'b': '\\x0G'}" to structBlob,
            "{'b': '\\x+1'}" to structBlob,
            "{'b': '\\X41'}" to structBlob,
            "{'b': '\\a'}" to structBlob,
            "['\\x0']" to listBlob,
            "{'\\x0'='\\x01'}" to mapBlob,
            "{'\\x01'='\\x0'}" to mapBlob,
        )) {
            assertThatThrownBy { InlinedValues.decode(payload, type) }
                .`as`("single-backslash quoted legacy decode($payload)")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { InlinedValues.decodeStrict(payload, type) }
                .`as`("single-backslash quoted strict decode($payload)")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
        // Bare (unquoted) truncated \x0 inside nested containers also fails loud.
        for ((payload, type) in listOf(
            "{'b': \\x0}" to structBlob,
            "[\\x0]" to listBlob,
            "{\\x0=\\x01}" to mapBlob,
            "{\\x01=\\x0}" to mapBlob,
        )) {
            assertThatThrownBy { InlinedValues.decode(payload, type) }
                .`as`("bare nested legacy decode($payload)")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { InlinedValues.decodeStrict(payload, type) }
                .`as`("bare nested strict decode($payload)")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
    }

    @Test
    fun float32AndFloat64TextAcceptSignedNanAndAvoidDoubleRoundingOnReal() {
        val floatLeaf = leaf("float32")
        val doubleLeaf = leaf("float64")
        val structFloat = InlinedTypeNode("struct", "s", listOf(leaf("float32", "a"), leaf("float64", "b")))
        val listFloat = InlinedTypeNode("list", "l", listOf(leaf("float32", "element")))

        // DuckDB signed/unsigned NaN spellings decode to NaN in both legacy and strict modes.
        for (spelling in listOf("nan", "+nan", "-nan", "NaN", "+NaN", "-NaN", " -nan ")) {
            assertThat((InlinedValues.decode(spelling, floatLeaf) as Float).isNaN())
                .`as`("legacy float32 $spelling").isTrue()
            assertThat((InlinedValues.decodeStrict(spelling, floatLeaf) as Float).isNaN())
                .`as`("strict float32 $spelling").isTrue()
            assertThat((InlinedValues.decode(spelling, doubleLeaf) as Double).isNaN())
                .`as`("legacy float64 $spelling").isTrue()
            assertThat((InlinedValues.decodeStrict(spelling, doubleLeaf) as Double).isNaN())
                .`as`("strict float64 $spelling").isTrue()
        }

        // Nested STRUCT/LIST with DuckDB '-nan' spelling.
        val structNan = InlinedValues.decode("{'a': -nan, 'b': -nan}", structFloat) as Map<*, *>
        assertThat((structNan["a"] as Float).isNaN()).isTrue()
        assertThat((structNan["b"] as Double).isNaN()).isTrue()
        val strictStructNan = InlinedValues.decodeStrict("{'a': -nan, 'b': +nan}", structFloat) as Map<*, *>
        assertThat((strictStructNan["a"] as Float).isNaN()).isTrue()
        assertThat((strictStructNan["b"] as Double).isNaN()).isTrue()

        // Binary32 direct rounding avoids double-rounding: 1.000000059604644775390625000001 rounds to 0x3f800001,
        // whereas parsing via Double first would round to 1.0 (0x3f800000).
        val doubleRoundingLiteral = "1.000000059604644775390625000001"
        assertThat(java.lang.Float.floatToRawIntBits(InlinedValues.decode(doubleRoundingLiteral, floatLeaf) as Float))
            .isEqualTo(0x3f800001)
        assertThat(
            java.lang.Float.floatToRawIntBits(InlinedValues.decodeStrict(doubleRoundingLiteral, floatLeaf) as Float),
        )
            .isEqualTo(0x3f800001)
        val nestedReal = InlinedValues.decode("[$doubleRoundingLiteral, -nan, inf, -inf]", listFloat) as List<*>
        assertThat(java.lang.Float.floatToRawIntBits(nestedReal[0] as Float)).isEqualTo(0x3f800001)
        assertThat((nestedReal[1] as Float).isNaN()).isTrue()
        assertThat(nestedReal[2]).isEqualTo(Float.POSITIVE_INFINITY)
        assertThat(nestedReal[3]).isEqualTo(Float.NEGATIVE_INFINITY)

        // DOUBLE retains exact binary64 parsing for the same literal.
        assertThat(java.lang.Double.doubleToRawLongBits(InlinedValues.decode(doubleRoundingLiteral, doubleLeaf) as Double))
            .isEqualTo(java.lang.Double.doubleToRawLongBits(doubleRoundingLiteral.toDouble()))

        // Strict finite overflow still fails for both float32 and float64; explicit infinities remain allowed.
        assertThatThrownBy { InlinedValues.decodeStrict("1e39", floatLeaf) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThatThrownBy { InlinedValues.decodeStrict("1e309", doubleLeaf) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        assertThat(InlinedValues.decodeStrict("-inf", floatLeaf)).isEqualTo(Float.NEGATIVE_INFINITY)
        assertThat(InlinedValues.decodeStrict("+infinity", floatLeaf)).isEqualTo(Float.POSITIVE_INFINITY)
        assertThat(InlinedValues.decodeStrict("-infinity", doubleLeaf)).isEqualTo(Double.NEGATIVE_INFINITY)
        for (invalid in listOf("snan", "qnan", "--nan", "++nan", "nana")) {
            assertThatThrownBy { InlinedValues.decode(invalid, floatLeaf) }
                .`as`("reject invalid float32 $invalid")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { InlinedValues.decode(invalid, doubleLeaf) }
                .`as`("reject invalid float64 $invalid")
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
    }

    @Test
    fun typeTreeFollowsParentColumnLinks() {
        fun col(id: Long, name: String, type: String, parent: Long?, order: Long) =
            DucklakeColumn(id, 1, null, 1, order, name, type, true, parent)
        val cols =
            listOf(
                col(1, "s", "struct", null, 1),
                col(3, "b", "varchar", 1, 1),
                col(2, "a", "int32", 1, 0),
                col(4, "l", "list", 3, 0),
            )
        val tree = InlinedValues.typeTree(cols[0], cols)
        assertThat(tree.children.map { it.name }).`as`("ordered by column_order").containsExactly("a", "b")
        assertThat(tree.children[1].children.single().name).isEqualTo("l")
    }
}
