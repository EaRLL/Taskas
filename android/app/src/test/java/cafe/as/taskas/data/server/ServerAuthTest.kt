package cafe.`as`.taskas.data.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.Base64

/**
 * SRV-01: HTTP Basic для Taskas Server кодируется в UTF-8 (как сервер/десктоп),
 * а не в ISO-8859-1. Проверяем не-ASCII пароль.
 */
class ServerAuthTest {

    @Test
    fun `non ascii credentials use utf8 base64`() {
        val header = ServerAuth.basic("user", "пароль-π")

        assertEquals("Basic dXNlcjrQv9Cw0YDQvtC70Ywtz4A=", header)
        val decoded = String(
            Base64.getDecoder().decode(header.removePrefix("Basic ")),
            Charsets.UTF_8
        )
        assertEquals("user:пароль-π", decoded)
    }

    @Test
    fun `ascii credentials also work`() {
        assertEquals("Basic YWxpY2U6c2VjcmV0", ServerAuth.basic("alice", "secret"))
    }

    @Test
    fun `utf8 header differs from latin1 interpretation`() {
        val utf8 = ServerAuth.basic("user", "пароль")
        val latin1 = "Basic " + Base64.getEncoder()
            .encodeToString("user:пароль".toByteArray(Charsets.ISO_8859_1))
        assertNotEquals(utf8, latin1)
    }
}
