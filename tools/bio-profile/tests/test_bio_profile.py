#!/usr/bin/env python3
"""Comprehensive synthetic unittest suite for Goose Phase 5A bio-profile tools.

All test fixtures are strictly synthetic and generated dynamically inside TemporaryDirectory.
Zero personal data is ever read or written.
"""

from __future__ import annotations

import csv
import datetime as dt
import gzip
import hashlib
import io
import json
import math
import random
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from typing import Any, Dict, List, Tuple

TOOLS_DIR = Path(__file__).resolve().parent.parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import calibrate  # noqa: E402
import mcp_bridge  # noqa: E402
import warehouse  # noqa: E402


def _sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _pack_frames(frames: List[bytes]) -> bytes:
    buf = bytearray()
    buf.extend(struct.pack("<I", len(frames)))
    for fr in frames:
        buf.extend(struct.pack("<I", len(fr)))
        buf.extend(fr)
    return bytes(buf)


def generate_synthetic_whoop_export(
    out_dir: Path,
    n_days: int = 900,
    start_day: str = "2024-01-01",
    seed: int = 2026,
) -> Dict[str, Any]:
    """Generate a realistic multi-year synthetic WHOOP CSV export directory.

    Embeds known ground-truth signals for verification:
      - Multi-year HRV drift: ~ -12 ms/year from 2024 to 2026 accompanied by rising alcohol
        frequency, declining sleep duration, and shifting sailing vs strength mix.
      - Alcohol (intermittent): -20 ms acute HRV hit.
      - Magnesium Glycinate (intermittent): +5 ms acute HRV boost.
      - Calendar Confounded Dummy: NO throughout year 1, YES throughout year 3, ZERO true effect.
      - Rare Experimental Stack: only 4 YES nights -> LOW_N.
      - 6 Fever nights: +1.3 C skin temp spike and -35 ms HRV crash -> excluded from N-of-1.
    """
    rng = random.Random(seed)
    out_dir.mkdir(parents=True, exist_ok=True)
    base_date = dt.date.fromisoformat(start_day)

    cycles_rows: List[List[Any]] = []
    sleeps_rows: List[List[Any]] = []
    workouts_rows: List[List[Any]] = []
    journal_rows: List[List[Any]] = []

    fever_indices = {95, 240, 410, 560, 705, 815}
    rare_yes_indices = {300, 320, 340, 360}

    prior_ln_rmssd: List[float] = []
    prior_rhr: List[float] = []

    first_sailing_ts: int | None = None

    for i in range(n_days):
        wake_date = base_date + dt.timedelta(days=i)
        onset_date = wake_date - dt.timedelta(days=1)
        year_frac = i / 365.25

        # Secular drift: HRV drifts from 80 ms down by -12 ms/yr; RHR rises +2.2 bpm/yr
        base_hrv = 80.0 - 12.0 * year_frac
        base_rhr = 49.0 + 2.2 * year_frac
        base_sleep_min = 455.0 - 18.0 * year_frac
        base_sleep_eff = 92.0 - 1.5 * year_frac
        base_temp_c = 33.4 + rng.gauss(0.0, 0.12)

        # Alcohol probability rises across years (10% -> 28%)
        alc_prob = 0.10 + 0.08 * year_frac
        is_alcohol = 1 if rng.random() < alc_prob else 0
        # Intermittent magnesium ~30% of nights
        is_magnesium = 1 if rng.random() < 0.30 else 0
        # Calendar-confounded dummy: NO in first 365 days, YES after day 550 (zero true effect!)
        if i < 365:
            dummy_ans: int | None = 0
        elif i >= 550:
            dummy_ans = 1
        else:
            dummy_ans = None
        is_rare = 1 if i in rare_yes_indices else 0
        is_fever = i in fever_indices

        # Acute physiological effects
        noise_hrv = rng.gauss(0.0, 4.0)
        hrv = base_hrv + noise_hrv
        rhr = base_rhr + rng.gauss(0.0, 1.4)
        resp = 14.2 + rng.gauss(0.0, 0.35)
        skin_temp = base_temp_c

        if is_alcohol:
            hrv -= 20.0
            rhr += 3.5
            base_sleep_eff -= 3.0
        if is_magnesium:
            hrv += 5.0
            rhr -= 0.5
        if is_fever:
            skin_temp += 1.35
            hrv -= 35.0
            rhr += 8.0
            resp += 2.6

        hrv = max(18.0, round(hrv, 2))
        rhr = max(38.0, round(rhr, 1))
        resp = round(resp, 2)
        skin_temp = round(skin_temp, 2)

        asleep_min = max(240.0, round(base_sleep_min + rng.gauss(0.0, 22.0), 1))
        sleep_eff = max(65.0, min(99.0, round(base_sleep_eff + rng.gauss(0.0, 2.0), 1)))
        in_bed_min = round(asleep_min / (sleep_eff / 100.0), 1)
        awake_min = round(max(5.0, in_bed_min - asleep_min), 1)
        deep_min = round(asleep_min * 0.21 + (4.0 if is_magnesium else 0.0) - (12.0 if is_alcohol else 0.0), 1)
        rem_min = round(asleep_min * 0.24, 1)
        light_min = round(max(60.0, asleep_min - deep_min - rem_min), 1)
        sleep_need_min = 470.0
        sleep_perf = max(45.0, min(100.0, round(100.0 * asleep_min / sleep_need_min, 1)))
        sleep_debt = round(max(0.0, sleep_need_min - asleep_min), 1)
        sleep_cons = round(max(50.0, min(100.0, 82.0 + rng.gauss(0.0, 6.0))), 1)

        # Synthetic WHOOP Recovery score driven causally by trailing 60d ln-RMSSD + RHR + sleep_perf
        ln_h = math.log(hrv)
        if len(prior_ln_rmssd) >= 7:
            med_ln = sorted(prior_ln_rmssd[-60:])[len(prior_ln_rmssd[-60:]) // 2]
            med_r = sorted(prior_rhr[-60:])[len(prior_rhr[-60:]) // 2]
            z_h = (ln_h - med_ln) / 0.14
            z_r = -(rhr - med_r) / 2.2
            z_s = (sleep_perf - 85.0) / 14.0
            comp = 0.62 * z_h + 0.23 * z_r + 0.15 * z_s
            rec_raw = 100.0 / (1.0 + math.exp(-1.15 * (comp + 0.25))) + rng.gauss(0.0, 4.5)
        else:
            rec_raw = 65.0 + rng.gauss(0.0, 8.0)
        recovery = max(1.0, min(99.0, round(rec_raw, 1)))

        prior_ln_rmssd.append(ln_h)
        prior_rhr.append(rhr)

        # Synthetic workouts: Sailing (increasing slightly in year 2-3) & Weightlifting (higher in year 1)
        day_weighted_load = 0.0
        day_dur_min = 0.0
        day_avg_hr = rhr + 12.0 + rng.gauss(0.0, 3.0)
        day_max_hr = day_avg_hr + 30.0

        cycle_start_str = f"{onset_date.isoformat()} 22:30:00"
        cycle_end_str = f"{wake_date.isoformat()} 22:30:00"
        sleep_onset_str = f"{onset_date.isoformat()} 22:45:00"
        wake_onset_str = f"{wake_date.isoformat()} 06:30:00"

        # Decide workout(s)
        do_sail = (i % 10 == 3) or (year_frac > 1.2 and i % 10 == 7)
        do_strength = (i % 4 == 1) and not (year_frac > 1.6 and i % 8 == 5)
        do_run = (i % 7 == 0)

        w_list: List[Tuple[str, int, float, Tuple[float, float, float, float, float], float, float]] = []
        if do_sail:
            dur = round(140.0 + rng.uniform(-25.0, 45.0), 1)
            zones = (35.0, 38.0, 15.0, 9.0, 3.0)
            avg_h = round(122.0 + rng.gauss(0.0, 5.0), 1)
            max_h = round(166.0 + rng.gauss(0.0, 6.0), 1)
            w_list.append(("Sailing", 10, dur, zones, avg_h, max_h))
        if do_strength:
            dur = round(55.0 + rng.uniform(-10.0, 15.0), 1)
            zones = (30.0, 35.0, 22.0, 10.0, 3.0)
            avg_h = round(118.0 + rng.gauss(0.0, 5.0), 1)
            max_h = round(154.0 + rng.gauss(0.0, 5.0), 1)
            w_list.append(("Weightlifting", 17, dur, zones, avg_h, max_h))
        if do_run:
            dur = round(42.0 + rng.uniform(-8.0, 14.0), 1)
            zones = (10.0, 20.0, 35.0, 25.0, 10.0)
            avg_h = round(152.0 + rng.gauss(0.0, 5.0), 1)
            max_h = round(182.0 + rng.gauss(0.0, 4.0), 1)
            w_list.append(("Running", 8, dur, zones, avg_h, max_h))

        for act, start_hr_of_day, dur, zones, w_avg_hr, w_max_hr in w_list:
            w_start_dt = dt.datetime.combine(wake_date, dt.time(start_hr_of_day, 0, 0))
            w_end_dt = w_start_dt + dt.timedelta(minutes=dur)
            if act == "Sailing" and first_sailing_ts is None:
                first_sailing_ts = int(w_start_dt.replace(tzinfo=dt.timezone.utc).timestamp())
            z1, z2, z3, z4, z5 = zones
            w_load = dur * (1.0 * z1 + 2.0 * z2 + 3.5 * z3 + 5.5 * z4 + 8.0 * z5) / 100.0
            act_strain = max(
                1.0,
                min(20.8, round(2.5 + 2.6 * math.log1p(w_load) + 0.03 * (w_avg_hr - rhr) + rng.gauss(0.0, 0.4), 1)),
            )
            day_weighted_load += w_load
            day_dur_min += dur
            day_avg_hr = max(day_avg_hr, w_avg_hr)
            day_max_hr = max(day_max_hr, w_max_hr)
            workouts_rows.append(
                [
                    cycle_start_str,
                    cycle_end_str,
                    "UTC+00:00",
                    w_start_dt.strftime("%Y-%m-%d %H:%M:%S"),
                    w_end_dt.strftime("%Y-%m-%d %H:%M:%S"),
                    dur,
                    act,
                    act_strain,
                    round(dur * 7.5, 1),
                    w_max_hr,
                    w_avg_hr,
                    z1,
                    z2,
                    z3,
                    z4,
                    z5,
                    "true" if act in ("Sailing", "Running") else "false",
                    round(dur * 110.0, 1) if act in ("Sailing", "Running") else "",
                ]
            )

        # Day Strain on 0-21 nonlinear scale
        raw_strain = (
            3.8
            + 2.35 * math.log1p(day_weighted_load)
            + 0.12 * math.sqrt(day_dur_min)
            + 0.025 * max(0.0, day_avg_hr - rhr)
            + rng.gauss(0.0, 0.55)
        )
        day_strain = max(0.0, min(21.0, round(raw_strain, 1)))

        cycles_rows.append(
            [
                cycle_start_str,
                cycle_end_str,
                "UTC+00:00",
                recovery,
                rhr,
                hrv,
                skin_temp,
                round(97.5 + rng.gauss(0.0, 0.5), 1),
                day_strain,
                round(1900.0 + day_dur_min * 7.0, 1),
                round(day_max_hr, 1),
                round(day_avg_hr, 1),
                sleep_onset_str,
                wake_onset_str,
                sleep_perf,
                resp,
                asleep_min,
                in_bed_min,
                light_min,
                deep_min,
                rem_min,
                awake_min,
                sleep_need_min,
                sleep_debt,
                sleep_eff,
                sleep_cons,
            ]
        )

        sleeps_rows.append(
            [
                cycle_start_str,
                cycle_end_str,
                "UTC+00:00",
                sleep_onset_str,
                wake_onset_str,
                sleep_perf,
                resp,
                asleep_min,
                in_bed_min,
                light_min,
                deep_min,
                rem_min,
                awake_min,
                sleep_need_min,
                sleep_debt,
                sleep_eff,
                sleep_cons,
                "false",
            ]
        )

        # Journal entries (using real WHOOP "Answered yes" header)
        journal_rows.append([cycle_start_str, cycle_end_str, "UTC+00:00", "Have any alcoholic drinks?", "true" if is_alcohol else "false", ""])
        journal_rows.append([cycle_start_str, cycle_end_str, "UTC+00:00", "Magnesium Glycinate", "true" if is_magnesium else "false", ""])
        if dummy_ans is not None:
            journal_rows.append([cycle_start_str, cycle_end_str, "UTC+00:00", "Calendar Confounded Dummy", "true" if dummy_ans else "false", ""])
        journal_rows.append([cycle_start_str, cycle_end_str, "UTC+00:00", "Rare Experimental Stack", "true" if is_rare else "false", ""])

    # Write CSVs (cycles with UTF-8 BOM + mixed-case headers to verify BOM-safe & case-insensitive parsing)
    with open(out_dir / "physiological_cycles.csv", "w", encoding="utf-8-sig", newline="") as f:
        w = csv.writer(f)
        w.writerow(
            [
                "Cycle start time",
                "Cycle end time",
                "Cycle timezone",
                "Recovery score %",
                "Resting heart rate (bpm)",
                "Heart rate variability (ms)",
                "Skin temp (celsius)",
                "Blood oxygen %",
                "Day Strain",
                "Energy burned (cal)",
                "Max HR (bpm)",
                "Average HR (bpm)",
                "Sleep onset",
                "Wake onset",
                "Sleep performance %",
                "Respiratory rate (rpm)",
                "Asleep duration (min)",
                "In bed duration (min)",
                "Light sleep duration (min)",
                "Deep (SWS) duration (min)",
                "REM duration (min)",
                "Awake duration (min)",
                "Sleep need (min)",
                "Sleep debt (min)",
                "Sleep efficiency %",
                "Sleep consistency %",
            ]
        )
        w.writerows(cycles_rows)

    with open(out_dir / "sleeps.csv", "w", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(
            [
                "Cycle start time",
                "Cycle end time",
                "Cycle timezone",
                "Sleep onset",
                "Wake onset",
                "Sleep performance %",
                "Respiratory rate (rpm)",
                "Asleep duration (min)",
                "In bed duration (min)",
                "Light sleep duration (min)",
                "Deep (SWS) duration (min)",
                "REM duration (min)",
                "Awake duration (min)",
                "Sleep need (min)",
                "Sleep debt (min)",
                "Sleep efficiency %",
                "Sleep consistency %",
                "Nap",
            ]
        )
        w.writerows(sleeps_rows)

    with open(out_dir / "workouts.csv", "w", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(
            [
                "Cycle start time",
                "Cycle end time",
                "Cycle timezone",
                "Workout start time",
                "Workout end time",
                "Duration (min)",
                "Activity name",
                "Activity Strain",
                "Energy burned (cal)",
                "Max HR (bpm)",
                "Average HR (bpm)",
                "HR Zone 1 %",
                "HR Zone 2 %",
                "HR Zone 3 %",
                "HR Zone 4 %",
                "HR Zone 5 %",
                "GPS enabled",
                "Distance (meters)",
            ]
        )
        w.writerows(workouts_rows)

    with open(out_dir / "journal_entries.csv", "w", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(
            [
                "Cycle start time",
                "Cycle end time",
                "Cycle timezone",
                "Question text",
                "Answered yes",
                "Notes",
            ]
        )
        w.writerows(journal_rows)

    return {
        "cycles": len(cycles_rows),
        "sleeps": len(sleeps_rows),
        "workouts": len(workouts_rows),
        "journal_entries": len(journal_rows),
        "fever_count": len(fever_indices),
        "first_sailing_ts": first_sailing_ts,
    }


def generate_synthetic_raw_bundle(
    out_dir: Path,
    base_unix_s: int,
    session_id: str = "synth-session-001",
    device_id: str = "whoop-AA...55",
) -> Dict[str, Any]:
    """Generate a valid Goose Phase 1A RawBundleExport directory with SHA-256 verification."""
    out_dir.mkdir(parents=True, exist_ok=True)

    cols = [
        "unix_s", "iso_utc", "stream", "hr_bpm", "rr_ms", "grav_x", "grav_y", "grav_z",
        "step_counter", "ppg_bpm", "ppg_conf", "spo2_red", "spo2_ir", "skintemp_raw",
        "resp_raw", "band_sleep_state", "event_kind", "event_payload",
    ]
    schema_obj = {
        "format": "goose-raw-bundle-v1",
        "schema_version": 1,
        "columns": [{"name": c, "type": "string", "unit": "unit"} for c in cols],
    }
    schema_bytes = (json.dumps(schema_obj, indent=2, sort_keys=True) + "\n").encode("utf-8")

    # Build decoded.csv with HR (including two 8-second Z4-Z5 sailing bursts >= 152 bpm), RR, and skintemp
    csv_buf = io.StringIO()
    cw = csv.writer(csv_buf, lineterminator="\n")
    cw.writerow(cols)
    stream_counts = {
        "band_sleep_state": 0, "event": 0, "gravity": 0, "hr": 0, "ppghr": 0,
        "resp": 0, "rr": 0, "skintemp": 0, "spo2": 0, "steps": 0,
    }
    decoded_rows = 0
    for sec in range(40):
        ts = base_unix_s + sec
        iso = dt.datetime.fromtimestamp(ts, tz=dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        # Two bursts: sec 5..12 (8s at 164 bpm) and sec 25..32 (8s at 170 bpm)
        if 5 <= sec <= 12:
            bpm = 164
        elif 25 <= sec <= 32:
            bpm = 170
        else:
            bpm = 115
        cw.writerow([ts, iso, "hr", bpm, "", "", "", "", "", "", "", "", "", "", "", "", "", ""])
        stream_counts["hr"] += 1
        decoded_rows += 1

        rr = 820 + (45 if sec % 2 == 0 else -45)
        cw.writerow([ts, iso, "rr", "", rr, "", "", "", "", "", "", "", "", "", "", "", "", ""])
        stream_counts["rr"] += 1
        decoded_rows += 1

    cw.writerow([
        base_unix_s,
        dt.datetime.fromtimestamp(base_unix_s, tz=dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "skintemp", "", "", "", "", "", "", "", "", "", "", 3350, "", "", "", "",
    ])
    stream_counts["skintemp"] += 1
    decoded_rows += 1
    decoded_bytes = csv_buf.getvalue().encode("utf-8")

    # Synthetic raw frames + deterministic gzipped JSONL
    raw_frames = [bytes([0xAA, 0x08, idx, 0x10, 0x20, 0x30]) for idx in range(5)]
    jsonl_lines = [
        json.dumps(
            {
                "capturedAtMs": (base_unix_s + idx) * 1000,
                "sessionId": session_id,
                "characteristic": "fd4b0005-cce1-4033-93ce-002d5875f58a",
                "typeName": "historical_data",
                "crcOk": True,
                "offload": True,
                "size": len(fr),
                "parsed": {},
                "hex": fr.hex(),
            },
            sort_keys=True,
        )
        for idx, fr in enumerate(raw_frames)
    ]
    frames_gz_bytes = gzip.compress(("\n".join(jsonl_lines) + "\n").encode("utf-8"), mtime=0)
    raw_sha = _sha256_hex(_pack_frames(raw_frames))

    manifest_obj = {
        "batches": [
            {
                "batch_id": "batch-001",
                "byte_size": sum(len(fr) for fr in raw_frames),
                "captured_at": base_unix_s,
                "characteristic": "fd4b0005-cce1-4033-93ce-002d5875f58a",
                "clock_offset_ms": 12,
                "device_clock_ref": base_unix_s,
                "device_id": device_id,
                "end_ts": base_unix_s + 40,
                "family": "whoop5",
                "frame_count": len(raw_frames),
                "raw_sha256": raw_sha,
                "start_ts": base_unix_s,
                "synced_at": base_unix_s + 50,
                "wall_clock_ref": base_unix_s,
            }
        ],
        "counts": {
            "batches": 1,
            "decoded_rows": decoded_rows,
            "frames": len(raw_frames),
            "streams": stream_counts,
        },
        "device_id": device_id,
        "files": {
            "decoded.csv": {"byte_size": len(decoded_bytes), "sha256": _sha256_hex(decoded_bytes)},
            "frames.jsonl.gz": {"byte_size": len(frames_gz_bytes), "sha256": _sha256_hex(frames_gz_bytes)},
            "schema.json": {"byte_size": len(schema_bytes), "sha256": _sha256_hex(schema_bytes)},
        },
        "format": "goose-raw-bundle-v1",
        "schema_version": 1,
        "session_id": session_id,
    }
    manifest_bytes = (json.dumps(manifest_obj, indent=2, sort_keys=True) + "\n").encode("utf-8")

    (out_dir / "decoded.csv").write_bytes(decoded_bytes)
    (out_dir / "frames.jsonl.gz").write_bytes(frames_gz_bytes)
    (out_dir / "schema.json").write_bytes(schema_bytes)
    (out_dir / "manifest.json").write_bytes(manifest_bytes)

    return {
        "decoded_rows": decoded_rows,
        "frames": len(raw_frames),
        "manifest_sha256": _sha256_hex(manifest_bytes),
        "decoded_sha256": _sha256_hex(decoded_bytes),
    }


class BioProfileTestSuite(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls._tmpdir = tempfile.TemporaryDirectory()
        cls.tmp_path = Path(cls._tmpdir.name)
        cls.whoop_dir = cls.tmp_path / "whoop_export"
        cls.bundle_dir = cls.tmp_path / "raw_bundle"
        cls.db_path = cls.tmp_path / "warehouse.sqlite"

        cls.whoop_meta = generate_synthetic_whoop_export(cls.whoop_dir, n_days=900, start_day="2024-01-01")
        assert cls.whoop_meta["first_sailing_ts"] is not None
        cls.bundle_meta = generate_synthetic_raw_bundle(
            cls.bundle_dir, base_unix_s=cls.whoop_meta["first_sailing_ts"] + 60
        )

        # Ingest both WHOOP export and Goose RawBundleExport into shared test DB
        warehouse.ingest_whoop_export(cls.db_path, cls.whoop_dir, source_tier="whoop_csv_import")
        warehouse.ingest_raw_bundle(cls.db_path, cls.bundle_dir, source_tier="goose_mg_live")

    @classmethod
    def tearDownClass(cls) -> None:
        cls._tmpdir.cleanup()

    def test_01_idempotent_whoop_csv_zip_and_fahrenheit_conversion(self) -> None:
        """Re-ingesting the same WHOOP export never duplicates rows; ZIP & Fahrenheit CSV work."""
        db = self.tmp_path / "idempotent_whoop.sqlite"
        r1 = warehouse.ingest_whoop_export(db, self.whoop_dir, source_tier="whoop_csv_import")
        r2 = warehouse.ingest_whoop_export(db, self.whoop_dir, source_tier="whoop_csv_import")
        self.assertEqual(r1["source_hash"], r2["source_hash"])

        conn = warehouse.connect_warehouse(db, readonly=True)
        try:
            self.assertEqual(
                conn.execute("SELECT COUNT(*) FROM physiological_cycles").fetchone()[0],
                self.whoop_meta["cycles"],
            )
            self.assertEqual(
                conn.execute("SELECT COUNT(*) FROM sleeps").fetchone()[0],
                self.whoop_meta["sleeps"],
            )
            self.assertEqual(
                conn.execute("SELECT COUNT(*) FROM workouts").fetchone()[0],
                self.whoop_meta["workouts"],
            )
            self.assertEqual(
                conn.execute("SELECT COUNT(*) FROM journal_entries").fetchone()[0],
                self.whoop_meta["journal_entries"],
            )
            self.assertEqual(
                conn.execute("SELECT COUNT(*) FROM ingestion_runs").fetchone()[0],
                1,
            )
        finally:
            conn.close()

        # Verify ZIP ingestion + Fahrenheit skin temp conversion
        zip_path = self.tmp_path / "whoop_f.zip"
        f_csv = (
            "\ufeffCYCLE START TIME,Cycle end time,Cycle timezone,Recovery score %,Resting heart rate (bpm),"
            "Heart rate variability (ms),Skin temp (F),Day Strain,Wake onset\n"
            "2025-05-01 22:30:00,2025-05-02 22:30:00,UTC+00:00,78,50,72,92.3,12.4,2025-05-02 06:30:00\n"
        )
        with zipfile.ZipFile(zip_path, "w") as zf:
            zf.writestr("nested/physiological_cycles.csv", f_csv.encode("utf-8"))
        db_zip = self.tmp_path / "zip_test.sqlite"
        res_zip = warehouse.ingest_whoop_export(db_zip, zip_path, source_tier="synthetic")
        self.assertEqual(res_zip["source_kind"], "whoop_export_zip")
        conn = warehouse.connect_warehouse(db_zip, readonly=True)
        try:
            row = conn.execute(
                "SELECT day, skin_temp_c, day_strain, source_tier FROM physiological_cycles"
            ).fetchone()
            self.assertEqual(row["day"], "2025-05-02")
            self.assertAlmostEqual(row["skin_temp_c"], (92.3 - 32.0) * 5.0 / 9.0, places=3)
            self.assertAlmostEqual(row["day_strain"], 12.4, places=3)
            self.assertEqual(row["source_tier"], "synthetic")
        finally:
            conn.close()

    def test_02_raw_bundle_idempotency_and_sha256_tamper_rejection(self) -> None:
        """RawBundleExport verifies manifest SHA-256 digests and rejects tampered bundles."""
        db = self.tmp_path / "bundle_test.sqlite"
        b1 = warehouse.ingest_raw_bundle(db, self.bundle_dir, source_tier="goose_mg_live")
        b2 = warehouse.ingest_raw_bundle(db, self.bundle_dir, source_tier="goose_mg_live")
        self.assertEqual(b1["bundle_hash"], b2["bundle_hash"])
        self.assertEqual(b1["verified_sha256"]["decoded.csv"], self.bundle_meta["decoded_sha256"])

        conn = warehouse.connect_warehouse(db, readonly=True)
        try:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM raw_bundles").fetchone()[0], 1)
            self.assertEqual(
                conn.execute("SELECT COUNT(*) FROM raw_decoded_samples").fetchone()[0],
                self.bundle_meta["decoded_rows"],
            )
            audit = warehouse.raw_coverage_audit(conn)
            self.assertEqual(len(audit["raw_bundles"]), 1)
            self.assertEqual(audit["raw_bundles"][0]["sha256"]["decoded.csv"], self.bundle_meta["decoded_sha256"])
        finally:
            conn.close()

        # Tamper with decoded.csv -> must raise ValueError
        bad_dir = self.tmp_path / "tampered_bundle"
        generate_synthetic_raw_bundle(bad_dir, base_unix_s=1700000000)
        (bad_dir / "decoded.csv").write_bytes((bad_dir / "decoded.csv").read_bytes() + b"\n")
        with self.assertRaises(ValueError):
            warehouse.ingest_raw_bundle(db, bad_dir, source_tier="goose_mg_live")

        # Tamper with batch raw_sha256 in manifest -> must raise ValueError
        bad_batch_dir = self.tmp_path / "tampered_batch_bundle"
        generate_synthetic_raw_bundle(bad_batch_dir, base_unix_s=1700001000)
        manifest = json.loads((bad_batch_dir / "manifest.json").read_text(encoding="utf-8"))
        manifest["batches"][0]["raw_sha256"] = "0" * 64
        (bad_batch_dir / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
        with self.assertRaises(ValueError):
            warehouse.ingest_raw_bundle(db, bad_batch_dir, source_tier="goose_mg_live")

    def test_03_strict_chronological_holdout_and_zero_future_leakage(self) -> None:
        """Perturbing future nights (> T) must not alter causal baselines/features for nights <= T."""
        conn = warehouse.connect_warehouse(self.db_path, readonly=True)
        try:
            cycles = warehouse.load_merged_cycles(conn, source_tier="whoop_csv_import")
            workouts = [
                dict(r)
                for r in conn.execute(
                    "SELECT * FROM workouts WHERE source_tier = 'whoop_csv_import' ORDER BY workout_start_ts ASC"
                )
            ]
        finally:
            conn.close()

        # Causal zero-leakage invariance test
        cutoff_idx = 300
        orig_feats = calibrate.build_causal_recovery_features(cycles)
        perturbed = [dict(c) for c in cycles]
        for j in range(cutoff_idx + 1, len(perturbed)):
            perturbed[j]["hrv_rmssd_ms"] = 250.0
            perturbed[j]["resting_hr_bpm"] = 30.0
            perturbed[j]["recovery_score_pct"] = 99.0
        pert_feats = calibrate.build_causal_recovery_features(perturbed)
        for i in range(cutoff_idx + 1):
            self.assertEqual(orig_feats[i], pert_feats[i], f"Future leakage detected at day index {i}")

        # T-REC-01 strict chronological holdout evaluation
        rec = calibrate.evaluate_recovery_backtest(cycles, train_fraction=0.70)
        self.assertEqual(rec["test_id"], "T-REC-01")
        self.assertTrue(rec["split"]["strict_temporal_separation"])
        self.assertLess(rec["split"]["train_range"][1], rec["split"]["holdout_range"][0])
        self.assertGreater(rec["holdout_metrics"]["spearman_rho"], 0.75)
        self.assertLess(rec["holdout_metrics"]["rmse"], 12.0)
        self.assertGreater(rec["holdout_metrics"]["band_agreement"]["exact_agreement_pct"], 65.0)
        self.assertIsNotNone(rec["holdout_metrics"]["bland_altman"]["loa_lower"])
        self.assertIsNotNone(rec["holdout_metrics"]["bland_altman"]["loa_upper"])

        # T-STR-01 strict chronological holdout Strain calibration
        st = calibrate.evaluate_strain_calibration(cycles, workouts, train_fraction=0.70)
        self.assertEqual(st["test_id"], "T-STR-01")
        self.assertTrue(st["split"]["strict_temporal_separation"])
        self.assertLess(st["split"]["train_range"][1], st["split"]["holdout_range"][0])
        self.assertGreater(st["holdout_metrics"]["spearman_rho"], 0.78)
        self.assertLess(st["holdout_metrics"]["rmse"], 1.5)
        self.assertIn("log_zone_load", st["calibration_curve"]["coefficients"])

    def test_04_drift_decomposition_recovers_synthetic_multiyear_trend(self) -> None:
        """T-DRIFT-01 recovers embedded ~ -12 ms/yr HRV slope and emits E-ID & non-causal H-IDs."""
        conn = warehouse.connect_warehouse(self.db_path, readonly=True)
        try:
            report = calibrate.run_full_calibration(conn, source_tier="whoop_csv_import")
        finally:
            conn.close()

        drift = report["T-DRIFT-01"]
        self.assertEqual(drift["status"], "COMPLETE")
        slope = drift["overall_trend"]["hrv_slope_ms_per_year"]
        self.assertIsNotNone(slope)
        # Embedded drift is -12 ms/yr plus rising alcohol frequency (~ -15.5 ms/yr total)
        self.assertLess(slope, -9.0)
        self.assertGreater(slope, -22.0)
        self.assertGreaterEqual(len(drift["yearly"]), 3)
        self.assertGreaterEqual(len(drift["quarterly"]), 9)

        # Verify Weaponized-Curiosity E-IDs and observational-only H-IDs
        e_ids = [e["id"] for e in drift["evidence"]]
        h_ids = [h["id"] for h in drift["hypotheses"]]
        self.assertIn("E-DRIFT-01", e_ids)
        self.assertIn("H-DRIFT-01", h_ids)
        for h in drift["hypotheses"]:
            self.assertTrue(h["observational_only"])
            self.assertIn("caveat", h)
            self.assertIn("falsification_test", h)

    def test_05_detrended_nof1_recovers_alcohol_and_magnesium_neutralizes_dummy(self) -> None:
        """T-NOF1-01 recovers -20 ms alcohol, +5 ms magnesium, neutralizes calendar dummy, flags LOW_N."""
        conn = warehouse.connect_warehouse(self.db_path, readonly=True)
        try:
            report = calibrate.run_full_calibration(conn, source_tier="whoop_csv_import", min_n=10, seed=42)
        finally:
            conn.close()

        nof1 = report["T-NOF1-01"]
        self.assertGreaterEqual(nof1["fever_nights_excluded"], self.whoop_meta["fever_count"])
        by_q = {item["question"]: item for item in nof1["leaderboard"]}

        # Alcohol: -20 ms true hit -> NEGATIVE-
        alc = by_q["Have any alcoholic drinks?"]
        self.assertEqual(alc["status"], "NEGATIVE-")
        self.assertLess(alc["ci_upper_95"], 0.0)
        self.assertGreater(alc["point_estimate"], -25.0)
        self.assertLess(alc["point_estimate"], -15.0)

        # Magnesium: +5 ms true boost -> CONFIRMED+
        mag = by_q["Magnesium Glycinate"]
        self.assertEqual(mag["status"], "CONFIRMED+")
        self.assertGreater(mag["ci_lower_95"], 0.0)
        self.assertGreater(mag["point_estimate"], 3.0)
        self.assertLess(mag["point_estimate"], 8.0)

        # Calendar-confounded dummy: huge negative raw naive delta, neutralized to NEUTRAL after 30d detrending!
        dummy = by_q["Calendar Confounded Dummy"]
        self.assertLess(dummy["raw_naive_delta"], -15.0)
        self.assertEqual(dummy["status"], "NEUTRAL")
        self.assertLess(abs(dummy["point_estimate"]), 3.0)

        # Rare item (n_yes = 4 < 10) -> LOW_N
        rare = by_q["Rare Experimental Stack"]
        self.assertEqual(rare["status"], "LOW_N")

    def test_06_calibrate_cli_json_and_markdown_formats(self) -> None:
        """calibrate.py CLI outputs valid JSON and clean Markdown reports."""
        p_json = subprocess.run(
            [sys.executable, str(TOOLS_DIR / "calibrate.py"), "--db", str(self.db_path), "--format", "json"],
            capture_output=True,
            text=True,
            check=True,
        )
        parsed = json.loads(p_json.stdout)
        for key in ("T-REC-01", "T-STR-01", "T-DRIFT-01", "T-NOF1-01"):
            self.assertIn(key, parsed)

        p_md = subprocess.run(
            [sys.executable, str(TOOLS_DIR / "calibrate.py"), "--db", str(self.db_path), "--format", "md"],
            capture_output=True,
            text=True,
            check=True,
        )
        self.assertIn("## T-REC-01", p_md.stdout)
        self.assertIn("## T-STR-01", p_md.stdout)
        self.assertIn("## T-DRIFT-01", p_md.stdout)
        self.assertIn("## T-NOF1-01", p_md.stdout)

    def test_07_mcp_bridge_end_to_end_stdio_all_6_tools(self) -> None:
        """End-to-end JSON-RPC 2.0 MCP stdio test over subprocess pipes for all 6 tools."""
        requests = [
            {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {"protocolVersion": "2024-11-05", "clientInfo": {"name": "unittest", "version": "1.0"}},
            },
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
            {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "bio_snapshot", "arguments": {}}},
            {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {"name": "drift_decomposition", "arguments": {}}},
            {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": "nof1_leaderboard", "arguments": {"metric": "hrv_rmssd_ms"}}},
            {"jsonrpc": "2.0", "id": 6, "method": "tools/call", "params": {"name": "sailing_telemetry_summary", "arguments": {}}},
            {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": "calibration_report", "arguments": {"train_fraction": 0.7}}},
            {"jsonrpc": "2.0", "id": 8, "method": "tools/call", "params": {"name": "raw_coverage_audit", "arguments": {}}},
        ]
        stdin_payload = "\n".join(json.dumps(r) for r in requests) + "\n"

        proc = subprocess.run(
            [sys.executable, str(TOOLS_DIR / "mcp_bridge.py"), "--db", str(self.db_path)],
            input=stdin_payload,
            capture_output=True,
            text=True,
            check=True,
        )
        lines = [ln for ln in proc.stdout.splitlines() if ln.strip()]
        # 8 responses (notification id=None produces no response)
        self.assertEqual(len(lines), 8, f"Unexpected stderr: {proc.stderr}")
        responses = {json.loads(ln)["id"]: json.loads(ln) for ln in lines}

        # 1. initialize
        init_res = responses[1]["result"]
        self.assertEqual(init_res["serverInfo"]["name"], "goose-bio-profile")
        self.assertEqual(init_res["protocolVersion"], "2024-11-05")

        # 2. tools/list
        tools = responses[2]["result"]["tools"]
        tool_names = [t["name"] for t in tools]
        expected_tools = [
            "bio_snapshot",
            "drift_decomposition",
            "nof1_leaderboard",
            "sailing_telemetry_summary",
            "calibration_report",
            "raw_coverage_audit",
        ]
        self.assertEqual(tool_names, expected_tools)

        # 3. bio_snapshot
        snap = responses[3]["result"]["structuredContent"]
        self.assertEqual(snap["status"], "OK")
        self.assertEqual(snap["coverage"]["cycles"], 900)
        for win in ("trailing_7d", "trailing_30d", "trailing_90d", "all_time"):
            self.assertIn(win, snap["windows"])

        # 4. drift_decomposition
        drift = responses[4]["result"]["structuredContent"]
        self.assertEqual(drift["test_id"], "T-DRIFT-01")
        self.assertGreaterEqual(len(drift["hypotheses"]), 4)

        # 5. nof1_leaderboard
        nof1 = responses[5]["result"]["structuredContent"]
        self.assertIn("Magnesium Glycinate", nof1["summary"]["confirmed_positive"])
        self.assertIn("Have any alcoholic drinks?", nof1["summary"]["negative"])

        # 6. sailing_telemetry_summary (including 2 raw 1Hz HR bursts from RawBundleExport)
        sail = responses[6]["result"]["structuredContent"]
        self.assertGreater(sail["sailing"]["session_count"], 50)
        self.assertGreater(sail["strength_comparison"]["session_count"], 100)
        self.assertEqual(sail["sailing"]["raw_1hz_burst_events"], 2)
        self.assertIn("zone_4_min", sail["sailing"]["hr_zone_minutes"])

        # 7. calibration_report
        cal = responses[7]["result"]["structuredContent"]
        self.assertIn("T-REC-01", cal)
        self.assertIn("T-STR-01", cal)

        # 8. raw_coverage_audit
        audit = responses[8]["result"]["structuredContent"]
        self.assertEqual(audit["tiers"]["whoop_csv_import"]["physiological_cycles"]["count"], 900)
        self.assertEqual(audit["tiers"]["goose_mg_live"]["raw_decoded_samples"]["count"], self.bundle_meta["decoded_rows"])
        self.assertEqual(len(audit["raw_bundles"]), 1)
        self.assertEqual(audit["raw_bundles"][0]["sha256"]["decoded.csv"], self.bundle_meta["decoded_sha256"])


if __name__ == "__main__":
    unittest.main()
