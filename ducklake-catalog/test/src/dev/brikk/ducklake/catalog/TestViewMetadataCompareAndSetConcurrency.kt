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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.nio.file.Files
import java.sql.DriverManager
import java.util.function.Supplier

/**
 * Concurrency, encrypted-catalog, SQL-bounded target `altered_view` paging, and MySQL
 * `utf8mb4_unicode_ci` tag-key collation regressions for compare-and-set view metadata APIs.
 */
internal class TestViewMetadataCompareAndSetConcurrency {
    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    inner class PostgresConcurrencyAndPaging {
        private lateinit var server: TestingDucklakePostgreSqlCatalogServer
        private lateinit var isolated: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog
        private lateinit var catalog: JdbcDucklakeCatalog

        @BeforeAll
        fun setUp() {
            server = TestingDucklakePostgreSqlCatalogServer()
            isolated = JdbcDucklakeCatalogTestDataGenerator.generateIsolatedCatalog(server, "view-cas-concurrency")
            catalog = JdbcDucklakeCatalog(isolated.config(5))
            catalog.createSchema("conc")
        }

        @AfterAll
        fun tearDown() {
            if (::catalog.isInitialized) catalog.close()
            if (::server.isInitialized) server.close()
        }

        @Test
        fun sameCommentRepeatLeavesSingleActiveTagRowAndPreservesHistory() {
            catalog.createView(
                "conc",
                "repeat_rows",
                "SELECT 1 AS a",
                "trino",
                listOf("a"),
                mapOf(DucklakeView.COMMENT_TAG_KEY to "same", "trino.column_types" to "\"integer\""),
            )
            val s1 = catalog.currentSnapshotId
            val v1 = catalog.getView("conc", "repeat_rows", s1)!!

            catalog.setViewTag(
                "conc",
                "repeat_rows",
                DucklakeView.COMMENT_TAG_KEY,
                "same",
                ViewMetadataPrecondition.fromRead(v1, s1),
            )
            val s2 = catalog.currentSnapshotId
            val v2 = catalog.getView("conc", "repeat_rows", s2)!!

            DriverManager.getConnection(isolated.jdbcUrl, isolated.user, isolated.password).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery(
                        "SELECT count(*) FROM ducklake_tag WHERE object_id = ${v1.viewId} " +
                            "AND key = 'comment' AND end_snapshot IS NULL",
                    ).use { rs ->
                        assertThat(rs.next()).isTrue()
                        assertThat(rs.getLong(1)).isEqualTo(1L)
                    }
                    st.executeQuery(
                        "SELECT count(*) FROM ducklake_tag WHERE object_id = ${v1.viewId} " +
                            "AND key = 'comment' AND end_snapshot = $s2",
                    ).use { rs ->
                        assertThat(rs.next()).isTrue()
                        assertThat(rs.getLong(1)).isEqualTo(1L)
                    }
                    st.executeQuery(
                        "SELECT count(*) FROM ducklake_view WHERE view_id = ${v1.viewId} AND end_snapshot IS NULL",
                    ).use { rs ->
                        assertThat(rs.next()).isTrue()
                        assertThat(rs.getLong(1)).isEqualTo(1L)
                    }
                }
            }
            assertThat(v2.beginSnapshot).isEqualTo(v1.beginSnapshot)
            assertThat(v2.sql).isEqualTo("SELECT 1 AS a")
            assertThat(v2.tags).containsEntry("trino.column_types", "\"integer\"")
        }

        @Test
        fun parkedSetViewTagConflictsWithConcurrentReplaceViewMetadata() {
            catalog.createView(
                "conc",
                "duel_tag_vs_replace",
                "SELECT 1 AS a",
                "trino",
                listOf("a"),
                mapOf(DucklakeView.COMMENT_TAG_KEY to "v1", "trino.column_types" to "\"integer\""),
            )
            val s0 = catalog.currentSnapshotId
            val v0 = catalog.getView("conc", "duel_tag_vs_replace", s0)!!
            val precondition = ViewMetadataPrecondition.fromRead(v0, s0)

            val result = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                catalog,
                Runnable {
                    catalog.replaceViewMetadata(
                        "conc",
                        "duel_tag_vs_replace",
                        "SELECT 2 AS b",
                        "trino",
                        listOf("b"),
                        mapOf(DucklakeView.COMMENT_TAG_KEY to "winner", "trino.column_types" to "\"bigint\""),
                        precondition,
                    )
                },
                Runnable {
                    catalog.setViewTag(
                        "conc",
                        "duel_tag_vs_replace",
                        DucklakeView.COMMENT_TAG_KEY,
                        "loser",
                        precondition,
                    )
                },
            )

            assertThat(result.loserException).isInstanceOf(LogicalConflictException::class.java)
            assertThat((result.loserException as TransactionConflictException).retryable()).isFalse()
            // Under READ COMMITTED the precondition detects the committed winner on attempt 1;
            // under snapshot isolation it fails non-retryably on attempt 2. Never burns retries.
            assertThat(result.loserAttemptCount).isBetween(1, 2)

            val landed = catalog.getView("conc", "duel_tag_vs_replace", catalog.currentSnapshotId)!!
            assertThat(landed.sql).isEqualTo("SELECT 2 AS b")
            assertThat(landed.columnAliases).containsExactly("b")
            assertThat(landed.comment).isEqualTo("winner")
            assertThat(landed.tags).containsEntry("trino.column_types", "\"bigint\"")
        }

        @Test
        fun parkedCasReplaceConflictsWithConcurrentSetViewTag() {
            catalog.createView(
                "conc",
                "duel_replace_vs_tag",
                "SELECT 1 AS a",
                "trino",
                listOf("a"),
                mapOf(DucklakeView.COMMENT_TAG_KEY to "v1", "trino.column_types" to "\"integer\""),
            )
            val s0 = catalog.currentSnapshotId
            val v0 = catalog.getView("conc", "duel_replace_vs_tag", s0)!!
            val precondition = ViewMetadataPrecondition.fromRead(v0, s0)

            val result = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                catalog,
                Runnable {
                    catalog.setViewTag(
                        "conc",
                        "duel_replace_vs_tag",
                        DucklakeView.COMMENT_TAG_KEY,
                        "winner-tag",
                        precondition,
                    )
                },
                Runnable {
                    catalog.replaceViewMetadata(
                        "conc",
                        "duel_replace_vs_tag",
                        "SELECT 9 AS stale",
                        "trino",
                        listOf("stale"),
                        mapOf(DucklakeView.COMMENT_TAG_KEY to "loser-replace"),
                        precondition,
                    )
                },
            )

            assertThat(result.loserException).isInstanceOf(LogicalConflictException::class.java)
            assertThat((result.loserException as TransactionConflictException).retryable()).isFalse()
            // Under READ COMMITTED the precondition detects the committed winner on attempt 1;
            // under snapshot isolation it fails non-retryably on attempt 2. Never burns retries.
            assertThat(result.loserAttemptCount).isBetween(1, 2)

            val landed = catalog.getView("conc", "duel_replace_vs_tag", catalog.currentSnapshotId)!!
            assertThat(landed.sql).isEqualTo("SELECT 1 AS a")
            assertThat(landed.columnAliases).containsExactly("a")
            assertThat(landed.comment).isEqualTo("winner-tag")
            assertThat(landed.tags).containsEntry("trino.column_types", "\"integer\"")
        }

        @Test
        fun parkedSetViewTagRetriesAndSucceedsAgainstUnrelatedConcurrentCommit() {
            catalog.createView(
                "conc",
                "target_view",
                "SELECT 1 AS x",
                "trino",
                listOf("x"),
                mapOf("trino.column_types" to "\"integer\""),
            )
            val s0 = catalog.currentSnapshotId
            val v0 = catalog.getView("conc", "target_view", s0)!!
            val precondition = ViewMetadataPrecondition.fromRead(v0, s0)

            val result = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                catalog,
                Runnable {
                    catalog.createView("conc", "unrelated_view", "SELECT 2 AS y", "trino", listOf("y"), emptyMap())
                },
                Runnable {
                    catalog.setViewTag(
                        "conc",
                        "target_view",
                        DucklakeView.COMMENT_TAG_KEY,
                        "after unrelated",
                        precondition,
                    )
                },
            )

            assertThat(result.loserException).isNull()
            assertThat(result.loserAttemptCount).isEqualTo(2)

            val latest = catalog.currentSnapshotId
            val target = catalog.getView("conc", "target_view", latest)!!
            assertThat(target.sql).isEqualTo("SELECT 1 AS x")
            assertThat(target.comment).isEqualTo("after unrelated")
            assertThat(target.tags).containsEntry("trino.column_types", "\"integer\"")
            assertThat(catalog.getView("conc", "unrelated_view", latest)!!.sql).isEqualTo("SELECT 2 AS y")
        }

        @Test
        fun encryptedCatalogAllowsVersionedViewCasAndRefusesInsideReadSession() {
            val db = "enc_view_cas"
            server.createDatabase(db)
            val dataDir = Files.createTempDirectory("enc-view-cas-data")
            try {
                NativeDucklake(
                    server.getDuckDbAttachUri(db),
                    dataDir.toAbsolutePath(),
                    alias = "enc",
                    version = "1.0",
                    options = listOf("ENCRYPTED"),
                ).withConnection { }

                val config = DucklakeCatalogConfig().apply {
                    catalogDatabaseUrl = server.getJdbcUrl(db)
                    catalogDatabaseUser = server.getUser()
                    catalogDatabasePassword = server.getPassword()
                    dataPath = dataDir.toAbsolutePath().toString()
                    maxCatalogConnections = 3
                }
                JdbcDucklakeCatalog(config).use { enc ->
                    assertThat(enc.isEncrypted()).isTrue()
                    enc.createSchema("enc_views")
                    enc.createView(
                        "enc_views",
                        "v",
                        "SELECT 1 AS a",
                        "trino",
                        listOf("a"),
                        mapOf(DucklakeView.COMMENT_TAG_KEY to "enc1", "trino.column_types" to "\"integer\""),
                    )
                    val s0 = enc.currentSnapshotId
                    val v0 = enc.getView("enc_views", "v", s0)!!
                    val pre0 = ViewMetadataPrecondition.fromRead(v0, s0)

                    // Writes inside readSession remain refused.
                    assertThatThrownBy {
                        enc.readSession(
                            Supplier {
                                enc.setViewTag("enc_views", "v", DucklakeView.COMMENT_TAG_KEY, "blocked", pre0)
                            },
                        )
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)

                    // Single-tag CAS update succeeds on encrypted catalog.
                    enc.setViewTag("enc_views", "v", DucklakeView.COMMENT_TAG_KEY, "enc2", pre0)
                    val s1 = enc.currentSnapshotId
                    val v1 = enc.getView("enc_views", "v", s1)!!
                    assertThat(v1.sql).isEqualTo("SELECT 1 AS a")
                    assertThat(v1.comment).isEqualTo("enc2")
                    assertThat(v1.tags).containsEntry("trino.column_types", "\"integer\"")

                    // Stale precondition rejects on encrypted catalog too.
                    assertNonRetryableConflict {
                        enc.replaceViewMetadata("enc_views", "v", "SELECT 9", "trino", listOf("z"), emptyMap(), pre0)
                    }
                    assertThat(enc.currentSnapshotId).isEqualTo(s1)

                    // Fresh CAS replace succeeds on encrypted catalog.
                    enc.replaceViewMetadata(
                        "enc_views",
                        "v",
                        "SELECT 2 AS b",
                        "trino",
                        listOf("b"),
                        mapOf(DucklakeView.COMMENT_TAG_KEY to "enc3"),
                        ViewMetadataPrecondition.fromRead(v1, s1),
                    )
                    val v2 = enc.getView("enc_views", "v", enc.currentSnapshotId)!!
                    assertThat(v2.sql).isEqualTo("SELECT 2 AS b")
                    assertThat(v2.columnAliases).containsExactly("b")
                    assertThat(v2.comment).isEqualTo("enc3")
                }
            } finally {
                Files.walk(dataDir).use { walk ->
                    walk.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }

        @Test
        fun boundedTargetAlteredViewPagesAllowManyUnrelatedCommitsAndCatchAbsentTagClearMarker() {
            val pageSize = JdbcDucklakeViewChanges.DEFAULT_ALTERED_VIEW_CHANGE_PAGE_SIZE
            catalog.createView(
                "conc",
                "paged_ok",
                "SELECT 1 AS ok",
                "trino",
                listOf("ok"),
                mapOf("trino.column_types" to "\"integer\""),
            )
            catalog.createView(
                "conc",
                "paged_absent_marker",
                "SELECT 1 AS absent_target",
                "trino",
                listOf("absent_target"),
                mapOf("trino.column_types" to "\"integer\""),
            )
            catalog.createView(
                "conc",
                "unrelated_chatter",
                "SELECT 9 AS u",
                "trino",
                listOf("u"),
                emptyMap(),
            )
            val s0 = catalog.currentSnapshotId
            val okView = catalog.getView("conc", "paged_ok", s0)!!
            val absentView = catalog.getView("conc", "paged_absent_marker", s0)!!
            val okPre = ViewMetadataPrecondition.fromRead(okView, s0)
            val absentPre = ViewMetadataPrecondition.fromRead(absentView, s0)

            // Many real unrelated commits (> pageSize) plus a quoted table name containing the
            // target altered_view token to verify SQL pre-filter false positives do not conflict.
            catalog.createTable(
                "conc",
                "altered_view:${okView.viewId}",
                listOf(TableColumnSpec.leaf("id", "int32", true)),
                null,
                null,
            )
            repeat(pageSize + 12) { i ->
                val cur = catalog.currentSnapshotId
                val chatter = catalog.getView("conc", "unrelated_chatter", cur)!!
                catalog.setViewTag(
                    "conc",
                    "unrelated_chatter",
                    DucklakeView.COMMENT_TAG_KEY,
                    "u-$i",
                    ViewMetadataPrecondition.fromRead(chatter, cur),
                )
            }

            // Inject > pageSize prefix-colliding altered_view:<id>0 rows so keyset pagination
            // must span multiple SQL pages before reaching the tail of the window.
            appendSyntheticSnapshotChanges(
                isolated,
                List(pageSize + 10) { "altered_view:${okView.viewId}0,altered_view:${absentView.viewId}0" },
            )

            // Valid CAS succeeds across many unrelated commits and multi-page prefix collisions.
            catalog.setViewTag("conc", "paged_ok", DucklakeView.COMMENT_TAG_KEY, "after-many-unrelated", okPre)
            val okAfter = catalog.getView("conc", "paged_ok", catalog.currentSnapshotId)!!
            assertThat(okAfter.comment).isEqualTo("after-many-unrelated")
            assertThat(okAfter.sql).isEqualTo("SELECT 1 AS ok")
            assertThat(okAfter.tags).containsEntry("trino.column_types", "\"integer\"")

            // Writer B clears the ALREADY-ABSENT comment tag on paged_absent_marker (0 tag rows
            // written; only an altered_view:<id> marker recorded on page 2 after > pageSize prefix
            // collisions), followed by more unrelated commits.
            val beforeClear = catalog.currentSnapshotId
            catalog.setViewTag(
                "conc",
                "paged_absent_marker",
                DucklakeView.COMMENT_TAG_KEY,
                null,
                ViewMetadataPrecondition.fromRead(absentView, beforeClear),
            )
            repeat(5) { i ->
                val cur = catalog.currentSnapshotId
                val chatter = catalog.getView("conc", "unrelated_chatter", cur)!!
                catalog.setViewTag(
                    "conc",
                    "unrelated_chatter",
                    DucklakeView.COMMENT_TAG_KEY,
                    "post-clear-$i",
                    ViewMetadataPrecondition.fromRead(chatter, cur),
                )
            }
            val headAfterClear = catalog.currentSnapshotId

            // Stale reader A (from s0) must page to the page-2 altered_view marker and fail non-retryably.
            assertNonRetryableConflict {
                catalog.setViewTag("conc", "paged_absent_marker", DucklakeView.COMMENT_TAG_KEY, "stale-a", absentPre)
            }
            assertNonRetryableConflict {
                catalog.replaceViewMetadata(
                    "conc",
                    "paged_absent_marker",
                    "SELECT 0",
                    "trino",
                    emptyList(),
                    emptyMap(),
                    absentPre,
                )
            }
            assertThat(catalog.currentSnapshotId).isEqualTo(headAfterClear)
            assertThat(catalog.getView("conc", "paged_absent_marker", headAfterClear)!!.comment).isNull()
        }

        private fun appendSyntheticSnapshotChanges(
            iso: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog,
            entries: List<String>,
        ) {
            DriverManager.getConnection(iso.jdbcUrl, iso.user, iso.password).use { conn ->
                conn.autoCommit = false
                var committed = false
                try {
                    val head = readHeadSnapshot(conn)
                    insertSyntheticSnapshotBatch(conn, head, entries)
                    conn.commit()
                    committed = true
                } finally {
                    if (!committed) conn.rollback()
                }
            }
        }

        private fun readHeadSnapshot(conn: java.sql.Connection): LongArray =
            conn.createStatement().use { st ->
                st.executeQuery(
                    "SELECT snapshot_id, schema_version, next_catalog_id, next_file_id " +
                        "FROM ducklake_snapshot ORDER BY snapshot_id DESC LIMIT 1",
                ).use { rs ->
                    check(rs.next())
                    longArrayOf(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4))
                }
            }

        private fun insertSyntheticSnapshotBatch(
            conn: java.sql.Connection,
            head: LongArray,
            entries: List<String>,
        ) {
            var snapId = head[0]
            conn.prepareStatement(
                "INSERT INTO ducklake_snapshot (snapshot_id, snapshot_time, schema_version, " +
                    "next_catalog_id, next_file_id) VALUES (?, CURRENT_TIMESTAMP, ?, ?, ?)",
            ).use { insertSnap ->
                conn.prepareStatement(
                    "INSERT INTO ducklake_snapshot_changes (snapshot_id, changes_made) VALUES (?, ?)",
                ).use { insertChange ->
                    for (changesMade in entries) {
                        snapId += 1
                        insertSnap.setLong(1, snapId)
                        insertSnap.setLong(2, head[1])
                        insertSnap.setLong(3, head[2])
                        insertSnap.setLong(4, head[3])
                        insertSnap.addBatch()

                        insertChange.setLong(1, snapId)
                        insertChange.setString(2, changesMade)
                        insertChange.addBatch()
                    }
                    insertSnap.executeBatch()
                    insertChange.executeBatch()
                }
            }
        }
    }

    @Nested
    inner class MySqlCaseInsensitiveTagCollation {
        @Test
        fun updateAndClearPreserveCaseDistinctCommentKeyUnderUtf8mb4UnicodeCi() {
            Spec11MySqlFixture().use { f ->
                f.native("SELECT 1", version = "1.0")
                f.metadata(
                    "ALTER TABLE ducklake_tag MODIFY COLUMN `key` TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci",
                )
                assertThat(
                    f.rows(
                        "SELECT collation_name FROM information_schema.columns " +
                            "WHERE table_schema = database() AND table_name = 'ducklake_tag' AND column_name = 'key'",
                    ),
                ).containsExactly(listOf("utf8mb4_unicode_ci"))

                JdbcDucklakeCatalog(f.readerConfig().apply { enableFinal11Reads = false }).use { c ->
                    c.createSchema("ci_tags")
                    c.createView(
                        "ci_tags",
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
                    val v1 = c.getView("ci_tags", "v", s1)!!

                    c.setViewTag(
                        "ci_tags",
                        "v",
                        DucklakeView.COMMENT_TAG_KEY,
                        "lower-v2",
                        ViewMetadataPrecondition.fromRead(v1, s1),
                    )
                    val s2 = c.currentSnapshotId
                    val v2 = c.getView("ci_tags", "v", s2)!!
                    assertThat(v2.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            DucklakeView.COMMENT_TAG_KEY to "lower-v2",
                            "COMMENT" to "upper-keep",
                            "other" to "stay",
                        ),
                    )
                    assertThat(
                        f.rows(
                            "SELECT `key`, `value`, end_snapshot FROM ducklake_tag " +
                                "WHERE object_id = ${v1.viewId} AND end_snapshot IS NULL " +
                                "ORDER BY CAST(`key` AS BINARY)",
                        ),
                    ).containsExactly(
                        listOf("COMMENT", "upper-keep", null),
                        listOf("comment", "lower-v2", null),
                        listOf("other", "stay", null),
                    )

                    c.setViewTag(
                        "ci_tags",
                        "v",
                        DucklakeView.COMMENT_TAG_KEY,
                        null,
                        ViewMetadataPrecondition.fromRead(v2, s2),
                    )
                    val s3 = c.currentSnapshotId
                    val v3 = c.getView("ci_tags", "v", s3)!!
                    assertThat(v3.comment).isNull()
                    assertThat(v3.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            "COMMENT" to "upper-keep",
                            "other" to "stay",
                        ),
                    )
                    assertThat(
                        f.rows(
                            "SELECT `key`, `value`, end_snapshot FROM ducklake_tag " +
                                "WHERE object_id = ${v1.viewId} AND end_snapshot IS NULL " +
                                "ORDER BY CAST(`key` AS BINARY)",
                        ),
                    ).containsExactly(
                        listOf("COMMENT", "upper-keep", null),
                        listOf("other", "stay", null),
                    )
                    assertThat(c.getView("ci_tags", "v", s1)!!.tags)
                        .containsEntry(DucklakeView.COMMENT_TAG_KEY, "lower-v1")
                        .containsEntry("COMMENT", "upper-keep")
                    assertThat(c.getView("ci_tags", "v", s2)!!.tags)
                        .containsEntry(DucklakeView.COMMENT_TAG_KEY, "lower-v2")
                        .containsEntry("COMMENT", "upper-keep")
                }
            }
        }
    }

    companion object {
        private fun assertNonRetryableConflict(block: () -> Unit) {
            assertThatThrownBy(block)
                .isInstanceOf(LogicalConflictException::class.java)
                .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
        }
    }
}
