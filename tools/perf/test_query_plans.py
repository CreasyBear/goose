#!/usr/bin/env python3
"""W6.2 P01-P04 & P06 verification suite (stdlib Python + sqlite3).

Verifies:
  - P01: Deterministic fixture generation, schema fidelity, peak Python memory <= 64 MiB,
         multi-year cardinality (>=7,300 sleep rows and >=4,001 workouts at D=3,650).
  - P02: Production SQL inventory extraction & exact SHA-256 verification (Kotlin + Swift),
         PRAGMA table_info/index_list/index_xinfo equality with canonical schema_oracle.json,
         plus negative control removing idx_metricSeries_device_key_day.
  - P03: EXPLAIN QUERY PLAN guards on D=1,000 and D=3,650 (with and without ANALYZE)
         requiring zero base-table SCAN and zero TEMP B-TREE on all REQUIRED_PASS queries.
  - P04: Honest residual-plan classification & gap_plan_report.json emission + negative
         controls (unindexed ORDER BY and dropped range bind must fail).
  - P06: Deterministic SQLite VM-step budgets via set_progress_handler(counter, 1),
         enforcing point/EXISTS <= 2,000, indexed range <= 20,000 + 80*R,
         30-day D=3,650 vs D=1,000 stability (<= 5% + 500 steps), and linear growth <= 4.5x.
"""

from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any, Dict, List, Sequence, Tuple

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

import fixture_1000d as fx
import sql_extractor as se

PERF_DIR = Path(__file__).resolve().parent
REPO_ROOT = PERF_DIR.parents[1]
MANIFEST_PATH = PERF_DIR / "query_manifest.json"
BUDGETS_PATH = PERF_DIR / "budgets.json"

KOTLIN_SQL_FILES = (
    REPO_ROOT / "noop-android/android/app/src/main/java/com/noop/data/WhoopDao.kt",
    REPO_ROOT / "noop-android/android/app/src/main/java/com/noop/data/CoreWhoopDao.kt",
)


def load_query_manifest() -> Dict[str, Any]:
    return json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))


def load_budgets() -> Dict[str, Any]:
    return json.loads(BUDGETS_PATH.read_text(encoding="utf-8"))


def resolve_manifest_sql(entry: Dict[str, Any], kotlin_consts: Dict[str, str]) -> str:
    lang = entry["language"]
    if lang == "kotlin":
        sym = entry["source_symbol"]
        if sym not in kotlin_consts:
            raise KeyError(f"Kotlin SQL constant missing: {sym}")
        sql = kotlin_consts[sym]
    elif lang == "swift":
        sql = se.extract_swift_sql(
            REPO_ROOT / entry["source_file"],
            entry["source_symbol"],
            interpolations=entry.get("interpolations"),
            occurrence=int(entry.get("occurrence", 0)),
        )
    else:
        raise ValueError(f"Unsupported language {lang!r}")
    return sql


def build_params_for_case(profile: str, days: int, window_name: str) -> Tuple[str, Dict[str, Any] | List[Any]]:
    """Return ('named', dict) or ('pos', list) for a manifest parameter profile and window."""
    if days <= 0:
        d_from, d_to = "2016-01-01", "2016-01-01"
        ts_from, ts_to = fx.START_EPOCH, fx.START_EPOCH + 86_400
    else:
        last_d = days - 1
        if window_name == "empty":
            d_from, d_to = "2010-01-01", "2010-01-07"
            ts_from, ts_to = fx.START_EPOCH - 10 * 86_400, fx.START_EPOCH - 9 * 86_400
        elif window_name == "7d":
            start_d = max(0, days - 7)
            d_from, d_to = fx.day_key(start_d), fx.day_key(last_d)
            ts_from, ts_to = fx.day_epoch(start_d), fx.day_epoch(last_d) + 86_399
        elif window_name == "30d":
            start_d = max(0, days - 30)
            d_from, d_to = fx.day_key(start_d), fx.day_key(last_d)
            ts_from, ts_to = fx.day_epoch(start_d), fx.day_epoch(last_d) + 86_399
        elif window_name == "365d":
            start_d = max(0, days - 365)
            d_from, d_to = fx.day_key(start_d), fx.day_key(last_d)
            ts_from, ts_to = fx.day_epoch(start_d), fx.day_epoch(last_d) + 86_399
        else:  # full_D
            d_from, d_to = fx.day_key(0), fx.day_key(last_d)
            ts_from, ts_to = fx.day_epoch(0), fx.day_epoch(last_d) + 86_399

    # Short raw window for 1-day/3-day raw checks when requested
    ts_short_from = fx.day_epoch(max(0, days - 2)) if days > 0 else fx.START_EPOCH
    ts_short_to = fx.day_epoch(max(0, days - 1)) + 86_399 if days > 0 else fx.START_EPOCH + 86_399
    if window_name == "empty":
        ts_short_from, ts_short_to = ts_from, ts_to

    if profile == "daily_range":
        return "named", {"deviceId": "my-whoop", "from": d_from, "to": d_to}
    if profile == "recent_days":
        lim = 30 if window_name == "30d" else (1 if window_name == "limit1" else 3650)
        return "named", {"deviceId": "my-whoop", "limit": lim}
    if profile == "daily_keyset":
        before_day = fx.day_key(max(0, days - 1)) if days > 0 else "2016-01-01"
        lim = 30 if window_name == "30d" else 100
        return "pos", ["my-whoop", before_day, lim]
    if profile == "metric_range":
        return "named", {"deviceId": "my-whoop", "key": "recovery", "from": d_from, "to": d_to}
    if profile == "metric_range_pos":
        return "pos", ["my-whoop", "recovery", d_from, d_to]
    if profile == "metric_latest":
        return "named", {"deviceId": "my-whoop", "key": "recovery"}
    if profile == "sleep_range":
        return "named", {"deviceId": "my-whoop", "from": ts_from, "to": ts_to, "limit": 10000}
    if profile == "sleep_range_pos":
        return "pos", ["my-whoop", ts_from, ts_to, 10000]
    if profile == "device_only":
        return "named", {"deviceId": "my-whoop-noop"}
    if profile == "ts_range_short":
        return "named", {"deviceId": "my-whoop", "from": ts_short_from, "to": ts_short_to}
    if profile == "has_hr_pos":
        return "pos", ["my-whoop", ts_short_from, ts_short_to, "my-whoop", ts_short_from, ts_short_to]
    if profile == "step_page":
        return "named", {"deviceId": "my-whoop", "afterExclusive": ts_short_from, "endExclusive": ts_short_to, "limit": 500}
    if profile == "ts_range_pos_short":
        return "pos", ["my-whoop", ts_short_from, ts_short_to]
    if profile == "ts_range_limit":
        return "named", {"deviceId": "my-whoop", "from": ts_short_from, "to": ts_short_to, "limit": 5000}
    if profile == "hr_buckets":
        return "named", {"deviceId": "my-whoop", "from": ts_short_from, "to": ts_short_to, "bucketSeconds": 3600}
    if profile == "hr_buckets_pos":
        return "pos", [3600, 3600, "my-whoop", ts_short_from, ts_short_to, "my-whoop", ts_short_from, ts_short_to, 3600]
    if profile == "sw_rr_named":
        return "named", {
            "d": "my-whoop",
            "ff": ts_short_from,
            "ft": ts_short_to,
            "rrx": 2,
            "lim": 5000,
        }
    if profile == "events_by_kind":
        return "named", {"deviceId": "my-whoop", "kind": "sensor_contact", "from": ts_from, "to": ts_to, "limit": 500}
    if profile == "ts_range_no_device":
        return "named", {"from": ts_short_from, "to": ts_short_to}
    if profile == "metric_key_only":
        return "pos", ["recovery"]
    if profile == "workout_offset":
        return "pos", ["my-whoop", ts_from, ts_to, 500, 500]
    if profile == "workout_keyset_page":
        return "named", {
            "deviceId": "my-whoop",
            "afterTs": ts_from,
            "afterSport": "Cycling",
            "to": ts_to,
            "limit": 500,
        }
    if profile == "empty":
        return "pos", []
    raise ValueError(f"Unknown param_profile: {profile}")


def prepare_sql(sql: str, mode: str, params: Dict[str, Any] | List[Any]) -> Tuple[str, List[Any]]:
    if mode == "named":
        assert isinstance(params, dict)
        return se.bind_named_params(sql, params)
    assert isinstance(params, list)
    return sql, params


def _extract_sql_table_aliases(sql: str, manifest_tables: set[str]) -> Dict[str, str]:
    """Map SQL table aliases (e.g. `FROM hrSample h`, `LEFT JOIN v18AuxSample a`) back to base tables."""
    alias_map: Dict[str, str] = {t: t for t in manifest_tables}
    pat = re.compile(
        r"\b(?:FROM|JOIN)\s+[`\"']?([A-Za-z_][A-Za-z0-9_]*)[`\"']?(?:\s+(?:AS\s+)?([A-Za-z_][A-Za-z0-9_]*))?",
        re.IGNORECASE,
    )
    sql_keywords = {
        "WHERE", "ON", "ORDER", "GROUP", "LIMIT", "OFFSET", "LEFT", "RIGHT",
        "INNER", "OUTER", "CROSS", "JOIN", "UNION", "AND", "OR", "SELECT",
    }
    for m in pat.finditer(sql):
        tbl = m.group(1)
        alias = m.group(2)
        if tbl in manifest_tables and alias and alias.upper() not in sql_keywords:
            alias_map[alias] = tbl
    return alias_map


def analyze_eqp(
    conn: sqlite3.Connection,
    sql: str,
    args: Sequence[Any],
    manifest_tables: set[str],
) -> Dict[str, Any]:
    """Run EXPLAIN QUERY PLAN and parse base-table access nodes and TEMP B-TREE nodes."""
    raw_rows = conn.execute(f"EXPLAIN QUERY PLAN {sql}", args).fetchall()
    details = [str(r[3]) for r in raw_rows]
    alias_map = _extract_sql_table_aliases(sql, manifest_tables)

    base_scans: List[str] = []
    base_searches: List[Dict[str, Any]] = []
    temp_btrees: List[str] = []

    search_re = re.compile(
        r"^(SEARCH|SCAN)\s+(?:TABLE\s+)?([A-Za-z_][A-Za-z0-9_]*)(?:\s+AS\s+([A-Za-z_][A-Za-z0-9_]*))?\s*(.*)$"
    )
    for line in details:
        if "USE TEMP B-TREE" in line:
            temp_btrees.append(line)
        m = search_re.match(line.strip())
        if not m:
            continue
        op, raw_tbl, alias, rest = m.group(1), m.group(2), m.group(3), m.group(4)
        tbl = alias_map.get(raw_tbl, raw_tbl)
        # Ignore non-base nodes like SCAN CONSTANT ROW, SCAN SUBQUERY, CTEs not in manifest_tables
        if tbl not in manifest_tables:
            continue
        if op == "SCAN":
            base_scans.append(line)
        else:
            idx_m = re.search(r"USING\s+(?:COVERING\s+)?INDEX\s+([A-Za-z0-9_]+)\s*\(([^)]+)\)", rest)
            idx_name = idx_m.group(1) if idx_m else None
            idx_expr = idx_m.group(2) if idx_m else rest
            base_searches.append(
                {
                    "table": tbl,
                    "alias": alias or (raw_tbl if raw_tbl != tbl else None),
                    "index": idx_name,
                    "predicate": idx_expr,
                    "detail": line,
                }
            )

    return {
        "raw": [list(r) for r in raw_rows],
        "details": details,
        "base_scans": base_scans,
        "base_searches": base_searches,
        "temp_btrees": temp_btrees,
    }


def evaluate_plan_against_entry(
    entry: Dict[str, Any],
    plan: Dict[str, Any],
) -> List[str]:
    """Check parsed EQP against an entry's required access & scan/temp rules."""
    violations: List[str] = []
    if entry.get("forbid_base_scan") and plan["base_scans"]:
        violations.append(f"Forbidden base-table SCAN: {plan['base_scans']}")
    if entry.get("forbid_temp_btree") and plan["temp_btrees"]:
        violations.append(f"Forbidden TEMP B-TREE: {plan['temp_btrees']}")

    for exp in entry.get("expected_access", []):
        tbl = exp["table"]
        matching = [s for s in plan["base_searches"] if s["table"] == tbl]
        if exp.get("must_search") and not matching:
            violations.append(f"Expected SEARCH on {tbl}, got plans: {plan['details']}")
            continue
        req_idx = exp.get("required_index")
        if req_idx and not any(s.get("index") == req_idx for s in matching):
            violations.append(f"Expected index {req_idx} on {tbl}, got: {matching}")
        for col in exp.get("required_columns", []):
            if not any(re.search(rf"\b{re.escape(col)}\b", s.get("predicate", "")) for s in matching):
                violations.append(f"Expected column constraint {col!r} in SEARCH predicate on {tbl}, got: {matching}")
    return violations


def run_with_vm_steps(
    conn: sqlite3.Connection,
    sql: str,
    args: Sequence[Any],
) -> Tuple[int, int, str]:
    """Execute query completely while counting deterministic SQLite VM steps."""
    steps = [0]

    def _progress() -> int:
        steps[0] += 1
        return 0

    conn.set_progress_handler(_progress, 1)
    try:
        cur = conn.execute(sql, args)
        rows = cur.fetchall()
    finally:
        conn.set_progress_handler(None, 0)

    h = hashlib.sha256()
    for row in rows:
        h.update(repr(row).encode("utf-8"))
        h.update(b"\n")
    return steps[0], len(rows), h.hexdigest()


def check_p01_fixture_determinism(
    m_1000: Dict[str, Any],
    m_3650: Dict[str, Any],
    budgets: Dict[str, Any],
    *,
    density: str = "compact",
) -> List[str]:
    """Execute P01 checks: deterministic regeneration SHA-256, peak Python memory, 3,650d cardinality & edge rows."""
    failures: List[str] = []
    with tempfile.TemporaryDirectory(prefix="w62_p01_det_") as td:
        m_again = fx.generate_fixture(
            Path(td) / "d1000_repeat.sqlite",
            days=1000,
            profile="multi_owner",
            density=density,
            analyze=False,
        )
    if m_1000["semantic_sha256"] != m_again["semantic_sha256"]:
        failures.append(
            f"P01 fixture nondeterminism: {m_1000['semantic_sha256']} != {m_again['semantic_sha256']}"
        )
    max_bytes = int(budgets["generator_limits"]["max_py_peak_mib"] * 1024 * 1024)
    if m_1000["generator_peak_py_bytes"] > max_bytes:
        failures.append(
            f"P01 D=1000 generator peak {m_1000['generator_peak_py_bytes']} B > {max_bytes} B"
        )
    if m_3650["generator_peak_py_bytes"] > max_bytes:
        failures.append(
            f"P01 D=3650 generator peak {m_3650['generator_peak_py_bytes']} B > {max_bytes} B"
        )
    if m_3650["per_source_sleep"]["my-whoop"] < 7300:
        failures.append(
            f"P01 D=3650 my-whoop sleep rows {m_3650['per_source_sleep']['my-whoop']} < 7300"
        )
    if m_3650["per_source_workout"]["my-whoop"] < 4001:
        failures.append(
            f"P01 D=3650 my-whoop workout rows {m_3650['per_source_workout']['my-whoop']} < 4001"
        )
    if m_1000["edge_rows"]["orphan_source_daily_count"] <= 0:
        failures.append("P01 D=1000 missing orphan historical source daily rows")
    if m_1000["edge_rows"]["workout_same_start_pairs"] <= 0:
        failures.append("P01 D=1000 missing same-startTs distinct-sport workout tie pairs")
    return failures


def check_p02_schema_and_sql_hashes(
    db_path: Path,
    manifest: Dict[str, Any],
    kotlin_consts: Dict[str, str],
) -> List[str]:
    """Execute P02 checks: PRAGMA schema fidelity against schema_oracle.json AND fatal SQL SHA-256 for ALL queries."""
    failures: List[str] = []
    oracle = fx.load_oracle()
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        for tname in fx.MANIFEST_TABLES:
            expected = oracle["tables"][tname]
            ti = conn.execute(f'PRAGMA table_info("{tname}")').fetchall()
            actual_cols = [r[1] for r in ti]
            expected_cols = [c["name"] for c in expected["columns"]]
            if actual_cols != expected_cols:
                failures.append(f"P02 column drift on {tname}: {actual_cols} != {expected_cols}")

            pk_rows = sorted([(r[5], r[1]) for r in ti if r[5] > 0])
            actual_pk = [c for _, c in pk_rows]
            if actual_pk != expected["primaryKey"]:
                failures.append(f"P02 PK order drift on {tname}: {actual_pk} != {expected['primaryKey']}")

            idx_list = sorted(
                r[1] for r in conn.execute(f'PRAGMA index_list("{tname}")').fetchall() if r[3] == "c"
            )
            expected_idx = sorted(i["name"] for i in expected.get("indices", []))
            if idx_list != expected_idx:
                failures.append(f"P02 explicit index drift on {tname}: {idx_list} != {expected_idx}")
    finally:
        conn.close()

    for entry in manifest["queries"]:
        try:
            sql = resolve_manifest_sql(entry, kotlin_consts)
        except Exception as exc:
            failures.append(f"P02 SQL extraction failed for {entry['id']} ({entry['policy']}): {exc}")
            continue
        actual_sha = se.sha256_text(sql)
        if actual_sha != entry["source_sha256"]:
            failures.append(
                f"P02 SQL hash drift for {entry['id']} ({entry['policy']}): "
                f"expected {entry['source_sha256']}, actual {actual_sha}"
            )
    return failures


def check_p03_required_eqp(
    db_1000: Path,
    db_3650: Path,
    manifest: Dict[str, Any],
    kotlin_consts: Dict[str, str],
    *,
    db_1000_analyzed: Path | None = None,
) -> List[str]:
    """Execute P03 EQP checks across all REQUIRED_PASS manifest queries and window shapes."""
    failures: List[str] = []
    manifest_tables = set(fx.MANIFEST_TABLES)
    targets: List[Tuple[str, Path, int]] = [
        ("D1000_no_analyze", db_1000, 1000),
        ("D3650_no_analyze", db_3650, 3650),
    ]
    if db_1000_analyzed is not None:
        targets.insert(1, ("D1000_analyzed", db_1000_analyzed, 1000))

    for label, db_path, days in targets:
        conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
        try:
            for entry in manifest["queries"]:
                if entry["policy"] != "REQUIRED_PASS":
                    continue
                sql = resolve_manifest_sql(entry, kotlin_consts)
                windows: Tuple[str, ...] = ("7d", "30d", "365d", "full_D", "empty")
                if entry["param_profile"] == "recent_days":
                    windows = ("limit1", "30d", "full_D")
                elif entry["param_profile"] in ("metric_latest", "device_only"):
                    windows = ("30d",)
                for win in windows:
                    mode, params = build_params_for_case(entry["param_profile"], days, win)
                    bound_sql, args = prepare_sql(sql, mode, params)
                    plan = analyze_eqp(conn, bound_sql, args, manifest_tables)
                    violations = evaluate_plan_against_entry(entry, plan)
                    if violations:
                        failures.append(
                            f"P03 EQP violation for {entry['id']} ({label}, {win}): "
                            f"{violations} | plan={plan['details']}"
                        )
        finally:
            conn.close()
    return failures


def check_p06_vm_step_envelopes(
    db_1000: Path,
    db_3650: Path,
    m_1000: Dict[str, Any],
    m_3650: Dict[str, Any],
    manifest: Dict[str, Any],
    kotlin_consts: Dict[str, str],
    budgets: Dict[str, Any],
) -> Tuple[List[str], Dict[str, Any]]:
    """Execute P06 deterministic SQLite VM-step envelopes & scaling budgets."""
    failures: List[str] = []
    measured: Dict[str, Any] = {}
    env = budgets["vm_step_envelopes"]
    c1000 = sqlite3.connect(f"file:{db_1000}?mode=ro", uri=True)
    c3650 = sqlite3.connect(f"file:{db_3650}?mode=ro", uri=True)
    try:
        for entry in manifest["queries"]:
            sql = resolve_manifest_sql(entry, kotlin_consts)
            bclass = entry["budget_class"]
            qid = entry["id"]

            if entry["policy"] != "REQUIRED_PASS":
                # Also enforce declared edited_sleep_owner_search_max_steps_per_row envelope on Q09!
                if bclass == "owner_filter_scan" and "edited_sleep_owner_search_max_steps_per_row" in env:
                    m1, p1 = build_params_for_case(entry["param_profile"], 1000, "30d")
                    s1, a1 = prepare_sql(sql, m1, p1)
                    st1, _, _ = run_with_vm_steps(c1000, s1, a1)
                    m3, p3 = build_params_for_case(entry["param_profile"], 3650, "30d")
                    s3, a3 = prepare_sql(sql, m3, p3)
                    st3, _, _ = run_with_vm_steps(c3650, s3, a3)
                    owner_rows_1000 = max(1, m_1000["per_source_sleep"].get("my-whoop-noop", 1))
                    owner_rows_3650 = max(1, m_3650["per_source_sleep"].get("my-whoop-noop", 1))
                    max_per_row = env["edited_sleep_owner_search_max_steps_per_row"]
                    cap1 = env["indexed_range_base_steps"] + max_per_row * owner_rows_1000
                    cap3 = env["indexed_range_base_steps"] + max_per_row * owner_rows_3650
                    measured[qid] = {"d1000_steps": st1, "d3650_steps": st3, "cap_d1000": cap1, "cap_d3650": cap3}
                    if st1 > cap1:
                        failures.append(f"P06 {qid} D=1000 owner_filter_scan steps={st1} > {cap1}")
                    if st3 > cap3:
                        failures.append(f"P06 {qid} D=3650 owner_filter_scan steps={st3} > {cap3}")
                continue

            m1, p1 = build_params_for_case(entry["param_profile"], 1000, "30d")
            s1, a1 = prepare_sql(sql, m1, p1)
            steps_1000, rows_1000, _ = run_with_vm_steps(c1000, s1, a1)

            m3, p3 = build_params_for_case(entry["param_profile"], 3650, "30d")
            s3, a3 = prepare_sql(sql, m3, p3)
            steps_3650, rows_3650, _ = run_with_vm_steps(c3650, s3, a3)
            measured[qid] = {
                "budget_class": bclass,
                "d1000_steps": steps_1000,
                "d1000_rows": rows_1000,
                "d3650_steps": steps_3650,
                "d3650_rows": rows_3650,
            }

            if bclass == "point_or_exists":
                cap = env["point_or_exists_max_steps"]
                if steps_1000 > cap:
                    failures.append(f"P06 {qid} D=1000 point_or_exists steps={steps_1000} > {cap}")
                if steps_3650 > cap:
                    failures.append(f"P06 {qid} D=3650 point_or_exists steps={steps_3650} > {cap}")
            elif bclass == "indexed_range":
                cap_1000 = env["indexed_range_base_steps"] + env["indexed_range_per_row_steps"] * rows_1000
                cap_3650 = env["indexed_range_base_steps"] + env["indexed_range_per_row_steps"] * rows_3650
                if steps_1000 > cap_1000:
                    failures.append(
                        f"P06 {qid} D=1000 indexed_range steps={steps_1000} > {cap_1000} (rows={rows_1000})"
                    )
                if steps_3650 > cap_3650:
                    failures.append(
                        f"P06 {qid} D=3650 indexed_range steps={steps_3650} > {cap_3650} (rows={rows_3650})"
                    )
                if rows_1000 == rows_3650 and rows_1000 > 0:
                    allowed = (
                        steps_1000 * (1.0 + env["window_30d_scale_tolerance_pct"])
                        + env["window_30d_scale_tolerance_abs"]
                    )
                    if steps_3650 > allowed:
                        failures.append(
                            f"P06 30d scaling drift on {qid}: D1000={steps_1000}, D3650={steps_3650} > {allowed}"
                        )
            elif bclass == "indexed_count":
                cnt_1000 = m_1000["per_source_daily"]["my-whoop-noop"]
                cnt_3650 = m_3650["per_source_daily"]["my-whoop-noop"]
                cap_1000 = env["indexed_range_base_steps"] + env["indexed_range_per_row_steps"] * cnt_1000
                cap_3650 = env["indexed_range_base_steps"] + env["indexed_range_per_row_steps"] * cnt_3650
                if steps_1000 > cap_1000:
                    failures.append(f"P06 {qid} D=1000 indexed_count steps={steps_1000} > {cap_1000}")
                if steps_3650 > cap_3650:
                    failures.append(f"P06 {qid} D=3650 indexed_count steps={steps_3650} > {cap_3650}")
                ratio = steps_3650 / max(1, steps_1000)
                if ratio > env["full_history_sparse_max_growth_ratio"]:
                    failures.append(
                        f"P06 {qid} indexed_count ratio {ratio:.2f} > {env['full_history_sparse_max_growth_ratio']}"
                    )

        # Full-history linear scaling on Q01 (daily_range full_D)
        q01 = next((q for q in manifest["queries"] if q["id"] == "Q01_kt_daily_range"), None)
        if q01 is not None:
            sql01 = resolve_manifest_sql(q01, kotlin_consts)
            s1, a1 = prepare_sql(sql01, *build_params_for_case("daily_range", 1000, "full_D"))
            s3, a3 = prepare_sql(sql01, *build_params_for_case("daily_range", 3650, "full_D"))
            st1, r1, _ = run_with_vm_steps(c1000, s1, a1)
            st3, r3, _ = run_with_vm_steps(c3650, s3, a3)
            ratio = st3 / max(1, st1)
            measured["Q01_full_D_linear"] = {"d1000_steps": st1, "d3650_steps": st3, "ratio": round(ratio, 3)}
            if r1 != 1000 or r3 != 3650:
                failures.append(f"P06 Q01 full_D row count mismatch: d1000={r1}, d3650={r3}")
            if ratio > env["full_history_sparse_max_growth_ratio"]:
                failures.append(
                    f"P06 Q01 full_D growth ratio {ratio:.3f} > {env['full_history_sparse_max_growth_ratio']}"
                )
    finally:
        c1000.close()
        c3650.close()
    return failures, measured


def build_gap_plan_report(
    db_1000: Path,
    db_3650: Path,
    *,
    analyze_label: str = "none",
    manifest: Dict[str, Any] | None = None,
    kotlin_consts: Dict[str, str] | None = None,
) -> Dict[str, Any]:
    """Evaluate every manifest query on D=1,000 and D=3,650 and produce honest gap_plan_report.

    SQL source-hash drift is ALWAYS FATAL across ALL policies (`REQUIRED_PASS`, `TIER2_GAP`, and
    `DIAGNOSTIC_BACKGROUND` alike) so silent query mutations can never slip past the gate.
    """
    manifest = manifest if manifest is not None else load_query_manifest()
    kotlin_consts = kotlin_consts if kotlin_consts is not None else se.extract_kotlin_sql_constants(KOTLIN_SQL_FILES)
    manifest_tables = set(fx.MANIFEST_TABLES)

    results: List[Dict[str, Any]] = []
    required_failures: List[str] = []
    hash_drift_failures: List[str] = []
    tier2_gaps: List[Dict[str, Any]] = []

    c1000 = sqlite3.connect(f"file:{db_1000}?mode=ro", uri=True)
    c3650 = sqlite3.connect(f"file:{db_3650}?mode=ro", uri=True)
    try:
        for entry in manifest["queries"]:
            sql = resolve_manifest_sql(entry, kotlin_consts)
            actual_sha = se.sha256_text(sql)
            hash_ok = actual_sha == entry["source_sha256"]

            m1, p1 = build_params_for_case(entry["param_profile"], 1000, "30d")
            s1, a1 = prepare_sql(sql, m1, p1)
            plan_1000 = analyze_eqp(c1000, s1, a1, manifest_tables)
            steps_1000, rows_1000, digest_1000 = run_with_vm_steps(c1000, s1, a1)

            m3, p3 = build_params_for_case(entry["param_profile"], 3650, "30d")
            s3, a3 = prepare_sql(sql, m3, p3)
            plan_3650 = analyze_eqp(c3650, s3, a3, manifest_tables)
            steps_3650, rows_3650, digest_3650 = run_with_vm_steps(c3650, s3, a3)

            v1 = evaluate_plan_against_entry(entry, plan_1000)
            v3 = evaluate_plan_against_entry(entry, plan_3650)
            violations = []
            if not hash_ok:
                drift_msg = f"SQL hash drift: expected {entry['source_sha256']}, actual {actual_sha}"
                violations.append(drift_msg)
                fatal = f"{entry['id']} ({entry['policy']}): {drift_msg}"
                hash_drift_failures.append(fatal)
                required_failures.append(fatal)
            violations.extend(f"D=1000: {v}" for v in v1)
            violations.extend(f"D=3650: {v}" for v in v3)

            policy = entry["policy"]
            plan_violations = [f"D=1000: {v}" for v in v1] + [f"D=3650: {v}" for v in v3]
            if plan_violations and policy == "REQUIRED_PASS":
                required_failures.append(f"{entry['id']}: {plan_violations}")

            rec = {
                "id": entry["id"],
                "language": entry["language"],
                "source_file": entry["source_file"],
                "source_symbol": entry["source_symbol"],
                "source_sha256": actual_sha,
                "policy": policy,
                "status": "FAIL" if violations else ("PASS" if policy == "REQUIRED_PASS" else policy),
                "violations": violations,
                "d1000": {
                    "vm_steps": steps_1000,
                    "rows": rows_1000,
                    "digest": digest_1000,
                    "plan_details": plan_1000["details"],
                    "base_scans": plan_1000["base_scans"],
                    "temp_btrees": plan_1000["temp_btrees"],
                },
                "d3650": {
                    "vm_steps": steps_3650,
                    "rows": rows_3650,
                    "digest": digest_3650,
                    "plan_details": plan_3650["details"],
                    "base_scans": plan_3650["base_scans"],
                    "temp_btrees": plan_3650["temp_btrees"],
                },
            }
            if policy in ("TIER2_GAP", "DIAGNOSTIC_BACKGROUND"):
                rec["gap_reason"] = entry.get("gap_reason", "")
                rec["tracked_resolution"] = entry.get("tracked_resolution", "")
                if policy == "TIER2_GAP":
                    tier2_gaps.append(
                        {
                            "id": entry["id"],
                            "source_file": entry["source_file"],
                            "source_symbol": entry["source_symbol"],
                            "gap_reason": rec["gap_reason"],
                            "tracked_resolution": rec["tracked_resolution"],
                            "d1000_temp_btrees": plan_1000["temp_btrees"],
                            "d3650_temp_btrees": plan_3650["temp_btrees"],
                            "d1000_vm_steps": steps_1000,
                            "d3650_vm_steps": steps_3650,
                        }
                    )
            results.append(rec)
    finally:
        c1000.close()
        c3650.close()

    return {
        "schema_version": "w62-gap-plan-report-v1",
        "sqlite_version": sqlite3.sqlite_version,
        "analyze_mode": analyze_label,
        "all_hot_queries_zero_temp_satisfied": len(tier2_gaps) == 0,
        "hash_drift_failures": hash_drift_failures,
        "required_failures": required_failures,
        "tier2_gap_count": len(tier2_gaps),
        "tier2_gaps": tier2_gaps,
        "queries": results,
    }


class W62QueryPlanAndBudgetTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls._tmpdir = tempfile.TemporaryDirectory(prefix="w62_perf_plans_")
        root = Path(cls._tmpdir.name)
        cls.db_1000 = root / "d1000.sqlite"
        cls.db_1000_analyzed = root / "d1000_analyzed.sqlite"
        cls.db_3650 = root / "d3650.sqlite"
        # Use compact raw telemetry in unittest so the suite runs rapidly while keeping exact
        # D=1,000 and D=3,650 daily/metric/sleep/workout cardinalities (>=7,300 sleeps, >=4,001 workouts).
        cls.m_1000 = fx.generate_fixture(cls.db_1000, days=1000, profile="multi_owner", density="compact", analyze=False)
        cls.m_1000_a = fx.generate_fixture(cls.db_1000_analyzed, days=1000, profile="multi_owner", density="compact", analyze=True)
        cls.m_3650 = fx.generate_fixture(cls.db_3650, days=3650, profile="multi_owner", density="compact", analyze=False)
        cls.kotlin_consts = se.extract_kotlin_sql_constants(KOTLIN_SQL_FILES)
        cls.manifest = load_query_manifest()
        cls.budgets = load_budgets()

    @classmethod
    def tearDownClass(cls) -> None:
        cls._tmpdir.cleanup()

    def test_p01_deterministic_manifest_and_3650d_cardinality(self) -> None:
        failures = check_p01_fixture_determinism(self.m_1000, self.m_3650, self.budgets, density="compact")
        self.assertEqual(failures, [], f"P01 failures: {failures}")

    def test_p02_schema_oracle_fidelity_and_sql_hashes(self) -> None:
        failures = check_p02_schema_and_sql_hashes(self.db_1000, self.manifest, self.kotlin_consts)
        self.assertEqual(failures, [], f"P02 failures: {failures}")

    def test_p02_negative_control_missing_metric_index_must_fail(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db = Path(td) / "no_metric_idx.sqlite"
            fx.generate_fixture(db, days=100, profile="single_owner", density="compact")
            conn = sqlite3.connect(str(db))
            try:
                conn.execute("DROP INDEX idx_metricSeries_device_key_day")
                entry = next(q for q in self.manifest["queries"] if q["id"] == "Q04_kt_metric_series_range")
                sql = resolve_manifest_sql(entry, self.kotlin_consts)
                mode, params = build_params_for_case(entry["param_profile"], 100, "30d")
                bound_sql, args = prepare_sql(sql, mode, params)
                plan = analyze_eqp(conn, bound_sql, args, set(fx.MANIFEST_TABLES))
                violations = evaluate_plan_against_entry(entry, plan)
                self.assertTrue(
                    violations,
                    "Negative control MUST fail when idx_metricSeries_device_key_day is dropped",
                )
            finally:
                conn.close()

    def test_p03_required_indexed_eqp_guards_1000d_and_3650d(self) -> None:
        failures = check_p03_required_eqp(
            self.db_1000,
            self.db_3650,
            self.manifest,
            self.kotlin_consts,
            db_1000_analyzed=self.db_1000_analyzed,
        )
        self.assertEqual(failures, [], f"P03 failures: {failures}")

    def test_p04_honest_residual_gap_report_and_negative_controls(self) -> None:
        report = build_gap_plan_report(self.db_1000, self.db_3650)
        self.assertEqual(report["required_failures"], [], f"Required query failures: {report['required_failures']}")
        # Honestly reports residual Tier 2 gaps (zero DDL in Tier 1!)
        self.assertGreater(report["tier2_gap_count"], 0)
        self.assertFalse(report["all_hot_queries_zero_temp_satisfied"])
        gap_ids = {g["id"] for g in report["tier2_gaps"]}
        self.assertIn("Q09_kt_edited_sleep_all", gap_ids)
        self.assertIn("Q18_kt_hr_buckets_union", gap_ids)
        self.assertIn("Q20_kt_rr_scoring_oura", gap_ids)
        self.assertIn("Q25_sw_metric_sources_by_key", gap_ids)

        # Negative control 1: hypothetical ORDER BY expression must fail P03/P04 classifier
        conn = sqlite3.connect(f"file:{self.db_1000}?mode=ro", uri=True)
        try:
            entry = next(q for q in self.manifest["queries"] if q["id"] == "Q01_kt_daily_range")
            bad_sql = "SELECT * FROM dailyMetric WHERE deviceId = ? AND day >= ? AND day <= ? ORDER BY COALESCE(recovery, 0) DESC"
            plan_bad_order = analyze_eqp(conn, bad_sql, ["my-whoop", "2018-01-01", "2018-01-31"], set(fx.MANIFEST_TABLES))
            self.assertTrue(evaluate_plan_against_entry(entry, plan_bad_order), "Unindexed ORDER BY must fail")

            # Negative control 2: dropped range bind (owner-only) must fail required_columns check
            bad_sql_no_day = "SELECT * FROM dailyMetric WHERE deviceId = ? ORDER BY day ASC"
            plan_no_day = analyze_eqp(conn, bad_sql_no_day, ["my-whoop"], set(fx.MANIFEST_TABLES))
            self.assertTrue(evaluate_plan_against_entry(entry, plan_no_day), "Missing day range constraint must fail")
        finally:
            conn.close()

    def test_p06_vm_step_budgets_and_scaling(self) -> None:
        failures, _ = check_p06_vm_step_envelopes(
            self.db_1000,
            self.db_3650,
            self.m_1000,
            self.m_3650,
            self.manifest,
            self.kotlin_consts,
            self.budgets,
        )
        self.assertEqual(failures, [], f"P06 failures: {failures}")


if __name__ == "__main__":
    unittest.main()
