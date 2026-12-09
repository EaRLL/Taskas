package cafe.`as`.taskas.ui.notes

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import cafe.`as`.taskas.R
import cafe.`as`.taskas.ui.common.BottomNav
import cafe.`as`.taskas.data.model.AppSettings
import cafe.`as`.taskas.ui.main.Session
import cafe.`as`.taskas.data.local.NotesStore
import cafe.`as`.taskas.data.local.SettingsStore
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.server.ServerSyncManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NotesActivity : AppCompatActivity() {

    private lateinit var adapter: NotesAdapter
    private lateinit var rvNotes: RecyclerView
    private lateinit var btnSearchIcon: ImageButton
    private lateinit var llSearchField: LinearLayout
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageButton
    private var searchQuery = ""

    private lateinit var btnNotesSync: ImageButton
    private lateinit var btnAddNote: ImageButton
    private var syncAnimator: android.animation.ObjectAnimator? = null

    private lateinit var tvNotesTitle: android.widget.TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_notes)

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (llSearchField.visibility == View.VISIBLE) {
                    hideSearchField(clearText = true)
                } else {
                    // «Отключаем» этот callback и вызываем стандартный back
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        rvNotes = findViewById(R.id.rvNotes)
        BottomNav.bind(this, BottomNav.Tab.NOTES)
        btnSearchIcon = findViewById(R.id.btnNotesSearchIcon)
        findViewById<ImageButton>(R.id.btnNotesMenu)?.let { menu ->
            menu.setOnClickListener { showNotesMenu(menu) }
        }
        findViewById<com.google.android.material.floatingactionbutton.FloatingActionButton>(R.id.fabAddNote)?.let { fab ->
            fab.setOnClickListener { startActivity(Intent(this, NoteEditActivity::class.java)) }
        }
        btnAddNote = findViewById(R.id.btnAddNote)
        btnAddNote.setOnClickListener {
            startActivity(Intent(this, NoteEditActivity::class.java))
        }
        llSearchField = findViewById(R.id.llNotesSearchField)
        etSearch = findViewById(R.id.etNotesSearch)
        btnClearSearch = findViewById(R.id.btnNotesClearSearch)

        tvNotesTitle = findViewById(R.id.tvNotesTitle)

        adapter = NotesAdapter(onNoteDoubleTap = { openNote(it) })
        rvNotes.layoutManager = LinearLayoutManager(this)
        rvNotes.adapter = adapter

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        btnNotesSync = findViewById(R.id.btnNotesSync)
        btnNotesSync.setOnClickListener {
            if (syncAnimator?.isRunning == true) return@setOnClickListener
            performSync()
        }
        btnSearchIcon.setOnClickListener { showSearchField() }
        btnClearSearch.setOnClickListener {
            etSearch.setText("")
            searchQuery = ""
            btnClearSearch.visibility = View.GONE
            filterNotes()
        }

        etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, s1: Int, s2: Int, s3: Int) {}
            override fun onTextChanged(s: CharSequence?, s1: Int, s2: Int, s3: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                searchQuery = s?.toString() ?: ""
                btnClearSearch.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                filterNotes()
            }
        })

        loadNotes()
    }

    override fun onStart() {
        super.onStart()
        Session.ensureUnlocked(this)
    }

    override fun onStop() {
        super.onStop()
        Session.onBackground()
    }

    override fun onResume() {
        super.onResume()
        // После редактора/синхронизации список должен обновиться.
        loadNotes()
    }

    private fun startSyncAnimation() {
        if (syncAnimator?.isRunning == true) return
        btnNotesSync.isEnabled = false
        syncAnimator = android.animation.ObjectAnimator.ofFloat(btnNotesSync, "rotation", 0f, 360f).apply {
            duration = 1000
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            start()
        }
    }

    private fun stopSyncAnimation() {
        syncAnimator?.cancel()
        syncAnimator = null
        btnNotesSync.rotation = 0f
        btnNotesSync.isEnabled = true
    }

    private fun showSearchField() {
        btnSearchIcon.visibility = View.GONE
        llSearchField.visibility = View.VISIBLE
        etSearch.requestFocus()
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(etSearch, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSearchField(clearText: Boolean = true) {
        if (clearText) {
            etSearch.setText("")
            searchQuery = ""
        }
        btnSearchIcon.visibility = View.VISIBLE
        llSearchField.visibility = View.GONE
        btnClearSearch.visibility = View.GONE
        filterNotes()
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
    }

    private fun loadNotes() {
        val file = NotesStore.load(this)
        val sorted = file.notes.sortedByDescending { it.id }
        adapter.submitList(sorted)
    }

    private fun showNotesMenu(anchor: android.view.View) {
        val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Синхронизировать")
        popup.menu.add(0, 2, 1, "Настройки")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { performSync(); true }
                2 -> { startActivity(Intent(this, cafe.`as`.taskas.ui.main.MainActivity::class.java)); true }
                else -> false
            }
        }
        popup.show()
    }

    private fun filterNotes() {
        val file = NotesStore.load(this)
        val q = searchQuery.trim().lowercase()
        val filtered = if (q.isEmpty()) file.notes.sortedByDescending { it.id }
        else file.notes.filter { it.title.lowercase().contains(q) }.sortedByDescending { it.id }
        adapter.submitList(filtered)
    }

    private fun performSync() {
        startSyncAnimation()

        val settings = SettingsStore.load(this)
        when (settings.system.sync) {
            0 -> {
                Toast.makeText(this, "Синхронизация недоступна в оффлайн-режиме", Toast.LENGTH_SHORT).show()
                stopSyncAnimation()
            }

            2 -> performServerNotesSync(settings)
            else -> {
                Toast.makeText(this, "Неизвестный режим синхронизации", Toast.LENGTH_LONG).show()
                stopSyncAnimation()
            }
        }
    }

    /**
     * Сервер Taskas: задачи и заметки идут общим циклом pull→push, поэтому
     * отсюда вызывается тот же [ServerSyncManager.sync], что и с экрана задач.
     */
    private fun performServerNotesSync(settings: AppSettings) {
        if (!ServerSyncManager.isConfigured(settings)) {
            Toast.makeText(
                this,
                "Сервер Taskas: укажите адрес, логин и пароль в настройках",
                Toast.LENGTH_LONG
            ).show()
            stopSyncAnimation()
            return
        }
        lifecycleScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    ServerSyncManager.sync(this@NotesActivity, settings)
                }
                loadNotes()
                val text = if (outcome.ok) {
                    outcome.message
                } else {
                    "Синхронизация не удалась: ${outcome.message}"
                }
                Toast.makeText(this@NotesActivity, text, Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(
                    this@NotesActivity,
                    "Ошибка синхронизации: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                stopSyncAnimation()
            }
        }
    }

    // ---------------------------------------------------------------------
    // Создание и редактирование заметок в этой версии не поддерживается:
    // заметки доступны только для просмотра (как решил владелец продукта).
    // ---------------------------------------------------------------------


    private fun openNote(note: Note) {
        val intent = Intent(this, NoteViewActivity::class.java)
        intent.putExtra("note_id", note.id)
        intent.putExtra("note_title", note.title)
        startActivity(intent)
    }
}