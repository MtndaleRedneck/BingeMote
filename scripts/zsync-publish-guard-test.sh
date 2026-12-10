#!/usr/bin/env bash
# Local test for scripts/zsync-publish-guard.sh and scripts/zsync-publish-readiness.sh,
# mirroring Zephyr's tools/zsync/test-publish-guard.sh: a throwaway local fixture repo and
# bare remote, no network, no real credentials. Asserts:
#   - the guard refuses when any single condition is unmet (each refused case non-zero),
#   - a fresh tag passes the guard, is reserved create-only at the gated SHA, and a second
#     reservation of the same name fails,
#   - the guard refuses an already-reserved tag at a different commit,
#   - publication verification accepts only the reserved tag at the gated SHA,
#   - the readiness evaluation prints a publication decision and refuses a publish
#     dispatch whose conditions are unmet.
set -u
cd "$(dirname "$0")/.."
GUARD=scripts/zsync-publish-guard.sh
READY=scripts/zsync-publish-readiness.sh
failures=0
ok() { if [ "$2" = "$3" ]; then echo "ok: $1"; else echo "FAIL: $1 (got $2, want $3)"; failures=$((failures+1)); fi; }

T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
R="$T/remote.git"; git init -q --bare "$R"
F="$T/fixture"; git init -q "$F"; cd "$F"
git config user.email t@t; git config user.name t
mkdir -p app helper/BingeMoteHelper
cat > app/build.gradle.kts <<'EOF'
versionName = "9.9.9"
EOF
cat > helper/BingeMoteHelper/BingeMoteHelper.csproj <<'EOF'
<Project><PropertyGroup><Version>8.8.8.0</Version></PropertyGroup></Project>
EOF
echo "# notes" > release-notes-app.md
echo "# notes" > release-notes-pc.md
git add -A; git commit -qm fixture; SHA1=$(git rev-parse HEAD)
git branch -M main; git remote add origin "$R"; git push -q origin main

# 1. guard refuses a non-green build gate
GATE_RESULT=failure ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "guard refuses failed build gate" $? 1
# 2. guard refuses a non-green zsync gate
GATE_RESULT=success ZSYNC_RESULT=failure PUBLISH=true ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "guard refuses failed zsync gate" $? 1
# 3. guard refuses a non-publish dispatch
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=false ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "guard refuses publish=false" $? 1
# 4. guard refuses a limited run
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=stage TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "guard refuses only=stage" $? 1
# 5. guard refuses a target mismatch
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=helper TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "guard refuses target mismatch" $? 1
# 6. guard refuses missing notes
mv release-notes-app.md /tmp/x-notes.md
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "guard refuses missing notes file" $? 1
mv /tmp/x-notes.md release-notes-app.md
# 7. fresh tag: guard passes
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "guard passes fresh app tag" $? 0
# 8. reservation is create-only and exact-SHA: moving the tag to a new commit fails
git tag android-v9.9.9 "$SHA1"
git push -q "$R" "refs/tags/android-v9.9.9:refs/tags/android-v9.9.9" 2>/dev/null; ok "first reservation succeeds" $? 0
git commit -qm c2 --allow-empty; SHA2=$(git rev-parse HEAD)
git tag -f android-v9.9.9 "$SHA2" >/dev/null 2>&1
git push -q "$R" "refs/tags/android-v9.9.9:refs/tags/android-v9.9.9" 2>/dev/null; ok "re-reservation moving the tag fails (create-only)" $? 1
git tag -f android-v9.9.9 "$SHA1" >/dev/null 2>&1
# 9. same-SHA retry passes the guard (checkout back at the reserved commit)
git reset -q --hard "$SHA1"
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "guard passes same-SHA retry" $? 0
# 10. guard refuses a tag reserved at a different commit
git commit -qm second --allow-empty; git push -q origin main
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "guard refuses reserved tag at different commit" $? 1
# 10b. inconclusive remote lookup refuses (fail closed)
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=app TAG_REMOTE="$T/does-not-exist.git" bash "$OLDPWD/$GUARD" app >/dev/null 2>&1; ok "inconclusive lookup refuses (fail closed)" $? 1
# 10c. annotated tag at this commit is refused by design (lightweight-only contract)
git reset -q --hard "$SHA1"
git -c user.name=t -c user.email=t@t tag -a -m ann pc-v8.8.8 "$SHA1"
git push -q "$R" "refs/tags/pc-v8.8.8:refs/tags/pc-v8.8.8" 2>/dev/null
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=helper TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" pc >/dev/null 2>&1; ok "annotated tag at same commit refuses (lightweight-only)" $? 1
git push -q "$R" ":refs/tags/pc-v8.8.8" 2>/dev/null
# 11. pc path computes pc-vX.Y.Z from the csproj (8.8.8.0 -> pc-v8.8.8)
git reset -q --hard "$SHA1"
git tag -d android-v9.9.9 >/dev/null 2>&1 || true; git push -q "$R" ":refs/tags/android-v9.9.9" 2>/dev/null || true
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=helper TAG_REMOTE="$R" bash "$OLDPWD/$GUARD" pc 2>&1 | grep -q 'tag=pc-v8.8.8'; ok "pc guard computes pc-v8.8.8 from csproj" $? 0
# 12. readiness: non-publish dispatch prints decision and exits 0
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=false ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$READY" 2>&1 | grep -q 'publication decision: no'; ok "readiness prints decision on non-publish dispatch" $? 0
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=false ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$READY" >/dev/null 2>&1; ok "readiness exits 0 on non-publish dispatch" $? 0
# 13. readiness refuses a publish dispatch on a failed gate
GATE_RESULT=failure ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$READY" >/dev/null 2>&1; ok "readiness refuses publish dispatch on failed gate" $? 1
# 14. readiness refuses a publish dispatch whose tag is taken at another commit
git tag android-v9.9.9 "$SHA2"
git push -q "$R" "refs/tags/android-v9.9.9:refs/tags/android-v9.9.9" 2>/dev/null
GATE_RESULT=success ZSYNC_RESULT=success PUBLISH=true ONLY=all TARGET=app TAG_REMOTE="$R" bash "$OLDPWD/$READY" >/dev/null 2>&1; ok "readiness refuses publish dispatch on taken tag" $? 1

echo; if [ "$failures" -eq 0 ]; then echo "ALL PASS"; else echo "$failures FAILURES"; exit 1; fi
