package app.radiorise.core.time

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T01 (раздел 7.1): чистая логика следующего запуска — повторы, one-shot, DST.
 */
class NextOccurrenceTest {

    // Фиксированная зона без DST: все обычные кейсы детерминированы.
    private val zone: ZoneId = ZoneOffset.UTC

    private fun at(y: Int, m: Int, d: Int, h: Int, min: Int): ZonedDateTime =
        ZonedDateTime.of(LocalDateTime.of(LocalDate.of(y, m, d), LocalTime.of(h, min)), zone)

    // ---- Повторы ----

    @Test
    fun `repeat today after now - fires today`() {
        val now = at(2026, 12, 2, 6, 0) // среда
        // Ср = bit2 (0b100)
        val next = NextOccurrence.nextRepeat(now, 7, 30, 0b100)!!
        assertEquals(LocalDateTime.of(2026, 12, 2, 7, 30), next.toLocalDateTime())
    }

    @Test
    fun `repeat today before now - fires next matching day`() {
        val now = at(2026, 12, 2, 8, 0) // среда, уже 07:30 прошло
        val next = NextOccurrence.nextRepeat(now, 7, 30, 0b100)!!
        // следующая среда — 9 декабря
        assertEquals(LocalDateTime.of(2026, 12, 9, 7, 30), next.toLocalDateTime())
    }

    @Test
    fun `every day mask - next is tomorrow at same time`() {
        val now = at(2026, 12, 4, 23, 0) // пятница
        val next = NextOccurrence.nextRepeat(now, 6, 0, 0b0111_1111)!!
        assertEquals(LocalDateTime.of(2026, 12, 5, 6, 0), next.toLocalDateTime())
    }

    @Test
    fun `bit0 is monday bit6 is sunday`() {
        // Пятница 2026-12-04: только Вс (bit6) → воскресенье 6 декабря.
        val fri = at(2026, 12, 4, 12, 0)
        val sunday = NextOccurrence.nextRepeat(fri, 9, 0, 0b100_0000)!!
        assertEquals(LocalDateTime.of(2026, 12, 6, 9, 0), sunday.toLocalDateTime())

        // Только Пн (bit0) → понедельник 7 декабря.
        val monday = NextOccurrence.nextRepeat(fri, 9, 0, 0b1)!!
        assertEquals(LocalDateTime.of(2026, 12, 7, 9, 0), monday.toLocalDateTime())
    }

    @Test
    fun `invalid masks rejected`() {
        assertFalse(NextOccurrence.isValidMask(0b1000_0000))
        assertFalse(NextOccurrence.isValidMask(-1))
        assertTrue(NextOccurrence.isValidMask(0b0111_1111))
        assertTrue(NextOccurrence.isValidMask(0))
    }

    // ---- One-shot ----

    @Test
    fun `one-shot in future today stays today`() {
        val now = at(2026, 12, 6, 6, 0)
        val next = NextOccurrence.nextOneShot(now, LocalDate.of(2026, 12, 6), 7, 0)
        assertEquals(LocalDateTime.of(2026, 12, 6, 7, 0), next.toLocalDateTime())
    }

    @Test
    fun `one-shot missed today moves to TOMORROW not plus24h`() {
        val now = at(2026, 12, 6, 8, 0)
        val next = NextOccurrence.nextOneShot(now, LocalDate.of(2026, 12, 6), 7, 0)
        assertEquals(LocalDateTime.of(2026, 12, 7, 7, 0), next.toLocalDateTime())
    }

    @Test
    fun `one-shot universal next delegates by mask`() {
        val now = at(2026, 12, 6, 8, 0)
        // repeatMask = 0 → one-shot путь
        val viaNext = NextOccurrence.next(now, 7, 0, 0, LocalDate.of(2026, 12, 6))!!
        assertEquals(LocalDateTime.of(2026, 12, 7, 7, 0), viaNext.toLocalDateTime())
        // repeatMask != 0 → repeat путь (игнорирует oneShotDate)
        val viaRepeat = NextOccurrence.next(now, 7, 0, 0b1, null)!!
        assertEquals(LocalDateTime.of(2026, 12, 7, 7, 0), viaRepeat.toLocalDateTime())
        assertNull(NextOccurrence.next(now, 7, 0, 0, null))
    }

    // ---- DST ----

    @Test
    fun `dst gap shifts forward by gap length`() {
        // Зона с DST: переход 2026-03-08 в America/New_York, 02:00→03:00 (gap 02:00..02:59).
        val ny = ZoneId.of("America/New_York")
        val now = ZonedDateTime.of(LocalDateTime.of(2026, 3, 8, 1, 0), ny)
        val next = NextOccurrence.nextOneShot(now, LocalDate.of(2026, 3, 8), 2, 30)
        // Несуществующее 02:30 → сдвиг на длину gap: 03:30 локального времени.
        assertEquals(LocalDateTime.of(2026, 3, 8, 3, 30), next.toLocalDateTime())
        // Момент реально существует и в будущем.
        assertTrue(next.toInstant().toEpochMilli() > now.toInstant().toEpochMilli())
    }

    @Test
    fun `dst overlap picks earlier offset - one fire per date`() {
        // Осенний переход 2026-11-01 в New York: 01:30 существует дважды.
        val ny = ZoneId.of("America/New_York")
        val now = ZonedDateTime.of(LocalDateTime.of(2026, 10, 31, 12, 0), ny)
        val next = NextOccurrence.nextOneShot(now, LocalDate.of(2026, 11, 1), 1, 30)
        // Ранний offset (EDT, -04:00) выбран.
        assertEquals(ZoneOffset.ofHours(-4), next.offset)
    }

    // ---- Смена зоны ----

    @Test
    fun `zone change keeps local date-time or MISSED`() {
        val original = ZonedDateTime.of(
            LocalDateTime.of(2026, 12, 7, 7, 0), ZoneId.of("Europe/Moscow"),
        )
        // Пользователь улетел в Нью-Йорк: 07:00 7 декабря там ещё в будущем.
        val nyNow = ZonedDateTime.of(LocalDateTime.of(2026, 12, 6, 20, 0), ZoneId.of("America/New_York"))
        val kept = ZoneChangePolicy.recomputeOneShotAfterZoneChange(nyNow, original.toLocalDate(), 7, 0)!!
        assertEquals(LocalDateTime.of(2026, 12, 7, 7, 0), kept.toLocalDateTime())

        // Уже прошло в новой зоне → null (MISSED, не переносить молча).
        val late = ZonedDateTime.of(LocalDateTime.of(2026, 12, 7, 12, 0), ZoneId.of("America/New_York"))
        assertNull(ZoneChangePolicy.recomputeOneShotAfterZoneChange(late, original.toLocalDate(), 7, 0))
    }

    // ---- Epoch day ----

    @Test
    fun `epoch day mapping is canonical`() {
        val date = LocalDate.of(2026, 12, 6)
        assertEquals(date.toEpochDay(), NextOccurrence.epochDay(date))
        val zdt = at(2026, 12, 6, 23, 59)
        assertEquals(date.toEpochDay(), NextOccurrence.epochDayOf(zdt))
    }
}
