#!/usr/bin/env bash
# Read-only publish-readiness evaluation for BingeMote, mirroring the publish-readiness
# job in Zephyr's release.yml. Runs on every workflow_dispatch, prints every component of
# the exact production publish condition, and fails the run when a REAL publish dispatch
# (PUBLISH=true, ONLY=all) would proceed on an unmet condition. Writes nothing, uses no
# secrets, never publishes.
set -euo pipefail
gate="${GATE_RESULT:-missing}"
zsync="${ZSYNC_RESULT:-missing}"
publish="${PUBLISH:-missing}"
only="${ONLY:-missing}"
target="${TARGET:-missing}"
remote="${TAG_REMOTE:-origin}"
case "$target" in
  app)    re='^android-v[0-9]+\.[0-9]+\.[0-9]+$'; notes='release-notes-app.md'
          v=$(grep -oP 'versionName = "\K[^"]+' app/build.gradle.kts || true); tag="android-v$v" ;;
  helper) re='^pc-v[0-9]+\.[0-9]+\.[0-9]+$';      notes='release-notes-pc.md'
          v=$(grep -oP '<Version>\K[^<]+' helper/BingeMoteHelper/BingeMoteHelper.csproj | sed -E 's/^([0-9]+\.[0-9]+\.[0-9]+)\.0$/\1/' || true); tag="pc-v$v" ;;
  *)      re=''; notes=''; tag='' ;;
esac
tag_ok=no; [ -n "$tag" ] && printf '%s' "$tag" | grep -Eq "$re" && tag_ok=yes
notes_ok=no; [ -n "$notes" ] && [ -s "$notes" ] && notes_ok=yes
tag_state=unknown
if [ "$tag_ok" = yes ]; then
  tlookup=$(git ls-remote --tags "$remote" "refs/tags/$tag" 2>/dev/null; echo "rc=$?")
  trc="${tlookup##*rc=}"
  tbody=$(printf '%s' "$tlookup" | grep 'refs/tags/' | grep -v '\^{}' || true)
  if [ "$trc" != "0" ]; then
    tag_state=unknown
  elif [ -z "$tbody" ]; then
    tag_state=free
  else
    tsha=$(printf '%s' "$tbody" | awk '{print $1}')
    if [ "$tsha" = "$(git rev-parse HEAD)" ]; then tag_state=retry; else tag_state=taken; fi
  fi
fi
would_publish=no
if [ "$gate" = success ] && [ "$zsync" = success ] && [ "$publish" = true ] && [ "$only" = all ] \
   && { [ "$target" = app ] || [ "$target" = helper ]; } \
   && [ "$tag_ok" = yes ] && [ "$notes_ok" = yes ] && { [ "$tag_state" = free ] || [ "$tag_state" = retry ]; }; then
  would_publish=yes
fi
echo "publish condition components: gate=$gate zsync=$zsync publish=$publish only=$only target=$target tag=$tag tag-syntax-ok=$tag_ok tag-state=$tag_state notes-file=$notes present=$notes_ok"
echo "publication decision: $would_publish"
if [ "$publish" = true ] && [ "$only" = all ] && [ "$would_publish" != yes ]; then
  echo "REFUSED: publish dispatch does not satisfy the publish condition"
  exit 1
fi
