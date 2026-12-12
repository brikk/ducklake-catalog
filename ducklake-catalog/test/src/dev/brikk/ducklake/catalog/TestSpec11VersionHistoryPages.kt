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
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.Locale
import java.util.function.Supplier

internal class TestSpec11VersionHistoryPages {
    @Nested
    inner class Local : NativeContract {
        override fun fixture() = ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB)
    }

    @Nested
    inner class JavaQuack : NativeContract {
        override fun fixture() = ReadAcceptanceFixture.Duck(Spec11ReadRoute.JAVA_QUACK)
    }

    @Nested
    inner class Postgres : NativeContract {
        override fun fixture() = ReadAcceptanceFixture.Postgres()
    }

    @Nested
    inner class MySql : Contract {
        override fun fixture() = ReadAcceptanceFixture.MySql()
    }

    interface Contract {
        fun fixture(): ReadAcceptanceFixture

        @Test
        fun tableRenameDropAndSchemaRenameHistoryWorkThroughPlanningMetadataAndCatalog() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.a(i INTEGER, v VARCHAR)")
                val sCreate = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                val tableId = f.reader().use { c ->
                    c.readSession(Supplier { c.getTable("main", "a", sCreate)!!.tableId })
                }

                f.native("ALTER TABLE lake.a RENAME TO b")
                val sRename1 = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                f.native("ALTER TABLE lake.b RENAME TO c")
                val sRename2 = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }

                f.native("CREATE TABLE lake.da(i INTEGER)")
                val dCreate = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                val dropId = f.reader().use { c ->
                    c.readSession(Supplier { c.getTable("main", "da", dCreate)!!.tableId })
                }
                f.native("ALTER TABLE lake.da RENAME TO db")
                val dRename = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                f.native("DROP TABLE lake.db")
                val dDrop = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }

                // Authored schema rename chain s1 -> s2 -> s3 (new schema_id per rename, same schema_uuid),
                // plus drop s3 and recreate same-name s1 with a distinct schema_uuid.
                f.native("CREATE SCHEMA lake.s1")
                val s1Create = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                f.native("CREATE TABLE lake.s1.st(i INTEGER)")
                val stCreate = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                val (s1, st) = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            c.getSchema("s1", stCreate)!! to c.getTable("s1", "st", stCreate)!!
                        },
                    )
                }
                val s2Rename = stCreate + 1
                val s3Rename = stCreate + 2
                val s3Drop = stCreate + 3
                val s2Id = st.tableId + 100
                val s3Id = st.tableId + 101
                for ((snap, nextCat) in listOf(s2Rename to s2Id + 1, s3Rename to s3Id + 1, s3Drop to s3Id + 2)) {
                    f.metadata(
                        "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
                            "SELECT $snap,snapshot_time,schema_version+${snap - stCreate},$nextCat,next_file_id " +
                            "FROM ducklake_snapshot WHERE snapshot_id=$stCreate",
                    )
                }
                f.metadata("UPDATE ducklake_schema SET end_snapshot=$s2Rename WHERE schema_id=${s1.schemaId}")
                f.metadata(
                    "INSERT INTO ducklake_schema(schema_id,schema_uuid,begin_snapshot,end_snapshot,schema_name,path,path_is_relative,parent_schema_id) " +
                        "SELECT $s2Id,schema_uuid,$s2Rename,$s3Rename,'s2',path,path_is_relative,parent_schema_id " +
                        "FROM ducklake_schema WHERE schema_id=${s1.schemaId}",
                )
                f.metadata(
                    "INSERT INTO ducklake_schema(schema_id,schema_uuid,begin_snapshot,end_snapshot,schema_name,path,path_is_relative,parent_schema_id) " +
                        "SELECT $s3Id,schema_uuid,$s3Rename,$s3Drop,'s3',path,path_is_relative,parent_schema_id " +
                        "FROM ducklake_schema WHERE schema_id=${s1.schemaId}",
                )
                f.metadata(
                    "UPDATE ducklake_table SET end_snapshot=$s2Rename WHERE table_id=${st.tableId} AND end_snapshot IS NULL",
                )
                f.metadata(
                    "INSERT INTO ducklake_table(table_id,table_uuid,begin_snapshot,end_snapshot,schema_id,table_name,path,path_is_relative) " +
                        "SELECT table_id,table_uuid,$s2Rename,$s3Rename,$s2Id,table_name,path,path_is_relative " +
                        "FROM ducklake_table WHERE table_id=${st.tableId} AND begin_snapshot=$stCreate",
                )
                f.metadata(
                    "INSERT INTO ducklake_table(table_id,table_uuid,begin_snapshot,end_snapshot,schema_id,table_name,path,path_is_relative) " +
                        "SELECT table_id,table_uuid,$s3Rename,$s3Drop,$s3Id,table_name,path,path_is_relative " +
                        "FROM ducklake_table WHERE table_id=${st.tableId} AND begin_snapshot=$stCreate",
                )
                // Recreate same-name "s1" with a fresh UUID (native CREATE SCHEMA allocates a new UUID).
                f.native("CREATE SCHEMA lake.s1")
                val recreatedSnap = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                val recreatedS1 = f.reader().use { c ->
                    c.readSession(Supplier { c.getSchema("s1", recreatedSnap)!! })
                }
                assertThat(recreatedS1.schemaUuid).isNotEqualTo(s1.schemaUuid)

                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val head = c.currentSnapshotId
                            val planning = c.readPlanningMetadata()

                            val chainPlanning = drain<Long, DucklakeTable>(
                                { planning.listTableVersionsPage(tableId, 0, head, it, 1) },
                                { it.beginSnapshot },
                            )
                            val chainCatalog = drain<Long, DucklakeTable>(
                                { c.listTableVersionsPage(tableId, 0, head, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(chainCatalog).containsExactlyElementsOf(chainPlanning)
                            assertThat(chainPlanning.map { Triple(it.tableName, it.beginSnapshot, it.endSnapshot) })
                                .containsExactly(
                                    Triple("a", sCreate, sRename1),
                                    Triple("b", sRename1, sRename2),
                                    Triple("c", sRename2, null),
                                )
                            assertThat(planning.listTableVersionsPage(tableId, sRename1, sRename1, null, 1).map { it.tableName })
                                .containsExactly("b")
                            assertThat(planning.listTableVersionsPage(tableId, 0, sCreate - 1, null, 1)).isEmpty()

                            val dropPlanning = drain<Long, DucklakeTable>(
                                { planning.listTableVersionsPage(dropId, dCreate, dDrop, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(dropPlanning.map { Triple(it.tableName, it.beginSnapshot, it.endSnapshot) })
                                .containsExactly(
                                    Triple("da", dCreate, dRename),
                                    Triple("db", dRename, dDrop),
                                )
                            assertThat(planning.listTableVersionsPage(dropId, dDrop, dDrop, null, 1)).isEmpty()

                            val stVersions = drain<Long, DucklakeTable>(
                                { planning.listTableVersionsPage(st.tableId, 0, head, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(stVersions.map { Triple(it.schemaId, it.beginSnapshot, it.endSnapshot) })
                                .containsExactly(
                                    Triple(s1.schemaId, stCreate, s2Rename),
                                    Triple(s2Id, s2Rename, s3Rename),
                                    Triple(s3Id, s3Rename, s3Drop),
                                )

                            // Logical schema UUID resolution: any version ID (s1, s2, or s3) drains s1 -> s2 -> s3
                            // with stored IDs at limit=1, and excludes the dropped/recreated same-name schema.
                            val expectedSchemas = listOf(
                                listOf(s1.schemaId, "s1", s1Create, s2Rename),
                                listOf(s2Id, "s2", s2Rename, s3Rename),
                                listOf(s3Id, "s3", s3Rename, s3Drop),
                            )
                            for (queryId in listOf(s1.schemaId, s2Id, s3Id)) {
                                val viaPlanning = drain<Long, DucklakeSchema>(
                                    { planning.listSchemaVersionsPage(queryId, 0, head, it, 1) },
                                    { it.beginSnapshot },
                                )
                                val viaCatalog = drain<Long, DucklakeSchema>(
                                    { c.listSchemaVersionsPage(queryId, 0, head, it, 1) },
                                    { it.beginSnapshot },
                                )
                                assertThat(viaCatalog).containsExactlyElementsOf(viaPlanning)
                                assertThat(
                                    viaPlanning.map { listOf(it.schemaId, it.schemaName, it.beginSnapshot, it.endSnapshot) },
                                ).containsExactlyElementsOf(expectedSchemas)
                                assertThat(viaPlanning.map { it.schemaUuid }).containsOnly(s1.schemaUuid)
                            }
                            assertThat(planning.listSchemaVersionsPage(s3Id, s1Create, s1Create, null, 1).map { it.schemaName })
                                .containsExactly("s1")
                            assertThat(planning.listSchemaVersionsPage(s1.schemaId, s3Drop, head, null, 1)).isEmpty()

                            val recreatedVersions = drain<Long, DucklakeSchema>(
                                { planning.listSchemaVersionsPage(recreatedS1.schemaId, 0, head, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(recreatedVersions.map { Triple(it.schemaId, it.schemaName, it.beginSnapshot) })
                                .containsExactly(Triple(recreatedS1.schemaId, "s1", recreatedSnap))
                        },
                    )
                }
            }
        }

        @Test
        fun expiredSnapshotGapBelowOwnedHeadIsReadableAndZeroWidthLifetimesNeverOverlap() {
            fixture().use { f ->
                // Advance to exact snapshots 10, 11, 12 so we expire snapshot 11 and query [10, 11] with head 12.
                for (i in 1..9) f.native("CREATE SCHEMA lake.pad_$i")
                f.native("CREATE TABLE lake.gap_a(i INTEGER)")
                f.native("ALTER TABLE lake.gap_a RENAME TO gap_b")
                f.native("ALTER TABLE lake.gap_b RENAME TO gap_c")
                val (head, table) = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val h = c.currentSnapshotId
                            h to c.getTable("main", "gap_c", h)!!
                        },
                    )
                }
                assertThat(head).isEqualTo(12L)

                // Expire snapshot 11, leaving retained metadata across [10, 11] with owned session head 12.
                expireSnapshot(f, 11L)

                // Inject zero-width (begin = end) phantom rows at snapshot 11 into table, schema, and column
                // after expiry so they are physically present when the overlap queries run.
                f.metadata(
                    "INSERT INTO ducklake_table(table_id,table_uuid,begin_snapshot,end_snapshot,schema_id,table_name,path,path_is_relative) " +
                        "SELECT table_id,table_uuid,11,11,schema_id,'phantom_t',path,path_is_relative " +
                        "FROM ducklake_table WHERE table_id=${table.tableId} AND begin_snapshot=10",
                )
                f.metadata(
                    "INSERT INTO ducklake_schema(schema_id,schema_uuid,begin_snapshot,end_snapshot,schema_name,path,path_is_relative,parent_schema_id) " +
                        "SELECT ${table.schemaId + 500},schema_uuid,11,11,'phantom_s',path,path_is_relative,parent_schema_id " +
                        "FROM ducklake_schema WHERE schema_id=${table.schemaId}",
                )
                f.metadata(
                    "INSERT INTO ducklake_column(column_id,begin_snapshot,end_snapshot,table_id,column_order,column_name,column_type,initial_default,default_value,nulls_allowed,parent_column,default_value_type) " +
                        "SELECT column_id + 500,11,11,table_id,column_order + 500,'phantom_c',column_type,initial_default,default_value,nulls_allowed,parent_column,default_value_type " +
                        "FROM ducklake_column WHERE table_id=${table.tableId}",
                )

                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            assertThat(c.currentSnapshotId).isEqualTo(12L)
                            assertThat(c.getSnapshot(11L)).isNull()
                            val planning = c.readPlanningMetadata()

                            // Both entry points accept [10, 11] (expired upper bound <= owned head 12) and exclude begin=end rows.
                            val tablesPlanning = drain<Long, DucklakeTable>(
                                { planning.listTableVersionsPage(table.tableId, 10L, 11L, it, 1) },
                                { it.beginSnapshot },
                            )
                            val tablesCatalog = drain<Long, DucklakeTable>(
                                { c.listTableVersionsPage(table.tableId, 10L, 11L, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(tablesCatalog).containsExactlyElementsOf(tablesPlanning)
                            assertThat(tablesPlanning.map { Triple(it.tableName, it.beginSnapshot, it.endSnapshot) })
                                .containsExactly(
                                    Triple("gap_a", 10L, 11L),
                                    Triple("gap_b", 11L, 12L),
                                )

                            val schemasPlanning = drain<Long, DucklakeSchema>(
                                { planning.listSchemaVersionsPage(table.schemaId, 10L, 11L, it, 1) },
                                { it.beginSnapshot },
                            )
                            val schemasCatalog = drain<Long, DucklakeSchema>(
                                { c.listSchemaVersionsPage(table.schemaId, 10L, 11L, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(schemasCatalog).containsExactlyElementsOf(schemasPlanning)
                            assertThat(schemasPlanning.map { it.schemaName }).containsExactly("main")

                            val colsPlanning = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { planning.listColumnVersionsPage(table.tableId, 10L, 11L, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            val colsCatalog = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { c.listColumnVersionsPage(table.tableId, 10L, 11L, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            assertThat(colsCatalog).containsExactlyElementsOf(colsPlanning)
                            assertThat(colsPlanning.map { it.columnName }).containsExactly("i")

                            // Beyond owned session head (13 > 12) still rejects on BOTH entry points.
                            assertThatThrownBy { planning.listTableVersionsPage(table.tableId, 10L, 13L, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy { c.listTableVersionsPage(table.tableId, 10L, 13L, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy { planning.listSchemaVersionsPage(table.schemaId, 10L, 13L, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy { c.listSchemaVersionsPage(table.schemaId, 10L, 13L, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy { planning.listColumnVersionsPage(table.tableId, 10L, 13L, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy { c.listColumnVersionsPage(table.tableId, 10L, 13L, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        },
                    )
                }
            }
        }

        fun expireSnapshot(f: ReadAcceptanceFixture, snapshotId: Long) {
            f.metadata("DELETE FROM ducklake_snapshot WHERE snapshot_id=$snapshotId")
        }

        @Test
        fun guardsAndTextAndCallerBudgetsRefuseWithoutReturningPartialLists() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.a(i INTEGER, v VARCHAR)")
                f.native("ALTER TABLE lake.a RENAME TO b")
                f.native("ALTER TABLE lake.b RENAME TO c")
                val (head, tableId, schemaId) = f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val snap = c.currentSnapshotId
                            val t = c.getTable("main", "c", snap)!!
                            Triple(snap, t.tableId, t.schemaId)
                        },
                    )
                }

                // Outside readSession: both planning companion and JdbcDucklakeCatalog refuse.
                f.reader().use { c ->
                    val planning = c.readPlanningMetadata()
                    assertThatThrownBy { planning.listTableVersionsPage(tableId, 0, head, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("readSession")
                    assertThatThrownBy { c.listTableVersionsPage(tableId, 0, head, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("readSession")
                    assertThatThrownBy { planning.listSchemaVersionsPage(schemaId, 0, head, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("readSession")
                    assertThatThrownBy { planning.listColumnVersionsPage(tableId, 0, head, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("readSession")

                    c.readSession(
                        Supplier {
                            assertThatThrownBy { planning.listTableVersionsPage(tableId, 0, head + 1, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy { c.listTableVersionsPage(tableId, 0, head + 1, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy { planning.listSchemaVersionsPage(schemaId, 0, head + 1, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            assertThatThrownBy { planning.listColumnVersionsPage(tableId, 0, head + 1, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)

                            // Caller budget refusal: draining a 3-version history with a 2-row budget refuses
                            // before reaching the terminal empty page and never exposes a partial list.
                            assertThatThrownBy {
                                drainWithBudget<Long, DucklakeTable>(
                                    maxRows = 2,
                                    fetch = { planning.listTableVersionsPage(tableId, 0, head, it, 1) },
                                    cursor = { it.beginSnapshot },
                                )
                            }.isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining("budget")
                        },
                    )
                }

                // Aggregate page text budget: 9000-char name on version 2 refuses at limit=1024 (no partial list),
                // succeeds untruncated at limit=1, and keeps the readSession healthy.
                val wideName = "w".repeat(9000)
                f.metadata("UPDATE ducklake_table SET table_name='$wideName' WHERE table_id=$tableId AND table_name='b'")
                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val planning = c.readPlanningMetadata()
                            assertThatThrownBy { planning.listTableVersionsPage(tableId, 0, head, null, 1024) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining("text")
                            assertThat(c.getSnapshot(head)).isNotNull()

                            val drained = drain<Long, DucklakeTable>(
                                { planning.listTableVersionsPage(tableId, 0, head, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(drained.map { it.tableName }).containsExactly("a", wideName, "c")
                        },
                    )
                }

                // Per-cell text hard limit (>16384 chars) on row 2 refuses even at limit=1 via lookahead: no partial list.
                f.metadata(
                    "UPDATE ducklake_table SET table_name='${"z".repeat(16385)}' WHERE table_id=$tableId AND table_name='$wideName'",
                )
                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val planning = c.readPlanningMetadata()
                            assertThatThrownBy { planning.listTableVersionsPage(tableId, 0, head, null, 1) }
                                .isInstanceOf(DucklakeInvalidOperationException::class.java)
                                .hasMessageContaining("text")
                            assertThat(c.getSnapshot(head)).isNotNull()
                        },
                    )
                }
            }
        }
    }

    interface NativeContract : Contract {
        override fun expireSnapshot(f: ReadAcceptanceFixture, snapshotId: Long) {
            f.native("CALL ducklake_expire_snapshots('lake', versions => [$snapshotId])")
        }

        @Test
        fun nestedStructAddDropAndTypeEvolutionKeepParentUnchangedAcrossLimitOnePages() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.nested_t(id INTEGER, s STRUCT(a INTEGER, b VARCHAR))")
                val s0 = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
                val tableId = f.reader().use { c ->
                    c.readSession(Supplier { c.getTable("main", "nested_t", s0)!!.tableId })
                }

                f.native("ALTER TABLE lake.nested_t ADD COLUMN s.c INTEGER")
                val sAdd = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }

                f.native("ALTER TABLE lake.nested_t ALTER s TYPE STRUCT(a BIGINT, b VARCHAR, c INTEGER)")
                val sType = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }

                f.native("ALTER TABLE lake.nested_t DROP COLUMN s.c")
                val sDrop = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }

                f.reader().use { c ->
                    c.readSession(
                        Supplier {
                            val planning = c.readPlanningMetadata()
                            val viaPlanning = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { planning.listColumnVersionsPage(tableId, 0, sDrop, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            val viaCatalog = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { c.listColumnVersionsPage(tableId, 0, sDrop, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            assertThat(viaCatalog).containsExactlyElementsOf(viaPlanning)

                            val parentRows = viaPlanning.filter { it.columnName == "s" }
                            assertThat(parentRows).hasSize(1)
                            val parent = parentRows.single()
                            assertThat(parent.parentColumn).isNull()
                            assertThat(parent.columnType).isEqualTo("struct")
                            assertThat(parent.beginSnapshot).isEqualTo(s0)
                            assertThat(parent.endSnapshot).isNull()

                            val childA = viaPlanning.filter { it.columnName == "a" }
                            assertThat(childA.map { Triple(it.columnType, it.beginSnapshot, it.endSnapshot) })
                                .containsExactly(
                                    Triple("int32", s0, sType),
                                    Triple("int64", sType, null),
                                )
                            assertThat(childA.map { it.parentColumn }).containsOnly(parent.columnId)
                            assertThat(childA[0].columnId).isEqualTo(childA[1].columnId)

                            val childC = viaPlanning.filter { it.columnName == "c" }
                            assertThat(childC).hasSize(1)
                            assertThat(childC.single().parentColumn).isEqualTo(parent.columnId)
                            assertThat(childC.single().beginSnapshot).isEqualTo(sAdd)
                            assertThat(childC.single().endSnapshot).isEqualTo(sDrop)

                            // Exact interval boundaries on nested child rows.
                            val atS0 = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { planning.listColumnVersionsPage(tableId, s0, s0, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            assertThat(atS0.map { it.columnName to it.columnType })
                                .containsExactlyInAnyOrder(
                                    "id" to "int32",
                                    "s" to "struct",
                                    "a" to "int32",
                                    "b" to "varchar",
                                )

                            val atDrop = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { planning.listColumnVersionsPage(tableId, sDrop, sDrop, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            assertThat(atDrop.map { it.columnName to it.columnType })
                                .containsExactlyInAnyOrder(
                                    "id" to "int32",
                                    "s" to "struct",
                                    "a" to "int64",
                                    "b" to "varchar",
                                )
                        },
                    )
                }
            }
        }
    }

    @Test
    fun duplicateCursorKeysRejectAtLookaheadBoundaryWithoutReturningPartialPage() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER)")
            val (head, table) = f.reader().use { c ->
                c.readSession(Supplier { c.currentSnapshotId to c.getTable("main", "t", c.currentSnapshotId)!! })
            }
            // Duplicate (table_id, begin_snapshot) row on ducklake_table.
            f.metadata(
                "INSERT INTO ducklake_table(table_id,table_uuid,begin_snapshot,end_snapshot,schema_id,table_name,path,path_is_relative) " +
                    "SELECT table_id,table_uuid,begin_snapshot,end_snapshot,schema_id,'t_dup',path,path_is_relative " +
                    "FROM ducklake_table WHERE table_id=${table.tableId}",
            )
            // Duplicate (schema_uuid, begin_snapshot) row on ducklake_schema (distinct schema_id PK).
            f.metadata(
                "INSERT INTO ducklake_schema(schema_id,schema_uuid,begin_snapshot,end_snapshot,schema_name,path,path_is_relative,parent_schema_id) " +
                    "SELECT ${table.schemaId + 700},schema_uuid,begin_snapshot,end_snapshot,'s_dup',path,path_is_relative,parent_schema_id " +
                    "FROM ducklake_schema WHERE schema_id=${table.schemaId}",
            )
            // Duplicate (table_id, begin_snapshot, column_id) row on ducklake_column.
            f.metadata(
                "INSERT INTO ducklake_column(column_id,begin_snapshot,end_snapshot,table_id,column_order,column_name,column_type,initial_default,default_value,nulls_allowed,parent_column,default_value_type) " +
                    "SELECT column_id,begin_snapshot,end_snapshot,table_id,column_order,'i_dup',column_type,initial_default,default_value,nulls_allowed,parent_column,default_value_type " +
                    "FROM ducklake_column WHERE table_id=${table.tableId}",
            )
            f.reader().use { c ->
                c.readSession(
                    Supplier {
                        val planning = c.readPlanningMetadata()
                        assertThatThrownBy { planning.listTableVersionsPage(table.tableId, 0, head, null, 1) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("Duplicate")
                        assertThatThrownBy { planning.listSchemaVersionsPage(table.schemaId, 0, head, null, 1) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("Duplicate")
                        assertThatThrownBy { planning.listColumnVersionsPage(table.tableId, 0, head, null, 1) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                            .hasMessageContaining("Duplicate")
                        assertThat(c.getSnapshot(head)).isNotNull()
                    },
                )
            }
        }
    }

    @Test
    fun wideColumnInitialDefaultRequiresSmallerPageIn11WithoutReturningPartialList() {
        ReadAcceptanceFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB).use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER, v VARCHAR)")
            val literal = "x".repeat(8000)
            f.metadata("UPDATE ducklake_column SET initial_default='$literal' WHERE column_name='v'")
            f.reader().use { c ->
                c.readSession(
                    Supplier {
                        val head = c.currentSnapshotId
                        val table = c.getTable("main", "t", head)!!
                        val planning = c.readPlanningMetadata()
                        assertThatThrownBy { planning.listColumnVersionsPage(table.tableId, 0, head, null, 1024) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("text")
                        val drained = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                            { planning.listColumnVersionsPage(table.tableId, 0, head, it, 1) },
                            { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                        )
                        assertThat(drained.single { it.columnName == "v" }.initialDefault).isEqualTo(literal)
                    },
                )
            }
        }
    }

    @Test
    fun planningMetadataVersionPagesRefuseLegacy10Catalogs() {
        Spec11DuckDbBackendFixture(Spec11ReadRoute.LOCAL_DUCKDB, formatVersion = "1.0").use { f ->
            f.native("CREATE TABLE lake.t(i INTEGER)")
            f.reader(enableFinal11Reads = true).use { c ->
                c.readSession(
                    Supplier {
                        val head = c.currentSnapshotId
                        val table = c.getTable("main", "t", head)!!
                        val planning = c.readPlanningMetadata()
                        assertThatThrownBy { planning.listTableVersionsPage(table.tableId, 0, head, null, 1) }
                            .isInstanceOf(DucklakeInvalidOperationException::class.java)
                            .hasMessageContaining("final-1.1")
                        // Concrete JdbcDucklakeCatalog methods still serve the legacy 1.0 catalog.
                        assertThat(c.listTableVersionsPage(table.tableId, 0, head, null, 1).map { it.tableName })
                            .containsExactly("t")
                    },
                )
            }
        }
    }

    @Test
    fun readSessionPinsVersionHistoryPagesAgainstConcurrentCommitsOnPostgres() {
        ReadAcceptanceFixture.Postgres().use { f ->
            f.native("CREATE TABLE lake.a(i INTEGER)")
            f.native("ALTER TABLE lake.a RENAME TO b")
            f.reader().use { c ->
                c.readSession(
                    Supplier {
                        val pinnedHead = c.currentSnapshotId
                        val tableId = c.getTable("main", "b", pinnedHead)!!.tableId
                        val planning = c.readPlanningMetadata()
                        val firstPage = planning.listTableVersionsPage(tableId, 0, pinnedHead, null, 1)
                        assertThat(firstPage.map { it.tableName }).containsExactly("a")

                        // Concurrent rename after the readSession snapshot was established.
                        f.native("ALTER TABLE lake.b RENAME TO c")

                        val rest = drain<Long, DucklakeTable>(
                            { after ->
                                planning.listTableVersionsPage(
                                    tableId,
                                    0,
                                    pinnedHead,
                                    after ?: firstPage.single().beginSnapshot,
                                    1,
                                )
                            },
                            { it.beginSnapshot },
                        )
                        assertThat(rest.map { it.tableName to it.endSnapshot }).containsExactly("b" to null)
                        assertThat(c.currentSnapshotId).isEqualTo(pinnedHead)
                    },
                )
                // A fresh readSession sees the concurrent rename to c.
                val afterSession = c.readSession(
                    Supplier {
                        val head = c.currentSnapshotId
                        val tableId = c.getTable("main", "c", head)!!.tableId
                        drain<Long, DucklakeTable>(
                            { c.readPlanningMetadata().listTableVersionsPage(tableId, 0, head, it, 1) },
                            { it.beginSnapshot },
                        )
                    },
                )
                assertThat(afterSession.map { it.tableName }).containsExactly("a", "b", "c")
            }
        }
    }

    @Test
    fun mysqlMixedCaseSchemaUuidUnderBinaryCollationDrainsRenameChainWithLimitOne() {
        ReadAcceptanceFixture.MySql().use { f ->
            f.native("CREATE SCHEMA lake.s1")
            val s1Create = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }
            val s1 = f.reader().use { c -> c.readSession(Supplier { c.getSchema("s1", s1Create)!! }) }
            f.native("CREATE SCHEMA lake.other")
            val otherSnap = f.reader().use { c -> c.readSession(Supplier { c.currentSnapshotId }) }

            f.metadata("ALTER TABLE ducklake_schema MODIFY COLUMN schema_uuid TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin")
            val s2Rename = otherSnap + 1
            val s3Rename = otherSnap + 2
            val s2Id = s1.schemaId + 200
            val s3Id = s1.schemaId + 201
            for ((snap, nextCat) in listOf(s2Rename to s2Id + 1, s3Rename to s3Id + 1)) {
                f.metadata(
                    "INSERT INTO ducklake_snapshot(snapshot_id,snapshot_time,schema_version,next_catalog_id,next_file_id) " +
                        "SELECT $snap,snapshot_time,schema_version+${snap - otherSnap},$nextCat,next_file_id " +
                        "FROM ducklake_snapshot WHERE snapshot_id=$otherSnap",
                )
            }
            val canonical = s1.schemaUuid.toString().lowercase(Locale.ROOT)
            val upper = canonical.uppercase(Locale.ROOT)
            val mixed = canonical.mapIndexed { idx, ch ->
                if (idx % 2 == 0) ch.uppercaseChar() else ch
            }.joinToString("")
            f.metadata("UPDATE ducklake_schema SET schema_uuid='$upper',end_snapshot=$s2Rename WHERE schema_id=${s1.schemaId}")
            f.metadata(
                "INSERT INTO ducklake_schema(schema_id,schema_uuid,begin_snapshot,end_snapshot,schema_name,path,path_is_relative,parent_schema_id) " +
                    "SELECT $s2Id,'$mixed',$s2Rename,$s3Rename,'s2',path,path_is_relative,parent_schema_id " +
                    "FROM ducklake_schema WHERE schema_id=${s1.schemaId}",
            )
            f.metadata(
                "INSERT INTO ducklake_schema(schema_id,schema_uuid,begin_snapshot,end_snapshot,schema_name,path,path_is_relative,parent_schema_id) " +
                    "SELECT $s3Id,'$canonical',$s3Rename,NULL,'s3',path,path_is_relative,parent_schema_id " +
                    "FROM ducklake_schema WHERE schema_id=${s1.schemaId}",
            )

            // Confirm binary collation is actually active on schema_uuid (plain lowercase match sees only 1 of 3 rows).
            assertThat(f.metadataRows("SELECT schema_id FROM ducklake_schema WHERE schema_uuid='$canonical'"))
                .containsExactly(listOf(s3Id.toString()))

            val expected = listOf(
                listOf(s1.schemaId, "s1", s1Create, s2Rename),
                listOf(s2Id, "s2", s2Rename, s3Rename),
                listOf(s3Id, "s3", s3Rename, null),
            )
            f.reader().use { c ->
                c.readSession(
                    Supplier {
                        val head = c.currentSnapshotId
                        val planning = c.readPlanningMetadata()
                        for (queryId in listOf(s1.schemaId, s2Id, s3Id)) {
                            val viaPlanning = drain<Long, DucklakeSchema>(
                                { planning.listSchemaVersionsPage(queryId, 0, head, it, 1) },
                                { it.beginSnapshot },
                            )
                            val viaCatalog = drain<Long, DucklakeSchema>(
                                { c.listSchemaVersionsPage(queryId, 0, head, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(viaCatalog).containsExactlyElementsOf(viaPlanning)
                            assertThat(
                                viaPlanning.map { listOf(it.schemaId, it.schemaName, it.beginSnapshot, it.endSnapshot) },
                            ).containsExactlyElementsOf(expected)
                            assertThat(viaPlanning.map { it.schemaUuid }).containsOnly(s1.schemaUuid)
                        }
                    },
                )
            }
        }
    }

    companion object {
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
            error("Version-history page did not terminate")
        }

        private fun <C, T> drainWithBudget(maxRows: Int, fetch: (C?) -> List<T>, cursor: (T) -> C): List<T> {
            val rows = mutableListOf<T>()
            var after: C? = null
            while (true) {
                val page = fetch(after)
                if (page.isEmpty()) return rows
                if (rows.size + page.size > maxRows) {
                    throw DucklakeInvalidOperationException("Planning row budget ($maxRows) exceeded")
                }
                rows.addAll(page)
                after = cursor(page.last())
            }
        }
    }
}
