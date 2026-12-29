#!/bin/bash
P=com.bcbriefing.android
mkdir -p shots
gradle connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=$P.ShellTest#hangulVariants > shots/unit.txt 2>&1; echo "HAN|종료값 $?"
adb logcat -d -s HANGUL:I | grep HANGUL | sed 's/.*HANGUL *: /HAN|/'
