package cafe.`as`.taskas.data.local

import android.content.Context
import android.util.Log
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TasksFile
import cafe.`as`.taskas.data.model.Tombstone
import cafe.`as`.taskas.util.DateUtils

/**
 * Локальное хранилище задач — таблица `tasks` в SQLite (`filesDir/taskas.db`).
 *
 * Задачи и надгробия живут в одной таблице (`deleted = 1`), поэтому удаление
 * переживает синхронизацию. Запись всегда транзакционная; outbox-пометка
 * ставится в той же транзакции, что и сама задача.
 *
 * `save`/`saveWithDeleted` — путь пользовательских изменений (diff → outbox).
 * `saveFromSync` — сохранение результата синхронизации: outbox не трогаем,
 * иначе серверные данные считались бы локальными правками.
 */
object TasksStore {

    private const val TAG = "TasksStore"

    private fun db(context: Context): TaskasDatabase = TaskasDatabase.get(context)

    fun load(context: Context): TasksFile = try {
        TaskDao(db(context).readableDatabase).loadSnapshot()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать задачи из SQLite", e)
        TasksFile()
    }

    fun loadTasks(context: Context): List<Task> = try {
        TaskDao(db(context).readableDatabase).loadTasks()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать задачи из SQLite", e)
        emptyList()
    }

    fun loadDeleted(context: Context): List<Tombstone> = try {
        TaskDao(db(context).readableDatabase).loadTombstones()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать надгробия задач", e)
        emptyList()
    }

    /** Сохранить задачи, сохранив текущие надгробия. */
    fun save(context: Context, tasks: List<Task>, lastModified: String): Boolean =
        LocalWriteTracker.withLock {
            saveWithDeleted(context, tasks, loadDeleted(context), lastModified)
        }

    /** Сохранить задачи вместе с надгробиями (удаление/синхронизация). */
    fun saveWithDeleted(
        context: Context,
        tasks: List<Task>,
        deleted: List<Tombstone>,
        lastModified: String
    ): Boolean = write(context, tasks, deleted, lastModified, enqueue = true)

    /** Сохранение результата синка: без outbox-пометок. */
    internal fun saveFromSync(
        context: Context,
        tasks: List<Task>,
        deleted: List<Tombstone>
    ): Boolean = write(context, tasks, deleted, DateUtils.nowTimestamp(), enqueue = false)

    private fun write(
        context: Context,
        tasks: List<Task>,
        deleted: List<Tombstone>,
        lastModified: String,
        enqueue: Boolean
    ): Boolean = LocalWriteTracker.withLock {
        val ok = try {
            db(context).transaction { database ->
                TaskDao(database).save(tasks, deleted, lastModified, enqueue)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось записать задачи в SQLite", e)
            false
        }
        if (ok) LocalWriteTracker.bump()
        ok
    }
}
