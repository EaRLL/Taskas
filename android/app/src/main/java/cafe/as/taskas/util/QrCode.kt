package cafe.`as`.taskas.util

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Генерация QR-кода для обмена файлами.
 *
 * Содержимое — `TASKAS|id=<код>|md5=<имя файла>`, как в SharePanel.tsx,
 * чтобы код читался и десктопной версией, и камерой телефона.
 */
object QrCode {

    private const val PREFIX = "TASKAS"

    /** payload: `TASKAS|id=<4-значный код>|md5=<контрольная сумма/имя>`. */
    fun payload(code: String, md5: String): String = "$PREFIX|id=$code|md5=$md5"

    /** Достаёт 4-значный код из payload или «сырой» строки. */
    fun parseCode(raw: String): String? {
        if (raw.isBlank()) return null
        Regex("""id=(\d{4})(?:[|&\s]|$)""").find(raw)?.let { return it.groupValues[1] }
        Regex("""^\s*(\d{4})\s*$""").find(raw)?.let { return it.groupValues[1] }
        return null
    }

    fun parseMd5(raw: String): String? =
        Regex("""(?:^|[|&\s])md5=([0-9a-fA-F]{32})(?:[|&\s]|$)""")
            .find(raw)?.groupValues?.get(1)?.lowercase()

    /** @return Bitmap размером [sizePx]×[sizePx] или null, если закодировать не удалось. */
    fun bitmap(content: String, sizePx: Int = 512): Bitmap? = try {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 1
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                pixels[offset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    } catch (e: Exception) {
        null
    }
}
