package cafe.`as`.taskas.data.local

import cafe.`as`.taskas.data.model.AppSettings
import cafe.`as`.taskas.data.model.MarkdownSettings
import cafe.`as`.taskas.data.model.ServerSettings
import cafe.`as`.taskas.data.model.SystemSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Таблица `settings(key,value)`: полный round-trip и миграции значений. */
class SettingsCodecTest {

    @Test
    fun `default settings round trip through key value table`() {
        val defaults = AppSettings()
        val restored = SettingsCodec.fromMap(SettingsCodec.toMap(defaults))
        assertEquals(defaults, restored)
    }

    @Test
    fun `full settings including pin and server credentials round trip`() {
        val settings = AppSettings(
            system = SystemSettings(
                autoSaveMinutes = 25,
                hideCompleted = true,
                lanRemoteIp = "192.168.0.5",
                saveOnExit = false,
                pinHash = "ab".repeat(32),
                pinSalt = "cd".repeat(16),
                pinIterations = 250_000,
                pinFailedAttempts = 2,
                pinLockedUntilMs = 123456789L,
                pinLength = 6,
                notificationsEnabled = true,
                notificationIntervalHours = 6,
                notificationAlways = false,
                notificationStartMinutes = 540,
                notificationEndMinutes = 1020,
                theme = "Nord",
                autoSyncOnStart = false,
                assistantEnabled = false,
                sync = SettingsCodec.SYNC_SERVER
            ),
            markdown = MarkdownSettings(cssFiles = "a.css", jsFiles = "b.js"),
            server = ServerSettings(
                url = "https://example.test/taskas",
                login = "alice",
                password = "секрет"
            )
        )

        val map = SettingsCodec.toMap(settings)
        val restored = SettingsCodec.fromMap(map)

        assertEquals(settings, restored)
    }

    @Test
    fun `legacy google sync mode becomes offline`() {
        assertEquals(0, SettingsCodec.normalizeSync(1))
        assertEquals(0, SettingsCodec.normalizeSync(0))
        assertEquals(2, SettingsCodec.normalizeSync(2))
        assertEquals(0, SettingsCodec.normalizeSync(7))

        val restored = SettingsCodec.fromMap(
            mapOf(SettingsCodec.KEY_SYNC to "1")
        )
        assertEquals(0, restored.system.sync)

        val written = SettingsCodec.toMap(AppSettings().apply { system.sync = 1 })
        assertEquals("0", written[SettingsCodec.KEY_SYNC])
    }

    @Test
    fun `server url is trimmed without hardcoded hosts`() {
        assertEquals("https://example.test/taskas", SettingsCodec.normalizeServerUrl("  https://example.test/taskas  "))
        val restored = SettingsCodec.fromMap(
            mapOf(SettingsCodec.KEY_SERVER_URL to "https://example.test/taskas")
        )
        assertEquals("https://example.test/taskas", restored.server.url)
    }

    @Test
    fun `garbage numeric values fall back to defaults`() {
        val restored = SettingsCodec.fromMap(
            mapOf(
                SettingsCodec.KEY_PIN_ITERATIONS to "not-a-number",
                SettingsCodec.KEY_PIN_LOCKED_UNTIL_MS to "",
                SettingsCodec.KEY_SYNC to "abc",
                SettingsCodec.KEY_HIDE_COMPLETED to "maybe"
            )
        )
        assertEquals(AppSettings().system.pinIterations, restored.system.pinIterations)
        assertEquals(0L, restored.system.pinLockedUntilMs)
        assertEquals(0, restored.system.sync)
        assertFalse(restored.system.hideCompleted)
    }

    @Test
    fun `no external cloud keys are written`() {
        val map = SettingsCodec.toMap(AppSettings())
        assertFalse(map.keys.any { it.contains("google", ignoreCase = true) })
        assertFalse(map.values.any { it.contains("oauth", ignoreCase = true) })
        assertTrue(map.containsKey(SettingsCodec.KEY_PIN_HASH))
        assertTrue(map.containsKey(SettingsCodec.KEY_SERVER_URL))
        assertFalse(map.keys.any { it.contains("lastRev", ignoreCase = true) })
    }

    @Test
    fun `missing keys keep defaults`() {
        val restored = SettingsCodec.fromMap(emptyMap())
        assertEquals(AppSettings(), restored)
    }
}
