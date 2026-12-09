package cafe.`as`.taskas.data.local

import android.content.Context
import android.util.Log
import cafe.`as`.taskas.data.model.LocalFile

/**
 * Метаданные файлов «Обмена» в таблице `files`.
 *
 * Содержимое файлов пересылается методами `files_*` сервера Taskas; здесь
 * только справочная информация (4-значный код, имя, MIME, размер, SHA-256,
 * путь локальной копии). Файлы не участвуют в `sync.php` и не попадают в outbox.
 */
object FilesStore {

    private const val TAG = "FilesStore"

    private fun db(context: Context): TaskasDatabase = TaskasDatabase.get(context)

    fun load(context: Context): List<LocalFile> = try {
        FileDao(db(context).readableDatabase).loadAll()
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать метаданные файлов", e)
        emptyList()
    }

    /**
     * Записать метаданные загруженного/скачанного файла.
     * [LocalFile.id] — SHA-256 содержимого (стабильный ключ дедупликации).
     */
    fun record(
        context: Context,
        file: LocalFile,
        updatedAt: String
    ): Boolean {
        val value = if (file.id.isBlank()) file.sha256 else file.id
        if (value.isBlank()) return false
        return try {
            db(context).transaction { database ->
                FileDao(database).upsert(file.copy(id = value, updatedAt = updatedAt))
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось сохранить метаданные файла", e)
            false
        }
    }
}
