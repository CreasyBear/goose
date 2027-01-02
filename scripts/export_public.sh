#!/usr/bin/env bash
# Neutral public export for the public Goose repository (R6 arch §5.4, R6-05c).
#
# Builds the public tree from `git archive <ref>` only (never the working tree, so an untracked or ignored file can
# never leak), keeps an explicit allowlist, and runs `scripts/release_hygiene.py` fail-closed on the result before it
# is moved into place: personal-data / workspace-leak / secret grep, binary and signing-material scan, licence + FTO
# checks, symlink validation, and the AltStore source check. Nothing is pushed anywhere; publishing the tree is a
# separate, owner-approved step.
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
  --force                Replace an earlier export in <out-dir> (it must hold altstore-source.json and core/)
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

# The explicit allowlist. `ios/Config/` is narrowed to the shared Goose.xcconfig; the per-developer
# Local.xcconfig is never exported.
ALLOW=(
  .gitignore
  AGENTS.md
  ARCHITECTURE.md
  ATTRIBUTION.md
  DISCLAIMER.md
  LICENSE
  NOTICE
  android
  assets_src
  core
  docs
  ios/Config/Goose.xcconfig
  ios/GooseiOS
  ios/GooseiOS.yml
  ios/GooseiOSShared
  ios/GooseiOSTests
  ios/GooseiOSUITests
  ios/GooseiOSWidgets
  scripts/check
  scripts/compare-night
  scripts/deploy-phone
  scripts/export_public.sh
  scripts/extract_xcresult_shots.py
  scripts/ios_package_unsigned.sh
  scripts/ios_screenshots.sh
  scripts/prepare-ios-sideload-app.sh
  scripts/prune-local
  scripts/release_hygiene.py
  scripts/release_rc.sh
  scripts/test-lists
  scripts/update_altstore_source.py
  spec
  testdata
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
prepare_target "$OUT" altstore-source.json core
ASSET_OUT=""
if [ -n "$ASSETS_DIR" ]; then
  [ -d "$ASSETS_DIR" ] || die "assets directory $ASSETS_DIR does not exist"
  ASSETS_DIR=$(cd "$ASSETS_DIR" && pwd -P)
  ASSET_OUT="$OUT-release-assets"
  prepare_target "$ASSET_OUT" export_manifest.json
fi

cd "$REPO_ROOT"
SHA=$(git rev-parse --verify --quiet "${REF}^{commit}") || die "not a commit: $REF"
README_SRC="$PUBLIC_README"
git cat-file -e "$SHA:$README_SRC" 2>/dev/null || README_SRC="README.md"
for p in "${ALLOW[@]}" "$README_SRC"; do
  git cat-file -e "$SHA:$p" 2>/dev/null || die "allowlisted path $p is missing at $SHA"
done

STAGE=$(mktemp -d "$(dirname "$OUT")/.goose-export.XXXXXX")
cleanup() { [ -n "${STAGE:-}" ] && rm -rf "$STAGE"; }
trap cleanup EXIT
TREE="$STAGE/tree"
mkdir -p "$TREE"

echo "export_public: $SHA -> $OUT"
git archive --format=tar "$SHA" -- "${ALLOW[@]}" | tar -x -f - -C "$TREE"
git show "$SHA:$README_SRC" >"$TREE/README.md"
for d in "${PRIVATE_DOCS[@]}"; do
  rm -rf "$TREE/$d"
done
rm -f "$TREE/$PRIVATE_PLAN"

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

GATE="$REPO_ROOT/scripts/release_hygiene.py"
GATE_ARGS=("$STAGE/identity.txt" "$DENY" "$PUBLIC_REPO" "$ALLOW_NEUTRAL")

python3 -I -S "$GATE" tree "${GATE_ARGS[@]}" "$TREE"

# Verify the exported tree's AltStore / SideStore manifest and lowercase IDs (IOS3).
(
  cd "$TREE"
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
