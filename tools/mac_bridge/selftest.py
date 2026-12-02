"""Synthetic end-to-end selftest DB/ZIP harness for Goose Mac Bridge (W6.4, #1).

Separated from production CLI code. Pure Python 3 standard library only
(zero network, zero subprocess, zero shutil).
"""

from __future__ import annotations

import hashlib
import json
import os
import sqlite3
import stat
import tempfile
import zipfile
from pathlib import Path
from typing import Any, Callable, Dict

if __package__:
    from .archive import (
        ACQ_CSV_HEADER,
        ACQ_FORMAT_ID,
        LINK_LEDGER_FORMAT_ID,
        NOOPBAK_CORE_ENTRY,
        NOOPBAK_MANIFEST_ENTRY,
    )
    from .guard import (
        REPO_ROOT,
        SIDECAR_SUFFIXES,
        RefusalError,
        _is_within,
        _output_gate_scan,
        _validate_leaf,
        refuse,
        render_redacted_json,
        validate_out_dir,
    )
else:
    from archive import (
        ACQ_CSV_HEADER,
        ACQ_FORMAT_ID,
        LINK_LEDGER_FORMAT_ID,
        NOOPBAK_CORE_ENTRY,
        NOOPBAK_MANIFEST_ENTRY,
    )
    from guard import (
        REPO_ROOT,
        SIDECAR_SUFFIXES,
        RefusalError,
        _is_within,
        _output_gate_scan,
        _validate_leaf,
        refuse,
        render_redacted_json,
        validate_out_dir,
    )


def _selftest_build_core_db(path: Path, *, wal_header: bool = True, with_migrations: bool = True) -> None:
    conn = sqlite3.connect(str(path))
    try:
        if with_migrations:
            conn.execute("CREATE TABLE grdb_migrations (identifier TEXT NOT NULL PRIMARY KEY)")
            conn.execute("INSERT INTO grdb_migrations (identifier) VALUES ('v92-ts-source')")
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
        conn.execute(
            "INSERT INTO dailyMetric (deviceId, day, totalSleepMin, restingHr, avgHrv, recovery, strain) "
            "VALUES ('my-whoop', '2026-01-10', 450, 52, 68.0, 74.0, 12.0)"
        )
        conn.execute(
            "INSERT INTO dailyMetric (deviceId, day, totalSleepMin, restingHr, avgHrv, recovery, strain) "
            "VALUES ('my-whoop-noop', '2026-01-10', 445, 53, 66.0, 72.0, 11.5)"
        )
        conn.execute(
            "INSERT INTO metricSeries VALUES ('my-whoop-noop', '2026-01-10', 'hrv_lt_rmssd', 66.0)"
        )
        conn.execute(
            "INSERT INTO metricSeries VALUES ('my-whoop-noop', '2026-01-10', 'slp_ep_scored', 890.0)"
        )
        conn.execute(
            "INSERT INTO metricSeries VALUES ('my-whoop-noop', '2026-01-10', 'charge_score_raw', 72.0)"
        )
        conn.execute(
            "INSERT INTO coreHostState VALUES ('charge.model.active', 'recovery-v1')"
        )
        conn.commit()
        if wal_header:
            conn.execute("PRAGMA journal_mode = WAL;")
            conn.execute("PRAGMA wal_checkpoint(TRUNCATE);")
            conn.commit()
    finally:
        conn.close()
    if wal_header:
        for suf in SIDECAR_SUFFIXES:
            sp = Path(str(path) + suf)
            if sp.exists():
                sp.unlink()


def _selftest_build_acq_zip(path: Path, *, tamper_csv: bool = False, inject_mac: bool = False) -> None:
    from_s = 1_768_000_000
    to_s = from_s + 86_400
    csv_lines = [",".join(ACQ_CSV_HEADER)]
    csv_lines.append(f"{from_s},2026-01-10T00:00:00Z,hr,62,,phone-receipt,{(from_s * 1000) + 12}")
    csv_lines.append(f"{from_s},2026-01-10T00:00:00Z,rr,,968,phone-receipt,{(from_s * 1000) + 15}")
    csv_bytes = ("\n".join(csv_lines) + "\n").encode("utf-8")

    ledger_dict: Dict[str, Any] = {
        "format": LINK_LEDGER_FORMAT_ID,
        "schema_version": 2,
        "record_count": 1,
        "records": [
            {
                "link_id": "link-1",
                "started_at_ms": from_s * 1000,
                "ended_at_ms": (from_s + 60) * 1000,
                "redacted_device_id": "AA:BB:CC:DD:EE:FF" if inject_mac else "whoop-redacted",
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
        ],
    }
    ledger_bytes = (json.dumps(ledger_dict, sort_keys=True) + "\n").encode("utf-8")
    schema_bytes = (
        json.dumps(
            {
                "schema_version": 1,
                "csv_file": "hr_rr_24h.csv",
                "vocabulary": "open-mhealth",
                "columns": [{"name": c} for c in ACQ_CSV_HEADER],
            },
            sort_keys=True,
        )
        + "\n"
    ).encode("utf-8")

    files_payload = {
        "hr_rr_24h.csv": csv_bytes,
        "ledger.json": ledger_bytes,
        "schema.json": schema_bytes,
    }
    manifest = {
        "app_version": "1.0.0",
        "counts": {"hr": 1, "hr_alt": 0, "rr": 1},
        "coverage": None,
        "files": {
            k: {"bytes": len(v), "sha256": hashlib.sha256(v).hexdigest()}
            for k, v in files_payload.items()
        },
        "format": ACQ_FORMAT_ID,
        "ledger_formats": {
            "ledger.json": LINK_LEDGER_FORMAT_ID,
            "offload_ledger.json": None,
        },
        "redaction": {
            "leak_classes": ["colon_mac", "hyphen_mac", "whoop_serial", "bare_whoop_serial"],
            "result": "clean",
            "scanner": "link-ledger-redactor",
        },
        "schema_version": 1,
        "ts_source_counts": {
            "hr": {"phone-receipt": 1},
            "hr_alt": {},
            "rr": {"phone-receipt": 1},
        },
        "window": {"from_unix_s": from_s, "to_unix_s": to_s},
    }
    manifest_bytes = (json.dumps(manifest, sort_keys=True) + "\n").encode("utf-8")
    if tamper_csv:
        files_payload["hr_rr_24h.csv"] = csv_bytes.replace(b",62,", b",63,")

    with zipfile.ZipFile(str(path), "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, data in files_payload.items():
            zf.writestr(name, data)
        zf.writestr("manifest.json", manifest_bytes)


def run_selftest(
    *,
    cmd_ingest_fn: Callable[..., Dict[str, Any]],
    cmd_verify_archive_fn: Callable[..., Dict[str, Any]],
    cmd_verify_workspace_fn: Callable[..., Dict[str, Any]],
    cmd_query_summary_fn: Callable[..., Any],
    cmd_mcp_config_fn: Callable[..., Any],
) -> Dict[str, Any]:
    """Run all 16 synthetic round-trip and threat-class falsifier checks."""
    checks = 0
    with tempfile.TemporaryDirectory(prefix="goose-mac-bridge-selftest-") as td:
        root = Path(td)
        if _is_within(root, REPO_ROOT):
            refuse("INSIDE_REPO")

        # 1. Happy path: WAL-header core + noopbak + acquisition zip -> ingest -> verify -> query-summary -> mcp-config
        core_src = root / "core.sqlite"
        _selftest_build_core_db(core_src, wal_header=True, with_migrations=True)
        nb_path = root / "test.noopbak"
        with zipfile.ZipFile(str(nb_path), "w", compression=zipfile.ZIP_DEFLATED) as zf:
            zf.write(str(core_src), NOOPBAK_CORE_ENTRY)
            zf.writestr(
                NOOPBAK_MANIFEST_ENTRY,
                json.dumps({"appVersion": "1.0.0", "appBuild": "1", "platform": "android", "schemaVersion": 26}),
            )
            zf.writestr("settings.json", json.dumps({"units.temp": "C"}))

        acq_path = root / "acq.zip"
        _selftest_build_acq_zip(acq_path)
        ws_dir = root / "workspace"

        rec = cmd_ingest_fn(noopbak=str(nb_path), acquisitions=[str(acq_path)], out_dir_raw=str(ws_dir))
        assert rec["already_staged"] is False and rec["core_normalised"] is True
        checks += 1

        ver = cmd_verify_workspace_fn(out_dir_raw=str(ws_dir), snapshot_id=None)
        assert ver["status"] == "ok"
        checks += 1

        summ, _ = cmd_query_summary_fn(out_dir_raw=str(ws_dir), snapshot_id=None)
        assert summ["core"]["days"]["total"] == 1 and summ["acquisition"]["rows"]["hr"] == 1
        checks += 1

        fake_bin = root / "noop-local-access"
        fake_bin.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
        os.chmod(str(fake_bin), 0o700)
        mcp_out, _, _ = cmd_mcp_config_fn(
            out_dir_raw=str(ws_dir),
            snapshot_id=None,
            binary_raw=str(fake_bin),
            fmt="claude-json",
        )
        assert mcp_out is not None and mcp_out["written_relative"] == "mcp/noop.mcp.json"
        checks += 1

        def _expect_refusal(code: str, fn: Callable[[], Any]) -> None:
            nonlocal checks
            try:
                fn()
            except RefusalError as exc:
                if exc.code != code:
                    raise AssertionError(f"Expected {code}, got {exc.code}") from exc
                checks += 1
                return
            raise AssertionError(f"Expected refusal {code}, succeeded")

        # 2. Zip-slip
        zslip = root / "zslip.noopbak"
        with zipfile.ZipFile(str(zslip), "w") as zf:
            zf.writestr("../evil.sqlite", b"x" * 120)
        _expect_refusal("UNSAFE_ENTRY", lambda: cmd_verify_archive_fn(str(zslip)))

        # 3. Symlink entry
        zsym = root / "zsym.noopbak"
        with zipfile.ZipFile(str(zsym), "w") as zf:
            zi = zipfile.ZipInfo("noop-backup.sqlite")
            zi.external_attr = (stat.S_IFLNK | 0o777) << 16
            zf.writestr(zi, b"/etc/passwd")
        _expect_refusal("UNSAFE_ENTRY", lambda: cmd_verify_archive_fn(str(zsym)))

        # 4. Sidecar entry
        zside = root / "zside.noopbak"
        with zipfile.ZipFile(str(zside), "w") as zf:
            zf.write(str(core_src), NOOPBAK_CORE_ENTRY)
            zf.writestr("noop-backup.sqlite-wal", b"wal")
        _expect_refusal("SIDECAR_PRESENT", lambda: cmd_verify_archive_fn(str(zside)))

        # 5. Plain SQLite .noopbak (D8)
        _expect_refusal("NOT_AN_ARCHIVE", lambda: cmd_verify_archive_fn(str(core_src)))

        # 6. Tampered acquisition SHA-256
        acq_bad = root / "acq_bad.zip"
        _selftest_build_acq_zip(acq_bad, tamper_csv=True)
        _expect_refusal("DIGEST_MISMATCH", lambda: cmd_verify_archive_fn(str(acq_bad)))

        # 7. PII pattern in acquisition ledger
        acq_pii = root / "acq_pii.zip"
        _selftest_build_acq_zip(acq_pii, inject_mac=True)
        _expect_refusal("PII_PATTERN", lambda: cmd_verify_archive_fn(str(acq_pii)))

        # 8. Foreign store (no grdb_migrations)
        foreign_db = root / "foreign.sqlite"
        _selftest_build_core_db(foreign_db, wal_header=False, with_migrations=False)
        zforeign = root / "foreign.noopbak"
        with zipfile.ZipFile(str(zforeign), "w") as zf:
            zf.write(str(foreign_db), NOOPBAK_CORE_ENTRY)
            zf.writestr(NOOPBAK_MANIFEST_ENTRY, json.dumps({"appVersion": "1.0.0"}))
        _expect_refusal("FOREIGN_STORE", lambda: cmd_verify_archive_fn(str(zforeign), deep=True))

        # 9. Out inside git directory
        git_fake = root / "fake_repo"
        (git_fake / ".git").mkdir(parents=True)
        _expect_refusal("OUT_INSIDE_GIT", lambda: validate_out_dir(str(git_fake / "out")))

        # 10. Cloud-synced out
        cloud_fake = root / "Dropbox" / "bridge"
        _expect_refusal("OUT_CLOUD_SYNCED", lambda: validate_out_dir(str(cloud_fake)))

        # 11. Output gate leak check (passes _validate_leaf, caught specifically by _output_gate_scan)
        gate_payload = {"AA:BB:CC:DD:EE:FF": 1}
        validated_gate = _validate_leaf(gate_payload, allow_dates=False, in_span=False)
        _expect_refusal("OUTPUT_GATE", lambda: _output_gate_scan(json.dumps(validated_gate)))
        _expect_refusal("OUTPUT_GATE", lambda: render_redacted_json(gate_payload))

        # 12. Workspace tamper check
        sdir = ws_dir / "snapshots" / rec["snapshot"]
        os.chmod(str(sdir), 0o700)
        os.chmod(str(sdir / "open.sql"), 0o600)
        with open(sdir / "open.sql", "ab") as f:
            f.write(b"\n-- tampered\n")
        os.chmod(str(sdir / "open.sql"), 0o400)
        os.chmod(str(sdir), 0o500)
        _expect_refusal("WORKSPACE_TAMPERED", lambda: cmd_verify_workspace_fn(out_dir_raw=str(ws_dir), snapshot_id=None))

    return {"selftest": "ok", "checks": checks}
