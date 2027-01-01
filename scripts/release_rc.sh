#!/usr/bin/env bash
# Deterministic one-command Release Candidate (RC) build & certification harness for Goose.
# Runs all 8 certification gates (9 with --release) in strict order, stages APKs outside the git repo,
# and emits SHA256SUMS.txt + gate_receipt.json.

# True when path $1 is inside the git repository.
inside_repo() {
  python3 - "$REPO_ROOT" "$1" <<'PY'
import os, sys
repo = os.path.realpath(sys.argv[1])
out = os.path.realpath(os.path.abspath(sys.argv[2]))
try:
    common = os.path.commonpath([repo, out])
except ValueError:
    sys.exit(1)
sys.exit(0 if common == repo else 1)
PY
}

# All three owner variables or none. The keystore and its password stay outside the repo.
release_signing_setup() {
  SIGN=0
  if [ -n "${GOOSE_SIGN_KS:-}${GOOSE_SIGN_ALIAS:-}${GOOSE_SIGN_PASS_ENV:-}" ]; then
    if [ -z "${GOOSE_SIGN_KS:-}" ] || [ -z "${GOOSE_SIGN_ALIAS:-}" ] || [ -z "${GOOSE_SIGN_PASS_ENV:-}" ]; then
      echo "ERROR: set all of GOOSE_SIGN_KS, GOOSE_SIGN_ALIAS, GOOSE_SIGN_PASS_ENV, or none (unsigned)" >&2
      return 1
    fi
    [ -f "$GOOSE_SIGN_KS" ] || { echo "ERROR: GOOSE_SIGN_KS is not a file: $GOOSE_SIGN_KS" >&2; return 1; }
    if inside_repo "$GOOSE_SIGN_KS"; then
      echo "ERROR: GOOSE_SIGN_KS must live outside the git repository" >&2
      return 1
    fi
    [[ "$GOOSE_SIGN_PASS_ENV" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || { echo "ERROR: GOOSE_SIGN_PASS_ENV must name an env var" >&2; return 1; }
    [ -n "${!GOOSE_SIGN_PASS_ENV:-}" ] || { echo "ERROR: env var $GOOSE_SIGN_PASS_ENV (GOOSE_SIGN_PASS_ENV) is empty" >&2; return 1; }
    SIGN=1
  fi
}

# Newest release APK for flavor $1 (full or demo), or nothing. Without a signing config AGP writes *-unsigned.apk.
newest_release_apk() {
  find noop-android/android/app/build/outputs/apk -path "*/$1/release/*" -name '*.apk' -print0 2>/dev/null \
    | xargs -0 ls -t 2>/dev/null | head -1
}

# Copy or sign release APK $1 to $2. Optional $3 prints rather than executes each command.
sign_or_copy_release() {
  local in=$1 out=$2 execute=${3:-command} build_tools rc=0
  if [ "$SIGN" -ne 1 ]; then
    "$execute" cp "$in" "$out" || { echo "ERROR: could not stage $in to $out" >&2; return 1; }
    [ "$execute" != command ] || echo "staged UNSIGNED release APK (GOOSE_SIGN_* unset): $out"
    return 0
  fi
  build_tools=$(ls -d "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"/build-tools/* 2>/dev/null | sort -V | tail -1)
  [ -x "$build_tools/apksigner" ] && [ -x "$build_tools/zipalign" ] || { echo "ERROR: apksigner/zipalign not found under build-tools" >&2; return 1; }
  "$execute" "$build_tools/zipalign" -f -P 16 4 "$in" "$out.aligned" \
    && "$execute" "$build_tools/apksigner" sign --ks "$GOOSE_SIGN_KS" --ks-key-alias "$GOOSE_SIGN_ALIAS" \
         --ks-pass "env:$GOOSE_SIGN_PASS_ENV" --out "$out" "$out.aligned" \
    && "$execute" "$build_tools/apksigner" verify "$out" || rc=1
  "$execute" rm -f "$out.aligned"
  [ "$rc" -ne 0 ] || [ "$execute" != command ] || echo "staged signed release APK: $out"
  return "$rc"
}

[[ "${BASH_SOURCE[0]}" == "$0" ]] || return 0
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$REPO_ROOT"

ALLOW_DIRTY=0
SKIP_EMULATOR=0
STRICT_16KB=0
RELEASE=0
OUT_DIR_ARG="${OUT_DIR:-}"

usage() {
  cat <<'EOF'
Usage: scripts/release_rc.sh [OPTIONS]

Options:
  --allow-dirty      Permit running with uncommitted working-tree changes (for local dry-runs).
  --skip-emulator    Skip gates 6 (emulator-demo) and 7 (network), recording them as "skipped".
  --strict-16kb      Also fail when a known third-party native library is not 16 KB aligned (app-built
                     and unknown libraries always fail).
  --release          Gate 9: assemble the full and demo release APKs (R8 on, not debuggable) and gate them
                     on 16 KB alignment. Signed out of tree with apksigner when GOOSE_SIGN_KS (keystore path
                     outside this repo), GOOSE_SIGN_ALIAS and GOOSE_SIGN_PASS_ENV (the NAME of the env var
                     holding the password) are all set; otherwise staged unsigned.
  --out-dir PATH     Output staging directory (default: /tmp/goose-rc-<shortsha>; must be outside git repo).
  -h, --help         Show this help message.
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --allow-dirty) ALLOW_DIRTY=1; shift ;;
    --skip-emulator) SKIP_EMULATOR=1; shift ;;
    --strict-16kb) STRICT_16KB=1; shift ;;
    --release) RELEASE=1; shift ;;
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
if inside_repo "$OUT_DIR"; then
  echo "ERROR: staging directory ($OUT_DIR) must be outside the git repository ($REPO_ROOT)" >&2
  exit 1
fi

release_signing_setup || exit 1
GATE_TOTAL=8
[ "$RELEASE" -eq 1 ] && GATE_TOTAL=9

mkdir -p "$OUT_DIR"
GATES_FILE=$(mktemp)
WARN_FILE=$(mktemp)
trap 'rm -f "$GATES_FILE"' EXIT

record_gate() {
  local idx=$1 name=$2 status=$3 dur=$4
  printf '%s\t%s\t%s\t%s\n' "$idx" "$name" "$status" "$dur" >>"$GATES_FILE"
}

run_gate() {
  local idx=$1 name=$2
  shift 2
  local t0 t1 dur rc=0
  echo "=== [Gate $idx/$GATE_TOTAL] $name ==="
  t0=$(date +%s)
  if "$@"; then
    rc=0
  else
    rc=$?
  fi
  t1=$(date +%s)
  dur=$((t1 - t0))
  if [ "$rc" -eq 0 ]; then
    echo "PASS [Gate $idx/$GATE_TOTAL] $name (${dur}s)"
    record_gate "$idx" "$name" "PASS" "$dur"
    return 0
  else
    echo "FAIL [Gate $idx/$GATE_TOTAL] $name (exit=$rc, ${dur}s)" >&2
    record_gate "$idx" "$name" "FAIL" "$dur"
    return "$rc"
  fi
}

# 16 KB page size (A19): every 64-bit native library must be 16 KB aligned (Android 15+ devices with 16 KB pages,
# Google Play's rule). Prints the full inventory (library, ELF LOAD alignment). An app-built or unknown library
# below 16 KB FAILS (libgoose_core.so, libsqlite3.so, anything new). A known third-party library below it is a
# WARNING recorded in the gate receipt; --strict-16kb fails on those too. Measured from the offline Gradle cache:
# CameraX 1.3.4's libimage_processing_util_jni.so is 4 KB (16 KB arrived in 1.4.0, not cached offline);
# tesseract4android 4.8.0, the Swift 6.4.1 Android runtime and NDK libc++_shared.so are 16 KB.
is_third_party_lib() {
  case "$(basename "$1")" in
    libimage_processing_util_jni.so) return 0 ;;                                      # CameraX
    libtesseract.so|libleptonica.so|libjpeg.so|libpngx.so) return 0 ;;                # tesseract4android
    libswift*.so|libFoundation*.so|lib_Foundation*.so|libdispatch.so|libBlocksRuntime.so) return 0 ;;  # Swift runtime
    libTesting.so|lib_Testing*.so|libXCTest.so|libc++_shared.so) return 0 ;;          # Swift runtime / NDK
    *) return 1 ;;
  esac
}

check_16kb_alignment() {
  local apk=$1 zipalign_bin out inventory lib align fail="" warn=""
  zipalign_bin=$(command -v zipalign || ls "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"/build-tools/*/zipalign 2>/dev/null | sort -V | tail -1)
  if [ -x "$zipalign_bin" ]; then
    # Only libraries stored uncompressed are zip-aligned; this build packs them compressed (useLegacyPackaging),
    # so the ELF LOAD alignment below is the real test.
    if ! out=$("$zipalign_bin" -c -P 16 -v 4 "$apk" 2>&1); then
      while IFS= read -r lib; do
        if is_third_party_lib "$lib"; then warn+="$lib (zip offset not 16 KB)"$'\n'; else fail+="$lib (zip offset not 16 KB)"$'\n'; fi
      done < <(grep -E '\.so .*\(BAD' <<<"$out" | grep -oE 'lib/[^ ]+\.so' || true)
      grep -qE '\.so .*\(BAD' <<<"$out" || fail+="zipalign -c -P 16 failed on $apk"$'\n'
    fi
  else
    echo "NOTE: zipalign not found, zip alignment not checked (ELF alignment still is)" >&2
  fi
  # Each 64-bit library's smallest ELF LOAD segment alignment, the `Align` column of `llvm-readelf -l`.
  inventory=$(python3 - "$apk" <<'PY'
import struct, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    for n in sorted(z.namelist()):
        if not (n.startswith("lib/arm64-v8a/") or n.startswith("lib/x86_64/")) or not n.endswith(".so"):
            continue
        d = z.read(n)
        if d[:4] != b"\x7fELF" or d[4] != 2:
            continue
        phoff, = struct.unpack_from("<Q", d, 32)
        phentsize, phnum = struct.unpack_from("<HH", d, 54)
        aligns = [struct.unpack_from("<IIQQQQQQ", d, phoff + i * phentsize)[7] for i in range(phnum)
                  if struct.unpack_from("<I", d, phoff + i * phentsize)[0] == 1]
        print("%s\t%d" % (n, min(aligns) if aligns else 0))
PY
) || return 1
  echo "native library inventory (LOAD align) in $apk:"
  while IFS=$'\t' read -r lib align; do
    [ -n "$lib" ] || continue
    if [ "$align" -ge 16384 ]; then
      echo "  ok          $lib ($align)"
    elif is_third_party_lib "$lib"; then
      echo "  third-party $lib ($align)"
      warn+="$lib (LOAD align $align)"$'\n'
    else
      echo "  FAIL        $lib ($align)"
      fail+="$lib (LOAD align $align)"$'\n'
    fi
  done <<<"$inventory"
  grep -q 'lib/arm64-v8a/libgoose_core\.so' <<<"$inventory" || fail+="lib/arm64-v8a/libgoose_core.so missing from inventory"$'\n'
  warn=$(printf '%s' "$warn" | sed '/^$/d'); fail=$(printf '%s' "$fail" | sed '/^$/d')
  if [ -n "$warn" ]; then
    echo "WARNING: third-party native libraries not 16 KB aligned in $apk:" >&2
    echo "$warn" | sed 's/^/  /' >&2
    printf '%s\n' "$warn" >>"$WARN_FILE"
  fi
  if [ -n "$fail" ]; then
    echo "ERROR: app-built or unknown native libraries not 16 KB aligned in $apk:" >&2
    echo "$fail" | sed 's/^/  /' >&2
    return 1
  fi
  if [ -n "$warn" ] && [ "$STRICT_16KB" -eq 1 ]; then
    echo "ERROR: --strict-16kb set, failing" >&2
    return 1
  fi
  echo "verified 16 KB alignment of app-built native libraries in $apk"
}

assemble_full_debug_and_verify() {
  (cd noop-android/android && ANDROID_NDK_HOME="$NOOP_NDK_HOME" ./gradlew --offline :app:assembleFullDebug) || return 1
  local full_apk apk_listing
  full_apk=$(newest_apk full)
  [ -n "$full_apk" ] || { echo "ERROR: no full debug APK found after :app:assembleFullDebug" >&2; return 1; }
  apk_listing=$(unzip -l "$full_apk") || return 1
  grep -q 'lib/arm64-v8a/libgoose_core\.so$' <<<"$apk_listing" || { echo "ERROR: $full_apk lacks lib/arm64-v8a/libgoose_core.so" >&2; return 1; }
  echo "verified lib/arm64-v8a/libgoose_core.so inside $full_apk"
  identity_check_apk "full (core)" "$full_apk" io.github.creasybear.goose.debug || return 1
  check_16kb_alignment "$full_apk" || return 1
}

LIVE_RELEASE_DEST=""
DEMO_RELEASE_DEST=""
assemble_release_and_verify() {
  # R8 and lintVital for both flavors thrash the default 2 GiB daemon heap ("GC is thrashing"), as lint does (step_lint).
  (cd noop-android/android && ANDROID_NDK_HOME="$NOOP_NDK_HOME" ./gradlew --offline \
    "-Dorg.gradle.jvmargs=-Xmx6g -Dfile.encoding=UTF-8" :app:assembleFullRelease :app:assembleDemoRelease) || return 1
  local full demo suffix
  full=$(newest_release_apk full); demo=$(newest_release_apk demo)
  [ -n "$full" ] && [ -n "$demo" ] || { echo "ERROR: release APKs not found after assemble*Release" >&2; return 1; }
  check_16kb_alignment "$full" || return 1
  check_16kb_alignment "$demo" || return 1
  local live_dest demo_dest
  suffix=$([ "$SIGN" -eq 1 ] && echo release || echo release-unsigned)
  live_dest="$OUT_DIR/goose-rc-${SHORT_SHA}-live-$suffix.apk"
  demo_dest="$OUT_DIR/goose-rc-${SHORT_SHA}-demo-$suffix.apk"
  # Both or neither: a half-staged pair never reaches the receipt or the staging directory.
  if ! sign_or_copy_release "$full" "$live_dest" || ! sign_or_copy_release "$demo" "$demo_dest"; then
    rm -f "$live_dest" "$demo_dest"
    return 1
  fi
  LIVE_RELEASE_DEST=$live_dest
  DEMO_RELEASE_DEST=$demo_dest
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
    echo "=== [Gate 6/$GATE_TOTAL] emulator_demo (skipped: --skip-emulator) ==="
    record_gate 6 "emulator_demo" "skipped" 0
    echo "=== [Gate 7/$GATE_TOTAL] network (skipped: --skip-emulator) ==="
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
  if [ "$OVERALL" = "PASS" ] && [ "$RELEASE" -eq 1 ]; then
    run_or_abort 9 "assemble_release" assemble_release_and_verify || true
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
python3 - "$GATES_FILE" "$OUT_DIR" "$COMMIT_SHA" "$SHORT_SHA" "$TIMESTAMP_UTC" "$IS_DIRTY" "$SKIP_EMULATOR" "$OVERALL" "$FAILED_GATE" "$LIVE_DEST" "$DEMO_DEST" "$WARN_FILE" "$LIVE_RELEASE_DEST" "$DEMO_RELEASE_DEST" <<'PY'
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
    warn_file,
    live_release_dest,
    demo_release_dest,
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
for key, p_str in [("live_debug_apk", live_dest), ("demo_debug_apk", demo_dest),
                   ("live_release_apk", live_release_dest), ("demo_release_apk", demo_release_dest)]:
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
    "warnings": {"native_libs_not_16kb_aligned": [l for l in Path(warn_file).read_text(encoding="utf-8").splitlines() if l.strip()]},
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
