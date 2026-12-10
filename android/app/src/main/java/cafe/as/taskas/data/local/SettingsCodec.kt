package cafe.`as`.taskas.data.local

import cafe.`as`.taskas.data.model.AppSettings
import cafe.`as`.taskas.data.model.MarkdownSettings
import cafe.`as`.taskas.data.model.ServerSettings
import cafe.`as`.taskas.data.model.SystemSettings

/**
 * Преобразование [AppSettings] в плоскую таблицу `settings(key, value)` и
 * обратно. Чистый Kotlin — покрыт JVM-тестами.
 *
 * Ключи, которых нет в таблице, получают значения по умолчанию; лишние ключи
 * игнорируются. `server.lastRev` здесь не хранится: базовая ревизия лежит в
 * `sync_state.base_rev`.
 */
object SettingsCodec {

    // ---- ключи таблицы settings ----
    const val KEY_AUTO_SAVE_MINUTES = "system.autoSaveMinutes"
    const val KEY_HIDE_COMPLETED = "system.hideCompleted"
    const val KEY_SAVE_ON_EXIT = "system.saveOnExit"
    const val KEY_PIN_HASH = "system.pinHash"
    const val KEY_PIN_SALT = "system.pinSalt"
    const val KEY_PIN_ITERATIONS = "system.pinIterations"
    const val KEY_PIN_FAILED_ATTEMPTS = "system.pinFailedAttempts"
    const val KEY_PIN_LOCKED_UNTIL_MS = "system.pinLockedUntilMs"
    const val KEY_PIN_LENGTH = "system.pinLength"
    const val KEY_NOTIFICATIONS_ENABLED = "system.notificationsEnabled"
    const val KEY_NOTIFICATION_INTERVAL_HOURS = "system.notificationIntervalHours"
    const val KEY_NOTIFICATION_ALWAYS = "system.notificationAlways"
    const val KEY_NOTIFICATION_START_MINUTES = "system.notificationStartMinutes"
    const val KEY_NOTIFICATION_END_MINUTES = "system.notificationEndMinutes"
    const val KEY_THEME = "system.theme"
    const val KEY_AUTO_SYNC_ON_START = "system.autoSyncOnStart"
    const val KEY_ASSISTANT_ENABLED = "system.assistantEnabled"
    const val KEY_SYNC = "system.sync"

    const val KEY_SERVER_URL = "server.url"
    const val KEY_SERVER_LOGIN = "server.login"
    const val KEY_SERVER_PASSWORD = "server.password"

    const val KEY_MARKDOWN_CSS = "markdown.cssFiles"
    const val KEY_MARKDOWN_JS = "markdown.jsFiles"

    /** Режимы синхронизации: оффлайн и собственный сервер Taskas. */
    const val SYNC_OFFLINE = 0
    const val SYNC_SERVER = 2

    /** Привести режим к допустимому: всё, кроме [SYNC_SERVER], — оффлайн. */
    fun normalizeSync(value: Int): Int = if (value == SYNC_SERVER) SYNC_SERVER else SYNC_OFFLINE

    /** Нормализует пользовательский адрес: храним его без крайних пробелов. */
    fun normalizeServerUrl(raw: String): String = raw.trim()

    /** Полный снимок настроек для записи в таблицу. */
    fun toMap(settings: AppSettings): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        val system = settings.system
        map[KEY_AUTO_SAVE_MINUTES] = system.autoSaveMinutes.toString()
        map[KEY_HIDE_COMPLETED] = bool(system.hideCompleted)
        map[KEY_SAVE_ON_EXIT] = bool(system.saveOnExit)
        map[KEY_PIN_HASH] = system.pinHash
        map[KEY_PIN_SALT] = system.pinSalt
        map[KEY_PIN_ITERATIONS] = system.pinIterations.toString()
        map[KEY_PIN_FAILED_ATTEMPTS] = system.pinFailedAttempts.toString()
        map[KEY_PIN_LOCKED_UNTIL_MS] = system.pinLockedUntilMs.toString()
        map[KEY_PIN_LENGTH] = system.pinLength.toString()
        map[KEY_NOTIFICATIONS_ENABLED] = bool(system.notificationsEnabled)
        map[KEY_NOTIFICATION_INTERVAL_HOURS] = system.notificationIntervalHours.toString()
        map[KEY_NOTIFICATION_ALWAYS] = bool(system.notificationAlways)
        map[KEY_NOTIFICATION_START_MINUTES] = system.notificationStartMinutes.toString()
        map[KEY_NOTIFICATION_END_MINUTES] = system.notificationEndMinutes.toString()
        map[KEY_THEME] = system.theme
        map[KEY_AUTO_SYNC_ON_START] = bool(system.autoSyncOnStart)
        map[KEY_ASSISTANT_ENABLED] = bool(system.assistantEnabled)
        map[KEY_SYNC] = normalizeSync(system.sync).toString()
        map[KEY_SERVER_URL] = normalizeServerUrl(settings.server.url)
        map[KEY_SERVER_LOGIN] = settings.server.login
        map[KEY_SERVER_PASSWORD] = settings.server.password
        map[KEY_MARKDOWN_CSS] = settings.markdown.cssFiles
        map[KEY_MARKDOWN_JS] = settings.markdown.jsFiles
        return map
    }

    /** Собрать настройки из таблицы; отсутствующие ключи — значения по умолчанию. */
    fun fromMap(values: Map<String, String>): AppSettings {
        val defaults = AppSettings()
        val system = SystemSettings(
            autoSaveMinutes = int(values, KEY_AUTO_SAVE_MINUTES, defaults.system.autoSaveMinutes),
            hideCompleted = bool(values, KEY_HIDE_COMPLETED, defaults.system.hideCompleted),
            saveOnExit = bool(values, KEY_SAVE_ON_EXIT, defaults.system.saveOnExit),
            pinHash = str(values, KEY_PIN_HASH, defaults.system.pinHash),
            pinSalt = str(values, KEY_PIN_SALT, defaults.system.pinSalt),
            pinIterations = int(values, KEY_PIN_ITERATIONS, defaults.system.pinIterations),
            pinFailedAttempts = int(values, KEY_PIN_FAILED_ATTEMPTS, defaults.system.pinFailedAttempts),
            pinLockedUntilMs = long(values, KEY_PIN_LOCKED_UNTIL_MS, defaults.system.pinLockedUntilMs),
            pinLength = int(values, KEY_PIN_LENGTH, defaults.system.pinLength),
            notificationsEnabled = bool(
                values, KEY_NOTIFICATIONS_ENABLED, defaults.system.notificationsEnabled
            ),
            notificationIntervalHours = int(
                values, KEY_NOTIFICATION_INTERVAL_HOURS, defaults.system.notificationIntervalHours
            ),
            notificationAlways = bool(
                values, KEY_NOTIFICATION_ALWAYS, defaults.system.notificationAlways
            ),
            notificationStartMinutes = int(
                values, KEY_NOTIFICATION_START_MINUTES, defaults.system.notificationStartMinutes
            ),
            notificationEndMinutes = int(
                values, KEY_NOTIFICATION_END_MINUTES, defaults.system.notificationEndMinutes
            ),
            theme = str(values, KEY_THEME, defaults.system.theme),
            autoSyncOnStart = bool(values, KEY_AUTO_SYNC_ON_START, defaults.system.autoSyncOnStart),
            assistantEnabled = bool(values, KEY_ASSISTANT_ENABLED, defaults.system.assistantEnabled),
            sync = normalizeSync(int(values, KEY_SYNC, defaults.system.sync))
        )
        return AppSettings(
            system = system,
            markdown = MarkdownSettings(
                cssFiles = str(values, KEY_MARKDOWN_CSS, defaults.markdown.cssFiles),
                jsFiles = str(values, KEY_MARKDOWN_JS, defaults.markdown.jsFiles)
            ),
            server = ServerSettings(
                url = normalizeServerUrl(str(values, KEY_SERVER_URL, defaults.server.url)),
                login = str(values, KEY_SERVER_LOGIN, defaults.server.login),
                password = str(values, KEY_SERVER_PASSWORD, defaults.server.password)
            )
        )
    }

    // ------------------------------------------------------------------
    // Терпимые парсеры значений
    // ------------------------------------------------------------------

    private fun str(values: Map<String, String>, key: String, fallback: String): String =
        values[key] ?: fallback

    private fun int(values: Map<String, String>, key: String, fallback: Int): Int =
        values[key]?.trim()?.toIntOrNull() ?: fallback

    private fun long(values: Map<String, String>, key: String, fallback: Long): Long =
        values[key]?.trim()?.toLongOrNull() ?: fallback

    private fun bool(values: Map<String, String>, key: String, fallback: Boolean): Boolean {
        val raw = values[key]?.trim() ?: return fallback
        return when (raw.lowercase()) {
            "1", "true", "yes", "on" -> true
            "0", "false", "no", "off" -> false
            else -> fallback
        }
    }

    private fun bool(value: Boolean): String = if (value) "1" else "0"
}
