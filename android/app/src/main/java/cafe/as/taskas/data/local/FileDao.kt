package cafe.`as`.taskas.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import cafe.`as`.taskas.data.model.LocalFile

/** SQL-доступ к `files` — метаданные файлов «Обмена». */
internal class FileDao(private val db: SQLiteDatabase) {

    fun loadAll(): List<LocalFile> {
        val result = ArrayList<LocalFile>()
        db.rawQuery(
            "SELECT id, code, name, mime, size, sha256, local_path, updated_at, deleted, rev " +
                "FROM files ORDER BY rowid ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += LocalFile(
                    id = cursor.getString(0),
                    code = cursor.getString(1) ?: "",
                    name = cursor.getString(2) ?: "",
                    mime = cursor.getString(3) ?: "",
                    size = cursor.getLong(4),
                    sha256 = cursor.getString(5) ?: "",
                    localPath = cursor.getString(6) ?: "",
                    updatedAt = cursor.getString(7) ?: "",
                    deleted = cursor.getInt(8) != 0,
                    rev = cursor.getLong(9)
                )
            }
        }
        return result
    }

    fun upsert(file: LocalFile) {
        val values = ContentValues().apply {
            put("id", file.id)
            put("code", file.code)
            put("name", file.name)
            put("mime", file.mime)
            put("size", file.size)
            put("sha256", file.sha256)
            put("local_path", file.localPath)
            put("updated_at", file.updatedAt)
            put("deleted", if (file.deleted) 1 else 0)
            put("rev", file.rev)
        }
        upsert(db, "files", "id", file.id, values)
    }
}
