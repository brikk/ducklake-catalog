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

import com.fasterxml.jackson.databind.ObjectMapper
import io.airlift.json.JsonCodec
import io.airlift.json.JsonCodecFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** The production airlift codec is the wire-format oracle, including omitted nullable fields and record components. */
class TestJacksonWireFormat {
    private fun <T> codec(type: Class<T>): JsonCodec<T> = JsonCodecFactory().jsonCodec(type)

    /** Serialize through the airlift codec and assert the JSON is byte-for-byte the golden. */
    private fun <T> assertJson(type: Class<T>, instance: T, golden: String) {
        assertThat(codec(type).toJson(instance)).isEqualTo(golden)
    }

    /** Assert `fromJson(toJsonBytes(instance)) == instance` through the airlift codec. */
    private fun <T> assertRoundTrip(type: Class<T>, instance: T) {
        val c = codec(type)
        assertThat(c.fromJson(c.toJsonBytes(instance))).isEqualTo(instance)
    }

    @Test
    fun columnOptionalPresent() {
        val instance = DucklakeColumn(7L, 1L, 9L, 3L, 0L, "id", "BIGINT", true, 2L)
        assertJson(
            DucklakeColumn::class.java,
            instance,
            """{"columnId":7,"beginSnapshot":1,"endSnapshot":9,"tableId":3,"columnOrder":0,""" +
                """"columnName":"id","columnType":"BIGINT","nullsAllowed":true,"parentColumn":2}""",
        )
        assertRoundTrip(DucklakeColumn::class.java, instance)
    }

    @Test
    fun columnOptionalEmpty() {
        val instance = DucklakeColumn(7L, 1L, null, 3L, 0L, "id", "BIGINT", true, null)
        assertJson(
            DucklakeColumn::class.java,
            instance,
            """{"columnId":7,"beginSnapshot":1,"tableId":3,"columnOrder":0,""" +
                """"columnName":"id","columnType":"BIGINT","nullsAllowed":true}""",
        )
        assertRoundTrip(DucklakeColumn::class.java, instance)
    }

    @Test
    fun fileColumnStatsOptionalPresent() {
        val instance = DucklakeFileColumnStats(1L, 512L, 100L, 5L, "a", "z", false)
        assertJson(
            DucklakeFileColumnStats::class.java,
            instance,
            """{"columnId":1,"columnSizeBytes":512,"valueCount":100,"nullCount":5,""" +
                """"minValue":"a","maxValue":"z","containsNan":false}""",
        )
        assertRoundTrip(DucklakeFileColumnStats::class.java, instance)
    }

    @Test
    fun fileColumnStatsOptionalEmpty() {
        val instance = DucklakeFileColumnStats(1L, 512L, 100L, 5L, null, null, true)
        assertJson(
            DucklakeFileColumnStats::class.java,
            instance,
            """{"columnId":1,"columnSizeBytes":512,"valueCount":100,"nullCount":5,"containsNan":true}""",
        )
        assertRoundTrip(DucklakeFileColumnStats::class.java, instance)
    }

    @Test
    fun fileColumnStatsUnknownCountsAndNanAreOmitted() {
        // unknown statistics are nullable and simply absent on the wire; absent fields read back as null.
        val instance = DucklakeFileColumnStats(1L, 512L, null, null, "a", "z", null)
        assertJson(
            DucklakeFileColumnStats::class.java,
            instance,
            """{"columnId":1,"columnSizeBytes":512,"minValue":"a","maxValue":"z"}""",
        )
        assertRoundTrip(DucklakeFileColumnStats::class.java, instance)
    }

    @Test
    fun deleteFragment() {
        val instance = DucklakeDeleteFragment(11L, "del.parquet", 5L, 1024L, 200L, 2L)
        assertJson(
            DucklakeDeleteFragment::class.java,
            instance,
            """{"dataFileId":11,"path":"del.parquet","deleteCount":5,""" +
                """"fileSizeBytes":1024,"footerSize":200,"newDeleteCount":2,"format":"parquet"}""",
        )
        assertRoundTrip(DucklakeDeleteFragment::class.java, instance)

        // Puffin variant round-trips with the explicit format too.
        assertRoundTrip(DucklakeDeleteFragment::class.java,
            DucklakeDeleteFragment(11L, "del.puffin", 5L, 1024L, 0L, 2L, "puffin"))

        // Snapshot-tagged variant round-trips with both embedded bounds preserved.
        val tagged = DucklakeDeleteFragment(11L, "del-tagged.parquet", 5L, 1024L, 200L, 2L, "parquet", 3L, 7L)
        assertJson(
            DucklakeDeleteFragment::class.java,
            tagged,
            """{"dataFileId":11,"path":"del-tagged.parquet","deleteCount":5,""" +
                """"fileSizeBytes":1024,"footerSize":200,"newDeleteCount":2,"format":"parquet",""" +
                """"embeddedSnapshotMin":3,"embeddedSnapshotMax":7}""",
        )
        assertRoundTrip(DucklakeDeleteFragment::class.java, tagged)

        // Half-populated, negative, and inverted embedded snapshot bounds are rejected on deserialization.
        val c = codec(DucklakeDeleteFragment::class.java)
        val base = """{"dataFileId":11,"path":"bad.parquet","deleteCount":1,"fileSizeBytes":64,"footerSize":0,"newDeleteCount":1,"format":"parquet""""
        for (tail in listOf(
            ""","embeddedSnapshotMin":3}""",
            ""","embeddedSnapshotMax":3}""",
            ""","embeddedSnapshotMin":-1,"embeddedSnapshotMax":3}""",
            ""","embeddedSnapshotMin":5,"embeddedSnapshotMax":3}""",
        )) {
            assertThatThrownBy { c.fromJson(base + tail) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun writeFragmentOptionalPresent() {
        val instance = DucklakeWriteFragment(
            "f.parquet", true, "parquet", 1024L, 200L, 100L,
            listOf(DucklakeFileColumnStats(1L, 512L, 100L, 0L, "1", "9", false)),
            mapOf(0 to "US"),
            42L,
            DucklakeNameMap(listOf(DucklakeNameMapEntry("c", 1L))),
        )
        assertJson(
            DucklakeWriteFragment::class.java,
            instance,
            """{"path":"f.parquet","pathIsRelative":true,"fileFormat":"parquet",""" +
                """"fileSizeBytes":1024,"footerSize":200,"recordCount":100,""" +
                """"columnStats":[{"columnId":1,"columnSizeBytes":512,"valueCount":100,""" +
                """"nullCount":0,"minValue":"1","maxValue":"9","containsNan":false}],""" +
                """"partitionValues":{"0":"US"},"partitionId":42,"nameMap":{"entries":[""" +
                """{"sourceName":"c","targetFieldId":1,"isPartition":false,"children":[]}]}}""",
        )
    }

    @Test
    fun writeFragmentOptionalEmpty() {
        val instance = DucklakeWriteFragment("f.parquet", 1024L, 200L, 100L, emptyList())
        assertJson(
            DucklakeWriteFragment::class.java,
            instance,
            """{"path":"f.parquet","pathIsRelative":true,"fileFormat":"parquet",""" +
                """"fileSizeBytes":1024,"footerSize":200,"recordCount":100,""" +
                """"columnStats":[],"partitionValues":{}}""",
        )
        // Round-trips because the empty fragment carries no name map (Optional.empty).
        assertRoundTrip(DucklakeWriteFragment::class.java, instance)
    }

    @Test
    fun partitionFieldArityPresent() {
        val instance = DucklakePartitionField(0, 5L, DucklakePartitionTransform.BUCKET, 8)
        assertJson(
            DucklakePartitionField::class.java,
            instance,
            """{"partitionKeyIndex":0,"columnId":5,"transform":"BUCKET","arity":8}""",
        )
        assertRoundTrip(DucklakePartitionField::class.java, instance)
    }

    @Test
    fun partitionFieldArityEmpty() {
        val instance = DucklakePartitionField(0, 5L, DucklakePartitionTransform.IDENTITY, null)
        assertJson(
            DucklakePartitionField::class.java,
            instance,
            """{"partitionKeyIndex":0,"columnId":5,"transform":"IDENTITY"}""",
        )
        assertRoundTrip(DucklakePartitionField::class.java, instance)
    }

    @Test
    fun partitionSpec() {
        val instance = DucklakePartitionSpec(
            1L, 2L,
            listOf(DucklakePartitionField(0, 5L, DucklakePartitionTransform.IDENTITY, null)),
        )
        assertJson(
            DucklakePartitionSpec::class.java,
            instance,
            """{"partitionId":1,"tableId":2,"fields":[""" +
                """{"partitionKeyIndex":0,"columnId":5,"transform":"IDENTITY"}]}""",
        )
        assertRoundTrip(DucklakePartitionSpec::class.java, instance)
    }

    @Test
    fun partitionFieldSpecArityPresent() {
        val instance = PartitionFieldSpec("c", DucklakePartitionTransform.BUCKET, 4)
        assertJson(
            PartitionFieldSpec::class.java,
            instance,
            """{"columnName":"c","transform":"BUCKET","arity":4}""",
        )
        assertRoundTrip(PartitionFieldSpec::class.java, instance)
    }

    @Test
    fun partitionFieldSpecArityEmpty() {
        val instance = PartitionFieldSpec("c", DucklakePartitionTransform.IDENTITY, null)
        assertJson(
            PartitionFieldSpec::class.java,
            instance,
            """{"columnName":"c","transform":"IDENTITY"}""",
        )
        assertRoundTrip(PartitionFieldSpec::class.java, instance)
    }

    @Test
    fun nameMapEntryRoundTrips() {
        val c = codec(DucklakeNameMapEntry::class.java)
        val instance = DucklakeNameMapEntry("col", 3L, false, listOf(DucklakeNameMapEntry("child", 4L)))
        assertRoundTrip(c, instance)
    }

    @Test
    fun nameMapRoundTrips() {
        val c = codec(DucklakeNameMap::class.java)
        val instance = DucklakeNameMap(listOf(DucklakeNameMapEntry("col", 3L)))
        assertRoundTrip(c, instance)
    }

    private fun <T> assertRoundTrip(c: JsonCodec<T>, instance: T) {
        assertThat(c.fromJson(c.toJsonBytes(instance))).isEqualTo(instance)
    }

    @Test
    fun dataFileOptionalPresent() {
        val instance = DucklakeDataFile(
            1L, 2L, 3L, 4L, 5L, "f.parquet", true, "parquet",
            100L, 1024L, 200L, 0L, 7L, "del.parquet",
            true, 99L, "parquet",
            8L,
        )
        assertJson(
            DucklakeDataFile::class.java,
            instance,
            """{"dataFileId":1,"tableId":2,"beginSnapshot":3,"endSnapshot":4,"fileOrder":5,""" +
                """"path":"f.parquet","pathIsRelative":true,"fileFormat":"parquet","recordCount":100,""" +
                """"fileSizeBytes":1024,"footerSize":200,"rowIdStart":0,"partitionId":7,""" +
                """"deleteFilePath":"del.parquet","deleteFilePathIsRelative":true,""" +
                """"deleteFileFooterSize":99,"deleteFileFormat":"parquet","mappingId":8}""",
        )
        assertRoundTrip(DucklakeDataFile::class.java, instance)
    }

    @Test
    fun dataFileOptionalEmpty() {
        val instance = DucklakeDataFile(
            1L, 2L, 3L, null, 5L, "f.parquet", true, "parquet",
            100L, 1024L, 200L, 0L, null, null,
            null, null, null,
            null,
        )
        assertJson(
            DucklakeDataFile::class.java,
            instance,
            """{"dataFileId":1,"tableId":2,"beginSnapshot":3,"fileOrder":5,""" +
                """"path":"f.parquet","pathIsRelative":true,"fileFormat":"parquet","recordCount":100,""" +
                """"fileSizeBytes":1024,"footerSize":200,"rowIdStart":0}""",
        )
        assertRoundTrip(DucklakeDataFile::class.java, instance)
    }

    @Test
    fun dataFileAbsentRowIdStartRoundTripsWithoutBecomingZero() {
        val instance = DucklakeDataFile(
            1L, 2L, 3L, null, 5L, "rewritten.parquet", true, "parquet",
            4L, 1024L, 200L, null, null, null, null, null, null, null,
        )
        val c = codec(DucklakeDataFile::class.java)
        assertThat(c.toJson(instance)).doesNotContain("rowIdStart")
        assertRoundTrip(c, instance)
        assertThat(c.fromJson(c.toJson(instance)).rowIdStart).isNull()
        val explicitNull = c.toJson(instance).replaceFirst("{", "{\"rowIdStart\":null,")
        assertThat(c.fromJson(explicitNull).rowIdStart).isNull()
        assertThat(c.fromJson(c.toJson(instance.copy(rowIdStart = 0))).rowIdStart).isEqualTo(0L)
    }

    @Test
    fun dataFileUnknownFooterHintsPreserveZeroAndNullAcrossWireRoundTrip() {
        val instance = DucklakeDataFile(
            1L, 2L, 3L, null, 5L, "f.parquet", true, "parquet",
            100L, 1024L, 0L, 0L, null, "del.puffin",
            true, null, "puffin",
            null,
        )
        val c = codec(DucklakeDataFile::class.java)
        val json = c.toJson(instance)
        assertThat(json).contains("\"footerSize\":0").doesNotContain("deleteFileFooterSize")
        val decoded = c.fromJson(json)
        assertThat(decoded).isEqualTo(instance)
        assertThat(decoded.footerSize).isZero()
        assertThat(decoded.deleteFileFooterSize).isNull()
    }

    @Test
    fun snapshotChangeOptionalPresent() {
        val instance = DucklakeSnapshotChange(
            1L, "made", "me",
            "msg", "extra",
        )
        assertJson(
            DucklakeSnapshotChange::class.java,
            instance,
            """{"snapshotId":1,"changesMade":"made","author":"me",""" +
                """"commitMessage":"msg","commitExtraInfo":"extra"}""",
        )
        assertRoundTrip(DucklakeSnapshotChange::class.java, instance)
    }

    @Test
    fun snapshotChangeOptionalEmpty() {
        val instance = DucklakeSnapshotChange(
            1L, null, null,
            null, null,
        )
        assertJson(
            DucklakeSnapshotChange::class.java,
            instance,
            """{"snapshotId":1}""",
        )
        assertRoundTrip(DucklakeSnapshotChange::class.java, instance)
    }

    @Test
    fun columnStatsOptionalPresent() {
        val instance = DucklakeColumnStats(1L, 100L, 5L, 512L, "a", "z")
        assertJson(
            DucklakeColumnStats::class.java,
            instance,
            """{"columnId":1,"totalValueCount":100,"totalNullCount":5,""" +
                """"totalSizeBytes":512,"minValue":"a","maxValue":"z"}""",
        )
        assertRoundTrip(DucklakeColumnStats::class.java, instance)
    }

    @Test
    fun columnStatsOptionalEmpty() {
        val instance = DucklakeColumnStats(1L, 100L, 5L, 512L, null, null)
        assertJson(
            DucklakeColumnStats::class.java,
            instance,
            """{"columnId":1,"totalValueCount":100,"totalNullCount":5,"totalSizeBytes":512}""",
        )
        assertRoundTrip(DucklakeColumnStats::class.java, instance)
    }

    @Test
    fun schemaOptionalPresent() {
        val uuid = java.util.UUID.fromString("00000000-0000-0000-0000-000000000001")
        val instance = DucklakeSchema(
            1L, uuid, 2L, 3L, "sch", "p", true,
        )
        assertJson(
            DucklakeSchema::class.java,
            instance,
            """{"schemaId":1,"schemaUuid":"00000000-0000-0000-0000-000000000001","beginSnapshot":2,""" +
                """"endSnapshot":3,"schemaName":"sch","path":"p","pathIsRelative":true}""",
        )
        assertRoundTrip(DucklakeSchema::class.java, instance)
    }

    @Test
    fun schemaOptionalEmpty() {
        val uuid = java.util.UUID.fromString("00000000-0000-0000-0000-000000000001")
        val instance = DucklakeSchema(
            1L, uuid, 2L, null, "sch", null, null,
        )
        assertJson(
            DucklakeSchema::class.java,
            instance,
            """{"schemaId":1,"schemaUuid":"00000000-0000-0000-0000-000000000001","beginSnapshot":2,""" +
                """"schemaName":"sch"}""",
        )
        assertRoundTrip(DucklakeSchema::class.java, instance)
    }

    @Test
    fun tableOptionalPresent() {
        val uuid = java.util.UUID.fromString("00000000-0000-0000-0000-000000000002")
        val instance = DucklakeTable(
            1L, uuid, 2L, 3L, 4L, "tbl", "p", false,
        )
        assertJson(
            DucklakeTable::class.java,
            instance,
            """{"tableId":1,"tableUuid":"00000000-0000-0000-0000-000000000002","beginSnapshot":2,""" +
                """"endSnapshot":3,"schemaId":4,"tableName":"tbl","path":"p","pathIsRelative":false}""",
        )
        assertRoundTrip(DucklakeTable::class.java, instance)
    }

    @Test
    fun tableOptionalEmpty() {
        val uuid = java.util.UUID.fromString("00000000-0000-0000-0000-000000000002")
        val instance = DucklakeTable(
            1L, uuid, 2L, null, 4L, "tbl", null, null,
        )
        assertJson(
            DucklakeTable::class.java,
            instance,
            """{"tableId":1,"tableUuid":"00000000-0000-0000-0000-000000000002","beginSnapshot":2,""" +
                """"schemaId":4,"tableName":"tbl"}""",
        )
        assertRoundTrip(DucklakeTable::class.java, instance)
    }

    @Test
    fun viewWithAliasesAndTags() {
        val instance = DucklakeView(
            1L, "vu", 2L, "v", "SELECT 1", "duckdb",
            listOf("a", "b"), mapOf("comment" to "c", "trino.column_types" to "\"bigint\""), 3L, 4L,
        )
        assertJson(
            DucklakeView::class.java,
            instance,
            """{"viewId":1,"viewUuid":"vu","schemaId":2,"viewName":"v","sql":"SELECT 1",""" +
                """"dialect":"duckdb","columnAliases":["a","b"],""" +
                """"tags":{"comment":"c","trino.column_types":"\"bigint\""},"beginSnapshot":3,"endSnapshot":4}""",
        )
        assertRoundTrip(DucklakeView::class.java, instance)
        assertThat(instance.comment).isEqualTo("c")
    }

    @Test
    fun viewEmptyAliasesNoTags() {
        val instance = DucklakeView(
            1L, "vu", 2L, "v", "SELECT 1", "duckdb",
            emptyList(), emptyMap(), 3L, null,
        )
        assertJson(
            DucklakeView::class.java,
            instance,
            """{"viewId":1,"viewUuid":"vu","schemaId":2,"viewName":"v","sql":"SELECT 1",""" +
                """"dialect":"duckdb","columnAliases":[],"tags":{},"beginSnapshot":3}""",
        )
        assertRoundTrip(DucklakeView::class.java, instance)
        assertThat(instance.comment).isNull()
    }

    @Test
    fun changeFeedDeletionPreservesLegacyWireAndConstructorsWithTrailingDataFileId() {
        val legacyPositional = DucklakeChangeFeedDeletion(
            5L, 2L, "data.parquet", true, "parquet", 128L, 2048L, 10L, 100L, false,
            "del2.parquet", true, "parquet", 64L, 5L,
            "del1.parquet", true, "parquet", 32L, 3L,
        )
        val legacyNamed = DucklakeChangeFeedDeletion(
            snapshotId = 5L,
            dataFileBeginSnapshot = 2L,
            dataFilePath = "data.parquet",
            dataFilePathIsRelative = true,
            dataFileFormat = "parquet",
            dataFileFooterSize = 128L,
            dataFileSizeBytes = 2048L,
            rowIdStart = 10L,
            recordCount = 100L,
            fullFileDelete = false,
            currentDeletePath = "del2.parquet",
            currentDeletePathIsRelative = true,
            currentDeleteFormat = "parquet",
            currentDeleteFooterSize = 64L,
            currentDeletePartialMax = 5L,
            previousDeletePath = "del1.parquet",
            previousDeletePathIsRelative = true,
            previousDeleteFormat = "parquet",
            previousDeleteFooterSize = 32L,
            previousDeletePartialMax = 3L,
        )
        assertThat(legacyPositional).isEqualTo(legacyNamed)
        assertThat(legacyPositional.dataFileId).isNull()

        val legacyGolden =
            """{"snapshotId":5,"dataFileBeginSnapshot":2,"dataFilePath":"data.parquet",""" +
                """"dataFilePathIsRelative":true,"dataFileFormat":"parquet","dataFileFooterSize":128,""" +
                """"dataFileSizeBytes":2048,"rowIdStart":10,"recordCount":100,"fullFileDelete":false,""" +
                """"currentDeletePath":"del2.parquet","currentDeletePathIsRelative":true,""" +
                """"currentDeleteFormat":"parquet","currentDeleteFooterSize":64,"currentDeletePartialMax":5,""" +
                """"previousDeletePath":"del1.parquet","previousDeletePathIsRelative":true,""" +
                """"previousDeleteFormat":"parquet","previousDeleteFooterSize":32,"previousDeletePartialMax":3}"""
        assertJson(DucklakeChangeFeedDeletion::class.java, legacyPositional, legacyGolden)
        assertRoundTrip(DucklakeChangeFeedDeletion::class.java, legacyPositional)

        val airlift = codec(DucklakeChangeFeedDeletion::class.java)
        val jackson = ObjectMapper()
        assertThat(jackson.writeValueAsString(legacyPositional)).isEqualTo(legacyGolden)
        assertThat(jackson.readValue(legacyGolden, DucklakeChangeFeedDeletion::class.java))
            .isEqualTo(legacyPositional)
        val explicitNullJson = legacyGolden.removeSuffix("}") + ""","dataFileId":null}"""
        assertThat(airlift.fromJson(explicitNullJson)).isEqualTo(legacyPositional)
        assertThat(jackson.readValue(explicitNullJson, DucklakeChangeFeedDeletion::class.java))
            .isEqualTo(legacyPositional)

        for (id in listOf(0L, 42L)) {
            val withId = legacyPositional.copy(dataFileId = id)
            val withIdGolden = legacyGolden.removeSuffix("}") + ""","dataFileId":$id}"""
            assertJson(DucklakeChangeFeedDeletion::class.java, withId, withIdGolden)
            assertRoundTrip(DucklakeChangeFeedDeletion::class.java, withId)
            assertThat(jackson.writeValueAsString(withId)).isEqualTo(withIdGolden)
            assertThat(jackson.readValue(withIdGolden, DucklakeChangeFeedDeletion::class.java)).isEqualTo(withId)
            assertThat(withId.copy(snapshotId = 9L).dataFileId).isEqualTo(id)
        }

        // Java binary compatibility: both the 20-arg compatibility constructor and 21-arg canonical record constructor exist.
        val legacyParamTypes = arrayOf<Class<*>>(
            Long::class.javaPrimitiveType!!,
            Long::class.javaPrimitiveType!!,
            String::class.java,
            Boolean::class.javaPrimitiveType!!,
            String::class.java,
            Long::class.javaPrimitiveType!!,
            Long::class.javaPrimitiveType!!,
            Long::class.javaObjectType,
            Long::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            String::class.java,
            Boolean::class.javaObjectType,
            String::class.java,
            Long::class.javaObjectType,
            Long::class.javaObjectType,
            String::class.java,
            Boolean::class.javaObjectType,
            String::class.java,
            Long::class.javaObjectType,
            Long::class.javaObjectType,
        )
        val legacyCtor = DucklakeChangeFeedDeletion::class.java.getConstructor(*legacyParamTypes)
        val canonicalCtor =
            DucklakeChangeFeedDeletion::class.java.getConstructor(*legacyParamTypes, Long::class.javaObjectType)
        val fromLegacyJava = legacyCtor.newInstance(
            5L, 2L, "data.parquet", true, "parquet", 128L, 2048L, 10L, 100L, false,
            "del2.parquet", true, "parquet", 64L, 5L,
            "del1.parquet", true, "parquet", 32L, 3L,
        )
        val fromCanonicalJava = canonicalCtor.newInstance(
            5L, 2L, "data.parquet", true, "parquet", 128L, 2048L, 10L, 100L, false,
            "del2.parquet", true, "parquet", 64L, 5L,
            "del1.parquet", true, "parquet", 32L, 3L,
            99L,
        )
        assertThat(fromLegacyJava).isEqualTo(legacyPositional)
        assertThat(fromCanonicalJava).isEqualTo(legacyPositional.copy(dataFileId = 99L))
        assertThat(DucklakeChangeFeedDeletion::class.java.recordComponents.map { it.name })
            .hasSize(21)
            .endsWith("previousDeletePartialMax", "dataFileId")
    }
}
