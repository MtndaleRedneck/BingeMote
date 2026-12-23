#!/usr/bin/env bash
# On the isolated qualification ref, keep exact suite outcomes, never raw output.
set -euo pipefail
case "${1:-}" in
    focused-ui|screenshots) suite=$1 ;;
    *) exit 2 ;;
esac
here=$(dirname "$0")
[ "${BINGE_DIAGNOSTIC_ONLY:-false}" = true ] || exec bash "$here/$suite.sh"
umask 077
runner_log=$(mktemp)
trap 'rm -f "$runner_log"' EXIT
rc=0
BINGE_ORDINARY_STOCK_QUALIFICATION=1 bash "$here/$suite.sh" >"$runner_log" 2>&1 || rc=$?
printf 'Ordinary Android suite %s: exit %d (raw output withheld)\n' "$suite" "$rc"
exit "$rc"
