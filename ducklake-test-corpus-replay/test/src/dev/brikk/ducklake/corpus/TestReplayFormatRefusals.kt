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
package dev.brikk.ducklake.corpus

import dev.brikk.ducklake.slt.SltParser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException

/**
 * A 1.0-only execution scope halts a file at DuckDB's own "DuckLake 1.0 does not support …" refusal
 * instead of failing it and every record after it.
 */
class TestReplayFormatRefusals {
    private val repoRoot = Path.of(System.getProperty("ducklake.corpus.root")).parent.parent

    private fun refusal(feature: String) =
        "Invalid Input Error: DuckLake 1.0 does not support $feature - attach with AUTOMATIC_MIGRATION set to " +
            "TRUE to migrate the catalog to a newer version"

    @Test
    fun `the feature is extracted verbatim from the native diagnostic`() {
        val features = listOf(
            "the epoch_year partition transform", "the epoch_month partition transform",
            "the epoch_day partition transform", "the epoch_hour partition transform", "the NULL type",
        )
        for (feature in features) {
            assertThat(ReplayDriver.formatRefusalFeature(refusal(feature))).`as`(feature).isEqualTo(feature)
        }
        assertThat(ReplayDriver.formatRefusalFeature(refusal("the NULL type") + "\nLINE 1: CREATE TABLE …"))
            .isEqualTo("the NULL type")
    }

    @Test
    fun `other errors are never classified as a format refusal`() {
        val notRefusals = listOf(
            null,
            "",
            "Invalid Input Error: DuckLake 1.0 does not support COMMENT ON COLUMN for views",
            "Invalid Input Error: DuckLake 1.1 does not support the foo type - attach with AUTOMATIC_MIGRATION set " +
                "to TRUE to migrate the catalog to a newer version",
            "Binder Error: DuckLake 1.0 does not support the NULL type - attach with AUTOMATIC_MIGRATION set to " +
                "TRUE to migrate the catalog to a newer version",
            "Catalog Error: Table with name t does not exist!",
            "INTERNAL Error: Attempted to access index 0 within vector of size 0",
            "note: " + refusal("the NULL type"),
            refusal("the NULL type") + " (and more)",
        )
        for (message in notRefusals) {
            assertThat(ReplayDriver.formatRefusalFeature(message)).`as`(message ?: "null").isNull()
        }
    }

    private fun pinnedFile(name: String, body: String) = SltParser.parse(
        name,
        """
        require ducklake

        statement ok
        ATTACH 'ducklake:{TEST_DIR}/pinned.db' AS lake (DATA_PATH '{TEST_DIR}/pinned')

        statement ok
        CREATE TABLE lake.t(ts TIMESTAMP, i INTEGER)

        """.trimIndent() + "\n" + body.trimIndent() + "\n",
    )

    private fun pinnedTo10(engine: ReplayReadEngine? = null) = ReplayDriver(
        engine = engine,
        repoRoot = repoRoot,
        setupFormat = ReplaySetupFormat.DUCKLAKE_1_0,
        executionFormatScope = setOf(ReplaySetupFormat.DUCKLAKE_1_0),
    )

    private fun sentinelStatement(dir: Path) = "COPY (SELECT 1 AS ran) TO '${dir.resolve("sentinel.csv")}' (HEADER)"

    @Test
    fun `a statement refusal halts the file keeps earlier outcomes and never runs the sentinel`(@TempDir dir: Path) {
        val file = pinnedFile(
            "statement.test",
            """
            query I
            SELECT COUNT(*) FROM lake.t
            ----
            0

            query I
            SELECT 1
            ----
            2

            statement ok
            ALTER TABLE lake.t SET PARTITIONED BY (epoch_day(ts))

            query I
            ALTER TABLE lake.t SET PARTITIONED BY (epoch_hour(ts))
            ----

            statement ok
            ${sentinelStatement(dir)}

            query I
            SELECT 1
            ----
            1
            """,
        )
        val result = pinnedTo10().replay(file)

        assertThat(Files.exists(dir.resolve("sentinel.csv"))).`as`("sentinel after the refusal").isFalse()
        assertThat(result.passed).isEqualTo(3) // ATTACH, CREATE, first query
        assertThat(result.failed).singleElement().satisfies({
            assertThat(it.reason).isEqualTo("row 1: expected [2], got [1]")
        })
        assertThat(result.queryCoverage!!.oraclePasses).isEqualTo(1)
        val expected = "format-out-of-scope: catalog pinned at DuckLake 1.0; file requires 1.1 feature " +
            "the epoch_day partition transform at line "
        assertThat(result.skipped).singleElement().satisfies({ assertThat(it.reason).startsWith(expected) })
        assertThat(result.fileSkipReason).isEqualTo(result.skipped.single().reason)
        assertThat(result.haltedMidFile).isTrue()
        assertThat(result.outcomes).hasSize(5)

        val report = CorpusReport(listOf(result))
        assertThat(report.ranFiles).isEmpty()
        assertThat(report.skippedFiles).hasSize(1)
        assertThat(report.summary()).contains("halted mid-file by format scope 1")
    }

    @Test
    fun `a query refusal inside a loop halts without running later iterations or queries`(@TempDir dir: Path) {
        val file = pinnedFile(
            "query-loop.test",
            """
            loop i 0 3

            loop j 0 2

            query I
            SELECT ${'$'}{i} * 0 + ${'$'}{j} * 0
            ----
            0

            onlyif duckdb
            query I
            ALTER TABLE lake.t SET PARTITIONED BY (epoch_hour(ts))
            ----

            statement ok
            ${sentinelStatement(dir)}

            endloop

            endloop

            statement ok
            ${sentinelStatement(dir)}
            """,
        )
        val result = pinnedTo10().replay(file)

        assertThat(Files.exists(dir.resolve("sentinel.csv"))).isFalse()
        assertThat(result.passed).isEqualTo(3) // ATTACH, CREATE, first iteration's SELECT
        assertThat(result.failed).isEmpty()
        assertThat(result.skipped).singleElement().satisfies({
            assertThat(it.reason).contains("file requires 1.1 feature the epoch_hour partition transform")
        })
        assertThat(result.fileSkipReason).startsWith("format-out-of-scope: catalog pinned at DuckLake 1.0")
        assertThat(result.outcomes).hasSize(4)
    }

    @Test
    fun `an expected refusal passes and the file continues`(@TempDir dir: Path) {
        val file = pinnedFile(
            "expected.test",
            """
            statement error
            ALTER TABLE lake.t SET PARTITIONED BY (epoch_day(ts))
            ----
            DuckLake 1.0 does not support the epoch_day partition transform

            statement maybe
            ALTER TABLE lake.t SET PARTITIONED BY (epoch_month(ts))
            ----

            statement ok
            ${sentinelStatement(dir)}
            """,
        )
        val result = pinnedTo10().replay(file)

        assertThat(Files.exists(dir.resolve("sentinel.csv"))).isTrue()
        assertThat(result.fileSkipReason).isNull()
        assertThat(result.failed).isEmpty()
        assertThat(result.skipped).isEmpty()
        assertThat(result.passed).isEqualTo(5)
    }

    @Test
    fun `a refusal masking a different expected error is still out of scope but keeps earlier failures`() {
        val file = pinnedFile(
            "masked.test",
            """
            statement error
            SELECT * FROM lake.missing
            ----
            some other message

            statement error
            ALTER TABLE lake.t SET PARTITIONED BY (epoch_year(ts))
            ----
            Table with name t does not exist

            statement ok
            CREATE TABLE lake.never(i INTEGER)
            """,
        )
        val result = pinnedTo10().replay(file)

        assertThat(result.failed).singleElement().satisfies({ assertThat(it.reason).contains("error mismatch") })
        assertThat(result.skipped).singleElement().satisfies({
            assertThat(it.reason).contains("the epoch_year partition transform")
        })
        assertThat(result.fileSkipReason).isNotNull()
        assertThat(result.outcomes).hasSize(4)
    }

    @Test
    fun `other oracle errors keep failing under the 1_0 scope`(@TempDir dir: Path) {
        val file = pinnedFile(
            "other.test",
            """
            statement ok
            SELECT * FROM lake.missing

            query I
            SELECT * FROM lake.missing
            ----

            statement ok
            ${sentinelStatement(dir)}
            """,
        )
        val result = pinnedTo10().replay(file)

        assertThat(Files.exists(dir.resolve("sentinel.csv"))).isTrue()
        assertThat(result.fileSkipReason).isNull()
        assertThat(result.failed).hasSize(2)
        assertThat(result.skipped).isEmpty()
    }

    @Test
    fun `an unscoped run or a scope admitting 1_1 reports the refusal as a failure`(@TempDir dir: Path) {
        val file = pinnedFile(
            "unscoped.test",
            """
            statement ok
            ALTER TABLE lake.t SET PARTITIONED BY (epoch_day(ts))

            query I
            ALTER TABLE lake.t SET PARTITIONED BY (epoch_hour(ts))
            ----

            statement ok
            ${sentinelStatement(dir)}
            """,
        )
        val drivers = mapOf(
            "unscoped" to ReplayDriver(repoRoot = repoRoot, setupFormat = ReplaySetupFormat.DUCKLAKE_1_0),
            "both" to ReplayDriver(
                repoRoot = repoRoot,
                setupFormat = ReplaySetupFormat.DUCKLAKE_1_0,
                executionFormatScope = setOf(ReplaySetupFormat.DUCKLAKE_1_0, ReplaySetupFormat.DUCKLAKE_1_1),
            ),
        )
        for ((label, driver) in drivers) {
            Files.deleteIfExists(dir.resolve("sentinel.csv"))
            val result = driver.replay(file)
            assertThat(result.fileSkipReason).`as`(label).isNull()
            assertThat(result.skipped).`as`(label).isEmpty()
            assertThat(result.failed).`as`(label).hasSize(2)
            assertThat(result.failed.map { it.reason }).allSatisfy {
                assertThat(it).contains("DuckLake 1.0 does not support the epoch_")
            }
            assertThat(Files.exists(dir.resolve("sentinel.csv"))).`as`("$label sentinel").isTrue()
        }
    }

    @Test
    fun `a native NULL type refusal has the same halt semantics`() {
        val result = pinnedTo10().replay(pinnedFile("null.test", """
            statement ok
            CREATE TABLE lake.nulls AS SELECT NULL AS value

            query I
            SELECT 99
            ----
            99
        """))
        assertThat(result.failed).isEmpty()
        assertThat(result.passed).isEqualTo(2)
        assertThat(result.skipped).singleElement().satisfies({
            assertThat(it.reason).contains("file requires 1.1 feature the NULL type at line")
        })
        assertThat(result.fileSkipReason).isEqualTo(result.skipped.single().reason)
    }

    @Test
    fun `earlier mirror passes and failures survive a later native format halt`() {
        val mirror = RefusalMirror(refusal("the NULL type"))
        val result = pinnedTo10(mirror).replay(pinnedFile("mirrors.test", """
            query I
            SELECT 1
            ----
            1

            query I
            SELECT 2
            ----
            2

            statement ok
            ALTER TABLE lake.t SET PARTITIONED BY (epoch_day(ts))

            query I
            SELECT 1
            ----
            1
        """))
        assertThat(mirror.calls).isEqualTo(2)
        assertThat(result.passed).isEqualTo(3)
        assertThat(result.failed).singleElement().satisfies({
            assertThat(it.reason).startsWith("engine 'refusal-control' errored:")
        })
        assertThat(result.failuresBeforeSkip).isEqualTo(result.failed)
        assertThat(result.skipped).hasSize(1)
        assertThat(result.queryCoverage).isEqualTo(ReplayQueryCoverage(
            engineName = mirror.name, oraclePasses = 2, mirrorAttempts = 2, mirrorPasses = 1, mirrorFailures = 1,
        ))
    }

    @Test
    fun `mirror SQLExceptions with the diagnostic do not halt oracle execution`(@TempDir dir: Path) {
        val mirror = RefusalMirror(refusal("the NULL type"))
        val result = pinnedTo10(mirror).replay(pinnedFile("mirror-only.test", """
            query I
            SELECT 2
            ----
            2

            query I
            SELECT 1
            ----
            1

            statement ok
            ${sentinelStatement(dir)}
        """))
        assertThat(Files.exists(dir.resolve("sentinel.csv"))).isTrue()
        assertThat(result.fileSkipReason).isNull()
        assertThat(result.skipped).isEmpty()
        assertThat(result.failed).hasSize(1)
        assertThat(mirror.calls).isEqualTo(2)
    }

    private class RefusalMirror(private val diagnostic: String) : ReplayReadEngine {
        override val name = "refusal-control"
        var calls = 0
        override fun connect(attachment: OracleAttachment) = Unit
        override fun executeQuery(sql: String): List<List<String?>> {
            calls++
            if (sql == "SELECT 2") throw SQLException(diagnostic)
            return listOf(listOf("1"))
        }
        override fun close() = Unit
    }

    @Test
    fun `SQL binder failures cannot masquerade as an oracle refusal`(@TempDir dir: Path) {
        val diagnostic = refusal("the NULL type")
        for (failure in listOf(SQLException(diagnostic), IllegalStateException(diagnostic))) {
            Files.deleteIfExists(dir.resolve("sentinel.csv"))
            val driver = ReplayDriver(
                repoRoot = repoRoot,
                setupFormat = ReplaySetupFormat.DUCKLAKE_1_0,
                executionFormatScope = setOf(ReplaySetupFormat.DUCKLAKE_1_0),
                oracleSqlBinder = ReplayOracleSqlBinder { sql, _ ->
                    if (sql == "SELECT 2") throw failure
                    sql
                },
            )
            val result = driver.replay(pinnedFile("binder.test", """
                query I
                SELECT 2
                ----
                2

                statement ok
                ${sentinelStatement(dir)}
            """))
            assertThat(result.failed).hasSize(1)
            assertThat(result.skipped).isEmpty()
            assertThat(result.fileSkipReason).isNull()
            assertThat(Files.exists(dir.resolve("sentinel.csv"))).isTrue()
        }
    }

    @Test
    fun `the upstream epoch version test passes its expected refusal then halts at the migrated 1_1 attach`() {
        val root = Path.of(System.getProperty("ducklake.corpus.root"))
        val report = CorpusRunner(
            root,
            setupFormat = ReplaySetupFormat.DUCKLAKE_1_0,
            executionFormatScope = setOf(ReplaySetupFormat.DUCKLAKE_1_0),
        ).run(listOf(root.resolve("partitioning/epoch_version_gate.test")))
        val result = report.files.single()
        assertThat(result.failed).isEmpty()
        assertThat(result.skipped).isEmpty()
        assertThat(result.outcomes.single { it.record?.line == 25 }).isInstanceOf(RecordOutcome.Pass::class.java)
        assertThat(result.outcomes.single { it.record?.line == 37 }).isInstanceOf(RecordOutcome.Pass::class.java)
        assertThat(result.haltedMidFile).isTrue()
        assertThat(result.fileSkipReason)
            .isEqualTo("format-out-of-scope: stored DuckLake 1.1 outside execution scope 1.0 at line 37 ('ducklake')")
        assertThat(result.outcomes).allSatisfy { assertThat(it.record!!.line).isLessThanOrEqualTo(37) }
        assertThat(report.ranFiles).isEmpty()
        assertThat(report.skippedFiles).containsExactly(result)
    }

    @Test
    fun `execution format inspection errors are failures and halt the file`(@TempDir dir: Path) {
        val result = pinnedTo10().replay(pinnedFile("broken-inspection.test", """
            query I
            SELECT 1
            ----
            1

            statement ok
            ATTACH 'ducklake:{TEST_DIR}/broken.db' AS broken (DATA_PATH '{TEST_DIR}/broken');
            ALTER TABLE __ducklake_metadata_broken.ducklake_metadata RENAME TO renamed_metadata

            statement ok
            ${sentinelStatement(dir)}
        """))
        assertThat(result.failed).hasSize(1)
        assertThat(result.skipped).isEmpty()
        assertThat(result.fileSkipReason).startsWith("format-inspection-failed")
        assertThat(Files.exists(dir.resolve("sentinel.csv"))).isFalse()
    }
}
