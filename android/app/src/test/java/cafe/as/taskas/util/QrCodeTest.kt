package cafe.`as`.taskas.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** QR-контракт «Обмена»: во всех режимах только 4-значный код. */
class QrCodeTest {

    @Test
    fun `payload format uses four digit code`() {
        assertEquals("TASKAS|id=0042|md5=abc", QrCode.payload("0042", "abc"))
    }

    @Test
    fun `code is parsed from payload`() {
        assertEquals("1234", QrCode.parseCode("TASKAS|id=1234|md5=abc"))
        assertEquals("0042", QrCode.parseCode("TASKAS|id=0042|md5=abc"))
        assertEquals("1234", QrCode.parseCode("1234"))
        assertNull(QrCode.parseCode("TASKAS|id=abcdef|md5=x"))
        assertNull(QrCode.parseCode(""))
    }

    @Test
    fun `long hash is not a valid code`() {
        // 32-hex file_id больше не принимается ни в каком виде.
        assertNull(QrCode.parseCode("TASKAS|id=f15049b0e0a4489246b2b3063bb82da5|md5=x"))
        assertNull(QrCode.parseCode("f15049b0e0a4489246b2b3063bb82da5"))
        assertEquals(null, QrCode.parseCode("12345"))
    }
}
