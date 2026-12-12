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
 * Metadata-only registration row from `ducklake_inlined_data_tables` for one schema version of a
 * table (`ducklake_inlined_data_<tableId>_<schemaVersion>`).
 *
 * Unlike [DucklakeInlinedDataInfo], this record carries no `hasLiveRows` flag and does not probe
 * whether the physical inlined data table exists or contains live rows.
 */
@JvmRecord
data class DucklakeInlinedDataTableRegistration(
    val tableId: Long,
    val tableName: String,
    val schemaVersion: Long,
) {
    init {
        // Parity with Java record's compact-constructor requireNonNull on platform-typed callers.
        @Suppress("SENSELESS_COMPARISON")
        if (tableName == null) throw NullPointerException("tableName is null")
    }
}
