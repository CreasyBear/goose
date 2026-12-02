#!/usr/bin/env python3
"""Phone-to-Mac Local Analytics & NoopLocalAccess MCP Bridge CLI entrypoint (W6.4, #1).

Pure Python 3 standard library only (with optional DuckDB mirror inside a single
isolated function in `analytics_db.py`). Zero network imports or calls, zero
subprocesses, zero writes to input archives, strict out-of-repo / out-of-git /
non-cloud-synced workspace enforcement, and typed redacted output with a final
OUTPUT_GATE leak scanner.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import secrets
import sqlite3
import sys
import zipfile
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

if __package__:
    from . import analytics_db, archive, guard, mcp_config, selftest, views
else:
    import analytics_db
    import archive
    import guard
    import mcp_config
    import selftest
    import views

# ---------------------------------------------------------------------------
# Compatibility re-exports (public API & M01-M12 test hooks)
# ---------------------------------------------------------------------------

BRIDGE_VERSION = guard.BRIDGE_VERSION
VIEW_SCHEMA_VERSION = guard.VIEW_SCHEMA_VERSION
REPO_ROOT = guard.REPO_ROOT
DEFAULT_OUT_DIR = guard.DEFAULT_OUT_DIR

MAX_ARCHIVE_ENTRIES = archive.MAX_ARCHIVE_ENTRIES
MAX_NOOPBAK_CORE_BYTES = archive.MAX_NOOPBAK_CORE_BYTES
MAX_NOOPBAK_SIDECAR_DB_BYTES = archive.MAX_NOOPBAK_SIDECAR_DB_BYTES
MAX_NOOPBAK_JSON_BYTES = archive.MAX_NOOPBAK_JSON_BYTES
MAX_NOOPBAK_SETTINGS_BYTES = archive.MAX_NOOPBAK_SETTINGS_BYTES
MAX_ACQ_CSV_BYTES = archive.MAX_ACQ_CSV_BYTES
MAX_ACQ_JSON_BYTES = archive.MAX_ACQ_JSON_BYTES
MIN_SQLITE_BYTES = analytics_db.MIN_SQLITE_BYTES
DISK_FLOOR_BYTES = guard.DISK_FLOOR_BYTES
STREAM_CHUNK_BYTES = guard.STREAM_CHUNK_BYTES
MAX_JSON_DEPTH = guard.MAX_JSON_DEPTH

SQLITE_MAGIC = analytics_db.SQLITE_MAGIC
ZIP_LOCAL_MAGIC = archive.ZIP_LOCAL_MAGIC

NOOPBAK_CORE_ENTRY = archive.NOOPBAK_CORE_ENTRY
NOOPBAK_MANIFEST_ENTRY = archive.NOOPBAK_MANIFEST_ENTRY
NOOPBAK_STAGED_MAP = archive.NOOPBAK_STAGED_MAP
NOOPBAK_RECORD_ONLY_ENTRIES = archive.NOOPBAK_RECORD_ONLY_ENTRIES
NOOPBAK_KNOWN_ENTRIES = archive.NOOPBAK_KNOWN_ENTRIES

ACQ_FORMAT_ID = archive.ACQ_FORMAT_ID
ACQ_SUPPORTED_SCHEMA_VERSIONS = archive.ACQ_SUPPORTED_SCHEMA_VERSIONS
ACQ_REQUIRED_ENTRIES = archive.ACQ_REQUIRED_ENTRIES
ACQ_OPTIONAL_ENTRIES = archive.ACQ_OPTIONAL_ENTRIES
ACQ_ALLOWED_ENTRIES = archive.ACQ_ALLOWED_ENTRIES
ACQ_CSV_HEADER = archive.ACQ_CSV_HEADER
ACQ_STREAMS = archive.ACQ_STREAMS
ACQ_TS_SOURCES = archive.ACQ_TS_SOURCES
LINK_LEDGER_FORMAT_ID = archive.LINK_LEDGER_FORMAT_ID
OFFLOAD_LEDGER_FORMAT_ID = archive.OFFLOAD_LEDGER_FORMAT_ID

SIDECAR_SUFFIXES = guard.SIDECAR_SUFFIXES
CLOUD_SYNC_DIR_NAMES = guard.CLOUD_SYNC_DIR_NAMES
PII_PATTERNS = guard.PII_PATTERNS
CREDENTIAL_CONTEXT_RE = guard.CREDENTIAL_CONTEXT_RE
SENSITIVE_CREDENTIAL_KEYS = guard.SENSITIVE_CREDENTIAL_KEYS
REDACTED_PLACEHOLDERS = guard.REDACTED_PLACEHOLDERS
DATE_RE = guard.DATE_RE
SHA256_RE = guard.SHA256_RE
SNAPSHOT_ID_RE = guard.SNAPSHOT_ID_RE
VERSION_TOKEN_RE = guard.VERSION_TOKEN_RE
MIGRATION_TOKEN_RE = guard.MIGRATION_TOKEN_RE
DEVICE_ALIAS_RE = guard.DEVICE_ALIAS_RE
ABS_PATH_RE = guard.ABS_PATH_RE

CORE_STATE_ALLOWLIST = views.CORE_STATE_ALLOWLIST
CORE_TABLE_ALLOWLIST = analytics_db.CORE_TABLE_ALLOWLIST
BIOHACK_TABLE_ALLOWLIST = analytics_db.BIOHACK_TABLE_ALLOWLIST
TRIAL_STATE_ENUM = guard.TRIAL_STATE_ENUM
REFUSAL_CODES = guard.REFUSAL_CODES
ALLOWED_ENUM_TOKENS = guard.ALLOWED_ENUM_TOKENS
ALLOWED_SQL_FUNCTIONS = analytics_db.ALLOWED_SQL_FUNCTIONS
ALLOWED_SQL_PRAGMAS = analytics_db.ALLOWED_SQL_PRAGMAS
ANALYTICS_SCHEMA_SQL = analytics_db.ANALYTICS_SCHEMA_SQL
BIOHACK_MAT_SCHEMA_SQL = analytics_db.BIOHACK_MAT_SCHEMA_SQL

RefusalError = guard.RefusalError
refuse = guard.refuse
_PrivateArgumentParser = guard._PrivateArgumentParser

_remove_tree = guard._remove_tree
_open_exclusive_write = guard._open_exclusive_write
_write_bytes_exclusive = guard._write_bytes_exclusive
_write_bytes_atomic = guard._write_bytes_atomic
_fsync_dir = guard._fsync_dir
_copy_file_exclusive_with_hash = guard._copy_file_exclusive_with_hash
_hash_file_readonly = guard._hash_file_readonly
_recheck_input_fingerprints = guard._recheck_input_fingerprints
_trunc_sha256 = guard._trunc_sha256
_sanitize_version_token = guard._sanitize_version_token
_is_within = guard._is_within
_nearest_existing_ancestor = guard._nearest_existing_ancestor
_has_git_marker = guard._has_git_marker
_check_not_cloud_synced = guard._check_not_cloud_synced
validate_input_archive_path = guard.validate_input_archive_path
validate_out_dir = guard.validate_out_dir
_check_disk_floor = guard._check_disk_floor
_contains_pii_pattern = guard._contains_pii_pattern
_contains_acq_privacy_pattern = guard._contains_acq_privacy_pattern
_is_sensitive_credential_key = guard._is_sensitive_credential_key
_has_nonempty_secret_value = guard._has_nonempty_secret_value
_scan_json_values_for_pii = guard._scan_json_values_for_pii
_check_json_depth = guard._check_json_depth
_parse_strict_json = guard._parse_strict_json
_is_strict_int = guard._is_strict_int
_validate_leaf = guard._validate_leaf
_output_gate_scan = guard._output_gate_scan
render_redacted_json = guard.render_redacted_json
_seal_snapshot_dir = guard._seal_snapshot_dir
_read_current_snapshot_id = guard._read_current_snapshot_id
_resolve_snapshot_dir = guard._resolve_snapshot_dir
_snapshot_has_mcp_config = guard._snapshot_has_mcp_config
_compute_snapshot_id = guard._compute_snapshot_id

_validate_entry_name = archive._validate_entry_name
_open_zip_readonly = archive._open_zip_readonly
_stream_zip_entry = archive._stream_zip_entry
_preflight_zip_entries = archive._preflight_zip_entries
_detect_archive_kind = archive._detect_archive_kind
_validate_and_parse_acquisition = archive._validate_and_parse_acquisition
_extract_noopbak_into_staging = archive._extract_noopbak_into_staging
_extract_acquisition_into_staging = archive._extract_acquisition_into_staging
_load_existing_snapshot_into_staging = archive._load_existing_snapshot_into_staging

_build_temp_view_sql = views._build_temp_view_sql
_sqlite_ro_attach_uri = views._sqlite_ro_attach_uri
_generate_open_sql = views._generate_open_sql

_make_authorizer = analytics_db._make_authorizer
open_ro_sqlite = analytics_db.open_ro_sqlite
_check_sqlite_header_and_wal = analytics_db._check_sqlite_header_and_wal
_run_sqlite_integrity = analytics_db._run_sqlite_integrity
_inspect_core_schema = analytics_db._inspect_core_schema
_inspect_user_version = analytics_db._inspect_user_version
_normalize_wal_staging_copy = analytics_db._normalize_wal_staging_copy
_sqlite_has_json1 = analytics_db._sqlite_has_json1
_extract_biohack_python_rows = analytics_db._extract_biohack_python_rows
_build_analytics_sqlite = analytics_db._build_analytics_sqlite
open_analytics = analytics_db.open_analytics
_load_duckdb_module = analytics_db._load_duckdb_module
_mirror_to_duckdb = analytics_db._mirror_to_duckdb
_verify_duckdb_counts = analytics_db._verify_duckdb_counts
_span_fields = analytics_db._span_fields

_find_binary_in_path = mcp_config._find_binary_in_path
_toml_escape = mcp_config._toml_escape
_build_mcp_snippet = mcp_config._build_mcp_snippet
cmd_mcp_config = mcp_config.cmd_mcp_config

_selftest_build_core_db = selftest._selftest_build_core_db
_selftest_build_acq_zip = selftest._selftest_build_acq_zip


# ---------------------------------------------------------------------------
# Top-level subcommand orchestration
# ---------------------------------------------------------------------------


def cmd_ingest(
    *,
    noopbak: Optional[str],
    acquisitions: Sequence[str],
    out_dir_raw: Optional[str],
    allow_oversize: bool = False,
    quick: bool = False,
    allow_synced: bool = False,
    use_duckdb: bool = False,
    tz_name: Optional[str] = None,
    _force_no_json1: bool = False,
) -> Dict[str, Any]:
    if not noopbak and not acquisitions:
        refuse("ARGS")

    tz_obj: Optional[ZoneInfo] = None
    if tz_name is not None:
        try:
            tz_obj = ZoneInfo(tz_name)
        except ZoneInfoNotFoundError as exc:
            raise RefusalError("INVALID_TZ") from exc

    # Path gates FIRST before creating any filesystem entry.
    out_dir = validate_out_dir(out_dir_raw, allow_synced=allow_synced)
    noopbak_path = validate_input_archive_path(noopbak) if noopbak else None
    acq_paths = [validate_input_archive_path(a) for a in acquisitions]

    # Pre-fingerprint every input archive (T11).
    input_fingerprints: List[Tuple[Path, str, int, str, Tuple[int, int, int, int]]] = []
    if noopbak_path is not None:
        sz, sha, fp = _hash_file_readonly(noopbak_path, chunk_bytes=STREAM_CHUNK_BYTES)
        input_fingerprints.append((noopbak_path, "noopbak", sz, sha, fp))
    for ap in acq_paths:
        sz, sha, fp = _hash_file_readonly(ap, chunk_bytes=STREAM_CHUNK_BYTES)
        input_fingerprints.append((ap, "acquisition", sz, sha, fp))

    # Prepare workspace root (0700) and private staging dir.
    out_dir.mkdir(parents=True, exist_ok=True)
    os.chmod(str(out_dir), 0o700)
    snapshots_root = out_dir / "snapshots"
    snapshots_root.mkdir(exist_ok=True)
    os.chmod(str(snapshots_root), 0o700)

    prior_sid = _read_current_snapshot_id(out_dir)
    prior_dir = (snapshots_root / prior_sid) if prior_sid else None
    prior_had_mcp = bool(prior_dir and prior_dir.is_dir() and _snapshot_has_mcp_config(prior_dir))

    staging_dir = out_dir / f".staging-{secrets.token_hex(8)}"
    staging_dir.mkdir(mode=0o700)
    published = False
    try:
        staged_files: Dict[str, Dict[str, Any]] = {}
        acq_parsed_by_id: Dict[str, Dict[str, Any]] = {}
        noopbak_meta: Optional[Dict[str, Any]] = None
        core_info: Dict[str, Any] = {}
        bio_uv: Optional[int] = None
        ledger_uv: Optional[int] = None
        excluded_entries: Dict[str, Dict[str, Any]] = {}
        ignored_unknown = 0

        if noopbak_path is not None:
            nb = _extract_noopbak_into_staging(
                noopbak_path,
                staging_dir,
                allow_oversize=allow_oversize,
                quick=quick,
                max_core_bytes=MAX_NOOPBAK_CORE_BYTES,
                chunk_bytes=STREAM_CHUNK_BYTES,
            )
            staged_files.update(nb["staged_files"])
            noopbak_meta = nb["manifest_meta"]
            core_info = nb["core_info"]
            bio_uv = nb["bio_user_version"]
            ledger_uv = nb["ledger_user_version"]
            excluded_entries = nb["excluded_entries"]
            ignored_unknown = nb["ignored_unknown_entries"]
        elif prior_dir is not None and prior_dir.is_dir():
            # Acquisition-only ingest attaches to CURRENT snapshot (creating a new immutable snapshot).
            old_files, old_acqs, old_manifest = _load_existing_snapshot_into_staging(
                prior_dir, staging_dir, tz_obj=tz_obj, chunk_bytes=STREAM_CHUNK_BYTES
            )
            staged_files.update(old_files)
            for oa in old_acqs:
                acq_parsed_by_id[oa["export_id"]] = oa
            noopbak_meta = old_manifest.get("noopbak_manifest")
            core_info = old_manifest.get("core_schema") or {}
            bio_uv = old_manifest.get("biohack_user_version")
            ledger_uv = old_manifest.get("ledger_user_version")
            excluded_entries = old_manifest.get("excluded_entries") or {}
            ignored_unknown = int(old_manifest.get("ignored_unknown_entries") or 0)

        for ap in acq_paths:
            parsed, af = _extract_acquisition_into_staging(
                ap, staging_dir, tz_obj=tz_obj, chunk_bytes=STREAM_CHUNK_BYTES
            )
            acq_parsed_by_id[parsed["export_id"]] = parsed
            staged_files.update(af)

        # Content-addressed snapshot ID from sorted (staged_name, source_entry_sha256) pairs (D9).
        id_pairs = [(name, meta["source_entry_sha256"]) for name, meta in staged_files.items()]
        if tz_name is not None:
            id_pairs.append(("__tz__", tz_name))
        snapshot_id = _compute_snapshot_id(id_pairs)
        final_dir = snapshots_root / snapshot_id

        # If identical snapshot already staged, no-op (D9, M12).
        if final_dir.is_dir() and (final_dir / "BRIDGE_MANIFEST.json").is_file():
            _remove_tree(staging_dir)
            _recheck_input_fingerprints(input_fingerprints)
            mcp_stale = bool(prior_had_mcp and prior_sid != snapshot_id)
            if prior_sid != snapshot_id:
                _write_bytes_atomic(out_dir / "CURRENT", (snapshot_id + "\n").encode("utf-8"), mode=0o600)
            duck_status = (
                "mirrored"
                if (final_dir / "analytics.duckdb").is_file()
                else ("unavailable" if use_duckdb else "skipped")
            )
            return {
                "snapshot": snapshot_id,
                "already_staged": True,
                "mcp_config_stale": mcp_stale,
                "check": "quick_check" if quick else "integrity_check",
                "noopbak_source_digest": "none_in_format",
                "duckdb": duck_status,
                "staged_files": len(staged_files),
                "acquisition_exports": len(acq_parsed_by_id),
            }

        has_core = (staging_dir / "core" / "noop-core.sqlite").is_file()
        has_bio = (staging_dir / "biohack" / "goose_biohack.sqlite").is_file()
        has_ledger = (staging_dir / "ledger" / "noop_link_ledger.db").is_file()

        # Build analytics.sqlite
        analytics_path = staging_dir / "analytics.sqlite"
        acq_sorted = [acq_parsed_by_id[k] for k in sorted(acq_parsed_by_id.keys())]
        use_json1 = _build_analytics_sqlite(
            analytics_path,
            snapshot_id=snapshot_id,
            tz_name=tz_name,
            has_core=has_core,
            has_biohack=has_bio,
            has_ledger=has_ledger,
            biohack_path=(staging_dir / "biohack" / "goose_biohack.sqlite") if has_bio else None,
            acq_exports=acq_sorted,
            force_no_json1=_force_no_json1,
        )
        a_bytes, a_sha, _ = _hash_file_readonly(analytics_path)
        staged_files["analytics.sqlite"] = {
            "bytes": a_bytes,
            "source_entry_sha256": a_sha,
            "staged_sha256": a_sha,
            "normalised": False,
        }

        # Inspect core tables for open.sql generation.
        core_tables: Set[str] = set()
        hr_has_ts_source = False
        if has_core:
            c_conn = open_ro_sqlite(staging_dir / "core" / "noop-core.sqlite")
            try:
                core_tables = {
                    r[0]
                    for r in c_conn.execute("SELECT name FROM sqlite_master WHERE type = 'table'").fetchall()
                }
                if "hrSample" in core_tables:
                    cols = {r[1] for r in c_conn.execute("PRAGMA table_info(hrSample)").fetchall()}
                    hr_has_ts_source = "ts_source" in cols
            finally:
                c_conn.close()

        open_sql_text = _generate_open_sql(
            final_snapshot_dir=final_dir,
            has_core=has_core,
            core_tables=core_tables,
            hr_has_ts_source=hr_has_ts_source,
            has_biohack=has_bio,
            has_ledger=has_ledger,
            use_json1=use_json1,
            tz_explicit=bool(tz_name),
        )
        open_sql_bytes = open_sql_text.encode("utf-8")
        _write_bytes_exclusive(staging_dir / "open.sql", open_sql_bytes, mode=0o600)
        staged_files["open.sql"] = {
            "bytes": len(open_sql_bytes),
            "source_entry_sha256": hashlib.sha256(open_sql_bytes).hexdigest(),
            "staged_sha256": hashlib.sha256(open_sql_bytes).hexdigest(),
            "normalised": False,
        }

        # Verify all views compile & optionally mirror to DuckDB (D12).
        duck_status = "skipped"
        duck_counts: Dict[str, int] = {}
        aconn = open_analytics(staging_dir)
        try:
            view_names = [
                r[0]
                for r in aconn.execute("SELECT name FROM sqlite_temp_master WHERE type = 'view'").fetchall()
            ]
            for vn in view_names:
                aconn.execute(f'SELECT * FROM "{vn}" LIMIT 0').fetchall()
            if use_duckdb:
                duck_path = staging_dir / "analytics.duckdb"
                duck_status, duck_counts = _mirror_to_duckdb(aconn, duck_path)
                if duck_status == "mirrored" and duck_path.is_file():
                    d_bytes, d_sha, _ = _hash_file_readonly(duck_path)
                    staged_files["analytics.duckdb"] = {
                        "bytes": d_bytes,
                        "source_entry_sha256": d_sha,
                        "staged_sha256": d_sha,
                        "normalised": False,
                    }
        finally:
            aconn.close()

        # Write BRIDGE_MANIFEST.json.
        source_archives = [
            {"kind": kind, "bytes": sz, "sha256": sha}
            for (_, kind, sz, sha, _) in input_fingerprints
        ]
        bridge_manifest = {
            "bridge_version": BRIDGE_VERSION,
            "view_schema": VIEW_SCHEMA_VERSION,
            "sqlite_version": sqlite3.sqlite_version,
            "snapshot_id": snapshot_id,
            "check": "quick_check" if quick else "integrity_check",
            "noopbak_source_digest": "none_in_format",
            "json1": use_json1,
            "tz": tz_name if tz_name else "UTC",
            "tz_explicit": bool(tz_name),
            "source_archives": source_archives,
            "noopbak_manifest": noopbak_meta,
            "core_schema": core_info,
            "biohack_user_version": bio_uv,
            "ledger_user_version": ledger_uv,
            "excluded_entries": excluded_entries,
            "ignored_unknown_entries": ignored_unknown,
            "duckdb": duck_status,
            "duckdb_row_counts": duck_counts,
            "files": dict(sorted(staged_files.items())),
        }
        manifest_bytes = (json.dumps(bridge_manifest, indent=2, sort_keys=True) + "\n").encode("utf-8")
        _write_bytes_exclusive(staging_dir / "BRIDGE_MANIFEST.json", manifest_bytes, mode=0o600)

        # Seal interior (0400 files, 0500 subdirs, 0700 mcp/), atomically rename (T16), then seal root 0500.
        _seal_snapshot_dir(staging_dir, seal_root=False)
        _fsync_dir(snapshots_root)
        os.rename(str(staging_dir), str(final_dir))
        published = True
        os.chmod(str(final_dir), 0o500)
        _fsync_dir(snapshots_root)

        # Update CURRENT text pointer (no symlinks).
        _write_bytes_atomic(out_dir / "CURRENT", (snapshot_id + "\n").encode("utf-8"), mode=0o600)

        # Re-fingerprint input archives to prove zero mutation (T11).
        _recheck_input_fingerprints(input_fingerprints)

        mcp_stale = bool(prior_had_mcp and prior_sid != snapshot_id)
        return {
            "snapshot": snapshot_id,
            "already_staged": False,
            "mcp_config_stale": mcp_stale,
            "check": "quick_check" if quick else "integrity_check",
            "noopbak_source_digest": "none_in_format",
            "duckdb": duck_status,
            "staged_files": len(staged_files),
            "acquisition_exports": len(acq_parsed_by_id),
            "ignored_unknown_entries": ignored_unknown,
            "core_normalised": bool(staged_files.get("core/noop-core.sqlite", {}).get("normalised", False)),
            "biohack_normalised": bool(staged_files.get("biohack/goose_biohack.sqlite", {}).get("normalised", False)),
        }
    finally:
        if not published:
            _remove_tree(staging_dir)


def cmd_verify_archive(
    archive_raw: str,
    *,
    deep: bool = False,
    allow_oversize: bool = False,
    quick: bool = False,
) -> Dict[str, Any]:
    return archive.verify_archive(
        archive_raw,
        deep=deep,
        allow_oversize=allow_oversize,
        quick=quick,
        max_core_bytes=MAX_NOOPBAK_CORE_BYTES,
        chunk_bytes=STREAM_CHUNK_BYTES,
    )


def cmd_verify_workspace(
    *,
    out_dir_raw: Optional[str],
    snapshot_id: Optional[str],
    allow_synced: bool = False,
) -> Dict[str, Any]:
    return analytics_db.verify_workspace(
        out_dir_raw=out_dir_raw,
        snapshot_id=snapshot_id,
        allow_synced=allow_synced,
    )


def cmd_query_summary(
    *,
    out_dir_raw: Optional[str],
    snapshot_id: Optional[str],
    section: str = "all",
    include_dates: bool = False,
    allow_synced: bool = False,
) -> Tuple[Dict[str, Any], List[str]]:
    return analytics_db.query_summary(
        out_dir_raw=out_dir_raw,
        snapshot_id=snapshot_id,
        section=section,
        include_dates=include_dates,
        allow_synced=allow_synced,
    )


def cmd_selftest() -> Dict[str, Any]:
    return selftest.run_selftest(
        cmd_ingest_fn=cmd_ingest,
        cmd_verify_archive_fn=cmd_verify_archive,
        cmd_verify_workspace_fn=cmd_verify_workspace,
        cmd_query_summary_fn=cmd_query_summary,
        cmd_mcp_config_fn=cmd_mcp_config,
    )


# ---------------------------------------------------------------------------
# CLI entrypoint (exact subcommands, D14)
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = _PrivateArgumentParser(prog="goose_bridge.py", add_help=True)
    sub = parser.add_subparsers(dest="command", required=True)

    p_in = sub.add_parser("ingest")
    p_in.add_argument("--noopbak", default=None)
    p_in.add_argument("--acquisition", action="append", default=[])
    p_in.add_argument("--out", default=None)
    p_in.add_argument("--allow-oversize", action="store_true")
    p_in.add_argument("--quick", action="store_true")
    p_in.add_argument("--allow-synced", action="store_true")
    p_in.add_argument("--duckdb", action="store_true")
    p_in.add_argument("--tz", default=None)

    p_ver = sub.add_parser("verify")
    p_ver.add_argument("--archive", default=None)
    p_ver.add_argument("--deep", action="store_true")
    p_ver.add_argument("--allow-oversize", action="store_true")
    p_ver.add_argument("--quick", action="store_true")
    p_ver.add_argument("--out", default=None)
    p_ver.add_argument("--snapshot", default=None)
    p_ver.add_argument("--allow-synced", action="store_true")

    p_qs = sub.add_parser("query-summary")
    p_qs.add_argument("--out", default=None)
    p_qs.add_argument("--snapshot", default=None)
    p_qs.add_argument(
        "--section",
        default="all",
        choices=("all", "core", "provenance", "sleep", "charge", "trials", "acquisition"),
    )
    p_qs.add_argument("--dates", action="store_true")
    p_qs.add_argument("--allow-synced", action="store_true")

    p_mcp = sub.add_parser("mcp-config")
    p_mcp.add_argument("--out", default=None)
    p_mcp.add_argument("--snapshot", default=None)
    p_mcp.add_argument("--binary", default=None)
    p_mcp.add_argument("--format", default="claude-json", choices=("claude-json", "codex-toml"))
    p_mcp.add_argument("--device-alias", default=None)
    p_mcp.add_argument("--reveal", action="store_true")
    p_mcp.add_argument("--allow-synced", action="store_true")

    for command in ("imu-verify", "imu-ingest"):
        imu = sub.add_parser(command)
        imu.add_argument("--archive", required=True, help="local IMU session ZIP")
        imu.add_argument("--gravity", help="1 Hz CSV with unix,gravity_x,gravity_y,gravity_z in g")
        if command == "imu-ingest":
            imu.add_argument("--out", required=True, help="new local replay directory")
            imu.add_argument("--parquet", action="store_true")

    sub.add_parser("selftest")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    try:
        parser = build_parser()
        args = parser.parse_args(argv)

        if args.command in ("imu-verify", "imu-ingest"):
            if __package__:
                from . import imu_replay
            else:
                import imu_replay
            path = validate_input_archive_path(args.archive)
            gravity = validate_input_archive_path(args.gravity) if args.gravity else None
            out = validate_out_dir(args.out) if args.command == "imu-ingest" else None
            try:
                report = imu_replay.run(path, out, gravity, getattr(args, "parquet", False))
            except (ValueError, KeyError, zipfile.BadZipFile, OSError):
                refuse("INTEGRITY_FAILED")
            print(json.dumps(report, sort_keys=True))
            return 0

        if args.command == "ingest":
            payload = cmd_ingest(
                noopbak=args.noopbak,
                acquisitions=args.acquisition,
                out_dir_raw=args.out,
                allow_oversize=args.allow_oversize,
                quick=args.quick,
                allow_synced=args.allow_synced,
                use_duckdb=args.duckdb,
                tz_name=args.tz,
            )
            out_str = render_redacted_json(payload, allow_dates=False)
            sys.stdout.write(out_str + "\n")
            return 0

        if args.command == "verify":
            if args.archive:
                payload = cmd_verify_archive(
                    args.archive,
                    deep=args.deep,
                    allow_oversize=args.allow_oversize,
                    quick=args.quick,
                )
            else:
                payload = cmd_verify_workspace(
                    out_dir_raw=args.out,
                    snapshot_id=args.snapshot,
                    allow_synced=args.allow_synced,
                )
            out_str = render_redacted_json(payload, allow_dates=False)
            sys.stdout.write(out_str + "\n")
            return 0

        if args.command == "query-summary":
            payload, forbidden = cmd_query_summary(
                out_dir_raw=args.out,
                snapshot_id=args.snapshot,
                section=args.section,
                include_dates=args.dates,
                allow_synced=args.allow_synced,
            )
            out_str = render_redacted_json(
                payload,
                allow_dates=args.dates,
                forbidden_tokens=forbidden,
            )
            sys.stdout.write(out_str + "\n")
            return 0

        if args.command == "mcp-config":
            payload_opt, reveal_text, forbidden = cmd_mcp_config(
                out_dir_raw=args.out,
                snapshot_id=args.snapshot,
                binary_raw=args.binary,
                fmt=args.format,
                device_alias=args.device_alias,
                reveal=args.reveal,
                allow_synced=args.allow_synced,
            )
            if reveal_text is not None:
                sys.stdout.write(reveal_text)
                return 0
            assert payload_opt is not None
            out_str = render_redacted_json(
                payload_opt,
                allow_dates=False,
                forbidden_tokens=forbidden,
            )
            sys.stdout.write(out_str + "\n")
            return 0

        if args.command == "selftest":
            payload = cmd_selftest()
            out_str = render_redacted_json(payload, allow_dates=False)
            sys.stdout.write(out_str + "\n")
            return 0

        refuse("ARGS")
    except RefusalError as exc:
        sys.stderr.write(f"REFUSED: {exc.code}\n")
        return exc.exit_code
    except KeyboardInterrupt:
        sys.stderr.write("REFUSED: INTERRUPTED\n")
        return 2
    except SystemExit as exc:
        code = exc.code if isinstance(exc.code, int) else 2
        if code == 0:
            return 0
        sys.stderr.write("REFUSED: ARGS\n")
        return 2
    except Exception:
        sys.stderr.write("REFUSED: INTERNAL_ERROR\n")
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
