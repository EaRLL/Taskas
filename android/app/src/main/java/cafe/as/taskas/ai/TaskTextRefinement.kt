package cafe.`as`.taskas.ai

/**
 * Проверка текста, который вернула локальная модель для сложной задачи.
 *
 * Gemma 1B иногда возвращает исходную фразу целиком или подставляет пример
 * из промпта. Такой ответ нельзя показывать как задачу: лучше оставить
 * аккуратный черновик правил.
 */
internal object TaskTextRefinement {

    /** Признаки того, что модель вернула не очищенную задачу, а сырую фразу. */
    private val REFINE_REJECT = Regex(
        """(?i)(?:что\s*бы|чтоб(?:ы)?|на\s+эту|в\s+эту|""" +
            """на\s+(?:завтра|сегодня|послезавтра)|""" +
            """в\s+(?:понедельник|вторник|среду|четверг|пятницу|субботу|воскресенье)|""" +
            """^(?:о|об|про|насч[её]т|по\s+поводу)\s+|""" +
            """^(?:создай|добавь|поставь|напомни|запиши|сделай)(?![\p{L}\p{N}_]))"""
    )

    private val SERVICE_WORDS = setOf(
        "надо", "нужно", "мне", "нам", "это", "важно", "срочно", "задачу",
        "задача", "задание", "пожалуйста", "the", "and", "for", "with"
    )

    /**
     * Глагол-инфинитив → корни существительного, из которого он может быть
     * образован: «о звонке» → «Позвонить», «о поездке» → «Съездить».
     * Нужно, чтобы модель не подменяла действие другим глаголом.
     */
    private val VERB_NOUN_ROOTS = mapOf(
        "позвонить" to listOf("звон"),
        "перезвонить" to listOf("звон"),
        "съездить" to listOf("поезд", "езд"),
        "поехать" to listOf("поезд", "езд"),
        "встретиться" to listOf("встреч"),
        "купить" to listOf("покуп", "купл"),
        "оплатить" to listOf("оплат"),
        "заплатить" to listOf("оплат", "плат"),
        "проверить" to listOf("провер"),
        "изменить" to listOf("измен"),
        "отправить" to listOf("отправ"),
        "поговорить" to listOf("разговор", "бесед"),
        "подготовить" to listOf("подготов"),
        "починить" to listOf("ремонт", "почин"),
        "отремонтировать" to listOf("ремонт"),
        "записаться" to listOf("запис"),
        "заказать" to listOf("заказ"),
        "убрать" to listOf("уборк"),
        "приготовить" to listOf("готовк"),
        "прочитать" to listOf("чтен"),
        "сходить" to listOf("сход", "ход")
    )

    fun isAcceptable(candidate: String, raw: String, draft: String): Boolean {
        val text = candidate.trim()
        if (text.isEmpty()) return false
        if (REFINE_REJECT.containsMatchIn(text)) return false
        if (comparable(text) == comparable(raw)) return false

        val words = significantWords(text)
        if (words.isEmpty()) return false
        val first = firstSignificantWord(text) ?: return false
        val allowed = significantWords(raw) + significantWords(draft)
        fun present(word: String): Boolean =
            allowed.any { other -> sameRoot(word, other) }

        // Модель не должна добавлять слова, которых не было во фразе или
        // в черновике правил (иначе она «додумывает» магазин/почту и т.п.).
        val rest = words.filter { it != first }
        if (rest.any { !present(it) }) return false
        val firstOk = present(first) || verbMatchesNominal(first, allowed)
        return firstOk
    }

    private fun verbMatchesNominal(verb: String, allowed: Set<String>): Boolean {
        val roots = VERB_NOUN_ROOTS[verb] ?: return false
        return roots.any { root -> allowed.any { word -> word.contains(root) } }
    }

    fun sharesWords(leftText: String, rightText: String): Boolean {
        val left = significantWords(leftText)
        val right = significantWords(rightText)
        return left.any { word -> right.any { other -> sameRoot(word, other) } }
    }

    fun significantWords(text: String): Set<String> =
        Regex("""[\p{L}\p{N}]+""")
            .findAll(text.lowercase())
            .map { it.value }
            .filter { it.length >= 3 && it !in SERVICE_WORDS }
            .toSet()

    private fun firstSignificantWord(text: String): String? =
        Regex("""[\p{L}\p{N}]+""")
            .findAll(text.lowercase())
            .map { it.value }
            .firstOrNull { it.length >= 3 && it !in SERVICE_WORDS }

    private fun comparable(text: String): String =
        text.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), "")

    private fun sameRoot(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length < 4 || b.length < 4) return false
        return a.startsWith(b.take(4)) || b.startsWith(a.take(4))
    }
}
