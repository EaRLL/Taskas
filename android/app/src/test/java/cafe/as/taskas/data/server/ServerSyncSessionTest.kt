package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.local.MemoryOutbox
import cafe.`as`.taskas.data.local.Outbox
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZoneOffset

/**
 * Полный цикл синхронизации с сервером Taskas на фейковом HTTP-сервере:
 * первый push, pull на «втором устройстве», удаления, конфликты, has_more,
 * reset_required, лимиты.
 */
class ServerSyncSessionTest {

    private lateinit var fake: FakeServer
    private lateinit var outbox: MemoryOutbox
    private val utc = ZoneOffset.UTC

    @Before
    fun setUp() {
        outbox = MemoryOutbox()
        fake = FakeServer()
    }

    @After
    fun tearDown() {
        fake.close()
    }

    private fun api() = ServerClient(ServerConfig(fake.baseUrl, "alice", "secret"))

    private fun runSession(local: ServerSyncSession.LocalStatePort): ServerSyncSession.Outcome =
        runBlocking {
            ServerSyncSession(api = api(), local = local, outbox = outbox, zone = utc).run()
        }

    // ------------------------------------------------------------------
    // In-memory порт
    // ------------------------------------------------------------------

    private class MemoryLocal(
        tasks: List<Task> = emptyList(),
        taskTombs: List<Tombstone> = emptyList(),
        notes: List<Note> = emptyList(),
        noteTombs: List<Tombstone> = emptyList(),
        folders: List<NoteFolder> = emptyList(),
        folderTombs: List<Tombstone> = emptyList(),
        initialRev: String = ""
    ) : ServerSyncSession.LocalStatePort {
        var tasks: MutableList<Task> = tasks.toMutableList()
        var taskTombs: MutableList<Tombstone> = taskTombs.toMutableList()
        var notes: MutableList<Note> = notes.toMutableList()
        var noteTombs: MutableList<Tombstone> = noteTombs.toMutableList()
        var folders: MutableList<NoteFolder> = folders.toMutableList()
        var folderTombs: MutableList<Tombstone> = folderTombs.toMutableList()
        var storedRev: String = initialRev
        var saveCount = 0
        var writeRevision = 0L

        override fun loadTasks(): List<Task> = tasks.toList()
        override fun loadTaskTombstones(): List<Tombstone> = taskTombs.toList()
        override fun loadNotes(): List<Note> = notes.toList()
        override fun loadNoteTombstones(): List<Tombstone> = noteTombs.toList()
        override fun loadNoteFolders(): List<NoteFolder> = folders.toList()
        override fun loadNoteFolderTombstones(): List<Tombstone> = folderTombs.toList()

        override fun saveTasks(tasks: List<Task>, deleted: List<Tombstone>): Boolean {
            this.tasks = tasks.toMutableList()
            this.taskTombs = deleted.toMutableList()
            saveCount++
            writeRevision++
            return true
        }

        override fun saveNotes(notes: List<Note>, deleted: List<Tombstone>): Boolean {
            this.notes = notes.toMutableList()
            this.noteTombs = deleted.toMutableList()
            saveCount++
            writeRevision++
            return true
        }

        override fun saveNoteFolders(
            folders: List<NoteFolder>,
            deleted: List<Tombstone>
        ): Boolean {
            this.folders = folders.toMutableList()
            this.folderTombs = deleted.toMutableList()
            saveCount++
            writeRevision++
            return true
        }

        override fun getLastRev(): String = storedRev
        override fun setLastRev(rev: Long) {
            storedRev = rev.toString()
        }

        override fun localRevision(): Long = writeRevision

        /** Имитация UI-правки, пришедшей во время сети. */
        fun externalAddTask(task: Task) {
            tasks += task
            writeRevision++
        }
    }

    // ------------------------------------------------------------------
    // Сценарии
    // ------------------------------------------------------------------

    @Test
    fun `first sync pushes all local tasks and notes`() {
        val local = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "Задача", modified = "2026_11_22_10_00_00_123")),
            notes = listOf(
                Note(
                    id = "n1",
                    title = "Заметка",
                    text = "текст заметки",
                    modified = "2026_11_22_10_00_00_456"
                )
            )
        )

        // Первый серверный синк: outbox заполняется один раз (в приложении это
        // делает ServerSyncManager при пустом base_rev).
        outbox.markAll(local.tasks, local.taskTombs, local.notes, local.noteTombs)

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        val storedTask = fake.storedTask("t1")
        assertNotNull("задача должна уехать на сервер", storedTask)
        assertEquals("Задача", storedTask!!.get("text").asString)
        assertEquals(0, storedTask.get("deleted").asInt)
        val storedText = fake.storedNoteText("n1")
        assertNotNull(storedText)
        assertEquals("текст заметки", storedText!!.get("content").asString)
        assertEquals(fake.currentRev().toString(), local.storedRev)
        assertFalse("outbox должен очиститься после push", outbox.hasDirty())
    }

    @Test
    fun `restart with known revision does not re-push untouched local data`() {
        val local = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "Задача", modified = "2026_11_22_10_00_00_123")),
            initialRev = "0"
        )
        // Имитируем перезапуск процесса: outbox пуст, ревизия уже известна.
        // Раньше первый синк процесса помечал всё локальное и отправлял задачу
        // на сервер, хотя её никто не менял.
        outbox = MemoryOutbox()

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertEquals(0, outcome.pushedTasks)
        assertEquals(0, outcome.pushedNotes)
        assertTrue(
            "без изменений задача не должна уходить на сервер",
            fake.storedTask("t1") == null
        )
        assertEquals(1, local.tasks.size)
    }

    @Test
    fun `second device pulls everything with client timestamps`() {
        val first = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "Задача", modified = "2026_11_22_10_00_00_123")),
            notes = listOf(Note(id = "n1", title = "Заметка", text = "текст", modified = "2026_11_22_10_00_00_456"))
        )
        outbox.markAll(first.tasks, first.taskTombs, first.notes, first.noteTombs)
        assertTrue(runSession(first).ok)

        outbox = MemoryOutbox()
        val second = MemoryLocal()
        val outcome = runSession(second)

        assertTrue(outcome.message, outcome.ok)
        assertEquals(1, second.tasks.size)
        assertEquals("Задача", second.tasks.single().text)
        assertEquals("2026_11_22_10_00_00_123", second.tasks.single().modified)
        assertEquals(1, second.notes.size)
        assertEquals("Заметка", second.notes.single().title)
        assertEquals("текст", second.notes.single().text)
        assertEquals(fake.currentRev().toString(), second.storedRev)
    }

    @Test
    fun `note folders and folder ids survive round trip`() {
        val first = MemoryLocal(
            notes = listOf(
                Note(
                    id = "n1",
                    title = "В папке",
                    text = "текст",
                    modified = "2026_11_22_10_00_00_456",
                    folderId = "f1"
                )
            ),
            folders = listOf(
                NoteFolder(
                    id = "f1",
                    parentId = "",
                    name = "Работа",
                    color = "4F8C75",
                    modified = "2026_11_22_10_00_00_000"
                )
            )
        )
        outbox.markAll(
            first.tasks, first.taskTombs, first.notes, first.noteTombs,
            first.folders, first.folderTombs
        )

        val firstOutcome = runSession(first)
        assertTrue(firstOutcome.message, firstOutcome.ok)
        assertNotNull("папка должна уехать на сервер", fake.storedFolder("f1"))
        val storedNote = fake.storedNote("n1")!!
        assertEquals("f1", storedNote.get("folder_id").asString)

        outbox = MemoryOutbox()
        val second = MemoryLocal()
        val secondOutcome = runSession(second)

        assertTrue(secondOutcome.message, secondOutcome.ok)
        assertEquals(1, second.folders.size)
        assertEquals("Работа", second.folders.single().name)
        assertEquals(1, second.notes.size)
        assertEquals("f1", second.notes.single().folderId)
    }

    @Test
    fun `folder deletion propagates between devices`() {
        fake.seedFolder(
            ServerNoteFolderChange(
                id = "f1", parentId = "", name = "Старая",
                updatedAt = "2026-11-22 10:00:00.000"
            )
        )
        val local = MemoryLocal()
        assertTrue(runSession(local).ok)
        assertEquals(1, local.folders.size)

        outbox.markDeleted(Outbox.ENTITY_NOTE_FOLDERS, "f1")
        local.folders.clear()
        local.folderTombs += Tombstone("f1", "2026_11_22_12_00_00_000")
        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertEquals(1, fake.storedFolder("f1")!!.get("deleted").asInt)
    }

    @Test
    fun `deletion propagates between devices`() {
        val first = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "Задача", modified = "2026_11_22_10_00_00_000"))
        )
        outbox.markAll(first.tasks, first.taskTombs, first.notes, first.noteTombs)
        assertTrue(runSession(first).ok)

        outbox = MemoryOutbox()
        val second = MemoryLocal()
        assertTrue(runSession(second).ok)
        assertEquals(1, second.tasks.size)

        // Второе устройство удаляет задачу.
        second.tasks.clear()
        second.taskTombs += Tombstone("t1", "2026_11_22_12_00_00_000")
        outbox.markTask("t1")
        val secondOutcome = runSession(second)
        assertTrue(secondOutcome.message, secondOutcome.ok)
        assertEquals(1, fake.storedTask("t1")!!.get("deleted").asInt)

        // Первое устройство получает надгробие.
        val firstOutcome = runSession(first)
        assertTrue(firstOutcome.message, firstOutcome.ok)
        assertTrue(first.tasks.isEmpty())
        assertEquals("t1", first.taskTombs.single().id)
    }

    @Test
    fun `server newer conflict applies server version from push response`() {
        val local = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "Задача", modified = "2026_11_22_10_00_00_000"))
        )
        assertTrue(runSession(local).ok)

        // Локальная «старая» правка и одновременная серверная новее.
        local.tasks[0] = local.tasks[0].copy(text = "старая", modified = "2026_11_22_09_00_00_000")
        outbox.markTask("t1")
        fake.beforePush = {
            fake.seedTask(
                ServerTaskChange(
                    id = "t1",
                    text = "серверная",
                    updatedAt = "2026-11-22 11:00:00.000"
                )
            )
        }

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue("должен быть конфликт server_newer", outcome.conflicts >= 1)
        assertEquals("серверная", local.tasks.single().text)
        assertEquals("2026_11_22_11_00_00_000", local.tasks.single().modified)
        assertEquals("серверная", fake.storedTask("t1")!!.get("text").asString)
        assertEquals(fake.currentRev().toString(), local.storedRev)
    }

    @Test
    fun `unresolved conflict triggers full repull`() {
        // Сервер уже имеет версию rev=1.
        fake.seedTask(
            ServerTaskChange(
                id = "t1",
                text = "серверная",
                updatedAt = "2026-11-22 10:00:00.000"
            )
        )
        val local = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "старая", modified = "2026_11_22_09_00_00_000")),
            initialRev = "1"
        )
        outbox.markTask("t1")

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue(outcome.conflicts >= 1)
        // Версия конфликта вне окна pull → полная сверка с base_rev=0.
        assertEquals("серверная", local.tasks.single().text)
        assertEquals("2026_11_22_10_00_00_000", local.tasks.single().modified)
        assertEquals(fake.currentRev().toString(), local.storedRev)
        assertFalse(outbox.hasDirty())
    }

    @Test
    fun `has_more pages are read to the end`() {
        fake.close()
        fake = FakeServer(revWindow = 1)
        fake.seedTask(ServerTaskChange(id = "t1", text = "a", updatedAt = "2026-11-22 10:00:00.000"))
        fake.seedTask(ServerTaskChange(id = "t2", text = "b", updatedAt = "2026-11-22 10:00:01.000"))
        fake.seedTask(ServerTaskChange(id = "t3", text = "c", updatedAt = "2026-11-22 10:00:02.000"))
        val local = MemoryLocal()

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertEquals(3, local.tasks.size)
        assertEquals(setOf("t1", "t2", "t3"), local.tasks.map { it.id }.toSet())
        assertEquals(fake.currentRev().toString(), local.storedRev)
    }

    @Test
    fun `reset_required restarts full sync`() {
        fake.seedTask(ServerTaskChange(id = "t1", text = "a", updatedAt = "2026-11-22 10:00:00.000"))
        fake.seedTask(ServerTaskChange(id = "t2", text = "b", updatedAt = "2026-11-22 10:00:01.000"))
        val local = MemoryLocal(initialRev = "50")

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue(outcome.resetApplied)
        assertEquals(2, local.tasks.size)
        assertEquals(fake.currentRev().toString(), local.storedRev)
    }

    @Test
    fun `note text and metadata with different timestamps are merged`() {
        fake.seedNote(
            ServerNoteChange(id = "n1", title = "Заголовок", updatedAt = "2026-11-22 10:00:00.000")
        )
        fake.seedNoteText(
            ServerNoteTextChange(
                noteId = "n1",
                content = "серверный текст",
                updatedAt = "2026-11-22 11:00:00.000"
            )
        )
        val local = MemoryLocal()

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertEquals("Заголовок", local.notes.single().title)
        assertEquals("серверный текст", local.notes.single().text)
        assertEquals("2026_11_22_11_00_00_000", local.notes.single().modified)
    }

    @Test
    fun `overlong entity is not sent but sync succeeds`() {
        val local = MemoryLocal(
            tasks = listOf(
                Task(id = "t1", text = "x".repeat(256 * 1024 + 1), modified = "2026_11_22_10_00_00_000")
            )
        )
        outbox.markTask("t1")

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue("должно быть пропущено из-за лимита", outcome.skipped >= 1)
        assertNull(fake.storedTask("t1"))
        assertTrue("пропущенный id должен остаться в outbox", outbox.hasDirty())
    }

    @Test
    fun `server unreachable returns error outcome`() {
        val broken = ServerClient(ServerConfig("http://127.0.0.1:1", "a", "b"))
        val local = MemoryLocal()
        val outcome = runBlocking {
            ServerSyncSession(api = broken, local = local, outbox = outbox, zone = utc).run()
        }

        assertFalse(outcome.ok)
        assertTrue(outcome.message.contains("недоступен", ignoreCase = true))
    }

    // ------------------------------------------------------------------
    // H4: правки во время синка
    // ------------------------------------------------------------------

    @Test
    fun `edit during push is not lost and triggers retry`() {
        val local = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "Задача", modified = "2026_11_22_10_00_00_000"))
        )
        outbox.markTask("t1")
        val raceTask = Task(
            id = "race-push",
            text = "правка во время push",
            modified = "2026_11_22_12_00_00_000"
        )
        val api = InjectingApi(
            delegate = api(),
            injectOnPull = false
        ) {
            local.externalAddTask(raceTask)
            outbox.markTask(raceTask.id)
        }

        val outcome = runBlocking {
            ServerSyncSession(api = api, local = local, outbox = outbox, zone = utc).run()
        }

        assertTrue(outcome.message, outcome.ok)
        assertTrue("должен быть повторный цикл", outcome.retriedConcurrentEdit)
        assertNotNull(fake.storedTask("race-push"))
        assertEquals("правка во время push", local.tasks.first { it.id == "race-push" }.text)
    }

    @Test
    fun `edit during pull is merged and pushed without retry`() {
        val local = MemoryLocal()
        val raceTask = Task(
            id = "race-pull",
            text = "правка во время pull",
            modified = "2026_11_22_12_00_00_000"
        )
        val api = InjectingApi(
            delegate = api(),
            injectOnPull = true
        ) {
            local.externalAddTask(raceTask)
            outbox.markTask(raceTask.id)
        }

        val outcome = runBlocking {
            ServerSyncSession(api = api, local = local, outbox = outbox, zone = utc).run()
        }

        assertTrue(outcome.message, outcome.ok)
        assertNotNull("правка из pull-фазы должна уехать в push", fake.storedTask("race-pull"))
        assertEquals("правка во время pull", local.tasks.first { it.id == "race-pull" }.text)
    }

    /** Делегат с инъекцией локальной правки ровно один раз (эмуляция UI во время сети). */
    private class InjectingApi(
        private val delegate: ServerApi,
        private val injectOnPull: Boolean,
        private val action: () -> Unit
    ) : ServerApi {
        private var injected = false

        override suspend fun ping(): ServerPingInfo = delegate.ping()
        override suspend fun login(): ServerLoginInfo = delegate.login()

        override suspend fun sync(baseRev: Long, changes: SyncChanges): SyncResponse {
            val response = delegate.sync(baseRev, changes)
            val trigger = !injected &&
                (if (injectOnPull) changes.isEmpty() else changes.tasks.isNotEmpty())
            if (trigger) {
                injected = true
                action()
            }
            return response
        }

        override suspend fun filesPrepare(
            sha256: String,
            size: Long,
            name: String,
            mime: String
        ): FilePrepareInfo = delegate.filesPrepare(sha256, size, name, mime)

        override suspend fun filesChunk(uploadId: String, offset: Long, data: ByteArray) =
            delegate.filesChunk(uploadId, offset, data)

        override suspend fun filesCommit(uploadId: String): FileCommitInfo =
            delegate.filesCommit(uploadId)

        override suspend fun filesDeleteByCode(code: String) =
            delegate.filesDeleteByCode(code)

        override suspend fun filesGetByCode(
            code: String,
            sink: java.io.OutputStream,
            onProgress: (Long, Long) -> Unit,
            isCanceled: () -> Boolean
        ): FileDownloadInfo = delegate.filesGetByCode(code, sink, onProgress, isCanceled)
    }
}
