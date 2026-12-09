package cafe.`as`.taskas.data.local

import android.content.Context
import android.util.Log
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Tombstone
import cafe.`as`.taskas.util.DateUtils

/**
 * Локальное хранилище папок заметок (`note_folders`).
 *
 * Android-UI папки пока не показывает, но данные обязаны переживать
 * синхронизацию: иначе правка заметки на телефоне теряла бы папку.
 */
object NoteFoldersStore {

    private const val TAG = "NoteFoldersStore"

    private fun db(context: Context): TaskasDatabase = TaskasDatabase.get(context)

    fun loadFolders(context: Context): List<NoteFolder> = try {
        NoteFolderDao(db(context).readableDatabase).loadFolders()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать папки заметок", e)
        emptyList()
    }

    fun loadDeleted(context: Context): List<Tombstone> = try {
        NoteFolderDao(db(context).readableDatabase).loadTombstones()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать надгробия папок", e)
        emptyList()
    }

    fun saveWithDeleted(
        context: Context,
        folders: List<NoteFolder>,
        deleted: List<Tombstone>
    ): Boolean = write(context, folders, deleted, enqueue = true)

    internal fun saveFromSync(
        context: Context,
        folders: List<NoteFolder>,
        deleted: List<Tombstone>
    ): Boolean = write(context, folders, deleted, enqueue = false)

    fun upsert(context: Context, folder: NoteFolder): Boolean {
        if (folder.id.isBlank()) return false
        return LocalWriteTracker.withLock {
            val ok = try {
                db(context).transaction { database ->
                    NoteFolderDao(database).upsert(folder, enqueue = true)
                    true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Не удалось сохранить папку заметок", e)
                false
            }
            if (ok) LocalWriteTracker.bump()
            ok
        }
    }

    fun markDeleted(context: Context, id: String): Boolean {
        if (id.isBlank()) return false
        return LocalWriteTracker.withLock {
            val ok = try {
                db(context).transaction { database ->
                    NoteFolderDao(database).markDeleted(id, DateUtils.nowModified(), enqueue = true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Не удалось удалить папку заметок", e)
                false
            }
            if (ok) LocalWriteTracker.bump()
            ok
        }
    }

    private fun write(
        context: Context,
        folders: List<NoteFolder>,
        deleted: List<Tombstone>,
        enqueue: Boolean
    ): Boolean = LocalWriteTracker.withLock {
        val ok = try {
            db(context).transaction { database ->
                NoteFolderDao(database).save(folders, deleted, enqueue)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось записать папки заметок", e)
            false
        }
        if (ok) LocalWriteTracker.bump()
        ok
    }
}
