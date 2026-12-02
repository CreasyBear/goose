"""Mode-0600 NoopLocalAccess MCP configuration emitter (claude-json / codex-toml) (W6.4, #1).

Preserves NOOP_DB_PATH, NOOP_DEVICE_ID, and NOOP_BIOHACK_DB_PATH semantics with
zero network, zero subprocess, and zero shutil usage.
"""

from __future__ import annotations

import json
import os
import sys
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

if __package__:
    from .analytics_db import _check_sqlite_header_and_wal, open_analytics
    from .guard import (
        DEVICE_ALIAS_RE,
        _resolve_snapshot_dir,
        _write_bytes_atomic,
        refuse,
        validate_out_dir,
    )
else:
    from analytics_db import _check_sqlite_header_and_wal, open_analytics
    from guard import (
        DEVICE_ALIAS_RE,
        _resolve_snapshot_dir,
        _write_bytes_atomic,
        refuse,
        validate_out_dir,
    )

NON_STRAP_SOURCES = frozenset({
    "noop-journal",
    "apple-health",
    "health-connect",
    "food-log",
    "lab-book",
})


def _find_binary_in_path(name: str) -> Optional[Path]:
    """Search PATH by hand (zero shutil.which)."""
    raw_path = os.environ.get("PATH", "")
    for entry in raw_path.split(os.pathsep):
        if not entry:
            continue
        cand = Path(entry) / name
        if cand.is_file() and os.access(str(cand), os.X_OK):
            return cand
    return None


def _toml_escape(value: str) -> str:
    return value.replace("\\", "\\\\").replace('"', '\\"')


def _build_mcp_snippet(
    *,
    fmt: str,
    binary_str: str,
    db_path_str: str,
    device_id: Optional[str],
    biohack_db_path_str: Optional[str] = None,
) -> Tuple[str, Any]:
    env: Dict[str, str] = {"NOOP_DB_PATH": db_path_str}
    if biohack_db_path_str is not None:
        env["NOOP_BIOHACK_DB_PATH"] = biohack_db_path_str
    if device_id is not None and device_id != "my-whoop":
        env["NOOP_DEVICE_ID"] = device_id

    if fmt == "claude-json":
        obj = {
            "mcpServers": {
                "noop": {
                    "command": binary_str,
                    "args": ["mcp"],
                    "env": env,
                }
            }
        }
        return json.dumps(obj, indent=2, sort_keys=True) + "\n", obj

    lines = [
        "[mcp_servers.noop]",
        f'command = "{_toml_escape(binary_str)}"',
        'args = ["mcp"]',
        "startup_timeout_sec = 10",
        "tool_timeout_sec = 60",
        'default_tools_approval_mode = "prompt"',
        "",
        "[mcp_servers.noop.env]",
        f'NOOP_DB_PATH = "{_toml_escape(db_path_str)}"',
    ]
    if "NOOP_BIOHACK_DB_PATH" in env:
        lines.append(f'NOOP_BIOHACK_DB_PATH = "{_toml_escape(env["NOOP_BIOHACK_DB_PATH"])}"')
    if "NOOP_DEVICE_ID" in env:
        lines.append(f'NOOP_DEVICE_ID = "{_toml_escape(env["NOOP_DEVICE_ID"])}"')
    toml_str = "\n".join(lines) + "\n"
    return toml_str, toml_str


def _resolve_device_namespace(
    *,
    device_alias: Optional[str],
    alias_to_id: Mapping[str, str],
    id_to_alias: Mapping[str, str],
    daily_ids: Sequence[str],
) -> Tuple[str, str]:
    """Select device namespace cleanly (D6) or refuse AMBIGUOUS_DEVICE / ARGS."""
    if device_alias is not None:
        if not DEVICE_ALIAS_RE.fullmatch(device_alias) or device_alias not in alias_to_id:
            refuse("ARGS")
        raw_sel = alias_to_id[device_alias]
        if raw_sel in NON_STRAP_SOURCES:
            refuse("ARGS")
        selected_base = raw_sel[:-5] if raw_sel.endswith("-noop") else raw_sel
        return selected_base, device_alias

    computed_bases = sorted({d[:-5] for d in daily_ids if d.endswith("-noop")})
    import_bases = sorted({
        d for d in daily_ids
        if not d.endswith("-noop") and d not in NON_STRAP_SOURCES
    })
    if len(computed_bases) > 1:
        refuse("AMBIGUOUS_DEVICE")
    if len(computed_bases) == 1:
        base = computed_bases[0]
        other_imports = [x for x in import_bases if x != base]
        if other_imports:
            refuse("AMBIGUOUS_DEVICE")
        alias = id_to_alias.get(base) or id_to_alias.get(f"{base}-noop") or "device-1"
        return base, alias
    if len(import_bases) > 1:
        refuse("AMBIGUOUS_DEVICE")
    if len(import_bases) == 1:
        base = import_bases[0]
        return base, id_to_alias.get(base, "device-1")
    return "my-whoop", id_to_alias.get("my-whoop", "device-1")


def cmd_mcp_config(
    *,
    out_dir_raw: Optional[str],
    snapshot_id: Optional[str],
    binary_raw: Optional[str],
    fmt: str = "claude-json",
    device_alias: Optional[str] = None,
    reveal: bool = False,
    allow_synced: bool = False,
) -> Tuple[Optional[Dict[str, Any]], Optional[str], List[str]]:
    """Generate NoopLocalAccess MCP config inside <snapshot>/mcp/ (0600).

    Returns (redacted_payload_or_None, reveal_text_or_None, forbidden_tokens).
    """
    if fmt not in ("claude-json", "codex-toml"):
        refuse("ARGS")
    if reveal and not sys.stdout.isatty():
        refuse("REVEAL_REQUIRES_TTY")

    out_dir = validate_out_dir(out_dir_raw, allow_synced=allow_synced)
    sid, sdir = _resolve_snapshot_dir(out_dir, snapshot_id)
    core_path = sdir / "core" / "noop-core.sqlite"
    if not core_path.is_file():
        refuse("NO_CORE_DB")

    biohack_dir = sdir / "biohack"
    biohack_path = biohack_dir / "goose_biohack.sqlite"
    has_biohack = False
    biohack_resolved: Optional[str] = None
    if os.path.lexists(str(biohack_path)):
        if os.path.islink(str(biohack_dir)) or os.path.islink(str(biohack_path)) or not biohack_path.is_file():
            refuse("WORKSPACE_TAMPERED")
        if _check_sqlite_header_and_wal(biohack_path):
            refuse("WORKSPACE_TAMPERED")
        has_biohack = True
        biohack_resolved = str(biohack_path.resolve())

    # Resolve binary (never builds Swift package; no shutil.which).
    if binary_raw is not None:
        bin_path = Path(binary_raw).expanduser()
        if not bin_path.is_file() or not os.access(str(bin_path), os.X_OK):
            refuse("BINARY_NOT_FOUND")
        binary_recorded = str(bin_path)
    else:
        found = _find_binary_in_path("noop-local-access")
        if found is None:
            refuse("BINARY_NOT_FOUND")
        binary_recorded = str(found)

    # Select device namespace cleanly (D6).
    aconn = open_analytics(sdir)
    raw_device_ids: List[str] = []
    try:
        alias_rows = aconn.execute(
            "SELECT deviceId, device_alias, source_tier FROM temp._bridge_device_map ORDER BY device_alias ASC"
        ).fetchall()
        raw_device_ids = [str(r[0]) for r in alias_rows if r[0]]
        alias_to_id = {str(r[1]): str(r[0]) for r in alias_rows}
        id_to_alias = {str(r[0]): str(r[1]) for r in alias_rows}
        daily_ids = [
            str(r[0])
            for r in aconn.execute(
                "SELECT DISTINCT deviceId FROM core.dailyMetric WHERE deviceId IS NOT NULL"
            ).fetchall()
        ]
    finally:
        aconn.close()

    selected_base, selected_alias = _resolve_device_namespace(
        device_alias=device_alias,
        alias_to_id=alias_to_id,
        id_to_alias=id_to_alias,
        daily_ids=daily_ids,
    )

    exact_text, _ = _build_mcp_snippet(
        fmt=fmt,
        binary_str=binary_recorded,
        db_path_str=str(core_path.resolve()),
        device_id=selected_base,
        biohack_db_path_str=biohack_resolved,
    )
    _, placeholder_obj = _build_mcp_snippet(
        fmt=fmt,
        binary_str="<NOOP_LOCAL_ACCESS_BIN>",
        db_path_str="<GOOSE_BRIDGE_SNAPSHOT>/core/noop-core.sqlite",
        device_id=None if selected_base == "my-whoop" else "<DEVICE_ID>",
        biohack_db_path_str="<GOOSE_BRIDGE_SNAPSHOT>/biohack/goose_biohack.sqlite" if has_biohack else None,
    )

    # Write exact config ONLY inside <snapshot>/mcp/ with mode 0600.
    rel_file = "mcp/noop.mcp.json" if fmt == "claude-json" else "mcp/noop.codex.toml"
    mcp_dir = sdir / "mcp"
    if not mcp_dir.is_dir() or os.path.islink(str(mcp_dir)):
        refuse("WORKSPACE_TAMPERED")
    target = sdir / rel_file
    _write_bytes_atomic(target, exact_text.encode("utf-8"), mode=0o600)

    if reveal:
        return None, exact_text, raw_device_ids

    payload = {
        "snapshot": sid,
        "format": fmt,
        "written_relative": rel_file,
        "device_alias": selected_alias,
        "uses_default_device": selected_base == "my-whoop",
        "has_biohack_db": has_biohack,
        "placeholder_config": placeholder_obj,
    }
    forbidden = raw_device_ids + [binary_recorded]
    if biohack_resolved is not None:
        forbidden.append(biohack_resolved)
    return payload, None, forbidden
