# 삼성 갤럭시 스토어 자동 배포 초기 설정 (1회만 진행)

한 번만 아래 순서를 완료하면, 이후부터는 `android-v*` 태그를 GitHub에 푸시할 때마다 GitHub Actions가 자동으로 서명된 `app-release.apk`를 빌드해서 삼성 갤럭시 스토어에 업로드합니다.

## 1단계: 릴리스 서명 키 생성 및 첫 APK 빌드 (로컬 PC)
- `%LOCALAPPDATA%\업무브리핑\bc-briefing-release.jks` 생성
- `android/keystore.properties`에 키 정보 기록 (`.gitignore` 처리됨, 절대 커밋 금지)
- `gradle assembleRelease`로 첫 `app-release.apk` 생성
- 릴리스 `SHA-1` 지문을 Google Cloud(`gemi37`) Android OAuth 클라이언트에 등록

## 2단계: 갤럭시 스토어 셀러 포털 첫 등록 (1회만 수동)
1. https://seller.samsungapps.com/ 접속 및 무료 셀러 가입
2. **새 앱 추가** → Android 앱 등록 → 첫 `app-release.apk` 업로드
3. **사전 테스트(비공개 베타 테스트)** 추가 → 본인 및 지인의 삼성 계정 이메일 등록 → 베타 배포
4. 앱 상세 페이지에서 12자리 **Content ID** 확인

## 3단계: API 서비스 계정 발급 및 GitHub Secrets 등록 (1회)
1. 셀러 포털 > 지원(Assistance) > **API Service**에서 서비스 계정 생성 (`publishing` 권한) 및 RSA 개인키(`.pem`) 다운로드
2. GitHub 저장소 > **Settings > Secrets and variables > Actions**에 아래 7개 Secret 등록:
   - `ANDROID_KEYSTORE_B64`: `bc-briefing-release.jks`의 Base64 문자열
   - `ANDROID_KEYSTORE_PASSWORD`: 키스토어 비밀번호
   - `ANDROID_KEY_ALIAS`: 키 별칭 (`bc-briefing`)
   - `ANDROID_KEY_PASSWORD`: 키 비밀번호
   - `GALAXY_STORE_SERVICE_ACCOUNT_ID`: 셀러 포털 서비스 계정 ID
   - `GALAXY_STORE_PRIVATE_KEY_B64`: 서비스 계정 `.pem` 개인키의 Base64 문자열
   - `GALAXY_STORE_CONTENT_ID`: 앱의 12자리 Content ID

## 이후 일상 배포 방법
- `android/app/build.gradle.kts`의 `versionCode`와 `versionName`을 올린 뒤 `android-v0.1.x` 태그로 푸시하면 끝입니다.
