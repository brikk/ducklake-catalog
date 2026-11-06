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

import dev.brikk.ducklake.catalog.DucklakeTypeNames.FLOATING_TYPES
import dev.brikk.ducklake.catalog.DucklakeTypeNames.LOCAL_TIMESTAMP_UNITS
import dev.brikk.ducklake.catalog.DucklakeTypeNames.SIGNED_INTEGER_BITS
import dev.brikk.ducklake.catalog.DucklakeTypeNames.UNSIGNED_INTEGER_BITS
import org.jooq.SQLDialect
import java.util.Locale

/** Closed type grammar: physical metadata is parsed as data, never interpolated as SQL. */
internal object Spec11InlineTypes {
    const val MAX_DEPTH = 64
    const val MAX_NODES = 4096
    const val MAX_TYPE_LENGTH = 16384
    private const val WITH_TIME_ZONE = "WITH TIME ZONE"
    private val SQL_SCALARS = mapOf(
        "BOOLEAN" to "boolean", "TINYINT" to "int8", "SMALLINT" to "int16", "INTEGER" to "int32",
        "BIGINT" to "int64", "HUGEINT" to "int128", "UTINYINT" to "uint8", "USMALLINT" to "uint16",
        "UINTEGER" to "uint32", "UBIGINT" to "uint64", "UHUGEINT" to "uint128", "FLOAT" to "float32",
        "DOUBLE" to "float64", "VARCHAR" to "varchar", "JSON" to "json", "BLOB" to "blob", "UUID" to "uuid",
        "DATE" to "date", "TIMESTAMP" to "timestamp", "TIMESTAMP_S" to "timestamp_s",
        "TIMESTAMP_MS" to "timestamp_ms", "TIMESTAMP_NS" to "timestamp_ns",
        "TIMESTAMP WITH TIME ZONE" to "timestamptz", "TIMESTAMPTZ_NS" to "timestamptz_ns", "TIME" to "time",
        "TIME_NS" to "time_ns", "TIME WITH TIME ZONE" to "timetz", "INTERVAL" to "interval", "NULL" to "null",
    )
    private val SCALARS = SQL_SCALARS.values.toSet() + "timestamp_us"

    /** Largest integral digit count of each type that widens to a decimal. */
    private val DECIMAL_DIGITS = mapOf(
        "boolean" to 1, "int8" to 3, "int16" to 5, "int32" to 10, "int64" to 19,
        "uint8" to 3, "uint16" to 5, "uint32" to 10, "uint64" to 20,
    )

    /** Native text preserves TIME 24:00/infinity boundaries, packed TIMETZ and nested intervals. */
    private val TEXT_TYPES = DucklakeTypeNames.TEMPORAL_TYPES + "interval"

    fun validate(type: InlinedTypeNode) {
        var nodes = 0
        fun visit(node: InlinedTypeNode, depth: Int) {
            if (++nodes > MAX_NODES || depth > MAX_DEPTH) invalid("inline type exceeds the node/depth budget")
            validateNode(node)
            node.children.forEach { visit(it, depth + 1) }
        }
        visit(type, 0)
    }

    private fun validateNode(node: InlinedTypeNode) {
        val expectedChildren = when (node.type) {
            "struct" -> node.children.size.also { if (it == 0) invalid("inline STRUCT has no fields") }
            "list" -> 1
            "map" -> 2
            else -> 0.also { if (!isSupportedScalar(node.type)) invalid("inline type ${node.type} is not supported") }
        }
        if (node.children.size != expectedChildren) invalid("inline type ${node.type} has invalid children")
        val distinctNames = node.children.map { identifierKey(it.name) }.distinct().size
        if (node.type == "struct" && distinctNames != node.children.size) {
            invalid("inline STRUCT has ambiguous field names")
        }
    }

    private fun isSupportedScalar(type: String): Boolean = type in SCALARS || supportedDecimal(type)

    fun physicalSql(type: InlinedTypeNode): String {
        validate(type)
        return InlinedDataTables.physicalType(storageType(type), SQLDialect.DUCKDB).also(::requireTypeLength)
    }

    private fun requireTypeLength(sql: String) {
        if (sql.length > MAX_TYPE_LENGTH) invalid("physical payload type exceeds the $MAX_TYPE_LENGTH-character budget")
    }

    private fun storageType(type: InlinedTypeNode): InlinedTypeNode = type.copy(
        type = if (type.type == "null") "\"NULL\"" else type.type,
        children = type.children.map(::storageType),
    )

    fun requiresText(type: InlinedTypeNode): Boolean = type.type in TEXT_TYPES || type.children.any(::requiresText)

    /** STRUCT, LIST and MAP values have no Java equality that matches DuckDB's, so they cannot be MAP keys. */
    fun hasCompositeMapKey(type: InlinedTypeNode): Boolean =
        (type.type == "map" && DucklakeTypeNames.isNested(type.children[0].type)) ||
            type.children.any(::hasCompositeMapKey)

    /** `_ducklake_`-prefixed names belong to the inline table's metadata columns. */
    fun isReservedName(name: String): Boolean = identifierKey(name).startsWith("_ducklake_")

    fun parsePhysical(sql: String): InlinedTypeNode {
        requireTypeLength(sql)
        return Parser(sql).parse().also(::validate)
    }

    /** Native lossless widening only; no text-to-number or narrowing metadata casts. */
    fun requireConversion(source: String, target: String) {
        val from = canonical(source)
        val to = canonical(target)
        if (from == to || numericPromotion(from, to) || temporalPromotion(from, to)) return
        if (from == "null") return
        invalid("scalar conversion $source to $target is not a supported widening")
    }

    private fun numericPromotion(from: String, to: String): Boolean {
        if (!isNumeric(from)) return false
        if (to == "float64") return true
        if (to == "float32") return from != "float64"
        SIGNED_INTEGER_BITS[to]?.let { width ->
            return from == "boolean" || SIGNED_INTEGER_BITS.fitsIn(from, width) ||
                UNSIGNED_INTEGER_BITS.fitsIn(from, width - 1)
        }
        UNSIGNED_INTEGER_BITS[to]?.let { width ->
            return from == "boolean" || UNSIGNED_INTEGER_BITS.fitsIn(from, width)
        }
        return decimalPromotion(from, to)
    }

    private fun Map<String, Int>.fitsIn(type: String, width: Int): Boolean = this[type]?.let { it <= width } == true

    private fun isNumeric(type: String): Boolean = type in SIGNED_INTEGER_BITS || type in UNSIGNED_INTEGER_BITS ||
        type == "boolean" || type in FLOATING_TYPES || supportedDecimal(type)

    private fun decimalPromotion(from: String, to: String): Boolean {
        val target = DucklakeTypeNames.parseDecimal(to) ?: return false
        val integral = target.precision - target.scale
        val source = DucklakeTypeNames.parseDecimal(from)
        if (source != null) return target.scale >= source.scale && integral >= source.precision - source.scale
        return DECIMAL_DIGITS[from]?.let { integral >= it } == true
    }

    /** Timezone-dependent promotions need an explicit session-zone contract, not an implicit UTC cast. */
    private fun temporalPromotion(from: String, to: String): Boolean {
        val units = LOCAL_TIMESTAMP_UNITS[to] ?: return false
        return from == "date" || LOCAL_TIMESTAMP_UNITS[from]?.let { it <= units } == true
    }

    /** Only STRUCT ordering is immaterial. Missing/extra/renamed fields and leaf-type drift fail. */
    fun samePhysical(expected: InlinedTypeNode, actual: InlinedTypeNode): Boolean {
        val left = canonical(expected.type)
        if (left != canonical(actual.type)) return false
        if (left == "struct") {
            val fields = actual.children.associateBy { identifierKey(it.name) }
            return fields.size == expected.children.size && expected.children.all { child ->
                fields[identifierKey(child.name)]?.let { samePhysical(child, it) } == true
            }
        }
        return expected.children.size == actual.children.size &&
            expected.children.zip(actual.children).all { (a, b) -> samePhysical(a, b) }
    }

    /** DuckDB folds ASCII identifier letters, not arbitrary Unicode case equivalents. */
    fun identifierKey(name: String): String =
        name.map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")

    private fun canonical(type: String): String {
        if (type == "timestamp_us") return "timestamp"
        val decimal = DucklakeTypeNames.parseDecimal(type) ?: return type
        return "decimal(${decimal.precision},${decimal.scale})"
    }

    private fun supportedDecimal(type: String): Boolean {
        val decimal = DucklakeTypeNames.parseDecimal(type) ?: return false
        return decimal.precision in 1..38 && decimal.scale in 0..decimal.precision
    }

    private fun invalid(detail: String): Nothing = throw DucklakeInvalidOperationException("Final-1.1 $detail")

    private class Parser(private val sql: String) {
        private var position = 0
        private var nodes = 0

        fun parse(): InlinedTypeNode = type("", 0).also {
            whitespace()
            if (position != sql.length) invalid("physical inline type has trailing syntax")
        }

        private fun type(name: String, depth: Int): InlinedTypeNode {
            if (++nodes > MAX_NODES || depth > MAX_DEPTH) invalid("physical inline type exceeds the node/depth budget")
            val keyword = identifier().uppercase(Locale.ROOT)
            var result = when (keyword) {
                "STRUCT" -> struct(name, depth)
                "MAP" -> map(name, depth)
                "DECIMAL" -> decimal(name)
                else -> scalar(keyword, name)
            }
            whitespace()
            while (peek() == '[') {
                expect('[')
                expect(']') // DuckLake stores native arrays as LIST; do not guess fixed-array layouts.
                if (++nodes > MAX_NODES) invalid("physical inline type exceeds the node/depth budget")
                result = InlinedTypeNode("list", name, listOf(result.copy(name = "element")))
                whitespace()
            }
            return result
        }

        private fun struct(name: String, depth: Int): InlinedTypeNode {
            expect('(')
            val children = mutableListOf<InlinedTypeNode>()
            do {
                val field = identifier()
                children.add(type(field, depth + 1))
                whitespace()
                if (peek() != ',') break
                position++
            } while (true)
            expect(')')
            return InlinedTypeNode("struct", name, children)
        }

        private fun map(name: String, depth: Int): InlinedTypeNode {
            expect('(')
            val key = type("key", depth + 1)
            expect(',')
            val value = type("value", depth + 1)
            expect(')')
            return InlinedTypeNode("map", name, listOf(key, value))
        }

        private fun decimal(name: String): InlinedTypeNode {
            expect('(')
            val precision = digits()
            expect(',')
            val scale = digits()
            expect(')')
            return InlinedTypeNode("decimal($precision,$scale)", name)
        }

        private fun scalar(keyword: String, name: String): InlinedTypeNode {
            whitespace()
            val zoned = keyword in setOf("TIMESTAMP", "TIME") && sql.startsWith(WITH_TIME_ZONE, position)
            if (zoned) position += WITH_TIME_ZONE.length
            val complete = if (zoned) "$keyword $WITH_TIME_ZONE" else keyword
            val logical = SQL_SCALARS[complete] ?: invalid("physical inline type $complete is not supported")
            return InlinedTypeNode(logical, name)
        }

        private fun identifier(): String {
            whitespace()
            if (peek() == '"') return quotedIdentifier()
            val start = position
            while (position < sql.length && !sql[position].isWhitespace() && sql[position] !in "(),[]") position++
            if (position == start) invalid("physical inline type has an invalid identifier")
            return sql.substring(start, position)
        }

        private fun quotedIdentifier(): String {
            position++
            val value = StringBuilder()
            while (position < sql.length) {
                val char = sql[position++]
                when {
                    char != '"' -> value.append(char)
                    peek() == '"' -> value.append('"').also { position++ }
                    else -> return value.toString()
                }
            }
            invalid("physical inline type has an unterminated field name")
        }

        private fun digits(): String {
            whitespace()
            val start = position
            while (peek().isDigit()) position++
            if (position == start || position - start > 2) {
                invalid("physical inline DECIMAL precision/scale must have one or two digits")
            }
            return sql.substring(start, position)
        }

        private fun whitespace() {
            while (position < sql.length && sql[position].isWhitespace()) position++
        }

        private fun peek(): Char = sql.getOrNull(position) ?: '\u0000'

        private fun expect(char: Char) {
            whitespace()
            if (peek() != char) invalid("physical inline type expected '$char'")
            position++
        }
    }
}
