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

import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_DATA_FILE
import dev.brikk.ducklake.catalog.schema.PublicDbTables.DUCKLAKE_FILE_COLUMN_STATS
import dev.brikk.ducklake.catalog.testing.CatalogTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier

/**
 * Authoritative per-file range-pruning defense against contradictory legacy `add_files` statistics.
 *
 * Legacy `add_files` could persist `value_count = 0` with `min_value = '0', max_value = '0'` and
 * `null_count = num_values` on both required and nullable leaves. When mixed with clean nonempty
 * files, table-level aggregate suppression cannot cover the nullable column; per-file pruning in
 * [JdbcDucklakeRangePruning.findDataFileIdsInRange] must fail open on contradictory stats across
 * all column types while preserving genuine all-null handling and normal pruning on healthy files.
 */
internal class TestJdbcDucklakeCatalogLegacyRangeStatsGuard {
    @Nested inner class Local : MixedLegacyParquetContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack :
        MixedLegacyParquetContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack :
        MixedLegacyParquetContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : MixedLegacyParquetContract({ LegacyWriteFixture.Postgres() })

    @Test
    fun mysqlMixedNullableAndRequiredLegacyStatsRetainWhereMatchingRowAndKeepCountsUnchanged() {
        // DuckDB 2.0.1's mysql_scanner rejects multi-insert native writes ("UPDATE syntax not supported"),
        // so write real Parquet files via DuckDB COPY and register them through the catalog on MySQL.
        LegacyWriteFixture.MySql().use { f ->
            f.seed()
            val scenario = f.reader().use { c ->
                c.createTable(
                    "main",
                    "t",
                    listOf(
                        TableColumnSpec.leaf("req_id", "int32", false),
                        TableColumnSpec.leaf("opt_val", "int32", true),
                        TableColumnSpec.leaf("opt_tag", "varchar", true),
                    ),
                    null,
                    null,
                )
                val createSnap = c.currentSnapshotId
                val table = c.getTable("main", "t", createSnap)!!
                val cols = c.getTableColumns(table.tableId, createSnap).associateBy { it.columnName }
                val req = cols.getValue("req_id").columnId
                val optVal = cols.getValue("opt_val").columnId
                val optTag = cols.getValue("opt_tag").columnId

                val tableDir = resolveTableDir(c, "main", "t", createSnap)
                writeParquet(
                    tableDir.resolve("legacy.parquet"),
                    "SELECT 10::INTEGER AS req_id, 10::INTEGER AS opt_val, 'match'::VARCHAR AS opt_tag " +
                        "UNION ALL SELECT 20::INTEGER, 20::INTEGER, 'mid'::VARCHAR",
                )
                writeParquet(
                    tableDir.resolve("clean.parquet"),
                    "SELECT 100::INTEGER AS req_id, 100::INTEGER AS opt_val, 'zeta'::VARCHAR AS opt_tag " +
                        "UNION ALL SELECT 200::INTEGER, 200::INTEGER, 'zz'::VARCHAR",
                )
                writeParquet(
                    tableDir.resolve("all_null.parquet"),
                    "SELECT 300::INTEGER AS req_id, NULL::INTEGER AS opt_val, NULL::VARCHAR AS opt_tag",
                )

                c.commitInsert(
                    table.tableId,
                    listOf(
                        DucklakeWriteFragment(
                            "legacy.parquet",
                            512L,
                            32L,
                            2L,
                            listOf(
                                DucklakeFileColumnStats(req, 16L, 2L, 0L, "10", "20", null),
                                DucklakeFileColumnStats(optVal, 16L, 2L, 0L, "10", "20", null),
                                DucklakeFileColumnStats(optTag, 16L, 2L, 0L, "match", "mid", null),
                            ),
                        ),
                        DucklakeWriteFragment(
                            "clean.parquet",
                            512L,
                            32L,
                            2L,
                            listOf(
                                DucklakeFileColumnStats(req, 16L, 2L, 0L, "100", "200", null),
                                DucklakeFileColumnStats(optVal, 16L, 2L, 0L, "100", "200", null),
                                DucklakeFileColumnStats(optTag, 16L, 2L, 0L, "zeta", "zz", null),
                            ),
                        ),
                        DucklakeWriteFragment(
                            "all_null.parquet",
                            512L,
                            32L,
                            1L,
                            listOf(
                                DucklakeFileColumnStats(req, 16L, 1L, 0L, "300", "300", null),
                                DucklakeFileColumnStats(optVal, 16L, 0L, 1L, null, null, null),
                                DucklakeFileColumnStats(optTag, 16L, 0L, 1L, null, null, null),
                            ),
                        ),
                    ),
                )
                val snap = c.currentSnapshotId
                val filesByPath = c.getDataFiles(table.tableId, snap).associate { it.path to it.dataFileId }
                MixedLegacyScenario(
                    tableId = table.tableId,
                    snapshotId = snap,
                    legacyFileId = filesByPath.getValue("legacy.parquet"),
                    cleanFileId = filesByPath.getValue("clean.parquet"),
                    allNullFileId = filesByPath.getValue("all_null.parquet"),
                    reqCol = req,
                    optValCol = optVal,
                    optTagCol = optTag,
                )
            }

            verifyMixedLegacyPruning(f, scenario)
        }
    }

    abstract class MixedLegacyParquetContract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun mixedNullableAndRequiredLegacyAddFilesStatsRetainWhereMatchingRowAndKeepCountsUnchanged(): Unit =
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',0); " +
                        "CREATE TABLE lake.t(req_id INTEGER NOT NULL, opt_val INTEGER, opt_tag VARCHAR); " +
                        "INSERT INTO lake.t VALUES (10, 10, 'match'), (20, 20, 'mid')",
                )
                val legacyFileId = f.reader().use { c ->
                    val snap = c.currentSnapshotId
                    val table = c.getTable("main", "t", snap)!!.tableId
                    c.getDataFiles(table, snap).single().dataFileId
                }
                f.native("INSERT INTO lake.t VALUES (100, 100, 'zeta'), (200, 200, 'zz')")
                val cleanFileId = f.reader().use { c ->
                    val snap = c.currentSnapshotId
                    val table = c.getTable("main", "t", snap)!!.tableId
                    c.getDataFiles(table, snap).map { it.dataFileId }.single { it != legacyFileId }
                }
                f.native("INSERT INTO lake.t VALUES (300, NULL, NULL)")
                val scenario = f.reader().use { c ->
                    val snap = c.currentSnapshotId
                    val table = c.getTable("main", "t", snap)!!.tableId
                    val allNull = c.getDataFiles(table, snap)
                        .map { it.dataFileId }
                        .single { it != legacyFileId && it != cleanFileId }
                    val cols = c.getTableColumns(table, snap).associateBy { it.columnName }
                    MixedLegacyScenario(
                        tableId = table,
                        snapshotId = snap,
                        legacyFileId = legacyFileId,
                        cleanFileId = cleanFileId,
                        allNullFileId = allNull,
                        reqCol = cols.getValue("req_id").columnId,
                        optValCol = cols.getValue("opt_val").columnId,
                        optTagCol = cols.getValue("opt_tag").columnId,
                    )
                }

                verifyMixedLegacyPruning(f, scenario)
            }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    inner class GuardMatrixAndPaging {
        private lateinit var server: TestingDucklakePostgreSqlCatalogServer
        private lateinit var isolated: JdbcDucklakeCatalogTestDataGenerator.IsolatedCatalog
        private var catalog: JdbcDucklakeCatalog? = null
        private val tableSeq = AtomicInteger()

        @BeforeAll
        fun setUpClass() {
            server = TestingDucklakePostgreSqlCatalogServer()
            isolated = JdbcDucklakeCatalogTestDataGenerator.generateIsolatedCatalog(server, "legacy-range-stats-guard")
            catalog = JdbcDucklakeCatalog(isolated.config(5))
        }

        @AfterAll
        fun tearDownClass() {
            catalog?.close()
            if (::server.isInitialized) {
                server.close()
            }
        }

        private fun openConnection(): Connection =
            DriverManager.getConnection(isolated.jdbcUrl, isolated.user, isolated.password)

        @Test
        fun requiredNullCountPositiveFailsOpenWhileNullableWithNullsStillPrunes() {
            val tableName = "req_vs_null_${tableSeq.incrementAndGet()}"
            val c = catalog!!
            c.createTable(
                "test_schema",
                tableName,
                listOf(
                    TableColumnSpec.leaf("req", "int32", false),
                    TableColumnSpec.leaf("opt", "int32", true),
                ),
                null,
                null,
            )
            val tableId = c.getTable("test_schema", tableName, c.currentSnapshotId)!!.tableId
            val cols = c.getTableColumns(tableId, c.currentSnapshotId).associateBy { it.columnName }
            val reqCol = cols.getValue("req").columnId
            val optCol = cols.getValue("opt").columnId

            c.commitInsert(
                tableId,
                listOf(
                    // File 1: required column has null_count > 0 even with value_count > 0 -> corrupt;
                    // nullable column has value_count > 0 and null_count > 0 -> healthy!
                    DucklakeWriteFragment(
                        "f1.parquet",
                        512L,
                        32L,
                        3L,
                        listOf(
                            DucklakeFileColumnStats(reqCol, 16L, 2L, 1L, "100", "200", null),
                            DucklakeFileColumnStats(optCol, 16L, 2L, 1L, "100", "200", null),
                        ),
                    ),
                    // File 2: healthy required and healthy nullable.
                    DucklakeWriteFragment(
                        "f2.parquet",
                        512L,
                        32L,
                        2L,
                        listOf(
                            DucklakeFileColumnStats(reqCol, 16L, 2L, 0L, "100", "200", null),
                            DucklakeFileColumnStats(optCol, 16L, 2L, 0L, "100", "200", null),
                        ),
                    ),
                    // File 3: unknown counts (NULL, NULL) with healthy bounds -> still prunes.
                    DucklakeWriteFragment(
                        "f3.parquet",
                        512L,
                        32L,
                        2L,
                        listOf(
                            DucklakeFileColumnStats(reqCol, 16L, null, null, "100", "200", null),
                            DucklakeFileColumnStats(optCol, 16L, null, null, "100", "200", null),
                        ),
                    ),
                ),
            )
            val snap = c.currentSnapshotId
            val f1 = fileIdForPath(tableId, "f1.parquet")

            assertThat(c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(reqCol, "10", "10")))
                .`as`("required column with null_count > 0 must be retained; healthy siblings pruned")
                .containsExactly(f1)
            assertThat(c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(optCol, "10", "10")))
                .`as`("nullable column with value_count > 0 and null_count > 0 keeps normal pruning")
                .isEmpty()
        }

        @Test
        fun nullableZeroValueCountWithOneSidedBoundsOrNegativeCountsFailsOpen() {
            val tableName = "zero_and_neg_${tableSeq.incrementAndGet()}"
            val c = catalog!!
            c.createTable(
                "test_schema",
                tableName,
                listOf(TableColumnSpec.leaf("v", "int32", true)),
                null,
                null,
            )
            val tableId = c.getTable("test_schema", tableName, c.currentSnapshotId)!!.tableId
            val colId = c.getTableColumns(tableId, c.currentSnapshotId).single().columnId

            c.commitInsert(
                tableId,
                listOf(
                    fragment("zero_min_only.parquet", colId, 0L, 0L, "0", null),
                    fragment("zero_max_only.parquet", colId, 0L, 2L, null, "0"),
                    fragment("neg_val.parquet", colId, 1L, 0L, "100", "200"),
                    fragment("neg_null.parquet", colId, 1L, 0L, "100", "200"),
                    fragment("healthy.parquet", colId, 2L, 0L, "100", "200"),
                    fragment("all_null.parquet", colId, 0L, 2L, null, null),
                ),
            )
            val snap = c.currentSnapshotId
            val zeroMinOnly = fileIdForPath(tableId, "zero_min_only.parquet")
            val zeroMaxOnly = fileIdForPath(tableId, "zero_max_only.parquet")
            val negVal = fileIdForPath(tableId, "neg_val.parquet")
            val negNull = fileIdForPath(tableId, "neg_null.parquet")
            val healthy = fileIdForPath(tableId, "healthy.parquet")
            val allNull = fileIdForPath(tableId, "all_null.parquet")

            // Overwrite to inject negative counts and partial-NULL counts directly in catalog metadata.
            overwriteFileStat(tableId, colId, zeroMaxOnly, valueCount = 0L, nullCount = null, min = null, max = "0")
            overwriteFileStat(tableId, colId, negVal, valueCount = -1L, nullCount = 0L, min = "100", max = "200")
            overwriteFileStat(tableId, colId, negNull, valueCount = 2L, nullCount = -1L, min = "100", max = "200")

            // Upper predicate <= -5: would prune min='0' and min='100' if not guarded.
            assertThat(c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(colId, null, "-5")))
                .containsExactlyInAnyOrder(zeroMinOnly, zeroMaxOnly, negVal, negNull, allNull)
                .doesNotContain(healthy)

            // Lower predicate >= 10, upper <= 10: would prune max='0' and [100,200] if not guarded.
            assertThat(c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(colId, "10", "10")))
                .containsExactlyInAnyOrder(zeroMinOnly, zeroMaxOnly, negVal, negNull, allNull)
                .doesNotContain(healthy)
        }

        @Test
        fun boundContradictionsAndSwappedBoundsGuardAllColumnTypes() {
            data class TypeCase(
                val type: String,
                val bogusMin: String,
                val bogusMax: String,
                val swappedMin: String,
                val swappedMax: String,
                val healthyMin: String,
                val healthyMax: String,
                val queryValue: String,
                val containsNan: Boolean? = null,
            )

            val cases = listOf(
                TypeCase("int32", "0", "0", "200", "100", "100", "200", "10"),
                TypeCase("decimal(38,0)", "0", "0", "200", "100", "100", "200", "10"),
                TypeCase("float64", "0.0", "0.0", "200.0", "100.0", "100.0", "200.0", "10.0", containsNan = false),
                TypeCase(
                    "date",
                    "1970-01-01",
                    "1970-01-01",
                    "2024-12-01",
                    "2024-01-15",
                    "2024-06-01",
                    "2024-12-01",
                    "2024-03-01",
                ),
                TypeCase(
                    "timestamp",
                    "1970-01-01 00:00:00",
                    "1970-01-01 00:00:00",
                    "2024-12-01 00:00:00",
                    "2024-01-15 00:00:00",
                    "2024-06-01 00:00:00",
                    "2024-12-01 00:00:00",
                    "2024-03-01 00:00:00",
                ),
                TypeCase("boolean", "false", "false", "true", "false", "false", "false", "true"),
                TypeCase("varchar", "a", "a", "z", "m", "m", "z", "d"),
            )

            val c = catalog!!
            for (tc in cases) {
                val tableName = "all_types_${tableSeq.incrementAndGet()}"
                c.createTable("test_schema", tableName, listOf(TableColumnSpec.leaf("v", tc.type, true)), null, null)
                val tableId = c.getTable("test_schema", tableName, c.currentSnapshotId)!!.tableId
                val colId = c.getTableColumns(tableId, c.currentSnapshotId).single().columnId

                c.commitInsert(
                    tableId,
                    listOf(
                        fragment("zero_bounds.parquet", colId, 0L, 2L, tc.bogusMin, tc.bogusMax, tc.containsNan),
                        fragment("swapped.parquet", colId, 2L, 0L, tc.swappedMin, tc.swappedMax, tc.containsNan),
                        fragment("healthy.parquet", colId, 2L, 0L, tc.healthyMin, tc.healthyMax, tc.containsNan),
                        fragment("all_null.parquet", colId, 0L, 2L, null, null, tc.containsNan),
                    ),
                )
                val snap = c.currentSnapshotId
                val zeroBounds = fileIdForPath(tableId, "zero_bounds.parquet")
                val swapped = fileIdForPath(tableId, "swapped.parquet")
                val healthy = fileIdForPath(tableId, "healthy.parquet")
                val allNull = fileIdForPath(tableId, "all_null.parquet")

                val retained = c.findDataFileIdsInRange(
                    tableId,
                    snap,
                    ColumnRangePredicate(colId, tc.queryValue, tc.queryValue),
                )
                assertThat(retained)
                    .`as`("type=${tc.type}: contradictory zero-value and swapped files retained, healthy pruned")
                    .containsExactlyInAnyOrder(zeroBounds, swapped, allNull)
                    .doesNotContain(healthy)
            }

            // Float64 with swapped [200.0, 100.0] and contains_nan = TRUE must fail open even on min-side <= 10.0.
            val nanTable = "nan_swap_${tableSeq.incrementAndGet()}"
            c.createTable("test_schema", nanTable, listOf(TableColumnSpec.leaf("f", "float64", true)), null, null)
            val nanTableId = c.getTable("test_schema", nanTable, c.currentSnapshotId)!!.tableId
            val nanColId = c.getTableColumns(nanTableId, c.currentSnapshotId).single().columnId
            c.commitInsert(
                nanTableId,
                listOf(
                    fragment("nan_swapped.parquet", nanColId, 2L, 0L, "200.0", "100.0", false),
                    fragment("nan_healthy.parquet", nanColId, 2L, 0L, "100.0", "200.0", false),
                ),
            )
            val nanSwapped = fileIdForPath(nanTableId, "nan_swapped.parquet")
            val nanHealthy = fileIdForPath(nanTableId, "nan_healthy.parquet")
            overwriteFileStat(
                nanTableId,
                nanColId,
                nanSwapped,
                valueCount = 2L,
                nullCount = 0L,
                min = "200.0",
                max = "100.0",
                containsNan = true,
            )
            overwriteFileStat(
                nanTableId,
                nanColId,
                nanHealthy,
                valueCount = 2L,
                nullCount = 0L,
                min = "100.0",
                max = "200.0",
                containsNan = true,
            )
            assertThat(
                c.findDataFileIdsInRange(nanTableId, c.currentSnapshotId, ColumnRangePredicate(nanColId, null, "10.0")),
            )
                .`as`("float swapped bounds with contains_nan=TRUE fail open on min-side; healthy still prunes")
                .containsExactly(nanSwapped)
        }

        @Test
        fun nestedRequiredStructLeafGuardsNullCountWhileNullableStructAndListLeavesPreservePruning() {
            val tableName = "nested_req_${tableSeq.incrementAndGet()}"
            val c = catalog!!
            c.createTable(
                "test_schema",
                tableName,
                listOf(
                    TableColumnSpec("req_s", "struct", false, listOf(TableColumnSpec.leaf("a", "int32", false))),
                    TableColumnSpec("opt_s", "struct", true, listOf(TableColumnSpec.leaf("b", "int32", false))),
                    TableColumnSpec("req_l", "list", false, listOf(TableColumnSpec.leaf("element", "int32", false))),
                ),
                null,
                null,
            )
            val tableId = c.getTable("test_schema", tableName, c.currentSnapshotId)!!.tableId
            val allCols = c.getAllColumnsWithParentage(tableId, c.currentSnapshotId)
            val reqStructLeaf = allCols.single { it.columnName == "a" }.columnId
            val optStructLeaf = allCols.single { it.columnName == "b" }.columnId
            val listElementLeaf = allCols.single { it.columnName == "element" }.columnId

            c.commitInsert(
                tableId,
                listOf(
                    // File 1: value_count=2, null_count=1, [100,200] on all three leaves.
                    DucklakeWriteFragment(
                        "nested_nulls.parquet",
                        512L,
                        32L,
                        3L,
                        listOf(
                            DucklakeFileColumnStats(reqStructLeaf, 16L, 2L, 1L, "100", "200", null),
                            DucklakeFileColumnStats(optStructLeaf, 16L, 2L, 1L, "100", "200", null),
                            DucklakeFileColumnStats(listElementLeaf, 16L, 2L, 1L, "100", "200", null),
                        ),
                    ),
                    // File 2: legacy value_count=0 with non-null bounds [0,0] on all three leaves.
                    DucklakeWriteFragment(
                        "nested_zero.parquet",
                        512L,
                        32L,
                        2L,
                        listOf(
                            DucklakeFileColumnStats(reqStructLeaf, 16L, 0L, 2L, "0", "0", null),
                            DucklakeFileColumnStats(optStructLeaf, 16L, 0L, 2L, "0", "0", null),
                            DucklakeFileColumnStats(listElementLeaf, 16L, 0L, 2L, "0", "0", null),
                        ),
                    ),
                ),
            )
            val snap = c.currentSnapshotId
            val nestedNulls = fileIdForPath(tableId, "nested_nulls.parquet")
            val nestedZero = fileIdForPath(tableId, "nested_zero.parquet")

            assertThat(c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(reqStructLeaf, "10", "10")))
                .`as`("leaf inside required struct cannot have null_count > 0 -> both files retained")
                .containsExactly(nestedNulls, nestedZero)
            assertThat(c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(optStructLeaf, "10", "10")))
                .`as`("leaf inside nullable struct allows null_count > 0 -> healthy file prunes, zero-bounds retained")
                .containsExactly(nestedZero)
            assertThat(c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(listElementLeaf, "10", "10")))
                .`as`("list element allows Parquet null_count > 0 for empty lists -> healthy prunes, zero retained")
                .containsExactly(nestedZero)
        }

        @Test
        fun boundedKeysetPagingCrossesMultiplePagesAndRejectsDuplicateFileStatsAtBoundary() {
            val tableName = "paged_stats_${tableSeq.incrementAndGet()}"
            val c = catalog!!
            c.createTable("test_schema", tableName, listOf(TableColumnSpec.leaf("v", "int32", true)), null, null)
            val tableId = c.getTable("test_schema", tableName, c.currentSnapshotId)!!.tableId
            val colId = c.getTableColumns(tableId, c.currentSnapshotId).single().columnId

            c.commitInsert(
                tableId,
                listOf(
                    fragment("p1_legacy.parquet", colId, 0L, 2L, "0", "0"),
                    fragment("p1_clean.parquet", colId, 2L, 0L, "100", "200"),
                    fragment("p2_match.parquet", colId, 2L, 0L, "5", "15"),
                    fragment("p2_clean.parquet", colId, 2L, 0L, "300", "400"),
                    fragment("p3_allnull.parquet", colId, 0L, 2L, null, null),
                ),
            )
            val snap = c.currentSnapshotId
            val p1Legacy = fileIdForPath(tableId, "p1_legacy.parquet")
            val p2Match = fileIdForPath(tableId, "p2_match.parquet")
            val p3AllNull = fileIdForPath(tableId, "p3_allnull.parquet")

            val expected = listOf(p1Legacy, p2Match, p3AllNull)
            assertThat(c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(colId, "10", "10"), pageSize = 2))
                .`as`("pageSize = 2 crosses 3 pages and matches default paging")
                .containsExactlyElementsOf(expected)
            assertThat(c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(colId, "10", "10")))
                .containsExactlyElementsOf(expected)

            // Inject a duplicate ducklake_file_column_stats row right at the page boundary (2nd file).
            val boundaryFileId = fileIdForPath(tableId, "p1_clean.parquet")
            openConnection().use { conn ->
                val colstats = DUCKLAKE_FILE_COLUMN_STATS.`as`("colstats")
                CatalogTestSupport.dsl(conn)
                    .insertInto(colstats)
                    .set(colstats.DATA_FILE_ID, boundaryFileId)
                    .set(colstats.TABLE_ID, tableId)
                    .set(colstats.COLUMN_ID, colId)
                    .set(colstats.COLUMN_SIZE_BYTES, 16L)
                    .set(colstats.VALUE_COUNT, 2L)
                    .set(colstats.NULL_COUNT, 0L)
                    .set(colstats.MIN_VALUE, "100")
                    .set(colstats.MAX_VALUE, "200")
                    .execute()
            }
            assertThatThrownBy {
                c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(colId, "10", "10"), pageSize = 2)
            }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
        }

        @Suppress("LongParameterList")
        private fun fragment(
            path: String,
            colId: Long,
            valueCount: Long?,
            nullCount: Long?,
            min: String?,
            max: String?,
            containsNan: Boolean? = null,
        ): DucklakeWriteFragment =
            DucklakeWriteFragment(
                path,
                512L,
                32L,
                2L,
                listOf(DucklakeFileColumnStats(colId, 16L, valueCount, nullCount, min, max, containsNan)),
            )

        private fun fileIdForPath(tableId: Long, path: String): Long {
            val file = DUCKLAKE_DATA_FILE.`as`("file")
            openConnection().use { conn ->
                return CatalogTestSupport.dsl(conn)
                    .select(file.DATA_FILE_ID)
                    .from(file)
                    .where(file.TABLE_ID.eq(tableId))
                    .and(file.PATH.eq(path))
                    .fetchOne(file.DATA_FILE_ID)!!
            }
        }

        @Suppress("LongParameterList")
        private fun overwriteFileStat(
            tableId: Long,
            colId: Long,
            dataFileId: Long,
            valueCount: Long?,
            nullCount: Long?,
            min: String?,
            max: String?,
            containsNan: Boolean? = null,
        ) {
            val colstats = DUCKLAKE_FILE_COLUMN_STATS.`as`("colstats")
            openConnection().use { conn ->
                CatalogTestSupport.dsl(conn)
                    .update(colstats)
                    .set(colstats.VALUE_COUNT, valueCount)
                    .set(colstats.NULL_COUNT, nullCount)
                    .set(colstats.MIN_VALUE, min)
                    .set(colstats.MAX_VALUE, max)
                    .set(colstats.CONTAINS_NAN, containsNan)
                    .where(colstats.TABLE_ID.eq(tableId))
                    .and(colstats.COLUMN_ID.eq(colId))
                    .and(colstats.DATA_FILE_ID.eq(dataFileId))
                    .execute()
            }
        }
    }

    @Test
    fun spec11BoundedActiveFileIdPagingRetainsAllFilesAcrossPages() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native(
                "CALL lake.set_option('data_inlining_row_limit',0); " +
                    "CREATE TABLE lake.t(v INTEGER); " +
                    "INSERT INTO lake.t VALUES (1); " +
                    "INSERT INTO lake.t VALUES (2); " +
                    "INSERT INTO lake.t VALUES (3); " +
                    "INSERT INTO lake.t VALUES (4); " +
                    "INSERT INTO lake.t VALUES (5)",
            )
            f.reader().use { c ->
                c.readSession(Supplier {
                    val snap = c.currentSnapshotId
                    val tableId = c.getTable("main", "t", snap)!!.tableId
                    val colId = c.getTableColumns(tableId, snap).single().columnId
                    val allIds = c.getDataFiles(tableId, snap).map { it.dataFileId }.sorted()
                    assertThat(allIds).hasSize(5)
                    assertThat(
                        c.findDataFileIdsInRange(tableId, snap, ColumnRangePredicate(colId, "999", "999"), pageSize = 2),
                    ).containsExactlyElementsOf(allIds)
                })
            }
        }
    }

    internal data class MixedLegacyScenario(
        val tableId: Long,
        val snapshotId: Long,
        val legacyFileId: Long,
        val cleanFileId: Long,
        val allNullFileId: Long,
        val reqCol: Long,
        val optValCol: Long,
        val optTagCol: Long,
    )

    private companion object {
        fun verifyMixedLegacyPruning(f: LegacyWriteFixture, s: MixedLegacyScenario) {
            // Corrupt legacyFileId with the exact legacy add_files contradiction:
            // value_count = 0, null_count = num_values (2), non-null bogus bounds [0, 0] / ['a', 'a'].
            f.metadata(
                "UPDATE ducklake_file_column_stats " +
                    "SET value_count = 0, null_count = 2, min_value = '0', max_value = '0' " +
                    "WHERE table_id = ${s.tableId} AND data_file_id = ${s.legacyFileId} " +
                    "AND column_id IN (${s.reqCol}, ${s.optValCol})",
            )
            f.metadata(
                "UPDATE ducklake_file_column_stats " +
                    "SET value_count = 0, null_count = 2, min_value = 'a', max_value = 'a' " +
                    "WHERE table_id = ${s.tableId} AND data_file_id = ${s.legacyFileId} " +
                    "AND column_id = ${s.optTagCol}",
            )

            val persistedCountsSql =
                "SELECT data_file_id, column_id, value_count, null_count " +
                    "FROM ducklake_file_column_stats " +
                    "WHERE table_id = ${s.tableId} ORDER BY data_file_id, column_id"
            val countsBefore = f.metadataRows(persistedCountsSql)

            f.reader().use { c ->
                val liveRowsBefore = c.getLiveRowCount(s.tableId, s.snapshotId)
                val aggStatsBefore = c.getColumnStats(s.tableId, s.snapshotId)
                assertThat(liveRowsBefore).isEqualTo(5L)

                // Verify both default paging and multi-page keyset traversal (pageSize = 2 across 3 files).
                for (pageSize in listOf(1024, 2)) {
                    // Mixed nullable column: legacy [10,20] with value_count=0 + bounds [0,0] retained,
                    // clean [100,200] pruned, genuine all-null retained without error.
                    assertThat(
                        c.findDataFileIdsInRange(
                            s.tableId,
                            s.snapshotId,
                            ColumnRangePredicate(s.optValCol, "10", "10"),
                            pageSize,
                        ),
                    )
                        .`as`("nullable WHERE opt_val = 10 retains legacy and all-null, prunes clean [100,200]")
                        .containsExactly(s.legacyFileId, s.allNullFileId)

                    // Required column: legacy retained, clean [100,200] and allNull's req_id [300,300] pruned.
                    assertThat(
                        c.findDataFileIdsInRange(
                            s.tableId,
                            s.snapshotId,
                            ColumnRangePredicate(s.reqCol, "10", "10"),
                            pageSize,
                        ),
                    )
                        .`as`("required WHERE req_id = 10 retains legacy and prunes healthy siblings")
                        .containsExactly(s.legacyFileId)

                    // Non-numeric nullable column: legacy varchar value_count=0 + ['a','a'] retained,
                    // clean ['zeta','zz'] pruned, genuine all-null retained.
                    assertThat(
                        c.findDataFileIdsInRange(
                            s.tableId,
                            s.snapshotId,
                            ColumnRangePredicate(s.optTagCol, "match", "match"),
                            pageSize,
                        ),
                    )
                        .`as`("nullable varchar WHERE opt_tag = 'match' retains legacy and prunes clean")
                        .containsExactly(s.legacyFileId, s.allNullFileId)

                    // Clean file still matches its own range [100, 200].
                    assertThat(
                        c.findDataFileIdsInRange(
                            s.tableId,
                            s.snapshotId,
                            ColumnRangePredicate(s.optValCol, "150", "150"),
                            pageSize,
                        ),
                    )
                        .`as`("clean file matches its own range")
                        .containsExactly(s.legacyFileId, s.cleanFileId, s.allNullFileId)
                }

                // SQL over the Parquet files surviving findDataFileIdsInRange returns the matching row.
                val pathsById = resolveParquetPaths(c, "main", "t", s.snapshotId)
                val survivingOptValPaths = c.findDataFileIdsInRange(
                    s.tableId,
                    s.snapshotId,
                    ColumnRangePredicate(s.optValCol, "10", "10"),
                ).map { pathsById.getValue(it) }
                assertThat(queryParquet(survivingOptValPaths, "SELECT req_id, opt_val, opt_tag", "opt_val = 10"))
                    .containsExactly(listOf("10", "10", "match"))

                val survivingReqPaths = c.findDataFileIdsInRange(
                    s.tableId,
                    s.snapshotId,
                    ColumnRangePredicate(s.reqCol, "10", "10"),
                ).map { pathsById.getValue(it) }
                assertThat(queryParquet(survivingReqPaths, "SELECT req_id, opt_val", "req_id = 10"))
                    .containsExactly(listOf("10", "10"))

                val survivingTagPaths = c.findDataFileIdsInRange(
                    s.tableId,
                    s.snapshotId,
                    ColumnRangePredicate(s.optTagCol, "match", "match"),
                ).map { pathsById.getValue(it) }
                assertThat(queryParquet(survivingTagPaths, "SELECT req_id, opt_tag", "opt_tag = 'match'"))
                    .containsExactly(listOf("10", "match"))

                // Counts remain completely unchanged by range pruning.
                assertThat(c.getLiveRowCount(s.tableId, s.snapshotId)).isEqualTo(liveRowsBefore)
                assertThat(c.getColumnStats(s.tableId, s.snapshotId)).isEqualTo(aggStatsBefore)
            }

            assertThat(f.metadataRows(persistedCountsSql)).isEqualTo(countsBefore)
        }

        fun resolveTableDir(
            catalog: JdbcDucklakeCatalog,
            schemaName: String,
            tableName: String,
            snapshotId: Long,
        ): Path {
            val root = Path.of(requireNotNull(catalog.getDataPath()))
            val schema = requireNotNull(catalog.getSchema(schemaName, snapshotId))
            val table = requireNotNull(catalog.getTable(schemaName, tableName, snapshotId))
            val schemaDir = resolveRelative(root, schema.path, schema.pathIsRelative)
            return resolveRelative(schemaDir, table.path, table.pathIsRelative)
        }

        fun writeParquet(target: Path, query: String) {
            Files.createDirectories(target.parent)
            val escaped = target.toAbsolutePath().toString().replace("'", "''")
            DriverManager.getConnection("jdbc:duckdb:").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("COPY ($query) TO '$escaped' (FORMAT PARQUET)")
                }
            }
        }

        fun resolveParquetPaths(
            catalog: JdbcDucklakeCatalog,
            schemaName: String,
            tableName: String,
            snapshotId: Long,
        ): Map<Long, Path> {
            val table = requireNotNull(catalog.getTable(schemaName, tableName, snapshotId))
            val tableDir = resolveTableDir(catalog, schemaName, tableName, snapshotId)
            return catalog.getDataFiles(table.tableId, snapshotId).associate { file ->
                file.dataFileId to resolveRelative(tableDir, file.path, file.pathIsRelative)
            }
        }

        private fun resolveRelative(base: Path, stored: String?, relative: Boolean?): Path {
            if (stored.isNullOrEmpty()) return base
            return if (relative != false) base.resolve(stored) else Path.of(stored)
        }

        fun queryParquet(paths: List<Path>, selectClause: String, whereClause: String): List<List<String?>> {
            val literals = paths.joinToString(",") { "'${it.toAbsolutePath().toString().replace("'", "''")}'" }
            return DriverManager.getConnection("jdbc:duckdb:").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("$selectClause FROM read_parquet([$literals]) WHERE $whereClause").use { rs ->
                        buildList {
                            while (rs.next()) {
                                add((1..rs.metaData.columnCount).map { rs.getString(it) })
                            }
                        }
                    }
                }
            }
        }
    }
}
