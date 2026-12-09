package cafe.`as`.taskas.data.local

import android.content.Context

/**
 * Обёртка над [PinVerifier]: читает и сохраняет настройки, делегируя
 * всю логику чистой функции.
 */
class PinStore(private val context: Context) {

    /** true — PIN задан и приложение должно спрашивать его при старте. */
    fun hasPin(): Boolean = SettingsStore.load(context).system.pinHash.isNotBlank()

    /** @param countFailure учитывать ли попытку в счётчике блокировки. */
    fun verify(pin: String, countFailure: Boolean): PinVerifier.Result {
        val settings = SettingsStore.load(context)
        val before = settings.system.copy()
        val result = PinVerifier.verify(settings.system, pin, countFailure)
        if (settings.system != before) {
            // Сохраняем счётчики и, при переходе с legacy-формата, новый хеш.
            SettingsStore.save(context, settings)
        }
        return result
    }

    fun setPin(pin: String): Boolean {
        val settings = SettingsStore.load(context)
        return try {
            PinVerifier.setPin(settings.system, pin)
            SettingsStore.save(context, settings)
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    companion object {
        val PIN_MIN = PinVerifier.PIN_MIN
        val PIN_MAX = PinVerifier.PIN_MAX
    }
}
