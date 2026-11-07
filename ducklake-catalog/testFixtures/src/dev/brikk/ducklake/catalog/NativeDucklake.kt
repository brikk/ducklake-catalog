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
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement

/** A native DuckLake attachment; omitted options retain DuckDB's own defaults. */
data class NativeDucklake(
    val uri: String,
    val dataPath: Path,
    val alias: String = "lake",
    val version: String? = null,
    val options: List<String> = emptyList(),
) {
    fun <T> withConnection(
        beforeAttach: (Statement) -> Unit = {},
        block: (Connection) -> T,
    ): T = DriverManager.getConnection("jdbc:duckdb:").use { connection ->
        attach(connection, beforeAttach)
        val result = block(connection)
        connection.createStatement().use { it.execute("DETACH ${identifier(alias)}") }
        result
    }

    fun <T> withStatement(
        beforeAttach: (Statement) -> Unit = {},
        block: (Statement) -> T,
    ): T = withConnection(beforeAttach) { connection -> connection.createStatement().use(block) }

    /** The caller owns [connection], including detach/close when keeping it beyond a single block. */
    fun attach(connection: Connection, beforeAttach: (Statement) -> Unit = {}) {
        connection.createStatement().use { statement ->
            val backend = uri.removePrefix("ducklake:").substringBefore(':')
            val extensions = listOf("ducklake") + when (backend) {
                "postgres", "mysql", "quack" -> listOf(backend)
                else -> emptyList()
            }
            extensions.forEach { extension ->
                statement.execute("INSTALL $extension")
                statement.execute("LOAD $extension")
            }
            beforeAttach(statement)
            val attachOptions = buildList {
                add("DATA_PATH ${literal(dataPath.toString())}")
                version?.let { add("DUCKLAKE_VERSION ${literal(it)}") }
                addAll(options)
            }
            statement.execute(
                "ATTACH ${literal(uri)} AS ${identifier(alias)} (${attachOptions.joinToString(", ")})",
            )
        }
    }

    private fun literal(value: String): String = "'${value.replace("'", "''")}'"
    private fun identifier(value: String): String = "\"${value.replace("\"", "\"\"")}\""
}
