package com.bcbriefing.android.domain.parser

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * 대한민국 법정 공휴일 · 대체공휴일 (2026~2028) 및 RFC 5545 EXDATE 생성기.
 * PC BC 브리핑 v2.5.1 (src/briefing_ui.html) 기준 100% 호환.
 */
object KrHolidays {

    private val COMPACT_DATE_FMT: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE

    val HOLIDAYS: Set<LocalDate> = setOf(
        // 2026
        LocalDate.of(2026, 1, 1),
        LocalDate.of(2026, 2, 16), LocalDate.of(2026, 2, 17), LocalDate.of(2026, 2, 18),
        LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 2),
        LocalDate.of(2026, 5, 5), LocalDate.of(2026, 5, 24), LocalDate.of(2026, 5, 25),
        LocalDate.of(2026, 6, 3), LocalDate.of(2026, 6, 6),
        LocalDate.of(2026, 8, 15), LocalDate.of(2026, 8, 17),
        LocalDate.of(2026, 9, 24), LocalDate.of(2026, 9, 25), LocalDate.of(2026, 9, 26),
        LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 9),
        LocalDate.of(2026, 12, 25),
        // 2027
        LocalDate.of(2027, 1, 1),
        LocalDate.of(2027, 2, 6), LocalDate.of(2027, 2, 7), LocalDate.of(2027, 2, 8), LocalDate.of(2027, 2, 9),
        LocalDate.of(2027, 3, 1),
        LocalDate.of(2027, 5, 5), LocalDate.of(2027, 5, 13),
        LocalDate.of(2027, 6, 6),
        LocalDate.of(2027, 8, 15), LocalDate.of(2027, 8, 16),
        LocalDate.of(2027, 9, 14), LocalDate.of(2027, 9, 15), LocalDate.of(2027, 9, 16),
        LocalDate.of(2027, 10, 3), LocalDate.of(2027, 10, 4), LocalDate.of(2027, 10, 9), LocalDate.of(2027, 10, 11),
        LocalDate.of(2027, 12, 25), LocalDate.of(2027, 12, 27),
        // 2028
        LocalDate.of(2028, 1, 1),
        LocalDate.of(2028, 1, 26), LocalDate.of(2028, 1, 27), LocalDate.of(2028, 1, 28),
        LocalDate.of(2028, 3, 1),
        LocalDate.of(2028, 4, 12),
        LocalDate.of(2028, 5, 2), LocalDate.of(2028, 5, 5),
        LocalDate.of(2028, 6, 6),
        LocalDate.of(2028, 8, 15),
        LocalDate.of(2028, 10, 2), LocalDate.of(2028, 10, 3), LocalDate.of(2028, 10, 4),
        LocalDate.of(2028, 10, 5), LocalDate.of(2028, 10, 9),
        LocalDate.of(2028, 12, 25)
    )

    fun isWeekend(date: LocalDate): Boolean =
        date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY

    fun isHoliday(date: LocalDate): Boolean = date in HOLIDAYS

    fun isHolidayOrWeekend(date: LocalDate): Boolean = isWeekend(date) || isHoliday(date)

    /** 주어진 날짜가 주말/공휴일이면 가장 가까운 다음 평일(영업일)을 반환한다. */
    fun nextBusinessDay(date: LocalDate): LocalDate {
        var cur = date
        repeat(14) {
            if (!isHolidayOrWeekend(cur)) return cur
            cur = cur.plusDays(1)
        }
        return cur
    }

    /** 주어진 날짜가 주말이면 직전 금요일(근무일)로 당겨 반환한다. (PC prevWorkday 동일) */
    fun prevWorkday(date: LocalDate): LocalDate {
        var cur = date
        while (isWeekend(cur)) {
            cur = cur.minusDays(1)
        }
        return cur
    }

    /**
     * startDate 이후 평일에 해당하는 대한민국 공휴일을 RFC 5545 EXDATE 문자열로 생성한다.
     * - 종일 일정: EXDATE;VALUE=DATE:20261225,20270101,...
     * - 시간 지정 일정: EXDATE;TZID=Asia/Seoul:20261225T093000,...
     */
    fun buildHolidayExdates(startDate: LocalDate, timeHm: String? = null): String? {
        val compactHm = timeHm?.replace(":", "")
        val entries = HOLIDAYS
            .asSequence()
            .filter { !it.isBefore(startDate) && !isWeekend(it) }
            .sorted()
            .map { h ->
                val compact = h.format(COMPACT_DATE_FMT)
                if (compactHm != null) "${compact}T${compactHm}00" else compact
            }
            .toList()

        if (entries.isEmpty()) return null
        return if (compactHm != null) {
            "EXDATE;TZID=Asia/Seoul:${entries.joinToString(",")}"
        } else {
            "EXDATE;VALUE=DATE:${entries.joinToString(",")}"
        }
    }
}
