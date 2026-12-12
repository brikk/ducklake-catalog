package dev.brikk.ducklake.catalog

/** Current pinned producer initializes real 1.0 metadata; this never enables 1.1 library writes. */
internal interface LegacyWriteFixture : AutoCloseable {
    fun seed()
    fun reader(): JdbcDucklakeCatalog
    fun metadata(sql: String)
    fun metadataRows(sql: String): List<List<String?>>
    fun native(sql: String): List<List<String?>>

    // The local fixture explicitly attaches the metadata catalog as "meta".
    val nativeMetadataName: String get() = if (this is Duck) "meta" else "__ducklake_metadata_lake"

    fun writeParquet(sql: String) {
        // COPY needs no lake attachment. An active local catalog reader already owns metadata.db.
        java.sql.DriverManager.getConnection("jdbc:duckdb:").use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    class Duck(route: Spec11ReadRoute) : LegacyWriteFixture {
        private val fixture = Spec11DuckDbBackendFixture(route, formatVersion = "1.0")
        fun nextRowId(tableId: Long): String? = fixture.metadataConnection().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT next_row_id FROM ducklake_table_stats WHERE table_id = $tableId").use {
                    check(it.next())
                    val value = it.getString(1)
                    check(!it.next())
                    value
                }
            }
        }
        override fun seed() = fixture.native("SELECT 1")
        override fun reader() = fixture.reader(enableFinal11Reads = false)
        override fun metadata(sql: String) = fixture.metadata(sql)
        override fun metadataRows(sql: String): List<List<String?>> = fixture.metadataConnection().use { c ->
            c.createStatement().use { s ->
                s.executeQuery(sql).use { r ->
                    buildList {
                        while (r.next()) add((1..r.metaData.columnCount).map { r.getString(it) })
                    }
                }
            }
        }
        override fun native(sql: String) = fixture.nativeRows(sql)
        override fun close() = fixture.close()
    }
    class Postgres : LegacyWriteFixture {
        private val fixture = Spec11PostgresFixture(formatVersion = "1.0")
        override fun seed() = fixture.native("SELECT 1")
        override fun reader() = fixture.reader(enableFinal11Reads = false, maxConnections = 1)
        override fun metadata(sql: String) = fixture.metadata(sql)
        override fun metadataRows(sql: String) = fixture.rows(sql)
        override fun native(sql: String) = fixture.nativeRows(sql)
        override fun close() = fixture.close()
    }
    class MySql : LegacyWriteFixture {
        private val fixture = Spec11MySqlFixture()
        override fun seed() = fixture.native("SELECT 1", version = "1.0")
        override fun reader() =
            JdbcDucklakeCatalog(
                fixture.readerConfig().apply {
                    enableFinal11Reads = false
                    maxCatalogConnections = 1
                }
            )
        override fun metadata(sql: String) = fixture.metadata(sql)
        override fun metadataRows(sql: String) = fixture.rows(sql)
        override fun native(sql: String) = fixture.nativeRows(sql, version = "1.0")
        override fun close() = fixture.close()
    }
}
