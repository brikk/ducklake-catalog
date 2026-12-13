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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_METADATA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.ResultQuery
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.HexFormat

/**
 * File references and the file-deletion queue (`ducklake_files_scheduled_for_deletion`). Constructed
 * with the calling thread's context, so reads honor a pinned read session and scheduling joins the
 * caller's write transaction.
 */
internal class JdbcDucklakeCleanupQueries(private val dsl: DSLContext, private val metadata: MetadataQuery) {
    fun getCleanupDataPath(): String? {
        val meta = DUCKLAKE_METADATA
        val path = DSL.substring(meta.VALUE, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        val query = dsl.select(path).from(meta).where(meta.KEY.eq("data_path")).and(meta.SCOPE.isNull).limit(2)
        val paths = metadata.fetch(dsl, query) { row -> boundedPath(row.get(path)) }
        if (paths.size > 1) {
            throw DucklakeCatalogCorruptionException("Duplicate catalog data_path roots in cleanup metadata")
        }
        return paths.singleOrNull()
    }

    fun listScheduledFileBatch(olderThan: Instant, limit: Int): List<DucklakeScheduledFileEntry> {
        validateLimit(limit)
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        val path = DSL.substring(sched.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        // DuckLake stores schedule_start at no finer than microsecond precision. Ceiling a finer Instant keeps
        // the strict comparison exact; letting the backend round the bind can omit an older row.
        val remainder = olderThan.nano % NANOS_PER_MICROSECOND
        val cutoff =
            if (remainder == 0) olderThan else olderThan.plusNanos((NANOS_PER_MICROSECOND - remainder).toLong())
        // Bind the timezone type without a precision modifier: DuckDB rejects the generated PostgreSQL (6)
        // type modifier. This does not cast the stored value or change its timestamp precision.
        val cutoffBind = DSL.`val`(cutoff.atOffset(ZoneOffset.UTC), SQLDataType.TIMESTAMPWITHTIMEZONE)
        val query = dsl.select(sched.DATA_FILE_ID, path, sched.PATH_IS_RELATIVE, sched.SCHEDULE_START)
            .from(sched)
            .where(sched.SCHEDULE_START.lt(cutoffBind))
            .orderBy(sched.SCHEDULE_START, sched.DATA_FILE_ID, exactPathBytes(sched.PATH), sched.PATH_IS_RELATIVE)
            .limit(limit)
        return metadata.fetch(dsl, query) { row ->
            DucklakeScheduledFileEntry(
                validId(row.get(sched.DATA_FILE_ID), "scheduled data_file_id"),
                filePath(row.get(path)),
                required(row.get(sched.PATH_IS_RELATIVE), "scheduled path_is_relative"),
                required(row.get(sched.SCHEDULE_START), "schedule_start"),
            )
        }
    }

    fun listScheduledFileReferencePage(
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> {
        validateLimit(limit)
        after?.let(::validateScheduledReferenceCursor)
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        val invalidRow = sched.DATA_FILE_ID.isNull
            .or(sched.DATA_FILE_ID.lt(DSL.inline(0L)))
            .or(sched.PATH.isNull)
            .or(DSL.charLength(sched.PATH).eq(DSL.inline(0)))
            .or(DSL.charLength(sched.PATH).gt(DSL.inline(DucklakeCleanupLimits.MAX_PATH_LENGTH)))
            .or(sched.PATH_IS_RELATIVE.isNull)
        val invalidQuery = dsl.selectOne().from(sched).where(invalidRow).limit(1)
        if (metadata.fetch(dsl, invalidQuery) { it.get(0, Int::class.java) }.isNotEmpty()) {
            throw DucklakeCatalogCorruptionException(
                "Invalid or oversized scheduled file reference in cleanup metadata",
            )
        }
        val bounded = DSL.substring(sched.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        val encodedPath = exactPathBytes(bounded)
        val selectedPath = encodedPath.`as`("encoded_path")
        val pathHash = exactPathHash(encodedPath)
        val selectedHash = pathHash.`as`("path_hash")
        val afterCondition = if (after == null) {
            DSL.noCondition()
        } else {
            val afterPath = exactPathLiteralBytes(after.path)
            val afterHash = exactPathHashLiteral(after.path)
            val sameId = sched.DATA_FILE_ID.eq(after.dataFileId)
            val sameHash = sameId.and(pathHash.eq(afterHash))
            sched.DATA_FILE_ID.gt(after.dataFileId)
                .or(sameId.and(pathHash.gt(afterHash)))
                .or(sameHash.and(encodedPath.gt(afterPath)))
                .or(sameHash.and(encodedPath.eq(afterPath)).and(sched.PATH_IS_RELATIVE.gt(after.pathIsRelative)))
        }
        // Selecting/ordering by 32-byte SHA-256 digest + raw UTF-8 bytes avoids collation conflation
        // (case, accents, Unicode normalization, PAD SPACE trailing spaces) and MySQL's max_sort_length
        // BLOB/TEXT sort-prefix truncation for long shared prefixes.
        val query = dsl.selectDistinct(sched.DATA_FILE_ID, selectedHash, selectedPath, sched.PATH_IS_RELATIVE)
            .from(sched)
            .where(afterCondition)
            .orderBy(sched.DATA_FILE_ID, selectedHash, selectedPath, sched.PATH_IS_RELATIVE)
            .limit(limit)
        return metadata.fetch(dsl, query) { row ->
            DucklakeScheduledFileReference(
                validId(row.get(sched.DATA_FILE_ID), "scheduled data_file_id"),
                filePath(decodePathBytes(required(row.get(selectedPath), "scheduled path"))),
                required(row.get(sched.PATH_IS_RELATIVE), "scheduled path_is_relative"),
            )
        }
    }

    fun listRetainedFileReferencePage(
        kind: DucklakeFileKind,
        afterFileId: Long?,
        limit: Int,
    ): List<DucklakeRetainedFileReference> {
        validateLimit(limit)
        require(afterFileId == null || afterFileId >= 0) { "afterFileId must be non-negative" }
        val fileTable = when (kind) {
            DucklakeFileKind.DATA -> DUCKLAKE_DATA_FILE
            DucklakeFileKind.DELETE -> DUCKLAKE_DELETE_FILE
        }
        val id = when (kind) {
            DucklakeFileKind.DATA -> DUCKLAKE_DATA_FILE.DATA_FILE_ID
            DucklakeFileKind.DELETE -> DUCKLAKE_DELETE_FILE.DELETE_FILE_ID
        }
        val invalidIdQuery = dsl.selectOne().from(fileTable)
            .where(id.isNull.or(id.lt(DSL.inline(0L))))
            .limit(1)
        if (metadata.fetch(dsl, invalidIdQuery) { it.get(0, Int::class.java) }.isNotEmpty()) {
            throw DucklakeCatalogCorruptionException("NULL or negative file_id in cleanup metadata")
        }
        val tableId = DSL.field(DSL.name(fileTable.name, "table_id"), Long::class.java)
        val path = DSL.substring(DSL.field(DSL.name(fileTable.name, "path"), String::class.java),
            1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        val relative = DSL.field(DSL.name(fileTable.name, "path_is_relative"), Boolean::class.java)
        // Include afterFileId (>=) plus one trailing lookahead row so duplicate file_ids straddling
        // either the start or end page boundary fail closed instead of being silently dropped.
        val fetchLimit = if (afterFileId == null) limit + 1 else limit + 2
        val query = dsl.select(id, tableId, path, relative).from(fileTable)
            .where(afterFileId?.let { id.ge(it) } ?: DSL.noCondition())
            .orderBy(id).limit(fetchLimit)
        val rawRows = metadata.fetch(dsl, query) { row ->
            RawFileRow(
                validId(row.get(id), "file_id"),
                row.get(tableId),
                row.get(path),
                row.get(relative),
            )
        }
        if (rawRows.zipWithNext().any { (left, right) -> left.id >= right.id }) {
            throw DucklakeCatalogCorruptionException("Duplicate or unordered file_id in cleanup metadata")
        }
        val pageRaw = (if (afterFileId != null && rawRows.firstOrNull()?.id == afterFileId) {
            rawRows.drop(1)
        } else {
            rawRows
        }).take(limit)
        if (pageRaw.isEmpty()) return emptyList()
        val files = pageRaw.map { row ->
            FileRow(
                row.id,
                validId(row.tableId, "file table_id"),
                filePath(row.path),
                required(row.relative, "file path_is_relative"),
            )
        }
        val tables = tablePaths(files.mapTo(linkedSetOf()) { it.tableId })
        val schemas = schemaPaths(tables.values.mapTo(linkedSetOf()) { it.schemaId })
        return files.map { file ->
            val table = tables.getValue(file.tableId)
            val schema = schemas.getValue(table.schemaId)
            DucklakeRetainedFileReference(file.id, DucklakeTableFilePathRef(
                schema.id, schema.path, schema.relative, table.id, table.path, table.relative, file.path, file.relative,
            ))
        }
    }

    private fun tablePaths(ids: Set<Long>): Map<Long, TablePath> {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val version = DUCKLAKE_TABLE.`as`("version")
        val path = DSL.substring(tab.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        // Limit the projection as well as each latest-version lookup. Do not materialize history,
        // and do not join files to parents: missing/duplicate parents must fail, not drop files.
        val query = if (dsl.dialect() == SQLDialect.POSTGRES) {
            val projection: List<Field<*>> = listOf(tab.TABLE_ID, tab.SCHEMA_ID, path, tab.PATH_IS_RELATIVE)
            latestPostgresPaths(ids, tab, tab.TABLE_ID, tab.BEGIN_SNAPSHOT, projection)
        } else dsl.select(tab.TABLE_ID, tab.SCHEMA_ID, path, tab.PATH_IS_RELATIVE).from(tab)
            .where(tab.TABLE_ID.`in`(ids))
            .and(tab.BEGIN_SNAPSHOT.eq(dsl.select(version.BEGIN_SNAPSHOT).from(version)
                .where(version.TABLE_ID.eq(tab.TABLE_ID)).orderBy(version.BEGIN_SNAPSHOT.desc()).limit(1)))
            .limit(ids.size + 1)
        val rows = metadata.fetch(dsl, query) { row ->
            TablePath(validId(row.get(tab.TABLE_ID), "table_id"), validId(row.get(tab.SCHEMA_ID), "table schema_id"),
                boundedPath(row.get(path)), row.get(tab.PATH_IS_RELATIVE))
        }
        return uniqueParents(rows, ids) { it.id }
    }

    /** One PG latest-version lookup per page owner, not one for each of its historical rows. */
    private fun latestPostgresPaths(
        ids: Set<Long>,
        table: org.jooq.Table<*>,
        id: Field<Long>,
        begin: Field<Long>,
        projection: List<Field<*>>,
    ): ResultQuery<*> {
        val idRows = ids.map { DSL.row(DSL.`val`(it).cast(SQLDataType.BIGINT)) }.toTypedArray()
        val requested = DSL.values(*idRows).`as`("ids", "id")
        val requestedId = DSL.field(DSL.name("ids", "id"), Long::class.javaObjectType)
        val latest = dsl.select(projection.map { it.`as`(it.name) } + begin).from(table)
            .where(id.eq(requestedId)).orderBy(begin.desc()).limit(1).withTies().asTable("latest")
        // WITH TIES exposes duplicate newest rows to uniqueParents; LIMIT 1 alone would hide corruption.
        // A NULL newest begin still gives no valid parent, as with the other dialects' equality-to-subquery.
        val fields = projection.map { DSL.field(DSL.name("latest", it.name), it.dataType).`as`(it.name) }
        return dsl.select(fields).from(requested).crossJoin(DSL.lateral(latest))
            .where(DSL.field(DSL.name("latest", begin.name), Long::class.javaObjectType).isNotNull)
            .limit(ids.size + 1)
    }

    private fun schemaPaths(ids: Set<Long>): Map<Long, SchemaPath> {
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val version = DUCKLAKE_SCHEMA.`as`("version")
        val path = DSL.substring(sch.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        val query = dsl.select(sch.SCHEMA_ID, path, sch.PATH_IS_RELATIVE).from(sch)
            .where(sch.SCHEMA_ID.`in`(ids))
            .and(sch.BEGIN_SNAPSHOT.eq(dsl.select(version.BEGIN_SNAPSHOT).from(version)
                .where(version.SCHEMA_ID.eq(sch.SCHEMA_ID)).orderBy(version.BEGIN_SNAPSHOT.desc()).limit(1)))
            .limit(ids.size + 1)
        val rows = metadata.fetch(dsl, query) { row ->
            SchemaPath(
                validId(row.get(sch.SCHEMA_ID), "schema_id"),
                boundedPath(row.get(path)),
                row.get(sch.PATH_IS_RELATIVE),
            )
        }
        return uniqueParents(rows, ids) { it.id }
    }

    fun removeSelectedScheduledFiles(entries: Collection<DucklakeScheduledFileEntry>) {
        require(entries.size <= DucklakeCleanupLimits.MAX_BATCH_SIZE) { "Too many selected scheduled files" }
        // Validate the entire input before the first chunk can mutate anything.
        entries.forEach { entry ->
            require(entry.dataFileId >= 0) { "dataFileId must be non-negative" }
            require(entry.path.isNotEmpty() && entry.path.length <= DucklakeCleanupLimits.MAX_PATH_LENGTH) {
                "Selected path must have 1..${DucklakeCleanupLimits.MAX_PATH_LENGTH} characters"
            }
        }
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        entries.chunked(MUTATION_CHUNK_SIZE).forEach { chunk ->
            val selected = chunk.map { entry ->
                sched.DATA_FILE_ID.eq(entry.dataFileId)
                    .and(exactPathBytes(sched.PATH).eq(exactPathBytes(DSL.`val`(entry.path))))
                    .and(sched.PATH_IS_RELATIVE.eq(entry.pathIsRelative))
                    .and(sched.SCHEDULE_START.eq(DSL.`val`(entry.scheduleStart, SQLDataType.TIMESTAMPWITHTIMEZONE)))
            }
            metadata.execute(dsl, dsl.deleteFrom(sched).where(DSL.or(selected)))
        }
    }

    /** Mixed path namespaces (see [DucklakeCatalog.listReferencedFilePaths]); unsafe for orphan detection. */
    fun listReferencedFilePaths(tableId: Long): List<DucklakeFilePathRef> {
        val refs = mutableListOf<DucklakeFilePathRef>()
        val collect: (String?, Boolean?) -> Unit = { path, isRelative ->
            if (path != null) {
                refs.add(DucklakeFilePathRef(path, isRelative ?: false))
            }
        }
        // Data and delete files of any snapshot: end-snapshotted files stay catalog-owned until cleanup.
        val df = DUCKLAKE_DATA_FILE.`as`("df")
        dsl.select(df.PATH, df.PATH_IS_RELATIVE).from(df).where(df.TABLE_ID.eq(tableId))
            .fetch { collect(it.value1(), it.value2()) }
        val delf = DUCKLAKE_DELETE_FILE.`as`("delf")
        dsl.select(delf.PATH, delf.PATH_IS_RELATIVE).from(delf).where(delf.TABLE_ID.eq(tableId))
            .fetch { collect(it.value1(), it.value2()) }
        // The schedule table has no table_id, so every scheduled file is included. Relative schedule
        // paths are catalog-root-relative, not table-relative; this mixed list is unsafe for orphan cleanup.
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION.`as`("sched")
        dsl.select(sched.PATH, sched.PATH_IS_RELATIVE).from(sched)
            .fetch { collect(it.value1(), it.value2()) }
        return refs
    }

    fun listAllReferencedFiles(): DucklakeReferencedFiles {
        val tables = latestTableRows()
        val schemas = latestSchemaRows()
        val tableFiles = mutableListOf<DucklakeTableFilePathRef>()
        fun collect(tableId: Long?, path: String?, pathIsRelative: Boolean?) {
            if (tableId == null || path == null) {
                return
            }
            val table = tables[tableId]
                ?: throw DucklakeCatalogCorruptionException("file row references missing table_id $tableId")
            val schema = schemas[table.schemaId]
                ?: throw DucklakeCatalogCorruptionException(
                    "table_id $tableId references missing schema_id ${table.schemaId}",
                )
            tableFiles.add(
                DucklakeTableFilePathRef(
                    schema.schemaId,
                    schema.path,
                    schema.pathIsRelative,
                    tableId,
                    table.path,
                    table.pathIsRelative,
                    path,
                    pathIsRelative ?: false,
                ),
            )
        }

        val df = DUCKLAKE_DATA_FILE.`as`("df")
        metadata.fetch(dsl, dsl.select(df.TABLE_ID, df.PATH, df.PATH_IS_RELATIVE).from(df))
            .forEach { collect(it.value1(), it.value2(), it.value3()) }
        val delf = DUCKLAKE_DELETE_FILE.`as`("delf")
        metadata.fetch(dsl, dsl.select(delf.TABLE_ID, delf.PATH, delf.PATH_IS_RELATIVE).from(delf))
            .forEach { collect(it.value1(), it.value2(), it.value3()) }

        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION.`as`("sched")
        val scheduled = metadata.fetch(dsl, dsl.select(sched.PATH, sched.PATH_IS_RELATIVE).from(sched))
            .mapNotNull { row -> row.value1()?.let { DucklakeFilePathRef(it, row.value2() ?: false) } }
        return DucklakeReferencedFiles(tableFiles, scheduled)
    }

    /**
     * The latest row of every table id. A renamed table keeps its storage path, and dropped-but-unexpired
     * tables still own their files, so rows are not filtered by snapshot.
     */
    private fun latestTableRows(): Map<Long, DucklakeTable> {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val tables = linkedMapOf<Long, DucklakeTable>()
        metadata.fetch(
            dsl,
            dsl.selectFrom(tab).orderBy(tab.TABLE_ID, tab.BEGIN_SNAPSHOT.desc()),
        ).forEach { row ->
            val table = toDucklakeTable(row)
            tables.putIfAbsent(table.tableId, table)
        }
        return tables
    }

    private fun latestSchemaRows(): Map<Long, DucklakeSchema> {
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val schemas = linkedMapOf<Long, DucklakeSchema>()
        metadata.fetch(
            dsl,
            dsl.selectFrom(sch).orderBy(sch.SCHEMA_ID, sch.BEGIN_SNAPSHOT.desc()),
        ).forEach { row ->
            val schema = toDucklakeSchema(row)
            schemas.putIfAbsent(schema.schemaId, schema)
        }
        return schemas
    }

    fun listFilesScheduledForDeletion(olderThan: Instant): List<DucklakeScheduledFile> {
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION.`as`("sched")
        return dsl.select(sched.DATA_FILE_ID, sched.PATH, sched.PATH_IS_RELATIVE).from(sched)
            .where(sched.SCHEDULE_START.lt(OffsetDateTime.ofInstant(olderThan, ZoneOffset.UTC)))
            .fetch { DucklakeScheduledFile(it.value1() ?: -1L, it.value2() ?: "", it.value3() ?: false) }
            .filter { it.path.isNotEmpty() }
    }

    fun removeScheduledFileRows(dataFileIds: Collection<Long>) {
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        dataFileIds.distinct().chunked(ID_DELETE_CHUNK_SIZE).forEach { chunk ->
            metadata.execute(dsl, dsl.deleteFrom(sched).where(sched.DATA_FILE_ID.`in`(chunk)))
        }
    }

    /**
     * Schedules a dead file into the deletion queue as an absolute path (`path_is_relative = false`),
     * resolving a table-relative path against the file's table data directory. Returns false (skips)
     * when the path cannot be resolved (no data_path root): the file then becomes an orphan reclaimable
     * by remove_orphan_files. DuckLake cleanup reads absolute rows directly.
     */
    fun scheduleFile(f: DeadFile, cache: HashMap<Long, String?>): Boolean {
        val absolute: String = if (!f.pathIsRelative) {
            f.path
        }
        else {
            val tableDataPath = cache.getOrPut(f.tableId) { resolveTableDataPath(f.tableId) }
                ?: return false
            joinPaths(tableDataPath, f.path)
        }
        val queue = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        metadata.execute(dsl, dsl.insertInto(queue)
            .set(queue.DATA_FILE_ID, f.fileId)
            .set(queue.PATH, absolute)
            .set(queue.PATH_IS_RELATIVE, false)
            .set(queue.SCHEDULE_START, DSL.field("CURRENT_TIMESTAMP", queue.SCHEDULE_START.dataType)))
        return true
    }

    /** A table's absolute data directory (root + schema.path + table.path); the latest rows win. */
    fun resolveTableDataPath(tableId: Long): String? {
        val root = getCleanupDataPath() ?: return null
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val tableRow = dsl.select(tab.SCHEMA_ID, tab.PATH, tab.PATH_IS_RELATIVE).from(tab)
            .where(tab.TABLE_ID.eq(tableId)).orderBy(tab.BEGIN_SNAPSHOT.desc()).limit(1).fetchOne()
            ?: return null
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val schemaRow = dsl.select(sch.PATH, sch.PATH_IS_RELATIVE).from(sch)
            .where(sch.SCHEMA_ID.eq(tableRow.value1())).orderBy(sch.BEGIN_SNAPSHOT.desc()).limit(1).fetchOne()
        val schemaDataPath = resolveScopedPath(schemaRow?.value1(), schemaRow?.value2(), root)
        return resolveScopedPath(tableRow.value2(), tableRow.value3(), schemaDataPath)
    }

    private fun resolveScopedPath(path: String?, isRelative: Boolean?, parentPath: String): String {
        if (path.isNullOrBlank()) {
            return parentPath
        }
        return if (isRelative == true) joinPaths(parentPath, path) else path
    }

    private fun joinPaths(parent: String, child: String): String =
        if (parent.endsWith("/")) "$parent$child" else "$parent/$child"

    // Compare/order the original bytes, never collation-sensitive text. This also bypasses
    // PostgreSQL nondeterministic collations, MySQL PAD SPACE/case/charset collations, and
    // DuckDB/Quack NOCASE without normalizing paths.
    private fun exactPathBytes(path: org.jooq.Field<String>): org.jooq.Field<ByteArray> {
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

    private fun exactPathLiteralBytes(path: String): Field<ByteArray> = when (dsl.dialect().family()) {
        SQLDialect.MYSQL -> DSL.field("unhex({0})", SQLDataType.VARBINARY, DSL.`val`(utf8Hex(path)))
        SQLDialect.POSTGRES -> DSL.field("convert_to({0}, 'UTF8')", SQLDataType.VARBINARY, DSL.`val`(path))
        SQLDialect.DUCKDB -> DSL.field("encode({0})", SQLDataType.VARBINARY, DSL.`val`(path))
        else -> throw DucklakeInvalidOperationException(
            "Exact cleanup path comparison is unsupported for ${dsl.dialect()}",
        )
    }

    private fun exactPathHash(encodedPath: Field<ByteArray>): Field<ByteArray> {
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

    private fun exactPathHashLiteral(path: String): Field<ByteArray> {
        val hex = sha256Hex(path)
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

    private fun decodePathBytes(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        throw DucklakeCatalogCorruptionException("Invalid UTF-8 bytes in cleanup path metadata", e)
    }

    private fun utf8Hex(text: String): String = HEX_FORMAT.formatHex(text.toByteArray(Charsets.UTF_8))

    private fun sha256Hex(text: String): String =
        HEX_FORMAT.formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    private fun validateScheduledReferenceCursor(cursor: DucklakeScheduledFileReference) {
        require(cursor.dataFileId >= 0) { "after.dataFileId must be non-negative" }
        require(cursor.path.isNotEmpty() && cursor.path.length <= DucklakeCleanupLimits.MAX_PATH_LENGTH) {
            "after.path must have 1..${DucklakeCleanupLimits.MAX_PATH_LENGTH} characters"
        }
    }

    private fun validateLimit(limit: Int) {
        require(limit in 1..DucklakeCleanupLimits.MAX_BATCH_SIZE) {
            "limit must be in 1..${DucklakeCleanupLimits.MAX_BATCH_SIZE}"
        }
    }

    private fun <T : Any> required(value: T?, name: String): T =
        value ?: throw DucklakeCatalogCorruptionException("Missing $name in cleanup metadata")

    private fun validId(value: Long?, name: String): Long = required(value, name).also {
        if (it < 0) throw DucklakeCatalogCorruptionException("Negative $name in cleanup metadata")
    }

    private fun boundedPath(path: String?): String? {
        if (path != null && path.length > DucklakeCleanupLimits.MAX_PATH_LENGTH) {
            throw DucklakeCatalogCorruptionException(
                "Cleanup path exceeds ${DucklakeCleanupLimits.MAX_PATH_LENGTH} characters",
            )
        }
        return path
    }

    private fun filePath(path: String?): String = required(boundedPath(path), "file path").also {
        if (it.isEmpty()) throw DucklakeCatalogCorruptionException("Empty file path in cleanup metadata")
    }

    private fun <T> uniqueParents(rows: List<T>, ids: Set<Long>, id: (T) -> Long): Map<Long, T> {
        val parents = rows.associateBy(id)
        if (parents.size != rows.size || parents.keys != ids) {
            throw DucklakeCatalogCorruptionException("Missing or duplicate latest cleanup hierarchy for IDs $ids")
        }
        return parents
    }

    private data class RawFileRow(val id: Long, val tableId: Long?, val path: String?, val relative: Boolean?)
    private data class FileRow(val id: Long, val tableId: Long, val path: String, val relative: Boolean)
    private data class TablePath(val id: Long, val schemaId: Long, val path: String?, val relative: Boolean?)
    private data class SchemaPath(val id: Long, val path: String?, val relative: Boolean?)

    companion object {
        private const val MUTATION_CHUNK_SIZE = 64
        private const val ID_DELETE_CHUNK_SIZE = 512
        private const val NANOS_PER_MICROSECOND = 1000
        private val HEX_FORMAT: HexFormat = HexFormat.of()
    }
}

/** A data or delete file row, with just what scheduling it for deletion needs. */
internal data class DeadFile(val fileId: Long, val tableId: Long, val path: String, val pathIsRelative: Boolean)
