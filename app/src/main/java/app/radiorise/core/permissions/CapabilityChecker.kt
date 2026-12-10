package app.radiorise.core.permissions

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/**
 * Снимок готовности (04.6/9.4): точные будильники, уведомления, FSI.
 * Никаких фиктивных успехов: каждый пункт — состояние + объяснение + Intent при наличии.
 */
data class CapabilitySnapshot(
    val exactAlarms: Boolean,
    val notifications: Boolean,
    val fullScreenIntent: Boolean,
)

object CapabilityChecker {
    fun snapshot(context: Context): CapabilitySnapshot = CapabilitySnapshot(
        exactAlarms = exactAlarmsAllowed(context),
        notifications = app.radiorise.alarm.notification.Notifications.canPostNotifications(context),
        fullScreenIntent = app.radiorise.alarm.notification.Notifications.canUseFullScreenIntent(context),
    )

    fun exactAlarmsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    fun exactAlarmSettingsIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= 31) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
        } else null

    /**
     * FSI на API 34+ — отдельный special access, не экран уведомлений.
     * Ниже 34 системного экрана нет → fallback на app notification settings.
     */
    fun fullScreenIntentSettingsIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= 34) {
            return Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
                .setData(android.net.Uri.parse("package:${context.packageName}"))
        }
        return Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }
}
