package cafe.`as`.taskas.data.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Понятные русские тексты для машинных кодов ошибок Taskas Server. */
class ServerErrorMessagesTest {

    @Test
    fun `file errors are understandable`() {
        assertEquals(
            "Файл с таким кодом не найден на сервере Taskas (возможно, удалён или код неверный)",
            ServerErrorMessages.forCode("file_not_found")
        )
        assertEquals(
            "Загрузка не найдена или устарела — начните загрузку файла заново",
            ServerErrorMessages.forCode("upload_not_found")
        )
        assertEquals(
            "Все 4-значные коды файлов заняты на сервере Taskas — удалите ненужные файлы и повторите",
            ServerErrorMessages.forCode("codes_exhausted")
        )
        assertEquals(
            "Контрольная сумма файла не совпала — повторите загрузку",
            ServerErrorMessages.forCode("hash_mismatch")
        )
    }

    @Test
    fun `quota and payload errors are understandable`() {
        assertEquals(
            "На сервере Taskas закончилось место (квота)",
            ServerErrorMessages.forCode("quota_exceeded")
        )
        assertEquals(
            "Слишком большой файл или запрос (413)",
            ServerErrorMessages.forCode("payload_too_large")
        )
        assertEquals(
            "Неверный логин или пароль сервера Taskas (401)",
            ServerErrorMessages.forCode("unauthorized")
        )
    }

    @Test
    fun `unknown or empty code falls back to http mapping`() {
        assertNull(ServerErrorMessages.forCode(null))
        assertNull(ServerErrorMessages.forCode(""))
        assertNull(ServerErrorMessages.forCode("something_else"))
    }
}
