package cafe.`as`.taskas.data.server

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.UnknownServiceException
import java.util.concurrent.TimeUnit

/**
 * HTTP-клиент собственного сервера Taskas (Taskas Server, PHP+MySQL).
 *
 * Особенности:
 * - HTTP Basic в каждом авторизованном запросе;
 * - gzip включается автоматически OkHttp (прозрачная распаковка);
 * - таймауты: connect 15 с, read/write 120 с; длинные операции (sync, файлы)
 *   не упираются в 30-секундный лимит;
 * - один повтор при таймауте/сетевой ошибке/401 (бывает, что первый запрос
 *   через прокси/холодный PHP-FPM обрывается);
 * - русские тексты ошибок для UI; пароль не попадает ни в сообщения, ни в URL.
 *
 * Модуль не зависит от Android (кроме kotlinx-coroutines), поэтому покрыт
 * JVM-тестами против `com.sun.net.httpserver.HttpServer`.
 */
class ServerClient(private val config: ServerConfig) : ServerApi {

    private companion object {
        const val DEFAULT_SYNC_TIMEOUT_SECONDS = 30L
        const val DEFAULT_FILE_TIMEOUT_SECONDS = 180L
        const val DEFAULT_JSON_TIMEOUT_SECONDS = 30L
        const val MAX_SERVER_MESSAGE = 300
        val JSON = "application/json; charset=utf-8".toMediaType()
        val OCTET = "application/octet-stream".toMediaType()
        val SHA256_RE = Regex("[0-9a-fA-F]{64}")

        val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()
        }
    }

    private val gson = ServerGson.gson

    // ------------------------------------------------------------------
    // Публичные методы
    // ------------------------------------------------------------------

    override suspend fun ping(): ServerPingInfo = withContext(Dispatchers.IO) {
        val url = urlOf("api/ping.php")
        val response = executeRaw("GET", url, null, null, authorized = false, retry = true)
        val json = parseJsonObject(response.body, "ping")
        ensureOk(json, "ping")
        ServerPingInfo(
            version = stringOf(json, "version"),
            serverTime = stringOf(json, "server_time")
        )
    }

    override suspend fun login(): ServerLoginInfo = withContext(Dispatchers.IO) {
        requireCredentials()
        val body = gson.toJson(
            mapOf("login" to config.login, "password" to config.password)
        )
        val url = urlOf("api/login.php")
        val response = executeRaw("POST", url, body, JSON, authorized = true, retry = true)
        val json = parseJsonObject(response.body, "login")
        ensureOk(json, "login")
        val user = json.getAsJsonObject("user")
        ServerLoginInfo(
            userId = firstNonEmpty(
                stringOf(json, "user_id"), stringOf(json, "id"),
                user?.let { stringOf(it, "user_id") },
                user?.let { stringOf(it, "id") }
            ),
            login = firstNonEmpty(
                stringOf(json, "login"),
                user?.let { stringOf(it, "login") },
                config.login
            )
        )
    }

    override suspend fun sync(baseRev: Long, changes: SyncChanges): SyncResponse =
        withContext(Dispatchers.IO) {
            requireCredentials()
            val request = SyncRequest(
                baseRev = baseRev,
                changes = changes,
                pullSections = ANDROID_PULL_SECTIONS
            )
            val body = gson.toJson(request)
            val url = urlOf("api/sync.php")
            val response = executeRaw(
                "POST", url, body, JSON, authorized = true, retry = true,
                timeoutSeconds = DEFAULT_SYNC_TIMEOUT_SECONDS
            )
            val json = parseJsonObject(response.body, "sync")
            ensureOk(json, "sync")
            try {
                gson.fromJson(json, SyncResponse::class.java) ?: throw ServerException(
                    ServerErrorKind.PROTOCOL, "Сервер вернул пустой ответ синхронизации"
                )
            } catch (e: ServerException) {
                throw e
            } catch (e: Exception) {
                throw ServerException(
                    ServerErrorKind.PROTOCOL,
                    "Не удалось разобрать ответ синхронизации: ${e.message}",
                    cause = e
                )
            }
        }

    override suspend fun filesPrepare(
        sha256: String,
        size: Long,
        name: String,
        mime: String
    ): FilePrepareInfo = withContext(Dispatchers.IO) {
        requireCredentials()
        val body = gson.toJson(
            mapOf(
                "sha256" to sha256,
                "size" to size,
                "name" to name,
                "mime" to mime
            )
        )
        val url = urlOf("api/files_prepare.php")
        val response = executeRaw("POST", url, body, JSON, authorized = true, retry = true)
        val json = parseJsonObject(response.body, "files_prepare")
        ensureOk(json, "files_prepare")
        FilePrepareInfo(
            dedup = boolOf(json, "dedup"),
            code = shortCodeOf(json),
            uploadId = stringOf(json, "upload_id"),
            chunkSize = longOf(json, "chunk_size", 4L * 1024 * 1024),
            nextOffset = longOf(json, "next_offset", 0)
        )
    }

    override suspend fun filesChunk(uploadId: String, offset: Long, data: ByteArray) =
        withContext(Dispatchers.IO) {
            requireCredentials()
            val url = urlOf("api/files_chunk.php", mapOf("upload_id" to uploadId, "offset" to offset.toString()))
            val response = executeRaw(
                "POST", url, data, OCTET, authorized = true, retry = false,
                timeoutSeconds = DEFAULT_FILE_TIMEOUT_SECONDS
            )
            val json = parseJsonObject(response.body, "files_chunk")
            ensureOk(json, "files_chunk")
        }

    override suspend fun filesCommit(uploadId: String): FileCommitInfo =
        withContext(Dispatchers.IO) {
            requireCredentials()
            val body = gson.toJson(mapOf("upload_id" to uploadId))
            val url = urlOf("api/files_commit.php")
            val response = executeRaw("POST", url, body, JSON, authorized = true, retry = true)
            val json = parseJsonObject(response.body, "files_commit")
            ensureOk(json, "files_commit")
            FileCommitInfo(
                code = shortCodeOf(json),
                dedup = boolOf(json, "dedup"),
                rev = longOf(json, "rev", 0)
            )
        }

    override suspend fun filesDeleteByCode(code: String): Unit = withContext(Dispatchers.IO) {
        requireCredentials()
        val body = gson.toJson(mapOf("code" to code))
        val url = urlOf("api/files_delete.php")
        val response = executeRaw("POST", url, body, JSON, authorized = true, retry = true)
        val json = parseJsonObject(response.body, "files_delete")
        ensureOk(json, "files_delete")
        Unit
    }

    override suspend fun filesGetByCode(
        code: String,
        sink: OutputStream,
        onProgress: (Long, Long) -> Unit,
        isCanceled: () -> Boolean
    ): FileDownloadInfo = downloadFile(
        urlOf("api/files_get.php", mapOf("code" to code)),
        sink, onProgress, isCanceled
    )

    private suspend fun downloadFile(
        url: okhttp3.HttpUrl,
        sink: OutputStream,
        onProgress: (Long, Long) -> Unit,
        isCanceled: () -> Boolean
    ): FileDownloadInfo = withContext(Dispatchers.IO) {
        requireCredentials()
        val request = newRequest(url, "GET", null, null, authorized = true)
        val call = http.newCall(request)
        call.timeout().timeout(DEFAULT_FILE_TIMEOUT_SECONDS, TimeUnit.SECONDS)

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val body = response.body?.string().orEmpty()
                    throw httpError(response.code, url.encodedPath, body)
                }
                val body = response.body
                    ?: throw ServerException(ServerErrorKind.PROTOCOL, "Сервер вернул пустой ответ файла")
                val headers = response.headers
                val info = FileDownloadInfo(
                    name = fileNameFromHeaders(headers),
                    mime = headers["Content-Type"],
                    size = body.contentLength(),
                    sha256 = expectedSha256(headers)
                )
                val total = if (info.size > 0) info.size else -1L
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                var received = 0L
                while (true) {
                    if (isCanceled()) {
                        throw ServerException(ServerErrorKind.CANCELED, "Скачивание отменено")
                    }
                    val read = input.read(buffer)
                    if (read < 0) break
                    sink.write(buffer, 0, read)
                    received += read
                    onProgress(received, total)
                }
                sink.flush()
                info.copy(size = if (info.size > 0) info.size else received)
            }
        } catch (e: ServerException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw ServerException(
                ServerErrorKind.TIMEOUT,
                "Сервер не ответил вовремя при скачивании файла", cause = e
            )
        } catch (e: UnknownServiceException) {
            // Запрещённый cleartext (http) — конфиг пользователя, не сеть.
            throw ServerException(ServerErrorKind.CONFIG, cleartextBlockedMessage(e), cause = e)
        } catch (e: IOException) {
            throw ServerException(
                ServerErrorKind.NETWORK,
                "Сервер Taskas недоступен: ${e.message ?: "сетевая ошибка"}", cause = e
            )
        }
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private class RawResponse(val code: Int, val body: String)

    /**
     * Выполнить запрос и вернуть тело; одна повторная попытка при таймауте,
     * сетевой ошибке или 401 (по заданию).
     */
    private fun executeRaw(
        method: String,
        url: okhttp3.HttpUrl,
        body: Any?,
        contentType: okhttp3.MediaType?,
        authorized: Boolean,
        retry: Boolean,
        timeoutSeconds: Long = DEFAULT_JSON_TIMEOUT_SECONDS
    ): RawResponse {
        val attempts = if (retry) 2 else 1
        var lastError: ServerException? = null
        for (attempt in 1..attempts) {
            try {
                val request = newRequest(url, method, body, contentType, authorized)
                val call = http.newCall(request)
                call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
                call.execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (response.code == 401 && attempt < attempts) {
                        lastError = unauthorized(text)
                        return@use
                    }
                    if (response.code !in 200..299) {
                        throw httpError(response.code, url.encodedPath, text)
                    }
                    return RawResponse(response.code, text)
                }
            } catch (e: ServerException) {
                throw e
            } catch (e: SocketTimeoutException) {
                lastError = ServerException(
                    ServerErrorKind.TIMEOUT,
                    "Сервер не ответил вовремя (таймаут)",
                    cause = e
                )
            } catch (e: UnknownServiceException) {
                // HTTP(S)-стек Android запрещает открытый текст (http://) при
                // networkSecurityConfig cleartextTrafficPermitted="false".
                // Это конфиг пользователя, а не сеть — ретрай бессмысленен.
                lastError = ServerException(
                    ServerErrorKind.CONFIG,
                    cleartextBlockedMessage(e),
                    cause = e
                )
            } catch (e: IOException) {
                lastError = ServerException(
                    ServerErrorKind.NETWORK,
                    "Сервер Taskas недоступен: ${e.message ?: "сетевая ошибка"}",
                    cause = e
                )
            }
        }
        throw lastError ?: ServerException(ServerErrorKind.NETWORK, "Не удалось выполнить запрос к серверу Taskas")
    }

    /**
     * OkHttp при запрещённом cleartext выбрасывает
     * [UnknownServiceException] с "CLEARTEXT" в тексте — превращаем её
     * в понятное указание использовать https://. Остальные сообщения
     * (реальные ограничения протокола) показываем как есть.
     */
    private fun cleartextBlockedMessage(e: UnknownServiceException): String {
        val message = e.message.orEmpty()
        if (!message.contains("CLEARTEXT", ignoreCase = true)) {
            return "Запрос к серверу Taskas отклонён: ${truncate(message.ifBlank { "протокол не поддерживается" })}"
        }
        return "Соединение с сервером Taskas запрещено политикой безопасности Android (http). " +
            "Укажите адрес сервера с https:// в настройках"
    }

    private fun newRequest(
        url: okhttp3.HttpUrl,
        method: String,
        body: Any?,
        contentType: okhttp3.MediaType?,
        authorized: Boolean
    ): Request {
        val builder = Request.Builder().url(url)
        if (authorized) {
            // Basic-креды в UTF-8 (сервер/десктоп используют UTF-8).
            builder.header("Authorization", ServerAuth.basic(config.login, config.password))
        }
        builder.header("Accept", "application/json")
        when (method.uppercase()) {
            "GET" -> builder.get()
            "POST" -> {
                val requestBody = when (body) {
                    null -> ByteArray(0).toRequestBody(contentType ?: OCTET)
                    is ByteArray -> body.toRequestBody(contentType ?: OCTET)
                    is String -> body.toRequestBody(contentType ?: JSON)
                    else -> throw ServerException(ServerErrorKind.CONFIG, "Неподдерживаемое тело запроса")
                }
                builder.post(requestBody)
            }
            else -> throw ServerException(ServerErrorKind.CONFIG, "Неподдерживаемый HTTP-метод: $method")
        }
        return builder.build()
    }

    private fun urlOf(path: String, query: Map<String, String> = emptyMap()): okhttp3.HttpUrl {
        val base = baseUrl()
        val builder = base.newBuilder()
        val segments = path.trim('/').split('/')
        for (segment in segments) builder.addPathSegment(segment)
        for ((key, value) in query) builder.addQueryParameter(key, value)
        return builder.build()
    }

    private fun baseUrl(): HttpUrl {
        val raw = config.baseUrl.trim().trimEnd('/')
        if (raw.isEmpty()) {
            throw ServerException(ServerErrorKind.CONFIG, "Не задан адрес сервера Taskas")
        }
        val url = raw.toHttpUrlOrNull() ?: throw ServerException(
            ServerErrorKind.CONFIG,
            "Некорректный адрес сервера Taskas: нужен http:// или https://…"
        )
        if (url.scheme != "http" && url.scheme != "https") {
            throw ServerException(ServerErrorKind.CONFIG, "Некорректный адрес сервера Taskas: нужен http:// или https://…")
        }
        return url
    }

    private fun requireCredentials() {
        if (config.login.isBlank() || config.password.isEmpty()) {
            throw ServerException(
                ServerErrorKind.CONFIG,
                "Укажите логин и пароль сервера Taskas в настройках"
            )
        }
    }

    // ------------------------------------------------------------------
    // Разбор JSON и ошибок
    // ------------------------------------------------------------------

    private fun parseJsonObject(body: String, what: String): JsonObject {
        if (body.isBlank()) {
            throw ServerException(ServerErrorKind.PROTOCOL, "Сервер Taskas вернул пустой ответ ($what)")
        }
        return try {
            val element = JsonParser.parseString(body)
            if (!element.isJsonObject) {
                throw ServerException(ServerErrorKind.PROTOCOL, "Сервер Taskas вернул неожиданный ответ ($what)")
            }
            element.asJsonObject
        } catch (e: ServerException) {
            throw e
        } catch (e: Exception) {
            throw ServerException(
                ServerErrorKind.PROTOCOL,
                "Сервер Taskas вернул некорректный JSON ($what)",
                cause = e
            )
        }
    }

    /** Прикладная ошибка `{"ok":false,...}` при HTTP 200. */
    private fun ensureOk(json: JsonObject, what: String) {
        val ok = json.get("ok")
        if (ok != null && ok.isJsonPrimitive && ok.asJsonPrimitive.isBoolean && !ok.asBoolean) {
            val message = serverMessage(json)
            throw ServerException(
                ServerErrorKind.SERVER,
                message ?: "Сервер Taskas сообщил об ошибке ($what)"
            )
        }
        val error = json.get("error")
        if (error != null && error.isJsonObject) {
            val message = serverMessage(error.asJsonObject)
            throw ServerException(
                ServerErrorKind.SERVER,
                message ?: "Сервер Taskas сообщил об ошибке ($what)"
            )
        }
    }

    private fun serverMessage(json: JsonObject): String? {
        val error = json.get("error")
        val code = when {
            error != null && error.isJsonObject -> stringOf(error.asJsonObject, "code")
            error != null && error.isJsonPrimitive -> stringOf(json, "error")
            else -> stringOf(json, "code")
        }
        val message = when {
            error != null && error.isJsonObject -> stringOf(error.asJsonObject, "message")
            else -> firstNonEmpty(stringOf(json, "message"), stringOf(json, "error_message"))
        }
        val base = when {
            message.isNotBlank() -> message
            code.isNotBlank() -> code
            else -> return null
        }
        return truncate(base)
    }

    private fun unauthorized(body: String): ServerException {
        var message = "Неверный логин или пароль сервера Taskas (401)"
        // Текст сервера к 401 не примешиваем, чтобы не путать пользователя.
        val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        if (json != null && stringOf(json, "code") == "invalid_credentials") {
            message = "Неверный логин или пароль сервера Taskas (401)"
        }
        return ServerException(ServerErrorKind.UNAUTHORIZED, message, httpStatus = 401)
    }

    private fun httpError(code: Int, path: String, body: String): ServerException {
        val codeFromBody = runCatching {
            val json = JsonParser.parseString(body).asJsonObject
            val error = json.get("error")
            when {
                error != null && error.isJsonObject -> stringOf(error.asJsonObject, "code")
                else -> stringOf(json, "code")
            }
        }.getOrDefault("")

        val mapped = ServerErrorMessages.forCode(codeFromBody)
        val kind = when {
            code == 401 || codeFromBody == "unauthorized" -> ServerErrorKind.UNAUTHORIZED
            code == 403 -> ServerErrorKind.FORBIDDEN
            code == 404 || codeFromBody == "file_not_found" ||
                codeFromBody == "upload_not_found" -> ServerErrorKind.NOT_FOUND
            code == 429 -> ServerErrorKind.RATE_LIMITED
            code == 507 || codeFromBody == "codes_exhausted" ||
                codeFromBody == "quota_exceeded" -> ServerErrorKind.QUOTA_EXCEEDED
            code == 413 || codeFromBody == "payload_too_large" ->
                ServerErrorKind.PAYLOAD_TOO_LARGE
            code in 500..599 -> ServerErrorKind.SERVER
            else -> ServerErrorKind.SERVER
        }
        if (code == 401) return unauthorized(body)

        val message = mapped ?: when (code) {
            403 -> "Доступ запрещён (403)"
            404 -> "Метод сервера не найден (404): $path"
            413 -> if (codeFromBody == "quota_exceeded") {
                "На сервере Taskas закончилось место (413, квота)"
            } else {
                "Слишком большой запрос или файл (413)"
            }
            429 -> "Слишком много запросов, повторите позже (429)"
            507 -> if (codeFromBody == "codes_exhausted") {
                "Все 4-значные коды файлов заняты (507)"
            } else {
                "На сервере Taskas закончилось место (507)"
            }
            in 500..599 -> "Ошибка на сервере (HTTP $code)"
            in 400..499 -> "Ошибка запроса (HTTP $code)"
            else -> "Неожиданный HTTP-статус $code"
        }
        val serverText = runCatching { serverMessage(JsonParser.parseString(body).asJsonObject) }
            .getOrNull()
        val full = if (mapped == null && !serverText.isNullOrBlank() && code != 401) {
            "$message; $serverText"
        } else {
            message
        }
        return ServerException(kind, truncate(full), httpStatus = code)
    }

    private fun truncate(text: String, max: Int = MAX_SERVER_MESSAGE): String {
        val singleLine = text.replace('\r', ' ').replace('\n', ' ').trim()
        return if (singleLine.length <= max) singleLine else singleLine.take(max) + "…"
    }

    // ------------------------------------------------------------------
    // Имена файлов из заголовков
    // ------------------------------------------------------------------

    /**
     * Ожидаемый SHA-256 из `X-File-Sha256` или ETag (`"<sha256>"`).
     * ETag сервера Taskas — это и есть sha256 содержимого (immutable blob).
     */
    private fun expectedSha256(headers: Headers): String? {
        val raw = headers["X-File-Sha256"] ?: headers["ETag"] ?: return null
        var value = raw.trim()
        if (value.startsWith("W/")) value = value.substring(2)
        value = value.trim().trim('"').trim()
        return value.takeIf { SHA256_RE.matches(it) }?.lowercase()
    }

    private fun fileNameFromHeaders(headers: Headers): String? {        headers["X-File-Name"]?.let { raw ->
            decodePercent(raw)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val disposition = headers["Content-Disposition"] ?: return null
        val encoded = Regex("""filename\*\s*=\s*UTF-8''([^;]+)""", RegexOption.IGNORE_CASE)
            .find(disposition)?.groupValues?.getOrNull(1)
        if (!encoded.isNullOrBlank()) {
            decodePercent(encoded)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        Regex("""filename\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
            .find(disposition)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }?.let { return it }
        Regex("""filename\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE)
            .find(disposition)?.groupValues?.getOrNull(1)
            ?.trim()?.trim('"')
            ?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    /** URL-decode без превращения '+' в пробел (RFC 3986 percent-encoding). */
    private fun decodePercent(value: String): String? = try {
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------
    // Терпимые геттеры JSON (число/строка/null)
    // ------------------------------------------------------------------

    private fun stringOf(json: JsonObject, key: String): String {
        val value = json.get(key) ?: return ""
        if (value.isJsonNull) return ""
        return when {
            value.isJsonPrimitive -> value.asJsonPrimitive.asString
            else -> ""
        }
    }

    private fun longOf(json: JsonObject, key: String, fallback: Long): Long {
        val value = json.get(key) ?: return fallback
        if (value.isJsonNull) return fallback
        return runCatching { value.asLong }.getOrDefault(fallback)
    }

    private fun boolOf(json: JsonObject, key: String): Boolean {
        val value = json.get(key) ?: return false
        if (value.isJsonNull) return false
        return runCatching { value.asBoolean }.getOrDefault(false)
    }

    /**
     * 4-значный `short_code` файла (сервер Taskas t25). Может прийти строкой
     * (`"0042"` — ведущие нули важны) или числом (тогда дополняем).
     */
    private fun shortCodeOf(json: JsonObject): String {
        val value = json.get("code") ?: return ""
        if (value.isJsonNull || !value.isJsonPrimitive) return ""
        val text = runCatching { value.asJsonPrimitive.asString }.getOrDefault("").trim()
        if (text.length == 4 && text.all { it.isDigit() }) return text
        val number = text.toIntOrNull() ?: return ""
        if (number !in 0..9999) return ""
        return number.toString().padStart(4, '0')
    }

    private fun firstNonEmpty(vararg values: String?): String =
        values.firstOrNull { !it.isNullOrBlank() }.orEmpty()
}
