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
trap 'rm -f "$runner_log"' EXIT
rc=0
BINGE_ORDINARY_STOCK_QUALIFICATION="$stock" bash "$here/$suite.sh" >"$runner_log" 2>&1 || rc=$?
if [ "$stock" = 1 ] && [ "$rc" = 0 ]; then
    if ! awk -f "$here/qualify-named-stock-dismissals.awk" \
        focused-ui/StreamControlsCardTest.txt focused-ui/HostedShadeWriterLifecycleTest.txt 2>>"$runner_log"; then
        printf '%s\n' 'Named stock-dismissal qualification did not have all four exact pass records'
        rc=1
    fi
fi
printf 'Ordinary Android suite %s: exit %d (raw output withheld)\n' "$suite" "$rc"
exit "$rc"
