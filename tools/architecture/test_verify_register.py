#!/usr/bin/env python3
"""Unit tests for tools/architecture/verify_register.py anti-regression guards."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

import verify_register as vr  # noqa: E402


def _build_fixture_repo(root: Path) -> Path:
    (root / "docs" / "architecture").mkdir(parents=True)
    (root / "scripts").mkdir(parents=True)
    (root / "src").mkdir(parents=True)
    (root / "tests").mkdir(parents=True)

    (root / "src" / "Link.kt").write_text("class Link\n", encoding="utf-8")
    (root / "src" / "Offload.kt").write_text("class Offload\n", encoding="utf-8")
    (root / "tests" / "LinkTest.kt").write_text("class LinkTest\n", encoding="utf-8")

    (root / "scripts" / "check").write_text(
        "#!/usr/bin/env bash\npython3 scripts/helper.py\n", encoding="utf-8"
    )
    (root / "scripts" / "helper.py").write_text("print('ok')\n", encoding="utf-8")
    (root / "scripts" / "release_rc.sh").write_text(
        "#!/usr/bin/env bash\n./scripts/check\n", encoding="utf-8"
    )

    register = {
        "schema_version": "1.0.0",
        "generated_for_branch": "main",
        "enums": {
            "status": ["ACTIVE"],
            "ux_tier": ["HEADLESS_ENGINE"],
            "dx_plane": ["KOTLIN_PURE", "CI_GOVERNANCE"],
            "evidence_tier": ["SYNTHETIC_CI_PROVEN", "GOVERNANCE_ENFORCED"],
            "sm_kind": ["EXPLICIT", "IMPLICIT_HIGH_RISK", "IMPLICIT_MEDIUM_RISK"],
        },
        "domains": [{"id": "D0", "name": "Acquisition"}],
        "state_machines": [
            {
                "id": "SM-01",
                "domain": "D0",
                "name": "Link",
                "kind": "EXPLICIT",
                "source": "src/Link.kt",
                "tests": ["tests/LinkTest.kt"],
                "invariants": ["Always safe."],
            },
            {
                "id": "SM-02",
                "domain": "D0",
                "name": "Offload",
                "kind": "EXPLICIT",
                "source": "src/Offload.kt",
                "tests": ["tests/LinkTest.kt"],
                "invariants": ["Always durable."],
            },
        ],
        "capabilities": [
            {
                "id": "F-D0-01",
                "domain": "D0",
                "name": "Check",
                "status": "ACTIVE",
                "ux_tier": "HEADLESS_ENGINE",
                "dx_plane": "CI_GOVERNANCE",
                "evidence_tier": "GOVERNANCE_ENFORCED",
                "state_machines": ["SM-01", "SM-02"],
                "code": ["scripts/check", "scripts/release_rc.sh"],
                "tests": ["tests/LinkTest.kt"],
            }
        ],
    }
    (root / "docs" / "architecture" / "FEATURE_REGISTER.json").write_text(
        json.dumps(register, indent=2) + "\n", encoding="utf-8"
    )
    (root / "docs" / "architecture" / "STATE_MACHINES.md").write_text(
        "# State Machines\n\n"
        "| ID | Domain | State Machine | Primary Source |\n"
        "|---|---|---|---|\n"
        "| **`SM-01`** | `D0` | Link | [`Link.kt`](../../src/Link.kt#L1) |\n"
        "| **`SM-02`** | `D0` | Offload | [`Offload.kt`](../../src/Offload.kt) |\n\n"
        "```markdown\n"
        "[ignored in fence](does/not/exist.md)\n"
        "SM-99\n"
        "```\n",
        encoding="utf-8",
    )
    (root / "README.md").write_text(
        "# Repo\n\n"
        "See [State Machines](docs/architecture/STATE_MACHINES.md), "
        "[External](https://example.com/x), and [Section](#repo).\n",
        encoding="utf-8",
    )
    return root


class VerifyRegisterTest(unittest.TestCase):
    def test_live_repo_passes(self) -> None:
        errors, summary = vr.verify_repo(vr.REPO_PATH)
        self.assertEqual(errors, [], f"Unexpected errors: {errors}")
        self.assertGreaterEqual(summary["state_machines"], 24)
        self.assertGreater(summary["links_checked"], 0)
        self.assertGreater(summary["scripts_checked"], 0)

    def test_clean_fixture_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = _build_fixture_repo(Path(tmp))
            errors, summary = vr.verify_repo(root)
            self.assertEqual(errors, [])
            self.assertEqual(summary["links_checked"], 3)
            self.assertEqual(summary["scripts_checked"], 2)

    def test_broken_markdown_links_in_arch_docs_and_readme_fail(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = _build_fixture_repo(Path(tmp))
            sm_md = root / "docs" / "architecture" / "STATE_MACHINES.md"
            sm_md.write_text(
                sm_md.read_text(encoding="utf-8") + "\nSee [Dead](../../src/Missing.kt).\n",
                encoding="utf-8",
            )
            readme = root / "README.md"
            readme.write_text(
                readme.read_text(encoding="utf-8") + "\nSee [Ghost](docs/missing.md).\n",
                encoding="utf-8",
            )
            errors, _ = vr.verify_repo(root)
            joined = "\n".join(errors)
            self.assertIn("Broken markdown link in docs/architecture/STATE_MACHINES.md", joined)
            self.assertIn("../../src/Missing.kt", joined)
            self.assertIn("Broken markdown link in README.md", joined)
            self.assertIn("docs/missing.md", joined)

    def test_state_machine_bijection_catches_missing_extra_duplicate_and_prose(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = _build_fixture_repo(Path(tmp))
            sm_md = root / "docs" / "architecture" / "STATE_MACHINES.md"
            # Drop SM-02, duplicate SM-01, add unregistered SM-98 in table and SM-99 in prose.
            sm_md.write_text(
                "# State Machines\n\n"
                "| ID | Domain | State Machine | Primary Source |\n"
                "|---|---|---|---|\n"
                "| **`SM-01`** | `D0` | Link | [`Link.kt`](../../src/Link.kt) |\n"
                "| **`SM-01`** | `D0` | Link dup | [`Link.kt`](../../src/Link.kt) |\n"
                "| **`SM-98`** | `D0` | Ghost | [`Offload.kt`](../../src/Offload.kt) |\n\n"
                "Also references SM-99 in prose.\n",
                encoding="utf-8",
            )
            errors, _ = vr.verify_repo(root)
            joined = "\n".join(errors)
            self.assertIn("Duplicate state machine row", joined)
            self.assertIn("SM-01", joined)
            self.assertIn("missing register state machine(s): SM-02", joined)
            self.assertIn("unregistered state machine(s): SM-98", joined)
            self.assertIn("references unregistered state machine(s): SM-99", joined)

    def test_orphan_scripts_rejected_and_referenced_scripts_accepted(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = _build_fixture_repo(Path(tmp))
            # Add orphaned wrapper .py and self-referencing .sh
            (root / "scripts" / "verify_register.py").write_text("# orphan\n", encoding="utf-8")
            (root / "scripts" / "orphan.sh").write_text(
                "#!/usr/bin/env bash\n# scripts/orphan.sh\n", encoding="utf-8"
            )
            errors, _ = vr.verify_repo(root)
            joined = "\n".join(errors)
            self.assertIn("scripts/verify_register.py", joined)
            self.assertIn("scripts/orphan.sh", joined)

            # Referencing orphan.sh from release_rc.sh clears orphan.sh only.
            rel_sh = root / "scripts" / "release_rc.sh"
            rel_sh.write_text(
                rel_sh.read_text(encoding="utf-8") + "bash scripts/orphan.sh\n",
                encoding="utf-8",
            )
            errors2, _ = vr.verify_repo(root)
            joined2 = "\n".join(errors2)
            self.assertIn("scripts/verify_register.py", joined2)
            self.assertNotIn("scripts/orphan.sh", joined2)


if __name__ == "__main__":
    unittest.main()
