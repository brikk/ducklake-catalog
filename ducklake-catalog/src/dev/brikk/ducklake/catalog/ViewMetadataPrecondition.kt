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
 * Optimistic compare-and-set precondition for view metadata mutations.
 *
 * Requires that `(schemaName, viewName)` still resolves to [expectedViewId] at the current
 * snapshot and that neither the active `ducklake_view` row nor any `ducklake_tag` row for
 * [expectedViewId] changed after [readSnapshotId] (the snapshot at which the caller read the
 * view). When [expectedBeginSnapshot] is supplied, also verifies that the active `ducklake_view`
 * row still has `begin_snapshot == expectedBeginSnapshot`.
 */
@JvmRecord
data class ViewMetadataPrecondition(
    val expectedViewId: Long,
    val readSnapshotId: Long,
    val expectedBeginSnapshot: Long?,
) {
    constructor(expectedViewId: Long, readSnapshotId: Long) : this(expectedViewId, readSnapshotId, null)

    init {
        require(readSnapshotId >= 0) { "readSnapshotId must be non-negative: $readSnapshotId" }
        if (expectedBeginSnapshot != null) {
            require(expectedBeginSnapshot >= 0) {
                "expectedBeginSnapshot must be non-negative: $expectedBeginSnapshot"
            }
            require(expectedBeginSnapshot <= readSnapshotId) {
                "expectedBeginSnapshot ($expectedBeginSnapshot) must not exceed readSnapshotId ($readSnapshotId)"
            }
        }
    }

    companion object {
        /** Builds a precondition from a [DucklakeView] read at [readSnapshotId]. */
        @JvmStatic
        fun fromRead(view: DucklakeView, readSnapshotId: Long): ViewMetadataPrecondition =
            ViewMetadataPrecondition(view.viewId, readSnapshotId, view.beginSnapshot)
    }
}
