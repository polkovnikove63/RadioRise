package app.radiorise.alarm.playback

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import app.radiorise.alarm.notification.Notifications
import app.radiorise.core.model.DeliveryDecision
import app.radiorise.core.model.RingSession
import app.radiorise.core.model.SessionPhase
import app.radiorise.core.model.SoundType
import app.radiorise.core.model.TerminalReason
import app.radiorise.data.repository.Mappers.toDomain
import app.radiorise.di.AppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AlarmPlaybackService — started foreground service type mediaPlayback (8.1).
 * НЕ зависит от Compose; USAGE_ALARM; единый session controller.
 *
 * Порядок (7.3/8.1): startForeground НЕМЕДЛЕННО → durable claim в DE →
 * старт локального звука → радио параллельно. Claim НЕ в BroadcastReceiver —
 * иначе CAS до FGS оставляет «доставленное» событие без звука при kill.
 */
class AlarmPlaybackService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    /** Координатор живёт с сервисом — не синглтон AppGraph (иначе shutdown убивает scope навсегда). */
    private var coordinator: AlarmCoordinator? = null
    private var boundStartId: Int = 0

    override fun onCreate() {
        super.onCreate()
        android.util.Log.d("AlarmPlayback", "service onCreate")
        Notifications.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        android.util.Log.d("AlarmPlayback", "service onStartCommand intent=$intent startId=$startId")
        boundStartId = startId
        val graph = AppGraph.get(this)

        // Тихий prewarm (T−10 с): отдельный FGS, без claim / AlarmActivity.
        if (intent?.getBooleanExtra(EXTRA_PREWARM, false) == true) {
            val eventId = intent.getStringExtra(EXTRA_EVENT_ID)
            if (eventId.isNullOrBlank()) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            val quiet = Notifications.prewarmNotification(this)
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    Notifications.NOTIFICATION_ID_PREWARM,
                    quiet,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(Notifications.NOTIFICATION_ID_PREWARM, quiet)
            }
            scope.launch { runPrewarm(graph, eventId) }
            return START_STICKY
        }

        // FGS немедленно — до любой DB/claim работы (7.3).
        val bootstrapSession = intent?.getStringExtra(EXTRA_SESSION_ID) ?: "pending"
        val bootstrapGen = intent?.getIntExtra(EXTRA_GENERATION, 0) ?: 0
        val notification = Notifications.alarmNotification(
            this,
            sessionId = bootstrapSession,
            generation = bootstrapGen,
            title = getString(app.radiorise.R.string.good_morning),
            text = getString(app.radiorise.R.string.state_connecting_radio),
        )
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                Notifications.NOTIFICATION_ID_ALARM,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(Notifications.NOTIFICATION_ID_ALARM, notification)
        }
        NotificationManagerCompat.from(this).cancel(Notifications.NOTIFICATION_ID_PREWARM)

        app.radiorise.radio.playback.NormalRadioService.stop()

        val audio = coordinator ?: graph.createAudioCoordinator().also { created ->
            coordinator = created
            created.endHook = { _, reason ->
                NotificationManagerCompat.from(this).cancel(Notifications.NOTIFICATION_ID_ALARM)
                stopForeground(STOP_FOREGROUND_REMOVE)
                // Reconcile в appScope: service scope отменяется в onDestroy при stopSelf,
                // иначе DE↔OS может не восстановиться после автостопа.
                val startId = boundStartId
                graph.appScope.launch(Dispatchers.Default) {
                    try {
                        graph.schedulingActor.reconcile("audio_terminal:$reason")
                    } catch (t: Throwable) {
                        android.util.Log.e("AlarmPlayback", "reconcile after terminal failed", t)
                    }
                    stopSelf(startId)
                }
            }
        }

        val controller = graph.sessionController
        controller.audioHook = { _, reason -> scope.launch { audio.onTerminal(reason) } }
        controller.cleanupHook = { _, _ ->
            NotificationManagerCompat.from(this).cancel(Notifications.NOTIFICATION_ID_ALARM)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(boundStartId)
        }

        // Sticky restart без intent: восстановить активную сессию того же boot.
        if (intent == null) {
            scope.launch { recoverActiveSession(graph, audio) }
            return START_STICKY
        }

        val eventId = intent.getStringExtra(EXTRA_EVENT_ID)
        val deliveryAction = intent.getStringExtra(EXTRA_DELIVERY_ACTION)
        if (eventId != null && deliveryAction != null) {
            scope.launch { claimAndStart(graph, audio, eventId, deliveryAction) }
            return START_STICKY
        }

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        if (sessionId == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val generation = intent.getIntExtra(EXTRA_GENERATION, 0)
        val alarmId = intent.getStringExtra(EXTRA_ALARM_ID)
        val radioUrl = intent.getStringExtra(EXTRA_RADIO_URL)?.takeIf { it.isNotBlank() }
        val unlocked = intent.getBooleanExtra(EXTRA_UNLOCKED, true)
        scope.launch {
            startPlayback(graph, audio, sessionId, generation, alarmId, radioUrl, unlocked)
        }
        return START_STICKY
    }

    /**
     * T−10 с: если у события radio URL — тихо поднять Exo (volume=0), держать до ring
     * или KEEP_ALIVE. Без claim; ring заберёт плеер через RadioPrewarmStore.take.
     */
    private suspend fun runPrewarm(graph: AppGraph, eventId: String) {
        if (!graph.isUnlocked) {
            android.util.Log.d("AlarmPlayback", "prewarm skip: locked")
            stopSelf(boundStartId)
            return
        }
        val event = runCatching { graph.alarmDe.alarmEventDao().byId(eventId) }.getOrNull()
        val alarmId = event?.alarmId
        if (event == null || alarmId == null) {
            stopSelf(boundStartId)
            return
        }
        val detail = runCatching {
            graph.alarmRepository.detailOf(alarmId, event.revision)
        }.getOrNull()
        val url = detail
            ?.takeIf { it.soundType == SoundType.RADIO }
            ?.streamUrlSnapshot
            ?.takeIf { it.isNotBlank() }
        if (url == null) {
            android.util.Log.d("AlarmPlayback", "prewarm skip: no radio for event=$eventId")
            stopSelf(boundStartId)
            return
        }
        app.radiorise.radio.playback.NormalRadioService.stop()
        val holder = withContext(Dispatchers.Main) {
            val (player, processor) = RadioPrewarmStore.buildSilentPlayer(this@AlarmPlaybackService, url)
            RadioPrewarmStore.Holder(
                eventId = eventId,
                alarmId = alarmId,
                url = url,
                player = player,
                processor = processor,
                verified = false,
            ).also {
                RadioPrewarmStore.wireVerify(it)
                RadioPrewarmStore.put(it)
            }
        }
        val until = System.currentTimeMillis() + RadioPrewarmStore.KEEP_ALIVE_MS
        while (System.currentTimeMillis() < until) {
            if (RadioPrewarmStore.peekEventId() != eventId) {
                // Ring уже забрал holder — уведомление prewarm снимет ring-path.
                android.util.Log.i("AlarmPlayback", "prewarm handed off event=$eventId")
                return
            }
            withContext(Dispatchers.Main) { RadioPrewarmStore.pollVerify(holder) }
            delay(200)
        }
        RadioPrewarmStore.clear(eventId, releasePlayer = true)
        NotificationManagerCompat.from(this).cancel(Notifications.NOTIFICATION_ID_PREWARM)
        stopSelf(boundStartId)
    }

    private suspend fun recoverActiveSession(graph: AppGraph, audio: AlarmCoordinator) {
        val active = runCatching { graph.alarmRepository.activeSession() }.getOrNull()
        if (active == null || active.phase == SessionPhase.TERMINAL) {
            // Сессии нет, но процесс мог быть убит ДО claim: event остался SCHEDULED
            // с прошедшим wall-временем и одноразовым (уже сгоревшим) PI. Reconcile
            // шаг 5 перерегистрирует due-событие; claim решит MISSED/позвонит (7.3).
            try {
                graph.alarmRepository.reconcile("sticky_restart_no_session")
            } catch (t: Throwable) {
                android.util.Log.e("AlarmPlayback", "reconcile on sticky restart failed", t)
            }
            stopSelf(boundStartId)
            return
        }
        acquireWakeLock()
        val alarmId = active.participants.firstOrNull()?.alarmId?.takeIf { it != "group" }
        startPlayback(
            graph = graph,
            audio = audio,
            sessionId = active.sessionId,
            generation = active.activeGeneration,
            alarmId = alarmId,
            radioUrl = null,
            unlocked = graph.isUnlocked,
        )
    }

    private suspend fun claimAndStart(
        graph: AppGraph,
        audio: AlarmCoordinator,
        eventId: String,
        action: String,
    ) {
        acquireWakeLock()
        val decision = try {
            graph.claimCoordinator.onDelivered(eventId, action)
        } catch (t: Throwable) {
            android.util.Log.e("AlarmPlayback", "claim failed eventId=$eventId", t)
            stopSelf(boundStartId)
            return
        }
        android.util.Log.d("AlarmPlayback", "service claim eventId=$eventId decision=$decision")
        when (decision) {
            is DeliveryDecision.Claimed -> {
                val alarmId = decision.session.participants
                    .map { it.alarmId }
                    .firstOrNull { it != "group" }
                startPlayback(
                    graph = graph,
                    audio = audio,
                    sessionId = decision.session.sessionId,
                    generation = decision.session.activeGeneration,
                    alarmId = alarmId,
                    radioUrl = null,
                    unlocked = graph.isUnlocked,
                )
            }
            is DeliveryDecision.Duplicate -> {
                // Другой поток уже claim'нул — присоединиться к активной сессии.
                val active = runCatching { graph.alarmRepository.activeSession() }.getOrNull()
                if (active != null && active.phase != SessionPhase.TERMINAL) {
                    val alarmId = active.participants.map { it.alarmId }.firstOrNull { it != "group" }
                    startPlayback(
                        graph, audio, active.sessionId, active.activeGeneration,
                        alarmId, null, graph.isUnlocked,
                    )
                } else {
                    stopSelf(boundStartId)
                }
            }
            is DeliveryDecision.Stale,
            is DeliveryDecision.Missed,
            is DeliveryDecision.NotAllowed -> stopSelf(boundStartId)
        }
    }

    private suspend fun startPlayback(
        graph: AppGraph,
        audio: AlarmCoordinator,
        sessionId: String,
        generation: Int,
        alarmId: String?,
        radioUrl: String?,
        unlocked: Boolean,
    ) {
        val stored = graph.alarmDe.ringSessionDao().byId(sessionId)
        if (stored == null || stored.phase == SessionPhase.TERMINAL.name) {
            stopSelf(boundStartId)
            return
        }
        acquireWakeLock()
        try {
            // Диагностика ночных срабатываний: окружение сессии одной строкой.
            android.util.Log.i(
                "AlarmPlayback",
                "Session start: bootMarker=${graph.bootMarker} isUnlocked=$unlocked " +
                    "network=${networkType()} sessionId=$sessionId",
            )
            val core = alarmId?.let { graph.alarmDe.alarmCoreDao().byId(it) }
            // FSI запрещён: система покажет лишь heads-up, экран звонка над локскрином
            // не откроется. Best-effort: пытаемся запустить AlarmActivity напрямую —
            // на старых API/прошивках это может пройти; на API 35+ BAL обычно блокирует
            // (проверено на API 36: BAL_BLOCK, exemption setAlarmClock не применяется
            // к запуску из FGS). Надёжный путь при FSI denied — тап по heads-up:
            // contentIntent уведомления ведёт на AlarmActivity (см. Notifications).
            if (!Notifications.canUseFullScreenIntent(this)) {
                startActivity(
                    android.content.Intent(this, app.radiorise.ui.ringing.AlarmActivity::class.java)
                        .putExtra(
                            app.radiorise.ui.ringing.AlarmActivity.EXTRA_SESSION_ID,
                            sessionId,
                        )
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                android.util.Log.w("AlarmPlayback", "FSI denied → direct AlarmActivity launch")
            }
            core?.let {
                NotificationManagerCompat.from(this).notify(
                    Notifications.NOTIFICATION_ID_ALARM,
                    Notifications.alarmNotification(
                        this,
                        sessionId = sessionId,
                        generation = generation,
                        title = getString(app.radiorise.R.string.good_morning),
                        text = getString(app.radiorise.R.string.state_connecting_radio),
                        snoozeMinutes = it.snoozeMinutes,
                    ),
                )
            }
            // Радио-URL: только CE после unlock + совпадение ревизии с core.
            // Диагностика (баг «резерв вместо радио»): каждый исход виден отдельно.
            // Уровни: D — ожидаемые исходы (локальный будильник), W — аномалии.
            val domainCore = core?.toDomain()
            val radioDetail = if (unlocked && alarmId != null && domainCore != null) {
                runCatching {
                    graph.alarmRepository.detailOf(alarmId, expectedRevision = domainCore.revision)
                }.onFailure {
                    android.util.Log.w("AlarmPlayback", "radio detail read failed alarmId=$alarmId", it)
                }.getOrNull()
            } else null
            when {
                radioDetail == null -> android.util.Log.w(
                    "AlarmPlayback",
                    "radio not resolved: unlocked=$unlocked alarmId!=null=${alarmId != null} " +
                        "core!=null=${domainCore != null}",
                )
                radioDetail.soundType != SoundType.RADIO -> android.util.Log.d(
                    "AlarmPlayback",
                    "radio skipped: soundType=${radioDetail.soundType} (локальный будильник)",
                )
                radioDetail.streamUrlSnapshot.isNullOrBlank() -> android.util.Log.w(
                    "AlarmPlayback",
                    "radio not resolved: empty streamUrlSnapshot (revision=${radioDetail.revision})",
                )
                else -> android.util.Log.d("AlarmPlayback", "radio resolved from CE (revision=${radioDetail.revision})")
            }
            val effectiveRadioUrl = radioUrl
                ?: radioDetail
                    ?.takeIf { it.soundType == SoundType.RADIO }
                    ?.streamUrlSnapshot
                    ?.takeIf { it.isNotBlank() }
            val participants = graph.alarmDe.participantDao().forSession(sessionId)
            val domainSession = stored.toDomain(participants.map { it.toDomain() })
            withContext(Dispatchers.Main.immediate) {
                audio.startSession(
                    session = domainSession,
                    core = domainCore ?: defaultTestCoreEntity().toDomain(),
                    radioUrl = effectiveRadioUrl,
                    unlocked = unlocked,
                )
            }
        } catch (t: Throwable) {
            android.util.Log.e("AlarmPlayback", "startSession failed", t)
            audio.onTerminal(TerminalReason.FAILED)
        }
    }

    private fun networkType(): String {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return "none"
        val net = cm.activeNetwork ?: return "none"
        val caps = cm.getNetworkCapabilities(net) ?: return "unknown"
        return when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        val controller = AppGraph.get(this).sessionController
        controller.audioHook = null
        controller.cleanupHook = null
        coordinator?.endHook = null
        coordinator?.shutdown()
        coordinator = null
        AppGraph.get(this).clearRingUi()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RadioRise:alarm").apply {
            acquire(AUTO_STOP_CAP_MS)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) { }
        wakeLock = null
    }

    private fun defaultTestCoreEntity() = app.radiorise.data.de.AlarmCoreEntity(
        id = "test", revision = 0, hour = 0, minute = 0, repeatMask = 0, oneShotEpochDay = null,
        enabled = true, localSoundId = "gentle_alarm", fallbackSoundId = "gentle_alarm",
        rampEnabled = true,
        startPercent = app.radiorise.core.model.TestProfile.START_PERCENT,
        targetPercent = app.radiorise.core.model.TestProfile.TARGET_PERCENT,
        durationSeconds = app.radiorise.core.model.TestProfile.DURATION_SECONDS,
        curve = app.radiorise.core.model.RampCurve.GENTLE.name,
        snoozeMinutes = 5, autoStopMinutes = 1, vibration = false,
        lastDeliveredEpochDay = null, lastDeliveredRevision = null,
    )

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_GENERATION = "generation"
        const val EXTRA_DEADLINE_ELAPSED = "deadline_elapsed"
        const val EXTRA_ALARM_ID = "alarm_id"
        const val EXTRA_RADIO_URL = "radio_url"
        const val EXTRA_UNLOCKED = "unlocked"
        const val EXTRA_EVENT_ID = "event_id"
        const val EXTRA_DELIVERY_ACTION = "delivery_action"
        const val EXTRA_PREWARM = "prewarm"
        const val AUTO_STOP_CAP_MS = 130L * 60_000L

        /** Быстрый вход из AlarmReceiver: FGS сразу, claim внутри сервиса. */
        fun startFromEvent(context: Context, eventId: String, action: String) {
            val intent = Intent(context, AlarmPlaybackService::class.java)
                .putExtra(EXTRA_EVENT_ID, eventId)
                .putExtra(EXTRA_DELIVERY_ACTION, action)
            context.startForegroundService(intent)
        }

        /** T−10 с: тихий буфер радио без claim. */
        fun startPrewarm(context: Context, eventId: String) {
            val intent = Intent(context, AlarmPlaybackService::class.java)
                .putExtra(EXTRA_EVENT_ID, eventId)
                .putExtra(EXTRA_PREWARM, true)
            context.startForegroundService(intent)
        }

        fun start(context: Context, session: RingSession, alarmId: String?, radioUrl: String?, unlocked: Boolean) {
            val intent = Intent(context, AlarmPlaybackService::class.java)
                .putExtra(EXTRA_SESSION_ID, session.sessionId)
                .putExtra(EXTRA_GENERATION, session.activeGeneration)
                .putExtra(EXTRA_DEADLINE_ELAPSED, session.deadlineElapsedMs)
                .putExtra(EXTRA_ALARM_ID, alarmId)
                .putExtra(EXTRA_RADIO_URL, radioUrl)
                .putExtra(EXTRA_UNLOCKED, unlocked)
            context.startForegroundService(intent)
        }
    }
}
