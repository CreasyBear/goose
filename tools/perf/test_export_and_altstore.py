#!/usr/bin/env python3
"""R6-05c distribution checks: `scripts/export_public.sh`, `scripts/update_altstore_source.py` and the manual
`.github/workflows/ios-release.yml`.

The export tests copy this tree (tracked and untracked-but-not-ignored files, or every file of a `git archive` scratch)
into a throwaway git repository outside any checkout, commit it as a generic author, and export from there, so they
run the same in a checkout and in an archive with no `.git`. Leak strings are assembled at run time: this file is
exported too, and must pass the gate it tests.
"""

from __future__ import annotations

import contextlib
import copy
import hashlib
import importlib.util
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
EXPORT = REPO / "scripts" / "export_public.sh"
WORKFLOW = REPO / ".github" / "workflows" / "ios-release.yml"
GIT_ENV = {"GIT_AUTHOR_NAME": "demo", "GIT_AUTHOR_EMAIL": "demo@example.com",
           "GIT_COMMITTER_NAME": "demo", "GIT_COMMITTER_EMAIL": "demo@example.com",
           "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull}
HOME_LEAK = "/" + "Us" + "ers/" + "someone/" + "Private/export.sqlite"


def _load(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module  # dataclasses look their module up while the class body runs
    spec.loader.exec_module(module)
    return module


altstore = _load("update_altstore_source", REPO / "scripts" / "update_altstore_source.py")


def _source_files(root: Path) -> list:
    proc = subprocess.run(["git", "-C", str(root), "ls-files", "-co", "--exclude-standard", "-z"],
                          capture_output=True, check=False)
    if proc.returncode == 0 and (root / ".git").exists():
        return sorted({p for p in proc.stdout.decode("utf-8").split("\0") if p and os.path.lexists(root / p)})
    out = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d != ".git" and not os.path.islink(os.path.join(dirpath, d))]
        rel_dir = Path(dirpath).relative_to(root)
        out += [(rel_dir / f).as_posix() for f in filenames]
        out += [(rel_dir / d).as_posix() for d in os.listdir(dirpath)
                if os.path.islink(os.path.join(dirpath, d)) and os.path.isdir(os.path.join(dirpath, d))]
    return sorted(out)


def _zip(path: Path, entries: dict) -> None:
    with zipfile.ZipFile(path, "w") as z:
        for name, body in entries.items():
            z.writestr(name, body)


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


@unittest.skipUnless(shutil.which("git") and EXPORT.is_file(), "needs git and scripts/export_public.sh")
class ExportPublicTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = Path(tempfile.mkdtemp(prefix="goose-export-test-")).resolve()
        cls.src = cls.tmp / "src"
        cls.src.mkdir()
        for rel in _source_files(REPO):
            dst = cls.src / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            source = REPO / rel
            if source.is_symlink():
                os.symlink(os.readlink(source), dst)
            else:
                shutil.copy2(source, dst)
        cls.git("init", "-q")
        cls.git("add", "-A")
        cls.git("commit", "-q", "-m", "fixture")
        cls.head = cls.git("rev-parse", "HEAD").strip()

    @classmethod
    def tearDownClass(cls) -> None:
        shutil.rmtree(cls.tmp, ignore_errors=True)

    @classmethod
    def git(cls, *args: str) -> str:
        env = {**os.environ, **GIT_ENV}
        return subprocess.run(["git", "-C", str(cls.src), *args], capture_output=True, text=True, check=True,
                              env=env).stdout

    def commit_on_head(self, files: dict, force: tuple = ()) -> str:
        """A commit on top of the fixture with `files` added; HEAD goes back to the fixture afterwards."""
        self.git("checkout", "-q", "--detach", self.head)
        for rel, body in files.items():
            path = self.src / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(body if isinstance(body, bytes) else body.encode("utf-8"))
            self.git("add", "-f" if rel in force else "--", rel)
        self.git("commit", "-q", "-m", "inject")
        sha = self.git("rev-parse", "HEAD").strip()
        self.git("checkout", "-q", "--detach", self.head)
        for rel in files:
            (self.src / rel).unlink(missing_ok=True)
        return sha

    def export(self, out: Path, *args: str, env: dict = None) -> subprocess.CompletedProcess:
        """Runs the export with a scratch deny file, so a neutral host (a CI runner) is not refused; the neutral-host
        refusal itself is tested with `neutral_env`."""
        script = self.src / "scripts" / "export_public.sh"
        deny = self.tmp / "scratch-deny.txt"
        if not deny.exists():
            deny.write_text("\\bzebracorn[ -]?quill\\b\n", encoding="utf-8")
        full = {**os.environ, **GIT_ENV, "GOOSE_EXPORT_DENY_FILE": str(deny), **(env or {})}
        full = {k: v for k, v in full.items() if v is not None}
        return subprocess.run(["bash", str(script), *args, str(out)], capture_output=True, text=True, env=full,
                              cwd=str(self.tmp))

    def neutral_env(self) -> dict:
        """No full name (`id -F` fails), a neutral home, no git config, no deny file: nothing names an owner."""
        bin_dir, home = self.tmp / "neutral-bin", self.tmp / "neutral-home" / "runner"
        bin_dir.mkdir(exist_ok=True)
        home.mkdir(parents=True, exist_ok=True)
        fake = bin_dir / "id"
        fake.write_text("#!/bin/sh\nexit 1\n", encoding="utf-8")
        fake.chmod(0o755)
        return {"PATH": f"{bin_dir}{os.pathsep}{os.environ['PATH']}", "HOME": str(home), "GOOSE_EXPORT_DENY_FILE": None}

    def fresh(self, name: str) -> Path:
        out = self.tmp / name
        shutil.rmtree(out, ignore_errors=True)
        shutil.rmtree(Path(f"{out}-release-assets"), ignore_errors=True)
        return out

    def assets(self, *, appex: bool = True, binary: bytes = b"\xcf\xfa\xed\xfe\0\0__TEXT\0") -> Path:
        d = self.tmp / ("assets" if appex else "assets-noappex")
        shutil.rmtree(d, ignore_errors=True)
        d.mkdir()
        _zip(d / "goose-0.3.0-android.apk", {"AndroidManifest.xml": b"\0synthetic", "classes.dex": b"dex\n035\0"})
        ipa = {"Payload/GooseiOS.app/Info.plist": "<plist/>", "Payload/GooseiOS.app/GooseiOS": binary}
        if appex:
            ipa["Payload/GooseiOS.app/PlugIns/GooseiOSWidgets.appex/Info.plist"] = "<plist/>"
        _zip(d / "goose-0.3.0-ios-unsigned.ipa", ipa)
        (d / "gate_receipt.json").write_text(json.dumps({"rc": "synthetic", "gates": []}) + "\n", encoding="utf-8")
        return d

    # Clean dry run -----------------------------------------------------------------------------------------------

    def test_clean_export_with_assets(self) -> None:
        # An untracked file in the source checkout never reaches the export: it is `git archive` only.
        stray = self.src / "tools" / "untracked-note.txt"
        stray.write_text(HOME_LEAK + "\n", encoding="utf-8")
        try:
            out = self.fresh("pub")
            run = self.export(out, "--attach-assets", str(self.assets()))
        finally:
            stray.unlink()
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("gate PASS", run.stdout)
        for rel in ("README.md", "ARCHITECTURE.md", "AGENTS.md", "LICENSE", "NOTICE", "ATTRIBUTION.md", "DISCLAIMER.md",
                    ".gitignore", "altstore-source.json", ".github/workflows/ios-release.yml", "docs/UPSTREAM.md",
                    "ios/GooseiOS.yml", "ios/Config/Goose.xcconfig", "scripts/prepare-ios-sideload-app.sh",
                    "spec/design-tokens.json",
                    "scripts/check", "scripts/export_public.sh", "scripts/release_hygiene.py", "scripts/update_altstore_source.py"):
            self.assertTrue((out / rel).is_file(), rel)
        for rel in ("runs", "factories", "docs/public", "docs/register", "docs/behaviour", "docs/plan_dag.md", "ios/Config/Local.xcconfig", "tools/untracked-note.txt", ".git"):
            self.assertFalse(os.path.lexists(out / rel), rel)
        readme_src = self.src / "docs/public/README.md"
        if not readme_src.is_file():
            readme_src = self.src / "README.md"
        self.assertEqual((out / "README.md").read_bytes(), readme_src.read_bytes())
        self.assertEqual((out / "LICENSE").read_bytes(), (self.src / "LICENSE").read_bytes())
        tops = sorted(p.name for p in out.iterdir())
        self.assertEqual(tops, sorted([".github", ".gitignore", "AGENTS.md", "ARCHITECTURE.md", "ATTRIBUTION.md",
                                       "DISCLAIMER.md", "LICENSE", "NOTICE", "README.md", "altstore-source.json",
                                       "android", "assets_src", "core", "docs", "ios", "scripts", "spec", "testdata",
                                       "third_party", "tools"]))
        leaks = [p for p in out.rglob("*") if p.is_file() and not p.is_symlink() and HOME_LEAK.encode() in p.read_bytes()]
        self.assertEqual(leaks, [])

        staged = Path(f"{out}-release-assets")
        names = sorted(p.name for p in staged.iterdir())
        self.assertEqual(names, ["SHA256SUMS.txt", "export_manifest.json", "gate_receipt.json",
                                 "goose-0.3.0-android.apk", "goose-0.3.0-ios-unsigned.ipa"])
        sums = dict(reversed(line.split("  ")) for line in (staged / "SHA256SUMS.txt").read_text().splitlines())
        self.assertEqual(sorted(sums), ["gate_receipt.json", "goose-0.3.0-android.apk", "goose-0.3.0-ios-unsigned.ipa"])
        for name, digest in sums.items():
            self.assertEqual(digest, _sha256(staged / name), name)
        manifest = json.loads((staged / "export_manifest.json").read_text())
        self.assertEqual(manifest["source_commit"], self.head)
        self.assertEqual(manifest["version"], "0.3.0")
        self.assertEqual({a["name"]: a["sha256"] for a in manifest["assets"]}, sums)
        self.assertNotIn("/" + "Users/", json.dumps(manifest))

        # The same export again is refused onto a non-empty directory, and is byte-identical with --force.
        again = self.export(out)
        self.assertNotEqual(again.returncode, 0)
        self.assertIn("not empty", again.stderr)
        first = sorted((p.relative_to(out).as_posix(), _sha256(p)) for p in out.rglob("*") if p.is_file() and not p.is_symlink())
        forced = self.export(out, "--force")
        self.assertEqual(forced.returncode, 0, forced.stderr)
        second = sorted((p.relative_to(out).as_posix(), _sha256(p)) for p in out.rglob("*") if p.is_file() and not p.is_symlink())
        self.assertEqual(first, second)

    def test_tracked_local_xcconfig_is_never_exported(self) -> None:
        sha = self.commit_on_head({"ios/Config/Local.xcconfig": "BUNDLE_ID_PREFIX = io.github.someone\n"},
                                  force=("ios/Config/Local.xcconfig",))
        out = self.fresh("pub-local")
        run = self.export(out, "--ref", sha)
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertFalse((out / "ios/Config/Local.xcconfig").exists())

    # Negative controls --------------------------------------------------------------------------------------------

    def test_home_path_leak_fails(self) -> None:
        sha = self.commit_on_head({"docs/notes.md": f"db at {HOME_LEAK}\n"})
        out = self.fresh("pub-home")
        run = self.export(out, "--ref", sha)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("docs/notes.md:1: home path", run.stderr)
        self.assertFalse(out.exists())

    def test_injected_apk_fails(self) -> None:
        rel = "android/app/release/goose.apk"
        sha = self.commit_on_head({rel: b"PK\x03\x04synthetic"}, force=(rel,))
        out = self.fresh("pub-apk")
        run = self.export(out, "--ref", sha)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn(f"[binary] forbidden file (binary, archive, database, signing material, backup or private config): {rel}",
                      run.stderr)
        self.assertFalse(out.exists())

    def test_owner_term_key_block_and_signing_file_fail(self) -> None:
        deny = self.tmp / "deny.txt"
        deny.write_text("# out-of-tree owner terms\nzebracorn[ -]?quill\n", encoding="utf-8")
        key = "-----BEGIN EC " + "PRIVATE KEY-----"
        sha = self.commit_on_head({"tools/readme-extra.md": "Maintained by Zebra" + "corn Quill.\n",
                                   "third_party/noop-relay/key.txt": key + "\nAAAA\n",
                                   "ios/GooseiOS/Resources/dist.mobileprovision": "x"},
                                  force=("ios/GooseiOS/Resources/dist.mobileprovision",))
        out = self.fresh("pub-owner")
        run = self.export(out, "--ref", sha, env={"GOOSE_EXPORT_DENY_FILE": str(deny)})
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("tools/readme-extra.md:1: owner identity", run.stderr)
        self.assertIn("third_party/noop-relay/key.txt:1: secret", run.stderr)
        self.assertIn("dist.mobileprovision", run.stderr)

    def test_neutral_host_is_refused_unless_allowed_or_given_a_deny_file(self) -> None:
        out = self.fresh("pub-neutral")
        run = self.export(out, env=self.neutral_env())
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("NEUTRAL ENVIRONMENT", run.stderr)
        self.assertIn("GOOSE_EXPORT_DENY_FILE", run.stderr)
        self.assertFalse(out.exists())
        allowed = self.export(out, "--allow-neutral-env", env=self.neutral_env())
        self.assertEqual(allowed.returncode, 0, allowed.stderr)
        denied = self.fresh("pub-neutral-deny")
        with_deny = self.export(denied, env={**self.neutral_env(), "GOOSE_EXPORT_DENY_FILE": str(self.tmp / "scratch-deny.txt")})
        self.assertEqual(with_deny.returncode, 0, with_deny.stderr)

    def test_owner_tokens_match_any_case_as_whole_words_and_symlink_names_are_scanned(self) -> None:
        # History authored under a full name makes that name an owner term, as it would be for a real committer.
        self.git("checkout", "-q", "--detach", self.head)
        first, last = "Otto" + "line", "Brand" + "vik"  # assembled: this file is exported and scanned too
        link = f"{last.lower()}-notes"
        (self.src / "docs" / "owner-note.md").write_text(f"Reviewed by {first.lower()}.\n{first}sque prose is fine.\n",
                                                         encoding="utf-8")
        os.symlink("../README.md", self.src / "docs" / link)
        self.git("add", "docs/owner-note.md", f"docs/{link}")
        env = {**os.environ, **GIT_ENV, "GIT_AUTHOR_NAME": f"{first} {last}", "GIT_AUTHOR_EMAIL": "author@example.com"}
        subprocess.run(["git", "-C", str(self.src), "commit", "-q", "-m", "inject"], check=True, env=env)
        sha = self.git("rev-parse", "HEAD").strip()
        self.git("checkout", "-q", "--detach", self.head)
        out = self.fresh("pub-token")
        run = self.export(out, "--ref", sha)
        self.assertNotEqual(run.returncode, 0)
        pii = [l for l in run.stderr.splitlines() if "owner identity" in l]
        self.assertEqual(len([l for l in pii if "docs/owner-note.md:1:" in l]), 1, run.stderr)  # one report per line
        self.assertTrue(any(f"docs/{link}:0:" in l for l in pii), run.stderr)
        self.assertFalse(any("docs/owner-note.md:2:" in l for l in pii), run.stderr)  # a longer word is not the name
        self.assertTrue(all("tools/perf/" not in l for l in pii), run.stderr)

    def test_a_text_exemption_is_its_literal_only(self) -> None:
        # The file is exempt for the upstream example home alone: another name in the same file still fails the export.
        rel = "core/NoopLocalAccess/Tests/NoopLocalAccessCoreTests/DatabasePathResolverTests.swift"
        body = (self.src / rel).read_text(encoding="utf-8")
        self.assertIn("/" + "Users/example", body)
        sha = self.commit_on_head({rel: body + '// fixtures at "/' + 'Users/OtherPerson/Projects/whoop/x"\n'})
        self.git("checkout", "-q", "--", rel)
        out = self.fresh("pub-exempt-literal")
        run = self.export(out, "--ref", sha)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn(f"{rel}:", run.stderr)
        self.assertIn("OtherPerson", run.stderr)
        self.assertFalse(out.exists())

    def test_binary_and_archive_contents_are_scanned_and_archives_need_an_exemption(self) -> None:
        blob = b"\x89PNG\0\0\0" + ("/" + "Users/alice/secret/db.sqlite").encode() + b"\0\xff"
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("inner/notes.txt", "contact alice.liddell@" + "gmail.com\n")
        sha = self.commit_on_head({"assets_src/brand/blob.bin": blob, "third_party/noop-relay/test/bundle.zip": buf.getvalue()},
                                  force=("third_party/noop-relay/test/bundle.zip",))
        out = self.fresh("pub-binary")
        run = self.export(out, "--ref", sha)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("assets_src/brand/blob.bin(strings):-1: home path", run.stderr)
        self.assertIn("third_party/noop-relay/test/bundle.zip!inner/notes.txt:1: personal email", run.stderr)
        self.assertIn("[binary] forbidden file (binary, archive, database, signing material, backup or private config): "
                      "third_party/noop-relay/test/bundle.zip", run.stderr)

    def test_compressed_archives_fail_by_name_and_by_magic(self) -> None:
        """R6-05c-check-R2 N-R2-2: gzip and friends are forbidden by extension, and a renamed one by its magic bytes."""
        import gzip
        import tarfile
        secret = ("/" + "Users/alice/secret\ncontact alice.liddell@" + "gmail.com\n").encode()
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w:gz") as tar:
            info = tarfile.TarInfo("notes.txt")
            info.size = len(secret)
            tar.addfile(info, io.BytesIO(secret))
        log = gzip.compress(secret)
        cases = {
            "docs/bundle.tar.gz": (buf.getvalue(), "forbidden file (binary, archive, database, signing material, backup or "
                                                   "private config): docs/bundle.tar.gz"),
            "docs/log.gz": (log, "forbidden file (binary, archive, database, signing material, backup or private config): "
                                 "docs/log.gz"),
            "docs/blob.dat": (log, "forbidden file (gzip compressed stream, whatever its name): docs/blob.dat"),
            "docs/blob2.dat": (b"BZh91AY&SY" + b"\0" * 16, "forbidden file (bzip2 compressed stream, whatever its name)"),
            "docs/blob3.dat": (b"\xfd7zXZ\x00\x00" + b"\0" * 16, "forbidden file (xz compressed stream, whatever its name)"),
            "docs/blob4.dat": (b"\x28\xb5\x2f\xfd" + b"\0" * 16, "forbidden file (zstd compressed stream, whatever its name)"),
        }
        for rel, (body, message) in cases.items():
            with self.subTest(rel=rel):
                sha = self.commit_on_head({rel: body}, force=(rel,))
                out = self.fresh("pub-compressed")
                run = self.export(out, "--ref", sha)
                self.assertNotEqual(run.returncode, 0, run.stdout)
                self.assertIn(message, run.stderr)
                self.assertFalse(out.exists())
        # Control: prose that merely starts with the bzip2 letters is text, not a stream.
        sha = self.commit_on_head({"docs/bzh-note.md": "BZh is the bzip2 magic.\n"})
        out = self.fresh("pub-bzh-text")
        run = self.export(out, "--ref", sha)
        self.assertEqual(run.returncode, 0, run.stderr)

    def test_ipa_with_a_home_path_in_its_binary_fails_and_writes_nothing(self) -> None:
        out = self.fresh("pub-ipa-leak")
        binary = b"\xcf\xfa\xed\xfe\0\0" + ("/" + "Users/alice/secret/GooseApp.swift").encode() + b"\0"
        run = self.export(out, "--attach-assets", str(self.assets(binary=binary)))
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("goose-0.3.0-ios-unsigned.ipa!Payload/GooseiOS.app/GooseiOS(strings):-1: home path", run.stderr)
        self.assertFalse(out.exists())  # assets are checked before the tree moves into place (n-6)
        self.assertFalse(Path(f"{out}-release-assets").exists())

    def test_force_refuses_a_folder_that_is_not_an_earlier_export(self) -> None:
        out = self.fresh("pub-not-export")
        out.mkdir()
        (out / "thesis.md").write_text("keep me\n", encoding="utf-8")
        run = self.export(out, "--force")
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("not an earlier Goose export", run.stderr)
        self.assertEqual((out / "thesis.md").read_text(encoding="utf-8"), "keep me\n")

    def test_out_dir_inside_a_git_tree_is_refused(self) -> None:
        out = self.src / "export-here"
        run = self.export(out)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("inside a git working tree", run.stderr)
        self.assertFalse(out.exists())

    def test_ipa_without_the_widget_extension_fails(self) -> None:
        out = self.fresh("pub-noappex")
        run = self.export(out, "--attach-assets", str(self.assets(appex=False)))
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("lost PlugIns/GooseiOSWidgets.appex", run.stderr)
        self.assertFalse(out.exists())
        self.assertFalse(Path(f"{out}-release-assets").exists())

    def test_upstream_third_party_ci_paths_exempt_only_on_exact_apk_members(self) -> None:
        swift_ci = b"\x7fELF\0\0file://" + b"/hom" + b"e/build-user/build/sdk_root/aarch64/usr/include\0"
        tess_ci = b"\x7fELF\0\0" + b"/hom" + b"e/jitpack/build/tesseract4android/src/ccmain\0"
        other_home = b"\x7fELF\0\0" + b"/hom" + b"e/someone/secret/path.c\0"
        d = self.assets()
        _zip(d / "goose-0.3.0-android.apk", {
            "AndroidManifest.xml": b"\0synthetic",
            "lib/arm64-v8a/libFoundationXML.so": swift_ci,
            "lib/arm64-v8a/libtesseract.so": tess_ci,
        })
        out = self.fresh("pub-upstream-ci-ok")
        run = self.export(out, "--attach-assets", str(d))
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

        # Same upstream CI prefix inside app-built libgoose_core.so must STILL fail closed.
        _zip(d / "goose-0.3.0-android.apk", {
            "AndroidManifest.xml": b"\0synthetic",
            "lib/arm64-v8a/libgoose_core.so": swift_ci,
        })
        bad_member = self.fresh("pub-upstream-ci-wrong-member")
        run_bad_member = self.export(bad_member, "--attach-assets", str(d))
        self.assertNotEqual(run_bad_member.returncode, 0)
        self.assertIn("libgoose_core.so(strings):-1: home path", run_bad_member.stderr)

        # Any other /home/ path inside libFoundationXML.so must STILL fail closed.
        _zip(d / "goose-0.3.0-android.apk", {
            "AndroidManifest.xml": b"\0synthetic",
            "lib/arm64-v8a/libFoundationXML.so": swift_ci + other_home,
        })
        bad_prefix = self.fresh("pub-upstream-ci-wrong-prefix")
        run_bad_prefix = self.export(bad_prefix, "--attach-assets", str(d))
        self.assertNotEqual(run_bad_prefix.returncode, 0)
        self.assertIn("libFoundationXML.so(strings):-1: home path", run_bad_prefix.stderr)

    def test_signed_apk_pkcs7_cert_exempts_only_owner_identity_on_meta_inf_rsa(self) -> None:
        cert_der = b"0\x82\x08n\0\0CN=Zebra" + b"corn Quill0\0"
        d = self.assets()
        _zip(d / "goose-0.3.0-android.apk", {
            "AndroidManifest.xml": b"\0synthetic",
            "META-INF/GOOSE.RSA": cert_der,
            "classes.dex": b"dex\n035\0",
        })
        out = self.fresh("pub-cert-ok")
        run = self.export(out, "--attach-assets", str(d))
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

        # Private key or home path inside META-INF/GOOSE.RSA must STILL fail closed.
        priv_block = b"-----BEGIN " + b"PRIVATE KEY-----"
        _zip(d / "goose-0.3.0-android.apk", {
            "AndroidManifest.xml": b"\0synthetic",
            "META-INF/GOOSE.RSA": cert_der + priv_block + b"\0",
        })
        bad_secret = self.fresh("pub-cert-privkey")
        run_secret = self.export(bad_secret, "--attach-assets", str(d))
        self.assertNotEqual(run_secret.returncode, 0)
        self.assertIn("META-INF/GOOSE.RSA(strings):-1: secret", run_secret.stderr)

        # Owner identity in classes.dex or META-INF/MANIFEST.MF must STILL fail closed.
        _zip(d / "goose-0.3.0-android.apk", {
            "AndroidManifest.xml": b"\0synthetic",
            "META-INF/GOOSE.RSA": cert_der,
            "classes.dex": b"dex\n035\0Zebra" + b"corn Quill\0",
        })
        bad_dex = self.fresh("pub-cert-dex-leak")
        run_dex = self.export(bad_dex, "--attach-assets", str(d))
        self.assertNotEqual(run_dex.returncode, 0)
        self.assertIn("classes.dex(strings):-1: owner identity", run_dex.stderr)


class AltStoreSourceTest(unittest.TestCase):
    def setUp(self) -> None:
        self.data = json.loads((REPO / "altstore-source.json").read_text(encoding="utf-8"))
        self.empty_data = copy.deepcopy(self.data)
        self.empty_data["apps"][0]["versions"] = []
        for legacy_key in altstore.LEGACY_MIRROR:
            self.empty_data["apps"][0].pop(legacy_key, None)

    def errors(self, data: dict) -> list:
        return altstore.validate(data, REPO)

    def version(self, **overrides) -> dict:
        entry = {"version": "0.3.0", "buildVersion": "5", "date": "2026-12-10",
                 "localizedDescription": "Goose 0.3.0.", "size": 1234,
                 "downloadURL": "https://github.com/CreasyBear/goose/releases/download/v0.3.0/goose-0.3.0-ios-unsigned.ipa",
                 "minOSVersion": "17.0", "sha256": "a" * 64}
        entry.update(overrides)
        return entry

    def with_version(self, entry: dict) -> dict:
        return altstore.add_version(copy.deepcopy(self.empty_data), entry)

    def test_repo_source_passes_with_published_release_entry(self) -> None:
        self.assertEqual(self.errors(self.data), [])
        self.assertNotIn("No release is published yet", self.data.get("description", ""))
        app = self.data["apps"][0]
        self.assertEqual(app["bundleIdentifier"], "io.github.creasybear.goose")
        self.assertGreaterEqual(len(app["versions"]), 1)
        for entry in app["versions"]:
            ver = entry["version"]
            self.assertRegex(ver, altstore.SEMVER_RE)
            self.assertRegex(entry["buildVersion"], altstore.BUILD_RE)
            self.assertRegex(entry["sha256"], altstore.SHA256_RE)
            self.assertGreater(entry["size"], 0)
            self.assertEqual(
                entry["downloadURL"],
                f"https://github.com/CreasyBear/goose/releases/download/v{ver}/goose-{ver}-ios-unsigned.ipa",
            )
        newest = app["versions"][0]
        for app_key, ver_key in altstore.LEGACY_MIRROR.items():
            self.assertEqual(app[app_key], newest[ver_key], app_key)
        self.assertEqual(altstore.main(["--check"]), 0)

    def test_permissions_mirror_the_app(self) -> None:
        import plistlib
        app = self.data["apps"][0]
        ent = plistlib.loads((REPO / altstore.ENTITLEMENTS_REL).read_bytes())
        info = plistlib.loads((REPO / altstore.INFO_PLIST_REL).read_bytes())
        self.assertEqual(sorted(app["appPermissions"]["entitlements"]), sorted(ent))
        self.assertEqual(app["appPermissions"]["privacy"],
                         {k: v for k, v in info.items() if k.endswith("UsageDescription")})

    def test_uppercase_bundle_identifier_fails(self) -> None:
        data = copy.deepcopy(self.data)
        data["apps"][0]["bundleIdentifier"] = "io.github.CreasyBear.goose"
        self.assertTrue(any("lowercase" in e for e in self.errors(data)))

    def test_other_bundle_identifier_fails(self) -> None:
        data = copy.deepcopy(self.data)
        data["apps"][0]["bundleIdentifier"] = "io.github.creasybear.goose.beta"
        self.assertTrue(any("is not the built id" in e for e in self.errors(data)))

    def test_entitlement_drift_fails(self) -> None:
        for change in (lambda l: l.__setitem__(0, "com.apple.developer.healthkit.background-delivery"),
                       lambda l: l.append("com.apple.developer.nfc.readersession.formats"),
                       lambda l: l.pop()):
            data = copy.deepcopy(self.data)
            change(data["apps"][0]["appPermissions"]["entitlements"])
            self.assertTrue(any("appPermissions.entitlements" in e for e in self.errors(data)))

    def test_privacy_drift_fails(self) -> None:
        missing = copy.deepcopy(self.data)
        del missing["apps"][0]["appPermissions"]["privacy"]["NSHealthShareUsageDescription"]
        self.assertTrue(any("lacks `NSHealthShareUsageDescription`" in e for e in self.errors(missing)))
        extra = copy.deepcopy(self.data)
        extra["apps"][0]["appPermissions"]["privacy"]["NSLocationWhenInUseUsageDescription"] = "Route."
        self.assertTrue(any("does not declare" in e for e in self.errors(extra)))
        reworded = copy.deepcopy(self.data)
        reworded["apps"][0]["appPermissions"]["privacy"]["NSBluetoothAlwaysUsageDescription"] = "Bluetooth."
        self.assertTrue(any("verbatim" in e for e in self.errors(reworded)))

    def test_bad_version_entries_fail(self) -> None:
        cases = {
            "downloadURL": ("http://github.com/CreasyBear/goose/releases/download/v0.3.0/goose-0.3.0-ios-unsigned.ipa", "https://"),
            "minOSVersion": ("16.4", "below 17.0"),
            "sha256": ("abc123", "64 lowercase hex"),
            "date": ("10/12/2026", "ISO 8601"),
            "version": ("0.3", "semver"),
            "size": (0, "positive integer"),
        }
        for key, (value, message) in cases.items():
            with self.subTest(key=key):
                errors = self.errors(self.with_version(self.version(**{key: value})))
                self.assertTrue(any(message in e for e in errors), errors)
        self.assertTrue(any("64 lowercase hex" in e for e in self.errors(self.with_version(self.version(sha256="G" * 64)))))
        self.assertEqual(self.errors(self.with_version(self.version())), [])

    def test_add_version_writes_a_source_that_passes_check(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "altstore-source.json"
            path.write_text(json.dumps(self.empty_data, indent=2) + "\n", encoding="utf-8")
            url = "https://github.com/CreasyBear/goose/releases/download/v{0}/goose-{0}-ios-unsigned.ipa"

            def add(version: str, build: str, sha: str, *extra: str) -> int:
                with contextlib.redirect_stderr(io.StringIO()) as err, contextlib.redirect_stdout(io.StringIO()):
                    rc = altstore.main(["--add-version", "--source-file", str(path), "--version", version, "--build", build,
                                        "--date", "2026-12-10", "--size", "1234", "--min-os", "17.0",
                                        "--download-url", url.format(version), "--sha256", sha, *extra])
                self.last_err = err.getvalue()
                return rc

            self.assertEqual(add("0.3.0", "5", "b" * 64), 0)
            self.assertEqual(add("0.3.1", "6", "c" * 64, "--notes", "Fixes."), 0)
            # Re-adding a version replaces it in place; the newest stays first.
            self.assertEqual(add("0.3.0", "5", "d" * 64), 0)
            data = json.loads(path.read_text(encoding="utf-8"))
            app = data["apps"][0]
            self.assertEqual([v["version"] for v in app["versions"]], ["0.3.1", "0.3.0"])
            self.assertEqual(app["versions"][1]["sha256"], "d" * 64)
            self.assertEqual((app["version"], app["downloadURL"], app["buildVersion"]), ("0.3.1", url.format("0.3.1"), "6"))
            self.assertEqual(altstore.main(["--check", "--source-file", str(path)]), 0)

            before = path.read_bytes()
            for version, build in (("0.1.0", "7"), ("0.3.1-beta", "7"), ("0.4.0", "6"), ("0.4.0", "2")):
                with self.subTest(version=version, build=build):
                    self.assertEqual(add(version, build, "e" * 64), 1)
                    self.assertIn("only go up", self.last_err)
            self.assertEqual(path.read_bytes(), before)
            self.assertEqual(add("0.4.0", "7", "e" * 64, "--download-url", "http://example.com/goose.ipa"), 1)
            self.assertIn("is not an https:// URL", self.last_err)
            self.assertEqual(path.read_bytes(), before)

    def test_pre_release_identifiers_compare_numerically(self) -> None:
        """R6-05c-check-R2 n-R2-2: SemVer §11, so beta.10 follows beta.2 and the reverse is a refused downgrade."""
        key = altstore.version_key
        chain = ["1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta", "1.0.0-beta.2", "1.0.0-beta.11",
                 "1.0.0-rc.1", "1.0.0"]
        for older, newer in zip(chain, chain[1:]):
            self.assertLess(key(older), key(newer), (older, newer))
        self.assertLess(key("0.3.1-beta.2"), key("0.3.1-beta.10"))
        url = "https://github.com/CreasyBear/goose/releases/download/v{0}/goose-{0}-ios-unsigned.ipa"
        for first, second, rc in (("0.3.1-beta.2", "0.3.1-beta.10", 0), ("0.3.1-beta.10", "0.3.1-beta.2", 1)):
            with self.subTest(first=first, second=second), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / "altstore-source.json"
                path.write_text(json.dumps(self.empty_data, indent=2) + "\n", encoding="utf-8")
                codes = []
                for version, build in ((first, "7"), (second, "8")):
                    with contextlib.redirect_stderr(io.StringIO()), contextlib.redirect_stdout(io.StringIO()):
                        codes.append(altstore.main(["--add-version", "--source-file", str(path), "--version", version,
                                                    "--build", build, "--date", "2026-12-10", "--size", "1234",
                                                    "--min-os", "17.0", "--download-url", url.format(version),
                                                    "--sha256", "a" * 64]))
                self.assertEqual(codes, [0, rc])
                versions = [v["version"] for v in json.loads(path.read_text(encoding="utf-8"))["apps"][0]["versions"]]
                self.assertEqual(versions, [second, first] if rc == 0 else [first])
                self.assertEqual(altstore.main(["--check", "--source-file", str(path)]), 0)

    def test_versions_out_of_order_fail_check(self) -> None:
        data = self.with_version(self.version(version="0.3.0", buildVersion="5"))
        data["apps"][0]["versions"].append(self.version(version="0.4.0", buildVersion="6"))
        self.assertTrue(any("strictly newer" in e for e in self.errors(data)))

    def test_source_tint_must_be_a_design_token(self) -> None:
        data = copy.deepcopy(self.data)
        data["tintColor"] = "123456"
        self.assertTrue(any("source.tintColor `123456`" in e for e in self.errors(data)))

    def test_ios3_lowercase_ids_across_ios_configs_and_source(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for rel in (altstore.SPEC_REL, altstore.XCCONFIG_REL, altstore.INFO_PLIST_REL,
                        altstore.WIDGET_INFO_PLIST_REL, altstore.ENTITLEMENTS_REL, altstore.WIDGET_ENTITLEMENTS_REL):
                dst = root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(REPO / rel, dst)
            self.assertEqual(altstore.check_lowercase_ids(root, self.data), [])

            # Mixed-case BUNDLE_ID_PREFIX in Goose.xcconfig fails
            xc = root / altstore.XCCONFIG_REL
            orig_xc = xc.read_text(encoding="utf-8")
            xc.write_text(orig_xc.replace("io.github.creasybear", "io.github.CreasyBear"), encoding="utf-8")
            self.assertTrue(any("BUNDLE_ID_PREFIX" in e for e in altstore.check_lowercase_ids(root, self.data)))
            xc.write_text(orig_xc, encoding="utf-8")

            # Mixed-case AppGroupIdentifier in Info.plist fails
            plist = root / altstore.INFO_PLIST_REL
            orig_plist = plist.read_text(encoding="utf-8")
            plist.write_text(orig_plist.replace("$(APP_GROUP_ID)", "group.io.github.CreasyBear.goose"), encoding="utf-8")
            self.assertTrue(any("AppGroupIdentifier" in e for e in altstore.check_lowercase_ids(root, self.data)))
            plist.write_text(orig_plist, encoding="utf-8")

            # bundleIdPrefix in GooseiOS.yml without explicit PRODUCT_BUNDLE_IDENTIFIER on a target fails
            spec = root / altstore.SPEC_REL
            spec.write_text("options:\n  bundleIdPrefix: io.github.creasybear\ntargets:\n  GooseiOS:\n    type: application\n",
                            encoding="utf-8")
            self.assertTrue(any("PRODUCT_BUNDLE_IDENTIFIER" in e for e in altstore.check_lowercase_ids(root, self.data)))

            # Uppercase group.* literal in altstore-source.json fails
            data = copy.deepcopy(self.data)
            data["apps"][0]["appPermissions"]["entitlements"].append("group.io.github.CreasyBear.goose")
            self.assertTrue(any("lowercase ASCII" in e for e in altstore.check_lowercase_ids(REPO, data)))


class ReleaseWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.text = WORKFLOW.read_text(encoding="utf-8")
        cls.lines = cls.text.split("\n")

    def block(self, header: str, indent: int) -> str:
        """The lines under `header` (at `indent` spaces) up to the next line at that indent or less."""
        out, inside = [], False
        for line in self.lines:
            if line == " " * indent + header:
                inside = True
                continue
            if inside and line.strip() and len(line) - len(line.lstrip()) <= indent and not line.lstrip().startswith("#"):
                break
            if inside:
                out.append(line)
        return "\n".join(out)

    def test_parses_as_yaml(self) -> None:
        self.assertNotIn("\t", self.text)
        ruby = shutil.which("ruby")
        if not ruby:
            self.skipTest("no YAML parser in the standard library and no ruby on this host")
        run = subprocess.run([ruby, "-ryaml", "-rjson", "-e", "puts JSON.generate(YAML.load_file(ARGV[0]))", str(WORKFLOW)],
                             capture_output=True, text=True)
        self.assertEqual(run.returncode, 0, run.stderr)
        doc = json.loads(run.stdout)
        # YAML 1.1 reads the bare key `on` as true.
        self.assertEqual(list((doc.get("on") or doc.get("true")).keys()), ["workflow_dispatch"])
        self.assertEqual(sorted(doc["jobs"]), ["testflight", "unsigned-ipa"])
        inputs = (doc.get("on") or doc.get("true"))["workflow_dispatch"]["inputs"]
        self.assertEqual(sorted(inputs), ["build_number", "publish_testflight", "release_notes", "version"])
        self.assertEqual((inputs["publish_testflight"]["type"], inputs["publish_testflight"]["default"]), ("boolean", False))
        self.assertEqual(doc["jobs"]["testflight"]["environment"], "apple-release")

    def test_manual_trigger_only(self) -> None:
        on = self.block("on:", 0)
        self.assertEqual([l.strip() for l in on.split("\n") if l.startswith("  ") and not l.startswith("   ")],
                         ["workflow_dispatch:"])
        for trigger in ("push", "pull_request", "pull_request_target", "schedule", "workflow_run", "repository_dispatch"):
            self.assertIsNone(re.search(rf"^\s*{trigger}\s*:", self.text, re.M), trigger)

    def test_actions_are_pinned_by_full_sha(self) -> None:
        uses = re.findall(r"^\s*-?\s*uses:\s*(\S+)(.*)$", self.text, re.M)
        self.assertTrue(uses)
        for ref, comment in uses:
            self.assertRegex(ref, r"^[\w.-]+/[\w./-]+@[0-9a-f]{40}$")
            self.assertRegex(comment, r"#\s*v\d")

    def test_jobs_run_on_macos_26_release_only(self) -> None:
        for job in ("unsigned-ipa", "testflight"):
            body = self.block(f"{job}:", 2)
            self.assertIn("runs-on: macos-26", body, job)
            self.assertIn("timeout-minutes: 60", body, job)
        self.assertIsNone(re.search(r"-configuration[\s=]+[\"']?Debug", self.text, re.I))
        unsigned = self.block("unsigned-ipa:", 2)
        # The build and packaging live in one script, shared with ios.yml (R6-04c-prep).
        self.assertIn('scripts/ios_package_unsigned.sh --version "$VERSION" --build-number "$BUILD_NUMBER"', unsigned)
        self.assertIn('"$RUNNER_TEMP/out"', unsigned)
        self.assertNotIn("xcodebuild -project", unsigned)
        package = (REPO / "scripts" / "ios_package_unsigned.sh").read_text(encoding="utf-8")
        self.assertIn("-configuration Release", package)
        self.assertIsNone(re.search(r"-configuration[\s=]+[\"']?Debug", package, re.I))
        self.assertIn('[ -d "$APP/PlugIns/GooseiOSWidgets.appex" ]', package)
        self.assertIn("scripts/prepare-ios-sideload-app.sh", package)
        self.assertIn("scripts/update_altstore_source.py --add-version", unsigned)
        self.assertIn("python3 scripts/release_hygiene.py --repo-root .", unsigned)
        self.assertNotIn("secrets.", unsigned)

    def test_testflight_is_gated_and_keeps_signing_material_in_runner_temp(self) -> None:
        body = self.block("testflight:", 2)
        self.assertIn("environment: apple-release", body)
        self.assertIn("if: ${{ inputs.publish_testflight == true }}", body)
        self.assertEqual(sorted(set(re.findall(r"secrets\.(\w+)", self.text))),
                         sorted(["ASC_ISSUER_ID", "ASC_KEY_ID", "ASC_KEY_P8", "IOS_DIST_CERT_PASS", "IOS_DIST_CERT_P12_B64",
                                 "IOS_PROFILE_APP_B64", "IOS_PROFILE_WIDGETS_B64"]))
        self.assertIn('SIGN="$RUNNER_TEMP/signing"', body)
        for line in body.split("\n"):
            if re.search(r"\.(?:p12|p8|mobileprovision|keychain-db)\b|exportOptions\.plist|release\.xcconfig", line) \
                    and not line.lstrip().startswith("#"):
                self.assertRegex(line, r"\$SIGN\b|\$RUNNER_TEMP|\$KEYCHAIN\b|\$\{ASC_KEY_ID\}", line)
        teardown = body[body.index("- name: Remove signing material"):]
        self.assertIn("if: always()", teardown)
        self.assertIn('rm -rf "$SIGN"', teardown)
        self.assertIn("security delete-keychain", teardown)

    def test_testflight_hardening(self) -> None:
        """R6-05c-check n-7: the keychain path reaches the teardown first, the key is codesign-only, the profile names
        are escaped by plistlib, and only the unsigned IPA becomes a workflow artifact."""
        body = self.block("testflight:", 2)
        self.assertLess(body.index('echo "KEYCHAIN=$KEYCHAIN" >> "$GITHUB_ENV"'), body.index("security create-keychain"))
        self.assertIn("-T /usr/bin/codesign", body)
        self.assertIsNone(re.search(r"security import [^\n]* -A\b", body))
        self.assertIn("plistlib.dump(", body)
        self.assertNotIn("<key>provisioningProfiles</key>", body)
        self.assertNotIn("upload-artifact", body)
        self.assertEqual(len(re.findall(r"uses:\s*actions/upload-artifact@", self.text)), 1)
        self.assertNotIn("/Watch", self.text)
        self.assertIn('-configuration Release', body)

    def test_inputs_never_reach_a_shell_unquoted(self) -> None:
        for line in self.lines:
            if "${{ inputs." in line:
                self.assertRegex(line.strip(), r"^(?:[A-Z_]+|name|if):\s", line)


if __name__ == "__main__":
    unittest.main()
