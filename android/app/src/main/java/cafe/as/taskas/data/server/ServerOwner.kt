package cafe.`as`.taskas.data.server

import java.security.MessageDigest

/**
 * Отпечаток владельца серверных данных: SHA-256 от нормализованных
 * «URL\nлогин». Пароль в отпечаток не входит — его смена владельца не меняет.
 *
 * Нормализация та же, что в Windows (`AppSync.cpp`,
 * `NormalizeOwnerUrl`/`NormalizeOwnerLogin`), и учитывает, что сервер
 * сравнивает `users.login` без учёта регистра (`utf8mb4_unicode_ci`):
 * - URL: trim, убрать завершающие `/`, схему и хост (до первого `/`, `?` или
 *   `#` после `://`) привести к нижнему регистру ASCII; путь и query
 *   сохраняют регистр;
 * - логин: trim + нижний регистр ASCII.
 *
 * Поэтому `https://Host.Example/Taskas` и `https://host.example/Taskas`,
 * `Alice` и `alice` дают один владелец, а другой путь или логин — другой.
 */
object ServerOwner {

    /** Нормализованный URL владельца (см. правило в KDoc объекта). */
    fun normalizeUrl(raw: String): String {
        var url = raw.trim().trimEnd('/')
        val scheme = url.indexOf("://")
        if (scheme >= 0) {
            var hostEnd = url.length
            for (sep in charArrayOf('/', '?', '#')) {
                val idx = url.indexOf(sep, scheme + 3)
                if (idx in 0 until hostEnd) hostEnd = idx
            }
            url = asciiLower(url.substring(0, hostEnd)) + url.substring(hostEnd)
        }
        return url
    }

    /** Нормализованный логин владельца: trim + нижний регистр ASCII. */
    fun normalizeLogin(raw: String): String = asciiLower(raw.trim())

    /** SHA-256 (hex, нижний регистр) от `normalizeUrl(baseUrl) + "\n" + normalizeLogin(login)`. */
    fun key(baseUrl: String, login: String): String {
        val raw = normalizeUrl(baseUrl) + "\n" + normalizeLogin(login)
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun asciiLower(value: String): String {
        val sb = StringBuilder(value.length)
        for (c in value) {
            sb.append(if (c in 'A'..'Z') c + ('a' - 'A') else c)
        }
        return sb.toString()
    }
}
