package cafe.`as`.taskas.ui.main

import cafe.`as`.taskas.data.local.LocalWriteTracker
import cafe.`as`.taskas.data.local.LoadResult
import cafe.`as`.taskas.data.local.SnapshotSavePolicy
import android.app.DatePickerDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.local.SettingsStore
import cafe.`as`.taskas.data.local.SyncStateStore
import cafe.`as`.taskas.data.local.TasksStore
import cafe.`as`.taskas.data.model.AppSettings
import cafe.`as`.taskas.data.model.ServerSettings
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TaskPriority
import cafe.`as`.taskas.data.model.TaskState
import cafe.`as`.taskas.data.model.TasksFile
import cafe.`as`.taskas.data.model.Tombstones
import cafe.`as`.taskas.data.server.ServerClient
import cafe.`as`.taskas.data.server.ServerConfig
import cafe.`as`.taskas.data.server.ServerException
import cafe.`as`.taskas.data.server.ServerSyncManager
import cafe.`as`.taskas.ai.VoiceFilter
import cafe.`as`.taskas.ai.VoiceIntent
import cafe.`as`.taskas.notifications.ReminderManager
import cafe.`as`.taskas.notifications.ReminderPlanner
import cafe.`as`.taskas.ui.assistant.AssistantOverlay
import cafe.`as`.taskas.ui.calendar.CalendarActivity
import cafe.`as`.taskas.util.DateUtils
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import cafe.`as`.taskas.util.TextUtils
import com.google.android.flexbox.FlexboxLayout
import cafe.`as`.taskas.ui.notes.NotesActivity

class MainActivity : AppCompatActivity() {

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var rvTasks: RecyclerView
    private lateinit var tvCalendarMonth: TextView
    private lateinit var btnCalendarExpand: ImageButton
    private var calendarExpanded: Boolean = false
    private lateinit var llCalendarGrid: LinearLayout
    private lateinit var llFilters: com.google.android.flexbox.FlexboxLayout
    private lateinit var adapter: TaskAdapter
    private lateinit var btnSync: ImageButton
    private lateinit var fabVoice: com.google.android.material.floatingactionbutton.FloatingActionButton
    private lateinit var navAssistant: TextView

    private var allTasks: List<Task> = emptyList()
    private var taskLoadErrorShown = false
    private var activeFilter: Filter = Filter.ALL
    private var showCompleted = true
    private var syncAnimator: android.animation.ObjectAnimator? = null
    private lateinit var swipeRefresh: androidx.swiperefreshlayout.widget.SwipeRefreshLayout

    /** Запрос POST_NOTIFICATIONS показываем не чаще одного раза за жизнь экрана. */
    private var notificationPermissionRequested = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                R.string.settings_notifications_permission_denied,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // --- Голосовой помощник ---

    private var assistantOverlay: AssistantOverlay? = null

    private val assistantMicPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> assistantOverlay?.onMicPermissionResult(granted) }

    private val assistantActions = object : AssistantOverlay.Actions {
        override fun hasRecordAudioPermission(): Boolean =
            ContextCompat.checkSelfPermission(
                this@MainActivity,
                android.Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

        override fun requestRecordAudioPermission() {
            assistantMicPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
        }

        override fun onCreateTask(intent: VoiceIntent.CreateTask): Boolean =
            createTaskFromAssistant(intent)

        override fun onOpenFilter(filter: VoiceFilter, date: java.time.LocalDate?) {
            closeAssistant()
            if (filter == VoiceFilter.DATE) {
                openCalendarAt(date)
            } else {
                applyAssistantFilter(filter)
            }
        }

        override fun onSearch(query: String) {
            closeAssistant()
            applyAssistantSearch(query)
        }
    }

    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageButton
    private var searchQuery: String = ""

    private lateinit var btnSearchIcon: ImageButton
    private lateinit var llSearchField: LinearLayout

    /** Фильтры взаимоисключающие, как в TaskFilters.tsx: «Последние» — тоже фильтр. */
    private enum class Filter { ALL, OVERDUE, TODAY, TOMORROW, RECENT }

    companion object {
        /** Текст/ссылка из системного «Поделиться». */
        const val EXTRA_SHARE_TEXT = "cafe.as.taskas.extra.SHARE_TEXT"

        /** Общий предохранитель: сеть может «зависнуть» дольше любого отдельного запроса. */
        const val SYNC_TIMEOUT_MS = 90_000L

        /**
         * Автосинхронизация — один раз за жизнь процесса, а не на каждый onStart
         * и не на каждое пересоздание Activity (поворот экрана).
         */
        @Volatile
        private var autoSyncAttemptedProcess = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = ContextCompat.getColor(this, R.color.bg_main)
        window.navigationBarColor = ContextCompat.getColor(this, R.color.bg_main)
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
            .isAppearanceLightStatusBars = true
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
            .isAppearanceLightNavigationBars = true
        setContentView(R.layout.activity_main)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (assistantOverlay?.isVisible == true) {
                    closeAssistant()
                    return
                }
                if (llSearchField.visibility == View.VISIBLE) {
                    hideSearchField(clearText = true)
                } else {
                    // «Отключаем» этот callback и вызываем стандартный back
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        btnSearchIcon = findViewById(R.id.btnSearchIcon)
        llSearchField = findViewById(R.id.llSearchField)

        btnSearchIcon.setOnClickListener {
            showSearchField(openKeyboard = true)
        }

        etSearch = findViewById(R.id.etSearch)
        btnClearSearch = findViewById(R.id.btnClearSearch)

        etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                searchQuery = s?.toString() ?: ""
                btnClearSearch.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                if (searchQuery.isEmpty()) {
                    // Поиск завершён — возвращаем исходное состояние «скрыть выполненные»
                    val settings = loadSettingsOrNull()
                    if (settings != null) showCompleted = !settings.system.hideCompleted
                }
                applyFilter()
            }
        })

        btnClearSearch.setOnClickListener {
            etSearch.setText("")
            searchQuery = ""
            btnClearSearch.visibility = View.GONE
            applyFilter()
        }

        drawerLayout = findViewById(R.id.drawerLayout)
        rvTasks = findViewById(R.id.rvTasks)
        tvCalendarMonth = findViewById(R.id.tvCalendarMonth)
        llCalendarGrid = findViewById(R.id.llCalendarGrid)
        llFilters = findViewById(R.id.llFilters)

        findViewById<ImageButton>(R.id.btnMenu).setOnClickListener { anchor ->
            val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
            popup.menu.add(0, 1, 0, "Хештеги и метки")
            if (loadSettingsOrNull()?.system?.assistantEnabled == true) {
                popup.menu.add(0, 2, 1, getString(R.string.assistant_section_title))
            }
            popup.menu.add(0, 3, 2, "Настройки")
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> { showTagsCloud(); true }
                    2 -> {
                        startActivity(
                            android.content.Intent(
                                this,
                                cafe.`as`.taskas.ui.assistant.AssistantSettingsActivity::class.java
                            )
                        )
                        true
                    }
                    3 -> { showSettingsDialog(); true }
                    else -> false
                }
            }
            popup.show()
        }
        btnCalendarExpand = findViewById(R.id.btnCalendarExpand)
        btnCalendarExpand.setOnClickListener {
            calendarExpanded = !calendarExpanded
            btnCalendarExpand.animate().rotation(if (calendarExpanded) 180f else 0f).setDuration(150L).start()
            buildCalendar()
        }
        findViewById<TextView>(R.id.navSettings).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            showSettingsDialog()
        }

        navAssistant = findViewById(R.id.navAssistant)
        navAssistant.setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(
                android.content.Intent(
                    this,
                    cafe.`as`.taskas.ui.assistant.AssistantSettingsActivity::class.java
                )
            )
        }
        applyAssistantAvailability()

        btnSync = findViewById(R.id.btnSync)
        btnSync.setOnClickListener {
            val settings = loadSettingsOrNull()
            if (settings == null) {
                showSettingsReadError()
                return@setOnClickListener
            }
            if (settings.system.sync == 0) {
                Toast.makeText(this, "Оффлайн режим. Синхронизация отключена.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (syncAnimator?.isRunning == true) return@setOnClickListener
            performSync()
        }

        findViewById<FloatingActionButton>(R.id.fabAdd).setOnClickListener {
            showTaskDialog()
        }

        // Быстрая задача: только текст + «Важная», без срока/меток/приоритета.
        findViewById<FloatingActionButton>(R.id.fabQuickTask).setOnClickListener {
            showQuickTaskDialog()
        }

        // Голосовой помощник: нажали — открыли окно и начали слушать,
        // отпустили — запустили обработку (жест не теряется, оверлей в этом же окне).
        fabVoice = findViewById(R.id.fabVoice)
        fabVoice.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().scaleX(0.9f).scaleY(0.9f).setDuration(80L).start()
                    val settings = loadSettingsOrNull()
                    if (settings == null) {
                        showSettingsReadError()
                        return@setOnTouchListener true
                    }
                    if (!settings.system.assistantEnabled) {
                        return@setOnTouchListener true
                    }
                    if (!cafe.`as`.taskas.ai.AssistantBrain.isModelInstalled(this)) {
                        showAssistantNotReadyDialog()
                        return@setOnTouchListener true
                    }
                    showAssistant(startListening = true)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    assistantOverlay?.stopAndProcess()
                    true
                }
                else -> false
            }
        }

        adapter = TaskAdapter(
            onTaskDoubleTap = { task, view -> showTaskContextMenu(task, view) },
            onCheckboxClick = { task -> toggleTaskState(task) },
            onShowCompletedClick = {
                showCompleted = true
                applyFilter()
            },
            onToggleInlineCheckbox = { task, newText -> updateInlineCheckbox(task, newText) }
        )

        findViewById<TextView>(R.id.navCalendar).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(android.content.Intent(this, CalendarActivity::class.java))
        }

        findViewById<TextView>(R.id.navShare).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(
                android.content.Intent(this, cafe.`as`.taskas.ui.share.ShareActivity::class.java)
            )
        }

        findViewById<TextView>(R.id.navTags).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            showTagsCloud()
        }

        rvTasks.layoutManager = LinearLayoutManager(this)
        rvTasks.adapter = adapter

        // Свайп вниз в самом верху списка = синхронизация (как кнопка в шапке).
        swipeRefresh = findViewById(R.id.swipeRefresh)
        swipeRefresh.setColorSchemeColors(ContextCompat.getColor(this, R.color.accent))
        swipeRefresh.setOnRefreshListener {
            if (syncAnimator?.isRunning == true) {
                swipeRefresh.isRefreshing = false
            } else {
                performSync()
            }
        }

        val initialSettings = loadSettingsOrNull()
        if (initialSettings != null) showCompleted = !initialSettings.system.hideCompleted

        findViewById<TextView>(R.id.navNotes).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            // Заметки хранятся локально в SQLite и доступны в любом режиме.
            startActivity(android.content.Intent(this, NotesActivity::class.java))
        }

        findViewById<TextView>(R.id.navBottomNotes).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(android.content.Intent(this, NotesActivity::class.java))
        }
        findViewById<TextView>(R.id.navBottomCalendar).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(android.content.Intent(this, CalendarActivity::class.java))
        }
        findViewById<TextView>(R.id.navBottomShare).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(android.content.Intent(this, cafe.`as`.taskas.ui.share.ShareActivity::class.java))
        }
        findViewById<TextView>(R.id.navBottomTasks).setOnClickListener {
            rvTasks.smoothScrollToPosition(0)
        }
        val navActive = ContextCompat.getColor(this, R.color.nav_active)
        val navInactive = ContextCompat.getColor(this, R.color.nav_inactive)
        listOf(
            R.id.navBottomTasks to navActive,
            R.id.navBottomNotes to navInactive,
            R.id.navBottomCalendar to navInactive,
            R.id.navBottomShare to navInactive
                ).forEach { (id, color) ->
            findViewById<TextView>(id)?.let { tv ->
                tv.setTextColor(color)
                tv.compoundDrawablesRelative.forEach { it?.setTint(color) }
                if (id == R.id.navBottomTasks) {
                    tv.setBackgroundResource(R.drawable.bg_nav_active_pill)
                    tv.setTypeface(tv.typeface, android.graphics.Typeface.BOLD)
                } else {
                    tv.background = null
                    tv.setTypeface(tv.typeface, android.graphics.Typeface.NORMAL)
                }
            }
        }

        buildFilters()
        buildCalendar()
        loadTasks()

        // Канал напоминаний нужен заранее — до первого показа уведомления.
        ReminderManager.ensureChannel(this)
        handleNotificationIntent(intent)
        handleShareIntent(intent)
    }

    private fun showTagsCloud() {
        val bottomSheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.fragment_tags, null)
        bottomSheet.setContentView(view)

        // Раскрыть почти на весь экран (если контента много)
        bottomSheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        bottomSheet.behavior.skipCollapsed = true

        val flexTags = view.findViewById<com.google.android.flexbox.FlexboxLayout>(R.id.flexTags)
        buildTagCloudInto(flexTags) { query, isHashtag ->
            bottomSheet.dismiss()
            if (isHashtag) {
                showSearchField(openKeyboard = false, initialText = query)
            } else {
                onLabelClicked(query.removePrefix("@"))
            }
        }

        bottomSheet.show()
    }

    private fun buildTagCloudInto(
        flexTags: com.google.android.flexbox.FlexboxLayout,
        onClick: (String, Boolean) -> Unit
    ) {
        flexTags.removeAllViews()
        val tasks = TasksStore.load(this).tasks

        val hashtagsCount = mutableMapOf<String, Int>()
        val labelsCount = mutableMapOf<String, Int>()

        for (task in tasks) {
            TextUtils.findHashtags(task.text).forEach { span ->
                val tag = task.text.substring(span.start, span.end)
                hashtagsCount[tag] = (hashtagsCount[tag] ?: 0) + 1
            }
            TextUtils.splitLabels(task.extra1).forEach { label ->
                val key = "@$label"
                labelsCount[key] = (labelsCount[key] ?: 0) + 1
            }
        }

        if (hashtagsCount.isEmpty() && labelsCount.isEmpty()) {
            val tv = TextView(this).apply {
                text = "Пока нет хештегов и меток"
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 16f
            }
            flexTags.addView(tv)
            return
        }

        val maxHash = hashtagsCount.values.maxOrNull() ?: 1
        val maxLabel = labelsCount.values.maxOrNull() ?: 1
        val globalMax = maxOf(maxHash, maxLabel)

        hashtagsCount.entries.sortedByDescending { it.value }.forEach { (tag, count) ->
            flexTags.addView(createTagViewInContext(tag, count, globalMax, true, onClick))
        }
        labelsCount.entries.sortedByDescending { it.value }.forEach { (label, count) ->
            flexTags.addView(createTagViewInContext(label, count, globalMax, false, onClick))
        }
    }

    private fun createTagViewInContext(
        text: String,
        count: Int,
        maxCount: Int,
        isHashtag: Boolean,
        onClick: (String, Boolean) -> Unit
    ): TextView {
        val density = resources.displayMetrics.density
        val ratio = kotlin.math.ln(count.toDouble() + 1.0) / kotlin.math.ln(maxCount.toDouble() + 1.0)
        val fontSize = 8f + (15f * ratio).toFloat()

        val textColor = if (isHashtag)
            ContextCompat.getColor(this, R.color.accent)
        else
            ContextCompat.getColor(this, R.color.label_text)

        val bgColor = if (isHashtag)
            ContextCompat.getColor(this, R.color.hashtag_bg)
        else
            ContextCompat.getColor(this, R.color.chip_bg)

        return TextView(this).apply {
            this.text = text
            textSize = fontSize
            setTextColor(textColor)
            setPadding(
                (12 * density).toInt(),
                (8 * density).toInt(),
                (12 * density).toInt(),
                (8 * density).toInt()
            )
            val shape = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 16f * density
                setColor(bgColor)
                setStroke((1 * density).toInt(), textColor)
            }
            background = shape

            layoutParams = com.google.android.flexbox.FlexboxLayout.LayoutParams(
                com.google.android.flexbox.FlexboxLayout.LayoutParams.WRAP_CONTENT,
                com.google.android.flexbox.FlexboxLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(
                    (6 * density).toInt(),
                    (6 * density).toInt(),
                    (6 * density).toInt(),
                    (6 * density).toInt()
                )
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick(text, isHashtag) }
        }
    }

    /**
     * Замок на возврат из фона: если приложение было свёрнуто дольше
     * [Session.LOCK_TIMEOUT_MS], снова требуем PIN (см. [Session]).
     * У десктопа такой проверки нет — там окно переживает сворачивание.
     */
    override fun onStart() {
        super.onStart()
        if (!Session.ensureUnlocked(this)) return
        // Уведомление нажали, пока приложение было за PIN: показываем «Сегодня».
        if (Session.consumeOpenToday()) showTodayFilterFromNotification()
        Session.consumeShareText()?.let { showTaskDialog(prefillText = it) }
        maybeAutoSyncOnOpen()
        if (loadSettingsOrNull()?.system?.notificationsEnabled == true) {
            requestNotificationPermissionIfNeeded()
        }
    }

    /**
     * Нажатие на уведомление «У Вас на сегодня N задач» открывает приложение
     * сразу на чипсе «Сегодня», чтобы человек видел именно сегодняшний список.
     */
    private fun handleNotificationIntent(intent: android.content.Intent?) {
        val incoming = intent ?: return
        if (!incoming.getBooleanExtra(ReminderManager.EXTRA_OPEN_TODAY, false)) return
        // Одноразово: при повороте экрана не должны принудительно возвращаться на «Сегодня».
        incoming.removeExtra(ReminderManager.EXTRA_OPEN_TODAY)
        setIntent(incoming)
        showTodayFilterFromNotification()
    }

    /**
     * Показать сегодняшний список. Если приложение ещё заблокировано PIN,
     * откладываем намерение в [Session]: после разблокировки MainActivity
     * (пересозданная заново) применит его в onStart.
     */
    private fun showTodayFilterFromNotification() {
        if (!Session.isUnlocked()) {
            Session.requestOpenToday()
            return
        }
        activeFilter = Filter.TODAY
        updateFilterCounts()
        applyFilter()
        rvTasks.scrollToPosition(0)
    }

    /**
     * Текст из системного «Поделиться»: если приложение за PIN, запоминаем
     * его до разблокировки, иначе сразу открываем диалог задачи.
     */
    private fun handleShareIntent(intent: android.content.Intent?) {
        val incoming = intent ?: return
        val text = incoming.getStringExtra(EXTRA_SHARE_TEXT)?.trim().orEmpty()
        if (text.isEmpty()) return
        incoming.removeExtra(EXTRA_SHARE_TEXT)
        setIntent(incoming)
        if (!Session.isUnlocked()) {
            Session.requestShareText(text)
        } else {
            showTaskDialog(prefillText = text)
        }
    }

    private fun notificationPermissionGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    private fun requestNotificationPermissionIfNeeded() {
        if (notificationPermissionRequested || notificationPermissionGranted()) return
        notificationPermissionRequested = true
        notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun formatMinutes(minutes: Int): String {
        val m = minutes.coerceIn(0, 1439)
        return String.format(java.util.Locale.ROOT, "%02d:%02d", m / 60, m % 60)
    }

    private fun pickTimeMinutes(current: Int, onPicked: (Int) -> Unit) {
        val c = current.coerceIn(0, 1439)
        android.app.TimePickerDialog(
            this,
            { _, hourOfDay, minute -> onPicked(hourOfDay * 60 + minute) },
            c / 60,
            c % 60,
            true
        ).show()
    }

    /**
     * Автосинхронизация при открытии приложения.
     *
     * Выполняется один раз за процесс: возврат с календаря/заметок или
     * пересоздание экрана больше не запускают сеть заново. Отключается
     * настройкой «Синхронизировать при запуске»; кнопка в шапке и
     * pull-to-refresh работают всегда. Молча: без тоста «начинаю», чтобы
     * каждый старт не выглядел как ручная синхронизация.
     */
    private fun maybeAutoSyncOnOpen() {
        if (autoSyncAttemptedProcess) return
        val settings = loadSettingsOrNull() ?: return
        if (!settings.system.autoSyncOnStart) return
        autoSyncAttemptedProcess = true
        val configured = settings.system.sync == 2 &&
            ServerSyncManager.isConfigured(settings)
        if (!configured) return
        if (syncAnimator?.isRunning == true) return
        if (!hasNetwork()) return
        if (isDebuggableApp()) {
            android.util.Log.d("TaskasSync", "auto sync on start (mode=${settings.system.sync})")
        }
        performSync(silent = true)
    }

    /** Диагностические логи только в debuggable-сборке (release не засоряет logcat). */
    private fun isDebuggableApp(): Boolean =
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Есть ли вообще сеть: без неё автосинк только зря крутит индикатор. */
    private fun hasNetwork(): Boolean {        val manager = getSystemService(android.net.ConnectivityManager::class.java)
            ?: return true
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    override fun onStop() {
        super.onStop()
        Session.onBackground()
    }

    override fun onResume() {
        super.onResume()
        loadTasks()
        if (::fabVoice.isInitialized) applyAssistantAvailability()
    }

    /** Показывать ли кнопку микрофона и вкладку «ИИ-Помощник». */
    private fun applyAssistantAvailability() {
        val enabled = loadSettingsOrNull()?.system?.assistantEnabled == true
        if (::fabVoice.isInitialized) {
            fabVoice.visibility = if (enabled) View.VISIBLE else View.GONE
        }
        if (::navAssistant.isInitialized) {
            navAssistant.visibility = if (enabled) View.VISIBLE else View.GONE
        }
        if (!enabled) closeAssistant()
    }

    private fun showAssistantNotReadyDialog() {
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.assistant_not_ready_title)
            .setMessage(R.string.assistant_not_ready_message)
            .setPositiveButton(R.string.assistant_not_ready_ok, null)
            .show()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
        handleShareIntent(intent)
    }

    private fun fillPopularTags(
        flexTags: com.google.android.flexbox.FlexboxLayout,
        items: List<Pair<String, Int>>,
        onTagClick: (String) -> Unit
    ) {
        flexTags.removeAllViews()
        if (items.isEmpty()) {
            flexTags.visibility = View.GONE
            return
        }
        flexTags.visibility = View.VISIBLE
        val dp = resources.displayMetrics.density
        for ((tag, _) in items.take(15)) {
            val isHashtag = tag.startsWith("#")
            val textColor = if (isHashtag)
                ContextCompat.getColor(this, R.color.accent)       // ← this, не context
            else
                ContextCompat.getColor(this, R.color.label_text)
            val bgColor = if (isHashtag)
                ContextCompat.getColor(this, R.color.hashtag_bg)
            else
                ContextCompat.getColor(this, R.color.chip_bg)
            val strokeColor = if (isHashtag)
                ContextCompat.getColor(this, R.color.accent)
            else
                ContextCompat.getColor(this, R.color.label_text)

            val tv = TextView(this).apply {                        // ← this
                text = tag
                textSize = 13f
                setPadding(
                    (12 * dp).toInt(), (6 * dp).toInt(),
                    (12 * dp).toInt(), (6 * dp).toInt()
                )
                setTextColor(textColor)
                val shape = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(bgColor)
                    setStroke((1 * dp).toInt(), strokeColor)
                }
                background = shape
                layoutParams = com.google.android.flexbox.FlexboxLayout.LayoutParams(
                    com.google.android.flexbox.FlexboxLayout.LayoutParams.WRAP_CONTENT,
                    com.google.android.flexbox.FlexboxLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(
                        (4 * dp).toInt(), (4 * dp).toInt(),
                        (4 * dp).toInt(), (4 * dp).toInt()
                    )
                }
                setOnClickListener { onTagClick(tag) }
            }
            flexTags.addView(tv)
        }
    }

    /**
     * Настройки с явным различением ошибки. `null` — прочитать не удалось;
     * вызывающий не должен подставлять дефолты для записи или решений о PIN.
     */
    private fun loadSettingsOrNull(): AppSettings? =
        when (val loaded = SettingsStore.loadResult(this)) {
            is LoadResult.Success -> loaded.value
            is LoadResult.Failure -> {
                android.util.Log.e("MainActivity", "Не удалось прочитать настройки", loaded.error)
                null
            }
        }

    private fun showSettingsReadError() {
        Toast.makeText(
            this,
            "Не удалось прочитать настройки приложения. Изменения не сохранены.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun loadTasks() {
        when (val loaded = TasksStore.loadResult(this)) {
            is LoadResult.Success -> {
                taskLoadErrorShown = false
                allTasks = loaded.value.tasks
                applyFilter()
                buildCalendar()
            }
            is LoadResult.Failure -> {
                android.util.Log.e("MainActivity", "Не удалось прочитать задачи", loaded.error)
                if (!taskLoadErrorShown) {
                    taskLoadErrorShown = true
                    Toast.makeText(
                        this,
                        "Не удалось прочитать задачи. Показаны последние загруженные данные; изменения заблокированы.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showTaskContextMenu(task: Task, anchor: View) {
        val popup = android.widget.PopupMenu(this, anchor)
        popup.menu.add(0, 1, 1, "Редактировать")
        popup.menu.add(0, 2, 2, "Удалить")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { showEditTaskDialog(task); true }
                2 -> { confirmDeleteTask(task); true }
                else -> false
            }
        }
        popup.show()
    }

    private fun commitTask(change: (TasksFile) -> TasksFile?): Boolean {
        var loadFailed = false
        val saved = LocalWriteTracker.withLock {
            val loaded = TasksStore.loadResult(this)
            if (!SnapshotSavePolicy.mayReplaceSnapshot(loaded, replaceAllRequested = true)) {
                loadFailed = true
                return@withLock false
            }
            val current = (loaded as LoadResult.Success).value
            val next = change(current) ?: return@withLock false
            // Outbox-пометка ставится внутри транзакции TasksStore по diff;
            // replaceAll разрешён только для подтверждённого снимка.
            TasksStore.saveWithDeleted(this, next.tasks, next.deleted, replaceAll = true)
        }
        if (loadFailed) {
            Toast.makeText(
                this,
                "Не удалось прочитать задачи. Изменение не сохранено.",
                Toast.LENGTH_LONG
            ).show()
        } else if (!saved) {
            Toast.makeText(this, R.string.task_save_failed, Toast.LENGTH_LONG).show()
        }
        if (saved) loadTasks()
        return saved
    }

    private fun editCurrentTask(id: String, change: (Task) -> Task) = commitTask { current ->
        if (current.tasks.none { it.id == id }) null
        else current.copy(tasks = current.tasks.map { if (it.id == id) change(it) else it })
    }

    private fun toggleTaskState(task: Task) {
        editCurrentTask(task.id) {
            val done = it.state == TaskState.DONE
            it.copy(state = if (!done) TaskState.DONE else if (it.wasRed) TaskState.RED else TaskState.NORMAL,
                wasRed = if (done) it.wasRed else it.state == TaskState.RED, modified = DateUtils.nowModified())
        }
    }

    private fun confirmDeleteTask(task: Task) {
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.task_delete_title)
            .setMessage(task.text.take(300))
            .setPositiveButton(R.string.task_delete_action) { _, _ -> deleteTask(task) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteTask(task: Task) {
        var removed: Task? = null
        if (!commitTask { current ->
                removed = current.tasks.find { it.id == task.id }
                if (removed == null) null else current.copy(tasks = current.tasks.filterNot { it.id == task.id },
                    deleted = Tombstones.upsert(current.deleted, task.id, DateUtils.nowModified()))
            }) return
        val deletedTask = removed ?: return
        com.google.android.material.snackbar.Snackbar
            .make(findViewById(R.id.rvTasks), R.string.task_deleted, com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
            .setAction(R.string.undo) { restoreTask(deletedTask) }.show()
    }

    private fun restoreTask(task: Task) {
        commitTask { current ->
            if (current.tasks.any { it.id == task.id }) null else current.copy(
                tasks = current.tasks + task.copy(modified = DateUtils.nowModified()),
                deleted = Tombstones.remove(current.deleted, setOf(task.id))
            )
        }
    }

    /**
     * Клик по инлайн-чекбоксу `[ ]` / `[X]` меняет только текст задачи.
     * Состояние (`state`) не трогается — так же ведёт себя десктоп.
     */
    private fun updateInlineCheckbox(task: Task, newText: String) {
        editCurrentTask(task.id) { it.copy(text = newText, modified = DateUtils.nowModified()) }
    }

    private fun buildFilters() {
        updateFilterCounts()
    }

    private fun updateFilterCounts() {
        val activeTasks = allTasks.filter { it.state != TaskState.DONE }
        val countAll = activeTasks.size
        val countOverdue = activeTasks.count { it.hasDue && DateUtils.daysBetweenToday(it.dueYear, it.dueMonth, it.dueDay) < 0 }
        val countToday = activeTasks.count { it.hasDue && DateUtils.daysBetweenToday(it.dueYear, it.dueMonth, it.dueDay) == 0 }
        val countTomorrow = activeTasks.count { it.hasDue && DateUtils.daysBetweenToday(it.dueYear, it.dueMonth, it.dueDay) == 1 }

        val labels = listOf(
            "Все $countAll" to Filter.ALL,
            "Просроченные $countOverdue" to Filter.OVERDUE,
            "Сегодня $countToday" to Filter.TODAY,
            "Завтра $countTomorrow" to Filter.TOMORROW
        )

        llFilters.removeAllViews()
        for ((label, filter) in labels) {
            val chip = TextView(this).apply {
                text = label
                setPadding(26, 11, 26, 11)
                setTextColor(
                    if (filter == activeFilter) android.graphics.Color.WHITE
                    else ContextCompat.getColor(context, R.color.chip_text)
                )
                textSize = 14f
                setTypeface(typeface, if (filter == activeFilter) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                isClickable = true
                isFocusable = true
                background = ContextCompat.getDrawable(
                    context,
                    if (filter == activeFilter) R.drawable.bg_chip_active else R.drawable.bg_chip
                )
                setOnClickListener {
                    activeFilter = filter
                    updateFilterCounts()
                    applyFilter()
                }
            }
            val lp = FlexboxLayout.LayoutParams(
                FlexboxLayout.LayoutParams.WRAP_CONTENT,
                FlexboxLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 6, 10, 6)   // ← верх 6dp, низ 6dp, справа 24dp
            }
            llFilters.addView(chip, lp)
        }
    }

    private fun applyFilter() {
        updateFilterCounts()

        var filtered = allTasks.filter { task ->
            when (activeFilter) {
                Filter.ALL -> true
                Filter.OVERDUE -> task.state != TaskState.DONE && task.hasDue && DateUtils.daysBetweenToday(task.dueYear, task.dueMonth, task.dueDay) < 0
                Filter.TODAY -> task.state != TaskState.DONE && task.hasDue && DateUtils.daysBetweenToday(task.dueYear, task.dueMonth, task.dueDay) == 0
                Filter.TOMORROW -> task.state != TaskState.DONE && task.hasDue && DateUtils.daysBetweenToday(task.dueYear, task.dueMonth, task.dueDay) == 1
                // «Последние» не фильтрует по дате — только меняет порядок.
                Filter.RECENT -> true
            }
        }

// Фильтр по поисковому запросу (как на десктопе)
        if (searchQuery.isNotEmpty()) {
            val q = searchQuery
            if (q.startsWith("@")) {
                // Поиск по меткам: подстрока всей строки extra1, без trim —
                // ровно как store/tasks.ts на десктопе.
                filtered = filtered.filter { TextUtils.matchesLabelQuery(it.extra1, q) }
            } else {
                // обычный текст или хештег (#) — ищем по тексту задачи
                val needle = q.lowercase()
                filtered = filtered.filter { it.text.lowercase().contains(needle) }
            }
        }

        val hideCompleted = loadSettingsOrNull()?.system?.hideCompleted == true
        val effectiveShowCompleted = showCompleted || searchQuery.isNotEmpty()
        if (hideCompleted && !effectiveShowCompleted) {
            val completedCount = filtered.count { it.state == TaskState.DONE }
            if (completedCount > 0) {
                val marker = Task(
                    id = "HIDDEN_MARKER",
                    text = "Скрыто $completedCount выполненных задач",
                    state = TaskState.NORMAL
                )
                filtered = filtered.filter { it.state != TaskState.DONE } + marker
            }
        }

        // «Последние»: порядок по id (это таймстемп) по убыванию, выполненные
        // вперемешку — как `[...].sort((a, b) => b.id.localeCompare(a.id))` в TaskList.tsx.
        val sorted = if (activeFilter == Filter.RECENT) {
            filtered.sortedWith(compareBy<Task> { it.id == "HIDDEN_MARKER" }.thenComparator { a, b ->
                if (a.id == "HIDDEN_MARKER" || b.id == "HIDDEN_MARKER") return@thenComparator 0
                return@thenComparator b.id.compareTo(a.id)
            })
        } else {
            filtered.sortedWith(compareBy<Task> { it.id == "HIDDEN_MARKER" }.thenComparator { a, b ->
                if (a.id == "HIDDEN_MARKER" || b.id == "HIDDEN_MARKER") return@thenComparator 0
                if (a.state != b.state) return@thenComparator a.state.value.compareTo(b.state.value)
                if (a.state == TaskState.DONE) {
                    return@thenComparator b.id.compareTo(a.id)
                } else {
                    val rankA = dueRank(a)
                    val rankB = dueRank(b)
                    if (rankA != rankB) return@thenComparator rankA.compareTo(rankB)
                    if (rankA == 3) {
                        val diffA = if (a.hasDue) DateUtils.daysBetweenToday(a.dueYear, a.dueMonth, a.dueDay) else Int.MAX_VALUE
                        val diffB = if (b.hasDue) DateUtils.daysBetweenToday(b.dueYear, b.dueMonth, b.dueDay) else Int.MAX_VALUE
                        if (diffA != diffB) return@thenComparator diffA.compareTo(diffB)
                    } else if (rankA == 0) {
                        val daysA = -DateUtils.daysBetweenToday(a.dueYear, a.dueMonth, a.dueDay)
                        val daysB = -DateUtils.daysBetweenToday(b.dueYear, b.dueMonth, b.dueDay)
                        if (daysA != daysB) return@thenComparator daysB.compareTo(daysA)
                    }
                    return@thenComparator b.id.compareTo(a.id)
                }
            })
        }
        adapter.submitList(sorted)
    }

    private fun dueRank(t: Task): Int {
        if (!t.hasDue) return 4
        val diff = DateUtils.daysBetweenToday(t.dueYear, t.dueMonth, t.dueDay)
        return when {
            diff < 0 -> 0
            diff == 0 -> 1
            diff == 1 -> 2
            else -> 3
        }
    }

    private fun buildCalendar() {
        val cal = Calendar.getInstance()
        val monthNames = arrayOf("Январь","Февраль","Март","Апрель","Май","Июнь","Июль","Август","Сентябрь","Октябрь","Ноябрь","Декабрь")
        tvCalendarMonth.text = "${monthNames[cal.get(Calendar.MONTH)]} ${cal.get(Calendar.YEAR)}"

        val todayIndex = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7
        val startOfCurrentWeek = cal.clone() as Calendar
        startOfCurrentWeek.add(Calendar.DAY_OF_MONTH, -todayIndex)

        llCalendarGrid.removeAllViews()
        val dp = resources.displayMetrics.density
        val rowHeight = (46 * dp).toInt()
        val neighborRowHeight = (30 * dp).toInt()

        val weekOffsets = if (calendarExpanded) -1..1 else 0..0
        for (weekOffset in weekOffsets) {
            val row = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    if (weekOffset == 0) rowHeight else neighborRowHeight
                )
                orientation = LinearLayout.HORIZONTAL
                weightSum = 7f
                gravity = android.view.Gravity.CENTER_VERTICAL
            }

            val weekStart = startOfCurrentWeek.clone() as Calendar
            weekStart.add(Calendar.DAY_OF_MONTH, weekOffset * 7)

            for (dayIdx in 0..6) {
                val dayCal = weekStart.clone() as Calendar
                dayCal.add(Calendar.DAY_OF_MONTH, dayIdx)

                val dayNum = dayCal.get(Calendar.DAY_OF_MONTH)
                val y = dayCal.get(Calendar.YEAR)
                val m = dayCal.get(Calendar.MONTH) + 1
                val d = dayNum

                val tasksOnDay = allTasks.filter { it.hasDue && it.dueYear == y && it.dueMonth == m && it.dueDay == d }
                val hasOpen = tasksOnDay.any { it.state != TaskState.DONE }   // открытые (Red + Normal)
                val hasDone = tasksOnDay.any { it.state == TaskState.DONE }    // выполненные

                val cell = LinearLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    orientation = LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER
                }

                val dayView = TextView(this).apply {
                    gravity = android.view.Gravity.CENTER
                    text = dayNum.toString()

                    if (weekOffset == 0) {
                        textSize = 15f
                        val size = (34 * dp).toInt()
                        layoutParams = LinearLayout.LayoutParams(size, size).apply {
                            gravity = android.view.Gravity.CENTER
                            bottomMargin = (2 * dp).toInt()
                        }
                        if (dayIdx == todayIndex) {
                            setBackgroundResource(R.drawable.bg_calendar_day_today)
                            setTextColor(ContextCompat.getColor(context, R.color.calendar_today_text))
                            setTypeface(null, android.graphics.Typeface.BOLD)
                        } else {
                            setTextColor(ContextCompat.getColor(context, R.color.calendar_day_text))
                        }
                    } else {
                        textSize = 12f
                        setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                        alpha = 0.65f
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            gravity = android.view.Gravity.CENTER
                            bottomMargin = (2 * dp).toInt()
                        }
                    }
                }
                cell.addView(dayView)

                val dotContainer = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (7 * dp).toInt())
                }

                if (hasOpen || hasDone) {
                    fun addDot(colorRes: Int) {
                        val dot = View(this).apply {
                            layoutParams = LinearLayout.LayoutParams((4 * dp).toInt(), (4 * dp).toInt()).apply {
                                marginStart = (1 * dp).toInt()
                                marginEnd = (1 * dp).toInt()
                            }
                            val shape = android.graphics.drawable.GradientDrawable()
                            shape.shape = android.graphics.drawable.GradientDrawable.OVAL
                            shape.setColor(ContextCompat.getColor(context, colorRes))
                            background = shape
                        }
                        dotContainer.addView(dot)
                    }
                    if (hasOpen) addDot(R.color.calendar_dot_red)
                    if (hasDone) addDot(R.color.calendar_dot_green)
                }

                cell.addView(dotContainer)
                row.addView(cell)
            }
            llCalendarGrid.addView(row)
        }
    }

    private fun startSyncAnimation() {
        if (syncAnimator?.isRunning == true) return
        btnSync.isEnabled = false
        syncAnimator = android.animation.ObjectAnimator.ofFloat(btnSync, "rotation", 0f, 360f).apply {
            duration = 1000
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            start()
        }
    }

    private fun stopSyncAnimation() {
        syncAnimator?.cancel()
        syncAnimator = null
        btnSync.rotation = 0f
        btnSync.isEnabled = true
        if (::swipeRefresh.isInitialized) swipeRefresh.isRefreshing = false
    }

    private fun performSync(silent: Boolean = false) {
        // Защита от второго запуска: auto-sync + pull-to-refresh могут совпасть.
        if (syncAnimator?.isRunning == true) return
        startSyncAnimation()
        if (!silent) {
            Toast.makeText(this, "Начинаю синхронизацию...", Toast.LENGTH_SHORT).show()
        }
        val settings = loadSettingsOrNull()
        if (settings == null) {
            showSettingsReadError()
            stopSyncAnimation()
            return
        }
        when (settings.system.sync) {
            0 -> {
                if (!silent) {
                    Toast.makeText(this, "Оффлайн режим. Синхронизация отключена.", Toast.LENGTH_SHORT).show()
                }
                stopSyncAnimation()
            }

            2 -> performServerSync(settings, silent)
            else -> {
                Toast.makeText(this, "Неизвестный режим синхронизации", Toast.LENGTH_LONG).show()
                stopSyncAnimation()
            }
        }
    }

    /** Сервер Taskas — свой цикл pull→apply→push (см. [ServerSyncManager]). */
    private fun performServerSync(settings: AppSettings, silent: Boolean = false) {
        if (!ServerSyncManager.isConfigured(settings)) {
            Toast.makeText(
                this,
                "Сервер Taskas: укажите адрес, логин и пароль в настройках",
                Toast.LENGTH_LONG
            ).show()
            stopSyncAnimation()
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Предохранитель от «вечного» спиннера: отдельные запросы тоже
                // имеют таймауты, но общий лимит гарантирует остановку.
                val outcome = try {
                    kotlinx.coroutines.withTimeout(SYNC_TIMEOUT_MS) {
                        ServerSyncManager.sync(this@MainActivity, settings)
                    }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    cafe.`as`.taskas.data.server.ServerSyncSession.Outcome(
                        false,
                        "Сервер не ответил за ${SYNC_TIMEOUT_MS / 1000} секунд — синхронизация прервана"
                    )
                }
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    loadTasks()
                    val text = if (outcome.ok) {
                        outcome.message
                    } else {
                        "Синхронизация не удалась: ${outcome.message}"
                    }
                    // Успешный автосинк не должен выглядеть как ручной отчёт.
                    if (isDebuggableApp()) {
                        android.util.Log.d(
                            "TaskasSync",
                            "ok=${outcome.ok} pushed=${outcome.pushedTasks}/${outcome.pushedNotes} " +
                                "received=${outcome.receivedTasks}/${outcome.receivedNotes} " +
                                "rev=${outcome.rev} silent=$silent msg=${outcome.message}"
                        )
                    }
                    if (!silent || !outcome.ok) {
                        Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    Toast.makeText(
                        this@MainActivity,
                        "Ошибка синхронизации: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                withContext(Dispatchers.Main) { if (!isDestroyed && !isFinishing) stopSyncAnimation() }
            }
        }
    }

    /**
     * Быстрое добавление задачи: только текст и флажок «Важная».
     * Срок, метки и приоритет не задаются — минимум действий.
     */
    private fun showQuickTaskDialog() {
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_quick_task, null)
        dialog.setContentView(view)

        val etText = view.findViewById<EditText>(R.id.etQuickText)
        val cbImportant = view.findViewById<CheckBox>(R.id.cbQuickImportant)
        val btnAdd = view.findViewById<Button>(R.id.btnQuickAdd)
        val btnCancel = view.findViewById<Button>(R.id.btnQuickCancel)

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnAdd.setOnClickListener {
            val text = etText.text.toString().trim()
            if (text.isEmpty()) {
                etText.error = getString(R.string.quick_task_empty)
                return@setOnClickListener
            }
            val important = cbImportant.isChecked
            val draft = Task(
                text = text,
                // Как у обычной задачи: «Важная» — это красный статус.
                state = if (important) TaskState.RED else TaskState.NORMAL,
                wasRed = false,
                hasDue = false,
                priority = TaskPriority.NONE,
                modified = DateUtils.nowModified()
            )
            val saved = commitTask { current ->
                val id = DateUtils.newTaskId(
                    (current.tasks.map { it.id } + current.deleted.map { it.id }).toHashSet()
                )
                current.copy(tasks = current.tasks + draft.copy(id = id))
            }
            if (!saved) return@setOnClickListener
            dialog.dismiss()
        }
        dialog.show()
        // Сразу фокус и клавиатура — ради скорости ввода.
        etText.requestFocus()
        dialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        )
    }

    private fun showTaskDialog(prefillText: String? = null) {
        val bottomSheetDialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_task, null)
        bottomSheetDialog.setContentView(view)

        val etText = view.findViewById<EditText>(R.id.etText)
        if (!prefillText.isNullOrBlank()) {
            etText.setText(prefillText)
            etText.setSelection(etText.length())
        }
        val etLabels = view.findViewById<EditText>(R.id.etLabels)
        val cbImportant = view.findViewById<CheckBox>(R.id.cbImportant)
        val cbHasDue = view.findViewById<CheckBox>(R.id.cbHasDue)
        val tvPickDate = view.findViewById<TextView>(R.id.tvPickDate)
        val tvSelectedDate = view.findViewById<TextView>(R.id.tvSelectedDate)
        val llPriority = view.findViewById<LinearLayout>(R.id.llPriority)
        val btnAdd = view.findViewById<Button>(R.id.btnAdd)
        val btnCancel = view.findViewById<Button>(R.id.btnCancel)

        var selectedPriority = TaskPriority.NONE
        var selectedYear = 0; var selectedMonth = 0; var selectedDay = 0

        val priorities = listOf(
            TaskPriority.NONE to R.drawable.ic_priority_none,
            TaskPriority.INFO to R.drawable.ic_priority_info,
            TaskPriority.URGENT to R.drawable.ic_priority_urgent,
            TaskPriority.HIGH to R.drawable.ic_priority_high,
            TaskPriority.MEDIUM to R.drawable.ic_priority_medium,
            TaskPriority.LOW to R.drawable.ic_priority_low
        )
        llPriority.removeAllViews()
        val dp = resources.displayMetrics.density
        val btnSize = (48 * dp).toInt()

        for ((prio, iconRes) in priorities) {
            val btn = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(btnSize, btnSize).apply { marginEnd = (8 * dp).toInt() }
                setPadding(8, 8, 8, 8)
                setImageResource(iconRes)
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                alpha = if (prio == selectedPriority) 1.0f else 0.4f
                setOnClickListener {
                    selectedPriority = prio
                    for (i in 0 until llPriority.childCount) {
                        llPriority.getChildAt(i).alpha = if (i == priorities.indexOfFirst { it.first == prio }) 1.0f else 0.4f
                    }
                }
            }
            llPriority.addView(btn)
        }

        cbHasDue.setOnCheckedChangeListener { _, checked ->
            tvPickDate.isEnabled = checked
            tvPickDate.alpha = if (checked) 1.0f else 0.5f
            if (!checked) tvSelectedDate.visibility = View.GONE
        }
        tvPickDate.isEnabled = false; tvPickDate.alpha = 0.5f

        tvPickDate.setOnClickListener {
            val cal = Calendar.getInstance()
            DatePickerDialog(this, { _, y, m, d ->
                selectedYear = y; selectedMonth = m + 1; selectedDay = d
                tvSelectedDate.text = "Срок: %02d.%02d.%04d".format(d, m + 1, y)
                tvSelectedDate.visibility = View.VISIBLE
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
        }

        btnCancel.setOnClickListener { bottomSheetDialog.dismiss() }
        btnAdd.setOnClickListener {
            val text = etText.text.toString().trim()
            if (text.isEmpty()) { etText.error = "Введите текст задачи"; return@setOnClickListener }

            val hasDue = cbHasDue.isChecked && selectedYear > 0
            val newTask = Task(
                // Тот же формат, что на десктопе, плюс суффикс при коллизии в одну секунду.
                id = "", // Allocated inside commitTask.
                text = text,
                state = if (cbImportant.isChecked) TaskState.RED else TaskState.NORMAL,
                wasRed = false,
                hasDue = hasDue,
                dueYear = selectedYear, dueMonth = selectedMonth, dueDay = selectedDay,
                priority = selectedPriority,
                extra1 = etLabels.text.toString().trim(),
                modified = DateUtils.nowModified()
            )

            if (!commitTask { current ->
                    val id = DateUtils.newTaskId((current.tasks.map { it.id } + current.deleted.map { it.id }).toHashSet())
                    current.copy(tasks = current.tasks + newTask.copy(id = id))
                }) return@setOnClickListener
            bottomSheetDialog.dismiss()
        }

        val flexPopularHashtags = view.findViewById<com.google.android.flexbox.FlexboxLayout>(R.id.flexPopularHashtags)
        val flexPopularLabels = view.findViewById<com.google.android.flexbox.FlexboxLayout>(R.id.flexPopularLabels)
        val tvPopularHashLabel = view.findViewById<TextView>(R.id.tvPopularHashLabel)
        val tvPopularLabelLabel = view.findViewById<TextView>(R.id.tvPopularLabelLabel)

// Собираем частоты
        val hashtagsCount = mutableMapOf<String, Int>()
        val labelsCount = mutableMapOf<String, Int>()
        val allTasks = TasksStore.load(this).tasks
        for (task in allTasks) {
            TextUtils.findHashtags(task.text).forEach { span ->
                val tag = task.text.substring(span.start, span.end)
                hashtagsCount[tag] = (hashtagsCount[tag] ?: 0) + 1
            }
            TextUtils.splitLabels(task.extra1).forEach { label ->
                val key = "@$label"
                labelsCount[key] = (labelsCount[key] ?: 0) + 1
            }
        }

        val popularHashtags = hashtagsCount.entries
            .sortedByDescending { it.value }
            .map { it.key to it.value }

        val popularLabels = labelsCount.entries
            .sortedByDescending { it.value }
            .map { it.key to it.value }

        tvPopularHashLabel.visibility = if (popularHashtags.isEmpty()) View.GONE else View.VISIBLE
        tvPopularLabelLabel.visibility = if (popularLabels.isEmpty()) View.GONE else View.VISIBLE

        fillPopularTags(flexPopularHashtags, popularHashtags) { tag ->
            // Вставляем хештег в позицию курсора (если фокус в etText),
            // иначе — в конец (или в начало, если пусто)
            val current = etText.text.toString()
            val hasFocus = etText.hasFocus()
            val cursor = if (hasFocus) etText.selectionStart.coerceAtLeast(0) else current.length

            // Определяем, нужен ли пробел перед/после
            val before = current.substring(0, cursor)
            val after = current.substring(cursor)
            val needsSpaceBefore = before.isNotEmpty() && !before.endsWith(" ") && !before.endsWith("\n")
            val needsSpaceAfter = after.isNotEmpty() && !after.startsWith(" ") && !after.startsWith("\n")

            val insert = (if (needsSpaceBefore) " " else "") + tag + (if (needsSpaceAfter) " " else if (after.isEmpty()) " " else "")
            val newText = before + insert + after
            etText.setText(newText)
            etText.setSelection(cursor + insert.length)
        }

        fillPopularTags(flexPopularLabels, popularLabels) { label ->
            // Вставляем метку (без @) в конец etLabels
            val cleanLabel = label.removePrefix("@")
            val current = etLabels.text.toString()
            val needsSpace = current.isNotEmpty() && !current.endsWith(" ")
            etLabels.setText(current + (if (needsSpace) " " else "") + cleanLabel + " ")
            etLabels.setSelection(etLabels.text.length)
        }

        bottomSheetDialog.show()
    }

    private fun showEditTaskDialog(task: Task) {
        val bottomSheetDialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_task, null)
        bottomSheetDialog.setContentView(view)

        val etText = view.findViewById<EditText>(R.id.etText)
        val etLabels = view.findViewById<EditText>(R.id.etLabels)
        val cbImportant = view.findViewById<CheckBox>(R.id.cbImportant)
        val cbHasDue = view.findViewById<CheckBox>(R.id.cbHasDue)
        val tvPickDate = view.findViewById<TextView>(R.id.tvPickDate)
        val tvSelectedDate = view.findViewById<TextView>(R.id.tvSelectedDate)
        val llPriority = view.findViewById<LinearLayout>(R.id.llPriority)
        val btnAdd = view.findViewById<Button>(R.id.btnAdd)
        val btnCancel = view.findViewById<Button>(R.id.btnCancel)

        btnAdd.text = "Сохранить"
        etText.setText(task.text)
        etLabels.setText(task.extra1)
        cbImportant.isChecked = task.state == TaskState.RED || (task.state == TaskState.DONE && task.wasRed)
        cbHasDue.isChecked = task.hasDue

        var selectedPriority = task.priority
        var selectedYear = task.dueYear
        var selectedMonth = task.dueMonth
        var selectedDay = task.dueDay

        if (task.hasDue) {
            tvPickDate.isEnabled = true; tvPickDate.alpha = 1.0f
            tvSelectedDate.text = "Срок: %02d.%02d.%04d".format(task.dueDay, task.dueMonth, task.dueYear)
            tvSelectedDate.visibility = View.VISIBLE
        } else {
            tvPickDate.isEnabled = false; tvPickDate.alpha = 0.5f
            tvSelectedDate.visibility = View.GONE
        }

        val priorities = listOf(
            TaskPriority.NONE to R.drawable.ic_priority_none,
            TaskPriority.INFO to R.drawable.ic_priority_info,
            TaskPriority.URGENT to R.drawable.ic_priority_urgent,
            TaskPriority.HIGH to R.drawable.ic_priority_high,
            TaskPriority.MEDIUM to R.drawable.ic_priority_medium,
            TaskPriority.LOW to R.drawable.ic_priority_low
        )
        llPriority.removeAllViews()
        val dp = resources.displayMetrics.density
        val btnSize = (48 * dp).toInt()

        for ((prio, iconRes) in priorities) {
            val btn = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(btnSize, btnSize).apply { marginEnd = (8 * dp).toInt() }
                setPadding(8, 8, 8, 8)
                setImageResource(iconRes)
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                alpha = if (prio == selectedPriority) 1.0f else 0.4f
                setOnClickListener {
                    selectedPriority = prio
                    for (i in 0 until llPriority.childCount) {
                        llPriority.getChildAt(i).alpha = if (i == priorities.indexOfFirst { it.first == prio }) 1.0f else 0.4f
                    }
                }
            }
            llPriority.addView(btn)
        }

        cbHasDue.setOnCheckedChangeListener { _, checked ->
            tvPickDate.isEnabled = checked
            tvPickDate.alpha = if (checked) 1.0f else 0.5f
            if (!checked) tvSelectedDate.visibility = View.GONE
        }

        tvPickDate.setOnClickListener {
            val cal = Calendar.getInstance()
            if (selectedYear > 0) cal.set(selectedYear, selectedMonth - 1, selectedDay)
            DatePickerDialog(this, { _, y, m, d ->
                selectedYear = y; selectedMonth = m + 1; selectedDay = d
                tvSelectedDate.text = "Срок: %02d.%02d.%04d".format(d, m + 1, y)
                tvSelectedDate.visibility = View.VISIBLE
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
        }

        btnCancel.setOnClickListener { bottomSheetDialog.dismiss() }
        btnAdd.setOnClickListener {
            val text = etText.text.toString().trim()
            if (text.isEmpty()) { etText.error = "Введите текст задачи"; return@setOnClickListener }

            val hasDue = cbHasDue.isChecked && selectedYear > 0
            val saved = editCurrentTask(task.id) { current ->
                val newState = if (current.state == TaskState.DONE) TaskState.DONE
                else if (cbImportant.isChecked) TaskState.RED else TaskState.NORMAL
                current.copy(
                    text = text,
                    state = newState,
                    wasRed = if (current.state == TaskState.DONE) cbImportant.isChecked else current.wasRed,
                    hasDue = hasDue,
                    dueYear = selectedYear, dueMonth = selectedMonth, dueDay = selectedDay,
                    priority = selectedPriority,
                    extra1 = etLabels.text.toString().trim(),
                    modified = DateUtils.nowModified()
                )
            }
            if (!saved) return@setOnClickListener
            bottomSheetDialog.dismiss()
        }

        val flexPopularHashtags = view.findViewById<com.google.android.flexbox.FlexboxLayout>(R.id.flexPopularHashtags)
        val flexPopularLabels = view.findViewById<com.google.android.flexbox.FlexboxLayout>(R.id.flexPopularLabels)
        val tvPopularHashLabel = view.findViewById<TextView>(R.id.tvPopularHashLabel)
        val tvPopularLabelLabel = view.findViewById<TextView>(R.id.tvPopularLabelLabel)

// Собираем частоты
        val hashtagsCount = mutableMapOf<String, Int>()
        val labelsCount = mutableMapOf<String, Int>()
        val allTasks = TasksStore.load(this).tasks
        for (task in allTasks) {
            TextUtils.findHashtags(task.text).forEach { span ->
                val tag = task.text.substring(span.start, span.end)
                hashtagsCount[tag] = (hashtagsCount[tag] ?: 0) + 1
            }
            TextUtils.splitLabels(task.extra1).forEach { label ->
                val key = "@$label"
                labelsCount[key] = (labelsCount[key] ?: 0) + 1
            }
        }

        val popularHashtags = hashtagsCount.entries
            .sortedByDescending { it.value }
            .map { it.key to it.value }

        val popularLabels = labelsCount.entries
            .sortedByDescending { it.value }
            .map { it.key to it.value }

        tvPopularHashLabel.visibility = if (popularHashtags.isEmpty()) View.GONE else View.VISIBLE
        tvPopularLabelLabel.visibility = if (popularLabels.isEmpty()) View.GONE else View.VISIBLE

        fillPopularTags(flexPopularHashtags, popularHashtags) { tag ->
            // Вставляем хештег в позицию курсора (если фокус в etText),
            // иначе — в конец (или в начало, если пусто)
            val current = etText.text.toString()
            val hasFocus = etText.hasFocus()
            val cursor = if (hasFocus) etText.selectionStart.coerceAtLeast(0) else current.length

            // Определяем, нужен ли пробел перед/после
            val before = current.substring(0, cursor)
            val after = current.substring(cursor)
            val needsSpaceBefore = before.isNotEmpty() && !before.endsWith(" ") && !before.endsWith("\n")
            val needsSpaceAfter = after.isNotEmpty() && !after.startsWith(" ") && !after.startsWith("\n")

            val insert = (if (needsSpaceBefore) " " else "") + tag + (if (needsSpaceAfter) " " else if (after.isEmpty()) " " else "")
            val newText = before + insert + after
            etText.setText(newText)
            etText.setSelection(cursor + insert.length)
        }

        fillPopularTags(flexPopularLabels, popularLabels) { label ->
            // Вставляем метку (без @) в конец etLabels
            val cleanLabel = label.removePrefix("@")
            val current = etLabels.text.toString()
            val needsSpace = current.isNotEmpty() && !current.endsWith(" ")
            etLabels.setText(current + (if (needsSpace) " " else "") + cleanLabel + " ")
            etLabels.setSelection(etLabels.text.length)
        }

        bottomSheetDialog.show()
    }

    private fun showSearchField(openKeyboard: Boolean, initialText: String? = null) {
        btnSearchIcon.visibility = View.GONE
        llSearchField.visibility = View.VISIBLE
        if (initialText != null) {
            etSearch.setText(initialText)
            etSearch.setSelection(initialText.length)
        }
        if (openKeyboard) {
            etSearch.requestFocus()
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(etSearch, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideSearchField(clearText: Boolean = true) {
        if (clearText) {
            etSearch.setText("")
            searchQuery = ""
        }
        btnSearchIcon.visibility = View.VISIBLE
        llSearchField.visibility = View.GONE
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
        applyFilter()
    }

    private fun showSettingsDialog() {
        val bottomSheetDialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        bottomSheetDialog.setContentView(view)

        val settings = loadSettingsOrNull()
        if (settings == null) {
            showSettingsReadError()
            return
        }

        val spinnerSyncMode = view.findViewById<android.widget.Spinner>(R.id.spinnerSyncMode)
        val syncModes = arrayOf(
            "Оффлайн (локальная копия)",
            "Сервер Taskas"
        )
        val adapterSpinner = android.widget.ArrayAdapter(this, R.layout.item_spinner, syncModes)
        adapterSpinner.setDropDownViewResource(R.layout.item_spinner_dropdown)
        spinnerSyncMode.adapter = adapterSpinner
        // Режимы только 0/2: индекс 0 — оффлайн, 1 — сервер.
        spinnerSyncMode.setSelection(if (settings.system.sync == 2) 1 else 0)

        val etServerUrl = view.findViewById<EditText>(R.id.etServerUrl)
        val etServerLogin = view.findViewById<EditText>(R.id.etServerLogin)
        val etServerPassword = view.findViewById<EditText>(R.id.etServerPassword)
        val btnServerCheck = view.findViewById<Button>(R.id.btnServerCheck)
        val tvServerCheckResult = view.findViewById<TextView>(R.id.tvServerCheckResult)
        val cbHideCompleted = view.findViewById<CheckBox>(R.id.cbHideCompleted)
        val cbSaveOnExit = view.findViewById<CheckBox>(R.id.cbSaveOnExit)
        val cbAutoSyncOnStart = view.findViewById<CheckBox>(R.id.cbAutoSyncOnStart)
        val cbAssistantEnabled = view.findViewById<CheckBox>(R.id.cbAssistantEnabled)
        val btnSave = view.findViewById<Button>(R.id.btnSave)
        val btnCancel = view.findViewById<Button>(R.id.btnCancel)

        etServerUrl.setText(settings.server.url)
        etServerLogin.setText(settings.server.login)
        etServerPassword.setText(settings.server.password)
        cbHideCompleted.isChecked = settings.system.hideCompleted
        cbSaveOnExit.isChecked = settings.system.saveOnExit
        cbAutoSyncOnStart.isChecked = settings.system.autoSyncOnStart
        cbAssistantEnabled.isChecked = settings.system.assistantEnabled

        // --- Уведомления: чекбокс, период, «Постоянно», окно времени ---
        val cbNotifyEnabled = view.findViewById<CheckBox>(R.id.cbNotifyEnabled)
        val llNotifyOptions = view.findViewById<LinearLayout>(R.id.llNotifyOptions)
        val spinnerNotifyInterval =
            view.findViewById<android.widget.Spinner>(R.id.spinnerNotifyInterval)
        val cbNotifyAlways = view.findViewById<CheckBox>(R.id.cbNotifyAlways)
        val llNotifyWindow = view.findViewById<LinearLayout>(R.id.llNotifyWindow)
        val tvNotifyStart = view.findViewById<TextView>(R.id.tvNotifyStart)
        val tvNotifyEnd = view.findViewById<TextView>(R.id.tvNotifyEnd)

        val notifyIntervals = ReminderPlanner.ALLOWED_INTERVALS_HOURS
        val notifyIntervalLabels = listOf(
            getString(R.string.settings_notifications_interval_1),
            getString(R.string.settings_notifications_interval_3),
            getString(R.string.settings_notifications_interval_6),
            getString(R.string.settings_notifications_interval_12)
        )
        val notifyAdapter = android.widget.ArrayAdapter(
            this, R.layout.item_spinner, notifyIntervalLabels
        )
        notifyAdapter.setDropDownViewResource(R.layout.item_spinner_dropdown)
        spinnerNotifyInterval.adapter = notifyAdapter

        cbNotifyEnabled.isChecked = settings.system.notificationsEnabled
        spinnerNotifyInterval.setSelection(
            notifyIntervals.indexOf(settings.system.notificationIntervalHours).coerceAtLeast(0)
        )
        cbNotifyAlways.isChecked = settings.system.notificationAlways
        var notifyStartMinutes = settings.system.notificationStartMinutes.coerceIn(0, 1439)
        var notifyEndMinutes = settings.system.notificationEndMinutes.coerceIn(0, 1439)

        fun renderNotify() {
            llNotifyOptions.visibility =
                if (cbNotifyEnabled.isChecked) View.VISIBLE else View.GONE
            llNotifyWindow.visibility =
                if (cbNotifyAlways.isChecked) View.GONE else View.VISIBLE
            tvNotifyStart.text = formatMinutes(notifyStartMinutes)
            tvNotifyEnd.text = formatMinutes(notifyEndMinutes)
        }
        cbNotifyEnabled.setOnCheckedChangeListener { _, _ -> renderNotify() }
        cbNotifyAlways.setOnCheckedChangeListener { _, _ -> renderNotify() }
        tvNotifyStart.setOnClickListener {
            pickTimeMinutes(notifyStartMinutes) { picked ->
                notifyStartMinutes = picked
                renderNotify()
            }
        }
        tvNotifyEnd.setOnClickListener {
            pickTimeMinutes(notifyEndMinutes) { picked ->
                notifyEndMinutes = picked
                renderNotify()
            }
        }
        renderNotify()

        btnServerCheck.setOnClickListener {
            val url = etServerUrl.text.toString().trim().ifBlank { ServerSettings.DEFAULT_URL }
            val login = etServerLogin.text.toString().trim()
            val password = etServerPassword.text.toString()
            if (login.isEmpty() || password.isEmpty()) {
                tvServerCheckResult.visibility = View.VISIBLE
                tvServerCheckResult.text = "Укажите логин и пароль сервера Taskas"
                return@setOnClickListener
            }
            btnServerCheck.isEnabled = false
            tvServerCheckResult.visibility = View.VISIBLE
            tvServerCheckResult.text = "Проверка подключения…"
            lifecycleScope.launch {
                val message = withContext(Dispatchers.IO) {
                    try {
                        val client = ServerClient(ServerConfig(url, login, password))
                        val ping = client.ping()
                        val info = client.login()
                        val user = info.login.ifBlank { login }
                        val version = if (ping.version.isNotBlank()) " (сервер ${ping.version})" else ""
                        "Подключение успешно: $user$version"
                    } catch (e: ServerException) {
                        "Ошибка подключения: ${e.message}"
                    } catch (e: Exception) {
                        "Ошибка подключения: ${e.message ?: "неизвестная ошибка"}"
                    }
                }
                btnServerCheck.isEnabled = true
                tvServerCheckResult.text = message
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
        }

        btnCancel.setOnClickListener { bottomSheetDialog.dismiss() }
        btnSave.setOnClickListener {
            val settings = loadSettingsOrNull()
            if (settings == null) {
                showSettingsReadError()
                return@setOnClickListener
            }
            val originalServerUrl = settings.server.url
            val originalServerLogin = settings.server.login

            settings.system.hideCompleted = cbHideCompleted.isChecked
            settings.system.saveOnExit = cbSaveOnExit.isChecked
            settings.system.autoSyncOnStart = cbAutoSyncOnStart.isChecked
            settings.system.assistantEnabled = cbAssistantEnabled.isChecked

            // Уведомления: сохраняем то, что выбрано в новом блоке настроек.
            settings.system.notificationsEnabled = cbNotifyEnabled.isChecked
            settings.system.notificationIntervalHours = notifyIntervals[
                spinnerNotifyInterval.selectedItemPosition.coerceIn(0, notifyIntervals.lastIndex)
            ]
            settings.system.notificationAlways = cbNotifyAlways.isChecked
            settings.system.notificationStartMinutes = notifyStartMinutes
            settings.system.notificationEndMinutes = notifyEndMinutes

            settings.server.url = etServerUrl.text.toString().trim()
                .ifBlank { ServerSettings.DEFAULT_URL }
            settings.server.login = etServerLogin.text.toString().trim()
            // Пароль не тримим: владелец мог задать его с пробелами.
            settings.server.password = etServerPassword.text.toString()

            val newSyncMode = if (spinnerSyncMode.selectedItemPosition == 1) 2 else 0
            val wasSyncMode = settings.system.sync
            // Смена адреса/логина — это, возможно, другой аккаунт/сервер:
            // ревизия больше не годится, нужна полная сверка.
            val serverIdentityChanged = settings.server.url != originalServerUrl ||
                settings.server.login != originalServerLogin
            if (serverIdentityChanged) {
                // base_rev живёт в sync_state (SQLite), а не в таблице settings.
                SyncStateStore.resetBaseRev(this)
            }
            settings.system.sync = newSyncMode
            if (!SettingsStore.save(this, settings)) {
                Toast.makeText(this, "Не удалось сохранить настройки", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            // Планировщик напоминаний пересобирается на каждое сохранение настроек.
            ReminderManager.ensureChannel(this)
            if (settings.system.notificationsEnabled) {
                requestNotificationPermissionIfNeeded()
                ReminderManager.apply(this, settings)
            } else {
                ReminderManager.cancel(this)
            }

            if (wasSyncMode == 2 && newSyncMode != 2) {
                // Ушли из серверного режима — не копим непонятные outbox-метки.
                ServerSyncManager.clearDirty(this)
            }

            Toast.makeText(this, "Настройки сохранены", Toast.LENGTH_SHORT).show()
            bottomSheetDialog.dismiss()
            applyAssistantAvailability()

            if (newSyncMode == 2 && (wasSyncMode != 2 || serverIdentityChanged)) {
                // Первый синк с этим сервером/аккаунтом: отправляем всё локальное,
                // иначе данные телефона не доедут до нового аккаунта.
                ServerSyncManager.markAllLocalDirty(this)
                performSync()
            }
        }

        bottomSheetDialog.show()
    }

    // ------------------------------------------------------------------
    // Голосовой помощник
    // ------------------------------------------------------------------

    private fun showAssistant(startListening: Boolean) {
        val overlay = assistantOverlay ?: AssistantOverlay(this, assistantActions).also {
            assistantOverlay = it
            cafe.`as`.taskas.ui.assistant.AssistantDebugBridge.overlay = it
        }
        overlay.show(startListening)
    }

    private fun closeAssistant() {
        assistantOverlay?.dismiss()
    }

    /**
     * Создание задачи из подтверждённой карточки помощника.
     * Тот же атомарный путь, что и у обычного диалога: id выдаётся под локом,
     * затем reload и dirty-флаг.
     */
    private fun createTaskFromAssistant(intent: VoiceIntent.CreateTask): Boolean {
        val due = intent.dueDate
        val draft = Task(
            text = intent.text,
            state = if (intent.important) TaskState.RED else TaskState.NORMAL,
            wasRed = false,
            hasDue = due != null,
            dueYear = due?.year ?: 0,
            dueMonth = due?.monthValue ?: 0,
            dueDay = due?.dayOfMonth ?: 0,
            priority = TaskPriority.NONE,
            modified = DateUtils.nowModified()
        )
        return commitTask { current ->
            val id = DateUtils.newTaskId(
                (current.tasks.map { it.id } + current.deleted.map { it.id }).toHashSet()
            )
            current.copy(tasks = current.tasks + draft.copy(id = id))
        }
    }

    private fun applyAssistantFilter(filter: VoiceFilter) {
        activeFilter = when (filter) {
            VoiceFilter.TODAY -> Filter.TODAY
            VoiceFilter.TOMORROW -> Filter.TOMORROW
            VoiceFilter.OVERDUE -> Filter.OVERDUE
            VoiceFilter.DATE -> Filter.TODAY
        }
        updateFilterCounts()
        applyFilter()
    }

    /**
     * Выполнить голосовой поиск: открыть строку поиска и сразу применить запрос.
     * `@метка`, `#хештег` и обычный текст обрабатываются тем же кодом, что и
     * ручной поиск.
     */
    private fun applyAssistantSearch(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        activeFilter = Filter.ALL
        showSearchField(openKeyboard = false, initialText = q)
        searchQuery = q
        etSearch.setText(q)
        etSearch.setSelection(q.length)
        applyFilter()
        rvTasks.scrollToPosition(0)
    }

    /** Открыть календарь на конкретной дате (или на сегодня, если дата не задана). */
    private fun openCalendarAt(date: java.time.LocalDate?) {
        val target = date ?: java.time.LocalDate.now()
        val millis = target.atStartOfDay(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        startActivity(
            android.content.Intent(this, CalendarActivity::class.java)
                .putExtra(CalendarActivity.EXTRA_DATE_MILLIS, millis)
        )
    }

    override fun onDestroy() {
        assistantOverlay?.release()
        assistantOverlay = null
        cafe.`as`.taskas.ui.assistant.AssistantDebugBridge.overlay = null
        super.onDestroy()
    }

    fun onHashtagClicked(tag: String) {
        showSearchField(openKeyboard = false, initialText = tag)
        // Программно вызовем afterTextChanged через setText — он уже внутри
        applyFilter()
    }

    fun onLabelClicked(label: String) {
        showSearchField(openKeyboard = false, initialText = "@$label")
        applyFilter()
    }
}