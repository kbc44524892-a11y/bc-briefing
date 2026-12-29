#!/bin/bash
# 가상 폰을 한국어로 바꾸고 한글 자판으로 메모칸에 직접 쳐 본다.
P=com.bcbriefing.android
mkdir -p shots
gradle connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.method=$P.ShellTest#hangulGoesIntoMemoAndTopInput > shots/unit.txt 2>&1; echo "HAN|조합 입력 시험 종료값 $?"
adb logcat -d -s HANGUL:I | tail -3 | sed 's/^/HAN|/'
adb root; sleep 3; adb wait-for-device
adb shell setprop persist.sys.locale ko-KR; adb shell stop; sleep 3; adb shell start; sleep 5
until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done; sleep 25
adb shell svc wifi disable; adb shell svc data disable
gradle installDebug -q
python3 scripts/hangul_page.py app/src/main/assets/page.html page.html
adb push page.html /data/local/tmp/p.html >/dev/null
adb shell "run-as $P mkdir -p files; run-as $P cp /data/local/tmp/p.html files/page-7.html"
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 14
adb exec-out screencap -p > shots/1_main.png
find_tap(){ adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml > shots/u_$2.xml; python3 - "$1" shots/u_$2.xml <<'Y'
import re,sys
x=open(sys.argv[2],encoding='utf-8',errors='ignore').read()
for m in re.finditer(r'<node[^>]*text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x):
    if m[1]==sys.argv[1]:
        a,b,c,d=map(int,m.groups()[1:]); print((a+c)//2,(b+d)//2); break
Y
}
xy=$(find_tap 메모 memo); echo "HAN|메모 단추 $xy"; adb shell input tap $xy; sleep 5
adb exec-out screencap -p > shots/2_keyboard.png
echo "HAN|$(adb shell dumpsys input_method | grep -m1 mCurMethodId | tr -d '\r')"
echo "HAN|$(adb shell dumpsys input_method | grep -m1 -i 'mCurrentSubtype' | tr -d '\r' | cut -c1-200)"
for k in G K S R M F; do adb shell input keyevent KEYCODE_$k; sleep 0.4; done; sleep 1
adb exec-out screencap -p > shots/3_keys.png
