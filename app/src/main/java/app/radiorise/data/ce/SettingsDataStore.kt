package app.radiorise.data.ce

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.radiorise.core.model.RampCurve
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Тема: системная/светлая/тёмная (04.6). */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Стартовая вкладка при холодном запуске (итерация 3). */
enum class StartTab { ALARMS, RADIO }

/** Разбор ключа DataStore; битое/пустое значение → ALARMS (безопасный дефолт). */
fun parseStartTab(raw: String?): StartTab =
    raw?.let { runCatching { StartTab.valueOf(it) }.getOrNull() } ?: StartTab.ALARMS

/** UI-настройки и дефолты — CE Preferences DataStore. Критическое расписание живёт в DE Room. */
data class UiSettings(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val dynamicColors: Boolean = false,
    val defaultStartPercent: Int = 15,
    val defaultTargetPercent: Int = 80,
    val defaultDurationSeconds: Int = 300,
    val defaultCurve: RampCurve = RampCurve.GENTLE,
    val defaultSnoozeMinutes: Int = 5,
    val defaultAutoStopMinutes: Int = 45,
    val defaultVibration: Boolean = true,
    val defaultFallbackSoundId: String = "gentle_alarm",
    val selectedCountryCode: String? = null,
    val onboardingDone: Boolean = false,
    /** Карточка погоды на «Будильниках» (по умолчанию показывается). */
    val showWeather: Boolean = true,
    /** Строка поиска на «Радио» (по умолчанию показывается; выключение — больше места списку). */
    val showSearch: Boolean = true,
    /** Скрывать панель навигации, когда играет радио (удобно за рулём и на планшетах). */
    val autoHideNavBar: Boolean = false,
    /** ID последней запущенной станции — «Недавно играло» и полный плеер (итерация 2). */
    val lastPlayedStationId: String? = null,
    /** Какую вкладку открывать при запуске (машина → RADIO). */
    val startTab: StartTab = StartTab.ALARMS,
)

class SettingsRepository(private val dataStore: DataStore<Preferences>) {

    private object Keys {
        val THEME = stringPreferencesKey("theme_mode")
        val DYNAMIC = booleanPreferencesKey("dynamic_colors")
        val DEF_START = intPreferencesKey("default_start_percent")
        val DEF_TARGET = intPreferencesKey("default_target_percent")
        val DEF_DURATION = intPreferencesKey("default_duration_seconds")
        val DEF_CURVE = stringPreferencesKey("default_curve")
        val DEF_SNOOZE = intPreferencesKey("default_snooze_minutes")
        val DEF_AUTOSTOP = intPreferencesKey("default_autostop_minutes")
        val DEF_VIBRATION = booleanPreferencesKey("default_vibration")
        val DEF_FALLBACK = stringPreferencesKey("default_fallback_sound")
        val COUNTRY = stringPreferencesKey("selected_country")
        val ONBOARDING = booleanPreferencesKey("onboarding_done")
        val SHOW_WEATHER = booleanPreferencesKey("show_weather")
        val SHOW_SEARCH = booleanPreferencesKey("show_search")
        val AUTO_HIDE_NAV = booleanPreferencesKey("auto_hide_nav_bar")
        val LAST_STATION = stringPreferencesKey("last_played_station_id")
        val START_TAB = stringPreferencesKey("start_tab")

        /**
         * Сеяние bundled-станций при первом запуске — вне UiSettings:
         * updateDefaults/update переписывают все ключи UiSettings целиком,
         * системный флаг не должен зависеть от их полноты.
         */
        val SEEDED = booleanPreferencesKey("default_stations_seeded")
    }

    val settings: Flow<UiSettings> = dataStore.data.map { p ->
        UiSettings(
            themeMode = p[Keys.THEME]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
                ?: ThemeMode.DARK,
            dynamicColors = p[Keys.DYNAMIC] ?: false,
            defaultStartPercent = p[Keys.DEF_START] ?: 15,
            defaultTargetPercent = p[Keys.DEF_TARGET] ?: 80,
            defaultDurationSeconds = p[Keys.DEF_DURATION] ?: 300,
            defaultCurve = p[Keys.DEF_CURVE]?.let { runCatching { RampCurve.valueOf(it) }.getOrNull() }
                ?: RampCurve.GENTLE,
            defaultSnoozeMinutes = p[Keys.DEF_SNOOZE] ?: 5,
            defaultAutoStopMinutes = p[Keys.DEF_AUTOSTOP] ?: 45,
            defaultVibration = p[Keys.DEF_VIBRATION] ?: true,
            defaultFallbackSoundId = p[Keys.DEF_FALLBACK] ?: "gentle_alarm",
            selectedCountryCode = p[Keys.COUNTRY],
            onboardingDone = p[Keys.ONBOARDING] ?: false,
            showWeather = p[Keys.SHOW_WEATHER] ?: true,
            showSearch = p[Keys.SHOW_SEARCH] ?: true,
            autoHideNavBar = p[Keys.AUTO_HIDE_NAV] ?: false,
            lastPlayedStationId = p[Keys.LAST_STATION],
            startTab = parseStartTab(p[Keys.START_TAB]),
        )
    }

    /**
     * Последняя проигранная станция — пишется плеером при старте воспроизведения.
     * Сознательно НЕ входит в updateDefaults/update: их edit{} затирает только
     * перечисленные в них ключи, а это поле меняется из плеера, не из настроек, —
     * так смена темы/дефолтов не может затереть «Недавно играло».
     */
    suspend fun setLastPlayedStationId(id: String?) {
        dataStore.edit { p ->
            if (id == null) p.remove(Keys.LAST_STATION) else p[Keys.LAST_STATION] = id
        }
    }

    /** Изменение дефолтов действует на новые будильники, старые не переписывает молча (04.6). */
    suspend fun updateDefaults(newDefaults: UiSettings) {
        dataStore.edit { p ->
            p[Keys.THEME] = newDefaults.themeMode.name
            p[Keys.DYNAMIC] = newDefaults.dynamicColors
            p[Keys.DEF_START] = newDefaults.defaultStartPercent
            p[Keys.DEF_TARGET] = newDefaults.defaultTargetPercent
            p[Keys.DEF_DURATION] = newDefaults.defaultDurationSeconds
            p[Keys.DEF_CURVE] = newDefaults.defaultCurve.name
            p[Keys.DEF_SNOOZE] = newDefaults.defaultSnoozeMinutes
            p[Keys.DEF_AUTOSTOP] = newDefaults.defaultAutoStopMinutes
            p[Keys.DEF_VIBRATION] = newDefaults.defaultVibration
            p[Keys.DEF_FALLBACK] = newDefaults.defaultFallbackSoundId
            newDefaults.selectedCountryCode?.let { p[Keys.COUNTRY] = it }
            p[Keys.ONBOARDING] = newDefaults.onboardingDone
            p[Keys.SHOW_WEATHER] = newDefaults.showWeather
            p[Keys.SHOW_SEARCH] = newDefaults.showSearch
            p[Keys.AUTO_HIDE_NAV] = newDefaults.autoHideNavBar
            p[Keys.START_TAB] = newDefaults.startTab.name
        }
    }

    /** Сеяние default-станций выполняется один раз за жизнь установки (cold start). */
    val defaultStationsSeeded: Flow<Boolean> = dataStore.data.map { p -> p[Keys.SEEDED] ?: false }

    suspend fun isDefaultStationsSeeded(): Boolean = dataStore.data.first()[Keys.SEEDED] ?: false

    suspend fun markDefaultStationsSeeded() {
        dataStore.edit { p -> p[Keys.SEEDED] = true }
    }

    /**
     * Атомарный read-modify-write: transform применяется ВНУТРИ edit к текущему
     * снимку preferences — параллельные писатели не затирают изменения друг друга.
     */
    suspend fun update(transform: (UiSettings) -> UiSettings) {
        dataStore.edit { p ->
            val current = UiSettings(
                themeMode = p[Keys.THEME]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
                    ?: ThemeMode.DARK,
                dynamicColors = p[Keys.DYNAMIC] ?: false,
                defaultStartPercent = p[Keys.DEF_START] ?: 15,
                defaultTargetPercent = p[Keys.DEF_TARGET] ?: 80,
                defaultDurationSeconds = p[Keys.DEF_DURATION] ?: 300,
                defaultCurve = p[Keys.DEF_CURVE]?.let { runCatching { RampCurve.valueOf(it) }.getOrNull() }
                    ?: RampCurve.GENTLE,
                defaultSnoozeMinutes = p[Keys.DEF_SNOOZE] ?: 5,
                defaultAutoStopMinutes = p[Keys.DEF_AUTOSTOP] ?: 45,
                defaultVibration = p[Keys.DEF_VIBRATION] ?: true,
                defaultFallbackSoundId = p[Keys.DEF_FALLBACK] ?: "gentle_alarm",
                selectedCountryCode = p[Keys.COUNTRY],
                onboardingDone = p[Keys.ONBOARDING] ?: false,
                showWeather = p[Keys.SHOW_WEATHER] ?: true,
                showSearch = p[Keys.SHOW_SEARCH] ?: true,
                autoHideNavBar = p[Keys.AUTO_HIDE_NAV] ?: false,
                startTab = parseStartTab(p[Keys.START_TAB]),
            )
            val newDefaults = transform(current)
            p[Keys.THEME] = newDefaults.themeMode.name
            p[Keys.DYNAMIC] = newDefaults.dynamicColors
            p[Keys.DEF_START] = newDefaults.defaultStartPercent
            p[Keys.DEF_TARGET] = newDefaults.defaultTargetPercent
            p[Keys.DEF_DURATION] = newDefaults.defaultDurationSeconds
            p[Keys.DEF_CURVE] = newDefaults.defaultCurve.name
            p[Keys.DEF_SNOOZE] = newDefaults.defaultSnoozeMinutes
            p[Keys.DEF_AUTOSTOP] = newDefaults.defaultAutoStopMinutes
            p[Keys.DEF_VIBRATION] = newDefaults.defaultVibration
            p[Keys.DEF_FALLBACK] = newDefaults.defaultFallbackSoundId
            newDefaults.selectedCountryCode?.let { p[Keys.COUNTRY] = it }
            p[Keys.ONBOARDING] = newDefaults.onboardingDone
            p[Keys.SHOW_WEATHER] = newDefaults.showWeather
            p[Keys.SHOW_SEARCH] = newDefaults.showSearch
            p[Keys.AUTO_HIDE_NAV] = newDefaults.autoHideNavBar
            p[Keys.START_TAB] = newDefaults.startTab.name
        }
    }
}
