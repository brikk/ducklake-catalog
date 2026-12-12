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
import java.sql.DriverManager

/**
 * Verifies MySQL view-tag preflight rejects keys and values exceeding actual `TEXT` octet or
 * `VARCHAR` char/octet capacity before mutation — even under non-strict SQL mode (`sql_mode = ''`)
 * where MySQL would otherwise silently truncate `max + 1` onto an existing max-length key and
 * produce duplicate active `ducklake_tag` rows.
 */
internal class TestViewTagMySqlCapacityGuard {
    @Test
    fun textCapacityBoundaryAllowsExactMaxAndRejectsMaxPlusOneWithoutDuplicateActiveKey() {
        Spec11MySqlFixture().use { f ->
            f.native("SELECT 1", version = "1.0")
            f.metadata(
                "ALTER TABLE ducklake_tag MODIFY COLUMN `key` TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci, " +
                    "MODIFY COLUMN `value` TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci",
            )
            assertThat(
                f.rows(
                    "SELECT data_type, character_octet_length FROM information_schema.columns " +
                        "WHERE table_schema = database() AND table_name = 'ducklake_tag' " +
                        "AND column_name IN ('key', 'value') ORDER BY column_name",
                ),
            ).containsExactly(listOf("text", "65535"), listOf("text", "65535"))

            val nonStrictConfig = nonStrictMySqlConfig(f)
            assertNonStrictSessionMode(nonStrictConfig)

            JdbcDucklakeCatalog(nonStrictConfig).use { c ->
                c.createSchema("cap_text")
                val maxKey = "a".repeat(65_535)
                val maxValue = "v".repeat(65_535)
                c.createView(
                    "cap_text",
                    "v",
                    "SELECT 1 AS a",
                    "trino",
                    listOf("a"),
                    mapOf(maxKey to "v1"),
                )
                val s1 = c.currentSnapshotId
                val v1 = c.getView("cap_text", "v", s1)!!
                assertThat(v1.tags).containsExactlyInAnyOrderEntriesOf(mapOf(maxKey to "v1"))

                // Valid exact boundary update (65,535-byte key & 65,535-byte value) succeeds cleanly.
                c.setViewTag("cap_text", "v", maxKey, maxValue, ViewMetadataPrecondition.fromRead(v1, s1))
                val s2 = c.currentSnapshotId
                val v2 = c.getView("cap_text", "v", s2)!!
                assertThat(v2.tags).containsExactlyInAnyOrderEntriesOf(mapOf(maxKey to maxValue))
                assertThat(activeTagCount(f, v1.viewId)).isEqualTo(1L)

                // maxKey + 1 byte must fail before mutation rather than silently truncating to a duplicate maxKey.
                val pre2 = ViewMetadataPrecondition.fromRead(v2, s2)
                assertThatThrownBy { c.setViewTag("cap_text", "v", maxKey + "b", "dup", pre2) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("65535")
                // Value exceeding TEXT 65,535 bytes must also fail before mutation.
                assertThatThrownBy { c.setViewTag("cap_text", "v", "comment", maxValue + "x", pre2) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("65535")
                // Versioned replaceViewMetadata enforces the same capacity preflight.
                assertThatThrownBy {
                    c.replaceViewMetadata(
                        "cap_text", "v", "SELECT 2", "trino", listOf("a"), mapOf(maxKey + "b" to "dup"), pre2,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("65535")

                // Snapshot and active ducklake_tag rows are completely unchanged.
                assertThat(c.currentSnapshotId).isEqualTo(s2)
                assertThat(activeTagCount(f, v1.viewId)).isEqualTo(1L)
                assertThat(c.getView("cap_text", "v", s2)!!.tags)
                    .containsExactlyInAnyOrderEntriesOf(mapOf(maxKey to maxValue))
            }
        }
    }

    @Test
    fun varcharCharCapacityBoundaryAllowsExactMaxCodePointsAndRejectsOverflowUnderNonStrictMode() {
        Spec11MySqlFixture().use { f ->
            f.native("SELECT 1", version = "1.0")
            f.metadata(
                "ALTER TABLE ducklake_tag MODIFY COLUMN `key` VARCHAR(5) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci, " +
                    "MODIFY COLUMN `value` VARCHAR(5) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci",
            )

            val nonStrictConfig = nonStrictMySqlConfig(f)
            assertNonStrictSessionMode(nonStrictConfig)

            JdbcDucklakeCatalog(nonStrictConfig).use { c ->
                c.createSchema("cap_vc")
                c.createView("cap_vc", "v", "SELECT 1 AS a", "trino", listOf("a"), mapOf("abcde" to "12345"))
                val s1 = c.currentSnapshotId
                val v1 = c.getView("cap_vc", "v", s1)!!
                val pre1 = ViewMetadataPrecondition.fromRead(v1, s1)

                // Exact 5 supplementary-plane code points (20 UTF-8 bytes) fits VARCHAR(5) utf8mb4.
                val fiveEmoji = "😀".repeat(5)
                c.setViewTag("cap_vc", "v", "abcde", fiveEmoji, pre1)
                val s2 = c.currentSnapshotId
                val v2 = c.getView("cap_vc", "v", s2)!!
                assertThat(v2.tags).containsExactlyInAnyOrderEntriesOf(mapOf("abcde" to fiveEmoji))

                // 6 ASCII chars (6 bytes <= 20 octet limit, but > 5 char limit) must fail before mutation.
                val pre2 = ViewMetadataPrecondition.fromRead(v2, s2)
                assertThatThrownBy { c.setViewTag("cap_vc", "v", "abcdef", "dup", pre2) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("5 chars")
                assertThatThrownBy { c.setViewTag("cap_vc", "v", "k", fiveEmoji + "x", pre2) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("5 chars")

                assertThat(c.currentSnapshotId).isEqualTo(s2)
                assertThat(activeTagCount(f, v1.viewId)).isEqualTo(1L)
                assertThat(c.getView("cap_vc", "v", s2)!!.tags)
                    .containsExactlyInAnyOrderEntriesOf(mapOf("abcde" to fiveEmoji))
            }
        }
    }

    @Test
    fun fixedWidthCharTagColumnIsRejectedBeforeMutationAndTrailingSpaceDoesNotDuplicateComment() {
        Spec11MySqlFixture().use { f ->
            f.native("SELECT 1", version = "1.0")
            val config = nonStrictMySqlConfig(f)
            assertNonStrictSessionMode(config)

            JdbcDucklakeCatalog(config).use { c ->
                c.createSchema("cap_char")
                c.createView(
                    "cap_char",
                    "v",
                    "SELECT 1 AS a",
                    "trino",
                    listOf("a"),
                    mapOf(DucklakeView.COMMENT_TAG_KEY to "original"),
                )
                val sBefore = c.currentSnapshotId
                val vBefore = c.getView("cap_char", "v", sBefore)!!

                // Standard TEXT/VARCHAR retains exact trailing-space key without duplicating 'comment'.
                c.setViewTag("cap_char", "v", "comment ", "spaced", ViewMetadataPrecondition.fromRead(vBefore, sBefore))
                val sSpaced = c.currentSnapshotId
                assertThat(c.getView("cap_char", "v", sSpaced)!!.tags).containsExactlyInAnyOrderEntriesOf(
                    mapOf(DucklakeView.COMMENT_TAG_KEY to "original", "comment " to "spaced"),
                )
                c.setViewTag(
                    "cap_char",
                    "v",
                    "comment ",
                    null,
                    ViewMetadataPrecondition.fromRead(c.getView("cap_char", "v", sSpaced)!!, sSpaced),
                )
                val s1 = c.currentSnapshotId
                val v1 = c.getView("cap_char", "v", s1)!!
                val pre1 = ViewMetadataPrecondition.fromRead(v1, s1)
                assertThat(activeTagCount(f, v1.viewId)).isEqualTo(1L)

                // Alter ducklake_tag.key to fixed-width CHAR(16): trailing-space key must reject before mutation.
                f.metadata(
                    "ALTER TABLE ducklake_tag MODIFY COLUMN `key` CHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci",
                )
                assertThat(
                    f.rows(
                        "SELECT data_type FROM information_schema.columns " +
                            "WHERE table_schema = database() AND table_name = 'ducklake_tag' AND column_name = 'key'",
                    ),
                ).containsExactly(listOf("char"))

                assertThatThrownBy { c.setViewTag("cap_char", "v", "comment ", "dup", pre1) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("CHAR")
                assertThatThrownBy { c.setViewTag("cap_char", "v", "comment ", null, pre1) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("CHAR")
                assertThatThrownBy {
                    c.replaceViewMetadata(
                        "cap_char", "v", "SELECT 2", "trino", listOf("a"), mapOf("comment " to "dup"), pre1,
                    )
                }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("CHAR")

                // Snapshot and active ducklake_tag rows are completely unchanged (no duplicate 'comment').
                assertThat(c.currentSnapshotId).isEqualTo(s1)
                assertThat(activeTagCount(f, v1.viewId)).isEqualTo(1L)
                assertThat(c.getView("cap_char", "v", s1)!!.tags)
                    .containsExactlyInAnyOrderEntriesOf(mapOf(DucklakeView.COMMENT_TAG_KEY to "original"))
            }
        }
    }

    private fun nonStrictMySqlConfig(f: Spec11MySqlFixture): DucklakeCatalogConfig =
        f.readerConfig().apply {
            val base = catalogDatabaseUrl!!
            val sep = if ('?' in base) "&" else "?"
            catalogDatabaseUrl = "$base${sep}jdbcCompliantTruncation=false&sessionVariables=sql_mode=''"
            enableFinal11Reads = false
        }

    private fun assertNonStrictSessionMode(config: DucklakeCatalogConfig) {
        DriverManager.getConnection(
            config.catalogDatabaseUrl!!,
            config.catalogDatabaseUser,
            config.catalogDatabasePassword,
        ).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT @@SESSION.sql_mode").use { rs ->
                    check(rs.next())
                    assertThat(rs.getString(1)).isEmpty()
                }
            }
        }
    }

    private fun activeTagCount(f: Spec11MySqlFixture, viewId: Long): Long =
        f.rows("SELECT count(*) FROM ducklake_tag WHERE object_id = $viewId AND end_snapshot IS NULL")
            .single()
            .single()!!
            .toLong()
}
