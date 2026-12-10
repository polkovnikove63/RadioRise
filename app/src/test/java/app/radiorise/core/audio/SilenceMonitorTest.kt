package app.radiorise.core.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P10 (regression, раздел 8.3): контракт Media3 `BaseAudioProcessor` на текущей версии
 * (1.11.1) + поведение `PcmSilenceProcessor` и `SilenceDetector`.
 *
 * При обновлении Media3 этот тест ловит изменение сигнатур
 * (`configure`/`queueInput`/`queueEndOfStream`/`onConfigure`) и семантики passthrough.
 */
class SilenceMonitorTest {

    private fun format16(
        sampleRate: Int = 48_000,
        channels: Int = 2,
    ) = AudioFormat(sampleRate, channels, C.ENCODING_PCM_16BIT)

    private fun pcmBuffer(sampleRate: Int, channels: Int, windowMs: Int, amplitude: Double): ByteBuffer {
        val samplesPerWindow = sampleRate * windowMs / 1000 * channels
        val buffer = ByteBuffer.allocate(samplesPerWindow * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samplesPerWindow) {
            // Полный период на окно — RMS = amplitude / sqrt(2).
            val v = amplitude * Math.sin(2.0 * Math.PI * i / (samplesPerWindow / channels))
            buffer.putShort((v * Short.MAX_VALUE).toInt().toShort())
        }
        buffer.flip()
        return buffer
    }

    // ---- P10: контракт BaseAudioProcessor ----

    @Test
    fun `P10 configure passes through pcm16 and float rejects others`() {
        val processor = PcmSilenceProcessor()
        processor.configure(format16())
        processor.configure(AudioFormat(44_100, 1, C.ENCODING_PCM_FLOAT))
        assertThrows(UnhandledAudioFormatException::class.java) {
            processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_8BIT))
        }
    }

    @Test
    fun `P10 queueInput passes data through unchanged`() {
        val format = format16()
        val processor = PcmSilenceProcessor()
        processor.configure(format)

        val input = pcmBuffer(format.sampleRate, format.channelCount, 10, 0.5)
        val expected = input.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()

        processor.queueInput(input)
        // Вход должен быть потреблён — иначе Media3 повторно подаст тот же PCM.
        assertEquals(0, input.remaining())
        val output = processor.getOutput()
        val actual = output.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()

        assertEquals(expected.remaining(), actual.remaining())
        for (i in 0 until expected.remaining()) {
            assertEquals("sample#$i", expected.get(i), actual.get(i))
        }
    }

    @Test
    fun `P10 queueEndOfStream emits residual window`() {
        val format = format16()
        val processor = PcmSilenceProcessor()
        processor.configure(format)

        // Меньше полного окна (250 мс): агрегат выйдет только по end-of-stream.
        val input = pcmBuffer(format.sampleRate, format.channelCount, 100, 0.5)
        processor.queueInput(input)
        assertTrue(processor.pollAggregates().isEmpty())

        processor.queueEndOfStream()
        val aggregates = processor.pollAggregates()
        assertEquals(1, aggregates.size)
        assertTrue(aggregates.single().inputEnded)
        // RMS синуса 0.5 амплитуды ≈ 0.5/√2 → dBFS ≈ −9.
        assertEquals(-9.0, aggregates.single().dbfs, 1.0)
    }

    @Test
    fun `P10 flush and reset clear aggregates`() {
        val format = format16()
        val processor = PcmSilenceProcessor()
        processor.configure(format)

        processor.queueInput(pcmBuffer(format.sampleRate, format.channelCount, 100, 0.5))
        processor.flush()
        processor.queueEndOfStream()
        // После flush агрегат пуст — emitWindow по ended не выдаёт окно без сэмплов.
        assertEquals(0, processor.pollAggregates().size)

        processor.reset()
        processor.queueInput(pcmBuffer(format.sampleRate, format.channelCount, 250, 0.5))
        assertEquals(1, processor.pollAggregates().size)
    }

    @Test
    fun `P10 window of 250ms yields one aggregate per full window`() {
        val format = format16()
        val processor = PcmSilenceProcessor()
        processor.configure(format)

        repeat(2) { processor.queueInput(pcmBuffer(format.sampleRate, format.channelCount, 250, 0.3)) }
        val aggregates = processor.pollAggregates()
        assertEquals(2, aggregates.size)
        assertFalse(aggregates[0].inputEnded)
    }

    // ---- SilenceDetector: гистерезис verified/silence ----

    private fun detector(): Pair<SilenceDetector, MutableList<String>> {
        val events = mutableListOf<String>()
        val d = SilenceDetector(
            onVerified = { events.add("verified") },
            onSilence = { events.add("silence") },
        )
        return d to events
    }

    @Test
    fun `detector verifies after AUDIBLE_CONFIRM_MS of audible signal`() {
        val (d, events) = detector()
        // 1000 мс / 250 = 4 окна → verified на 4-м.
        repeat(3) { d.onWindow(250, -40.0) }
        assertTrue(events.isEmpty())
        d.onWindow(250, -40.0)
        assertEquals(listOf("verified"), events)
        assertTrue(d.isVerified)
    }

    @Test
    fun `detector hysteresis - interrupted confirmation resets counter`() {
        val (d, events) = detector()
        repeat(3) { d.onWindow(250, -40.0) } // 750 мс
        d.onWindow(250, -70.0) // тишина прервала подтверждение
        repeat(3) { d.onWindow(250, -40.0) } // снова 750 мс — недостаточно
        assertTrue(events.isEmpty())
        d.onWindow(250, -40.0) // +250 мс → 1000 мс непрерывно
        assertEquals(listOf("verified"), events)
    }

    @Test
    fun `detector triggers silence after 8s below threshold once verified`() {
        val (d, events) = detector()
        // Сразу verified (для этого кейса подтверждаем громкими окнами).
        repeat(4) { d.onWindow(250, -40.0) }
        assertEquals(listOf("verified"), events)

        // 31 окно тишины = 7750 мс — ещё не срабатывает.
        repeat(31) { d.onWindow(250, -60.0) }
        assertFalse(events.contains("silence"))
        // 32-е окно: суммарно 8000 мс → silence.
        d.onWindow(250, -60.0)
        assertEquals(listOf("verified", "silence"), events)
    }

    @Test
    fun `detector silence counter resets on audible between windows`() {
        val (d, events) = detector()
        repeat(4) { d.onWindow(250, -40.0) }
        // 20 тишины + 1 громкое + 20 тишины: ни разу 32 подряд.
        repeat(20) { d.onWindow(250, -60.0) }
        d.onWindow(250, -40.0)
        repeat(20) { d.onWindow(250, -60.0) }
        assertFalse(events.contains("silence"))
    }

    @Test
    fun `detector reset clears both counters and verification`() {
        val (d, events) = detector()
        repeat(4) { d.onWindow(250, -40.0) }
        assertTrue(d.isVerified)
        d.reset()
        assertFalse(d.isVerified)
        // После reset подтверждение снова требует AUDIBLE_CONFIRM_MS (1000).
        repeat(3) { d.onWindow(250, -40.0) }
        assertTrue(events.size == 1) // только первый verified
        d.onWindow(250, -40.0)
        assertEquals(2, events.size)
    }
}
