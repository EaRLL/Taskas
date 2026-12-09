package cafe.`as`.taskas.data.local

import android.content.Context
import android.util.Log
import cafe.`as`.taskas.data.model.AppSettings
import cafe.`as`.taskas.data.model.ServerSettings

/**
 * Настройки приложения в таблице `settings(key, value)` SQLite.
 *
 * `settings.json` больше не читается и не пишется: миграция переносит старый
 * файл в таблицу один раз (см. `LegacyMigrator`), после чего единственный
 * источник истины — БД. PIN-поля и серверные креды переносятся как есть.
 */
object SettingsStore {

    private const val TAG = "SettingsStore"

    private fun db(context: Context): TaskasDatabase = TaskasDatabase.get(context)

    /** Прочитать настройки. Нет строк/ошибка — значения по умолчанию. */
    fun load(context: Context): AppSettings = try {
        SettingsCodec.fromMap(SettingsDao(db(context).readableDatabase).loadAll())
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать настройки из SQLite", e)
        AppSettings()
    }

    /** Полностью перезаписать таблицу настроек (одна транзакция). */
    fun save(context: Context, settings: AppSettings): Boolean {
        return try {
            val map = SettingsCodec.toMap(settings)
            db(context).transaction { database ->
                SettingsDao(database).replaceAll(map)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось сохранить настройки в SQLite", e)
            false
        }
    }

    /** Есть ли уже сохранённые настройки (используется диагностикой/тестами). */
    fun exists(context: Context): Boolean = try {
        SettingsDao(db(context).readableDatabase).count() > 0
    } catch (e: Exception) {
        false
    }

    /**
     * Сменить адрес/логин сервера — это потенциально другой аккаунт:
     * сбрасываем base_rev, чтобы следующий синк сделал полную сверку.
     */
    fun resetServerIdentity(context: Context) {
        SyncStateStore.resetBaseRev(context)
    }

    /** Удобный хелпер: режим синхронизации только 0/2 (1 → 0). */
    fun syncMode(settings: AppSettings): Int = SettingsCodec.normalizeSync(settings.system.sync)

    fun isServerConfigured(settings: AppSettings): Boolean =
        ServerSettings.isConfigured(settings)
}
