package cafe.`as`.taskas.ui.share

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import cafe.`as`.taskas.R
import cafe.`as`.taskas.ui.main.MainActivity

/**
 * Экспортируемая точка для системного меню «Поделиться» (текст/ссылка).
 * Не показывает собственный UI: передаёт текст в MainActivity, где открывается
 * обычный диалог создания задачи с заполненным текстом.
 */
class ShareToTaskActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = extractSharedText()
        if (text.isBlank()) {
            Toast.makeText(this, R.string.share_to_task_empty, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_SHARE_TEXT, text)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        startActivity(intent)
        finish()
        overridePendingTransition(0, 0)
    }

    private fun extractSharedText(): String {
        val direct = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()
        if (!direct.isNullOrEmpty()) return direct
        val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            ?.toString()?.trim()
        if (!selected.isNullOrEmpty()) return selected
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        return subject
    }
}
