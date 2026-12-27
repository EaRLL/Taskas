package cafe.`as`.taskas.data.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZoneId

class ServerTimeTest {
    private val utc = ZoneOffset.UTC

    @Test fun `client UTC to server`() = assertEquals(
        "2026-11-22 10:00:00.000",
        ServerTime.clientToServer("2026_11_22_10_00_00_000", utc)
    )

    @Test fun `legacy local timestamp migrates to UTC`() = assertEquals(
        "2026-11-22 00:00:00.000",
        ServerTime.legacyLocalToUtc("2026_11_22_10_00_00_000", ZoneId.of("Asia/Vladivostok"))
    )

    @Test fun `server UTC to client`() = assertEquals(
        "2026_11_22_00_00_00_000",
        ServerTime.serverToClient("2026-11-22 00:00:00.000", utc)
    )

    @Test fun `without milliseconds is supported`() {
        assertEquals("2026-11-22 10:00:00.000", ServerTime.clientToServer("2026_11_22_10_00_00", utc))
        assertEquals("2026_11_22_00_00_00_000", ServerTime.serverToClient("2026-11-22 00:00:00", utc))
    }

    @Test fun `offset input normalizes to UTC`() = assertEquals(
        "2026_11_22_00_00_00_000",
        ServerTime.serverToClient("2026-11-22 03:00:00.000+03:00", utc)
    )

    @Test fun `T Z is UTC`() = assertEquals(
        "2026_11_22_00_00_00_000",
        ServerTime.serverToClient("2026-11-22T00:00:00.000Z", utc)
    )

    @Test fun `invalid client time returns null`() {
        assertNull(ServerTime.clientToServer("2026_13_01_00_00_00", utc))
        assertNull(ServerTime.clientToServer("2026_02_30_00_00_00", utc))
        assertNull(ServerTime.clientToServer("2026-11-22 10:00:00", utc))
        assertNull(ServerTime.clientToServer("", utc))
    }

    @Test fun `invalid server time returns null`() {
        assertNull(ServerTime.serverToClient("22.11.2026 10:00:00", utc))
        assertNull(ServerTime.serverToClient("2026-11-22 25:00:00", utc))
        assertNull(ServerTime.serverToClient("", utc))
    }

    @Test fun `due date conversions`() {
        assertEquals("2026-12-01", ServerTime.dueToServer(2026, 12, 1))
        assertEquals(Triple(2026, 12, 1), ServerTime.serverDueToClient("2026-12-01"))
        assertNull(ServerTime.dueToServer(2026, 2, 30))
    }
}
