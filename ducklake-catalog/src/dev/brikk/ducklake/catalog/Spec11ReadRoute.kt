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

import java.nio.file.Files
import java.nio.file.Path

/**
 * The metadata backends that serve opt-in reads of DuckLake specification 1.1 catalogs.
 *
 * `Spec11` names the DuckLake specification 1.1 format, the one DuckDB's `ducklake` extension
 * writes since 1.1 went final; every `Spec11*` type implements reads of that format. MySQL only
 * serves existing catalogs and a narrower set of scalar inline types.
 * NATIVE_QUACK is retained for legacy test/route identity; current opt-in readers reject it.
 */
internal enum class Spec11ReadRoute(val label: String) {
    JAVA_QUACK("java-quack"),
    LOCAL_DUCKDB("local-duckdb"),
    NATIVE_QUACK("native-quack"),
    POSTGRES("postgres-jdbc"),
    MYSQL("mysql-jdbc"),
    ;

    val duckDb: Boolean get() = this in setOf(JAVA_QUACK, LOCAL_DUCKDB, NATIVE_QUACK)

    companion object {
        private val PROTOCOL = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

        fun forUrl(url: String): Spec11ReadRoute = when {
            url.startsWith("jdbc:quack:") -> JAVA_QUACK
            url.startsWith("jdbc:postgresql:") -> POSTGRES
            url.startsWith("jdbc:mysql:") -> MYSQL
            QuackBackedDuckDbCatalogUrl.matches(url) -> throw DucklakeInvalidOperationException(
                "The native Quack opt-in reader cannot enforce the READ_ONLY metadata attachment required by " +
                    "enableFinal11Reads. Use jdbc:quack:// with dev.brikk.duckdb:quack-jdbc instead. " +
                    "The explicit jdbc:duckdb:quack:// route remains available for legacy 1.0 read/write access " +
                    "with enableFinal11Reads=false; no read/write fallback was attempted.",
            )
            url.startsWith("jdbc:duckdb:") -> localDuckDb(url.removePrefix("jdbc:duckdb:"))
            else -> throw DucklakeInvalidOperationException(
                "Final-1.1 reads require a DuckDB, Quack, PostgreSQL or MySQL JDBC URL; unsupported catalog route",
            )
        }

        private fun localDuckDb(file: String): Spec11ReadRoute {
            val ordinary = file.isNotEmpty() && file != ":memory:" && !PROTOCOL.containsMatchIn(file)
            if (!ordinary || !Files.isRegularFile(Path.of(file))) {
                throw DucklakeInvalidOperationException(
                    "Opt-in local 1.1 reads require an existing DuckDB metadata file; readers never create catalogs",
                )
            }
            return LOCAL_DUCKDB
        }
    }
}
