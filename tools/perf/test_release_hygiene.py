#!/usr/bin/env python3
"""Focused unit tests for `scripts/release_hygiene.py` (privacy, binary, archive, and exemption contracts).

Leak strings are assembled at runtime so this test file itself passes `release_hygiene.py` when scanned.
"""

from __future__ import annotations

import gzip
import hashlib
import importlib.util
import io
import json
import shutil
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
SCRIPT = REPO / "scripts" / "release_hygiene.py"


def _load(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


hygiene = _load("release_hygiene", SCRIPT)

HOME_LEAK = "/" + "Us" + "ers/" + "someone/Private/export.sqlite"
LINUX_LEAK = "/" + "hom" + "e/alice/src/secret.c"
PRIV_KEY = "-----BEGIN EC " + "PRIVATE KEY-----"
OWNER_NAME = "Zebra" + "corn Quill"


def _write_zip(path: Path, entries: dict) -> None:
    with zipfile.ZipFile(path, "w") as z:
        for name, body in entries.items():
            z.writestr(name, body)


class ReleaseHygieneTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="goose-hygiene-test-")).resolve()
        self.deny = self.tmp / "deny.txt"
        self.deny.write_text("# test owner term\nzebracorn[ -]?quill\n", encoding="utf-8")

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _patterns(self, *, use_deny: bool = True):
        patterns, _ = hygiene.build_patterns(
            deny_file=self.deny if use_deny else None,
            allow_neutral=True,
        )
        return patterns

    def _make_assets(self, *, apk_entries: dict | None = None, ipa_entries: dict | None = None) -> Path:
        d = self.tmp / "assets"
        shutil.rmtree(d, ignore_errors=True)
        d.mkdir()
        _write_zip(d / "goose-0.3.0-android.apk", apk_entries or {
            "AndroidManifest.xml": b"\0synthetic",
            "classes.dex": b"dex\n035\0",
        })
        _write_zip(d / "goose-0.3.0-ios-unsigned.ipa", ipa_entries or {
            "Payload/GooseiOS.app/Info.plist": "<plist/>",
            "Payload/GooseiOS.app/GooseiOS": b"\xcf\xfa\xed\xfe\0\0__TEXT\0",
            "Payload/GooseiOS.app/PlugIns/GooseiOSWidgets.appex/Info.plist": "<plist/>",
        })
        (d / "gate_receipt.json").write_text(json.dumps({"overall_status": "PASS"}) + "\n", encoding="utf-8")
        return d

    def test_repo_root_passes_hygiene(self) -> None:
        self.assertEqual(hygiene.main(["--repo-root", str(REPO)]), 0)

    def test_neutral_env_refused_without_identity_or_deny_file(self) -> None:
        empty_id = self.tmp / "id.txt"
        empty_deny = self.tmp / "empty.txt"
        empty_id.write_text("name\tdemo\nhome\trunner\n", encoding="utf-8")
        empty_deny.write_text("", encoding="utf-8")
        with self.assertRaises(ValueError) as ctx:
            hygiene.build_patterns(identity_file=empty_id, deny_file=empty_deny, allow_neutral=False)
        self.assertIn("NEUTRAL ENVIRONMENT", str(ctx.exception))

    def test_scanner_catches_home_paths_secrets_emails_and_owner_terms(self) -> None:
        scanner = hygiene.HygieneScanner("tree", self._patterns())
        scanner.scan_bytes("docs/a.md", "docs/a.md", f"path {HOME_LEAK}\n".encode())
        scanner.scan_bytes("docs/b.md", "docs/b.md", f"linux {LINUX_LEAK}\n".encode())
        scanner.scan_bytes("docs/c.md", "docs/c.md", f"{PRIV_KEY}\n".encode())
        scanner.scan_bytes("docs/d.md", "docs/d.md", ("mail alice@" + "gmail.com\n").encode())
        scanner.scan_bytes("docs/e.md", "docs/e.md", f"author {OWNER_NAME}\n".encode())
        joined = "\n".join(scanner.failures)
        self.assertIn("docs/a.md:1: home path", joined)
        self.assertIn("docs/b.md:1: home path", joined)
        self.assertIn("docs/c.md:1: secret", joined)
        self.assertIn("docs/d.md:1: personal email", joined)
        self.assertIn("docs/e.md:1: owner identity", joined)

    def test_text_exemption_matches_only_literal_example_path(self) -> None:
        rel = "core/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/DatabasePathResolverTests.swift"
        scanner = hygiene.HygieneScanner("tree", self._patterns())
        scanner.scan_bytes(rel, rel, ('let p = "/' + 'Users/example/db.sqlite"\n').encode())
        self.assertEqual(scanner.failures, [])
        scanner.scan_bytes(rel, rel, ('let q = "/' + 'Users/OtherPerson/db.sqlite"\n').encode())
        self.assertEqual(len(scanner.failures), 1)
        self.assertIn("OtherPerson", scanner.failures[0])

    def test_forbidden_files_and_compressed_magic_fail(self) -> None:
        fake_root = self.tmp / "tree"
        fake_root.mkdir()
        # Create minimal binary exempt files so only injected failures trigger
        for rel in hygiene.BINARY_EXEMPT:
            p = fake_root / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(b"ok")
        # Create minimal text-exempt matches
        p_ex1 = fake_root / "core/NoopLocalAccess/Tests/t.swift"
        p_ex1.parent.mkdir(parents=True, exist_ok=True)
        p_ex1.write_text('"/' + 'Users/example/x"\n', encoding="utf-8")
        p_ex2 = fake_root / "core/StrandImport/Tests/t.swift"
        p_ex2.parent.mkdir(parents=True, exist_ok=True)
        p_ex2.write_text("my_whoop_" + "data_2026_01_01/a.csv\n", encoding="utf-8")

        (fake_root / "signing.mobileprovision").write_bytes(b"prov")
        (fake_root / "keystore.jks").write_bytes(b"jks")
        (fake_root / "sneaky.dat").write_bytes(gzip.compress(b"hello"))

        files = sorted(p for p in fake_root.rglob("*") if p.is_file())
        rels = [p.relative_to(fake_root).as_posix() for p in files]
        scanner = hygiene.HygieneScanner("tree", self._patterns())
        hygiene._check_binaries_symlinks_and_leaks(scanner, fake_root, files, rels, strict_layout=False)
        joined = "\n".join(scanner.failures)
        self.assertIn("signing.mobileprovision", joined)
        self.assertIn("keystore.jks", joined)
        self.assertIn("gzip compressed stream", joined)

    def test_clean_assets_pass_and_stage_checksums(self) -> None:
        src = self._make_assets()
        stage = self.tmp / "staged"
        failures, count, version = hygiene.scan_assets(src, self._patterns(), stage=stage, sha="deadbeef")
        self.assertEqual(failures, [])
        self.assertEqual(count, 3)
        self.assertEqual(version, "0.3.0")
        sums = (stage / "SHA256SUMS.txt").read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(sums), 3)
        for line in sums:
            digest, name = line.split("  ")
            self.assertEqual(digest, hashlib.sha256((stage / name).read_bytes()).hexdigest())

    def test_asset_structural_and_binary_leaks_fail(self) -> None:
        # Missing AndroidManifest.xml
        src = self._make_assets(apk_entries={"classes.dex": b"dex\n035\0"})
        failures, _, _ = hygiene.scan_assets(src, self._patterns())
        self.assertTrue(any("has no AndroidManifest.xml" in f for f in failures), failures)

        # Missing widget extension
        src = self._make_assets(ipa_entries={
            "Payload/GooseiOS.app/Info.plist": "<plist/>",
            "Payload/GooseiOS.app/GooseiOS": b"\xcf\xfa\xed\xfe\0\0",
        })
        failures, _, _ = hygiene.scan_assets(src, self._patterns())
        self.assertTrue(any("lost PlugIns/GooseiOSWidgets.appex" in f for f in failures), failures)

        # Provisioning profile inside unsigned IPA
        src = self._make_assets(ipa_entries={
            "Payload/GooseiOS.app/Info.plist": "<plist/>",
            "Payload/GooseiOS.app/embedded.mobileprovision": b"profile",
            "Payload/GooseiOS.app/PlugIns/GooseiOSWidgets.appex/Info.plist": "<plist/>",
        })
        failures, _, _ = hygiene.scan_assets(src, self._patterns())
        self.assertTrue(any("provisioning profile" in f for f in failures), failures)

        # Home path in IPA Mach-O binary
        src = self._make_assets(ipa_entries={
            "Payload/GooseiOS.app/Info.plist": "<plist/>",
            "Payload/GooseiOS.app/GooseiOS": b"\xcf\xfa\xed\xfe\0\0" + HOME_LEAK.encode() + b"\0",
            "Payload/GooseiOS.app/PlugIns/GooseiOSWidgets.appex/Info.plist": "<plist/>",
        })
        failures, _, _ = hygiene.scan_assets(src, self._patterns())
        self.assertTrue(any("GooseiOS(strings):-1: home path" in f for f in failures), failures)

    def test_narrow_asset_exemptions_stay_fail_closed(self) -> None:
        swift_ci = b"\x7fELF\0\0file://" + b"/hom" + b"e/build-user/build/sdk_root/aarch64/usr/include\0"
        tess_ci = b"\x7fELF\0\0" + b"/hom" + b"e/jitpack/build/tesseract4android/src/ccmain\0"
        cert_der = b"0\x82\x08n\0\0CN=" + OWNER_NAME.encode() + b"0\0"

        # Allowed narrow exemptions pass
        src = self._make_assets(apk_entries={
            "AndroidManifest.xml": b"\0synthetic",
            "META-INF/GOOSE.RSA": cert_der,
            "lib/arm64-v8a/libFoundationXML.so": swift_ci,
            "lib/arm64-v8a/libtesseract.so": tess_ci,
        })
        failures, _, _ = hygiene.scan_assets(src, self._patterns())
        self.assertEqual(failures, [])

        # Same CI prefix inside app-built libgoose_core.so fails
        src = self._make_assets(apk_entries={
            "AndroidManifest.xml": b"\0synthetic",
            "lib/arm64-v8a/libgoose_core.so": swift_ci,
        })
        failures, _, _ = hygiene.scan_assets(src, self._patterns())
        self.assertTrue(any("libgoose_core.so(strings):-1: home path" in f for f in failures), failures)

        # Private key in META-INF/GOOSE.RSA fails
        src = self._make_assets(apk_entries={
            "AndroidManifest.xml": b"\0synthetic",
            "META-INF/GOOSE.RSA": cert_der + PRIV_KEY.encode() + b"\0",
        })
        failures, _, _ = hygiene.scan_assets(src, self._patterns())
        self.assertTrue(any("META-INF/GOOSE.RSA(strings):-1: secret" in f for f in failures), failures)

        # Owner identity in classes.dex fails
        src = self._make_assets(apk_entries={
            "AndroidManifest.xml": b"\0synthetic",
            "META-INF/GOOSE.RSA": cert_der,
            "classes.dex": b"dex\n035\0" + OWNER_NAME.encode() + b"\0",
        })
        failures, _, _ = hygiene.scan_assets(src, self._patterns())
        self.assertTrue(any("classes.dex(strings):-1: owner identity" in f for f in failures), failures)


if __name__ == "__main__":
    unittest.main()
