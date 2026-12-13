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
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.ExecuteContext
import org.jooq.ExecuteListener
import org.jooq.impl.DefaultExecuteListenerProvider
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

/**
 * Verifies SQL-bounded by-ID name-mapping APIs across legacy 1.0 and opt-in final-1.1 routes:
 * - [DucklakeCatalog.getNameMapsByIds]
 * - [DucklakeCatalog.getNameMaps] (existing API, SQL-bounded with cumulative row/text budgets)
 * - [DucklakeCatalog.getPartitionNameMaps] (existing API, SQL-bounded with cumulative row/text budgets)
 * - [JdbcDucklakeCatalog.getColumnMappingsByIdsPage] / [DucklakePlanningMetadata.getColumnMappingsByIdsPage]
 * - [JdbcDucklakeCatalog.getNameMappingsByIdsPage] / [DucklakePlanningMetadata.getNameMappingsByIdsPage]
 */
internal class TestNameMapMetadataByIds {
    @Nested
    inner class LegacyLocal : LegacyNativeContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })

    @Nested
    inner class LegacyNativeQuack : LegacyNativeContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })

    @Nested
    inner class LegacyJavaQuack : LegacyNativeContract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })

    @Nested
    inner class LegacyPostgres : LegacyNativeContract({ LegacyWriteFixture.Postgres() })

    @Nested
    inner class LegacyMySql : LegacyContract({ LegacyWriteFixture.MySql() })

    @Nested
    inner class Spec11Local : Spec11NativeContract({ ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })

    @Nested
    inner class Spec11JavaQuack : Spec11NativeContract({ ReadAcceptanceFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })

    @Nested
    inner class Spec11Postgres : Spec11NativeContract({ ReadAcceptanceFixture.Postgres() })

    @Nested
    inner class Spec11MySql : Spec11Contract({ ReadAcceptanceFixture.MySql() })

    abstract class LegacyContract(protected val fixture: () -> LegacyWriteFixture) {
        @Test
        fun presenceEmptyPartitionOnlyRetiredFilesDuplicatesAndMissingIdsResolveCleanly() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER, payload VARCHAR, region VARCHAR)")
                f.reader().use { c ->
                    val snap = c.currentSnapshotId
                    val table = c.getTable("main", "t", snap)!!
                    val cols = c.getTableColumns(table.tableId, snap).associateBy { it.columnName }
                    val seed = seedAuthoredNameMapFixtures(
                        metadata = f::metadata,
                        tableId = table.tableId,
                        idColId = cols.getValue("id").columnId,
                        payloadColId = cols.getValue("payload").columnId,
                        innerColId = cols.values.maxOf { it.columnId } + 100L,
                        regionColId = cols.getValue("region").columnId,
                        baseSnapshot = snap,
                    )
                    val trace = NameMapSqlTrace.attach(c)
                    verifyAuthoredNameMapScenario(c, seed, trace, spec11 = false)
                }
            }
        }

        @Test
        fun guardsControlsTextBudgetsUnsupportedTypeAndCorruptionRejectExplicitly() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
                val setup = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val t = c.getTable("main", "t", s)!!
                    val cols = c.getTableColumns(t.tableId, s).associateBy { it.columnName }
                    GuardTableSetup(s, t.tableId, cols.getValue("id").columnId, cols.getValue("region").columnId)
                }
                val mappingId = 7101L
                val partMappingId = 7102L
                seedGuardNameMaps(
                    f::metadata,
                    setup.tableId,
                    setup.idColId,
                    setup.regionColId,
                    mappingId,
                    partMappingId,
                    setup.snapshot,
                )
                verifyCommonGuardsAndCorruption(
                    f::reader,
                    f::metadata,
                    setup.tableId,
                    mappingId,
                    partMappingId,
                    spec11 = false,
                )
                // Legacy reader must reject readPlanningMetadata() even inside readSession.
                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            assertThatThrownBy {
                                c.readPlanningMetadata().getColumnMappingsByIdsPage(listOf(mappingId), null, 1)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy {
                                c.readPlanningMetadata().getNameMappingsByIdsPage(listOf(mappingId), null, 1)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        },
                    )
                }
            }
        }

        @Test
        fun legacyNonPagedLookupsRunInOneConsistentReadViewAndReuseExistingReadSession() {
            fixture().use { f ->
                verifyLegacyReadViewConsistencyAndSessionReuse(f::native, f::metadata, f::reader)
            }
        }
    }

    abstract class LegacyNativeContract(fixture: () -> LegacyWriteFixture) : LegacyContract(fixture) {
        @Test
        fun nativeRetiredAddFilesNameMapAndHivePartitionResolveAcrossPages(@TempDir tempDir: Path) {
            fixture().use { f ->
                verifyNativeRetiredNameMap(f::native, f::reader, tempDir, spec11 = false)
            }
        }
    }

    abstract class Spec11Contract(protected val fixture: () -> ReadAcceptanceFixture) {
        @Test
        fun presenceEmptyPartitionOnlyRetiredFilesDuplicatesAndMissingIdsResolveCleanly() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER, payload VARCHAR, region VARCHAR)")
                val setup = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val s = c.currentSnapshotId
                            val t = c.getTable("main", "t", s)!!
                            val cols = c.getTableColumns(t.tableId, s).associateBy { it.columnName }
                            Spec11AuthoredSetup(s, t.tableId, cols)
                        },
                    )
                }
                val seed = seedAuthoredNameMapFixtures(
                    metadata = f::metadata,
                    tableId = setup.tableId,
                    idColId = setup.columns.getValue("id").columnId,
                    payloadColId = setup.columns.getValue("payload").columnId,
                    innerColId = setup.columns.values.maxOf { it.columnId } + 100L,
                    regionColId = setup.columns.getValue("region").columnId,
                    baseSnapshot = setup.snapshot,
                )
                f.reader().use { c ->
                    val trace = NameMapSqlTrace.attach(c)
                    c.readSession(Supplier { verifyAuthoredNameMapScenario(c, seed, trace, spec11 = true) })
                }
            }
        }

        @Test
        fun guardsControlsReadSessionTextBudgetsUnsupportedTypeAndCorruptionRejectExplicitly() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
                val setup = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val s = c.currentSnapshotId
                            val t = c.getTable("main", "t", s)!!
                            val cols = c.getTableColumns(t.tableId, s).associateBy { it.columnName }
                            GuardTableSetup(
                                s,
                                t.tableId,
                                cols.getValue("id").columnId,
                                cols.getValue("region").columnId,
                            )
                        },
                    )
                }
                val mappingId = 7201L
                val partMappingId = 7202L
                seedGuardNameMaps(
                    f::metadata,
                    setup.tableId,
                    setup.idColId,
                    setup.regionColId,
                    mappingId,
                    partMappingId,
                    setup.snapshot,
                )

                // Opt-in 1.1 requires readSession on all name-map APIs, even for empty ID inputs.
                f.reader().use { c ->
                    for (call in listOf<() -> Any?>(
                        { c.getNameMaps(emptySet()) },
                        { c.getNameMaps(setOf(mappingId)) },
                        { c.getPartitionNameMaps(emptySet()) },
                        { c.getPartitionNameMaps(setOf(partMappingId)) },
                        { c.getNameMapsByIds(emptyList()) },
                        { c.getNameMapsByIds(listOf(mappingId)) },
                        { c.getColumnMappingsByIdsPage(emptyList(), null, 1) },
                        { c.getNameMappingsByIdsPage(emptyList(), null, 1) },
                        { c.readPlanningMetadata().getColumnMappingsByIdsPage(emptyList(), null, 1) },
                        { c.readPlanningMetadata().getNameMappingsByIdsPage(emptyList(), null, 1) },
                    )) {
                        assertThatThrownBy { call() }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("readSession")
                    }
                }

                verifyCommonGuardsAndCorruption(
                    f::reader,
                    f::metadata,
                    setup.tableId,
                    mappingId,
                    partMappingId,
                    spec11 = true,
                )
            }
        }
    }

    abstract class Spec11NativeContract(fixture: () -> ReadAcceptanceFixture) : Spec11Contract(fixture) {
        @Test
        fun nativeRetiredAddFilesNameMapAndHivePartitionResolveAcrossPages(@TempDir tempDir: Path) {
            fixture().use { f ->
                verifyNativeRetiredNameMap(f::native, f::reader, tempDir, spec11 = true)
            }
        }
    }

    @Test
    fun smallTargetIsolationUnaffectedByFiftyThousandUnrelatedMappingsLegacyLocal() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            verifySmallTargetIsolation(f::native, f::metadata, f::reader, spec11 = false)
        }
    }

    @Test
    fun smallTargetIsolationUnaffectedByFiftyThousandUnrelatedMappingsSpec11Local() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            verifySmallTargetIsolation(f::native, f::metadata, f::reader, spec11 = true)
        }
    }

    @Test
    fun smallTargetIsolationUnaffectedByFiftyThousandUnrelatedMappingsSpec11Postgres() {
        ReadAcceptanceFixture.Postgres().use { f ->
            verifySmallTargetIsolation(f::native, f::metadata, f::reader, spec11 = true)
        }
    }

    @Test
    fun oneMappingManyRowsLongNamesDuplicatesAndMultiBatchCumulativeTextLegacyLocal() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            verifyRowTextDuplicateAndMultiBatchBudgets(f::native, f::metadata, f::reader, spec11 = false)
        }
    }

    @Test
    fun oneMappingManyRowsLongNamesDuplicatesAndMultiBatchCumulativeTextSpec11Local() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            verifyRowTextDuplicateAndMultiBatchBudgets(f::native, f::metadata, f::reader, spec11 = true)
        }
    }

    @Test
    fun oneMappingManyRowsLongNamesDuplicatesAndMultiBatchCumulativeTextSpec11Postgres() {
        ReadAcceptanceFixture.Postgres().use { f ->
            verifyRowTextDuplicateAndMultiBatchBudgets(f::native, f::metadata, f::reader, spec11 = true)
        }
    }

    @Test
    fun largeNonPagedIdCollectionChunksAcrossInternalBatchBoundaryWithEmptyMissingAndDuplicates() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
            val (tableId, idColId, regionColId) = f.reader().use { c ->
                c.readSession(
                    Supplier {
                        val s = c.currentSnapshotId
                        val t = c.getTable("main", "t", s)!!
                        val cols = c.getTableColumns(t.tableId, s).associateBy { it.columnName }
                        Triple(t.tableId, cols.getValue("id").columnId, cols.getValue("region").columnId)
                    },
                )
            }
            val count = 600
            val base = 20_000L
            val emptyMappingId = base + count + 1
            f.metadata(
                "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) " +
                    "SELECT $base + i, $tableId, 'map_by_name' FROM generate_series(1, $count) t(i)",
            )
            f.metadata(
                "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) " +
                    "VALUES ($emptyMappingId, $tableId, 'map_by_name')",
            )
            f.metadata(
                "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
                    "parent_column,is_partition) " +
                    "SELECT $base + i, 1, 'ID_' || i, $idColId, NULL, false FROM generate_series(1, $count) t(i)",
            )
            f.metadata(
                "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
                    "parent_column,is_partition) " +
                    "SELECT $base + i, 2, 'REG_' || i, $regionColId, NULL, true FROM generate_series(1, $count) t(i)",
            )
            f.reader().use { c ->
                c.readSession(
                    Supplier {
                        val ids = (1..count).map { base + it }.reversed() +
                            listOf(emptyMappingId, 999_999L, base + 1, emptyMappingId)
                        val resolved = c.getNameMapsByIds(ids)
                        val expectedKeys = (1..count).map { base + it } + emptyMappingId
                        assertThat(resolved.keys).containsExactlyElementsOf(expectedKeys)
                        assertThat(resolved.getValue(base + 1)).isEqualTo(
                            DucklakeResolvedNameMap(
                                base + 1,
                                tableId,
                                "map_by_name",
                                mapOf(idColId to "ID_1"),
                                mapOf(regionColId to "REG_1"),
                            ),
                        )
                        assertThat(resolved.getValue(base + count)).isEqualTo(
                            DucklakeResolvedNameMap(
                                base + count,
                                tableId,
                                "map_by_name",
                                mapOf(idColId to "ID_$count"),
                                mapOf(regionColId to "REG_$count"),
                            ),
                        )
                        assertThat(resolved.getValue(emptyMappingId)).isEqualTo(
                            DucklakeResolvedNameMap(
                                emptyMappingId,
                                tableId,
                                "map_by_name",
                                emptyMap(),
                                emptyMap(),
                            ),
                        )
                        assertThat(resolved).doesNotContainKey(999_999L)
                        assertThat(c.getNameMaps(ids.toSet()).keys)
                            .containsExactlyElementsOf((1..count).map { base + it })
                        assertThat(c.getPartitionNameMaps(ids.toSet()).keys)
                            .containsExactlyElementsOf((1..count).map { base + it })
                    },
                )
            }
        }
    }
}

private data class GuardTableSetup(
    val snapshot: Long,
    val tableId: Long,
    val idColId: Long,
    val regionColId: Long,
)

private data class Spec11AuthoredSetup(
    val snapshot: Long,
    val tableId: Long,
    val columns: Map<String, DucklakeColumn>,
)

private data class AuthoredNameMapSeed(
    val tableId: Long,
    val idColId: Long,
    val payloadColId: Long,
    val innerColId: Long,
    val regionColId: Long,
    val retiredMixedId: Long,
    val regularOnlyId: Long,
    val partitionOnlyId: Long,
    val emptyRegisteredId: Long,
    val missingId: Long,
)

private fun seedAuthoredNameMapFixtures(
    metadata: (String) -> Unit,
    tableId: Long,
    idColId: Long,
    payloadColId: Long,
    innerColId: Long,
    regionColId: Long,
    baseSnapshot: Long,
): AuthoredNameMapSeed {
    val retireSnap = baseSnapshot + 1
    metadata(
        "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
            "SELECT $retireSnap, snapshot_time, schema_version, next_catalog_id + 10, next_file_id + 10 " +
            "FROM ducklake_snapshot WHERE snapshot_id = $baseSnapshot",
    )
    val retiredMixedId = 6001L
    val regularOnlyId = 6002L
    val partitionOnlyId = 6003L
    val emptyRegisteredId = 6004L
    val missingId = 999_999L

    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) VALUES " +
            "($retiredMixedId, $tableId, 'map_by_name'), " +
            "($regularOnlyId, $tableId, 'map_by_name'), " +
            "($partitionOnlyId, $tableId, 'map_by_name'), " +
            "($emptyRegisteredId, $tableId, 'map_by_name')",
    )
    // Retired data files referencing retiredMixedId and emptyRegisteredId (end_snapshot IS NOT NULL).
    metadata(
        "INSERT INTO ducklake_data_file(data_file_id,table_id,begin_snapshot,end_snapshot,file_order," +
            "path,path_is_relative,file_format,record_count,file_size_bytes,footer_size,row_id_start," +
            "partition_id,encryption_key,mapping_id,partial_max) VALUES " +
            "(6501, $tableId, $baseSnapshot, $retireSnap, 1, 'region=US/retired_mixed.parquet', true, 'parquet', " +
            "2, 200, 20, 0, NULL, NULL, $retiredMixedId, NULL), " +
            "(6502, $tableId, $baseSnapshot, $retireSnap, 2, 'retired_empty.parquet', true, 'parquet', " +
            "1, 100, 10, 2, NULL, NULL, $emptyRegisteredId, NULL)",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) VALUES " +
            // Mixed mapping: top-level regular, nested struct + child, top-level hive partition.
            "($retiredMixedId, 1, 'IDENT', $idColId, NULL, false), " +
            "($retiredMixedId, 2, 'PAYLOAD_SRC', $payloadColId, NULL, false), " +
            "($retiredMixedId, 3, 'InnerSrc', $innerColId, 2, false), " +
            "($retiredMixedId, 4, 'region_key', $regionColId, NULL, true), " +
            // Regular-only mapping (also checks NULL is_partition behaves as non-partition).
            "($regularOnlyId, 1, 'ONLY_ID', $idColId, NULL, NULL), " +
            // Partition-only mapping (no regular parquet columns at all).
            "($partitionOnlyId, 1, 'part_region', $regionColId, NULL, true)",
    )
    return AuthoredNameMapSeed(
        tableId = tableId,
        idColId = idColId,
        payloadColId = payloadColId,
        innerColId = innerColId,
        regionColId = regionColId,
        retiredMixedId = retiredMixedId,
        regularOnlyId = regularOnlyId,
        partitionOnlyId = partitionOnlyId,
        emptyRegisteredId = emptyRegisteredId,
        missingId = missingId,
    )
}

private fun verifyAuthoredNameMapScenario(
    c: JdbcDucklakeCatalog,
    seed: AuthoredNameMapSeed,
    trace: NameMapSqlTrace,
    spec11: Boolean,
) {
    // Include out-of-order IDs, duplicate IDs, registered empty mapping, and missing ID.
    val requested = listOf(
        seed.partitionOnlyId,
        seed.missingId,
        seed.retiredMixedId,
        seed.emptyRegisteredId,
        seed.retiredMixedId,
        seed.regularOnlyId,
        seed.emptyRegisteredId,
    )

    trace.clear()
    val resolved = c.getNameMapsByIds(requested)
    val regularMaps = c.getNameMaps(requested.toSet())
    val partitionMaps = c.getPartitionNameMaps(requested.toSet())
    val pagedHeaders1 = drainColumnMappings { after ->
        c.getColumnMappingsByIdsPage(requested, after, 1)
    }
    val pagedHeaders2 = drainColumnMappings(maxPageSize = 2) { after ->
        c.getColumnMappingsByIdsPage(requested, after, 2)
    }
    val pagedRows1 = drainNameMappingRows { after ->
        c.getNameMappingsByIdsPage(requested, after, 1)
    }
    val pagedRows2 = drainNameMappingRows(maxPageSize = 2) { after ->
        c.getNameMappingsByIdsPage(requested, after, 2)
    }
    assertBoundedNameMapSql(trace.snapshot())

    // Presence vs empty vs missing distinguished cleanly!
    assertThat(resolved.keys).containsExactly(
        seed.retiredMixedId,
        seed.regularOnlyId,
        seed.partitionOnlyId,
        seed.emptyRegisteredId,
    )
    assertThat(resolved).doesNotContainKey(seed.missingId)

    assertThat(resolved.getValue(seed.retiredMixedId)).isEqualTo(
        DucklakeResolvedNameMap(
            seed.retiredMixedId,
            seed.tableId,
            "map_by_name",
            mapOf(
                seed.idColId to "IDENT",
                seed.payloadColId to "PAYLOAD_SRC",
                seed.innerColId to "InnerSrc",
            ),
            mapOf(seed.regionColId to "region_key"),
        ),
    )
    assertThat(resolved.getValue(seed.regularOnlyId)).isEqualTo(
        DucklakeResolvedNameMap(
            seed.regularOnlyId,
            seed.tableId,
            "map_by_name",
            mapOf(seed.idColId to "ONLY_ID"),
            emptyMap(),
        ),
    )
    assertThat(resolved.getValue(seed.partitionOnlyId)).isEqualTo(
        DucklakeResolvedNameMap(
            seed.partitionOnlyId,
            seed.tableId,
            "map_by_name",
            emptyMap(),
            mapOf(seed.regionColId to "part_region"),
        ),
    )
    assertThat(resolved.getValue(seed.emptyRegisteredId)).isEqualTo(
        DucklakeResolvedNameMap(
            seed.emptyRegisteredId,
            seed.tableId,
            "map_by_name",
            emptyMap(),
            emptyMap(),
        ),
    )

    // Existing APIs preserve their flattened contract while now being SQL-bounded.
    assertThat(regularMaps).containsExactlyInAnyOrderEntriesOf(
        mapOf(
            seed.retiredMixedId to mapOf(
                seed.idColId to "IDENT",
                seed.payloadColId to "PAYLOAD_SRC",
                seed.innerColId to "InnerSrc",
            ),
            seed.regularOnlyId to mapOf(seed.idColId to "ONLY_ID"),
        ),
    )
    assertThat(partitionMaps).containsExactlyInAnyOrderEntriesOf(
        mapOf(
            seed.retiredMixedId to mapOf(seed.regionColId to "region_key"),
            seed.partitionOnlyId to mapOf(seed.regionColId to "part_region"),
        ),
    )

    // Paged headers include emptyRegisteredId (proving presence) and omit missingId!
    val expectedHeaders = listOf(
        DucklakeColumnMapping(seed.retiredMixedId, seed.tableId, "map_by_name"),
        DucklakeColumnMapping(seed.regularOnlyId, seed.tableId, "map_by_name"),
        DucklakeColumnMapping(seed.partitionOnlyId, seed.tableId, "map_by_name"),
        DucklakeColumnMapping(seed.emptyRegisteredId, seed.tableId, "map_by_name"),
    )
    assertThat(pagedHeaders1).containsExactlyElementsOf(expectedHeaders)
    assertThat(pagedHeaders2).containsExactlyElementsOf(expectedHeaders)

    val expectedRows = listOf(
        DucklakeNameMappingPageEntry(
            DucklakeNameMappingCursor(seed.retiredMixedId, 1),
            DucklakeNameMappingRow(1, "IDENT", seed.idColId, null, false),
        ),
        DucklakeNameMappingPageEntry(
            DucklakeNameMappingCursor(seed.retiredMixedId, 2),
            DucklakeNameMappingRow(2, "PAYLOAD_SRC", seed.payloadColId, null, false),
        ),
        DucklakeNameMappingPageEntry(
            DucklakeNameMappingCursor(seed.retiredMixedId, 3),
            DucklakeNameMappingRow(3, "InnerSrc", seed.innerColId, 2, false),
        ),
        DucklakeNameMappingPageEntry(
            DucklakeNameMappingCursor(seed.retiredMixedId, 4),
            DucklakeNameMappingRow(4, "region_key", seed.regionColId, null, true),
        ),
        DucklakeNameMappingPageEntry(
            DucklakeNameMappingCursor(seed.regularOnlyId, 1),
            DucklakeNameMappingRow(1, "ONLY_ID", seed.idColId, null, null),
        ),
        DucklakeNameMappingPageEntry(
            DucklakeNameMappingCursor(seed.partitionOnlyId, 1),
            DucklakeNameMappingRow(1, "part_region", seed.regionColId, null, true),
        ),
    )
    assertThat(pagedRows1).containsExactlyElementsOf(expectedRows)
    assertThat(pagedRows2).containsExactlyElementsOf(expectedRows)

    // Missing-only and empty inputs return empty cleanly.
    assertThat(c.getNameMapsByIds(listOf(seed.missingId))).isEmpty()
    assertThat(c.getNameMaps(setOf(seed.missingId))).isEmpty()
    assertThat(c.getPartitionNameMaps(setOf(seed.missingId))).isEmpty()
    assertThat(c.getColumnMappingsByIdsPage(listOf(seed.missingId), null, 1)).isEmpty()
    assertThat(c.getNameMappingsByIdsPage(listOf(seed.missingId), null, 1)).isEmpty()

    assertThat(c.getNameMapsByIds(emptyList())).isEmpty()
    assertThat(c.getNameMaps(emptySet())).isEmpty()
    assertThat(c.getPartitionNameMaps(emptySet())).isEmpty()
    assertThat(c.getColumnMappingsByIdsPage(emptyList(), null, 1)).isEmpty()
    assertThat(c.getNameMappingsByIdsPage(emptyList(), null, 1)).isEmpty()

    if (spec11) {
        val planning = c.readPlanningMetadata()
        assertThat(
            drainColumnMappings { after -> planning.getColumnMappingsByIdsPage(requested, after, 1) },
        ).containsExactlyElementsOf(expectedHeaders)
        assertThat(
            drainNameMappingRows { after -> planning.getNameMappingsByIdsPage(requested, after, 1) },
        ).containsExactlyElementsOf(expectedRows)
    }
}

private fun verifyNativeRetiredNameMap(
    native: (String) -> List<List<String?>>,
    reader: () -> JdbcDucklakeCatalog,
    tempDir: Path,
    spec11: Boolean,
) {
    val hiveDir = Files.createDirectories(tempDir.resolve("region=US"))
    val parquetFile = hiveDir.resolve("native_part.parquet")
    val escapedPath = parquetFile.toAbsolutePath().toString().replace("'", "''")
    native(
        "CALL lake.set_option('data_inlining_row_limit', 0); " +
            "CREATE TABLE lake.t(id INTEGER, name VARCHAR, region VARCHAR); " +
            "COPY (SELECT 1::INTEGER AS \"ID\", 'alpha' AS \"NAME\" UNION ALL SELECT 2, 'beta') " +
            "TO '$escapedPath' (FORMAT PARQUET); " +
            "CALL ducklake_add_data_files('lake', 't', '$escapedPath', hive_partitioning => true)",
    )
    val added = reader().use { c ->
        runInView(c, spec11) {
            val snap = c.currentSnapshotId
            val table = c.getTable("main", "t", snap)!!
            val cols = c.getTableColumns(table.tableId, snap).associateBy { it.columnName }
            val file = c.getDataFiles(table.tableId, snap).single()
            assertThat(file.mappingId).isNotNull()
            NativeAddedFile(
                table.tableId,
                cols.getValue("id").columnId,
                cols.getValue("name").columnId,
                cols.getValue("region").columnId,
                file.mappingId!!,
                file.dataFileId,
            )
        }
    }

    // Full-file deletion retires the data file (end_snapshot IS NOT NULL).
    native("DELETE FROM lake.t")

    reader().use { c ->
        val trace = NameMapSqlTrace.attach(c)
        runInView(c, spec11) {
            val head = c.currentSnapshotId
            // Active files at head are now empty, while CDC deletion references the retired file.
            assertThat(c.getDataFiles(added.tableId, head)).isEmpty()
            val deletions = if (spec11) {
                drainDeletions(c, added.tableId, head, head)
            } else {
                c.getDeletionsBetween(added.tableId, head, head)
            }
            val retired = deletions.single { it.fullFileDelete }
            assertThat(retired.dataFileId).isEqualTo(added.dataFileId)

            trace.clear()
            val resolved = c.getNameMapsByIds(listOf(added.mappingId, added.mappingId, 999_999L))
            assertThat(resolved.keys).containsExactly(added.mappingId)
            val entry = resolved.getValue(added.mappingId)
            assertThat(entry.tableId).isEqualTo(added.tableId)
            assertThat(entry.type).isEqualTo("map_by_name")
            assertThat(entry.columnNames).containsExactlyInAnyOrderEntriesOf(
                mapOf(added.idColId to "ID", added.nameColId to "NAME"),
            )
            assertThat(entry.partitionNames).containsExactlyInAnyOrderEntriesOf(
                mapOf(added.regionColId to "region"),
            )

            assertThat(c.getNameMaps(setOf(added.mappingId)).getValue(added.mappingId))
                .containsExactlyInAnyOrderEntriesOf(mapOf(added.idColId to "ID", added.nameColId to "NAME"))
            assertThat(c.getPartitionNameMaps(setOf(added.mappingId)).getValue(added.mappingId))
                .containsExactlyInAnyOrderEntriesOf(mapOf(added.regionColId to "region"))

            val headers = drainColumnMappings { after ->
                c.getColumnMappingsByIdsPage(listOf(added.mappingId, 999_999L), after, 1)
            }
            assertThat(headers).containsExactly(DucklakeColumnMapping(added.mappingId, added.tableId, "map_by_name"))
            val rows = drainNameMappingRows { after ->
                c.getNameMappingsByIdsPage(listOf(added.mappingId, 999_999L), after, 1)
            }
            assertThat(rows.map { it.row.targetFieldId to it.row.sourceName }).containsExactlyInAnyOrder(
                added.idColId to "ID",
                added.nameColId to "NAME",
                added.regionColId to "region",
            )
            assertThat(rows.single { it.row.targetFieldId == added.regionColId }.row.isPartition).isTrue()
            if (spec11) {
                val planning = c.readPlanningMetadata()
                assertThat(
                    drainColumnMappings { after ->
                        planning.getColumnMappingsByIdsPage(listOf(added.mappingId), after, 1)
                    },
                ).containsExactlyElementsOf(headers)
                assertThat(
                    drainNameMappingRows { after ->
                        planning.getNameMappingsByIdsPage(listOf(added.mappingId), after, 1)
                    },
                ).containsExactlyElementsOf(rows)
            }
            assertBoundedNameMapSql(trace.snapshot())
        }
    }
}

private data class NativeAddedFile(
    val tableId: Long,
    val idColId: Long,
    val nameColId: Long,
    val regionColId: Long,
    val mappingId: Long,
    val dataFileId: Long,
)

private fun seedGuardNameMaps(
    metadata: (String) -> Unit,
    tableId: Long,
    idColId: Long,
    regionColId: Long,
    mappingId: Long,
    partMappingId: Long,
    baseSnapshot: Long,
) {
    val retireSnap = baseSnapshot + 1
    metadata(
        "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
            "SELECT $retireSnap, snapshot_time, schema_version, next_catalog_id + 10, next_file_id + 10 " +
            "FROM ducklake_snapshot WHERE snapshot_id = $baseSnapshot",
    )
    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) VALUES " +
            "($mappingId, $tableId, 'map_by_name'), " +
            "($partMappingId, $tableId, 'map_by_name')",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) VALUES " +
            "($mappingId, 1, 'SRC_ID', $idColId, NULL, false), " +
            "($partMappingId, 1, 'src_region', $regionColId, NULL, true)",
    )
}

private fun verifyCommonGuardsAndCorruption(
    reader: () -> JdbcDucklakeCatalog,
    metadata: (String) -> Unit,
    tableId: Long,
    mappingId: Long,
    partMappingId: Long,
    spec11: Boolean,
) {
    // 1. Argument validation
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getNameMaps(setOf(-1L)) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getPartitionNameMaps(setOf(-1L)) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getNameMapsByIds(listOf(-1L)) }
                .isInstanceOf(IllegalArgumentException::class.java)

            for (badLimit in listOf(0, -1, 1025)) {
                assertThatThrownBy { catalog.getColumnMappingsByIdsPage(listOf(mappingId), null, badLimit) }
                    .isInstanceOf(IllegalArgumentException::class.java)
                assertThatThrownBy { catalog.getNameMappingsByIdsPage(listOf(mappingId), null, badLimit) }
                    .isInstanceOf(IllegalArgumentException::class.java)
            }
            assertThatThrownBy { catalog.getColumnMappingsByIdsPage(List(1025) { 0L }, null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getColumnMappingsByIdsPage(listOf(-1L), null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getColumnMappingsByIdsPage(listOf(mappingId), -1L, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)

            assertThatThrownBy { catalog.getNameMappingsByIdsPage(List(1025) { 0L }, null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getNameMappingsByIdsPage(listOf(-1L), null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy {
                catalog.getNameMappingsByIdsPage(listOf(mappingId), DucklakeNameMappingCursor(-1L, 0L), 1)
            }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy {
                catalog.getNameMappingsByIdsPage(listOf(mappingId), DucklakeNameMappingCursor(0L, -1L), 1)
            }.isInstanceOf(IllegalArgumentException::class.java)
        }

        // 2. Cancelled readSessionControl fails before issuing any SQL.
        val trace = NameMapSqlTrace.attach(catalog)
        for (call in listOf<(JdbcDucklakeCatalog) -> Any?>(
            { it.getNameMaps(setOf(mappingId)) },
            { it.getPartitionNameMaps(setOf(partMappingId)) },
            { it.getNameMapsByIds(listOf(mappingId)) },
            { it.getColumnMappingsByIdsPage(listOf(mappingId), null, 1) },
            { it.getNameMappingsByIdsPage(listOf(mappingId), null, 1) },
        )) {
            val cancelled = DucklakeReadSessionControl(30)
            assertThatThrownBy {
                catalog.readSession(
                    cancelled,
                    Supplier {
                        assertThat(catalog.currentSnapshotId).isGreaterThanOrEqualTo(0)
                        cancelled.cancel()
                        trace.clear()
                        call(catalog)
                    },
                )
            }.isInstanceOf(CancellationException::class.java)
            assertThat(trace.snapshot()).isEmpty()
        }
    }

    // 3. Aggregate per-page text budget (16370 chars rejected at limit=1024, accepted at limit=1).
    val wideName = "w".repeat(16370)
    metadata(
        "UPDATE ducklake_name_mapping SET source_name = '$wideName' " +
            "WHERE mapping_id = $mappingId AND column_id = 1",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getNameMappingsByIdsPage(listOf(mappingId), null, 1024) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
            val single = catalog.getNameMappingsByIdsPage(listOf(mappingId), null, 1).single()
            assertThat(single.row.sourceName).isEqualTo(wideName)
            assertThat(catalog.getNameMapsByIds(listOf(mappingId)).getValue(mappingId).columnNames.values)
                .containsExactly(wideName)
        }
    }

    // 4. Per-cell text budget on source_name (16385 chars rejected even at limit=1 and on non-paged, never truncated).
    metadata(
        "UPDATE ducklake_name_mapping SET source_name = '${"x".repeat(16385)}' " +
            "WHERE mapping_id = $mappingId AND column_id = 1",
    )
    metadata(
        "UPDATE ducklake_name_mapping SET source_name = '${"p".repeat(16385)}' " +
            "WHERE mapping_id = $partMappingId AND column_id = 1",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getNameMappingsByIdsPage(listOf(mappingId), null, 1) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
            assertThatThrownBy { catalog.getNameMapsByIds(listOf(mappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
            assertThatThrownBy { catalog.getNameMaps(setOf(mappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
            assertThatThrownBy { catalog.getPartitionNameMaps(setOf(partMappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
        }
    }
    metadata("UPDATE ducklake_name_mapping SET source_name = 'SRC_ID' WHERE mapping_id = $mappingId AND column_id = 1")
    metadata(
        "UPDATE ducklake_name_mapping SET source_name = 'src_region' " +
            "WHERE mapping_id = $partMappingId AND column_id = 1",
    )

    // 5. Oversized ducklake_column_mapping.type rejected without truncation.
    metadata(
        "UPDATE ducklake_column_mapping SET type = '${"t".repeat(16385)}' WHERE mapping_id = $mappingId",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getColumnMappingsByIdsPage(listOf(mappingId), null, 1) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
            assertThatThrownBy { catalog.getNameMapsByIds(listOf(mappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
        }
    }

    // 6. Unknown mapping type fails loud in getNameMapsByIds, preserved raw in getColumnMappingsByIdsPage.
    metadata("UPDATE ducklake_column_mapping SET type = 'map_by_position' WHERE mapping_id = $mappingId")
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getNameMapsByIds(listOf(mappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("Unsupported column mapping type")
            assertThat(catalog.getColumnMappingsByIdsPage(listOf(mappingId), null, 1))
                .containsExactly(DucklakeColumnMapping(mappingId, tableId, "map_by_position"))
        }
    }
    metadata("UPDATE ducklake_column_mapping SET type = 'map_by_name' WHERE mapping_id = $mappingId")

    // 7. Duplicate (mapping_id, column_id) at SQL lookahead boundary fails closed.
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $mappingId, 1, 'DUP_ID', target_field_id, NULL, false FROM ducklake_name_mapping " +
            "WHERE mapping_id = $mappingId AND column_id = 1 LIMIT 1",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getNameMappingsByIdsPage(listOf(mappingId), null, 1) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
            assertThatThrownBy { catalog.getNameMapsByIds(listOf(mappingId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
            assertThatThrownBy { catalog.getNameMaps(setOf(mappingId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
        }
    }
    metadata("DELETE FROM ducklake_name_mapping WHERE mapping_id = $mappingId AND source_name = 'DUP_ID'")

    // 8. Duplicate mapping_id in ducklake_column_mapping at SQL lookahead boundary fails closed.
    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) " +
            "VALUES ($mappingId, $tableId, 'map_by_name')",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getColumnMappingsByIdsPage(listOf(mappingId), null, 1) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
            assertThatThrownBy { catalog.getNameMapsByIds(listOf(mappingId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
        }
    }
}

private fun verifySmallTargetIsolation(
    native: (String) -> List<List<String?>>,
    metadata: (String) -> Unit,
    reader: () -> JdbcDucklakeCatalog,
    spec11: Boolean,
) {
    native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
    val setup = reader().use { c ->
        runInView(c, spec11) {
            val s = c.currentSnapshotId
            val t = c.getTable("main", "t", s)!!
            val cols = c.getTableColumns(t.tableId, s).associateBy { it.columnName }
            GuardTableSetup(s, t.tableId, cols.getValue("id").columnId, cols.getValue("region").columnId)
        }
    }
    val snap = setup.snapshot
    val tableId = setup.tableId
    val idColId = setup.idColId
    val regionColId = setup.regionColId
    val retireSnap = snap + 1
    metadata(
        "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
            "SELECT $retireSnap, snapshot_time, schema_version, next_catalog_id + 100, next_file_id + 100 " +
            "FROM ducklake_snapshot WHERE snapshot_id = $snap",
    )

    val activeTargetMappingId = 10_001L
    val retiredTargetMappingId = 10_002L
    val emptyTargetMappingId = 10_003L
    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) VALUES " +
            "($activeTargetMappingId, $tableId, 'map_by_name'), " +
            "($retiredTargetMappingId, $tableId, 'map_by_name'), " +
            "($emptyTargetMappingId, $tableId, 'map_by_name')",
    )
    metadata(
        "INSERT INTO ducklake_data_file(data_file_id,table_id,begin_snapshot,end_snapshot,file_order," +
            "path,path_is_relative,file_format,record_count,file_size_bytes,footer_size,row_id_start," +
            "partition_id,encryption_key,mapping_id,partial_max) VALUES " +
            "(10501, $tableId, $snap, NULL, 1, 'active.parquet', true, 'parquet', 1, 100, 10, 0, NULL, NULL, $activeTargetMappingId, NULL), " +
            "(10502, $tableId, $snap, $retireSnap, 2, 'retired.parquet', true, 'parquet', 1, 100, 10, 1, NULL, NULL, $retiredTargetMappingId, NULL)",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) VALUES " +
            "($activeTargetMappingId, 1, 'ACTIVE_ID', $idColId, NULL, false), " +
            "($retiredTargetMappingId, 1, 'RETIRED_ID', $idColId, NULL, false), " +
            "($retiredTargetMappingId, 2, 'retired_region', $regionColId, NULL, true)",
    )

    // Seed 50,000 unrelated mappings (exceeding MAX_NONPAGED_ROWS by 3x!), including one with an
    // oversized 16385-char source_name and one with an unknown type that would fail if scanned.
    val unrelatedBase = 500_000L
    val count = 50_000
    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) " +
            "SELECT $unrelatedBase + i, $tableId, 'map_by_name' FROM generate_series(1, $count) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $unrelatedBase + i, 1, 'unrelated_' || i, $idColId, NULL, false " +
            "FROM generate_series(1, $count) AS gs(i)",
    )
    metadata(
        "UPDATE ducklake_name_mapping SET source_name = '${"z".repeat(16385)}' " +
            "WHERE mapping_id = ${unrelatedBase + 1} AND column_id = 1",
    )
    metadata(
        "UPDATE ducklake_column_mapping SET type = 'unknown_future_type' WHERE mapping_id = ${unrelatedBase + 2}",
    )

    reader().use { c ->
        val trace = NameMapSqlTrace.attach(c)
        runInView(c, spec11) {
            val targetIds = listOf(retiredTargetMappingId, emptyTargetMappingId, activeTargetMappingId, 999_999L)
            trace.clear()
            val resolved = c.getNameMapsByIds(targetIds)
            assertThat(resolved.keys).containsExactly(
                activeTargetMappingId,
                retiredTargetMappingId,
                emptyTargetMappingId,
            )
            assertThat(resolved.getValue(activeTargetMappingId).columnNames).containsExactlyEntriesOf(
                mapOf(idColId to "ACTIVE_ID"),
            )
            assertThat(resolved.getValue(retiredTargetMappingId).columnNames).containsExactlyEntriesOf(
                mapOf(idColId to "RETIRED_ID"),
            )
            assertThat(resolved.getValue(retiredTargetMappingId).partitionNames).containsExactlyEntriesOf(
                mapOf(regionColId to "retired_region"),
            )
            assertThat(resolved.getValue(emptyTargetMappingId).columnNames).isEmpty()
            assertThat(resolved.getValue(emptyTargetMappingId).partitionNames).isEmpty()

            assertThat(c.getNameMaps(targetIds.toSet())).containsOnlyKeys(activeTargetMappingId, retiredTargetMappingId)
            assertThat(c.getPartitionNameMaps(targetIds.toSet())).containsOnlyKeys(retiredTargetMappingId)
            assertThat(
                drainColumnMappings(maxPageSize = 2) { after -> c.getColumnMappingsByIdsPage(targetIds, after, 2) },
            ).hasSize(3)
            assertThat(
                drainNameMappingRows(maxPageSize = 2) { after -> c.getNameMappingsByIdsPage(targetIds, after, 2) },
            ).hasSize(3)
            assertBoundedNameMapSql(trace.snapshot())
        }
    }
}

private fun verifyRowTextDuplicateAndMultiBatchBudgets(
    native: (String) -> List<List<String?>>,
    metadata: (String) -> Unit,
    reader: () -> JdbcDucklakeCatalog,
    spec11: Boolean,
) {
    native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
    val setup = reader().use { c ->
        runInView(c, spec11) {
            val s = c.currentSnapshotId
            val t = c.getTable("main", "t", s)!!
            val cols = c.getTableColumns(t.tableId, s).associateBy { it.columnName }
            GuardTableSetup(s, t.tableId, cols.getValue("id").columnId, cols.getValue("region").columnId)
        }
    }
    val tableId = setup.tableId
    val idColId = setup.idColId
    val regionColId = setup.regionColId

    val rowLimit = JdbcDucklakeNameMapByIdQueries.MAX_NONPAGED_ROWS
    val manyRegularMappingId = 40_001L
    val manyPartMappingId = 40_002L
    val dupRowMappingId = 40_003L
    val dupHeaderMappingId = 40_004L
    val wideRegularMappingId = 40_005L
    val widePartMappingId = 40_006L
    val exactTextMappingId = 40_007L
    val multiBatchRegularBase = 60_000L
    val multiBatchPartBase = 70_000L

    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) VALUES " +
            "($manyRegularMappingId, $tableId, 'map_by_name'), " +
            "($manyPartMappingId, $tableId, 'map_by_name'), " +
            "($dupRowMappingId, $tableId, 'map_by_name'), " +
            "($wideRegularMappingId, $tableId, 'map_by_name'), " +
            "($widePartMappingId, $tableId, 'map_by_name'), " +
            "($exactTextMappingId, $tableId, 'map_by_name')",
    )

    // 1. One mapping with MAX_NONPAGED_ROWS + 1 rows (both regular and hive-partition variants).
    val excessRows = rowLimit + 1
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $manyRegularMappingId, i, 'c_' || i, i, NULL, false " +
            "FROM generate_series(1, $excessRows) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $manyPartMappingId, i, 'p_' || i, i, NULL, true " +
            "FROM generate_series(1, $excessRows) AS gs(i)",
    )

    // 2. 2,000 duplicate rows on a single (mapping_id, column_id) and 2,000 duplicate header rows.
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $dupRowMappingId, 1, 'dup', $idColId, NULL, false " +
            "FROM generate_series(1, 2000) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) " +
            "SELECT $dupHeaderMappingId, $tableId, 'map_by_name' " +
            "FROM generate_series(1, 2000) AS gs(i)",
    )

    // 3. One mapping exceeding 16 MiB cumulative text with valid per-cell lengths (1025 * 16384 > 16 MiB).
    val maxCell = "a".repeat(Spec11ReadMetadataQueries.MAX_TEXT)
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $wideRegularMappingId, i, '$maxCell', i, NULL, false " +
            "FROM generate_series(1, 1025) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $widePartMappingId, i, '$maxCell', i, NULL, true " +
            "FROM generate_series(1, 1025) AS gs(i)",
    )
    // Exact 16 MiB boundary on getNameMaps (1024 * 16384 == 16_777_216) plus an empty-string row succeeds.
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $exactTextMappingId, i, '$maxCell', i, NULL, false " +
            "FROM generate_series(1, 1024) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) VALUES ($exactTextMappingId, 1025, '', 1025, NULL, false)",
    )

    // 4. Multi-batch cumulative text (1025 distinct mapping IDs spanning 3 internal 512-ID batches):
    //    each batch is <= 8 MiB, but cumulative total across batches exceeds 16 MiB (must NOT reset per batch!).
    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) " +
            "SELECT $multiBatchRegularBase + i, $tableId, 'map_by_name' " +
            "FROM generate_series(1, 1025) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $multiBatchRegularBase + i, 1, '$maxCell', $idColId, NULL, false " +
            "FROM generate_series(1, 1025) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) " +
            "SELECT $multiBatchPartBase + i, $tableId, 'map_by_name' " +
            "FROM generate_series(1, 1025) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) " +
            "SELECT $multiBatchPartBase + i, 1, '$maxCell', $regionColId, NULL, true " +
            "FROM generate_series(1, 1025) AS gs(i)",
    )

    reader().use { c ->
        val trace = NameMapSqlTrace.attach(c)
        runInView(c, spec11) {
            // One mapping with MAX_NONPAGED_ROWS + 1 rows refuses with bounded SQL pages; page API succeeds.
            trace.clear()
            assertThatThrownBy { c.getNameMapsByIds(listOf(manyRegularMappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("row budget")
            assertBoundedNameMapSql(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getNameMaps(setOf(manyRegularMappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("row budget")
            assertBoundedNameMapSql(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getPartitionNameMaps(setOf(manyPartMappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("row budget")
            assertBoundedNameMapSql(trace.snapshot())

            val firstPage = c.getNameMappingsByIdsPage(listOf(manyRegularMappingId), null, 5)
            assertThat(firstPage).hasSize(5)
            assertThat(firstPage.map { it.cursor.mappingColumnId }).containsExactly(1L, 2L, 3L, 4L, 5L)
            val secondPage = c.getNameMappingsByIdsPage(listOf(manyRegularMappingId), firstPage.last().cursor, 5)
            assertThat(secondPage.map { it.cursor.mappingColumnId }).containsExactly(6L, 7L, 8L, 9L, 10L)

            // 2,000 duplicate rows fail on the VERY FIRST SQL slice.
            trace.clear()
            assertThatThrownBy { c.getNameMaps(setOf(dupRowMappingId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
            val dupRowQueries = trace.snapshot().filter {
                val lower = it.lowercase(Locale.ENGLISH)
                lower.contains("ducklake_name_mapping") && !lower.contains("information_schema")
            }
            assertThat(dupRowQueries).hasSize(1)
            assertBoundedNameMapSql(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getNameMapsByIds(listOf(dupHeaderMappingId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
            val dupHeaderQueries = trace.snapshot().filter {
                val lower = it.lowercase(Locale.ENGLISH)
                lower.contains("ducklake_column_mapping") && !lower.contains("information_schema")
            }
            assertThat(dupHeaderQueries).hasSize(1)
            assertBoundedNameMapSql(trace.snapshot())

            // One mapping exceeding 16 MiB cumulative text refuses explicitly across all non-paged APIs.
            trace.clear()
            assertThatThrownBy { c.getNameMapsByIds(listOf(wideRegularMappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")
            assertBoundedNameMapSql(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getNameMaps(setOf(wideRegularMappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")
            assertBoundedNameMapSql(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getPartitionNameMaps(setOf(widePartMappingId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")
            assertBoundedNameMapSql(trace.snapshot())

            // Exact 16 MiB cumulative text + empty-string row succeeds on getNameMaps.
            val exactMap = c.getNameMaps(setOf(exactTextMappingId)).getValue(exactTextMappingId)
            assertThat(exactMap).hasSize(1025)
            assertThat(exactMap.getValue(1L)).hasSize(Spec11ReadMetadataQueries.MAX_TEXT)
            assertThat(exactMap.getValue(1025L)).isEmpty()

            // Multi-batch cumulative text (>512 distinct IDs across 3 batches) MUST NOT reset per batch!
            val multiBatchRegularIds = (1..1025).map { multiBatchRegularBase + it }
            val multiBatchPartIds = (1..1025).map { multiBatchPartBase + it }

            trace.clear()
            assertThatThrownBy { c.getNameMaps(multiBatchRegularIds.toSet()) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")
            assertBoundedNameMapSql(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getPartitionNameMaps(multiBatchPartIds.toSet()) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")
            assertBoundedNameMapSql(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getNameMapsByIds(multiBatchRegularIds) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")
            assertBoundedNameMapSql(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getNameMapsByIds(multiBatchPartIds) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")
            assertBoundedNameMapSql(trace.snapshot())
        }
    }
}

private fun <T> runInView(c: JdbcDucklakeCatalog, spec11: Boolean, action: () -> T): T =
    if (spec11) c.readSession(Supplier { action() }) else action()

private fun drainColumnMappings(
    maxPageSize: Int = 1,
    fetch: (Long?) -> List<DucklakeColumnMapping>,
): List<DucklakeColumnMapping> {
    var after: Long? = null
    val rows = mutableListOf<DucklakeColumnMapping>()
    var complete = false
    repeat(32) {
        if (!complete) {
            val page = fetch(after)
            assertThat(page.size).isLessThanOrEqualTo(maxPageSize)
            if (page.isEmpty()) {
                complete = true
            } else {
                val nextCursor = page.last().mappingId
                assertThat(nextCursor).isNotEqualTo(after)
                rows.addAll(page)
                after = nextCursor
            }
        }
    }
    assertThat(complete).isTrue()
    return rows
}

private fun drainNameMappingRows(
    maxPageSize: Int = 1,
    fetch: (DucklakeNameMappingCursor?) -> List<DucklakeNameMappingPageEntry>,
): List<DucklakeNameMappingPageEntry> {
    var after: DucklakeNameMappingCursor? = null
    val rows = mutableListOf<DucklakeNameMappingPageEntry>()
    var complete = false
    repeat(32) {
        if (!complete) {
            val page = fetch(after)
            assertThat(page.size).isLessThanOrEqualTo(maxPageSize)
            if (page.isEmpty()) {
                complete = true
            } else {
                val nextCursor = page.last().cursor
                assertThat(nextCursor).isNotEqualTo(after)
                rows.addAll(page)
                after = nextCursor
            }
        }
    }
    assertThat(complete).isTrue()
    return rows
}

private fun drainDeletions(
    c: JdbcDucklakeCatalog,
    tableId: Long,
    startSnapshot: Long,
    endSnapshot: Long,
): List<DucklakeChangeFeedDeletion> {
    var after: DucklakeDeletionCursor? = null
    val rows = mutableListOf<DucklakeChangeFeedDeletion>()
    var complete = false
    repeat(32) {
        if (!complete) {
            val page = c.getDeletionsBetweenPage(tableId, startSnapshot, endSnapshot, after, 10)
            if (page.isEmpty()) {
                complete = true
            } else {
                rows.addAll(page.map { it.deletion })
                after = page.last().cursor
            }
        }
    }
    assertThat(complete).isTrue()
    return rows
}

private fun assertBoundedNameMapSql(statements: List<String>) {
    val mappingQueries = statements.filter { sql ->
        val lower = sql.lowercase(Locale.ENGLISH)
        !lower.contains("information_schema") &&
            !lower.startsWith("select exists (select 1 as one from") &&
            (lower.contains("ducklake_name_mapping") || lower.contains("ducklake_column_mapping"))
    }
    assertThat(mappingQueries).isNotEmpty()
    for (sql in mappingQueries) {
        val lower = sql.lowercase(Locale.ENGLISH)
        assertThat(lower)
            .`as`("name-map queries must not filter active-at end_snapshot: %s", sql)
            .doesNotContain("end_snapshot")
        assertThat(lower)
            .`as`("name-map queries must filter by explicit mapping_id set: %s", sql)
            .containsAnyOf("mapping_id in", "mapping_id\" in", "mapping_id` in")
        assertThat(BOUNDED_NAME_MAP_SQL_LIMIT.containsMatchIn(sql))
            .`as`("name-map queries must enforce an explicit SQL row limit: %s", sql)
            .isTrue()
    }
}

private val BOUNDED_NAME_MAP_SQL_LIMIT = Regex("""\b(limit|fetch next)\b""", RegexOption.IGNORE_CASE)

private fun verifyLegacyReadViewConsistencyAndSessionReuse(
    native: (String) -> List<List<String?>>,
    metadata: (String) -> Unit,
    reader: () -> JdbcDucklakeCatalog,
) {
    native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
    val setup = reader().use { c ->
        val s = c.currentSnapshotId
        val t = c.getTable("main", "t", s)!!
        val cols = c.getTableColumns(t.tableId, s).associateBy { it.columnName }
        GuardTableSetup(s, t.tableId, cols.getValue("id").columnId, cols.getValue("region").columnId)
    }
    val tableId = setup.tableId
    val idColId = setup.idColId
    val regionColId = setup.regionColId

    val headerRaceMappingId = 8101L
    val regularPageRaceMappingId = 8102L
    val partPageRaceMappingId = 8103L
    val reuseSessionMappingId = 8104L
    val multiPageRows = JdbcDucklakeNameMapByIdQueries.NONPAGED_SQL_PAGE_SIZE + 88 // 600 rows -> 2 SQL pages

    metadata(
        "INSERT INTO ducklake_column_mapping(mapping_id,table_id,type) VALUES " +
            "($headerRaceMappingId, $tableId, 'map_by_name'), " +
            "($regularPageRaceMappingId, $tableId, 'map_by_name'), " +
            "($partPageRaceMappingId, $tableId, 'map_by_name'), " +
            "($reuseSessionMappingId, $tableId, 'map_by_name')",
    )
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) VALUES " +
            "($headerRaceMappingId, 1, 'SRC_ID', $idColId, NULL, false), " +
            "($headerRaceMappingId, 2, 'src_region', $regionColId, NULL, true), " +
            "($reuseSessionMappingId, 1, 'REUSE_ID', $idColId, NULL, false), " +
            "($reuseSessionMappingId, 2, 'reuse_region', $regionColId, NULL, true)",
    )
    val regularValues = (1..multiPageRows).joinToString(",") { i ->
        "($regularPageRaceMappingId, $i, 'reg_$i', $i, NULL, false)"
    }
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) VALUES $regularValues",
    )
    val partitionValues = (1..multiPageRows).joinToString(",") { i ->
        "($partPageRaceMappingId, $i, 'part_$i', $i, NULL, true)"
    }
    metadata(
        "INSERT INTO ducklake_name_mapping(mapping_id,column_id,source_name,target_field_id," +
            "parent_column,is_partition) VALUES $partitionValues",
    )

    fun expireMapping(mappingId: Long) {
        metadata("DELETE FROM ducklake_name_mapping WHERE mapping_id = $mappingId")
        metadata("DELETE FROM ducklake_column_mapping WHERE mapping_id = $mappingId")
    }

    reader().use { c ->
        val hook = NameMapSqlHook.attach(c)

        // 1. Concurrent expiry between header (ducklake_column_mapping) and entries (ducklake_name_mapping)
        //    must NEVER produce a phantom empty registered mapping.
        val headerHookFired = AtomicBoolean(false)
        hook.armOnce(
            matches = { sql ->
                val lower = sql.lowercase(Locale.ENGLISH)
                lower.contains("ducklake_column_mapping") && !lower.contains("information_schema")
            },
            action = {
                headerHookFired.set(true)
                expireMapping(headerRaceMappingId)
            },
        )
        val resolved = c.getNameMapsByIds(listOf(headerRaceMappingId))
        assertThat(headerHookFired.get()).isTrue()
        assertThat(resolved.keys).containsExactly(headerRaceMappingId)
        assertThat(resolved.getValue(headerRaceMappingId)).isEqualTo(
            DucklakeResolvedNameMap(
                headerRaceMappingId,
                tableId,
                "map_by_name",
                mapOf(idColId to "SRC_ID"),
                mapOf(regionColId to "src_region"),
            ),
        )
        // Subsequent call observes the committed expiry cleanly.
        assertThat(c.getNameMapsByIds(listOf(headerRaceMappingId))).isEmpty()

        // 2. Concurrent expiry between keyset pages of getNameMaps must NEVER return a partial map.
        val regularPageHookFired = AtomicBoolean(false)
        hook.armOnce(
            matches = { sql ->
                val lower = sql.lowercase(Locale.ENGLISH)
                lower.contains("ducklake_name_mapping") && !lower.contains("information_schema")
            },
            action = {
                regularPageHookFired.set(true)
                expireMapping(regularPageRaceMappingId)
            },
        )
        val regularMap = c.getNameMaps(setOf(regularPageRaceMappingId)).getValue(regularPageRaceMappingId)
        assertThat(regularPageHookFired.get()).isTrue()
        assertThat(regularMap).hasSize(multiPageRows)
        assertThat(regularMap[1L]).isEqualTo("reg_1")
        assertThat(regularMap[multiPageRows.toLong()]).isEqualTo("reg_$multiPageRows")
        assertThat(c.getNameMaps(setOf(regularPageRaceMappingId))).isEmpty()

        // 3. Concurrent expiry between keyset pages of getPartitionNameMaps must NEVER return a partial map.
        val partPageHookFired = AtomicBoolean(false)
        hook.armOnce(
            matches = { sql ->
                val lower = sql.lowercase(Locale.ENGLISH)
                lower.contains("ducklake_name_mapping") && !lower.contains("information_schema")
            },
            action = {
                partPageHookFired.set(true)
                expireMapping(partPageRaceMappingId)
            },
        )
        val partMap = c.getPartitionNameMaps(setOf(partPageRaceMappingId)).getValue(partPageRaceMappingId)
        assertThat(partPageHookFired.get()).isTrue()
        assertThat(partMap).hasSize(multiPageRows)
        assertThat(partMap[1L]).isEqualTo("part_1")
        assertThat(partMap[multiPageRows.toLong()]).isEqualTo("part_$multiPageRows")
        assertThat(c.getPartitionNameMaps(setOf(partPageRaceMappingId))).isEmpty()

        // 4. Inside an existing legacy readSession (with maxCatalogConnections = 1), all three non-paged
        //    lookups reuse the outer session's pinned snapshot without opening a second connection.
        c.readSession(
            Supplier {
                assertThat(c.getNameMapsByIds(listOf(reuseSessionMappingId)).keys)
                    .containsExactly(reuseSessionMappingId)
                expireMapping(reuseSessionMappingId)
                val reused = c.getNameMapsByIds(listOf(reuseSessionMappingId)).getValue(reuseSessionMappingId)
                assertThat(reused.columnNames).containsExactlyEntriesOf(mapOf(idColId to "REUSE_ID"))
                assertThat(reused.partitionNames).containsExactlyEntriesOf(mapOf(regionColId to "reuse_region"))
                assertThat(c.getNameMaps(setOf(reuseSessionMappingId)).getValue(reuseSessionMappingId))
                    .containsExactlyEntriesOf(mapOf(idColId to "REUSE_ID"))
                assertThat(c.getPartitionNameMaps(setOf(reuseSessionMappingId)).getValue(reuseSessionMappingId))
                    .containsExactlyEntriesOf(mapOf(regionColId to "reuse_region"))
            },
        )
        assertThat(c.getNameMapsByIds(listOf(reuseSessionMappingId))).isEmpty()
        assertThat(c.getNameMaps(setOf(reuseSessionMappingId))).isEmpty()
        assertThat(c.getPartitionNameMaps(setOf(reuseSessionMappingId))).isEmpty()
    }
}

private class NameMapSqlHook {
    private data class Armed(val matches: (String) -> Boolean, val action: () -> Unit)

    private val armed = AtomicReference<Armed?>()

    fun armOnce(matches: (String) -> Boolean, action: () -> Unit) {
        armed.set(Armed(matches, action))
    }

    private fun onEnd(sql: String?) {
        val current = armed.get() ?: return
        if (sql != null && current.matches(sql) && armed.compareAndSet(current, null)) {
            current.action()
        }
    }

    companion object {
        private val jooqConfigField =
            JdbcDucklakeCatalog::class.java.getDeclaredField("jooqConfiguration").apply { isAccessible = true }
        private val pooledDslField =
            JdbcDucklakeCatalog::class.java.getDeclaredField("pooledDsl").apply { isAccessible = true }

        fun attach(catalog: JdbcDucklakeCatalog): NameMapSqlHook {
            val hook = NameMapSqlHook()
            val provider = DefaultExecuteListenerProvider(
                object : ExecuteListener {
                    override fun end(ctx: ExecuteContext) {
                        hook.onEnd(ctx.sql())
                    }
                },
            )
            appendProvider(jooqConfigField.get(catalog) as Configuration, provider)
            appendProvider((pooledDslField.get(catalog) as DSLContext).configuration(), provider)
            return hook
        }

        private fun appendProvider(config: Configuration, provider: DefaultExecuteListenerProvider) {
            val existing = config.executeListenerProviders()
            config.set(*existing, provider)
        }
    }
}

private class NameMapSqlTrace {
    private val statements = CopyOnWriteArrayList<String>()

    fun clear() = statements.clear()

    fun snapshot(): List<String> = statements.toList()

    companion object {
        private val jooqConfigField =
            JdbcDucklakeCatalog::class.java.getDeclaredField("jooqConfiguration").apply { isAccessible = true }
        private val pooledDslField =
            JdbcDucklakeCatalog::class.java.getDeclaredField("pooledDsl").apply { isAccessible = true }

        fun attach(catalog: JdbcDucklakeCatalog): NameMapSqlTrace {
            val trace = NameMapSqlTrace()
            val provider = DefaultExecuteListenerProvider(
                object : ExecuteListener {
                    override fun executeStart(ctx: ExecuteContext) {
                        ctx.sql()?.let { trace.statements.add(it) }
                    }
                },
            )
            appendProvider(jooqConfigField.get(catalog) as Configuration, provider)
            appendProvider((pooledDslField.get(catalog) as DSLContext).configuration(), provider)
            return trace
        }

        private fun appendProvider(config: Configuration, provider: DefaultExecuteListenerProvider) {
            val existing = config.executeListenerProviders()
            config.set(*existing, provider)
        }
    }
}
