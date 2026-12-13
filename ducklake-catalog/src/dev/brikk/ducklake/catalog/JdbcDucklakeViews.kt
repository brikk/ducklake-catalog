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
import dev.brikk.ducklake.catalog.schema.tables.DucklakeViewTable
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
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Arrays
import java.util.HexFormat
import java.util.Locale
import java.util.UUID

/**
 * Exact, collation- and client-charset-independent UTF-8 byte helpers for `ducklake_tag.key`,
 * `ducklake_column_tag.key`, and bounded text columns. Ensures case-sensitive and
 * trailing-space-sensitive equality, deterministic total ordering immune to MySQL
 * `max_sort_length` truncation on `TEXT`/`BLOB`, and lossless UTF-8 retrieval even under lossy
 * MySQL client encodings (`characterEncoding=windows-1252`).
 */
internal object CatalogTagKeys {
    private val HEX_FORMAT: HexFormat = HexFormat.of()

    fun keyBytes(ctx: DSLContext, keyField: Field<String>): Field<ByteArray> =
        if (ctx.dialect().family() == SQLDialect.MYSQL) {
            DSL.field("cast(convert({0} using utf8mb4) as binary)", SQLDataType.VARBINARY, keyField)
        } else {
            Spec11SqlBackend.bytes(ctx, keyField)
        }

    fun literalBytes(ctx: DSLContext, tagKey: String): Field<ByteArray> =
        if (ctx.dialect().family() == SQLDialect.MYSQL) {
            mySqlUtf8Bytes(tagKey)
        } else {
            Spec11SqlBackend.bytes(ctx, DSL.`val`(tagKey))
        }

    fun equalsExact(ctx: DSLContext, keyField: Field<String>, tagKey: String): Condition =
        keyBytes(ctx, keyField).eq(literalBytes(ctx, tagKey))

    fun mySqlKeyHash(keyBytesField: Field<ByteArray>): Field<ByteArray> =
        DSL.field("cast(sha2({0}, 256) as binary(64))", SQLDataType.BINARY, keyBytesField)

    fun mySqlLiteralKeyHash(sha256Hex: String): Field<ByteArray> =
        DSL.field("cast({0} as binary(64))", SQLDataType.BINARY, DSL.`val`(sha256Hex))

    fun mySqlRawBytes(bytes: ByteArray): Field<ByteArray> =
        if (bytes.isEmpty()) {
            DSL.field("unhex('')", SQLDataType.VARBINARY)
        } else {
            DSL.field("unhex({0})", SQLDataType.VARBINARY, DSL.`val`(HEX_FORMAT.formatHex(bytes)))
        }

    fun mySqlUtf8Bytes(text: String): Field<ByteArray> =
        mySqlRawBytes(JdbcDucklakeViewChanges.encodeStrictUtf8("text", text))

    fun utf8Hex(text: String): String =
        HEX_FORMAT.formatHex(JdbcDucklakeViewChanges.encodeStrictUtf8("text", text))

    fun sha256Hex(bytes: ByteArray): String =
        HEX_FORMAT.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun boundedTextField(ctx: DSLContext, field: Field<String>, cap: Int, alias: String): Field<*> =
        if (ctx.dialect().family() == SQLDialect.MYSQL) {
            DSL.field(
                "cast(convert({0} using utf8mb4) as binary)",
                SQLDataType.VARBINARY,
                DSL.substring(field, 1, cap + 1),
            ).`as`(alias)
        } else {
            DSL.substring(field, 1, cap + 1).`as`(alias)
        }

    fun readBoundedText(record: Record, field: Field<*>, label: String): String? {
        val value = record.get(field) ?: return null
        return when (value) {
            is String -> value
            is ByteArray -> decodeStrictUtf8(label, value)
            else -> throw DucklakeCatalogCorruptionException(
                "Catalog corruption: unexpected value type for $label (${value.javaClass.name})",
            )
        }
    }

    fun readBoundedTextWithBytes(record: Record, field: Field<*>, label: String): Pair<String, ByteArray>? {
        val value = record.get(field) ?: return null
        return when (value) {
            is ByteArray -> decodeStrictUtf8(label, value) to value
            is String -> value to value.toByteArray(StandardCharsets.UTF_8)
            else -> throw DucklakeCatalogCorruptionException(
                "Catalog corruption: unexpected value type for $label (${value.javaClass.name})",
            )
        }
    }

    fun decodeStrictUtf8(label: String, bytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw DucklakeCatalogCorruptionException(
                "Catalog corruption: $label contains malformed UTF-8 bytes",
                e,
            )
        }
    }
}

/** Internal SQL paging and cumulative resource limits for bounded view and view-tag reads. */
internal data class ViewReadLimits(
    val viewPageSize: Int = DEFAULT_VIEW_PAGE_SIZE,
    val tagPageSize: Int = DEFAULT_TAG_PAGE_SIZE,
    val viewIdBatchSize: Int = DEFAULT_VIEW_ID_BATCH_SIZE,
    val maxViews: Int = DEFAULT_MAX_VIEWS,
    val maxViewTags: Int = DEFAULT_MAX_VIEW_TAGS,
    val maxViewNameChars: Int = DEFAULT_MAX_VIEW_NAME_CHARS,
    val maxDialectChars: Int = DEFAULT_MAX_DIALECT_CHARS,
    val maxViewSqlChars: Int = DEFAULT_MAX_VIEW_SQL_CHARS,
    val maxColumnAliasesChars: Int = DEFAULT_MAX_COLUMN_ALIASES_CHARS,
    val maxTagKeyChars: Int = DEFAULT_MAX_TAG_KEY_CHARS,
    val maxTagValueChars: Int = DEFAULT_MAX_TAG_VALUE_CHARS,
    val maxTotalTextChars: Int = DEFAULT_MAX_TOTAL_TEXT_CHARS,
) {
    init {
        require(viewPageSize >= 1) { "viewPageSize must be positive" }
        require(tagPageSize >= 1) { "tagPageSize must be positive" }
        require(viewIdBatchSize >= 1) { "viewIdBatchSize must be positive" }
        require(maxViews >= 1) { "maxViews must be positive" }
        require(maxViewTags >= 0) { "maxViewTags must be nonnegative" }
        require(maxViewNameChars >= 0) { "maxViewNameChars must be nonnegative" }
        require(maxDialectChars >= 0) { "maxDialectChars must be nonnegative" }
        require(maxViewSqlChars >= 0) { "maxViewSqlChars must be nonnegative" }
        require(maxColumnAliasesChars >= 0) { "maxColumnAliasesChars must be nonnegative" }
        require(maxTagKeyChars >= 0) { "maxTagKeyChars must be nonnegative" }
        require(maxTagValueChars >= 0) { "maxTagValueChars must be nonnegative" }
        require(maxTotalTextChars >= 0) { "maxTotalTextChars must be nonnegative" }
    }

    companion object {
        const val DEFAULT_VIEW_PAGE_SIZE = 16
        const val DEFAULT_TAG_PAGE_SIZE = 64
        const val DEFAULT_VIEW_ID_BATCH_SIZE = 512
        const val DEFAULT_MAX_VIEWS = 16_384
        const val DEFAULT_MAX_VIEW_TAGS = 65_536
        const val DEFAULT_MAX_VIEW_NAME_CHARS = 16_384
        const val DEFAULT_MAX_DIALECT_CHARS = 16_384
        const val DEFAULT_MAX_VIEW_SQL_CHARS = 1_048_576
        const val DEFAULT_MAX_COLUMN_ALIASES_CHARS = 262_144
        const val DEFAULT_MAX_TAG_KEY_CHARS = 65_536
        const val DEFAULT_MAX_TAG_VALUE_CHARS = 262_144
        const val DEFAULT_MAX_TOTAL_TEXT_CHARS = 16_777_216
        val DEFAULT = ViewReadLimits()
    }
}

/**
 * Bounded view reads on the caller's consistent read context.
 *
 * Reads `ducklake_view` and `ducklake_tag` in two separate SQL-bounded phases so view SQL and
 * column aliases are transferred once per view rather than duplicated per tag, while enforcing
 * SQL row limits, per-cell SQL text caps, and cumulative row and character budgets.
 */
internal class JdbcDucklakeViewReads(
    private val ctx: DSLContext,
    private val metadata: MetadataQuery,
    private val limits: ViewReadLimits = ViewReadLimits.DEFAULT,
    private val checkActive: () -> Unit = {},
) {
    private val isMySql: Boolean = ctx.dialect().family() == SQLDialect.MYSQL

    private data class RawViewRow(
        val viewId: Long?,
        val viewUuid: UUID?,
        val schemaId: Long?,
        val viewName: String?,
        val dialect: String?,
        val sql: String?,
        val columnAliases: String?,
        val beginSnapshot: Long?,
        val endSnapshot: Long?,
    )

    private interface TagKeyPosition {
        val objectId: Long
        val keyBytes: ByteArray
        val keyHash: String?
    }

    private class RawTagRow(
        override val objectId: Long,
        val key: String,
        override val keyBytes: ByteArray,
        override val keyHash: String?,
        val value: String?,
    ) : TagKeyPosition

    private class TagCursor(
        override val objectId: Long,
        val key: String,
        override val keyBytes: ByteArray,
        override val keyHash: String?,
    ) : TagKeyPosition

    fun listViews(schemaId: Long, snapshotId: Long): List<DucklakeView> {
        val views = ArrayList<DucklakeView>()
        var totalTextChars = 0L
        var afterViewId: Long? = null
        var hasMore = true
        while (hasMore) {
            checkActive()
            val remainingViews = limits.maxViews - views.size
            val pageLimit = minOf(limits.viewPageSize, remainingViews)
            val remainingChars = (limits.maxTotalTextChars.toLong() - totalTextChars).coerceAtLeast(0L)
            val rows = fetchViewPage(schemaId, snapshotId, afterViewId, pageLimit, remainingChars)
            if (rows.isEmpty()) {
                hasMore = false
            } else {
                val validatedIds = rows.map { requireViewId(it.viewId, snapshotId) }
                checkViewIdOrderAndProgress(validatedIds, afterViewId, snapshotId)
                if (remainingViews == 0 || rows.size > remainingViews) {
                    budgetExceeded("View listing for schema $schemaId exceeds the ${limits.maxViews} view budget")
                }
                hasMore = rows.size > pageLimit
                val batch = if (hasMore) rows.subList(0, pageLimit) else rows
                for (raw in batch) {
                    val view = decodeAndChargeView(raw, snapshotId, totalTextChars)
                    totalTextChars = view.second
                    views.add(view.first)
                }
                if (hasMore) {
                    afterViewId = views.last().viewId
                }
            }
        }
        if (views.isEmpty()) {
            return emptyList()
        }
        val tagsByViewId = fetchTagsForViews(views.map { it.viewId }, snapshotId, totalTextChars)
        return views.map { view -> view.copy(tags = tagsByViewId[view.viewId] ?: emptyMap()) }
    }

    fun getView(schemaId: Long, schemaName: String, viewName: String, snapshotId: Long): DucklakeView? {
        checkActive()
        val remainingChars = limits.maxTotalTextChars.toLong()
        val rows = fetchSingleView(schemaId, viewName, snapshotId, remainingChars)
        if (rows.isEmpty()) {
            return null
        }
        if (rows.size > 1) {
            corrupt(
                "Catalog corruption: ${rows.size} active ducklake_view rows for " +
                    "$schemaName.$viewName at snapshot $snapshotId",
            )
        }
        val (view, textCharsAfterView) = decodeAndChargeView(rows[0], snapshotId, 0L)
        val tagsByViewId = fetchTagsForViews(listOf(view.viewId), snapshotId, textCharsAfterView)
        return view.copy(tags = tagsByViewId[view.viewId] ?: emptyMap())
    }

    private fun fetchViewPage(
        schemaId: Long,
        snapshotId: Long,
        afterViewId: Long?,
        pageLimit: Int,
        remainingChars: Long,
    ): List<RawViewRow> {
        val view = DUCKLAKE_VIEW.`as`("view")
        val fields = boundedViewFields(view, remainingChars)
        val seek = afterViewId?.let { view.VIEW_ID.gt(it) } ?: DSL.trueCondition()
        val query = ctx.select(
            view.VIEW_ID,
            view.VIEW_UUID,
            view.SCHEMA_ID,
            fields.viewName,
            fields.dialect,
            fields.sql,
            fields.columnAliases,
            view.BEGIN_SNAPSHOT,
            view.END_SNAPSHOT,
        )
            .from(view)
            .where(view.SCHEMA_ID.eq(schemaId))
            .and(activeAt(view, snapshotId))
            .and(seek)
            .orderBy(view.VIEW_ID.asc().nullsFirst())
            .limit(pageLimit + 1)
        return metadata.fetch(ctx, query) { r -> toRawViewRow(r, view, fields) }
    }

    private fun fetchSingleView(
        schemaId: Long,
        targetViewName: String,
        snapshotId: Long,
        remainingChars: Long,
    ): List<RawViewRow> {
        val view = DUCKLAKE_VIEW.`as`("view")
        val fields = boundedViewFields(view, remainingChars)
        val query = ctx.select(
            view.VIEW_ID,
            view.VIEW_UUID,
            view.SCHEMA_ID,
            fields.viewName,
            fields.dialect,
            fields.sql,
            fields.columnAliases,
            view.BEGIN_SNAPSHOT,
            view.END_SNAPSHOT,
        )
            .from(view)
            .where(view.SCHEMA_ID.eq(schemaId))
            .and(CatalogIdentifiers.matches(ctx, view.VIEW_NAME, targetViewName))
            .and(activeAt(view, snapshotId))
            .limit(2)
        return metadata.fetch(ctx, query) { r -> toRawViewRow(r, view, fields) }
    }

    private data class BoundedViewFields(
        val viewName: Field<*>,
        val dialect: Field<*>,
        val sql: Field<*>,
        val columnAliases: Field<*>,
    )

    private fun boundedViewFields(view: DucklakeViewTable, remainingChars: Long): BoundedViewFields {
        val nameCap = sqlCap(limits.maxViewNameChars, remainingChars)
        val dialectCap = sqlCap(limits.maxDialectChars, remainingChars)
        val sqlCap = sqlCap(limits.maxViewSqlChars, remainingChars)
        val aliasesCap = sqlCap(limits.maxColumnAliasesChars, remainingChars)
        return BoundedViewFields(
            viewName = CatalogTagKeys.boundedTextField(ctx, view.VIEW_NAME, nameCap, "view_name"),
            dialect = CatalogTagKeys.boundedTextField(ctx, view.DIALECT, dialectCap, "view_dialect"),
            sql = CatalogTagKeys.boundedTextField(ctx, view.SQL, sqlCap, "view_sql"),
            columnAliases = CatalogTagKeys.boundedTextField(ctx, view.COLUMN_ALIASES, aliasesCap, "view_column_aliases"),
        )
    }

    private fun toRawViewRow(r: Record, view: DucklakeViewTable, fields: BoundedViewFields): RawViewRow =
        RawViewRow(
            viewId = r.get(view.VIEW_ID),
            viewUuid = r.get(view.VIEW_UUID),
            schemaId = r.get(view.SCHEMA_ID),
            viewName = CatalogTagKeys.readBoundedText(r, fields.viewName, "ducklake_view.view_name"),
            dialect = CatalogTagKeys.readBoundedText(r, fields.dialect, "ducklake_view.dialect"),
            sql = CatalogTagKeys.readBoundedText(r, fields.sql, "ducklake_view.sql"),
            columnAliases = CatalogTagKeys.readBoundedText(r, fields.columnAliases, "ducklake_view.column_aliases"),
            beginSnapshot = r.get(view.BEGIN_SNAPSHOT),
            endSnapshot = r.get(view.END_SNAPSHOT),
        )

    private fun decodeAndChargeView(
        raw: RawViewRow,
        snapshotId: Long,
        currentTextChars: Long,
    ): Pair<DucklakeView, Long> {
        val viewId = requireViewId(raw.viewId, snapshotId)
        val uuid = raw.viewUuid?.toString()
            ?: corrupt("ducklake_view.view_uuid is NULL for view_id=$viewId")
        val schemaId = raw.schemaId
            ?: corrupt("ducklake_view.schema_id is NULL for view_id=$viewId")
        val viewName = raw.viewName
            ?: corrupt("ducklake_view.view_name is NULL for view_id=$viewId")
        val dialect = raw.dialect
            ?: corrupt("ducklake_view.dialect is NULL for view_id=$viewId")
        val sql = raw.sql
            ?: corrupt("ducklake_view.sql is NULL for view_id=$viewId")
        val beginSnapshot = raw.beginSnapshot
            ?: corrupt("ducklake_view.begin_snapshot is NULL for view_id=$viewId")
        val updatedChars = chargeViewText(viewId, raw, currentTextChars)
        val parsedAliases = parseColumnAliases(raw.columnAliases)
        val view = DucklakeView(
            viewId,
            uuid,
            schemaId,
            viewName,
            sql,
            dialect,
            parsedAliases ?: emptyList(),
            emptyMap(),
            beginSnapshot,
            raw.endSnapshot,
            malformedColumnAliases = if (parsedAliases == null) raw.columnAliases else null,
        )
        return view to updatedChars
    }

    private fun chargeViewText(viewId: Long, raw: RawViewRow, currentTextChars: Long): Long {
        val viewNameLen = raw.viewName?.length ?: 0
        val dialectLen = raw.dialect?.length ?: 0
        val sqlLen = raw.sql?.length ?: 0
        val aliasesLen = raw.columnAliases?.length ?: 0
        checkFieldLength("view_name", viewNameLen, limits.maxViewNameChars, viewId)
        checkFieldLength("dialect", dialectLen, limits.maxDialectChars, viewId)
        checkFieldLength("sql", sqlLen, limits.maxViewSqlChars, viewId)
        if (raw.columnAliases != null) {
            checkFieldLength("column_aliases", aliasesLen, limits.maxColumnAliasesChars, viewId)
        }
        val rowChars = viewNameLen.toLong() + dialectLen + sqlLen + aliasesLen
        return chargeCumulativeText(currentTextChars, rowChars, "View metadata")
    }

    private data class TagAccumulator(
        val tagsByViewId: LinkedHashMap<Long, LinkedHashMap<String, String>> = LinkedHashMap(),
        var totalTagRows: Int = 0,
        var totalTextChars: Long,
    )

    private fun fetchTagsForViews(
        viewIds: List<Long>,
        snapshotId: Long,
        initialTextChars: Long,
    ): Map<Long, LinkedHashMap<String, String>> {
        val acc = TagAccumulator(totalTextChars = initialTextChars)
        for (batch in viewIds.chunked(limits.viewIdBatchSize)) {
            drainTagBatch(batch, snapshotId, acc)
        }
        return acc.tagsByViewId
    }

    private fun drainTagBatch(viewIdBatch: List<Long>, snapshotId: Long, acc: TagAccumulator) {
        var after: TagCursor? = null
        var hasMore = true
        while (hasMore) {
            checkActive()
            val remainingTags = limits.maxViewTags - acc.totalTagRows
            val pageLimit = minOf(limits.tagPageSize, remainingTags)
            val remainingChars = (limits.maxTotalTextChars.toLong() - acc.totalTextChars).coerceAtLeast(0L)
            val sqlKeyCap = sqlCap(limits.maxTagKeyChars, remainingChars)
            val rows = fetchTagPage(viewIdBatch, snapshotId, after, pageLimit, remainingChars)
            if (rows.isEmpty()) {
                hasMore = false
            } else {
                checkTagPageOrderAndProgress(rows, after, sqlKeyCap, snapshotId)
                if (remainingTags == 0 || rows.size > remainingTags) {
                    budgetExceeded("View tags exceed the ${limits.maxViewTags} tag budget")
                }
                hasMore = rows.size > pageLimit
                val page = if (hasMore) rows.subList(0, pageLimit) else rows
                consumeTagPage(page, acc)
                if (hasMore) {
                    val last = page.last()
                    after = TagCursor(last.objectId, last.key, last.keyBytes, last.keyHash)
                }
            }
        }
    }

    private fun consumeTagPage(page: List<RawTagRow>, acc: TagAccumulator) {
        for (row in page) {
            acc.totalTextChars = chargeTagText(row, acc.totalTextChars)
            if (row.value != null) {
                acc.tagsByViewId.getOrPut(row.objectId) { LinkedHashMap() }[row.key] = row.value
            }
        }
        acc.totalTagRows += page.size
    }

    private fun fetchTagPage(
        viewIdBatch: List<Long>,
        snapshotId: Long,
        after: TagCursor?,
        pageLimit: Int,
        remainingChars: Long,
    ): List<RawTagRow> {
        val tag = DUCKLAKE_TAG.`as`("tag")
        val keyBytes = CatalogTagKeys.keyBytes(ctx, tag.KEY)
        val sqlKeyCap = sqlCap(limits.maxTagKeyChars, remainingChars)
        val sqlValueCap = sqlCap(limits.maxTagValueChars, remainingChars)
        val tagKey = CatalogTagKeys.boundedTextField(ctx, tag.KEY, sqlKeyCap, "tag_key")
        val tagValue = CatalogTagKeys.boundedTextField(ctx, tag.VALUE, sqlValueCap, "tag_value")
        val objectFilter = if (viewIdBatch.size == 1) tag.OBJECT_ID.eq(viewIdBatch[0]) else tag.OBJECT_ID.`in`(viewIdBatch)
        val keyHash = if (isMySql) CatalogTagKeys.mySqlKeyHash(keyBytes) else null
        val seek = buildTagSeekCondition(tag.OBJECT_ID, keyBytes, keyHash, after)
        val orderBy = if (keyHash != null) {
            listOf(tag.OBJECT_ID.asc(), keyHash.asc(), keyBytes.asc())
        } else {
            listOf(tag.OBJECT_ID.asc(), keyBytes.asc())
        }
        val query = ctx.select(tag.OBJECT_ID, tagKey, tagValue)
            .from(tag)
            .where(objectFilter)
            .and(activeAt(tag, snapshotId))
            .and(tag.KEY.isNotNull)
            .and(seek)
            .orderBy(orderBy)
            .limit(pageLimit + 1)
        return metadata.fetch(ctx, query) { r ->
            val objectId = r.get(tag.OBJECT_ID)
                ?: corrupt("Catalog corruption: NULL object_id in ducklake_tag at snapshot $snapshotId")
            val (key, decodedKeyBytes) = CatalogTagKeys.readBoundedTextWithBytes(r, tagKey, "ducklake_tag.key")
                ?: corrupt("Catalog corruption: NULL key in ducklake_tag for object_id=$objectId at snapshot $snapshotId")
            val value = CatalogTagKeys.readBoundedText(r, tagValue, "ducklake_tag.value")
            val computedHash = if (isMySql && key.length <= sqlKeyCap) CatalogTagKeys.sha256Hex(decodedKeyBytes) else null
            RawTagRow(objectId, key, decodedKeyBytes, computedHash, value)
        }
    }

    private fun buildTagSeekCondition(
        objectIdField: Field<Long>,
        keyBytesField: Field<ByteArray>,
        keyHashField: Field<ByteArray>?,
        after: TagCursor?,
    ): Condition {
        if (after == null) {
            return DSL.trueCondition()
        }
        if (keyHashField != null) {
            val hashLiteral = CatalogTagKeys.mySqlLiteralKeyHash(
                after.keyHash ?: corrupt("Missing MySQL tag cursor hash"),
            )
            val bytesLiteral = CatalogTagKeys.mySqlRawBytes(after.keyBytes)
            val sameObjectSeek = keyHashField.gt(hashLiteral)
                .or(keyHashField.eq(hashLiteral).and(keyBytesField.gt(bytesLiteral)))
            return objectIdField.gt(after.objectId)
                .or(objectIdField.eq(after.objectId).and(sameObjectSeek))
        }
        val bytesLiteral = CatalogTagKeys.literalBytes(ctx, after.key)
        return objectIdField.gt(after.objectId)
            .or(objectIdField.eq(after.objectId).and(keyBytesField.gt(bytesLiteral)))
    }

    private fun chargeTagText(row: RawTagRow, currentTextChars: Long): Long {
        checkFieldLength("tag.key", row.key.length, limits.maxTagKeyChars, row.objectId)
        if (row.value != null) {
            checkFieldLength("tag.value", row.value.length, limits.maxTagValueChars, row.objectId)
        }
        val rowChars = row.key.length.toLong() + (row.value?.length ?: 0)
        return chargeCumulativeText(currentTextChars, rowChars, "View metadata")
    }

    private fun checkViewIdOrderAndProgress(ids: List<Long>, afterViewId: Long?, snapshotId: Long) {
        if (afterViewId != null && ids[0] <= afterViewId) {
            corrupt(
                "Catalog corruption: view page cursor did not advance past view_id=$afterViewId " +
                    "(got ${ids[0]}) at snapshot $snapshotId",
            )
        }
        val dup = ids.zipWithNext().firstOrNull { (left, right) -> left >= right }
        if (dup != null) {
            corrupt(
                "Catalog corruption: duplicate or unordered active ducklake_view row for " +
                    "view_id=${dup.first} at snapshot $snapshotId",
            )
        }
    }

    private fun checkTagPageOrderAndProgress(
        rows: List<RawTagRow>,
        after: TagCursor?,
        sqlKeyCap: Int,
        snapshotId: Long,
    ) {
        if (after != null) {
            val first = rows[0]
            if (first.objectId < after.objectId) {
                corrupt("Catalog corruption: tag page cursor regressed at snapshot $snapshotId")
            }
            val firstUntruncated = first.key.length <= sqlKeyCap
            if (firstUntruncated && compareTagOrder(first, after) <= 0) {
                corrupt(
                    "Catalog corruption: tag page cursor did not advance for " +
                        "object_id=${first.objectId} at snapshot $snapshotId",
                )
            }
        }
        for (i in 0 until rows.size - 1) {
            checkAdjacentTagPair(rows[i], rows[i + 1], sqlKeyCap, snapshotId)
        }
    }

    private fun checkAdjacentTagPair(left: RawTagRow, right: RawTagRow, sqlKeyCap: Int, snapshotId: Long) {
        if (left.objectId > right.objectId) {
            corrupt("Catalog corruption: unordered active ducklake_tag rows at snapshot $snapshotId")
        }
        val sameObject = left.objectId == right.objectId
        val untruncated = left.key.length <= sqlKeyCap && right.key.length <= sqlKeyCap
        if (!sameObject || !untruncated) {
            return
        }
        if (left.keyBytes.contentEquals(right.keyBytes)) {
            corrupt(
                "Catalog corruption: duplicate active ducklake_tag row for " +
                    "object_id=${left.objectId}, key='${left.key}' at snapshot $snapshotId",
            )
        }
        if (compareTagOrder(left, right) >= 0) {
            corrupt(
                "Catalog corruption: unordered active ducklake_tag rows for " +
                    "object_id=${left.objectId} at snapshot $snapshotId",
            )
        }
    }

    private fun compareTagOrder(left: TagKeyPosition, right: TagKeyPosition): Int {
        val objectCmp = left.objectId.compareTo(right.objectId)
        if (objectCmp != 0) {
            return objectCmp
        }
        val leftHash = left.keyHash
        val rightHash = right.keyHash
        if (isMySql && leftHash != null && rightHash != null) {
            val hashCmp = leftHash.compareTo(rightHash)
            if (hashCmp != 0) {
                return hashCmp
            }
        }
        return Arrays.compareUnsigned(left.keyBytes, right.keyBytes)
    }

    private fun requireViewId(viewId: Long?, snapshotId: Long): Long {
        if (viewId == null || viewId < 0) {
            corrupt("Catalog corruption: missing or negative ducklake_view.view_id at snapshot $snapshotId")
        }
        return viewId
    }

    private fun checkFieldLength(fieldName: String, length: Int, maxChars: Int, objectId: Long) {
        if (length > maxChars) {
            budgetExceeded("View $fieldName for view_id=$objectId exceeds the $maxChars character per-cell text budget")
        }
    }

    private fun chargeCumulativeText(currentTextChars: Long, delta: Long, label: String): Long {
        val updated = currentTextChars + delta
        if (updated > limits.maxTotalTextChars) {
            budgetExceeded("$label text exceeds the ${limits.maxTotalTextChars} character cumulative text budget")
        }
        return updated
    }

    private fun sqlCap(maxFieldChars: Int, remainingChars: Long): Int =
        minOf(maxFieldChars.toLong(), remainingChars).toInt()

    private fun corrupt(message: String): Nothing = throw DucklakeCatalogCorruptionException(message)

    private fun budgetExceeded(message: String): Nothing = throw DucklakeInvalidOperationException(message)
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

    private fun exactTagKeyCondition(keyField: Field<String>, tagKey: String): Condition =
        CatalogTagKeys.equalsExact(tx.dsl(), keyField, tagKey)

    private fun mySqlUtf8Literal(text: String): Field<String> =
        DSL.field("convert({0} using utf8mb4)", String::class.java, CatalogTagKeys.mySqlUtf8Bytes(text))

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

    private fun utf8Hex(text: String): String = CatalogTagKeys.utf8Hex(text)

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

        internal fun validateViewName(viewName: String) {
            if (viewName.length > ViewReadLimits.DEFAULT_MAX_VIEW_NAME_CHARS) {
                throw DucklakeInvalidOperationException(
                    "View name length (${viewName.length} chars) exceeds the " +
                        "${ViewReadLimits.DEFAULT_MAX_VIEW_NAME_CHARS} character limit",
                )
            }
        }

        internal fun validateViewDefinition(definition: ViewDefinition) {
            checkWriteLength("dialect", definition.dialect.length, ViewReadLimits.DEFAULT_MAX_DIALECT_CHARS)
            checkWriteLength("sql", definition.sql.length, ViewReadLimits.DEFAULT_MAX_VIEW_SQL_CHARS)
            val encodedAliasesLength = DucklakeQuotedList.encode(definition.columnAliases).length
            checkWriteLength("column_aliases", encodedAliasesLength, ViewReadLimits.DEFAULT_MAX_COLUMN_ALIASES_CHARS)
        }

        internal fun validateViewTag(key: String, value: String?) {
            checkWriteLength("tag key", key.length, ViewReadLimits.DEFAULT_MAX_TAG_KEY_CHARS)
            encodeStrictUtf8("key", key)
            if (value != null) {
                checkWriteLength("tag value", value.length, ViewReadLimits.DEFAULT_MAX_TAG_VALUE_CHARS)
                encodeStrictUtf8("value", value)
            }
        }

        internal fun validateViewTags(tags: Map<String, String?>) {
            for ((key, value) in tags) {
                validateViewTag(key, value)
            }
        }

        private fun checkWriteLength(label: String, length: Int, maxChars: Int) {
            if (length > maxChars) {
                throw DucklakeInvalidOperationException(
                    "View $label length ($length chars) exceeds the $maxChars character limit",
                )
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
