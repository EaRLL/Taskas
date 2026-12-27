package cafe.`as`.taskas.data.server

import android.content.Context
import android.util.Log
import cafe.`as`.taskas.data.local.LocalWriteTracker
import cafe.`as`.taskas.data.local.NoteFoldersStore
import cafe.`as`.taskas.data.local.NotesStore
import cafe.`as`.taskas.data.local.Outbox
import cafe.`as`.taskas.data.local.SqliteOutbox
import cafe.`as`.taskas.data.local.SyncStateStore
import cafe.`as`.taskas.data.local.TaskasDatabase
import cafe.`as`.taskas.data.local.TasksStore
import cafe.`as`.taskas.data.model.AppSettings
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.ServerSettings
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Точка входа серверной синхронизации для Android-слоя.
 *
 * Связывает чистый [ServerSyncSession] с локальной SQLite-БД
 * (`tasks`, `notes`, `note_texts`, `note_folders`, `sync_state`, `outbox`).
 * Сетевые вызовы выполняются с IO-диспетчера вызывающей стороны; Android-обёртка
 * только блокирует одновременный запуск двух синхронизаций.
 */
object ServerSyncManager {

    private const val TAG = "ServerSyncManager"

    private val running = AtomicBoolean(false)

    fun isConfigured(settings: AppSettings): Boolean = ServerSettings.isConfigured(settings)

    fun configOf(settings: AppSettings): ServerConfig = ServerConfig(
        baseUrl = settings.server.url,
        login = settings.server.login,
        password = settings.server.password
    )

    /**
     * Выполнить цикл pull→push. Возвращает результат для UI; при ошибке
     * `ok = false` и русский текст в [ServerSyncSession.Outcome.message].
     */
    suspend fun sync(
        context: Context,
        settings: AppSettings,
        zone: ZoneId = ZoneId.systemDefault()
    ): ServerSyncSession.Outcome {
        if (!running.compareAndSet(false, true)) {
            return ServerSyncSession.Outcome(false, "Синхронизация уже выполняется")
        }
        try {
            if (!isConfigured(settings)) {
                return ServerSyncSession.Outcome(
                    false,
                    "Сервер Taskas: укажите адрес, логин и пароль в настройках"
                )
            }
            val config = configOf(settings)
            val owner = ownerKey(config)
            val previousOwner = SyncStateStore.getOwner(context)
            if (previousOwner.isNotBlank() && previousOwner != owner) {
                return ServerSyncSession.Outcome(false, "Сменился аккаунт: локальные данные изолированы; выберите профиль данных")
            }
            // Первый синк на этом устройстве (base_rev ещё не известен):
            // один раз помещаем всё локальное в outbox. Флаг в sync_state
            // гарантирует, что это не повторится на каждом запуске.
            if (SyncStateStore.getBaseRev(context).isBlank() &&
                !SyncStateStore.isInitialPushQueued(context)
            ) {
                markAllLocalDirty(context)
                SyncStateStore.markInitialPushQueued(context)
            }
            val database = TaskasDatabase.get(context)
            val session = ServerSyncSession(
                api = ServerClient(config),
                local = AndroidLocalState(context),
                outbox = SqliteOutbox(database),
                zone = zone
            )
            val outcome = session.run()
            // Владелец фиксируется только после успешной аутентификации/цикла.
            if (outcome.ok && previousOwner.isBlank()) {
                SyncStateStore.setOwner(context, owner)
            }
            return outcome
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ServerException) {
            return ServerSyncSession.Outcome(false, e.message)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка синхронизации", e)
            return ServerSyncSession.Outcome(
                false,
                "Ошибка синхронизации с сервером Taskas: ${e.message ?: "неизвестная ошибка"}"
            )
        } finally {
            running.set(false)
        }
    }

    internal fun ownerKey(config: ServerConfig): String = ServerOwner.key(config.baseUrl, config.login)

    /** Пометить всё локальное к отправке (смена режима/первый синк). */
    fun markAllLocalDirty(context: Context) {
        val tasks = TasksStore.load(context)
        val notes = NotesStore.load(context)
        val folders = NoteFoldersStore.loadFolders(context)
        val deletedFolders = NoteFoldersStore.loadDeleted(context)
        val seeds = Outbox.seedsOf(
            tasks = tasks.tasks,
            deletedTasks = tasks.deleted,
            notes = notes.notes,
            deletedNotes = notes.deleted,
            folders = folders,
            deletedFolders = deletedFolders
        )
        SqliteOutbox(TaskasDatabase.get(context)).markAll(seeds)
    }

    /** Сбросить outbox (например, при уходе с серверного режима). */
    fun clearDirty(context: Context) {
        SqliteOutbox(TaskasDatabase.get(context)).clear()
        SyncStateStore.resetInitialPushQueued(context)
    }

    private class AndroidLocalState(private val context: Context) :
        ServerSyncSession.LocalStatePort {

        override fun loadTasks(): List<Task> = TasksStore.loadTasks(context)

        override fun loadTaskTombstones(): List<Tombstone> = TasksStore.loadDeleted(context)

        override fun loadNotes(): List<Note> = NotesStore.loadNotes(context)

        override fun loadNoteTombstones(): List<Tombstone> = NotesStore.loadDeleted(context)

        override fun loadNoteFolders(): List<NoteFolder> = NoteFoldersStore.loadFolders(context)

        override fun loadNoteFolderTombstones(): List<Tombstone> =
            NoteFoldersStore.loadDeleted(context)

        override fun saveTasks(tasks: List<Task>, deleted: List<Tombstone>): Boolean =
            TasksStore.saveFromSync(context, tasks, deleted)

        override fun saveNotes(notes: List<Note>, deleted: List<Tombstone>): Boolean =
            NotesStore.saveFromSync(context, notes, deleted)

        override fun saveNoteFolders(
            folders: List<NoteFolder>,
            deleted: List<Tombstone>
        ): Boolean = NoteFoldersStore.saveFromSync(context, folders, deleted)

        override fun getLastRev(): String = SyncStateStore.getBaseRev(context)

        override fun localRevision(): Long = LocalWriteTracker.current()

        override fun <T> withLocalWriteLock(block: () -> T): T =
            LocalWriteTracker.withLock(block)

        override fun setLastRev(rev: Long) {
            SyncStateStore.setBaseRev(context, rev)
        }
    }
}
