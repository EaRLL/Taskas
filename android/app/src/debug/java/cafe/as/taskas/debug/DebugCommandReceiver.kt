package cafe.`as`.taskas.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import cafe.`as`.taskas.notifications.ReminderNotification
import cafe.`as`.taskas.ui.assistant.AssistantDebugBridge
import java.nio.charset.StandardCharsets

/**
 * Debug-only приёмник тестовых команд:
 * `adb shell am broadcast -a cafe.as.taskas.DEBUG_COMMAND -n cafe.as.taskas/.debug.DebugCommandReceiver --es text64 <base64>`
 *
 * Он не заменяет распознавание речи, а позволяет проверить UI-сценарии
 * (подтверждение, поиск, фильтры) на уже расшифрованном тексте.
 */
class DebugCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "cafe.as.taskas.DEBUG_NOTIFY") {
            ReminderNotification.ensureDebugChannel(context)
            ReminderNotification.postToday(context)
            return
        }
        val raw = intent.getStringExtra("text")
        val encoded = intent.getStringExtra("text64")
        val text = raw
            ?: encoded?.let {
                String(Base64.decode(it, Base64.NO_WRAP), StandardCharsets.UTF_8)
            }
        Log.d("TaskasVoice", "debug command receiver: text=${text?.take(80)} overlay=${AssistantDebugBridge.overlay != null}")
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        AssistantDebugBridge.overlay?.processCommandForTest(trimmed)
            ?: Log.w("TaskasVoice", "overlay is not initialized yet")
    }
}
