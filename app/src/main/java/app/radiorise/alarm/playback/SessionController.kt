package app.radiorise.alarm.playback

import app.radiorise.core.model.EventKind
import app.radiorise.core.model.EventStatus
import app.radiorise.core.model.SessionPhase
import app.radiorise.core.model.TerminalReason
import app.radiorise.data.de.AlarmDeDatabase
import app.radiorise.data.repository.Mappers.toDomain
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Session controller (8.5): stop/snooze — terminal durable commit ДО release,
 * немедленная остановка звука, cancel callbacks/watchdogs/recovery.
 * Действия со старым sessionId игнорируются. Не зависит от сети или UI.
 */
class SessionController(
    private val db: AlarmDeDatabase,
    /** Единый актор критических команд: snooze идёт под его мьютексом (гонка с reconcile). */
    private val schedulingActor: app.radiorise.alarm.schedule.SchedulingActor,
    /** Хук немедленного физического останова звука (реализует AlarmCoordinator/сервис);
     *  причина нужна, чтобы terminal-причина в DE не перезаписывалась на STOPPED при snooze. */
    var audioHook: ((sessionId: String, reason: TerminalReason) -> Unit)? = null,
    /** Хук отмены notification/service после terminal. */
    var cleanupHook: ((sessionId: String, reason: TerminalReason) -> Unit)? = null,
) {
    private val mutex = Mutex()
    /** Идемпотентность Stop/Snooze по (sessionId, commandId). */
    private val handledCommands = mutableSetOf<String>()

    /**
     * Stop: terminal durable commit + generation invalidate, затем немедленно остановить звук.
     * Если диск отказал — звук ВСЁ РАВНО прекращается (8.5); ограничение durable-состояния документируется.
     */
    suspend fun stop(sessionId: String, commandId: String): Boolean = mutex.withLock {
        val key = "stop:$sessionId:$commandId"
        if (!handledCommands.add(key)) return true
        val session = db.ringSessionDao().byId(sessionId) ?: return false
        if (session.phase == SessionPhase.TERMINAL.name) return false
        // Terminal state записать ДО release (7.3).
        val committed = try {
            db.ringSessionDao().markTerminal(sessionId, SessionPhase.TERMINAL.name, TerminalReason.STOPPED.name)
            true
        } catch (_: Throwable) {
            false
        }
        // Физический останов независимо от результата записи.
        audioHook?.invoke(sessionId, TerminalReason.STOPPED)
        cleanupHook?.invoke(sessionId, TerminalReason.STOPPED)
        // После терминального события гарантируем OS-регистрацию ближайших алармов (B-08).
        try {
            schedulingActor.reconcile("session_stop")
        } catch (t: Throwable) {
            android.util.Log.e("SessionController", "reconcile after session_stop failed", t)
        }
        committed
    }

    /**
     * Snooze (7.2): сначала register+commit группы через SchedulingActor (под его
     * мьютексом — reconcile не удалит STAGED candidate), потом stop.
     * Register/commit fail → cancel candidate, звонок продолжается, UI получает ошибку (M40).
     * @return wall-epoch следующего сигнала; null — отказ (звонок продолжается).
     */
    suspend fun snooze(sessionId: String, commandId: String): Long? = mutex.withLock {
        val key = "snooze:$sessionId:$commandId"
        if (!handledCommands.add(key)) {
            // Повтор той же команды: вернуть уже запланированный snooze, если есть.
            return db.alarmEventDao().byStatus(EventStatus.SCHEDULED.name)
                .filter { it.kind == EventKind.SNOOZE_GROUP.name }
                .minByOrNull { it.scheduledWallMs }
                ?.scheduledWallMs
        }
        val session = db.ringSessionDao().byId(sessionId) ?: return null
        if (session.phase == SessionPhase.TERMINAL.name) return null
        val participants = db.participantDao().forSession(sessionId)
        if (participants.isEmpty()) return null

        // Единый интервал ведущего будильника (04.5/07.2).
        val leadingCore = participants.firstNotNullOfOrNull { db.alarmCoreDao().byId(it.alarmId) }
        val interval = leadingCore?.snoozeMinutes ?: 5

        // Stage + register + commit группы — под мьютексом актора.
        val nextWallMs = schedulingActor.stageSnoozeGroup(
            sessionId = sessionId,
            intervalMinutes = interval,
            participants = participants.map { it.toDomain() },
        )
        if (nextWallMs == null) {
            // Команда не применена — разрешить повтор с тем же commandId.
            handledCommands.remove(key)
            return null
        }

        // terminal SNOOZED после durable commit группы, затем stop звука.
        try {
            db.ringSessionDao().markTerminal(sessionId, SessionPhase.TERMINAL.name, TerminalReason.SNOOZED.name)
        } catch (t: Throwable) {
            android.util.Log.e("SessionController", "snooze markTerminal failed", t)
        }
        audioHook?.invoke(sessionId, TerminalReason.SNOOZED)
        cleanupHook?.invoke(sessionId, TerminalReason.SNOOZED)
        // B-08: после snooze тоже сверяем DE↔OS (другие enabled-алармы).
        try {
            schedulingActor.reconcile("session_snooze")
        } catch (t: Throwable) {
            android.util.Log.e("SessionController", "reconcile after session_snooze failed", t)
        }
        nextWallMs
    }

    /**
     * TIME_SET: wall epoch snooze пересчитывается; elapsed deadline не трогается (7.1).
     * Делегируем SchedulingActor (мьютекс + schedule→upsert), иначе гонка с reconcile/
     * cancelActiveSnooze и рассинхрон DE↔OS.
     */
    suspend fun recomputeSnoozeAfterTimeChange() {
        schedulingActor.recomputeSnoozeAfterTimeChange()
    }

    /** Инвалидация membership удалённого/отключённого будильника. */
    suspend fun invalidateMembership(alarmId: String) {
        db.groupMembershipDao().deleteForAlarm(alarmId)
    }
}
