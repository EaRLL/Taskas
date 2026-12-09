package cafe.`as`.taskas.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Миграция legacy JSON → SQLite: разбор файлов, нормализация режима sync,
 * перенос base_rev/server_dirty и защита от повреждённых/будущих форматов.
 */
class LegacyJsonTest {

    private val tasksJson = """
        {
          "version": 3,
          "lastModified": "2026_11_22_00_40_35",
          "tasks": [{
            "id": "t1",
            "text": "Задача",
            "state": 1,
            "wasRed": false,
            "hasDue": true,
            "due_year": 2026,
            "due_month": 12,
            "due_day": 1,
            "priority": 2,
            "extra1": "работа",
            "extra2": "",
            "extra3": "",
            "extra4": "",
            "extra5": "",
            "modified": "2026_11_22_10_00_00_123"
          }],
          "deleted": [{"id": "t2", "modified": "2026_11_22_11_00_00_000"}]
        }
    """.trimIndent()

    private val notesJson = """
        {
          "version": 3,
          "lastModified": "2026_11_22_00_40_35",
          "notes": [{
            "id": "2026_11_22_10_00_00_456",
            "title": "Заметка",
            "modified": "2026_11_22_10_00_00_456",
            "text": "# Текст\n\n- [ ] пункт"
          }],
          "deleted": [{"id": "2026_11_20_10_00_00_000", "modified": "2026_11_21_00_00_00_000"}]
        }
    """.trimIndent()

    /** Ключ прежней облачной секции, собранный из частей. */
    private val legacyCloudKey = "google" + "Drive"

    private val settingsJson = """
        {
          "version": 4,
          "system": {
            "sync": 2,
            "pinHash": "abc",
            "pinSalt": "def",
            "pinIterations": 120000,
            "theme": "Nord"
          },
          "$legacyCloudKey": {"ClientId": "id", "RefreshToken": "token"},
          "server": {
            "url": "https://legacy.example.test/taskas",
            "login": "alice",
            "password": "secret",
            "lastRev": "42"
          }
        }
    """.trimIndent()

    private fun parse(
        tasks: String? = tasksJson,
        notes: String? = notesJson,
        settings: String? = settingsJson,
        dirtyTasks: Set<String> = emptySet(),
        dirtyNotes: Set<String> = emptySet()
    ): LegacyJson.ParseResult = LegacyJson.parse(
        LegacyJson.Sources(
            tasksJson = tasks,
            notesJson = notes,
            settingsJson = settings,
            dirtyTaskIds = dirtyTasks,
            dirtyNoteIds = dirtyNotes
        )
    )

    @Test
    fun `v3 json is parsed into sqlite rows`() {
        val result = parse()
        assertNull(result.error)
        val snapshot = result.snapshot!!

        assertEquals(1, snapshot.tasks.size)
        assertEquals("Задача", snapshot.tasks.single().text)
        assertEquals("работа", snapshot.tasks.single().extra1)
        assertEquals(2026, snapshot.tasks.single().dueYear)
        assertEquals(1, snapshot.taskTombstones.size)
        assertEquals("t2", snapshot.taskTombstones.single().id)

        assertEquals(1, snapshot.notes.size)
        assertEquals("# Текст\n\n- [ ] пункт", snapshot.notes.single().text)
        assertEquals("", snapshot.notes.single().folderId)
        assertEquals(1, snapshot.noteTombstones.size)

        assertTrue(snapshot.settingsPresent)
        assertEquals(42L, snapshot.baseRev)
        assertEquals(2, snapshot.settings.system.sync)
        assertEquals("abc", snapshot.settings.system.pinHash)
        assertEquals("def", snapshot.settings.system.pinSalt)
    }

    @Test
    fun `plan resets base rev for folder hydration and keeps only dirty outbox`() {
        val result = parse(dirtyTasks = setOf("t1", "t2", "ghost"), dirtyNotes = emptySet())
        val plan = LegacyJson.plan(result.snapshot!!)

        // Старый Android не знал папок, поэтому после миграции нужен один
        // полный pull: base_rev=0. Полный push при этом не нужен.
        assertEquals(0L, plan.baseRev)
        assertFalse("при известной ревизии полный push не нужен", plan.initialFullPushQueued)
        assertTrue(plan.warnings.any { it.contains("полная сверка") })
        assertEquals(2, plan.outboxSeeds.size)
        assertTrue(plan.outboxSeeds.any {
            it.entity == Outbox.ENTITY_TASKS && it.id == "t1" && it.operation == Outbox.OP_UPSERT
        })
        assertTrue(plan.outboxSeeds.any {
            it.entity == Outbox.ENTITY_TASKS && it.id == "t2" && it.operation == Outbox.OP_DELETE
        })
        assertTrue(plan.warnings.any { it.contains("устаревших id") })

        // Настройки: PIN и серверные креды перенесены, URL сохранён, sync = 2.
        assertEquals("2", plan.settings[SettingsCodec.KEY_SYNC])
        assertEquals("abc", plan.settings[SettingsCodec.KEY_PIN_HASH])
        assertEquals("secret", plan.settings[SettingsCodec.KEY_SERVER_PASSWORD])
        assertEquals("https://legacy.example.test/taskas", plan.settings[SettingsCodec.KEY_SERVER_URL])
        assertFalse(plan.settings.keys.any { it.contains("google", ignoreCase = true) })
        assertFalse(
            "lastRev должен жить в sync_state, а не в settings",
            plan.settings.keys.any { it.contains("lastRev", ignoreCase = true) }
        )
        assertTrue(plan.deleteLegacyJson)
    }

    @Test
    fun `legacy google sync mode becomes offline`() {
        val settings = settingsJson.replace("\"sync\": 2", "\"sync\": 1")
            .replace("\"lastRev\": \"42\"", "\"lastRev\": \"\"")
        val result = parse(settings = settings)
        val plan = LegacyJson.plan(result.snapshot!!)

        assertEquals("0", plan.settings[SettingsCodec.KEY_SYNC])
        assertFalse(plan.initialFullPushQueued)
        assertTrue(plan.outboxSeeds.isEmpty())
    }

    @Test
    fun `first server sync queues all local data once`() {
        val settings = settingsJson.replace("\"lastRev\": \"42\"", "\"lastRev\": \"\"")
        val result = parse(settings = settings)
        val plan = LegacyJson.plan(result.snapshot!!)

        assertTrue(plan.initialFullPushQueued)
        // 1 задача + 1 надгробие + 1 заметка + 1 надгробие заметки.
        assertEquals(4, plan.outboxSeeds.size)
        assertEquals(0L, plan.baseRev)
    }

    @Test
    fun `corrupt json is reported and not silently dropped`() {
        val result = parse(tasks = "{ this is not json")
        assertNotNull(result.error)
        assertNull(result.snapshot)
        assertTrue(result.error!!.contains("tasks_local.json"))
    }

    @Test
    fun `future json version aborts migration`() {
        val future = tasksJson.replace("\"version\": 3", "\"version\": 4")
        val result = parse(tasks = future)
        assertNotNull(result.error)
        assertTrue(result.error!!.contains("новее"))
    }

    @Test
    fun `old json version is imported but original stays`() {
        val old = tasksJson.replace("\"version\": 3", "\"version\": 2")
        val result = parse(tasks = old)
        assertNull(result.error)
        val plan = LegacyJson.plan(result.snapshot!!)

        assertFalse("старый JSON не удаляем молча", plan.deleteLegacyJson)
        assertTrue(plan.warnings.any { it.contains("версии 2") || it.contains("оставлен") })
    }

    @Test
    fun `missing files produce empty defaults`() {
        val result = parse(tasks = null, notes = null, settings = null)
        assertNull(result.error)
        val plan = LegacyJson.plan(result.snapshot!!)
        assertTrue(plan.tasks.isEmpty())
        assertTrue(plan.notes.isEmpty())
        assertTrue(plan.outboxSeeds.isEmpty())
        assertEquals(0L, plan.baseRev)
        assertEquals("0", plan.settings[SettingsCodec.KEY_SYNC])
    }

    @Test
    fun `tombstone newer than live row wins during migration`() {
        val json = """
            {
              "version": 3,
              "lastModified": "",
              "tasks": [{
                "id": "t1",
                "text": "старая",
                "state": 1,
                "modified": "2026_11_21_10_00_00_123"
              }],
              "deleted": [{"id": "t1", "modified": "2026_11_22_10_00_00_000"}]
            }
        """.trimIndent()
        val result = parse(tasks = json)
        val snapshot = result.snapshot!!

        assertTrue("старая живая запись должна уступить надгробию", snapshot.tasks.isEmpty())
        assertTrue(snapshot.taskTombstones.any { it.id == "t1" })
        assertTrue(result.warnings.any { it.contains("конфликт") })
    }

    @Test
    fun `settings with null section is treated as corrupt`() {
        val result = parse(settings = """{"version":4,"system":null,"server":null}""")
        assertNotNull(result.error)
    }
}
