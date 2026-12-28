package com.bcbriefing.android.domain.parser

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

data class ParsedSchedule(
    val date: LocalDate?,
    val time: String?,          // "HH:mm" or null (all-day)
    val rrule: String?,         // e.g. "RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR"
    val rlabel: String?,        // e.g. "평일·공휴일 제외", "매주 월수금"
    val title: String,
    val isBusinessRoutine: Boolean = false
) {
    /** 날짜가 파싱되었으면 Google Calendar, 없으면 Google Tasks 대상 */
    val isCalendarTarget: Boolean get() = date != null
}

/**
 * PC BC 브리핑 v2.5.1 (src/briefing_ui.html parseWhen + src/integrations.py 마감 매트릭스)의
 * 1:1 Kotlin 순수 함수 이식 모듈. Android 프레임워크 의존성 없음(JVM 단위 테스트 가능).
 */
object KoreanDateParser {

    private val KO_TO_BYDAY = mapOf(
        '일' to "SU", '월' to "MO", '화' to "TU", '수' to "WE",
        '목' to "TH", '금' to "FR", '토' to "SA"
    )

    private val KO_TO_DOW = mapOf(
        '월' to DayOfWeek.MONDAY,
        '화' to DayOfWeek.TUESDAY,
        '수' to DayOfWeek.WEDNESDAY,
        '목' to DayOfWeek.THURSDAY,
        '금' to DayOfWeek.FRIDAY,
        '토' to DayOfWeek.SATURDAY,
        '일' to DayOfWeek.SUNDAY
    )

    private val KO_ORD_MAP = mapOf(
        "첫째" to 1, "첫번째" to 1, "1째" to 1,
        "둘째" to 2, "두번째" to 2, "2째" to 2,
        "셋째" to 3, "세번째" to 3, "3째" to 3,
        "넷째" to 4, "네번째" to 4, "4째" to 4,
        "마지막" to -1, "막" to -1
    )

    private val ORD_NUM_TO_KO = mapOf(
        1 to "첫째", 2 to "둘째", 3 to "셋째", 4 to "넷째", -1 to "마지막"
    )

    private val REL_DAY_OFFSET = mapOf(
        "오늘" to 0L, "금일" to 0L, "당일" to 0L,
        "내일" to 1L, "익일" to 1L, "명일" to 1L, "낼" to 1L,
        "모레" to 2L, "글피" to 3L
    )

    private val NATIVE_DAY_OFFSET = mapOf(
        "이틀" to 2L, "사흘" to 3L, "나흘" to 4L,
        "닷새" to 5L, "열흘" to 10L, "보름" to 15L
    )

    private val PERIOD_DAY = mapOf("초" to 5, "중순" to 15, "하순" to 25)

    // --- 1) 반복 패턴 정규식 ---
    private val RE_MONTHLY_ORD = Regex(
        """(?:매달|매월)\s*((?:(?:첫째|첫번째|1째|둘째|두번째|2째|셋째|세번째|3째|넷째|네번째|4째|마지막)(?:\s*주)?[\s,·/]*)+)\s*([월화수목금토일]+(?:요일|욜)?(?=\s|$|[0-9,·/])(?:\s*[,·/]\s*[월화수목금토일]+(?:요일|욜)?(?=\s|$|[0-9,·/]))*)"""
    )
    private val RE_ORD_TOKEN = Regex("""첫째|첫번째|1째|둘째|두번째|2째|셋째|세번째|3째|넷째|네번째|4째|마지막""")
    private val RE_MONTHLY_LAST = Regex("""(?:매달|매월)\s*(?:말일|마지막\s*날)""")
    private val RE_MONTHLY_DAY = Regex("""(?:매달|매월)\s*(\d{1,2})\s*일""")
    private val RE_BIWEEKLY = Regex(
        """(?:격주|2\s*주\s*마다)(?:\s*([월화수목금토일]+(?:요일|욜)?(?=\s|$|[0-9,·/])(?:\s*[,·/]\s*[월화수목금토일]+(?:요일|욜)?(?=\s|$|[0-9,·/]))*))?"""
    )
    private val RE_DAILY_WITH_WEEKEND = Regex("""(?:주말\s*포함\s*매일|매일\s*\(?\s*주말\s*포함\s*\)?)""")
    private val RE_WEEKDAYS = Regex("""(?:매주\s*)?(?:평일|주중)(?=\s|$|[0-9])""")
    private val RE_WEEKLY = Regex(
        """매주(?:\s*([월화수목금토일]+(?:요일|욜)?(?=\s|$|[0-9,·/])(?:\s*[,·/]\s*[월화수목금토일]+(?:요일|욜)?(?=\s|$|[0-9,·/]))*))?"""
    )
    private val RE_DAILY = Regex("""매일(?=\s|$|[0-9])""")

    // --- 2) 단일 날짜 정규식 ---
    private val RE_ARROW_DATE = Regex(
        """(?:\d{2,4}\s*[.\-/]\s*)?\d{1,2}\s*(?:월\s*\d{1,2}\s*일|[./]\s*\d{1,2}\.?)\s*(?:\([월화수목금토일]\))?\s*(?:=>|->|→)\s*(?:(?:[`'‘’])?(\d{2,4})\s*[.\-/]\s*)?(\d{1,2})\s*(?:월\s*(\d{1,2})\s*일|[./]\s*(\d{1,2})\.?)(?:\s*\([월화수목금토일]\))?"""
    )
    private val RE_TILDE_Y4 = Regex("""~\s*(20\d{2})\s*[.\-/]\s*(\d{1,2})\s*[.\-/]\s*(\d{1,2})\.?""")
    private val RE_TILDE_Y2 = Regex("""~\s*(?:[`'‘’])?(2\d)\s*[.\-/]\s*(\d{1,2})\s*[.\-/]\s*(\d{1,2})\.?(?!\d)""")
    private val RE_TILDE_MD_KO = Regex("""~\s*(\d{1,2})\s*월\s*(\d{1,2})\s*일""")
    private val RE_TILDE_MD_SYM = Regex("""~\s*(\d{1,2})\s*[./]\s*(\d{1,2})\.?(?!\d)""")

    private val RE_Y4 = Regex("""(20\d{2})\s*[.\-/]\s*(\d{1,2})\s*[.\-/]\s*(\d{1,2})\.?""")
    private val RE_Y2 = Regex("""(?:^|[^0-9])(?:[`'‘’])?(2\d)\s*[.\-/]\s*(\d{1,2})\s*[.\-/]\s*(\d{1,2})\.?(?!\d)""")
    private val RE_COMMA_TYPO = Regex("""\(\s*(\d{1,2})\s*,\s*(\d{1,2})(?:\s*[,(\s]\s*[월화수목금토일]|\s*\))""")
    private val RE_MD_KO = Regex("""(?:(내년|명년)\s*)?(\d{1,2})\s*월\s*(\d{1,2})\s*일""")
    private val RE_MD_SYM = Regex("""(?:^|[^0-9])(\d{1,2})\s*[./]\s*(\d{1,2})\.?(?!\d)""")

    private val RE_NEXT_YEAR_MONTH_PERIOD = Regex(
        """(?:내년|명년)\s*(\d{1,2})\s*월(?:\s*달)?\s*(?:(초|중순|하순|말일|마지막\s*날|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에|마감|한))?|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지|마감|한))"""
    )
    private val RE_NEXT_YEAR_EARLY = Regex("""(?:내년|명년)\s*초|(?:^|\s)연초(?:\s*(?:까지|전까지|내로|에))?""")

    private val RE_REL_DAY = Regex(
        """(?:^|\s)(오늘|금일|당일|내일|익일|명일|낼|모레|글피)(?:\s*(?:중으로|중에|중|내로|안으로|안에|이내에?|전까지|까지|마감|한))?(?=[\s,.)!~]|까지|부터|에|오전|오후|아침|점심|저녁|밤|퇴근|\d|$)"""
    )
    private val RE_WEEK_DOW = Regex(
        """(다다음\s*주|차차주|이번\s*주|금주|다음\s*주|담주|차주|내주)\s*([월화수목금토일])(?:요일|욜)?(?:\s*(?:중으로|중에|중|내로|안으로|안에|이내에?|전까지|까지|마감|한))?(?=[\s,.)!~]|까지|부터|에|오전|오후|아침|점심|저녁|밤|퇴근|\d|$)"""
    )
    private val RE_STANDALONE_DOW = Regex(
        """([월화수목금토일])(?:요일|욜)(?:\s*(?:중으로|중에|중|내로|안으로|안에|이내에?|전까지|까지|마감|한))?"""
    )
    private val RE_TWO_WEEKS_DEADLINE = Regex(
        """(?:다다음\s*주|차차주)\s*(?:내로|안으로|이내에?|안에|중에?|중으로|말까지|말에?|전까지|까지|마감|한)"""
    )
    private val RE_NEXT_WEEKEND = Regex(
        """(?:다음\s*주|담주|차주|내주)\s*주말(?:\s*(?:까지|전까지|내로|안으로|이내에?|에|중으로|중에?))?"""
    )
    private val RE_NEXT_WEEK_DEADLINE = Regex(
        """(?:다음\s*주|담주|차주|내주)\s*(?:내로|안으로|이내에?|안에|중에?|중으로|말까지|말에?|전까지|까지|마감|한)"""
    )
    private val RE_THIS_WEEK_DEADLINE = Regex(
        """(?:(?:이번\s*주|금주)\s*(?:내로|안으로|이내에?|안에|중에?|중으로|말까지|말에?|전까지|까지|마감|한)|(?:^|\s)(?:주\s*내로?|주내|주중\s*(?:내로|안으로|중으로|전까지|까지|에?)))"""
    )
    private val RE_THIS_WEEKEND = Regex(
        """(?:이번\s*)?주말(?:\s*(?:까지|전까지|내로|안으로|이내에?|에|중으로|중에?))?"""
    )

    private val RE_THIS_MONTH_PERIOD = Regex(
        """(?:이번\s*달|이달|금월|당월)\s*(초|중순|하순)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?"""
    )
    private val RE_THIS_MONTH_END = Regex(
        """(?:이번\s*달|이달|금월|당월)\s*(?:(?:말일|마지막\s*날|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지|마감|한))"""
    )
    private val RE_NEXT_MONTH_PERIOD = Regex(
        """(?:다음\s*달|내달|익월)\s*(초|중순|하순)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?"""
    )
    private val RE_NEXT_MONTH_END = Regex(
        """(?:다음\s*달|내달|익월)\s*(?:(?:말일|마지막\s*날|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지|마감|한))"""
    )
    private val RE_TWO_MONTHS_PERIOD = Regex(
        """(?:다다음\s*달|내후월)\s*(?:(초|중순|하순)|(?:말일|마지막\s*날|말)|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지))(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?"""
    )
    private val RE_N_MONTH_PERIOD = Regex(
        """(\d{1,2})\s*월(?:\s*달)?\s*(?:(초|중순|하순|말일|마지막\s*날|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지|마감|한))"""
    )
    private val RE_QUARTER = Regex("""([1-4])\s*분기(?:\s*(?:말|말일|내로|안으로|이내에?|전까지|까지|중으로|중에?|에))?""")
    private val RE_HALF_YEAR = Regex("""(상반기|하반기)(?:\s*(?:말|내로|안으로|이내에?|전까지|까지|중으로|중에?|에))?""")
    private val RE_YEAR_END = Regex(
        """(?:(?:올해|금년)\s*(?:(?:말일|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?|(?:내로|안으로|이내에?|안에|중으로|중에?|전까지|까지))|연말(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?)"""
    )
    private val RE_MONTH_END = Regex("""(?:^|\s)(?:월말|말일)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?""")
    private val RE_MONTH_EARLY = Regex("""(?:^|\s)월초(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?""")

    private val RE_NATIVE_DAYS = Regex("""(이틀|사흘|나흘|닷새|열흘|보름)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)""")
    private val RE_ONE_WEEK = Regex("""(?:일주일|한\s*주일|1\s*주일?)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)""")
    private val RE_TWO_WEEKS = Regex("""(?:이주일|2\s*주일?)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)""")
    private val RE_N_WEEKS = Regex("""(\d{1,2})\s*주일?\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)""")
    private val RE_ONE_MONTH = Regex("""(?:한\s*달|1\s*개월)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)""")
    private val RE_N_MONTHS = Regex("""(\d{1,2})\s*(?:개월|달)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)""")
    private val RE_N_DAYS_REL = Regex("""(\d{1,2})\s*일\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)""")
    private val RE_DAY_ONLY = Regex("""(\d{1,2})\s*일(?![가-힣]*\s*(안|동안|간|째|차|회))""")

    // --- 3) 시간 정규식 ---
    private val RE_TIME_KO = Regex("""(오전|오후|아침|낮|저녁|밤)?\s*(\d{1,2})\s*시(?:\s*(\d{1,2})\s*분|\s*(반))?""")
    private val RE_TIME_COLON = Regex("""(오전|오후|아침|낮|저녁|밤)?\s*(\d{1,2}):(\d{2})(?::\d{2})?""")
    private val RE_TIME_BEFORE_LUNCH = Regex("""(?:점심\s*전(?:까지)?|오전\s*중(?:으로|에)?)""")
    private val RE_TIME_NOON = Regex("""(?:정오|점심\s*시간)""")
    private val RE_TIME_AFTERNOON = Regex("""오후\s*중(?:으로|에)?""")
    private val RE_TIME_BEFORE_OFF = Regex("""(?:퇴근\s*전(?:까지)?|일과\s*후)""")
    private val RE_TIME_MIDNIGHT = Regex("""자정(?:까지)?""")

    // --- 4) 제목 정리 정규식 ---
    private val RE_CLEAN_DOW = Regex("""[월화수목금토일](?:요일|욜)""")
    private val RE_CLEAN_POST = Regex("""(^|\s)(까지|전까지|부터|에|내로|안으로|이내에?|안에|중으로|중에?|마감)(\s|$)""")
    private val RE_CLEAN_LEAD = Regex("""^(까지|전까지|부터|내로|안으로|이내에?|중으로|중에?)\s*""")
    private val RE_MULTI_SPACE = Regex("""\s+""")
    private val RE_TRIM_PUNCT = Regex("""^[\s,.\-—]+|[\s,.\-—]+$""")

    /**
     * 자연어 한국어 문장(음성 인식 결과 또는 텍스트 입력)에서 날짜·시간·반복(RRULE)·제목을 파싱한다.
     *
     * @param text 원문 입력
     * @param today 기준일 (기본값: LocalDate.now())
     * @param includeWeekendForDaily '매일' 입력 시 주말 포함 여부 강제 오버라이드 (null이면 PC v2.5.1 기본값인 평일·공휴일 제외)
     */
    fun parseWhen(
        text: String,
        today: LocalDate = LocalDate.now(),
        includeWeekendForDaily: Boolean? = null
    ): ParsedSchedule {
        var date: LocalDate? = null
        var time: String? = null
        var rrule: String? = null
        var rlabel: String? = null
        var isBizRoutine = false
        var clean = text.replace("\u0000", " ")

        fun cut(frag: String) {
            clean = clean.replaceFirst(frag, " ")
        }

        val ty = today.year
        val tm = today.monthValue
        val td = today.dayOfMonth
        val monday = today.minusDays((today.dayOfWeek.value - 1).toLong())

        fun safeYmd(y: Int, mo: Int, da: Int): LocalDate? {
            if (y !in 2000..2099 || mo !in 1..12 || da !in 1..31) return null
            val maxDa = YearMonth.of(y, mo).lengthOfMonth()
            return LocalDate.of(y, mo, minOf(da, maxDa))
        }

        fun nearestMd(mo: Int, da: Int): LocalDate? {
            if (mo !in 1..12 || da !in 1..31) return null
            var cand = safeYmd(ty, mo, da) ?: return null
            if (cand.isBefore(today)) {
                cand = safeYmd(ty + 1, mo, da) ?: return null
            }
            return cand
        }

        // 1) 반복 패턴 우선 인식
        var m: MatchResult? = RE_MONTHLY_ORD.find(clean)
        if (m != null) {
            val ords = RE_ORD_TOKEN.findAll(m.groupValues[1])
                .mapNotNull { KO_ORD_MAP[it.value] }
                .distinct()
                .toList()
            val days = extractKoDays(m.groupValues[2])
            if (ords.isNotEmpty() && days.isNotEmpty()) {
                val bydays = buildList {
                    for (o in ords) for (d in days) add("$o${KO_TO_BYDAY[d]}")
                }
                rrule = "RRULE:FREQ=MONTHLY;BYDAY=${bydays.joinToString(",")}"
                rlabel = "매달 ${ords.joinToString("·") { ORD_NUM_TO_KO[it].orEmpty() }} ${days.joinToString("")}"
                date = nearestMonthlyOrdinal(today, ords, days.mapNotNull { KO_TO_DOW[it] })
                cut(m.value)
            }
        } else if (RE_MONTHLY_LAST.find(clean).also { m = it } != null) {
            rrule = "RRULE:FREQ=MONTHLY;BYMONTHDAY=-1"
            rlabel = "매달 말일"
            date = LocalDate.of(ty, tm, YearMonth.of(ty, tm).lengthOfMonth())
            cut(m!!.value)
        } else if (RE_MONTHLY_DAY.find(clean).also { m = it } != null) {
            val da = m!!.groupValues[1].toInt()
            if (da in 1..31) {
                rrule = "RRULE:FREQ=MONTHLY;BYMONTHDAY=$da"
                rlabel = "매달 ${da}일"
                var ym = YearMonth.of(ty, tm)
                var candDa = minOf(da, ym.lengthOfMonth())
                if (candDa < td) {
                    ym = ym.plusMonths(1)
                    candDa = minOf(da, ym.lengthOfMonth())
                }
                date = ym.atDay(candDa)
                cut(m!!.value)
            }
        } else if (RE_BIWEEKLY.find(clean).also { m = it } != null) {
            val days = extractKoDays(m!!.groupValues[1])
            if (days.isNotEmpty()) {
                rrule = "RRULE:FREQ=WEEKLY;INTERVAL=2;BYDAY=${days.joinToString(",") { KO_TO_BYDAY[it]!! }}"
                rlabel = "격주 ${days.joinToString("")}"
                date = nearestMatchingDow(today, days.mapNotNull { KO_TO_DOW[it] })
            } else {
                rrule = "RRULE:FREQ=WEEKLY;INTERVAL=2"
                rlabel = "격주 반복"
                date = today
            }
            cut(m!!.value)
        } else if (RE_DAILY_WITH_WEEKEND.find(clean).also { m = it } != null) {
            rrule = "RRULE:FREQ=DAILY"
            rlabel = "매일(주말 포함)"
            date = today
            cut(m!!.value)
        } else if (RE_WEEKDAYS.find(clean).also { m = it } != null) {
            rrule = "RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR"
            rlabel = "평일·공휴일 제외"
            isBizRoutine = true
            date = KrHolidays.nextBusinessDay(today)
            cut(m!!.value)
        } else if (RE_WEEKLY.find(clean).also { m = it } != null) {
            val days = extractKoDays(m!!.groupValues[1])
            if (days.isNotEmpty()) {
                rrule = "RRULE:FREQ=WEEKLY;BYDAY=${days.joinToString(",") { KO_TO_BYDAY[it]!! }}"
                rlabel = "매주 ${days.joinToString("")}"
                date = nearestMatchingDow(today, days.mapNotNull { KO_TO_DOW[it] })
            } else {
                rrule = "RRULE:FREQ=WEEKLY"
                rlabel = "매주 반복"
                date = today
            }
            cut(m!!.value)
        } else if (RE_DAILY.find(clean).also { m = it } != null) {
            if (includeWeekendForDaily == true) {
                rrule = "RRULE:FREQ=DAILY"
                rlabel = "매일(주말 포함)"
                date = today
            } else {
                rrule = "RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR"
                rlabel = "평일·공휴일 제외"
                isBizRoutine = true
                date = KrHolidays.nextBusinessDay(today)
            }
            cut(m!!.value)
        }

        // 2) 단일 날짜 인식
        if (rrule == null) {
            when {
                RE_ARROW_DATE.find(clean).also { m = it } != null -> {
                    val ry = m!!.groupValues[1]
                    val rmo = m!!.groupValues[2].toInt()
                    val rda = (m!!.groupValues[3].ifEmpty { m!!.groupValues[4] }).toInt()
                    date = if (ry.isNotEmpty()) {
                        val yVal = if (ry.length == 4) ry.toInt() else 2000 + ry.toInt()
                        safeYmd(yVal, rmo, rda)
                    } else {
                        nearestMd(rmo, rda)
                    }
                    if (date != null) cut(m!!.value)
                }
                RE_TILDE_Y4.find(clean).also { m = it } != null -> {
                    date = safeYmd(m!!.groupValues[1].toInt(), m!!.groupValues[2].toInt(), m!!.groupValues[3].toInt())
                    if (date != null) cut(m!!.value)
                }
                RE_TILDE_Y2.find(clean).also { m = it } != null -> {
                    date = safeYmd(2000 + m!!.groupValues[1].toInt(), m!!.groupValues[2].toInt(), m!!.groupValues[3].toInt())
                    if (date != null) cut(m!!.value)
                }
                RE_TILDE_MD_KO.find(clean).also { m = it } != null -> {
                    date = nearestMd(m!!.groupValues[1].toInt(), m!!.groupValues[2].toInt())
                    if (date != null) cut(m!!.value)
                }
                RE_TILDE_MD_SYM.find(clean).also { m = it } != null -> {
                    date = nearestMd(m!!.groupValues[1].toInt(), m!!.groupValues[2].toInt())
                    if (date != null) cut(m!!.value)
                }
                RE_Y4.find(clean).also { m = it } != null -> {
                    date = safeYmd(m!!.groupValues[1].toInt(), m!!.groupValues[2].toInt(), m!!.groupValues[3].toInt())
                    if (date != null) cut(m!!.value)
                }
                RE_Y2.find(clean).also { m = it } != null -> {
                    date = safeYmd(2000 + m!!.groupValues[1].toInt(), m!!.groupValues[2].toInt(), m!!.groupValues[3].toInt())
                    if (date != null) cut(m!!.value)
                }
                RE_COMMA_TYPO.find(clean).also { m = it } != null -> {
                    date = nearestMd(m!!.groupValues[1].toInt(), m!!.groupValues[2].toInt())
                    if (date != null) cut(m!!.value)
                }
                RE_MD_KO.find(clean).also { m = it } != null -> {
                    val mo = m!!.groupValues[2].toInt()
                    val da = m!!.groupValues[3].toInt()
                    date = if (m!!.groupValues[1].isNotEmpty()) {
                        safeYmd(ty + 1, mo, da)
                    } else {
                        nearestMd(mo, da)
                    }
                    if (date != null) cut(m!!.value)
                }
                RE_MD_SYM.find(clean).also { m = it } != null -> {
                    date = nearestMd(m!!.groupValues[1].toInt(), m!!.groupValues[2].toInt())
                    if (date != null) cut(m!!.value)
                }
                RE_NEXT_YEAR_MONTH_PERIOD.find(clean).also { m = it } != null -> {
                    val mo = m!!.groupValues[1].toInt()
                    if (mo in 1..12) {
                        val k = m!!.groupValues[2]
                        val da = PERIOD_DAY[k] ?: YearMonth.of(ty + 1, mo).lengthOfMonth()
                        date = LocalDate.of(ty + 1, mo, da)
                        cut(m!!.value)
                    }
                }
                RE_NEXT_YEAR_EARLY.find(clean).also { m = it } != null -> {
                    date = LocalDate.of(ty + 1, 1, 2)
                    cut(m!!.value)
                }
                RE_REL_DAY.find(clean).also { m = it } != null -> {
                    val off = REL_DAY_OFFSET[m!!.groupValues[1]] ?: 0L
                    date = today.plusDays(off)
                    cut(m!!.value)
                }
                RE_WEEK_DOW.find(clean).also { m = it } != null -> {
                    val prefix = m!!.groupValues[1]
                    val dow = KO_TO_DOW[m!!.groupValues[2][0]]!!
                    val tOff = (dow.value - 1).toLong()
                    date = when {
                        prefix.contains("다다음") || prefix.contains("차차") -> monday.plusDays(14 + tOff)
                        prefix.contains("다음") || prefix.contains("담") || prefix.contains("차주") || prefix.contains("내주") -> monday.plusDays(7 + tOff)
                        else -> monday.plusDays(tOff)
                    }
                    cut(m!!.value)
                }
                RE_STANDALONE_DOW.find(clean).also { m = it } != null -> {
                    val targetDow = KO_TO_DOW[m!!.groupValues[1][0]]!!
                    val diff = (targetDow.value - today.dayOfWeek.value + 7) % 7
                    date = today.plusDays(diff.toLong())
                    cut(m!!.value)
                }
                RE_TWO_WEEKS_DEADLINE.find(clean).also { m = it } != null -> {
                    date = monday.plusDays(18)
                    cut(m!!.value)
                }
                RE_NEXT_WEEKEND.find(clean).also { m = it } != null -> {
                    date = monday.plusDays(13)
                    cut(m!!.value)
                }
                RE_NEXT_WEEK_DEADLINE.find(clean).also { m = it } != null -> {
                    date = monday.plusDays(11)
                    cut(m!!.value)
                }
                RE_THIS_WEEK_DEADLINE.find(clean).also { m = it } != null -> {
                    val wIdx = today.dayOfWeek.value - 1
                    date = monday.plusDays(if (wIdx <= 4) 4L else 6L)
                    cut(m!!.value)
                }
                RE_THIS_WEEKEND.find(clean).also { m = it } != null -> {
                    date = monday.plusDays(6)
                    cut(m!!.value)
                }
                RE_THIS_MONTH_PERIOD.find(clean).also { m = it } != null -> {
                    date = LocalDate.of(ty, tm, PERIOD_DAY[m!!.groupValues[1]]!!)
                    cut(m!!.value)
                }
                RE_THIS_MONTH_END.find(clean).also { m = it } != null -> {
                    date = YearMonth.of(ty, tm).atEndOfMonth()
                    cut(m!!.value)
                }
                RE_NEXT_MONTH_PERIOD.find(clean).also { m = it } != null -> {
                    val nextYm = YearMonth.of(ty, tm).plusMonths(1)
                    date = nextYm.atDay(PERIOD_DAY[m!!.groupValues[1]]!!)
                    cut(m!!.value)
                }
                RE_NEXT_MONTH_END.find(clean).also { m = it } != null -> {
                    date = YearMonth.of(ty, tm).plusMonths(1).atEndOfMonth()
                    cut(m!!.value)
                }
                RE_TWO_MONTHS_PERIOD.find(clean).also { m = it } != null -> {
                    val ym2 = YearMonth.of(ty, tm).plusMonths(2)
                    val k = m!!.groupValues[1]
                    date = if (k.isNotEmpty()) ym2.atDay(PERIOD_DAY[k]!!) else ym2.atEndOfMonth()
                    cut(m!!.value)
                }
                RE_N_MONTH_PERIOD.find(clean).also { m = it } != null -> {
                    val mo = m!!.groupValues[1].toInt()
                    if (mo in 1..12) {
                        val k = m!!.groupValues[2]
                        var y = ty
                        var da = PERIOD_DAY[k] ?: YearMonth.of(y, mo).lengthOfMonth()
                        var cand = LocalDate.of(y, mo, da)
                        if (cand.isBefore(today)) {
                            y += 1
                            da = PERIOD_DAY[k] ?: YearMonth.of(y, mo).lengthOfMonth()
                            cand = LocalDate.of(y, mo, da)
                        }
                        date = cand
                        cut(m!!.value)
                    }
                }
                RE_QUARTER.find(clean).also { m = it } != null -> {
                    val (qMo, qDa) = when (m!!.groupValues[1].toInt()) {
                        1 -> 3 to 31
                        2 -> 6 to 30
                        3 -> 9 to 30
                        else -> 12 to 31
                    }
                    var cand = LocalDate.of(ty, qMo, qDa)
                    if (cand.isBefore(today)) cand = LocalDate.of(ty + 1, qMo, qDa)
                    date = cand
                    cut(m!!.value)
                }
                RE_HALF_YEAR.find(clean).also { m = it } != null -> {
                    val (hMo, hDa) = if (m!!.groupValues[1] == "상반기") 6 to 30 else 12 to 31
                    var cand = LocalDate.of(ty, hMo, hDa)
                    if (cand.isBefore(today)) cand = LocalDate.of(ty + 1, hMo, hDa)
                    date = cand
                    cut(m!!.value)
                }
                RE_YEAR_END.find(clean).also { m = it } != null -> {
                    date = LocalDate.of(ty, 12, 31)
                    cut(m!!.value)
                }
                RE_MONTH_END.find(clean).also { m = it } != null -> {
                    date = YearMonth.of(ty, tm).atEndOfMonth()
                    cut(m!!.value)
                }
                RE_MONTH_EARLY.find(clean).also { m = it } != null -> {
                    var cand = LocalDate.of(ty, tm, 5)
                    if (cand.isBefore(today)) {
                        cand = YearMonth.of(ty, tm).plusMonths(1).atDay(5)
                    }
                    date = cand
                    cut(m!!.value)
                }
                RE_NATIVE_DAYS.find(clean).also { m = it } != null -> {
                    date = today.plusDays(NATIVE_DAY_OFFSET[m!!.groupValues[1]]!!)
                    cut(m!!.value)
                }
                RE_ONE_WEEK.find(clean).also { m = it } != null -> {
                    date = today.plusDays(7)
                    cut(m!!.value)
                }
                RE_TWO_WEEKS.find(clean).also { m = it } != null -> {
                    date = today.plusDays(14)
                    cut(m!!.value)
                }
                RE_N_WEEKS.find(clean).also { m = it } != null -> {
                    val nw = m!!.groupValues[1].toInt()
                    if (nw in 1..12) {
                        date = today.plusDays(nw * 7L)
                        cut(m!!.value)
                    }
                }
                RE_ONE_MONTH.find(clean).also { m = it } != null -> {
                    val nextYm = YearMonth.of(ty, tm).plusMonths(1)
                    date = nextYm.atDay(minOf(td, nextYm.lengthOfMonth()))
                    cut(m!!.value)
                }
                RE_N_MONTHS.find(clean).also { m = it } != null -> {
                    val addM = m!!.groupValues[1].toInt()
                    if (addM in 1..12) {
                        val targetYm = YearMonth.of(ty, tm).plusMonths(addM.toLong())
                        date = targetYm.atDay(minOf(td, targetYm.lengthOfMonth()))
                        cut(m!!.value)
                    }
                }
                RE_N_DAYS_REL.find(clean).also { m = it } != null -> {
                    val nDays = m!!.groupValues[1].toInt()
                    if (nDays in 1..90) {
                        date = today.plusDays(nDays.toLong())
                        cut(m!!.value)
                    }
                }
                RE_DAY_ONLY.find(clean).also { m = it } != null -> {
                    val da = m!!.groupValues[1].toInt()
                    if (da in 1..31) {
                        var ym = YearMonth.of(ty, tm)
                        if (da < td) ym = ym.plusMonths(1)
                        date = ym.atDay(minOf(da, ym.lengthOfMonth()))
                        cut(m!!.value)
                    }
                }
            }
        }

        // 3) 시간 인식 (오전/오후 H시 M분/반, 오전/오후 H:MM, 구어체 시간대)
        when {
            RE_TIME_KO.find(clean).also { m = it } != null -> {
                val ampm = m!!.groupValues[1]
                var h = m!!.groupValues[2].toInt()
                val mi = when {
                    m!!.groupValues[4].isNotEmpty() -> 30
                    m!!.groupValues[3].isNotEmpty() -> m!!.groupValues[3].toInt()
                    else -> 0
                }
                if ((ampm == "오후" || ampm == "저녁" || ampm == "밤") && h < 12) h += 12
                else if (ampm == "낮" && h in 1..6) h += 12
                else if ((ampm == "오전" || ampm == "아침") && h == 12) h = 0
                else if (ampm.isEmpty() && h in 1..6) h += 12
                if (h in 0..23 && mi in 0..59) {
                    time = "%02d:%02d".format(h, mi)
                    cut(m!!.value)
                }
            }
            RE_TIME_COLON.find(clean).also { m = it } != null -> {
                val ampm = m!!.groupValues[1]
                var h = m!!.groupValues[2].toInt()
                val mi = m!!.groupValues[3].toInt()
                if ((ampm == "오후" || ampm == "저녁" || ampm == "밤") && h < 12) h += 12
                else if (ampm == "낮" && h in 1..6) h += 12
                else if ((ampm == "오전" || ampm == "아침") && h == 12) h = 0
                if (h in 0..23 && mi in 0..59) {
                    time = "%02d:%02d".format(h, mi)
                    cut(m!!.value)
                }
            }
            RE_TIME_BEFORE_LUNCH.find(clean).also { m = it } != null -> {
                time = "11:30"
                cut(m!!.value)
            }
            RE_TIME_NOON.find(clean).also { m = it } != null -> {
                time = "12:00"
                cut(m!!.value)
            }
            RE_TIME_AFTERNOON.find(clean).also { m = it } != null -> {
                time = "17:00"
                cut(m!!.value)
            }
            RE_TIME_BEFORE_OFF.find(clean).also { m = it } != null -> {
                time = "18:00"
                cut(m!!.value)
            }
            RE_TIME_MIDNIGHT.find(clean).also { m = it } != null -> {
                time = "23:59"
                cut(m!!.value)
            }
        }

        // 4) 잔여 조사·구두점 정리 (PC parseWhen 동일)
        if (date != null) {
            clean = RE_CLEAN_DOW.replace(clean, " ")
            clean = RE_CLEAN_POST.replace(clean, " ")
        }
        clean = RE_CLEAN_LEAD.replace(clean, "")
        clean = RE_MULTI_SPACE.replace(clean, " ")
        clean = RE_TRIM_PUNCT.replace(clean, "")

        return ParsedSchedule(
            date = date,
            time = time,
            rrule = rrule,
            rlabel = rlabel,
            title = clean.ifEmpty { text.trim() },
            isBusinessRoutine = isBizRoutine
        )
    }

    private fun extractKoDays(str: String): List<Char> {
        val cleaned = str.replace("요일", "").replace("욜", "")
        val found = mutableListOf<Char>()
        for (ch in cleaned) {
            if (KO_TO_BYDAY.containsKey(ch) && ch !in found) {
                found.add(ch)
            }
        }
        return found
    }

    private fun nearestMatchingDow(base: LocalDate, dows: List<DayOfWeek>): LocalDate {
        for (i in 0L until 14L) {
            val cand = base.plusDays(i)
            if (cand.dayOfWeek in dows) return cand
        }
        return base
    }

    private fun nthDowInMonth(ym: YearMonth, nth: Int, targetDow: DayOfWeek): LocalDate? {
        val dim = ym.lengthOfMonth()
        return if (nth > 0) {
            val firstDow = ym.atDay(1).dayOfWeek.value
            val da = 1 + ((targetDow.value - firstDow + 7) % 7) + (nth - 1) * 7
            if (da <= dim) ym.atDay(da) else null
        } else {
            val lastDow = ym.atDay(dim).dayOfWeek.value
            val da = dim - ((lastDow - targetDow.value + 7) % 7)
            if (da >= 1) ym.atDay(da) else null
        }
    }

    private fun nearestMonthlyOrdinal(
        base: LocalDate,
        ords: List<Int>,
        dows: List<DayOfWeek>
    ): LocalDate {
        val cands = mutableListOf<LocalDate>()
        val baseYm = YearMonth.from(base)
        for (mOff in 0L until 3L) {
            val ym = baseYm.plusMonths(mOff)
            for (o in ords) {
                for (dw in dows) {
                    val d = nthDowInMonth(ym, o, dw)
                    if (d != null && !d.isBefore(base)) cands.add(d)
                }
            }
        }
        return cands.minOrNull() ?: base
    }
}
