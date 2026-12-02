"""Safe ZIP streaming, .noopbak and acquisition archive validation & extraction (W6.4, #1).

Pure Python 3 standard library only (zero network, zero subprocess, zero shutil).
"""

from __future__ import annotations

import csv
import datetime as dt
import hashlib
import io
import os
import stat
import tempfile
import zipfile
import zlib
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Set, Tuple
from zoneinfo import ZoneInfo

if __package__:
    from .analytics_db import (
        MIN_SQLITE_BYTES,
        SQLITE_MAGIC,
        _check_sqlite_header_and_wal,
        _inspect_core_schema,
        _inspect_user_version,
        _normalize_wal_staging_copy,
        _run_sqlite_integrity,
    )
    from .guard import (
        REPO_ROOT,
        SHA256_RE,
        SIDECAR_SUFFIXES,
        STREAM_CHUNK_BYTES,
        RefusalError,
        _check_disk_floor,
        _contains_acq_privacy_pattern,
        _copy_file_exclusive_with_hash,
        _hash_file_readonly,
        _is_strict_int,
        _is_within,
        _open_exclusive_write,
        _parse_strict_json,
        _recheck_input_fingerprints,
        _sanitize_version_token,
        _scan_json_values_for_pii,
        _write_bytes_exclusive,
        refuse,
        validate_input_archive_path,
    )
else:
    from analytics_db import (
        MIN_SQLITE_BYTES,
        SQLITE_MAGIC,
        _check_sqlite_header_and_wal,
        _inspect_core_schema,
        _inspect_user_version,
        _normalize_wal_staging_copy,
        _run_sqlite_integrity,
    )
    from guard import (
        REPO_ROOT,
        SHA256_RE,
        SIDECAR_SUFFIXES,
        STREAM_CHUNK_BYTES,
        RefusalError,
        _check_disk_floor,
        _contains_acq_privacy_pattern,
        _copy_file_exclusive_with_hash,
        _hash_file_readonly,
        _is_strict_int,
        _is_within,
        _open_exclusive_write,
        _parse_strict_json,
        _recheck_input_fingerprints,
        _sanitize_version_token,
        _scan_json_values_for_pii,
        _write_bytes_exclusive,
        refuse,
        validate_input_archive_path,
    )

# --- Configurable caps (overrideable via parameters so M04 tests can lower them) ---
MAX_ARCHIVE_ENTRIES = 16
MAX_NOOPBAK_CORE_BYTES = 5_368_709_120          # 5 GiB (overrideable via --allow-oversize)
MAX_NOOPBAK_SIDECAR_DB_BYTES = 134_217_728      # 128 MiB
MAX_NOOPBAK_JSON_BYTES = 8_388_608              # 8 MiB
MAX_NOOPBAK_SETTINGS_BYTES = 1_048_576          # 1 MiB
MAX_ACQ_CSV_BYTES = 67_108_864                  # 64 MiB
MAX_ACQ_JSON_BYTES = 8_388_608                  # 8 MiB

ZIP_LOCAL_MAGIC = b"PK\x03\x04"

# --- Closed archive entry maps ---
NOOPBAK_CORE_ENTRY = "noop-backup.sqlite"
NOOPBAK_MANIFEST_ENTRY = "manifest.json"
NOOPBAK_STAGED_MAP: Dict[str, str] = {
    "noop-backup.sqlite": "core/noop-core.sqlite",
    "goose_biohack.sqlite": "biohack/goose_biohack.sqlite",
    "noop_link_ledger.db": "ledger/noop_link_ledger.db",
}
NOOPBAK_RECORD_ONLY_ENTRIES = frozenset({"settings.json", "defaults.plist", "goose_prefs.json"})
NOOPBAK_KNOWN_ENTRIES = frozenset(
    set(NOOPBAK_STAGED_MAP.keys()) | NOOPBAK_RECORD_ONLY_ENTRIES | {NOOPBAK_MANIFEST_ENTRY}
)

ACQ_FORMAT_ID = "goose-acquisition-export-v1"
ACQ_SUPPORTED_SCHEMA_VERSIONS = (1, 2)
ACQ_REQUIRED_ENTRIES = frozenset({"hr_rr_24h.csv", "ledger.json", "schema.json", "manifest.json"})
ACQ_OPTIONAL_ENTRIES = frozenset({"offload_ledger.json"})
ACQ_ALLOWED_ENTRIES = ACQ_REQUIRED_ENTRIES | ACQ_OPTIONAL_ENTRIES
ACQ_CSV_HEADER = ("unix_s", "iso_utc", "stream", "hr_bpm", "rr_ms", "ts_source", "recv_ms")
ACQ_STREAMS = frozenset({"hr", "hr_alt", "rr"})
ACQ_TS_SOURCES = frozenset({
    "phone-receipt",
    "strap-clock-corrected",
    "strap-clock-raw",
    "imported",
    "unknown-legacy",
})
LINK_LEDGER_FORMAT_ID = "goose-link-ledger-v2"
OFFLOAD_LEDGER_FORMAT_ID = "goose-offload-ledger-v1"


# ---------------------------------------------------------------------------
# Archive inspection & streamed extraction (T1-T8, D3, D4, D8, D10)
# ---------------------------------------------------------------------------


def _validate_entry_name(info: zipfile.ZipInfo) -> str:
    name = info.filename
    if info.is_dir() or name.endswith("/"):
        refuse("UNSAFE_ENTRY")
    mode = (info.external_attr >> 16) & 0o170000
    if mode == stat.S_IFLNK:
        refuse("UNSAFE_ENTRY")
    if (
        not name
        or "/" in name
        or "\\" in name
        or ".." in name
        or "\x00" in name
        or ":" in name
        or name.startswith(".")
    ):
        refuse("UNSAFE_ENTRY")
    lower = name.lower()
    if any(lower.endswith(suf) for suf in SIDECAR_SUFFIXES):
        refuse("SIDECAR_PRESENT")
    if info.flag_bits & 0x1:
        refuse("UNSUPPORTED_ENTRY")
    if info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
        refuse("UNSUPPORTED_ENTRY")
    return name


def _open_zip_readonly(archive_path: Path) -> Tuple[Any, zipfile.ZipFile]:
    """Open archive strictly O_RDONLY|O_NOFOLLOW and verify ZIP magic (D8)."""
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(str(archive_path), flags)
    except OSError as exc:
        raise RefusalError("INPUT_UNREADABLE") from exc
    fobj = os.fdopen(fd, "rb")
    try:
        head = fobj.read(16)
        if head.startswith(SQLITE_MAGIC):
            refuse("NOT_AN_ARCHIVE")
        if not head.startswith(ZIP_LOCAL_MAGIC):
            refuse("NOT_AN_ARCHIVE")
        fobj.seek(0)
        zf = zipfile.ZipFile(fobj, "r")
        return fobj, zf
    except RefusalError:
        fobj.close()
        raise
    except (zipfile.BadZipFile, OSError, EOFError, ValueError) as exc:
        fobj.close()
        raise RefusalError("ARCHIVE_CORRUPT") from exc


def _stream_zip_entry(
    zf: zipfile.ZipFile,
    info: zipfile.ZipInfo,
    max_bytes: Optional[int],
    dest_path: Optional[Path] = None,
    collect_bytes: bool = False,
    head_bytes: int = 0,
    chunk_bytes: Optional[int] = None,
) -> Tuple[int, str, Optional[bytes]]:
    """Stream a single ZIP entry with hard byte cap, CRC-32 verification, and SHA-256.

    Decompresses directly with bounded zlib output chunks so a forged central-directory
    file_size can neither bypass SIZE_CAP nor blow up memory/disk on any Python version.
    """
    read_chunk = STREAM_CHUNK_BYTES if chunk_bytes is None else chunk_bytes
    if info.file_size < 0 or info.compress_size < 0 or info.header_offset < 0:
        refuse("ARCHIVE_CORRUPT")
    if info.compress_type == zipfile.ZIP_STORED and info.compress_size != info.file_size:
        refuse("ARCHIVE_CORRUPT")
    if max_bytes is not None and info.file_size > max_bytes:
        refuse("SIZE_CAP")

    fp = zf.fp
    if fp is None:
        refuse("ARCHIVE_CORRUPT")

    try:
        fp.seek(info.header_offset)
        lhdr = fp.read(30)
    except OSError as exc:
        raise RefusalError("ARCHIVE_CORRUPT") from exc
    if len(lhdr) != 30 or lhdr[:4] != ZIP_LOCAL_MAGIC:
        refuse("ARCHIVE_CORRUPT")
    fname_len = int.from_bytes(lhdr[26:28], "little")
    extra_len = int.from_bytes(lhdr[28:30], "little")
    data_offset = info.header_offset + 30 + fname_len + extra_len
    try:
        fp.seek(data_offset)
    except OSError as exc:
        raise RefusalError("ARCHIVE_CORRUPT") from exc

    out_fd: Optional[int] = None
    buf = bytearray() if (collect_bytes or head_bytes > 0) else None
    h = hashlib.sha256()
    running_crc = 0
    written = 0

    def _consume(out_chunk: bytes) -> None:
        nonlocal running_crc, written
        if not out_chunk:
            return
        if max_bytes is not None and written + len(out_chunk) > max_bytes:
            refuse("SIZE_CAP")
        running_crc = zlib.crc32(out_chunk, running_crc)
        h.update(out_chunk)
        written += len(out_chunk)
        if out_fd is not None:
            view = memoryview(out_chunk)
            off = 0
            while off < len(view):
                w = os.write(out_fd, view[off:])
                if w <= 0:
                    refuse("OUT_UNSAFE")
                off += w
        if buf is not None:
            if collect_bytes:
                buf.extend(out_chunk)
            elif len(buf) < head_bytes:
                buf.extend(out_chunk[: head_bytes - len(buf)])

    if dest_path is not None:
        dest_path.parent.mkdir(parents=True, exist_ok=True)
        out_fd = _open_exclusive_write(dest_path, mode=0o600)
    try:
        comp_left = info.compress_size
        if info.compress_type == zipfile.ZIP_STORED:
            while comp_left > 0:
                chunk = fp.read(min(read_chunk, comp_left))
                if not chunk:
                    refuse("ARCHIVE_CORRUPT")
                comp_left -= len(chunk)
                _consume(chunk)
        elif info.compress_type == zipfile.ZIP_DEFLATED:
            decomp = zlib.decompressobj(-zlib.MAX_WBITS)
            while comp_left > 0:
                comp_chunk = fp.read(min(read_chunk, comp_left))
                if not comp_chunk:
                    refuse("ARCHIVE_CORRUPT")
                comp_left -= len(comp_chunk)
                out_chunk = decomp.decompress(comp_chunk, read_chunk)
                _consume(out_chunk)
                while decomp.unconsumed_tail:
                    out_chunk = decomp.decompress(decomp.unconsumed_tail, read_chunk)
                    if not out_chunk:
                        break
                    _consume(out_chunk)
            # Drain any remaining buffered decompressed bytes.
            while True:
                tail = decomp.flush(read_chunk)
                if not tail:
                    break
                _consume(tail)
            if not decomp.eof:
                refuse("ARCHIVE_CORRUPT")
        else:
            refuse("UNSUPPORTED_ENTRY")

        if (running_crc & 0xFFFFFFFF) != (info.CRC & 0xFFFFFFFF):
            refuse("ARCHIVE_CORRUPT")
        if written != info.file_size:
            refuse("ARCHIVE_CORRUPT")
        if out_fd is not None:
            os.fsync(out_fd)
    except RefusalError:
        raise
    except (zipfile.BadZipFile, zlib.error, EOFError, RuntimeError, OSError) as exc:
        raise RefusalError("ARCHIVE_CORRUPT") from exc
    finally:
        if out_fd is not None:
            os.close(out_fd)
    return written, h.hexdigest(), (bytes(buf) if buf is not None else None)


def _preflight_zip_entries(zf: zipfile.ZipFile) -> Dict[str, zipfile.ZipInfo]:
    infos = zf.infolist()
    if len(infos) > MAX_ARCHIVE_ENTRIES:
        refuse("SIZE_CAP")
    by_name: Dict[str, zipfile.ZipInfo] = {}
    for info in infos:
        name = _validate_entry_name(info)
        if name in by_name:
            refuse("DUPLICATE_ENTRY")
        by_name[name] = info
    return by_name


def _detect_archive_kind(
    by_name: Mapping[str, zipfile.ZipInfo],
    zf: zipfile.ZipFile,
    *,
    chunk_bytes: Optional[int] = None,
) -> str:
    if NOOPBAK_CORE_ENTRY in by_name:
        return "noopbak"
    if "manifest.json" in by_name:
        info = by_name["manifest.json"]
        if info.file_size <= MAX_ACQ_JSON_BYTES:
            _, _, raw = _stream_zip_entry(
                zf, info, MAX_ACQ_JSON_BYTES, collect_bytes=True, chunk_bytes=chunk_bytes
            )
            if raw is not None:
                parsed = _parse_strict_json(raw, refusal_code="MANIFEST_INVALID")
                if isinstance(parsed, dict) and parsed.get("format") == ACQ_FORMAT_ID:
                    return "acquisition"
    refuse("ARCHIVE_CORRUPT")


# ---------------------------------------------------------------------------
# Acquisition export validation & parsing (§1.4)
# ---------------------------------------------------------------------------


def _validate_acq_manifest_and_ledgers(
    extracted: Mapping[str, Tuple[int, str, bytes]],
) -> Tuple[Dict[str, Any], Dict[str, Any], Optional[Dict[str, Any]]]:
    """Screen all JSON files for PII, parse strictly, and verify manifest/digests/ledgers."""
    json_entries = [k for k in extracted.keys() if k.endswith(".json")]
    parsed_jsons: Dict[str, Any] = {}
    for jname in json_entries:
        _, _, raw = extracted[jname]
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise RefusalError("MANIFEST_INVALID") from exc
        if _contains_acq_privacy_pattern(text):
            refuse("PII_PATTERN")
        parsed = _parse_strict_json(raw, refusal_code="MANIFEST_INVALID")
        if _scan_json_values_for_pii(parsed):
            refuse("PII_PATTERN")
        parsed_jsons[jname] = parsed

    manifest = parsed_jsons.get("manifest.json")
    if not isinstance(manifest, dict):
        refuse("MANIFEST_INVALID")

    if manifest.get("format") != ACQ_FORMAT_ID:
        refuse("MANIFEST_INVALID")
    schema_version = manifest.get("schema_version")
    if not _is_strict_int(schema_version) or schema_version not in ACQ_SUPPORTED_SCHEMA_VERSIONS:
        refuse("MANIFEST_INVALID")

    coverage = manifest.get("coverage")
    if coverage is not None and not isinstance(coverage, list):
        refuse("MANIFEST_INVALID")

    unexported_pruned_count = manifest.get("unexported_pruned_count")
    if unexported_pruned_count is not None and (
        not _is_strict_int(unexported_pruned_count) or unexported_pruned_count < 0
    ):
        refuse("MANIFEST_INVALID")

    redaction = manifest.get("redaction")
    if not isinstance(redaction, dict) or redaction.get("result") != "clean":
        refuse("MANIFEST_INVALID")

    files_map = manifest.get("files")
    if not isinstance(files_map, dict):
        refuse("MANIFEST_INVALID")

    non_manifest_present = {k for k in extracted.keys() if k != "manifest.json"}
    if set(files_map.keys()) != non_manifest_present:
        refuse("MANIFEST_MISMATCH")

    # Verify per-file bytes and SHA-256 computed in extraction stream.
    for fname, meta in files_map.items():
        if not isinstance(meta, dict):
            refuse("MANIFEST_INVALID")
        exp_bytes = meta.get("bytes")
        exp_sha = meta.get("sha256")
        if not _is_strict_int(exp_bytes) or not isinstance(exp_sha, str) or not SHA256_RE.fullmatch(exp_sha.lower()):
            refuse("MANIFEST_INVALID")
        act_bytes, act_sha, _ = extracted[fname]
        if act_bytes != exp_bytes or act_sha != exp_sha.lower():
            refuse("DIGEST_MISMATCH")

    # Validate window.
    window = manifest.get("window")
    if not isinstance(window, dict):
        refuse("MANIFEST_INVALID")
    from_s = window.get("from_unix_s")
    to_s = window.get("to_unix_s")
    if not _is_strict_int(from_s) or not _is_strict_int(to_s) or (to_s - from_s) != 86_400:
        refuse("MANIFEST_INVALID")

    # Validate counts & ts_source_counts shapes.
    counts_decl = manifest.get("counts")
    ts_counts_decl = manifest.get("ts_source_counts")
    if not isinstance(counts_decl, dict) or set(counts_decl.keys()) != ACQ_STREAMS:
        refuse("MANIFEST_INVALID")
    for s in ACQ_STREAMS:
        if not _is_strict_int(counts_decl[s]) or counts_decl[s] < 0:
            refuse("MANIFEST_INVALID")
    if not isinstance(ts_counts_decl, dict) or set(ts_counts_decl.keys()) != ACQ_STREAMS:
        refuse("MANIFEST_INVALID")
    for s in ACQ_STREAMS:
        sub = ts_counts_decl[s]
        if not isinstance(sub, dict):
            refuse("MANIFEST_INVALID")
        for tag, cnt in sub.items():
            if tag not in ACQ_TS_SOURCES or not _is_strict_int(cnt) or cnt < 0:
                refuse("MANIFEST_INVALID")

    # Validate ledger_formats and ledger JSONs.
    ledger_formats = manifest.get("ledger_formats")
    if not isinstance(ledger_formats, dict):
        refuse("MANIFEST_INVALID")
    if ledger_formats.get("ledger.json") != LINK_LEDGER_FORMAT_ID:
        refuse("MANIFEST_MISMATCH")
    ledger_obj = parsed_jsons.get("ledger.json")
    if not isinstance(ledger_obj, dict) or ledger_obj.get("format") != LINK_LEDGER_FORMAT_ID:
        refuse("MANIFEST_MISMATCH")

    offload_obj: Optional[Dict[str, Any]] = None
    if "offload_ledger.json" in extracted:
        if ledger_formats.get("offload_ledger.json") != OFFLOAD_LEDGER_FORMAT_ID:
            refuse("MANIFEST_MISMATCH")
        offload_obj = parsed_jsons.get("offload_ledger.json")
        if not isinstance(offload_obj, dict) or offload_obj.get("format") != OFFLOAD_LEDGER_FORMAT_ID:
            refuse("MANIFEST_MISMATCH")
    elif ledger_formats.get("offload_ledger.json") is not None:
        refuse("MANIFEST_MISMATCH")

    # Validate schema.json 1:1 against CSV header.
    schema_obj = parsed_jsons.get("schema.json")
    if not isinstance(schema_obj, dict) or not isinstance(schema_obj.get("columns"), list):
        refuse("MANIFEST_MISMATCH")
    schema_cols = tuple(c.get("name") for c in schema_obj["columns"] if isinstance(c, dict))
    if schema_cols != ACQ_CSV_HEADER:
        refuse("MANIFEST_MISMATCH")

    return manifest, ledger_obj, offload_obj


def _parse_acq_csv_rows(
    csv_raw: bytes,
    *,
    from_s: int,
    to_s: int,
    counts_decl: Mapping[str, int],
    ts_counts_decl: Mapping[str, Mapping[str, int]],
    tz_obj: Optional[ZoneInfo],
) -> Tuple[
    Dict[str, int],
    Dict[str, Dict[str, int]],
    List[Tuple[str, int, str, int, int, Optional[int], Optional[str]]],
]:
    """Parse and cross-check hr_rr_24h.csv rows against declared manifest counts."""
    try:
        csv_text = csv_raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise RefusalError("MANIFEST_MISMATCH") from exc
    if _contains_acq_privacy_pattern(csv_text):
        refuse("PII_PATTERN")

    reader = csv.reader(io.StringIO(csv_text, newline=""))
    try:
        header = tuple(next(reader))
    except StopIteration as exc:
        raise RefusalError("MANIFEST_MISMATCH") from exc
    if header != ACQ_CSV_HEADER:
        refuse("MANIFEST_MISMATCH")

    recounted: Dict[str, int] = {"hr": 0, "hr_alt": 0, "rr": 0}
    recounted_ts: Dict[str, Dict[str, int]] = {"hr": {}, "hr_alt": {}, "rr": {}}
    sample_rows: List[Tuple[str, int, str, int, int, Optional[int], Optional[str]]] = []
    seen_primary_hr_ts: Set[int] = set()
    seen_alt_hr_keys: Set[Tuple[int, str]] = set()
    occ_counts: Dict[Tuple[str, int, str, int], int] = {}

    for row in reader:
        if len(row) != 7:
            refuse("MANIFEST_MISMATCH")
        unix_str, _iso_utc, stream, hr_str, rr_str, ts_source, recv_str = row
        try:
            unix_s = int(unix_str)
        except ValueError as exc:
            raise RefusalError("MANIFEST_MISMATCH") from exc
        if unix_s < from_s or unix_s >= to_s:
            refuse("MANIFEST_MISMATCH")
        if stream not in ACQ_STREAMS or ts_source not in ACQ_TS_SOURCES:
            refuse("MANIFEST_MISMATCH")
        if stream == "hr_alt" and ts_source == "unknown-legacy":
            refuse("MANIFEST_MISMATCH")

        recv_ms: Optional[int]
        if recv_str == "":
            recv_ms = None
        else:
            try:
                recv_ms = int(recv_str)
            except ValueError as exc:
                raise RefusalError("MANIFEST_MISMATCH") from exc
            if recv_ms <= 0:
                refuse("MANIFEST_MISMATCH")

        if ts_source == "phone-receipt" and (recv_ms is None or recv_ms <= 0):
            refuse("MANIFEST_MISMATCH")
        if ts_source == "unknown-legacy" and recv_ms is not None:
            refuse("MANIFEST_MISMATCH")

        if stream in ("hr", "hr_alt"):
            if hr_str == "" or rr_str != "":
                refuse("MANIFEST_MISMATCH")
            try:
                val = int(hr_str)
            except ValueError as exc:
                raise RefusalError("MANIFEST_MISMATCH") from exc
        else:
            if rr_str == "" or hr_str != "":
                refuse("MANIFEST_MISMATCH")
            try:
                val = int(rr_str)
            except ValueError as exc:
                raise RefusalError("MANIFEST_MISMATCH") from exc

        if stream == "hr":
            if unix_s in seen_primary_hr_ts:
                refuse("MANIFEST_MISMATCH")
            seen_primary_hr_ts.add(unix_s)
        elif stream == "hr_alt":
            alt_key = (unix_s, ts_source)
            if alt_key in seen_alt_hr_keys:
                refuse("MANIFEST_MISMATCH")
            seen_alt_hr_keys.add(alt_key)

        occ_key = (stream, unix_s, ts_source, val)
        occ_idx = occ_counts.get(occ_key, 0)
        occ_counts[occ_key] = occ_idx + 1

        local_day: Optional[str] = None
        if tz_obj is not None:
            local_day = dt.datetime.fromtimestamp(unix_s, tz=dt.timezone.utc).astimezone(tz_obj).strftime("%Y-%m-%d")

        recounted[stream] += 1
        recounted_ts[stream][ts_source] = recounted_ts[stream].get(ts_source, 0) + 1
        sample_rows.append((stream, unix_s, ts_source, val, occ_idx, recv_ms, local_day))

    if recounted != {s: counts_decl[s] for s in ACQ_STREAMS}:
        refuse("MANIFEST_MISMATCH")

    # Compare per-stream ts_source tallies (normalize omitted 0-count keys).
    for s in ACQ_STREAMS:
        norm_decl = {k: v for k, v in ts_counts_decl[s].items() if v > 0}
        if recounted_ts[s] != norm_decl:
            refuse("MANIFEST_MISMATCH")

    return recounted, recounted_ts, sample_rows


def _validate_and_parse_acquisition(
    extracted: Mapping[str, Tuple[int, str, bytes]],
    tz_obj: Optional[ZoneInfo],
) -> Dict[str, Any]:
    """Full §1.4 validation over extracted acquisition entries."""
    manifest, ledger_obj, offload_obj = _validate_acq_manifest_and_ledgers(extracted)
    from_s = manifest["window"]["from_unix_s"]
    to_s = manifest["window"]["to_unix_s"]
    recounted, recounted_ts, sample_rows = _parse_acq_csv_rows(
        extracted["hr_rr_24h.csv"][2],
        from_s=from_s,
        to_s=to_s,
        counts_decl=manifest["counts"],
        ts_counts_decl=manifest["ts_source_counts"],
        tz_obj=tz_obj,
    )
    manifest_sha = extracted["manifest.json"][1]
    return {
        "export_id": manifest_sha,
        "schema_version": manifest["schema_version"],
        "coverage": manifest.get("coverage"),
        "unexported_pruned_count": manifest.get("unexported_pruned_count"),
        "from_unix_s": from_s,
        "to_unix_s": to_s,
        "counts": recounted,
        "ts_source_counts": recounted_ts,
        "app_version": _sanitize_version_token(manifest.get("app_version")),
        "files": {k: {"bytes": v[0], "sha256": v[1]} for k, v in extracted.items() if k != "manifest.json"},
        "sample_rows": sample_rows,
        "ledger": ledger_obj,
        "offload_ledger": offload_obj,
    }


# ---------------------------------------------------------------------------
# Staging extraction & archive verification
# ---------------------------------------------------------------------------


def _extract_noopbak_into_staging(
    archive_path: Path,
    staging_dir: Path,
    *,
    allow_oversize: bool,
    quick: bool,
    max_core_bytes: Optional[int] = None,
    chunk_bytes: Optional[int] = None,
) -> Dict[str, Any]:
    core_cap = MAX_NOOPBAK_CORE_BYTES if max_core_bytes is None else max_core_bytes
    fobj, zf = _open_zip_readonly(archive_path)
    try:
        by_name = _preflight_zip_entries(zf)
        if NOOPBAK_CORE_ENTRY not in by_name:
            refuse("ARCHIVE_CORRUPT")
        if NOOPBAK_MANIFEST_ENTRY not in by_name:
            refuse("MANIFEST_INVALID")

        # Declared size caps before extracting a single byte (T4).
        total_declared = 0
        for name, info in by_name.items():
            if name == NOOPBAK_CORE_ENTRY:
                if info.file_size < MIN_SQLITE_BYTES:
                    refuse("ARCHIVE_CORRUPT")
                if not allow_oversize and info.file_size > core_cap:
                    refuse("SIZE_CAP")
                total_declared += info.file_size
            elif name in ("goose_biohack.sqlite", "noop_link_ledger.db"):
                if info.file_size < MIN_SQLITE_BYTES:
                    refuse("ARCHIVE_CORRUPT")
                if info.file_size > MAX_NOOPBAK_SIDECAR_DB_BYTES:
                    refuse("SIZE_CAP")
                total_declared += info.file_size
            elif name == "settings.json":
                if info.file_size > MAX_NOOPBAK_SETTINGS_BYTES:
                    refuse("SIZE_CAP")
            elif name in (NOOPBAK_MANIFEST_ENTRY, "defaults.plist", "goose_prefs.json"):
                if info.file_size > MAX_NOOPBAK_JSON_BYTES:
                    refuse("SIZE_CAP")

        total_cap = (
            core_cap
            + 2 * MAX_NOOPBAK_SIDECAR_DB_BYTES
            + 3 * MAX_NOOPBAK_JSON_BYTES
            + MAX_NOOPBAK_SETTINGS_BYTES
        )
        if not allow_oversize and total_declared > total_cap:
            refuse("SIZE_CAP")
        _check_disk_floor(staging_dir, total_declared)

        # Read and validate manifest.json (not staged).
        _, _, manifest_raw = _stream_zip_entry(
            zf,
            by_name[NOOPBAK_MANIFEST_ENTRY],
            MAX_NOOPBAK_JSON_BYTES,
            collect_bytes=True,
            chunk_bytes=chunk_bytes,
        )
        assert manifest_raw is not None
        manifest_obj = _parse_strict_json(manifest_raw, refusal_code="MANIFEST_INVALID")
        if not isinstance(manifest_obj, dict):
            refuse("MANIFEST_INVALID")
        platform_raw = manifest_obj.get("platform")
        platform_tok = platform_raw if platform_raw in ("android", "apple") else "unknown"
        manifest_meta = {
            "app_version": _sanitize_version_token(manifest_obj.get("appVersion")),
            "app_build": _sanitize_version_token(manifest_obj.get("appBuild")),
            "platform": platform_tok,
            "schema_version": manifest_obj.get("schemaVersion") if _is_strict_int(manifest_obj.get("schemaVersion")) else None,
        }

        # Record presence & byte size of excluded profile/settings entries (D4); verify CRC without writing.
        excluded_entries: Dict[str, Dict[str, Any]] = {}
        for rec_name in sorted(NOOPBAK_RECORD_ONLY_ENTRIES):
            if rec_name in by_name:
                cap = MAX_NOOPBAK_SETTINGS_BYTES if rec_name == "settings.json" else MAX_NOOPBAK_JSON_BYTES
                nbytes, _, _ = _stream_zip_entry(
                    zf, by_name[rec_name], cap, dest_path=None, chunk_bytes=chunk_bytes
                )
                excluded_entries[rec_name] = {"present": True, "bytes": nbytes}
            else:
                excluded_entries[rec_name] = {"present": False, "bytes": 0}

        # Ignore and count unknown safe non-sidecar entries (D10).
        ignored_unknown = sum(1 for k in by_name.keys() if k not in NOOPBAK_KNOWN_ENTRIES)

        # Extract staged SQLite databases to fixed destination map.
        staged_files: Dict[str, Dict[str, Any]] = {}
        core_info: Dict[str, Any] = {}
        bio_user_version: Optional[int] = None
        ledger_user_version: Optional[int] = None

        for entry_name, rel_dest in NOOPBAK_STAGED_MAP.items():
            if entry_name not in by_name:
                continue
            cap = (
                None
                if (entry_name == NOOPBAK_CORE_ENTRY and allow_oversize)
                else (core_cap if entry_name == NOOPBAK_CORE_ENTRY else MAX_NOOPBAK_SIDECAR_DB_BYTES)
            )
            dest = staging_dir / rel_dest
            src_bytes, src_sha, _ = _stream_zip_entry(
                zf, by_name[entry_name], cap, dest_path=dest, chunk_bytes=chunk_bytes
            )
            if src_bytes < MIN_SQLITE_BYTES:
                refuse("ARCHIVE_CORRUPT")
            normalised, staged_bytes, staged_sha = _normalize_wal_staging_copy(dest, quick=quick)
            if entry_name == NOOPBAK_CORE_ENTRY:
                core_info = _inspect_core_schema(dest)
            elif entry_name == "goose_biohack.sqlite":
                bio_user_version = _inspect_user_version(dest)
            elif entry_name == "noop_link_ledger.db":
                ledger_user_version = _inspect_user_version(dest)
            staged_files[rel_dest] = {
                "bytes": staged_bytes,
                "source_entry_sha256": src_sha,
                "staged_sha256": staged_sha,
                "normalised": normalised,
            }

        return {
            "staged_files": staged_files,
            "manifest_meta": manifest_meta,
            "excluded_entries": excluded_entries,
            "ignored_unknown_entries": ignored_unknown,
            "core_info": core_info,
            "bio_user_version": bio_user_version,
            "ledger_user_version": ledger_user_version,
        }
    finally:
        zf.close()
        fobj.close()


def _extract_acquisition_into_staging(
    archive_path: Path,
    staging_dir: Path,
    tz_obj: Optional[ZoneInfo],
    *,
    chunk_bytes: Optional[int] = None,
) -> Tuple[Dict[str, Any], Dict[str, Dict[str, Any]]]:
    fobj, zf = _open_zip_readonly(archive_path)
    try:
        by_name = _preflight_zip_entries(zf)
        for name in by_name.keys():
            if name not in ACQ_ALLOWED_ENTRIES:
                refuse("UNEXPECTED_ENTRY")
        if "manifest.json" not in by_name:
            refuse("MANIFEST_INVALID")
        for req in ACQ_REQUIRED_ENTRIES:
            if req not in by_name:
                refuse("MANIFEST_MISMATCH")

        total_declared = 0
        for name, info in by_name.items():
            cap = MAX_ACQ_CSV_BYTES if name == "hr_rr_24h.csv" else MAX_ACQ_JSON_BYTES
            if info.file_size > cap:
                refuse("SIZE_CAP")
            total_declared += info.file_size
        _check_disk_floor(staging_dir, total_declared)

        extracted: Dict[str, Tuple[int, str, bytes]] = {}
        for name in sorted(by_name.keys()):
            cap = MAX_ACQ_CSV_BYTES if name == "hr_rr_24h.csv" else MAX_ACQ_JSON_BYTES
            nbytes, sha, raw = _stream_zip_entry(
                zf, by_name[name], cap, collect_bytes=True, chunk_bytes=chunk_bytes
            )
            assert raw is not None
            extracted[name] = (nbytes, sha, raw)

        parsed = _validate_and_parse_acquisition(extracted, tz_obj=tz_obj)
        sha12 = parsed["export_id"][:12]
        acq_subdir = staging_dir / "acquisition" / sha12
        acq_subdir.mkdir(parents=True, exist_ok=True)
        staged_files: Dict[str, Dict[str, Any]] = {}
        for name, (nbytes, sha, raw) in extracted.items():
            rel = f"acquisition/{sha12}/{name}"
            dest = staging_dir / rel
            if not dest.exists():
                _write_bytes_exclusive(dest, raw, mode=0o600)
            staged_files[rel] = {
                "bytes": nbytes,
                "source_entry_sha256": sha,
                "staged_sha256": sha,
                "normalised": False,
            }
        return parsed, staged_files
    finally:
        zf.close()
        fobj.close()


def _load_existing_snapshot_into_staging(
    existing_dir: Path,
    staging_dir: Path,
    tz_obj: Optional[ZoneInfo],
    *,
    chunk_bytes: Optional[int] = None,
) -> Tuple[Dict[str, Dict[str, Any]], List[Dict[str, Any]], Dict[str, Any]]:
    """Copy existing sealed snapshot's source files into a new staging dir for acq-only attach."""
    manifest_path = existing_dir / "BRIDGE_MANIFEST.json"
    if not manifest_path.is_file():
        refuse("WORKSPACE_TAMPERED")
    old_manifest = _parse_strict_json(manifest_path.read_bytes(), refusal_code="WORKSPACE_TAMPERED")
    old_files = old_manifest.get("files") or {}
    staged_files: Dict[str, Dict[str, Any]] = {}
    acq_dirs: Set[str] = set()

    for rel, meta in old_files.items():
        if rel in ("analytics.sqlite", "open.sql", "analytics.duckdb"):
            continue
        src = existing_dir / rel
        if not src.is_file():
            refuse("WORKSPACE_TAMPERED")
        dst = staging_dir / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        nbytes, sha = _copy_file_exclusive_with_hash(src, dst, chunk_bytes=chunk_bytes)
        if nbytes != meta.get("bytes") or sha != meta.get("staged_sha256"):
            refuse("WORKSPACE_TAMPERED")
        staged_files[rel] = dict(meta)
        if rel.startswith("acquisition/"):
            parts = rel.split("/")
            if len(parts) == 3:
                acq_dirs.add(parts[1])

    # Re-parse existing acquisition exports so unified analytics.sqlite holds all exports.
    existing_acqs: List[Dict[str, Any]] = []
    for sha12 in sorted(acq_dirs):
        sub = staging_dir / "acquisition" / sha12
        extracted: Dict[str, Tuple[int, str, bytes]] = {}
        for child in sorted(sub.iterdir()):
            raw = child.read_bytes()
            extracted[child.name] = (len(raw), hashlib.sha256(raw).hexdigest(), raw)
        existing_acqs.append(_validate_and_parse_acquisition(extracted, tz_obj=tz_obj))

    return staged_files, existing_acqs, old_manifest


def verify_archive(
    archive_raw: str,
    *,
    deep: bool = False,
    allow_oversize: bool = False,
    quick: bool = False,
    max_core_bytes: Optional[int] = None,
    chunk_bytes: Optional[int] = None,
) -> Dict[str, Any]:
    """Zero-write verification of an archive (unless --deep uses private temp dir)."""
    core_cap = MAX_NOOPBAK_CORE_BYTES if max_core_bytes is None else max_core_bytes
    archive_path = validate_input_archive_path(archive_raw)
    sz0, sha0, fp0 = _hash_file_readonly(archive_path, chunk_bytes=chunk_bytes)

    fobj, zf = _open_zip_readonly(archive_path)
    try:
        by_name = _preflight_zip_entries(zf)
        kind = _detect_archive_kind(by_name, zf, chunk_bytes=chunk_bytes)
        if kind == "acquisition":
            for name in by_name.keys():
                if name not in ACQ_ALLOWED_ENTRIES:
                    refuse("UNEXPECTED_ENTRY")
            for req in ACQ_REQUIRED_ENTRIES:
                if req not in by_name:
                    refuse("MANIFEST_MISMATCH")
            extracted: Dict[str, Tuple[int, str, bytes]] = {}
            for name in sorted(by_name.keys()):
                cap = MAX_ACQ_CSV_BYTES if name == "hr_rr_24h.csv" else MAX_ACQ_JSON_BYTES
                nbytes, sha, raw = _stream_zip_entry(
                    zf, by_name[name], cap, collect_bytes=True, chunk_bytes=chunk_bytes
                )
                assert raw is not None
                extracted[name] = (nbytes, sha, raw)
            parsed = _validate_and_parse_acquisition(extracted, tz_obj=None)
            _recheck_input_fingerprints([(archive_path, "acquisition", sz0, sha0, fp0)])
            return {
                "status": "ok",
                "kind": "acquisition",
                "archive_sha256": sha0,
                "export_id": parsed["export_id"],
                "rows": parsed["counts"],
                "sqlite_integrity": "not_checked",
            }

        # .noopbak archive verify
        if NOOPBAK_MANIFEST_ENTRY not in by_name:
            refuse("MANIFEST_INVALID")
        _, _, manifest_raw = _stream_zip_entry(
            zf,
            by_name[NOOPBAK_MANIFEST_ENTRY],
            MAX_NOOPBAK_JSON_BYTES,
            collect_bytes=True,
            chunk_bytes=chunk_bytes,
        )
        assert manifest_raw is not None
        manifest_obj = _parse_strict_json(manifest_raw, refusal_code="MANIFEST_INVALID")
        if not isinstance(manifest_obj, dict):
            refuse("MANIFEST_INVALID")

        ignored_unknown = sum(1 for k in by_name.keys() if k not in NOOPBAK_KNOWN_ENTRIES)
        sqlite_check_status = "not_checked"

        if deep:
            with tempfile.TemporaryDirectory(prefix="goose-verify-") as td:
                td_path = Path(td)
                # Assert temp dir is outside REPO_ROOT.
                if _is_within(td_path, REPO_ROOT):
                    refuse("INSIDE_REPO")
                for entry_name, rel_dest in NOOPBAK_STAGED_MAP.items():
                    if entry_name not in by_name:
                        continue
                    cap = (
                        None
                        if (entry_name == NOOPBAK_CORE_ENTRY and allow_oversize)
                        else (core_cap if entry_name == NOOPBAK_CORE_ENTRY else MAX_NOOPBAK_SIDECAR_DB_BYTES)
                    )
                    dest = td_path / rel_dest
                    nbytes, _, _ = _stream_zip_entry(
                        zf, by_name[entry_name], cap, dest_path=dest, chunk_bytes=chunk_bytes
                    )
                    if nbytes < MIN_SQLITE_BYTES:
                        refuse("ARCHIVE_CORRUPT")
                    _check_sqlite_header_and_wal(dest)
                    _run_sqlite_integrity(dest, quick=quick)
                    if entry_name == NOOPBAK_CORE_ENTRY:
                        _inspect_core_schema(dest)
                sqlite_check_status = "quick_check" if quick else "integrity_check"
        else:
            # Zero-write verification: stream-hash and verify CRC-32 + SQLite magic header.
            for entry_name in NOOPBAK_STAGED_MAP.keys():
                if entry_name not in by_name:
                    continue
                cap = (
                    None
                    if (entry_name == NOOPBAK_CORE_ENTRY and allow_oversize)
                    else (core_cap if entry_name == NOOPBAK_CORE_ENTRY else MAX_NOOPBAK_SIDECAR_DB_BYTES)
                )
                info = by_name[entry_name]
                if info.file_size < MIN_SQLITE_BYTES:
                    refuse("ARCHIVE_CORRUPT")
                written, _, head = _stream_zip_entry(
                    zf,
                    info,
                    cap,
                    dest_path=None,
                    collect_bytes=False,
                    head_bytes=MIN_SQLITE_BYTES,
                    chunk_bytes=chunk_bytes,
                )
                if written < MIN_SQLITE_BYTES or not head or not head.startswith(SQLITE_MAGIC):
                    refuse("ARCHIVE_CORRUPT")

        # Also stream-verify CRC and byte caps on excluded profile/settings entries without writing.
        for rec_name in sorted(NOOPBAK_RECORD_ONLY_ENTRIES):
            if rec_name in by_name:
                cap = MAX_NOOPBAK_SETTINGS_BYTES if rec_name == "settings.json" else MAX_NOOPBAK_JSON_BYTES
                _stream_zip_entry(
                    zf, by_name[rec_name], cap, dest_path=None, chunk_bytes=chunk_bytes
                )

        _recheck_input_fingerprints([(archive_path, "noopbak", sz0, sha0, fp0)])
        return {
            "status": "ok",
            "kind": "noopbak",
            "archive_sha256": sha0,
            "noopbak_source_digest": "none_in_format",
            "sqlite_integrity": sqlite_check_status,
            "ignored_unknown_entries": ignored_unknown,
        }
    finally:
        zf.close()
        fobj.close()
