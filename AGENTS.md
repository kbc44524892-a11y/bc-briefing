# BC 브리핑 작업 규칙 (모든 AI 공통)

여러 AI 대화가 이 저장소를 함께 고친다. 시작 전에 `git fetch`와 `git status`를 보고, 내가 만들지 않은 수정은 지우거나 함께 커밋하지 않는다.

## 어디를 고치나

| 부분 | 위치 |
|---|---|
| PC 프로그램과 화면 | `src/`, `build/` |
| 폰에서만 다른 화면 처리 | `phone/phone.js`, `phone/phone.css` |
| 폰 앱 틀(위젯, 로그인, 알림) | `android/` |
| 자동으로 만들어지는 파일, 직접 고치지 않음 | `docs/app/index.html`, `android/app/src/main/assets/page.html` |

다른 대화가 같은 부분을 고치는 중이면 따로 `git worktree`를 만들어 작업한다.

## PC 화면을 고쳤을 때

폰은 PC 화면(`src/briefing_ui.html`)을 그대로 쓴다. 고친 뒤 `python phone/build.py`를 실행하고 함께 커밋한다. `main`에 올리면 폰은 재설치 없이 바뀐다.
- 잊으면 `tests/test_phone_page.py`가 실패한다.
- 화면에 새 `/api/...` 기능을 넣으면 폰에서는 "PC에서만 쓸 수 있습니다"로 나온다. 폰에서도 쓰려면 `phone/phone.js`에 넣는다.
- `main`에 올리는 순간 폰에 반영되므로, 덜 된 화면은 올리지 않는다.

## 폰 앱을 다시 설치해야 하는 때

`android/`를 고쳤을 때뿐이다. 되도록 `phone/`에서 해결한다. `phone.js`가 앱에 새 명령을 요구하면 `phone/build.py`의 `MIN_SHELL`과 `PageStore.kt`의 `SHELL_VERSION`을 함께 올린다.
패키지 이름과 서명 키는 바꾸지 않는다. 바꾸면 덮어 설치와 구글 로그인이 안 된다.

## 릴리스

- PC는 `v2.x.x`, 폰은 `android-v0.x.x`로 올린다.
- **깃허브의 "Latest" 표시는 항상 PC 릴리스에 둔다.** PC 프로그램이 이 표시로 새 버전을 찾는다. 폰 릴리스를 올릴 때는 "Set as the latest release"를 끈다.
- 로그인 파일, 개인 설정, 서명 파일은 커밋하지 않는다. 화면과 문서에 기관명·부서명·직함을 넣지 않는다.
