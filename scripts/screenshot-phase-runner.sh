#!/usr/bin/env bash
set -euo pipefail
umask 077
raw=$(mktemp)
phases=$(mktemp)
trap 'rm -f "$raw" "$phases"' EXIT
rc=0
BINGE_SCREENSHOT_PHASES="$phases" bash scripts/screenshots.sh >"$raw" 2>&1 || rc=$?
python3 - "$phases" "$raw" <<'C4MD'
import re, sys
phases = set('FIXTURE REFERENCE_CAPTURES SHADE_LOCKSCREEN MANUAL_SEEK INSTRUMENTED_SEEK CANCEL_MIGRATION MOUSE_CADENCE NOTIFICATION_FEEDBACK AUTOMATIC_SETUP STATUS_AND_PIXELS RENDER_VARIANTS FINAL_FATAL_SCAN COMPLETE'.split())
last = 'NOT_STARTED'
with open(sys.argv[1], encoding='utf-8', errors='replace') as src:
    for line in src:
        key = line.rstrip('\r\n')
        if key in phases: last = key
print('Screenshot phase last=' + last)
checks = {
    'hold did not unlock the seek bar':'SEEK_UNLOCK',
    'drag elapsed preview stayed at seed time':'SEEK_ELAPSED_PREVIEW',
    'drag remaining preview stayed at seed time':'SEEK_REMAINING_PREVIEW',
    'post-release elapsed did not return to the seed poll':'SEEK_ELAPSED_RETURN',
    'post-release remaining did not return to the seed poll':'SEEK_REMAINING_RETURN',
    'release issued no in-range seekTo':'SEEK_COMMAND',
    'continuous hold-then-slide test failed (see seek-slide-instrument.txt)':'SEEK_INSTRUMENT',
    'post-release counters did not pixel-match the seed':'SEEK_PIXEL_RETURN',
    'missing/invalid seek-slide pixel-compare inputs':'SEEK_PIXEL_INPUT',
    'continuous release issued no in-range seekTo':'CONTINUOUS_SEEK_COMMAND',
    'cancel-circle/migration tests failed (see cancel-instrument.txt)':'CANCEL_INSTRUMENT',
    'mouse cadence test failed (see mouse-cadence-instrument.txt)':'MOUSE_INSTRUMENT',
    'could not count haptic/glyph @Test inventory':'FEEDBACK_INVENTORY',
    'automatic-only setup tests failed':'AUTOMATIC_SETUP',
}
seen = set()
with open(sys.argv[2], encoding='utf-8', errors='replace') as src:
    for line in src:
        message = line.rstrip('\r\n').removeprefix('ASSERT FAIL: ')
        if message in checks and line.startswith('ASSERT FAIL: '): seen.add(checks[message])
        if re.fullmatch(r'haptic/glyph feedback tests failed or ran partially \(expected [0-9]+ tests; see haptic-flip-instrument\.txt\)', message): seen.add('FEEDBACK_INSTRUMENT')
        if re.fullmatch(r'counters did not pixel-match the seed \((ring|fills|interrupted)\)', message): seen.add('COUNTER_PIXELS')
        if re.fullmatch(r'PULL DIAG: missing pixel-compare inputs for (ring|fills|interrupted)', line.rstrip('\r\n')): seen.add('COUNTER_PIXEL_INPUT')
        if last == 'FINAL_FATAL_SCAN' and 'FATAL EXCEPTION' in line: seen.add('APP_FATAL_SCAN')
for key in sorted(seen): print('Screenshot check failed=' + key)
C4MD
printf 'Screenshot diagnostic exit=%d (raw withheld)\n' "$rc"
exit "$rc"
