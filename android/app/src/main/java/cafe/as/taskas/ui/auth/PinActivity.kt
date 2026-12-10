package cafe.`as`.taskas.ui.auth

import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.local.LoadResult
import cafe.`as`.taskas.data.local.PinStorageError
import cafe.`as`.taskas.data.local.PinStore
import cafe.`as`.taskas.data.local.PinVerifier
import cafe.`as`.taskas.data.local.SettingsStore
import cafe.`as`.taskas.ui.main.MainActivity
import cafe.`as`.taskas.ui.main.Session
import cafe.`as`.taskas.util.PinCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ввод PIN-кода.
 *
 * Хеш считается по формату десктопа (PBKDF2-HMAC-SHA256 + соль), поэтому PIN,
 * заданный на ПК, принимается и здесь. Длина — 4..8 цифр; проверка запускается
 * автоматически при совпадении с ожидаемой длиной либо явно по кнопке «✓».
 * Если длина ещё не сохранена (например, настройки пришли с десктопа), вход
 * подтверждается только кнопкой «✓».
 */
class PinActivity : AppCompatActivity() {

    private lateinit var tvTitle: TextView
    private lateinit var tvForgot: TextView
    private lateinit var btnBiometric: ImageButton
    private lateinit var gridKeys: GridLayout
    private lateinit var llDots: LinearLayout

    private val entered = StringBuilder()
    private var isCreateMode = false
    private var firstPinForConfirm: String? = null

    /** Запрос биометрии уже показан автоматически (не повторяем после пересоздания экрана). */
    private var autoBiometricAttempted = false

    /**
     * Ссылка на активный [BiometricPrompt]. Без неё prompt может быть собран
     * сборщиком мусора до завершения аутентификации.
     */
    private var biometricPrompt: BiometricPrompt? = null

    /** Пока идёт проверка, ввод игнорируется, чтобы не запускать лишние вычисления. */
    private var busy = false

    /**
     * Настройки не читаются: PIN проверить нельзя. Экран блокирует ввод и
     * закрывает доступ, а не предлагает создать новый PIN.
     */
    private var storageBlocked = false
    private var storageErrorShown = false

    private val pinStore by lazy { PinStore(this) }

    private val deviceCredentialLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) resetPinWithoutConfirmation()
        }

    private companion object {
        const val KEY_CONFIRM = "✓"
        const val KEY_BACKSPACE = "⌫"
        const val KEY_BIOMETRIC_ATTEMPTED = "pin_biometric_attempted"
        val KEYS = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", KEY_CONFIRM, "0", KEY_BACKSPACE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pin)

        tvTitle = findViewById(R.id.tvTitle)
        tvForgot = findViewById(R.id.tvForgot)
        btnBiometric = findViewById(R.id.btnBiometric)
        gridKeys = findViewById(R.id.gridKeys)
        llDots = findViewById(R.id.llDots)

        when (val hasPin = pinStore.hasPinResult()) {
            is LoadResult.Success -> isCreateMode = !hasPin.value
            is LoadResult.Failure -> {
                // Ошибка чтения — не «PIN не задан»: не предлагаем создание.
                isCreateMode = false
                storageBlocked = true
            }
        }
        autoBiometricAttempted = savedInstanceState?.getBoolean(KEY_BIOMETRIC_ATTEMPTED) ?: false
        tvTitle.text = getString(if (isCreateMode) R.string.pin_create_title else R.string.pin_enter_title)

        buildKeyboard()
        updateDots()

        if (storageBlocked) {
            tvForgot.visibility = View.GONE
            btnBiometric.visibility = View.GONE
            showStorageError()
        } else {
            tvForgot.setOnClickListener { showForgotDialog() }
        }

        // «Назад» не должен возвращать к экрану с данными: замок сработал,
        // значит приложение закрывается, а не показывает задачи «за» PIN-ом.
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finishAffinity()
                }
            }
        )

        if (!isCreateMode && !storageBlocked) setupBiometric()
    }

    /**
     * Закрытый доступ при ошибке чтения настроек: повторять проверку бессмысленно,
     * пока хранилище не восстановится. Не даём создать новый PIN «поверх» старого.
     */
    private fun showStorageError() {
        if (storageErrorShown) return
        storageErrorShown = true
        storageBlocked = true
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Настройки недоступны")
            .setMessage(
                "Не удалось прочитать настройки приложения. Вход по PIN временно " +
                    "невозможен, доступ к данным закрыт. Откройте Taskas ещё раз."
            )
            .setPositiveButton(android.R.string.ok) { _, _ -> finishAffinity() }
            .setCancelable(false)
            .show()
    }

    // ---------------------------------------------------------------------
    // Клавиатура и индикатор
    // ---------------------------------------------------------------------

    private fun buildKeyboard() {
        gridKeys.removeAllViews()
        val dp = resources.displayMetrics.density
        val btnSize = (72 * dp).toInt()
        val margin = (8 * dp).toInt()

        for (key in KEYS) {
            val btn = TextView(this).apply {
                text = key
                textSize = if (key == KEY_CONFIRM) 22f else 24f
                setTextColor(android.graphics.Color.WHITE)
                gravity = android.view.Gravity.CENTER
                background = ContextCompat.getDrawable(this@PinActivity, R.drawable.pin_key_bg)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = btnSize
                    height = btnSize
                    setMargins(margin, margin, margin, margin)
                }
                isClickable = true
                isFocusable = true
                contentDescription = when (key) {
                    KEY_CONFIRM -> "Подтвердить PIN"
                    KEY_BACKSPACE -> "Стереть последнюю цифру"
                    else -> key
                }
                setOnClickListener { onKeyPressed(key) }
            }
            gridKeys.addView(btn)
        }
    }

    private fun updateDots() {
        // Пока не введено 4 цифры — показываем 4 точки; дальше число растёт до 8.
        val count = maxOf(PinVerifier.PIN_MIN, entered.length)
        if (llDots.childCount != count) {
            llDots.removeAllViews()
            val density = resources.displayMetrics.density
            val size = (16 * density).toInt()
            val margin = (12 * density).toInt()
            repeat(count) {
                val dot = View(this)
                dot.layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    setMargins(margin, 0, margin, 0)
                }
                llDots.addView(dot)
            }
        }
        for (i in 0 until llDots.childCount) {
            llDots.getChildAt(i).setBackgroundResource(
                if (i < entered.length) R.drawable.pin_dot_filled else R.drawable.pin_dot
            )
        }
    }

    // ---------------------------------------------------------------------
    // Ввод
    // ---------------------------------------------------------------------

    private fun onKeyPressed(key: String) {
        if (busy || storageBlocked) return
        when (key) {
            KEY_BACKSPACE -> {
                if (entered.isNotEmpty()) {
                    entered.deleteCharAt(entered.length - 1)
                    updateDots()
                }
            }
            KEY_CONFIRM -> submit(explicit = true)
            else -> {
                if (entered.length >= PinVerifier.PIN_MAX) return
                entered.append(key)
                updateDots()
                // Проверяем ТОЛЬКО когда длина точно совпадает с ожидаемой.
                // Если ожидаемая длина неизвестна, ждём явного «✓».
                val expectedSettings = SettingsStore.loadResult(this)
                if (expectedSettings is LoadResult.Failure) {
                    showStorageError()
                    return
                }
                val expected = PinVerifier.expectedLength(
                    (expectedSettings as LoadResult.Success).value.system
                )
                if (expected != null && entered.length == expected) {
                    submit(explicit = true)
                }
            }
        }
    }

    /**
     * @param explicit true — попытка засчитывается в счётчик блокировки и ошибка
     *   показывается пользователю.
     */
    private fun submit(explicit: Boolean) {
        if (storageBlocked) {
            showStorageError()
            return
        }
        if (isCreateMode) {
            if (explicit) completeCreateEntry()
            return
        }

        val pin = entered.toString()
        if (pin.length < PinVerifier.PIN_MIN) {
            if (explicit) Toast.makeText(this, R.string.pin_too_short, Toast.LENGTH_SHORT).show()
            return
        }

        busy = true
        lifecycleScope.launch {
            // PBKDF2 на 100 000 итераций — не на главном потоке.
            val result = withContext(Dispatchers.Default) {
                pinStore.verify(pin, countFailure = explicit)
            }
            busy = false
            handleVerifyResult(result, explicit)
        }
    }

    private fun handleVerifyResult(result: PinVerifier.Result, explicit: Boolean) {
        when (result) {
            is PinVerifier.Result.Success -> goToMain()

            is PinVerifier.Result.Wrong -> {
                if (explicit) {
                    if (result.attemptsLeft > 0) {
                        toastShort(getString(R.string.pin_attempts_left, result.attemptsLeft))
                    } else {
                        toastShort(getString(R.string.pin_error))
                    }
                    clear()
                }
                // explicit=false — возможность PinVerifier для проверок без
                // учёта попытки; экран её не использует (и «✓», и
                // автоотправка по длине передают explicit=true).
            }

            is PinVerifier.Result.Locked -> {
                val seconds = ((result.untilMs - System.currentTimeMillis()) / 1000).coerceAtLeast(1)
                Toast.makeText(this, getString(R.string.pin_locked, seconds), Toast.LENGTH_LONG).show()
                clear()
            }

            is PinVerifier.Result.Invalid -> {
                toastShort(getString(R.string.pin_error))
                clear()
            }

            is PinVerifier.Result.NotSet -> {
                // pinHash пропал (например, хранилище настроек повреждено) —
                // предлагаем задать PIN.
                isCreateMode = true
                firstPinForConfirm = null
                tvTitle.text = getString(R.string.pin_create_title)
                clear()
            }

            is PinStorageError -> {
                // Настройки не читаются: это не «PIN не задан», доступ закрыт.
                showStorageError()
            }
        }
    }

    // ---------------------------------------------------------------------
    // Создание PIN
    // ---------------------------------------------------------------------

    private fun completeCreateEntry() {
        val pin = entered.toString()
        if (!PinVerifier.isWellFormed(pin)) {
            toastShort(getString(R.string.pin_too_short))
            return
        }

        val first = firstPinForConfirm
        if (first == null) {
            firstPinForConfirm = pin
            clear()
            tvTitle.text = getString(R.string.pin_create_repeat)
            return
        }

        if (first != pin) {
            firstPinForConfirm = null
            clear()
            tvTitle.text = getString(R.string.pin_create_title)
            toastShort(getString(R.string.pin_error))
            return
        }

        if (pinStore.setPin(pin)) {
            goToMain()
        } else if (SettingsStore.loadResult(this) is LoadResult.Failure) {
            // PIN не записан из-за недоступного хранилища — не оставляем экран
            // в режиме создания с неясным состоянием.
            showStorageError()
        } else {
            Toast.makeText(this, R.string.pin_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------------
    // Навигация и мелочи
    // ---------------------------------------------------------------------

    private fun clear() {
        entered.setLength(0)
        updateDots()
    }

    private fun toastShort(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun goToMain() {
        Session.unlock()
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_BIOMETRIC_ATTEMPTED, autoBiometricAttempted)
    }

    private fun setupBiometric() {
        val manager = BiometricManager.from(this)
        val can = manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
        if (can != BiometricManager.BIOMETRIC_SUCCESS) return

        btnBiometric.visibility = View.VISIBLE
        btnBiometric.setOnClickListener { showBiometricPrompt() }

        // Если на устройстве настроен отпечаток/лицо — сразу предлагаем его,
        // не заставляя искать кнопку. Повторно после поворота экрана не показываем.
        if (!autoBiometricAttempted) {
            autoBiometricAttempted = true
            window.decorView.post {
                if (!isFinishing && !isDestroyed) showBiometricPrompt()
            }
        }
    }

    private fun showBiometricPrompt() {
        if (isFinishing || isDestroyed) return
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    goToMain()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    // Отмена пользователем или аппаратная ошибка — остаёмся на вводе PIN.
                    // Автоповтор здесь намеренно не делаем, иначе получился бы цикл.
                }
            }
        )
        biometricPrompt = prompt
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.pin_biometric))
            .setNegativeButtonText(getString(R.string.cancel))
            .build()
        try {
            prompt.authenticate(info)
        } catch (e: Exception) {
            // Биометрия недоступна (занята другим приложением, отозвана и т.п.) —
            // PIN остаётся рабочим путём входа.
        }
    }

    // ---------------------------------------------------------------------
    // Сброс PIN
    // ---------------------------------------------------------------------

    private fun showForgotDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.pin_forgot_title)
            .setMessage(R.string.pin_forgot_message)
            .setPositiveButton(R.string.ok) { _, _ -> requestResetConfirmation() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Сброс PIN — это обход защиты, поэтому он требует подтверждения
     * блокировкой устройства. Без неё любой, кто взял телефон, получил бы доступ.
     * (На десктопе сброс требует удалить файл настроек, теряя OAuth и кэш задач.)
     */
    private fun requestResetConfirmation() {
        val keyguard = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguard.isDeviceSecure) {
            AlertDialog.Builder(this)
                .setTitle(R.string.pin_forgot_title)
                .setMessage(R.string.pin_reset_no_device_lock)
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }
        val intent = keyguard.createConfirmDeviceCredentialIntent(
            getString(R.string.pin_reset_confirm_title),
            getString(R.string.pin_reset_confirm_message)
        )
        if (intent == null) {
            toastShort(getString(R.string.pin_reset_no_device_lock))
            return
        }
        deviceCredentialLauncher.launch(intent)
    }

    private fun resetPinWithoutConfirmation() {
        val settings = when (val loaded = SettingsStore.loadResult(this)) {
            is LoadResult.Success -> loaded.value
            is LoadResult.Failure -> {
                // Не затираем настройки дефолтами: состояние PIN неизвестно.
                showStorageError()
                return
            }
        }
        settings.system.pinHash = ""
        settings.system.pinSalt = ""
        settings.system.pinIterations = PinCrypto.DEFAULT_ITERATIONS
        settings.system.pinFailedAttempts = 0
        settings.system.pinLockedUntilMs = 0L
        settings.system.pinLength = 0
        if (!SettingsStore.save(this, settings)) {
            Toast.makeText(this, R.string.pin_save_failed, Toast.LENGTH_LONG).show()
            return
        }
        isCreateMode = true
        firstPinForConfirm = null
        btnBiometric.visibility = View.GONE
        tvTitle.text = getString(R.string.pin_create_title)
        clear()
    }
}
