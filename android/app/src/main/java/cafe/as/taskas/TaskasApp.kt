package cafe.`as`.taskas

import android.app.Application
import android.util.Log
import cafe.`as`.taskas.data.local.TaskasDatabase

/**
 * Точка входа процесса.
 *
 * Локальные данные живут в SQLite (`filesDir/taskas.db`). Singleton БД
 * создаётся на старте, чтобы ошибки конфигурации были видны в logcat;
 * сам файл открывается лениво при первом обращении stores.
 */
class TaskasApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            TaskasDatabase.get(this)
        } catch (e: Exception) {
            // Приложение продолжает работать: stores откроют БД повторно и
            // сообщат об ошибке сами.
            Log.e("TaskasApp", "Не удалось инициализировать SQLite-БД", e)
            return
        }
        Log.i("TaskasApp", "SQLite готова")
    }
}
