#!/bin/bash
# 가상 폰에서 앱을 켜 보고 화면을 찍는다(.github/workflows/android-emulator-test.yml에서 실행).
mkdir -p shots
gradle connectedDebugAndroidTest --stacktrace
result=$?
gradle installDebug -q
adb shell am start -W -n com.bcbriefing.android/.MainActivity
sleep 12; adb exec-out screencap -p > shots/main.png
adb root; sleep 3
adb shell input keyevent HOME; sleep 2
adb shell am start -W -n com.bcbriefing.android/.ui.overlay.QuickInputOverlayActivity
sleep 6; adb shell input text "tomorrow"; sleep 2
adb exec-out screencap -p > shots/quick.png
adb logcat -d -s AndroidRuntime:E chromium:W > shots/log.txt
exit $result
