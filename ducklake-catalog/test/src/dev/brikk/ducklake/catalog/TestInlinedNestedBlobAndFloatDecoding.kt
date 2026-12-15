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
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.function.Supplier

/**
 * Backend regressions for decoded inline reads (`readInlinedDataDecoded`,
 * `getInlinedChangesBetweenDecoded`, and flush-relevant full-history decoded scans) covering:
 * - Valid and malformed nested BLOB escapes (`\xNN`, `\x0`, `\x`, `\x0G`, `\x+1`, `\X41`, `\\`, `'`, `5C7830`)
 *   inside STRUCT / LIST / MAP on PostgreSQL, local DuckDB, and MySQL.
 * - Signed NaN (`-nan`, `+nan`) and single-precision binary32 rounding (`1.000000059604644775390625000001`
 *   -> `0x3f800001`) on FLOAT/REAL and DOUBLE text-backed nested values.
 */
internal class TestInlinedNestedBlobAndFloatDecoding {

    @Test
    fun postgresLegacyAndSpec11DecodeNestedBlobsAndFloatsAndFailLoudOnMalformedEscapes() {
        verifyPostgresBackend(formatVersion = "1.0", enableFinal11Reads = false)
        verifyPostgresBackend(formatVersion = "1.1", enableFinal11Reads = true)
    }

    private fun verifyPostgresBackend(formatVersion: String, enableFinal11Reads: Boolean) {
        Spec11PostgresFixture(formatVersion = formatVersion).use { f ->
            f.native(
                "CREATE TABLE lake.t(" +
                    "id INTEGER, " +
                    "sb STRUCT(b BLOB), " +
                    "lb BLOB[], " +
                    "mb MAP(BLOB, BLOB), " +
                    "sf STRUCT(a FLOAT, d DOUBLE), " +
                    "lf FLOAT[]); " +
                    "INSERT INTO lake.t VALUES " +
                    "(1, {'b': from_hex('5C7830')}, " +
                    "[from_hex('5C7830'), from_hex('005CFF27'), NULL], " +
                    "MAP([from_hex('5C7830'), from_hex('00FF')], [from_hex('5C5C'), from_hex('27')]), " +
                    "{'a': '-nan'::FLOAT, 'd': '-nan'::DOUBLE}, " +
                    "['-nan'::FLOAT, '1.000000059604644775390625000001'::FLOAT, 'inf'::FLOAT, '-inf'::FLOAT]); " +
                    "DELETE FROM lake.t WHERE id = 1; " +
                    "INSERT INTO lake.t VALUES " +
                    "(2, {'b': from_hex('005CFF27')}, " +
                    "[from_hex('5C'), from_hex('5C27')], " +
                    "MAP([from_hex('5C')], [from_hex('5C783431')]), " +
                    "{'a': '1.000000059604644775390625000001'::FLOAT, 'd': '1.000000059604644775390625000001'::DOUBLE}, " +
                    "['-nan'::FLOAT, '+nan'::FLOAT])",
            )
            val (tableId, schemaVersion) = f.inline("t")
            val physicalTable = InlinedDataTables.tableName(tableId, schemaVersion)

            // 1. Valid native DuckDB payloads (including literal bytes 5C7830, quotes, backslashes, -nan, and
            //    binary32 exact rounding) decode identically across ordinary read, CDC, and flush-history scan.
            f.reader(enableFinal11Reads = enableFinal11Reads).use { catalog ->
                fun checkValid() {
                    val snapshot = catalog.currentSnapshotId
                    val columns = catalog.getTableColumns(tableId, snapshot)
                    val ids = columns.map { it.columnId }

                    val live = catalog.readInlinedDataDecoded(tableId, schemaVersion, snapshot, columns)
                    assertThat(live).hasSize(1)
                    assertLiveRow2(live.single())

                    // Flush-relevant full-history scan (0..snapshot) includes both the deleted row 1 and live row 2.
                    val history = catalog.getInlinedChangesBetweenDecoded(tableId, schemaVersion, 0, snapshot, ids)
                    assertThat(history).hasSize(2)
                    assertDeletedRow1(history.single { (it.values[0] as Int) == 1 }.values)
                    assertLiveRow2(history.single { (it.values[0] as Int) == 2 }.values)
                }
                if (enableFinal11Reads) catalog.readSession(Supplier { checkValid() }) else checkValid()
            }

            // 2. Direct binary32 rounding check when stored text carries the full decimal literal inside STRUCT.
            f.metadata(
                "UPDATE $physicalTable SET " +
                    "sf = '{''a'': 1.000000059604644775390625000001, ''d'': 1.000000059604644775390625000001}', " +
                    "lf = '[-nan, 1.000000059604644775390625000001]' " +
                    "WHERE id = 2",
            )
            f.reader(enableFinal11Reads = enableFinal11Reads).use { catalog ->
                fun checkExactRounding() {
                    val snapshot = catalog.currentSnapshotId
                    val columns = catalog.getTableColumns(tableId, snapshot)
                    val ids = columns.map { it.columnId }

                    val live = catalog.readInlinedDataDecoded(tableId, schemaVersion, snapshot, columns).single()
                    assertExactFloatRow(live)

                    val history = catalog.getInlinedChangesBetweenDecoded(tableId, schemaVersion, 0, snapshot, ids)
                    assertExactFloatRow(history.single { (it.values[0] as Int) == 2 }.values)
                }
                if (enableFinal11Reads) catalog.readSession(Supplier { checkExactRounding() }) else checkExactRounding()
            }

            // 3. Corrupted truncated/invalid BLOB escapes inside STRUCT, LIST, and MAP (key & value) must fail loud
            //    with DucklakeCatalogCorruptionException on ordinary reads, CDC, and flush-relevant history scans.
            //    Includes both double-escaped ('\\x0') and single-backslash ('\x0', '\x', '\a', '\X41') quoted forms.
            val corruptUpdates = listOf(
                "sb = '{''b'': ''\\x0''}'",
                "sb = '{''b'': ''\\x''}'",
                "sb = '{''b'': ''\\x0G''}'",
                "sb = '{''b'': ''\\x+1''}'",
                "sb = '{''b'': ''\\X41''}'",
                "sb = '{''b'': ''\\a''}'",
                "sb = '{''b'': ''\\\\x0''}'",
                "sb = '{''b'': ''\\\\x''}'",
                "sb = '{''b'': ''\\\\x0G''}'",
                "sb = '{''b'': ''\\\\x+1''}'",
                "sb = '{''b'': ''\\\\X41''}'",
                "sb = '{''b'': ''\\\\''}'",
                "sb = '{''b'': \\x0}'",
                "lb = '[''\\x0'']'",
                "lb = '[''\\\\x0'']'",
                "mb = '{''\\x0''=''\\\\x01''}'",
                "mb = '{''\\\\x01''=''\\x0''}'",
                "mb = '{''\\\\x0''=''\\\\x01''}'",
                "mb = '{''\\\\x01''=''\\\\x0''}'",
            )
            val savedRow2 = f.rows("SELECT sb, lb, mb FROM $physicalTable WHERE id = 2").single()
            for (assignment in corruptUpdates) {
                f.metadata("UPDATE $physicalTable SET $assignment WHERE id = 2")
                f.reader(enableFinal11Reads = enableFinal11Reads).use { catalog ->
                    fun checkFailure() {
                        val snapshot = catalog.currentSnapshotId
                        val columns = catalog.getTableColumns(tableId, snapshot)
                        val ids = columns.map { it.columnId }
                        assertThatThrownBy {
                            catalog.readInlinedDataDecoded(tableId, schemaVersion, snapshot, columns)
                        }
                            .`as`("PG ($formatVersion) readInlinedDataDecoded $assignment")
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        assertThatThrownBy {
                            catalog.getInlinedChangesBetweenDecoded(tableId, schemaVersion, 0, snapshot, ids)
                        }
                            .`as`("PG ($formatVersion) getInlinedChangesBetweenDecoded $assignment")
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                    }
                    if (enableFinal11Reads) catalog.readSession(Supplier { checkFailure() }) else checkFailure()
                }
                // Restore valid row 2 before testing the next column mutation.
                f.metadataConnection().use { conn ->
                    conn.prepareStatement("UPDATE $physicalTable SET sb = ?, lb = ?, mb = ? WHERE id = 2").use { st ->
                        st.setString(1, savedRow2[0])
                        st.setString(2, savedRow2[1])
                        st.setString(3, savedRow2[2])
                        st.executeUpdate()
                    }
                }
            }

            // 4. Corrupt deleted row 1 (invisible to live read, visible to flush-relevant 0..snapshot CDC scan)
            //    must still fail loud on getInlinedChangesBetweenDecoded so flush cannot persist malformed bytes.
            for (corruptDeleted in listOf("'{''b'': ''\\x0''}'", "'{''b'': ''\\\\x0''}'")) {
                f.metadata("UPDATE $physicalTable SET sb = $corruptDeleted WHERE id = 1")
                f.reader(enableFinal11Reads = enableFinal11Reads).use { catalog ->
                    fun checkDeletedRowFailure() {
                        val snapshot = catalog.currentSnapshotId
                        val columns = catalog.getTableColumns(tableId, snapshot)
                        val ids = columns.map { it.columnId }
                        // Live read only touches row 2 (still valid).
                        assertThat(catalog.readInlinedDataDecoded(tableId, schemaVersion, snapshot, columns)).hasSize(1)
                        // Flush-relevant history read includes deleted row 1 and fails loud.
                        assertThatThrownBy {
                            catalog.getInlinedChangesBetweenDecoded(tableId, schemaVersion, 0, snapshot, ids)
                        }
                            .`as`("PG ($formatVersion) deleted-row CDC $corruptDeleted")
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                    }
                    if (enableFinal11Reads) {
                        catalog.readSession(Supplier { checkDeletedRowFailure() })
                    } else {
                        checkDeletedRowFailure()
                    }
                }
            }
        }
    }

    @Test
    fun localDuckDbDecodesNestedBlobsAndFloatsAcrossOrdinaryAndFlushHistoryPaths() {
        Spec11DuckDbBackendFixture(Spec11ReadRoute.LOCAL_DUCKDB, formatVersion = "1.0").use { f ->
            f.native(
                "CREATE TABLE lake.t(" +
                    "id INTEGER, " +
                    "sb STRUCT(b BLOB), " +
                    "lb BLOB[], " +
                    "mb MAP(BLOB, BLOB), " +
                    "sf STRUCT(a FLOAT, d DOUBLE), " +
                    "lf FLOAT[]); " +
                    "INSERT INTO lake.t VALUES " +
                    "(1, {'b': from_hex('5C7830')}, " +
                    "[from_hex('5C7830'), from_hex('005CFF27'), NULL], " +
                    "MAP([from_hex('5C7830'), from_hex('00FF')], [from_hex('5C5C'), from_hex('27')]), " +
                    "{'a': '-nan'::FLOAT, 'd': '-nan'::DOUBLE}, " +
                    "['-nan'::FLOAT, '1.000000059604644775390625000001'::FLOAT, 'inf'::FLOAT, '-inf'::FLOAT]); " +
                    "DELETE FROM lake.t WHERE id = 1; " +
                    "INSERT INTO lake.t VALUES " +
                    "(2, {'b': from_hex('005CFF27')}, " +
                    "[from_hex('5C'), from_hex('5C27')], " +
                    "MAP([from_hex('5C')], [from_hex('5C783431')]), " +
                    "{'a': '1.000000059604644775390625000001'::FLOAT, 'd': '1.000000059604644775390625000001'::DOUBLE}, " +
                    "['-nan'::FLOAT, '+nan'::FLOAT])",
            )
            val info = f.inlineInfo("t")
            f.reader(enableFinal11Reads = false).use { catalog ->
                val snapshot = catalog.currentSnapshotId
                val columns = catalog.getTableColumns(info.tableId, snapshot)
                val ids = columns.map { it.columnId }

                val live = catalog.readInlinedDataDecoded(info.tableId, info.schemaVersion, snapshot, columns)
                assertThat(live).hasSize(1)
                assertLiveRow2(live.single())

                val history =
                    catalog.getInlinedChangesBetweenDecoded(info.tableId, info.schemaVersion, 0, snapshot, ids)
                assertThat(history).hasSize(2)
                assertDeletedRow1(history.single { (it.values[0] as Int) == 1 }.values)
                assertLiveRow2(history.single { (it.values[0] as Int) == 2 }.values)
            }
        }
    }

    @Test
    fun mySqlLegacyTextBackedNestedBlobsAndFloatsValidateExactSyntaxAndRounding() {
        TestingDucklakeMySqlCatalogServer().use { server ->
            val dataDir = java.nio.file.Files.createTempDirectory(
                java.nio.file.Path.of(System.getProperty("ducklake.testing.tmpdir", "/tmp/opencode")),
                "catalog-mysql-nested-blob-",
            )
            try {
                runMySqlNestedBlobAndFloatScenario(server, dataDir)
            } finally {
                java.nio.file.Files.walk(dataDir).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) }
                }
            }
        }
    }

    private fun runMySqlNestedBlobAndFloatScenario(
        server: TestingDucklakeMySqlCatalogServer,
        dataDir: java.nio.file.Path,
    ) {
        NativeDucklake(server.getDuckDbAttachUri(), dataDir.toAbsolutePath(), version = "1.0")
            .withConnection { }
        val config = DucklakeCatalogConfig().apply {
            catalogDatabaseUrl = server.getJdbcUrl()
            catalogDatabaseUser = server.getUser()
            catalogDatabasePassword = server.getPassword()
            dataPath = dataDir.toAbsolutePath().toString()
            maxCatalogConnections = 2
        }
        JdbcDucklakeCatalog(config).use { catalog ->
            val cols = listOf(
                TableColumnSpec.leaf("id", "int32", false),
                TableColumnSpec("sb", "struct", true, listOf(TableColumnSpec.leaf("b", "blob", true))),
                TableColumnSpec("lb", "list", true, listOf(TableColumnSpec.leaf("element", "blob", true))),
                TableColumnSpec(
                    "mb",
                    "map",
                    true,
                    listOf(
                        TableColumnSpec.leaf("key", "blob", false),
                        TableColumnSpec.leaf("value", "blob", true),
                    ),
                ),
                TableColumnSpec(
                    "sf",
                    "struct",
                    true,
                    listOf(
                        TableColumnSpec.leaf("a", "float32", true),
                        TableColumnSpec.leaf("d", "float64", true),
                    ),
                ),
                TableColumnSpec("lf", "list", true, listOf(TableColumnSpec.leaf("element", "float32", true))),
            )
            catalog.createTable("main", "nested_t", cols, null, null)
            val snapshot = catalog.currentSnapshotId
            val table = catalog.getTable("main", "nested_t", snapshot)!!
            val tableCols = catalog.getTableColumns(table.tableId, snapshot)
            val ids = tableCols.map { it.columnId }
            val schemaVersion = 1L
            val physical = InlinedDataTables.tableName(table.tableId, schemaVersion)

            seedMySqlNestedInlineTable(server, table.tableId, schemaVersion, snapshot, physical)

            // Valid payloads decode cleanly on both readInlinedDataDecoded and getInlinedChangesBetweenDecoded.
            val live = catalog.readInlinedDataDecoded(table.tableId, schemaVersion, snapshot, tableCols).single()
            assertThat((live[1] as Map<*, *>)["b"] as ByteArray).containsExactly(0x5c, 0x78, 0x30)
            val listVal = live[2] as List<*>
            assertThat(listVal[0] as ByteArray).containsExactly(0x5c, 0x78, 0x30)
            assertThat(listVal[1] as ByteArray).containsExactly(0x00, 0x5c, 0xff.toByte(), 0x27)
            assertThat(listVal[2] as ByteArray).containsExactly(0x61, 0x27, 0x62)
            assertExactFloatRow(live)

            val changes = catalog.getInlinedChangesBetweenDecoded(
                table.tableId, schemaVersion, 0, snapshot, ids,
            ).single()
            assertThat((changes.values[1] as Map<*, *>)["b"] as ByteArray).containsExactly(0x5c, 0x78, 0x30)
            assertExactFloatRow(changes.values)

            // These distinct text keys decode to identical BLOBs under DuckDB equality.
            val corruptMap = "{A=1,\\x41=2}"
            val savedMap = catalog.readInlinedData(table.tableId, schemaVersion, snapshot, tableCols).single()[3]
                as String
            fun updateMap(text: String) {
                DriverManager.getConnection(server.getJdbcUrl(), server.getUser(), server.getPassword()).use { conn ->
                    conn.prepareStatement("UPDATE `$physical` SET mb = ? WHERE id = 2").use { ps ->
                        ps.setString(1, text)
                        assertThat(ps.executeUpdate()).isEqualTo(1)
                    }
                }
            }
            updateMap(corruptMap)
            assertThatThrownBy {
                catalog.readInlinedDataDecoded(table.tableId, schemaVersion, snapshot, tableCols)
            }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("duplicate normalized MAP key")
            assertThatThrownBy {
                catalog.getInlinedChangesBetweenDecoded(table.tableId, schemaVersion, 0, snapshot, ids)
            }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("duplicate normalized MAP key")
            assertThat(catalog.readInlinedData(table.tableId, schemaVersion, snapshot, tableCols).single()[3])
                .isEqualTo(corruptMap)
            updateMap(savedMap)

            // Both single-backslash {'b': '\x0'} and double-backslash {'b': '\\x0'} fail loud on MySQL too.
            for (badStruct in listOf("{'b': '\\x0'}", "{'b': '\\\\x0'}", "{'b': '\\a'}")) {
                DriverManager.getConnection(server.getJdbcUrl(), server.getUser(), server.getPassword()).use { conn ->
                    conn.prepareStatement("UPDATE `$physical` SET sb = ? WHERE id = 2").use { ps ->
                        ps.setString(1, badStruct)
                        ps.executeUpdate()
                    }
                }
                assertThatThrownBy {
                    catalog.readInlinedDataDecoded(table.tableId, schemaVersion, snapshot, tableCols)
                }
                    .`as`("MySQL readInlinedDataDecoded $badStruct")
                    .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                assertThatThrownBy {
                    catalog.getInlinedChangesBetweenDecoded(table.tableId, schemaVersion, 0, snapshot, ids)
                }
                    .`as`("MySQL getInlinedChangesBetweenDecoded $badStruct")
                    .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            }
        }
    }

    private fun seedMySqlNestedInlineTable(
        server: TestingDucklakeMySqlCatalogServer,
        tableId: Long,
        schemaVersion: Long,
        snapshot: Long,
        physical: String,
    ) {
        DriverManager.getConnection(server.getJdbcUrl(), server.getUser(), server.getPassword()).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "CREATE TABLE `$physical` (" +
                        "row_id BIGINT, begin_snapshot BIGINT, end_snapshot BIGINT, " +
                        "id INT, sb TEXT, lb TEXT, mb TEXT, sf TEXT, lf TEXT)",
                )
                st.execute(
                    "INSERT INTO ducklake_inlined_data_tables (table_id, table_name, schema_version) " +
                        "VALUES ($tableId, '$physical', $schemaVersion)",
                )
            }
            conn.prepareStatement(
                "INSERT INTO `$physical` " +
                    "(row_id, begin_snapshot, end_snapshot, id, sb, lb, mb, sf, lf) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { ps ->
                ps.setLong(1, 0L)
                ps.setLong(2, snapshot)
                ps.setNull(3, java.sql.Types.BIGINT)
                ps.setInt(4, 2)
                ps.setString(5, "{'b': '\\\\x5Cx0'}")
                ps.setString(6, "['\\\\x5Cx0', '\\\\x00\\\\x5C\\\\xFF\\\\x27', 'a\\'b']")
                ps.setString(7, "{'\\\\x5Cx0'='\\\\x5C\\\\x5C', '\\\\x00\\\\xFF'='a\\'b'}")
                ps.setString(
                    8,
                    "{'a': 1.000000059604644775390625000001, 'd': 1.000000059604644775390625000001}",
                )
                ps.setString(9, "[-nan, 1.000000059604644775390625000001]")
                ps.executeUpdate()
            }
        }
    }

    private fun assertDeletedRow1(row: List<Any?>) {
        assertThat(row[0]).isEqualTo(1)
        assertThat((row[1] as Map<*, *>)["b"] as ByteArray).containsExactly(0x5c, 0x78, 0x30)
        val lb = row[2] as List<*>
        assertThat(lb).hasSize(3)
        assertThat(lb[0] as ByteArray).containsExactly(0x5c, 0x78, 0x30)
        assertThat(lb[1] as ByteArray).containsExactly(0x00, 0x5c, 0xff.toByte(), 0x27)
        assertThat(lb[2]).isNull()
        val mb = row[3] as Map<*, *>
        assertThat(mb.entries.map { (k, v) -> (k as ByteArray).toList() to (v as ByteArray).toList() })
            .containsExactly(
                listOf(0x5c.toByte(), 0x78.toByte(), 0x30.toByte()) to listOf(0x5c.toByte(), 0x5c.toByte()),
                listOf(0x00.toByte(), 0xff.toByte()) to listOf(0x27.toByte()),
            )
        val sf = row[4] as Map<*, *>
        assertThat((sf["a"] as Float).isNaN()).isTrue()
        assertThat((sf["d"] as Double).isNaN()).isTrue()
        val lf = row[5] as List<*>
        assertThat((lf[0] as Float).isNaN()).isTrue()
        assertThat(java.lang.Float.floatToRawIntBits(lf[1] as Float)).isEqualTo(0x3f800001)
        assertThat(lf[2]).isEqualTo(Float.POSITIVE_INFINITY)
        assertThat(lf[3]).isEqualTo(Float.NEGATIVE_INFINITY)
    }

    private fun assertLiveRow2(row: List<Any?>) {
        assertThat(row[0]).isEqualTo(2)
        assertThat((row[1] as Map<*, *>)["b"] as ByteArray).containsExactly(0x00, 0x5c, 0xff.toByte(), 0x27)
        val lb = row[2] as List<*>
        assertThat(lb).hasSize(2)
        assertThat(lb[0] as ByteArray).containsExactly(0x5c)
        assertThat(lb[1] as ByteArray).containsExactly(0x5c, 0x27)
        val mb = row[3] as Map<*, *>
        assertThat(mb.entries.map { (k, v) -> (k as ByteArray).toList() to (v as ByteArray).toList() })
            .containsExactly(
                listOf(0x5c.toByte()) to listOf(0x5c.toByte(), 0x78.toByte(), 0x34.toByte(), 0x31.toByte()),
            )
        val sf = row[4] as Map<*, *>
        assertThat(java.lang.Float.floatToRawIntBits(sf["a"] as Float)).isEqualTo(0x3f800001)
        assertThat(java.lang.Double.doubleToRawLongBits(sf["d"] as Double))
            .isEqualTo(java.lang.Double.doubleToRawLongBits("1.000000059604644775390625000001".toDouble()))
        val lf = row[5] as List<*>
        assertThat((lf[0] as Float).isNaN()).isTrue()
        assertThat((lf[1] as Float).isNaN()).isTrue()
    }

    private fun assertExactFloatRow(row: List<Any?>) {
        val sf = row[4] as Map<*, *>
        assertThat(java.lang.Float.floatToRawIntBits(sf["a"] as Float)).isEqualTo(0x3f800001)
        assertThat(java.lang.Double.doubleToRawLongBits(sf["d"] as Double))
            .isEqualTo(java.lang.Double.doubleToRawLongBits("1.000000059604644775390625000001".toDouble()))
        val lf = row[5] as List<*>
        assertThat((lf[0] as Float).isNaN()).isTrue()
        assertThat(java.lang.Float.floatToRawIntBits(lf[1] as Float)).isEqualTo(0x3f800001)
    }
}
