package cafe.`as`.taskas.data.server

import java.util.Base64

/**
 * HTTP Basic для Taskas Server.
 *
 * Сервер (и десктоп) кодируют `login:password` в **UTF-8**, поэтому не-ASCII
 * логин/пароль нельзя отправлять через реализацию, которая берёт ISO-8859-1.
 * OkHttp `Credentials.basic` на используемой версии тоже UTF-8, но здесь
 * кодирование явное и покрыто тестом (SRV-01).
 */
object ServerAuth {

    /** Готовое значение для заголовка `Authorization: Basic …`. */
    fun basic(login: String, password: String): String {
        val raw = "$login:$password".toByteArray(Charsets.UTF_8)
        return "Basic " + Base64.getEncoder().encodeToString(raw)
    }
}
