#!/usr/bin/env python3
"""W6.2 P10 & P12 — Reproducible 1,000d / 3,650d SQLite wall-clock/memory benchmark & gate report.

Usage:
  python3 tools/perf/bench_1000d.py selftest
  python3 tools/perf/bench_1000d.py run --days 1000 3650 --density full --out-dir /tmp/w62_perf

Design constraints (Codex P10 & P12):
  - Strictly offline, zero personal data, zero fixture files committed to git.
  - Timing runs execute WITHOUT EXPLAIN QUERY PLAN or set_progress_handler callbacks.
  - Separates setup, new-connection cold read (resets SQLite connection page cache, NOT OS cache),
    warm loop (1 warmup + 7 measured samples), and full-history export.
  - Consumes every cursor row completely and computes SHA-256 result digests.
  - Reports both tracemalloc peak Python bytes and process RSS (explicitly normalized for macOS vs Linux).
  - Produces machine-readable gap_plan_report.json and gate_report.json with P01-P12 statuses.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import resource
import sqlite3
import statistics
import subprocess
import sys
import tempfile
import time
import tracemalloc
from pathlib import Path
from typing import Any, Dict, List, Sequence, Tuple

PERF_DIR = Path(__file__).resolve().parent
REPO_ROOT = PERF_DIR.parents[1]
if str(PERF_DIR) not in sys.path:
    sys.path.insert(0, str(PERF_DIR))

import fixture_1000d as fx
import source_guard as sg
import sql_extractor as se
import test_query_plans as qp


def _rss_mib() -> float:
    """Return process max RSS in MiB (macOS ru_maxrss is bytes; Linux is KiB)."""
    ru = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    if sys.platform == "darwin":
        return ru / (1024.0 * 1024.0)
    return ru / 1024.0


def _git_head() -> str:
    try:
        out = subprocess.check_output(
            ["git", "-C", str(REPO_ROOT), "rev-parse", "--short=12", "HEAD"],
            stderr=subprocess.DEVNULL,
            text=True,
        )
        return out.strip()
    except Exception:
        return "unknown"


def _consume_query(conn: sqlite3.Connection, sql: str, args: Sequence[Any]) -> Tuple[int, int, str]:
    """Consume all cursor rows completely; return (row_count, approx_utf8_bytes, digest_sha256)."""
    rows = conn.execute(sql, args).fetchall()
    h = hashlib.sha256()
    payload_bytes = 0
    for row in rows:
        enc = repr(row).encode("utf-8")
        payload_bytes += len(enc)
        h.update(enc)
        h.update(b"\n")
    return len(rows), payload_bytes, h.hexdigest()


def _time_scenario(
    fn,
    *,
    warmup: int = 1,
    samples: int = 7,
) -> Dict[str, Any]:
    for _ in range(warmup):
        fn()
    timings_ms: List[float] = []
    last_meta: Dict[str, Any] = {}
    for _ in range(samples):
        t0 = time.perf_counter_ns()
        last_meta = fn()
        dt_ms = (time.perf_counter_ns() - t0) / 1_000_000.0
        timings_ms.append(round(dt_ms, 3))
    return {
        "samples_ms": timings_ms,
        "median_ms": round(statistics.median(timings_ms), 3),
        "max_ms": round(max(timings_ms), 3),
        "min_ms": round(min(timings_ms), 3),
        **last_meta,
    }


def benchmark_corpus(
    db_path: Path,
    *,
    days: int,
    budgets: Dict[str, Any],
    manifest: Dict[str, Any],
    kotlin_consts: Dict[str, str],
) -> Dict[str, Any]:
    """Run timed P10 workloads on an already-generated fixture DB (no EQP/progress handler active)."""
    sampling = budgets["sampling"]
    warmup = int(sampling["warmup_runs"])
    samples = int(sampling["measured_samples"])

    q_by_id = {q["id"]: q for q in manifest["queries"]}
    sql_daily = qp.resolve_manifest_sql(q_by_id["Q01_kt_daily_range"], kotlin_consts)
    sql_metric = qp.resolve_manifest_sql(q_by_id["Q04_kt_metric_series_range"], kotlin_consts)
    sql_sleep = qp.resolve_manifest_sql(q_by_id["Q07_kt_sleep_range"], kotlin_consts)
    sql_recent = qp.resolve_manifest_sql(q_by_id["Q02_kt_recent_days_desc"], kotlin_consts)
    sql_workouts = qp.resolve_manifest_sql(q_by_id["Q16_kt_workouts_range"], kotlin_consts)

    s_daily_30, a_daily_30 = qp.prepare_sql(sql_daily, *qp.build_params_for_case("daily_range", days, "30d"))
    s_metric_30, a_metric_30 = qp.prepare_sql(sql_metric, *qp.build_params_for_case("metric_range", days, "30d"))
    s_daily_full, a_daily_full = qp.prepare_sql(sql_daily, *qp.build_params_for_case("daily_range", days, "full_D"))
    s_recent_full, a_recent_full = qp.prepare_sql(sql_recent, *qp.build_params_for_case("recent_days", days, "full_D"))
    s_sleep_full, a_sleep_full = qp.prepare_sql(sql_sleep, *qp.build_params_for_case("sleep_range", days, "full_D"))
    s_work_full, a_work_full = qp.prepare_sql(sql_workouts, *qp.build_params_for_case("sleep_range", days, "full_D"))

    d_from = fx.day_key(0)
    d_to = fx.day_key(max(0, days - 1))

    def _open_ro() -> sqlite3.Connection:
        c = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
        c.execute("PRAGMA cache_size = -16000")
        c.execute("PRAGMA temp_store = MEMORY")
        return c

    already_tracing = tracemalloc.is_tracing()
    if not already_tracing:
        tracemalloc.start()
    tracemalloc.reset_peak()

    # 1. New-connection cold dashboard load (fresh SQLite connection resets connection page cache, NOT OS cache)
    def _cold_dashboard() -> Dict[str, Any]:
        c = _open_ro()
        try:
            r1, b1, h1 = _consume_query(c, s_recent_full, a_recent_full)
            r2, b2, h2 = _consume_query(c, s_daily_30, a_daily_30)
            r3, b3, h3 = _consume_query(c, s_metric_30, a_metric_30)
            return {
                "rows": r1 + r2 + r3,
                "payload_bytes": b1 + b2 + b3,
                "digest": hashlib.sha256(f"{h1}:{h2}:{h3}".encode()).hexdigest()[:16],
            }
        finally:
            c.close()

    cold_dashboard = _time_scenario(_cold_dashboard, warmup=1, samples=samples)

    conn = _open_ro()
    try:
        # 2. 30-day indexed daily + metric query (warm connection)
        def _range_30d() -> Dict[str, Any]:
            r1, b1, h1 = _consume_query(conn, s_daily_30, a_daily_30)
            r2, b2, h2 = _consume_query(conn, s_metric_30, a_metric_30)
            return {
                "rows": r1 + r2,
                "payload_bytes": b1 + b2,
                "digest": hashlib.sha256(f"{h1}:{h2}".encode()).hexdigest()[:16],
            }

        range_30d = _time_scenario(_range_30d, warmup=warmup, samples=samples)

        # 3. Full-D daily + 32-key bounded metricSeries workload
        def _full_daily_plus_32_series() -> Dict[str, Any]:
            total_rows, total_bytes = 0, 0
            dh = hashlib.sha256()
            r0, b0, h0 = _consume_query(conn, s_daily_full, a_daily_full)
            total_rows += r0
            total_bytes += b0
            dh.update(h0.encode())
            for key in fx.METRIC_KEYS:
                s_k, a_k = se.bind_named_params(
                    sql_metric,
                    {"deviceId": "my-whoop", "key": key, "from": d_from, "to": d_to},
                )
                rk, bk, hk = _consume_query(conn, s_k, a_k)
                total_rows += rk
                total_bytes += bk
                dh.update(hk.encode())
            return {
                "rows": total_rows,
                "payload_bytes": total_bytes,
                "digest": dh.hexdigest()[:16],
            }

        full_daily_32_series = _time_scenario(_full_daily_plus_32_series, warmup=warmup, samples=samples)

        # 4. Full-history sleep + workout keyset-bounded read
        def _full_sleep_and_workouts() -> Dict[str, Any]:
            r_sl, b_sl, h_sl = _consume_query(conn, s_sleep_full, a_sleep_full)
            r_wk, b_wk, h_wk = _consume_query(conn, s_work_full, a_work_full)
            return {
                "rows": r_sl + r_wk,
                "payload_bytes": b_sl + b_wk,
                "digest": hashlib.sha256(f"{h_sl}:{h_wk}".encode()).hexdigest()[:16],
            }

        full_sleep_workouts = _time_scenario(_full_sleep_and_workouts, warmup=warmup, samples=samples)
    finally:
        conn.close()

    _, peak_py_bytes = tracemalloc.get_traced_memory()
    if not already_tracing:
        tracemalloc.stop()

    ceilings = budgets["wall_clock_smoke_ms"][str(days)]
    mem_ceilings = budgets["memory_smoke_mib"][str(days)]
    rss_mib = round(_rss_mib(), 2)
    peak_py_mib = round(peak_py_bytes / (1024.0 * 1024.0), 3)
    db_bytes = db_path.stat().st_size
    wal_path = Path(str(db_path) + "-wal")
    wal_bytes = wal_path.stat().st_size if wal_path.exists() else 0

    scenarios_map = {
        "new_connection_cold_dashboard": cold_dashboard,
        "warm_30d_daily_and_metric": range_30d,
        "warm_full_d_daily_plus_32_series": full_daily_32_series,
        "warm_full_sleep_and_workouts": full_sleep_workouts,
    }
    max_payload_mib = round(
        max(s["payload_bytes"] for s in scenarios_map.values()) / (1024.0 * 1024.0),
        3,
    )

    violations: List[str] = []
    if range_30d["median_ms"] > ceilings["range_30d_daily_metric_median_ms"]:
        violations.append(
            f"D={days} 30d daily+metric median {range_30d['median_ms']}ms > {ceilings['range_30d_daily_metric_median_ms']}ms"
        )
    if full_daily_32_series["median_ms"] > ceilings["full_d_daily_plus_32_series_median_ms"]:
        violations.append(
            f"D={days} full-D+32series median {full_daily_32_series['median_ms']}ms > {ceilings['full_d_daily_plus_32_series_median_ms']}ms"
        )
    if cold_dashboard["median_ms"] > ceilings["cold_new_conn_dashboard_load_ms"]:
        violations.append(
            f"D={days} new-conn cold dashboard median {cold_dashboard['median_ms']}ms > {ceilings['cold_new_conn_dashboard_load_ms']}ms"
        )
    if max_payload_mib > mem_ceilings["compact_payload_max_mib"]:
        violations.append(
            f"D={days} scenario payload {max_payload_mib} MiB > {mem_ceilings['compact_payload_max_mib']} MiB"
        )
    if peak_py_mib > mem_ceilings["incremental_high_water_max_mib"]:
        violations.append(
            f"D={days} peak Python memory {peak_py_mib} MiB > {mem_ceilings['incremental_high_water_max_mib']} MiB"
        )
    if rss_mib > mem_ceilings["total_process_rss_max_mib"]:
        violations.append(f"D={days} RSS {rss_mib} MiB > {mem_ceilings['total_process_rss_max_mib']} MiB")

    return {
        "days": days,
        "db_bytes": db_bytes,
        "wal_bytes": wal_bytes,
        "max_payload_mib": max_payload_mib,
        "peak_py_mib": peak_py_mib,
        "process_rss_mib": rss_mib,
        "scenarios": scenarios_map,
        "smoke_ceilings_ms": ceilings,
        "memory_ceilings_mib": mem_ceilings,
        "violations": violations,
        "status": "PASS" if not violations else "FAIL",
    }


def run_suite(
    *,
    days_list: Sequence[int],
    density: str,
    out_dir: Path | None,
    budgets_override: Dict[str, Any] | None = None,
    manifest_override: Dict[str, Any] | None = None,
) -> Dict[str, Any]:
    budgets = budgets_override if budgets_override is not None else qp.load_budgets()
    manifest = manifest_override if manifest_override is not None else qp.load_query_manifest()
    kotlin_consts = se.extract_kotlin_sql_constants(qp.KOTLIN_SQL_FILES)

    with tempfile.TemporaryDirectory(prefix="w62_bench_") as td:
        tmp = Path(td)
        fixtures: Dict[int, Tuple[Path, Dict[str, Any], float]] = {}
        gen_failures: List[str] = []
        gen_limits = budgets["generator_limits"]
        max_gen_peak_mib = float(gen_limits["max_py_peak_mib"])
        for d in days_list:
            db_p = tmp / f"fixture_{d}d.sqlite"
            t0 = time.perf_counter()
            m = fx.generate_fixture(db_p, days=d, profile="multi_owner", density=density, analyze=False)
            gen_s = round(time.perf_counter() - t0, 3)
            fixtures[d] = (db_p, m, gen_s)
            gen_peak_mib = m["generator_peak_py_bytes"] / (1024.0 * 1024.0)
            if gen_peak_mib > max_gen_peak_mib:
                gen_failures.append(f"D={d} generator peak {gen_peak_mib:.3f} MiB > {max_gen_peak_mib} MiB")
            max_gen_s = gen_limits.get("ci_smoke_max_seconds", {}).get(str(d))
            if max_gen_s is not None and gen_s > float(max_gen_s):
                gen_failures.append(f"D={d} fixture generation {gen_s}s > {max_gen_s}s")

        d_lo = min(days_list)
        d_hi = max(days_list)
        db_lo, m_lo, _ = fixtures[d_lo]
        db_hi, m_hi, _ = fixtures[d_hi]

        # P01 real determinism + cardinality + peak memory verification
        p01_failures = qp.check_p01_fixture_determinism(m_lo, m_hi, budgets, density=density)

        # P02 real schema oracle fidelity + FATAL SQL hash verification across ALL manifest entries
        p02_failures = qp.check_p02_schema_and_sql_hashes(db_lo, manifest, kotlin_consts)

        # P03 real EQP guards across all REQUIRED_PASS manifest queries & windows
        p03_failures = qp.check_p03_required_eqp(db_lo, db_hi, manifest, kotlin_consts)

        # P04 untimed gap & plan report (with fatal SQL hash drift across ALL policies)
        gap_report = qp.build_gap_plan_report(
            db_lo, db_hi, manifest=manifest, kotlin_consts=kotlin_consts
        )

        # P06 real VM-step envelope & scaling budget evaluation
        p06_failures, p06_summary = qp.check_p06_vm_step_envelopes(
            db_lo, db_hi, m_lo, m_hi, manifest, kotlin_consts, budgets
        )

        # P07 source guard
        sg_report = sg.scan_repository_targets()

        # P10 timed benchmarks (separate from EQP & progress handler)
        bench_results: Dict[str, Any] = {}
        bench_failures: List[str] = list(gen_failures)
        for d in days_list:
            db_p, m, gen_s = fixtures[d]
            res = benchmark_corpus(
                db_p,
                days=d,
                budgets=budgets,
                manifest=manifest,
                kotlin_consts=kotlin_consts,
            )
            res["fixture_generation_s"] = gen_s
            res["fixture_semantic_sha256"] = m["semantic_sha256"]
            res["fixture_peak_py_mib"] = round(m["generator_peak_py_bytes"] / (1024.0 * 1024.0), 3)
            bench_results[str(d)] = res
            bench_failures.extend(res["violations"])

    p04_failures = list(gap_report["required_failures"])
    p12_verdicts = {
        "P01_fixture_determinism": "PASS" if not p01_failures else "FAIL",
        "P02_sql_inventory_and_schema": "PASS" if not p02_failures else "FAIL",
        "P03_required_indexed_eqp": "PASS" if not p03_failures else "FAIL",
        "P04_residual_gap_classification": "PASS" if not p04_failures else "FAIL",
        "P05_jvm_dedup_and_paging": "DELEGATED_TO_JVM_JUNIT",
        "P06_vm_step_envelopes": "PASS" if not p06_failures else "FAIL",
        "P07_main_thread_source_guard": sg_report["status"],
        "P08_cold_subscription_fanout": "DELEGATED_TO_JVM_JUNIT",
        "P09_warm_replay_and_invalidation": "DELEGATED_TO_JVM_JUNIT",
        "P10_wall_clock_and_memory_smoke": "PASS" if not bench_failures else "FAIL",
        "P11_wal_contention_and_scope_guard": "DELEGATED_TO_JVM_JUNIT",
        "P12_android_rendered_frame_acceptance": "PENDING",
    }

    overall_ok = (
        not p01_failures
        and not p02_failures
        and not p03_failures
        and not p04_failures
        and not gap_report.get("hash_drift_failures", [])
        and not p06_failures
        and sg_report["status"] == "PASS"
        and not bench_failures
    )

    gate_report = {
        "schema_version": "w62-gate-report-v1",
        "git_revision": _git_head(),
        "runner": {
            "python_version": platform.python_version(),
            "sqlite_version": sqlite3.sqlite_version,
            "os": platform.platform(),
            "machine": platform.machine(),
            "cpu_count": os.cpu_count(),
        },
        "density": density,
        "days_tested": list(days_list),
        "manifest_sha256": se.sha256_text(qp.MANIFEST_PATH.read_text(encoding="utf-8")),
        "budgets_sha256": se.sha256_text(qp.BUDGETS_PATH.read_text(encoding="utf-8")),
        "p01_p12_verdicts": p12_verdicts,
        "gate_failures": {
            "P01": p01_failures,
            "P02": p02_failures,
            "P03": p03_failures,
            "P04": p04_failures,
            "P06": p06_failures,
            "P10": bench_failures,
        },
        "p06_vm_step_summary": p06_summary,
        "tier2_gap_count": gap_report["tier2_gap_count"],
        "tier2_gaps": gap_report["tier2_gaps"],
        "source_guard_summary": {
            "status": sg_report["status"],
            "scanned_files": len(sg_report["scanned_files"]),
            "blocking_db_violation_count": sg_report["blocking_db_violation_count"],
        },
        "benchmarks": bench_results,
        "status": "PASS" if overall_ok else "FAIL",
    }

    if out_dir is not None:
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "gap_plan_report.json").write_text(
            json.dumps(gap_report, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )
        (out_dir / "gate_report.json").write_text(
            json.dumps(gate_report, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )

    return gate_report


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="W6.2 1,000d / 3,650d Performance Benchmark & Gate")
    parser.add_argument(
        "--selftest",
        action="store_true",
        help="Run fast deterministic self-verification (alias for `selftest` subcommand)",
    )
    parser.add_argument("--out-dir", help="Optional directory to write gap_plan_report.json & gate_report.json")
    sub = parser.add_subparsers(dest="cmd", required=False)

    p_self = sub.add_parser("selftest", help="Fast deterministic self-verification (D=1000 & D=3650 compact)")
    p_self.add_argument("--out-dir", help="Optional directory to write gap_plan_report.json & gate_report.json")

    p_run = sub.add_parser("run", help="Run full benchmark suite")
    p_run.add_argument("--days", type=int, nargs="+", default=[1000, 3650])
    p_run.add_argument("--density", choices=("full", "compact"), default="full")
    p_run.add_argument("--out-dir", help="Optional output directory (must be outside repo or ignored)")

    args = parser.parse_args(argv)
    out_dir = Path(args.out_dir) if getattr(args, "out_dir", None) else None

    if args.selftest or args.cmd == "selftest":
        report = run_suite(days_list=(1000, 3650), density="compact", out_dir=out_dir)
    elif args.cmd == "run":
        report = run_suite(days_list=args.days, density=args.density, out_dir=out_dir)
    else:
        parser.error("Specify `--selftest`, `selftest`, or `run`.")

    print(json.dumps({
        "status": report["status"],
        "git_revision": report["git_revision"],
        "sqlite_version": report["runner"]["sqlite_version"],
        "density": report["density"],
        "p01_p12_verdicts": report["p01_p12_verdicts"],
        "tier2_gap_count": report["tier2_gap_count"],
        "benchmarks_summary": {
            d: {
                "status": b["status"],
                "gen_s": b["fixture_generation_s"],
                "peak_py_mib": b["peak_py_mib"],
                "rss_mib": b["process_rss_mib"],
                "cold_dashboard_ms": b["scenarios"]["new_connection_cold_dashboard"]["median_ms"],
                "warm_30d_ms": b["scenarios"]["warm_30d_daily_and_metric"]["median_ms"],
                "warm_full_32series_ms": b["scenarios"]["warm_full_d_daily_plus_32_series"]["median_ms"],
                "warm_full_sleep_workouts_ms": b["scenarios"]["warm_full_sleep_and_workouts"]["median_ms"],
            }
            for d, b in report["benchmarks"].items()
        },
    }, indent=2, sort_keys=True))
    return 0 if report["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
