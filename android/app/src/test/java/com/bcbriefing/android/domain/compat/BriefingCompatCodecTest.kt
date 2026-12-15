package com.bcbriefing.android.domain.compat

import com.bcbriefing.android.domain.parser.KoreanDateParser
import com.bcbriefing.android.domain.parser.KrHolidays
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class BriefingCompatCodecTest {

    @Test
    fun `완료 prefix 디코딩 및 PC v2_5_3 호환 토글`() {
        val open = BriefingCompatCodec.decodeEventTitle("[ ] ★ 주간 보고 (12/15 화)")
        assertEquals(EventCheckState.OPEN, open.state)
        assertTrue(open.starred)
        assertEquals("주간 보고 (12/15 화)", open.displayTitle)

        assertEquals(EventCheckState.DONE, BriefingCompatCodec.decodeEventTitle("[x] 주간 보고").state)
        assertEquals(EventCheckState.DONE, BriefingCompatCodec.decodeEventTitle("[v] 주간 보고").state)

        assertEquals("[x] ★ 주간 보고", BriefingCompatCodec.toggleEventDone("[ ] ★ 주간 보고", willDone = true))
        assertEquals("[ ] ★ 주간 보고", BriefingCompatCodec.toggleEventDone("[x] ★ 주간 보고", willDone = false))
    }

    @Test
    fun `중요 별표 토글 시 캘린더 prefix 보존`() {
        assertEquals("[ ] ★ 회의 준비", BriefingCompatCodec.toggleEventStar("[ ] 회의 준비", willStar = true))
        assertEquals("[ ] 회의 준비", BriefingCompatCodec.toggleEventStar("[ ] ★ 회의 준비", willStar = false))
        assertEquals("★ 장보기", BriefingCompatCodec.toggleTaskStar("장보기", willStar = true))
    }

    @Test
    fun `v2_5_3 평일 반복 제목 및 설명란에서 RRULE 기술 문자열 미포함`() {
        val today = LocalDate.of(2026, 12, 14)
        val parsed = KoreanDateParser.parseWhen("매일 오전 9시 메일 확인", today)
        val payload = BriefingCompatCodec.buildCalendarPayload(parsed, "매일 오전 9시 메일 확인", today)

        // v2.5.1: 제목에 '(평일·공휴일 제외)' 미포함, 시간만 표기
        assertEquals("[ ] 메일 확인 (09:00)", payload.summary)
        // v2.5.3: 설명란에 '(RRULE:...)' 미포함, 한글 안내만 저장
        assertTrue(payload.description.contains("반복 — 평일·공휴일 제외"))
        assertFalse(payload.description.contains("(RRULE:"))
        // Google Calendar recurrence 필드에는 RRULE + 공휴일 EXDATE 정상 포함
        assertEquals(2, payload.recurrence.size)
        assertEquals("RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", payload.recurrence[0])
        assertTrue(payload.recurrence[1].contains("20261225T090000"))
    }

    @Test
    fun `v2_5_3 기존 일정 상세 표시 시 RRULE 문자열 자동 숨김`() {
        val legacyDesc = "실제 날짜 — 2026-12-14(월) 09:00\n반복 — 평일·공휴일 제외 (RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR)\n근거 — 사용자 즉석 메모 (2026-12-14) 「매일 9시 점검」"
        val detail = BriefingCompatCodec.meaningfulDetail(legacyDesc)
        assertEquals("반복 — 평일·공휴일 제외", detail)
    }

    @Test
    fun `v2_5_2 반복 일정 삭제 대상 ID 분기`() {
        val ev = BriefingEvent(
            id = "master123_20261215T000000Z",
            recurringEventId = "master123",
            date = LocalDate.of(2026, 12, 15),
            timed = null,
            endTimed = null,
            title = "메일 확인",
            rawSummary = "[ ] 메일 확인",
            description = "",
            state = EventCheckState.OPEN,
            starred = false,
            dd = 1L
        )
        assertEquals("master123_20261215T000000Z", BriefingCompatCodec.resolveDeleteEventId(ev, deleteEntireSeries = false))
        assertEquals("master123", BriefingCompatCodec.resolveDeleteEventId(ev, deleteEntireSeries = true))
    }

    @Test
    fun `v2_4_4 C안 미래 반복 루틴 필터링`() {
        val today = LocalDate.of(2026, 12, 14)
        val events = listOf(
            // 매일 루틴: 오늘(dd=0)은 유지, 내일(dd=1)은 숨김
            BriefingEvent("d0", "daily_id", today, "09:00", "10:00", "매일 점검", "[ ] 매일 점검", "반복 — 평일·공휴일 제외", EventCheckState.OPEN, false, 0),
            BriefingEvent("d1", "daily_id", today.plusDays(1), "09:00", "10:00", "매일 점검", "[ ] 매일 점검", "반복 — 평일·공휴일 제외", EventCheckState.OPEN, false, 1),
            // 매주 루틴: 가장 가까운 다음 1회(dd=3)만 유지, 그 다음(dd=10)은 숨김
            BriefingEvent("w1", "weekly_id", today.plusDays(3), null, null, "주간 회의", "[ ] 주간 회의 (매주 목)", "반복 — 매주 목", EventCheckState.OPEN, false, 3),
            BriefingEvent("w2", "weekly_id", today.plusDays(10), null, null, "주간 회의", "[ ] 주간 회의 (매주 목)", "반복 — 매주 목", EventCheckState.OPEN, false, 10)
        )
        val filtered = BriefingCompatCodec.filterFutureRecurring(events)
        assertEquals(listOf("d0", "w1"), filtered.map { it.id })
    }

    @Test
    fun `종일 일정 공휴일 EXDATE 및 메모 블록 호환`() {
        val ex = KrHolidays.buildHolidayExdates(LocalDate.of(2026, 12, 20), null)
        assertNotNull(ex)
        assertTrue(ex!!.startsWith("EXDATE;VALUE=DATE:"))
        assertTrue(ex.contains("20261225"))

        val after = BriefingCompatCodec.appendMemo("실제 날짜 — 2026-12-15(화) 종일", "1차 초안 완료", LocalDate.of(2026, 12, 14))
        assertEquals(1, BriefingCompatCodec.memoCount(after))
    }
}
