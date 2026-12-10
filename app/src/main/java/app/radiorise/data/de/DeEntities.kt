package app.radiorise.data.de

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey

/**
 * Ядро будильника — DE. Без station label/url: отсутствие detail в CE = локальный сигнал.
 */
@Entity(tableName = "alarm_core")
data class AlarmCoreEntity(
    @PrimaryKey val id: String,
    val revision: Long,
    val hour: Int,
    val minute: Int,
    val repeatMask: Int,
    val oneShotEpochDay: Long?,
    val enabled: Boolean,
    val localSoundId: String,
    val fallbackSoundId: String,
    val rampEnabled: Boolean,
    val startPercent: Int,
    val targetPercent: Int,
    val durationSeconds: Int,
    val curve: String,
    val snoozeMinutes: Int,
    val autoStopMinutes: Int,
    val vibration: Boolean,
    val lastDeliveredEpochDay: Long?,
    val lastDeliveredRevision: Long?,
)

/**
 * Событие расписания. Индекс (time/status); eventId — immutable identity.
 * Уникальность текущего активного REGULAR на будильник проверяется транзакционно в DAO.
 */
@Entity(
    tableName = "alarm_event",
    indices = [
        Index(value = ["scheduledWallMs", "status"]),
        Index(value = ["alarmId", "status"]),
    ],
)
data class AlarmEventEntity(
    @PrimaryKey val eventId: String,
    val kind: String,
    val alarmId: String?,
    val revision: Long,
    val scheduledWallMs: Long,
    val scheduledElapsedMs: Long?,
    val bootMarker: String?,
    val localEpochDay: Long,
    val status: String,
    val errorCode: String?,
)

/** Durable сессия звонка (7.4). Хранится ДО старта воспроизведения. */
@Entity(tableName = "ring_session")
data class RingSessionEntity(
    @PrimaryKey val sessionId: String,
    val phase: String,
    val participantsJson: String,
    val receivedWallMs: Long,
    val startedElapsedMs: Long,
    val bootMarker: String,
    val deadlineElapsedMs: Long,
    val checkpointAudibleMs: Long?,
    val checkpointGain: Double?,
    val activeGeneration: Int,
    val recoveryAttempts: Int,
    val lastHeartbeatWallMs: Long,
    val terminalReason: String?,
    val audioSource: String?,
    val firstAudioObservedAtWallMs: Long?,
    val deliveryDelayMs: Long?,
)

/** Участник объединённой сессии: один snooze event на группу. */
@Entity(tableName = "session_participant", indices = [Index(value = ["sessionId"])])
data class SessionParticipantEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val eventId: String,
    val alarmId: String,
    val revision: Long,
)

/**
 * Членство в snooze-группе: активное membership уникально на будильник (транзакционная проверка).
 */
@Entity(
    tableName = "group_membership",
    indices = [Index(value = ["alarmId"], unique = false)],
)
data class GroupMembershipEntity(
    @PrimaryKey val id: String,
    val groupEventId: String,
    val alarmId: String,
    val revision: Long,
)

/** Ограниченный журнал доставки (раздел 9.3: bounded history). */
@Entity(tableName = "delivery_history")
data class DeliveryHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val eventId: String,
    val alarmId: String?,
    val status: String,
    val wallMs: Long,
    val deliveryDelayMs: Long?,
    val note: String?,
)
