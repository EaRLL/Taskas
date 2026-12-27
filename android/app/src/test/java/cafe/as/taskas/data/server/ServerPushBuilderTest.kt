package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.local.Outbox
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** Сборка `changes` для push: live/tombstone, note_texts, лимиты, невалидные id. */
class ServerPushBuilderTest {

    private val utc = ZoneOffset.UTC

    private fun snapshot(
        taskIds: List<String>,
        noteIds: List<String>,
        folderIds: List<String> = emptyList(),
        noteTextIds: List<String> = emptyList()
    ): Outbox.Snapshot {
        val entries = ArrayList<Outbox.Entry>()
        taskIds.forEachIndexed { index, id ->
            entries += Outbox.Entry(Outbox.ENTITY_TASKS, id, index.toLong())
        }
        noteIds.forEachIndexed { index, id ->
            entries += Outbox.Entry(Outbox.ENTITY_NOTES, id, 100L + index)
        }
        folderIds.forEachIndexed { index, id ->
            entries += Outbox.Entry(Outbox.ENTITY_NOTE_FOLDERS, id, 200L + index)
        }
        noteTextIds.forEachIndexed { index, id ->
            entries += Outbox.Entry(Outbox.ENTITY_NOTE_TEXTS, id, 300L + index)
        }
        return Outbox.Snapshot(entries)
    }

    private val task = Task(
        id = "t1",
        text = "Задача",
        hasDue = true,
        dueYear = 2026,
        dueMonth = 12,
        dueDay = 1,
        extra1 = "работа",
        modified = "2026_11_22_10_00_00_000"
    )

    private val note = Note(
        id = "n1",
        title = "Заметка",
        text = "текст",
        modified = "2026_11_22_10_00_00_000"
    )

    @Test
    fun `live task and deleted task are built`() {
        val built = ServerPushBuilder.build(
            snapshot = snapshot(listOf("t1", "t2"), emptyList()),
            tasks = listOf(task),
            deletedTasks = listOf(Tombstone("t2", "2026_11_22_11_00_00_000")),
            notes = emptyList(),
            deletedNotes = emptyList(),
            zone = utc
        )

        assertEquals(2, built.changes.tasks.size)
        assertEquals(2, built.sentTasks)
        assertEquals(0, built.skipped)
        assertEquals(
            setOf(
                Outbox.ENTITY_TASKS to "t1",
                Outbox.ENTITY_TASKS to "t2"
            ),
            built.sentKeys
        )
        val live = built.changes.tasks.first { it.id == "t1" }
        assertEquals(0, live.deleted)
        assertEquals("2026-12-01", live.dueDate)
        val tomb = built.changes.tasks.first { it.id == "t2" }
        assertEquals(1, tomb.deleted)
        assertEquals("2026-11-22 11:00:00.000", tomb.updatedAt)
        assertTrue(built.changes.notes.isEmpty())
        assertTrue(built.changes.noteTexts.isEmpty())
        assertTrue(built.changes.noteFolders.isEmpty())
        assertTrue(built.changes.files.isEmpty())
    }

    @Test
    fun `note with dead folder is sent to root and live folder is preserved`() {
        val stale = note.copy(folderId = "f-dead")
        val withLive = note.copy(id = "n2", folderId = "f-live")
        val liveFolder = NoteFolder(
            id = "f-live",
            parentId = "",
            name = "Живая",
            color = "4F8C75",
            modified = "2026_11_22_10_00_00_000"
        )
        val built = ServerPushBuilder.build(
            snapshot = snapshot(emptyList(), listOf("n1", "n2")),
            tasks = emptyList(),
            deletedTasks = emptyList(),
            notes = listOf(stale, withLive),
            deletedNotes = emptyList(),
            folders = listOf(liveFolder),
            deletedFolders = listOf(Tombstone("f-dead", "2026_11_22_11_00_00_000")),
            zone = utc
        )

        assertEquals(2, built.changes.notes.size)
        val dead = built.changes.notes.first { it.id == "n1" }
        assertEquals("мёртвая папка → корень", "", dead.folderId)
        val alive = built.changes.notes.first { it.id == "n2" }
        assertEquals("живая папка сохраняется", "f-live", alive.folderId)
    }

    @Test
    fun `live note folder and folder tombstone are built`() {
        val folder = NoteFolder(
            id = "f1",
            parentId = "",
            name = "Работа",
            color = "4F8C75",
            modified = "2026_11_22_10_00_00_000"
        )
        val built = ServerPushBuilder.build(
            snapshot = snapshot(emptyList(), emptyList(), listOf("f1", "f2")),
            tasks = emptyList(),
            deletedTasks = emptyList(),
            notes = emptyList(),
            deletedNotes = emptyList(),
            folders = listOf(folder),
            deletedFolders = listOf(Tombstone("f2", "2026_11_22_11_00_00_000")),
            zone = utc
        )

        assertEquals(2, built.changes.noteFolders.size)
        assertEquals(2, built.sentFolders)
        val live = built.changes.noteFolders.first { it.id == "f1" }
        assertEquals(0, live.deleted)
        assertEquals("Работа", live.name)
        val tomb = built.changes.noteFolders.first { it.id == "f2" }
        assertEquals(1, tomb.deleted)
    }

    @Test
    fun `invalid folder color is normalized and invalid id skipped`() {
        val folder = NoteFolder(
            id = "f1", name = "x", color = "zzz",
            modified = "2026_11_22_10_00_00_000"
        )
        val built = ServerPushBuilder.build(
            snapshot = snapshot(emptyList(), emptyList(), listOf("f1", "../bad")),
            tasks = emptyList(),
            deletedTasks = emptyList(),
            notes = emptyList(),
            deletedNotes = emptyList(),
            folders = listOf(folder),
            zone = utc
        )

        assertEquals(1, built.changes.noteFolders.size)
        assertEquals(NoteFolder.DEFAULT_COLOR, built.changes.noteFolders.single().color)
        assertEquals(1, built.skipped)
    }

    @Test
    fun `live note goes with note_texts`() {
        val built = ServerPushBuilder.build(
            snapshot = snapshot(emptyList(), listOf("n1"), noteTextIds = listOf("n1")),
            tasks = emptyList(),
            deletedTasks = emptyList(),
            notes = listOf(note),
            deletedNotes = emptyList(),
            zone = utc
        )

        assertEquals(1, built.changes.notes.size)
        assertEquals(1, built.changes.noteTexts.size)
        assertEquals("n1", built.changes.noteTexts.single().noteId)
        assertEquals("текст", built.changes.noteTexts.single().content)
        assertEquals(1, built.sentNotes)
        assertEquals(
            setOf(Outbox.ENTITY_NOTES to "n1", Outbox.ENTITY_NOTE_TEXTS to "n1"),
            built.sentKeys
        )
        assertEquals(setOf("n1"), built.sentNoteTextIds)
    }

    @Test
    fun `deleted note has only metadata tombstone`() {
        val built = ServerPushBuilder.build(
            snapshot = snapshot(emptyList(), listOf("n1")),
            tasks = emptyList(),
            deletedTasks = emptyList(),
            notes = emptyList(),
            deletedNotes = listOf(Tombstone("n1", "2026_11_22_10_00_00_000")),
            zone = utc
        )

        assertEquals(1, built.changes.notes.size)
        assertEquals(1, built.changes.notes.single().deleted)
        assertTrue("для надгробия текст не отправляется", built.changes.noteTexts.isEmpty())
        assertEquals(setOf(Outbox.ENTITY_NOTES to "n1"), built.sentKeys)
        assertTrue(built.sentNoteTextIds.isEmpty())
    }

    @Test
    fun `invalid ids are skipped`() {
        val built = ServerPushBuilder.build(
            snapshot = snapshot(listOf("../bad", "ok_1"), emptyList()),
            tasks = listOf(Task(id = "../bad", text = "x"), Task(id = "ok_1", text = "y")),
            deletedTasks = emptyList(),
            notes = emptyList(),
            deletedNotes = emptyList(),
            zone = utc
        )

        assertEquals(1, built.changes.tasks.size)
        assertEquals("ok_1", built.changes.tasks.single().id)
        assertEquals(1, built.skipped)
    }

    @Test
    fun `overlong task text is skipped not truncated`() {
        val huge = Task(id = "t1", text = "x".repeat(256 * 1024 + 1))
        val built = ServerPushBuilder.build(
            snapshot = snapshot(listOf("t1"), emptyList()),
            tasks = listOf(huge),
            deletedTasks = emptyList(),
            notes = emptyList(),
            deletedNotes = emptyList(),
            zone = utc
        )

        assertTrue(built.changes.tasks.isEmpty())
        assertEquals(1, built.skipped)
    }

    @Test
    fun `limits are measured in unicode code points`() {
        val exactText = "я".repeat(ServerLimits.MAX_TASK_TEXT_BYTES)
        val tooLongText = exactText + "я"

        assertTrue(ServerPushBuilder.taskFitsLimits(task.copy(text = exactText)))
        assertFalse(ServerPushBuilder.taskFitsLimits(task.copy(text = tooLongText)))

        // extra1: 255 байт; 127 кириллических символов = 254 байта, 128 = 256 байт.
        assertTrue(ServerPushBuilder.taskFitsLimits(task.copy(extra1 = "я".repeat(255))))
        assertFalse(ServerPushBuilder.taskFitsLimits(task.copy(extra1 = "я".repeat(256))))

        // Заголовок заметки: 127 символов = 254 байта проходят, 128 = 256 — нет.
        assertTrue(ServerPushBuilder.noteFitsLimits(note.copy(title = "я".repeat(255))))
        assertFalse(ServerPushBuilder.noteFitsLimits(note.copy(title = "я".repeat(256))))
    }

    @Test
    fun `overlong extra is skipped`() {
        val task = Task(id = "t1", text = "ok", extra3 = "y".repeat(256))
        val built = ServerPushBuilder.build(
            snapshot = snapshot(listOf("t1"), emptyList()),
            tasks = listOf(task),
            deletedTasks = emptyList(),
            notes = emptyList(),
            deletedNotes = emptyList(),
            zone = utc
        )

        assertTrue(built.changes.tasks.isEmpty())
        assertEquals(1, built.skipped)
    }

    @Test
    fun `overlong note text is skipped`() {
        val note = Note(id = "n1", title = "t", text = "x".repeat(1024 * 1024 + 1))
        val built = ServerPushBuilder.build(
            snapshot = snapshot(emptyList(), listOf("n1"), noteTextIds = listOf("n1")),
            tasks = emptyList(),
            deletedTasks = emptyList(),
            notes = listOf(note),
            deletedNotes = emptyList(),
            zone = utc
        )

        assertEquals(1, built.changes.notes.size)
        assertEquals("t", built.changes.notes.single().title)
        assertTrue(built.changes.noteTexts.isEmpty())
        assertEquals(1, built.skipped)
    }

    @Test
    fun `dirty ids without entity are skipped and not sent`() {
        val built = ServerPushBuilder.build(
            snapshot = snapshot(listOf("ghost"), listOf("ghost-note")),
            tasks = emptyList(),
            deletedTasks = emptyList(),
            notes = emptyList(),
            deletedNotes = emptyList(),
            zone = utc
        )

        assertTrue(built.changes.tasks.isEmpty())
        assertTrue(built.changes.notes.isEmpty())
        assertTrue(built.sentKeys.isEmpty())
        assertEquals(2, built.skipped)
    }

    @Test
    fun `null due date is sent for task without due`() {
        val built = ServerPushBuilder.build(
            snapshot = snapshot(listOf("t1"), emptyList()),
            tasks = listOf(Task(id = "t1", text = "x", modified = "2026_11_22_10_00_00_000")),
            deletedTasks = emptyList(),
            notes = emptyList(),
            deletedNotes = emptyList(),
            zone = utc
        )

        assertNull(built.changes.tasks.single().dueDate)
        assertEquals(0, built.changes.tasks.single().hasDue)
        assertFalse(built.changes.tasks.single().updatedAt.isEmpty())
    }

    @Test
    fun `select batch limits items per section and keeps note pair together`() {
        val notes = listOf(
            Note(id = "n1", title = "t1", text = "один", modified = "2026_11_22_10_00_00_000", textModified = "2026_11_22_10_00_00_000"),
            Note(id = "n2", title = "t2", text = "два", modified = "2026_11_22_10_00_00_000", textModified = "2026_11_22_10_00_00_000")
        )
        val entries = listOf(
            Outbox.Entry(Outbox.ENTITY_NOTES, "n1", 1),
            Outbox.Entry(Outbox.ENTITY_NOTES, "n2", 2),
            Outbox.Entry(Outbox.ENTITY_NOTE_TEXTS, "n1", 3),
            Outbox.Entry(Outbox.ENTITY_NOTE_TEXTS, "n2", 4)
        )
        val batch = ServerPushBuilder.selectBatch(
            snapshot = Outbox.Snapshot(entries),
            tasks = emptyList(),
            deletedTasks = emptyList(),
            notes = notes,
            deletedNotes = emptyList(),
            zone = utc,
            maxItemsPerSection = 1
        )
        assertEquals(setOf("n1"), batch.noteIds)
        assertEquals(setOf("n1"), batch.noteTextIds)
    }

    @Test
    fun `select batch respects utf8 byte budget`() {
        val tasks = (1..10).map { Task(id = "t$it", text = "x".repeat(1000), modified = "2026_11_22_10_00_00_000") }
        val entries = tasks.mapIndexed { i, t -> Outbox.Entry(Outbox.ENTITY_TASKS, t.id, (i + 1).toLong()) }
        val batch = ServerPushBuilder.selectBatch(
            snapshot = Outbox.Snapshot(entries),
            tasks = tasks,
            deletedTasks = emptyList(),
            notes = emptyList(),
            deletedNotes = emptyList(),
            zone = utc,
            maxBytes = 2500
        )
        assertTrue(batch.taskIds.isNotEmpty())
        assertTrue("пакет должен быть меньше всей очереди: ${batch.taskIds.size}", batch.taskIds.size < tasks.size)
        assertTrue(batch.taskIds.size <= 2)
    }
}
