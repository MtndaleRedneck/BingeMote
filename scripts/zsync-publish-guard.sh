#!/usr/bin/env bash
# Fail-closed publication guard for BingeMote, mirroring Zephyr's tools/zsync/publish-guard.sh.
# Runs as the FIRST step of the release job, before any secret is materialised or any
# artifact is touched. It never prints secrets, and every input arrives through the
# environment and is only ever read as data (never evaluated).
# Publication may proceed only when ALL of these hold:
#   1. the build release-gate job succeeded (GATE_RESULT=success),
#   2. the zsync shared-code gate job succeeded (ZSYNC_RESULT=success),
#   3. the dispatch is a real publication (PUBLISH=true and ONLY=all),
#   4. the dispatch target matches this job (TARGET=app for the Android publish,
#      TARGET=helper for the PC publish),
#   5. the release tag this publish would use, recomputed here from the version files,
#      is fully valid release-tag syntax for this platform
#      (app: android-vX.Y.Z, pc: pc-vX.Y.Z; nothing else, no extra characters),
#   6. the platform's release-notes file exists and is non-empty at the checked-out ref,
#   7. the tag is definitively absent on the remote (free) or already points at this exact
#      commit (same-SHA retry; nothing is deleted or overwritten).
# Release tags are lightweight by contract: the workflow creates them with plain git tag,
# and an annotated tag is refused by design - its tag-object SHA never equals the commit,
# so it reads as taken. Same-SHA recovery covers lightweight tags only.
# Any miss refuses with a printed reason and a non-zero exit, stopping the job.
set -euo pipefail
job="${1:?job (app|pc) required}"
gate="${GATE_RESULT:-missing}"
zsync="${ZSYNC_RESULT:-missing}"
publish="${PUBLISH:-missing}"
only="${ONLY:-missing}"
target="${TARGET:-missing}"
remote="${TAG_REMOTE:-origin}"
case "$job" in
  app) want_target=app;    re='^android-v[0-9]+\.[0-9]+\.[0-9]+$'; notes='release-notes-app.md' ;;
  pc)  want_target=helper; re='^pc-v[0-9]+\.[0-9]+\.[0-9]+$';      notes='release-notes-pc.md' ;;
  *)   echo "REFUSED: unknown job '$job'"; exit 1 ;;
esac

# Recompute the exact tag the publish step will use, from the version files at this ref.
case "$job" in
  app) v=$(grep -oP 'versionName = "\K[^"]+' app/build.gradle.kts) || { echo "REFUSED: cannot read app versionName"; exit 1; }
       tag="android-v$v" ;;
  pc)  v=$(grep -oP '<Version>\K[^<]+' helper/BingeMoteHelper/BingeMoteHelper.csproj | sed -E 's/^([0-9]+\.[0-9]+\.[0-9]+)\.0$/\1/') || { echo "REFUSED: cannot read helper Version"; exit 1; }
       tag="pc-v$v" ;;
esac
[ -n "$tag" ] || { echo "REFUSED: computed empty tag for $job"; exit 1; }

tag_ok=no;  printf '%s' "$tag" | grep -Eq "$re" && tag_ok=yes
notes_ok=no; [ -s "$notes" ] && notes_ok=yes
# Tag state on the remote, three-way and fail-closed: only rc=0 with NO matching ref is a
# definitive absence (free); a ref at THIS run's checked-out commit is a same-SHA retry
# (retry: allowed, nothing is deleted or overwritten); any other lookup result refuses.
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

echo "publish guard: job=$job gate=$gate zsync=$zsync publish=$publish only=$only target=$target tag=$tag tag-syntax-ok=$tag_ok tag-state=$tag_state notes-file=$notes present=$notes_ok"

fail() { echo "REFUSED: $1"; exit 1; }
[ "$gate" = success ]        || fail "build release-gate is not green (gate=$gate)"
[ "$zsync" = success ]       || fail "zsync shared-code gate is not green (zsync=$zsync)"
[ "$publish" = true ]        || fail "not a publish dispatch (publish=$publish)"
[ "$only" = all ]            || fail "limited run, not a full release (only=$only)"
[ "$target" = "$want_target" ] || fail "dispatch target '$target' does not match this job ($want_target)"
[ "$tag_ok" = yes ]          || fail "computed tag '$tag' is not valid $job release-tag syntax"
[ "$notes_ok" = yes ]        || fail "release-notes file $notes is missing or empty at this ref"
case "$tag_state" in
  free)  : ;;
  retry) echo "tag already reserved at this exact commit; continuing as same-SHA retry" ;;
  taken) fail "tag $tag already exists at a DIFFERENT commit (nothing is deleted or overwritten)" ;;
  *)     fail "could not verify tag $tag state on the remote; refusing to publish" ;;
esac
echo "publish guard: all conditions hold; publication may proceed with tag $tag"
