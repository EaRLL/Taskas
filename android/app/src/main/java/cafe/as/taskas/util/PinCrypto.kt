package cafe.`as`.taskas.util

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Криптография PIN-кода — совместимая с десктопной версией.
 *
 * Формат один: PBKDF2-HMAC-SHA256 через Windows CNG на десктопе
 * (`Sha256.cpp:132-155`) — 100 000 итераций по умолчанию, соль 16 байт,
 * результат и соль хранятся как lowercase hex (64 и 32 символа
 * соответственно). Других форматов PIN приложение не принимает.
 */
object PinCrypto {

    const val DEFAULT_ITERATIONS = 100_000

    /** Диапазон, который валидирует десктоп (`AppSettings.cpp`). */
    const val MIN_ITERATIONS = 10_000
    const val MAX_ITERATIONS = 10_000_000

    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256

    private const val HEX = "0123456789abcdef"

    private fun ByteArray.toHexLower(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Нечётная длина hex" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Недопустимый символ hex" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun isValidHex(value: String): Boolean =
        value.isNotEmpty() && value.length % 2 == 0 && value.all { Character.digit(it, 16) >= 0 }

    fun makeSaltHex(): String =
        ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }.toHexLower()

    /** Эквивалент `Sha256_Pbkdf2Hex`: соль в hex, 32 байта результата, hex-lowercase. */
    fun pbkdf2Hex(pin: String, saltHex: String, iterations: Int): String {
        require(saltHex.isNotEmpty()) { "Пустая соль" }
        require(iterations > 0) { "Число итераций должно быть положительным" }
        val spec = PBEKeySpec(pin.toCharArray(), hexToBytes(saltHex), iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded.toHexLower()
        } finally {
            spec.clearPassword()
        }
    }

    /** Сравнение за постоянное время (`Sha256_ConstEqual`). */
    fun constEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
