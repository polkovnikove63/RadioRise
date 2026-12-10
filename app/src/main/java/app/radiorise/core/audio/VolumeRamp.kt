package app.radiorise.core.audio

import app.radiorise.core.model.RampCurve
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Единая формула громкости (раздел 05). Один источник истины для сервиса, графика и превью.
 *
 * gain — линейный коэффициент плеера 0..1, НЕ физические dB и НЕ системный уровень.
 * elapsed — из SystemClock.elapsedRealtime(), tick не суммируется.
 */
object VolumeRamp {

    /** Контрольные точки примера из ТЗ: 15%→80%, GENTLE, 300 с. */
    val SPEC_EXAMPLE_CHECKPOINTS = listOf(0.0, 75.0, 150.0, 225.0, 300.0) to
            listOf(0.15, 0.190625, 0.3125, 0.515625, 0.80)

    /**
     * @param durationMs длительность нарастания; <=0 (OFF) → сразу target.
     * @param audibleElapsedMs elapsed, НЕ расходуемый во время доказанной паузы всех источников.
     * @return gain 0..1; округление НЕ выполняется на каждом тике (UI округляет отдельно).
     */
    fun gain(
        curve: RampCurve,
        startPercent: Int,
        targetPercent: Int,
        durationMs: Long,
        audibleElapsedMs: Long,
    ): Double {
        require(startPercent in 0..100) { "startPercent" }
        require(targetPercent in 1..100) { "targetPercent" }
        if (durationMs <= 0) return clamp(targetPercent / 100.0)
        val p = clamp(audibleElapsedMs.toDouble() / durationMs.toDouble())
        val k = when (curve) {
            RampCurve.GENTLE -> p * p
            RampCurve.LINEAR -> p
            RampCurve.SMOOTH -> p * p * (3.0 - 2.0 * p)
        }
        return clamp((startPercent + (targetPercent - startPercent) * k) / 100.0)
    }

    /** Отрицательный/поздний elapsed клампится: за пределами duration — target. */
    fun gainClampedElapsed(
        curve: RampCurve,
        startPercent: Int,
        targetPercent: Int,
        durationMs: Long,
        audibleElapsedMs: Long,
    ): Double = gain(curve, startPercent, targetPercent, durationMs, max(0, audibleElapsedMs))

    /** Процент для UI (может округляться отдельно от service-расчёта). */
    fun percent(gain: Double): Int = (gain * 100.0).roundToInt().coerceIn(0, 100)

    /**
     * Перекрёстный handoff local/radio (раздел 05, правило 2):
     * local=g*(1-w), radio=g*w, w: 0→1 за 0.75–1.5 с; суммарный коэффициент <= g.
     */
    fun crossfadeWeights(gain: Double, w: Double): Pair<Double, Double> {
        val wClamped = clamp(w)
        return (gain * (1.0 - wClamped)) to (gain * wClamped)
    }

    /** Быстрый возврат локального gain при отказе радио — без ожидания долгой подготовки. */
    const val HANDOFF_FADE_MIN_MS = 750L
    const val HANDOFF_FADE_MAX_MS = 1500L

    private fun clamp(v: Double): Double = min(1.0, max(0.0, v))
}
