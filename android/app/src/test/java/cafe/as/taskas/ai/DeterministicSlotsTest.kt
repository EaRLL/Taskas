package cafe.`as`.taskas.ai

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class DeterministicSlotsTest {

    private val today = LocalDate.of(2026, 11, 29)
    private val now = LocalTime.of(10, 0)

    @Test
    fun `model friday is overridden by wednesday in raw phrase`() {
        val model = VoiceIntent.CreateTask(
            text = "Сходить к врачу",
            important = false,
            dueDate = LocalDate.of(2026, 12, 4),
            time = null,
            needsLlm = false
        )
        val actual = DeterministicSlots.apply(
            model,
            "Напомни мне в среду сходить к врачу",
            today,
            now
        )
        assertEquals(LocalDate.of(2026, 12, 2), actual.dueDate)
        assertEquals("Сходить к врачу", actual.text)
    }

    @Test
    fun `model friday is overridden by thursday in raw phrase`() {
        val model = VoiceIntent.CreateTask(
            text = "Позвонить Петрову",
            important = false,
            dueDate = LocalDate.of(2026, 12, 4),
            time = null,
            needsLlm = false
        )
        val actual = DeterministicSlots.apply(
            model,
            "Напомни в четверг о звонке Петрову",
            today,
            now
        )
        assertEquals(LocalDate.of(2026, 12, 3), actual.dueDate)
    }

    @Test
    fun `next week weekday is not confused with nearest friday`() {
        val model = VoiceIntent.CreateTask(
            text = "Сходить в больницу",
            important = false,
            dueDate = LocalDate.of(2026, 12, 4),
            time = null,
            needsLlm = false
        )
        val actual = DeterministicSlots.apply(
            model,
            "Напомни мне в следующую среду сходить в больницу",
            today,
            now
        )
        assertEquals(LocalDate.of(2026, 12, 9), actual.dueDate)
    }

    @Test
    fun `relative time wins and is rendered absolutely`() {
        val model = VoiceIntent.CreateTask(
            text = "Через 2 часа выключить духовку",
            important = false,
            dueDate = LocalDate.of(2026, 12, 4),
            time = null,
            needsLlm = false
        )
        val actual = DeterministicSlots.apply(
            model,
            "Напомни мне через 2 часа выключить духовку",
            today,
            now
        )
        assertEquals(today, actual.dueDate)
        assertEquals(LocalTime.of(12, 0), actual.time)
        assertEquals("Выключить духовку в 12:00", actual.text)
    }

    @Test
    fun `explicit clock time is preserved without duplicate suffix`() {
        val model = VoiceIntent.CreateTask(
            text = "Сходить на почту в 15:30",
            important = false,
            dueDate = LocalDate.of(2026, 12, 4),
            time = LocalTime.of(15, 30),
            needsLlm = false
        )
        val actual = DeterministicSlots.apply(
            model,
            "Завтра в 15:30 сходить на почту",
            today,
            now
        )
        assertEquals(LocalDate.of(2026, 11, 30), actual.dueDate)
        assertEquals(LocalTime.of(15, 30), actual.time)
        assertEquals("Сходить на почту в 15:30", actual.text)
    }
}
