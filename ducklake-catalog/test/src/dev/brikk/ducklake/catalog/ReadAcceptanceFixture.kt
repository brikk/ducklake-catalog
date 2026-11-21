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

import java.nio.file.Path

/**
 * Supported 0.19 reader matrix: Java Quack, local files, PostgreSQL and restricted MySQL.
 * Native Quack opt-in readers have an explicit rejection contract in TestQuackTransportPolicy;
 * legacy native 1.0 read/write coverage remains in LegacyWriteFixture suites.
 */
internal interface ReadAcceptanceFixture : AutoCloseable {
    val data: Path
    fun native(sql: String): List<List<String?>>
    fun metadata(sql: String)
    fun metadataRows(sql: String): List<List<String?>>
    fun reader(): JdbcDucklakeCatalog

    class Duck(route: Spec11ReadRoute) : ReadAcceptanceFixture {
        private val fixture = Spec11DuckDbBackendFixture(route)
        override val data get() = fixture.data
        override fun native(sql: String) = fixture.nativeRows(sql)
        override fun metadata(sql: String) = fixture.metadata(sql)
        override fun metadataRows(sql: String): List<List<String?>> = fixture.metadataConnection().use { c ->
            c.createStatement().use { s -> s.executeQuery(sql).use { r -> buildList {
                while (r.next()) add((1..r.metaData.columnCount).map { r.getString(it) })
            } } }
        }
        override fun reader() = fixture.reader()
        override fun close() = fixture.close()
    }
    class Postgres : ReadAcceptanceFixture {
        private val fixture = Spec11PostgresFixture()
        override val data get() = fixture.data
        override fun native(sql: String) = fixture.nativeRows(sql)
        override fun metadata(sql: String) = fixture.metadata(sql)
        override fun metadataRows(sql: String) = fixture.rows(sql)
        override fun reader() = fixture.reader()
        override fun close() = fixture.close()
    }
    class MySql : ReadAcceptanceFixture {
        private val fixture = Spec11MySqlFixture()
        override val data get() = fixture.data
        override fun native(sql: String) = fixture.nativeRows(sql)
        override fun metadata(sql: String) = fixture.metadata(sql)
        override fun metadataRows(sql: String) = fixture.rows(sql)
        override fun reader() = JdbcDucklakeCatalog(fixture.readerConfig())
        override fun close() = fixture.close()
    }
}
