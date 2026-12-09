package cafe.`as`.taskas.ai

import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

/**
 * Детерминированно перекрывает дату/время, которые могла навыдумывать модель.
 *
 * 1B-модель иногда копирует дату из few-shot примера (например, пятницу
 * 4 декабря) даже когда пользователь сказал «в среду» или «в четверг».
 * Слоты из сырой фразы всегда надёжнее; модель дополняет только то, чего
 * в фразе нет.
 */
internal object DeterministicSlots {

    fun apply(
        intent: VoiceIntent.CreateTask,
        raw: String,
        today: LocalDate,
        now: LocalTime
    ): VoiceIntent.CreateTask {
        val explicitDate = RuleIntentParser.parseDatePublic(raw, today)
        val clock = RuleIntentParser.parseClockPublic(raw)
        val relative = RuleIntentParser.parseRelativePublic(raw, today, now)

        val due = explicitDate ?: relative?.first ?: intent.dueDate
        val time = clock
            ?: (if (explicitDate == null) relative?.second else null)
            ?: intent.time
        val important = intent.important || RuleIntentParser.isImportantPublic(raw)

        var text = if (relative != null) {
            // Относительное время («через 2 часа») заменяем абсолютным.
            RuleIntentParser.canonicalizeAction(intent.text) ?: intent.text
        } else {
            RuleIntentParser.normalizeActionTextKeepTemporal(intent.text) ?: intent.text
        }

        if (time != null && !TEXT_TIME.containsMatchIn(text)) {
            text = "$text в ${formatTime(time)}"
        }

        return intent.copy(
            text = text,
            important = important,
            dueDate = due,
            time = time,
            needsLlm = false
        )
    }

    private val TEXT_TIME = Regex("""(?<![0-9])[0-9]{1,2}:[0-9]{2}(?![0-9])""")

    private fun formatTime(time: LocalTime): String =
        String.format(Locale.US, "%02d:%02d", time.hour, time.minute)
}
