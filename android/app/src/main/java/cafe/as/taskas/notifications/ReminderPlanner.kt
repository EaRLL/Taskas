package cafe.`as`.taskas.notifications

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Чистая логика напоминаний: какие моменты внутри суток срабатывают и когда
 * наступит ближайший из них.
 *
 * Android-зависимостей нет (только `java.time`), поэтому правила покрыты
 * обычными JVM-тестами `ReminderPlannerTest` — без Robolectric и эмулятора.
 *
 * Единица срабатывания — «минуты от полуночи» (0..1439) в локальной зоне
 * устройства: 480 = 08:00, 1080 = 18:00.
 */
object ReminderPlanner {

    /** Разрешённые интервалы в часах: UI-переключатель предлагает только их. */
    val ALLOWED_INTERVALS_HOURS: List<Int> = listOf(1, 3, 6, 12)

    /** Интервал по умолчанию и запасной для недопустимых значений. */
    private const val DEFAULT_INTERVAL_HOURS = 3

    private const val MINUTES_PER_HOUR = 60
    private const val MINUTES_PER_DAY = 24 * MINUTES_PER_HOUR

    /**
     * Сколько дней вперёд искать слот в [nextTriggerMillis]. Сутки DST короче/
     * длиннее, но не исчезают целиком, поэтому двух дней заведомо хватает;
     * запас в 3 дня страхует экзотические зоны.
     */
    private const val DAYS_LOOKAHEAD = 3

    /**
     * Моменты срабатывания внутри суток, отсортированные и без повторов.
     *
     * - [always] = `true`: каждые [intervalHours] часов от 00:00 до 23:59
     *   (для 3 ч — 00:00, 03:00, ... 21:00; полночь следующих суток не входит).
     * - [always] = `false`: первый слот в [startMinutes], далее +[intervalHours],
     *   пока не превышен [endMinutes]; [endMinutes] включается всегда (даже
     *   если не попадает на сетку). Если `endMinutes <= startMinutes`, окно
     *   считается некорректным и остаётся единственный слот [startMinutes].
     *
     * Некорректные значения не бросают исключений: время суток прижимается
     * к 0..1439, а [intervalHours] вне [ALLOWED_INTERVALS_HOURS] заменяется на 3.
     */
    fun triggersForDay(
        always: Boolean,
        intervalHours: Int,
        startMinutes: Int,
        endMinutes: Int
    ): List<Int> {
        val step = normalizedInterval(intervalHours) * MINUTES_PER_HOUR

        if (always) {
            val slots = ArrayList<Int>(MINUTES_PER_DAY / step + 1)
            var minute = 0
            while (minute < MINUTES_PER_DAY) {
                slots += minute
                minute += step
            }
            return slots
        }

        val start = clampMinuteOfDay(startMinutes)
        val end = clampMinuteOfDay(endMinutes)
        // Некорректное окно: напоминать не о чем, кроме его начала.
        if (end <= start) return listOf(start)

        val slots = ArrayList<Int>()
        var minute = start
        while (minute <= end) {
            slots += minute
            minute += step
        }
        // Конец окна включаем всегда — даже если он не на сетке интервала:
        // иначе при 08:00–18:00 и шаге 3 ч напоминания в 18:00 не было бы.
        if (slots[slots.size - 1] != end) slots += end
        return slots
    }

    /**
     * Ближайший слот строго после [nowMillis] в зоне [zone] или `null`, если
     * напоминания выключены.
     *
     * Слоты перебираются по календарным суткам, начиная с текущих: переход
     * через полночь и через переход на летнее/зимнее время обрабатывается
     * через `ZonedDateTime`, без арифметики по 86 400 000 мс (сутки DST —
     * 23 или 25 часов). Момент, не существующий локально из-за перевода
     * часов, `java.time` сдвигает к ближайшему допустимому, а не бросает
     * исключение; на всякий случай любые ошибки расчёта дают `null`.
     */
    fun nextTriggerMillis(
        nowMillis: Long,
        zone: ZoneId,
        enabled: Boolean,
        always: Boolean,
        intervalHours: Int,
        startMinutes: Int,
        endMinutes: Int
    ): Long? {
        if (!enabled) return null
        val slots = triggersForDay(always, intervalHours, startMinutes, endMinutes)
        if (slots.isEmpty()) return null

        return try {
            val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
            findNextAfter(today, nowMillis, slots, zone)
        } catch (e: DateTimeException) {
            null
        } catch (e: ArithmeticException) {
            null
        }
    }

    /** Перебор слотов по суткам; вынесен отдельно, чтобы try/catch не мешал циклу. */
    private fun findNextAfter(
        today: LocalDate,
        nowMillis: Long,
        slots: List<Int>,
        zone: ZoneId
    ): Long? {
        for (dayOffset in 0..DAYS_LOOKAHEAD) {
            val date = today.plusDays(dayOffset.toLong())
            for (minute in slots) {
                val candidate = date.atTime(minute / MINUTES_PER_HOUR, minute % MINUTES_PER_HOUR)
                    .atZone(zone)
                    .toInstant()
                    .toEpochMilli()
                if (candidate > nowMillis) return candidate
            }
        }
        return null
    }

    private fun normalizedInterval(intervalHours: Int): Int =
        if (intervalHours in ALLOWED_INTERVALS_HOURS) intervalHours else DEFAULT_INTERVAL_HOURS

    private fun clampMinuteOfDay(value: Int): Int = value.coerceIn(0, MINUTES_PER_DAY - 1)
}
