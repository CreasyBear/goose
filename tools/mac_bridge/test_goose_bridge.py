"""Synthetic verification suite M01-M12 for tools/mac_bridge/goose_bridge.py (W6.4, #1).

100% dynamically generated fixtures inside tempfile.TemporaryDirectory() asserted
outside REPO_ROOT. Zero binary/zip/sqlite/csv fixtures committed to git.
"""

from __future__ import annotations

import ast
import hashlib
import io
import json
import os
import re
import shutil
import socket
import sqlite3
import stat
import struct
import subprocess
import sys
import tempfile
import tomllib
import types
import unittest
import warnings
import zipfile
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Tuple
from unittest import mock

from tools.mac_bridge import goose_bridge as gb

DATE_RE = re.compile(r"\b\d{4}-\d{2}-\d{2}\b")

# Hostile canary tokens for M07 privacy/redaction verification.
PATH_CANARY = "CANARY_ARCHIVE_PATH_7919"
ID_CANARY = "CANARY_DEVICE_ID_4821"
NOTE_CANARY = "CANARY_SECRET_NOTE_9031"
QUESTION_CANARY = "CANARY_JOURNAL_Q_6143"
MAC_CANARY = "AA:BB:CC:DD:EE:FF"
SERIAL_CANARY = "4A12345678"


# ---------------------------------------------------------------------------
# Deterministic synthetic fixture builders (§4.1)
# ---------------------------------------------------------------------------


def build_core_db(
    path: Path,
    *,
    wal_header: bool = True,
    with_migrations: bool = True,
    migration_id: str = "v92-ts-source",
    devices: Sequence[Tuple[str, Optional[str], Optional[str]]] = (),
    daily_rows: Sequence[Dict[str, Any]] = (),
    metric_rows: Sequence[Tuple[str, str, str, float]] = (),
    sleep_rows: Sequence[Dict[str, Any]] = (),
    workout_rows: Sequence[Dict[str, Any]] = (),
    journal_rows: Sequence[Dict[str, Any]] = (),
    hr_rows: Sequence[Tuple[str, int, int, str, Optional[int]]] = (),
    hr_alt_rows: Sequence[Tuple[str, int, str, int, Optional[int]]] = (),
    rr_rows: Sequence[Tuple[str, int, int, int, str, Optional[int]]] = (),
    host_state: Sequence[Tuple[str, str]] = (),
) -> None:
    conn = sqlite3.connect(str(path))
    try:
        if with_migrations:
            conn.execute("CREATE TABLE grdb_migrations (identifier TEXT NOT NULL PRIMARY KEY)")
            conn.execute("INSERT INTO grdb_migrations (identifier) VALUES (?)", (migration_id,))
        conn.execute(
            "CREATE TABLE device (id TEXT PRIMARY KEY, mac TEXT, name TEXT, firstSeen INTEGER, lastSeen INTEGER)"
        )
        conn.execute(
            """
            CREATE TABLE dailyMetric (
                deviceId TEXT NOT NULL, day TEXT NOT NULL,
                totalSleepMin REAL, efficiency REAL, deepMin REAL, remMin REAL, lightMin REAL,
                disturbances INTEGER, restingHr INTEGER, avgHrv REAL, recovery REAL, strain REAL,
                exerciseCount INTEGER, spo2Pct REAL, skinTempDevC REAL, respRateBpm REAL,
                steps INTEGER, activeKcalEst REAL,
                PRIMARY KEY (deviceId, day)
            )
            """
        )
        conn.execute(
            """
            CREATE TABLE metricSeries (
                deviceId TEXT NOT NULL, day TEXT NOT NULL, key TEXT NOT NULL, value REAL NOT NULL,
                PRIMARY KEY (deviceId, day, key)
            )
            """
        )
        conn.execute(
            """
            CREATE TABLE sleepSession (
                deviceId TEXT NOT NULL, startTs INTEGER NOT NULL, endTs INTEGER NOT NULL,
                efficiency REAL, restingHr INTEGER, avgHrv REAL, stagesJSON TEXT,
                userEdited INTEGER NOT NULL DEFAULT 0, stagingSparse INTEGER,
                PRIMARY KEY (deviceId, startTs)
            )
            """
        )
        conn.execute(
            """
            CREATE TABLE workout (
                deviceId TEXT NOT NULL, startTs INTEGER NOT NULL, endTs INTEGER NOT NULL,
                sport TEXT NOT NULL, source TEXT NOT NULL, durationS REAL, energyKcal REAL,
                avgHr INTEGER, maxHr INTEGER, strain REAL, distanceM REAL, notes TEXT, steps INTEGER,
                PRIMARY KEY (deviceId, startTs, sport)
            )
            """
        )
        conn.execute(
            """
            CREATE TABLE journal (
                deviceId TEXT NOT NULL, day TEXT NOT NULL, question TEXT NOT NULL,
                answeredYes INTEGER NOT NULL, notes TEXT, numericValue REAL,
                PRIMARY KEY (deviceId, day, question)
            )
            """
        )
        conn.execute(
            """
            CREATE TABLE hrSample (
                deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL,
                synced INTEGER NOT NULL DEFAULT 0, ts_source TEXT NOT NULL DEFAULT 'unknown-legacy',
                recv_ms INTEGER, PRIMARY KEY (deviceId, ts)
            )
            """
        )
        conn.execute(
            """
            CREATE TABLE hrSampleAlt (
                deviceId TEXT NOT NULL, ts INTEGER NOT NULL, ts_source TEXT NOT NULL,
                bpm INTEGER NOT NULL, recv_ms INTEGER, PRIMARY KEY (deviceId, ts, ts_source)
            )
            """
        )
        conn.execute(
            """
            CREATE TABLE rrInterval (
                deviceId TEXT NOT NULL, ts INTEGER NOT NULL, rrMs INTEGER NOT NULL,
                seq INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0,
                ts_source TEXT NOT NULL DEFAULT 'unknown-legacy', recv_ms INTEGER,
                PRIMARY KEY (deviceId, ts, rrMs, seq)
            )
            """
        )
        conn.execute("CREATE TABLE coreHostState (key TEXT PRIMARY KEY, value TEXT NOT NULL)")

        for dev_id, mac, name in devices:
            conn.execute(
                "INSERT INTO device (id, mac, name, firstSeen, lastSeen) VALUES (?, ?, ?, 1000, 2000)",
                (dev_id, mac, name),
            )
        for r in daily_rows:
            conn.execute(
                """
                INSERT INTO dailyMetric (
                    deviceId, day, totalSleepMin, efficiency, deepMin, remMin, lightMin,
                    restingHr, avgHrv, recovery, strain
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    r["deviceId"],
                    r["day"],
                    r.get("totalSleepMin"),
                    r.get("efficiency"),
                    r.get("deepMin"),
                    r.get("remMin"),
                    r.get("lightMin"),
                    r.get("restingHr"),
                    r.get("avgHrv"),
                    r.get("recovery"),
                    r.get("strain"),
                ),
            )
        conn.executemany("INSERT INTO metricSeries VALUES (?, ?, ?, ?)", metric_rows)
        for s in sleep_rows:
            conn.execute(
                """
                INSERT INTO sleepSession (
                    deviceId, startTs, endTs, efficiency, restingHr, avgHrv, stagesJSON, userEdited, stagingSparse
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    s["deviceId"],
                    s["startTs"],
                    s["endTs"],
                    s.get("efficiency"),
                    s.get("restingHr"),
                    s.get("avgHrv"),
                    s.get("stagesJSON"),
                    int(s.get("userEdited", 0)),
                    s.get("stagingSparse"),
                ),
            )
        for w in workout_rows:
            conn.execute(
                """
                INSERT INTO workout (
                    deviceId, startTs, endTs, sport, source, durationS, energyKcal,
                    avgHr, maxHr, strain, distanceM, notes, steps
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    w["deviceId"],
                    w["startTs"],
                    w["endTs"],
                    w["sport"],
                    w.get("source", "goose"),
                    w.get("durationS", 1800.0),
                    w.get("energyKcal", 300.0),
                    w.get("avgHr", 140),
                    w.get("maxHr", 168),
                    w.get("strain", 11.2),
                    w.get("distanceM", 5000.0),
                    w.get("notes"),
                    w.get("steps", 4000),
                ),
            )
        for j in journal_rows:
            conn.execute(
                "INSERT INTO journal (deviceId, day, question, answeredYes, notes, numericValue) VALUES (?, ?, ?, ?, ?, ?)",
                (
                    j["deviceId"],
                    j["day"],
                    j["question"],
                    int(j.get("answeredYes", 1)),
                    j.get("notes"),
                    j.get("numericValue"),
                ),
            )
        conn.executemany(
            "INSERT INTO hrSample (deviceId, ts, bpm, synced, ts_source, recv_ms) VALUES (?, ?, ?, 0, ?, ?)",
            hr_rows,
        )
        conn.executemany(
            "INSERT INTO hrSampleAlt (deviceId, ts, ts_source, bpm, recv_ms) VALUES (?, ?, ?, ?, ?)",
            hr_alt_rows,
        )
        conn.executemany(
            "INSERT INTO rrInterval (deviceId, ts, rrMs, seq, synced, ts_source, recv_ms) VALUES (?, ?, ?, ?, 0, ?, ?)",
            rr_rows,
        )
        conn.executemany("INSERT INTO coreHostState (key, value) VALUES (?, ?)", host_state)
        conn.commit()
        if wal_header:
            conn.execute("PRAGMA journal_mode = WAL;")
            conn.execute("PRAGMA wal_checkpoint(TRUNCATE);")
            conn.commit()
    finally:
        conn.close()
    if wal_header:
        for suf in gb.SIDECAR_SUFFIXES:
            sp = Path(str(path) + suf)
            if sp.exists():
                sp.unlink()


def build_biohack_db(
    path: Path,
    *,
    trials: Sequence[Tuple[str, int, Dict[str, Any]]] = (),
    evidence: Sequence[Tuple[str, int, Dict[str, Any]]] = (),
    doses: Sequence[Tuple[str, int, Dict[str, Any]]] = (),
    metabolic: Sequence[Tuple[str, Dict[str, Any]]] = (),
) -> None:
    conn = sqlite3.connect(str(path))
    try:
        conn.execute("PRAGMA user_version = 1;")
        conn.execute("CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        conn.execute("CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        conn.execute("CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        conn.execute("CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        conn.execute("CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        conn.execute("CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        conn.execute("CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
        for tid, updated_at, payload in trials:
            conn.execute("INSERT INTO trials VALUES (?, ?, ?)", (tid, updated_at, json.dumps(payload)))
        for eid, audited_at, payload in evidence:
            conn.execute("INSERT INTO evidence_ledger VALUES (?, ?, ?)", (eid, audited_at, json.dumps(payload)))
        for did, taken_at, payload in doses:
            conn.execute("INSERT INTO dose_logs VALUES (?, ?, ?)", (did, taken_at, json.dumps(payload)))
        for mday, payload in metabolic:
            conn.execute("INSERT INTO metabolic_logs VALUES (?, ?)", (mday, json.dumps(payload)))
        conn.commit()
    finally:
        conn.close()


def build_link_ledger_db(path: Path) -> None:
    conn = sqlite3.connect(str(path))
    try:
        conn.execute("PRAGMA user_version = 5;")
        conn.execute(
            "CREATE TABLE linkLedger (linkId TEXT PRIMARY KEY NOT NULL, startedAtMs INTEGER NOT NULL, "
            "redactedDeviceId TEXT NOT NULL, hardwareFamily TEXT NOT NULL, bondState TEXT NOT NULL, "
            "streamArmJson TEXT NOT NULL DEFAULT '{}')"
        )
        conn.execute(
            "CREATE TABLE firmwareCapability (deviceKey TEXT NOT NULL, fwSource TEXT NOT NULL, "
            "firmwareVersion TEXT NOT NULL, PRIMARY KEY (deviceKey, fwSource, firmwareVersion))"
        )
        conn.execute(
            "INSERT INTO linkLedger VALUES ('l1', 1768000000000, 'whoop-redacted', 'whoop5', 'bonded', '{}')"
        )
        conn.commit()
    finally:
        conn.close()


def build_noopbak(
    path: Path,
    core_db: Optional[Path],
    *,
    biohack_db: Optional[Path] = None,
    ledger_db: Optional[Path] = None,
    manifest: Optional[Dict[str, Any]] = None,
    settings: Optional[Dict[str, Any]] = None,
    extra_entries: Sequence[Tuple[Any, bytes]] = (),
    include_manifest: bool = True,
) -> None:
    if manifest is None:
        manifest = {
            "appVersion": "2.1.0",
            "appBuild": "210",
            "platform": "android",
            "schemaVersion": 26,
            "exportedAt": 1_768_000_000_000,
        }
    with zipfile.ZipFile(str(path), "w", compression=zipfile.ZIP_DEFLATED) as zf:
        if core_db is not None:
            zf.write(str(core_db), gb.NOOPBAK_CORE_ENTRY)
        if biohack_db is not None:
            zf.write(str(biohack_db), "goose_biohack.sqlite")
        if ledger_db is not None:
            zf.write(str(ledger_db), "noop_link_ledger.db")
        if include_manifest:
            zf.writestr(gb.NOOPBAK_MANIFEST_ENTRY, json.dumps(manifest, sort_keys=True))
        if settings is not None:
            zf.writestr("settings.json", json.dumps(settings, sort_keys=True))
        for entry, payload in extra_entries:
            zf.writestr(entry, payload)


_UNSET: Any = object()


def build_acquisition_zip(
    path: Path,
    *,
    from_s: int = 1_768_000_000,
    rows: Sequence[Tuple[int, str, Optional[int], Optional[int], str, Optional[int]]] = (),
    ledger_records: Optional[List[Dict[str, Any]]] = None,
    ledger_raw_override: Optional[bytes] = None,
    offload: Optional[Dict[str, Any]] = None,
    app_version: str = "2.1.0",
    schema_version: Any = 1,
    coverage: Any = None,
    unexported_pruned_count: Any = _UNSET,
    manifest_override: Optional[Callable[[Dict[str, Any]], Dict[str, Any]]] = None,
    manifest_raw_override: Optional[bytes] = None,
    mutate_after_manifest: Optional[Dict[str, bytes]] = None,
    extra_entries: Sequence[Tuple[Any, bytes]] = (),
) -> Dict[str, Any]:
    to_s = from_s + 86_400
    csv_lines = [",".join(gb.ACQ_CSV_HEADER)]
    counts = {"hr": 0, "hr_alt": 0, "rr": 0}
    ts_counts: Dict[str, Dict[str, int]] = {"hr": {}, "hr_alt": {}, "rr": {}}
    for ts, stream, hr_bpm, rr_ms, ts_source, recv_ms in rows:
        counts[stream] = counts.get(stream, 0) + 1
        ts_counts.setdefault(stream, {})[ts_source] = ts_counts.setdefault(stream, {}).get(ts_source, 0) + 1
        iso_utc = f"2026-01-10T00:00:00Z"
        csv_lines.append(
            f"{ts},{iso_utc},{stream},{'' if hr_bpm is None else hr_bpm},"
            f"{'' if rr_ms is None else rr_ms},{ts_source},{'' if recv_ms is None else recv_ms}"
        )
    csv_bytes = ("\n".join(csv_lines) + "\n").encode("utf-8")

    if ledger_records is None:
        ledger_records = [
            {
                "link_id": "link-1",
                "started_at_ms": from_s * 1000,
                "ended_at_ms": (from_s + 300) * 1000,
                "redacted_device_id": "whoop-redacted",
                "hardware_family": "whoop5",
                "bond_state": "bonded",
                "fw_source": "hello",
                "firmware_version": "50.1.2.3",
                "history_served": True,
                "history_records": 120,
                "gap_count": 0,
                "hello_state": "decoded",
                "dis_state": "ok",
                "variant": "mg",
            }
        ]
    ledger_bytes = (
        ledger_raw_override
        if ledger_raw_override is not None
        else (
            json.dumps(
                {
                    "format": gb.LINK_LEDGER_FORMAT_ID,
                    "schema_version": 2,
                    "record_count": len(ledger_records),
                    "records": ledger_records,
                },
                sort_keys=True,
            )
            + "\n"
        ).encode("utf-8")
    )

    schema_bytes = (
        json.dumps(
            {
                "schema_version": 1,
                "csv_file": "hr_rr_24h.csv",
                "vocabulary": "open-mhealth",
                "columns": [{"name": c} for c in gb.ACQ_CSV_HEADER],
            },
            sort_keys=True,
        )
        + "\n"
    ).encode("utf-8")

    files_map: Dict[str, bytes] = {
        "hr_rr_24h.csv": csv_bytes,
        "ledger.json": ledger_bytes,
        "schema.json": schema_bytes,
    }
    if offload is not None:
        files_map["offload_ledger.json"] = (json.dumps(offload, sort_keys=True) + "\n").encode("utf-8")

    manifest: Dict[str, Any] = {
        "app_version": app_version,
        "counts": counts,
        "coverage": coverage,
        "files": {
            k: {"bytes": len(v), "sha256": hashlib.sha256(v).hexdigest()}
            for k, v in files_map.items()
        },
        "format": gb.ACQ_FORMAT_ID,
        "ledger_formats": {
            "ledger.json": gb.LINK_LEDGER_FORMAT_ID,
            "offload_ledger.json": gb.OFFLOAD_LEDGER_FORMAT_ID if offload is not None else None,
        },
        "redaction": {
            "leak_classes": ["colon_mac", "hyphen_mac", "whoop_serial", "bare_whoop_serial"],
            "result": "clean",
            "scanner": "link-ledger-redactor",
        },
        "schema_version": schema_version,
        "ts_source_counts": ts_counts,
        "window": {"from_unix_s": from_s, "to_unix_s": to_s},
    }
    if unexported_pruned_count is not _UNSET:
        manifest["unexported_pruned_count"] = unexported_pruned_count
    if manifest_override is not None:
        manifest = manifest_override(manifest)

    m_bytes = (
        manifest_raw_override
        if manifest_raw_override is not None
        else (json.dumps(manifest, sort_keys=True) + "\n").encode("utf-8")
    )

    if mutate_after_manifest:
        for k, v in mutate_after_manifest.items():
            files_map[k] = v

    with zipfile.ZipFile(str(path), "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, data in files_map.items():
            zf.writestr(name, data)
        zf.writestr("manifest.json", m_bytes)
        for entry, payload in extra_entries:
            zf.writestr(entry, payload)
    return manifest


def run_cli(argv: Sequence[str]) -> Tuple[int, str, str]:
    out = io.StringIO()
    err = io.StringIO()
    with redirect_stdout(out), redirect_stderr(err):
        try:
            rc = gb.main(list(argv))
        except SystemExit as exc:
            rc = int(exc.code) if isinstance(exc.code, int) else 2
    return rc, out.getvalue(), err.getvalue()


def _make_executable_stub(path: Path) -> Path:
    path.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    os.chmod(str(path), 0o700)
    return path


def _sample_trial_payload(
    trial_id: str,
    state: str,
    *,
    hypothesis: str = "Magnesium increases HRV",
    notes: str = "synthetic trial note",
) -> Dict[str, Any]:
    return {
        "protocol": {
            "trialId": trial_id,
            "hypothesisId": f"H-{trial_id}",
            "hypothesisStatement": hypothesis,
            "competingHypothesis": "No change",
            "compound": "Mg L-Threonate",
            "doseMg": 144.0,
            "timingRule": "45m pre-bed",
            "primaryMetric": "HRV",
            "expectedDirection": "INCREASE",
            "baselineDaysRequired": 7,
            "activeDaysRequired": 14,
            "washoutDays": 7,
            "minAdherencePct": 80.0,
            "maxConfounderOverlapPct": 25.0,
            "frozenAtEpochSec": 1_768_000_000,
            "notes": notes,
            "crossoverBlocks": 1,
        },
        "state": state,
        "baselineObservations": [
            {"date": "2026-01-01", "metricValue": 60.0, "doseTaken": False, "confounders": []},
            {"date": "2026-01-02", "metricValue": 62.0, "doseTaken": False, "confounders": ["ALCOHOL"]},
        ],
        "activeObservations": [
            {"date": "2026-01-10", "metricValue": 68.0, "doseTaken": True, "confounders": []},
        ],
        "washoutObservations": [
            {"date": "2026-01-25", "metricValue": 63.0, "confounders": []},
        ],
        "washoutBreachCount": 1,
        "transitions": [],
    }


# ---------------------------------------------------------------------------
# Verification Suite M01 - M12
# ---------------------------------------------------------------------------


class GooseBridgeSuiteTest(unittest.TestCase):
    def setUp(self) -> None:
        self._td = tempfile.TemporaryDirectory(prefix="goose-w64-test-")
        self.root = Path(self._td.name)
        # Assert fixture root is strictly outside REPO_ROOT (§4.1).
        self.assertFalse(gb._is_within(self.root, gb.REPO_ROOT))

    def tearDown(self) -> None:
        gb._remove_tree(self.root)
        self._td.cleanup()

    def _assert_refused(self, rc: int, out: str, err: str, code: str, exit_code: int = 2) -> None:
        self.assertEqual(rc, exit_code, f"stdout={out!r} stderr={err!r}")
        self.assertEqual(out, "", f"refusal leaked stdout: {out!r}")
        self.assertEqual(err, f"REFUSED: {code}\n")

    # ------------------------------------------------------------------
    # M01: Happy path, input immutability, D1/D3/D4/D7/D10/D11
    # ------------------------------------------------------------------
    def test_M01_happy_path_and_input_immutability(self) -> None:
        src_dir = self.root / "inputs"
        src_dir.mkdir()
        core_db = src_dir / "core.sqlite"
        bio_db = src_dir / "bio.sqlite"
        ledger_db = src_dir / "ledger.db"

        build_core_db(
            core_db,
            wal_header=True,
            daily_rows=[
                {"deviceId": "my-whoop", "day": "2026-01-10", "recovery": 78.0, "strain": 12.4, "avgHrv": 71.0, "restingHr": 51, "totalSleepMin": 450.0},
                {"deviceId": "my-whoop-noop", "day": "2026-01-10", "recovery": 75.0, "strain": 11.8, "avgHrv": 69.0, "restingHr": 52, "totalSleepMin": 445.0},
                {"deviceId": "my-whoop-noop", "day": "2026-01-11", "recovery": 82.0, "strain": 10.1, "avgHrv": 76.0, "restingHr": 50, "totalSleepMin": 460.0},
            ],
            metric_rows=[
                ("my-whoop-noop", "2026-01-10", "hrv_lt_rmssd", 69.0),
                ("my-whoop-noop", "2026-01-10", "slp_ep_scored", 890.0),
                ("my-whoop-noop", "2026-01-10", "charge_score_raw", 75.0),
            ],
            hr_rows=[("strap-1", 1_768_000_010, 62, "phone-receipt", 1_768_000_010_015)],
        )
        build_biohack_db(
            bio_db,
            trials=[("T-1", 1_768_000_100, _sample_trial_payload("T-1", "ACTIVE_STACK"))],
        )
        build_link_ledger_db(ledger_db)

        nb_path = src_dir / "backup.noopbak"
        build_noopbak(
            nb_path,
            core_db,
            biohack_db=bio_db,
            ledger_db=ledger_db,
            settings={"profile.weightKg": 75.0},
            extra_entries=[
                ("defaults.plist", b"bplist00synthetic"),
                ("goose_prefs.json", b'{"bg":true}'),
                ("future_extra.txt", b"ignored-unknown"),
            ],
        )
        # Clean helper DBs from src_dir so listing check focuses strictly on archive dir.
        for p in (core_db, bio_db, ledger_db):
            p.unlink()

        acq_path = src_dir / "acq.zip"
        build_acquisition_zip(
            acq_path,
            from_s=1_768_000_000,
            rows=[
                (1_768_000_010, "hr", 62, None, "phone-receipt", 1_768_000_010_015),
                (1_768_000_010, "rr", None, 968, "phone-receipt", 1_768_000_010_020),
                (1_768_000_011, "hr_alt", 63, None, "strap-clock-corrected", None),
            ],
            offload={
                "format": gb.OFFLOAD_LEDGER_FORMAT_ID,
                "schema_version": 1,
                "attempt_count": 1,
                "history_served_latches": [
                    {"device_key": "device-1", "firmware": "50.1.2.3", "verdict": "yes", "since_ms": 1_768_000_000_000, "qualifying_attempts": 1}
                ],
                "attempts": [
                    {"id": "att-1", "device_key": "device-1", "link_id": "link-1", "trigger": "manual", "family": "whoop5", "firmware": "50.1.2.3", "fw_source": "hello", "mode": "peek", "started_at_ms": 1_768_000_000_000, "ended_at_ms": 1_768_000_010_000, "end": "history_complete", "records_decoded": 100, "frames": 10, "bytes": 500, "chunks": 1, "chunks_folded": 0, "acks_sent": 0, "records_per_sec": 10.0}
                ],
            },
        )

        # Record exact before-state of inputs and directory listing.
        before_listing = sorted(p.name for p in src_dir.iterdir())
        before_nb = (nb_path.stat().st_size, nb_path.stat().st_mtime_ns, hashlib.sha256(nb_path.read_bytes()).hexdigest())
        before_acq = (acq_path.stat().st_size, acq_path.stat().st_mtime_ns, hashlib.sha256(acq_path.read_bytes()).hexdigest())

        # Zero-write verify --archive first.
        rc, out, err = run_cli(["verify", "--archive", str(nb_path)])
        self.assertEqual(rc, 0, err)
        v_arc = json.loads(out)
        self.assertEqual(v_arc["noopbak_source_digest"], "none_in_format")
        self.assertEqual(v_arc["sqlite_integrity"], "not_checked")
        self.assertEqual(v_arc["ignored_unknown_entries"], 1)

        rc, out, err = run_cli(["verify", "--archive", str(nb_path), "--deep"])
        self.assertEqual(rc, 0, err)
        self.assertEqual(json.loads(out)["sqlite_integrity"], "integrity_check")

        # Ingest both archives into workspace.
        ws = self.root / "ws"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb_path), "--acquisition", str(acq_path), "--out", str(ws)])
        self.assertEqual(rc, 0, err)
        rec = json.loads(out)
        self.assertFalse(rec["already_staged"])
        self.assertEqual(rec["noopbak_source_digest"], "none_in_format")
        self.assertEqual(rec["ignored_unknown_entries"], 1)
        self.assertTrue(rec["core_normalised"])

        # Assert inputs and input directory are completely untouched (T11).
        self.assertEqual(sorted(p.name for p in src_dir.iterdir()), before_listing)
        self.assertEqual((nb_path.stat().st_size, nb_path.stat().st_mtime_ns, hashlib.sha256(nb_path.read_bytes()).hexdigest()), before_nb)
        self.assertEqual((acq_path.stat().st_size, acq_path.stat().st_mtime_ns, hashlib.sha256(acq_path.read_bytes()).hexdigest()), before_acq)

        # D4: Excluded profile files must NOT exist anywhere in snapshot; only recorded in manifest.
        sdir = ws / "snapshots" / rec["snapshot"]
        all_staged_names = {p.name for p in sdir.rglob("*")}
        for excluded in ("settings.json", "defaults.plist", "goose_prefs.json", "future_extra.txt"):
            self.assertNotIn(excluded, all_staged_names)
        bman = json.loads((sdir / "BRIDGE_MANIFEST.json").read_text(encoding="utf-8"))
        self.assertTrue(bman["excluded_entries"]["settings.json"]["present"])
        self.assertGreater(bman["excluded_entries"]["settings.json"]["bytes"], 0)
        self.assertTrue(bman["excluded_entries"]["defaults.plist"]["present"])
        self.assertTrue(bman["excluded_entries"]["goose_prefs.json"]["present"])
        self.assertEqual(bman["check"], "integrity_check")

        # Verify workspace exits 0.
        rc, out, err = run_cli(["verify", "--out", str(ws)])
        self.assertEqual(rc, 0, err)
        self.assertEqual(json.loads(out)["status"], "ok")

        # query-summary matches ground truth, zero literal dates by default (D1).
        rc, out, err = run_cli(["query-summary", "--out", str(ws)])
        self.assertEqual(rc, 0, err)
        self.assertIsNone(DATE_RE.search(out))
        qs = json.loads(out)
        self.assertEqual(qs["core"]["days"], {"imported": 1, "computed": 2, "both": 1, "total": 2})
        self.assertEqual(qs["core"]["span_days"], 2)
        self.assertEqual(qs["acquisition"]["exports"], 1)
        self.assertEqual(qs["acquisition"]["rows"], {"hr": 1, "hr_alt": 1, "rr": 1})
        self.assertEqual(qs["acquisition"]["conflicts"], 0)
        self.assertEqual(qs["acquisition"]["offload_attempts"], 1)
        self.assertEqual(qs["trials"]["total"], 1)

        # Opt-in --dates includes span (D1).
        rc, out, err = run_cli(["query-summary", "--out", str(ws), "--dates"])
        self.assertEqual(rc, 0, err)
        qs_dates = json.loads(out)
        self.assertEqual(qs_dates["core"]["span"], {"first": "2026-01-10", "last": "2026-01-11"})

        # D7: --tz adds local_day to v_acq_hour, default omits it.
        conn_utc = gb.open_analytics(sdir)
        try:
            cols_utc = [d[0] for d in conn_utc.execute("SELECT * FROM v_acq_hour LIMIT 0").description]
            self.assertIn("utc_day", cols_utc)
            self.assertIn("utc_hour", cols_utc)
            self.assertNotIn("local_day", cols_utc)
        finally:
            conn_utc.close()

        rc, out, err = run_cli(["ingest", "--acquisition", str(acq_path), "--out", str(ws), "--tz", "America/New_York", "--quick"])
        self.assertEqual(rc, 0, err)
        rec_tz = json.loads(out)
        self.assertEqual(rec_tz["check"], "quick_check")
        sdir_tz = ws / "snapshots" / rec_tz["snapshot"]
        conn_tz = gb.open_analytics(sdir_tz)
        try:
            cols_tz = [d[0] for d in conn_tz.execute("SELECT * FROM v_acq_hour LIMIT 0").description]
            self.assertIn("local_day", cols_tz)
        finally:
            conn_tz.close()

    # ------------------------------------------------------------------
    # M02: Zip-slip refusal & zero sentinel mutation / leftover staging
    # ------------------------------------------------------------------
    def test_M02_zip_slip_refused(self) -> None:
        sentinel_dir = self.root / "sentinel_parent"
        sentinel_dir.mkdir()
        sentinel_file = sentinel_dir / "keep.txt"
        sentinel_file.write_bytes(b"untouched-sentinel")
        ws = sentinel_dir / "workspace"

        evil_names = [
            "../evil.sqlite",
            "/abs.sqlite",
            "a/../../x",
            "..\\x",
            "sub/noop-backup.sqlite",
        ]
        for idx, ename in enumerate(evil_names):
            zpath = self.root / f"evil_{idx}.noopbak"
            with zipfile.ZipFile(str(zpath), "w") as zf:
                zf.writestr(ename, b"SQLite format 3\x00" + b"\x00" * 120)
            rc, out, err = run_cli(["ingest", "--noopbak", str(zpath), "--out", str(ws)])
            self._assert_refused(rc, out, err, "UNSAFE_ENTRY")

        # Sentinel directory untouched and zero .staging-* remaining.
        self.assertEqual(sentinel_file.read_bytes(), b"untouched-sentinel")
        self.assertFalse((sentinel_dir / "evil.sqlite").exists())
        if ws.exists():
            self.assertEqual([p for p in ws.iterdir() if p.name.startswith(".staging-")], [])

    # ------------------------------------------------------------------
    # M03: Symlinks (ZIP entry, input path, --out into git) + cloud sync
    # ------------------------------------------------------------------
    def test_M03_symlinks_and_cloud_sync(self) -> None:
        core_db = self.root / "core.sqlite"
        build_core_db(core_db, wal_header=False)
        good_nb = self.root / "good.noopbak"
        build_noopbak(good_nb, core_db)
        ws = self.root / "ws"

        # 1. ZIP entry with S_IFLNK mode -> UNSAFE_ENTRY
        sym_zip = self.root / "sym_entry.noopbak"
        zi = zipfile.ZipInfo(gb.NOOPBAK_CORE_ENTRY)
        zi.external_attr = (stat.S_IFLNK | 0o777) << 16
        with zipfile.ZipFile(str(sym_zip), "w") as zf:
            zf.writestr(zi, b"/etc/passwd")
        rc, out, err = run_cli(["ingest", "--noopbak", str(sym_zip), "--out", str(ws)])
        self._assert_refused(rc, out, err, "UNSAFE_ENTRY")

        # 2. Input path that is a symlink -> INPUT_UNREADABLE
        sym_in = self.root / "link_in.noopbak"
        os.symlink(str(good_nb), str(sym_in))
        rc, out, err = run_cli(["ingest", "--noopbak", str(sym_in), "--out", str(ws)])
        self._assert_refused(rc, out, err, "INPUT_UNREADABLE")

        # 3. --out that is a symlink into a git directory -> OUT_INSIDE_GIT
        fake_git = self.root / "git_tree"
        (fake_git / ".git").mkdir(parents=True)
        sym_out = self.root / "sym_out"
        os.symlink(str(fake_git), str(sym_out))
        rc, out, err = run_cli(["ingest", "--noopbak", str(good_nb), "--out", str(sym_out)])
        self._assert_refused(rc, out, err, "OUT_INSIDE_GIT")

        # 4. D5: Cloud-synced --out refused by default, allowed with --allow-synced.
        cloud_out = self.root / "Dropbox" / "bridge"
        rc, out, err = run_cli(["ingest", "--noopbak", str(good_nb), "--out", str(cloud_out)])
        self._assert_refused(rc, out, err, "OUT_CLOUD_SYNCED")
        self.assertFalse(cloud_out.exists())

        rc, out, err = run_cli(["ingest", "--noopbak", str(good_nb), "--out", str(cloud_out), "--allow-synced"])
        self.assertEqual(rc, 0, err)

    # ------------------------------------------------------------------
    # M04: Zip bomb (declared cap, lying CD size, 17 entries, duplicates)
    # ------------------------------------------------------------------
    def test_M04_zip_bomb_and_format_bounds(self) -> None:
        core_db = self.root / "core.sqlite"
        build_core_db(core_db, wal_header=False)
        ws = self.root / "ws"

        # 1. Legacy plain-SQLite .noopbak refused (D8).
        rc, out, err = run_cli(["ingest", "--noopbak", str(core_db), "--out", str(ws)])
        self._assert_refused(rc, out, err, "NOT_AN_ARCHIVE")

        # 2. Declared size over cap -> SIZE_CAP
        big_nb = self.root / "big.noopbak"
        build_noopbak(big_nb, core_db)
        with mock.patch.object(gb, "MAX_NOOPBAK_CORE_BYTES", 512):
            rc, out, err = run_cli(["ingest", "--noopbak", str(big_nb), "--out", str(ws)])
            self._assert_refused(rc, out, err, "SIZE_CAP")

        # 3. Patched central-directory file_size lying small while decompressed stream is large -> SIZE_CAP
        #    Assert bytes written never exceed cap + one chunk.
        lying_zip = self.root / "lying.noopbak"
        # Deterministic high-entropy payload (~16 KiB) whose compressed stream spans multiple read chunks
        # so the streamed byte counter trips SIZE_CAP well before EOF.
        raw_payload = gb.SQLITE_MAGIC + b"".join(
            hashlib.sha256(f"m04-block-{i}".encode("ascii")).digest() for i in range(600)
        )
        with zipfile.ZipFile(str(lying_zip), "w", compression=zipfile.ZIP_DEFLATED) as zf:
            zf.writestr(gb.NOOPBAK_CORE_ENTRY, raw_payload)
            zf.writestr(gb.NOOPBAK_MANIFEST_ENTRY, json.dumps({"appVersion": "1.0.0"}))
        # Patch uncompressed size in BOTH local header and central directory to lie small (200 bytes).
        zbytes = bytearray(lying_zip.read_bytes())
        orig_len_le = struct.pack("<I", len(raw_payload))
        fake_len_le = struct.pack("<I", 200)
        pos = 0
        patched_count = 0
        while True:
            idx = zbytes.find(orig_len_le, pos)
            if idx == -1:
                break
            zbytes[idx : idx + 4] = fake_len_le
            patched_count += 1
            pos = idx + 4
        self.assertGreaterEqual(patched_count, 2)
        lying_zip.write_bytes(bytes(zbytes))

        cap_limit = 4096
        written_bytes_seen = 0
        orig_os_write = os.write

        def _counting_write(fd: int, data: bytes) -> int:
            nonlocal written_bytes_seen
            written_bytes_seen += len(data)
            return orig_os_write(fd, data)

        with mock.patch.object(gb, "MAX_NOOPBAK_CORE_BYTES", cap_limit), mock.patch.object(gb, "STREAM_CHUNK_BYTES", 1024), mock.patch("os.write", side_effect=_counting_write):
            rc, out, err = run_cli(["ingest", "--noopbak", str(lying_zip), "--out", str(ws)])
            self._assert_refused(rc, out, err, "SIZE_CAP")
        self.assertLessEqual(written_bytes_seen, cap_limit + 1024)

        # 4. 17 entries (> MAX_ARCHIVE_ENTRIES=16) -> SIZE_CAP
        many_zip = self.root / "many.noopbak"
        with zipfile.ZipFile(str(many_zip), "w") as zf:
            for i in range(17):
                zf.writestr(f"e{i}.txt", b"x")
        rc, out, err = run_cli(["ingest", "--noopbak", str(many_zip), "--out", str(ws)])
        self._assert_refused(rc, out, err, "SIZE_CAP")

        # 5. Duplicate entry names -> DUPLICATE_ENTRY
        dup_zip = self.root / "dup.noopbak"
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(str(dup_zip), "w") as zf:
                zf.writestr("manifest.json", b"{}")
                zf.writestr("manifest.json", b"{}")
        rc, out, err = run_cli(["ingest", "--noopbak", str(dup_zip), "--out", str(ws)])
        self._assert_refused(rc, out, err, "DUPLICATE_ENTRY")

        # 6. D10: Closed entry set for acquisition zip -> UNEXPECTED_ENTRY
        acq_extra = self.root / "acq_extra.zip"
        build_acquisition_zip(acq_extra, extra_entries=[("extra.txt", b"unexpected")])
        rc, out, err = run_cli(["ingest", "--acquisition", str(acq_extra), "--out", str(ws)])
        self._assert_refused(rc, out, err, "UNEXPECTED_ENTRY")

    # ------------------------------------------------------------------
    # M05: Tampered SHA-256, manifest mismatches, duplicate JSON keys, PII
    # ------------------------------------------------------------------
    def test_M05_acquisition_tamper_and_pii(self) -> None:
        ws = self.root / "ws"
        base_rows = [(1_768_000_010, "hr", 65, None, "phone-receipt", 1_768_000_010_015)]

        # 1. One byte flipped in hr_rr_24h.csv -> DIGEST_MISMATCH
        z_flip = self.root / "flip.zip"
        build_acquisition_zip(
            z_flip,
            rows=base_rows,
            mutate_after_manifest={
                "hr_rr_24h.csv": (",".join(gb.ACQ_CSV_HEADER) + "\n1768000010,2026-01-10T00:00:00Z,hr,66,,phone-receipt,1768000010015\n").encode()
            },
        )
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_flip), "--out", str(ws)])
        self._assert_refused(rc, out, err, "DIGEST_MISMATCH")

        # 2. counts off by one -> MANIFEST_MISMATCH
        z_cnt = self.root / "cnt.zip"
        build_acquisition_zip(
            z_cnt,
            rows=base_rows,
            manifest_override=lambda m: {**m, "counts": {"hr": 2, "hr_alt": 0, "rr": 0}},
        )
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_cnt), "--out", str(ws)])
        self._assert_refused(rc, out, err, "MANIFEST_MISMATCH")

        # 3. ts_source_counts wrong -> MANIFEST_MISMATCH
        z_ts = self.root / "ts.zip"
        build_acquisition_zip(
            z_ts,
            rows=base_rows,
            manifest_override=lambda m: {**m, "ts_source_counts": {"hr": {"imported": 1}, "hr_alt": {}, "rr": {}}},
        )
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_ts), "--out", str(ws)])
        self._assert_refused(rc, out, err, "MANIFEST_MISMATCH")

        # 4. wrong format -> MANIFEST_INVALID
        z_fmt = self.root / "fmt.zip"
        build_acquisition_zip(
            z_fmt,
            rows=base_rows,
            manifest_override=lambda m: {**m, "format": "wrong-format-v9"},
        )
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_fmt), "--out", str(ws)])
        self._assert_refused(rc, out, err, "MANIFEST_INVALID")

        # 5. duplicate JSON key -> MANIFEST_INVALID
        z_dupkey = self.root / "dupkey.zip"
        build_acquisition_zip(
            z_dupkey,
            rows=base_rows,
            manifest_raw_override=b'{"format":"goose-acquisition-export-v1","format":"goose-acquisition-export-v1"}',
        )
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_dupkey), "--out", str(ws)])
        self._assert_refused(rc, out, err, "MANIFEST_INVALID")

        # 6. row outside window -> MANIFEST_MISMATCH
        z_oob = self.root / "oob.zip"
        build_acquisition_zip(
            z_oob,
            from_s=1_768_000_000,
            rows=[(1_768_086_400, "hr", 65, None, "phone-receipt", 1_768_086_400_015)],
        )
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_oob), "--out", str(ws)])
        self._assert_refused(rc, out, err, "MANIFEST_MISMATCH")

        # 7. files lists a missing entry -> MANIFEST_MISMATCH
        z_miss = self.root / "miss.zip"
        build_acquisition_zip(
            z_miss,
            rows=base_rows,
            manifest_override=lambda m: {**m, "files": {**m["files"], "offload_ledger.json": {"bytes": 2, "sha256": "0" * 64}}},
        )
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_miss), "--out", str(ws)])
        self._assert_refused(rc, out, err, "MANIFEST_MISMATCH")

        # 8. Injected MAC in ledger.json with recomputed digest -> PII_PATTERN
        z_mac = self.root / "mac.zip"
        build_acquisition_zip(
            z_mac,
            rows=base_rows,
            ledger_records=[{
                "link_id": "link-1",
                "started_at_ms": 1_768_000_000_000,
                "redacted_device_id": MAC_CANARY,
                "hardware_family": "whoop5",
                "bond_state": "bonded",
                "fw_source": "hello",
                "history_served": False,
                "history_records": 0,
                "gap_count": 0,
                "hello_state": "decoded",
                "dis_state": "ok",
                "variant": "mg",
            }],
        )
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_mac), "--out", str(ws)])
        self._assert_refused(rc, out, err, "PII_PATTERN")

        # 9. Injected bare WHOOP serial -> PII_PATTERN
        z_ser = self.root / "ser.zip"
        build_acquisition_zip(
            z_ser,
            rows=base_rows,
            ledger_records=[{
                "link_id": "link-1",
                "started_at_ms": 1_768_000_000_000,
                "redacted_device_id": SERIAL_CANARY,
                "hardware_family": "whoop5",
                "bond_state": "bonded",
                "fw_source": "hello",
                "history_served": False,
                "history_records": 0,
                "gap_count": 0,
                "hello_state": "decoded",
                "dis_state": "ok",
                "variant": "mg",
            }],
        )
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_ser), "--out", str(ws)])
        self._assert_refused(rc, out, err, "PII_PATTERN")

        # 10. W6.3 acquisition schema_version=1 and schema_version=2 interoperability (P1 #1)
        v1_zip = self.root / "acq_v1.zip"
        build_acquisition_zip(v1_zip, rows=base_rows, schema_version=1, coverage=None)
        rc, out, err = run_cli(["verify", "--archive", str(v1_zip)])
        self.assertEqual(rc, 0, err)
        ws_v1 = self.root / "ws_v1"
        rc, out, err = run_cli(["ingest", "--acquisition", str(v1_zip), "--out", str(ws_v1)])
        self.assertEqual(rc, 0, err)

        v2_coverage = [
            {"hour_utc": "2026-01-10T00:00:00Z", "hr_seconds": 1, "rr_count": 0, "pruned": False}
        ]
        v2_zip = self.root / "acq_v2.zip"
        build_acquisition_zip(
            v2_zip,
            rows=base_rows,
            schema_version=2,
            coverage=v2_coverage,
            unexported_pruned_count=42,
        )
        rc, out, err = run_cli(["verify", "--archive", str(v2_zip)])
        self.assertEqual(rc, 0, err)
        ws_v2 = self.root / "ws_v2"
        rc, out, err = run_cli(["ingest", "--acquisition", str(v2_zip), "--out", str(ws_v2)])
        self.assertEqual(rc, 0, err)
        sid_v2 = json.loads(out)["snapshot"]
        sdir_v2 = ws_v2 / "snapshots" / sid_v2
        staged_manifests = list((sdir_v2 / "acquisition").glob("*/manifest.json"))
        self.assertEqual(len(staged_manifests), 1)
        staged_v2_man = json.loads(staged_manifests[0].read_text(encoding="utf-8"))
        self.assertEqual(staged_v2_man["schema_version"], 2)
        self.assertEqual(staged_v2_man["coverage"], v2_coverage)
        self.assertEqual(staged_v2_man["unexported_pruned_count"], 42)
        conn_v2 = gb.open_analytics(sdir_v2)
        try:
            exp_row = conn_v2.execute(
                "SELECT schema_version, coverage_json, unexported_pruned_count FROM main.acq_export"
            ).fetchone()
            self.assertEqual(exp_row[0], 2)
            self.assertEqual(json.loads(exp_row[1]), v2_coverage)
            self.assertEqual(exp_row[2], 42)
        finally:
            conn_v2.close()

        # Unsupported schema_version (3, 0, "2", True) refused on BOTH ingest and verify CLI paths
        for idx, bad_sv in enumerate((3, 0, "2", True)):
            z_bad_sv = self.root / f"bad_sv_{idx}.zip"
            build_acquisition_zip(z_bad_sv, rows=base_rows, schema_version=bad_sv)
            rc, out, err = run_cli(["verify", "--archive", str(z_bad_sv)])
            self._assert_refused(rc, out, err, "MANIFEST_INVALID")
            rc, out, err = run_cli(["ingest", "--acquisition", str(z_bad_sv), "--out", str(ws)])
            self._assert_refused(rc, out, err, "MANIFEST_INVALID")

        # Invalid coverage / unexported_pruned_count types refused
        for idx, kwargs in enumerate((
            {"schema_version": 2, "coverage": "not-a-list"},
            {"schema_version": 2, "unexported_pruned_count": True},
            {"schema_version": 2, "unexported_pruned_count": -1},
            {"schema_version": 2, "unexported_pruned_count": "5"},
        )):
            z_bad_meta = self.root / f"bad_meta_{idx}.zip"
            build_acquisition_zip(z_bad_meta, rows=base_rows, **kwargs)
            rc, out, err = run_cli(["verify", "--archive", str(z_bad_meta)])
            self._assert_refused(rc, out, err, "MANIFEST_INVALID")
            rc, out, err = run_cli(["ingest", "--acquisition", str(z_bad_meta), "--out", str(ws)])
            self._assert_refused(rc, out, err, "MANIFEST_INVALID")

        # 11. Complete acquisition privacy screening: clean vs hostile for email, OAuth/JWT/creds, PEM, JSON-escaped (P1 #2)
        def _ledger_rec(**extra: Any) -> List[Dict[str, Any]]:
            base = {
                "link_id": "link-1",
                "started_at_ms": 1_768_000_000_000,
                "redacted_device_id": "whoop-redacted",
                "hardware_family": "whoop5",
                "bond_state": "bonded",
                "fw_source": "hello",
                "history_served": False,
                "history_records": 0,
                "gap_count": 0,
                "hello_state": "decoded",
                "dis_state": "ok",
                "variant": "mg",
            }
            base.update(extra)
            return [base]

        # Clean fixture with redacted/null/empty/false/empty-container credential sentinels succeeds
        z_clean_priv = self.root / "acq_clean_priv.zip"
        build_acquisition_zip(
            z_clean_priv,
            rows=base_rows,
            ledger_records=_ledger_rec(
                access_token=None,
                accessToken=None,
                refresh_token="",
                password="[REDACTED]",
                apiKey=False,
                credentials={"pin": "", "accessToken": None},
                secret=[],
            ),
        )
        ws_clean_priv = self.root / "ws_clean_priv"
        rc, out, err = run_cli(["verify", "--archive", str(z_clean_priv)])
        self.assertEqual(rc, 0, err)
        rc, out, err = run_cli(["ingest", "--acquisition", str(z_clean_priv), "--out", str(ws_clean_priv)])
        self.assertEqual(rc, 0, err)

        # Defense-in-depth: raw credential context regex matches camelCase variants as well as snake_case
        for camel_key in ("accessToken", "refreshToken", "idToken", "apiKey", "clientSecret", "privateKey"):
            self.assertIsNotNone(
                gb.CREDENTIAL_CONTEXT_RE.search(f'"{camel_key}": 1234567890'),
                f"CREDENTIAL_CONTEXT_RE missed camelCase key {camel_key}",
            )

        fake_jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJ1c2VyMTIzIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
        # Split so the literal never reads as a key block to a leak scanner; the joined value is the same.
        fake_pem = "-----BEGIN RSA " + "PRIVATE KEY-----\nMIIEpAIBAAKCAQEA1234567890\n-----END RSA " + "PRIVATE KEY-----"
        hostile_cases: List[Tuple[str, Dict[str, Any]]] = [
            ("email", {"ledger_records": _ledger_rec(note="contact alice.smith@example.com")}),
            ("bearer", {"ledger_records": _ledger_rec(note="Bearer ya29.a0AfH6SMBxSecretToken12345")}),
            ("jwt", {"ledger_records": _ledger_rec(note=fake_jwt)}),
            ("access_token_field", {"ledger_records": _ledger_rec(access_token="tok_live_987654321")}),
            ("refresh_token_field", {"ledger_records": _ledger_rec(refresh_token="ref_secret_54321")}),
            ("client_secret_field", {"ledger_records": _ledger_rec(client_secret="sec_value_99999")}),
            ("password_field", {"ledger_records": _ledger_rec(password="hunter2")}),
            ("pem_multiline", {"ledger_records": _ledger_rec(note=fake_pem)}),
            (
                "top_level_numeric_accessToken",
                {"manifest_override": lambda m: {**m, "accessToken": 1234567890123456789}},
            ),
            (
                "ledger_numeric_accessToken",
                {"ledger_records": _ledger_rec(accessToken=1234567890123456789)},
            ),
            (
                "short_numeric_accessToken",
                {"ledger_records": _ledger_rec(accessToken=42)},
            ),
            (
                "float_numeric_apiKey",
                {"ledger_records": _ledger_rec(apiKey=3.14159)},
            ),
            (
                "nested_obj_numeric_accessToken",
                {"ledger_records": _ledger_rec(credentials={"accessToken": 9876543210})},
            ),
            (
                "nested_obj_numeric_pin_under_credentials",
                {"ledger_records": _ledger_rec(credentials={"pin": 123456})},
            ),
            (
                "nested_list_numeric_apiKey",
                {"ledger_records": _ledger_rec(apiKey=[123456789])},
            ),
            (
                "json_escaped_numeric_accessToken",
                {
                    "ledger_raw_override": (
                        '{"format":"goose-link-ledger-v2","schema_version":2,"record_count":1,'
                        '"records":[{"link_id":"l1","\\u0061ccessToken":1234567890123456789}]}\n'
                    ).encode("utf-8")
                },
            ),
            (
                "json_escaped_email",
                {
                    "ledger_raw_override": (
                        '{"format":"goose-link-ledger-v2","schema_version":2,"record_count":1,'
                        '"records":[{"link_id":"l1","note":"alice\\u0040example.com"}]}\n'
                    ).encode("utf-8")
                },
            ),
            (
                "json_escaped_mac",
                {
                    "ledger_raw_override": (
                        '{"format":"goose-link-ledger-v2","schema_version":2,"record_count":1,'
                        '"records":[{"link_id":"l1","redacted_device_id":"AA\\u003aBB:CC:DD:EE:FF"}]}\n'
                    ).encode("utf-8")
                },
            ),
            (
                "json_escaped_pem",
                {
                    "ledger_raw_override": (
                        '{"format":"goose-link-ledger-v2","schema_version":2,"record_count":1,'
                        '"records":[{"link_id":"l1","note":"\\u002d\\u002d\\u002d\\u002d\\u002dBEGIN PRIVATE KEY-----\\nMIIE\\n-----END PRIVATE KEY-----"}]}\n'
                    ).encode("utf-8")
                },
            ),
            (
                "json_escaped_cred_key",
                {
                    "ledger_raw_override": (
                        '{"format":"goose-link-ledger-v2","schema_version":2,"record_count":1,'
                        '"records":[{"link_id":"l1","\\u0061ccess_token":"tok_escaped_99"}]}\n'
                    ).encode("utf-8")
                },
            ),
        ]
        for label, kwargs in hostile_cases:
            z_hostile = self.root / f"hostile_{label}.zip"
            build_acquisition_zip(z_hostile, rows=base_rows, **kwargs)
            ws_hostile = self.root / f"ws_hostile_{label}"
            rc, out, err = run_cli(["verify", "--archive", str(z_hostile)])
            self._assert_refused(rc, out, err, "PII_PATTERN")
            rc, out, err = run_cli(["ingest", "--acquisition", str(z_hostile), "--out", str(ws_hostile)])
            self._assert_refused(rc, out, err, "PII_PATTERN")
            # Pre-staging refusal: zero staged snapshots, zero staged acquisition files, and zero .staging-* leftovers
            if (ws_hostile / "snapshots").exists():
                self.assertEqual(list((ws_hostile / "snapshots").iterdir()), [], f"Leaked snapshot for {label}")
            if ws_hostile.exists():
                self.assertEqual([p for p in ws_hostile.iterdir() if p.name.startswith(".staging-")], [])
                self.assertEqual([p for p in ws_hostile.rglob("*") if p.is_file()], [], f"Leaked staged file for {label}")

    # ------------------------------------------------------------------
    # M06: Git-repo & REPO_ROOT refusal with zero filesystem writes
    # ------------------------------------------------------------------
    def test_M06_git_repo_refusals_zero_writes(self) -> None:
        core_db = self.root / "core.sqlite"
        build_core_db(core_db, wal_header=False)
        nb = self.root / "good.noopbak"
        build_noopbak(nb, core_db)

        # 1. --out inside REPO_ROOT -> INSIDE_REPO
        in_repo_out = gb.REPO_ROOT / "tools" / "mac_bridge" / "_never_created_ws"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--out", str(in_repo_out)])
        self._assert_refused(rc, out, err, "INSIDE_REPO")
        self.assertFalse(in_repo_out.exists())

        # 2. --out inside temp tree with .git/ directory -> OUT_INSIDE_GIT
        git_dir_tree = self.root / "repo_dir"
        (git_dir_tree / ".git").mkdir(parents=True)
        out_in_git_dir = git_dir_tree / "sub" / "ws"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--out", str(out_in_git_dir)])
        self._assert_refused(rc, out, err, "OUT_INSIDE_GIT")
        self.assertFalse((git_dir_tree / "sub").exists())

        # 3. --out inside temp tree with .git FILE (worktree/submodule) -> OUT_INSIDE_GIT
        wt_tree = self.root / "worktree"
        wt_tree.mkdir()
        (wt_tree / ".git").write_text("gitdir: /nowhere\n", encoding="utf-8")
        out_in_wt = wt_tree / "ws"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--out", str(out_in_wt)])
        self._assert_refused(rc, out, err, "OUT_INSIDE_GIT")
        self.assertFalse(out_in_wt.exists())

        # 4. --out inside bare repo layout (HEAD + objects/ + refs/) -> OUT_INSIDE_GIT
        bare_tree = self.root / "bare.git"
        (bare_tree / "objects").mkdir(parents=True)
        (bare_tree / "refs").mkdir(parents=True)
        (bare_tree / "HEAD").write_text("ref: refs/heads/main\n", encoding="utf-8")
        out_in_bare = bare_tree / "ws"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--out", str(out_in_bare)])
        self._assert_refused(rc, out, err, "OUT_INSIDE_GIT")
        self.assertFalse(out_in_bare.exists())

        # 5. --out via symlink resolving into git tree -> OUT_INSIDE_GIT
        sym_to_wt = self.root / "link_to_wt"
        os.symlink(str(wt_tree), str(sym_to_wt))
        out_via_sym = sym_to_wt / "ws"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--out", str(out_via_sym)])
        self._assert_refused(rc, out, err, "OUT_INSIDE_GIT")
        self.assertFalse((wt_tree / "ws").exists())

        # 6. Input archive inside REPO_ROOT -> INSIDE_REPO
        in_repo_file = gb.REPO_ROOT / "README.md"
        rc, out, err = run_cli(["ingest", "--noopbak", str(in_repo_file), "--out", str(self.root / "safe_ws")])
        self._assert_refused(rc, out, err, "INSIDE_REPO")
        self.assertFalse((self.root / "safe_ws").exists())

    # ------------------------------------------------------------------
    # M07: Canary redaction across every subcommand, refusal & OUTPUT_GATE
    # ------------------------------------------------------------------
    def test_M07_canary_redaction_and_output_gate(self) -> None:
        canary_dir = self.root / PATH_CANARY
        canary_dir.mkdir()
        core_db = canary_dir / "core.sqlite"
        bio_db = canary_dir / "bio.sqlite"
        build_core_db(
            core_db,
            wal_header=False,
            devices=[(ID_CANARY, MAC_CANARY, f"WHOOP {SERIAL_CANARY}")],
            daily_rows=[
                {"deviceId": ID_CANARY, "day": "2026-01-10", "recovery": 70.0},
                {"deviceId": f"{ID_CANARY}-noop", "day": "2026-01-10", "recovery": 72.0},
            ],
            workout_rows=[{
                "deviceId": ID_CANARY, "startTs": 1_768_000_000, "endTs": 1_768_001_800,
                "sport": "Sailing", "notes": NOTE_CANARY,
            }],
            journal_rows=[{
                "deviceId": "noop-journal", "day": "2026-01-10",
                "question": QUESTION_CANARY, "answeredYes": 1, "notes": NOTE_CANARY,
            }],
        )
        build_biohack_db(
            bio_db,
            trials=[("T-CANARY", 1_768_000_000, _sample_trial_payload("T-CANARY", "ACTIVE_STACK", hypothesis=NOTE_CANARY, notes=NOTE_CANARY))],
        )
        nb = canary_dir / f"{PATH_CANARY}.noopbak"
        build_noopbak(
            nb,
            core_db,
            biohack_db=bio_db,
            manifest={"appVersion": f"1.0 {NOTE_CANARY}", "appBuild": "1", "platform": "android", "schemaVersion": 26},
        )
        ws = canary_dir / "ws"
        fake_bin = _make_executable_stub(canary_dir / "noop-local-access")

        canaries = (PATH_CANARY, ID_CANARY, NOTE_CANARY, QUESTION_CANARY, MAC_CANARY, SERIAL_CANARY, str(Path.home()), "Traceback")

        def _check_clean(out: str, err: str) -> None:
            combined = out + err
            for c in canaries:
                self.assertNotIn(c, combined, f"Leaked canary {c!r} in {combined!r}")
            self.assertIsNone(DATE_RE.search(combined), f"Leaked date in {combined!r}")

        # Every subcommand happy path
        for argv in (
            ["ingest", "--noopbak", str(nb), "--out", str(ws)],
            ["verify", "--out", str(ws)],
            ["verify", "--archive", str(nb)],
            ["query-summary", "--out", str(ws)],
            ["mcp-config", "--out", str(ws), "--binary", str(fake_bin)],
            ["selftest"],
        ):
            rc, out, err = run_cli(argv)
            self.assertEqual(rc, 0, f"argv={argv} err={err!r}")
            _check_clean(out, err)

        # Refusal path with unknown CLI flag carrying canary -> REFUSED: ARGS, zero canary
        rc, out, err = run_cli(["ingest", f"--{PATH_CANARY}", str(nb)])
        self._assert_refused(rc, out, err, "ARGS")
        _check_clean(out, err)

        # Deliberately planted leak in emitter input trips OUTPUT_GATE.
        for bad_payload, forbidden in (
            ({"snapshot": "0" * 16, "bad": MAC_CANARY}, ()),
            ({"snapshot": "0" * 16, "bad": str(Path.home()) + "/secret"}, ()),
            ({"snapshot": "0" * 16, "bad": "2026-01-10"}, ()),
            ({"snapshot": "0" * 16, "bad": ID_CANARY}, (ID_CANARY,)),
        ):
            with self.assertRaises(gb.RefusalError) as ctx:
                gb.render_redacted_json(bad_payload, allow_dates=False, forbidden_tokens=forbidden)
            self.assertEqual(ctx.exception.code, "OUTPUT_GATE")

        # P2 #4: Scanner-sensitive OUTPUT_GATE falsifier — payloads PASS _validate_leaf,
        # so ONLY _output_gate_scan catches them (both directly and on the public CLI path).
        scanner_only_cases: List[Tuple[Dict[str, Any], Tuple[str, ...]]] = [
            ({"snapshot": "0" * 16, MAC_CANARY: 1}, ()),
            ({"snapshot": "0" * 16, "2026-01-10": 1}, ()),
            ({"snapshot": "0" * 16, f"{Path.home()}/secret": 1}, ()),
            ({"snapshot": "0" * 16, "alice@example.com": 1}, ()),
            ({"snapshot": "0" * 16, "device_alias": "device-1"}, ("device-1",)),
        ]
        for payload, forbidden in scanner_only_cases:
            # Must pass _validate_leaf without raising.
            validated = gb._validate_leaf(payload, allow_dates=False, in_span=False)
            rendered = json.dumps(validated, sort_keys=True, separators=(",", ":"))
            # Direct _output_gate_scan refusal.
            with self.assertRaises(gb.RefusalError) as ctx:
                gb._output_gate_scan(rendered, allow_dates=False, forbidden_tokens=forbidden)
            self.assertEqual(ctx.exception.code, "OUTPUT_GATE")
            # Full render_redacted_json refusal.
            with self.assertRaises(gb.RefusalError) as ctx:
                gb.render_redacted_json(payload, allow_dates=False, forbidden_tokens=forbidden)
            self.assertEqual(ctx.exception.code, "OUTPUT_GATE")

        # Public CLI path refusal when payload passes _validate_leaf but trips _output_gate_scan.
        with mock.patch.object(
            gb,
            "cmd_query_summary",
            return_value=({"snapshot": "0" * 16, "device_alias": "device-1"}, ["device-1"]),
        ):
            rc, out, err = run_cli(["query-summary", "--out", str(ws)])
            self._assert_refused(rc, out, err, "OUTPUT_GATE")
            _check_clean(out, err)

        with mock.patch.object(
            gb,
            "cmd_query_summary",
            return_value=({"snapshot": "0" * 16, MAC_CANARY: 1}, []),
        ):
            rc, out, err = run_cli(["query-summary", "--out", str(ws)])
            self._assert_refused(rc, out, err, "OUTPUT_GATE")
            _check_clean(out, err)

    # ------------------------------------------------------------------
    # M08: SQLite integrity, WAL normalisation, 0400/0500, mode=ro open
    # ------------------------------------------------------------------
    def test_M08_sqlite_integrity_wal_and_immutability(self) -> None:
        ws = self.root / "ws"

        # 1. Page-corrupted core -> INTEGRITY_FAILED, no SQLite complaint text on stderr.
        corrupt_db = self.root / "corrupt.sqlite"
        build_core_db(corrupt_db, wal_header=False, daily_rows=[{"deviceId": "my-whoop", "day": "2026-01-10", "recovery": 70.0}])
        raw = bytearray(corrupt_db.read_bytes())
        # Corrupt page 2 B-tree header (offset 4096) while keeping page 1 SQLite magic intact.
        for i in range(4096, min(len(raw), 4200)):
            raw[i] ^= 0xFF
        corrupt_db.write_bytes(bytes(raw))
        z_corrupt = self.root / "corrupt.noopbak"
        build_noopbak(z_corrupt, corrupt_db)
        rc, out, err = run_cli(["ingest", "--noopbak", str(z_corrupt), "--out", str(ws)])
        self._assert_refused(rc, out, err, "INTEGRITY_FAILED")

        # 2. noop-backup.sqlite-wal entry -> SIDECAR_PRESENT
        good_db = self.root / "good_wal.sqlite"
        build_core_db(good_db, wal_header=True, daily_rows=[{"deviceId": "my-whoop", "day": "2026-01-10", "recovery": 74.0}])
        z_sidecar = self.root / "sidecar.noopbak"
        build_noopbak(z_sidecar, good_db, extra_entries=[("noop-backup.sqlite-wal", b"wal-bytes")])
        rc, out, err = run_cli(["ingest", "--noopbak", str(z_sidecar), "--out", str(ws)])
        self._assert_refused(rc, out, err, "SIDECAR_PRESENT")

        # 3. Core without grdb_migrations -> FOREIGN_STORE
        foreign_db = self.root / "foreign.sqlite"
        build_core_db(foreign_db, wal_header=False, with_migrations=False)
        z_foreign = self.root / "foreign.noopbak"
        build_noopbak(z_foreign, foreign_db)
        rc, out, err = run_cli(["ingest", "--noopbak", str(z_foreign), "--out", str(ws)])
        self._assert_refused(rc, out, err, "FOREIGN_STORE")

        # 4. WAL-header core normalised, both hashes recorded, 0400/0500 sealed, write raises, plain mode=ro succeeds.
        z_wal = self.root / "wal.noopbak"
        build_noopbak(z_wal, good_db)
        src_entry_sha = hashlib.sha256(good_db.read_bytes()).hexdigest()
        src_conn = sqlite3.connect(f"{good_db.resolve().as_uri()}?mode=ro&immutable=1", uri=True)
        try:
            src_migrations = src_conn.execute(
                "SELECT identifier FROM grdb_migrations ORDER BY rowid ASC"
            ).fetchall()
        finally:
            src_conn.close()
        # Confirm fixture really has WAL header bytes (18, 19 == 2).
        self.assertEqual(good_db.read_bytes()[18:20], b"\x02\x02")

        rc, out, err = run_cli(["ingest", "--noopbak", str(z_wal), "--out", str(ws)])
        self.assertEqual(rc, 0, err)
        rec = json.loads(out)
        self.assertTrue(rec["core_normalised"])

        sdir = ws / "snapshots" / rec["snapshot"]
        core_staged = sdir / "core" / "noop-core.sqlite"
        bman = json.loads((sdir / "BRIDGE_MANIFEST.json").read_text(encoding="utf-8"))
        core_meta = bman["files"]["core/noop-core.sqlite"]
        self.assertTrue(core_meta["normalised"])
        self.assertEqual(core_meta["source_entry_sha256"], src_entry_sha)
        self.assertNotEqual(core_meta["staged_sha256"], src_entry_sha)
        self.assertEqual(core_staged.read_bytes()[18:20], b"\x01\x01")

        # Check permissions: core file 0400, snapshot dir 0500.
        self.assertEqual(stat.S_IMODE(os.lstat(str(core_staged)).st_mode), 0o400)
        self.assertEqual(stat.S_IMODE(os.lstat(str(sdir)).st_mode), 0o500)

        # Write through open_analytics connection must raise.
        aconn = gb.open_analytics(sdir)
        try:
            with self.assertRaises(sqlite3.DatabaseError):
                aconn.execute("CREATE TABLE main.evil (x INT)")
            with self.assertRaises(sqlite3.DatabaseError):
                aconn.execute("CREATE TEMP TABLE evil_temp (x INT)")
        finally:
            aconn.close()

        # Plain mode=ro (WITHOUT immutable=1, stand-in for GRDB readonly) succeeds inside 0500 dir with zero sidecars.
        sha_before = hashlib.sha256(core_staged.read_bytes()).hexdigest()
        ro_conn = sqlite3.connect(f"{core_staged.resolve().as_uri()}?mode=ro", uri=True)
        try:
            cnt = ro_conn.execute("SELECT COUNT(*) FROM dailyMetric").fetchone()[0]
            self.assertEqual(cnt, 1)
            # Assert grdb_migrations rows are identical to source DB (proving zero migrations ran).
            staged_migrations = ro_conn.execute(
                "SELECT identifier FROM grdb_migrations ORDER BY rowid ASC"
            ).fetchall()
            self.assertEqual(staged_migrations, src_migrations)
        finally:
            ro_conn.close()
        for suf in gb.SIDECAR_SUFFIXES:
            self.assertFalse(os.path.lexists(str(core_staged) + suf))
        self.assertEqual(hashlib.sha256(core_staged.read_bytes()).hexdigest(), sha_before)

    # ------------------------------------------------------------------
    # M09: Views do not duplicate or overwrite; conservation & conflicts
    # ------------------------------------------------------------------
    def test_M09_views_no_duplication_and_conflicts(self) -> None:
        core_db = self.root / "core.sqlite"
        stages = json.dumps([
            {"start": 1_768_000_000, "end": 1_768_003_600, "stage": "light"},
            {"start": 1_768_003_600, "end": 1_768_007_200, "stage": "deep"},
            {"start": 1_768_007_200, "end": 1_768_010_800, "stage": "rem"},
            {"start": 1_768_010_800, "end": 1_768_011_400, "stage": "wake"},
        ])
        build_core_db(
            core_db,
            wal_header=False,
            daily_rows=[
                {"deviceId": "my-whoop", "day": "2026-01-09", "recovery": 60.0, "strain": 9.0, "avgHrv": 55.0, "restingHr": 56, "totalSleepMin": 400.0},
                {"deviceId": "my-whoop", "day": "2026-01-10", "recovery": 80.0, "strain": 13.0, "avgHrv": 75.0, "restingHr": 50, "totalSleepMin": 460.0},
                {"deviceId": "my-whoop-noop", "day": "2026-01-10", "recovery": 72.0, "strain": 12.0, "avgHrv": 70.0, "restingHr": 52, "totalSleepMin": 450.0},
                {"deviceId": "my-whoop-noop", "day": "2026-01-11", "recovery": 85.0, "strain": 10.5, "avgHrv": 80.0, "restingHr": 49, "totalSleepMin": 470.0},
            ],
            sleep_rows=[
                # Collision on 2026-01-10 (both end on 2026-01-10)
                {"deviceId": "my-whoop", "startTs": 1_767_996_000, "endTs": 1_768_024_800, "efficiency": 92.0, "stagesJSON": stages},
                {"deviceId": "my-whoop-noop", "startTs": 1_767_996_600, "endTs": 1_768_024_200, "efficiency": 90.0, "stagesJSON": stages},
                # Computed-only on 2026-01-11
                {"deviceId": "my-whoop-noop", "startTs": 1_768_082_400, "endTs": 1_768_111_200, "efficiency": 94.0, "stagesJSON": stages},
            ],
            metric_rows=[
                ("my-whoop-noop", "2026-01-10", "slp_ep_scored", 880.0),
                ("my-whoop-noop", "2026-01-11", "slp_ep_scored", 910.0),
            ],
            journal_rows=[
                {"deviceId": "my-whoop", "day": "2026-01-10", "question": "Caffeine late?", "answeredYes": 0, "notes": "imported note"},
                {"deviceId": "noop-journal", "day": "2026-01-10", "question": "Caffeine late?", "answeredYes": 1, "notes": "native note"},
            ],
        )
        nb = self.root / "nb.noopbak"
        build_noopbak(nb, core_db)

        # Two overlapping acquisition exports with one identical shared second, one conflicting HR second,
        # AND two legitimate equal same-second R-R beats (rr_ms=600) in the same second (P1 #3).
        acq1 = self.root / "acq1.zip"
        build_acquisition_zip(
            acq1,
            from_s=1_768_000_000,
            rows=[
                (1_768_010_000, "hr", 60, None, "phone-receipt", 1_768_010_000_010),
                (1_768_010_001, "hr", 64, None, "phone-receipt", 1_768_010_001_010),
                (1_768_010_005, "rr", None, 600, "phone-receipt", 1_768_010_005_100),
                (1_768_010_005, "rr", None, 600, "phone-receipt", 1_768_010_005_700),
            ],
        )
        acq2 = self.root / "acq2.zip"
        build_acquisition_zip(
            acq2,
            from_s=1_768_003_600,
            rows=[
                (1_768_010_000, "hr", 60, None, "phone-receipt", 1_768_010_000_010),  # identical shared second
                (1_768_010_001, "hr", 71, None, "phone-receipt", 1_768_010_001_010),  # conflict!
                (1_768_010_005, "rr", None, 600, "phone-receipt", 1_768_010_005_100),
                (1_768_010_005, "rr", None, 600, "phone-receipt", 1_768_010_005_700),
            ],
        )

        ws = self.root / "ws"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--acquisition", str(acq1), "--out", str(ws)])
        self.assertEqual(rc, 0, err)
        sid_after_1 = json.loads(out)["snapshot"]
        # Verify single-export repeated R-R beats both survive in acq_sample and v_acq_sample.
        aconn1 = gb.open_analytics(ws / "snapshots" / sid_after_1)
        try:
            self.assertEqual(
                aconn1.execute("SELECT COUNT(*) FROM main.acq_sample WHERE stream = 'rr'").fetchone()[0], 2
            )
            self.assertEqual(
                aconn1.execute("SELECT COUNT(*) FROM v_acq_sample WHERE stream = 'rr'").fetchone()[0], 2
            )
            occ_vals = [
                r[0]
                for r in aconn1.execute(
                    "SELECT occ_idx FROM main.acq_sample WHERE stream = 'rr' ORDER BY occ_idx ASC"
                ).fetchall()
            ]
            self.assertEqual(occ_vals, [0, 1])
        finally:
            aconn1.close()

        # Attach second overlapping acquisition export via acquisition-only ingest.
        rc, out, err = run_cli(["ingest", "--acquisition", str(acq2), "--out", str(ws)])
        self.assertEqual(rc, 0, err)
        sid_after_2 = json.loads(out)["snapshot"]

        # Re-ingest same acq2 zip -> idempotent no-op!
        rc, out, err = run_cli(["ingest", "--acquisition", str(acq2), "--out", str(ws)])
        self.assertEqual(rc, 0, err)
        rec_dup = json.loads(out)
        self.assertTrue(rec_dup["already_staged"])
        self.assertEqual(rec_dup["snapshot"], sid_after_2)

        sdir = ws / "snapshots" / sid_after_2
        aconn = gb.open_analytics(sdir)
        try:
            # Conservation invariant (§3.6): count(v_day_source) = imported + computed, count(v_day) = distinct days
            n_day_source = aconn.execute("SELECT COUNT(*) FROM v_day_source").fetchone()[0]
            n_imp = aconn.execute("SELECT COUNT(*) FROM v_day_source WHERE source_tier = 'whoop_import'").fetchone()[0]
            n_comp = aconn.execute("SELECT COUNT(*) FROM v_day_source WHERE source_tier = 'goose_computed'").fetchone()[0]
            n_vday = aconn.execute("SELECT COUNT(*) FROM v_day").fetchone()[0]
            n_distinct_days = aconn.execute("SELECT COUNT(DISTINCT day) FROM v_day_source").fetchone()[0]
            self.assertEqual(n_day_source, n_imp + n_comp)
            self.assertEqual(n_day_source, 4)
            self.assertEqual(n_vday, n_distinct_days)
            self.assertEqual(n_vday, 3)

            # Collision day 2026-01-10 keeps BOTH values side-by-side; daily_source='whoop_import'
            row_col = aconn.execute(
                "SELECT daily_source, n_sources, recovery_preferred, recovery_imported, recovery_computed FROM v_day WHERE day = '2026-01-10'"
            ).fetchone()
            self.assertEqual(row_col, ("whoop_import", 2, 80.0, 80.0, 72.0))

            # Sleep collision: both sessions kept, imported is preferred; imported night has NULL slp_ep_scored
            slp_rows = aconn.execute(
                "SELECT source_tier, is_preferred FROM v_sleep_session WHERE end_utc_day = '2026-01-10' ORDER BY source_tier"
            ).fetchall()
            self.assertEqual(slp_rows, [("goose_computed", 0), ("whoop_import", 1)])
            night_10 = aconn.execute("SELECT source_tier, slp_ep_scored FROM v_sleep_night WHERE day = '2026-01-10'").fetchone()
            night_11 = aconn.execute("SELECT source_tier, slp_ep_scored FROM v_sleep_night WHERE day = '2026-01-11'").fetchone()
            self.assertEqual(night_10, ("whoop_import", None))
            self.assertEqual(night_11, ("goose_computed", 910.0))

            # Journal collision: both kept, native wins is_preferred=1, no raw notes column
            j_rows = aconn.execute(
                "SELECT source_tier, answeredYes, is_preferred FROM v_journal_day ORDER BY source_tier"
            ).fetchall()
            self.assertEqual(j_rows, [("goose_native_journal", 1, 1), ("whoop_import", 0, 0)])
            j_cols = [d[0] for d in aconn.execute("SELECT * FROM v_journal_day LIMIT 0").description]
            self.assertNotIn("notes", j_cols)
            self.assertNotIn("question", j_cols)

            # Acquisition conflict = 1; v_acq_sample deduplicates shared HR second (3 HR tuples)
            # AND preserves exact repeated same-second R-R multiplicity = 2 (not 1, not 4!) across overlapping exports.
            self.assertEqual(aconn.execute("SELECT COUNT(*) FROM v_acq_conflict").fetchone()[0], 1)
            self.assertEqual(aconn.execute("SELECT COUNT(*) FROM v_acq_sample WHERE stream = 'hr'").fetchone()[0], 3)
            self.assertEqual(aconn.execute("SELECT COUNT(*) FROM v_acq_sample WHERE stream = 'rr'").fetchone()[0], 2)
            self.assertEqual(aconn.execute("SELECT COUNT(*) FROM v_acq_sample").fetchone()[0], 5)
            self.assertEqual(aconn.execute("SELECT COUNT(*) FROM main.acq_sample WHERE stream = 'rr'").fetchone()[0], 4)
            self.assertEqual(aconn.execute("SELECT COUNT(*) FROM main.acq_sample").fetchone()[0], 8)
        finally:
            aconn.close()

    # ------------------------------------------------------------------
    # M10: Provenance families (W5.2-W5.5) and Biohack JSON1 vs fallback
    # ------------------------------------------------------------------
    def test_M10_provenance_families_and_biohack_parity(self) -> None:
        core_db = self.root / "core.sqlite"
        bio_db = self.root / "bio.sqlite"
        build_core_db(
            core_db,
            wal_header=False,
            daily_rows=[
                {"deviceId": "my-whoop-noop", "day": "2026-01-10", "recovery": 72.0},
                {"deviceId": "my-whoop-noop", "day": "2026-01-11", "recovery": None},
            ],
            metric_rows=[
                ("my-whoop-noop", "2026-01-10", "hrv_lt_rmssd", 65.0),
                ("my-whoop-noop", "2026-01-10", "rhr_low5", 51.2),
                ("my-whoop-noop", "2026-01-10", "slp_engine", 2.0),
                ("my-whoop-noop", "2026-01-10", "slp_ep_scored", 880.0),
                ("my-whoop-noop", "2026-01-10", "slp_sri_q", 84.0),
                ("my-whoop-noop", "2026-01-10", "charge_model", 1.0),
                ("my-whoop-noop", "2026-01-10", "charge_reason", 0.0),
                ("my-whoop-noop", "2026-01-10", "charge_score_raw", 72.0),
                ("my-whoop-noop", "2026-01-10", "challenger_mad_dz_z", 0.4),
                ("my-whoop-noop", "2026-01-11", "charge_reason", 3.0),  # missing-Charge day!
                ("my-whoop-noop", "2026-01-10", "custom_unknown_metric", 42.0),
                ("my-whoop-noop", "2026-01-10", "another_other_key", 7.0),
            ],
            host_state=[
                ("charge.model.active", "recovery-v1"),
                ("sleep.engine.active", "v3"),
                ("sleep.epochs.v1:my-whoop-noop:1768000000", "SECRET_SIDECAR"),
            ],
        )
        build_biohack_db(
            bio_db,
            trials=[
                ("T-1", 1_768_000_000, _sample_trial_payload("T-1", "ACTIVE_STACK")),
                ("T-2", 1_768_086_400, _sample_trial_payload("T-2", "CONFIRMED")),
            ],
            evidence=[
                ("E-1", 1_768_086_400, {
                    "evidenceId": "E-1", "trialId": "T-2", "hypothesisId": "H-T-2",
                    "compound": "Mg L-Threonate", "doseMg": 144.0, "primaryMetric": "HRV",
                    "expectedDirection": "INCREASE", "verdict": "CONFIRMED",
                    "effect": {"pointEstimate": 4.2, "ciLower95": 1.1, "ciUpper95": 7.3},
                    "adherencePct": 95.0, "confounderOverlapPct": 5.0, "washoutCleanDays": 7,
                    "singleBlockWarning": True, "requiresCrossover": False,
                }),
            ],
            doses=[
                ("D-1", 1_768_000_000, {"id": "D-1", "compoundId": "magnesium", "compoundName": "Mg", "doseMg": 144.0}),
                ("D-2", 1_768_003_600, {"id": "D-2", "compoundId": "magnesium", "compoundName": "Mg", "doseMg": 144.0}),
            ],
            metabolic=[
                ("2026-01-10", {"date": "2026-01-10", "alcoholUnits": 1.5, "electrolytesMg": 1000.0, "confounders": ["ALCOHOL", "LATE_MEAL"], "rhrNadirOffsetHours": 3.5}),
            ],
        )
        nb = self.root / "m10.noopbak"
        build_noopbak(nb, core_db, biohack_db=bio_db)

        ws_json1 = self.root / "ws_json1"
        ws_py = self.root / "ws_py"
        rec_j = gb.cmd_ingest(noopbak=str(nb), acquisitions=[], out_dir_raw=str(ws_json1), _force_no_json1=False)
        rec_p = gb.cmd_ingest(noopbak=str(nb), acquisitions=[], out_dir_raw=str(ws_py), _force_no_json1=True)

        # Verify both workspaces pass verify.
        self.assertEqual(gb.cmd_verify_workspace(out_dir_raw=str(ws_json1), snapshot_id=None)["status"], "ok")
        self.assertEqual(gb.cmd_verify_workspace(out_dir_raw=str(ws_py), snapshot_id=None)["status"], "ok")

        # Check provenance family counts & W5.5 constant.
        qs, _ = gb.cmd_query_summary(out_dir_raw=str(ws_json1), snapshot_id=None)
        prov = qs["core"]["provenance"]
        self.assertEqual(prov["w5_2"], {"keys": 2, "days": 1})
        self.assertEqual(prov["w5_3"], {"keys": 3, "days": 1})
        self.assertEqual(prov["w5_4"], {"keys": 4, "days": 2})
        self.assertEqual(prov["w5_5"], "derived_on_read_not_stored")
        self.assertEqual(prov["other_keys"], 2)

        # Compare JSON1 vs Python-fallback row for row across ALL 5 biohack views!
        c_j = gb.open_analytics(ws_json1 / "snapshots" / rec_j["snapshot"])
        c_p = gb.open_analytics(ws_py / "snapshots" / rec_p["snapshot"])
        try:
            for view in ("v_trial", "v_trial_observation", "v_evidence", "v_dose_day", "v_metabolic_day"):
                rows_j = sorted(c_j.execute(f"SELECT * FROM {view}").fetchall())
                rows_p = sorted(c_p.execute(f"SELECT * FROM {view}").fetchall())
                self.assertEqual(rows_j, rows_p, f"Mismatch in {view}")
                self.assertGreater(len(rows_j), 0)

            # Missing-Charge day preserved with charge_reason=3.0 and score NULL.
            miss_row = c_j.execute(
                "SELECT charge_reason, charge_score_raw, recovery_computed FROM v_charge_day WHERE day = '2026-01-11'"
            ).fetchone()
            self.assertEqual(miss_row, (3.0, None, None))

            # v_core_state excludes sleep.epochs.v1:* sidecar.
            state_keys = {r[0] for r in c_j.execute("SELECT key FROM v_core_state").fetchall()}
            self.assertEqual(state_keys, {"charge.model.active", "sleep.engine.active"})
        finally:
            c_j.close()
            c_p.close()

    # ------------------------------------------------------------------
    # M11: MCP config JSON/TOML, 0600, TTY guard, D6 namespaces, D9 stale
    # ------------------------------------------------------------------
    def test_M11_mcp_config_and_device_namespaces(self) -> None:
        bridge_dir = gb.REPO_ROOT / "tools" / "mac_bridge"
        before_repo_files = sorted(p.relative_to(bridge_dir).as_posix() for p in bridge_dir.rglob("*") if p.is_file())
        fake_bin = _make_executable_stub(self.root / "noop-local-access")

        # 1. Default my-whoop + my-whoop-noop -> omits NOOP_DEVICE_ID
        db1 = self.root / "c1.sqlite"
        build_core_db(
            db1, wal_header=False,
            daily_rows=[
                {"deviceId": "my-whoop", "day": "2026-01-10", "recovery": 70.0},
                {"deviceId": "my-whoop-noop", "day": "2026-01-10", "recovery": 71.0},
            ],
        )
        nb1 = self.root / "nb1.noopbak"
        build_noopbak(nb1, db1)
        ws1 = self.root / "ws1"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb1), "--out", str(ws1)])
        self.assertEqual(rc, 0, err)
        sid1 = json.loads(out)["snapshot"]
        sdir1 = ws1 / "snapshots" / sid1

        # claude-json
        rc, out, err = run_cli(["mcp-config", "--out", str(ws1), "--binary", str(fake_bin), "--format", "claude-json"])
        self.assertEqual(rc, 0, err)
        res_j = json.loads(out)
        self.assertEqual(res_j["written_relative"], "mcp/noop.mcp.json")
        self.assertTrue(res_j["uses_default_device"])
        self.assertEqual(res_j["placeholder_config"]["mcpServers"]["noop"]["env"]["NOOP_DB_PATH"], "<GOOSE_BRIDGE_SNAPSHOT>/core/noop-core.sqlite")
        self.assertNotIn(str(self.root), out)

        mcp_json_path = sdir1 / "mcp" / "noop.mcp.json"
        self.assertEqual(stat.S_IMODE(os.lstat(str(mcp_json_path)).st_mode), 0o600)
        parsed_json = json.loads(mcp_json_path.read_text(encoding="utf-8"))
        srv = parsed_json["mcpServers"]["noop"]
        self.assertEqual(srv["args"], ["mcp"])
        self.assertEqual(srv["env"]["NOOP_DB_PATH"], str((sdir1 / "core" / "noop-core.sqlite").resolve()))
        self.assertNotIn("NOOP_DEVICE_ID", srv["env"])

        # codex-toml
        rc, out, err = run_cli(["mcp-config", "--out", str(ws1), "--binary", str(fake_bin), "--format", "codex-toml"])
        self.assertEqual(rc, 0, err)
        mcp_toml_path = sdir1 / "mcp" / "noop.codex.toml"
        self.assertEqual(stat.S_IMODE(os.lstat(str(mcp_toml_path)).st_mode), 0o600)
        parsed_toml = tomllib.loads(mcp_toml_path.read_text(encoding="utf-8"))
        self.assertEqual(parsed_toml["mcp_servers"]["noop"]["args"], ["mcp"])
        self.assertEqual(parsed_toml["mcp_servers"]["noop"]["env"]["NOOP_DB_PATH"], str((sdir1 / "core" / "noop-core.sqlite").resolve()))

        # --reveal on non-TTY stdout -> REVEAL_REQUIRES_TTY
        rc, out, err = run_cli(["mcp-config", "--out", str(ws1), "--binary", str(fake_bin), "--reveal"])
        self._assert_refused(rc, out, err, "REVEAL_REQUIRES_TTY")

        # D9: Ingesting a new snapshot into ws1 reports mcp_config_stale: true
        db1_v2 = self.root / "c1_v2.sqlite"
        build_core_db(db1_v2, wal_header=False, daily_rows=[{"deviceId": "my-whoop", "day": "2026-01-12", "recovery": 88.0}])
        nb1_v2 = self.root / "nb1_v2.noopbak"
        build_noopbak(nb1_v2, db1_v2)
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb1_v2), "--out", str(ws1)])
        self.assertEqual(rc, 0, err)
        self.assertTrue(json.loads(out)["mcp_config_stale"])

        # 2. Two -noop namespaces -> AMBIGUOUS_DEVICE; resolved by --device-alias
        db2 = self.root / "c2.sqlite"
        build_core_db(
            db2, wal_header=False,
            daily_rows=[
                {"deviceId": "strapA-noop", "day": "2026-01-10", "recovery": 70.0},
                {"deviceId": "strapB-noop", "day": "2026-01-10", "recovery": 72.0},
            ],
        )
        nb2 = self.root / "nb2.noopbak"
        build_noopbak(nb2, db2)
        ws2 = self.root / "ws2"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb2), "--out", str(ws2)])
        self.assertEqual(rc, 0, err)
        sid2 = json.loads(out)["snapshot"]
        rc, out, err = run_cli(["mcp-config", "--out", str(ws2), "--binary", str(fake_bin)])
        self._assert_refused(rc, out, err, "AMBIGUOUS_DEVICE")

        rc, out, err = run_cli(["mcp-config", "--out", str(ws2), "--binary", str(fake_bin), "--device-alias", "device-1"])
        self.assertEqual(rc, 0, err)
        parsed2 = json.loads((ws2 / "snapshots" / sid2 / "mcp" / "noop.mcp.json").read_text(encoding="utf-8"))
        self.assertEqual(parsed2["mcpServers"]["noop"]["env"]["NOOP_DEVICE_ID"], "strapA")

        # 3. Split namespace (my-whoop imported + strapC-noop computed) -> AMBIGUOUS_DEVICE unless --device-alias (D6)
        db3 = self.root / "c3.sqlite"
        build_core_db(
            db3, wal_header=False,
            daily_rows=[
                {"deviceId": "my-whoop", "day": "2026-01-10", "recovery": 70.0},
                {"deviceId": "strapC-noop", "day": "2026-01-11", "recovery": 75.0},
            ],
        )
        nb3 = self.root / "nb3.noopbak"
        build_noopbak(nb3, db3)
        ws3 = self.root / "ws3"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb3), "--out", str(ws3)])
        self.assertEqual(rc, 0, err)
        rc, out, err = run_cli(["mcp-config", "--out", str(ws3), "--binary", str(fake_bin)])
        self._assert_refused(rc, out, err, "AMBIGUOUS_DEVICE")

        # 4. Missing binary (explicit nonexistent --binary AND absent from PATH) -> closed refusal BINARY_NOT_FOUND
        rc, out, err = run_cli(["mcp-config", "--out", str(ws1), "--binary", str(self.root / "no-such-binary")])
        self._assert_refused(rc, out, err, "BINARY_NOT_FOUND")
        with mock.patch.dict(os.environ, {"PATH": ""}):
            rc, out, err = run_cli(["mcp-config", "--out", str(ws1)])
            self._assert_refused(rc, out, err, "BINARY_NOT_FOUND")

        # Repo tools/mac_bridge untouched.
        after_repo_files = sorted(p.relative_to(bridge_dir).as_posix() for p in bridge_dir.rglob("*") if p.is_file())
        self.assertEqual(before_repo_files, after_repo_files)

    # ------------------------------------------------------------------
    # M12: Zero network, AST purity, DuckDB adapter, idempotence, tamper, enum
    # ------------------------------------------------------------------
    def test_M12_purity_zero_network_duckdb_idempotence_tamper(self) -> None:
        src_path = Path(gb.__file__).resolve()
        bridge_dir = src_path.parent
        prod_py_files = sorted(
            p for p in bridge_dir.rglob("*.py")
            if not p.name.startswith("test_")
        )
        prod_names = {p.name for p in prod_py_files}
        for expected_mod in (
            "goose_bridge.py",
            "guard.py",
            "archive.py",
            "views.py",
            "analytics_db.py",
            "mcp_config.py",
            "selftest.py",
        ):
            self.assertIn(expected_mod, prod_names)

        # Anti-regression line ceiling: goose_bridge.py stays <= 1,000 lines.
        entrypoint_lines = len(src_path.read_text(encoding="utf-8").splitlines())
        self.assertLessEqual(
            entrypoint_lines,
            1000,
            f"goose_bridge.py regressed to {entrypoint_lines} lines (ceiling: 1000)",
        )

        # 1. AST scan across ALL production .py files under tools/mac_bridge/:
        #    banned imports never imported; duckdb never imported at top level and
        #    imported inside EXACTLY one bridge function (analytics_db._load_duckdb_module).
        banned = {"socket", "urllib", "http", "ssl", "ftplib", "smtplib", "requests", "subprocess", "asyncio", "webbrowser", "shutil"}
        bridge_duckdb_sites: List[Tuple[str, Optional[str]]] = []
        all_duckdb_sites: List[Tuple[str, Optional[str]]] = []
        found_codes: List[str] = []

        for py_path in prod_py_files:
            rel_name = py_path.relative_to(bridge_dir).as_posix()
            tree = ast.parse(py_path.read_text(encoding="utf-8"), filename=rel_name)

            class _ImportVisitor(ast.NodeVisitor):
                def __init__(self, fname: str) -> None:
                    self.fname = fname
                    self.func_stack: List[str] = []

                def visit_FunctionDef(self, node: ast.FunctionDef) -> None:
                    self.func_stack.append(node.name)
                    self.generic_visit(node)
                    self.func_stack.pop()

                def visit_AsyncFunctionDef(self, node: ast.AsyncFunctionDef) -> None:
                    self.func_stack.append(node.name)
                    self.generic_visit(node)
                    self.func_stack.pop()

                def visit_Import(self, node: ast.Import) -> None:
                    for alias in node.names:
                        top = alias.name.split(".")[0]
                        if top in banned:
                            raise AssertionError(f"Banned import {alias.name} in {self.fname}")
                        if top == "duckdb":
                            site = (self.fname, self.func_stack[-1] if self.func_stack else None)
                            all_duckdb_sites.append(site)
                            if self.fname != "imu_replay.py":
                                bridge_duckdb_sites.append(site)

                def visit_ImportFrom(self, node: ast.ImportFrom) -> None:
                    if node.module:
                        top = node.module.split(".")[0]
                        if top in banned:
                            raise AssertionError(f"Banned from-import {node.module} in {self.fname}")
                        if top == "duckdb":
                            site = (self.fname, self.func_stack[-1] if self.func_stack else None)
                            all_duckdb_sites.append(site)
                            if self.fname != "imu_replay.py":
                                bridge_duckdb_sites.append(site)

            _ImportVisitor(rel_name).visit(tree)

            # 2. Every RefusalError("...") / refuse("...") literal belongs to closed REFUSAL_CODES enum.
            for node in ast.walk(tree):
                if isinstance(node, ast.Call):
                    fn = node.func
                    fname = fn.id if isinstance(fn, ast.Name) else (fn.attr if isinstance(fn, ast.Attribute) else None)
                    if fname in ("RefusalError", "refuse") and node.args:
                        arg0 = node.args[0]
                        if isinstance(arg0, ast.Constant) and isinstance(arg0.value, str):
                            found_codes.append(arg0.value)
                            self.assertIn(arg0.value, gb.REFUSAL_CODES, f"Unknown refusal {arg0.value!r} in {rel_name}")

        for fname, fn_name in all_duckdb_sites:
            self.assertIsNotNone(fn_name, f"Top-level duckdb import forbidden in {fname}")
        self.assertEqual(bridge_duckdb_sites, [("analytics_db.py", "_load_duckdb_module")])
        self.assertGreater(len(found_codes), 20)

        # 3. Runtime socket trap across the entire pipeline!
        core_db = self.root / "core.sqlite"
        build_core_db(core_db, wal_header=True, daily_rows=[{"deviceId": "my-whoop", "day": "2026-01-10", "recovery": 75.0}])
        nb = self.root / "m12.noopbak"
        build_noopbak(nb, core_db)
        acq = self.root / "m12_acq.zip"
        build_acquisition_zip(acq, rows=[(1_768_000_010, "hr", 62, None, "phone-receipt", 1_768_000_010_010)])
        ws = self.root / "ws"
        fake_bin = _make_executable_stub(self.root / "noop-local-access")

        def _deny_socket(*_a: Any, **_kw: Any) -> Any:
            raise AssertionError("Network socket forbidden")

        with mock.patch.object(socket, "socket", side_effect=_deny_socket):
            # DuckDB absent -> duckdb: unavailable, exit 0
            with mock.patch.dict(sys.modules, {"duckdb": None}):
                rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--acquisition", str(acq), "--out", str(ws), "--duckdb"])
                self.assertEqual(rc, 0, err)
                rec1 = json.loads(out)
                self.assertEqual(rec1["duckdb"], "unavailable")

            # Re-ingest is idempotent (same snapshot id, already_staged=True)
            rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--acquisition", str(acq), "--out", str(ws)])
            self.assertEqual(rc, 0, err)
            rec2 = json.loads(out)
            self.assertTrue(rec2["already_staged"])
            self.assertEqual(rec2["snapshot"], rec1["snapshot"])

            rc, out, err = run_cli(["verify", "--out", str(ws)])
            self.assertEqual(rc, 0, err)
            rc, out, err = run_cli(["query-summary", "--out", str(ws)])
            self.assertEqual(rc, 0, err)
            rc, out, err = run_cli(["mcp-config", "--out", str(ws), "--binary", str(fake_bin)])
            self.assertEqual(rc, 0, err)
            rc, out, err = run_cli(["selftest"])
            self.assertEqual(rc, 0, err)
            self.assertEqual(json.loads(out)["selftest"], "ok")

        # 4. Fake duckdb module receives autoload-off config and equal row counts; verify checks counts.
        duck_configs_seen: List[Dict[str, Any]] = []
        duck_tables: Dict[str, List[Tuple[Any, ...]]] = {}

        class _FakeDuckConn:
            def __init__(self, path: str, read_only: bool = False) -> None:
                self._path = Path(path)
                if not read_only:
                    self._path.write_bytes(b"FAKE_DUCKDB_V1")

            def execute(self, sql: str) -> Any:
                m_create = re.match(r'CREATE TABLE "([^"]+)"', sql)
                if m_create:
                    duck_tables[m_create.group(1)] = []
                    return self
                m_cnt = re.match(r'SELECT COUNT\(\*\) FROM "([^"]+)"', sql)
                if m_cnt:
                    tname = m_cnt.group(1)
                    self._last = (len(duck_tables.get(tname, [])),)
                    return self
                return self

            def executemany(self, sql: str, rows: Sequence[Tuple[Any, ...]]) -> None:
                m_ins = re.match(r'INSERT INTO "([^"]+)"', sql)
                assert m_ins is not None
                duck_tables[m_ins.group(1)].extend(rows)

            def fetchone(self) -> Tuple[Any, ...]:
                return self._last

            def close(self) -> None:
                pass

        fake_duck = types.ModuleType("duckdb")

        def _fake_connect(path: str, read_only: bool = False, config: Optional[Dict[str, Any]] = None) -> _FakeDuckConn:
            duck_configs_seen.append(dict(config or {}))
            return _FakeDuckConn(path, read_only=read_only)

        fake_duck.connect = _fake_connect  # type: ignore[attr-defined]
        ws_duck = self.root / "ws_duck"
        with mock.patch.dict(sys.modules, {"duckdb": fake_duck}):
            rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--acquisition", str(acq), "--out", str(ws_duck), "--duckdb"])
            self.assertEqual(rc, 0, err)
            rec_d = json.loads(out)
            self.assertEqual(rec_d["duckdb"], "mirrored")
            self.assertEqual(duck_configs_seen[0], {
                "autoinstall_known_extensions": False,
                "autoload_known_extensions": False,
            })
            self.assertEqual(len(duck_tables["v_day"]), 1)
            self.assertEqual(len(duck_tables["acq_sample"]), 1)

            rc, out, err = run_cli(["verify", "--out", str(ws_duck)])
            self.assertEqual(rc, 0, err)
            self.assertEqual(json.loads(out)["duckdb"], "ok")

        # 5. Flipping one byte of a staged file -> verify exits 3 with WORKSPACE_TAMPERED.
        sdir = ws / "snapshots" / rec1["snapshot"]
        core_staged = sdir / "core" / "noop-core.sqlite"
        os.chmod(str(sdir / "core"), 0o700)
        os.chmod(str(core_staged), 0o600)
        b = bytearray(core_staged.read_bytes())
        b[-1] ^= 0x01
        core_staged.write_bytes(bytes(b))
        os.chmod(str(core_staged), 0o400)
        os.chmod(str(sdir / "core"), 0o500)

        rc, out, err = run_cli(["verify", "--out", str(ws)])
        self._assert_refused(rc, out, err, "WORKSPACE_TAMPERED", exit_code=3)

    # ------------------------------------------------------------------
    # P2 #5: open.sql works from any working directory (URI-escaped absolute paths)
    # ------------------------------------------------------------------
    def test_P2_05_open_sql_works_from_different_cwd(self) -> None:
        core_db = self.root / "core.sqlite"
        bio_db = self.root / "bio.sqlite"
        ledger_db = self.root / "ledger.db"
        build_core_db(
            core_db,
            wal_header=False,
            daily_rows=[
                {"deviceId": "my-whoop", "day": "2026-01-10", "recovery": 78.0},
                {"deviceId": "my-whoop-noop", "day": "2026-01-11", "recovery": 82.0},
            ],
            journal_rows=[
                {"deviceId": "noop-journal", "day": "2026-01-10", "question": "Hydrated?", "answeredYes": 1},
            ],
        )
        build_biohack_db(
            bio_db,
            trials=[("T-1", 1_768_000_100, _sample_trial_payload("T-1", "ACTIVE_STACK"))],
        )
        build_link_ledger_db(ledger_db)
        nb = self.root / "nb.noopbak"
        build_noopbak(nb, core_db, biohack_db=bio_db, ledger_db=ledger_db)
        acq = self.root / "acq.zip"
        build_acquisition_zip(
            acq,
            rows=[(1_768_000_010, "hr", 62, None, "phone-receipt", 1_768_000_010_015)],
        )

        # Workspace path with space, '#', and apostrophe to verify URI escaping.
        ws = self.root / "ws #1 'quoted'"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--acquisition", str(acq), "--out", str(ws)])
        self.assertEqual(rc, 0, err)
        sid = json.loads(out)["snapshot"]
        sdir = ws / "snapshots" / sid
        open_sql_path = sdir / "open.sql"
        analytics_path = sdir / "analytics.sqlite"

        open_sql_text = open_sql_path.read_text(encoding="utf-8")
        self.assertNotIn(".staging-", open_sql_text)
        self.assertNotIn("ATTACH DATABASE 'file:core/", open_sql_text)
        self.assertIn("file:///", open_sql_text)
        self.assertIn("%23", open_sql_text)
        self.assertIn("%20", open_sql_text)

        other_cwd = self.root / "unrelated_cwd"
        other_cwd.mkdir()

        # 1. Execute open.sql via Python sqlite3 from a DIFFERENT working directory.
        orig_cwd = os.getcwd()
        try:
            os.chdir(str(other_cwd))
            conn = sqlite3.connect(f"{analytics_path.resolve().as_uri()}?mode=ro&immutable=1", uri=True)
            try:
                conn.create_function(
                    "sha3",
                    1,
                    lambda x: hashlib.sha3_256(str(x).encode("utf-8")).digest() if x is not None else None,
                    deterministic=True,
                )
                # Strip PRAGMA query_only for executescript? No, PRAGMA query_only is at the very end!
                conn.executescript(open_sql_text)
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM v_day").fetchone()[0], 2)
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM v_trial").fetchone()[0], 1)
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM v_acq_sample").fetchone()[0], 1)
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM ledger.linkLedger").fetchone()[0], 1)
            finally:
                conn.close()
        finally:
            os.chdir(orig_cwd)

        # 2. If system sqlite3 CLI is installed, execute the exact README command from other_cwd.
        sqlite3_bin = shutil.which("sqlite3")
        if sqlite3_bin is not None:
            proc = subprocess.run(
                [
                    sqlite3_bin,
                    "-batch",
                    "-noheader",
                    "-readonly",
                    "-init",
                    str(open_sql_path),
                    str(analytics_path),
                    "SELECT (SELECT COUNT(*) FROM v_day), (SELECT COUNT(*) FROM v_trial), (SELECT COUNT(*) FROM v_acq_sample), (SELECT COUNT(*) FROM ledger.linkLedger);",
                ],
                cwd=str(other_cwd),
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, f"stdout={proc.stdout!r} stderr={proc.stderr!r}")
            self.assertIn("2|1|1|1", proc.stdout.strip())

    # ------------------------------------------------------------------
    # P2 #6: KeyboardInterrupt cleans .staging-* and preserves published snapshots
    # ------------------------------------------------------------------
    def test_P2_06_keyboard_interrupt_cleans_staging(self) -> None:
        core_db = self.root / "core.sqlite"
        build_core_db(core_db, wal_header=False, daily_rows=[{"deviceId": "my-whoop", "day": "2026-01-10", "recovery": 70.0}])
        nb = self.root / "nb.noopbak"
        build_noopbak(nb, core_db)

        # 1. KeyboardInterrupt before publish -> REFUSED: INTERRUPTED and zero .staging-* leftovers
        ws1 = self.root / "ws_interrupt_before"
        with mock.patch.object(gb, "_build_analytics_sqlite", side_effect=KeyboardInterrupt):
            rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--out", str(ws1)])
        self._assert_refused(rc, out, err, "INTERRUPTED")
        self.assertEqual([p for p in ws1.iterdir() if p.name.startswith(".staging-")], [])
        self.assertEqual(list((ws1 / "snapshots").iterdir()), [])

        # 2. KeyboardInterrupt AFTER atomic rename -> REFUSED: INTERRUPTED, published snapshot stays intact
        ws2 = self.root / "ws_interrupt_after"
        with mock.patch.object(gb, "_recheck_input_fingerprints", side_effect=KeyboardInterrupt):
            rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--out", str(ws2)])
        self._assert_refused(rc, out, err, "INTERRUPTED")
        self.assertEqual([p for p in ws2.iterdir() if p.name.startswith(".staging-")], [])
        published_snaps = list((ws2 / "snapshots").iterdir())
        self.assertEqual(len(published_snaps), 1)
        self.assertTrue((published_snaps[0] / "BRIDGE_MANIFEST.json").is_file())

    # ------------------------------------------------------------------
    # P2-A: MCP snippet generation includes NOOP_BIOHACK_DB_PATH & WAL sealing
    # ------------------------------------------------------------------
    def test_P2A_mcp_config_includes_biohack_db_path_and_wal_normalisation(self) -> None:
        fake_bin = _make_executable_stub(self.root / "noop-local-access")

        # Build core DB with non-default Android strap id + WAL-header biohack DB.
        core_db = self.root / "p2a_core.sqlite"
        bio_db = self.root / "p2a_bio.sqlite"
        build_core_db(
            core_db,
            wal_header=True,
            daily_rows=[
                {"deviceId": "whoop-android-1-noop", "day": "2026-01-10", "recovery": 79.0},
            ],
        )
        build_biohack_db(
            bio_db,
            trials=[("T-1", 1_768_000_000, _sample_trial_payload("T-1", "ACTIVE_STACK"))],
        )
        # Convert bio_db to WAL header (18, 19 == 2) without sidecars to simulate WAL-mode backup.
        bconn = sqlite3.connect(str(bio_db))
        try:
            bconn.execute("PRAGMA journal_mode = WAL;")
            bconn.execute("PRAGMA wal_checkpoint(TRUNCATE);")
            bconn.commit()
        finally:
            bconn.close()
        for suf in gb.SIDECAR_SUFFIXES:
            sp = Path(str(bio_db) + suf)
            if sp.exists():
                sp.unlink()
        self.assertEqual(bio_db.read_bytes()[18:20], b"\x02\x02")

        nb = self.root / "p2a_with_bio.noopbak"
        build_noopbak(nb, core_db, biohack_db=bio_db)
        ws = self.root / "ws_p2a"

        rc, out, err = run_cli(["ingest", "--noopbak", str(nb), "--out", str(ws)])
        self.assertEqual(rc, 0, err)
        rec = json.loads(out)
        self.assertTrue(rec["core_normalised"])
        self.assertTrue(rec["biohack_normalised"])

        sdir = ws / "snapshots" / rec["snapshot"]
        bio_staged = sdir / "biohack" / "goose_biohack.sqlite"
        # Normalized to journal_mode=DELETE (header bytes 18:20 == 1,1) and sealed 0400/0500.
        self.assertEqual(bio_staged.read_bytes()[18:20], b"\x01\x01")
        self.assertEqual(stat.S_IMODE(os.lstat(str(bio_staged)).st_mode), 0o400)
        self.assertEqual(stat.S_IMODE(os.lstat(str(sdir / "biohack")).st_mode), 0o500)
        # Plain mode=ro open (without immutable=1) succeeds with zero sidecars created.
        ro_bio = sqlite3.connect(f"{bio_staged.resolve().as_uri()}?mode=ro", uri=True)
        try:
            self.assertEqual(ro_bio.execute("SELECT COUNT(*) FROM trials").fetchone()[0], 1)
        finally:
            ro_bio.close()
        for suf in gb.SIDECAR_SUFFIXES:
            self.assertFalse(os.path.lexists(str(bio_staged) + suf))

        # claude-json includes NOOP_DB_PATH, NOOP_BIOHACK_DB_PATH, and NOOP_DEVICE_ID.
        rc, out, err = run_cli(["mcp-config", "--out", str(ws), "--binary", str(fake_bin), "--format", "claude-json"])
        self.assertEqual(rc, 0, err)
        res_j = json.loads(out)
        self.assertTrue(res_j["has_biohack_db"])
        self.assertFalse(res_j["uses_default_device"])
        ph_env = res_j["placeholder_config"]["mcpServers"]["noop"]["env"]
        self.assertEqual(ph_env["NOOP_DB_PATH"], "<GOOSE_BRIDGE_SNAPSHOT>/core/noop-core.sqlite")
        self.assertEqual(ph_env["NOOP_BIOHACK_DB_PATH"], "<GOOSE_BRIDGE_SNAPSHOT>/biohack/goose_biohack.sqlite")
        self.assertEqual(ph_env["NOOP_DEVICE_ID"], "<DEVICE_ID>")
        self.assertNotIn(str(self.root), out)
        self.assertNotIn("whoop-android-1", out)

        mcp_json = json.loads((sdir / "mcp" / "noop.mcp.json").read_text(encoding="utf-8"))
        real_env = mcp_json["mcpServers"]["noop"]["env"]
        self.assertEqual(real_env["NOOP_DB_PATH"], str((sdir / "core" / "noop-core.sqlite").resolve()))
        self.assertEqual(real_env["NOOP_BIOHACK_DB_PATH"], str(bio_staged.resolve()))
        self.assertEqual(real_env["NOOP_DEVICE_ID"], "whoop-android-1")

        # codex-toml includes NOOP_DB_PATH, NOOP_BIOHACK_DB_PATH, and NOOP_DEVICE_ID.
        rc, out, err = run_cli(["mcp-config", "--out", str(ws), "--binary", str(fake_bin), "--format", "codex-toml"])
        self.assertEqual(rc, 0, err)
        res_t = json.loads(out)
        self.assertTrue(res_t["has_biohack_db"])
        self.assertIn("NOOP_BIOHACK_DB_PATH = \"<GOOSE_BRIDGE_SNAPSHOT>/biohack/goose_biohack.sqlite\"", res_t["placeholder_config"])
        self.assertNotIn(str(self.root), out)
        self.assertNotIn("whoop-android-1", out)

        parsed_toml = tomllib.loads((sdir / "mcp" / "noop.codex.toml").read_text(encoding="utf-8"))
        toml_env = parsed_toml["mcp_servers"]["noop"]["env"]
        self.assertEqual(toml_env["NOOP_DB_PATH"], str((sdir / "core" / "noop-core.sqlite").resolve()))
        self.assertEqual(toml_env["NOOP_BIOHACK_DB_PATH"], str(bio_staged.resolve()))
        self.assertEqual(toml_env["NOOP_DEVICE_ID"], "whoop-android-1")

        # Snapshot WITHOUT biohack DB omits NOOP_BIOHACK_DB_PATH cleanly.
        nb_no_bio = self.root / "p2a_no_bio.noopbak"
        build_noopbak(nb_no_bio, core_db)
        ws_no_bio = self.root / "ws_p2a_no_bio"
        rc, out, err = run_cli(["ingest", "--noopbak", str(nb_no_bio), "--out", str(ws_no_bio)])
        self.assertEqual(rc, 0, err)
        rec_nb = json.loads(out)
        self.assertFalse(rec_nb["biohack_normalised"])
        sdir_nb = ws_no_bio / "snapshots" / rec_nb["snapshot"]

        rc, out, err = run_cli(["mcp-config", "--out", str(ws_no_bio), "--binary", str(fake_bin), "--format", "claude-json"])
        self.assertEqual(rc, 0, err)
        res_nb = json.loads(out)
        self.assertFalse(res_nb["has_biohack_db"])
        self.assertNotIn("NOOP_BIOHACK_DB_PATH", res_nb["placeholder_config"]["mcpServers"]["noop"]["env"])
        mcp_json_nb = json.loads((sdir_nb / "mcp" / "noop.mcp.json").read_text(encoding="utf-8"))
        self.assertNotIn("NOOP_BIOHACK_DB_PATH", mcp_json_nb["mcpServers"]["noop"]["env"])


if __name__ == "__main__":
    unittest.main()
