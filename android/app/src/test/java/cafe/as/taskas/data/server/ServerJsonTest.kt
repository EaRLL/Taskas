package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TaskPriority
import cafe.`as`.taskas.data.model.TaskState
import cafe.`as`.taskas.data.model.Tombstone
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/**
 * Маппинг Taskas ↔ snake_case DTO сервера Taskas.
 * Зона фиксирована UTC, чтобы ожидаемые строки времени были детерминированными.
 */
class ServerJsonTest {

    private val gson = ServerGson.gson
    private val utc = ZoneOffset.UTC

    private val task = Task(
        id = "2026_11_22_10_00_00",
        text = "Купить хлеб",
        state = TaskState.RED,
        wasRed = true,
        hasDue = true,
        dueYear = 2026,
        dueMonth = 12,
        dueDay = 1,
        priority = TaskPriority.HIGH,
        extra1 = "работа",
        extra2 = "e2",
        extra3 = "e3",
        extra4 = "e4",
        extra5 = "e5",
        modified = "2026_11_22_10_00_00_123"
    )

    @Test
    fun `task push mapping uses snake_case and due date`() {
        val change = ServerMapper.taskChange(task, utc)
        val obj = gson.toJsonTree(change).asJsonObject

        assertEquals("2026_11_22_10_00_00", obj.get("id").asString)
        assertEquals("Купить хлеб", obj.get("text").asString)
        assertEquals(0, obj.get("state").asInt)
        assertEquals(1, obj.get("was_red").asInt)
        assertEquals(1, obj.get("has_due").asInt)
        assertEquals("2026-12-01", obj.get("due_date").asString)
        assertEquals(2, obj.get("priority").asInt)
        assertEquals("работа", obj.get("extra1").asString)
        assertEquals("e5", obj.get("extra5").asString)
        assertEquals("2026-11-22 10:00:00.123", obj.get("updated_at").asString)
        assertEquals(0, obj.get("deleted").asInt)
        assertFalse("camelCase не должен просачиваться", obj.has("wasRed"))
    }

    @Test
    fun `task without due sends null due_date`() {
        val plain = Task(id = "t1", text = "t", modified = "2026_11_22_10_00_00_000")
        val change = ServerMapper.taskChange(plain, utc)

        assertEquals(0, change.hasDue)
        assertNull(change.dueDate)
        val obj = gson.toJsonTree(change).asJsonObject
        assertTrue("due_date должен присутствовать как null", obj.has("due_date"))
    }

    @Test
    fun `task pulled from server`() {
        val change = ServerTaskChange(
            id = "t1",
            text = "из сервера",
            state = 2,
            wasRed = 1,
            hasDue = 1,
            dueDate = "2026-12-31",
            priority = 4,
            extra1 = "x",
            updatedAt = "2026-11-22 10:00:00.123",
            deleted = 0
        )
        val parsed = ServerMapper.taskFrom(change, ZoneOffset.UTC)!!

        assertEquals("t1", parsed.id)
        assertEquals("из сервера", parsed.text)
        assertEquals(TaskState.DONE, parsed.state)
        assertTrue(parsed.wasRed)
        assertTrue(parsed.hasDue)
        assertEquals(2026, parsed.dueYear)
        assertEquals(12, parsed.dueMonth)
        assertEquals(31, parsed.dueDay)
        assertEquals(TaskPriority.LOW, parsed.priority)
        assertEquals("2026_11_22_10_00_00_123", parsed.modified)
    }

    @Test
    fun `task with has_due false ignores due_date`() {
        val change = ServerTaskChange(
            id = "t1",
            hasDue = 0,
            dueDate = "2026-12-31",
            updatedAt = "2026-11-22 10:00:00.000"
        )
        val parsed = ServerMapper.taskFrom(change, utc)!!

        assertFalse(parsed.hasDue)
        assertEquals(0, parsed.dueYear)
    }

    @Test
    fun `invalid id is rejected`() {
        assertNull(ServerMapper.taskFrom(ServerTaskChange(id = "bad/id"), utc))
        assertNull(ServerMapper.noteFrom(ServerNoteChange(id = ""), utc))
        assertNull(ServerMapper.taskFrom(ServerTaskChange(id = "a".repeat(65)), utc))
        assertTrue(ServerMapper.isValidId("2026_11_22_10_00_00"))
        assertTrue(ServerMapper.isValidId("task-1_x"))
    }

    @Test
    fun `deleted task maps to tombstone`() {
        val change = ServerTaskChange(
            id = "t1",
            deleted = 1,
            updatedAt = "2026-11-22 12:00:00.000"
        )
        val tomb = ServerMapper.taskTombstoneFrom(change, utc)!!
        val pushed = ServerMapper.taskTombstoneChange(tomb, utc)

        assertEquals("t1", tomb.id)
        assertEquals("2026_11_22_12_00_00_000", tomb.modified)
        assertEquals(1, pushed.deleted)
        assertEquals("2026-11-22 12:00:00.000", pushed.updatedAt)
    }

    @Test
    fun `note and note text mapping`() {
        val note = Note(
            id = "2026_11_22_10_00_00_123",
            title = "Заголовок",
            modified = "2026_11_22_10_00_00_123",
            text = "# Текст\nстрока"
        )
        val meta = gson.toJsonTree(ServerMapper.noteChange(note, utc)).asJsonObject
        val text = gson.toJsonTree(ServerMapper.noteTextChange(note, utc)).asJsonObject

        assertEquals("Заголовок", meta.get("title").asString)
        assertEquals("2026-11-22 10:00:00.123", meta.get("updated_at").asString)
        assertEquals(0, meta.get("deleted").asInt)
        assertEquals(note.id, text.get("note_id").asString)
        assertEquals("# Текст\nстрока", text.get("content").asString)

        val parsedText = ServerMapper.noteTextFrom(
            ServerNoteTextChange(
                noteId = note.id,
                content = "abc",
                updatedAt = "2026-11-22 10:00:00.123"
            ),
            utc
        )!!
        assertEquals("2026_11_22_10_00_00_123", parsedText.modified)
    }

    @Test
    fun `note text change uses textModified and metadata change uses modified`() {
        val note = Note(
            id = "2026_11_22_10_00_00_123",
            title = "Заголовок",
            modified = "2026_11_22_10_00_00_123",
            text = "текст",
            textModified = "2026_11_22_12_00_00_500",
            hasText = true
        )
        val meta = gson.toJsonTree(ServerMapper.noteChange(note, utc)).asJsonObject
        val text = gson.toJsonTree(ServerMapper.noteTextChange(note, utc)).asJsonObject

        assertEquals("2026-11-22 10:00:00.123", meta.get("updated_at").asString)
        assertEquals(
            "текст заметки должен уходить с собственным textModified",
            "2026-11-22 12:00:00.500",
            text.get("updated_at").asString
        )
        assertEquals("текст", text.get("content").asString)
    }

    @Test
    fun `empty modified falls back to current server time`() {
        val change = ServerMapper.taskChange(Task(id = "t1", modified = ""), utc)

        assertTrue(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}""").matches(change.updatedAt))
    }

    @Test
    fun `sync request is serialized with snake_case`() {
        val request = SyncRequest(
            baseRev = 12,
            changes = SyncChanges(
                tasks = listOf(ServerMapper.taskChange(task, utc)),
                notes = listOf(ServerMapper.noteChange(Note(id = "n1", title = "n"), utc)),
                noteTexts = listOf(ServerMapper.noteTextChange(Note(id = "n1"), utc)),
                files = emptyList()
            )
        )
        val obj = gson.toJsonTree(request).asJsonObject

        assertEquals(12, obj.get("base_rev").asInt)
        val changes = obj.getAsJsonObject("changes")
        assertTrue(changes.has("tasks"))
        assertTrue(changes.has("notes"))
        assertTrue(changes.has("note_texts"))
        assertTrue(changes.has("files"))
        assertTrue(changes.getAsJsonArray("tasks")[0].asJsonObject.has("was_red"))
        assertFalse(changes.getAsJsonArray("tasks")[0].asJsonObject.has("wasRed"))
    }

    @Test
    fun `sync request serializes pull sections without unsupported ones`() {
        val obj = gson.toJsonTree(SyncRequest(baseRev = 1, changes = SyncChanges())).asJsonObject
        val sections = obj.getAsJsonArray("pull_sections").map { it.asString }

        assertEquals(listOf("tasks", "note_folders", "notes", "note_texts"), sections)
        assertFalse(sections.contains("canvases"))
        assertFalse(sections.contains("settings"))
        assertFalse(sections.contains("files"))
    }

    @Test
    fun `note change drops folder id that is not live locally`() {
        val note = Note(id = "n1", title = "t", modified = "2026_11_22_10_00_00_000", folderId = "f1")

        // Папка жива — folder_id уходит как есть.
        assertEquals("f1", ServerMapper.noteChange(note, utc, setOf("f1")).folderId)
        // Папка мертва/неизвестна — заметка уходит в корень, а не в вечный invalid_folder_id.
        assertEquals("", ServerMapper.noteChange(note, utc, emptySet()).folderId)
        assertEquals("", ServerMapper.noteChange(note, utc, setOf("other")).folderId)
        // Без множества (прямой вызов маппера) — прежнее поведение: валидный формат сохраняется.
        assertEquals("f1", ServerMapper.noteChange(note, utc).folderId)
        // Невалидный формат — всегда корень, даже если строка есть в множестве.
        assertEquals("", ServerMapper.noteChange(note.copy(folderId = "bad id!"), utc, setOf("bad id!")).folderId)
        // Пустой folder_id — корень.
        assertEquals("", ServerMapper.noteChange(note.copy(folderId = ""), utc, setOf("f1")).folderId)
    }

    @Test
    fun `sync response from server is parsed`() {
        val sample = """
            {
              "rev": 15,
              "up_to_date": false,
              "changes": {
                "tasks": [{"id":"t1","text":"a","state":1,"was_red":0,"has_due":false,
                  "due_date":null,"priority":-1,"extra1":"","updated_at":"2026-11-22 10:00:00.000","deleted":0,"rev":15}],
                "notes": [],
                "note_texts": [{"note_id":"n1","content":"txt","updated_at":"2026-11-22 10:00:00.000","rev":15}],
                "files": []
              },
              "conflicts": [
                {"entity":"tasks","id":"t1","reason":"server_newer",
                 "server_updated_at":"2026-11-22 10:00:00.000","server_rev":14,
                 "client_updated_at":"2026-11-22 09:59:59.000"}
              ],
              "has_more": true,
              "reset_required": false,
              "server_time": "2026-11-22T01:45:00.000Z"
            }
        """.trimIndent()

        val response = gson.fromJson(sample, SyncResponse::class.java)

        assertEquals(15, response.rev)
        assertFalse(response.upToDate)
        assertTrue(response.hasMore)
        assertFalse(response.resetRequired)
        assertEquals(1, response.changes.tasks.size)
        assertEquals("t1", response.changes.tasks[0].id)
        assertNull(response.changes.tasks[0].dueDate)
        assertEquals(1, response.changes.noteTexts.size)
        assertEquals("n1", response.changes.noteTexts[0].noteId)
        assertEquals(1, response.conflicts.size)
        assertTrue(response.conflicts[0].isServerNewer)
        assertEquals("2026-11-22 10:00:00.000", response.conflicts[0].serverUpdatedAt)
        assertEquals(14, response.conflicts[0].serverRev)
    }

    @Test
    fun `empty changes object is tolerated`() {
        val response = gson.fromJson(
            """{"rev":5,"up_to_date":true,"changes":{},"conflicts":[],"has_more":false,"reset_required":false}""",
            SyncResponse::class.java
        )
        assertTrue(response.upToDate)
        assertTrue(response.changes.tasks.isEmpty())
        assertTrue(response.changes.notes.isEmpty())
        assertTrue(response.changes.noteTexts.isEmpty())
        assertEquals(5, response.rev)
    }

    @Test
    fun `limits are measured in UTF-8 bytes`() {
        assertEquals(2, ServerMapper.utf8Length("я"))
        assertTrue(ServerPushBuilder.noteFitsLimits(Note(id = "n", title = "t", text = "x".repeat(1024 * 1024))))
        assertFalse(
            ServerPushBuilder.noteFitsLimits(
                Note(id = "n", title = "t", text = "x".repeat(1024 * 1024 + 1))
            )
        )
        assertFalse(
            ServerPushBuilder.taskFitsLimits(
                Task(id = "t", text = "x".repeat(256 * 1024 + 1))
            )
        )
        assertFalse(
            ServerPushBuilder.taskFitsLimits(
                Task(id = "t", text = "x", extra1 = "y".repeat(256))
            )
        )
    }

    @Test
    fun `unknown fields are ignored`() {
        val json = """
            {"rev":3,"changes":{"tasks":[{"id":"t1","text":"x","future_field":1}]},
             "conflicts":[],"has_more":false,"reset_required":false,"new_top":true}
        """.trimIndent()
        val response = gson.fromJson(json, SyncResponse::class.java)
        val obj = JsonParser.parseString(json).asJsonObject

        assertEquals(3, response.rev)
        assertEquals(1, response.changes.tasks.size)
        assertTrue(obj.get("new_top").asBoolean)
    }

    @Test
    fun `tombstone mapping for notes`() {
        val tomb = Tombstone("n1", "2026_11_22_10_00_00_000")
        val pushed = ServerMapper.noteTombstoneChange(tomb, utc)

        assertEquals("n1", pushed.id)
        assertEquals(1, pushed.deleted)
        assertEquals("2026-11-22 10:00:00.000", pushed.updatedAt)
    }
}
