package cafe.`as`.taskas.data.server

import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Форматирование времени между форматами клиента и сервера Taskas.
 *
 * Оба формата хранят **UTC-момент**:
 * - клиентский: `"YYYY_MM_DD_HH_MM_SS[_mmm]"` — так хранятся `Task.modified`,
 *   `Note.modified`, `Note.textModified` и время надгробий;
 * - серверный: `"YYYY-MM-DD HH:MM:SS.mmm"` (UTC).
 *
 * Конверсия на границе — только форматирование UTC, без пересчёта по часовому
 * поясу устройства: [clientToServer] и [serverToClient] не сдвигают момент.
 * Параметр `zone` принимается для тестов инварианта «пояс не влияет» и в этих
 * функциях не используется. Единственное место, где пояс действительно
 * применяется, — одноразовая нормализация уже сохранённых локальных меток
 * [legacyLocalToUtc].
 *
 * Сравнивать время можно лексикографически внутри одного формата.
 */
object ServerTime {

    private val CLIENT_RE = Regex(
        """^(\d{4})_(\d{2})_(\d{2})_(\d{2})_(\d{2})_(\d{2})(?:_(\d{1,3}))?$"""
    )

    private val SERVER_RE = Regex(
        """^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:?\d{2})?$"""
    )

    private val DUE_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")

    /**
     * Клиентская UTC-метка `"YYYY_MM_DD_HH_MM_SS[_mmm]"` → серверная UTC
     * `"YYYY-MM-DD HH:MM:SS.mmm"` (только форматирование; `zone` не участвует);
     * null — не разобралось.
     */
    fun clientToServer(clientTs: String, zone: java.time.ZoneId = java.time.ZoneOffset.UTC): String? {
        val m = CLIENT_RE.matchEntire(clientTs.trim()) ?: return null
        val year = m.groupValues[1].toInt()
        val month = m.groupValues[2].toInt()
        val day = m.groupValues[3].toInt()
        val hour = m.groupValues[4].toInt()
        val minute = m.groupValues[5].toInt()
        val second = m.groupValues[6].toInt()
        val millis = parseMillis(m.groupValues[7])
        val local = buildLocal(year, month, day, hour, minute, second, millis) ?: return null
        return formatServer(local)
    }

    /**
     * Одноразовая миграция: старая локальная метка (в поясе [zone]) → UTC
     * `"YYYY-MM-DD HH:MM:SS.mmm"`. В обычной конверсии не используется.
     */
    fun legacyLocalToUtc(clientTs: String, zone: ZoneId): String? {
        val m = CLIENT_RE.matchEntire(clientTs.trim()) ?: return null
        val local = buildLocal(
            m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
            m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toInt(),
            parseMillis(m.groupValues[7])
        ) ?: return null
        return formatServer(ZonedDateTime.of(local, zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime())
    }

    /**
     * Серверная UTC-метка `"YYYY-MM-DD HH:MM:SS[.mmm]"` (допускаются `T`, `Z`,
     * смещение — приводится к UTC) → клиентская UTC-метка
     * `"YYYY_MM_DD_HH_MM_SS_mmm"` (только форматирование; `zone` не участвует);
     * null — не разобралось.
     */
    fun serverToClient(serverUtc: String, zone: java.time.ZoneId = java.time.ZoneOffset.UTC): String? {
        val m = SERVER_RE.matchEntire(serverUtc.trim()) ?: return null
        val year = m.groupValues[1].toInt()
        val month = m.groupValues[2].toInt()
        val day = m.groupValues[3].toInt()
        val hour = m.groupValues[4].toInt()
        val minute = m.groupValues[5].toInt()
        val second = m.groupValues[6].toInt()
        val millis = parseMillis(m.groupValues[7])
        val local = buildLocal(year, month, day, hour, minute, second, millis) ?: return null

        val offsetText = m.groupValues[8]
        val instant = when {
            offsetText.isEmpty() || offsetText == "Z" -> local.toInstant(ZoneOffset.UTC)
            else -> {
                val offset = parseOffset(offsetText) ?: return null
                local.toInstant(offset)
            }
        }
        return formatClient(instant.atZone(ZoneOffset.UTC).toLocalDateTime())
    }

    /** Дата срока `(year, month, day)` → `"YYYY-MM-DD"`; null — некорректная дата. */
    fun dueToServer(year: Int, month: Int, day: Int): String? {
        if (year < 2000 || year > 2100) return null
        return try {
            val date = LocalDate.of(year, month, day)
            String.format(Locale.ROOT, "%04d-%02d-%02d", date.year, date.monthValue, date.dayOfMonth)
        } catch (e: Exception) {
            null
        }
    }

    /** `"YYYY-MM-DD"` → `(year, month, day)`; null — некорректная дата. */
    fun serverDueToClient(date: String): Triple<Int, Int, Int>? {
        val m = DUE_RE.matchEntire(date.trim()) ?: return null
        val year = m.groupValues[1].toInt()
        val month = m.groupValues[2].toInt()
        val day = m.groupValues[3].toInt()
        if (year < 2000 || year > 2100) return null
        return try {
            val d = LocalDate.of(year, month, day)
            Triple(d.year, d.monthValue, d.dayOfMonth)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Текущее время UTC в серверном формате (для только что созданных сущностей
     * без `modified`). `clock`/`zone` параметризованы для тестов; момент всегда UTC.
     */
    fun nowServerUtc(zone: java.time.ZoneId = ZoneOffset.UTC, clock: Clock = Clock.systemUTC()): String {
        return formatServer(java.time.LocalDateTime.now(clock).atOffset(ZoneOffset.UTC).toLocalDateTime())
    }

    /** Текущее время UTC в клиентском формате с миллисекундами. */
    fun nowClient(zone: java.time.ZoneId = ZoneOffset.UTC, clock: Clock = Clock.systemUTC()): String =
        formatClient(java.time.LocalDateTime.now(clock).atOffset(ZoneOffset.UTC).toLocalDateTime())

    // ------------------------------------------------------------------
    // Внутреннее
    // ------------------------------------------------------------------

    private fun buildLocal(
        year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int, millis: Int
    ): LocalDateTime? {
        if (year < 2000 || year > 2100) return null
        if (hour > 23 || minute > 59 || second > 59) return null
        return try {
            LocalDateTime.of(year, month, day, hour, minute, second, millis * 1_000_000)
        } catch (e: Exception) {
            null
        }
    }

    /** 1..9 цифр дроби: интерпретируем как миллисекунды (для 3 цифр — как есть). */
    private fun parseMillis(text: String): Int {
        if (text.isEmpty()) return 0
        val digits = text.padEnd(3, '0').take(3)
        return digits.toIntOrNull() ?: 0
    }

    private fun parseOffset(text: String): ZoneOffset? = try {
        val sign = if (text[0] == '-') -1 else 1
        val body = text.substring(1).replace(":", "")
        val hours = body.substring(0, 2).toInt()
        val minutes = body.substring(2, 4).toInt()
        ZoneOffset.ofHoursMinutes(sign * hours, sign * minutes)
    } catch (e: Exception) {
        null
    }

    private fun formatServer(t: LocalDateTime): String =
        String.format(
            Locale.ROOT, "%04d-%02d-%02d %02d:%02d:%02d.%03d",
            t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second, t.nano / 1_000_000
        )

    private fun formatClient(t: LocalDateTime): String =
        String.format(
            Locale.ROOT, "%04d_%02d_%02d_%02d_%02d_%02d_%03d",
            t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second, t.nano / 1_000_000
        )
}
