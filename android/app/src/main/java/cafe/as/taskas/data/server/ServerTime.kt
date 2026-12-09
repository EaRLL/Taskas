package cafe.`as`.taskas.data.server

import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Конверсия времени между форматами клиента и сервера Taskas.
 *
 * - клиент (локальное время): `"YYYY_MM_DD_HH_MM_SS[_mmm]"` — так хранятся
 *   `Task.modified`, `Note.modified` и надгробия;
 * - сервер (UTC по договорённости): `"YYYY-MM-DD HH:MM:SS.mmm"`.
 *
 * Сравнивать время можно только внутри одного формата (лексикографически),
 * поэтому в приложении все `modified` держатся в клиентском формате, а
 * конверсия делается на границе с сервером.
 *
 * `zone` параметризован для тестов (UTC+10, DST Европы и т.п.); по умолчанию —
 * системная зона устройства.
 *
 * Поведение на переходах DST: несуществующее локальное время сдвигается вперёд
 * на величину перехода, неоднозначное — берётся первое вхождение (как
 * `ZonedDateTime.of` в java.time). Изменение при этом не теряется.
 */
object ServerTime {

    private val CLIENT_RE = Regex(
        """^(\d{4})_(\d{2})_(\d{2})_(\d{2})_(\d{2})_(\d{2})(?:_(\d{1,3}))?$"""
    )

    private val SERVER_RE = Regex(
        """^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:?\d{2})?$"""
    )

    private val DUE_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")

    /** Клиентское локальное время → UTC `"YYYY-MM-DD HH:MM:SS.mmm"`; null — не разобралось. */
    fun clientToServer(clientTs: String, zone: ZoneId = ZoneId.systemDefault()): String? {
        val m = CLIENT_RE.matchEntire(clientTs.trim()) ?: return null
        val year = m.groupValues[1].toInt()
        val month = m.groupValues[2].toInt()
        val day = m.groupValues[3].toInt()
        val hour = m.groupValues[4].toInt()
        val minute = m.groupValues[5].toInt()
        val second = m.groupValues[6].toInt()
        val millis = parseMillis(m.groupValues[7])
        val local = buildLocal(year, month, day, hour, minute, second, millis) ?: return null
        val utc = ZonedDateTime.of(local, zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()
        return formatServer(utc)
    }

    /** UTC `"YYYY-MM-DD HH:MM:SS[.mmm]"` (допускаются `T`, `Z`, смещение) → клиентское локальное. */
    fun serverToClient(serverUtc: String, zone: ZoneId = ZoneId.systemDefault()): String? {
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
        return formatClient(instant.atZone(zone).toLocalDateTime())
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

    /** Текущее время как серверное UTC (для только что созданных сущностей без `modified`). */
    fun nowServerUtc(zone: ZoneId = ZoneId.systemDefault(), clock: Clock = Clock.system(zone)): String {
        val utc = ZonedDateTime.now(clock).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()
        return formatServer(utc)
    }

    /** Текущее клиентское время в формате с миллисекундами. */
    fun nowClient(zone: ZoneId = ZoneId.systemDefault(), clock: Clock = Clock.system(zone)): String =
        formatClient(ZonedDateTime.now(clock).withZoneSameInstant(zone).toLocalDateTime())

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
