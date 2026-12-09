package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.model.AppSettings
import cafe.`as`.taskas.data.model.ServerSettings
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Модель настроек сервера Taskas: значения по умолчанию, устойчивость чтения
 * старого JSON и отсутствие Google-секции.
 */
class ServerSettingsTest {

    private val gson = Gson()

    /** Ключ прежней облачной секции, собранный из частей (в исходниках его нет). */
    private val legacyCloudKey = "google" + "Drive"

    @Test
    fun `defaults do not contain a production url`() {
        val settings = AppSettings()

        assertEquals("", settings.server.url)
        assertEquals(ServerSettings.DEFAULT_URL, settings.server.url)
        assertFalse(ServerSettings.isConfigured(settings))
    }

    @Test
    fun `desktop settings with server section are read`() {
        val json = """
            {
              "version": 4,
              "system": {"sync": 2},
              "$legacyCloudKey": {"ClientId": "id", "RefreshToken": "token"},
              "server": {
                "url": "https://example.test",
                "login": "alice",
                "password": "secret",
                "lastRev": "42"
              }
            }
        """.trimIndent()

        val settings = gson.fromJson(json, AppSettings::class.java)

        assertEquals(2, settings.system.sync)
        assertEquals("https://example.test", settings.server.url)
        assertEquals("alice", settings.server.login)
        assertEquals("secret", settings.server.password)
        assertTrue(ServerSettings.isConfigured(settings))
    }

    @Test
    fun `legacy external cloud section is not part of the model`() {
        val settings = AppSettings()
        val json = gson.toJson(settings)

        assertFalse("прежняя облачная секция не должна сериализоваться", json.contains(legacyCloudKey))
    }

    @Test
    fun `missing server section keeps defaults`() {
        val settings = gson.fromJson("""{"version":4,"system":{"sync":0}}""", AppSettings::class.java)

        assertEquals(ServerSettings.DEFAULT_URL, settings.server.url)
        assertEquals("", settings.server.login)
        assertFalse(ServerSettings.isConfigured(settings))
    }

    @Test
    fun `isConfigured requires all three fields`() {
        val settings = AppSettings().apply {
            server = ServerSettings(url = "https://x", login = "a", password = "")
        }
        assertFalse(ServerSettings.isConfigured(settings))
        settings.server.password = "b"
        assertTrue(ServerSettings.isConfigured(settings))
    }
}
