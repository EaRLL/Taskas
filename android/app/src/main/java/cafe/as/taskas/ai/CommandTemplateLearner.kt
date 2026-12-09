package cafe.`as`.taskas.ai

/**
 * Превращает неизвестную фразу, которую поняла модель, в шаблон со слотами.
 *
 * Никогда не сохраняет всю фразу целиком: сохраняется только служебная
 * оболочка (например, «не забудь напомнить мне») + `{action}` или `{query}`.
 * Конкретное действие/дата/хештег заменяются слотами.
 */
internal object CommandTemplateLearner {

    private val WORD = Regex("""[\p{L}\p{N}_]+""")
    private val PUNCT_END = Regex("""[\s,;:.!?]+$""")
    private val TEMPORAL_SLOT = Regex("""\{(?:date|time|duration)\}""")
    private val REMINDER_WORD = Regex("""напомн|забудь|забыть""")

    fun learn(raw: String, intent: VoiceIntent): CommandTemplate? = when (intent) {
        is VoiceIntent.CreateTask -> learnCreate(raw, intent.text)
        is VoiceIntent.SearchTasks -> learnSearch(raw, intent.query)
        else -> null
    }

    private fun learnCreate(raw: String, actionText: String): CommandTemplate? {
        val action = (RuleIntentParser.normalizeActionTextKeepTemporal(actionText) ?: actionText)
            .trim()
        if (action.length >= 3) {
            val start = findActionStart(raw, action)
            if (start != null && start > 0) {
                val prefix = raw.substring(0, start).trim()
                    .trimEnd(',', ';', ':', '.', '!', '?')
                if (isUsefulPrefix(prefix)) {
                    val maskedPrefix = mask(prefix)
                    return template(
                        name = "Изучено: " + maskedPrefix.take(48),
                        intent = CommandBankIntent.CREATE_TASK,
                        pattern = "$maskedPrefix {action}",
                        actionMode = null
                    )
                }
            }
        }
        // Фраза вида «Напомни в четверг» без действия: сохраняем оболочку
        // с датой и обязательным {action}, чтобы следующая полная фраза
        // с этим зачином уже разбиралась банком.
        return learnTemporalShell(raw)
    }

    private fun learnTemporalShell(raw: String): CommandTemplate? {
        val masked = mask(raw)
        if (!TEMPORAL_SLOT.containsMatchIn(masked)) return null
        val withoutSlots = TEMPORAL_SLOT.replace(masked, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        val words = WORD.findAll(withoutSlots).map { it.value }.toList()
        if (words.isEmpty() || words.size > 4) return null
        if (words.none { REMINDER_WORD.containsMatchIn(it.lowercase()) }) return null
        return template(
            name = "Изучено: " + masked.take(48),
            intent = CommandBankIntent.CREATE_TASK,
            pattern = "$masked {action}",
            actionMode = null
        )
    }

    private fun learnSearch(raw: String, query: String): CommandTemplate? {
        val value = query.trim()
        if (value.length < 2) return null
        val mode: String
        val slot: String
        val needle: String
        when {
            value.startsWith("#") -> {
                mode = "hashtag"; slot = "hashtag"; needle = value.drop(1)
            }
            value.startsWith("@") -> {
                mode = "label"; slot = "label"; needle = value.drop(1)
            }
            else -> {
                mode = "text"; slot = "query"; needle = value
            }
        }
        if (needle.length < 2) return null
        val queryWord = WORD.find(needle)?.value ?: return null
        val index = raw.indexOf(queryWord, ignoreCase = true)
        if (index <= 0) return null
        val prefix = raw.substring(0, index).trim().trimEnd(',', ';', ':', '.', '!', '?')
        if (!isUsefulPrefix(prefix)) return null
        return template(
            name = "Изучено: " + prefix.take(48),
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "${mask(prefix)} {$slot}",
            actionMode = mode
        )
    }

    private fun findActionStart(raw: String, action: String): Int? {
        val actionWord = WORD.find(action.lowercase())?.value ?: return null
        if (actionWord.length < 3) return null
        var fallback: Int? = null
        for (match in WORD.findAll(raw.lowercase())) {
            val word = match.value
            val common = commonPrefixLength(word, actionWord)
            if (word == actionWord) return match.range.first
            if (common >= 3) {
                if (fallback == null) fallback = match.range.first
            }
        }
        return fallback
    }

    private fun isUsefulPrefix(prefix: String): Boolean {
        if (prefix.isBlank() || prefix.length > 80) return false
        // Оболочка не может состоять только из слотов/дат.
        return Regex("""[\p{L}]{3,}""").containsMatchIn(prefix)
    }

    private fun mask(prefix: String): String =
        CommandSlotPatterns.maskTemporal(prefix)
            .replace(Regex("""[«»",;!?]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun commonPrefixLength(a: String, b: String): Int {
        val limit = minOf(a.length, b.length)
        var i = 0
        while (i < limit && a[i] == b[i]) i++
        return i
    }

    private fun template(
        name: String,
        intent: CommandBankIntent,
        pattern: String,
        actionMode: String?
    ): CommandTemplate? {
        if (pattern.isBlank() || !pattern.contains("{")) return null
        val normalized = pattern.replace(Regex("""\s+"""), " ").trim()
        if (normalized.count { it == '{' } < 1) return null
        return CommandTemplate(
            code = "learned_" + normalized.hashCode().toUInt().toString(36),
            name = name,
            intent = intent,
            pattern = normalized,
            actionMode = actionMode,
            priority = 40,
            learned = true
        )
    }
}
