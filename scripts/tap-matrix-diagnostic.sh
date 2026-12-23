#!/usr/bin/env bash
set -euo pipefail
umask 077
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
class=com.bingemote.NotificationTapMatrixTest
report="$scratch/$class.txt"
verdicts="$scratch/scoped-phases.txt"
finished() { printf 'Tap diagnostic last=%s exit=%d (raw withheld)\n' "$1" "$2"; }
rc=0
BINGE_ORDINARY_STOCK_QUALIFICATION=1 BINGE_TAP_PREDECESSOR_ONLY=1 BINGE_TAP_PRIVATE_DIR="$scratch" \
  BINGE_FOCUSED_VERDICTS="$verdicts" bash scripts/focused-ui.sh >"$scratch/raw.log" 2>&1 || rc=$?
if [ -f "$verdicts" ]; then
  python3 scripts/project-focused-verdicts.py "$verdicts" focused-ui 2>>"$scratch/raw.log" || :
fi
if [ ! -s "$report" ]; then
  finished NOT_REACHED 1
  exit 1
fi
verdict=$(awk -v want=23 -v expected_class="$class" -f scripts/classify-raw-instrumentation.awk "$report")
project_rc=0
python3 scripts/project-tap-matrix-diagnostic.py "$report" 2>>"$scratch/raw.log" || project_rc=$?
printf 'Tap classifier %s\n' "$verdict"
if [ "$rc" = 0 ] && [ "$project_rc" = 0 ] && [ "$verdict" = pass ]; then
  finished COMPLETE 0
else
  finished PROJECT 1
  exit 1
fi
