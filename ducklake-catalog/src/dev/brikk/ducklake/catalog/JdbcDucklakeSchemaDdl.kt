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
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_MACRO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_METADATA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TAG
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_VIEW
import java.util.UUID

/** Schema DDL inside one write transaction. */
internal class JdbcDucklakeSchemaDdl(private val tx: DucklakeWriteTransaction, private val metadata: MetadataQuery) {
    private val ctx get() = tx.dsl()

    fun createSchema(schemaName: String) {
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val schemaId = tx.allocateCatalogId()
        tx.recordChange(WriteChange.CreatedSchema(schemaName))
        tx.namespaces.requireSchemaAvailable(schemaName)
        val schemaUuid = UUID.fromString(JdbcDucklakeCatalog.newCatalogUuid())

        ctx.insertInto(sch)
            .set(sch.SCHEMA_ID, schemaId)
            .set(sch.SCHEMA_UUID, schemaUuid)
            .set(sch.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
            .set(sch.SCHEMA_NAME, schemaName)
            .set(sch.PATH, pathFromName(schemaUuid, schemaName))
            .set(sch.PATH_IS_RELATIVE, true)
            .execute()

        tx.incrementSchemaVersion()
    }

    fun dropSchema(schemaName: String) {
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val schemaId = tx.resolveSchemaId(schemaName)

        // Refuse on any active object, not just tables: upstream's loader throws ("could not find
        // schema that corresponds to the view entry") when a live view or macro points at an
        // end-snapshotted schema, taking the whole catalog down for DuckDB. Mirrors
        // DuckLakeSchemaEntry::TryDropSchema without CASCADE.
        val stillOwns = tx.activeObjectKindsInSchema(schemaId)
        if (stillOwns.isNotEmpty()) {
            throw DucklakeSchemaNotEmptyException(schemaName, stillOwns)
        }

        tx.recordChange(WriteChange.DroppedSchema(schemaId, schemaName))

        metadata.execute(
            ctx,
            ctx.update(sch)
                .set(sch.END_SNAPSHOT, tx.getNewSnapshotId())
                .where(sch.SCHEMA_ID.eq(schemaId))
                .and(sch.END_SNAPSHOT.isNull),
        )

        tx.incrementSchemaVersion()
    }

    /**
     * ducklake_schema has a PRIMARY KEY on schema_id (upstream DDL), so a rename cannot be a same-id
     * versioned-row replacement like a table rename. The renamed schema gets a new schema_id (the old
     * row is end-snapshotted, so time travel keeps resolving the old name) and every active
     * table/view/macro row in it is re-pointed through its own versioned-row replacement. The new
     * schema row keeps the old path, so schema-relative table paths resolve unchanged and no data
     * moves. Recorded as dropped+created: upstream's change vocabulary has no schema-rename type (its
     * parser throws on unknown types), and that pair is the conflict surface either way.
     */
    fun renameSchema(schemaName: String, newName: String) {
        val sch = DUCKLAKE_SCHEMA.`as`("sch")
        val schemaId = tx.resolveSchemaId(schemaName)

        val existing = metadata.fetchOne(
            ctx,
            ctx.selectFrom(sch)
                .where(sch.SCHEMA_ID.eq(schemaId))
                .and(activeAt(sch, tx.getCurrentSnapshotId())),
        ) ?: throw DucklakeEntityNotFoundException("schema", schemaName)

        tx.recordChange(WriteChange.DroppedSchema(schemaId, schemaName))
        tx.recordChange(WriteChange.CreatedSchema(newName))
        tx.namespaces.requireSchemaAvailable(newName)

        val newSchemaId = tx.allocateCatalogId()

        metadata.execute(
            ctx,
            ctx.update(sch)
                .set(sch.END_SNAPSHOT, tx.getNewSnapshotId())
                .where(sch.SCHEMA_ID.eq(schemaId))
                .and(sch.END_SNAPSHOT.isNull),
        )
        ctx.insertInto(sch)
            .set(sch.SCHEMA_ID, newSchemaId)
            // schema_id is the versioned row key and must change (upstream declares it PRIMARY KEY), but
            // schema_uuid is the logical identity and survives the rename.
            .set(sch.SCHEMA_UUID, existing.get(sch.SCHEMA_UUID))
            .set(sch.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
            .set(sch.SCHEMA_NAME, newName)
            .set(sch.PATH, existing.get(sch.PATH))
            .set(sch.PATH_IS_RELATIVE, existing.get(sch.PATH_IS_RELATIVE))
            .execute()

        repointTables(schemaId, newSchemaId)
        repointViews(schemaId, newSchemaId)
        repointMacros(schemaId, newSchemaId)
        moveSchemaSettings(schemaId, newSchemaId)
        copySchemaTags(schemaId, newSchemaId)

        tx.incrementSchemaVersion()
    }

    private fun repointTables(schemaId: Long, newSchemaId: Long) {
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val activeTables = metadata.fetch(
            ctx,
            ctx.selectFrom(tab)
                .where(tab.SCHEMA_ID.eq(schemaId))
                .and(activeAt(tab, tx.getCurrentSnapshotId())),
        )
        for (t in activeTables) {
            val tableId = t.get(tab.TABLE_ID)!!
            metadata.execute(
                ctx,
                ctx.update(tab)
                    .set(tab.END_SNAPSHOT, tx.getNewSnapshotId())
                    .where(tab.TABLE_ID.eq(tableId))
                    .and(tab.END_SNAPSHOT.isNull),
            )
            ctx.insertInto(tab)
                .set(tab.TABLE_ID, tableId)
                .set(tab.TABLE_UUID, t.get(tab.TABLE_UUID))
                .set(tab.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
                .set(tab.SCHEMA_ID, newSchemaId)
                .set(tab.TABLE_NAME, t.get(tab.TABLE_NAME))
                .set(tab.PATH, t.get(tab.PATH))
                .set(tab.PATH_IS_RELATIVE, t.get(tab.PATH_IS_RELATIVE))
                .execute()
            tx.recordChange(WriteChange.AlteredTable(tableId))
            // Re-pointing schema_id changes the table's definition: record a new schema version for it
            // so schema-version reads resolve the move.
            tx.incrementSchemaVersion(tableId)
        }
    }

    private fun repointViews(schemaId: Long, newSchemaId: Long) {
        val view = DUCKLAKE_VIEW.`as`("view")
        val activeViews = metadata.fetch(
            ctx,
            ctx.selectFrom(view)
                .where(view.SCHEMA_ID.eq(schemaId))
                .and(activeAt(view, tx.getCurrentSnapshotId())),
        )
        for (v in activeViews) {
            val viewId = v.get(view.VIEW_ID)!!
            metadata.execute(
                ctx,
                ctx.update(view)
                    .set(view.END_SNAPSHOT, tx.getNewSnapshotId())
                    .where(view.VIEW_ID.eq(viewId))
                    .and(view.END_SNAPSHOT.isNull),
            )
            ctx.insertInto(view)
                .set(view.VIEW_ID, viewId)
                .set(view.VIEW_UUID, v.get(view.VIEW_UUID))
                .set(view.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
                .set(view.SCHEMA_ID, newSchemaId)
                .set(view.VIEW_NAME, v.get(view.VIEW_NAME))
                .set(view.DIALECT, v.get(view.DIALECT))
                .set(view.SQL, v.get(view.SQL))
                .set(view.COLUMN_ALIASES, v.get(view.COLUMN_ALIASES))
                .execute()
            tx.recordChange(WriteChange.AlteredView(viewId))
        }
    }

    /**
     * This connector never creates macros, but a DuckDB writer may have. Their impl/parameter rows key
     * on macro_id, so re-pointing the ducklake_macro row is the whole move. No macro-alter change type
     * exists; the schema-level dropped+created covers the conflict surface.
     */
    private fun repointMacros(schemaId: Long, newSchemaId: Long) {
        val macro = DUCKLAKE_MACRO.`as`("macro")
        val activeMacros = metadata.fetch(
            ctx,
            ctx.selectFrom(macro)
                .where(macro.SCHEMA_ID.eq(schemaId))
                .and(activeAt(macro, tx.getCurrentSnapshotId())),
        )
        for (m in activeMacros) {
            val macroId = m.get(macro.MACRO_ID)
            metadata.execute(
                ctx,
                ctx.update(macro)
                    .set(macro.END_SNAPSHOT, tx.getNewSnapshotId())
                    .where(macro.SCHEMA_ID.eq(schemaId))
                    .and(macro.MACRO_ID.eq(macroId))
                    .and(macro.END_SNAPSHOT.isNull),
            )
            ctx.insertInto(macro)
                .set(macro.SCHEMA_ID, newSchemaId)
                .set(macro.MACRO_ID, macroId)
                .set(macro.MACRO_NAME, m.get(macro.MACRO_NAME))
                .set(macro.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
                .execute()
        }
    }

    /**
     * Schema-scoped settings are unversioned and schema_id is never reused, so they move to the
     * replacement id; otherwise a rename would lose settings such as data_inlining_row_limit.
     */
    private fun moveSchemaSettings(schemaId: Long, newSchemaId: Long) {
        val meta = DUCKLAKE_METADATA.`as`("meta")
        metadata.execute(
            ctx,
            ctx.update(meta)
                .set(meta.SCOPE_ID, newSchemaId)
                .where(meta.SCOPE.eq(SCHEMA_SETTING_SCOPE))
                .and(meta.SCOPE_ID.eq(schemaId)),
        )
    }

    /**
     * Tags (including comments) are snapshot-versioned: the old-id rows stay for time travel and each
     * active tag is copied to the replacement schema id at the rename snapshot.
     */
    private fun copySchemaTags(schemaId: Long, newSchemaId: Long) {
        val tag = DUCKLAKE_TAG.`as`("tag")
        val activeTags = metadata.fetch(
            ctx,
            ctx.select(tag.KEY, tag.VALUE)
                .from(tag)
                .where(tag.OBJECT_ID.eq(schemaId))
                .and(activeAt(tag, tx.getCurrentSnapshotId())),
        )
        if (activeTags.isEmpty()) return
        metadata.execute(
            ctx,
            ctx.update(tag)
                .set(tag.END_SNAPSHOT, tx.getNewSnapshotId())
                .where(tag.OBJECT_ID.eq(schemaId))
                .and(tag.END_SNAPSHOT.isNull),
        )
        activeTags.forEach { oldTag ->
            ctx.insertInto(tag)
                .set(tag.OBJECT_ID, newSchemaId)
                .set(tag.BEGIN_SNAPSHOT, tx.getNewSnapshotId())
                .set(tag.KEY, oldTag.get(tag.KEY))
                .set(tag.VALUE, oldTag.get(tag.VALUE))
                .execute()
        }
    }

    private companion object {
        const val SCHEMA_SETTING_SCOPE = "schema"
    }
}

/**
 * Default storage directory for a new schema/table: `<name>/` when the name is path-safe
 * (`[A-Za-z0-9_-]`), otherwise `<uuid>/`, as upstream `DuckLakeCatalog::GeneratePathFromName`.
 * A name with spaces, dots, slashes or non-ASCII would otherwise become a hazardous or non-portable
 * directory name.
 */
internal fun pathFromName(uuid: UUID, name: String): String {
    val safe = name.isNotEmpty() && name.all { it.isPathSafe() }
    return (if (safe) name else uuid.toString()) + "/"
}

private fun Char.isPathSafe(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this == '_' || this == '-'
