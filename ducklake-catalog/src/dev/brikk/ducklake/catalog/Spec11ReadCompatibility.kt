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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SCHEMA
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_SNAPSHOT
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import java.util.Locale

/**
 * Reads 1.1 catalogs through the legacy DTOs, rejecting what they cannot represent exactly; not an
 * implementation of parent-aware 1.1 envelopes.
 */
internal object Spec11ReadCompatibility {
    private val INLINE_METADATA_COLUMNS = InlinedDataTables.PREFIXED_COLUMNS.names

    fun visibleSchemaVersion(ctx: DSLContext, snapshot: Long): Long {
        val s = DUCKLAKE_SNAPSHOT
        val version = ctx.select(s.SCHEMA_VERSION).from(s).where(s.SNAPSHOT_ID.eq(snapshot)).limit(2)
            .fetchOne()?.value1()
        if (version == null || version < 0) {
            throw DucklakeCatalogCorruptionException("Missing/negative visible inline schema version")
        }
        return version
    }

    fun requireReadableLayout(ctx: DSLContext, version: String?) {
        if (version in setOf("0.4", "1.0")) return
        if (version != "1.1") {
            throw DucklakeInvalidOperationException("Opt-in final-1.1 reader does not support catalog version $version")
        }
        when (ctx.dialect().family()) {
            SQLDialect.POSTGRES -> Spec11ReadMetadataQueries.observedLayout(ctx, Spec11ReadRoute.POSTGRES)
            SQLDialect.MYSQL -> Spec11ReadMetadataQueries.observedLayout(ctx, Spec11ReadRoute.MYSQL)
            else -> Unit
        }
        val schema = DUCKLAKE_SCHEMA.`as`("read_schema")
        val parent = DSL.field(DSL.name("read_schema", "parent_schema_id"), Long::class.javaObjectType)
        // Checks the actual required column, not just the version string. Bound the SQL result;
        // never flatten a child, including retired history used by CDC/path enumeration.
        if (ctx.fetchExists(ctx.selectOne().from(schema).where(parent.isNotNull).limit(1))) {
            throw DucklakeInvalidOperationException(
                "Final-1.1 legacy reader does not support nested-schema history; a parent-aware reader is required",
            )
        }
    }

    fun requireInlineLayout(ctx: DSLContext, tableName: String) {
        val prefix = metadataPrefix(ctx, tableName)
        // Lazy/nonmaterialized optional tables remain absent. Existing tables must have the
        // actual metadata prefix, not user fields with matching names later in a legacy layout.
        if (prefix.isNotEmpty() && prefix != INLINE_METADATA_COLUMNS.map { listOf(it, "BIGINT") }) {
            throw DucklakeInvalidOperationException(
                "Unsupported final-1.1 physical inline metadata layout for $tableName",
            )
        }
        val family = ctx.dialect().family()
        if (prefix.isEmpty() || family !in setOf(SQLDialect.POSTGRES, SQLDialect.MYSQL)) return
        if (family == SQLDialect.MYSQL) Spec11MySqlLayout.inlinePrefix(ctx, tableName)
        fun id(name: String) = DSL.field(DSL.quotedName(name), Long::class.javaObjectType)
        val (row, begin, end) = INLINE_METADATA_COLUMNS.map(::id)
        val invalidIdentity = row.isNull.or(row.lt(0L)).or(begin.isNull).or(begin.lt(0L)).or(end.lt(begin))
        val table = DSL.table(DSL.quotedName(tableName))
        if (ctx.fetchExists(ctx.selectOne().from(table).where(invalidIdentity).limit(1))) {
            throw DucklakeCatalogCorruptionException("Invalid SQL-backend inline row/snapshot identity")
        }
    }

    private fun metadataPrefix(ctx: DSLContext, tableName: String): List<List<String?>> {
        // The catalog disables generated schema rendering; retain this trusted system qualifier.
        val columns = DSL.table(DSL.sql("information_schema.columns")).`as`("read_columns")
        fun text(name: String) = DSL.field(DSL.name("read_columns", name), String::class.java)
        return ctx.select(DSL.substring(text("column_name"), 1, 128), DSL.substring(text("data_type"), 1, 32))
            .from(columns).where(text("table_catalog").eq(Spec11SqlBackend.catalog(ctx)))
            .and(text("table_schema").eq(Spec11SqlBackend.schema(ctx))).and(text("table_name").eq(tableName))
            .orderBy(DSL.field(DSL.name("read_columns", "ordinal_position")))
            .limit(InlinedDataTables.METADATA_COLUMN_COUNT)
            .fetch { listOf(it.value1(), it.value2()?.uppercase(Locale.ROOT)) }
    }

    fun projections(
        ctx: DSLContext,
        tableName: String,
        source: List<DucklakeColumn>,
        target: List<DucklakeColumn>,
        ids: List<Long>,
        decode: Boolean = false,
    ): Map<Long, Spec11InlineProjection.Projection> =
        Spec11InlineProjection(ctx, Spec11InlineSchema(source), Spec11InlineSchema(target)).plan(tableName, ids, decode)
}
