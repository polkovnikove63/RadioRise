package app.radiorise.alarm.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.media3.common.AudioAttributes as ExoAudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import app.radiorise.core.audio.PcmSilenceProcessor
import app.radiorise.core.audio.SilenceDetector
import app.radiorise.core.audio.VolumeRamp
import app.radiorise.core.model.AlarmCore
import app.radiorise.core.model.AudioSource
import app.radiorise.core.model.RampCurve
import app.radiorise.core.model.RingSession
import app.radiorise.core.model.TerminalReason
import app.radiorise.core.time.MonotonicClock
import app.radiorise.core.time.WallClock
import app.radiorise.data.remote.NetworkFactory
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Состояние звонка для UI (8.2): immutable, обновление UI ≤4/с контролируется сборкой состояний. */
data class RingUiState(
    val sessionId: String? = null,
    val phase: SessionPhaseUi = SessionPhaseUi.IDLE,
    val audioSource: AudioSource? = null,
    val sourceLabel: String? = null,
    val gainPercent: Int = 0,
    val elapsedRampMs: Long = 0,
    val startPercent: Int = 0,
    val targetPercent: Int = 0,
    val durationMs: Long = 0,
    val rampEnabled: Boolean = true,
    val curveLabel: String? = null,
    val autostopRemainingMs: Long = 0,
    val radioVerified: Boolean = false,
    val participants: List<String> = emptyList(),
    val error: String? = null,
)

enum class SessionPhaseUi { IDLE, STARTING, LOCAL_PLAYING, CONNECTING_RADIO, RADIO_PLAYING, FALLBACK_PLAYING, PAUSED_BY_SYSTEM, TERMINAL }

/**
 * Аудиодвижок звонка (8.1–8.4):
 * local-first: локальный звук сразу, радио параллельно с gain=0, handoff только после verified PCM.
 * USAGE_ALARM, ручной AudioFocusRequest на сессию, wake lock с timeout.
 * Gain — player gain; системная громкость/DND не изменяются.
 */
@UnstableApi
class AlarmCoordinator(
    private val context: Context,
    private val db: app.radiorise.data.de.AlarmDeDatabase,
    private val monotonic: MonotonicClock,
    private val wall: WallClock,
    /** Общий sink с AppGraph — Activity/Compose читают тот же StateFlow. */
    private val _uiState: MutableStateFlow<RingUiState> = MutableStateFlow(RingUiState()),
) {
    val uiState: StateFlow<RingUiState> = _uiState

    // ExoPlayer требует main thread (startSession рушился с "Player is accessed on the wrong
    // thread"): Players/ramp/gain на Main.immediate. OkHttp close при cancel может кинуть
    // NetworkOnMainThreadException — ловим handler'ом, чтобы звонок не умирал целиком.
    private val scope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, t ->
                android.util.Log.e(
                    "AlarmPlayback",
                    "coordinator uncaught ${t.javaClass.simpleName}: ${t.message?.take(120)}",
                    t,
                )
            },
    )

    private var localPlayer: ExoPlayer? = null
    private var radioPlayer: ExoPlayer? = null
    private var silenceProcessor: PcmSilenceProcessor? = null
    private var silenceDetector: SilenceDetector? = null
    private var rampJob: Job? = null
    private var pollJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null
    private var audioManager: AudioManager? = null
    private var vibrator: Vibrator? = null

    /** Сервис: cleanup notification/FGS + reconcile после AUTO_STOPPED/FAILED. */
    var endHook: ((sessionId: String?, reason: TerminalReason) -> Unit)? = null

    @Volatile private var sessionGeneration = 0
    @Volatile private var currentSessionId: String? = null
    @Volatile private var audibleElapsedMs = 0L
    @Volatile private var lastTickElapsed = 0L
    /** Радио-будильник: local играет в mute, пока radio не verified / не истёк 5 с. */
    @Volatile private var holdLocalSilent = false
    @Volatile private var pausedByFocus = false
    @Volatile private var fallbackLatch = false
    @Volatile private var radioVerified = false
    @Volatile private var handoffWeight = 0.0
    @Volatile private var handoffJob: Job? = null
    @Volatile private var radioBudgetJob: Job? = null
    @Volatile private var radioStallJob: Job? = null
    @Volatile private var radioRetryJob: Job? = null
    @Volatile private var lastRadioPcmElapsed = 0L
    @Volatile private var radioAttempt = 0
    @Volatile private var radioAttemptFailed = false
    @Volatile private var radioStartElapsedMs = 0L
    @Volatile private var startPercent = 15
    @Volatile private var targetPercent = 80
    @Volatile private var durationMs = 0L
    @Volatile private var curve = RampCurve.GENTLE
    @Volatile private var ended = false

    companion object {
        // Бюджет 30 с: ночной Doze — DNS/TLS/первый PCM-пакет не успевают за одну
        // Потолок retry-сетки (если local уже слышен как fallback — радио можно
        // догонять дольше). Аудимый deadline до включения local — отдельно.
        const val RADIO_BUDGET_MS = 30_000L
        /** Сколько ждём радио со старта звонка, прежде чем включить local. */
        const val RADIO_AUDIBLE_BUDGET_MS = 5_000L
        // 5 попыток: 0 + backoff после fail. Первая — как вкладка «Радио».
        val RADIO_RETRY_DELAYS_MS = longArrayOf(0, 1_000L, 2_500L, 5_000L, 10_000L)
        const val RADIO_STALL_MS = 5000L         // stall PCM/буферизации >5 с
        const val RADIO_HEAD_PROBE_TIMEOUT_MS = 5_000L // HEAD-проба со 2-й попытки
        const val TICK_MS = 150L                 // 100–200 мс (правило 1, раздел 05)
        const val NOISE_GATE_MS = 0L

        /** Цикл вибрации звонка: 600 мс гул / 800 мс тишина, до cancel() (8.2). */
        val VIBRATION_PATTERN = longArrayOf(0, 600, 800)

        /**
         * HLS — по последнему сегменту пути URI, не по хвосту строки: в query
         * (*.m3u8?token=…) бывают точки, из-за них substringAfterLast ложно отбрасывал m3u8.
         */
        fun isHlsUrl(url: String): Boolean {
            val segment = android.net.Uri.parse(url).lastPathSegment?.lowercase() ?: return false
            return segment.endsWith(".m3u8") || segment.endsWith(".m3u")
        }
    }

    /**
     * Старт сессии: 1) focus, 2) локальный player с начальным gain ДО play,
     * 3) радио параллельно prepare с gain=0 (без запроса каталога — только snapshot URL).
     */
    fun startSession(session: RingSession, core: AlarmCore, radioUrl: String?, unlocked: Boolean) {
        // Join к живой сессии (8.5): второй одновременный event не должен сбрасывать
        // ramp/gain — повторный stopInternal+start вернул бы громкость на startPercent.
        val phase = _uiState.value.phase
        if (!ended && currentSessionId == session.sessionId &&
            phase != SessionPhaseUi.IDLE && phase != SessionPhaseUi.TERMINAL
        ) {
            android.util.Log.i(
                "AlarmPlayback",
                "startSession: join to live session ${session.sessionId} (phase=$phase) — skip restart",
            )
            return
        }
        // Не логируем полный URL (токены в query).
        android.util.Log.d(
            "AlarmPlayback",
            "startSession session=${session.sessionId} hasRadio=${radioUrl != null} unlocked=$unlocked sound=${core.localSoundId}",
        )
        stopInternal(cancelUiState = false)
        ended = false
        currentSessionId = session.sessionId
        sessionGeneration += 1
        audibleElapsedMs = 0L
        lastTickElapsed = monotonic.elapsedRealtimeMillis()
        pausedByFocus = false
        fallbackLatch = false
        holdLocalSilent = false
        radioVerified = false
        handoffWeight = 0.0
        radioStartElapsedMs = monotonic.elapsedRealtimeMillis()
        // start==target при «включённом» ramp — нарастания нет (громкость плоская).
        val rampActive = core.rampEnabled &&
            core.startPercent < core.targetPercent &&
            core.durationSeconds > 0
        startPercent = if (rampActive) core.startPercent else core.targetPercent
        targetPercent = core.targetPercent
        durationMs = if (rampActive) core.durationSeconds * 1000L else 0L
        curve = core.curve
        if (core.rampEnabled && !rampActive) {
            android.util.Log.w(
                "AlarmPlayback",
                "ramp flat/disabled effectively: start=${core.startPercent} target=${core.targetPercent} " +
                    "duration=${core.durationSeconds}s → play at ${targetPercent}%",
            )
        }

        val initialGain = VolumeRamp.percent(
            VolumeRamp.gain(curve, startPercent, targetPercent, durationMs, 0),
        )
        android.util.Log.i(
            "AlarmPlayback",
            "ramp start gain=$initialGain% start=$startPercent target=$targetPercent " +
                "durationMs=$durationMs curve=$curve rampActive=$rampActive",
        )
        _uiState.value = RingUiState(
            sessionId = session.sessionId,
            phase = SessionPhaseUi.STARTING,
            audioSource = AudioSource.LOCAL,
            gainPercent = initialGain,
            startPercent = startPercent,
            targetPercent = targetPercent,
            durationMs = durationMs,
            rampEnabled = rampActive,
            curveLabel = curve.name,
            participants = session.participants.map { it.alarmId },
            autostopRemainingMs = session.deadlineElapsedMs - monotonic.elapsedRealtimeMillis(),
        )

        // Вибрация независимо от focus/звука: при FOCUS_DENIED звонок нем, вибрация
        // остаётся единственным сигналом (8.2). Гасится в stopInternal.
        startVibration(core.vibration)

        // Focus после foreground (8.4) — здесь уже в сервисе; denied → причина в UI.
        val focusGranted = requestFocus()
        if (!focusGranted) {
            _uiState.value = _uiState.value.copy(error = "FOCUS_DENIED", phase = SessionPhaseUi.PAUSED_BY_SYSTEM)
            // Без focus не стартуем playWhenReady — иначе неслышный «звонок».
            startLocal(core, play = false)
            // Пауза должна учитываться ramp'ом: elapsed не тикает, пока плеер молчит.
            pausedByFocus = true
            // Ramp обязан жить и без focus: startRamp — единственный источник автостопа
            // (onAutoStop); без него звонок без focus не завершался бы никогда.
            startRamp(session.deadlineElapsedMs)
            return
        }

        // Радио-будильник: local готовим сразу, но в mute — слышно только если radio
        // не подтвердилось за RADIO_AUDIBLE_BUDGET_MS (или prewarm уже готов).
        val wantRadio = unlocked && radioUrl != null && !fallbackLatch
        holdLocalSilent = wantRadio
        startLocal(core, play = true, preferFallback = radioUrl != null)
        if (holdLocalSilent) {
            localPlayer?.volume = 0f
        }
        if (wantRadio) {
            val eventId = session.participants.firstOrNull()?.eventId
            val adopted = adoptPrewarmIfAny(eventId, radioUrl!!)
            if (!adopted) {
                startRadioSequence(radioUrl)
            }
            startRadioAudibleBudget()
            startRadioBudget()
            startRadioStallWatch()
        }
        startRamp(session.deadlineElapsedMs)
    }

    /**
     * Забрать тихо подготовленный Exo из RadioPrewarmStore (T−10 с).
     * @return true — плеер уже играет/буферится, sequence не нужна.
     */
    private fun adoptPrewarmIfAny(eventId: String?, url: String): Boolean {
        val holder = RadioPrewarmStore.take(eventId, url) ?: return false
        android.util.Log.i(
            "AlarmPlayback",
            "adopt prewarm event=${holder.eventId} verified=${holder.verified}",
        )
        radioAttempt = 1
        RadioPrewarmStore.dropVerify(holder.eventId)
        attachExistingRadioPlayer(
            holder.player,
            url,
            alreadyVerified = holder.verified,
            processor = holder.processor,
        )
        return true
    }

    private fun startLocal(core: AlarmCore, play: Boolean = true, preferFallback: Boolean = false) {
        val player = ExoPlayer.Builder(context)
            .setAudioAttributes(alarmAttributes(), /* handleAudioFocus= */ false)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        localPlayer = player
        val soundId = if (preferFallback) core.fallbackSoundId else core.localSoundId
        val resId = resolveSoundId(soundId)
        // android.resource URI обрабатывается DefaultDataSource (raw-модуль не нужен отдельно).
        val uri = android.net.Uri.parse("android.resource://${context.packageName}/$resId")
        player.setMediaItem(MediaItem.fromUri(uri))
        player.repeatMode = Player.REPEAT_MODE_ONE
        // Начальный gain выставлен ДО play (правило 2, раздел 05).
        player.volume = VolumeRamp.gain(curve, startPercent, targetPercent, durationMs, 0).toFloat()
        player.playWhenReady = play
        player.prepare()
        _uiState.value = _uiState.value.copy(phase = SessionPhaseUi.LOCAL_PLAYING, audioSource = AudioSource.LOCAL)
        observeFirstAudio(player)
    }

    /**
     * Радио-подключение с retry. Попытка 0 = как вкладка «Радио» (сразу Exo, без HEAD).
     * Следующая попытка — только после FAIL текущей + backoff; живой connect не убиваем
     * по таймеру слота (19:26: connectStart → через 1 с Release → вечный local).
     * Бюджет 30 c (startRadioBudget) — общий потолок.
     */
    private fun startRadioSequence(url: String) {
        radioStartElapsedMs = monotonic.elapsedRealtimeMillis()
        radioAttempt = 0
        radioRetryJob?.cancel()
        radioRetryJob = scope.launch {
            for ((index, delayMs) in RADIO_RETRY_DELAYS_MS.withIndex()) {
                if (fallbackLatch || ended || radioVerified) return@launch
                if (index > 0) {
                    val prev = RADIO_RETRY_DELAYS_MS[index - 1]
                    val backoff = (delayMs - prev).coerceAtLeast(500L)
                    delay(backoff)
                }
                if (fallbackLatch || ended || radioVerified) return@launch
                radioAttempt = index + 1
                releaseRadioPlayerOnly()
                radioAttemptFailed = false
                if (index > 0) {
                    withContext(Dispatchers.IO) {
                        runCatching { NetworkFactory.sharedStreamingOkHttp.connectionPool.evictAll() }
                    }
                }
                android.util.Log.w(
                    "AlarmPlayback",
                    "Radio retry $index (attempt=$radioAttempt) backoffFromPrev=${if (index == 0) 0 else delayMs - RADIO_RETRY_DELAYS_MS[index - 1]}ms",
                )
                if (index > 0 && !headProbeOk(url)) {
                    radioAttemptFailed = true
                    continue
                }
                prepareRadio(url)
                // Ждём только fail или verify — не режем по абсолютному слоту.
                while (!radioAttemptFailed && !radioVerified && !ended && !fallbackLatch) {
                    delay(200)
                }
                if (radioVerified || ended || fallbackLatch) return@launch
            }
            if (radioAttemptFailed && !fallbackLatch && !ended && !radioVerified) {
                fallbackToLocal("RADIO_BUDGET_TIMEOUT_AFTER_RETRIES")
            }
        }
    }

    /** HEAD-проба до старта ExoPlayer: 2xx — играем; 4xx/5xx — мёртвый URL, retry.
     *  Транспортная ошибка или 405/501 (HEAD не поддержан) — не блокируем, решит ExoPlayer.
     *  400 тоже пропускаем: часть stream-серверов отвечает на HEAD не 405, а 400
     *  («мусорный» запрос в их терминологии), при этом GET того же URL играется
     *  (Samsung, stream.gakku.kz 18:47: HEAD 400 → проба заклеймила URL мёртвым,
     *  радио не стартовало вовсе). Цена пропуска — ExoPlayer сам разрулит по бюджету. */
    private suspend fun headProbeOk(url: String): Boolean {
        val request = okhttp3.Request.Builder().url(url).head().build()
        val client = NetworkFactory.sharedStreamingOkHttp.newBuilder()
            .callTimeout(RADIO_HEAD_PROBE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { resp ->
                    val ok = resp.isSuccessful || resp.code == 400 || resp.code == 405 || resp.code == 501
                    android.util.Log.w(
                        "AlarmPlayback",
                        "Radio HEAD probe attempt=$radioAttempt code=${resp.code} ok=$ok",
                    )
                    ok
                }
            } catch (t: Throwable) {
                android.util.Log.w(
                    "AlarmPlayback",
                    "Radio HEAD probe attempt=$radioAttempt failed: ${t.javaClass.simpleName}",
                )
                true
            }
        }
    }

    private fun prepareRadio(url: String) {
        val host = runCatching { android.net.Uri.parse(url).host }.getOrNull()
        android.util.Log.i("AlarmPlayback", "prepareRadio host=$host attempt=$radioAttempt")
        val processor = PcmSilenceProcessor()
        val dataSourceFactory = OkHttpDataSource.Factory(NetworkFactory.sharedStreamingOkHttp)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val player = ExoPlayer.Builder(context)
            .setAudioAttributes(alarmAttributes(), /* handleAudioFocus = */ false)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setMediaSourceFactory(mediaSourceFactory)
            .setRenderersFactory(object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(
                    context: android.content.Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): androidx.media3.exoplayer.audio.AudioSink =
                    DefaultAudioSink.Builder(context)
                        .setAudioProcessors(arrayOf(processor))
                        .build()
            })
            .build()
        val mediaItem = MediaItem.fromUri(url)
        player.volume = 0.0f
        if (isHlsUrl(url)) {
            player.setMediaSource(HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem))
        } else {
            player.setMediaItem(mediaItem)
        }
        player.prepare()
        player.playWhenReady = true
        attachExistingRadioPlayer(player, url, alreadyVerified = false, processor = processor)
    }

    /**
     * Подключить уже созданный radio Exo (новый prepare или prewarm).
     * PCM-детектор вешается заново; при alreadyVerified — сразу handoff.
     */
    private fun attachExistingRadioPlayer(
        player: ExoPlayer,
        url: String,
        alreadyVerified: Boolean,
        processor: PcmSilenceProcessor = PcmSilenceProcessor(),
    ) {
        _uiState.value = _uiState.value.copy(phase = SessionPhaseUi.CONNECTING_RADIO)
        silenceProcessor = processor
        val detector = SilenceDetector(
            onVerified = { onRadioVerified() },
            onSilence = { onRadioSilence() },
        )
        silenceDetector = detector
        lastRadioPcmElapsed = monotonic.elapsedRealtimeMillis()
        pollJob?.cancel()
        pollJob = scope.launch {
            while (true) {
                val windows = processor.pollAggregates()
                if (windows.isNotEmpty()) {
                    lastRadioPcmElapsed = monotonic.elapsedRealtimeMillis()
                    windows.forEach { detector.onWindow(PcmSilenceProcessor.WINDOW_MS.toLong(), it.dbfs) }
                }
                delay(200)
            }
        }
        radioPlayer = player
        player.volume = 0.0f
        player.playWhenReady = true
        player.addListener(object : Player.Listener {
            private val isCurrentPlayer: Boolean get() = player === radioPlayer

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (!isCurrentPlayer) {
                    android.util.Log.d(
                        "AlarmPlayback",
                        "radio onPlayerError (stale player, ignored) code=${error.errorCodeName}",
                    )
                    return
                }
                val root = generateSequence(error as Throwable) { it.cause }.lastOrNull()
                android.util.Log.w(
                    "AlarmPlayback",
                    "radio onPlayerError attempt=$radioAttempt code=${error.errorCodeName} " +
                        "root=${root?.javaClass?.simpleName}: ${sanitizeErrorMessage(root?.message)}",
                )
                if (fallbackLatch || ended || radioVerified) return
                radioAttemptFailed = true
                if (radioAttempt >= RADIO_RETRY_DELAYS_MS.size) {
                    fallbackToLocal("RADIO_BUDGET_TIMEOUT_AFTER_RETRIES")
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!isCurrentPlayer) return
                if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                    if (radioVerified) fallbackToLocal("RADIO_ENDED")
                }
            }
        })
        if (alreadyVerified) {
            onRadioVerified()
        }
        // url reserved for future diagnostics / route memory
        android.util.Log.d("AlarmPlayback", "radio attached verified=$alreadyVerified")
    }

    /** Сброс только radio ExoPlayer перед retry — локальный резерв и ramp не трогаем. */
    private fun releaseRadioPlayerOnly() {
        pollJob?.cancel(); pollJob = null
        val player = radioPlayer
        radioPlayer = null
        // Throwable: OkHttp/Conscrypt при release на Main кидает NetworkOnMainThreadException
        // (не ловится catch Exception → процесс умирал, звонок гас).
        try {
            player?.stop()
        } catch (t: Throwable) {
            android.util.Log.w("AlarmPlayback", "radio stop: ${t.javaClass.simpleName}")
        }
        try {
            player?.release()
        } catch (t: Throwable) {
            android.util.Log.w("AlarmPlayback", "radio release: ${t.javaClass.simpleName}")
        }
        handoffJob?.cancel(); handoffJob = null
        handoffWeight = 0.0
        radioVerified = false
    }

    /** Нет новых PCM-окон после handoff → stall → локальный резерв. */
    private fun startRadioStallWatch() {
        radioStallJob?.cancel()
        radioStallJob = scope.launch {
            while (!fallbackLatch && !ended) {
                delay(500)
                if (!radioVerified) continue
                if (monotonic.elapsedRealtimeMillis() - lastRadioPcmElapsed >= RADIO_STALL_MS) {
                    fallbackToLocal("RADIO_STALL")
                    return@launch
                }
            }
        }
    }

    /** Бюджет радио 30 с: покрывает все retry-попытки; timeout независим от сети. */
    private fun startRadioBudget() {
        radioBudgetJob?.cancel()
        radioBudgetJob = scope.launch {
            delay(RADIO_BUDGET_MS)
            if (!radioVerified) fallbackToLocal("RADIO_BUDGET_TIMEOUT_AFTER_RETRIES")
        }
    }

    /** 5 с на появление радио со старта звонка → иначе включаем local (снятие mute). */
    private fun startRadioAudibleBudget() {
        scope.launch {
            delay(RADIO_AUDIBLE_BUDGET_MS)
            if (!radioVerified && !ended && !fallbackLatch) {
                fallbackToLocal("RADIO_AUDIBLE_BUDGET_5S")
            }
        }
    }

    private fun onRadioVerified() {
        if (fallbackLatch) return
        radioVerified = true
        holdLocalSilent = false
        startHandoff()
    }

    private fun onRadioSilence() {
        // Тишина ≥8 с активного радио после handoff → резерв (8.3).
        if (radioVerified) fallbackToLocal("SILENCE_8S")
    }

    /** Handoff: w 0→1 за 0.75–1.5 с; local=g*(1−w), radio=g*w; суммарный ≤ g. */
    private fun startHandoff() {
        if (handoffJob != null) return
        handoffJob = scope.launch {
            val fadeMs = VolumeRamp.HANDOFF_FADE_MIN_MS
            val startElapsed = monotonic.elapsedRealtimeMillis()
            while (true) {
                val t = (monotonic.elapsedRealtimeMillis() - startElapsed).coerceAtLeast(0)
                val w = (t.toDouble() / fadeMs).coerceIn(0.0, 1.0)
                handoffWeight = w
                if (w >= 1.0) break
                delay(TICK_MS)
            }
            _uiState.value = _uiState.value.copy(
                phase = SessionPhaseUi.RADIO_PLAYING,
                audioSource = AudioSource.RADIO,
                radioVerified = true,
            )
        }
    }

    /** Возврат локальному звуку с текущим gain; радио fade-out не ждём (8.3). */
    private fun fallbackToLocal(reason: String) {
        if (fallbackLatch) return
        fallbackLatch = true
        holdLocalSilent = false
        android.util.Log.w(
            "AlarmPlayback",
            "RADIO FALLBACK: reason=$reason, budgetElapsedMs=" +
                "${monotonic.elapsedRealtimeMillis() - radioStartElapsedMs}, attempt=$radioAttempt",
        )
        radioVerified = false
        handoffWeight = 0.0
        radioRetryJob?.cancel(); radioRetryJob = null
        pollJob?.cancel(); pollJob = null
        radioStallJob?.cancel(); radioStallJob = null
        val player = radioPlayer
        radioPlayer = null
        try {
            player?.stop()
        } catch (t: Throwable) {
            android.util.Log.w("AlarmPlayback", "fallback stop: ${t.javaClass.simpleName}")
        }
        try {
            player?.release()
        } catch (t: Throwable) {
            android.util.Log.w("AlarmPlayback", "fallback release: ${t.javaClass.simpleName}")
        }
        radioBudgetJob?.cancel()
        handoffJob?.cancel()
        handoffJob = null
        // Снимаем mute / handoff=0 — local снова слышен на текущем ramp gain.
        localPlayer?.playWhenReady = true
        applyGains()
        val label = when (reason) {
            "RADIO_ERROR" -> "Радио недоступно — резервный сигнал"
            "RADIO_BUDGET_TIMEOUT" -> "Радио не успело подключиться — резервный сигнал"
            "RADIO_BUDGET_TIMEOUT_AFTER_RETRIES" -> "Радио не подключилось после повторов — резервный сигнал"
            "RADIO_AUDIBLE_BUDGET_5S" -> "Радио не заиграло за 5 с — резервный сигнал"
            "RADIO_STALL" -> "Радио зависло — резервный сигнал"
            "SILENCE_8S" -> "Радио передаёт тишину — резервный сигнал"
            "RADIO_ENDED" -> "Поток радио оборвался — резервный сигнал"
            else -> "Резервный локальный сигнал"
        }
        _uiState.value = _uiState.value.copy(
            phase = SessionPhaseUi.FALLBACK_PLAYING,
            audioSource = AudioSource.LOCAL,
            radioVerified = false,
            sourceLabel = label,
            error = reason,
        )
        android.util.Log.w("AlarmPlayback", "fallbackToLocal reason=$reason")
    }

    /**
     * Ramp loop (правила 1–3, раздел 05): tick 150 мс, вычисление из elapsedRealtime,
     * НЕ суммирование тиков; пауза focus НЕ расходует ramp; checkpoint 5–10 с.
     */
    private fun startRamp(deadlineElapsedMs: Long) {
        rampJob?.cancel()
        rampJob = scope.launch {
            var lastCheckpoint = monotonic.elapsedRealtimeMillis()
            var lastRampLog = 0L
            while (true) {
                val now = monotonic.elapsedRealtimeMillis()
                if (now >= deadlineElapsedMs) {
                    onAutoStop()
                    return@launch
                }
                if (!pausedByFocus) {
                    val delta = now - lastTickElapsed
                    audibleElapsedMs += delta.coerceAtLeast(0)
                }
                lastTickElapsed = now
                val g = applyGains()
                // Раз в секунду — явный след в logcat (иначе setVolume виден только как AudioTrack).
                if (now - lastRampLog >= 1000L) {
                    lastRampLog = now
                    // Info: на части прошивок Debug-буфер режется — нужен явный след рамы.
                    android.util.Log.i(
                        "AlarmPlayback",
                        "ramp ${VolumeRamp.percent(g)}% localVol=" +
                            String.format(java.util.Locale.US, "%.4f", localPlayer?.volume ?: 0f) +
                            " audibleMs=$audibleElapsedMs / $durationMs curve=$curve",
                    )
                }
                // Checkpoint в durable session: 5–10 c, не каждые 100 мс (правило 3).
                if (now - lastCheckpoint >= 5000) {
                    lastCheckpoint = now
                    try {
                        db.ringSessionDao().checkpoint(
                            currentSessionId ?: return@launch,
                            audibleElapsedMs,
                            g,
                            wall.nowMillis(),
                        )
                    } catch (e: Exception) { }
                }
                delay(TICK_MS)
            }
        }
    }

    /** Применение gain с учётом handoff: local=g*(1−w), radio=g*w. */
    private fun applyGains(): Double {
        val g = VolumeRamp.gain(curve, startPercent, targetPercent, durationMs, audibleElapsedMs)
        val w = handoffWeight
        val (localGain, radioGain) = VolumeRamp.crossfadeWeights(g, w)
        // Пока ждём radio — local mute (подготовка/prewarm), radio до verify тоже 0.
        val localOut = if (holdLocalSilent && !radioVerified) 0.0 else localGain
        localPlayer?.volume = localOut.toFloat()
        radioPlayer?.volume = radioGain.toFloat()
        _uiState.value = _uiState.value.copy(
            gainPercent = VolumeRamp.percent(g),
            elapsedRampMs = audibleElapsedMs,
            startPercent = startPercent,
            targetPercent = targetPercent,
            durationMs = durationMs,
            rampEnabled = durationMs > 0 && startPercent < targetPercent,
            curveLabel = curve.name,
        )
        return g
    }

    private fun observeFirstAudio(player: Player) {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    val sessionId = currentSessionId ?: return
                    scope.launch {
                        try {
                            val session = db.ringSessionDao().byId(sessionId)
                            if (session != null && session.firstAudioObservedAtWallMs == null) {
                                db.ringSessionDao().upsert(
                                    session.copy(firstAudioObservedAtWallMs = wall.nowMillis())
                                )
                            }
                        } catch (e: Exception) { }
                    }
                }
            }
        })
    }

    /** Transient loss: пауза обоих, checkpoint, resume только на разрешённом gain (8.4). */
    fun onFocusLost(transient: Boolean) {
        if (transient) {
            pausedByFocus = true
            localPlayer?.pause()
            radioPlayer?.pause()
            _uiState.value = _uiState.value.copy(phase = SessionPhaseUi.PAUSED_BY_SYSTEM)
        } else {
            pausedByFocus = true
            // Permanent loss: stop с причиной, не бесконечные retries.
            onPermanentFocusLoss()
        }
    }

    fun onFocusGained() {
        if (!pausedByFocus) return
        pausedByFocus = false
        localPlayer?.play()
        radioPlayer?.playWhenReady = true
        _uiState.value = _uiState.value.copy(phase = SessionPhaseUi.LOCAL_PLAYING, error = null)
    }

    private fun onPermanentFocusLoss() {
        scope.launch { onTerminal(TerminalReason.FAILED) }
    }

    private fun onAutoStop() {
        scope.launch { onTerminal(TerminalReason.AUTO_STOPPED) }
    }

    suspend fun onTerminal(reason: TerminalReason) = kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
        if (ended) return@withContext
        ended = true
        android.util.Log.w("AlarmPlayback", "onTerminal reason=$reason")
        val sessionId = currentSessionId
        // Durable terminal ДО release (как Stop/Snooze в SessionController): иначе kill
        // между stopInternal и markTerminal оставляет живую RingSession без звука/FGS.
        if (sessionId != null) {
            try {
                db.ringSessionDao().markTerminal(
                    sessionId,
                    app.radiorise.core.model.SessionPhase.TERMINAL.name,
                    reason.name,
                )
            } catch (_: Exception) { }
        }
        stopInternal(cancelUiState = true)
        _uiState.value = RingUiState(phase = SessionPhaseUi.TERMINAL)
        endHook?.invoke(sessionId, reason)
    }

    /** Полный release: players, focus, watchdogs, callbacks (правило 4, раздел 05). */
    private fun stopInternal(cancelUiState: Boolean) {
        rampJob?.cancel(); rampJob = null
        handoffJob?.cancel(); handoffJob = null
        radioBudgetJob?.cancel(); radioBudgetJob = null
        radioStallJob?.cancel(); radioStallJob = null
        radioRetryJob?.cancel(); radioRetryJob = null
        pollJob?.cancel(); pollJob = null
        val local = localPlayer
        val radio = radioPlayer
        localPlayer = null
        radioPlayer = null
        try { local?.stop() } catch (_: Throwable) { }
        try { local?.release() } catch (_: Throwable) { }
        try { radio?.stop() } catch (_: Throwable) { }
        try { radio?.release() } catch (_: Throwable) { }
        silenceProcessor = null
        silenceDetector = null
        stopVibration()
        releaseFocus()
        fallbackLatch = false
        radioVerified = false
        handoffWeight = 0.0
    }

    /** Повторяющийся гул на весь звонок; no-op без тогла или без вибромотора. */
    private fun startVibration(enabled: Boolean) {
        if (!enabled) return
        val v = context.getSystemService(Vibrator::class.java) ?: return
        if (!v.hasVibrator()) return
        vibrator = v
        // Amplitude не задаём: системный максимум — интенсивность регулирует ОС/профиль.
        v.vibrate(VibrationEffect.createWaveform(VIBRATION_PATTERN, 0))
        android.util.Log.i("AlarmPlayback", "vibration start")
    }

    private fun stopVibration() {
        try { vibrator?.cancel() } catch (_: Exception) { }
        vibrator = null
    }

    private fun requestFocus(): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager = am
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                android.util.Log.d("AlarmPlayback", "focusChange=$change")
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> onFocusLost(transient = false)
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> onFocusLost(transient = true)
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> Unit // ducking — политика ОС
                    AudioManager.AUDIOFOCUS_GAIN -> onFocusGained()
                }
            }
            .build()
        focusRequest = request
        val result = am.requestAudioFocus(request)
        android.util.Log.d("AlarmPlayback", "requestFocus result=$result")
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun releaseFocus() {
        focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun resolveSoundId(id: String): Int = when (id) {
        "calm_chime" -> app.radiorise.R.raw.calm_chime
        "morning_pulse" -> app.radiorise.R.raw.morning_pulse
        else -> app.radiorise.R.raw.gentle_alarm
    }

    private fun alarmAttributes() = ExoAudioAttributes.Builder()
        .setUsage(C.USAGE_ALARM)
        .setContentType(C.AUDIO_CONTENT_TYPE_SONIFICATION)
        .build()

    /**
     * OkHttp/Exo message часто содержит полный URL со stream-token в query.
     * В лог — только host (или короткий безопасный фрагмент без ?#).
     */
    private fun sanitizeErrorMessage(message: String?): String {
        if (message.isNullOrBlank()) return "—"
        val urlMatch = Regex("""https?://([^/\s?#]+)[^\s]*""").find(message)
        if (urlMatch != null) {
            val host = urlMatch.groupValues[1]
            return message.replace(urlMatch.value, "https://$host/…")
        }
        return message.take(160)
    }

    fun shutdown() {
        stopInternal(cancelUiState = true)
        scope.cancel()
    }
}
