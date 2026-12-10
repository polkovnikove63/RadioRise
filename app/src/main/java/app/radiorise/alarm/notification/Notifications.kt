package app.radiorise.alarm.notification

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import app.radiorise.R
import app.radiorise.alarm.receiver.AlarmActionReceiver

/**
 * Уведомления звонка (8.5): HIGH-канал CATEGORY_ALARM, ЗВУК КАНАЛА ОТКЛЮЧЁН
 * (исключение второго сигнала), отдельный media-канал. Stop/Snooze — explicit immutable
 * actions по sessionId/commandId.
 */
object Notifications {

    const val CHANNEL_ALARM = "alarm_ring"
    const val CHANNEL_MEDIA = "media_playback"
    const val CHANNEL_PREWARM = "alarm_prewarm"
    const val NOTIFICATION_ID_ALARM = 1001
    const val NOTIFICATION_ID_MEDIA = 1002
    const val NOTIFICATION_ID_PREWARM = 1003

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val alarm = NotificationChannel(
            CHANNEL_ALARM,
            context.getString(R.string.tab_alarms),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            // Звук канала отключён: единственный сигнал — аудиодвижок USAGE_ALARM.
            setSound(null, null)
            enableVibration(false)
            setBypassDnd(false)
        }
        val media = NotificationChannel(
            CHANNEL_MEDIA,
            context.getString(R.string.tab_radio),
            NotificationManager.IMPORTANCE_LOW,
        )
        val prewarm = NotificationChannel(
            CHANNEL_PREWARM,
            "Подготовка будильника",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(alarm)
        nm.createNotificationChannel(media)
        nm.createNotificationChannel(prewarm)
    }

    /** Тихий FGS на T−10 с: без звука/вибрации, только чтобы держать prewarm Exo. */
    fun prewarmNotification(context: Context): Notification =
        NotificationCompat.Builder(context, CHANNEL_PREWARM)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText("Подготовка радио к будильнику")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    fun canPostNotifications(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
        } else true

    fun canUseFullScreenIntent(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 34) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.canUseFullScreenIntent()
        } else true

    fun alarmNotification(
        context: Context,
        sessionId: String,
        generation: Int,
        title: String,
        text: String,
        snoozeMinutes: Int = 5,
    ): Notification {
        val stopIntent = Intent(AlarmActionReceiver.ACTION_STOP)
            .setClass(context, AlarmActionReceiver::class.java)
            .putExtra(AlarmActionReceiver.EXTRA_SESSION_ID, sessionId)
            .putExtra(AlarmActionReceiver.EXTRA_COMMAND_ID, "notif-stop-$generation")
        val snoozeIntent = Intent(AlarmActionReceiver.ACTION_SNOOZE)
            .setClass(context, AlarmActionReceiver::class.java)
            .putExtra(AlarmActionReceiver.EXTRA_SESSION_ID, sessionId)
            .putExtra(AlarmActionReceiver.EXTRA_COMMAND_ID, "notif-snooze-$generation")
        // Content-тап — тоже вход в экран звонка, не в MainActivity: при запрещённом
        // FSI (heads-up fallback, P14) уведомление — единственный путь над локскрином,
        // тап по нему разрешён как пользовательское действие. sessionId — чтобы
        // activity не подхватила чужую сессию.
        val contentIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, app.radiorise.ui.ringing.AlarmActivity::class.java)
                .putExtra(app.radiorise.ui.ringing.AlarmActivity.EXTRA_SESSION_ID, sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Full-screen intent: на заблокированном экране система запускает AlarmActivity
        // поверх ключа (turnScreenOn). sessionId — чтобы activity не подхватила чужую сессию.
        val fullScreenIntent = PendingIntent.getActivity(
            context, 3,
            Intent(context, app.radiorise.ui.ringing.AlarmActivity::class.java)
                .putExtra(app.radiorise.ui.ringing.AlarmActivity.EXTRA_SESSION_ID, sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_ALARM)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setFullScreenIntent(fullScreenIntent, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .addAction(
                0,
                context.getString(R.string.btn_snooze, snoozeMinutes),
                PendingIntent.getBroadcast(
                    context, 1, snoozeIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .addAction(
                0,
                context.getString(R.string.btn_stop),
                PendingIntent.getBroadcast(
                    context, 2, stopIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
    }
}
