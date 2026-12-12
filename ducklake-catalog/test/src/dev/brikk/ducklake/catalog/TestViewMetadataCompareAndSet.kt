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
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Deterministic regression and multi-backend contract tests for versioned compare-and-set
 * [DucklakeCatalog.setViewTag] and [DucklakeCatalog.replaceViewMetadata].
 *
 * Covers the A-01 lost-update race (reader A observes a view, writer B commits a new view
 * definition or tag, and A must fail non-retryably rather than restore stale SQL, aliases, or
 * tags), valid unrelated concurrent commits, repeated same-comment updates and clears, absent
 * view/schema names, in-flight concurrency, and encrypted catalogs.
 */
internal class TestViewMetadataCompareAndSet {
    @Nested inner class Local : BackendContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : BackendContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : BackendContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : BackendContract({ LegacyWriteFixture.Postgres() })
    @Nested inner class MySql : BackendContract({ LegacyWriteFixture.MySql() })

    abstract class BackendContract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun setViewTagRetainsSqlDialectAliasesAndOtherTagsAndSupportsTimeTravel() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    c.createSchema("cas")
                    c.createView(
                        "cas",
                        "v",
                        "SELECT 1 AS a, 'x' AS b",
                        "trino",
                        listOf("a", "b"),
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "initial",
                            "trino.column_types" to "\"integer\",\"varchar\"",
                            "engine.owner" to "alice",
                        ),
                    )
                    val s1 = c.currentSnapshotId
                    val v1 = c.getView("cas", "v", s1)!!

                    // Update only the comment tag using the read precondition.
                    c.setViewTag(
                        "cas",
                        "v",
                        DucklakeView.COMMENT_TAG_KEY,
                        "updated comment",
                        ViewMetadataPrecondition.fromRead(v1, s1),
                    )
                    val s2 = c.currentSnapshotId
                    assertThat(s2).isGreaterThan(s1)

                    val v2 = c.getView("cas", "v", s2)!!
                    assertThat(v2.viewId).isEqualTo(v1.viewId)
                    assertThat(v2.viewUuid).isEqualTo(v1.viewUuid)
                    assertThat(v2.sql).isEqualTo("SELECT 1 AS a, 'x' AS b")
                    assertThat(v2.dialect).isEqualTo("trino")
                    assertThat(v2.columnAliases).containsExactly("a", "b")
                    assertThat(v2.beginSnapshot).isEqualTo(v1.beginSnapshot)
                    assertThat(v2.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "updated comment",
                            "trino.column_types" to "\"integer\",\"varchar\"",
                            "engine.owner" to "alice",
                        ),
                    )

                    // Time travel to s1 still sees the original comment and tags.
                    val atS1 = c.getView("cas", "v", s1)!!
                    assertThat(atS1.comment).isEqualTo("initial")
                    assertThat(atS1.tags).containsOnlyKeys(
                        DucklakeView.COMMENT_TAG_KEY,
                        "trino.column_types",
                        "engine.owner",
                    )

                    // Clearing comment retains SQL, dialect, aliases, and all other tags.
                    c.setViewTag(
                        "cas",
                        "v",
                        DucklakeView.COMMENT_TAG_KEY,
                        null,
                        ViewMetadataPrecondition.fromRead(v2, s2),
                    )
                    val s3 = c.currentSnapshotId
                    val v3 = c.getView("cas", "v", s3)!!
                    assertThat(v3.sql).isEqualTo("SELECT 1 AS a, 'x' AS b")
                    assertThat(v3.dialect).isEqualTo("trino")
                    assertThat(v3.columnAliases).containsExactly("a", "b")
                    assertThat(v3.comment).isNull()
                    assertThat(v3.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            "trino.column_types" to "\"integer\",\"varchar\"",
                            "engine.owner" to "alice",
                        ),
                    )
                    assertThat(c.getView("cas", "v", s2)!!.comment).isEqualTo("updated comment")
                }
            }
        }

        @Test
        fun setViewTagUpdateAndClearPreserveCaseDistinctSiblingTag() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    c.createSchema("case_tags")
                    c.createView(
                        "case_tags",
                        "v",
                        "SELECT 1 AS a",
                        "trino",
                        listOf("a"),
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "lower-v1",
                            "COMMENT" to "upper-keep",
                            "other" to "stay",
                        ),
                    )
                    val s1 = c.currentSnapshotId
                    val v1 = c.getView("case_tags", "v", s1)!!

                    c.setViewTag(
                        "case_tags",
                        "v",
                        DucklakeView.COMMENT_TAG_KEY,
                        "lower-v2",
                        ViewMetadataPrecondition.fromRead(v1, s1),
                    )
                    val s2 = c.currentSnapshotId
                    val v2 = c.getView("case_tags", "v", s2)!!
                    assertThat(v2.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "lower-v2",
                            "COMMENT" to "upper-keep",
                            "other" to "stay",
                        ),
                    )

                    c.setViewTag(
                        "case_tags",
                        "v",
                        DucklakeView.COMMENT_TAG_KEY,
                        null,
                        ViewMetadataPrecondition.fromRead(v2, s2),
                    )
                    val s3 = c.currentSnapshotId
                    val v3 = c.getView("case_tags", "v", s3)!!
                    assertThat(v3.comment).isNull()
                    assertThat(v3.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            "COMMENT" to "upper-keep",
                            "other" to "stay",
                        ),
                    )
                    assertThat(c.getView("case_tags", "v", s1)!!.tags)
                        .containsEntry(DucklakeView.COMMENT_TAG_KEY, "lower-v1")
                        .containsEntry("COMMENT", "upper-keep")
                }
            }
        }

        @Test
        fun lostUpdateRaceIsRejectedWithoutRestoringStaleSqlAliasesOrTags() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    c.createSchema("race")
                    c.createView(
                        "race",
                        "v",
                        "SELECT 1 AS old_col",
                        "trino",
                        listOf("old_col"),
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "old comment",
                            "trino.column_types" to "\"integer\"",
                        ),
                    )
                    // Writer A reads version at sA.
                    val sA = c.currentSnapshotId
                    val viewA = c.getView("race", "v", sA)!!
                    val preconditionA = ViewMetadataPrecondition.fromRead(viewA, sA)

                    // Writer B commits a full view replacement at sB.
                    c.replaceViewMetadata(
                        "race",
                        "v",
                        "SELECT 'fresh' AS new_col",
                        "duckdb",
                        listOf("new_col"),
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "b comment",
                            "trino.column_types" to "\"varchar\"",
                            "engine.b_only" to "present",
                        ),
                        preconditionA,
                    )
                    val sB = c.currentSnapshotId
                    assertThat(sB).isEqualTo(sA + 1)

                    // Writer A attempts setViewTag with stale precondition -> must reject non-retryably.
                    assertNonRetryableConflict {
                        c.setViewTag("race", "v", DucklakeView.COMMENT_TAG_KEY, "stale A comment", preconditionA)
                    }
                    // Writer A attempts CAS replaceViewMetadata with stale SQL/aliases/tags -> must reject.
                    assertNonRetryableConflict {
                        c.replaceViewMetadata(
                            "race",
                            "v",
                            viewA.sql,
                            viewA.dialect,
                            viewA.columnAliases,
                            viewA.tags + (DucklakeView.COMMENT_TAG_KEY to "stale A comment"),
                            preconditionA,
                        )
                    }
                    // Stale expectedBeginSnapshot must also reject even if readSnapshotId is current.
                    assertNonRetryableConflict {
                        c.setViewTag(
                            "race",
                            "v",
                            DucklakeView.COMMENT_TAG_KEY,
                            "stale begin",
                            ViewMetadataPrecondition(viewA.viewId, sB, viewA.beginSnapshot),
                        )
                    }

                    // No snapshot was minted by rejected writes and B's state is completely intact.
                    assertThat(c.currentSnapshotId).isEqualTo(sB)
                    val landed = c.getView("race", "v", sB)!!
                    assertThat(landed.sql).isEqualTo("SELECT 'fresh' AS new_col")
                    assertThat(landed.dialect).isEqualTo("duckdb")
                    assertThat(landed.columnAliases).containsExactly("new_col")
                    assertThat(landed.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "b comment",
                            "trino.column_types" to "\"varchar\"",
                            "engine.b_only" to "present",
                        ),
                    )

                    // Tag-only race: A2 reads at sB, B2 updates only a tag at sB2, A2 must conflict.
                    val preconditionA2 = ViewMetadataPrecondition.fromRead(landed, sB)
                    c.setViewTag("race", "v", "engine.b2", "tag-only", preconditionA2)
                    val sB2 = c.currentSnapshotId
                    assertNonRetryableConflict {
                        c.setViewTag("race", "v", DucklakeView.COMMENT_TAG_KEY, "stale after tag", preconditionA2)
                    }
                    assertNonRetryableConflict {
                        c.replaceViewMetadata(
                            "race",
                            "v",
                            "SELECT 99",
                            "trino",
                            listOf("n"),
                            emptyMap(),
                            preconditionA2,
                        )
                    }
                    assertThat(c.currentSnapshotId).isEqualTo(sB2)
                    assertThat(c.getView("race", "v", sB2)!!.tags).containsEntry("engine.b2", "tag-only")

                    // Drop + recreate race: new view_id under the same name must reject A3.
                    val viewBeforeDrop = c.getView("race", "v", sB2)!!
                    val preconditionBeforeDrop = ViewMetadataPrecondition.fromRead(viewBeforeDrop, sB2)
                    c.dropView("race", "v")
                    c.createView("race", "v", "SELECT 3 AS recreated", "trino", listOf("recreated"), emptyMap())
                    val sRecreated = c.currentSnapshotId
                    val recreated = c.getView("race", "v", sRecreated)!!
                    assertThat(recreated.viewId).isNotEqualTo(viewBeforeDrop.viewId)

                    assertNonRetryableConflict {
                        c.setViewTag("race", "v", DucklakeView.COMMENT_TAG_KEY, "wrong id", preconditionBeforeDrop)
                    }
                    assertNonRetryableConflict {
                        c.replaceViewMetadata(
                            "race",
                            "v",
                            "SELECT 0",
                            "trino",
                            emptyList(),
                            emptyMap(),
                            preconditionBeforeDrop,
                        )
                    }
                    assertThat(c.currentSnapshotId).isEqualTo(sRecreated)
                    assertThat(c.getView("race", "v", sRecreated)!!.sql).isEqualTo("SELECT 3 AS recreated")
                }
            }
        }

        @Test
        fun validConcurrentBAndSameCommentRepeatAndAbsentNamesBehaveDeterministically() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    c.createSchema("edge")
                    c.createView(
                        "edge",
                        "target",
                        "SELECT 1 AS id",
                        "trino",
                        listOf("id"),
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "same",
                            "trino.column_types" to "\"integer\"",
                        ),
                    )
                    val s0 = c.currentSnapshotId
                    val targetAtS0 = c.getView("edge", "target", s0)!!

                    // Valid concurrent B: unrelated view commit advances snapshot without touching target.
                    c.createView("edge", "other_view", "SELECT 2 AS o", "trino", listOf("o"), emptyMap())
                    val sB = c.currentSnapshotId
                    assertThat(sB).isGreaterThan(s0)

                    // A's precondition from s0 still holds -> succeeds and preserves other_view & target SQL/tags.
                    c.setViewTag(
                        "edge",
                        "target",
                        DucklakeView.COMMENT_TAG_KEY,
                        "same",
                        ViewMetadataPrecondition.fromRead(targetAtS0, s0),
                    )
                    val sRepeat1 = c.currentSnapshotId
                    assertThat(sRepeat1).isGreaterThan(sB)
                    val afterRepeat1 = c.getView("edge", "target", sRepeat1)!!
                    assertThat(afterRepeat1.sql).isEqualTo("SELECT 1 AS id")
                    assertThat(afterRepeat1.columnAliases).containsExactly("id")
                    assertThat(afterRepeat1.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "same",
                            "trino.column_types" to "\"integer\"",
                        ),
                    )
                    assertThat(c.getView("edge", "other_view", sRepeat1)!!.sql).isEqualTo("SELECT 2 AS o")

                    // Stale repeat with s0 after sRepeat1 committed must conflict.
                    assertNonRetryableConflict {
                        c.setViewTag(
                            "edge",
                            "target",
                            DucklakeView.COMMENT_TAG_KEY,
                            "same",
                            ViewMetadataPrecondition.fromRead(targetAtS0, s0),
                        )
                    }

                    // Fresh same-comment repeat succeeds cleanly.
                    c.setViewTag(
                        "edge",
                        "target",
                        DucklakeView.COMMENT_TAG_KEY,
                        "same",
                        ViewMetadataPrecondition.fromRead(afterRepeat1, sRepeat1),
                    )
                    val sRepeat2 = c.currentSnapshotId
                    assertThat(c.getView("edge", "target", sRepeat2)!!.comment).isEqualTo("same")

                    // Clear comment, then repeat clear when already absent.
                    val beforeClear = c.getView("edge", "target", sRepeat2)!!
                    c.setViewTag(
                        "edge",
                        "target",
                        DucklakeView.COMMENT_TAG_KEY,
                        null,
                        ViewMetadataPrecondition.fromRead(beforeClear, sRepeat2),
                    )
                    val sCleared1 = c.currentSnapshotId
                    assertThat(c.getView("edge", "target", sCleared1)!!.comment).isNull()
                    assertThat(c.getView("edge", "target", sCleared1)!!.tags)
                        .containsExactlyInAnyOrderEntriesOf(mapOf("trino.column_types" to "\"integer\""))

                    val afterClear1 = c.getView("edge", "target", sCleared1)!!
                    c.setViewTag(
                        "edge",
                        "target",
                        DucklakeView.COMMENT_TAG_KEY,
                        null,
                        ViewMetadataPrecondition.fromRead(afterClear1, sCleared1),
                    )
                    val sCleared2 = c.currentSnapshotId
                    assertThat(c.getView("edge", "target", sCleared2)!!.comment).isNull()
                    assertThat(c.getView("edge", "target", sCleared2)!!.tags)
                        .containsExactlyInAnyOrderEntriesOf(mapOf("trino.column_types" to "\"integer\""))

                    // Stale clear from sCleared1 after sCleared2 committed still conflicts via altered_view.
                    assertNonRetryableConflict {
                        c.setViewTag(
                            "edge",
                            "target",
                            DucklakeView.COMMENT_TAG_KEY,
                            "after empty clear",
                            ViewMetadataPrecondition.fromRead(afterClear1, sCleared1),
                        )
                    }

                    // Absent view name, absent schema, and renamed-away/dropped view throw EntityNotFound.
                    val validSnap = c.currentSnapshotId
                    assertThatThrownBy {
                        c.setViewTag("edge", "missing_view", "comment", "x", ViewMetadataPrecondition(999L, validSnap))
                    }.isInstanceOf(DucklakeEntityNotFoundException::class.java)
                        .satisfies({ e -> assertThat((e as DucklakeEntityNotFoundException).entityKind).isEqualTo("view") })
                    assertThatThrownBy {
                        c.replaceViewMetadata(
                            "edge",
                            "missing_view",
                            "SELECT 1",
                            "trino",
                            emptyList(),
                            emptyMap(),
                            ViewMetadataPrecondition(999L, validSnap),
                        )
                    }.isInstanceOf(DucklakeEntityNotFoundException::class.java)
                        .satisfies({ e -> assertThat((e as DucklakeEntityNotFoundException).entityKind).isEqualTo("view") })
                    assertThatThrownBy {
                        c.setViewTag("missing_schema", "target", "comment", "x", ViewMetadataPrecondition(999L, validSnap))
                    }.isInstanceOf(DucklakeEntityNotFoundException::class.java)
                        .satisfies({ e -> assertThat((e as DucklakeEntityNotFoundException).entityKind).isEqualTo("schema") })
                    assertThat(c.currentSnapshotId).isEqualTo(validSnap)

                    // Invalid inputs fail fast without minting snapshots.
                    assertThatThrownBy {
                        c.setViewTag("edge", "target", "", "x", ViewMetadataPrecondition(targetAtS0.viewId, validSnap))
                    }.isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy {
                        c.setViewTag("edge", "target", "comment", "x", ViewMetadataPrecondition(targetAtS0.viewId, validSnap + 5))
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    assertThat(c.currentSnapshotId).isEqualTo(validSnap)

                    // Dropped view -> EntityNotFound.
                    val preDrop = ViewMetadataPrecondition.fromRead(c.getView("edge", "target", validSnap)!!, validSnap)
                    c.dropView("edge", "target")
                    val afterDrop = c.currentSnapshotId
                    assertThatThrownBy {
                        c.setViewTag("edge", "target", "comment", "after drop", preDrop)
                    }.isInstanceOf(DucklakeEntityNotFoundException::class.java)
                    assertThat(c.currentSnapshotId).isEqualTo(afterDrop)
                }
            }
        }
    }

    @Test
    fun preconditionRejectsInvalidSnapshotBounds() {
        assertThatThrownBy { ViewMetadataPrecondition(1L, -1L) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ViewMetadataPrecondition(1L, 5L, -1L) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ViewMetadataPrecondition(1L, 5L, 6L) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    companion object {
        private fun assertNonRetryableConflict(block: () -> Unit) {
            assertThatThrownBy(block)
                .isInstanceOf(LogicalConflictException::class.java)
                .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
        }
    }
}
