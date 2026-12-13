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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.HexFormat

/**
 * Bounded reads over `ducklake_files_scheduled_for_deletion` (age-eligible batches, age-eligible
 * keyset pages, and full-queue ownership pages) plus shared exact-byte, Unicode-length, and
 * MySQL boolean-flag validation helpers.
 */
internal class JdbcDucklakeScheduledFileQueries(
    private val dsl: DSLContext,
    private val metadata: MetadataQuery,
    private val oncePerReadSession: ((Any, () -> Unit) -> Unit)? = null,
) {
    fun listScheduledFileBatch(olderThan: Instant, limit: Int): List<DucklakeScheduledFileEntry> {
        CleanupCodec.validateLimit(limit)
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        val path = DSL.substring(sched.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        val flag = CleanupCodec.flagProjection(dsl, sched.PATH_IS_RELATIVE, "path_is_relative_flag")
        val cutoffBind = CleanupCodec.timestampBind(CleanupCodec.scheduledCutoff(olderThan))
        val query = dsl.select(sched.DATA_FILE_ID, path, flag, sched.SCHEDULE_START)
            .from(sched)
            .where(sched.SCHEDULE_START.lt(cutoffBind))
            .orderBy(
                sched.SCHEDULE_START,
                sched.DATA_FILE_ID,
                CleanupCodec.exactPathBytes(dsl, sched.PATH),
                flag,
            )
            .limit(limit)
        return metadata.fetch(dsl, query) { row ->
            DucklakeScheduledFileEntry(
                CleanupCodec.validId(row.get(sched.DATA_FILE_ID), "scheduled data_file_id"),
                CleanupCodec.filePath(row.get(path)),
                CleanupCodec.requiredFlag(row, flag, "scheduled path_is_relative"),
                CleanupCodec.required(row.get(sched.SCHEDULE_START), "schedule_start"),
            )
        }
    }

    fun listScheduledFileReferencePage(
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> =
        listScheduledReferencePage(DSL.noCondition(), ScheduledReferenceProbeKey, after, limit)

    fun listProtectedScheduledFileReferencePage(
        olderThan: Instant,
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> {
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        val cutoff = CleanupCodec.scheduledCutoff(olderThan)
        val cutoffBind = CleanupCodec.timestampBind(cutoff)
        val scope = sched.SCHEDULE_START.isNull.or(sched.SCHEDULE_START.ge(cutoffBind))
        return listScheduledReferencePage(scope, ProtectedScheduledReferenceProbeKey(cutoff), after, limit)
    }

    private fun listScheduledReferencePage(
        scope: Condition,
        probeKey: Any,
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> {
        CleanupCodec.validateLimit(limit)
        val afterBytes = after?.let {
            require(it.dataFileId >= 0) { "after.dataFileId must be non-negative" }
            CleanupCodec.validatePathInput(it.path, "after.path")
        }
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        CleanupCodec.runInvalidityProbe(oncePerReadSession, probeKey) {
            checkNoInvalidScheduledRows(scope)
        }
        // Step 1: bound the ID-group window first without reading/hashing paths across the whole queue.
        val groupLimit = if (after == null) limit else limit + 1
        val groupQuery = dsl.selectDistinct(sched.DATA_FILE_ID)
            .from(sched)
            .where(scope)
            .and(after?.let { sched.DATA_FILE_ID.ge(it.dataFileId) } ?: DSL.noCondition())
            .orderBy(sched.DATA_FILE_ID)
            .limit(groupLimit)
        val groupIds = metadata.fetch(dsl, groupQuery) { row ->
            CleanupCodec.validId(row.get(sched.DATA_FILE_ID), "scheduled data_file_id")
        }
        if (groupIds.isEmpty()) return emptyList()
        val window = sched.DATA_FILE_ID.ge(groupIds.first()).and(sched.DATA_FILE_ID.le(groupIds.last()))

        // Step 2: exact UTF-8 bytes + 32-byte SHA-256 tie-breaker ONLY within [minId, maxId].
        val columns = ScheduledProjection(dsl)
        val afterCondition = if (after == null) {
            DSL.noCondition()
        } else {
            val pathAndFlag = pathAndFlagAfterCondition(
                columns, after.path, requireNotNull(afterBytes), after.pathIsRelative,
            )
            sched.DATA_FILE_ID.gt(after.dataFileId)
                .or(sched.DATA_FILE_ID.eq(after.dataFileId).and(pathAndFlag))
        }
        val query = dsl.selectDistinct(
            sched.DATA_FILE_ID, columns.selectedHash, columns.selectedPath, columns.selectedFlag,
        )
            .from(sched)
            .where(scope)
            .and(window)
            .and(afterCondition)
            .orderBy(sched.DATA_FILE_ID, columns.selectedHash, columns.selectedPath, columns.selectedFlag)
            .limit(limit)
        return metadata.fetch(dsl, query) { row ->
            DucklakeScheduledFileReference(
                CleanupCodec.validId(row.get(sched.DATA_FILE_ID), "scheduled data_file_id"),
                CleanupCodec.filePath(
                    CleanupCodec.decodePathBytes(CleanupCodec.required(row.get(columns.selectedPath), "scheduled path")),
                ),
                CleanupCodec.requiredFlag(row, columns.selectedFlag, "scheduled path_is_relative"),
            )
        }
    }

    fun listScheduledFilePage(
        olderThan: Instant,
        after: DucklakeScheduledFileEntry?,
        limit: Int,
    ): List<DucklakeScheduledFileEntry> {
        CleanupCodec.validateLimit(limit)
        val afterBytes = after?.let {
            require(it.dataFileId >= 0) { "after.dataFileId must be non-negative" }
            CleanupCodec.validatePathInput(it.path, "after.path")
        }
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        val cutoff = CleanupCodec.scheduledCutoff(olderThan)
        val cutoffBind = CleanupCodec.timestampBind(cutoff)
        CleanupCodec.runInvalidityProbe(oncePerReadSession, ScheduledPageProbeKey(cutoff)) {
            checkNoInvalidScheduledRows(sched.SCHEDULE_START.lt(cutoffBind))
        }
        // Step 1: bound the (schedule_start, data_file_id) groups before touching or hashing paths.
        val afterTimeBind = after?.let { CleanupCodec.timestampBind(it.scheduleStart) }
        val groupAfter = if (after == null) {
            DSL.noCondition()
        } else {
            sched.SCHEDULE_START.ge(afterTimeBind)
                .and(sched.SCHEDULE_START.gt(afterTimeBind).or(sched.DATA_FILE_ID.ge(after.dataFileId)))
        }
        val groupLimit = if (after == null) limit else limit + 1
        val groupQuery = dsl.selectDistinct(sched.SCHEDULE_START, sched.DATA_FILE_ID)
            .from(sched)
            .where(sched.SCHEDULE_START.lt(cutoffBind))
            .and(groupAfter)
            .orderBy(sched.SCHEDULE_START, sched.DATA_FILE_ID)
            .limit(groupLimit)
        val groups = metadata.fetch(dsl, groupQuery) { row ->
            ScheduledGroup(
                CleanupCodec.required(row.get(sched.SCHEDULE_START), "schedule_start"),
                CleanupCodec.validId(row.get(sched.DATA_FILE_ID), "scheduled data_file_id"),
            )
        }
        if (groups.isEmpty()) return emptyList()
        val minGroup = groups.first()
        val maxGroup = groups.last()
        val minTimeBind = CleanupCodec.timestampBind(minGroup.scheduleStart)
        val maxTimeBind = CleanupCodec.timestampBind(maxGroup.scheduleStart)
        val window = sched.SCHEDULE_START.lt(cutoffBind)
            .and(sched.SCHEDULE_START.ge(minTimeBind))
            .and(sched.SCHEDULE_START.gt(minTimeBind).or(sched.DATA_FILE_ID.ge(minGroup.dataFileId)))
            .and(sched.SCHEDULE_START.le(maxTimeBind))
            .and(sched.SCHEDULE_START.lt(maxTimeBind).or(sched.DATA_FILE_ID.le(maxGroup.dataFileId)))

        // Step 2: exact-byte + SHA-256 tie-breaker ONLY within [minGroup, maxGroup].
        val columns = ScheduledProjection(dsl)
        val afterCondition = if (after == null) {
            DSL.noCondition()
        } else {
            val pathAndFlag = pathAndFlagAfterCondition(
                columns, after.path, requireNotNull(afterBytes), after.pathIsRelative,
            )
            val sameTime = sched.SCHEDULE_START.eq(afterTimeBind)
            sched.SCHEDULE_START.gt(afterTimeBind)
                .or(sameTime.and(sched.DATA_FILE_ID.gt(after.dataFileId)))
                .or(sameTime.and(sched.DATA_FILE_ID.eq(after.dataFileId)).and(pathAndFlag))
        }
        val query = dsl.selectDistinct(
            sched.SCHEDULE_START, sched.DATA_FILE_ID, columns.selectedHash, columns.selectedPath, columns.selectedFlag,
        )
            .from(sched)
            .where(window)
            .and(afterCondition)
            .orderBy(
                sched.SCHEDULE_START, sched.DATA_FILE_ID, columns.selectedHash, columns.selectedPath,
                columns.selectedFlag,
            )
            .limit(limit)
        return metadata.fetch(dsl, query) { row ->
            DucklakeScheduledFileEntry(
                CleanupCodec.validId(row.get(sched.DATA_FILE_ID), "scheduled data_file_id"),
                CleanupCodec.filePath(
                    CleanupCodec.decodePathBytes(CleanupCodec.required(row.get(columns.selectedPath), "scheduled path")),
                ),
                CleanupCodec.requiredFlag(row, columns.selectedFlag, "scheduled path_is_relative"),
                CleanupCodec.required(row.get(sched.SCHEDULE_START), "schedule_start"),
            )
        }
    }

    private fun checkNoInvalidScheduledRows(scope: Condition) {
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        val invalidRow = sched.DATA_FILE_ID.isNull
            .or(sched.DATA_FILE_ID.lt(DSL.inline(0L)))
            .or(sched.PATH.isNull)
            .or(DSL.charLength(sched.PATH).eq(DSL.inline(0)))
            .or(DSL.charLength(sched.PATH).gt(DSL.inline(DucklakeCleanupLimits.MAX_PATH_LENGTH)))
            .or(CleanupCodec.invalidFlagCondition(dsl, sched.PATH_IS_RELATIVE))
        val invalidQuery = dsl.selectOne().from(sched).where(scope).and(invalidRow).limit(1)
        if (metadata.fetch(dsl, invalidQuery) { it.get(0, Int::class.java) }.isNotEmpty()) {
            throw DucklakeCatalogCorruptionException(
                "Invalid or oversized scheduled file reference in cleanup metadata",
            )
        }
    }

    private fun pathAndFlagAfterCondition(
        columns: ScheduledProjection,
        afterPath: String,
        afterBytes: ByteArray,
        afterRelative: Boolean,
    ): Condition {
        val literalPath = CleanupCodec.exactPathLiteralBytes(dsl, afterPath, afterBytes)
        val literalHash = CleanupCodec.exactPathHashLiteral(dsl, afterBytes)
        val sameHash = columns.pathHash.eq(literalHash)
        return columns.pathHash.gt(literalHash)
            .or(sameHash.and(columns.encodedPath.gt(literalPath)))
            .or(
                sameHash.and(columns.encodedPath.eq(literalPath))
                    .and(CleanupCodec.flagGreaterThan(dsl, DUCKLAKE_FILES_SCHEDULED_FOR_DELETION.PATH_IS_RELATIVE, afterRelative)),
            )
    }

    private class ScheduledProjection(dsl: DSLContext) {
        private val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        private val bounded = DSL.substring(sched.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        val encodedPath: Field<ByteArray> = CleanupCodec.exactPathBytes(dsl, bounded)
        val selectedPath: Field<ByteArray> = encodedPath.`as`("encoded_path")
        val pathHash: Field<ByteArray> = CleanupCodec.exactPathHash(dsl, encodedPath)
        val selectedHash: Field<ByteArray> = pathHash.`as`("path_hash")
        val selectedFlag: Field<*> = CleanupCodec.flagProjection(dsl, sched.PATH_IS_RELATIVE, "path_is_relative_flag")
    }

    private data class ScheduledGroup(val scheduleStart: OffsetDateTime, val dataFileId: Long)
    private data object ScheduledReferenceProbeKey
    private data class ProtectedScheduledReferenceProbeKey(val cutoff: OffsetDateTime)
    private data class ScheduledPageProbeKey(val cutoff: OffsetDateTime)
}

/** Shared SQL encoding, flag, and Unicode-limit helpers for bounded cleanup queries. */
internal object CleanupCodec {
    private const val NANOS_PER_MICROSECOND = 1000
    private val HEX_FORMAT: HexFormat = HexFormat.of()

    fun isMySql(dsl: DSLContext): Boolean = dsl.dialect().family() == SQLDialect.MYSQL

    fun runInvalidityProbe(
        oncePerReadSession: ((Any, () -> Unit) -> Unit)?,
        key: Any,
        probe: () -> Unit,
    ) {
        if (oncePerReadSession != null) {
            oncePerReadSession(key, probe)
        } else {
            probe()
        }
    }

    fun scheduledCutoff(olderThan: Instant): OffsetDateTime {
        // DuckLake stores schedule_start at no finer than microsecond precision. Ceiling a finer Instant
        // keeps the strict comparison exact; letting the backend round the bind can omit an older row.
        val remainder = olderThan.nano % NANOS_PER_MICROSECOND
        val cutoff =
            if (remainder == 0) olderThan else olderThan.plusNanos((NANOS_PER_MICROSECOND - remainder).toLong())
        return cutoff.atOffset(ZoneOffset.UTC)
    }

    // Bind the timezone type without a precision modifier: DuckDB rejects the generated PostgreSQL (6)
    // type modifier. This does not cast the stored value or change its timestamp precision.
    fun timestampBind(value: OffsetDateTime): Field<OffsetDateTime> =
        DSL.`val`(value.withOffsetSameInstant(ZoneOffset.UTC), SQLDataType.TIMESTAMPWITHTIMEZONE)

    fun invalidFlagCondition(dsl: DSLContext, flag: Field<Boolean>): Condition =
        if (isMySql(dsl)) {
            flag.isNull.or(DSL.condition("cast({0} as signed) not in (0, 1)", flag))
        } else {
            flag.isNull
        }

    fun flagProjection(dsl: DSLContext, flag: Field<Boolean>, alias: String): Field<*> =
        if (isMySql(dsl)) {
            DSL.field("cast({0} as signed)", SQLDataType.INTEGER, flag).`as`(alias)
        } else {
            flag.`as`(alias)
        }

    fun flagGreaterThan(dsl: DSLContext, flag: Field<Boolean>, afterRelative: Boolean): Condition =
        if (isMySql(dsl)) {
            DSL.field("cast({0} as signed)", SQLDataType.INTEGER, flag).gt(if (afterRelative) 1 else 0)
        } else {
            flag.gt(afterRelative)
        }

    fun requiredFlag(row: Record, field: Field<*>, name: String): Boolean =
        decodeFlagValue(required(row.get(field), name), name)

    fun optionalFlag(row: Record, field: Field<*>, name: String): Boolean? =
        row.get(field)?.let { decodeFlagValue(it, name) }

    private fun decodeFlagValue(raw: Any, name: String): Boolean = when (raw) {
        is Boolean -> raw
        is Number -> when (raw.toLong()) {
            0L -> false
            1L -> true
            else -> throw DucklakeCatalogCorruptionException(
                "Invalid boolean flag value $raw for $name in cleanup metadata",
            )
        }
        else -> throw DucklakeCatalogCorruptionException(
            "Unexpected boolean flag type ${raw.javaClass.name} for $name in cleanup metadata",
        )
    }

    // Compare/order the original bytes, never collation-sensitive text. This also bypasses
    // PostgreSQL nondeterministic collations, MySQL PAD SPACE/case/charset collations, and
    // DuckDB/Quack NOCASE without normalizing paths.
    fun exactPathBytes(dsl: DSLContext, path: Field<String>): Field<ByteArray> {
        val expression = when (dsl.dialect().family()) {
            SQLDialect.MYSQL -> "cast(convert({0} using utf8mb4) as binary)"
            SQLDialect.POSTGRES -> "convert_to({0}, 'UTF8')"
            SQLDialect.DUCKDB -> "encode({0})"
            else -> throw DucklakeInvalidOperationException(
                "Exact cleanup path comparison is unsupported for ${dsl.dialect()}",
            )
        }
        return DSL.field(expression, SQLDataType.VARBINARY, path)
    }

    fun exactPathLiteralBytes(dsl: DSLContext, path: String, utf8Bytes: ByteArray): Field<ByteArray> =
        when (dsl.dialect().family()) {
            SQLDialect.MYSQL -> DSL.field("unhex({0})", SQLDataType.VARBINARY, DSL.`val`(HEX_FORMAT.formatHex(utf8Bytes)))
            SQLDialect.POSTGRES -> DSL.field("convert_to({0}, 'UTF8')", SQLDataType.VARBINARY, DSL.`val`(path))
            SQLDialect.DUCKDB -> DSL.field("encode({0})", SQLDataType.VARBINARY, DSL.`val`(path))
            else -> throw DucklakeInvalidOperationException(
                "Exact cleanup path comparison is unsupported for ${dsl.dialect()}",
            )
        }

    fun exactPathHash(dsl: DSLContext, encodedPath: Field<ByteArray>): Field<ByteArray> {
        val expression = when (dsl.dialect().family()) {
            SQLDialect.MYSQL -> "unhex(sha2({0}, 256))"
            SQLDialect.POSTGRES -> "sha256({0})"
            SQLDialect.DUCKDB -> "from_hex(sha256({0}))"
            else -> throw DucklakeInvalidOperationException(
                "Exact cleanup path hashing is unsupported for ${dsl.dialect()}",
            )
        }
        return DSL.field(expression, SQLDataType.VARBINARY, encodedPath)
    }

    fun exactPathHashLiteral(dsl: DSLContext, utf8Bytes: ByteArray): Field<ByteArray> {
        val hex = HEX_FORMAT.formatHex(MessageDigest.getInstance("SHA-256").digest(utf8Bytes))
        val expression = when (dsl.dialect().family()) {
            SQLDialect.MYSQL -> "unhex({0})"
            SQLDialect.POSTGRES -> "decode({0}, 'hex')"
            SQLDialect.DUCKDB -> "from_hex({0})"
            else -> throw DucklakeInvalidOperationException(
                "Exact cleanup path hashing is unsupported for ${dsl.dialect()}",
            )
        }
        return DSL.field(expression, SQLDataType.VARBINARY, DSL.`val`(hex))
    }

    fun decodePathBytes(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: CharacterCodingException) {
        throw DucklakeCatalogCorruptionException("Invalid UTF-8 bytes in cleanup path metadata", e)
    }

    fun validatePathInput(path: String, label: String): ByteArray {
        require(path.isNotEmpty()) { "$label must not be empty" }
        val bytes = encodeStrictUtf8(path, label)
        require(path.codePointCount(0, path.length) <= DucklakeCleanupLimits.MAX_PATH_LENGTH) {
            "$label must have 1..${DucklakeCleanupLimits.MAX_PATH_LENGTH} Unicode code points"
        }
        return bytes
    }

    private fun encodeStrictUtf8(path: String, label: String): ByteArray {
        val encoder = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            val encoded = encoder.encode(CharBuffer.wrap(path))
            ByteArray(encoded.remaining()).also { encoded.get(it) }
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException("$label must be valid Unicode (no unpaired surrogates)", e)
        }
    }

    fun validateLimit(limit: Int) {
        require(limit in 1..DucklakeCleanupLimits.MAX_BATCH_SIZE) {
            "limit must be in 1..${DucklakeCleanupLimits.MAX_BATCH_SIZE}"
        }
    }

    fun <T : Any> required(value: T?, name: String): T =
        value ?: throw DucklakeCatalogCorruptionException("Missing $name in cleanup metadata")

    fun validId(value: Long?, name: String): Long = required(value, name).also {
        if (it < 0) throw DucklakeCatalogCorruptionException("Negative $name in cleanup metadata")
    }

    fun boundedPath(path: String?): String? {
        if (path != null && path.codePointCount(0, path.length) > DucklakeCleanupLimits.MAX_PATH_LENGTH) {
            throw DucklakeCatalogCorruptionException(
                "Cleanup path exceeds ${DucklakeCleanupLimits.MAX_PATH_LENGTH} Unicode code points",
            )
        }
        return path
    }

    fun filePath(path: String?): String = required(boundedPath(path), "file path").also {
        if (it.isEmpty()) throw DucklakeCatalogCorruptionException("Empty file path in cleanup metadata")
    }
}
