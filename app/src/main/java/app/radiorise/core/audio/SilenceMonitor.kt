package app.radiorise.core.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * PCM SilenceMonitor (раздел 8.3) — ОБЯЗАТЕЛЬНЫЙ release gate для радио-будильника.
 *
 * Анализируется декодированный PCM ДО per-player gain (не микрофон, не запись, не сетевые метаданные).
 * Процессор пропускает данные без изменений, НЕ аллоцирует на каждом буфере сверх выходного,
 * корректно обрабатывает flush/end/reset; агрегаты передаются thread-safe, audio thread не блокируется.
 *
 * @UnstableApi изолирован в этом единственном adapter'е; при обновлении Media3 — regression test (P10).
 */
@UnstableApi
class PcmSilenceProcessor : BaseAudioProcessor() {

    /** Агрегат окна: RMS в dBFS + продвижение аудио-времени. */
    data class RmsAggregate(
        val dbfs: Double,
        val sampleCount: Long,
        val inputEnded: Boolean,
    )

    // RMS копится как double через raw long bits — одна атомарная ячейка.
    private val sumSquares = AtomicLong(0L)
    private val sampleCount = AtomicLong(0L)
    @Volatile private var ended = false

    // Media3 1.11.x: configure() пишет только pending-форматы; inputAudioFormat
    // применяется позже (flush(StreamMetadata)/reset()). Держим свой активный формат,
    // установленный в onConfigure, чтобы queueInput никогда не видел NOT_SET.
    @Volatile private var activeFormat: AudioFormat? = null

    /** Размер полного окна в сэмах (по канальному буферу); 0 — формат не настроен. */
    @Volatile private var samplesPerWindow: Long = 0L

    private val flushSink = ConcurrentLinkedQueue<RmsAggregate>()

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        // Поддерживаем 16-bit и float PCM; остальное — явно несовместимо.
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        activeFormat = inputAudioFormat
        samplesPerWindow = inputAudioFormat.sampleRate.toLong() * WINDOW_MS / 1000 *
                inputAudioFormat.channelCount
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val format = activeFormat ?: return
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        var sum = 0.0
        var count = 0L
        if (format.encoding == C.ENCODING_PCM_16BIT) {
            val shortBuffer = inputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val n = shortBuffer.remaining()
            for (i in 0 until n) {
                val s = shortBuffer.get(i) / 32768.0
                sum += s * s
            }
            count = n.toLong()
        } else {
            val floatBuffer = inputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val n = floatBuffer.remaining()
            for (i in 0 until n) {
                val s = floatBuffer.get(i).toDouble()
                sum += s * s
            }
            count = n.toLong()
        }
        // Агрегат копится под aggLock: пара (sum, count) обязана быть консистентной
        // относительно onFlush/onReset из не-audio потока. Лок без конкуренции —
        // стоимость для audio thread нулевая на практике.
        synchronized(aggLock) {
            sumSquares.updateAndGet { prev ->
                java.lang.Double.doubleToRawLongBits(java.lang.Double.longBitsToDouble(prev) + sum)
            }
            sampleCount.addAndGet(count)
        }
        // Пропуск данных БЕЗ изменений. put(inputBuffer) потребляет вход —
        // иначе DefaultAudioSink повторно подаёт тот же PCM (ложный verified).
        replaceOutputBuffer(remaining).put(inputBuffer).flip()
        drainWindows()
    }

    override fun onQueueEndOfStream() {
        synchronized(aggLock) { ended = true }
        emitTail()
    }

    override fun onFlush() {
        resetAggregates()
    }

    override fun onReset() {
        resetAggregates()
        ended = false
    }

    private fun resetAggregates() {
        synchronized(aggLock) {
            sumSquares.set(java.lang.Double.doubleToRawLongBits(0.0))
            sampleCount.set(0)
            ended = false
            flushSink.clear()
        }
    }

    /** Окна 250 мс (8.3): эмиссия всех ПОЛНЫХ окон из накопленного агрегата. */
    private fun drainWindows() {
        val spw = samplesPerWindow
        if (spw <= 0) return
        if (sampleCount.get() >= spw) emitFullWindows()
    }

    // emit/reset идут под одним локом: пара (sum, count) обязана быть консистентной,
    // даже если onFlush/onReset вызываются Media3 не с audio-потока.
    private val aggLock = Any()

    /**
     * Порционная эмиссия: очередь может отстать от аудио-потока, и за один queueInput
     * накапливается >250 мс. Раньше всё накопленное схлопывалось в ОДНО окно, а консьюмер
     * считал его за 250 мс — время тишины/звука недосчитывалось. Теперь накапливаемый
     * агрегат делится на полные окна; недозаполненный хвост остаётся до следующей порции.
     * RMS у равных долей совпадает с общим, поэтому каждое окно получает общий dBFS.
     */
    private fun emitFullWindows() {
        val spw = samplesPerWindow
        if (spw <= 0) return
        synchronized(aggLock) {
            val total = sampleCount.get()
            if (total < spw) return
            val sum = java.lang.Double.longBitsToDouble(sumSquares.get())
            val rms = sqrt(sum / total)
            val dbfs = 20.0 * log10(maxOf(rms, 1e-9))
            val fullWindows = (total / spw).toInt()
            val emitted = fullWindows * spw
            // Списываем только излучённую долю; хвост (сэмлы и пропорциональный RMS) остаётся.
            val share = emitted.toDouble() / total
            sumSquares.set(java.lang.Double.doubleToRawLongBits(sum * (1.0 - share)))
            sampleCount.set(total - emitted)
            repeat(fullWindows) {
                flushSink.add(RmsAggregate(dbfs, spw, ended))
                if (flushSink.size > 8) flushSink.poll()
            }
        }
    }

    /** Конец потока: остаток хвоста уходит одним финальным окном с inputEnded. */
    private fun emitTail() {
        synchronized(aggLock) {
            val count = sampleCount.get()
            if (count <= 0) return
            val sum = java.lang.Double.longBitsToDouble(sumSquares.get())
            val rms = sqrt(sum / count)
            val dbfs = 20.0 * log10(maxOf(rms, 1e-9))
            sumSquares.set(java.lang.Double.doubleToRawLongBits(0.0))
            sampleCount.set(0)
            flushSink.add(RmsAggregate(dbfs, count, ended))
            if (flushSink.size > 8) flushSink.poll()
        }
    }

    /** UI/service-сторона: забрать готовые окна (thread-safe, из не-audio потока). */
    fun pollAggregates(): List<RmsAggregate> {
        val result = ArrayList<RmsAggregate>(flushSink.size)
        while (true) flushSink.poll()?.let { result.add(it) } ?: break
        return result
    }

    companion object {
        const val WINDOW_MS = 250
        // Пороги — исходные параметры для калибровки, НЕ медицинский порог (8.3).
        // Audible −55: некоторые станции начинают с тихого джингла — −50 давал
        // ложный «не аудибл»; настоящая мёртвая тишина всё равно ниже −55.
        const val AUDIBLE_THRESHOLD_DBFS = -55.0
        const val SILENCE_THRESHOLD_DBFS = -55.0
        // Верификация 3 с: окно подтверждения живого сигнала до handoff.
        /** Было 3000: на звонке это +connect давало ~3.5 с слышимого local до handoff. */
        const val AUDIBLE_CONFIRM_MS = 1000L
        const val SILENCE_TRIGGER_MS = 8000L
    }
}

/**
 * Детектор состояния радио по агрегатам: verified после 3 c подтверждённого сигнала
 * (> −55 dBFS); silence при ≥8 c непрерывно < −55 dBFS. Гистерезис, reset на discontinuity.
 */
class SilenceDetector(
    private val onVerified: () -> Unit,
    private val onSilence: () -> Unit,
) {
    private var audibleMs = 0L
    private var silenceMs = 0L
    private var verified = false

    fun onWindow(windowMs: Long, dbfs: Double) {
        if (verified) {
            if (dbfs < PcmSilenceProcessor.SILENCE_THRESHOLD_DBFS) {
                silenceMs += windowMs
                if (silenceMs >= PcmSilenceProcessor.SILENCE_TRIGGER_MS) {
                    onSilence()
                    silenceMs = 0
                }
            } else {
                silenceMs = 0
            }
        } else {
            if (dbfs > PcmSilenceProcessor.AUDIBLE_THRESHOLD_DBFS) {
                audibleMs += windowMs
                if (audibleMs >= PcmSilenceProcessor.AUDIBLE_CONFIRM_MS) {
                    verified = true
                    onVerified()
                }
            } else {
                // Сигнал не подтверждён — счётчик сбрасывается (гистерезис).
                audibleMs = 0
            }
        }
    }

    /** Reset на discontinuity/format change (8.3). */
    fun reset() {
        audibleMs = 0
        silenceMs = 0
        verified = false
    }

    val isVerified: Boolean get() = verified
}
