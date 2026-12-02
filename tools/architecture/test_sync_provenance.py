#!/usr/bin/env python3
"""Unit tests for scripts/sync_provenance.py using isolated temp git fixtures."""

from __future__ import annotations

import hashlib
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import sync_provenance  # noqa: E402


def _git_blob(data: bytes) -> str:
    return hashlib.sha1(f"blob {len(data)}\0".encode("ascii") + data).hexdigest()


def _init_temp_repo(root: Path) -> Path:
    subprocess.run(["git", "init", "-q"], cwd=root, check=True)
    subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=root, check=True)
    subprocess.run(["git", "config", "user.name", "Test"], cwd=root, check=True)
    (root / ".gitignore").write_text("build/\n*.apk\n", encoding="utf-8")

    vendor = root / "noop-android"
    (vendor / "src").mkdir(parents=True)
    (vendor / "added_dir").mkdir(parents=True)
    (vendor / "links").mkdir(parents=True)

    f_alpha = vendor / "src" / "Alpha.kt"
    f_beta = vendor / "src" / "Beta.kt"
    f_added = vendor / "added_dir" / "GooseNew.kt"
    f_link = vendor / "links" / "AlphaLink.kt"

    f_alpha.write_text("package demo\nval alpha = 1\n", encoding="utf-8")
    f_beta.write_text("package demo\nval beta = 2\n", encoding="utf-8")
    f_added.write_text("package demo\nval goose = 3\n", encoding="utf-8")
    os.symlink("../src/Alpha.kt", f_link)

    # Ignored build artifact must never enter manifest or added.
    (vendor / "build").mkdir()
    (vendor / "build" / "out.apk").write_bytes(b"ignored-apk-bytes")

    # Test-runner config files are explicitly exempt like PROVENANCE.md.
    (vendor / "unit-test-exclusions.txt").write_text("# exclusions\n", encoding="utf-8")
    (vendor / "strap-test-selectors.txt").write_text("# selectors\n", encoding="utf-8")

    manifest_entries = sorted([
        (_git_blob(b"../src/Alpha.kt"), "links/AlphaLink.kt"),
        (_git_blob(f_alpha.read_bytes()), "src/Alpha.kt"),
        (_git_blob(f_beta.read_bytes()), "src/Beta.kt"),
    ], key=lambda item: item[1])
    manifest_body = "\n".join(f"{h}  {p}" for h, p in manifest_entries)

    prov_content = (
        "# PROVENANCE\n\n"
        "- Source repository: https://example.com/donor\n"
        "- Commit: 0123456789abcdef0123456789abcdef01234567\n"
        "- Divergence, custom note: keep this prose intact.\n\n"
        "## Required Notice lines\n\n"
        "```required-notice\n"
        "Required Notice: Copyright 2026 NoopApp\n"
        "Required Notice: Copyright 2026 DX23876 (NOOP Forge) – https://github.com/DX23876/noop\n"
        "```\n\n"
        "## Added files\n\n"
        "```added\n"
        "added_dir/GooseNew.kt\n"
        "```\n\n"
        "## Manifest\n\n"
        "```manifest\n"
        f"{manifest_body}\n"
        "```\n"
    )
    (vendor / "PROVENANCE.md").write_text(prov_content, encoding="utf-8")

    subprocess.run(["git", "add", "."], cwd=root, check=True)
    subprocess.run(["git", "commit", "-q", "-m", "initial"], cwd=root, check=True)
    return root


class SyncProvenanceTest(unittest.TestCase):
    def test_clean_repo_passes_check(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = _init_temp_repo(Path(tmp))
            errs = sync_provenance.check_dir(repo, "noop-android")
            self.assertEqual(errs, [])
            rc = sync_provenance.main(["--check", "--repo", str(repo)])
            self.assertEqual(rc, 0)

    def test_modified_file_detected_and_fixed_by_write_preserving_prose(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = _init_temp_repo(Path(tmp))
            alpha = repo / "noop-android" / "src" / "Alpha.kt"
            alpha.write_text("package demo\nval alpha = 42\n", encoding="utf-8")

            errs = sync_provenance.check_dir(repo, "noop-android")
            self.assertEqual(len(errs), 1)
            self.assertIn("modified: noop-android/src/Alpha.kt", errs[0])

            changed, write_errs, _ = sync_provenance.write_dir(repo, "noop-android")
            self.assertTrue(changed)
            self.assertEqual(write_errs, [])

            # Check passes and prose + Required Notice lines remain byte-identical.
            self.assertEqual(sync_provenance.check_dir(repo, "noop-android"), [])
            prov_text = (repo / "noop-android" / "PROVENANCE.md").read_text(encoding="utf-8")
            self.assertIn("Divergence, custom note: keep this prose intact.", prov_text)
            self.assertIn("Required Notice: Copyright 2026 NoopApp", prov_text)
            self.assertIn(
                "Required Notice: Copyright 2026 DX23876 (NOOP Forge) – https://github.com/DX23876/noop",
                prov_text,
            )

            # Second --write is idempotent.
            changed_again, write_errs_again, _ = sync_provenance.write_dir(repo, "noop-android")
            self.assertFalse(changed_again)
            self.assertEqual(write_errs_again, [])

    def test_extra_and_deleted_files_round_trip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = _init_temp_repo(Path(tmp))
            vendor = repo / "noop-android"

            # Add two new files, delete one manifest file and one added file.
            (vendor / "added_dir" / "ZetaTest.kt").write_text("val z = 1\n", encoding="utf-8")
            (vendor / "added_dir" / "AlphaTest.kt").write_text("val a = 1\n", encoding="utf-8")
            (vendor / "src" / "Beta.kt").unlink()
            (vendor / "added_dir" / "GooseNew.kt").unlink()

            errs = sync_provenance.check_dir(repo, "noop-android")
            joined = "\n".join(errs)
            self.assertIn("missing: noop-android/src/Beta.kt", joined)
            self.assertIn("missing added: noop-android/added_dir/GooseNew.kt", joined)
            self.assertIn("extra: noop-android/added_dir/AlphaTest.kt", joined)
            self.assertIn("extra: noop-android/added_dir/ZetaTest.kt", joined)

            changed, write_errs, _ = sync_provenance.write_dir(repo, "noop-android")
            self.assertTrue(changed)
            self.assertEqual(write_errs, [])
            self.assertEqual(sync_provenance.check_dir(repo, "noop-android"), [])

            # Ignored build artifacts were not added.
            prov_text = (vendor / "PROVENANCE.md").read_text(encoding="utf-8")
            self.assertNotIn("out.apk", prov_text)
            self.assertNotIn("Beta.kt", prov_text)
            self.assertNotIn("GooseNew.kt", prov_text)
            self.assertIn("added_dir/AlphaTest.kt\nadded_dir/ZetaTest.kt", prov_text)

    def test_dangling_and_escaping_symlinks_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = _init_temp_repo(Path(tmp))
            vendor = repo / "noop-android"

            # Dangling symlink fails check and blocks write.
            os.symlink("../src/DoesNotExist.kt", vendor / "links" / "Dangling.kt")
            errs = sync_provenance.check_dir(repo, "noop-android")
            self.assertTrue(any("dangling link: noop-android/links/Dangling.kt" in e for e in errs))
            _, write_errs, _ = sync_provenance.write_dir(repo, "noop-android")
            self.assertTrue(any("dangling link" in e for e in write_errs))
            (vendor / "links" / "Dangling.kt").unlink()

            # Escaping symlink fails check.
            outside = repo / "outside.txt"
            outside.write_text("outside\n", encoding="utf-8")
            os.symlink("../../outside.txt", vendor / "links" / "Escape.kt")
            errs = sync_provenance.check_dir(repo, "noop-android")
            self.assertTrue(any("link leaves noop-android/" in e for e in errs))


if __name__ == "__main__":
    unittest.main()
