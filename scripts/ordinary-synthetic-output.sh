#!/usr/bin/env bash
# Keep ordinary runner exit codes while allowing only the exact, fixed witness out.
set -euo pipefail
case "$1" in
    focused-ui|screenshots) suite=$1 ;;
    *) exit 2 ;;
esac
here=$(dirname "$0")
[ "${BINGE_DIAGNOSTIC_ONLY:-false}" = true ] || exec bash "$here/$suite.sh"
umask 077
runner_log=$(mktemp)
trap 'rm -f "$runner_log"' EXIT
rc=0
BINGE_ORDINARY_SHADE_WITNESS=1 bash "$here/$suite.sh" >"$runner_log" 2>&1 || rc=$?
if [ "$suite" = focused-ui ]; then
    verdict='(true|false|unknown)'
    native_row='(VISIBLE_ENTRY_DISMISSIBLE|VISIBLE_ENTRY_NOT_DISMISSIBLE|HIDDEN_OR_REMOVED|NOT_LISTED_IN_COMPLETE_STACK|UNKNOWN)'
    seen='(SEEN|UNKNOWN)'
    fields="reason2=$seen; exact_receipt_at_failure=$verdict; same_lease=$verdict; dismiss_action_at_failure=$verdict; native_stack_row=$native_row; sysui_local_dismiss=$seen; sysui_removed_reason2=$seen; sysui_posted_after_removal=$seen"
    report='focused-ui/StreamControlsCardTest.txt'
    row=''
    if [ -f "$report" ]; then
        row=$(LC_ALL=C tr -d '\r' < "$report" | LC_ALL=C sed -nE "s/^(INSTRUMENTATION_STATUS: stack=)?java\.lang\.AssertionError: leased controls disappear from the actual shade \| ($fields)$/\2/p" | LC_ALL=C sort -u)
    fi
    if [[ "$row" =~ ^$fields$ ]]; then
        printf 'OrdinaryShadeWitness EXACT_LEASE %s\n' "$row"
    else
        printf '%s\n' 'OrdinaryShadeWitness EXACT_LEASE unavailable'
    fi
fi
printf 'Ordinary Android suite %s: exit %d (raw output withheld)\n' "$suite" "$rc"
exit "$rc"
