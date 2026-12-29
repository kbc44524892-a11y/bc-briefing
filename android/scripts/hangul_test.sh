#!/bin/bash
# $1: hangulOrder(조합 순서) 또는 hangulRealKeyboard(진짜 한글 자판)
mkdir -p shots
if [ "$1" = hangulRealKeyboard ]; then
  adb root; sleep 3; adb wait-for-device
  adb shell setprop persist.sys.locale ko-KR; adb shell stop; sleep 4; adb shell start; sleep 6
  for i in $(seq 1 60); do [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && break; sleep 2; done; sleep 25
  adb shell svc wifi disable; adb shell svc data disable  # 앱에 넣은 화면으로 시험
fi
gradle connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.bcbriefing.android.ShellTest#$1 > shots/unit.txt 2>&1; echo "HAN|종료값 $?"
grep -m4 -E "Exception|Error|시간 안에" shots/unit.txt | sed 's/^/HAN|/'
adb logcat -d -s HANGUL:I | grep "HANGUL *:" | sed 's/.*HANGUL *: /HAN|/'
adb pull /sdcard/Download shots/ >/dev/null 2>&1; ls shots/Download 2>/dev/null
exit 0
