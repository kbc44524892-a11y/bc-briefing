#!/bin/bash
# 공개한 설치 파일을 그대로 깔아 본다: 새로 설치, 예전 판 위에 덮어 설치.
B=https://github.com/kbc44524892-a11y/bc-briefing/releases/download
P=com.bcbriefing.android
NEW=${NEW:-0.2.0}
for v in 0.1.2 0.1.5 $NEW; do curl -sfL -o $v.apk $B/android-v$v/bc-briefing-android-v$v.apk || exit 1; done
fail=0
try(){ out=$(adb install -r "$2" 2>&1 | tr "\r\n" "  "); echo "RESULT|$1|$out"; [[ "$out" == *"$3"* ]] || fail=1; }
try "새로 설치" $NEW.apk Success
adb shell am start -W -n $P/.MainActivity | grep Status; sleep 6
adb shell pidof $P >/dev/null && echo "RESULT|앱 실행|켜짐" || { echo "RESULT|앱 실행|꺼짐"; fail=1; }
adb uninstall $P
try "0.1.5 설치" 0.1.5.apk Success
try "0.1.5 위에 덮어 설치" $NEW.apk Success
adb uninstall $P
try "0.1.2 설치" 0.1.2.apk Success
try "0.1.2 위에 덮어 설치(서명이 달라 막혀야 정상)" $NEW.apk INSTALL_FAILED_UPDATE_INCOMPATIBLE
adb uninstall $P
try "0.1.2를 지운 뒤 설치" $NEW.apk Success
exit $fail
