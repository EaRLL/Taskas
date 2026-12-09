package cafe.`as`.taskas.ai

/**
 * Детерминированный fallback для предложных действий:
 * «об изменении проекта» → «Изменить проект», «о звонке Петрову» →
 * «Позвонить Петрову».
 *
 * Основной путь — модель; этот объект срабатывает только если модель
 * недоступна или вернула сырую фразу. Он не разбирает команды, а переводит
 * уже выделенное черновиком существительное-действие в инфинитив.
 */
internal object NominalActionNormalizer {

    private data class Action(val verb: String, val transitive: Boolean)

    private val NOMINAL = Regex(
        """^(?:о|об|про|насч[её]т|по\s+поводу)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val PREFIXED = listOf(
        "изменени" to Action("Изменить", true),
        "звонок" to Action("Позвонить", false),
        "звонк" to Action("Позвонить", false),
        "поездк" to Action("Съездить", false),
        "встреч" to Action("Встретиться", false),
        "покупк" to Action("Купить", true),
        "оплат" to Action("Оплатить", true),
        "проверк" to Action("Проверить", true),
        "отправк" to Action("Отправить", true),
        "подготовк" to Action("Подготовить", true),
        "ремонт" to Action("Отремонтировать", true),
        "разговор" to Action("Поговорить", false),
        "заказ" to Action("Заказать", true),
        "уборк" to Action("Убрать", true),
        "приготовлени" to Action("Приготовить", true),
        "готовк" to Action("Приготовить", true),
        "прочтени" to Action("Прочитать", true),
        "чтени" to Action("Прочитать", true),
        "запис" to Action("Записаться", false)
    )

    private val PREPOSITIONS = setOf(
        "с", "со", "в", "во", "на", "к", "ко", "от", "до", "из", "за",
        "под", "над", "при", "для", "у", "через", "по", "о", "об"
    )

    /** `null` — текст не является предложным действием и менять его не нужно. */
    fun normalize(text: String): String? {
        val match = NOMINAL.find(text.trim()) ?: return null
        val body = match.groupValues[1].trim()
        if (body.isEmpty()) return null
        val firstEnd = body.indexOfFirst { it.isWhitespace() }
        val noun = (if (firstEnd < 0) body else body.substring(0, firstEnd))
            .trim('"', '«', '»', ',', ';', ':', '.', '!', '?')
        val rest = if (firstEnd < 0) "" else body.substring(firstEnd).trimStart()
        val action = PREFIXED.firstOrNull {
            noun.lowercase().replace('ё', 'е').startsWith(it.first)
        }?.second ?: return null

        val objectText = if (action.transitive && rest.isNotEmpty() &&
            !PREPOSITIONS.contains(rest.substringBefore(' ').lowercase())
        ) {
            toAccusative(rest)
        } else {
            rest
        }
        return (action.verb + if (objectText.isEmpty()) "" else " $objectText").trim()
    }

    /** Грубо, но предсказуемо: «проекта» → «проект», «работы» → «работу». */
    private fun toAccusative(text: String): String {
        val firstEnd = text.indexOfFirst { it.isWhitespace() }
        val first = if (firstEnd < 0) text else text.substring(0, firstEnd)
        val tail = if (firstEnd < 0) "" else text.substring(firstEnd)
        val converted = when {
            first.endsWith("а") || first.endsWith("я") -> first.dropLast(1)
            first.endsWith("ы") -> first.dropLast(1) + "у"
            first.endsWith("и") -> first.dropLast(1) + "ю"
            else -> first
        }
        return converted + tail
    }
}
