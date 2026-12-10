package cafe.`as`.taskas.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты-«эталон»: фиксируют поведение, идентичное десктопным
 * `ui/src/lib/hashtags.ts` и `inlineCheckbox.ts`. Именно эти кейсы ловят
 * расхождения, из-за которых подсветка и облако тегов разъезжались.
 */
class TextUtilsTest {

    private fun tags(text: String): List<String> =
        TextUtils.findHashtags(text).map { text.substring(it.start, it.end) }

    // --- хештеги ---------------------------------------------------------

    @Test
    fun `finds simple hashtags`() {
        assertEquals(listOf("#молоко", "#хлеб"), tags("купить #молоко и #хлеб"))
    }

    @Test
    fun `keeps trailing punctuation like desktop`() {
        assertEquals(listOf("#тег,"), tags("#тег,"))
        assertEquals(listOf("#тег."), tags("#тег."))
        assertEquals(listOf("#тег)"), tags("(#тег)"))
        assertEquals(listOf("#tag?x=1"), tags("#tag?x=1"))
    }

    @Test
    fun `finds url fragments like desktop`() {
        assertEquals(listOf("#якорь"), tags("http://h/p#якорь"))
    }

    @Test
    fun `hash is allowed inside tag`() {
        assertEquals(listOf("##tag"), tags("##tag"))
        assertEquals(listOf("##y"), tags("x##y"))
        assertEquals(listOf("###"), tags("###"))
    }

    @Test
    fun `requires at least one char after hash`() {
        assertTrue(tags("#").isEmpty())
        assertTrue(tags("# ").isEmpty())
        assertTrue(tags("#\t").isEmpty())
    }

    @Test
    fun `no word boundary check before hash`() {
        assertEquals(listOf("#b"), tags("a#b"))
        assertEquals(listOf("#b"), tags("a#b #"))
    }

    @Test
    fun `em space and vertical tab are not delimiters`() {
        // Char.isWhitespace() здесь нельзя: он рвёт тег не там, где десктоп.
        assertEquals(listOf("#a\u2003b"), tags("#a\u2003b"))
        assertEquals(listOf("#a\u000Bb"), tags("#a\u000Bb"))
        assertEquals(listOf("#a\u00A0b"), tags("#a\u00A0b"))
    }

    @Test
    fun `space tab cr lf split hashtags`() {
        assertEquals(listOf("#a", "#c"), tags("#a\tb\n#c"))
        assertEquals(listOf("#a"), tags("#a\r\nb"))
        assertEquals(listOf("#a", "#b"), tags("#a #b"))
    }

    @Test
    fun `hashtag case is preserved`() {
        assertEquals(listOf("#Тег", "#тег"), tags("#Тег #тег"))
    }

    // --- метки -----------------------------------------------------------

    @Test
    fun `splits labels by four delimiters without trim`() {
        assertEquals(listOf("a", "b"), TextUtils.splitLabels("a b"))
        assertEquals(listOf("a", "b"), TextUtils.splitLabels("a  b"))
        assertEquals(listOf("a", "b", "c"), TextUtils.splitLabels("a\tb\r\nc"))
        assertEquals(listOf("\u2003a"), TextUtils.splitLabels("\u2003a"))
        assertEquals(listOf("\u000Ba"), TextUtils.splitLabels("\u000Ba"))
        assertTrue(TextUtils.splitLabels("   ").isEmpty())
        assertTrue(TextUtils.splitLabels("").isEmpty())
    }

    @Test
    fun `comma is not a label delimiter`() {
        assertEquals(listOf("a,b"), TextUtils.splitLabels("a,b"))
    }

    @Test
    fun `label query matches substring of whole extra1`() {
        assertTrue(TextUtils.matchesLabelQuery("abc def", "@bc d"))
        assertTrue(TextUtils.matchesLabelQuery("abc", "@BC"))
        assertFalse(TextUtils.matchesLabelQuery("abc def", "@abc x"))
        // Одиночный '@' — совпадает со всем, как на десктопе.
        assertTrue(TextUtils.matchesLabelQuery("abc", "@"))
        assertFalse(TextUtils.matchesLabelQuery("abc", "abc"))
    }

    // --- инлайн-чекбоксы -------------------------------------------------

    @Test
    fun `parses checkbox variants`() {
        assertEquals(false, TextUtils.parseInlineCheckboxAt("[ ] ", 0))
        assertEquals(true, TextUtils.parseInlineCheckboxAt("[X] ", 0))
        assertEquals(true, TextUtils.parseInlineCheckboxAt("[x] ", 0))
        assertNull(TextUtils.parseInlineCheckboxAt("[-] ", 0))
        assertNull(TextUtils.parseInlineCheckboxAt("[ ]", 0))
        assertNull(TextUtils.parseInlineCheckboxAt("[ ]a", 0))
        assertNull(TextUtils.parseInlineCheckboxAt(" [ ] ", 0))
        assertNull(TextUtils.parseInlineCheckboxAt("[ ] ", -1))
    }

    @Test
    fun `space-like set matches desktop exactly`() {
        assertNull(TextUtils.parseInlineCheckboxAt("[ ]\na", 0))
        assertNull(TextUtils.parseInlineCheckboxAt("[ ]\ra", 0))
        assertNull(TextUtils.parseInlineCheckboxAt("[ ]\u2001a", 0))
        assertEquals(true, TextUtils.parseInlineCheckboxAt("[X]\u00A0a", 0))
        assertEquals(false, TextUtils.parseInlineCheckboxAt("[ ]\u2003a", 0))
        assertEquals(false, TextUtils.parseInlineCheckboxAt("[ ]\u202Fa", 0))
    }

    @Test
    fun `toggle changes only the middle character`() {
        assertEquals("[X] a", TextUtils.toggleInlineCheckbox("[ ] a", 0))
        assertEquals("[ ] a", TextUtils.toggleInlineCheckbox("[X] a", 0))
        assertEquals("[ ] a", TextUtils.toggleInlineCheckbox("[x] a", 0))
        assertEquals(
            "[X] длинная строка #тег",
            TextUtils.toggleInlineCheckbox("[ ] длинная строка #тег", 0)
        )
        assertEquals("без изменений", TextUtils.toggleInlineCheckbox("без изменений", 0))
    }

    @Test
    fun `line starts split by newline only`() {
        assertEquals(listOf(0), TextUtils.lineStarts("[ ] a"))
        assertEquals(listOf(0, 6), TextUtils.lineStarts("[ ] a\nb"))
        assertEquals(emptyList<Int>(), TextUtils.lineStarts(""))
        // '\r' не является переносом строки и не начинает новую строку.
        assertEquals(listOf(0), TextUtils.lineStarts("[ ] a\rb"))
    }

    @Test
    fun `checkbox is recognized only at line start`() {
        val text = "текст [ ] не чекбокс"
        assertTrue(TextUtils.lineStarts(text).all { TextUtils.parseInlineCheckboxAt(text, it) == null })

        val multi = "[ ] первая\n[X] вторая"
        val starts = TextUtils.lineStarts(multi)
        assertEquals(false, TextUtils.parseInlineCheckboxAt(multi, starts[0]))
        assertEquals(true, TextUtils.parseInlineCheckboxAt(multi, starts[1]))
    }
}
