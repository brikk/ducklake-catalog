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

import dev.brikk.ducklake.catalog.TestJdbcDucklakeCatalogBoundedCleanup.Backend
import dev.brikk.ducklake.catalog.TestJdbcDucklakeCatalogBoundedCleanup.CleanupFixture
import dev.brikk.ducklake.catalog.TestJdbcDucklakeCatalogBoundedCleanup.RecordingMetadata
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.function.Supplier

/**
 * Multi-backend contract for [DucklakeCatalog.listScheduledFileReferencePage] and retained-page
 * boundary hardening across PostgreSQL, local DuckDB, MySQL, native Quack, and Java Quack.
 */
internal class TestJdbcDucklakeCatalogScheduledFileReferencePage {
    @Test
    fun defaultScheduledFileReferencePageFailsClosedForUnimplementedCatalog() {
        val stub = Proxy.newProxyInstance(
            DucklakeCatalog::class.java.classLoader,
            arrayOf(DucklakeCatalog::class.java),
        ) { proxy, method, args ->
            if (method.isDefault) {
                MethodHandles.lookup()
                    .findSpecial(
                        DucklakeCatalog::class.java,
                        method.name,
                        MethodType.methodType(method.returnType, method.parameterTypes),
                        DucklakeCatalog::class.java,
                    )
                    .bindTo(proxy)
                    .invokeWithArguments(*(args ?: emptyArray()))
            } else {
                throw AssertionError("Unexpected call to ${method.name}")
            }
        } as DucklakeCatalog
        assertThatThrownBy { stub.listScheduledFileReferencePage(null, 1) }
            .isInstanceOf(UnsupportedOperationException::class.java)
            .hasMessageContaining("listScheduledFileReferencePage")
        assertThatThrownBy { stub.listScheduledFilePage(Instant.EPOCH, null, 1) }
            .isInstanceOf(UnsupportedOperationException::class.java)
            .hasMessageContaining("listScheduledFilePage")
        assertThatThrownBy { stub.listProtectedScheduledFileReferencePage(Instant.EPOCH, null, 1) }
            .isInstanceOf(UnsupportedOperationException::class.java)
            .hasMessageContaining("listProtectedScheduledFileReferencePage")
    }

    @Nested
    inner class PostgreSql : Contract(Backend.POSTGRES)

    @Nested
    inner class LocalDuckDb : Contract(Backend.DUCKDB)

    @Nested
    inner class MySql : Contract(Backend.MYSQL)

    @Nested
    inner class Quack : Contract(Backend.QUACK)

    @Nested
    inner class JavaQuack : Contract(Backend.JAVA_QUACK)

    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    abstract class Contract(backend: Backend) : CleanupFixture(backend) {
        @Test
        fun returnsAllQueuedOwnershipIncludingYoungFutureUndatedAndDedupesIdenticalTriples() {
            enqueue(5, "old.parquet", scheduled)
            enqueue(5, "future.parquet", scheduled.plusDays(30))
            enqueue(5, "future.parquet", scheduled.plusDays(60)) // identical triple, different timestamp -> deduped
            enqueue(5, "future.parquet", scheduled.plusDays(30), relative = false)
            enqueue(9, "young.parquet", scheduled.plusDays(1))
            exec(
                "INSERT INTO ducklake_files_scheduled_for_deletion (data_file_id, path, path_is_relative, " +
                    "schedule_start) VALUES (5, 'future.parquet', true, NULL), (5, 'undated.parquet', true, NULL), " +
                    "(0, 'zero-id.parquet', false, NULL)",
            )

            // Age-limited batch sees only the old row; full-ownership page sees every queued identity.
            assertThat(catalog.listScheduledFileBatch(cutoff, 100).map { it.path }).containsExactly("old.parquet")

            val expected = setOf(
                DucklakeScheduledFileReference(0, "zero-id.parquet", false),
                DucklakeScheduledFileReference(5, "old.parquet", true),
                DucklakeScheduledFileReference(5, "future.parquet", false),
                DucklakeScheduledFileReference(5, "future.parquet", true),
                DucklakeScheduledFileReference(5, "undated.parquet", true),
                DucklakeScheduledFileReference(9, "young.parquet", true),
            )
            val byOne = drainScheduledReferences(1)
            val byTwo = drainScheduledReferences(2)
            assertThat(byOne).hasSize(expected.size).containsExactlyInAnyOrderElementsOf(expected)
            assertThat(byTwo).containsExactlyElementsOf(byOne)
            assertThat(catalog.listScheduledFileReferencePage(null, 1024)).containsExactlyElementsOf(byOne)
            // Exclusive cursor after the last element yields empty; idempotent across repeated calls.
            assertThat(catalog.listScheduledFileReferencePage(byOne.last(), 1)).isEmpty()
            assertThat(catalog.listScheduledFileReferencePage(byOne.first(), 1)).containsExactly(byOne[1])
            assertThat(byOne.map { it.dataFileId }).isSorted()
        }

        @Test
        fun isByteSensitiveForCaseAccentsUnicodeAndTrailingSpaces() {
            val paths = listOf("cafe ", "caf\u00e9", "cafe\u0301", "cafe", "CAFE", "cafe  ", "CAFE ", " ")
            paths.forEach { enqueue(id = 7, path = it, time = scheduled.plusDays(10)) }
            enqueue(id = 7, path = "cafe", time = scheduled.plusDays(10), relative = false)
            exec(
                "INSERT INTO ducklake_files_scheduled_for_deletion (data_file_id, path, path_is_relative, " +
                    "schedule_start) VALUES (7, 'cafe ', true, NULL), (7, ' ', false, NULL)",
            )

            val expected = paths.map { DucklakeScheduledFileReference(7, it, true) } + listOf(
                DucklakeScheduledFileReference(7, "cafe", false),
                DucklakeScheduledFileReference(7, " ", false),
            )
            val byOne = drainScheduledReferences(1)
            val byThree = drainScheduledReferences(3)
            assertThat(byOne).hasSize(expected.size).containsExactlyInAnyOrderElementsOf(expected)
            assertThat(byThree).containsExactlyElementsOf(byOne)
        }

        @Test
        fun handlesLongSharedPrefixesBeyondMySqlSortLength() {
            if (backend == Backend.MYSQL) {
                val dsl = catalog.forConnection(connection)
                val maxSortLength = metadata.fetchOne(dsl, dsl.resultQuery("SELECT @@max_sort_length"))!!
                    .get(0, Long::class.java)
                assertThat(maxSortLength).`as`("MySQL default max_sort_length exercises prefix truncation")
                    .isLessThan(1500L)
            }
            val shared = "p".repeat(1500) + "/"
            val nearMax = "q".repeat(DucklakeCleanupLimits.MAX_PATH_LENGTH - 1)
            // Insert in adversarial order so a 1024-byte sort prefix would return 'z' before 'a' and drop 'a'.
            val expected = listOf(
                DucklakeScheduledFileReference(42, shared + "z", true),
                DucklakeScheduledFileReference(42, shared + "m", true),
                DucklakeScheduledFileReference(42, shared + "a", true),
                DucklakeScheduledFileReference(42, shared + "a", false),
                DucklakeScheduledFileReference(42, nearMax + "2", true),
                DucklakeScheduledFileReference(42, nearMax + "1", true),
                DucklakeScheduledFileReference(42, nearMax + "1", false),
            )
            expected.forEach { ref ->
                enqueue(
                    id = ref.dataFileId,
                    path = ref.path,
                    time = scheduled.plusDays(1),
                    relative = ref.pathIsRelative,
                )
            }

            val byOne = drainScheduledReferences(1)
            val byTwo = drainScheduledReferences(2)
            assertThat(byOne).hasSize(expected.size).containsExactlyInAnyOrderElementsOf(expected)
            assertThat(byTwo).containsExactlyElementsOf(byOne)
            assertThat(catalog.listScheduledFileReferencePage(byOne.last(), 1)).isEmpty()
        }

        @Test
        fun failsClosedOnNullInvalidAndOversizedOwnership() {
            val valid = DucklakeScheduledFileReference(1, "ok.parquet", true)
            listOf("data_file_id = NULL", "data_file_id = -1", "path = NULL", "path = ''", "path_is_relative = NULL")
                .forEach { mutation ->
                    exec("DELETE FROM ducklake_files_scheduled_for_deletion")
                    enqueue(id = 1, path = "ok.parquet")
                    enqueue(id = 2, path = "corrupt.parquet")
                    exec("UPDATE ducklake_files_scheduled_for_deletion SET $mutation WHERE data_file_id = 2")
                    assertCorrupt { catalog.listScheduledFileReferencePage(null, 1) }
                    // Both unpinned direct resumes and fresh readSessions run the corruption probe.
                    assertCorrupt { catalog.listScheduledFileReferencePage(valid, 1) }
                    assertCorrupt {
                        catalog.readSession(Supplier { catalog.listScheduledFileReferencePage(valid, 1) })
                    }
                }

            // Exact max path succeeds; max + 1 and huge 32k paths fail closed without transferring full text.
            exec("DELETE FROM ducklake_files_scheduled_for_deletion")
            val max = "x".repeat(DucklakeCleanupLimits.MAX_PATH_LENGTH)
            enqueue(id = 1, path = max)
            assertThat(catalog.listScheduledFileReferencePage(null, 1))
                .containsExactly(DucklakeScheduledFileReference(1, max, true))
            enqueue(id = 2, path = "x".repeat(32000))
            val recording = RecordingMetadata(metadata)
            val queries = JdbcDucklakeCleanupQueries(catalog.forConnection(connection), recording)
            assertCorrupt { queries.listScheduledFileReferencePage(null, 1) }
            assertCorrupt { queries.listScheduledFileReferencePage(DucklakeScheduledFileReference(1, max, true), 1) }
            assertCorrupt {
                catalog.readSession(
                    Supplier {
                        catalog.listScheduledFileReferencePage(DucklakeScheduledFileReference(1, max, true), 1)
                    },
                )
            }
            assertThat(recording.stringLengths).isEmpty()
        }

        @Test
        fun validatesInputsAndBoundsSql() {
            enqueue(id = 1, path = "a.parquet", time = scheduled.plusDays(5))
            enqueue(id = 2, path = "b.parquet", time = scheduled.plusDays(5))
            enqueue(id = 3, path = "c.parquet", time = scheduled.plusDays(5))
            listOf(-1, 0, 1025, Int.MAX_VALUE).forEach { limit ->
                assertThatThrownBy { catalog.listScheduledFileReferencePage(null, limit) }
                    .isInstanceOf(IllegalArgumentException::class.java)
            }
            listOf(
                DucklakeScheduledFileReference(-1, "a", true),
                DucklakeScheduledFileReference(0, "", true),
                DucklakeScheduledFileReference(0, "x".repeat(DucklakeCleanupLimits.MAX_PATH_LENGTH + 1), true),
                DucklakeScheduledFileReference(0, "\uD800", true),
            ).forEach { invalidCursor ->
                assertThatThrownBy { catalog.listScheduledFileReferencePage(invalidCursor, 1) }
                    .isInstanceOf(IllegalArgumentException::class.java)
            }
            // Whitespace and max-length cursors are valid non-empty cursors.
            assertThat(catalog.listScheduledFileReferencePage(DucklakeScheduledFileReference(0, " ", true), 1))
                .hasSize(1)
            assertThat(
                catalog.listScheduledFileReferencePage(
                    DucklakeScheduledFileReference(
                        Long.MAX_VALUE,
                        "x".repeat(DucklakeCleanupLimits.MAX_PATH_LENGTH),
                        true,
                    ),
                    1,
                ),
            ).isEmpty()

            val recording = RecordingMetadata(metadata)
            val queries = JdbcDucklakeCleanupQueries(catalog.forConnection(connection), recording)
            val page1 = queries.listScheduledFileReferencePage(null, 2)
            assertThat(page1).hasSize(2)
            // Page 1: [invalidProbe(0), idGroups(2), boundedHashPage(2)].
            assertThat(recording.rowCounts).containsExactly(0, 2, 2)
            assertThat(recording.sql[0]).containsPattern("limit 1|fetch next 1 rows only")
            assertThat(recording.sql[1])
                .containsPattern("limit 2|fetch next 2 rows only")
                .doesNotContain("sha2", "sha256", "16385")
            assertThat(recording.sql[2])
                .contains("16385")
                .containsPattern("limit 2|fetch next 2 rows only")
                .doesNotContain("offset", "select *")

            // Unpinned direct page 2 always runs the corruption probe and bounds hashing to the ID group window.
            val page2 = queries.listScheduledFileReferencePage(page1.last(), 2)
            assertThat(page2).hasSize(1)
            assertThat(recording.rowCounts).containsExactly(0, 2, 2, 0, 2, 1)
            assertThat(recording.sql[3]).containsPattern("limit 1|fetch next 1 rows only")
            assertThat(recording.sql[4])
                .containsPattern("limit 3|fetch next 3 rows only")
                .doesNotContain("sha2", "sha256", "16385")
            assertThat(recording.sql[5])
                .contains("16385")
                .containsPattern("limit 2|fetch next 2 rows only")
                .doesNotContain("offset", "select *")
        }

        @Test
        fun retainedFileReferencePageFailsClosedOnNullNegativeAndDuplicateIdsAtBoundaries() {
            DucklakeFileKind.entries.forEach { kind ->
                val name = if (kind == DucklakeFileKind.DATA) "data" else "delete"
                withUnconstrainedFileTable(kind) {
                    // 1. NULL file_id alongside valid rows must fail closed even on limit=1 or afterFileId >= 0.
                    exec("DELETE FROM ducklake_${name}_file")
                    file(kind, 1)
                    file(kind, 2)
                    exec(
                        "INSERT INTO ducklake_${name}_file (${name}_file_id, table_id, path, path_is_relative, " +
                            "begin_snapshot, end_snapshot) VALUES (NULL, 20, 'null-id.parquet', true, 1, 9)",
                    )
                    assertCorrupt { catalog.listRetainedFileReferencePage(kind, null, 1) }
                    assertCorrupt { catalog.listRetainedFileReferencePage(kind, 0, 1) }
                    assertCorrupt { catalog.listRetainedFileReferencePage(kind, 1, 1) }
                    assertCorrupt {
                        catalog.readSession(Supplier { catalog.listRetainedFileReferencePage(kind, 0, 1) })
                    }

                    // 2. Negative file_id alongside valid rows fails closed on page 1, unpinned resume, and readSession.
                    exec("DELETE FROM ducklake_${name}_file")
                    file(kind, -1, path = "neg-id.parquet")
                    file(kind, 1)
                    file(kind, 2)
                    assertCorrupt { catalog.listRetainedFileReferencePage(kind, null, 1) }
                    assertCorrupt { catalog.listRetainedFileReferencePage(kind, 0, 1) }
                    assertCorrupt {
                        catalog.readSession(Supplier { catalog.listRetainedFileReferencePage(kind, 0, 1) })
                    }

                    // 3. Duplicate file_id within a page fails closed.
                    exec("DELETE FROM ducklake_${name}_file")
                    file(kind, 1, path = "f1a.parquet")
                    file(kind, 1, path = "f1b.parquet")
                    file(kind, 2, path = "f2.parquet")
                    assertCorrupt { catalog.listRetainedFileReferencePage(kind, null, 3) }

                    // 4. Duplicate file_id straddling the page boundary fails closed on BOTH page 1 (end boundary)
                    //    and direct cursor resume at the duplicated ID (start boundary).
                    exec("DELETE FROM ducklake_${name}_file")
                    file(kind, 1, path = "f1.parquet")
                    file(kind, 2, path = "f2a.parquet")
                    file(kind, 2, path = "f2b.parquet")
                    file(kind, 3, path = "f3.parquet")
                    assertCorrupt { catalog.listRetainedFileReferencePage(kind, null, 2) }
                    assertCorrupt { catalog.listRetainedFileReferencePage(kind, 2, 2) }
                }
            }
        }
    }
}
