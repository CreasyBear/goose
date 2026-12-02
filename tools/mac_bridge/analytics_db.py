"""SQLite/DuckDB analytics staging, hardened read-only access, workspace verify & summary (W6.4, #1).

Pure Python 3 standard library only (with optional DuckDB mirror inside a single
isolated function `_load_duckdb_module`). Zero network, zero subprocess, zero shutil.
"""

from __future__ import annotations

import datetime as dt
import json
import os
import re
import sqlite3
import stat
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Set, Tuple

if __package__:
    from .guard import (
        BRIDGE_VERSION,
        SIDECAR_SUFFIXES,
        TRIAL_STATE_ENUM,
        VIEW_SCHEMA_VERSION,
        RefusalError,
        _compute_snapshot_id,
        _hash_file_readonly,
        _parse_strict_json,
        _resolve_snapshot_dir,
        _sanitize_version_token,
        _trunc_sha256,
        refuse,
        validate_out_dir,
    )
    from .views import _build_temp_view_sql
else:
    from guard import (
        BRIDGE_VERSION,
        SIDECAR_SUFFIXES,
        TRIAL_STATE_ENUM,
        VIEW_SCHEMA_VERSION,
        RefusalError,
        _compute_snapshot_id,
        _hash_file_readonly,
        _parse_strict_json,
        _resolve_snapshot_dir,
        _sanitize_version_token,
        _trunc_sha256,
        refuse,
        validate_out_dir,
    )
    from views import _build_temp_view_sql

MIN_SQLITE_BYTES = 100
SQLITE_MAGIC = b"SQLite format 3\x00"

CORE_TABLE_ALLOWLIST = frozenset({
    "grdb_migrations",
    "dailyMetric",
    "metricSeries",
    "sleepSession",
    "workout",
    "journal",
    "hrSample",
    "hrSampleAlt",
    "rrInterval",
    "appleDaily",
    "device",
    "pairedDevice",
    "coreHostState",
})

BIOHACK_TABLE_ALLOWLIST = frozenset({
    "stack_items",
    "dose_logs",
    "trials",
    "evidence_ledger",
    "metabolic_logs",
    "sailing_sessions",
    "biomarker_panels",
})

ALLOWED_SQL_FUNCTIONS = frozenset({
    "count",
    "min",
    "max",
    "sum",
    "total",
    "avg",
    "abs",
    "round",
    "coalesce",
    "ifnull",
    "nullif",
    "typeof",
    "substr",
    "length",
    "like",
    "lower",
    "upper",
    "instr",
    "replace",
    "json_extract",
    "json_each",
    "json_array_length",
    "json_type",
    "json_valid",
    "date",
    "datetime",
    "strftime",
    "cast",
    "row_number",
    "bridge_sha256",
})

ALLOWED_SQL_PRAGMAS = frozenset({
    "query_only",
    "trusted_schema",
    "cell_size_check",
    "integrity_check",
    "quick_check",
    "user_version",
    "table_info",
    "database_list",
})

ANALYTICS_SCHEMA_SQL = """
CREATE TABLE bridge_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE acq_export (
    export_id TEXT PRIMARY KEY,
    schema_version INTEGER NOT NULL,
    from_unix_s INTEGER NOT NULL,
    to_unix_s INTEGER NOT NULL,
    hr_count INTEGER NOT NULL,
    hr_alt_count INTEGER NOT NULL,
    rr_count INTEGER NOT NULL,
    ts_source_counts_json TEXT NOT NULL,
    app_version TEXT NOT NULL,
    files_json TEXT NOT NULL,
    has_offload_ledger INTEGER NOT NULL,
    coverage_json TEXT,
    unexported_pruned_count INTEGER
);

CREATE TABLE acq_sample (
    export_id TEXT NOT NULL,
    stream TEXT NOT NULL,
    unix_s INTEGER NOT NULL,
    ts_source TEXT NOT NULL,
    value INTEGER NOT NULL,
    occ_idx INTEGER NOT NULL DEFAULT 0,
    recv_ms INTEGER,
    local_day TEXT,
    PRIMARY KEY (export_id, stream, unix_s, ts_source, value, occ_idx)
);

CREATE TABLE acq_link_record (
    export_id TEXT NOT NULL,
    link_alias TEXT NOT NULL,
    device_alias TEXT,
    started_at_ms INTEGER,
    ended_at_ms INTEGER,
    hardware_family TEXT,
    bond_state TEXT,
    fw_source TEXT,
    firmware_version TEXT,
    history_served INTEGER,
    history_records INTEGER,
    clock_offset_ms INTEGER,
    clock_rtt_ms INTEGER,
    clock_status TEXT,
    rr_unit_ratio REAL,
    rr_unit_verdict TEXT,
    rr_window_ms INTEGER,
    rr_beat_count INTEGER,
    gap_count INTEGER,
    disconnect_reason TEXT,
    hello_state TEXT,
    dis_state TEXT,
    variant TEXT,
    PRIMARY KEY (export_id, link_alias)
);

CREATE TABLE acq_offload_attempt (
    export_id TEXT NOT NULL,
    attempt_seq INTEGER NOT NULL,
    device_alias TEXT,
    link_alias TEXT,
    trigger TEXT,
    family TEXT,
    firmware TEXT,
    fw_source TEXT,
    mode TEXT,
    started_at_ms INTEGER,
    ended_at_ms INTEGER,
    end_outcome TEXT,
    records_decoded INTEGER,
    frames INTEGER,
    bytes INTEGER,
    chunks INTEGER,
    chunks_folded INTEGER,
    acks_sent INTEGER,
    records_per_sec REAL,
    PRIMARY KEY (export_id, attempt_seq)
);

CREATE TABLE acq_offload_latch (
    export_id TEXT NOT NULL,
    device_alias TEXT NOT NULL,
    firmware TEXT NOT NULL,
    verdict TEXT,
    since_ms INTEGER,
    qualifying_attempts INTEGER,
    PRIMARY KEY (export_id, device_alias, firmware)
);
"""

BIOHACK_MAT_SCHEMA_SQL = """
CREATE TABLE bio_trial_mat (
    trial_id_hash TEXT PRIMARY KEY,
    source_tier TEXT NOT NULL,
    state TEXT,
    primary_metric TEXT,
    expected_direction TEXT,
    baseline_days_required INTEGER,
    active_days_required INTEGER,
    washout_days INTEGER,
    frozen_at_epoch_sec INTEGER,
    baseline_obs_count INTEGER NOT NULL,
    active_obs_count INTEGER NOT NULL,
    washout_obs_count INTEGER NOT NULL,
    washout_breach_count INTEGER NOT NULL
);

CREATE TABLE bio_trial_observation_mat (
    trial_id_hash TEXT NOT NULL,
    source_tier TEXT NOT NULL,
    phase TEXT NOT NULL,
    day TEXT NOT NULL,
    metric_value REAL,
    dose_taken INTEGER,
    confounder_count INTEGER NOT NULL
);

CREATE TABLE bio_evidence_mat (
    evidence_id_hash TEXT PRIMARY KEY,
    trial_id_hash TEXT,
    source_tier TEXT NOT NULL,
    verdict TEXT,
    primary_metric TEXT,
    expected_direction TEXT,
    point_estimate REAL,
    ci_lower_95 REAL,
    ci_upper_95 REAL,
    adherence_pct REAL,
    confounder_overlap_pct REAL,
    washout_clean_days INTEGER,
    single_block_warning INTEGER,
    requires_crossover INTEGER
);

CREATE TABLE bio_dose_day_mat (
    utc_day TEXT NOT NULL,
    compound_hash TEXT NOT NULL,
    source_tier TEXT NOT NULL,
    dose_count INTEGER NOT NULL,
    total_mg REAL,
    PRIMARY KEY (utc_day, compound_hash)
);

CREATE TABLE bio_metabolic_day_mat (
    day TEXT PRIMARY KEY,
    source_tier TEXT NOT NULL,
    alcohol_units REAL,
    electrolytes_mg REAL,
    confounder_count INTEGER NOT NULL,
    rhr_nadir_offset_hours REAL
);
"""


# ---------------------------------------------------------------------------
# SQLite hardened opener, integrity gates, WAL normalization (§1.5, §1.6)
# ---------------------------------------------------------------------------


def _make_authorizer(
    *,
    allow_temp_writes: bool = False,
    allowed_attach_paths: Optional[Set[str]] = None,
) -> Callable[[int, Optional[str], Optional[str], Optional[str], Optional[str]], int]:
    attach_set = allowed_attach_paths or set()

    def _auth(
        action: int,
        arg1: Optional[str],
        arg2: Optional[str],
        dbname: Optional[str],
        source: Optional[str],
    ) -> int:
        if action in (sqlite3.SQLITE_SELECT, sqlite3.SQLITE_READ):
            return sqlite3.SQLITE_OK
        if action == sqlite3.SQLITE_FUNCTION:
            if arg2 and arg2.lower() in ALLOWED_SQL_FUNCTIONS:
                return sqlite3.SQLITE_OK
            return sqlite3.SQLITE_DENY
        if action == sqlite3.SQLITE_PRAGMA:
            if arg1 and arg1.lower() in ALLOWED_SQL_PRAGMAS:
                return sqlite3.SQLITE_OK
            return sqlite3.SQLITE_DENY
        if action == sqlite3.SQLITE_ATTACH:
            if arg1 and arg1 in attach_set:
                return sqlite3.SQLITE_OK
            return sqlite3.SQLITE_DENY
        if allow_temp_writes and dbname == "temp" and action in (
            sqlite3.SQLITE_CREATE_TEMP_VIEW,
            sqlite3.SQLITE_CREATE_TEMP_TABLE,
            sqlite3.SQLITE_CREATE_TEMP_INDEX,
            sqlite3.SQLITE_DROP_TEMP_VIEW,
            sqlite3.SQLITE_DROP_TEMP_TABLE,
            sqlite3.SQLITE_INSERT,
            sqlite3.SQLITE_UPDATE,
        ):
            return sqlite3.SQLITE_OK
        return sqlite3.SQLITE_DENY

    return _auth


def open_ro_sqlite(
    db_path: Path,
    *,
    allow_temp_writes: bool = False,
    allowed_attach_paths: Optional[Set[str]] = None,
    defer_query_only: bool = False,
) -> sqlite3.Connection:
    """Open SQLite strictly read-only + immutable with hardening PRAGMAs & authorizer."""
    if not db_path.is_file():
        refuse("DB_OPEN")
    uri = f"{db_path.resolve().as_uri()}?mode=ro&immutable=1"
    try:
        conn = sqlite3.connect(uri, uri=True)
        if not defer_query_only:
            conn.execute("PRAGMA query_only = ON;")
        conn.execute("PRAGMA trusted_schema = OFF;")
        conn.execute("PRAGMA cell_size_check = ON;")
        conn.create_function("bridge_sha256", 1, _trunc_sha256, deterministic=True)
        conn.set_authorizer(
            _make_authorizer(
                allow_temp_writes=allow_temp_writes,
                allowed_attach_paths=allowed_attach_paths,
            )
        )
        return conn
    except sqlite3.Error as exc:
        raise RefusalError("DB_OPEN") from exc


def _check_sqlite_header_and_wal(db_path: Path) -> bool:
    """Verify SQLite magic and >=100B size; return True if WAL header bytes (18/19 == 2)."""
    try:
        st = os.lstat(str(db_path))
    except OSError as exc:
        raise RefusalError("ARCHIVE_CORRUPT") from exc
    if not stat.S_ISREG(st.st_mode) or st.st_size < MIN_SQLITE_BYTES:
        refuse("ARCHIVE_CORRUPT")
    with open(db_path, "rb") as f:
        hdr = f.read(MIN_SQLITE_BYTES)
    if len(hdr) < MIN_SQLITE_BYTES or not hdr.startswith(SQLITE_MAGIC):
        refuse("ARCHIVE_CORRUPT")
    return hdr[18] == 2 or hdr[19] == 2


def _run_sqlite_integrity(db_path: Path, *, quick: bool) -> None:
    conn = open_ro_sqlite(db_path)
    try:
        pragma = "PRAGMA quick_check;" if quick else "PRAGMA integrity_check;"
        try:
            rows = conn.execute(pragma).fetchall()
        except sqlite3.Error as exc:
            raise RefusalError("INTEGRITY_FAILED") from exc
        if rows != [("ok",)]:
            refuse("INTEGRITY_FAILED")
    finally:
        conn.close()


def _inspect_core_schema(db_path: Path) -> Dict[str, Any]:
    conn = open_ro_sqlite(db_path)
    try:
        tables = {
            row[0]
            for row in conn.execute(
                "SELECT name FROM sqlite_master WHERE type = 'table'"
            ).fetchall()
        }
        if "grdb_migrations" not in tables:
            refuse("FOREIGN_STORE")
        try:
            mig_row = conn.execute(
                "SELECT identifier FROM grdb_migrations ORDER BY rowid DESC LIMIT 1"
            ).fetchone()
        except sqlite3.Error as exc:
            raise RefusalError("FOREIGN_STORE") from exc
        raw_mig = mig_row[0] if mig_row else None
        migration = _sanitize_version_token(raw_mig, migration=True)
        present_allowed = sorted(tables & CORE_TABLE_ALLOWLIST)
        return {"migration": migration, "tables": present_allowed}
    finally:
        conn.close()


def _inspect_user_version(db_path: Path) -> int:
    conn = open_ro_sqlite(db_path)
    try:
        row = conn.execute("PRAGMA user_version;").fetchone()
        return int(row[0]) if row and row[0] is not None else 0
    finally:
        conn.close()


def _normalize_wal_staging_copy(db_path: Path, *, quick: bool) -> Tuple[bool, int, str]:
    """If staged SQLite has WAL header bytes, normalize staging copy to journal_mode=DELETE (D2)."""
    is_wal = _check_sqlite_header_and_wal(db_path)
    _run_sqlite_integrity(db_path, quick=quick)
    if not is_wal:
        size, sha, _ = _hash_file_readonly(db_path)
        return False, size, sha

    # Normalize the private staging copy ONLY (never touches input archive).
    try:
        conn = sqlite3.connect(str(db_path))
        try:
            conn.execute("PRAGMA journal_mode = DELETE;")
            conn.commit()
        finally:
            conn.close()
    except sqlite3.Error as exc:
        raise RefusalError("INTEGRITY_FAILED") from exc

    for suf in SIDECAR_SUFFIXES:
        if os.path.lexists(str(db_path) + suf):
            refuse("SIDECAR_PRESENT")

    if _check_sqlite_header_and_wal(db_path):
        refuse("INTEGRITY_FAILED")

    _run_sqlite_integrity(db_path, quick=quick)
    size, sha, _ = _hash_file_readonly(db_path)
    return True, size, sha


# ---------------------------------------------------------------------------
# Analytics SQLite staging builder & JSON1 fallback
# ---------------------------------------------------------------------------


def _sqlite_has_json1() -> bool:
    conn = sqlite3.connect(":memory:")
    try:
        row = conn.execute("SELECT json_extract('{\"a\":1}', '$.a')").fetchone()
        return row == (1,)
    except sqlite3.Error:
        return False
    finally:
        conn.close()


def _extract_biohack_python_rows(bio_db_path: Path) -> Dict[str, List[Tuple[Any, ...]]]:
    """Parse goose_biohack.sqlite JSON payloads in Python (JSON1 fallback & verify)."""
    conn = open_ro_sqlite(bio_db_path)
    try:
        tables = {
            r[0]
            for r in conn.execute("SELECT name FROM sqlite_master WHERE type = 'table'").fetchall()
        }
        trials_out: List[Tuple[Any, ...]] = []
        obs_out: List[Tuple[Any, ...]] = []
        ev_out: List[Tuple[Any, ...]] = []
        dose_agg: Dict[Tuple[str, str], Tuple[int, float]] = {}
        met_out: List[Tuple[Any, ...]] = []

        if "trials" in tables:
            for tid, payload_str in conn.execute("SELECT id, payload FROM trials ORDER BY id ASC"):
                p = json.loads(payload_str)
                proto = p.get("protocol") or {}
                thash = _trunc_sha256(tid)
                b_obs = p.get("baselineObservations") or []
                a_obs = p.get("activeObservations") or []
                w_obs = p.get("washoutObservations") or []
                trials_out.append((
                    thash,
                    "biohack",
                    p.get("state"),
                    proto.get("primaryMetric"),
                    proto.get("expectedDirection"),
                    proto.get("baselineDaysRequired"),
                    proto.get("activeDaysRequired"),
                    proto.get("washoutDays"),
                    proto.get("frozenAtEpochSec"),
                    len(b_obs),
                    len(a_obs),
                    len(w_obs),
                    int(p.get("washoutBreachCount") or 0),
                ))
                for phase, obs_list in (("baseline", b_obs), ("active", a_obs), ("washout", w_obs)):
                    for obs in obs_list:
                        dtaken = obs.get("doseTaken")
                        dtaken_int = None if dtaken is None else (1 if dtaken else 0)
                        confs = obs.get("confounders") or []
                        obs_out.append((
                            thash,
                            "biohack",
                            phase,
                            obs.get("date"),
                            float(obs["metricValue"]) if obs.get("metricValue") is not None else None,
                            dtaken_int,
                            len(confs),
                        ))

        if "evidence_ledger" in tables:
            for eid, payload_str in conn.execute("SELECT id, payload FROM evidence_ledger ORDER BY id ASC"):
                p = json.loads(payload_str)
                eff = p.get("effect") or {}
                ev_out.append((
                    _trunc_sha256(eid),
                    _trunc_sha256(p.get("trialId")),
                    "biohack",
                    p.get("verdict"),
                    p.get("primaryMetric"),
                    p.get("expectedDirection"),
                    float(eff["pointEstimate"]) if eff.get("pointEstimate") is not None else None,
                    float(eff["ciLower95"]) if eff.get("ciLower95") is not None else None,
                    float(eff["ciUpper95"]) if eff.get("ciUpper95") is not None else None,
                    float(p["adherencePct"]) if p.get("adherencePct") is not None else None,
                    float(p["confounderOverlapPct"]) if p.get("confounderOverlapPct") is not None else None,
                    int(p["washoutCleanDays"]) if p.get("washoutCleanDays") is not None else None,
                    1 if p.get("singleBlockWarning") else 0,
                    1 if p.get("requiresCrossover") else 0,
                ))

        if "dose_logs" in tables:
            for taken_at, payload_str in conn.execute("SELECT takenAt, payload FROM dose_logs"):
                p = json.loads(payload_str)
                utc_day = dt.datetime.fromtimestamp(int(taken_at), tz=dt.timezone.utc).strftime("%Y-%m-%d")
                chash = _trunc_sha256(p.get("compoundId")) or ""
                dmg = float(p.get("doseMg") or 0.0)
                cnt, tot = dose_agg.get((utc_day, chash), (0, 0.0))
                dose_agg[(utc_day, chash)] = (cnt + 1, tot + dmg)

        dose_out = [
            (utc_day, chash, "biohack", cnt, tot)
            for (utc_day, chash), (cnt, tot) in sorted(dose_agg.items())
        ]

        if "metabolic_logs" in tables:
            for payload_str in (r[0] for r in conn.execute("SELECT payload FROM metabolic_logs ORDER BY id ASC")):
                p = json.loads(payload_str)
                confs = p.get("confounders") or []
                met_out.append((
                    p.get("date"),
                    "biohack",
                    float(p.get("alcoholUnits") or 0.0),
                    float(p.get("electrolytesMg") or 0.0),
                    len(confs),
                    float(p["rhrNadirOffsetHours"]) if p.get("rhrNadirOffsetHours") is not None else None,
                ))

        return {
            "bio_trial_mat": trials_out,
            "bio_trial_observation_mat": obs_out,
            "bio_evidence_mat": ev_out,
            "bio_dose_day_mat": dose_out,
            "bio_metabolic_day_mat": met_out,
        }
    finally:
        conn.close()


def _insert_acq_export(conn: sqlite3.Connection, exp: Mapping[str, Any]) -> None:
    exp_id = exp["export_id"]
    conn.execute(
        """
        INSERT INTO acq_export (
            export_id, schema_version, from_unix_s, to_unix_s, hr_count, hr_alt_count, rr_count,
            ts_source_counts_json, app_version, files_json, has_offload_ledger,
            coverage_json, unexported_pruned_count
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        (
            exp_id,
            exp["schema_version"],
            exp["from_unix_s"],
            exp["to_unix_s"],
            exp["counts"]["hr"],
            exp["counts"]["hr_alt"],
            exp["counts"]["rr"],
            json.dumps(exp["ts_source_counts"], sort_keys=True),
            exp["app_version"],
            json.dumps(exp["files"], sort_keys=True),
            1 if exp["offload_ledger"] is not None else 0,
            json.dumps(exp["coverage"], sort_keys=True) if exp["coverage"] is not None else None,
            exp["unexported_pruned_count"],
        ),
    )
    # Plain INSERT (NEVER INSERT OR REPLACE): preserves export-local multiplicity via occ_idx.
    try:
        conn.executemany(
            """
            INSERT INTO acq_sample (
                export_id, stream, unix_s, ts_source, value, occ_idx, recv_ms, local_day
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            [
                (exp_id, s, u, ts, val, occ_idx, r_ms, lday)
                for (s, u, ts, val, occ_idx, r_ms, lday) in exp["sample_rows"]
            ],
        )
    except sqlite3.IntegrityError as exc:
        raise RefusalError("MANIFEST_MISMATCH") from exc

    # Insert allowlisted link ledger records with export-local aliases.
    ledger_records = exp["ledger"].get("records") or []
    dev_ids_seen = sorted({
        str(r.get("redacted_device_id", ""))
        for r in ledger_records
        if isinstance(r, dict) and r.get("redacted_device_id")
    })
    dev_alias_map = {d: f"device-{i + 1}" for i, d in enumerate(dev_ids_seen)}
    for idx, r in enumerate(ledger_records):
        if not isinstance(r, dict):
            continue
        link_alias = f"link-{idx + 1}"
        dev_alias = dev_alias_map.get(str(r.get("redacted_device_id", "")))
        conn.execute(
            """
            INSERT INTO acq_link_record (
                export_id, link_alias, device_alias, started_at_ms, ended_at_ms,
                hardware_family, bond_state, fw_source, firmware_version,
                history_served, history_records, clock_offset_ms, clock_rtt_ms,
                clock_status, rr_unit_ratio, rr_unit_verdict, rr_window_ms,
                rr_beat_count, gap_count, disconnect_reason, hello_state,
                dis_state, variant
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                exp_id,
                link_alias,
                dev_alias,
                r.get("started_at_ms"),
                r.get("ended_at_ms"),
                r.get("hardware_family"),
                r.get("bond_state"),
                r.get("fw_source"),
                r.get("firmware_version"),
                1 if r.get("history_served") else 0,
                r.get("history_records"),
                r.get("clock_offset_ms"),
                r.get("clock_rtt_ms"),
                r.get("clock_status"),
                r.get("rr_unit_ratio"),
                r.get("rr_unit_verdict"),
                r.get("rr_window_ms"),
                r.get("rr_beat_count"),
                r.get("gap_count"),
                r.get("disconnect_reason"),
                r.get("hello_state"),
                r.get("dis_state"),
                r.get("variant"),
            ),
        )

    # Optional offload ledger attempts & latches.
    offload = exp["offload_ledger"]
    if isinstance(offload, dict):
        for idx, a in enumerate(offload.get("attempts") or []):
            if not isinstance(a, dict):
                continue
            conn.execute(
                """
                INSERT INTO acq_offload_attempt (
                    export_id, attempt_seq, device_alias, link_alias, trigger, family,
                    firmware, fw_source, mode, started_at_ms, ended_at_ms, end_outcome,
                    records_decoded, frames, bytes, chunks, chunks_folded, acks_sent,
                    records_per_sec
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    exp_id,
                    idx + 1,
                    a.get("device_key"),
                    a.get("link_id"),
                    a.get("trigger"),
                    a.get("family"),
                    a.get("firmware"),
                    a.get("fw_source"),
                    a.get("mode"),
                    a.get("started_at_ms"),
                    a.get("ended_at_ms"),
                    a.get("end"),
                    a.get("records_decoded"),
                    a.get("frames"),
                    a.get("bytes"),
                    a.get("chunks"),
                    a.get("chunks_folded"),
                    a.get("acks_sent"),
                    a.get("records_per_sec"),
                ),
            )
        for latch in offload.get("history_served_latches") or []:
            if not isinstance(latch, dict):
                continue
            conn.execute(
                """
                INSERT INTO acq_offload_latch (
                    export_id, device_alias, firmware, verdict, since_ms, qualifying_attempts
                ) VALUES (?, ?, ?, ?, ?, ?)
                """,
                (
                    exp_id,
                    str(latch.get("device_key") or "device-1"),
                    str(latch.get("firmware") or "unknown"),
                    latch.get("verdict"),
                    latch.get("since_ms"),
                    latch.get("qualifying_attempts"),
                ),
            )


def _build_analytics_sqlite(
    analytics_path: Path,
    *,
    snapshot_id: str,
    tz_name: Optional[str],
    has_core: bool,
    has_biohack: bool,
    has_ledger: bool,
    biohack_path: Optional[Path],
    acq_exports: Sequence[Dict[str, Any]],
    force_no_json1: bool = False,
) -> bool:
    """Create bridge-owned analytics.sqlite inside staging dir. Returns json1 flag."""
    use_json1 = (not force_no_json1) and _sqlite_has_json1()
    conn = sqlite3.connect(str(analytics_path))
    try:
        conn.execute("PRAGMA journal_mode = DELETE;")
        conn.executescript(ANALYTICS_SCHEMA_SQL)
        meta_rows = [
            ("bridge_version", BRIDGE_VERSION),
            ("view_schema", VIEW_SCHEMA_VERSION),
            ("snapshot_id", snapshot_id),
            ("tz", tz_name if tz_name else "UTC"),
            ("tz_explicit", "true" if tz_name else "false"),
            ("json1", "true" if use_json1 else "false"),
            ("has_core", "true" if has_core else "false"),
            ("has_biohack", "true" if has_biohack else "false"),
            ("has_ledger", "true" if has_ledger else "false"),
        ]
        conn.executemany("INSERT INTO bridge_meta (key, value) VALUES (?, ?)", meta_rows)

        for exp in acq_exports:
            _insert_acq_export(conn, exp)

        # Materialize biohack fallback tables ONLY when JSON1 is unavailable/disabled.
        if has_biohack and biohack_path is not None and not use_json1:
            conn.executescript(BIOHACK_MAT_SCHEMA_SQL)
            mat = _extract_biohack_python_rows(biohack_path)
            conn.executemany(
                "INSERT INTO bio_trial_mat VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                mat["bio_trial_mat"],
            )
            conn.executemany(
                "INSERT INTO bio_trial_observation_mat VALUES (?, ?, ?, ?, ?, ?, ?)",
                mat["bio_trial_observation_mat"],
            )
            conn.executemany(
                "INSERT INTO bio_evidence_mat VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                mat["bio_evidence_mat"],
            )
            conn.executemany(
                "INSERT INTO bio_dose_day_mat VALUES (?, ?, ?, ?, ?)",
                mat["bio_dose_day_mat"],
            )
            conn.executemany(
                "INSERT INTO bio_metabolic_day_mat VALUES (?, ?, ?, ?, ?, ?)",
                mat["bio_metabolic_day_mat"],
            )

        conn.commit()
    finally:
        conn.close()
    return use_json1


def open_analytics(snapshot_dir: Path) -> sqlite3.Connection:
    """Open analytics.sqlite read-only, ATTACH staged DBs, create TEMP views, lock read-only."""
    analytics_path = snapshot_dir / "analytics.sqlite"
    core_path = snapshot_dir / "core" / "noop-core.sqlite"
    bio_path = snapshot_dir / "biohack" / "goose_biohack.sqlite"
    ledger_path = snapshot_dir / "ledger" / "noop_link_ledger.db"

    attach_map: List[Tuple[str, str]] = []
    allowed_uris: Set[str] = set()
    for alias, path in (("core", core_path), ("bio", bio_path), ("ledger", ledger_path)):
        if path.is_file():
            u = f"{path.resolve().as_uri()}?mode=ro&immutable=1"
            attach_map.append((alias, u))
            allowed_uris.add(u)

    conn = open_ro_sqlite(
        analytics_path,
        allow_temp_writes=True,
        allowed_attach_paths=allowed_uris,
        defer_query_only=True,
    )
    try:
        meta = dict(conn.execute("SELECT key, value FROM main.bridge_meta").fetchall())
        use_json1 = meta.get("json1", "true") == "true"
        tz_explicit = meta.get("tz_explicit", "false") == "true"

        for alias, uri in attach_map:
            uri_sql = uri.replace("'", "''")
            conn.execute(f"ATTACH DATABASE '{uri_sql}' AS {alias}")

        has_core = core_path.is_file()
        core_tables: Set[str] = set()
        hr_has_ts_source = False
        if has_core:
            core_tables = {
                r[0]
                for r in conn.execute("SELECT name FROM core.sqlite_master WHERE type = 'table'").fetchall()
            }
            if "hrSample" in core_tables:
                cols = {r[1] for r in conn.execute("PRAGMA core.table_info(hrSample)").fetchall()}
                hr_has_ts_source = "ts_source" in cols

        stmts = _build_temp_view_sql(
            has_core=has_core,
            core_tables=core_tables,
            hr_has_ts_source=hr_has_ts_source,
            has_biohack=bio_path.is_file(),
            use_json1=use_json1,
            tz_explicit=tz_explicit,
            hash_expr_fn=lambda col: f"bridge_sha256({col})",
        )
        for s in stmts:
            conn.execute(s)

        # Lock down connection to strictly read-only after TEMP views are created.
        conn.execute("PRAGMA query_only = ON;")
        conn.set_authorizer(_make_authorizer(allow_temp_writes=False, allowed_attach_paths=set()))
        return conn
    except Exception:
        conn.close()
        raise


# ---------------------------------------------------------------------------
# Isolated optional DuckDB mirror & count verification (D12, §2.6, M12)
# ---------------------------------------------------------------------------


def _load_duckdb_module() -> Any:
    """Single isolated duckdb import site (D12, §2.6, M12)."""
    try:
        import duckdb  # noqa: PLC0415
    except ImportError:
        return None
    return duckdb


def _mirror_to_duckdb(
    analytics_conn: sqlite3.Connection,
    duckdb_path: Path,
) -> Tuple[str, Dict[str, int]]:
    """Optional DuckDB mirror (D12, §2.6): no extensions, Python row copy only."""
    duckdb = _load_duckdb_module()
    if duckdb is None:
        return "unavailable", {}

    duck_config = {
        "autoinstall_known_extensions": False,
        "autoload_known_extensions": False,
    }
    try:
        dconn = duckdb.connect(str(duckdb_path), config=duck_config)
    except Exception:
        return "unavailable", {}

    mirror_targets = (
        "v_day",
        "v_day_source",
        "v_provenance_day",
        "v_charge_day",
        "v_sleep_night",
        "v_journal_day",
        "v_dose_day",
        "v_metabolic_day",
        "v_acq_hour",
        "v_acq_window_reconcile",
        "v_acq_conflict",
        "acq_sample",
    )
    existing_views = {
        r[0]
        for r in analytics_conn.execute(
            "SELECT name FROM sqlite_temp_master WHERE type = 'view'"
        ).fetchall()
    }
    existing_tables = {
        r[0]
        for r in analytics_conn.execute(
            "SELECT name FROM main.sqlite_master WHERE type = 'table'"
        ).fetchall()
    }
    row_counts: Dict[str, int] = {}
    try:
        for name in mirror_targets:
            if name not in existing_views and name not in existing_tables:
                continue
            cur = analytics_conn.execute(f"SELECT * FROM {name}")
            col_names = [d[0] for d in cur.description]
            rows = cur.fetchall()
            typed_defs: List[str] = []
            for idx, cname in enumerate(col_names):
                ctype = "VARCHAR"
                for r in rows:
                    v = r[idx]
                    if v is not None:
                        if isinstance(v, bool):
                            ctype = "BOOLEAN"
                        elif isinstance(v, int):
                            ctype = "BIGINT"
                        elif isinstance(v, float):
                            ctype = "DOUBLE"
                        else:
                            ctype = "VARCHAR"
                        break
                typed_defs.append(f'"{cname}" {ctype}')
            dconn.execute(f'CREATE TABLE "{name}" ({", ".join(typed_defs)})')
            if rows:
                placeholders = ", ".join("?" for _ in col_names)
                dconn.executemany(f'INSERT INTO "{name}" VALUES ({placeholders})', rows)
            row_counts[name] = len(rows)
        return "mirrored", row_counts
    finally:
        dconn.close()


def _verify_duckdb_counts(
    analytics_conn: sqlite3.Connection,
    duckdb_path: Path,
    expected_counts: Mapping[str, Any],
) -> str:
    duckdb = _load_duckdb_module()
    if duckdb is None:
        return "unavailable"
    duck_config = {
        "autoinstall_known_extensions": False,
        "autoload_known_extensions": False,
    }
    try:
        dconn = duckdb.connect(str(duckdb_path), read_only=True, config=duck_config)
    except Exception:
        return "unavailable"
    try:
        for name, exp_cnt in expected_counts.items():
            if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", str(name)):
                refuse("WORKSPACE_TAMPERED")
            sql_cnt = int(analytics_conn.execute(f'SELECT COUNT(*) FROM "{name}"').fetchone()[0])
            duck_row = dconn.execute(f'SELECT COUNT(*) FROM "{name}"').fetchone()
            duck_cnt = int(duck_row[0]) if duck_row else -1
            if duck_cnt != sql_cnt or duck_cnt != int(exp_cnt):
                refuse("WORKSPACE_TAMPERED")
        return "ok"
    except RefusalError:
        raise
    except Exception as exc:
        raise RefusalError("WORKSPACE_TAMPERED") from exc
    finally:
        dconn.close()


# ---------------------------------------------------------------------------
# Workspace verification & redacted summary aggregation
# ---------------------------------------------------------------------------


def verify_workspace(
    *,
    out_dir_raw: Optional[str],
    snapshot_id: Optional[str],
    allow_synced: bool = False,
) -> Dict[str, Any]:
    """Re-hash every staged file, check permissions/symlinks/sidecars, integrity, views."""
    out_dir = validate_out_dir(out_dir_raw, allow_synced=allow_synced)
    sid, sdir = _resolve_snapshot_dir(out_dir, snapshot_id)

    manifest_path = sdir / "BRIDGE_MANIFEST.json"
    if not os.path.lexists(str(manifest_path)) or os.path.islink(str(manifest_path)):
        refuse("WORKSPACE_TAMPERED")
    if stat.S_IMODE(os.lstat(str(manifest_path)).st_mode) != 0o400:
        refuse("WORKSPACE_TAMPERED")

    try:
        manifest = _parse_strict_json(manifest_path.read_bytes(), refusal_code="WORKSPACE_TAMPERED")
    except OSError as exc:
        raise RefusalError("WORKSPACE_TAMPERED") from exc
    if not isinstance(manifest, dict) or manifest.get("snapshot_id") != sid:
        refuse("WORKSPACE_TAMPERED")

    expected_files = manifest.get("files")
    if not isinstance(expected_files, dict):
        refuse("WORKSPACE_TAMPERED")

    # Walk entire snapshot directory: forbid symlinks, sidecars, unexpected files, bad perms.
    mcp_dir = sdir / "mcp"
    observed_files: Set[str] = set()
    for root, dirs, files in os.walk(str(sdir), topdown=True, followlinks=False):
        rpath = Path(root)
        rst = os.lstat(str(rpath))
        if stat.S_ISLNK(rst.st_mode):
            refuse("WORKSPACE_TAMPERED")
        rmode = stat.S_IMODE(rst.st_mode)
        if rpath == mcp_dir:
            if rmode != 0o700:
                refuse("WORKSPACE_TAMPERED")
        else:
            if rmode != 0o500:
                refuse("WORKSPACE_TAMPERED")
        for d in dirs:
            if os.path.islink(str(rpath / d)):
                refuse("WORKSPACE_TAMPERED")
        for f in files:
            fpath = rpath / f
            if os.path.islink(str(fpath)):
                refuse("WORKSPACE_TAMPERED")
            lower = f.lower()
            if any(lower.endswith(suf) for suf in SIDECAR_SUFFIXES):
                refuse("WORKSPACE_TAMPERED")
            fmode = stat.S_IMODE(os.lstat(str(fpath)).st_mode)
            if rpath == mcp_dir:
                if fmode != 0o600:
                    refuse("WORKSPACE_TAMPERED")
                continue
            if fmode != 0o400:
                refuse("WORKSPACE_TAMPERED")
            rel = fpath.relative_to(sdir).as_posix()
            if rel != "BRIDGE_MANIFEST.json":
                observed_files.add(rel)

    if observed_files != set(expected_files.keys()):
        refuse("WORKSPACE_TAMPERED")

    # Verify content-addressed snapshot ID matches manifest source digests.
    id_pairs = [
        (rel, str(meta.get("source_entry_sha256", "")))
        for rel, meta in expected_files.items()
        if rel not in ("analytics.sqlite", "open.sql", "analytics.duckdb")
    ]
    if manifest.get("tz_explicit") and manifest.get("tz"):
        id_pairs.append(("__tz__", str(manifest["tz"])))
    if _compute_snapshot_id(id_pairs) != sid:
        refuse("WORKSPACE_TAMPERED")

    # Re-hash every file against BRIDGE_MANIFEST.json.
    for rel, meta in expected_files.items():
        fpath = sdir / rel
        sz, sha, _ = _hash_file_readonly(fpath)
        if sz != meta.get("bytes") or sha != meta.get("staged_sha256"):
            refuse("WORKSPACE_TAMPERED")

    # Re-run SQLite integrity check on all staged DBs.
    quick = manifest.get("check") == "quick_check"
    for rel in expected_files.keys():
        if rel.endswith(".sqlite") or rel.endswith(".db"):
            dbp = sdir / rel
            try:
                if _check_sqlite_header_and_wal(dbp):
                    refuse("WORKSPACE_TAMPERED")
                _run_sqlite_integrity(dbp, quick=quick)
            except RefusalError as exc:
                raise RefusalError("WORKSPACE_TAMPERED") from exc

    # Confirm all views compile and verify JSON1-fallback tables if json1 == False.
    aconn = open_analytics(sdir)
    try:
        views = [
            r[0]
            for r in aconn.execute("SELECT name FROM sqlite_temp_master WHERE type = 'view'").fetchall()
        ]
        for vn in views:
            aconn.execute(f'SELECT * FROM "{vn}" LIMIT 0').fetchall()

        bio_path = sdir / "biohack" / "goose_biohack.sqlite"
        if not manifest.get("json1", True) and bio_path.is_file():
            re_mat = _extract_biohack_python_rows(bio_path)
            for tbl, expected_rows in re_mat.items():
                actual_rows = aconn.execute(f'SELECT * FROM main."{tbl}"').fetchall()
                if sorted(actual_rows) != sorted(expected_rows):
                    refuse("WORKSPACE_TAMPERED")

        duck_verify = "skipped"
        duck_path = sdir / "analytics.duckdb"
        if duck_path.is_file():
            duck_verify = _verify_duckdb_counts(
                aconn,
                duck_path,
                manifest.get("duckdb_row_counts") or {},
            )
    except RefusalError:
        raise
    except sqlite3.Error as exc:
        raise RefusalError("WORKSPACE_TAMPERED") from exc
    finally:
        aconn.close()

    return {
        "status": "ok",
        "snapshot": sid,
        "files_verified": len(expected_files),
        "views_verified": len(views),
        "check": "quick_check" if quick else "integrity_check",
        "noopbak_source_digest": "none_in_format",
        "duckdb": duck_verify,
    }


def _span_fields(first_day: Optional[str], last_day: Optional[str], *, include_dates: bool) -> Dict[str, Any]:
    if not first_day or not last_day:
        out: Dict[str, Any] = {"span_days": 0}
        if include_dates:
            out["span"] = None
        return out
    try:
        d0 = dt.date.fromisoformat(first_day[:10])
        d1 = dt.date.fromisoformat(last_day[:10])
        span_days = max(0, (d1 - d0).days + 1)
    except ValueError:
        span_days = 0
    out = {"span_days": span_days}
    if include_dates:
        out["span"] = {"first": first_day[:10], "last": last_day[:10]}
    return out


def query_summary(
    *,
    out_dir_raw: Optional[str],
    snapshot_id: Optional[str],
    section: str = "all",
    include_dates: bool = False,
    allow_synced: bool = False,
) -> Tuple[Dict[str, Any], List[str]]:
    """Build redacted summary JSON and return (payload, raw_device_ids_for_gate)."""
    if section not in ("all", "core", "provenance", "sleep", "charge", "trials", "acquisition"):
        refuse("ARGS")
    out_dir = validate_out_dir(out_dir_raw, allow_synced=allow_synced)
    sid, sdir = _resolve_snapshot_dir(out_dir, snapshot_id)

    manifest_path = sdir / "BRIDGE_MANIFEST.json"
    if not manifest_path.is_file():
        refuse("WORKSPACE_TAMPERED")
    manifest = _parse_strict_json(manifest_path.read_bytes(), refusal_code="WORKSPACE_TAMPERED")

    aconn = open_analytics(sdir)
    raw_device_ids: List[str] = []
    try:
        views = {
            r[0]
            for r in aconn.execute("SELECT name FROM sqlite_temp_master WHERE type = 'view'").fetchall()
        }
        if "_bridge_device_map" in views:
            raw_device_ids = [
                str(r[0]) for r in aconn.execute("SELECT deviceId FROM temp._bridge_device_map").fetchall() if r[0]
            ]

        result: Dict[str, Any] = {"snapshot": sid}

        def _provenance_block() -> Dict[str, Any]:
            if "v_metric_long" not in views:
                return {
                    "w5_2": {"keys": 0, "days": 0},
                    "w5_3": {"keys": 0, "days": 0},
                    "w5_4": {"keys": 0, "days": 0},
                    "w5_5": "derived_on_read_not_stored",
                    "other_keys": 0,
                }
            fam_stats: Dict[str, Dict[str, int]] = {
                "w5_2": {"keys": 0, "days": 0},
                "w5_3": {"keys": 0, "days": 0},
                "w5_4": {"keys": 0, "days": 0},
            }
            other_keys = 0
            rows = aconn.execute(
                """
                SELECT family, COUNT(DISTINCT key), COUNT(DISTINCT day)
                FROM v_metric_long
                WHERE source_tier = 'goose_computed'
                GROUP BY family
                """
            ).fetchall()
            for fam, nkeys, ndays in rows:
                if fam in fam_stats:
                    fam_stats[fam] = {"keys": int(nkeys), "days": int(ndays)}
                else:
                    other_keys += int(nkeys)
            return {
                "w5_2": fam_stats["w5_2"],
                "w5_3": fam_stats["w5_3"],
                "w5_4": fam_stats["w5_4"],
                "w5_5": "derived_on_read_not_stored",
                "other_keys": other_keys,
            }

        if section in ("all", "core"):
            has_core = (sdir / "core" / "noop-core.sqlite").is_file()
            if has_core and "v_day" in views:
                imp_days = int(aconn.execute("SELECT COUNT(*) FROM v_day_source WHERE source_tier = 'whoop_import'").fetchone()[0])
                comp_days = int(aconn.execute("SELECT COUNT(*) FROM v_day_source WHERE source_tier = 'goose_computed'").fetchone()[0])
                total_days = int(aconn.execute("SELECT COUNT(*) FROM v_day").fetchone()[0])
                both_days = int(aconn.execute("SELECT COUNT(*) FROM v_day WHERE n_sources >= 2").fetchone()[0])
                n_devs = int(aconn.execute("SELECT COUNT(*) FROM temp._bridge_device_map").fetchone()[0])
                dmin, dmax = aconn.execute("SELECT MIN(day), MAX(day) FROM v_day").fetchone()
                core_block: Dict[str, Any] = {
                    "present": True,
                    "migration": _sanitize_version_token(
                        (manifest.get("core_schema") or {}).get("migration"), migration=True
                    ),
                    "devices": n_devs,
                    "days": {
                        "imported": imp_days,
                        "computed": comp_days,
                        "both": both_days,
                        "total": total_days,
                    },
                    "provenance": _provenance_block(),
                }
                core_block.update(_span_fields(dmin, dmax, include_dates=include_dates))
            else:
                core_block = {"present": False}
            result["core"] = core_block

        if section == "provenance":
            result["provenance"] = _provenance_block()

        if section in ("all", "sleep"):
            if "v_sleep_session" in views:
                tot_s = int(aconn.execute("SELECT COUNT(*) FROM v_sleep_session").fetchone()[0])
                imp_s = int(aconn.execute("SELECT COUNT(*) FROM v_sleep_session WHERE source_tier = 'whoop_import'").fetchone()[0])
                comp_s = int(aconn.execute("SELECT COUNT(*) FROM v_sleep_session WHERE source_tier = 'goose_computed'").fetchone()[0])
                pref_n = int(aconn.execute("SELECT COUNT(*) FROM v_sleep_night").fetchone()[0])
                smin, smax = aconn.execute("SELECT MIN(day), MAX(day) FROM v_sleep_night").fetchone()
                slp_block: Dict[str, Any] = {
                    "sessions": tot_s,
                    "imported_sessions": imp_s,
                    "computed_sessions": comp_s,
                    "preferred_nights": pref_n,
                }
                slp_block.update(_span_fields(smin, smax, include_dates=include_dates))
            else:
                slp_block = {"sessions": 0, "imported_sessions": 0, "computed_sessions": 0, "preferred_nights": 0, "span_days": 0}
            result["sleep"] = slp_block

        if section in ("all", "charge"):
            if "v_charge_day" in views:
                c_tot = int(aconn.execute("SELECT COUNT(*) FROM v_charge_day").fetchone()[0])
                c_scored = int(aconn.execute("SELECT COUNT(*) FROM v_charge_day WHERE charge_score_raw IS NOT NULL").fetchone()[0])
                c_miss = c_tot - c_scored
                cmin, cmax = aconn.execute("SELECT MIN(day), MAX(day) FROM v_charge_day").fetchone()
                chg_block: Dict[str, Any] = {
                    "days": c_tot,
                    "scored_days": c_scored,
                    "missing_days": c_miss,
                }
                chg_block.update(_span_fields(cmin, cmax, include_dates=include_dates))
            else:
                chg_block = {"days": 0, "scored_days": 0, "missing_days": 0, "span_days": 0}
            result["charge"] = chg_block

        if section in ("all", "trials"):
            if "v_trial" in views:
                by_state: Dict[str, int] = {}
                for st_name, cnt in aconn.execute("SELECT state, COUNT(*) FROM v_trial GROUP BY state").fetchall():
                    key = st_name if st_name in TRIAL_STATE_ENUM else "unknown"
                    by_state[key] = by_state.get(key, 0) + int(cnt)
                t_tot = sum(by_state.values())
                obs_tot = int(aconn.execute("SELECT COUNT(*) FROM v_trial_observation").fetchone()[0])
                ev_tot = int(aconn.execute("SELECT COUNT(*) FROM v_evidence").fetchone()[0])
                dose_tot = int(aconn.execute("SELECT COUNT(*) FROM v_dose_day").fetchone()[0])
                met_tot = int(aconn.execute("SELECT COUNT(*) FROM v_metabolic_day").fetchone()[0])
                result["trials"] = {
                    "present": True,
                    "total": t_tot,
                    "by_state": by_state,
                    "observations": obs_tot,
                    "evidence_entries": ev_tot,
                    "dose_days": dose_tot,
                    "metabolic_days": met_tot,
                }
            else:
                result["trials"] = {"present": False, "total": 0}

        if section in ("all", "acquisition"):
            n_exp = int(aconn.execute("SELECT COUNT(*) FROM main.acq_export").fetchone()[0])
            hr_sum, hr_alt_sum, rr_sum = aconn.execute(
                "SELECT COALESCE(SUM(hr_count),0), COALESCE(SUM(hr_alt_count),0), COALESCE(SUM(rr_count),0) FROM main.acq_export"
            ).fetchone()
            conflicts = int(aconn.execute("SELECT COUNT(*) FROM v_acq_conflict").fetchone()[0])
            links = int(aconn.execute("SELECT COUNT(*) FROM main.acq_link_record").fetchone()[0])
            offloads = int(aconn.execute("SELECT COUNT(*) FROM main.acq_offload_attempt").fetchone()[0])
            amin, amax = aconn.execute("SELECT MIN(utc_day), MAX(utc_day) FROM v_acq_hour").fetchone()
            acq_block: Dict[str, Any] = {
                "exports": n_exp,
                "rows": {
                    "hr": int(hr_sum),
                    "hr_alt": int(hr_alt_sum),
                    "rr": int(rr_sum),
                },
                "conflicts": conflicts,
                "link_records": links,
                "offload_attempts": offloads,
            }
            acq_block.update(_span_fields(amin, amax, include_dates=include_dates))
            result["acquisition"] = acq_block

        return result, raw_device_ids
    finally:
        aconn.close()
