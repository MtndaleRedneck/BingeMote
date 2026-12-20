#!/usr/bin/env bash
# Validation-only signed upgrade of the current published Android version.
# Ends without uploading any signed bytes or modifying release refs.
set -euo pipefail
: "${APP_ID:?}" "${OLD_CODE:?}" "${NEW_CODE:?}" "${NEW_NAME:?}" "${PROOF_DIR:?}"
OLD="$PROOF_DIR/old.apk"; NEW="$PROOF_DIR/candidate.apk"
BT="$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)"
[ -x "$BT/apksigner" ] && [ -x "$BT/aapt" ]
pkg_line() { "$BT/aapt" dump badging "$1" | sed -n '/^package: /p'; }
old_info="$(pkg_line "$OLD")"; new_info="$(pkg_line "$NEW")"
[[ "$old_info" == *"name='$APP_ID'"* && "$old_info" == *"versionCode='$OLD_CODE'"* ]]
[[ "$new_info" == *"name='$APP_ID'"* && "$new_info" == *"versionCode='$NEW_CODE'"* && "$new_info" == *"versionName='$NEW_NAME'"* ]]
old_signer="$("$BT/apksigner" verify --print-certs "$OLD" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
new_signer="$("$BT/apksigner" verify --print-certs "$NEW" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
[[ "$old_signer" =~ ^[a-f0-9]{64}$ && "$new_signer" == "$old_signer" ]]
printf 'signer_sha256=%s\n' "$new_signer"
sha256sum "$NEW"
install_epoch() { adb shell dumpsys package "$APP_ID" | sed -nE 's/^[[:space:]]*firstInstallTime=(.+)/\1/p' | head -1 | tr -d '\r'; }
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
  [[ "$component" == "$APP_ID/"* ]]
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
[[ "$(install_epoch)" == "$before" ]]
adb shell dumpsys package "$APP_ID" | grep -F "versionCode=$NEW_CODE " | head -1
launch
printf 'CURRENT_SIGNED_UPGRADE_PASS app=%s prior_code=%s candidate=%s\n' "$APP_ID" "$OLD_CODE" "$NEW_NAME"
