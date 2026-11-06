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
import org.jooq.Record
import org.jooq.impl.DSL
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
internal class JdbcDucklakeViewChanges(private val tx: DucklakeWriteTransaction, private val metadata: MetadataQuery) {

    fun createView(schemaName: String, viewName: String, definition: ViewDefinition, tags: Map<String, String?>) {
        val schemaId = tx.resolveSchemaId(schemaName)
        val viewId = tx.allocateCatalogId()
        tx.recordChange(WriteChange.CreatedView(schemaId, schemaName, viewName))
        tx.namespaces.requireRelationAvailable(schemaId, viewName)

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
    ) {
        val schemaId = tx.resolveSchemaId(schemaName)
        val view = resolveActiveViewRow(schemaId, viewName)

        endSnapshotActiveView(view.viewId)
        insertViewRow(view.viewId, view.viewUuid, schemaId, viewName, definition)
        // Wholesale replace: every tag then begins with the view row, which upstream's per-snapshot
        // view load expects.
        endSnapshotActiveViewTags(view.viewId)
        insertViewTags(view.viewId, tags)
        tx.recordChange(WriteChange.AlteredView(view.viewId))
        tx.incrementSchemaVersion()
    }

    private fun resolveActiveViewRow(schemaId: Long, viewName: String): ActiveViewRow {
        val view = DUCKLAKE_VIEW.`as`("view")
        val row: Record? = tx.dsl().select(
            view.VIEW_ID,
            view.VIEW_UUID,
            view.SCHEMA_ID,
            view.VIEW_NAME,
            view.DIALECT,
            view.SQL,
            view.COLUMN_ALIASES,
        )
            .from(view)
            .where(view.SCHEMA_ID.eq(schemaId))
            .and(CatalogIdentifiers.matches(tx.dsl(), view.VIEW_NAME, viewName))
            .and(activeAt(view, tx.getCurrentSnapshotId()))
            .limit(2)
            .fetchOne()
        if (row == null) {
            throw DucklakeEntityNotFoundException("view", "schema_id=$schemaId, view_name=$viewName")
        }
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
        for ((key, value) in tags) {
            if (value == null) {
                continue
            }
            tx.dsl().insertInto(tag)
                .set(tag.OBJECT_ID, viewId)
                .set(tag.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
                .set(DSL.field(DSL.quotedName("key"), String::class.java), key)
                .set(DSL.field(DSL.quotedName("value"), String::class.java), value)
                .execute()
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

    private fun endSnapshotActiveView(viewId: Long) {
        val view = DUCKLAKE_VIEW.`as`("view")
        val updatedRows = metadata.execute(
            tx.dsl(),
            tx.dsl().update(view)
                .set(view.END_SNAPSHOT, tx.getNewSnapshotId())
                .where(view.VIEW_ID.eq(viewId))
                .and(view.END_SNAPSHOT.isNull),
        )
        if (updatedRows == 0) {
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
    ) {
        /** Aliases to carry into a re-inserted row; refuses to launder a malformed payload. */
        fun columnAliasesForReinsert(operation: String): List<String> =
            columnAliases ?: throw DucklakeCatalogCorruptionException(
                "Cannot $operation view $viewName: its ducklake_view.column_aliases is not a spec quoted list " +
                    "(written by a non-conformant writer; drop and recreate it instead): $rawColumnAliases",
            )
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
