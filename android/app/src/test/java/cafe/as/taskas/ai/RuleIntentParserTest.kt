package cafe.`as`.taskas.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/**
 * JVM-тесты правил разбора: без Android и без модели.
 * Дата зафиксирована, чтобы «завтра» и перенос года не зависели от дня запуска.
 */
class RuleIntentParserTest {

    private val today: LocalDate = LocalDate.of(2026, 11, 29) // воскресенье
    private val now: LocalTime = LocalTime.of(10, 0)

    private fun parse(text: String): VoiceIntent? = RuleIntentParser.parse(text, today, now)

    // --- обязательные примеры из задачи -----------------------------------

    @Test
    fun `manuscript phrase becomes clean create intent`() {
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Проверить текст моей рукописи",
                important = false,
                dueDate = null,
                time = null
            ),
            parse("Создай задачу о том, что мне необходимо проверить текст моей рукописи")
        )
    }

    @Test
    fun `reminder keeps time in text and fills every slot`() {
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Сходить на почту в 15:30",
                important = true,
                dueDate = LocalDate.of(2026, 11, 30),
                time = LocalTime.of(15, 30)
            ),
            parse("Напомни мне завтра о том, что необходимо сходить на почту в 15:30 это важно")
        )
    }

    @Test
    fun `question about concrete date becomes query`() {
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.DATE, LocalDate.of(2026, 2, 28)),
            parse("У меня есть задачи на 28 февраля 2026 года?")
        )
    }

    @Test
    fun `overdue phrase opens overdue filter`() {
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.OVERDUE, null),
            parse("Покажи просроченные задачи")
        )
    }

    @Test
    fun `today question becomes query`() {
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.TODAY, null),
            parse("Какие задачи на сегодня?")
        )
    }

    @Test
    fun `create command without text returns null`() {
        assertNull(parse("Создай задачу"))
        assertNull(parse("Добавь задачу, пожалуйста"))
    }

    // --- даты -------------------------------------------------------------

    @Test
    fun `date without year rolls to next year when already passed`() {
        val intent = parse("Создай задачу 28 февраля проверить отчёт") as VoiceIntent.CreateTask
        assertEquals(LocalDate.of(2027, 2, 28), intent.dueDate)
        assertEquals("Проверить отчёт", intent.text)
    }

    @Test
    fun `date without year stays in current year when still ahead`() {
        val intent = parse("Создай задачу 30 декабря купить подарки") as VoiceIntent.CreateTask
        assertEquals(LocalDate.of(2026, 12, 30), intent.dueDate)
    }

    @Test
    fun `date equal to today is not rolled`() {
        val intent = parse("Напомни 29 ноября про отчёт") as VoiceIntent.CreateTask
        assertEquals(today, intent.dueDate)
    }

    @Test
    fun `explicit past year is respected`() {
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.DATE, LocalDate.of(2020, 2, 28)),
            parse("Покажи задачи на 28.02.2020")
        )
    }

    @Test
    fun `numeric date without year rolls forward`() {
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.DATE, LocalDate.of(2027, 2, 28)),
            parse("Покажи задачи на 28.02")
        )
    }

    @Test
    fun `after tomorrow becomes date filter`() {
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.DATE, today.plusDays(2)),
            parse("Покажи задачи на послезавтра")
        )
    }

    @Test
    fun `through N days and through a week are computed`() {
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.DATE, today.plusDays(3)),
            parse("Какие задачи через 3 дня?")
        )
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.DATE, today.plusDays(7)),
            parse("Какие задачи через неделю?")
        )
    }

    @Test
    fun `tomorrow question maps to tomorrow filter without date`() {
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.TOMORROW, null),
            parse("Есть ли задачи на завтра?")
        )
    }

    // --- время ------------------------------------------------------------

    @Test
    fun `clock time is parsed and kept inside task text`() {
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Позвонить маме в 15:30",
                important = false,
                dueDate = null,
                time = LocalTime.of(15, 30)
            ),
            parse("Создай задачу позвонить маме в 15:30")
        )
    }

    @Test
    fun `hour form is parsed as whole hours`() {
        val intent = parse("Создай задачу позвонить маме в 9 часов") as VoiceIntent.CreateTask
        assertEquals(LocalTime.of(9, 0), intent.time)
        assertNull(intent.dueDate)
        assertTrue(intent.text.endsWith("в 9 часов"))
    }

    @Test
    fun `relative time uses now and rolls the day`() {
        val intent = parse("Создай задачу позвонить через 2 часа") as VoiceIntent.CreateTask
        assertEquals(LocalTime.of(12, 0), intent.time)
        assertEquals(today, intent.dueDate)
    }

    // --- важность и текст -------------------------------------------------

    @Test
    fun `importance marker is detected and stripped`() {
        assertEquals(
            VoiceIntent.CreateTask("Купить хлеб", true, null, null),
            parse("Добавь задачу купить хлеб срочно")
        )
        assertEquals(
            VoiceIntent.CreateTask("Позвонить маме", true, null, null),
            parse("Создай задачу позвонить маме это очень важно")
        )
    }

    @Test
    fun `complimentary words do not leak into task text`() {
        assertEquals(
            VoiceIntent.CreateTask("Проверить отчёт", false, null, null),
            parse("Добавь, пожалуйста, задачу проверить отчёт")
        )
    }

    @Test
    fun `task text is trimmed and capitalized`() {
        val intent = parse("Создай задачу проверить отчёт!!!") as VoiceIntent.CreateTask
        assertEquals("Проверить отчёт", intent.text)
    }

    @Test
    fun `date phrase is removed from task text`() {
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Купить подарок",
                important = false,
                dueDate = LocalDate.of(2026, 2, 28),
                time = null
            ),
            parse("Создай задачу на 28 февраля 2026 года купить подарок")
        )
    }

    // --- интенты ----------------------------------------------------------

    @Test
    fun `open verbs open filters and question words query them`() {
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.TOMORROW, null),
            parse("Открой задачи на завтра")
        )
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.TOMORROW, null),
            parse("Сколько задач на завтра?")
        )
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.TODAY, null),
            parse("Перейди к задачам на сегодня")
        )
    }

    @Test
    fun `task query without date defaults to today`() {
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.TODAY, null),
            parse("Покажи мои задачи")
        )
        assertEquals(
            VoiceIntent.QueryTasks(VoiceFilter.TODAY, null),
            parse("Какие у меня задачи?")
        )
    }

    @Test
    fun `non task speech returns null for llm fallback`() {
        assertNull(parse("Привет, как дела"))
        assertNull(parse("Расскажи анекдот"))
        assertNull(parse("   "))
        assertNull(parse(""))
    }

    // --- английский -------------------------------------------------------

    @Test
    fun `basic english create command is understood`() {
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Call mom",
                important = true,
                dueDate = LocalDate.of(2026, 11, 30),
                time = null,
                needsLlm = true
            ),
            parse("Add task call mom tomorrow important")
        )
    }

    // --- поиск ------------------------------------------------------------

    @Test
    fun `search by label hashtag and free text`() {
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
            VoiceIntent.SearchTasks("жалюзи"),
            parse("поищи по задачам жалюзи")
        )
        assertEquals(
            VoiceIntent.SearchTasks("curtains"),
            parse("find curtains")
        )
    }

    @Test
    fun `date lookup is not treated as text search`() {
        assertNull(parse("найди задачи на завтра"))
        assertNull(parse("поиск задач на завтра"))
    }

    @Test
    fun `complex search wording is left for the model`() {
        assertNull(parse("Мне нужно найти всё, где упоминаются жалюзи"))
        assertNull(parse("найди то что связано с жалюзи"))
    }

    // --- расшифровки TTS/STT ----------------------------------------------

    @Test
    fun `speech recognition transcripts are understood`() {
        assertEquals(
            VoiceIntent.SearchTasks("@ПСК"),
            parse("Поищи по задачам все пометки ПСК.")
        )
        assertEquals(
            VoiceIntent.SearchTasks("#февраль"),
            parse("Поиск по хэштегу «февраль».")
        )
        assertEquals(
            VoiceIntent.SearchTasks("жалюзи"),
            parse("Найди в поиске «Все, что касается жалюзи».")
        )
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.OVERDUE, null),
            parse("Покажи просрочные задачи.")
        )
        assertEquals(
            VoiceIntent.OpenFilter(VoiceFilter.TOMORROW, null),
            parse("Открой задачи на завтра.")
        )
    }

    @Test
    fun `spoken time with dot is parsed`() {
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Сходить на почту в 15:30",
                important = true,
                dueDate = LocalDate.of(2026, 11, 30),
                time = LocalTime.of(15, 30)
            ),
            parse("Напомни мне завтра сходить на почту в 15.30. Это важно.")
        )
    }

    @Test
    fun `purpose clauses and weekdays become a clean infinitive task`() {
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Сходить в хозяйственный магазин",
                important = false,
                dueDate = LocalDate.of(2026, 12, 4),
                time = null,
                needsLlm = false
            ),
            parse("Поставь задачу на эту пятницу, что бы я сходил в хозяйственный магазин")
        )
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Сходить в парикмахерскую",
                important = false,
                dueDate = LocalDate.of(2026, 12, 2),
                time = null,
                needsLlm = false
            ),
            parse("Напомни в среду, что бы я сходил в парикмахерскую")
        )
        assertEquals(
            VoiceIntent.CreateTask(
                text = "Сходить в магазин",
                important = false,
                dueDate = LocalDate.of(2026, 11, 30),
                time = null,
                needsLlm = false
            ),
            parse("Добавь задачу на завтра ,что бы я сходил в магазин")
        )
    }

    @Test
    fun `nominalized action keeps a draft and asks the model`() {
        val parsed = parse("Напомни в четверг о звонке Петрову")
        assertTrue(parsed is VoiceIntent.CreateTask)
        parsed as VoiceIntent.CreateTask
        assertEquals("О звонке Петрову", parsed.text)
        assertEquals(LocalDate.of(2026, 12, 3), parsed.dueDate)
        assertTrue("такую формулировку должна нормализовать модель", parsed.needsLlm)
    }

    @Test
    fun `date before the command is understood and kept`() {
        val parsed = parse("Завтра напомни мне об изменении проекта")
        assertTrue(parsed is VoiceIntent.CreateTask)
        parsed as VoiceIntent.CreateTask
        assertEquals("Об изменении проекта", parsed.text)
        assertEquals(LocalDate.of(2026, 11, 30), parsed.dueDate)
        assertTrue("«об изменении» должна переписать модель", parsed.needsLlm)

        val simple = parse("Завтра добавь задачу купить хлеб")
        assertTrue(simple is VoiceIntent.CreateTask)
        simple as VoiceIntent.CreateTask
        assertEquals("Купить хлеб", simple.text)
        assertEquals(LocalDate.of(2026, 11, 30), simple.dueDate)
        assertTrue(!simple.needsLlm)
    }
}
