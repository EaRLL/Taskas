package cafe.`as`.taskas.util

data class TextSpan(val start: Int, val end: Int)

/**
 * Разбор текста задачи — порт `ui/src/lib/hashtags.ts` и `inlineCheckbox.ts`
 * десктопной версии 4.723.
 *
 * Важно: алгоритмы здесь намеренно «наивные» ровно в той же степени, что и на
 * десктопе. Хештег — это `#` и всё до пробела, **включая** запятую, точку и
 * `#anchor` из URL. «Улучшать» это нельзя: разойдётся подсветка, облако тегов
 * и поиск между платформами.
 */
object TextUtils {

    /**
     * Делимитеры тега и метки — ровно четыре символа, как в эталоне.
     * Не `Char.isWhitespace()`: тот считает пробельными em-space, вертикальный
     * таб и U+2001, из-за чего тег рвался не там, где на десктопе.
     */
    private fun isDelimiter(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\r' || c == '\n'

    /** Найти все хештеги в тексте (включая '#'). */
    fun findHashtags(text: String): List<TextSpan> {
        val result = mutableListOf<TextSpan>()
        var i = 0
        while (i < text.length) {
            if (text[i] != '#') {
                i++
                continue
            }
            val start = i
            i++
            val wordStart = i
            while (i < text.length && !isDelimiter(text[i])) i++
            if (i > wordStart) result.add(TextSpan(start, i))
        }
        return result
    }

    /**
     * Разбить строку меток на список слов.
     * trim НЕ выполняется — как в эталоне: метка `"\u2003a"` остаётся с ведущим символом.
     */
    fun splitLabels(labels: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (c in labels) {
            if (isDelimiter(c)) {
                if (sb.isNotEmpty()) {
                    out.add(sb.toString())
                    sb.setLength(0)
                }
            } else {
                sb.append(c)
            }
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    /**
     * Поиск по меткам — как на десктопе: подстрока **всей** строки `extra1`,
     * а не отдельной метки. Запрос `@bc` найдёт `abc def`.
     */
    fun matchesLabelQuery(extra1: String, query: String): Boolean {
        if (query.isEmpty() || query[0] != '@') return false
        val needle = query.substring(1).lowercase()
        if (needle.isEmpty()) return true
        return extra1.lowercase().contains(needle)
    }

    /**
     * Space-like для инлайн-чекбокса — ровно 7 символов из эталона.
     * '\n', '\r', U+2001, U+2005 и т.п. сюда НЕ входят.
     */
    private fun isSpaceLike(c: Char): Boolean = when (c) {
        ' ', '\t', '\u00A0', '\u2000', '\u2002', '\u2003', '\u2009', '\u202F' -> true
        else -> false
    }

    /**
     * Проверка: в позиции [start] стоит префикс `[ ] `, `[X] ` или `[x] `.
     * @return null — это не чекбокс; иначе отмечен ли он.
     */
    fun parseInlineCheckboxAt(text: String, start: Int): Boolean? {
        if (start < 0 || start + 4 > text.length) return null
        if (text[start] != '[') return null
        if (text[start + 2] != ']') return null
        val mid = text[start + 1]
        if (mid != ' ' && mid != 'X' && mid != 'x') return null
        if (!isSpaceLike(text[start + 3])) return null
        return mid == 'X' || mid == 'x'
    }

    /**
     * Переключает чекбокс: меняется только символ внутри скобок.
     * `[x] ` станет `[ ] `, `[ ] ` станет `[X] `.
     */
    fun toggleInlineCheckbox(text: String, start: Int): String {
        val checked = parseInlineCheckboxAt(text, start) ?: return text
        val next = if (checked) ' ' else 'X'
        return text.substring(0, start + 1) + next + text.substring(start + 2)
    }

    /** Начала строк: разделитель — только '\n' (как `splitParas` в эталоне). */
    fun lineStarts(text: String): List<Int> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<Int>(4)
        out.add(0)
        for (i in text.indices) {
            if (text[i] == '\n' && i + 1 < text.length) out.add(i + 1)
        }
        return out
    }
}
