package cafe.`as`.taskas.util

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.security.SecureRandom
import java.util.Locale

object DateUtils {

    /** Файловые метки времени и id задачи: 19 символов, как на десктопе. */
    private const val TIMESTAMP_FORMAT = "yyyy_MM_dd_HH_mm_ss"

    /** `modified` задачи: как NotesStore_MakeId на десктопе (23 символа, с миллисекундами). */
    private const val MODIFIED_FORMAT = "yyyy_MM_dd_HH_mm_ss_SSS"

    // DateTimeFormatter неизменяем и потокобезопасен, в отличие от SimpleDateFormat.
    // Locale.ROOT обязателен: иначе в локалях с не-ASCII цифрами метки перестают
    // сравниваться лексикографически (а на этом держится синхронизация).
    private val timestampFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern(TIMESTAMP_FORMAT, Locale.ROOT)
    private val modifiedFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern(MODIFIED_FORMAT, Locale.ROOT)

    /** Текущий timestamp в формате десктопа: "YYYY_MM_DD_HH_MM_SS". */
    fun nowTimestamp(): String = LocalDateTime.now(ZoneOffset.UTC).format(timestampFormatter)

    /** Время изменения отдельной задачи: "YYYY_MM_DD_HH_MM_SS_mmm". */
    fun nowModified(): String = LocalDateTime.now(ZoneOffset.UTC).format(modifiedFormatter)

    /**
     * Новый id задачи: UTC-префикс `YYYY_MM_DD_HH_MM_SS` + `_` + 16 hex-символов
     * нижнего регистра (64 бита из [SecureRandom]). Случайный суффикс разрешает
     * коллизии внутри секунды; [existingIds] не используется. Формат менять
     * нельзя: по id сортируется режим «Последние» (id desc), а UTC-префикс
     * сохраняет временной порядок.
     */
    fun newTaskId(existingIds: Set<String>): String {
        val base = nowTimestamp()
        val random = ByteArray(8).also { SECURE_RANDOM.nextBytes(it) }
        val suffix = random.joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }
        return "${base}_$suffix"
    }

    /** Форматирование даты для отображения (для срока задачи). */
    fun formatDueDate(year: Int, month: Int, day: Int): String =
        String.format(Locale.ROOT, "%02d.%02d.%04d", day, month, year)

    /**
     * Разница в днях между сегодня и указанной датой (отрицательное = просрочено).
     *
     * Считается по календарным дням, а не по миллисекундам: деление
     * `(targetMillis - todayMillis) / 86_400_000` давало сдвиг на день в даты
     * перехода на летнее время (сутки = 23/25 часов). Десктоп считает так же —
     * через номера дней в UTC (`ui/src/lib/dates.ts`).
     *
     * @return `Int.MAX_VALUE` для некорректной даты (нули в JSON и т.п.).
     */
    fun daysBetweenToday(year: Int, month: Int, day: Int): Int {
        if (year <= 0 || month !in 1..12 || day !in 1..31) return Int.MAX_VALUE
        return try {
            ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.of(year, month, day)).toInt()
        } catch (e: DateTimeException) {
            Int.MAX_VALUE
        }
    }

    /** Форматирование срока как на десктопе:
     *  «Просрочено (N дн.) DD.MM.YYYY» / «Сегодня» / «Завтра» / «DD.MM.YYYY».
     *  Для выполненных — всегда просто дата. */
    fun formatDueWithRelative(year: Int, month: Int, day: Int, isDone: Boolean): String {
        if (isDone) return formatDueDate(year, month, day)
        if (year <= 0 || month !in 1..12 || day !in 1..31) return formatDueDate(year, month, day)
        val diff = daysBetweenToday(year, month, day)
        return when {
            diff < 0 -> "Просрочено (${-diff} дн.) ${formatDueDate(year, month, day)}"
            diff == 0 -> "Сегодня"
            diff == 1 -> "Завтра"
            else -> formatDueDate(year, month, day)
        }
    }

    private val SECURE_RANDOM = SecureRandom()
}
