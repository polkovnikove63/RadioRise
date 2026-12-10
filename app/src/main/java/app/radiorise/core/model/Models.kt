package app.radiorise.core.model

import kotlinx.serialization.Serializable

/** Кривая нарастания. GENTLE (p²) — по умолчанию; см. раздел 05 ТЗ. */
enum class RampCurve { GENTLE, LINEAR, SMOOTH }

/** Тип звука: радио или локальный сигнал. DE хранит только флаг локального безопасного поведения. */
enum class SoundType { RADIO, LOCAL }

/** Источник станции. Собственные станции получают локальный UUID. */
enum class StationSource { CATALOG, CUSTOM }

/** Виды событий расписания. RECOVERY — единственный условный guard-ивент (раздел 7.4). */
enum class EventKind { REGULAR, SNOOZE_GROUP, TEST, RECOVERY }

/**
 * Статусы события. STAGED не может звонить; PENDING_SCHEDULE ждёт регистрации;
 * CLAIMED — durable claim при доставке; DELIVERED — финализировано.
 */
enum class EventStatus {
    STAGED, PENDING_SCHEDULE, SCHEDULED, CLAIMED, DELIVERED, MISSED, CANCELED, ERROR
}

/** Фаза живой сессии звонка. Terminal: STOPPED/SNOOZED/AUTO_STOPPED/FAILED/MISSED. */
enum class SessionPhase { STARTING, RINGING, PAUSED, TERMINAL }

enum class TerminalReason { STOPPED, SNOOZED, AUTO_STOPPED, FAILED, MISSED }

/** Источник текущего аудио. */
enum class AudioSource { LOCAL, RADIO }

/** Тестовый профиль проверки будильника (04.6): 10→30% за 15 с, автостоп 30 с, без snooze. */
object TestProfile {
    const val START_PERCENT = 10
    const val TARGET_PERCENT = 30
    const val DURATION_SECONDS = 15
    const val AUTO_STOP_SECONDS = 30
}

/**
 * Ядро будильника — канонический источник истины, хранится в device-protected Room (DE).
 * БЕЗ метки станции и URL: их отсутствие всегда означает безопасный локальный сигнал.
 */
data class AlarmCore(
    val id: String,
    val revision: Long,
    val hour: Int,
    val minute: Int,
    /** Битовая маска Пн..Вс (bit0..bit6). 0 = однократный запуск в oneShotLocalDate. */
    val repeatMask: Int,
    /** Epoch day однократного запуска (null для повторов). */
    val oneShotEpochDay: Long?,
    val enabled: Boolean,
    val localSoundId: String,
    val fallbackSoundId: String,
    val rampEnabled: Boolean,
    val startPercent: Int,
    val targetPercent: Int,
    /** 15..1800 сек; 0 = OFF (немедленная целевая громкость), прошлую длительность храним. */
    val durationSeconds: Int,
    val curve: RampCurve,
    val snoozeMinutes: Int,
    val autoStopMinutes: Int,
    val vibration: Boolean,
    val lastDeliveredEpochDay: Long?,
    val lastDeliveredRevision: Long?,
) {
    val effectiveDurationSeconds: Int get() = if (rampEnabled) durationSeconds else 0

    /** Минимальный автостоп: ramp + 60 с запаса; при OFF — 60 с. Раздел 05. */
    val minAutoStopMinutes: Int
        get() = ((effectiveDurationSeconds + 60) + 59) / 60

    val isRepeat: Boolean get() = repeatMask != 0

    init {
        require(hour in 0..23) { "hour" }
        require(minute in 0..59) { "minute" }
        require(startPercent in 0..100) { "startPercent" }
        require(targetPercent in 1..100) { "targetPercent" }
        require(startPercent <= targetPercent) { "start>target" }
        require(durationSeconds == 0 || durationSeconds in MIN_RAMP_SECONDS..MAX_RAMP_SECONDS) { "durationSeconds" }
        require(autoStopMinutes in MIN_AUTO_STOP..MAX_AUTO_STOP) { "autoStopMinutes" }
        require(snoozeMinutes in MIN_SNOOZE..MAX_SNOOZE) { "snoozeMinutes" }
        require(repeatMask in 0..0b0111_1111) { "repeatMask" }
    }

    companion object {
        const val MIN_RAMP_SECONDS = 15
        const val MAX_RAMP_SECONDS = 1800
        const val MIN_SNOOZE = 1
        const val MAX_SNOOZE = 30
        const val MIN_AUTO_STOP = 1
        const val MAX_AUTO_STOP = 120
        const val DEFAULT_START_PERCENT = 15
        const val DEFAULT_TARGET_PERCENT = 80
        const val DEFAULT_DURATION_SECONDS = 300
        const val DEFAULT_AUTO_STOP_MINUTES = 45
        const val DEFAULT_SNOOZE_MINUTES = 5
        const val MIN_LEAD_TIME_SECONDS = 10
    }
}

/**
 * Детали будильника — credential-protected (CE), подготавливаются ДО активации новой revision в DE.
 */
data class AlarmDetail(
    val alarmId: String,
    val revision: Long,
    val label: String?,
    val soundType: SoundType,
    val stationId: String?,
    val stationNameSnapshot: String?,
    val streamUrlSnapshot: String?,
) {
    init {
        require(label == null || label.length <= 60) { "label>60" }
    }
}

/**
 * Событие расписания (DE). Неизменяемая идентичность: eventId + immutable Intent.data.
 * При регистрации того же eventId — те же intent identity.
 */
data class AlarmEvent(
    val eventId: String,
    val kind: EventKind,
    val alarmId: String?,
    val revision: Long,
    /** Плановое wall-clock время (epoch ms) — для setAlarmClock. */
    val scheduledWallMs: Long,
    /** Для snooze: monotonic deadline текущей загрузки (elapsedRealtime), иначе null. */
    val scheduledElapsedMs: Long?,
    val bootMarker: String?,
    /** Epoch day локальной даты запуска. */
    val localEpochDay: Long,
    val status: EventStatus,
    val errorCode: String?,
)

/**
 * Durable RingSession (раздел 7.4). Сначала сохраняется в DE, затем начинается воспроизведение.
 */
data class RingSession(
    val sessionId: String,
    val participants: List<SessionParticipant>,
    val phase: SessionPhase,
    val receivedWallMs: Long,
    val startedElapsedMs: Long,
    val bootMarker: String,
    /** elapsedRealtime-дедлайн автостопа. */
    val deadlineElapsedMs: Long,
    val checkpointAudibleMs: Long?,
    val checkpointGain: Double?,
    val activeGeneration: Int,
    val recoveryAttempts: Int,
    val lastHeartbeatWallMs: Long,
    val terminalReason: TerminalReason?,
    val audioSource: AudioSource?,
    val firstAudioObservedAtWallMs: Long?,
    val deliveryDelayMs: Long?,
)

@Serializable
data class SessionParticipant(
    val sessionId: String,
    val eventId: String,
    val alarmId: String,
    val revision: Long,
)

/** Станция — CE (credential-protected). Кэш каталога ограничен. */
data class Station(
    val id: String,
    val externalUuid: String?,
    val source: StationSource,
    val name: String,
    val url: String,
    val originalUrl: String?,
    val favicon: String?,
    val countryCode: String?,
    val tags: String?,
    val codec: String?,
    val bitrate: Int?,
    val lastCheckOk: Boolean?,
    val checkedAt: Long?,
    val favorite: Boolean,
)

/** Результат доставки события приёмником. */
sealed interface DeliveryDecision {
    data class Claimed(val session: RingSession) : DeliveryDecision
    data object Duplicate : DeliveryDecision
    data object Stale : DeliveryDecision
    data object Missed : DeliveryDecision
    data object NotAllowed : DeliveryDecision
}

/**
 * Окна доставки (раздел 7.3): поздно — MISSED; слишком рано (старый PI после
 * сдвига wall в DE) — не играть, вернуть SCHEDULED.
 */
object DeliveryPolicy {
    const val LATE_DELIVERY_WINDOW_MINUTES = 15L
    /** Допуск ранней доставки (OS jitter / setAlarmClock). Больше — stale PI. */
    const val EARLY_DELIVERY_TOLERANCE_MS = 60_000L
}
