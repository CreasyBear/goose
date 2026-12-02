"""Shared privacy-redacting CLI, path boundary, read-only SQLite & statistics core.

Pure Python 3 standard library only:
- Zero network imports or calls.
- Zero subprocess calls.
- Zero file writes.
"""

from __future__ import annotations

import argparse
import math
import sqlite3
import sys
from datetime import date
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple, Union

REPO_ROOT = Path(__file__).resolve().parents[2]
CALIBRATION_DIR = (REPO_ROOT / "tools" / "calibration").resolve()
SCRATCH_BENCH_DIR = (
    REPO_ROOT / "noop-android" / "android" / "app" / "build" / "swift-core-host" / "sleep-bench"
).resolve()


class RefusalError(RuntimeError):
    """Structured refusal carrying ONLY a fixed public code/message (zero private data)."""

    def __init__(self, code: str, exit_code: int = 2) -> None:
        super().__init__(code)
        self.code = code
        self.exit_code = exit_code


class PrivateArgumentParser(argparse.ArgumentParser):
    """ArgumentParser that redacts parse errors so raw paths/values are never echoed."""

    error_message: str = "REFUSED: ARGS\n"

    def __init__(
        self,
        *args: Any,
        error_message: Optional[str] = None,
        **kwargs: Any,
    ) -> None:
        if error_message is not None:
            self.error_message = error_message
        super().__init__(*args, **kwargs)

    def add_subparsers(self, **kwargs: Any) -> Any:
        if "parser_class" not in kwargs:
            bound_message = self.error_message

            class _BoundSubparser(PrivateArgumentParser):
                error_message = bound_message

            kwargs["parser_class"] = _BoundSubparser
        return super().add_subparsers(**kwargs)

    def error(self, message: str) -> None:  # noqa: ARG002
        sys.stderr.write(self.error_message)
        raise SystemExit(2)


def _is_within(path: Path, root: Path) -> bool:
    try:
        path.relative_to(root)
        return True
    except ValueError:
        return False


def _lexical_abspath(raw: Path) -> Path:
    """Lexically normalize '.' and '..' against Path.cwd() without following symlinks."""
    joined = raw if raw.is_absolute() else (Path.cwd() / raw)
    parts: List[str] = []
    anchor = joined.anchor
    for part in joined.parts:
        if part == anchor or part == ".":
            continue
        if part == "..":
            if parts:
                parts.pop()
        else:
            parts.append(part)
    return Path(anchor, *parts)


def assert_outside_repo(
    path: Union[str, Path],
    repo_root: Path = REPO_ROOT,
    *,
    allow_scratch: bool = False,
    allow_calibration: bool = False,
) -> Path:
    """Refuse any path resolving inside the repository or traversing an in-repo symlink parent."""
    if isinstance(path, str):
        if not path:
            raise RefusalError("ARGS")
        raw = Path(path)
    elif isinstance(path, Path):
        raw = path
    else:
        raise RefusalError("ARGS")

    try:
        try:
            raw.resolve(strict=True)
        except FileNotFoundError:
            pass
        resolved = raw.resolve(strict=False)
        resolved_root = repo_root.resolve()
        lexical = _lexical_abspath(raw)
    except (OSError, RuntimeError) as exc:
        raise RefusalError("INPUT_UNREADABLE") from exc

    if allow_calibration:
        cal_dir = (resolved_root / "tools" / "calibration").resolve()
        if _is_within(resolved, cal_dir):
            return resolved
    if allow_scratch:
        scratch_dir = (
            resolved_root / "noop-android" / "android" / "app" / "build" / "swift-core-host" / "sleep-bench"
        ).resolve()
        if _is_within(resolved, scratch_dir):
            return resolved

    if _is_within(resolved, resolved_root):
        raise RefusalError("INSIDE_REPO")

    for parent in lexical.parents:
        try:
            parent_resolved = parent.resolve(strict=False)
        except RuntimeError as exc:
            raise RefusalError("INPUT_UNREADABLE") from exc
        except OSError:
            continue
        if _is_within(parent_resolved, resolved_root):
            raise RefusalError("INSIDE_REPO")

    return resolved


def open_readonly_sqlite(
    db_path: Path,
    *,
    missing_code: str = "INPUT_UNREADABLE",
    busy_code: str = "DB_OPEN",
) -> sqlite3.Connection:
    """Open a closed, checkpointed SQLite snapshot strictly read-only & immutable.

    Refuses missing files, active or symlinked WAL/SHM/journal sidecars, and SQLite
    open errors without leaking paths or exception details.
    """
    try:
        resolved = db_path.resolve()
    except (OSError, RuntimeError) as exc:
        raise RefusalError(missing_code) from exc

    if not resolved.is_file():
        raise RefusalError(missing_code)

    for suffix in ("-wal", "-shm", "-journal"):
        sidecar = Path(str(resolved) + suffix)
        try:
            if sidecar.is_symlink() or (sidecar.exists() and sidecar.stat().st_size > 0):
                raise RefusalError(busy_code)
        except OSError as exc:
            raise RefusalError(busy_code) from exc

    uri = f"{resolved.as_uri()}?mode=ro&immutable=1"
    conn: Optional[sqlite3.Connection] = None
    try:
        conn = sqlite3.connect(uri, uri=True)
        conn.execute("PRAGMA query_only = ON;")
        return conn
    except sqlite3.Error as exc:
        if conn is not None:
            conn.close()
        raise RefusalError(busy_code) from exc


def extract_day_key(raw: str) -> Optional[str]:
    """Extract canonical YYYY-MM-DD prefix from an ISO date or timestamp string."""
    try:
        return date.fromisoformat(raw.strip()[:10]).isoformat()
    except ValueError:
        return None


def pearson_r(xs: Sequence[float], ys: Sequence[float]) -> Optional[float]:
    """Compute Pearson correlation coefficient, or None if degenerate or < 2 pairs."""
    n = len(xs)
    if n < 2 or n != len(ys):
        return None
    mx = sum(xs) / n
    my = sum(ys) / n
    num = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
    dx = sum((x - mx) ** 2 for x in xs)
    dy = sum((y - my) ** 2 for y in ys)
    if dx <= 0.0 or dy <= 0.0:
        return None
    return num / math.sqrt(dx * dy)


def average_ranks(values: Sequence[float]) -> List[float]:
    """Compute 1-based midranks with exact tie averaging."""
    n = len(values)
    indexed = sorted(enumerate(values), key=lambda pair: pair[1])
    ranks = [0.0] * n
    i = 0
    while i < n:
        j = i + 1
        while j < n and indexed[j][1] == indexed[i][1]:
            j += 1
        avg_rank = (i + 1 + j) / 2.0
        for idx in range(i, j):
            ranks[indexed[idx][0]] = avg_rank
        i = j
    return ranks


def spearman_rho(xs: Sequence[float], ys: Sequence[float]) -> Optional[float]:
    """Compute exact midrank Spearman rank correlation, or None if degenerate or < 2 pairs."""
    if len(xs) != len(ys) or len(xs) < 2:
        return None
    return pearson_r(average_ranks(xs), average_ranks(ys))


def bland_altman(xs: Sequence[float], ys: Sequence[float]) -> Dict[str, Any]:
    """Bland & Altman (1986) bias, sample SD (n-1), and 95% LoA = bias +/- 1.96 * sd."""
    if len(xs) != len(ys):
        raise RefusalError("MALFORMED_INPUT")
    diffs = [x - y for x, y in zip(xs, ys) if math.isfinite(x) and math.isfinite(y)]
    n = len(diffs)
    if n < 2:
        return {"n": n, "bias": None, "sd": None, "loa_low": None, "loa_high": None}
    bias = sum(diffs) / n
    var = sum((d - bias) ** 2 for d in diffs) / (n - 1)
    sd = math.sqrt(max(0.0, var))
    return {
        "n": n,
        "bias": bias,
        "sd": sd,
        "loa_low": bias - 1.96 * sd,
        "loa_high": bias + 1.96 * sd,
    }


def cohens_kappa_components(
    confusion: Sequence[Sequence[int]],
) -> Tuple[Optional[float], Optional[float], Optional[float]]:
    """Compute Cohen's (1960) unweighted nominal agreement (kappa, p_o, p_e) from a square matrix."""
    k = len(confusion)
    if k == 0 or any(len(row) != k for row in confusion):
        raise RefusalError("MALFORMED_INPUT")
    n = sum(sum(row) for row in confusion)
    if n <= 0:
        return None, None, None
    trace = sum(confusion[i][i] for i in range(k))
    row_sums = [sum(confusion[r]) for r in range(k)]
    col_sums = [sum(confusion[r][c] for r in range(k)) for c in range(k)]
    expected = sum(row_sums[i] * col_sums[i] for i in range(k))
    cells = n * n
    p_o = trace / n
    p_e = expected / cells
    kappa = None if expected == cells else (trace * n - expected) / (cells - expected)
    return kappa, p_o, p_e


def cohens_kappa(confusion: Sequence[Sequence[int]]) -> Optional[float]:
    """Compute Cohen's (1960) unweighted nominal kappa from a square confusion matrix."""
    return cohens_kappa_components(confusion)[0]
