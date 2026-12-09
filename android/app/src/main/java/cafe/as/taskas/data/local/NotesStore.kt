package cafe.`as`.taskas.data.local

import android.content.Context
import android.util.Log
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NotesFile
import cafe.`as`.taskas.data.model.Tombstone
import cafe.`as`.taskas.util.DateUtils

/**
 * Локальное хранилище заметок — таблицы `notes` (метаданные + надгробия) и
 * `note_texts` (Markdown) в SQLite.
 *
 * `folder_id` сохраняется и синхронизируется, даже если Android-UI пока не
 * показывает папки. Все изменения — в транзакции вместе с outbox-пометкой.
 */
object NotesStore {

    private const val TAG = "NotesStore"

    /**
     * Допустимый id заметки.
     *
     * Десктоп генерирует `YYYY_MM_DD_HH_MM_SS_mmm` и валидирует id; здесь id
     * может прийти из ответа сервера (недоверенные данные), поэтому без
     * проверки `id = "../что угодно"` мог бы попасть в SQL/файловые операции.
     */
    private val ID_RE = Regex("""[0-9]{4}_[0-9]{2}_[0-9]{2}_[0-9]{2}_[0-9]{2}_[0-9]{2}(_[0-9]{1,5})?""")

    fun isValidId(id: String): Boolean = ID_RE.matches(id)

    private fun db(context: Context): TaskasDatabase = TaskasDatabase.get(context)

    fun load(context: Context): NotesFile = try {
        NoteDao(db(context).readableDatabase).loadSnapshot()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать заметки из SQLite", e)
        NotesFile()
    }

    fun loadNotes(context: Context): List<Note> = try {
        NoteDao(db(context).readableDatabase).loadNotes()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать заметки из SQLite", e)
        emptyList()
    }

    fun loadDeleted(context: Context): List<Tombstone> = try {
        NoteDao(db(context).readableDatabase).loadTombstones()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать надгробия заметок", e)
        emptyList()
    }

    /** Сохранить заметки, сохранив текущие надгробия. */
    fun save(context: Context, notes: List<Note>, lastModified: String): Boolean =
        LocalWriteTracker.withLock {
            saveWithDeleted(context, notes, loadDeleted(context), lastModified)
        }

    /** Сохранить заметки вместе с надгробиями. */
    fun saveWithDeleted(
        context: Context,
        notes: List<Note>,
        deleted: List<Tombstone>,
        lastModified: String
    ): Boolean = write(context, notes, deleted, lastModified, enqueue = true)

    /** Сохранение результата синка: без outbox-пометок. */
    internal fun saveFromSync(
        context: Context,
        notes: List<Note>,
        deleted: List<Tombstone>
    ): Boolean = write(context, notes, deleted, DateUtils.nowTimestamp(), enqueue = false)

    /** Сохранить заметку (новую или изменённую) и пометить её для sync. */
    fun upsert(context: Context, note: Note): Boolean {
        if (!isValidId(note.id)) return false
        return LocalWriteTracker.withLock {
            val ok = try {
                db(context).transaction { database ->
                    NoteDao(database).upsert(note, enqueue = true)
                    true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Не удалось сохранить заметку", e)
                false
            }
            if (ok) LocalWriteTracker.bump()
            ok
        }
    }

    /**
     * Удалить заметку локально: надгробие + удаление текста.
     * UI заметки только просматривает, но инвариант нужен и тестам синка.
     */
    fun markDeleted(context: Context, id: String): Boolean {
        if (!isValidId(id)) return false
        return LocalWriteTracker.withLock {
            val ok = try {
                db(context).transaction { database ->
                    NoteDao(database).markDeleted(id, DateUtils.nowModified(), enqueue = true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Не удалось удалить заметку", e)
                false
            }
            if (ok) LocalWriteTracker.bump()
            ok
        }
    }

    /** Текст заметки; пустая строка — заметки нет. */
    fun readText(context: Context, id: String): String = try {
        NoteDao(db(context).readableDatabase).readText(id)
    } catch (e: Exception) {
        ""
    }

    private fun write(
        context: Context,
        notes: List<Note>,
        deleted: List<Tombstone>,
        lastModified: String,
        enqueue: Boolean
    ): Boolean = LocalWriteTracker.withLock {
        val ok = try {
            db(context).transaction { database ->
                NoteDao(database).save(notes, deleted, lastModified, enqueue)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось записать заметки в SQLite", e)
            false
        }
        if (ok) LocalWriteTracker.bump()
        ok
    }
}
