package cafe.`as`.taskas.data.local

import android.content.Context
import android.util.Log
import cafe.`as`.taskas.data.model.AppSettings

/**
 * Явный результат чтения локального хранилища.
 *
 * [Success.empty] отличает реально пустое хранилище (первый запуск, нет записей)
 * от [Failure] — ошибки чтения SQLite. Поверх [Failure] нельзя ни строить
 * полный снимок, ни создавать надгробия, ни перезаписывать настройки.
 */
sealed interface LoadResult<out T> {
    /** Данные прочитаны; [empty] = true, если хранилище действительно пустое. */
    data class Success<T>(val value: T, val empty: Boolean = false) : LoadResult<T>

    /** Прочитать не удалось: это не «нет данных». */
    data class Failure(val error: Throwable) : LoadResult<Nothing>
}

/** Ошибка чтения локального хранилища (для sync/операций, которым нужен throw). */
internal class LocalStorageReadException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

/**
 * Разрешение на замену полного снимка.
 *
 * Полный снимок (UI или `saveFromSync`) может превращать отсутствующие строки
 * в надгробия только если чтение подтверждено успешным и замена запрошена
 * явно. Пустой успешный снимок допустим (реально пустая БД), ошибка — нет.
 */
internal object SnapshotSavePolicy {
    fun mayReplaceSnapshot(load: LoadResult<*>, replaceAllRequested: Boolean): Boolean =
        replaceAllRequested && load is LoadResult.Success
}

/**
 * Настройки приложения в таблице `settings(key, value)` SQLite.
 *
 * Таблица — единственный источник истины: PIN-поля и серверные креды
 * хранятся как есть.
 */
object SettingsStore {

    private const val TAG = "SettingsStore"

    private fun db(context: Context): TaskasDatabase = TaskasDatabase.get(context)

    /**
     * Прочитать настройки с явным различением «нет строк» и ошибки.
     *
     * Пустая таблица — валидный первый запуск: [LoadResult.Success] с
     * `empty = true` и значениями по умолчанию. Исключение чтения —
     * [LoadResult.Failure]: вызывающий не должен ни сохранять дефолты, ни
     * решать, что PIN не задан.
     */
    fun loadResult(context: Context): LoadResult<AppSettings> = try {
        val rows = SettingsDao(db(context).readableDatabase).loadAll()
        LoadResult.Success(SettingsCodec.fromMap(rows), empty = rows.isEmpty())
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать настройки из SQLite", e)
        LoadResult.Failure(e)
    }

    /**
     * Совместимое чтение для read-only экранов: при ошибке возвращает значения
     * по умолчанию. Для PIN, сохранения настроек и любых решений о записи
     * использовать только [loadResult].
     */
    fun load(context: Context): AppSettings = when (val result = loadResult(context)) {
        is LoadResult.Success -> result.value
        is LoadResult.Failure -> AppSettings()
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
