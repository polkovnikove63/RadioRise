package app.radiorise.alarm.playback

import app.radiorise.core.model.AudioSource
import app.radiorise.core.model.DeliveryDecision
import app.radiorise.core.model.DeliveryPolicy
import app.radiorise.core.model.EventKind
import app.radiorise.core.model.EventStatus
import app.radiorise.core.model.SessionParticipant
import app.radiorise.core.model.SessionPhase
import app.radiorise.core.model.TerminalReason
import app.radiorise.core.time.MonotonicClock
import app.radiorise.core.time.WallClock
import app.radiorise.data.de.AlarmDeDatabase
import app.radiorise.data.de.AlarmEventEntity
import app.radiorise.data.de.DeliveryHistoryEntity
import app.radiorise.data.de.RingSessionEntity
import app.radiorise.data.de.SessionParticipantEntity
import androidx.room3.withWriteTransaction
import app.radiorise.data.repository.Mappers.toDomain
import java.util.UUID
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Durable claim (раздел 7.3): CAS valid→CLAIMED в DE-транзакции, создание/присоединение
 * RingSession. Duplicate/stale/disabled/STAGED не играет.
 *
 * Один активный session: первый по фактической доставке; остальные присоединяются
 * без сброса gain или продления deadline.
 */
class ClaimCoordinator(
    private val db: AlarmDeDatabase,
    private val bootMarker: String,
    private val wall: WallClock,
    private val monotonic: MonotonicClock,
    private val alarmRepository: app.radiorise.data.repository.AlarmRepository,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Шов для юнит-тестов (Robolectric в проекте нет): по умолчанию — реальная DE-транзакция. */
    internal var withWriteTransaction: suspend (block: suspend () -> ClaimTxn) -> ClaimTxn =
        { block -> db.withWriteTransaction { block() } }

    internal suspend fun onDelivered(eventId: String, action: String): DeliveryDecision {
        // Атомарный claim (7.3): валидация → CAS → сессия → markDelivered — одна
        // DE-транзакция. Смерть процесса на любом шаге откатывает всё целиком:
        // вечно зависшего CLAIMED без сессии больше не существует.
        val txn = withWriteTransaction {
            val eventDao = db.alarmEventDao()
            val event = eventDao.byId(eventId)
                ?: return@withWriteTransaction ClaimTxn(DeliveryDecision.Stale)

            // STAGED не может звонить (7.2): пометить candidate expired.
            if (event.status == EventStatus.STAGED.name) {
                eventDao.updateStatus(eventId, EventStatus.MISSED.name, "STAGED_DELIVERED")
                return@withWriteTransaction ClaimTxn(DeliveryDecision.NotAllowed)
            }
            if (event.status !in CLAIMABLE) {
                return@withWriteTransaction ClaimTxn(DeliveryDecision.Stale)
            }

            // Проверка ревизии: событие устаревшего поколения не играет (7.3).
            if (event.alarmId != null && event.kind == EventKind.REGULAR.name) {
                val core = db.alarmCoreDao().byId(event.alarmId!!)
                    ?: return@withWriteTransaction ClaimTxn(DeliveryDecision.Stale)
                if (core.revision != event.revision || !core.enabled) {
                    eventDao.updateStatus(eventId, EventStatus.CANCELED.name, "REVISION_MISMATCH")
                    return@withWriteTransaction ClaimTxn(DeliveryDecision.Stale)
                }
            }

            // Snooze-группа без живых участников не играет (7.2: cancel group если участников нет).
            // Defense in depth: OS-cancel мог не дойти; здесь last line — cancel без звонка.
            if (event.kind == EventKind.SNOOZE_GROUP.name) {
                val enabledIds = db.alarmCoreDao().allEnabled().map { it.id }.toSet()
                val alive = db.groupMembershipDao().forGroup(eventId).any { it.alarmId in enabledIds }
                if (!alive) {
                    eventDao.updateStatus(eventId, EventStatus.CANCELED.name, "GROUP_EMPTY")
                    return@withWriteTransaction ClaimTxn(DeliveryDecision.Stale)
                }
            }

            // Ранняя доставка ДО claim: старый OS-PI после zone/TIME_SET (DE wall уже
            // в будущем). Не забираем событие — статус остаётся SCHEDULED; после txn
            // reconcile перерегистрирует PI на актуальный wall.
            val now = wall.nowMillis()
            val delay = now - event.scheduledWallMs
            if (delay < -DeliveryPolicy.EARLY_DELIVERY_TOLERANCE_MS) {
                android.util.Log.w(
                    "ClaimCoordinator",
                    "early fire ignored event=$eventId delayMs=$delay — keep SCHEDULED",
                )
                return@withWriteTransaction ClaimTxn(
                    DeliveryDecision.NotAllowed,
                    needsOsReregister = true,
                )
            }

            // CAS: SCHEDULED/PENDING → CLAIMED.
            val claimed = if (event.status == EventStatus.SCHEDULED.name) {
                eventDao.claim(eventId, event.revision)
            } else {
                eventDao.claimPending(eventId, event.revision)
            }
            if (claimed != 1) {
                return@withWriteTransaction ClaimTxn(DeliveryDecision.Duplicate)
            }

            // Поздняя доставка: валидная ≤15 мин; больше — MISSED (7.3, M37).
            if (delay > DeliveryPolicy.LATE_DELIVERY_WINDOW_MINUTES * 60_000) {
                eventDao.updateStatus(eventId, EventStatus.MISSED.name, "LATE_${delay / 60_000}min")
                return@withWriteTransaction ClaimTxn(
                    DeliveryDecision.Missed,
                    rescheduleAlarmId = event.alarmId,
                    rescheduleRevision = event.revision,
                )
            }

            // Создание/присоединение сессии.
            val sessionDao = db.ringSessionDao()
            val participantDao = db.participantDao()
            var existing = sessionDao.activeSameBoot(bootMarker)
            // Zombie-защита: сессия того же boot'а, чей deadline прошёл (процесс погиб до
            // markTerminal), не должна поглощать новый триггер — терминализируем и стартуем новую.
            if (existing != null && monotonic.elapsedRealtimeMillis() > existing.deadlineElapsedMs) {
                android.util.Log.w(
                    "ClaimCoordinator",
                    "stale active session ${existing.sessionId} past deadline — force-terminal",
                )
                sessionDao.markTerminal(existing.sessionId, SessionPhase.TERMINAL.name, TerminalReason.AUTO_STOPPED.name)
                existing = null
            }
            // Второй одновременный event при уже живой сессии — присоединение без сброса аудио
            // (playback service сам не вызовет startSession заново при Duplicate; здесь только DE).
            val sessionId = existing?.sessionId ?: UUID.randomUUID().toString()
            val startedElapsed = existing?.startedElapsedMs ?: monotonic.elapsedRealtimeMillis()
            val receivedWall = existing?.receivedWallMs ?: now

            // Участники: REGULAR — один alarmId; SNOOZE_GROUP — реальные memberships (не "group").
            val newParticipants: List<SessionParticipantEntity> = if (event.kind == EventKind.SNOOZE_GROUP.name) {
                val members = db.groupMembershipDao().forGroup(eventId)
                if (members.isEmpty()) {
                    eventDao.updateStatus(eventId, EventStatus.CANCELED.name, "GROUP_EMPTY_CLAIM")
                    return@withWriteTransaction ClaimTxn(DeliveryDecision.Stale)
                }
                members.map { m ->
                    SessionParticipantEntity(
                        id = UUID.randomUUID().toString(),
                        sessionId = sessionId,
                        eventId = eventId,
                        alarmId = m.alarmId,
                        revision = m.revision,
                    )
                }
            } else {
                val alarmId = event.alarmId
                if (alarmId == null) {
                    // REGULAR без alarmId — битое событие: терминальный статус вместо
                    // вечного CLAIMED (та же логика защиты, что у CLAIMED-сирот).
                    eventDao.updateStatus(eventId, EventStatus.MISSED.name, "NO_ALARM")
                    return@withWriteTransaction ClaimTxn(DeliveryDecision.Stale)
                }
                listOf(
                    SessionParticipantEntity(
                        id = UUID.randomUUID().toString(),
                        sessionId = sessionId,
                        eventId = eventId,
                        alarmId = alarmId,
                        revision = event.revision,
                    )
                )
            }
            participantDao.upsertAll(newParticipants)

            // Deadline НЕ продлевается при новом участнике (8.5). Ведущий — первый живой core.
            val leadAlarmId = newParticipants.first().alarmId
            val core = db.alarmCoreDao().byId(leadAlarmId)
            val deadline = existing?.deadlineElapsedMs
                ?: (monotonic.elapsedRealtimeMillis() + (core?.autoStopMinutes ?: 45) * 60_000L)

            val participants = participantDao.forSession(sessionId).map { it.toDomain() }
            sessionDao.upsert(
                RingSessionEntity(
                    sessionId = sessionId,
                    phase = if (existing == null) SessionPhase.STARTING.name else existing.phase,
                    participantsJson = json.encodeToString(
                        ListSerializer(SessionParticipant.serializer()), participants,
                    ),
                    receivedWallMs = receivedWall,
                    startedElapsedMs = startedElapsed,
                    bootMarker = bootMarker,
                    deadlineElapsedMs = deadline,
                    checkpointAudibleMs = existing?.checkpointAudibleMs,
                    checkpointGain = existing?.checkpointGain,
                    // Не бампить generation при join — иначе сброс уведомления/команд.
                    activeGeneration = if (existing == null) 1 else existing.activeGeneration,
                    recoveryAttempts = existing?.recoveryAttempts ?: 0,
                    lastHeartbeatWallMs = now,
                    terminalReason = null,
                    audioSource = AudioSource.LOCAL.name,
                    firstAudioObservedAtWallMs = existing?.firstAudioObservedAtWallMs,
                    deliveryDelayMs = delay,
                )
            )
            db.deliveryHistoryDao().insert(
                DeliveryHistoryEntity(
                    eventId = eventId, alarmId = event.alarmId ?: leadAlarmId, status = "CLAIMED",
                    wallMs = now, deliveryDelayMs = delay, note = action,
                )
            )

            // Recurring delivery (7.2): lastDelivered — в той же транзакции, что и claim;
            // OS-регистрация следующего — после коммита (binder-вызовы внутри txn нельзя).
            var rescheduleAlarmId: String? = null
            if (event.kind == EventKind.REGULAR.name && event.alarmId != null) {
                db.alarmCoreDao().markDelivered(
                    event.alarmId!!,
                    event.localEpochDay,
                    event.revision,
                )
                rescheduleAlarmId = event.alarmId
            }

            // Нечитаемая сессия после upsert — не пытаемся звонить вслепую: Stale,
            // а CLAIMED-сироту позже подберёт reconcile (шаг 8, ORPHAN_CLAIM).
            val session = sessionDao.byId(sessionId)
                ?: return@withWriteTransaction ClaimTxn(DeliveryDecision.Stale)
            ClaimTxn(
                DeliveryDecision.Claimed(session.toDomain(participants)),
                rescheduleAlarmId = rescheduleAlarmId,
                rescheduleRevision = event.revision,
            )
        }
        txn.rescheduleAlarmId?.let { alarmRepository.scheduleNextRegular(it, txn.rescheduleRevision ?: 0) }
        // Early-fire / рассинхрон DE↔OS: PI сработал, событие ещё в будущем — вернуть OS-intent.
        if (txn.needsOsReregister) {
            try {
                alarmRepository.reconcile("early_fire")
            } catch (t: Throwable) {
                android.util.Log.e("ClaimCoordinator", "reconcile after early_fire failed", t)
            }
        }
        return txn.decision
    }

    /** Результат claim-транзакции: решение + отложенная (после коммита) регистрация повтора. */
    internal data class ClaimTxn(
        val decision: DeliveryDecision,
        val rescheduleAlarmId: String? = null,
        val rescheduleRevision: Long? = null,
        val needsOsReregister: Boolean = false,
    )

    private val CLAIMABLE = setOf(EventStatus.SCHEDULED.name, EventStatus.PENDING_SCHEDULE.name)
}
