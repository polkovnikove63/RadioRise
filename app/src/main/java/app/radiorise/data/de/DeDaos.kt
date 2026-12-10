package app.radiorise.data.de

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface AlarmCoreDao {
    @Query("SELECT * FROM alarm_core ORDER BY hour, minute")
    fun observeAll(): Flow<List<AlarmCoreEntity>>

    @Query("SELECT * FROM alarm_core WHERE id = :id")
    suspend fun byId(id: String): AlarmCoreEntity?

    @Query("SELECT * FROM alarm_core WHERE enabled = 1")
    suspend fun allEnabled(): List<AlarmCoreEntity>

    @Query("SELECT * FROM alarm_core")
    suspend fun observeAllOnce(): List<AlarmCoreEntity>

    @Upsert
    suspend fun upsert(alarm: AlarmCoreEntity)

    @Query("DELETE FROM alarm_core WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE alarm_core SET lastDeliveredEpochDay = :epochDay, lastDeliveredRevision = :revision WHERE id = :id")
    suspend fun markDelivered(id: String, epochDay: Long, revision: Long)
}

@Dao
interface AlarmEventDao {
    @Query("SELECT * FROM alarm_event WHERE eventId = :eventId")
    suspend fun byId(eventId: String): AlarmEventEntity?

    @Query("SELECT * FROM alarm_event WHERE status = :status")
    suspend fun byStatus(status: String): List<AlarmEventEntity>

    @Query("SELECT * FROM alarm_event WHERE status IN ('SCHEDULED','PENDING_SCHEDULE') AND kind = 'REGULAR' ORDER BY scheduledWallMs")
    fun observeFutureRegular(): Flow<List<AlarmEventEntity>>

    @Query(
        "SELECT * FROM alarm_event WHERE status IN ('SCHEDULED','PENDING_SCHEDULE') " +
            "AND kind = 'SNOOZE_GROUP' ORDER BY scheduledWallMs",
    )
    fun observeFutureSnooze(): Flow<List<AlarmEventEntity>>

    @Query("SELECT * FROM alarm_event WHERE kind = 'REGULAR' AND alarmId = :alarmId AND status IN ('SCHEDULED','PENDING_SCHEDULE','STAGED')")
    suspend fun activeRegularForAlarm(alarmId: String): List<AlarmEventEntity>

    @Upsert
    suspend fun upsert(event: AlarmEventEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertStrict(event: AlarmEventEntity)

    @Query("UPDATE alarm_event SET status = :status, errorCode = :errorCode WHERE eventId = :eventId")
    suspend fun updateStatus(eventId: String, status: String, errorCode: String? = null)

    @Query("DELETE FROM alarm_event WHERE eventId = :eventId")
    suspend fun delete(eventId: String)

    @Query("DELETE FROM alarm_event WHERE alarmId = :alarmId AND status IN ('STAGED','CANCELED')")
    suspend fun deleteStaleForAlarm(alarmId: String)

    /** CAS-переход статуса: доставлено только если событие всё ещё SCHEDULED с той же ревизией. */
    @Query(
        "UPDATE alarm_event SET status = 'CLAIMED' " +
            "WHERE eventId = :eventId AND revision = :revision AND status = 'SCHEDULED'"
    )
    suspend fun claim(eventId: String, revision: Long): Int

    @Query(
        "UPDATE alarm_event SET status = 'CLAIMED' " +
            "WHERE eventId = :eventId AND revision = :revision AND status = 'PENDING_SCHEDULE'"
    )
    suspend fun claimPending(eventId: String, revision: Long): Int
}

@Dao
interface RingSessionDao {
    @Query("SELECT * FROM ring_session WHERE sessionId = :sessionId")
    suspend fun byId(sessionId: String): RingSessionEntity?

    @Query("SELECT * FROM ring_session WHERE phase IN ('STARTING','RINGING','PAUSED') AND bootMarker = :bootMarker ORDER BY receivedWallMs DESC LIMIT 1")
    suspend fun activeSameBoot(bootMarker: String): RingSessionEntity?

    @Query("SELECT * FROM ring_session WHERE phase IN ('STARTING','RINGING','PAUSED') ORDER BY receivedWallMs DESC LIMIT 1")
    suspend fun activeSameBootCurrent(): RingSessionEntity?

    @Query("SELECT * FROM ring_session WHERE phase IN ('STARTING','RINGING','PAUSED') ORDER BY receivedWallMs DESC LIMIT 1")
    fun observeActive(): Flow<RingSessionEntity?>

    @Upsert
    suspend fun upsert(session: RingSessionEntity)

    @Query("UPDATE ring_session SET phase = :phase, terminalReason = :terminalReason WHERE sessionId = :sessionId")
    suspend fun markTerminal(sessionId: String, phase: String, terminalReason: String?)

    @Query("UPDATE ring_session SET checkpointAudibleMs = :audibleMs, checkpointGain = :gain, lastHeartbeatWallMs = :heartbeatMs WHERE sessionId = :sessionId")
    suspend fun checkpoint(sessionId: String, audibleMs: Long, gain: Double, heartbeatMs: Long)
}

@Dao
interface ParticipantDao {
    @Upsert
    suspend fun upsertAll(participants: List<SessionParticipantEntity>)

    @Query("SELECT * FROM session_participant WHERE sessionId = :sessionId")
    suspend fun forSession(sessionId: String): List<SessionParticipantEntity>

    @Query("SELECT * FROM session_participant WHERE eventId = :eventId LIMIT 1")
    suspend fun firstForEvent(eventId: String): SessionParticipantEntity?

    @Query("DELETE FROM session_participant WHERE sessionId = :sessionId")
    suspend fun deleteForSession(sessionId: String)
}

@Dao
interface GroupMembershipDao {
    @Upsert
    suspend fun upsertAll(memberships: List<GroupMembershipEntity>)

    @Query("SELECT * FROM group_membership WHERE groupEventId = :eventId")
    suspend fun forGroup(eventId: String): List<GroupMembershipEntity>

    @Query("SELECT * FROM group_membership WHERE alarmId = :alarmId")
    suspend fun forAlarm(alarmId: String): List<GroupMembershipEntity>

    @Query("DELETE FROM group_membership WHERE groupEventId = :eventId")
    suspend fun deleteGroup(eventId: String)

    @Query("DELETE FROM group_membership WHERE alarmId = :alarmId")
    suspend fun deleteForAlarm(alarmId: String)
}

@Dao
interface DeliveryHistoryDao {
    @Insert
    suspend fun insert(entry: DeliveryHistoryEntity)

    @Query("SELECT * FROM delivery_history ORDER BY id DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<DeliveryHistoryEntity>

    @Query("DELETE FROM delivery_history WHERE wallMs < :beforeWallMs")
    suspend fun prune(beforeWallMs: Long)
}

/**
 * Критические команды сериализуются транзакциями БД (single scheduling actor — раздел 7.2).
 */
@Dao
abstract class SchedulingDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertStrict(staged: AlarmEventEntity)

    @Transaction
    open suspend fun stageAndActivate(
        staged: AlarmEventEntity,
        core: AlarmCoreEntity,
        invalidateOld: AlarmCoreEntity?,
    ) {
        // STAGED не может звонить: при доставке до активации приёмник отклонит.
        insertStrict(staged)
        upsertCore(core)
        if (invalidateOld != null) {
            upsertCore(invalidateOld)
        }
    }

    @Upsert
    abstract suspend fun upsertCore(alarm: AlarmCoreEntity)

    @Upsert
    abstract suspend fun upsertEvent(event: AlarmEventEntity)
}
