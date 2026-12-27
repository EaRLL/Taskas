package cafe.`as`.taskas.ui.notes

import android.app.AlertDialog
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.local.LoadResult
import cafe.`as`.taskas.data.local.NotesStore
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NotesFile
import cafe.`as`.taskas.ui.main.Session
import cafe.`as`.taskas.util.DateUtils

/**
 * Чистые решения редактора, отделённые от Android Activity, чтобы JVM-тест
 * мог проверить fail-closed поведение без Robolectric/эмулятора.
 */
internal object NoteEditStoragePolicy {
    fun canPersist(load: LoadResult<NotesFile>): Boolean = load is LoadResult.Success

    /** null — хранилище не прочитано; создавать заметку и id нельзя. */
    fun newId(load: LoadResult<NotesFile>, existingIds: Set<String>): String? =
        if (load is LoadResult.Success) DateUtils.newTaskId(existingIds) else null

    /** Вызвать upsert можно только после успешного чтения. */
    fun persist(load: LoadResult<NotesFile>, write: () -> Boolean): Boolean =
        if (canPersist(load)) write() else false

    /** Времена и presence заметки после сохранения в редакторе (RA-11). */
    data class SavedTimestamps(
        val modified: String,
        val textModified: String,
        val hasText: Boolean
    )

    /**
     * Раздельные `modified` (метаданные: title/folder) и `textModified` (текст).
     * Меняется только изменившаяся часть; неизменённая сохраняет прежнюю метку,
     * поэтому правка только заголовка не обновляет текст и не переотправляет его.
     * `hasText` — сохранённый/новый текст; у заметки без текста (metadata-only из
     * sync) правка заголовка не создаёт текст.
     */
    fun savedTimestamps(
        isNew: Boolean,
        title: String,
        lastSavedTitle: String,
        text: String,
        lastSavedText: String,
        existingModified: String,
        existingTextModified: String,
        existingHasText: Boolean,
        now: String
    ): SavedTimestamps {
        val titleChanged = isNew || title != lastSavedTitle
        val textChanged = isNew || text != lastSavedText
        val hasTextNow = existingHasText || textChanged
        val textModified = when {
            !hasTextNow -> ""
            textChanged -> now
            else -> existingTextModified.ifEmpty { existingModified.ifEmpty { now } }
        }
        return SavedTimestamps(
            modified = if (titleChanged) now else existingModified,
            textModified = textModified,
            hasText = hasTextNow
        )
    }
}

/**
 * Редактор заметки.
 *
 * Сохранение — только по кнопке «Сохранить» (или с подтверждением при
 * выходе). Никакого автосохранения и сетевой синхронизации на каждое
 * нажатие клавиши здесь нет.
 */
class NoteEditActivity : AppCompatActivity() {

    private lateinit var etTitle: EditText
    private lateinit var etText: EditText
    private lateinit var tvSave: TextView

    private var noteId: String? = null
    private var dirty = false
    private var loading = true
    private var contentLoaded = false
    private var lastSavedHash: Int = 0
    private var lastSavedTitle: String = ""
    private var lastSavedText: String = ""
    /** Ошибка чтения БД: редактировать/создавать/сохранять нельзя. */
    private var storageBlocked = false
    private var storageErrorShown = false
    /** Папка заметки: UI её не показывает, но при правке нельзя терять. */
    private var existingFolderId: String = ""
    /** Ревизия строки сервера (справочно для локальной БД). */
    private var existingRev: Long = 0L
    private var existingModified: String = ""
    private var existingTextModified: String = ""
    private var existingHasText: Boolean = true

    private val watcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            if (loading) return
            dirty = contentChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Не показывать текст заметки в Recents/скриншотах до и после PIN.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_note_edit)

        etTitle = findViewById(R.id.etNoteEditTitle)
        etText = findViewById(R.id.etNoteEditText)
        tvSave = findViewById(R.id.btnNoteEditSave)

        noteId = intent.getStringExtra("note_id")?.takeIf { NotesStore.isValidId(it) }

        // Текст заметки читается только после проверки PIN в onStart:
        // при восстановлении процесса или возврате из фона редактор не должен
        // успеть показать содержимое до разблокировки.
        etTitle.addTextChangedListener(watcher)
        etText.addTextChangedListener(watcher)

        findViewById<ImageButton>(R.id.btnNoteEditBack).setOnClickListener { confirmClose() }
        tvSave.setOnClickListener { saveAndFinish() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmClose()
        })
    }

    override fun onStart() {
        super.onStart()
        if (!Session.ensureUnlocked(this)) return
        if (!contentLoaded) {
            contentLoaded = true
            loadNoteContent()
        }
    }

    override fun onStop() {
        super.onStop()
        Session.onBackground()
    }

    private fun loadNoteContent() {
        when (val loaded = NotesStore.loadResult(this)) {
            is LoadResult.Success -> {
                val existing = noteId?.let { id ->
                    loaded.value.notes.firstOrNull { it.id == id }
                }
                if (existing != null) {
                    etTitle.setText(existing.title)
                    etText.setText(existing.text)
                    lastSavedTitle = existing.title
                    lastSavedText = existing.text
                    existingFolderId = existing.folderId
                    existingRev = existing.rev
                    existingModified = existing.modified
                    existingTextModified = existing.textModified
                    existingHasText = existing.hasText
                } else {
                    lastSavedTitle = ""
                    lastSavedText = ""
                }
                lastSavedHash = hashText()
                loading = false
            }
            is LoadResult.Failure -> {
                // Не выдаём ошибку за «новую/пустую заметку»: иначе пустой
                // редактор перезапишет существующую заметку при Save.
                blockStorage()
            }
        }
    }

    private fun blockStorage() {
        storageBlocked = true
        loading = false
        etTitle.isEnabled = false
        etText.isEnabled = false
        tvSave.isEnabled = false
        if (storageErrorShown || isFinishing || isDestroyed) return
        storageErrorShown = true
        AlertDialog.Builder(this)
            .setTitle("Ошибка хранилища")
            .setMessage(
                "Не удалось прочитать заметку. Редактор закрыт, данные не изменены."
            )
            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun contentChanged(): Boolean =
        etTitle.text.toString() != lastSavedTitle || etText.text.toString() != lastSavedText

    private fun hashText(): Int =
        (etTitle.text.toString() + "\n" + etText.text.toString()).hashCode()

    private fun saveAndFinish() {
        if (saveLocal(showToast = true)) {
            finish()
        }
    }

    /** Сохранить локально. Возвращает true при успехе. */
    private fun saveLocal(showToast: Boolean): Boolean {
        if (storageBlocked) {
            blockStorage()
            return false
        }
        // Повторно проверяем хранилище непосредственно перед записью: если
        // чтение сломалось после открытия редактора, upsert не вызываем.
        val loaded = NotesStore.loadResult(this)
        if (loaded is LoadResult.Failure) {
            blockStorage()
            return false
        }
        val title = etTitle.text.toString().trim()
        val text = etText.text.toString()
        val currentHash = (title + "\n" + text).hashCode()
        if (!dirty && currentHash == lastSavedHash && noteId != null) {
            if (showToast) toast(getString(R.string.notes_saved))
            return true
        }
        val id = noteId ?: newId(loaded)
        if (id == null) {
            blockStorage()
            return false
        }
        val now = DateUtils.nowModified()
        val stamps = NoteEditStoragePolicy.savedTimestamps(
            isNew = noteId == null,
            title = title,
            lastSavedTitle = lastSavedTitle,
            text = text,
            lastSavedText = lastSavedText,
            existingModified = existingModified,
            existingTextModified = existingTextModified,
            existingHasText = existingHasText,
            now = now
        )
        val note = Note(
            id = id,
            title = title,
            modified = stamps.modified,
            text = text,
            textModified = stamps.textModified,
            hasText = stamps.hasText,
            folderId = existingFolderId,
            rev = existingRev
        )
        val saved = NoteEditStoragePolicy.persist(loaded) {
            NotesStore.upsert(this, note)
        }
        if (!saved) {
            toast(getString(R.string.notes_save_failed))
            return false
        }
        noteId = id
        existingModified = note.modified
        existingTextModified = note.textModified
        existingHasText = note.hasText
        lastSavedTitle = title
        lastSavedText = text
        lastSavedHash = currentHash
        dirty = false
        if (showToast) toast(getString(R.string.notes_saved))
        return true
    }

    /** null — чтение БД не удалось/создавать id нельзя. */
    private fun newId(load: LoadResult<NotesFile>): String? {
        val existingIds = (load as? LoadResult.Success)?.value?.notes
            ?.mapTo(HashSet()) { it.id }
            ?: emptySet()
        return NoteEditStoragePolicy.newId(load, existingIds)
    }

    private fun confirmClose() {
        if (storageBlocked) {
            finish()
            return
        }
        if (!dirty) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.notes_unsaved_title)
            .setMessage(R.string.notes_unsaved_message)
            .setPositiveButton(R.string.notes_save) { _, _ -> saveAndFinish() }
            .setNegativeButton(R.string.notes_discard) { _, _ -> finish() }
            .setNeutralButton(R.string.notes_cancel, null)
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
