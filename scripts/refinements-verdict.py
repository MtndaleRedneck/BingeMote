"""Reduce private AndroidJUnitRunner output to a fixed, allowlisted verdict."""
import re
import sys
from pathlib import Path

CLASS = "com.bingemote.RefinementsUiTest"
TESTS = {
    "yourPcUnpairedIsHonest": "your_pc_unpaired",
    "yourPcCaptionAndPairButtonFit": "your_pc_caption",
    "lookAndFeelCombinesAccentAndSwitchesWithoutFlashSelector": "look_and_feel",
}
FIELDS = ("class", "test", "current", "numtests")
LOOK_AND_FEEL = "lookAndFeelCombinesAccentAndSwitchesWithoutFlashSelector"
BOUNDS = re.compile(
    r"java\.lang\.AssertionError: Accent controls should precede the three switches; "
    r"expected \[[^\r\n]*\] but was \[[^\r\n]*\]; "
    r"LF_BOUNDS: ((?:[0-4]=(?:absent|-?\d{1,5}(?:,-?\d{1,5}){3});){5})",
    re.ASCII,
)


def verdict(lines):
    pending, started, ended, ordinals = {}, {}, {}, set()
    final, section = False, False
    summaries = []
    bounds = None
    for line in lines:
        if line.startswith(("INSTRUMENTATION_FAILED", "INSTRUMENTATION_ABORTED", "INSTRUMENTATION_RESULT: shortMsg=")):
            raise ValueError
        if line.startswith("INSTRUMENTATION_STATUS: "):
            if section or final:
                raise ValueError
            key, _, value = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            if key in ("Error", "error", "shortMsg"):
                raise ValueError
            if key in (*FIELDS, "stack"):
                if key in pending:
                    raise ValueError
                pending[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            code = line.partition(":")[2].strip()
            name = pending.get("test")
            ordinal = pending.get("current")
            if (section or final or name not in TESTS or pending.get("class") != CLASS
                    or pending.get("numtests") != "3" or ordinal not in ("1", "2", "3")):
                raise ValueError
            if "stack" in pending and code in ("0", "1"):
                raise ValueError
            if code == "1":
                if name in started or ordinal in ordinals or set(started) != set(ended):
                    raise ValueError
                started[name] = ordinal
                ordinals.add(ordinal)
            elif code in ("0", "-1", "-2"):
                if started.get(name) != ordinal or name in ended:
                    raise ValueError
                ended[name] = code
                # Only the stack field of this test's own assertion-failure record counts.
                if name == LOOK_AND_FEEL and code == "-2":
                    match = BOUNDS.fullmatch(pending.get("stack", ""))
                    if match:
                        values = [entry.split("=") for entry in match[1].rstrip(";").split(";")]
                        if [key for key, _ in values] == list("01234"):
                            bounds = [value for _, value in values]
            else:
                raise ValueError
            pending.clear()
        elif line.startswith("INSTRUMENTATION_RESULT: stream="):
            if section or pending or set(ended) != set(TESTS):
                raise ValueError
            section = True
        elif line.startswith("INSTRUMENTATION_CODE:"):
            if not section or final or line != "INSTRUMENTATION_CODE: -1":
                raise ValueError
            final = True
        elif line.startswith(("OK (", "Tests run:", "FAILURES!!!")):
            if not section or final:
                raise ValueError
            summaries.append(line)
    failed = sum(code != "0" for code in ended.values())
    expected = ["FAILURES!!!", f"Tests run: 3,  Failures: {failed}"] if failed else ["OK (3 tests)"]
    if not final or len(summaries) != len(expected) or any(a.split() != b.split() for a, b in zip(summaries, expected)):
        raise ValueError
    for name, label in TESTS.items():
        print(f"{label}: {'PASS' if ended[name] == '0' else 'FAIL'}")
    if bounds is not None:
        for label, value in zip(("section", "accent", "vibrate", "shade", "pc_volume"), bounds):
            print(f"{label}_bounds: {value}")
    return int(bool(failed))


if __name__ == "__main__":
    try:
        sys.exit(verdict(Path(sys.argv[1]).read_text(errors="replace").splitlines()))
    except (OSError, ValueError):
        print("Refinements diagnosis: INVALID OR INCOMPLETE RUNNER OUTPUT")
        sys.exit(1)
