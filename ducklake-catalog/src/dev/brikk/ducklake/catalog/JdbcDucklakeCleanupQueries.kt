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
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * File references and the file-deletion queue (`ducklake_files_scheduled_for_deletion`). Constructed
 * with the calling thread's context, so reads honor a pinned read session and scheduling joins the
 * caller's write transaction.
 */
internal class JdbcDucklakeCleanupQueries(
    private val dsl: DSLContext,
    private val metadata: MetadataQuery,
    private val oncePerReadSession: ((Any, () -> Unit) -> Unit)? = null,
) {
    private val scheduledQueries = JdbcDucklakeScheduledFileQueries(dsl, metadata, oncePerReadSession)

    fun getCleanupDataPath(): String? {
        val meta = DUCKLAKE_METADATA
        val path = DSL.substring(meta.VALUE, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        val query = dsl.select(path).from(meta).where(meta.KEY.eq("data_path")).and(meta.SCOPE.isNull).limit(2)
        val paths = metadata.fetch(dsl, query) { row -> CleanupCodec.boundedPath(row.get(path)) }
        if (paths.size > 1) {
            throw DucklakeCatalogCorruptionException("Duplicate catalog data_path roots in cleanup metadata")
        }
        return paths.singleOrNull()
    }

    fun listScheduledFileBatch(olderThan: Instant, limit: Int): List<DucklakeScheduledFileEntry> =
        scheduledQueries.listScheduledFileBatch(olderThan, limit)

    fun listScheduledFilePage(
        olderThan: Instant,
        after: DucklakeScheduledFileEntry?,
        limit: Int,
    ): List<DucklakeScheduledFileEntry> =
        scheduledQueries.listScheduledFilePage(olderThan, after, limit)

    fun listScheduledFileReferencePage(
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> =
        scheduledQueries.listScheduledFileReferencePage(after, limit)

    fun listProtectedScheduledFileReferencePage(
        olderThan: Instant,
        after: DucklakeScheduledFileReference?,
        limit: Int,
    ): List<DucklakeScheduledFileReference> =
        scheduledQueries.listProtectedScheduledFileReferencePage(olderThan, after, limit)

    fun listRetainedFileReferencePage(
        kind: DucklakeFileKind,
        afterFileId: Long?,
        limit: Int,
    ): List<DucklakeRetainedFileReference> {
        CleanupCodec.validateLimit(limit)
        require(afterFileId == null || afterFileId >= 0) { "afterFileId must be non-negative" }
        val fileTable = when (kind) {
            DucklakeFileKind.DATA -> DUCKLAKE_DATA_FILE
            DucklakeFileKind.DELETE -> DUCKLAKE_DELETE_FILE
        }
        val id = when (kind) {
            DucklakeFileKind.DATA -> DUCKLAKE_DATA_FILE.DATA_FILE_ID
            DucklakeFileKind.DELETE -> DUCKLAKE_DELETE_FILE.DELETE_FILE_ID
        }
        CleanupCodec.runInvalidityProbe(oncePerReadSession, RetainedInvalidIdProbeKey(kind)) {
            val invalidIdQuery = dsl.selectOne().from(fileTable)
                .where(id.isNull.or(id.lt(DSL.inline(0L))))
                .limit(1)
            if (metadata.fetch(dsl, invalidIdQuery) { it.get(0, Int::class.java) }.isNotEmpty()) {
                throw DucklakeCatalogCorruptionException("NULL or negative file_id in cleanup metadata")
            }
        }
        val tableId = DSL.field(DSL.name(fileTable.name, "table_id"), Long::class.java)
        val path = DSL.substring(
            DSL.field(DSL.name(fileTable.name, "path"), String::class.java),
            1,
            DucklakeCleanupLimits.MAX_PATH_LENGTH + 1,
        )
        val relative = CleanupCodec.flagProjection(
            dsl,
            DSL.field(DSL.name(fileTable.name, "path_is_relative"), Boolean::class.java),
            "path_is_relative_flag",
        )
        // Include afterFileId (>=) plus one trailing lookahead row so duplicate file_ids straddling
        // either the start or end page boundary fail closed instead of being silently dropped.
        val fetchLimit = if (afterFileId == null) limit + 1 else limit + 2
        val query = dsl.select(id, tableId, path, relative).from(fileTable)
            .where(afterFileId?.let { id.ge(it) } ?: DSL.noCondition())
            .orderBy(id).limit(fetchLimit)
        val rawRows = metadata.fetch(dsl, query) { row ->
            RawFileRow(
                CleanupCodec.validId(row.get(id), "file_id"),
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
                CleanupCodec.validId(row.tableId, "file table_id"),
                CleanupCodec.filePath(row.path),
                decodeRequiredFlag(row.relative, "file path_is_relative"),
            )
        }
        val tables = tablePaths(files.mapTo(linkedSetOf()) { it.tableId })
        val schemas = schemaPaths(tables.values.mapTo(linkedSetOf()) { it.schemaId })
        return files.map { file ->
            val table = tables.getValue(file.tableId)
            val schema = schemas.getValue(table.schemaId)
            DucklakeRetainedFileReference(
                file.id,
                DucklakeTableFilePathRef(
                    schema.id, schema.path, schema.relative, table.id, table.path, table.relative,
                    file.path, file.relative,
                ),
            )
        }
    }

    private fun tablePaths(ids: Set<Long>): Map<Long, TablePath> {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val version = DUCKLAKE_TABLE.`as`("version")
        val path = DSL.substring(tab.PATH, 1, DucklakeCleanupLimits.MAX_PATH_LENGTH + 1)
        val relative = CleanupCodec.flagProjection(dsl, tab.PATH_IS_RELATIVE, tab.PATH_IS_RELATIVE.name)
        // Limit the projection as well as each latest-version lookup. Do not materialize history,
        // and do not join files to parents: missing/duplicate parents must fail, not drop files.
        val query = if (dsl.dialect() == SQLDialect.POSTGRES) {
            val projection: List<Field<*>> = listOf(tab.TABLE_ID, tab.SCHEMA_ID, path, tab.PATH_IS_RELATIVE)
            latestPostgresPaths(ids, tab, tab.TABLE_ID, tab.BEGIN_SNAPSHOT, projection)
        } else {
            dsl.select(tab.TABLE_ID, tab.SCHEMA_ID, path, relative).from(tab)
                .where(tab.TABLE_ID.`in`(ids))
                .and(
                    tab.BEGIN_SNAPSHOT.eq(
                        dsl.select(version.BEGIN_SNAPSHOT).from(version)
                            .where(version.TABLE_ID.eq(tab.TABLE_ID)).orderBy(version.BEGIN_SNAPSHOT.desc()).limit(1),
                    ),
                )
                .limit(ids.size + 1)
        }
        val rows = metadata.fetch(dsl, query) { row ->
            TablePath(
                CleanupCodec.validId(row.get(tab.TABLE_ID), "table_id"),
                CleanupCodec.validId(row.get(tab.SCHEMA_ID), "table schema_id"),
                CleanupCodec.boundedPath(row.get(path)),
                if (dsl.dialect() == SQLDialect.POSTGRES) {
                    row.get(tab.PATH_IS_RELATIVE)
                } else {
                    CleanupCodec.optionalFlag(row, relative, "table path_is_relative")
                },
            )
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
        val relative = CleanupCodec.flagProjection(dsl, sch.PATH_IS_RELATIVE, sch.PATH_IS_RELATIVE.name)
        val query = dsl.select(sch.SCHEMA_ID, path, relative).from(sch)
            .where(sch.SCHEMA_ID.`in`(ids))
            .and(
                sch.BEGIN_SNAPSHOT.eq(
                    dsl.select(version.BEGIN_SNAPSHOT).from(version)
                        .where(version.SCHEMA_ID.eq(sch.SCHEMA_ID)).orderBy(version.BEGIN_SNAPSHOT.desc()).limit(1),
                ),
            )
            .limit(ids.size + 1)
        val rows = metadata.fetch(dsl, query) { row ->
            SchemaPath(
                CleanupCodec.validId(row.get(sch.SCHEMA_ID), "schema_id"),
                CleanupCodec.boundedPath(row.get(path)),
                CleanupCodec.optionalFlag(row, relative, "schema path_is_relative"),
            )
        }
        return uniqueParents(rows, ids) { it.id }
    }

    fun removeSelectedScheduledFiles(entries: Collection<DucklakeScheduledFileEntry>) {
        require(entries.size <= DucklakeCleanupLimits.MAX_BATCH_SIZE) { "Too many selected scheduled files" }
        // Validate the entire input before the first chunk can mutate anything.
        val validated = entries.map { entry ->
            require(entry.dataFileId >= 0) { "dataFileId must be non-negative" }
            entry to CleanupCodec.validatePathInput(entry.path, "Selected path")
        }
        val sched = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        validated.chunked(MUTATION_CHUNK_SIZE).forEach { chunk ->
            val selected = chunk.map { (entry, bytes) ->
                sched.DATA_FILE_ID.eq(entry.dataFileId)
                    .and(
                        CleanupCodec.exactPathBytes(dsl, sched.PATH)
                            .eq(CleanupCodec.exactPathLiteralBytes(dsl, entry.path, bytes)),
                    )
                    .and(sched.PATH_IS_RELATIVE.eq(entry.pathIsRelative))
                    .and(sched.SCHEDULE_START.eq(CleanupCodec.timestampBind(entry.scheduleStart)))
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
        } else {
            val tableDataPath = cache.getOrPut(f.tableId) { resolveTableDataPath(f.tableId) }
                ?: return false
            joinPaths(tableDataPath, f.path)
        }
        val queue = DUCKLAKE_FILES_SCHEDULED_FOR_DELETION
        metadata.execute(
            dsl,
            dsl.insertInto(queue)
                .set(queue.DATA_FILE_ID, f.fileId)
                .set(queue.PATH, absolute)
                .set(queue.PATH_IS_RELATIVE, false)
                .set(queue.SCHEDULE_START, DSL.field("CURRENT_TIMESTAMP", queue.SCHEDULE_START.dataType)),
        )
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

    private fun decodeRequiredFlag(raw: Any?, name: String): Boolean {
        val value = CleanupCodec.required(raw, name)
        return when (value) {
            is Boolean -> value
            is Number -> when (value.toLong()) {
                0L -> false
                1L -> true
                else -> throw DucklakeCatalogCorruptionException(
                    "Invalid boolean flag value $value for $name in cleanup metadata",
                )
            }
            else -> throw DucklakeCatalogCorruptionException(
                "Unexpected boolean flag type ${value.javaClass.name} for $name in cleanup metadata",
            )
        }
    }

    private fun <T> uniqueParents(rows: List<T>, ids: Set<Long>, id: (T) -> Long): Map<Long, T> {
        val parents = rows.associateBy(id)
        if (parents.size != rows.size || parents.keys != ids) {
            throw DucklakeCatalogCorruptionException("Missing or duplicate latest cleanup hierarchy for IDs $ids")
        }
        return parents
    }

    private data class RetainedInvalidIdProbeKey(val kind: DucklakeFileKind)
    private data class RawFileRow(val id: Long, val tableId: Long?, val path: String?, val relative: Any?)
    private data class FileRow(val id: Long, val tableId: Long, val path: String, val relative: Boolean)
    private data class TablePath(val id: Long, val schemaId: Long, val path: String?, val relative: Boolean?)
    private data class SchemaPath(val id: Long, val path: String?, val relative: Boolean?)

    companion object {
        private const val MUTATION_CHUNK_SIZE = 64
        private const val ID_DELETE_CHUNK_SIZE = 512
    }
}

/** A data or delete file row, with just what scheduling it for deletion needs. */
internal data class DeadFile(val fileId: Long, val tableId: Long, val path: String, val pathIsRelative: Boolean)
