#!/usr/bin/env bash
# Deterministic one-command Release Candidate (RC) build & certification harness for Goose.
# Runs all 8 certification gates in strict order, stages APKs outside the git repo,
# and emits SHA256SUMS.txt + gate_receipt.json.
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$REPO_ROOT"

ALLOW_DIRTY=0
SKIP_EMULATOR=0
OUT_DIR_ARG="${OUT_DIR:-}"

usage() {
  cat <<'EOF'
Usage: scripts/release_rc.sh [OPTIONS]

Options:
  --allow-dirty      Permit running with uncommitted working-tree changes (for local dry-runs).
  --skip-emulator    Skip gates 6 (emulator-demo) and 7 (network), recording them as "skipped".
  --out-dir PATH     Output staging directory (default: /tmp/goose-rc-<shortsha>; must be outside git repo).
  -h, --help         Show this help message.
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --allow-dirty) ALLOW_DIRTY=1; shift ;;
    --skip-emulator) SKIP_EMULATOR=1; shift ;;
    --out-dir)
      [ $# -ge 2 ] || { echo "ERROR: --out-dir requires a path argument" >&2; exit 2; }
      OUT_DIR_ARG="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

# Load shared helpers (`source_toolchain_env`, `newest_apk`, `identity_check_apk`) from scripts/check.
# shellcheck source=scripts/check
source "$REPO_ROOT/scripts/check"

# 1. Source private offline toolchain env.
source_toolchain_env || exit 1

if [ -z "${NOOP_NDK_HOME:-}" ]; then
  echo "ERROR: toolchain env lacks NOOP_NDK_HOME" >&2
  exit 1
fi

# Never touch real phones or mDNS/USB devices.
export ADB_USB=0
export ADB_MDNS=0

# 2. Enforce clean working tree unless --allow-dirty is explicitly set.
DIRTY_STATUS=$(git status --porcelain)
IS_DIRTY=0
if [ -n "$DIRTY_STATUS" ]; then
  IS_DIRTY=1
  if [ "$ALLOW_DIRTY" -ne 1 ]; then
    echo "ERROR: git working tree is dirty; commit/stash changes or pass --allow-dirty for local dry-runs:" >&2
    echo "$DIRTY_STATUS" >&2
    exit 1
  fi
  echo "WARN: proceeding with dirty working tree (--allow-dirty)"
fi

COMMIT_SHA=$(git rev-parse HEAD)
SHORT_SHA=$(git rev-parse --short=7 HEAD)
TIMESTAMP_UTC=$(date -u +"%Y-%m-%dT%H:%M:%SZ")

OUT_DIR="${OUT_DIR_ARG:-/tmp/goose-rc-${SHORT_SHA}}"
# Refuse staging inside the git repository.
if python3 - "$REPO_ROOT" "$OUT_DIR" <<'PY'
import os, sys
repo = os.path.realpath(sys.argv[1])
out = os.path.realpath(os.path.abspath(sys.argv[2]))
try:
    common = os.path.commonpath([repo, out])
except ValueError:
    sys.exit(1)
sys.exit(0 if common == repo else 1)
PY
then
  echo "ERROR: staging directory ($OUT_DIR) must be outside the git repository ($REPO_ROOT)" >&2
  exit 1
fi

mkdir -p "$OUT_DIR"
GATES_FILE=$(mktemp)
trap 'rm -f "$GATES_FILE"' EXIT

record_gate() {
  local idx=$1 name=$2 status=$3 dur=$4
  printf '%s\t%s\t%s\t%s\n' "$idx" "$name" "$status" "$dur" >>"$GATES_FILE"
}

run_gate() {
  local idx=$1 name=$2
  shift 2
  local t0 t1 dur rc=0
  echo "=== [Gate $idx/8] $name ==="
  t0=$(date +%s)
  if "$@"; then
    rc=0
  else
    rc=$?
  fi
  t1=$(date +%s)
  dur=$((t1 - t0))
  if [ "$rc" -eq 0 ]; then
    echo "PASS [Gate $idx/8] $name (${dur}s)"
    record_gate "$idx" "$name" "PASS" "$dur"
    return 0
  else
    echo "FAIL [Gate $idx/8] $name (exit=$rc, ${dur}s)" >&2
    record_gate "$idx" "$name" "FAIL" "$dur"
    return "$rc"
  fi
}

assemble_full_debug_and_verify() {
  (cd noop-android/android && ANDROID_NDK_HOME="$NOOP_NDK_HOME" ./gradlew --offline :app:assembleFullDebug) || return 1
  local full_apk apk_listing
  full_apk=$(newest_apk full)
  [ -n "$full_apk" ] || { echo "ERROR: no full debug APK found after :app:assembleFullDebug" >&2; return 1; }
  apk_listing=$(unzip -l "$full_apk") || return 1
  grep -q 'lib/arm64-v8a/libNoopCore\.so$' <<<"$apk_listing" || { echo "ERROR: $full_apk lacks lib/arm64-v8a/libNoopCore.so" >&2; return 1; }
  echo "verified lib/arm64-v8a/libNoopCore.so inside $full_apk"
  identity_check_apk "full (core)" "$full_apk" io.github.creasybear.goose.debug || return 1
}

OVERALL="PASS"
FAILED_GATE=""

run_or_abort() {
  local idx=$1 name=$2
  shift 2
  if ! run_gate "$idx" "$name" "$@"; then
    OVERALL="FAIL"
    FAILED_GATE="$name"
    return 1
  fi
}

# Execute all 8 gates in exact order.
if run_or_abort 1 "verify_register" python3 tools/architecture/verify_register.py \
  && run_or_abort 2 "scripts_check_default" ./scripts/check \
  && run_or_abort 3 "build_core" ./scripts/check build-core \
  && run_or_abort 4 "unit" ./scripts/check unit \
  && run_or_abort 5 "strap" ./scripts/check strap; then

  if [ "$SKIP_EMULATOR" -eq 1 ]; then
    echo "=== [Gate 6/8] emulator_demo (skipped: --skip-emulator) ==="
    record_gate 6 "emulator_demo" "skipped" 0
    echo "=== [Gate 7/8] network (skipped: --skip-emulator) ==="
    record_gate 7 "network" "skipped" 0
  else
    run_or_abort 6 "emulator_demo" ./scripts/check emulator-demo || true
    if [ "$OVERALL" = "PASS" ]; then
      run_or_abort 7 "network" ./scripts/check network || true
    fi
  fi

  if [ "$OVERALL" = "PASS" ]; then
    run_or_abort 8 "assemble_full_debug" assemble_full_debug_and_verify || true
  fi
fi

# Stage APKs when all executed gates passed.
LIVE_DEST=""
DEMO_DEST=""
if [ "$OVERALL" = "PASS" ]; then
  FULL_APK=$(newest_apk full)
  DEMO_APK=$(newest_apk demo)
  if [ -z "$FULL_APK" ] || [ -z "$DEMO_APK" ]; then
    echo "ERROR: expected both full and demo debug APKs to stage" >&2
    OVERALL="FAIL"
    FAILED_GATE="stage_artifacts"
  else
    LIVE_DEST="$OUT_DIR/goose-rc-${SHORT_SHA}-live-debug.apk"
    DEMO_DEST="$OUT_DIR/goose-rc-${SHORT_SHA}-demo-debug.apk"
    cp "$FULL_APK" "$LIVE_DEST"
    cp "$DEMO_APK" "$DEMO_DEST"
  fi
fi

# Emit SHA256SUMS.txt and gate_receipt.json.
python3 - "$GATES_FILE" "$OUT_DIR" "$COMMIT_SHA" "$SHORT_SHA" "$TIMESTAMP_UTC" "$IS_DIRTY" "$SKIP_EMULATOR" "$OVERALL" "$FAILED_GATE" "$LIVE_DEST" "$DEMO_DEST" <<'PY'
import hashlib
import json
import os
import sys
from pathlib import Path

(
    gates_file,
    out_dir,
    commit_sha,
    short_sha,
    ts_utc,
    is_dirty,
    skip_emulator,
    overall,
    failed_gate,
    live_dest,
    demo_dest,
) = sys.argv[1:]

gates = []
for line in Path(gates_file).read_text(encoding="utf-8").splitlines():
    if not line.strip():
        continue
    idx, name, status, dur = line.split("\t")
    gates.append({
        "gate": int(idx),
        "name": name,
        "status": status,
        "duration_sec": int(dur),
    })

def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()

artifacts = {}
checksum_lines = []
for key, p_str in [("live_debug_apk", live_dest), ("demo_debug_apk", demo_dest)]:
    if p_str and Path(p_str).is_file():
        p = Path(p_str)
        digest = sha256_file(p)
        artifacts[key] = {
            "filename": p.name,
            "size_bytes": p.stat().st_size,
            "sha256": digest,
        }
        checksum_lines.append(f"{digest}  {p.name}")

out_path = Path(out_dir)
if checksum_lines:
    (out_path / "SHA256SUMS.txt").write_text("\n".join(checksum_lines) + "\n", encoding="utf-8")

receipt = {
    "commit_sha": commit_sha,
    "short_sha": short_sha,
    "dirty_working_tree": is_dirty == "1",
    "skip_emulator": skip_emulator == "1",
    "timestamp_utc": ts_utc,
    "overall_status": overall,
    "failed_gate": failed_gate or None,
    "gates": gates,
    "artifacts": artifacts,
}
(out_path / "gate_receipt.json").write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
PY

if [ "$OVERALL" != "PASS" ]; then
  echo "RC CERTIFICATION FAILED at gate: $FAILED_GATE (receipt: $OUT_DIR/gate_receipt.json)" >&2
  exit 1
fi

echo "=== RC CERTIFICATION PASSED ==="
echo "Staged artifacts in: $OUT_DIR"
ls -lh "$OUT_DIR"
