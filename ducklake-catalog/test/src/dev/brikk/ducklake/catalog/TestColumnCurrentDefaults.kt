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
import org.jooq.exception.DataAccessException
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/**
 * Verifies current column default metadata (`default_value`, `default_value_type`,
 * `default_value_dialect`) and [DucklakeColumn.currentDefault] coherently across legacy JDBC,
 * Spec11 planning, and version-history reads, preserving [DucklakeColumn.initialDefault] separately.
 */
internal class TestColumnCurrentDefaults {
    @Nested inner class LegacyLocal : LegacyContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class LegacyJavaQuack : LegacyContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class LegacyPostgres : LegacyContract({ LegacyWriteFixture.Postgres() })
    @Nested inner class LegacyMySql : LegacyMySqlContract({ LegacyWriteFixture.MySql() })

    @Nested
    inner class Spec11Local : Spec11NativeContract({ ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })

    @Nested
    inner class Spec11JavaQuack : Spec11NativeContract({ ReadAcceptanceFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })

    @Nested
    inner class Spec11Postgres : Spec11NativeContract({ ReadAcceptanceFixture.Postgres() })

    @Nested
    inner class Spec11MySql : Spec11ScalarContract({ ReadAcceptanceFixture.MySql() })

    abstract class LegacyContract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun nativeLiteralsStringsExpressionsNestedAndSetDropEvolutionStayCoherent() {
            fixture().use { f ->
                val snapshots = seedFullNativeEvolution(
                    native = { f.native(it) },
                    currentSnapshot = { f.reader().use { it.currentSnapshotId } },
                )
                f.reader().use { c ->
                    verifyFullNativeEvolution(c, snapshots, hasPlanningApi = false)
                }
            }
        }

        @Test
        fun unknownKindsNullDialectAndCustomDialectFailClosedAcrossLegacyReadPaths() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(a INTEGER, b INTEGER, c INTEGER, d INTEGER, e INTEGER, f INTEGER)")
                val tableId = f.reader().use { c -> c.getTable("main", "t", c.currentSnapshotId)!!.tableId }
                applyAuthoredDefaultCases(tableId) { f.metadata(it) }
                f.reader().use { c ->
                    verifyAuthoredDefaultCases(c, tableId, c.currentSnapshotId, hasPlanningApi = false)
                }
            }
        }
    }

    /**
     * MySQL 1.0 contract: DuckDB's MySQL extension supports native scalar CREATE TABLE defaults
     * but rejects native STRUCT creation and native ALTER COLUMN SET DEFAULT UPDATE syntax.
     */
    abstract class LegacyMySqlContract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun scalarNativeDefaultsAuthoredSetDropEvolutionAndNestedCatalogDefaultsStayCoherentOnMysql10() {
            fixture().use { f ->
                f.native(
                    "CREATE TABLE lake.t(" +
                        "c_none INTEGER, c_null INTEGER DEFAULT NULL, c_int INTEGER DEFAULT 42, " +
                        "c_str VARCHAR DEFAULT 'hello', c_str_null VARCHAR DEFAULT 'NULL', " +
                        "c_str_lower VARCHAR DEFAULT 'null', c_quote VARCHAR DEFAULT 'hi ''there''', " +
                        "c_empty VARCHAR DEFAULT '', c_expr INTEGER DEFAULT (1 + 1))",
                )
                val (sCreate, tableId, cIntId) = f.reader().use { c ->
                    val snap = c.currentSnapshotId
                    val table = c.getTable("main", "t", snap)!!
                    val col = c.getTableColumns(table.tableId, snap).single { it.columnName == "c_int" }
                    Triple(snap, table.tableId, col.columnId)
                }
                val sSet = sCreate + 1
                val sExpr = sCreate + 2
                val sDrop = sCreate + 3
                for (snap in listOf(sSet, sExpr, sDrop)) {
                    f.metadata(
                        "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
                            "SELECT $snap,snapshot_time,schema_version+${snap - sCreate},next_catalog_id,next_file_id " +
                            "FROM ducklake_snapshot WHERE snapshot_id=$sCreate",
                    )
                }
                f.metadata(
                    "UPDATE ducklake_column SET end_snapshot=$sSet " +
                        "WHERE table_id=$tableId AND column_id=$cIntId AND begin_snapshot=$sCreate",
                )
                f.metadata(
                    "INSERT INTO ducklake_column(column_id,begin_snapshot,end_snapshot,table_id,column_order," +
                        "column_name,column_type,initial_default,default_value,nulls_allowed,parent_column," +
                        "default_value_type,default_value_dialect) " +
                        "SELECT column_id,$sSet,$sExpr,table_id,column_order,column_name,column_type," +
                        "initial_default,'99',nulls_allowed,parent_column,'literal','duckdb' " +
                        "FROM ducklake_column WHERE table_id=$tableId AND column_id=$cIntId AND begin_snapshot=$sCreate",
                )
                f.metadata(
                    "INSERT INTO ducklake_column(column_id,begin_snapshot,end_snapshot,table_id,column_order," +
                        "column_name,column_type,initial_default,default_value,nulls_allowed,parent_column," +
                        "default_value_type,default_value_dialect) " +
                        "SELECT column_id,$sExpr,$sDrop,table_id,column_order,column_name,column_type," +
                        "initial_default,'(1 + 2)',nulls_allowed,parent_column,'expression','duckdb' " +
                        "FROM ducklake_column WHERE table_id=$tableId AND column_id=$cIntId AND begin_snapshot=$sCreate",
                )
                f.metadata(
                    "INSERT INTO ducklake_column(column_id,begin_snapshot,end_snapshot,table_id,column_order," +
                        "column_name,column_type,initial_default,default_value,nulls_allowed,parent_column," +
                        "default_value_type,default_value_dialect) " +
                        "SELECT column_id,$sDrop,NULL,table_id,column_order,column_name,column_type," +
                        "initial_default,'NULL',nulls_allowed,parent_column,'literal','duckdb' " +
                        "FROM ducklake_column WHERE table_id=$tableId AND column_id=$cIntId AND begin_snapshot=$sCreate",
                )
                f.reader().use { c ->
                    val atHead = c.getAllColumnsWithParentage(tableId, sDrop)
                    assertThat(c.getTableColumns(tableId, sDrop)).containsExactlyElementsOf(atHead)
                    assertScalarBaseline(
                        atHead.associateBy { it.columnName },
                        cIntExpected = ExpectedDefault("42", "NULL", "literal", "duckdb", DucklakeColumnDefaultKind.NONE),
                    )
                    val versions = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                        { c.listColumnVersionsPage(tableId, 0, sDrop, it, 1) },
                        { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                    )
                    val cIntVersions = versions.filter { it.columnName == "c_int" }
                    assertThat(
                        cIntVersions.map {
                            listOf(it.beginSnapshot, it.endSnapshot, it.initialDefault, it.defaultValue, it.defaultValueType, it.currentDefault().kind)
                        },
                    ).containsExactly(
                        listOf(sCreate, sSet, "42", "42", "literal", DucklakeColumnDefaultKind.LITERAL),
                        listOf(sSet, sExpr, "42", "99", "literal", DucklakeColumnDefaultKind.LITERAL),
                        listOf(sExpr, sDrop, "42", "(1 + 2)", "expression", DucklakeColumnDefaultKind.EXPRESSION),
                        listOf(sDrop, null, "42", "NULL", "literal", DucklakeColumnDefaultKind.NONE),
                    )

                    // Nested STRUCT fields via JDBC catalog DDL + authored child defaults.
                    val structSpec = TableColumnSpec(
                        "s",
                        "struct",
                        true,
                        listOf(
                            TableColumnSpec.leaf("x", "int32", true),
                            TableColumnSpec.leaf("y", "varchar", true),
                        ),
                    )
                    c.createTable("main", "nested_t", listOf(structSpec), null, null)
                    val nestedId = c.getTable("main", "nested_t", c.currentSnapshotId)!!.tableId
                    c.addField(nestedId, listOf("s"), TableColumnSpec.leaf("z", "int32", true), false)
                    c.addField(nestedId, listOf("s"), TableColumnSpec.leaf("w", "varchar", true), false)
                    f.metadata("UPDATE ducklake_column SET default_value_type='' WHERE table_id=$nestedId AND column_name='s'")
                    f.metadata(
                        "UPDATE ducklake_column SET initial_default='7', default_value='7', default_value_type='literal', " +
                            "default_value_dialect='duckdb' WHERE table_id=$nestedId AND column_name='z'",
                    )
                    f.metadata(
                        "UPDATE ducklake_column SET initial_default='NULL', default_value='''NULL''', " +
                            "default_value_type='expression', default_value_dialect='duckdb' " +
                            "WHERE table_id=$nestedId AND column_name='w'",
                    )
                    val nestedHead = c.currentSnapshotId
                    assertNestedStructDefaults(c.getAllColumnsWithParentage(nestedId, nestedHead).associateBy { it.columnName })
                    val nestedVersions = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                        { c.listColumnVersionsPage(nestedId, 0, nestedHead, it, 1) },
                        { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                    )
                    assertNestedStructDefaults(nestedVersions.associateBy { it.columnName })
                }
            }
        }

        @Test
        fun unknownKindsNullDialectAndCustomDialectFailClosedAcrossLegacyReadPaths() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(a INTEGER, b INTEGER, c INTEGER, d INTEGER, e INTEGER, f INTEGER)")
                val tableId = f.reader().use { c -> c.getTable("main", "t", c.currentSnapshotId)!!.tableId }
                applyAuthoredDefaultCases(tableId) { f.metadata(it) }
                f.reader().use { c ->
                    verifyAuthoredDefaultCases(c, tableId, c.currentSnapshotId, hasPlanningApi = false)
                }
            }
        }
    }

    abstract class Spec11NativeContract(private val fixture: () -> ReadAcceptanceFixture) {
        @Test
        fun nativeLiteralsStringsExpressionsNestedAndSetDropEvolutionStayCoherent() {
            fixture().use { f ->
                val snapshots = seedFullNativeEvolution(
                    native = { f.native(it) },
                    currentSnapshot = { f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) } },
                )
                f.reader().use { c ->
                    c.readSession(Supplier { verifyFullNativeEvolution(c, snapshots, hasPlanningApi = true) })
                }
            }
        }

        @Test
        fun unknownKindsNullDialectAndCustomDialectFailClosedAcrossSpec11ReadPaths() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(a INTEGER, b INTEGER, c INTEGER, d INTEGER, e INTEGER, f INTEGER)")
                val tableId = f.reader().use { c ->
                    c.readSession(Supplier { c.getTable("main", "t", c.currentSnapshotId)!!.tableId })
                }
                applyAuthoredDefaultCases(tableId) { f.metadata(it) }
                f.reader().use { c ->
                    c.readSession(Supplier {
                        verifyAuthoredDefaultCases(c, tableId, c.currentSnapshotId, hasPlanningApi = true)
                    })
                }
            }
        }
    }

    /** MySQL 1.1 existing-catalog scalar tier (avoids native MySQL 1.1 STRUCT/evolution blocker). */
    abstract class Spec11ScalarContract(private val fixture: () -> ReadAcceptanceFixture) {
        @Test
        fun scalarNativeDefaultsAndAuthoredSetDropEvolutionStayCoherentOnMysql11() {
            fixture().use { f ->
                f.native(
                    "CREATE TABLE lake.t(" +
                        "c_none INTEGER, c_null INTEGER DEFAULT NULL, c_int INTEGER DEFAULT 42, " +
                        "c_str VARCHAR DEFAULT 'hello', c_str_null VARCHAR DEFAULT 'NULL', " +
                        "c_str_lower VARCHAR DEFAULT 'null', c_quote VARCHAR DEFAULT 'hi ''there''', " +
                        "c_empty VARCHAR DEFAULT '', c_expr INTEGER DEFAULT (1 + 1))",
                )
                val (sCreate, tableId, cIntId) = f.reader().use { c ->
                    c.readSession(Supplier {
                        val snap = c.currentSnapshotId
                        val table = c.getTable("main", "t", snap)!!
                        val col = c.getTableColumns(table.tableId, snap).single { it.columnName == "c_int" }
                        Triple(snap, table.tableId, col.columnId)
                    })
                }
                // Authored SET DEFAULT -> DROP DEFAULT version chain on an existing MySQL 1.1 catalog.
                val sSet = sCreate + 1
                val sDrop = sCreate + 2
                for (snap in listOf(sSet, sDrop)) {
                    f.metadata(
                        "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
                            "SELECT $snap,snapshot_time,schema_version+${snap - sCreate},next_catalog_id,next_file_id " +
                            "FROM ducklake_snapshot WHERE snapshot_id=$sCreate",
                    )
                }
                f.metadata(
                    "UPDATE ducklake_column SET end_snapshot=$sSet " +
                        "WHERE table_id=$tableId AND column_id=$cIntId AND begin_snapshot=$sCreate",
                )
                f.metadata(
                    "INSERT INTO ducklake_column(column_id,begin_snapshot,end_snapshot,table_id,column_order," +
                        "column_name,column_type,initial_default,default_value,nulls_allowed,parent_column," +
                        "default_value_type,default_value_dialect) " +
                        "SELECT column_id,$sSet,$sDrop,table_id,column_order,column_name,column_type," +
                        "initial_default,'99',nulls_allowed,parent_column,'literal','duckdb' " +
                        "FROM ducklake_column WHERE table_id=$tableId AND column_id=$cIntId AND begin_snapshot=$sCreate",
                )
                f.metadata(
                    "INSERT INTO ducklake_column(column_id,begin_snapshot,end_snapshot,table_id,column_order," +
                        "column_name,column_type,initial_default,default_value,nulls_allowed,parent_column," +
                        "default_value_type,default_value_dialect) " +
                        "SELECT column_id,$sDrop,NULL,table_id,column_order,column_name,column_type," +
                        "initial_default,'NULL',nulls_allowed,parent_column,'literal','duckdb' " +
                        "FROM ducklake_column WHERE table_id=$tableId AND column_id=$cIntId AND begin_snapshot=$sCreate",
                )
                f.reader().use { c ->
                    c.readSession(Supplier {
                        val planning = c.readPlanningMetadata()
                        val atHead = c.getAllColumnsWithParentage(tableId, sDrop)
                        val viaPages = drain<Long, DucklakeColumn>(
                            { planning.getColumnsPage(tableId, sDrop, it, 1) },
                            { it.columnId },
                        )
                        assertThat(viaPages).containsExactlyElementsOf(atHead.sortedBy { it.columnId })
                        assertThat(c.getTableColumns(tableId, sDrop)).containsExactlyElementsOf(atHead)

                        val byName = atHead.associateBy { it.columnName }
                        assertScalarBaseline(byName, cIntExpected = ExpectedDefault("42", "NULL", "literal", "duckdb", DucklakeColumnDefaultKind.NONE))

                        val versionsPlanning = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                            { planning.listColumnVersionsPage(tableId, 0, sDrop, it, 1) },
                            { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                        )
                        val versionsCatalog = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                            { c.listColumnVersionsPage(tableId, 0, sDrop, it, 1) },
                            { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                        )
                        assertThat(versionsCatalog).containsExactlyElementsOf(versionsPlanning)
                        val cIntVersions = versionsPlanning.filter { it.columnName == "c_int" }
                        assertThat(cIntVersions.map { listOf(it.beginSnapshot, it.endSnapshot, it.initialDefault, it.defaultValue, it.currentDefault().kind) })
                            .containsExactly(
                                listOf(sCreate, sSet, "42", "42", DucklakeColumnDefaultKind.LITERAL),
                                listOf(sSet, sDrop, "42", "99", DucklakeColumnDefaultKind.LITERAL),
                                listOf(sDrop, null, "42", "NULL", DucklakeColumnDefaultKind.NONE),
                            )
                    })
                }
            }
        }
        @Test
        fun unknownKindsNullDialectAndCustomDialectFailClosedOnMysql11() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(a INTEGER, b INTEGER, c INTEGER, d INTEGER, e INTEGER, f INTEGER)")
                val tableId = f.reader().use { c ->
                    c.readSession(Supplier { c.getTable("main", "t", c.currentSnapshotId)!!.tableId })
                }
                applyAuthoredDefaultCases(tableId) { f.metadata(it) }
                f.reader().use { c ->
                    c.readSession(Supplier {
                        verifyAuthoredDefaultCases(c, tableId, c.currentSnapshotId, hasPlanningApi = true)
                    })
                }
            }
        }
    }

    @Test
    fun wideCurrentDefaultMetadataHonorsSqlTextBudgetsAcrossPlanningVersionHistoryAndColumnReads() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER, v VARCHAR)")
            val wide = "d".repeat(8000)
            f.metadata("UPDATE ducklake_column SET default_value='$wide', default_value_type='literal' WHERE column_name='v'")
            f.reader().use { c ->
                c.readSession(Supplier {
                    val snap = c.currentSnapshotId
                    val tableId = c.getTable("main", "t", snap)!!.tableId
                    val planning = c.readPlanningMetadata()
                    assertThatThrownBy { planning.getColumnsPage(tableId, snap, null, 1024) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("text")
                    assertThatThrownBy { planning.listColumnVersionsPage(tableId, 0, snap, null, 1024) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("text")
                    val paged = drain<Long, DucklakeColumn>(
                        { planning.getColumnsPage(tableId, snap, it, 1) },
                        { it.columnId },
                    ).single { it.columnName == "v" }
                    val versioned = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                        { planning.listColumnVersionsPage(tableId, 0, snap, it, 1) },
                        { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                    ).single { it.columnName == "v" }
                    assertThat(paged.defaultValue).isEqualTo(wide)
                    assertThat(paged.currentDefault().literalValue()).isEqualTo(wide)
                    assertThat(versioned).isEqualTo(paged)
                    assertThat(c.getTableColumns(tableId, snap).single { it.columnName == "v" }).isEqualTo(paged)
                })
            }

            // Exceeding the hard 16,384-character ceiling in any of the three default columns must fail closed.
            val oversized = "z".repeat(16385)
            for (column in listOf("default_value", "default_value_type", "default_value_dialect")) {
                f.metadata(
                    "UPDATE ducklake_column SET default_value='ok', default_value_type='literal', " +
                        "default_value_dialect='duckdb' WHERE column_name='v'",
                )
                f.metadata("UPDATE ducklake_column SET $column='$oversized' WHERE column_name='v'")
                f.reader().use { c ->
                    c.readSession(Supplier {
                        val snap = c.currentSnapshotId
                        val tableId = c.getTable("main", "t", snap)!!.tableId
                        val planning = c.readPlanningMetadata()
                        for (read in listOf<() -> Any?>(
                            { c.getTableColumns(tableId, snap) },
                            { c.getAllColumnsWithParentage(tableId, snap) },
                            { planning.getColumnsPage(tableId, snap, null, 1) },
                            { planning.listColumnVersionsPage(tableId, 0, snap, null, 1) },
                            { c.listColumnVersionsPage(tableId, 0, snap, null, 1) },
                        )) {
                            assertThatThrownBy { read() }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining("text")
                        }
                    })
                }
            }
        }
    }

    @Test
    fun spec11LayoutValidationRejectsNarrowedDefaultValueColumnsOnPostgres() {
        for (column in listOf("default_value", "default_value_dialect")) {
            Spec11PostgresFixture().use { f ->
                f.native("CREATE TABLE lake.t(i INTEGER DEFAULT 1)")
                f.metadata("ALTER TABLE ducklake_column ALTER COLUMN $column TYPE VARCHAR(16)")
                f.reader().use { c ->
                    assertThatThrownBy {
                        c.readSession(Supplier { c.currentSnapshotId })
                    }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("ducklake_column.$column")
                }
            }
        }
    }

    @Test
    fun cancelledSessionStopsAllColumnReadPathsAndCancelsLockedPostgresColumnQueries() {
        Spec11PostgresFixture().use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER DEFAULT 7, v VARCHAR DEFAULT 'ok')")
            f.reader(maxConnections = 1).use { c ->
                val (snap, tableId) = c.readSession(Supplier {
                    val s = c.currentSnapshotId
                    s to c.getTable("main", "t", s)!!.tableId
                })

                // Pre-cancelled control stops every column read entry point before executing SQL.
                val cancelled = DucklakeReadSessionControl(30)
                assertThatThrownBy {
                    c.readSession(cancelled, Supplier {
                        val planning = c.readPlanningMetadata()
                        assertThat(c.getTableColumns(tableId, snap)).hasSize(2)
                        assertThat(cancelled.cancel()).isFalse()
                        for (read in listOf<() -> Any?>(
                            { c.getTableColumns(tableId, snap) },
                            { c.getAllColumnsWithParentage(tableId, snap) },
                            { planning.getColumnsPage(tableId, snap, null, 1) },
                            { planning.listColumnVersionsPage(tableId, 0, snap, null, 1) },
                            { c.listColumnVersionsPage(tableId, 0, snap, null, 1) },
                        )) {
                            assertThatThrownBy { read() }.isInstanceOf(CancellationException::class.java)
                        }
                    })
                }.isInstanceOf(CancellationException::class.java)

                // Real locked ducklake_column query stops via statement.cancel() before unlock, and pool recovers.
                assertLockedColumnQueryCancels(f) { control ->
                    c.readSession(control, Supplier {
                        c.readPlanningMetadata().getColumnsPage(tableId, snap, null, 1)
                    })
                }
                assertLockedColumnQueryCancels(f) { control ->
                    c.readSession(control, Supplier {
                        c.readPlanningMetadata().listColumnVersionsPage(tableId, 0, snap, null, 1)
                    })
                }
                c.readSession(Supplier {
                    val cols = c.readPlanningMetadata().getColumnsPage(tableId, snap, null, 10)
                    assertThat(cols.single { it.columnName == "i" }.currentDefault().literalValue()).isEqualTo("7")
                })
            }
        }
    }

    private fun assertLockedColumnQueryCancels(
        f: Spec11PostgresFixture,
        read: (DucklakeReadSessionControl) -> Unit,
    ) {
        f.metadataConnection().use { lock ->
            lock.autoCommit = false
            lock.createStatement().use { it.execute("LOCK TABLE ducklake_column IN ACCESS EXCLUSIVE MODE") }
            val executor = Executors.newSingleThreadExecutor()
            val control = DucklakeReadSessionControl(30)
            try {
                val future = executor.submit { read(control) }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                var waiting = false
                while (!future.isDone && System.nanoTime() < deadline && !waiting) {
                    waiting = waitingColumnQueries(f) > 0
                    if (!waiting) TimeUnit.MILLISECONDS.sleep(20)
                }
                assertThat(waiting).isTrue()
                assertThat(control.cancel()).isTrue()
                assertThatThrownBy { future.get(6, TimeUnit.SECONDS) }
                    .isInstanceOf(ExecutionException::class.java)
                    .hasCauseInstanceOf(DataAccessException::class.java)
                assertThat(waitingColumnQueries(f)).isZero()
            } finally {
                lock.rollback()
                executor.shutdownNow()
                assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
            }
        }
    }

    private fun waitingColumnQueries(f: Spec11PostgresFixture): Long = f.rows(
        "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() " +
            "AND wait_event_type='Lock' AND query LIKE '%ducklake_column%'",
    ).single().single()!!.toLong()
}

private data class EvolutionSnapshots(
    val create: Long,
    val add: Long,
    val setLiteral: Long,
    val setExpr: Long,
    val dropAdd: Long,
    val setStrNull: Long,
    val dropStr: Long,
    val addNestedZ: Long,
    val addNestedW: Long,
)

private data class ExpectedDefault(
    val initial: String?,
    val rawValue: String?,
    val rawType: String?,
    val dialect: String?,
    val kind: DucklakeColumnDefaultKind,
)

private fun seedFullNativeEvolution(
    native: (String) -> Unit,
    currentSnapshot: () -> Long,
): EvolutionSnapshots {
    native(
        "CREATE TABLE lake.t(" +
            "c_none INTEGER, c_null INTEGER DEFAULT NULL, c_int INTEGER DEFAULT 42, " +
            "c_str VARCHAR DEFAULT 'hello', c_str_null VARCHAR DEFAULT 'NULL', " +
            "c_str_lower VARCHAR DEFAULT 'null', c_quote VARCHAR DEFAULT 'hi ''there''', " +
            "c_empty VARCHAR DEFAULT '', c_expr INTEGER DEFAULT (1 + 1), " +
            "s STRUCT(x INTEGER, y VARCHAR))",
    )
    val sCreate = currentSnapshot()
    native("ALTER TABLE lake.t ADD COLUMN c_add INTEGER DEFAULT 10")
    val sAdd = currentSnapshot()
    native("ALTER TABLE lake.t ALTER COLUMN c_add SET DEFAULT 20")
    val sSetLiteral = currentSnapshot()
    native("ALTER TABLE lake.t ALTER COLUMN c_add SET DEFAULT (1 + 2)")
    val sSetExpr = currentSnapshot()
    native("ALTER TABLE lake.t ALTER COLUMN c_add DROP DEFAULT")
    val sDropAdd = currentSnapshot()
    native("ALTER TABLE lake.t ALTER COLUMN c_str SET DEFAULT 'NULL'")
    val sSetStrNull = currentSnapshot()
    native("ALTER TABLE lake.t ALTER COLUMN c_str DROP DEFAULT")
    val sDropStr = currentSnapshot()
    native("ALTER TABLE lake.t ADD COLUMN s.z INTEGER DEFAULT 7")
    val sAddZ = currentSnapshot()
    native("ALTER TABLE lake.t ADD COLUMN s.w VARCHAR DEFAULT 'NULL'")
    val sAddW = currentSnapshot()
    return EvolutionSnapshots(sCreate, sAdd, sSetLiteral, sSetExpr, sDropAdd, sSetStrNull, sDropStr, sAddZ, sAddW)
}

private fun verifyFullNativeEvolution(
    c: JdbcDucklakeCatalog,
    snaps: EvolutionSnapshots,
    hasPlanningApi: Boolean,
) {
    val head = snaps.addNestedW
    val tableId = c.getTable("main", "t", head)!!.tableId

    // Verify coherence between getTableColumns, getAllColumnsWithParentage, and planning getColumnsPage.
    for (snap in listOf(snaps.create, snaps.add, snaps.setLiteral, snaps.setExpr, snaps.dropAdd, snaps.setStrNull, head)) {
        val all = c.getAllColumnsWithParentage(tableId, snap)
        val topLevel = c.getTableColumns(tableId, snap)
        val expectedTop = all.filter { it.parentColumn == null }
        assertThat(topLevel.map { listOf(it.columnId, it.initialDefault, it.defaultValue, it.defaultValueType, it.defaultValueDialect, it.currentDefault()) })
            .containsExactlyElementsOf(
                expectedTop.map { listOf(it.columnId, it.initialDefault, it.defaultValue, it.defaultValueType, it.defaultValueDialect, it.currentDefault()) },
            )
        if (hasPlanningApi) {
            val paged = drain<Long, DucklakeColumn>(
                { c.readPlanningMetadata().getColumnsPage(tableId, snap, it, 1) },
                { it.columnId },
            )
            assertThat(paged).containsExactlyElementsOf(all.sortedBy { it.columnId })
        }
    }

    val headByName = c.getAllColumnsWithParentage(tableId, head).associateBy { it.columnName }
    assertScalarBaseline(headByName, cStrExpected = ExpectedDefault("hello", "NULL", "literal", "duckdb", DucklakeColumnDefaultKind.NONE))
    assertColumnDefault(headByName.getValue("c_add"), ExpectedDefault("10", "NULL", "literal", "duckdb", DucklakeColumnDefaultKind.NONE))
    assertNestedStructDefaults(headByName)

    // Version history across SET/DROP DEFAULT keeps initialDefault separate from evolving current default.
    val versionsCatalog = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
        { c.listColumnVersionsPage(tableId, 0, head, it, 1) },
        { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
    )
    if (hasPlanningApi) {
        val versionsPlanning = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
            { c.readPlanningMetadata().listColumnVersionsPage(tableId, 0, head, it, 1) },
            { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
        )
        assertThat(versionsPlanning).containsExactlyElementsOf(versionsCatalog)
    }

    val addVersions = versionsCatalog.filter { it.columnName == "c_add" }
    assertThat(addVersions.map { listOf(it.beginSnapshot, it.endSnapshot, it.initialDefault, it.defaultValue, it.defaultValueType, it.defaultValueDialect, it.currentDefault().kind) })
        .containsExactly(
            listOf(snaps.add, snaps.setLiteral, "10", "10", "literal", "duckdb", DucklakeColumnDefaultKind.LITERAL),
            listOf(snaps.setLiteral, snaps.setExpr, "10", "20", "literal", "duckdb", DucklakeColumnDefaultKind.LITERAL),
            listOf(snaps.setExpr, snaps.dropAdd, "10", "(1 + 2)", "expression", "duckdb", DucklakeColumnDefaultKind.EXPRESSION),
            listOf(snaps.dropAdd, null, "10", "NULL", "literal", "duckdb", DucklakeColumnDefaultKind.NONE),
        )

    val strVersions = versionsCatalog.filter { it.columnName == "c_str" }
    assertThat(strVersions.map { listOf(it.beginSnapshot, it.endSnapshot, it.initialDefault, it.defaultValue, it.defaultValueType, it.currentDefault().kind) })
        .containsExactly(
            listOf(snaps.create, snaps.setStrNull, "hello", "hello", "literal", DucklakeColumnDefaultKind.LITERAL),
            listOf(snaps.setStrNull, snaps.dropStr, "hello", "'NULL'", "expression", DucklakeColumnDefaultKind.EXPRESSION),
            listOf(snaps.dropStr, null, "hello", "NULL", "literal", DucklakeColumnDefaultKind.NONE),
        )
}

private fun assertNestedStructDefaults(byName: Map<String, DucklakeColumn>) {
    val parentS = byName.getValue("s")
    assertThat(parentS.parentColumn).isNull()
    assertColumnDefault(parentS, ExpectedDefault(null, "NULL", "", "duckdb", DucklakeColumnDefaultKind.NONE))
    for (childName in listOf("x", "y")) {
        val child = byName.getValue(childName)
        assertThat(child.parentColumn).isEqualTo(parentS.columnId)
        assertColumnDefault(child, ExpectedDefault(null, "NULL", "literal", "duckdb", DucklakeColumnDefaultKind.NONE))
    }
    val childZ = byName.getValue("z")
    assertThat(childZ.parentColumn).isEqualTo(parentS.columnId)
    assertColumnDefault(childZ, ExpectedDefault("7", "7", "literal", "duckdb", DucklakeColumnDefaultKind.LITERAL))
    val childW = byName.getValue("w")
    assertThat(childW.parentColumn).isEqualTo(parentS.columnId)
    assertColumnDefault(childW, ExpectedDefault("NULL", "'NULL'", "expression", "duckdb", DucklakeColumnDefaultKind.EXPRESSION))
}

private fun assertScalarBaseline(
    byName: Map<String, DucklakeColumn>,
    cIntExpected: ExpectedDefault = ExpectedDefault("42", "42", "literal", "duckdb", DucklakeColumnDefaultKind.LITERAL),
    cStrExpected: ExpectedDefault = ExpectedDefault("hello", "hello", "literal", "duckdb", DucklakeColumnDefaultKind.LITERAL),
) {
    assertColumnDefault(byName.getValue("c_none"), ExpectedDefault(null, "NULL", "literal", "duckdb", DucklakeColumnDefaultKind.NONE))
    assertColumnDefault(byName.getValue("c_null"), ExpectedDefault(null, "NULL", "literal", "duckdb", DucklakeColumnDefaultKind.NONE))
    assertColumnDefault(byName.getValue("c_int"), cIntExpected)
    assertColumnDefault(byName.getValue("c_str"), cStrExpected)
    assertColumnDefault(byName.getValue("c_str_null"), ExpectedDefault("NULL", "'NULL'", "expression", "duckdb", DucklakeColumnDefaultKind.EXPRESSION))
    assertColumnDefault(byName.getValue("c_str_lower"), ExpectedDefault("null", "null", "literal", "duckdb", DucklakeColumnDefaultKind.LITERAL))
    assertColumnDefault(byName.getValue("c_quote"), ExpectedDefault("hi 'there'", "hi 'there'", "literal", "duckdb", DucklakeColumnDefaultKind.LITERAL))
    assertColumnDefault(byName.getValue("c_empty"), ExpectedDefault("", "", "literal", "duckdb", DucklakeColumnDefaultKind.LITERAL))
    assertColumnDefault(byName.getValue("c_expr"), ExpectedDefault(null, "(1 + 1)", "expression", "duckdb", DucklakeColumnDefaultKind.EXPRESSION))
}

private fun assertColumnDefault(col: DucklakeColumn, expected: ExpectedDefault) {
    assertThat(col.initialDefault).`as`("${col.columnName}.initialDefault").isEqualTo(expected.initial)
    assertThat(col.defaultValue).`as`("${col.columnName}.defaultValue").isEqualTo(expected.rawValue)
    assertThat(col.defaultValueType).`as`("${col.columnName}.defaultValueType").isEqualTo(expected.rawType)
    assertThat(col.defaultValueDialect).`as`("${col.columnName}.defaultValueDialect").isEqualTo(expected.dialect)
    val current = col.currentDefault()
    assertThat(current.kind).`as`("${col.columnName}.currentDefault.kind").isEqualTo(expected.kind)
    assertThat(current.rawValue).isEqualTo(expected.rawValue)
    assertThat(current.rawType).isEqualTo(expected.rawType)
    assertThat(current.dialect).isEqualTo(expected.dialect)
    when (expected.kind) {
        DucklakeColumnDefaultKind.LITERAL -> {
            assertThat(current.literalValue()).isEqualTo(expected.rawValue)
            assertThat(current.expression()).isNull()
        }
        DucklakeColumnDefaultKind.EXPRESSION -> {
            assertThat(current.literalValue()).isNull()
            assertThat(current.expression()).isEqualTo(expected.rawValue)
        }
        DucklakeColumnDefaultKind.NONE, DucklakeColumnDefaultKind.UNKNOWN -> {
            assertThat(current.literalValue()).isNull()
            assertThat(current.expression()).isNull()
        }
    }
}

private fun applyAuthoredDefaultCases(tableId: Long, metadata: (String) -> Unit) {
    metadata("UPDATE ducklake_column SET default_value='42', default_value_type='unknown', default_value_dialect=NULL WHERE table_id=$tableId AND column_name='a'")
    metadata("UPDATE ducklake_column SET default_value='NULL', default_value_type='unknown', default_value_dialect='duckdb' WHERE table_id=$tableId AND column_name='b'")
    metadata("UPDATE ducklake_column SET default_value=NULL, default_value_type='expression', default_value_dialect='duckdb' WHERE table_id=$tableId AND column_name='c'")
    metadata("UPDATE ducklake_column SET default_value='42', default_value_type=NULL, default_value_dialect=NULL WHERE table_id=$tableId AND column_name='d'")
    metadata("UPDATE ducklake_column SET default_value='NULL', default_value_type=NULL, default_value_dialect=NULL WHERE table_id=$tableId AND column_name='e'")
    metadata("UPDATE ducklake_column SET default_value='1 + 1', default_value_type='expression', default_value_dialect='trino' WHERE table_id=$tableId AND column_name='f'")
}

private fun verifyAuthoredDefaultCases(
    c: JdbcDucklakeCatalog,
    tableId: Long,
    snap: Long,
    hasPlanningApi: Boolean,
) {
    val all = c.getAllColumnsWithParentage(tableId, snap)
    assertThat(c.getTableColumns(tableId, snap)).containsExactlyElementsOf(all)
    val versions = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
        { c.listColumnVersionsPage(tableId, 0, snap, it, 1) },
        { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
    )
    assertThat(versions).containsExactlyElementsOf(all.sortedBy { it.columnId })
    if (hasPlanningApi) {
        val planning = c.readPlanningMetadata()
        val paged = drain<Long, DucklakeColumn>(
            { planning.getColumnsPage(tableId, snap, it, 1) },
            { it.columnId },
        )
        assertThat(paged).containsExactlyElementsOf(all.sortedBy { it.columnId })
        val planningVersions = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
            { planning.listColumnVersionsPage(tableId, 0, snap, it, 1) },
            { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
        )
        assertThat(planningVersions).containsExactlyElementsOf(versions)
    }
    val byName = all.associateBy { it.columnName }
    assertColumnDefault(byName.getValue("a"), ExpectedDefault(null, "42", "unknown", null, DucklakeColumnDefaultKind.UNKNOWN))
    assertColumnDefault(byName.getValue("b"), ExpectedDefault(null, "NULL", "unknown", "duckdb", DucklakeColumnDefaultKind.UNKNOWN))
    assertColumnDefault(byName.getValue("c"), ExpectedDefault(null, null, "expression", "duckdb", DucklakeColumnDefaultKind.UNKNOWN))
    assertColumnDefault(byName.getValue("d"), ExpectedDefault(null, "42", null, null, DucklakeColumnDefaultKind.LITERAL))
    assertColumnDefault(byName.getValue("e"), ExpectedDefault(null, "NULL", null, null, DucklakeColumnDefaultKind.NONE))
    assertColumnDefault(byName.getValue("f"), ExpectedDefault(null, "1 + 1", "expression", "trino", DucklakeColumnDefaultKind.EXPRESSION))
}

private fun <C, T> drain(fetch: (C?) -> List<T>, cursor: (T) -> C): List<T> = buildList {
    var after: C? = null
    repeat(64) {
        val page = fetch(after)
        assertThat(page.size).isLessThanOrEqualTo(1)
        if (page.isEmpty()) return@buildList
        val next = cursor(page.single())
        assertThat(next).isNotEqualTo(after)
        addAll(page)
        after = next
    }
    error("Page drain did not terminate")
}
