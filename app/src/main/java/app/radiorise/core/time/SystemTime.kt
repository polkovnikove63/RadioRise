package app.radiorise.core.time

import android.os.SystemClock
import java.time.ZoneId

/** Системные реализации. Ramp/автостоп — только monotonic (правило 1 раздела 05). */
object SystemTime {
    val monotonic: MonotonicClock = object : MonotonicClock {
        override fun elapsedRealtimeMillis(): Long = SystemClock.elapsedRealtime()
    }
    val wall: WallClock = object : WallClock {
        override fun nowMillis(): Long = System.currentTimeMillis()
    }
    val zone: ZoneProvider = object : ZoneProvider {
        override fun zone(): ZoneId = ZoneId.systemDefault()
    }
}
