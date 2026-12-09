package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Применение серверных дельт к локальному состоянию — семантика
 * `ApplyServerTaskDeltas`/`ApplyServerNoteDeltas` десктопа (LWW + надгробия).
 */
class ServerMergeTest {

    private val t10 = "2026_11_22_10_00_00_000"
    private val t11 = "2026_11_22_11_00_00_000"
    private val t12 = "2026_11_22_12_00_00_000"

    private fun task(id: String, text: String = "задача", modified: String = "") =
        Task(id = id, text = text, modified = modified)

    private fun tomb(id: String, modified: String) = Tombstone(id, modified)

    // ------------------------------------------------------------------
    // Задачи
    // ------------------------------------------------------------------

    @Test
    fun `newer server task replaces local and resolves dirty`() {
        val result = ServerMerge.applyTaskDeltas(
            localTasks = listOf(task("a", "локальная", t10)),
            localDeleted = emptyList(),
            serverTasks = listOf(task("a", "серверная", t12)),
            serverDeleted = emptyList()
        )

        assertEquals("серверная", result.tasks.single().text)
        assertTrue(result.resolved.contains("a"))
        assertTrue(result.changed)
    }

    @Test
    fun `older server task does not overwrite newer local`() {
        val result = ServerMerge.applyTaskDeltas(
            localTasks = listOf(task("a", "локальная", t12)),
            localDeleted = emptyList(),
            serverTasks = listOf(task("a", "серверная", t10)),
            serverDeleted = emptyList()
        )

        assertEquals("локальная", result.tasks.single().text)
        assertFalse(result.resolved.contains("a"))
        assertFalse(result.changed)
    }

    @Test
    fun `equal timestamps apply server echo`() {
        val result = ServerMerge.applyTaskDeltas(
            localTasks = listOf(task("a", "локальная", t11)),
            localDeleted = emptyList(),
            serverTasks = listOf(task("a", "эхо", t11)),
            serverDeleted = emptyList()
        )

        assertEquals("эхо", result.tasks.single().text)
        assertTrue(result.resolved.contains("a"))
    }

    @Test
    fun `new server task is added`() {
        val result = ServerMerge.applyTaskDeltas(
            localTasks = emptyList(),
            localDeleted = emptyList(),
            serverTasks = listOf(task("a", "новая", t10)),
            serverDeleted = emptyList()
        )

        assertEquals(1, result.tasks.size)
        assertEquals("a", result.resolved.single())
    }

    @Test
    fun `older server task does not resurrect local tombstone`() {
        val result = ServerMerge.applyTaskDeltas(
            localTasks = emptyList(),
            localDeleted = listOf(tomb("a", t12)),
            serverTasks = listOf(task("a", "старая", t10)),
            serverDeleted = emptyList()
        )

        assertTrue(result.tasks.isEmpty())
        assertEquals(1, result.deleted.size)
    }

    @Test
    fun `newer server task resurrects local tombstone`() {
        val result = ServerMerge.applyTaskDeltas(
            localTasks = emptyList(),
            localDeleted = listOf(tomb("a", t10)),
            serverTasks = listOf(task("a", "свежая", t12)),
            serverDeleted = emptyList()
        )

        assertEquals("свежая", result.tasks.single().text)
        assertTrue(result.deleted.isEmpty())
        assertEquals("a", result.resolved.single())
    }

    @Test
    fun `server tombstone removes older local task`() {
        val result = ServerMerge.applyTaskDeltas(
            localTasks = listOf(task("a", "локальная", t10)),
            localDeleted = emptyList(),
            serverTasks = emptyList(),
            serverDeleted = listOf(tomb("a", t12))
        )

        assertTrue(result.tasks.isEmpty())
        assertEquals("a", result.deleted.single().id)
        assertEquals(t12, result.deleted.single().modified)
        assertEquals("a", result.resolved.single())
    }

    @Test
    fun `server tombstone does not remove newer local task`() {
        val result = ServerMerge.applyTaskDeltas(
            localTasks = listOf(task("a", "локальная", t12)),
            localDeleted = emptyList(),
            serverTasks = emptyList(),
            serverDeleted = listOf(tomb("a", t10))
        )

        assertEquals(1, result.tasks.size)
        assertTrue(result.deleted.isEmpty())
        assertFalse(result.resolved.contains("a"))
    }

    @Test
    fun `newer local tombstone keeps its time`() {
        val result = ServerMerge.applyTaskDeltas(
            localTasks = emptyList(),
            localDeleted = listOf(tomb("a", t12)),
            serverTasks = emptyList(),
            serverDeleted = listOf(tomb("a", t10))
        )

        assertEquals(t12, result.deleted.single().modified)
        assertTrue(result.resolved.contains("a"))
    }

    // ------------------------------------------------------------------
    // Заметки
    // ------------------------------------------------------------------

    private fun note(id: String, title: String = "Заголовок", text: String = "", modified: String = "") =
        Note(id = id, title = title, modified = modified, text = text)

    @Test
    fun `newer note metadata updates title`() {
        val result = ServerMerge.applyNoteDeltas(
            localNotes = listOf(note("n", title = "Старое", modified = t10)),
            localDeleted = emptyList(),
            deltas = listOf(ServerNoteDelta(note("n", title = "Новое", modified = t12), false, "")),
            serverDeleted = emptyList()
        )

        assertEquals("Новое", result.notes.single().title)
        assertEquals(t12, result.notes.single().modified)
        assertTrue(result.resolved.contains("n"))
    }

    @Test
    fun `note text with newer timestamp is applied`() {
        val result = ServerMerge.applyNoteDeltas(
            localNotes = listOf(note("n", text = "старый", modified = t10)),
            localDeleted = emptyList(),
            deltas = listOf(
                ServerNoteDelta(
                    note = note("n", modified = t10, text = "новый"),
                    hasText = true,
                    textModified = t12
                )
            ),
            serverDeleted = emptyList()
        )

        assertEquals("новый", result.notes.single().text)
        // Метаданные равны (>=), поэтому серверная заметка считается применённой;
        // текст применился по своему, более новому updated_at.
        assertTrue(result.resolved.contains("n"))
    }

    @Test
    fun `older note text does not overwrite newer local text`() {
        val result = ServerMerge.applyNoteDeltas(
            localNotes = listOf(note("n", text = "локальный", modified = t12)),
            localDeleted = emptyList(),
            deltas = listOf(
                ServerNoteDelta(
                    note = note("n", modified = t10, text = "серверный"),
                    hasText = true,
                    textModified = t10
                )
            ),
            serverDeleted = emptyList()
        )

        assertEquals("локальный", result.notes.single().text)
    }

    @Test
    fun `text delta without metadata is skipped`() {
        val result = ServerMerge.applyNoteDeltas(
            localNotes = emptyList(),
            localDeleted = emptyList(),
            deltas = listOf(
                ServerNoteDelta(
                    note = Note(id = "n", title = "", text = "текст", modified = t10),
                    hasText = true,
                    textModified = t10
                )
            ),
            serverDeleted = emptyList()
        )

        assertTrue("без метаданных заметку не создаём", result.notes.isEmpty())
    }

    @Test
    fun `new note is added with title fallback`() {
        val result = ServerMerge.applyNoteDeltas(
            localNotes = emptyList(),
            localDeleted = emptyList(),
            deltas = listOf(ServerNoteDelta(note("n", title = "", modified = t10), false, "")),
            serverDeleted = emptyList()
        )

        assertEquals("n", result.notes.single().title)
    }

    @Test
    fun `server note tombstone removes local note`() {
        val result = ServerMerge.applyNoteDeltas(
            localNotes = listOf(note("n", modified = t10)),
            localDeleted = emptyList(),
            deltas = emptyList(),
            serverDeleted = listOf(tomb("n", t12))
        )

        assertTrue(result.notes.isEmpty())
        assertEquals("n", result.deleted.single().id)
        assertTrue(result.resolved.contains("n"))
    }

    @Test
    fun `older server note tombstone does not remove newer local note`() {
        val result = ServerMerge.applyNoteDeltas(
            localNotes = listOf(note("n", modified = t12)),
            localDeleted = emptyList(),
            deltas = emptyList(),
            serverDeleted = listOf(tomb("n", t10))
        )

        assertEquals(1, result.notes.size)
        assertTrue(result.deleted.isEmpty())
    }

    @Test
    fun `no deltas means no changes`() {
        val tasks = ServerMerge.applyTaskDeltas(
            listOf(task("a", modified = t10)), emptyList(), emptyList(), emptyList()
        )
        val notes = ServerMerge.applyNoteDeltas(
            listOf(note("n", modified = t10)), emptyList(), emptyList(), emptyList()
        )

        assertFalse(tasks.changed)
        assertFalse(notes.changed)
        assertTrue(tasks.resolved.isEmpty())
        assertTrue(notes.resolved.isEmpty())
    }

    @Test
    fun `tombstone upsert keeps newest`() {
        val list = mutableListOf(tomb("a", t12))
        ServerMerge.upsertTombstone(list, "a", t10)
        assertEquals(t12, list.single().modified)
        ServerMerge.upsertTombstone(list, "a", "2026_11_22_13_00_00_000")
        assertEquals("2026_11_22_13_00_00_000", list.single().modified)
        ServerMerge.upsertTombstone(list, "b", t10)
        assertEquals(2, list.size)
    }
}
