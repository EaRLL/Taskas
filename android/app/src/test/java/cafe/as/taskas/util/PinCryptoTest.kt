package cafe.`as`.taskas.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinCryptoTest {

    @Test
    fun `sha256 matches FIPS vector`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PinCrypto.sha256Hex("abc")
        )
    }

    @Test
    fun `pbkdf2 matches standard vector`() {
        // PBKDF2-HMAC-SHA256(P="password", S="salt", c=1, dkLen=32);
        // "salt" в hex = 73616c74. Тот же примитив вызывает десктопный
        // BCryptDeriveKeyPBKDF2, поэтому совпадение с вектором означает
        // совместимость формата хеша.
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            PinCrypto.pbkdf2Hex("password", "73616c74", 1)
        )
    }

    @Test
    fun `salt is 16 bytes of lowercase hex`() {
        val salt = PinCrypto.makeSaltHex()
        assertEquals("16 байт = 32 hex-символа", 32, salt.length)
        assertTrue(
            "десктоп хранит соль в lowercase hex",
            salt.all { it in '0'..'9' || it in 'a'..'f' }
        )
        assertNotEquals(PinCrypto.makeSaltHex(), salt)
    }

    @Test
    fun `hex conversion round trip`() {
        val hex = "00ff10ab7f"
        assertEquals(hex, PinCrypto.hexToBytes(hex).joinToString("") { "%02x".format(it) })
        assertTrue(PinCrypto.isValidHex(hex))
        assertFalse(PinCrypto.isValidHex("zz"))
        assertFalse(PinCrypto.isValidHex("abc"))
        assertFalse(PinCrypto.isValidHex(""))
    }

    @Test
    fun `hash is 64 hex characters like desktop`() {
        val hash = PinCrypto.pbkdf2Hex("1234", PinCrypto.makeSaltHex(), PinCrypto.DEFAULT_ITERATIONS)
        assertEquals("32 байта = 64 hex-символа", 64, hash.length)
        assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun `legacy sha256 never equals pbkdf2`() {
        val salt = PinCrypto.makeSaltHex()
        assertNotEquals(
            PinCrypto.sha256Hex("1234"),
            PinCrypto.pbkdf2Hex("1234", salt, PinCrypto.DEFAULT_ITERATIONS)
        )
    }

    @Test
    fun `same pin and salt give same hash`() {
        val salt = PinCrypto.makeSaltHex()
        assertEquals(
            PinCrypto.pbkdf2Hex("1234", salt, 1_000),
            PinCrypto.pbkdf2Hex("1234", salt, 1_000)
        )
    }

    @Test
    fun `const comparison`() {
        assertTrue(PinCrypto.constEquals("abc", "abc"))
        assertFalse(PinCrypto.constEquals("abc", "abd"))
        assertFalse(PinCrypto.constEquals("abc", "ab"))
    }
}
