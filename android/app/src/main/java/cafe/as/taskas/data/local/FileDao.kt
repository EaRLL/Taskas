package cafe.`as`.taskas.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import cafe.`as`.taskas.data.model.LocalFile

/** SQL-доступ к `files` — метаданные файлов «Обмена». */
internal class FileDao(private val db: SQLiteDatabase) {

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
