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

import dev.brikk.ducklake.catalog.SnapshotRange.activeAt
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TAG
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_VIEW
import dev.brikk.ducklake.catalog.schema.tables.DucklakeTagTable
import dev.brikk.ducklake.catalog.schema.tables.DucklakeViewTable
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.HexFormat
import java.util.Locale
import java.util.UUID

/** View reads on the caller's read context. */
internal class JdbcDucklakeViewReads(private val ctx: DSLContext, private val metadata: MetadataQuery) {

    fun listViews(schemaId: Long, snapshotId: Long): List<DucklakeView> {
        val view = DUCKLAKE_VIEW.`as`("view")
        return fetchViewsWithTags(view.SCHEMA_ID.eq(schemaId), snapshotId)
    }

    fun getView(schemaId: Long, schemaName: String, viewName: String, snapshotId: Long): DucklakeView? {
        val view = DUCKLAKE_VIEW.`as`("view")
        val matches = fetchViewsWithTags(
            view.SCHEMA_ID.eq(schemaId)
                .and(CatalogIdentifiers.matches(ctx, view.VIEW_NAME, viewName)),
            snapshotId,
        )
        if (matches.size > 1) {
            throw DucklakeCatalogCorruptionException(
                "Catalog corruption: ${matches.size} active ducklake_view rows for " +
                    "$schemaName.$viewName at snapshot $snapshotId",
            )
        }
        return matches.firstOrNull()
    }

    /**
     * Views matching [viewFilter] that are active at [snapshotId], each joined with its active
     * `ducklake_tag` rows: one row per (view, tag), tags LEFT-joined so a view without tags still
     * appears. Mirrors upstream's view load (a correlated tag aggregation per view row) without
     * backend-specific list aggregation, in one round trip for a whole schema.
     */
    private fun fetchViewsWithTags(viewFilter: Condition, snapshotId: Long): List<DucklakeView> {
        val view = DUCKLAKE_VIEW.`as`("view")
        val tag = DUCKLAKE_TAG.`as`("tag")
        val rows = metadata.fetch(
            ctx,
            ctx.select(
                view.VIEW_ID,
                view.VIEW_UUID,
                view.SCHEMA_ID,
                view.VIEW_NAME,
                view.DIALECT,
                view.SQL,
                view.COLUMN_ALIASES,
                view.BEGIN_SNAPSHOT,
                view.END_SNAPSHOT,
                tag.KEY,
                tag.VALUE,
            )
                .from(view)
                .leftJoin(tag)
                .on(tag.OBJECT_ID.eq(view.VIEW_ID))
                .and(activeAt(tag, snapshotId))
                .where(viewFilter)
                .and(activeAt(view, snapshotId))
                .orderBy(view.VIEW_ID, tag.KEY),
        ) { r -> r }

        return groupViewRows(rows, view, tag)
    }

    /** Folds the (view, tag) join rows, ordered by view_id, into one [DucklakeView] per view. */
    private fun groupViewRows(rows: List<Record>, view: DucklakeViewTable, tag: DucklakeTagTable): List<DucklakeView> {
        val result = ArrayList<DucklakeView>()
        var current: DucklakeView? = null
        var currentTags = LinkedHashMap<String, String>()
        for (r in rows) {
            val viewId = orZero(r.get(view.VIEW_ID))
            if (current == null || current.viewId != viewId) {
                if (current != null) {
                    result.add(current.copy(tags = currentTags))
                }
                currentTags = LinkedHashMap()
                current = toView(r, view, viewId)
            }
            val key = r.get(tag.KEY)
            val value = r.get(tag.VALUE)
            if (key != null && value != null) {
                currentTags[key] = value
            }
        }
        if (current != null) {
            result.add(current.copy(tags = currentTags))
        }
        return result
    }

    private fun toView(r: Record, view: DucklakeViewTable, viewId: Long): DucklakeView {
        val rawAliases = r.get(view.COLUMN_ALIASES)
        val parsedAliases = parseColumnAliases(rawAliases)
        return DucklakeView(
            viewId,
            r.get(view.VIEW_UUID)?.toString()
                ?: throw DucklakeCatalogCorruptionException("ducklake_view.view_uuid is NULL for view_id=$viewId"),
            orZero(r.get(view.SCHEMA_ID)),
            r.get(view.VIEW_NAME)!!,
            r.get(view.SQL)!!,
            r.get(view.DIALECT)!!,
            parsedAliases ?: emptyList(),
            emptyMap(),
            orZero(r.get(view.BEGIN_SNAPSHOT)),
            r.get(view.END_SNAPSHOT),
            malformedColumnAliases = if (parsedAliases == null) rawAliases else null,
        )
    }
}

/** View DDL inside one write transaction. */
internal class JdbcDucklakeViewChanges(
    private val tx: DucklakeWriteTransaction,
    private val metadata: MetadataQuery,
    private val alteredViewChangePageSize: Int = DEFAULT_ALTERED_VIEW_CHANGE_PAGE_SIZE,
) {

    fun createView(schemaName: String, viewName: String, definition: ViewDefinition, tags: Map<String, String?>) {
        val schemaId = tx.resolveSchemaId(schemaName)
        val viewId = tx.allocateCatalogId()
        tx.recordChange(WriteChange.CreatedView(schemaId, schemaName, viewName))
        tx.namespaces.requireRelationAvailable(schemaId, viewName)
        requireMySqlTagColumnsRepresentable(tags)

        val uuid = UUID.fromString(JdbcDucklakeCatalog.newCatalogUuid())
        insertViewRow(viewId, uuid, schemaId, viewName, definition)
        insertViewTags(viewId, tags)
        tx.incrementSchemaVersion()
    }

    fun dropView(schemaName: String, viewName: String) {
        val schemaId = tx.resolveSchemaId(schemaName)
        val view = resolveActiveViewRow(schemaId, viewName)
        endSnapshotActiveView(view.viewId)
        endSnapshotActiveViewTags(view.viewId)
        tx.recordChange(WriteChange.DroppedView(view.viewId))
        tx.incrementSchemaVersion()
    }

    fun renameView(sourceSchemaName: String, sourceViewName: String, targetSchemaName: String, targetViewName: String) {
        val sourceSchemaId = tx.resolveSchemaId(sourceSchemaName)
        val sourceView = resolveActiveViewRow(sourceSchemaId, sourceViewName)
        val targetSchemaId = tx.resolveSchemaId(targetSchemaName)

        tx.recordChange(WriteChange.CreatedView(targetSchemaId, targetSchemaName, targetViewName))
        tx.namespaces.requireRelationAvailable(targetSchemaId, targetViewName)

        // Tags are keyed by view_id, which is preserved.
        endSnapshotActiveView(sourceView.viewId)
        val definition = ViewDefinition(
            sourceView.sql,
            sourceView.dialect,
            sourceView.columnAliasesForReinsert("rename"),
        )
        insertViewRow(sourceView.viewId, sourceView.viewUuid, targetSchemaId, targetViewName, definition)
        // Upstream records a renamed view as `created_view:"schema"."new_name"` so a concurrent
        // CREATE of the same name is detected as a collision; `altered_view` keeps the
        // alter-vs-alter check on the view id.
        tx.recordChange(WriteChange.AlteredView(sourceView.viewId))
        tx.incrementSchemaVersion()
    }

    fun replaceViewMetadata(
        schemaName: String,
        viewName: String,
        definition: ViewDefinition,
        tags: Map<String, String?>,
        precondition: ViewMetadataPrecondition? = null,
    ) {
        if (precondition != null) {
            requireReadSnapshotNotAhead(schemaName, viewName, precondition.readSnapshotId)
        }
        val schemaId = tx.resolveSchemaId(schemaName)
        val view = resolveActiveViewRow(schemaId, viewName)
        if (precondition != null) {
            verifyPrecondition(schemaName, viewName, view, precondition)
        }
        requireMySqlTagColumnsRepresentable(tags)

        endSnapshotActiveView(
            view.viewId,
            expectedBeginSnapshot = if (precondition != null) view.beginSnapshot else null,
        )
        insertViewRow(view.viewId, view.viewUuid, schemaId, viewName, definition)
        // Wholesale replace: every tag then begins with the view row, which upstream's per-snapshot
        // view load expects.
        endSnapshotActiveViewTags(view.viewId)
        insertViewTags(view.viewId, tags)
        tx.recordChange(WriteChange.AlteredView(view.viewId))
        tx.incrementSchemaVersion()
    }

    fun setViewTag(
        schemaName: String,
        viewName: String,
        tagKey: String,
        tagValue: String?,
        precondition: ViewMetadataPrecondition,
    ) {
        require(tagKey.isNotEmpty()) { "View tag key must not be empty" }
        requireReadSnapshotNotAhead(schemaName, viewName, precondition.readSnapshotId)
        val schemaId = tx.resolveSchemaId(schemaName)
        val view = resolveActiveViewRow(schemaId, viewName)
        verifyPrecondition(schemaName, viewName, view, precondition)
        requireMySqlTagColumnsRepresentable(mapOf(tagKey to tagValue))

        endSnapshotActiveViewTag(view.viewId, tagKey)
        if (tagValue != null) {
            insertViewTags(view.viewId, mapOf(tagKey to tagValue))
        }
        tx.recordChange(WriteChange.AlteredView(view.viewId))
        tx.incrementSchemaVersion()
    }

    private fun requireReadSnapshotNotAhead(schemaName: String, viewName: String, readSnapshotId: Long) {
        val currentSnapshotId = tx.getCurrentSnapshotId()
        if (readSnapshotId > currentSnapshotId) {
            throw DucklakeInvalidOperationException(
                "alter view $schemaName.$viewName: read snapshot $readSnapshotId is newer than " +
                    "current snapshot $currentSnapshotId",
            )
        }
    }

    private fun verifyPrecondition(
        schemaName: String,
        viewName: String,
        view: ActiveViewRow,
        precondition: ViewMetadataPrecondition,
    ) {
        val expectedBegin = precondition.expectedBeginSnapshot
        val mismatch = when {
            view.viewId != precondition.expectedViewId ->
                "expected view_id=${precondition.expectedViewId} (read snapshot ${precondition.readSnapshotId}), " +
                    "but the active view now has view_id=${view.viewId}"
            expectedBegin != null && view.beginSnapshot != expectedBegin ->
                "view_id=${view.viewId} expected begin_snapshot=$expectedBegin, " +
                    "but the active view row has begin_snapshot=${view.beginSnapshot}"
            view.beginSnapshot > precondition.readSnapshotId ->
                "view_id=${view.viewId} read snapshot ${precondition.readSnapshotId}, " +
                    "but the active view row changed at snapshot ${view.beginSnapshot}"
            hasTagChangeAfterReadSnapshot(view.viewId, precondition.readSnapshotId) ->
                "view_id=${view.viewId} read snapshot ${precondition.readSnapshotId}, " +
                    "but a view tag changed after read snapshot ${precondition.readSnapshotId}"
            hasAlteredViewChangeAfterReadSnapshot(view.viewId, precondition.readSnapshotId, tx.getCurrentSnapshotId()) ->
                "view_id=${view.viewId} read snapshot ${precondition.readSnapshotId}, " +
                    "but an intervening commit recorded altered_view:${view.viewId}"
            else -> null
        }
        if (mismatch != null) {
            throw LogicalConflictException(
                "Transaction conflict - attempting to alter view $schemaName.$viewName ($mismatch). " +
                    "This conflict is not retried.",
            )
        }
    }

    private fun hasTagChangeAfterReadSnapshot(viewId: Long, readSnapshotId: Long): Boolean {
        val tag = DUCKLAKE_TAG.`as`("tag")
        return tx.dsl().fetchExists(
            tx.dsl().selectOne()
                .from(tag)
                .where(tag.OBJECT_ID.eq(viewId))
                .and(
                    tag.BEGIN_SNAPSHOT.gt(readSnapshotId)
                        .or(tag.END_SNAPSHOT.gt(readSnapshotId)),
                ),
        )
    }

    /**
     * Scans `ducklake_snapshot_changes` in `(fromSnapshotExclusive, toSnapshotInclusive]` using
     * SQL-bounded keyset pages (`ORDER BY snapshot_id LIMIT pageSize`) without a collation- or
     * formatting-sensitive SQL prefilter, checking every parsed `altered_view` entry via
     * [InterveningChanges.parse].
     */
    private fun hasAlteredViewChangeAfterReadSnapshot(
        viewId: Long,
        fromSnapshotExclusive: Long,
        toSnapshotInclusive: Long,
    ): Boolean {
        var found = false
        JdbcDucklakeCatalog.forEachSnapshotChangePage(
            tx.dsl(),
            fromSnapshotExclusive,
            toSnapshotInclusive,
            alteredViewChangePageSize,
        ) { pageRows ->
            found = pageRows.any { viewId in InterveningChanges.parse(it).alteredViews }
            !found
        }
        return found
    }

    private fun resolveActiveViewRow(schemaId: Long, viewName: String): ActiveViewRow {
        val view = DUCKLAKE_VIEW.`as`("view")
        val rows = tx.dsl().select(
            view.VIEW_ID,
            view.VIEW_UUID,
            view.SCHEMA_ID,
            view.VIEW_NAME,
            view.DIALECT,
            view.SQL,
            view.COLUMN_ALIASES,
            view.BEGIN_SNAPSHOT,
        )
            .from(view)
            .where(view.SCHEMA_ID.eq(schemaId))
            .and(CatalogIdentifiers.matches(tx.dsl(), view.VIEW_NAME, viewName))
            .and(activeAt(view, tx.getCurrentSnapshotId()))
            .limit(2)
            .fetch()
        if (rows.isEmpty()) {
            throw DucklakeEntityNotFoundException("view", "schema_id=$schemaId, view_name=$viewName")
        }
        if (rows.size > 1) {
            throw DucklakeCatalogCorruptionException(
                "Catalog corruption: ${rows.size} active ducklake_view rows for " +
                    "schema_id=$schemaId, view_name=$viewName at snapshot ${tx.getCurrentSnapshotId()}",
            )
        }
        val row = rows[0]
        val viewId = orZero(row.get(view.VIEW_ID))
        val rawAliases = row.get(view.COLUMN_ALIASES)
        return ActiveViewRow(
            viewId,
            row.get(view.VIEW_UUID),
            orZero(row.get(view.SCHEMA_ID)),
            row.get(view.VIEW_NAME),
            row.get(view.DIALECT),
            row.get(view.SQL),
            parseColumnAliases(rawAliases),
            rawAliases,
            orZero(row.get(view.BEGIN_SNAPSHOT)),
        )
    }

    private fun insertViewRow(
        viewId: Long,
        viewUuid: UUID,
        schemaId: Long,
        viewName: String,
        definition: ViewDefinition,
    ) {
        val view = DUCKLAKE_VIEW.`as`("view")
        tx.dsl().insertInto(view)
            .set(view.VIEW_ID, viewId)
            .set(view.VIEW_UUID, viewUuid)
            .set(view.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
            .set(view.SCHEMA_ID, schemaId)
            .set(view.VIEW_NAME, viewName)
            .set(view.DIALECT, definition.dialect)
            // SQL is reserved in MySQL; explicitly quote this metadata column on every backend.
            .set(DSL.field(DSL.quotedName("sql"), String::class.java), definition.sql)
            // Spec quoted list: upstream parses it at catalog load and fails the whole catalog on
            // anything else. Never store engine payloads here; use tags.
            .set(view.COLUMN_ALIASES, DucklakeQuotedList.encode(definition.columnAliases))
            .execute()
    }

    private fun insertViewTags(viewId: Long, tags: Map<String, String?>) {
        val tag = DUCKLAKE_TAG.`as`("tag")
        val keyColumn = DSL.field(DSL.quotedName("key"), String::class.java)
        val valueColumn = DSL.field(DSL.quotedName("value"), String::class.java)
        val isMySql = tx.dsl().dialect().family() == SQLDialect.MYSQL
        for ((key, value) in tags) {
            if (value == null) {
                continue
            }
            val insert = tx.dsl().insertInto(tag)
                .set(tag.OBJECT_ID, viewId)
                .set(tag.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
            if (isMySql) {
                insert
                    .set(keyColumn, mySqlUtf8Literal(key))
                    .set(valueColumn, mySqlUtf8Literal(value))
                    .execute()
            } else {
                insert
                    .set(keyColumn, key)
                    .set(valueColumn, value)
                    .execute()
            }
        }
    }

    private fun endSnapshotActiveViewTags(viewId: Long) {
        val tag = DUCKLAKE_TAG.`as`("tag")
        metadata.execute(
            tx.dsl(),
            tx.dsl().update(tag)
                .set(tag.END_SNAPSHOT, tx.getNewSnapshotId())
                .where(tag.OBJECT_ID.eq(viewId))
                .and(tag.END_SNAPSHOT.isNull),
        )
    }

    private fun endSnapshotActiveViewTag(viewId: Long, tagKey: String) {
        val tag = DUCKLAKE_TAG.`as`("tag")
        val keyField = DSL.field(DSL.quotedName("tag", "key"), String::class.java)
        metadata.execute(
            tx.dsl(),
            tx.dsl().update(tag)
                .set(tag.END_SNAPSHOT, tx.getNewSnapshotId())
                .where(tag.OBJECT_ID.eq(viewId))
                .and(exactTagKeyCondition(keyField, tagKey))
                .and(tag.END_SNAPSHOT.isNull),
        )
    }

    /**
     * Exact case- and trailing-space-sensitive key match independent of column or connection
     * charset/collation. On MySQL, the stored column is transcoded to `utf8mb4` binary and
     * compared against pure-ASCII UTF-8 hex (`UNHEX(...)`), so neither `latin1`/`utf8mb4_unicode_ci`
     * columns nor lossy client encodings (e.g. `characterEncoding=windows-1252`) can mangle keys
     * or conflate distinct keys (`café`/`CAFÉ`, `comment`/`COMMENT`, `雪`/`?`).
     */
    private fun exactTagKeyCondition(keyField: Field<String>, tagKey: String): Condition {
        val ctx = tx.dsl()
        if (ctx.dialect().family() == SQLDialect.MYSQL) {
            val columnBytes = DSL.field("cast(convert({0} using utf8mb4) as binary)", SQLDataType.VARBINARY, keyField)
            return columnBytes.eq(mySqlUtf8Bytes(tagKey))
        }
        return Spec11SqlBackend.bytes(ctx, keyField).eq(Spec11SqlBackend.bytes(ctx, DSL.`val`(tagKey)))
    }

    private fun mySqlUtf8Bytes(text: String): Field<ByteArray> =
        if (text.isEmpty()) {
            DSL.field("unhex('')", SQLDataType.VARBINARY)
        } else {
            DSL.field("unhex({0})", SQLDataType.VARBINARY, DSL.`val`(utf8Hex(text)))
        }

    private fun mySqlUtf8Literal(text: String): Field<String> =
        DSL.field("convert({0} using utf8mb4)", String::class.java, mySqlUtf8Bytes(text))

    private fun requireMySqlTagColumnsRepresentable(tags: Map<String, String?>) {
        if (tx.dsl().dialect().family() != SQLDialect.MYSQL || tags.isEmpty()) return
        val specs = loadMySqlTagColumnSpecs()
        val keySpec = specs["key"]
        val valueSpec = specs["value"]
        requireNotMySqlFixedChar("key", keySpec)
        val nonNull = tags.entries.filter { it.value != null }
        if (nonNull.isEmpty()) return
        requireNotMySqlFixedChar("value", valueSpec)
        for ((key, value) in nonNull) {
            if (keySpec != null) {
                requireMySqlColumnCanStore("key", keySpec, key)
            }
            if (value != null && valueSpec != null) {
                requireMySqlColumnCanStore("value", valueSpec, value)
            }
        }
    }

    private fun requireNotMySqlFixedChar(column: String, spec: MySqlTagColumnSpec?) {
        if (spec?.dataType == "char") {
            throw DucklakeInvalidOperationException(
                "MySQL fixed-width CHAR column ducklake_tag.$column is not supported for view tags " +
                    "because trailing spaces are stripped on retrieval; use TEXT or VARCHAR",
            )
        }
    }

    private fun loadMySqlTagColumnSpecs(): Map<String, MySqlTagColumnSpec> {
        val columns = DSL.table(DSL.sql("information_schema.columns"))
        val tableSchema = DSL.field(DSL.name("table_schema"), String::class.java)
        val tableName = DSL.field(DSL.name("table_name"), String::class.java)
        val columnName = DSL.field(DSL.name("column_name"), String::class.java)
        val dataType = DSL.field(DSL.name("data_type"), String::class.java)
        val charsetName = DSL.field(DSL.name("character_set_name"), String::class.java)
        val charMax = DSL.field(DSL.name("character_maximum_length"), Long::class.javaObjectType)
        val octetMax = DSL.field(DSL.name("character_octet_length"), Long::class.javaObjectType)
        return tx.dsl().select(columnName, dataType, charsetName, charMax, octetMax)
            .from(columns)
            .where(tableSchema.eq(Spec11SqlBackend.schema(tx.dsl())))
            .and(tableName.eq("ducklake_tag"))
            .and(columnName.`in`("key", "value"))
            .fetch()
            .associate { row ->
                val name = row.get(columnName)?.lowercase(Locale.ROOT) ?: ""
                name to MySqlTagColumnSpec(
                    dataType = row.get(dataType)?.lowercase(Locale.ROOT) ?: "",
                    charset = row.get(charsetName)?.lowercase(Locale.ROOT) ?: "",
                    charMaxLength = row.get(charMax),
                    octetMaxLength = row.get(octetMax),
                )
            }
    }

    private fun requireMySqlColumnCanStore(column: String, spec: MySqlTagColumnSpec, text: String) {
        if (text.isEmpty()) return
        if (spec.dataType !in MYSQL_LOB_TEXT_TYPES && spec.charMaxLength != null) {
            val codePoints = text.codePointCount(0, text.length).toLong()
            if (codePoints > spec.charMaxLength) {
                throw DucklakeInvalidOperationException(
                    "View tag $column length ($codePoints chars) exceeds MySQL ducklake_tag.$column " +
                        "capacity (${spec.charMaxLength} chars)",
                )
            }
        }
        val encodedOctets = if (spec.charset == "utf8mb4") {
            encodeStrictUtf8(column, text).size.toLong()
        } else {
            measureMySqlNonUtf8mb4Octets(column, spec.charset, text)
        }
        if (spec.octetMaxLength != null && encodedOctets > spec.octetMaxLength) {
            throw DucklakeInvalidOperationException(
                "View tag $column size ($encodedOctets bytes in ${spec.charset}) exceeds MySQL " +
                    "ducklake_tag.$column capacity (${spec.octetMaxLength} bytes)",
            )
        }
    }

    private fun measureMySqlNonUtf8mb4Octets(column: String, charset: String, text: String): Long {
        require(MYSQL_CHARSET_TOKEN.matches(charset)) { "Unexpected MySQL charset name: $charset" }
        val hex = DSL.`val`(utf8Hex(text))
        val target = "convert(convert(unhex({0}) using utf8mb4) using $charset)"
        val row = tx.dsl().select(
            DSL.field("cast(convert($target using utf8mb4) as binary) = unhex({1})", Boolean::class.java, hex, hex),
            DSL.field("octet_length($target)", Long::class.javaObjectType, hex),
        ).fetchOne()
        val roundTripped = row?.get(0, Boolean::class.java)
        val octets = row?.get(1, Long::class.javaObjectType)
        if (roundTripped != true || octets == null) {
            throw DucklakeInvalidOperationException(
                "Cannot store view tag $column in MySQL ducklake_tag.$column " +
                    "(charset $charset) without lossy conversion",
            )
        }
        return octets
    }

    private data class MySqlTagColumnSpec(
        val dataType: String,
        val charset: String,
        val charMaxLength: Long?,
        val octetMaxLength: Long?,
    )

    private fun utf8Hex(text: String): String = HEX_FORMAT.formatHex(encodeStrictUtf8("text", text))

    private fun endSnapshotActiveView(viewId: Long, expectedBeginSnapshot: Long? = null) {
        val view = DUCKLAKE_VIEW.`as`("view")
        var condition = view.VIEW_ID.eq(viewId).and(view.END_SNAPSHOT.isNull)
        if (expectedBeginSnapshot != null) {
            condition = condition.and(view.BEGIN_SNAPSHOT.eq(expectedBeginSnapshot))
        }
        val updatedRows = metadata.execute(
            tx.dsl(),
            tx.dsl().update(view)
                .set(view.END_SNAPSHOT, tx.getNewSnapshotId())
                .where(condition),
        )
        if (updatedRows == 0) {
            if (expectedBeginSnapshot != null) {
                throw LogicalConflictException(
                    "Transaction conflict - active view row for view_id=$viewId " +
                        "(expected begin_snapshot=$expectedBeginSnapshot) changed before update. " +
                        "This conflict is not retried.",
                )
            }
            throw DucklakeEntityNotFoundException("view", viewId.toString())
        }
    }

    private data class ActiveViewRow(
        val viewId: Long,
        val viewUuid: UUID,
        val schemaId: Long,
        val viewName: String,
        val dialect: String,
        val sql: String,
        /** Null when [rawColumnAliases] is not a spec quoted list (non-conformant writer). */
        val columnAliases: List<String>?,
        val rawColumnAliases: String?,
        val beginSnapshot: Long,
    ) {
        /** Aliases to carry into a re-inserted row; refuses to launder a malformed payload. */
        fun columnAliasesForReinsert(operation: String): List<String> =
            columnAliases ?: throw DucklakeCatalogCorruptionException(
                "Cannot $operation view $viewName: its ducklake_view.column_aliases is not a spec quoted list " +
                    "(written by a non-conformant writer; drop and recreate it instead): $rawColumnAliases",
            )
    }

    companion object {
        internal const val DEFAULT_ALTERED_VIEW_CHANGE_PAGE_SIZE: Int = JdbcDucklakeCatalog.CONFLICT_CHANGE_PAGE_SIZE
        private val HEX_FORMAT: HexFormat = HexFormat.of()
        private val MYSQL_CHARSET_TOKEN = Regex("^[a-z0-9_]+$")
        private val MYSQL_LOB_TEXT_TYPES = setOf("tinytext", "text", "mediumtext", "longtext")

        /**
         * Encodes [text] as UTF-8 with strict malformed/unmappable reporting so unpaired UTF-16
         * surrogates are never silently replaced with `?` (0x3F).
         */
        internal fun encodeStrictUtf8(label: String, text: String): ByteArray {
            val encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            try {
                val buffer = encoder.encode(CharBuffer.wrap(text))
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                return bytes
            } catch (e: CharacterCodingException) {
                throw DucklakeInvalidOperationException(
                    "View tag $label contains malformed UTF-16 characters and cannot be encoded as UTF-8",
                ).apply { initCause(e) }
            }
        }

        internal fun validateViewTags(tags: Map<String, String?>) {
            for ((key, value) in tags) {
                encodeStrictUtf8("key", key)
                if (value != null) {
                    encodeStrictUtf8("value", value)
                }
            }
        }
    }
}

/** A view's stored definition: its SQL text, the SQL dialect it is written in, and its column aliases. */
internal data class ViewDefinition(val sql: String, val dialect: String, val columnAliases: List<String>)

/**
 * `ducklake_view.column_aliases` is a spec quoted list. Returns null when the stored text is anything
 * else (a non-conformant writer's payload) so the caller can flag the view via
 * [DucklakeView.malformedColumnAliases] instead of failing the whole listing.
 */
private fun parseColumnAliases(raw: String?): List<String>? =
    try {
        DucklakeQuotedList.parse(raw)
    }
    catch (_: IllegalArgumentException) {
        null
    }
