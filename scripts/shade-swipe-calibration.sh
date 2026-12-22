#!/usr/bin/env bash
# Extra readout on the existing diagnostic branch only. All old gates stand.
set -euo pipefail
[[ "${GITHUB_REF:-}" == refs/heads/rc/paused-notification-proof-20261221 ]]
[[ "${GITHUB_EVENT_NAME:-}" == workflow_dispatch ]]
[[ $# -eq 3 ]]
pkg="$1" test_pkg="$2" out="$3"
case "$pkg:$test_pkg:$out" in
  com.bingemote:com.bingemote.test:focused-ui|com.zephyr.remote.debug:com.zephyr.remote.debug.test:instrument-results) ;;
  *) echo 'Unexpected calibration target'; exit 1 ;;
esac
read -r run < /proc/sys/kernel/random/uuid
[[ "$run" =~ ^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$ ]]
mkdir -p "$out"
umask 077
# Instrumentation failures can include raw exception text. Keep the transcript
# only in scratch and publish neither the raw output nor its failure excerpts.
report=$(mktemp)
trap 'rm -f -- "$report"' EXIT
proof="$out/shade-swipe-calibration-proof.txt"
rm -f -- "$proof"
adb shell am force-stop "$pkg"
# Tag the actual image used, without retaining device identifiers or raw dumps.
for prop in ro.build.version.sdk ro.build.version.incremental ro.product.cpu.abi ro.hardware; do
  value=$(adb shell getprop "$prop" | tr -d '\r')
  [[ "$value" =~ ^[a-zA-Z0-9_.-]{1,48}$ ]]
  printf 'image %s=%s\n' "$prop" "$value" | tee -a "$proof"
done
passed=1
if ! adb shell am instrument -w -r -e shade_calibration_run "$run" \
  -e class com.bingemote.ShadeSwipeCalibrationTest "$test_pkg/androidx.test.runner.AndroidJUnitRunner" > "$report" 2>&1; then
  passed=0
fi
# Only the typed summaries for this invocation. Never pull raw input or SystemUI state.
if ! adb logcat -d -b main -v brief -s ShadeCalibration:I |
  grep -E '^I/ShadeCalibration[[:space:]]*\([[:space:]]*[0-9]+\): ' |
  grep -F "run=$run " | cut -d: -f2- | sed 's/^ //' |
  grep -E '^run=[0-9a-f-]+ arm=(ordinary|foreground|paused) plan=(p360|p180|none) phase=(stroke|result|gate) [A-Za-z0-9 n/a_.,=/-]+$' | tee -a "$proof"; then
  passed=0
fi
# The ordinary result is an input precondition, not a notification outcome
# guessed by the runner. Require an exact gate record and matching evidence.
gates=$(grep -F "run=$run arm=ordinary " "$proof" | grep -F ' phase=gate ' || true)
count() { grep -Fc "run=$run arm=$1 plan=$2 phase=$3 " "$proof" || true; }
verify_arm() {
  local arm="$1" plan="$2" expected="$3" phase
  for phase in stroke result; do
    if [[ "$(count "$arm" "$plan" "$phase")" != "$expected" ]]; then
      printf 'Calibration evidence missing or duplicated: %s %s %s\n' "$arm" "$plan" "$phase"
      passed=0
    fi
  done
}
status=incomplete
case "$gates" in
  "run=$run arm=ordinary plan=p360 phase=gate verdict=qualified") chosen=p360 ;;
  "run=$run arm=ordinary plan=p180 phase=gate verdict=qualified") chosen=p180 ;;
  "run=$run arm=ordinary plan=none phase=gate verdict=not-qualified") chosen=none ;;
  *) chosen=invalid; passed=0 ;;
esac
case "$chosen" in
  p360) expected_lines=7 ;;
  p180) expected_lines=9 ;;
  none) expected_lines=5 ;;
  *) expected_lines=0 ;;
esac
if [[ "$(grep -Fc "run=$run " "$proof" || true)" != "$expected_lines" ]]; then passed=0; fi
verify_arm ordinary p360 1
if [[ "$chosen" == p360 ]]; then verify_arm ordinary p180 0; else verify_arm ordinary p180 1; fi
for plan in p360 p180; do
  for arm in foreground paused; do
    if [[ "$plan" == "$chosen" ]]; then verify_arm "$arm" "$plan" 1; else verify_arm "$arm" "$plan" 0; fi
  done
done
if [[ "$chosen" == none ]]; then
  status=ordinary-not-qualified
elif [[ "$chosen" == p360 || "$chosen" == p180 ]]; then
  if grep -F "run=$run arm=ordinary plan=$chosen phase=result timingWithinPlan=true rowGoneByWait=true selectedRowVisibleAfter=false exactKeyActiveAfter=false activeSlotCount=0 " "$proof" | grep -Eq ' reasons=2 '; then
    status=ordinary-qualified-comparison-collected
  else
    passed=0
  fi
fi
if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_RESULT: shortMsg|Process crashed|INSTRUMENTATION_STATUS_CODE: -[34]' "$report" ||
  ! tr -d '\r' < "$report" | grep -qx 'OK (1 test)'; then
  passed=0
fi
if (( passed == 0 )); then
  printf '%s\n' 'calibration status=incomplete' | tee -a "$proof"; exit 1
fi
printf 'calibration status=%s (not a product gate pass)\n' "$status" | tee -a "$proof"
