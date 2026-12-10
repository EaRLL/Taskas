package cafe.`as`.taskas.data.local

import cafe.`as`.taskas.data.model.SystemSettings
import cafe.`as`.taskas.util.PinCrypto

/**
 * Проверка и установка PIN — чистая логика без зависимостей от Android,
 * чтобы её можно было покрыть обычными JUnit-тестами.
 *
 * Хранит данные в тех же полях, что и десктоп (`pinHash`/`pinSalt`/`pinIterations`),
 * поэтому настройки переносимы между платформами. Два дополнительных ключа
 * (`pinFailedAttempts`, `pinLockedUntilMs`) десктоп игнорирует — на совместимость
 * они не влияют, но закрывают брутфорс 10 000 вариантов с телефона.
 */
object PinVerifier {

    const val PIN_MIN = 4
    const val PIN_MAX = 8

    /** После стольких неудачных попыток ввод блокируется (`PinVerifier` — только Android). */
    const val MAX_FAILED_ATTEMPTS = 5

    private const val BASE_LOCK_MS = 30_000L
    private const val MAX_LOCK_MS = 900_000L

    /**
     * Формат десктопа и [PinCrypto.makeSaltHex]: соль PBKDF2 — 16 байт,
     * то есть ровно 32 hex-символа в `pinSalt`.
     */
    private const val SALT_HEX_LENGTH = 32

    sealed interface Result {
        /** PIN ещё не задан. */
        data object NotSet : Result

        data object Success : Result

        data class Wrong(val attemptsLeft: Int) : Result

        data class Locked(val untilMs: Long) : Result

        /** Некорректный ввод: длина вне 4..8 или не цифры. */
        data object Invalid : Result
    }

    /** Число итераций из настроек с валидацией, как в `AppSettings.cpp`. */
    fun iterations(settings: SystemSettings): Int =
        settings.pinIterations.takeIf { it in PinCrypto.MIN_ITERATIONS..PinCrypto.MAX_ITERATIONS }
            ?: PinCrypto.DEFAULT_ITERATIONS

    fun isWellFormed(pin: String): Boolean =
        pin.length in PIN_MIN..PIN_MAX && pin.all { it in '0'..'9' }

    /** Задаёт новый PIN в формате десктопа и сбрасывает счётчики блокировки. */
    fun setPin(settings: SystemSettings, pin: String) {
        require(isWellFormed(pin)) { "PIN должен состоять из $PIN_MIN..$PIN_MAX цифр" }
        settings.pinSalt = PinCrypto.makeSaltHex()
        settings.pinIterations = PinCrypto.DEFAULT_ITERATIONS
        settings.pinHash = PinCrypto.pbkdf2Hex(pin, settings.pinSalt, settings.pinIterations)
        settings.pinFailedAttempts = 0
        settings.pinLockedUntilMs = 0L
        settings.pinLength = pin.length
    }

    /** Ожидаемая длина PIN из настроек; null если неизвестна (0 или вне 4..8). */
    fun expectedLength(settings: SystemSettings): Int? =
        settings.pinLength.takeIf { it in PIN_MIN..PIN_MAX }

    /**
     * @param countFailure учитывать ли неудачную попытку в счётчике блокировки.
     *   PinActivity передаёт `true` и по кнопке «✓», и при автоотправке по
     *   достижении ожидаемой длины; `false` — возможность API для проверок
     *   без учёта попытки (используется в тестах).
     * @param nowMs текущее время (параметр для тестов).
     */
    fun verify(
        settings: SystemSettings,
        pin: String,
        countFailure: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Result {
        if (settings.pinHash.isBlank()) return Result.NotSet

        if (settings.pinLockedUntilMs > nowMs) return Result.Locked(settings.pinLockedUntilMs)

        if (!isWellFormed(pin)) return Result.Invalid

        // Неполные или битые данные PIN не должны открывать доступ: соль не
        // формата десктопа (16 байт), невалидный hex или повреждённый хеш —
        // это не «старый формат», а испорченные настройки.
        val salt = settings.pinSalt
        val saltIsWellFormed = salt.length == SALT_HEX_LENGTH && PinCrypto.isValidHex(salt)
        if (!saltIsWellFormed || !PinCrypto.isValidHex(settings.pinHash)) {
            return Result.Wrong(attemptsLeft(settings))
        }
        val iterations = iterations(settings)
        val actual = try {
            PinCrypto.pbkdf2Hex(pin, salt, iterations)
        } catch (e: Exception) {
            return Result.Wrong(attemptsLeft(settings))
        }

        if (PinCrypto.constEquals(actual, settings.pinHash)) {
            // После успешного входа запоминаем длину PIN, если она ещё неизвестна.
            if (expectedLength(settings) == null) {
                settings.pinLength = pin.length
            }
            settings.pinFailedAttempts = 0
            settings.pinLockedUntilMs = 0L
            return Result.Success
        }

        if (!countFailure) return Result.Wrong(attemptsLeft(settings))

        settings.pinFailedAttempts += 1
        if (settings.pinFailedAttempts >= MAX_FAILED_ATTEMPTS) {
            val over = settings.pinFailedAttempts - MAX_FAILED_ATTEMPTS
            val lockMs = minOf(BASE_LOCK_MS shl over.coerceAtMost(5), MAX_LOCK_MS)
            settings.pinLockedUntilMs = nowMs + lockMs
            return Result.Locked(settings.pinLockedUntilMs)
        }
        return Result.Wrong(attemptsLeft(settings))
    }

    private fun attemptsLeft(settings: SystemSettings): Int =
        (MAX_FAILED_ATTEMPTS - settings.pinFailedAttempts).coerceAtLeast(0)
}
