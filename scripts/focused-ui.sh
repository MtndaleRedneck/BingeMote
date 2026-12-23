set -euo pipefail
mkdir -p focused-ui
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
adb exec-out screencap -p > focused-ui/reconnect.png
adb exec-out cat /sdcard/focused-ui.xml > focused-ui/reconnect.xml
# These are the exact nine scheduled selectors; the same pin drives raw validation.
FOCUSED_CLASS_COUNTS='com.bingemote.AutomaticOnlySetupTest:5,com.bingemote.AutoSetupCheckTest:19,com.bingemote.HelperMoveFixtureTest:1,com.bingemote.ImmediateFlipTest:14,com.bingemote.DisconnectedPlaybackTest:3,com.bingemote.HapticTickTest:4,com.bingemote.DisconnectedHomeUiTest:3,com.bingemote.SettingsScrollNavTest:1,com.bingemote.HeaderGeometryTest:4'
FOCUSED_CLASSES=$(printf '%s' "$FOCUSED_CLASS_COUNTS" | sed -E 's/:[0-9]+//g')
FOCUSED_PIPE_RC=0
adb shell am instrument -w -r -e class "$FOCUSED_CLASSES" com.bingemote.test/androidx.test.runner.AndroidJUnitRunner | tee focused-ui/tests.txt || { FOCUSED_PIPE_RC=$?; echo "INSTRUMENT DIAG: adb/instrument pipeline failed (rc=$FOCUSED_PIPE_RC) - partial output above"; }
# Verified pull from the app's files dir (where FailureDumpRule and the setup tests
# write, via getExternalFilesDir): temp name, per-type signature check, keep-or-log.
# A failed or error-text pull is deleted and logged, never kept as a fake capture.
pull_device_file() { # $1=device file name under the app files dir, $2=local dir
  local name="$1" dir="$2" sz sig
  if ! adb exec-out cat "/sdcard/Android/data/com.bingemote/files/$name" > "$dir/$name.tmp" 2>/dev/null; then
    rm -f "$dir/$name.tmp"; echo "PULL DIAG: $name transport failed - not kept"; return 0
  fi
  sz=$(stat -c%s "$dir/$name.tmp" 2>/dev/null || echo 0)
  sig=$(file -b "$dir/$name.tmp" 2>/dev/null | cut -c1-60)
  # adb exec-out of a missing/unreadable device file yields a SMALL text stub whose
  # body is the error line; a real .uix/.txt dump (window hierarchy, logcat) is KBs
  # and can legitimately MENTION these phrases, so reject only the small-stub shape.
  is_adb_error_stub() { [ "$1" -lt 200 ] && grep -qm1 'No such file\|Permission denied' "$2"; }
  case "$name" in
    *.png) echo "$sig" | grep -q 'PNG image' || { rm -f "$dir/$name.tmp"; echo "PULL DIAG: $name not a PNG ($sz bytes, $sig) - not kept"; return 0; };;
    *.uix|*.xml) echo "$sig" | grep -Eq 'XML|text' && ! is_adb_error_stub "$sz" "$dir/$name.tmp" || { rm -f "$dir/$name.tmp"; echo "PULL DIAG: $name not XML ($sz bytes, $sig) - not kept"; return 0; };;
    *) [ "$sz" -gt 0 ] && ! is_adb_error_stub "$sz" "$dir/$name.tmp" || { rm -f "$dir/$name.tmp"; echo "PULL DIAG: $name empty/error-stub ($sz bytes) - not kept"; return 0; };;
  esac
  mv "$dir/$name.tmp" "$dir/$name"
  echo "PULLED: $name ($sz bytes, $sig)"
}

# Named test captures via the same verified pull: a missing/failed/error pull is
# logged and NOT kept (never an empty stub), and never aborts the run before the
# failure-evidence pull below; the instrument grep assert keeps the exit semantics.
for capture in setup-before-selection setup-selected-pc setup-selected-address setup-cancel-settings updates-success updates-expired disconnected-zero disconnected-reconnected vlcclosed-zero vlcrefused-zero settings-nav-kept settings-nav-top; do
  pull_device_file "bm-$capture.png" focused-ui
done
# FailureDumpRule evidence (screenshot + window hierarchy + logcat, plus the paired
# 4s-later recurrence capture) is written on ANY instrumented failure, and the setup
# tests write their own *-fail captures on reveal failures - none of it was ever
# pulled: runs 45547260244 and 45549797139 failed with zero failure pixels (the old
# lines also read /sdcard root while the writers use the files dir). Placement: after
# all instrument asserts, before the script's existing exit checks, so a failure is
# collected first and still propagates through the unchanged grep asserts.
pull_failure_dumps() {
  local dir="$1" dump_listing ls_rc dumps dump
  mkdir -p "$dir"
  if dump_listing=$(adb shell "ls /sdcard/Android/data/com.bingemote/files/ 2>/dev/null"); then :; else
    ls_rc=$?; echo "PULL DIAG: evidence dir listing failed (rc=$ls_rc) - cannot confirm which failure evidence exists this run"; dump_listing=""
  fi
  dumps=$(printf '%s\n' "$dump_listing" | tr -d '\r' | grep -E '^bm-(dump|obs|stublog|logcat|andialog|dismissed-dialogs|setup-selected-pc-fail|setup-pin-fail|setup-viewport|setup-confirmed-address-fail)' || true)
  if [ -z "$dumps" ]; then echo "PULL DIAG: no FailureDumpRule/test-failure evidence files listed (none written, or listing failed above)"; fi
  for dump in $dumps; do
    if [ "$dir" = focused-ui/retry ]; then
      case "$dump" in
        bm-dump*connectedThenDropReadsZeroThenReconnects.*|bm-obs*|bm-stublog-connectedDrop.txt|bm-logcat-connectedDrop.txt) ;;
        *) continue ;;
      esac
    fi
    pull_device_file "$dump" "$dir"
  done
}
pull_failure_dumps focused-ui

adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen main --es lockcontrols true
sleep 8
adb shell uiautomator dump /sdcard/status-icon.xml
sleep 2
adb exec-out screencap -p > focused-ui/status-icon-native.png
adb shell cmd statusbar expand-notifications
sleep 3
adb exec-out screencap -p > focused-ui/status-icon-shade.png
adb shell cmd statusbar collapse
# Strict summary: exactly the expected count, and no failure markers anywhere.
# EXPECTED_TESTS is pinned from SOURCE ENUMERATION of the 9 classes named in the
# -e class list above (never derived from a run's own summary, which could hide
# omitted tests): AutomaticOnlySetupTest 5 + AutoSetupCheckTest 19 + HelperMoveFixtureTest 1 +
# DisconnectedPlaybackTest 3 + DisconnectedHomeUiTest 3 + SettingsScrollNavTest 1 +
# ImmediateFlipTest 14 + HapticTickTest 4 (last two live in NotificationFeedbackTest.kt) +
# HeaderGeometryTest 4 = 54 @Test methods, no parameterized runners. Update this count
# only with a matching source enumeration in the same commit.
EXPECTED_TESTS=54
# Known-flake retry (scripts/flake-retry.sh): a run whose ONLY failures are allowlisted flakes that each pass
# when re-run alone is accepted, loudly. The run must still have executed all $EXPECTED_TESTS tests, the only
# failure markers allowed are the plain test-failure ones, and the original output stays as evidence.
FLAKE_RETRIED=0
FOCUSED_GATE_FAILED=0
NOTIFICATION_GATE_FAILED=0

# Neither a counted summary nor a zero adb exit proves normal runner completion.
classify_raw() { awk -v want="$2" -v expected_class="${3:-}" -v expected_scope="${4:-}" -f "$(dirname "$0")/classify-raw-instrumentation.awk" "$1"; }
if [ "$FOCUSED_PIPE_RC" -ne 0 ]; then
  echo "FOCUSED-UI GATE FAIL: runner pipeline failed (rc=$FOCUSED_PIPE_RC)"; exit 1
fi
focused_result=$(classify_raw focused-ui/tests.txt "$EXPECTED_TESTS" "" "$FOCUSED_CLASS_COUNTS")
case "$focused_result" in
  pass|assertion-red) ;;
  *) echo "FOCUSED-UI GATE FAIL: runner output is incomplete, inconsistent, or not an assertion failure"; exit 1 ;;
esac
if [ "$focused_result" = assertion-red ]; then
  # Initial evidence is already stored above. Clear only the shared disconnect
  # filenames so any second copies can be attributed to the isolated retry.
  retry_evidence_clean=0
  if adb shell "rm -f /sdcard/Android/data/com.bingemote/files/bm-dump*connectedThenDropReadsZeroThenReconnects.* /sdcard/Android/data/com.bingemote/files/bm-obs* /sdcard/Android/data/com.bingemote/files/bm-stublog-connectedDrop.txt /sdcard/Android/data/com.bingemote/files/bm-logcat-connectedDrop.txt"; then
    retry_evidence_clean=1
  else
    echo "CLEAR RETRY DIAG: initial disconnect files could not be cleared"
  fi
  if FOCUSED_RAW_RETRY=1 bash "$(dirname "$0")/flake-retry.sh" focused-ui/tests.txt focused-ui/flake-retry.txt "$EXPECTED_TESTS"; then
    FLAKE_RETRIED=1; echo "FOCUSED-UI NOTE: known flake(s) passed on retry; see focused-ui/flake-retry.txt"
  else
    retry_rc=$?
    if [ "$retry_evidence_clean" -eq 1 ] && grep -Fq 'FLAKE RETRY: re-running com.bingemote.DisconnectedHomeUiTest#connectedThenDropReadsZeroThenReconnects once' focused-ui/flake-retry.txt; then
      pull_failure_dumps focused-ui/retry
    fi
    if [ "$retry_rc" -ne 42 ]; then
      echo "FOCUSED-UI GATE FAIL: retry incomplete or transport failed (rc=$retry_rc)"; exit 1
    fi
    echo "FOCUSED-UI GATE FAIL: complete assertion failure, not cleared by the existing retry allowance"
    FOCUSED_GATE_FAILED=1
  fi
fi
if [ "$FOCUSED_GATE_FAILED" -eq 0 ]; then
  pass_note=""; if [ "$FLAKE_RETRIED" -eq 1 ]; then pass_note=" after flake retry"; fi
  echo "FOCUSED-UI GATE PASS: OK ($EXPECTED_TESTS tests)$pass_note"
fi

# Release regression coverage for the actual shade, owned/mixer actions, stream
# fallback and retired Stop. Run separately: these have no flake allowance.
for entry in com.bingemote.NotificationTapMatrixTest:23 com.bingemote.OwnershipNotificationTest:2 com.bingemote.stream.StreamControlsCardTest:15 com.bingemote.stream.StreamServiceLifecycleTest:1 com.bingemote.stream.HostedShadeWriterLifecycleTest:14; do
  class=${entry%:*}
  want=${entry##*:}
  report="focused-ui/${class##*.}.txt"
  adb shell am force-stop com.bingemote
  if adb shell am instrument -w -r -e class "$class" com.bingemote.test/androidx.test.runner.AndroidJUnitRunner | tee "$report"; then
    :
  else
    suite_rc=$?
    pull_failure_dumps focused-ui
    echo "NOTIFICATION-RUNTIME GATE FAIL: $class runner pipeline failed (rc=$suite_rc)"
    exit 1
  fi
  suite_result=$(classify_raw "$report" "$want" "$class")
  case "$suite_result" in
    pass) ;;
    assertion-red)
      # The three existing witnesses mark the false wait before teardown. Take
      # one bounded snapshot after this class; publish only fixed categories.
      # This diagnostic never changes the already-classified assertion result.
      if [ "$class" = 'com.bingemote.stream.StreamControlsCardTest' ]; then
        native_category='(UNKNOWN|NO_MATCH_RECORDED|USER_CANCEL_RECORDED|APP_CANCEL_RECORDED|OTHER_CANCEL_RECORDED|MIXED_CANCEL_RECORDED)'
        native_prefix='OrdinaryNativeWindow subject='
        native_label=';case_start_to_witness='
        native_shape="^${native_prefix}UNANSWERED_DETACH${native_label}${native_category}"$'\n'"${native_prefix}PAUSED_STOP_ONLY${native_label}${native_category}"$'\n'"${native_prefix}EXACT_LEASE${native_label}${native_category}"
        native_elig=';row_clearable=(TRUE|FALSE|UNKNOWN);row_flags=(NONE|ONGOING|NO_CLEAR|ONGOING_NO_CLEAR|UNKNOWN);swipe_record=(DISPATCHED|NONE|UNKNOWN)'
        native_shape="${native_shape}"$'\n'"${native_prefix}UNANSWERED_DETACH${native_elig}"$'\n'"${native_prefix}PAUSED_STOP_ONLY${native_elig}"$'\n'"${native_prefix}EXACT_LEASE${native_elig}"
        native_dir=.
        if [[ "${BASH_SOURCE[0]}" == */* ]]; then native_dir=${BASH_SOURCE[0]%/*}; fi
        if native_window=$(
          {
            # Keep the helper's wait status independent of its bytes. Neither a
            # perfect frame from a failed helper nor a reader failure can pass.
            set -o pipefail
            timeout --signal=TERM --kill-after=1s 8s \
              python3 "$native_dir/ordinary-native-window.py" 2> >(
                native_error=
                if LC_ALL=C IFS= read -r -t 9.5 -d '' -n 1 native_error; then
                  printf '%s\n' 'OrdinaryNativeWindow transport=STDERR'
                elif [[ $? -ne 1 || -n "$native_error" ]]; then
                  # A read timeout also means we cannot prove empty stderr.
                  printf '%s\n' 'OrdinaryNativeWindow transport=STDERR'
                fi
              ) | (
                native_buffer=
                # Only prompt EOF (status 1) is valid. NUL, cap or timeout
                # reject even if an exited helper left an inherited writer.
                if LC_ALL=C IFS= read -r -t 9.5 -d '' -n 1025 native_buffer; then
                  exit 1
                elif [[ $? -ne 1 ]]; then
                  exit 1
                fi
                # The helper always writes a final LF; validate the actual
                # packet before command substitution can strip trailing LFs.
                [[ "$native_buffer" =~ $native_shape$'\n'$ ]] || exit 1
                printf '%s' "${native_buffer%$'\n'}"
              )
          } 2>&1
        ) && [[ "$native_window" =~ $native_shape$ ]]; then
          printf '%s\n' "$native_window"
        else
          echo 'OrdinaryNativeWindow snapshot=UNAVAILABLE'
        fi
      fi
      pull_failure_dumps focused-ui
      echo "NOTIFICATION-RUNTIME GATE FAIL: $class completed with assertion failure(s)"
      NOTIFICATION_GATE_FAILED=1 ;;
    *)
      pull_failure_dumps focused-ui
      echo "NOTIFICATION-RUNTIME GATE FAIL: $class output is incomplete, inconsistent, or not an assertion failure"
      exit 1 ;;
  esac
done

if [ "$FOCUSED_GATE_FAILED" -ne 0 ] || [ "$NOTIFICATION_GATE_FAILED" -ne 0 ]; then
  echo "ANDROID RUNTIME GATE FAIL: completed remaining independent suites without overriding failed tests"
  exit 1
fi
