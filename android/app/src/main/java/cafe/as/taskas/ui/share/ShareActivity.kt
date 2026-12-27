package cafe.`as`.taskas.ui.share

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import cafe.`as`.taskas.R
import cafe.`as`.taskas.ui.common.BottomNav
import cafe.`as`.taskas.data.local.FilesStore
import cafe.`as`.taskas.data.local.SettingsStore
import cafe.`as`.taskas.data.model.AppSettings
import cafe.`as`.taskas.data.model.LocalFile
import cafe.`as`.taskas.data.model.ServerSettings
import cafe.`as`.taskas.data.server.ServerClient
import cafe.`as`.taskas.data.server.ServerConfig
import cafe.`as`.taskas.data.server.ServerFileTransfer
import cafe.`as`.taskas.ui.main.Session
import cafe.`as`.taskas.util.DateUtils
import cafe.`as`.taskas.util.QrCode
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Обмен файлами — только через собственный сервер Taskas, **всегда по
 * 4-значному коду**.
 *
 * Режим берётся из `settings.system.sync`: `2` — сервер Taskas
 * (prepare → чанки по 4 МиБ → commit, QR = 4-значный код + MD5; скачивание
 * потоком в Downloads с проверкой SHA-256). `0` — оффлайн, обмен недоступен.
 *
 * Показываются прогресс и кнопка отмены; лимиты/квоты сервера приходят
 * понятными русскими сообщениями из ServerClient.
 */
class ShareActivity : AppCompatActivity() {

    private companion object {
        const val DOWNLOAD_DIR = "Taskas"
    }

    private lateinit var tvFileName: TextView
    private lateinit var btnUpload: Button
    private lateinit var progress: ProgressBar
    private lateinit var tvShareStatus: TextView
    private lateinit var btnCancel: Button
    private lateinit var tvCode: TextView
    private lateinit var ivQr: ImageView
    private lateinit var etCode: EditText
    private lateinit var btnDownload: Button

    private var syncMode = 0

    private var pickedUri: Uri? = null
    private var pickedName: String = "file"
    private var pickedMime: String = "application/octet-stream"
    private var pickedSize: Long = 0L

    /** Сервер Taskas, Android < 29: временный файл ждёт выбора папки. */
    private var pendingServerFile: File? = null

    /** MD5 из отсканированного QR, привязанный к распознанному коду (поле хранит только 4 цифры). */
    private val scanBinding = ShareInput.ScanBinding()

    private val cancelFlag = AtomicBoolean(false)

    private val pickFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val (name, size) = readNameAndSize(uri)
            pickedUri = uri
            pickedName = name
            pickedSize = size
            pickedMime = contentResolver.getType(uri) ?: "application/octet-stream"
            tvFileName.text = if (size > 0) "$name · ${size / 1024} КБ" else name
            btnUpload.isEnabled = true
        }

    private val saveFileLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
            val serverFile = pendingServerFile
            pendingServerFile = null
            if (uri == null || serverFile == null) {
                serverFile?.delete()
                return@registerForActivityResult
            }
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            serverFile.inputStream().use { it.copyTo(out) }
                        } ?: error("не удалось открыть файл для записи")
                    }
                    toast(getString(R.string.share_saved))
                } catch (e: Exception) {
                    toast(getString(R.string.share_download_failed, e.message.orEmpty()))
                } finally {
                    serverFile.delete()
                }
            }
        }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents
        if (raw == null) return@registerForActivityResult
        val code = scanBinding.onScanned(raw)
        if (code == null) {
            toast(getString(ShareInput.badIdRes()))
        } else {
            etCode.setText(code)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share)
        BottomNav.bind(this, BottomNav.Tab.SHARE)
        findViewById<ImageButton>(R.id.btnShareMenu)?.setOnClickListener { anchor ->
            val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
            popup.menu.add(0, 1, 0, "Задачи")
            popup.menu.add(0, 2, 1, "Заметки")
            popup.menu.add(0, 3, 2, "Настройки")
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> { startActivity(android.content.Intent(this, cafe.`as`.taskas.ui.main.MainActivity::class.java)); true }
                    2 -> { startActivity(android.content.Intent(this, cafe.`as`.taskas.ui.notes.NotesActivity::class.java)); true }
                    3 -> { startActivity(android.content.Intent(this, cafe.`as`.taskas.ui.main.MainActivity::class.java)); true }
                    else -> false
                }
            }
            popup.show()
        }
        findViewById<ImageButton>(R.id.btnShareSearch)?.setOnClickListener {
            android.widget.Toast.makeText(this, "Поиск по обмену скоро", android.widget.Toast.LENGTH_SHORT).show()
        }
        syncMode = SettingsStore.load(this).system.sync

        tvFileName = findViewById(R.id.tvFileName)
        btnUpload = findViewById(R.id.btnUpload)
        progress = findViewById(R.id.shareProgress)
        tvShareStatus = findViewById(R.id.tvShareStatus)
        btnCancel = findViewById(R.id.btnShareCancel)
        tvCode = findViewById(R.id.tvCode)
        ivQr = findViewById(R.id.ivQr)
        etCode = findViewById(R.id.etCode)
        btnDownload = findViewById(R.id.btnDownload)
        // Ручная правка кода (или его очистка) обнуляет MD5, полученный из QR.
        etCode.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                scanBinding.onFieldTextChanged(s?.toString().orEmpty())
            }
        })

        configureModeUi()

        findViewById<ImageButton>(R.id.btnShareBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnPickFile).setOnClickListener {
            pickFileLauncher.launch(arrayOf("*/*"))
        }
        btnUpload.setOnClickListener { startUpload() }
        btnDownload.setOnClickListener { startDownload() }
        btnCancel.setOnClickListener {
            cancelFlag.set(true)
            btnCancel.isEnabled = false
            tvShareStatus.text = getString(R.string.share_cancelling)
        }
        findViewById<Button>(R.id.btnScan).setOnClickListener {
            scanLauncher.launch(
                ScanOptions()
                    .setCaptureActivity(ShareCaptureActivity::class.java)
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt(getString(R.string.share_scan_qr))
                    .setBeepEnabled(false)
                    .setOrientationLocked(false)
            )
        }
    }

    override fun onStart() {
        super.onStart()
        Session.ensureUnlocked(this)
    }

    override fun onStop() {
        super.onStop()
        Session.onBackground()
    }

    // ---------------------------------------------------------------------
    // Режим
    // ---------------------------------------------------------------------

    /** Поле кода одинаково во всех режимах: 4 цифры (решение владельца). */
    private fun configureModeUi() {
        etCode.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        etCode.hint = getString(ShareInput.hintRes())
        etCode.filters = arrayOf(
            android.text.InputFilter.LengthFilter(ShareInput.maxLength())
        )
        tvCode.textSize = 28f
    }

    private fun modeReady(settings: AppSettings): Boolean =
        syncMode == 2 && ServerSettings.isConfigured(settings)

    private fun showModeNotReady() {
        val message = if (syncMode == 2) {
            getString(R.string.share_need_server)
        } else {
            getString(R.string.share_need_mode)
        }
        toast(message)
    }

    // ---------------------------------------------------------------------
    // Отправка
    // ---------------------------------------------------------------------

    private fun startUpload() {
        val uri = pickedUri ?: return
        val settings = SettingsStore.load(this)
        syncMode = settings.system.sync
        configureModeUi()
        if (!modeReady(settings)) {
            showModeNotReady()
            return
        }

        setBusy(true)
        startTransferUi(getString(R.string.share_uploading))
        lifecycleScope.launch {
            try {
                uploadToServer(settings, uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(getString(R.string.share_upload_failed, e.message.orEmpty()))
            } finally {
                setBusy(false)
                stopTransferUi()
            }
        }
    }

    private suspend fun uploadToServer(settings: AppSettings, uri: Uri) {
        val api = ServerClient(
            ServerConfig(settings.server.url, settings.server.login, settings.server.password)
        )
        // Некоторые провайдеры не отдают OpenableColumns.SIZE — считаем сами.
        val effectiveSize = withContext(Dispatchers.IO) {
            resolveSize(uri, pickedSize)
        }
        if (effectiveSize <= 0) {
            error("не удалось определить размер файла")
        }
        val source = UriFileSource(uri, pickedName, pickedMime, effectiveSize)
        val outcome = withContext(Dispatchers.IO) {
            ServerFileTransfer.upload(
                api = api,
                source = source,
                onProgress = { done, total -> runOnUiThread { updateProgress(done, total) } },
                isCanceled = { cancelFlag.get() }
            )
        }
        when {
            outcome.canceled -> toast(getString(R.string.share_cancelled))
            outcome.ok -> {
                val code = ShareInput.normalizeServerCode(outcome.code)
                if (code == null) {
                    // Без 4-значного кода работать нельзя; hash/file_id не показываем.
                    tvCode.visibility = View.GONE
                    ivQr.visibility = View.GONE
                    toast(getString(R.string.share_code_missing))
                } else {
                    showCode(code, outcome.contentMd5)
                    // Метаданные файла — в локальную таблицу files (без синка).
                    withContext(Dispatchers.IO) {
                        FilesStore.record(
                            this@ShareActivity,
                            LocalFile(
                                id = outcome.sha256,
                                code = code,
                                name = pickedName,
                                mime = pickedMime,
                                size = effectiveSize,
                                sha256 = outcome.sha256
                            ),
                            DateUtils.nowModified()
                        )
                    }
                    toast(
                        if (outcome.dedup) getString(R.string.share_dedup)
                        else getString(R.string.share_uploaded_server, code)
                    )
                }
            }

            else -> toast(getString(R.string.share_upload_failed, outcome.error))
        }
    }

    private fun resolveSize(uri: Uri, declared: Long): Long {
        if (declared > 0) return declared
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                }
                total
            } ?: -1L
        } catch (e: Exception) {
            -1L
        }
    }

    private fun showCode(code: String, md5: String) {
        tvCode.textSize = 28f
        tvCode.text = code
        tvCode.visibility = View.VISIBLE
        val bitmap = QrCode.bitmap(ShareInput.qrPayload(code, md5))
        if (bitmap != null) {
            ivQr.setImageBitmap(bitmap)
            ivQr.visibility = View.VISIBLE
        } else {
            ivQr.visibility = View.GONE
        }
    }

    // ---------------------------------------------------------------------
    // Получение
    // ---------------------------------------------------------------------

    private fun startDownload() {
        val input = etCode.text?.toString()?.trim().orEmpty()
        val settings = SettingsStore.load(this)
        syncMode = settings.system.sync
        configureModeUi()
        if (!modeReady(settings)) {
            showModeNotReady()
            return
        }
        val code = ShareInput.parseCode(input)
        if (code == null) {
            toast(getString(ShareInput.badIdRes()))
            return
        }
        // Поле хранит только 4 цифры, поэтому MD5 берём из привязки к
        // отсканированному коду; для ручного ввода он остаётся null.
        startServerDownload(settings, code, scanBinding.expectedMd5For(code))
    }

    private fun startServerDownload(settings: AppSettings, code: String, expectedMd5: String? = null) {
        setBusy(true)
        cancelFlag.set(false)
        startTransferUi(getString(R.string.share_downloading))
        lifecycleScope.launch {
            var tempFile: File? = null
            var handedOff = false
            var verifiedOk = false
            try {
                val api = ServerClient(
                    ServerConfig(settings.server.url, settings.server.login, settings.server.password)
                )
                val outcome = withContext(Dispatchers.IO) {
                    val file = File(cacheDir, "taskas_download.part")
                    tempFile = file
                    FileOutputStream(file).use { out ->
                        ServerFileTransfer.downloadByCode(
                            api = api,
                            code = code,
                            sink = out,
                            onProgress = { done, total -> runOnUiThread { updateProgress(done, total) } },
                            isCanceled = { cancelFlag.get() },
                            expectedMd5 = expectedMd5
                        )
                    }
                }
                when {
                    outcome.canceled -> toast(getString(R.string.share_cancelled))
                    !outcome.ok -> toast(getString(R.string.share_download_failed, outcome.error))
                    else -> {
                        verifiedOk = outcome.verified
                        val name = outcome.name.ifBlank { code }
                        var savedPath: String? = null
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            savedPath = withContext(Dispatchers.IO) {
                                saveToDownloads(name, tempFile!!)
                            }
                            if (savedPath != null) {
                                toast(getString(R.string.share_saved_path, savedPath))
                                tvShareStatus.text = getString(
                                    R.string.share_download_verified,
                                    outcome.sha256.take(12)
                                )
                            } else {
                                verifiedOk = false
                                toast(getString(R.string.share_download_failed, "не удалось сохранить в Downloads"))
                            }
                        } else {
                            pendingServerFile = tempFile
                            saveFileLauncher.launch(name)
                            handedOff = true
                            tvShareStatus.text = getString(
                                R.string.share_download_verified,
                                outcome.sha256.take(12)
                            )
                        }
                        // Метаданные скачанного файла — в локальную таблицу files.
                        withContext(Dispatchers.IO) {
                            FilesStore.record(
                                this@ShareActivity,
                                LocalFile(
                                    id = outcome.sha256,
                                    code = code,
                                    name = name,
                                    mime = "",
                                    size = outcome.bytes,
                                    sha256 = outcome.sha256,
                                    localPath = savedPath ?: tempFile?.absolutePath.orEmpty()
                                ),
                                DateUtils.nowModified()
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(getString(R.string.share_download_failed, e.message.orEmpty()))
            } finally {
                if (!handedOff) tempFile?.delete()
                setBusy(false)
                stopTransferUi(keepStatus = verifiedOk)
            }
        }
    }

    /** Потоковое сохранение в общую папку Downloads (Android 10+). */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun saveToDownloads(name: String, source: File): String? {
        var insertedUri: Uri? = null
        return try {
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + DOWNLOAD_DIR
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            insertedUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            contentResolver.openOutputStream(insertedUri)?.use { out ->
                source.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException("не удалось открыть выходной поток")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            val updated = contentResolver.update(insertedUri, values, null, null)
            if (updated != 1) throw IllegalStateException("publish не подтверждён")
            "Downloads/$DOWNLOAD_DIR/$name"
        } catch (e: Exception) {
            // Откатываем вставленную строку при любой ошибке после insert.
            insertedUri?.let { uri ->
                runCatching { contentResolver.delete(uri, null, null) }
            }
            null
        }
    }

    // ---------------------------------------------------------------------
    // Приватный источник файла для сервера Taskas
    // ---------------------------------------------------------------------

    private inner class UriFileSource(
        private val uri: Uri,
        override val name: String,
        override val mime: String,
        override val size: Long
    ) : ServerFileTransfer.FileSource {
        override fun open(): InputStream =
            contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("не удалось открыть выбранный файл")
    }

    // ---------------------------------------------------------------------
    // Вспомогательное
    // ---------------------------------------------------------------------

    private fun setBusy(busy: Boolean) {
        btnUpload.isEnabled = !busy && pickedUri != null
        btnDownload.isEnabled = !busy
        findViewById<Button>(R.id.btnPickFile).isEnabled = !busy
    }

    private fun startTransferUi(status: String) {
        cancelFlag.set(false)
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        tvShareStatus.visibility = View.VISIBLE
        tvShareStatus.text = status
        btnCancel.visibility = View.VISIBLE
        btnCancel.isEnabled = true
    }

    private fun stopTransferUi(keepStatus: Boolean = false) {
        progress.visibility = View.GONE
        progress.isIndeterminate = true
        if (!keepStatus) tvShareStatus.visibility = View.GONE
        btnCancel.visibility = View.GONE
    }

    private fun updateProgress(done: Long, total: Long) {
        tvShareStatus.text = if (total > 0) {
            val percent = (done * 100 / total).coerceIn(0, 100)
            getString(R.string.share_progress, percent, formatBytes(done), formatBytes(total))
        } else {
            formatBytes(done)
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> "%.1f МБ".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.1f КБ".format(bytes / 1024.0)
        else -> "$bytes Б"
    }

    private fun readNameAndSize(uri: Uri): Pair<String, Long> {
        var name = "file"
        var size = 0L
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        }
        return name to size
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
