package cafe.`as`.taskas.ui.main

import org.junit.Assert.*
import org.junit.Test

class SessionGuardTest {
    private val guard = SessionGuard(60_000).apply { unlock() }

    @Test fun internalNavigation() {
        assertTrue(guard.onScreenStarted(0)); assertTrue(guard.onScreenStarted(1))
        guard.onScreenStopped(2)
        assertTrue(guard.onScreenStarted(70_000)); guard.onScreenStopped(70_001)
        assertTrue(guard.isUnlocked())
    }

    @Test fun longBackgroundLocks() {
        guard.onScreenStarted(0); guard.onScreenStopped(1)
        assertFalse(guard.onScreenStarted(60_002)); assertFalse(guard.isUnlocked())
    }

    @Test fun shortBackgroundReturns() {
        guard.onScreenStarted(0); guard.onScreenStopped(1)
        assertTrue(guard.onScreenStarted(60_001))
    }

    @Test fun backwardsTime() {
        guard.onScreenStarted(100); guard.onScreenStopped(200)
        assertTrue(guard.onScreenStarted(100))
    }
}
