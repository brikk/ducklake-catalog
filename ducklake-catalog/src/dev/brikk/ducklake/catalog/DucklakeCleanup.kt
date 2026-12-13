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

import java.time.OffsetDateTime

object DucklakeCleanupLimits {
    const val MAX_BATCH_SIZE = 1024

    /**
     * Maximum path length measured in Unicode code points (scalar values), matching SQL
     * `CHAR_LENGTH` / `SUBSTRING` and JVM `String.codePointCount` (at most 4 * 16,384 = 65,536
     * UTF-8 bytes; unpaired UTF-16 surrogates are rejected).
     */
    const val MAX_PATH_LENGTH = 16384
}

enum class DucklakeFileKind { DATA, DELETE }

/** Raw queue identity. Relative paths are catalog-root-relative, not table-relative. */
data class DucklakeScheduledFileEntry(
    val dataFileId: Long,
    val path: String,
    val pathIsRelative: Boolean,
    val scheduleStart: OffsetDateTime,
)

/**
 * Raw queued-ownership identity independent of `schedule_start`, including young and undated rows.
 * Relative paths resolve against the catalog `data_path` root, never against a table directory.
 */
data class DucklakeScheduledFileReference(
    val dataFileId: Long,
    val path: String,
    val pathIsRelative: Boolean,
)

/** A retained data/delete row, including retired files and files of dropped objects. */
data class DucklakeRetainedFileReference(
    val fileId: Long,
    val pathRef: DucklakeTableFilePathRef,
)
