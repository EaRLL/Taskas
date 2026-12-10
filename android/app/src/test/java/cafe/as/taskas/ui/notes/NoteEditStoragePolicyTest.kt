package cafe.`as`.taskas.ui.notes

import cafe.`as`.taskas.data.local.LoadResult
import cafe.`as`.taskas.data.model.NotesFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fail-closed редактор заметок: ошибка чтения не должна выглядеть как пустая
 * заметка и не должна приводить к upsert/созданию нового id.
 */
class NoteEditStoragePolicyTest {

    @Test
    fun `read failure blocks persistence and id allocation`() {
        val failed = LoadResult.Failure(IllegalStateException("SQLite read failed"))
        var writes = 0

        assertFalse(NoteEditStoragePolicy.canPersist(failed))
        assertFalse(
            NoteEditStoragePolicy.persist(failed) {
                writes++
                true
            }
        )
        assertEquals("upsert не должен вызываться при ошибке чтения", 0, writes)
        assertNull(
            "newId не должен выдавать id при ошибке чтения",
            NoteEditStoragePolicy.newId(failed, setOf("2026_11_22_10_00_00_000"))
        )
    }

    @Test
    fun `success allows persistence and new id does not collide`() {
        val existing = setOf("2026_11_22_10_00_00_000")
        val loaded = LoadResult.Success(NotesFile(), empty = true)
        var writes = 0

        assertTrue(NoteEditStoragePolicy.canPersist(loaded))
        assertTrue(
            NoteEditStoragePolicy.persist(loaded) {
                writes++
                true
            }
        )
        assertEquals(1, writes)

        val id = NoteEditStoragePolicy.newId(loaded, existing)
        assertNotNull(id)
        assertFalse("новый id не должен совпадать с существующим", id in existing)
    }
}
