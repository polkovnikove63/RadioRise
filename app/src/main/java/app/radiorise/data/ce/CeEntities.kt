package app.radiorise.data.ce

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey

/**
 * Детали будильника — CE. Подготавливаются ПЕРВЫМИ, активация новой revision в DE — второй.
 * Отсутствие detail для будильника = безопасный локальный сигнал (раздел 9.3).
 */
@Entity(tableName = "alarm_detail", indices = [Index(value = ["alarmId"], unique = true)])
data class AlarmDetailEntity(
    @PrimaryKey val id: String,
    val alarmId: String,
    val revision: Long,
    val label: String?,
    val soundType: String,
    val stationId: String?,
    val stationNameSnapshot: String?,
    val streamUrlSnapshot: String?,
)

/** Станция каталога/пользовательская — CE. */
@Entity(tableName = "station", indices = [Index(value = ["externalUuid"], unique = false)])
data class StationEntity(
    @PrimaryKey val id: String,
    val externalUuid: String?,
    val source: String,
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

/** Кэш последней успешной выдачи каталога: TTL 24 ч, stale допустим офлайн (раздел 06). */
@Entity(tableName = "catalog_cache")
data class CatalogCacheEntity(
    @PrimaryKey val queryKey: String,
    val responseJson: String,
    val fetchedAtMs: Long,
)
