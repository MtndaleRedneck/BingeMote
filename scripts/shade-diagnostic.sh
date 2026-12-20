#!/usr/bin/env bash
# One diagnostic-only run. This script does not replace any release gate.
set -euo pipefail
pkg=${1:?app package}; stream=${2:?test package prefix}; logs=${3:?result directory}; listener=${4:-}
mkdir -p "$logs"
adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
adb shell settings put global hide_error_dialogs 1
adb shell settings put system font_scale 1.0
adb shell wm size 1080x2310
adb shell wm density 480
flags=(); if [[ -n "$listener" ]]; then flags=(-e listener "$listener"); fi
failed=0
for case_spec in 'com.bingemote.ImmediateFlipTest:14' 'com.bingemote.NotificationTapMatrixTest:19' "$stream.StreamControlsCardTest:$([[ $pkg == com.bingemote ]] && echo 14 || echo 19)"; do
  class=${case_spec%:*}; want=${case_spec##*:}; report="$logs/${class##*.}.txt"
  adb shell am force-stop "$pkg"
  adb shell input keyevent KEYCODE_HOME
  adb shell "rm -f /sdcard/Android/data/$pkg/files/bm-dump-pre-*.png /sdcard/Android/data/$pkg/files/bm-dump-pre-*.uix /sdcard/Android/data/$pkg/files/bm-dump-pre-*.trace"
  echo "SHADE_DIAG_CLASS $class expected=$want"
  if ! adb shell am instrument -w -r -e class "$class" "${flags[@]}" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$report"; then failed=1; fi
  for candidate in $(adb shell "ls /sdcard/Android/data/$pkg/files/bm-dump-pre-*" 2>&1 | tr -d '\r' | grep -E "^/sdcard/Android/data/$pkg/files/bm-dump-pre-[a-z-]+\.(png|uix|trace)$" || true); do
    out="$logs/${candidate##*/}"
    if adb pull "$candidate" "$out.tmp" && [[ -s $out.tmp ]]; then mv "$out.tmp" "$out"; fi
  done
  if [[ $class == com.bingemote.NotificationTapMatrixTest ]]; then
    # The replacement control always writes a file, including on failure.
    # Fail closed instead of another red run whose trace cannot be retrieved.
    if ! grep -Eq '^events=[1-9][0-9]*$' "$logs/bm-dump-pre-optimistic-replacement.trace"; then
      echo "SHADE_DIAG trace artifact was not written or was not readable"
      failed=1
    fi
  fi
  if ! tr -d '\r' < "$report" | grep -Fqx "OK ($want tests)" || grep -Eq 'INSTRUMENTATION_FAILED|Process crashed|INSTRUMENTATION_STATUS_CODE: -[34]' "$report"; then failed=1; fi
done
exit "$failed"
