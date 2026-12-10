package app.radiorise.data.repository

import app.radiorise.core.model.AlarmCore
import app.radiorise.core.model.AlarmDetail
import app.radiorise.core.model.AlarmEvent
import app.radiorise.core.model.EventKind
import app.radiorise.core.model.EventStatus
import app.radiorise.core.model.RampCurve
import app.radiorise.core.model.SessionParticipant
import app.radiorise.core.model.SoundType
import app.radiorise.core.model.Station
import app.radiorise.core.model.StationSource
import app.radiorise.data.ce.AlarmDetailEntity
import app.radiorise.data.ce.StationEntity
import app.radiorise.data.de.AlarmCoreEntity
import app.radiorise.data.de.AlarmEventEntity
import app.radiorise.data.de.RingSessionEntity
import app.radiorise.data.de.SessionParticipantEntity

/** Мапперы entity ↔ domain. Станция с url без HTTPS-схемы помечается небезопасной (не воспроизводится в MVP). */
object Mappers {

    fun AlarmCoreEntity.toDomain(): AlarmCore = AlarmCore(
        id = id, revision = revision, hour = hour, minute = minute,
        repeatMask = repeatMask, oneShotEpochDay = oneShotEpochDay, enabled = enabled,
        localSoundId = localSoundId, fallbackSoundId = fallbackSoundId,
        rampEnabled = rampEnabled, startPercent = startPercent, targetPercent = targetPercent,
        durationSeconds = durationSeconds,
        curve = runCatching { RampCurve.valueOf(curve) }.getOrDefault(RampCurve.GENTLE),
        snoozeMinutes = snoozeMinutes, autoStopMinutes = autoStopMinutes, vibration = vibration,
        lastDeliveredEpochDay = lastDeliveredEpochDay, lastDeliveredRevision = lastDeliveredRevision,
    )

    fun AlarmCore.toEntity(): AlarmCoreEntity = AlarmCoreEntity(
        id = id, revision = revision, hour = hour, minute = minute,
        repeatMask = repeatMask, oneShotEpochDay = oneShotEpochDay, enabled = enabled,
        localSoundId = localSoundId, fallbackSoundId = fallbackSoundId,
        rampEnabled = rampEnabled, startPercent = startPercent, targetPercent = targetPercent,
        durationSeconds = durationSeconds, curve = curve.name,
        snoozeMinutes = snoozeMinutes, autoStopMinutes = autoStopMinutes, vibration = vibration,
        lastDeliveredEpochDay = lastDeliveredEpochDay, lastDeliveredRevision = lastDeliveredRevision,
    )

    fun AlarmEventEntity.toDomain(): AlarmEvent {
        // Незнакомое значение из БД (будущая версия/повреждение) не должно ронять Flow:
        // статус форсируется в MISSED — событие гарантированно не пройдёт claim.
        val safeKind = runCatching { EventKind.valueOf(kind) }.getOrDefault(EventKind.REGULAR)
        val safeStatus = runCatching { EventStatus.valueOf(status) }.getOrDefault(EventStatus.MISSED)
        return AlarmEvent(
            eventId = eventId, kind = safeKind, alarmId = alarmId,
            revision = revision, scheduledWallMs = scheduledWallMs,
            scheduledElapsedMs = scheduledElapsedMs, bootMarker = bootMarker,
            localEpochDay = localEpochDay, status = safeStatus, errorCode = errorCode,
        )
    }

    fun AlarmEvent.toEntity(): AlarmEventEntity = AlarmEventEntity(
        eventId = eventId, kind = kind.name, alarmId = alarmId, revision = revision,
        scheduledWallMs = scheduledWallMs, scheduledElapsedMs = scheduledElapsedMs,
        bootMarker = bootMarker, localEpochDay = localEpochDay, status = status.name,
        errorCode = errorCode,
    )

    fun AlarmDetailEntity.toDomain(): AlarmDetail = AlarmDetail(
        alarmId = alarmId, revision = revision, label = label,
        soundType = runCatching { SoundType.valueOf(soundType) }.getOrDefault(SoundType.LOCAL),
        stationId = stationId, stationNameSnapshot = stationNameSnapshot,
        streamUrlSnapshot = streamUrlSnapshot,
    )

    fun AlarmDetail.toEntity(id: String): AlarmDetailEntity = AlarmDetailEntity(
        id = id, alarmId = alarmId, revision = revision, label = label,
        soundType = soundType.name, stationId = stationId,
        stationNameSnapshot = stationNameSnapshot, streamUrlSnapshot = streamUrlSnapshot,
    )

    fun RingSessionEntity.toDomain(participants: List<SessionParticipant>) =
        app.radiorise.core.model.RingSession(
            sessionId = sessionId,
            participants = participants,
            phase = runCatching {
                app.radiorise.core.model.SessionPhase.valueOf(phase)
            }.getOrDefault(app.radiorise.core.model.SessionPhase.TERMINAL),
            receivedWallMs = receivedWallMs,
            startedElapsedMs = startedElapsedMs,
            bootMarker = bootMarker,
            deadlineElapsedMs = deadlineElapsedMs,
            checkpointAudibleMs = checkpointAudibleMs,
            checkpointGain = checkpointGain,
            activeGeneration = activeGeneration,
            recoveryAttempts = recoveryAttempts,
            lastHeartbeatWallMs = lastHeartbeatWallMs,
            terminalReason = terminalReason?.let {
                runCatching { app.radiorise.core.model.TerminalReason.valueOf(it) }.getOrNull()
            },
            audioSource = audioSource?.let {
                runCatching { app.radiorise.core.model.AudioSource.valueOf(it) }.getOrNull()
            },
            firstAudioObservedAtWallMs = firstAudioObservedAtWallMs,
            deliveryDelayMs = deliveryDelayMs,
        )

    fun SessionParticipantEntity.toDomain(): SessionParticipant = SessionParticipant(
        sessionId = sessionId, eventId = eventId, alarmId = alarmId, revision = revision,
    )

    fun StationEntity.toDomain(): Station = Station(
        id = id, externalUuid = externalUuid,
        source = runCatching { StationSource.valueOf(source) }.getOrDefault(StationSource.CATALOG),
        name = name, url = url, originalUrl = originalUrl, favicon = favicon,
        countryCode = correctedCountry(url, countryCode), tags = tags, codec = codec,
        bitrate = normalizeBitrate(bitrate),
        lastCheckOk = lastCheckOk, checkedAt = checkedAt, favorite = favorite,
    )

    fun Station.toEntity(): StationEntity = StationEntity(
        id = id, externalUuid = externalUuid, source = source.name, name = name,
        url = url, originalUrl = originalUrl, favicon = favicon, countryCode = countryCode,
        tags = tags, codec = codec, bitrate = bitrate, lastCheckOk = lastCheckOk,
        checkedAt = checkedAt, favorite = favorite,
    )

    /**
     * Часть записей radio-browser хранит битрейт в битах/с (64000) вместо кбит/с —
     * приводим к kbps для карточки станции. Значения ≤1000 считаем уже кбит/с.
     */
    fun normalizeBitrate(bitrate: Int?): Int? = bitrate?.let { if (it > 1000) it / 1000 else it }

    /**
     * Страна из базы radio-browser у части RU-холдингов неверна (Радио Дача — KZ
     * при потоке на radiodacha.ru): для известных доменов холдингов доверяем
     * потоку, а не записи каталога.
     */
    fun correctedCountry(streamUrl: String?, declared: String?): String? {
        val declaredCc = declared?.takeIf { it.isNotBlank() } ?: return null
        if (declaredCc == "RU") return declaredCc
        val host = streamUrl?.substringAfter("//")?.substringBefore('/')?.lowercase() ?: return declaredCc
        return if (RU_HOLDING_HOSTS.any { host.endsWith(it) }) "RU" else declaredCc
    }

    /** Домены RU-холдингов: их потоки — RU, даже если в каталоге стоит чужая страна. */
    private val RU_HOLDING_HOSTS = listOf(
        "radiodacha.ru",
        "loveradio.ru",
        "hostingradio.ru", // Европа Плюс, Ретро, Наше, Шансон и др.
    )
}
