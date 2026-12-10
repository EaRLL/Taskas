package cafe.`as`.taskas.data.local

import android.content.Context
import android.util.Log
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TasksFile
import cafe.`as`.taskas.data.model.Tombstone

/**
 * Локальное хранилище задач — таблица `tasks` в SQLite (`filesDir/taskas.db`).
 *
 * Задачи и надгробия живут в одной таблице (`deleted = 1`), поэтому удаление
 * переживает синхронизацию. Запись всегда транзакционная; outbox-пометка
 * ставится в той же транзакции, что и сама задача.
 *
 * [loadResult] отличает реально пустой снимок от ошибки чтения. Второе —
 * не повод сохранять полный снимок: [saveWithDeleted] с `replaceAll = true`
 * вызывается только после успешного чтения и явного решения о замене.
 * `load`/`loadTasks`/`loadDeleted` без Result сохранены для совместимости;
 * `loadTasks`/`loadDeleted` при ошибке бросают [LocalStorageReadException],
 * чтобы sync не принял ошибку за пустое состояние.
 */
object TasksStore {

    private const val TAG = "TasksStore"

    private fun db(context: Context): TaskasDatabase = TaskasDatabase.get(context)

    /** Прочитать снимок с явным различением пусто/ошибка. */
    fun loadResult(context: Context): LoadResult<TasksFile> = try {
        val file = TaskDao(db(context).readableDatabase).loadSnapshot()
        LoadResult.Success(file, empty = file.tasks.isEmpty() && file.deleted.isEmpty())
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать задачи из SQLite", e)
        LoadResult.Failure(e)
    }

    /**
     * Совместимое чтение для read-only UI: при ошибке возвращает пустой снимок.
     * Для сохранения/удаления использовать [loadResult] и не писать поверх Failure.
     */
    fun load(context: Context): TasksFile = when (val result = loadResult(context)) {
        is LoadResult.Success -> result.value
        is LoadResult.Failure -> TasksFile()
    }

    /** Строгое чтение для sync: ошибка чтения не выглядит как пустой список. */
    fun loadTasks(context: Context): List<Task> = try {
        TaskDao(db(context).readableDatabase).loadTasks()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать задачи из SQLite", e)
        throw LocalStorageReadException("Не удалось прочитать задачи из SQLite", e)
    }

    /** Строгое чтение надгробий для sync: ошибка не превращается в пустой список. */
    fun loadDeleted(context: Context): List<Tombstone> = try {
        TaskDao(db(context).readableDatabase).loadTombstones()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать надгробия задач", e)
        throw LocalStorageReadException("Не удалось прочитать надгробия задач", e)
    }

    /** Сохранить задачи, сохранив текущие надгробия. */
    fun save(context: Context, tasks: List<Task>): Boolean =
        LocalWriteTracker.withLock {
            saveWithDeleted(context, tasks, loadDeleted(context))
        }

    /**
     * Сохранить задачи вместе с надгробиями (удаление/синхронизация).
     * Без `replaceAll` отсутствующие в снимке строки не трогаются: неполный
     * снимок после ошибки чтения не должен создавать надгробия.
     */
    fun saveWithDeleted(
        context: Context,
        tasks: List<Task>,
        deleted: List<Tombstone>
    ): Boolean = saveWithDeleted(context, tasks, deleted, replaceAll = false)

    /**
     * @param replaceAll `true` — снимок подтверждён как полный и может
     *   превращать отсутствующие строки в надгробия. Вызывать только после
     *   успешного [loadResult] или из sync после строгого чтения.
     */
    fun saveWithDeleted(
        context: Context,
        tasks: List<Task>,
        deleted: List<Tombstone>,
        replaceAll: Boolean
    ): Boolean = write(context, tasks, deleted, replaceAll, enqueue = true)

    /**
     * Сохранение результата синка: без outbox-пометок.
     * Явный `replaceAll = true`: sync всегда пишет полный снимок, но только
     * после того, как строгие `loadTasks`/`loadDeleted` не бросили исключение.
     */
    internal fun saveFromSync(
        context: Context,
        tasks: List<Task>,
        deleted: List<Tombstone>
    ): Boolean = write(context, tasks, deleted, replaceAll = true, enqueue = false)

    private fun write(
        context: Context,
        tasks: List<Task>,
        deleted: List<Tombstone>,
        replaceAll: Boolean,
        enqueue: Boolean
    ): Boolean = LocalWriteTracker.withLock {
        val ok = try {
            db(context).transaction { database ->
                TaskDao(database).save(tasks, deleted, enqueue, replaceAll)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось записать задачи в SQLite", e)
            false
        }
        if (ok) LocalWriteTracker.bump()
        ok
    }
}
