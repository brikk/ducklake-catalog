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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN_MAPPING
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_COLUMN_TAG
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DELETE_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_INLINED_DATA_TABLES
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_MACRO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_MACRO_IMPL
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_MACRO_PARAMETERS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_NAME_MAPPING
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_COLUMN
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_PARTITION_INFO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA_VERSIONS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SNAPSHOT
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SORT_EXPRESSION
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SORT_INFO
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE_COLUMN_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TABLE_STATS
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_TAG
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_VIEW
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Table
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL

/**
 * Catalog rows that no snapshot can see any more. A retired row whose `[begin_snapshot, end_snapshot)`
 * contains no surviving snapshot stays dead forever: snapshots are only deleted, and new ids exceed
 * every closed range. Every query runs on [ctx], the caller's maintenance transaction.
 */
internal class JdbcDucklakeExpiredObjects(private val ctx: DSLContext, private val metadata: MetadataQuery) {

    /** No surviving snapshot in the half-open `[begin, end)`; only end-snapshotted rows match. */
    fun noSurvivor(begin: Field<Long?>, end: Field<Long?>): Condition {
        val surv = DUCKLAKE_SNAPSHOT.`as`("surv")
        return end.isNotNull.and(DSL.notExists(ctx.selectOne().from(surv)
            .where(surv.SNAPSHOT_ID.ge(begin)).and(surv.SNAPSHOT_ID.lt(end))))
    }

    /** Ascending ids above [after] of tables with an expired data or delete file, or fully expired. */
    fun tablesWithExpiredFiles(after: Long, limit: Int): List<Long> {
        val data = DUCKLAKE_DATA_FILE.`as`("df")
        val delete = DUCKLAKE_DELETE_FILE.`as`("delf")
        // Each probe is bounded: DISTINCT table ids above the cursor, LIMIT applied in SQL.
        fun page(table: Table<*>, tableId: Field<Long?>, begin: Field<Long?>, end: Field<Long?>) =
            ctx.selectDistinct(tableId).from(table).where(tableId.gt(after)).and(noSurvivor(begin, end))
                .orderBy(tableId).limit(limit).fetch(tableId).filterNotNull()
        val fromData = page(data, data.TABLE_ID, data.BEGIN_SNAPSHOT, data.END_SNAPSHOT)
        val fromDelete = page(delete, delete.TABLE_ID, delete.BEGIN_SNAPSHOT, delete.END_SNAPSHOT)
        val deadTables = findDeadTableIds(after, limit)
        return (fromData + fromDelete + deadTables).toSortedSet().take(limit)
    }

    /** One bounded page (ascending, ids after [after]) of fully-expired dropped tables. */
    fun findDeadTableIds(after: Long, limit: Int): List<Long> {
        val t1 = DUCKLAKE_TABLE.`as`("t1")
        val t2 = DUCKLAKE_TABLE.`as`("t2")
        val surv = DUCKLAKE_SNAPSHOT.`as`("surv")
        val surv2 = DUCKLAKE_SNAPSHOT.`as`("surv2")
        val survivesT2 = DSL.exists(ctx.selectOne().from(surv2)
            .where(surv2.SNAPSHOT_ID.ge(t2.BEGIN_SNAPSHOT)).and(surv2.SNAPSHOT_ID.lt(t2.END_SNAPSHOT)))
        return ctx.selectDistinct(t1.TABLE_ID).from(t1)
            .where(t1.END_SNAPSHOT.isNotNull).and(t1.TABLE_ID.gt(after))
            .and(DSL.notExists(ctx.selectOne().from(surv)
                .where(surv.SNAPSHOT_ID.ge(t1.BEGIN_SNAPSHOT)).and(surv.SNAPSHOT_ID.lt(t1.END_SNAPSHOT))))
            .and(DSL.notExists(ctx.selectOne().from(t2)
                .where(t2.TABLE_ID.eq(t1.TABLE_ID))
                .and(t2.END_SNAPSHOT.isNull.or(survivesT2))))
            .orderBy(t1.TABLE_ID).limit(limit)
            .fetch(t1.TABLE_ID)
    }

    /** Deletes every `table_id`-keyed metadata row of fully-expired dropped tables. */
    fun deleteDeadTableMetadata(deadTableIds: List<Long>) {
        fun delete(table: Table<*>, tableId: Field<Long?>) {
            metadata.execute(ctx, ctx.deleteFrom(table).where(tableId.`in`(deadTableIds)))
        }
        delete(DUCKLAKE_TABLE_STATS, DUCKLAKE_TABLE_STATS.TABLE_ID)
        delete(DUCKLAKE_TABLE_COLUMN_STATS, DUCKLAKE_TABLE_COLUMN_STATS.TABLE_ID)
        delete(DUCKLAKE_PARTITION_INFO, DUCKLAKE_PARTITION_INFO.TABLE_ID)
        delete(DUCKLAKE_PARTITION_COLUMN, DUCKLAKE_PARTITION_COLUMN.TABLE_ID)
        delete(DUCKLAKE_COLUMN_TAG, DUCKLAKE_COLUMN_TAG.TABLE_ID)
        delete(DUCKLAKE_COLUMN, DUCKLAKE_COLUMN.TABLE_ID)
        delete(DUCKLAKE_SORT_EXPRESSION, DUCKLAKE_SORT_EXPRESSION.TABLE_ID)
        delete(DUCKLAKE_SORT_INFO, DUCKLAKE_SORT_INFO.TABLE_ID)
        delete(DUCKLAKE_SCHEMA_VERSIONS, DUCKLAKE_SCHEMA_VERSIONS.TABLE_ID)
        // Only the directory rows: the physical inlined tables were named by deadInlinedTableNames and
        // are dropped after commit.
        delete(DUCKLAKE_INLINED_DATA_TABLES, DUCKLAKE_INLINED_DATA_TABLES.TABLE_ID)
        delete(DUCKLAKE_COLUMN_MAPPING, DUCKLAKE_COLUMN_MAPPING.TABLE_ID)
        // Last: the other rows reference table_id.
        delete(DUCKLAKE_TABLE, DUCKLAKE_TABLE.TABLE_ID)
    }

    /**
     * Names of the dynamic per-table tables owned by fully-expired dropped tables: every
     * `ducklake_inlined_data_<tableId>_<schemaVersion>` registered in `ducklake_inlined_data_tables`
     * plus the lazily-created `ducklake_inlined_delete_<tableId>` (upstream drops both,
     * `ducklake_metadata_manager.cpp` DeleteInlinedDataTables / inlined delete table cleanup).
     * Must be read inside the expire transaction, before the directory rows are deleted.
     */
    fun deadInlinedTableNames(deadTableIds: List<Long>): List<String> {
        if (deadTableIds.isEmpty()) {
            return emptyList()
        }
        val inlinedTables = DUCKLAKE_INLINED_DATA_TABLES.`as`("inlined")
        val names = ArrayList<String>()
        ctx.select(inlinedTables.TABLE_ID, inlinedTables.SCHEMA_VERSION)
            .from(inlinedTables)
            .where(inlinedTables.TABLE_ID.`in`(deadTableIds))
            .fetch()
            .forEach { r ->
                val tid = r.value1()
                val sv = r.value2()
                if (tid != null && sv != null) {
                    names.add(InlinedDataTables.tableName(tid, sv))
                }
            }
        for (tid in deadTableIds) {
            names.add("ducklake_inlined_delete_$tid")
        }
        return names
    }

    /**
     * Drops the dynamic inlined tables of fully-expired dropped tables. Runs on an autocommit
     * connection after the metadata transaction committed: MySQL commits implicitly on any DDL, so a
     * `DROP TABLE` inside the expire would make its earlier deletes permanent even if a later
     * statement failed. A failed drop leaves an unreferenced physical table behind (logged), never
     * inconsistent metadata. `IF EXISTS` because most tables never created their inlined-delete table.
     */
    fun dropDeadInlinedTables(tableNames: List<String>) {
        for (name in tableNames) {
            try {
                metadata.execute(ctx, ctx.dropTableIfExists(DSL.table(DSL.name(name))))
            }
            catch (e: DataAccessException) {
                log.log(
                    System.Logger.Level.WARNING,
                    "expire_snapshots: metadata for {0} was removed but the physical table could not be dropped: {1}",
                    name, e.message,
                )
            }
        }
    }

    /**
     * Dead schema/view/macro/tag metadata plus name-mapping rows orphaned by [deleteDeadTableMetadata].
     * Views and macros are versioned like tables (same half-open survivor test); a schema has a single
     * PK row. Runs after the table-metadata cleanup so it sees that state: a dead schema can only go
     * once its tables' rows are gone, and an orphaned name mapping is one whose `mapping_id` lost its
     * `ducklake_column_mapping` owner.
     */
    fun deleteDeadSchemaViewMacroMetadata() {
        val deadViewIds = findDeadViewIds()
        if (deadViewIds.isNotEmpty()) {
            metadata.execute(ctx, ctx.deleteFrom(DUCKLAKE_VIEW).where(DUCKLAKE_VIEW.VIEW_ID.`in`(deadViewIds)))
        }
        val deadMacroIds = findDeadMacroIds()
        if (deadMacroIds.isNotEmpty()) {
            metadata.execute(ctx, ctx.deleteFrom(DUCKLAKE_MACRO_IMPL)
                .where(DUCKLAKE_MACRO_IMPL.MACRO_ID.`in`(deadMacroIds)))
            metadata.execute(ctx, ctx.deleteFrom(DUCKLAKE_MACRO_PARAMETERS)
                .where(DUCKLAKE_MACRO_PARAMETERS.MACRO_ID.`in`(deadMacroIds)))
            metadata.execute(ctx, ctx.deleteFrom(DUCKLAKE_MACRO).where(DUCKLAKE_MACRO.MACRO_ID.`in`(deadMacroIds)))
        }
        // Upstream removes dead ducklake_tag rows with the same half-open survivor test.
        val surv = DUCKLAKE_SNAPSHOT.`as`("tagsurv")
        metadata.execute(
            ctx,
            ctx.deleteFrom(DUCKLAKE_TAG)
                .where(DUCKLAKE_TAG.END_SNAPSHOT.isNotNull)
                .andNotExists(
                    ctx.selectOne().from(surv)
                        .where(surv.SNAPSHOT_ID.ge(DUCKLAKE_TAG.BEGIN_SNAPSHOT))
                        .and(surv.SNAPSHOT_ID.lt(DUCKLAKE_TAG.END_SNAPSHOT)),
                ),
        )
        // mapping_id originates in ducklake_column_mapping, so one without an owner there is dead.
        metadata.execute(ctx, ctx.deleteFrom(DUCKLAKE_NAME_MAPPING)
            .where(DUCKLAKE_NAME_MAPPING.MAPPING_ID.notIn(
                ctx.select(DUCKLAKE_COLUMN_MAPPING.MAPPING_ID).from(DUCKLAKE_COLUMN_MAPPING))))
        deleteDeadSchemas()
    }

    /**
     * Dead schemas last: every row dead and nothing (live or dead-but-surviving) still references the
     * schema_id. The survivor test already implies emptiness; the extra check keeps the delete from
     * ever stranding a referencing row.
     */
    private fun deleteDeadSchemas() {
        val deadSchemaIds = findDeadSchemaIds()
        if (deadSchemaIds.isEmpty()) return
        val tab = DUCKLAKE_TABLE.`as`("tab")
        val vw = DUCKLAKE_VIEW.`as`("vw")
        val mac = DUCKLAKE_MACRO.`as`("mac")
        val referenced: Set<Long> = (
            ctx.select(tab.SCHEMA_ID).from(tab).where(tab.SCHEMA_ID.`in`(deadSchemaIds)).fetch(tab.SCHEMA_ID) +
                ctx.select(vw.SCHEMA_ID).from(vw).where(vw.SCHEMA_ID.`in`(deadSchemaIds)).fetch(vw.SCHEMA_ID) +
                ctx.select(mac.SCHEMA_ID).from(mac).where(mac.SCHEMA_ID.`in`(deadSchemaIds)).fetch(mac.SCHEMA_ID)
            ).filterNotNull().toSet()
        val removable = deadSchemaIds.filterNot { it in referenced }
        if (removable.isNotEmpty()) {
            metadata.execute(ctx, ctx.deleteFrom(DUCKLAKE_SCHEMA).where(DUCKLAKE_SCHEMA.SCHEMA_ID.`in`(removable)))
        }
    }

    private fun findDeadViewIds(): List<Long> {
        val v1 = DUCKLAKE_VIEW.`as`("v1")
        val v2 = DUCKLAKE_VIEW.`as`("v2")
        val surv = DUCKLAKE_SNAPSHOT.`as`("surv")
        val surv2 = DUCKLAKE_SNAPSHOT.`as`("surv2")
        val survivesV2 = DSL.exists(ctx.selectOne().from(surv2)
            .where(surv2.SNAPSHOT_ID.ge(v2.BEGIN_SNAPSHOT)).and(surv2.SNAPSHOT_ID.lt(v2.END_SNAPSHOT)))
        return ctx.select(v1.VIEW_ID).from(v1)
            .where(v1.END_SNAPSHOT.isNotNull)
            .and(DSL.notExists(ctx.selectOne().from(surv)
                .where(surv.SNAPSHOT_ID.ge(v1.BEGIN_SNAPSHOT)).and(surv.SNAPSHOT_ID.lt(v1.END_SNAPSHOT))))
            .and(DSL.notExists(ctx.selectOne().from(v2)
                .where(v2.VIEW_ID.eq(v1.VIEW_ID))
                .and(v2.END_SNAPSHOT.isNull.or(survivesV2))))
            .fetch(v1.VIEW_ID)
            .distinct()
    }

    private fun findDeadMacroIds(): List<Long> {
        val m1 = DUCKLAKE_MACRO.`as`("m1")
        val m2 = DUCKLAKE_MACRO.`as`("m2")
        val surv = DUCKLAKE_SNAPSHOT.`as`("surv")
        val surv2 = DUCKLAKE_SNAPSHOT.`as`("surv2")
        val survivesM2 = DSL.exists(ctx.selectOne().from(surv2)
            .where(surv2.SNAPSHOT_ID.ge(m2.BEGIN_SNAPSHOT)).and(surv2.SNAPSHOT_ID.lt(m2.END_SNAPSHOT)))
        return ctx.select(m1.MACRO_ID).from(m1)
            .where(m1.END_SNAPSHOT.isNotNull)
            .and(DSL.notExists(ctx.selectOne().from(surv)
                .where(surv.SNAPSHOT_ID.ge(m1.BEGIN_SNAPSHOT)).and(surv.SNAPSHOT_ID.lt(m1.END_SNAPSHOT))))
            .and(DSL.notExists(ctx.selectOne().from(m2)
                .where(m2.MACRO_ID.eq(m1.MACRO_ID))
                .and(m2.END_SNAPSHOT.isNull.or(survivesM2))))
            .fetch(m1.MACRO_ID)
            .distinct()
    }

    private fun findDeadSchemaIds(): List<Long> {
        val s1 = DUCKLAKE_SCHEMA.`as`("s1")
        val surv = DUCKLAKE_SNAPSHOT.`as`("surv")
        // ducklake_schema has a PK on schema_id, so a dead schema is simply an end-snapshotted row with
        // no surviving snapshot in [begin, end).
        return ctx.select(s1.SCHEMA_ID).from(s1)
            .where(s1.END_SNAPSHOT.isNotNull)
            .and(DSL.notExists(ctx.selectOne().from(surv)
                .where(surv.SNAPSHOT_ID.ge(s1.BEGIN_SNAPSHOT)).and(surv.SNAPSHOT_ID.lt(s1.END_SNAPSHOT))))
            .fetch(s1.SCHEMA_ID)
            .distinct()
    }

    private companion object {
        val log: System.Logger = System.getLogger(JdbcDucklakeCatalog::class.java.name)
    }
}
