package app.radiorise.core.time

/** Монотонные часы текущей загрузки (elapsedRealtime). Wall-clock НИКОГДА не используется для ramp/автостопа. */
interface MonotonicClock {
    fun elapsedRealtimeMillis(): Long
}

/** Wall-clock для расписания. */
interface WallClock {
    fun nowMillis(): Long
}

/** Зона пользователя (systemDefault в проде, фиксированная в тестах). */
interface ZoneProvider {
    fun zone(): java.time.ZoneId
}
