package cafe.`as`.taskas.ai

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/**
 * JVM-тесты схемы/промпта и терпимого разбора JSON-ответа модели.
 */
class IntentJsonTest {

    private val today: LocalDate = LocalDate.of(2026, 11, 29)

    // --- схема и промпт ---------------------------------------------------

    @Test
    fun `schema is a closed object with all voice intent fields`() {
        val schema = JsonParser.parseString(IntentJson.jsonSchema()).asJsonObject
        assertEquals("object", schema.get("type").asString)
        assertTrue(schema.get("additionalProperties").isJsonPrimitive)
        assertFalse(schema.get("additionalProperties").asBoolean)

        val properties = schema.getAsJsonObject("properties")
        for (key in listOf("intent", "text", "important", "due", "time", "filter", "date")) {
            assertTrue("в схеме нет поля $key", properties.has(key))
        }

        val required = schema.getAsJsonArray("required").map { it.asString }
        assertEquals(listOf("intent"), required)
    }

    @Test
    fun `schema allows nulls and restricts intent values`() {
        val properties = JsonParser.parseString(IntentJson.jsonSchema())
            .asJsonObject
            .getAsJsonObject("properties")

        for (key in listOf("text", "important", "due", "time", "filter", "date")) {
            val types = properties.getAsJsonObject(key)
                .getAsJsonArray("type")
                .map { it.asString }
            assertTrue("поле $key должно допускать null", types.contains("null"))
        }

        val intents = properties.getAsJsonObject("intent")
            .getAsJsonArray("enum")
            .map { it.asString }
            .toSet()
        assertEquals(
            setOf("create_task", "query_tasks", "open_filter", "search_tasks", "unknown"),
            intents
        )
    }

    @Test
    fun `prompt contains date weekday text and output contract`() {
        val prompt = IntentJson.buildPrompt("Покажи задачи на сегодня", today)
        assertTrue(prompt.contains("2026-11-29"))
        assertTrue(prompt.contains("воскресенье"))
        assertTrue(prompt.contains("Покажи задачи на сегодня"))
        assertTrue(prompt.contains("\"intent\""))
        assertTrue(prompt.contains("create_task"))
        assertTrue(prompt.contains("query_tasks"))
    }

    // --- корректный JSON --------------------------------------------------

    @Test
    fun `parses valid create task json`() {
        val raw = """
            {"intent":"create_task","text":"Проверить отчёт","important":true,
             "due":"2026-02-28","time":"15:30","filter":null,"date":null}
        """.trimIndent()
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Проверить отчёт",
                important = true,
                dueDate = LocalDate.of(2026, 2, 28),
                time = LocalTime.of(15, 30)
            ),
            IntentJson.parseLlmJson(raw, today)
        )
    }

    @Test
    fun `parses minimal create task json with defaults`() {
        assertEquals(
            VoiceIntent.CreateTask("Позвонить маме", false, null, null),
            IntentJson.parseLlmJson("""{"intent":"create_task","text":"Позвонить маме"}""", today)
        )
    }

    @Test
    fun `parses json wrapped in markdown fence`() {
        val raw = "```json\n{\"intent\":\"create_task\",\"text\":\"Купить хлеб\"}\n```"
        assertEquals(
            VoiceIntent.CreateTask("Купить хлеб", false, null, null),
            IntentJson.parseLlmJson(raw, today)
        )
    }

    @Test
    fun `parses json surrounded by prose`() {
        val raw = "Вот ответ: {\"intent\":\"query_tasks\",\"filter\":\"today\"} — готово."
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.TODAY, null),
            IntentJson.parseLlmJson(raw, today)
        )
    }

    @Test
    fun `parses date filter with date`() {
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.DATE, LocalDate.of(2026, 2, 28)),
            IntentJson.parseLlmJson(
                """{"intent":"query_tasks","filter":"date","date":"2026-02-28"}""",
                today
            )
        )
    }

    @Test
    fun `parses open filter`() {
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.OVERDUE, null),
            IntentJson.parseLlmJson("""{"intent":"open_filter","filter":"overdue"}""", today)
        )
    }

    @Test
    fun `accepts non iso date because model may ignore the format`() {
        val intent = IntentJson.parseLlmJson(
            """{"intent":"create_task","text":"Позвонить","due":"завтра"}""",
            today
        ) as VoiceIntent.CreateTask
        assertEquals(LocalDate.of(2026, 11, 30), intent.dueDate)
    }

    @Test
    fun `braces inside text do not break extraction`() {
        val raw = """{"intent":"create_task","text":"Проверить {скобки} и \"кавычки\""}"""
        assertEquals(
            VoiceIntent.CreateTask("Проверить {скобки} и \"кавычки\"", false, null, null),
            IntentJson.parseLlmJson(raw, today)
        )
    }

    // --- ошибки и мусор ---------------------------------------------------

    @Test
    fun `invalid input never throws and returns null`() {
        assertNull(IntentJson.parseLlmJson("", today))
        assertNull(IntentJson.parseLlmJson("не json", today))
        assertNull(IntentJson.parseLlmJson("[1,2,3]", today))
        assertNull(IntentJson.parseLlmJson("{\"intent\":", today))
    }

    @Test
    fun `unknown intent becomes Unknown`() {
        assertTrue(
            IntentJson.parseLlmJson("""{"intent":"delete_task"}""", today)
                is VoiceIntent.Unknown
        )
        assertTrue(
            IntentJson.parseLlmJson("""{"text":"без интента"}""", today)
                is VoiceIntent.Unknown
        )
    }

    @Test
    fun `unknown filter becomes Unknown`() {
        assertTrue(
            IntentJson.parseLlmJson(
                """{"intent":"query_tasks","filter":"week"}""",
                today
            ) is VoiceIntent.Unknown
        )
    }

    @Test
    fun `date filter without valid date becomes Unknown`() {
        assertTrue(
            IntentJson.parseLlmJson(
                """{"intent":"query_tasks","filter":"date","date":"2026-02-32"}""",
                today
            ) is VoiceIntent.Unknown
        )
    }

    @Test
    fun `empty create text becomes Unknown`() {
        assertTrue(
            IntentJson.parseLlmJson("""{"intent":"create_task","text":"   "}""", today)
                is VoiceIntent.Unknown
        )
    }

    @Test
    fun `invalid time and due are dropped instead of crashing`() {
        val intent = IntentJson.parseLlmJson(
            """{"intent":"create_task","text":"Позвонить","time":"99:99","due":"2026-02-32"}""",
            today
        ) as VoiceIntent.CreateTask
        assertNull(intent.time)
        assertNull(intent.dueDate)
    }

    @Test
    fun `extract json object tolerates fences and trailing text`() {
        assertEquals(
            "{\"a\":1}",
            IntentJson.extractJsonObject("```json\n{\"a\":1}\n```")
        )
        assertEquals(
            "{\"a\":1}",
            IntentJson.extractJsonObject("Ответ: {\"a\":1} спасибо")
        )
        assertNull(IntentJson.extractJsonObject("no braces here"))
    }

    @Test
    fun `search intent keeps label and hashtag prefixes`() {
        assertEquals(
            VoiceIntent.SearchTasks("@ПСК"),
            IntentJson.parseLlmJson("""{"intent":"search_tasks","text":"@ПСК"}""", today)
        )
        assertEquals(
            VoiceIntent.SearchTasks("#февраль"),
            IntentJson.parseLlmJson("""{"intent":"search_tasks","text":"#февраль"}""", today)
        )
        assertEquals(
            VoiceIntent.SearchTasks("жалюзи"),
            IntentJson.parseLlmJson("""{"intent":"search_tasks","text":"жалюзи"}""", today)
        )
    }

    @Test
    fun `search intent normalizes label and hashtag words`() {
        assertEquals(
            VoiceIntent.SearchTasks("@ПСК"),
            IntentJson.parseLlmJson("""{"intent":"search_tasks","text":"метка ПСК"}""", today)
        )
        assertEquals(
            VoiceIntent.SearchTasks("#февраль"),
            IntentJson.parseLlmJson("""{"intent":"search_tasks","text":"хештег февраль"}""", today)
        )
    }

    @Test
    fun `empty search query becomes Unknown`() {
        assertTrue(
            IntentJson.parseLlmJson("""{"intent":"search_tasks","text":"   "}""", today)
                is VoiceIntent.Unknown
        )
    }

    @Test
    fun `reminder filler is removed from model task text`() {
        val intent = IntentJson.parseLlmJson(
            """{"intent":"create_task","text":"Не забыл сходить в больницу"}""",
            today
        ) as VoiceIntent.CreateTask
        assertEquals("Сходить в больницу", intent.text)

        val purpose = IntentJson.parseLlmJson(
            """{"intent":"create_task","text":"Чтобы я сходил в больницу"}""",
            today
        ) as VoiceIntent.CreateTask
        assertEquals("Сходить в больницу", purpose.text)
    }

    @Test
    fun `leading reminder verb is removed from model task text`() {
        val intent = IntentJson.parseLlmJson(
            """{"intent":"create_task","text":"Напомни купить хлеб"}""",
            today
        ) as VoiceIntent.CreateTask
        assertEquals("Купить хлеб", intent.text)
    }

    @Test
    fun `model cleanup keeps explicit time in text`() {
        val intent = IntentJson.parseLlmJson(
            """{"intent":"create_task","text":"Сходить на почту в 15:30","time":"15:30"}""",
            today
        ) as VoiceIntent.CreateTask
        assertEquals("Сходить на почту в 15:30", intent.text)
        assertEquals(LocalTime.of(15, 30), intent.time)
    }
}
