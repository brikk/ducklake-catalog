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
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.Statement
import java.security.MessageDigest
import java.util.Properties

/** Native setup is deliberately outside library readers. Every backend owns its files/server. */
internal class Spec11DuckDbBackendFixture(
    val route: Spec11ReadRoute, private val migrate: Boolean = false, private val formatVersion: String = "1.1",
) : AutoCloseable {
    val root: Path =
        Files.createTempDirectory(
            Files.createDirectories(Path.of(System.getProperty("ducklake.testing.tmpdir", "/tmp/opencode"))),
            "catalog-r06-",
        )
    val data: Path = Files.createDirectories(root.resolve("data"))
    val file: Path = root.resolve("metadata.db")
    private val server: TestingDucklakeDuckDbQuackCatalogServer? =
        if (route == Spec11ReadRoute.LOCAL_DUCKDB) null else TestingDucklakeDuckDbQuackCatalogServer()
    private var initialized = false
    val token: String? get() = server?.getToken()
    val readerUrl: String
        get() =
            when (route) {
                Spec11ReadRoute.LOCAL_DUCKDB -> "jdbc:duckdb:$file"
                Spec11ReadRoute.NATIVE_QUACK ->
                    "jdbc:duckdb:quack://${server!!.getHost()}:${server.getMappedPort()}?metadata_catalog=r06_meta"
                Spec11ReadRoute.JAVA_QUACK -> "jdbc:quack://${server!!.getHost()}:${server.getMappedPort()}"
                Spec11ReadRoute.POSTGRES -> error("Use Spec11PostgresFixture for PostgreSQL")
                Spec11ReadRoute.MYSQL -> error("Use Spec11MySqlFixture for MySQL")
            }
    private fun q(value: String) = "'${value.replace("'", "''")}'"

    fun native(sql: String) {
        nativeRows(sql)
    }

    fun nativeRows(sql: String): List<List<String?>> {
        val target = server?.getQuackAttachUri() ?: file.toString()
        val version = if (!initialized && migrate) "1.0" else formatVersion
        val attachment =
            NativeDucklake(
                "ducklake:$target",
                data,
                version = version,
                options = listOf("METADATA_CATALOG 'meta'", "AUTOMATIC_MIGRATION ${initialized && migrate}"),
            )
        return DriverManager.getConnection("jdbc:duckdb:").use { c ->
            attachment.attach(c) { s ->
                // DuckDB's JDBC metadata reports "1.0"; verify the published artifact independently.
                requirePinnedJdbc()
                s.executeQuery("PRAGMA version").use { r ->
                    assertThat(r.next()).isTrue()
                    assertThat(r.getString(1)).isEqualTo("v2.0.1")
                    assertThat(r.getString(2)).isEqualTo("8d78114e90")
                }
                s.executeQuery(
                        ("SELECT extension_version,current_setting('allow_unsigned_extensions') " +
                            "FROM duckdb_extensions() ") + "WHERE extension_name='ducklake'"
                    )
                    .use { r ->
                        assertThat(r.next()).isTrue()
                        assertThat(r.getString(1)).isEqualTo("08089b16dc")
                        assertThat(r.getBoolean(2)).isFalse()
                    }
                if (server != null) {
                    s.execute("CREATE SECRET(TYPE quack,TOKEN ${q(server.getToken())})")
                    s.executeQuery(
                            ("SELECT extension_version FROM duckdb_extensions() WHERE " + "extension_name='quack'")
                        )
                        .use { r ->
                            assertThat(r.next()).isTrue()
                            assertThat(r.getString(1)).isEqualTo("3bc63c01f8")
                        }
                }
            }
            initialized = true
            c.createStatement().use { s -> executeAndDetach(c, s, sql) }
        }
    }

    private fun executeAndDetach(c: Connection, s: Statement, sql: String): List<List<String?>> = try {
        if (s.execute(sql)) nativeResultRows(s.resultSet) else emptyList()
    } finally {
        // A failing native statement closes itself; use a fresh statement to release the metadata handle.
        c.createStatement().use { it.execute("DETACH lake") }
    }

    private fun nativeResultRows(rows: ResultSet): List<List<String?>> = rows.use { r -> buildList {
        while (r.next()) add((1..r.metaData.columnCount).map { r.getString(it) })
    } }

    fun metadata(sql: String) {
        metadataConnection().use { c -> c.createStatement().use { it.execute(sql) } }
    }

    fun metadataTableCount(): Long = metadataConnection().use { c -> c.createStatement().use { s ->
        s.executeQuery("SELECT count(*) FROM information_schema.tables WHERE table_name LIKE 'ducklake_%'").use { r ->
            check(r.next())
            r.getLong(1)
        }
    } }

    fun snapshot(): Long = metadataConnection().use { c -> c.createStatement().use { s ->
        s.executeQuery("SELECT max(snapshot_id) FROM ducklake_snapshot").use { r -> check(r.next()); r.getLong(1) }
    } }

    fun inlineInfo(table: String): InlineInfo =
        metadataConnection().use { c ->
            c.prepareStatement(
                    "SELECT i.table_id,i.schema_version,i.table_name FROM ducklake_inlined_data_tables i " +
                        ("JOIN ducklake_table t ON t.table_id=i.table_id WHERE t.table_name=? " +
                            "ORDER BY i.schema_version LIMIT 1")
                )
                .use { s ->
                    s.setString(1, table)
                    s.executeQuery().use { r ->
                        check(r.next())
                        InlineInfo(r.getLong(1), r.getLong(2), r.getString(3))
                    }
                }
        }

    data class InlineInfo(val tableId: Long, val schemaVersion: Long, val tableName: String)

    fun metadataConnection(): Connection = if (server == null) DriverManager.getConnection("jdbc:duckdb:$file") else
        DriverManager.getConnection("jdbc:quack://${server.getHost()}:${server.getMappedPort()}", Properties().apply {
            setProperty("token", server.getToken())
        })

    fun reader(enableFinal11Reads: Boolean = true): JdbcDucklakeCatalog =
        JdbcDucklakeCatalog(
            DucklakeCatalogConfig().apply {
                catalogDatabaseUrl = readerUrl
                catalogDatabasePassword = server?.getToken()
                dataPath = data.toString()
                maxCatalogConnections = 1
                this.enableFinal11Reads = enableFinal11Reads
            }
        )

    override fun close() {
        try {
            server?.close()
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    companion object {
        fun requirePinnedJdbc() {
            assertThat(jdbcSha256).isEqualTo("3f55cea5cac918c8b4f0519be019f2323fffbdc482dfcd5f73f54189ba9ad5ce")
        }
        // Maven Central org.duckdb:duckdb_jdbc:2.0.1.0.jar.sha256, checked independently of driverVersion.
        private val jdbcSha256: String by lazy {
            val jar = Path.of(Class.forName("org.duckdb.DuckDBDriver").protectionDomain.codeSource.location.toURI())
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(jar).use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    digest.update(buffer, 0, size)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
