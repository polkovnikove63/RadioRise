package app.radiorise.data.ce

import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Query
import androidx.room3.RoomDatabase
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface AlarmDetailDao {
    @Query("SELECT * FROM alarm_detail WHERE alarmId = :alarmId AND revision = :revision")
    suspend fun matching(alarmId: String, revision: Long): AlarmDetailEntity?

    @Query("SELECT * FROM alarm_detail WHERE alarmId = :alarmId")
    suspend fun byAlarm(alarmId: String): AlarmDetailEntity?

    @Upsert
    suspend fun upsert(detail: AlarmDetailEntity)

    @Query("DELETE FROM alarm_detail WHERE alarmId = :alarmId")
    suspend fun delete(alarmId: String)

    @Query("SELECT * FROM alarm_detail")
    suspend fun all(): List<AlarmDetailEntity>
}

@Dao
interface StationDao {
    @Query("SELECT * FROM station ORDER BY name")
    fun observeAll(): Flow<List<StationEntity>>

    @Query("SELECT * FROM station WHERE id = :id")
    suspend fun byId(id: String): StationEntity?

    @Query("SELECT * FROM station WHERE favorite = 1")
    suspend fun favorites(): List<StationEntity>

    @Query("UPDATE station SET favorite = :favorite WHERE id = :id")
    suspend fun setFavorite(id: String, favorite: Boolean)

    @Upsert
    suspend fun upsert(station: StationEntity)

    @Upsert
    suspend fun upsertAll(stations: List<StationEntity>)

    @Query("DELETE FROM station WHERE id = :id")
    suspend fun delete(id: String)

    @Query("SELECT COUNT(*) FROM station")
    suspend fun count(): Int

    /** Id уже сохранённых станций — сеяние не перетирает существующие строки. */
    @Query("SELECT id FROM station")
    suspend fun ids(): List<String>
}

@Dao
interface CatalogCacheDao {
    @Query("SELECT * FROM catalog_cache WHERE queryKey = :key")
    suspend fun byKey(key: String): CatalogCacheEntity?

    @Upsert
    suspend fun upsert(entry: CatalogCacheEntity)

    @Query("DELETE FROM catalog_cache WHERE fetchedAtMs < :before")
    suspend fun prune(before: Long)
}

/** CE-база: открывается ТОЛЬКО после unlock (UserManager.isUserUnlocked). */
@Database(
    entities = [AlarmDetailEntity::class, StationEntity::class, CatalogCacheEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class StationCeDatabase : RoomDatabase() {
    abstract fun alarmDetailDao(): AlarmDetailDao
    abstract fun stationDao(): StationDao
    abstract fun catalogCacheDao(): CatalogCacheDao

    companion object {
        const val NAME = "radiorise_ce.db"
    }
}
