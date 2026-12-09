package cafe.`as`.taskas.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Tombstone
import cafe.`as`.taskas.util.DateUtils

/**
 * SQL-доступ к `note_folders`. Иерархия — `parent_id`, удаление — надгробие.
 * Android-UI папки пока не показывает, но они синхронизируются и не теряются.
 */
internal class NoteFolderDao(private val db: SQLiteDatabase) {

    private data class Row(
        val id: String,
        val parentId: String,
        val name: String,
        val color: String,
        val updatedAt: String,
        val deleted: Int,
        val rev: Long
    ) {
        fun toFolder(): NoteFolder = NoteFolder(
            id = id,
            parentId = parentId,
            name = name,
            color = color,
            modified = updatedAt,
            rev = rev
        )
    }

    fun loadFolders(): List<NoteFolder> = loadRows().filter { it.deleted == 0 }.map { it.toFolder() }

    fun loadTombstones(): List<Tombstone> = loadRows().filter { it.deleted != 0 }
        .map { Tombstone(id = it.id, modified = it.updatedAt) }

    fun save(
        folders: List<NoteFolder>,
        tombstones: List<Tombstone>,
        enqueue: Boolean
    ): Boolean {
        val current = loadRows().associateBy { it.id }
        val aliveIds = HashSet<String>(folders.size)
        val tombIds = HashSet<String>(tombstones.size)

        for (folder in folders) {
            if (folder.id.isBlank()) continue
            aliveIds += folder.id
            val row = current[folder.id]
            if (row != null && row.deleted == 0 && row.toFolder() == folder) continue
            write(folder)
            if (enqueue) {
                OutboxSql.enqueue(db, Outbox.ENTITY_NOTE_FOLDERS, folder.id, Outbox.OP_UPSERT)
            }
        }

        for (tomb in tombstones) {
            if (tomb.id.isBlank()) continue
            tombIds += tomb.id
            val row = current[tomb.id]
            if (row != null && row.deleted != 0 && row.updatedAt == tomb.modified) continue
            writeTombstone(row, tomb)
            if (enqueue) {
                OutboxSql.enqueue(db, Outbox.ENTITY_NOTE_FOLDERS, tomb.id, Outbox.OP_DELETE)
            }
        }

        for ((id, row) in current) {
            if (id in aliveIds || id in tombIds) continue
            if (row.deleted != 0) {
                db.delete("note_folders", "id = ?", arrayOf(id))
            } else {
                writeTombstone(row, Tombstone(id, DateUtils.nowModified()))
                if (enqueue) {
                    OutboxSql.enqueue(db, Outbox.ENTITY_NOTE_FOLDERS, id, Outbox.OP_DELETE)
                }
            }
        }
        return true
    }

    fun existsAlive(id: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM note_folders WHERE id = ? AND deleted = 0", arrayOf(id)
        ).use { it.moveToFirst() }

    fun upsert(folder: NoteFolder, enqueue: Boolean) {
        write(folder)
        if (enqueue) {
            OutboxSql.enqueue(db, Outbox.ENTITY_NOTE_FOLDERS, folder.id, Outbox.OP_UPSERT)
        }
    }

    fun markDeleted(id: String, whenTs: String, enqueue: Boolean): Boolean {
        val row = loadRows().firstOrNull { it.id == id } ?: return false
        writeTombstone(row, Tombstone(id, whenTs))
        if (enqueue) {
            OutboxSql.enqueue(db, Outbox.ENTITY_NOTE_FOLDERS, id, Outbox.OP_DELETE)
        }
        return true
    }

    private fun write(folder: NoteFolder) {
        val values = ContentValues().apply {
            put("id", folder.id)
            put("parent_id", folder.parentId)
            put("name", folder.name)
            put("color", folder.color.ifBlank { NoteFolder.DEFAULT_COLOR })
            put("updated_at", folder.modified)
            put("deleted", 0)
            put("rev", folder.rev)
        }
        upsert(db, "note_folders", "id", folder.id, values)
    }

    private fun writeTombstone(row: Row?, tomb: Tombstone) {
        val values = ContentValues().apply {
            put("id", tomb.id)
            put("parent_id", "")
            put("name", "")
            put("color", NoteFolder.DEFAULT_COLOR)
            put("updated_at", tomb.modified)
            put("deleted", 1)
            put("rev", row?.rev ?: 0L)
        }
        upsert(db, "note_folders", "id", tomb.id, values)
    }

    private fun loadRows(): List<Row> {
        val rows = ArrayList<Row>()
        db.rawQuery(
            "SELECT id, parent_id, name, color, updated_at, deleted, rev " +
                "FROM note_folders ORDER BY rowid ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows += Row(
                    id = cursor.getString(0),
                    parentId = cursor.getString(1) ?: "",
                    name = cursor.getString(2) ?: "",
                    color = cursor.getString(3) ?: NoteFolder.DEFAULT_COLOR,
                    updatedAt = cursor.getString(4) ?: "",
                    deleted = cursor.getInt(5),
                    rev = cursor.getLong(6)
                )
            }
        }
        return rows
    }
}
