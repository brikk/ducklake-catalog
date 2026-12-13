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
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.ExecuteContext
import org.jooq.ExecuteListener
import org.jooq.Record
import org.jooq.RecordMapper
import org.jooq.ResultQuery
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.DefaultExecuteListenerProvider
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

/**
 * Verifies SQL-bounded paging, per-cell and cumulative resource limits, no-duplicated-view-SQL
 * tag loading, exact case/collation/snapshot semantics, consistent internal read views, typed
 * corruption/overflow errors, and cancellation across [JdbcDucklakeCatalog.listViews],
 * [JdbcDucklakeCatalog.getView], [JdbcDucklakeCatalog.getTableComment], and
 * [JdbcDucklakeCatalog.getColumnComments].
 */
internal class TestBoundedViewAndCommentReads {
    @Nested
    inner class Local : BackendContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })

    @Nested
    inner class NativeQuack : BackendContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })

    @Nested
    inner class JavaQuack : BackendContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })

    @Nested
    inner class Postgres : BackendContract({ LegacyWriteFixture.Postgres() })

    @Nested
    inner class MySql : BackendContract({ LegacyWriteFixture.MySql() })

    abstract class BackendContract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun roundtripPagingSqlShapeCaseAndSnapshotSemantics() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    val trace = MetadataSqlTrace.attach(c)
                    c.createSchema("BoundViews")
                    val schemaId = c.getSchema("boundviews", c.currentSnapshotId)!!.schemaId
                    val bigSql = "SELECT '" + "s".repeat(4_096) + "' AS payload"
                    val richTags = linkedMapOf(
                        DucklakeView.COMMENT_TAG_KEY to "lower comment",
                        "COMMENT" to "upper comment",
                        "Alpha" to "cap-alpha",
                        "alpha" to "low-alpha",
                        "a" to "plain-a",
                        "a " to "spaced-a",
                        "trino.owner" to "alice",
                    )
                    c.createView("BoundViews", "v_plain", "SELECT 1 AS id", "trino", listOf("id"), emptyMap())
                    c.createView("BoundViews", "v_Rich", bigSql, "trino", listOf("payload", "col \"2\""), richTags)
                    c.createView("BoundViews", "v_three", "SELECT 3", "trino", listOf("c3"), mapOf("k3" to "v3"))
                    c.createView("BoundViews", "v_four", "SELECT 4", "trino", emptyList(), mapOf("k4" to "v4"))
                    c.createView("BoundViews", "v_five", "SELECT 5", "trino", listOf("c5"), mapOf("k5" to "v5"))
                    val sCreated = c.currentSnapshotId

                    // Evolve v_Rich and drop v_five at later snapshots to verify time-travel semantics.
                    c.replaceViewMetadata(
                        "BoundViews",
                        "v_Rich",
                        "SELECT 2 AS updated",
                        "trino",
                        listOf("updated"),
                        mapOf(DucklakeView.COMMENT_TAG_KEY to "v2 comment"),
                    )
                    c.dropView("BoundViews", "v_five")
                    val sAfter = c.currentSnapshotId

                    // Create table with table comment + 5 column comments + case-distinct non-'comment' tags.
                    val cols = (1..5).map { idx -> TableColumnSpec.leaf("c$idx", "int32", true) }
                    c.createTable("BoundViews", "commented_t", cols, null, null)
                    val tableId = c.getTable("BoundViews", "commented_t", c.currentSnapshotId)!!.tableId
                    val colIds = c.getTableColumns(tableId, c.currentSnapshotId).associate { it.columnName to it.columnId }
                    c.setTableComment(tableId, "table comment v1")
                    for (idx in 1..5) {
                        c.setColumnComment(tableId, colIds.getValue("c$idx"), "col comment $idx")
                    }
                    val sCommentsV1 = c.currentSnapshotId
                    // Seed case-variant / trailing-space tags that must NOT match exact 'comment'.
                    f.metadata(
                        "INSERT INTO ducklake_tag VALUES " +
                            "($tableId, $sCommentsV1, NULL, 'COMMENT', 'wrong-upper'), " +
                            "($tableId, $sCommentsV1, NULL, 'comment ', 'wrong-space')",
                    )
                    val c1Id = colIds.getValue("c1")
                    f.metadata(
                        "INSERT INTO ducklake_column_tag VALUES " +
                            "($tableId, $c1Id, $sCommentsV1, NULL, 'COMMENT', 'wrong-col-upper'), " +
                            "($tableId, $c1Id, $sCommentsV1, NULL, 'comment ', 'wrong-col-space')",
                    )
                    c.setTableComment(tableId, "table comment v2")
                    c.setColumnComment(tableId, c1Id, null)
                    val sCommentsV2 = c.currentSnapshotId

                    // Force multi-page keyset traversal across views, view tags, and column comments.
                    c.viewReadLimits = ViewReadLimits(viewPageSize = 2, tagPageSize = 2, viewIdBatchSize = 2)
                    c.commentReadLimits = CommentReadLimits(pageSize = 2)

                    // 1. listViews at sCreated: all 5 views + all case/space-distinct tags, bounded SQL, no JOIN.
                    trace.clear()
                    val listedV1 = c.listViews(schemaId, sCreated)
                    val listSql = trace.snapshot()
                    assertThat(listedV1.map { it.viewName })
                        .containsExactly("v_plain", "v_Rich", "v_three", "v_four", "v_five")
                    val richV1 = listedV1.single { it.viewName == "v_Rich" }
                    assertThat(richV1.sql).isEqualTo(bigSql)
                    assertThat(richV1.columnAliases).containsExactly("payload", "col \"2\"")
                    assertThat(richV1.tags).containsExactlyInAnyOrderEntriesOf(richTags)
                    assertThat(listedV1.single { it.viewName == "v_plain" }.tags).isEmpty()
                    assertBoundedViewAndTagSql(listSql, expectedMinViewQueries = 3, expectedMinTagQueries = 4)

                    // 2. listViews at sAfter: dropped v_five excluded, updated v_Rich visible.
                    val listedV2 = c.listViews(schemaId, sAfter)
                    assertThat(listedV2.map { it.viewName }).containsExactly("v_plain", "v_Rich", "v_three", "v_four")
                    val richV2 = listedV2.single { it.viewName == "v_Rich" }
                    assertThat(richV2.sql).isEqualTo("SELECT 2 AS updated")
                    assertThat(richV2.tags).containsExactlyInAnyOrderEntriesOf(
                        mapOf(DucklakeView.COMMENT_TAG_KEY to "v2 comment"),
                    )

                    // 3. getView with ASCII case-folded lookup: single ducklake_view query (no JOIN), paged tags.
                    trace.clear()
                    val got = c.getView("BOUNDVIEWS", "V_RICH", sCreated)!!
                    val getViewSql = trace.snapshot()
                    assertThat(got).isEqualTo(richV1)
                    assertBoundedViewAndTagSql(getViewSql, expectedMinViewQueries = 1, expectedMinTagQueries = 4)
                    val viewQueries = getViewSql.filter { isTableSelect(it, "ducklake_view") }
                    assertThat(viewQueries).hasSize(1)
                    assertThat(c.getView("boundviews", "v_five", sAfter)).isNull()
                    assertThat(c.getView("missing_schema", "v_Rich", sCreated)).isNull()

                    // 4. getTableComment & getColumnComments: exact 'comment' key, time travel, bounded SQL.
                    trace.clear()
                    assertThat(c.getTableComment(tableId, sCommentsV1)).isEqualTo("table comment v1")
                    assertThat(c.getTableComment(tableId, sCommentsV2)).isEqualTo("table comment v2")
                    val tableCommentSql = trace.snapshot().filter { isTableSelect(it, "ducklake_tag") }
                    assertThat(tableCommentSql).hasSize(2)
                    assertBoundedCommentSql(tableCommentSql)

                    trace.clear()
                    val colCommentsV1 = c.getColumnComments(tableId, sCommentsV1)
                    val colCommentsSql = trace.snapshot().filter { isTableSelect(it, "ducklake_column_tag") }
                    assertThat(colCommentsV1).containsExactlyInAnyOrderEntriesOf(
                        (1..5).associate { idx -> colIds.getValue("c$idx") to "col comment $idx" },
                    )
                    assertThat(colCommentsSql.size).isGreaterThanOrEqualTo(3)
                    assertBoundedCommentSql(colCommentsSql)

                    val colCommentsV2 = c.getColumnComments(tableId, sCommentsV2)
                    assertThat(colCommentsV2).containsExactlyInAnyOrderEntriesOf(
                        (2..5).associate { idx -> colIds.getValue("c$idx") to "col comment $idx" },
                    )

                    // 5. Same calls also succeed inside an explicit readSession with default limits.
                    c.viewReadLimits = ViewReadLimits.DEFAULT
                    c.commentReadLimits = CommentReadLimits.DEFAULT
                    c.readSession(
                        Supplier {
                            assertThat(c.listViews(schemaId, sCreated)).isEqualTo(listedV1)
                            assertThat(c.getView("boundviews", "v_rich", sCreated)).isEqualTo(richV1)
                            assertThat(c.getTableComment(tableId, sCommentsV1)).isEqualTo("table comment v1")
                            assertThat(c.getColumnComments(tableId, sCommentsV1)).isEqualTo(colCommentsV1)
                        },
                    )
                }
            }
        }

        @Test
        fun cancellationBudgetsAndCorruptionFailClosedWithoutPartialResults() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    val trace = MetadataSqlTrace.attach(c)
                    c.createSchema("guards")
                    val schemaId = c.getSchema("guards", c.currentSnapshotId)!!.schemaId
                    c.createView("guards", "v1", "SELECT 1", "trino", listOf("a"), mapOf("k1" to "val1", "k2" to "val2"))
                    c.createView("guards", "v2", "SELECT 2", "trino", listOf("b"), mapOf("k3" to "val3"))
                    c.createView("guards", "v3", "SELECT 3", "trino", listOf("c"), mapOf("k4" to "val4"))
                    c.createTable(
                        "guards",
                        "t",
                        listOf(
                            TableColumnSpec.leaf("c1", "int32", true),
                            TableColumnSpec.leaf("c2", "int32", true),
                            TableColumnSpec.leaf("c3", "int32", true),
                        ),
                        null,
                        null,
                    )
                    val snap0 = c.currentSnapshotId
                    val tableId = c.getTable("guards", "t", snap0)!!.tableId
                    val cols = c.getTableColumns(tableId, snap0).associate { it.columnName to it.columnId }
                    c.setTableComment(tableId, "table-comment")
                    c.setColumnComment(tableId, cols.getValue("c1"), "col-1")
                    c.setColumnComment(tableId, cols.getValue("c2"), "col-2")
                    c.setColumnComment(tableId, cols.getValue("c3"), "col-3")
                    val snap = c.currentSnapshotId

                    // 1. Pre-cancelled control fails before issuing any SQL on all 4 APIs.
                    val calls = listOf<(JdbcDucklakeCatalog) -> Any?>(
                        { it.listViews(schemaId, snap) },
                        { it.getView("guards", "v1", snap) },
                        { it.getTableComment(tableId, snap) },
                        { it.getColumnComments(tableId, snap) },
                    )
                    for (call in calls) {
                        val control = DucklakeReadSessionControl(30)
                        assertThatThrownBy {
                            c.readSession(
                                control,
                                Supplier {
                                    assertThat(c.currentSnapshotId).isGreaterThanOrEqualTo(0)
                                    control.cancel()
                                    trace.clear()
                                    call(c)
                                },
                            )
                        }.isInstanceOf(CancellationException::class.java)
                        assertThat(trace.snapshot()).isEmpty()
                    }

                    // 2. Mid-paging cancellation stops before subsequent pages with CancellationException.
                    c.viewReadLimits = ViewReadLimits(viewPageSize = 1, tagPageSize = 1)
                    c.commentReadLimits = CommentReadLimits(pageSize = 1)
                    val viewCancelControl = DucklakeReadSessionControl(30)
                    val cancelArmed = AtomicBoolean(false)
                    MetadataSqlTrace.onNextMatchingQuery(c, "ducklake_view", cancelArmed) {
                        runCatching { viewCancelControl.cancel() }
                    }
                    assertThatThrownBy {
                        c.readSession(
                            viewCancelControl,
                            Supplier {
                                assertThat(c.currentSnapshotId).isGreaterThanOrEqualTo(0)
                                trace.clear()
                                cancelArmed.set(true)
                                c.listViews(schemaId, snap)
                            },
                        )
                    }.isInstanceOf(CancellationException::class.java)
                    assertThat(trace.snapshot().filter { isTableSelect(it, "ducklake_view") }).hasSize(1)

                    val commentCancelControl = DucklakeReadSessionControl(30)
                    val commentCancelArmed = AtomicBoolean(false)
                    MetadataSqlTrace.onNextMatchingQuery(c, "ducklake_column_tag", commentCancelArmed) {
                        runCatching { commentCancelControl.cancel() }
                    }
                    assertThatThrownBy {
                        c.readSession(
                            commentCancelControl,
                            Supplier {
                                assertThat(c.currentSnapshotId).isGreaterThanOrEqualTo(0)
                                trace.clear()
                                commentCancelArmed.set(true)
                                c.getColumnComments(tableId, snap)
                            },
                        )
                    }.isInstanceOf(CancellationException::class.java)
                    assertThat(trace.snapshot().filter { isTableSelect(it, "ducklake_column_tag") }).hasSize(1)

                    // 3. Exact boundary vs overflow for view count, tag count, comment count, and per-cell text.
                    c.viewReadLimits = ViewReadLimits(viewPageSize = 2, maxViews = 3)
                    assertThat(c.listViews(schemaId, snap)).hasSize(3)
                    c.viewReadLimits = ViewReadLimits(viewPageSize = 2, maxViews = 2)
                    assertThatThrownBy { c.listViews(schemaId, snap) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("view budget")

                    c.viewReadLimits = ViewReadLimits(tagPageSize = 2, maxViewTags = 4)
                    assertThat(c.listViews(schemaId, snap)).hasSize(3)
                    c.viewReadLimits = ViewReadLimits(tagPageSize = 2, maxViewTags = 3)
                    assertThatThrownBy { c.listViews(schemaId, snap) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("tag budget")

                    c.viewReadLimits = ViewReadLimits(maxViewSqlChars = 7)
                    assertThatThrownBy { c.getView("guards", "v1", snap) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("sql")

                    c.commentReadLimits = CommentReadLimits(pageSize = 2, maxColumnComments = 3)
                    assertThat(c.getColumnComments(tableId, snap)).hasSize(3)
                    c.commentReadLimits = CommentReadLimits(pageSize = 2, maxColumnComments = 2)
                    assertThatThrownBy { c.getColumnComments(tableId, snap) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("row budget")

                    c.commentReadLimits = CommentReadLimits(maxCommentChars = 5)
                    assertThat(c.getColumnComments(tableId, snap)).hasSize(3)
                    assertThatThrownBy { c.getTableComment(tableId, snap) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("text budget")
                    c.commentReadLimits = CommentReadLimits(maxCommentChars = 4)
                    assertThatThrownBy { c.getColumnComments(tableId, snap) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("text budget")

                    // 4. Distinct oversized tag keys sharing a prefix fail with text budget (not duplicate corruption).
                    c.viewReadLimits = ViewReadLimits.DEFAULT
                    c.createView(
                        "guards",
                        "v_prefix",
                        "SELECT 1",
                        "trino",
                        emptyList(),
                        mapOf("shared_prefix_1" to "a", "shared_prefix_2" to "b"),
                    )
                    val sPrefix = c.currentSnapshotId
                    c.viewReadLimits = ViewReadLimits(maxTagKeyChars = 8)
                    assertThatThrownBy { c.getView("guards", "v_prefix", sPrefix) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("tag.key")

                    // 5. Duplicate active rows fail closed with DucklakeCatalogCorruptionException (even across pages).
                    c.viewReadLimits = ViewReadLimits(viewPageSize = 1, tagPageSize = 1)
                    c.commentReadLimits = CommentReadLimits(pageSize = 1)
                    val v1 = c.getView("guards", "v1", sPrefix)!!
                    f.metadata(
                        "INSERT INTO ducklake_tag VALUES (${v1.viewId}, $sPrefix, NULL, 'k1', 'dup-val')",
                    )
                    assertThatThrownBy { c.getView("guards", "v1", sPrefix) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("duplicate")
                    assertThatThrownBy { c.listViews(schemaId, sPrefix) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("duplicate")

                    f.metadata("INSERT INTO ducklake_tag VALUES ($tableId, $sPrefix, NULL, 'comment', 'dup-table')")
                    assertThatThrownBy { c.getTableComment(tableId, sPrefix) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("multiple active table comment")

                    f.metadata(
                        "INSERT INTO ducklake_column_tag VALUES " +
                            "($tableId, ${cols.getValue("c2")}, $sPrefix, NULL, 'comment', 'dup-col')",
                    )
                    assertThatThrownBy { c.getColumnComments(tableId, sPrefix) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("duplicate")
                }
            }
        }
    }

    @Test
    fun defaultLimitsEnforceAggregateOverflowAndExactBoundariesOnLocalDuckDb(@TempDir directory: Path) {
        val db = directory.resolve("bounded-default-limits.db")
        NativeDucklake("ducklake:$db", directory.resolve("data"), version = "1.0").withConnection { }
        val url = "jdbc:duckdb:$db"
        JdbcDucklakeCatalog(DucklakeCatalogConfig().apply { catalogDatabaseUrl = url }).use { catalog ->
            val trace = MetadataSqlTrace.attach(catalog)
            catalog.createSchema("view_text_ok")
            catalog.createSchema("view_text_over")
            catalog.createSchema("view_count_over")
            catalog.createSchema("view_tags_over")
            catalog.createSchema("view_many_tags_big_sql")
            val snap = catalog.currentSnapshotId
            val okSchemaId = catalog.getSchema("view_text_ok", snap)!!.schemaId
            val overTextSchemaId = catalog.getSchema("view_text_over", snap)!!.schemaId
            val overCountSchemaId = catalog.getSchema("view_count_over", snap)!!.schemaId
            val overTagsSchemaId = catalog.getSchema("view_tags_over", snap)!!.schemaId
            val bigSqlSchemaId = catalog.getSchema("view_many_tags_big_sql", snap)!!.schemaId

            // 1. View SQL: 16 views * 1,000,000 chars (< 16,777,216) succeeds; 17th view overflows cumulative budget.
            exec(
                url,
                "INSERT INTO ducklake_view (view_id, view_uuid, begin_snapshot, end_snapshot, schema_id, view_name, dialect, sql, column_aliases) " +
                    "SELECT 1000 + i, '00000000-0000-0000-0001-' || lpad(i::VARCHAR, 12, '0'), $snap, NULL, $okSchemaId, 'v' || i, 'trino', repeat('a', 1000000), '' " +
                    "FROM range(1, 17) t(i)",
            )
            exec(
                url,
                "INSERT INTO ducklake_view (view_id, view_uuid, begin_snapshot, end_snapshot, schema_id, view_name, dialect, sql, column_aliases) " +
                    "SELECT 2000 + i, '00000000-0000-0000-0002-' || lpad(i::VARCHAR, 12, '0'), $snap, NULL, $overTextSchemaId, 'v' || i, 'trino', repeat('b', 1000000), '' " +
                    "FROM range(1, 18) t(i)",
            )
            trace.clear()
            val okViews = catalog.listViews(okSchemaId, snap)
            assertThat(okViews).hasSize(16)
            assertThat(okViews.first().sql).hasSize(1_000_000)
            assertBoundedViewAndTagSql(trace.snapshot(), expectedMinViewQueries = 1, expectedMinTagQueries = 1)

            assertThatThrownBy { catalog.listViews(overTextSchemaId, snap) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")

            // 2. Single view with 500 KiB SQL + 120 tags: succeeds with ONE ducklake_view query (no SQL duplication).
            exec(
                url,
                "INSERT INTO ducklake_view (view_id, view_uuid, begin_snapshot, end_snapshot, schema_id, view_name, dialect, sql, column_aliases) " +
                    "VALUES (3001, '00000000-0000-0000-0003-000000000001', $snap, NULL, $bigSqlSchemaId, 'big_tagged', 'trino', repeat('q', 500000), '')",
            )
            exec(
                url,
                "INSERT INTO ducklake_tag (object_id, begin_snapshot, end_snapshot, key, value) " +
                    "SELECT 3001, $snap, NULL, 'tag_' || lpad(i::VARCHAR, 3, '0'), 'val_' || i FROM range(1, 121) t(i)",
            )
            trace.clear()
            val bigTagged = catalog.getView("view_many_tags_big_sql", "big_tagged", snap)!!
            val bigSqlStatements = trace.snapshot()
            assertThat(bigTagged.sql).hasSize(500_000)
            assertThat(bigTagged.tags).hasSize(120)
            assertThat(bigSqlStatements.filter { isTableSelect(it, "ducklake_view") }).hasSize(1)
            assertThat(bigSqlStatements.filter { isTableSelect(it, "ducklake_tag") }).hasSize(2)
            assertBoundedViewAndTagSql(bigSqlStatements, expectedMinViewQueries = 1, expectedMinTagQueries = 2)

            // 3. View tags cumulative text overflow with valid per-cell values (65 * 260,000 > 16,777,216).
            exec(
                url,
                "INSERT INTO ducklake_view (view_id, view_uuid, begin_snapshot, end_snapshot, schema_id, view_name, dialect, sql, column_aliases) " +
                    "VALUES (4001, '00000000-0000-0000-0004-000000000001', $snap, NULL, $overTagsSchemaId, 'tag_heavy', 'trino', 'SELECT 1', '')",
            )
            exec(
                url,
                "INSERT INTO ducklake_tag (object_id, begin_snapshot, end_snapshot, key, value) " +
                    "SELECT 4001, $snap, NULL, 'k_' || lpad(i::VARCHAR, 3, '0'), repeat('t', 260000) FROM range(1, 66) t(i)",
            )
            assertThatThrownBy { catalog.getView("view_tags_over", "tag_heavy", snap) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")

            // 4. Default MAX_VIEWS (16,384) overflow: 16,385 views fails closed.
            exec(
                url,
                "INSERT INTO ducklake_view (view_id, view_uuid, begin_snapshot, end_snapshot, schema_id, view_name, dialect, sql, column_aliases) " +
                    "SELECT 100000 + i, '00000000-0000-0000-0005-' || lpad(i::VARCHAR, 12, '0'), $snap, NULL, $overCountSchemaId, 'v' || i, 'trino', 'SELECT 1', '' " +
                    "FROM range(1, 16386) t(i)",
            )
            assertThatThrownBy { catalog.listViews(overCountSchemaId, snap) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("view budget")

            // 5. Table comment exact default boundary (65,536 chars OK; 65,537 chars fails closed).
            exec(
                url,
                "INSERT INTO ducklake_tag (object_id, begin_snapshot, end_snapshot, key, value) VALUES " +
                    "(9001, $snap, NULL, 'comment', repeat('c', 65536)), " +
                    "(9002, $snap, NULL, 'comment', repeat('c', 65537))",
            )
            assertThat(catalog.getTableComment(9001L, snap)).hasSize(65_536)
            assertThatThrownBy { catalog.getTableComment(9002L, snap) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text budget")

            // 6. Column comments exact default 16 MiB boundary (256 * 65,536 == 16,777,216) vs +1 char overflow.
            exec(
                url,
                "INSERT INTO ducklake_column_tag (table_id, column_id, begin_snapshot, end_snapshot, key, value) " +
                    "SELECT 9101, i, $snap, NULL, 'comment', repeat('x', 65536) FROM range(1, 257) t(i)",
            )
            val exactComments = catalog.getColumnComments(9101L, snap)
            assertThat(exactComments).hasSize(256)
            assertThat(exactComments[256L]).hasSize(65_536)

            exec(
                url,
                "INSERT INTO ducklake_column_tag (table_id, column_id, begin_snapshot, end_snapshot, key, value) " +
                    "VALUES (9101, 257, $snap, NULL, 'comment', 'overflow')",
            )
            assertThatThrownBy { catalog.getColumnComments(9101L, snap) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")

            // 7. Column comments default row budget (65,536) overflow: 65,537 rows fails closed.
            exec(
                url,
                "INSERT INTO ducklake_column_tag (table_id, column_id, begin_snapshot, end_snapshot, key, value) " +
                    "SELECT 9102, i, $snap, NULL, 'comment', 'c' FROM range(1, 65538) t(i)",
            )
            assertThatThrownBy { catalog.getColumnComments(9102L, snap) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("row budget")
        }
    }

    @Test
    fun internalMultipleQueriesUseConsistentRepeatableReadViewOnPostgres() {
        LegacyWriteFixture.Postgres().use { f ->
            f.seed()
            f.reader().use { c ->
                c.createSchema("consistent")
                val schemaId = c.getSchema("consistent", c.currentSnapshotId)!!.schemaId
                c.createView(
                    "consistent",
                    "v",
                    "SELECT 1",
                    "trino",
                    listOf("a"),
                    mapOf("k" to "before-commit"),
                )
                val snap = c.currentSnapshotId
                val viewId = c.getView("consistent", "v", snap)!!.viewId

                // Mutate ducklake_tag on a separate connection right after Phase 1 reads ducklake_view
                // and before Phase 2 reads ducklake_tag. Because listViews pins a REPEATABLE READ
                // readSession internally, Phase 2 must still observe the consistent pre-mutation value.
                val armed = AtomicBoolean(true)
                MetadataSqlTrace.onNextMatchingQuery(c, "ducklake_view", armed) {
                    f.metadata("UPDATE ducklake_tag SET value = 'mutated-between-phases' WHERE object_id = $viewId")
                }

                val consistentViews = c.listViews(schemaId, snap)
                assertThat(consistentViews).hasSize(1)
                assertThat(consistentViews.single().tags).containsExactlyInAnyOrderEntriesOf(
                    mapOf("k" to "before-commit"),
                )
                // A subsequent fresh read observes the committed update.
                assertThat(c.getView("consistent", "v", snap)!!.tags).containsExactlyInAnyOrderEntriesOf(
                    mapOf("k" to "mutated-between-phases"),
                )
            }
        }
    }

    @Test
    fun strictSpec11ReaderStillRequiresCallerOwnedReadSession() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER); CREATE VIEW lake.v AS SELECT i FROM lake.t")
            f.reader().use { c ->
                val snap = c.readSession(Supplier { c.currentSnapshotId })
                val schemaId = c.readSession(Supplier { c.getSchema("main", snap)!!.schemaId })
                val tableId = c.readSession(Supplier { c.getTable("main", "t", snap)!!.tableId })

                assertThatThrownBy { c.listViews(schemaId, snap) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSession")
                assertThatThrownBy { c.getView("main", "v", snap) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSession")
                assertThatThrownBy { c.getTableComment(tableId, snap) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSession")
                assertThatThrownBy { c.getColumnComments(tableId, snap) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("readSession")

                c.readSession(
                    Supplier {
                        assertThat(c.listViews(schemaId, snap).map { it.viewName }).containsExactly("v")
                        assertThat(c.getView("main", "v", snap)!!.viewName).isEqualTo("v")
                        assertThat(c.getTableComment(tableId, snap)).isNull()
                        assertThat(c.getColumnComments(tableId, snap)).isEmpty()
                    },
                )
            }
        }
    }

    @Test
    fun mysqlLongSharedPrefixTagsPageWithoutSkipsPastMaxSortLength() {
        Spec11MySqlFixture().use { f ->
            f.native("SELECT 1", version = "1.0")
            val sortLength = f.rows("SELECT @@max_sort_length").single().single()!!.toInt()
            // Build 25 distinct keys whose shared prefix strictly exceeds MySQL's max_sort_length.
            val sharedPrefix = "p".repeat(maxOf(sortLength + 512, 2_048))
            val expectedTags = LinkedHashMap<String, String>()
            for (i in 25 downTo 1) {
                expectedTags[sharedPrefix + "_%02d".format(Locale.ROOT, i)] = "val_$i"
            }

            val config = f.readerConfig().apply { enableFinal11Reads = false }
            JdbcDucklakeCatalog(config).use { c ->
                c.createSchema("long_prefix")
                val schemaId = c.getSchema("long_prefix", c.currentSnapshotId)!!.schemaId
                c.createView("long_prefix", "v", "SELECT 1", "trino", listOf("a"), expectedTags)
                val snap = c.currentSnapshotId

                c.viewReadLimits = ViewReadLimits(tagPageSize = 2)
                assertThat(c.getView("long_prefix", "v", snap)!!.tags)
                    .containsExactlyInAnyOrderEntriesOf(expectedTags)
                assertThat(c.listViews(schemaId, snap).single().tags)
                    .containsExactlyInAnyOrderEntriesOf(expectedTags)

                c.viewReadLimits = ViewReadLimits(tagPageSize = 1)
                assertThat(c.getView("long_prefix", "v", snap)!!.tags)
                    .containsExactlyInAnyOrderEntriesOf(expectedTags)
            }
        }
    }

    @Test
    fun mysqlLossyResultCharsetDecodesBoundedUtf8BytesLosslesslyAcrossPages() {
        Spec11MySqlFixture().use { f ->
            f.native("SELECT 1", version = "1.0")
            val utf8Config = f.readerConfig().apply { enableFinal11Reads = false }
            val sep = if ('?' in utf8Config.catalogDatabaseUrl!!) "&" else "?"
            val win1252Url =
                utf8Config.catalogDatabaseUrl +
                    "${sep}characterEncoding=windows-1252&characterSetResults=latin1&connectionCollation=latin1_swedish_ci"
            DriverManager.getConnection(
                win1252Url,
                utf8Config.catalogDatabaseUser,
                utf8Config.catalogDatabasePassword,
            ).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT @@character_set_results, convert(unhex('e99baa') using utf8mb4)").use { rs ->
                        check(rs.next())
                        assertThat(rs.getString(1)).isEqualTo("latin1")
                        // Proves text results over this connection genuinely mangle non-Latin1 Unicode to '?'.
                        assertThat(rs.getString(2)).isEqualTo("?")
                    }
                }
            }
            val lossyConfig = f.readerConfig().apply {
                catalogDatabaseUrl = win1252Url
                enableFinal11Reads = false
            }

            val unicodeTags = mapOf(
                "?" to "question-keep",
                "雪" to "snow-❄️",
                "雪_2" to "snow-😀",
                "α" to "alpha-α",
                "β" to "beta-β",
                "😀" to "smile-😀",
            )
            val unicodeSql = "SELECT '雪-❄️-😀' AS u"
            val schemaId: Long
            val tableId: Long
            val colId: Long
            val snap: Long
            JdbcDucklakeCatalog(utf8Config).use { utf8 ->
                utf8.createSchema("lossy_read")
                schemaId = utf8.getSchema("lossy_read", utf8.currentSnapshotId)!!.schemaId
                utf8.createView("lossy_read", "v_uni", unicodeSql, "trino", listOf("雪_col"), unicodeTags)
                utf8.createTable(
                    "lossy_read",
                    "t_uni",
                    listOf(TableColumnSpec.leaf("c1", "int32", true)),
                    null,
                    null,
                )
                tableId = utf8.getTable("lossy_read", "t_uni", utf8.currentSnapshotId)!!.tableId
                colId = utf8.getTableColumns(tableId, utf8.currentSnapshotId).single().columnId
                utf8.setTableComment(tableId, "table-雪-❄️")
                utf8.setColumnComment(tableId, colId, "col-雪-😀")
                snap = utf8.currentSnapshotId
            }

            JdbcDucklakeCatalog(lossyConfig).use { lossy ->
                lossy.viewReadLimits = ViewReadLimits(viewPageSize = 1, tagPageSize = 2)
                lossy.commentReadLimits = CommentReadLimits(pageSize = 1)
                val got = lossy.getView("lossy_read", "v_uni", snap)!!
                assertThat(got.sql).isEqualTo(unicodeSql)
                assertThat(got.columnAliases).containsExactly("雪_col")
                assertThat(got.tags).containsExactlyInAnyOrderEntriesOf(unicodeTags)
                assertThat(lossy.listViews(schemaId, snap)).containsExactly(got)
                assertThat(lossy.getTableComment(tableId, snap)).isEqualTo("table-雪-❄️")
                assertThat(lossy.getColumnComments(tableId, snap)).containsExactlyEntriesOf(mapOf(colId to "col-雪-😀"))
            }

            assertThatThrownBy { CatalogTagKeys.decodeStrictUtf8("test", byteArrayOf(0xFF.toByte(), 0xFE.toByte())) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("malformed UTF-8")
        }
    }

    @Test
    fun nonAdvancingOrOutOfOrderBackendPagesFailClosedWithCorruption() {
        val ctx = DSL.using(SQLDialect.MYSQL)
        var tagCalls = 0
        val regressingTagMetadata = object : MetadataQuery by DirectMetadataQuery() {
            override fun <T> fetch(dsl: DSLContext, query: ResultQuery<*>, mapper: RecordMapper<in Record, T>): List<T> {
                val sql = dsl.renderInlined(query).lowercase(Locale.ENGLISH)
                if (sql.contains("ducklake_view")) {
                    val rec = ctx.newRecord(*query.fields())
                    rec.fromArray(
                        1L,
                        java.util.UUID(0L, 1L),
                        0L,
                        "v".toByteArray(),
                        "trino".toByteArray(),
                        "SELECT 1".toByteArray(),
                        "".toByteArray(),
                        1L,
                        null,
                    )
                    return listOf(mapper.map(rec)!!)
                }
                tagCalls++
                val fields = query.fields()
                fun tagRec(key: String): T {
                    val rec = ctx.newRecord(*fields)
                    rec.fromArray(1L, key.toByteArray(), "v".toByteArray())
                    return mapper.map(rec)!!
                }
                // Pick two keys in ascending sha256 order for page 1, then repeat the first key on page 2.
                val sorted = listOf("alpha", "beta").sortedBy { CatalogTagKeys.sha256Hex(it.toByteArray()) }
                return if (tagCalls == 1) {
                    listOf(tagRec(sorted[0]), tagRec(sorted[1]))
                } else {
                    listOf(tagRec(sorted[0]))
                }
            }
        }
        val reads = JdbcDucklakeViewReads(ctx, regressingTagMetadata, ViewReadLimits(tagPageSize = 1))
        assertThatThrownBy { reads.getView(0L, "main", "v", 1L) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("cursor did not advance")
    }

    @Test
    fun writePathsEnforcePerCellLimitsBeforeCreatingSnapshots(@TempDir directory: Path) {
        val db = directory.resolve("write-limits.db")
        NativeDucklake("ducklake:$db", directory.resolve("data"), version = "1.0").withConnection { }
        JdbcDucklakeCatalog(DucklakeCatalogConfig().apply { catalogDatabaseUrl = "jdbc:duckdb:$db" }).use { c ->
            c.createSchema("wl")
            c.createView("wl", "base", "SELECT 1", "trino", listOf("a"), mapOf("k" to "v"))
            c.createTable("wl", "t", listOf(TableColumnSpec.leaf("c1", "int32", true)), null, null)
            val snapBefore = c.currentSnapshotId
            val baseView = c.getView("wl", "base", snapBefore)!!
            val pre = ViewMetadataPrecondition.fromRead(baseView, snapBefore)
            val tableId = c.getTable("wl", "t", snapBefore)!!.tableId
            val colId = c.getTableColumns(tableId, snapBefore).single().columnId

            val tooLongName = "n".repeat(ViewReadLimits.DEFAULT_MAX_VIEW_NAME_CHARS + 1)
            val tooLongDialect = "d".repeat(ViewReadLimits.DEFAULT_MAX_DIALECT_CHARS + 1)
            val tooLongSql = "s".repeat(ViewReadLimits.DEFAULT_MAX_VIEW_SQL_CHARS + 1)
            val tooLongAliases = listOf("a".repeat(ViewReadLimits.DEFAULT_MAX_COLUMN_ALIASES_CHARS))
            val tooLongTagKey = "k".repeat(ViewReadLimits.DEFAULT_MAX_TAG_KEY_CHARS + 1)
            val tooLongTagVal = "v".repeat(ViewReadLimits.DEFAULT_MAX_TAG_VALUE_CHARS + 1)
            val tooLongComment = "c".repeat(CommentReadLimits.DEFAULT_MAX_COMMENT_CHARS + 1)

            val rejectedWrites: List<() -> Unit> = listOf(
                { c.createView("wl", tooLongName, "SELECT 1", "trino", emptyList(), emptyMap()) },
                { c.createView("wl", "v", "SELECT 1", tooLongDialect, emptyList(), emptyMap()) },
                { c.createView("wl", "v", tooLongSql, "trino", emptyList(), emptyMap()) },
                { c.createView("wl", "v", "SELECT 1", "trino", tooLongAliases, emptyMap()) },
                { c.createView("wl", "v", "SELECT 1", "trino", emptyList(), mapOf(tooLongTagKey to "v")) },
                { c.createView("wl", "v", "SELECT 1", "trino", emptyList(), mapOf("k" to tooLongTagVal)) },
                { c.renameView("wl", "base", "wl", tooLongName) },
                { c.replaceViewMetadata("wl", "base", tooLongSql, "trino", emptyList(), emptyMap()) },
                { c.replaceViewMetadata("wl", "base", "SELECT 1", tooLongDialect, emptyList(), emptyMap(), pre) },
                { c.replaceViewMetadata("wl", "base", "SELECT 1", "trino", tooLongAliases, emptyMap(), pre) },
                { c.replaceViewMetadata("wl", "base", "SELECT 1", "trino", emptyList(), mapOf("k" to tooLongTagVal), pre) },
                { c.setViewTag("wl", "base", tooLongTagKey, "v", pre) },
                { c.setViewTag("wl", "base", "k", tooLongTagVal, pre) },
                { c.setTableComment(tableId, tooLongComment) },
                { c.setColumnComment(tableId, colId, tooLongComment) },
            )
            for (write in rejectedWrites) {
                assertThatThrownBy { write() }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("character limit")
            }
            assertThat(c.currentSnapshotId).isEqualTo(snapBefore)

            // Exact maximum per-cell values are accepted and read back losslessly.
            val exactSql = "s".repeat(ViewReadLimits.DEFAULT_MAX_VIEW_SQL_CHARS)
            val exactTagKey = "k".repeat(ViewReadLimits.DEFAULT_MAX_TAG_KEY_CHARS)
            val exactTagVal = "v".repeat(ViewReadLimits.DEFAULT_MAX_TAG_VALUE_CHARS)
            val exactComment = "c".repeat(CommentReadLimits.DEFAULT_MAX_COMMENT_CHARS)
            c.createView("wl", "exact", exactSql, "trino", listOf("a"), mapOf(exactTagKey to exactTagVal))
            c.setTableComment(tableId, exactComment)
            c.setColumnComment(tableId, colId, exactComment)
            val snapAfter = c.currentSnapshotId
            val exactRead = c.getView("wl", "exact", snapAfter)!!
            assertThat(exactRead.sql).isEqualTo(exactSql)
            assertThat(exactRead.tags).containsExactlyEntriesOf(mapOf(exactTagKey to exactTagVal))
            assertThat(c.getTableComment(tableId, snapAfter)).isEqualTo(exactComment)
            assertThat(c.getColumnComments(tableId, snapAfter)).containsExactlyEntriesOf(mapOf(colId to exactComment))
        }
    }

    companion object {
        private val BOUNDED_SQL_LIMIT = Regex("""\b(limit|fetch next)\b""", RegexOption.IGNORE_CASE)

        private fun isTableSelect(sql: String, tableName: String): Boolean {
            val lower = sql.lowercase(Locale.ENGLISH)
            val trimmed = lower.trimStart()
            val isMutation = trimmed.startsWith("insert") || trimmed.startsWith("update") || trimmed.startsWith("delete")
            return !isMutation && lower.contains(tableName) && !lower.contains("information_schema")
        }

        private fun assertBoundedViewAndTagSql(
            statements: List<String>,
            expectedMinViewQueries: Int,
            expectedMinTagQueries: Int,
        ) {
            val viewQueries = statements.filter { isTableSelect(it, "ducklake_view") }
            val tagQueries = statements.filter { isTableSelect(it, "ducklake_tag") }
            assertThat(viewQueries.size).isGreaterThanOrEqualTo(expectedMinViewQueries)
            assertThat(tagQueries.size).isGreaterThanOrEqualTo(expectedMinTagQueries)
            for (sql in viewQueries) {
                val lower = sql.lowercase(Locale.ENGLISH)
                assertThat(lower)
                    .`as`("view query must not join ducklake_tag (avoids duplicating view SQL per tag): %s", sql)
                    .doesNotContain("ducklake_tag")
                    .contains("substring(")
                assertThat(BOUNDED_SQL_LIMIT.containsMatchIn(sql))
                    .`as`("view query must enforce SQL LIMIT: %s", sql)
                    .isTrue()
            }
            for (sql in tagQueries) {
                val lower = sql.lowercase(Locale.ENGLISH)
                assertThat(lower)
                    .`as`("tag query must not join ducklake_view: %s", sql)
                    .doesNotContain("ducklake_view")
                    .contains("substring(")
                assertThat(BOUNDED_SQL_LIMIT.containsMatchIn(sql))
                    .`as`("tag query must enforce SQL LIMIT: %s", sql)
                    .isTrue()
            }
        }

        private fun assertBoundedCommentSql(statements: List<String>) {
            assertThat(statements).isNotEmpty()
            for (sql in statements) {
                val lower = sql.lowercase(Locale.ENGLISH)
                assertThat(lower)
                    .`as`("comment query must cap text via SQL substring: %s", sql)
                    .contains("substring(")
                assertThat(BOUNDED_SQL_LIMIT.containsMatchIn(sql))
                    .`as`("comment query must enforce SQL LIMIT: %s", sql)
                    .isTrue()
            }
        }

        private fun exec(url: String, sql: String) {
            DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { st -> st.execute(sql) }
            }
        }
    }
}

private class MetadataSqlTrace {
    private val statements = CopyOnWriteArrayList<String>()

    fun clear() = statements.clear()

    fun snapshot(): List<String> = statements.toList()

    companion object {
        private val jooqConfigField =
            JdbcDucklakeCatalog::class.java.getDeclaredField("jooqConfiguration").apply { isAccessible = true }
        private val pooledDslField =
            JdbcDucklakeCatalog::class.java.getDeclaredField("pooledDsl").apply { isAccessible = true }

        fun attach(catalog: JdbcDucklakeCatalog): MetadataSqlTrace {
            val trace = MetadataSqlTrace()
            val provider = DefaultExecuteListenerProvider(
                object : ExecuteListener {
                    override fun executeStart(ctx: ExecuteContext) {
                        ctx.sql()?.let { trace.statements.add(it) }
                    }
                },
            )
            appendProvider(jooqConfigField.get(catalog) as Configuration, provider)
            appendProvider((pooledDslField.get(catalog) as DSLContext).configuration(), provider)
            return trace
        }

        fun onNextMatchingQuery(
            catalog: JdbcDucklakeCatalog,
            tableToken: String,
            armed: AtomicBoolean,
            action: () -> Unit,
        ) {
            val provider = DefaultExecuteListenerProvider(
                object : ExecuteListener {
                    override fun fetchEnd(ctx: ExecuteContext) {
                        val sql = ctx.sql()?.lowercase(Locale.ENGLISH) ?: return
                        if (sql.contains(tableToken) && armed.compareAndSet(true, false)) {
                            action()
                        }
                    }
                },
            )
            appendProvider(jooqConfigField.get(catalog) as Configuration, provider)
            appendProvider((pooledDslField.get(catalog) as DSLContext).configuration(), provider)
        }

        private fun appendProvider(config: Configuration, provider: DefaultExecuteListenerProvider) {
            val existing = config.executeListenerProviders()
            config.set(*existing, provider)
        }
    }
}
