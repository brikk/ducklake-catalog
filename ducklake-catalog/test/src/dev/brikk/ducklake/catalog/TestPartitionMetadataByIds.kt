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
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Supplier

/**
 * Verifies bounded by-ID partition metadata APIs:
 * - [DucklakeCatalog.getPartitionSpecsByIds]
 * - [DucklakeCatalog.getFilePartitionValuesByFileIds]
 * - [JdbcDucklakeCatalog.getPartitionFieldsByIdsPage] / [DucklakePlanningMetadata.getPartitionFieldsByIdsPage]
 * - [JdbcDucklakeCatalog.getFilePartitionValuesByFileIdsPage] / [DucklakePlanningMetadata.getFilePartitionValuesByFileIdsPage]
 */
internal class TestPartitionMetadataByIds {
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
        fun authoredRetiredSpecsAndFilesResolvePerFileSpecAcrossPageBoundariesAndMissingIds() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER, region VARCHAR, country VARCHAR, tier INTEGER)")
                f.native("CREATE TABLE lake.other(id INTEGER, region VARCHAR)")
                f.reader().use { c ->
                    val snap = c.currentSnapshotId
                    val table = c.getTable("main", "t", snap)!!
                    val other = c.getTable("main", "other", snap)!!
                    val cols = c.getTableColumns(table.tableId, snap).associateBy { it.columnName }
                    val otherCol = c.getTableColumns(other.tableId, snap).single { it.columnName == "region" }
                    val seed = seedAuthoredRetiredFixtures(
                        metadata = f::metadata,
                        tableId = table.tableId,
                        otherTableId = other.tableId,
                        regionColId = cols.getValue("region").columnId,
                        countryColId = cols.getValue("country").columnId,
                        tierColId = cols.getValue("tier").columnId,
                        otherRegionColId = otherCol.columnId,
                        baseSnapshot = snap,
                    )
                    val trace = PartitionSqlTrace.attach(c)
                    verifyAuthoredScenario(c, seed, trace, spec11 = false)
                }
            }
        }

        @Test
        fun guardsControlsTextBudgetsAndCorruptionRejectExplicitly() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
                val (snap, tableId, regionColId) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    val t = c.getTable("main", "t", s)!!
                    Triple(s, t.tableId, c.getTableColumns(t.tableId, s).single { it.columnName == "region" }.columnId)
                }
                val specId = 7101L
                val fileId = 8101L
                seedSingleRetiredFile(f::metadata, tableId, regionColId, specId, fileId, snap)
                verifyCommonGuardsAndCorruption(f::reader, f::metadata, tableId, specId, fileId, spec11 = false)
                // Legacy reader must reject readPlanningMetadata() even inside readSession.
                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            assertThatThrownBy {
                                c.readPlanningMetadata()
                                    .getPartitionFieldsByIdsPage(tableId, listOf(specId), null, 1)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy {
                                c.readPlanningMetadata()
                                    .getFilePartitionValuesByFileIdsPage(tableId, listOf(fileId), null, 1)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        },
                    )
                }
            }
        }
    }

    abstract class LegacyNativeContract(fixture: () -> LegacyWriteFixture) : LegacyContract(fixture) {
        @Test
        fun nativeRetiredFullFileDeletionAndSpecEvolutionResolveStoredRegionAcrossPages() {
            fixture().use { f ->
                val nativeSeed = seedNativePartitionEvolution(f::native) {
                    f.reader().use { c -> c.currentSnapshotId }
                }
                f.reader().use { c ->
                    val trace = PartitionSqlTrace.attach(c)
                    verifyNativePartitionEvolution(c, nativeSeed, trace, spec11 = false)
                }
            }
        }
    }

    abstract class Spec11Contract(protected val fixture: () -> ReadAcceptanceFixture) {
        @Test
        fun authoredRetiredSpecsAndFilesResolvePerFileSpecAcrossPageBoundariesAndMissingIds() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER, region VARCHAR, country VARCHAR, tier INTEGER)")
                f.native("CREATE TABLE lake.other(id INTEGER, region VARCHAR)")
                val setup = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val s = c.currentSnapshotId
                            val t = c.getTable("main", "t", s)!!
                            val o = c.getTable("main", "other", s)!!
                            AuthoredTableSetup(
                                snapshot = s,
                                table = t,
                                other = o,
                                columns = c.getTableColumns(t.tableId, s).associateBy { it.columnName },
                                otherRegion = c.getTableColumns(o.tableId, s).single { it.columnName == "region" },
                            )
                        },
                    )
                }
                val seed = seedAuthoredRetiredFixtures(
                    metadata = f::metadata,
                    tableId = setup.table.tableId,
                    otherTableId = setup.other.tableId,
                    regionColId = setup.columns.getValue("region").columnId,
                    countryColId = setup.columns.getValue("country").columnId,
                    tierColId = setup.columns.getValue("tier").columnId,
                    otherRegionColId = setup.otherRegion.columnId,
                    baseSnapshot = setup.snapshot,
                )
                f.reader().use { c ->
                    val trace = PartitionSqlTrace.attach(c)
                    c.readSession(Supplier { verifyAuthoredScenario(c, seed, trace, spec11 = true) })
                }
            }
        }

        @Test
        fun guardsControlsReadSessionTextBudgetsAndCorruptionRejectExplicitly() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
                val (snap, tableId, regionColId) = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val s = c.currentSnapshotId
                            val t = c.getTable("main", "t", s)!!
                            Triple(
                                s,
                                t.tableId,
                                c.getTableColumns(t.tableId, s).single { it.columnName == "region" }.columnId,
                            )
                        },
                    )
                }
                val specId = 7201L
                val fileId = 8201L
                seedSingleRetiredFile(f::metadata, tableId, regionColId, specId, fileId, snap)

                // Opt-in 1.1 requires readSession on all 4 APIs, even for empty ID lists.
                f.reader().use { c ->
                    for (call in listOf<() -> Any?>(
                        { c.getPartitionSpecsByIds(tableId, emptyList()) },
                        { c.getPartitionSpecsByIds(tableId, listOf(specId)) },
                        { c.getFilePartitionValuesByFileIds(tableId, emptyList()) },
                        { c.getFilePartitionValuesByFileIds(tableId, listOf(fileId)) },
                        { c.getPartitionFieldsByIdsPage(tableId, emptyList(), null, 1) },
                        { c.getFilePartitionValuesByFileIdsPage(tableId, emptyList(), null, 1) },
                        { c.readPlanningMetadata().getPartitionFieldsByIdsPage(tableId, emptyList(), null, 1) },
                        {
                            c.readPlanningMetadata()
                                .getFilePartitionValuesByFileIdsPage(tableId, emptyList(), null, 1)
                        },
                    )) {
                        assertThatThrownBy { call() }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("readSession")
                    }
                }

                verifyCommonGuardsAndCorruption(f::reader, f::metadata, tableId, specId, fileId, spec11 = true)
            }
        }
    }

    abstract class Spec11NativeContract(fixture: () -> ReadAcceptanceFixture) : Spec11Contract(fixture) {
        @Test
        fun nativeRetiredFullFileDeletionAndSpecEvolutionResolveStoredRegionAcrossPages() {
            fixture().use { f ->
                val nativeSeed = seedNativePartitionEvolution(f::native) {
                    f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                }
                f.reader().use { c ->
                    val trace = PartitionSqlTrace.attach(c)
                    c.readSession(Supplier { verifyNativePartitionEvolution(c, nativeSeed, trace, spec11 = true) })
                }
            }
        }
    }

    @Test
    fun smallCdcTargetIsUnaffectedByFiftyThousandUnrelatedActivePartitionFilesLegacyLocal() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            verifyFiftyThousandUnrelatedActiveFiles(f::native, f::metadata, f::reader, spec11 = false)
        }
    }

    @Test
    fun smallCdcTargetIsUnaffectedByFiftyThousandUnrelatedActivePartitionFilesSpec11Local() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            verifyFiftyThousandUnrelatedActiveFiles(f::native, f::metadata, f::reader, spec11 = true)
        }
    }

    @Test
    fun smallCdcTargetIsUnaffectedByFiftyThousandUnrelatedActivePartitionFilesSpec11Postgres() {
        ReadAcceptanceFixture.Postgres().use { f ->
            verifyFiftyThousandUnrelatedActiveFiles(f::native, f::metadata, f::reader, spec11 = true)
        }
    }

    @Test
    fun largeNonPagedIdCollectionsChunkCleanlyAcrossInternalBatchBoundary() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
            val (snap, tableId, regionColId) = f.reader().use { c ->
                c.readSession(
                    Supplier {
                        val s = c.currentSnapshotId
                        val t = c.getTable("main", "t", s)!!
                        val col = c.getTableColumns(t.tableId, s).single { it.columnName == "region" }
                        Triple(s, t.tableId, col.columnId)
                    },
                )
            }
            val count = 600
            val specBase = 20_000L
            val fileBase = 30_000L
            f.metadata(
                "INSERT INTO ducklake_partition_info(partition_id,table_id,begin_snapshot,end_snapshot) " +
                    "SELECT $specBase + i, $tableId, $snap, ${snap + 1} FROM generate_series(1, $count) t(i)",
            )
            f.metadata(
                "INSERT INTO ducklake_partition_column(partition_id,table_id,partition_key_index,column_id,transform) " +
                    "SELECT $specBase + i, $tableId, 0, $regionColId, 'identity' FROM generate_series(1, $count) t(i)",
            )
            f.metadata(
                "INSERT INTO ducklake_data_file(data_file_id,table_id,begin_snapshot,end_snapshot,file_order," +
                    "path,path_is_relative,file_format,record_count,file_size_bytes,footer_size,row_id_start," +
                    "partition_id,encryption_key,mapping_id,partial_max) " +
                    "SELECT $fileBase + i, $tableId, $snap, ${snap + 1}, i, 'batch_' || i || '.parquet', true, " +
                    "'parquet', 1, 100, 10, i, $specBase + i, NULL, NULL, NULL " +
                    "FROM generate_series(1, $count) t(i)",
            )
            f.metadata(
                "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) " +
                    "SELECT $fileBase + i, $tableId, 0, 'r_' || i FROM generate_series(1, $count) t(i)",
            )
            f.reader().use { c ->
                c.readSession(
                    Supplier {
                        val specIds = (1..count).map { specBase + it }.reversed() + 999_999L
                        val fileIds = (1..count).map { fileBase + it }.reversed() + 999_999L
                        val specs = c.getPartitionSpecsByIds(tableId, specIds)
                        assertThat(specs.map { it.partitionId })
                            .containsExactlyElementsOf((1..count).map { specBase + it })
                        val values = c.getFilePartitionValuesByFileIds(tableId, fileIds)
                        assertThat(values.keys)
                            .containsExactlyElementsOf((1..count).map { fileBase + it })
                        assertThat(values.getValue(fileBase + 1).single())
                            .isEqualTo(DucklakeFilePartitionValue(fileBase + 1, 0, "r_1", specBase + 1))
                        assertThat(values.getValue(fileBase + count).single())
                            .isEqualTo(DucklakeFilePartitionValue(fileBase + count, 0, "r_$count", specBase + count))
                    },
                )
            }
        }
    }

    @Test
    fun singleIdExcessRowsDuplicatesAndCumulativeTextBudgetRefuseExplicitlyLegacyLocal() {
        LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            verifySingleIdRowDuplicateAndTextBudgets(f::native, f::metadata, f::reader, spec11 = false)
        }
    }

    @Test
    fun singleIdExcessRowsDuplicatesAndCumulativeTextBudgetRefuseExplicitlySpec11Local() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            verifySingleIdRowDuplicateAndTextBudgets(f::native, f::metadata, f::reader, spec11 = true)
        }
    }

    @Test
    fun singleIdExcessRowsDuplicatesAndCumulativeTextBudgetRefuseExplicitlySpec11Postgres() {
        ReadAcceptanceFixture.Postgres().use { f ->
            verifySingleIdRowDuplicateAndTextBudgets(f::native, f::metadata, f::reader, spec11 = true)
        }
    }
}

private data class AuthoredTableSetup(
    val snapshot: Long,
    val table: DucklakeTable,
    val other: DucklakeTable,
    val columns: Map<String, DucklakeColumn>,
    val otherRegion: DucklakeColumn,
)

private data class TargetScaleSetup(
    val tableId: Long,
    val retiredSpecId: Long,
    val targetFileId: Long,
    val regionColId: Long,
)

private data class NativeEvolutionSeed(
    val spec1Snapshot: Long,
    val spec2Snapshot: Long,
    val delSnapshot: Long,
    val headSnapshot: Long,
)

private data class AuthoredSeed(
    val tableId: Long,
    val otherTableId: Long,
    val regionColId: Long,
    val countryColId: Long,
    val tierColId: Long,
    val retiredSpec1Id: Long,
    val retiredSpec2Id: Long,
    val otherSpecId: Long,
    val retiredFile1Id: Long,
    val retiredNullFileId: Long,
    val activeSpec2FileId: Long,
    val unpartitionedFileId: Long,
    val otherFileId: Long,
    val headSnapshot: Long,
)

private fun verifyFiftyThousandUnrelatedActiveFiles(
    native: (String) -> List<List<String?>>,
    metadata: (String) -> Unit,
    reader: () -> JdbcDucklakeCatalog,
    spec11: Boolean,
) {
    native(
        "CALL lake.set_option('data_inlining_row_limit', 0); " +
            "CREATE TABLE lake.t(id INTEGER, region VARCHAR, country VARCHAR); " +
            "ALTER TABLE lake.t SET PARTITIONED BY (region); " +
            "INSERT INTO lake.t VALUES (1, 'us-east', 'US')",
    )
    val afterInsert = reader().use { c -> runInView(c, spec11) { c.currentSnapshotId } }
    val setup = reader().use { c ->
        runInView(c, spec11) {
            val t = c.getTable("main", "t", afterInsert)!!
            val spec = c.getPartitionSpecs(t.tableId, afterInsert).single()
            val file = c.getDataFiles(t.tableId, afterInsert).single()
            val col = c.getTableColumns(t.tableId, afterInsert).single { it.columnName == "region" }
            TargetScaleSetup(t.tableId, spec.partitionId, file.dataFileId, col.columnId)
        }
    }
    // Evolve partition spec (retiring retiredSpecId) and retire targetFileId via full-file deletion.
    native("ALTER TABLE lake.t SET PARTITIONED BY (country)")
    native("DELETE FROM lake.t WHERE id = 1")
    val delSnapshot = reader().use { c -> runInView(c, spec11) { c.currentSnapshotId } }
    val activeSpecId = reader().use { c ->
        runInView(c, spec11) { c.getPartitionSpecs(setup.tableId, delSnapshot).single().partitionId }
    }
    assertThat(activeSpecId).isNotEqualTo(setup.retiredSpecId)

    // Seed 50,000 unrelated active partitioned files in the SAME table under activeSpecId,
    // including one unrelated active file with an oversized 16385-char partition value that would
    // break a bounded snapshot scan if touched.
    val unrelatedBase = 500_000L
    val count = 50_000
    metadata(
        "INSERT INTO ducklake_data_file(data_file_id,table_id,begin_snapshot,end_snapshot,file_order," +
            "path,path_is_relative,file_format,record_count,file_size_bytes,footer_size,row_id_start," +
            "partition_id,encryption_key,mapping_id,partial_max) " +
            "SELECT $unrelatedBase + i, ${setup.tableId}, $delSnapshot, NULL, i, 'unrelated_' || i || '.parquet', true, " +
            "'parquet', 1, 100, 10, 1000 + i, $activeSpecId, NULL, NULL, NULL " +
            "FROM generate_series(1, $count) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) " +
            "SELECT $unrelatedBase + i, ${setup.tableId}, 0, 'country_' || (i % 100) " +
            "FROM generate_series(1, $count) AS gs(i)",
    )
    metadata(
        "UPDATE ducklake_file_partition_value SET partition_value = '${"z".repeat(16385)}' " +
            "WHERE data_file_id = ${unrelatedBase + 1} AND table_id = ${setup.tableId}",
    )

    reader().use { c ->
        val trace = PartitionSqlTrace.attach(c)
        runInView(c, spec11) {
            val head = c.currentSnapshotId
            val deletions = if (spec11) {
                drainDeletions(c, setup.tableId, delSnapshot, delSnapshot)
            } else {
                c.getDeletionsBetween(setup.tableId, delSnapshot, delSnapshot)
            }
            val retiredDeletion = deletions.single { it.fullFileDelete }
            assertThat(retiredDeletion.dataFileId).isEqualTo(setup.targetFileId)

            // Old snapshot-active spec query drops retiredSpecId at head.
            assertThat(c.getPartitionSpecs(setup.tableId, head).map { it.partitionId }).containsExactly(activeSpecId)

            trace.clear()
            val byFile = c.getFilePartitionValuesByFileIds(setup.tableId, listOf(setup.targetFileId))
            val pagedValues = drainFilePartitionValues { after ->
                c.getFilePartitionValuesByFileIdsPage(setup.tableId, listOf(setup.targetFileId), after, 1)
            }
            val targetPartitionIds = byFile.values.flatten().mapNotNull { it.partitionId }.distinct()
            assertThat(targetPartitionIds).containsExactly(setup.retiredSpecId)

            val specsById = c.getPartitionSpecsByIds(setup.tableId, targetPartitionIds)
            val pagedFields = drainPartitionFields { after ->
                c.getPartitionFieldsByIdsPage(setup.tableId, targetPartitionIds, after, 1)
            }
            assertByIdStatementsWithoutActiveSnapshotScan(trace.snapshot())

            val expectedValue = DucklakeFilePartitionValue(setup.targetFileId, 0, "us-east", setup.retiredSpecId)
            assertThat(byFile).containsExactlyEntriesOf(mapOf(setup.targetFileId to listOf(expectedValue)))
            assertThat(pagedValues).containsExactly(expectedValue)
            assertThat(specsById).containsExactly(
                DucklakePartitionSpec(
                    setup.retiredSpecId,
                    setup.tableId,
                    listOf(DucklakePartitionField(0, setup.regionColId, DucklakePartitionTransform.IDENTITY, null)),
                ),
            )
            assertThat(pagedFields.map { it.field }).containsExactlyElementsOf(specsById.single().fields)
            assertThat(pagedFields.single().cursor).isEqualTo(DucklakePartitionFieldCursor(setup.retiredSpecId, 0))

            if (spec11) {
                val planning = c.readPlanningMetadata()
                assertThat(
                    drainFilePartitionValues { after ->
                        planning.getFilePartitionValuesByFileIdsPage(setup.tableId, listOf(setup.targetFileId), after, 1)
                    },
                ).containsExactly(expectedValue)
                assertThat(
                    drainPartitionFields { after ->
                        planning.getPartitionFieldsByIdsPage(setup.tableId, targetPartitionIds, after, 1)
                    },
                ).containsExactlyElementsOf(pagedFields)
            }
        }
    }
}

private fun seedNativePartitionEvolution(
    native: (String) -> List<List<String?>>,
    head: () -> Long,
): NativeEvolutionSeed {
    native(
        "CALL lake.set_option('data_inlining_row_limit', 0); " +
            "CREATE TABLE lake.t(id INTEGER, region VARCHAR, country VARCHAR, tier INTEGER); " +
            "ALTER TABLE lake.t SET PARTITIONED BY (region, tier); " +
            "INSERT INTO lake.t VALUES (1, 'us-east', 'US', 10), (2, NULL, 'US', 20), (3, 'NULL', 'US', 30); " +
            "CREATE TABLE lake.other(id INTEGER, region VARCHAR); " +
            "ALTER TABLE lake.other SET PARTITIONED BY (region); " +
            "INSERT INTO lake.other VALUES (100, 'other-reg')",
    )
    val spec1Snap = head()
    // Spec 2 reuses partition_key_index 0 and 1 for (country, region) instead of (region, tier).
    native(
        "ALTER TABLE lake.t SET PARTITIONED BY (country, region); " +
            "INSERT INTO lake.t VALUES (4, 'eu-west', 'DE', 40)",
    )
    val spec2Snap = head()
    // Full-file deletion of the us-east file written under retired Spec 1.
    native("DELETE FROM lake.t WHERE id = 1")
    val delSnap = head()
    // Retire Spec 2 as well and add an unpartitioned file (partition_id IS NULL).
    native(
        "ALTER TABLE lake.t RESET PARTITIONED BY; " +
            "INSERT INTO lake.t VALUES (5, 'ap-south', 'IN', 50)",
    )
    val headSnap = head()
    return NativeEvolutionSeed(spec1Snap, spec2Snap, delSnap, headSnap)
}

private fun verifyNativePartitionEvolution(
    c: JdbcDucklakeCatalog,
    seed: NativeEvolutionSeed,
    trace: PartitionSqlTrace,
    spec11: Boolean,
) {
    val table = c.getTable("main", "t", seed.headSnapshot)!!
    val other = c.getTable("main", "other", seed.headSnapshot)!!
    val cols = c.getTableColumns(table.tableId, seed.headSnapshot).associateBy { it.columnName }
    val regionColId = cols.getValue("region").columnId
    val countryColId = cols.getValue("country").columnId
    val tierColId = cols.getValue("tier").columnId

    val spec1 = c.getPartitionSpecs(table.tableId, seed.spec1Snapshot).single()
    val spec2 = c.getPartitionSpecs(table.tableId, seed.spec2Snapshot).single()
    val otherSpec = c.getPartitionSpecs(other.tableId, seed.headSnapshot).single()
    val otherFile = c.getDataFiles(other.tableId, seed.headSnapshot).single()

    val filesAtSpec1 = c.getDataFiles(table.tableId, seed.spec1Snapshot)
    val filesAtSpec2 = c.getDataFiles(table.tableId, seed.spec2Snapshot)
    val filesAtHead = c.getDataFiles(table.tableId, seed.headSnapshot)
    val spec2File = filesAtSpec2.single { it.partitionId == spec2.partitionId }
    val unpartitionedFile = filesAtHead.single { it.partitionId == null }

    // Resolve the retired deleted file directly from the CDC deletion feed's dataFileId.
    val deletions = if (spec11) {
        drainDeletions(c, table.tableId, seed.delSnapshot, seed.delSnapshot)
    } else {
        c.getDeletionsBetween(table.tableId, seed.delSnapshot, seed.delSnapshot)
    }
    val retiredDeletion = deletions.single { it.fullFileDelete }
    val retiredFileId = retiredDeletion.dataFileId!!
    assertThat(filesAtSpec1.map { it.dataFileId }).contains(retiredFileId)
    assertThat(filesAtHead.map { it.dataFileId }).doesNotContain(retiredFileId)

    // Positive control: snapshot-active APIs at head drop BOTH retired specs and the retired file.
    assertThat(c.getPartitionSpecs(table.tableId, seed.headSnapshot)).isEmpty()
    assertThat(c.getFilePartitionValues(table.tableId, seed.headSnapshot)).doesNotContainKey(retiredFileId)

    val allTargetFileIds = filesAtSpec1.map { it.dataFileId } + spec2File.dataFileId
    val queryFileIds = listOf(retiredFileId, unpartitionedFile.dataFileId, otherFile.dataFileId, 999_999L) +
        allTargetFileIds + retiredFileId
    val querySpecIds = listOf(spec2.partitionId, otherSpec.partitionId, 999_999L, spec1.partitionId, spec1.partitionId)

    trace.clear()
    val valuesByFile = c.getFilePartitionValuesByFileIds(table.tableId, queryFileIds)
    val specsById = c.getPartitionSpecsByIds(table.tableId, querySpecIds)
    val pagedValuesLimit1 = drainFilePartitionValues { after ->
        c.getFilePartitionValuesByFileIdsPage(table.tableId, queryFileIds, after, 1)
    }
    val pagedValuesLimit2 = drainFilePartitionValues(maxPageSize = 2) { after ->
        c.getFilePartitionValuesByFileIdsPage(table.tableId, queryFileIds, after, 2)
    }
    val pagedFieldsLimit1 = drainPartitionFields { after ->
        c.getPartitionFieldsByIdsPage(table.tableId, querySpecIds, after, 1)
    }
    val pagedFieldsLimit2 = drainPartitionFields(maxPageSize = 2) { after ->
        c.getPartitionFieldsByIdsPage(table.tableId, querySpecIds, after, 2)
    }
    assertByIdStatementsWithoutActiveSnapshotScan(trace.snapshot())

    // Exact file keys: retired + active partitioned files only; unpartitioned, foreign, missing omitted.
    assertThat(valuesByFile.keys).containsExactlyElementsOf(allTargetFileIds.sorted())
    assertThat(valuesByFile).doesNotContainKeys(unpartitionedFile.dataFileId, otherFile.dataFileId, 999_999L)

    // Exact specs: both retired specs in ascending partitionId order, foreign & missing omitted.
    assertThat(specsById.map { it.partitionId })
        .containsExactlyElementsOf(listOf(spec1.partitionId, spec2.partitionId).sorted())
    val specMap = specsById.associateBy { it.partitionId }
    assertThat(specMap.getValue(spec1.partitionId).fields).containsExactly(
        DucklakePartitionField(0, regionColId, DucklakePartitionTransform.IDENTITY, null),
        DucklakePartitionField(1, tierColId, DucklakePartitionTransform.IDENTITY, null),
    )
    assertThat(specMap.getValue(spec2.partitionId).fields).containsExactly(
        DucklakePartitionField(0, countryColId, DucklakePartitionTransform.IDENTITY, null),
        DucklakePartitionField(1, regionColId, DucklakePartitionTransform.IDENTITY, null),
    )

    // Resolve per-file partition columns using each file's own partitionId + specMap, even though
    // spec1 and spec2 share partition_key_index 0 and 1!
    val resolvedByFile = valuesByFile.mapValues { (_, entries) ->
        entries.associate { entry ->
            val spec = specMap.getValue(entry.partitionId!!)
            val field = spec.fields.single { it.partitionKeyIndex == entry.partitionKeyIndex }
            field.columnId to entry.partitionValue
        }
    }
    assertThat(resolvedByFile.getValue(retiredFileId))
        .containsExactlyInAnyOrderEntriesOf(mapOf(regionColId to "us-east", tierColId to "10"))
    assertThat(resolvedByFile.getValue(spec2File.dataFileId))
        .containsExactlyInAnyOrderEntriesOf(mapOf(countryColId to "DE", regionColId to "eu-west"))
    val remainingSpec1 = (filesAtSpec1.map { it.dataFileId } - retiredFileId).map { resolvedByFile.getValue(it) }
    assertThat(remainingSpec1).containsExactlyInAnyOrder(
        mapOf(regionColId to null, tierColId to "20"),
        mapOf(regionColId to "NULL", tierColId to "30"),
    )

    // Paged outputs match non-paged outputs across both limit=1 and limit=2 page boundaries.
    val flattenedValues = valuesByFile.values.flatten()
    assertThat(pagedValuesLimit1).containsExactlyElementsOf(flattenedValues)
    assertThat(pagedValuesLimit2).containsExactlyElementsOf(flattenedValues)

    val expectedFieldEntries = specsById.flatMap { spec ->
        spec.fields.map { field ->
            DucklakePartitionFieldPageEntry(
                DucklakePartitionFieldCursor(spec.partitionId, field.partitionKeyIndex),
                table.tableId,
                field,
            )
        }
    }
    assertThat(pagedFieldsLimit1).containsExactlyElementsOf(expectedFieldEntries)
    assertThat(pagedFieldsLimit2).containsExactlyElementsOf(expectedFieldEntries)

    if (spec11) {
        val planning = c.readPlanningMetadata()
        assertThat(
            drainFilePartitionValues { after ->
                planning.getFilePartitionValuesByFileIdsPage(table.tableId, queryFileIds, after, 1)
            },
        ).containsExactlyElementsOf(flattenedValues)
        assertThat(
            drainPartitionFields { after ->
                planning.getPartitionFieldsByIdsPage(table.tableId, querySpecIds, after, 1)
            },
        ).containsExactlyElementsOf(expectedFieldEntries)
    }
}

private fun seedAuthoredRetiredFixtures(
    metadata: (String) -> Unit,
    tableId: Long,
    otherTableId: Long,
    regionColId: Long,
    countryColId: Long,
    tierColId: Long,
    otherRegionColId: Long,
    baseSnapshot: Long,
): AuthoredSeed {
    val retiredSpec1 = 5001L
    val retiredSpec2 = 5002L
    val otherSpec = 5003L
    val retiredFile1 = 6001L
    val retiredNullFile = 6002L
    val activeSpec2File = 6003L
    val unpartitionedFile = 6004L
    val otherFile = 6005L
    val retireSnap = baseSnapshot + 1
    val headSnap = baseSnapshot + 2

    for (snap in listOf(retireSnap, headSnap)) {
        metadata(
            "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
                "SELECT $snap, snapshot_time, schema_version, next_catalog_id + 100, next_file_id + 100 " +
                "FROM ducklake_snapshot WHERE snapshot_id = $baseSnapshot",
        )
    }
    metadata(
        "INSERT INTO ducklake_partition_info(partition_id,table_id,begin_snapshot,end_snapshot) VALUES " +
            "($retiredSpec1, $tableId, $baseSnapshot, $retireSnap), " +
            "($retiredSpec2, $tableId, $retireSnap, $headSnap), " +
            "($otherSpec, $otherTableId, $baseSnapshot, NULL)",
    )
    metadata(
        "INSERT INTO ducklake_partition_column(partition_id,table_id,partition_key_index,column_id,transform) VALUES " +
            "($retiredSpec1, $tableId, 0, $regionColId, 'identity'), " +
            "($retiredSpec1, $tableId, 1, $tierColId, 'bucket(8)'), " +
            "($retiredSpec2, $tableId, 0, $countryColId, 'identity'), " +
            "($retiredSpec2, $tableId, 1, $regionColId, 'identity'), " +
            "($otherSpec, $otherTableId, 0, $otherRegionColId, 'identity')",
    )
    metadata(
        "INSERT INTO ducklake_data_file(data_file_id,table_id,begin_snapshot,end_snapshot,file_order," +
            "path,path_is_relative,file_format,record_count,file_size_bytes,footer_size,row_id_start," +
            "partition_id,encryption_key,mapping_id,partial_max) VALUES " +
            "($retiredFile1, $tableId, $baseSnapshot, $retireSnap, 1, 'f1.parquet', true, 'parquet', 10, 100, 10, 0, $retiredSpec1, NULL, NULL, NULL), " +
            "($retiredNullFile, $tableId, $baseSnapshot, $retireSnap, 2, 'f2.parquet', true, 'parquet', 5, 100, 10, 10, $retiredSpec1, NULL, NULL, NULL), " +
            "($activeSpec2File, $tableId, $retireSnap, NULL, 3, 'f3.parquet', true, 'parquet', 8, 100, 10, 15, $retiredSpec2, NULL, NULL, NULL), " +
            "($unpartitionedFile, $tableId, $headSnap, NULL, 4, 'f4.parquet', true, 'parquet', 3, 100, 10, 23, NULL, NULL, NULL, NULL), " +
            "($otherFile, $otherTableId, $baseSnapshot, NULL, 1, 'o1.parquet', true, 'parquet', 2, 100, 10, 0, $otherSpec, NULL, NULL, NULL)",
    )
    metadata(
        "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) VALUES " +
            "($retiredFile1, $tableId, 0, 'us-east'), " +
            "($retiredFile1, $tableId, 1, '3'), " +
            "($retiredNullFile, $tableId, 0, NULL), " +
            "($retiredNullFile, $tableId, 1, ''), " +
            "($activeSpec2File, $tableId, 0, 'DE'), " +
            "($activeSpec2File, $tableId, 1, 'NULL'), " +
            "($otherFile, $otherTableId, 0, 'other-reg')",
    )
    return AuthoredSeed(
        tableId = tableId,
        otherTableId = otherTableId,
        regionColId = regionColId,
        countryColId = countryColId,
        tierColId = tierColId,
        retiredSpec1Id = retiredSpec1,
        retiredSpec2Id = retiredSpec2,
        otherSpecId = otherSpec,
        retiredFile1Id = retiredFile1,
        retiredNullFileId = retiredNullFile,
        activeSpec2FileId = activeSpec2File,
        unpartitionedFileId = unpartitionedFile,
        otherFileId = otherFile,
        headSnapshot = headSnap,
    )
}

private fun verifyAuthoredScenario(
    c: JdbcDucklakeCatalog,
    seed: AuthoredSeed,
    trace: PartitionSqlTrace,
    spec11: Boolean,
) {
    // Positive control: existing active-at snapshot APIs omit retired specs and retired files.
    assertThat(c.getPartitionSpecs(seed.tableId, seed.headSnapshot)).isEmpty()
    assertThat(c.getFilePartitionValues(seed.tableId, seed.headSnapshot).keys)
        .containsExactly(seed.activeSpec2FileId)

    val requestedFiles = listOf(
        seed.activeSpec2FileId,
        seed.otherFileId,
        999_999L,
        seed.retiredFile1Id,
        seed.unpartitionedFileId,
        seed.retiredNullFileId,
        seed.retiredFile1Id,
    )
    val requestedSpecs = listOf(
        seed.retiredSpec2Id,
        seed.otherSpecId,
        999_999L,
        seed.retiredSpec1Id,
        seed.retiredSpec1Id,
    )

    trace.clear()
    val byFile = c.getFilePartitionValuesByFileIds(seed.tableId, requestedFiles)
    val specs = c.getPartitionSpecsByIds(seed.tableId, requestedSpecs)
    val pagedValues1 = drainFilePartitionValues { after ->
        c.getFilePartitionValuesByFileIdsPage(seed.tableId, requestedFiles, after, 1)
    }
    val pagedValues2 = drainFilePartitionValues(maxPageSize = 2) { after ->
        c.getFilePartitionValuesByFileIdsPage(seed.tableId, requestedFiles, after, 2)
    }
    val pagedFields1 = drainPartitionFields { after ->
        c.getPartitionFieldsByIdsPage(seed.tableId, requestedSpecs, after, 1)
    }
    val pagedFields2 = drainPartitionFields(maxPageSize = 2) { after ->
        c.getPartitionFieldsByIdsPage(seed.tableId, requestedSpecs, after, 2)
    }
    assertByIdStatementsWithoutActiveSnapshotScan(trace.snapshot())

    val expectedValues = listOf(
        DucklakeFilePartitionValue(seed.retiredFile1Id, 0, "us-east", seed.retiredSpec1Id),
        DucklakeFilePartitionValue(seed.retiredFile1Id, 1, "3", seed.retiredSpec1Id),
        DucklakeFilePartitionValue(seed.retiredNullFileId, 0, null, seed.retiredSpec1Id),
        DucklakeFilePartitionValue(seed.retiredNullFileId, 1, "", seed.retiredSpec1Id),
        DucklakeFilePartitionValue(seed.activeSpec2FileId, 0, "DE", seed.retiredSpec2Id),
        DucklakeFilePartitionValue(seed.activeSpec2FileId, 1, "NULL", seed.retiredSpec2Id),
    )
    assertThat(byFile.keys)
        .containsExactly(seed.retiredFile1Id, seed.retiredNullFileId, seed.activeSpec2FileId)
    assertThat(byFile.values.flatten()).containsExactlyElementsOf(expectedValues)
    assertThat(pagedValues1).containsExactlyElementsOf(expectedValues)
    assertThat(pagedValues2).containsExactlyElementsOf(expectedValues)

    val expectedSpecs = listOf(
        DucklakePartitionSpec(
            seed.retiredSpec1Id,
            seed.tableId,
            listOf(
                DucklakePartitionField(0, seed.regionColId, DucklakePartitionTransform.IDENTITY, null),
                DucklakePartitionField(1, seed.tierColId, DucklakePartitionTransform.BUCKET, 8),
            ),
        ),
        DucklakePartitionSpec(
            seed.retiredSpec2Id,
            seed.tableId,
            listOf(
                DucklakePartitionField(0, seed.countryColId, DucklakePartitionTransform.IDENTITY, null),
                DucklakePartitionField(1, seed.regionColId, DucklakePartitionTransform.IDENTITY, null),
            ),
        ),
    )
    assertThat(specs).containsExactlyElementsOf(expectedSpecs)
    val expectedFieldEntries = expectedSpecs.flatMap { spec ->
        spec.fields.map { field ->
            DucklakePartitionFieldPageEntry(
                DucklakePartitionFieldCursor(spec.partitionId, field.partitionKeyIndex),
                seed.tableId,
                field,
            )
        }
    }
    assertThat(pagedFields1).containsExactlyElementsOf(expectedFieldEntries)
    assertThat(pagedFields2).containsExactlyElementsOf(expectedFieldEntries)

    // Missing-only IDs return empty cleanly.
    assertThat(c.getPartitionSpecsByIds(seed.tableId, listOf(999_999L, seed.otherSpecId))).isEmpty()
    assertThat(
        c.getFilePartitionValuesByFileIds(
            seed.tableId,
            listOf(999_999L, seed.otherFileId, seed.unpartitionedFileId),
        ),
    ).isEmpty()
    assertThat(c.getPartitionFieldsByIdsPage(seed.tableId, listOf(999_999L, seed.otherSpecId), null, 1)).isEmpty()
    assertThat(
        c.getFilePartitionValuesByFileIdsPage(
            seed.tableId,
            listOf(999_999L, seed.otherFileId, seed.unpartitionedFileId),
            null,
            1,
        ),
    ).isEmpty()

    // Empty IDs return empty cleanly.
    assertThat(c.getPartitionSpecsByIds(seed.tableId, emptyList())).isEmpty()
    assertThat(c.getFilePartitionValuesByFileIds(seed.tableId, emptyList())).isEmpty()
    assertThat(c.getPartitionFieldsByIdsPage(seed.tableId, emptyList(), null, 1)).isEmpty()
    assertThat(c.getFilePartitionValuesByFileIdsPage(seed.tableId, emptyList(), null, 1)).isEmpty()

    if (spec11) {
        val planning = c.readPlanningMetadata()
        assertThat(
            drainFilePartitionValues { after ->
                planning.getFilePartitionValuesByFileIdsPage(seed.tableId, requestedFiles, after, 1)
            },
        ).containsExactlyElementsOf(expectedValues)
        assertThat(
            drainPartitionFields { after ->
                planning.getPartitionFieldsByIdsPage(seed.tableId, requestedSpecs, after, 1)
            },
        ).containsExactlyElementsOf(expectedFieldEntries)
    }
}

private fun seedSingleRetiredFile(
    metadata: (String) -> Unit,
    tableId: Long,
    regionColId: Long,
    specId: Long,
    fileId: Long,
    baseSnapshot: Long,
) {
    val retireSnap = baseSnapshot + 1
    metadata(
        "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
            "SELECT $retireSnap, snapshot_time, schema_version, next_catalog_id + 10, next_file_id + 10 " +
            "FROM ducklake_snapshot WHERE snapshot_id = $baseSnapshot",
    )
    metadata(
        "INSERT INTO ducklake_partition_info(partition_id,table_id,begin_snapshot,end_snapshot) " +
            "VALUES ($specId, $tableId, $baseSnapshot, $retireSnap)",
    )
    metadata(
        "INSERT INTO ducklake_partition_column(partition_id,table_id,partition_key_index,column_id,transform) " +
            "VALUES ($specId, $tableId, 0, $regionColId, 'identity')",
    )
    metadata(
        "INSERT INTO ducklake_data_file(data_file_id,table_id,begin_snapshot,end_snapshot,file_order," +
            "path,path_is_relative,file_format,record_count,file_size_bytes,footer_size,row_id_start," +
            "partition_id,encryption_key,mapping_id,partial_max) " +
            "VALUES ($fileId, $tableId, $baseSnapshot, $retireSnap, 1, 'guard.parquet', true, 'parquet', " +
            "1, 100, 10, 0, $specId, NULL, NULL, NULL)",
    )
    metadata(
        "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) " +
            "VALUES ($fileId, $tableId, 0, 'us-east')",
    )
}

private fun verifyCommonGuardsAndCorruption(
    reader: () -> JdbcDucklakeCatalog,
    metadata: (String) -> Unit,
    tableId: Long,
    specId: Long,
    fileId: Long,
    spec11: Boolean,
) {
    // 1. Argument validation
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getPartitionSpecsByIds(-1, listOf(specId)) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getPartitionSpecsByIds(tableId, listOf(-1)) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIds(-1, listOf(fileId)) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIds(tableId, listOf(-1)) }
                .isInstanceOf(IllegalArgumentException::class.java)

            for (badLimit in listOf(0, -1, 1025)) {
                assertThatThrownBy { catalog.getPartitionFieldsByIdsPage(tableId, listOf(specId), null, badLimit) }
                    .isInstanceOf(IllegalArgumentException::class.java)
                assertThatThrownBy {
                    catalog.getFilePartitionValuesByFileIdsPage(tableId, listOf(fileId), null, badLimit)
                }.isInstanceOf(IllegalArgumentException::class.java)
            }
            assertThatThrownBy { catalog.getPartitionFieldsByIdsPage(-1, listOf(specId), null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getPartitionFieldsByIdsPage(tableId, List(1025) { 0L }, null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getPartitionFieldsByIdsPage(tableId, listOf(-1L), null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy {
                catalog.getPartitionFieldsByIdsPage(tableId, listOf(specId), DucklakePartitionFieldCursor(-1, 0), 1)
            }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy {
                catalog.getPartitionFieldsByIdsPage(tableId, listOf(specId), DucklakePartitionFieldCursor(0, -1), 1)
            }.isInstanceOf(IllegalArgumentException::class.java)

            assertThatThrownBy { catalog.getFilePartitionValuesByFileIdsPage(-1, listOf(fileId), null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIdsPage(tableId, List(1025) { 0L }, null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIdsPage(tableId, listOf(-1L), null, 1) }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy {
                catalog.getFilePartitionValuesByFileIdsPage(
                    tableId,
                    listOf(fileId),
                    DucklakeFilePartitionCursor(-1, 0),
                    1,
                )
            }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy {
                catalog.getFilePartitionValuesByFileIdsPage(
                    tableId,
                    listOf(fileId),
                    DucklakeFilePartitionCursor(0, -1),
                    1,
                )
            }.isInstanceOf(IllegalArgumentException::class.java)
        }

        // 2. Cancelled readSessionControl fails before issuing any SQL
        val trace = PartitionSqlTrace.attach(catalog)
        for (call in listOf<(JdbcDucklakeCatalog) -> Any?>(
            { it.getPartitionSpecsByIds(tableId, listOf(specId)) },
            { it.getFilePartitionValuesByFileIds(tableId, listOf(fileId)) },
            { it.getPartitionFieldsByIdsPage(tableId, listOf(specId), null, 1) },
            { it.getFilePartitionValuesByFileIdsPage(tableId, listOf(fileId), null, 1) },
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

    // 3. Aggregate per-page text budget (16370 chars rejected at limit=1024, accepted at limit=1)
    val wideValue = "w".repeat(16370)
    metadata(
        "UPDATE ducklake_file_partition_value SET partition_value = '$wideValue' " +
            "WHERE data_file_id = $fileId AND table_id = $tableId",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIdsPage(tableId, listOf(fileId), null, 1024) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
            val single = catalog.getFilePartitionValuesByFileIdsPage(tableId, listOf(fileId), null, 1).single()
            assertThat(single.partitionValue).isEqualTo(wideValue)
            assertThat(single.partitionId).isEqualTo(specId)
        }
    }

    // 4. Per-cell text budget (16385 chars rejected even at limit=1 and on non-paged, never truncated)
    metadata(
        "UPDATE ducklake_file_partition_value SET partition_value = '${"x".repeat(16385)}' " +
            "WHERE data_file_id = $fileId AND table_id = $tableId",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIdsPage(tableId, listOf(fileId), null, 1) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIds(tableId, listOf(fileId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
        }
    }
    metadata(
        "UPDATE ducklake_file_partition_value SET partition_value = 'us-east' " +
            "WHERE data_file_id = $fileId AND table_id = $tableId",
    )

    // 5. Oversized partition transform rejected without truncation on both paged and non-paged
    metadata(
        "UPDATE ducklake_partition_column SET transform = '${"t".repeat(16385)}' " +
            "WHERE partition_id = $specId AND table_id = $tableId",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getPartitionFieldsByIdsPage(tableId, listOf(specId), null, 1) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
            assertThatThrownBy { catalog.getPartitionSpecsByIds(tableId, listOf(specId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("text")
        }
    }
    metadata(
        "UPDATE ducklake_partition_column SET transform = 'identity' " +
            "WHERE partition_id = $specId AND table_id = $tableId",
    )

    // 6. Corrupt NULL partition_id on a file that has ducklake_file_partition_value rows fails closed
    metadata("UPDATE ducklake_data_file SET partition_id = NULL WHERE data_file_id = $fileId")
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIdsPage(tableId, listOf(fileId), null, 1) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIds(tableId, listOf(fileId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
        }
    }
    metadata("UPDATE ducklake_data_file SET partition_id = $specId WHERE data_file_id = $fileId")

    // 7. Duplicate file partition key at SQL lookahead boundary fails closed on both paged and non-paged
    metadata(
        "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) " +
            "VALUES ($fileId, $tableId, 0, 'dup')",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIdsPage(tableId, listOf(fileId), null, 1) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
            assertThatThrownBy { catalog.getFilePartitionValuesByFileIds(tableId, listOf(fileId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
        }
    }
    metadata("DELETE FROM ducklake_file_partition_value WHERE data_file_id = $fileId AND partition_value = 'dup'")

    // 8. Duplicate partition field key at SQL lookahead boundary fails closed on both paged and non-paged
    metadata(
        "INSERT INTO ducklake_partition_column(partition_id,table_id,partition_key_index,column_id,transform) " +
            "SELECT $specId, $tableId, 0, column_id, 'identity' FROM ducklake_partition_column " +
            "WHERE partition_id = $specId AND table_id = $tableId LIMIT 1",
    )
    reader().use { catalog ->
        runInView(catalog, spec11) {
            assertThatThrownBy { catalog.getPartitionFieldsByIdsPage(tableId, listOf(specId), null, 1) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
            assertThatThrownBy { catalog.getPartitionSpecsByIds(tableId, listOf(specId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
        }
    }
}

private fun <T> runInView(c: JdbcDucklakeCatalog, spec11: Boolean, action: () -> T): T =
    if (spec11) c.readSession(Supplier { action() }) else action()

private fun drainFilePartitionValues(
    maxPageSize: Int = 1,
    fetch: (DucklakeFilePartitionCursor?) -> List<DucklakeFilePartitionValue>,
): List<DucklakeFilePartitionValue> {
    var after: DucklakeFilePartitionCursor? = null
    val rows = mutableListOf<DucklakeFilePartitionValue>()
    var complete = false
    repeat(32) {
        if (!complete) {
            val page = fetch(after)
            assertThat(page.size).isLessThanOrEqualTo(maxPageSize)
            if (page.isEmpty()) {
                complete = true
            } else {
                val last = page.last()
                val nextCursor = DucklakeFilePartitionCursor(last.dataFileId, last.partitionKeyIndex)
                assertThat(nextCursor).isNotEqualTo(after)
                rows.addAll(page)
                after = nextCursor
            }
        }
    }
    assertThat(complete).isTrue()
    return rows
}

private fun drainPartitionFields(
    maxPageSize: Int = 1,
    fetch: (DucklakePartitionFieldCursor?) -> List<DucklakePartitionFieldPageEntry>,
): List<DucklakePartitionFieldPageEntry> {
    var after: DucklakePartitionFieldCursor? = null
    val rows = mutableListOf<DucklakePartitionFieldPageEntry>()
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

private fun assertByIdStatementsWithoutActiveSnapshotScan(statements: List<String>) {
    val partitionQueries = statements.filter { sql ->
        val lower = sql.lowercase(Locale.ENGLISH)
        !lower.contains("information_schema") &&
            (lower.contains("ducklake_file_partition_value") || lower.contains("ducklake_partition_info"))
    }
    assertThat(partitionQueries).isNotEmpty()
    for (sql in partitionQueries) {
        val lower = sql.lowercase(Locale.ENGLISH)
        assertThat(lower)
            .`as`("by-ID partition queries must not filter active-at end_snapshot: %s", sql)
            .doesNotContain("end_snapshot")
        assertThat(lower)
            .`as`("by-ID partition queries must filter by explicit IDs: %s", sql)
            .containsAnyOf(
                "data_file_id in",
                "partition_id in",
                "data_file_id\" in",
                "partition_id\" in",
                "data_file_id` in",
                "partition_id` in",
            )
        assertThat(BOUNDED_SQL_LIMIT.containsMatchIn(sql))
            .`as`("by-ID partition queries must enforce an explicit SQL row limit: %s", sql)
            .isTrue()
    }
}

private val BOUNDED_SQL_LIMIT = Regex("""\b(limit|fetch next)\b""", RegexOption.IGNORE_CASE)

private fun verifySingleIdRowDuplicateAndTextBudgets(
    native: (String) -> List<List<String?>>,
    metadata: (String) -> Unit,
    reader: () -> JdbcDucklakeCatalog,
    spec11: Boolean,
) {
    native("CREATE TABLE lake.t(id INTEGER, region VARCHAR)")
    val (snap, tableId, regionColId) = reader().use { c ->
        runInView(c, spec11) {
            val s = c.currentSnapshotId
            val t = c.getTable("main", "t", s)!!
            val col = c.getTableColumns(t.tableId, s).single { it.columnName == "region" }
            Triple(s, t.tableId, col.columnId)
        }
    }
    val retireSnap = snap + 1
    metadata(
        "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
            "SELECT $retireSnap, snapshot_time, schema_version, next_catalog_id + 100, next_file_id + 100 " +
            "FROM ducklake_snapshot WHERE snapshot_id = $snap",
    )

    val rowLimit = JdbcDucklakePartitionByIdQueries.MAX_NONPAGED_ROWS
    val manyRowsSpecId = 40_001L
    val manyRowsFileId = 50_001L
    val dupSpecId = 40_002L
    val dupFileId = 50_002L
    val wideTextSpecId = 40_003L
    val wideTextFileId = 50_003L
    val exactTextFileId = 50_004L

    metadata(
        "INSERT INTO ducklake_partition_info(partition_id,table_id,begin_snapshot,end_snapshot) VALUES " +
            "($manyRowsSpecId, $tableId, $snap, $retireSnap), " +
            "($dupSpecId, $tableId, $snap, $retireSnap), " +
            "($wideTextSpecId, $tableId, $snap, $retireSnap)",
    )
    metadata(
        "INSERT INTO ducklake_data_file(data_file_id,table_id,begin_snapshot,end_snapshot,file_order," +
            "path,path_is_relative,file_format,record_count,file_size_bytes,footer_size,row_id_start," +
            "partition_id,encryption_key,mapping_id,partial_max) VALUES " +
            "($manyRowsFileId, $tableId, $snap, $retireSnap, 1, 'many.parquet', true, 'parquet', 1, 100, 10, 0, $manyRowsSpecId, NULL, NULL, NULL), " +
            "($dupFileId, $tableId, $snap, $retireSnap, 2, 'dup.parquet', true, 'parquet', 1, 100, 10, 1, $dupSpecId, NULL, NULL, NULL), " +
            "($wideTextFileId, $tableId, $snap, $retireSnap, 3, 'wide.parquet', true, 'parquet', 1, 100, 10, 2, $wideTextSpecId, NULL, NULL, NULL), " +
            "($exactTextFileId, $tableId, $snap, $retireSnap, 4, 'exact.parquet', true, 'parquet', 1, 100, 10, 3, $wideTextSpecId, NULL, NULL, NULL)",
    )

    // 1. One partition_id and one data_file_id with MAX_NONPAGED_ROWS + 1 distinct keys
    val excessRows = rowLimit + 1
    metadata(
        "INSERT INTO ducklake_partition_column(partition_id,table_id,partition_key_index,column_id,transform) " +
            "SELECT $manyRowsSpecId, $tableId, i - 1, $regionColId, 'identity' " +
            "FROM generate_series(1, $excessRows) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) " +
            "SELECT $manyRowsFileId, $tableId, i - 1, 'v' " +
            "FROM generate_series(1, $excessRows) AS gs(i)",
    )

    // 2. One partition_id and one data_file_id with 2,000 duplicate rows on key 0
    metadata(
        "INSERT INTO ducklake_partition_column(partition_id,table_id,partition_key_index,column_id,transform) " +
            "SELECT $dupSpecId, $tableId, 0, $regionColId, 'identity' " +
            "FROM generate_series(1, 2000) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) " +
            "SELECT $dupFileId, $tableId, 0, 'dup' " +
            "FROM generate_series(1, 2000) AS gs(i)",
    )

    // 3. Cumulative text budget exceeded with valid per-cell lengths (<= 16384 chars each, 1025 rows <= 16384)
    val maxCellValue = "a".repeat(Spec11ReadMetadataQueries.MAX_TEXT)
    val validPaddedBucketTransform = " ".repeat(Spec11ReadMetadataQueries.MAX_TEXT - 14) + "bucket(8)"
    metadata(
        "INSERT INTO ducklake_partition_column(partition_id,table_id,partition_key_index,column_id,transform) " +
            "SELECT $wideTextSpecId, $tableId, i - 1, $regionColId, '$validPaddedBucketTransform' " +
            "FROM generate_series(1, 1025) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) " +
            "SELECT $wideTextFileId, $tableId, i - 1, '$maxCellValue' " +
            "FROM generate_series(1, 1025) AS gs(i)",
    )
    // Exact 16 MiB cumulative text boundary (1024 * 16384 == 16_777_216) plus a NULL row succeeds.
    metadata(
        "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) " +
            "SELECT $exactTextFileId, $tableId, i - 1, '$maxCellValue' " +
            "FROM generate_series(1, 1024) AS gs(i)",
    )
    metadata(
        "INSERT INTO ducklake_file_partition_value(data_file_id,table_id,partition_key_index,partition_value) " +
            "VALUES ($exactTextFileId, $tableId, 1024, NULL)",
    )

    reader().use { c ->
        val trace = PartitionSqlTrace.attach(c)
        runInView(c, spec11) {
            // Single ID with MAX_NONPAGED_ROWS + 1 rows refuses explicitly with bounded SQL pages.
            trace.clear()
            assertThatThrownBy { c.getPartitionSpecsByIds(tableId, listOf(manyRowsSpecId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("row budget")
            assertByIdStatementsWithoutActiveSnapshotScan(trace.snapshot())
            assertThat(c.getPartitionFieldsByIdsPage(tableId, listOf(manyRowsSpecId), null, 5)).hasSize(5)

            trace.clear()
            assertThatThrownBy { c.getFilePartitionValuesByFileIds(tableId, listOf(manyRowsFileId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("row budget")
            assertByIdStatementsWithoutActiveSnapshotScan(trace.snapshot())
            assertThat(c.getFilePartitionValuesByFileIdsPage(tableId, listOf(manyRowsFileId), null, 5)).hasSize(5)

            // Single ID with 2,000 duplicate rows fails on the very first SQL slice.
            trace.clear()
            assertThatThrownBy { c.getPartitionSpecsByIds(tableId, listOf(dupSpecId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
            val dupSpecQueries = trace.snapshot().filter { it.lowercase(Locale.ENGLISH).contains("ducklake_partition_info") && !it.lowercase(Locale.ENGLISH).contains("information_schema") }
            assertThat(dupSpecQueries).hasSize(1)
            assertByIdStatementsWithoutActiveSnapshotScan(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getFilePartitionValuesByFileIds(tableId, listOf(dupFileId)) }
                .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                .hasMessageContaining("Duplicate")
            val dupFileQueries = trace.snapshot().filter { it.lowercase(Locale.ENGLISH).contains("ducklake_file_partition_value") && !it.lowercase(Locale.ENGLISH).contains("information_schema") }
            assertThat(dupFileQueries).hasSize(1)
            assertByIdStatementsWithoutActiveSnapshotScan(trace.snapshot())

            // Single ID exceeding 16 MiB cumulative text budget with valid per-cell lengths refuses explicitly.
            trace.clear()
            assertThatThrownBy { c.getPartitionSpecsByIds(tableId, listOf(wideTextSpecId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")
            assertByIdStatementsWithoutActiveSnapshotScan(trace.snapshot())

            trace.clear()
            assertThatThrownBy { c.getFilePartitionValuesByFileIds(tableId, listOf(wideTextFileId)) }
                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                .hasMessageContaining("cumulative text budget")
            assertByIdStatementsWithoutActiveSnapshotScan(trace.snapshot())

            // Exact 16 MiB cumulative text boundary + NULL succeeds cleanly.
            val exactValues = c.getFilePartitionValuesByFileIds(tableId, listOf(exactTextFileId))
                .getValue(exactTextFileId)
            assertThat(exactValues).hasSize(1025)
            assertThat(exactValues.first().partitionValue).hasSize(Spec11ReadMetadataQueries.MAX_TEXT)
            assertThat(exactValues.last().partitionValue).isNull()
        }
    }
}

private class PartitionSqlTrace {
    private val statements = CopyOnWriteArrayList<String>()

    fun clear() = statements.clear()

    fun snapshot(): List<String> = statements.toList()

    companion object {
        private val jooqConfigField =
            JdbcDucklakeCatalog::class.java.getDeclaredField("jooqConfiguration").apply { isAccessible = true }
        private val pooledDslField =
            JdbcDucklakeCatalog::class.java.getDeclaredField("pooledDsl").apply { isAccessible = true }

        fun attach(catalog: JdbcDucklakeCatalog): PartitionSqlTrace {
            val trace = PartitionSqlTrace()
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
