package cafe.`as`.taskas.ui.share

import cafe.`as`.taskas.R
import cafe.`as`.taskas.util.QrCode

/**
 * Правила поля «код» в «Обмене файлами»: **во всех режимах — 4 цифры**.
 *
 * Сервер Taskas отдаёт `short_code` (0000–9999, уникальный среди живых файлов);
 * другого идентификатора для пользователя нет.
 *
 * Вынесено из Activity отдельным объектом, чтобы покрыть JVM-тестами.
 */
object ShareInput {

    const val CODE_LENGTH = 4

    private val CODE_RE = Regex("[0-9]{4}")

    fun maxLength(): Int = CODE_LENGTH

    fun hintRes(): Int = R.string.share_id_hint

    fun badIdRes(): Int = R.string.share_bad_id

    /** Достать 4-значный код из ввода/QR (`TASKAS|id=1234|md5=...` тоже подходит). */
    fun parseCode(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        return QrCode.parseCode(text)?.takeIf { CODE_RE.matches(it) }
    }

    /** Ожидаемый MD5 содержимого из QR (`md5=<32hex>`), null — не задан. */
    fun parseMd5(raw: String): String? = QrCode.parseMd5(raw.trim())

    /**
     * Ожидаемый MD5 из отсканированного QR, привязанный к распознанному коду.
     *
     * Поле ввода хранит только 4 цифры, поэтому MD5 нельзя взять из его текста:
     * он запоминается отдельно вместе с кодом, который был в том же QR. Ручная
     * правка поля или новый скан рвут привязку — чужой MD5 не применяется ни к
     * исправленному коду, ни к коду, введённому вручную.
     */
    class ScanBinding {
        private var boundCode: String? = null
        private var boundMd5: String? = null

        /** Запомнить результат сканирования; вернуть 4-значный код или null. */
        fun onScanned(raw: String): String? {
            val code = parseCode(raw)
            boundCode = code
            boundMd5 = if (code == null) null else parseMd5(raw)
            return code
        }

        /** Текст поля изменился: привязка жива, только пока он равен распознанному коду. */
        fun onFieldTextChanged(text: String) {
            val code = boundCode ?: return
            if (text.trim() != code) clear()
        }

        /** Ожидаемый MD5 для загрузки [code]; null — код введён вручную или изменён. */
        fun expectedMd5For(code: String): String? =
            if (boundCode != null && boundCode == code) boundMd5 else null

        fun clear() {
            boundCode = null
            boundMd5 = null
        }
    }

    /**
     * Нормализовать `code` из ответа сервера (`"0042"` — сохранить ведущие нули).
     * Пустая строка/не 4 цифры — кода нет (сервер ещё старой версии).
     */
    fun normalizeServerCode(raw: String?): String? {
        if (raw == null) return null
        val value = raw.trim()
        if (value.isEmpty()) return null
        val digits = value.filter { it.isDigit() }
        if (digits.length == CODE_LENGTH && digits == value) return digits
        // Сервер может отдать число без ведущих нулей — дополняем.
        if (digits.length in 1..4 && digits == value) return digits.padStart(CODE_LENGTH, '0')
        return null
    }

    /** Единая функция показа результата: 4-значный код + QR с ним. */
    fun qrPayload(code: String, contentMd5: String): String = QrCode.payload(code, contentMd5)
}
