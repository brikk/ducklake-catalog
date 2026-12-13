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
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.function.Supplier

/**
 * Multi-backend contract for [DucklakeCatalog.listScheduledFilePage], Unicode code-point path
 * bounds, MySQL TINYINT(1) flag rejection, group-window bounding, and once-per-session probing.
 */
internal class TestJdbcDucklakeCatalogScheduledFilePage {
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
        private fun drainScheduledPage(limit: Int): List<DucklakeScheduledFileEntry> {
            val all = mutableListOf<DucklakeScheduledFileEntry>()
            var after: DucklakeScheduledFileEntry? = null
            var pages = 0
            while (true) {
                val page = catalog.listScheduledFilePage(cutoff, after, limit)
                if (page.isEmpty()) break
                all.addAll(page)
                after = page.last()
                pages++
                check(pages < 100) { "scheduled file page pagination did not terminate" }
            }
            return all
        }

        private fun drainProtectedReferences(limit: Int): List<DucklakeScheduledFileReference> {
            val all = mutableListOf<DucklakeScheduledFileReference>()
            var after: DucklakeScheduledFileReference? = null
            var pages = 0
            while (true) {
                val page = catalog.listProtectedScheduledFileReferencePage(cutoff, after, limit)
                if (page.isEmpty()) break
                all.addAll(page)
                after = page.last()
                pages++
                check(pages < 100) { "protected scheduled reference pagination did not terminate" }
            }
            return all
        }

        @Test
        fun protectedScheduledFileReferencePagePreservesRepeatedAliasThroughIneligibleRows() {
            val older = scheduled.minusSeconds(10)
            val atCutoff = cutoff.atOffset(ZoneOffset.UTC)
            val younger = scheduled.plusDays(1)
            val shared = "p".repeat(1500) + "/"

            // Real hazard: same (data_file_id, path, relative) has BOTH an older eligible row AND a
            // younger or undated row. Subtracting eligible from all-age distinct refs would lose it.
            enqueue(0, "eligible-only-low.parquet", older)
            enqueue(1, "alias.parquet", older)
            enqueue(2, "alias.parquet", younger)
            enqueue(3, "eligible-only-mid.parquet", older)
            enqueue(5, "same.parquet", older)
            enqueue(5, "same.parquet", younger)
            enqueue(5, "undated-same.parquet", older)
            exec(
                "INSERT INTO ducklake_files_scheduled_for_deletion (data_file_id, path, path_is_relative, " +
                    "schedule_start) VALUES (5, 'undated-same.parquet', true, NULL), " +
                    "(5, 'undated-only.parquet', false, NULL), (8, 'undated-tail.parquet', true, NULL)",
            )
            enqueue(5, "at-cutoff.parquet", atCutoff)
            enqueue(5, "same.parquet", atCutoff, relative = false)
            enqueue(5, "CAFE", younger)
            enqueue(5, "cafe", younger)
            enqueue(5, "cafe ", younger)
            enqueue(5, shared + "z", younger)
            enqueue(5, shared + "a", younger)
            enqueue(6, "eligible-only-high.parquet", older)
            enqueue(10, "eligible-only-tail.parquet", older)

            val allAge = drainScheduledReferences(1024).toSet()
            val eligibleTriples = drainScheduledPage(1024)
                .map { DucklakeScheduledFileReference(it.dataFileId, it.path, it.pathIsRelative) }.toSet()
            // Demonstrate why allAge - eligibleTriples is unsafe: it drops both repeated-ID protected rows!
            assertThat(allAge - eligibleTriples)
                .doesNotContain(
                    DucklakeScheduledFileReference(5, "same.parquet", true),
                    DucklakeScheduledFileReference(5, "undated-same.parquet", true),
                )

            val expectedProtected = setOf(
                DucklakeScheduledFileReference(2, "alias.parquet", true),
                DucklakeScheduledFileReference(5, "same.parquet", true),
                DucklakeScheduledFileReference(5, "same.parquet", false),
                DucklakeScheduledFileReference(5, "undated-same.parquet", true),
                DucklakeScheduledFileReference(5, "undated-only.parquet", false),
                DucklakeScheduledFileReference(5, "at-cutoff.parquet", true),
                DucklakeScheduledFileReference(5, "CAFE", true),
                DucklakeScheduledFileReference(5, "cafe", true),
                DucklakeScheduledFileReference(5, "cafe ", true),
                DucklakeScheduledFileReference(5, shared + "z", true),
                DucklakeScheduledFileReference(5, shared + "a", true),
                DucklakeScheduledFileReference(8, "undated-tail.parquet", true),
            )
            val byOne = drainProtectedReferences(1)
            val byTwo = drainProtectedReferences(2)
            val byThree = drainProtectedReferences(3)
            assertThat(byOne).hasSize(expectedProtected.size).containsExactlyInAnyOrderElementsOf(expectedProtected)
            assertThat(byTwo).containsExactlyElementsOf(byOne)
            assertThat(byThree).containsExactlyElementsOf(byOne)
            assertThat(catalog.listProtectedScheduledFileReferencePage(cutoff, byOne.last(), 1)).isEmpty()

            // Exact microsecond-ceiling complement: +1ns moves at-cutoff from protected to eligible.
            assertThat(catalog.listProtectedScheduledFileReferencePage(cutoff.plusNanos(1), null, 1024).map { it.path })
                .doesNotContain("at-cutoff.parquet")
                .contains("same.parquet", "undated-same.parquet", "undated-only.parquet")

            // Verify both Stage 1 (group query) and Stage 2 (page query) apply the protected scope predicate.
            val recording = RecordingMetadata(metadata)
            val queries = JdbcDucklakeCleanupQueries(catalog.forConnection(connection), recording)
            val p1 = queries.listProtectedScheduledFileReferencePage(cutoff, null, 2)
            assertThat(p1).containsExactlyElementsOf(byOne.take(2))
            assertThat(recording.sql[0]).contains("schedule_start is null").containsPattern("limit 1|fetch next 1 rows only")
            assertThat(recording.sql[1])
                .contains("schedule_start is null")
                .containsPattern("limit 2|fetch next 2 rows only")
                .doesNotContain("sha2", "sha256", "16385")
            assertThat(recording.sql[2])
                .contains("schedule_start is null", "16385")
                .containsPattern("limit 2|fetch next 2 rows only")
        }

        @Test
        fun continuesAcrossRepeatedTimestampsIdsPathsFlagsAndLongPrefixesWithoutStarvation() {
            val t0 = scheduled.minusSeconds(10)
            val t1 = if (backend == Backend.MYSQL) scheduled.minusSeconds(5) else scheduled.minusNanos(1000)
            val t2 = scheduled
            val shared = "p".repeat(1500) + "/"
            val nearMax = "q".repeat(DucklakeCleanupLimits.MAX_PATH_LENGTH - 1)

            // Eligible rows: repeated timestamps, repeated IDs, repeated paths across timestamps/flags,
            // case/accent/trailing-space variants, long shared prefixes (> MySQL max_sort_length=1024),
            // and an exact 4-tuple duplicate (deduplicated).
            val eligible = listOf(
                DucklakeScheduledFileEntry(5, "cafe", true, t0),
                DucklakeScheduledFileEntry(5, "cafe", false, t0),
                DucklakeScheduledFileEntry(5, "CAFE", true, t0),
                DucklakeScheduledFileEntry(5, "caf\u00e9", true, t0),
                DucklakeScheduledFileEntry(5, "cafe\u0301", true, t0),
                DucklakeScheduledFileEntry(5, "cafe ", true, t0),
                DucklakeScheduledFileEntry(5, "cafe  ", true, t0),
                DucklakeScheduledFileEntry(5, " ", true, t0),
                DucklakeScheduledFileEntry(5, shared + "z", true, t1),
                DucklakeScheduledFileEntry(5, shared + "a", true, t1),
                DucklakeScheduledFileEntry(5, shared + "a", false, t1),
                DucklakeScheduledFileEntry(5, nearMax + "2", true, t1),
                DucklakeScheduledFileEntry(5, nearMax + "1", true, t1),
                // Same (id, path, relative) at a newer eligible timestamp must stay distinct!
                DucklakeScheduledFileEntry(5, "cafe", true, t2),
                DucklakeScheduledFileEntry(6, "tail.parquet", true, t2),
            )
            eligible.forEach { e -> enqueue(e.dataFileId, e.path, e.scheduleStart, e.pathIsRelative) }
            // Identical 4-tuple duplicate is deduplicated without dropping any other entry.
            enqueue(5, "cafe", t0, relative = true)
            // Ineligible rows: exact cutoff, future, and undated (NULL schedule_start) must be excluded.
            enqueue(7, "at-cutoff", cutoff.atOffset(ZoneOffset.UTC))
            enqueue(8, "future", scheduled.plusDays(1))
            exec(
                "INSERT INTO ducklake_files_scheduled_for_deletion (data_file_id, path, path_is_relative, " +
                    "schedule_start) VALUES (9, 'undated', true, NULL)",
            )

            // Dry-run full planning without removing any rows: identical deterministic result across page sizes.
            val byOne = drainScheduledPage(1)
            val byTwo = drainScheduledPage(2)
            val byThree = drainScheduledPage(3)
            assertThat(byOne).hasSize(eligible.size).containsExactlyInAnyOrderElementsOf(eligible)
            assertThat(byTwo).containsExactlyElementsOf(byOne)
            assertThat(byThree).containsExactlyElementsOf(byOne)
            assertThat(catalog.listScheduledFilePage(cutoff, null, 1024)).containsExactlyElementsOf(byOne)
            assertThat(byOne.map { it.scheduleStart }).isSorted()

            // Exclusive cursor with a non-UTC OffsetDateTime representing the same instant advances cleanly.
            val shiftedCursor = byOne.first().copy(
                scheduleStart = byOne.first().scheduleStart.withOffsetSameInstant(ZoneOffset.ofHours(2)),
            )
            assertThat(catalog.listScheduledFilePage(cutoff, shiftedCursor, 1)).containsExactly(byOne[1])
            assertThat(catalog.listScheduledFilePage(cutoff, byOne.last(), 1)).isEmpty()
            // Strict microsecond-ceiling cutoff behavior matches listScheduledFileBatch.
            assertThat(catalog.listScheduledFilePage(cutoff.plusNanos(1), null, 1024).map { it.path })
                .contains("at-cutoff")
                .doesNotContain("future", "undated")
        }

        @Test
        fun boundsGroupWindowsAndRunsInvalidityProbeOncePerReadSession() {
            (1L..10L).forEach { id ->
                enqueue(id, "f-$id.parquet", scheduled.minusSeconds(20L - id))
            }
            val recording = RecordingMetadata(metadata)
            val seen = mutableSetOf<Any>()
            val queries = JdbcDucklakeCleanupQueries(catalog.forConnection(connection), recording) { key, probe ->
                if (seen.add(key)) probe()
            }

            // Page 1: [invalidProbe(0), groupWindow(2), boundedPage(2)].
            val p1 = queries.listScheduledFilePage(cutoff, null, 2)
            assertThat(p1.map { it.dataFileId }).containsExactly(1L, 2L)
            assertThat(recording.rowCounts).containsExactly(0, 2, 2)
            assertThat(recording.sql[0]).containsPattern("limit 1|fetch next 1 rows only")
            assertThat(recording.sql[1])
                .containsPattern("limit 2|fetch next 2 rows only")
                .doesNotContain("sha2", "sha256", "16385")
            assertThat(recording.sql[2])
                .contains("16385")
                .containsPattern("limit 2|fetch next 2 rows only")
                .doesNotContain("offset", "select *")

            // Pages 2 & 3 inside the same session skip the global invalidity probe completely.
            val p2 = queries.listScheduledFilePage(cutoff, p1.last(), 2)
            val p3 = queries.listScheduledFilePage(cutoff, p2.last(), 2)
            assertThat(p2.map { it.dataFileId }).containsExactly(3L, 4L)
            assertThat(p3.map { it.dataFileId }).containsExactly(5L, 6L)
            // Only 2 queries per subsequent page: [groupWindow(limit+1=3), boundedPage(limit=2)].
            assertThat(recording.rowCounts).containsExactly(0, 2, 2, 3, 2, 3, 2)
            assertThat(recording.sql[3]).doesNotContain("sha2", "sha256", "16385")
            assertThat(recording.sql[5]).doesNotContain("sha2", "sha256", "16385")

            // Same once-per-session behavior holds for scheduled reference and protected reference pages.
            val r1 = queries.listScheduledFileReferencePage(null, 2)
            val r2 = queries.listScheduledFileReferencePage(r1.last(), 2)
            assertThat(r1.map { it.dataFileId }).containsExactly(1L, 2L)
            assertThat(r2.map { it.dataFileId }).containsExactly(3L, 4L)
            assertThat(recording.rowCounts.takeLast(5)).containsExactly(0, 2, 2, 3, 2)

            enqueue(11, "protected-1.parquet", scheduled.plusDays(1))
            enqueue(12, "protected-2.parquet", scheduled.plusDays(1))
            enqueue(13, "protected-3.parquet", scheduled.plusDays(1))
            val pr1 = queries.listProtectedScheduledFileReferencePage(cutoff, null, 2)
            val pr2 = queries.listProtectedScheduledFileReferencePage(cutoff, pr1.last(), 2)
            assertThat(pr1.map { it.dataFileId }).containsExactly(11L, 12L)
            assertThat(pr2.map { it.dataFileId }).containsExactly(13L)
            assertThat(recording.rowCounts.takeLast(5)).containsExactly(0, 2, 2, 2, 1)
        }

        @Test
        fun failsClosedOnCorruptAgeEligibleRowsAndValidatesInputs() {
            val valid = DucklakeScheduledFileEntry(1, "ok.parquet", true, scheduled)
            listOf("data_file_id = NULL", "data_file_id = -1", "path = NULL", "path = ''", "path_is_relative = NULL")
                .forEach { mutation ->
                    exec("DELETE FROM ducklake_files_scheduled_for_deletion")
                    enqueue(id = 1, path = "ok.parquet", time = scheduled)
                    enqueue(id = 2, path = "corrupt.parquet", time = scheduled)
                    exec("UPDATE ducklake_files_scheduled_for_deletion SET $mutation WHERE data_file_id = 2")
                    assertCorrupt { catalog.listScheduledFilePage(cutoff, null, 1) }
                    assertCorrupt { catalog.listScheduledFilePage(cutoff, valid, 1) }
                    assertCorrupt {
                        catalog.readSession(Supplier { catalog.listScheduledFilePage(cutoff, valid, 1) })
                    }
                    // Also verify protected-page corruption refusal on unpinned resume.
                    exec("DELETE FROM ducklake_files_scheduled_for_deletion")
                    enqueue(id = 1, path = "ok.parquet", time = scheduled.plusDays(1))
                    enqueue(id = 2, path = "corrupt.parquet", time = scheduled.plusDays(1))
                    exec("UPDATE ducklake_files_scheduled_for_deletion SET $mutation WHERE data_file_id = 2")
                    val validRef = DucklakeScheduledFileReference(1, "ok.parquet", true)
                    assertCorrupt { catalog.listProtectedScheduledFileReferencePage(cutoff, null, 1) }
                    assertCorrupt { catalog.listProtectedScheduledFileReferencePage(cutoff, validRef, 1) }
                }

            exec("DELETE FROM ducklake_files_scheduled_for_deletion")
            enqueue(id = 1, path = "ok.parquet", time = scheduled)
            listOf(-1, 0, 1025, Int.MAX_VALUE).forEach { limit ->
                assertThatThrownBy { catalog.listScheduledFilePage(cutoff, null, limit) }
                    .isInstanceOf(IllegalArgumentException::class.java)
            }
            listOf(
                valid.copy(dataFileId = -1),
                valid.copy(path = ""),
                valid.copy(path = "x".repeat(DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)),
                valid.copy(path = "\uD800"),
            ).forEach { badCursor ->
                assertThatThrownBy { catalog.listScheduledFilePage(cutoff, badCursor, 1) }
                    .isInstanceOf(IllegalArgumentException::class.java)
            }
            // Cursor at/after cutoff returns empty cleanly.
            val atCutoff = valid.copy(scheduleStart = OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC))
            assertThat(catalog.listScheduledFilePage(cutoff, atCutoff, 1)).isEmpty()
        }

        @Test
        fun unicodeCodePointPathLimitAppliesConsistentlyAcrossSqlAndJvm() {
            // 8,193 supplementary code points = 16,386 UTF-16 chars, 32,772 UTF-8 bytes (<= 16,384 code points).
            val emojiPath = "\uD83D\uDE80".repeat(8193)
            assertThat(emojiPath.length).isGreaterThan(DucklakeCleanupLimits.MAX_PATH_LENGTH)
            assertThat(emojiPath.codePointCount(0, emojiPath.length)).isEqualTo(8193)

            enqueue(id = 1, path = emojiPath, time = scheduled)
            enqueue(id = 2, path = "after-emoji.parquet", time = scheduled)
            file(DucklakeFileKind.DATA, 1, path = emojiPath)

            val refPage1 = catalog.listScheduledFileReferencePage(null, 1)
            assertThat(refPage1).containsExactly(DucklakeScheduledFileReference(1, emojiPath, true))
            assertThat(catalog.listScheduledFileReferencePage(refPage1.single(), 1))
                .containsExactly(DucklakeScheduledFileReference(2, "after-emoji.parquet", true))

            val schedPage1 = catalog.listScheduledFilePage(cutoff, null, 1)
            assertThat(schedPage1).containsExactly(DucklakeScheduledFileEntry(1, emojiPath, true, scheduled))
            assertThat(catalog.listScheduledFilePage(cutoff, schedPage1.single(), 1))
                .containsExactly(DucklakeScheduledFileEntry(2, "after-emoji.parquet", true, scheduled))

            assertThat(catalog.listScheduledFileBatch(cutoff, 1).single().path).isEqualTo(emojiPath)
            assertThat(catalog.listRetainedFileReferencePage(DucklakeFileKind.DATA, null, 1).single().pathRef.path)
                .isEqualTo(emojiPath)

            // Unpaired UTF-16 surrogates are rejected in input validation.
            assertThatThrownBy {
                catalog.removeSelectedScheduledFiles(listOf(DucklakeScheduledFileEntry(1, "\uD800", true, scheduled)))
            }.isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun mysqlRejectsTinyintBooleanFlagsOutsideZeroOrOne() {
            if (backend != Backend.MYSQL) return
            val validEntry = DucklakeScheduledFileEntry(1, "ok.parquet", true, scheduled)
            val validRef = DucklakeScheduledFileReference(1, "ok.parquet", true)

            listOf(2, -1, 127).forEach { badFlag ->
                exec("DELETE FROM ducklake_files_scheduled_for_deletion")
                enqueue(id = 1, path = "ok.parquet", time = scheduled)
                enqueue(id = 2, path = "bad-flag.parquet", time = scheduled)
                exec("UPDATE ducklake_files_scheduled_for_deletion SET path_is_relative = ? WHERE data_file_id = 2", badFlag)

                // Fails on page 1 probe, on page 2 row decode (bypassing probe), on readSession resume, and on batch.
                assertCorrupt { catalog.listScheduledFileReferencePage(null, 1) }
                assertCorrupt { catalog.listScheduledFileReferencePage(validRef, 1) }
                assertCorrupt { catalog.listScheduledFilePage(cutoff, null, 1) }
                assertCorrupt { catalog.listScheduledFilePage(cutoff, validEntry, 1) }
                assertCorrupt { catalog.listScheduledFileBatch(cutoff, 10) }
                assertCorrupt {
                    catalog.readSession(Supplier { catalog.listScheduledFilePage(cutoff, validEntry, 1) })
                }

                // Retained data/delete file + table + schema flags outside 0..1 also fail closed.
                DucklakeFileKind.entries.forEach { kind ->
                    val name = if (kind == DucklakeFileKind.DATA) "data" else "delete"
                    exec("DELETE FROM ducklake_${name}_file")
                    file(kind, 1)
                    exec("UPDATE ducklake_${name}_file SET path_is_relative = ? WHERE ${name}_file_id = 1", badFlag)
                    assertCorrupt { catalog.listRetainedFileReferencePage(kind, null, 1) }
                    exec("UPDATE ducklake_${name}_file SET path_is_relative = 1 WHERE ${name}_file_id = 1")
                }
                exec("UPDATE ducklake_table SET path_is_relative = ? WHERE table_id = 20", badFlag)
                assertCorrupt { catalog.listRetainedFileReferencePage(DucklakeFileKind.DATA, null, 1) }
                exec("UPDATE ducklake_table SET path_is_relative = 1 WHERE table_id = 20")

                exec("UPDATE ducklake_schema SET path_is_relative = ? WHERE schema_id = 10", badFlag)
                assertCorrupt { catalog.listRetainedFileReferencePage(DucklakeFileKind.DATA, null, 1) }
                exec("UPDATE ducklake_schema SET path_is_relative = 1 WHERE schema_id = 10")
            }
        }
    }
}
