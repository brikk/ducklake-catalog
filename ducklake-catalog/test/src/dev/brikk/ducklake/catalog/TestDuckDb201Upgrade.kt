package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.SQLException

/** Release-binary witnesses, not a waiver of the existing positive route/native acceptance tests. */
internal class TestDuckDb201Upgrade {
    @Test
    fun publishedJdbcCoreAndSignedExtensionsMatchTheCandidate() {
        Spec11DuckDbBackendFixture.requirePinnedJdbc()
        DriverManager.getConnection("jdbc:duckdb:").use { c ->
            c.createStatement().use { s ->
                s.execute("INSTALL ducklake; LOAD ducklake; INSTALL quack; LOAD quack")
                s.executeQuery("PRAGMA version").use { r ->
                    assertThat(r.next()).isTrue()
                    assertThat(r.getString(1)).isEqualTo("v2.0.1")
                    assertThat(r.getString(2)).isEqualTo("8d78114e90")
                }
                s.executeQuery(
                    "SELECT extension_name,extension_version,installed_from FROM duckdb_extensions() " +
                        "WHERE extension_name IN ('ducklake','quack') ORDER BY 1",
                ).use { r ->
                    val rows = buildList {
                        while (r.next()) add(listOf(r.getString(1), r.getString(2), r.getString(3)))
                    }
                    assertThat(rows).containsExactly(
                        listOf("ducklake", "08089b16dc", "core"),
                        listOf("quack", "3bc63c01f8", "core"),
                    )
                }
                s.executeQuery("SELECT current_setting('allow_unsigned_extensions')").use { r ->
                    assertThat(r.next()).isTrue()
                    assertThat(r.getBoolean(1)).isFalse()
                }
            }
        }
    }

    @Test
    fun sharedAggregateCtePreservesCountsAcrossTwoLeftJoins() {
        // duckdb/duckdb#29014: a pre-release build returned b's count as 1 instead of 5.
        DriverManager.getConnection("jdbc:duckdb:").use { c ->
            c.createStatement().use { s ->
                s.execute("CREATE TABLE t AS SELECT CASE WHEN i=0 THEN NULL " +
                    "ELSE repeat(chr(97+(i%3)::INT),16) END AS s FROM range(15) r(i)")
                s.execute("CREATE TABLE x AS SELECT * FROM (VALUES ('aaaaaaaaaaaaaaaa'),('cccccccccccccccc')) v(id)")
                s.execute("CREATE TABLE y AS SELECT * FROM (VALUES ('bbbbbbbbbbbbbbbb')) v(id)")
                s.executeQuery("WITH counts AS (SELECT s,count(*) AS n FROM t WHERE s IS NOT NULL GROUP BY s) " +
                    "SELECT id,n FROM x LEFT JOIN counts ON s=id UNION ALL " +
                    "SELECT id,n FROM y LEFT JOIN counts ON s=id ORDER BY id").use { r ->
                    val rows = buildList { while (r.next()) add(r.getString(1) to r.getLong(2)) }
                    assertThat(rows).containsExactly(
                        "aaaaaaaaaaaaaaaa" to 4L, "bbbbbbbbbbbbbbbb" to 5L, "cccccccccccccccc" to 5L,
                    )
                }
            }
        }
    }

    @Test
    fun nativeQuackReadOnlyAttachmentIsRefusedWithoutAReadWriteFallback() {
        val sql = QuackBackedDuckDbCatalogUrl.parseRead(
            "jdbc:duckdb:quack://127.0.0.1:1?metadata_catalog=read_meta", "test-token",
        ).readConnectionInitSql()
        assertThat(sql).contains("(READ_ONLY)").doesNotContain("READ_WRITE", "AUTOMATIC_MIGRATION", "DATA_PATH")
        DriverManager.getConnection("jdbc:duckdb:").use { c ->
            c.createStatement().use { s ->
                assertThatThrownBy { s.execute(sql) }
                    .isInstanceOf(SQLException::class.java)
                    .hasMessageContaining("READ_ONLY is not currently supported for Quack databases")
            }
        }
    }
}
