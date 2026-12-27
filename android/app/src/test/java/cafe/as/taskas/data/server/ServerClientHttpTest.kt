package cafe.`as`.taskas.data.server

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Транспорт против фейкового HTTP-сервера Taskas: Basic-auth, sync.php,
 * ошибки 401/сеть/URL.
 */
class ServerClientHttpTest {

    private lateinit var fake: FakeServer

    @Before
    fun setUp() {
        fake = FakeServer()
    }

    @After
    fun tearDown() {
        fake.close()
    }

    private fun client(login: String = "alice", password: String = "secret") =
        ServerClient(ServerConfig(fake.baseUrl, login, password))

    @Test
    fun `ping works without credentials`() {
        val info = runBlocking { ServerClient(ServerConfig(fake.baseUrl, "", "")).ping() }

        assertEquals("test-1.0", info.version)
        assertTrue(info.serverTime.isNotEmpty())
    }

    @Test
    fun `login returns user`() {
        val info = runBlocking { client().login() }

        assertEquals("1", info.userId)
        assertEquals("alice", info.login)
    }

    @Test
    fun `wrong password is unauthorized with russian message`() {
        val error = runCatching { runBlocking { client(password = "bad").login() } }.exceptionOrNull()

        assertTrue(error is ServerException)
        val exception = error as ServerException
        assertEquals(ServerErrorKind.UNAUTHORIZED, exception.kind)
        assertEquals(401, exception.httpStatus)
        assertTrue(exception.message.contains("Неверный логин или пароль"))
        assertFalse("пароль не должен попадать в текст", exception.message.contains("bad"))
    }

    @Test
    fun `sync fast path returns up to date`() {
        val response = runBlocking { client().sync(0, SyncChanges()) }

        assertEquals(0, response.rev)
        assertTrue(response.upToDate)
        assertFalse(response.hasMore)
        assertFalse(response.resetRequired)
    }

    @Test
    fun `sync request asks only for supported pull sections`() {
        runBlocking { client().sync(0, SyncChanges()) }

        val body = fake.syncRequests.last()
        val sections = body.getAsJsonArray("pull_sections").map { it.asString }
        assertEquals(listOf("tasks", "note_folders", "notes", "note_texts"), sections)
        assertFalse("canvases не запрашиваются (не поддерживаются Android)", sections.contains("canvases"))
        assertFalse("settings не запрашиваются", sections.contains("settings"))
        assertFalse("files не запрашиваются", sections.contains("files"))
    }

    @Test
    fun `push task is applied and echoed`() {
        val response = runBlocking {
            client().sync(
                0,
                SyncChanges(
                    tasks = listOf(
                        ServerTaskChange(
                            id = "t1",
                            text = "Задача",
                            updatedAt = "2026-11-22 10:00:00.000"
                        )
                    )
                )
            )
        }

        assertEquals(1, response.rev)
        assertEquals(1, response.changes.tasks.size)
        assertEquals("t1", response.changes.tasks.single().id)
        assertEquals("Задача", fake.storedTask("t1")!!.get("text").asString)
    }

    @Test
    fun `push older task produces server_newer conflict`() {
        fake.seedTask(
            ServerTaskChange(
                id = "t1",
                text = "серверная",
                updatedAt = "2026-11-22 10:00:00.000"
            )
        )

        val response = runBlocking {
            client().sync(
                0,
                SyncChanges(
                    tasks = listOf(
                        ServerTaskChange(
                            id = "t1",
                            text = "старая",
                            updatedAt = "2026-11-22 09:00:00.000"
                        )
                    )
                )
            )
        }

        assertEquals(1, response.conflicts.size)
        assertTrue(response.conflicts.single().isServerNewer)
        assertEquals("t1", response.conflicts.single().id)
        assertEquals("2026-11-22 10:00:00.000", response.conflicts.single().serverUpdatedAt)
        assertEquals("серверная", fake.storedTask("t1")!!.get("text").asString)
    }

    @Test
    fun `network error is reported in russian`() {
        val broken = ServerClient(ServerConfig("http://127.0.0.1:1", "a", "b"))
        val error = runCatching { runBlocking { broken.ping() } }.exceptionOrNull()

        assertTrue(error is ServerException)
        val exception = error as ServerException
        assertEquals(ServerErrorKind.NETWORK, exception.kind)
        assertTrue(exception.message.contains("недоступен", ignoreCase = true))
    }

    @Test
    fun `invalid base url is a config error`() {
        val bad = ServerClient(ServerConfig("not a url", "a", "b"))
        val error = runCatching { runBlocking { bad.ping() } }.exceptionOrNull()

        assertTrue(error is ServerException)
        assertEquals(ServerErrorKind.CONFIG, (error as ServerException).kind)
    }

    @Test
    fun `missing credentials are a config error`() {
        val noCreds = ServerClient(ServerConfig(fake.baseUrl, "", ""))
        val error = runCatching { runBlocking { noCreds.sync(0, SyncChanges()) } }.exceptionOrNull()

        assertTrue(error is ServerException)
        assertEquals(ServerErrorKind.CONFIG, (error as ServerException).kind)
    }

    @Test
    fun `delete unknown code maps file_not_found`() {
        try {
            runBlocking { client().filesDeleteByCode("9999") }
            org.junit.Assert.fail("ожидалась ошибка 404")
        } catch (e: ServerException) {
            assertEquals(ServerErrorKind.NOT_FOUND, e.kind)
            assertEquals(
                "Файл с таким кодом не найден на сервере Taskas (возможно, удалён или код неверный)",
                e.message
            )
        }
    }

    @Test
    fun `non ascii password is accepted via utf8 basic auth`() {
        val nonAscii = FakeServer(login = "user", password = "пароль-π")
        try {
            val client = ServerClient(ServerConfig(nonAscii.baseUrl, "user", "пароль-π"))
            val info = runBlocking { client.login() }

            assertEquals("user", info.login)
        } finally {
            nonAscii.close()
        }
    }

    @Test
    fun `base url with trailing slash works`() {
        val withSlash = ServerClient(ServerConfig(fake.baseUrl + "/", "alice", "secret"))
        val response = runBlocking { withSlash.sync(0, SyncChanges()) }

        assertEquals(0, response.rev)
    }
}
