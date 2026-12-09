package cafe.`as`.taskas

import android.app.Application
import android.util.Log
import cafe.`as`.taskas.data.local.MigrationState
import cafe.`as`.taskas.data.local.TaskasDatabase

/**
 * Точка входа процесса.
 *
 * Локальные данные живут в SQLite (`filesDir/taskas.db`). При первом запуске
 * после обновления здесь же выполняется одноразовая миграция из старых
 * `tasks_local.json` / `notes_local.json` / `settings.json` — до того, как
 * любой экран успеет открыть БД.
 */
class TaskasApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            TaskasDatabase.ensureReady(this)
        } catch (e: Exception) {
            // Мигратор сам логирует и оставляет JSON; приложение продолжает
            // работать на пустой/уже созданной БД.
            Log.e("TaskasApp", "Не удалось подготовить SQLite-БД", e)
        }
        Log.i(
            "TaskasApp",
            "SQLite готова; миграция: ${MigrationState.message ?: "не требовалась"}"
        )
    }
}
