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

import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.Table
import org.jooq.conf.SettingsTools
import org.jooq.impl.DSL
import java.util.Locale

/** Positional delete ledgers belong to the same namespace as the data-file catalog table. */
internal class InlinedDeleteLedgerNamespace(ctx: DSLContext, private val metadata: MetadataQuery) {
    private val schema: String = resolveDataFileOwnerSchema(ctx)
        ?: throw DucklakeCatalogCorruptionException("Cannot resolve catalog namespace owning ducklake_data_file")

    // Keep the connection, transaction and execute listeners, but retain explicit schema qualifiers.
    val qualifiedContext: DSLContext = DSL.using(
        ctx.configuration().derive(SettingsTools.clone(ctx.settings()).withRenderSchema(true)),
    )

    fun findLedger(name: String, requireMySqlInnoDb: Boolean = false): Table<*>? {
        val ctx = qualifiedContext
        val exists = if (requireMySqlInnoDb && ctx.dialect().family() == SQLDialect.MYSQL) {
            // MySQL's resolved owner is DATABASE(), which this probe uses on the same connection.
            Spec11MySqlLayout.dynamicTableExists(ctx, name)
        } else {
            ledgerExists(ctx, name)
        }
        return if (exists) DSL.table(DSL.quotedName(schema, name)) else null
    }

    fun informationSchemaScope(ledgerName: String): Condition {
        val ctx = qualifiedContext
        val table = DSL.field(DSL.name("table_name"), String::class.java)
        val owner = DSL.field(DSL.name("table_schema"), String::class.java)
        val catalog = DSL.field(DSL.name("table_catalog"), String::class.java)
        val scope = when (ctx.dialect().family()) {
            SQLDialect.POSTGRES -> owner.eq(schema).and(table.eq(ledgerName))
            SQLDialect.MYSQL -> Spec11SqlBackend.bytes(ctx, owner).eq(Spec11SqlBackend.bytes(ctx, DSL.`val`(schema)))
                .and(Spec11SqlBackend.bytes(ctx, table).eq(Spec11SqlBackend.bytes(ctx, DSL.`val`(ledgerName))))
            else -> DSL.lower(owner).eq(schema.lowercase(Locale.ROOT))
                .and(DSL.lower(table).eq(ledgerName.lowercase(Locale.ROOT)))
        }
        return catalog.eq(Spec11SqlBackend.catalog(ctx)).and(scope)
    }

    private fun resolveDataFileOwnerSchema(ctx: DSLContext): String? = when (ctx.dialect().family()) {
        SQLDialect.POSTGRES -> metadata.fetchOne(
            ctx,
            ctx.resultQuery(
                "SELECT n.nspname FROM pg_catalog.pg_class c " +
                    "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace " +
                    "WHERE c.oid = to_regclass('ducklake_data_file') LIMIT 1",
            ),
        )?.get(0, String::class.java)
        SQLDialect.MYSQL -> metadata.fetchOne(ctx, ctx.resultQuery("SELECT DATABASE()"))?.get(0, String::class.java)
        else -> metadata.fetchOne(
            ctx,
            ctx.resultQuery(
                "SELECT t.table_schema FROM information_schema.tables t " +
                    "LEFT JOIN (SELECT unnest(current_schemas(false)) AS s, " +
                    "unnest(range(1, len(current_schemas(false)) + 1)) AS pos) sp " +
                    "ON lower(t.table_schema) = lower(sp.s) " +
                    "WHERE t.table_catalog = CURRENT_CATALOG() " +
                    "AND lower(t.table_name) = 'ducklake_data_file' " +
                    "AND (sp.pos IS NOT NULL OR lower(t.table_schema) = lower(CURRENT_SCHEMA())) " +
                    "ORDER BY coalesce(sp.pos, 2147483647) LIMIT 1",
            ),
        )?.get(0, String::class.java)
    }

    private fun ledgerExists(ctx: DSLContext, ledgerName: String): Boolean {
        if (ctx.dialect().family() == SQLDialect.POSTGRES) {
            return metadata.fetchOne(
                ctx,
                ctx.selectOne()
                    .from(DSL.table(DSL.sql("pg_catalog.pg_class")).`as`("c"))
                    .join(DSL.table(DSL.sql("pg_catalog.pg_namespace")).`as`("n"))
                    .on(DSL.condition("n.oid = c.relnamespace"))
                    .where(DSL.field(DSL.sql("n.nspname"), String::class.java).eq(schema))
                    .and(DSL.field(DSL.sql("c.relname"), String::class.java).eq(ledgerName))
                    .and(DSL.condition("c.relkind IN ('r', 'p')"))
                    .limit(1),
            ) != null
        }
        val tables = DSL.table(DSL.sql("information_schema.tables"))
        return metadata.fetchOne(
            ctx,
            ctx.selectOne().from(tables).where(informationSchemaScope(ledgerName)).limit(1),
        ) != null
    }
}
