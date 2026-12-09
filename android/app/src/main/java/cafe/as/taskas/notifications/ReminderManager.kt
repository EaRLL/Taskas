package cafe.`as`.taskas.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.model.AppSettings
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Планировщик напоминаний: единственный канал уведомлений и ровно одна
 * отложенная задача WorkManager с уникальным именем.
 *
 * `apply()` идемпотентен и безопасен для главного потока: старый план
 * отменяется, новый ставится по ближайшему слоту из [ReminderPlanner].
 * Пересчёт делается на каждое изменение настроек и после каждого срабатывания
 * (см. [ReminderWorker]), поэтому расписание не «застревает» на старом окне.
 */
object ReminderManager {

    /** Дополнительное поле Intent: MainActivity открывается на фильтре «Сегодня». */
    const val EXTRA_OPEN_TODAY = "cafe.as.taskas.extra.OPEN_TODAY"

    /** Идентификатор канала уведомлений-напоминаний. */
    const val CHANNEL_ID = "taskas_reminders"

    /** Идентификатор единственного уведомления (переиспользуется, чтобы не плодить карточки). */
    const val NOTIFICATION_ID = 1001

    /** Уникальное имя отложенной задачи WorkManager. */
    private const val UNIQUE_WORK_NAME = "taskas_reminder"

    /**
     * Создать канал уведомлений (API 26+; minSdk приложения — 26, поэтому без
     * проверки версии). Повторный вызов безопасен: `createNotificationChannel`
     * для существующего канала только обновляет имя/описание, настройки
     * пользователя не сбрасывает.
     */
    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notify_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notify_channel_description)
            setShowBadge(true)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * Переставить единственное напоминание по текущим [settings].
     *
     * Всегда отменяет прежнюю задачу (иначе после смены окна/интервала
     * остался бы старый план). Если напоминания выключены или ближайшего
     * слота нет — работа просто не ставится. Уведомление здесь не публикуется.
     *
     * Вызывать можно сколько угодно раз и с главного потока: WorkManager
     * принимает запросы асинхронно, а исключения глушатся — сбой планировщика
     * не должен ронять UI.
     */
    fun apply(context: Context, settings: AppSettings) {
        try {
            val workManager = WorkManager.getInstance(context)
            workManager.cancelUniqueWork(UNIQUE_WORK_NAME)

            if (!settings.system.notificationsEnabled) return

            val now = System.currentTimeMillis()
            val next = ReminderPlanner.nextTriggerMillis(
                nowMillis = now,
                zone = ZoneId.systemDefault(),
                enabled = true,
                always = settings.system.notificationAlways,
                intervalHours = settings.system.notificationIntervalHours,
                startMinutes = settings.system.notificationStartMinutes,
                endMinutes = settings.system.notificationEndMinutes
            ) ?: return

            val delayMillis = (next - now).coerceAtLeast(0L)
            val request = OneTimeWorkRequestBuilder<ReminderWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .build()
            workManager.enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        } catch (t: Throwable) {
            // Молча: напоминания — вторичная функция, их сбой не повод падать.
        }
    }

    /** Снять напоминание: отменить отложенную задачу и убрать уже показанное уведомление. */
    fun cancel(context: Context) {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
        } catch (t: Throwable) {
            // WorkManager мог быть недоступен — для cancel это не критично.
        }
        try {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        } catch (t: Throwable) {
            // Уведомления могли быть отключены системой — тоже не критично.
        }
    }
}
