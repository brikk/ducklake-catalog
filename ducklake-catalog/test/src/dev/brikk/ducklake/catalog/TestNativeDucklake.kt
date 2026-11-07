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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection

class TestNativeDucklake {
    @Test
    fun escapesPathsAndAliasesAndKeepsStatementsOnOneConnection(@TempDir directory: Path) {
        val attachment = NativeDucklake(
            "ducklake:${directory.resolve("meta'data.db")}",
            directory.resolve("data'files"),
            alias = "a\"b",
            version = "1.0",
            options = listOf("AUTOMATIC_MIGRATION FALSE"),
        )
        val value = attachment.withStatement { statement ->
            statement.execute("CREATE TABLE \"a\"\"b\".t(i INTEGER)")
            statement.execute("INSERT INTO \"a\"\"b\".t VALUES (42)")
            statement.executeQuery("SELECT i FROM \"a\"\"b\".t").use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
        assertThat(value).isEqualTo(42)
        assertThat(Files.exists(directory.resolve("meta'data.db"))).isTrue()
    }

    @Test
    fun closesTheConnectionWhenTheBlockFails(@TempDir directory: Path) {
        lateinit var observed: Connection
        val failure = IllegalStateException("controlled native failure")
        assertThatThrownBy {
            NativeDucklake("ducklake:${directory.resolve("lake.db")}", directory.resolve("data"), version = "1.0")
                .withConnection { connection ->
                    observed = connection
                    throw failure
                }
        }.isSameAs(failure)
        assertThat(observed.isClosed).isTrue()
    }

    @Test
    fun closesTheConnectionWhenSetupFails(@TempDir directory: Path) {
        lateinit var observed: Connection
        val failure = IllegalStateException("controlled native setup failure")
        assertThatThrownBy {
            NativeDucklake("ducklake:${directory.resolve("lake.db")}", directory.resolve("data"), version = "1.0")
                .withConnection(beforeAttach = { statement ->
                    observed = statement.connection
                    throw failure
                }) { error("unreachable attached block") }
        }.isSameAs(failure)
        assertThat(observed.isClosed).isTrue()
    }
}
