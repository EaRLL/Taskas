package cafe.`as`.taskas.data.server

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Обмен файлами через сервер Taskas — только по **4-значному коду** (short_code).
 *
 * Контракт: prepare → чанки → commit; скачивание `files_get?code=…`.
 * 32-hex `file_id` в Android-логике не используется (решение владельца).
 *
 * При скачивании считаем SHA-256 принятого потока и сверяем с ETag/
 * `X-File-Sha256` ответа. Несовпадение → ошибка «контрольная сумма не совпала»,
 * файл (temp) удаляет вызывающий; успех возвращается только после проверки.
 */
object ServerFileTransfer {

    /** Источник файла: URI/файл на Android, память в тестах. */
    interface FileSource {
        val name: String
        val mime: String
        val size: Long

        /** Новый поток с началом файла (может вызываться несколько раз). */
        fun open(): InputStream
    }

    data class UploadOutcome(
        val ok: Boolean = false,
        /** 4-значный код; в Android другого идентификатора нет. */
        val code: String = "",
        val contentMd5: String = "",
        val sha256: String = "",
        val dedup: Boolean = false,
        val canceled: Boolean = false,
        val error: String = ""
    )

    data class DownloadOutcome(
        val ok: Boolean = false,
        val name: String = "",
        val bytes: Long = 0,
        /** SHA-256 скачанного содержимого. */
        val sha256: String = "",
        /** MD5 скачанного содержимого (для сверки с QR). */
        val md5: String = "",
        /** true — sha совпал с ETag/`X-File-Sha256` ответа. */
        val verified: Boolean = false,
        val canceled: Boolean = false,
        val error: String = ""
    )

    private const val MIN_CHUNK = 64L * 1024
    private const val MAX_CHUNK = 16L * 1024 * 1024
    private const val DEFAULT_CHUNK = 4L * 1024 * 1024
    private val CODE_RE = Regex("[0-9]{4}")
    private val SHA256_RE = Regex("[0-9a-fA-F]{64}")
    private val MD5_RE = Regex("[0-9a-fA-F]{32}")

    /** Загрузить файл: SHA-256/MD5 → prepare → чанки → commit. */
    suspend fun upload(
        api: ServerApi,
        source: FileSource,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        isCanceled: () -> Boolean = { false }
    ): UploadOutcome {
        if (isCanceled()) {
            return UploadOutcome(canceled = true, error = "Загрузка отменена пользователем")
        }
        if (source.size < 0) {
            return UploadOutcome(error = "Не удалось определить размер файла")
        }
        val hashes = try {
            hash(source)
        } catch (e: Exception) {
            return UploadOutcome(error = "Не удалось прочитать файл: ${e.message.orEmpty()}")
        }

        return try {
            val prepare = api.filesPrepare(
                sha256 = hashes.first,
                size = source.size,
                name = source.name,
                mime = source.mime
            )
            if (prepare.dedup) {
                val code = prepare.code.normalizedCode()
                    ?: return UploadOutcome(
                        error = "Сервер не вернул 4-значный код (files_prepare)"
                    )
                onProgress(source.size, source.size)
                return UploadOutcome(
                    ok = true,
                    code = code,
                    contentMd5 = hashes.second,
                    sha256 = hashes.first,
                    dedup = true
                )
            }
            if (prepare.uploadId.isEmpty()) {
                return UploadOutcome(error = "Сервер не выдал upload_id (files_prepare)")
            }

            var chunkSize = prepare.chunkSize
            if (chunkSize < MIN_CHUNK) chunkSize = MIN_CHUNK
            if (chunkSize > MAX_CHUNK) chunkSize = MAX_CHUNK
            if (chunkSize <= 0) chunkSize = DEFAULT_CHUNK
            var offset = prepare.nextOffset.coerceIn(0, source.size)

            source.open().use { input ->
                skipFully(input, offset)
                val buffer = ByteArray(chunkSize.toInt())
                while (offset < source.size) {
                    if (isCanceled()) {
                        return UploadOutcome(
                            canceled = true,
                            error = "Загрузка отменена пользователем"
                        )
                    }
                    val want = minOf(chunkSize, source.size - offset).toInt()
                    val read = readFully(input, buffer, want)
                    if (read <= 0) {
                        return UploadOutcome(error = "Ошибка чтения файла во время загрузки")
                    }
                    val data = if (read == buffer.size) buffer else buffer.copyOf(read)
                    api.filesChunk(prepare.uploadId, offset, data)
                    offset += read
                    onProgress(offset, source.size)
                }
            }

            val commit = try {
                api.filesCommit(prepare.uploadId)
            } catch (first: Exception) {
                try {
                    api.filesCommit(prepare.uploadId)
                } catch (_: Exception) {
                    val recovered = api.filesPrepare(hashes.first, source.size, source.name, source.mime)
                    if (!recovered.dedup) throw first
                    return UploadOutcome(
                        ok = true,
                        code = recovered.code.normalizedCode() ?: return UploadOutcome(error = "Сервер не вернул 4-значный код"),
                        contentMd5 = hashes.second,
                        sha256 = hashes.first,
                        dedup = true
                    )
                }
            }
            val code = commit.code.normalizedCode()
                ?: return UploadOutcome(error = "Сервер не вернул 4-значный код (files_commit)")
            UploadOutcome(
                ok = true,
                code = code,
                contentMd5 = hashes.second,
                sha256 = hashes.first,
                dedup = commit.dedup
            )
        } catch (e: ServerException) {
            if (e.kind == ServerErrorKind.CANCELED) {
                UploadOutcome(canceled = true, error = e.message)
            } else {
                UploadOutcome(error = e.message)
            }
        } catch (e: Exception) {
            UploadOutcome(error = "Не удалось загрузить файл: ${e.message.orEmpty()}")
        }
    }

    /** Скачать файл по 4-значному коду с проверкой SHA-256. */
    suspend fun downloadByCode(
        api: ServerApi,
        code: String,
        sink: OutputStream,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        isCanceled: () -> Boolean = { false },
        expectedMd5: String? = null
    ): DownloadOutcome {
        val normalized = code.normalizedCode()
            ?: return DownloadOutcome(error = "Введите 4-значный код")
        val digest = MessageDigest.getInstance("SHA-256")
        val md5 = MessageDigest.getInstance("MD5")
        var received = 0L

        val digestSink = object : OutputStream() {
            override fun write(b: Int) {
                digest.update(b.toByte())
                md5.update(b.toByte())
                sink.write(b)
                received++
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                digest.update(b, off, len)
                md5.update(b, off, len)
                sink.write(b, off, len)
                received += len
            }

            override fun flush() {
                sink.flush()
            }
        }

        return try {
            val info = api.filesGetByCode(normalized, digestSink, onProgress, isCanceled)
            val actual = hex(digest.digest())
            val actualMd5 = hex(md5.digest())
            val expected = info.sha256?.trim()?.lowercase()
            if (expected.isNullOrBlank() || !SHA256_RE.matches(expected)) {
                return DownloadOutcome(
                    sha256 = actual,
                    verified = false,
                    bytes = if (info.size > 0) info.size else received,
                    error = "Сервер не вернул контрольную сумму (ETag/SHA-256)"
                )
            }
            if (!actual.equals(expected, ignoreCase = true)) {
                return DownloadOutcome(
                    sha256 = actual,
                    verified = false,
                    bytes = if (info.size > 0) info.size else received,
                    error = "контрольная сумма не совпала"
                )
            }
            val expectedQr = expectedMd5?.trim()?.lowercase()
            if (!expectedQr.isNullOrEmpty()) {
                if (!MD5_RE.matches(expectedQr) || actualMd5 != expectedQr) {
                    return DownloadOutcome(
                        sha256 = actual,
                        md5 = actualMd5,
                        verified = false,
                        bytes = if (info.size > 0) info.size else received,
                        error = "содержимое не соответствует ожидаемому из QR (MD5)"
                    )
                }
            }
            DownloadOutcome(
                ok = true,
                name = sanitizeFileName(info.name, normalized),
                bytes = if (info.size > 0) info.size else received,
                sha256 = actual,
                md5 = actualMd5,
                verified = true
            )
        } catch (e: ServerException) {
            if (e.kind == ServerErrorKind.CANCELED) {
                DownloadOutcome(canceled = true, error = e.message)
            } else {
                DownloadOutcome(error = e.message)
            }
        } catch (e: Exception) {
            DownloadOutcome(error = "Не удалось скачать файл: ${e.message.orEmpty()}")
        }
    }

    /**
     * SHA-256 и MD5 содержимого за один проход (hex, нижний регистр).
     * SHA-256 нужен серверу для дедупликации и проверке скачивания, MD5 — для QR.
     */
    fun hash(source: FileSource): Pair<String, String> {
        val sha = MessageDigest.getInstance("SHA-256")
        val md5 = MessageDigest.getInstance("MD5")
        source.open().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                sha.update(buffer, 0, read)
                md5.update(buffer, 0, read)
            }
        }
        return hex(sha.digest()) to hex(md5.digest())
    }

    /** Безопасное имя файла для сохранения (Android/Windows-совместимое). */
    fun sanitizeFileName(raw: String?, fallback: String): String {
        var name = (raw ?: "").trim()
        val slash = name.lastIndexOfAny(charArrayOf('\\', '/'))
        if (slash >= 0) name = name.substring(slash + 1)
        val cleaned = StringBuilder(name.length)
        for (c in name) {
            if (c.code < 0x20 || c in "\\/:*?\"<>|") {
                cleaned.append('_')
            } else {
                cleaned.append(c)
            }
        }
        var result = cleaned.toString().trimEnd('.', ' ')
        if (result.isEmpty() || result == "." || result == "..") result = fallback
        return result
    }

    private fun String.normalizedCode(): String? {
        val value = trim()
        return value.takeIf { CODE_RE.matches(it) }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, want: Int): Int {
        var total = 0
        while (total < want) {
            val read = input.read(buffer, total, want - total)
            if (read < 0) break
            total += read
        }
        return total
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read < 0) throw IllegalStateException("Файл короче заявленного размера")
            remaining -= read
        }
    }

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            sb.append(digits[value ushr 4])
            sb.append(digits[value and 0x0F])
        }
        return sb.toString()
    }
}
