package cafe.`as`.taskas.data.model

import com.google.gson.annotations.SerializedName

/**
 * Настройки приложения.
 *
 * Это in-memory представление: значения читаются и пишутся построчно в
 * таблицу `settings` (`key`/`value`), см. `SettingsCodec`/`SettingsStore`.
 *
 * Синхронизация: оффлайн-режим (`sync = 0`) или собственный сервер Taskas
 * (`sync = 2`).
 */
data class AppSettings(
    @SerializedName("system") var system: SystemSettings = SystemSettings(),
    @SerializedName("markdown") var markdown: MarkdownSettings = MarkdownSettings(),
    /**
     * Собственный сервер Taskas (Taskas Server).
     *
     * `lastRev` здесь не хранится: базовая ревизия лежит в таблице
     * `sync_state` (`base_rev`). Пароль хранится целиком, как на десктопе
     * (решение владельца); в логи его выводить нельзя.
     */
    @SerializedName("server") var server: ServerSettings = ServerSettings()
)

data class SystemSettings(
    @SerializedName("autoSaveMinutes") var autoSaveMinutes: Int = 10,
    @SerializedName("hideCompleted") var hideCompleted: Boolean = false,
    @SerializedName("saveOnExit") var saveOnExit: Boolean = true,
    @SerializedName("pinHash") var pinHash: String = "",
    /**
     * Соль PBKDF2 для PIN, lowercase hex (16 байт = 32 символа).
     * Пустое или битое значение — неполные данные: вход по такому PIN невозможен.
     */
    @SerializedName("pinSalt") var pinSalt: String = "",
    /** Число итераций PBKDF2. Десктоп валидирует диапазон 10 000..10 000 000. */
    @SerializedName("pinIterations") var pinIterations: Int = 100_000,
    /** Счётчик неудачных вводов PIN. Ключ только Android — десктоп его игнорирует. */
    @SerializedName("pinFailedAttempts") var pinFailedAttempts: Int = 0,
    /** Конец блокировки ввода PIN, epoch ms (0 = не заблокировано). Только Android. */
    @SerializedName("pinLockedUntilMs") var pinLockedUntilMs: Long = 0L,
    /** Ожидаемая длина PIN (4..8); 0 = ещё не сохранена. Только Android. */
    @SerializedName("pinLength") var pinLength: Int = 0,
    /**
     * Напоминания о задачах на сегодня. По умолчанию выключены: на Android 13+
     * разрешение POST_NOTIFICATIONS спрашивается отдельно.
     */
    @SerializedName("notificationsEnabled") var notificationsEnabled: Boolean = false,
    /** Интервал напоминаний в часах. Допустимые значения: 1, 3, 6, 12 (иначе 3). */
    @SerializedName("notificationIntervalHours") var notificationIntervalHours: Int = 3,
    /** `true` — сетка каждые N часов от полуночи; `false` — окно [start; end]. */
    @SerializedName("notificationAlways") var notificationAlways: Boolean = true,
    /** Начало окна напоминаний, минуты от полуночи (480 = 08:00). */
    @SerializedName("notificationStartMinutes") var notificationStartMinutes: Int = 480,
    /** Конец окна напоминаний включительно, минуты от полуночи (1080 = 18:00). */
    @SerializedName("notificationEndMinutes") var notificationEndMinutes: Int = 1080,
    /** Имя темы оформления ("Dark", "Light", "Nord" или из config/themes). */
    @SerializedName("theme") var theme: String = "Dark",
    /**
     * Автоматически синхронизироваться при запуске приложения (один раз за
     * процесс, молча). Ручная кнопка и pull-to-refresh работают всегда.
     */
    @SerializedName("autoSyncOnStart") var autoSyncOnStart: Boolean = true,
    /**
     * Включает ИИ-помощника: кнопку микрофона, вкладку «ИИ-Помощник» и банк
     * шаблонов. Если выключено, голосовые функции и модель не используются.
     */
    @SerializedName("assistantEnabled") var assistantEnabled: Boolean = true,
    /**
     * Режим синхронизации:
     * - `0` — оффлайн (только локальная БД);
     * - `2` — собственный сервер Taskas.
     *
     * Других значений нет; прочие при чтении приводятся к `0`.
     */
    @SerializedName("sync") var sync: Int = 0
)

data class MarkdownSettings(
    @SerializedName("CssFiles") var cssFiles: String = "",
    @SerializedName("JsFiles") var jsFiles: String = ""
)

/**
 * Подключение к собственному серверу Taskas (Taskas Server).
 *
 * Пароль хранится целиком, как на десктопе (решение владельца). В логи его
 * выводить нельзя.
 */
data class ServerSettings(
    @SerializedName("url") var url: String = DEFAULT_URL,
    @SerializedName("login") var login: String = "",
    @SerializedName("password") var password: String = ""
) {
    companion object {
        /** Адрес сервера задаётся пользователем; боевой домен не зашит. */
        const val DEFAULT_URL = ""

        fun isConfigured(settings: AppSettings): Boolean =
            settings.server.url.isNotBlank() &&
                settings.server.login.isNotBlank() &&
                settings.server.password.isNotEmpty()
    }
}
