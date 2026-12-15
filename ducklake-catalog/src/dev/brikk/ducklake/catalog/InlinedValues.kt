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

import java.math.BigDecimal
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * A DuckLake column type as a tree — what [InlinedValues.decode] needs to interpret a nested
 * value. Built from the flat `ducklake_column` rows with [InlinedValues.typeTree].
 *
 * @property type canonical DuckLake type name (`int32`, `varchar`, `struct`, `list`, `map`, ...).
 * @property children `struct` fields in order; the single `list` element; the `map` key and value.
 */
data class InlinedTypeNode(val type: String, val name: String, val children: List<InlinedTypeNode> = emptyList())

/**
 * A DuckLake `interval` value: months, days and microseconds are independent components (a month
 * is not a fixed number of days), exactly as DuckDB stores them.
 */
data class DucklakeInterval(val months: Long, val days: Long, val micros: Long)

/**
 * Decodes the PHYSICAL values a DuckLake metadata backend hands back for inlined-data rows into one
 * canonical Java representation per DuckLake type.
 *
 * Upstream stores inlined rows in backend-native types that differ from the logical DuckLake types
 * and reinterprets them on read (`postgres_metadata_manager.cpp` `GetColumnTypeInternal` /
 * `TransformInlinedData`, `ducklake_inlined_data_reader.cpp` `CastColumnToTarget`). On PostgreSQL:
 * `varchar` / `blob` / `json` are BYTEA (raw UTF-8 for text); `date`, every `timestamp*`,
 * `timestamptz`, `uint64`, `int128`, `uint128` and ALL nested types are VARCHAR holding DuckDB's
 * text form; `int8` is SMALLINT, `uint8`/`uint16` INTEGER, `uint32` BIGINT. On the DuckDB file /
 * Quack backends values arrive as the driver's native objects. Consumers must not have to know any
 * of this, so every read that goes through [decode] yields:
 *
 * | DuckLake type | Java value |
 * |---|---|
 * | `boolean` | `Boolean` |
 * | `int8` `int16` `int32` | `Int` |
 * | `int64` `uint8` `uint16` `uint32` | `Long` |
 * | `uint64` `int128` `uint128` | `BigInteger` |
 * | `float32` | `Float` — `float64` | `Double` |
 * | `decimal(w,s)` | `BigDecimal` (scale as stored) |
 * | `varchar` `json` | `String` |
 * | `blob` | `ByteArray` |
 * | `uuid` | `UUID` |
 * | `date` | `LocalDate` — `time` `time_ns` | `LocalTime` — `timetz` | `OffsetTime` |
 * | `timestamp` `timestamp_s` `timestamp_ms` `timestamp_ns` `timestamp_us` | `LocalDateTime` |
 * | `timestamptz` | `OffsetDateTime` (UTC) |
 * | `interval` | [DucklakeInterval] |
 * | `struct` | `LinkedHashMap<String, Any?>` in field order |
 * | `list` | `List<Any?>` — `map` | ordered `Map<Any?, Any?>` |
 *
 * SQL `NULL` is `null` at every level. Text forms accepted: DuckDB's (`2024-02-29 12:34:56.123456`,
 * `…+02`, `[1, 2, NULL]`, `{'a': 1, 'b': 'x, y'}`, `{k=v}`, `\xHH` blobs) and ISO-8601 (`T`
 * separator, `Z`). Interval text is accepted in both DuckDB (`1 year 2 months 3 days 04:05:06.007`)
 * and PostgreSQL (`1 year 2 mons 3 days 04:05:06.007`, `1 years 2 mons …`) spellings. Anything that
 * cannot be interpreted under its declared type raises [DucklakeCatalogCorruptionException] rather
 * than passing a wrong value through. Native temporal values Java cannot represent (TIME 24:00:00,
 * infinities, out-of-range years) raise [DucklakeInvalidOperationException]; an unknown type name
 * passes the raw value through unchanged.
 */
object InlinedValues {

    /** Builds the [InlinedTypeNode] for [column] from the flat column rows of its table (any snapshot). */
    fun typeTree(column: DucklakeColumn, allColumns: List<DucklakeColumn>): InlinedTypeNode {
        val byParent = allColumns.groupBy { it.parentColumn }
        fun build(c: DucklakeColumn): InlinedTypeNode =
            InlinedTypeNode(
                c.columnType.trim().lowercase(Locale.ROOT),
                c.columnName,
                byParent[c.columnId].orEmpty().sortedWith(compareBy({ it.columnOrder }, { it.columnId })).map(::build),
            )
        return build(column)
    }

    /** Decodes one physical [raw] value under [type]; `null` stays `null`. */
    fun decode(raw: Any?, type: InlinedTypeNode): Any? = decodeValue(raw, type, false, null)

    /** Text-backed final-1.1 storage has no native STRUCT/leaf domain enforcement. */
    internal fun decodeStrict(raw: Any?, type: InlinedTypeNode): Any? = decodeValue(raw, type, true, StrictBudget())

    private fun decodeValue(raw: Any?, type: InlinedTypeNode, strict: Boolean, budget: StrictBudget?): Any? {
        budget?.spend()
        if (raw == null) {
            return null
        }
        return try {
            decodeNonNull(raw, type, strict, budget)
        }
        catch (e: DucklakeException) {
            throw e // Preserve corruption vs explicit unsupported-value classification.
        }
        catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            // Parsers throw a zoo of unchecked types (NumberFormat, DateTime, Arithmetic, ClassCast,
            // IllegalArgument, ...); all of them mean the same thing here: the stored text does not
            // fit the declared type. Surface that as corruption WITH the cause attached.
            throw DucklakeCatalogCorruptionException(
                "Inlined value for column '${type.name}' (${type.type}) cannot be decoded from " +
                    "${raw.javaClass.simpleName} " +
                    "'${truncate(raw)}': ${e.message}",
                e,
            )
        }
    }

    private fun decodeNonNull(
        raw: Any,
        type: InlinedTypeNode,
        strict: Boolean = false,
        budget: StrictBudget? = null,
    ): Any {
        val t = type.type
        if (strict && t == "null") throw DucklakeCatalogCorruptionException("Non-NULL value in logical NULL storage")
        return when {
            t == "boolean" -> toBoolean(raw, strict)
            t in INTEGER_RANGES -> integer(raw, t, strict)
            t == "float32" -> toFloat32(raw, strict)
            t == "float64" -> toFloat64(raw, strict)
            t.startsWith("decimal") -> toBigDecimal(raw, strict)
            t in TEXT_TYPES -> toText(raw, strict)
            t == "blob" -> toBytes(raw, strict)
            t == "uuid" -> toUuid(raw, strict)
            isTemporal(t) -> decodeTemporal(raw, t, strict)
            DucklakeTypeNames.isNested(t) -> decodeNested(raw, type, strict, budget)
            else -> raw // unknown / unsupported type: pass through untouched
        }
    }

    private fun requireStrictOffset(text: String, strict: Boolean) {
        if (!strict) return
        val nonfinite = text.trim().lowercase(Locale.ROOT) in INFINITIES
        require(nonfinite || InlinedTemporalValues.hasExplicitOffset(text)) { "missing explicit temporal offset" }
    }

    private fun isTemporal(t: String): Boolean =
        t in DucklakeTypeNames.TEMPORAL_TYPES || t == "interval" || t.startsWith("timestamp")

    private fun decodeTemporal(raw: Any, t: String, strict: Boolean): Any =
        when {
            t == "date" -> toLocalDate(raw, strict)
            t == "time" || t == "time_ns" -> toLocalTime(raw, strict)
            t == "timetz" -> toOffsetTime(raw, strict)
            t in DucklakeTypeNames.ZONED_TIMESTAMP_UNITS -> toOffsetDateTime(raw, strict)
            t == "interval" -> toInterval(raw, strict)
            else -> toLocalDateTime(raw, strict)
        }

    private val TEXT_TYPES = setOf("varchar", "json")

    private fun toFloat32(raw: Any, strict: Boolean): Float =
        when (raw) {
            is Float -> raw
            is Number -> raw.toFloat()
            else -> {
                val s = toText(raw, strict)
                parseFloatText(s).also { requireFloatTextInRange(s, it.isInfinite(), strict) }
            }
        }

    private fun toFloat64(raw: Any, strict: Boolean): Double =
        if (raw is Number) {
            raw.toDouble()
        }
        else {
            val s = toText(raw, strict)
            parseDoubleText(s).also { requireFloatTextInRange(s, it.isInfinite(), strict) }
        }

    private fun toBigDecimal(raw: Any, strict: Boolean): BigDecimal =
        raw as? BigDecimal ?: BigDecimal(toText(raw, strict))

    private fun toUuid(raw: Any, strict: Boolean): UUID =
        raw as? UUID ?: UUID.fromString(toText(raw, strict))

    private fun toText(raw: Any, strict: Boolean): String = when {
        strict && raw is ByteArray -> strictUtf8(raw)
        strict && raw is java.sql.Blob -> strictUtf8(blobBytes(raw, strict = true))
        else -> text(raw)
    }

    private fun blobBytes(raw: java.sql.Blob, strict: Boolean): ByteArray {
        val length = raw.length()
        if (strict && length > Spec11InlineValues.MAX_BYTES) {
            throw DucklakeInvalidOperationException(
                "Inline value exceeds the ${Spec11InlineValues.MAX_BYTES}-character/byte budget",
            )
        }
        return raw.getBytes(1, length.toInt())
    }

    private fun strictUtf8(raw: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString()
    } catch (e: CharacterCodingException) {
        throw DucklakeCatalogCorruptionException("Invalid UTF-8 in inline text storage", e)
    }

    private val INFINITIES = setOf("infinity", "+infinity", "-infinity")

    private fun requireFloatTextInRange(text: String, infinite: Boolean, strict: Boolean) {
        if (strict && infinite) {
            require(text.trim().lowercase(Locale.ROOT) in INFINITIES + setOf("inf", "+inf", "-inf")) {
                "finite floating-point text overflows its declared type"
            }
        }
    }

    private fun text(raw: Any): String =
        when (raw) {
            is String -> raw
            is ByteArray -> String(raw, StandardCharsets.UTF_8)
            is java.sql.Blob -> String(raw.getBytes(1, raw.length().toInt()), StandardCharsets.UTF_8)
            else -> raw.toString()
        }

    private fun toBoolean(raw: Any, strict: Boolean): Boolean =
        when (raw) {
            is Boolean -> raw
            is Number -> raw.toLong() != 0L
            else -> when (toText(raw, strict).trim().lowercase(Locale.ROOT)) {
                "true", "t", "1" -> true
                "false", "f", "0" -> false
                else -> throw IllegalArgumentException("not a boolean")
            }
        }

    private val INTEGER_RANGES: Map<String, Pair<BigInteger, BigInteger>> =
        DucklakeTypeNames.SIGNED_INTEGER_BITS.mapValues { (_, bits) ->
            BigInteger.TWO.pow(bits - 1).negate() to BigInteger.TWO.pow(bits - 1).subtract(BigInteger.ONE)
        } + DucklakeTypeNames.UNSIGNED_INTEGER_BITS.mapValues { (_, bits) ->
            BigInteger.ZERO to BigInteger.TWO.pow(bits).subtract(BigInteger.ONE)
        }

    /** `Int` up to 32 signed bits, `Long` up to 64 signed or 32 unsigned bits, `BigInteger` beyond. */
    private fun integer(raw: Any, type: String, strict: Boolean): Any {
        val value = checkedInteger(raw, type, strict)
        return when (type) {
            "int8", "int16", "int32" -> value.intValueExact()
            "int64", "uint8", "uint16", "uint32" -> value.longValueExact()
            else -> value
        }
    }

    /** The integer value of [raw], verified to lie within the declared DuckLake integer type's range. */
    private fun checkedInteger(raw: Any, type: String, strict: Boolean): BigInteger {
        val v = toBigInteger(raw, strict)
        val (lo, hi) = INTEGER_RANGES.getValue(type)
        require(v >= lo && v <= hi) { "$v is out of range for $type [$lo, $hi]" }
        return v
    }

    private fun toBigInteger(raw: Any, strict: Boolean): BigInteger =
        when (raw) {
            is BigInteger -> raw
            is BigDecimal -> raw.toBigIntegerExact()
            is Int, is Long, is Short, is Byte -> BigInteger.valueOf((raw as Number).toLong())
            else -> BigInteger(toText(raw, strict).trim())
        }

    private fun parseFloatText(text: String): Float =
        when (val s = text.trim().lowercase(Locale.ROOT)) {
            "nan", "+nan", "-nan" -> Float.NaN
            "inf", "infinity", "+inf", "+infinity" -> Float.POSITIVE_INFINITY
            "-inf", "-infinity" -> Float.NEGATIVE_INFINITY
            else -> s.toFloat()
        }

    private fun parseDoubleText(text: String): Double =
        when (val s = text.trim().lowercase(Locale.ROOT)) {
            "nan", "+nan", "-nan" -> Double.NaN
            "inf", "infinity", "+inf", "+infinity" -> Double.POSITIVE_INFINITY
            "-inf", "-infinity" -> Double.NEGATIVE_INFINITY
            else -> s.toDouble()
        }

    private fun toBytes(raw: Any, strict: Boolean): ByteArray =
        when (raw) {
            is ByteArray -> raw
            is java.sql.Blob -> blobBytes(raw, strict)
            else -> decodeBlobText(raw.toString())
        }

    /** DuckDB blob text: printable ASCII verbatim, `\xHH` hex escapes, and `\\` for a literal backslash. */
    fun decodeBlobText(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(text.length)
        var i = 0
        while (i < text.length) {
            i += appendBlobUnit(text, i, out)
        }
        return out.toByteArray()
    }

    /** Appends the byte(s) encoded at [i] and returns how many characters were consumed. */
    private fun appendBlobUnit(text: String, i: Int, out: java.io.ByteArrayOutputStream): Int {
        val c = text[i]
        if (c == '\\') {
            require(i + 1 < text.length) { "unterminated blob escape at index $i" }
            return when (text[i + 1]) {
                '\\' -> {
                    out.write('\\'.code)
                    2
                }
                'x' -> {
                    require(i + 3 < text.length) { "truncated blob hex escape at index $i" }
                    val hi = hexDigit(text[i + 2])
                    val lo = hexDigit(text[i + 3])
                    require(hi >= 0 && lo >= 0) {
                        "invalid blob hex escape '${text.substring(i, i + 4)}' at index $i"
                    }
                    out.write((hi shl 4) or lo)
                    4
                }
                else -> throw IllegalArgumentException("invalid blob escape '\\${text[i + 1]}' at index $i")
            }
        }
        val bytes = c.toString().toByteArray(StandardCharsets.UTF_8)
        out.write(bytes, 0, bytes.size)
        return 1
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun toLocalDate(raw: Any, strict: Boolean): LocalDate =
        when (raw) {
            is java.sql.Date -> raw.toLocalDate()
            is LocalDate -> raw
            else -> InlinedTemporalValues.date(toText(raw, strict))
        }

    private fun toLocalTime(raw: Any, strict: Boolean): LocalTime =
        when (raw) {
            is LocalTime -> raw
            is java.sql.Time -> raw.toLocalTime()
            else -> InlinedTemporalValues.time(toText(raw, strict))
        }

    private fun toOffsetTime(raw: Any, strict: Boolean): OffsetTime =
        when (raw) {
            is OffsetTime -> raw
            is java.sql.Time -> raw.toLocalTime().atOffset(ZoneOffset.UTC)
            else -> {
                val s = toText(raw, strict)
                requireStrictOffset(s, strict)
                InlinedTemporalValues.offsetTime(s)
            }
        }

    private fun toLocalDateTime(raw: Any, strict: Boolean): LocalDateTime =
        when (raw) {
            is LocalDateTime -> raw
            is java.sql.Timestamp -> raw.toLocalDateTime()
            is OffsetDateTime -> raw.toLocalDateTime()
            else -> InlinedTemporalValues.localTimestampText(toText(raw, strict))
        }

    private fun toOffsetDateTime(raw: Any, strict: Boolean): OffsetDateTime =
        when (raw) {
            is OffsetDateTime -> raw.withOffsetSameInstant(ZoneOffset.UTC)
            is java.time.Instant -> raw.atOffset(ZoneOffset.UTC)
            is java.sql.Timestamp -> raw.toInstant().atOffset(ZoneOffset.UTC)
            is LocalDateTime -> raw.atOffset(ZoneOffset.UTC)
            else -> {
                val s = toText(raw, strict)
                requireStrictOffset(s, strict)
                InlinedTemporalValues.offsetTimestamp(s)
            }
        }

    private fun toInterval(raw: Any, strict: Boolean): DucklakeInterval {
        if (raw is DucklakeInterval) return raw
        if (raw.javaClass.name == "com.gizmodata.quack.jdbc.message.IntervalValue") {
            try {
                fun component(name: String) = (raw.javaClass.getMethod(name).invoke(raw) as Number).toLong()
                return DucklakeInterval(component("months"), component("days"), component("micros"))
            }
            catch (e: ReflectiveOperationException) {
                throw DucklakeCatalogCorruptionException("Cannot read months/days/micros of a Quack IntervalValue", e)
            }
        }
        return InlinedTemporalValues.interval(toText(raw, strict))
    }

    private fun decodeNested(raw: Any, type: InlinedTypeNode, strict: Boolean, budget: StrictBudget?): Any {
        // Native driver objects (DuckDB backend) first; everything else is DuckDB's text form.
        nativeNested(raw, type, budget)?.let { native ->
            return decodeNativeNested(native, raw, type, strict, budget)
        }
        val parser = NestedTextParser(toText(raw, strict), strict, budget)
        val value = parser.parseRoot(type) ?: throw IllegalArgumentException("nested value text is NULL")
        parser.expectEnd()
        return value
    }

    private fun decodeNativeNested(
        native: Any,
        raw: Any,
        type: InlinedTypeNode,
        strict: Boolean,
        budget: StrictBudget?,
    ): Any = when {
        native is Map<*, *> && type.type == "map" ->
            decodeNativeMap(native.size, type, strict, budget) { native.entries.asSequence().map { it.key to it.value } }
        native is List<*> && type.type == "map" && DucklakeTypeNames.isNested(type.children[0].type) ->
            decodeNativeMap(native.size, type, strict, budget) { native.asSequence().map(::nativeMapEntry) }
        native is Map<*, *> && type.type == "struct" -> decodeNativeStruct(native, type, strict, budget)
        native is List<*> && type.type == "list" -> decodeNativeList(native, type, strict, budget)
        else -> {
            if (strict) {
                throw IllegalArgumentException("native ${raw.javaClass.simpleName} does not match ${type.type}")
            }
            val parser = NestedTextParser(text(raw), false, null)
            val value = parser.parseRoot(type) ?: throw IllegalArgumentException("nested value text is NULL")
            parser.expectEnd()
            value
        }
    }

    private fun decodeNativeList(
        native: List<*>,
        type: InlinedTypeNode,
        strict: Boolean,
        budget: StrictBudget?,
    ): List<Any?> {
        require(type.children.size == 1) { "LIST type requires one element child" }
        require(native.size >= 0) { "Negative LIST size" }
        budget?.requireRemaining(native.size.toLong())
        val element = type.children[0]
        return native.map { decodeValue(it, element, strict, budget) }
    }

    private fun decodeNativeStruct(
        native: Map<*, *>,
        type: InlinedTypeNode,
        strict: Boolean,
        budget: StrictBudget?,
    ): LinkedHashMap<String, Any?> {
        if (!strict) {
            return type.children.associateTo(LinkedHashMap<String, Any?>(type.children.size)) {
                it.name to decodeValue(native[it.name], it, false, null)
            }
        }
        budget?.requireRemaining(type.children.size.toLong())
        val declared = HashMap<String, InlinedTypeNode>(type.children.size)
        for (child in type.children) {
            val folded = Spec11InlineTypes.identifierKey(child.name)
            require(declared.put(folded, child) == null) {
                "ambiguous declared STRUCT field '${child.name}'"
            }
        }
        val rawByDeclaredName = HashMap<String, Any?>(type.children.size)
        for ((rawKey, rawValue) in native) {
            require(rawKey is String) { "non-string STRUCT field name" }
            val child = declared[Spec11InlineTypes.identifierKey(rawKey)]
            requireNotNull(child) {
                "struct field '$rawKey' is not declared (fields: ${type.children.map { it.name }})"
            }
            require(!rawByDeclaredName.containsKey(child.name)) { "duplicate STRUCT field" }
            rawByDeclaredName[child.name] = rawValue
        }
        require(rawByDeclaredName.size == type.children.size) { "missing STRUCT fields" }
        return type.children.associateTo(LinkedHashMap<String, Any?>(type.children.size)) { child ->
            child.name to decodeValue(rawByDeclaredName[child.name], child, true, budget)
        }
    }

    private fun nativeMapEntry(raw: Any?): Pair<Any?, Any?> {
        val fields = when (raw) {
            is java.sql.Struct -> return raw.attributes.let { attributes ->
                require(attributes.size == 2) { "Invalid projected MAP entry fields" }
                attributes[0] to attributes[1]
            }
            is Map<*, *> -> raw
            else -> throw IllegalArgumentException("Invalid projected MAP entry")
        }
        require(fields.size == 2 && fields.containsKey("key") && fields.containsKey("value")) {
            "Invalid projected MAP entry fields"
        }
        return fields["key"] to fields["value"]
    }

    private fun decodeNativeMap(
        size: Int,
        type: InlinedTypeNode,
        strict: Boolean,
        budget: StrictBudget?,
        entries: () -> Sequence<Pair<Any?, Any?>>,
    ): Map<Any, Any?> {
        require(type.children.size == 2) { "MAP type requires key and value children" }
        require(size >= 0) { "Negative MAP size" }
        budget?.requireRemaining(size.toLong() * 2L)
        val out = DecodedInlineMap(type.children[0])
        for ((rawKey, rawValue) in entries()) {
            val key = requireNotNull(decodeValue(rawKey, type.children[0], strict, budget)) { "NULL MAP key" }
            out.put(key) { decodeValue(rawValue, type.children[1], strict, budget) }
        }
        return out.build()
    }

    /**
     * Unwraps the JDBC driver's native nested objects to plain `List` / `Map`: `java.sql.Array`,
     * standard `java.sql.Struct`, `java.util.Map`, `List`, and DuckDB's `DuckDBStruct` (`getMap()`) /
     * `DuckDBMap` — reached by reflection so the catalog does not depend on the DuckDB driver at compile time.
     */
    private fun nativeNested(raw: Any, type: InlinedTypeNode, budget: StrictBudget?): Any? =
        when {
            raw is java.sql.Array -> {
                val array = raw.array as Array<*>
                budget?.requireRemaining(array.size.toLong())
                array.asList()
            }
            raw is Map<*, *> -> raw
            raw is List<*> -> raw
            raw.javaClass.simpleName == "DuckDBStruct" -> {
                require(type.type == "struct") { "DuckDBStruct does not match ${type.type}" }
                requireNotNull(raw.javaClass.getMethod("getMap").invoke(raw) as? Map<*, *>) {
                    "DuckDBStruct.getMap() returned null"
                }
            }
            raw.javaClass.simpleName == "DuckDBArray" ->
                (raw.javaClass.getMethod("getArray").invoke(raw) as? Array<*>)?.let { array ->
                    budget?.requireRemaining(array.size.toLong())
                    array.asList()
                }
            raw is java.sql.Struct -> standardStructFields(raw, type)
            else -> null
        }

    private fun standardStructFields(raw: java.sql.Struct, type: InlinedTypeNode): Map<String, Any?> {
        val attributes = raw.attributes
        require(type.type == "struct" && attributes.size == type.children.size) {
            "Struct attribute count does not match declared fields"
        }
        return LinkedHashMap<String, Any?>().also { out ->
            type.children.forEachIndexed { index, child -> out[child.name] = attributes[index] }
        }
    }

    /**
     * Recursive-descent parser for DuckDB's nested-value text (`Value::ToString` of STRUCT / LIST /
     * MAP): `[v, …]`, `{'field': v, …}`, `{k=v, …}`; strings are quoted with `'` when they contain
     * special characters (escaped with `\`), otherwise bare; a bare `NULL` is SQL NULL.
     */
    private val CAST_LITERAL = Regex("CAST\\('((?:[^']|'')*)' AS [A-Za-z_ ()0-9,]+\\)", RegexOption.IGNORE_CASE)

    private val NULL_TERMINATORS = setOf(',', ']', '}')

    private const val MAX_STRICT_NODES = 65536

    private class StrictBudget {
        private var nodes = 0

        fun spend() {
            if (++nodes > MAX_STRICT_NODES) {
                throw DucklakeInvalidOperationException("Inline value node budget exceeded")
            }
        }

        fun requireRemaining(count: Long) {
            if (count > (MAX_STRICT_NODES - nodes).toLong()) {
                throw DucklakeInvalidOperationException("Inline value node budget exceeded")
            }
        }
    }

    private class NestedTextParser(
        private val text: String,
        private val strict: Boolean,
        private val budget: StrictBudget?,
    ) {
        private var pos = 0

        fun parseRoot(type: InlinedTypeNode): Any? = parseValue(type, countNode = false)

        fun parseValue(type: InlinedTypeNode, countNode: Boolean = true): Any? {
            if (countNode) budget?.spend()
            skipWs()
            if (peekBareNull()) {
                pos += "NULL".length
                return null
            }
            return when (type.type) {
                "list" -> parseList(type)
                "struct" -> parseStruct(type)
                "map" -> parseMap(type)
                else -> readLeaf(type)
            }
        }

        /**
         * DuckDB's postgres writer renders a nested value of a type PostgreSQL lacks (DATE,
         * TIMESTAMP, HUGEINT, ...) as the SQL expression `CAST('literal' AS VARCHAR)` inside the
         * struct/list text — and DuckDB itself then fails to read the row back (INTERNAL error).
         * The literal is recoverable, so unwrap it and decode under the declared leaf type.
         */
        private fun unwrapCastLiteral(token: String): String {
            val m = CAST_LITERAL.matchEntire(token) ?: return token
            return m.groupValues[1].replace("''", "'")
        }

        private fun readLeaf(type: InlinedTypeNode, key: Boolean = false): Any {
            skipWs()
            val quoted = peek() == '\''
            val token = readScalarToken(stopAtEquals = key, blobLeaf = type.type == "blob")
            return decodeNonNull(if (quoted) token else unwrapCastLiteral(token), type, strict)
        }

        private fun parseList(type: InlinedTypeNode): List<Any?> {
            expect('[')
            val out = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(parseValue(type.children[0]))
                skipWs()
                if (peek() == ']') {
                    pos++
                    return out
                }
                expect(',')
            }
        }

        private fun parseStruct(type: InlinedTypeNode): LinkedHashMap<String, Any?> {
            expect('{')
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                require(!strict || type.children.isEmpty()) { "missing STRUCT fields" }
                return out
            }
            while (true) {
                skipWs()
                val key = readScalarToken(stopAtColon = true)
                skipWs()
                expect(':')
                val child = type.children.firstOrNull { sameField(it.name, key) }
                requireNotNull(child) {
                    "struct field '$key' is not declared (fields: ${type.children.map { it.name }})"
                }
                require(!strict || !out.containsKey(child.name)) { "duplicate STRUCT field" }
                out[if (strict) child.name else key] = parseValue(child)
                skipWs()
                if (peek() == '}') {
                    pos++
                    require(!strict || out.size == type.children.size) { "missing STRUCT fields" }
                    return out
                }
                expect(',')
            }
        }

        /** Strict reads fold field names the way DuckDB folds identifiers. */
        private fun sameField(declared: String, key: String): Boolean =
            if (strict) Spec11InlineTypes.identifierKey(declared) == Spec11InlineTypes.identifierKey(key)
            else declared == key

        private fun parseMap(type: InlinedTypeNode): Map<Any, Any?> {
            expect('{')
            require(type.children.size == 2) { "MAP type requires key and value children" }
            val out = DecodedInlineMap(type.children[0])
            skipWs()
            if (peek() == '}') {
                pos++
                return out.build()
            }
            while (true) {
                skipWs()
                require(!peekBareNull(mapKey = true)) { "NULL MAP key" }
                val key = if (DucklakeTypeNames.isNested(type.children[0].type)) {
                    parseValue(type.children[0])
                } else {
                    budget?.spend()
                    readLeaf(type.children[0], key = true)
                }
                val nonNullKey = requireNotNull(key) { "NULL MAP key" }
                skipWs()
                expect('=')
                out.put(nonNullKey) { parseValue(type.children[1]) }
                skipWs()
                if (peek() == '}') {
                    pos++
                    return out.build()
                }
                expect(',')
            }
        }

        /** A quoted (`'…'`, `\`-escaped) or bare token; bare tokens end at the structural delimiters. */
        private fun readScalarToken(
            stopAtColon: Boolean = false,
            stopAtEquals: Boolean = false,
            blobLeaf: Boolean = false,
        ): String {
            skipWs()
            return when {
                peek() == '\'' -> if (blobLeaf) readQuotedBlob() else readQuoted()
                text.startsWith("CAST(", pos) -> readCastExpression()
                else -> readBare(stopAtColon, stopAtEquals)
            }
        }

        private fun readQuoted(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos]
                if (c == '\\' && pos + 1 < text.length) {
                    sb.append(text[pos + 1])
                    pos += 2
                }
                else if (c == '\'') {
                    pos++
                    return sb.toString()
                }
                else {
                    sb.append(c)
                    pos++
                }
            }
            throw IllegalArgumentException("unterminated quoted value")
        }

        /**
         * Quoted BLOB leaf inside a nested container: only `\\` and `\'` collapse at the outer
         * quote layer, while valid `\xHH` escapes pass through verbatim to [decodeBlobText]. Any
         * other outer backslash escape (truncated `\x0`, bare `\x`, `\X41`, `\a`, etc.) fails
         * instead of silently dropping the backslash.
         */
        private fun readQuotedBlob(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos]
                if (c == '\\') {
                    require(pos + 1 < text.length) { "unterminated quoted blob escape at $pos" }
                    when (val next = text[pos + 1]) {
                        '\\', '\'' -> {
                            sb.append(next)
                            pos += 2
                        }
                        'x' -> {
                            require(pos + 3 < text.length) { "truncated quoted blob hex escape at $pos" }
                            require(hexDigit(text[pos + 2]) >= 0 && hexDigit(text[pos + 3]) >= 0) {
                                "invalid quoted blob hex escape '${text.substring(pos, pos + 4)}' at $pos"
                            }
                            sb.append(text, pos, pos + 4)
                            pos += 4
                        }
                        else -> throw IllegalArgumentException("invalid quoted blob escape '\\$next' at $pos")
                    }
                }
                else if (c == '\'') {
                    pos++
                    return sb.toString()
                }
                else {
                    sb.append(c)
                    pos++
                }
            }
            throw IllegalArgumentException("unterminated quoted value")
        }

        /** `CAST('…' AS T)` — up to the matching parenthesis, honouring the quoted literal. */
        private fun readCastExpression(): String {
            val start = pos
            var depth = 0
            var inQuote = false
            while (pos < text.length) {
                val c = text[pos++]
                if (c == '\'') {
                    inQuote = !inQuote
                }
                else if (!inQuote && c == '(') {
                    depth++
                }
                else if (!inQuote && c == ')' && --depth == 0) {
                    break
                }
            }
            return text.substring(start, pos)
        }

        private fun readBare(stopAtColon: Boolean, stopAtEquals: Boolean): String {
            val start = pos
            while (pos < text.length && !isBareDelimiter(text[pos], stopAtColon, stopAtEquals)) {
                pos++
            }
            // Only ASCII spaces pad DuckDB's container delimiters; other whitespace can be payload.
            return text.substring(start, pos).trimEnd(' ')
        }

        private fun isBareDelimiter(c: Char, stopAtColon: Boolean, stopAtEquals: Boolean): Boolean =
            c == ',' || c == ']' || c == '}' || (stopAtColon && c == ':') || (stopAtEquals && c == '=')

        private fun peekBareNull(mapKey: Boolean = false): Boolean {
            if (!text.startsWith("NULL", pos)) {
                return false
            }
            // DuckDB can render a value such as "NULL x" without quotes. Only a whole
            // token followed by a delimiter (possibly separated by spaces) is SQL NULL.
            var after = pos + "NULL".length
            while (after < text.length && text[after] == ' ') after++
            return after == text.length || text[after] in NULL_TERMINATORS || (mapKey && text[after] == '=')
        }

        private fun peek(): Char = if (pos < text.length) text[pos] else '\u0000'

        private fun expect(c: Char) {
            skipWs()
            if (peek() != c) {
                throw IllegalArgumentException("expected '$c' at $pos in: $text")
            }
            pos++
        }

        private fun skipWs() {
            while (pos < text.length && text[pos] == ' ') {
                pos++
            }
        }

        fun expectEnd() {
            skipWs()
            if (pos != text.length) {
                throw IllegalArgumentException("unexpected trailing text at $pos in: $text")
            }
        }
    }

    private fun truncate(raw: Any): String {
        val s = if (raw is ByteArray) String(raw, StandardCharsets.UTF_8) else raw.toString()
        return if (s.length > 80) s.substring(0, 80) + "…" else s
    }
}
