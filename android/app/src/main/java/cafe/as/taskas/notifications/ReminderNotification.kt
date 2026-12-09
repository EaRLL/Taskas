package cafe.`as`.taskas.notifications

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.local.TasksStore
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TaskState
import cafe.`as`.taskas.ui.main.MainActivity
import cafe.`as`.taskas.util.DateUtils

/**
 * Содержимое напоминания о сегодняшних задачах.
 *
 * Вынесено из [ReminderWorker], чтобы один и тот же код показывал обычное
 * напоминание и отладочную карточку (debug-сборка).
 */
object ReminderNotification {

    /** Активные задачи на сегодня — именно их текст показываем в шторке. */
    fun todayActiveTasks(context: Context): List<Task> =
        TasksStore.load(context).tasks.filter { task ->
            task.state != TaskState.DONE &&
                task.hasDue &&
                DateUtils.daysBetweenToday(task.dueYear, task.dueMonth, task.dueDay) == 0 &&
                task.text.isNotBlank()
        }

    /** Можно ли показать уведомление (канал + POST_NOTIFICATIONS). */
    fun canPost(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    /** Канал нужен и до планировщика: уведомление может показать debug-тест. */
    fun ensureDebugChannel(context: Context) {
        ReminderManager.ensureChannel(context)
    }

    /**
     * Показать уведомление со списком задач. Возвращает false, если показывать
     * нечего/нельзя.
     */
    @android.annotation.SuppressLint("MissingPermission")
    fun postToday(context: Context): Boolean {
        val tasks = todayActiveTasks(context)
        if (tasks.isEmpty() || !canPost(context)) return false
        ReminderManager.ensureChannel(context)

        val count = tasks.size
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(ReminderManager.EXTRA_OPEN_TODAY, true)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE_OPEN_TODAY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val items = tasks.map { it.text.trim().replace('\n', ' ') }
        val fullText = items.joinToString("\n") { "• $it" }
        val collapsed = if (count <= 3) {
            items.joinToString(" · ")
        } else {
            items.take(3).joinToString(" · ") + "\n" +
                context.getString(R.string.notify_today_more, count - 3)
        }
        val title = context.resources.getQuantityString(
            R.plurals.notify_today_tasks,
            count,
            count
        )

        val notification = NotificationCompat.Builder(context, ReminderManager.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(collapsed)
            .setNumber(count)
            .setSubText(context.getString(R.string.notify_today_expand))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(fullText)
                    .setBigContentTitle(title)
                    .setSummaryText(title)
            )
            .setContentIntent(pendingIntent)
            .addAction(0, context.getString(R.string.notify_today_open), pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()

        NotificationManagerCompat.from(context)
            .notify(ReminderManager.NOTIFICATION_ID, notification)
        return true
    }

    private const val REQUEST_CODE_OPEN_TODAY = 0
}
