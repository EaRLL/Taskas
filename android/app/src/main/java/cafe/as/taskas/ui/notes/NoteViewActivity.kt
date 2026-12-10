package cafe.`as`.taskas.ui.notes

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.local.LoadResult
import cafe.`as`.taskas.data.local.NotesStore
import cafe.`as`.taskas.ui.main.Session
import com.vladsch.flexmark.ext.footnotes.FootnoteExtension
import com.vladsch.flexmark.ext.gfm.tasklist.TaskListExtension
import com.vladsch.flexmark.ext.tables.TablesExtension
import com.vladsch.flexmark.html.HtmlRenderer
import com.vladsch.flexmark.parser.Parser
import com.vladsch.flexmark.util.data.MutableDataSet

class NoteViewActivity : AppCompatActivity() {

    private var noteId: String = ""
    private var noteTitle: String = ""
    private lateinit var tvTitle: TextView
    private lateinit var webView: WebView
    private var guardPassed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Не показывать текст заметки в Recents/скриншотах.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_note_view)

        noteId = intent.getStringExtra("note_id") ?: run { finish(); return }
        noteTitle = intent.getStringExtra("note_title") ?: ""

        tvTitle = findViewById(R.id.tvNoteViewTitle)
        webView = findViewById(R.id.webView)
        findViewById<ImageButton>(R.id.btnNoteViewBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.btnNoteViewEdit).setOnClickListener {
            startActivity(
                Intent(this, NoteEditActivity::class.java)
                    .putExtra("note_id", noteId)
            )
        }
        // Содержимое рендерится только после PIN-guard в onStart/onResume.
    }

    override fun onStart() {
        super.onStart()
        if (!Session.ensureUnlocked(this)) return
        guardPassed = true
        render()
    }

    override fun onResume() {
        super.onResume()
        // После возврата из редактора показывает свежий текст; но только если
        // PIN-guard уже пройден (иначе onStart уже увёл на PIN).
        if (guardPassed && Session.isUnlocked()) render()
    }

    private fun render() {
        val loaded = NotesStore.loadResult(this)
        if (loaded is LoadResult.Failure) {
            showStorageError()
            return
        }
        val note = (loaded as LoadResult.Success).value.notes.firstOrNull { it.id == noteId }
        val title = note?.title?.ifBlank { noteTitle } ?: noteTitle
        tvTitle.text = title
        val md = note?.text ?: NotesStore.readText(this, noteId)

        // Настройка Flexmark с нужными расширениями
        val options = MutableDataSet()
        options.set(Parser.EXTENSIONS, listOf(
            TablesExtension.create(),      // таблицы
            TaskListExtension.create(),   // чекбоксы
            FootnoteExtension.create()    // сноски
        ))
        // Опционально: разрешить HTML в Markdown (если нужно)
        options.set(HtmlRenderer.ESCAPE_HTML, false)

        val parser = Parser.builder(options).build()
        val renderer = HtmlRenderer.builder(options).build()
        val document = parser.parse(md)
        val htmlBody = renderer.render(document)

        // Оборачиваем в HTML с CSS для тёмной темы
        val fullHtml = buildHtmlPage(htmlBody)

        webView.settings.javaScriptEnabled = false
        webView.setBackgroundColor(getColor(R.color.bg_main))
        // Безопасность: заметка может содержать HTML с удалёнными ресурсами
        // (<img src="http://…"> и т.п.). JS выключен, а все http(s)-подгрузки
        // (subresource-запросы) перехватываем и глушим пустым ответом —
        // notes не должны ни к чему обращаться в сети. data:/file: не трогаем.
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val scheme = request.url.scheme?.lowercase()
                if (scheme == "http" || scheme == "https") {
                    return WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }
        }
        // loadDataWithBaseURL — правильный способ для локального контента
        webView.loadDataWithBaseURL(null, fullHtml, "text/html", "UTF-8", null)
    }

    /** Ошибка чтения — явное состояние, а не пустая заметка. */
    private fun showStorageError() {
        tvTitle.text = "Ошибка чтения заметки"
        findViewById<TextView>(R.id.btnNoteViewEdit).isEnabled = false
        webView.settings.javaScriptEnabled = false
        webView.loadDataWithBaseURL(
            null,
            buildHtmlPage(
                "<p>Не удалось прочитать заметку из локального хранилища.</p>" +
                    "<p>Данные не изменены; попробуйте открыть заметку ещё раз.</p>"
            ),
            "text/html",
            "UTF-8",
            null
        )
    }

    override fun onStop() {
        super.onStop()
        Session.onBackground()
    }

    private fun buildHtmlPage(body: String): String {
        val bgColor = String.format("#%06X", 0xFFFFFF and getColor(R.color.bg_main))
        val textColor = String.format("#%06X", 0xFFFFFF and getColor(R.color.text_primary))
        val accentColor = String.format("#%06X", 0xFFFFFF and getColor(R.color.accent))
        val codeBg = String.format("#%06X", 0xFFFFFF and getColor(R.color.panel_main))
        val borderColor = String.format("#%06X", 0xFFFFFF and getColor(R.color.border))

        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <style>
                    body {
                        background-color: $bgColor;
                        color: $textColor;
                        font-family: -apple-system, sans-serif;
                        font-size: 15px;
                        line-height: 1.6;
                        padding: 16px;
                        margin: 0;
                    }
                    h1, h2, h3, h4, h5, h6 { color: $textColor; margin-top: 1.2em; }
                    a { color: $accentColor; }
                    code {
                        background-color: $codeBg;
                        color: $accentColor;
                        padding: 2px 6px;
                        border-radius: 4px;
                        font-family: monospace;
                    }
                    pre {
                        background-color: $codeBg;
                        padding: 12px;
                        border-radius: 8px;
                        overflow-x: auto;
                    }
                    pre code { background: none; padding: 0; }
                    table {
                        border-collapse: collapse;
                        width: 100%;
                        margin: 1em 0;
                    }
                    th, td {
                        border: 1px solid $borderColor;
                        padding: 8px;
                        text-align: left;
                    }
                    th { background-color: $codeBg; }
                    blockquote {
                        border-left: 4px solid $accentColor;
                        margin: 1em 0;
                        padding-left: 16px;
                        color: $textColor;
                        opacity: 0.8;
                    }
                    .footnotes {
                        border-top: 1px solid $borderColor;
                        margin-top: 2em;
                        padding-top: 1em;
                        font-size: 0.9em;
                    }
                    input[type="checkbox"] { margin-right: 6px; }
                    ul { padding-left: 1.2em; }
                    li { margin: 0.3em 0; }
                </style>
            </head>
            <body>$body</body>
            </html>
        """.trimIndent()
    }
}