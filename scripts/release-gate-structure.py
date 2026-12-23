# Structural check of the real workflow: gate needs == every test job (zsync-gate and
# publish-readiness are verification/report jobs, not gated tests); the gate command lists
# exactly those; release needs release-gate and zsync-gate, requires both to succeed, has no
# always()/failure(), and nothing uses continue-on-error.
import re, sys
t = open(".github/workflows/build.yml").read()
if re.search(r"continue-on-error", t):
    print("BAD  continue-on-error present"); sys.exit(1)
body = t.split("\njobs:\n", 1)[1]
blocks = re.split(r"(?m)^  ([a-z0-9-]+):\s*$", body)
jobs = {blocks[i]: blocks[i + 1] for i in range(1, len(blocks), 2)}
req = set(jobs) - {"release-gate", "release", "zsync-gate", "publish-readiness"}
gneeds = {x.strip() for x in re.search(r"needs: \[([^\]]*)\]", jobs["release-gate"]).group(1).split(",")}
cmd = re.search(r'release-gate\.sh (.+)$', jobs["release-gate"], re.M).group(1).split()
ok = True
if gneeds != req: print("BAD  gate needs", sorted(gneeds), "!= jobs", sorted(req)); ok = False
normal = "helper-e2e"
pc = "helper-e2e-pc-publish"
other = req - {normal, pc}
selector = "RUNTIME_JOB: ${{ inputs.publish && inputs.target == 'helper' && 'helper-e2e-pc-publish' || 'helper-e2e' }}"
if selector not in jobs["release-gate"] or cmd.count('"$RUNTIME_JOB"') != 1 or len(cmd) != len(set(cmd)) or set(cmd) - {'"$RUNTIME_JOB"'} != other:
    print("BAD  exact runtime gate selection", cmd); ok = False
production = "github.event_name == 'workflow_dispatch' && inputs.publish == true && inputs.only == 'all' && inputs.target == 'helper'"
if "!(" + production + ")" not in jobs[normal] or production not in jobs[pc]:
    print("BAD  runtime modes are not disjoint"); ok = False
pc_needs = {x.strip() for x in re.search(r"needs: \[([^\]]*)\]", jobs[pc]).group(1).split(",")}
expected_pc_needs = other | {"zsync-gate"}
if pc_needs != expected_pc_needs or any("needs." + k + ".result == 'success'" not in jobs[pc] for k in expected_pc_needs):
    print("BAD  exact PC producer prerequisites", sorted(pc_needs)); ok = False
if "steps: &binge_helper_e2e_steps" not in jobs[normal] or "steps: *binge_helper_e2e_steps" not in jobs[pc]:
    print("BAD  production and ordinary runtime must share one exact sequence"); ok = False
if "name: BingeMote-PC\n" in jobs["helper"] or "name: BingeMote-PC\n" not in jobs[normal].split("Bind the local installer to the successful exact shipping test", 1)[-1]:
    print("BAD  shipping artifact is not exclusively after local test binding"); ok = False
rn = re.search(r"needs: \[([^\]]*)\]", jobs["release"]).group(1).strip()
if rn != "release-gate, zsync-gate": print("BAD  release needs", rn); ok = False
rif = re.search(r"(?m)^    if: (.*)$", jobs["release"]).group(1)
for need in ("!cancelled() &&", "needs.release-gate.result == 'success'", "needs.zsync-gate.result == 'success'"):
    if need not in rif: print("BAD  release if: missing", need); ok = False
if "always()" in rif or "failure()" in rif:
    print("BAD  release if:", rif); ok = False
gif = re.search(r"(?m)^    if: (.*)$", jobs["release-gate"]).group(1)
for need in ("always()", "github.event_name == 'workflow_dispatch'", "inputs.publish == true", "inputs.only == 'all'"):
    if need not in gif: print("BAD  gate if: missing", need); ok = False
for need in ("github.event_name == 'workflow_dispatch'", "inputs.publish == true", "inputs.only == 'all'"):
    if need not in rif: print("BAD  release if: missing", need); ok = False
if "if:" in "".join(l for l in jobs["release"].split("steps:")[1].split("\n")) and False: pass
if "--draft" in jobs["release"] and False: pass
if "github.run_attempt" not in jobs["release-gate"]: print("BAD  gate does not receive run_attempt"); ok = False
if "pattern:" in jobs["release"] or "merge-multiple" in jobs["release"]: print("BAD  release downloads by broad pattern"); ok = False
apk = jobs["release"]
ordered_android = [
    "Publish guard (fail closed)",
    "Check the matching PC release is live before Android signing",
    "Build the Android shipping APK locally from the tested source",
    "Verify Android release signer continuity",
    "Publish reviewed build",
]
try:
    android_steps = [apk.index(step) for step in ordered_android]
    if android_steps != sorted(android_steps): raise ValueError("unsafe order")
except ValueError:
    print("BAD  Android must check gates and matching PC release, sign and verify locally, then publish"); ok = False
if "actions/upload-artifact@" in jobs["android"] or "BingeMote-Android-apk" in t:
    print("BAD  Android shipping APK must not use a public Actions handoff"); ok = False
if "[ \"$(git rev-parse HEAD)\" = \"$GITHUB_SHA\" ]" not in apk or "Verified using v2 scheme (APK Signature Scheme v2): true" not in apk or "Number of signers: 1" not in apk:
    print("BAD  missing exact source or Android signer check"); ok = False
verification_ref = "refs/heads/rc/binge-paired-final-verify-20261223"
if (f"github.ref == '{verification_ref}'" not in t
    or any(f"github.ref != '{verification_ref}'" not in jobs[j] for j in (pc, "release"))
    or any("env.BINGE_DIAGNOSTIC_ONLY != 'true'" not in jobs[j] for j in ("android", "helper"))):
    print("BAD  exact verification ref must deny every publisher and private stage"); ok = False
focused = jobs["focused-ui"]
focused_steps = [
    "./gradlew --no-daemon assembleDebug assembleDebugAndroidTest",
    "bash scripts/ordinary-synthetic-output.sh focused-ui stock-qualification",
    "./gradlew --no-daemon -PhostedShadeProduction=true assembleDebug assembleDebugAndroidTest",
    "bash scripts/hosted-stock-proof.sh",
]
try:
    positions = [focused.index(step) for step in focused_steps]
    if positions != sorted(positions): raise ValueError("unsafe order")
except ValueError:
    print("BAD  exact legacy and production-hosted proofs must use separate ordered builds"); ok = False
print("ok   workflow structure: required=%s" % sorted(req) if ok else "BAD  workflow structure")
sys.exit(0 if ok else 1)
