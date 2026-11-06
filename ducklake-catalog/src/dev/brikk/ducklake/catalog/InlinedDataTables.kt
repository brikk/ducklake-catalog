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

import org.jooq.SQLDialect

/**
 * The physical `ducklake_inlined_data_<tableId>_<schemaVersion>` tables, as upstream creates them
 * (`DuckLakeMetadataManager::GetInlinedTableQuery` / `InlinedTableDdlSql` / `GetColumnType`).
 *
 * DuckDB picks the inlined table to INSERT into by `MAX(schema_version)` in
 * `ducklake_inlined_data_tables` (`LatestInlinedTableQuery`), so every column-schema change on a
 * table that already has inlined tables must register a new one for the new schema version —
 * otherwise DuckDB's next inlined INSERT targets the old-schema table (upstream
 * `ducklake_transaction_state.cpp` `column_schema_change` → `WriteNewInlinedTables`).
 *
 * Column types are the backend's PHYSICAL types, which is what [InlinedValues] decodes on the way
 * back out:
 *  - PostgreSQL (`PostgresMetadataManager::TypeIsNativelySupported` / `GetColumnTypeInternal`):
 *    nested types, `uint64`, `int128`, `uint128`, `date`, every `timestamp*` → `VARCHAR`;
 *    `varchar` / `blob` / `json` → `BYTEA`; `float64` → `DOUBLE PRECISION`; `int8` → `SMALLINT`;
 *    `uint8` / `uint16` → `INTEGER`; `uint32` → `BIGINT`; `float32` → `REAL`.
 *  - DuckDB: DuckDB type names, nested as
 *    `STRUCT(a T, …)`, `T[]`, `MAP(K, V)`.
 *  - MySQL: physical inline DDL is refused until it has a safe preparation/publication protocol
 *    and verified backend type rendering. Its implicit commits cannot be rolled back with metadata.
 */
internal object InlinedDataTables {
    data class MetadataColumns(val rowId: String, val beginSnapshot: String, val endSnapshot: String) {
        val names: List<String> get() = listOf(rowId, beginSnapshot, endSnapshot)
    }

    /** Row id, begin and end snapshot lead every inline table; payload columns follow. */
    const val METADATA_COLUMN_COUNT = 3
    const val FIRST_PAYLOAD_ORDINAL = METADATA_COLUMN_COUNT + 1

    private val LEGACY_COLUMNS = MetadataColumns("row_id", "begin_snapshot", "end_snapshot")
    val PREFIXED_COLUMNS = MetadataColumns("_ducklake_row_id", "_ducklake_begin_snapshot", "_ducklake_end_snapshot")

    /** Exact known layouts only; an unknown version must not bind a user column as metadata. */
    fun metadataColumns(version: String?): MetadataColumns = when (version) {
        "0.1", "0.2", "0.3-dev1", "0.3", "0.4-dev1", "0.4", "1.0" -> LEGACY_COLUMNS
        "1.1-dev1" -> PREFIXED_COLUMNS
        else -> throw DucklakeInvalidOperationException("Unknown inlined metadata layout for catalog version $version")
    }

    /** Final-1.1 names are read-only opt-in; createTableSql still uses the separate DDL descriptor. */
    fun readMetadataColumns(version: String?, spec11Reads: Boolean): MetadataColumns =
        if (version == "1.1" && spec11Reads) PREFIXED_COLUMNS else metadataColumns(version)

    /** Upstream `DuckLakeUtil::IsInlinedSystemColumn`. */
    private val SYSTEM_COLUMNS = setOf(
        "row_id", "begin_snapshot", "end_snapshot", "_ducklake_internal_snapshot_id", "_ducklake_internal_row_id",
    )

    fun isSystemColumn(name: String): Boolean = name.lowercase() in SYSTEM_COLUMNS

    fun requireNonSystemColumn(name: String) {
        if (isSystemColumn(name)) {
            throw DucklakeInvalidOperationException(
                "Column name '$name' is reserved by DuckLake for internal use when data inlining is enabled",
            )
        }
    }

    /** PostgreSQL `NAMEDATALEN - 1`; DuckDB has no practical limit (upstream `MaxIdentifierLength`). */
    private const val POSTGRES_MAX_IDENTIFIER = 63

    /** DuckLake type name → DuckDB type name (`DuckLakeTypes::FromString` reversed). */
    private val DUCKDB_TYPE_NAMES = mapOf(
        "boolean" to "BOOLEAN", "int8" to "TINYINT", "int16" to "SMALLINT", "int32" to "INTEGER", "int64" to "BIGINT",
        "int128" to "HUGEINT", "uint8" to "UTINYINT", "uint16" to "USMALLINT", "uint32" to "UINTEGER",
        "uint64" to "UBIGINT",
        "uint128" to "UHUGEINT", "float32" to "FLOAT", "float64" to "DOUBLE", "time" to "TIME", "time_ns" to "TIME_NS",
        "date" to "DATE", "timestamp" to "TIMESTAMP", "timestamp_us" to "TIMESTAMP", "timestamp_ms" to "TIMESTAMP_MS",
        "timestamp_ns" to "TIMESTAMP_NS", "timestamp_s" to "TIMESTAMP_S", "timestamptz" to "TIMESTAMP WITH TIME ZONE",
        "timetz" to "TIME WITH TIME ZONE", "interval" to "INTERVAL", "varchar" to "VARCHAR", "blob" to "BLOB",
        "uuid" to "UUID", "json" to "JSON", "variant" to "VARIANT",
    )

    /** How PostgreSQL stores an inlined column: the DDL type and the `information_schema` `data_type`. */
    enum class PostgresStorage(val ddl: String, val dataType: String) {
        TEXT("VARCHAR", "character varying"),
        BYTES("BYTEA", "bytea"),
        BOOLEAN("BOOLEAN", "boolean"),
        SMALLINT("SMALLINT", "smallint"),
        INTEGER("INTEGER", "integer"),
        BIGINT("BIGINT", "bigint"),
        REAL("REAL", "real"),
        DOUBLE("DOUBLE PRECISION", "double precision"),
        TIME("TIME", "time without time zone"),
        TIMETZ("TIME WITH TIME ZONE", "time with time zone"),
        UUID("UUID", "uuid"),
        INTERVAL("INTERVAL", "interval"),
    }

    /** Types PostgreSQL stores as text (`TypeIsNativelySupported` = false, non-nested → `GetColumnTypeInternal`). */
    private val POSTGRES_TEXT_TYPES = setOf(
        "uint64", "int128", "uint128", "date",
        // Upstream would emit DuckDB's `TIME_NS`, which PostgreSQL does not have; text is lossless.
        "time_ns",
    ) + DucklakeTypeNames.TIMESTAMP_UNITS.keys

    private val POSTGRES_NATIVE_STORAGE: Map<String, PostgresStorage> = mapOf(
        "varchar" to PostgresStorage.BYTES, "blob" to PostgresStorage.BYTES, "json" to PostgresStorage.BYTES,
        "boolean" to PostgresStorage.BOOLEAN, "int8" to PostgresStorage.SMALLINT, "int16" to PostgresStorage.SMALLINT,
        "int32" to PostgresStorage.INTEGER, "uint8" to PostgresStorage.INTEGER, "uint16" to PostgresStorage.INTEGER,
        "null" to PostgresStorage.INTEGER, "int64" to PostgresStorage.BIGINT, "uint32" to PostgresStorage.BIGINT,
        "float32" to PostgresStorage.REAL, "float64" to PostgresStorage.DOUBLE, "time" to PostgresStorage.TIME,
        "timetz" to PostgresStorage.TIMETZ, "uuid" to PostgresStorage.UUID, "interval" to PostgresStorage.INTERVAL,
    )

    /** PostgreSQL storage of a DuckLake type; null for `decimal(p,s)` (NUMERIC) and types it cannot inline. */
    fun postgresStorage(type: String): PostgresStorage? = when {
        DucklakeTypeNames.isNested(type) || type in POSTGRES_TEXT_TYPES -> PostgresStorage.TEXT
        else -> POSTGRES_NATIVE_STORAGE[type]
    }

    fun tableName(tableId: Long, schemaVersion: Long): String = "ducklake_inlined_data_${tableId}_$schemaVersion"

    fun requireTransactionalDdl(dialect: SQLDialect) {
        if (dialect.family() == SQLDialect.MYSQL) {
            throw DucklakeInvalidOperationException(
                "MySQL inline schema changes are unsupported: physical table DDL implicitly commits; " +
                    "a safe table-preparation/publication protocol is required",
            )
        }
    }

    /**
     * Upstream `CanInlineColumns`: no reserved system column names, identifiers within the backend's
     * limit, and no type the backend cannot inline (`geometry` anywhere; `variant` outside DuckDB).
     */
    fun canInline(columns: List<InlinedTypeNode>, dialect: SQLDialect): Boolean {
        val maxIdentifier = if (dialect == SQLDialect.POSTGRES) POSTGRES_MAX_IDENTIFIER else Int.MAX_VALUE
        return columns.all { c ->
            !isSystemColumn(c.name) && c.name.length <= maxIdentifier && supportsInlining(c, dialect)
        }
    }

    private fun supportsInlining(node: InlinedTypeNode, dialect: SQLDialect): Boolean =
        when {
            node.type == "geometry" -> false
            node.type == "variant" && dialect != SQLDialect.DUCKDB -> false
            else -> node.children.all { supportsInlining(it, dialect) }
        }

    /**
     * Upstream `InlinedTableDdlSql`:
     * `CREATE TABLE IF NOT EXISTS <name>(row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT, <cols>)`.
     */
    fun createTableSql(
        name: String,
        columns: List<InlinedTypeNode>,
        dialect: SQLDialect,
        version: String = "1.0",
    ): String {
        requireTransactionalDdl(dialect)
        val names = metadataColumns(version)
        val columnDefs = columns.joinToString(", ") { columnDefinition(it, dialect) }
        val userColumns = if (columnDefs.isEmpty()) "" else ", $columnDefs"
        return "CREATE TABLE IF NOT EXISTS ${quote(name)}(${quote(names.rowId)} BIGINT, " +
            "${quote(names.beginSnapshot)} BIGINT, ${quote(names.endSnapshot)} BIGINT$userColumns)"
    }

    /** Upstream `GetColumnType` for the backend behind [dialect]. */
    fun physicalType(node: InlinedTypeNode, dialect: SQLDialect): String {
        requireTransactionalDdl(dialect)
        if (dialect == SQLDialect.POSTGRES) {
            postgresStorage(node.type)?.let { return it.ddl }
        }
        return when (node.type) {
            "struct" -> node.children.joinToString(", ", "STRUCT(", ")") { columnDefinition(it, dialect) }
            "list" -> physicalType(node.children[0], dialect) + "[]"
            "map" -> "MAP(${physicalType(node.children[0], dialect)}, ${physicalType(node.children[1], dialect)})"
            else -> duckDbTypeName(node.type)
        }
    }

    /** Named types via the table; `decimal(p,s)` (and anything unknown) is already a DuckDB spelling. */
    private fun duckDbTypeName(ducklakeType: String): String =
        DUCKDB_TYPE_NAMES[ducklakeType] ?: ducklakeType.uppercase()

    private fun columnDefinition(node: InlinedTypeNode, dialect: SQLDialect): String =
        "${quote(node.name)} ${physicalType(node, dialect)}"

    private fun quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""
}
