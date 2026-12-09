package cafe.`as`.taskas.data.model

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Защита legacy-формата `tasks_local.json` от регрессий при миграции в SQLite.
 *
 * Главный риск: поле `modified` обязательно для per-item слияния (TaskMerge.cpp).
 * Если оно пропадёт из модели, миграция и синхронизация потеряют метки
 * времени у всех задач.
 */
class TaskJsonTest {

    private val desktopTaskJson = """
        {
          "id": "2026_10_18_22_27_17",
          "text": "задача #тег",
          "state": 0,
          "wasRed": true,
          "hasDue": true,
          "due_year": 2026,
          "due_month": 11,
          "due_day": 22,
          "priority": 3,
          "extra1": "APP КПП",
          "extra2": "",
          "extra3": "",
          "extra4": "",
          "extra5": "",
          "modified": "2026_11_22_00_09_16"
        }
    """.trimIndent()

    @Test
    fun `desktop json is read including modified`() {
        val task = GsonProvider.gson.fromJson(desktopTaskJson, Task::class.java)

        assertEquals("2026_10_18_22_27_17", task.id)
        assertEquals(TaskState.RED, task.state)
        assertEquals(TaskPriority.MEDIUM, task.priority)
        assertEquals("2026_11_22_00_09_16", task.modified)
        assertEquals(2026, task.dueYear)
        assertEquals("APP КПП", task.extra1)
    }

    @Test
    fun `modified survives serialization round trip`() {
        val task = GsonProvider.gson.fromJson(desktopTaskJson, Task::class.java)
        val file = TasksFile(version = 2, lastModified = "2026_11_22_00_40_35", tasks = listOf(task))

        val json = GsonProvider.gson.toJson(file)
        val restored = GsonProvider.gson.fromJson(json, TasksFile::class.java)

        assertEquals("2026_11_22_00_40_35", restored.lastModified)
        assertEquals(2, restored.version)
        assertEquals(1, restored.tasks.size)
        assertEquals(
            "Поле modified обязано сохраняться при записи",
            "2026_11_22_00_09_16",
            restored.tasks.single().modified
        )
    }

    @Test
    fun `modified key is present in written json`() {
        val task = Task(id = "2026_01_01_00_00_00", text = "x", modified = "2026_01_01_00_00_00_123")
        val obj = JsonParser.parseString(GsonProvider.gson.toJson(task)).asJsonObject

        assertTrue("Ключ modified должен писаться в JSON", obj.has("modified"))
        assertEquals("2026_01_01_00_00_00_123", obj.get("modified").asString)
    }

    @Test
    fun `state and priority use desktop integer values`() {
        val obj = JsonParser.parseString(GsonProvider.gson.toJson(
            Task(state = TaskState.DONE, priority = TaskPriority.URGENT)
        )).asJsonObject

        assertEquals("DONE должен писаться как 2 (как в AppSync.h)", 2, obj.get("state").asInt)
        assertEquals("URGENT должен писаться как 1", 1, obj.get("priority").asInt)
        assertFalse(obj.get("hasDue").asBoolean)
    }
}
