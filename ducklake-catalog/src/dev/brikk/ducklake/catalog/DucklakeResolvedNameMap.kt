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

/**
 * Resolved column name mapping for a single present `mapping_id`, pairing its
 * `ducklake_column_mapping` header ([mappingId], [tableId], [type]) with its flattened
 * `ducklake_name_mapping` entries:
 * - [columnNames]: non-partition entries (`is_partition IS FALSE OR is_partition IS NULL`) across
 *   all nesting levels, mapping `target_field_id -> source_name`.
 * - [partitionNames]: top-level hive-partition entries (`parent_column IS NULL AND is_partition IS
 *   TRUE`), mapping `target_field_id -> source_name`.
 *
 * Presence in the map returned by [DucklakeCatalog.getNameMapsByIds] distinguishes a present
 * mapping — including an empty registered mapping (both maps empty), a regular-only mapping
 * ([partitionNames] empty), or a partition-only mapping ([columnNames] empty) — from a missing
 * `mapping_id` (absent from the returned map).
 */
@JvmRecord
data class DucklakeResolvedNameMap(
    val mappingId: Long,
    val tableId: Long,
    val type: String,
    val columnNames: Map<Long, String>,
    val partitionNames: Map<Long, String>,
)
