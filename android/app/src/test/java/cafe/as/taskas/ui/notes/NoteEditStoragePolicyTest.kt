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

    // ------------------------------------------------------------------
    // RA-11: раздельные modified (метаданные) и textModified (текст)
    // ------------------------------------------------------------------

    private val t1 = "2026_11_22_10_00_00_000"
    private val now = "2026_11_22_12_00_00_000"

    @Test
    fun `title-only edit keeps text timestamp and hasText`() {
        val stamps = NoteEditStoragePolicy.savedTimestamps(
            isNew = false,
            title = "новый заголовок", lastSavedTitle = "старый заголовок",
            text = "текст", lastSavedText = "текст",
            existingModified = t1, existingTextModified = t1, existingHasText = true,
            now = now
        )
        assertEquals(now, stamps.modified)
        assertEquals("текст не менялся — textModified прежний", t1, stamps.textModified)
        assertTrue(stamps.hasText)
    }

    @Test
    fun `text-only edit keeps metadata timestamp`() {
        val stamps = NoteEditStoragePolicy.savedTimestamps(
            isNew = false,
            title = "заголовок", lastSavedTitle = "заголовок",
            text = "новый текст", lastSavedText = "старый текст",
            existingModified = t1, existingTextModified = t1, existingHasText = true,
            now = now
        )
        assertEquals("заголовок не менялся — modified прежний", t1, stamps.modified)
        assertEquals(now, stamps.textModified)
        assertTrue(stamps.hasText)
    }

    @Test
    fun `editing both title and text updates both timestamps`() {
        val stamps = NoteEditStoragePolicy.savedTimestamps(
            isNew = false,
            title = "новый", lastSavedTitle = "старый",
            text = "новый текст", lastSavedText = "старый текст",
            existingModified = t1, existingTextModified = t1, existingHasText = true,
            now = now
        )
        assertEquals(now, stamps.modified)
        assertEquals(now, stamps.textModified)
    }

    @Test
    fun `title-only edit of metadata-only note does not create text`() {
        val stamps = NoteEditStoragePolicy.savedTimestamps(
            isNew = false,
            title = "новый", lastSavedTitle = "старый",
            text = "", lastSavedText = "",
            existingModified = t1, existingTextModified = "", existingHasText = false,
            now = now
        )
        assertEquals(now, stamps.modified)
        assertEquals("", stamps.textModified)
        assertFalse("metadata-only заметка не должна получить текст", stamps.hasText)
    }

    @Test
    fun `new note sets both timestamps and has text`() {
        val stamps = NoteEditStoragePolicy.savedTimestamps(
            isNew = true,
            title = "заголовок", lastSavedTitle = "",
            text = "", lastSavedText = "",
            existingModified = "", existingTextModified = "", existingHasText = false,
            now = now
        )
        assertEquals(now, stamps.modified)
        assertEquals(now, stamps.textModified)
        assertTrue(stamps.hasText)
    }

    @Test
    fun `saving without changes does not move timestamps`() {
        val stamps = NoteEditStoragePolicy.savedTimestamps(
            isNew = false,
            title = "заголовок", lastSavedTitle = "заголовок",
            text = "текст", lastSavedText = "текст",
            existingModified = t1,
            existingTextModified = "2026_11_22_10_00_00_500",
            existingHasText = true,
            now = now
        )
        assertEquals(t1, stamps.modified)
        assertEquals("2026_11_22_10_00_00_500", stamps.textModified)
        assertTrue(stamps.hasText)
    }
}
