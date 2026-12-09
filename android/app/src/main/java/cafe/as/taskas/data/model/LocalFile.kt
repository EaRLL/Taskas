package cafe.`as`.taskas.data.model

/**
 * Метаданные файла «Обмена» в локальной таблице `files`.
 *
 * Содержимое файла живёт на сервере Taskas (или в Downloads), здесь только
 * метаданные: 4-значный [code], имя, MIME, размер, SHA-256 и путь локальной
 * копии, если она есть. Синхронизация файлов идёт отдельными методами
 * `files_*`, а не через `sync.php`, поэтому в протокол эти поля не попадают.
 */
data class LocalFile(
    /** Стабильный локальный id; для загруженных файлов — SHA-256 содержимого. */
    var id: String = "",
    var code: String = "",
    var name: String = "",
    var mime: String = "",
    var size: Long = 0L,
    var sha256: String = "",
    var localPath: String = "",
    var updatedAt: String = "",
    var deleted: Boolean = false,
    var rev: Long = 0L
)
