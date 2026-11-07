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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.nio.file.Files
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class TestSpec11DefaultAndMigrationPreview : Spec11PreviewFixture() {
    @Test
    fun absentInitialDefaultsAreProjectedWithoutReplacingStoredNulls() {
        val name = name("defaults")
        server.native(
            "CREATE TABLE lake.$name(i INTEGER); INSERT INTO lake.$name VALUES (1); " +
                "ALTER TABLE lake.$name ADD COLUMN c INTEGER DEFAULT 42; INSERT INTO lake.$name VALUES (2,NULL)"
        )
        read {
            val snapshot = reader.currentSnapshotId
            val table = reader.getTable("main", name, snapshot)!!
            val columns = reader.getTableColumns(table.tableId, snapshot)
            val infos = reader.getInlinedDataInfos(table.tableId, snapshot).sortedBy { it.schemaVersion }
            assertThat(infos).hasSize(2)
            assertThat(reader.readInlinedDataDecoded(table.tableId, infos.first().schemaVersion, snapshot, columns))
                .containsExactly(listOf(1, 42))
            assertThat(reader.readInlinedData(table.tableId, infos.first().schemaVersion, snapshot, columns))
                .containsExactly(listOf(1, 42))
            assertThat(
                    reader
                        .getInlinedChangesBetweenDecoded(
                            table.tableId,
                            infos.first().schemaVersion,
                            0,
                            snapshot,
                            columns.map { it.columnId },
                        )
                        .single()
                        .values
                )
                .containsExactly(1, 42)
            assertThat(reader.readInlinedDataDecoded(table.tableId, infos.last().schemaVersion, snapshot, columns))
                .containsExactly(listOf(2, null)) // A real stored NULL must not become the default.
            assertThatThrownBy {
                    reader.readInlinedDataDecoded(table.tableId, infos.last().schemaVersion, snapshot, emptyList())
                }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("nonempty projection")
        }
        assertThat(server.native("SELECT i,c FROM lake.$name ORDER BY i"))
            .containsExactly(listOf("1", "42"), listOf("2", null))
    }

    @Test
    fun literalNullInitialDefaultIsNotConfusedWithSqlNull() {
        val name = name("literal_default")
        server.native(
            "CREATE TABLE lake.$name(i INTEGER); INSERT INTO lake.$name VALUES (1); " +
                "ALTER TABLE lake.$name ADD COLUMN c VARCHAR DEFAULT 'NULL'; INSERT INTO lake.$name VALUES (2,NULL)"
        )
        read {
            val snapshot = reader.currentSnapshotId
            val table = reader.getTable("main", name, snapshot)!!
            val columns = reader.getTableColumns(table.tableId, snapshot)
            val infos = reader.getInlinedDataInfos(table.tableId, snapshot).sortedBy { it.schemaVersion }
            assertThat(columns.single { it.columnName == "c" }.initialDefault)
                .isEqualTo("NULL") // Plain literal value, not an SQL sentinel.
            assertThat(reader.readInlinedDataDecoded(table.tableId, infos.first().schemaVersion, snapshot, columns))
                .containsExactly(listOf(1, "NULL"))
            assertThat(reader.readInlinedDataDecoded(table.tableId, infos.last().schemaVersion, snapshot, columns))
                .containsExactly(listOf(2, null))
        }
        assertThat(server.native("SELECT i,c FROM lake.$name ORDER BY i"))
            .containsExactly(listOf("1", "NULL"), listOf("2", null))
    }

    @Test
    fun inlineTypeEvolutionUsesTheTargetSnapshotAndPreservesHistoricalTypes() {
        val name = name("evolution")
        server.native("CREATE TABLE lake.$name(i INTEGER); INSERT INTO lake.$name VALUES (1)")
        val inserted = read { reader.currentSnapshotId }
        server.native("ALTER TABLE lake.$name ALTER COLUMN i TYPE BIGINT; INSERT INTO lake.$name VALUES (2)")
        read {
            val snapshot = reader.currentSnapshotId
            val table = reader.getTable("main", name, snapshot)!!
            val columns = reader.getTableColumns(table.tableId, snapshot)
            val infos = reader.getInlinedDataInfos(table.tableId, snapshot).sortedBy { it.schemaVersion }
            assertThat(infos).hasSize(2)
            assertThat(reader.readInlinedDataDecoded(table.tableId, infos.first().schemaVersion, snapshot, columns))
                .containsExactly(listOf(1L))
            assertThat(reader.readInlinedDataDecoded(table.tableId, infos.last().schemaVersion, snapshot, columns))
                .containsExactly(listOf(2L))
            assertThat(
                    reader.readInlinedDataDecoded(
                        table.tableId,
                        infos.first().schemaVersion,
                        inserted,
                        reader.getTableColumns(table.tableId, inserted),
                    )
                )
                .containsExactly(listOf(1))
            assertThat(
                    reader
                        .getInlinedChangesBetweenDecoded(
                            table.tableId,
                            infos.first().schemaVersion,
                            inserted,
                            snapshot,
                            columns.map { it.columnId },
                        )
                        .single()
                        .values
                )
                .containsExactly(1L)
        }
    }

    @Test
    fun unsupportedVariantPayloadsFailExplicitlyWhileCountsRemainReadable() {
        for ((type, literal) in listOf("VARIANT" to "42::VARIANT")) {
            val name = name("unsupported_type")
            server.native("CREATE TABLE lake.$name(v $type); INSERT INTO lake.$name VALUES ($literal)")
            read {
                val snapshot = reader.currentSnapshotId
                val table = reader.getTable("main", name, snapshot)!!
                val columns = reader.getTableColumns(table.tableId, snapshot)
                val info = reader.getInlinedDataInfos(table.tableId, snapshot).single()
                assertThatThrownBy {
                        reader.readInlinedDataDecoded(table.tableId, info.schemaVersion, snapshot, columns)
                    }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("inline type")
                assertThatThrownBy { reader.readInlinedData(table.tableId, info.schemaVersion, snapshot, columns) }
                    .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    .hasMessageContaining("inline type")
                assertThat(reader.countInlinedRows(table.tableId, info.schemaVersion, snapshot)).isEqualTo(1L)
                val identity =
                    reader
                        .getInlinedChangesBetweenDecoded(
                            table.tableId,
                            info.schemaVersion,
                            snapshot,
                            snapshot,
                            emptyList(),
                        )
                        .single()
                assertThat(identity.rowId).isEqualTo(0L)
                assertThat(identity.values).isEmpty()
            }
        }
    }

    @Test
    fun readsANativelyMigrated10CatalogWithOldParquetAndTwoInlineSchemas() {
        PreviewQuackServer("1.1", "1.1-migrated", migrateFrom10 = true).use { migrated ->
            migrated.start()
            migrated.catalog(enableFinal11Reads = true).use { c ->
                c.readSession(
                    Supplier {
                        val snapshot = c.currentSnapshotId
                        assertThat(snapshot).isEqualTo(migrated.seededSnapshotId)
                        assertThat(c.getSpecVersion()).isEqualTo("1.1")
                        val table = c.getTable("main", "migrate_seed", snapshot)!!
                        val columns = c.getTableColumns(table.tableId, snapshot)
                        val file = c.getDataFiles(table.tableId, snapshot).single()
                        assertThat(file.recordCount).isEqualTo(3L)
                        val infos = c.getInlinedDataInfos(table.tableId, snapshot)
                        assertThat(infos).hasSize(2)
                        assertThat(
                                infos
                                    .flatMap {
                                        c.readInlinedDataDecoded(table.tableId, it.schemaVersion, snapshot, columns)
                                    }
                                    .sortedBy { it[0] as Int }
                            )
                            .containsExactly(listOf(100, "old", null), listOf(101, "new", 7))
                        assertThat(
                                infos
                                    .flatMap { c.readInlinedRowIds(table.tableId, it.schemaVersion, snapshot) }
                                    .sorted()
                            )
                            .containsExactly(3L, 4L)
                        assertThat(c.getLiveRowCount(table.tableId, snapshot)).isEqualTo(5L)
                        assertThat(c.getTableColumns(table.tableId, file.beginSnapshot).map { it.columnName })
                            .containsExactly("i", "v")
                        assertThat(migrated.native("SELECT i,x,rowid FROM lake.migrate_seed ORDER BY i"))
                            .containsExactly(
                                listOf("1", null, "0"),
                                listOf("2", null, "1"),
                                listOf("3", null, "2"),
                                listOf("100", null, "3"),
                                listOf("101", "7", "4"),
                            )
                    }
                )
                c.readSession(Supplier { assertThat(c.currentSnapshotId).isEqualTo(migrated.seededSnapshotId) })
            }
        }
    }

    @Test
    fun optingIntoReadsDoesNotPermitSpec11DdlFileRegistrationStatsOrMaintenanceMutations() {
        val before = read { reader.currentSnapshotId }
        val table = read { reader.getTable("main", "scalar_seed", before)!! }
        val schema = read { reader.getSchema("main", before)!! }
        val column = read { reader.getTableColumns(table.tableId, before).single() }
        val directory = Files.createDirectories(server.data.resolve(schema.path).resolve(table.path))
        val output = directory.resolve("must-not-register.parquet")
        server.execute(
            "COPY (SELECT 1000::INTEGER AS i) TO ${PreviewQuackServer.literal(output.toString())} " +
                "(FORMAT PARQUET,FIELD_IDS {i:${column.columnId}})"
        )
        val fragment = DucklakeWriteFragment(output.fileName.toString(), Files.size(output), 0, 1, emptyList())
        assertThatThrownBy { reader.createSchema("must_not_create") }
            .isInstanceOf(DucklakeUnsupportedCatalogVersionException::class.java)
        assertThatThrownBy { reader.commitInsert(table.tableId, listOf(fragment)) }
            .isInstanceOf(DucklakeUnsupportedCatalogVersionException::class.java)
        assertThatThrownBy { reader.analyzeTable(table.tableId) }
            .isInstanceOf(DucklakeUnsupportedCatalogVersionException::class.java)
        assertThatThrownBy { reader.expireSnapshots(setOf(1L)) }
            .isInstanceOf(DucklakeUnsupportedCatalogVersionException::class.java)
        read {
            assertThat(reader.currentSnapshotId).isEqualTo(before)
            assertThat(reader.getSchema("must_not_create", before)).isNull()
            assertThat(reader.getDataFiles(table.tableId, before)).isEmpty()
            assertThat(reader.getSpecVersion()).isEqualTo("1.1")
            assertThat(reader.listScheduledFileBatch(Instant.parse("1900-01-01T00:00:00Z"), 1)).isEmpty()
        }
        assertThat(Files.exists(output)).isTrue()
        assertThat(server.native("SELECT i FROM lake.scalar_seed ORDER BY i"))
            .containsExactly(listOf("11"), listOf("22"))
    }

}
