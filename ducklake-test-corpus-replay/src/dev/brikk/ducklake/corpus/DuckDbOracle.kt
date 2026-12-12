package dev.brikk.ducklake.corpus

import dev.brikk.ducklake.slt.SltExpansionBudget
import org.duckdb.DuckDBConnection
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

/**
 * The oracle: an embedded DuckDB session that executes corpus files verbatim.
 *
 * One oracle per corpus file. Owns:
 *  - the root JDBC connection plus named connections (`con1`, `con2`, …) via
 *    [DuckDBConnection.duplicate] — same database instance, separate sessions
 *    (what the upstream harness does for its concurrent-connection tests);
 *  - template-variable state: `{TEST_DIR}` / `${TEST_DIR}` / `__TEST_DIR__`
 *    map to a per-file temp dir, `{UUID}` is fresh per occurrence, and
 *    `test-env` definitions accumulate;
 *  - extension requirements (INSTALL/LOAD, first run needs network, cached in
 *    `~/.duckdb` afterwards).
 */
class DuckDbOracle(
    /** Existing parent for a fresh owned child; the supplied directory is never deleted on close. */
    testDirRoot: Path? = null,
    /** The pinned ducklake repo root; corpus SQL references test data as repo-relative `data/...` paths. */
    private val repoRoot: Path? = null,
    /** See [ReplaySetupFormat]; null keeps the native default. */
    private val setupFormat: ReplaySetupFormat? = null,
) : AutoCloseable {

    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(testDirRoot: Path? = null, repoRoot: Path? = null) : this(testDirRoot, repoRoot, null)

    val testDir: Path =
        (if (testDirRoot == null) Files.createTempDirectory("corpus-replay")
        else Files.createTempDirectory(testDirRoot, "corpus-replay-")).toAbsolutePath()

    private val root: DuckDBConnection =
        DriverManager.getConnection("jdbc:duckdb:").unwrap(DuckDBConnection::class.java)
    // JDBC duplicate() copies ClientConfig. A pristine template prevents the root session's
    // later LOCAL settings from leaking into newly named sessions, unlike upstream's Connect().
    private val connectionTemplate: DuckDBConnection = root.duplicate()

    private val connections = mutableMapOf<String, Connection>()
    private val env = mutableMapOf<String, String>()
    private val loaded = mutableSetOf<String>()
    internal val textBudget = SltExpansionBudget()

    init {
        root.createStatement().use { it.execute("SET timezone='UTC'") }
        if (setupFormat != null) {
            // The setting belongs to the extension, so load it first. GLOBAL scope reaches every
            // named connection of this per-file database; a setup failure is never silently ignored.
            try {
                root.createStatement().use {
                    it.execute("INSTALL ducklake")
                    it.execute("LOAD ducklake")
                    it.execute("SET GLOBAL ducklake_default_version = '${setupFormat.version}'")
                }
            } catch (e: SQLException) {
                close()
                val message = "cannot apply DuckLake setup format ${setupFormat.version}: ${e.message}"
                throw IllegalStateException(message, e)
            }
            loaded += "ducklake"
        }
    }

    fun connection(name: String?): Connection =
        if (name == null) {
            root
        } else {
            connections.getOrPut(name) {
                connectionTemplate.duplicate().also { c ->
                    c.createStatement().use { it.execute("SET timezone='UTC'") }
                }
            }
        }

    /**
     * Satisfies a `require` directive (upstream `sqllogic_test_runner.cpp` `CheckRequire`).
     * Returns null when PRESENT or a skip reason when MISSING / not met in this harness:
     *  - `no_alternative_verify` is PRESENT — MISSING only in `DUCKDB_ALTERNATIVE_VERIFY` builds
     *    (`:562-568`), which the release JDBC binary is not;
     *  - `no_extension_autoloading` is MISSING exactly when `autoload_known_extensions` is on
     *    (`:600-604`); the release binary enables it, so this is checked live.
     */
    fun require(requirement: String): String? {
        val req = requirement.substringBefore(' ').trim().lowercase()
        return when (req) {
            "notwindows", "core_functions", "no_alternative_verify" -> null // always true here
            "ducklake", "parquet", "icu", "json", "httpfs" -> installAndLoad(req)
            "no_extension_autoloading" ->
                if (autoloadKnownExtensions()) "setting autoload_known_extensions is enabled" else null
            else -> "unsupported extension requirement '$req'"
        }
    }

    private fun autoloadKnownExtensions(): Boolean =
        root.createStatement().use { st ->
            st.executeQuery("SELECT current_setting('autoload_known_extensions')").use { rs ->
                rs.next() && rs.getBoolean(1)
            }
        }

    /**
     * Upstream `TestResultHelper::LoadResultFromFile` (`result_helper.cpp:362-399`): a `<FILE>:`
     * golden is a `|`-separated CSV WITH header, read with every column typed VARCHAR
     * (`read_csv(..., header=1, sep='|', columns=STRUCT_PACK(<result names> := VARCHAR),
     * auto_detect=false)`), each value then rendered with `Value::ToString()` — so an empty field
     * is NULL and renders `NULL`. Column names only shape the struct; [columnCount] is what matters.
     * Relative [path]s resolve against the repo root (upstream runs from the ducklake checkout).
     */
    fun loadGoldenCsv(path: String, columnCount: Int): List<List<String>> {
        val resolved = Path.of(path).let { if (it.isAbsolute || repoRoot == null) it else repoRoot.resolve(it) }
        if (!Files.isRegularFile(resolved)) {
            throw GoldenFileMissing("golden file not found: $resolved")
        }
        val columns = (0 until columnCount).joinToString(", ") { "'c$it': 'VARCHAR'" }
        val sql =
            "SELECT * FROM read_csv('${resolved.toString().replace("'", "''")}', header=1, sep='|', " +
                "columns={$columns}, auto_detect=false)"
        return root.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                val rows = mutableListOf<List<String>>()
                while (rs.next()) {
                    rows += (1..columnCount).map { rs.getString(it) ?: "NULL" }
                }
                rows
            }
        }
    }

    /**
     * A `<FILE>:` golden that is not on disk — an environment gap (e.g. the `duckdb` submodule), not a
     * result mismatch.
     */
    class GoldenFileMissing(message: String) : RuntimeException(message)

    private fun installAndLoad(extension: String): String? {
        if (extension in loaded) return null
        return try {
            root.createStatement().use {
                it.execute("INSTALL $extension")
                it.execute("LOAD $extension")
            }
            loaded += extension
            null
        } catch (e: SQLException) {
            "cannot INSTALL/LOAD '$extension': ${e.message?.lineSequence()?.firstOrNull()}"
        }
    }

    internal fun envValue(name: String): String? = env[name]

    fun defineEnv(name: String, value: String) {
        env[name] = substitute(value)
    }

    /** Applies template substitution: env vars, TEST_DIR forms, per-occurrence UUID. */
    fun substitute(text: String): String {
        var s = textBudget.replace(text, "__TEST_DIR__", testDir.toString())
        // Repo-relative test-data references (read_parquet('data/...'),
        // ducklake_add_data_files(..., 'data/...')): upstream's harness runs
        // from the repo root; we resolve against the pinned submodule.
        if (repoRoot != null) {
            // DuckLake 2.0.1 probes both a DuckDB checkout and an extension build with
            // a DuckDB submodule. Resolve the two build-relative fixture roots exactly
            // like their repo-relative equivalents, without needing a native build tree.
            s = textBudget.replace(s, "'{BUILD_DIR}/../../data/", "'data/")
            s = textBudget.replace(s, "'{BUILD_DIR}/../../duckdb/data/", "'duckdb/data/")
            s = textBudget.replace(s, "'data/", "'${repoRoot.resolve("data")}/")
            val duckdbRoot = System.getProperty("ducklake.corpus.duckdb.root")?.let(Path::of)
                ?: repoRoot.resolve("duckdb")
            s = textBudget.replace(s, "'duckdb/data/", "'${duckdbRoot.resolve("data")}/")
        }
        // ${NAME} and {NAME} forms; UUID is fresh per occurrence.
        val pattern = Regex("\\$?\\{([A-Za-z_][A-Za-z0-9_]*)}")
        s = textBudget.replace(s, pattern) { m ->
            when (val name = m.groupValues[1]) {
                "TEST_DIR" -> testDir.toString()
                "UUID" -> UUID.randomUUID().toString()
                else -> env[name] ?: m.value // unknown vars stay literal
            }
        }
        return s
    }

    override fun close() {
        connections.values.forEach { runCatching { it.close() } }
        runCatching { connectionTemplate.close() }
        runCatching { root.close() }
        runCatching {
            // walkFileTree does not follow symbolic links by default, including a replaced root.
            // Only the child allocated by this instance is owned; never fall back to its parent.
            Files.walkFileTree(testDir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}
