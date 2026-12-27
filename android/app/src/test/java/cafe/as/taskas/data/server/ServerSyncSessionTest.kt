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

        /** Имитация правки существующей задачи во время сети. */
        fun externalEditTask(id: String, change: (Task) -> Task) {
            tasks = tasks.map { if (it.id == id) change(it) else it }.toMutableList()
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
        // Повторный синк не должен помечать всё локальное и отправлять задачу
        // на сервер, если её никто не менял.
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
    fun `stale folder id on edited note does not block sync after folder deletion`() {
        // Сервер: живая папка f1 и заметка n1 в ней; Android получает их первым синком.
        fake.seedFolder(
            ServerNoteFolderChange(
                id = "f1", parentId = "", name = "Работа", color = "4F8C75",
                updatedAt = "2026-11-22 09:00:00.000"
            )
        )
        fake.seedNote(
            ServerNoteChange(
                id = "n1", title = "Старый заголовок", folderId = "f1",
                updatedAt = "2026-11-22 09:00:00.000"
            )
        )
        val local = MemoryLocal()
        assertTrue(runSession(local).ok)
        assertEquals("f1", local.notes.single().folderId)

        // Windows удалил папку (move_up) и перенёс заметку в корень; Android ещё не знает.
        fake.seedFolder(
            ServerNoteFolderChange(
                id = "f1", parentId = "", name = "Работа", color = "4F8C75", deleted = 1,
                updatedAt = "2026-11-22 11:00:00.000"
            )
        )
        fake.seedNote(
            ServerNoteChange(
                id = "n1", title = "Старый заголовок", folderId = "",
                updatedAt = "2026-11-22 11:00:00.000"
            )
        )
        // Офлайн-правка Android новее серверного обновления: метаданные сервера не
        // применятся, folderId останется f1, а папка уже мертва.
        local.notes = local.notes.map {
            if (it.id == "n1") it.copy(title = "Правка Android", modified = "2026_11_22_12_00_00_000") else it
        }.toMutableList()
        local.writeRevision++
        outbox.markNoteMeta("n1")

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertEquals("конфликтов быть не должно (не вечный invalid_folder_id)", 0, outcome.conflicts)
        val stored = fake.storedNote("n1")!!
        assertEquals("Правка Android", stored.get("title").asString)
        assertEquals(
            "папка f1 удалена — заметка уходит в корень, а не застревает",
            "",
            stored.get("folder_id").asString
        )
        assertFalse("outbox заметки подтверждён", outbox.hasDirty())
        assertEquals("Правка Android", local.notes.single().title)
        assertEquals("", local.notes.single().folderId)
        assertTrue("папка f1 больше не живая локально", local.folders.none { it.id == "f1" })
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
        assertTrue(
            "конфликтный id не подтверждён и остаётся в outbox",
            outbox.snapshot().entries.any { it.entity == Outbox.ENTITY_TASKS && it.id == "t1" }
        )
    }

    @Test
    fun `partial push confirms accepted ids only`() {
        val local = MemoryLocal(
            tasks = listOf(
                Task(id = "t1", text = "конфликт", modified = "2026_11_22_09_00_00_000"),
                Task(id = "t2", text = "принята", modified = "2026_11_22_10_00_00_000")
            )
        )
        outbox.markTask("t1")
        outbox.markTask("t2")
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
        assertTrue(outcome.conflicts >= 1)
        assertNotNull("принятый id должен уехать", fake.storedTask("t2"))
        val ids = outbox.snapshot().entries
            .filter { it.entity == Outbox.ENTITY_TASKS }
            .map { it.id }
            .toSet()
        assertEquals("в outbox должен остаться только конфликтный id", setOf("t1"), ids)
    }

    @Test
    fun `note text conflict keeps note marker for retry`() {
        val local = MemoryLocal(
            notes = listOf(
                Note(
                    id = "n1",
                    title = "локальный",
                    text = "локальный текст",
                    modified = "2026_11_22_10_00_00_000"
                )
            )
        )
        outbox.markNote("n1")
        fake.beforePush = {
            // Метаданные старше локальных — примутся; текст новее — конфликт.
            fake.seedNote(
                ServerNoteChange(
                    id = "n1",
                    title = "серверная",
                    updatedAt = "2026-11-22 09:00:00.000"
                )
            )
            fake.seedNoteText(
                ServerNoteTextChange(
                    noteId = "n1",
                    content = "серверный текст",
                    updatedAt = "2026-11-22 12:00:00.000"
                )
            )
        }

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue("должен быть конфликт текста", outcome.conflicts >= 1)
        assertTrue(
            "метаданные приняты и подтверждены, note_texts конфликт — метка текста остаётся",
            outbox.snapshot().entries.none { it.entity == Outbox.ENTITY_NOTES && it.id == "n1" } &&
                outbox.snapshot().entries.any { it.entity == Outbox.ENTITY_NOTE_TEXTS && it.id == "n1" }
        )
    }

    @Test
    fun `note metadata conflict keeps note marker even when text is accepted`() {
        val local = MemoryLocal(
            notes = listOf(
                Note(
                    id = "n1",
                    title = "локальный",
                    text = "локальный текст",
                    modified = "2026_11_22_10_00_00_000"
                )
            )
        )
        outbox.markNote("n1")
        fake.beforePush = {
            // Метаданные новее — конфликт; текст старше — примется.
            fake.seedNote(
                ServerNoteChange(
                    id = "n1",
                    title = "серверная",
                    updatedAt = "2026-11-22 12:00:00.000"
                )
            )
            fake.seedNoteText(
                ServerNoteTextChange(
                    noteId = "n1",
                    content = "старый серверный текст",
                    updatedAt = "2026-11-22 09:00:00.000"
                )
            )
        }

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue("должен быть конфликт метаданных", outcome.conflicts >= 1)
        assertTrue(
            "текст принят, но метаданные конфликтуют — метка остаётся",
            outbox.snapshot().entries.any { it.entity == Outbox.ENTITY_NOTES && it.id == "n1" }
        )
    }

    @Test
    fun `dirty id without local entity is not confirmed`() {
        outbox.markTask("ghost")

        val outcome = runSession(MemoryLocal())

        assertTrue(outcome.message, outcome.ok)
        assertTrue("несериализованный id должен считаться skipped", outcome.skipped >= 1)
        assertTrue(
            "несериализованный id нельзя снимать: данных для отправки не было",
            outbox.snapshot().entries.any { it.entity == Outbox.ENTITY_TASKS && it.id == "ghost" }
        )
    }

    @Test
    fun `skipped and accepted ids are separated`() {
        val longTask = Task(
            id = "t-long",
            text = "x".repeat(262_144 + 1),
            modified = "2026_11_22_09_00_00_000"
        )
        val okTask = Task(
            id = "t-ok",
            text = "ok",
            modified = "2026_11_22_10_00_00_000"
        )
        val local = MemoryLocal(tasks = listOf(longTask, okTask))
        outbox.markTask(longTask.id)
        outbox.markTask(okTask.id)

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue("длинная задача должна быть skipped", outcome.skipped >= 1)
        assertNotNull("принятая задача уехала", fake.storedTask(okTask.id))
        val ids = outbox.snapshot().entries
            .filter { it.entity == Outbox.ENTITY_TASKS }
            .map { it.id }
            .toSet()
        assertEquals(setOf(longTask.id), ids)
    }

    @Test
    fun `new generation of same id survives confirmation of old generation`() {
        val local = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "старая", modified = "2026_11_22_10_00_00_000"))
        )
        outbox.markTask("t1")
        val api = InjectingApi(delegate = api(), injectOnPull = false) {
            local.externalEditTask("t1") {
                it.copy(text = "новая", modified = "2026_11_22_12_00_00_000")
            }
            outbox.markTask("t1")
        }

        val outcome = runBlocking {
            ServerSyncSession(api = api, local = local, outbox = outbox, zone = utc).run()
        }

        assertTrue(outcome.message, outcome.ok)
        assertTrue("должен быть повторный цикл", outcome.retriedConcurrentEdit)
        assertEquals("новая", fake.storedTask("t1")!!.get("text").asString)
        assertEquals("новая", local.tasks.single().text)
        assertFalse("обе генерации подтверждены после повтора", outbox.hasDirty())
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
    fun `push reset is followed by full pull and one retry`() {
        val local = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "локальная", modified = "2026_11_22_10_00_00_000"))
        )
        outbox.markTask("t1")
        fake.rejectNextPushesWithReset()
        fake.beforePush = {
            // Появилось уже после первого pull: full pull после reset должен
            // увидеть эту строку, иначе тест не отличит полный pull от повтора.
            fake.seedTask(ServerTaskChange(id = "t2", text = "серверная", updatedAt = "2026-11-22 11:00:00.000"))
        }

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue("reset должен включать полную сверку", outcome.resetApplied)
        assertTrue("после reset должен быть повторный push", outcome.retriedReset)
        assertEquals("локальная", fake.storedTask("t1")!!.get("text").asString)
        assertNotNull("полный pull должен принести t2", local.tasks.firstOrNull { it.id == "t2" })
        assertFalse("outbox подтверждён после успешного повтора", outbox.hasDirty())
        assertEquals(fake.currentRev().toString(), local.storedRev)
    }

    @Test
    fun `second reset stops with error and keeps dirty outbox`() {
        val local = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "локальная", modified = "2026_11_22_10_00_00_000"))
        )
        outbox.markTask("t1")
        fake.rejectNextPushesWithReset(2)

        val outcome = runSession(local)

        assertFalse("повторный reset должен быть ошибкой", outcome.ok)
        assertTrue(outcome.message.contains("повторно", ignoreCase = true))
        assertTrue("outbox должен сохраниться", outbox.hasDirty())
        assertNull("отклонённый push не должен попасть на сервер", fake.storedTask("t1"))
        assertEquals("локальная", local.tasks.single().text)
        assertEquals(
            "курсор должен хранить маркер незавершённой полной сверки",
            Long.MAX_VALUE.toString(),
            local.storedRev
        )
    }

    @Test
    fun `pending full snapshot survives recovery error and is applied next session`() {
        val local = MemoryLocal(
            tasks = listOf(
                Task(id = "t1", text = "чистая, исчезла с сервера", modified = "2026_11_22_09_00_00_000"),
                Task(id = "t2", text = "локальная dirty", modified = "2026_11_22_10_00_00_000")
            )
        )
        outbox.markTask("t2")
        fake.rejectNextPushesWithReset()

        val first = runBlocking {
            ServerSyncSession(
                api = FailingRecoveryApi(api()),
                local = local,
                outbox = outbox,
                zone = utc
            ).run()
        }

        assertFalse("первая сессия должна упасть на recovery pull", first.ok)
        assertEquals(
            "маркер recovery должен пережить ошибку",
            Long.MAX_VALUE.toString(),
            local.storedRev
        )
        assertTrue("чистая строка ещё не заменена", local.tasks.any { it.id == "t1" })
        assertTrue("dirty должна остаться в outbox", outbox.hasDirty())

        // Новая сессия: сервер уже НЕ присылает reset_required, но маркер
        // заставляет выполнить pull от 0 и заменить подтверждённый снимок.
        val second = runSession(local)

        assertTrue(second.message, second.ok)
        assertTrue("чистая t1 должна исчезнуть после полного снимка", local.tasks.none { it.id == "t1" })
        assertNotNull("dirty t2 должна уехать", fake.storedTask("t2"))
        assertFalse("после успешной recovery outbox очищается", outbox.hasDirty())
    }

    @Test
    fun `local edit during reset survives and is pushed on retry`() {
        val local = MemoryLocal(
            tasks = listOf(Task(id = "t1", text = "старая", modified = "2026_11_22_10_00_00_000"))
        )
        outbox.markTask("t1")
        fake.rejectNextPushesWithReset()
        val api = InjectingApi(delegate = api(), injectOnPull = false) {
            local.externalEditTask("t1") {
                it.copy(text = "новая во время reset", modified = "2026_11_22_12_00_00_000")
            }
            outbox.markTask("t1")
        }

        val outcome = runBlocking {
            ServerSyncSession(api = api, local = local, outbox = outbox, zone = utc).run()
        }

        assertTrue(outcome.message, outcome.ok)
        assertTrue(outcome.retriedReset)
        assertEquals(
            "новая во время reset",
            fake.storedTask("t1")!!.get("text").asString
        )
        assertEquals("новая во время reset", local.tasks.single().text)
        assertFalse(outbox.hasDirty())
    }

    @Test
    fun `reset full pull removes clean row absent on server`() {
        val local = MemoryLocal(
            tasks = listOf(
                Task(id = "t1", text = "пропала на сервере", modified = "2026_11_22_09_00_00_000"),
                Task(id = "t2", text = "локальная", modified = "2026_11_22_10_00_00_000")
            )
        )
        outbox.markTask("t2")
        fake.rejectNextPushesWithReset()

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue("подтверждённая строка без серверной версии удаляется", local.tasks.none { it.id == "t1" })
        assertNull("удалённая строка не должна воскреснуть на сервере", fake.storedTask("t1"))
        assertNotNull("dirty t2 должна уехать после повтора", fake.storedTask("t2"))
        assertFalse(outbox.hasDirty())
    }

    @Test
    fun `reset full pull removes clean row deleted on server`() {
        val local = MemoryLocal(
            tasks = listOf(
                Task(id = "t1", text = "удалена на сервере", modified = "2026_11_22_09_00_00_000"),
                Task(id = "t2", text = "локальная", modified = "2026_11_22_10_00_00_000")
            )
        )
        outbox.markTask("t2")
        fake.rejectNextPushesWithReset()
        fake.beforePush = {
            fake.seedTask(
                ServerTaskChange(
                    id = "t1",
                    deleted = 1,
                    updatedAt = "2026-11-22 11:00:00.000"
                )
            )
        }

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertTrue("t1 не должна воскреснуть", local.tasks.none { it.id == "t1" })
        assertEquals(1, fake.storedTask("t1")!!.get("deleted").asInt)
        assertNotNull("t2 должна уехать после повтора", fake.storedTask("t2"))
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
        assertEquals("2026_11_22_10_00_00_000", local.notes.single().modified)
        assertEquals("2026_11_22_11_00_00_000", local.notes.single().textModified)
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
    // Правки во время синка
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

    @Test
    fun `newer note metadata does not drop pending newer local text`() {
        fake.seedNote(
            ServerNoteChange(id = "n1", title = "серверный заголовок", updatedAt = "2026-11-22 11:00:00.000")
        )
        val local = MemoryLocal(
            notes = listOf(
                Note(
                    id = "n1",
                    title = "локальный заголовок",
                    text = "локальная правка текста",
                    modified = "2026_11_22_10_00_00_000",
                    textModified = "2026_11_22_12_00_00_000",
                    hasText = true
                )
            )
        )
        outbox.markNoteText("n1")

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        val merged = local.notes.single()
        assertEquals("серверный заголовок", merged.title)
        assertEquals("локальная правка текста", merged.text)
        assertEquals("локальная правка текста", fake.storedNoteText("n1")!!.get("content").asString)
        assertFalse(outbox.hasDirty())
    }

    @Test
    fun `reset full pull replaces clean row present on server with older server version`() {
        fake.seedTask(
            ServerTaskChange(id = "t1", text = "серверная старая", updatedAt = "2026-11-22 09:00:00.000")
        )
        val local = MemoryLocal(
            tasks = listOf(
                Task(id = "t1", text = "локальная чистая новая", modified = "2026_11_22_10_00_00_000")
            ),
            initialRev = "99"
        )

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertEquals("серверная старая", local.tasks.single().text)
        assertEquals("2026_11_22_09_00_00_000", local.tasks.single().modified)
        assertFalse(outbox.hasDirty())
    }

    @Test
    fun `concurrent edit during reset pull keeps server clean rows and pushes the edit`() {
        // На сервере: t1 — старая версия (локально clean и «новее»), t3 — только серверная.
        fake.seedTask(
            ServerTaskChange(id = "t1", text = "серверная старая", updatedAt = "2026-11-22 09:00:00.000")
        )
        fake.seedTask(
            ServerTaskChange(id = "t3", text = "только на сервере", updatedAt = "2026-11-22 09:30:00.000")
        )
        val local = MemoryLocal(
            tasks = listOf(
                Task(id = "t1", text = "локальная чистая новая", modified = "2026_11_22_10_00_00_000"),
                Task(id = "t2", text = "чистая, отсутствует на сервере", modified = "2026_11_22_09_00_00_000")
            ),
            initialRev = "99"
        )
        val raceTask = Task(
            id = "race-reset-pull",
            text = "правка во время reset-pull",
            modified = "2026_11_22_12_00_00_000"
        )
        val api = InjectingApi(delegate = api(), injectOnPull = true) {
            local.externalAddTask(raceTask)
            outbox.markTask(raceTask.id)
        }

        val outcome = runBlocking {
            ServerSyncSession(api = api, local = local, outbox = outbox, zone = utc).run()
        }

        assertTrue(outcome.message, outcome.ok)
        assertTrue("должна выполниться полная сверка", outcome.resetApplied)
        // Clean-строка на сервере заменяется серверной версией, несмотря на правку во время pull.
        val t1 = local.tasks.first { it.id == "t1" }
        assertEquals("серверная старая", t1.text)
        assertEquals("2026_11_22_09_00_00_000", t1.modified)
        // Clean-строка, отсутствующая в снимке, удалена и не воскрешена на сервере.
        assertNull(
            "clean-строка без серверной версии не должна воскреснуть",
            local.tasks.firstOrNull { it.id == "t2" }
        )
        assertNull("t2 не должна уехать на сервер как удаление", fake.storedTask("t2"))
        // Конкурентная правка сохранена и отправлена.
        assertEquals(
            "правка во время reset-pull",
            local.tasks.first { it.id == "race-reset-pull" }.text
        )
        assertEquals(
            "правка во время reset-pull",
            fake.storedTask("race-reset-pull")!!.get("text").asString
        )
        assertNotNull("серверная t3 получена", local.tasks.firstOrNull { it.id == "t3" })
        assertFalse("очередь пуста: clean-строки не помечены", outbox.hasDirty())
    }

    @Test
    fun `large outbox is pushed in batches of at most 5000 per section`() {
        val tasks = (1..5001).map {
            Task(id = "b$it", text = "x", modified = "2026_11_22_10_00_00_000")
        }
        val local = MemoryLocal(tasks = tasks)
        outbox.markAll(tasks, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertNotNull(fake.storedTask("b5001"))
        val pushRequests = fake.syncRequests.filter { req ->
            val ch = req.getAsJsonObject("changes")
            ch != null && ch.getAsJsonArray("tasks")?.size() ?: 0 > 0
        }
        assertTrue("должно быть несколько пакетов push, было ${pushRequests.size}", pushRequests.size >= 2)
        assertTrue(pushRequests.all { it.getAsJsonObject("changes").getAsJsonArray("tasks").size() <= 5000 })
        assertEquals(5001, pushRequests.sumOf { it.getAsJsonObject("changes").getAsJsonArray("tasks").size() })
        assertFalse(outbox.hasDirty())
    }

    @Test
    fun `skipped element does not stop following batches in one sync`() {
        val oversize = Task(
            id = "too-big",
            text = "x".repeat(256 * 1024 + 1),
            modified = "2026_11_22_10_00_00_000"
        )
        val tasks = (1..5001).map {
            Task(id = "s$it", text = "x", modified = "2026_11_22_10_00_00_000")
        } + oversize
        val local = MemoryLocal(tasks = tasks)
        outbox.markAll(tasks, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

        val outcome = runSession(local)

        assertTrue(outcome.message, outcome.ok)
        assertEquals("skipped считается по одному разу на id", 1, outcome.skipped)
        assertNotNull("хвост очереди уехал в этом же запуске", fake.storedTask("s5001"))
        val pushRequests = fake.syncRequests.filter { req ->
            val ch = req.getAsJsonObject("changes")
            ch != null && (ch.getAsJsonArray("tasks")?.size() ?: 0) > 0
        }
        assertTrue(
            "skipped-элемент не должен останавливать цикл пакетов: ${pushRequests.size}",
            pushRequests.size >= 2
        )
        assertEquals(
            5001,
            pushRequests.sumOf { it.getAsJsonObject("changes").getAsJsonArray("tasks").size() }
        )
        assertNull("oversize-элемент не отправляется", fake.storedTask("too-big"))
        assertEquals("oversize остаётся в outbox", setOf("too-big"), outbox.snapshot().taskIds)
    }

    /** Делегат, который после reset-ответа push роняет следующий pull. */
    private class FailingRecoveryApi(
        private val delegate: ServerApi
    ) : ServerApi by delegate {
        private var failNextPull = false

        override suspend fun sync(baseRev: Long, changes: SyncChanges): SyncResponse {
            if (failNextPull && changes.isEmpty()) {
                failNextPull = false
                throw ServerException(ServerErrorKind.NETWORK, "recovery pull failed")
            }
            val response = delegate.sync(baseRev, changes)
            if (response.resetRequired && !changes.isEmpty()) failNextPull = true
            return response
        }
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
