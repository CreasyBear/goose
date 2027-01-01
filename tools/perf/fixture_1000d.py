#!/usr/bin/env python3
"""W6.2 P01 — Deterministic 1,000-day / 3,650-day synthetic SQLite fixture generator.

Reads the canonical GRDB schema oracle:
  noop-android/Packages/WhoopStore/Tests/WhoopStoreTests/Resources/schema_oracle.json
and materializes ONLY the exact columns, affinities, NOT NULL constraints, defaults,
PRIMARY KEY orders, and explicit indices declared there (ZERO fixture-only indexes,
ZERO WITHOUT ROWID, ZERO personal data, ZERO wall-clock or random calls).

All values come from fixed integer formulas seeded with manifest label 0x6201,
starting at 2016-01-01 UTC. Streaming executemany in <=1,000-row chunks keeps
Python tracemalloc peak well below 64 MiB even at D=3,650.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import json
import os
import sqlite3
import sys
import tracemalloc
from pathlib import Path
from typing import Any, Dict, Iterable, Iterator, List, Sequence, Tuple

GENERATOR_REVISION = "w62-p01-v1"
SEED_LABEL = "0x6201"
START_DATE = _dt.date(2016, 1, 1)
START_EPOCH = int(_dt.datetime(2016, 1, 1, 0, 0, 0, tzinfo=_dt.timezone.utc).timestamp())
CHUNK_SIZE = 1000

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_ORACLE_PATH = (
    REPO_ROOT
    / "noop-android"
    / "Packages"
    / "WhoopStore"
    / "Tests"
    / "WhoopStoreTests"
    / "Resources"
    / "schema_oracle.json"
)

# Tables materialized from schema_oracle.json for W6.2 query manifest coverage.
MANIFEST_TABLES: Tuple[str, ...] = (
    "device",
    "pairedDevice",
    "dayOwnership",
    "dailyMetric",
    "metricSeries",
    "sleepSession",
    "dismissedSleep",
    "workout",
    "dismissedWorkout",
    "hrSample",
    "hrSampleAlt",
    "ppgHrSample",
    "rrInterval",
    "gravitySample",
    "stepSample",
    "sleepStateSample",
    "v18AuxSample",
    "spo2Sample",
    "skinTempSample",
    "respSample",
    "event",
    "battery",
    "journal",
    "appleDaily",
    "scoreInputProvenance",
)

# 32 named metric keys per day/source (15 real keys + 17 synthetic named keys).
METRIC_KEYS: Tuple[str, ...] = (
    "recovery",
    "sleep_performance",
    "sleep_need",
    "sleep_consistency",
    "hrv",
    "rhr",
    "resp_rate",
    "spo2",
    "skin_temp",
    "strain",
    "steps",
    "fitness_age",
    "vitality",
    "vo2max_est",
    "spo2_candidate",
    "charge_z",
    "hrv_7d",
    "rhr_7d",
    "resp_7d",
    "skin_temp_7d",
    "sleep_debt",
    "sleep_efficiency",
    "rem_ratio",
    "deep_ratio",
    "light_ratio",
    "awakenings",
    "effort_load",
    "cardio_load",
    "strength_load",
    "stress_mean",
    "stress_peak",
    "body_clock_shift",
)

DENSITY_PROFILES: Dict[str, Dict[str, int]] = {
    # Exact Codex P01 specification densities per full raw owner day
    "full": {
        "hr_per_day": 288,       # 300*j seconds
        "ppg_per_day": 288,      # even j at 300*j (suppressed), odd j at 300*j + 60 (fills)
        "rr_per_day": 600,       # 01:00 + floor(j/4), seq = j%4, ord = j
        "gravity_per_day": 144,  # 600*j seconds
        "hr_alt_per_day": 2,
        "step_per_day": 24,
        "sleep_state_per_day": 24,
        "v18_aux_per_day": 12,
        "event_per_day": 12,
        "battery_per_day": 6,
    },
    # Compact density preserves exact multi-year D=1000/3650 daily/sleep/metric/workout cardinality
    # while scaling raw per-day telemetry for sub-second unit-test fixture generation.
    "compact": {
        "hr_per_day": 24,
        "ppg_per_day": 24,
        "rr_per_day": 48,
        "gravity_per_day": 12,
        "hr_alt_per_day": 2,
        "step_per_day": 6,
        "sleep_state_per_day": 6,
        "v18_aux_per_day": 4,
        "event_per_day": 6,
        "battery_per_day": 2,
    },
}

SPORTS: Tuple[str, ...] = ("Running", "Cycling", "Strength", "Rowing", "Swimming", "Walking")
EVENT_KINDS: Tuple[str, ...] = ("wrist_on", "wrist_off", "charging_on", "charging_off", "sensor_contact", "sync_mark")
JOURNAL_QUESTIONS: Tuple[str, ...] = ("caffeine", "alcohol", "late_meal", "magnesium", "screen_time")

# Bounded valid synthetic sleep stagesJSON payloads (main night & nap).
SYNTH_NIGHT_STAGES_JSON = (
    '[{"stage":"light","start":0,"end":5400},'
    '{"stage":"deep","start":5400,"end":10800},'
    '{"stage":"rem","start":10800,"end":16200},'
    '{"stage":"light","start":16200,"end":23400},'
    '{"stage":"rem","start":23400,"end":28800}]'
)
SYNTH_NAP_STAGES_JSON = (
    '[{"stage":"light","start":0,"end":1800},'
    '{"stage":"deep","start":1800,"end":2700}]'
)


def day_key(day_index: int) -> str:
    return (START_DATE + _dt.timedelta(days=day_index)).isoformat()


def day_epoch(day_index: int) -> int:
    return START_EPOCH + day_index * 86_400


def load_oracle(oracle_path: Path = DEFAULT_ORACLE_PATH) -> Dict[str, Any]:
    if not oracle_path.is_file():
        raise FileNotFoundError(f"Canonical schema oracle missing: {oracle_path}")
    return json.loads(oracle_path.read_text(encoding="utf-8"))


def _sql_ident(name: str) -> str:
    return '"' + name.replace('"', '""') + '"'


def build_ddl_from_oracle(
    oracle: Dict[str, Any],
    tables: Sequence[str] = MANIFEST_TABLES,
) -> Tuple[List[str], Dict[str, Any]]:
    """Build exact CREATE TABLE / CREATE INDEX DDL from schema_oracle.json.

    Never adds WITHOUT ROWID or any index not present in the canonical oracle.
    """
    oracle_tables = oracle.get("tables", {})
    ddl: List[str] = []
    schema_sig: Dict[str, Any] = {}

    for tname in sorted(tables):
        if tname not in oracle_tables:
            raise KeyError(f"Table {tname!r} absent from canonical schema_oracle.json")
        spec = oracle_tables[tname]
        cols = spec["columns"]
        pk = spec.get("primaryKey", [])
        indices = spec.get("indices", [])

        col_defs: List[str] = []
        col_sig: List[Dict[str, Any]] = []
        for col in cols:
            cname = col["name"]
            affinity = col["affinity"]
            not_null = bool(col.get("notNull", False))
            default = col.get("default")
            parts = [_sql_ident(cname), affinity]
            if not_null:
                parts.append("NOT NULL")
            if default is not None:
                parts.append(f"DEFAULT {default}")
            col_defs.append(" ".join(parts))
            col_sig.append(
                {
                    "name": cname,
                    "affinity": affinity,
                    "notNull": not_null,
                    "default": default,
                }
            )

        if pk:
            pk_cols = ", ".join(_sql_ident(c) for c in pk)
            col_defs.append(f"PRIMARY KEY ({pk_cols})")

        ddl.append(f"CREATE TABLE {_sql_ident(tname)} ({', '.join(col_defs)})")

        idx_sig: List[Dict[str, Any]] = []
        for idx in sorted(indices, key=lambda x: x["name"]):
            iname = idx["name"]
            icols = ", ".join(_sql_ident(c) for c in idx["columns"])
            uniq = "UNIQUE " if idx.get("unique") else ""
            where_clause = f" WHERE {idx['where']}" if idx.get("where") else ""
            ddl.append(
                f"CREATE {uniq}INDEX {_sql_ident(iname)} ON {_sql_ident(tname)} ({icols}){where_clause}"
            )
            idx_sig.append(
                {
                    "name": iname,
                    "unique": bool(idx.get("unique", False)),
                    "columns": list(idx["columns"]),
                    "where": idx.get("where"),
                }
            )

        schema_sig[tname] = {
            "columns": col_sig,
            "primaryKey": list(pk),
            "indices": idx_sig,
        }

    return ddl, schema_sig


def _batched(it: Iterable[Tuple[Any, ...]], chunk: int = CHUNK_SIZE) -> Iterator[List[Tuple[Any, ...]]]:
    buf: List[Tuple[Any, ...]] = []
    for item in it:
        buf.append(item)
        if len(buf) >= chunk:
            yield buf
            buf = []
    if buf:
        yield buf


def _insert_stream(
    conn: sqlite3.Connection,
    sql: str,
    rows: Iterable[Tuple[Any, ...]],
) -> int:
    total = 0
    for batch in _batched(rows, CHUNK_SIZE):
        with conn:
            conn.executemany(sql, batch)
        total += len(batch)
    return total


def _gen_daily_rows(
    days: int,
    profile: str,
) -> Iterator[Tuple[Any, ...]]:
    """Yield (deviceId, day, totalSleepMin, efficiency, deepMin, remMin, lightMin,
    disturbances, restingHr, avgHrv, recovery, strain, exerciseCount, spo2Pct,
    skinTempDevC, respRateBpm, steps, activeKcalEst, spo2Red, spo2Ir, avgSdnn,
    energyCoverageSeconds, skinTempC, sleepHrOnly) matching schema_oracle order."""
    # Primary imported & computed sources
    for d in range(days):
        dk = day_key(d)
        # Missing fields every 7th / 11th day create true fallback cases rather than zero-fill.
        imp_recovery = None if (d % 7 == 0) else float(40 + (d % 51))
        imp_hrv = None if (d % 11 == 0) else float(45 + ((d * 13) % 55))
        imp_rhr = None if (d % 11 == 0) else (48 + (d % 18))
        imp_steps = None if (d % 5 == 0) else (5000 + ((d * 173) % 9000))
        sleep_min = float(380 + (d % 110))
        deep_min = round(sleep_min * 0.20, 1)
        rem_min = round(sleep_min * 0.22, 1)
        light_min = round(sleep_min - deep_min - rem_min, 1)
        yield (
            "my-whoop", dk, sleep_min, 84.0 + (d % 13), deep_min, rem_min, light_min,
            1 + (d % 4), imp_rhr, imp_hrv, imp_recovery, round(6.0 + (d % 14) * 0.9, 2),
            1 + (d % 3), round(96.0 + (d % 4) * 0.7, 1), round(((d % 9) - 4) * 0.15, 2),
            round(13.0 + (d % 5) * 0.5, 1), imp_steps, float(1800 + (d % 700)),
            None, None, round(50.0 + (d % 40), 1), 82_000, round(36.2 + (d % 6) * 0.1, 2), 0,
        )
        # Computed sibling always populates fallback gaps with slightly distinct values
        comp_recovery = float(42 + (d % 49))
        comp_hrv = float(47 + ((d * 13) % 53))
        comp_rhr = 49 + (d % 17)
        yield (
            "my-whoop-noop", dk, sleep_min - 4.0, 83.0 + (d % 13), deep_min, rem_min, light_min - 4.0,
            1 + (d % 4), comp_rhr, comp_hrv, comp_recovery, round(5.8 + (d % 14) * 0.9, 2),
            1 + (d % 3), round(95.8 + (d % 4) * 0.7, 1), round(((d % 9) - 4) * 0.14, 2),
            round(13.2 + (d % 5) * 0.5, 1), 5200 + ((d * 173) % 8500), float(1750 + (d % 700)),
            None, None, round(49.0 + (d % 40), 1), 80_000, round(36.1 + (d % 6) * 0.1, 2), 0,
        )
        # Activity-file supplies steps only on every 5th day
        if d % 5 == 0:
            yield (
                "activity-file", dk, None, None, None, None, None,
                None, None, None, None, None,
                None, None, None, None, 7500 + ((d * 97) % 6000), None,
                None, None, None, None, None, None,
            )

    if profile == "multi_owner" and days > 0:
        # Active lane covers recent min(days, 180) days with distinct values for precedence checks
        active_start = max(0, days - min(days, 180))
        for d in range(active_start, days):
            dk = day_key(d)
            yield (
                "synthetic-active", dk, 410.0 + (d % 60), 89.0, 85.0, 95.0, 230.0,
                1, 50 + (d % 10), 68.5 + (d % 15), 77.0 + (d % 20), 11.5,
                1, 98.0, 0.1, 14.0, 9100 + (d % 1000), 2100.0,
                None, None, 65.0, 84_000, 36.5, 0,
            )
            yield (
                "synthetic-active-noop", dk, 408.0 + (d % 60), 88.0, 84.0, 94.0, 230.0,
                1, 51 + (d % 10), 67.5 + (d % 15), 75.0 + (d % 20), 11.2,
                1, 97.8, 0.1, 14.1, 9000 + (d % 1000), 2050.0,
                None, None, 64.0, 83_000, 36.4, 0,
            )
        # Archived lane covers first min(days, 90) days
        for d in range(0, min(days, 90)):
            dk = day_key(d)
            yield (
                "synthetic-archived", dk, 390.0, 82.0, 75.0, 85.0, 230.0,
                2, 54, 52.0, 61.0, 9.5, 1, 97.0, 0.0, 14.5, 6200, 1900.0,
                None, None, 55.0, 78_000, 36.3, 0,
            )
        # Orphan historical source not in pairedDevice
        for d in range(0, min(days, 30)):
            dk = day_key(d)
            yield (
                "synthetic-orphan", dk, 370.0, 80.0, 70.0, 80.0, 220.0,
                2, 56, 48.0, 55.0, 8.0, 1, 96.5, -0.1, 14.8, 4800, 1700.0,
                None, None, 50.0, 72_000, 36.2, 0,
            )


def _gen_metric_series(days: int, profile: str) -> Iterator[Tuple[Any, ...]]:
    sources = ["my-whoop", "my-whoop-noop"]
    for src_idx, src in enumerate(sources):
        for d in range(days):
            dk = day_key(d)
            for k_idx, key in enumerate(METRIC_KEYS):
                val = ((d * 37 + k_idx * 11 + src_idx * 3) % 1000) / 10.0
                yield (src, dk, key, val)
    if profile == "multi_owner" and days > 0:
        active_start = max(0, days - min(days, 180))
        for d in range(active_start, days):
            dk = day_key(d)
            for k_idx, key in enumerate(METRIC_KEYS[:8]):
                val = ((d * 41 + k_idx * 13 + 7) % 1000) / 10.0
                yield ("synthetic-active-noop", dk, key, val)


def _gen_sleep_sessions(days: int, profile: str) -> Iterator[Tuple[Any, ...]]:
    """Generate >= 2 blocks/day/source (night crossing midnight + noon nap),
    plus edited nights, split nights, and near-duplicate alias blocks.
    At D=3,650 a base owner has >= 7,300 blocks (> 4,000 limit)."""
    for d in range(days):
        base = day_epoch(d)
        # 1. Night crossing prior midnight: 23:00 (d-1) -> 07:00 (d)
        night_start = base - 3_600
        night_end = base + 7 * 3_600
        # 2. Noon nap: 13:00 -> 13:45
        nap_start = base + 13 * 3_600
        nap_end = nap_start + 2_700

        # Imported night + nap
        yield (
            "my-whoop", night_start, night_end, 86.0 + (d % 11), 52 + (d % 10),
            62.0 + (d % 20), SYNTH_NIGHT_STAGES_JSON, 0, None, None, None, 0,
        )
        yield (
            "my-whoop", nap_start, nap_end, 92.0, 56, 55.0,
            SYNTH_NAP_STAGES_JSON, 0, None, None, None, 0,
        )

        # Computed night + nap (with periodic userEdited=1 and adjusted starts)
        edited = 1 if (d % 50 == 10) else 0
        adj_start = (night_start + 600) if edited else None
        yield (
            "my-whoop-noop", night_start + 120, night_end - 60, 85.0 + (d % 11), 53 + (d % 10),
            60.0 + (d % 20), SYNTH_NIGHT_STAGES_JSON, edited, adj_start, None, None, 0,
        )
        yield (
            "my-whoop-noop", nap_start + 60, nap_end + 60, 90.0, 57, 54.0,
            SYNTH_NAP_STAGES_JSON, 0, None, None, None, 0,
        )

        # Split-night extra segment on every 30th day
        if d % 30 == 5:
            split_start = base + 7 * 3_600 + 1_200
            split_end = split_start + 3_600
            yield (
                "my-whoop-noop", split_start, split_end, 81.0, 54, 58.0,
                SYNTH_NAP_STAGES_JSON, 0, None, None, None, 0,
            )

    if profile == "multi_owner" and days > 0:
        active_start = max(0, days - min(days, 180))
        for d in range(active_start, days):
            base = day_epoch(d)
            # Near-duplicate alias block (shifted by +180s) for cross-source dedup
            yield (
                "synthetic-active", base - 3_600 + 180, base + 7 * 3_600 + 120, 88.0, 51,
                66.0, SYNTH_NIGHT_STAGES_JSON, 0, None, None, None, 0,
            )
            yield (
                "synthetic-active-noop", base - 3_600 + 240, base + 7 * 3_600 + 60, 87.5, 51,
                65.0, SYNTH_NIGHT_STAGES_JSON, 1 if (d % 45 == 0) else 0, None, None, None, 0,
            )


def _gen_workouts(days: int, profile: str) -> Iterator[Tuple[Any, ...]]:
    """At least 1 workout/day + same-start different-sport pairs every 25th day,
    guaranteeing >= 501 at D=1000 and >= 4,001 at D=3650 (with extra multi-day rows)."""
    for d in range(days):
        base = day_epoch(d)
        start = base + 17 * 3_600 + (d % 5) * 300
        dur = 2_400 + (d % 6) * 600
        sport = SPORTS[d % len(SPORTS)]
        yield (
            "my-whoop", start, start + dur, sport, "my-whoop", float(dur),
            float(320 + (d % 250)), 135 + (d % 25), 165 + (d % 20), round(8.5 + (d % 9), 1),
            float(5000 + (d % 4000)), None, None, 4200 + (d % 3000), None,
        )
        # Same-start different-sport pair every 25th day (tests composite keyset (startTs, sport))
        if d % 25 == 0:
            alt_sport = SPORTS[(d + 1) % len(SPORTS)]
            yield (
                "my-whoop", start, start + 1_800, alt_sport, "my-whoop", 1800.0,
                210.0, 128, 152, 6.2, None, None, None, 1200, None,
            )
        # Extra morning workout every 6th day so D=3650 exceeds 4,001 rows for my-whoop alone
        if d % 6 == 0:
            m_start = base + 8 * 3_600
            yield (
                "my-whoop", m_start, m_start + 1_800, "Walking", "my-whoop", 1800.0,
                140.0, 102, 118, 4.1, 2400.0, None, None, 2800, None,
            )

    if profile == "multi_owner" and days > 0:
        for d in range(max(0, days - min(days, 120)), days):
            base = day_epoch(d)
            start = base + 17 * 3_600 + (d % 5) * 300 + 30
            yield (
                "synthetic-active", start, start + 2_400, SPORTS[d % len(SPORTS)],
                "synthetic-active", 2400.0, 330.0, 138, 168, 9.0, 5100.0,
                None, None, 4300, None,
            )


def _gen_hr(days: int, per_day: int, profile: str, dense_tail_days: int = 0) -> Iterator[Tuple[Any, ...]]:
    for d in range(days):
        base = day_epoch(d)
        samples = 86_400 if d >= days - dense_tail_days else per_day
        step = 86_400 // samples
        for j in range(samples):
            if samples == 86_400 and ((d == 0 and j == 1) or (d == days - 1 and j == 86_399)):
                continue  # Explicit boundary rows below replace these samples.
            ts = base + j * step
            bpm = 55 + ((17 * d + 7 * j) % 90)
            yield ("my-whoop", ts, bpm, 0, "strap-clock-corrected", None)
    # Explicit boundary / edge rows (from/to inclusion, zero/invalid HR)
    if days > 0:
        yield ("my-whoop", day_epoch(0) + 1, 0, 0, "imported", None)
        yield ("my-whoop", day_epoch(days - 1) + 86_399, 72, 0, "phone-receipt", (day_epoch(days - 1) + 86_399) * 1000)
    if profile == "multi_owner" and days > 0:
        for d in range(max(0, days - min(days, 30)), days):
            base = day_epoch(d)
            for j in range(min(per_day, 24)):
                ts = base + j * 3_600
                yield ("synthetic-active", ts, 58 + ((13 * d + j) % 75), 0, "phone-receipt", ts * 1000)
        yield ("synthetic-orphan", day_epoch(0) + 1800, 66, 0, "unknown-legacy", None)


def _gen_ppg_hr(days: int, per_day: int) -> Iterator[Tuple[Any, ...]]:
    step = max(1, 86_400 // per_day)
    for d in range(days):
        base = day_epoch(d)
        for j in range(per_day):
            # Even j coincides with hrSample (must be suppressed); odd j at +60s (must fill)
            ts = base + j * step + (0 if j % 2 == 0 else 60)
            bpm = float(56 + ((19 * d + 5 * j) % 85))
            yield ("my-whoop", ts, bpm, 0.85, 0)


def _gen_hr_alt(days: int, per_day: int) -> Iterator[Tuple[Any, ...]]:
    for d in range(days):
        base = day_epoch(d)
        for j in range(per_day):
            ts = base + j * 300
            yield ("my-whoop", ts, "strap-clock-raw", 60 + ((d + j) % 40), None)


def _gen_rr(days: int, per_day: int) -> Iterator[Tuple[Any, ...]]:
    """600 R-R rows/day (in full mode) at 01:00 + floor(j/4), seq=j%4, distinct rrMs, ord=j.
    Includes NULL and valid channels/transport, same-second multiple beats, future-suspect exclusion."""
    channels = (None, 1, 2, 3, 4, 5, 7, 8)
    for d in range(days):
        base = day_epoch(d) + 3_600  # 01:00 UTC
        for j in range(per_day):
            ts = base + (j // 4)
            seq = j % 4
            rr_ms = 650 + ((d * 13 + j * 7) % 450) + seq
            ch = channels[(d + j) % len(channels)]
            suspect = 1 if (j == per_day - 1 and d % 10 == 0) else 0
            transport = 1 if (j % 3 == 0) else 0
            yield ("my-whoop", ts, rr_ms, seq, 0, j, ch, suspect, transport, "strap-clock-corrected", None)


def _gen_gravity(days: int, per_day: int) -> Iterator[Tuple[Any, ...]]:
    step = max(1, 86_400 // per_day)
    for d in range(days):
        base = day_epoch(d)
        for j in range(per_day):
            ts = base + j * step
            x = round(((d + j) % 20 - 10) * 0.05, 3)
            y = round(((d * 3 + j) % 20 - 10) * 0.05, 3)
            z = round(0.95 + ((d + j) % 5) * 0.01, 3)
            yield ("my-whoop", ts, x, y, z, 0, 0.02)


def _gen_steps(days: int, per_day: int) -> Iterator[Tuple[Any, ...]]:
    step = max(1, 86_400 // per_day)
    for d in range(days):
        base = day_epoch(d)
        for j in range(per_day):
            yield ("my-whoop", base + j * step, 120 + ((d + j * 17) % 400), j % 4, 0)


def _gen_sleep_state(days: int, per_day: int) -> Iterator[Tuple[Any, ...]]:
    step = max(1, 86_400 // per_day)
    for d in range(days):
        base = day_epoch(d)
        for j in range(per_day):
            yield ("my-whoop", base + j * step, (j % 4), 0x10 + (j % 4))


def _gen_v18_aux(days: int, per_day: int) -> Iterator[Tuple[Any, ...]]:
    step = max(1, 86_400 // per_day)
    for d in range(days):
        base = day_epoch(d)
        for j in range(per_day):
            yield ("my-whoop", base + j * step, b"\x01\x02\x03\x04")


def _gen_events(days: int, per_day: int) -> Iterator[Tuple[Any, ...]]:
    step = max(1, 86_400 // per_day)
    for d in range(days):
        base = day_epoch(d)
        for j in range(per_day):
            kind = EVENT_KINDS[(d + j) % len(EVENT_KINDS)]
            yield ("my-whoop", base + j * step, kind, '{"v":1}', 0)


def _gen_battery(days: int, per_day: int) -> Iterator[Tuple[Any, ...]]:
    step = max(1, 86_400 // per_day)
    for d in range(days):
        base = day_epoch(d)
        for j in range(per_day):
            pct = 20 + ((d * 7 + j * 11) % 80)
            yield ("my-whoop", base + j * step, float(pct), 3900.0, 0, 0, "battery_level_event", float(pct))


def _gen_journal(days: int) -> Iterator[Tuple[Any, ...]]:
    for d in range(days):
        dk = day_key(d)
        for q_idx, q in enumerate(JOURNAL_QUESTIONS):
            if (d + q_idx) % 2 == 0:
                yield ("my-whoop", dk, q, 1 if (d % 3 == 0) else 0, None, float(1 + (d % 4)))


def _gen_apple_daily(days: int) -> Iterator[Tuple[Any, ...]]:
    for d in range(days):
        dk = day_key(d)
        yield (
            "apple-health", dk, 6500 + (d % 4000), 420.0, 1650.0, 42.0,
            62.0, 145.0, 92.0, 74.0,
        )


def _gen_provenance(days: int) -> Iterator[Tuple[Any, ...]]:
    for d in range(days):
        dk = day_key(d)
        yield ("my-whoop-noop", dk, "recovery", "my-whoop")
        yield ("my-whoop-noop", dk, "hrv", "my-whoop")


def _compute_manifest(
    conn: sqlite3.Connection,
    *,
    days: int,
    profile: str,
    density: str,
    analyze_mode: str,
    schema_sig: Dict[str, Any],
    oracle_sha256: str,
    peak_py_bytes: int,
) -> Dict[str, Any]:
    counts: Dict[str, int] = {}
    per_source_daily: Dict[str, int] = {}
    per_source_sleep: Dict[str, int] = {}
    per_source_workout: Dict[str, int] = {}

    for t in sorted(MANIFEST_TABLES):
        counts[t] = conn.execute(f"SELECT COUNT(*) FROM {_sql_ident(t)}").fetchone()[0]

    for dev, n in conn.execute("SELECT deviceId, COUNT(*) FROM dailyMetric GROUP BY deviceId ORDER BY deviceId"):
        per_source_daily[str(dev)] = int(n)
    for dev, n in conn.execute("SELECT deviceId, COUNT(*) FROM sleepSession GROUP BY deviceId ORDER BY deviceId"):
        per_source_sleep[str(dev)] = int(n)
    for dev, n in conn.execute("SELECT deviceId, COUNT(*) FROM workout GROUP BY deviceId ORDER BY deviceId"):
        per_source_workout[str(dev)] = int(n)

    bounds = {
        "dailyMetric": list(conn.execute("SELECT MIN(day), MAX(day) FROM dailyMetric").fetchone()),
        "sleepSession": list(conn.execute("SELECT MIN(startTs), MAX(startTs) FROM sleepSession").fetchone()),
        "workout": list(conn.execute("SELECT MIN(startTs), MAX(startTs) FROM workout").fetchone()),
        "hrSample": list(conn.execute("SELECT MIN(ts), MAX(ts) FROM hrSample").fetchone()),
        "rrInterval": list(conn.execute("SELECT MIN(ts), MAX(ts) FROM rrInterval").fetchone()),
    }

    witnesses = {
        "first_daily_my_whoop": list(
            conn.execute(
                "SELECT deviceId, day, totalSleepMin, restingHr, avgHrv, recovery, strain, steps "
                "FROM dailyMetric WHERE deviceId = 'my-whoop' ORDER BY day ASC LIMIT 1"
            ).fetchone()
            or ()
        ),
        "last_daily_my_whoop": list(
            conn.execute(
                "SELECT deviceId, day, totalSleepMin, restingHr, avgHrv, recovery, strain, steps "
                "FROM dailyMetric WHERE deviceId = 'my-whoop' ORDER BY day DESC LIMIT 1"
            ).fetchone()
            or ()
        ),
        "first_sleep_my_whoop": list(
            conn.execute(
                "SELECT deviceId, startTs, endTs, userEdited, startTsAdjusted "
                "FROM sleepSession WHERE deviceId = 'my-whoop' ORDER BY startTs ASC LIMIT 1"
            ).fetchone()
            or ()
        ),
        "last_sleep_my_whoop": list(
            conn.execute(
                "SELECT deviceId, startTs, endTs, userEdited, startTsAdjusted "
                "FROM sleepSession WHERE deviceId = 'my-whoop' ORDER BY startTs DESC LIMIT 1"
            ).fetchone()
            or ()
        ),
        "edited_sleep_count": conn.execute("SELECT COUNT(*) FROM sleepSession WHERE userEdited = 1").fetchone()[0],
    }

    edge_rows = {
        "hr_zero_bpm_count": conn.execute("SELECT COUNT(*) FROM hrSample WHERE bpm = 0").fetchone()[0],
        "rr_future_suspect_count": conn.execute("SELECT COUNT(*) FROM rrInterval WHERE tsSuspect = 1").fetchone()[0],
        "rr_oura_scorable_count": conn.execute(
            "SELECT COUNT(*) FROM rrInterval WHERE srcChannel IN (1, 3, 4)"
        ).fetchone()[0],
        "workout_same_start_pairs": conn.execute(
            "SELECT COUNT(*) FROM (SELECT deviceId, startTs FROM workout GROUP BY deviceId, startTs HAVING COUNT(*) > 1)"
        ).fetchone()[0],
        "orphan_source_daily_count": conn.execute(
            "SELECT COUNT(*) FROM dailyMetric WHERE deviceId = 'synthetic-orphan'"
        ).fetchone()[0],
    }

    # Semantic content digest over counts, bounds, witnesses, edge rows, and deterministic sample slices
    hasher = hashlib.sha256()
    canonical_payload = {
        "generator_revision": GENERATOR_REVISION,
        "seed": SEED_LABEL,
        "days": days,
        "profile": profile,
        "density": density,
        "start_day": START_DATE.isoformat(),
        "synthetic_now_epoch": day_epoch(days),
        "schema_signature": schema_sig,
        "counts": counts,
        "per_source_daily": per_source_daily,
        "per_source_sleep": per_source_sleep,
        "per_source_workout": per_source_workout,
        "bounds": bounds,
        "witnesses": witnesses,
        "edge_rows": edge_rows,
    }
    hasher.update(json.dumps(canonical_payload, sort_keys=True, separators=(",", ":")).encode("utf-8"))
    # Include deterministic strided row digests from key tables
    for q in (
        "SELECT deviceId, day, recovery, avgHrv, steps FROM dailyMetric WHERE rowid % 97 = 1 ORDER BY deviceId, day",
        "SELECT deviceId, startTs, endTs, userEdited FROM sleepSession WHERE rowid % 97 = 1 ORDER BY deviceId, startTs",
        "SELECT deviceId, startTs, sport, strain FROM workout WHERE rowid % 97 = 1 ORDER BY deviceId, startTs, sport",
        "SELECT deviceId, day, key, value FROM metricSeries WHERE rowid % 997 = 1 ORDER BY deviceId, day, key",
    ):
        for row in conn.execute(q):
            hasher.update(json.dumps(list(row), separators=(",", ":")).encode("utf-8"))

    pragmas = {
        "page_size": conn.execute("PRAGMA page_size").fetchone()[0],
        "cache_size": conn.execute("PRAGMA cache_size").fetchone()[0],
        "journal_mode": conn.execute("PRAGMA journal_mode").fetchone()[0],
        "automatic_index": conn.execute("PRAGMA automatic_index").fetchone()[0],
        "analysis_mode": analyze_mode,
        "sqlite_version": sqlite3.sqlite_version,
        "compile_options": [r[0] for r in conn.execute("PRAGMA compile_options").fetchall()],
    }

    return {
        **canonical_payload,
        "oracle_sha256": oracle_sha256,
        "semantic_sha256": hasher.hexdigest(),
        "pragmas": pragmas,
        "generator_peak_py_bytes": peak_py_bytes,
    }


def generate_fixture(
    db_path: Path,
    *,
    days: int = 1000,
    profile: str = "multi_owner",
    density: str = "full",
    analyze: bool = False,
    oracle_path: Path = DEFAULT_ORACLE_PATH,
    manifest_path: Path | None = None,
) -> Dict[str, Any]:
    if days < 0:
        raise ValueError("days must be >= 0")
    if profile not in ("single_owner", "multi_owner"):
        raise ValueError(f"Unsupported profile: {profile}")
    if density != "1hz" and density not in DENSITY_PROFILES:
        raise ValueError(f"Unsupported density: {density}")

    db_path = Path(db_path)
    db_path.parent.mkdir(parents=True, exist_ok=True)
    for suffix in ("", "-wal", "-shm"):
        p = Path(str(db_path) + suffix)
        if p.exists():
            p.unlink()

    oracle_bytes = oracle_path.read_bytes()
    oracle_sha256 = hashlib.sha256(oracle_bytes).hexdigest()
    oracle = json.loads(oracle_bytes.decode("utf-8"))
    ddl, schema_sig = build_ddl_from_oracle(oracle, MANIFEST_TABLES)

    already_tracing = tracemalloc.is_tracing()
    if not already_tracing:
        tracemalloc.start()
    tracemalloc.reset_peak()

    conn = sqlite3.connect(str(db_path))
    try:
        conn.execute("PRAGMA page_size = 4096")
        conn.execute("PRAGMA journal_mode = WAL")
        conn.execute("PRAGMA synchronous = NORMAL")
        conn.execute("PRAGMA cache_size = -16000")
        conn.execute("PRAGMA temp_store = MEMORY")

        with conn:
            for stmt in ddl:
                conn.execute(stmt)

        # Device & pairedDevice metadata (fixed public synthetic literals only)
        devices = [
            ("my-whoop", "00:00:00:00:00:01", "Synthetic WHOOP", START_EPOCH, day_epoch(days)),
            ("my-whoop-noop", None, "Synthetic WHOOP Computed", START_EPOCH, day_epoch(days)),
            ("activity-file", None, "Activity File", START_EPOCH, day_epoch(days)),
            ("apple-health", None, "Apple Health", START_EPOCH, day_epoch(days)),
        ]
        paired = [
            ("my-whoop", "WHOOP", "WHOOP 4.0", "Synthetic Primary", "ble", "hr,rr,sleep",
             "active" if profile == "single_owner" else "archived", START_EPOCH, day_epoch(days), "SYNTH-0001"),
        ]
        if profile == "multi_owner":
            devices.extend([
                ("synthetic-active", "00:00:00:00:00:02", "Synthetic Active Strap", day_epoch(max(0, days - 180)), day_epoch(days)),
                ("synthetic-archived", "00:00:00:00:00:03", "Synthetic Archived Strap", START_EPOCH, day_epoch(min(days, 90))),
            ])
            paired.extend([
                ("synthetic-active", "WHOOP", "WHOOP 5.0", "Synthetic Active", "ble", "hr,rr,sleep",
                 "active", day_epoch(max(0, days - 180)), day_epoch(days), "SYNTH-0002"),
                ("synthetic-archived", "WHOOP", "WHOOP 4.0", "Synthetic Archived", "ble", "hr,rr,sleep",
                 "archived", START_EPOCH, day_epoch(min(days, 90)), "SYNTH-0003"),
            ])
            # Deliberately omit synthetic-orphan from pairedDevice (P01 orphan historical source)

        with conn:
            conn.executemany(
                "INSERT INTO device(id, mac, name, firstSeen, lastSeen) VALUES (?, ?, ?, ?, ?)",
                devices,
            )
            conn.executemany(
                "INSERT INTO pairedDevice(id, brand, model, nickname, sourceKind, capabilities, "
                "status, addedAt, lastSeenAt, peripheralId) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                paired,
            )
            if days > 0:
                conn.executemany(
                    "INSERT INTO dayOwnership(day, deviceId, locked) VALUES (?, ?, ?)",
                    [(day_key(d), "my-whoop", 1) for d in range(days)],
                )

        dens = DENSITY_PROFILES["full" if density == "1hz" else density]
        _insert_stream(
            conn,
            "INSERT INTO dailyMetric(deviceId, day, totalSleepMin, efficiency, deepMin, remMin, "
            "lightMin, disturbances, restingHr, avgHrv, recovery, strain, exerciseCount, spo2Pct, "
            "skinTempDevC, respRateBpm, steps, activeKcalEst, spo2Red, spo2Ir, avgSdnn, "
            "energyCoverageSeconds, skinTempC, sleepHrOnly) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            _gen_daily_rows(days, profile),
        )
        _insert_stream(
            conn,
            "INSERT INTO metricSeries(deviceId, day, key, value) VALUES (?, ?, ?, ?)",
            _gen_metric_series(days, profile),
        )
        _insert_stream(
            conn,
            "INSERT INTO sleepSession(deviceId, startTs, endTs, efficiency, restingHr, avgHrv, "
            "stagesJSON, userEdited, startTsAdjusted, motionJSON, sleepStateJSON, stagingSparse) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            _gen_sleep_sessions(days, profile),
        )
        _insert_stream(
            conn,
            "INSERT INTO workout(deviceId, startTs, endTs, sport, source, durationS, energyKcal, "
            "avgHr, maxHr, strain, distanceM, zonesJSON, notes, steps, routePolyline) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            _gen_workouts(days, profile),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO hrSample(deviceId, ts, bpm, synced, ts_source, recv_ms) VALUES (?,?,?,?,?,?)",
            _gen_hr(days, dens["hr_per_day"], profile, dense_tail_days=90 if density == "1hz" else 0),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO ppgHrSample(deviceId, ts, bpm, conf, synced) VALUES (?,?,?,?,?)",
            _gen_ppg_hr(days, dens["ppg_per_day"]),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO hrSampleAlt(deviceId, ts, ts_source, bpm, recv_ms) VALUES (?,?,?,?,?)",
            _gen_hr_alt(days, dens["hr_alt_per_day"]),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO rrInterval(deviceId, ts, rrMs, seq, synced, ord, srcChannel, "
            "tsSuspect, transport, ts_source, recv_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            _gen_rr(days, dens["rr_per_day"]),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO gravitySample(deviceId, ts, x, y, z, synced, dynAccel) VALUES (?,?,?,?,?,?,?)",
            _gen_gravity(days, dens["gravity_per_day"]),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO stepSample(deviceId, ts, counter, activityClass, synced) VALUES (?,?,?,?,?)",
            _gen_steps(days, dens["step_per_day"]),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO sleepStateSample(deviceId, ts, state, rawByte) VALUES (?,?,?,?)",
            _gen_sleep_state(days, dens["sleep_state_per_day"]),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO v18AuxSample(deviceId, ts, fields) VALUES (?,?,?)",
            _gen_v18_aux(days, dens["v18_aux_per_day"]),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO event(deviceId, ts, kind, payloadJSON, synced) VALUES (?,?,?,?,?)",
            _gen_events(days, dens["event_per_day"]),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO battery(deviceId, ts, soc, mv, synced, charging, source, normalizedPct) "
            "VALUES (?,?,?,?,?,?,?,?)",
            _gen_battery(days, dens["battery_per_day"]),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO journal(deviceId, day, question, answeredYes, notes, numericValue) "
            "VALUES (?,?,?,?,?,?)",
            _gen_journal(days),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO appleDaily(deviceId, day, steps, activeKcal, basalKcal, vo2max, "
            "avgHr, maxHr, walkingHr, weightKg) VALUES (?,?,?,?,?,?,?,?,?,?)",
            _gen_apple_daily(days),
        )
        _insert_stream(
            conn,
            "INSERT OR IGNORE INTO scoreInputProvenance(deviceId, day, key, sourceId) VALUES (?,?,?,?)",
            _gen_provenance(days),
        )

        if analyze:
            conn.execute("ANALYZE")
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")

        _, peak_py_bytes = tracemalloc.get_traced_memory()
    finally:
        conn.close()
        if not already_tracing:
            tracemalloc.stop()

    # Validate on a fresh independent read connection (P01 contract)
    ro = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        manifest = _compute_manifest(
            ro,
            days=days,
            profile=profile,
            density=density,
            analyze_mode="analyze" if analyze else "none",
            schema_sig=schema_sig,
            oracle_sha256=oracle_sha256,
            peak_py_bytes=peak_py_bytes,
        )
    finally:
        ro.close()

    if manifest_path is not None:
        manifest_path = Path(manifest_path)
        manifest_path.parent.mkdir(parents=True, exist_ok=True)
        manifest_path.write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    return manifest


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Generate deterministic W6.2 synthetic SQLite fixture.")
    parser.add_argument("--out", required=True, help="Output SQLite path (placed in temp dir; never commit)")
    parser.add_argument("--manifest", help="Optional path for fixture_manifest.json")
    parser.add_argument("--days", type=int, default=1000, help="History span D (e.g. 1000 or 3650)")
    parser.add_argument("--profile", choices=("single_owner", "multi_owner"), default="multi_owner")
    parser.add_argument("--density", choices=("full", "compact", "1hz"), default="full",
                        help="1hz fills the most recent 90 days at one HR sample per second")
    parser.add_argument("--analyze", action="store_true", help="Run deterministic ANALYZE before checkpoint")
    args = parser.parse_args(argv)

    manifest = generate_fixture(
        Path(args.out),
        days=args.days,
        profile=args.profile,
        density=args.density,
        analyze=args.analyze,
        manifest_path=Path(args.manifest) if args.manifest else None,
    )
    print(json.dumps({
        "ok": True,
        "days": manifest["days"],
        "profile": manifest["profile"],
        "density": manifest["density"],
        "semantic_sha256": manifest["semantic_sha256"],
        "peak_py_mib": round(manifest["generator_peak_py_bytes"] / (1024 * 1024), 3),
        "counts": manifest["counts"],
    }, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
