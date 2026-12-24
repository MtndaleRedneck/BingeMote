# Noninteractive Bash startup observer for this invocation only, not child shells.
[[ ${BINGE_SCREENSHOT_DIAGNOSTIC_ENV:-0} == 1 ]] || return 0
unset BINGE_SCREENSHOT_DIAGNOSTIC_ENV BASH_ENV
# Never emit BASH_COMMAND, shell arguments, paths, app values or trace text.
trap 'printf "SCREENSHOT_ERR_OBSERVED %s %s\n" "$LINENO" "$?" >&2 || :' ERR
