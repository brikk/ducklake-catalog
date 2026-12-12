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
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.jooq.tools.jdbc.MockConnection
import org.jooq.tools.jdbc.MockDataProvider
import org.jooq.tools.jdbc.MockResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager
import java.util.Locale

/**
 * Focused regressions for:
 *  - MySQL `latin1_general_ci` charset/collation tag-key matching (`café` vs `CAFÉ`),
 *  - zero-padded and uppercase `ALTERED_VIEW` conflict detection under Turkish collation
 *    (`utf8mb4_turkish_ci` and `tr-TR` JVM locale) for both `setViewTag` and `replaceViewMetadata`,
 *  - SQL-bounded keyset paging (`LIMIT`) for both precondition scans and `runConflictMatrix`
 *    retries across more than 2 pages.
 */
internal class TestViewMetadataCompareAndSetCollationAndPaging {
    @Test
    fun retryConflictMatrixAndSnapshotChangePagingEnforceSqlLimitsAndEarlyStop() {
        val pageSize = JdbcDucklakeCatalog.CONFLICT_CHANGE_PAGE_SIZE
        val queries = mutableListOf<String>()
        val allRows = (1L..140L).associateWith { "inserted_into_table:99" }

        MockConnection(snapshotChangesProvider(allRows, pageSize, queries)).use { conn ->
            val ctx = DSL.using(conn, SQLDialect.POSTGRES)
            JdbcDucklakeCatalog.runConflictMatrix(ctx, listOf(WriteChange.AlteredView(10L)), 0L, 140L, pageSize)
        }

        assertThat(queries).hasSize(3)
        for (sql in queries) {
            assertThat(sql).contains("ducklake_snapshot_changes")
            assertThat(sql).contains("order by")
            assertThat(sql).contains("fetch next ? rows only")
            assertThat(sql).doesNotContain("lower(")
            assertThat(sql).doesNotContain(" like ")
        }

        // Conflict on page 2 with uppercase + zero-padded spelling must throw after 2 pages (no page 3 fetch).
        val conflictQueries = mutableListOf<String>()
        val conflictRows = allRows.toMutableMap().apply { put(pageSize + 5L, "ALTERED_VIEW:00010") }
        MockConnection(snapshotChangesProvider(conflictRows, pageSize, conflictQueries)).use { conn ->
            val ctx = DSL.using(conn, SQLDialect.POSTGRES)
            assertThatThrownBy {
                JdbcDucklakeCatalog.runConflictMatrix(ctx, listOf(WriteChange.AlteredView(10L)), 0L, 140L, pageSize)
            }.isInstanceOf(LogicalConflictException::class.java)
                .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
        }
        assertThat(conflictQueries).hasSize(2)
    }

    @Nested
    inner class MySqlLatin1AndTurkishCollation {
        @Test
        fun updateAndClearCafePreserveCafeUppercaseUnderLatin1GeneralCi() {
            Spec11MySqlFixture().use { f ->
                f.native("SELECT 1", version = "1.0")
                f.metadata(
                    "ALTER TABLE ducklake_tag MODIFY COLUMN `key` TEXT CHARACTER SET latin1 COLLATE latin1_general_ci",
                )
                assertThat(
                    f.rows(
                        "SELECT character_set_name, collation_name FROM information_schema.columns " +
                            "WHERE table_schema = database() AND table_name = 'ducklake_tag' AND column_name = 'key'",
                    ),
                ).containsExactly(listOf("latin1", "latin1_general_ci"))

                JdbcDucklakeCatalog(f.readerConfig().apply { enableFinal11Reads = false }).use { c ->
                    c.createSchema("latin1_tags")
                    c.createView(
                        "latin1_tags",
                        "v",
                        "SELECT 1 AS a",
                        "trino",
                        listOf("a"),
                        mapOf(
                            "café" to "lower-v1",
                            "CAFÉ" to "upper-keep",
                            "other" to "stay",
                        ),
                    )
                    val s1 = c.currentSnapshotId
                    val v1 = c.getView("latin1_tags", "v", s1)!!

                    // Updating 'café' must end-snapshot the latin1 'café' row without touching 'CAFÉ'.
                    c.setViewTag("latin1_tags", "v", "café", "lower-v2", ViewMetadataPrecondition.fromRead(v1, s1))
                    val s2 = c.currentSnapshotId
                    val v2 = c.getView("latin1_tags", "v", s2)!!
                    assertThat(v2.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            "café" to "lower-v2",
                            "CAFÉ" to "upper-keep",
                            "other" to "stay",
                        ),
                    )
                    assertThat(
                        f.rows(
                            "SELECT `key`, `value`, end_snapshot FROM ducklake_tag " +
                                "WHERE object_id = ${v1.viewId} AND end_snapshot IS NULL " +
                                "ORDER BY CAST(CONVERT(`key` USING utf8mb4) AS BINARY)",
                        ),
                    ).containsExactly(
                        listOf("CAFÉ", "upper-keep", null),
                        listOf("café", "lower-v2", null),
                        listOf("other", "stay", null),
                    )
                    assertThat(
                        f.rows(
                            "SELECT `key`, `value`, end_snapshot FROM ducklake_tag " +
                                "WHERE object_id = ${v1.viewId} AND end_snapshot = $s2",
                        ),
                    ).containsExactly(listOf("café", "lower-v1", s2.toString()))

                    // Clearing 'café' must end-snapshot ONLY 'café' while preserving 'CAFÉ'.
                    c.setViewTag("latin1_tags", "v", "café", null, ViewMetadataPrecondition.fromRead(v2, s2))
                    val s3 = c.currentSnapshotId
                    val v3 = c.getView("latin1_tags", "v", s3)!!
                    assertThat(v3.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(
                            "CAFÉ" to "upper-keep",
                            "other" to "stay",
                        ),
                    )
                    assertThat(
                        f.rows(
                            "SELECT `key`, `value`, end_snapshot FROM ducklake_tag " +
                                "WHERE object_id = ${v1.viewId} AND end_snapshot IS NULL " +
                                "ORDER BY CAST(CONVERT(`key` USING utf8mb4) AS BINARY)",
                        ),
                    ).containsExactly(
                        listOf("CAFÉ", "upper-keep", null),
                        listOf("other", "stay", null),
                    )
                    assertThat(c.getView("latin1_tags", "v", s1)!!.tags)
                        .containsEntry("café", "lower-v1")
                        .containsEntry("CAFÉ", "upper-keep")
                    assertThat(c.getView("latin1_tags", "v", s2)!!.tags)
                        .containsEntry("café", "lower-v2")
                        .containsEntry("CAFÉ", "upper-keep")
                }
            }
        }

        @Test
        fun zeroPaddedAndUppercaseTurkishAlteredViewMarkersConflictForBothApis() {
            Spec11MySqlFixture().use { f ->
                f.native("SELECT 1", version = "1.0")
                f.metadata(
                    "ALTER TABLE ducklake_snapshot_changes MODIFY COLUMN changes_made " +
                        "TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_turkish_ci",
                )
                assertThat(
                    f.rows(
                        "SELECT collation_name FROM information_schema.columns " +
                            "WHERE table_schema = database() AND table_name = 'ducklake_snapshot_changes' " +
                            "AND column_name = 'changes_made'",
                    ),
                ).containsExactly(listOf("utf8mb4_turkish_ci"))

                JdbcDucklakeCatalog(f.readerConfig().apply { enableFinal11Reads = false }).use { c ->
                    c.createSchema("tr_markers")
                    c.createView("tr_markers", "v_pad", "SELECT 1 AS a", "trino", listOf("a"), emptyMap())
                    c.createView("tr_markers", "v_upper", "SELECT 2 AS b", "trino", listOf("b"), emptyMap())
                    val s0 = c.currentSnapshotId
                    val vPad = c.getView("tr_markers", "v_pad", s0)!!
                    val vUpper = c.getView("tr_markers", "v_upper", s0)!!
                    val prePad = ViewMetadataPrecondition.fromRead(vPad, s0)
                    val preUpper = ViewMetadataPrecondition.fromRead(vUpper, s0)

                    val head = f.rows(
                        "SELECT snapshot_id, schema_version, next_catalog_id, next_file_id " +
                            "FROM ducklake_snapshot ORDER BY snapshot_id DESC LIMIT 1",
                    ).single()
                    val s1 = head[0]!!.toLong() + 1
                    val s2 = s1 + 1
                    f.metadata(
                        "INSERT INTO ducklake_snapshot (snapshot_id, snapshot_time, schema_version, " +
                            "next_catalog_id, next_file_id) VALUES " +
                            "($s1, CURRENT_TIMESTAMP, ${head[1]}, ${head[2]}, ${head[3]}), " +
                            "($s2, CURRENT_TIMESTAMP, ${head[1]}, ${head[2]}, ${head[3]}); " +
                            "INSERT INTO ducklake_snapshot_changes (snapshot_id, changes_made) VALUES " +
                            "($s1, 'altered_view:000${vPad.viewId}'), " +
                            "($s2, 'ALTERED_VIEW:000${vUpper.viewId}');",
                    )

                    val previousLocale = Locale.getDefault()
                    Locale.setDefault(Locale.forLanguageTag("tr-TR"))
                    try {
                        assertNonRetryableConflict {
                            c.setViewTag("tr_markers", "v_pad", DucklakeView.COMMENT_TAG_KEY, "stale-pad", prePad)
                        }
                        assertNonRetryableConflict {
                            c.replaceViewMetadata("tr_markers", "v_pad", "SELECT 9", "trino", listOf("z"), emptyMap(), prePad)
                        }
                        assertNonRetryableConflict {
                            c.setViewTag("tr_markers", "v_upper", DucklakeView.COMMENT_TAG_KEY, "stale-tr", preUpper)
                        }
                        assertNonRetryableConflict {
                            c.replaceViewMetadata(
                                "tr_markers",
                                "v_upper",
                                "SELECT 9",
                                "trino",
                                listOf("z"),
                                emptyMap(),
                                preUpper,
                            )
                        }
                    } finally {
                        Locale.setDefault(previousLocale)
                    }
                    assertThat(c.currentSnapshotId).isEqualTo(s2)
                }
            }
        }

        @Test
        fun existingQuestionMarkTagSurvivesClearAndUpdateOfSnowKeyOverWindows1252Connection() {
            Spec11MySqlFixture().use { f ->
                f.native("SELECT 1", version = "1.0")
                val utf8Config = f.readerConfig().apply { enableFinal11Reads = false }
                val baseUrl = utf8Config.catalogDatabaseUrl!!
                val win1252Url = baseUrl + (if ('?' in baseUrl) "&" else "?") + "characterEncoding=windows-1252"

                // Prove the driver hazard: a plain text parameter '雪' turns into '?' over windows-1252.
                DriverManager.getConnection(win1252Url, utf8Config.catalogDatabaseUser, utf8Config.catalogDatabasePassword)
                    .use { conn ->
                        conn.createStatement().use { st ->
                            st.executeQuery("SELECT @@character_set_client").use { rs ->
                                check(rs.next())
                                assertThat(rs.getString(1)).isEqualTo("latin1")
                            }
                        }
                        conn.prepareStatement("SELECT ? = '?'").use { ps ->
                            ps.setString(1, "雪")
                            ps.executeQuery().use { rs ->
                                check(rs.next())
                                assertThat(rs.getInt(1)).isEqualTo(1)
                            }
                        }
                    }

                val win1252Config = f.readerConfig().apply {
                    catalogDatabaseUrl = win1252Url
                    enableFinal11Reads = false
                }
                JdbcDucklakeCatalog(utf8Config).use { utf8 ->
                    utf8.createSchema("win1252_tags")
                    utf8.createView(
                        "win1252_tags",
                        "v",
                        "SELECT 1 AS a",
                        "trino",
                        listOf("a"),
                        mapOf("?" to "keep-question", "other" to "stay"),
                    )
                    val s0 = utf8.currentSnapshotId
                    val v0 = utf8.getView("win1252_tags", "v", s0)!!

                    JdbcDucklakeCatalog(win1252Config).use { lossy ->
                        // 1. Clearing absent '雪' over windows-1252 must NOT delete existing '?' tag.
                        lossy.setViewTag("win1252_tags", "v", "雪", null, ViewMetadataPrecondition.fromRead(v0, s0))
                        val s1 = utf8.currentSnapshotId
                        val v1 = utf8.getView("win1252_tags", "v", s1)!!
                        assertThat(v1.tags).containsExactlyInAnyOrderEntriesOf(
                            mapOf("?" to "keep-question", "other" to "stay"),
                        )

                        // 2. Inserting '雪' over windows-1252 preserves original UTF-8 key & value without touching '?'.
                        lossy.setViewTag("win1252_tags", "v", "雪", "snow-❄️", ViewMetadataPrecondition.fromRead(v1, s1))
                        val s2 = utf8.currentSnapshotId
                        val v2 = utf8.getView("win1252_tags", "v", s2)!!
                        assertThat(v2.tags).containsExactlyInAnyOrderEntriesOf(
                            mapOf("?" to "keep-question", "other" to "stay", "雪" to "snow-❄️"),
                        )

                        // 3. Clearing '雪' over windows-1252 end-snapshots ONLY '雪'; '?' survives and time travel works.
                        lossy.setViewTag("win1252_tags", "v", "雪", null, ViewMetadataPrecondition.fromRead(v2, s2))
                        val s3 = utf8.currentSnapshotId
                        assertThat(utf8.getView("win1252_tags", "v", s3)!!.tags).containsExactlyInAnyOrderEntriesOf(
                            mapOf("?" to "keep-question", "other" to "stay"),
                        )
                        assertThat(utf8.getView("win1252_tags", "v", s2)!!.tags).containsEntry("雪", "snow-❄️")
                    }

                    // 4. Normal UTF-8 Unicode round-trip (insert, update, clear), including supplementary pair.
                    val s3 = utf8.currentSnapshotId
                    val v3 = utf8.getView("win1252_tags", "v", s3)!!
                    utf8.setViewTag("win1252_tags", "v", "雪", "雪-😀", ViewMetadataPrecondition.fromRead(v3, s3))
                    val s4 = utf8.currentSnapshotId
                    val v4 = utf8.getView("win1252_tags", "v", s4)!!
                    assertThat(v4.tags).containsEntry("雪", "雪-😀").containsEntry("?", "keep-question")
                    utf8.setViewTag("win1252_tags", "v", "雪", "雪-v2", ViewMetadataPrecondition.fromRead(v4, s4))
                    val s5 = utf8.currentSnapshotId
                    assertThat(utf8.getView("win1252_tags", "v", s5)!!.tags)
                        .containsEntry("雪", "雪-v2")
                        .containsEntry("?", "keep-question")

                    // 4b. Unpaired UTF-16 surrogates must reject before any snapshot/mutation; '?' survives.
                    val preS5 = ViewMetadataPrecondition.fromRead(utf8.getView("win1252_tags", "v", s5)!!, s5)
                    for (bad in listOf("\uD800", "\uDC00", "a\uD800b")) {
                        assertThatThrownBy { utf8.setViewTag("win1252_tags", "v", bad, null, preS5) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("UTF-16")
                        assertThatThrownBy { utf8.setViewTag("win1252_tags", "v", "comment", bad, preS5) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("UTF-16")
                    }
                    assertThatThrownBy {
                        utf8.replaceViewMetadata(
                            "win1252_tags", "v", "SELECT 1", "trino", listOf("a"), mapOf("\uD800" to "x"), preS5,
                        )
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("UTF-16")
                    assertThat(utf8.currentSnapshotId).isEqualTo(s5)
                    assertThat(utf8.getView("win1252_tags", "v", s5)!!.tags)
                        .containsEntry("?", "keep-question")
                        .containsEntry("雪", "雪-v2")

                    // 5. Lossy column storage (latin1 column cannot hold '雪') rejects before mutation.
                    utf8.setViewTag(
                        "win1252_tags",
                        "v",
                        "雪",
                        null,
                        ViewMetadataPrecondition.fromRead(utf8.getView("win1252_tags", "v", s5)!!, s5),
                    )
                    f.metadata("DELETE FROM ducklake_tag WHERE object_id = ${v0.viewId} AND end_snapshot IS NOT NULL")
                    f.metadata(
                        "ALTER TABLE ducklake_tag MODIFY COLUMN `key` TEXT CHARACTER SET latin1 COLLATE latin1_general_ci",
                    )
                    val s6 = utf8.currentSnapshotId
                    val v6 = utf8.getView("win1252_tags", "v", s6)!!
                    assertThatThrownBy {
                        utf8.setViewTag("win1252_tags", "v", "雪", "lossy", ViewMetadataPrecondition.fromRead(v6, s6))
                    }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("latin1")
                    assertThat(utf8.currentSnapshotId).isEqualTo(s6)
                    assertThat(utf8.getView("win1252_tags", "v", s6)!!.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf("?" to "keep-question", "other" to "stay"),
                    )
                }
            }
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    inner class PostgresMultiPageParkedRetry {
        private lateinit var server: TestingDucklakePostgreSqlCatalogServer
        private lateinit var isolated: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog
        private lateinit var catalog: JdbcDucklakeCatalog

        @BeforeAll
        fun setUp() {
            server = TestingDucklakePostgreSqlCatalogServer()
            isolated = JdbcDucklakeCatalogTestDataGenerator.generateIsolatedCatalog(server, "view-cas-paged-retry")
            catalog = JdbcDucklakeCatalog(isolated.config(5))
            catalog.createSchema("retry_paged")
        }

        @AfterAll
        fun tearDown() {
            if (::catalog.isInitialized) catalog.close()
            if (::server.isInitialized) server.close()
        }

        @Test
        fun parkedCasRetrySucceedsAcrossMoreThanTwoPagesOfUnrelatedCommits() {
            val pageSize = JdbcDucklakeCatalog.CONFLICT_CHANGE_PAGE_SIZE
            catalog.createView(
                "retry_paged",
                "target_ok",
                "SELECT 1 AS a",
                "trino",
                listOf("a"),
                mapOf("trino.column_types" to "\"integer\""),
            )
            val s0 = catalog.currentSnapshotId
            val v0 = catalog.getView("retry_paged", "target_ok", s0)!!
            val pre0 = ViewMetadataPrecondition.fromRead(v0, s0)

            val result = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                catalog,
                Runnable {
                    // > 2 full SQL pages (3 pages total) committed while loser is parked.
                    appendSnapshots(isolated, List(pageSize * 2 + 10) { "inserted_into_table:999" })
                },
                Runnable {
                    catalog.setViewTag("retry_paged", "target_ok", DucklakeView.COMMENT_TAG_KEY, "after-3-pages", pre0)
                },
            )

            assertThat(result.loserException).isNull()
            assertThat(result.loserAttemptCount).isEqualTo(2)
            val landed = catalog.getView("retry_paged", "target_ok", catalog.currentSnapshotId)!!
            assertThat(landed.comment).isEqualTo("after-3-pages")
            assertThat(landed.sql).isEqualTo("SELECT 1 AS a")
            assertThat(landed.tags).containsEntry("trino.column_types", "\"integer\"")
        }

        @Test
        fun parkedCasRetryDetectsPageThreeZeroPaddedMarkerForBothApis() {
            val pageSize = JdbcDucklakeCatalog.CONFLICT_CHANGE_PAGE_SIZE
            catalog.createView("retry_paged", "target_tag_p3", "SELECT 1 AS a", "trino", listOf("a"), emptyMap())
            val sTag = catalog.currentSnapshotId
            val vTag = catalog.getView("retry_paged", "target_tag_p3", sTag)!!
            val preTag = ViewMetadataPrecondition.fromRead(vTag, sTag)

            val tagResult = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                catalog,
                Runnable {
                    val changes = List(pageSize * 2 + 5) { "inserted_into_table:999" } +
                        listOf("ALTERED_VIEW:000${vTag.viewId}") +
                        List(4) { "inserted_into_table:999" }
                    appendSnapshots(isolated, changes)
                },
                Runnable {
                    catalog.setViewTag("retry_paged", "target_tag_p3", DucklakeView.COMMENT_TAG_KEY, "loser", preTag)
                },
            )
            assertThat(tagResult.loserException).isInstanceOf(LogicalConflictException::class.java)
            assertThat((tagResult.loserException as TransactionConflictException).retryable()).isFalse()
            assertThat(tagResult.loserAttemptCount).isEqualTo(2)
            assertThat(catalog.getView("retry_paged", "target_tag_p3", catalog.currentSnapshotId)!!.comment).isNull()

            catalog.createView("retry_paged", "target_rep_p3", "SELECT 1 AS a", "trino", listOf("a"), emptyMap())
            val sRep = catalog.currentSnapshotId
            val vRep = catalog.getView("retry_paged", "target_rep_p3", sRep)!!
            val preRep = ViewMetadataPrecondition.fromRead(vRep, sRep)

            val replaceResult = ConcurrentWriterHarness.runWinnerWhileLoserParked(
                catalog,
                Runnable {
                    val changes = List(pageSize * 2 + 5) { "inserted_into_table:999" } +
                        listOf("altered_view:000${vRep.viewId}") +
                        List(4) { "inserted_into_table:999" }
                    appendSnapshots(isolated, changes)
                },
                Runnable {
                    catalog.replaceViewMetadata(
                        "retry_paged",
                        "target_rep_p3",
                        "SELECT 2 AS b",
                        "trino",
                        listOf("b"),
                        emptyMap(),
                        preRep,
                    )
                },
            )
            assertThat(replaceResult.loserException).isInstanceOf(LogicalConflictException::class.java)
            assertThat((replaceResult.loserException as TransactionConflictException).retryable()).isFalse()
            assertThat(replaceResult.loserAttemptCount).isEqualTo(2)
            assertThat(catalog.getView("retry_paged", "target_rep_p3", catalog.currentSnapshotId)!!.sql)
                .isEqualTo("SELECT 1 AS a")
        }

        @Test
        fun unpairedSurrogateTagKeyOrValueRejectsBeforeMutationAndPreservesQuestionMarkTag() {
            catalog.createView(
                "retry_paged",
                "surrogate_guard",
                "SELECT 1 AS a",
                "trino",
                listOf("a"),
                mapOf("?" to "keep-q", "other" to "stay"),
            )
            val s0 = catalog.currentSnapshotId
            val v0 = catalog.getView("retry_paged", "surrogate_guard", s0)!!
            val pre0 = ViewMetadataPrecondition.fromRead(v0, s0)

            assertThatThrownBy { catalog.setViewTag("retry_paged", "surrogate_guard", "\uD800", null, pre0) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("UTF-16")
            assertThatThrownBy { catalog.setViewTag("retry_paged", "surrogate_guard", "\uDC00", "v", pre0) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("UTF-16")
            assertThatThrownBy { catalog.setViewTag("retry_paged", "surrogate_guard", "comment", "\uD800", pre0) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("UTF-16")
            assertThat(catalog.currentSnapshotId).isEqualTo(s0)
            assertThat(catalog.getView("retry_paged", "surrogate_guard", s0)!!.tags)
                .containsExactlyInAnyOrderEntriesOf(mapOf("?" to "keep-q", "other" to "stay"))

            // Valid supplementary-plane Unicode (paired surrogate) still works cleanly.
            catalog.setViewTag("retry_paged", "surrogate_guard", "雪", "ok-😀", pre0)
            val s1 = catalog.currentSnapshotId
            assertThat(catalog.getView("retry_paged", "surrogate_guard", s1)!!.tags)
                .containsExactlyInAnyOrderEntriesOf(mapOf("?" to "keep-q", "other" to "stay", "雪" to "ok-😀"))
        }

        private fun appendSnapshots(
            iso: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog,
            entries: List<String>,
        ) {
            DriverManager.getConnection(iso.jdbcUrl, iso.user, iso.password).use { conn ->
                conn.autoCommit = false
                var committed = false
                try {
                    val head = conn.createStatement().use { st ->
                        st.executeQuery(
                            "SELECT snapshot_id, schema_version, next_catalog_id, next_file_id " +
                                "FROM ducklake_snapshot ORDER BY snapshot_id DESC LIMIT 1",
                        ).use { rs ->
                            check(rs.next())
                            longArrayOf(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4))
                        }
                    }
                    insertBatch(conn, head, entries)
                    conn.commit()
                    committed = true
                } finally {
                    if (!committed) conn.rollback()
                }
            }
        }

        private fun insertBatch(conn: java.sql.Connection, head: LongArray, entries: List<String>) {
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

    companion object {
        private fun snapshotChangesProvider(
            rowsBySnapshot: Map<Long, String>,
            expectedPageSize: Int,
            capturedSql: MutableList<String>,
        ): MockDataProvider = MockDataProvider { ctx ->
            val sql = ctx.sql().lowercase(Locale.ROOT)
            capturedSql.add(sql)
            val bindings = ctx.bindings()
            val afterId = (bindings[0] as Number).toLong()
            val toId = (bindings[1] as Number).toLong()
            val limit = (bindings[2] as Number).toInt()
            assertThat(limit).isEqualTo(expectedPageSize)

            val snapField = DSL.field("snapshot_id", SQLDataType.BIGINT)
            val changesField = DSL.field("changes_made", SQLDataType.VARCHAR)
            val result = DSL.using(SQLDialect.POSTGRES).newResult(snapField, changesField)
            rowsBySnapshot.entries
                .asSequence()
                .filter { (id, _) -> id > afterId && id <= toId }
                .sortedBy { it.key }
                .take(limit)
                .forEach { (id, changes) ->
                    result.add(
                        DSL.using(SQLDialect.POSTGRES).newRecord(snapField, changesField).apply {
                            set(snapField, id)
                            set(changesField, changes)
                        },
                    )
                }
            arrayOf(MockResult(result.size, result))
        }

        private fun assertNonRetryableConflict(block: () -> Unit) {
            assertThatThrownBy(block)
                .isInstanceOf(LogicalConflictException::class.java)
                .satisfies({ e -> assertThat((e as TransactionConflictException).retryable()).isFalse() })
        }
    }
}
