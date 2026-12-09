package cafe.`as`.taskas.data.model

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Защита legacy-схемы v3 (`tasks_local.json` / `notes_local.json`) от регрессий
 * при миграции JSON → SQLite.
 *
 * Проверяются две вещи:
 * 1. запись v3 содержит `version: 3` и массив `deleted`;
 * 2. round-trip сохраняет все поля, включая надгробия и `text`.
 * v1/v2 и `.md`-заметки удалены — тестов на них больше нет.
 */
class V3JsonTest {

    private val gson = GsonProvider.gson

    private val desktopTask = Task(
        id = "2026_10_18_22_27_17",
        text = "задача #тег",
        state = TaskState.RED,
        wasRed = true,
        hasDue = true,
        dueYear = 2026,
        dueMonth = 11,
        dueDay = 22,
        priority = TaskPriority.MEDIUM,
        extra1 = "APP КПП",
        extra2 = "e2",
        extra3 = "e3",
        extra4 = "e4",
        extra5 = "e5",
        modified = "2026_11_22_00_09_16_123"
    )

    // ------------------------------------------------------------------
    // tasks
    // ------------------------------------------------------------------

    @Test
    fun `tasks v3 round trip keeps tasks deleted and version`() {
        val file = TasksFile(
            version = TasksFile.CURRENT_VERSION,
            lastModified = "2026_11_22_00_40_35",
            tasks = listOf(desktopTask),
            deleted = listOf(
                Tombstone(id = "2026_01_01_00_00_00", modified = "2026_11_20_10_00_00_500")
            )
        )

        val json = gson.toJson(file)
        val obj = JsonParser.parseString(json).asJsonObject
        assertEquals("десктоп ждёт version=3", 3, obj.get("version").asInt)
        assertTrue("массив deleted обязателен в v3", obj.has("deleted"))
        assertEquals(
            "2026_01_01_00_00_00",
            obj.getAsJsonArray("deleted")[0].asJsonObject.get("id").asString
        )
        assertEquals(
            "2026_11_20_10_00_00_500",
            obj.getAsJsonArray("deleted")[0].asJsonObject.get("modified").asString
        )

        val restored = gson.fromJson(json, TasksFile::class.java)
        assertEquals(3, restored.version)
        assertEquals("2026_11_22_00_40_35", restored.lastModified)
        assertEquals(1, restored.tasks.size)
        assertEquals(desktopTask, restored.tasks.single())
        assertEquals(1, restored.deleted.size)
        assertEquals("2026_01_01_00_00_00", restored.deleted.single().id)
        assertEquals("2026_11_20_10_00_00_500", restored.deleted.single().modified)
    }

    @Test
    fun `tasks v3 default object writes empty deleted array`() {
        val obj = JsonParser.parseString(gson.toJson(TasksFile())).asJsonObject

        assertEquals(3, obj.get("version").asInt)
        assertTrue("даже пустой deleted должен присутствовать", obj.has("deleted"))
        assertEquals(0, obj.getAsJsonArray("deleted").size())
    }

    @Test
    fun `unknown fields of future version are tolerated`() {
        // Гипотетический v4 с дополнительным полем не должен ронять чтение.
        val future = """
            {
              "version": 4,
              "lastModified": "2026_11_22_00_40_35",
              "somethingNew": {"a": 1},
              "tasks": [{
                "id": "2026_10_18_22_27_17",
                "text": "t",
                "state": 1,
                "priority": -1,
                "futureField": "x"
              }],
              "deleted": []
            }
        """.trimIndent()

        val file = gson.fromJson(future, TasksFile::class.java)

        assertEquals(4, file.version)
        assertEquals("t", file.tasks.single().text)
        // Запись всегда идёт v3 (Android не умеет v4) — версия не «сохраняется».
        assertEquals(3, TasksFile.CURRENT_VERSION)
    }

    @Test
    fun `desktop v3 tasks sample is read as is`() {
        // Ровно то, что пишет десктоп 4.723 (GoogleSync.cpp: SerializeWithTime):
        // due_* только при hasDue, modified только если непустой, deleted всегда.
        val desktop = """
            {
              "version": 3,
              "lastModified": "2026_11_22_00_40_35",
              "tasks": [
                {
                  "id": "2026_10_18_22_27_17",
                  "text": "задача без срока",
                  "state": 1,
                  "wasRed": false,
                  "hasDue": false,
                  "priority": -1,
                  "extra1": "",
                  "extra2": "",
                  "extra3": "",
                  "extra4": "",
                  "extra5": ""
                },
                {
                  "id": "2026_11_20_10_00_00",
                  "text": "задача со сроком",
                  "state": 0,
                  "wasRed": true,
                  "hasDue": true,
                  "due_year": 2026,
                  "due_month": 12,
                  "due_day": 31,
                  "priority": 2,
                  "extra1": "работа",
                  "extra2": "",
                  "extra3": "",
                  "extra4": "",
                  "extra5": "",
                  "modified": "2026_11_21_09_30_00_123"
                }
              ],
              "deleted": [
                {"id": "2026_01_01_00_00_00", "modified": "2026_11_21_10_00_00_000"}
              ]
            }
        """.trimIndent()

        val file = gson.fromJson(desktop, TasksFile::class.java)

        assertEquals(3, file.version)
        assertEquals(2, file.tasks.size)
        assertEquals("", file.tasks[0].modified)
        assertFalse(file.tasks[0].hasDue)
        assertTrue(file.tasks[1].hasDue)
        assertEquals(2026, file.tasks[1].dueYear)
        assertEquals(12, file.tasks[1].dueMonth)
        assertEquals(31, file.tasks[1].dueDay)
        assertEquals(TaskPriority.HIGH, file.tasks[1].priority)
        assertEquals("2026_11_21_09_30_00_123", file.tasks[1].modified)
        assertEquals("2026_01_01_00_00_00", file.deleted.single().id)
        assertEquals("2026_11_21_10_00_00_000", file.deleted.single().modified)
    }

    @Test
    fun `desktop v3 notes sample is read as is`() {
        val desktop = """
            {
              "version": 3,
              "lastModified": "2026_11_22_00_40_35",
              "notes": [
                {"id": "2026_11_20_12_00_00_123", "title": "Пустая", "modified": "2026_11_20_12_00_00_123", "text": ""},
                {"id": "2026_11_21_08_00_00_000", "title": "С текстом", "modified": "2026_11_21_08_00_00_000", "text": "# Header\nbody"}
              ],
              "deleted": [{"id": "2026_01_01_00_00_00", "modified": "2026_11_21_00_00_00_000"}]
            }
        """.trimIndent()

        val file = gson.fromJson(desktop, NotesFile::class.java)

        assertEquals(3, file.version)
        assertEquals(2, file.notes.size)
        assertEquals("", file.notes[0].text)
        assertEquals("# Header\nbody", file.notes[1].text)
        assertEquals("2026_01_01_00_00_00", file.deleted.single().id)
    }

    // ------------------------------------------------------------------
    // notes
    // ------------------------------------------------------------------

    @Test
    fun `notes v3 round trip keeps text modified and deleted`() {
        val note = Note(
            id = "2026_11_20_12_00_00_123",
            title = "Заголовок",
            modified = "2026_11_20_12_00_00_123",
            text = "# Текст\n\n- [ ] пункт"
        )
        val file = NotesFile(
            version = NotesFile.CURRENT_VERSION,
            lastModified = "2026_11_22_00_40_35",
            notes = listOf(note),
            deleted = listOf(Tombstone("2026_01_01_00_00_00", "2026_11_21_00_00_00_000"))
        )

        val json = gson.toJson(file)
        val obj = JsonParser.parseString(json).asJsonObject
        assertEquals(3, obj.get("version").asInt)
        assertTrue(obj.has("deleted"))
        val noteObj = obj.getAsJsonArray("notes")[0].asJsonObject
        assertTrue("v3 обязан писать text", noteObj.has("text"))
        assertEquals("# Текст\n\n- [ ] пункт", noteObj.get("text").asString)

        val restored = gson.fromJson(json, NotesFile::class.java)
        assertEquals(3, restored.version)
        assertEquals(note, restored.notes.single())
        assertEquals(1, restored.deleted.size)
        assertEquals("2026_01_01_00_00_00", restored.deleted.single().id)
    }

    @Test
    fun `notes v3 writes empty text field`() {
        val json = gson.toJson(NotesFile(notes = listOf(Note(id = "2026_01_01_00_00_00"))))
        val noteObj = JsonParser.parseString(json).asJsonObject
            .getAsJsonArray("notes")[0].asJsonObject

        assertTrue("пустой text всё равно публикуется — по нему десктоп отличает v3", noteObj.has("text"))
        assertEquals("", noteObj.get("text").asString)
    }

    @Test
    fun `tombstone defaults are safe`() {
        val restored = gson.fromJson("""{"id":"2026_01_01_00_00_00"}""", Tombstone::class.java)
        assertEquals("2026_01_01_00_00_00", restored.id)
        assertEquals("", restored.modified)
    }
}
