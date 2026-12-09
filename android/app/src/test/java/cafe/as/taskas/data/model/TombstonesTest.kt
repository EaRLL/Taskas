package cafe.`as`.taskas.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Надгробия: upsert/remove/ids — как `UpsertTombstone` на десктопе. */
class TombstonesTest {

    @Test
    fun `upsert adds new tombstone`() {
        val result = Tombstones.upsert(emptyList(), "a", "2026_01_01_10_00_00_000")

        assertEquals(1, result.size)
        assertEquals("a", result.single().id)
        assertEquals("2026_01_01_10_00_00_000", result.single().modified)
    }

    @Test
    fun `upsert updates existing timestamp instead of duplicating`() {
        val initial = listOf(Tombstone("a", "2026_01_01_10_00_00_000"))

        val result = Tombstones.upsert(initial, "a", "2026_01_01_12_00_00_000")

        assertEquals(1, result.size)
        assertEquals("2026_01_01_12_00_00_000", result.single().modified)
    }

    @Test
    fun `upsert keeps other tombstones`() {
        val initial = listOf(Tombstone("a", "t1"), Tombstone("b", "t2"))

        val result = Tombstones.upsert(initial, "c", "t3")

        assertEquals(listOf("a", "b", "c"), result.map { it.id })
    }

    @Test
    fun `upsert ignores empty id`() {
        val result = Tombstones.upsert(emptyList(), "", "t")

        assertTrue(result.isEmpty())
    }

    @Test
    fun `remove clears tombstones of resurrected ids`() {
        val initial = listOf(Tombstone("a", "t1"), Tombstone("b", "t2"))

        val result = Tombstones.remove(initial, setOf("a"))

        assertEquals(listOf("b"), result.map { it.id })
    }

    @Test
    fun `ids returns set`() {
        val list = listOf(Tombstone("a", "t1"), Tombstone("b", "t2"), Tombstone("a", "t3"))

        assertEquals(setOf("a", "b"), Tombstones.ids(list))
    }
}
