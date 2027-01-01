#!/usr/bin/env python3
"""Deterministic PROVENANCE.md checker and synchronizer for vendored trees.

Matches `scripts/check provenance` 100%:
- Computes exact git blob SHA-1 digests (`blob <len>\\0<bytes>`) for regular files and
  symlinks (link target bytes, identical to `git hash-object`).
- Discovers working-tree files via `git ls-files -co --exclude-standard -- <dir>`
  (excluding `PROVENANCE.md`, `unit-test-exclusions.txt`, `strap-test-selectors.txt`,
  `swift-test-quarantine.txt`, and missing/deleted paths).
- Validates every symlink under `<dir>/` resolves to an existing manifest-listed file
  strictly inside `<dir>/`.
- `--check`: exits 0 iff `PROVENANCE.md` matches the working tree; prints exact
  missing/modified/extra/symlink diagnostics and exits 1 otherwise.
- `--write`: deterministically updates the `manifest` and `added` fenced blocks in place
  while preserving all headers, prose, divergence notes, and `required-notice` verbatim.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

DEFAULT_DIRS = ["noop-android"]
ALL_VENDORED_DIRS = ["noop-android", "noop-relay", "third_party/whoop-rs-sim"]
EXEMPT_FILENAMES = frozenset({"PROVENANCE.md", "unit-test-exclusions.txt", "strap-test-selectors.txt", "swift-test-quarantine.txt"})
HEX40_RE = re.compile(r"^[0-9a-f]{40}$")


@dataclass
class FencedBlock:
    name: str
    start_idx: int  # line index of opening ```<name>
    end_idx: int    # line index of closing ```
    lines: list[str]


def git_blob_hash(path: Path) -> str:
    """Return the exact git blob SHA-1 hex digest for a regular file or symlink."""
    if path.is_symlink():
        data = os.fsencode(os.readlink(path))
    else:
        data = path.read_bytes()
    header = f"blob {len(data)}\0".encode("ascii")
    return hashlib.sha1(header + data).hexdigest()


def parse_fenced_blocks(lines: list[str]) -> dict[str, FencedBlock]:
    """Locate named fenced code blocks (` ```name ` ... ` ``` `) in PROVENANCE.md."""
    blocks: dict[str, FencedBlock] = {}
    i = 0
    while i < len(lines):
        line = lines[i]
        if line.startswith("```") and len(line) > 3 and not line[3:].startswith("`"):
            name = line[3:].strip()
            start = i
            j = i + 1
            while j < len(lines) and lines[j] != "```":
                j += 1
            if j < len(lines) and name not in blocks:
                blocks[name] = FencedBlock(
                    name=name,
                    start_idx=start,
                    end_idx=j,
                    lines=lines[start + 1 : j],
                )
            i = j + 1
        else:
            i += 1
    return blocks


def list_working_tree_paths(repo: Path, rel_dir: str) -> list[str]:
    """List tracked + untracked non-ignored files under `<repo>/<rel_dir>` that exist on disk."""
    proc = subprocess.run(
        ["git", "-C", str(repo), "ls-files", "-co", "--exclude-standard", "--", rel_dir],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"git ls-files failed for {rel_dir}: {proc.stderr.strip()}")
    prefix = rel_dir.rstrip("/") + "/"
    seen: set[str] = set()
    out: list[str] = []
    for raw in proc.stdout.splitlines():
        if not raw.startswith(prefix):
            continue
        rel = raw[len(prefix) :]
        if rel in EXEMPT_FILENAMES or rel in seen:
            continue
        full = repo / rel_dir / rel
        if os.path.lexists(full):
            seen.add(rel)
            out.append(rel)
    out.sort()
    return out


def validate_symlinks(
    repo: Path,
    rel_dir: str,
    working_paths: list[str],
    manifest_paths: set[str],
) -> list[str]:
    """Validate that every symlink under `<dir>/` resolves to a manifest-listed file inside `<dir>/`."""
    errors: list[str] = []
    dir_real = os.path.realpath(repo / rel_dir)
    dir_prefix = dir_real.rstrip(os.sep) + os.sep
    for rel in working_paths:
        full = repo / rel_dir / rel
        if not full.is_symlink():
            continue
        tgt = os.path.realpath(full)
        if not os.path.isfile(tgt):
            errors.append(f"dangling link: {rel_dir}/{rel}")
            continue
        if not tgt.startswith(dir_prefix):
            errors.append(f"link leaves {rel_dir}/: {rel_dir}/{rel}")
            continue
        tgt_rel = tgt[len(dir_prefix) :].replace(os.sep, "/")
        if tgt_rel not in manifest_paths:
            errors.append(f"link target not in manifest: {rel_dir}/{rel} -> {tgt_rel}")
    return errors


def parse_manifest_entries(block: FencedBlock, prov_rel: str) -> tuple[list[tuple[str, str]], list[str]]:
    entries: list[tuple[str, str]] = []
    errors: list[str] = []
    seen: set[str] = set()
    for idx, line in enumerate(block.lines, start=1):
        if "  " not in line:
            errors.append(f"{prov_rel}: malformed manifest line {idx}: {line!r}")
            continue
        digest, path = line.split("  ", 1)
        if not HEX40_RE.match(digest) or not path:
            errors.append(f"{prov_rel}: invalid manifest entry at line {idx}: {line!r}")
            continue
        if path in seen:
            errors.append(f"{prov_rel}: duplicate manifest entry: {path}")
            continue
        seen.add(path)
        entries.append((digest, path))
    return entries, errors


def parse_added_entries(block: FencedBlock | None, prov_rel: str) -> tuple[list[str], list[str]]:
    if block is None:
        return [], []
    entries: list[str] = []
    errors: list[str] = []
    seen: set[str] = set()
    for line in block.lines:
        path = line.strip()
        if not path:
            continue
        if path in seen:
            errors.append(f"{prov_rel}: duplicate added entry: {path}")
            continue
        seen.add(path)
        entries.append(path)
    return entries, errors


def check_dir(repo: Path, rel_dir: str) -> list[str]:
    prov_path = repo / rel_dir / "PROVENANCE.md"
    prov_rel = f"{rel_dir}/PROVENANCE.md"
    if not prov_path.is_file():
        return [f"missing {prov_rel}"]

    lines = prov_path.read_text(encoding="utf-8").splitlines()
    blocks = parse_fenced_blocks(lines)
    manifest_block = blocks.get("manifest")
    if manifest_block is None or not manifest_block.lines:
        return [f"{prov_rel} has no manifest"]

    manifest_entries, errors = parse_manifest_entries(manifest_block, prov_rel)
    added_entries, added_errors = parse_added_entries(blocks.get("added"), prov_rel)
    errors.extend(added_errors)

    manifest_paths = [p for _, p in manifest_entries]
    if manifest_paths != sorted(manifest_paths):
        errors.append(f"{prov_rel}: manifest block is not sorted in ASCII/C order")

    manifest_set = set(manifest_paths)
    added_set = set(added_entries)
    overlap = sorted(manifest_set & added_set)
    for p in overlap:
        errors.append(f"{prov_rel}: path listed in both manifest and added: {p}")

    # Verify manifest entries against disk
    for want_hash, rel in manifest_entries:
        full = repo / rel_dir / rel
        if not (full.is_symlink() or full.is_file()):
            errors.append(f"missing: {rel_dir}/{rel}")
            continue
        got_hash = git_blob_hash(full)
        if got_hash != want_hash:
            errors.append(f"modified: {rel_dir}/{rel} (manifest={want_hash}, actual={got_hash})")

    # Verify added entries exist as files on disk
    for rel in added_entries:
        full = repo / rel_dir / rel
        if not full.is_file():
            errors.append(f"missing added: {rel_dir}/{rel}")

    # Verify no extra untracked/tracked non-ignored files
    working_paths = list_working_tree_paths(repo, rel_dir)
    for rel in working_paths:
        if rel not in manifest_set and rel not in added_set:
            errors.append(f"extra: {rel_dir}/{rel}")

    # Verify symlinks resolve inside dir to manifest-listed files
    errors.extend(validate_symlinks(repo, rel_dir, working_paths, manifest_set))
    return errors


def write_dir(repo: Path, rel_dir: str) -> tuple[bool, list[str], str]:
    """Deterministically sync `<rel_dir>/PROVENANCE.md` in place.

    Returns `(changed, errors, summary)`.
    """
    prov_path = repo / rel_dir / "PROVENANCE.md"
    prov_rel = f"{rel_dir}/PROVENANCE.md"
    if not prov_path.is_file():
        return False, [f"missing {prov_rel}"], ""

    raw_text = prov_path.read_text(encoding="utf-8")
    trailing_newline = raw_text.endswith("\n")
    lines = raw_text.splitlines()
    blocks = parse_fenced_blocks(lines)
    manifest_block = blocks.get("manifest")
    if manifest_block is None:
        return False, [f"{prov_rel} has no manifest"], ""

    manifest_entries, errors = parse_manifest_entries(manifest_block, prov_rel)
    added_block = blocks.get("added")
    added_entries, added_errors = parse_added_entries(added_block, prov_rel)
    errors.extend(added_errors)
    if errors:
        return False, errors, ""

    working_paths = list_working_tree_paths(repo, rel_dir)
    working_set = set(working_paths)

    old_manifest_map = {p: h for h, p in manifest_entries}
    old_added_set = set(added_entries)

    # 1. Refresh existing manifest entries that still exist on disk; drop deleted ones.
    new_manifest_map: dict[str, str] = {}
    updated_hashes = 0
    removed_manifest = 0
    for old_hash, rel in manifest_entries:
        full = repo / rel_dir / rel
        if rel in working_set and (full.is_symlink() or full.is_file()):
            new_hash = git_blob_hash(full)
            if new_hash != old_hash:
                updated_hashes += 1
            new_manifest_map[rel] = new_hash
        else:
            removed_manifest += 1

    # 2. Refresh existing added entries (preserving order); drop deleted ones.
    new_added: list[str] = []
    removed_added = 0
    for rel in added_entries:
        if rel in new_manifest_map:
            removed_added += 1
            continue
        full = repo / rel_dir / rel
        if rel in working_set and full.is_file():
            new_added.append(rel)
        else:
            removed_added += 1

    # 3. Route newly discovered files to `added` (if block exists), else `manifest`.
    added_new_count = 0
    for rel in working_paths:
        if rel in new_manifest_map or rel in old_added_set:
            continue
        if added_block is not None:
            new_added.append(rel)
        else:
            new_manifest_map[rel] = git_blob_hash(repo / rel_dir / rel)
        added_new_count += 1

    # 4. Validate symlinks against the resulting manifest before writing.
    symlink_errors = validate_symlinks(repo, rel_dir, working_paths, set(new_manifest_map.keys()))
    if symlink_errors:
        return False, symlink_errors, ""

    new_manifest_lines = [f"{new_manifest_map[p]}  {p}" for p in sorted(new_manifest_map.keys())]

    # 5. Reassemble file lines preserving every non-block line verbatim.
    replacements: list[tuple[int, int, list[str]]] = [
        (manifest_block.start_idx, manifest_block.end_idx, new_manifest_lines),
    ]
    if added_block is not None:
        replacements.append((added_block.start_idx, added_block.end_idx, new_added))
    replacements.sort(key=lambda item: item[0], reverse=True)

    out_lines = list(lines)
    for start_idx, end_idx, body in replacements:
        out_lines[start_idx + 1 : end_idx] = body

    new_text = "\n".join(out_lines) + ("\n" if trailing_newline else "")
    changed = new_text != raw_text
    if changed:
        prov_path.write_text(new_text, encoding="utf-8")

    summary = (
        f"{prov_rel}: {'updated' if changed else 'unchanged'} "
        f"(manifest={len(new_manifest_lines)}, added={len(new_added)}, "
        f"rehashed={updated_hashes}, new={added_new_count}, "
        f"removed_manifest={removed_manifest}, removed_added={removed_added})"
    )
    return changed, [], summary


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Deterministic PROVENANCE.md checker and synchronizer."
    )
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument(
        "--check",
        action="store_true",
        help="Verify PROVENANCE.md matches the working tree; exit non-zero on drift.",
    )
    mode.add_argument(
        "--write",
        action="store_true",
        help="Deterministically update PROVENANCE.md in place while preserving prose/headers.",
    )
    parser.add_argument(
        "--dir",
        action="append",
        dest="dirs",
        help="Vendored directory relative to repo root (repeatable; default: noop-android).",
    )
    parser.add_argument(
        "--all",
        action="store_true",
        help="Operate on all vendored directories (noop-android, noop-relay, third_party/whoop-rs-sim).",
    )
    parser.add_argument(
        "--repo",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="Repository root path (defaults to parent of scripts/).",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    repo = args.repo.resolve()
    if args.all:
        dirs = list(ALL_VENDORED_DIRS)
    elif args.dirs:
        dirs = [d.rstrip("/") for d in args.dirs]
    else:
        dirs = list(DEFAULT_DIRS)

    failed = False
    for rel_dir in dirs:
        if args.check:
            errs = check_dir(repo, rel_dir)
            if errs:
                for err in errs:
                    print(err)
                failed = True
            else:
                print(f"ok: {rel_dir}/PROVENANCE.md")
        else:
            _, errs, summary = write_dir(repo, rel_dir)
            if errs:
                for err in errs:
                    print(err, file=sys.stderr)
                failed = True
            else:
                print(summary)

    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
