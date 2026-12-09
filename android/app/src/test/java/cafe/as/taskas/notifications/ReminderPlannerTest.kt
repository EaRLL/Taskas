package cafe.`as`.taskas.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * JVM-тесты чистой логики напоминаний.
 *
 * Слоты проверяются в зоне `Europe/Moscow` (фиксированный UTC+3, без перевода
 * часов) — чтобы ожидаемые epoch-миллисекунды были детерминированными.
 * Переходы на летнее/зимнее время проверяются отдельно на `Europe/Berlin`:
 * там важен не точный epoch, а отсутствие падения и попадание в будущее.
 */
class ReminderPlannerTest {

    private val fixedZone: ZoneId = ZoneId.of("Europe/Moscow")

    private fun millisAt(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        zone: ZoneId = fixedZone
    ): Long = ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone)
        .toInstant()
        .toEpochMilli()

    // --- triggersForDay ---

    @Test
    fun `allowed intervals are 1 3 6 12 hours`() {
        assertEquals(listOf(1, 3, 6, 12), ReminderPlanner.ALLOWED_INTERVALS_HOURS)
    }

    @Test
    fun `always mode 3h gives 8 slots from midnight`() {
        // 00:00, 03:00, ... 21:00; полночь следующих суток (1440) не входит,
        // поэтому слотов ровно 8, а не 9.
        val expected = listOf(0, 180, 360, 540, 720, 900, 1080, 1260)
        val triggers = ReminderPlanner.triggersForDay(
            always = true,
            intervalHours = 3,
            startMinutes = 480,
            endMinutes = 1080
        )
        assertEquals(expected, triggers)
        assertEquals(8, triggers.size)
    }

    @Test
    fun `always mode ignores start and end window`() {
        assertEquals(
            ReminderPlanner.triggersForDay(true, 3, 0, 1439),
            ReminderPlanner.triggersForDay(true, 3, 600, 700)
        )
        assertEquals(
            ReminderPlanner.triggersForDay(true, 6, -100, 5000),
            ReminderPlanner.triggersForDay(true, 6, 480, 1080)
        )
    }

    @Test
    fun `always mode 1h gives 24 hourly slots`() {
        val triggers = ReminderPlanner.triggersForDay(true, 1, 0, 1439)
        assertEquals(24, triggers.size)
        assertEquals(0, triggers.first())
        assertEquals(1380, triggers.last()) // 23:00
    }

    @Test
    fun `always mode 12h gives midnight and noon`() {
        assertEquals(listOf(0, 720), ReminderPlanner.triggersForDay(true, 12, 480, 1080))
    }

    @Test
    fun `window 08-18 every 6h is 480 840 1080`() {
        assertEquals(
            listOf(480, 840, 1080),
            ReminderPlanner.triggersForDay(false, 6, 480, 1080)
        )
    }

    @Test
    fun `window 08-18 every 3h is 480 660 840 1020 1080`() {
        assertEquals(
            listOf(480, 660, 840, 1020, 1080),
            ReminderPlanner.triggersForDay(false, 3, 480, 1080)
        )
    }

    @Test
    fun `window 08-18 every 12h is 480 1080`() {
        assertEquals(
            listOf(480, 1080),
            ReminderPlanner.triggersForDay(false, 12, 480, 1080)
        )
    }

    @Test
    fun `window 08-18 every 1h has every hour and exact end`() {
        val triggers = ReminderPlanner.triggersForDay(false, 1, 480, 1080)
        assertEquals(11, triggers.size)
        assertEquals(480, triggers.first())
        assertEquals(1080, triggers.last())
    }

    @Test
    fun `end not on the interval grid is included anyway`() {
        // 14:00 не попадает на сетку 08:00 + 3 ч, но конец окна нужен всегда.
        assertEquals(
            listOf(480, 660, 840, 1000),
            ReminderPlanner.triggersForDay(false, 3, 480, 1000)
        )
    }

    @Test
    fun `end less than or equal to start falls back to single start slot`() {
        assertEquals(listOf(600), ReminderPlanner.triggersForDay(false, 3, 600, 600))
        assertEquals(listOf(600), ReminderPlanner.triggersForDay(false, 3, 600, 300))
    }

    @Test
    fun `invalid interval falls back to 3 hours`() {
        val expected = ReminderPlanner.triggersForDay(false, 3, 480, 1080)
        for (bad in listOf(0, -1, 2, 4, 5, 7, 24, 1000)) {
            assertEquals(
                "Интервал $bad должен трактоваться как 3 ч",
                expected,
                ReminderPlanner.triggersForDay(false, bad, 480, 1080)
            )
        }
    }

    @Test
    fun `out of range window minutes are clamped into the day`() {
        val triggers = ReminderPlanner.triggersForDay(false, 12, -100, 5000)
        assertTrue("Все слоты внутри суток: $triggers", triggers.all { it in 0..1439 })
        assertEquals(0, triggers.first())
        assertEquals(1439, triggers.last())
        assertEquals(listOf(0, 720, 1439), triggers)
    }

    @Test
    fun `triggers are always sorted and distinct`() {
        val intervals = ReminderPlanner.ALLOWED_INTERVALS_HOURS + listOf(0, 5, -1, 25)
        val windows = listOf(
            0 to 1439,
            480 to 1080,
            600 to 300,
            -5 to 2000,
            1000 to 1000,
            0 to 0
        )
        for (always in listOf(true, false)) {
            for (interval in intervals) {
                for ((start, end) in windows) {
                    val triggers = ReminderPlanner.triggersForDay(always, interval, start, end)
                    val ctx = "always=$always interval=$interval window=$start..$end -> $triggers"
                    assertTrue("Дубликаты: $ctx", triggers.size == triggers.distinct().size)
                    assertEquals("Не отсортированы: $ctx", triggers.sorted(), triggers)
                    assertTrue("Слот вне суток: $ctx", triggers.all { it in 0..1439 })
                }
            }
        }
    }

    // --- nextTriggerMillis ---

    @Test
    fun `nextTriggerMillis returns null when disabled`() {
        val now = millisAt(2026, 3, 10, 9, 0)
        assertNull(ReminderPlanner.nextTriggerMillis(now, fixedZone, false, false, 3, 480, 1080))
        assertNull(ReminderPlanner.nextTriggerMillis(now, fixedZone, false, true, 3, 0, 1439))
    }

    @Test
    fun `nextTriggerMillis picks the next slot strictly after now`() {
        val now = millisAt(2026, 3, 10, 9, 30)
        val next = ReminderPlanner.nextTriggerMillis(now, fixedZone, true, false, 3, 480, 1080)

        assertNotNull(next)
        assertEquals(millisAt(2026, 3, 10, 11, 0), next)
        assertTrue("Слот должен быть строго после now", next!! > now)
    }

    @Test
    fun `nextTriggerMillis never returns the current slot when now is exactly on it`() {
        val now = millisAt(2026, 3, 10, 11, 0)
        val next = ReminderPlanner.nextTriggerMillis(now, fixedZone, true, false, 3, 480, 1080)

        assertEquals(millisAt(2026, 3, 10, 14, 0), next)
    }

    @Test
    fun `nextTriggerMillis uses the window end slot`() {
        val now = millisAt(2026, 3, 10, 17, 30)
        val next = ReminderPlanner.nextTriggerMillis(now, fixedZone, true, false, 3, 480, 1080)

        assertEquals(millisAt(2026, 3, 10, 18, 0), next)
    }

    @Test
    fun `nextTriggerMillis rolls over to the next day after the last slot`() {
        val now = millisAt(2026, 3, 10, 18, 30)
        val next = ReminderPlanner.nextTriggerMillis(now, fixedZone, true, false, 3, 480, 1080)

        assertEquals(millisAt(2026, 3, 11, 8, 0), next)
    }

    @Test
    fun `nextTriggerMillis rolls over midnight in always mode`() {
        // Сетка 3 ч: последний слот сегодня — 21:00, значит следующий в 00:00.
        val now = millisAt(2026, 3, 10, 21, 30)
        val next = ReminderPlanner.nextTriggerMillis(now, fixedZone, true, true, 3, 0, 1439)

        assertEquals(millisAt(2026, 3, 11, 0, 0), next)
    }

    @Test
    fun `nextTriggerMillis works across a month boundary`() {
        val now = millisAt(2026, 3, 31, 18, 30)
        val next = ReminderPlanner.nextTriggerMillis(now, fixedZone, true, false, 3, 480, 1080)

        assertEquals(millisAt(2026, 4, 1, 8, 0), next)
    }

    @Test
    fun `nextTriggerMillis uses fallback interval for invalid value`() {
        val now = millisAt(2026, 3, 10, 9, 30)
        val next = ReminderPlanner.nextTriggerMillis(now, fixedZone, true, false, 5, 480, 1080)

        assertEquals(millisAt(2026, 3, 10, 11, 0), next)
    }

    @Test
    fun `nextTriggerMillis survives DST spring forward gap`() {
        // Берлин, 29.03.2026: локального времени 02:00–02:59 не существует.
        val berlin = ZoneId.of("Europe/Berlin")
        val now = ZonedDateTime.of(2026, 3, 29, 1, 30, 0, 0, berlin)
            .toInstant()
            .toEpochMilli()

        val next = ReminderPlanner.nextTriggerMillis(now, berlin, true, true, 1, 0, 1439)

        assertNotNull("Слот после перевода часов должен находиться", next)
        assertTrue("Слот должен быть в будущем", next!! > now)
        assertTrue("Слот не дальше суток", next - now <= 24L * 60 * 60 * 1000)
    }

    @Test
    fun `nextTriggerMillis survives DST fall back overlap`() {
        // Берлин, 25.10.2026: 02:30 существует дважды, расчёт не должен падать.
        val berlin = ZoneId.of("Europe/Berlin")
        val now = ZonedDateTime.of(2026, 10, 25, 1, 30, 0, 0, berlin)
            .toInstant()
            .toEpochMilli()

        val next = ReminderPlanner.nextTriggerMillis(now, berlin, true, true, 1, 0, 1439)

        assertNotNull("Слот после перевода часов должен находиться", next)
        assertTrue("Слот должен быть в будущем", next!! > now)
    }

    @Test
    fun `nextTriggerMillis never returns a past instant for arbitrary now values`() {
        val nows = listOf(
            millisAt(2026, 1, 1, 0, 0),
            millisAt(2026, 1, 1, 23, 59),
            millisAt(2026, 6, 15, 12, 0),
            millisAt(2026, 12, 31, 23, 0)
        )
        for (now in nows) {
            val next = ReminderPlanner.nextTriggerMillis(now, fixedZone, true, false, 6, 480, 1080)
            assertNotNull("Для now=$now слот должен найтись", next)
            assertTrue("Для now=$now слот должен быть в будущем", next!! > now)
        }
    }

    @Test
    fun `nextTriggerMillis does not crash for extreme timestamps`() {
        // Страховка от переполнений: допустим и null, и слот, но не исключение
        // (для Long.MAX_VALUE миллисекунды кандидата уже не влезают в Long).
        ReminderPlanner.nextTriggerMillis(Long.MIN_VALUE, fixedZone, true, true, 3, 0, 1439)
        ReminderPlanner.nextTriggerMillis(Long.MAX_VALUE, fixedZone, true, true, 3, 0, 1439)
    }

    @Test
    fun `nextTriggerMillis works in UTC`() {
        val utc = ZoneId.of("UTC")
        val now = ZonedDateTime.of(2026, 3, 10, 23, 30, 0, 0, utc)
            .toInstant()
            .toEpochMilli()

        val next = ReminderPlanner.nextTriggerMillis(now, utc, true, true, 3, 0, 1439)

        assertEquals(
            ZonedDateTime.of(2026, 3, 11, 0, 0, 0, 0, utc).toInstant().toEpochMilli(),
            next
        )
    }
}
