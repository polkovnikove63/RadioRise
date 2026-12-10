package app.radiorise.data.weather

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AcUnit
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Thunderstorm
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material.icons.outlined.WbCloudy
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.GET
import retrofit2.http.Query
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Open-Meteo forecast API: без ключей, только current_weather. */
interface OpenMeteoApi {
    @GET("v1/forecast")
    suspend fun forecast(
        @Query("latitude") latitude: Double,
        @Query("longitude") longitude: Double,
        @Query("current_weather") currentWeather: Boolean = true,
    ): OpenMeteoResponse
}

@Serializable
data class OpenMeteoResponse(
    @SerialName("current_weather") val currentWeather: CurrentWeather? = null,
)

@Serializable
data class CurrentWeather(
    /** °C. */
    val temperature: Double? = null,
    /** WMO weathercode (0 — ясно, 3 — пасмурно, 61 — дождь, ...). */
    val weathercode: Int? = null,
    @SerialName("is_day") val isDay: Int? = null,
)

/** Снимок погоды для карточки: температура целыми, описание и иконка по WMO-коду. */
data class WeatherNow(
    val temperatureC: Int,
    val description: String,
    val icon: ImageVector,
    val isDay: Boolean,
)

/** WMO weathercode → русское описание; неизвестный код → null (карточка скрывается). */
internal fun wmoLabel(code: Int): String? = when (code) {
    0 -> "Ясно"
    1, 2 -> "Малооблачно"
    3 -> "Пасмурно"
    45, 48 -> "Туман"
    51, 53, 55 -> "Морось"
    56, 57 -> "Ледяная морось"
    61, 63, 65 -> "Дождь"
    66, 67 -> "Ледяной дождь"
    71, 73, 75 -> "Снег"
    77 -> "Снежные зёрна"
    80, 81, 82 -> "Ливень"
    85, 86 -> "Снегопад"
    95, 96, 99 -> "Гроза"
    else -> null
}

/**
 * WMO weathercode → плоская иконка (Icons.Outlined, material-icons-extended).
 * Ночь для ясного неба — DarkMode; неизвестный код — Cloud как заглушка.
 */
internal fun wmoIcon(code: Int, isDay: Boolean): ImageVector = when (code) {
    0 -> if (isDay) Icons.Outlined.WbSunny else Icons.Outlined.DarkMode
    1, 2 -> Icons.Outlined.WbCloudy
    45, 48 -> Icons.Outlined.BlurOn
    51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82 -> Icons.Outlined.WaterDrop
    71, 73, 75, 77, 85, 86 -> Icons.Outlined.AcUnit
    95, 96, 99 -> Icons.Outlined.Thunderstorm
    else -> Icons.Outlined.Cloud
}

/**
 * Погода для карточки на «Будильниках». In-memory кэш 45 минут — экран пересобирается
 * часто, а Open-Meteo и так не даёт быстрее чем поминутно. Любой сбой сети → null,
 * карточка просто не рисуется (UI не показывает ошибок).
 */
class WeatherRepository(private val api: OpenMeteoApi) {

    /** Ключ округляется до 0.1° (~11 км) — меньше точности COARSE. */
    private data class CacheKey(val lat: Int, val lon: Int)

    private data class Entry(val fetchedAtMs: Long, val weather: WeatherNow)

    @Volatile
    private var cache: Pair<CacheKey, Entry>? = null

    suspend fun current(lat: Double, lon: Double, forceRefresh: Boolean = false): WeatherNow? {
        val key = CacheKey((lat * 10).roundToInt(), (lon * 10).roundToInt())
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cache?.let { (k, e) ->
                if (k == key && now - e.fetchedAtMs < CACHE_TTL_MS) return e.weather
            }
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                val cw = api.forecast(key.lat / 10.0, key.lon / 10.0).currentWeather
                    ?: return@withContext null
                val isDay = cw.isDay != 0
                val code = cw.weathercode ?: return@withContext null
                WeatherNow(
                    temperatureC = (cw.temperature ?: return@withContext null).roundToInt(),
                    description = wmoLabel(code) ?: return@withContext null,
                    icon = wmoIcon(code, isDay),
                    isDay = isDay,
                )
            }.getOrNull()
        }?.also { w -> cache = key to Entry(now, w) }
    }

    companion object {
        private const val CACHE_TTL_MS = 45 * 60 * 1000L
    }
}

/** Фабрика по образцу NetworkFactory.radioBrowserApi; OkHttp-клиент общий с каталогом. */
object OpenMeteoFactory {

    fun api(client: OkHttpClient): OpenMeteoApi {
        val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
        return Retrofit.Builder()
            .baseUrl("https://api.open-meteo.com/")
            .client(
                client.newBuilder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .callTimeout(12, TimeUnit.SECONDS)
                    .build(),
            )
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(OpenMeteoApi::class.java)
    }
}
