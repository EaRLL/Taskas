package cafe.`as`.taskas.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Семантика слияния с надгробиями — порт `TaskMerge::MergeWithTombstones` /
 * `MergeNotesWithTombstones` (десктоп 4.723).
 *
 * Правила: побеждает самое новое событие (правка или удаление); при равном
 * времени `item` важнее надгробия, облако важнее локальной копии; пустой
 * `modified` — самое старое событие.
 */
class TaskMergeTombstoneTest {

    private val t10 = "2026_01_01_10_00_00"
    private val t11 = "2026_01_01_11_00_00"
    private val t12 = "2026_01_01_12_00_00"

    private fun task(id: String, text: String = "задача", modified: String = "") = Task(
        id = id,
        text = text,
        modified = modified
    )

    private fun tomb(id: String, modified: String) = Tombstone(id = id, modified = modified)

    // ------------------------------------------------------------------
    // Задачи
    // ------------------------------------------------------------------

    @Test
    fun `identical tasks and tombstones produce no changes`() {
        val tasks = listOf(task("a", modified = t10), task("b", modified = t12))
        val deleted = listOf(tomb("c", t11))

        val result = TaskMerge.mergeWithTombstones(tasks, deleted, tasks, deleted)

        assertFalse(result.localChanged)
        assertFalse(result.remoteChanged)
        assertEquals(0, result.conflicts)
        assertEquals(listOf("a", "b"), result.tasks.map { it.id })
        assertEquals(listOf("c"), result.deletedTasks.map { it.id })
    }

    @Test
    fun `local deletion propagates to cloud when newer`() {
        val result = TaskMerge.mergeWithTombstones(
            local = emptyList(),
            localDeleted = listOf(tomb("a", t12)),
            remote = listOf(task("a", modified = t10)),
            remoteDeleted = emptyList()
        )

        assertTrue("задача должна остаться удалённой", result.tasks.isEmpty())
        assertEquals(1, result.deletedTasks.size)
        assertEquals("a", result.deletedTasks.single().id)
        assertEquals(t12, result.deletedTasks.single().modified)
        assertFalse("локальное состояние уже верное", result.localChanged)
        assertTrue("удаление нужно залить в облако", result.remoteChanged)
    }

    @Test
    fun `cloud deletion removes local copy when newer`() {
        val result = TaskMerge.mergeWithTombstones(
            local = listOf(task("a", modified = t10)),
            localDeleted = emptyList(),
            remote = emptyList(),
            remoteDeleted = listOf(tomb("a", t12))
        )

        assertTrue(result.tasks.isEmpty())
        assertEquals("a", result.deletedTasks.single().id)
        assertTrue("локальную копию надо убрать", result.localChanged)
        assertFalse(result.remoteChanged)
    }

    @Test
    fun `newer edit resurrects locally deleted task`() {
        val result = TaskMerge.mergeWithTombstones(
            local = emptyList(),
            localDeleted = listOf(tomb("a", t10)),
            remote = listOf(task("a", text = "правка после удаления", modified = t12)),
            remoteDeleted = emptyList()
        )

        assertEquals(1, result.tasks.size)
        assertEquals("правка после удаления", result.tasks.single().text)
        assertTrue("надгробие не должно пережить воскрешение", result.deletedTasks.isEmpty())
        assertTrue(result.localChanged)
        assertFalse("облако уже содержит задачу", result.remoteChanged)
    }

    @Test
    fun `newer edit resurrects cloud deleted task`() {
        val result = TaskMerge.mergeWithTombstones(
            local = listOf(task("a", text = "локальная правка", modified = t12)),
            localDeleted = emptyList(),
            remote = emptyList(),
            remoteDeleted = listOf(tomb("a", t10))
        )

        assertEquals(1, result.tasks.size)
        assertEquals("локальная правка", result.tasks.single().text)
        assertTrue(result.deletedTasks.isEmpty())
        assertFalse(result.localChanged)
        assertTrue("воскрешение и правку надо залить", result.remoteChanged)
    }

    @Test
    fun `equal timestamp prefers item over tombstone`() {
        // Локальное удаление и облачная правка ровно в одну секунду:
        // item важнее tombstone — задача остаётся живой.
        val result = TaskMerge.mergeWithTombstones(
            local = emptyList(),
            localDeleted = listOf(tomb("a", t11)),
            remote = listOf(task("a", text = "облачная", modified = t11)),
            remoteDeleted = emptyList()
        )

        assertEquals("облачная", result.tasks.single().text)
        assertTrue(result.deletedTasks.isEmpty())
        assertTrue("локально задачу надо вернуть", result.localChanged)
        assertFalse(result.remoteChanged)
    }

    @Test
    fun `equal timestamp local item beats remote tombstone`() {
        val result = TaskMerge.mergeWithTombstones(
            local = listOf(task("a", text = "локальная", modified = t11)),
            localDeleted = emptyList(),
            remote = emptyList(),
            remoteDeleted = listOf(tomb("a", t11))
        )

        assertEquals("локальная", result.tasks.single().text)
        assertTrue(result.deletedTasks.isEmpty())
        assertFalse(result.localChanged)
        assertTrue("надгробие в облаке надо снять", result.remoteChanged)
    }

    @Test
    fun `newer local edit wins over older remote edit`() {
        val result = TaskMerge.mergeWithTombstones(
            local = listOf(task("a", text = "локальная", modified = t12)),
            localDeleted = emptyList(),
            remote = listOf(task("a", text = "облачная", modified = t10)),
            remoteDeleted = emptyList()
        )

        assertEquals("локальная", result.tasks.single().text)
        assertEquals(1, result.conflicts)
        assertFalse(result.localChanged)
        assertTrue(result.remoteChanged)
    }

    @Test
    fun `newer remote edit wins over older local edit`() {
        val result = TaskMerge.mergeWithTombstones(
            local = listOf(task("a", text = "локальная", modified = t10)),
            localDeleted = emptyList(),
            remote = listOf(task("a", text = "облачная", modified = t12)),
            remoteDeleted = emptyList()
        )

        assertEquals("облачная", result.tasks.single().text)
        assertEquals(1, result.conflicts)
        assertTrue(result.localChanged)
        assertFalse(result.remoteChanged)
    }

    @Test
    fun `empty modified is the oldest event`() {
        // Задача из старого файла без modified не должна перебивать удаление.
        val result = TaskMerge.mergeWithTombstones(
            local = listOf(task("a", modified = "")),
            localDeleted = emptyList(),
            remote = emptyList(),
            remoteDeleted = listOf(tomb("a", t10))
        )

        assertTrue(result.tasks.isEmpty())
        assertEquals("a", result.deletedTasks.single().id)
        assertTrue(result.localChanged)
        assertFalse(result.remoteChanged)
    }

    @Test
    fun `both sides deleted same id keeps newest tombstone time`() {
        val result = TaskMerge.mergeWithTombstones(
            local = emptyList(),
            localDeleted = listOf(tomb("a", t10)),
            remote = emptyList(),
            remoteDeleted = listOf(tomb("a", t12))
        )

        assertEquals(t12, result.deletedTasks.single().modified)
        // DiffsFrom на десктопе сравнивает только id надгробий, не их время.
        assertFalse(result.localChanged)
        assertFalse(result.remoteChanged)
    }

    @Test
    fun `result ids are sorted and duplicate ids keep first`() {
        val result = TaskMerge.mergeWithTombstones(
            local = listOf(task("b", modified = t10), task("a", text = "первая", modified = t10), task("a", text = "вторая", modified = t10)),
            localDeleted = emptyList(),
            remote = emptyList(),
            remoteDeleted = emptyList()
        )

        assertEquals(listOf("a", "b"), result.tasks.map { it.id })
        assertEquals("первая", result.tasks.first().text)
    }

    // ------------------------------------------------------------------
    // Заметки
    // ------------------------------------------------------------------

    private fun note(id: String, title: String = "Заголовок", text: String = "текст", modified: String = "") =
        Note(id = id, title = title, modified = modified, text = text)

    @Test
    fun `notes identity produces no changes`() {
        val notes = listOf(note("a", modified = t10), note("b", text = "x", modified = t12))
        val deleted = listOf(tomb("c", t11))

        val result = TaskMerge.mergeNotesWithTombstones(notes, deleted, notes, deleted)

        assertFalse(result.localChanged)
        assertFalse(result.remoteChanged)
        assertEquals(0, result.conflicts)
        assertEquals(listOf("a", "b"), result.notes.map { it.id })
        assertEquals(listOf("c"), result.deletedNotes.map { it.id })
    }

    @Test
    fun `note text edit is a conflict and newer remote wins`() {
        val local = listOf(note("a", text = "локальный текст", modified = t10))
        val remote = listOf(note("a", text = "облачный текст", modified = t12))

        val result = TaskMerge.mergeNotesWithTombstones(local, emptyList(), remote, emptyList())

        assertEquals("облачный текст", result.notes.single().text)
        assertEquals(1, result.conflicts)
        assertTrue(result.localChanged)
        assertFalse(result.remoteChanged)
    }

    @Test
    fun `note local deletion is propagated`() {
        val result = TaskMerge.mergeNotesWithTombstones(
            local = emptyList(),
            localDeleted = listOf(tomb("a", t12)),
            remote = listOf(note("a", modified = t10)),
            remoteDeleted = emptyList()
        )

        assertTrue(result.notes.isEmpty())
        assertEquals(listOf("a"), result.deletedNotes.map { it.id })
        assertTrue(result.remoteChanged)
        assertFalse(result.localChanged)
    }

    @Test
    fun `note cloud deletion removes local note`() {
        val result = TaskMerge.mergeNotesWithTombstones(
            local = listOf(note("a", modified = t10)),
            localDeleted = emptyList(),
            remote = emptyList(),
            remoteDeleted = listOf(tomb("a", t12))
        )

        assertTrue(result.notes.isEmpty())
        assertEquals(listOf("a"), result.deletedNotes.map { it.id })
        assertTrue(result.localChanged)
        assertFalse(result.remoteChanged)
    }

    @Test
    fun `newer note edit resurrects deleted note`() {
        val result = TaskMerge.mergeNotesWithTombstones(
            local = emptyList(),
            localDeleted = listOf(tomb("a", t10)),
            remote = listOf(note("a", text = "свежий текст", modified = t12)),
            remoteDeleted = emptyList()
        )

        assertEquals("свежий текст", result.notes.single().text)
        assertTrue(result.deletedNotes.isEmpty())
        assertTrue(result.localChanged)
        assertFalse(result.remoteChanged)
    }

    @Test
    fun `note title change is a conflict`() {
        val local = listOf(note("a", title = "Старое имя", modified = t10))
        val remote = listOf(note("a", title = "Новое имя", modified = t12))

        val result = TaskMerge.mergeNotesWithTombstones(local, emptyList(), remote, emptyList())

        assertEquals("Новое имя", result.notes.single().title)
        assertEquals(1, result.conflicts)
    }
}
