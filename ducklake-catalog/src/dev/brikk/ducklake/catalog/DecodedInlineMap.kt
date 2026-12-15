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

import java.util.AbstractMap.SimpleImmutableEntry

internal class DecodedInlineMap(private val keyType: InlinedTypeNode) {
    private val byIdentity = LinkedHashMap<Any, Map.Entry<Any, Any?>>()

    fun put(key: Any, value: () -> Any?) {
        val identity = Spec11InlineValues.keyIdentity(key, keyType)
        require(identity !in byIdentity) { "duplicate normalized MAP key" }
        byIdentity[identity] = SimpleImmutableEntry(key, value())
    }

    fun build(): Map<Any, Any?> = if (DucklakeTypeNames.isNested(keyType.type)) {
        CompositeKeyMap(keyType, byIdentity)
    } else {
        byIdentity.values.associateTo(LinkedHashMap(byIdentity.size)) { it.key to it.value }
    }

    /**
     * A Java Map used as a key ignores entry order, including when nested in a List or Struct.
     * Index composite keys by DuckDB equality while exposing the original decoded keys in order.
     */
    private class CompositeKeyMap(
        private val keyType: InlinedTypeNode,
        private val byIdentity: Map<Any, Map.Entry<Any, Any?>>,
    ) : AbstractMap<Any, Any?>() {
        override val entries: Set<Map.Entry<Any, Any?>> = object : AbstractSet<Map.Entry<Any, Any?>>() {
            override val size: Int get() = byIdentity.size

            override fun iterator(): Iterator<Map.Entry<Any, Any?>> = byIdentity.values.iterator()

            override fun contains(element: Map.Entry<Any, Any?>): Boolean =
                entry(element.key)?.let { it.value == element.value } ?: false
        }

        private fun entry(key: Any): Map.Entry<Any, Any?>? =
            byIdentity[Spec11InlineValues.keyIdentity(key, keyType)]

        override fun get(key: Any): Any? = entry(key)?.value

        override fun containsKey(key: Any): Boolean = entry(key) != null
    }
}
