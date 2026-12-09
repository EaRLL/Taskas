package cafe.`as`.taskas.ui.share

import cafe.`as`.taskas.R
import cafe.`as`.taskas.util.QrCode

/**
 * Правила поля «код» в «Обмене файлами»: **во всех режимах — 4 цифры**.
 *
 * Сервер Taskas отдаёт `short_code` (0000–9999, уникальный среди живых файлов);
 * другого идентификатора для пользователя нет. Поэтому поле, подсказки, QR и
 * парсинг одинаковы для прежнего облачного режима и сервера Taskas.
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
