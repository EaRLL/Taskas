package cafe.`as`.taskas.ui.main

/** Main-thread session state; only time spent with no protected screens counts. */
internal class SessionGuard(private val timeoutMs: Long) {
    private var unlocked = false
    private var screens = 0
    private var backgroundedAt: Long? = null

    fun unlock() { unlocked = true; backgroundedAt = null }
    fun lock() { unlocked = false; screens = 0; backgroundedAt = null }
    fun isUnlocked() = unlocked

    fun onScreenStarted(nowMs: Long): Boolean {
        backgroundedAt?.let { if (nowMs - it > timeoutMs) lock() }
        if (!unlocked) return false
        screens++
        backgroundedAt = null
        return true
    }

    fun onScreenStopped(nowMs: Long) {
        if (screens > 0 && --screens == 0 && unlocked) backgroundedAt = nowMs
    }
}
