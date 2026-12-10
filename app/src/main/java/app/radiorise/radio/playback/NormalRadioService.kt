package app.radiorise.radio.playback

import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import app.radiorise.data.remote.NetworkFactory

/**
 * NormalRadioService (8.1): Media3 MediaSessionService, USAGE_MEDIA, обычные системные
 * media controls. Пауза живого эфира = stop + новое подключение (04.4).
 * При активном будильнике аудиокоординация останавливает это воспроизведение.
 */
class NormalRadioService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var player: ExoPlayer? = null

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true, // документированный Media3 focus handling для MEDIA
            )
            // Выдёргивание наушников — пауза (иначе эфир продолжает играть на динамике).
            .setHandleAudioBecomingNoisy(true)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(OkHttpDataSource.Factory(NetworkFactory.sharedStreamingOkHttp))
            )
            .build()
        this.player = player
        // Listener: ошибка/конец потока — сервис больше не нужен (пауза живого эфира = stop,
        // возобновления нет по 02); без него сервис висит в foreground со stale-нотификацией.
        // Тот же listener ведёт UI-состояние (04.4): В эфире / Подключение / Ошибка.
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                // STATE_IDLE приходит и при setMediaItem() на живом плеере (переключение
                // станции) — гасить сервис можно только если играть больше не собираются:
                // stop() сбрасывает playWhenReady, а переключение всегда готовит новый поток.
                val abandoned = playbackState == Player.STATE_ENDED ||
                        (playbackState == Player.STATE_IDLE && !player.playWhenReady)
                if (abandoned) {
                    stopSelf()
                } else if (playbackState == Player.STATE_READY && player.isPlaying) {
                    RadioPlayback.update(RadioPlayback.Status.PLAYING)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) RadioPlayback.update(RadioPlayback.Status.PLAYING)
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // Ошибка должна дожить до мини-плеера: idle() в onDestroy её не затирает.
                RadioPlayback.update(RadioPlayback.Status.ERROR)
                stopSelf()
            }
        })
        mediaSession = MediaSession.Builder(this, player).build()
        NormalRadioService.instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // START_STICKY-рестарт: система требует startForeground в течение таймаута,
            // иначе ForegroundServiceDidNotStartInTimeException. Играть нечего —
            // выходим в foreground и сразу гасим сервис (START_NOT_STICKY).
            app.radiorise.alarm.notification.Notifications.ensureChannels(this)
            val restartNotification = androidx.core.app.NotificationCompat.Builder(
                this,
                app.radiorise.alarm.notification.Notifications.CHANNEL_MEDIA,
            )
                .setSmallIcon(app.radiorise.R.drawable.ic_launcher_foreground)
                .setOngoing(true)
                .build()
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    app.radiorise.alarm.notification.Notifications.NOTIFICATION_ID_MEDIA,
                    restartNotification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(
                    app.radiorise.alarm.notification.Notifications.NOTIFICATION_ID_MEDIA,
                    restartNotification,
                )
            }
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_PLAY -> {
                val url = intent.getStringExtra(EXTRA_URL)
                // Guard URL + stopSelf(): иначе при невалидном/запрещённом URL плеер
                // не выйдет в foreground и сервис упадёт по FGS-таймауту.
                val allowed = url != null &&
                        app.radiorise.data.remote.HostGuard.checkHttpsUrl(url) is
                        app.radiorise.data.remote.HostGuard.Check.Allowed
                if (!allowed) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val title = intent.getStringExtra(EXTRA_TITLE)
                val p = player
                if (p == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                // FGS-гарантия (8.1): Media3 промотирует сервис в foreground только при
                // активном воспроизведении; зависший prepare не уложился бы в лимит
                // startForegroundService. Выходим в foreground немедленно — далее Media3
                // подменит нотификацию своей media-нотификацией.
                app.radiorise.alarm.notification.Notifications.ensureChannels(this)
                val bootNotification = androidx.core.app.NotificationCompat.Builder(
                    this,
                    app.radiorise.alarm.notification.Notifications.CHANNEL_MEDIA,
                )
                    .setSmallIcon(app.radiorise.R.drawable.ic_launcher_foreground)
                    .setContentTitle(title ?: getString(app.radiorise.R.string.tab_radio))
                    .setOngoing(true)
                    .build()
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    startForeground(
                        app.radiorise.alarm.notification.Notifications.NOTIFICATION_ID_MEDIA,
                        bootNotification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                } else {
                    startForeground(
                        app.radiorise.alarm.notification.Notifications.NOTIFICATION_ID_MEDIA,
                        bootNotification,
                    )
                }
                p.setMediaItem(MediaItem.fromUri(url))
                p.prepare()
                p.playWhenReady = true
                RadioPlayback.connecting(url, title)
            }
            ACTION_STOP -> player?.stop()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        player = null
        // Ошибка не стирается: мини-плеер показывает её до следующего play/крестика.
        if (RadioPlayback.state.value.status != RadioPlayback.Status.ERROR) {
            RadioPlayback.idle()
        }
        if (NormalRadioService.instance === this) NormalRadioService.instance = null
        super.onDestroy()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    companion object {
        const val ACTION_PLAY = "app.radiorise.radio.PLAY"
        const val ACTION_STOP = "app.radiorise.radio.STOP"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"

        /** Живой экземпляр сервиса: прямой stopSelf() из будильника без service-start ограничений. */
        @Volatile
        internal var instance: NormalRadioService? = null

        /** Обычное радио останавливается перед звонком и не возобновляется автоматически (02). */
        fun play(context: android.content.Context, url: String, title: String? = null) {
            val intent = Intent(context, NormalRadioService::class.java)
                .setAction(ACTION_PLAY)
                .putExtra(EXTRA_URL, url)
            title?.let { intent.putExtra(EXTRA_TITLE, it) }
            context.startForegroundService(intent)
        }

        /**
         * Stop рвёт сетевой поток (04.4); паузы живого эфира нет.
         * Вызывается и из UI, и из будильника (ТЗ P15: на alarm обычное радио stop).
         */
        fun stop() {
            instance?.stopSelf()
        }
    }
}
