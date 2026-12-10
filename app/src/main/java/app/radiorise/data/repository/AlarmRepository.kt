package app.radiorise.data.repository

import app.radiorise.alarm.schedule.SchedulingActor
import app.radiorise.core.model.AlarmCore
import app.radiorise.core.model.AlarmDetail
import app.radiorise.core.model.RingSession
import app.radiorise.core.model.SessionParticipant
import app.radiorise.data.ce.AlarmDetailDao
import app.radiorise.data.de.AlarmCoreDao
import app.radiorise.data.de.AlarmEventDao
import app.radiorise.data.de.RingSessionDao
import app.radiorise.data.de.ParticipantDao
import app.radiorise.data.repository.Mappers.toDomain
import app.radiorise.data.repository.Mappers.toEntity
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Фасад репозитория (контракты 9.4). UI не хранит фактическое расписание;
 * фактическое состояние — только DE + getNextAlarmClock.
 *
 * CE detaildao резолвится лениво через провайдер: до unlock (Direct Boot claim,
 * reconcile) доступны только DE-операции — это нормальный режим, а не ошибка.
 */
class AlarmRepository(
    private val coreDao: AlarmCoreDao,
    private val eventDao: AlarmEventDao,
    private val sessionDao: RingSessionDao,
    private val participantDao: ParticipantDao,
    private val detailDaoProvider: () -> AlarmDetailDao?,
    private val actor: SchedulingActor,
) {
    fun observeAlarms(): Flow<List<AlarmCore>> =
        coreDao.observeAll().map { list -> list.map { it.toDomain() } }

    /** Ближайший запланированный snooze (wall epoch) — для баннера на списке будильников. */
    fun observeNextSnoozeWallMs(): Flow<Long?> =
        eventDao.observeFutureSnooze().map { list ->
            list.minByOrNull { it.scheduledWallMs }?.scheduledWallMs
        }

    suspend fun alarmById(id: String): AlarmCore? = coreDao.byId(id)?.toDomain()

    suspend fun detailOf(alarmId: String, expectedRevision: Long? = null): AlarmDetail? {
        val detail = detailDaoProvider()?.byAlarm(alarmId)?.toDomain() ?: return null
        if (expectedRevision != null && detail.revision != expectedRevision) return null
        return detail
    }

    /**
     * Сохранение через 07.2: CE detail готовится первым (matching revision),
     * затем STAGED + register + commit. Старый активный вариант остаётся при ошибке.
     */
    suspend fun saveDraftAndSchedule(
        candidate: AlarmCore,
        detail: AlarmDetail?,
    ): SchedulingActor.SaveResult {
        val previous = coreDao.byId(candidate.id)?.toDomain()
        val nextRevision = (previous?.revision ?: 0) + 1
        // CE ДО активации DE (7.2): при успешной регистрации detail уже с нужной ревизией.
        val previousDetail = if (detail != null) detailDaoProvider()?.byAlarm(candidate.id) else null
        if (detail != null) {
            detailDaoProvider()?.upsert(
                detail.copy(alarmId = candidate.id, revision = nextRevision).toEntity(candidate.id)
            )
        }
        return actor.saveAlarm(
            // Ревизию назначает актор; сюда приходит черновик.
            candidate = candidate.copy(revision = 0),
            detail = detail,
            previous = previous,
        ).also { result ->
            when (result) {
                is SchedulingActor.SaveResult.Success -> cleanupOrphanDetails()
                else -> {
                    // Откат CE к прежнему detail, если регистрация не удалась.
                    val dao = detailDaoProvider()
                    if (dao != null && detail != null) {
                        if (previousDetail != null) dao.upsert(previousDetail)
                        else dao.delete(candidate.id)
                    }
                }
            }
        }
    }

    suspend fun toggle(alarmId: String, enabled: Boolean) = actor.toggle(alarmId, enabled)

    suspend fun delete(alarmId: String) {
        actor.deleteAlarm(alarmId)
        detailDaoProvider()?.delete(alarmId)
        cleanupOrphanDetails()
    }

    suspend fun duplicate(alarmId: String): SchedulingActor.SaveResult? {
        val source = coreDao.byId(alarmId)?.toDomain() ?: return null
        val detail = detailOf(alarmId)
        val copy = source.copy(id = UUID.randomUUID().toString(), enabled = false)
        return saveDraftAndSchedule(copy, detail)
    }

    suspend fun scheduleNextRegular(alarmId: String, revision: Long) =
        actor.scheduleNextRegular(alarmId, revision)

    /** Ручная отмена активного snooze (кнопка на баннере «Отложено»). true — отменён. */
    suspend fun cancelActiveSnooze(): Boolean = actor.cancelActiveSnooze()

    suspend fun reconcile(reason: String): Int = actor.reconcile(reason)

    /** UI-наблюдение активной сессии: участники грузятся отдельно (participantsOf) — map обязан быть чистым. */
    fun observeSession(): Flow<RingSession?> =
        sessionDao.observeActive().map { it?.toDomain(emptyList()) }

    suspend fun activeSession(): RingSession? =
        sessionDao.activeSameBootCurrent()?.let { e ->
            e.toDomain(participantDao.forSession(e.sessionId).map { it.toDomain() })
        }

    suspend fun participantsOf(sessionId: String): List<SessionParticipant> =
        participantDao.forSession(sessionId).map { it.toDomain() }

    /** Orphan CE details: без совпадающего core — удаляются после commit (9.3). */
    private suspend fun cleanupOrphanDetails() {
        val detailDao = detailDaoProvider() ?: return
        val ids = coreDao.allEnabled().map { it.id }.toSet() +
                coreDao.observeAllOnce().map { it.id }.toSet()
        detailDao.all().filter { it.alarmId !in ids }.forEach { detailDao.delete(it.alarmId) }
    }
}
