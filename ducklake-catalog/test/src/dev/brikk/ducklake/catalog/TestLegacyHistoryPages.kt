package dev.brikk.ducklake.catalog

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.function.Supplier

internal class TestLegacyHistoryPages {
    @Nested inner class Local : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.LOCAL_DUCKDB) })
    @Nested inner class NativeQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.NATIVE_QUACK) })
    @Nested inner class JavaQuack : Contract({ LegacyWriteFixture.Duck(Spec11ReadRoute.JAVA_QUACK) })
    @Nested inner class Postgres : Contract({ LegacyWriteFixture.Postgres() })
    @Nested inner class MySql : Contract({ LegacyWriteFixture.MySql() })

    abstract class Contract(private val fixture: () -> LegacyWriteFixture) {
        @Test
        fun legacyPagesPreserveAscendingKeysAndExpiredConflictHistory() {
            fixture().use { f ->
                f.seed()
                f.reader().use { c ->
                    c.createSchema("first")
                    c.createSchema("second")
                    c.createSchema("third")
                    val expired = c.listSnapshotChanges().first { it.snapshotId < c.currentSnapshotId }.snapshotId
                    c.expireSnapshots(setOf(expired), 0)
                    assertThat(c.getSnapshot(expired)).isNull()
                    c.readSession(Supplier {
                        assertThat(history({ c.listSnapshotsPage(it, 1) }, { it.snapshotId }))
                            .containsExactlyElementsOf(c.listSnapshots().sortedBy { it.snapshotId })
                        val changes = history({ c.listSnapshotChangesPage(it, 1) }, { it.snapshotId })
                        assertThat(changes).containsExactlyElementsOf(c.listSnapshotChanges().sortedBy { it.snapshotId })
                        assertThat(changes.map { it.snapshotId }).contains(expired)
                    })
                    // Legacy callers may use individual pages without opting into the 1.1 reader.
                    assertThat(c.listSnapshotsPage(null, 1)).hasSize(1)
                    assertThat(c.listSnapshotsPage(Long.MAX_VALUE, 1)).isEmpty()
                    assertThat(c.listSnapshotChangesPage(Long.MAX_VALUE, 1)).isEmpty()
                    for (limit in listOf(0, -1, 1025)) {
                        assertThatThrownBy { c.listSnapshotsPage(null, limit) }.isInstanceOf(IllegalArgumentException::class.java)
                        assertThatThrownBy { c.listSnapshotChangesPage(null, limit) }.isInstanceOf(IllegalArgumentException::class.java)
                    }
                    assertThatThrownBy { c.listSnapshotsPage(-1, 1) }.isInstanceOf(IllegalArgumentException::class.java)
                    assertThatThrownBy { c.listSnapshotChangesPage(-1, 1) }.isInstanceOf(IllegalArgumentException::class.java)
                }
            }
        }

        @Test
        fun legacyPagesBoundTextAndNeverInventMissingSnapshotCounters() {
            fixture().use { f ->
                f.native("CREATE TABLE lake.t(i INTEGER)")
                val head = f.reader().use { it.currentSnapshotId }
                f.metadata("UPDATE ducklake_snapshot_changes SET commit_message='${"x".repeat(16385)}' WHERE snapshot_id=$head")
                f.reader().use { c ->
                    assertThatThrownBy { c.listSnapshotChangesPage(head - 1, 1) }
                        .isInstanceOf(DucklakeInvalidOperationException::class.java).hasMessageContaining("text")
                }
                for (value in listOf("NULL", "-1")) {
                    f.metadata("UPDATE ducklake_snapshot SET next_file_id=$value WHERE snapshot_id=$head")
                    f.reader().use { c ->
                        assertThatThrownBy { c.listSnapshotsPage(head - 1, 1) }
                            .isInstanceOf(DucklakeCatalogCorruptionException::class.java)
                    }
                }
            }
        }
    }

    companion object {
        private fun <T> history(page: (Long?) -> List<T>, key: (T) -> Long): List<T> = buildList {
            var after: Long? = null
            repeat(100) {
                val rows = page(after)
                if (rows.isEmpty()) return@buildList
                addAll(rows)
                after = key(rows.last())
            }
            error("History page did not advance")
        }
    }
}
