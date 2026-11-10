package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test

internal class TestReadSessionRowCountCache {
    private val ctx = DSL.using(SQLDialect.DUCKDB)
    private fun reads() = JdbcDucklakeReadContext(SQLDialect.DUCKDB, DirectMetadataQuery(), ctx,
        DucklakeFormatAdmission("test", null, false), null) { true }

    @Test
    fun keysIncludeTableSnapshotAndCatalogAndZeroIsCached() {
        val first = reads()
        val second = reads()
        var calls = 0L
        first.enterSession(ctx)
        second.enterSession(ctx)
        assertThat(first.liveRowCount(1, 1) { calls++; 0 }).isZero()
        assertThat(first.liveRowCount(1, 1) { error("not cached") }).isZero()
        assertThat(first.liveRowCount(2, 1) { ++calls }).isEqualTo(2)
        assertThat(first.liveRowCount(1, 2) { ++calls }).isEqualTo(3)
        assertThat(second.liveRowCount(1, 1) { 9 }).isEqualTo(9)
        first.exitSession()
        second.exitSession()
        assertThat(first.liveRowCount(1, 1) { ++calls }).isEqualTo(4)
        assertThat(first.liveRowCount(1, 1) { ++calls }).isEqualTo(5)
        first.enterSession(ctx)
        assertThat(first.liveRowCount(1, 1) { ++calls }).isEqualTo(6)
        first.exitSession()
    }

    @Test
    fun failuresAreNotCachedAndTheSessionHasAFixedEntryBudget() {
        val reads = reads()
        reads.enterSession(ctx)
        assertThatThrownBy { reads.liveRowCount(0, 0) { error("failed count") } }
            .isInstanceOf(IllegalStateException::class.java)
        assertThat(reads.liveRowCount(0, 0) { 7 }).isEqualTo(7)
        for (table in 1L..1024L) reads.liveRowCount(table, 0) { table }
        assertThat(reads.liveRowCount(0, 0) { 8 }).isEqualTo(8)
        reads.exitSession()
    }
}
