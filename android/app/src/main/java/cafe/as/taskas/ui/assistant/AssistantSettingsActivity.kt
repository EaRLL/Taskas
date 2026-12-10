package cafe.`as`.taskas.ui.assistant

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import cafe.`as`.taskas.R
import cafe.`as`.taskas.ai.AssistantBrain
import cafe.`as`.taskas.ai.CommandBank
import cafe.`as`.taskas.ai.CommandBankIntent
import cafe.`as`.taskas.ui.main.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Раздел «ИИ-Помощник»: модель (загрузка/выгрузка) и банк шаблонов команд.
 * Выбор модели перенесён сюда из голосового оверлея.
 */
class AssistantSettingsActivity : ComponentActivity() {

    private lateinit var tvModelStatus: TextView
    private lateinit var btnImport: Button
    private lateinit var btnDelete: Button
    private lateinit var tvTemplatesCount: TextView
    private lateinit var llTemplates: LinearLayout
    private var contentLoaded = false

    private val modelPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) importModel(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Настройки помощника не должны попадать в Recents/скриншоты.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_assistant_settings)

        tvModelStatus = findViewById(R.id.tvAssistantModelStatus)
        btnImport = findViewById(R.id.btnAssistantImport)
        btnDelete = findViewById(R.id.btnAssistantDelete)
        tvTemplatesCount = findViewById(R.id.tvAssistantTemplatesCount)
        llTemplates = findViewById(R.id.llAssistantTemplates)

        findViewById<Button>(R.id.btnAssistantBack).setOnClickListener { finish() }
        btnImport.setOnClickListener {
            modelPicker.launch(arrayOf("*/*"))
        }
        btnDelete.setOnClickListener { confirmDeleteModel() }

        // Данные (модель/шаблоны) загружаются в onStart после PIN-guard,
        // чтобы не показать их при восстановлении процесса до разблокировки.
    }

    override fun onStart() {
        super.onStart()
        if (!Session.ensureUnlocked(this)) return
        if (!contentLoaded) {
            contentLoaded = true
            refreshModel()
            showTemplates()
        }
    }

    override fun onStop() {
        super.onStop()
        Session.onBackground()
    }

    private fun refreshModel() {
        val installed = AssistantBrain.isModelInstalled(this)
        if (installed) {
            val size = AssistantBrain.modelSizeBytes(this)
            tvModelStatus.text = getString(
                R.string.assistant_model_current,
                AssistantBrain.MODEL_FILE_NAME,
                formatBytes(size)
            )
        } else {
            tvModelStatus.text = getString(R.string.assistant_model_not_loaded)
        }
        btnDelete.isEnabled = installed
    }

    private fun importModel(uri: Uri) {
        tvModelStatus.text = getString(R.string.assistant_model_importing)
        btnImport.isEnabled = false
        btnDelete.isEnabled = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                AssistantBrain.importModel(this@AssistantSettingsActivity, uri)
            }
            btnImport.isEnabled = true
            val size = result.getOrNull()
            if (size != null) {
                Toast.makeText(
                    this@AssistantSettingsActivity,
                    getString(R.string.assistant_model_import_ok, formatBytes(size)),
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this@AssistantSettingsActivity,
                    getString(
                        R.string.assistant_model_import_failed,
                        result.exceptionOrNull()?.message ?: "неизвестная ошибка"
                    ),
                    Toast.LENGTH_LONG
                ).show()
            }
            refreshModel()
        }
    }

    private fun confirmDeleteModel() {
        AlertDialog.Builder(this)
            .setTitle(R.string.assistant_model_unload)
            .setMessage(R.string.assistant_model_delete_confirm)
            .setNegativeButton(R.string.assistant_cancel, null)
            .setPositiveButton(R.string.assistant_model_unload) { _, _ ->
                AssistantBrain.deleteModel(this)
                CommandBank.refresh()
                Toast.makeText(this, R.string.assistant_model_unloaded, Toast.LENGTH_SHORT).show()
                refreshModel()
            }
            .show()
    }

    private fun showTemplates() {
        val templates = CommandBank.templates(this)
            .sortedWith(
                compareByDescending<cafe.`as`.taskas.ai.CommandTemplate> { it.learned }
                    .thenByDescending { it.priority }
            )
        tvTemplatesCount.text = getString(R.string.assistant_templates_count, templates.size)
        llTemplates.removeAllViews()
        if (templates.isEmpty()) {
            val empty = TextView(this).apply {
                text = getString(R.string.assistant_templates_empty)
                setTextColor(getColor(R.color.text_secondary))
                textSize = 14f
                setPadding(0, dp(8), 0, dp(8))
            }
            llTemplates.addView(empty)
            return
        }
        for (template in templates) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            val title = TextView(this).apply {
                text = template.name
                setTextColor(getColor(R.color.text_primary))
                textSize = 15f
            }
            val details = TextView(this).apply {
                text = "${intentLabel(template.intent)} · ${template.pattern}"
                setTextColor(getColor(R.color.text_secondary))
                textSize = 13f
                setPadding(0, dp(4), 0, 0)
            }
            row.addView(title)
            row.addView(details)
            llTemplates.addView(row)
            val divider = View(this).apply {
                setBackgroundColor(getColor(R.color.text_secondary))
                alpha = 0.15f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(1)
                )
            }
            llTemplates.addView(divider)
        }
    }

    private fun intentLabel(intent: CommandBankIntent): String = when (intent) {
        CommandBankIntent.CREATE_TASK -> "Создание задачи"
        CommandBankIntent.SEARCH_TASKS -> "Поиск"
        CommandBankIntent.OPEN_FILTER -> "Открыть фильтр"
        CommandBankIntent.QUERY_TASKS -> "Вопрос"
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format(
            Locale.US, "%.1f ГБ", bytes / (1024.0 * 1024.0 * 1024.0)
        )
        bytes >= 1024L * 1024L -> String.format(
            Locale.US, "%.0f МБ", bytes / (1024.0 * 1024.0)
        )
        else -> String.format(Locale.US, "%.0f КБ", bytes / 1024.0)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
