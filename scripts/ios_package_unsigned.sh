#!/usr/bin/env bash
# Unsigned SideStore / AltStore IPA for Goose (R6 arch §5.2), shared by .github/workflows/ios-release.yml and ios.yml.
#
# Builds GooseiOS for device in Release with no signing identity (a Debug build carries get-task-allow and fails the
# SideStore re-sign, arch §4.6 rule 5), keeps the one widget extension (widgets + Live Activity, §4.6 rule 4), embeds
# the inside-out sideload entitlement template on a staged copy, and writes goose-<ver>-ios-unsigned.ipa plus
# SHA256SUMS.txt into <out-dir>. --from-app packages an existing GooseiOS.app instead of building, which is how the
# Command Line Tools tests exercise the real packaging on a synthetic bundle.
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: scripts/ios_package_unsigned.sh [options] <out-dir>

Options:
  --version V          Marketing version MAJOR.MINOR.PATCH (default: MARKETING_VERSION in ios/Config/Goose.xcconfig)
  --build-number N     CURRENT_PROJECT_VERSION for the build (default: the xcconfig value)
  --derived-data DIR   DerivedData folder for the Release device build (default: /tmp/goose-ios-dd)
  --repo-root DIR      Repository root (default: this checkout)
  --from-app APP       Package this GooseiOS.app as is; no build. The input bundle is never modified.
  -h, --help           Show this help.
EOF
}

die() { echo "ios_package_unsigned: ERROR: $*" >&2; exit 1; }

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd -P)
VERSION=""
BUILD_NUMBER=""
DERIVED=""
FROM_APP=""
OUT_ARG=""
while [ $# -gt 0 ]; do
  case "$1" in
    --version) [ $# -ge 2 ] || die "--version needs a value"; VERSION=$2; shift 2 ;;
    --build-number) [ $# -ge 2 ] || die "--build-number needs a value"; BUILD_NUMBER=$2; shift 2 ;;
    --derived-data) [ $# -ge 2 ] || die "--derived-data needs a directory"; DERIVED=$2; shift 2 ;;
    --repo-root) [ $# -ge 2 ] || die "--repo-root needs a directory"; REPO_ROOT=$(cd "$2" && pwd -P); shift 2 ;;
    --from-app) [ $# -ge 2 ] || die "--from-app needs a GooseiOS.app"; FROM_APP=$2; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "ios_package_unsigned: unknown option: $1" >&2; usage >&2; exit 2 ;;
    *) [ -z "$OUT_ARG" ] || die "only one <out-dir> may be given"; OUT_ARG=$1; shift ;;
  esac
done
[ -n "$OUT_ARG" ] || { usage >&2; exit 2; }

if [ -z "$VERSION" ]; then
  XCCONFIG="$REPO_ROOT/ios/Config/Goose.xcconfig"
  [ -f "$XCCONFIG" ] || die "no --version and no $XCCONFIG"
  VERSION=$(sed -n 's/^[[:space:]]*MARKETING_VERSION[[:space:]]*=[[:space:]]*\([^[:space:]]*\).*$/\1/p' "$XCCONFIG" | head -n 1)
fi
[[ "$VERSION" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || die "version must be MAJOR.MINOR.PATCH, got '$VERSION'"
[ -z "$BUILD_NUMBER" ] || [[ "$BUILD_NUMBER" =~ ^[1-9][0-9]*$ ]] || die "build number must be a positive integer"

mkdir -p "$OUT_ARG"
OUT=$(cd "$OUT_ARG" && pwd -P)
TMP_ROOT=${TMPDIR:-/tmp}
WORK=$(mktemp -d "${TMP_ROOT%/}/goose-ipa.XXXXXX")
cleanup() { rm -rf "$WORK"; }
trap cleanup EXIT

if [ -n "$FROM_APP" ]; then
  APP=$FROM_APP
else
  [ -n "$DERIVED" ] || DERIVED="/tmp/goose-ios-dd"
  mkdir -p "$DERIVED"
  DERIVED_REAL=$(cd "$DERIVED" && pwd -P)
  SWIFT_PREFIX_MAPS="-enable-upcoming-feature ConciseMagicFile -file-prefix-map $DERIVED=. -debug-prefix-map $DERIVED=."
  C_PREFIX_MAPS="-ffile-prefix-map=$DERIVED=. -fdebug-prefix-map=$DERIVED=."
  if [ "$DERIVED_REAL" != "$DERIVED" ]; then
    SWIFT_PREFIX_MAPS="$SWIFT_PREFIX_MAPS -file-prefix-map $DERIVED_REAL=. -debug-prefix-map $DERIVED_REAL=."
    C_PREFIX_MAPS="$C_PREFIX_MAPS -ffile-prefix-map=$DERIVED_REAL=. -fdebug-prefix-map=$DERIVED_REAL=."
  fi
  SWIFT_PREFIX_MAPS="$SWIFT_PREFIX_MAPS -file-prefix-map $REPO_ROOT=. -debug-prefix-map $REPO_ROOT=."
  C_PREFIX_MAPS="$C_PREFIX_MAPS -ffile-prefix-map=$REPO_ROOT=. -fdebug-prefix-map=$REPO_ROOT=."
  if [ -n "${HOME:-}" ] && [ "$HOME" != "$REPO_ROOT" ] && [ "$HOME" != "$DERIVED" ] && [ "$HOME" != "$DERIVED_REAL" ]; then
    SWIFT_PREFIX_MAPS="$SWIFT_PREFIX_MAPS -file-prefix-map $HOME=. -debug-prefix-map $HOME=."
    C_PREFIX_MAPS="$C_PREFIX_MAPS -ffile-prefix-map=$HOME=. -fdebug-prefix-map=$HOME=."
  fi
  SETTINGS=(
    MARKETING_VERSION="$VERSION"
    OTHER_SWIFT_FLAGS="\$(inherited) $SWIFT_PREFIX_MAPS"
    OTHER_CFLAGS="\$(inherited) $C_PREFIX_MAPS"
  )
  if [ -n "$BUILD_NUMBER" ]; then SETTINGS+=(CURRENT_PROJECT_VERSION="$BUILD_NUMBER"); fi
  xcodebuild -project "$REPO_ROOT/ios/Goose.xcodeproj" -scheme GooseiOS -configuration Release \
    -destination 'generic/platform=iOS' -derivedDataPath "$DERIVED" "${SETTINGS[@]}" \
    CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY="" build
  APP="$DERIVED/Build/Products/Release-iphoneos/GooseiOS.app"
fi

[ -d "$APP" ] || die "GooseiOS.app not found: $APP"
[ -f "$APP/Info.plist" ] || die "no Info.plist in $APP"
# The one extension renders the widgets and the Live Activity; a SideStore install needs it kept (§4.6 rule 4).
[ -d "$APP/PlugIns/GooseiOSWidgets.appex" ] || die "GooseiOSWidgets.appex missing from $APP/PlugIns"

# IOS5: verify neither the input bundle (if signed) nor the staged app/widget carries a truthy get-task-allow
# entitlement (a Debug build carries it and fails SideStore re-signing).
assert_no_get_task_allow() {
  local bundle=$1 label=$2 xml
  xml=$(codesign -d --entitlements :- "$bundle" 2>/dev/null || true)
  [ -n "$xml" ] || return 0
  python3 -S -c '
import plistlib, sys
label = sys.argv[1]
raw = sys.stdin.buffer.read()
start = raw.find(b"<?xml")
if start < 0:
    start = raw.find(b"<plist")
if start < 0:
    sys.exit(0)
data = plistlib.loads(raw[start:])
if data.get("get-task-allow"):
    print(f"ios_package_unsigned: ERROR: {label} carries get-task-allow=true (Debug build); SideStore requires Release", file=sys.stderr)
    sys.exit(1)
' "$label" <<<"$xml"
}

assert_no_get_task_allow "$APP" "$APP" || exit 1
assert_no_get_task_allow "$APP/PlugIns/GooseiOSWidgets.appex" "$APP/PlugIns/GooseiOSWidgets.appex" || exit 1

mkdir -p "$WORK/Payload"
STAGE_APP="$WORK/Payload/GooseiOS.app"
ditto "$APP" "$STAGE_APP"
# Strip local debug-map symbols (N_SO/N_OSO) before ad-hoc re-signing so no local paths ship in the IPA.
for bin in "$STAGE_APP/GooseiOS" "$STAGE_APP/PlugIns/GooseiOSWidgets.appex/GooseiOSWidgets"; do
  [ -f "$bin" ] && strip -S "$bin"
done
if [ -d "$STAGE_APP/Frameworks" ]; then
  while IFS= read -r -d '' fw_bin; do
    if file -b "$fw_bin" | grep -q "Mach-O"; then
      strip -S "$fw_bin"
    fi
  done < <(find "$STAGE_APP/Frameworks" -type f -print0)
fi
bash "$REPO_ROOT/scripts/prepare-ios-sideload-app.sh" "$STAGE_APP"
assert_no_get_task_allow "$STAGE_APP" "staged GooseiOS.app" || exit 1
assert_no_get_task_allow "$STAGE_APP/PlugIns/GooseiOSWidgets.appex" "staged GooseiOSWidgets.appex" || exit 1

IPA="goose-${VERSION}-ios-unsigned.ipa"
rm -f "$OUT/$IPA" "$OUT/SHA256SUMS.txt"
(cd "$WORK" && zip -qry -X "$OUT/$IPA" Payload)
# grep reads the whole listing (no -q): an early exit SIGPIPEs unzip, and pipefail then fails a good IPA.
unzip -Z1 "$OUT/$IPA" | grep -x 'Payload/GooseiOS.app/PlugIns/GooseiOSWidgets.appex/' >/dev/null \
  || die "packaged IPA lost Payload/GooseiOS.app/PlugIns/GooseiOSWidgets.appex"
(cd "$OUT" && shasum -a 256 "$IPA" > SHA256SUMS.txt && shasum -a 256 -c SHA256SUMS.txt)
echo "ios_package_unsigned: $OUT/$IPA"
