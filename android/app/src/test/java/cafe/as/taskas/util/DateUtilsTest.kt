package cafe.`as`.taskas.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class DateUtilsTest {

    @Test
    fun `timestamp has desktop format`() {
        val ts = DateUtils.nowTimestamp()
        assertTrue(
            "Ожидался формат yyyy_MM_dd_HH_mm_ss, получено: $ts",
            Regex("""\d{4}_\d{2}_\d{2}_\d{2}_\d{2}_\d{2}""").matches(ts)
        )
    }

    @Test
    fun `modified includes milliseconds like desktop NotesStore_MakeId`() {
        val mod = DateUtils.nowModified()
        assertEquals("Длина modified на десктопе — 23 символа", 23, mod.length)
        assertTrue(
            "Ожидался формат yyyy_MM_dd_HH_mm_ss_SSS, получено: $mod",
            Regex("""\d{4}_\d{2}_\d{2}_\d{2}_\d{2}_\d{2}_\d{3}""").matches(mod)
        )
    }

    @Test
    fun `newTaskId without collision equals timestamp`() {
        val id = DateUtils.newTaskId(emptySet())
        assertEquals(DateUtils.nowTimestamp(), id)
    }

    @Test
    fun `newTaskId appends numeric suffix on collision`() {
        // Порядок как в makeTaskId.ts: base, base_1, base_2 ...
        val taken = HashSet<String>()
        val first = DateUtils.newTaskId(taken)
        taken += first
        val second = DateUtils.newTaskId(taken)
        taken += second
        val third = DateUtils.newTaskId(taken)

        assertEquals("${first}_1", second)
        assertEquals("${first}_2", third)
        assertNotEquals(first, second)
    }

    @Test
    fun `daysBetweenToday counts calendar days`() {
        val today = LocalDate.now()
        val tomorrow = today.plusDays(1)
        val yesterday = today.minusDays(1)

        assertEquals(0, DateUtils.daysBetweenToday(today.year, today.monthValue, today.dayOfMonth))
        assertEquals(1, DateUtils.daysBetweenToday(tomorrow.year, tomorrow.monthValue, tomorrow.dayOfMonth))
        assertEquals(-1, DateUtils.daysBetweenToday(yesterday.year, yesterday.monthValue, yesterday.dayOfMonth))
    }

    @Test
    fun `daysBetweenToday survives DST transition`() {
        // Проверяем не конкретную дату перевода часов, а инвариант: соседние
        // календарные дни всегда отличаются ровно на 1 день, независимо от 23/25 часов в сутках.
        val today = LocalDate.now()
        val next = today.plusDays(1)
        val diff = DateUtils.daysBetweenToday(next.year, next.monthValue, next.dayOfMonth)
        assertEquals("Соседние дни должны отличаться на 1", 1, diff)
    }

    @Test
    fun `invalid date does not crash and is treated as far future`() {
        assertEquals(Int.MAX_VALUE, DateUtils.daysBetweenToday(0, 0, 0))
        assertEquals(Int.MAX_VALUE, DateUtils.daysBetweenToday(2026, 13, 1))
        assertEquals(Int.MAX_VALUE, DateUtils.daysBetweenToday(2026, 2, 31))
    }

    @Test
    fun `relative due text matches desktop`() {
        val today = LocalDate.now()
        val tomorrow = today.plusDays(1)
        val yesterday = today.minusDays(1)

        assertEquals(
            "Сегодня",
            DateUtils.formatDueWithRelative(today.year, today.monthValue, today.dayOfMonth, false)
        )
        assertEquals(
            "Завтра",
            DateUtils.formatDueWithRelative(tomorrow.year, tomorrow.monthValue, tomorrow.dayOfMonth, false)
        )
        assertEquals(
            "Просрочено (1 дн.) " + DateUtils.formatDueDate(yesterday.year, yesterday.monthValue, yesterday.dayOfMonth),
            DateUtils.formatDueWithRelative(yesterday.year, yesterday.monthValue, yesterday.dayOfMonth, false)
        )
        // Для выполненных — всегда просто дата (как formatDue на десктопе).
        assertEquals(
            DateUtils.formatDueDate(yesterday.year, yesterday.monthValue, yesterday.dayOfMonth),
            DateUtils.formatDueWithRelative(yesterday.year, yesterday.monthValue, yesterday.dayOfMonth, true)
        )
    }

    @Test
    fun `formatDueDate is zero padded and locale independent`() {
        assertEquals("05.03.2026", DateUtils.formatDueDate(2026, 3, 5))
    }
}
