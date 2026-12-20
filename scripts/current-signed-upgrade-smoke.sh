#!/usr/bin/env bash
# Validation-only signed upgrade of the current published Android version.
# Ends without uploading any signed bytes or modifying release refs.
set -Eeuo pipefail
trap 'rc=$?; printf "Signed upgrade harness failed at line %s (exit %s)\n" "$LINENO" "$rc" >&2' ERR
fail() { printf '%s\n' "$*" >&2; exit 1; }
: "${APP_ID:?}" "${OLD_CODE:?}" "${NEW_CODE:?}" "${NEW_NAME:?}" "${PROOF_DIR:?}"
OLD="$PROOF_DIR/old.apk"; NEW="$PROOF_DIR/candidate.apk"
BT="${ANDROID_HOME:?}/build-tools/35.0.0"
[[ -x "$BT/apksigner" && -x "$BT/aapt" ]] || fail 'Missing Android build-tools 35.0.0 (aapt, apksigner)'
[[ -s "$OLD" && -s "$NEW" ]] || fail 'Old or new APK missing or empty'
pkg_line() { "$BT/aapt" dump badging "$1" | sed -n '/^package: /p'; }
old_info="$(pkg_line "$OLD")"; new_info="$(pkg_line "$NEW")"
printf 'Predecessor %s\nCandidate %s\n' "$old_info" "$new_info"
[[ "$old_info" == *"name='$APP_ID'"* && "$old_info" == *"versionCode='$OLD_CODE'"* ]] || fail 'Installed predecessor metadata does not match the plan'
[[ "$new_info" == *"name='$APP_ID'"* && "$new_info" == *"versionCode='$NEW_CODE'"* && "$new_info" == *"versionName='$NEW_NAME'"* ]] || fail 'Candidate APK metadata does not match the expected release'
old_signer="$("$BT/apksigner" verify --print-certs "$OLD" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
new_signer="$("$BT/apksigner" verify --print-certs "$NEW" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
[[ "$old_signer" == 2d15b89bf5fec3f558570e80a44bd0a93526c507b6e3982abf43865ae65b62f9 ]] || fail 'Published predecessor certificate differs from the verified release certificate'
[[ "$new_signer" == "$old_signer" ]] || fail 'Candidate certificate differs from the published predecessor'
printf 'signer_sha256=%s\n' "$new_signer"
sha256sum "$NEW"
case "${1:-}" in
  verify-only) exit 0 ;;
  '') ;;
  *) fail 'Usage: current-signed-upgrade-smoke.sh [verify-only]' ;;
esac
install_epoch() {
  adb shell dumpsys package "$APP_ID" | awk '/^[[:space:]]*firstInstallTime=/ && !seen++ {sub(/^[^=]*=/, ""); sub(/\r$/, ""); print}'
}
require_resumed() {
  local attempt
  for attempt in $(seq 30); do
    if adb shell dumpsys activity activities | grep -Ei 'topResumedActivity|mResumedActivity' | grep -F "$APP_ID/" >/tmp/v30-resumed; then
      cat /tmp/v30-resumed
      return 0
    fi
    sleep 0.5
  done
  printf 'No resumed activity for %s\n' "$APP_ID" >&2
  return 1
}
launch() {
  local component result
  component="$(adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "$APP_ID" | tr -d '\r' | tail -1)"
  [[ "$component" == "$APP_ID/"* ]] || fail "No launcher activity for $APP_ID"
  result="$(adb shell am start -W -n "$component" | tr -d '\r')"
  printf '%s\n' "$result"
  grep -q '^Status: ok' <<< "$result"
  require_resumed
}
adb shell wm dismiss-keyguard
adb install "$OLD"
launch
before="$(install_epoch)"; test -n "$before"
adb shell am force-stop "$APP_ID"
adb install -r "$NEW" # No uninstall, clear, or downgrade flag.
[[ "$(install_epoch)" == "$before" ]] || fail "Package first-install timestamp changed after update"
adb shell dumpsys package "$APP_ID" | grep -F "versionCode=$NEW_CODE "
launch
printf 'CURRENT_SIGNED_UPGRADE_PASS app=%s prior_code=%s candidate=%s\n' "$APP_ID" "$OLD_CODE" "$NEW_NAME"
