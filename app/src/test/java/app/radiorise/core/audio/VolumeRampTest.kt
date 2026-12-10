package app.radiorise.core.audio

import app.radiorise.core.model.RampCurve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T02–T05 (раздел 05 / 7.2): единая формула громкости.
 */
class VolumeRampTest {

    private fun gain(
        curve: RampCurve,
        start: Int,
        target: Int,
        durationMs: Long,
        elapsedMs: Long,
    ): Double = VolumeRamp.gain(curve, start, target, durationMs, elapsedMs)

    // ---- T02: контрольные точки примера из ТЗ ----

    @Test
    fun `T02 spec example checkpoints - 15 to 80 percent GENTLE 300s`() {
        val (seconds, expected) = VolumeRamp.SPEC_EXAMPLE_CHECKPOINTS
        seconds.zip(expected).forEach { (t, expectedGain) ->
            val actual = gain(RampCurve.GENTLE, 15, 80, 300_000L, (t * 1000).toLong())
            assertEquals("t=${t}s", expectedGain, actual, 1e-9)
        }
    }

    @Test
    fun `T02 spec example - percent UI matches gain`() {
        val (seconds, _) = VolumeRamp.SPEC_EXAMPLE_CHECKPOINTS
        // Последняя точка — 80%.
        val endGain = gain(RampCurve.GENTLE, 15, 80, 300_000L, (seconds.last() * 1000).toLong())
        assertEquals(80, VolumeRamp.percent(endGain))
        // Начало — 15%.
        assertEquals(15, VolumeRamp.percent(gain(RampCurve.GENTLE, 15, 80, 300_000L, 0L)))
    }

    // ---- T03: кривые ----

    @Test
    fun `T03 GENTLE is quadratic below linear at midpoint`() {
        val gentle = gain(RampCurve.GENTLE, 0, 100, 100_000L, 50_000L)
        assertEquals(0.25, gentle, 1e-9) // p=0.5 → p*p=0.25
    }

    @Test
    fun `T03 LINEAR is identity at midpoint`() {
        val linear = gain(RampCurve.LINEAR, 0, 100, 100_000L, 50_000L)
        assertEquals(0.5, linear, 1e-9)
    }

    @Test
    fun `T03 SMOOTH is smoothstep at midpoint`() {
        val smooth = gain(RampCurve.SMOOTH, 0, 100, 100_000L, 50_000L)
        assertEquals(0.5, smooth, 1e-9) // p*p*(3-2p) = 0.25*2 = 0.5
    }

    @Test
    fun `T03 SMOOTH starts and ends with zero slope`() {
        // smoothstep(0.25) < 0.25 < smoothstep(0.75): S-образность.
        val q1 = gain(RampCurve.SMOOTH, 0, 100, 100_000L, 25_000L)
        val q3 = gain(RampCurve.SMOOTH, 0, 100, 100_000L, 75_000L)
        assertTrue(q1 < 0.25)
        assertTrue(q3 > 0.75)
    }

    // ---- T04: OFF / границы / клампы ----

    @Test
    fun `T04 OFF duration jumps straight to target`() {
        assertEquals(0.8, gain(RampCurve.LINEAR, 15, 80, 0L, 123L), 1e-9)
        assertEquals(0.8, gain(RampCurve.GENTLE, 15, 80, -5_000L, 0L), 1e-9)
    }

    @Test
    fun `T04 elapsed beyond duration clamps to target`() {
        assertEquals(0.8, gainClamped(RampCurve.LINEAR, 15, 80, 100_000L, 150_000L), 1e-9)
    }

    @Test
    fun `T04 negative elapsed treated as zero`() {
        assertEquals(0.15, gainClamped(RampCurve.LINEAR, 15, 80, 100_000L, -10L), 1e-9)
    }

    @Test
    fun `T04 gain stays within bounds and requires valid percents`() {
        assertEquals(0.0, gain(RampCurve.LINEAR, 0, 100, 100_000L, 0L), 1e-9)
        assertEquals(1.0, gain(RampCurve.LINEAR, 0, 100, 100_000L, 100_000L), 1e-9)
        // target = 0 запрещён (будильник обязан быть слышимым).
        val rejected = runCatching { gain(RampCurve.LINEAR, 0, 0, 100_000L, 0L) }
        assertTrue(rejected.isFailure)
        val badStart = runCatching { gain(RampCurve.LINEAR, 101, 80, 100_000L, 0L) }
        assertTrue(badStart.isFailure)
    }

    private fun gainClamped(
        curve: RampCurve,
        start: Int,
        target: Int,
        durationMs: Long,
        elapsedMs: Long,
    ): Double = VolumeRamp.gainClampedElapsed(curve, start, target, durationMs, elapsedMs)

    // ---- T05: пауза не расходует audible-время (косвенно: формула получает уже скорректированный elapsed) ----

    @Test
    fun `T05 paused elapsed does not advance progress`() {
        // 100 c реального времени, из них 60 c пауза → audible = 40 c из 200 c.
        val audibleMs = 100_000L - 60_000L
        val p = gain(RampCurve.LINEAR, 0, 100, 200_000L, audibleMs)
        assertEquals(0.2, p, 1e-9)
        // Если бы пауза расходовалась (elapsed = 100 c), прогресс был бы 0.5.
        assertTrue(p < gain(RampCurve.LINEAR, 0, 100, 200_000L, 100_000L))
    }

    // ---- Crossfade handoff (раздел 05, правило 2) ----

    @Test
    fun `crossfade weights sum to gain and span 0 to 1`() {
        val g = 0.7
        val (localStart, radioStart) = VolumeRamp.crossfadeWeights(g, 0.0)
        assertEquals(g, localStart, 1e-9)
        assertEquals(0.0, radioStart, 1e-9)

        val (localEnd, radioEnd) = VolumeRamp.crossfadeWeights(g, 1.0)
        assertEquals(0.0, localEnd, 1e-9)
        assertEquals(g, radioEnd, 1e-9)

        val (localMid, radioMid) = VolumeRamp.crossfadeWeights(g, 0.5)
        assertEquals(g, localMid + radioMid, 1e-9)

        // w вне диапазона клампится, суммарный коэффициент не превышает g.
        val (localClamped, radioClamped) = VolumeRamp.crossfadeWeights(g, 1.7)
        assertEquals(0.0, localClamped, 1e-9)
        assertEquals(g, radioClamped, 1e-9)
    }
}
