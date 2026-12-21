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
  grep -E '^run=[0-9a-f-]+ arm=(ordinary|foreground|paused) phase=(stroke|result) [A-Za-z0-9 n/a_.,=/-]+$' | tee -a "$proof"; then
  passed=0
fi
for arm in ordinary foreground paused; do
  for phase in stroke result; do
    if [[ "$(grep -Fc "run=$run arm=$arm phase=$phase " "$proof")" != 1 ]]; then
      echo "Calibration evidence missing or duplicated: $arm $phase"; passed=0
    fi
  done
done
if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_RESULT: shortMsg|Process crashed|INSTRUMENTATION_STATUS_CODE: -[34]' "$report" ||
  ! tr -d '\r' < "$report" | grep -qx 'OK (1 test)'; then
  passed=0
fi
if (( passed == 0 )); then
  printf '%s\n' 'calibration status=incomplete' | tee -a "$proof"; exit 1
fi
printf '%s\n' 'calibration status=observations-collected (not a product gate pass)' | tee -a "$proof"
