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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/**
 * Фильтр задач для запросов и открытия вкладок.
 *
 * Набор намеренно закрытый: голосовой помощник умеет только «сегодня»,
 * «завтра», «просроченные» и конкретную дату — этого достаточно для v1 и это
 * ровно то, что умеет показывать UI (см. `.audit/voice-assistant-proposal.md`).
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
 * 1. [rules] — детерминированные правила (даты, время, важность, интенты).
 *    Работают мгновенно, офлайн и покрывают типовые формулировки; при низкой
 *    уверенности возвращают `null`, и вызывающий код идёт в LLM.
 * 2. [parseWithLlm] — локальная модель LiteRT-LM (по умолчанию Qwen3-0.6B),
 *    которая отвечает строго одним JSON-объектом по схеме [jsonSchema].
 *
 * Модель НЕ входит в APK: пользователь либо импортирует свой `.litertlm`
 * через SAF ([importModel]), либо скачивает фолбэк ([downloadFallbackModel]).
 *
 * Все методы, читающие/пишущие файлы и запускающие инференс, блокирующие —
 * вызывайте их с `Dispatchers.IO` (для suspend-методов это указано в KDoc).
 */
object AssistantBrain {

    /** Имя файла модели внутри `files/models/`. */
    const val MODEL_FILE_NAME = "assistant.litertlm"

    /** Открытая (ungated) Qwen3-0.6B в формате LiteRT-LM. */
    const val FALLBACK_MODEL_URL =
        "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm"

    /** Ожидаемый размер фолбэка: используется только для прогресса, не для проверки. */
    const val FALLBACK_MODEL_SIZE_BYTES = 613_722_264L

    private const val MODELS_DIR_NAME = "models"
    private const val IMPORT_TEMP_NAME = MODEL_FILE_NAME + ".tmp"
    private const val DOWNLOAD_TEMP_NAME = MODEL_FILE_NAME + ".download.tmp"
    private const val MAX_NUM_TOKENS = 2048
    private const val COPY_BUFFER = 64 * 1024
    private const val PROGRESS_STEP = 256 * 1024

    /**
     * Порог «настоящей» модели. Отсекает случайно выбранные мелкие файлы
     * (zip, обрезанную загрузку): 0.6B Qwen занимает ~585 МБ, 50 МБ — с запасом.
     */
    private const val MIN_MODEL_BYTES = 50L * 1024 * 1024

    /** Один HTTP-клиент на процесс: свой пул соединений и потоки диспетчера. */
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    // --- состояние движка -------------------------------------------------

    private val loadMutex = Mutex()
    private val parseMutex = Mutex()
    private val engineLock = Any()

    @Volatile
    private var engine: Engine? = null

    /** Инкрементируется при [releaseEngine]; защищает от установки «позднего» движка. */
    private var engineGeneration = 0

    // --- чистая логика (покрыта JVM-тестами) ------------------------------

    /**
     * Быстрый детерминированный разбор. Возвращает `null`, если фраза не похожа
     * на команду или уверенности недостаточно — тогда нужен LLM-фолбэк.
     */
    fun rules(text: String, today: LocalDate, now: LocalTime): VoiceIntent? =
        RuleIntentParser.parse(text, today, now)

    /**
     * Полный текстовый промпт (системная инструкция + запрос) одной строкой.
     *
     * Движок использует раздельный вариант: системная инструкция идёт в
     * `ConversationConfig.systemInstruction`, а запрос — в `sendMessage`.
     * Метод оставлен для диагностики/логов и для моделей с одним строковым входом.
     */
    fun buildPrompt(text: String, today: LocalDate): String =
        IntentJson.buildPrompt(text, today)

    /** JSON-схема ответа модели (валидный JSON, для `ResponseFormat.json`). */
    fun jsonSchema(): String = IntentJson.jsonSchema()

    /** Разобрать сырой ответ модели; никогда не бросает, при мусоре вернёт `null`. */
    fun parseLlmJson(raw: String, today: LocalDate): VoiceIntent? =
        IntentJson.parseLlmJson(raw, today)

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

    /**
     * Скачать фолбэк-модель Qwen3-0.6B (~613 МБ) с прогрессом.
     *
     * Работает на `Dispatchers.IO`; [onProgress] вызывается на IO-диспетчере,
     * поэтому UI-обновления из него нужно пробрасывать на главный поток.
     * Загрузка отменяема: при отмене корутины временный файл удаляется.
     *
     * @return готовый файл модели либо ошибку (HTTP, обрыв, размер < 50 МБ).
     */
    suspend fun downloadFallbackModel(
        context: Context,
        onProgress: (receivedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> {
        val directory = modelsDir(context)
        val temp = File(directory, DOWNLOAD_TEMP_NAME)
        val target = File(directory, MODEL_FILE_NAME)
        return try {
            withContext(Dispatchers.IO) {
                if (!directory.isDirectory && !directory.mkdirs()) {
                    throw IOException("Не удалось создать каталог моделей")
                }
                temp.delete()
                val request = Request.Builder()
                    .url(FALLBACK_MODEL_URL)
                    .header("User-Agent", "Taskas-Android")
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Сервер вернул HTTP ${response.code}")
                    }
                    val body = response.body ?: throw IOException("Пустой ответ сервера")
                    val contentLength = body.contentLength()
                    val total = if (contentLength > 0L) {
                        contentLength
                    } else {
                        FALLBACK_MODEL_SIZE_BYTES
                    }
                    var received = 0L
                    var lastReported = 0L
                    onProgress(0L, total)
                    body.byteStream().use { input ->
                        FileOutputStream(temp).use { output ->
                            val buffer = ByteArray(COPY_BUFFER)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                received += read
                                if (received - lastReported >= PROGRESS_STEP) {
                                    lastReported = received
                                    onProgress(received, total)
                                }
                            }
                            output.flush()
                            output.fd.sync()
                        }
                    }
                    if (contentLength > 0L && received != contentLength) {
                        throw IOException("Загрузка неполная: $received из $contentLength байт")
                    }
                    if (received <= MIN_MODEL_BYTES) {
                        throw IOException("Скачанный файл слишком мал: $received байт")
                    }
                    onProgress(received, total)
                    if (!promoteTemp(temp, target)) {
                        throw IOException("Не удалось заменить файл модели")
                    }
                }
            }
            releaseEngine()
            Result.success(target)
        } catch (e: CancellationException) {
            temp.delete()
            throw e
        } catch (e: Exception) {
            temp.delete()
            Result.failure(e)
        }
    }

    // --- движок LiteRT-LM -------------------------------------------------

    /** true, если движок инициализирован и готов принимать запросы. */
    fun isEngineLoaded(): Boolean = engine?.isInitialized() == true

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
