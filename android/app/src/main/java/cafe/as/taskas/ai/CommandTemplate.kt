package cafe.`as`.taskas.ai

/**
 * Шаблон команды из банка (SQLite).
 *
 * `pattern` — не регулярка для каждой фразы, а шаблон со слотами:
 * обычные слова, необязательные куски в `[ ... ]` и слоты `{date}`, `{time}`,
 * `{duration}`, `{action}`, `{query}`, `{label}`, `{hashtag}` и глаголы команд.
 * Из шаблона при загрузке собирается регулярное выражение — только один раз.
 */
data class CommandTemplate(
    val code: String,
    val name: String,
    val intent: CommandBankIntent,
    val pattern: String,
    val actionMode: String? = null,
    val priority: Int = 100,
    /** Шаблон сохранён из подтверждённой команды, а не встроен в приложение. */
    val learned: Boolean = false
)

enum class CommandBankIntent { CREATE_TASK, SEARCH_TASKS, OPEN_FILTER, QUERY_TASKS }

data class TemplateMatch(
    val template: CommandTemplate,
    val slots: Map<String, String>,
    val score: Double
)

/**
 * Сборка регулярки из шаблона и матчинг фразы.
 *
 * Порог выбран математически: полный матч с внятными слотами даёт 0.9–1.0,
 * матч без обязательного слота — ниже 0.6; граница 0.8 отделяет их с запасом.
 * Поэтому банк применяется только при полном совпадении шаблона.
 */
object CommandTemplateMatcher {

    const val APPLY_THRESHOLD = 0.80

    private val TOKEN = Regex("""\[|\]|\{[a-z_]+\}|[^\s\[\]\{\}]+""")

    fun match(text: String, templates: List<CommandTemplate>): TemplateMatch? {
        val normalized = text.trim()
            .replace(Regex("""[«»",;!?]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trimEnd('.', '!', '?', ',', ';', ':')
        if (normalized.isEmpty()) return null

        var best: TemplateMatch? = null
        for (template in templates.sortedWith(
            compareByDescending<CommandTemplate> { it.priority }
                .thenByDescending { it.pattern.length }
        )) {
            val result = matchTemplate(normalized, template) ?: continue
            if (result.score < APPLY_THRESHOLD) continue
            if (best == null || result.template.priority > best.template.priority ||
                (result.template.priority == best.template.priority && result.score > best.score)
            ) {
                best = result
            }
        }
        return best
    }

    private fun matchTemplate(text: String, template: CommandTemplate): TemplateMatch? {
        val compiled = CompiledTemplate.compile(template.pattern) ?: return null
        val match = compiled.regex.find(text) ?: return null
        val slots = LinkedHashMap<String, String>()
        for ((name, group) in compiled.groups) {
            slots[name] = match.groups[group]?.value?.trim().orEmpty()
        }
        // Обязательные слоты: если пусто, шаблон не даёт законченного интента.
        val required = when (template.intent) {
            CommandBankIntent.CREATE_TASK -> listOf("action")
            CommandBankIntent.SEARCH_TASKS ->
                listOfNotNull("query", "label", "hashtag").filter { template.pattern.contains("{$it}") }
            else -> emptyList()
        }
        if (required.any { slots[it].isNullOrBlank() }) return null

        val filled = slots.count { it.value.isNotEmpty() }
        val slotRatio = if (slots.isEmpty()) 1.0 else filled.toDouble() / slots.size
        val lengthRatio = (match.value.length.toDouble() / text.length.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        val score = 0.55 + 0.25 * slotRatio + 0.20 * lengthRatio
        return TemplateMatch(template, slots, score)
    }

    private class CompiledTemplate(
        val regex: Regex,
        val groups: Map<String, String>
    ) {
        companion object {
            fun compile(pattern: String): CompiledTemplate? {
                val sb = StringBuilder("^")
                val groups = LinkedHashMap<String, String>()
                var slotIndex = 0
                var atStart = true
                for (token in TOKEN.findAll(pattern).map { it.value }) {
                    if (token == "[") {
                        sb.append("(?:")
                        atStart = false
                        continue
                    }
                    if (token == "]") {
                        sb.append(")?")
                        atStart = false
                        continue
                    }
                    if (token.startsWith("{")) {
                        val name = token.removeSurrounding("{", "}")
                        val patternText = CommandSlotPatterns.pattern(name) ?: return null
                        val group = "s${slotIndex++}"
                        groups[name] = group
                        appendSeparator(sb, atStart)
                        sb.append("(?<").append(group).append(">").append(patternText).append(")")
                        atStart = false
                        continue
                    }
                    appendSeparator(sb, atStart)
                    val alternatives = token.split('|').filter { it.isNotEmpty() }
                    if (alternatives.size > 1) {
                        sb.append("(?:")
                        alternatives.forEachIndexed { index, alternative ->
                            if (index > 0) sb.append('|')
                            sb.append(Regex.escape(alternative))
                        }
                        sb.append(")")
                    } else {
                        sb.append(Regex.escape(token))
                    }
                    atStart = false
                }
                sb.append("\\s*$")
                return try {
                    // (?iu) — Unicode case-insensitive: без него Java regex
                    // не сопоставляет «Напомни» и «напомни» в кириллице.
                    CompiledTemplate(Regex("(?iu)$sb", RegexOption.IGNORE_CASE), groups)
                } catch (e: Exception) {
                    null
                }
            }

            private fun appendSeparator(sb: StringBuilder, atStart: Boolean) {
                if (!atStart) sb.append("\\s*")
            }
        }
    }
}

object CommandSlotPatterns {

    private const val MONTHS =
        """январ[ья]|феврал[ья]|март[а]?|апрел[ья]|ма[йя]|июн[ья]|июл[ья]|""" +
            """август[а]?|сентябр[ья]|октябр[ья]|ноябр[ья]|декабр[ья]"""

    private const val WEEKDAYS =
        """понедельник|вторник|сред[ауые]?|четверг|пятниц[ауые]?|суббот[ауые]?|воскресень[ея]"""

    private const val DATE =
        """(?:(?:(?:в|во|на|к|до|с)\s+)?(?:сегодня|завтра|послезавтра|today|tomorrow)|""" +
            """(?:(?:в|во|на|к|до|с)\s+)?(?:(?:эту|этот|эта|этой|ближайш[а-яё]*|следующ[а-яё]*)\s+)?""" +
            """(?:$WEEKDAYS)|""" +
            """(?:(?:на|к|до|с)\s+)?[0-9]{1,2}\s+(?:$MONTHS)(?:\s+[0-9]{4})?(?:\s+(?:года|год|г\.?))?|""" +
            """[0-9]{4}-[0-9]{2}-[0-9]{2}|""" +
            """(?:(?:на|к|до|с)\s+)?[0-9]{1,2}[./][0-9]{1,2}(?:[./][0-9]{4})?)"""

    private const val TIME =
        """(?:(?:в|к|at)\s+[0-9]{1,2}[:.][0-9]{2}|""" +
            """(?:в|к|at)\s+[0-9]{1,2}\s*час(?:ов|а)?""" +
            """(?:\s+[0-9]{1,2}\s*минут(?:ы)?)?)"""

    private const val DURATION =
        """через\s+(?:(?:[0-9]{1,3}\s+)?(?:недел[а-яё]*|месяц[а-яё]*|день|дня|дней|""" +
            """час(?:а|ов)?|минут[а-яё]*)|полчаса|час)"""

    private const val LABEL = """[#@]?[\p{L}\p{N}_-]+"""

    private const val CREATE_VERB =
        """(?:созда[йт]|создайте|создать|добав[ьт]|добавьте|добавить|""" +
            """запиш[и]|запишите|записать|постав[ьт]|поставьте|поставить|""" +
            """завед[и]|заведите|завести|сдела[йт]|сделайте|сделать|""" +
            """напомн[и]|напомните|напомнить)"""

    private const val CREATE_VERB_EN =
        """(?:remind\s+me(?:\s+to)?|remind|add\s+(?:a\s+|an\s+|new\s+)*(?:task|reminder)|""" +
            """create\s+(?:a\s+)?task|make\s+(?:a\s+)?task|set\s+(?:a\s+)?reminder)"""

    private const val SEARCH_VERB =
        """(?:поищ[и]|поищите|поискать|поиск|найд[и]|найдите|найти|""" +
            """ищ[и]|ищите|искать|search|find|look\s+for)"""

    private const val SHOW_VERB =
        """(?:покаж(?:и|ите)|показать|откр(?:ой|ойте)|открыть|""" +
            """перейд(?:и|ите)|перейти|открывай(?:те)?|show|open|switch\s+to|go\s+to)"""

    private const val QUERY_START =
        """(?:какие|каких|какое|что|сколько|есть(?:\s+ли)?|what|which|how\s+many|""" +
            """do\s+i\s+have|are\s+there|any)"""

    fun pattern(name: String): String? = when (name) {
        "date" -> DATE
        "time" -> TIME
        "duration" -> DURATION
        "label" -> LABEL
        "hashtag" -> LABEL
        "query" -> "(.+)"
        "action" -> "(.+)"
        "create_verb" -> CREATE_VERB
        "create_verb_en" -> CREATE_VERB_EN
        "search_verb" -> SEARCH_VERB
        "show_verb" -> SHOW_VERB
        "query_start" -> QUERY_START
        else -> null
    }

    /**
     * Заменяет дату/время/длительность на слоты. Нужно обучению: в шаблоне
     * не должна оставаться конкретная «четверговая» дата.
     */
    internal fun maskTemporal(text: String): String {
        var result = Regex("(?iu)$DURATION")
            .replace(text, "{duration}")
        result = Regex("(?iu)$TIME")
            .replace(result, "{time}")
        result = Regex("(?iu)$DATE")
            .replace(result, "{date}")
        return result.replace(Regex("""\s+"""), " ").trim()
    }
}
