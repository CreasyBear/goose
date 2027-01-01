#!/usr/bin/env python3
"""Reject new Goose UI palette and glossary violations by source identity."""
from __future__ import annotations

import argparse
from bisect import bisect_right
from collections import Counter
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
IOS = ("GooseiOS", "GooseiOSShared", "GooseiOSWidgets")
ANDROID = "noop-android/android/"
ANDROID_UI = ANDROID + "app/src/main/java/com/noop/ui/"
GLOSSARY_DIRS = (
    "glossary", "designsystem", "today", "sleep", "recovery", "strain", "trends",
    "biohack", "nutrition", "device", "healthspan", "goals",
)
GLOSSARY_EXTRA = (
    ANDROID + "biohack-core/src/main/kotlin/com/noop/biohack/pk/PkFoodBridge.kt",
    ANDROID + "app/src/main/java/com/noop/biohack/DemoPkScenarios.kt",
)
GENERATED = "noop-android/Packages/GooseAppState/Sources/GooseAppState/Design/GooseDesignTokens.swift"
FIXTURES = {"noop-android/GooseiOSTests/TwinPondContractTests.swift"}

KS09 = re.compile(r"\b(?:MG|Chrono|Last Caf|MG Strap Hub|DUE RIGHT NOW|Spacetime Seam|Micro Oscilloscope)\b")
GLOSSARY_ANY_CASE = (
    "WHOOP CSV", "USER_OVERRIDE", "POP. EST", "20S BUCKETS", "STAGE 00", ".noopbak", "ZXING", "TESSERACT",
    "v1_stored", "PEARSON", "Body Load", "Dual-Lane", "NADIR", "EPOCHS", "TRIMP",
    "Tmax", "lanes in band",
)
# Statistical jargon banned in primary chrome; permitted ONLY inside explicit collapsible disclosure blocks.
DISCLOSURE_ONLY_TERMS = ("BY-FDR", "t½", "Bateman", "AR(1)", "VIF")
DISCLOSURE_OPEN = re.compile(r"\b(?:DisclosureGroup|GooseDisclosureSlot)\b")
GLOSSARY_WHOLE = (
    "SHADOW", "USDA", "BLS", "NOOP", "Charge", "CHARGE", "PK", "Effort",
    "IN RANGE", "OUTSIDE RANGE", "TYPICAL RANGE", "LOW CONF", "PERSONAL RANGE", "NO STAGE DATA",
    "HRV WINDOWS", "HRV OVER-COUNT", "RESP ESTIMATED", "BASELINE STALE", "IMPORT-SEEDED",
    "PERSONAL BASELINES", "DAYS OUTSIDE", "NO BASELINE", "SINCE RESET", "NO DATA",
)

SWIFT_GROUPING = r"(?:(?:\bU?Int(?:8|16|32|64)?(?:\s*\.\s*init)?\s*)?\(\s*)*"
COLOR_ARGUMENT = r"\b(?:RGBA8|Color)(?:\s*\.\s*init)?\s*\(\s*(?:\w+\s*:\s*)?" + SWIFT_GROUPING
COLOR = re.compile(COLOR_ARGUMENT + r"(0[xX][0-9a-fA-F_]+)\b")
COLOR_BINDING = re.compile(COLOR_ARGUMENT + r"(\w+)\b")
OPEN_STRING = re.compile(r'(#+)?("""|")')


def lex(source, kotlin=False):
    """Find source strings and mask comments and string bodies, preserving offsets."""
    masked = list(source)
    strings = []

    def blank(start, end):
        masked[start:end] = ["\n" if ch == "\n" else " " for ch in source[start:end]]

    def skip_comment(i):
        if source.startswith("//", i):
            end = source.find("\n", i)
            return len(source) if end < 0 else end
        depth, j = 1, i + 2
        while depth and j < len(source):
            if source.startswith("/*", j):
                depth += 1
                j += 2
            elif source.startswith("*/", j):
                depth -= 1
                j += 2
            else:
                j += 1
        return j

    def skip_expression(i, opening, closing):
        depth = 1
        while i < len(source) and depth:
            if source.startswith(("//", "/*"), i):
                i = skip_comment(i)
                continue
            match = OPEN_STRING.match(source, i)
            if match:
                i = read_string(match, interpolated=True)
                continue
            if kotlin and source[i] == "'":
                i = skip_char(i)
                continue
            depth += (source[i] == opening) - (source[i] == closing)
            i += 1
        return i

    def skip_char(i):
        i += 1
        while i < len(source) and source[i] not in "'\n":
            i += 2 if source[i] == "\\" else 1
        return min(len(source), i + 1)

    def read_string(match, interpolated=False):
        hashes = match[1] or ""
        closing = match[2] + hashes
        escape = "\\" + hashes
        template = "${" if kotlin else escape + "("
        i = segment = match.end()
        visible = []
        while i < len(source) and not source.startswith(closing, i):
            if source.startswith(template, i):
                visible.append(source[segment:i])
                i = skip_expression(i + len(template), "{" if kotlin else "(", "}" if kotlin else ")")
                segment = i
            elif source.startswith(escape, i) and not (kotlin and closing == '"""'):
                i += len(escape) + 1
            else:
                i += 1
        visible.append(source[segment:i])
        strings.append((match.start(), source[match.end():i], " ".join(visible), interpolated))
        return min(i + len(closing), len(source))

    i = 0
    while i < len(source):
        match = OPEN_STRING.match(source, i)
        if source.startswith(("//", "/*"), i):
            j = skip_comment(i)
        elif match:
            j = read_string(match)
        elif kotlin and source[i] == "'":
            j = skip_char(i)
        else:
            i += 1
            continue
        blank(i, j)
        i = j
    return "".join(masked), strings


def context(source, start, end):
    line_start = source.rfind("\n", 0, start) + 1
    prefix = source[line_start:start]
    if not prefix.strip():
        previous = source[:line_start].rstrip()
        prefix = previous[previous.rfind("\n") + 1:]
    return re.sub(r"\s+", " ", prefix + source[start:end]).strip()


def disclosure_ranges(masked: str) -> list[tuple[int, int]]:
    """Find character ranges belonging to explicit collapsible disclosure blocks (`DisclosureGroup` / `GooseDisclosureSlot`)."""
    ranges: list[tuple[int, int]] = []
    n = len(masked)
    for match in DISCLOSURE_OPEN.finditer(masked):
        i = match.end()
        # Skip optional call argument list `(...)`
        while i < n and masked[i].isspace():
            i += 1
        if i < n and masked[i] == "(":
            depth = 1
            i += 1
            while i < n and depth:
                depth += (masked[i] == "(") - (masked[i] == ")")
                i += 1
        while i < n and masked[i].isspace():
            i += 1
        if i < n and masked[i] == "{":
            start = i
            depth = 1
            i += 1
            while i < n and depth:
                depth += (masked[i] == "{") - (masked[i] == "}")
                i += 1
            ranges.append((start, i))
    return ranges


def in_ranges(offset: int, ranges: list[tuple[int, int]]) -> bool:
    return any(start <= offset < end for start, end in ranges)


def violations(path, source):
    if path == GENERATED or path in FIXTURES:
        return
    kotlin = path.endswith(".kt")
    masked, strings = lex(source, kotlin)
    disclosures = disclosure_ranges(masked)
    if not kotlin:
        # A named hex constant is still raw color when it is fed straight into a constructor.
        hex_bindings = {}
        binding_pattern = r"\b(?:let|var)\s+(\w+)\s*(?::\s*\w+\s*)?=\s*" + SWIFT_GROUPING + r"(0[xX][0-9a-fA-F_]+)\b"
        for binding in re.finditer(binding_pattern, masked):
            hex_bindings.setdefault(binding[1], []).append(binding[2])
        for match in COLOR.finditer(masked):
            yield ("color", path, context(masked, match.start(), match.end())), match.start()
        for match in COLOR_BINDING.finditer(masked):
            for value in hex_bindings.get(match[1], ()):
                yield ("color", path, context(masked, match.start(), match.end()) + "=" + value), match.start()
    # The legacy glossary scan keeps its original paths and outer-template behavior.
    relative_ui_path = path.removeprefix(ANDROID_UI)
    legacy_glossary_file = (
        (path.startswith(ANDROID_UI) and relative_ui_path.split("/", 1)[0] in GLOSSARY_DIRS) or path in GLOSSARY_EXTRA
    ) and not path.endswith(("/AboutScreen.kt", "/Attribution.kt"))
    for start, literal, visible, interpolated in strings:
        inside_disclosure = in_ranges(start, disclosures)
        if legacy_glossary_file and not interpolated:
            for term in GLOSSARY_ANY_CASE:
                if term.casefold() in literal.casefold():
                    yield (term, path, literal), start
            for term in GLOSSARY_WHOLE:
                if re.search(r"\b" + re.escape(term) + r"\b", literal):
                    yield (term, path, literal), start
        # Technical statistical terms are allowed ONLY inside explicit collapsible disclosure blocks.
        if not inside_disclosure and not path.endswith(("/AboutScreen.kt", "/Attribution.kt")):
            if "/Transport/" not in path or re.search(r"\b(?:Text|Label|Button|LocalizedStringKey)\s*\(\s*$", source[max(0, start - 120):start]):
                for term in DISCLOSURE_ONLY_TERMS:
                    if term.casefold() in visible.casefold():
                        yield (term, path, literal), start
        # Transport diagnostics are separate from UI copy. Still inspect literals passed to UI primitives.
        if "/Transport/" in path:
            prefix = source[max(0, start - 120):start]
            if not re.search(r"\b(?:Text|Label|Button|LocalizedStringKey)\s*\(\s*$", prefix):
                continue
        for term in sorted({match[0] for match in KS09.finditer(visible)}):
            yield (term, path, literal), start


def scan(root):
    paths = [p for directory in IOS for p in (root / "noop-android" / directory).rglob("*.swift")]
    paths += list((root / ANDROID_UI).rglob("*.kt"))
    paths += [root / p for p in GLOSSARY_EXTRA if (root / p).is_file()]
    for path in sorted(paths):
        source = path.read_text(encoding="utf-8")
        line_ends = [match.start() for match in re.finditer(r"\n", source)]
        for identity, start in violations(path.relative_to(root).as_posix(), source):
            yield identity, bisect_right(line_ends, start) + 1


# Wave 1 pinned at 43a2789a05469ccffa73b68a01fcccc9b86246f2. Identity includes file and
# constructor binding or literal payload. Line numbers are diagnostics and can shift after unrelated edits.
# Wave B2 removed 4 verified-missing stale baseline entries:
#   GooseMicroOscilloscopeSheet.swift, GoosePhaseLockCard.swift, DoseLoggerComponents.kt, QuickLogSheet.kt
IOS_SCREENS = "noop-android/GooseiOS/Screens/"
BASELINE = Counter([
    ('MG', IOS_SCREENS + 'Today/TodayScreen.swift', 'MG · synced \\(GooseFormat.clock(Int64(synced), timeZone))'),
    ('MG', IOS_SCREENS + 'Today/TodayScreen.swift', 'MG · connected'),
    ('MG', IOS_SCREENS + 'Today/TodayScreen.swift', 'MG · not synced yet'),
    ('DUE RIGHT NOW', IOS_SCREENS + 'Today/TodayScreen.swift', 'DUE RIGHT NOW'),
    ('NADIR', ANDROID_UI + 'glossary/GooseGlossary.kt', 'HR Nadir'),
    ('Bateman', ANDROID_UI + 'twin/TwinStateReadout.kt', 'bateman'),
])

# Kotlin KS-09 occurrences already present at the reviewed head.
BASELINE.update([
    ('MG', ANDROID_UI + 'device/DevicesScreen.kt', 'Keep WHOOP 5.0 / MG awake and close to this phone.'),
    ('MG', ANDROID_UI + 'device/DevicesScreen.kt', 'Pair a WHOOP 4.0 or 5.0 / MG strap over Bluetooth'),
    ('MG', ANDROID_UI + 'device/DevicesScreen.kt', 'WHOOP 5.0 / MG'),
    ('MG', ANDROID_UI + 'device/DiagnosticsScreen.kt', '5 / MG detected'),
    ('MG', ANDROID_UI + 'device/DiagnosticsScreen.kt', 'Asks Android to bond explicitly, for 5/MG link tests.'),
    ('MG', ANDROID_UI + 'device/DiagnosticsScreen.kt', 'Writes the reversible 5/MG advertising flag for external monitors.'),
    ('MG', ANDROID_UI + 'device/DiagnosticsSensors.kt', '30 s MG clasp ECG session probe (non-medical).'),
    ('MG', ANDROID_UI + 'device/DiagnosticsSensors.kt', 'MG-only ECG raw-data gate (non-medical).'),
    ('MG', ANDROID_UI + 'device/DiagnosticsSystem.kt', 'Parabolic refinement for reconstructed 5/MG optical heart rate.'),
    ('MG', ANDROID_UI + 'device/DiagnosticsSystem.kt', 'Shows the uncalibrated WHOOP 5/MG estimate.'),
    ('MG', ANDROID_UI + 'device/EcgCaptureSheet.kt', 'Bonded MG strap required'),
    ('MG', ANDROID_UI + 'device/MgCapabilityLadder.kt', 'A bonded WHOOP MG link is required to run a read-back.'),
    ('MG', ANDROID_UI + 'device/MgCapabilityLadder.kt', 'MG capabilities'),
    ('MG', ANDROID_UI + 'device/MgCapabilityLadder.kt', 'Needs a bonded MG strap'),
    ('MG', ANDROID_UI + 'device/MgCapabilityLadder.kt', 'Requires a bonded WHOOP MG strap'),
    ('MG', ANDROID_UI + 'device/StrapHubScreen.kt', 'WHOOP 5/MG strap'),
    ('MG', ANDROID_UI + 'device/StrapHubScreen.kt', 'the strap has not identified itself as an MG'),
    ('MG', ANDROID_UI + 'device/StrapHubScreen.kt', 'this needs a WHOOP 5/MG strap'),
    ('MG', ANDROID_UI + 'device/StrapHubSections.kt', "Goose sends one SET_DEVICE_CONFIG_VALUE (119) setting the MG's ECG raw-data flag, then reads it "),
    ('MG', ANDROID_UI + 'device/StrapHubSections.kt', 'Only a WHOOP MG has ECG electrodes'),
    ('MG', ANDROID_UI + 'sleep/SleepPlannerScreen.kt', 'Goose sends your wake time to the WHOOP 5/MG with command 66, and the strap stores it and buzzes '),
    ('MG', ANDROID_UI + 'sleep/SleepPlannerScreen.kt', 'WHOOP 5/MG'),
    ('MG', ANDROID_UI + 'sleep/SleepPlannerScreen.kt', 'Writing an alarm to the WHOOP 5/MG uses commands 66 and 69. Allow it once; the phone alarm is unaffected.'),
    ('MG', ANDROID_UI + 'sleep/SleepPlannerScreen.kt', 'experimental on 5/MG: keep the phone alarm as your backup. You are asked once.'),
    ('MG', ANDROID_UI + 'device/TodayScreen.kt' if False else ANDROID_UI + 'today/TodayScreen.kt', 'Import your WHOOP export locally or pair your WHOOP MG strap to start building baselines.'),
    ('MG', ANDROID_UI + 'today/TodayScreen.kt', 'Pair WHOOP MG'),
    ('MG', ANDROID_UI + "device/AboutScreen.kt", 'Independent protocol interoperability facts from johnmiddleton12/my-whoop (4.0) and b-nnett/goose (5.0/MG); clean-room HRV artefact and cardiac math from Lipponen & Tarvainen (2019) and ESC/NASPE Task Force (1996). Not affiliated with or endorsed by WHOOP, Inc.'),
    ('MG', ANDROID_UI + "device/AboutScreen.kt", 'OpenStrap (release v0.10.0 MG ECG reading state machine & flow) · MuscleMap body geometry · llama.cpp on-device inference · AyushRajSinghParihar/weaponized-curiosity N-of-1 protocol concepts · LeonardSEO/wearable5.0 Karvonen zone reference.'),
])

# Existing KS-09 occurrences revealed by walking the full Android UI tree.
BASELINE.update([
    ('MG', ANDROID_UI + 'AppChangelog.kt', 'Your strap, read locally. WHOOP 4.0 syncs end to end over Bluetooth with no account and no cloud. On WHOOP 5.0 and MG, live heart rate works today while deeper metrics and opt-in ECG capture are still maturing.'),
    ('MG', ANDROID_UI + 'LogExport.kt', '# NOOP 5/MG raw backfill capture (JSONL; one frame per line)'),
    ('MG', ANDROID_UI + 'LogExport.kt', 'Goose 5/MG protocol capture'),
    ('MG', ANDROID_UI + 'LogExport.kt', 'No raw capture yet. Turn on \\"Record 5/MG raw capture\\" above, then let a history sync run.$tail'),
    ('MG', ANDROID_UI + 'LogExport.kt', 'Raw capture is on. Let a 5/MG history sync run, then try again.$tail'),
    ('MG', ANDROID_UI + 'LogExport.kt', "Raw capture records WHOOP 5/MG history syncs and doesn't apply to WHOOP 4.0 (already fully decoded).$tail"),
    ('MG', ANDROID_UI + 'LogExport.kt', 'Share 5/MG capture'),
    ('MG', ANDROID_UI + 'twin/TwinStateReadout.kt', 'MG'),
])


def check(root):
    remaining = BASELINE.copy()
    failures = 0
    for identity, line in scan(root):
        if remaining[identity]:
            remaining[identity] -= 1
            continue
        rule, path, excerpt = identity
        print(f"{path}:{line}: {rule}: {excerpt}")
        failures += 1
    if failures:
        print(f"{failures} untracked Goose UI violation(s)")
    else:
        print(f"Goose UI invariants passed ({sum(BASELINE.values()) - sum(remaining.values())} tracked occurrences)")
    return bool(failures)


def self_test():
    with tempfile.TemporaryDirectory() as folder:
        root = Path(folder)
        file = root / "noop-android/GooseiOS/Fixture.swift"
        file.parent.mkdir(parents=True)
        cmd = [sys.executable, __file__, "--root", str(root)]
        controls = (
            ('// RGBA8(0xFF)\nText("38 mg")\nText("Last Caffeine")', 0),
            ('let tint = RGBA8(\nrgba: 0xAB_CD)', 1),
            ('let tint = Color(0xFF)', 1),
            ('let tint = RGBA8((0xAABBCCDD))', 1),
            ('let tint = RGBA8.init(0xAABBCCDD)', 1),
            ('let tint = RGBA8(UInt32(0xAABBCCDD))', 1),
            ('let tint = Color.init(UInt32.init((0xAABBCCDD)))', 1),
            ('let tint = Color( ( (0xAABBCCDD) ) )', 1),
            ('let rgba = 0xAABBCCDD\nlet tint = RGBA8((rgba))', 1),
            ('let renamed = 0xAB_CD\nlet tint = RGBA8(rgba: renamed)', 1),
            ('Text("MG")', 1),
            ('Text(#"MG"#)', 1),
        )
        for source, expected in controls:
            file.write_text(source)
            result = subprocess.run(cmd, capture_output=True, text=True)
            if result.returncode != expected:
                raise AssertionError((source, result.returncode, expected, result.stdout, result.stderr))

        # Negative controls: disclosure-only technical terms pass ONLY inside explicit disclosure blocks,
        # while PK and NOOP remain strictly banned everywhere (primary chrome and disclosure blocks).
        for term in DISCLOSURE_ONLY_TERMS:
            file.write_text(f'Text("{term}")')
            result = subprocess.run(cmd, capture_output=True, text=True)
            if result.returncode != 1:
                raise AssertionError(("primary chrome must fail", term, result.returncode, result.stdout))
            file.write_text(f'GooseDisclosureSlot("Statistical diagnostics") {{ Text("{term}") }}')
            result = subprocess.run(cmd, capture_output=True, text=True)
            if result.returncode != 0:
                raise AssertionError(("disclosure slot should allow", term, result.returncode, result.stdout))
            file.write_text(f'DisclosureGroup("Details") {{ Text("{term}") }}')
            result = subprocess.run(cmd, capture_output=True, text=True)
            if result.returncode != 0:
                raise AssertionError(("DisclosureGroup should allow", term, result.returncode, result.stdout))

        file.unlink()
        kotlin = root / ANDROID_UI / "today/Probe.kt"
        kotlin.parent.mkdir(parents=True)
        for source, expected in (
            ('Text("38 MG")', 1),
            ('Text("38 mg")', 0),
            ('Text("Chrono")', 1),
            ('Text("Live PK")', 1),
            ('Text("NOOP engine")', 1),
            ('GooseDisclosureSlot("Details") { Text("Live PK") }', 1),
            ('GooseDisclosureSlot("Details") { Text("NOOP") }', 1),
            ('GooseDisclosureSlot("Details") { Text("BY-FDR q = 0.024 · AR(1) ρ = 0.28 · VIF 1.41 · Bateman t½ 5.0h") }', 0),
            ('Text("${format(38, DoseUnit.MG)} mg")', 0),
            ('Text("${if (visible) "38 MG" else ""}")', 1),
        ):
            kotlin.write_text(source)
            result = subprocess.run(cmd, capture_output=True, text=True)
            if result.returncode != expected:
                raise AssertionError((source, result.returncode, expected, result.stdout, result.stderr))
        kotlin.unlink()
        for relative in ("Probe.kt", "journal/Probe.kt"):
            kotlin = root / ANDROID_UI / relative
            kotlin.parent.mkdir(parents=True, exist_ok=True)
            for source, expected in (('Text("38 MG")', 1), ('Text("38 mg")', 0)):
                kotlin.write_text(source)
                result = subprocess.run(cmd, capture_output=True, text=True)
                if result.returncode != expected:
                    raise AssertionError((relative, source, result.returncode, expected, result.stdout, result.stderr))
            kotlin.unlink()

        # Verify no stale color baseline entries remain and raw color replacement still fails.
        tracked = root / "noop-android/GooseiOS/ColorProbe.swift"
        tracked.parent.mkdir(parents=True, exist_ok=True)
        tracked.write_text('let tint = Color(goose: RGBA8(0x030406FF))')
        if subprocess.run(cmd, capture_output=True).returncode != 1:
            raise AssertionError("Raw color outside generated tokens should fail")
    print("Goose UI invariant self-test passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
    else:
        sys.exit(check(args.root.resolve()))
