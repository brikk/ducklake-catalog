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
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Supplier

internal class TestInlineTableRegistrationsPage {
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

    abstract class LegacyContract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun metadataOnlyPagesSurviveRenameExpiryMissingPhysicalTableAndStatementTracing() {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); " +
                        "CREATE TABLE lake.t(i INTEGER); INSERT INTO lake.t VALUES (1); " +
                        "CREATE TABLE lake.other(k INTEGER); INSERT INTO lake.other VALUES (99)",
                )
                f.reader().use { c ->
                    val insertedSnapshot = c.currentSnapshotId
                    val table = c.getTable("main", "t", insertedSnapshot)!!
                    val expectedVersion = c.getInlinedDataInfos(table.tableId, insertedSnapshot).single().schemaVersion
                    val expectedName = InlinedDataTables.tableName(table.tableId, expectedVersion)

                    c.renameTable(table.tableId, "main", "t_renamed")
                    c.createSchema("keep_head")
                    c.expireSnapshots(setOf(insertedSnapshot))
                    assertThat(c.getSnapshot(insertedSnapshot)).isNull()

                    val trace = SqlTrace.attach(c)
                    val snapshot = c.currentSnapshotId
                    val renamed = c.getTable("main", "t_renamed", snapshot)!!
                    assertThat(renamed.tableId).isEqualTo(table.tableId)

                    val control = DucklakeReadSessionControl(30)
                    val drained = c.readSession(
                        control,
                        Supplier {
                            assertThat(c.getTable("main", "t_renamed", snapshot)!!.tableId).isEqualTo(table.tableId)
                            trace.clear()
                            val pages = drainLimitOne { after ->
                                c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, after, 1)
                            }
                            assertMetadataOnlyStatements(trace.snapshot())
                            pages
                        },
                    )
                    assertThat(drained).containsExactly(
                        DucklakeInlinedDataTableRegistration(table.tableId, expectedName, expectedVersion),
                    )
                    assertThat(c.resolveSchemaVersionSnapshot(table.tableId, expectedVersion, snapshot)).isNotNull()

                    // Positive control: existing getInlinedDataInfos still probes the physical inline table.
                    trace.clear()
                    val infos = c.getInlinedDataInfos(table.tableId, snapshot)
                    assertThat(infos).containsExactly(
                        DucklakeInlinedDataInfo(table.tableId, expectedName, expectedVersion, true),
                    )
                    assertPhysicalProbeObserved(trace.snapshot(), expectedName)

                    // Individual 1.0 page outside readSession stays metadata-only and bounded.
                    trace.clear()
                    val unSessioned = drainLimitOne { after ->
                        c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, after, 1)
                    }
                    assertThat(unSessioned).containsExactlyElementsOf(drained)
                    assertMetadataOnlyStatements(trace.snapshot())

                    // Dropping the physical inline table does not hide the registry row or produce a false terminal.
                    f.metadata("DROP TABLE $expectedName")
                    trace.clear()
                    val afterDrop = drainLimitOne { after ->
                        c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, after, 1)
                    }
                    assertThat(afterDrop).containsExactlyElementsOf(drained)
                    assertMetadataOnlyStatements(trace.snapshot())
                    assertThat(c.getInlinedDataInfos(table.tableId, snapshot)).isEmpty()
                }
            }
        }

        @Test
        fun guardsControlsAbsentRegistryAndCorruptionRejectExplicitly() {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); " +
                        "CREATE TABLE lake.t(i INTEGER); INSERT INTO lake.t VALUES (1)",
                )
                f.reader().use { c ->
                    val snapshot = c.currentSnapshotId
                    val table = c.getTable("main", "t", snapshot)!!
                    val registration = c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, 1).single()

                    for (limit in listOf(0, -1, 1025)) {
                        assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, limit) }
                            .isInstanceOf(IllegalArgumentException::class.java)
                    }
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(-1, snapshot, null, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(table.tableId, -1, null, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, -1, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot + 1, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                    assertThat(c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, Long.MAX_VALUE, 1))
                        .isEmpty()

                    val trace = SqlTrace.attach(c)
                    val cancelled = DucklakeReadSessionControl(30)
                    assertThatThrownBy {
                        c.readSession(
                            cancelled,
                            Supplier {
                                assertThat(c.getSnapshot(snapshot)).isNotNull()
                                cancelled.cancel()
                                trace.clear()
                                c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, 1)
                            },
                        )
                    }.isInstanceOf(CancellationException::class.java)
                    assertThat(trace.snapshot()).isEmpty()

                    // Absent registry table (pre-0.3 catalog) returns empty cleanly.
                    f.metadata("ALTER TABLE ducklake_inlined_data_tables RENAME TO hidden_inline_registry")
                    try {
                        assertThat(c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, 1)).isEmpty()
                    } finally {
                        f.metadata("ALTER TABLE hidden_inline_registry RENAME TO ducklake_inlined_data_tables")
                    }

                    // Duplicate schema_version across the limit=1 lookahead boundary fails explicitly.
                    f.metadata(
                        "INSERT INTO ducklake_inlined_data_tables(table_id,table_name,schema_version) " +
                            "VALUES (${table.tableId},'${registration.tableName}',${registration.schemaVersion})",
                    )
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, 1) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                        .hasMessageContaining("Duplicate")

                    f.metadata("DELETE FROM ducklake_inlined_data_tables WHERE table_id=${table.tableId}")
                    f.metadata(
                        "INSERT INTO ducklake_inlined_data_tables(table_id,table_name,schema_version) " +
                            "VALUES (${table.tableId},'wrong_table_name',${registration.schemaVersion})",
                    )
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, 1) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

                    f.metadata(
                        "UPDATE ducklake_inlined_data_tables SET table_name='${"x".repeat(16385)}' " +
                            "WHERE table_id=${table.tableId}",
                    )
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("text")

                    f.metadata("UPDATE ducklake_inlined_data_tables SET table_name=NULL WHERE table_id=${table.tableId}")
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, 1) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)

                    f.metadata(
                        "UPDATE ducklake_inlined_data_tables SET table_name='${registration.tableName}'," +
                            "schema_version=-1 WHERE table_id=${table.tableId}",
                    )
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, 1) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                }
            }
        }
    }

    abstract class LegacyNativeContract(private val fixture: () -> LegacyWriteFixture) : LegacyContract(fixture) {
        @Test
        fun nativeMultiVersionEvolutionRenameExpiryAndSnapshotBoundDrainWithLimit1() {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); " +
                        "CREATE TABLE lake.t(i INTEGER); INSERT INTO lake.t VALUES (1)",
                )
                val (tableId, s1) = f.reader().use { c ->
                    val s = c.currentSnapshotId
                    c.getTable("main", "t", s)!!.tableId to s
                }
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); " +
                        "ALTER TABLE lake.t ADD COLUMN b INTEGER DEFAULT 7; " +
                        "INSERT INTO lake.t VALUES (2, 20)",
                )
                val s2 = f.reader().use { it.currentSnapshotId }
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); " +
                        "ALTER TABLE lake.t RENAME TO t_renamed; " +
                        "ALTER TABLE lake.t_renamed ADD COLUMN c VARCHAR DEFAULT 'ok'; " +
                        "INSERT INTO lake.t_renamed VALUES (3, 30, 'hi')",
                )
                f.reader().use { c ->
                    val s4 = c.currentSnapshotId
                    assertThat(c.getTable("main", "t_renamed", s4)!!.tableId).isEqualTo(tableId)

                    // Historical snapshot bound excludes registrations created after s2.
                    val atS2 = drainLimitOne { after ->
                        c.listInlinedDataTableRegistrationsPage(tableId, s2, after, 1)
                    }
                    assertThat(atS2).hasSize(2)
                    val s2SchemaVersion = c.getSnapshot(s2)!!.schemaVersion
                    assertThat(atS2.all { it.schemaVersion <= s2SchemaVersion }).isTrue()

                    // Expire s1; expired version registration must remain visible at s4.
                    c.expireSnapshots(setOf(s1))
                    assertThat(c.getSnapshot(s1)).isNull()
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(tableId, s1, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)

                    val trace = SqlTrace.attach(c)
                    val atS4 = c.readSession(
                        DucklakeReadSessionControl(30),
                        Supplier {
                            assertThat(c.getTable("main", "t_renamed", s4)!!.tableId).isEqualTo(tableId)
                            trace.clear()
                            val pages = drainLimitOne { after ->
                                c.listInlinedDataTableRegistrationsPage(tableId, s4, after, 1)
                            }
                            assertMetadataOnlyStatements(trace.snapshot())
                            pages
                        },
                    )
                    assertThat(atS4.size).isGreaterThanOrEqualTo(3)
                    assertThat(atS4.take(2)).containsExactlyElementsOf(atS2)
                    assertThat(atS4.map { it.schemaVersion }).isSorted()
                    assertThat(atS4.map { it.tableName }).containsExactlyElementsOf(
                        atS4.map { InlinedDataTables.tableName(tableId, it.schemaVersion) },
                    )

                    // Separate schema-version snapshot resolution resolves each registration's column tree.
                    val resolvedColumnNames = atS4.map { reg ->
                        val resolved = c.resolveSchemaVersionSnapshot(tableId, reg.schemaVersion, s4)!!
                        c.getTableColumns(tableId, resolved).map { it.columnName }
                    }
                    assertThat(resolvedColumnNames.first()).containsExactly("i")
                    assertThat(resolvedColumnNames[1]).containsExactly("i", "b")
                    assertThat(resolvedColumnNames.last()).containsExactly("i", "b", "c")
                    assertThat(resolvedColumnNames.distinct()).containsExactly(
                        listOf("i"),
                        listOf("i", "b"),
                        listOf("i", "b", "c"),
                    )
                }
            }
        }
    }

    abstract class Spec11Contract(private val fixture: () -> ReadAcceptanceFixture) {
        @Test
        fun planningAndCatalogPagesAreMetadataOnlyWithTracingControlsAndMissingPhysicalTable() {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); BEGIN; " +
                        "CREATE TABLE lake.u(i INTEGER); INSERT INTO lake.u VALUES (9); " +
                        "CREATE TABLE lake.other(k INTEGER); INSERT INTO lake.other VALUES (42); COMMIT",
                )
                val reg = f.reader().use { c ->
                    val trace = SqlTrace.attach(c)
                    c.readSession(
                        DucklakeReadSessionControl(30),
                        Supplier {
                            val snapshot = c.currentSnapshotId
                            val table = c.getTable("main", "u", snapshot)!!
                            val planning = c.readPlanningMetadata()
                            // Warm up planning layout validation once in the session before tracing the page calls.
                            assertThat(planning.listTablesPage(table.schemaId, snapshot, null, 1)).isNotEmpty()

                            trace.clear()
                            val fromPlanning = drainLimitOne { after ->
                                planning.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, after, 1)
                            }
                            assertMetadataOnlyStatements(trace.snapshot())

                            trace.clear()
                            val fromCatalog = drainLimitOne { after ->
                                c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, after, 1)
                            }
                            assertMetadataOnlyStatements(trace.snapshot())

                            assertThat(fromPlanning).hasSize(1)
                            assertThat(fromCatalog).containsExactlyElementsOf(fromPlanning)
                            val single = fromPlanning.single()
                            assertThat(single.tableId).isEqualTo(table.tableId)
                            assertThat(single.tableName)
                                .isEqualTo(InlinedDataTables.tableName(table.tableId, single.schemaVersion))
                            assertThat(c.resolveSchemaVersionSnapshot(table.tableId, single.schemaVersion, snapshot))
                                .isNotNull()

                            // Positive control: getInlineVersionsPage still probes the physical inline table.
                            trace.clear()
                            val probed = planning.getInlineVersionsPage(table.tableId, snapshot, null, 1)
                            assertThat(probed).containsExactly(
                                DucklakeInlinedDataInfo(table.tableId, single.tableName, single.schemaVersion, true),
                            )
                            assertPhysicalProbeObserved(trace.snapshot(), single.tableName)
                            single
                        },
                    )
                }

                // Missing physical inline table still returns the registration with zero physical probes.
                f.metadata("DROP TABLE ${reg.tableName}")
                f.reader().use { c ->
                    val trace = SqlTrace.attach(c)
                    c.readSession(
                        Supplier {
                            val snapshot = c.currentSnapshotId
                            val planning = c.readPlanningMetadata()
                            assertThat(planning.listSchemasPage(snapshot, null, 1)).isNotEmpty()
                            trace.clear()
                            val afterDrop = drainLimitOne { after ->
                                planning.listInlinedDataTableRegistrationsPage(reg.tableId, snapshot, after, 1)
                            }
                            assertThat(afterDrop).containsExactly(reg)
                            assertMetadataOnlyStatements(trace.snapshot())
                        },
                    )
                }
            }
        }

        @Test
        fun spec11GuardsSessionRequirementControlsAndCorruption() {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); " +
                        "CREATE TABLE lake.u(i INTEGER); INSERT INTO lake.u VALUES (9)",
                )
                f.reader().use { c ->
                    val planning = c.readPlanningMetadata()
                    assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(0, 0, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("readSession")
                    assertThatThrownBy { planning.listInlinedDataTableRegistrationsPage(0, 0, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("readSession")

                    c.readSession(
                        Supplier {
                            val snapshot = c.currentSnapshotId
                            val table = c.getTable("main", "u", snapshot)!!
                            for (limit in listOf(0, -1, 1025)) {
                                assertThatThrownBy {
                                    planning.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, limit)
                                }.isInstanceOf(IllegalArgumentException::class.java)
                                assertThatThrownBy {
                                    c.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, limit)
                                }.isInstanceOf(IllegalArgumentException::class.java)
                            }
                            assertThatThrownBy {
                                planning.listInlinedDataTableRegistrationsPage(-1, snapshot, null, 1)
                            }.isInstanceOf(IllegalArgumentException::class.java)
                            assertThatThrownBy {
                                planning.listInlinedDataTableRegistrationsPage(table.tableId, -1, null, 1)
                            }.isInstanceOf(IllegalArgumentException::class.java)
                            assertThatThrownBy {
                                planning.listInlinedDataTableRegistrationsPage(table.tableId, snapshot, -1, 1)
                            }.isInstanceOf(IllegalArgumentException::class.java)
                            assertThatThrownBy {
                                planning.listInlinedDataTableRegistrationsPage(table.tableId, snapshot + 1, null, 1)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                        },
                    )

                    val cancelledPlanning = DucklakeReadSessionControl(30)
                    assertThatThrownBy {
                        c.readSession(
                            cancelledPlanning,
                            Supplier {
                                val snapshot = c.currentSnapshotId
                                cancelledPlanning.cancel()
                                planning.listInlinedDataTableRegistrationsPage(0, snapshot, null, 1)
                            },
                        )
                    }.isInstanceOf(CancellationException::class.java)

                    val cancelledCatalog = DucklakeReadSessionControl(30)
                    assertThatThrownBy {
                        c.readSession(
                            cancelledCatalog,
                            Supplier {
                                val snapshot = c.currentSnapshotId
                                cancelledCatalog.cancel()
                                c.listInlinedDataTableRegistrationsPage(0, snapshot, null, 1)
                            },
                        )
                    }.isInstanceOf(CancellationException::class.java)
                }

                val reg = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val snapshot = c.currentSnapshotId
                            val table = c.getTable("main", "u", snapshot)!!
                            c.readPlanningMetadata()
                                .listInlinedDataTableRegistrationsPage(table.tableId, snapshot, null, 1)
                                .single()
                        },
                    )
                }
                f.metadata(
                    "INSERT INTO ducklake_inlined_data_tables(table_id,table_name,schema_version) " +
                        "VALUES (${reg.tableId},'${reg.tableName}',${reg.schemaVersion})",
                )
                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val snapshot = c.currentSnapshotId
                            assertThatThrownBy {
                                c.readPlanningMetadata()
                                    .listInlinedDataTableRegistrationsPage(reg.tableId, snapshot, null, 1)
                            }.isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                                .hasMessageContaining("Duplicate")
                        },
                    )
                }
                f.metadata("DELETE FROM ducklake_inlined_data_tables WHERE table_id=${reg.tableId}")
                f.metadata(
                    "INSERT INTO ducklake_inlined_data_tables(table_id,table_name,schema_version) " +
                        "VALUES (${reg.tableId},'${"x".repeat(16385)}',${reg.schemaVersion})",
                )
                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val snapshot = c.currentSnapshotId
                            assertThatThrownBy {
                                c.readPlanningMetadata()
                                    .listInlinedDataTableRegistrationsPage(reg.tableId, snapshot, null, 1)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining("text")
                            assertThat(c.getSnapshot(snapshot)).isNotNull()
                        },
                    )
                }
            }
        }
    }

    abstract class Spec11NativeContract(private val fixture: () -> ReadAcceptanceFixture) : Spec11Contract(fixture) {
        @Test
        fun native11EvolutionRenameExpiryAndSnapshotBoundDrainWithLimit1() {
            fixture().use { f ->
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); " +
                        "CREATE TABLE lake.u(i INTEGER); INSERT INTO lake.u VALUES (1)",
                )
                val (tableId, s1) = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val s = c.currentSnapshotId
                            c.getTable("main", "u", s)!!.tableId to s
                        },
                    )
                }
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); " +
                        "ALTER TABLE lake.u ADD COLUMN c INTEGER DEFAULT 42; " +
                        "INSERT INTO lake.u VALUES (2, 7)",
                )
                val s2 = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                f.native(
                    "CALL lake.set_option('data_inlining_row_limit',10); " +
                        "ALTER TABLE lake.u RENAME TO u_renamed; " +
                        "ALTER TABLE lake.u_renamed ADD COLUMN d VARCHAR DEFAULT 'z'; " +
                        "INSERT INTO lake.u_renamed VALUES (3, 8, 'y')",
                )
                val atS2 = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            drainLimitOne { after ->
                                c.readPlanningMetadata()
                                    .listInlinedDataTableRegistrationsPage(tableId, s2, after, 1)
                            }
                        },
                    )
                }
                assertThat(atS2).hasSize(2)

                f.native("CALL ducklake_expire_snapshots('lake', versions => [$s1])")

                f.reader().use { c ->
                    val trace = SqlTrace.attach(c)
                    c.readSession(
                        DucklakeReadSessionControl(30),
                        Supplier {
                            val s4 = c.currentSnapshotId
                            assertThat(c.getSnapshot(s1)).isNull()
                            assertThat(c.getTable("main", "u_renamed", s4)!!.tableId).isEqualTo(tableId)
                            val planning = c.readPlanningMetadata()
                            assertThat(planning.listSchemasPage(s4, null, 1)).isNotEmpty()
                            assertThatThrownBy {
                                planning.listInlinedDataTableRegistrationsPage(tableId, s1, null, 1)
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)

                            trace.clear()
                            val fromPlanning = drainLimitOne { after ->
                                planning.listInlinedDataTableRegistrationsPage(tableId, s4, after, 1)
                            }
                            assertMetadataOnlyStatements(trace.snapshot())

                            trace.clear()
                            val fromCatalog = drainLimitOne { after ->
                                c.listInlinedDataTableRegistrationsPage(tableId, s4, after, 1)
                            }
                            assertMetadataOnlyStatements(trace.snapshot())

                            assertThat(fromPlanning.size).isGreaterThanOrEqualTo(3)
                            assertThat(fromCatalog).containsExactlyElementsOf(fromPlanning)
                            assertThat(fromPlanning.take(2)).containsExactlyElementsOf(atS2)
                            assertThat(fromPlanning.map { it.schemaVersion }).isSorted()
                            assertThat(fromPlanning.map { it.tableName }).containsExactlyElementsOf(
                                fromPlanning.map { InlinedDataTables.tableName(tableId, it.schemaVersion) },
                            )

                            val resolvedColumns = fromPlanning.map { reg ->
                                val resolved = c.resolveSchemaVersionSnapshot(tableId, reg.schemaVersion, s4)!!
                                c.getTableColumns(tableId, resolved).map { it.columnName }
                            }
                            assertThat(resolvedColumns.first()).containsExactly("i")
                            assertThat(resolvedColumns[1]).containsExactly("i", "c")
                            assertThat(resolvedColumns.last()).containsExactly("i", "c", "d")
                            assertThat(resolvedColumns.distinct()).containsExactly(
                                listOf("i"),
                                listOf("i", "c"),
                                listOf("i", "c", "d"),
                            )
                            Unit
                        },
                    )
                }
            }
        }
    }

    @Test
    fun formatAdmissionAndRecordNullGuardApply() {
        val ctor = DucklakeInlinedDataTableRegistration::class.java
            .getConstructor(Long::class.java, String::class.java, Long::class.java)
        assertThatThrownBy { ctor.newInstance(1L, null, 1L) }
            .hasCauseInstanceOf(NullPointerException::class.java)

        Spec11DuckDbBackendFixture(Spec11ReadRoute.LOCAL_DUCKDB, formatVersion = "1.1").use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER); INSERT INTO lake.t VALUES (1)")
            JdbcDucklakeCatalog(
                DucklakeCatalogConfig().apply {
                    catalogDatabaseUrl = f.readerUrl
                    dataPath = f.data.toString()
                    maxCatalogConnections = 1
                },
            ).use { c ->
                assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(0, 0, null, 1) }
                    .isInstanceOf(DucklakeCatalogFormatNotAdmittedException::class.java)
            }
        }
        Spec11DuckDbBackendFixture(Spec11ReadRoute.LOCAL_DUCKDB, formatVersion = "1.0").use { f ->
            f.native("SELECT 1")
            f.metadata("UPDATE ducklake_metadata SET value='2.0-dev1' WHERE key='version' AND scope IS NULL")
            JdbcDucklakeCatalog(
                DucklakeCatalogConfig().apply {
                    catalogDatabaseUrl = f.readerUrl
                    dataPath = f.data.toString()
                    maxCatalogConnections = 1
                },
            ).use { c ->
                assertThatThrownBy { c.listInlinedDataTableRegistrationsPage(0, 0, null, 1) }
                    .isInstanceOf(DucklakeCatalogFormatNotAdmittedException::class.java)
            }
        }
    }

    private class SqlTrace {
        private val statements = CopyOnWriteArrayList<String>()

        fun clear() = statements.clear()

        fun snapshot(): List<String> = statements.toList()

        companion object {
            private val jooqConfigField =
                JdbcDucklakeCatalog::class.java.getDeclaredField("jooqConfiguration").apply { isAccessible = true }
            private val pooledDslField =
                JdbcDucklakeCatalog::class.java.getDeclaredField("pooledDsl").apply { isAccessible = true }

            fun attach(catalog: JdbcDucklakeCatalog): SqlTrace {
                val trace = SqlTrace()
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

    companion object {
        private val PHYSICAL_INLINE_TABLE = Regex("""ducklake_inlined_data_\d+_\d+""", RegexOption.IGNORE_CASE)
        private val EXISTS_KEYWORD = Regex("""\bexists\b""", RegexOption.IGNORE_CASE)
        private val SNAPSHOT_TABLE = Regex("""\bducklake_snapshot\b""", RegexOption.IGNORE_CASE)
        private val REGISTRY_TABLE = Regex("""\bducklake_inlined_data_tables\b""", RegexOption.IGNORE_CASE)
        private val INFORMATION_SCHEMA = Regex("""information_schema\.""", RegexOption.IGNORE_CASE)
        private val TO_REGCLASS = Regex("""to_regclass""", RegexOption.IGNORE_CASE)
        private val BOUNDED_LIMIT = Regex("""\b(limit|fetch next)\b""", RegexOption.IGNORE_CASE)

        private fun drainLimitOne(
            fetch: (Long?) -> List<DucklakeInlinedDataTableRegistration>,
        ): List<DucklakeInlinedDataTableRegistration> {
            var after: Long? = null
            val rows = mutableListOf<DucklakeInlinedDataTableRegistration>()
            var complete = false
            repeat(16) {
                if (!complete) {
                    val page = fetch(after)
                    assertThat(page.size).isLessThanOrEqualTo(1)
                    if (page.isEmpty()) {
                        complete = true
                    } else {
                        val item = page.single()
                        if (after != null) assertThat(item.schemaVersion).isGreaterThan(after)
                        rows.add(item)
                        after = item.schemaVersion
                    }
                }
            }
            assertThat(complete).isTrue()
            return rows
        }

        private fun assertMetadataOnlyStatements(sqls: List<String>) {
            assertThat(sqls).isNotEmpty()
            val registrySelects = sqls.filter { sql ->
                REGISTRY_TABLE.containsMatchIn(sql) &&
                    !INFORMATION_SCHEMA.containsMatchIn(sql) &&
                    !TO_REGCLASS.containsMatchIn(sql)
            }
            assertThat(registrySelects)
                .`as`("expected bounded SELECTs against ducklake_inlined_data_tables in %s", sqls)
                .isNotEmpty()
            for (sql in registrySelects) {
                assertThat(sql.lowercase()).contains("order by")
                assertThat(BOUNDED_LIMIT.containsMatchIn(sql))
                    .`as`("registry SELECT must be SQL-limited: %s", sql)
                    .isTrue()
            }
            for (sql in sqls) {
                assertThat(PHYSICAL_INLINE_TABLE.containsMatchIn(sql))
                    .`as`("must not probe/read physical inline table: %s", sql)
                    .isFalse()
                assertThat(EXISTS_KEYWORD.containsMatchIn(sql))
                    .`as`("must not issue SELECT EXISTS: %s", sql)
                    .isFalse()
                if (SNAPSHOT_TABLE.containsMatchIn(sql)) {
                    assertThat(sql.lowercase())
                        .`as`("snapshot lookup must be bounded point lookup, not unbounded listSnapshots: %s", sql)
                        .contains("snapshot_id")
                    assertThat(BOUNDED_LIMIT.containsMatchIn(sql))
                        .`as`("snapshot lookup must be SQL-limited: %s", sql)
                        .isTrue()
                }
            }
        }

        private fun assertPhysicalProbeObserved(sqls: List<String>, expectedTableName: String) {
            assertThat(sqls.any { it.contains(expectedTableName, ignoreCase = true) })
                .`as`("positive control must observe physical inline table %s in %s", expectedTableName, sqls)
                .isTrue()
            assertThat(sqls.any { EXISTS_KEYWORD.containsMatchIn(it) })
                .`as`("positive control must observe SELECT EXISTS in %s", sqls)
                .isTrue()
        }
    }
}
