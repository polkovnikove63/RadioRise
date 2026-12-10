package app.radiorise.alarm.schedule

import app.radiorise.core.model.AlarmCore
import app.radiorise.core.model.EventStatus
import app.radiorise.core.model.RampCurve
import app.radiorise.core.time.MonotonicClock
import app.radiorise.core.time.WallClock
import app.radiorise.core.time.ZoneProvider
import app.radiorise.data.de.AlarmCoreDao
import app.radiorise.data.de.AlarmCoreEntity
import app.radiorise.data.de.AlarmEventDao
import app.radiorise.data.de.AlarmEventEntity
import app.radiorise.data.de.GroupMembershipDao
import app.radiorise.data.de.GroupMembershipEntity
import app.radiorise.data.de.ParticipantDao
import app.radiorise.data.de.RingSessionDao
import app.radiorise.data.de.RingSessionEntity
import app.radiorise.data.de.SchedulingDao
import app.radiorise.data.de.SessionParticipantEntity
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Регрессия one-shot без явной даты (P1): раньше NextOccurrence.next возвращал null →
 * RegistrationFailed; теперь saveAlarm сам проставляет «сегодня» (прошедшее время → завтра).
 */
class SchedulingActorOneShotTest {

    private val zone = ZoneId.of("UTC")
    // 2026-12-06 10:00 UTC
    private val nowMs = ZonedDateTime.of(2026, 12, 6, 10, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun actor(
        scheduler: FakeAlarmScheduler = FakeAlarmScheduler(),
        store: FakeDeStore = FakeDeStore(),
    ): SchedulingActor =
        SchedulingActor(
            coreDao = FakeCoreDao(store),
            eventDao = FakeEventDao(store),
            schedulingDao = FakeSchedulingDao(store),
            sessionDao = NoopRingSessionDao(),
            participantDao = NoopParticipantDao(),
            membershipDao = NoopMembershipDao(),
            scheduler = scheduler,
            wallClock = object : WallClock { override fun nowMillis() = nowMs },
            monotonic = object : MonotonicClock { override fun elapsedRealtimeMillis() = 0L },
            zoneProvider = object : ZoneProvider { override fun zone() = zone },
            bootMarkerProvider = { "boot" },
        )

    private fun candidate(hour: Int, minute: Int) = AlarmCore(
        id = "a1", revision = 0, hour = hour, minute = minute,
        repeatMask = 0, oneShotEpochDay = null, enabled = true,
        localSoundId = "s", fallbackSoundId = "f",
        rampEnabled = false, startPercent = 0, targetPercent = 100,
        durationSeconds = 0, curve = RampCurve.GENTLE,
        snoozeMinutes = 5, autoStopMinutes = 10, vibration = false,
        lastDeliveredEpochDay = null, lastDeliveredRevision = null,
    )

    @Test
    fun `one-shot without date and past time today is saved and rolled to tomorrow`() = runTest {
        val store = FakeDeStore()
        val result = actor(store = store).saveAlarm(candidate(7, 0), detail = null, previous = null)

        assertTrue("ожидали Success, получили $result", result is SchedulingActor.SaveResult.Success)
        val savedCore = store.cores.values.single()
        // база «сегодня»
        assertEquals(java.time.LocalDate.of(2026, 12, 6).toEpochDay(), savedCore.oneShotEpochDay)
        val scheduled = store.events.values.single()
        assertEquals("SCHEDULED", scheduled.status)
        // прошедшее сегодня 07:00 → завтра 07:00 UTC
        assertEquals(
            ZonedDateTime.of(2026, 12, 7, 7, 0, 0, 0, zone).toInstant().toEpochMilli(),
            scheduled.scheduledWallMs,
        )
    }

    @Test
    fun `one-shot without date and future time today is scheduled today`() = runTest {
        val store = FakeDeStore()
        val result = actor(store = store).saveAlarm(candidate(15, 0), detail = null, previous = null)

        assertTrue("ожидали Success, получили $result", result is SchedulingActor.SaveResult.Success)
        val scheduled = store.events.values.single()
        assertEquals(
            ZonedDateTime.of(2026, 12, 6, 15, 0, 0, 0, zone).toInstant().toEpochMilli(),
            scheduled.scheduledWallMs,
        )
    }

    @Test
    fun `scheduler receives the same event that was committed`() = runTest {
        val scheduler = FakeAlarmScheduler()
        actor(scheduler = scheduler).saveAlarm(candidate(15, 0), detail = null, previous = null)
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(EventStatus.SCHEDULED, scheduler.scheduled.single().status)
    }

    @Test
    fun `reconcile re-registers due one-shot event lost during downtime`() = runTest {
        // Перезагрузка/обновление APK: система отменила PI, окно будильника прошло,
        // событие осталось в DE как SCHEDULED в прошлом. Повторы восстанавливает шаг 3,
        // one-shot без перерегистрации терялся навсегда (потеря 20:00 при install -r).
        val store = FakeDeStore()
        val scheduler = FakeAlarmScheduler()
        actor(scheduler = scheduler, store = store).saveAlarm(candidate(15, 0), detail = null, previous = null)
        val event = store.events.values.single()
        store.events[event.eventId] = event.copy(scheduledWallMs = nowMs - 60_000)

        actor(scheduler = scheduler, store = store).reconcile("test:due-oneshot")

        val reregistered = scheduler.scheduled.last { it.eventId == event.eventId }
        assertEquals("SCHEDULED", store.events.getValue(event.eventId).status)
        assertTrue(
            "ожидали перерегистрацию просроченного события, получили ${scheduler.scheduled}",
            reregistered.scheduledWallMs <= nowMs,
        )
    }

    @Test
    fun `re-saving enabled alarm keeps the newly scheduled event`() = runTest {
        // Регрессия: cancelOldEventsOf без keepEventId отменял только что созданный SCHEDULED.
        val store = FakeDeStore()
        val scheduler = FakeAlarmScheduler()
        val a = actor(scheduler = scheduler, store = store)
        val first = a.saveAlarm(candidate(15, 0), detail = null, previous = null)
        assertTrue(first is SchedulingActor.SaveResult.Success)
        val firstEventId = (first as SchedulingActor.SaveResult.Success).eventId
        val previous = store.cores.values.single().let {
            candidate(15, 0).copy(revision = it.revision, oneShotEpochDay = it.oneShotEpochDay)
        }

        val second = a.saveAlarm(
            candidate(16, 0).copy(id = previous.id, oneShotEpochDay = null),
            detail = null,
            previous = previous,
        )
        assertTrue("ожидали Success, получили $second", second is SchedulingActor.SaveResult.Success)
        val secondEventId = (second as SchedulingActor.SaveResult.Success).eventId
        assertTrue(secondEventId != firstEventId)
        assertEquals(
            "новый event должен остаться SCHEDULED",
            "SCHEDULED",
            store.events.getValue(secondEventId).status,
        )
        assertTrue(
            "старый event не должен остаться активным",
            store.events[firstEventId] == null ||
                store.events.getValue(firstEventId).status == "CANCELED",
        )
        assertTrue(
            "OS cancel не должен трогать новый eventId",
            firstEventId in scheduler.cancelled && secondEventId !in scheduler.cancelled,
        )
    }

    @Test
    fun `reconcile replaces stale revision left by crash-window`() = runTest {
        // Crash между stageAndActivate(newRevision) и OS schedule: в DE core уже
        // newRevision, а SCHEDULED-событие ещё с oldRevision. Старый reconcile
        // считал событие «есть» и не создавал новое → claim REVISION_MISMATCH.
        val store = FakeDeStore()
        val scheduler = FakeAlarmScheduler()
        actor(scheduler = scheduler, store = store).saveAlarm(candidate(15, 0), detail = null, previous = null)
        val oldEvent = store.events.values.single()
        val core = store.cores.getValue("a1")
        store.cores["a1"] = core.copy(revision = core.revision + 1)

        actor(scheduler = scheduler, store = store).reconcile("test:stale-revision")

        assertTrue(
            "старое событие чужой revision должно уйти",
            store.events[oldEvent.eventId] == null,
        )
        val fresh = store.events.values.single {
            it.alarmId == "a1" && it.status == "SCHEDULED"
        }
        assertEquals(core.revision + 1, fresh.revision)
        assertTrue(
            "OS должен получить событие новой revision",
            scheduler.scheduled.any { it.eventId == fresh.eventId && it.revision == fresh.revision },
        )
    }
}

// ---- fakes ----

/** Общее in-memory DE-хранилище: schedulingDao и eventDao видят одни и те же записи. */
private class FakeDeStore {
    val cores = mutableMapOf<String, AlarmCoreEntity>()
    val events = mutableMapOf<String, AlarmEventEntity>()
}

private class FakeAlarmScheduler : AlarmScheduler {
    val scheduled = mutableListOf<app.radiorise.core.model.AlarmEvent>()
    val cancelled = mutableListOf<String>()
    override fun schedule(event: app.radiorise.core.model.AlarmEvent): Boolean {
        scheduled += event
        return true
    }
    override fun cancel(eventId: String) {
        cancelled += eventId
    }
    override fun canScheduleExact() = true
}

private class FakeSchedulingDao(private val store: FakeDeStore) : SchedulingDao() {
    override suspend fun insertStrict(staged: AlarmEventEntity) {
        check(store.events.put(staged.eventId, staged) == null) { "duplicate eventId ${staged.eventId}" }
    }
    override suspend fun upsertCore(alarm: AlarmCoreEntity) { store.cores[alarm.id] = alarm }
    override suspend fun upsertEvent(event: AlarmEventEntity) { store.events[event.eventId] = event }
}

private class FakeCoreDao(private val store: FakeDeStore) : AlarmCoreDao {
    override fun observeAll(): Flow<List<AlarmCoreEntity>> = flowOf(store.cores.values.toList())
    override suspend fun byId(id: String): AlarmCoreEntity? = store.cores[id]
    override suspend fun allEnabled(): List<AlarmCoreEntity> = store.cores.values.filter { it.enabled }
    override suspend fun observeAllOnce(): List<AlarmCoreEntity> = store.cores.values.toList()
    override suspend fun upsert(alarm: AlarmCoreEntity) { store.cores[alarm.id] = alarm }
    override suspend fun delete(id: String) { store.cores.remove(id) }
    override suspend fun markDelivered(id: String, epochDay: Long, revision: Long) {}
}

private class FakeEventDao(private val store: FakeDeStore) : AlarmEventDao {
    override suspend fun byId(eventId: String): AlarmEventEntity? = store.events[eventId]
    override suspend fun byStatus(status: String): List<AlarmEventEntity> =
        store.events.values.filter { it.status == status }
    override fun observeFutureRegular(): Flow<List<AlarmEventEntity>> = flowOf(emptyList())
    override fun observeFutureSnooze(): Flow<List<AlarmEventEntity>> = flowOf(emptyList())
    override suspend fun activeRegularForAlarm(alarmId: String): List<AlarmEventEntity> =
        store.events.values.filter {
            it.alarmId == alarmId &&
                it.kind == "REGULAR" &&
                it.status in setOf("SCHEDULED", "PENDING_SCHEDULE", "STAGED")
        }
    override suspend fun upsert(event: AlarmEventEntity) { store.events[event.eventId] = event }
    override suspend fun insertStrict(event: AlarmEventEntity) { store.events[event.eventId] = event }
    override suspend fun updateStatus(eventId: String, status: String, errorCode: String?) {
        store.events[eventId] = store.events.getValue(eventId).copy(status = status, errorCode = errorCode)
    }
    override suspend fun delete(eventId: String) { store.events.remove(eventId) }
    override suspend fun deleteStaleForAlarm(alarmId: String) {}
    override suspend fun claim(eventId: String, revision: Long) = 0
    override suspend fun claimPending(eventId: String, revision: Long) = 0
}

private class NoopRingSessionDao : RingSessionDao {
    override suspend fun byId(sessionId: String): RingSessionEntity? = null
    override suspend fun activeSameBoot(bootMarker: String): RingSessionEntity? = null
    override suspend fun activeSameBootCurrent(): RingSessionEntity? = null
    override fun observeActive(): Flow<RingSessionEntity?> = flowOf(null)
    override suspend fun upsert(session: RingSessionEntity) {}
    override suspend fun markTerminal(sessionId: String, phase: String, terminalReason: String?) {}
    override suspend fun checkpoint(sessionId: String, audibleMs: Long, gain: Double, heartbeatMs: Long) {}
}

private class NoopParticipantDao : ParticipantDao {
    override suspend fun upsertAll(participants: List<SessionParticipantEntity>) {}
    override suspend fun forSession(sessionId: String): List<SessionParticipantEntity> = emptyList()
    override suspend fun firstForEvent(eventId: String): SessionParticipantEntity? = null
    override suspend fun deleteForSession(sessionId: String) {}
}

private class NoopMembershipDao : GroupMembershipDao {
    override suspend fun upsertAll(memberships: List<GroupMembershipEntity>) {}
    override suspend fun forGroup(eventId: String): List<GroupMembershipEntity> = emptyList()
    override suspend fun forAlarm(alarmId: String): List<GroupMembershipEntity> = emptyList()
    override suspend fun deleteGroup(eventId: String) {}
    override suspend fun deleteForAlarm(alarmId: String) {}
}
