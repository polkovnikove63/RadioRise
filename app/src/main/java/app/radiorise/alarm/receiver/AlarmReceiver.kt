package app.radiorise.alarm.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.radiorise.alarm.playback.AlarmPlaybackService
import app.radiorise.di.AppGraph
import kotlinx.coroutines.launch

/**
 * Доставка события (раздел 7.3): быстро проверяет explicit action/id и передаёт сервису.
 * Receiver НЕ делает сеть и долгую DB — durable claim выполняет сервис в DE-транзакции.
 * STAGED/CANCELED/MISSED не играет. Extras НЕ источник истины.
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val eventId = intent.data?.lastPathSegment ?: return
        // Ongoing: явный action, известный eventId — всё остальное игнорируется.
        val action = intent.action ?: return
        if (!action.startsWith(ACTION_PREFIX)) return

        val appContext = context.applicationContext
        if (action == app.radiorise.alarm.schedule.EventIntents.ACTION_PREWARM) {
            android.util.Log.d("AlarmPlayback", "receiver prewarm eventId=$eventId → FGS")
            AlarmPlaybackService.startPrewarm(appContext, eventId)
            return
        }

        // Claim выполняется ВНУТРИ FGS после startForeground — иначе CAS до старта
        // сервиса оставляет «доставленное» событие без звука при kill/отказе FGS.
        android.util.Log.d("AlarmPlayback", "receiver eventId=$eventId → FGS")
        AlarmPlaybackService.startFromEvent(appContext, eventId, action)
    }

    companion object {
        const val ACTION_PREFIX = "app.radiorise.ACTION_"
    }
}

/** Небольшая обёртка: goAsync + корутина со строгим finish в finally (7.3). */
internal object CoroutineGoAsync {
    fun launch(pendingResult: BroadcastReceiver.PendingResult, block: suspend () -> Unit) {
        // Доставка не должна убивать процесс: до unlock CE недоступен, ошибка транзакции
        // или отменённый PendingIntent — штатные ситуации (7.5); fallback — reconcile.
        val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> Unit }
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Default + handler,
        ).launch {
            try {
                block()
            } catch (t: Throwable) {
                // Исключение уже не крэшит процесс; pendingResult обязан быть закрыт.
            } finally {
                pendingResult.finish()
            }
        }
    }
}

/**
 * Системные события (7.5): ТОЛЬКО reconcile будущих событий. Никогда не запускает
 * mediaPlayback FGS напрямую из BOOT_COMPLETED.
 */
class SystemEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val known = setOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_USER_UNLOCKED,
            // Возврат SCHEDULE_EXACT_ALARM после отзыва: setAlarmClock-будильники
            // удалены системой, reconcile перерегистрирует их (7.5).
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
        )
        if (action !in known) return
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineGoAsync.launch(pending) {
            val graph = AppGraph.get(appContext)
            // TIME_SET: snooze deadline пересчитывается по wall epoch (7.1).
            if (action == Intent.ACTION_TIME_CHANGED) {
                graph.sessionController.recomputeSnoozeAfterTimeChange()
            }
            // TIMEZONE_CHANGED: будущие REGULAR-события пересчитываются в новую зону —
            // иначе звонят по wall-моменту старой зоны (07:00 MSK → 04:00 в Лондоне).
            if (action == Intent.ACTION_TIMEZONE_CHANGED) {
                graph.schedulingActor.recomputeWallAfterZoneChange()
            }
            graph.alarmRepository.reconcile("system:$action")
        }
    }
}

/**
 * Stop/Snooze из уведомления: explicit action по sessionId/commandId.
 * Действия со старым sessionId игнорируются (раздел 8.5).
 */
class AlarmActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        val commandId = intent.getStringExtra(EXTRA_COMMAND_ID) ?: return
        val action = intent.action ?: return
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineGoAsync.launch(pending) {
            val controller = AppGraph.get(appContext).sessionController
            when (action) {
                ACTION_STOP -> controller.stop(sessionId, commandId)
                ACTION_SNOOZE -> controller.snooze(sessionId, commandId)
            }
        }
    }

    companion object {
        const val ACTION_STOP = "app.radiorise.ACTION_STOP"
        const val ACTION_SNOOZE = "app.radiorise.ACTION_SNOOZE"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_COMMAND_ID = "command_id"
    }
}
