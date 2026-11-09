package dev.brikk.ducklake.corpus

import dev.brikk.ducklake.slt.SltConditional
import dev.brikk.ducklake.slt.SltConditions
import dev.brikk.ducklake.slt.SltFile
import dev.brikk.ducklake.slt.SltLimitExceeded
import dev.brikk.ducklake.slt.SltLimits
import dev.brikk.ducklake.slt.SltLoop
import dev.brikk.ducklake.slt.SltQuery
import dev.brikk.ducklake.slt.SltRecord
import dev.brikk.ducklake.slt.SltRequire
import dev.brikk.ducklake.slt.SltStatement
import dev.brikk.ducklake.slt.SltTestEnv
import dev.brikk.ducklake.slt.SltUnsupported
import java.sql.SQLException

/**
 * Executes one parsed corpus file against a fresh [DuckDbOracle], producing a
 * [FileResult]. Optionally mirrors lake reads through a [ReplayReadEngine]
 * (live-vs-live comparison); with no engine this is the identity-control mode
 * where the oracle's results are validated against the golden text — which is
 * what proves the parser, templating, and comparator are faithful.
 *
 * Substitution order follows upstream: env/template vars first (`ReplaceKeywords`, at parse
 * time there), then loop bindings outermost-first with env-substituted values
 * (`LoopReplacement`); expected-error text and golden rows are env-substituted only.
 *
 * Skip policy (never fail on the un-runnable):
 *  - unsatisfiable `require` → the rest of the file is skipped with a reason; records already
 *    executed keep their outcomes (see [FileResult])
 *  - [SltUnsupported] anywhere → whole-file skip (running around an unknown construct could
 *    change what the rest of the file tests)
 *  - guarded-out conditional records, and a `<FILE>:` golden that is not on disk → record skip
 */
class ReplayDriver @Suppress("LongParameterList") constructor(
    private val engine: ReplayReadEngine? = null,
    private val repoRoot: java.nio.file.Path? = null,
    /**
     * Moves lake metadata to another backend: maps the DuckLake connection remainder of an
     * ATTACH (the part after `ducklake:`, post template-substitution) to a
     * replacement remainder — e.g. a local `.db` path to
     * `postgres:dbname=corpus_1 host=...` so an external engine can reach the
     * same catalog. Called once per distinct original within a file
     * (memoized: DETACH/re-ATTACH cycles hit the same backend). Null = attach
     * as written (duckdb-local).
     */
    private val metadataRewriter: ((original: String) -> String)? = null,
    /** Max engine mirrors per file (loop-heavy files repeat queries; see [mirrorsThisFile]). */
    private val mirrorCapPerFile: Int = DEFAULT_MIRROR_CAP,
    /** DuckLake format for lakes created without an explicit version; see [ReplaySetupFormat]. */
    private val setupFormat: ReplaySetupFormat? = null,
    /**
     * Mirror only lakes whose STORED format belongs to these formats (checked after each successful ATTACH in the
     * oracle); others are measured mirror skips `format-out-of-scope:<version>`. Null mirrors every format.
     */
    private val mirrorFormatScope: Set<ReplaySetupFormat>? = null,
    /** Which attaches [metadataRewriter] moves to the backend; see [MetadataRewriteScope]. */
    private val metadataRewriteScope: MetadataRewriteScope = MetadataRewriteScope.ALL_ATTACHES,
    /** Optional backend adaptation of oracle SQL; see [ReplayOracleSqlBinder]. Null executes SQL as substituted. */
    private val oracleSqlBinder: ReplayOracleSqlBinder? = null,
    /**
     * Execute only lakes whose STORED format belongs to these formats. After a successful ATTACH whose positively
     * read global version is outside the scope, the rest of the file is halted (`format-out-of-scope: …`): its
     * remaining SQL never runs, earlier outcomes and failures stand, and the file never counts as ran-to-end.
     * Inspection errors fail the ATTACH record loudly. Null executes every format (default).
     *
     * A scope of exactly 1.0 also halts the file when a statement or query that would otherwise fail is refused
     * by DuckDB because the pinned 1.0 catalog lacks a 1.1 feature; the refusing record is a skip naming the
     * feature. A refusal that satisfies `statement error`/`maybe` passes and the file continues.
     */
    private val executionFormatScope: Set<ReplaySetupFormat>? = null,
) {

    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        engine: ReplayReadEngine? = null,
        repoRoot: java.nio.file.Path? = null,
        metadataRewriter: ((original: String) -> String)? = null,
        mirrorCapPerFile: Int = DEFAULT_MIRROR_CAP,
        setupFormat: ReplaySetupFormat? = null,
    ) : this(engine, repoRoot, metadataRewriter, mirrorCapPerFile, setupFormat, null)

    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        engine: ReplayReadEngine? = null,
        repoRoot: java.nio.file.Path? = null,
        metadataRewriter: ((original: String) -> String)? = null,
        mirrorCapPerFile: Int = DEFAULT_MIRROR_CAP,
    ) : this(engine, repoRoot, metadataRewriter, mirrorCapPerFile, null, null)

    companion object {
        const val DEFAULT_MIRROR_CAP: Int = 40

        private val TXN_BEGIN = Regex("^\\s*BEGIN\\b", RegexOption.IGNORE_CASE)
        private val TXN_END = Regex("^\\s*(COMMIT|ROLLBACK|ABORT)\\b", RegexOption.IGNORE_CASE)
        private const val REGEX_PREFIX = "<REGEX>:"
        private const val NOT_REGEX_PREFIX = "<!REGEX>:"

        /** Upstream `always_fail_error_messages`: errors a `statement error`/`maybe` never accepts. */
        val ALWAYS_FAIL_ERROR_MESSAGES: Set<String> = setOf("differs from original result!", "INTERNAL")

        // Match DuckDB's own format-version refusal, not a heuristic about connector capabilities.
        private val FORMAT_REFUSAL = Regex(
            "Invalid Input Error: DuckLake 1\\.0 does not support (.+) - attach with AUTOMATIC_MIGRATION set to " +
                "TRUE to migrate the catalog to a newer version",
        )

        /** The 1.1 feature named by a pinned-1.0 refusal's first line, verbatim; null for any other error. */
        internal fun formatRefusalFeature(message: String?): String? =
            message?.lineSequence()?.firstOrNull()?.let { FORMAT_REFUSAL.matchEntire(it)?.groupValues?.get(1) }
    }

    fun replay(file: SltFile): FileResult = replay(file, ReplayProgress(engine?.name))

    internal fun replay(file: SltFile, progress: ReplayProgress): FileResult {
        this.progress = progress
        progress.checkActive()
        // Public model constructors can bypass the parser; validate before recursive scans or IO.
        try { SltLimits.validate(file) }
        catch (e: SltLimitExceeded) { return progress.fileResult(file.path, "RESOURCE LIMIT: ${e.message}") }
        val unsupported = findUnsupported(file.records)
        if (unsupported != null) {
            val reason = "unsupported construct '${unsupported.directive}' at line ${unsupported.line}"
            return progress.fileResult(file.path, reason)
        }
        return try {
            DuckDbOracle(repoRoot = repoRoot, setupFormat = setupFormat).use { oracle ->
                labelResults.clear()
                attachments = ReplayAttachmentState(metadataRewriter, metadataRewriteScope) {
                    oracle.envValue("DUCKLAKE_CONNECTION")
                }
                openTransactions.clear()
                mirrorsThisFile = 0
                formatHalt = null
                val halted = executeAll(file.records, oracle, emptyList(), progress)
                progress.fileResult(file.path, halted)
            }
        } catch (e: SltLimitExceeded) {
            // Dynamic env expansion can exhaust its budget later; keep every completed outcome.
            progress.fileResult(file.path, "RESOURCE LIMIT: ${e.message}")
        }
    }

    private var progress = ReplayProgress()

    /** Result hash per label (upstream `hash_label_map`), per replayed file. */
    private data class LabeledResult(val hash: String, val columns: Int)
    private val labelResults = mutableMapOf<String, LabeledResult>()

    private var attachments = ReplayAttachmentState(metadataRewriter)

    /**
     * Connections (by label, null = root) with an open oracle transaction.
     * Queries inside one see the oracle's UNCOMMITTED state; the engine reads
     * committed state — divergence there is correct isolation, so no query
     * is mirrored until COMMIT/ROLLBACK.
     */
    private val openTransactions = mutableSetOf<String?>()

    /**
     * Engine mirrors executed for the current file. Loop-heavy corpus files
     * repeat the same query hundreds of times; the oracle validates every
     * iteration against golden text, but mirroring each one through an
     * external engine multiplies runtime for no additional signal. The cap
     * samples the first N mirrors per file.
     */
    private var mirrorsThisFile = 0

    private var formatHalt: String? = null

    private fun findUnsupported(records: List<SltRecord>): SltUnsupported? {
        for (r in records) {
            when (r) {
                is SltUnsupported -> return r
                is SltLoop -> findUnsupported(r.body)?.let { return it }
                is SltConditional -> findUnsupported(listOf(r.record))?.let { return it }
                else -> {}
            }
        }
        return null
    }

    /**
     * Executes records in order. Returns a file-skip reason when a `require`
     * is unsatisfiable — upstream `SKIP_TEST`s at that point while streaming the
     * file (`sqllogic_test_runner.cpp:1084-1091`), so the remainder is skipped but
     * everything already appended to [outcomes] stands — null otherwise.
     */
    private fun executeAll(
        records: List<SltRecord>,
        oracle: DuckDbOracle,
        bindings: List<Pair<String, String>>,
        outcomes: ReplayProgress,
    ): String? {
        for (record in records) {
            progress.checkActive()
            val halted = execute(record, oracle, bindings, outcomes)
            if (halted != null) return halted
        }
        return null
    }

    /** Executes one record; returns the reason the rest of the file is skipped, or null to continue. */
    private fun execute(
        record: SltRecord,
        oracle: DuckDbOracle,
        bindings: List<Pair<String, String>>,
        outcomes: ReplayProgress,
    ): String? = when (record) {
        is SltRequire -> oracle.require(record.requirement)?.let { miss -> "require ${record.requirement}: $miss" }
        is SltTestEnv -> {
            oracle.defineEnv(record.name, bindLoops(record.value, bindings, oracle))
            null
        }
        is SltStatement -> {
            outcomes += runStatement(record, oracle, bindings)
            formatHalt
        }
        is SltQuery -> {
            outcomes += runQuery(record, oracle, bindings)
            formatHalt
        }
        is SltLoop -> record.values.firstNotNullOfOrNull { v ->
            executeAll(record.body, oracle, bindings + (record.variable to v), outcomes)
        }
        is SltConditional -> executeConditional(record, oracle, bindings, outcomes)
        is SltUnsupported -> error("unsupported records are filtered before execution")
    }

    /**
     * Two condition dialects: `skipif/onlyif <engine>` (oracle is duckdb) and
     * `skipif/onlyif var=value` over loop bindings.
     */
    private fun executeConditional(
        record: SltConditional,
        oracle: DuckDbOracle,
        bindings: List<Pair<String, String>>,
        outcomes: ReplayProgress,
    ): String? {
        oracle.textBudget.inspect(record.engine)
        // Guard lookup is innermost-wins, while SQL replacement below retains every frame.
        val run = SltConditions.shouldRun(record.engine, "duckdb", bindings.toMap(), record.skipIf)
        if (run) {
            return executeAll(listOf(record.record), oracle, bindings, outcomes)
        }
        outcomes += RecordOutcome.Skip(record.record, "${if (record.skipIf) "skipif" else "onlyif"} ${record.engine}")
        return null
    }

    /** Upstream order: `ReplaceKeywords` (env, TEST_DIR, UUID) first, then `LoopReplacement`. */
    private fun substituteAll(text: String, bindings: List<Pair<String, String>>, oracle: DuckDbOracle): String =
        bindLoops(oracle.substitute(text), bindings, oracle)

    /**
     * `LoopReplacement` / `ReplaceLoopIterator` (`sqllogic_test_runner.cpp:198-235`): active loops
     * outermost-first, retaining duplicate iterator names; each value is env-substituted before insertion; `${it}` then
     * `{it}` are replaced literally. A comma iterator `a,b` bound to `1,x` binds `a`→`1`, `b`→`x`
     * (the parser guarantees equal arity for raw values; env substitution could still break it,
     * which upstream `FAIL`s on — here it escapes [replay] and the runner reports a CRASH file).
     */
    private fun bindLoops(text: String, bindings: List<Pair<String, String>>, oracle: DuckDbOracle): String {
        var s = text
        for ((iterator, rawValue) in bindings) {
            val names = SltLimits.commaParts(iterator)
            val value = oracle.substitute(rawValue)
            val values = if (names.size == 1) listOf(value) else SltLimits.commaParts(value)
            check(names.size == values.size) {
                "foreach loop: number of commas in loop iterator ($iterator) does not match number of commas in " +
                    "replacement ($value)"
            }
            for (i in names.indices) {
                s = oracle.textBudget.replace(s, "\${${names[i]}}", values[i])
                s = oracle.textBudget.replace(s, "{${names[i]}}", values[i])
            }
        }
        return s
    }

    private fun runStatement(
        record: SltStatement,
        oracle: DuckDbOracle,
        bindings: List<Pair<String, String>>,
    ): RecordOutcome {
        val substituted = substituteAll(record.sql, bindings, oracle)
        val prepared = attachments.prepare(substituted)
        val sql = bindOracleSql(prepared.sql, record.connection)
        progress.checkActive()
        val conn = oracle.connection(record.connection)
        try {
            conn.createStatement().use { it.execute(sql) }
        } catch (e: SQLException) {
            val outcome = statementErrored(record, e, oracle)
            if (outcome is RecordOutcome.Pass) return outcome
            return formatRefusalHalt(record, e) ?: outcome
        }
        progress.checkActive()
        trackTransaction(sql, record.connection)
        return executionScopeHalt(record, prepared, conn) ?: recordAttachment(record, prepared, conn)
    }

    /** After a successful statement: registers an ATTACH and connects the mirror engine to it. */
    private fun recordAttachment(
        record: SltStatement, prepared: ReplayAttachmentState.PreparedSql, conn: java.sql.Connection,
    ): RecordOutcome {
        val formatSkipReason = mirrorFormatScope?.let { scope ->
            { attach: ReplayAttachmentState.Attach -> mirrorFormatSkipReason(scope, attach, conn) }
        }
        val pendingAttachment = try {
            attachments.succeeded(prepared, formatSkipReason)
        } catch (e: ReplayFormatInspectionFailed) {
            return RecordOutcome.Fail(record, "mirror format inspection failed: ${e.message}")
        }
        val outcome = statementSucceeded(record)
        if (outcome !is RecordOutcome.Pass || pendingAttachment == null) return outcome
        val mirror = engine ?: return outcome
        return connectMirror(record, mirror, pendingAttachment, outcome)
    }

    private fun connectMirror(
        record: SltStatement,
        mirror: ReplayReadEngine,
        pendingAttachment: OracleAttachment,
        outcome: RecordOutcome.Pass,
    ): RecordOutcome {
        // The oracle already succeeded. Adapter exceptions cannot satisfy its SQL error expectation.
        runCatching { mirror.connect(pendingAttachment) }.getOrElse { failure ->
            progress.checkActive()
            attachments.connectionFailed()
            return RecordOutcome.Fail(record, "engine '${mirror.name}' connect failed: ${firstLine(failure)}")
        }
        progress.checkActive()
        attachments.connectionSucceeded(pendingAttachment)
        return outcome
    }

    private fun bindOracleSql(sql: String, connection: String?): String =
        oracleSqlBinder?.bind(sql, ReplayOracleSqlContext(connection, attachments.lakes())) ?: sql

    /**
     * Applies [executionFormatScope] to a successful ATTACH: returns the record's outcome when the file must halt
     * (an expectation failure is kept, never swallowed), null to continue.
     */
    private fun executionScopeHalt(
        record: SltStatement, prepared: ReplayAttachmentState.PreparedSql, conn: java.sql.Connection,
    ): RecordOutcome? {
        val scope = executionFormatScope ?: return null
        val attach = prepared.attach ?: return null
        val outcome = statementSucceeded(record)
        val version = try {
            storedVersion(attach, conn)
        } catch (e: ReplayFormatInspectionFailed) {
            formatHalt = "format-inspection-failed at line ${record.line}: ${e.message}"
            return outcome as? RecordOutcome.Fail
                ?: RecordOutcome.Fail(record, "execution format inspection failed: ${e.message}")
        }
        if (scope.any { version in it.storedVersions }) return null
        formatHalt = "format-out-of-scope: stored DuckLake $version outside execution scope " +
            "${scope.joinToString("/") { it.version }} at line ${record.line} ('${attach.attachment.catalogAlias}')"
        return outcome
    }

    private fun formatRefusalHalt(record: SltRecord, e: SQLException): RecordOutcome.Skip? {
        val scope = executionFormatScope ?: return null
        if (scope != setOf(ReplaySetupFormat.DUCKLAKE_1_0)) return null
        val feature = formatRefusalFeature(e.message) ?: return null
        val reason = "format-out-of-scope: catalog pinned at DuckLake 1.0; file requires 1.1 feature $feature " +
            "at line ${record.line}"
        formatHalt = reason
        return RecordOutcome.Skip(record, reason)
    }

    /** Mirror scope: a measured skip reason only for a positively observed out-of-scope stored format. */
    private fun mirrorFormatSkipReason(
        scope: Set<ReplaySetupFormat>,
        attach: ReplayAttachmentState.Attach,
        conn: java.sql.Connection,
    ): String? {
        val version = storedVersion(attach, conn)
        return if (scope.any { version in it.storedVersions }) null else "format-out-of-scope:$version"
    }

    /**
     * The lake's stored GLOBAL format, read natively in the oracle session that attached it. An inspection error,
     * a missing, NULL or ambiguous version throws [ReplayFormatInspectionFailed] with the real diagnostic.
     */
    private fun storedVersion(attach: ReplayAttachmentState.Attach, conn: java.sql.Connection): String {
        fun quote(name: String) = "\"" + name.replace("\"", "\"\"") + "\""
        val alias = attach.attachment.catalogAlias
        val namespace = listOfNotNull(attach.metadataCatalog, attach.metadataSchema).joinToString(".") { quote(it) }
        val sql = "SELECT value FROM $namespace.ducklake_metadata WHERE key = 'version' AND scope IS NULL LIMIT 2"
        val values = try {
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    buildList<String?> { while (rs.next()) add(rs.getString(1)) }
                }
            }
        } catch (e: SQLException) {
            throw ReplayFormatInspectionFailed("cannot read the stored format of '$alias': ${firstLine(e)}")
        }
        val problem = when {
            values.isEmpty() -> "missing"
            values.size > 1 -> "ambiguous (multiple global version rows)"
            values[0] == null -> "NULL"
            else -> null
        }
        if (problem != null) throw ReplayFormatInspectionFailed("stored format of '$alias' is $problem")
        return requireNotNull(values[0])
    }

    /** `statement ok` and `statement maybe` accept success; `statement error` must fail (any message). */
    private fun statementSucceeded(record: SltStatement): RecordOutcome =
        if (record.expectError && !record.mayError) {
            val expectation = record.expectedError?.let { " containing '$it'" } ?: ""
            RecordOutcome.Fail(record, "expected an error$expectation but the statement succeeded")
        } else {
            RecordOutcome.Pass(record)
        }

    /**
     * Upstream `CheckStatementResult` (`result_helper.cpp:296-339`): for `statement error` AND
     * `statement maybe`, an internal error is never acceptable (`always_fail_error_messages`,
     * `:302-305`), and when an expectation is given the message must match it (`:311-331`).
     */
    private fun statementErrored(record: SltStatement, e: SQLException, oracle: DuckDbOracle): RecordOutcome {
        val message = e.message ?: ""
        return when {
            !record.expectError -> RecordOutcome.Fail(record, "unexpected error: ${firstLine(e)}")
            isInternalError(message) ->
                RecordOutcome.Fail(record, "internal error is never an expected error: ${firstLine(e)}")
            errorMatches(record.expectedError, message, oracle) -> RecordOutcome.Pass(record)
            else -> RecordOutcome.Fail(
                record,
                "error mismatch: expected '${record.expectedError}', got: ${firstLine(e)}",
            )
        }
    }

    /** `sqllogic_test_runner.hpp:78` `always_fail_error_messages`. */
    private fun isInternalError(message: String): Boolean =
        ALWAYS_FAIL_ERROR_MESSAGES.any { message.contains(it) }

    /**
     * `result_helper.cpp:311-331`: substring match against the raw AND the env-substituted
     * expectation (never loop-substituted), else `<REGEX>:` / `<!REGEX>:` full-match over the
     * whole error text (`MatchesRegex`, dot matches newline).
     */
    private fun errorMatches(expected: String?, message: String, oracle: DuckDbOracle): Boolean {
        if (expected == null) return true
        if (message.contains(expected) || message.contains(oracle.substitute(expected))) return true
        return when {
            expected.startsWith(REGEX_PREFIX) ->
                Regex(expected.removePrefix(REGEX_PREFIX), RegexOption.DOT_MATCHES_ALL).matches(message)
            expected.startsWith(NOT_REGEX_PREFIX) ->
                !Regex(expected.removePrefix(NOT_REGEX_PREFIX), RegexOption.DOT_MATCHES_ALL).matches(message)
            else -> false
        }
    }

    private fun runQuery(
        record: SltQuery,
        oracle: DuckDbOracle,
        bindings: List<Pair<String, String>>,
    ): RecordOutcome {
        val sql = substituteAll(record.sql, bindings, oracle)
        // runCatching: unchecked escapes happen too (e.g. the JDBC driver throws
        // DateTimeException on TIME '24:00:00'); a record failure must never
        // abort the corpus.
        val actual = runCatching {
            val conn = oracle.connection(record.connection)
            val boundSql = bindOracleSql(sql, record.connection)
            try {
                executeQuerySql(conn, boundSql)
            } catch (e: SQLException) {
                return formatRefusalHalt(record, e) ?: RecordOutcome.Fail(record, "query errored: ${firstLine(e)}")
            }
        }.getOrElse { e -> return RecordOutcome.Fail(record, "query errored: ${firstLine(e)}") }
        return checkQueryResult(record, sql, actual, oracle, bindings)
    }

    private fun checkQueryResult(
        record: SltQuery,
        sql: String,
        actual: QueryResult,
        oracle: DuckDbOracle,
        bindings: List<Pair<String, String>>,
    ): RecordOutcome {
        val outcome = shapeFailure(record, actual) ?: oracleOutcome(record, oracle, bindings, actual)
        if (outcome !is RecordOutcome.Pass) return outcome
        progress.oraclePassed()
        val mirror = engine ?: return outcome
        return mirrorQuery(record, sql, actual, oracle, mirror, outcome)
    }

    private fun shapeFailure(record: SltQuery, actual: QueryResult): RecordOutcome? = when {
        !actual.noResult -> GoldenComparator.shapeMismatch(record, actual.rows, actual.types)
            ?.let { RecordOutcome.Fail(record, it.detail) }
        record.label == null && record.types.length != 1 ->
            RecordOutcome.Fail(record, "non-result column count: a command requires one placeholder type letter")
        else -> null
    }

    /** The outcome of checking the oracle's result against the label's first result or the golden rows. */
    private fun oracleOutcome(
        record: SltQuery,
        oracle: DuckDbOracle,
        bindings: List<Pair<String, String>>,
        actual: QueryResult,
    ): RecordOutcome {
        progress.checkActive()
        val label = record.label
        return if (label != null) {
            labeledOutcome(record, label, actual)
        } else {
            goldenOutcome(record, oracle, bindings, actual)
        }
    }

    /** Runs the query on the mirror engine unless its acceptance gate skips it. */
    private fun mirrorQuery(
        record: SltQuery,
        sql: String,
        actual: QueryResult,
        oracle: DuckDbOracle,
        mirror: ReplayReadEngine,
        oraclePass: RecordOutcome.Pass,
    ): RecordOutcome {
        progress.checkActive()
        val reason = runCatching { mirrorSkipReason(record, sql, mirror) }.getOrElse { e ->
            progress.checkActive()
            progress.mirrorGateFailed()
            return RecordOutcome.Fail(record, "engine '${mirror.name}' acceptance failed: ${firstLine(e)}")
        }
        if (reason != null) {
            progress.mirrorSkipped(reason)
            return oraclePass // This Pass reflects the oracle/golden check only; the engine was not run.
        }
        mirrorsThisFile++
        progress.checkActive()
        progress.mirrorAttempted()
        return mirrorOutcome(mirror, record, sql, actual, oracle.connection(record.connection))
            .also(progress::mirrorCompleted)
    }

    private data class QueryResult(
        val rows: List<List<String?>>,
        val types: List<String>,
        val noResult: Boolean = false,
    )

    private fun executeQuerySql(conn: java.sql.Connection, sql: String): QueryResult {
        return conn.createStatement().use { st ->
            // Keep direct execution: preparing can bind side-effecting table functions twice.
            // The JDBC outcome, not SQL spelling or column aliases, distinguishes RETURNING
            // (including empty typed results), changed-row counts, and genuine no-result commands.
            if (st.execute(sql)) {
                st.resultSet.use { rs ->
                    val types = (1..rs.metaData.columnCount).map { rs.metaData.getColumnTypeName(it) }
                    QueryResult(GoldenComparator.readRows(rs), types)
                }
            } else {
                val count = st.largeUpdateCount
                if (count >= 0) QueryResult(listOf(listOf(count.toString())), listOf("BIGINT"))
                else QueryResult(emptyList(), emptyList(), noResult = true)
            }
        }
    }

    /**
     * Labelled query (`result_helper.cpp:86-87, 250-263`): upstream switches to hash comparison —
     * the first occurrence of a label stores its result hash, later ones must reproduce it — and
     * any golden rows written under the query are IGNORED (only an explicit
     * `N values hashing to …` golden is still checked, `:264-269`).
     */
    private fun labeledOutcome(record: SltQuery, label: String, actual: QueryResult): RecordOutcome {
        val hash = try {
            GoldenComparator.resultHash(record, actual.rows, actual.types)
        } catch (e: IllegalArgumentException) {
            return RecordOutcome.Fail(record, "could not hash labeled result '$label': ${firstLine(e)}")
        }
        val columns = actual.types.size
        val stored = labelResults.putIfAbsent(label, LabeledResult(hash, columns))
        return when {
            stored != null && stored.columns != columns -> RecordOutcome.Fail(
                record,
                "labeled result '$label' column count changed: ${stored.columns} vs $columns",
            )
            stored != null && stored.hash != hash -> RecordOutcome.Fail(
                record,
                "labeled result '$label' diverged from first occurrence: ${stored.hash} vs $hash",
            )
            !GoldenComparator.isHashGolden(record) -> RecordOutcome.Pass(record)
            else -> comparisonOutcome(record, GoldenComparator.compare(record, actual.rows, actual.types))
        }
    }

    private fun comparisonOutcome(record: SltQuery, comparison: GoldenComparator.Comparison): RecordOutcome =
        when (comparison) {
            is GoldenComparator.Comparison.Match -> RecordOutcome.Pass(record)
            is GoldenComparator.Comparison.Mismatch -> RecordOutcome.Fail(record, comparison.detail)
            is GoldenComparator.Comparison.Unsupported -> RecordOutcome.Skip(record, comparison.reason)
        }

    private fun goldenOutcome(
        record: SltQuery,
        oracle: DuckDbOracle,
        bindings: List<Pair<String, String>>,
        actual: QueryResult,
    ): RecordOutcome {
        val effective =
            try {
                resolveExpected(record, oracle, bindings, actual.rows)
            } catch (e: DuckDbOracle.GoldenFileMissing) {
                // An environment gap (e.g. the `duckdb` submodule the tpch answers live in), not a mismatch.
                return RecordOutcome.Skip(record, e.message ?: "golden file missing")
            } catch (e: SQLException) {
                return RecordOutcome.Fail(record, "could not read golden CSV: ${firstLine(e)}")
            }
        if (actual.noResult && effective.expected.isEmpty()) return RecordOutcome.Pass(record)
        // No native schema is invented for JDBC's NOTHING return. Only an empty expectation
        // (or its zero-value hash) may accept it; empty SELECTs always take typed comparison.
        val comparable = if (actual.noResult) effective.copy(types = "") else effective
        return comparisonOutcome(
            record,
            GoldenComparator.compare(comparable, actual.rows, actual.types, oracle::substitute),
        )
    }

    /**
     * The rows to compare against. A `<FILE>:path` golden (`result_helper.cpp:111-122`) has its
     * path env-substituted THEN loop-substituted and the rows loaded from the CSV
     * ([DuckDbOracle.loadGoldenCsv]); inline golden text is env-substituted only — upstream
     * compares each cell raw and `ReplaceKeywords`-substituted (`CompareValues`, `:496`), never
     * loop-substituted.
     */
    private fun resolveExpected(
        record: SltQuery,
        oracle: DuckDbOracle,
        bindings: List<Pair<String, String>>,
        actual: List<List<String?>>,
    ): SltQuery {
        val goldenFile = record.goldenFile ?: return record
        val path = substituteAll(goldenFile.path, bindings, oracle)
        val columnCount = actual.firstOrNull()?.size ?: record.types.length
        val rows = oracle.loadGoldenCsv(path, columnCount)
        return record.copy(expected = rows.map { it.joinToString("\t") }, goldenFile = null)
    }

    /**
     * Why a query is not mirrored: attachment state is per-file — never mirror against a
     * previous file's catalog, a pinned attach, an un-rewritten lake, inside
     * an open oracle transaction (uncommitted state is invisible to the
     * engine by design), past the per-file cap, or SQL the engine rejects.
     */
    private fun mirrorSkipReason(record: SltQuery, sql: String, mirror: ReplayReadEngine): String? =
        when {
            !attachments.connected -> attachments.unavailableReason
            record.connection in openTransactions -> "transaction-open"
            mirrorsThisFile >= mirrorCapPerFile -> "mirror-cap"
            !mirror.accepts(sql) -> "dialect-rejected"
            else -> null
        }

    /** Live-vs-live mirror through the engine. */
    private fun mirrorOutcome(
        engine: ReplayReadEngine,
        record: SltQuery,
        sql: String,
        actual: QueryResult,
        connection: java.sql.Connection,
    ): RecordOutcome {
        val result = runCatching {
            GeometryNormalizer.normalizeRows(connection, actual.types, engine.executeQuery(sql))
        }
        val error = result.exceptionOrNull()
        if (error is ReplayEngineSkip) {
            return RecordOutcome.Skip(record, "engine '${engine.name}': ${error.reason}")
        }
        if (error != null) {
            return RecordOutcome.Fail(record, "engine '${engine.name}' errored: ${firstLine(error)}")
        }
        val engineRows = result.getOrThrow()
        val oracleRows = actual.rows
        // A multiset of structured nullable rows preserves NULL, empty text, cell boundaries and
        // duplicate counts. Golden tokens and delimiter-based serialization are intentionally absent.
        return if (engineRows.groupingBy { it }.eachCount() == oracleRows.groupingBy { it }.eachCount()) {
            RecordOutcome.Pass(record)
        } else {
            RecordOutcome.Fail(
                record,
                "engine '${engine.name}' diverged from oracle\n" +
                    "  oracle (head): ${oracleRows.take(3)}\n" +
                    "  engine (head): ${engineRows.take(3)}",
            )
        }
    }

    private fun trackTransaction(sql: String, connection: String?) {
        when {
            TXN_BEGIN.containsMatchIn(sql) -> openTransactions.add(connection)
            TXN_END.containsMatchIn(sql) -> openTransactions.remove(connection)
        }
    }

    private fun firstLine(e: Throwable): String = e.message?.lineSequence()?.firstOrNull() ?: e.toString()
}

/** The mirror format scope could not positively determine an attached lake's stored format. */
internal class ReplayFormatInspectionFailed(message: String) : RuntimeException(message)
