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
 *
 * [loadResult] отличает пустое хранилище от ошибки чтения; полная замена
 * (`saveWithDeleted(..., replaceAll = true)` / `saveFromSync`) разрешена только
 * после подтверждённого чтения. `load`/`loadNotes`/`loadDeleted` сохранены для
 * совместимости; `loadNotes`/`loadDeleted` при ошибке бросают
 * [LocalStorageReadException].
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
    // Старый вид: префикс + цифровой суффикс; новый вид: префикс + 16 hex.
    private val ID_RE = Regex("""[0-9]{4}_[0-9]{2}_[0-9]{2}_[0-9]{2}_[0-9]{2}_[0-9]{2}(_[0-9]{1,9}|_[0-9a-fA-F]{16})?""")

    fun isValidId(id: String): Boolean = ID_RE.matches(id)

    private fun db(context: Context): TaskasDatabase = TaskasDatabase.get(context)

    /** Прочитать снимок с явным различением пусто/ошибка. */
    fun loadResult(context: Context): LoadResult<NotesFile> = try {
        val file = NoteDao(db(context).readableDatabase).loadSnapshot()
        LoadResult.Success(file, empty = file.notes.isEmpty() && file.deleted.isEmpty())
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать заметки из SQLite", e)
        LoadResult.Failure(e)
    }

    /**
     * Совместимое чтение для read-only UI: при ошибке возвращает пустой снимок.
     * Для сохранения/удаления использовать [loadResult].
     */
    fun load(context: Context): NotesFile = when (val result = loadResult(context)) {
        is LoadResult.Success -> result.value
        is LoadResult.Failure -> NotesFile()
    }

    /** Строгое чтение для sync: ошибка чтения не выглядит как пустой список. */
    fun loadNotes(context: Context): List<Note> = try {
        NoteDao(db(context).readableDatabase).loadNotes()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать заметки из SQLite", e)
        throw LocalStorageReadException("Не удалось прочитать заметки из SQLite", e)
    }

    /** Строгое чтение надгробий для sync: ошибка не превращается в пустой список. */
    fun loadDeleted(context: Context): List<Tombstone> = try {
        NoteDao(db(context).readableDatabase).loadTombstones()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать надгробия заметок", e)
        throw LocalStorageReadException("Не удалось прочитать надгробия заметок", e)
    }

    /** Сохранить заметки, сохранив текущие надгробия. */
    fun save(context: Context, notes: List<Note>): Boolean =
        LocalWriteTracker.withLock {
            saveWithDeleted(context, notes, loadDeleted(context))
        }

    /**
     * Сохранить заметки вместе с надгробиями.
     * Без `replaceAll` отсутствующие в снимке строки не трогаются.
     */
    fun saveWithDeleted(
        context: Context,
        notes: List<Note>,
        deleted: List<Tombstone>
    ): Boolean = saveWithDeleted(context, notes, deleted, replaceAll = false)

    /**
     * @param replaceAll `true` — подтверждённый полный снимок; отсутствующие
     *   строки удаляются/получают надгробие. false — неполный снимок их не трогает.
     */
    fun saveWithDeleted(
        context: Context,
        notes: List<Note>,
        deleted: List<Tombstone>,
        replaceAll: Boolean
    ): Boolean = write(context, notes, deleted, replaceAll, enqueue = true)

    /**
     * Сохранение результата синка: без outbox-пометок.
     * Явный `replaceAll = true`: sync пишет полный снимок после строгого чтения.
     */
    internal fun saveFromSync(
        context: Context,
        notes: List<Note>,
        deleted: List<Tombstone>
    ): Boolean = write(context, notes, deleted, replaceAll = true, enqueue = false)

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
        replaceAll: Boolean,
        enqueue: Boolean
    ): Boolean = LocalWriteTracker.withLock {
        val ok = try {
            db(context).transaction { database ->
                NoteDao(database).save(notes, deleted, enqueue, replaceAll)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось записать заметки в SQLite", e)
            false
        }
        if (ok) LocalWriteTracker.bump()
        ok
    }
}
