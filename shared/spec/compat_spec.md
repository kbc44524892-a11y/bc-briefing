# BC 브리핑 데이터 호환 규격 (v2.5.3 기준)

PC(Windows)와 Android 앱은 별도 백엔드 없이 **Google Calendar API v3** 및 **Google Tasks API v1**을 통해 실시간 동기화한다. 양쪽 앱은 아래 규격을 반드시 동일하게 유지한다.

## 1. Google Calendar 이벤트 제목 (`summary`)
- 미완료: `[ ] <제목>` 또는 `[ ] ★ <제목>`
- 완료: `[x] <제목>` 또는 `[x] ★ <제목>` (읽기 시 `[x]`, `[X]`, `[v]`, `[V]` 모두 완료로 허용)
- 중요(★) 토글: `[ ] `/`[x] ` 접두어 바로 뒤에 `★ `를 추가/제거
- 날짜/시간 접미사:
  - 일반 일정: `[ ] 제목 (M/D 요일)` 또는 `[ ] 제목 (M/D 요일 HH:MM)`
  - 평일·공휴일 제외 반복 일정 (**v2.5.1**): 제목 뒤에 `(평일·공휴일 제외)` 문구를 붙이지 않음. 시간 지정 시에만 `[ ] 제목 (HH:MM)` 표기.

## 2. Google Calendar 설명란 (`description`)
- 첫 블록:
  - `실제 날짜 — YYYY-MM-DD(요일) 종일` 또는 `실제 날짜 — YYYY-MM-DD(요일) HH:MM`
  - 반복 안내 (**v2.5.3**): `반복 — 평일·공휴일 제외` (내부 기술 문자열 `(RRULE:...)`은 저장하지 않으며, 기존 일정에 포함된 `(RRULE:...)`도 UI 표시 시 자동 제거)
  - 근거 줄: `근거 — <출처> (YYYY-MM-DD) 「<원문>」`
- 누적 메모 블록:
  - `\n\n■ 메모 (YYYY-MM-DD)\n<메모 내용>`
- 날짜 이동 이력 블록:
  - `\n\n■ 날짜 이동 (YYYY-MM-DD) M/D(요일) → M/D(요일)`

## 3. 반복 일정 및 공휴일 제외 (RFC 5545)
- `매일` / `평일` 기본 규칙: `RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR` + `shared/data/kr_holidays.json` 기반 `EXDATE`
  - 종일 일정: `EXDATE;VALUE=DATE:YYYYMMDD,...`
  - 시간 지정 일정: `EXDATE;TZID=Asia/Seoul:YYYYMMDDTHHMM00,...`
- 반복 일정 삭제 (**v2.5.2**):
  - `recurringEventId`가 있는 이벤트 삭제 시 **"이 날짜만 삭제"**(`eventId`)와 **"반복 전체 삭제"**(`recurringEventId`) 선택 제공.
- 미래 반복 일정 자동 정리 (**C안, v2.4.4**):
  - 매일·평일 고빈도 루틴: 지연·오늘에만 표시하고 D-1~D-60 미래 섹션 자동 숨김.
  - 매주·격주·매달 루틴: 미래 섹션에서 가장 가까운 다음 1회만 유지.

## 4. Google Tasks
- 중요 표시: 제목 맨 앞 `★ ` 접두어
- 메모: `notes` 필드에 동일한 `■ 메모 (YYYY-MM-DD)\n<내용>` 블록 누적
