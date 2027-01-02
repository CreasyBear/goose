#!/usr/bin/env python3
"""Release, privacy, binary, and archive hygiene scanner for Goose.

Standard library only (`python3 -S`). Supports three modes:
  1. Repo hygiene check (default, used by `./scripts/check release-hygiene`):
       python3 scripts/release_hygiene.py [--repo-root DIR] [--assets DIR] [--deny-file FILE]
  2. Public-export tree gate (used by `scripts/export_public.sh`):
       python3 -I -S scripts/release_hygiene.py tree IDENTITY_FILE DENY_FILE PUBLIC_REPO ALLOW_NEUTRAL TREE_DIR
  3. Public-export release-assets gate & staging (used by `scripts/export_public.sh --attach-assets`):
       python3 -I -S scripts/release_hygiene.py assets IDENTITY_FILE DENY_FILE PUBLIC_REPO ALLOW_NEUTRAL SRC STAGE SHA TREE

Character classes keep leak patterns from matching this script's own source when scanned.
"""

from __future__ import annotations

import argparse
import fnmatch
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

REPO_ROOT = Path(__file__).resolve().parents[1]
PUBLIC_REPO_DEFAULT = "CreasyBear/goose"

# Personal data, workspace and secret patterns. Each carries lowercase needles so regexes only run when a needle hits.
BASE_PATTERNS: Tuple[Tuple[str, re.Pattern[str], Tuple[str, ...]], ...] = (
    ("home path", re.compile(r"/User[s]/[^\s/\"'`<>]+|/hom[e]/[a-z][a-z0-9_-]*/"), ("/users/", "/home/")),
    ("workspace", re.compile(r"\bruns/way[-]out\b|\.orc[a]/|(?<![.\w-])[Oo]rc[a](?![\w-])|orca_session_i[d]"
                             r"|\b(?:task|ctx|dispatch)_[0-9a-f]{12}\b"), ("runs/way", "or" "ca", "task_", "ctx_", "dispatch_")),
    ("personal data", re.compile(r"my_whoop_dat[a]"), ("my_whoop",)),
    ("secret", re.compile(r"\bgh[pousr]_[A-Za-z0-9]{30,}|\bgithub_pa[t]_[A-Za-z0-9_]{20,}|-----BEGIN (?:[A-Z0-9]+ )*PRIVAT[E] KEY-----"
                          r"|\bAKI[A][0-9A-Z]{16}\b|\bxox[abprs]-[A-Za-z0-9-]{10,}"),
     ("ghp_", "gho_", "ghu_", "ghs_", "ghr_", "github_pa", "private key", "akia", "xox")),
    ("personal email", re.compile(r"(?<=[A-Za-z0-9._%+-])@(?:gmai[l]|googlemai[l]|iclou[d]|m[e]|ma[c]|hotmai[l]|outloo[k]"
                                  r"|liv[e]|yaho[o]|aol|gm[x]|proto[n]|protonmai[l]|p[m])\.(?:com|me|net|ch)\b", re.I), ("@",)),
)

GENERIC_IDENTITY_TERMS = {
    "demo", "github", "runner", "root", "user", "admin", "ubuntu", "build", "test", "nobody",
    "noreply", "goose", "web-flow", "unknown",
}

# Reviewed, line-level exemptions: (path glob, literal regex removed before re-scanning).
TEXT_EXEMPT: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("core/NoopLocalAccess/Tests/*", re.compile(r"/User[s]/exampl[e](?=[/\"])")),
    ("core/StrandImport/Tests/*", re.compile(r"my_whoop_dat[a]_\d{4}_\d{2}_\d{2}/")),
)

# Reviewed, asset-only binary exemptions: exact APK member path + exact upstream CI build-runner prefix in prebuilt
# third-party libraries (Swift.org Android SDK runtime and JitPack tesseract4android AAR).
ASSET_EXEMPT: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("goose-*-android.apk!lib/arm64-v8a/libFoundationXML.so(strings)",
     re.compile(r"/hom[e]/build-user/build/sdk_root/")),
    ("goose-*-android.apk!lib/arm64-v8a/libtesseract.so(strings)",
     re.compile(r"/hom[e]/jitpack/build/tesseract4android/")),
)

# Reviewed exact-path binary/archive exemptions (their contents are still scanned).
BINARY_EXEMPT = frozenset({
    "android/gradle/wrapper/gradle-wrapper.jar",
    "core/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/android-v1.noopbak",
    "core/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/apple-v1.noopbak",
    "testdata/parity_cases/biohack_store/android_synthetic_noopbak.zip",
    "core/StrandImport/Tests/StrandImportTests/Resources/lift_program_filled.xlsx",
    "core/StrandImport/Tests/StrandImportTests/Resources/lift_program_tabs_reordered.xlsx",
})

FORBIDDEN_NAME = re.compile(
    r"(?:^|/)(?:\.DS_Store|Local\.xcconfig|\.git|\.env(?:\..*)?|keystore\.properties)$"
    r"|(?:^|/)my_whoop_dat[a][^/]*$"
    r"|\.(?:noopbak|apk|aab|ipa|so|aar|jar|dex|keystore|jks|p12|pfx|mobileprovision|provisionprofile|cer|p8|pem|key"
    r"|zip|sqlite3?|db|xlsx?|gz|tgz|tar|bz2|xz|7z|zst)$",
    re.I,
)

COMPRESSED_MAGIC: Tuple[Tuple[bytes, str], ...] = (
    (b"\x1f\x8b", "gzip"),
    (b"BZh", "bzip2"),
    (b"\xfd7zXZ\x00", "xz"),
    (b"\x28\xb5\x2f\xfd", "zstd"),
    (b"7z\xbc\xaf\x27\x1c", "7z"),
)

# Private-only dev trees skipped in local `repo` mode until single-repo cutover removes them.
PRIVATE_DEV_PREFIXES = (
    "factories/",
    ".agents/",
    ".claude/",
    "docs/behaviour/",
    "docs/register/",
    "docs/public/",
    "runs/",
)
PRIVATE_DEV_FILES = frozenset({"docs/plan_dag.md"})

STRINGS_RE = re.compile(rb"[\x20-\x7e]{6,}")
GPL_RE = re.compile(r"GNU (?:Affero |Lesser )?General Public Licen[cs]e|SPDX-License-Identifier:\s*(?:A|L)?GPL")
IOS_BLOB = re.compile(r"\.(?:apk|so|aar|a|dylib|jar|dex|xcframework|framework)$")
REQUIRED_NOTICES = ("Copyright 2026 NoopApp", "Copyright 2026 DX23876 (NOOP Forge)")
FTO_FENCE = "FTO invariants (engineering guardrails, not legal advice)"
ASSET_NAME_RE = re.compile(
    r"^goose-(?P<ver>\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)-(?P<kind>android\.apk|ios-unsigned\.ipa|ios-noext\.ipa)$"
)

EXPORT_ALLOWED_ROOTS = frozenset({
    ".gitignore", "README.md", "ARCHITECTURE.md", "AGENTS.md",
    "LICENSE", "NOTICE", "ATTRIBUTION.md", "DISCLAIMER.md",
    "android", "assets_src", "core", "docs", "ios", "scripts", "spec", "testdata", "third_party",
    "tools", "altstore-source.json", ".github",
})
EXPORT_REQUIRED_FILES = (
    "README.md", "ARCHITECTURE.md", "AGENTS.md",
    "LICENSE", "NOTICE", "ATTRIBUTION.md", "DISCLAIMER.md", ".gitignore",
    "altstore-source.json", ".github/workflows/ios-release.yml",
    "docs/UPSTREAM.md",
    "ios/GooseiOS.yml", "ios/Config/Goose.xcconfig",
    "scripts/prepare-ios-sideload-app.sh", "spec/design-tokens.json",
    "scripts/check", "scripts/export_public.sh", "scripts/release_hygiene.py", "scripts/update_altstore_source.py",
)


def _usable_identity(term: str, public_owner: str) -> bool:
    low = term.lower()
    return (
        len(term) >= 4
        and low not in GENERIC_IDENTITY_TERMS
        and low != public_owner
        and not low.endswith(("@example.com", "noreply.github.com", ".local", ".invalid"))
        and low != "noreply@github.com"
    )


def build_patterns(
    *,
    identity_file: Optional[Path] = None,
    deny_file: Optional[Path] = None,
    public_repo: str = PUBLIC_REPO_DEFAULT,
    allow_neutral: bool = True,
) -> Tuple[List[Tuple[str, re.Pattern[str], Optional[Tuple[str, ...]]]], int]:
    """Return (patterns, derived_term_count). Raises ValueError when neutral env is refused."""
    public_owner = public_repo.split("/")[0].lower()
    patterns: List[Tuple[str, re.Pattern[str], Optional[Tuple[str, ...]]]] = list(BASE_PATTERNS)
    derived: set = set()
    owner_terms = 0
    if identity_file is not None and identity_file.is_file():
        for raw in identity_file.read_text(encoding="utf-8", errors="replace").splitlines():
            source, _, term = raw.partition("\t")
            term = term.strip()
            if not _usable_identity(term, public_owner):
                continue
            derived.add(("i", re.escape(term), term.lower()))
            owner_terms += int(source in ("name", "email"))
            if "@" in term:
                local = term.split("@")[0]
                if len(local) >= 5 and _usable_identity(local, public_owner):
                    derived.add(("w", re.escape(local), local.lower()))
            elif " " in term:
                for token in term.split():
                    if _usable_identity(token, public_owner):
                        derived.add(("w", re.escape(token), token.lower()))
    deny_terms = 0
    if deny_file is not None and deny_file.is_file():
        for raw in deny_file.read_text(encoding="utf-8", errors="replace").splitlines():
            if raw.strip() and not raw.lstrip().startswith("#"):
                derived.add(("i", raw.strip(), None))
                deny_terms += 1
    if owner_terms == 0 and deny_terms == 0 and not allow_neutral:
        raise ValueError(
            "NEUTRAL ENVIRONMENT: no owner name or personal git identity could be derived here, and no "
            "GOOSE_EXPORT_DENY_FILE is set, so the owner-identity grep would check nothing. Set GOOSE_EXPORT_DENY_FILE "
            "to an out-of-tree file of \\b-wrapped owner names and addresses, or pass --allow-neutral-env if intended."
        )
    for kind, expr, needle in sorted(derived, key=lambda d: (d[0], d[1])):
        patterns.append((
            "owner identity",
            re.compile(rf"\b{expr}\b" if kind == "w" else expr, re.I),
            (needle,) if needle else None,
        ))
    return patterns, len(derived)


class HygieneScanner:
    def __init__(self, mode: str, patterns: Sequence[Tuple[str, re.Pattern[str], Optional[Tuple[str, ...]]]]) -> None:
        self.mode = mode
        self.patterns = patterns
        self.failures: List[str] = []
        self._seen: set = set()
        self.used_exempt: set = set()
        self.pii_hits = 0

    def fail(self, kind: str, msg: str, key: object = None) -> None:
        k = key if key is not None else msg
        if k not in self._seen:
            self._seen.add(k)
            self.failures.append(f"[{kind}] {msg}")

    def wanted(self, text: str) -> bool:
        low = text.lower()
        return any(
            (needles is None or any(n in low for n in needles)) and rx.search(text)
            for _, rx, needles in self.patterns
        )

    def scan_lines(self, where: str, rel: str, lines: Iterable[Tuple[int, str]]) -> None:
        for lineno, line in lines:
            for label, rx, _ in self.patterns:
                # Signed Android APKs carry the public v0.2.0+ X.509 certificate in META-INF/*.RSA for upgrade
                # continuity; exempt only `owner identity` there while still scanning for home paths, secrets,
                # workspace terms, and emails.
                if self.mode == "assets" and label == "owner identity" and (
                    fnmatch.fnmatch(where, "goose-*-android.apk!META-INF/*.RSA(strings)")
                    or fnmatch.fnmatch(where, "goose-*-android.apk!META-INF/*.RSA")
                ):
                    continue
                if not rx.search(line):
                    continue
                rest = line
                for i, (glob, ex) in enumerate(TEXT_EXEMPT):
                    if lineno and fnmatch.fnmatch(rel, glob) and ex.search(rest):
                        rest = ex.sub("", rest)
                        self.used_exempt.add(i)
                if self.mode == "assets" and lineno == -1:
                    for glob, ex in ASSET_EXEMPT:
                        if fnmatch.fnmatch(where, glob) and ex.search(rest):
                            rest = ex.sub("", rest)
                m = rx.search(rest)
                if m:
                    self.pii_hits += 1
                    snippet = rest[max(0, m.start() - 20):m.end() + 20].strip()
                    self.fail("pii", f"{where}:{lineno}: {label}: …{snippet}…", key=("pii", where, lineno))

    def scan_bytes(self, where: str, rel: str, data: bytes, depth: int = 0) -> None:
        """Scan text line by line, binaries via printable strings, and zips (apk/ipa/xlsx/…) member by member."""
        if depth < 3 and data[:4] == b"PK\x03\x04":
            try:
                with zipfile.ZipFile(io.BytesIO(data)) as z:
                    for info in z.infolist():
                        self.scan_lines(where, rel, [(0, info.filename)])
                        if not info.is_dir():
                            self.scan_bytes(f"{where}!{info.filename}", rel, z.read(info), depth + 1)
                return
            except (zipfile.BadZipFile, NotImplementedError, RuntimeError):
                self.fail("binary", f"{where}: unreadable zip archive")
                return
        if b"\0" not in data[:8192]:
            text = data.decode("utf-8", errors="replace")
            if self.wanted(text):
                self.scan_lines(where, rel, enumerate(text.split("\n"), 1))
        else:
            strings = "\n".join(s.decode("ascii") for s in STRINGS_RE.findall(data))
            if self.wanted(strings):
                self.scan_lines(f"{where}(strings)", "", [(-1, s) for s in strings.split("\n")])

    def capped_failures(self) -> List[str]:
        if self.pii_hits <= 40:
            return list(self.failures)
        shown = [f for f in self.failures if not f.startswith("[pii]")] + [
            f for f in self.failures if f.startswith("[pii]")
        ][:40]
        return shown + [f"[pii] ... {self.pii_hits - 40} more hit(s)"]


def digest_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _check_binaries_symlinks_and_leaks(
    scanner: HygieneScanner, root: Path, files: Sequence[Path], rels: Sequence[str], *, strict_layout: bool
) -> None:
    rel_set = set(rels)
    for r in rels:
        if strict_layout and r.split("/")[0] in ("runs", "factories"):
            scanner.fail("layout", f"private tree exported: {r}")
        if FORBIDDEN_NAME.search(r) and r not in BINARY_EXEMPT:
            scanner.fail("binary", f"forbidden file (binary, archive, database, signing material, backup or private config): {r}")
    for p in files:
        r = p.relative_to(root).as_posix()
        if p.is_symlink() or r in BINARY_EXEMPT or FORBIDDEN_NAME.search(r):
            continue
        with p.open("rb") as f:
            head = f.read(6)
        for magic, kind in COMPRESSED_MAGIC:
            if head.startswith(magic) and (kind != "bzip2" or head[3:4] in b"123456789"):
                scanner.fail("binary", f"forbidden file ({kind} compressed stream, whatever its name): {r}")
    for r in sorted(BINARY_EXEMPT):
        if r not in rel_set:
            scanner.fail("binary", f"stale exemption, file not exported: {r}")

    real_root = os.path.realpath(root) + os.sep
    for p in files:
        if p.is_symlink():
            target = os.path.realpath(p)
            if not target.startswith(real_root) or not os.path.exists(target):
                scanner.fail("symlink", f"{p.relative_to(root).as_posix()} -> {os.readlink(p)} leaves the tree or dangles")

    for p in files:
        rel = p.relative_to(root).as_posix()
        scanner.scan_lines(rel, rel, [(0, rel)])
        if p.is_symlink():
            scanner.scan_lines(rel, rel, [(0, os.readlink(p))])
        elif p.is_file():
            scanner.scan_bytes(rel, rel, p.read_bytes())

    for i, (glob, _) in enumerate(TEXT_EXEMPT):
        if i not in scanner.used_exempt:
            scanner.fail("pii", f"stale text exemption, nothing matched: {glob}")


def _check_licence_and_fto(scanner: HygieneScanner, root: Path, rels: Sequence[str], *, check_root_notices: bool) -> None:
    del check_root_notices
    for r in ("LICENSE", "NOTICE"):
        text = (root / r).read_text(encoding="utf-8", errors="replace") if (root / r).is_file() else ""
        for n in REQUIRED_NOTICES:
            if n not in text:
                scanner.fail("licence", f"{r} lacks `{n}`")
    for r in ("ATTRIBUTION.md", "DISCLAIMER.md", "docs/UPSTREAM.md"):
        if not (root / r).is_file() or (root / r).stat().st_size == 0:
            scanner.fail("licence", f"{r} is missing or empty")
    for r in rels:
        if not re.match(r"ios/GooseiOS[^/]*/", r):
            continue
        if IOS_BLOB.search(r):
            scanner.fail("licence", f"binary blob in the iOS tree: {r}")
        if r.endswith("/HevyRoutineWriter.swift"):
            scanner.fail("fto", f"routine writer compiled into iOS: {r}")
        p = root / r
        if p.is_file() and not p.is_symlink() and GPL_RE.search(p.read_text(encoding="utf-8", errors="replace")):
            scanner.fail("licence", f"GPL/AGPL licence header in the iOS tree: {r}")
    spec = root / "ios/GooseiOS.yml"
    if spec.is_file() and "HevyRoutineWriter" in spec.read_text(encoding="utf-8"):
        scanner.fail("fto", "GooseiOS.yml names HevyRoutineWriter")
    analytics = root / "core/StrandAnalytics/Sources"
    scorer = analytics / "StrandAnalytics/StrainScorer.swift"
    effort = root / "android/app/src/main/java/com/noop/analytics/EffortScore.kt"
    for p in (scorer, effort):
        if not p.is_file() or FTO_FENCE not in p.read_text(encoding="utf-8"):
            scanner.fail("fto", f"{p.relative_to(root).as_posix()} lacks the `{FTO_FENCE}` fence comment")
    if scorer.is_file() and re.search(r"[Cc]yclePhase", scorer.read_text(encoding="utf-8")):
        scanner.fail("fto", "StrainScorer.swift reads cycle phase")
    for p in sorted(analytics.rglob("*.swift")) if analytics.is_dir() else []:
        text = p.read_text(encoding="utf-8", errors="replace")
        if re.search(r"[Cc]yclePhase", text) and re.search(r"\bStrainScorer\b|\bstrainScore\b|\bcomputeStrain\b", text):
            scanner.fail("fto", f"{p.relative_to(root).as_posix()} mixes cycle phase into strain computation")


def scan_export_tree(
    tree: Path,
    patterns: Sequence[Tuple[str, re.Pattern[str], Optional[Tuple[str, ...]]]],
) -> Tuple[List[str], int]:
    """Full strict public-export tree scan (layout allowlist + binary/magic + symlink + leak + licence/FTO)."""
    scanner = HygieneScanner("tree", patterns)
    files: List[Path] = []
    for dirpath, dirnames, filenames in os.walk(tree):
        for name in dirnames + filenames:
            p = Path(dirpath) / name
            if p.is_symlink() or p.is_file():
                files.append(p)
    rels = sorted(p.relative_to(tree).as_posix() for p in files)
    rel_set = set(rels)

    for top in sorted({r.split("/")[0] for r in rels} - EXPORT_ALLOWED_ROOTS):
        scanner.fail("layout", f"not allowlisted: {top}")
    for r in EXPORT_REQUIRED_FILES:
        if r not in rel_set:
            scanner.fail("layout", f"missing required file: {r}")
    for r in rels:
        if r.startswith(".github/") and r not in (".github/workflows/ios-release.yml", ".github/workflows/ios.yml"):
            scanner.fail("layout", f"not allowlisted: {r}")

    _check_binaries_symlinks_and_leaks(scanner, tree, files, rels, strict_layout=True)
    _check_licence_and_fto(scanner, tree, rels, check_root_notices=True)
    return scanner.capped_failures(), len(rels)


def _repo_public_files(root: Path) -> List[Path]:
    proc = subprocess.run(
        ["git", "-C", str(root), "ls-files", "-co", "--exclude-standard", "-z"],
        capture_output=True, check=False,
    )
    if proc.returncode == 0 and (root / ".git").exists():
        raw_rels = sorted({p for p in proc.stdout.decode("utf-8").split("\0") if p and os.path.lexists(root / p)})
    else:
        raw_rels = []
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames[:] = sorted(d for d in dirnames if d not in (".git", ".build", ".gradle", "build"))
            for name in sorted(filenames):
                raw_rels.append((Path(dirpath) / name).relative_to(root).as_posix())
    out: List[Path] = []
    for rel in raw_rels:
        if rel in PRIVATE_DEV_FILES or any(rel.startswith(pref) for pref in PRIVATE_DEV_PREFIXES):
            continue
        p = root / rel
        if p.is_symlink() or p.is_file():
            out.append(p)
    return out


def scan_repo_tree(
    root: Path,
    patterns: Sequence[Tuple[str, re.Pattern[str], Optional[Tuple[str, ...]]]],
) -> Tuple[List[str], int]:
    """Scan public-scope files of a working repository checkout."""
    scanner = HygieneScanner("tree", patterns)
    files = _repo_public_files(root)
    rels = sorted(p.relative_to(root).as_posix() for p in files)
    _check_binaries_symlinks_and_leaks(scanner, root, files, rels, strict_layout=False)
    _check_licence_and_fto(scanner, root, rels, check_root_notices=False)
    return scanner.capped_failures(), len(rels)


def scan_assets(
    src: Path,
    patterns: Sequence[Tuple[str, re.Pattern[str], Optional[Tuple[str, ...]]]],
    *,
    stage: Optional[Path] = None,
    sha: str = "",
    tree: Optional[Path] = None,
    public_repo: str = PUBLIC_REPO_DEFAULT,
) -> Tuple[List[str], int, Optional[str]]:
    """Validate and scan release assets (APK, IPA, gate_receipt.json); optionally stage + emit SHA256SUMS/manifest."""
    scanner = HygieneScanner("assets", patterns)
    picked: Dict[str, Path] = {}
    versions: set = set()
    for p in sorted(src.iterdir()):
        if p.name in ("SHA256SUMS.txt", "export_manifest.json"):
            continue
        if p.is_symlink() or not p.is_file():
            scanner.fail("assets", f"not a regular file: {p.name}")
            continue
        if p.name == "gate_receipt.json":
            try:
                json.loads(p.read_text(encoding="utf-8"))
            except ValueError as e:
                scanner.fail("assets", f"gate_receipt.json is not JSON: {e}")
            picked["gate_receipt.json"] = p
            scanner.scan_bytes(p.name, "", p.read_bytes())
            continue
        m = ASSET_NAME_RE.match(p.name)
        if not m:
            scanner.fail("assets", f"unexpected file in the assets directory: {p.name}")
            continue
        versions.add(m.group("ver"))
        if m.group("kind") in picked:
            scanner.fail("assets", f"two {m.group('kind')} assets")
            continue
        picked[m.group("kind")] = p
        try:
            with zipfile.ZipFile(p) as z:
                names = z.namelist()
        except zipfile.BadZipFile:
            scanner.fail("assets", f"{p.name} is not a zip archive")
            continue
        if m.group("kind") == "android.apk":
            if "AndroidManifest.xml" not in names:
                scanner.fail("assets", f"{p.name} has no AndroidManifest.xml")
        else:
            apps = {n.split("/")[1] for n in names if n.startswith("Payload/") and n.count("/") >= 2 and n.split("/")[1].endswith(".app")}
            if len(apps) != 1:
                scanner.fail("assets", f"{p.name} does not hold exactly one Payload/*.app")
            widget = any("/PlugIns/GooseiOSWidgets.appex/" in n for n in names)
            if m.group("kind") == "ios-unsigned.ipa" and not widget:
                scanner.fail("assets", f"{p.name} lost PlugIns/GooseiOSWidgets.appex (SideStore rule 4.6.4)")
            if m.group("kind") == "ios-noext.ipa" and any("/PlugIns/" in n for n in names):
                scanner.fail("assets", f"{p.name} still has PlugIns/")
            if any(n.endswith("embedded.mobileprovision") for n in names):
                scanner.fail("assets", f"{p.name} carries a provisioning profile: it must ship unsigned")
        scanner.scan_bytes(p.name, "", p.read_bytes())

    for need in ("android.apk", "ios-unsigned.ipa"):
        if need not in picked:
            scanner.fail("assets", f"missing goose-<ver>-{need}")
    if len(versions) > 1:
        scanner.fail("assets", f"assets disagree on the version: {sorted(versions)}")

    failures = scanner.capped_failures()
    if failures:
        return failures, len(picked), None

    version = next(iter(versions))
    if stage is not None:
        stage.mkdir(parents=True)
        assets = []
        for p in sorted(picked.values(), key=lambda q: q.name):
            shutil.copyfile(p, stage / p.name)
            assets.append({"name": p.name, "sha256": digest_file(stage / p.name), "size": (stage / p.name).stat().st_size})
        (stage / "SHA256SUMS.txt").write_text("".join(f"{a['sha256']}  {a['name']}\n" for a in assets), encoding="utf-8")
        if tree is not None:
            tree_lines = []
            for p in sorted(tree.rglob("*"), key=lambda q: q.relative_to(tree).as_posix()):
                if p.is_symlink():
                    tree_lines.append(f"link {p.relative_to(tree).as_posix()} {os.readlink(p)}")
                elif p.is_file():
                    tree_lines.append(f"file {p.relative_to(tree).as_posix()} {digest_file(p)}")
            manifest = {
                "schema": "goose-public-export-v1",
                "public_repo": public_repo,
                "source_commit": sha,
                "version": version,
                "tree_paths": len(tree_lines),
                "tree_sha256": hashlib.sha256("\n".join(tree_lines).encode("utf-8")).hexdigest(),
                "assets": assets,
            }
            (stage / "export_manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return [], len(picked), version


def _emit_result(prefix: str, mode: str, failures: Sequence[str], ok_line: str) -> int:
    if failures:
        print(f"{prefix}: {mode.upper()} FAIL ({len(failures)} problem(s))", file=sys.stderr)
        for f in failures:
            print(f"  FAIL {f}", file=sys.stderr)
        return 1
    print(ok_line)
    return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    args_list = list(sys.argv[1:] if argv is None else argv)
    # Direct subcommands used by scripts/export_public.sh:
    #   tree   IDENTITY DENY PUBLIC_REPO ALLOW_NEUTRAL TREE
    #   assets IDENTITY DENY PUBLIC_REPO ALLOW_NEUTRAL SRC STAGE SHA TREE
    if args_list and args_list[0] in ("tree", "assets"):
        mode = args_list[0]
        if len(args_list) < 6:
            print(f"release_hygiene: {mode} requires identity, deny, public_repo, allow_neutral, and target args", file=sys.stderr)
            return 2
        identity_file = Path(args_list[1])
        deny_file = Path(args_list[2])
        public_repo = args_list[3]
        allow_neutral = args_list[4] == "1"
        rest = args_list[5:]
        try:
            patterns, derived_count = build_patterns(
                identity_file=identity_file, deny_file=deny_file,
                public_repo=public_repo, allow_neutral=allow_neutral,
            )
        except ValueError as e:
            print(f"export_public: {e}", file=sys.stderr)
            return 1
        if mode == "tree":
            failures, count = scan_export_tree(Path(rest[0]), patterns)
            return _emit_result(
                "export_public", "tree", failures,
                f"export_public: gate PASS ({count} paths, {derived_count} derived identity term(s), "
                f"{len(BINARY_EXEMPT)} binary + {len(TEXT_EXEMPT)} text exemption(s), binaries and archives scanned)",
            )
        src, stage, sha, tree = Path(rest[0]), Path(rest[1]), rest[2], Path(rest[3])
        failures, count, version = scan_assets(src, patterns, stage=stage, sha=sha, tree=tree, public_repo=public_repo)
        return _emit_result(
            "export_public", "assets", failures,
            f"export_public: assets PASS ({count} file(s), version {version}, contents scanned)",
        )

    parser = argparse.ArgumentParser(description="Goose release, privacy, binary, and archive hygiene scanner.")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT, help="Repository root to scan")
    parser.add_argument("--assets", type=Path, default=None, help="Optional directory of release APK/IPA assets to scan")
    parser.add_argument("--deny-file", type=Path, default=None, help="Optional out-of-tree owner deny regex file")
    args = parser.parse_args(args_list)

    deny_path = args.deny_file or (Path(os.environ["GOOSE_EXPORT_DENY_FILE"]) if os.environ.get("GOOSE_EXPORT_DENY_FILE") else None)
    if deny_path is not None and not deny_path.is_file():
        print(f"release_hygiene: FAIL deny file does not exist: {deny_path}", file=sys.stderr)
        return 1
    patterns, derived_count = build_patterns(deny_file=deny_path, allow_neutral=True)
    failures, count = scan_repo_tree(args.repo_root.resolve(), patterns)
    rc = _emit_result(
        "release_hygiene", "repo", failures,
        f"release_hygiene: PASS ({count} paths, {derived_count} deny term(s), "
        f"{len(BINARY_EXEMPT)} binary + {len(TEXT_EXEMPT)} text exemption(s))",
    )
    if rc != 0 or args.assets is None:
        return rc
    asset_failures, asset_count, version = scan_assets(args.assets.resolve(), patterns)
    return _emit_result(
        "release_hygiene", "assets", asset_failures,
        f"release_hygiene: assets PASS ({asset_count} file(s), version {version}, contents scanned)",
    )


if __name__ == "__main__":
    raise SystemExit(main())
