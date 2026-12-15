package com.bcbriefing.android.domain.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class KoreanDateParserTest {

    // 기준일: 2026-12-13 (일요일) — 주간 경계·공휴일·연말 검증에 유리
    private val sunday = LocalDate.of(2026, 12, 13)
    // 기준일: 2026-12-14 (월요일) — 평일 업무 기준
    private val monday = LocalDate.of(2026, 12, 14)

    @Test
    fun `한국어 마감 접미사 조합 매트릭스`() {
        val r1 = KoreanDateParser.parseWhen("오늘중으로 보고서 회신", monday)
        assertEquals(LocalDate.of(2026, 12, 14), r1.date)
        assertEquals("보고서 회신", r1.title)

        val r2 = KoreanDateParser.parseWhen("낼전까지 견적서 검토", monday)
        assertEquals(LocalDate.of(2026, 12, 15), r2.date)
        assertEquals("견적서 검토", r2.title)

        val r3 = KoreanDateParser.parseWhen("금주안으로 정산 마감", monday)
        assertEquals(LocalDate.of(2026, 12, 18), r3.date) // 해당 주 금요일
        assertEquals("정산", r3.title)

        val r4 = KoreanDateParser.parseWhen("내일내로 메일 발송", monday)
        assertEquals(LocalDate.of(2026, 12, 15), r4.date)
        assertEquals("메일 발송", r4.title)
    }

    @Test
    fun `공문 및 메신저 2자리 연도와 물결 마감일과 화살표 변경`() {
        val r1 = KoreanDateParser.parseWhen("`26.8.14. 자료 제출", monday)
        assertEquals(LocalDate.of(2026, 8, 14), r1.date)
        assertEquals("자료 제출", r1.title)

        val r2 = KoreanDateParser.parseWhen("'26. 7. 23. 점검 회의", monday)
        assertEquals(LocalDate.of(2026, 7, 23), r2.date)

        val r3 = KoreanDateParser.parseWhen("신청기간 8.1 ~ 8. 10. 설문 응답", LocalDate.of(2026, 8, 1))
        assertEquals(LocalDate.of(2026, 8, 10), r3.date)

        val r4 = KoreanDateParser.parseWhen("일정 변경 4월24일(금) => 5월1일(금) 발표", LocalDate.of(2026, 4, 10))
        assertEquals(LocalDate.of(2026, 5, 1), r4.date)
        assertEquals("일정 변경 발표", r4.title)

        val r5 = KoreanDateParser.parseWhen("금일(11,18 (수)) 회의 자료", LocalDate.of(2026, 11, 1))
        assertEquals(LocalDate.of(2026, 11, 18), r5.date)
    }

    @Test
    fun `시간 표현 파싱 - 한글 시분반, 콜론, 구어체`() {
        val r1 = KoreanDateParser.parseWhen("내일 오후 3:30 주간 회의", monday)
        assertEquals(LocalDate.of(2026, 12, 15), r1.date)
        assertEquals("15:30", r1.time)
        assertEquals("주간 회의", r1.title)

        val r2 = KoreanDateParser.parseWhen("내일 2시 반 치과", monday)
        assertEquals("14:30", r2.time)
        assertEquals("치과", r2.title)

        val r3 = KoreanDateParser.parseWhen("오늘 퇴근 전까지 서류 정리", monday)
        assertEquals("18:00", r3.time)
        assertEquals("서류 정리", r3.title)

        val r4 = KoreanDateParser.parseWhen("내일 점심 전까지 회신", monday)
        assertEquals("11:30", r4.time)
    }

    @Test
    fun `반복 일정 - 매일 기본값은 평일 공휴일 제외`() {
        val r1 = KoreanDateParser.parseWhen("매일 아침 9시 상태 점검", sunday)
        assertEquals("RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", r1.rrule)
        assertEquals("평일·공휴일 제외", r1.rlabel)
        assertTrue(r1.isBusinessRoutine)
        assertEquals(LocalDate.of(2026, 12, 14), r1.date) // 일요일 -> 다음 영업일 월요일
        assertEquals("09:00", r1.time)
        assertEquals("상태 점검", r1.title)

        val r2 = KoreanDateParser.parseWhen("매일(주말 포함) 영양제 먹기", sunday)
        assertEquals("RRULE:FREQ=DAILY", r2.rrule)
        assertEquals("매일(주말 포함)", r2.rlabel)
        assertFalse(r2.isBusinessRoutine)
        assertEquals(sunday, r2.date)
    }

    @Test
    fun `반복 일정 - 매주, 격주, 매달 첫째 셋째, 매달 말일`() {
        val r1 = KoreanDateParser.parseWhen("매주 월수금 7시 운동", monday)
        assertEquals("RRULE:FREQ=WEEKLY;BYDAY=MO,WE,FR", r1.rrule)
        assertEquals("매주 월수금", r1.rlabel)
        assertEquals(LocalDate.of(2026, 12, 14), r1.date)

        val r2 = KoreanDateParser.parseWhen("격주 목요일 팀 미팅", monday)
        assertEquals("RRULE:FREQ=WEEKLY;INTERVAL=2;BYDAY=TH", r2.rrule)
        assertEquals("격주 목", r2.rlabel)
        assertEquals(LocalDate.of(2026, 12, 17), r2.date)

        val r3 = KoreanDateParser.parseWhen("매달 말일 월간 리포트", monday)
        assertEquals("RRULE:FREQ=MONTHLY;BYMONTHDAY=-1", r3.rrule)
        assertEquals(LocalDate.of(2026, 12, 31), r3.date)

        val r4 = KoreanDateParser.parseWhen("매달 첫째·셋째 화요일 점검", LocalDate.of(2026, 12, 1))
        assertEquals("RRULE:FREQ=MONTHLY;BYDAY=1TU,3TU", r4.rrule)
        assertEquals(LocalDate.of(2026, 12, 1), r4.date)
    }

    @Test
    fun `상대 오프셋 및 월 분기 연말 표현`() {
        assertEquals(LocalDate.of(2026, 12, 17), KoreanDateParser.parseWhen("사흘 내로 회신", monday).date)
        assertEquals(LocalDate.of(2026, 12, 21), KoreanDateParser.parseWhen("일주일 내로 제출", monday).date)
        assertEquals(LocalDate.of(2026, 12, 31), KoreanDateParser.parseWhen("이번달 말일까지 정리", monday).date)
        assertEquals(LocalDate.of(2027, 1, 15), KoreanDateParser.parseWhen("다음달 중순 점검", monday).date)
        assertEquals(LocalDate.of(2027, 3, 31), KoreanDateParser.parseWhen("1분기 말 정산", monday).date)
    }

    @Test
    fun `날짜 없는 입력은 Google Tasks 대상으로 분류`() {
        val r = KoreanDateParser.parseWhen("노트북 충전기 예비 구매", monday)
        assertNull(r.date)
        assertFalse(r.isCalendarTarget)
        assertEquals("노트북 충전기 예비 구매", r.title)
    }
}
