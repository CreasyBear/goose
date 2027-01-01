#!/usr/bin/env bash
# iOS Simulator screenshots for R6-04c: the demo walkthrough (GooseDemoWalkthroughUITests) in dark appearance at
# Dynamic Type L and AX3, every PNG attachment extracted into <out-dir> and checked against the #030406 void.
#
# The UI test runner gets its settings through xcodebuild's TEST_RUNNER_ environment forwarding: GOOSE_SHOT_SUFFIX
# names the screenshots (01-today-L.png) and GOOSE_CONTENT_SIZE becomes the app's
# -UIPreferredContentSizeCategoryName launch argument. The .xcresult bundles land in <out-dir>-xcresult/.
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: scripts/ios_screenshots.sh [options] <out-dir>

Options:
  --device NAME        Simulator device name (default: iPhone 16); on the newest iOS runtime, else its first iPhone
  --resolve-udid       Print the UDID that --device resolves to and exit (no <out-dir>)
  --udid ID            Use this Simulator (as printed by --resolve-udid) instead of resolving --device
  --destination DEST   xcodebuild destination (default: platform=iOS Simulator,id=<the resolved or given UDID>)
  --derived-data DIR   DerivedData folder (default: a temporary folder)
  --scheme NAME        Scheme (default: GooseiOS)
  --project PATH       Project, relative to the repo root (default: noop-android/Goose.xcodeproj)
  --repo-root DIR      Repository root (default: this checkout)
  -h, --help           Show this help.
EOF
}

die() { echo "ios_screenshots: ERROR: $*" >&2; exit 1; }

# The Simulator every iOS CI step uses (R6-04c-prep N3): on the newest available iOS runtime, the device named $1, or
# else that runtime's first available iPhone (with a warning on stderr naming both). Prints only its UDID on stdout;
# prints nothing when there is no iPhone at all. A failing `xcrun simctl` or unreadable listing dies with a message.
# `ios.yml` calls `--resolve-udid` once and hands the same id to the unit run and to this script.
resolve_udid() {
  local listing
  listing=$(xcrun simctl list devices available -j) || die "xcrun simctl list failed"
  printf '%s' "$listing" | python3 -c '
import json, sys
name = sys.argv[1]
try:
    devices = json.load(sys.stdin)["devices"]
except (ValueError, KeyError, TypeError):
    sys.exit("ios_screenshots: ERROR: xcrun simctl list returned no device listing")
def rank(runtime):
    # A device-specific runtime (iOS-27-2-iPhone19-4) is its leading iOS version; on a tie the runtime holding the
    # named device wins, then the generic one.
    parts = runtime.rsplit("iOS-", 1)[1].split("-")
    digits = len(parts) if all(p.isdigit() for p in parts) else next(i for i, p in enumerate(parts) if not p.isdigit())
    named = any(d.get("name") == name and d.get("isAvailable", True) for d in devices[runtime])
    return [int(p) for p in parts[:digits]], named, digits == len(parts)
ios = sorted((r for r in devices if ".SimRuntime.iOS-" in r), key=rank)
for runtime in reversed(ios):
    phones = [d for d in devices[runtime] if d.get("isAvailable", True) and d.get("name", "").startswith("iPhone")]
    pick = next((d for d in phones if d["name"] == name), phones[0] if phones else None)
    if pick:
        if pick["name"] != name:
            os_name = runtime.rsplit(".", 1)[1]
            reason = "" if name.startswith("iPhone") else " (only iPhones are used)"
            sys.stderr.write("ios_screenshots: WARNING: no available %r on %s%s; using %r (%s)\n"
                             % (name, os_name, reason, pick["name"], pick["udid"]))
        print(pick["udid"])
        break
' "$1"
}

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd -P)
DEVICE="iPhone 16"
RESOLVE_ONLY=0
UDID_ARG=""
DESTINATION=""
DERIVED=""
SCHEME=GooseiOS
PROJECT=noop-android/Goose.xcodeproj
OUT_ARG=""
while [ $# -gt 0 ]; do
  case "$1" in
    --device) [ $# -ge 2 ] || die "--device needs a name"; DEVICE=$2; shift 2 ;;
    --resolve-udid) RESOLVE_ONLY=1; shift ;;
    --udid) [ $# -ge 2 ] || die "--udid needs a value"; UDID_ARG=$2; shift 2 ;;
    --destination) [ $# -ge 2 ] || die "--destination needs a value"; DESTINATION=$2; shift 2 ;;
    --derived-data) [ $# -ge 2 ] || die "--derived-data needs a directory"; DERIVED=$2; shift 2 ;;
    --scheme) [ $# -ge 2 ] || die "--scheme needs a name"; SCHEME=$2; shift 2 ;;
    --project) [ $# -ge 2 ] || die "--project needs a path"; PROJECT=$2; shift 2 ;;
    --repo-root) [ $# -ge 2 ] || die "--repo-root needs a directory"; REPO_ROOT=$(cd "$2" && pwd -P); shift 2 ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "ios_screenshots: unknown option: $1" >&2; usage >&2; exit 2 ;;
    *) [ -z "$OUT_ARG" ] || die "only one <out-dir> may be given"; OUT_ARG=$1; shift ;;
  esac
done
if [ "$RESOLVE_ONLY" = 1 ]; then
  UDID=$(resolve_udid "$DEVICE")
  [ -n "$UDID" ] || die "no available iPhone simulator on any iOS runtime"
  echo "$UDID"
  exit 0
fi
[ -n "$OUT_ARG" ] || { usage >&2; exit 2; }

mkdir -p "$OUT_ARG"
OUT=$(cd "$OUT_ARG" && pwd -P)
RESULTS="$OUT-xcresult"
rm -rf "$RESULTS"
mkdir -p "$RESULTS"
TMP_ROOT=${TMPDIR:-/tmp}
WORK=$(mktemp -d "${TMP_ROOT%/}/goose-shots.XXXXXX")
cleanup() { rm -rf "$WORK"; }
trap cleanup EXIT
[ -n "$DERIVED" ] || DERIVED="$WORK/dd"
case "$PROJECT" in /*) ;; *) PROJECT="$REPO_ROOT/$PROJECT" ;; esac
[ -d "$PROJECT" ] || die "no Xcode project at $PROJECT (run xcodegen generate --spec GooseiOS.yml in noop-android first)"

UDID=$UDID_ARG
[ -n "$UDID" ] || UDID=$(resolve_udid "$DEVICE")
if [ -n "$UDID" ]; then
  xcrun simctl boot "$UDID" 2>/dev/null || true
  xcrun simctl bootstatus "$UDID" -b
  xcrun simctl ui "$UDID" appearance dark || echo "ios_screenshots: could not set dark appearance; the app's own dark theme still applies" >&2
  [ -n "$DESTINATION" ] || DESTINATION="platform=iOS Simulator,id=$UDID"
else
  echo "ios_screenshots: no available iPhone simulator on any iOS runtime" >&2
  [ -n "$DESTINATION" ] || exit 1
fi

xcodebuild build-for-testing -project "$PROJECT" -scheme "$SCHEME" -destination "$DESTINATION" \
  -derivedDataPath "$DERIVED"

for size in "L:UICTContentSizeCategoryL" "AX3:UICTContentSizeCategoryAccessibilityXL"; do
  suffix=${size%%:*}
  category=${size#*:}
  env TEST_RUNNER_GOOSE_SHOT_SUFFIX="$suffix" TEST_RUNNER_GOOSE_CONTENT_SIZE="$category" \
    xcodebuild test-without-building -project "$PROJECT" -scheme "$SCHEME" -destination "$DESTINATION" \
    -derivedDataPath "$DERIVED" -resultBundlePath "$RESULTS/$suffix.xcresult" \
    -only-testing:GooseiOSUITests/GooseDemoWalkthroughUITests
  python3 "$REPO_ROOT/scripts/extract_xcresult_shots.py" --extract-xcresult "$RESULTS/$suffix.xcresult" --out-dir "$OUT"
done

python3 "$REPO_ROOT/scripts/extract_xcresult_shots.py" --verify-dark-void "$OUT"
