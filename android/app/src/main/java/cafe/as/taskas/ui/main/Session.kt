package cafe.`as`.taskas.ui.main

import android.app.Activity
import android.content.Intent
import cafe.`as`.taskas.ui.auth.PinActivity

/**
 * Замок на время жизни процесса: приложение не должно показывать задачи
 * после возврата из фона без повторного ввода PIN.
 *
 * Десктоп спрашивает PIN только при старте (`main.cpp:609`), то есть сворачивание
 * окна у него ничего не запирает. Для телефона это хуже: устройство передают
 * из рук в руки, а список задач висит в «недавних». Поэтому здесь добавлен
 * таймаут: ушёл в фон дольше [LOCK_TIMEOUT_MS] — при возврате снова PIN.
 *
 * Реализовано без дополнительных зависимостей: отметка времени ставится в
 * `onStop` каждого экрана, проверка — в `onStart`.
 */
object Session {

    /** Через сколько после ухода в фон требуется повторный ввод PIN. */
    const val LOCK_TIMEOUT_MS = 60_000L

    private val guard = SessionGuard(LOCK_TIMEOUT_MS)
    fun unlock() = guard.unlock()
    fun lock() = guard.lock()
    fun isUnlocked(): Boolean = guard.isUnlocked()

    /** Уведомление «на сегодня» нажали, пока приложение было за PIN. */
    @Volatile
    private var pendingOpenToday = false

    /** Текст из системного «Поделиться», ожидающий разблокировки. */
    @Volatile
    private var pendingShareText: String? = null

    /** Запомнить намерение открыть «Сегодня» после разблокировки. */
    fun requestOpenToday() {
        pendingOpenToday = true
    }

    /** Запомнить текст, который нужно показать в диалоге задачи после PIN. */
    fun requestShareText(text: String) {
        pendingShareText = text
    }

    /** Забрать отложенный текст шаринга (одноразово). */
    fun consumeShareText(): String? {
        val value = pendingShareText
        pendingShareText = null
        return value
    }

    /** Забрать отложенное намерение (одноразово). */
    fun consumeOpenToday(): Boolean {
        val value = pendingOpenToday
        pendingOpenToday = false
        return value
    }

    /**
     * @return true — экран можно показывать; false — Activity уже переадресована
     *   на ввод PIN и должна завершиться.
     */
    fun ensureUnlocked(activity: Activity): Boolean {
        if (guard.onScreenStarted(android.os.SystemClock.elapsedRealtime())) return true
        activity.startActivity(Intent(activity, PinActivity::class.java))
        activity.finish()
        return false
    }

    /** Вызывается из `onStop` экранов с данными. */
    fun onBackground() = guard.onScreenStopped(android.os.SystemClock.elapsedRealtime())
}
