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
import org.duckdb.DuckDBStruct
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.function.Supplier

@Isolated("Changes the default JVM time zone while reading timestamp fixtures")
internal class TestDecodedInlineIntegrity {
    @Test
    fun legacyPostgresRejectsDuplicateMapKeys() = checkDuplicatePostgresKeys("1.0")

    @Test
    fun final11PostgresRejectsDuplicateMapKeys() = checkDuplicatePostgresKeys("1.1")

    @Test
    fun legacyPostgresRejectsEquivalentCompositeMapKeysAndKeepsOrderedKeys() {
        Spec11PostgresFixture(formatVersion = "1.0").use { f ->
            f.native(
                "CREATE TABLE lake.maps(a MAP(FLOAT[], INTEGER), s MAP(STRUCT(a FLOAT[]), INTEGER), " +
                    "m MAP(MAP(INTEGER, DOUBLE[]), INTEGER)); " +
                    "INSERT INTO lake.maps VALUES (map([[1.0]::FLOAT[]], [1]), map([{a: [1.0]::FLOAT[]}], [1]), " +
                    "map([map([1,2], [[3.0], [4.0]])], [1]))",
            )
            val (table, version) = f.inline("maps")
            val physical = InlinedDataTables.tableName(table, version)
            f.reader(enableFinal11Reads = false).use { catalog ->
                val snapshot = catalog.currentSnapshotId
                val columns = catalog.getTableColumns(table, snapshot)
                for ((name, corrupt) in listOf(
                    "a" to "{[-0.0]=1,[0.0]=2}",
                    "s" to "{{'a': [NaN, -0.0]}=1,{'a': [-NaN, 0.0]}=2}",
                    "m" to "{{1=[-0.0,NaN],2=[4.0]}=1,{1=[0.0,-NaN],2=[4.0]}=2}",
                )) {
                    val column = columns.single { it.columnName == name }
                    setMapCell(f, physical, name, corrupt)
                    assertThatThrownBy { catalog.readInlinedDataDecoded(table, version, snapshot, listOf(column)) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("duplicate normalized MAP key")
                    assertThatThrownBy {
                        catalog.getInlinedChangesBetweenDecoded(table, version, 0, snapshot, listOf(column.columnId))
                    }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("duplicate normalized MAP key")
                    assertThat(f.rows("SELECT $name FROM $physical").single().single()).isEqualTo(corrupt)
                }
                setMapCell(f, physical, "m", "{{1=[3.0],2=[4.0]}=1,{2=[4.0],1=[3.0]}=2}")
                val column = columns.single { it.columnName == "m" }
                val cell = catalog.readInlinedDataDecoded(table, version, snapshot, listOf(column)).single().single()
                assertOrderedMapKeys(cell)
                catalog.readSession(Supplier {
                    val page = catalog.getInlinedChangesBetweenDecodedPage(
                        table, version, 0, snapshot, listOf(column.columnId), null, 1,
                    )
                    assertOrderedMapKeys(page.single().values.single())
                })
            }
        }
    }

    @Test
    fun localOrderDistinctMapKeysSurviveJdbcInBothEras() =
        checkNativeOrderDistinctMapKeys(Spec11ReadRoute.LOCAL_DUCKDB)

    @Test
    fun quackOrderDistinctMapKeysSurviveJdbcInBothEras() =
        checkNativeOrderDistinctMapKeys(Spec11ReadRoute.JAVA_QUACK)

    private fun checkNativeOrderDistinctMapKeys(route: Spec11ReadRoute) {
        for (format in listOf("1.0", "1.1")) {
            val final11 = format == "1.1"
            Spec11DuckDbBackendFixture(route, formatVersion = format).use { f ->
                f.native(
                    "CREATE TABLE lake.maps(m MAP(MAP(INTEGER, DOUBLE[]), INTEGER)); " +
                        "INSERT INTO lake.maps VALUES " +
                        "(map([map([1,2], [[3.0],[4.0]]), map([2,1], [[4.0],[3.0]])], [1,2]))",
                )
                val (table, version) = f.inlineInfo("maps")
                f.reader(enableFinal11Reads = final11).use { catalog ->
                    read(catalog, final11) {
                        val snapshot = catalog.currentSnapshotId
                        val columns = catalog.getTableColumns(table, snapshot)
                        val cell = catalog.readInlinedDataDecoded(table, version, snapshot, columns).single().single()
                        assertOrderedMapKeys(cell)
                        val change = catalog.getInlinedChangesBetweenDecoded(
                            table, version, 0, snapshot, columns.map { it.columnId },
                        ).single()
                        assertOrderedMapKeys(change.values.single())
                        if (!final11) {
                            catalog.readSession(Supplier {
                                val page = catalog.getInlinedChangesBetweenDecodedPage(
                                    table, version, 0, snapshot, columns.map { it.columnId }, null, 1,
                                )
                                assertOrderedMapKeys(page.single().values.single())
                            })
                        }
                    }
                }
            }
        }
    }

    private fun assertOrderedMapKeys(cell: Any?) {
        val map = cell as Map<*, *>
        val forward = linkedMapOf(1 to listOf(3.0), 2 to listOf(4.0))
        val reverse = linkedMapOf(2 to listOf(4.0), 1 to listOf(3.0))
        assertThat(map.entries.map { (key, value) -> (key as Map<*, *>).keys.toList() to value })
            .containsExactly(listOf(1, 2) to 1, listOf(2, 1) to 2)
        assertThat(map[forward]).isEqualTo(1)
        assertThat(map[reverse]).isEqualTo(2)
    }

    private fun checkDuplicatePostgresKeys(format: String) {
        val final11 = format == "1.1"
        Spec11PostgresFixture(formatVersion = format).use { f ->
            f.native(
                "CREATE TABLE lake.maps(f MAP(FLOAT, INTEGER), d MAP(DECIMAL(6,2), INTEGER), " +
                    "i MAP(INTEGER, INTEGER), b MAP(BLOB, INTEGER)); " +
                    "INSERT INTO lake.maps VALUES (map(['nan'::FLOAT, -0.0::FLOAT], [1,2]), " +
                    "map([1.25, 2.25], [1,2]), map([1, 2], [1,2]), map([from_hex('41'), from_hex('42')], [1,2]))",
            )
            val (table, version) = f.inline("maps")
            val physical = InlinedDataTables.tableName(table, version)
            val corruptCells = listOf(
                "f" to "{NaN=1,-NaN=2}",
                "f" to "{-0.0=1,0.0=2}",
                "d" to "{1.0=1,1.00=2}",
                "i" to "{1=1,+1=2}",
                "b" to "{A=1,\\x41=2}",
            )
            f.reader(enableFinal11Reads = final11).use { catalog ->
                val valid = read(catalog, final11) {
                    val snapshot = catalog.currentSnapshotId
                    val columns = catalog.getTableColumns(table, snapshot)
                    catalog.readInlinedDataDecoded(table, version, snapshot, columns).single().also { row ->
                        assertThat(row.map { (it as Map<*, *>).size }).containsExactly(2, 2, 2, 2)
                    }
                }
                for ((name, corrupt) in corruptCells) {
                    val cell = "SELECT $name FROM $physical"
                    val original = f.rows(cell).single().single()!!
                    setMapCell(f, physical, name, corrupt)
                    read(catalog, final11) {
                        val snapshot = catalog.currentSnapshotId
                        val columns = catalog.getTableColumns(table, snapshot)
                        val ids = columns.map { it.columnId }
                        assertThatThrownBy { catalog.readInlinedDataDecoded(table, version, snapshot, columns) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("MAP key")
                        assertThatThrownBy { catalog.getInlinedChangesBetweenDecoded(table, version, 0, snapshot, ids) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("MAP key")
                        assertThat(catalog.readInlinedRowIds(table, version, snapshot)).containsExactly(0L)
                    }
                    assertThat(f.rows(cell).single().single()).isEqualTo(corrupt)
                    setMapCell(f, physical, name, original)
                }
                read(catalog, final11) {
                    val snapshot = catalog.currentSnapshotId
                    val columns = catalog.getTableColumns(table, snapshot)
                    val row = catalog.getInlinedChangesBetweenDecoded(
                        table, version, 0, snapshot, columns.map { it.columnId },
                    ).single().values
                    assertThat(row.take(3)).isEqualTo(valid.take(3))
                    assertThat((row[3] as Map<*, *>).keys.map { (it as ByteArray).single().toInt() })
                        .containsExactly(0x41, 0x42)
                }
            }
        }
    }

    private fun setMapCell(f: Spec11PostgresFixture, table: String, column: String, text: String) {
        f.metadataConnection().use { conn ->
            conn.prepareStatement("UPDATE $table SET $column = ?").use { statement ->
                statement.setString(1, text)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
        }
    }

    @Test
    fun localDuckDbTimestampsKeepNativeCalendarInBothEras() =
        checkNativeTimestamps(Spec11ReadRoute.LOCAL_DUCKDB, listOf("1.0", "1.1"))

    @Test
    fun javaQuackTimestampsKeepNativeCalendarInBothEras() =
        checkNativeTimestamps(Spec11ReadRoute.JAVA_QUACK, listOf("1.0", "1.1"))

    @Test
    fun wrappedNativeQuackTimestampsKeepLegacyCalendar() =
        checkNativeTimestamps(Spec11ReadRoute.NATIVE_QUACK, listOf("1.0"))

    @Test
    fun missingZonedDefaultsStayNullInBothEras() {
        for (format in listOf("1.0", "1.1")) {
            val final11 = format == "1.1"
            Spec11DuckDbBackendFixture(Spec11ReadRoute.LOCAL_DUCKDB, formatVersion = format).use { f ->
                f.native(
                    "CREATE TABLE lake.temporal(id INTEGER); INSERT INTO lake.temporal VALUES (1); " +
                        "ALTER TABLE lake.temporal ADD COLUMN z TIMESTAMPTZ; " +
                        "ALTER TABLE lake.temporal ADD COLUMN nested STRUCT(z TIMESTAMPTZ)",
                )
                val (table, version) = f.inlineInfo("temporal")
                f.reader(enableFinal11Reads = final11).use { catalog ->
                    read(catalog, final11) {
                        val snapshot = catalog.currentSnapshotId
                        val columns = catalog.getTableColumns(table, snapshot)
                        assertThat(catalog.readInlinedDataDecoded(table, version, snapshot, columns).single())
                            .containsExactly(1, null, null)
                    }
                }
            }
        }
    }

    @Test
    fun legacyNativeTimestampProjectionPreservesVariantSiblingsAndNullContainers() = withLosAngeles {
        Spec11DuckDbBackendFixture(Spec11ReadRoute.LOCAL_DUCKDB, formatVersion = "1.0").use { f ->
            f.native(
                "CREATE TABLE lake.temporal(n STRUCT(payload VARIANT, m MAP(TIMESTAMP, TIMESTAMP[]))); " +
                    "INSERT INTO lake.temporal VALUES ({payload: {'a': 1}::VARIANT, " +
                    "m: map([TIMESTAMP '1582-10-10 22:23:24.987654'], [[TIMESTAMP '0002-01-03 (BC) 12:34:56.654321']])}), " +
                    "(NULL)",
            )
            val (table, version) = f.inlineInfo("temporal")
            f.reader(enableFinal11Reads = false).use { catalog ->
                val snapshot = catalog.currentSnapshotId
                val columns = catalog.getTableColumns(table, snapshot)
                val live = catalog.readInlinedDataDecoded(table, version, snapshot, columns)
                assertThat(live).hasSize(2)
                val value = live.first().single() as Map<*, *>
                assertThat((value["payload"] as DuckDBStruct).map).containsEntry("a", 1)
                assertThat(value["m"]).isEqualTo(mapOf(TIMESTAMPS[2].second to listOf(TIMESTAMPS[1].second)))
                assertThat(live.last()).containsExactly(null)
            }
        }
    }

    @Test
    fun postgresTextTimestampsKeepNativeCalendarInBothEras() = withLosAngeles {
        for (format in listOf("1.0", "1.1")) {
            val final11 = format == "1.1"
            Spec11PostgresFixture(formatVersion = format).use { f ->
                f.native(timestampRows(final11))
                val (table, version) = f.inline("temporal")
                f.reader(enableFinal11Reads = final11).use { catalog ->
                    checkTimestamps(catalog, table, version, final11, rawScalarClass = String::class.java)
                }
            }
        }
    }

    private fun checkNativeTimestamps(route: Spec11ReadRoute, formats: List<String>) = withLosAngeles {
        for (format in formats) {
            val final11 = format == "1.1"
            Spec11DuckDbBackendFixture(route, formatVersion = format).use { f ->
                f.native(timestampRows(final11))
                val info = f.inlineInfo("temporal")
                f.reader(enableFinal11Reads = final11).use { catalog ->
                    if (route == Spec11ReadRoute.LOCAL_DUCKDB) setBuddhistCalendar(catalog)
                    val rawClass = when {
                        final11 -> String::class.java
                        route == Spec11ReadRoute.JAVA_QUACK -> LocalDateTime::class.java
                        else -> Timestamp::class.java
                    }
                    checkTimestamps(
                        catalog, info.tableId, info.schemaVersion, final11, rawClass,
                        buddhistCalendar = route == Spec11ReadRoute.LOCAL_DUCKDB,
                    )
                }
            }
        }
    }

    private fun setBuddhistCalendar(catalog: JdbcDucklakeCatalog) {
        catalog.hikariDataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("SET Calendar='buddhist'")
                statement.execute("SET TimeZone='America/Los_Angeles'")
                statement.executeQuery("SELECT TIMESTAMPTZ '1582-10-10 22:23:24.987654+00'::VARCHAR").use { rows ->
                    check(rows.next())
                    assertThat(rows.getString(1)).startsWith("1582-09-30 ")
                }
            }
        }
    }

    private fun checkTimestamps(
        catalog: JdbcDucklakeCatalog, table: Long, version: Long, final11: Boolean, rawScalarClass: Class<*>,
        buddhistCalendar: Boolean = false,
    ) = read(catalog, final11) {
        val snapshot = catalog.currentSnapshotId
        val columns = catalog.getTableColumns(table, snapshot)
        val ids = columns.map { it.columnId }
        val expected = TIMESTAMPS.map { (_, parsed) ->
            val zoned = parsed.atOffset(ZoneOffset.UTC)
            val row = listOf(parsed, mapOf("v" to listOf(parsed, null), "s" to LABEL, "z" to listOf(zoned, null)), zoned)
            if (final11) row + NANOS else row
        }
        assertThat(catalog.readInlinedDataDecoded(table, version, snapshot, columns)).isEqualTo(expected)
        assertThat(catalog.getInlinedChangesBetweenDecoded(table, version, 0, snapshot, ids).map { it.values })
            .isEqualTo(expected)
        if (final11) {
            assertThat(catalog.readInlinedDataDecodedPage(table, version, snapshot, ids, null, 8).map { it.values })
                .isEqualTo(expected)
            assertThat(
                catalog.getInlinedChangesBetweenDecodedPage(table, version, 0, snapshot, ids, null, 8).map { it.values },
            ).isEqualTo(expected)
        }
        val rawLive = catalog.readInlinedData(table, version, snapshot, columns)
        val rawChanges = catalog.getInlinedChangesBetween(table, version, 0, snapshot, ids).map { it.values }
        for (raw in listOf(rawLive, rawChanges)) {
            assertThat(raw.first()[0]).isInstanceOf(rawScalarClass)
            if (rawScalarClass != String::class.java) {
                assertThat(raw.first()[1]).isNotInstanceOf(String::class.java)
            }
            if (final11 && buddhistCalendar) {
                assertThat(raw.last()[2] as String).startsWith("1582-09-30 ")
            }
        }
    }

    private fun timestampRows(final11: Boolean): String {
        val nanoColumn = if (final11) ", ns TIMESTAMPTZ_NS" else ""
        val nanoValue = if (final11) ", TIMESTAMPTZ_NS '1969-12-31 23:59:59.999999999+00'" else ""
        return "CREATE TABLE lake.temporal(t TIMESTAMP, n STRUCT(v TIMESTAMP[], s VARCHAR, z TIMESTAMPTZ[]), " +
            "z TIMESTAMPTZ$nanoColumn); " +
            "INSERT INTO lake.temporal VALUES " +
            TIMESTAMPS.joinToString { (text, _) ->
                "(TIMESTAMP '$text', {v: [TIMESTAMP '$text', NULL], s: '$LABEL', z: [TIMESTAMPTZ '$text+00', NULL]}, " +
                    "TIMESTAMPTZ '$text+00'$nanoValue)"
            }
    }

    private fun <T> read(catalog: JdbcDucklakeCatalog, final11: Boolean, action: () -> T): T =
        if (final11) catalog.readSession(Supplier { action() }) else action()

    private fun withLosAngeles(action: () -> Unit) {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            action()
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    private companion object {
        const val LABEL = "NULL record\u00a0"
        val NANOS: OffsetDateTime = OffsetDateTime.parse("1969-12-31T23:59:59.999999999Z")
        val TIMESTAMPS = listOf(
            "2024-03-10 02:30:01.123456" to LocalDateTime.of(2024, 3, 10, 2, 30, 1, 123456000),
            "0002-01-03 (BC) 12:34:56.654321" to LocalDateTime.of(-1, 1, 3, 12, 34, 56, 654321000),
            "1582-10-10 22:23:24.987654" to LocalDateTime.of(1582, 10, 10, 22, 23, 24, 987654000),
        )
    }
}
