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

internal class TestVersionHistoryPages {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })
    @Nested inner class MySql : Contract({ LegacyWriteFixture.MySql() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun tableRenameChainDropAndIntervalBoundariesDrainWithLimitOne() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    val cols = listOf(TableColumnSpec.leaf("id", "int32", false))
                    c.createTable("main", "a", cols, null, null)
                    val sCreate = c.currentSnapshotId
                    val tableId = c.getTable("main", "a", sCreate)!!.tableId

                    c.renameTable(tableId, "main", "b")
                    val sRename1 = c.currentSnapshotId
                    c.renameTable(tableId, "main", "c")
                    val sRename2 = c.currentSnapshotId

                    c.createTable("main", "d_a", cols, null, null)
                    val dCreate = c.currentSnapshotId
                    val dropTableId = c.getTable("main", "d_a", dCreate)!!.tableId
                    c.renameTable(dropTableId, "main", "d_b")
                    val dRename = c.currentSnapshotId
                    c.dropTable("main", "d_b")
                    val dDrop = c.currentSnapshotId

                    val fullChain = c.readSession(
                        Supplier {
                            drain<Long, DucklakeTable>(
                                { c.listTableVersionsPage(tableId, 0, dDrop, it, 1) },
                                { it.beginSnapshot },
                            )
                        },
                    )
                    assertThat(fullChain.map { Triple(it.tableName, it.beginSnapshot, it.endSnapshot) })
                        .containsExactly(
                            Triple("a", sCreate, sRename1),
                            Triple("b", sRename1, sRename2),
                            Triple("c", sRename2, null),
                        )

                    // Legacy 1.0 callers may also read individual pages outside readSession.
                    assertThat(
                        drain<Long, DucklakeTable>(
                            { c.listTableVersionsPage(tableId, 0, dDrop, it, 1) },
                            { it.beginSnapshot },
                        ),
                    ).containsExactlyElementsOf(fullChain)

                    // Exact inclusive [from, to] interval boundaries for a -> b -> c.
                    assertThat(c.listTableVersionsPage(tableId, 0, sCreate - 1, null, 1)).isEmpty()
                    assertThat(c.listTableVersionsPage(tableId, sCreate, sCreate, null, 10).map { it.tableName })
                        .containsExactly("a")
                    assertThat(c.listTableVersionsPage(tableId, sRename1, sRename1, null, 10).map { it.tableName })
                        .containsExactly("b")
                    assertThat(c.listTableVersionsPage(tableId, sCreate, sRename1, null, 10).map { it.tableName })
                        .containsExactly("a", "b")
                    assertThat(c.listTableVersionsPage(tableId, sRename1, sRename2, null, 10).map { it.tableName })
                        .containsExactly("b", "c")
                    assertThat(c.listTableVersionsPage(tableId, sRename2, sRename2, null, 10).map { it.tableName })
                        .containsExactly("c")

                    // a -> b -> drop: drop snapshot excludes ended versions when from == dDrop,
                    // while [dCreate, dDrop] and [dRename, dDrop] expose endSnapshot == dDrop.
                    val dropHistory = c.readSession(
                        Supplier {
                            drain<Long, DucklakeTable>(
                                { c.listTableVersionsPage(dropTableId, dCreate, dDrop, it, 1) },
                                { it.beginSnapshot },
                            )
                        },
                    )
                    assertThat(dropHistory.map { Triple(it.tableName, it.beginSnapshot, it.endSnapshot) })
                        .containsExactly(
                            Triple("d_a", dCreate, dRename),
                            Triple("d_b", dRename, dDrop),
                        )
                    assertThat(c.listTableVersionsPage(dropTableId, dRename, dDrop, null, 10).map { it.tableName })
                        .containsExactly("d_b")
                    assertThat(c.listTableVersionsPage(dropTableId, dDrop, dDrop, null, 10)).isEmpty()
                    assertThat(c.listTableVersionsPage(999_999L, 0, dDrop, null, 10)).isEmpty()

                    // Expire middle rename snapshot sRename1 while dDrop remains head:
                    // retained history across the expired gap [sCreate, sRename1] still pages cleanly.
                    c.expireSnapshots(setOf(sRename1))
                    assertThat(c.getSnapshot(sRename1)).isNull()
                    val acrossGap = c.readSession(
                        Supplier {
                            drain<Long, DucklakeTable>(
                                { c.listTableVersionsPage(tableId, sCreate, sRename1, it, 1) },
                                { it.beginSnapshot },
                            )
                        },
                    )
                    assertThat(acrossGap.map { it.tableName }).containsExactly("a", "b")
                }
            }
        }

        @Test
        fun schemaRenameHistoryTracksRepointedTableAndPerSchemaVersions() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    c.createSchema("s1")
                    val s1Create = c.currentSnapshotId
                    val schema1 = c.getSchema("s1", s1Create)!!
                    val schemaId1 = schema1.schemaId

                    c.createTable("s1", "t", listOf(TableColumnSpec.leaf("id", "int32", false)), null, null)
                    val tCreate = c.currentSnapshotId
                    val tableId = c.getTable("s1", "t", tCreate)!!.tableId

                    c.renameSchema("s1", "s2")
                    val s2Rename = c.currentSnapshotId
                    val schemaId2 = c.getSchema("s2", s2Rename)!!.schemaId

                    c.renameSchema("s2", "s3")
                    val s3Rename = c.currentSnapshotId
                    val schemaId3 = c.getSchema("s3", s3Rename)!!.schemaId

                    // Drop s3 and recreate a brand-new schema with the same name "s1" (new schema_uuid).
                    c.dropTable("s3", "t")
                    c.dropSchema("s3")
                    val s3Drop = c.currentSnapshotId
                    c.createSchema("s1")
                    val recreatedSnap = c.currentSnapshotId
                    val recreatedSchema = c.getSchema("s1", recreatedSnap)!!
                    assertThat(recreatedSchema.schemaUuid).isNotEqualTo(schema1.schemaUuid)

                    c.readSession(
                        Supplier {
                            val tableVersions = drain<Long, DucklakeTable>(
                                { c.listTableVersionsPage(tableId, 0, recreatedSnap, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(tableVersions.map { Triple(it.schemaId, it.beginSnapshot, it.endSnapshot) })
                                .containsExactly(
                                    Triple(schemaId1, tCreate, s2Rename),
                                    Triple(schemaId2, s2Rename, s3Rename),
                                    Triple(schemaId3, s3Rename, s3Drop - 1),
                                )

                            // Querying by ANY version schemaId (s1, s2, or s3) resolves the logical
                            // schema_uuid and pages all versions s1 -> s2 -> s3 with their stored IDs,
                            // keeping the dropped/recreated same-name schema (new UUID) separate.
                            val expectedLogical = listOf(
                                listOf(schemaId1, "s1", s1Create, s2Rename),
                                listOf(schemaId2, "s2", s2Rename, s3Rename),
                                listOf(schemaId3, "s3", s3Rename, s3Drop),
                            )
                            for (queryId in listOf(schemaId1, schemaId2, schemaId3)) {
                                val versions = drain<Long, DucklakeSchema>(
                                    { c.listSchemaVersionsPage(queryId, 0, recreatedSnap, it, 1) },
                                    { it.beginSnapshot },
                                )
                                assertThat(
                                    versions.map { listOf(it.schemaId, it.schemaName, it.beginSnapshot, it.endSnapshot) },
                                ).containsExactlyElementsOf(expectedLogical)
                                assertThat(versions.map { it.schemaUuid }).containsOnly(schema1.schemaUuid)
                            }

                            // Interval boundaries work across the logical UUID regardless of which version ID is passed.
                            assertThat(c.listSchemaVersionsPage(schemaId3, s1Create, s1Create, null, 1).map { it.schemaName })
                                .containsExactly("s1")
                            assertThat(c.listSchemaVersionsPage(schemaId1, s2Rename, s2Rename, null, 1).map { it.schemaName })
                                .containsExactly("s2")
                            assertThat(
                                drain<Long, DucklakeSchema>(
                                    { c.listSchemaVersionsPage(schemaId1, s2Rename, s3Rename, it, 1) },
                                    { it.beginSnapshot },
                                ).map { it.schemaName },
                            ).containsExactly("s2", "s3")
                            assertThat(c.listSchemaVersionsPage(schemaId1, s3Drop, recreatedSnap, null, 1)).isEmpty()
                            assertThat(c.listSchemaVersionsPage(schemaId1, s3Rename, s3Drop, null, 1).map { it.schemaName })
                                .containsExactly("s3")

                            // Recreated same-name schema has a distinct UUID and stays isolated.
                            val recreatedVersions = drain<Long, DucklakeSchema>(
                                { c.listSchemaVersionsPage(recreatedSchema.schemaId, 0, recreatedSnap, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(recreatedVersions.map { Triple(it.schemaId, it.schemaName, it.beginSnapshot) })
                                .containsExactly(Triple(recreatedSchema.schemaId, "s1", recreatedSnap))
                            assertThat(c.listSchemaVersionsPage(999_999L, 0, recreatedSnap, null, 1)).isEmpty()
                        },
                    )
                }
            }
        }

        @Test
        fun nestedColumnAddDropAndTypeChangesKeepParentUnchangedAndHonorCompositeCursor() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    val structSpec = TableColumnSpec(
                        "s",
                        "struct",
                        true,
                        listOf(
                            TableColumnSpec.leaf("a", "int32", true),
                            TableColumnSpec.leaf("b", "varchar", true),
                        ),
                    )
                    c.createTable("main", "nested_t", listOf(TableColumnSpec.leaf("id", "int32", false), structSpec), null, null)
                    val s0 = c.currentSnapshotId
                    val tableId = c.getTable("main", "nested_t", s0)!!.tableId

                    c.addField(tableId, listOf("s"), TableColumnSpec.leaf("c", "int32", true), false)
                    val sAdd = c.currentSnapshotId

                    c.setFieldType(tableId, listOf("s", "a"), "int64")
                    val sType = c.currentSnapshotId

                    c.dropField(tableId, listOf("s", "c"))
                    val sDrop = c.currentSnapshotId

                    c.readSession(
                        Supplier {
                            val all = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { c.listColumnVersionsPage(tableId, 0, sDrop, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )

                            val parentRows = all.filter { it.columnName == "s" }
                            assertThat(parentRows).hasSize(1)
                            val parent = parentRows.single()
                            assertThat(parent.parentColumn).isNull()
                            assertThat(parent.columnType).isEqualTo("struct")
                            assertThat(parent.beginSnapshot).isEqualTo(s0)
                            assertThat(parent.endSnapshot).isNull()

                            val childA = all.filter { it.columnName == "a" }
                            assertThat(childA.map { Triple(it.columnType, it.beginSnapshot, it.endSnapshot) })
                                .containsExactly(
                                    Triple("int32", s0, sType),
                                    Triple("int64", sType, null),
                                )
                            assertThat(childA.map { it.parentColumn }).containsOnly(parent.columnId)
                            assertThat(childA[0].columnId).isEqualTo(childA[1].columnId)

                            val childB = all.filter { it.columnName == "b" }
                            assertThat(childB).hasSize(1)
                            assertThat(childB.single().parentColumn).isEqualTo(parent.columnId)
                            assertThat(childB.single().beginSnapshot).isEqualTo(s0)
                            assertThat(childB.single().endSnapshot).isNull()

                            val childC = all.filter { it.columnName == "c" }
                            assertThat(childC).hasSize(1)
                            assertThat(childC.single().parentColumn).isEqualTo(parent.columnId)
                            assertThat(childC.single().beginSnapshot).isEqualTo(sAdd)
                            assertThat(childC.single().endSnapshot).isEqualTo(sDrop)

                            // Composite (beginSnapshot, columnId) ordering is strictly ascending.
                            assertThat(all.map { it.beginSnapshot to it.columnId })
                                .isEqualTo(
                                    all.map { it.beginSnapshot to it.columnId }
                                        .sortedWith(compareBy({ it.first }, { it.second })),
                                )

                            // Interval boundaries: exact start/end snapshots.
                            val atS0 = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { c.listColumnVersionsPage(tableId, s0, s0, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            assertThat(atS0.map { it.columnName to it.columnType })
                                .containsExactlyInAnyOrder(
                                    "id" to "int32",
                                    "s" to "struct",
                                    "a" to "int32",
                                    "b" to "varchar",
                                )

                            val atType = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { c.listColumnVersionsPage(tableId, sType, sType, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            assertThat(atType.map { it.columnName to it.columnType })
                                .containsExactlyInAnyOrder(
                                    "id" to "int32",
                                    "s" to "struct",
                                    "a" to "int64",
                                    "b" to "varchar",
                                    "c" to "int32",
                                )

                            val atDrop = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { c.listColumnVersionsPage(tableId, sDrop, sDrop, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            assertThat(atDrop.map { it.columnName to it.columnType })
                                .containsExactlyInAnyOrder(
                                    "id" to "int32",
                                    "s" to "struct",
                                    "a" to "int64",
                                    "b" to "varchar",
                                )

                            val acrossDrop = drain<DucklakeColumnVersionCursor, DucklakeColumn>(
                                { c.listColumnVersionsPage(tableId, sType, sDrop, it, 1) },
                                { DucklakeColumnVersionCursor(it.beginSnapshot, it.columnId) },
                            )
                            assertThat(acrossDrop.filter { it.columnName == "c" }.map { it.endSnapshot })
                                .containsExactly(sDrop)
                        },
                    )
                }
            }
        }

        @Test
        fun guardsRejectInvalidArgumentsOversizedTextAndCorruptLifetimes() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    c.createSchema("extra")
                    c.createTable("main", "t", listOf(TableColumnSpec.leaf("i", "int32", false)), null, null)
                    val snap = c.currentSnapshotId
                    val table = c.getTable("main", "t", snap)!!

                    for (badLimit in listOf(0, -1, 1025)) {
                        assertThatThrownBy { c.listTableVersionsPage(table.tableId, 0, snap, null, badLimit) }
                            .isInstanceOf(IllegalArgumentException::class.java)
                        assertThatThrownBy { c.listSchemaVersionsPage(table.schemaId, 0, snap, null, badLimit) }
                            .isInstanceOf(IllegalArgumentException::class.java)
                        assertThatThrownBy { c.listColumnVersionsPage(table.tableId, 0, snap, null, badLimit) }
                            .isInstanceOf(IllegalArgumentException::class.java)
                    }
                    assertThatThrownBy { c.listTableVersionsPage(-1, 0, snap, null, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listSchemaVersionsPage(-1, 0, snap, null, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listColumnVersionsPage(-1, 0, snap, null, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listTableVersionsPage(table.tableId, snap + 1, snap, null, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listTableVersionsPage(table.tableId, -1, snap, null, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listTableVersionsPage(table.tableId, 0, snap, -1, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listSchemaVersionsPage(table.schemaId, 0, snap, -1, 1) }
                        .isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy {
                        c.listColumnVersionsPage(table.tableId, 0, snap, DucklakeColumnVersionCursor(-1, 0), 1)
                    }.isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy {
                        c.listColumnVersionsPage(table.tableId, 0, snap, DucklakeColumnVersionCursor(0, -1), 1)
                    }.isInstanceOf(IllegalArgumentException::class.java)

                    // Zero-width lifetimes (begin_snapshot = end_snapshot) are visible nowhere and never overlap.
                    val phantomSnap = snap
                    f.metadata(
                        "INSERT INTO ducklake_table(table_id,table_uuid,begin_snapshot,end_snapshot,schema_id,table_name,path,path_is_relative) " +
                            "SELECT table_id,table_uuid,$phantomSnap,$phantomSnap,schema_id,'phantom_t',path,path_is_relative " +
                            "FROM ducklake_table WHERE table_id=${table.tableId}",
                    )
                    f.metadata(
                        "INSERT INTO ducklake_schema(schema_id,schema_uuid,begin_snapshot,end_snapshot,schema_name,path,path_is_relative) " +
                            "SELECT ${table.schemaId + 500},schema_uuid,$phantomSnap,$phantomSnap,'phantom_s',path,path_is_relative " +
                            "FROM ducklake_schema WHERE schema_id=${table.schemaId}",
                    )
                    f.metadata(
                        "INSERT INTO ducklake_column(column_id,begin_snapshot,end_snapshot,table_id,column_order,column_name,column_type,initial_default,default_value,nulls_allowed,parent_column,default_value_type) " +
                            "SELECT column_id + 500,$phantomSnap,$phantomSnap,table_id,column_order + 500,'phantom_c',column_type,initial_default,default_value,nulls_allowed,parent_column,default_value_type " +
                            "FROM ducklake_column WHERE table_id=${table.tableId}",
                    )
                    assertThat(c.listTableVersionsPage(table.tableId, 0, snap, null, 10).map { it.tableName })
                        .containsExactly("t")
                    assertThat(c.listSchemaVersionsPage(table.schemaId, 0, snap, null, 10).map { it.schemaName })
                        .containsExactly("main")
                    assertThat(c.listColumnVersionsPage(table.tableId, 0, snap, null, 10).map { it.columnName })
                        .containsExactly("i")

                    // Corrupt lifetime (end_snapshot < begin_snapshot) must fail loudly.
                    f.metadata(
                        "UPDATE ducklake_table SET end_snapshot=${snap - 1} WHERE table_id=${table.tableId} AND table_name='t'",
                    )
                    assertThatThrownBy { c.listTableVersionsPage(table.tableId, 0, snap, null, 1) }
                        .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                    f.metadata(
                        "UPDATE ducklake_table SET end_snapshot=NULL WHERE table_id=${table.tableId} AND table_name='t'",
                    )

                    // Oversized text must fail instead of truncating.
                    f.metadata(
                        "UPDATE ducklake_table SET table_name='${"x".repeat(16385)}' WHERE table_id=${table.tableId} AND table_name='t'",
                    )
                    assertThatThrownBy { c.listTableVersionsPage(table.tableId, 0, snap, null, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java)
                        .hasMessageContaining("text")
                }
            }
        }
    }

    @Test
    fun mysqlMixedCaseSchemaUuidUnderBinaryCollationDrainsRenameChainWithLimitOne() {
        LegacyWriteFixture.MySql().use { f ->
            f.seed()
            f.metadata("ALTER TABLE ducklake_schema MODIFY COLUMN schema_uuid TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin")
            f.reader().use { c ->
                c.createSchema("s1")
                val s1Create = c.currentSnapshotId
                val schema1 = c.getSchema("s1", s1Create)!!
                c.renameSchema("s1", "s2")
                val s2Rename = c.currentSnapshotId
                val schemaId2 = c.getSchema("s2", s2Rename)!!.schemaId
                c.renameSchema("s2", "s3")
                val s3Rename = c.currentSnapshotId
                val schemaId3 = c.getSchema("s3", s3Rename)!!.schemaId
                c.createSchema("other")
                val head = c.currentSnapshotId

                val canonical = schema1.schemaUuid.toString().lowercase(Locale.ROOT)
                val upper = canonical.uppercase(Locale.ROOT)
                val mixed = canonical.mapIndexed { idx, ch ->
                    if (idx % 2 == 0) ch.uppercaseChar() else ch
                }.joinToString("")
                f.metadata("UPDATE ducklake_schema SET schema_uuid='$upper' WHERE schema_id=${schema1.schemaId}")
                f.metadata("UPDATE ducklake_schema SET schema_uuid='$mixed' WHERE schema_id=$schemaId2")
                f.metadata("UPDATE ducklake_schema SET schema_uuid='$canonical' WHERE schema_id=$schemaId3")

                val expected = listOf(
                    listOf(schema1.schemaId, "s1", s1Create, s2Rename),
                    listOf(schemaId2, "s2", s2Rename, s3Rename),
                    listOf(schemaId3, "s3", s3Rename, null),
                )
                c.readSession(
                    Supplier {
                        for (queryId in listOf(schema1.schemaId, schemaId2, schemaId3)) {
                            val versions = drain<Long, DucklakeSchema>(
                                { c.listSchemaVersionsPage(queryId, 0, head, it, 1) },
                                { it.beginSnapshot },
                            )
                            assertThat(
                                versions.map { listOf(it.schemaId, it.schemaName, it.beginSnapshot, it.endSnapshot) },
                            ).containsExactlyElementsOf(expected)
                            assertThat(versions.map { it.schemaUuid }).containsOnly(schema1.schemaUuid)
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
    }
}
