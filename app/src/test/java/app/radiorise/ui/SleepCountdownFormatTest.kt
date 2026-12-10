package app.radiorise.ui

import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Test

/** Формат обратного отсчёта «сколько осталось спать». */
class SleepCountdownFormatTest {

    @Test fun `less than a minute`() {
        assertEquals("меньше минуты", formatRemaining(Duration.ofSeconds(59)))
    }

    @Test fun `negative remaining also under a minute`() {
        // Snooze-сигнал мог прозвенеть между тиками — отрицательный остаток не должен падать.
        assertEquals("меньше минуты", formatRemaining(Duration.ofSeconds(-45)))
    }

    @Test fun `exactly a minute`() {
        assertEquals("1 мин", formatRemaining(Duration.ofMinutes(1)))
    }

    @Test fun `minutes only`() {
        assertEquals("23 мин", formatRemaining(Duration.ofMinutes(23)))
    }

    @Test fun `hour without minutes`() {
        assertEquals("2 ч", formatRemaining(Duration.ofMinutes(120)))
    }

    @Test fun `hour with minutes`() {
        assertEquals("7 ч 23 мин", formatRemaining(Duration.ofMinutes(443)))
    }

    @Test fun `overnight window`() {
        // Классический сон: легли в 23:40, будильник в 07:15 → 7 ч 35 мин.
        assertEquals("7 ч 35 мин", formatRemaining(Duration.ofMinutes(455)))
    }
}
