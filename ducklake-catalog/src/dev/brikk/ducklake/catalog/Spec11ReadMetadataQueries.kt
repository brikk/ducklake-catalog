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

import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.Table
import org.jooq.impl.DSL
import java.util.UUID

internal class Spec11ReadMetadataReader(private val queries: () -> Spec11ReadMetadataQueries) : DucklakeReadMetadata {
    override fun getReadMetadataCapabilities(): DucklakeReadMetadataCapabilities = queries().capabilities()

    override fun listSchemaMetadata(snapshotId: Long): List<DucklakeSchemaMetadata> = queries().schemas(snapshotId)

    override fun getFileReadMetadata(tableId: Long, snapshotId: Long): List<DucklakeFileReadMetadata> =
        queries().files(tableId, snapshotId)

    override fun getFileColumnMetadata(tableId: Long, snapshotId: Long): List<DucklakeFileColumnMetadata> =
        queries().fileStats(tableId, snapshotId)

    override fun getTableColumnMetadata(tableId: Long): List<DucklakeTableColumnMetadata> =
        queries().tableStats(tableId)
}

/** Raw rich metadata, deliberately separate from the guarded legacy hierarchy/projection adapter. */
internal class Spec11ReadMetadataQueries(private val ctx: DSLContext, private val route: Spec11ReadRoute) {
    private val observed = observedLayout(ctx, route)

    fun hierarchy(): Spec11HierarchyQueries = Spec11HierarchyQueries(ctx, ::requireSnapshot)

    fun capabilities(): DucklakeReadMetadataCapabilities {
        if (!route.duckDb) {
            invalid("DuckDB-only capabilities cannot represent this backend's provenance; use readBackendProfile")
        }
        val version = ctx.fetch("SELECT library_version,source_id FROM pragma_version()").single()
        val extensions = ctx.fetch(
            "SELECT extension_name,extension_version FROM duckdb_extensions() " +
                "WHERE loaded AND extension_name IN ('ducklake','quack')",
        ).associate { it.get(0, String::class.java) to it.get(1, String::class.java) }
        val unsigned = ctx.fetch("SELECT current_setting('allow_unsigned_extensions')").single()
            .get(0, Boolean::class.javaObjectType) ?: corrupt("NULL unsigned-extension setting")
        val driver = ctx.connectionResult { it.metaData.driverVersion }
        val snapshot = ctx.fetch("SELECT max(snapshot_id) FROM ducklake_snapshot").single()
            .get(0, Long::class.javaObjectType) ?: corrupt("missing visible snapshot")
        return DucklakeReadMetadataCapabilities(
            "1.1", snapshot, "duckdb", route.label,
            version.get(0, String::class.java) ?: corrupt("NULL engine version"),
            version.get(1, String::class.java) ?: corrupt("NULL engine source ID"),
            extensions["ducklake"], extensions["quack"], unsigned, driver, observed,
            true, true, true, true, true, false, false, false,
        )
    }

    fun schemas(snapshot: Long): List<DucklakeSchemaMetadata> {
        requireSnapshot(snapshot)
        val t = table("ducklake_schema", "s")
        val id = number("s", "schema_id")
        val uuid = DSL.field(DSL.name("s", "schema_uuid"), UUID::class.java)
        val begin = number("s", "begin_snapshot")
        val end = number("s", "end_snapshot")
        val name = text("s", "schema_name")
        val path = text("s", "path")
        val relative = flag("s", "path_is_relative")
        val parent = number("s", "parent_schema_id")
        val rows = ctx.select(id, uuid, begin, end, name, path, relative, parent).from(t)
            .where(active("s", snapshot)).orderBy(id).limit(MAX_ROWS + 1).fetch()
        return bounded(rows).map { r ->
            val schema = DucklakeSchema(
                required(r, id), required(r, uuid), required(r, begin), r.get(end), required(r, name), r.get(path),
                r.get(relative),
            )
            DucklakeSchemaMetadata(schema, nonNegativeOrNull(r.get(parent)))
        }
    }

    fun files(tableId: Long, snapshot: Long): List<DucklakeFileReadMetadata> {
        requireSnapshot(snapshot)
        val f = table("ducklake_data_file", "f")
        val d = table("ducklake_delete_file", "d")
        val id = number("f", "data_file_id")
        val count = number("f", "record_count")
        val groups = number("f", "row_group_count").`as`("data_row_groups")
        val delete = number("d", "delete_file_id")
        val deleteCount = number("d", "delete_count")
        val deleteFormat = text("d", "format")
        val deleteGroups = number("d", "row_group_count").`as`("delete_row_groups")
        val rows = ctx.select(id, count, groups, delete, deleteCount, deleteFormat, deleteGroups).from(f).leftJoin(d)
            .on(number("d", "data_file_id").eq(id)).and(number("d", "table_id").eq(tableId)).and(active("d", snapshot))
            .where(number("f", "table_id").eq(tableId)).and(active("f", snapshot))
            .orderBy(id, delete).limit(MAX_ROWS + 1).fetch()
        return bounded(rows).map { r ->
            DucklakeFileReadMetadata(
                tableId, required(r, id), nonNegative(required(r, count)), nonNegativeOrNull(r.get(groups)),
                r.get(delete), nonNegativeOrNull(r.get(deleteCount)), r.get(deleteFormat),
                nonNegativeOrNull(r.get(deleteGroups)),
            )
        }
    }

    fun fileStats(tableId: Long, snapshot: Long): List<DucklakeFileColumnMetadata> {
        requireSnapshot(snapshot)
        val s = table("ducklake_file_column_stats", "s")
        val f = table("ducklake_data_file", "f")
        val id = number("s", "data_file_id")
        val column = number("s", "column_id")
        val size = number("s", "column_size_bytes")
        val values = number("s", "value_count")
        val nulls = number("s", "null_count")
        val min = text("s", "min_value")
        val max = text("s", "max_value")
        val nan = flag("s", "contains_nan")
        val minExact = flag("s", "min_is_exact")
        val maxExact = flag("s", "max_is_exact")
        val rows = ctx.select(id, column, size, values, nulls, min, max, nan, minExact, maxExact).from(s).join(f)
            .on(number("f", "data_file_id").eq(id)).and(number("f", "table_id").eq(tableId))
            .where(number("s", "table_id").eq(tableId)).and(active("f", snapshot))
            .orderBy(id, column).limit(MAX_ROWS + 1).fetch()
        return bounded(rows).map { r ->
            val stats = DucklakeFileColumnStats(
                required(r, column), nonNegative(required(r, size)), nonNegativeOrNull(r.get(values)),
                nonNegativeOrNull(r.get(nulls)), r.get(min), r.get(max), r.get(nan),
            )
            DucklakeFileColumnMetadata(tableId, required(r, id), stats, r.get(minExact), r.get(maxExact))
        }
    }

    fun tableStats(tableId: Long): List<DucklakeTableColumnMetadata> {
        val t = table("ducklake_table_column_stats", "s")
        val column = number("s", "column_id")
        val nulls = flag("s", "contains_null")
        val nan = flag("s", "contains_nan")
        val min = text("s", "min_value")
        val max = text("s", "max_value")
        val minExact = flag("s", "min_is_exact")
        val maxExact = flag("s", "max_is_exact")
        val rows = ctx.select(column, nulls, nan, min, max, minExact, maxExact).from(t)
            .where(number("s", "table_id").eq(tableId)).orderBy(column).limit(MAX_ROWS + 1).fetch()
        return bounded(rows).map { r ->
            DucklakeTableColumnMetadata(
                tableId, required(r, column), r.get(nulls), r.get(nan), r.get(min), r.get(max),
                r.get(minExact), r.get(maxExact),
            )
        }
    }

    private fun requireSnapshot(snapshot: Long) {
        val snapshots = DSL.table(DSL.name("ducklake_snapshot"))
        val visible = DSL.field(DSL.name("snapshot_id"), Long::class.javaObjectType).eq(snapshot)
        if (snapshot < 0 || !ctx.fetchExists(ctx.selectOne().from(snapshots).where(visible).limit(1))) {
            invalid("snapshot $snapshot is not visible in this read session")
        }
    }

    private fun active(alias: String, snapshot: Long) = number(alias, "begin_snapshot").le(snapshot)
        .and(number(alias, "end_snapshot").isNull.or(number(alias, "end_snapshot").gt(snapshot)))

    private fun table(name: String, alias: String): Table<*> = DSL.table(DSL.name(name)).`as`(alias)

    private fun number(alias: String, name: String): Field<Long> =
        DSL.field(DSL.name(alias, name), Long::class.javaObjectType)

    private fun flag(alias: String, name: String): Field<Boolean> =
        DSL.field(DSL.name(alias, name), Boolean::class.javaObjectType)

    private fun text(alias: String, name: String): Field<String> =
        DSL.substring(DSL.field(DSL.name(alias, name), String::class.java), 1, MAX_TEXT + 1).`as`(name)

    private fun <T : Record> bounded(rows: List<T>): List<T> {
        if (rows.size > MAX_ROWS) invalid("result exceeds the $MAX_ROWS row budget")
        if (rows.any { row -> row.intoArray().any { it is String && it.length > MAX_TEXT } }) {
            invalid("text exceeds the $MAX_TEXT character budget")
        }
        return rows
    }

    private fun <T : Any> required(row: Record, field: Field<T>): T =
        row.get(field) ?: corrupt("NULL required ${field.name}")

    private fun nonNegative(value: Long): Long = value.also { if (it < 0) corrupt("negative count/identity $it") }

    private fun nonNegativeOrNull(value: Long?): Long? = value?.let(::nonNegative)

    private fun invalid(message: String): Nothing =
        throw DucklakeInvalidOperationException("Final-1.1 rich metadata: $message")

    private fun corrupt(message: String): Nothing =
        throw DucklakeCatalogCorruptionException("Final-1.1 rich metadata: $message")

    companion object {
        const val MAX_ROWS = 65536
        const val MAX_TEXT = 16384
        private const val MAX_LAYOUT_COLUMNS = 256
        private const val MAX_LAYOUT_TEXT = 128

        fun observedLayout(ctx: DSLContext, route: Spec11ReadRoute): List<DucklakeMetadataColumn> =
            observedLayout(ctx, route, REQUIRED)

        fun requirePlanningLayout(ctx: DSLContext, route: Spec11ReadRoute) {
            observedLayout(ctx, route, PLANNING_REQUIRED)
        }

        fun requireInlineRegistryLayout(ctx: DSLContext, route: Spec11ReadRoute) {
            val registry = mapOf("table_id" to "BIGINT", "schema_version" to "BIGINT", "table_name" to "VARCHAR")
            observedLayout(ctx, route, mapOf("ducklake_inlined_data_tables" to registry))
        }

        private fun observedLayout(
            ctx: DSLContext,
            route: Spec11ReadRoute,
            required: Map<String, Map<String, String>>,
        ): List<DucklakeMetadataColumn> {
            val columns = DSL.table(DSL.sql("information_schema.columns")).`as`("c")
            val rows = layoutColumns(ctx, route, columns, required.keys)
            if (rows.size > MAX_LAYOUT_COLUMNS) invalidLayout("physical layout exceeds the column budget")
            if (rows.any { column -> listOf(column.tableName, column.columnName, column.dataType).any(::tooLong) }) {
                invalidLayout("physical layout name/type exceeds the text budget")
            }
            required.forEach { (table, fields) ->
                fields.forEach { (name, type) ->
                    val named = rows.filter { it.tableName == table && it.columnName == name }
                    if (named.count { observedType(it, route) == type } != 1) {
                        invalidLayout("missing or mismatched physical column $table.$name ($type)")
                    }
                }
            }
            if (route == Spec11ReadRoute.POSTGRES) validatePostgresDimensions(ctx, columns, required)
            if (route == Spec11ReadRoute.MYSQL) Spec11MySqlLayout.validate(ctx, required)
            return rows.sortedWith(compareBy({ it.tableName }, { it.columnName }))
        }

        private fun layoutColumns(
            ctx: DSLContext,
            route: Spec11ReadRoute,
            columns: Table<*>,
            tables: Set<String>,
        ): List<DucklakeMetadataColumn> {
            fun field(name: String) = DSL.field(DSL.name("c", name), String::class.java)
            fun bounded(name: String) = DSL.substring(field(name), 1, MAX_LAYOUT_TEXT + 1)
            val tableNames = if (route == Spec11ReadRoute.MYSQL) {
                DSL.field("binary {0}", String::class.java, field("table_name"))
            } else {
                field("table_name")
            }
            return ctx.select(bounded("table_name"), bounded("column_name"), bounded("data_type")).from(columns)
                .where(field("table_catalog").eq(Spec11SqlBackend.catalog(ctx)))
                .and(field("table_schema").eq(Spec11SqlBackend.schema(ctx)))
                .and(tableNames.`in`(tables)).limit(MAX_LAYOUT_COLUMNS + 1)
                .fetch { DucklakeMetadataColumn(it.value1(), it.value2(), it.value3()) }
        }

        private fun observedType(column: DucklakeMetadataColumn, route: Spec11ReadRoute): String {
            if (route != Spec11ReadRoute.MYSQL) return metadataType(column.dataType, route)
            return when {
                column.columnName.endsWith("_uuid") && column.dataType == "text" -> "UUID"
                column.dataType == "tinyint" -> "BOOLEAN"
                column.dataType == "datetime" && column.columnName in TIMESTAMP_COLUMNS -> "TIMESTAMP WITH TIME ZONE"
                else -> metadataType(column.dataType, route)
            }
        }

        private fun tooLong(text: String): Boolean = text.length > MAX_LAYOUT_TEXT


        private fun validatePostgresDimensions(
            ctx: DSLContext,
            columns: Table<*>,
            required: Map<String, Map<String, String>>,
        ) {
            fun text(name: String) = DSL.field(DSL.name("c", name), String::class.java)
            fun number(name: String) = DSL.field(DSL.name("c", name), Int::class.javaObjectType)
            val rows = ctx.select(
                text("table_name"), text("column_name"), text("domain_name"), number("character_maximum_length"),
                number("datetime_precision"),
            ).from(columns)
                .where(text("table_catalog").eq(DSL.field("current_database()", String::class.java)))
                .and(text("table_schema").eq(DSL.field("current_schema()", String::class.java)))
                .and(text("table_name").`in`(required.keys)).limit(MAX_LAYOUT_COLUMNS + 1).fetch()
            if (rows.size > MAX_LAYOUT_COLUMNS) invalidLayout("physical layout exceeds the column budget")
            rows.filter { required[it.value1()]?.containsKey(it.value2()) == true }.forEach {
                val column = "${it.value1()}.${it.value2()}"
                if (it.value3() != null || it.value4() != null) invalidLayout("domain/narrowed metadata column $column")
                if (it.value2() in TIMESTAMP_COLUMNS && it.value5() != 6) {
                    invalidLayout("${it.value2()} precision must be 6")
                }
            }
        }

        private fun metadataType(type: String, route: Spec11ReadRoute): String {
            if (route.duckDb) return type
            return when (type) {
                "bigint" -> BIGINT
                "uuid" -> "UUID"
                "boolean" -> BOOLEAN
                "character varying", "text" -> VARCHAR
                "timestamp with time zone" -> TIMESTAMPTZ
                else -> type
            }
        }

        private fun invalidLayout(message: String): Nothing =
            throw DucklakeInvalidOperationException("Final-1.1 rich metadata: $message")

        private const val BIGINT = "BIGINT"
        private const val VARCHAR = "VARCHAR"
        private const val BOOLEAN = "BOOLEAN"
        private const val TIMESTAMPTZ = "TIMESTAMP WITH TIME ZONE"
        private val TIMESTAMP_COLUMNS = setOf("schedule_start", "snapshot_time")

        private val REQUIRED: Map<String, Map<String, String>> = mapOf(
            "ducklake_schema" to mapOf(
                "schema_id" to BIGINT, "schema_uuid" to "UUID", "begin_snapshot" to BIGINT, "end_snapshot" to BIGINT,
                "schema_name" to VARCHAR, "path" to VARCHAR, "path_is_relative" to BOOLEAN,
                "parent_schema_id" to BIGINT,
            ),
            "ducklake_data_file" to mapOf(
                "data_file_id" to BIGINT, "table_id" to BIGINT, "begin_snapshot" to BIGINT, "end_snapshot" to BIGINT,
                "record_count" to BIGINT, "row_group_count" to BIGINT, "path" to VARCHAR, "path_is_relative" to BOOLEAN,
            ),
            "ducklake_delete_file" to mapOf(
                "delete_file_id" to BIGINT, "data_file_id" to BIGINT, "table_id" to BIGINT, "begin_snapshot" to BIGINT,
                "end_snapshot" to BIGINT, "delete_count" to BIGINT, "format" to VARCHAR, "row_group_count" to BIGINT,
                "path" to VARCHAR, "path_is_relative" to BOOLEAN,
            ),
            "ducklake_file_column_stats" to mapOf(
                "data_file_id" to BIGINT, "table_id" to BIGINT, "column_id" to BIGINT, "column_size_bytes" to BIGINT,
                "value_count" to BIGINT, "null_count" to BIGINT, "contains_nan" to BOOLEAN, "min_value" to VARCHAR,
                "max_value" to VARCHAR, "min_is_exact" to BOOLEAN, "max_is_exact" to BOOLEAN,
            ),
            "ducklake_table_column_stats" to mapOf(
                "table_id" to BIGINT, "column_id" to BIGINT, "contains_null" to BOOLEAN, "contains_nan" to BOOLEAN,
                "min_value" to VARCHAR, "max_value" to VARCHAR, "min_is_exact" to BOOLEAN, "max_is_exact" to BOOLEAN,
            ),
            "ducklake_table" to mapOf(
                "table_id" to BIGINT, "table_uuid" to "UUID", "schema_id" to BIGINT, "begin_snapshot" to BIGINT,
                "end_snapshot" to BIGINT, "table_name" to VARCHAR, "path" to VARCHAR, "path_is_relative" to BOOLEAN,
            ),
            "ducklake_files_scheduled_for_deletion" to mapOf(
                "data_file_id" to BIGINT, "path" to VARCHAR, "path_is_relative" to BOOLEAN,
                "schedule_start" to TIMESTAMPTZ,
            ),
            "ducklake_column" to mapOf(
                "table_id" to BIGINT, "column_id" to BIGINT, "parent_column" to BIGINT, "nulls_allowed" to BOOLEAN,
                "column_name" to VARCHAR, "column_type" to VARCHAR, "initial_default" to VARCHAR,
                "default_value" to VARCHAR, "default_value_type" to VARCHAR, "default_value_dialect" to VARCHAR,
            ),
        )

        private val PLANNING_REQUIRED: Map<String, Map<String, String>> = REQUIRED + mapOf(
            "ducklake_data_file" to REQUIRED.getValue("ducklake_data_file") + mapOf(
                "file_order" to BIGINT, "file_format" to VARCHAR, "file_size_bytes" to BIGINT, "footer_size" to BIGINT,
                "row_id_start" to BIGINT, "partition_id" to BIGINT, "mapping_id" to BIGINT, "partial_max" to BIGINT,
            ),
            "ducklake_delete_file" to REQUIRED.getValue("ducklake_delete_file") + mapOf(
                "file_size_bytes" to BIGINT, "footer_size" to BIGINT, "partial_max" to BIGINT,
            ),
            "ducklake_column" to REQUIRED.getValue("ducklake_column") + mapOf(
                "begin_snapshot" to BIGINT, "end_snapshot" to BIGINT, "column_order" to BIGINT,
            ),
            "ducklake_snapshot" to mapOf(
                "snapshot_id" to BIGINT, "schema_version" to BIGINT, "snapshot_time" to TIMESTAMPTZ,
                "next_catalog_id" to BIGINT, "next_file_id" to BIGINT,
            ),
            "ducklake_snapshot_changes" to mapOf(
                "snapshot_id" to BIGINT, "changes_made" to VARCHAR, "author" to VARCHAR, "commit_message" to VARCHAR,
                "commit_extra_info" to VARCHAR,
            ),
            "ducklake_partition_info" to mapOf(
                "partition_id" to BIGINT, "table_id" to BIGINT, "begin_snapshot" to BIGINT, "end_snapshot" to BIGINT,
            ),
            "ducklake_partition_column" to mapOf(
                "partition_id" to BIGINT, "table_id" to BIGINT, "partition_key_index" to BIGINT, "column_id" to BIGINT,
                "transform" to VARCHAR,
            ),
            "ducklake_file_partition_value" to mapOf(
                "data_file_id" to BIGINT, "table_id" to BIGINT, "partition_key_index" to BIGINT,
                "partition_value" to VARCHAR,
            ),
            "ducklake_column_mapping" to mapOf(
                "mapping_id" to BIGINT, "table_id" to BIGINT, "type" to VARCHAR,
            ),
            "ducklake_name_mapping" to mapOf(
                "mapping_id" to BIGINT, "column_id" to BIGINT, "source_name" to VARCHAR, "target_field_id" to BIGINT,
                "parent_column" to BIGINT, "is_partition" to BOOLEAN,
            ),
        )
    }
}
