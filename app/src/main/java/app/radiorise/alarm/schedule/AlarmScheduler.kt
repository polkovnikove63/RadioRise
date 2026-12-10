package app.radiorise.alarm.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import app.radiorise.alarm.playback.RadioPrewarmStore
import app.radiorise.alarm.receiver.AlarmReceiver
import app.radiorise.core.model.AlarmEvent
import app.radiorise.core.model.EventKind

/**
 * Регистрация событий в AlarmManager (раздел 7.1).
 * Только setAlarmClock для реальных пользовательских событий; setRepeating запрещён.
 *
 * Durable-инвариант: registering NEVER отменяет старое событие; cancel строго по eventId.
 */
interface AlarmScheduler {
    /** @return успех регистрации (OS приняла). */
    fun schedule(event: AlarmEvent): Boolean

    /** Отмена ТОЧНО по eventId: reconstruct identity + FLAG_NO_CREATE, без cancel «по слоту». */
    fun cancel(eventId: String)

    fun canScheduleExact(): Boolean
}

/**
 * Identity intent события: immutable URI radiorise://alarm/event/<eventId>,
 * explicit component, отдельное действие по kind (раздел 7.2).
 * При повторной регистрации того же eventId — те же identity.
 */
object EventIntents {

    const val ACTION_EVENT = "app.radiorise.ACTION_ALARM_EVENT"
    const val ACTION_TEST = "app.radiorise.ACTION_TEST_EVENT"
    const val ACTION_RECOVERY = "app.radiorise.ACTION_RECOVERY_EVENT"
    const val ACTION_SNOOZE_GROUP = "app.radiorise.ACTION_SNOOZE_GROUP_EVENT"
    /** Тихий prewarm радио за LEAD_MS до wall (не claim, не звонок). */
    const val ACTION_PREWARM = "app.radiorise.ACTION_RADIO_PREWARM"

    fun dataUri(eventId: String): Uri = Uri.parse("radiorise://alarm/event/$eventId")
    fun prewarmUri(eventId: String): Uri = Uri.parse("radiorise://alarm/prewarm/$eventId")

    fun actionFor(kind: EventKind): String = when (kind) {
        EventKind.REGULAR, EventKind.SNOOZE_GROUP -> ACTION_EVENT
        EventKind.TEST -> ACTION_TEST
        EventKind.RECOVERY -> ACTION_RECOVERY
    }

    fun deliveryIntent(context: Context, event: AlarmEvent): Intent =
        Intent(actionFor(event.kind))
            .setClass(context, AlarmReceiver::class.java)
            .setData(dataUri(event.eventId))

    fun prewarmIntent(context: Context, eventId: String): Intent =
        Intent(ACTION_PREWARM)
            .setClass(context, AlarmReceiver::class.java)
            .setData(prewarmUri(eventId))

    fun cancelIntent(context: Context, kind: EventKind, eventId: String): Intent =
        Intent(actionFor(kind))
            .setClass(context, AlarmReceiver::class.java)
            .setData(dataUri(eventId))
}

class AndroidAlarmScheduler(private val context: Context) : AlarmScheduler {

    private val alarmManager get() = context.getSystemService(AlarmManager::class.java)

    override fun canScheduleExact(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            alarmManager?.canScheduleExactAlarms() ?: false
        } else true

    override fun schedule(event: AlarmEvent): Boolean {
        val am = alarmManager ?: return false
        val operation = PendingIntent.getBroadcast(
            context,
            0, // identity задаётся data URI; requestCode константный
            EventIntents.deliveryIntent(context, event),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val showIntent = PendingIntent.getActivity(
            context,
            0,
            context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent().setClass(context, Class.forName("app.radiorise.MainActivity")),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return try {
            // setAlarmClock — только для реальных пользовательских событий (7.1).
            am.setAlarmClock(
                AlarmManager.AlarmClockInfo(event.scheduledWallMs, showIntent),
                operation,
            )
            // REGULAR: тихий prewarm радио за LEAD_MS (setExact, не clock — без иконки).
            if (event.kind == EventKind.REGULAR) {
                schedulePrewarm(event.eventId, event.scheduledWallMs)
            }
            true
        } catch (e: SecurityException) {
            // Раздел 7.3: не обходить запрет; ошибка видима пользователю.
            false
        }
    }

    private fun schedulePrewarm(eventId: String, wallMs: Long) {
        val am = alarmManager ?: return
        val at = wallMs - RadioPrewarmStore.LEAD_MS
        if (at <= System.currentTimeMillis()) return
        val operation = PendingIntent.getBroadcast(
            context,
            1,
            EventIntents.prewarmIntent(context, eventId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
            } else {
                @Suppress("DEPRECATION")
                am.setExact(AlarmManager.RTC_WAKEUP, at, operation)
            }
            android.util.Log.d("AlarmPlayback", "prewarm scheduled event=$eventId at=$at")
        } catch (e: SecurityException) {
            android.util.Log.w("AlarmPlayback", "prewarm schedule denied: ${e.message}")
        }
    }

    override fun cancel(eventId: String) {
        val am = alarmManager ?: return
        // Действие регистрации зависит от kind события; чтобы cancel был надёжным
        // (snooze-группы, test/recovery), пробуем все известные действия с тем же data URI.
        val actions = listOf(
            EventIntents.ACTION_EVENT,
            EventIntents.ACTION_TEST,
            EventIntents.ACTION_RECOVERY,
            EventIntents.ACTION_SNOOZE_GROUP,
        )
        actions.forEach { action ->
            val intent = Intent(action)
                .setClass(context, AlarmReceiver::class.java)
                .setData(EventIntents.dataUri(eventId))
            PendingIntent.getBroadcast(
                context, 0, intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )?.cancel()
        }
        PendingIntent.getBroadcast(
            context,
            1,
            EventIntents.prewarmIntent(context, eventId),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )?.cancel()
        RadioPrewarmStore.clear(eventId, releasePlayer = true)
    }
}
