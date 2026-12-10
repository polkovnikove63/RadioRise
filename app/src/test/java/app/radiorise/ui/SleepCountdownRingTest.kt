package app.radiorise.ui

import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Test

/** Дуга кольца «сколько ночи прошло»: полный круг = 24 ч. */
class SleepCountdownRingTest {

    @Test fun `overnight sleep about 13 hours shows visible arc`() {
        // Легли ~19:00, сигнал в 08:10 → 13 ч 10 мин = 790 мин → 650/1440 ≈ 0.451.
        assertEquals(0.4514f, ringProgress(Duration.ofMinutes(790)), 0.001f)
    }

    @Test fun `typical 8 hour sleep is two thirds`() {
        assertEquals(1f - 480f / 1440f, ringProgress(Duration.ofHours(8)), 0.0001f)
    }

    @Test fun `just before signal is full`() {
        // 30 сек: toMinutes() = 0 → дуга ровно полная.
        assertEquals(1f, ringProgress(Duration.ofSeconds(30)), 0.0001f)
    }

    @Test fun `signal passed clamps to full`() {
        // Отрицательный остаток: snooze прозвенел между тиками.
        assertEquals(1f, ringProgress(Duration.ofSeconds(-45)), 0.0001f)
    }

    @Test fun `exactly 24 hours clamps to empty`() {
        assertEquals(0f, ringProgress(Duration.ofHours(24)), 0.0001f)
    }

    @Test fun `far one-shot next week clamps to empty`() {
        assertEquals(0f, ringProgress(Duration.ofDays(7)), 0.0001f)
    }
}
