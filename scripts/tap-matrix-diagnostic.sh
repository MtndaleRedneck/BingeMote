#!/usr/bin/env bash
set -euo pipefail
umask 077
export BINGE_ORDINARY_STOCK_QUALIFICATION=1
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
class=com.bingemote.NotificationTapMatrixTest
report="$scratch/$class.txt"
phase=FIXTURE
finish() { printf 'Tap diagnostic last=%s exit=%d (raw withheld)\n' "$phase" "$1"; }
trap 'finish $?' ERR
# Same ordinary emulator setup; no predecessor, other Android suite, or retry.
{
if [ "${BINGE_ORDINARY_STOCK_QUALIFICATION:-0}" = 1 ]; then
  [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 34 ] &&
  [ "$(adb shell getprop ro.hardware | tr -d '\r')" = ranchu ] &&
  [ "$(adb shell getprop ro.product.cpu.abi | tr -d '\r')" = x86_64 ] || {
    echo 'Stock dismissal qualification requires the exact API 34 emulator'; exit 1;
  }
fi
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Clear only our own FailureDumpRule/test-failure outputs (any extension) so anything
# pulled later belongs to THIS run; dump file names carry the test method
# (FailureDumpRule tags with description.methodName), giving per-test attribution.
if ! adb shell "rm -f /sdcard/Android/data/com.bingemote/files/bm-dump* /sdcard/Android/data/com.bingemote/files/bm-obs* /sdcard/Android/data/com.bingemote/files/bm-stublog* /sdcard/Android/data/com.bingemote/files/bm-logcat* /sdcard/Android/data/com.bingemote/files/bm-andialog* /sdcard/Android/data/com.bingemote/files/bm-dismissed-dialogs.txt /sdcard/Android/data/com.bingemote/files/bm-setup-selected-pc-fail.* /sdcard/Android/data/com.bingemote/files/bm-setup-pin-fail.* /sdcard/Android/data/com.bingemote/files/bm-setup-viewport* /sdcard/Android/data/com.bingemote/files/bm-setup-confirmed-address-fail.*" 2>/dev/null; then
  echo "CLEAR DIAG: stale-evidence cleanup failed - this run's pulls may include files from an earlier run on this emulator"
fi

adb shell wm size 1080x2310
adb shell wm density 480
adb shell settings put system font_scale 1.0
adb shell settings put global hide_error_dialogs 1
adb shell am start -n com.bingemote/.MainActivity --es screen main --es statuscase cur-g
sleep 8
adb shell input keyevent 4
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen main --es statuscase cur-g
sleep 5
adb shell uiautomator dump /sdcard/focused-ui.xml
sleep 3
adb exec-out screencap -p > "$scratch/reconnect.png"
adb exec-out cat /sdcard/focused-ui.xml > "$scratch/reconnect.xml"
} >"$scratch/setup.log" 2>&1
phase=CLASS
adb shell am force-stop com.bingemote >>"$scratch/setup.log" 2>&1
rc=0
adb shell am instrument -w -r -e class "$class" com.bingemote.test/androidx.test.runner.AndroidJUnitRunner >"$report" 2>&1 || rc=$?
phase=PROJECT
verdict=$(awk -v want=23 -v expected_class="$class" -f scripts/classify-raw-instrumentation.awk "$report")
project_rc=0
python3 scripts/project-tap-matrix-diagnostic.py "$report" || project_rc=$?
printf 'Tap classifier %s\n' "$verdict"
if [ "$rc" = 0 ] && [ "$project_rc" = 0 ] && [ "$verdict" = pass ]; then
  phase=COMPLETE
  finish 0
else
  finish 1
  exit 1
fi
