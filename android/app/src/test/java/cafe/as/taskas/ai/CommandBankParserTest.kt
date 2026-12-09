package cafe.`as`.taskas.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class CommandBankParserTest {

    private val today: LocalDate = LocalDate.of(2026, 11, 29)
    private val now: LocalTime = LocalTime.of(10, 0)
    private val templates = CommandTemplates.builtIn

    private fun parse(text: String): VoiceIntent? =
        CommandBankParser.parse(text, templates, today, now)

    @Test
    fun `documented create examples are covered by templates`() {
        assertEquals(
            VoiceIntent.CreateTask("Купить хлеб", false, null, null),
            parse("Создай задачу купить хлеб")
        )
        assertEquals(
            VoiceIntent.CreateTask(
                "Сходить на почту в 15:30", true,
                LocalDate.of(2026, 11, 30), LocalTime.of(15, 30)
            ),
            parse("Напомни мне завтра в 15:30 сходить на почту, это важно")
        )
        assertEquals(
            VoiceIntent.CreateTask(
                "Сходить в хозяйственный магазин", false,
                LocalDate.of(2026, 12, 4), null
            ),
            parse("Поставь задачу на эту пятницу, что бы я сходил в хозяйственный магазин")
        )
        assertEquals(
            VoiceIntent.CreateTask(
                "Сходить в парикмахерскую", false,
                LocalDate.of(2026, 12, 2), null
            ),
            parse("Напомни в среду, что бы я сходил в парикмахерскую")
        )
    }

    @Test
    fun `relative time becomes absolute time in the task text`() {
        assertEquals(
            VoiceIntent.CreateTask(
                "Выключить духовку в 12:00", false,
                LocalDate.of(2026, 11, 29), LocalTime.of(12, 0)
            ),
            parse("Напомни мне через 2 часа выключить духовку")
        )
        assertEquals(
            VoiceIntent.CreateTask(
                "Продлить подписку", false,
                LocalDate.of(2026, 12, 2), null
            ),
            parse("Напомни мне через 3 дня что бы я продлил подписку")
        )
    }

    @Test
    fun `date before command and nominal action are normalized`() {
        assertEquals(
            VoiceIntent.CreateTask(
                "Изменить проект", false,
                LocalDate.of(2026, 11, 30), null
            ),
            parse("Завтра напомни мне об изменении проекта")
        )
    }

    @Test
    fun `documented search examples are covered`() {
        assertEquals(
            VoiceIntent.SearchTasks("@ПСК"),
            parse("Поищи по задачам все по метке ПСК")
        )
        assertEquals(
            VoiceIntent.SearchTasks("#февраль"),
            parse("Поиск по хештегу февраль")
        )
        assertEquals(
            VoiceIntent.SearchTasks("жалюзи"),
            parse("Найди в поиске все что касается жалюзи")
        )
        assertEquals(
            VoiceIntent.SearchTasks("@ПСК"),
            parse("Поищи по задачам все пометки ПСК")
        )
    }

    @Test
    fun `documented filters and questions are covered`() {
        assertEquals(VoiceIntent.OpenFilter(VoiceFilter.OVERDUE, null), parse("Покажи просроченные задачи"))
        assertEquals(VoiceIntent.OpenFilter(VoiceFilter.TODAY, null), parse("Покажи задачи на сегодня"))
        assertEquals(VoiceIntent.OpenFilter(VoiceFilter.TOMORROW, null), parse("Открой задачи на завтра"))
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.DATE, LocalDate.of(2026, 2, 28)),
            parse("Покажи задачи на 28 февраля 2026")
        )
        assertEquals(VoiceIntent.OpenFilter(VoiceFilter.TODAY, null), parse("Покажи задачи"))
        assertEquals(VoiceIntent.QueryTasks(VoiceFilter.TODAY, null), parse("Сколько у меня задач?"))
        assertEquals(VoiceIntent.QueryTasks(VoiceFilter.TOMORROW, null), parse("Что у меня на завтра?"))
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.DATE, LocalDate.of(2026, 2, 28)),
            parse("У меня есть задачи на 28 февраля 2026?")
        )
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.DATE, LocalDate.of(2026, 12, 1)),
            parse("Открой календарь на послезавтра")
        )
    }

    @Test
    fun `date after command chooses the specific template`() {
        val match = CommandTemplateMatcher.match(
            "Добавь на завтра задачу купить хлеб",
            templates
        )
        assertEquals("create_date_after", match?.template?.code)
    }

    @Test
    fun `uncovered or ambiguous phrases are left for the model`() {
        assertNull(parse("Найди задачи на завтра"))
        assertNull(parse("Привет, как дела"))
        assertNull(parse("Мне нужно найти всё, где упоминаются жалюзи"))
    }

    @Test
    fun `additional analysed formulations are covered`() {
        assertEquals(
            VoiceIntent.CreateTask(
                "Купить хлеб", false,
                LocalDate.of(2026, 11, 30), null
            ),
            parse("Добавь на завтра задачу купить хлеб")
        )
        assertEquals(
            VoiceIntent.CreateTask(
                "Выключить духовку в 12:00", false,
                LocalDate.of(2026, 11, 29), LocalTime.of(12, 0)
            ),
            parse("Через 2 часа напомни выключить духовку")
        )
        assertEquals(
            VoiceIntent.CreateTask(
                "Сходить на почту в 15:30", false,
                null, LocalTime.of(15, 30)
            ),
            parse("В 15:30 напомни мне сходить на почту")
        )
        assertEquals(
            VoiceIntent.SearchTasks("жалюзи"),
            parse("Поищи в задачах жалюзи")
        )
        assertEquals(
            VoiceIntent.SearchTasks("жалюзи"),
            parse("Поиск по тексту жалюзи")
        )
        assertEquals(
            VoiceIntent.SearchTasks("жалюзи"),
            parse("Найди все про жалюзи")
        )
        assertEquals(
            VoiceIntent.SearchTasks("curtains"),
            parse("Find curtains")
        )
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.TOMORROW, null),
            parse("Мои задачи на завтра")
        )
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.OVERDUE, null),
            parse("Покажи, что просрочено")
        )
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.TOMORROW, null),
            parse("Что запланировано на завтра?")
        )
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.TOMORROW, null),
            parse("Какие дела на завтра?")
        )
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.TOMORROW, null),
            parse("У меня на завтра")
        )
    }

    @Test
    fun `next friday reminder with filler becomes clean task`() {
        val parsed = parse("Напомни мне в следующую пятницу о том, что ыб я сходил в больницу")
        assertTrue(parsed is VoiceIntent.CreateTask)
        parsed as VoiceIntent.CreateTask
        assertEquals("Сходить в больницу", parsed.text)
        assertEquals(LocalDate.of(2026, 12, 11), parsed.dueDate)
    }

    @Test
    fun `hashtag lookup with filler is a search, not a task`() {
        assertEquals(
            VoiceIntent.SearchTasks("#РП2"),
            parse("Найди мне все задачи с хештегом РП2")
        )
    }

    @Test
    fun `reminder shells are covered by the bank`() {
        assertEquals(
            VoiceIntent.CreateTask("Купить хлеб", false, null, null),
            parse("Напомни мне купить хлеб")
        )
        assertEquals(
            VoiceIntent.CreateTask("Купить хлеб", false, null, null),
            parse("Не забудь напомнить мне купить хлеб")
        )
        assertEquals(
            VoiceIntent.CreateTask(
                "Купить хлеб", false, LocalDate.of(2026, 12, 3), null
            ),
            parse("Напомни в четверг купить хлеб")
        )
    }

    @Test
    fun `all documented voice commands are covered`() {
        val examples = listOf(
            "Создай задачу купить хлеб",
            "Добавь задачу позвонить в банк",
            "Напомни мне позвонить маме",
            "Запиши задачу оплатить интернет",
            "Создай задачу на завтра позвонить в банк",
            "Добавь задачу на сегодня проверить отчёт",
            "Создай задачу на послезавтра сдать документы",
            "Поставь задачу через 3 дня продлить подписку",
            "Создай задачу через неделю оплатить хостинг",
            "Создай задачу на 28 февраля 2026 года проверить рукопись",
            "Добавь задачу на 28 февраля проверить отчёт",
            "Создай задачу на 28.02.2026 в 9:00 встретиться с юристом",
            "Напомни мне завтра в 15:30 сходить на почту",
            "Напомни мне завтра в 15:30 сходить на почту, это важно",
            "Добавь задачу проверить договор, это срочно",
            "Создай важную задачу на сегодня проверить отчёт",
            "Напомни мне через 2 часа выключить духовку",
            "Add task buy milk",
            "Remind me to call the bank",
            "Поищи по задачам все по метке ПСК",
            "Поиск по хештегу февраль",
            "Найди в поиске все что касается жалюзи",
            "Поищи по задачам жалюзи",
            "Find curtains",
            "Поиск по метке ПСК",
            "Найди по хештегу февраль",
            "Поищи в задачах жалюзи",
            "Поиск по тексту жалюзи",
            "Найди все про жалюзи",
            "Покажи просроченные задачи",
            "Покажи задачи на сегодня",
            "Открой задачи на завтра",
            "Покажи задачи на 28 февраля 2026",
            "Покажи задачи на 28.02.2026",
            "Что у меня на завтра?",
            "Какие задачи на сегодня?",
            "Есть ли задачи на 28 февраля 2026?",
            "Сколько у меня задач?",
            "Что у меня на послезавтра?",
            "У меня есть задачи на 28 февраля 2026?",
            "Есть ли у меня задачи?",
            "Сколько задач на сегодня?",
            "Покажи на 28 февраля",
            "Открой календарь на послезавтра",
            "Покажи, что просрочено",
            "Мои задачи на завтра",
            "Что запланировано на завтра?",
            "Какие дела на завтра?",
            "У меня на завтра",
            "Напомни в пятницу, что бы я сходил в парикмахерскую",
            "Напомни в четверг о звонке Петрову",
            "Через 2 часа напомни выключить духовку",
            "В 15:30 напомни мне сходить на почту",
            "Мне напомни завтра купить хлеб",
            "Добавь на завтра задачу купить хлеб"
        )
        val missing = examples.filter { parse(it) == null }
        assertTrue("не покрыты шаблонами: $missing", missing.isEmpty())
    }

    @Test
    fun `every documented example gets a confident template match`() {
        val examples = listOf(
            "Создай задачу купить хлеб",
            "Добавь задачу на завтра проверить отчёт",
            "Напомни мне завтра в 15:30 сходить на почту, это важно",
            "Поставь задачу через 3 дня продлить подписку",
            "Создай задачу на 28 февраля 2026 года проверить рукопись",
            "Поищи по задачам все по метке ПСК",
            "Поиск по хештегу февраль",
            "Найди в поиске все что касается жалюзи",
            "Покажи просроченные задачи",
            "Покажи задачи на сегодня",
            "Открой задачи на завтра",
            "Покажи задачи на 28 февраля 2026",
            "Что у меня на завтра?",
            "Сколько задач на сегодня?",
            "У меня есть задачи на 28 февраля 2026?"
        )
        for (example in examples) {
            val match = CommandTemplateMatcher.match(example, templates)
            assertNotNull("нет шаблона для: $example", match)
            assertTrue(
                "низкая уверенность для «$example»: ${match!!.score}",
                match.score >= CommandTemplateMatcher.APPLY_THRESHOLD
            )
        }
        val positiveScores = examples.mapNotNull {
            CommandTemplateMatcher.match(it, templates)?.score
        }
        assertTrue(
            "минимальный score на корпусе должен быть выше порога: $positiveScores",
            positiveScores.minOrNull()!! >= 0.85
        )
    }
}
