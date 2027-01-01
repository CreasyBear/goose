#!/usr/bin/env bash
# Neutral public export for the public Goose repository (R6 arch §5.4, R6-05c).
#
# Builds the public tree from `git archive <ref>` only (never the working tree, so an untracked or ignored file can
# never leak), keeps an explicit allowlist, and runs a fail-closed gate on the result before it is moved into place:
# personal-data / workspace-leak / secret grep, binary and signing-material scan, licence + FTO checks, symlink and
# provenance completeness, the iOS source guard and the AltStore source check. Nothing is pushed anywhere; publishing
# the tree is a separate, owner-approved step.
#
# Owner identity is never written in this file. The gate derives it at run time from the account running it (full
# name, home directory name), the git identity and history authors, and an optional out-of-tree deny file
# (GOOSE_EXPORT_DENY_FILE: one extended regex per line, matched case-insensitively). Where none of those yields an
# owner term (a CI runner, a fresh account) the export refuses unless --allow-neutral-env says that is intended.
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd -P)
PUBLIC_REPO="CreasyBear/goose"

REF=HEAD
ASSETS_DIR=""
FORCE=0
ALLOW_NEUTRAL=0
OUT_ARG=""

usage() {
  cat <<'EOF'
Usage: scripts/export_public.sh [--ref <git-ref>] [--attach-assets <assets-dir>] [--force] [--allow-neutral-env] <out-dir>

Writes the neutral public tree of <git-ref> (default HEAD) to <out-dir>, which must lie outside every git working
tree and be absent or empty (or hold an earlier export, replaced with --force).

Options:
  --ref REF              Commit to export (tracked files of that commit only).
  --attach-assets DIR    Also stage release assets from DIR into <out-dir>-release-assets/:
                         goose-<ver>-android.apk, goose-<ver>-ios-unsigned.ipa, optional goose-<ver>-ios-noext.ipa,
                         optional gate_receipt.json; writes SHA256SUMS.txt and export_manifest.json there.
  --force                Replace an earlier export in <out-dir> (it must hold altstore-source.json and noop-android/)
                         and its assets stage (it must hold export_manifest.json). Any other non-empty folder is refused.
  --allow-neutral-env    Export even when no owner identity term can be derived here (no full name, no personal
                         git identity) and no GOOSE_EXPORT_DENY_FILE is set. Prefer setting the deny file.
  -h, --help             Show this help.

Environment:
  GOOSE_EXPORT_DENY_FILE  Out-of-tree file of extra deny patterns: one extended regex per line, matched
                          case-insensitively and unanchored, so wrap names in \b...\b (`\bjane\b`, not `jane`, which
                          also hits words that merely contain it). Blank lines and `#` lines are skipped.
EOF
}

die() { echo "export_public: ERROR: $*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --ref) [ $# -ge 2 ] || die "--ref needs a value"; REF=$2; shift 2 ;;
    --attach-assets) [ $# -ge 2 ] || die "--attach-assets needs a directory"; ASSETS_DIR=$2; shift 2 ;;
    --force) FORCE=1; shift ;;
    --allow-neutral-env) ALLOW_NEUTRAL=1; shift ;;
    -h|--help) usage; exit 0 ;;
    --) shift
        [ $# -eq 0 ] || { [ $# -eq 1 ] && [ -z "$OUT_ARG" ]; } || die "only one <out-dir> may be given"
        [ $# -eq 0 ] || OUT_ARG=$1
        break ;;
    -*) echo "export_public: unknown option: $1" >&2; usage >&2; exit 2 ;;
    *) [ -z "$OUT_ARG" ] || die "only one <out-dir> may be given"; OUT_ARG=$1; shift ;;
  esac
done
[ -n "$OUT_ARG" ] || { usage >&2; exit 2; }

# The explicit allowlist. `noop-android/` is listed entry by entry (everything its PROVENANCE.md manifest covers, so the
# exported vendored tree stays complete), with Config/ narrowed to the shared Goose.xcconfig; the per-developer
# Local.xcconfig is never exported.
ALLOW=(
  .gitignore
  assets_src
  docs
  noop-android/ATTRIBUTION.md
  noop-android/Config/Goose.xcconfig
  noop-android/DISCLAIMER.md
  noop-android/GooseiOS
  noop-android/GooseiOS.yml
  noop-android/GooseiOSShared
  noop-android/GooseiOSTests
  noop-android/GooseiOSUITests
  noop-android/GooseiOSWidgets
  noop-android/LICENSE
  noop-android/NOTICE
  noop-android/PROVENANCE.md
  noop-android/Packages
  noop-android/Tools
  noop-android/android
  noop-android/docs
  noop-android/spec
  noop-android/strap-test-selectors.txt
  noop-android/swift-test-quarantine.txt
  noop-android/testdata
  noop-android/unit-test-exclusions.txt
  noop-relay
  scripts/check
  scripts/check_v3_invariants.py
  scripts/export_public.sh
  scripts/extract_xcresult_shots.py
  scripts/ios_package_unsigned.sh
  scripts/ios_screenshots.sh
  scripts/release_rc.sh
  scripts/sync_provenance.py
  scripts/update_altstore_source.py
  third_party
  tools
  altstore-source.json
  .github/workflows/ios-release.yml
  .github/workflows/ios.yml
)
# Tracked, but private-repo only: the root README is replaced by this template, which is not exported itself.
PUBLIC_README=docs/public/README.md
# The delivery plan names people and internal run folders; it is tracked for this repository only.
PRIVATE_PLAN=docs/plan_dag.md
# Internal register and parity-audit worklists: tracked in the dev repo only, never exported publicly.
PRIVATE_DOCS=(
  docs/public
  docs/register
  docs/behaviour
)

inside_git() {
  local answer
  answer=$(env -u GIT_DIR -u GIT_WORK_TREE git -C "$1" rev-parse --is-inside-work-tree --is-inside-git-dir 2>/dev/null) || return 1
  grep -qx true <<<"$answer"
}

# Absolute path of $1 (its parent must exist); refuse a target inside any git working tree.
resolve_out() {
  local path=$1 parent base
  parent=$(dirname "$path"); base=$(basename "$path")
  [ -d "$parent" ] || die "parent directory of $path does not exist"
  parent=$(cd "$parent" && pwd -P)
  case "$base" in .|..|/) die "refusing out-dir $path" ;; esac
  printf '%s/%s\n' "$parent" "$base"
}

# prepare_target DIR MARKER...: DIR may be replaced with --force only when every MARKER path exists in it.
prepare_target() {
  local dir=$1 probe marker
  shift
  probe=$dir; [ -d "$probe" ] || probe=$(dirname "$dir")
  inside_git "$probe" && die "$dir is inside a git working tree: export only outside every repository"
  if [ -e "$dir" ] || [ -L "$dir" ]; then
    [ -d "$dir" ] && [ ! -L "$dir" ] || die "$dir exists and is not a directory"
    if [ -n "$(ls -A "$dir")" ]; then
      [ "$FORCE" = 1 ] || die "$dir is not empty (pass --force to replace an earlier export)"
      [ "$dir" != / ] && [ "$dir" != "$HOME" ] && [ "$dir" != "$(cd "$HOME" && pwd -P)" ] || die "refusing to clear $dir"
      [ ! -e "$dir/.git" ] || die "$dir holds a .git: refusing to clear it"
      for marker in "$@"; do
        [ -e "$dir/$marker" ] || die "$dir is not an earlier Goose export (no $marker): refusing to clear it, even with --force"
      done
    fi
  fi
}

OUT=$(resolve_out "$OUT_ARG")
prepare_target "$OUT" altstore-source.json noop-android
ASSET_OUT=""
if [ -n "$ASSETS_DIR" ]; then
  [ -d "$ASSETS_DIR" ] || die "assets directory $ASSETS_DIR does not exist"
  ASSETS_DIR=$(cd "$ASSETS_DIR" && pwd -P)
  ASSET_OUT="$OUT-release-assets"
  prepare_target "$ASSET_OUT" export_manifest.json
fi

cd "$REPO_ROOT"
SHA=$(git rev-parse --verify --quiet "${REF}^{commit}") || die "not a commit: $REF"
for p in "${ALLOW[@]}" "$PUBLIC_README"; do
  git cat-file -e "$SHA:$p" 2>/dev/null || die "allowlisted path $p is missing at $SHA"
done

STAGE=$(mktemp -d "$(dirname "$OUT")/.goose-export.XXXXXX")
cleanup() { [ -n "${STAGE:-}" ] && rm -rf "$STAGE"; }
trap cleanup EXIT
TREE="$STAGE/tree"
mkdir -p "$TREE"

echo "export_public: $SHA -> $OUT"
git archive --format=tar "$SHA" -- "${ALLOW[@]}" | tar -x -f - -C "$TREE"
git show "$SHA:$PUBLIC_README" >"$TREE/README.md"
for d in "${PRIVATE_DOCS[@]}"; do
  rm -rf "$TREE/$d"
done
rm -f "$TREE/$PRIVATE_PLAN"
for f in LICENSE NOTICE; do
  if git cat-file -e "$SHA:$f" 2>/dev/null; then
    git show "$SHA:$f" >"$TREE/$f"
  else
    cp "$TREE/noop-android/$f" "$TREE/$f"
  fi
done

# Owner identity terms, derived here and kept out of the tree (see the header). Each line is `source<TAB>value`: only a
# full name or a personal git identity counts as an owner term; the home directory name is scanned for but alone does
# not make the environment non-neutral.
DENY="$STAGE/deny.txt"
{
  if command -v id >/dev/null 2>&1; then printf 'name\t%s\n' "$(id -F 2>/dev/null || true)"; fi
  printf 'name\t%s\n' "$(getent passwd "$(id -un 2>/dev/null)" 2>/dev/null | cut -d: -f5 | cut -d, -f1 || true)"
  printf 'home\t%s\n' "$(basename "${HOME:-/}")"
  printf 'name\t%s\n' "$(git config user.name || true)"
  printf 'email\t%s\n' "$(git config user.email || true)"
  git log --format=$'name\t%an%nemail\t%ae%nname\t%cn%nemail\t%ce' "$SHA" | sort -u
} 2>/dev/null >"$STAGE/identity.txt" || true
if [ -n "${GOOSE_EXPORT_DENY_FILE:-}" ]; then
  [ -f "$GOOSE_EXPORT_DENY_FILE" ] || die "GOOSE_EXPORT_DENY_FILE $GOOSE_EXPORT_DENY_FILE does not exist"
  cp "$GOOSE_EXPORT_DENY_FILE" "$DENY"
else
  : >"$DENY"
fi

# The gate, shared by the tree and the release assets: `gate.py tree TREE` or `gate.py assets SRC STAGE SHA TREE`.
GATE="$STAGE/gate.py"
cat >"$GATE" <<'PY'
import fnmatch, hashlib, io, json, os, re, shutil, sys, zipfile
from pathlib import Path

mode = sys.argv[1]
identity_file, deny_file, public_repo, allow_neutral = Path(sys.argv[2]), Path(sys.argv[3]), sys.argv[4], sys.argv[5] == "1"
args = sys.argv[6:]
failures, seen_failures = [], set()

def fail(kind, msg, key=None):
    key = key or msg
    if key not in seen_failures:  # one report per file:line and kind, however many patterns hit it (n-11)
        seen_failures.add(key)
        failures.append(f"[{kind}] {msg}")

# Personal data, workspace and secret patterns. Character classes keep each pattern from matching its own source line,
# since this script is exported too. Each carries lowercase needles: it only runs on text whose lowercase holds one.
PATTERNS = [
    ("home path", re.compile(r"/User[s]/[^\s/\"'`<>]+|/hom[e]/[a-z][a-z0-9_-]*/"), ("/users/", "/home/")),
    ("workspace", re.compile(r"\bruns/way[-]out\b|\.orc[a]/|(?<![.\w-])[Oo]rc[a](?![\w-])|orca_session_i[d]"
                             r"|\b(?:task|ctx|dispatch)_[0-9a-f]{12}\b"), ("runs/way", "or" "ca", "task_", "ctx_", "dispatch_")),
    ("personal data", re.compile(r"my_whoop_dat[a]"), ("my_whoop",)),
    ("secret", re.compile(r"\bgh[pousr]_[A-Za-z0-9]{30,}|\bgithub_pa[t]_[A-Za-z0-9_]{20,}|-----BEGIN (?:[A-Z0-9]+ )*PRIVAT[E] KEY-----"
                          r"|\bAKI[A][0-9A-Z]{16}\b|\bxox[abprs]-[A-Za-z0-9-]{10,}"),
     ("ghp_", "gho_", "ghu_", "ghs_", "ghr_", "github_pa", "private key", "akia", "xox")),
    ("personal email", re.compile(r"(?<=[A-Za-z0-9._%+-])@(?:gmai[l]|googlemai[l]|iclou[d]|m[e]|ma[c]|hotmai[l]|outloo[k]"
                                  r"|liv[e]|yaho[o]|aol|gm[x]|proto[n]|protonmai[l]|p[m])\.(?:com|me|net|ch)\b", re.I), ("@",)),
]
GENERIC = {"demo", "github", "runner", "root", "user", "admin", "ubuntu", "build", "test", "nobody", "noreply", "goose",
           "web-flow", "unknown"}
public_owner = public_repo.split("/")[0].lower()

def usable(term):
    low = term.lower()
    return len(term) >= 4 and low not in GENERIC and low != public_owner and \
        not low.endswith(("@example.com", "noreply.github.com", ".local", ".invalid")) and low != "noreply@github.com"

derived, owner_terms = set(), 0
for raw in identity_file.read_text(encoding="utf-8", errors="replace").splitlines():
    source, _, term = raw.partition("\t")
    term = term.strip()
    if not usable(term):
        continue
    derived.add(("i", re.escape(term), term.lower()))
    owner_terms += source in ("name", "email")
    if "@" in term:
        local = term.split("@")[0]
        if len(local) >= 5 and usable(local):
            derived.add(("w", re.escape(local), local.lower()))
    elif " " in term:
        for token in term.split():
            if usable(token):
                derived.add(("w", re.escape(token), token.lower()))
deny_terms = 0
for raw in deny_file.read_text(encoding="utf-8", errors="replace").splitlines():
    if raw.strip() and not raw.lstrip().startswith("#"):
        derived.add(("i", raw.strip(), None))
        deny_terms += 1
if owner_terms == 0 and deny_terms == 0 and not allow_neutral:
    print("export_public: NEUTRAL ENVIRONMENT: no owner name or personal git identity could be derived here, and no "
          "GOOSE_EXPORT_DENY_FILE is set, so the owner-identity grep would check nothing. Set GOOSE_EXPORT_DENY_FILE to an "
          "out-of-tree file of \\b-wrapped owner names and addresses, or pass --allow-neutral-env if that is intended.",
          file=sys.stderr)
    sys.exit(1)
# Tokens match as whole words in any case (`\bjane\b` catches `jane`, not `Janeiro`); whole terms match anywhere (N-2).
for kind, expr, needle in sorted(derived, key=lambda d: (d[0], d[1])):
    PATTERNS.append(("owner identity", re.compile(rf"\b{expr}\b" if kind == "w" else expr, re.I), (needle,) if needle else None))

# Reviewed, line-level exemptions: (path glob, regex removed from the line before re-scanning). Each names upstream,
# frozen, synthetic test text, not a person's data in this project, matched as a literal so no other name can ride on
# it (N-3).
TEXT_EXEMPT = [
    ("noop-android/Packages/NoopLocalAccess/Tests/*", re.compile(r"/User[s]/exampl[e](?=[/\"])")),
    ("noop-android/Packages/StrandImport/Tests/*", re.compile(r"my_whoop_dat[a]_\d{4}_\d{2}_\d{2}/")),
]
# Reviewed, asset-only binary exemptions: (where glob, regex removed before re-scanning). Scoped strictly to both the
# APK member path and the exact upstream CI build-runner prefix in prebuilt third-party libraries (Swift.org Android SDK
# runtime and JitPack tesseract4android AAR), so any other /Users/ or /home/ path anywhere still fails closed.
ASSET_EXEMPT = [
    ("goose-*-android.apk!lib/arm64-v8a/libFoundationXML.so(strings)",
     re.compile(r"/hom[e]/build-user/build/sdk_root/")),
    ("goose-*-android.apk!lib/arm64-v8a/libtesseract.so(strings)",
     re.compile(r"/hom[e]/jitpack/build/tesseract4android/")),
]
used_exempt, hits = set(), [0]
STRINGS_RE = re.compile(rb"[\x20-\x7e]{6,}")

def scan_lines(where, rel, lines):
    """Report every pattern hit in `lines` ((lineno, text) pairs); `rel` picks the exemptions, `where` names the hit."""
    for lineno, line in lines:
        for label, rx, _ in PATTERNS:
            # Signed Android APKs carry the public v0.2.0+ X.509 certificate in META-INF/*.RSA for upgrade continuity;
            # exempt only `owner identity` there while still scanning it for home paths, secrets/keys, workspace & email.
            if mode == "assets" and label == "owner identity" and (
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
                    used_exempt.add(i)
            if mode == "assets" and lineno == -1:
                for glob, ex in ASSET_EXEMPT:
                    if fnmatch.fnmatch(where, glob) and ex.search(rest):
                        rest = ex.sub("", rest)
            m = rx.search(rest)
            if m:
                hits[0] += 1
                fail("pii", f"{where}:{lineno}: {label}: …{rest[max(0, m.start() - 20):m.end() + 20].strip()}…",
                     key=("pii", where, lineno))

def wanted(text):
    low = text.lower()
    return any((needles is None or any(n in low for n in needles)) and rx.search(text) for _, rx, needles in PATTERNS)

def scan_bytes(where, rel, data, depth=0):
    """Text line by line; a binary as its printable strings; a zip (apk, ipa, xlsx, …) member by member (N-4)."""
    if depth < 3 and data[:4] == b"PK\x03\x04":
        try:
            with zipfile.ZipFile(io.BytesIO(data)) as z:
                for info in z.infolist():
                    scan_lines(where, rel, [(0, info.filename)])
                    if not info.is_dir():
                        scan_bytes(f"{where}!{info.filename}", rel, z.read(info), depth + 1)
            return
        except (zipfile.BadZipFile, NotImplementedError, RuntimeError):
            fail("binary", f"{where}: unreadable zip archive")
            return
    if b"\0" not in data[:8192]:
        text = data.decode("utf-8", errors="replace")
        if wanted(text):
            scan_lines(where, rel, enumerate(text.split("\n"), 1))
    else:
        strings = "\n".join(s.decode("ascii") for s in STRINGS_RE.findall(data))
        if wanted(strings):
            scan_lines(f"{where}(strings)", "", [(-1, s) for s in strings.split("\n")])

def finish(ok_line):
    if hits[0] > 40:
        shown = [f for f in failures if not f.startswith("[pii]")] + [f for f in failures if f.startswith("[pii]")][:40]
        failures[:] = shown + [f"[pii] ... {hits[0] - 40} more hit(s)"]
    if failures:
        print(f"export_public: {mode.upper()} FAIL ({len(failures)} problem(s))", file=sys.stderr)
        for f in failures:
            print(f"  FAIL {f}", file=sys.stderr)
        sys.exit(1)
    print(ok_line)

def digest(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

if mode == "tree":
    tree = Path(args[0])
    files = []
    for dirpath, dirnames, filenames in os.walk(tree):
        for name in dirnames + filenames:
            p = Path(dirpath) / name
            if p.is_symlink() or p.is_file():
                files.append(p)
    rels = sorted(p.relative_to(tree).as_posix() for p in files)

    # 1. Layout: only allowlisted roots, every required file, nothing forbidden.
    ROOTS = {".gitignore", "README.md", "LICENSE", "NOTICE", "assets_src", "docs", "noop-android", "noop-relay",
             "scripts", "third_party", "tools", "altstore-source.json", ".github"}
    for top in sorted({r.split("/")[0] for r in rels} - ROOTS):
        fail("layout", f"not allowlisted: {top}")
    REQUIRED = ["README.md", "LICENSE", "NOTICE", ".gitignore", "altstore-source.json", ".github/workflows/ios-release.yml",
                "noop-android/LICENSE", "noop-android/NOTICE", "noop-android/ATTRIBUTION.md", "noop-android/PROVENANCE.md",
                "noop-android/DISCLAIMER.md", "noop-android/GooseiOS.yml", "noop-android/Config/Goose.xcconfig",
                "noop-android/Tools/prepare-ios-sideload-app.sh", "noop-android/spec/design-tokens.json",
                "scripts/check", "scripts/check_v3_invariants.py", "scripts/export_public.sh", "scripts/update_altstore_source.py", "scripts/sync_provenance.py",
                "tools/perf/ios_source_guard.py"]
    for r in REQUIRED:
        if r not in rels:
            fail("layout", f"missing required file: {r}")
    for r in rels:
        if r.startswith(".github/") and r not in (".github/workflows/ios-release.yml", ".github/workflows/ios.yml"):
            fail("layout", f"not allowlisted: {r}")

    # Reviewed exact-path exemptions from the binary/backup/data rules; their contents are still scanned below. The
    # Gradle wrapper (Apache-2.0, needed by ./gradlew), the two synthetic upstream archive fixtures the Swift core tests
    # read, the synthetic parity backup, and two upstream import-test workbooks.
    BINARY_EXEMPT = {
        "noop-android/android/gradle/wrapper/gradle-wrapper.jar",
        "noop-android/Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/android-v1.noopbak",
        "noop-android/Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/apple-v1.noopbak",
        "noop-android/Tools/parity_cases/biohack_store/android_synthetic_noopbak.zip",
        "noop-android/Packages/StrandImport/Tests/StrandImportTests/Resources/lift_program_filled.xlsx",
        "noop-android/Packages/StrandImport/Tests/StrandImportTests/Resources/lift_program_tabs_reordered.xlsx",
    }
    FORBIDDEN_NAME = re.compile(
        r"(?:^|/)(?:\.DS_Store|Local\.xcconfig|\.git|\.env(?:\..*)?|keystore\.properties)$"
        r"|(?:^|/)my_whoop_dat[a][^/]*$"
        r"|\.(?:noopbak|apk|aab|ipa|so|aar|jar|dex|keystore|jks|p12|pfx|mobileprovision|provisionprofile|cer|p8|pem|key"
        r"|zip|sqlite3?|db|xlsx?|gz|tgz|tar|bz2|xz|7z|zst)$",
        re.I)
    # A compressed stream is forbidden by its magic bytes too, so a renamed archive does not slip past the name rule
    # (R6-05c-check-R2 N-R2-2): gzip, bzip2, xz, zstd, 7z.
    COMPRESSED_MAGIC = ((b"\x1f\x8b", "gzip"), (b"BZh", "bzip2"), (b"\xfd7zXZ\x00", "xz"), (b"\x28\xb5\x2f\xfd", "zstd"),
                        (b"7z\xbc\xaf\x27\x1c", "7z"))
    for r in rels:
        if r.split("/")[0] in ("runs", "factories"):
            fail("layout", f"private tree exported: {r}")
        if FORBIDDEN_NAME.search(r) and r not in BINARY_EXEMPT:
            fail("binary", f"forbidden file (binary, archive, database, signing material, backup or private config): {r}")
    for p in files:
        r = p.relative_to(tree).as_posix()
        if p.is_symlink() or r in BINARY_EXEMPT or FORBIDDEN_NAME.search(r):
            continue
        with open(p, "rb") as f:
            head = f.read(6)
        for magic, kind in COMPRESSED_MAGIC:
            if head.startswith(magic) and (kind != "bzip2" or head[3:4] in b"123456789"):
                fail("binary", f"forbidden file ({kind} compressed stream, whatever its name): {r}")
    for r in sorted(BINARY_EXEMPT):
        if r not in rels:
            fail("binary", f"stale exemption, file not exported: {r}")

    # 2. Symlinks stay inside the tree and resolve.
    real_tree = os.path.realpath(tree) + os.sep
    for p in files:
        if p.is_symlink():
            target = os.path.realpath(p)
            if not target.startswith(real_tree) or not os.path.exists(target):
                fail("symlink", f"{p.relative_to(tree).as_posix()} -> {os.readlink(p)} leaves the tree or dangles")

    # 3. The leak grep: every path and symlink target, every text line, every binary's strings and archive member.
    for p in files:
        rel = p.relative_to(tree).as_posix()
        scan_lines(rel, rel, [(0, rel)])
        if p.is_symlink():
            scan_lines(rel, rel, [(0, os.readlink(p))])
        elif p.is_file():
            scan_bytes(rel, rel, p.read_bytes())
    for i, (glob, _) in enumerate(TEXT_EXEMPT):
        if i not in used_exempt:
            fail("pii", f"stale text exemption, nothing matched: {glob}")

    # 4. Licence and FTO (R6 arch §4.5).
    NOTICES = ("Copyright 2026 NoopApp", "Copyright 2026 DX23876 (NOOP Forge)")
    for r in ("LICENSE", "NOTICE", "noop-android/LICENSE", "noop-android/NOTICE"):
        text = (tree / r).read_text(encoding="utf-8", errors="replace") if (tree / r).is_file() else ""
        for n in NOTICES:
            if n not in text:
                fail("licence", f"{r} lacks `{n}`")
    for r in ("noop-android/ATTRIBUTION.md", "noop-android/PROVENANCE.md", "noop-android/DISCLAIMER.md"):
        if not (tree / r).is_file() or (tree / r).stat().st_size == 0:
            fail("licence", f"{r} is missing or empty")
    GPL_RE = re.compile(r"GNU (?:Affero |Lesser )?General Public Licen[cs]e|SPDX-License-Identifier:\s*(?:A|L)?GPL")
    IOS_BLOB = re.compile(r"\.(?:apk|so|aar|a|dylib|jar|dex|xcframework|framework)$")
    for r in rels:
        if not re.match(r"noop-android/GooseiOS[^/]*/", r):
            continue
        if IOS_BLOB.search(r):
            fail("licence", f"binary blob in the iOS tree: {r}")
        if r.endswith("/HevyRoutineWriter.swift"):
            fail("fto", f"routine writer compiled into iOS: {r}")
        p = tree / r
        if p.is_file() and not p.is_symlink() and GPL_RE.search(p.read_text(encoding="utf-8", errors="replace")):
            fail("licence", f"GPL/AGPL licence header in the iOS tree: {r}")
    spec = tree / "noop-android/GooseiOS.yml"
    if spec.is_file() and "HevyRoutineWriter" in spec.read_text(encoding="utf-8"):
        fail("fto", "GooseiOS.yml names HevyRoutineWriter")
    analytics = tree / "noop-android/Packages/StrandAnalytics/Sources"
    scorer = analytics / "StrandAnalytics/StrainScorer.swift"
    effort = tree / "noop-android/android/app/src/main/java/com/noop/analytics/EffortScore.kt"
    FENCE = "FTO invariants (engineering guardrails, not legal advice)"
    for p in (scorer, effort):
        if not p.is_file() or FENCE not in p.read_text(encoding="utf-8"):
            fail("fto", f"{p.relative_to(tree).as_posix()} lacks the `{FENCE}` fence comment")
    if scorer.is_file() and re.search(r"[Cc]yclePhase", scorer.read_text(encoding="utf-8")):
        fail("fto", "StrainScorer.swift reads cycle phase")
    for p in sorted(analytics.rglob("*.swift")) if analytics.is_dir() else []:
        text = p.read_text(encoding="utf-8", errors="replace")
        if re.search(r"[Cc]yclePhase", text) and re.search(r"\bStrainScorer\b|\bstrainScore\b|\bcomputeStrain\b", text):
            fail("fto", f"{p.relative_to(tree).as_posix()} mixes cycle phase into strain computation")

    finish(f"export_public: gate PASS ({len(rels)} paths, {len(derived)} derived identity term(s), "
           f"{len(BINARY_EXEMPT)} binary + {len(TEXT_EXEMPT)} text exemption(s), binaries and archives scanned)")

elif mode == "assets":
    src, stage, sha, tree = Path(args[0]), Path(args[1]), args[2], Path(args[3])
    NAME = re.compile(r"^goose-(?P<ver>\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)-(?P<kind>android\.apk|ios-unsigned\.ipa|ios-noext\.ipa)$")
    picked, version = {}, set()
    for p in sorted(src.iterdir()):
        if p.name in ("SHA256SUMS.txt", "export_manifest.json"):
            continue  # regenerated below
        if p.is_symlink() or not p.is_file():
            fail("assets", f"not a regular file: {p.name}"); continue
        if p.name == "gate_receipt.json":
            try:
                json.loads(p.read_text(encoding="utf-8"))
            except ValueError as e:
                fail("assets", f"gate_receipt.json is not JSON: {e}")
            picked["gate_receipt.json"] = p
            scan_bytes(p.name, "", p.read_bytes())
            continue
        m = NAME.match(p.name)
        if not m:
            fail("assets", f"unexpected file in the assets directory: {p.name}"); continue
        version.add(m.group("ver"))
        if m.group("kind") in picked:
            fail("assets", f"two {m.group('kind')} assets"); continue
        picked[m.group("kind")] = p
        try:
            with zipfile.ZipFile(p) as z:
                names = z.namelist()
        except zipfile.BadZipFile:
            fail("assets", f"{p.name} is not a zip archive"); continue
        if m.group("kind") == "android.apk":
            if "AndroidManifest.xml" not in names:
                fail("assets", f"{p.name} has no AndroidManifest.xml")
        else:
            apps = {n.split("/")[1] for n in names if n.startswith("Payload/") and n.count("/") >= 2 and n.split("/")[1].endswith(".app")}
            if len(apps) != 1:
                fail("assets", f"{p.name} does not hold exactly one Payload/*.app")
            widget = any("/PlugIns/GooseiOSWidgets.appex/" in n for n in names)
            if m.group("kind") == "ios-unsigned.ipa" and not widget:
                fail("assets", f"{p.name} lost PlugIns/GooseiOSWidgets.appex (SideStore rule 4.6.4)")
            if m.group("kind") == "ios-noext.ipa" and any("/PlugIns/" in n for n in names):
                fail("assets", f"{p.name} still has PlugIns/")
            if any(n.endswith("embedded.mobileprovision") for n in names):
                fail("assets", f"{p.name} carries a provisioning profile: it must ship unsigned")
        # Built binaries can embed `#file` and DWARF home paths: every member is grepped like the tree (N-4).
        scan_bytes(p.name, "", p.read_bytes())
    for need in ("android.apk", "ios-unsigned.ipa"):
        if need not in picked:
            fail("assets", f"missing goose-<ver>-{need}")
    if len(version) > 1:
        fail("assets", f"assets disagree on the version: {sorted(version)}")
    if failures:
        finish("")

    stage.mkdir(parents=True)
    assets = []
    for p in sorted(picked.values(), key=lambda q: q.name):
        shutil.copyfile(p, stage / p.name)
        assets.append({"name": p.name, "sha256": digest(stage / p.name), "size": (stage / p.name).stat().st_size})
    (stage / "SHA256SUMS.txt").write_text("".join(f"{a['sha256']}  {a['name']}\n" for a in assets), encoding="utf-8")
    tree_lines = []
    for p in sorted(tree.rglob("*"), key=lambda q: q.relative_to(tree).as_posix()):
        if p.is_symlink():
            tree_lines.append(f"link {p.relative_to(tree).as_posix()} {os.readlink(p)}")
        elif p.is_file():
            tree_lines.append(f"file {p.relative_to(tree).as_posix()} {digest(p)}")
    manifest = {
        "schema": "goose-public-export-v1",
        "public_repo": public_repo,
        "source_commit": sha,
        "version": next(iter(version)),
        "tree_paths": len(tree_lines),
        "tree_sha256": hashlib.sha256("\n".join(tree_lines).encode("utf-8")).hexdigest(),
        "assets": assets,
    }
    (stage / "export_manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    finish(f"export_public: assets PASS ({len(assets)} file(s), version {manifest['version']}, contents scanned)")
PY
GATE_ARGS=("$STAGE/identity.txt" "$DENY" "$PUBLIC_REPO" "$ALLOW_NEUTRAL")

python3 -I -S "$GATE" tree "${GATE_ARGS[@]}" "$TREE"

# Vendored trees complete and unmodified, and the shipped guards pass on the exported tree itself. A throwaway git
# index lets sync_provenance list files under the exported .gitignore; it is removed before the tree moves.
(
  cd "$TREE"
  git init -q .
  for d in noop-android noop-relay third_party/whoop-rs-sim; do
    python3 -S scripts/sync_provenance.py --check --dir "$d" >/dev/null || { echo "export_public: provenance mismatch in $d" >&2; exit 1; }
  done
  rm -rf .git
  python3 -S tools/perf/ios_source_guard.py --repo-root "$TREE"
  python3 -S scripts/update_altstore_source.py --check --repo-root "$TREE"
) || die "exported tree failed its own checks"

# Assets are checked before anything moves, so a failure leaves neither <out> nor the assets stage (n-6).
if [ -n "$ASSETS_DIR" ]; then
  python3 -I -S "$GATE" assets "${GATE_ARGS[@]}" "$ASSETS_DIR" "$STAGE/assets" "$SHA" "$TREE"
fi

if [ -d "$OUT" ] && [ -n "$(ls -A "$OUT")" ]; then find "$OUT" -mindepth 1 -delete; fi
mkdir -p "$OUT"
( cd "$TREE" && tar -cf - . ) | tar -xf - -C "$OUT"
echo "export_public: wrote $(cd "$OUT" && find . -type f -o -type l | wc -l | tr -d ' ') paths to $OUT"

[ -n "$ASSETS_DIR" ] || exit 0
if [ -d "$ASSET_OUT" ] && [ -n "$(ls -A "$ASSET_OUT")" ]; then find "$ASSET_OUT" -mindepth 1 -delete; fi
mkdir -p "$ASSET_OUT"
cp -p "$STAGE/assets/"* "$ASSET_OUT/"
echo "export_public: staged release assets in $ASSET_OUT"
