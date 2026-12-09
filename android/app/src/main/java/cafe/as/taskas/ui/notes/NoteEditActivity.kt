package cafe.`as`.taskas.ui.notes

import android.app.AlertDialog
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.local.NotesStore
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.util.DateUtils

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
    private var lastSavedHash: Int = 0
    private var lastSavedTitle: String = ""
    private var lastSavedText: String = ""
    /** Папка заметки: UI её не показывает, но при правке нельзя терять. */
    private var existingFolderId: String = ""
    /** Ревизия строки сервера (справочно для локальной БД). */
    private var existingRev: Long = 0L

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
        setContentView(R.layout.activity_note_edit)

        etTitle = findViewById(R.id.etNoteEditTitle)
        etText = findViewById(R.id.etNoteEditText)
        tvSave = findViewById(R.id.btnNoteEditSave)

        noteId = intent.getStringExtra("note_id")?.takeIf { NotesStore.isValidId(it) }
        val existing = noteId?.let { id ->
            NotesStore.load(this).notes.firstOrNull { it.id == id }
        }
        if (existing != null) {
            etTitle.setText(existing.title)
            etText.setText(existing.text)
            lastSavedTitle = existing.title
            lastSavedText = existing.text
            existingFolderId = existing.folderId
            existingRev = existing.rev
        } else {
            lastSavedTitle = ""
            lastSavedText = ""
        }
        lastSavedHash = hashText()
        loading = false

        etTitle.addTextChangedListener(watcher)
        etText.addTextChangedListener(watcher)

        findViewById<ImageButton>(R.id.btnNoteEditBack).setOnClickListener { confirmClose() }
        tvSave.setOnClickListener { saveAndFinish() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmClose()
        })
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
        val title = etTitle.text.toString().trim()
        val text = etText.text.toString()
        val currentHash = (title + "\n" + text).hashCode()
        if (!dirty && currentHash == lastSavedHash && noteId != null) {
            if (showToast) toast(getString(R.string.notes_saved))
            return true
        }
        val id = noteId ?: newId()
        val note = Note(
            id = id,
            title = title,
            modified = DateUtils.nowModified(),
            text = text,
            folderId = existingFolderId,
            rev = existingRev
        )
        val saved = NotesStore.upsert(this, note)
        if (!saved) {
            toast(getString(R.string.notes_save_failed))
            return false
        }
        noteId = id
        lastSavedTitle = title
        lastSavedText = text
        lastSavedHash = currentHash
        dirty = false
        if (showToast) toast(getString(R.string.notes_saved))
        return true
    }

    private fun newId(): String {
        val ids = NotesStore.load(this).notes.map { it.id }.toHashSet()
        return DateUtils.newTaskId(ids)
    }

    private fun confirmClose() {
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
