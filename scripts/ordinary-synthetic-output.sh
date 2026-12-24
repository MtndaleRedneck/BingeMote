#!/usr/bin/env bash
# Public Actions gets only the fixed suite outcome. Raw files stay on the runner.
set -euo pipefail
case "${1:-}" in
    focused-ui|screenshots) suite=$1 ;;
    *) exit 2 ;;
esac
here=$(dirname "$0")
stock=0
case "$suite:${2:-}" in
    focused-ui:stock-qualification) stock=1 ;;
    focused-ui:|screenshots:) ;;
    *) exit 2 ;;
esac
umask 077
runner_log=$(mktemp)
runner_verdicts=$(mktemp)
trap 'rm -f "$runner_log" "$runner_verdicts"' EXIT
rc=0
if [ "$suite" = screenshots ]; then
    # Keep raw data runner-local. Preserve only fixed categorized evidence before cleanup;
    # the source suite's exit, checks, command order and fixtures remain unchanged.
    BINGE_SCREENSHOT_DIAGNOSTIC_ENV=1 BASH_ENV="$here/screenshot-observer-env.sh" bash "$here/$suite.sh" >"$runner_log" 2>&1 || rc=$?
    if ! python3 "$here/project-screenshot-verdicts.py" "$runner_log" "$here/screenshots.sh" "$rc" 2>>"$runner_log"; then
        printf '%s\n' 'Screenshot evidence classification unavailable (raw output withheld)'
    fi
else
    BINGE_FOCUSED_VERDICTS="$runner_verdicts" BINGE_ORDINARY_STOCK_QUALIFICATION="$stock" bash "$here/$suite.sh" >"$runner_log" 2>&1 || rc=$?
fi
if [ "$stock" = 1 ] && [ "$rc" = 0 ]; then
    if ! awk -f "$here/qualify-named-stock-dismissals.awk" \
        focused-ui/StreamControlsCardTest.txt 2>>"$runner_log"; then
        printf '%s\n' 'Named stock-dismissal qualification did not have all three exact legacy pass records'
        rc=1
    fi
fi
if [ "$suite" = focused-ui ]; then
    # Always publish the fixed diagnostics, but never let projection change a gate exit.
    if ! python3 "$here/project-focused-verdicts.py" "$runner_verdicts" focused-ui 2>>"$runner_log"; then
        printf '%s\n' 'Focused diagnostics unavailable (raw output withheld)'
    fi
    tap_report=focused-ui/com.bingemote.NotificationTapMatrixTest.txt
    if [ -s "$tap_report" ]; then
        if ! python3 "$here/project-tap-matrix-diagnostic.py" "$tap_report" --check-startup-capture 2>>"$runner_log"; then
            printf '%s\n' 'Tap named projection incomplete (raw output withheld)'
        fi
    fi
fi
printf 'Ordinary Android suite %s: exit %d (raw output withheld)\n' "$suite" "$rc"
exit "$rc"
