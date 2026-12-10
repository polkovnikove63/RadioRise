package app.radiorise.di

import android.content.Context
import android.os.Build
import android.os.UserManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room3.Room
import androidx.room3.RoomDatabase
import app.radiorise.BuildConfig
import app.radiorise.alarm.playback.AlarmCoordinator
import app.radiorise.alarm.playback.ClaimCoordinator
import app.radiorise.alarm.playback.RingUiState
import app.radiorise.alarm.playback.SessionController
import app.radiorise.alarm.schedule.AndroidAlarmScheduler
import app.radiorise.alarm.schedule.SchedulingActor
import app.radiorise.alarm.schedule.ServerDiscoveryHolder
import app.radiorise.core.time.SystemTime
import app.radiorise.data.ce.AlarmDetailDao
import app.radiorise.data.ce.SettingsRepository
import app.radiorise.data.ce.StationCeDatabase
import app.radiorise.data.de.AlarmDeDatabase
import app.radiorise.data.remote.BundledRuCatalog
import app.radiorise.data.remote.LocalCatalogFactory
import app.radiorise.data.remote.LocalCatalogSource
import app.radiorise.data.remote.NetworkFactory
import app.radiorise.data.remote.ServerDiscovery
import app.radiorise.data.repository.AlarmRepository
import app.radiorise.data.repository.Mappers.toEntity
import app.radiorise.data.repository.StationRepository
import app.radiorise.data.weather.OpenMeteoFactory
import app.radiorise.data.weather.WeatherRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AppContainer lazy: до unlock открыть ТОЛЬКО DE (раздел 7.5).
 * CE (DataStore/Room/каталог/сеть) не трогается в Application.onCreate.
 *
 * Историческое имя AppGraph сохранено typealias'ом — все точки входа используют его.
 */
class AppContainer(private val appContext: Context) {

    /**
     * Scope приложения: stop/snooze не должны жить на rememberCoroutineScope —
     * после TERMINAL composition уходит и отменяет корутину (reconcile падал
     * с ExitedCompositionCancellationException).
     */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val bootMarker: String by lazy {
        // bootCount текущей загрузки; при недоступности — 0 (recovery запрещается консервативно).
        val cr = appContext.contentResolver
        try {
            android.provider.Settings.Global.getInt(cr, android.provider.Settings.Global.BOOT_COUNT, 0).toString()
        } catch (e: Exception) {
            "0"
        }
    }

    val isUnlocked: Boolean
        get() = if (Build.VERSION.SDK_INT >= 24) {
            appContext.getSystemService(UserManager::class.java).isUserUnlocked
        } else true

    // ---------- DE: доступно всегда, включая Direct Boot ----------

    /** DE-база в device-protected хранилище (Direct Boot). */
    val alarmDe: AlarmDeDatabase by lazy {
        val deContext = createDeviceProtectedContext()
        Room.databaseBuilder(deContext, AlarmDeDatabase::class.java, AlarmDeDatabase.NAME)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()
    }

    val alarmRepository: AlarmRepository by lazy {
        val db = alarmDe
        AlarmRepository(
            coreDao = db.alarmCoreDao(),
            eventDao = db.alarmEventDao(),
            sessionDao = db.ringSessionDao(),
            participantDao = db.participantDao(),
            // Провайдер вместо dao: claim/reconcile до unlock работают (только DE),
            // а CE-операции резолвят dao в момент вызова — без кэша null.
            detailDaoProvider = ::ceDetailDaoOrNull,
            actor = schedulingActor,
        )
    }

    val schedulingActor: SchedulingActor by lazy {
        val db = alarmDe
        SchedulingActor(
            coreDao = db.alarmCoreDao(),
            eventDao = db.alarmEventDao(),
            schedulingDao = db.schedulingDao(),
            sessionDao = db.ringSessionDao(),
            participantDao = db.participantDao(),
            membershipDao = db.groupMembershipDao(),
            scheduler = AndroidAlarmScheduler(appContext),
            wallClock = SystemTime.wall,
            monotonic = SystemTime.monotonic,
            zoneProvider = SystemTime.zone,
            bootMarkerProvider = { bootMarker },
        )
    }

    // ---------- CE: только после unlock ----------

    /** CE detail dao без мемоизации: после unlock БД открывается, до unlock — null. */
    private fun ceDetailDaoOrNull(): AlarmDetailDao? =
        if (isUnlocked) ceDatabase.alarmDetailDao() else null

    val ceDatabase: StationCeDatabase by lazy {
        require(isUnlocked) { "CE storage is not accessible before user unlock" }
        Room.databaseBuilder(appContext, StationCeDatabase::class.java, StationCeDatabase.NAME).build()
    }

    val settingsRepository: SettingsRepository by lazy {
        require(isUnlocked)
        SettingsRepository(
            PreferenceDataStoreFactory.create {
                appContext.preferencesDataStoreFile("ui_settings")
            }
        )
    }

    // ---------- Сеть/каталог: только после unlock ----------

    val serverDiscovery: ServerDiscovery by lazy { ServerDiscoveryHolder.get() }

    val stationRepository: StationRepository by lazy {
        require(isUnlocked)
        StationRepository(
            apiFactory = { base ->
                NetworkFactory.radioBrowserApi(
                    client = NetworkFactory.okHttp(BuildConfig.VERSION_NAME),
                    baseUrl = base,
                )
            },
            stationDao = ceDatabase.stationDao(),
            cacheDao = ceDatabase.catalogCacheDao(),
            discovery = serverDiscovery,
            localSource = LocalCatalogSource(
                apiFactory = { base ->
                    LocalCatalogFactory.api(
                        client = NetworkFactory.okHttp(BuildConfig.VERSION_NAME),
                        baseUrl = base,
                    )
                },
            ),
        )
    }

    // ---------- Погода: только после unlock (сеть/CE-настройки) ----------

    val weatherRepository: WeatherRepository by lazy {
        require(isUnlocked)
        WeatherRepository(
            OpenMeteoFactory.api(NetworkFactory.okHttp(BuildConfig.VERSION_NAME)),
        )
    }

    // ---------- Аудиодвижок звонка ----------

    val claimCoordinator: ClaimCoordinator by lazy {
        ClaimCoordinator(alarmDe, bootMarker, SystemTime.wall, SystemTime.monotonic, alarmRepository)
    }

    val sessionController: SessionController by lazy {
        SessionController(
            db = alarmDe,
            schedulingActor = schedulingActor,
        )
    }

    /**
     * Живое состояние звонка для RingScreen / AlarmActivity.
     * Координатор пишет сюда gain%/фазу; UI только читает.
     */
    private val _ringUiState = MutableStateFlow(RingUiState())
    val ringUiState: StateFlow<RingUiState> = _ringUiState.asStateFlow()

    /**
     * Новый координатор на каждый lifecycle AlarmPlaybackService.
     * Не синглтон: shutdown() отменяет scope — повторный звонок в том же процессе
     * иначе остаётся без ramp/автостопа.
     */
    fun createAudioCoordinator(): AlarmCoordinator {
        _ringUiState.value = RingUiState()
        return AlarmCoordinator(
            appContext,
            alarmDe,
            SystemTime.monotonic,
            SystemTime.wall,
            _uiState = _ringUiState,
        )
    }

    fun clearRingUi() {
        _ringUiState.value = RingUiState()
    }

    /**
     * Cold start: при первом запуске кладём в CE-базу bundled-станции (RU + intl),
     * чтобы в «Сохранённых» сразу был список — без ручного поиска. Однократно:
     * флаг default_stations_seeded ставится только после успешной вставки, сбой
     * сеяния повторится на следующем запуске. Существующие строки (favorite,
     * метаданные) не перетираем — upsert идёт только по новым id.
     *
     * Вызов — из MainActivity.onCreate (после unlock): CE недоступно из
     * Application.onCreate (раздел 7.5). До первого кадра UI не успевает,
     * но observeAll догонит вставку flow-ом.
     */
    fun seedDefaultStationsIfNeeded() {
        if (!isUnlocked) return
        appScope.launch(Dispatchers.IO) {
            try {
                val settings = settingsRepository
                if (settings.isDefaultStationsSeeded()) return@launch
                val dao = ceDatabase.stationDao()
                val knownIds = dao.ids().toHashSet()
                val fresh = BundledRuCatalog.all()
                    .filter { it.id !in knownIds }
                    .map { it.toEntity().copy(favorite = false) }
                if (fresh.isNotEmpty()) dao.upsertAll(fresh)
                settings.markDefaultStationsSeeded()
                android.util.Log.i("AppContainer", "seedDefaultStations: +${fresh.size} stations")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("AppContainer", "seedDefaultStations failed: $e")
            }
        }
    }

    private fun createDeviceProtectedContext(): Context =
        if (Build.VERSION.SDK_INT >= 24) {
            appContext.createDeviceProtectedStorageContext()
        } else appContext

    companion object {
        @Volatile private var instance: AppContainer? = null

        fun get(context: Context): AppContainer =
            instance ?: synchronized(this) {
                instance ?: AppContainer(context.applicationContext).also { instance = it }
            }
    }
}

/** Имя, используемое вызывающим кодом (Application/Activity/Service/Receiver). */
typealias AppGraph = AppContainer
