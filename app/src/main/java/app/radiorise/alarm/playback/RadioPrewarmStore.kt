package app.radiorise.alarm.playback

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.AudioAttributes as ExoAudioAttributes
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.radiorise.core.audio.PcmSilenceProcessor
import app.radiorise.core.audio.SilenceDetector
import app.radiorise.data.remote.NetworkFactory
import java.util.concurrent.atomic.AtomicReference

/**
 * Тихий prewarm радио за ~10 с до звонка: ExoPlayer на volume=0.
 * В момент ring координатор забирает плеер (take) — без повторного TLS/буфера.
 */
object RadioPrewarmStore {

    data class Holder(
        val eventId: String,
        val alarmId: String,
        val url: String,
        val player: ExoPlayer,
        val processor: PcmSilenceProcessor,
        @Volatile var verified: Boolean,
    )

    private val ref = AtomicReference<Holder?>(null)

    fun put(holder: Holder) {
        val prev = ref.getAndSet(holder)
        if (prev != null && prev.player !== holder.player) {
            releaseQuietly(prev.player)
        }
        android.util.Log.i(
            "AlarmPlayback",
            "prewarm stored event=${holder.eventId} host=${runCatching { android.net.Uri.parse(holder.url).host }.getOrNull()}",
        )
    }

    /** Забрать holder под звонок, если event/url совпадают. */
    fun take(eventId: String?, url: String?): Holder? {
        val cur = ref.get() ?: return null
        if (eventId != null && cur.eventId != eventId) return null
        if (url != null && cur.url != url) return null
        return if (ref.compareAndSet(cur, null)) cur else null
    }

    fun clear(eventId: String? = null, releasePlayer: Boolean = true) {
        val cur = ref.get() ?: return
        if (eventId != null && cur.eventId != eventId) return
        if (!ref.compareAndSet(cur, null)) return
        if (releasePlayer) releaseQuietly(cur.player)
        android.util.Log.i("AlarmPlayback", "prewarm cleared event=${cur.eventId}")
    }

    fun peekEventId(): String? = ref.get()?.eventId

    private fun releaseQuietly(player: ExoPlayer) {
        try {
            player.stop()
        } catch (_: Throwable) {
        }
        try {
            player.release()
        } catch (_: Throwable) {
        }
    }

    /** За сколько до wall будильника будим prewarm. */
    const val LEAD_MS = 10_000L
    /** Сколько держим FGS prewarm после старта (lead + запас на ring). */
    const val KEEP_ALIVE_MS = 18_000L

    /**
     * Собрать silent radio Exo с PCM-процессором (тот же путь, что AlarmCoordinator).
     * volume=0; playWhenReady=true — буфер греется без слышимого сигнала.
     */
    fun buildSilentPlayer(context: Context, url: String): Pair<ExoPlayer, PcmSilenceProcessor> {
        val processor = PcmSilenceProcessor()
        val dataSourceFactory = OkHttpDataSource.Factory(NetworkFactory.sharedStreamingOkHttp)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val player = ExoPlayer.Builder(context)
            .setAudioAttributes(
                ExoAudioAttributes.Builder()
                    .setUsage(C.USAGE_ALARM)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SONIFICATION)
                    .build(),
                /* handleAudioFocus = */ false,
            )
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setMediaSourceFactory(mediaSourceFactory)
            .setRenderersFactory(object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ) = DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(processor))
                    .build()
            })
            .build()
        val mediaItem = MediaItem.fromUri(url)
        player.volume = 0f
        val segment = android.net.Uri.parse(url).lastPathSegment?.lowercase().orEmpty()
        val hls = segment.endsWith(".m3u8") || segment.endsWith(".m3u")
        if (hls) {
            player.setMediaSource(HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem))
        } else {
            player.setMediaItem(mediaItem)
        }
        player.prepare()
        player.playWhenReady = true
        return player to processor
    }

    fun wireVerify(holder: Holder) {
        holderVerifyDetectors[holder.eventId] = SilenceDetector(
            onVerified = {
                holder.verified = true
                android.util.Log.i("AlarmPlayback", "prewarm verified event=${holder.eventId}")
            },
            onSilence = { },
        )
    }

    private val holderVerifyDetectors = java.util.concurrent.ConcurrentHashMap<String, SilenceDetector>()

    fun pollVerify(holder: Holder) {
        val detector = holderVerifyDetectors[holder.eventId] ?: return
        val windows = holder.processor.pollAggregates()
        windows.forEach { detector.onWindow(PcmSilenceProcessor.WINDOW_MS.toLong(), it.dbfs) }
        if (holder.verified) holderVerifyDetectors.remove(holder.eventId)
    }

    fun dropVerify(eventId: String) {
        holderVerifyDetectors.remove(eventId)
    }
}
