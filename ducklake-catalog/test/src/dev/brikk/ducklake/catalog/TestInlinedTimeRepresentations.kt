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
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.sql.Time
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.ZoneOffset
import java.util.function.Supplier

internal class TestInlinedTimeRepresentations {

    @Test
    fun legacyProjectionsPreserveRawMappingAndProjectDecodedTemporalValuesByDialect() {
        fun column(id: Long, name: String, type: String, parent: Long? = null) =
            DucklakeColumn(id, 0, null, 1, id, name, type, true, parent)

        val allColumns = listOf(
            column(1, "t", "time"),
            column(2, "t_upper", " TIME "),
            column(3, "tns", "time_ns"),
            column(4, "ttz", "timetz"),
            column(5, "ttz_mixed", " TimeTz "),
            column(6, "ts", "timestamp"),
            column(7, "tss", "timestamp_s"),
            column(8, "tsms", "timestamp_ms"),
            column(9, "tsus", "timestamp_us"),
            column(10, "tsns", "timestamp_ns"),
            column(11, "tstz", "timestamptz"),
            column(12, "tstzns", "timestamptz_ns"),
            column(13, "d", "date"),
            column(14, "iv", "interval"),
            column(15, "s", "varchar"),
            column(16, "st", "struct"),
            column(17, "t", "time", parent = 16),
            column(18, "z", "timetz", parent = 16),
            column(19, "lt", "list"),
            column(20, "element", "time", parent = 19),
            column(21, "mt", "map"),
            column(22, "key", "int32", parent = 21),
            column(23, "value", "time", parent = 21),
        )
        val rootIds = listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L, 14L, 15L, 16L, 19L, 21L)

        for (dialect in listOf(SQLDialect.POSTGRES, SQLDialect.DUCKDB, SQLDialect.MYSQL)) {
            val dsl = DSL.using(dialect)
            val reads = JdbcDucklakeReadContext(
                dialect = dialect,
                metadata = DirectMetadataQuery(),
                pooledDsl = dsl,
                formatAdmission = DucklakeFormatAdmission("jdbc:test", null, false),
                spec11ReadRoute = null,
                snapshotVisible = { true },
            )
            val projections = InlinedReadProjections(reads, JdbcDucklakeColumnReads(reads))
            val expectedCastType = if (dialect == SQLDialect.MYSQL) "char" else "varchar"

            val raw = projections.projection(allColumns, rootIds, decode = false, readProjections = emptyMap())
            assertThat(raw.types).`as`("legacy raw projection skips decoding on $dialect").containsOnlyNulls()
            val rawSql = raw.fields.map { dsl.render(dsl.select(it)).lowercase() }
            for (index in 0..4) {
                assertThat(rawSql[index])
                    .`as`("raw top-level time column $index on $dialect")
                    .contains("cast(")
                    .contains(" as $expectedCastType)")
            }
            for (index in 5 until rawSql.size) {
                assertThat(rawSql[index])
                    .`as`("raw non-time/timestamp/interval/nested column $index on $dialect")
                    .doesNotContain("cast(")
            }

            val decoded = projections.projection(allColumns, rootIds, decode = true, readProjections = emptyMap())
            val decodedSql = decoded.fields.map { dsl.render(dsl.select(it)).lowercase() }
            for (index in 0..4) {
                assertThat(decodedSql[index])
                    .`as`("decoded top-level time column $index on $dialect")
                    .contains("cast(")
                    .contains(" as $expectedCastType)")
            }
            for (index in listOf(12, 14, 15, 16, 17)) {
                assertThat(decodedSql[index])
                    .`as`("decoded non-temporal column $index on $dialect")
                    .doesNotContain("cast(")
            }
            val intervalSql = decodedSql[13]
            if (dialect == SQLDialect.DUCKDB) {
                for (index in 5..9) {
                    assertThat(decodedSql[index])
                        .`as`("decoded local timestamp column $index on $dialect")
                        .contains("cast(", " as varchar)")
                }
                assertThat(decodedSql[10]).contains("make_timestamp(epoch_us(", "'+00'")
                assertThat(decodedSql[11]).contains("make_timestamp_ns(epoch_ns(", "'+00'")
                assertThat(intervalSql).doesNotContain("cast(")
            } else {
                for (index in 5..11) {
                    assertThat(decodedSql[index])
                        .`as`("decoded timestamp column $index on $dialect")
                        .doesNotContain("cast(")
                }
                assertThat(intervalSql).contains("cast(").contains(" as $expectedCastType)")
            }
        }
    }

    @Nested inner class LegacyLocal : LegacyContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) }, false)
    @Nested inner class LegacyNativeQuack : LegacyContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) }, false)
    @Nested inner class LegacyJavaQuack : LegacyContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) }, false)
    @Nested inner class LegacyPostgres : LegacyContract({ LegacyWriteFixture.Postgres() }, true)

    abstract class LegacyContract(
        private val fixture: () -> LegacyWriteFixture,
        private val isPostgres: Boolean,
    ) {
        @Test
        fun legacyTopLevelTimeAndTimetzUseLosslessTextWhilePreservingTimestampNestedAndRawContracts(): Unit =
            fixture().use { f ->
                f.native(
                    "CREATE TABLE lake.t(" +
                        "id INTEGER, t TIME, ttz TIMETZ, ts TIMESTAMP, tstz TIMESTAMPTZ, " +
                        "st STRUCT(t TIME, ts TIMESTAMP), lt TIME[], s VARCHAR, iv INTERVAL); " +
                        "INSERT INTO lake.t VALUES " +
                        "(1, TIME '00:00:01.123456', TIMETZ '00:00:01.123456+02', " +
                        "TIMESTAMP '2024-02-29 00:00:01.123456', TIMESTAMPTZ '2024-02-29 00:00:01.123456+02', " +
                        "{'t': TIME '00:00:01.123456', 'ts': TIMESTAMP '2024-02-29 00:00:01.123456'}, " +
                        "[TIME '00:00:01.123456', TIME '00:00:00', NULL], 'alpha', INTERVAL '1 day 00:00:01.123456'), " +
                        "(2, TIME '00:00:00', TIMETZ '00:00:00+00', " +
                        "TIMESTAMP '1970-01-01 00:00:00', TIMESTAMPTZ '1970-01-01 00:00:00+00', " +
                        "{'t': TIME '00:00:00', 'ts': TIMESTAMP '1970-01-01 00:00:00'}, " +
                        "[], 'zero', INTERVAL '0 seconds'), " +
                        "(3, TIME '00:00:00.000001', TIMETZ '01:02:03.123456+05:30:15', " +
                        "TIMESTAMP '2026-06-15 12:34:56.654321', TIMESTAMPTZ '2026-06-15 12:34:56.654321-04', " +
                        "{'t': TIME '23:59:59.999999', 'ts': TIMESTAMP '2026-06-15 12:34:56.654321'}, " +
                        "[TIME '23:59:59.999999'], 'sub', INTERVAL '2 hours'), " +
                        "(4, TIME '23:59:59.999999', TIMETZ '23:59:59.999999-04', " +
                        "TIMESTAMP '2024-01-01 23:59:59.999999', TIMESTAMPTZ '2024-01-01 23:59:59.999999+00', " +
                        "NULL, NULL, 'max', INTERVAL '30 microseconds'), " +
                        "(5, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)"
                )
                f.native("ALTER TABLE lake.t ADD COLUMN added_time TIME DEFAULT TIME '00:00:01.123456'")

                f.reader().use { c ->
                    val snapshot = c.currentSnapshotId
                    val table = c.getTable("main", "t", snapshot)!!
                    val columns = c.getTableColumns(table.tableId, snapshot)
                    val allColumns = c.getAllColumnsWithParentage(table.tableId, snapshot)
                    val info = c.getInlinedDataInfos(table.tableId, snapshot).minBy { it.schemaVersion }

                    val rawRows = c.readInlinedData(table.tableId, info.schemaVersion, snapshot, columns)
                    val decodedRows = c.readInlinedDataDecoded(table.tableId, info.schemaVersion, snapshot, columns)
                    assertThat(rawRows).hasSize(5)
                    assertThat(decodedRows).hasSize(5)

                    val expectedTimeText = listOf("00:00:01.123456", "00:00:00", "00:00:00.000001", "23:59:59.999999", null)
                    val expectedTimeTzText = listOf(
                        "00:00:01.123456+02",
                        "00:00:00+00",
                        "01:02:03.123456+05:30:15",
                        "23:59:59.999999-04",
                        null,
                    )
                    val expectedTimeDecoded = listOf(
                        LocalTime.of(0, 0, 1, 123_456_000),
                        LocalTime.MIDNIGHT,
                        LocalTime.of(0, 0, 0, 1_000),
                        LocalTime.of(23, 59, 59, 999_999_000),
                        null,
                    )
                    val expectedTimeTzDecoded = listOf(
                        OffsetTime.of(0, 0, 1, 123_456_000, ZoneOffset.ofHours(2)),
                        OffsetTime.of(0, 0, 0, 0, ZoneOffset.UTC),
                        OffsetTime.of(1, 2, 3, 123_456_000, ZoneOffset.ofHoursMinutesSeconds(5, 30, 15)),
                        OffsetTime.of(23, 59, 59, 999_999_000, ZoneOffset.ofHours(-4)),
                        null,
                    )

                    assertThat(rawRows.map { it[1] }).containsExactlyElementsOf(expectedTimeText)
                    assertThat(rawRows.map { it[2] }).containsExactlyElementsOf(expectedTimeTzText)
                    assertThat(rawRows.map { it[9] }).containsOnly("00:00:01.123456")
                    assertThat(rawRows.map { it[1] }.filterNotNull()).allSatisfy {
                        assertThat(it).isInstanceOf(String::class.java).isNotInstanceOf(Time::class.java)
                    }
                    assertThat(rawRows.map { it[2] }.filterNotNull()).allSatisfy {
                        assertThat(it).isInstanceOf(String::class.java).isNotInstanceOf(Time::class.java)
                    }

                    assertThat(decodedRows.map { it[1] }).containsExactlyElementsOf(expectedTimeDecoded)
                    assertThat(decodedRows.map { it[2] }).containsExactlyElementsOf(expectedTimeTzDecoded)
                    assertThat(decodedRows.map { it[9] }).containsOnly(LocalTime.of(0, 0, 1, 123_456_000))
                    assertThat(decodedRows[0][3]).isEqualTo(LocalDateTime.of(2024, 2, 29, 0, 0, 1, 123_456_000))
                    assertThat(decodedRows[0][4])
                        .isEqualTo(OffsetDateTime.of(2024, 2, 28, 22, 0, 1, 123_456_000, ZoneOffset.UTC))

                    // Raw contract compatibility: TIMESTAMP distinction, nested mapping, BYTEA/interval preservation.
                    if (isPostgres) {
                        assertThat(rawRows[0][3]).isInstanceOf(String::class.java)
                        assertThat(rawRows[0][5]).isInstanceOf(String::class.java)
                        assertThat(rawRows[0][6]).isInstanceOf(String::class.java)
                        assertThat(rawRows[0][7]).isInstanceOf(ByteArray::class.java)
                        assertThat(rawRows[0][8]).isNotInstanceOf(String::class.java)
                    } else {
                        assertThat(rawRows[0][3])
                            .`as`("TIMESTAMP stays native (not cast to text) on DuckDB/Quack legacy reads")
                            .isNotInstanceOf(String::class.java)
                        assertThat(rawRows[0][4])
                            .`as`("TIMESTAMPTZ stays native (not cast to text) on DuckDB/Quack legacy reads")
                            .isNotInstanceOf(String::class.java)
                        assertThat(rawRows[0][5])
                            .`as`("nested STRUCT(TIME, TIMESTAMP) keeps native legacy mapping")
                            .isNotInstanceOf(String::class.java)
                        assertThat(rawRows[0][6])
                            .`as`("nested TIME[] keeps native legacy mapping")
                            .isNotInstanceOf(String::class.java)
                        assertThat(rawRows[0][7]).isEqualTo("alpha")
                        assertThat(decodedRows[0][8]).isEqualTo(DucklakeInterval(0, 1, 1_123_456L))
                    }
                    assertThat(decodedRows[0][5])
                        .isEqualTo(
                            linkedMapOf(
                                "t" to LocalTime.of(0, 0, 1, 123_456_000),
                                "ts" to LocalDateTime.of(2024, 2, 29, 0, 0, 1, 123_456_000),
                            )
                        )
                    assertThat(decodedRows[0][6])
                        .isEqualTo(listOf(LocalTime.of(0, 0, 1, 123_456_000), LocalTime.MIDNIGHT, null))

                    // Raw top-level TIME / TIMETZ decode back to identical canonical values via InlinedValues.
                    for (rowIndex in rawRows.indices) {
                        for (colIndex in listOf(1, 2, 9)) {
                            val node = InlinedValues.typeTree(
                                allColumns.single { it.columnId == columns[colIndex].columnId },
                                allColumns,
                            )
                            assertThat(InlinedValues.decode(rawRows[rowIndex][colIndex], node))
                                .isEqualTo(decodedRows[rowIndex][colIndex])
                        }
                    }

                    // Raw and decoded CDC also preserve lossless TIME / TIMETZ text and values.
                    val baseCols = columns.take(9)
                    val rawChanges = c.getInlinedChangesBetween(
                        table.tableId, info.schemaVersion, 0, snapshot, baseCols.map { it.columnId },
                    )
                    val decodedChanges = c.getInlinedChangesBetweenDecoded(
                        table.tableId, info.schemaVersion, 0, snapshot, baseCols.map { it.columnId },
                    )
                    assertThat(rawChanges.map { it.values[1] }).containsExactlyElementsOf(expectedTimeText)
                    assertThat(rawChanges.map { it.values[2] }).containsExactlyElementsOf(expectedTimeTzText)
                    assertThat(decodedChanges.map { it.values[1] }).containsExactlyElementsOf(expectedTimeDecoded)
                    assertThat(decodedChanges.map { it.values[2] }).containsExactlyElementsOf(expectedTimeTzDecoded)
                }
            }
    }

    @Test
    fun legacyMySqlTopLevelTimeAndTimetzUseLosslessTextForBothTextAndNativeTimeColumns() {
        LegacyWriteFixture.MySql().use { f ->
            f.seed()
            f.reader().use { c ->
                c.createTable(
                    "main",
                    "t",
                    listOf(
                        TableColumnSpec.leaf("id", "int32", true),
                        TableColumnSpec.leaf("t", "time", true),
                        TableColumnSpec.leaf("t_native", "time", true),
                        TableColumnSpec.leaf("ttz", "timetz", true),
                        TableColumnSpec.leaf("ts", "timestamp", true),
                    ),
                    null,
                    null,
                )
                val snapshot = c.currentSnapshotId
                val table = c.getTable("main", "t", snapshot)!!
                val version = c.getSnapshot(snapshot)!!.schemaVersion
                val name = InlinedDataTables.tableName(table.tableId, version)
                f.metadata(
                    "CREATE TABLE `$name`(" +
                        "row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT, " +
                        "id INT, t TEXT, t_native TIME(6), ttz TEXT, ts DATETIME(6))"
                )
                f.metadata(
                    "INSERT INTO `$name` VALUES " +
                        "(0, $snapshot, NULL, 1, '00:00:01.123456', '00:00:01.123456', '00:00:01.123456+02', '2024-02-29 00:00:01.123456'), " +
                        "(1, $snapshot, NULL, 2, '00:00:00', '00:00:00.000000', '00:00:00+00', '1970-01-01 00:00:00.000000'), " +
                        "(2, $snapshot, NULL, 3, '00:00:00.000001', '00:00:00.000001', '01:02:03.123456+05:30:15', '2026-06-15 12:34:56.654321'), " +
                        "(3, $snapshot, NULL, 4, '23:59:59.999999', '23:59:59.999999', '23:59:59.999999-04', '2024-01-01 23:59:59.999999'), " +
                        "(4, $snapshot, NULL, 5, NULL, NULL, NULL, NULL)"
                )
                f.metadata("INSERT INTO ducklake_inlined_data_tables VALUES(${table.tableId}, '$name', $version)")

                val columns = c.getTableColumns(table.tableId, snapshot)
                val rawRows = c.readInlinedData(table.tableId, version, snapshot, columns)
                val decodedRows = c.readInlinedDataDecoded(table.tableId, version, snapshot, columns)
                assertThat(rawRows.map { it[1] })
                    .containsExactly("00:00:01.123456", "00:00:00", "00:00:00.000001", "23:59:59.999999", null)
                assertThat(rawRows.map { it[2] })
                    .containsExactly("00:00:01.123456", "00:00:00.000000", "00:00:00.000001", "23:59:59.999999", null)
                assertThat(rawRows.map { it[3] })
                    .containsExactly(
                        "00:00:01.123456+02",
                        "00:00:00+00",
                        "01:02:03.123456+05:30:15",
                        "23:59:59.999999-04",
                        null,
                    )
                assertThat(rawRows[0][4])
                    .`as`("MySQL legacy DATETIME(6) TIMESTAMP is not cast to text")
                    .isNotInstanceOf(String::class.java)

                val expectedTime = listOf(
                    LocalTime.of(0, 0, 1, 123_456_000),
                    LocalTime.MIDNIGHT,
                    LocalTime.of(0, 0, 0, 1_000),
                    LocalTime.of(23, 59, 59, 999_999_000),
                    null,
                )
                val expectedTimeTz = listOf(
                    OffsetTime.of(0, 0, 1, 123_456_000, ZoneOffset.ofHours(2)),
                    OffsetTime.of(0, 0, 0, 0, ZoneOffset.UTC),
                    OffsetTime.of(1, 2, 3, 123_456_000, ZoneOffset.ofHoursMinutesSeconds(5, 30, 15)),
                    OffsetTime.of(23, 59, 59, 999_999_000, ZoneOffset.ofHours(-4)),
                    null,
                )
                assertThat(decodedRows.map { it[1] }).containsExactlyElementsOf(expectedTime)
                assertThat(decodedRows.map { it[2] }).containsExactlyElementsOf(expectedTime)
                assertThat(decodedRows.map { it[3] }).containsExactlyElementsOf(expectedTimeTz)
                assertThat(decodedRows[0][4]).isEqualTo(LocalDateTime.of(2024, 2, 29, 0, 0, 1, 123_456_000))

                val rawChanges = c.getInlinedChangesBetween(
                    table.tableId, version, 0, snapshot, columns.map { it.columnId },
                )
                assertThat(rawChanges.map { it.values[2] })
                    .containsExactly("00:00:01.123456", "00:00:00.000000", "00:00:00.000001", "23:59:59.999999", null)
            }
        }
    }

    @Test
    fun optInReaderOnLegacy10CatalogsAlsoUsesLosslessTimeTextWithoutChangingNestedOrTimestamp() {
        Spec11PostgresFixture(formatVersion = "1.0").use { pg ->
            pg.native(
                "CREATE TABLE lake.t(id INTEGER, t TIME, ttz TIMETZ, ts TIMESTAMP); " +
                    "INSERT INTO lake.t VALUES " +
                    "(1, TIME '00:00:01.123456', TIMETZ '00:00:01.123456+02', TIMESTAMP '2024-02-29 00:00:01.123456'), " +
                    "(2, TIME '00:00:00', TIMETZ '00:00:00+00', TIMESTAMP '1970-01-01 00:00:00'), " +
                    "(3, NULL, NULL, NULL)"
            )
            pg.reader(enableFinal11Reads = true).use { c ->
                c.readSession(
                    Supplier {
                        val snapshot = c.currentSnapshotId
                        val table = c.getTable("main", "t", snapshot)!!
                        val columns = c.getTableColumns(table.tableId, snapshot)
                        val info = c.getInlinedDataInfos(table.tableId, snapshot).single()
                        val raw = c.readInlinedData(table.tableId, info.schemaVersion, snapshot, columns)
                        val decoded = c.readInlinedDataDecoded(table.tableId, info.schemaVersion, snapshot, columns)
                        assertThat(raw.map { it[1] }).containsExactly("00:00:01.123456", "00:00:00", null)
                        assertThat(raw.map { it[2] }).containsExactly("00:00:01.123456+02", "00:00:00+00", null)
                        assertThat(decoded.map { it[1] })
                            .containsExactly(LocalTime.of(0, 0, 1, 123_456_000), LocalTime.MIDNIGHT, null)
                        assertThat(decoded.map { it[2] })
                            .containsExactly(
                                OffsetTime.of(0, 0, 1, 123_456_000, ZoneOffset.ofHours(2)),
                                OffsetTime.of(0, 0, 0, 0, ZoneOffset.UTC),
                                null,
                            )
                    }
                )
            }
        }

        Spec11DuckDbBackendFixture(Spec11ReadRoute.LOCAL_DUCKDB, formatVersion = "1.0").use { duck ->
            duck.native(
                "CREATE TABLE lake.t(id INTEGER, t TIME, ttz TIMETZ, ts TIMESTAMP, st STRUCT(t TIME)); " +
                    "INSERT INTO lake.t VALUES " +
                    "(1, TIME '00:00:01.123456', TIMETZ '00:00:01.123456+02', TIMESTAMP '2024-02-29 00:00:01.123456', {'t': TIME '00:00:01.123456'}), " +
                    "(2, TIME '00:00:00', TIMETZ '00:00:00+00', TIMESTAMP '1970-01-01 00:00:00', {'t': TIME '00:00:00'})"
            )
            duck.reader(enableFinal11Reads = true).use { c ->
                c.readSession(
                    Supplier {
                        val snapshot = c.currentSnapshotId
                        val table = c.getTable("main", "t", snapshot)!!
                        val columns = c.getTableColumns(table.tableId, snapshot)
                        val info = c.getInlinedDataInfos(table.tableId, snapshot).single()
                        val raw = c.readInlinedData(table.tableId, info.schemaVersion, snapshot, columns)
                        val decoded = c.readInlinedDataDecoded(table.tableId, info.schemaVersion, snapshot, columns)
                        assertThat(raw.map { it[1] }).containsExactly("00:00:01.123456", "00:00:00")
                        assertThat(raw.map { it[2] }).containsExactly("00:00:01.123456+02", "00:00:00+00")
                        assertThat(raw[0][3]).isNotInstanceOf(String::class.java)
                        assertThat(raw[0][4]).isNotInstanceOf(String::class.java)
                        assertThat(decoded.map { it[1] })
                            .containsExactly(LocalTime.of(0, 0, 1, 123_456_000), LocalTime.MIDNIGHT)
                    }
                )
            }
        }
    }

    @Nested inner class Spec11Local : Spec11Contract({ ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class Spec11JavaQuack : Spec11Contract({ ReadAcceptanceFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Spec11Postgres : Spec11Contract({ ReadAcceptanceFixture.Postgres() })
    @Nested inner class Spec11MySql : Spec11Contract({ ReadAcceptanceFixture.MySql() })

    abstract class Spec11Contract(private val fixture: () -> ReadAcceptanceFixture) {
        @Test
        fun spec11TopLevelTimeTimeNsAndTimetzPreserveLosslessTextAndCanonicalDecodedValues(): Unit =
            fixture().use { f ->
                f.native(
                    "CREATE TABLE lake.t(id INTEGER, t TIME, tns TIME_NS, ttz TIMETZ); " +
                        "INSERT INTO lake.t VALUES " +
                        "(1, TIME '00:00:01.123456', TIME_NS '00:00:01.123456789', TIMETZ '00:00:01.123456+02'), " +
                        "(2, TIME '00:00:00', TIME_NS '00:00:00', TIMETZ '00:00:00+00'), " +
                        "(3, TIME '00:00:00.000001', TIME_NS '00:00:00.000000001', TIMETZ '01:02:03.123456+05:30:15'), " +
                        "(4, TIME '23:59:59.999999', TIME_NS '23:59:59.999999999', TIMETZ '23:59:59.999999-04'), " +
                        "(5, NULL, NULL, NULL)"
                )
                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val snapshot = c.currentSnapshotId
                            val table = c.getTable("main", "t", snapshot)!!
                            val columns = c.getTableColumns(table.tableId, snapshot)
                            val info = c.getInlinedDataInfos(table.tableId, snapshot).single()

                            val raw = c.readInlinedData(table.tableId, info.schemaVersion, snapshot, columns)
                            val decoded = c.readInlinedDataDecoded(table.tableId, info.schemaVersion, snapshot, columns)
                            val rawCdc = c.getInlinedChangesBetween(
                                table.tableId, info.schemaVersion, 0, snapshot, columns.map { it.columnId },
                            )
                            val decodedCdc = c.getInlinedChangesBetweenDecoded(
                                table.tableId, info.schemaVersion, 0, snapshot, columns.map { it.columnId },
                            )

                            val expectedTimeText =
                                listOf("00:00:01.123456", "00:00:00", "00:00:00.000001", "23:59:59.999999", null)
                            val expectedTimeNsText =
                                listOf("00:00:01.123456789", "00:00:00", "00:00:00.000000001", "23:59:59.999999999", null)
                            val expectedTimeTzText = listOf(
                                "00:00:01.123456+02",
                                "00:00:00+00",
                                "01:02:03.123456+05:30:15",
                                "23:59:59.999999-04",
                                null,
                            )
                            val expectedTime = listOf(
                                LocalTime.of(0, 0, 1, 123_456_000),
                                LocalTime.MIDNIGHT,
                                LocalTime.of(0, 0, 0, 1_000),
                                LocalTime.of(23, 59, 59, 999_999_000),
                                null,
                            )
                            val expectedTimeNs = listOf(
                                LocalTime.of(0, 0, 1, 123_456_789),
                                LocalTime.MIDNIGHT,
                                LocalTime.of(0, 0, 0, 1),
                                LocalTime.MAX,
                                null,
                            )
                            val expectedTimeTz = listOf(
                                OffsetTime.of(0, 0, 1, 123_456_000, ZoneOffset.ofHours(2)),
                                OffsetTime.of(0, 0, 0, 0, ZoneOffset.UTC),
                                OffsetTime.of(1, 2, 3, 123_456_000, ZoneOffset.ofHoursMinutesSeconds(5, 30, 15)),
                                OffsetTime.of(23, 59, 59, 999_999_000, ZoneOffset.ofHours(-4)),
                                null,
                            )

                            assertThat(raw.map { it[1] }).containsExactlyElementsOf(expectedTimeText)
                            assertThat(raw.map { it[2] }).containsExactlyElementsOf(expectedTimeNsText)
                            assertThat(raw.map { it[3] }).containsExactlyElementsOf(expectedTimeTzText)
                            assertThat(rawCdc.map { it.values[1] }).containsExactlyElementsOf(expectedTimeText)
                            assertThat(rawCdc.map { it.values[2] }).containsExactlyElementsOf(expectedTimeNsText)
                            assertThat(rawCdc.map { it.values[3] }).containsExactlyElementsOf(expectedTimeTzText)

                            assertThat(decoded.map { it[1] }).containsExactlyElementsOf(expectedTime)
                            assertThat(decoded.map { it[2] }).containsExactlyElementsOf(expectedTimeNs)
                            assertThat(decoded.map { it[3] }).containsExactlyElementsOf(expectedTimeTz)
                            assertThat(decodedCdc.map { it.values[1] }).containsExactlyElementsOf(expectedTime)
                            assertThat(decodedCdc.map { it.values[2] }).containsExactlyElementsOf(expectedTimeNs)
                            assertThat(decodedCdc.map { it.values[3] }).containsExactlyElementsOf(expectedTimeTz)
                        }
                    )
                }
            }
    }
}
