package com.bcbriefing.android.ui.briefing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.bcbriefing.android.domain.compat.BriefingCompatCodec
import com.bcbriefing.android.domain.compat.BriefingEvent
import com.bcbriefing.android.domain.compat.BriefingTask
import com.bcbriefing.android.domain.compat.EventCheckState
import com.bcbriefing.android.domain.parser.KoreanDateParser

@Composable
fun BriefingScreen(
    state: BriefingUiState,
    onConnectGoogle: () -> Unit,
    onSearchChange: (String) -> Unit,
    onQuickAdd: (String) -> Unit,
    onToggleEventDone: (BriefingEvent) -> Unit,
    onToggleEventStar: (BriefingEvent) -> Unit,
    onAddEventMemo: (BriefingEvent, String) -> Unit,
    onDeleteEvent: (BriefingEvent, Boolean) -> Unit,
    onCompleteTask: (BriefingTask) -> Unit,
    onToggleTaskStar: (BriefingTask) -> Unit,
    onAddTaskMemo: (BriefingTask, String) -> Unit,
    onDeleteTask: (BriefingTask) -> Unit,
    onStartUpdate: () -> Unit = {}
) {
    var quickInput by remember { mutableStateOf("") }
    var memoTargetEvent by remember { mutableStateOf<BriefingEvent?>(null) }
    var memoTargetTask by remember { mutableStateOf<BriefingTask?>(null) }
    var recurringDeleteTarget by remember { mutableStateOf<BriefingEvent?>(null) }

    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("BC 브리핑", style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = onConnectGoogle) {
                    Text(if (state.isSignedIn) "새로고침" else "Google 연결")
                }
            }

            if (state.isLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            state.availableUpdate?.let { update ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (state.isUpdating) {
                                    "업데이트 다운로드 중... ${state.updateProgress ?: 0}%"
                                } else {
                                    "⬆ 새 버전 업데이트 (v${update.version})"
                                },
                                style = MaterialTheme.typography.titleSmall
                            )
                            Button(
                                onClick = onStartUpdate,
                                enabled = !state.isUpdating
                            ) {
                                Text(if (state.isUpdating) "진행 중" else "업데이트")
                            }
                        }
                        if (state.isUpdating) {
                            val progress = state.updateProgress
                            if (progress != null && progress > 0) {
                                LinearProgressIndicator(
                                    progress = { progress / 100f },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }

            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            state.message?.let {
                Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
            }

            if (!state.isSignedIn) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("PC BC 브리핑과 실시간 동기화", style = MaterialTheme.typography.titleMedium)
                        Text("Google 계정을 연결하면 PC와 같은 Calendar · Tasks 목록을 바로 확인하고 위젯으로 등록할 수 있습니다.")
                        Button(onClick = onConnectGoogle) {
                            Text("Google 계정 연결하기")
                        }
                    }
                }
                return@Scaffold
            }

            // 빠른 등록 입력창 (실시간 파싱 배지)
            val parsed = remember(quickInput) { KoreanDateParser.parseWhen(quickInput) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = quickInput,
                    onValueChange = { quickInput = it },
                    placeholder = { Text("예: 내일 3시 회의, 매주 월수 운동") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        onQuickAdd(quickInput)
                        quickInput = ""
                    },
                    enabled = quickInput.isNotBlank()
                ) {
                    Text("등록")
                }
            }
            if (quickInput.isNotBlank()) {
                val badge = when {
                    parsed.rlabel != null -> "${parsed.rlabel}" + (parsed.time?.let { " $it" } ?: "")
                    parsed.date != null -> "${parsed.date}" + (parsed.time?.let { " $it" } ?: "")
                    else -> "할 일 (Google Tasks)"
                }
                Text("파싱 미리보기: $badge · ${parsed.title}", style = MaterialTheme.typography.labelMedium)
            }

            // 통합 검색창
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onSearchChange,
                placeholder = { Text("일정 · 할 일 · 메모 통합 검색") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // 요약 카운트 칩
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item { AssistChip(onClick = {}, label = { Text("지연 ${state.overdue.size}") }) }
                item { AssistChip(onClick = {}, label = { Text("오늘 ${state.today.count { it.state != EventCheckState.DONE }}") }) }
                item { AssistChip(onClick = {}, label = { Text("7일 내 ${state.near7.size}") }) }
                item { AssistChip(onClick = {}, label = { Text("30일 내 ${state.soon30.size}") }) }
                item { AssistChip(onClick = {}, label = { Text("할 일 ${state.tasks.size}") }) }
            }

            // 브리핑 섹션 목록
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (state.overdue.isNotEmpty()) {
                    item { SectionHeader("지연 · 미완 확인", state.overdue.size) }
                    items(state.overdue, key = { "ov_${it.id}" }) { ev ->
                        EventItemCard(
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

                item { SectionHeader("오늘", state.today.size) }
                items(state.today, key = { "td_${it.id}" }) { ev ->
                    EventItemCard(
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

                item { SectionHeader("임박 · 7일 내", state.near7.size) }
                items(state.near7, key = { "n7_${it.id}" }) { ev ->
                    EventItemCard(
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

                item { SectionHeader("할 일 · Google Tasks", state.tasks.size) }
                items(state.tasks, key = { "tk_${it.id}" }) { tk ->
                    TaskItemCard(
                        task = tk,
                        onComplete = { onCompleteTask(tk) },
                        onToggleStar = { onToggleTaskStar(tk) },
                        onMemo = { memoTargetTask = tk },
                        onDelete = { onDeleteTask(tk) }
                    )
                }

                item { SectionHeader("다가옴 · 30일 내", state.soon30.size) }
                items(state.soon30, key = { "s30_${it.id}" }) { ev ->
                    EventItemCard(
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

                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }

    // 메모 추가 다이얼로그
    memoTargetEvent?.let { ev ->
        MemoInputDialog(
            title = ev.title,
            onDismiss = { memoTargetEvent = null },
            onSave = { text ->
                onAddEventMemo(ev, text)
                memoTargetEvent = null
            }
        )
    }
    memoTargetTask?.let { tk ->
        MemoInputDialog(
            title = tk.title,
            onDismiss = { memoTargetTask = null },
            onSave = { text ->
                onAddTaskMemo(tk, text)
                memoTargetTask = null
            }
        )
    }

    // v2.5.2 반복 일정 삭제 선택 다이얼로그 (이 날짜만 vs 반복 전체)
    recurringDeleteTarget?.let { ev ->
        AlertDialog(
            onDismissRequest = { recurringDeleteTarget = null },
            title = { Text("반복 일정 삭제") },
            text = { Text("「${ev.title}」은(는) 반복 일정입니다. 어디까지 삭제할까요?") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteEvent(ev, true)
                    recurringDeleteTarget = null
                }) {
                    Text("반복 전체 삭제", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        onDeleteEvent(ev, false)
                        recurringDeleteTarget = null
                    }) { Text("이 날짜만 삭제") }
                    TextButton(onClick = { recurringDeleteTarget = null }) { Text("취소") }
                }
            }
        )
    }
}

@Composable
private fun SectionHeader(title: String, count: Int) {
    Text(
        text = "$title ($count)",
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
    )
}

@Composable
private fun EventItemCard(
    event: BriefingEvent,
    onToggleDone: () -> Unit,
    onToggleStar: () -> Unit,
    onMemo: () -> Unit,
    onDelete: () -> Unit
) {
    val isDone = event.state == EventCheckState.DONE
    val memoCnt = BriefingCompatCodec.memoCount(event.description)
    val detail = BriefingCompatCodec.meaningfulDetail(event.description)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = isDone, onCheckedChange = { onToggleDone() })
                TextButton(onClick = onToggleStar) { Text(if (event.starred) "★" else "☆") }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = event.title,
                        textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Text(
                        text = "${event.date}" + (event.timed?.let { " $it" } ?: " 종일") +
                            if (memoCnt > 0) " · 메모 $memoCnt" else "",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
            if (detail.isNotEmpty()) {
                Text(detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 12.dp))
            }
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onMemo) { Text("메모") }
                TextButton(onClick = onDelete) { Text("삭제") }
            }
        }
    }
}

@Composable
private fun TaskItemCard(
    task: BriefingTask,
    onComplete: () -> Unit,
    onToggleStar: () -> Unit,
    onMemo: () -> Unit,
    onDelete: () -> Unit
) {
    val memoCnt = BriefingCompatCodec.memoCount(task.description)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = false, onCheckedChange = { onComplete() })
                TextButton(onClick = onToggleStar) { Text(if (task.starred) "★" else "☆") }
                Column(modifier = Modifier.weight(1f)) {
                    Text(task.title, style = MaterialTheme.typography.bodyLarge)
                    if (memoCnt > 0) {
                        Text("메모 $memoCnt", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onMemo) { Text("메모") }
                TextButton(onClick = onDelete) { Text("삭제") }
            }
        }
    }
}

@Composable
private fun MemoInputDialog(
    title: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var memo by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("메모 추가 · $title") },
        text = {
            OutlinedTextField(
                value = memo,
                onValueChange = { memo = it },
                placeholder = { Text("진행 상황을 한두 줄로 적어주세요.") },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(onClick = { onSave(memo) }, enabled = memo.isNotBlank()) { Text("저장") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("취소") }
        }
    )
}
