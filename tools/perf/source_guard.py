#!/usr/bin/env python3
"""W6.2 P07 + RC-H4 BLE static source guard — thin backwards-compatible CLI facade.

Delegates lexing, P07 main-thread blocking-sink analysis, and RC-H4 BLE/architecture
checks to dedicated single-responsibility modules sharing one single-pass Kotlin
lexer cache (`KotlinFileCache`):
  - `tools/perf/kotlin_lex.py`       — unified Kotlin lexer & token/AST-lite primitives
  - `tools/perf/p07_main_thread.py`  — P07 main-thread blocking DB/JNI guard
  - `tools/architecture/ble_guard.py` — RC-H4 BLE module/visibility/facade/actor guard

Supports both direct script invocation (`python3 tools/perf/source_guard.py`) and
module invocation (`python3 -m tools.perf.source_guard`).
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Dict, Optional, Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from tools.architecture import ble_guard as bg
from tools.perf import kotlin_lex as kl
from tools.perf import p07_main_thread as p07

ANDROID_ROOT = REPO_ROOT / "noop-android" / "android"
KOTLIN_ROOT = ANDROID_ROOT / "app" / "src" / "main" / "java" / "com" / "noop"

# Backwards-compatible re-exports for callers and unit tests
Token = kl.Token
Violation = kl.Violation
ImportDecl = kl.ImportDecl
FunctionDecl = kl.FunctionDecl
LexedKotlin = kl.LexedKotlin
KotlinFileCache = kl.KotlinFileCache
tokenize_kotlin = kl.tokenize_kotlin
tokenize_kotlin_ble = kl.tokenize_kotlin
lex_kotlin = kl.lex_kotlin
strip_kotlin_comments = kl.strip_kotlin_comments

BLOCKING_SINKS = p07.BLOCKING_SINKS
CANONICAL_OWNERS = p07.CANONICAL_OWNERS
WORKER_DISPATCHER_RE = p07.WORKER_DISPATCHER_RE
MAIN_DISPATCHER_RE = p07.MAIN_DISPATCHER_RE
parse_imports = p07.parse_imports
find_unsafe_suspend_helpers = p07.find_unsafe_suspend_helpers
analyze_kotlin_source = p07.analyze_kotlin_source
scan_p07_targets = p07.scan_p07_targets

BLE_FACADE_REL = bg.BLE_FACADE_REL
BLE_FACADE_LINE_CEILING = bg.BLE_FACADE_LINE_CEILING
MAIN_ACTIVITY_REL = bg.MAIN_ACTIVITY_REL
MAIN_ACTIVITY_LINE_CEILING = bg.MAIN_ACTIVITY_LINE_CEILING
NOOP_PREFS_REL = bg.NOOP_PREFS_REL
SUSPEND_RUN_CATCHING_CEILING = bg.SUSPEND_RUN_CATCHING_CEILING
NON_UI_APP_PACKAGES = bg.NON_UI_APP_PACKAGES
NON_UI_TO_UI_IMPORT_CEILING = bg.NON_UI_TO_UI_IMPORT_CEILING
BLE_PRODUCTION_SOURCE_SETS = bg.BLE_PRODUCTION_SOURCE_SETS
BLE_SUBPROJECTS = bg.BLE_SUBPROJECTS
BLE_EXPECTED_SETTINGS_PROJECTS = bg.BLE_EXPECTED_SETTINGS_PROJECTS
BLE_EXPECTED_PROJECT_EDGES = bg.BLE_EXPECTED_PROJECT_EDGES
BLE_REQUIRED_INTERNAL_IMPLS = bg.BLE_REQUIRED_INTERNAL_IMPLS
BLE_WATCHDOG_CLOCK_APP_FILES = bg.BLE_WATCHDOG_CLOCK_APP_FILES
BLE_WATCHDOG_CLOCK_MODULES = bg.BLE_WATCHDOG_CLOCK_MODULES
BLE_UI_FORBIDDEN_OWNERS = bg.BLE_UI_FORBIDDEN_OWNERS
BLE_UI_FORBIDDEN_OWNER_PACKAGES = bg.BLE_UI_FORBIDDEN_OWNER_PACKAGES
BLE_UI_FORBIDDEN_WILDCARD_PKGS = bg.BLE_UI_FORBIDDEN_WILDCARD_PKGS
BLE_ALLOWED_PUBLIC_API = bg.BLE_ALLOWED_PUBLIC_API
BLE_NON_ACTOR_MAIN_OWNER_FILES = bg.BLE_NON_ACTOR_MAIN_OWNER_FILES
BLE_ALLOWED_FUTURE_GET_CALLABLES = bg.BLE_ALLOWED_FUTURE_GET_CALLABLES
KotlinFileRule = bg.KotlinFileRule
register_arch_rule = bg.register_arch_rule
check_ble_facade_size = bg.check_ble_facade_size
check_ble_facade_state = bg.check_ble_facade_state
check_main_activity_size = bg.check_main_activity_size
analyze_raw_prefs_and_key_guard = bg.analyze_raw_prefs_and_key_guard
check_ble_dead_internal_impls = bg.check_ble_dead_internal_impls
analyze_no_simple_date_format_daykey = bg.analyze_no_simple_date_format_daykey
find_suspend_run_catching_hits = bg.find_suspend_run_catching_hits
check_suspend_run_catching_ratchet = bg.check_suspend_run_catching_ratchet
is_non_ui_app_file = bg.is_non_ui_app_file
analyze_no_non_ui_to_forge_import = bg.analyze_no_non_ui_to_forge_import
find_non_ui_to_ui_imports = bg.find_non_ui_to_ui_imports
check_non_ui_to_ui_import_ratchet = bg.check_non_ui_to_ui_import_ratchet
analyze_ble_ui_source = bg.analyze_ble_ui_source
analyze_ble_main_looper_source = bg.analyze_ble_main_looper_source
analyze_ble_actor_and_timer_source = bg.analyze_ble_actor_and_timer_source
analyze_ble_watchdog_clock = bg.analyze_ble_watchdog_clock
check_ble_graph_and_visibility = bg.check_ble_graph_and_visibility
scan_ble_targets = bg.scan_ble_targets


def scan_repository_targets(
    kotlin_root: Optional[Path] = None,
    android_root: Optional[Path] = None,
    *,
    repo_root: Optional[Path] = None,
    cache: Optional[kl.KotlinFileCache] = None,
) -> Dict[str, object]:
    """Run P07 main-thread and RC-H4 BLE static guards using a shared single-pass lex cache."""
    eff_repo_root = (repo_root or REPO_ROOT).resolve()
    eff_android_root = android_root if android_root is not None else (eff_repo_root / "noop-android" / "android")
    eff_kotlin_root = (
        kotlin_root
        if kotlin_root is not None
        else (eff_android_root / "app" / "src" / "main" / "java" / "com" / "noop")
    )

    file_cache = cache if cache is not None else kl.KotlinFileCache()
    p07_report = p07.scan_p07_targets(eff_kotlin_root, repo_root=eff_repo_root, cache=file_cache)
    ble_report = bg.scan_ble_targets(android_root=eff_android_root, cache=file_cache)

    blocking_db = p07_report["blocking_db_violations"]
    ble_violations = ble_report["ble_violations"]

    return {
        "schema_version": "w62-source-guard-v1",
        "scanned_files": p07_report["scanned_files"],
        "unsafe_repository_helpers": p07_report["unsafe_repository_helpers"],
        "blocking_db_violation_count": p07_report["blocking_db_violation_count"],
        "cpu_jni_advisory_count": p07_report["cpu_jni_advisory_count"],
        "blocking_db_violations": blocking_db,
        "cpu_jni_advisories": p07_report["cpu_jni_advisories"],
        "ble_scanned_files": ble_report["ble_scanned_files"],
        "ble_facade_line_count": ble_report["ble_facade_line_count"],
        "ble_facade_line_ceiling": ble_report["ble_facade_line_ceiling"],
        "main_activity_line_count": ble_report["main_activity_line_count"],
        "main_activity_line_ceiling": ble_report["main_activity_line_ceiling"],
        "suspend_run_catching_count": ble_report["suspend_run_catching_count"],
        "suspend_run_catching_ceiling": ble_report["suspend_run_catching_ceiling"],
        "non_ui_to_ui_import_count": ble_report["non_ui_to_ui_import_count"],
        "non_ui_to_ui_import_ceiling": ble_report["non_ui_to_ui_import_ceiling"],
        "ble_violation_count": ble_report["ble_violation_count"],
        "ble_violations": ble_violations,
        "status": "PASS" if (not blocking_db and not ble_violations) else "FAIL",
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="W6.2 P07 + RC-H4 BLE static source guard")
    parser.add_argument("--json", action="store_true", help="Emit machine-readable JSON")
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=None,
        help="Repository root containing noop-android/android (defaults to auto-detected repo root)",
    )
    args = parser.parse_args(argv)

    report = scan_repository_targets(repo_root=args.repo_root)
    if args.json:
        print(json.dumps(report, indent=2, sort_keys=True))
    else:
        print(
            f"W6.2 P07 + RC-H4 BLE Source Guard: {report['status']} "
            f"(scanned={len(report['scanned_files'])} p07 / {len(report['ble_scanned_files'])} ble files, "
            f"blocking_db_violations={report['blocking_db_violation_count']}, "
            f"ble_violations={report['ble_violation_count']}, "
            f"facade_lines={report['ble_facade_line_count']}/{report['ble_facade_line_ceiling']}, "
            f"main_activity_lines={report['main_activity_line_count']}/{report['main_activity_line_ceiling']}, "
            f"suspend_run_catching={report['suspend_run_catching_count']}/{report['suspend_run_catching_ceiling']}, "
            f"non_ui_to_ui_imports={report['non_ui_to_ui_import_count']}/{report['non_ui_to_ui_import_ceiling']}, "
            f"cpu_jni_advisories={report['cpu_jni_advisory_count']})"
        )
        for v in report["blocking_db_violations"]:
            print(f"  FAIL {v['file']}:{v['line']} [{v['code']}] {v['sink']} — {v['message']}")
        for v in report["ble_violations"]:
            print(f"  FAIL {v['file']}:{v['line']} [{v['code']}] {v['sink']} — {v['message']}")
    return 0 if report["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
