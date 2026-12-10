package app.radiorise.data.de

import androidx.room3.Database
import androidx.room3.RoomDatabase

/**
 * DE-база — единственный канонический источник enabled/revision/событий/активной сессии.
 * Создаётся в device-protected context с самого P02.
 */
@Database(
    entities = [
        AlarmCoreEntity::class,
        AlarmEventEntity::class,
        RingSessionEntity::class,
        SessionParticipantEntity::class,
        GroupMembershipEntity::class,
        DeliveryHistoryEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class AlarmDeDatabase : RoomDatabase() {
    abstract fun alarmCoreDao(): AlarmCoreDao
    abstract fun alarmEventDao(): AlarmEventDao
    abstract fun ringSessionDao(): RingSessionDao
    abstract fun participantDao(): ParticipantDao
    abstract fun groupMembershipDao(): GroupMembershipDao
    abstract fun deliveryHistoryDao(): DeliveryHistoryDao
    abstract fun schedulingDao(): SchedulingDao

    companion object {
        const val NAME = "radiorise_de.db"
    }
}
