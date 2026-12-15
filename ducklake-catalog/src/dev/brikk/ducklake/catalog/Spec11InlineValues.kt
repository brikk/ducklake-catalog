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

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.core.exc.StreamConstraintsException
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.ZoneOffset

/**
 * Strict decoding of stored inline values into their DuckLake domain. SQL backends store inline
 * payloads in wider or text columns that do not enforce the original DuckDB leaf domains, so every
 * decoded value is re-checked against its declared type.
 */
internal object Spec11InlineValues {
    const val MAX_BYTES = 1_048_576
    private const val MAX_NODES = 65536
    private const val MAX_TIMETZ_OFFSET_SECONDS = 57599
    private const val NANOS_PER_SECOND = 1_000_000_000L
    private const val MICROS_PER_SECOND = 1_000_000L
    private val JSON = JsonFactory.builder().streamReadConstraints(
        StreamReadConstraints.builder().maxNestingDepth(64).maxStringLength(MAX_BYTES).maxNumberLength(4096).build(),
    ).build()

    fun decode(raw: Any?, type: InlinedTypeNode): Any? {
        val size = when (raw) {
            is String -> raw.length
            is ByteArray -> raw.size
            else -> 0
        }
        if (size > MAX_BYTES) unsupported("Inline value exceeds the $MAX_BYTES-character/byte budget")
        val value = InlinedValues.decodeStrict(raw, type)
        return try {
            Normalizer().value(value, type)
        } catch (e: DucklakeException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            throw DucklakeCatalogCorruptionException("Invalid inline value for ${type.name} (${type.type})", e)
        }
    }

    private class Normalizer {
        private var nodes = 0

        fun value(input: Any?, node: InlinedTypeNode): Any? {
            if (++nodes > MAX_NODES) unsupported("Inline value node budget exceeded")
            if (input == null) return null
            return when (node.type) {
                "struct" -> struct(input as Map<*, *>, node)
                "list" -> (input as List<*>).map { value(it, node.children.single()) }
                "map" -> map(input as Map<*, *>, node)
                else -> scalar(input, node.type)
            }
        }

        private fun struct(fields: Map<*, *>, node: InlinedTypeNode): Map<String, Any?> {
            require(fields.keys == node.children.map { it.name }.toSet()) { "missing/extra STRUCT fields" }
            return node.children.associateTo(linkedMapOf()) { it.name to value(fields[it.name], it) }
        }

        private fun map(entries: Map<*, *>, node: InlinedTypeNode): Map<Any, Any?> {
            val out = DecodedInlineMap(node.children[0])
            entries.forEach { (key, item) ->
                val normalized = requireNotNull(value(key, node.children[0])) { "NULL MAP key" }
                out.put(normalized) { value(item, node.children[1]) }
            }
            return out.build()
        }
    }

    /** Compare composite components in DuckDB order, with native equality at each scalar leaf. */
    fun keyIdentity(key: Any, type: InlinedTypeNode): Any = when (key) {
        is List<*> -> if (type.type == "list") {
            key.map { item -> item?.let { keyIdentity(it, type.children.single()) } }
        } else {
            key
        }
        is Map<*, *> -> when (type.type) {
            "struct" -> type.children.map { field -> key[field.name]?.let { keyIdentity(it, field) } }
            "map" -> {
                val (keyType, valueType) = type.children
                key.entries.map { (k, v) ->
                    k?.let { keyIdentity(it, keyType) } to v?.let { keyIdentity(it, valueType) }
                }
            }
            else -> key
        }
        is ByteArray -> ByteBuffer.wrap(key).asReadOnlyBuffer()
        is Float -> if (key == 0.0f) 0.0f else key
        is Double -> if (key == 0.0) 0.0 else key
        is BigDecimal -> if (key.compareTo(BigDecimal.ZERO) == 0) BigDecimal.ZERO else key.stripTrailingZeros()
        is DucklakeInterval -> intervalMicros(key)
        else -> key
    }

    private fun intervalMicros(interval: DucklakeInterval): BigInteger {
        val months = BigInteger.valueOf(interval.months).multiply(BigInteger.valueOf(30))
        val days = months.add(BigInteger.valueOf(interval.days))
        return days.multiply(BigInteger.valueOf(86_400_000_000L)).add(BigInteger.valueOf(interval.micros))
    }

    private fun scalar(value: Any, type: String): Any {
        val decimal = DucklakeTypeNames.parseDecimal(type)
        if (decimal != null) {
            val result = (value as BigDecimal).setScale(decimal.scale, RoundingMode.UNNECESSARY)
            require(result.precision() <= decimal.precision) { "decimal precision overflow" }
            return result
        }
        when (type) {
            "json" -> validateJson(value as String)
            "date" -> finiteInteger(BigInteger.valueOf((value as LocalDate).toEpochDay()), 32)
            "time" -> require((value as LocalTime).nano % 1000 == 0) { "TIME has sub-microsecond data" }
            "timetz" -> requireNativeTimeTz(value as OffsetTime)
            in DucklakeTypeNames.ZONED_TIMESTAMP_UNITS -> timestamp((value as OffsetDateTime).toLocalDateTime(), type)
            in DucklakeTypeNames.LOCAL_TIMESTAMP_UNITS -> timestamp(value as LocalDateTime, type)
        }
        return value
    }

    private fun requireNativeTimeTz(time: OffsetTime) {
        require(time.nano % 1000 == 0 && kotlin.math.abs(time.offset.totalSeconds) <= MAX_TIMETZ_OFFSET_SECONDS) {
            "native TIMETZ precision/offset overflow"
        }
    }

    private fun timestamp(value: LocalDateTime, type: String) {
        val units = DucklakeTypeNames.TIMESTAMP_UNITS[type] ?: MICROS_PER_SECOND
        val quantum = NANOS_PER_SECOND / units
        require(value.nano % quantum == 0L) { "timestamp precision mismatch" }
        val seconds = BigInteger.valueOf(value.toEpochSecond(ZoneOffset.UTC))
        finiteInteger(seconds.multiply(BigInteger.valueOf(units)) + BigInteger.valueOf(value.nano / quantum), 64)
        if (units < MICROS_PER_SECOND) {
            // DuckDB converts TIMESTAMP_S/_MS to microseconds to render them, so that range must hold too.
            val micros = seconds.multiply(BigInteger.valueOf(MICROS_PER_SECOND)) + (value.nano / 1000L).toBigInteger()
            val limit = BigInteger.ONE.shiftLeft(63)
            if (micros <= limit.negate() || micros >= limit - BigInteger.ONE) {
                unsupported("Inline TIMESTAMP_S/_MS value is outside DuckDB's microsecond range")
            }
        }
    }

    private fun finiteInteger(value: BigInteger, bits: Int) {
        val limit = BigInteger.ONE.shiftLeft(bits - 1)
        require(value > limit.negate() && value < limit - BigInteger.ONE) {
            "native temporal range overflow/infinity sentinel"
        }
    }

    private fun validateJson(value: String) {
        try {
            JSON.createParser(value).use(::consumeJson)
        } catch (e: StreamConstraintsException) {
            throw DucklakeInvalidOperationException("Inline JSON exceeds the depth/length representation budget")
                .also { it.initCause(e) }
        } catch (e: JsonProcessingException) {
            throw DucklakeCatalogCorruptionException("Invalid JSON in inline storage", e)
        }
    }

    private fun consumeJson(parser: JsonParser) {
        var depth = 0
        var roots = 0
        var tokens = 0
        while (true) {
            val token = parser.nextToken() ?: break
            if (++tokens > MAX_NODES) unsupported("Inline JSON token budget exceeded")
            when {
                token == JsonToken.START_ARRAY || token == JsonToken.START_OBJECT -> {
                    if (depth == 0) roots++
                    depth++
                }
                token == JsonToken.END_ARRAY || token == JsonToken.END_OBJECT -> depth--
                depth == 0 -> roots++
            }
            require(roots <= 1) { "trailing JSON value" }
        }
        require(roots == 1 && depth == 0) { "incomplete JSON value" }
    }

    private fun unsupported(message: String): Nothing = throw DucklakeInvalidOperationException(message)
}
