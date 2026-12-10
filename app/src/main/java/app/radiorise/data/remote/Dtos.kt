package app.radiorise.data.remote

import kotlinx.serialization.Serializable

/**
 * DTO каталога Radio Browser (раздел 06). Поля могут быть пустыми/неполными.
 * Название станции НЕ используется как ключ идентичности — только stationuuid.
 */
@Serializable
data class StationDto(
    val stationuuid: String? = null,
    val name: String? = null,
    val url: String? = null,
    val url_resolved: String? = null,
    val favicon: String? = null,
    val homepage: String? = null,
    val tags: String? = null,
    val country: String? = null,
    val countrycode: String? = null,
    val language: String? = null,
    val codec: String? = null,
    val bitrate: Int? = null,
    val hls: Int? = null,
    val lastcheckok: Int? = null,
    val lastchecktime_iso8601: String? = null,
    val clickcount: Int? = null,
)

@Serializable
data class CountryDto(
    val name: String? = null,
    val iso_3166_1: String? = null,
    val stationcount: Int? = null,
)

@Serializable
data class TagDto(
    val name: String? = null,
    val stationcount: Int? = null,
)

/** Ошибки сети/каталога: enum вместо произвольных exception в UI (раздел 9.4). */
enum class CatalogError { OFFLINE, SERVER, BAD_RESPONSE, BLOCKED_URL, TIMEOUT }

sealed interface CatalogResult<out T> {
    data class Ok<T>(val value: T, val stale: Boolean = false) : CatalogResult<T>
    data class Err(val error: CatalogError, val cause: Throwable? = null) : CatalogResult<Nothing>
}
