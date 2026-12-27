package cafe.`as`.taskas.data.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Отпечаток владельца серверных данных (F-07): нормализация URL/логина та же,
 * что в Windows; регистр хоста и ASCII-логина не создаёт «другого аккаунта».
 */
class ServerOwnerTest {

    @Test
    fun `owner key ignores case of scheme host and ascii login`() {
        val a = ServerOwner.key("https://Host.Example/Taskas", "Alice")
        val b = ServerOwner.key("  HTTPS://host.example/Taskas  ", " alice ")

        assertEquals(a, b)
        assertEquals(64, a.length)
    }

    @Test
    fun `owner key keeps path case and distinguishes different owners`() {
        assertNotEquals(
            ServerOwner.key("https://host.example/Taskas", "alice"),
            ServerOwner.key("https://host.example/taskas", "alice")
        )
        assertNotEquals(
            ServerOwner.key("https://host.example/Taskas", "alice"),
            ServerOwner.key("https://host.example/Taskas", "bob")
        )
        assertNotEquals(
            ServerOwner.key("https://host.example/Taskas", "alice"),
            ServerOwner.key("https://other.example/Taskas", "alice")
        )
        assertNotEquals(
            ServerOwner.key("https://host.example/Taskas", "alice"),
            ServerOwner.key("https://host.example:8443/Taskas", "alice")
        )
    }

    @Test
    fun `trailing slashes and whitespace are normalized`() {
        assertEquals(
            ServerOwner.key("https://host.example/Taskas/", "alice"),
            ServerOwner.key("https://host.example/Taskas", "alice")
        )
        assertEquals(
            ServerOwner.key("https://host.example", "alice"),
            ServerOwner.key("https://host.example/", "alice")
        )
        assertEquals(
            "https://host.example:8443/Taskas?x=1",
            ServerOwner.normalizeUrl(" HTTPS://Host.Example:8443/Taskas?x=1/ ")
        )
    }

    @Test
    fun `login normalization lowercases ASCII only like Windows`() {
        assertEquals("alice", ServerOwner.normalizeLogin("  Alice "))
        assertEquals("Алиса", ServerOwner.normalizeLogin("Алиса"))
    }

    @Test
    fun `ServerSyncManager ownerKey delegates to ServerOwner`() {
        val config = ServerConfig("HTTPS://Host.Example/Taskas/", "Alice", "secret")

        assertEquals(
            ServerOwner.key("HTTPS://Host.Example/Taskas/", "Alice"),
            ServerSyncManager.ownerKey(config)
        )
    }
}
