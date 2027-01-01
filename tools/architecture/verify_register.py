#!/usr/bin/env python3
"""Zero-dependency validator for docs/architecture/FEATURE_REGISTER.json and doc-to-code parity.

Prevents architectural doc rot across UX, DX, and AX by proving:
1. Schema & enum integrity across domains, state_machines, and capabilities.
2. Zero duplicate IDs and valid cross-references (domain IDs, state_machine IDs).
3. Every single referenced code/test/source path actually exists on disk.
4. Zero personal health data paths or sensitive tokens inside the register.
5. Every relative markdown link in docs/architecture/*.md and README.md resolves on disk.
6. Exact bijection between SM-\\d+ IDs in docs/architecture/STATE_MACHINES.md and FEATURE_REGISTER.json.
7. Every .py / .sh entrypoint in scripts/ is referenced by scripts/check, scripts/release_rc.sh,
   or FEATURE_REGISTER.json (blocking orphaned zero-caller wrappers).
"""

from __future__ import annotations

import json
import os
import re
import sys
from collections import Counter
from pathlib import Path
from typing import Dict, List, Set, Tuple

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
REPO_PATH = Path(REPO)
REG_REL = Path("docs/architecture/FEATURE_REGISTER.json")
SM_ATLAS_REL = Path("docs/architecture/STATE_MACHINES.md")
REG_PATH = os.path.join(REPO, "docs", "architecture", "FEATURE_REGISTER.json")

FORBIDDEN_PATTERNS = [
    # Character classes keep these patterns from matching their own source line in a public-export scan.
    r"my_whoop_dat[a]",
    r"/User[s]/",
    r"oauth",
    r"bearer\s+",
]

MD_LINK_RE = re.compile(r"\[[^\]]*\]\(([^)]+)\)")
SM_ID_RE = re.compile(r"\bSM-\d+\b")
SM_TABLE_ROW_RE = re.compile(r"^\s*\|\s*[^|]*\b(SM-\d+)\b[^|]*\|")


def _iter_non_fenced_lines(text: str):
    """Yield (lineno, line) pairs outside fenced markdown code blocks."""
    fence_char: str | None = None
    for lineno, line in enumerate(text.splitlines(), start=1):
        stripped = line.lstrip()
        if fence_char is None:
            if stripped.startswith("```"):
                fence_char = "`"
                continue
            if stripped.startswith("~~~"):
                fence_char = "~"
                continue
            yield lineno, line
        else:
            if stripped.startswith(fence_char * 3):
                fence_char = None


def check_markdown_links(repo_root: Path) -> Tuple[List[str], int]:
    """Verify every relative `[...](...)` link in docs/architecture/*.md and README.md exists on disk."""
    errors: List[str] = []
    checked = 0
    repo_real = repo_root.resolve()

    md_files: List[Path] = []
    readme = repo_root / "README.md"
    if readme.is_file():
        md_files.append(readme)
    arch_dir = repo_root / "docs" / "architecture"
    if arch_dir.is_dir():
        md_files.extend(sorted(arch_dir.glob("*.md")))

    for md_path in md_files:
        rel_md = md_path.relative_to(repo_root).as_posix()
        text = md_path.read_text(encoding="utf-8")
        for lineno, line in _iter_non_fenced_lines(text):
            for match in MD_LINK_RE.finditer(line):
                raw_target = match.group(1).strip()
                if not raw_target:
                    continue
                if raw_target.startswith("<") and ">" in raw_target:
                    target = raw_target[1 : raw_target.index(">")].strip()
                else:
                    target = raw_target.split()[0].strip()
                if target.startswith(("http://", "https://", "mailto:", "#")):
                    continue
                path_part = target.split("#", 1)[0].split("?", 1)[0]
                if not path_part:
                    continue
                checked += 1
                resolved = (md_path.parent / path_part).resolve()
                try:
                    resolved.relative_to(repo_real)
                except ValueError:
                    errors.append(
                        f"Markdown link escapes repository root in {rel_md}:{lineno}: {raw_target}"
                    )
                    continue
                if not resolved.exists():
                    errors.append(
                        f"Broken markdown link in {rel_md}:{lineno}: {raw_target}"
                    )
    return errors, checked


def check_state_machine_bijection(
    repo_root: Path, register_sm_ids: Set[str]
) -> List[str]:
    """Verify exact bijection between SM-\\d+ IDs in STATE_MACHINES.md and FEATURE_REGISTER.json."""
    errors: List[str] = []
    atlas_path = repo_root / SM_ATLAS_REL
    if not atlas_path.is_file():
        return [f"Missing state machine atlas: {SM_ATLAS_REL.as_posix()}"]

    text = atlas_path.read_text(encoding="utf-8")
    table_ids: List[str] = []
    all_mentioned: Set[str] = set()
    for _, line in _iter_non_fenced_lines(text):
        all_mentioned.update(SM_ID_RE.findall(line))
        row_match = SM_TABLE_ROW_RE.match(line)
        if row_match:
            table_ids.append(row_match.group(1))

    counts = Counter(table_ids)
    for sid in sorted(k for k, v in counts.items() if v > 1):
        errors.append(
            f"Duplicate state machine row in {SM_ATLAS_REL.as_posix()} master table: {sid} ({counts[sid]}x)"
        )

    table_set = set(table_ids)
    missing_in_atlas = sorted(register_sm_ids - table_set)
    extra_in_atlas = sorted(table_set - register_sm_ids)
    extra_in_prose = sorted((all_mentioned - register_sm_ids) - set(extra_in_atlas))

    if missing_in_atlas:
        errors.append(
            f"{SM_ATLAS_REL.as_posix()} master table missing register state machine(s): "
            f"{', '.join(missing_in_atlas)}"
        )
    if extra_in_atlas:
        errors.append(
            f"{SM_ATLAS_REL.as_posix()} master table lists unregistered state machine(s): "
            f"{', '.join(extra_in_atlas)}"
        )
    if extra_in_prose:
        errors.append(
            f"{SM_ATLAS_REL.as_posix()} references unregistered state machine(s): "
            f"{', '.join(extra_in_prose)}"
        )
    return errors


def _path_referenced_in_text(rel_path: str, text: str) -> bool:
    pat = re.compile(rf"(?<![A-Za-z0-9_./-]){re.escape(rel_path)}(?![A-Za-z0-9_./-])")
    return pat.search(text) is not None


def check_script_entrypoints(
    repo_root: Path, registered_paths: Set[str]
) -> Tuple[List[str], int]:
    """Verify every .py/.sh entrypoint in scripts/ is referenced by scripts/check, scripts/release_rc.sh, or FEATURE_REGISTER.json."""
    errors: List[str] = []
    scripts_dir = repo_root / "scripts"
    if not scripts_dir.is_dir():
        return errors, 0

    check_path = scripts_dir / "check"
    release_path = scripts_dir / "release_rc.sh"
    check_text = check_path.read_text(encoding="utf-8") if check_path.is_file() else ""
    release_text = release_path.read_text(encoding="utf-8") if release_path.is_file() else ""

    entrypoints = sorted(
        p for p in scripts_dir.rglob("*") if p.is_file() and p.suffix in (".py", ".sh")
    )
    for ep in entrypoints:
        rel = ep.relative_to(repo_root).as_posix()
        in_register = rel in registered_paths
        in_check = rel != "scripts/check" and _path_referenced_in_text(rel, check_text)
        in_release = rel != "scripts/release_rc.sh" and _path_referenced_in_text(rel, release_text)
        if not (in_register or in_check or in_release):
            errors.append(
                f"Orphaned script entrypoint (not referenced by scripts/check, "
                f"scripts/release_rc.sh, or FEATURE_REGISTER.json): {rel}"
            )
    return errors, len(entrypoints)


def verify_repo(repo_root: Path = REPO_PATH) -> Tuple[List[str], Dict[str, object]]:
    """Run all register, markdown link, SM bijection, and script-orphan validations."""
    reg_file = repo_root / REG_REL
    if not reg_file.is_file():
        return [f"missing {reg_file}"], {}

    raw_text = reg_file.read_text(encoding="utf-8")
    errors: List[str] = []

    for pat in FORBIDDEN_PATTERNS:
        if re.search(pat, raw_text, re.IGNORECASE):
            errors.append(f"Forbidden pattern matched in register: {pat}")

    data = json.loads(raw_text)
    enums = data.get("enums", {})
    registered_paths: Set[str] = set()

    # 1. Domains
    domain_ids: Set[str] = set()
    for d in data.get("domains", []):
        did = d["id"]
        if did in domain_ids:
            errors.append(f"Duplicate domain id: {did}")
        domain_ids.add(did)

    # 2. State Machines
    sm_ids: Set[str] = set()
    sm_kinds: Counter[str] = Counter()
    for sm in data.get("state_machines", []):
        sid = sm["id"]
        if sid in sm_ids:
            errors.append(f"Duplicate state_machine id: {sid}")
        sm_ids.add(sid)
        if sm["domain"] not in domain_ids:
            errors.append(f"State machine {sid} references unknown domain {sm['domain']}")
        if sm["kind"] not in enums["sm_kind"]:
            errors.append(f"State machine {sid} invalid kind: {sm['kind']}")
        sm_kinds[sm["kind"]] += 1
        registered_paths.add(sm["source"])
        if not (repo_root / sm["source"]).exists():
            errors.append(f"State machine {sid} missing source path: {sm['source']}")
        for tp in sm.get("tests", []):
            registered_paths.add(tp)
            if not (repo_root / tp).exists():
                errors.append(f"State machine {sid} missing test path: {tp}")
        if not sm.get("invariants"):
            errors.append(f"State machine {sid} has no invariants listed")

    # 3. Capabilities
    cap_ids: Set[str] = set()
    status_counts: Counter[str] = Counter()
    evidence_counts: Counter[str] = Counter()
    ux_counts: Counter[str] = Counter()
    for c in data.get("capabilities", []):
        cid = c["id"]
        if cid in cap_ids:
            errors.append(f"Duplicate capability id: {cid}")
        cap_ids.add(cid)
        if c["domain"] not in domain_ids:
            errors.append(f"Capability {cid} unknown domain: {c['domain']}")
        for field, enum_key in [
            ("status", "status"),
            ("ux_tier", "ux_tier"),
            ("dx_plane", "dx_plane"),
            ("evidence_tier", "evidence_tier"),
        ]:
            if c.get(field) not in enums[enum_key]:
                errors.append(f"Capability {cid} invalid {field}: {c.get(field)}")
        status_counts[c["status"]] += 1
        evidence_counts[c["evidence_tier"]] += 1
        ux_counts[c["ux_tier"]] += 1
        for sid in c.get("state_machines", []):
            if sid not in sm_ids:
                errors.append(f"Capability {cid} references unknown state_machine: {sid}")
        for cp in c.get("code", []):
            registered_paths.add(cp)
            if not (repo_root / cp).exists():
                errors.append(f"Capability {cid} missing code path: {cp}")
        for tp in c.get("tests", []):
            registered_paths.add(tp)
            if not (repo_root / tp).exists():
                errors.append(f"Capability {cid} missing test path: {tp}")

    # 4. Anti-regression guards: markdown relative links, SM bijection, scripts/ entrypoints
    link_errors, links_checked = check_markdown_links(repo_root)
    errors.extend(link_errors)
    errors.extend(check_state_machine_bijection(repo_root, sm_ids))
    script_errors, scripts_checked = check_script_entrypoints(repo_root, registered_paths)
    errors.extend(script_errors)

    summary: Dict[str, object] = {
        "domains": len(domain_ids),
        "capabilities": len(cap_ids),
        "state_machines": len(sm_ids),
        "sm_kinds": dict(sm_kinds),
        "status_counts": dict(status_counts),
        "evidence_counts": dict(evidence_counts),
        "ux_counts": dict(ux_counts),
        "links_checked": links_checked,
        "scripts_checked": scripts_checked,
    }
    return errors, summary


def main() -> int:
    errors, summary = verify_repo(REPO_PATH)
    if errors:
        print(f"FAIL: {len(errors)} register validation error(s):", file=sys.stderr)
        for e in errors:
            print(f"  - {e}", file=sys.stderr)
        return 1

    sm_kinds = summary["sm_kinds"]
    print(
        f"PASS: Architecture register verified — "
        f"{summary['domains']} domains, {summary['capabilities']} capabilities, "
        f"{summary['state_machines']} state machines "
        f"(explicit={sm_kinds.get('EXPLICIT', 0)}, "
        f"implicit_high={sm_kinds.get('IMPLICIT_HIGH_RISK', 0)}, "
        f"implicit_med={sm_kinds.get('IMPLICIT_MEDIUM_RISK', 0)})"
    )
    print("  Status:  ", summary["status_counts"])
    print("  Evidence:", summary["evidence_counts"])
    print("  UX Tiers:", summary["ux_counts"])
    print(
        f"  Guards:   {summary['links_checked']} markdown links, "
        f"{summary['state_machines']} SM atlas bijection, "
        f"{summary['scripts_checked']} scripts/ entrypoints"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
