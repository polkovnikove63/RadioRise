package app.radiorise.core.time

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Чистая логика следующего запуска (раздел 7.1, T01).
 *
 * Повтор: LocalTime + маска дней (bit0=Пн..bit6=Вс), системная зона.
 * One-shot: конкретная локальная дата; если сегодня уже прошло — ЗАВТРА, не +24h.
 *
 * DST gap (02:30→03:30): ZonedDateTime.of при несуществующем локальном времени
 * сдвигает момент вперёд на длину gap — это соответствует ТЗ.
 * DST overlap: of() выбирает более ранний offset — «одно срабатывание на дату/ревизию».
 */
object NextOccurrence {

    /** Проверяются 0..7 локальных дат; null — валидного будущего запуска нет. */
    fun nextRepeat(
        now: ZonedDateTime,
        hour: Int,
        minute: Int,
        repeatMask: Int,
    ): ZonedDateTime? {
        require(repeatMask in 1..0b0111_1111) { "repeatMask must be 1..127" }
        val time = LocalTime.of(hour, minute)
        // Пн = bit0 => java DayOfWeek.MONDAY.value=1 → бит (value-1)
        for (offset in 0..7L) {
            val date = now.toLocalDate().plusDays(offset)
            if (!dayMatches(date, repeatMask)) continue
            val candidate = ZonedDateTime.of(
                LocalDateTime.of(date, time), now.zone
            )
            if (candidate.isAfter(now)) return candidate
        }
        return null
    }

    /**
     * One-shot: строго будущее. Прошедшее локальное время на базовой дате
     * переносится вперёд по суткам, пока candidate.isAfter(now) —
     * иначе далёкая «вчерашняя» дата после +1 день всё ещё в прошлом.
     */
    fun nextOneShot(now: ZonedDateTime, date: LocalDate, hour: Int, minute: Int): ZonedDateTime {
        val time = LocalTime.of(hour, minute)
        var day = date
        var candidate = ZonedDateTime.of(LocalDateTime.of(day, time), now.zone)
        var guard = 0
        while (!candidate.isAfter(now) && guard < 370) {
            day = day.plusDays(1)
            candidate = ZonedDateTime.of(LocalDateTime.of(day, time), now.zone)
            guard++
        }
        return candidate
    }

    /** Универсальная точка входа: маска 0 → one-shot по oneShotDate. */
    fun next(
        now: ZonedDateTime,
        hour: Int,
        minute: Int,
        repeatMask: Int,
        oneShotDate: LocalDate?,
    ): ZonedDateTime? =
        if (repeatMask == 0) {
            oneShotDate?.let { nextOneShot(now, it, hour, minute) }
        } else {
            nextRepeat(now, hour, minute, repeatMask)
        }

    /** Локальная дата следующего запуска относительно now (для lastDelivered-защиты). */
    fun localDateOf(zdt: ZonedDateTime): LocalDate = zdt.toLocalDate()

    /** Epoch day локальной даты — канонический формат дат в DE. */
    fun epochDay(date: LocalDate): Long = date.toEpochDay()

    fun epochDayOf(zdt: ZonedDateTime): Long = zdt.toLocalDate().toEpochDay()

    private fun dayMatches(date: LocalDate, mask: Int): Boolean {
        // Пн=1..Вс=7 → бит (value-1): Пн bit0 .. Вс bit6.
        val bit = date.dayOfWeek.value - 1
        return mask and (1 shl bit) != 0
    }

    /** Диагностика: валидность маски для всех 128 значений. */
    fun isValidMask(mask: Int): Boolean = mask in 0..0b0111_1111
}

/** Часовой сдвиг при изменении зоны: one-shot сохраняет местную дату/время (раздел 7.1). */
object ZoneChangePolicy {
    /**
     * Пересчёт one-shot при смене зоны: локальные дата/время сохраняются.
     * Если стало прошлым — MISSED (не переносить молча на завтра: смена зоны не право пользователя).
     */
    fun recomputeOneShotAfterZoneChange(
        now: ZonedDateTime,
        originalLocalDate: LocalDate,
        hour: Int,
        minute: Int,
    ): ZonedDateTime? {
        val candidate = ZonedDateTime.of(LocalDateTime.of(originalLocalDate, LocalTime.of(hour, minute)), now.zone)
        return if (candidate.isAfter(now)) candidate else null
    }
}
