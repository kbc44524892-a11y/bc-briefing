# BC 브리핑 Android (v2.5.3 호환 · Phase 2)

PC용 BC 브리핑(v2.5.3)과 **Google Calendar API v3 + Google Tasks API v1**을 실시간 공유하는 Android 네이티브(Kotlin) 앱입니다.

## 모노레포(방법 A) 적용 방법
이 ZIP 안의 `.github/`, `shared/`, `android/` 폴더를 기존 GitHub 저장소(`bc-briefing`) 최상위에 그대로 복사해 넣으면:
- `shared/`에서 PC·Android 공용 규격(`compat_spec.md`), 공휴일(`kr_holidays.json`), 파서 테스트 케이스를 한 번에 관리할 수 있습니다.
- `.github/workflows/build-android.yml` 덕분에 `android/` 코드를 푸시할 때마다 GitHub Actions에서 단위 테스트와 APK 빌드가 자동 실행됩니다.

## 2단계 주요 구현 내역 (v2.5.3 반영)
- **Google OAuth 연동 (`GoogleAuthManager.kt`)**: Google Cloud(`gemi37`)의 Android OAuth 클라이언트 ID(패키지명 `com.bcbriefing.android` + SHA-1)로 동작.
- **Google Calendar v3 & Tasks v1 실시간 동기화**: 지연·오늘·7일 내·30일 내·할 일, 통합 검색, `★` 중요 표시, `■ 메모 (YYYY-MM-DD)` 누적, **v2.5.2 반복 일정 단건/전체 삭제**, **v2.5.3 설명란 `(RRULE:...)` 제거/자동 숨김**.
- **홈 위젯 2종 (Jetpack Glance + 투명 오버레이)**:
  - `VoiceInputWidget` → `VoiceInputOverlayActivity` (Android 내장 `SpeechRecognizer` ko-KR 실시간 인식 → 파싱 배지 → 즉시 등록)
  - `QuickTextWidget` → `QuickInputOverlayActivity` (즉시 키보드 팝업 + 날짜 배지 탭 시 `DatePickerDialog` 수동 수정 + 할 일 전환 → 즉시 등록)
