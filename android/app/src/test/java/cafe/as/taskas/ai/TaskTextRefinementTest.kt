package cafe.`as`.taskas.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTextRefinementTest {

    @Test
    fun `clean model text is accepted`() {
        assertTrue(
            TaskTextRefinement.isAcceptable(
                candidate = "Сходить в хозяйственный магазин",
                raw = "Поставь задачу на эту пятницу, что бы я сходил в хозяйственный магазин",
                draft = "Сходить в хозяйственный магазин"
            )
        )
        assertTrue(
            TaskTextRefinement.isAcceptable(
                candidate = "Позвонить Петрову",
                raw = "Напомни в четверг о звонке Петрову",
                draft = "О звонке Петрову"
            )
        )
    }

    @Test
    fun `raw phrase returned by model is rejected`() {
        assertFalse(
            TaskTextRefinement.isAcceptable(
                candidate = "Поставь задачу на эту пятницу, что бы я сходил в магазин",
                raw = "Поставь задачу на эту пятницу, что бы я сходил в магазин",
                draft = "Сходить в магазин"
            )
        )
        assertFalse(
            TaskTextRefinement.isAcceptable(
                candidate = "Добавь задачу на завтра, что бы я сходил в магазин",
                raw = "Добавь задачу на завтра, что бы я сходил в магазин",
                draft = "Сходить в магазин"
            )
        )
    }

    @Test
    fun `prompt example leaked into answer is rejected`() {
        assertFalse(
            TaskTextRefinement.isAcceptable(
                candidate = "Проверить текст рукописи",
                raw = "Добавь задачу на завтра, что бы я сходил в магазин",
                draft = "Сходить в магазин"
            )
        )
        assertFalse(
            TaskTextRefinement.isAcceptable(
                candidate = "Сходить на почту в 15:30",
                raw = "Напомни в четверг о звонке Петрову",
                draft = "О звонке Петрову"
            )
        )
        // Пример «хозяйственный магазин» не должен дописывать лишнее слово
        // в короткую фразу «сходить в магазин».
        assertFalse(
            TaskTextRefinement.isAcceptable(
                candidate = "Сходить в хозяйственный магазин",
                raw = "Добавь задачу на завтра, что бы я сходил в магазин",
                draft = "Сходить в магазин"
            )
        )
    }

    @Test
    fun `word roots handle russian inflections`() {
        assertTrue(TaskTextRefinement.sharesWords("Позвонить Петрову", "о звонке Петров"))
        assertTrue(TaskTextRefinement.sharesWords("Сходить в магазин", "сходил в магазине"))
        assertFalse(TaskTextRefinement.sharesWords("Проверить текст", "купить молоко"))
    }

    @Test
    fun `nominal action must match the same verb`() {
        assertTrue(
            TaskTextRefinement.isAcceptable(
                candidate = "Изменить проект",
                raw = "Завтра напомни мне об изменении проекта",
                draft = "Об изменении проекта"
            )
        )
        assertFalse(
            TaskTextRefinement.isAcceptable(
                candidate = "Проверить проект",
                raw = "Завтра напомни мне об изменении проекта",
                draft = "Об изменении проекта"
            )
        )
        assertTrue(
            TaskTextRefinement.isAcceptable(
                candidate = "Позвонить Петрову",
                raw = "Напомни в четверг о звонке Петрову",
                draft = "О звонке Петрову"
            )
        )
    }
}
