package cafe.`as`.taskas.ui.share

import cafe.`as`.taskas.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Поле «код» в «Обмене файлами»: во всех режимах 4 цифры (решение владельца).
 * Google и сервер Taskas используют один и тот же код; `file_id` — внутренний.
 */
class ShareInputTest {

    @Test
    fun `code field is always four digits`() {
        assertEquals(4, ShareInput.maxLength())
        assertEquals(4, ShareInput.CODE_LENGTH)
        assertEquals(R.string.share_id_hint, ShareInput.hintRes())
        assertEquals(R.string.share_bad_id, ShareInput.badIdRes())
    }

    @Test
    fun `parse plain four digit code`() {
        assertEquals("0042", ShareInput.parseCode("0042"))
        assertEquals("1234", ShareInput.parseCode(" 1234 "))
    }

    @Test
    fun `parse code from qr payload`() {
        val payload = ShareInput.qrPayload("0042", "d41d8cd98f00b204e9800998ecf8427e")
        assertEquals("TASKAS|id=0042|md5=d41d8cd98f00b204e9800998ecf8427e", payload)
        assertEquals("0042", ShareInput.parseCode(payload))
        assertEquals("0042", ShareInput.parseCode("id=0042"))
    }

    @Test
    fun `scanned payload keeps expected md5 bound to its code`() {
        val md5 = "d41d8cd98f00b204e9800998ecf8427e"
        val payload = ShareInput.qrPayload("0042", md5)

        val binding = ShareInput.ScanBinding()
        assertEquals("0042", binding.onScanned(payload))
        // Поле ввода после скана содержит только 4 цифры — привязка не рвётся.
        binding.onFieldTextChanged("0042")
        assertEquals(md5, binding.expectedMd5For("0042"))
        assertNull("md5 относится только к распознанному коду", binding.expectedMd5For("0043"))
    }

    @Test
    fun `manual edit or new scan resets expected md5`() {
        val md5 = "d41d8cd98f00b204e9800998ecf8427e"
        val binding = ShareInput.ScanBinding()
        binding.onScanned(ShareInput.qrPayload("0042", md5))

        // Ручная правка кода: старый md5 больше не применяется.
        binding.onFieldTextChanged("0043")
        assertNull(binding.expectedMd5For("0043"))
        assertNull("старый код тоже не должен получать md5 после сброса", binding.expectedMd5For("0042"))

        // Даже возврат к прежнему коду вручную не воскрешает md5.
        binding.onFieldTextChanged("0042")
        assertNull(binding.expectedMd5For("0042"))

        // Новый скан заменяет привязку целиком.
        binding.onScanned(ShareInput.qrPayload("0042", md5))
        assertEquals(md5, binding.expectedMd5For("0042"))
        val other = "0123456789abcdef0123456789abcdef"
        binding.onScanned(ShareInput.qrPayload("7777", other))
        assertEquals(other, binding.expectedMd5For("7777"))
        assertNull("md5 прежнего QR не переезжает на новый код", binding.expectedMd5For("0042"))
    }

    @Test
    fun `plain manual code has no expected md5`() {
        val binding = ShareInput.ScanBinding()
        binding.onFieldTextChanged("1234")
        assertNull(binding.expectedMd5For("1234"))
        assertNull(binding.expectedMd5For("0042"))
    }

    @Test
    fun `scanned payload without md5 yields no expected md5`() {
        val binding = ShareInput.ScanBinding()
        assertEquals("0042", binding.onScanned("TASKAS|id=0042"))
        binding.onFieldTextChanged("0042")
        assertNull(binding.expectedMd5For("0042"))
    }

    @Test
    fun `malformed scan clears previous binding`() {
        val md5 = "d41d8cd98f00b204e9800998ecf8427e"
        val binding = ShareInput.ScanBinding()
        binding.onScanned(ShareInput.qrPayload("0042", md5))
        assertNull(binding.onScanned("TASKAS|id=не-код|md5=$md5"))
        assertNull(binding.expectedMd5For("0042"))
    }

    @Test
    fun `reject file id and malformed values`() {
        assertNull("32 hex не должен приниматься как код", ShareInput.parseCode("f15049b0e0a4489246b2b3063bb82da5"))
        assertNull(ShareInput.parseCode("12345"))
        assertNull(ShareInput.parseCode("12ab"))
        assertNull(ShareInput.parseCode(""))
        assertNull(ShareInput.parseCode("TASKAS|id=abcdef|md5=x"))
    }

    @Test
    fun `normalize server code keeps leading zeros`() {
        assertEquals("0042", ShareInput.normalizeServerCode("0042"))
        assertEquals("0042", ShareInput.normalizeServerCode(" 0042 "))
        assertEquals("0042", ShareInput.normalizeServerCode("42"))
        assertEquals("0000", ShareInput.normalizeServerCode("0"))
        assertEquals("9999", ShareInput.normalizeServerCode("9999"))
        assertNull(ShareInput.normalizeServerCode(null))
        assertNull(ShareInput.normalizeServerCode(""))
        assertNull(ShareInput.normalizeServerCode("12345"))
        assertNull(ShareInput.normalizeServerCode("abcd"))
    }
}
