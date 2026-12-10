package cafe.`as`.taskas.data.local

import android.content.Context

/**
 * Ошибка чтения/сохранения настроек PIN.
 *
 * Это реализация [PinVerifier.Result] в том же пакете (sealed-иерархия):
 * настройки недоступны — нельзя ни пускать, ни предлагать создание PIN.
 */
data object PinStorageError : PinVerifier.Result

/**
 * Обёртка над [PinVerifier]: читает и сохраняет настройки, делегируя
 * всю логику чистой функции.
 *
 * Ошибка чтения настроек не трактуется как «PIN не задан»: [hasPinResult]
 * возвращает [LoadResult.Failure], [verify] — [PinStorageError].
 * Экран PIN обязан закрыть доступ, а не предлагать создать новый PIN.
 */
class PinStore(private val context: Context) {

    /**
     * true — PIN задан и приложение должно спрашивать его при старте;
     * [LoadResult.Failure] — состояние неизвестно, создавать PIN нельзя.
     */
    fun hasPinResult(): LoadResult<Boolean> = when (val loaded = SettingsStore.loadResult(context)) {
        is LoadResult.Success -> LoadResult.Success(
            loaded.value.system.pinHash.isNotBlank(),
            empty = loaded.empty
        )
        is LoadResult.Failure -> loaded
    }

    /**
     * Совместимый вариант: при ошибке хранилища возвращает false.
     * Для решения «показывать PIN/создание» использовать [hasPinResult].
     */
    fun hasPin(): Boolean = (hasPinResult() as? LoadResult.Success)?.value ?: false

    /** @param countFailure учитывать ли попытку в счётчике блокировки. */
    fun verify(pin: String, countFailure: Boolean): PinVerifier.Result {
        val settings = when (val loaded = SettingsStore.loadResult(context)) {
            is LoadResult.Success -> loaded.value
            is LoadResult.Failure -> return PinStorageError
        }
        val before = settings.system.copy()
        val result = PinVerifier.verify(settings.system, pin, countFailure)
        if (settings.system != before) {
            // Сохраняем счётчики неудач/блокировки и определённую длину PIN.
            SettingsStore.save(context, settings)
        }
        return result
    }

    /** Задать PIN. Ошибка чтения/сохранения настроек — false, без записи дефолтов. */
    fun setPin(pin: String): Boolean {
        val settings = when (val loaded = SettingsStore.loadResult(context)) {
            is LoadResult.Success -> loaded.value
            is LoadResult.Failure -> return false
        }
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
