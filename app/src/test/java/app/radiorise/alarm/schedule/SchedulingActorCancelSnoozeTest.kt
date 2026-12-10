package app.radiorise.alarm.schedule

import app.radiorise.core.model.AlarmCore
import app.radiorise.core.model.EventKind
import app.radiorise.core.model.EventStatus
import app.radiorise.core.model.RampCurve
import app.radiorise.core.model.SessionParticipant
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ручная отмена активного snooze (баннер «Отложено»): группа SNOOZE_GROUP → CANCELED
 * (USER_CANCEL), memberships удалены, OS-intent отменён; AlarmCore и REGULAR-события
 * не затрагиваются — план будильника продолжает жить.
 */
class SchedulingActorCancelSnoozeTest {

    private val zone = ZoneId.of("UTC")
    // 2026-12-06 10:00 UTC
    private val nowMs = ZonedDateTime.of(2026, 12, 6, 10, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun actor(
        scheduler: FakeAlarmScheduler = FakeAlarmScheduler(),
        store: FakeDeStore = FakeDeStore(),
        membershipDao: FakeMembershipDao = FakeMembershipDao(),
    ): SchedulingActor =
        SchedulingActor(
            coreDao = FakeCoreDao(store),
            eventDao = FakeEventDao(store),
            schedulingDao = FakeSchedulingDao(store),
            sessionDao = NoopRingSessionDao(),
            participantDao = NoopParticipantDao(),
            membershipDao = membershipDao,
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

    /** Снапшот: будильник сохранён + активный snooze поставлен. Возвращает id snooze-группы. */
    private suspend fun stageSnooze(
        a: SchedulingActor,
        scheduler: FakeAlarmScheduler,
        membershipDao: FakeMembershipDao,
    ): String {
        assertTrue(
            "ожидали Success",
            a.saveAlarm(candidate(15, 0), detail = null, previous = null)
                is SchedulingActor.SaveResult.Success,
        )
        val beforeOs = scheduler.scheduled.size
        val deadline = a.stageSnoozeGroup(
            sessionId = "s1",
            intervalMinutes = 5,
            participants = listOf(SessionParticipant(sessionId = "s1", eventId = "ev1", alarmId = "a1", revision = 1)),
        )
        assertTrue("ожидали успешную регистрацию snooze", deadline != null)
        val group = scheduler.scheduled.drop(beforeOs).single()
        assertTrue(membershipDao.forGroup(group.eventId).isNotEmpty())
        return group.eventId
    }

    @Test
    fun `cancel removes active snooze group and keeps alarm plan intact`() = runTest {
        val store = FakeDeStore()
        val scheduler = FakeAlarmScheduler()
        val membershipDao = FakeMembershipDao()
        val a = actor(scheduler, store, membershipDao)
        val snoozeEventId = stageSnooze(a, scheduler, membershipDao)

        assertTrue("ожидали успешную отмену", a.cancelActiveSnooze())

        val canceled = store.events.getValue(snoozeEventId)
        assertEquals("CANCELED", canceled.status)
        assertEquals("USER_CANCEL", canceled.errorCode)
        assertTrue(
            "OS-intent snooze должен быть отменён",
            snoozeEventId in scheduler.cancelled,
        )
        assertTrue(
            "memberships группы должны быть удалены",
            membershipDao.forGroup(snoozeEventId).isEmpty(),
        )

        // План будильника не тронут: core на месте, REGULAR остался SCHEDULED.
        assertEquals(1, store.cores.size)
        val regular = store.events.values.single {
            it.kind == EventKind.REGULAR.name
        }
        assertEquals("SCHEDULED", regular.status)
        assertTrue("REGULAR не должен попасть в OS-cancel", regular.eventId !in scheduler.cancelled)
    }

    @Test
    fun `cancel returns false when there is no active snooze`() = runTest {
        val store = FakeDeStore()
        val scheduler = FakeAlarmScheduler()
        val a = actor(scheduler, store, FakeMembershipDao())
        assertTrue(
            "ожидали Success",
            a.saveAlarm(candidate(15, 0), detail = null, previous = null)
                is SchedulingActor.SaveResult.Success,
        )

        assertFalse(a.cancelActiveSnooze())
        assertTrue(scheduler.cancelled.isEmpty())
    }

    @Test
    fun `claimed snooze is not cancelled`() = runTest {
        // Snooze уже доставлен (идёт звонок): событие CLAIMED — ручная отмена не трогает его.
        val store = FakeDeStore()
        val scheduler = FakeAlarmScheduler()
        val membershipDao = FakeMembershipDao()
        val a = actor(scheduler, store, membershipDao)
        val snoozeEventId = stageSnooze(a, scheduler, membershipDao)
        store.events[snoozeEventId] =
            store.events.getValue(snoozeEventId).copy(status = EventStatus.CLAIMED.name)

        assertFalse("ожидали отказ отмены CLAIMED-группы", a.cancelActiveSnooze())

        assertEquals("CLAIMED", store.events.getValue(snoozeEventId).status)
        assertTrue(membershipDao.forGroup(snoozeEventId).isNotEmpty())
    }
    // ---- fakes (по образцу SchedulingActorOneShotTest; вложенные, чтобы не спорить
    // с приватными фейками соседнего файла в том же пакете) ----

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

private class FakeMembershipDao : GroupMembershipDao {
    val memberships = mutableMapOf<String, GroupMembershipEntity>()
    override suspend fun upsertAll(list: List<GroupMembershipEntity>) {
        list.forEach { memberships[it.id] = it }
    }
    override suspend fun forGroup(eventId: String): List<GroupMembershipEntity> =
        memberships.values.filter { it.groupEventId == eventId }
    override suspend fun forAlarm(alarmId: String): List<GroupMembershipEntity> =
        memberships.values.filter { it.alarmId == alarmId }
    override suspend fun deleteGroup(eventId: String) {
        memberships.values.removeAll { it.groupEventId == eventId }
    }
    override suspend fun deleteForAlarm(alarmId: String) {
        memberships.values.removeAll { it.alarmId == alarmId }
    }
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
}

