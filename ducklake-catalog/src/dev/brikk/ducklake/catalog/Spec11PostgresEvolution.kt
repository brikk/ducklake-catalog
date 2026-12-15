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

import org.jooq.DSLContext
import java.math.BigDecimal
import java.math.BigInteger
import java.time.LocalDate

/** Compile stable-ID plans once; validate the whole source before applying any projection/default. */
internal class Spec11PostgresEvolution(private val ctx: DSLContext, private val source: Spec11InlineSchema) {
    class Plan(
        val unchanged: Boolean,
        private val defaultCopyBytes: Int = 0,
        private val evaluate: (Any?, Budget) -> Any?,
    ) {
        fun apply(value: Any?): Any? = nested(value, Budget())

        fun applyPage(value: Any?, maximumDefaultBytes: Int): Any? = nested(value, Budget(maximumDefaultBytes.toLong()))

        fun nested(value: Any?, budget: Budget): Any? {
            budget.spend()
            budget.allocate(defaultCopyBytes)
            return evaluate(value, budget)
        }
    }

    class Budget(private val maximumDefaultBytes: Long? = null) {
        private var nodes = 0
        private var allocatedBytes = 0L

        fun spend() {
            if (++nodes > MAX_NODES) invalid("evolved inline value node budget exceeded")
        }

        fun allocate(bytes: Int) {
            allocatedBytes += bytes
            if (maximumDefaultBytes != null && allocatedBytes > maximumDefaultBytes) {
                invalid("evolved inline default copy byte budget exceeded")
            }
        }
    }

    fun plan(origin: Spec11InlineSchema.Node?, target: Spec11InlineSchema.Node): Plan {
        if (origin == null) return missing(target)
        val from = origin.type.type
        val to = target.type.type
        if (DucklakeTypeNames.isNested(from) || DucklakeTypeNames.isNested(to)) {
            if (from != to) invalid("container-kind conversion $from to $to is not supported")
            return when (from) {
                "struct" -> structure(origin, target)
                "list" -> list(origin, target)
                else -> map(origin, target)
            }
        }
        Spec11InlineTypes.requireConversion(from, to)
        if (from == "boolean" && (to.startsWith("decimal") || to in DucklakeTypeNames.FLOATING_TYPES)) {
            invalid("scalar conversion boolean to $to is rejected by DuckDB")
        }
        return Plan(from == to) { value, _ ->
            if (value == null || from == to) value else scalar(value, from, target.type)
        }
    }

    private fun missing(target: Spec11InlineSchema.Node): Plan {
        if (target.column.columnId in source.byId) invalid("field identity moved between parents")
        val value = Spec11InlineValues.decode(Spec11InlineDefaults.value(ctx, target), target.type)
        // Each row gets its own copy so callers cannot mutate a shared default.
        if (value is ByteArray) return Plan(false, value.size) { _, _ -> value.copyOf() }
        return Plan(false) { _, _ -> value }
    }

    private fun structure(origin: Spec11InlineSchema.Node, target: Spec11InlineSchema.Node): Plan {
        val old = origin.children.associateBy { it.column.columnId }
        val fields = target.children.map { child -> FieldPlan(child, old[child.column.columnId]) }
        val sameOrder = origin.children.map { it.column.columnId } == target.children.map { it.column.columnId }
        return Plan(sameOrder && fields.all(FieldPlan::unchanged)) { value, budget ->
            val input = value as Map<*, *>?
            if (input == null) null else fields.associateTo(linkedMapOf()) { it.name to it.evolve(input, budget) }
        }
    }

    private inner class FieldPlan(next: Spec11InlineSchema.Node, private val previous: Spec11InlineSchema.Node?) {
        val name: String = next.column.columnName
        private val transform = plan(previous, next)
        val unchanged: Boolean get() = transform.unchanged && name == previous?.column?.columnName

        fun evolve(input: Map<*, *>, budget: Budget): Any? =
            transform.nested(previous?.let { input[it.column.columnName] }, budget)
    }

    private fun list(origin: Spec11InlineSchema.Node, target: Spec11InlineSchema.Node): Plan {
        val element = elementPlans(origin, target).single()
        return Plan(element.unchanged) { value, budget -> (value as List<*>?)?.map { element.nested(it, budget) } }
    }

    private fun map(origin: Spec11InlineSchema.Node, target: Spec11InlineSchema.Node): Plan {
        val (key, item) = elementPlans(origin, target)
        return Plan(key.unchanged && item.unchanged) { value, budget ->
            (value as Map<*, *>?)?.let { evolveMap(it, target.type.children[0], key, item, budget) }
        }
    }

    private fun elementPlans(origin: Spec11InlineSchema.Node, target: Spec11InlineSchema.Node): List<Plan> {
        val pairs = origin.children.zip(target.children)
        if (pairs.any { (a, b) -> a.column.columnId != b.column.columnId }) invalid("list/map element identity changed")
        return pairs.map { (a, b) -> plan(a, b) }
    }

    companion object {
        private const val MAX_NODES = 65536

        private fun evolveMap(
            entries: Map<*, *>, keyType: InlinedTypeNode, key: Plan, item: Plan, budget: Budget,
        ): Map<Any, Any?> {
            val out = linkedMapOf<Any, Any?>()
            val identities = hashSetOf<Any>()
            entries.forEach { (oldKey, oldItem) ->
                val converted = key.nested(oldKey, budget) ?: corrupt("NULL evolved MAP key")
                if (!identities.add(Spec11InlineValues.keyIdentity(converted, keyType))) {
                    corrupt("duplicate evolved MAP key")
                }
                out[converted] = item.nested(oldItem, budget)
            }
            return out
        }

        private fun scalar(value: Any, source: String, target: InlinedTypeNode): Any? {
            val numeric = converted(value, source, target)
            if (infinite(numeric) && !infinite(value)) {
                invalid("finite numeric conversion exceeds the target floating domain")
            }
            return try {
                Spec11InlineValues.decode(numeric, target)
            } catch (e: DucklakeCatalogCorruptionException) {
                val message = "PostgreSQL value does not fit the target domain ${target.type}"
                throw DucklakeInvalidOperationException(message).also { it.initCause(e) }
            }
        }

        private fun infinite(value: Any): Boolean = when (value) {
            is Float -> value.isInfinite()
            is Double -> value.isInfinite()
            else -> false
        }

        private fun converted(value: Any, source: String, target: InlinedTypeNode): Any = when {
            target.type in DucklakeTypeNames.FLOATING_TYPES ->
                Spec11PostgresNumericCasts.floating(number(value), source, target.type == "float32")
            target.type.startsWith("decimal") -> if (value is BigDecimal) value else BigDecimal(value.toString())
            target.type.startsWith("timestamp") -> if (value is LocalDate) value.atStartOfDay() else value
            value is Boolean -> if (value) BigInteger.ONE else BigInteger.ZERO
            else -> BigInteger(value.toString())
        }

        private fun number(value: Any): Number = if (value is Boolean) (if (value) 1 else 0) else value as Number

        private fun invalid(message: String): Nothing =
            throw DucklakeInvalidOperationException("Final-1.1 PostgreSQL $message")

        private fun corrupt(message: String): Nothing =
            throw DucklakeCatalogCorruptionException("Final-1.1 PostgreSQL $message")
    }
}
