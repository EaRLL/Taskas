package cafe.`as`.taskas.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NotesFile
import cafe.`as`.taskas.data.model.Tombstone
import cafe.`as`.taskas.util.DateUtils

/**
 * SQL-доступ к `notes` (метаданные + надгробия) и `note_texts` (Markdown).
 *
 * Текст — отдельная таблица, как на сервере Taskas; `Note` объединяет обе
 * строки для существующего Android-UI. `folder_id` сохраняется, даже если
 * UI пока не показывает папки.
 */
internal class NoteDao(private val db: SQLiteDatabase) {

    private data class NoteRow(
        val id: String,
        val title: String,
        val folderId: String,
        val updatedAt: String,
        val deleted: Int,
        val rev: Long
    ) {
        fun toNote(text: String): Note = Note(
            id = id,
            title = title,
            modified = updatedAt,
            text = text,
            folderId = folderId,
            rev = rev
        )
    }

    private data class TextRow(val content: String, val updatedAt: String, val rev: Long, val present: Boolean)

    fun loadSnapshot(): NotesFile {
        val rows = loadRows()
        val texts = loadTexts()
        return NotesFile(
            notes = rows.filter { it.deleted == 0 }.map { row ->
                val text = texts[row.id]?.takeIf { it.present }
                row.toNote(text?.content ?: "").copy(
                    textModified = text?.updatedAt ?: "",
                    hasText = text != null
                )
            },
            deleted = rows.filter { it.deleted != 0 }
                .map { Tombstone(id = it.id, modified = it.updatedAt) }
        )
    }

    fun loadNotes(): List<Note> {
        val texts = loadTexts()
        return loadRows().filter { it.deleted == 0 }.map {
            val text = texts[it.id]?.takeIf { t -> t.present }
            it.toNote(text?.content ?: "").copy(
                textModified = text?.updatedAt ?: "",
                hasText = text != null
            )
        }
    }

    fun loadTombstones(): List<Tombstone> = loadRows().filter { it.deleted != 0 }
        .map { Tombstone(id = it.id, modified = it.updatedAt) }

    fun readText(id: String): String {
        db.rawQuery("SELECT content FROM note_texts WHERE note_id = ? AND present = 1", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) c.getString(0) ?: "" else ""
        }
    }

    /**
     * Полная синхронизация таблиц снимком. Вызывающий держит транзакцию.
     * [enqueue] = false для сохранения результата синка (не локальная правка).
     * [replaceAll] = true — снимок подтверждён как полный: отсутствующие строки
     * удаляются/получают надгробие. false — неполный снимок не трогает
     * отсутствующие строки (после ошибки чтения удаления не создаются).
     */
    fun save(
        notes: List<Note>,
        tombstones: List<Tombstone>,
        enqueue: Boolean,
        replaceAll: Boolean
    ): Boolean {
        val current = loadRows().associateBy { it.id }
        val texts = loadTexts()
        val aliveIds = HashSet<String>(notes.size)
        val tombIds = HashSet<String>(tombstones.size)

        for (note in notes) {
            if (note.id.isBlank()) continue
            aliveIds += note.id
            val row = current[note.id]
            val text = texts[note.id]
            if (metaChanged(row, note)) {
                writeNote(row, note)
                if (enqueue) OutboxSql.enqueue(db, Outbox.ENTITY_NOTES, note.id, Outbox.OP_UPSERT)
            }
            if (textChanged(text, note)) {
                if (note.hasText) writeText(note) else db.delete("note_texts", "note_id = ?", arrayOf(note.id))
                if (enqueue) {
                    if (note.hasText) OutboxSql.enqueue(db, Outbox.ENTITY_NOTE_TEXTS, note.id, Outbox.OP_UPSERT)
                    else OutboxSql.unmark(db, Outbox.ENTITY_NOTE_TEXTS, note.id)
                }
            }
        }

        for (tomb in tombstones) {
            if (tomb.id.isBlank()) continue
            tombIds += tomb.id
            val row = current[tomb.id]
            if (row != null && row.deleted != 0 && row.updatedAt == tomb.modified) continue
            writeTombstone(row, tomb)
            db.delete("note_texts", "note_id = ?", arrayOf(tomb.id))
            if (enqueue) OutboxSql.enqueue(db, Outbox.ENTITY_NOTES, tomb.id, Outbox.OP_DELETE)
            if (enqueue) OutboxSql.unmark(db, Outbox.ENTITY_NOTE_TEXTS, tomb.id)
        }

        for ((id, row) in current) {
            if (id in aliveIds || id in tombIds) continue
            if (!replaceAll) continue
            if (row.deleted != 0) {
                db.delete("notes", "id = ?", arrayOf(id))
                db.delete("note_texts", "note_id = ?", arrayOf(id))
            } else {
                writeTombstone(row, Tombstone(id, DateUtils.nowModified()))
                db.delete("note_texts", "note_id = ?", arrayOf(id))
                if (enqueue) OutboxSql.enqueue(db, Outbox.ENTITY_NOTES, id, Outbox.OP_DELETE)
                if (enqueue) OutboxSql.unmark(db, Outbox.ENTITY_NOTE_TEXTS, id)
            }
        }

        // Осиротевшие тексты (например, после ручного восстановления строк) не нужны.
        db.execSQL(
            "DELETE FROM note_texts WHERE note_id NOT IN (SELECT id FROM notes WHERE deleted = 0)"
        )
        return true
    }

    private fun effectiveTextTs(note: Note): String = note.textModified.ifEmpty { note.modified }

    private fun metaChanged(row: NoteRow?, note: Note): Boolean =
        row == null || row.deleted != 0 || row.title != note.title ||
            row.folderId != note.folderId || row.updatedAt != note.modified || row.rev != note.rev

    /**
     * Изменилась ли часть `note_texts`. Ревизия строки текста не сравнивается с
     * `note.rev`: у метаданных и текста свои timestamp/dirty, а серверная ревизия
     * `note_texts` в модели не хранится. Иначе правка только заголовка (новый
     * `note.rev` метаданных) перезаписывала бы неизменённый текст и заново
     * ставила его в outbox.
     */
    private fun textChanged(text: TextRow?, note: Note): Boolean {
        val present = text != null && text.present
        if (!note.hasText) return present
        return !present || text?.content != note.text ||
            text?.updatedAt != effectiveTextTs(note)
    }

    /** Проверить, что живая заметка с таким id существует. */
    fun existsAlive(id: String): Boolean =
        db.rawQuery("SELECT 1 FROM notes WHERE id = ? AND deleted = 0", arrayOf(id)).use {
            it.moveToFirst()
        }

    /** Точечный upsert заметки: метаданные + текст + outbox в одной транзакции. */
    fun upsert(note: Note, enqueue: Boolean) {
        val row = loadRows().firstOrNull { it.id == note.id }
        val text = loadTexts()[note.id]
        if (metaChanged(row, note)) {
            writeNote(row, note)
            if (enqueue) OutboxSql.enqueue(db, Outbox.ENTITY_NOTES, note.id, Outbox.OP_UPSERT)
        }
        if (textChanged(text, note)) {
            if (note.hasText) writeText(note) else db.delete("note_texts", "note_id = ?", arrayOf(note.id))
            if (enqueue) {
                if (note.hasText) OutboxSql.enqueue(db, Outbox.ENTITY_NOTE_TEXTS, note.id, Outbox.OP_UPSERT)
                else OutboxSql.unmark(db, Outbox.ENTITY_NOTE_TEXTS, note.id)
            }
        }
    }

    /** Точечное удаление заметки (надгробие + удаление текста + outbox). */
    fun markDeleted(id: String, whenTs: String, enqueue: Boolean): Boolean {
        val row = loadRows().firstOrNull { it.id == id } ?: return false
        writeTombstone(row, Tombstone(id, whenTs))
        db.delete("note_texts", "note_id = ?", arrayOf(id))
        if (enqueue) OutboxSql.enqueue(db, Outbox.ENTITY_NOTES, id, Outbox.OP_DELETE)
        if (enqueue) OutboxSql.unmark(db, Outbox.ENTITY_NOTE_TEXTS, id)
        return true
    }

    // ------------------------------------------------------------------
    // Запись
    // ------------------------------------------------------------------

    private fun writeNote(row: NoteRow?, note: Note) {
        val values = ContentValues().apply {
            put("id", note.id)
            put("title", note.title)
            put("folder_id", note.folderId)
            put("updated_at", note.modified)
            put("deleted", 0)
            put("rev", note.rev)
        }
        upsert(db, "notes", "id", note.id, values)
    }

    private fun writeText(note: Note) {
        val values = ContentValues().apply {
            put("note_id", note.id)
            put("content", note.text)
            put("updated_at", effectiveTextTs(note))
            put("rev", note.rev)
            put("present", 1)
        }
        upsert(db, "note_texts", "note_id", note.id, values)
    }

    private fun writeTombstone(row: NoteRow?, tomb: Tombstone) {
        val values = ContentValues().apply {
            put("id", tomb.id)
            put("title", "")
            put("folder_id", "")
            put("updated_at", tomb.modified)
            put("deleted", 1)
            put("rev", row?.rev ?: 0L)
        }
        upsert(db, "notes", "id", tomb.id, values)
    }

    // ------------------------------------------------------------------
    // Чтение
    // ------------------------------------------------------------------

    private fun loadRows(): List<NoteRow> {
        val rows = ArrayList<NoteRow>()
        db.rawQuery(
            "SELECT id, title, folder_id, updated_at, deleted, rev FROM notes ORDER BY rowid ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows += NoteRow(
                    id = cursor.getString(0),
                    title = cursor.getString(1) ?: "",
                    folderId = cursor.getString(2) ?: "",
                    updatedAt = cursor.getString(3) ?: "",
                    deleted = cursor.getInt(4),
                    rev = cursor.getLong(5)
                )
            }
        }
        return rows
    }

    private fun loadTexts(): Map<String, TextRow> {
        val texts = HashMap<String, TextRow>()
        db.rawQuery(
            "SELECT note_id, content, updated_at, rev, present FROM note_texts", null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                texts[cursor.getString(0)] = TextRow(
                    content = cursor.getString(1) ?: "",
                    updatedAt = cursor.getString(2) ?: "",
                    rev = cursor.getLong(3),
                    present = cursor.getInt(4) != 0
                )
            }
        }
        return texts
    }
}
