#!/usr/bin/env python3
"""Private, offline local SQLite bio-profile warehouse for Goose (Phase 5A).

Zero external dependencies (Python 3 standard library only).
Zero network access.

Ingests:
  1. Standard WHOOP CSV export directories or ZIP archives
     (physiological_cycles.csv, sleeps.csv, workouts.csv, journal_entries.csv)
     with BOM-safe, case-insensitive header matching and wake-day alignment.
  2. Goose Phase 1A deterministic RawBundleExport bundles
     (manifest.json, frames.jsonl.gz, decoded.csv, schema.json)
     with strict SHA-256 and schema verification.

Every table records explicit provenance (`source_tier`, `ingested_at`, `source_hash`)
and uses deterministic primary keys for idempotent upserts.
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
import gzip
import hashlib
import io
import json
import math
import re
import sqlite3
import statistics
import struct
import sys
import zipfile
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

VALID_SOURCE_TIERS = ("whoop_csv_import", "goose_mg_live", "synthetic")
RAW_BUNDLE_FORMAT_ID = "goose-raw-bundle-v1"
RAW_BUNDLE_REQUIRED_FILES = (
    "decoded.csv",
    "frames.jsonl.gz",
    "manifest.json",
    "schema.json",
)
RAW_BUNDLE_HASHED_FILES = ("decoded.csv", "frames.jsonl.gz", "schema.json")

WHOOP_CANONICAL_FILES = (
    "physiological_cycles.csv",
    "sleeps.csv",
    "workouts.csv",
    "journal_entries.csv",
)

LOCALIZED_WHOOP_ALIASES: Dict[str, str] = {
    "physiologische_zyklen.csv": "physiological_cycles.csv",
    "schlaf.csv": "sleeps.csv",
    "trainings.csv": "workouts.csv",
    "logbuch_eintraege.csv": "journal_entries.csv",
    "sueño.csv": "sleeps.csv",
    "sueno.csv": "sleeps.csv",
    "entrenamientos.csv": "workouts.csv",
    "sommeil.csv": "sleeps.csv",
    "entrainements.csv": "workouts.csv",
    "entraînements.csv": "workouts.csv",
    "ciclos_fisiológicos.csv": "physiological_cycles.csv",
    "ciclos_fisiologicos.csv": "physiological_cycles.csv",
    "sonos.csv": "sleeps.csv",
    "treinos.csv": "workouts.csv",
    "entradas_diário.csv": "journal_entries.csv",
    "entradas_diario.csv": "journal_entries.csv",
}

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS ingestion_runs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    source_tier TEXT NOT NULL,
    source_kind TEXT NOT NULL,
    source_label TEXT NOT NULL,
    source_hash TEXT NOT NULL,
    ingested_at TEXT NOT NULL,
    row_counts_json TEXT NOT NULL,
    UNIQUE(source_tier, source_kind, source_hash)
);

CREATE TABLE IF NOT EXISTS physiological_cycles (
    day TEXT NOT NULL,
    source_tier TEXT NOT NULL,
    cycle_start_ts INTEGER,
    cycle_end_ts INTEGER,
    cycle_timezone TEXT,
    wake_onset_ts INTEGER,
    sleep_onset_ts INTEGER,
    recovery_score_pct REAL,
    resting_hr_bpm REAL,
    hrv_rmssd_ms REAL,
    skin_temp_c REAL,
    skin_temp_dev_c REAL,
    blood_oxygen_pct REAL,
    day_strain REAL,
    energy_burned_cal REAL,
    max_hr_bpm REAL,
    avg_hr_bpm REAL,
    sleep_performance_pct REAL,
    respiratory_rate_rpm REAL,
    asleep_duration_min REAL,
    in_bed_duration_min REAL,
    light_sleep_min REAL,
    deep_sleep_min REAL,
    rem_sleep_min REAL,
    awake_duration_min REAL,
    sleep_need_min REAL,
    sleep_debt_min REAL,
    sleep_efficiency_pct REAL,
    sleep_consistency_pct REAL,
    ingested_at TEXT NOT NULL,
    source_hash TEXT NOT NULL,
    PRIMARY KEY (day, source_tier)
);

CREATE TABLE IF NOT EXISTS sleeps (
    sleep_onset_ts INTEGER NOT NULL,
    source_tier TEXT NOT NULL,
    day TEXT NOT NULL,
    cycle_start_ts INTEGER,
    cycle_end_ts INTEGER,
    cycle_timezone TEXT,
    wake_onset_ts INTEGER,
    is_nap INTEGER NOT NULL DEFAULT 0,
    sleep_performance_pct REAL,
    respiratory_rate_rpm REAL,
    asleep_duration_min REAL,
    in_bed_duration_min REAL,
    light_sleep_min REAL,
    deep_sleep_min REAL,
    rem_sleep_min REAL,
    awake_duration_min REAL,
    sleep_need_min REAL,
    sleep_debt_min REAL,
    sleep_efficiency_pct REAL,
    sleep_consistency_pct REAL,
    ingested_at TEXT NOT NULL,
    source_hash TEXT NOT NULL,
    PRIMARY KEY (sleep_onset_ts, source_tier)
);

CREATE TABLE IF NOT EXISTS workouts (
    workout_start_ts INTEGER NOT NULL,
    activity_name TEXT NOT NULL,
    source_tier TEXT NOT NULL,
    day TEXT NOT NULL,
    cycle_start_ts INTEGER,
    cycle_end_ts INTEGER,
    cycle_timezone TEXT,
    workout_end_ts INTEGER,
    duration_min REAL,
    activity_strain REAL,
    energy_burned_cal REAL,
    max_hr_bpm REAL,
    avg_hr_bpm REAL,
    hr_zone_1_pct REAL,
    hr_zone_2_pct REAL,
    hr_zone_3_pct REAL,
    hr_zone_4_pct REAL,
    hr_zone_5_pct REAL,
    gps_enabled INTEGER,
    distance_m REAL,
    ingested_at TEXT NOT NULL,
    source_hash TEXT NOT NULL,
    PRIMARY KEY (workout_start_ts, activity_name, source_tier)
);

CREATE TABLE IF NOT EXISTS journal_entries (
    day TEXT NOT NULL,
    question_text TEXT NOT NULL,
    source_tier TEXT NOT NULL,
    cycle_start_ts INTEGER,
    cycle_timezone TEXT,
    answered_yes INTEGER,
    raw_answer TEXT,
    notes TEXT,
    ingested_at TEXT NOT NULL,
    source_hash TEXT NOT NULL,
    PRIMARY KEY (day, question_text, source_tier)
);

CREATE TABLE IF NOT EXISTS raw_bundles (
    bundle_hash TEXT PRIMARY KEY,
    session_id TEXT NOT NULL,
    device_id TEXT NOT NULL,
    format TEXT NOT NULL,
    schema_version INTEGER NOT NULL,
    source_tier TEXT NOT NULL,
    batch_count INTEGER NOT NULL,
    frame_count INTEGER NOT NULL,
    decoded_row_count INTEGER NOT NULL,
    decoded_csv_sha256 TEXT NOT NULL,
    frames_jsonl_gz_sha256 TEXT NOT NULL,
    schema_json_sha256 TEXT NOT NULL,
    earliest_unix_s INTEGER,
    latest_unix_s INTEGER,
    streams_json TEXT NOT NULL,
    ingested_at TEXT NOT NULL,
    source_hash TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS raw_decoded_samples (
    unix_s INTEGER NOT NULL,
    stream TEXT NOT NULL,
    bundle_hash TEXT NOT NULL,
    source_tier TEXT NOT NULL,
    iso_utc TEXT,
    hr_bpm INTEGER,
    rr_ms INTEGER,
    grav_x REAL,
    grav_y REAL,
    grav_z REAL,
    step_counter INTEGER,
    ppg_bpm INTEGER,
    ppg_conf REAL,
    spo2_red INTEGER,
    spo2_ir INTEGER,
    skintemp_raw INTEGER,
    resp_raw INTEGER,
    band_sleep_state INTEGER,
    event_kind TEXT,
    event_payload TEXT,
    ingested_at TEXT NOT NULL,
    source_hash TEXT NOT NULL,
    PRIMARY KEY (unix_s, stream, bundle_hash)
);

CREATE INDEX IF NOT EXISTS idx_cycles_day ON physiological_cycles(day);
CREATE INDEX IF NOT EXISTS idx_cycles_tier ON physiological_cycles(source_tier);
CREATE INDEX IF NOT EXISTS idx_sleeps_day ON sleeps(day);
CREATE INDEX IF NOT EXISTS idx_workouts_day ON workouts(day);
CREATE INDEX IF NOT EXISTS idx_workouts_activity ON workouts(activity_name);
CREATE INDEX IF NOT EXISTS idx_journal_day ON journal_entries(day);
CREATE INDEX IF NOT EXISTS idx_journal_question ON journal_entries(question_text);
CREATE INDEX IF NOT EXISTS idx_raw_samples_stream_ts ON raw_decoded_samples(stream, unix_s);
"""


def utc_now_iso() -> str:
    return dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def normalize_header(raw: str) -> str:
    """Case-insensitive, BOM-safe header normalizer matching WHOOP CSV columns."""
    cleaned = raw.lstrip("\ufeff").strip().lower()
    cleaned = cleaned.replace("%", " pct ")
    cleaned = cleaned.replace("/", " ")
    cleaned = re.sub(r"[^a-z0-9]+", "_", cleaned)
    cleaned = re.sub(r"_+", "_", cleaned).strip("_")
    return cleaned


def parse_tz_offset_minutes(raw: Optional[str]) -> int:
    if not raw:
        return 0
    s = raw.strip().upper()
    if s in ("UTC", "Z", "GMT"):
        return 0
    if s.startswith("UTC"):
        s = s[3:].strip()
    elif s.startswith("GMT"):
        s = s[3:].strip()
    m = re.match(r"^([+-])(\d{1,2})(?::?(\d{2}))?$", s)
    if not m:
        return 0
    sign = 1 if m.group(1) == "+" else -1
    hours = int(m.group(2))
    mins = int(m.group(3) or "0")
    return sign * (hours * 60 + mins)


def parse_timestamp_epoch(raw: Optional[str], tz_offset_min: int = 0) -> Optional[int]:
    """Parse WHOOP local or ISO-8601 timestamps into Unix epoch seconds."""
    if not raw:
        return None
    s = raw.strip()
    if not s:
        return None
    # Strip trailing 'Z'
    explicit_tz: Optional[dt.timezone] = None
    if s.endswith("Z") or s.endswith("z"):
        s = s[:-1]
        explicit_tz = dt.timezone.utc
    else:
        tz_match = re.search(r"([+-]\d{2}):?(\d{2})$", s)
        if tz_match and len(s) > 15:
            sign = 1 if tz_match.group(1).startswith("+") else -1
            oh = int(tz_match.group(1)[1:])
            om = int(tz_match.group(2))
            explicit_tz = dt.timezone(dt.timedelta(minutes=sign * (oh * 60 + om)))
            s = s[: tz_match.start()].strip()

    # Strip fractional seconds
    s = re.sub(r"\.\d+$", "", s)
    s = s.replace("T", " ")

    parsed: Optional[dt.datetime] = None
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d"):
        try:
            parsed = dt.datetime.strptime(s, fmt)
            break
        except ValueError:
            continue
    if parsed is None:
        return None

    tzinfo = explicit_tz or dt.timezone(dt.timedelta(minutes=tz_offset_min))
    return int(parsed.replace(tzinfo=tzinfo).timestamp())


def epoch_to_local_day(epoch_s: int, tz_offset_min: int = 0) -> str:
    tzinfo = dt.timezone(dt.timedelta(minutes=tz_offset_min))
    return dt.datetime.fromtimestamp(epoch_s, tz=tzinfo).strftime("%Y-%m-%d")


def parse_float(raw: Optional[str]) -> Optional[float]:
    if raw is None:
        return None
    s = raw.strip()
    if not s or s.lower() in ("nan", "null", "none", "n/a", "-"):
        return None
    try:
        v = float(s)
        return v if math.isfinite(v) else None
    except ValueError:
        return None


def parse_int(raw: Optional[str]) -> Optional[int]:
    v = parse_float(raw)
    if v is None:
        return None
    return int(round(v))


def parse_bool_int(raw: Optional[str]) -> Optional[int]:
    if raw is None:
        return None
    s = raw.strip().lower()
    if not s:
        return None
    if s in ("true", "yes", "y", "1", "t"):
        return 1
    if s in ("false", "no", "n", "0", "f"):
        return 0
    return None


def _row_get(row: Dict[str, str], *keys: str) -> Optional[str]:
    for key in keys:
        val = row.get(key)
        if val is not None and val.strip() != "":
            return val.strip()
    return None


def _row_float(row: Dict[str, str], *keys: str) -> Optional[float]:
    for key in keys:
        val = parse_float(row.get(key))
        if val is not None:
            return val
    return None


def parse_csv_bytes(data: bytes) -> Tuple[List[str], List[Dict[str, str]]]:
    text = data.decode("utf-8-sig", errors="replace")
    reader = csv.reader(io.StringIO(text))
    try:
        raw_headers = next(reader)
    except StopIteration:
        return [], []
    headers = [normalize_header(h) for h in raw_headers]
    rows: List[Dict[str, str]] = []
    for vals in reader:
        if not vals or all(not c.strip() for c in vals):
            continue
        row: Dict[str, str] = {}
        for idx, h in enumerate(headers):
            if not h:
                continue
            cell = vals[idx].strip() if idx < len(vals) else ""
            if h not in row or (not row[h] and cell):
                row[h] = cell
        rows.append(row)
    return headers, rows


def sniff_whoop_csv_kind(headers: Sequence[str]) -> Optional[str]:
    h = set(headers)
    if "activity_name" in h or "workout_start_time" in h:
        return "workouts.csv"
    if "question_text" in h or "answered_yes" in h or "answered_yes_no" in h or "question" in h:
        return "journal_entries.csv"
    if "nap" in h and ("sleep_onset" in h or "wake_onset" in h):
        return "sleeps.csv"
    if "recovery_score_pct" in h or "day_strain" in h or "heart_rate_variability_ms" in h:
        return "physiological_cycles.csv"
    if "sleep_onset" in h or "asleep_duration_min" in h:
        return "sleeps.csv"
    if "cycle_start_time" in h:
        return "physiological_cycles.csv"
    return None


def _route_whoop_filename(name: str, data: bytes) -> Optional[str]:
    base = Path(name).name.lower()
    if base in WHOOP_CANONICAL_FILES:
        return base
    if base in LOCALIZED_WHOOP_ALIASES:
        return LOCALIZED_WHOOP_ALIASES[base]
    if base.endswith(".csv"):
        headers, _ = parse_csv_bytes(data[:65536])
        return sniff_whoop_csv_kind(headers)
    return None


def load_whoop_csv_files(input_path: Path) -> Tuple[Dict[str, bytes], str]:
    """Load WHOOP CSV files from a directory, ZIP archive, or single CSV."""
    found: Dict[str, bytes] = {}
    if input_path.is_dir():
        for p in sorted(input_path.rglob("*.csv")):
            if p.name.startswith("."):
                continue
            raw = p.read_bytes()
            kind = _route_whoop_filename(p.name, raw)
            if kind and kind not in found:
                found[kind] = raw
        return found, "whoop_export_dir"

    if input_path.is_file() and zipfile.is_zipfile(input_path):
        with zipfile.ZipFile(input_path, "r") as zf:
            for info in sorted(zf.infolist(), key=lambda i: i.filename):
                if info.is_dir():
                    continue
                base = Path(info.filename).name
                if base.startswith(".") or "__MACOSX" in info.filename:
                    continue
                if not base.lower().endswith(".csv"):
                    continue
                raw = zf.read(info)
                kind = _route_whoop_filename(base, raw)
                if kind and kind not in found:
                    found[kind] = raw
        return found, "whoop_export_zip"

    if input_path.is_file():
        raw = input_path.read_bytes()
        kind = _route_whoop_filename(input_path.name, raw)
        if kind:
            found[kind] = raw
        return found, "whoop_export_csv"

    raise FileNotFoundError(f"WHOOP export path not found: {input_path}")


def _pack_raw_frames(frames: Sequence[bytes]) -> bytes:
    """Binary parity with RawOutboxCodec.packFrames: [count u32 LE]{[len u32 LE][bytes]}."""
    buf = bytearray()
    buf.extend(struct.pack("<I", len(frames)))
    for frame in frames:
        buf.extend(struct.pack("<I", len(frame)))
        buf.extend(frame)
    return bytes(buf)


def connect_warehouse(db_path: Path, readonly: bool = False) -> sqlite3.Connection:
    if readonly:
        if not db_path.exists():
            raise FileNotFoundError(f"Warehouse database not found: {db_path}")
        conn = sqlite3.connect(f"file:{db_path.resolve()}?mode=ro", uri=True)
    else:
        db_path.parent.mkdir(parents=True, exist_ok=True)
        conn = sqlite3.connect(str(db_path))
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA synchronous=NORMAL;")
        conn.executescript(SCHEMA_SQL)
    conn.row_factory = sqlite3.Row
    return conn


def init_warehouse(db_path: Path) -> None:
    conn = connect_warehouse(db_path, readonly=False)
    conn.close()


def _recompute_causal_skin_temp_dev(conn: sqlite3.Connection, source_tier: str) -> None:
    """Fill skin_temp_dev_c strictly causally from prior 30-day median skin_temp_c."""
    rows = conn.execute(
        """
        SELECT day, skin_temp_c
        FROM physiological_cycles
        WHERE source_tier = ? AND skin_temp_c IS NOT NULL
        ORDER BY day ASC
        """,
        (source_tier,),
    ).fetchall()
    history: List[float] = []
    updates: List[Tuple[Optional[float], str, str]] = []
    for row in rows:
        temp = float(row["skin_temp_c"])
        if len(history) >= 7:
            prior_window = history[-30:]
            baseline = statistics.median(prior_window)
            dev = round(temp - baseline, 3)
        else:
            dev = None
        updates.append((dev, row["day"], source_tier))
        history.append(temp)
    if updates:
        conn.executemany(
            """
            UPDATE physiological_cycles
            SET skin_temp_dev_c = ?
            WHERE day = ? AND source_tier = ?
            """,
            updates,
        )


def ingest_whoop_export(
    db_path: Path,
    input_path: Path,
    source_tier: str = "whoop_csv_import",
) -> Dict[str, Any]:
    """Ingest WHOOP CSV folder, ZIP, or single CSV idempotently into SQLite warehouse."""
    if source_tier not in VALID_SOURCE_TIERS:
        raise ValueError(f"Invalid source_tier '{source_tier}'; expected one of {VALID_SOURCE_TIERS}")

    csv_files, source_kind = load_whoop_csv_files(input_path)
    if not csv_files:
        raise ValueError(f"No recognized WHOOP CSV files found in {input_path}")

    # Deterministic composite source hash across all found CSVs.
    hasher = hashlib.sha256()
    for name in sorted(csv_files):
        hasher.update(name.encode("utf-8"))
        hasher.update(b"\x00")
        hasher.update(hashlib.sha256(csv_files[name]).digest())
    source_hash = hasher.hexdigest()
    ingested_at = utc_now_iso()

    conn = connect_warehouse(db_path, readonly=False)
    counts = {"cycles": 0, "sleeps": 0, "workouts": 0, "journal_entries": 0}
    wake_day_by_cycle_start: Dict[int, str] = {}

    try:
        # Preload existing cycle_start_ts -> day mappings for journal alignment
        for r in conn.execute(
            "SELECT cycle_start_ts, day FROM physiological_cycles WHERE source_tier = ? AND cycle_start_ts IS NOT NULL",
            (source_tier,),
        ):
            wake_day_by_cycle_start[int(r["cycle_start_ts"])] = str(r["day"])

        # 1. physiological_cycles.csv
        if "physiological_cycles.csv" in csv_files:
            _, rows = parse_csv_bytes(csv_files["physiological_cycles.csv"])
            cycle_records = []
            for row in rows:
                tz_raw = _row_get(row, "cycle_timezone")
                tz_min = parse_tz_offset_minutes(tz_raw)
                c_start = parse_timestamp_epoch(_row_get(row, "cycle_start_time"), tz_min)
                c_end = parse_timestamp_epoch(_row_get(row, "cycle_end_time"), tz_min)
                wake_ts = parse_timestamp_epoch(_row_get(row, "wake_onset"), tz_min)
                sleep_ts = parse_timestamp_epoch(_row_get(row, "sleep_onset"), tz_min)
                if c_start is None and c_end is None and wake_ts is None:
                    continue
                day_anchor = wake_ts if wake_ts is not None else (c_end if c_end is not None else c_start)
                assert day_anchor is not None
                day = epoch_to_local_day(day_anchor, tz_min)
                if c_start is not None:
                    wake_day_by_cycle_start[c_start] = day

                skin_temp_c = _row_float(row, "skin_temp_celsius", "skin_temp_c")
                if skin_temp_c is None:
                    skin_f = _row_float(row, "skin_temp_f", "skin_temp_fahrenheit")
                    if skin_f is not None:
                        skin_temp_c = (skin_f - 32.0) * 5.0 / 9.0

                cycle_records.append(
                    (
                        day,
                        source_tier,
                        c_start,
                        c_end,
                        tz_raw,
                        wake_ts,
                        sleep_ts,
                        _row_float(row, "recovery_score_pct"),
                        _row_float(row, "resting_heart_rate_bpm", "resting_heart_rate"),
                        _row_float(
                            row,
                            "heart_rate_variability_ms",
                            "heart_rate_variability_rmssd_ms",
                            "hrv_ms",
                        ),
                        skin_temp_c,
                        None,  # skin_temp_dev_c recomputed strictly causally below
                        _row_float(row, "blood_oxygen_pct", "blood_oxygen_pct_pct"),
                        _row_float(row, "day_strain"),
                        _row_float(row, "energy_burned_cal", "energy_burned_kcal"),
                        _row_float(row, "max_hr_bpm", "max_heart_rate_bpm"),
                        _row_float(row, "average_hr_bpm", "average_heart_rate_bpm"),
                        _row_float(row, "sleep_performance_pct"),
                        _row_float(row, "respiratory_rate_rpm", "respiratory_rate"),
                        _row_float(row, "asleep_duration_min"),
                        _row_float(row, "in_bed_duration_min"),
                        _row_float(row, "light_sleep_duration_min"),
                        _row_float(row, "deep_sws_duration_min", "deep_sleep_duration_min"),
                        _row_float(row, "rem_duration_min"),
                        _row_float(row, "awake_duration_min"),
                        _row_float(row, "sleep_need_min"),
                        _row_float(row, "sleep_debt_min"),
                        _row_float(row, "sleep_efficiency_pct"),
                        _row_float(row, "sleep_consistency_pct"),
                        ingested_at,
                        source_hash,
                    )
                )
            conn.executemany(
                """
                INSERT INTO physiological_cycles (
                    day, source_tier, cycle_start_ts, cycle_end_ts, cycle_timezone,
                    wake_onset_ts, sleep_onset_ts, recovery_score_pct, resting_hr_bpm,
                    hrv_rmssd_ms, skin_temp_c, skin_temp_dev_c, blood_oxygen_pct,
                    day_strain, energy_burned_cal, max_hr_bpm, avg_hr_bpm,
                    sleep_performance_pct, respiratory_rate_rpm, asleep_duration_min,
                    in_bed_duration_min, light_sleep_min, deep_sleep_min, rem_sleep_min,
                    awake_duration_min, sleep_need_min, sleep_debt_min,
                    sleep_efficiency_pct, sleep_consistency_pct, ingested_at, source_hash
                ) VALUES (
                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                )
                ON CONFLICT(day, source_tier) DO UPDATE SET
                    cycle_start_ts = COALESCE(excluded.cycle_start_ts, physiological_cycles.cycle_start_ts),
                    cycle_end_ts = COALESCE(excluded.cycle_end_ts, physiological_cycles.cycle_end_ts),
                    cycle_timezone = COALESCE(excluded.cycle_timezone, physiological_cycles.cycle_timezone),
                    wake_onset_ts = COALESCE(excluded.wake_onset_ts, physiological_cycles.wake_onset_ts),
                    sleep_onset_ts = COALESCE(excluded.sleep_onset_ts, physiological_cycles.sleep_onset_ts),
                    recovery_score_pct = COALESCE(excluded.recovery_score_pct, physiological_cycles.recovery_score_pct),
                    resting_hr_bpm = COALESCE(excluded.resting_hr_bpm, physiological_cycles.resting_hr_bpm),
                    hrv_rmssd_ms = COALESCE(excluded.hrv_rmssd_ms, physiological_cycles.hrv_rmssd_ms),
                    skin_temp_c = COALESCE(excluded.skin_temp_c, physiological_cycles.skin_temp_c),
                    blood_oxygen_pct = COALESCE(excluded.blood_oxygen_pct, physiological_cycles.blood_oxygen_pct),
                    day_strain = COALESCE(excluded.day_strain, physiological_cycles.day_strain),
                    energy_burned_cal = COALESCE(excluded.energy_burned_cal, physiological_cycles.energy_burned_cal),
                    max_hr_bpm = COALESCE(excluded.max_hr_bpm, physiological_cycles.max_hr_bpm),
                    avg_hr_bpm = COALESCE(excluded.avg_hr_bpm, physiological_cycles.avg_hr_bpm),
                    sleep_performance_pct = COALESCE(excluded.sleep_performance_pct, physiological_cycles.sleep_performance_pct),
                    respiratory_rate_rpm = COALESCE(excluded.respiratory_rate_rpm, physiological_cycles.respiratory_rate_rpm),
                    asleep_duration_min = COALESCE(excluded.asleep_duration_min, physiological_cycles.asleep_duration_min),
                    in_bed_duration_min = COALESCE(excluded.in_bed_duration_min, physiological_cycles.in_bed_duration_min),
                    light_sleep_min = COALESCE(excluded.light_sleep_min, physiological_cycles.light_sleep_min),
                    deep_sleep_min = COALESCE(excluded.deep_sleep_min, physiological_cycles.deep_sleep_min),
                    rem_sleep_min = COALESCE(excluded.rem_sleep_min, physiological_cycles.rem_sleep_min),
                    awake_duration_min = COALESCE(excluded.awake_duration_min, physiological_cycles.awake_duration_min),
                    sleep_need_min = COALESCE(excluded.sleep_need_min, physiological_cycles.sleep_need_min),
                    sleep_debt_min = COALESCE(excluded.sleep_debt_min, physiological_cycles.sleep_debt_min),
                    sleep_efficiency_pct = COALESCE(excluded.sleep_efficiency_pct, physiological_cycles.sleep_efficiency_pct),
                    sleep_consistency_pct = COALESCE(excluded.sleep_consistency_pct, physiological_cycles.sleep_consistency_pct),
                    ingested_at = excluded.ingested_at,
                    source_hash = excluded.source_hash
                """,
                cycle_records,
            )
            counts["cycles"] = len(cycle_records)

        # 2. sleeps.csv
        if "sleeps.csv" in csv_files:
            _, rows = parse_csv_bytes(csv_files["sleeps.csv"])
            sleep_records = []
            cycle_sleep_fills = []
            for row in rows:
                tz_raw = _row_get(row, "cycle_timezone")
                tz_min = parse_tz_offset_minutes(tz_raw)
                c_start = parse_timestamp_epoch(_row_get(row, "cycle_start_time"), tz_min)
                c_end = parse_timestamp_epoch(_row_get(row, "cycle_end_time"), tz_min)
                sleep_ts = parse_timestamp_epoch(_row_get(row, "sleep_onset"), tz_min)
                wake_ts = parse_timestamp_epoch(_row_get(row, "wake_onset"), tz_min)
                if c_start is None and sleep_ts is None and wake_ts is None:
                    continue

                is_nap = parse_bool_int(_row_get(row, "nap")) or 0
                onset = sleep_ts if sleep_ts is not None else c_start
                if onset is None:
                    continue
                asleep_min = _row_float(row, "asleep_duration_min")
                in_bed_min = _row_float(row, "in_bed_duration_min")
                if wake_ts is None:
                    dur_min = in_bed_min if in_bed_min is not None else (asleep_min or 0.0)
                    wake_ts = onset + int(round(dur_min * 60.0))
                day_anchor = wake_ts if wake_ts is not None else onset
                day = epoch_to_local_day(day_anchor, tz_min)
                if not is_nap and c_start is not None and c_start not in wake_day_by_cycle_start:
                    wake_day_by_cycle_start[c_start] = day

                sleep_perf = _row_float(row, "sleep_performance_pct")
                resp = _row_float(row, "respiratory_rate_rpm", "respiratory_rate")
                light_min = _row_float(row, "light_sleep_duration_min")
                deep_min = _row_float(row, "deep_sws_duration_min", "deep_sleep_duration_min")
                rem_min = _row_float(row, "rem_duration_min")
                awake_min = _row_float(row, "awake_duration_min")
                sleep_need = _row_float(row, "sleep_need_min")
                sleep_debt = _row_float(row, "sleep_debt_min")
                sleep_eff = _row_float(row, "sleep_efficiency_pct")
                sleep_cons = _row_float(row, "sleep_consistency_pct")

                sleep_records.append(
                    (
                        onset,
                        source_tier,
                        day,
                        c_start,
                        c_end,
                        tz_raw,
                        wake_ts,
                        is_nap,
                        sleep_perf,
                        resp,
                        asleep_min,
                        in_bed_min,
                        light_min,
                        deep_min,
                        rem_min,
                        awake_min,
                        sleep_need,
                        sleep_debt,
                        sleep_eff,
                        sleep_cons,
                        ingested_at,
                        source_hash,
                    )
                )
                if not is_nap:
                    cycle_sleep_fills.append(
                        (
                            day,
                            source_tier,
                            c_start,
                            c_end,
                            tz_raw,
                            wake_ts,
                            onset,
                            sleep_perf,
                            resp,
                            asleep_min,
                            in_bed_min,
                            light_min,
                            deep_min,
                            rem_min,
                            awake_min,
                            sleep_need,
                            sleep_debt,
                            sleep_eff,
                            sleep_cons,
                            ingested_at,
                            source_hash,
                        )
                    )

            conn.executemany(
                """
                INSERT INTO sleeps (
                    sleep_onset_ts, source_tier, day, cycle_start_ts, cycle_end_ts,
                    cycle_timezone, wake_onset_ts, is_nap, sleep_performance_pct,
                    respiratory_rate_rpm, asleep_duration_min, in_bed_duration_min,
                    light_sleep_min, deep_sleep_min, rem_sleep_min, awake_duration_min,
                    sleep_need_min, sleep_debt_min, sleep_efficiency_pct,
                    sleep_consistency_pct, ingested_at, source_hash
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(sleep_onset_ts, source_tier) DO UPDATE SET
                    day = excluded.day,
                    wake_onset_ts = COALESCE(excluded.wake_onset_ts, sleeps.wake_onset_ts),
                    is_nap = excluded.is_nap,
                    sleep_performance_pct = COALESCE(excluded.sleep_performance_pct, sleeps.sleep_performance_pct),
                    respiratory_rate_rpm = COALESCE(excluded.respiratory_rate_rpm, sleeps.respiratory_rate_rpm),
                    asleep_duration_min = COALESCE(excluded.asleep_duration_min, sleeps.asleep_duration_min),
                    in_bed_duration_min = COALESCE(excluded.in_bed_duration_min, sleeps.in_bed_duration_min),
                    light_sleep_min = COALESCE(excluded.light_sleep_min, sleeps.light_sleep_min),
                    deep_sleep_min = COALESCE(excluded.deep_sleep_min, sleeps.deep_sleep_min),
                    rem_sleep_min = COALESCE(excluded.rem_sleep_min, sleeps.rem_sleep_min),
                    awake_duration_min = COALESCE(excluded.awake_duration_min, sleeps.awake_duration_min),
                    sleep_need_min = COALESCE(excluded.sleep_need_min, sleeps.sleep_need_min),
                    sleep_debt_min = COALESCE(excluded.sleep_debt_min, sleeps.sleep_debt_min),
                    sleep_efficiency_pct = COALESCE(excluded.sleep_efficiency_pct, sleeps.sleep_efficiency_pct),
                    sleep_consistency_pct = COALESCE(excluded.sleep_consistency_pct, sleeps.sleep_consistency_pct),
                    ingested_at = excluded.ingested_at,
                    source_hash = excluded.source_hash
                """,
                sleep_records,
            )
            # Fill missing sleep architecture columns into physiological_cycles without clobbering cycles values
            if cycle_sleep_fills:
                conn.executemany(
                    """
                    INSERT INTO physiological_cycles (
                        day, source_tier, cycle_start_ts, cycle_end_ts, cycle_timezone,
                        wake_onset_ts, sleep_onset_ts, sleep_performance_pct,
                        respiratory_rate_rpm, asleep_duration_min, in_bed_duration_min,
                        light_sleep_min, deep_sleep_min, rem_sleep_min, awake_duration_min,
                        sleep_need_min, sleep_debt_min, sleep_efficiency_pct,
                        sleep_consistency_pct, ingested_at, source_hash
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(day, source_tier) DO UPDATE SET
                        sleep_onset_ts = COALESCE(physiological_cycles.sleep_onset_ts, excluded.sleep_onset_ts),
                        wake_onset_ts = COALESCE(physiological_cycles.wake_onset_ts, excluded.wake_onset_ts),
                        sleep_performance_pct = COALESCE(physiological_cycles.sleep_performance_pct, excluded.sleep_performance_pct),
                        respiratory_rate_rpm = COALESCE(physiological_cycles.respiratory_rate_rpm, excluded.respiratory_rate_rpm),
                        asleep_duration_min = COALESCE(physiological_cycles.asleep_duration_min, excluded.asleep_duration_min),
                        in_bed_duration_min = COALESCE(physiological_cycles.in_bed_duration_min, excluded.in_bed_duration_min),
                        light_sleep_min = COALESCE(physiological_cycles.light_sleep_min, excluded.light_sleep_min),
                        deep_sleep_min = COALESCE(physiological_cycles.deep_sleep_min, excluded.deep_sleep_min),
                        rem_sleep_min = COALESCE(physiological_cycles.rem_sleep_min, excluded.rem_sleep_min),
                        awake_duration_min = COALESCE(physiological_cycles.awake_duration_min, excluded.awake_duration_min),
                        sleep_need_min = COALESCE(physiological_cycles.sleep_need_min, excluded.sleep_need_min),
                        sleep_debt_min = COALESCE(physiological_cycles.sleep_debt_min, excluded.sleep_debt_min),
                        sleep_efficiency_pct = COALESCE(physiological_cycles.sleep_efficiency_pct, excluded.sleep_efficiency_pct),
                        sleep_consistency_pct = COALESCE(physiological_cycles.sleep_consistency_pct, excluded.sleep_consistency_pct)
                    """,
                    cycle_sleep_fills,
                )
            counts["sleeps"] = len(sleep_records)

        # 3. workouts.csv
        if "workouts.csv" in csv_files:
            _, rows = parse_csv_bytes(csv_files["workouts.csv"])
            workout_records = []
            for row in rows:
                tz_raw = _row_get(row, "cycle_timezone")
                tz_min = parse_tz_offset_minutes(tz_raw)
                c_start = parse_timestamp_epoch(_row_get(row, "cycle_start_time"), tz_min)
                c_end = parse_timestamp_epoch(_row_get(row, "cycle_end_time"), tz_min)
                w_start = parse_timestamp_epoch(_row_get(row, "workout_start_time"), tz_min)
                w_end = parse_timestamp_epoch(_row_get(row, "workout_end_time"), tz_min)
                if w_start is None and w_end is None and c_start is None:
                    continue
                start_ts = w_start if w_start is not None else (c_start if c_start is not None else w_end)
                assert start_ts is not None
                dur_min = _row_float(row, "duration_min")
                if dur_min is None and w_start is not None and w_end is not None and w_end >= w_start:
                    dur_min = (w_end - w_start) / 60.0
                if w_end is None:
                    w_end = start_ts + int(round((dur_min or 0.0) * 60.0))

                activity = _row_get(row, "activity_name", "sport") or "Workout"
                day = epoch_to_local_day(start_ts, tz_min)

                workout_records.append(
                    (
                        start_ts,
                        activity,
                        source_tier,
                        day,
                        c_start,
                        c_end,
                        tz_raw,
                        w_end,
                        dur_min,
                        _row_float(row, "activity_strain", "strain"),
                        _row_float(row, "energy_burned_cal", "energy_burned_kcal"),
                        _row_float(row, "max_hr_bpm", "max_heart_rate_bpm"),
                        _row_float(row, "average_hr_bpm", "average_heart_rate_bpm"),
                        _row_float(row, "hr_zone_1_pct", "zone_1_pct", "hr_zone_1_pct_pct"),
                        _row_float(row, "hr_zone_2_pct", "zone_2_pct", "hr_zone_2_pct_pct"),
                        _row_float(row, "hr_zone_3_pct", "zone_3_pct", "hr_zone_3_pct_pct"),
                        _row_float(row, "hr_zone_4_pct", "zone_4_pct", "hr_zone_4_pct_pct"),
                        _row_float(row, "hr_zone_5_pct", "zone_5_pct", "hr_zone_5_pct_pct"),
                        parse_bool_int(_row_get(row, "gps_enabled")),
                        _row_float(row, "distance_meters", "distance_meter"),
                        ingested_at,
                        source_hash,
                    )
                )
            conn.executemany(
                """
                INSERT INTO workouts (
                    workout_start_ts, activity_name, source_tier, day, cycle_start_ts,
                    cycle_end_ts, cycle_timezone, workout_end_ts, duration_min,
                    activity_strain, energy_burned_cal, max_hr_bpm, avg_hr_bpm,
                    hr_zone_1_pct, hr_zone_2_pct, hr_zone_3_pct, hr_zone_4_pct,
                    hr_zone_5_pct, gps_enabled, distance_m, ingested_at, source_hash
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(workout_start_ts, activity_name, source_tier) DO UPDATE SET
                    day = excluded.day,
                    workout_end_ts = COALESCE(excluded.workout_end_ts, workouts.workout_end_ts),
                    duration_min = COALESCE(excluded.duration_min, workouts.duration_min),
                    activity_strain = COALESCE(excluded.activity_strain, workouts.activity_strain),
                    energy_burned_cal = COALESCE(excluded.energy_burned_cal, workouts.energy_burned_cal),
                    max_hr_bpm = COALESCE(excluded.max_hr_bpm, workouts.max_hr_bpm),
                    avg_hr_bpm = COALESCE(excluded.avg_hr_bpm, workouts.avg_hr_bpm),
                    hr_zone_1_pct = COALESCE(excluded.hr_zone_1_pct, workouts.hr_zone_1_pct),
                    hr_zone_2_pct = COALESCE(excluded.hr_zone_2_pct, workouts.hr_zone_2_pct),
                    hr_zone_3_pct = COALESCE(excluded.hr_zone_3_pct, workouts.hr_zone_3_pct),
                    hr_zone_4_pct = COALESCE(excluded.hr_zone_4_pct, workouts.hr_zone_4_pct),
                    hr_zone_5_pct = COALESCE(excluded.hr_zone_5_pct, workouts.hr_zone_5_pct),
                    gps_enabled = COALESCE(excluded.gps_enabled, workouts.gps_enabled),
                    distance_m = COALESCE(excluded.distance_m, workouts.distance_m),
                    ingested_at = excluded.ingested_at,
                    source_hash = excluded.source_hash
                """,
                workout_records,
            )
            counts["workouts"] = len(workout_records)

        # 4. journal_entries.csv
        if "journal_entries.csv" in csv_files:
            _, rows = parse_csv_bytes(csv_files["journal_entries.csv"])
            journal_records = []
            for row in rows:
                question = _row_get(row, "question_text", "question")
                if not question:
                    continue
                tz_raw = _row_get(row, "cycle_timezone")
                tz_min = parse_tz_offset_minutes(tz_raw)
                c_start = parse_timestamp_epoch(_row_get(row, "cycle_start_time"), tz_min)
                c_end = parse_timestamp_epoch(_row_get(row, "cycle_end_time"), tz_min)
                if c_start is None and c_end is None:
                    continue
                if c_start is not None and c_start in wake_day_by_cycle_start:
                    day = wake_day_by_cycle_start[c_start]
                elif c_end is not None:
                    day = epoch_to_local_day(c_end, tz_min)
                else:
                    assert c_start is not None
                    day = epoch_to_local_day(c_start, tz_min)

                raw_ans = _row_get(row, "answered_yes", "answered_yes_no", "answer", "answer_text")
                ans_yes = parse_bool_int(raw_ans)
                notes = _row_get(row, "notes")
                journal_records.append(
                    (
                        day,
                        question,
                        source_tier,
                        c_start,
                        tz_raw,
                        ans_yes,
                        raw_ans,
                        notes,
                        ingested_at,
                        source_hash,
                    )
                )
            conn.executemany(
                """
                INSERT INTO journal_entries (
                    day, question_text, source_tier, cycle_start_ts, cycle_timezone,
                    answered_yes, raw_answer, notes, ingested_at, source_hash
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(day, question_text, source_tier) DO UPDATE SET
                    cycle_start_ts = COALESCE(excluded.cycle_start_ts, journal_entries.cycle_start_ts),
                    cycle_timezone = COALESCE(excluded.cycle_timezone, journal_entries.cycle_timezone),
                    answered_yes = COALESCE(excluded.answered_yes, journal_entries.answered_yes),
                    raw_answer = COALESCE(excluded.raw_answer, journal_entries.raw_answer),
                    notes = COALESCE(excluded.notes, journal_entries.notes),
                    ingested_at = excluded.ingested_at,
                    source_hash = excluded.source_hash
                """,
                journal_records,
            )
            counts["journal_entries"] = len(journal_records)

        _recompute_causal_skin_temp_dev(conn, source_tier)

        conn.execute(
            """
            INSERT INTO ingestion_runs (
                source_tier, source_kind, source_label, source_hash, ingested_at, row_counts_json
            ) VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(source_tier, source_kind, source_hash) DO UPDATE SET
                ingested_at = excluded.ingested_at,
                row_counts_json = excluded.row_counts_json
            """,
            (
                source_tier,
                source_kind,
                input_path.name,
                source_hash,
                ingested_at,
                json.dumps(counts, sort_keys=True),
            ),
        )
        conn.commit()
    finally:
        conn.close()

    return {
        "status": "ok",
        "source_tier": source_tier,
        "source_kind": source_kind,
        "source_hash": source_hash,
        "files_ingested": sorted(csv_files.keys()),
        "counts": counts,
    }


def _load_raw_bundle_files(input_path: Path) -> Dict[str, bytes]:
    files: Dict[str, bytes] = {}
    if input_path.is_dir():
        for name in RAW_BUNDLE_REQUIRED_FILES:
            p = input_path / name
            if p.is_file():
                files[name] = p.read_bytes()
    elif input_path.is_file() and zipfile.is_zipfile(input_path):
        with zipfile.ZipFile(input_path, "r") as zf:
            for info in zf.infolist():
                if info.is_dir():
                    continue
                base = Path(info.filename).name
                if base in RAW_BUNDLE_REQUIRED_FILES and base not in files:
                    files[base] = zf.read(info)
    else:
        raise FileNotFoundError(f"RawBundleExport path not found: {input_path}")

    missing = [f for f in RAW_BUNDLE_REQUIRED_FILES if f not in files]
    if missing:
        raise ValueError(f"RawBundleExport missing required files: {', '.join(missing)}")
    return files


def verify_raw_bundle(files: Dict[str, bytes]) -> Dict[str, Any]:
    """Verify Goose Phase 1A RawBundleExport manifest SHA-256 digests, schema, and frame batches."""
    manifest = json.loads(files["manifest.json"].decode("utf-8"))
    fmt = manifest.get("format", "")
    if fmt != RAW_BUNDLE_FORMAT_ID:
        raise ValueError(f"Unsupported RawBundleExport format: '{fmt}' (expected '{RAW_BUNDLE_FORMAT_ID}')")

    manifest_files = manifest.get("files")
    if not isinstance(manifest_files, dict):
        raise ValueError("manifest.json missing 'files' object")

    for name in RAW_BUNDLE_HASHED_FILES:
        entry = manifest_files.get(name)
        if not isinstance(entry, dict):
            raise ValueError(f"manifest.json missing hash metadata for '{name}'")
        expected_sha = str(entry.get("sha256", "")).lower()
        expected_size = int(entry.get("byte_size", -1))
        actual_bytes = files[name]
        if len(actual_bytes) != expected_size:
            raise ValueError(
                f"Byte size mismatch for {name}: manifest declares {expected_size}, got {len(actual_bytes)}"
            )
        actual_sha = sha256_hex(actual_bytes)
        if actual_sha != expected_sha:
            raise ValueError(
                f"SHA-256 mismatch for {name}: manifest declares {expected_sha}, got {actual_sha}"
            )

    # Verify schema.json columns match decoded.csv headers 1:1
    schema = json.loads(files["schema.json"].decode("utf-8"))
    schema_cols = [c["name"] for c in schema.get("columns", [])]
    decoded_text = files["decoded.csv"].decode("utf-8")
    decoded_lines = [ln for ln in decoded_text.splitlines() if ln.strip()]
    if not decoded_lines:
        raise ValueError("decoded.csv is empty")
    csv_header = next(csv.reader([decoded_lines[0]]))
    if schema_cols and csv_header != schema_cols:
        raise ValueError(
            f"schema.json columns do not match decoded.csv headers: {schema_cols} vs {csv_header}"
        )

    # Decompress and validate frames.jsonl.gz against manifest counts and batch raw_sha256
    jsonl_bytes = gzip.decompress(files["frames.jsonl.gz"])
    jsonl_lines = [ln for ln in jsonl_bytes.decode("utf-8").splitlines() if ln.strip()]
    parsed_frames: List[bytes] = []
    for idx, line in enumerate(jsonl_lines):
        obj = json.loads(line)
        hex_payload = obj.get("hex")
        if not isinstance(hex_payload, str):
            raise ValueError(f"frames.jsonl.gz line {idx + 1} missing 'hex' field")
        parsed_frames.append(bytes.fromhex(hex_payload))

    counts = manifest.get("counts", {})
    expected_frames = int(counts.get("frames", len(parsed_frames)))
    if len(parsed_frames) != expected_frames:
        raise ValueError(
            f"Frame count mismatch: manifest declares {expected_frames}, frames.jsonl.gz has {len(parsed_frames)}"
        )

    batches = manifest.get("batches", [])
    cursor = 0
    for i, batch in enumerate(batches):
        fcount = int(batch.get("frame_count", 0))
        if cursor + fcount > len(parsed_frames):
            raise ValueError(f"Batch[{i}] frame_count {fcount} exceeds available frames")
        batch_frames = parsed_frames[cursor : cursor + fcount]
        cursor += fcount
        expected_raw_sha = str(batch.get("raw_sha256", "")).lower()
        if expected_raw_sha:
            actual_raw_sha = sha256_hex(_pack_raw_frames(batch_frames))
            if actual_raw_sha != expected_raw_sha:
                raise ValueError(
                    f"Batch raw_sha256 mismatch for {batch.get('batch_id')}: "
                    f"expected {expected_raw_sha}, got {actual_raw_sha}"
                )
    if batches and cursor != len(parsed_frames):
        raise ValueError(
            f"Trailing unowned frames in frames.jsonl.gz: consumed {cursor} of {len(parsed_frames)}"
        )

    decoded_row_count = max(0, len(decoded_lines) - 1)
    expected_rows = int(counts.get("decoded_rows", decoded_row_count))
    if decoded_row_count != expected_rows:
        raise ValueError(
            f"decoded.csv row count mismatch: manifest declares {expected_rows}, got {decoded_row_count}"
        )

    return manifest


def _aggregate_bundle_daily_cycles(
    samples: Sequence[Dict[str, Any]],
    source_tier: str,
    ingested_at: str,
    bundle_hash: str,
) -> List[Tuple[Any, ...]]:
    """Derive daily HR/HRV summaries from decoded raw strap samples when enough beats exist."""
    by_day_hr: Dict[str, List[int]] = {}
    by_day_rr: Dict[str, List[Tuple[int, int]]] = {}
    by_day_temp: Dict[str, List[float]] = {}
    by_day_resp: Dict[str, List[float]] = {}

    for s in samples:
        ts = s["unix_s"]
        day = epoch_to_local_day(ts, 0)
        stream = s["stream"]
        if stream == "hr" and s["hr_bpm"] is not None:
            bpm = int(s["hr_bpm"])
            if 30 <= bpm <= 220:
                by_day_hr.setdefault(day, []).append(bpm)
        elif stream == "rr" and s["rr_ms"] is not None:
            rr = int(s["rr_ms"])
            if 300 <= rr <= 2000:
                by_day_rr.setdefault(day, []).append((ts, rr))
        elif stream == "skintemp" and s["skintemp_raw"] is not None:
            by_day_temp.setdefault(day, []).append(int(s["skintemp_raw"]) * 0.01)
        elif stream == "resp" and s["resp_raw"] is not None:
            by_day_resp.setdefault(day, []).append(float(s["resp_raw"]))

    days = sorted(set(by_day_hr) | set(by_day_rr) | set(by_day_temp))
    rows: List[Tuple[Any, ...]] = []
    for day in days:
        hrs = by_day_hr.get(day, [])
        rrs = sorted(by_day_rr.get(day, []), key=lambda x: x[0])
        rmssd: Optional[float] = None
        if len(rrs) >= 10:
            sq_diffs: List[float] = []
            for idx in range(1, len(rrs)):
                if rrs[idx][0] - rrs[idx - 1][0] <= 5:
                    diff = rrs[idx][1] - rrs[idx - 1][1]
                    if abs(diff) <= 300:
                        sq_diffs.append(float(diff * diff))
            if len(sq_diffs) >= 5:
                rmssd = round(math.sqrt(sum(sq_diffs) / len(sq_diffs)), 2)

        rhr: Optional[float] = None
        avg_hr: Optional[float] = None
        max_hr: Optional[float] = None
        if hrs:
            sorted_hrs = sorted(hrs)
            # Lower 15th percentile proxy for resting HR from live strap stream
            p15_idx = max(0, int(0.15 * (len(sorted_hrs) - 1)))
            rhr = float(sorted_hrs[p15_idx])
            avg_hr = round(sum(hrs) / len(hrs), 2)
            max_hr = float(max(hrs))

        skin_temp = round(statistics.median(by_day_temp[day]), 3) if by_day_temp.get(day) else None
        resp = round(statistics.median(by_day_resp[day]), 2) if by_day_resp.get(day) else None

        if rmssd is None and rhr is None and skin_temp is None:
            continue
        rows.append(
            (
                day,
                source_tier,
                rhr,
                rmssd,
                skin_temp,
                avg_hr,
                max_hr,
                resp,
                ingested_at,
                bundle_hash,
            )
        )
    return rows


def ingest_raw_bundle(
    db_path: Path,
    input_path: Path,
    source_tier: str = "goose_mg_live",
) -> Dict[str, Any]:
    """Verify and idempotently ingest a Goose Phase 1A RawBundleExport directory or ZIP."""
    if source_tier not in VALID_SOURCE_TIERS:
        raise ValueError(f"Invalid source_tier '{source_tier}'; expected one of {VALID_SOURCE_TIERS}")

    files = _load_raw_bundle_files(input_path)
    manifest = verify_raw_bundle(files)
    bundle_hash = sha256_hex(files["manifest.json"])
    ingested_at = utc_now_iso()

    decoded_text = files["decoded.csv"].decode("utf-8")
    reader = csv.DictReader(io.StringIO(decoded_text))
    parsed_samples: List[Dict[str, Any]] = []
    sample_rows: List[Tuple[Any, ...]] = []
    min_ts: Optional[int] = None
    max_ts: Optional[int] = None

    for row in reader:
        unix_s = parse_int(row.get("unix_s"))
        stream = (row.get("stream") or "").strip()
        if unix_s is None or not stream:
            continue
        min_ts = unix_s if min_ts is None else min(min_ts, unix_s)
        max_ts = unix_s if max_ts is None else max(max_ts, unix_s)

        rec = {
            "unix_s": unix_s,
            "stream": stream,
            "iso_utc": (row.get("iso_utc") or "").strip() or None,
            "hr_bpm": parse_int(row.get("hr_bpm")),
            "rr_ms": parse_int(row.get("rr_ms")),
            "grav_x": parse_float(row.get("grav_x")),
            "grav_y": parse_float(row.get("grav_y")),
            "grav_z": parse_float(row.get("grav_z")),
            "step_counter": parse_int(row.get("step_counter")),
            "ppg_bpm": parse_int(row.get("ppg_bpm")),
            "ppg_conf": parse_float(row.get("ppg_conf")),
            "spo2_red": parse_int(row.get("spo2_red")),
            "spo2_ir": parse_int(row.get("spo2_ir")),
            "skintemp_raw": parse_int(row.get("skintemp_raw")),
            "resp_raw": parse_int(row.get("resp_raw")),
            "band_sleep_state": parse_int(row.get("band_sleep_state")),
            "event_kind": (row.get("event_kind") or "").strip() or None,
            "event_payload": (row.get("event_payload") or "").strip() or None,
        }
        parsed_samples.append(rec)
        sample_rows.append(
            (
                rec["unix_s"],
                rec["stream"],
                bundle_hash,
                source_tier,
                rec["iso_utc"],
                rec["hr_bpm"],
                rec["rr_ms"],
                rec["grav_x"],
                rec["grav_y"],
                rec["grav_z"],
                rec["step_counter"],
                rec["ppg_bpm"],
                rec["ppg_conf"],
                rec["spo2_red"],
                rec["spo2_ir"],
                rec["skintemp_raw"],
                rec["resp_raw"],
                rec["band_sleep_state"],
                rec["event_kind"],
                rec["event_payload"],
                ingested_at,
                bundle_hash,
            )
        )

    counts_obj = manifest.get("counts", {})
    files_obj = manifest.get("files", {})
    derived_cycles = _aggregate_bundle_daily_cycles(
        parsed_samples, source_tier=source_tier, ingested_at=ingested_at, bundle_hash=bundle_hash
    )

    conn = connect_warehouse(db_path, readonly=False)
    try:
        conn.execute(
            """
            INSERT INTO raw_bundles (
                bundle_hash, session_id, device_id, format, schema_version, source_tier,
                batch_count, frame_count, decoded_row_count, decoded_csv_sha256,
                frames_jsonl_gz_sha256, schema_json_sha256, earliest_unix_s, latest_unix_s,
                streams_json, ingested_at, source_hash
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(bundle_hash) DO UPDATE SET
                ingested_at = excluded.ingested_at,
                earliest_unix_s = excluded.earliest_unix_s,
                latest_unix_s = excluded.latest_unix_s
            """,
            (
                bundle_hash,
                str(manifest.get("session_id", "unknown")),
                str(manifest.get("device_id", "unknown")),
                str(manifest.get("format", RAW_BUNDLE_FORMAT_ID)),
                int(manifest.get("schema_version", 1)),
                source_tier,
                int(counts_obj.get("batches", len(manifest.get("batches", [])))),
                int(counts_obj.get("frames", 0)),
                int(counts_obj.get("decoded_rows", len(sample_rows))),
                str(files_obj["decoded.csv"]["sha256"]),
                str(files_obj["frames.jsonl.gz"]["sha256"]),
                str(files_obj["schema.json"]["sha256"]),
                min_ts,
                max_ts,
                json.dumps(counts_obj.get("streams", {}), sort_keys=True),
                ingested_at,
                bundle_hash,
            ),
        )
        if sample_rows:
            conn.executemany(
                """
                INSERT INTO raw_decoded_samples (
                    unix_s, stream, bundle_hash, source_tier, iso_utc,
                    hr_bpm, rr_ms, grav_x, grav_y, grav_z, step_counter,
                    ppg_bpm, ppg_conf, spo2_red, spo2_ir, skintemp_raw,
                    resp_raw, band_sleep_state, event_kind, event_payload,
                    ingested_at, source_hash
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(unix_s, stream, bundle_hash) DO UPDATE SET
                    hr_bpm = excluded.hr_bpm,
                    rr_ms = excluded.rr_ms,
                    grav_x = excluded.grav_x,
                    grav_y = excluded.grav_y,
                    grav_z = excluded.grav_z,
                    step_counter = excluded.step_counter,
                    ppg_bpm = excluded.ppg_bpm,
                    ppg_conf = excluded.ppg_conf,
                    spo2_red = excluded.spo2_red,
                    spo2_ir = excluded.spo2_ir,
                    skintemp_raw = excluded.skintemp_raw,
                    resp_raw = excluded.resp_raw,
                    band_sleep_state = excluded.band_sleep_state,
                    event_kind = excluded.event_kind,
                    event_payload = excluded.event_payload,
                    ingested_at = excluded.ingested_at
                """,
                sample_rows,
            )
        if derived_cycles:
            conn.executemany(
                """
                INSERT INTO physiological_cycles (
                    day, source_tier, resting_hr_bpm, hrv_rmssd_ms, skin_temp_c,
                    avg_hr_bpm, max_hr_bpm, respiratory_rate_rpm, ingested_at, source_hash
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(day, source_tier) DO UPDATE SET
                    resting_hr_bpm = COALESCE(excluded.resting_hr_bpm, physiological_cycles.resting_hr_bpm),
                    hrv_rmssd_ms = COALESCE(excluded.hrv_rmssd_ms, physiological_cycles.hrv_rmssd_ms),
                    skin_temp_c = COALESCE(excluded.skin_temp_c, physiological_cycles.skin_temp_c),
                    avg_hr_bpm = COALESCE(excluded.avg_hr_bpm, physiological_cycles.avg_hr_bpm),
                    max_hr_bpm = COALESCE(excluded.max_hr_bpm, physiological_cycles.max_hr_bpm),
                    respiratory_rate_rpm = COALESCE(excluded.respiratory_rate_rpm, physiological_cycles.respiratory_rate_rpm),
                    ingested_at = excluded.ingested_at,
                    source_hash = excluded.source_hash
                """,
                derived_cycles,
            )
            _recompute_causal_skin_temp_dev(conn, source_tier)

        run_counts = {
            "batches": int(counts_obj.get("batches", len(manifest.get("batches", [])))),
            "frames": int(counts_obj.get("frames", 0)),
            "decoded_samples": len(sample_rows),
            "derived_cycles": len(derived_cycles),
        }
        conn.execute(
            """
            INSERT INTO ingestion_runs (
                source_tier, source_kind, source_label, source_hash, ingested_at, row_counts_json
            ) VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(source_tier, source_kind, source_hash) DO UPDATE SET
                ingested_at = excluded.ingested_at,
                row_counts_json = excluded.row_counts_json
            """,
            (
                source_tier,
                "raw_bundle",
                str(manifest.get("session_id", input_path.name)),
                bundle_hash,
                ingested_at,
                json.dumps(run_counts, sort_keys=True),
            ),
        )
        conn.commit()
    finally:
        conn.close()

    return {
        "status": "ok",
        "source_tier": source_tier,
        "source_kind": "raw_bundle",
        "bundle_hash": bundle_hash,
        "session_id": str(manifest.get("session_id", "unknown")),
        "device_id": str(manifest.get("device_id", "unknown")),
        "counts": run_counts,
        "verified_sha256": {
            "decoded.csv": files_obj["decoded.csv"]["sha256"],
            "frames.jsonl.gz": files_obj["frames.jsonl.gz"]["sha256"],
            "schema.json": files_obj["schema.json"]["sha256"],
        },
    }


def raw_coverage_audit(conn: sqlite3.Connection) -> Dict[str, Any]:
    """Summarize provenance coverage across whoop_csv_import, goose_mg_live, and synthetic tiers."""
    tables = ("physiological_cycles", "sleeps", "workouts", "journal_entries")
    tiers_summary: Dict[str, Dict[str, Any]] = {}

    for tier in VALID_SOURCE_TIERS:
        tier_info: Dict[str, Any] = {}
        total_rows = 0
        for tbl in tables:
            row = conn.execute(
                f"SELECT COUNT(*) AS n, MIN(day) AS first_day, MAX(day) AS last_day FROM {tbl} WHERE source_tier = ?",
                (tier,),
            ).fetchone()
            n = int(row["n"])
            total_rows += n
            tier_info[tbl] = {
                "count": n,
                "first_day": row["first_day"],
                "last_day": row["last_day"],
            }
        raw_row = conn.execute(
            "SELECT COUNT(*) AS n, MIN(unix_s) AS first_ts, MAX(unix_s) AS last_ts FROM raw_decoded_samples WHERE source_tier = ?",
            (tier,),
        ).fetchone()
        tier_info["raw_decoded_samples"] = {
            "count": int(raw_row["n"]),
            "earliest_unix_s": raw_row["first_ts"],
            "latest_unix_s": raw_row["last_ts"],
        }
        total_rows += int(raw_row["n"])
        tier_info["total_rows"] = total_rows
        tiers_summary[tier] = tier_info

    whoop_days = {
        r["day"]
        for r in conn.execute(
            "SELECT day FROM physiological_cycles WHERE source_tier = 'whoop_csv_import'"
        )
    }
    mg_days = {
        r["day"]
        for r in conn.execute(
            "SELECT day FROM physiological_cycles WHERE source_tier = 'goose_mg_live'"
        )
    }
    overlap_days = sorted(whoop_days & mg_days)

    bundles = []
    for b in conn.execute(
        """
        SELECT bundle_hash, session_id, device_id, format, schema_version, source_tier,
               batch_count, frame_count, decoded_row_count, decoded_csv_sha256,
               frames_jsonl_gz_sha256, schema_json_sha256, earliest_unix_s, latest_unix_s,
               streams_json, ingested_at
        FROM raw_bundles
        ORDER BY earliest_unix_s ASC, bundle_hash ASC
        """
    ):
        bundles.append(
            {
                "bundle_hash": b["bundle_hash"],
                "session_id": b["session_id"],
                "device_id": b["device_id"],
                "format": b["format"],
                "schema_version": int(b["schema_version"]),
                "source_tier": b["source_tier"],
                "batch_count": int(b["batch_count"]),
                "frame_count": int(b["frame_count"]),
                "decoded_row_count": int(b["decoded_row_count"]),
                "sha256": {
                    "decoded.csv": b["decoded_csv_sha256"],
                    "frames.jsonl.gz": b["frames_jsonl_gz_sha256"],
                    "schema.json": b["schema_json_sha256"],
                },
                "earliest_unix_s": b["earliest_unix_s"],
                "latest_unix_s": b["latest_unix_s"],
                "streams": json.loads(b["streams_json"]),
                "ingested_at": b["ingested_at"],
            }
        )

    runs = [
        {
            "source_tier": r["source_tier"],
            "source_kind": r["source_kind"],
            "source_label": r["source_label"],
            "source_hash": r["source_hash"],
            "ingested_at": r["ingested_at"],
            "row_counts": json.loads(r["row_counts_json"]),
        }
        for r in conn.execute(
            "SELECT source_tier, source_kind, source_label, source_hash, ingested_at, row_counts_json "
            "FROM ingestion_runs ORDER BY id ASC"
        )
    ]

    return {
        "tiers": tiers_summary,
        "whoop_vs_mg_overlap": {
            "whoop_csv_days": len(whoop_days),
            "goose_mg_live_days": len(mg_days),
            "overlap_days_count": len(overlap_days),
            "overlap_days_sample": overlap_days[:10],
        },
        "raw_bundles": bundles,
        "ingestion_runs": runs,
    }


def load_merged_cycles(
    conn: sqlite3.Connection,
    source_tier: Optional[str] = None,
) -> List[Dict[str, Any]]:
    """Load daily physiological cycles sorted chronologically.

    When source_tier is None, resolves multi-tier precedence per day:
    whoop_csv_import > goose_mg_live > synthetic.
    """
    if source_tier is not None:
        rows = conn.execute(
            "SELECT * FROM physiological_cycles WHERE source_tier = ? ORDER BY day ASC",
            (source_tier,),
        ).fetchall()
        return [dict(r) for r in rows]

    rows = conn.execute(
        """
        SELECT * FROM physiological_cycles
        ORDER BY day ASC,
                 CASE source_tier
                     WHEN 'whoop_csv_import' THEN 1
                     WHEN 'goose_mg_live' THEN 2
                     ELSE 3
                 END ASC
        """
    ).fetchall()
    merged: Dict[str, Dict[str, Any]] = {}
    for r in rows:
        d = dict(r)
        day = d["day"]
        if day not in merged:
            merged[day] = d
        else:
            base = merged[day]
            for k, v in d.items():
                if base.get(k) is None and v is not None:
                    base[k] = v
    return [merged[k] for k in sorted(merged.keys())]


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Goose Phase 5A private local SQLite bio-profile warehouse."
    )
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_whoop = sub.add_parser("ingest-whoop", help="Ingest WHOOP CSV folder, ZIP, or single CSV.")
    p_whoop.add_argument("--db", required=True, type=Path, help="Path to SQLite warehouse file.")
    p_whoop.add_argument("--input", required=True, type=Path, help="WHOOP export directory, ZIP, or CSV.")
    p_whoop.add_argument(
        "--tier",
        default="whoop_csv_import",
        choices=VALID_SOURCE_TIERS,
        help="Provenance source tier (default: whoop_csv_import).",
    )

    p_bundle = sub.add_parser("ingest-bundle", help="Ingest Goose Phase 1A RawBundleExport.")
    p_bundle.add_argument("--db", required=True, type=Path, help="Path to SQLite warehouse file.")
    p_bundle.add_argument("--input", required=True, type=Path, help="RawBundleExport directory or ZIP.")
    p_bundle.add_argument(
        "--tier",
        default="goose_mg_live",
        choices=VALID_SOURCE_TIERS,
        help="Provenance source tier (default: goose_mg_live).",
    )

    p_audit = sub.add_parser("audit", help="Print provenance & raw bundle coverage audit.")
    p_audit.add_argument("--db", required=True, type=Path, help="Path to SQLite warehouse file.")

    args = parser.parse_args(argv)
    if args.cmd == "ingest-whoop":
        res = ingest_whoop_export(args.db, args.input, source_tier=args.tier)
        print(json.dumps(res, indent=2, sort_keys=True))
        return 0
    if args.cmd == "ingest-bundle":
        res = ingest_raw_bundle(args.db, args.input, source_tier=args.tier)
        print(json.dumps(res, indent=2, sort_keys=True))
        return 0
    if args.cmd == "audit":
        conn = connect_warehouse(args.db, readonly=True)
        try:
            res = raw_coverage_audit(conn)
        finally:
            conn.close()
        print(json.dumps(res, indent=2, sort_keys=True))
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())
