package cafe.`as`.taskas.data.server

import java.io.OutputStream

/** Настройки подключения к серверу Taskas (копия из `settings.server`). */
data class ServerConfig(
    val baseUrl: String,
    val login: String,
    val password: String
) {
    fun isValid(): Boolean = baseUrl.isNotBlank() && login.isNotBlank() && password.isNotEmpty()
}

data class ServerPingInfo(
    val version: String = "",
    val serverTime: String = ""
)

data class ServerLoginInfo(
    val userId: String = "",
    val login: String = ""
)

/**
 * Ответ `files_prepare`. Android работает только с 4-значным [code]
 * (решение владельца); 32-hex `file_id` в клиенте не используется.
 */
data class FilePrepareInfo(
    val dedup: Boolean = false,
    /** 4-значный `short_code`; пусто — сервер старой версии/ошибка. */
    val code: String = "",
    val uploadId: String = "",
    val chunkSize: Long = 4L * 1024 * 1024,
    val nextOffset: Long = 0
)

/** Ответ `files_commit` — только 4-значный [code]. */
data class FileCommitInfo(
    val code: String = "",
    val dedup: Boolean = false,
    val rev: Long = 0
)

data class FileDownloadInfo(
    /** Имя из `X-File-Name`/`Content-Disposition`; null — сервер не прислал. */
    val name: String? = null,
    val mime: String? = null,
    val size: Long = 0,
    /** Ожидаемый SHA-256 из `X-File-Sha256` (или ETag, если там sha256). */
    val sha256: String? = null
)

/**
 * Транспорт Taskas Server. Реализация — [ServerClient] поверх OkHttp; в unit-тестах
 * направляется на локальный `com.sun.net.httpserver.HttpServer`.
 *
 * Все методы бросают [ServerException] с готовым русским сообщением.
 * Файловые операции — только по 4-значному `code` (никаких 32-hex id).
 */
interface ServerApi {

    suspend fun ping(): ServerPingInfo

    suspend fun login(): ServerLoginInfo

    /** POST /api/sync.php. */
    suspend fun sync(baseRev: Long, changes: SyncChanges): SyncResponse

    suspend fun filesPrepare(sha256: String, size: Long, name: String, mime: String): FilePrepareInfo

    suspend fun filesChunk(uploadId: String, offset: Long, data: ByteArray)

    suspend fun filesCommit(uploadId: String): FileCommitInfo

    /** POST /api/files_delete.php с `{"code":"…"}` (удаление только по коду). */
    suspend fun filesDeleteByCode(code: String)

    /**
     * GET /api/files_get.php?code=... — поток в [sink].
     * [onProgress] вызывается по мере записи (получено, всего; -1 — размер неизвестен).
     */
    suspend fun filesGetByCode(
        code: String,
        sink: OutputStream,
        onProgress: (Long, Long) -> Unit,
        isCanceled: () -> Boolean
    ): FileDownloadInfo
}
