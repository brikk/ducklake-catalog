package dev.brikk.ducklake.corpus

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

/** Corpus goldens validate the oracle before adapter comparisons; extension availability is a prerequisite. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestIdentityControl {

    private val corpusRoot: Path =
        Path.of(
            System.getProperty("ducklake.corpus.root")
                ?: "ducklake/test/sql",
        )

    /**
     * Per-file curated skips with reasons — the long-tail curation surface. Keep reasons precise; every entry is a
     * candidate future fix.
     */
    private val skipList: Map<String, String> =
        mapOf(
            "add_files/add_files_json_without_extension.test" to
                "official 2.0 binaries statically load JSON; unloaded-JSON precondition is unavailable. " +
                    ("TestShippingCorpusCapabilities preserves the original failure and " +
                        "verifies every remaining import check")
        )

    companion object {
        @JvmStatic
        @BeforeAll
        fun requireDucklakeExtension() {
            val ok =
                runCatching {
                    DriverManager.getConnection("jdbc:duckdb:").use { c ->
                        c.createStatement().use {
                            it.execute("INSTALL ducklake")
                            it.execute("LOAD ducklake")
                        }
                    }
                }.isSuccess
            assumeTrue(ok, "ducklake extension not installable (network?) — skipping identity control")
        }
    }

    @Test
    fun `corpus replays clean against golden text`() {
        assumeTrue(Files.isDirectory(corpusRoot), "corpus submodule not initialized at $corpusRoot")
        val runner = CorpusRunner(corpusRoot, skipList)
        // Default: the proven starter set. `-Dducklake.corpus.dirs=all` runs everything;
        // a comma list selects specific corpus subdirectories.
        val dirsProp = System.getProperty("ducklake.corpus.dirs", "general,catalog,comments,time_travel,view,metadata")
        val files =
            if (dirsProp == "all") {
                runner.discover()
            } else {
                dirsProp.split(',').flatMap { runner.discover(it.trim()) }
            }
        assertThat(files).isNotEmpty()

        val report = runner.run(files)
        println(report.summary(maxFailures = 60))

        // duckdb-java#448 is an upstream watch, not a release gate. Still execute
        // and report each affected record; never substitute a value or skip a file.
        val unexpected = report.failures.filterNot { (file, failure) ->
            knownEndOfDayFailure(file.path, failure.record.line, failure.reason)
        }
        assertThat(unexpected)
            .withFailMessage { "corpus identity failures:\n" + report.summary(maxFailures = 60) }
            .isEmpty()
        assertThat(report.crashes)
            .withFailMessage { "corpus harness crashes:\n" + report.summary(maxFailures = 60) }
            .isEmpty()
        // Guard against silently skipping everything.
        assertThat(report.totalPassed).isGreaterThan(100)
    }

    private fun knownEndOfDayFailure(path: String, line: Int, reason: String): Boolean {
        val column = when {
            path == "data_inlining/data_inlining_types.test" && line in setOf(36, 46, 53) -> 10
            path == "types/all_types.test" && line in setOf(32, 42, 49) -> 11
            else -> return false
        }
        return reason == "query errored: JDBC cell conversion failed at row 2, column $column (TIME): NanoOfDay=86400000000000"
    }

    @Test
    fun `upstream watch does not excuse other conversion errors or changed coordinates`() {
        val reason = "query errored: JDBC cell conversion failed at row 2, column 11 (TIME): NanoOfDay=86400000000000"
        val path = "types/all_types.test"
        assertThat(knownEndOfDayFailure(path, 32, reason)).isTrue()
        assertThat(knownEndOfDayFailure(path, 33, reason)).isFalse()
        assertThat(knownEndOfDayFailure("other/all_types.test", 32, reason)).isFalse()
        assertThat(knownEndOfDayFailure(path, 32, reason.substringBefore(": NanoOfDay"))).isFalse()
        assertThat(knownEndOfDayFailure(path, 32, reason.replace("column 11", "column 10"))).isFalse()
        assertThat(knownEndOfDayFailure(path, 32, reason.replace("86400000000000", "86400000000001"))).isFalse()
    }
}
