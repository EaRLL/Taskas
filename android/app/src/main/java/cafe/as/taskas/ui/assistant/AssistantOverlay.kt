package cafe.`as`.taskas.ui.assistant

import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import cafe.`as`.taskas.R
import cafe.`as`.taskas.ai.AssistantBrain
import cafe.`as`.taskas.ai.CommandBank
import cafe.`as`.taskas.ai.DeterministicSlots
import cafe.`as`.taskas.ai.NominalActionNormalizer
import cafe.`as`.taskas.ai.TaskTextRefinement
import cafe.`as`.taskas.ai.VoiceFilter
import cafe.`as`.taskas.ai.VoiceIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Минимальный голосовой экран для сценария «за рулём / на ходу».
 *
 * Поведение:
 * - при зажатии микрофона весь фон блюрится, по центру — только круглый орб;
 * - если за 5 секунд не распознано ни слова, показываем короткую ошибку и
 *   закрываем помощник (даже если кнопка ещё зажата);
 * - после отпускания с распознанной речью орб переключается в «обработку»;
 * - для создания задачи и неоднозначного поиска — крупный текст и две кнопки
 *   «Отмена» (красная) / «Подтвердить» (зелёная);
 * - команды фильтра/поиска, не требующие подтверждения, выполняются сразу.
 */
class AssistantOverlay(
    private val activity: ComponentActivity,
    private val actions: Actions
) {

    interface Actions {
        fun hasRecordAudioPermission(): Boolean
        fun requestRecordAudioPermission()
        fun onCreateTask(intent: VoiceIntent.CreateTask): Boolean
        fun onOpenFilter(filter: VoiceFilter, date: LocalDate?)
        fun onSearch(query: String)
    }

    private enum class UiState { IDLE, LISTENING, PROCESSING, RESULT }

    private var root: View? = null
    private var orb: VoiceOrbView? = null
    private var tvAction: TextView? = null
    private var tvValue: TextView? = null
    private var llButtons: View? = null
    private var btnCancel: Button? = null
    private var btnConfirm: Button? = null

    private var recognizer: SpeechRecognizer? = null
    private var state = UiState.IDLE
    private var speechHeard = false
    private var dismissing = false
    private var pendingCreate: VoiceIntent.CreateTask? = null
    private var pendingSearch: String? = null
    /** Сырая фраза, которую банк не понял; сохраняем шаблон после подтверждения. */
    private var pendingLearnRaw: String? = null
    private var blurredContent: View? = null

    private val handler = Handler(Looper.getMainLooper())

    private val noSpeechTimeout = Runnable {
        if (root == null || state != UiState.LISTENING || speechHeard) return@Runnable
        toast(R.string.assistant_no_speech_short)
        dismiss()
    }

    val isVisible: Boolean get() = root != null

    fun show(startListening: Boolean = true) {
        if (root != null) {
            if (startListening && state == UiState.IDLE) startListening()
            return
        }
        if (!AssistantBrain.isModelInstalled(activity)) {
            toast(R.string.assistant_model_not_loaded)
            return
        }
        val decor: ViewGroup = (activity.window.decorView as? ViewGroup)
            ?: activity.findViewById<ViewGroup>(android.R.id.content)
            ?: return
        val view = LayoutInflater.from(activity)
            .inflate(R.layout.view_assistant_overlay, decor, false)
        root = view
        bind(view)
        decor.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        applyBackdrop()
        when {
            !actions.hasRecordAudioPermission() -> actions.requestRecordAudioPermission()
            startListening -> startListening()
            else -> showOnlyOrb(VoiceOrbView.Mode.LISTENING)
        }
    }

    fun dismiss() {
        if (root == null && !dismissing) {
            clearBackdrop()
            return
        }
        if (dismissing) return
        dismissing = true
        handler.removeCallbacks(noSpeechTimeout)
        cancelRecognition()
        val view = root
        root = null
        if (view != null) {
            (view.parent as? ViewGroup)?.removeView(view)
        }
        orb = null
        tvAction = null
        tvValue = null
        llButtons = null
        btnCancel = null
        btnConfirm = null
        pendingCreate = null
        pendingSearch = null
        pendingLearnRaw = null
        state = UiState.IDLE
        speechHeard = false
        clearBackdrop()
        dismissing = false
    }

    fun release() {
        dismiss()
        recognizer = null
    }

    // --- разметка ---------------------------------------------------------

    private fun bind(view: View) {
        orb = view.findViewById(R.id.voiceOrb)
        tvAction = view.findViewById(R.id.tvAssistantAction)
        tvValue = view.findViewById(R.id.tvAssistantValue)
        llButtons = view.findViewById(R.id.llAssistantButtons)
        btnCancel = view.findViewById(R.id.btnAssistantCancel)
        btnConfirm = view.findViewById(R.id.btnAssistantConfirm)
        btnCancel?.setOnClickListener { dismiss() }
        view.setOnClickListener { /* поглощаем касания фона */ }
    }

    private fun applyBackdrop() {
        val content = activity.findViewById<View>(android.R.id.content) ?: return
        blurredContent = content
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            content.setRenderEffect(
                RenderEffect.createBlurEffect(32f, 32f, Shader.TileMode.CLAMP)
            )
        } else {
            // На старых API системного блюра нет — хотя бы плотный скрим.
            root?.setBackgroundColor(0xB3000000.toInt())
        }
    }

    private fun clearBackdrop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blurredContent?.setRenderEffect(null)
        }
        blurredContent = null
    }

    // --- состояния --------------------------------------------------------

    private fun showOnlyOrb(mode: VoiceOrbView.Mode) {
        orb?.visibility = View.VISIBLE
        orb?.setMode(mode)
        tvAction?.visibility = View.GONE
        tvValue?.visibility = View.GONE
        llButtons?.visibility = View.GONE
    }

    private fun showResultText(action: String, value: String) {
        state = UiState.RESULT
        orb?.visibility = View.GONE
        tvAction?.apply {
            visibility = View.VISIBLE
            text = action
            textSize = 16f
            typeface = Typeface.DEFAULT
            alpha = 0.8f
        }
        tvValue?.apply {
            visibility = View.VISIBLE
            text = value
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            alpha = 1f
        }
        llButtons?.visibility = View.VISIBLE
    }

    private fun showButtons(
        cancelText: String,
        confirmText: String,
        onConfirm: () -> Unit
    ) {
        llButtons?.visibility = View.VISIBLE
        btnCancel?.text = cancelText
        btnCancel?.setOnClickListener { dismiss() }
        btnConfirm?.text = confirmText
        btnConfirm?.isEnabled = true
        btnConfirm?.setOnClickListener { onConfirm() }
    }

    private fun showCreateConfirmation(intent: VoiceIntent.CreateTask) {
        pendingCreate = intent
        pendingSearch = null
        val due = dueLabel(intent.dueDate)
        val action = when {
            intent.important && due != null ->
                activity.getString(R.string.assistant_add_important_task_on, due)
            intent.important -> activity.getString(R.string.assistant_add_important_task)
            due != null -> activity.getString(R.string.assistant_add_task_on, due)
            else -> activity.getString(R.string.assistant_add_task)
        }
        showResultText(action, intent.text)
        showButtons(
            cancelText = activity.getString(R.string.assistant_cancel),
            confirmText = activity.getString(R.string.assistant_confirm),
            onConfirm = {
                val task = pendingCreate ?: return@showButtons
                val learnRaw = pendingLearnRaw
                if (actions.onCreateTask(task)) {
                    if (learnRaw != null) {
                        CommandBank.learn(activity, learnRaw, task)
                    }
                    pendingLearnRaw = null
                    dismiss()
                } else {
                    toast(R.string.assistant_task_added_failed)
                }
            }
        )
    }

    private fun showSearchConfirmation(query: String) {
        pendingCreate = null
        pendingSearch = query
        showResultText(activity.getString(R.string.assistant_search_confirm), query)
        showButtons(
            cancelText = activity.getString(R.string.assistant_cancel),
            confirmText = activity.getString(R.string.assistant_confirm),
            onConfirm = {
                actions.onSearch(query)
                dismiss()
            }
        )
    }

    // --- распознавание ----------------------------------------------------

    fun startListening(force: Boolean = false) {
        if (root == null) return
        if (state == UiState.PROCESSING && !force) return
        if (!AssistantBrain.isModelInstalled(activity)) {
            toast(R.string.assistant_model_not_loaded)
            dismiss()
            return
        }
        if (!actions.hasRecordAudioPermission()) {
            actions.requestRecordAudioPermission()
            return
        }
        cancelRecognition()
        pendingCreate = null
        pendingSearch = null
        pendingLearnRaw = null
        speechHeard = false
        state = UiState.LISTENING
        showOnlyOrb(VoiceOrbView.Mode.LISTENING)
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            toast(R.string.assistant_no_recognizer)
            dismiss()
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        val rec = try {
            SpeechRecognizer.createSpeechRecognizer(activity)
        } catch (e: Exception) {
            toast(R.string.assistant_no_recognizer)
            dismiss()
            return
        }
        recognizer = rec
        rec.setRecognitionListener(recognitionListener)
        try {
            rec.startListening(intent)
        } catch (e: Exception) {
            toast(R.string.assistant_no_recognizer)
            dismiss()
            return
        }
        handler.removeCallbacks(noSpeechTimeout)
        handler.postDelayed(noSpeechTimeout, NO_SPEECH_TIMEOUT_MS)
    }

    fun stopAndProcess() {
        if (root == null) return
        handler.removeCallbacks(noSpeechTimeout)
        if (state != UiState.LISTENING) return
        if (!speechHeard) {
            // Отпустили, ничего не сказав: не ждём пять секунд, сразу закрываем.
            toast(R.string.assistant_no_speech_short)
            dismiss()
            return
        }
        state = UiState.PROCESSING
        showOnlyOrb(VoiceOrbView.Mode.PROCESSING)
        try {
            recognizer?.stopListening()
        } catch (e: Exception) {
            dismiss()
        }
    }

    fun onMicPermissionResult(granted: Boolean) {
        if (root == null) return
        if (granted) {
            startListening()
        } else {
            toast(R.string.assistant_mic_denied)
            dismiss()
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: android.os.Bundle?) = Unit
        override fun onBeginningOfSpeech() {
            speechHeard = true
            handler.removeCallbacks(noSpeechTimeout)
        }

        override fun onRmsChanged(rmsdB: Float) {
            orb?.setLevel((rmsdB.coerceIn(-2f, 10f) + 2f) / 12f)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            if (root == null || dismissing) return
            handler.removeCallbacks(noSpeechTimeout)
            if (state != UiState.LISTENING && state != UiState.PROCESSING) return
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    actions.requestRecordAudioPermission()
                }
                SpeechRecognizer.ERROR_CLIENT -> {
                    // Отмена/уничтожение распознавателя — ничего не показываем.
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    toast(R.string.assistant_no_speech_short)
                    dismiss()
                }
                else -> {
                    toast(R.string.assistant_no_speech_short)
                    dismiss()
                }
            }
        }

        override fun onPartialResults(partialResults: android.os.Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) speechHeard = true
            handler.removeCallbacks(noSpeechTimeout)
        }

        override fun onResults(results: android.os.Bundle?) {
            if (root == null || dismissing) return
            handler.removeCallbacks(noSpeechTimeout)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) {
                toast(R.string.assistant_no_speech_short)
                dismiss()
                return
            }
            process(text)
        }

        override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit
    }

    private fun cancelRecognition() {
        val rec = recognizer ?: return
        recognizer = null
        try {
            rec.cancel()
        } catch (e: Exception) {
            // ignore
        }
        try {
            rec.destroy()
        } catch (e: Exception) {
            // ignore
        }
    }

    // --- обработка --------------------------------------------------------

    /**
     * Только для debug-сборки: прогнать уже распознанный текст через тот же
     * путь, что и голос (подтверждение/поиск/фильтр). Вызывается из
     * [AssistantDebugBridge]; в release receiver отсутствует.
     */
    fun processCommandForTest(text: String) {
        android.util.Log.d("TaskasVoice", "processCommandForTest: text=$text root=${root != null}")
        if (root == null) show(startListening = false)
        if (root == null) return
        process(text)
    }

    private fun process(text: String) {
        cancelRecognition()
        if (root == null) return
        state = UiState.PROCESSING
        showOnlyOrb(VoiceOrbView.Mode.PROCESSING)
        val raw = text.trim()
        activity.lifecycleScope.launch {
            val today = LocalDate.now()
            val now = LocalTime.now()
            // Банк шаблонов из SQLite — быстрый и офлайн-путь. Модель
            // подключается только если шаблон не найден или черновик требует
            // нормализации.
            val bank = CommandBank.match(activity, raw, today, now)
            val draft = bank?.first
            var intent = draft
            var usedLlm = false
            if (draft is VoiceIntent.CreateTask && draft.needsLlm &&
                AssistantBrain.isModelInstalled(activity)
            ) {
                // Правила собрали черновик, но оборот сложный («чтобы я сходил»,
                // «о звонке Петрову»). Просим модель нормализовать формулировку;
                // если она не справилась — оставляем аккуратный черновик правил.
                val loaded = withContext(Dispatchers.IO) {
                    AssistantBrain.loadEngine(activity)
                }
                if (root == null) return@launch
                if (loaded.isSuccess) {
                    val refined = withContext(Dispatchers.IO) {
                        AssistantBrain.parseWithLlm(activity, raw, today)
                    }
                    android.util.Log.d(
                        "TaskasVoice",
                        "refined=$refined draft=${draft.text}"
                    )
                    if (refined is VoiceIntent.CreateTask &&
                        TaskTextRefinement.isAcceptable(refined.text, raw, draft.text)
                    ) {
                        intent = refined.copy(
                            // Даты/время правил надёжнее: 1B-модель иногда
                            // путает день недели. Модель дополняет только то,
                            // чего правила не нашли.
                            dueDate = draft.dueDate ?: refined.dueDate,
                            time = draft.time ?: refined.time,
                            important = refined.important || draft.important,
                            needsLlm = false
                        )
                        usedLlm = true
                    } else {
                        // Модель вернула сырую фразу или пример из промпта —
                        // остаёмся на черновике правил, но переводим
                        // существительное-действие в инфинитив.
                        android.util.Log.d(
                            "TaskasVoice",
                            "refined rejected, fallback draft=${draft.text}"
                        )
                        intent = fallbackDraft(draft)
                    }
                } else {
                    intent = fallbackDraft(draft)
                }
            } else if (draft == null) {
                usedLlm = true
                val loaded = withContext(Dispatchers.IO) {
                    AssistantBrain.loadEngine(activity)
                }
                if (root == null) return@launch
                if (loaded.isFailure) {
                    toast(R.string.assistant_model_load_error)
                    dismiss()
                    return@launch
                }
                intent = withContext(Dispatchers.IO) {
                    AssistantBrain.parseWithLlm(activity, raw, today)
                }
            }
            if (root == null) return@launch
            // Если модель не установлена/не справилась, но черновик всё ещё
            // требует нормализации, переводим его в инфинитив локально.
            val create = intent
            if (create is VoiceIntent.CreateTask && create.needsLlm) {
                intent = fallbackDraft(create)
            }
            when (val result = intent) {
                is VoiceIntent.CreateTask -> {
                    // Дата/время из сырой фразы всегда важнее ответа модели:
                    // Gemma 1B иногда копирует пятницу из few-shot примера,
                    // даже если пользователь сказал «в среду» или «в четверг».
                    val normalized = DeterministicSlots.apply(result, raw, today, now)
                    // Учим оболочку после любого подтверждения, даже если
                    // фразу уже покрыл встроенный шаблон: пользователь должен
                    // видеть её в «Изучено» и накапливать свой банк.
                    pendingLearnRaw = raw
                    // Gemma 1B иногда «залипает» на примерах из промпта и
                    // придумывает задачу из воздуха. Если во фразе нет даже
                    // намёка на задачу и нет общих слов с текстом — это не
                    // создание, а непонятная команда: предлагаем поиск.
                    if (usedLlm && !hasTaskSignal(raw) &&
                        !TaskTextRefinement.sharesWords(normalized.text, raw)
                    ) {
                        showSearchConfirmation(raw)
                    } else {
                        showCreateConfirmation(normalized)
                    }
                }
                is VoiceIntent.SearchTasks -> {
                    actions.onSearch(result.query)
                    if (draft == null) {
                        CommandBank.learn(activity, raw, result)
                    }
                    dismiss()
                }
                is VoiceIntent.OpenFilter -> {
                    actions.onOpenFilter(result.filter, result.date)
                    dismiss()
                }
                is VoiceIntent.QueryTasks -> {
                    // Для «покажи/что у меня…» не задаём лишних вопросов:
                    // сразу открываем соответствующий фильтр.
                    actions.onOpenFilter(result.filter, result.date)
                    dismiss()
                }
                is VoiceIntent.Unknown, null -> showSearchConfirmation(raw)
            }
        }
    }

    /** Есть ли во фразе явный признак задачи/действия (не только «бла бла»). */
    private fun hasTaskSignal(text: String): Boolean =
        TASK_SIGNAL.containsMatchIn(text)

    /** Черновик правил с локальной нормализацией «о звонке» → «Позвонить». */
    private fun fallbackDraft(draft: VoiceIntent.CreateTask): VoiceIntent.CreateTask =
        draft.copy(
            text = NominalActionNormalizer.normalize(draft.text) ?: draft.text,
            needsLlm = false
        )

    // --- утилиты ----------------------------------------------------------

    private fun dueLabel(date: LocalDate?): String? {
        if (date == null) return null
        val today = LocalDate.now()
        return when (date) {
            today -> "сегодня"
            today.plusDays(1) -> "завтра"
            today.plusDays(2) -> "послезавтра"
            else -> DateTimeFormatter.ofPattern("d MMMM", Locale("ru")).format(date)
        }
    }

    private fun toast(resId: Int) {
        Toast.makeText(activity, resId, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val NO_SPEECH_TIMEOUT_MS = 5_000L

        /** Грубый признак осмысленной задачи: глагол/слово про задачи. */
        val TASK_SIGNAL = Regex(
            """(?i)(?:задач|задани|напомн|дел[оа]|план|созда|добав|запиш|постав|""" +
                """сдела|куп|позвон|отправ|провер|оплат|забра|напис|встрет|сход|""" +
                """надо|нужно|необходим|важн|срочн|remind|task|todo)"""
        )
    }
}
