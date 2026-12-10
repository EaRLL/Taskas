package cafe.`as`.taskas.data.local

import android.content.Context
import android.util.Log
import cafe.`as`.taskas.data.model.AppSettings

/**
 * Настройки приложения в таблице `settings(key, value)` SQLite.
 *
 * Таблица — единственный источник истины: PIN-поля и серверные креды
 * хранятся как есть.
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
}
