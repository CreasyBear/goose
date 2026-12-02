#!/usr/bin/env python3
"""Local read-only JSON-RPC 2.0 MCP stdio bridge for Goose Bio-Profile Warehouse (Phase 5A).

Zero external dependencies (Python 3 standard library only).
Zero network sockets ever opened.
SQLite is opened strictly in read-only URI mode (`mode=ro`).

Exposes 6 tools over MCP stdio (`initialize`, `tools/list`, `tools/call`):
  1. bio_snapshot
  2. drift_decomposition
  3. nof1_leaderboard
  4. sailing_telemetry_summary
  5. calibration_report
  6. raw_coverage_audit
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import statistics
import sys
from pathlib import Path
from typing import Any, Callable, Dict, IO, List, Optional, Sequence

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from calibrate import (  # noqa: E402
    SAILING_KEYWORDS,
    STRENGTH_KEYWORDS,
    _matches_any,
    evaluate_drift_decomposition,
    evaluate_nof1_leaderboard,
    evaluate_recovery_backtest,
    evaluate_strain_calibration,
)
from warehouse import connect_warehouse, load_merged_cycles, raw_coverage_audit  # noqa: E402

SERVER_NAME = "goose-bio-profile"
SERVER_VERSION = "1.0.0"
DEFAULT_PROTOCOL_VERSION = "2024-11-05"


def _window_stats(rows: Sequence[Dict[str, Any]]) -> Dict[str, Any]:
    if not rows:
        return {"days": 0}

    def _agg(key: str) -> Dict[str, Optional[float]]:
        vals = [float(r[key]) for r in rows if r.get(key) is not None]
        if not vals:
            return {"count": 0, "mean": None, "median": None, "min": None, "max": None}
        return {
            "count": len(vals),
            "mean": round(sum(vals) / len(vals), 2),
            "median": round(statistics.median(vals), 2),
            "min": round(min(vals), 2),
            "max": round(max(vals), 2),
        }

    return {
        "days": len(rows),
        "date_range": [rows[0]["day"], rows[-1]["day"]],
        "hrv_rmssd_ms": _agg("hrv_rmssd_ms"),
        "resting_hr_bpm": _agg("resting_hr_bpm"),
        "recovery_score_pct": _agg("recovery_score_pct"),
        "day_strain": _agg("day_strain"),
        "asleep_duration_min": _agg("asleep_duration_min"),
        "sleep_efficiency_pct": _agg("sleep_efficiency_pct"),
    }


def tool_bio_snapshot(db_path: Path, args: Dict[str, Any]) -> Dict[str, Any]:
    source_tier = args.get("source_tier")
    as_of_day = args.get("as_of_day")
    conn = connect_warehouse(db_path, readonly=True)
    try:
        cycles = load_merged_cycles(conn, source_tier=source_tier)
        if as_of_day:
            cycles = [c for c in cycles if str(c["day"]) <= str(as_of_day)]
        workout_count = int(conn.execute("SELECT COUNT(*) FROM workouts").fetchone()[0])
        journal_count = int(conn.execute("SELECT COUNT(*) FROM journal_entries").fetchone()[0])
        bundle_count = int(conn.execute("SELECT COUNT(*) FROM raw_bundles").fetchone()[0])
    finally:
        conn.close()

    if not cycles:
        return {
            "status": "EMPTY",
            "coverage": {
                "cycles": 0,
                "workouts": workout_count,
                "journal_entries": journal_count,
                "raw_bundles": bundle_count,
            },
        }

    latest_day = str(cycles[-1]["day"])
    latest_dt = dt.date.fromisoformat(latest_day)

    def _trailing(days: int) -> List[Dict[str, Any]]:
        cutoff = (latest_dt - dt.timedelta(days=days - 1)).isoformat()
        return [c for c in cycles if str(c["day"]) >= cutoff]

    tier_counts: Dict[str, int] = {}
    for c in cycles:
        t = str(c["source_tier"])
        tier_counts[t] = tier_counts.get(t, 0) + 1

    return {
        "status": "OK",
        "latest_day": latest_day,
        "latest_cycle": {
            "day": latest_day,
            "source_tier": cycles[-1]["source_tier"],
            "recovery_score_pct": cycles[-1].get("recovery_score_pct"),
            "hrv_rmssd_ms": cycles[-1].get("hrv_rmssd_ms"),
            "resting_hr_bpm": cycles[-1].get("resting_hr_bpm"),
            "day_strain": cycles[-1].get("day_strain"),
            "asleep_duration_min": cycles[-1].get("asleep_duration_min"),
            "sleep_efficiency_pct": cycles[-1].get("sleep_efficiency_pct"),
        },
        "windows": {
            "trailing_7d": _window_stats(_trailing(7)),
            "trailing_30d": _window_stats(_trailing(30)),
            "trailing_90d": _window_stats(_trailing(90)),
            "all_time": _window_stats(cycles),
        },
        "coverage": {
            "cycles": len(cycles),
            "workouts": workout_count,
            "journal_entries": journal_count,
            "raw_bundles": bundle_count,
            "date_range": [cycles[0]["day"], latest_day],
            "resolved_tier_counts": tier_counts,
        },
    }


def tool_drift_decomposition(db_path: Path, args: Dict[str, Any]) -> Dict[str, Any]:
    source_tier = args.get("source_tier")
    conn = connect_warehouse(db_path, readonly=True)
    try:
        cycles = load_merged_cycles(conn, source_tier=source_tier)
        if source_tier:
            workouts = [
                dict(r)
                for r in conn.execute(
                    "SELECT * FROM workouts WHERE source_tier = ? ORDER BY workout_start_ts ASC",
                    (source_tier,),
                )
            ]
            journal = [
                dict(r)
                for r in conn.execute(
                    "SELECT * FROM journal_entries WHERE source_tier = ? ORDER BY day ASC",
                    (source_tier,),
                )
            ]
        else:
            workouts = [dict(r) for r in conn.execute("SELECT * FROM workouts ORDER BY workout_start_ts ASC")]
            journal = [dict(r) for r in conn.execute("SELECT * FROM journal_entries ORDER BY day ASC")]
    finally:
        conn.close()
    return evaluate_drift_decomposition(cycles, workouts, journal)


def tool_nof1_leaderboard(db_path: Path, args: Dict[str, Any]) -> Dict[str, Any]:
    metric = str(args.get("metric") or "hrv_rmssd_ms")
    min_n = int(args.get("min_n", 10))
    seed = int(args.get("seed", 42))
    limit = args.get("limit")
    source_tier = args.get("source_tier")

    conn = connect_warehouse(db_path, readonly=True)
    try:
        cycles = load_merged_cycles(conn, source_tier=source_tier)
        if source_tier:
            journal = [
                dict(r)
                for r in conn.execute(
                    "SELECT * FROM journal_entries WHERE source_tier = ? ORDER BY day ASC",
                    (source_tier,),
                )
            ]
        else:
            journal = [dict(r) for r in conn.execute("SELECT * FROM journal_entries ORDER BY day ASC")]
    finally:
        conn.close()

    res = evaluate_nof1_leaderboard(cycles, journal, metric=metric, min_n=min_n, seed=seed)
    if limit is not None:
        lim = max(1, int(limit))
        res["leaderboard"] = res["leaderboard"][:lim]
    return res


def tool_sailing_telemetry_summary(db_path: Path, args: Dict[str, Any]) -> Dict[str, Any]:
    days = args.get("days")
    from_day = args.get("from_day")
    to_day = args.get("to_day")
    source_tier = args.get("source_tier")

    conn = connect_warehouse(db_path, readonly=True)
    try:
        if source_tier:
            workouts = [
                dict(r)
                for r in conn.execute(
                    "SELECT * FROM workouts WHERE source_tier = ? ORDER BY workout_start_ts ASC",
                    (source_tier,),
                )
            ]
        else:
            workouts = [dict(r) for r in conn.execute("SELECT * FROM workouts ORDER BY workout_start_ts ASC")]

        # Optional high-frequency raw HR samples from Goose bundles for burst verification
        raw_hr_rows = conn.execute(
            "SELECT unix_s, hr_bpm FROM raw_decoded_samples WHERE stream = 'hr' AND hr_bpm IS NOT NULL ORDER BY unix_s ASC"
        ).fetchall()
    finally:
        conn.close()

    if workouts and days is not None:
        latest = dt.date.fromisoformat(str(workouts[-1]["day"]))
        cutoff = (latest - dt.timedelta(days=max(1, int(days)) - 1)).isoformat()
        workouts = [w for w in workouts if str(w["day"]) >= cutoff]
    if from_day:
        workouts = [w for w in workouts if str(w["day"]) >= str(from_day)]
    if to_day:
        workouts = [w for w in workouts if str(w["day"]) <= str(to_day)]

    sailing_ws = [w for w in workouts if _matches_any(w.get("activity_name"), SAILING_KEYWORDS)]
    strength_ws = [w for w in workouts if _matches_any(w.get("activity_name"), STRENGTH_KEYWORDS)]

    def _zone_summary(ws: Sequence[Dict[str, Any]]) -> Dict[str, float]:
        totals = {f"zone_{z}_min": 0.0 for z in range(1, 6)}
        for w in ws:
            dur = float(w.get("duration_min") or 0.0)
            for z in range(1, 6):
                pct = float(w.get(f"hr_zone_{z}_pct") or 0.0)
                totals[f"zone_{z}_min"] += dur * pct / 100.0
        return {k: round(v, 2) for k, v in totals.items()}

    # Count Z4-Z5 peak burst intervals inside sailing sessions (from workout max_hr / Z4+Z5% and raw HR if overlapping)
    raw_hr_list = [(int(r["unix_s"]), int(r["hr_bpm"])) for r in raw_hr_rows]
    sailing_sessions_detail = []
    peak_hrs = []
    burst_session_count = 0
    total_raw_bursts = 0

    for w in sailing_ws:
        start_ts = int(w["workout_start_ts"])
        end_ts = int(w.get("workout_end_ts") or start_ts)
        max_hr = float(w["max_hr_bpm"]) if w.get("max_hr_bpm") is not None else None
        avg_hr = float(w["avg_hr_bpm"]) if w.get("avg_hr_bpm") is not None else None
        z45_pct = float(w.get("hr_zone_4_pct") or 0.0) + float(w.get("hr_zone_5_pct") or 0.0)
        if max_hr is not None:
            peak_hrs.append(max_hr)
        if z45_pct >= 5.0 or (max_hr is not None and max_hr >= 155.0):
            burst_session_count += 1

        # Detect contiguous high-HR bursts (>= 152 bpm for >= 5s) if raw 1Hz HR covers this session
        overlapping_hr = [h for ts, h in raw_hr_list if start_ts <= ts <= end_ts]
        raw_bursts = 0
        run_len = 0
        for h in overlapping_hr:
            if h >= 152:
                run_len += 1
            else:
                if run_len >= 5:
                    raw_bursts += 1
                run_len = 0
        if run_len >= 5:
            raw_bursts += 1
        total_raw_bursts += raw_bursts

        sailing_sessions_detail.append(
            {
                "day": w["day"],
                "activity_name": w["activity_name"],
                "duration_min": round(float(w.get("duration_min") or 0.0), 1),
                "activity_strain": round(float(w["activity_strain"]), 2) if w.get("activity_strain") is not None else None,
                "avg_hr_bpm": round(avg_hr, 1) if avg_hr is not None else None,
                "max_hr_bpm": round(max_hr, 1) if max_hr is not None else None,
                "z4_z5_pct": round(z45_pct, 1),
                "raw_hr_bursts": raw_bursts,
            }
        )

    sail_total_min = sum(float(w.get("duration_min") or 0.0) for w in sailing_ws)
    str_total_min = sum(float(w.get("duration_min") or 0.0) for w in strength_ws)
    sail_strains = [float(w["activity_strain"]) for w in sailing_ws if w.get("activity_strain") is not None]
    str_strains = [float(w["activity_strain"]) for w in strength_ws if w.get("activity_strain") is not None]
    sail_avg_hrs = [float(w["avg_hr_bpm"]) for w in sailing_ws if w.get("avg_hr_bpm") is not None]

    # Yearly sailing vs strength comparison
    yearly_mix: Dict[str, Dict[str, Any]] = {}
    for w in sailing_ws:
        yr = str(w["day"])[:4]
        entry = yearly_mix.setdefault(
            yr, {"sailing_sessions": 0, "sailing_hours": 0.0, "strength_sessions": 0, "strength_hours": 0.0}
        )
        entry["sailing_sessions"] += 1
        entry["sailing_hours"] = round(entry["sailing_hours"] + float(w.get("duration_min") or 0.0) / 60.0, 2)
    for w in strength_ws:
        yr = str(w["day"])[:4]
        entry = yearly_mix.setdefault(
            yr, {"sailing_sessions": 0, "sailing_hours": 0.0, "strength_sessions": 0, "strength_hours": 0.0}
        )
        entry["strength_sessions"] += 1
        entry["strength_hours"] = round(entry["strength_hours"] + float(w.get("duration_min") or 0.0) / 60.0, 2)

    return {
        "sailing": {
            "session_count": len(sailing_ws),
            "total_duration_hours": round(sail_total_min / 60.0, 2),
            "mean_session_min": round(sail_total_min / len(sailing_ws), 1) if sailing_ws else None,
            "mean_strain": round(sum(sail_strains) / len(sail_strains), 2) if sail_strains else None,
            "max_strain": round(max(sail_strains), 2) if sail_strains else None,
            "mean_avg_hr_bpm": round(sum(sail_avg_hrs) / len(sail_avg_hrs), 1) if sail_avg_hrs else None,
            "peak_hr_bpm": round(max(peak_hrs), 1) if peak_hrs else None,
            "sessions_with_high_intensity_bursts": burst_session_count,
            "raw_1hz_burst_events": total_raw_bursts,
            "hr_zone_minutes": _zone_summary(sailing_ws),
            "recent_sessions": sailing_sessions_detail[-10:],
        },
        "strength_comparison": {
            "session_count": len(strength_ws),
            "total_duration_hours": round(str_total_min / 60.0, 2),
            "mean_session_min": round(str_total_min / len(strength_ws), 1) if strength_ws else None,
            "mean_strain": round(sum(str_strains) / len(str_strains), 2) if str_strains else None,
            "sailing_to_strength_hour_ratio": (
                round(sail_total_min / str_total_min, 2) if str_total_min > 0 else None
            ),
        },
        "yearly_sailing_vs_strength": dict(sorted(yearly_mix.items())),
    }


def tool_calibration_report(db_path: Path, args: Dict[str, Any]) -> Dict[str, Any]:
    train_fraction = float(args.get("train_fraction", 0.70))
    source_tier = args.get("source_tier")
    conn = connect_warehouse(db_path, readonly=True)
    try:
        cycles = load_merged_cycles(conn, source_tier=source_tier)
        if source_tier:
            workouts = [
                dict(r)
                for r in conn.execute(
                    "SELECT * FROM workouts WHERE source_tier = ? ORDER BY workout_start_ts ASC",
                    (source_tier,),
                )
            ]
        else:
            workouts = [dict(r) for r in conn.execute("SELECT * FROM workouts ORDER BY workout_start_ts ASC")]
    finally:
        conn.close()

    return {
        "T-REC-01": evaluate_recovery_backtest(cycles, train_fraction=train_fraction),
        "T-STR-01": evaluate_strain_calibration(cycles, workouts, train_fraction=train_fraction),
    }


def tool_raw_coverage_audit(db_path: Path, args: Dict[str, Any]) -> Dict[str, Any]:
    conn = connect_warehouse(db_path, readonly=True)
    try:
        return raw_coverage_audit(conn)
    finally:
        conn.close()


TOOL_SPECS: List[Dict[str, Any]] = [
    {
        "name": "bio_snapshot",
        "description": "Trailing 7d / 30d / 90d / all-time physiological baseline, latest cycle, and coverage.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "as_of_day": {"type": "string", "description": "Optional YYYY-MM-DD cutoff day."},
                "source_tier": {
                    "type": "string",
                    "enum": ["whoop_csv_import", "goose_mg_live", "synthetic"],
                },
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "drift_decomposition",
        "description": "Yearly and quarterly HRV/RHR longitudinal drift decomposition with E-ID evidence and competing H-ID hypotheses.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "source_tier": {
                    "type": "string",
                    "enum": ["whoop_csv_import", "goose_mg_live", "synthetic"],
                },
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "nof1_leaderboard",
        "description": "Strictly causal prior-30d rolling-median detrended N-of-1 journal/stack leaderboard with 3-day moving-block bootstrap 95% CIs.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "metric": {
                    "type": "string",
                    "enum": ["hrv_rmssd_ms", "resting_hr_bpm", "recovery_score_pct", "deep_sleep_min"],
                    "default": "hrv_rmssd_ms",
                },
                "min_n": {"type": "integer", "minimum": 3, "default": 10},
                "limit": {"type": "integer", "minimum": 1},
                "seed": {"type": "integer", "default": 42},
                "source_tier": {
                    "type": "string",
                    "enum": ["whoop_csv_import", "goose_mg_live", "synthetic"],
                },
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "sailing_telemetry_summary",
        "description": "Sailing session duration, strain, HR zones (Z1-Z5), peak bursts, and comparison against strength training volume.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "days": {"type": "integer", "minimum": 1},
                "from_day": {"type": "string"},
                "to_day": {"type": "string"},
                "source_tier": {
                    "type": "string",
                    "enum": ["whoop_csv_import", "goose_mg_live", "synthetic"],
                },
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "calibration_report",
        "description": "Chronological holdout Recovery (T-REC-01) and Strain (T-STR-01) calibration metrics without future leakage.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "train_fraction": {"type": "number", "minimum": 0.2, "maximum": 0.9, "default": 0.7},
                "source_tier": {
                    "type": "string",
                    "enum": ["whoop_csv_import", "goose_mg_live", "synthetic"],
                },
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "raw_coverage_audit",
        "description": "Provenance breakdown across whoop_csv_import vs goose_mg_live tiers plus verified RawBundleExport SHA-256 hashes.",
        "inputSchema": {
            "type": "object",
            "properties": {},
            "additionalProperties": False,
        },
    },
]

TOOL_HANDLERS: Dict[str, Callable[[Path, Dict[str, Any]], Dict[str, Any]]] = {
    "bio_snapshot": tool_bio_snapshot,
    "drift_decomposition": tool_drift_decomposition,
    "nof1_leaderboard": tool_nof1_leaderboard,
    "sailing_telemetry_summary": tool_sailing_telemetry_summary,
    "calibration_report": tool_calibration_report,
    "raw_coverage_audit": tool_raw_coverage_audit,
}


class McpBridgeServer:
    """Read-only JSON-RPC 2.0 MCP server operating purely over stdio."""

    def __init__(self, db_path: Path):
        self.db_path = db_path
        # Verify database exists and is readable upfront (strictly read-only)
        conn = connect_warehouse(self.db_path, readonly=True)
        conn.close()

    def handle_message(self, msg: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        msg_id = msg.get("id")
        method = msg.get("method")
        params = msg.get("params") or {}

        # Notifications have no 'id' and expect no response
        if msg_id is None:
            return None

        if method == "initialize":
            client_proto = params.get("protocolVersion") or DEFAULT_PROTOCOL_VERSION
            return {
                "jsonrpc": "2.0",
                "id": msg_id,
                "result": {
                    "protocolVersion": client_proto,
                    "capabilities": {"tools": {}},
                    "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
                },
            }

        if method == "ping":
            return {"jsonrpc": "2.0", "id": msg_id, "result": {}}

        if method == "tools/list":
            return {"jsonrpc": "2.0", "id": msg_id, "result": {"tools": TOOL_SPECS}}

        if method == "tools/call":
            tool_name = params.get("name")
            tool_args = params.get("arguments") or {}
            if not isinstance(tool_name, str) or tool_name not in TOOL_HANDLERS:
                return {
                    "jsonrpc": "2.0",
                    "id": msg_id,
                    "error": {"code": -32602, "message": f"Unknown tool: {tool_name}"},
                }
            if not isinstance(tool_args, dict):
                return {
                    "jsonrpc": "2.0",
                    "id": msg_id,
                    "error": {"code": -32602, "message": "Tool arguments must be a JSON object"},
                }
            try:
                payload = TOOL_HANDLERS[tool_name](self.db_path, tool_args)
                return {
                    "jsonrpc": "2.0",
                    "id": msg_id,
                    "result": {
                        "content": [
                            {"type": "text", "text": json.dumps(payload, indent=2, sort_keys=True)}
                        ],
                        "structuredContent": payload,
                        "isError": False,
                    },
                }
            except Exception as exc:
                return {
                    "jsonrpc": "2.0",
                    "id": msg_id,
                    "result": {
                        "content": [{"type": "text", "text": f"Error executing {tool_name}: {exc}"}],
                        "isError": True,
                    },
                }

        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "error": {"code": -32601, "message": f"Method not found: {method}"},
        }

    def serve_stdio(self, in_stream: IO[str] = sys.stdin, out_stream: IO[str] = sys.stdout) -> None:
        for raw_line in in_stream:
            line = raw_line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except json.JSONDecodeError as exc:
                err = {
                    "jsonrpc": "2.0",
                    "id": None,
                    "error": {"code": -32700, "message": f"Parse error: {exc}"},
                }
                out_stream.write(json.dumps(err) + "\n")
                out_stream.flush()
                continue
            if not isinstance(msg, dict):
                continue
            resp = self.handle_message(msg)
            if resp is not None:
                out_stream.write(json.dumps(resp) + "\n")
                out_stream.flush()


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Goose Phase 5A local read-only JSON-RPC 2.0 MCP stdio server."
    )
    parser.add_argument("--db", required=True, type=Path, help="Path to local SQLite warehouse.")
    parser.add_argument(
        "--query",
        default=None,
        choices=tuple(TOOL_HANDLERS.keys()),
        help="Optional one-shot tool call instead of MCP stdio loop.",
    )
    parser.add_argument(
        "--args-json",
        default="{}",
        help="JSON arguments for --query mode (default: '{}').",
    )
    args = parser.parse_args(argv)

    if args.query is not None:
        tool_args = json.loads(args.args_json)
        res = TOOL_HANDLERS[args.query](args.db, tool_args)
        print(json.dumps(res, indent=2, sort_keys=True))
        return 0

    server = McpBridgeServer(args.db)
    server.serve_stdio(sys.stdin, sys.stdout)
    return 0


if __name__ == "__main__":
    sys.exit(main())
