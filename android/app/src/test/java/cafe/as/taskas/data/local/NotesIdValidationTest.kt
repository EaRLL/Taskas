package cafe.`as`.taskas.data.local

import cafe.`as`.taskas.util.DateUtils
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ID заметок: старый цифровой суффикс и новый <UTC>_<16 hex> оба валидны. */
class NotesIdValidationTest {

    @Test
    fun `new generator ids pass note validation`() {
        val id = DateUtils.newTaskId(emptySet())
        assertTrue("новый id должен приниматься: $id", NotesStore.isValidId(id))
        assertTrue(NotesStore.isValidId(DateUtils.newTaskId(emptySet())))
    }

    @Test
    fun `old style ids stay valid`() {
        assertTrue(NotesStore.isValidId("2026_12_20_15_30_45"))
        assertTrue(NotesStore.isValidId("2026_12_20_15_30_45_123"))
        assertTrue(NotesStore.isValidId("2026_12_20_15_30_45_1"))
    }

    @Test
    fun `malformed ids are rejected`() {
        assertFalse(NotesStore.isValidId(""))
        assertFalse(NotesStore.isValidId("../2026_12_20_15_30_45"))
        assertFalse(NotesStore.isValidId("2026_12_20_15_30_45_zzzzzzzzzzzzzzzz"))
        assertFalse(NotesStore.isValidId("2026_12_20_15_30_45_9f3a0c1b2d4e5f6"))
    }
}
