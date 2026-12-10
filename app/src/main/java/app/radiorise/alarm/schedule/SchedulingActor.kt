package app.radiorise.alarm.schedule

import app.radiorise.core.model.AlarmCore
import app.radiorise.core.model.AlarmDetail
import app.radiorise.core.model.AlarmEvent
import app.radiorise.core.model.EventKind
import app.radiorise.core.model.EventStatus
import app.radiorise.core.model.SessionPhase
import app.radiorise.core.time.MonotonicClock
import app.radiorise.core.time.NextOccurrence
import app.radiorise.core.time.WallClock
import app.radiorise.core.time.ZoneProvider
import app.radiorise.data.de.AlarmCoreDao
import app.radiorise.data.de.AlarmEventDao
import app.radiorise.data.de.GroupMembershipDao
import app.radiorise.data.de.GroupMembershipEntity
import app.radiorise.data.de.RingSessionDao
import app.radiorise.data.de.ParticipantDao
import app.radiorise.data.de.SessionParticipantEntity
import app.radiorise.data.de.SchedulingDao
import app.radiorise.data.de.AlarmEventEntity
import app.radiorise.data.de.AlarmCoreEntity
import app.radiorise.data.repository.Mappers.toDomain
import app.radiorise.data.repository.Mappers.toEntity
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Единственный process actor для критических команд (раздел 7.2).
 *
 * Порядок save/update: STAGED candidate (новая revision) → CE details → OS registration →
 * транзакционная активация + инвалидация старого → cancel старых intent.
 * Старая revision остаётся current, пока регистрация не удалась.
 */
class SchedulingActor(
    private val coreDao: AlarmCoreDao,
    private val eventDao: AlarmEventDao,
    private val schedulingDao: SchedulingDao,
    private val sessionDao: RingSessionDao,
    private val participantDao: ParticipantDao,
    private val membershipDao: GroupMembershipDao,
    private val scheduler: AlarmScheduler,
    private val wallClock: WallClock,
    private val monotonic: MonotonicClock,
    private val zoneProvider: ZoneProvider,
    private val bootMarkerProvider: () -> String,
    /** Отмена намерений старых событий (OS-side). */
    private val cancelOsEvent: (eventId: String) -> Unit = scheduler::cancel,
) {
    private val mutex = Mutex()

    sealed interface SaveResult {
        data class Success(val alarm: AlarmCore, val eventId: String) : SaveResult
        data class RegistrationFailed(val keptOldRevision: Boolean) : SaveResult
        data object ExactAlarmsUnavailable : SaveResult
    }

    /**
     * Сохранение/обновление будильника: STAGED → register → activate → invalidate old.
     * @param leadTimeCheck true, если до запуска >= MIN_LEAD_TIME_SECONDS (иначе UI не вызывает).
     */
    suspend fun saveAlarm(
        candidate: AlarmCore,
        detail: AlarmDetail?,
        previous: AlarmCore?,
    ): SaveResult = mutex.withLock {
        if (!scheduler.canScheduleExact() && candidate.enabled) {
            return SaveResult.ExactAlarmsUnavailable
        }
        val now = wallClock.nowMillis()
        // One-shot без явной даты (новый будильник / сняты все дни повтора): «ближайшее
        // время после текущего» — базой берём сегодня; прошедшее время переносит на завтра.
        val effectiveCandidate =
            if (candidate.repeatMask == 0 && candidate.oneShotEpochDay == null) {
                candidate.copy(
                    oneShotEpochDay = java.time.Instant.ofEpochMilli(now)
                        .atZone(zoneProvider.zone()).toLocalDate().toEpochDay(),
                )
            } else candidate
        val next = if (candidate.enabled) {
            nextOccurrenceOf(effectiveCandidate, now)
        } else null

        val newRevision = (previous?.revision ?: 0) + 1
        val updatedCandidate = effectiveCandidate.copy(revision = newRevision)
        val eventId = UUID.randomUUID().toString()

        // CE details готовятся ДО активации DE (7.2) — вызывающий делает это заранее через prepareDetail.
        if (candidate.enabled && next == null) {
            return SaveResult.RegistrationFailed(keptOldRevision = false)
        }
        if (!candidate.enabled) {
            // Выключенный будильник не требует OS-регистрации.
            schedulingDao.upsertCore(updatedCandidate.toEntity())
            cancelOldEventsOf(alarmId = candidate.id, keepEventId = null)
            // Отключение инвалидирует regular и snooze до системной отмены (7.2).
            invalidateSnoozeGroupsFor(candidate.id)
            return SaveResult.Success(updatedCandidate, eventId)
        }

        val scheduled = buildEvent(
            eventId = eventId, kind = EventKind.REGULAR, alarmId = candidate.id,
            revision = newRevision, wallMs = next!!.toInstant().toEpochMilli(),
            epochDay = NextOccurrence.epochDayOf(next),
        )
        val staged = scheduled.copy(status = EventStatus.STAGED)

        return try {
            // 1) STAGED в той же транзакции, что и новая revision core. STAGED не звонит.
            schedulingDao.stageAndActivate(
                staged = staged.toEntity(),
                core = updatedCandidate.toEntity(),
                invalidateOld = null,
            )
            // 2) OS-регистрация. Если бросает — старая current остаётся (поймано ниже).
            val registered = scheduler.schedule(scheduled)
            if (!registered) {
                eventDao.updateStatus(eventId, EventStatus.ERROR.name, "REGISTER_DENIED")
                // Новая revision НЕ активирована — откат к прежней.
                previous?.let { schedulingDao.upsertCore(it.toEntity()) }
                return SaveResult.RegistrationFailed(keptOldRevision = true)
            }
            // 3) commit: активация завершена — SCHEDULED, инвалидируем СТАРЫЕ события.
            // keepEventId обязателен: activeRegularForAlarm включает и новый SCHEDULED —
            // без фильтра save сам отменял только что зарегистрированный аларм.
            eventDao.updateStatus(eventId, EventStatus.SCHEDULED.name)
            cancelOldEventsOf(alarmId = candidate.id, keepEventId = eventId)
            SaveResult.Success(updatedCandidate, eventId)
        } catch (t: Throwable) {
            // Отмена корутины — не «регистрация не удалась»: не маскировать под
            // RegistrationFailed (иначе откат core теряет правку пользователя молча).
            if (t is kotlinx.coroutines.CancellationException) throw t
            // Crash between DB and OS: STAGED не может звонить (приёмник отклоняет STAGED).
            android.util.Log.e("SchedulingActor", "saveAlarm failed for alarm ${candidate.id}", t)
            previous?.let { schedulingDao.upsertCore(it.toEntity()) }
            SaveResult.RegistrationFailed(keptOldRevision = true)
        }
    }

    /** Включение/выключение только активности (без пересбора деталей). */
    suspend fun toggle(alarmId: String, enabled: Boolean): SaveResult {
        val previous = coreDao.byId(alarmId)?.toDomain() ?: return SaveResult.RegistrationFailed(false)
        return saveAlarm(
            candidate = previous.copy(enabled = enabled),
            detail = null,
            previous = previous,
        )
    }

    /**
     * Удаление: сначала атомарная инвалидация в DE, затем cancel intent, потом cleanup CE.
     * DE-запись не исчезает до инвалидации — действующее событие нельзя скрыть (7.2).
     */
    suspend fun deleteAlarm(alarmId: String) = mutex.withLock {
        val core = coreDao.byId(alarmId) ?: return@withLock
        val events = eventDao.activeRegularForAlarm(alarmId)
        // 1) invalidate: статус CANCELED в DE.
        events.forEach {
            eventDao.updateStatus(it.eventId, EventStatus.CANCELED.name)
        }
        // Snooze-членство инвалидируется тоже; группа без участников отменяется (7.2).
        invalidateSnoozeGroupsFor(alarmId)
        // 2) cancel OS.
        events.forEach { cancelOsEvent(it.eventId) }
        // 3) cleanup DE.
        coreDao.delete(alarmId)
        events.forEach { eventDao.delete(it.eventId) }
    }

    /**
     * Snooze группы (7.2): stage group + один eventId, commit группы и terminal SNOOZED
     * в одной DE-транзакции, ПОТОМ stop звука (выполняет вызывающий после успеха).
     * @return wall-epoch следующего сигнала или null при отказе регистрации.
     */
    suspend fun stageSnoozeGroup(
        sessionId: String,
        intervalMinutes: Int,
        participants: List<app.radiorise.core.model.SessionParticipant>,
    ): Long? = mutex.withLock {
        if (participants.isEmpty()) return null
        val deadline = monotonic.elapsedRealtimeMillis() + intervalMinutes * 60_000L
        val wallDeadline = wallClock.nowMillis() + intervalMinutes * 60_000L
        val eventId = UUID.randomUUID().toString()
        val group = buildEvent(
            eventId = eventId, kind = EventKind.SNOOZE_GROUP, alarmId = null,
            revision = participants.first().revision, wallMs = wallDeadline,
            epochDay = NextOccurrence.epochDayOf(
                ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(wallDeadline), zoneProvider.zone())
            ),
        ).copy(scheduledElapsedMs = deadline, bootMarker = bootMarkerProvider())

        return try {
            // stage group + register + commit + memberships атомарно в DE.
            schedulingDao.upsertEvent(group.copy(status = EventStatus.STAGED).toEntity())
            val registered = scheduler.schedule(group)
            if (!registered) {
                eventDao.delete(eventId)
                return null
            }
            schedulingDao.upsertEvent(group.copy(status = EventStatus.SCHEDULED).toEntity())
            membershipDao.upsertAll(
                participants.map {
                    GroupMembershipEntity(
                        id = UUID.randomUUID().toString(),
                        groupEventId = eventId,
                        alarmId = it.alarmId,
                        revision = it.revision,
                    )
                }
            )
            wallDeadline
        } catch (t: Throwable) {
            // Отмена — не отказ snooze: пробросить, чтобы не cancel'ить живой candidate.
            if (t is kotlinx.coroutines.CancellationException) throw t
            // Register/commit fail: cancel candidate, звонок продолжается (M40).
            cancelOsEvent(eventId)
            eventDao.delete(eventId)
            null
        }
    }

    /**
     * Ручная отмена активного snooze пользователем (баннер «Отложено» на списке).
     * Активный = SCHEDULED/PENDING_SCHEDULE; CLAIMED (идёт звонок) и terminal не трогаем.
     * AlarmCore и REGULAR-события не затрагиваются — план будильника продолжает жить.
     * @return true, если активный snooze найден и отменён.
     */
    suspend fun cancelActiveSnooze(): Boolean = mutex.withLock {
        val group = (eventDao.byStatus(EventStatus.SCHEDULED.name) +
                eventDao.byStatus(EventStatus.PENDING_SCHEDULE.name))
            .filter { it.kind == EventKind.SNOOZE_GROUP.name }
            .minByOrNull { it.scheduledWallMs }
            ?: return@withLock false
        cancelOsEvent(group.eventId)
        eventDao.updateStatus(group.eventId, EventStatus.CANCELED.name, "USER_CANCEL")
        membershipDao.deleteGroup(group.eventId)
        android.util.Log.i("SchedulingActor", "Snooze cancelled by user: group ${group.eventId}")
        true
    }

    /**
     * TIMEZONE_CHANGED (7.1): wall-моменты будущих REGULAR-событий вычислены в СТАРОЙ
     * зоне — без пересчёта будильник звонит по прежнему локальному времени (07:00 MSK
     * остаётся 04:00Z и звенит в 04:00 по новой зоне). Пересчитываем только БУДУЩИЕ
     * события (просроченные подберёт claim/reconcile шаг 5); snooze не трогаем — его
     * wall-epoch зона-инвариантна. Same eventId + identity: перерегистрация setAlarmClock
     * идемпотентна, «одно срабатывание на дату/ревизию» сохраняется.
     *
     * Порядок: сначала OS schedule(newWall), потом upsert в DE. Иначе при отказе
     * регистрации DE уже сдвинут, а PI живёт на старом wall → ранний/потерянный fire.
     */
    suspend fun recomputeWallAfterZoneChange() = mutex.withLock {
        val now = wallClock.nowMillis()
        eventDao.byStatus(EventStatus.SCHEDULED.name)
            .filter {
                it.kind == EventKind.REGULAR.name &&
                        it.alarmId != null &&
                        it.scheduledWallMs > now
            }
            .forEach { event ->
                val core = coreDao.byId(event.alarmId!!)?.toDomain() ?: return@forEach
                if (!core.enabled) return@forEach
                val next = nextOccurrenceOf(core, now) ?: return@forEach
                val newWall = next.toInstant().toEpochMilli()
                if (newWall == event.scheduledWallMs) return@forEach
                val updated = event.copy(
                    scheduledWallMs = newWall,
                    localEpochDay = NextOccurrence.epochDayOf(next),
                )
                if (!scheduler.schedule(updated.toDomain())) {
                    eventDao.updateStatus(event.eventId, EventStatus.ERROR.name, "ZONE_SHIFT_REGISTER")
                    return@forEach
                }
                eventDao.upsert(updated)
            }
    }

    /**
     * TIME_SET: пересчитать wall у будущих snooze-групп по оставшемуся elapsed.
     * Под мьютексом актора — иначе гонка с reconcile/cancelActiveSnooze.
     * OS schedule → потом upsert (как у zone-shift).
     */
    suspend fun recomputeSnoozeAfterTimeChange() = mutex.withLock {
        val now = wallClock.nowMillis()
        val nowElapsed = monotonic.elapsedRealtimeMillis()
        eventDao.byStatus(EventStatus.SCHEDULED.name)
            .filter { it.kind == EventKind.SNOOZE_GROUP.name && it.scheduledElapsedMs != null }
            .forEach { e ->
                val remaining = e.scheduledElapsedMs!! - nowElapsed
                if (remaining <= 0) return@forEach
                val updated = e.copy(scheduledWallMs = now + remaining)
                if (!scheduler.schedule(updated.toDomain())) {
                    android.util.Log.e(
                        "SchedulingActor",
                        "snooze re-register after TIME_SET failed for ${e.eventId}",
                    )
                    return@forEach
                }
                eventDao.upsert(updated)
            }
    }

    /** Повтор после доставки REGULAR: next PENDING_SCHEDULE (7.2 Recurring delivery). */
    suspend fun scheduleNextRegular(alarmId: String, deliveredRevision: Long) = mutex.withLock {
        val core = coreDao.byId(alarmId)?.toDomain() ?: return@withLock
        if (!core.enabled || !core.isRepeat) return@withLock
        val now = wallClock.nowMillis()
        // Идемпотентность: один будущий REGULAR на текущую ревизию — без дублей UUID.
        val already = eventDao.activeRegularForAlarm(alarmId).any {
            it.revision == core.revision && it.scheduledWallMs > now
        }
        if (already) return@withLock
        val next = nextOccurrenceOf(core, now) ?: return@withLock
        val eventId = UUID.randomUUID().toString()
        val pending = buildEvent(
            eventId = eventId, kind = EventKind.REGULAR, alarmId = alarmId,
            revision = core.revision, wallMs = next.toInstant().toEpochMilli(),
            epochDay = NextOccurrence.epochDayOf(next),
        ).copy(status = EventStatus.PENDING_SCHEDULE)
        eventDao.upsert(pending.toEntity())
        // PENDING_SCHEDULE регистрируется в OS немедленно (пока не доставлен).
        // Регистрация не удалась → ERROR, иначе событие помечалось SCHEDULED без OS-аларма
        // и тихо терялось (reconcile SCHEDULED-события не перерегистрирует).
        if (scheduler.schedule(pending)) {
            eventDao.updateStatus(eventId, EventStatus.SCHEDULED.name)
        } else {
            eventDao.updateStatus(eventId, EventStatus.ERROR.name, "NEXT_REGISTER")
        }
    }

    /** Восстановление next PENDING/ERROR (reconcile): те же eventId или новые при смене времени. */
    suspend fun reconcile(reason: String): Int = mutex.withLock {
        var fixed = 0
        val enabled = coreDao.allEnabled()
        val activeEvents = eventDao.byStatus(EventStatus.SCHEDULED.name) +
                eventDao.byStatus(EventStatus.PENDING_SCHEDULE.name)

        // 1) Orphan STAGED/CANCELED — отменить.
        eventDao.byStatus(EventStatus.STAGED.name).forEach { eventDao.delete(it.eventId) }
        eventDao.byStatus(EventStatus.CANCELED.name).forEach { eventDao.delete(it.eventId) }

        // 2) События без будильника/выключенного будильника — отменить.
        val enabledIds = enabled.map { it.id }.toSet()
        activeEvents.filter { it.kind == EventKind.REGULAR.name && it.alarmId !in enabledIds }
            .forEach { eventDao.updateStatus(it.eventId, EventStatus.CANCELED.name); cancelOsEvent(it.eventId); fixed++ }

        // Snooze-группы без живых участников отменяются (7.2: cancel group если участников нет).
        eventDao.byStatus(EventStatus.SCHEDULED.name)
            .filter { it.kind == EventKind.SNOOZE_GROUP.name }
            .forEach { group ->
                val alive = membershipDao.forGroup(group.eventId).any { it.alarmId in enabledIds }
                if (!alive) {
                    eventDao.updateStatus(group.eventId, EventStatus.CANCELED.name)
                    cancelOsEvent(group.eventId)
                    eventDao.delete(group.eventId)
                    fixed++
                }
            }

        // 3) Каждому включённому будильнику — событие ТЕКУЩЕЙ revision на будущее.
        // Crash-window saveAlarm: core уже на newRevision, OS ещё держит старое событие
        // с oldRevision → claim отвергает REVISION_MISMATCH, звонок молчит. Здесь
        // отменяем чужие revision и создаём актуальное событие (one-shot и repeat).
        enabled.map { it.toDomain() }.forEach { core ->
            val now = wallClock.nowMillis()
            val active = eventDao.activeRegularForAlarm(core.id)
                .filter { it.kind == EventKind.REGULAR.name }
            active.filter { it.revision != core.revision }.forEach { stale ->
                eventDao.updateStatus(stale.eventId, EventStatus.CANCELED.name, "STALE_REVISION")
                cancelOsEvent(stale.eventId)
                eventDao.delete(stale.eventId)
                fixed++
            }
            val existing = active
                .filter { it.revision == core.revision }
                .maxByOrNull { it.scheduledWallMs }
            when {
                // Нет события текущей revision — создать следующее (repeat и one-shot).
                existing == null -> {
                    val next = nextOccurrenceOf(core, now) ?: return@forEach
                    val eventId = UUID.randomUUID().toString()
                    val event = buildEvent(
                        eventId = eventId, kind = EventKind.REGULAR, alarmId = core.id,
                        revision = core.revision, wallMs = next.toInstant().toEpochMilli(),
                        epochDay = NextOccurrence.epochDayOf(next),
                    )
                    eventDao.upsert(event.toEntity())
                    if (scheduler.schedule(event)) {
                        eventDao.updateStatus(eventId, EventStatus.SCHEDULED.name)
                        fixed++
                    } else {
                        eventDao.updateStatus(eventId, EventStatus.ERROR.name, "RECONCILE_REGISTER")
                    }
                }
                // Просроченный повтор: следующее вхождение. One-shot overdue не трогаем —
                // шаг 5 перерегистрирует тот же wall для catch-up ≤15 мин (claim → MISSED).
                existing.scheduledWallMs <= now && core.isRepeat -> {
                    val next = nextOccurrenceOf(core, now) ?: return@forEach
                    val eventId = existing.eventId
                    val event = buildEvent(
                        eventId = eventId, kind = EventKind.REGULAR, alarmId = core.id,
                        revision = core.revision, wallMs = next.toInstant().toEpochMilli(),
                        epochDay = NextOccurrence.epochDayOf(next),
                    )
                    eventDao.upsert(event.toEntity())
                    if (scheduler.schedule(event)) {
                        eventDao.updateStatus(eventId, EventStatus.SCHEDULED.name)
                        fixed++
                    } else {
                        eventDao.updateStatus(eventId, EventStatus.ERROR.name, "RECONCILE_REGISTER")
                    }
                }
                existing.status == EventStatus.PENDING_SCHEDULE.name -> {
                    // PENDING → SCHEDULED: перерегистрация того же eventId, та же identity.
                    val event = existing.toDomain()
                    if (scheduler.schedule(event)) {
                        eventDao.updateStatus(existing.eventId, EventStatus.SCHEDULED.name)
                        fixed++
                    } else {
                        eventDao.updateStatus(existing.eventId, EventStatus.ERROR.name, "RECONCILE_PENDING")
                    }
                }
            }
        }

        // 4) DE↔OS: любое будущее активное REGULAR-событие включённого будильника обязано
        // иметь живой OS-intent. Отмены/пересохранения/сбои могли отменить PI (B-08) —
        // без этого DE считает событие SCHEDULED, а звонок молча не прозвонит.
        // schedule() идемпотентен (setExact перезаписывает), one-shot'ы включены.
        // Перечитываем статусы: activeEvents — снимок ДО шага 3, там ещё «SCHEDULED»
        // у только что отменённых STALE_REVISION — иначе OS снова получит старую revision.
        val coreById = enabled.associateBy { it.id }
        eventDao.byStatus(EventStatus.SCHEDULED.name)
            .filter {
                it.kind == EventKind.REGULAR.name &&
                        it.alarmId in enabledIds &&
                        it.scheduledWallMs > wallClock.nowMillis() &&
                        coreById[it.alarmId]?.revision == it.revision
            }
            .forEach { event ->
                if (!scheduler.schedule(event.toDomain())) {
                    eventDao.updateStatus(event.eventId, EventStatus.ERROR.name, "RECONCILE_REREGISTER")
                    fixed++
                }
            }

        // 5) One-shot с просроченным (ещё не доставленным) событием: окно могло уйти
        // на время простоя (перезагрузка/обновление APK — PI отменён системой). Повторы
        // восстанавливает шаг 3, one-shot иначе теряется навсегда. Перерегистрируем:
        // решение играть/пропустить принимает claim при доставке (MISSED не играет, 7.3).
        // На boot: claim решит MISSED при >15 мин; не помечаем здесь, чтобы catch-up ≤15 мин жил.
        eventDao.byStatus(EventStatus.SCHEDULED.name)
            .filter {
                it.kind == EventKind.REGULAR.name &&
                        it.alarmId in enabledIds &&
                        it.scheduledWallMs <= wallClock.nowMillis()
            }
            .forEach { event ->
                if (!scheduler.schedule(event.toDomain())) {
                    eventDao.updateStatus(event.eventId, EventStatus.ERROR.name, "RECONCILE_DUE_ONESHOT")
                    fixed++
                }
            }

        // 6) Будущие snooze-группы после reboot/TIME_SET: OS-intent мог пропасть.
        eventDao.byStatus(EventStatus.SCHEDULED.name)
            .filter {
                it.kind == EventKind.SNOOZE_GROUP.name &&
                        it.scheduledWallMs > wallClock.nowMillis()
            }
            .forEach { event ->
                if (!scheduler.schedule(event.toDomain())) {
                    eventDao.updateStatus(event.eventId, EventStatus.ERROR.name, "RECONCILE_SNOOZE")
                    fixed++
                }
            }

        // 7) ERROR/PENDING_SCHEDULE у enabled REGULAR — попытка восстановить OS-регистрацию.
        (eventDao.byStatus(EventStatus.ERROR.name) + eventDao.byStatus(EventStatus.PENDING_SCHEDULE.name))
            .filter {
                it.kind == EventKind.REGULAR.name &&
                        it.alarmId in enabledIds &&
                        it.scheduledWallMs > wallClock.nowMillis()
            }
            .forEach { event ->
                if (scheduler.schedule(event.toDomain())) {
                    eventDao.updateStatus(event.eventId, EventStatus.SCHEDULED.name)
                    fixed++
                }
            }

        // 8) CLAIMED-сироты: событие заклеймлено, но живой сессии нет (частичная запись
        // из прежних версий, ручная правка БД) и время уже прошло — иначе вечное
        // зависание, которое не играет и не перерегистрируется. Следующий повтор
        // пересоберёт шаг 3 (CLAIMED не входит в activeRegularForAlarm).
        eventDao.byStatus(EventStatus.CLAIMED.name)
            .filter { it.scheduledWallMs <= wallClock.nowMillis() }
            .forEach { event ->
                val session = participantDao.firstForEvent(event.eventId)
                    ?.let { sessionDao.byId(it.sessionId) }
                val live = session != null && session.phase in listOf(
                    SessionPhase.STARTING.name, SessionPhase.RINGING.name, SessionPhase.PAUSED.name,
                )
                if (!live) {
                    eventDao.updateStatus(event.eventId, EventStatus.MISSED.name, "ORPHAN_CLAIM")
                    fixed++
                }
            }
        fixed
    }

    /**
     * Отмена активных REGULAR по alarmId.
     * @param keepEventId только что активированный event — его нельзя отменять (self-cancel).
     */
    private suspend fun cancelOldEventsOf(alarmId: String, keepEventId: String?) {
        eventDao.activeRegularForAlarm(alarmId)
            .filter { keepEventId == null || it.eventId != keepEventId }
            .forEach { old ->
                eventDao.updateStatus(old.eventId, EventStatus.CANCELED.name)
                cancelOsEvent(old.eventId)
                eventDao.delete(old.eventId)
            }
    }

    /**
     * Disable/delete (7.2 Snooze all): инвалидировать membership будильника;
     * snooze-группа, у которой не осталось участников, отменяется целиком —
     * статус CANCELED в DE, затем cancel OS-intent, затем cleanup.
     */
    private suspend fun invalidateSnoozeGroupsFor(alarmId: String) {
        val groupEventIds = membershipDao.forAlarm(alarmId).map { it.groupEventId }.distinct()
        membershipDao.deleteForAlarm(alarmId)
        groupEventIds.forEach { groupEventId ->
            val group = eventDao.byId(groupEventId) ?: return@forEach
            if (group.status !in listOf(EventStatus.SCHEDULED.name, EventStatus.PENDING_SCHEDULE.name)) {
                return@forEach
            }
            if (membershipDao.forGroup(groupEventId).isNotEmpty()) return@forEach
            eventDao.updateStatus(groupEventId, EventStatus.CANCELED.name)
            cancelOsEvent(groupEventId)
            eventDao.delete(groupEventId)
        }
    }

    private fun nextOccurrenceOf(core: AlarmCore, nowMs: Long): ZonedDateTime? {
        val zone = zoneProvider.zone()
        val now = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nowMs), zone)
        val oneShotDate = core.oneShotEpochDay?.let { java.time.LocalDate.ofEpochDay(it) }
        return NextOccurrence.next(now, core.hour, core.minute, core.repeatMask, oneShotDate)
    }

    private fun buildEvent(
        eventId: String, kind: EventKind, alarmId: String?, revision: Long,
        wallMs: Long, epochDay: Long,
    ) = AlarmEvent(
        eventId = eventId, kind = kind, alarmId = alarmId, revision = revision,
        scheduledWallMs = wallMs, scheduledElapsedMs = null,
        bootMarker = bootMarkerProvider(), localEpochDay = epochDay,
        status = EventStatus.SCHEDULED, errorCode = null,
    )
}
