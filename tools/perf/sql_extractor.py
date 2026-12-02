#!/usr/bin/env python3
"""Token-aware production SQL extractor for Kotlin (CoreWhoopDao / WhoopDao) and Swift
(Reads / MetricsCache / MetricSeriesStore / CoreRead / JournalWorkoutAppleCache).

Rejects unrecognized shapes rather than falling back to optimistic copied strings.
Also implements CoreDb.bind named-parameter expansion faithfully (skipping quoted literals).
"""

from __future__ import annotations

import hashlib
import re
from pathlib import Path
from typing import Any, Dict, List, Sequence, Tuple

REPO_ROOT = Path(__file__).resolve().parents[2]


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _strip_kotlin_comments(src: str) -> str:
    """Strip // and /* */ comments while preserving string literals verbatim."""
    out: List[str] = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]
        # Triple-quoted string
        if src.startswith('"""', i):
            end = src.find('"""', i + 3)
            if end == -1:
                raise ValueError("Unterminated Kotlin triple-quoted string")
            out.append(src[i : end + 3])
            i = end + 3
            continue
        # Regular double-quoted string
        if c == '"':
            j = i + 1
            while j < n:
                if src[j] == "\\" and j + 1 < n:
                    j += 2
                    continue
                if src[j] == '"':
                    j += 1
                    break
                j += 1
            out.append(src[i:j])
            i = j
            continue
        # Line comment
        if src.startswith("//", i):
            nl = src.find("\n", i)
            if nl == -1:
                break
            out.append("\n")
            i = nl + 1
            continue
        # Block comment
        if src.startswith("/*", i):
            end = src.find("*/", i + 2)
            if end == -1:
                raise ValueError("Unterminated Kotlin block comment")
            out.append(" ")
            i = end + 2
            continue
        out.append(c)
        i += 1
    return "".join(out)


def _unescape_kotlin_string(raw: str) -> str:
    out: List[str] = []
    i = 0
    n = len(raw)
    while i < n:
        if raw[i] == "\\" and i + 1 < n:
            nxt = raw[i + 1]
            mapping = {"n": "\n", "r": "\r", "t": "\t", '"': '"', "\\": "\\", "$": "$"}
            out.append(mapping.get(nxt, nxt))
            i += 2
        else:
            out.append(raw[i])
            i += 1
    return "".join(out)


def _parse_kotlin_const_expr(
    cleaned: str,
    start: int,
    constants: Dict[str, str],
) -> Tuple[str, int]:
    """Parse a Kotlin string-concatenation expression (literals, triple-quoted, and identifier refs)."""
    n = len(cleaned)
    parts: List[str] = []
    i = start
    expect_operand = True

    while i < n:
        while i < n and cleaned[i].isspace():
            i += 1
        if i >= n:
            break

        if expect_operand:
            if cleaned.startswith('"""', i):
                end = cleaned.find('"""', i + 3)
                if end == -1:
                    raise ValueError("Unterminated triple-quoted literal")
                parts.append(cleaned[i + 3 : end])
                i = end + 3
                expect_operand = False
            elif cleaned[i] == '"':
                j = i + 1
                while j < n:
                    if cleaned[j] == "\\" and j + 1 < n:
                        j += 2
                        continue
                    if cleaned[j] == '"':
                        break
                    j += 1
                if j >= n or cleaned[j] != '"':
                    raise ValueError("Unterminated Kotlin string literal")
                parts.append(_unescape_kotlin_string(cleaned[i + 1 : j]))
                i = j + 1
                expect_operand = False
            elif cleaned[i].isalpha() or cleaned[i] == "_":
                j = i + 1
                while j < n and (cleaned[j].isalnum() or cleaned[j] == "_"):
                    j += 1
                ident = cleaned[i:j]
                if ident not in constants:
                    raise KeyError(f"Unresolved Kotlin SQL constant reference: {ident}")
                parts.append(constants[ident])
                i = j
                expect_operand = False
            else:
                raise ValueError(f"Unexpected token in Kotlin SQL expression at offset {i}: {cleaned[i:i+20]!r}")
        else:
            if cleaned[i] == "+":
                i += 1
                expect_operand = True
            else:
                break

    if expect_operand:
        raise ValueError(f"Dangling '+' or empty Kotlin SQL expression near offset {start}")
    return "".join(parts), i


def extract_kotlin_sql_constants(paths: Sequence[Path]) -> Dict[str, str]:
    """Extract all `val <NAME>: String = ...` and `const val <NAME> = ...` SQL constants
    from the given Kotlin source files in dependency order."""
    constants: Dict[str, str] = {}
    decl_re = re.compile(
        r"\b(?:private\s+|internal\s+|public\s+)?(?:const\s+)?val\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*String\s*)?="
    )

    for path in paths:
        cleaned = _strip_kotlin_comments(path.read_text(encoding="utf-8"))
        pos = 0
        while True:
            m = decl_re.search(cleaned, pos)
            if not m:
                break
            name = m.group(1)
            rhs_start = m.end()
            # Only parse string/SQL declarations (starts with quote or known constant)
            probe = rhs_start
            while probe < len(cleaned) and cleaned[probe].isspace():
                probe += 1
            if probe < len(cleaned) and (
                cleaned[probe] == '"'
                or cleaned.startswith('"""', probe)
                or (
                    (cleaned[probe].isalpha() or cleaned[probe] == "_")
                    and re.match(r"[A-Za-z_][A-Za-z0-9_]*", cleaned[probe:]).group(0) in constants
                )
            ):
                val, end_pos = _parse_kotlin_const_expr(cleaned, probe, constants)
                constants[name] = val
                pos = end_pos
            else:
                pos = rhs_start
    return constants


def extract_swift_sql(
    path: Path,
    func_signature: str,
    *,
    interpolations: Dict[str, str] | None = None,
    occurrence: int = 0,
) -> str:
    """Extract a SQL string literal inside a Swift function identified by `func_signature`.

    Validates and resolves only explicitly declared Swift interpolations (e.g.
    `\\(Self.scorableOuraChannels)`). Fails loudly on any unknown interpolation.
    """
    text = path.read_text(encoding="utf-8")
    idx = text.find(func_signature)
    if idx == -1:
        raise KeyError(f"Swift signature not found in {path}: {func_signature!r}")

    # Slice from function signature to next `public ` / `private static func` / EOF (bounded window)
    window = text[idx : idx + 6000]
    matches: List[str] = []

    # Scan for sql: """...""" or sql: "..." or [let ]sql = """..."""
    sql_pat = re.compile(r'(?:\bsql\s*:|\b(?:let\s+)?sql\s*=)\s*("""(.*?)"""|"([^"\n]*)")', re.DOTALL)
    for m in sql_pat.finditer(window):
        raw = m.group(2) if m.group(2) is not None else m.group(3)
        if raw is None:
            continue
        # Dedent triple-quoted Swift strings according to closing-quote indentation
        if m.group(2) is not None:
            lines = raw.splitlines()
            if lines and lines[0].strip() == "":
                lines = lines[1:]
            if lines and lines[-1].strip() == "":
                indent = len(lines[-1])
                lines = lines[:-1]
            else:
                non_empty = [len(ln) - len(ln.lstrip(" ")) for ln in lines if ln.strip()]
                indent = min(non_empty) if non_empty else 0
            raw = "\n".join(ln[indent:] if len(ln) >= indent else ln.lstrip(" ") for ln in lines)
        matches.append(raw.strip())

    if occurrence >= len(matches):
        raise ValueError(
            f"Expected SQL occurrence {occurrence} in {path}:{func_signature!r}, found {len(matches)}"
        )

    sql = matches[occurrence]
    interp_map = interpolations or {}

    def _replace_interp(m: re.Match[str]) -> str:
        expr = m.group(1)
        if expr not in interp_map:
            raise ValueError(f"Unapproved Swift SQL interpolation \\({expr}) in {path}:{func_signature}")
        return interp_map[expr]

    sql = re.sub(r"\\\(([^)]+)\)", _replace_interp, sql)
    if "\\(" in sql:
        raise ValueError(f"Residual Swift interpolation remained in {path}:{func_signature}")
    return sql


def bind_named_params(sql: str, params: Dict[str, Any]) -> Tuple[str, List[Any]]:
    """Python twin of CoreDb.bind: converts :name placeholders to positional ? outside quotes."""
    out: List[str] = []
    args: List[Any] = []
    i = 0
    n = len(sql)
    quote: str | None = None

    while i < n:
        c = sql[i]
        if quote is not None:
            out.append(c)
            if c == quote:
                quote = None
            i += 1
            continue
        if c in ("'", '"', "`"):
            quote = c
            out.append(c)
            i += 1
            continue
        if c == ":" and i + 1 < n and (sql[i + 1].isalpha() or sql[i + 1] == "_"):
            j = i + 1
            while j < n and (sql[j].isalnum() or sql[j] == "_"):
                j += 1
            name = sql[i + 1 : j]
            if name not in params:
                raise KeyError(f"Missing SQL named parameter :{name}")
            val = params[name]
            if isinstance(val, (list, tuple)):
                if not val:
                    out.append("NULL")
                else:
                    out.append(",".join("?" for _ in val))
                    args.extend(val)
            else:
                out.append("?")
                args.append(val)
            i = j
            continue
        out.append(c)
        i += 1

    return "".join(out), args
