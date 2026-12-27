package cafe.`as`.taskas.data.server

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Загрузка/скачивание файлов через сервер Taskas: только 4-значный код.
 * SHA-256 скачанного сверяется с ETag/`X-File-Sha256`.
 */
class ServerFileTransferTest {

    private lateinit var fake: FakeServer

    @Before
    fun setUp() {
        fake = FakeServer(chunkSize = 1024)
    }

    @After
    fun tearDown() {
        fake.close()
    }

    private fun api() = ServerClient(ServerConfig(fake.baseUrl, "alice", "secret"))

    private class ByteSource(
        private val bytes: ByteArray,
        override val name: String,
        override val mime: String = "application/octet-stream"
    ) : ServerFileTransfer.FileSource {
        override val size: Long get() = bytes.size.toLong()
        override fun open(): InputStream = ByteArrayInputStream(bytes)
    }

    @Test
    fun `upload returns four digit code and download by code verifies sha`() {
        val bytes = ByteArray(5000) { (it % 251).toByte() }
        val progress = mutableListOf<Pair<Long, Long>>()
        val upload = runBlocking {
            ServerFileTransfer.upload(
                api = api(),
                source = ByteSource(bytes, "Отчёт за ноябрь.bin"),
                onProgress = { done, total -> progress += done to total }
            )
        }

        assertTrue(upload.error, upload.ok)
        assertFalse(upload.dedup)
        assertTrue("код должен быть 4 цифры: '${upload.code}'", Regex("[0-9]{4}").matches(upload.code))
        assertEquals(64, upload.sha256.length)
        assertEquals(32, upload.contentMd5.length)
        assertEquals(upload.code, fake.storedFileByCode(upload.code)?.code)
        assertEquals(1, fake.storedFileCount())
        assertEquals(bytes.size.toLong(), progress.last().first)

        val sink = ByteArrayOutputStream()
        val download = runBlocking {
            ServerFileTransfer.downloadByCode(api(), upload.code, sink)
        }

        assertTrue(download.error, download.ok)
        assertTrue("SHA-256 должен быть проверен", download.verified)
        assertEquals(upload.sha256, download.sha256)
        assertEquals("Отчёт за ноябрь.bin", download.name)
        assertTrue(bytes.contentEquals(sink.toByteArray()))
        assertEquals(bytes.size.toLong(), download.bytes)
    }

    @Test
    fun `checksum mismatch is an error`() {
        val bytes = ByteArray(1500) { 3 }
        val upload = runBlocking { ServerFileTransfer.upload(api(), ByteSource(bytes, "bad.bin")) }
        assertTrue(upload.ok)

        // ETag не совпадает с содержимым — имитируем повреждение/подмену.
        fake.etagOverride = "\"" + "0".repeat(64) + "\""
        val sink = ByteArrayOutputStream()
        val download = runBlocking {
            ServerFileTransfer.downloadByCode(api(), upload.code, sink)
        }

        assertFalse(download.ok)
        assertFalse(download.verified)
        assertEquals("контрольная сумма не совпала", download.error)
        assertEquals(upload.sha256, download.sha256)
    }

    @Test
    fun `missing checksum header is an error`() {
        val bytes = ByteArray(900) { 4 }
        val upload = runBlocking { ServerFileTransfer.upload(api(), ByteSource(bytes, "noetag.bin")) }
        assertTrue(upload.ok)

        fake.suppressEtag = true
        val download = runBlocking {
            ServerFileTransfer.downloadByCode(api(), upload.code, ByteArrayOutputStream())
        }

        assertFalse(download.ok)
        assertFalse(download.verified)
        assertTrue(download.error.contains("контрольную сумму"))
    }

    @Test
    fun `expected md5 from qr is verified on download`() {
        val bytes = ByteArray(2048) { (it * 7 % 251).toByte() }
        val upload = runBlocking { ServerFileTransfer.upload(api(), ByteSource(bytes, "qr.bin")) }
        assertTrue(upload.ok)

        val ok = runBlocking {
            ServerFileTransfer.downloadByCode(
                api(), upload.code, ByteArrayOutputStream(), expectedMd5 = upload.contentMd5
            )
        }
        assertTrue(ok.error, ok.ok)
        assertTrue(ok.verified)
        assertEquals(upload.contentMd5, ok.md5)

        // MD5 в QR может быть в верхнем регистре.
        val upper = runBlocking {
            ServerFileTransfer.downloadByCode(
                api(), upload.code, ByteArrayOutputStream(), expectedMd5 = upload.contentMd5.uppercase()
            )
        }
        assertTrue(upper.error, upper.ok)
        assertTrue(upper.verified)
        assertEquals(upload.contentMd5, upper.md5)
    }

    @Test
    fun `download rejects content that does not match expected md5 from qr`() {
        val bytes = ByteArray(2048) { (it * 3 % 251).toByte() }
        val upload = runBlocking { ServerFileTransfer.upload(api(), ByteSource(bytes, "other.bin")) }
        assertTrue(upload.ok)
        val wrongMd5 = if (upload.contentMd5 == "0".repeat(32)) "1".repeat(32) else "0".repeat(32)

        val bad = runBlocking {
            ServerFileTransfer.downloadByCode(
                api(), upload.code, ByteArrayOutputStream(), expectedMd5 = wrongMd5
            )
        }
        assertFalse("старый QR не должен принимать другое содержимое", bad.ok)
        assertFalse(bad.verified)
        assertEquals("содержимое не соответствует ожидаемому из QR (MD5)", bad.error)
        assertEquals("MD5 фактического содержимого должен быть в исходе", upload.contentMd5, bad.md5)
        assertEquals(upload.sha256, bad.sha256)

        // Битый expectedMd5 — тоже отказ, а не пропуск проверки.
        val malformed = runBlocking {
            ServerFileTransfer.downloadByCode(
                api(), upload.code, ByteArrayOutputStream(), expectedMd5 = "not-an-md5"
            )
        }
        assertFalse(malformed.ok)
        assertFalse(malformed.verified)
        assertEquals("содержимое не соответствует ожидаемому из QR (MD5)", malformed.error)

        // Без expectedMd5 (ручной ввод кода) работает прежняя проверка SHA-256.
        val plain = runBlocking {
            ServerFileTransfer.downloadByCode(api(), upload.code, ByteArrayOutputStream())
        }
        assertTrue(plain.error, plain.ok)
        assertTrue(plain.verified)
    }

    @Test
    fun `second upload of same content is deduplicated with same code`() {
        val bytes = ByteArray(3000) { it.toByte() }
        val first = runBlocking {
            ServerFileTransfer.upload(api(), ByteSource(bytes, "a.bin"))
        }
        val second = runBlocking {
            ServerFileTransfer.upload(api(), ByteSource(bytes, "a-copy.bin"))
        }

        assertTrue(first.ok)
        assertTrue(second.ok)
        assertTrue("сервер должен сообщить dedup", second.dedup)
        assertEquals(first.code, second.code)
        assertEquals(1, fake.storedFileCount())
    }

    @Test
    fun `upload can be canceled`() {
        val bytes = ByteArray(4000) { 1 }
        val outcome = runBlocking {
            ServerFileTransfer.upload(
                api = api(),
                source = ByteSource(bytes, "cancel.bin"),
                isCanceled = { true }
            )
        }

        assertTrue(outcome.canceled)
        assertFalse(outcome.ok)
        assertEquals("Загрузка отменена пользователем", outcome.error)
    }

    @Test
    fun `download unknown code returns understandable error`() {
        val outcome = runBlocking {
            ServerFileTransfer.downloadByCode(api(), "9999", ByteArrayOutputStream())
        }

        assertFalse(outcome.ok)
        assertEquals(
            "Файл с таким кодом не найден на сервере Taskas (возможно, удалён или код неверный)",
            outcome.error
        )
    }

    @Test
    fun `invalid code is rejected before network`() {
        for (bad in listOf("", "123", "12345", "12ab", "f15049b0e0a4489246b2b3063bb82da5")) {
            val outcome = runBlocking {
                ServerFileTransfer.downloadByCode(api(), bad, ByteArrayOutputStream())
            }
            assertFalse("код '$bad' должен быть отвергнут", outcome.ok)
            assertEquals("Введите 4-значный код", outcome.error)
        }
    }

    @Test
    fun `content hash matches sha256 and md5`() {
        val bytes = "привет".toByteArray(Charsets.UTF_8)
        val (sha256, md5) = ServerFileTransfer.hash(ByteSource(bytes, "x.txt"))

        assertEquals(
            "e58f1e8c55fa105bdd3f40e5037eb0b039b5998d52c05e6cd98878dd2da5cab2",
            sha256
        )
        assertEquals("608333adc72f545078ede3aad71bfe74", md5)
        assertNotEquals(sha256, md5)
    }

    @Test
    fun `file name is sanitized for saving`() {
        assertEquals("passwd", ServerFileTransfer.sanitizeFileName("../../etc/passwd", "fallback"))
        assertEquals("a_b_c_.txt", ServerFileTransfer.sanitizeFileName("a:b*c?.txt", "fallback"))
        assertEquals("fallback", ServerFileTransfer.sanitizeFileName("", "fallback"))
        assertEquals("fallback", ServerFileTransfer.sanitizeFileName("..", "fallback"))
        assertEquals("имя файла.md", ServerFileTransfer.sanitizeFileName("имя файла.md", "fallback"))
    }
}
