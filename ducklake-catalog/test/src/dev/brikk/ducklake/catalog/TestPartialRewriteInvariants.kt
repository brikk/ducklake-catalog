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
import java.time.Instant

/**
 * Partial rewrite physically removes sources; outputs must preserve total row counts, derive
 * endpoints from nonempty source begin snapshots, cover every nonempty source begin, and never
 * duplicate or reuse source or scheduled paths, while preserving valid splits and gaps.
 */
internal class TestPartialRewriteInvariants {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun enforcesCardinalityEndpointsCoverageAndPathUniquenessWhilePreservingValidSplits(): Unit =
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    c.createTable("main", "prw_inv", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                    val s0 = c.currentSnapshotId
                    val tid = c.getTable("main", "prw_inv", s0)!!.tableId
                    val cid = c.getTableColumns(tid, s0).single().columnId

                    c.commitInsert(tid, listOf(frag("src-a.parquet", cid, 2L)))
                    val sA = c.currentSnapshotId
                    c.createSchema("mid_unrelated")
                    val sMid = c.currentSnapshotId
                    c.commitInsert(tid, listOf(frag("src-b.parquet", cid, 2L)))
                    val sB = c.currentSnapshotId
                    c.commitInsert(tid, listOf(frag("src-c.parquet", cid, 2L)))
                    val sC = c.currentSnapshotId

                    val sources = c.getDataFiles(tid, sC).sortedBy { it.beginSnapshot }
                    val sourceIds = sources.mapTo(linkedSetOf()) { it.dataFileId }
                    val statsBefore = c.getTableStats(tid)

                    // 1. Output total != source total.
                    for (wrongTotal in listOf(4L, 8L)) {
                        assertThatThrownBy {
                            c.rewriteDataFilesPartial(
                                tid,
                                sourceIds,
                                listOf(PartialMergedFile(frag("wrong-tot.parquet", cid, wrongTotal), sA, sC)),
                                sC,
                            )
                        }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("output record count")
                    }

                    // 2. Zero-row output for nonempty sources rejected.
                    assertThatThrownBy {
                        c.rewriteDataFilesPartial(
                            tid,
                            sourceIds,
                            listOf(
                                PartialMergedFile(frag("zero.parquet", cid, 0L), sA, sA),
                                PartialMergedFile(frag("rest.parquet", cid, 6L), sA, sC),
                            ),
                            sC,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("must be positive")

                    // 3. Impossible 1-row multi-snapshot output rejected.
                    assertThatThrownBy {
                        c.rewriteDataFilesPartial(
                            tid,
                            sourceIds,
                            listOf(
                                PartialMergedFile(frag("one-multi.parquet", cid, 1L), sA, sB),
                                PartialMergedFile(frag("five.parquet", cid, 5L), sB, sC),
                            ),
                            sC,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("at least 2 rows")

                    // 4. Fabricated endpoint sMid (not in nonempty source begins {sA, sB, sC}) rejected.
                    assertThatThrownBy {
                        c.rewriteDataFilesPartial(
                            tid,
                            sourceIds,
                            listOf(
                                PartialMergedFile(frag("fab1.parquet", cid, 2L), sA, sMid),
                                PartialMergedFile(frag("fab2.parquet", cid, 4L), sB, sC),
                            ),
                            sC,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("must derive from source begin_snapshots")

                    // 5. Impossible per-interval cardinality (3 rows in [sA, sA] when sA has only 2 rows).
                    assertThatThrownBy {
                        c.rewriteDataFilesPartial(
                            tid,
                            sourceIds,
                            listOf(
                                PartialMergedFile(frag("too-many-a.parquet", cid, 3L), sA, sA),
                                PartialMergedFile(frag("bc.parquet", cid, 3L), sB, sC),
                            ),
                            sC,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("cannot be feasibly assigned")

                    // 6. Duplicate output path rejected.
                    assertThatThrownBy {
                        c.rewriteDataFilesPartial(
                            tid,
                            sourceIds,
                            listOf(
                                PartialMergedFile(frag("dup-out.parquet", cid, 4L), sA, sC),
                                PartialMergedFile(frag("dup-out.parquet", cid, 2L), sB, sB),
                            ),
                            sC,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("Duplicate partial rewrite output path")

                    // 7. Reusing a retired source path rejected.
                    assertThatThrownBy {
                        c.rewriteDataFilesPartial(
                            tid,
                            sourceIds,
                            listOf(PartialMergedFile(frag("src-a.parquet", cid, 6L), sA, sC)),
                            sC,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("reuses a retired source path")

                    assertThat(c.currentSnapshotId).isEqualTo(sC)
                    assertThat(c.getDataFiles(tid, sC)).isEqualTo(sources)
                    assertThat(c.getTableStats(tid)).isEqualTo(statsBefore)
                    assertThat(c.listScheduledFileBatch(Instant.now().plusSeconds(3600), 100)).isEmpty()

                    // 8. Omitting nonempty source begin sC while total and per-output bounds hold is rejected.
                    c.commitInsert(tid, listOf(frag("src-d.parquet", cid, 2L)))
                    val sD = c.currentSnapshotId
                    val fourSources = c.getDataFiles(tid, sD).sortedBy { it.beginSnapshot }
                    val fourSourceIds = fourSources.mapTo(linkedSetOf()) { it.dataFileId }
                    assertThatThrownBy {
                        c.rewriteDataFilesPartial(
                            tid,
                            fourSourceIds,
                            listOf(
                                PartialMergedFile(frag("omit-a.parquet", cid, 2L), sA, sA),
                                PartialMergedFile(frag("omit-ab.parquet", cid, 4L), sA, sB),
                                PartialMergedFile(frag("omit-d.parquet", cid, 2L), sD, sD),
                            ),
                            sD,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("cannot be feasibly assigned")
                    assertThat(c.currentSnapshotId).isEqualTo(sD)

                    // 9. Valid arbitrary split with snapshot gap: [sA, sC] (4 rows) + [sB, sB] (2 rows) succeeds.
                    c.rewriteDataFilesPartial(
                        tid,
                        sourceIds,
                        listOf(
                            PartialMergedFile(frag("split-ac.parquet", cid, 4L), sA, sC),
                            PartialMergedFile(frag("split-b.parquet", cid, 2L), sB, sB),
                        ),
                        sD,
                    )
                    val after = c.getDataFiles(tid, c.currentSnapshotId).associateBy { it.path }
                    assertThat(after.keys)
                        .containsExactlyInAnyOrder("split-ac.parquet", "split-b.parquet", "src-d.parquet")
                    val partialAc = after.getValue("split-ac.parquet")
                    assertThat(partialAc.beginSnapshot).isEqualTo(sA)
                    assertThat(partialAc.partialMax).isEqualTo(sC)
                    assertThat(after.getValue("split-b.parquet").beginSnapshot).isEqualTo(sB)
                    assertThat(after.getValue("split-b.parquet").partialMax).isEqualTo(sB)

                    // 10. Ordinary rewrite of partial source [sA, sC] planned at sB (< partial_max sC) is rejected
                    // on partial_max; planning at sC predates the merge_adjacent commit at beforePartialOrd and
                    // conflicts; planning at beforePartialOrd succeeds.
                    val beforePartialOrd = c.currentSnapshotId
                    assertThatThrownBy {
                        c.rewriteDataFiles(
                            tid,
                            setOf(partialAc.dataFileId),
                            listOf(frag("ord-truncates-partial.parquet", cid, 2L)),
                            sB,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("partial_max")
                    assertThat(c.currentSnapshotId).isEqualTo(beforePartialOrd)

                    assertThatThrownBy {
                        c.rewriteDataFiles(
                            tid,
                            setOf(partialAc.dataFileId),
                            listOf(frag("ord-pre-merge.parquet", cid, 4L)),
                            sC,
                        )
                    }
                        .isInstanceOf(LogicalConflictException::class.java)
                        .hasMessageContaining("compacted it")
                    assertThat(c.currentSnapshotId).isEqualTo(beforePartialOrd)

                    c.rewriteDataFiles(
                        tid,
                        setOf(partialAc.dataFileId),
                        listOf(frag("ord-full-partial.parquet", cid, 4L)),
                        beforePartialOrd,
                    )
                    assertThat(c.currentSnapshotId).isEqualTo(beforePartialOrd + 1)

                    // 11. Reusing src-a.parquet (now in ducklake_files_scheduled_for_deletion) is rejected.
                    val freshFile = after.getValue("src-d.parquet")
                    val beforeReuse = c.currentSnapshotId
                    assertThatThrownBy {
                        c.rewriteDataFilesPartial(
                            tid,
                            setOf(freshFile.dataFileId),
                            listOf(PartialMergedFile(frag("src-a.parquet", cid, 2L), sD, sD)),
                            beforeReuse,
                        )
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("already scheduled for deletion")
                    assertThat(c.currentSnapshotId).isEqualTo(beforeReuse)
                }
            }

        @Test
        fun greedyAssignmentRejectsEndpointOverdemandAndAcceptsNestedValidGaps(): Unit = fixture().use { f ->
            f.seed()
            f.reader().use { c ->
                // Astra counterexample: sources 3:1 and 5:3, two 2-row outputs [3,5] both demand a row from 3.
                c.createTable("main", "prw_ep", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                val tid = c.getTable("main", "prw_ep", c.currentSnapshotId)!!.tableId
                val cid = c.getTableColumns(tid, c.currentSnapshotId).single().columnId
                c.commitInsert(tid, listOf(frag("ep-1.parquet", cid, 1L)))
                val s1 = c.currentSnapshotId
                c.commitInsert(tid, listOf(frag("ep-3.parquet", cid, 3L)))
                val s2 = c.currentSnapshotId
                val epSources = c.getDataFiles(tid, s2).mapTo(linkedSetOf()) { it.dataFileId }

                assertThatThrownBy {
                    c.rewriteDataFilesPartial(
                        tid,
                        epSources,
                        listOf(
                            PartialMergedFile(frag("out-1.parquet", cid, 2L), s1, s2),
                            PartialMergedFile(frag("out-2.parquet", cid, 2L), s1, s2),
                        ),
                        s2,
                    )
                }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("insufficient source rows at begin_snapshot $s1")
                assertThat(c.currentSnapshotId).isEqualTo(s2)

                // Valid assignment for 1+3 rows: [s1, s2] (2 rows) + [s2, s2] (2 rows) succeeds.
                c.rewriteDataFilesPartial(
                    tid,
                    epSources,
                    listOf(
                        PartialMergedFile(frag("valid-1.parquet", cid, 2L), s1, s2),
                        PartialMergedFile(frag("valid-2.parquet", cid, 2L), s2, s2),
                    ),
                    s2,
                )
                assertThat(c.currentSnapshotId).isEqualTo(s2 + 1)

                // Valid nested gap split: 4 single-row sources {a, b, c, d} -> [a, d] (2 rows) + [b, c] (2 rows).
                c.createTable("main", "prw_nested", listOf(TableColumnSpec.leaf("id", "int32", true)), null, null)
                val nid = c.getTable("main", "prw_nested", c.currentSnapshotId)!!.tableId
                val ncid = c.getTableColumns(nid, c.currentSnapshotId).single().columnId
                val snaps = (1..4).map { idx ->
                    c.commitInsert(nid, listOf(frag("n-$idx.parquet", ncid, 1L)))
                    c.currentSnapshotId
                }
                val nestedSources = c.getDataFiles(nid, snaps.last()).mapTo(linkedSetOf()) { it.dataFileId }
                c.rewriteDataFilesPartial(
                    nid,
                    nestedSources,
                    listOf(
                        PartialMergedFile(frag("outer.parquet", ncid, 2L), snaps[0], snaps[3]),
                        PartialMergedFile(frag("inner.parquet", ncid, 2L), snaps[1], snaps[2]),
                    ),
                    snaps.last(),
                )
                assertThat(c.getDataFiles(nid, c.currentSnapshotId).map { it.path })
                    .containsExactlyInAnyOrder("outer.parquet", "inner.parquet")
            }
        }
    }

    companion object {
        private fun frag(path: String, colId: Long, records: Long) = DucklakeWriteFragment(
            path,
            100L,
            0L,
            records,
            listOf(DucklakeFileColumnStats(colId, records * 4L, records, 0L, "1", "9", false)),
        )
    }
}
