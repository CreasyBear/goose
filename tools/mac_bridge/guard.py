"""Trust boundaries, refusal codes, pure-OS file helpers, and OUTPUT_GATE (W6.4, #1).

Pure Python 3 standard library only (zero network, zero subprocess, zero shutil).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import secrets
import stat
from pathlib import Path
from typing import Any, Dict, Iterable, List, Mapping, NoReturn, Optional, Sequence, Tuple
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

BRIDGE_VERSION = "1.0.0"
VIEW_SCHEMA_VERSION = "goose-bridge-views-v1"
REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_OUT_DIR = Path.home() / ".local" / "share" / "goose-mac-bridge"

DISK_FLOOR_BYTES = 200 * 1024 * 1024            # 200 MB
STREAM_CHUNK_BYTES = 65_536
MAX_JSON_DEPTH = 64

SIDECAR_SUFFIXES = ("-wal", "-shm", "-journal")
CLOUD_SYNC_DIR_NAMES = frozenset({"dropbox", "onedrive", "google drive"})

# Core PII & credential leak classes (Kotlin LinkLedgerRedactor + W6.4 acquisition privacy gate).
PII_PATTERNS: Dict[str, re.Pattern[str]] = {
    "colon_mac": re.compile(r"[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}"),
    "hyphen_mac": re.compile(r"[0-9A-Fa-f]{2}(?:-[0-9A-Fa-f]{2}){5}"),
    "whoop_serial": re.compile(r"WHOOP (\d[0-9A-Za-z]{5,})"),
    "bare_whoop_serial": re.compile(r"\b[45][A-Z][0-9A-Z]{6,12}\b"),
    "email": re.compile(
        r"(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+(?![A-Za-z0-9-])"
    ),
    "bearer_token": re.compile(r"\bBearer\s+[A-Za-z0-9._~+/=-]{8,}", re.IGNORECASE),
    "jwt": re.compile(r"\beyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\b"),
    "oauth_vendor_token": re.compile(
        r"\b(?:(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}|ya29\.[A-Za-z0-9._-]{10,}|sk-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16})\b"
    ),
    "pem_private_key": re.compile(
        r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----(?:[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----)?",
        re.IGNORECASE,
    ),
}

CREDENTIAL_CONTEXT_RE = re.compile(
    r"""(?i)(?:["']|\b)(?:access[_-]?token|refresh[_-]?token|id[_-]?token|oauth[_-]?token|bearer[_-]?token|auth[_-]?token|session[_-]?token|authorization|api[_-]?key|client[_-]?secret|app[_-]?secret|password|passwd|private[_-]?key|secret[_-]?key|secret)(?:["']|\b)\s*[:=]\s*["']?(?!\s*(?:null|none|false|true|\[?redacted\]?|<redacted>)\b)([A-Za-z0-9._~+/=-]{4,})"""
)

SENSITIVE_CREDENTIAL_KEYS = frozenset({
    "accesstoken",
    "refreshtoken",
    "idtoken",
    "oauthtoken",
    "bearertoken",
    "authtoken",
    "sessiontoken",
    "authorization",
    "apikey",
    "clientsecret",
    "appsecret",
    "password",
    "passwd",
    "privatekey",
    "secretkey",
    "secret",
    "credential",
    "credentials",
})

REDACTED_PLACEHOLDERS = frozenset({
    "redacted",
    "[redacted]",
    "<redacted>",
    "none",
    "null",
    "n/a",
})

DATE_RE = re.compile(r"\b\d{4}-\d{2}-\d{2}\b")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
SNAPSHOT_ID_RE = re.compile(r"^[0-9a-f]{16}$")
VERSION_TOKEN_RE = re.compile(r"^[0-9A-Za-z.+_-]{1,32}$")
MIGRATION_TOKEN_RE = re.compile(r"^v[0-9]+[0-9A-Za-z._-]{0,30}$")
DEVICE_ALIAS_RE = re.compile(r"^device-[1-9][0-9]*$")
ABS_PATH_RE = re.compile(r"(?<![A-Za-z0-9_<])/(?:Users|home|private|var|tmp|Volumes|Library|opt|etc|mnt|root)/")

TRIAL_STATE_ENUM = frozenset({
    "HYPOTHESIS",
    "BASELINE_GATE",
    "ACTIVE_STACK",
    "WASHOUT",
    "VERDICT_AUDIT",
    "CONFIRMED",
    "INCONCLUSIVE",
    "NEGATIVE",
    "CONFOUNDED",
    "ABANDONED",
})

# Closed refusal code enum (tested by M12).
REFUSAL_CODES = frozenset({
    "ARGS",
    "INTERNAL_ERROR",
    "INTERRUPTED",
    "OUTPUT_GATE",
    "INSIDE_REPO",
    "OUT_INSIDE_GIT",
    "OUT_CLOUD_SYNCED",
    "OUT_UNSAFE",
    "INPUT_UNREADABLE",
    "INPUT_CHANGED",
    "NOT_AN_ARCHIVE",
    "ARCHIVE_CORRUPT",
    "UNSAFE_ENTRY",
    "DUPLICATE_ENTRY",
    "UNEXPECTED_ENTRY",
    "SIDECAR_PRESENT",
    "UNSUPPORTED_ENTRY",
    "SIZE_CAP",
    "DISK_FLOOR",
    "DIGEST_MISMATCH",
    "MANIFEST_MISMATCH",
    "MANIFEST_INVALID",
    "PII_PATTERN",
    "INTEGRITY_FAILED",
    "FOREIGN_STORE",
    "DB_OPEN",
    "INVALID_TZ",
    "SNAPSHOT_NOT_FOUND",
    "NO_CORE_DB",
    "BINARY_NOT_FOUND",
    "AMBIGUOUS_DEVICE",
    "REVEAL_REQUIRES_TTY",
    "WORKSPACE_TAMPERED",
})

ALLOWED_ENUM_TOKENS = frozenset({
    "ok",
    "unavailable",
    "mirrored",
    "skipped",
    "none_in_format",
    "integrity_check",
    "quick_check",
    "not_checked",
    "derived_on_read_not_stored",
    "claude-json",
    "codex-toml",
    "noopbak",
    "acquisition",
    "combined",
    "invalid",
    "android",
    "apple",
    "unknown",
    "all",
    "core",
    "provenance",
    "sleep",
    "charge",
    "trials",
    "mcp",
    "prompt",
    "UTC",
    "<NOOP_LOCAL_ACCESS_BIN>",
    "<GOOSE_BRIDGE_SNAPSHOT>/core/noop-core.sqlite",
    "<GOOSE_BRIDGE_SNAPSHOT>/biohack/goose_biohack.sqlite",
    "<DEVICE_ID>",
    "mcp/noop.mcp.json",
    "mcp/noop.codex.toml",
} | TRIAL_STATE_ENUM)


class RefusalError(RuntimeError):
    """Structured refusal carrying ONLY a closed public code."""

    def __init__(self, code: str, exit_code: Optional[int] = None) -> None:
        if code not in REFUSAL_CODES:
            raise ValueError(f"Unknown refusal code: {code}")
        super().__init__(code)
        self.code = code
        if exit_code is None:
            self.exit_code = 3 if code == "WORKSPACE_TAMPERED" else 2
        else:
            self.exit_code = exit_code


def refuse(code: str, exit_code: Optional[int] = None) -> NoReturn:
    raise RefusalError(code, exit_code=exit_code)


class _PrivateArgumentParser(argparse.ArgumentParser):
    """ArgumentParser that never echoes private paths or raw flags on error."""

    def error(self, message: str) -> None:  # noqa: ARG002
        raise RefusalError("ARGS")


# ---------------------------------------------------------------------------
# Pure-OS filesystem helpers (zero shutil usage)
# ---------------------------------------------------------------------------


def _remove_tree(path: Path) -> None:
    """Recursively delete a private staging/temp directory without shutil."""
    if not os.path.lexists(path):
        return
    try:
        st = os.lstat(path)
    except OSError:
        return
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        try:
            os.unlink(path)
        except OSError:
            pass
        return
    try:
        os.chmod(path, 0o700)
    except OSError:
        pass
    try:
        with os.scandir(path) as it:
            entries = list(it)
    except OSError:
        entries = []
    for entry in entries:
        child = Path(entry.path)
        try:
            if entry.is_dir(follow_symlinks=False):
                _remove_tree(child)
            else:
                try:
                    os.chmod(child, 0o600)
                except OSError:
                    pass
                os.unlink(child)
        except OSError:
            pass
    try:
        os.rmdir(path)
    except OSError:
        pass


def _open_exclusive_write(path: Path, mode: int = 0o600) -> int:
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0)
    try:
        return os.open(str(path), flags, mode)
    except OSError as exc:
        raise RefusalError("OUT_UNSAFE") from exc


def _write_bytes_exclusive(path: Path, data: bytes, mode: int = 0o600) -> None:
    fd = _open_exclusive_write(path, mode=mode)
    try:
        view = memoryview(data)
        total = 0
        while total < len(view):
            written = os.write(fd, view[total:])
            if written <= 0:
                refuse("OUT_UNSAFE")
            total += written
        os.fsync(fd)
    finally:
        os.close(fd)


def _fsync_dir(path: Path) -> None:
    try:
        fd = os.open(str(path), os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)
    except OSError:
        pass


def _write_bytes_atomic(path: Path, data: bytes, mode: int = 0o600) -> None:
    parent = path.parent
    tmp = parent / f".tmp-{secrets.token_hex(8)}"
    replaced = False
    try:
        _write_bytes_exclusive(tmp, data, mode=mode)
        os.chmod(tmp, mode)
        os.replace(str(tmp), str(path))
        replaced = True
        os.chmod(str(path), mode)
        _fsync_dir(parent)
    finally:
        if not replaced and os.path.lexists(tmp):
            try:
                os.unlink(tmp)
            except OSError:
                pass


def _copy_file_exclusive_with_hash(
    src: Path,
    dst: Path,
    *,
    chunk_bytes: Optional[int] = None,
) -> Tuple[int, str]:
    read_size = STREAM_CHUNK_BYTES if chunk_bytes is None else chunk_bytes
    in_flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        in_fd = os.open(str(src), in_flags)
    except OSError as exc:
        raise RefusalError("INPUT_UNREADABLE") from exc
    out_fd = _open_exclusive_write(dst, mode=0o600)
    h = hashlib.sha256()
    total = 0
    try:
        while True:
            chunk = os.read(in_fd, read_size)
            if not chunk:
                break
            h.update(chunk)
            total += len(chunk)
            view = memoryview(chunk)
            off = 0
            while off < len(view):
                w = os.write(out_fd, view[off:])
                if w <= 0:
                    refuse("OUT_UNSAFE")
                off += w
        os.fsync(out_fd)
    finally:
        os.close(in_fd)
        os.close(out_fd)
    return total, h.hexdigest()


def _hash_file_readonly(
    path: Path,
    *,
    chunk_bytes: Optional[int] = None,
) -> Tuple[int, str, Tuple[int, int, int, int]]:
    """Open strictly O_RDONLY|O_NOFOLLOW, return (bytes, sha256, stat_fingerprint)."""
    read_size = STREAM_CHUNK_BYTES if chunk_bytes is None else chunk_bytes
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(str(path), flags)
    except OSError as exc:
        raise RefusalError("INPUT_UNREADABLE") from exc
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            refuse("INPUT_UNREADABLE")
        fp = (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns)
        h = hashlib.sha256()
        total = 0
        while True:
            chunk = os.read(fd, read_size)
            if not chunk:
                break
            h.update(chunk)
            total += len(chunk)
        return total, h.hexdigest(), fp
    except RefusalError:
        raise
    except OSError as exc:
        raise RefusalError("INPUT_UNREADABLE") from exc
    finally:
        os.close(fd)


def _recheck_input_fingerprints(
    fingerprints: Sequence[Tuple[Path, str, int, str, Tuple[int, int, int, int]]],
) -> None:
    for path, _kind, sz0, sha0, fp0 in fingerprints:
        sz1, sha1, fp1 = _hash_file_readonly(path)
        if sz1 != sz0 or sha1 != sha0 or fp1 != fp0:
            refuse("INPUT_CHANGED")


def _trunc_sha256(val: Any) -> Optional[str]:
    if val is None:
        return None
    return hashlib.sha256(str(val).encode("utf-8")).hexdigest()[:16]


def _sanitize_version_token(raw: Any, *, migration: bool = False) -> str:
    if not isinstance(raw, str):
        return "invalid"
    pat = MIGRATION_TOKEN_RE if migration else VERSION_TOKEN_RE
    if pat.fullmatch(raw) and not _contains_pii_pattern(raw):
        return raw
    return "invalid"


# ---------------------------------------------------------------------------
# Path gates (T3, T12, T13, D5)
# ---------------------------------------------------------------------------


def _is_within(path: Path, root: Path) -> bool:
    try:
        path.resolve(strict=False).relative_to(root.resolve(strict=False))
        return True
    except ValueError:
        return False


def _nearest_existing_ancestor(path: Path) -> Path:
    cur = path
    while not os.path.lexists(cur):
        parent = cur.parent
        if parent == cur:
            break
        cur = parent
    return cur


def _has_git_marker(directory: Path) -> bool:
    git_entry = directory / ".git"
    if os.path.lexists(git_entry):
        return True
    if (
        (directory / "HEAD").is_file()
        and (directory / "objects").is_dir()
        and (directory / "refs").is_dir()
    ):
        return True
    return False


def _check_not_cloud_synced(resolved: Path, allow_synced: bool) -> None:
    if allow_synced:
        return
    home = Path.home().resolve(strict=False)
    for prefix in (
        home / "Library" / "Mobile Documents",
        home / "Library" / "CloudStorage",
    ):
        if _is_within(resolved, prefix):
            refuse("OUT_CLOUD_SYNCED")
    for part in resolved.parts:
        if part.lower() in CLOUD_SYNC_DIR_NAMES:
            refuse("OUT_CLOUD_SYNCED")


def validate_input_archive_path(raw_path: str, repo_root: Path = REPO_ROOT) -> Path:
    """Validate input archive: outside REPO_ROOT, non-symlink regular file."""
    if not raw_path or not isinstance(raw_path, str):
        refuse("ARGS")
    p = Path(raw_path).expanduser()
    # Check unresolved path against repo root before following symlinks.
    abs_unres = Path(os.path.abspath(str(p)))
    repo_res = repo_root.resolve(strict=False)
    try:
        abs_unres.relative_to(repo_res)
        refuse("INSIDE_REPO")
    except ValueError:
        pass
    for parent in abs_unres.parents:
        try:
            if _is_within(parent.resolve(strict=False), repo_res):
                refuse("INSIDE_REPO")
        except OSError:
            pass
    # Final component must be a regular file by lstat (refuses symlinks).
    try:
        st = os.lstat(str(p))
    except OSError as exc:
        raise RefusalError("INPUT_UNREADABLE") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        refuse("INPUT_UNREADABLE")
    try:
        resolved = p.resolve(strict=True)
    except OSError as exc:
        raise RefusalError("INPUT_UNREADABLE") from exc
    if _is_within(resolved, repo_res):
        refuse("INSIDE_REPO")
    return resolved


def validate_out_dir(
    raw_out: Optional[str],
    *,
    allow_synced: bool = False,
    repo_root: Path = REPO_ROOT,
) -> Path:
    """Validate --out strictly before creating any directory or file."""
    p = Path(raw_out).expanduser() if raw_out else DEFAULT_OUT_DIR
    repo_res = repo_root.resolve(strict=False)

    # Check unresolved path and its parents against repo_root.
    abs_unres = Path(os.path.abspath(str(p)))
    try:
        abs_unres.relative_to(repo_res)
        refuse("INSIDE_REPO")
    except ValueError:
        pass
    for parent in abs_unres.parents:
        try:
            if _is_within(parent.resolve(strict=False), repo_res):
                refuse("INSIDE_REPO")
        except OSError:
            pass

    try:
        resolved = p.resolve(strict=False)
    except OSError as exc:
        raise RefusalError("OUT_UNSAFE") from exc

    if _is_within(resolved, repo_res):
        refuse("INSIDE_REPO")

    # Walk resolved path and every ancestor for .git dir/file or bare repo.
    anc = _nearest_existing_ancestor(resolved)
    for cur in (anc, *anc.parents):
        if _has_git_marker(cur):
            refuse("OUT_INSIDE_GIT")

    # Also check unresolved ancestors (handles non-existent leaf under symlinked dir).
    for cur in (abs_unres, *abs_unres.parents):
        if os.path.lexists(cur) and os.path.isdir(cur):
            if _has_git_marker(cur):
                refuse("OUT_INSIDE_GIT")

    # Refuse cloud-synced folders by default (D5, T13).
    _check_not_cloud_synced(resolved, allow_synced=allow_synced)

    # Refuse if --out itself is an existing symlink or non-directory.
    if os.path.lexists(str(p)):
        try:
            st = os.lstat(str(p))
        except OSError as exc:
            raise RefusalError("OUT_UNSAFE") from exc
        if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
            refuse("OUT_UNSAFE")

    return resolved


def _check_disk_floor(out_dir: Path, required_bytes: int) -> None:
    anc = _nearest_existing_ancestor(out_dir)
    try:
        stv = os.statvfs(str(anc))
    except OSError as exc:
        raise RefusalError("OUT_UNSAFE") from exc
    free_bytes = stv.f_bavail * stv.f_frsize
    if free_bytes < required_bytes + DISK_FLOOR_BYTES:
        refuse("DISK_FLOOR")


# ---------------------------------------------------------------------------
# Strict JSON & PII leak scanning (§1.4, §1.8)
# ---------------------------------------------------------------------------


def _contains_pii_pattern(text: str) -> bool:
    for pat in PII_PATTERNS.values():
        if pat.search(text):
            return True
    return False


def _contains_acq_privacy_pattern(text: str) -> bool:
    return _contains_pii_pattern(text) or bool(CREDENTIAL_CONTEXT_RE.search(text))


def _is_sensitive_credential_key(key: str) -> bool:
    norm = re.sub(r"[^a-z0-9]+", "", key.strip().lower())
    return norm in SENSITIVE_CREDENTIAL_KEYS


def _has_nonempty_secret_value(val: Any, depth: int = 0) -> bool:
    if depth > MAX_JSON_DEPTH:
        refuse("MANIFEST_INVALID")
    if val is None or isinstance(val, bool):
        return False
    if isinstance(val, (int, float)):
        return True
    if isinstance(val, str):
        s = val.strip()
        return bool(s) and s.lower() not in REDACTED_PLACEHOLDERS
    if isinstance(val, list):
        return any(_has_nonempty_secret_value(item, depth + 1) for item in val)
    if isinstance(val, dict):
        return any(_has_nonempty_secret_value(item, depth + 1) for item in val.values())
    return False


def _scan_json_values_for_pii(obj: Any, depth: int = 0) -> bool:
    if depth > MAX_JSON_DEPTH:
        refuse("MANIFEST_INVALID")
    if isinstance(obj, str):
        return _contains_acq_privacy_pattern(obj)
    if isinstance(obj, list):
        return any(_scan_json_values_for_pii(v, depth + 1) for v in obj)
    if isinstance(obj, dict):
        for k, v in obj.items():
            if isinstance(k, str):
                if _contains_acq_privacy_pattern(k):
                    return True
                if _is_sensitive_credential_key(k) and _has_nonempty_secret_value(v, depth + 1):
                    return True
            if _scan_json_values_for_pii(v, depth + 1):
                return True
    return False


def _check_json_depth(obj: Any, depth: int = 0) -> None:
    if depth > MAX_JSON_DEPTH:
        refuse("MANIFEST_INVALID")
    if isinstance(obj, list):
        for v in obj:
            _check_json_depth(v, depth + 1)
    elif isinstance(obj, dict):
        for v in obj.values():
            _check_json_depth(v, depth + 1)


def _parse_strict_json(raw_bytes: bytes, *, refusal_code: str = "MANIFEST_INVALID") -> Any:
    try:
        text = raw_bytes.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise RefusalError(refusal_code) from exc

    def _reject_const(_val: str) -> Any:
        raise RefusalError(refusal_code)

    def _no_dups(pairs: List[Tuple[str, Any]]) -> Dict[str, Any]:
        out: Dict[str, Any] = {}
        for k, v in pairs:
            if k in out:
                raise RefusalError(refusal_code)
            out[k] = v
        return out

    try:
        parsed = json.loads(
            text,
            object_pairs_hook=_no_dups,
            parse_constant=_reject_const,
        )
    except RefusalError:
        raise
    except (ValueError, RecursionError) as exc:
        raise RefusalError(refusal_code) from exc
    _check_json_depth(parsed, 0)
    return parsed


def _is_strict_int(val: Any) -> bool:
    return type(val) is int


# ---------------------------------------------------------------------------
# Typed redacted emitter & OUTPUT_GATE (§1.8)
# ---------------------------------------------------------------------------


def _validate_leaf(val: Any, *, allow_dates: bool, in_span: bool) -> Any:
    if val is None or isinstance(val, bool):
        return val
    if isinstance(val, int):
        return val
    if isinstance(val, float):
        if not math.isfinite(val):
            refuse("OUTPUT_GATE")
        return val
    if isinstance(val, str):
        if val in ALLOWED_ENUM_TOKENS:
            return val
        if SNAPSHOT_ID_RE.fullmatch(val) or SHA256_RE.fullmatch(val):
            return val
        if DEVICE_ALIAS_RE.fullmatch(val):
            return val
        if MIGRATION_TOKEN_RE.fullmatch(val):
            return val
        if in_span and allow_dates and re.fullmatch(r"\d{4}-\d{2}-\d{2}", val):
            return val
        # Placeholder TOML snippet for mcp-config default stdout.
        if "[mcp_servers.noop]" in val and "<GOOSE_BRIDGE_SNAPSHOT>" in val:
            return val
        # Relative safe workspace path (never absolute).
        if not val.startswith("/") and re.fullmatch(r"mcp/noop\.(?:mcp\.json|codex\.toml)", val):
            return val
        # Allow validated IANA timezone token when explicitly requested.
        if re.fullmatch(r"[A-Za-z][A-Za-z0-9_+.-]*(?:/[A-Za-z0-9_+.-]+){0,2}", val):
            try:
                ZoneInfo(val)
                return val
            except ZoneInfoNotFoundError:
                pass
        refuse("OUTPUT_GATE")
    if isinstance(val, list):
        return [_validate_leaf(x, allow_dates=allow_dates, in_span=False) for x in val]
    if isinstance(val, dict):
        out: Dict[str, Any] = {}
        for k, v in val.items():
            if not isinstance(k, str):
                refuse("OUTPUT_GATE")
            child_span = (k == "span") or (in_span and k in ("first", "last"))
            out[k] = _validate_leaf(v, allow_dates=allow_dates, in_span=child_span)
        return out
    refuse("OUTPUT_GATE")


def _output_gate_scan(
    rendered: str,
    *,
    allow_dates: bool = False,
    forbidden_tokens: Iterable[str] = (),
) -> str:
    """Final output gate scanning rendered JSON before stdout write (§1.8, T14)."""
    if "Traceback" in rendered:
        refuse("OUTPUT_GATE")
    if _contains_pii_pattern(rendered):
        refuse("OUTPUT_GATE")
    if not allow_dates and DATE_RE.search(rendered):
        refuse("OUTPUT_GATE")
    if ABS_PATH_RE.search(rendered):
        refuse("OUTPUT_GATE")

    home_strs = {str(Path.home()), str(Path.home().resolve(strict=False))}
    env_home = os.environ.get("HOME", "")
    if len(env_home) >= 3:
        home_strs.add(env_home)
    home_strs.add(str(REPO_ROOT))
    for tok in home_strs:
        if tok and len(tok) >= 3 and tok in rendered:
            refuse("OUTPUT_GATE")

    for tok in forbidden_tokens:
        if tok and len(tok) >= 3 and tok in rendered:
            refuse("OUTPUT_GATE")

    return rendered


def render_redacted_json(
    payload: Mapping[str, Any],
    *,
    allow_dates: bool = False,
    forbidden_tokens: Iterable[str] = (),
) -> str:
    """Validate payload through typed emitter + final OUTPUT_GATE."""
    validated = _validate_leaf(dict(payload), allow_dates=allow_dates, in_span=False)
    rendered = json.dumps(validated, sort_keys=True, separators=(",", ":"))
    return _output_gate_scan(rendered, allow_dates=allow_dates, forbidden_tokens=forbidden_tokens)


# ---------------------------------------------------------------------------
# Workspace sealing, CURRENT pointer, snapshot resolution
# ---------------------------------------------------------------------------


def _seal_snapshot_dir(staging_dir: Path, *, seal_root: bool = False) -> None:
    """Seal snapshot interior: files 0400, subdirs 0500, mcp/ dir 0700 (empty)."""
    mcp_dir = staging_dir / "mcp"
    mcp_dir.mkdir(exist_ok=True)
    os.chmod(str(mcp_dir), 0o700)

    # Bottom-up chmod so parent dirs remain writable while sealing children.
    dirs_to_seal: List[Path] = []
    for root, _dirs, files in os.walk(str(staging_dir), topdown=False, followlinks=False):
        rpath = Path(root)
        if rpath == mcp_dir:
            continue
        for fname in files:
            fpath = rpath / fname
            os.chmod(str(fpath), 0o400)
        if rpath != staging_dir or seal_root:
            dirs_to_seal.append(rpath)
    for dpath in dirs_to_seal:
        os.chmod(str(dpath), 0o500)


def _read_current_snapshot_id(out_dir: Path) -> Optional[str]:
    cur_file = out_dir / "CURRENT"
    if not os.path.lexists(str(cur_file)):
        return None
    st = os.lstat(str(cur_file))
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        refuse("WORKSPACE_TAMPERED")
    raw = cur_file.read_text(encoding="utf-8").strip()
    if not SNAPSHOT_ID_RE.fullmatch(raw):
        refuse("WORKSPACE_TAMPERED")
    return raw


def _resolve_snapshot_dir(out_dir: Path, snapshot_id: Optional[str]) -> Tuple[str, Path]:
    if snapshot_id is not None:
        if not SNAPSHOT_ID_RE.fullmatch(snapshot_id):
            refuse("ARGS")
        sid = snapshot_id
    else:
        sid = _read_current_snapshot_id(out_dir)
        if sid is None:
            refuse("SNAPSHOT_NOT_FOUND")
    sdir = out_dir / "snapshots" / sid
    if not os.path.lexists(str(sdir)):
        refuse("SNAPSHOT_NOT_FOUND")
    st = os.lstat(str(sdir))
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        refuse("WORKSPACE_TAMPERED")
    return sid, sdir


def _snapshot_has_mcp_config(snapshot_dir: Path) -> bool:
    mcp_dir = snapshot_dir / "mcp"
    if not mcp_dir.is_dir():
        return False
    return any(mcp_dir.iterdir())


def _compute_snapshot_id(staged_entries: Sequence[Tuple[str, str]]) -> str:
    h = hashlib.sha256()
    for name, src_sha in sorted(staged_entries):
        h.update(f"{name}:{src_sha}\n".encode("utf-8"))
    return h.hexdigest()[:16]
