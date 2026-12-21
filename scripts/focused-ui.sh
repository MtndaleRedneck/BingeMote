set -euo pipefail
rm -f -- focused-ui/paused-shade-proof.txt || exit 1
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
adb shell am instrument -w -r -e class com.bingemote.AutomaticOnlySetupTest,com.bingemote.AutoSetupCheckTest,com.bingemote.HelperMoveFixtureTest,com.bingemote.ImmediateFlipTest,com.bingemote.DisconnectedPlaybackTest,com.bingemote.HapticTickTest,com.bingemote.DisconnectedHomeUiTest,com.bingemote.SettingsScrollNavTest,com.bingemote.HeaderGeometryTest com.bingemote.test/androidx.test.runner.AndroidJUnitRunner | tee focused-ui/tests.txt || echo "INSTRUMENT DIAG: adb/instrument pipeline failed (rc=$?) - partial output above; the grep assert below records the failure"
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
# EXPECTED_TESTS is pinned from SOURCE ENUMERATION of the 8 classes named in the
# -e class list above (never derived from a run's own summary, which could hide
# omitted tests): AutomaticOnlySetupTest 5 + AutoSetupCheckTest + HelperMoveFixtureTest 20 +
# DisconnectedPlaybackTest 3 + DisconnectedHomeUiTest 3 + SettingsScrollNavTest 1 +
# ImmediateFlipTest 14 + HapticTickTest 4 (last two live in NotificationFeedbackTest.kt) +
# HeaderGeometryTest 4 = 54 @Test methods, no parameterized runners. Update this count
# only with a matching source enumeration in the same commit.
EXPECTED_TESTS=54
# Known-flake retry (scripts/flake-retry.sh): a run whose ONLY failures are allowlisted flakes that each pass
# when re-run alone is accepted, loudly. The run must still have executed all $EXPECTED_TESTS tests, the only
# failure markers allowed are the plain test-failure ones, and the original output stays as evidence.
FLAKE_RETRIED=0
if grep -Eq 'INSTRUMENTATION_FAILED|INSTRUMENTATION_RESULT: shortMsg|Process crashed' focused-ui/tests.txt; then
  echo "FOCUSED-UI GATE FAIL: crash or instrumentation failure marker in output"; exit 1
fi
if grep -Eq 'FAILURES!!!' focused-ui/tests.txt; then
  # Initial evidence is already stored above. Clear only the shared disconnect
  # filenames so any second copies can be attributed to the isolated retry.
  retry_evidence_clean=0
  if adb shell "rm -f /sdcard/Android/data/com.bingemote/files/bm-dump*connectedThenDropReadsZeroThenReconnects.* /sdcard/Android/data/com.bingemote/files/bm-obs* /sdcard/Android/data/com.bingemote/files/bm-stublog-connectedDrop.txt /sdcard/Android/data/com.bingemote/files/bm-logcat-connectedDrop.txt"; then
    retry_evidence_clean=1
  else
    echo "CLEAR RETRY DIAG: initial disconnect files could not be cleared"
  fi
  if bash "$(dirname "$0")/flake-retry.sh" focused-ui/tests.txt focused-ui/flake-retry.txt "$EXPECTED_TESTS"; then
    FLAKE_RETRIED=1; echo "FOCUSED-UI NOTE: known flake(s) passed on retry; see focused-ui/flake-retry.txt"
  else
    if [ "$retry_evidence_clean" -eq 1 ] && grep -Fq 'FLAKE RETRY: re-running com.bingemote.DisconnectedHomeUiTest#connectedThenDropReadsZeroThenReconnects once' focused-ui/flake-retry.txt; then
      pull_failure_dumps focused-ui/retry
    fi
    echo "FOCUSED-UI GATE FAIL: failure marker in instrumentation output"; exit 1
  fi
fi
if [ "$FLAKE_RETRIED" -eq 0 ] && ! tr -d "\r" < focused-ui/tests.txt | grep -qx "OK ($EXPECTED_TESTS tests)"; then
  echo "FOCUSED-UI GATE FAIL: missing summary or test count != $EXPECTED_TESTS"; grep -E '^OK \(|Tests run' focused-ui/tests.txt || true; exit 1
fi
# numtests (on every status block of the raw -r stream) must be present and equal the expected
# count on EVERY block, so a silently shrunk or partial run cannot pass.
# awk counts (always exit 0): a grep -v that selects nothing exits 1 and would kill the script
# under set -e/pipefail on a HEALTHY run.
read -r nt_all nt_bad < <(tr -d "\r" < focused-ui/tests.txt | awk -v want="$EXPECTED_TESTS" '/^INSTRUMENTATION_STATUS: numtests=/{a++; if ($0 != "INSTRUMENTATION_STATUS: numtests=" want) b++} END{print a+0, b+0}')
if [ "$nt_all" -lt 1 ] || [ "$nt_bad" -ne 0 ]; then
  echo "FOCUSED-UI GATE FAIL: numtests missing ($nt_all) or != $EXPECTED_TESTS on $nt_bad block(s)"; exit 1
fi
echo "FOCUSED-UI GATE PASS: OK ($EXPECTED_TESTS tests)$([ "$FLAKE_RETRIED" -eq 1 ] && echo " after flake retry")"

# Release regression coverage for the actual shade, owned/mixer actions, stream
# fallback and retired Stop. Run separately: these have no flake allowance.
diagnostic_failed=0
for entry in com.bingemote.NotificationTapMatrixTest:23 com.bingemote.OwnershipNotificationTest:2 com.bingemote.stream.StreamControlsCardTest:15 com.bingemote.stream.StreamServiceLifecycleTest:1 com.bingemote.stream.HostedShadeWriterLifecycleTest:14; do
  class=${entry%:*}
  want=${entry##*:}
  report="focused-ui/${class##*.}.txt"
  adb shell am force-stop com.bingemote
  class_run_ok=1
  proof_run=""
  proof_args=()
  if [ "$class" = com.bingemote.stream.StreamControlsCardTest ] && read -r proof_run < /proc/sys/kernel/random/uuid && [[ "$proof_run" =~ ^[0-9a-f-]{36}$ ]]; then
    proof_args=(-e paused_shade_proof_run "$proof_run")
  fi
  if ! adb shell am instrument -w -r "${proof_args[@]}" -e class "$class" com.bingemote.test/androidx.test.runner.AndroidJUnitRunner | tee "$report"; then
    class_run_ok=0
  fi
  if [ "${#proof_args[@]}" -ne 0 ]; then
    adb logcat -d -b main -v brief -s PausedShadeProof:I | grep -E '^I/PausedShadeProof[[:space:]]*\(' | grep -F "run=$proof_run " | tail -6 | tee focused-ui/paused-shade-proof.txt || true
  fi
  if [ "$class_run_ok" -eq 0 ]; then
    pull_failure_dumps focused-ui
    diagnostic_failed=1
    continue
  fi
  if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_RESULT: shortMsg|Process crashed|INSTRUMENTATION_STATUS_CODE: -[34]' "$report" ||
     ! tr -d '\r' < "$report" | grep -qx "OK ($want test$([ "$want" -eq 1 ] || echo s))"; then
    pull_failure_dumps focused-ui
    echo "NOTIFICATION-RUNTIME GATE FAIL: $class did not pass all $want tests"
    diagnostic_failed=1
  fi
done
# Diagnostic ref and manual dispatch must both match. Other event paths
# keep the prior suite semantics and are not considered calibration failures.
if [[ "${GITHUB_REF:-}" == refs/heads/rc/paused-notification-proof-20261221 && "${GITHUB_EVENT_NAME:-}" == workflow_dispatch ]]; then
  if ! bash scripts/shade-swipe-calibration.sh com.bingemote com.bingemote.test focused-ui; then
    diagnostic_failed=1
  fi
fi
exit "$diagnostic_failed"
