#!/usr/bin/env python3
"""Self-test for the R6-04c iOS CI scripts, runnable with the Command Line Tools alone (no Xcode, no Simulator).

- `scripts/ios_package_unsigned.sh --from-app`: the real packaging (sideload template, zip, SHA256SUMS.txt) on a
  synthetic GooseiOS.app built from a stub Mach-O; a bundle without the widget extension fails.
- `scripts/extract_xcresult_shots.py`: the stdlib PNG decoder against every filter type, and the #030406 void check.
- `.github/workflows/ios.yml`: manual dispatch only, pinned actions, no `${{` in a shell, every `run:` parses, Release-only
  IPA packaging.
"""

from __future__ import annotations

import hashlib
import importlib.util
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
import zlib
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PACKAGE = REPO / "scripts" / "ios_package_unsigned.sh"
SCREENSHOTS = REPO / "scripts" / "ios_screenshots.sh"
EXTRACT = REPO / "scripts" / "extract_xcresult_shots.py"
WORKFLOW = REPO / ".github" / "workflows" / "ios.yml"
RELEASE_WORKFLOW = REPO / ".github" / "workflows" / "ios-release.yml"
GROUP = "group.io.github.creasybear.goose"


def _load(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


shots = _load("extract_xcresult_shots", EXTRACT)


# PNG writer ---------------------------------------------------------------------------------------------------------

def _paeth(a: int, b: int, c: int) -> int:
    p = a + b - c
    pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
    return a if pa <= pb and pa <= pc else (b if pb <= pc else c)


def write_png(path: Path, pixels: list, channels: int, filters: tuple = (0,)) -> None:
    """`pixels[y][x]` is an RGB or RGBA tuple; row y is encoded with filter `filters[y % len(filters)]`."""
    height, width = len(pixels), len(pixels[0])
    raw, prev = bytearray(), bytes(width * channels)
    for y, row in enumerate(pixels):
        line = bytes(v for px in row for v in px[:channels])
        kind = filters[y % len(filters)]
        out = bytearray()
        for i, v in enumerate(line):
            left = line[i - channels] if i >= channels else 0
            up, up_left = prev[i], prev[i - channels] if i >= channels else 0
            pred = (0, left, up, (left + up) >> 1, _paeth(left, up, up_left))[kind]
            out.append((v - pred) & 0xFF)
        raw += bytes([kind]) + out
        prev = line

    def chunk(kind: bytes, body: bytes) -> bytes:
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body) & 0xFFFFFFFF)

    color = {3: 2, 4: 6}[channels]
    path.write_bytes(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, color, 0, 0, 0))
                     + chunk(b"IDAT", zlib.compress(bytes(raw))) + chunk(b"IEND", b""))


def solid(rgb: str, width: int = 12, height: int = 40, alpha: bool = False) -> list:
    px = tuple(bytes.fromhex(rgb)) + ((255,) if alpha else ())
    return [[px] * width for _ in range(height)]


# Packager ---------------------------------------------------------------------------------------------------------

@unittest.skipUnless(sys.platform == "darwin" and all(shutil.which(t) for t in ("cc", "codesign", "plutil", "ditto", "zip",
                                                                                "unzip", "shasum")),
                     "needs macOS with the Command Line Tools (cc, codesign, plutil, ditto, zip, shasum)")
class PackageUnsignedTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = Path(tempfile.mkdtemp(prefix="goose-ipa-test-")).resolve()
        source = cls.tmp / "stub.c"
        source.write_text("int main(void) { return 0; }\n", encoding="utf-8")
        cls.binary = cls.tmp / "stub"
        subprocess.run(["cc", "-o", str(cls.binary), str(source)], check=True)

    @classmethod
    def tearDownClass(cls) -> None:
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def bundle(self, root: Path, name: str, identifier: str) -> None:
        root.mkdir(parents=True)
        shutil.copy2(self.binary, root / name)
        info = root / "Info.plist"
        subprocess.run(["plutil", "-create", "xml1", str(info)], check=True)
        for key, value in (("CFBundleExecutable", name), ("CFBundleIdentifier", identifier),
                           ("CFBundlePackageType", "APPL"), ("AppGroupIdentifier", GROUP)):
            subprocess.run(["plutil", "-insert", key, "-string", value, str(info)], check=True)

    def app(self, name: str, appex: bool = True) -> Path:
        app = self.tmp / name / "GooseiOS.app"
        self.bundle(app, "GooseiOS", "io.github.creasybear.goose")
        if appex:
            self.bundle(app / "PlugIns" / "GooseiOSWidgets.appex", "GooseiOSWidgets", "io.github.creasybear.goose.widgets")
        return app

    def package(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(["bash", str(PACKAGE), *args], capture_output=True, text=True, cwd=str(self.tmp))

    @staticmethod
    def tree_digest(root: Path) -> str:
        h = hashlib.sha256()
        for p in sorted(root.rglob("*")):
            h.update(p.relative_to(root).as_posix().encode())
            if p.is_file():
                h.update(p.read_bytes())
        return h.hexdigest()

    def test_from_app_writes_a_verified_ipa_and_leaves_the_input_alone(self) -> None:
        app, out = self.app("ok"), self.tmp / "out-ok"
        before = self.tree_digest(app)
        run = self.package("--version", "1.2.3", "--from-app", str(app), str(out))
        self.assertEqual(run.returncode, 0, run.stderr + run.stdout)
        ipa = out / "goose-1.2.3-ios-unsigned.ipa"
        self.assertEqual(sorted(p.name for p in out.iterdir()), ["SHA256SUMS.txt", ipa.name])
        self.assertEqual((out / "SHA256SUMS.txt").read_text(encoding="utf-8"),
                         f"{hashlib.sha256(ipa.read_bytes()).hexdigest()}  {ipa.name}\n")
        check = subprocess.run(["shasum", "-a", "256", "-c", "SHA256SUMS.txt"], cwd=str(out), capture_output=True, text=True)
        self.assertEqual(check.returncode, 0, check.stdout + check.stderr)
        with zipfile.ZipFile(ipa) as z:
            names = set(z.namelist())
            self.assertTrue(all(n == "Payload/" or n.startswith("Payload/GooseiOS.app/") for n in names), names)
            for member in ("Payload/GooseiOS.app/Info.plist", "Payload/GooseiOS.app/GooseiOS",
                           "Payload/GooseiOS.app/_CodeSignature/CodeResources",
                           "Payload/GooseiOS.app/PlugIns/GooseiOSWidgets.appex/Info.plist",
                           "Payload/GooseiOS.app/PlugIns/GooseiOSWidgets.appex/GooseiOSWidgets"):
                self.assertIn(member, names)
            unpacked = self.tmp / "unpacked"
            z.extractall(unpacked)
        # The staged copy carries the sideload entitlement template; the caller's bundle is byte-for-byte unchanged.
        staged = unpacked / "Payload" / "GooseiOS.app"
        (staged / "GooseiOS").chmod(0o755)
        (staged / "PlugIns" / "GooseiOSWidgets.appex" / "GooseiOSWidgets").chmod(0o755)
        ents = subprocess.run(["codesign", "-d", "--entitlements", ":-", str(staged)], capture_output=True, text=True)
        self.assertIn(GROUP, ents.stdout)
        self.assertEqual(self.tree_digest(app), before)

    def test_version_defaults_to_the_xcconfig_marketing_version(self) -> None:
        xcconfig = (REPO / "ios" / "Config" / "Goose.xcconfig").read_text(encoding="utf-8")
        version = re.search(r"^\s*MARKETING_VERSION\s*=\s*(\S+)", xcconfig, re.M).group(1)
        out = self.tmp / "out-default"
        run = self.package("--from-app", str(self.app("default")), str(out))
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertTrue((out / f"goose-{version}-ios-unsigned.ipa").is_file())

    def test_missing_widget_extension_fails_and_writes_nothing(self) -> None:
        out = self.tmp / "out-noappex"
        run = self.package("--version", "1.2.3", "--from-app", str(self.app("noappex", appex=False)), str(out))
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("GooseiOSWidgets.appex missing", run.stderr)
        self.assertEqual(list(out.glob("*")) if out.exists() else [], [])

    def test_debug_get_task_allow_entitlement_is_refused(self) -> None:
        """IOS5: an app signed with get-task-allow=true (Debug build) is refused and writes no IPA."""
        app = self.app("debug-ent")
        ent = self.tmp / "debug.entitlements"
        ent.write_text(
            '<?xml version="1.0" encoding="UTF-8"?>\n'
            '<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">\n'
            '<plist version="1.0"><dict><key>get-task-allow</key><true/></dict></plist>\n',
            encoding="utf-8",
        )
        subprocess.run(["codesign", "--force", "--sign", "-", "--entitlements", str(ent), str(app)], check=True)
        out = self.tmp / "out-debug-ent"
        run = self.package("--version", "1.2.3", "--from-app", str(app), str(out))
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("get-task-allow", run.stderr)
        self.assertEqual(list(out.glob("*.ipa")) if out.exists() else [], [])

    def test_bad_version_or_build_number_fails(self) -> None:
        app = self.app("badversion")
        for args in (("--version", "1.2"), ("--version", "1.2.3-beta"), ("--version", "1.2.3", "--build-number", "0")):
            with self.subTest(args=args):
                run = self.package(*args, "--from-app", str(app), str(self.tmp / "out-bad"))
                self.assertNotEqual(run.returncode, 0)
                self.assertFalse(list((self.tmp / "out-bad").glob("*.ipa")) if (self.tmp / "out-bad").exists() else [])


# PNG decoder and the dark-void check --------------------------------------------------------------------------------

class DarkVoidTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="goose-shots-test-"))

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def verify(self, root: Path) -> int:
        with open(os.devnull, "w") as sink:
            stdout, stderr = sys.stdout, sys.stderr
            sys.stdout = sys.stderr = sink
            try:
                return shots.verify_dark_void(root)
            finally:
                sys.stdout, sys.stderr = stdout, stderr

    def test_decoder_round_trips_every_filter_type_in_rgb_and_rgba(self) -> None:
        pixels = [[((x * 37 + y * 11) % 256, (x * 5 + y * 83) % 256, (x * y * 7) % 256, (x + 3 * y) % 256)
                   for x in range(9)] for y in range(10)]
        for channels in (3, 4):
            for kind in range(5):
                with self.subTest(channels=channels, filter=kind):
                    path = self.tmp / f"f{kind}-{channels}.png"
                    write_png(path, pixels, channels, (kind,))
                    width, height, got_channels, rows = shots.read_png(path)
                    self.assertEqual((width, height, got_channels), (9, 10, channels))
                    self.assertEqual([bytes(r) for r in rows],
                                     [bytes(v for px in row for v in px[:channels]) for row in pixels])
            mixed = self.tmp / f"mixed-{channels}.png"
            write_png(mixed, pixels, channels, (0, 1, 2, 3, 4))
            self.assertEqual(bytes(shots.read_png(mixed)[3][7]), bytes(v for px in pixels[7] for v in px[:channels]))

    def test_void_and_pure_oled_grounds_pass(self) -> None:
        for rgb in ("030406", "000000", "040507", "020305"):
            for alpha in (False, True):
                for filters in ((0,), (1,)):
                    with self.subTest(rgb=rgb, alpha=alpha, filters=filters):
                        root = self.tmp / f"pass-{rgb}-{alpha}-{filters[0]}"
                        root.mkdir()
                        write_png(root / "01-today-L.png", solid(rgb, alpha=alpha), 4 if alpha else 3, filters)
                        self.assertEqual(self.verify(root), 0)

    def test_washed_out_or_light_grounds_fail(self) -> None:
        for rgb in ("20242C", "FFFFFF", "050406", "030606", "030408"):
            for alpha in (False, True):
                with self.subTest(rgb=rgb, alpha=alpha):
                    root = self.tmp / f"fail-{rgb}-{alpha}"
                    root.mkdir()
                    write_png(root / "03-doses-AX3.png", solid(rgb, alpha=alpha), 4 if alpha else 3, (1,))
                    self.assertEqual(self.verify(root), 1)

    def test_both_sample_points_are_checked(self) -> None:
        for point in ((2, 2), (4, 40 // 8)):
            with self.subTest(point=point):
                root = self.tmp / f"point-{point[0]}-{point[1]}"
                (root / "nested").mkdir(parents=True)
                write_png(root / "01-today.png", solid("030406"), 3)
                pixels = solid("030406")
                pixels[point[1]] = list(pixels[point[1]])
                pixels[point[1]][point[0]] = (0x20, 0x24, 0x2C)
                write_png(root / "nested" / "05-food-L.png", pixels, 3, (4,))
                self.assertEqual(self.verify(root), 1)
        self.assertEqual(shots.sample_points(1170, 2532), [(2, 2), (4, 316)])

    def test_metal_renders_are_not_screenshots_and_an_empty_folder_fails(self) -> None:
        write_png(self.tmp / "metal-goose-field-4096.png", solid("FFFFFF", alpha=True), 4)
        self.assertEqual(self.verify(self.tmp), 1)  # nothing but a Metal render: no screenshots at all
        write_png(self.tmp / "07-more-L.png", solid("030406", alpha=True), 4)
        self.assertEqual(self.verify(self.tmp), 0)

    def test_only_the_metal_render_and_the_pond_skip_the_strict_void(self) -> None:
        """N2 / n3: exact prefixes. The pond's sky has stars; a UI shot that merely says "metal" is still checked."""
        write_png(self.tmp / "01-today-L.png", solid("030406"), 3)
        for skipped in ("metal-goose-field-4096.png", "02-pocket-pond-L.png", "02-pocket-pond-AX3.png", "02-pocket-pond.png"):
            write_png(self.tmp / skipped, solid("FFFFFF"), 3)
        self.assertEqual([p.name for p in shots.screenshots(self.tmp)], ["01-today-L.png"])
        self.assertEqual(self.verify(self.tmp), 0)
        for checked in ("05-metal-ui-L.png", "03-doses-pocket-pond-L.png", "08-today-scrub-AX3.png"):
            with self.subTest(checked=checked):
                write_png(self.tmp / checked, solid("20242C"), 3)
                self.assertIn(checked, [p.name for p in shots.screenshots(self.tmp)])
                self.assertEqual(self.verify(self.tmp), 1)
                (self.tmp / checked).unlink()

    def test_unsupported_or_broken_pngs_fail_and_name_the_file(self) -> None:
        """n2: every decode failure (not a PNG, corrupt zlib, truncated, 16-bit) names the exact file."""
        good = self.tmp / "good.png"
        write_png(good, solid("030406"), 3)
        data = good.read_bytes()
        idat = data.index(b"IDAT") + 4
        cases = {
            "01-today.png": b"not a png at all",
            "03-doses-L.png": data[:idat] + b"\x00\xff\x00\xff" + data[idat + 4:],  # corrupt zlib stream
            "05-food-L.png": data[:idat + 6],  # truncated inside IDAT
            "06-trends-L.png": data[:24] + bytes([16]) + data[25:],  # bit depth 16
        }
        good.unlink()
        for name, body in cases.items():
            with self.subTest(name=name):
                path = self.tmp / name
                path.write_bytes(body)
                problems = shots.dark_void_problems(path)
                self.assertEqual(len(problems), 1, problems)
                self.assertIn(str(path), problems[0])
                self.assertEqual(self.verify(self.tmp), 1)
                path.unlink()

    def test_extract_requires_a_png_unless_allow_empty(self) -> None:
        """The walkthrough's extraction still fails with no screenshot; the unit run's (`--allow-empty`) passes with
        none. A missing result bundle (the test run never wrote one) fails either way."""
        bundle = self.tmp / "unit.xcresult"
        bundle.mkdir()

        def no_attachments(cmd, **kwargs):  # what `xcresulttool export attachments` leaves for a run with none
            out = Path(cmd[cmd.index("--output-path") + 1])
            (out / "manifest.json").write_text("[]", encoding="utf-8")
            return subprocess.CompletedProcess(cmd, 0)

        real = shots.subprocess.run
        shots.subprocess.run = no_attachments
        try:
            self.assertEqual(shots.extract(bundle, self.tmp / "a"), 1)
            self.assertEqual(shots.extract(bundle, self.tmp / "b", allow_empty=True), 0)
            self.assertEqual(shots.main(["--extract-xcresult", str(bundle), "--out-dir", str(self.tmp / "c")]), 1)
            self.assertEqual(shots.main(["--extract-xcresult", str(bundle), "--out-dir", str(self.tmp / "d"),
                                         "--allow-empty"]), 0)
        finally:
            shots.subprocess.run = real
        self.assertEqual(shots.extract(self.tmp / "missing.xcresult", self.tmp / "e", allow_empty=True), 1)

    def test_attachment_names_drop_the_exporter_tail(self) -> None:
        cases = {
            "01-today-L_0_8C2A41E5-0F3B-4C1A-9D3E-2B7F6A1C0D9E.png": "01-today-L.png",
            "metal-goose-field-4096_1_A1B2C3D4-E5F6-4A1B-8C2D-3E4F5A6B7C8D.png": "metal-goose-field-4096.png",
            "09 trends scrub.png": "09-trends-scrub.png",
        }
        for name, want in cases.items():
            with self.subTest(name=name):
                self.assertEqual(shots.attachment_name({"suggestedHumanReadableName": name, "exportedFileName": "x"}), want)
        self.assertEqual(shots.attachment_name({"exportedFileName": "ABC.png"}), "ABC.png")


# ios.yml --------------------------------------------------------------------------------------------------------------

def run_blocks(text: str) -> list:
    """(line, script) of every `run:` in a workflow: a one-line value, or a `|` / `>-` block dedented (a folded block
    joined with spaces)."""
    lines, out = text.split("\n"), []
    for i, line in enumerate(lines):
        m = re.match(r"^(\s*)(?:-\s+)?run:\s*(.*)$", line)
        if not m:
            continue
        indent, value = len(m.group(1)), m.group(2).strip()
        if value[:1] not in ("|", ">"):
            out.append((i + 1, value))
            continue
        body = []
        for nxt in lines[i + 1:]:
            if nxt.strip() and len(nxt) - len(nxt.lstrip()) <= indent:
                break
            body.append(nxt)
        while body and not body[-1].strip():
            body.pop()
        cut = min((len(b) - len(b.lstrip()) for b in body if b.strip()), default=0)
        body = [b[cut:] for b in body]
        out.append((i + 1, " ".join(b.strip() for b in body) if value.startswith(">") else "\n".join(body)))
    return out


class IosWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.text = WORKFLOW.read_text(encoding="utf-8")

    def test_parses_as_yaml_with_one_manual_trigger(self) -> None:
        self.assertNotIn("\t", self.text)
        ruby = shutil.which("ruby")
        if not ruby:
            self.skipTest("no YAML parser in the standard library and no ruby on this host")
        run = subprocess.run([ruby, "-ryaml", "-rjson", "-e", "puts JSON.generate(YAML.load_file(ARGV[0]))", str(WORKFLOW)],
                             capture_output=True, text=True)
        self.assertEqual(run.returncode, 0, run.stderr)
        doc = json.loads(run.stdout)
        on = doc.get("on") or doc.get("true")  # YAML 1.1 reads the bare key `on` as true
        self.assertEqual(list(on), ["workflow_dispatch"])
        device = on["workflow_dispatch"]["inputs"]["simulator_device"]
        self.assertEqual((device["type"], device["default"], device["required"]), ("string", "iPhone 16", False))
        self.assertEqual(doc["permissions"], {"contents": "read"})
        self.assertEqual(list(doc["jobs"]), ["ios"])
        job = doc["jobs"]["ios"]
        self.assertEqual((job["runs-on"], job["timeout-minutes"]), ("macos-26", 60))
        self.assertEqual(doc["env"]["XCODE_APP"], "/Applications/Xcode_26.0.app")

    def test_no_automatic_trigger(self) -> None:
        self.assertIn("# Manual dispatch only until owner approves automatic PR CI minutes on macos-26.\non:\n"
                      "  workflow_dispatch:\n", self.text)
        for trigger in ("push", "pull_request", "pull_request_target", "schedule", "workflow_run", "repository_dispatch",
                        "workflow_call", "merge_group", "release", "issue_comment"):
            self.assertIsNone(re.search(rf"^\s*{trigger}\s*:", self.text, re.M), trigger)

    def test_actions_are_pinned_to_the_release_workflow_shas(self) -> None:
        pins = dict(re.findall(r"uses:\s*(actions/[\w-]+@[0-9a-f]{40})\s*(#\s*v[\d.]+)", RELEASE_WORKFLOW.read_text("utf-8")))
        uses = re.findall(r"^\s*-?\s*uses:\s*(\S+)(.*)$", self.text, re.M)
        self.assertEqual(sorted(ref.split("@")[0] for ref, _ in uses), ["actions/checkout", "actions/upload-artifact"])
        for ref, comment in uses:
            self.assertRegex(ref, r"^[\w.-]+/[\w./-]+@[0-9a-f]{40}$")
            self.assertEqual(comment.strip(), pins[ref], ref)
        self.assertIn("persist-credentials: false", self.text)

    def test_shell_blocks_parse_and_never_expand_an_expression(self) -> None:
        blocks = run_blocks(self.text)
        self.assertGreaterEqual(len(blocks), 8)
        for line, script in blocks:
            with self.subTest(line=line):
                self.assertNotIn("${{", script)
                check = subprocess.run(["bash", "-n"], input=script, capture_output=True, text=True)
                self.assertEqual(check.returncode, 0, check.stderr)
        for line in self.text.split("\n"):
            if "${{" in line:
                self.assertRegex(line.strip(), r"^(?:[A-Z_]+|name|if):\s", line)

    def test_every_gate_runs_through_the_shared_scripts(self) -> None:
        scripts = "\n".join(s for _, s in run_blocks(self.text))
        for needle in ('sudo xcode-select -s "$XCODE_APP"', "xcodebuild -version && swift --version",
                       "xcodegen generate --spec GooseiOS.yml",
                       "(cd core && swift test)",
                       "(cd core/NoopLocalAccess && swift test)",
                       "-resultBundlePath out/unit.xcresult",
                       "scripts/extract_xcresult_shots.py --extract-xcresult out/unit.xcresult --out-dir out/unit --allow-empty",
                       "scripts/ios_screenshots.sh", "scripts/ios_package_unsigned.sh",
                       "python3 scripts/release_hygiene.py --repo-root .", "python3 scripts/update_altstore_source.py --check"):
            self.assertIn(needle, scripts)
        self.assertRegex(self.text, r"path: out/\n")

    def test_the_unit_step_needs_no_png_and_still_fails_on_a_failing_test(self) -> None:
        """P1-3: no test attaches a PNG since the Metal field render was deleted, so the unit step requires none; a
        failing test still fails `xcodebuild test`, which runs first under `set -e`. Nothing compiles Metal any more
        (no `.metal` source in the tree), so neither workflow installs the Metal toolchain."""
        step = next(s for _, s in run_blocks(self.text) if "xcodebuild test " in s)
        self.assertTrue(step.startswith("set -euo pipefail\n"), step)
        self.assertLess(step.index("xcodebuild test "), step.index("--extract-xcresult"))
        self.assertIn("--allow-empty", step)
        self.assertNotIn("test -f", step)
        for text in (self.text, RELEASE_WORKFLOW.read_text("utf-8")):
            self.assertNotIn("MetalToolchain", text)
            self.assertNotIn("metal-goose-field", text)
            self.assertNotIn("GooseField.metal", text)
        tracked = subprocess.run(["git", "-C", str(REPO), "ls-files", "*.metal"], capture_output=True, text=True)
        if tracked.returncode == 0:
            self.assertEqual(tracked.stdout.strip(), "", "a .metal source would need the Metal toolchain back")

    def test_unit_run_and_screenshots_share_one_resolved_simulator(self) -> None:
        scripts = "\n".join(s for _, s in run_blocks(self.text))
        self.assertIn('SIM_UDID=$(scripts/ios_screenshots.sh --device "$SIMULATOR_DEVICE" --resolve-udid)', scripts)
        self.assertIn('echo "SIM_UDID=$SIM_UDID" >> "$GITHUB_ENV"', scripts)
        self.assertIn('-destination "platform=iOS Simulator,id=$SIM_UDID"', scripts)
        self.assertIn('scripts/ios_screenshots.sh --udid "$SIM_UDID"', scripts)
        self.assertNotIn("name=$SIMULATOR_DEVICE", self.text)
        self.assertLess(self.text.index("--resolve-udid"), self.text.index("xcodebuild test "))

    def test_release_only_ipa_packaging_and_simulator_tests(self) -> None:
        self.assertIsNone(re.search(r"-configuration[\s=]+[\"']?debug", self.text, re.I))
        package = PACKAGE.read_text(encoding="utf-8")
        self.assertIsNone(re.search(r"-configuration[\s=]+[\"']?debug", package, re.I))
        self.assertRegex(package, r"xcodebuild -project [^\n]* -scheme GooseiOS -configuration Release")
        self.assertIn("assert_no_get_task_allow", package)


class ScriptsTest(unittest.TestCase):
    def test_scripts_are_strict_executable_and_parse(self) -> None:
        for script in (PACKAGE, SCREENSHOTS):
            with self.subTest(script=script.name):
                text = script.read_text(encoding="utf-8")
                self.assertTrue(text.startswith("#!/usr/bin/env bash\n"))
                self.assertIn("\nset -euo pipefail\n", text)
                self.assertTrue(os.access(script, os.X_OK))
                self.assertEqual(subprocess.run(["bash", "-n", str(script)]).returncode, 0)
        self.assertTrue(os.access(EXTRACT, os.X_OK))

    def test_screenshot_runner_covers_both_sizes_and_verifies_the_void(self) -> None:
        text = SCREENSHOTS.read_text(encoding="utf-8")
        for needle in ("L:UICTContentSizeCategoryL", "AX3:UICTContentSizeCategoryAccessibilityXL",
                       "TEST_RUNNER_GOOSE_SHOT_SUFFIX", "TEST_RUNNER_GOOSE_CONTENT_SIZE",
                       "-only-testing:GooseiOSUITests/GooseDemoWalkthroughUITests", "appearance dark",
                       "--verify-dark-void"):
            self.assertIn(needle, text)
        # F1: AX3 is Accessibility XL (`.accessibility3`, the app's clamp); `…ExtraExtraExtraLarge` is no iOS category.
        self.assertNotIn("ExtraExtraExtraLarge", text)
        self.assertEqual(re.findall(r'"(\w+):(UICTContentSizeCategory\w+)"', text),
                         [("L", "UICTContentSizeCategoryL"), ("AX3", "UICTContentSizeCategoryAccessibilityXL")])
        # A Simulator build for testing and test runs only: no IPA, no Release/Debug choice to make here.
        self.assertEqual(sorted(set(re.findall(r"xcodebuild ([a-z-]+) -project", text))),
                         ["build-for-testing", "test-without-building"])
        ui = (REPO / "ios" / "GooseiOSUITests" / "GooseDemoWalkthroughUITests.swift").read_text(encoding="utf-8")
        for needle in ('"GOOSE_SHOT_SUFFIX"', '"GOOSE_CONTENT_SIZE"', '"-UIPreferredContentSizeCategoryName"',
                       "func testScrubbersInsideScrollViewsTrackHorizontally()", '"08-doses-scrub"', '"09-trends-scrub"',
                       'tallestElement("doses.river", minHeight: 150)', 'tallestElement("food.flux", minHeight: 148)',
                       ".allElementsBoundByIndex",
                       "app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.4))"):
            self.assertIn(needle, ui)
        # F4 / N5: every pan is slow and held (no fling), pans and scrubs start on the gesture layer (dy 0.65), and no
        # pan starts at dy 0.15 of a target, which can sit in the status-bar band after the page scrolls.
        presses = ui.count(".press(forDuration:")
        self.assertGreaterEqual(presses, 5)
        held = len(re.findall(r"withVelocity: \.slow, thenHoldForDuration: 0\.(?:3|15)\)", ui))
        self.assertEqual(held, presses)
        self.assertNotIn("dy: 0.15", ui)
        self.assertEqual(ui.count("dy: 0.65"), 3)

    def resolve(self, device: str, devices: dict, xcrun_body: str = "") -> subprocess.CompletedProcess:
        """`--resolve-udid` against a fake `xcrun simctl list devices available -j` (or a fake `xcrun_body`)."""
        with tempfile.TemporaryDirectory() as tmp:
            listing = Path(tmp) / "devices.json"
            listing.write_text(json.dumps({"devices": devices}), encoding="utf-8")
            xcrun = Path(tmp) / "xcrun"
            xcrun.write_text("#!/bin/sh\n" + (xcrun_body or f"cat '{listing}'\n"), encoding="utf-8")
            xcrun.chmod(0o755)
            env = {**os.environ, "PATH": f"{tmp}{os.pathsep}{os.environ['PATH']}"}
            return subprocess.run(["bash", str(SCREENSHOTS), "--device", device, "--resolve-udid"],
                                  capture_output=True, text=True, env=env)

    def test_simulator_resolution_prefers_the_newest_runtime(self) -> None:
        """N3: one Simulator for the unit run and the screenshots: the requested model on the newest iOS runtime, else
        that runtime's first iPhone, never an older runtime's exact match."""
        def dev(name: str, udid: str, ok: bool = True) -> dict:
            return {"name": name, "udid": udid, "isAvailable": ok}
        devices = {
            "com.apple.CoreSimulator.SimRuntime.iOS-18-6": [dev("iPhone 16", "OLD-16")],
            "com.apple.CoreSimulator.SimRuntime.iOS-26-0": [dev("iPad Pro 13-inch (M4)", "IPAD"), dev("iPhone 17", "NEW-17"),
                                                            dev("iPhone 16e", "NEW-16E"), dev("iPhone 16", "GONE", ok=False)],
            "com.apple.CoreSimulator.SimRuntime.watchOS-26-0": [dev("iPhone 16", "WATCH")],
        }
        self.assertEqual(self.resolve("iPhone 16", devices).stdout.strip(), "NEW-17")
        self.assertEqual(self.resolve("iPhone 16e", devices).stdout.strip(), "NEW-16E")
        devices["com.apple.CoreSimulator.SimRuntime.iOS-26-0"].append(dev("iPhone 16", "NEW-16"))
        self.assertEqual(self.resolve("iPhone 16", devices).stdout.strip(), "NEW-16")
        # A newest runtime with no iPhone falls back to the next runtime down; no iPhone anywhere fails.
        devices["com.apple.CoreSimulator.SimRuntime.iOS-27-0"] = [dev("iPad mini", "IPAD2")]
        self.assertEqual(self.resolve("iPhone 16", devices).stdout.strip(), "NEW-16")
        run = self.resolve("iPhone 16", {"com.apple.CoreSimulator.SimRuntime.iOS-26-0": [dev("iPad mini", "IPAD3")]})
        self.assertNotEqual(run.returncode, 0)
        self.assertEqual(run.stdout, "")

    def test_device_specific_runtime_is_its_ios_version_and_loses_a_tie(self) -> None:
        # Xcode 27.2 lists iOS-27-2-iPhone19-4 (one device) next to the generic iOS-27-2; its trailing "4" is no patch.
        dev = lambda name, udid: {"name": name, "udid": udid, "isAvailable": True}
        devices = {
            "com.apple.CoreSimulator.SimRuntime.iOS-27-2": [dev("iPhone 18 Pro", "GEN-18P"), dev("iPhone 17", "GEN-17")],
            "com.apple.CoreSimulator.SimRuntime.iOS-27-2-iPhone19-4": [dev("iPhone Duo", "DUO")],
        }
        self.assertEqual(self.resolve("iPhone 17", devices).stdout.strip(), "GEN-17")
        self.assertEqual(self.resolve("iPhone 16", devices).stdout.strip(), "GEN-18P")
        self.assertEqual(self.resolve("iPhone Duo", devices).stdout.strip(), "DUO")
        devices["com.apple.CoreSimulator.SimRuntime.iOS-27-3"] = [dev("iPhone 17", "NEW-17")]
        self.assertEqual(self.resolve("iPhone Duo", devices).stdout.strip(), "NEW-17")

    def test_failing_simctl_dies_with_a_message_not_a_traceback(self) -> None:
        """n6: `xcrun` exiting 3, or printing no JSON, is a clean rc 1 with a `die` line."""
        for body, message in (("echo 'simctl: boom' >&2\nexit 3\n", "ios_screenshots: ERROR: xcrun simctl list failed"),
                              ("echo 'not json'\n", "ios_screenshots: ERROR: xcrun simctl list returned no device listing")):
            with self.subTest(body=body):
                run = self.resolve("iPhone 16", {}, xcrun_body=body)
                self.assertEqual(run.returncode, 1)
                self.assertIn(message, run.stderr)
                self.assertEqual(run.stdout, "")
                for noise in ("Traceback", "JSONDecodeError"):
                    self.assertNotIn(noise, run.stderr)

    def test_fallback_warns_on_stderr_and_prints_only_the_udid(self) -> None:
        """N6: a missing model, or a non-iPhone request, says which device is used instead; stdout is the UDID alone."""
        devices = {"com.apple.CoreSimulator.SimRuntime.iOS-26-0": [
            {"name": "iPad Pro 13-inch (M4)", "udid": "IPAD", "isAvailable": True},
            {"name": "iPhone 17", "udid": "NEW-17", "isAvailable": True}]}
        for device in ("iPhone 16", "iPad Pro 13-inch (M4)"):
            with self.subTest(device=device):
                run = self.resolve(device, devices)
                self.assertEqual(run.returncode, 0, run.stderr)
                self.assertEqual(run.stdout, "NEW-17\n")
                self.assertIn(f"WARNING: no available '{device}' on iOS-26-0", run.stderr)
                self.assertIn("using 'iPhone 17' (NEW-17)", run.stderr)
        self.assertIn("(only iPhones are used)", self.resolve("iPad Pro 13-inch (M4)", devices).stderr)
        exact = self.resolve("iPhone 17", devices)
        self.assertEqual((exact.stdout, exact.stderr), ("NEW-17\n", ""))

    def test_help_exits_zero(self) -> None:
        for cmd in (["bash", str(PACKAGE), "--help"], ["bash", str(SCREENSHOTS), "--help"],
                    [sys.executable, str(EXTRACT), "--help"]):
            with self.subTest(cmd=cmd[-2]):
                self.assertEqual(subprocess.run(cmd, capture_output=True).returncode, 0)


if __name__ == "__main__":
    unittest.main()
