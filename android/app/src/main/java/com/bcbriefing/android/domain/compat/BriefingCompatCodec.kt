package com.bcbriefing.android.domain.compat

import com.bcbriefing.android.domain.parser.KrHolidays
import com.bcbriefing.android.domain.parser.ParsedSchedule
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

enum class EventCheckState { OPEN, DONE, NONE }

data class DecodedEventTitle(
    val state: EventCheckState,
    val starred: Boolean,
    val displayTitle: String
)

enum class DescBlockKind { MEMO, MOVE, OTHER }

data class DescBlock(
    val head: String,
    val body: String,
    val kind: DescBlockKind
)

data class SplitDescription(
    val pre: String,
    val blocks: List<DescBlock>
)

data class CalendarCreatePayload(
    val summary: String,
    val description: String,
    val date: LocalDate,
    val time: String?,
    val recurrence: List<String>
)

data class BriefingEvent(
    val id: String,
    val recurringEventId: String?,
    val date: LocalDate,
    val timed: String?,          // "HH:mm" or null
    val endTimed: String?,
    val title: String,
    val rawSummary: String,
    val description: String,
    val state: EventCheckState,
    val starred: Boolean,
    val dd: Long                 // date - today in days
)

data class BriefingTask(
    val id: String,
    val title: String,
    val rawTitle: String,
    val description: String,
    val starred: Boolean,
    val updatedAt: String
)

/**
 * PC BC 브리핑 v2.5.3과 Google Calendar / Google Tasks 데이터 포맷 100% 호환 코덱.
 * - v2.5.1: 평일·공휴일 제외 반복 제목에서 '(평일·공휴일 제외)' 문구 생략 (시간만 표기)
 * - v2.5.2: 반복 일정 삭제 시 단건(id) / 전체(recurringEventId) 분기 지원
 * - v2.5.3: 설명란 신규 저장 시 '(RRULE:...)' 미포함, 기존 일정 상세 표시 시 '(RRULE:...)' 자동 숨김
 */
object BriefingCompatCodec {

    private val RE_PREFIX = Regex("""^\[(\s*|[xXvV])\]\s*(.*)$""")
    private val RE_OPEN_PREFIX = Regex("""^\[\s*\]""")
    private val RE_DONE_PREFIX = Regex("""^\[[xXvV]\]""")
    private val RE_STAR_PREFIX = Regex("""^★\s*""")
    private val RE_BLOCK_HEAD = Regex("""^■\s*(.*)$""")
    private val RE_RRULE_TAG = Regex("""\s*\(RRULE:[^)]+\)""")
    private val RE_HIGH_FREQ = Regex("""(?:^|[\s(])(?:매일|평일)(?:[\s)]|$)|FREQ=DAILY|BYDAY=MO,TU,WE,TH,FR""", RegexOption.IGNORE_CASE)
    private val RE_BIZ_HOLIDAY = Regex("""(?:평일|공휴일\s*제외|BYDAY=MO,TU,WE,TH,FR)""", RegexOption.IGNORE_CASE)

    fun DayOfWeek.koShort(): String = when (this) {
        DayOfWeek.MONDAY -> "월"
        DayOfWeek.TUESDAY -> "화"
        DayOfWeek.WEDNESDAY -> "수"
        DayOfWeek.THURSDAY -> "목"
        DayOfWeek.FRIDAY -> "금"
        DayOfWeek.SATURDAY -> "토"
        DayOfWeek.SUNDAY -> "일"
    }

    fun formatMd(date: LocalDate): String = "${date.monthValue}/${date.dayOfMonth}"

    fun decodeEventTitle(rawSummary: String?): DecodedEventTitle {
        val s = rawSummary.orEmpty().ifEmpty { "(제목 없음)" }
        val m = RE_PREFIX.matchEntire(s)
        val state: EventCheckState
        val afterPrefix: String
        if (m != null) {
            val mark = m.groupValues[1].trim()
            state = if (mark.equals("x", ignoreCase = true) || mark.equals("v", ignoreCase = true)) {
                EventCheckState.DONE
            } else {
                EventCheckState.OPEN
            }
            afterPrefix = m.groupValues[2]
        } else {
            state = EventCheckState.NONE
            afterPrefix = s
        }
        val starred = RE_STAR_PREFIX.containsMatchIn(afterPrefix)
        val displayTitle = if (starred) RE_STAR_PREFIX.replaceFirst(afterPrefix, "") else afterPrefix
        return DecodedEventTitle(state = state, starred = starred, displayTitle = displayTitle)
    }

    fun toggleEventDone(rawSummary: String, willDone: Boolean): String {
        return if (willDone) {
            if (RE_OPEN_PREFIX.containsMatchIn(rawSummary)) {
                RE_OPEN_PREFIX.replaceFirst(rawSummary, "[x]")
            } else {
                "[x] " + RE_DONE_PREFIX.replaceFirst(rawSummary, "").trimStart()
            }
        } else {
            if (RE_DONE_PREFIX.containsMatchIn(rawSummary)) {
                RE_DONE_PREFIX.replaceFirst(rawSummary, "[ ]")
            } else if (RE_OPEN_PREFIX.containsMatchIn(rawSummary)) {
                rawSummary
            } else {
                "[ ] $rawSummary"
            }
        }
    }

    fun toggleEventStar(rawSummary: String, willStar: Boolean): String {
        val m = Regex("""^(\[(?:\s*|[xXvV])\]\s*)(.*)$""").matchEntire(rawSummary)
        val prefix = m?.groupValues?.get(1) ?: ""
        val body = RE_STAR_PREFIX.replaceFirst(m?.groupValues?.get(2) ?: rawSummary, "")
        return prefix + (if (willStar) "★ " else "") + body
    }

    fun toggleTaskStar(rawTitle: String, willStar: Boolean): String {
        val clean = RE_STAR_PREFIX.replaceFirst(rawTitle, "")
        return (if (willStar) "★ " else "") + clean
    }

    /**
     * PC v2.5.3 규격의 Google Calendar 생성 페이로드 구성.
     * - v2.5.3: 설명란에 '(RRULE:...)'를 넣지 않고 한글 반복 안내('반복 — 평일·공휴일 제외')만 기록한다.
     */
    fun buildCalendarPayload(
        parsed: ParsedSchedule,
        rawInput: String,
        today: LocalDate = LocalDate.now(),
        moveWeekendToPrevWorkday: Boolean = false,
        sourceLabel: String = "안드로이드 빠른 입력"
    ): CalendarCreatePayload {
        val baseDate = requireNotNull(parsed.date) { "캘린더 등록에는 날짜가 필요합니다." }
        val day = when {
            parsed.isBusinessRoutine -> KrHolidays.nextBusinessDay(baseDate)
            moveWeekendToPrevWorkday && KrHolidays.isWeekend(baseDate) -> KrHolidays.prevWorkday(baseDate)
            else -> baseDate
        }
        val moved = day != baseDate && !parsed.isBusinessRoutine
        val dowLabel = day.dayOfWeek.koShort()

        val suffix = when {
            parsed.isBusinessRoutine -> parsed.time.orEmpty()
            parsed.rlabel != null -> parsed.rlabel + (parsed.time?.let { " $it" } ?: "")
            else -> "${formatMd(day)} $dowLabel" + (parsed.time?.let { " $it" } ?: "")
        }
        val summary = "[ ] ${parsed.title}" + if (suffix.isNotEmpty()) " ($suffix)" else ""

        val descLines = buildList {
            add("실제 날짜 — $day($dowLabel)" + (parsed.time?.let { " $it" } ?: " 종일"))
            if (parsed.rlabel != null) {
                add("반복 — ${parsed.rlabel}")
            }
            if (moved) {
                add("원래 날짜 ${formatMd(baseDate)}(${baseDate.dayOfWeek.koShort()})였으나 직전 근무일로 등록")
            }
            add("근거 — $sourceLabel ($today) 「$rawInput」")
        }

        val recurrence = buildList {
            if (parsed.rrule != null) {
                add(parsed.rrule)
                if (parsed.isBusinessRoutine) {
                    KrHolidays.buildHolidayExdates(day, parsed.time)?.let { add(it) }
                }
            }
        }

        return CalendarCreatePayload(
            summary = summary,
            description = descLines.joinToString("\n"),
            date = day,
            time = parsed.time,
            recurrence = recurrence
        )
    }

    /** v2.5.2 반복 일정 삭제 대상 ID 결정 */
    fun resolveDeleteEventId(event: BriefingEvent, deleteEntireSeries: Boolean): String =
        if (deleteEntireSeries && !event.recurringEventId.isNullOrBlank()) {
            event.recurringEventId
        } else {
            event.id
        }

    // --- ■ 메모 블록 및 상세 텍스트(v2.5.3 RRULE 자동 숨김) ---

    fun splitDescription(desc: String?): SplitDescription {
        val trimmed = desc.orEmpty().trim()
        if (trimmed.isEmpty()) return SplitDescription("", emptyList())

        val pre = mutableListOf<String>()
        val rawBlocks = mutableListOf<Pair<String, MutableList<String>>>()

        for (ln in trimmed.lines()) {
            val m = RE_BLOCK_HEAD.matchEntire(ln)
            if (m != null) {
                rawBlocks.add(m.groupValues[1] to mutableListOf())
            } else if (rawBlocks.isNotEmpty()) {
                rawBlocks.last().second.add(ln)
            } else {
                pre.add(ln)
            }
        }

        val blocks = rawBlocks.map { (head, bodyLines) ->
            val kind = when {
                head.startsWith("메모") -> DescBlockKind.MEMO
                head.startsWith("날짜 이동") -> DescBlockKind.MOVE
                else -> DescBlockKind.OTHER
            }
            val body = bodyLines.joinToString("\n").trimStart('\n').trimEnd()
            DescBlock(head = head, body = body, kind = kind)
        }
        return SplitDescription(pre = pre.joinToString("\n").trim(), blocks = blocks)
    }

    /** v2.5.3 meaningfulDetail: 시스템 메타 줄과 '(RRULE:...)' 기술 문자열을 숨긴 읽기용 상세 텍스트 */
    fun meaningfulDetail(desc: String?): String {
        val split = splitDescription(desc)
        val raw = buildList {
            if (split.pre.isNotEmpty()) add(split.pre)
            split.blocks.filter { it.kind == DescBlockKind.OTHER }.forEach { b ->
                add("■ ${b.head}" + if (b.body.isNotEmpty()) "\n${b.body}" else "")
            }
        }.joinToString("\n\n")
        if (raw.isEmpty()) return ""

        return raw.lines()
            .filter { ln ->
                val t = ln.trim()
                t.isNotEmpty() &&
                    !Regex("""^실제\s*날짜\s*[—\-:]""").containsMatchIn(t) &&
                    !Regex("""^원래\s*날짜\s*""").containsMatchIn(t) &&
                    !Regex("""^근거\s*[—\-:]\s*(사용자\s*즉석\s*메모|안드로이드\s*(?:빠른|음성)\s*입력|메시지\s*블록\s*캡처|Google\s*Tasks)""").containsMatchIn(t)
            }
            .map { ln -> RE_RRULE_TAG.replace(ln, "").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .trim()
    }

    fun appendMemo(existingDesc: String?, memoText: String, today: LocalDate = LocalDate.now()): String {
        val cleanMemo = memoText.trim()
        val header = "■ 메모 ($today)"
        val base = existingDesc.orEmpty().trimEnd()
        return if (base.isEmpty()) "$header\n$cleanMemo" else "$base\n\n$header\n$cleanMemo"
    }

    fun updateMemo(existingDesc: String?, memoBlockIndex: Int, newBody: String): String {
        val split = splitDescription(existingDesc)
        val updatedBlocks = split.blocks.mapIndexedNotNull { idx, block ->
            if (idx == memoBlockIndex && block.kind == DescBlockKind.MEMO) {
                val trimmed = newBody.trim()
                if (trimmed.isEmpty()) null else block.copy(body = trimmed)
            } else {
                block
            }
        }
        return buildList {
            if (split.pre.isNotEmpty()) add(split.pre)
            updatedBlocks.forEach { b ->
                add("■ ${b.head}" + if (b.body.isNotEmpty()) "\n${b.body}" else "")
            }
        }.joinToString("\n\n")
    }

    fun memoCount(desc: String?): Int =
        splitDescription(desc).blocks.count { it.kind == DescBlockKind.MEMO }

    // --- PC v2.4.4 / v2.4.7 C안 반복 루틴 필터 및 표시 정렬 ---

    fun compareEvents(a: BriefingEvent, b: BriefingEvent): Int {
        val dateCmp = a.date.compareTo(b.date)
        if (dateCmp != 0) return dateCmp
        val aHasTime = a.timed != null
        val bHasTime = b.timed != null
        if (aHasTime != bHasTime) return if (aHasTime) -1 else 1
        if (aHasTime && bHasTime && a.timed != b.timed) return a.timed!!.compareTo(b.timed!!)
        return a.title.compareTo(b.title)
    }

    fun filterFutureRecurring(events: List<BriefingEvent>): List<BriefingEvent> {
        val sorted = events.sortedWith(::compareEvents)
        data class GroupInfo(val dds: MutableSet<Long> = mutableSetOf(), var highFreq: Boolean = false)

        val groups = mutableMapOf<String, GroupInfo>()
        for (e in sorted) {
            val rid = e.recurringEventId ?: continue
            val g = groups.getOrPut(rid) { GroupInfo() }
            g.dds.add(e.dd)
            if (!g.highFreq && RE_HIGH_FREQ.containsMatchIn("${e.rawSummary} ${e.description}")) {
                g.highFreq = true
            }
        }
        for (g in groups.values) {
            if (g.highFreq) continue
            val arr = g.dds.sorted()
            if (arr.size >= 2) {
                var minGap = Long.MAX_VALUE
                var maxGap = 0L
                for (i in 1 until arr.size) {
                    val gap = arr[i] - arr[i - 1]
                    if (gap < minGap) minGap = gap
                    if (gap > maxGap) maxGap = gap
                }
                if ((arr.size >= 3 && minGap <= 2 && maxGap <= 3) || (arr.size == 2 && minGap == 1L)) {
                    g.highFreq = true
                }
            }
        }

        val seenFuture = mutableSetOf<String>()
        return sorted.filter { e ->
            val rid = e.recurringEventId
            if (rid != null && KrHolidays.isHoliday(e.date) && RE_BIZ_HOLIDAY.containsMatchIn("${e.rawSummary} ${e.description}")) {
                return@filter false
            }
            if (e.dd < 1 || rid == null) return@filter true
            val g = groups[rid]
            if (g != null && g.highFreq) return@filter false
            if (!seenFuture.add(rid)) return@filter false
            true
        }
    }

    fun sortDisplayEvents(list: List<BriefingEvent>): List<BriefingEvent> =
        list.sortedWith(Comparator { a, b ->
            val aDone = if (a.state == EventCheckState.DONE) 1 else 0
            val bDone = if (b.state == EventCheckState.DONE) 1 else 0
            if (aDone != bDone) return@Comparator aDone - bDone
            if (aDone == 0) {
                val aStar = if (a.starred) 0 else 1
                val bStar = if (b.starred) 0 else 1
                if (aStar != bStar) return@Comparator aStar - bStar
            }
            compareEvents(a, b)
        })

    fun sortDisplayTasks(list: List<BriefingTask>): List<BriefingTask> =
        list.sortedBy { if (it.starred) 0 else 1 }

    fun daysBetween(today: LocalDate, target: LocalDate): Long =
        ChronoUnit.DAYS.between(today, target)
}
