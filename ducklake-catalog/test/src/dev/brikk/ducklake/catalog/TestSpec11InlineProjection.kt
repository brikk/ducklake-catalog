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

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jooq.impl.DSL
import org.jooq.SQLDialect
import org.jooq.tools.jdbc.MockConnection
import org.jooq.tools.jdbc.MockResult
import org.junit.jupiter.api.Test

class TestSpec11InlineProjection {
    private fun column(id: Long, name: String, type: String, parent: Long? = null, default: String? = null) =
        DucklakeColumn(id, 0, null, 1, id, name, type, true, parent, default)

    @Test
    fun payloadPagesRejectCompositeMapKeysEvenForANullCell() {
        val type =
            InlinedTypeNode(
                "map",
                "m",
                listOf(
                    InlinedTypeNode("struct", "key", listOf(InlinedTypeNode("int32", "a"))),
                    InlinedTypeNode("int32", "value"),
                ),
            )
        val projection = Spec11InlineProjection.Projection(DSL.inline(null as Any?), type, false)
        assertThatThrownBy {
                Spec11InlinePage(
                    listOf(projection),
                    Spec11InlineSchema(emptyList()),
                    listOf(1),
                    Spec11ReadRoute.LOCAL_DUCKDB,
                    1,
                )
            }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("composite MAP keys")
    }

    @Test
    fun missingNullDefaultsDoNotAllowUnsupportedPayloadTypesOnEitherProjectionEngine() {
        val target = listOf(column(1, "v", "variant"))
        assertThatThrownBy {
                Spec11ReadCompatibility.projections(DSL.using(SQLDialect.DUCKDB), "t", emptyList(), target, listOf(1))
            }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("variant")
        assertThatThrownBy {
                Spec11PostgresProjection(
                        DSL.using(SQLDialect.POSTGRES),
                        Spec11InlineSchema(emptyList()),
                        Spec11InlineSchema(target),
                    )
                    .plan("t", listOf(1))
            }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("variant")
    }

    @Test
    fun postgresNeverReusesAReplacedGrandchildWhoseNameAndTypeMatch() {
        val before = listOf(column(1, "s", "struct"), column(2, "nested", "struct", 1), column(3, "v", "int32", 2))
        val after = listOf(column(1, "s", "struct"), column(2, "nested", "struct", 1), column(4, "v", "int32", 2, "42"))
        val ctx = DSL.using(MockConnection {
            val field = DSL.field("default_value_type", String::class.java)
            val result = DSL.using(SQLDialect.POSTGRES).newResult(field)
            result.add(DSL.using(SQLDialect.POSTGRES).newRecord(field).value1("literal"))
            arrayOf(MockResult(1, result))
        }, SQLDialect.POSTGRES)
        val source = Spec11InlineSchema(before)
        val target = Spec11InlineSchema(after)
        val plan = Spec11PostgresEvolution(ctx, source).plan(source.roots[1], target.roots.getValue(1))
        assertThat(plan.apply(mapOf("nested" to mapOf("v" to 7)))).isEqualTo(mapOf("nested" to mapOf("v" to 42)))
    }

    @Test
    fun postgresNumericScopeRejectsNarrowingBeforePayloadSql() {
        for ((from, to) in
            listOf(
                "boolean" to "decimal(5,4)",
                "float64" to "float32",
                "decimal(9,2)" to "decimal(9,3)",
                "decimal(9,2)" to "decimal(10,1)",
                "int64" to "decimal(20,2)",
                "uint64" to "decimal(21,2)",
            )) {
            assertThatThrownBy {
                    Spec11PostgresProjection(
                            DSL.using(SQLDialect.POSTGRES),
                            Spec11InlineSchema(listOf(column(1, "v", from))),
                            Spec11InlineSchema(listOf(column(1, "v", to))),
                        )
                        .plan("t", listOf(1))
                }
                .`as`("$from to $to")
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("scalar conversion")
        }
        val before = listOf(column(1, "s", "struct"), column(2, "v", "float32", 1))
        val after = listOf(column(1, "s", "struct"), column(2, "v", "float64", 1))
        val source = Spec11InlineSchema(before)
        val target = Spec11InlineSchema(after)
        val plan =
            Spec11PostgresEvolution(DSL.using(SQLDialect.POSTGRES), source)
                .plan(source.roots[1], target.roots.getValue(1))
        assertThat(plan.apply(mapOf("v" to 0.1f))).isEqualTo(mapOf("v" to 0.10000000149011612))
    }

    @Test
    fun parserAcceptsSupportedNestedTypesButDoesNotTreatStructOrderAsIdentity() {
        val first =
            Spec11InlineTypes.parsePhysical(
                ("STRUCT(a INTEGER, \"comma, quote\"\"\" MAP(VARCHAR, STRUCT(x " + "DECIMAL(10,2))[]))")
            )
        val reordered =
            Spec11InlineTypes.parsePhysical(
                ("STRUCT(\"comma, quote\"\"\" MAP(VARCHAR, STRUCT(x DECIMAL(10,2))[]), a " + "INTEGER)")
            )
        assertThat(Spec11InlineTypes.samePhysical(first, reordered)).isTrue()
        assertThat(Spec11InlineTypes.physicalSql(first)).contains("\"comma, quote\"\"\"")
        val changed =
            Spec11InlineTypes.parsePhysical(
                ("STRUCT(a BIGINT, \"comma, quote\"\"\" MAP(VARCHAR, STRUCT(x " + "DECIMAL(10,2))[]))")
            )
        assertThat(Spec11InlineTypes.samePhysical(first, changed)).isFalse()
        assertThat(
                Spec11InlineTypes.samePhysical(
                    InlinedTypeNode("timestamp_us", ""),
                    Spec11InlineTypes.parsePhysical("TIMESTAMP"),
                )
            )
            .isTrue()
        assertThat(Spec11InlineTypes.parsePhysical("TIMESTAMP WITH TIME ZONE").type).isEqualTo("timestamptz")
    }

    @Test
    fun physicalTypesCannotInjectSqlOrGuessUnsupportedLayouts() {
        for (sql in listOf("INTEGER); SELECT 1 --", "STRUCT(a INTEGER, a INTEGER)", "STRUCT(a INTEGER, A INTEGER)",
            "STRUCT(a INTEGER", "STRUCT(\"bad INTEGER)", "INTEGER[2]", "VARIANT", "TIME_NS trailing", "DECIMAL(39,0)",
            "DECIMAL(2,3)", "MAP(INTEGER)", "STRUCT()", "INTEGER garbage")) {
            assertThatThrownBy { Spec11InlineTypes.parsePhysical(sql) }
                .`as`(sql).isInstanceOf(DucklakeInvalidOperationException::class.java)
        }
    }

    @Test
    fun typeAndSchemaBudgetsFailBeforeUnboundedRecursionOrSqlRendering() {
        val deep = "STRUCT(a ".repeat(70) + "INTEGER" + ")".repeat(70)
        assertThatThrownBy { Spec11InlineTypes.parsePhysical(deep) }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
        assertThatThrownBy {
                Spec11InlineTypes.parsePhysical("VARCHAR" + " ".repeat(Spec11InlineTypes.MAX_TYPE_LENGTH))
            }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
        val columns =
            (0L..70L).map { column(it, "c$it", if (it == 70L) "int32" else "struct", if (it == 0L) null else it - 1) }
        assertThatThrownBy { Spec11InlineSchema(columns) }
            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            .hasMessageContaining("budget")
    }

    @Test
    fun malformedParentageAndDuplicateIdentitiesAreNotResolvedByName() {
        for (columns in
            listOf(
                listOf(column(1, "a", "int32"), column(1, "b", "int32")),
                listOf(column(1, "a", "int32", 99)),
                listOf(column(1, "a", "struct", 2), column(2, "b", "struct", 1)),
                listOf(column(1, "same", "int32"), column(2, "SAME", "int32")),
                listOf(column(1, "s", "struct"), column(2, "a", "int32", 1), column(3, "A", "int32", 1)),
            )) {
            assertThatThrownBy { Spec11InlineSchema(columns) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
    }

    @Test
    fun movedFieldIdentityCannotBecomeAnInventedInitialDefault() {
        val source = listOf(column(1, "s", "struct"), column(2, "a", "int32", 1))
        val target = listOf(column(2, "a", "int32"))
        assertThatThrownBy {
                Spec11ReadCompatibility.projections(DSL.using(SQLDialect.DUCKDB), "t", source, target, listOf(2))
            }
            .isInstanceOf(DucklakeInvalidOperationException::class.java)
            .hasMessageContaining("identity moved")
    }

    @Test
    fun unsupportedDefaultTypesAreRejectedBeforeTheyCanBecomeSql() {
        val ctx = DSL.using(SQLDialect.DUCKDB)
        for (type in listOf("variant", "time_ns); SELECT 1 --", "interval trailing", "varchar); SELECT 1 --")) {
            assertThatThrownBy { Spec11ReadCompatibility.projections(ctx, "t", emptyList(),
                listOf(column(1, "v", type, default = "42")), listOf(1)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java).hasMessageContaining("inline type")
        }
        assertThatThrownBy { Spec11ReadCompatibility.projections(ctx, "t", emptyList(),
            listOf(column(1, "_DUCKLAKE_ROW_ID", "int64")), listOf(1)) }
            .isInstanceOf(DucklakeInvalidOperationException::class.java).hasMessageContaining("reserved metadata")
        assertThatThrownBy { Spec11ReadCompatibility.projections(ctx, "t", emptyList(),
            listOf(column(1, "v", "null", default = "NULL")), listOf(1)) }
            .isInstanceOf(DucklakeInvalidOperationException::class.java).hasMessageContaining("NULL-typed")
    }

    @Test
    fun scalarPromotionsAreAnExplicitSubsetOfNativeWideningNotArbitraryCasts() {
        for ((from, to) in
            listOf(
                "boolean" to "int32",
                "int8" to "int64",
                "uint8" to "int16",
                "uint32" to "uint64",
                "uint64" to "int128",
                "float32" to "float64",
                "int32" to "float32",
                "decimal(5,2)" to "decimal(10,4)",
                "int16" to "decimal(7,2)",
                "date" to "timestamp",
                "timestamp_ms" to "timestamp_ns",
                "timestamp_us" to "timestamp",
            )) {
            Spec11InlineTypes.requireConversion(from, to)
        }
        for ((from, to) in
            listOf(
                "varchar" to "int32",
                "int64" to "int32",
                "int32" to "uint64",
                "float64" to "float32",
                "decimal(5,3)" to "decimal(6,2)",
                "timestamp_ns" to "timestamp",
                "timestamp" to "timestamptz",
                "json" to "varchar",
                "time" to "time_ns",
            )) {
            assertThatThrownBy { Spec11InlineTypes.requireConversion(from, to) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("scalar conversion")
        }
    }

    @Test
    fun temporalAndNullPhysicalTypesAreClosedAndSelectLosslessTextWithoutCoercingPayloads() {
        for ((sql, logical) in
            listOf(
                "TIME" to "time",
                "TIME_NS" to "time_ns",
                "TIME WITH TIME ZONE" to "timetz",
                "INTERVAL" to "interval",
                "TIMESTAMPTZ_NS" to "timestamptz_ns",
                "\"NULL\"" to "null",
            )) {
            val type = Spec11InlineTypes.parsePhysical(sql)
            assertThat(type.type).isEqualTo(logical)
            assertThat(Spec11InlineTypes.physicalSql(type)).isNotBlank()
        }
        val nested =
            InlinedTypeNode("struct", "s", listOf(InlinedTypeNode("time_ns", "t"), InlinedTypeNode("blob", "b")))
        assertThat(Spec11InlineTypes.requiresText(nested)).isTrue()
        assertThat(Spec11InlineTypes.requiresText(InlinedTypeNode("blob", "b"))).isFalse()
        assertThat(Spec11InlineTypes.physicalSql(InlinedTypeNode("null", "v"))).isEqualTo("\"NULL\"")
        assertThat(Spec11InlineTypes.samePhysical(InlinedTypeNode("timetz", "v"), InlinedTypeNode("int64", "v")))
            .isFalse()
    }
}
