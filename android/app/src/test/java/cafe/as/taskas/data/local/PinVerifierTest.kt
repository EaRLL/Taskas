package cafe.`as`.taskas.data.local

import cafe.`as`.taskas.data.model.SystemSettings
import cafe.`as`.taskas.util.PinCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Логика PIN: PBKDF2 в формате десктопа, неполные данные, ограничение
 * попыток. Чистые JUnit-тесты, без Android.
 */
class PinVerifierTest {

    private fun settings() = SystemSettings()

    @Test
    fun `no hash means PIN is not set`() {
        assertEquals(
            PinVerifier.Result.NotSet,
            PinVerifier.verify(settings(), "1234", countFailure = true)
        )
    }

    @Test
    fun `setPin writes desktop format and verifies`() {
        val s = settings()
        PinVerifier.setPin(s, "1234")

        assertTrue("соль должна появиться", s.pinSalt.isNotEmpty())
        assertEquals(PinCrypto.DEFAULT_ITERATIONS, s.pinIterations)
        assertEquals("64 hex-символа, как на десктопе", 64, s.pinHash.length)

        assertEquals(
            PinVerifier.Result.Success,
            PinVerifier.verify(s, "1234", countFailure = true)
        )
    }

    @Test
    fun `long pin from desktop is accepted`() {
        val s = settings()
        PinVerifier.setPin(s, "12345678")
        assertEquals(
            PinVerifier.Result.Success,
            PinVerifier.verify(s, "12345678", countFailure = true)
        )
        assertEquals(
            PinVerifier.Result.Wrong(5),
            PinVerifier.verify(s, "1234567", countFailure = false)
        )
    }

    @Test
    fun `wrong pin counts down explicit attempts`() {
        val s = settings()
        PinVerifier.setPin(s, "1234")

        assertEquals(PinVerifier.Result.Wrong(4), PinVerifier.verify(s, "0000", true))
        assertEquals(PinVerifier.Result.Wrong(3), PinVerifier.verify(s, "0000", true))
        assertEquals(2, s.pinFailedAttempts)
    }

    @Test
    fun `silent checks do not increase the counter`() {
        val s = settings()
        PinVerifier.setPin(s, "1234")

        // Набор длинного PIN проверяется по ходу ввода — это не «попытки».
        repeat(10) { PinVerifier.verify(s, "0000", countFailure = false) }

        assertEquals(0, s.pinFailedAttempts)
    }

    @Test
    fun `locks after max attempts and unlocks by time`() {
        val s = settings()
        PinVerifier.setPin(s, "1234")
        val start = 1_000L

        var last: PinVerifier.Result = PinVerifier.Result.Wrong(1)
        repeat(PinVerifier.MAX_FAILED_ATTEMPTS) {
            last = PinVerifier.verify(s, "0000", countFailure = true, nowMs = start)
        }
        assertTrue("после лимита должна включиться блокировка", last is PinVerifier.Result.Locked)

        // Пока блокировка активна, даже верный PIN не принимается.
        assertTrue(
            PinVerifier.verify(s, "1234", countFailure = true, nowMs = start + 1_000)
                is PinVerifier.Result.Locked
        )

        // После истечения — вход разрешён и счётчик сброшен.
        assertEquals(
            PinVerifier.Result.Success,
            PinVerifier.verify(s, "1234", countFailure = true, nowMs = start + 60 * 60 * 1000)
        )
        assertEquals(0, s.pinFailedAttempts)
        assertEquals(0L, s.pinLockedUntilMs)
    }

    @Test
    fun `invalid input is rejected without touching counters`() {
        val s = settings()
        PinVerifier.setPin(s, "1234")

        assertEquals(PinVerifier.Result.Invalid, PinVerifier.verify(s, "123", true))
        assertEquals(PinVerifier.Result.Invalid, PinVerifier.verify(s, "123456789", true))
        assertEquals(PinVerifier.Result.Invalid, PinVerifier.verify(s, "12a4", true))
        assertEquals(0, s.pinFailedAttempts)
    }

    @Test
    fun `iterations outside the allowed range fall back to default`() {
        val s = settings()
        s.pinSalt = PinCrypto.makeSaltHex()
        s.pinIterations = 5                                // мусор из файла
        s.pinHash = PinCrypto.pbkdf2Hex("1234", s.pinSalt, PinCrypto.DEFAULT_ITERATIONS)

        assertEquals(
            "должен использоваться DEFAULT_ITERATIONS, как валидирует десктоп",
            PinVerifier.Result.Success,
            PinVerifier.verify(s, "1234", countFailure = true)
        )
    }

    @Test
    fun `broken salt does not crash and does not unlock`() {
        val s = settings()
        s.pinSalt = "zz"                                   // не hex
        s.pinHash = "00".repeat(32)

        assertEquals(
            PinVerifier.Result.Wrong(PinVerifier.MAX_FAILED_ATTEMPTS),
            PinVerifier.verify(s, "1234", countFailure = false)
        )
    }

    @Test
    fun `empty salt never unlocks and is not upgraded`() {
        val s = settings()
        val hash = PinCrypto.pbkdf2Hex(
            "1234", PinCrypto.makeSaltHex(), PinCrypto.DEFAULT_ITERATIONS
        )
        s.pinHash = hash
        s.pinSalt = ""
        s.pinLength = 4

        assertEquals(
            PinVerifier.Result.Wrong(PinVerifier.MAX_FAILED_ATTEMPTS),
            PinVerifier.verify(s, "1234", countFailure = false)
        )
        assertEquals("пустая соль не должна «апгрейдиться»", "", s.pinSalt)
        assertEquals("хеш не должен меняться", hash, s.pinHash)
    }

    @Test
    fun `short salt is rejected without mutation`() {
        val s = settings()
        // 4 байта вместо 16: setPin и десктоп такую соль не пишут.
        s.pinSalt = "73616c74"
        val hash = PinCrypto.pbkdf2Hex("1234", s.pinSalt, PinCrypto.DEFAULT_ITERATIONS)
        s.pinHash = hash
        s.pinLength = 4

        assertEquals(
            "PBKDF2-хеш для короткой соли не должен пускать",
            PinVerifier.Result.Wrong(PinVerifier.MAX_FAILED_ATTEMPTS),
            PinVerifier.verify(s, "1234", countFailure = false)
        )
        assertEquals("короткая соль не должна переписываться", "73616c74", s.pinSalt)
        assertEquals("хеш не должен меняться", hash, s.pinHash)
        assertEquals("тихая проверка не трогает счётчик", 0, s.pinFailedAttempts)
    }

    @Test
    fun `corrupted hash never unlocks and does not crash`() {
        val s = settings()
        s.pinSalt = PinCrypto.makeSaltHex()
        s.pinHash = "not-hex!"

        assertEquals(
            PinVerifier.Result.Wrong(PinVerifier.MAX_FAILED_ATTEMPTS),
            PinVerifier.verify(s, "1234", countFailure = false)
        )
        assertEquals("not-hex!", s.pinHash)
    }

    @Test
    fun `setPin stores pinLength`() {
        val s = settings()
        PinVerifier.setPin(s, "1234")
        assertEquals("pinLength должен быть 4 после setPin", 4, s.pinLength)

        val s5 = settings()
        PinVerifier.setPin(s5, "12345")
        assertEquals("pinLength должен быть 5 после setPin", 5, s5.pinLength)

        val s8 = settings()
        PinVerifier.setPin(s8, "12345678")
        assertEquals("pinLength должен быть 8 после setPin", 8, s8.pinLength)
    }

    @Test
    fun `wrong explicit attempt at exact length counts and locks after five`() {
        val s = settings()
        PinVerifier.setPin(s, "1234")
        // Ожидаемая длина известна (4). Каждая явная ошибка должна съедать попытку.
        val start = 1_000L
        var last: PinVerifier.Result = PinVerifier.Result.Wrong(1)
        repeat(PinVerifier.MAX_FAILED_ATTEMPTS) {
            last = PinVerifier.verify(s, "0000", countFailure = true, nowMs = start)
        }
        assertTrue("после лимита должна включиться блокировка", last is PinVerifier.Result.Locked)
        assertEquals(PinVerifier.MAX_FAILED_ATTEMPTS, s.pinFailedAttempts)
    }

    @Test
    fun `unknown pinLength stays unknown after failures but inferred after success`() {
        val s = settings()
        PinVerifier.setPin(s, "1234")
        // Длина не сохранена (например, настройки пришли с десктопа).
        s.pinLength = 0

        // Неудачные попытки не должны выставлять длину.
        PinVerifier.verify(s, "0000", countFailure = true)
        PinVerifier.verify(s, "1111", countFailure = true)
        assertEquals("длина остаётся неизвестной после ошибок", 0, s.pinLength)

        // Успешный вход выставляет длину.
        assertEquals(
            PinVerifier.Result.Success,
            PinVerifier.verify(s, "1234", countFailure = true)
        )
        assertEquals("длина определяется после успешного входа", 4, s.pinLength)
    }

    @Test
    fun `four-digit pin lockout works`() {
        val s = settings()
        PinVerifier.setPin(s, "9999")
        assertEquals(4, s.pinLength)
        val start = 1_000L
        var result: PinVerifier.Result = PinVerifier.Result.Wrong(1)
        for (i in 1..PinVerifier.MAX_FAILED_ATTEMPTS) {
            result = PinVerifier.verify(s, "0000", countFailure = true, nowMs = start)
        }
        assertTrue("блокировка после MAX_FAILED_ATTEMPTS для 4-значного PIN", result is PinVerifier.Result.Locked)
        // Пока заблокировано, верный PIN тоже отвергается.
        assertTrue(
            PinVerifier.verify(s, "9999", countFailure = true, nowMs = start + 1)
                is PinVerifier.Result.Locked
        )
    }
}
