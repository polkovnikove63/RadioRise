package app.radiorise.data.remote

import app.radiorise.core.model.Station
import app.radiorise.core.model.StationSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * Резервный каталог: API российских холдингов (Дача, Love Radio), доступных
 * из РФ без VPN (2026-12: TLS-потоки к radio-browser.info тарпитятся DPI на
 * прямом пути — см. docs/PROGRESS.md, «Итоговый диагноз»). Формат ответа у
 * холдингов общий: {"data":[{title, code, streamUrl, published, ...}]}.
 */
interface LocalCatalogApi {
    @GET("backend/api/v1/{holding}/music-stream/list")
    suspend fun streams(
        @Path("holding") holding: String,
        @Query("pagination[limit]") limit: Int = 500,
    ): LocalCatalogResponse
}

@Serializable
data class LocalCatalogResponse(
    val data: List<LocalCatalogStream> = emptyList(),
)

@Serializable
data class LocalCatalogStream(
    val title: String? = null,
    val code: String? = null,
    val streamUrl: String? = null,
    val published: Boolean = false,
)

/**
 * Клиент локального каталога. Хосты в порядке приоритета; успех хотя бы одного
 * — успех источника. ID с префиксом loc:, externalUuid = null: клики и
 * refresh-by-uuid определены только для каталога 06 (radio-browser) — для
 * локальных станций они пропускаются (06).
 */
open class LocalCatalogSource(
    private val apiFactory: (String) -> LocalCatalogApi,
    private val hosts: List<String> = DEFAULT_HOSTS,
) {
    /** Ok — непустой/отфильтрованный список; null — ни один хост не ответил. */
    open suspend fun fetch(query: String?, offset: Int, limit: Int = 30): List<Station>? {
        val all = mutableListOf<Triple<String, String, String>>() // id, name, url
        var anySuccess = false
        for (baseUrl in hosts) {
            try {
                val response = apiFactory(baseUrl).streams(holding = holdingOf(baseUrl))
                anySuccess = true
                response.data
                    .filter { it.published && !it.code.isNullOrBlank() }
                    .forEach { s ->
                        val url = s.streamUrl?.takeIf { it.length <= HostGuard.MAX_URL_LENGTH }
                            ?.takeIf { HostGuard.checkHttpsUrl(it) is HostGuard.Check.Allowed }
                            ?: return@forEach
                        all += Triple(id(baseUrl, s), s.title.orEmpty().take(120), url)
                    }
            } catch (e: Exception) {
                android.util.Log.d("LocalCatalog", "$baseUrl -> fail: $e")
            }
        }
        if (!anySuccess) return null

        val q = query?.trim()?.lowercase()
        return all.asSequence()
            .filter { q.isNullOrBlank() || it.second.lowercase().contains(q) }
            .drop(offset)
            .take(limit)
            .map { (id, name, url) ->
                Station(
                    id = id,
                    externalUuid = null,
                    source = StationSource.CATALOG,
                    name = name.ifBlank { "—" },
                    url = url,
                    originalUrl = null,
                    favicon = null,
                    countryCode = "RU",
                    tags = null,
                    codec = null,
                    bitrate = null,
                    lastCheckOk = null,
                    checkedAt = null,
                    favorite = false,
                )
            }
            .toList()
    }

    private fun holdingOf(baseUrl: String): String = when {
        "radiodacha" in baseUrl -> "radio-dacha"
        "loveradio" in baseUrl -> "love-radio"
        else -> baseUrl // страховка; все дефолтные хосты выше
    }

    private fun id(baseUrl: String, stream: LocalCatalogStream): String =
        "loc:${stream.code}@${baseUrl.removePrefix("https://www.")}"

    companion object {
        val DEFAULT_HOSTS = listOf(
            "https://www.radiodacha.ru",
            "https://www.loveradio.ru",
        )
    }
}

/** Retrofit-фабрика локального каталога (та же конфигурация Json, что у каталога 06). */
object LocalCatalogFactory {
    fun api(client: okhttp3.OkHttpClient, baseUrl: String): LocalCatalogApi {
        val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(LocalCatalogApi::class.java)
    }
}
