package cafe.`as`.taskas.data.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId

/**
 * Конверсия времени клиент (локальное) ↔ сервер (UTC).
 *
 * Тесты параметризованы зоной, поэтому не зависят от часового пояса машины:
 * Владивосток (UTC+10) и Берлин (DST).
 */
class ServerTimeTest {

    private val vladivostok = ZoneId.of("Asia/Vladivostok")
    private val berlin = ZoneId.of("Europe/Berlin")

    @Test
    fun `client to server in UTC+10`() {
        val server = ServerTime.clientToServer("2026_11_22_10_00_00_000", vladivostok)
        assertEquals("2026-11-22 00:00:00.000", server)
    }

    @Test
    fun `server to client in UTC+10`() {
        val client = ServerTime.serverToClient("2026-11-22 00:00:00.000", vladivostok)
        assertEquals("2026_11_22_10_00_00_000", client)
    }

    @Test
    fun `client without milliseconds is supported`() {
        assertEquals(
            "2026-11-22 00:00:00.000",
            ServerTime.clientToServer("2026_11_22_10_00_00", vladivostok)
        )
    }

    @Test
    fun `server without milliseconds is supported`() {
        assertEquals(
            "2026_11_22_10_00_00_000",
            ServerTime.serverToClient("2026-11-22 00:00:00", vladivostok)
        )
    }

    @Test
    fun `berlin summer time is UTC plus two`() {
        assertEquals(
            "2026-07-01 10:00:00.000",
            ServerTime.clientToServer("2026_07_01_12_00_00_000", berlin)
        )
        assertEquals(
            "2026_07_01_12_00_00_000",
            ServerTime.serverToClient("2026-07-01 10:00:00.000", berlin)
        )
    }

    @Test
    fun `berlin winter time is UTC plus one`() {
        assertEquals(
            "2026-01-15 11:00:00.000",
            ServerTime.clientToServer("2026_01_15_12_00_00_000", berlin)
        )
        assertEquals(
            "2026_01_15_12_00_00_000",
            ServerTime.serverToClient("2026-01-15 11:00:00.000", berlin)
        )
    }

    @Test
    fun `berlin DST gap shifts local time forward`() {
        // 29.03.2026 02:30 в Берлине не существует: часы прыгают 02:00 → 03:00.
        // java.time сдвигает на час вперёд, изменение не теряется.
        assertEquals(
            "2026-03-29 01:30:00.000",
            ServerTime.clientToServer("2026_03_29_02_30_00_000", berlin)
        )
    }

    @Test
    fun `berlin DST overlap picks earlier offset`() {
        // 25.10.2026 02:30 в Берлине встречается дважды; берём первое (CEST, +02:00).
        assertEquals(
            "2026-10-25 00:30:00.000",
            ServerTime.clientToServer("2026_10_25_02_30_00_000", berlin)
        )
    }

    @Test
    fun `server time with T and Z is treated as UTC`() {
        assertEquals(
            "2026_11_22_10_00_00_000",
            ServerTime.serverToClient("2026-11-22T00:00:00.000Z", vladivostok)
        )
    }

    @Test
    fun `server time with numeric offset is converted to UTC`() {
        // 03:00+03:00 = 00:00 UTC → 10:00 во Владивостоке.
        assertEquals(
            "2026_11_22_10_00_00_000",
            ServerTime.serverToClient("2026-11-22 03:00:00.000+03:00", vladivostok)
        )
    }

    @Test
    fun `round trip keeps client time`() {
        for (client in listOf(
            "2026_01_15_08_15_30_123",
            "2026_07_01_23_59_59_999",
            "2026_11_22_10_00_00_000"
        )) {
            val server = ServerTime.clientToServer(client, berlin)
            val back = ServerTime.serverToClient(server!!, berlin)
            assertEquals(client, back)
        }
    }

    @Test
    fun `invalid client time returns null`() {
        assertNull(ServerTime.clientToServer("2026_13_01_00_00_00", vladivostok))
        assertNull(ServerTime.clientToServer("2026_02_30_00_00_00", vladivostok))
        assertNull(ServerTime.clientToServer("2026-11-22 10:00:00", vladivostok))
        assertNull(ServerTime.clientToServer("", vladivostok))
        assertNull(ServerTime.clientToServer("1999_01_01_00_00_00", vladivostok))
    }

    @Test
    fun `invalid server time returns null`() {
        assertNull(ServerTime.serverToClient("22.11.2026 10:00:00", vladivostok))
        assertNull(ServerTime.serverToClient("2026-11-22 25:00:00", vladivostok))
        assertNull(ServerTime.serverToClient("", vladivostok))
    }

    @Test
    fun `due date conversions`() {
        assertEquals("2026-12-01", ServerTime.dueToServer(2026, 12, 1))
        assertEquals(Triple(2026, 12, 1), ServerTime.serverDueToClient("2026-12-01"))
        assertNull(ServerTime.dueToServer(2026, 2, 30))
        assertNull(ServerTime.dueToServer(1999, 12, 1))
        assertNull(ServerTime.serverDueToClient("01.12.2026"))
        assertNull(ServerTime.serverDueToClient("2026-13-01"))
    }

    @Test
    fun `now helpers produce expected formats`() {
        val client = ServerTime.nowClient(vladivostok)
        assertEquals(23, client.length)
        assertEquals('_', client[4])
        val server = ServerTime.nowServerUtc(vladivostok)
        assertEquals(23, server.length)
        assertEquals('-', server[4])
    }
}
