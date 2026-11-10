package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.jooq.Field
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.tools.jdbc.MockConnection
import org.jooq.tools.jdbc.MockDataProvider
import org.jooq.tools.jdbc.MockResult
import org.junit.jupiter.api.Test

/** Assert scalar transfer and 64-bit JDBC decoding without creating billions of positions/rows. */
internal class TestRowCountSqlShape {
    @Test
    fun positionAndInlineCountsTransferOneLongInsteadOfPositionOrPayloadRows() {
        val queries = mutableListOf<String>()
        val count = Int.MAX_VALUE.toLong() + 10
        val provider = MockDataProvider { execution ->
            val sql = execution.sql().lowercase()
            queries.add(sql)
            arrayOf(when {
                "ducklake_metadata" in sql -> result(DSL.field("value", String::class.java), "1.0")
                "information_schema" in sql -> result(DSL.field("one", Int::class.javaObjectType), 1)
                else -> {
                    assertThat(sql).contains("count(*)")
                    result(DSL.field("count", Long::class.javaObjectType), count)
                }
            })
        }
        MockConnection(provider).use { connection ->
            val ctx = DSL.using(connection, SQLDialect.DUCKDB)
            val reads = JdbcDucklakeReadContext(SQLDialect.DUCKDB, DirectMetadataQuery(), ctx,
                DucklakeFormatAdmission("test", null, false), null) { true }
            assertThat(JdbcDucklakeInlinedDeletes(reads).countActiveFileDeletes(7, 12)).isEqualTo(count)
            val positions = queries.single { "count(*)" in it }
            assertThat(positions).contains("select distinct", "file_id", "row_id", "exists", "table_id", "end_snapshot")
            assertThat(positions).doesNotContain("path", "select *")
            queries.clear()
            assertThat(JdbcDucklakeInlinedRows(reads, JdbcDucklakeColumnReads(reads)).countInlinedRows(7, 1, 12))
                .isEqualTo(count)
            assertThat(queries.count { "count(*)" in it }).isEqualTo(1)
        }
    }

    private fun <T> result(field: Field<T>, value: T): MockResult {
        val ctx = DSL.using(SQLDialect.DUCKDB)
        val rows = ctx.newResult(field)
        rows.add(ctx.newRecord(field).apply { set(field, value) })
        return MockResult(1, rows)
    }
}
