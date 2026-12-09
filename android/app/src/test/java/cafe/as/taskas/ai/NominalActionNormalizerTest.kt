package cafe.`as`.taskas.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NominalActionNormalizerTest {

    @Test
    fun `project change becomes an infinitive action`() {
        assertEquals(
            "Изменить проект",
            NominalActionNormalizer.normalize("Об изменении проекта")
        )
        assertEquals(
            "Изменить проект",
            NominalActionNormalizer.normalize("об изменении проекта")
        )
    }

    @Test
    fun `phone call keeps the dative person`() {
        assertEquals(
            "Позвонить Петрову",
            NominalActionNormalizer.normalize("О звонке Петрову")
        )
    }

    @Test
    fun `trip and purchase are normalized`() {
        assertEquals(
            "Съездить в Москву",
            NominalActionNormalizer.normalize("О поездке в Москву")
        )
        assertEquals(
            "Купить хлеб",
            NominalActionNormalizer.normalize("О покупке хлеба")
        )
        assertEquals(
            "Оплатить счёт",
            NominalActionNormalizer.normalize("Об оплате счёта")
        )
    }

    @Test
    fun `plain infinitive is left untouched`() {
        assertNull(NominalActionNormalizer.normalize("Сходить в магазин"))
        assertNull(NominalActionNormalizer.normalize("Позвонить Петрову"))
    }
}
