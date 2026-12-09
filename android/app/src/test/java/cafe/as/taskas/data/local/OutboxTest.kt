package cafe.`as`.taskas.data.local

import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Семантика outbox: пометки, поколения и commit. SQLite-реализация
 * (`SqliteOutbox`) использует те же правила; здесь проверяется эталонная
 * in-memory версия, на которой работает `ServerSyncSession` в тестах.
 */
class OutboxTest {

    @Test
    fun `marking adds ids for all entities`() {
        val outbox = MemoryOutbox()
        outbox.markTask("t1")
        outbox.markTask("t2")
        outbox.markNote("n1")
        outbox.markFolder("f1")

        val snapshot = outbox.snapshot()
        assertEquals(setOf("t1", "t2"), snapshot.taskIds)
        assertEquals(setOf("n1"), snapshot.noteIds)
        assertEquals(setOf("f1"), snapshot.folderIds)
        assertFalse(snapshot.isEmpty())
        assertTrue(outbox.hasDirty())
    }

    @Test
    fun `commit removes only unchanged generations`() {
        val outbox = MemoryOutbox()
        outbox.markTask("t1")
        outbox.markTask("t2")
        val snapshot = outbox.snapshot()

        // Пока шёл push, t1 изменили ещё раз.
        outbox.markTask("t1")
        outbox.commit(snapshot)

        assertEquals(setOf("t1"), outbox.snapshot().taskIds)
        assertTrue(outbox.snapshot().noteIds.isEmpty())
    }

    @Test
    fun `commit with newer generation for note keeps it dirty`() {
        val outbox = MemoryOutbox()
        outbox.markNote("n1")
        val snapshot = outbox.snapshot()
        outbox.markNote("n1")
        outbox.commit(snapshot)

        assertTrue("n1 должен остаться в outbox", outbox.hasDirty())
    }

    @Test
    fun `unmark removes single id`() {
        val outbox = MemoryOutbox()
        outbox.markTask("t1")
        outbox.markTask("t2")
        outbox.unmark(Outbox.ENTITY_TASKS, "t1")

        assertEquals(setOf("t2"), outbox.snapshot().taskIds)
    }

    @Test
    fun `markAll marks live deleted and folder entities`() {
        val outbox = MemoryOutbox()
        outbox.markAll(
            tasks = listOf(Task(id = "t1"), Task(id = "t2")),
            deletedTasks = listOf(Tombstone("t3", "x")),
            notes = listOf(Note(id = "n1")),
            deletedNotes = listOf(Tombstone("n2", "x")),
            folders = listOf(NoteFolder(id = "f1")),
            deletedFolders = listOf(Tombstone("f2", "x"))
        )

        val snapshot = outbox.snapshot()
        assertEquals(setOf("t1", "t2", "t3"), snapshot.taskIds)
        assertEquals(setOf("n1", "n2"), snapshot.noteIds)
        assertEquals(setOf("f1", "f2"), snapshot.folderIds)

        val deleted = snapshot.entries.first { it.id == "t3" }
        assertEquals(Outbox.OP_DELETE, deleted.operation)
    }

    @Test
    fun `empty ids are ignored and clear empties everything`() {
        val outbox = MemoryOutbox()
        outbox.markTask("")
        outbox.markNote("")
        outbox.markFolder("")
        assertFalse(outbox.hasDirty())

        outbox.markTask("t1")
        outbox.clear()
        assertFalse(outbox.hasDirty())
        assertTrue(outbox.snapshot().isEmpty())
    }

    @Test
    fun `snapshot generations are stable and unique`() {
        val outbox = MemoryOutbox()
        outbox.markTask("t1")
        outbox.markNote("n1")
        val first = outbox.snapshot()
        assertEquals(2, first.entries.size)
        assertEquals(2, first.entries.map { it.generation }.toSet().size)

        val second = outbox.snapshot()
        assertEquals(first, second)
    }

    @Test
    fun `excluding removes skipped ids from commit snapshot`() {
        val outbox = MemoryOutbox()
        outbox.markTask("t1")
        outbox.markTask("t2")
        outbox.markNote("n1")
        val snapshot = outbox.snapshot()

        val commit = snapshot.excluding(
            setOf(Outbox.ENTITY_TASKS to "t2", Outbox.ENTITY_NOTES to "n1")
        )
        outbox.commit(commit)

        // Отправленный t1 снят, пропущенный t2 и n1 остались в outbox.
        assertEquals(setOf("t2"), outbox.snapshot().taskIds)
        assertEquals(setOf("n1"), outbox.snapshot().noteIds)
    }
}
