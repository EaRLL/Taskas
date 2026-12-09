package cafe.`as`.taskas.notifications

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import cafe.`as`.taskas.data.local.SettingsStore
import cafe.`as`.taskas.data.model.AppSettings

class ReminderWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val context = applicationContext

        val settings: AppSettings = try {
            SettingsStore.load(context)
        } catch (t: Throwable) {
            AppSettings()
        }

        if (!settings.system.notificationsEnabled) return Result.success()

        try {
            ReminderNotification.postToday(context)
        } catch (t: Throwable) {
            // Показ уведомления не должен мешать перепланированию.
        }

        try {
            ReminderManager.apply(context, settings)
        } catch (t: Throwable) {
            // apply() сам глушит ошибки WorkManager; здесь страховка.
        }

        return Result.success()
    }
}
