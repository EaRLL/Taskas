package cafe.`as`.taskas.ai

import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

/**
 * Превращает совпадение шаблона банка в интент приложения.
 *
 * Даты, время и длительности извлекаются общими слотами, а действие
 * нормализуется в инфинитив. Если шаблон дал только черновик действия
 * (например, «о звонке Петрову»), ставится `needsLlm`, и оверлей может
 * уточнить формулировку моделью; если модель не справилась — остаётся
 * локально нормализованный вариант.
 */
object CommandBankParser {

    fun parse(
        text: String,
        templates: List<CommandTemplate>,
        today: LocalDate,
        now: LocalTime
    ): VoiceIntent? {
        val match = CommandTemplateMatcher.match(text, templates) ?: return null
        return when (match.template.intent) {
            CommandBankIntent.CREATE_TASK -> create(text, match, today, now)
            CommandBankIntent.SEARCH_TASKS -> search(match)
            CommandBankIntent.OPEN_FILTER -> filter(text, match, today, open = true)
            CommandBankIntent.QUERY_TASKS -> filter(text, match, today, open = false)
        }
    }

    private fun create(
        text: String,
        match: TemplateMatch,
        today: LocalDate,
        now: LocalTime
    ): VoiceIntent? {
        val rawAction = match.slots["action"]?.trim().orEmpty()
        if (rawAction.isEmpty()) return null
        val explicitDate = RuleIntentParser.parseDatePublic(text, today)
        val clock = RuleIntentParser.parseClockPublic(text)
        val relative = RuleIntentParser.parseRelativePublic(text, today, now)
        val due = explicitDate ?: relative?.first
        val time = clock ?: if (explicitDate == null) relative?.second else null
        val important = RuleIntentParser.isImportantPublic(text)

        var action = RuleIntentParser.canonicalizeAction(rawAction) ?: return null
        if (time != null) {
            val formatted = String.format(
                Locale.US,
                "%02d:%02d",
                time.hour,
                time.minute
            )
            action = "$action в $formatted"
        }
        val needsLlm = !RuleIntentParser.startsWithInfinitive(action)
        return VoiceIntent.CreateTask(
            text = action,
            important = important,
            dueDate = due,
            time = time,
            needsLlm = needsLlm
        )
    }

    private fun search(match: TemplateMatch): VoiceIntent? {
        val mode = match.template.actionMode ?: "text"
        val raw = when (mode) {
            "label" -> match.slots["label"]
            "hashtag" -> match.slots["hashtag"]
            else -> match.slots["query"]
        }?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val query = when (mode) {
            "label" -> {
                val value = raw.trim('"', '«', '»', ',', ';', ':', '.', '!', '?')
                when {
                    value.startsWith("@") || value.startsWith("#") -> value
                    else -> "@$value"
                }
            }
            "hashtag" -> {
                val value = raw.trim('"', '«', '»', ',', ';', ':', '.', '!', '?')
                    .trimStart('#', '@')
                if (value.isEmpty()) return null
                "#$value"
            }
            else -> {
                var value = raw
                    .replace(
                        Regex(
                            """(?i)(?:^|\s)(?:все|всё|что\s+касается|про)(?=\s|$)"""
                        ),
                        " "
                    )
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                    .trim('"', '«', '»', ',', ';', ':', '.', '!', '?')
                if (value.isEmpty()) return null
                value
            }
        }
        return VoiceIntent.SearchTasks(query)
    }

    private fun filter(
        text: String,
        match: TemplateMatch,
        today: LocalDate,
        open: Boolean
    ): VoiceIntent? {
        val mode = match.template.actionMode ?: "today"
        val filter: VoiceFilter
        val date: LocalDate?
        when (mode) {
            "overdue" -> {
                filter = VoiceFilter.OVERDUE
                date = null
            }
            "tomorrow" -> {
                filter = VoiceFilter.TOMORROW
                date = null
            }
            "today" -> {
                filter = VoiceFilter.TODAY
                date = null
            }
            "date" -> {
                val parsed = RuleIntentParser.parseDatePublic(text, today) ?: return null
                when (parsed) {
                    today -> {
                        filter = VoiceFilter.TODAY
                        date = null
                    }
                    today.plusDays(1) -> {
                        filter = VoiceFilter.TOMORROW
                        date = null
                    }
                    else -> {
                        filter = VoiceFilter.DATE
                        date = parsed
                    }
                }
            }
            else -> {
                filter = VoiceFilter.TODAY
                date = null
            }
        }
        return if (open) {
            VoiceIntent.OpenFilter(filter, date)
        } else {
            VoiceIntent.QueryTasks(filter, date)
        }
    }
}
