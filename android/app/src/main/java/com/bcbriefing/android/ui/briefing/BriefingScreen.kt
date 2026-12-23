package com.bcbriefing.android.ui.briefing

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bcbriefing.android.BuildConfig
import com.bcbriefing.android.domain.compat.BriefingCompatCodec
import com.bcbriefing.android.domain.compat.BriefingCompatCodec.koShort
import com.bcbriefing.android.domain.compat.BriefingEvent
import com.bcbriefing.android.domain.compat.BriefingTask
import com.bcbriefing.android.domain.compat.DescBlockKind
import com.bcbriefing.android.domain.compat.EventCheckState
import kotlinx.coroutines.launch
import java.time.LocalDate

private object BcColors {
    val Bg = Color(0xFFF5F7FA)
    val Surface = Color(0xFFFFFFFF)
    val Fg = Color(0xFF1B2028)
    val Muted = Color(0xFF5C6675)
    val Faint = Color(0xFF8892A0)
    val Line = Color(0xFFE2E7EF)
    val LineStrong = Color(0xFFCFD7E3)
    val Accent = Color(0xFF1F5A8A)
    val AccentSoft = Color(0xFFE7F1FA)
    val AccentBorder = Color(0xFFC5DCF2)
    val Warn = Color(0xFFB3342B)
    val WarnSoft = Color(0xFFFBECEB)
    val Amber = Color(0xFF8F5510)
    val AmberSoft = Color(0xFFFDEEDB)
}

@Composable
fun BriefingScreen(
    state: BriefingUiState,
    onRefresh: () -> Unit,
    onConnectGoogle: () -> Unit,
    onEnterDemoMode: () -> Unit,
    onQuickAdd: (String) -> Unit,
    onSearchChange: (String) -> Unit,
    onToggleEventDone: (BriefingEvent) -> Unit,
    onToggleEventStar: (BriefingEvent) -> Unit,
    onAddEventMemo: (BriefingEvent, String) -> Unit,
    onDeleteEvent: (BriefingEvent, Boolean) -> Unit,
    onCompleteTask: (BriefingTask) -> Unit,
    onToggleTaskStar: (BriefingTask) -> Unit,
    onAddTaskMemo: (BriefingTask, String) -> Unit,
    onDeleteTask: (BriefingTask) -> Unit
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    var quickInput by remember { mutableStateOf("") }
    var memoTargetEvent by remember { mutableStateOf<BriefingEvent?>(null) }
    var memoTargetTask by remember { mutableStateOf<BriefingTask?>(null) }
    var recurringDeleteTarget by remember { mutableStateOf<BriefingEvent?>(null) }

    val todayOpenCount = state.today.count { it.state != EventCheckState.DONE }
    val totalUrgent = state.overdue.size + todayOpenCount
    val canBrowse = state.isSignedIn || state.isDemoMode

    Scaffold(containerColor = BcColors.Bg) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(BcColors.Bg)
        ) {
            // 상단 브리핑 헤더
            Surface(
                color = BcColors.Surface,
                shadowElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                "BC 브리핑",
                                color = BcColors.Fg,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = if (state.overdue.isNotEmpty()) BcColors.Warn else BcColors.AccentSoft
                            ) {
                                Text(
                                    text = "$totalUrgent",
                                    color = if (state.overdue.isNotEmpty()) Color.White else BcColors.Accent,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                            Text(
                                text = "v${BuildConfig.VERSION_NAME}",
                                color = BcColors.Faint,
                                fontSize = 11.sp
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (state.isDemoMode) {
                                TextButton(onClick = onConnectGoogle) {
                                    Text(
                                        "Google 연결",
                                        color = BcColors.Accent,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            } else {
                                TextButton(onClick = if (state.isSignedIn) onRefresh else onConnectGoogle) {
                                    Text(
                                        if (state.isSignedIn) "새로고침" else "Google 연결",
                                        color = BcColors.Accent,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }

                    if (state.isDemoMode) {
                        Spacer(Modifier.height(6.dp))
                        Surface(
                            color = BcColors.AccentSoft,
                            border = BorderStroke(1.dp, BcColors.AccentBorder),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "데모 모드 (샘플 데이터)",
                                color = BcColors.Accent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }

                    if (state.isLoading) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = BcColors.Accent,
                            trackColor = BcColors.AccentSoft
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.error?.let {
                    Surface(
                        color = BcColors.WarnSoft,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(it, color = BcColors.Warn, fontSize = 12.sp, modifier = Modifier.padding(10.dp))
                    }
                }
                state.message?.let {
                    Surface(
                        color = BcColors.AccentSoft,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(it, color = BcColors.Accent, fontSize = 12.sp, modifier = Modifier.padding(10.dp))
                    }
                }

                if (!canBrowse) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = BcColors.Surface),
                        border = BorderStroke(1.dp, BcColors.LineStrong),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("PC BC 브리핑과 실시간 동기화", color = BcColors.Fg, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Text("Google 계정을 연결하면 PC와 같은 일정 · 할 일을 확인하고 홈 위젯으로 바로 등록할 수 있습니다.", color = BcColors.Muted, fontSize = 13.sp)
                            Button(
                                onClick = onConnectGoogle,
                                colors = ButtonDefaults.buttonColors(containerColor = BcColors.Accent),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Google 계정 연결하기")
                            }
                            OutlinedButton(
                                onClick = onEnterDemoMode,
                                border = BorderStroke(1.dp, BcColors.Accent),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = BcColors.Accent),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("로그인 없이 둘러보기 (데모 모드)", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    return@Scaffold
                }

                // 자연어 빠른 등록 입력창
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = quickInput,
                        onValueChange = { quickInput = it },
                        placeholder = {
                            Text("빠른 등록 (예: 내일 3시 회의, 장보기)", color = BcColors.Faint, fontSize = 13.sp)
                        },
                        textStyle = TextStyle(color = BcColors.Fg, fontSize = 14.sp),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (quickInput.isNotBlank()) {
                                    onQuickAdd(quickInput)
                                    quickInput = ""
                                }
                            }
                        ),
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = BcColors.Fg,
                            unfocusedTextColor = BcColors.Fg,
                            cursorColor = BcColors.Accent,
                            focusedContainerColor = BcColors.Surface,
                            unfocusedContainerColor = BcColors.Surface,
                            focusedBorderColor = BcColors.Accent,
                            unfocusedBorderColor = BcColors.Line
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            if (quickInput.isNotBlank()) {
                                onQuickAdd(quickInput)
                                quickInput = ""
                            }
                        },
                        enabled = quickInput.isNotBlank(),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BcColors.Accent)
                    ) {
                        Text("등록", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                // 통합 검색창 (PC #main-q 스타일)
                OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = onSearchChange,
                    placeholder = { Text("일정 · 할 일 · 메모 통합 검색", color = BcColors.Faint, fontSize = 13.5.sp) },
                    textStyle = TextStyle(color = BcColors.Fg, fontSize = 14.sp),
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = BcColors.Fg,
                        unfocusedTextColor = BcColors.Fg,
                        cursorColor = BcColors.Accent,
                        focusedContainerColor = BcColors.Surface,
                        unfocusedContainerColor = BcColors.Surface,
                        focusedBorderColor = BcColors.Accent,
                        unfocusedBorderColor = BcColors.Line
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                // 섹션 점프 카운트 칩 (지연 · 오늘 · 7일 내 · 할 일 · 30일 내)
                val overdueIdx = 0
                val todayIdx = if (state.overdue.isNotEmpty()) state.overdue.size + 1 else 0
                val nearIdx = todayIdx + state.today.size + 1
                val tasksIdx = nearIdx + state.near7.size + 1
                val soonIdx = tasksIdx + state.tasks.size + 1

                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item {
                        CountChip("오늘", todayOpenCount, warn = todayOpenCount > 0) {
                            scope.launch { listState.animateScrollToItem(todayIdx) }
                        }
                    }
                    item {
                        CountChip("지연", state.overdue.size, warn = state.overdue.isNotEmpty()) {
                            scope.launch { listState.animateScrollToItem(overdueIdx) }
                        }
                    }
                    item {
                        CountChip("7일 내", state.near7.size, warn = false) {
                            scope.launch { listState.animateScrollToItem(nearIdx) }
                        }
                    }
                    item {
                        CountChip("할 일", state.tasks.size, warn = false) {
                            scope.launch { listState.animateScrollToItem(tasksIdx) }
                        }
                    }
                    item {
                        CountChip("30일 내", state.soon30.size, warn = false) {
                            scope.launch { listState.animateScrollToItem(soonIdx) }
                        }
                    }
                }

                // 메인 브리핑 피드
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (state.overdue.isNotEmpty()) {
                        item(key = "hdr_overdue") { SectionHeader("지연 · 미완 확인", state.overdue.size, warn = true) }
                        items(state.overdue, key = { "ov_${it.id}" }) { ev ->
                            BriefingEventRow(
                                event = ev,
                                onToggleDone = { onToggleEventDone(ev) },
                                onToggleStar = { onToggleEventStar(ev) },
                                onMemo = { memoTargetEvent = ev },
                                onDelete = {
                                    if (!ev.recurringEventId.isNullOrBlank()) recurringDeleteTarget = ev
                                    else onDeleteEvent(ev, false)
                                }
                            )
                        }
                    }

                    val todayDate = LocalDate.now()
                    item(key = "hdr_today") {
                        SectionHeader("오늘 ${todayDate.monthValue}/${todayDate.dayOfMonth}(${todayDate.dayOfWeek.koShort()})", state.today.size)
                    }
                    if (state.today.isEmpty()) {
                        item(key = "empty_today") { EmptyRow("오늘 예정된 일정이 없습니다.") }
                    } else {
                        items(state.today, key = { "td_${it.id}" }) { ev ->
                            BriefingEventRow(
                                event = ev,
                                onToggleDone = { onToggleEventDone(ev) },
                                onToggleStar = { onToggleEventStar(ev) },
                                onMemo = { memoTargetEvent = ev },
                                onDelete = {
                                    if (!ev.recurringEventId.isNullOrBlank()) recurringDeleteTarget = ev
                                    else onDeleteEvent(ev, false)
                                }
                            )
                        }
                    }

                    item(key = "hdr_near7") { SectionHeader("임박 · D-7 이내", state.near7.size) }
                    if (state.near7.isEmpty()) {
                        item(key = "empty_near7") { EmptyRow("없음") }
                    } else {
                        items(state.near7, key = { "n7_${it.id}" }) { ev ->
                            BriefingEventRow(
                                event = ev,
                                onToggleDone = { onToggleEventDone(ev) },
                                onToggleStar = { onToggleEventStar(ev) },
                                onMemo = { memoTargetEvent = ev },
                                onDelete = {
                                    if (!ev.recurringEventId.isNullOrBlank()) recurringDeleteTarget = ev
                                    else onDeleteEvent(ev, false)
                                }
                            )
                        }
                    }

                    item(key = "hdr_tasks") { SectionHeader("할 일 · Google Tasks", state.tasks.size) }
                    if (state.tasks.isEmpty()) {
                        item(key = "empty_tasks") { EmptyRow("없음") }
                    } else {
                        items(state.tasks, key = { "tk_${it.id}" }) { tk ->
                            BriefingTaskRow(
                                task = tk,
                                onComplete = { onCompleteTask(tk) },
                                onToggleStar = { onToggleTaskStar(tk) },
                                onMemo = { memoTargetTask = tk },
                                onDelete = { onDeleteTask(tk) }
                            )
                        }
                    }

                    item(key = "hdr_soon30") { SectionHeader("다가옴 · D-8 ~ D-30", state.soon30.size) }
                    if (state.soon30.isEmpty()) {
                        item(key = "empty_soon30") { EmptyRow("없음") }
                    } else {
                        items(state.soon30, key = { "s30_${it.id}" }) { ev ->
                            BriefingEventRow(
                                event = ev,
                                onToggleDone = { onToggleEventDone(ev) },
                                onToggleStar = { onToggleEventStar(ev) },
                                onMemo = { memoTargetEvent = ev },
                                onDelete = {
                                    if (!ev.recurringEventId.isNullOrBlank()) recurringDeleteTarget = ev
                                    else onDeleteEvent(ev, false)
                                }
                            )
                        }
                    }

                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }

    memoTargetEvent?.let { ev ->
        MemoInputDialog(ev.title, { memoTargetEvent = null }) { text ->
            onAddEventMemo(ev, text)
            memoTargetEvent = null
        }
    }
    memoTargetTask?.let { tk ->
        MemoInputDialog(tk.title, { memoTargetTask = null }) { text ->
            onAddTaskMemo(tk, text)
            memoTargetTask = null
        }
    }
    recurringDeleteTarget?.let { ev ->
        AlertDialog(
            onDismissRequest = { recurringDeleteTarget = null },
            containerColor = BcColors.Surface,
            title = { Text("반복 일정 삭제", color = BcColors.Fg) },
            text = { Text("「${ev.title}」은(는) 반복 일정입니다. 어디까지 삭제할까요?", color = BcColors.Muted) },
            confirmButton = {
                TextButton(onClick = { onDeleteEvent(ev, true); recurringDeleteTarget = null }) {
                    Text("반복 전체 삭제", color = BcColors.Warn, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { onDeleteEvent(ev, false); recurringDeleteTarget = null }) {
                        Text("이 날짜만 삭제", color = BcColors.Accent)
                    }
                    TextButton(onClick = { recurringDeleteTarget = null }) {
                        Text("취소", color = BcColors.Muted)
                    }
                }
            }
        )
    }
}

@Composable
private fun CountChip(label: String, count: Int, warn: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (warn) BcColors.WarnSoft else BcColors.Surface,
        border = BorderStroke(1.dp, if (warn) Color(0xFFF0C6C3) else BcColors.Line),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, color = if (warn) BcColors.Warn else BcColors.Muted, fontSize = 12.sp)
            Text(
                "$count",
                color = if (warn) BcColors.Warn else BcColors.Fg,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun SectionHeader(title: String, count: Int, warn: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 2.dp, start = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = title,
            color = if (warn) BcColors.Warn else BcColors.Fg,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "$count",
            color = BcColors.Faint,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun EmptyRow(text: String) {
    Text(
        text = text,
        color = BcColors.Faint,
        fontSize = 12.5.sp,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
    )
}

@Composable
private fun BriefingEventRow(
    event: BriefingEvent,
    onToggleDone: () -> Unit,
    onToggleStar: () -> Unit,
    onMemo: () -> Unit,
    onDelete: () -> Unit
) {
    val isDone = event.state == EventCheckState.DONE
    var expanded by remember { mutableStateOf(false) }

    val ddLabel = when {
        event.dd < 0 -> "D+${-event.dd}"
        event.dd == 0L -> "오늘"
        else -> "D-${event.dd}"
    }
    val ddBg = when {
        event.dd < 0 -> BcColors.WarnSoft
        event.dd == 0L -> BcColors.AccentSoft
        event.dd <= 3L -> BcColors.AmberSoft
        else -> BcColors.Bg
    }
    val ddFg = when {
        event.dd < 0 -> BcColors.Warn
        event.dd == 0L -> BcColors.Accent
        event.dd <= 3L -> BcColors.Amber
        else -> BcColors.Muted
    }

    val split = remember(event.description) { BriefingCompatCodec.splitDescription(event.description) }
    val memos = remember(split) { split.blocks.filter { it.kind == DescBlockKind.MEMO || it.kind == DescBlockKind.MOVE } }
    val detail = remember(event.description) { BriefingCompatCodec.meaningfulDetail(event.description) }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (event.starred && !isDone) Color(0xFFFFFDF4) else BcColors.Surface
        ),
        border = BorderStroke(1.dp, if (event.starred && !isDone) Color(0xFFEBD99F) else BcColors.Line),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = isDone,
                    onCheckedChange = { onToggleDone() },
                    colors = CheckboxDefaults.colors(checkedColor = BcColors.Accent)
                )
                Text(
                    text = if (event.starred) "★" else "☆",
                    color = if (event.starred) Color(0xFFD97706) else BcColors.Faint,
                    fontSize = 18.sp,
                    modifier = Modifier
                        .clickable { onToggleStar() }
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                )
                Spacer(Modifier.width(4.dp))
                Surface(shape = RoundedCornerShape(6.dp), color = ddBg) {
                    Text(
                        text = ddLabel,
                        color = ddFg,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = event.title,
                        color = if (isDone) BcColors.Faint else BcColors.Fg,
                        fontSize = 14.sp,
                        fontWeight = if (event.dd <= 3 && !isDone) FontWeight.SemiBold else FontWeight.Normal,
                        textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                        maxLines = if (expanded) 4 else 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val dateInfo = "${event.date.monthValue}/${event.date.dayOfMonth}(${event.date.dayOfWeek.koShort()})" +
                        (event.timed?.let { " $it" } ?: "") +
                        if (memos.isNotEmpty()) " · 메모 ${memos.size}" else ""
                    Text(dateInfo, color = BcColors.Faint, fontSize = 11.5.sp)
                }
            }

            if (expanded || memos.isNotEmpty()) {
                memos.forEach { m ->
                    Surface(
                        color = BcColors.Bg,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 42.dp, top = 4.dp, end = 4.dp)
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Text(m.head, color = BcColors.Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            if (m.body.isNotEmpty()) {
                                Text(m.body, color = BcColors.Fg, fontSize = 12.5.sp)
                            }
                        }
                    }
                }
            }

            if (expanded) {
                if (detail.isNotEmpty()) {
                    Text(
                        text = detail,
                        color = BcColors.Muted,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(start = 42.dp, top = 6.dp, end = 4.dp)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onMemo) { Text("메모", color = BcColors.Accent, fontSize = 12.sp) }
                    TextButton(onClick = onDelete) { Text("삭제", color = BcColors.Warn, fontSize = 12.sp) }
                }
            }
        }
    }
}

@Composable
private fun BriefingTaskRow(
    task: BriefingTask,
    onComplete: () -> Unit,
    onToggleStar: () -> Unit,
    onMemo: () -> Unit,
    onDelete: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val split = remember(task.description) { BriefingCompatCodec.splitDescription(task.description) }
    val memos = remember(split) { split.blocks.filter { it.kind == DescBlockKind.MEMO || it.kind == DescBlockKind.MOVE } }
    val memoCnt = remember(task.description) { BriefingCompatCodec.memoCount(task.description) }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (task.starred) Color(0xFFFFFDF4) else BcColors.Surface
        ),
        border = BorderStroke(1.dp, if (task.starred) Color(0xFFEBD99F) else BcColors.Line),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = false,
                    onCheckedChange = { onComplete() },
                    colors = CheckboxDefaults.colors(checkedColor = BcColors.Accent)
                )
                Text(
                    text = if (task.starred) "★" else "☆",
                    color = if (task.starred) Color(0xFFD97706) else BcColors.Faint,
                    fontSize = 18.sp,
                    modifier = Modifier
                        .clickable { onToggleStar() }
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                )
                Spacer(Modifier.width(4.dp))
                Surface(shape = RoundedCornerShape(6.dp), color = BcColors.Bg) {
                    Text("할 일", color = BcColors.Muted, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                }
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(task.title, color = BcColors.Fg, fontSize = 14.sp)
                    if (memoCnt > 0) {
                        Text("메모 $memoCnt", color = BcColors.Faint, fontSize = 11.5.sp)
                    }
                }
            }
            if (expanded || memos.isNotEmpty()) {
                memos.forEach { m ->
                    Surface(
                        color = BcColors.Bg,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 42.dp, top = 4.dp, end = 4.dp)
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Text(m.head, color = BcColors.Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            if (m.body.isNotEmpty()) {
                                Text(m.body, color = BcColors.Fg, fontSize = 12.5.sp)
                            }
                        }
                    }
                }
            }
            if (expanded) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onMemo) { Text("메모", color = BcColors.Accent, fontSize = 12.sp) }
                    TextButton(onClick = onDelete) { Text("삭제", color = BcColors.Warn, fontSize = 12.sp) }
                }
            }
        }
    }
}

@Composable
private fun MemoInputDialog(title: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var memo by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BcColors.Surface,
        title = { Text("메모 추가 · $title", color = BcColors.Fg, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = memo,
                onValueChange = { memo = it },
                placeholder = { Text("진행 상황을 한두 줄로 적어주세요.", color = BcColors.Faint) },
                textStyle = TextStyle(color = BcColors.Fg, fontSize = 14.sp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = BcColors.Fg,
                    unfocusedTextColor = BcColors.Fg,
                    focusedBorderColor = BcColors.Accent
                ),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { onSave(memo) },
                enabled = memo.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = BcColors.Accent)
            ) { Text("저장") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("취소", color = BcColors.Muted) }
        }
    )
}
