package cafe.`as`.taskas.ai

import android.content.Context
import android.net.Uri
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime

/**
 * Фильтр задач для запросов и открытия вкладок.
 *
 * Набор намеренно закрытый: голосовой помощник умеет только «сегодня»,
 * «завтра», «просроченные» и конкретную дату — этого достаточно, и это ровно
 * то, что умеет показывать UI.
 */
enum class VoiceFilter { TODAY, TOMORROW, OVERDUE, DATE }

/**
 * Разобранная голосовая команда. Ничего не пишет в базу: сначала карточка
 * подтверждения в UI, потом обычный `commitTask`.
 */
sealed interface VoiceIntent {
    data class CreateTask(
        val text: String,
        val important: Boolean,
        val dueDate: LocalDate?,
        val time: LocalTime?,
        /**
         * Правила смогли собрать задачу, но формулировка требует нормализации
         * моделью (придаточные «чтобы я…», «о звонке Петрову» и т.п.).
         * Если модель недоступна, используется этот же вариант как fallback.
         */
        val needsLlm: Boolean = false
    ) : VoiceIntent

    data class QueryTasks(val filter: VoiceFilter, val date: LocalDate?) : VoiceIntent

    data class OpenFilter(val filter: VoiceFilter, val date: LocalDate?) : VoiceIntent

    /**
     * Поиск по задачам. [query] уже нормализован под строку поиска главного
     * экрана: `@метка`, `#хештег` или обычный текст.
     */
    data class SearchTasks(val query: String) : VoiceIntent

    data class Unknown(val reason: String) : VoiceIntent
}

/**
 * «Мозг» голосового помощника Taskas.
 *
 * Двухступенчатый разбор:
 * 1. Детерминированные правила (`RuleIntentParser`): даты, время, важность,
 *    интенты. Работают мгновенно, офлайн и покрывают типовые формулировки; при
 *    низкой уверенности возвращают `null`, и вызывающий код идёт в LLM.
 * 2. [parseWithLlm] — локальная модель LiteRT-LM (по умолчанию Qwen3-0.6B),
 *    которая отвечает строго одним JSON-объектом по схеме [jsonSchema].
 *
 * Модель НЕ входит в APK: пользователь импортирует свой `.litertlm`
 * через SAF ([importModel]).
 *
 * Все методы, читающие/пишущие файлы и запускающие инференс, блокирующие —
 * вызывайте их с `Dispatchers.IO` (для suspend-методов это указано в KDoc).
 */
object AssistantBrain {

    /** Имя файла модели внутри `files/models/`. */
    const val MODEL_FILE_NAME = "assistant.litertlm"

    private const val MODELS_DIR_NAME = "models"
    private const val IMPORT_TEMP_NAME = MODEL_FILE_NAME + ".tmp"
    private const val DOWNLOAD_TEMP_NAME = MODEL_FILE_NAME + ".download.tmp"
    private const val MAX_NUM_TOKENS = 2048
    private const val COPY_BUFFER = 64 * 1024

    /**
     * Порог «настоящей» модели. Отсекает случайно выбранные мелкие файлы
     * (zip, обрезанную загрузку): 0.6B Qwen занимает ~585 МБ, 50 МБ — с запасом.
     */
    private const val MIN_MODEL_BYTES = 50L * 1024 * 1024

    // --- состояние движка -------------------------------------------------

    private val loadMutex = Mutex()
    private val parseMutex = Mutex()
    private val engineLock = Any()

    @Volatile
    private var engine: Engine? = null

    /** Инкрементируется при [releaseEngine]; защищает от установки «позднего» движка. */
    private var engineGeneration = 0

    /** JSON-схема ответа модели (валидный JSON, для `ResponseFormat.json`). */
    fun jsonSchema(): String = IntentJson.jsonSchema()

    // --- файлы модели -----------------------------------------------------

    /** `files/models/assistant.litertlm` — единственный ожидаемый путь модели. */
    fun modelFile(context: Context): File = File(modelsDir(context), MODEL_FILE_NAME)

    /** Модель установлена и её размер правдоподобен (больше 50 МБ). */
    fun isModelInstalled(context: Context): Boolean =
        modelSizeBytes(context) > MIN_MODEL_BYTES

    /** Размер установленной модели в байтах; 0, если файла нет. */
    fun modelSizeBytes(context: Context): Long {
        val file = modelFile(context)
        return if (file.isFile) file.length() else 0L
    }

    /**
     * Импортировать выбранный пользователем `.litertlm` в `files/models/`.
     *
     * Копирование идёт в `assistant.litertlm.tmp`, затем файл атомарно
     * подменяет старый (rename; при неудаче — удаление старого и повторный
     * rename). Старая модель удаляется только после успешной записи новой.
     *
     * Блокирующий метод на сотни мегабайт: вызывайте на `Dispatchers.IO`.
     *
     * @return размер установленного файла либо ошибку (мал размер, нет доступа).
     */
    fun importModel(context: Context, uri: Uri): Result<Long> {
        val directory = modelsDir(context)
        val temp = File(directory, IMPORT_TEMP_NAME)
        return try {
            if (!directory.isDirectory && !directory.mkdirs()) {
                throw IOException("Не удалось создать каталог моделей")
            }
            temp.delete()
            var copied = 0L
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Не удалось открыть выбранный файл")
            input.use { source ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(COPY_BUFFER)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            if (copied <= MIN_MODEL_BYTES) {
                temp.delete()
                throw IOException("Файл модели слишком мал: $copied байт (нужно больше 50 МБ)")
            }
            if (!promoteTemp(temp, modelFile(context))) {
                temp.delete()
                throw IOException("Не удалось заменить файл модели")
            }
            // Движок может держать старый файл открытым — освобождаем, чтобы
            // следующий loadEngine() поднял уже новую модель.
            releaseEngine()
            Result.success(copied)
        } catch (e: Exception) {
            temp.delete()
            Result.failure(e)
        }
    }

    /** Удалить модель и временные файлы; безопасно вызывать при незагруженном движке. */
    fun deleteModel(context: Context) {
        releaseEngine()
        val directory = modelsDir(context)
        File(directory, MODEL_FILE_NAME).delete()
        File(directory, IMPORT_TEMP_NAME).delete()
        File(directory, DOWNLOAD_TEMP_NAME).delete()
    }

    // --- движок LiteRT-LM -------------------------------------------------

    /**
     * Загрузить модель в движок на текущем диспетчере (вызывайте на IO).
     *
     * Сначала пробует GPU, затем CPU — на части устройств GPU-делегат LiteRT-LM
     * не поднимается, и это не должно ломать помощника. Никогда не бросает:
     * ошибка возвращается в [Result]. Повторный вызов при уже загруженном
     * движке — no-op.
     */
    suspend fun loadEngine(context: Context): Result<Unit> = loadMutex.withLock {
        val existing = engine
        if (existing != null && existing.isInitialized()) {
            return@withLock Result.success(Unit)
        }
        synchronized(engineLock) {
            if (engine === existing) engine = null
        }
        if (existing != null) runCatching { existing.close() }

        val file = modelFile(context)
        if (!file.isFile || file.length() <= 0L) {
            return@withLock Result.failure(
                IllegalStateException("Модель не установлена: ${file.absolutePath}")
            )
        }

        val generation = synchronized(engineLock) { engineGeneration }
        var lastError: Throwable? = null

        for (backend in listOf<Backend>(Backend.GPU(), Backend.CPU())) {
            currentCoroutineContext().ensureActive()
            var candidate: Engine? = null
            var installed = false
            try {
                val config = EngineConfig(
                    modelPath = file.absolutePath,
                    backend = backend,
                    cacheDir = context.cacheDir.absolutePath,
                    maxNumTokens = MAX_NUM_TOKENS
                )
                val created = Engine(config)
                candidate = created
                created.initialize()
                currentCoroutineContext().ensureActive()
                synchronized(engineLock) {
                    if (engineGeneration == generation) {
                        engine = created
                        installed = true
                    }
                }
            } catch (e: CancellationException) {
                runCatching { candidate?.close() }
                throw e
            } catch (t: Throwable) {
                lastError = t
            }

            if (installed) return@withLock Result.success(Unit)
            runCatching { candidate?.close() }

            // Инициализация прошла, но releaseEngine() успел сбросить состояние:
            // не устанавливаем устаревший движок.
            if (lastError == null) {
                return@withLock Result.failure(
                    CancellationException("Загрузка движка отменена")
                )
            }
        }

        Result.failure(lastError ?: IllegalStateException("Не удалось загрузить модель"))
    }

    /**
     * Освободить движок и сбросить состояние. Идемпотентно (закрывает ровно один
     * раз); не вызывайте во время выполнения [parseWithLlm].
     */
    fun releaseEngine() {
        val old: Engine?
        synchronized(engineLock) {
            old = engine
            engine = null
            engineGeneration++
        }
        if (old != null) runCatching { old.close() }
    }

    /**
     * Разобрать фразу локальной моделью.
     *
     * Требует успешного [loadEngine] (иначе `null`). Создаёт свежую
     * `Conversation` на каждый запрос (история не копится), включает
     * принудительный JSON-ответ по [jsonSchema], закрывает разговор после
     * ответа. Инференс блокирующий и выполняется на `Dispatchers.IO`.
     *
     * Любая ошибка (нет модели, OOM, JNI, таймаут) превращается в `null`;
     * никогда не бросает.
     */
    suspend fun parseWithLlm(context: Context, text: String, today: LocalDate): VoiceIntent? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (!modelFile(context).isFile) return null
        val active = engine ?: return null
        if (!active.isInitialized()) return null

        return parseMutex.withLock {
            withContext(Dispatchers.IO) {
                var conversation: Conversation? = null
                try {
                    val config = ConversationConfig(
                        systemInstruction = Contents.of(IntentJson.systemPrompt(today)),
                        samplerConfig = SamplerConfig(
                            topK = 10,
                            topP = 0.9,
                            temperature = 0.0
                        ),
                        thinkingConfig = ThinkingConfig(false, 0),
                        // Без этого флага sendMessage(responseFormat=) бросает
                        // "response_format cannot be used unless enableResponseFormat=True".
                        enableResponseFormat = true
                    )
                    val created = active.createConversation(config)
                    conversation = created
                    val message = created.sendMessage(
                        trimmed,
                        responseFormat = ResponseFormat.json(jsonSchema())
                    )
                    val raw = message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString(separator = "") { it.text }
                    IntentJson.parseLlmJson(raw, today)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    null
                } finally {
                    runCatching { conversation?.close() }
                }
            }
        }
    }

    // --- внутреннее -------------------------------------------------------

    private fun modelsDir(context: Context): File =
        File(context.filesDir, MODELS_DIR_NAME)

    /**
     * Подменить [target] заранее записанным [temp].
     *
     * `File.renameTo` на Android внутри одного раздела заменяет существующий
     * файл. Если ФС отказала — удаляем старый только после успешной записи
     * temp и пробуем ещё раз (окно без файла минимально).
     */
    private fun promoteTemp(temp: File, target: File): Boolean {
        if (temp.renameTo(target)) return true
        if (target.exists() && !target.delete()) return false
        return temp.renameTo(target)
    }
}
