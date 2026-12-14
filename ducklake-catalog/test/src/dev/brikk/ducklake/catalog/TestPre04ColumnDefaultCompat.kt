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
import org.jooq.exception.DataAccessException
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.Locale
import java.util.function.Supplier
import java.util.zip.GZIPInputStream

/**
 * Regression coverage for admitted pre-0.4 catalogs (real upstream `v03.db.gz`, where
 * `ducklake_column` has `default_value` but not `default_value_type` or `default_value_dialect`)
 * alongside fail-closed layout guards for maintained 0.4+/1.0/1.1 catalogs.
 */
internal class TestPre04ColumnDefaultCompat {
    @Test
    fun realV03FixtureReadsVersionHistoryAndColumnsAndRefusesSpec11PlanningApi() {
        val dir = tempDir("v03-pristine-")
        try {
            val db = unpackV03Fixture(dir.resolve("v03.db"))
            // Precondition: authentic upstream 0.3 catalog has default_value but lacks 0.4+ type/dialect columns.
            assertThat(duckDbColumns(db)).contains("default_value")
                .doesNotContain("default_value_type", "default_value_dialect")

            val config = DucklakeCatalogConfig().apply {
                catalogDatabaseUrl = "jdbc:duckdb:$db"
                enableFinal11Reads = false
            }
            JdbcDucklakeCatalog(config).use { c ->
                assertThat(c.getSpecVersion()).isEqualTo("0.3")
                val head = c.currentSnapshotId
                val table = c.getTable("main", "test", head)!!
                val expected = c.getAllColumnsWithParentage(table.tableId, head)
                assertThat(expected).hasSize(1)
                val col = expected.single()
                assertThat(col.columnName).isEqualTo("i")
                assertThat(col.columnType).isEqualTo("int32")
                assertThat(col.initialDefault).isNull()
                assertThat(col.defaultValue).isNull()
                assertThat(col.defaultValueType).isNull()
                assertThat(col.defaultValueDialect).isNull()
                assertThat(col.currentDefault())
                    .isEqualTo(DucklakeColumnDefault(DucklakeColumnDefaultKind.NONE, null, null, null))

                // Outside readSession: JDBC column reads and version history agree.
                assertThat(c.getTableColumns(table.tableId, head)).containsExactly(col)
                val unpinnedVersions = drainColumnVersions { c.listColumnVersionsPage(table.tableId, 0, head, it, 1) }
                assertThat(unpinnedVersions).containsExactly(col)

                // Inside readSession: cached session layout keeps JDBC history/column reads coherent,
                // while Spec11 planning API continues refusing 0.3.
                c.readSession(Supplier {
                    assertThat(c.getTableColumns(table.tableId, head)).containsExactly(col)
                    assertThat(c.getAllColumnsWithParentage(table.tableId, head)).containsExactly(col)
                    assertThat(drainColumnVersions { c.listColumnVersionsPage(table.tableId, 0, head, it, 1) })
                        .containsExactly(col)
                    val planning = c.readPlanningMetadata()
                    assertThatThrownBy { planning.listColumnVersionsPage(table.tableId, 0, head, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("final-1.1")
                    assertThatThrownBy { planning.getColumnsPage(table.tableId, head, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("final-1.1")
                })
            }

            // Opt-in final-1.1 reader refuses 0.3 for both JDBC and planning version history.
            val spec11Config = DucklakeCatalogConfig().apply {
                catalogDatabaseUrl = "jdbc:duckdb:$db"
                enableFinal11Reads = true
            }
            JdbcDucklakeCatalog(spec11Config).use { c ->
                c.readSession(Supplier {
                    assertThatThrownBy { c.listColumnVersionsPage(1L, 0, 1L, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("0.3")
                    assertThatThrownBy { c.readPlanningMetadata().listColumnVersionsPage(1L, 0, 1L, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("0.3")
                })
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun realV03FixturePreservesLiteralDefaultValueSentinelQuotesAndTextBudgets() {
        val dir = tempDir("v03-literals-")
        try {
            val db = unpackV03Fixture(dir.resolve("v03-literals.db"))
            // Populate pre-0.4 default_value literals directly on the authentic 0.3 schema (no type/dialect columns).
            DriverManager.getConnection("jdbc:duckdb:$db").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("UPDATE ducklake_column SET default_value='42', initial_default='42' WHERE column_id=1")
                    st.execute(
                        "INSERT INTO ducklake_column(column_id,begin_snapshot,end_snapshot,table_id,column_order," +
                            "column_name,column_type,initial_default,default_value,nulls_allowed,parent_column) VALUES " +
                            "(2,1,NULL,1,2,'sentinel','int32',NULL,'NULL',true,NULL)," +
                            "(3,1,NULL,1,3,'quoted','varchar','hi ''there''','hi ''there''',true,NULL)," +
                            "(4,1,NULL,1,4,'lower_null','varchar','null','null',true,NULL)," +
                            "(5,1,NULL,1,5,'empty','varchar','','',true,NULL)",
                    )
                }
            }
            val config = DucklakeCatalogConfig().apply {
                catalogDatabaseUrl = "jdbc:duckdb:$db"
                enableFinal11Reads = false
            }
            JdbcDucklakeCatalog(config).use { c ->
                c.readSession(Supplier {
                    val versions = drainColumnVersions { c.listColumnVersionsPage(1L, 0, 1L, it, 1) }
                    val all = c.getAllColumnsWithParentage(1L, 1L)
                    assertThat(versions).containsExactlyElementsOf(all.sortedBy { it.columnId })
                    assertThat(c.getTableColumns(1L, 1L)).containsExactlyElementsOf(all)

                    val byName = versions.associateBy { it.columnName }
                    assertPre04Default(byName.getValue("i"), "42", "42", DucklakeColumnDefaultKind.LITERAL)
                    assertPre04Default(byName.getValue("sentinel"), null, "NULL", DucklakeColumnDefaultKind.NONE)
                    assertPre04Default(byName.getValue("quoted"), "hi 'there'", "hi 'there'", DucklakeColumnDefaultKind.LITERAL)
                    assertPre04Default(byName.getValue("lower_null"), "null", "null", DucklakeColumnDefaultKind.LITERAL)
                    assertPre04Default(byName.getValue("empty"), "", "", DucklakeColumnDefaultKind.LITERAL)
                })
            }

            // SQL text budget still bounds pre-0.4 default_value on listColumnVersionsPage.
            val wide = "w".repeat(8000)
            DriverManager.getConnection("jdbc:duckdb:$db").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("UPDATE ducklake_column SET default_value='$wide' WHERE column_name='quoted'")
                }
            }
            JdbcDucklakeCatalog(config).use { c ->
                c.readSession(Supplier {
                    assertThatThrownBy { c.listColumnVersionsPage(1L, 0, 1L, null, 1024) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("text")
                    val quoted = drainColumnVersions { c.listColumnVersionsPage(1L, 0, 1L, it, 1) }
                        .single { it.columnName == "quoted" }
                    assertThat(quoted.defaultValue).isEqualTo(wide)
                    assertThat(quoted.currentDefault().literalValue()).isEqualTo(wide)
                })
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun pre04PostgresLayoutProbesPgAttributeWithoutPoisoningReadSessionAndStillRequiresDefaultValue() {
        LegacyWriteFixture.Postgres().use { f ->
            f.native("CREATE TABLE lake.t(a INTEGER DEFAULT 42, b INTEGER)")
            f.metadata("ALTER TABLE ducklake_column DROP COLUMN default_value_type")
            f.metadata("ALTER TABLE ducklake_column DROP COLUMN default_value_dialect")
            f.metadata("UPDATE ducklake_metadata SET value='0.3' WHERE key='version' AND scope IS NULL")

            f.reader().use { c ->
                c.readSession(Supplier {
                    val head = c.currentSnapshotId
                    val tableId = c.getTable("main", "t", head)!!.tableId
                    val versions = drainColumnVersions { c.listColumnVersionsPage(tableId, 0, head, it, 1) }
                    val all = c.getAllColumnsWithParentage(tableId, head)
                    assertThat(versions).containsExactlyElementsOf(all.sortedBy { it.columnId })
                    assertThat(c.getTableColumns(tableId, head)).containsExactlyElementsOf(all)
                    val byName = versions.associateBy { it.columnName }
                    assertPre04Default(byName.getValue("a"), "42", "42", DucklakeColumnDefaultKind.LITERAL)
                    assertPre04Default(byName.getValue("b"), null, "NULL", DucklakeColumnDefaultKind.NONE)
                    // Read-only PostgreSQL transaction must remain unaborted after the bounded probe.
                    assertThat(c.getSnapshot(head)).isNotNull()
                })
            }

            // Dropping default_value itself must still fail loudly even on 0.3.
            f.metadata("ALTER TABLE ducklake_column DROP COLUMN default_value")
            f.reader().use { c ->
                val head = c.currentSnapshotId
                val tableId = c.getTable("main", "t", head)!!.tableId
                assertThatThrownBy { c.listColumnVersionsPage(tableId, 0, head, null, 1) }
                    .isInstanceOf(DataAccessException::class.java)
                assertThatThrownBy { c.getTableColumns(tableId, head) }
                    .isInstanceOf(DataAccessException::class.java)
            }
        }
    }

    @Test
    fun maintained04And10LayoutsStillRequirePhysicalDefaultColumnsOnDuckDbAndPostgres() {
        for (version in listOf("0.4", "1.0")) {
            for (dropped in listOf("default_value_type", "default_value_dialect")) {
                LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
                    f.native("CREATE TABLE lake.t(a INTEGER DEFAULT 42)")
                    f.metadata("UPDATE ducklake_metadata SET value='$version' WHERE key='version' AND scope IS NULL")
                    f.metadata("ALTER TABLE ducklake_column DROP COLUMN $dropped")
                    f.reader().use { c ->
                        val head = c.currentSnapshotId
                        val tableId = c.getTable("main", "t", head)!!.tableId
                        assertThatThrownBy { c.listColumnVersionsPage(tableId, 0, head, null, 1) }
                            .isInstanceOf(DataAccessException::class.java)
                        assertThatThrownBy { c.getTableColumns(tableId, head) }
                            .isInstanceOf(DataAccessException::class.java)
                        assertThatThrownBy { c.getAllColumnsWithParentage(tableId, head) }
                            .isInstanceOf(DataAccessException::class.java)
                    }
                }
            }
        }
        for (dropped in listOf("default_value_type", "default_value_dialect")) {
            LegacyWriteFixture.Postgres().use { f ->
                f.native("CREATE TABLE lake.t(a INTEGER DEFAULT 42)")
                f.metadata("ALTER TABLE ducklake_column DROP COLUMN $dropped")
                f.reader().use { c ->
                    val head = c.currentSnapshotId
                    val tableId = c.getTable("main", "t", head)!!.tableId
                    assertThatThrownBy { c.listColumnVersionsPage(tableId, 0, head, null, 1) }
                        .isInstanceOf(DataAccessException::class.java)
                    assertThatThrownBy { c.getTableColumns(tableId, head) }
                        .isInstanceOf(DataAccessException::class.java)
                    assertThatThrownBy { c.getAllColumnsWithParentage(tableId, head) }
                        .isInstanceOf(DataAccessException::class.java)
                }
            }
        }
    }

    @Test
    fun maintained11LayoutsRejectMissingDefaultColumnsAcrossDuckDbAndPostgres() {
        for (dropped in listOf("default_value", "default_value_type", "default_value_dialect")) {
            ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
                f.native("CREATE TABLE lake.t(a INTEGER DEFAULT 42)")
                val (head, tableId) = f.reader().use { c ->
                    c.readSession(Supplier {
                        val s = c.currentSnapshotId
                        s to c.getTable("main", "t", s)!!.tableId
                    })
                }
                f.metadata("ALTER TABLE ducklake_column DROP COLUMN $dropped")
                f.reader().use { c ->
                    c.readSession(Supplier {
                        val planning = c.readPlanningMetadata()
                        assertThatThrownBy { planning.getColumnsPage(tableId, head, null, 1) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_column.$dropped")
                        assertThatThrownBy { planning.listColumnVersionsPage(tableId, 0, head, null, 1) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_column.$dropped")
                        assertThatThrownBy { c.listColumnVersionsPage(tableId, 0, head, null, 1) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("ducklake_column.$dropped")
                        assertThatThrownBy { c.getTableColumns(tableId, head) }
                            .isInstanceOf(DataAccessException::class.java)
                    })
                }
            }

            Spec11PostgresFixture().use { f ->
                f.native("CREATE TABLE lake.t(a INTEGER DEFAULT 42)")
                f.metadata("ALTER TABLE ducklake_column DROP COLUMN $dropped")
                f.reader().use { c ->
                    assertThatThrownBy { c.readSession(Supplier { c.currentSnapshotId }) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("ducklake_column.$dropped")
                }
            }
        }
    }

    private fun unpackV03Fixture(target: Path): Path {
        val bytes = javaClass.getResourceAsStream("/compat/v03.db.gz")!!.use { it.readAllBytes() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        assertThat(sha256).isEqualTo(V03_FIXTURE_SHA256)
        GZIPInputStream(bytes.inputStream()).use { input ->
            Files.copy(input, target)
        }
        return target
    }

    private fun duckDbColumns(db: Path): List<String> =
        DriverManager.getConnection("jdbc:duckdb:$db").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(
                    "SELECT column_name FROM information_schema.columns " +
                        "WHERE table_name='ducklake_column' ORDER BY ordinal_position",
                ).use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }

    private fun assertPre04Default(
        col: DucklakeColumn,
        expectedInitial: String?,
        expectedValue: String?,
        expectedKind: DucklakeColumnDefaultKind,
    ) {
        assertThat(col.initialDefault).isEqualTo(expectedInitial)
        assertThat(col.defaultValue).isEqualTo(expectedValue)
        assertThat(col.defaultValueType).isNull()
        assertThat(col.defaultValueDialect).isNull()
        val current = col.currentDefault()
        assertThat(current.kind).isEqualTo(expectedKind)
        assertThat(current.rawValue).isEqualTo(expectedValue)
        assertThat(current.rawType).isNull()
        assertThat(current.dialect).isNull()
        if (expectedKind == DucklakeColumnDefaultKind.LITERAL) {
            assertThat(current.literalValue()).isEqualTo(expectedValue)
        } else {
            assertThat(current.literalValue()).isNull()
        }
    }

    private fun drainColumnVersions(
        fetch: (DucklakeColumnVersionCursor?) -> List<DucklakeColumn>,
    ): List<DucklakeColumn> = buildList {
        var after: DucklakeColumnVersionCursor? = null
        repeat(64) {
            val page = fetch(after)
            assertThat(page.size).isLessThanOrEqualTo(1)
            if (page.isEmpty()) return@buildList
            val row = page.single()
            val next = DucklakeColumnVersionCursor(row.beginSnapshot, row.columnId)
            assertThat(next).isNotEqualTo(after)
            add(row)
            after = next
        }
        error("Column version drain did not terminate")
    }

    private fun tempDir(prefix: String): Path = Files.createTempDirectory(
        Files.createDirectories(Path.of(System.getProperty("ducklake.testing.tmpdir", "/tmp/opencode"))),
        prefix,
    )

    companion object {
        private const val V03_FIXTURE_SHA256 =
            "e51404e176a06ab0209e0c4697df9b9f170e81f02c5dcf624c192a3f34ed2309"
    }
}
