package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException
import java.util.function.Supplier

internal class TestLegacyInlineCdcPages {
    @Nested inner class Local : NativeContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class Postgres : NativeContract({ LegacyWriteFixture.Postgres() })

    @Test
    fun duckDbFindsInlineRowsWhenCatalogIsSecondOnSearchPath() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CALL lake.set_option('data_inlining_row_limit',10); CREATE TABLE lake.t(i INTEGER); INSERT INTO lake.t VALUES (42)")
            f.metadata("CREATE SCHEMA other")
            f.reader().use { c ->
                val end = c.currentSnapshotId
                val table = c.getTable("main", "t", end)!!.tableId
                val version = c.getInlinedDataInfos(table, end).single().schemaVersion
                val ids = c.getTableColumns(table, end).map { it.columnId }
                c.hikariDataSource.connection.use { connection ->
                    connection.createStatement().use { it.execute("SET search_path='OTHER,main'") }
                }
                c.readSession {
                    val page = c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, ids, null, 10)
                    assertThat(page.single().values).containsExactly(42)
                    assertThat(c.getInlinedDataInfos(table, end).single().hasLiveRows).isTrue()
                    assertThat(c.getInlinedChangesBetweenDecoded(table, version, 0, end, ids)).isEqualTo(page)
                }
                val name = InlinedDataTables.tableName(table, version)
                c.hikariDataSource.connection.use { connection ->
                    connection.createStatement().use { it.execute("CREATE TABLE other.$name AS FROM main.$name LIMIT 0") }
                }
                assertThatThrownBy {
                    c.readSession { c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, ids, null, 10) }
                }.isInstanceOf(DucklakeCatalogCorruptionException::class.java).hasMessageContaining(name)
            }
        }
    }

    @Test
    fun nativeQuackPagesRealLegacyInlineCdcAndFileDeletes() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK).use { f ->
            f.native(
                "CALL lake.set_option('data_inlining_row_limit',0); CREATE TABLE lake.t(i INTEGER,s VARCHAR); " +
                    "INSERT INTO lake.t VALUES(0,'file'),(-1,NULL); CALL lake.set_option('data_inlining_row_limit',10); " +
                    "INSERT INTO lake.t VALUES(1,'héllo'),(2,NULL); DELETE FROM lake.t WHERE i IN (0,1)"
            )
            f.reader().use { c ->
                c.readSession {
                    val end = c.currentSnapshotId
                    val table = c.getTable("main", "t", end)!!.tableId
                    val version = c.getInlinedDataInfos(table, end).single().schemaVersion
                    val ids = c.getTableColumns(table, end).map { it.columnId }
                    val first = c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, ids, null, 1).single()
                    val second = c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, ids, first.cursor(), 1).single()
                    assertThat(first.values).containsExactly(1, "héllo")
                    assertThat(first.endSnapshot).isEqualTo(end)
                    assertThat(second.values).containsExactly(2, null)
                    assertThat(second.endSnapshot).isNull()
                    assertThat(c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, ids, second.cursor(), 1))
                        .isEmpty()
                    val dataFile = c.getDataFiles(table, end).single()
                    assertThat(c.getInlinedFileDeletesBetweenPage(table, end, end, null, 1))
                        .containsExactly(DucklakeInlinedFileDelete(dataFile.dataFileId, 0, end))
                }
            }
        }
    }

    abstract class NativeContract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun nativeRowsPageBeyond8192WithSourceTypesAndInclusiveDeletionWindow() {
            fixture().use { f ->
                f.native("CALL lake.set_option('data_inlining_row_limit',1000); CREATE TABLE lake.t(i INTEGER,s VARCHAR)")
                for (start in 0 until 9000 step 1000) {
                    f.native("INSERT INTO lake.t SELECT i, CASE WHEN i % 2 = 0 THEN 'héllo' END FROM range($start,${start + 1000}) r(i)")
                }
                f.native("INSERT INTO lake.t VALUES(9000,'tail')")
                val inserted = f.reader().use { it.currentSnapshotId }
                f.native("DELETE FROM lake.t WHERE i IN (0, 2048, 9000)")
                val deleted = f.reader().use { it.currentSnapshotId }
                f.native(
                    "ALTER TABLE lake.t ADD COLUMN n INTEGER DEFAULT 42; ALTER TABLE lake.t ALTER COLUMN i TYPE BIGINT; " +
                        "ALTER TABLE lake.t ALTER COLUMN n SET DEFAULT 99; " +
                        "INSERT INTO lake.t(i,s) VALUES(9001,'current'); INSERT INTO lake.t VALUES(9002,NULL,NULL)"
                )
                f.reader().use { c ->
                    val end = c.currentSnapshotId
                    val table = c.getTable("main", "t", end)!!.tableId
                    c.readSession(Supplier {
                        val liveVersions = c.getInlinedDataInfos(table, end).filter { it.hasLiveRows }
                        assertThat(liveVersions).hasSize(2)
                        val (old, current) = liveVersions
                        val ids = c.getTableColumns(table, end).map { it.columnId }
                        val expected = c.getInlinedChangesBetweenDecoded(table, old.schemaVersion, 0, end, ids)
                        var after: DucklakeInlineCursor? = null
                        val paged = buildList {
                            repeat(9) { index ->
                                val page = c.getInlinedChangesBetweenDecodedPage(table, old.schemaVersion, 0, end, ids, after, 1024)
                                assertThat(page).hasSize(if (index < 8) 1024 else 809)
                                addAll(page)
                                after = page.last().cursor()
                            }
                        }
                        assertThat(c.getInlinedChangesBetweenDecodedPage(table, old.schemaVersion, 0, end, ids, after, 1024))
                            .isEmpty()
                        assertThat(paged).isEqualTo(expected)
                        assertThat(paged.map { it.values[0] }).isEqualTo((0..9000).toList())
                        assertThat(paged[0].values).containsExactly(0, "héllo", null)
                        assertThat(paged[1].values).containsExactly(1, null, null)
                        assertThat(paged.filter { it.endSnapshot != null }.map { it.values[0] }).containsExactly(0, 2048, 9000)
                        val deletesOnly = c.getInlinedChangesBetweenDecodedPage(
                            table, old.schemaVersion, deleted, deleted, emptyList(), null, 8,
                        )
                        assertThat(deletesOnly.map { it.rowId }).containsExactly(0L, 2048L, 9000L)
                        assertThat(deletesOnly).allSatisfy {
                            assertThat(it.beginSnapshot).isLessThanOrEqualTo(inserted)
                            assertThat(it.endSnapshot).isEqualTo(deleted)
                            assertThat(it.values).isEmpty()
                        }
                        val newRows = c.getInlinedChangesBetweenDecodedPage(table, current.schemaVersion, 0, end, ids, null, 8)
                        assertThat(newRows.map { it.values })
                            .containsExactly(listOf(9001L, "current", 99), listOf(9002L, null, null))
                    })
                }
            }
        }

        @Test
        fun nativeFileDeletesPageByFilePositionAndSnapshot() {
            fixture().use { f ->
                f.native("CALL lake.set_option('data_inlining_row_limit',0); CREATE TABLE lake.t(i INTEGER); " +
                    "INSERT INTO lake.t SELECT i FROM range(100) r(i); INSERT INTO lake.t SELECT i FROM range(100,200) r(i); " +
                    "CALL lake.set_option('data_inlining_row_limit',10)")
                f.reader().use { c ->
                    val end = c.currentSnapshotId
                    val table = c.getTable("main", "t", end)!!.tableId
                    assertThat(c.readSession(Supplier { c.getInlinedFileDeletesBetweenPage(table, 0, end, null, 2) })).isEmpty()
                }
                f.native("DELETE FROM lake.t WHERE i IN (3, 5, 151)")
                val firstDelete = f.reader().use { it.currentSnapshotId }
                f.native("DELETE FROM lake.t WHERE i IN (4, 150)")
                f.reader().use { c ->
                    val end = c.currentSnapshotId
                    val table = c.getTable("main", "t", end)!!.tableId
                    c.readSession(Supplier {
                        assertFileDeletePages(c, table, firstDelete, end)
                        assertThat(c.getInlinedFileDeletesBetweenPage(table, firstDelete, firstDelete, null, 8))
                            .hasSize(3).allSatisfy { assertThat(it.snapshotId).isEqualTo(firstDelete) }
                    })
                }
            }
        }

        @Test
        fun rejectsOversizePayloadAndDuplicateRowVersionAtPageBoundary() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(s VARCHAR); INSERT INTO lake.t VALUES('ok'),('next'),(repeat('é',600000))")
                val (table, version) = f.reader().use { c ->
                    val end = c.currentSnapshotId
                    val table = c.getTable("main", "t", end)!!.tableId
                    val version = c.getInlinedDataInfos(table, end).single().schemaVersion
                    val ids = c.getTableColumns(table, end).map { it.columnId }
                    c.readSession(Supplier {
                        val first = c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, ids, null, 1).single()
                        assertThat(first.values).containsExactly("ok")
                        assertThatThrownBy {
                            c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, ids, first.cursor(), 1)
                        }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java).hasMessageContaining("byte budget")
                        assertThat(c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, emptyList(), null, 3))
                            .hasSize(3)
                    })
                    table to version
                }
                val physical = InlinedDataTables.tableName(table, version)
                f.metadata("INSERT INTO $physical SELECT * FROM $physical WHERE row_id=0")
                f.reader().use { c ->
                    val end = c.currentSnapshotId
                    c.readSession(Supplier {
                        assertThatThrownBy {
                            c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, emptyList(), null, 1)
                        }.isInstanceOf(DucklakeCatalogCorruptionException::class.java).hasMessageContaining("cursor")
                    })
                }
            }
        }
    }

    @Test
    fun mysqlLegacyPayloadsAndPositionalDeletesUnderOneCancellableSession() {
        LegacyWriteFixture.MySql().use { f ->
            f.seed()
            f.reader().use { c ->
                c.createTable("main", "t", listOf(TableColumnSpec.leaf("b", "blob", true)), null, null)
                val start = c.currentSnapshotId
                val table = c.getTable("main", "t", start)!!.tableId
                val version = c.getSnapshot(start)!!.schemaVersion
                c.addColumn(table, TableColumnSpec.leaf("added", "int32", true))
                val end = c.currentSnapshotId
                f.metadata("UPDATE ducklake_column SET initial_default='42' WHERE table_id=$table AND column_name='added'")
                val name = InlinedDataTables.tableName(table, version)
                f.metadata("CREATE TABLE $name(row_id BIGINT,begin_snapshot BIGINT,end_snapshot BIGINT,b BLOB)")
                f.metadata("INSERT INTO $name VALUES(0,$start,$end,X'005CFF'),(0,$end,NULL,X''),(1,$end,NULL,NULL)")
                f.metadata("INSERT INTO ducklake_inlined_data_tables VALUES($table,'$name',$version)")
                val deleted = "ducklake_inlined_delete_$table"
                f.metadata("CREATE TABLE $deleted(file_id BIGINT,row_id BIGINT,begin_snapshot BIGINT)")
                f.metadata("INSERT INTO $deleted VALUES(1,3,$start),(1,3,$end),(1,4,$end),(2,0,$end),(2,1,$end)," +
                    "(NULL,0,$start),(0,NULL,$start),(0,0,NULL)")
                val ids = c.getTableColumns(table, end).map { it.columnId }
                assertThatThrownBy { c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, ids, null, 1) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java).hasMessageContaining("readSession")
                assertThatThrownBy { c.getInlinedFileDeletesBetweenPage(table, 0, end, null, 1) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java).hasMessageContaining("readSession")

                val control = DucklakeReadSessionControl(60)
                assertThatThrownBy {
                    c.readSession(control, Supplier {
                        assertFileDeletePages(c, table, start, end)
                        val first = c.getInlinedChangesBetweenDecodedPage(table, version, start, end, ids, null, 1).single()
                        val rest = c.getInlinedChangesBetweenDecodedPage(table, version, start, end, ids, first.cursor(), 2)
                        assertThat(first.values[0] as ByteArray).containsExactly(0, 0x5C, 0xFF.toByte())
                        assertThat(first.values[1]).isNull()
                        assertThat(first.endSnapshot).isEqualTo(end)
                        assertThat(rest.map { it.cursor() }).containsExactly(DucklakeInlineCursor(0, end), DucklakeInlineCursor(1, end))
                        assertThat(rest[0].values[0] as ByteArray).isEmpty()
                        assertThat(rest[1].values).containsExactly(null, null)
                        control.cancel()
                        assertThatThrownBy { c.getInlinedFileDeletesBetweenPage(table, 0, end, null, 2) }
                            .isInstanceOf(CancellationException::class.java)
                        c.getInlinedChangesBetweenDecodedPage(table, version, 0, end, ids, rest.last().cursor(), 1)
                    })
                }.isInstanceOf(CancellationException::class.java)
                // The fixture uses one pooled connection; cancellation and normal exit release the session.
                c.readSession(Supplier { assertFileDeletePages(c, table, start, end) })
                assertThatThrownBy { c.getInlinedFileDeletesBetweenPage(table, 0, end, null, 1) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java).hasMessageContaining("readSession")
                f.metadata("INSERT INTO $deleted VALUES(1,3,$start)")
                c.readSession(Supplier {
                    assertThatThrownBy { c.getInlinedFileDeletesBetweenPage(table, start, end, null, 1) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java).hasMessageContaining("cursor")
                })
            }
        }
    }

    private companion object {
        fun DucklakeInlinedChangeRow.cursor() = DucklakeInlineCursor(rowId, beginSnapshot)

        fun assertFileDeletePages(c: JdbcDucklakeCatalog, table: Long, start: Long, end: Long) {
            val expected = c.getInlinedFileDeletesBetween(table, start, end)
                .sortedWith(compareBy({ it.dataFileId }, { it.position }, { it.snapshotId }))
            var after: DucklakeInlinedFileDeleteCursor? = null
            val rows = buildList {
                for (size in listOf(2, 2, 1)) {
                    val page = c.getInlinedFileDeletesBetweenPage(table, start, end, after, 2)
                    assertThat(page).hasSize(size)
                    addAll(page)
                    val last = page.last()
                    after = DucklakeInlinedFileDeleteCursor(last.dataFileId, last.position, last.snapshotId)
                }
            }
            assertThat(rows).hasSize(5).isEqualTo(expected)
            assertThat(c.getInlinedFileDeletesBetweenPage(table, start, end, after, 2)).isEmpty()
        }
    }
}
