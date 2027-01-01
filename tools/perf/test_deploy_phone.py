"""Offline deploy-phone smoke tests. All ADB and Gradle calls target temporary stubs."""

import hashlib
import json
import os
import plistlib
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PACKAGE = "io.github.creasybear.goose"
requires_ios_tools = unittest.skipUnless(
    sys.platform == "darwin" and all(shutil.which(t) for t in ("cc", "codesign", "ditto", "plutil")),
    "real iOS packaging smoke needs macOS Command Line Tools",
)
TOOLS = r'''#!/bin/bash
set -euo pipefail
tool=${0##*/}
printf '%s %s\n' "$tool" "$*" >> "$TOOL_LOG"
case "$tool" in
    adb)
        if [ "$1" = devices ]; then
            printf 'List of devices attached\n%s\n' "${ADB_DEVICES:-}"
        elif [ "$1" = -s ] && [ "$3" = install ]; then
            [ "$4" = -r ] && [ -f "$5" ]
            printf 'Success\n'
        elif [ "$1" = -s ] && [ "$3 $4 $5" = 'shell dumpsys package' ]; then
            printf '    firstInstallTime=2026-01-01\n    versionCode=42 minSdk=26\n'
            if [ -z "${NO_VERSION_NAME:-}" ]; then printf '    versionName=1.2.3\n'; fi
        else
            exit 2
        fi ;;
    gradlew)
        case "$1" in
            :app:assembleFullDebug) variant=debug; apk=app-full-debug.apk ;;
            :app:assembleFullRelease) variant=release; apk=app-full-release-unsigned.apk ;;
            *) exit 2 ;;
        esac
        [ "$*" = "$1 -Pnoop.swiftCore=true --no-daemon --max-workers=2" ]
        out=app/build/outputs/apk/full/$variant
        mkdir -p "$out"
        cp "$FIXTURE/apk-$variant.zip" "$out/$apk" ;;
    aapt2)
        case "$2" in
            badging) unzip -p "$3" badging ;;
            xmltree) unzip -p "$5" xmltree ;;
            *) exit 2 ;;
        esac ;;
    llvm-nm)
        [ "$*" = '-D --defined-only -' ]
        # The fixture's .so entry is textual nm output; the Android NDK is not needed.
        cat ;;
    zipalign) [ "$1 $2 $3 $4" = '-f -P 16 4' ]; cp "$5" "$6" ;;
    apksigner)
        if [ "$1" = sign ]; then
            [ "$2" = --ks ] && [ -f "$3" ] && [ "$4 $5 $6 $7 $8" = '--ks-key-alias owner --ks-pass env:TEST_SIGN_PASSWORD --out' ]
            [ "$TEST_SIGN_PASSWORD" = test-only-password ]
            cp "${10}" "$9"
        else
            [ "$1" = verify ] && [ -f "$2" ]
        fi ;;
    *) exit 2 ;;
esac
'''


class DeployPhoneTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="goose-deploy-test-")
        self.addCleanup(temp.cleanup)
        self.tmp = Path(temp.name).resolve()
        self.repo = self.tmp / "checkout"
        self.repo.mkdir()
        self.out = self.tmp / "phone builds"
        self.log = self.tmp / "commands.log"
        self.bin = self.tmp / "bin"
        self.sdk = self.tmp / "sdk"
        self.build_tools = self.sdk / "build-tools" / "35.0.0"
        self.platform_tools = self.sdk / "platform-tools"
        self.adb = self.platform_tools / "adb"
        for path in (self.bin, self.build_tools, self.platform_tools):
            path.mkdir(parents=True)
        tools = self.bin / "stub"
        tools.write_text(TOOLS)
        tools.chmod(0o755)
        for path in (self.adb, self.bin / "llvm-nm",
                     *(self.build_tools / t for t in ("aapt2", "zipalign", "apksigner"))):
            path.symlink_to(tools)
        self.env = {
            "PATH": f"{self.bin}:{Path(sys.executable).parent}:/usr/bin:/bin",
            "HOME": str(self.tmp), "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull,
            "GIT_AUTHOR_NAME": "Fixture", "GIT_AUTHOR_EMAIL": "fixture@example.com",
            "GIT_COMMITTER_NAME": "Fixture", "GIT_COMMITTER_EMAIL": "fixture@example.com",
            "GIT_AUTHOR_DATE": "2000-01-01T00:00:00Z", "GIT_COMMITTER_DATE": "2000-01-01T00:00:00Z",
            "ANDROID_HOME": str(self.sdk), "ADB_BIN": str(self.adb),
            "TOOL_LOG": str(self.log), "FIXTURE": str(self.tmp),
        }
        self.git("-c", "init.defaultBranch=deploy-fixture", "init")
        self.git("commit", "--allow-empty", "-m", "Previous build")
        self.prev_sha = self.git("rev-parse", "HEAD")
        for name in ("scripts/deploy-phone", "scripts/check", "scripts/release_rc.sh", "scripts/ios_package_unsigned.sh",
                     "noop-android/Tools/prepare-ios-sideload-app.sh", "noop-android/Config/Goose.xcconfig"):
            (self.repo / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(REPO / name, self.repo / name)
        gradlew = self.repo / "noop-android/android/gradlew"
        gradlew.parent.mkdir()
        gradlew.symlink_to("../../../bin/stub")
        (gradlew.parent / ".gitignore").write_text("/app/build/\n")
        self.git("add", ".")
        self.git("commit", "-m", "Deployment tooling")
        self.sha = self.git("rev-parse", "HEAD")
        self.make_apk("debug")
        self.make_apk("release")

    def git(self, *args):
        return subprocess.run(("git", *args), cwd=self.repo, env=self.env, check=True, text=True,
                              capture_output=True, timeout=10).stdout.strip()

    def make_apk(self, variant, *, missing_jni=None):
        package = PACKAGE + (".debug" if variant == "debug" else "")
        symbols = "".join(f"{i:05x} T Java_com_noop_core_SwiftCore_{name}\n"
                          for i, name in enumerate(("recipeVersion", "openStore", "shadowLiveFrame"))
                          if name != missing_jni)
        with zipfile.ZipFile(self.tmp / f"apk-{variant}.zip", "w") as archive:
            archive.writestr("badging", f"package: name='{package}'\napplication-label:'goose'\n")
            archive.writestr("xmltree", f'  A: android:authorities="{package}.fileprovider"\n')
            archive.writestr("lib/arm64-v8a/libgoose_core.so", symbols)

    def deploy(self, *args, out=None, code=0):
        result = subprocess.run((self.repo / "scripts/deploy-phone", "--out-dir", out or self.out, *args),
                                cwd=self.tmp, env=self.env, text=True, capture_output=True, timeout=15)
        self.assertEqual(result.returncode, code, result.stdout + result.stderr)
        return result

    def commands(self):
        return self.log.read_text().splitlines() if self.log.exists() else []

    def receipt(self):
        return json.loads((self.out / "DEPLOY-MANIFEST.json").read_text())

    def check_sums(self):
        return subprocess.run(("shasum", "-a", "256", "-c", "SHA256SUMS.txt"), cwd=self.out,
                              env=self.env, check=True, text=True, capture_output=True, timeout=10).stdout.splitlines()

    def test_help_needs_no_tools(self):
        self.env["ADB_BIN"] = "/no-adb"
        for flag in ("-h", "--help"):
            self.assertIn("--from-app", self.deploy(flag).stdout)
        self.assertFalse(self.out.exists())
        self.assertEqual(self.commands(), [])

    def test_dry_run_resolves_sdk_adb_and_plans_without_mutating(self):
        self.env["ADB_DEVICES"] = "ready\tdevice\nignored\tunauthorized"
        self.env["ANDROID_SDK_ROOT"] = self.env.pop("ANDROID_HOME")
        self.env.pop("ADB_BIN")
        plan = self.deploy("--android-only", "--expect-sha", self.sha[:9], "--dry-run").stdout
        self.assertIn(self.sha, plan)
        self.assertIn(":app:assembleFullRelease -Pnoop.swiftCore=true --no-daemon --max-workers=2", plan)
        self.assertIn(f"{self.adb} -s ready install -r", plan)
        self.assertIn(f"goose-{self.sha[:7]}-release-unsigned.apk", plan)
        self.assertIn(str(self.out / "DEPLOY-MANIFEST.json"), plan)
        self.assertEqual(self.commands(), ["adb devices"])
        self.assertFalse(self.out.exists())

    def test_dry_run_honors_path_adb_first_and_multiple_devices(self):
        (self.bin / "adb").symlink_to(self.adb)
        self.env.pop("ADB_BIN")
        self.env["ADB_DEVICES"] = "first device\nsecond device"
        plan = self.deploy("--android-only", "--dry-run").stdout
        self.assertIn("multiple authorized ADB devices: first second", plan)
        self.assertNotIn(" install -r ", plan)
        self.assertEqual(self.commands(), ["adb devices"])
        self.assertFalse(self.out.exists())

    def test_dirty_fails_closed_and_override_is_recorded(self):
        (self.repo / "untracked").touch()
        options = ("--android-only", "--build-only")
        result = self.deploy(*options, "--dry-run", code=1)
        self.assertIn("working tree is dirty", result.stderr)
        self.assertEqual(self.commands(), [])
        self.assertFalse(self.out.exists())
        self.env["ADB_BIN"] = "/no-adb-needed"
        self.deploy(*options, "--allow-dirty")
        self.assertTrue(self.receipt()["dirty"])
        self.assertNotIn("adb devices", self.commands())
        self.assertFalse(self.receipt()["android"]["signed"])

    def test_output_inside_repo_refused_even_through_symlink(self):
        link = self.tmp / "alias"
        link.symlink_to(self.repo, target_is_directory=True)
        for path in (self.repo / "builds", link / "builds"):
            with self.subTest(path=path):
                result = self.deploy("--android-only", "--dry-run", out=path, code=1)
                self.assertIn("must be outside the git repo", result.stderr)
                self.assertFalse(path.exists())
        self.assertEqual(self.commands(), [])

    def test_stale_stage_refused(self):
        self.out.mkdir()
        stale = self.out / "DEPLOY-MANIFEST.json"
        stale.write_text("previous deploy")
        self.assertIn("empty --out-dir", self.deploy("--android-only", code=1).stderr)
        self.assertEqual(stale.read_text(), "previous deploy")
        self.assertEqual(self.commands(), [])

    def test_expected_sha_mismatch_refused(self):
        for bad_sha in ("f" * 40, self.sha[:7] + "*"):
            with self.subTest(bad_sha=bad_sha):
                result = self.deploy("--android-only", "--dry-run", "--expect-sha", bad_sha, code=1)
                self.assertIn(f"HEAD {self.sha} does not match", result.stderr)
        self.assertEqual(self.commands(), [])
        self.assertFalse(self.out.exists())

    def test_no_authorized_devices_stages_receipt_but_fails_install(self):
        self.env["ADB_DEVICES"] = "first unauthorized\nsecond offline"
        result = self.deploy("--android-only", "--debug", code=1)
        android = self.receipt()["android"]
        self.assertIn("no authorized ADB devices", result.stderr)
        self.assertIn(android["apk_path"], result.stderr)
        self.assertIn(f"{self.adb} install -r", result.stderr)
        self.assertTrue(Path(android["apk_path"]).is_file())
        self.assertTrue(android["built"])
        self.assertFalse(android["installed"])
        self.assertFalse(any("install -r" in line for line in self.commands()))
        self.assertEqual(self.check_sums(), [f"goose-{self.sha[:7]}-debug.apk: OK"])

    def test_multiple_devices_or_unknown_serial_fails_before_build(self):
        self.env["ADB_DEVICES"] = "first device\nsecond device"
        for args, message in (((), "multiple authorized ADB devices: first second"),
                              (("--serial", "bad"), "--serial bad is not authorized; available: first second")):
            with self.subTest(args=args):
                result = self.deploy("--android-only", *args, code=1)
                self.assertIn(message, result.stderr)
        self.assertEqual(self.commands(), ["adb devices", "adb devices"])
        self.assertFalse(self.out.exists())

    def test_stubbed_debug_build_install_and_readback(self):
        self.env["ADB_DEVICES"] = "first device\nsecond device"
        self.deploy("--android-only", "--debug", "--serial", "second", "--expect-sha", self.sha)
        apk = self.out / f"goose-{self.sha[:7]}-debug.apk"
        receipt = self.receipt()
        self.assertEqual(self.check_sums(), [f"{apk.name}: OK"])
        self.assertEqual(receipt["git_sha"], self.sha)
        self.assertEqual(receipt["git_branch"], "deploy-fixture")
        self.assertFalse(receipt["dirty"])
        self.assertFalse(receipt["ios"]["built"])
        self.assertEqual(receipt["android"], {
            "built": True, "signed": True, "apk_path": str(apk), "sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
            "installed": True, "serial": "second", "package_version": "    versionCode=42 minSdk=26\n    versionName=1.2.3",
        })
        self.assertIn(f"adb -s second install -r {apk}", self.commands())
        self.assertIn(f"adb -s second shell dumpsys package {PACKAGE}.debug", self.commands())
        self.assertEqual(receipt["rollback"]["checkout"], f"git checkout {self.prev_sha}")
        self.assertIn(f"uninstall {PACKAGE}.debug", receipt["rollback"]["android"][1])

    def test_missing_readback_reports_failure_without_denying_install(self):
        self.env.update(ADB_DEVICES="one device", NO_VERSION_NAME="1")
        result = self.deploy("--android-only", "--debug", code=1)
        self.assertIn("package version readback failed", result.stderr)
        self.assertTrue(self.receipt()["android"]["installed"])
        self.assertIsNone(self.receipt()["android"]["package_version"])

    def test_staged_apk_without_required_jni_export_is_not_installed(self):
        self.env["ADB_DEVICES"] = "ready device"
        for symbol in ("recipeVersion", "openStore", "shadowLiveFrame"):
            with self.subTest(symbol=symbol):
                self.make_apk("debug", missing_jni=symbol)
                out = self.tmp / symbol
                result = self.deploy("--android-only", "--debug", out=out, code=1)
                self.assertIn(f"lacks exported JNI symbol {symbol}", result.stderr)
                self.assertFalse((out / "DEPLOY-MANIFEST.json").exists())
        self.assertFalse(any(" install -r " in line for line in self.commands()))

    def test_incomplete_release_signing_is_rejected(self):
        self.env["GOOSE_SIGN_ALIAS"] = "owner"
        result = self.deploy("--android-only", "--build-only", code=1)
        self.assertIn("set all of GOOSE_SIGN_KS", result.stderr)
        self.assertFalse(self.out.exists())

    def configure_signing(self):
        key = self.tmp / "release.keystore"
        key.touch()
        self.env.update(GOOSE_SIGN_KS=str(key), GOOSE_SIGN_ALIAS="owner", GOOSE_SIGN_PASS_ENV="TEST_SIGN_PASSWORD",
                        TEST_SIGN_PASSWORD="test-only-password")

    def test_signed_release_plan_and_stage_use_shared_signing_contract(self):
        self.configure_signing()
        plan = self.deploy("--android-only", "--build-only", "--dry-run").stdout
        self.assertIn("zipalign -f -P 16 4", plan)
        self.assertIn("--ks-pass env:TEST_SIGN_PASSWORD", plan)
        self.assertNotIn("test-only-password", plan)
        self.assertFalse(self.out.exists())
        self.deploy("--android-only", "--build-only")
        android = self.receipt()["android"]
        self.assertTrue(android["signed"])
        self.assertFalse(android["installed"])
        self.assertIn(f"apksigner verify {android['apk_path']}", self.commands())
        self.assertFalse(Path(android["apk_path"] + ".aligned").exists())
        self.assertEqual(self.check_sums(), [f"goose-{self.sha[:7]}-release.apk: OK"])

    def make_ios_app(self):
        source, binary = self.tmp / "stub.c", self.tmp / "stub-app"
        source.write_text("int main(void) { return 0; }\n")
        subprocess.run(("cc", "-o", binary, source), env=self.env, check=True, timeout=10)
        app = self.tmp / "input bundle" / "GooseiOS.app"
        widget = app / "PlugIns/GooseiOSWidgets.appex"
        for bundle, identifier in ((app, PACKAGE), (widget, PACKAGE + ".widgets")):
            bundle.mkdir(parents=True, exist_ok=True)
            shutil.copy2(binary, bundle / bundle.stem)
            (bundle / "Info.plist").write_bytes(plistlib.dumps({
                "CFBundleExecutable": bundle.stem, "CFBundleIdentifier": identifier, "CFBundlePackageType": "APPL",
                "CFBundleShortVersionString": "1.2.3", "AppGroupIdentifier": f"group.{PACKAGE}",
            }))
        return app

    @requires_ios_tools
    def test_default_lanes_stage_verified_apk_and_real_ipa_from_app(self):
        app = self.make_ios_app()
        args = ("--build-only", "--from-app", str(app), "--version", "1.2.3", "--build-number", "7")
        plan = self.deploy(*args, "--dry-run").stdout
        self.assertIn("--derived-data", plan)
        self.assertIn("--version 1.2.3 --build-number 7 --from-app", plan)
        self.assertIn(str(self.out / "ios/goose-1.2.3-ios-unsigned.ipa"), plan)
        self.assertFalse(self.out.exists())
        result = self.deploy(*args)
        apk = self.out / f"goose-{self.sha[:7]}-release-unsigned.apk"
        ipa = self.out / "ios" / "goose-1.2.3-ios-unsigned.ipa"
        self.assertEqual(self.check_sums(), [f"{apk.name}: OK", f"ios/{ipa.name}: OK"])
        self.assertIn(f"AirDrop {ipa}", result.stdout)
        self.assertEqual(self.receipt()["ios"], {"built": True, "ipa_path": str(ipa),
                         "sha256": hashlib.sha256(ipa.read_bytes()).hexdigest(), "version": "1.2.3", "widget_present": True})

    @requires_ios_tools
    def test_ios_bundle_identifier_validation_fails_closed(self):
        app = self.make_ios_app()
        widget = app / "PlugIns/GooseiOSWidgets.appex"
        for index, (app_id, widget_id, error) in enumerate((
            (PACKAGE, "com.unrelated.wrongwidget", "widget CFBundleIdentifier must start with"),
            (PACKAGE, PACKAGE + "widgets.extension", "widget CFBundleIdentifier must start with"),
            ("", PACKAGE + ".widgets", "app CFBundleIdentifier must be non-empty lowercase ASCII"),
            (PACKAGE.upper(), PACKAGE.upper() + ".widgets", "app CFBundleIdentifier must be non-empty lowercase ASCII"),
            (PACKAGE + ".é", PACKAGE + ".é.widgets", "app CFBundleIdentifier must be non-empty lowercase ASCII"),
        )):
            with self.subTest(app_id=app_id, widget_id=widget_id):
                for bundle, identifier in ((app, app_id), (widget, widget_id)):
                    info = bundle / "Info.plist"
                    metadata = plistlib.loads(info.read_bytes())
                    metadata["CFBundleIdentifier"] = identifier
                    info.write_bytes(plistlib.dumps(metadata))
                out = self.tmp / f"invalid-ids-{index}"
                result = self.deploy("--ios-only", "--from-app", str(app), out=out, code=1)
                self.assertIn(error, result.stderr)
                self.assertNotIn("AirDrop", result.stdout)
                self.assertFalse((out / "DEPLOY-MANIFEST.json").exists())

    @requires_ios_tools
    def test_get_task_allow_is_rejected_after_ios_packaging(self):
        app = self.make_ios_app()
        codesign = self.bin / "codesign"
        codesign.write_text('''#!/bin/bash
if [[ "$1" = -d && "$4" = */executable ]]; then
    printf '<plist version="1.0"><dict><key>get-task-allow</key><true/></dict></plist>\n'
else
    exec /usr/bin/codesign "$@"
fi
''')
        codesign.chmod(0o755)
        result = self.deploy("--ios-only", "--from-app", str(app), code=1)
        self.assertIn("forbidden get-task-allow entitlement", result.stderr)
        self.assertFalse((self.out / "DEPLOY-MANIFEST.json").exists())
        self.assertEqual(self.commands(), [])


if __name__ == "__main__":
    unittest.main()
