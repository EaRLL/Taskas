package cafe.`as`.taskas.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class CommandTemplateLearnerTest {

    private val today = LocalDate.of(2026, 11, 29)
    private val now = LocalTime.of(10, 0)

    @Test
    fun `unknown reminder shell is learned with action slot`() {
        val template = CommandTemplateLearner.learn(
            "Не забудь напомнить мне купить хлеб",
            VoiceIntent.CreateTask("Купить хлеб", false, null, null)
        )
        assertNotNull(template)
        assertEquals("Не забудь напомнить мне {action}", template!!.pattern)

        val next = "Не забудь напомнить мне позвонить маме"
        val match = CommandTemplateMatcher.match(next, listOf(template))
        assertNotNull(match)
        val parsed = CommandBankParser.parse(next, listOf(template), today, now)
        assertEquals(
            VoiceIntent.CreateTask("Позвонить маме", false, null, null),
            parsed
        )
    }

    @Test
    fun `date inside learned prefix is masked`() {
        val template = CommandTemplateLearner.learn(
            "Напомни в четверг купить хлеб",
            VoiceIntent.CreateTask(
                "Купить хлеб", false, LocalDate.of(2026, 12, 3), null
            )
        )
        assertNotNull(template)
        assertEquals("Напомни {date} {action}", template!!.pattern)

        val next = "Напомни в среду сходить в больницу"
        val parsed = CommandBankParser.parse(next, listOf(template), today, now)
        assertEquals(
            VoiceIntent.CreateTask(
                "Сходить в больницу", false, LocalDate.of(2026, 12, 2), null
            ),
            parsed
        )
    }

    @Test
    fun `hashtag search shell is learned without the concrete tag`() {
        val template = CommandTemplateLearner.learn(
            "Найди мне все задачи с хештегом РП3",
            VoiceIntent.SearchTasks("#РП3")
        )
        assertNotNull(template)
        assertEquals("Найди мне все задачи с хештегом {hashtag}", template!!.pattern)
        assertEquals("hashtag", template.actionMode)

        val next = "Найди мне все задачи с хештегом РП4"
        assertTrue(CommandTemplateMatcher.match(next, listOf(template)) != null)
        assertEquals(
            VoiceIntent.SearchTasks("#РП4"),
            CommandBankParser.parse(next, listOf(template), today, now)
        )
    }

    @Test
    fun `learned template matches cyrillic in different case`() {
        val template = CommandTemplateLearner.learn(
            "Не забудь напомнить мне купить хлеб",
            VoiceIntent.CreateTask("Купить хлеб", false, null, null)
        )
        assertNotNull(template)
        val next = "не забудь напомнить мне позвонить маме"
        assertNotNull(CommandTemplateMatcher.match(next, listOf(template!!)))
    }

    @Test
    fun `command verb in model text does not become the shell separator`() {
        val template = CommandTemplateLearner.learn(
            "Будь добр, напомни мне купить хлеб",
            VoiceIntent.CreateTask("Напомни купить хлеб", false, null, null)
        )
        assertNotNull(template)
        assertEquals("Будь добр напомни мне {action}", template!!.pattern)
    }

    @Test
    fun `comma in learned shell is normalized`() {
        val template = CommandTemplateLearner.learn(
            "Сделай одолжение, напомни мне купить хлеб",
            VoiceIntent.CreateTask("Купить хлеб", false, null, null)
        )
        assertNotNull(template)
        val next = "Сделай одолжение, напомни мне позвонить маме"
        assertNotNull(CommandTemplateMatcher.match(next, listOf(template!!)))
        assertEquals(
            VoiceIntent.CreateTask("Позвонить маме", false, null, null),
            CommandBankParser.parse(next, listOf(template), today, now)
        )
    }

    @Test
    fun `date-only reminder shell is still learned`() {
        assertEquals(
            "Напомни {date}",
            CommandSlotPatterns.maskTemporal("Напомни в четверг")
        )
        val template = CommandTemplateLearner.learn(
            "Напомни в четверг",
            VoiceIntent.CreateTask("", false, LocalDate.of(2026, 12, 3), null)
        )
        assertNotNull(template)
        assertEquals("Напомни {date} {action}", template!!.pattern)

        val next = "Напомни в четверг купить хлеб"
        assertNotNull(CommandTemplateMatcher.match(next, listOf(template)))
    }

    @Test
    fun `filler purpose is kept as a learned shell but date is a slot`() {
        val template = CommandTemplateLearner.learn(
            "Сделай напоминание на четверг что мне необходимо купить елку",
            VoiceIntent.CreateTask(
                "Купить елку", false, LocalDate.of(2026, 12, 3), null
            )
        )
        assertNotNull(template)
        assertTrue(template!!.pattern.contains("{date}"))
        assertTrue(template.pattern.endsWith("{action}"))
        assertTrue(!template.pattern.contains("четверг", ignoreCase = true))
        assertNotNull(
            CommandTemplateMatcher.match(
                "Сделай напоминание на пятницу что мне необходимо купить ёлку",
                listOf(template)
            )
        )
    }

    @Test
    fun `whole phrase is never stored`() {
        val template = CommandTemplateLearner.learn(
            "Напомни мне купить хлеб",
            VoiceIntent.CreateTask("Купить хлеб", false, null, null)
        )
        assertNotNull(template)
        assertTrue(template!!.pattern.endsWith("{action}"))
        assertTrue(!template.pattern.contains("купить хлеб", ignoreCase = true))
    }
}
