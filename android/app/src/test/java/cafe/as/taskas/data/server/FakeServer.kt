package cafe.`as`.taskas.data.server

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Фейковый сервер Taskas для JVM-тестов: реальные HTTP-запросы к
 * `com.sun.net.httpserver.HttpServer` (без сети наружу и без токенов).
 *
 * Реализует контракт `Taskas Server/api`: Basic-auth, sync.php (push/pull,
 * has_more-окно, reset_required, конфликты server_newer), login/ping и
 * files_prepare/chunk/commit/get/delete. Этого достаточно, чтобы гонять
 * боевые `ServerClient`, `ServerSyncSession` и `ServerFileTransfer`.
 */
class FakeServer(
    private val login: String = "alice",
    private val password: String = "secret",
    private val revWindow: Long = 500,
    private val chunkSize: Long = 1024
) : AutoCloseable {

    private val gson = ServerGson.gson
    private val executor = Executors.newCachedThreadPool()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val port: Int get() = server.address.port
    val baseUrl: String get() = "http://127.0.0.1:$port"

    private var head = 0L
    private val tasks = LinkedHashMap<String, StoredEntity>()
    private val folders = LinkedHashMap<String, StoredEntity>()
    private val notes = LinkedHashMap<String, StoredEntity>()
    private val noteTexts = LinkedHashMap<String, StoredEntity>()
    private val files = LinkedHashMap<String, StoredFile>()
    private val uploads = LinkedHashMap<String, UploadState>()

    /** Вызывается перед применением push (для теста «сервер успел обновиться»). */
    var beforePush: (() -> Unit)? = null

    /** Сколько ближайших push-запросов сервер отклонит с reset_required. */
    private var resetPushRequests = 0

    @Synchronized
    fun rejectNextPushesWithReset(count: Int = 1) {
        resetPushRequests = count.coerceAtLeast(1)
    }

    /** Для теста проверки контрольной суммы: подменить ETag. */
    var etagOverride: String? = null

    /** Для теста проверки контрольной суммы: не отдавать ETag вообще. */
    var suppressEtag: Boolean = false

    /** Все тела sync-запросов (для проверки, что ушло на сервер). */
    val syncRequests = mutableListOf<JsonObject>()

    private class StoredEntity(
        var updatedAt: String,
        var deleted: Boolean,
        var json: JsonObject,
        var rev: Long
    )

    class StoredFile(
        var id: String,
        var name: String,
        var mime: String,
        var bytes: ByteArray,
        var sha256: String,
        var code: String = "",
        var deleted: Boolean = false,
        var rev: Long = 0
    )

    private class UploadState(
        val uploadId: String,
        val sha256: String,
        val size: Long,
        val name: String,
        val mime: String,
        val data: ByteArrayOutputStream = ByteArrayOutputStream()
    )

    init {
        server.executor = executor
        server.createContext("/api/") { exchange -> handle(exchange) }
        server.start()
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }

    // ------------------------------------------------------------------
    // Серверное состояние для тестов
    // ------------------------------------------------------------------

    @Synchronized
    fun currentRev(): Long = head

    @Synchronized
    fun storedTask(id: String): JsonObject? = tasks[id]?.json?.deepCopy()

    @Synchronized
    fun storedNote(id: String): JsonObject? = notes[id]?.json?.deepCopy()

    @Synchronized
    fun storedFolder(id: String): JsonObject? = folders[id]?.json?.deepCopy()

    @Synchronized
    fun storedNoteText(id: String): JsonObject? = noteTexts[id]?.json?.deepCopy()

    @Synchronized
    fun storedFileCount(): Int = files.values.count { !it.deleted }

    @Synchronized
    fun storedFileByCode(code: String): StoredFile? =
        files.values.firstOrNull { !it.deleted && it.code == code }?.let {
            StoredFile(it.id, it.name, it.mime, it.bytes, it.sha256, it.code, it.deleted, it.rev)
        }

    /** Положить задачу на сервер «напрямую» (эмуляция другого устройства). */
    @Synchronized
    fun seedTask(change: ServerTaskChange) {
        head++
        val json = gson.toJsonTree(change).asJsonObject
        json.addProperty("rev", head)
        tasks[change.id] = StoredEntity(change.updatedAt, change.deleted != 0, json, head)
    }

    @Synchronized
    fun seedNote(change: ServerNoteChange) {
        head++
        val json = gson.toJsonTree(change).asJsonObject
        json.addProperty("rev", head)
        notes[change.id] = StoredEntity(change.updatedAt, change.deleted != 0, json, head)
    }

    /** Положить папку заметок на сервер «напрямую». */
    @Synchronized
    fun seedFolder(change: ServerNoteFolderChange) {
        head++
        val json = gson.toJsonTree(change).asJsonObject
        json.addProperty("rev", head)
        folders[change.id] = StoredEntity(change.updatedAt, change.deleted != 0, json, head)
    }

    @Synchronized
    fun seedNoteText(change: ServerNoteTextChange) {
        head++
        val json = gson.toJsonTree(change).asJsonObject
        json.addProperty("rev", head)
        noteTexts[change.noteId] = StoredEntity(change.updatedAt, false, json, head)
    }

    // ------------------------------------------------------------------
    // HTTP-диспетчер
    // ------------------------------------------------------------------

    private fun handle(exchange: HttpExchange) {
        try {
            val path = exchange.requestURI.path
            when {
                path.endsWith("/api/ping.php") -> handlePing(exchange)
                path.endsWith("/api/login.php") -> handleLogin(exchange)
                path.endsWith("/api/sync.php") -> handleSync(exchange)
                path.endsWith("/api/files_prepare.php") -> handlePrepare(exchange)
                path.endsWith("/api/files_chunk.php") -> handleChunk(exchange)
                path.endsWith("/api/files_commit.php") -> handleCommit(exchange)
                path.endsWith("/api/files_get.php") -> handleGet(exchange)
                path.endsWith("/api/files_delete.php") -> handleDelete(exchange)
                else -> sendJson(exchange, 404, errorJson("not_found", "no such endpoint"))
            }
        } catch (e: Exception) {
            runCatching { sendJson(exchange, 500, errorJson("internal", e.message ?: "error")) }
        } finally {
            runCatching { exchange.close() }
        }
    }

    private fun handlePing(exchange: HttpExchange) {
        // ping без авторизации.
        val body = JsonObject().apply {
            addProperty("ok", true)
            addProperty("version", "test-1.0")
            addProperty("server_time", "2026-11-22T00:00:00.000Z")
        }
        sendJson(exchange, 200, body.toString())
    }

    private fun handleLogin(exchange: HttpExchange) {
        if (!isAuthorized(exchange)) {
            sendJson(exchange, 401, errorJson("invalid_credentials", "Invalid login or password"))
            return
        }
        val body = readBody(exchange)
        val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        val reqLogin = json?.get("login")?.asString ?: ""
        val reqPassword = json?.get("password")?.asString ?: ""
        if (reqLogin != login || reqPassword != password) {
            sendJson(exchange, 401, errorJson("invalid_credentials", "Invalid login or password"))
            return
        }
        sendJson(
            exchange, 200,
            """{"ok":true,"user_id":1,"login":"$login"}"""
        )
    }

    // ------------------------------------------------------------------
    // sync.php
    // ------------------------------------------------------------------

    @Synchronized
    private fun handleSync(exchange: HttpExchange) {
        if (!isAuthorized(exchange)) {
            sendJson(exchange, 401, errorJson("invalid_credentials", "Invalid login or password"))
            return
        }
        val request = runCatching {
            JsonParser.parseString(readBody(exchange)).asJsonObject
        }.getOrNull() ?: run {
            sendJson(exchange, 400, errorJson("bad_request", "Invalid JSON"))
            return
        }
        syncRequests += request.deepCopy()
        val baseRev = request.get("base_rev")?.asLong ?: 0L
        val changes = request.getAsJsonObject("changes")
        val conflicts = JsonArray()
        val applied = linkedMapOf(
            "tasks" to 0, "note_folders" to 0, "notes" to 0, "note_texts" to 0, "files" to 0
        )

        val hasChanges = changes != null && changes.entrySet().any { it.value.isJsonArray && it.value.asJsonArray.size() > 0 }
        if (hasChanges) beforePush?.let {
            beforePush = null
            it()
        }

        // t44: сервер проверяет reset ДО применения push и не пишет отклонённый push.
        val forceReset = hasChanges && resetPushRequests > 0
        if (forceReset) resetPushRequests--
        val reset = forceReset || baseRev > head

        if (!reset && changes != null) {
            pushSection(changes.getAsJsonArray("tasks"), tasks, conflicts, applied, "tasks", ::storedTaskFromJson)
            pushSection(
                changes.getAsJsonArray("note_folders"), folders, conflicts, applied,
                "note_folders", ::storedFolderFromJson
            )
            pushSection(
                changes.getAsJsonArray("notes"), notes, conflicts, applied, "notes",
                ::storedNoteFromJson, ::noteFolderInvalidReason
            )
            pushNoteTexts(changes.getAsJsonArray("note_texts"), conflicts, applied)
            // files через sync не поддерживаем (Android их не пушит)
        }

        val windowEnd = minOf(head, baseRev + revWindow)
        val changesJson = JsonObject()
        val pulledTasks = ArrayList<JsonObject>()
        val pulledFolders = ArrayList<JsonObject>()
        val pulledNotes = ArrayList<JsonObject>()
        val pulledTexts = ArrayList<JsonObject>()
        collectWindow(tasks, baseRev, windowEnd, pulledTasks)
        collectWindow(folders, baseRev, windowEnd, pulledFolders)
        collectWindow(notes, baseRev, windowEnd, pulledNotes)
        collectWindow(noteTexts, baseRev, windowEnd, pulledTexts)
        changesJson.add("tasks", toArray(pulledTasks))
        changesJson.add("note_folders", toArray(pulledFolders))
        changesJson.add("notes", toArray(pulledNotes))
        changesJson.add("note_texts", toArray(pulledTexts))
        changesJson.add("files", JsonArray())

        val pulled = pulledTasks.size + pulledFolders.size + pulledNotes.size + pulledTexts.size
        val response = JsonObject().apply {
            addProperty("rev", windowEnd)
            addProperty("up_to_date", pulled == 0 && conflicts.size() == 0 && windowEnd == baseRev)
            add("changes", changesJson)
            add("conflicts", conflicts)
            addProperty("has_more", windowEnd < head)
            addProperty("reset_required", reset)
            add("applied", gson.toJsonTree(applied))
            addProperty("server_time", "2026-11-22T00:00:00.000Z")
        }
        sendJson(exchange, 200, response.toString())
    }

    private fun pushSection(
        items: JsonArray?,
        target: LinkedHashMap<String, StoredEntity>,
        conflicts: JsonArray,
        applied: MutableMap<String, Int>,
        entity: String,
        parse: (JsonObject) -> StoredEntity,
        validate: (JsonObject) -> String? = { null }
    ) {
        if (items == null) return
        for (element in items) {
            val item = element.asJsonObject
            val id = item.get("id")?.asString ?: ""
            val updatedAt = item.get("updated_at")?.asString ?: ""
            if (id.isEmpty() || id.length > 64 || updatedAt.isEmpty()) {
                conflicts.add(conflict(entity, id, "invalid_id"))
                continue
            }
            val invalid = validate(item)
            if (invalid != null) {
                conflicts.add(conflict(entity, id, invalid))
                continue
            }
            val existing = target[id]
            if (existing != null && existing.updatedAt > updatedAt) {
                conflicts.add(
                    conflict(entity, id, "server_newer").apply {
                        addProperty("server_updated_at", existing.updatedAt)
                        addProperty("server_rev", existing.rev)
                        addProperty("client_updated_at", updatedAt)
                    }
                )
                continue
            }
            head++
            val stored = parse(item)
            stored.rev = head
            stored.updatedAt = updatedAt
            stored.json.addProperty("rev", head)
            target[id] = stored
            applied[entity] = (applied[entity] ?: 0) + 1
        }
    }

    private fun pushNoteTexts(
        items: JsonArray?,
        conflicts: JsonArray,
        applied: MutableMap<String, Int>
    ) {
        if (items == null) return
        for (element in items) {
            val item = element.asJsonObject
            val noteId = item.get("note_id")?.asString ?: ""
            val updatedAt = item.get("updated_at")?.asString ?: ""
            if (noteId.isEmpty() || updatedAt.isEmpty()) {
                conflicts.add(conflict("note_texts", noteId, "invalid_id"))
                continue
            }
            val existing = noteTexts[noteId]
            if (existing != null && existing.updatedAt > updatedAt) {
                conflicts.add(
                    conflict("note_texts", noteId, "server_newer").apply {
                        addProperty("server_updated_at", existing.updatedAt)
                        addProperty("server_rev", existing.rev)
                        addProperty("client_updated_at", updatedAt)
                    }
                )
                continue
            }
            head++
            val stored = storedTextFromJson(item)
            stored.rev = head
            stored.json.addProperty("rev", head)
            noteTexts[noteId] = stored
            applied["note_texts"] = (applied["note_texts"] ?: 0) + 1
        }
    }

    private fun collectWindow(
        source: LinkedHashMap<String, StoredEntity>,
        baseRev: Long,
        windowEnd: Long,
        out: MutableList<JsonObject>
    ) {
        if (windowEnd <= baseRev) return
        source.values
            .filter { it.rev > baseRev && it.rev <= windowEnd }
            .sortedBy { it.rev }
            .forEach { out.add(it.json.deepCopy()) }
    }

    private fun toArray(list: List<JsonObject>): JsonArray {
        val array = JsonArray()
        list.forEach { array.add(it) }
        return array
    }

    private fun conflict(entity: String, id: String, reason: String): JsonObject =
        JsonObject().apply {
            addProperty("entity", entity)
            addProperty("id", id)
            addProperty("reason", reason)
        }

    private fun storedTaskFromJson(item: JsonObject): StoredEntity {
        val deleted = (item.get("deleted")?.asInt ?: 0) != 0
        return StoredEntity(
            updatedAt = item.get("updated_at")?.asString ?: "",
            deleted = deleted,
            json = item.deepCopy(),
            rev = 0
        )
    }

    /**
     * Как настоящий сервер (`sync_check_notes`): непустой `folder_id` обязан
     * указывать на живую папку; пустая строка — корень (всегда допустим),
     * отсутствие поля — «не менять папку» (тоже допустимо).
     */
    private fun noteFolderInvalidReason(item: JsonObject): String? {
        val raw = item.get("folder_id") ?: return null
        if (raw.isJsonNull) return null
        val folderId = raw.asString
        if (folderId.isEmpty()) return null
        if (!Regex("[A-Za-z0-9_-]{1,64}").matches(folderId)) return "invalid_folder_id"
        val folder = folders[folderId] ?: return "invalid_folder_id"
        return if (folder.deleted) "invalid_folder_id" else null
    }

    private fun storedNoteFromJson(item: JsonObject): StoredEntity {
        val deleted = (item.get("deleted")?.asInt ?: 0) != 0
        return StoredEntity(
            updatedAt = item.get("updated_at")?.asString ?: "",
            deleted = deleted,
            json = item.deepCopy(),
            rev = 0
        )
    }

    private fun storedFolderFromJson(item: JsonObject): StoredEntity {
        val deleted = (item.get("deleted")?.asInt ?: 0) != 0
        return StoredEntity(
            updatedAt = item.get("updated_at")?.asString ?: "",
            deleted = deleted,
            json = item.deepCopy(),
            rev = 0
        )
    }

    private fun storedTextFromJson(item: JsonObject): StoredEntity = StoredEntity(
        updatedAt = item.get("updated_at")?.asString ?: "",
        deleted = false,
        json = item.deepCopy(),
        rev = 0
    )

    // ------------------------------------------------------------------
    // files_*
    // ------------------------------------------------------------------

    @Synchronized
    private fun handlePrepare(exchange: HttpExchange) {
        if (!isAuthorized(exchange)) {
            sendJson(exchange, 401, errorJson("unauthorized", "Unauthorized"))
            return
        }
        val request = runCatching {
            JsonParser.parseString(readBody(exchange)).asJsonObject
        }.getOrNull() ?: run {
            sendJson(exchange, 400, errorJson("bad_request", "Invalid JSON"))
            return
        }
        val sha256 = request.get("sha256")?.asString ?: ""
        val size = request.get("size")?.asLong ?: -1L
        val name = request.get("name")?.asString ?: ""
        val mime = request.get("mime")?.asString ?: "application/octet-stream"
        if (sha256.length != 64 || size < 0) {
            sendJson(exchange, 400, errorJson("invalid_sha256", "Invalid sha256/size"))
            return
        }
        val existing = files.values.firstOrNull { !it.deleted && it.sha256 == sha256 }
        if (existing != null) {
            sendJson(
                exchange, 200,
                """{"ok":true,"dedup":true,"file_id":"${existing.id}","code":"${existing.code}"}"""
            )
            return
        }
        val uploadId = UUID.randomUUID().toString().replace("-", "")
        uploads[uploadId] = UploadState(uploadId, sha256, size, name, mime)
        sendJson(
            exchange, 200,
            """{"ok":true,"dedup":false,"upload_id":"$uploadId","chunk_size":$chunkSize,"next_offset":0}"""
        )
    }

    @Synchronized
    private fun handleChunk(exchange: HttpExchange) {
        if (!isAuthorized(exchange)) {
            sendJson(exchange, 401, errorJson("unauthorized", "Unauthorized"))
            return
        }
        val query = parseQuery(exchange.requestURI.rawQuery)
        val uploadId = query["upload_id"] ?: ""
        val offset = query["offset"]?.toLongOrNull() ?: -1L
        val state = uploads[uploadId]
        if (state == null || offset < 0) {
            sendJson(exchange, 404, errorJson("upload_not_found", "Upload not found"))
            return
        }
        if (offset != state.data.size().toLong()) {
            sendJson(exchange, 409, errorJson("offset_mismatch", "Offset mismatch"))
            return
        }
        val bytes = exchange.requestBody.readBytes()
        state.data.write(bytes)
        sendJson(
            exchange, 200,
            """{"ok":true,"received":${bytes.size},"offset":${state.data.size()},"total":${state.data.size()}}"""
        )
    }

    @Synchronized
    private fun handleCommit(exchange: HttpExchange) {
        if (!isAuthorized(exchange)) {
            sendJson(exchange, 401, errorJson("unauthorized", "Unauthorized"))
            return
        }
        val request = runCatching {
            JsonParser.parseString(readBody(exchange)).asJsonObject
        }.getOrNull()
        val uploadId = request?.get("upload_id")?.asString ?: ""
        val state = uploads.remove(uploadId) ?: run {
            sendJson(exchange, 404, errorJson("upload_not_found", "Upload not found"))
            return
        }
        val bytes = state.data.toByteArray()
        val sha = sha256Hex(bytes)
        if (bytes.size.toLong() != state.size || sha != state.sha256) {
            sendJson(exchange, 400, errorJson("hash_mismatch", "Hash mismatch"))
            return
        }
        head++
        val id = "f" + UUID.randomUUID().toString().replace("-", "")
        val code = nextShortCode()
        files[id] = StoredFile(id, state.name, state.mime, bytes, sha, code, rev = head)
        sendJson(
            exchange, 200,
            """{"ok":true,"file_id":"$id","code":"$code","rev":$head,"dedup":false}"""
        )
    }

    /** 4-значный код, уникальный среди живых файлов (как будет на сервере t25). */
    private fun nextShortCode(): String {
        val used = files.values.filter { !it.deleted && it.code.isNotEmpty() }.mapTo(HashSet()) { it.code }
        for (attempt in 0 until 10000) {
            val candidate = ((head * 7919 + attempt * 104729 + 13) % 10000).toString().padStart(4, '0')
            if (candidate !in used) return candidate
        }
        return ((1000 + files.size) % 10000).toString().padStart(4, '0')
    }

    @Synchronized
    private fun handleGet(exchange: HttpExchange) {
        if (!isAuthorized(exchange)) {
            sendJson(exchange, 401, errorJson("unauthorized", "Unauthorized"))
            return
        }
        val query = parseQuery(exchange.requestURI.rawQuery)
        val id = query["id"]
        val code = query["code"]
        val file = when {
            !id.isNullOrBlank() -> files[id]
            !code.isNullOrBlank() -> files.values.firstOrNull { !it.deleted && it.code == code }
            else -> null
        }?.takeIf { !it.deleted } ?: run {
            sendJson(exchange, 404, errorJson("file_not_found", "File not found"))
            return
        }
        val etag = etagOverride ?: "\"${file.sha256}\""
        if (exchange.requestHeaders.getFirst("If-None-Match") == etag) {
            if (!suppressEtag) exchange.responseHeaders.add("ETag", etag)
            exchange.sendResponseHeaders(304, -1)
            return
        }

        val rangeHeader = exchange.requestHeaders.getFirst("Range")
        var bytesToSend = file.bytes
        var status = 200
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=")
            val parts = spec.split("-")
            val start = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val end = parts.getOrNull(1)?.toIntOrNull()?.coerceAtMost(file.bytes.size - 1)
                ?: (file.bytes.size - 1)
            if (start in 0..end && end < file.bytes.size) {
                bytesToSend = file.bytes.copyOfRange(start, end + 1)
                status = 206
                exchange.responseHeaders.add(
                    "Content-Range", "bytes $start-$end/${file.bytes.size}"
                )
            }
        }

        val encodedName = percentEncode(file.name)
        exchange.responseHeaders.add("Content-Type", file.mime)
        exchange.responseHeaders.add("Accept-Ranges", "bytes")
        exchange.responseHeaders.add("X-File-Name", encodedName)
        if (!suppressEtag) exchange.responseHeaders.add("ETag", etag)
        exchange.responseHeaders.add(
            "Content-Disposition",
            "attachment; filename=\"file.bin\"; filename*=UTF-8''$encodedName"
        )
        exchange.sendResponseHeaders(status, bytesToSend.size.toLong())
        exchange.responseBody.use { it.write(bytesToSend) }
    }

    @Synchronized
    private fun handleDelete(exchange: HttpExchange) {
        if (!isAuthorized(exchange)) {
            sendJson(exchange, 401, errorJson("unauthorized", "Unauthorized"))
            return
        }
        val request = runCatching {
            JsonParser.parseString(readBody(exchange)).asJsonObject
        }.getOrNull()
        val id = request?.get("id")?.asString
        val code = request?.get("code")?.asString
        val file = when {
            !id.isNullOrBlank() -> files[id]
            !code.isNullOrBlank() -> files.values.firstOrNull { !it.deleted && it.code == code }
            else -> null
        }
        if (file == null) {
            sendJson(exchange, 404, errorJson("file_not_found", "File not found"))
            return
        }
        file.deleted = true
        sendJson(exchange, 200, """{"ok":true}""")
    }

    // ------------------------------------------------------------------
    // Мелочи
    // ------------------------------------------------------------------

    private fun isAuthorized(exchange: HttpExchange): Boolean {
        val header = exchange.requestHeaders.getFirst("Authorization") ?: return false
        if (!header.startsWith("Basic ")) return false
        val decoded = runCatching {
            String(Base64.getDecoder().decode(header.removePrefix("Basic ").trim()), Charsets.UTF_8)
        }.getOrNull() ?: return false
        return decoded == "$login:$password"
    }

    private fun readBody(exchange: HttpExchange): String =
        exchange.requestBody.readBytes().toString(Charsets.UTF_8)

    private fun sendJson(exchange: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun errorJson(code: String, message: String): String =
        """{"error":{"code":"$code","message":"${message.replace("\"", "'")}"}}"""

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx < 0) null
            else URLDecoder.decode(part.substring(0, idx), "UTF-8") to
                URLDecoder.decode(part.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun percentEncode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size * 3)
        for (byte in bytes) {
            val c = byte.toInt() and 0xFF
            val isUnreserved = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            if (isUnreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%').append("%02X".format(c))
            }
        }
        return sb.toString()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (byte in digest) sb.append("%02x".format(byte.toInt() and 0xFF))
        return sb.toString()
    }
}
