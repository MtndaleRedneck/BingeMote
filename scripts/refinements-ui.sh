set -euo pipefail
mkdir -p refinements-evidence
prepare_device() {
  adb install -r app/build/outputs/apk/debug/app-debug.apk || return 1
  adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || return 1
  adb shell wm size 1080x2310 || return 1
  adb shell wm density 480 || return 1
  adb shell settings put system font_scale 1.0 || return 1
  adb shell settings put global hide_error_dialogs 1 || return 1
  adb shell am start -n com.bingemote/.MainActivity --es screen main --es statuscase cur-g || return 1
  sleep 5 || return 1
  adb shell input keyevent 4 || return 1
  adb shell am force-stop com.bingemote || return 1
}
probe=${REFINEMENTS_LOGS_PROBE:-none}
case "$probe" in
  none|cancel_launch) ;;
  *) echo 'Refinements diagnosis: UNKNOWN PROBE'; exit 1 ;;
esac
if [ "$probe" != "none" ] && { [ "${REFINEMENTS_LOGS_PREFIX:-false}" = "true" ] || [ "${REFINEMENTS_LOGS_MATRIX:-false}" = "true" ]; }; then
  echo 'Refinements diagnosis: CONFLICTING SCOPES'
  exit 1
fi
if [ "$probe" != "none" ] || [ "${REFINEMENTS_LOGS_ONLY:-false}" = "true" ] || [ "${REFINEMENTS_LOGS_PREFIX:-false}" = "true" ] || [ "${REFINEMENTS_LOGS_MATRIX:-false}" = "true" ]; then
  if [ "${REFINEMENTS_LOGS_PREFIX:-false}" = "true" ] && [ "${REFINEMENTS_LOGS_MATRIX:-false}" = "true" ]; then
    echo 'Refinements diagnosis: CONFLICTING SCOPES'
    exit 1
  fi
  umask 077
  raw=$(mktemp)
  trap 'rm -f "$raw"' EXIT
  if ! (prepare_device) >"$raw" 2>&1; then
    echo 'Refinements diagnosis: DEVICE SETUP FAILURE'
    exit 1
  fi
  scope=isolated
  classes=com.bingemote.RefinementsUiTest
  if [ "${REFINEMENTS_LOGS_PREFIX:-false}" = "true" ]; then
    scope=prefix
    classes=com.bingemote.NotificationTapMatrixTest,com.bingemote.HapticTickTest,com.bingemote.ImmediateFlipTest,com.bingemote.DisconnectedPlaybackTest,com.bingemote.RefinementsUiTest
  elif [ "${REFINEMENTS_LOGS_MATRIX:-false}" = "true" ]; then
    scope=matrix
    classes=com.bingemote.NotificationTapMatrixTest
  elif [ "$probe" = "cancel_launch" ]; then
    scope=cancel_launch
    classes='com.bingemote.CancelGestureLaunchProbeTest#demoLaunchShowsSeededTimeAndPause'
  fi
  if ! adb shell am instrument -w -r -e allowCaptures false -e refinementsScope "$scope" -e class "$classes" com.bingemote.test/androidx.test.runner.AndroidJUnitRunner >"$raw" 2>&1; then
    echo 'Refinements diagnosis: TRANSPORT FAILURE'
    exit 1
  fi
  python3 scripts/refinements-verdict.py "$raw" "$scope"
  exit
fi
prepare_device
adb shell am instrument -w -r -e class com.bingemote.NotificationTapMatrixTest,com.bingemote.HapticTickTest,com.bingemote.ImmediateFlipTest,com.bingemote.DisconnectedPlaybackTest,com.bingemote.RefinementsUiTest,com.bingemote.StoreMigrationTest,com.bingemote.SubtitleSheetTest,com.bingemote.SubtitleClientTest,com.bingemote.SubtitleJournalTest com.bingemote.test/androidx.test.runner.AndroidJUnitRunner | tee refinements-evidence/tests.txt
for capture in refinements-yourpc refinements-settings refinements-after-pair-tap subtitle-sheet subtitle-sheet-large-font; do
  adb exec-out cat "/sdcard/Android/data/com.bingemote/files/bm-$capture.png" > "refinements-evidence/$capture.png"
done
adb shell am instrument -w -r -e class 'com.bingemote.CancelGestureTest#releaseInsideCancelsFillsIn' com.bingemote.test/androidx.test.runner.AndroidJUnitRunner | tee refinements-evidence/cancel-tests.txt
adb exec-out cat /sdcard/bm-cancel-inside-fills.png > refinements-evidence/cancel-fills.png
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen main --es lockcontrols true
sleep 3
adb exec-out screencap -p > refinements-evidence/status-icon-native.png
adb shell cmd statusbar expand-notifications
sleep 2
adb exec-out screencap -p > refinements-evidence/notification-shade.png
adb shell cmd statusbar collapse
adb logcat -d -s AndroidRuntime:E > refinements-evidence/crashes.txt
grep -q '^OK (' refinements-evidence/tests.txt
grep -q '^OK (' refinements-evidence/cancel-tests.txt
