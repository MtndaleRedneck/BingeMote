#!/usr/bin/env bash
# Focused API-31 (minSdk) run of the serving-card drop/repost test. API 31 is the
# Android 12 line, where the background foreground-service launch restriction
# landed, so the controls-stop -> minimal-card-returns transition must be proven
# there as well as on the API-34 target run.
set -uo pipefail
mkdir -p parity-evidence-api31
adb install -r app/build/outputs/apk/debug/app-debug.apk || exit 1
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
adb shell settings put global hide_error_dialogs 1
adb shell wm size 1080x2310
adb shell wm density 480
adb shell am instrument -w -r -e class com.bingemote.stream.StreamServiceCardDropTest com.bingemote.test/androidx.test.runner.AndroidJUnitRunner | tee parity-evidence-api31/tests.txt || true
awk '/INSTRUMENTATION_STATUS: class=/{c=$0; sub(/.*class=/,"",c)} /INSTRUMENTATION_STATUS: test=/{t=$0; sub(/.*test=/,"",t)} /INSTRUMENTATION_STATUS_CODE: /{k=$0; sub(/.*CODE: /,"",k); print c "#" t " " k}' parity-evidence-api31/tests.txt | tee parity-evidence-api31/test-results.txt
grep -q "StreamServiceCardDropTest#cardDropsWhenControlsComeUpAndStreamKeepsServing 0" parity-evidence-api31/test-results.txt || { echo "FAIL: the API-31 card-drop test did not pass"; exit 1; }
