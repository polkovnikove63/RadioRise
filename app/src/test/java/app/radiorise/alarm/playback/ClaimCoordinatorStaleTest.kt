package app.radiorise.alarm.playback

import app.radiorise.alarm.schedule.AlarmScheduler
import app.radiorise.alarm.schedule.SchedulingActor
import app.radiorise.core.model.DeliveryDecision
import app.radiorise.core.model.EventKind
import app.radiorise.core.model.EventStatus
import app.radiorise.core.model.RampCurve
import app.radiorise.core.time.MonotonicClock
import app.radiorise.core.time.WallClock
import app.radiorise.core.time.ZoneProvider
import app.radiorise.data.de.AlarmCoreDao
import app.radiorise.data.de.AlarmCoreEntity
import app.radiorise.data.de.AlarmDeDatabase
import app.radiorise.data.de.AlarmEventDao
import app.radiorise.data.de.AlarmEventEntity
import app.radiorise.data.de.DeliveryHistoryDao
import app.radiorise.data.de.DeliveryHistoryEntity
import app.radiorise.data.de.GroupMembershipDao
import app.radiorise.data.de.GroupMembershipEntity
import app.radiorise.data.de.ParticipantDao
import app.radiorise.data.de.RingSessionDao
import app.radiorise.data.de.RingSessionEntity
import app.radiorise.data.de.SchedulingDao
import app.radiorise.data.de.SessionParticipantEntity
import app.radiorise.data.repository.AlarmRepository
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stale-пути claim-транзакции (7.3): событие/сессия невалидны — решение Stale без
 * звонка и без перерегистрации, статус в DE соответствует ожиданиям reconcile.
 */
class ClaimCoordinatorStaleTest {

    private val zone = ZoneId.of("UTC")
    // 2026-12-06 10:00 UTC
    private val nowMs = ZonedDateTime.of(2026, 12, 6, 10, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun `missing event returns Stale`() = runTest {
        assertEquals(DeliveryDecision.Stale, harness().coordinator.onDelivered("missing", "test"))
    }

    @Test
    fun `non-claimable status returns Stale without side effects`() = runTest {
        val h = harness { addEvent(eventId = "e1", status = EventStatus.CANCELED.name) }

        assertEquals(DeliveryDecision.Stale, h.coordinator.onDelivered("e1", "test"))
        assertEquals("CANCELED", h.db.events.getValue("e1").status)
        assertTrue("Stale не должен перерегистрировать повтор", h.scheduler.scheduled.isEmpty())
        assertTrue(h.db.markDelivered.isEmpty())
        assertTrue(h.db.history.isEmpty())
    }

    @Test
    fun `STAGED delivery marks event missed and returns NotAllowed`() = runTest {
        val h = harness { addEvent(eventId = "e1", status = EventStatus.STAGED.name) }

        assertEquals(DeliveryDecision.NotAllowed, h.coordinator.onDelivered("e1", "test"))
        val e = h.db.events.getValue("e1")
        assertEquals("MISSED", e.status)
        assertEquals("STAGED_DELIVERED", e.errorCode)
    }

    @Test
    fun `revision mismatch cancels event as stale`() = runTest {
        // Core уже перекроен новой ревизией: событие старого поколения играть нельзя (7.3).
        val h = harness { addEvent(eventId = "e1", revision = 0) }
        h.db.cores["a1"] = core(revision = 1)

        assertEquals(DeliveryDecision.Stale, h.coordinator.onDelivered("e1", "test"))
        val e = h.db.events.getValue("e1")
        assertEquals("CANCELED", e.status)
        assertEquals("REVISION_MISMATCH", e.errorCode)
    }

    @Test
    fun `late delivery beyond window returns Missed`() = runTest {
        val h = harness { addEvent(eventId = "e1", scheduledWallMs = nowMs - 20 * 60_000) }

        assertEquals(DeliveryDecision.Missed, h.coordinator.onDelivered("e1", "test"))
        val e = h.db.events.getValue("e1")
        assertEquals("MISSED", e.status)
        assertEquals("LATE_20min", e.errorCode)
    }

    @Test
    fun `regular without alarmId is missed instead of hanging CLAIMED`() = runTest {
        val h = harness { addEvent(eventId = "e1", alarmId = null) }

        assertEquals(DeliveryDecision.Stale, h.coordinator.onDelivered("e1", "test"))
        val e = h.db.events.getValue("e1")
        assertEquals("MISSED", e.status)
        assertEquals("NO_ALARM", e.errorCode)
    }

    @Test
    fun `unreadable session after claim returns Stale leaving CLAIMED for reconcile`() = runTest {
        // Регрессия: sessionDao.byId(sessionId)!! падал на нечитаемой сессии; теперь Stale,
        // а CLAIMED-сироту подбирает reconcile (шаг 8, ORPHAN_CLAIM).
        val h = harness { addEvent(eventId = "e1") }
        h.db.hideSessionById = true

        assertEquals(DeliveryDecision.Stale, h.coordinator.onDelivered("e1", "test"))
        assertEquals("CLAIMED", h.db.events.getValue("e1").status)
    }

    @Test
    fun `healthy claim returns Claimed and marks core delivered`() = runTest {
        val h = harness { addEvent(eventId = "e1") }

        val decision = h.coordinator.onDelivered("e1", "test")
        assertTrue("ожидали Claimed, получили $decision", decision is DeliveryDecision.Claimed)
        assertEquals("CLAIMED", h.db.events.getValue("e1").status)
        assertEquals(1, h.db.markDelivered.size)
        assertEquals(1, h.db.history.size)
        assertEquals("CLAIMED", h.db.history.single().status)
    }

    // ---- harness ----

    private fun FakeDb.addEvent(
        eventId: String,
        kind: String = EventKind.REGULAR.name,
        alarmId: String? = "a1",
        revision: Long = 0,
        scheduledWallMs: Long = nowMs,
        status: String = EventStatus.SCHEDULED.name,
    ): AlarmEventEntity = AlarmEventEntity(
        eventId = eventId, kind = kind, alarmId = alarmId, revision = revision,
        scheduledWallMs = scheduledWallMs, scheduledElapsedMs = null, bootMarker = "boot",
        localEpochDay = 0, status = status, errorCode = null,
    ).also { events[it.eventId] = it }

    private fun harness(populate: FakeDb.() -> Unit = {}): Harness {
        val db = FakeDb().apply(populate)
        db.cores["a1"] = core()
        val scheduler = FakeAlarmScheduler()
        val clock = object : WallClock { override fun nowMillis() = nowMs }
        val monotonic = object : MonotonicClock { override fun elapsedRealtimeMillis() = 1_000L }
        val actor = SchedulingActor(
            coreDao = db.coreDao,
            eventDao = db.eventDao,
            schedulingDao = NoopSchedulingDao,
            sessionDao = db.sessionDao,
            participantDao = db.participantDao,
            membershipDao = db.membershipDao,
            scheduler = scheduler,
            wallClock = clock,
            monotonic = monotonic,
            zoneProvider = object : ZoneProvider { override fun zone() = zone },
            bootMarkerProvider = { "boot" },
        )
        val repository = AlarmRepository(
            coreDao = db.coreDao,
            eventDao = db.eventDao,
            sessionDao = db.sessionDao,
            participantDao = db.participantDao,
            detailDaoProvider = { null },
            actor = actor,
        )
        val coordinator = ClaimCoordinator(
            db = db,
            bootMarker = "boot",
            wall = clock,
            monotonic = monotonic,
            alarmRepository = repository,
        )
        // Юнит-раннер: транзакционный блок выполняется как есть.
        coordinator.withWriteTransaction = { block -> block() }
        return Harness(db, scheduler, coordinator)
    }

    private class Harness(
        val db: FakeDb,
        val scheduler: FakeAlarmScheduler,
        val coordinator: ClaimCoordinator,
    )
}

// ---- fakes ----

private fun core(revision: Long = 0) = AlarmCoreEntity(
    id = "a1", revision = revision, hour = 7, minute = 0,
    repeatMask = 0, oneShotEpochDay = null, enabled = true,
    localSoundId = "s", fallbackSoundId = "f",
    rampEnabled = false, startPercent = 0, targetPercent = 100,
    durationSeconds = 0, curve = RampCurve.GENTLE.name,
    snoozeMinutes = 5, autoStopMinutes = 10, vibration = false,
    lastDeliveredEpochDay = null, lastDeliveredRevision = null,
)

private class FakeDb : AlarmDeDatabase() {
    val cores = mutableMapOf<String, AlarmCoreEntity>()
    val events = mutableMapOf<String, AlarmEventEntity>()
    val sessions = mutableMapOf<String, RingSessionEntity>()
    val participants = mutableListOf<SessionParticipantEntity>()
    val memberships = mutableListOf<GroupMembershipEntity>()
    val history = mutableListOf<DeliveryHistoryEntity>()
    val markDelivered = mutableListOf<Triple<String, Long, Long>>()
    /** Симуляция нечитаемой сессии после upsert (частичная запись). */
    var hideSessionById = false

    val coreDao = FakeCoreDao(this)
    val eventDao = FakeEventDao(this)
    val sessionDao = FakeSessionDao(this)
    val participantDao = FakeParticipantDao(this)
    val membershipDao = FakeMembershipDao(this)
    val historyDao = FakeHistoryDao(this)

    override fun alarmCoreDao(): AlarmCoreDao = coreDao
    override fun alarmEventDao(): AlarmEventDao = eventDao
    override fun ringSessionDao(): RingSessionDao = sessionDao
    override fun participantDao(): ParticipantDao = participantDao
    override fun groupMembershipDao(): GroupMembershipDao = membershipDao
    override fun deliveryHistoryDao(): DeliveryHistoryDao = historyDao
    override fun schedulingDao(): SchedulingDao = NoopSchedulingDao
    override suspend fun clearAllTables() {}
}

private class FakeCoreDao(private val db: FakeDb) : AlarmCoreDao {
    override fun observeAll(): Flow<List<AlarmCoreEntity>> = flowOf(db.cores.values.toList())
    override suspend fun byId(id: String): AlarmCoreEntity? = db.cores[id]
    override suspend fun allEnabled(): List<AlarmCoreEntity> = db.cores.values.filter { it.enabled }
    override suspend fun observeAllOnce(): List<AlarmCoreEntity> = db.cores.values.toList()
    override suspend fun upsert(alarm: AlarmCoreEntity) { db.cores[alarm.id] = alarm }
    override suspend fun delete(id: String) { db.cores.remove(id) }
    override suspend fun markDelivered(id: String, epochDay: Long, revision: Long) {
        db.markDelivered += Triple(id, epochDay, revision)
    }
}

private class FakeEventDao(private val db: FakeDb) : AlarmEventDao {
    override suspend fun byId(eventId: String): AlarmEventEntity? = db.events[eventId]
    override suspend fun byStatus(status: String): List<AlarmEventEntity> =
        db.events.values.filter { it.status == status }
    override fun observeFutureRegular(): Flow<List<AlarmEventEntity>> = flowOf(emptyList())
    override fun observeFutureSnooze(): Flow<List<AlarmEventEntity>> = flowOf(emptyList())
    override suspend fun activeRegularForAlarm(alarmId: String): List<AlarmEventEntity> =
        db.events.values.filter {
            it.alarmId == alarmId && it.kind == "REGULAR" &&
                it.status in setOf("SCHEDULED", "PENDING_SCHEDULE", "STAGED")
        }
    override suspend fun upsert(event: AlarmEventEntity) { db.events[event.eventId] = event }
    override suspend fun insertStrict(event: AlarmEventEntity) { db.events[event.eventId] = event }
    override suspend fun updateStatus(eventId: String, status: String, errorCode: String?) {
        db.events[eventId] = db.events.getValue(eventId).copy(status = status, errorCode = errorCode)
    }
    override suspend fun delete(eventId: String) { db.events.remove(eventId) }
    override suspend fun deleteStaleForAlarm(alarmId: String) {}
    override suspend fun claim(eventId: String, revision: Long): Int {
        val e = db.events[eventId] ?: return 0
        if (e.status != "SCHEDULED" || e.revision != revision) return 0
        db.events[eventId] = e.copy(status = "CLAIMED")
        return 1
    }
    override suspend fun claimPending(eventId: String, revision: Long): Int {
        val e = db.events[eventId] ?: return 0
        if (e.status != "PENDING_SCHEDULE" || e.revision != revision) return 0
        db.events[eventId] = e.copy(status = "CLAIMED")
        return 1
    }
}

private class FakeSessionDao(private val db: FakeDb) : RingSessionDao {
    override suspend fun byId(sessionId: String): RingSessionEntity? =
        if (db.hideSessionById) null else db.sessions[sessionId]
    override suspend fun activeSameBoot(bootMarker: String): RingSessionEntity? = null
    override suspend fun activeSameBootCurrent(): RingSessionEntity? = null
    override fun observeActive(): Flow<RingSessionEntity?> = flowOf(null)
    override suspend fun upsert(session: RingSessionEntity) { db.sessions[session.sessionId] = session }
    override suspend fun markTerminal(sessionId: String, phase: String, terminalReason: String?) {
        db.sessions[sessionId]?.let {
            db.sessions[sessionId] = it.copy(phase = phase, terminalReason = terminalReason)
        }
    }
    override suspend fun checkpoint(sessionId: String, audibleMs: Long, gain: Double, heartbeatMs: Long) {}
}

private class FakeParticipantDao(private val db: FakeDb) : ParticipantDao {
    override suspend fun upsertAll(participants: List<SessionParticipantEntity>) {
        db.participants += participants
    }
    override suspend fun forSession(sessionId: String): List<SessionParticipantEntity> =
        db.participants.filter { it.sessionId == sessionId }
    override suspend fun firstForEvent(eventId: String): SessionParticipantEntity? =
        db.participants.firstOrNull { it.eventId == eventId }
    override suspend fun deleteForSession(sessionId: String) {
        db.participants.removeAll { it.sessionId == sessionId }
    }
}

private class FakeMembershipDao(private val db: FakeDb) : GroupMembershipDao {
    override suspend fun upsertAll(memberships: List<GroupMembershipEntity>) {
        db.memberships += memberships
    }
    override suspend fun forGroup(eventId: String): List<GroupMembershipEntity> =
        db.memberships.filter { it.groupEventId == eventId }
    override suspend fun forAlarm(alarmId: String): List<GroupMembershipEntity> =
        db.memberships.filter { it.alarmId == alarmId }
    override suspend fun deleteGroup(eventId: String) {
        db.memberships.removeAll { it.groupEventId == eventId }
    }
    override suspend fun deleteForAlarm(alarmId: String) {
        db.memberships.removeAll { it.alarmId == alarmId }
    }
}

private class FakeHistoryDao(private val db: FakeDb) : DeliveryHistoryDao {
    override suspend fun insert(entry: DeliveryHistoryEntity) { db.history += entry }
    override suspend fun recent(limit: Int): List<DeliveryHistoryEntity> = db.history.takeLast(limit)
    override suspend fun prune(beforeWallMs: Long) {}
}

private object NoopSchedulingDao : SchedulingDao() {
    override suspend fun insertStrict(staged: AlarmEventEntity) {}
    override suspend fun upsertCore(alarm: AlarmCoreEntity) {}
    override suspend fun upsertEvent(event: AlarmEventEntity) {}
}

private class FakeAlarmScheduler : AlarmScheduler {
    val scheduled = mutableListOf<app.radiorise.core.model.AlarmEvent>()
    val cancelled = mutableListOf<String>()
    override fun schedule(event: app.radiorise.core.model.AlarmEvent): Boolean {
        scheduled += event
        return true
    }
    override fun cancel(eventId: String) { cancelled += eventId }
    override fun canScheduleExact() = true
}
