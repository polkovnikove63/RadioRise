package app.radiorise.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.radiorise.data.weather.WeatherNow
import app.radiorise.di.AppContainer
import app.radiorise.ui.theme.cardBorder
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Fallback, когда разрешение есть, а фикс получить не удалось. */
private val FALLBACK_MOSCOW = 55.7522 to 37.6156

/** Период авто-обновления погоды, пока экран «Будильники» открыт. */
private const val REFRESH_PERIOD_MS = 15L * 60_000

/**
 * Компактная карточка погоды на «Будильниках» (стиль SleepCountdownCard, но одна строка).
 * Геолокация: только COARSE; runtime-запрос — при первом входе на экран (не на старте
 * приложения). Отказ в разрешении → карточка скрывается; разрешение есть, а фикса нет →
 * Москва. Сетевой сбой → карточка молча не рисуется. Тогл — в настройках («Показывать
 * погоду», default true).
 */
@Composable
fun WeatherSummaryCard(
    container: AppContainer,
    modifier: Modifier = Modifier,
) {
    // null = DataStore ещё не ответил: карточку не рисуем — иначе при выключенном тогле
    // она мелькала бы кадром до первой эмиссии (cold start).
    val showWeather by container.settingsRepository.settings
        .map { it.showWeather }
        .collectAsStateWithLifecycle(initialValue = null)
    if (showWeather != true) return

    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    // Один запрос за жизнь composition: повторный deny не спамит диалогом.
    // Saveable: при повороте экрана после отказа не спрашиваем заново.
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { ok -> granted = ok }
    LaunchedEffect(Unit) {
        if (!granted && !asked) {
            asked = true
            launcher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }

    var weather by remember { mutableStateOf<WeatherNow?>(null) }
    var cityLabel by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(granted) {
        // Отказ в разрешении — блок скрывается (weather остаётся null).
        if (!granted) return@LaunchedEffect
        // Binder-вызов — не на main. Порядок важен: сначала погода (основные данные),
        // потом город (косметика) — медленный Geocoder больше не прячет карточку.
        val fix = withContext(Dispatchers.IO) { lastCoarseFix(context) }
        val (lat, lon) = fix ?: FALLBACK_MOSCOW
        weather = container.weatherRepository.current(lat, lon)
        cityLabel = if (fix == null) "Москва" else cityName(context, lat, lon)
        // Авто-обновление раз в 15 мин, пока экран жив. Сбой сети оставляет
        // прежние данные — карточка не мигает и не исчезает.
        while (isActive) {
            delay(REFRESH_PERIOD_MS)
            container.weatherRepository.current(lat, lon, forceRefresh = true)?.let { weather = it }
        }
    }
    val w = weather ?: return

    Card(
        modifier = modifier.fillMaxWidth(),
        border = cardBorder(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Описание рядом текстом — contentDescription не дублируем.
            Icon(
                imageVector = w.icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column {
                Text(
                    "${w.temperatureC}° · ${w.description}",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    cityLabel ?: "Погода сейчас",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Компактная погодная строка для экрана звонка: иконка 24.dp + «1° · Пасмурно»,
 * без карточки и рамки, приглушённым цветом. Недоступна — строка не рисуется.
 *
 * Звонок бывает и ДО unlock (FSI над локскрином), а weatherRepository — CE-only
 * (require(isUnlocked)): без guard'а sticky-restart до unlock уронил бы экран звонка.
 * Разрешение в звонке не запрашиваем: нет — считается Москва.
 */
@Composable
fun RingWeatherLine(
    container: AppContainer,
    modifier: Modifier = Modifier,
) {
    if (!container.isUnlocked) return
    var weather by remember { mutableStateOf<WeatherNow?>(null) }
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        runCatching {
            val fix = lastCoarseFix(context)
            val (lat, lon) = fix ?: FALLBACK_MOSCOW
            container.weatherRepository.current(lat, lon)
        }.getOrNull()?.let { weather = it }
    }
    val w = weather ?: return

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = w.icon,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "${w.temperatureC}° · ${w.description}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Последний известный COARSE-фикс: NETWORK → GPS → PASSIVE, побеждает самый свежий.
 *  Фиксы старше MAX_FIX_AGE_MS отбрасываются — по ним город/погода были бы враньём. */
@SuppressLint("MissingPermission")
private fun lastCoarseFix(context: Context): Pair<Double, Double>? {
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    var best: Location? = null
    for (name in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
        val fix = runCatching { lm.getLastKnownLocation(name) }.getOrNull() ?: continue
        val ageNanos = SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos
        if (ageNanos < 0 || ageNanos > MAX_FIX_AGE_NANOS) continue
        if (best == null || fix.time > best.time) best = fix
    }
    return best?.let { it.latitude to it.longitude }
}

private const val MAX_FIX_AGE_NANOS = 2L * 3600 * 1_000_000_000 // 2 часа

/**
 * Город по координатам — системный Geocoder, без внешних сервисов и ключей.
 * null при любом сбое (нет бэкенда, сеть, IO) — подпись остаётся «Погода сейчас».
 */
private suspend fun cityName(context: Context, lat: Double, lon: Double): String? =
    // Geocoder ходит в системный бэкенд по сети — строго не main thread.
    withContext(Dispatchers.IO) {
        try {
            @Suppress("DEPRECATION") // sync-версия: minSdk 26, listener-вариант только с API 33
            Geocoder(context, Locale.getDefault()).getFromLocation(lat, lon, 1)
                ?.firstOrNull()
                ?.let { it.locality ?: it.subAdminArea ?: it.adminArea }
        } catch (e: IOException) {
            // Нет GMS-бэкенда (например, GrapheneOS) — остаётся «Погода сейчас».
            Log.w("Weather", "Geocoder failed, using generic label", e)
            null
        } catch (e: Exception) {
            Log.w("Weather", "Geocoder failed, using generic label", e)
            null
        }
    }
