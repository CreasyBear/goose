#!/usr/bin/env python3
"""Owner-run offline Effort comparison CLI (W5.5, #69).

Compares Goose's local `dailyMetric.strain` (scaled onto WHOOP's 0-21 axis via
`strain * 21.0 / 100.0`) against an owner-local WHOOP export's `physiological_cycles.csv`
(`Day Strain`).

Pure Python 3 standard library only: zero network imports, zero file writes,
read-only SQLite URI (`mode=ro`), and strict refusal guards against in-repo paths,
ambiguous multi-device tables, and under-powered day counts.
"""

from __future__ import annotations

import csv
import math
import sqlite3
import sys
from pathlib import Path
from typing import Dict, Optional, Sequence

if __package__:
    from ._common import (
        REPO_ROOT,
        PrivateArgumentParser,
        RefusalError,
        assert_outside_repo,
        average_ranks,
        extract_day_key,
        open_readonly_sqlite,
        spearman_rho,
    )
else:
    from _common import (
        REPO_ROOT,
        PrivateArgumentParser,
        RefusalError,
        assert_outside_repo,
        average_ranks,
        extract_day_key,
        open_readonly_sqlite,
        spearman_rho,
    )


def load_whoop_day_strain(whoop_dir: Path, repo_root: Path = REPO_ROOT) -> Dict[str, float]:
    csv_path = assert_outside_repo(whoop_dir / "physiological_cycles.csv", repo_root=repo_root)
    if not csv_path.is_file():
        raise RefusalError("Missing physiological_cycles.csv")

    by_day: Dict[str, float] = {}
    with csv_path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        if not reader.fieldnames:
            raise RefusalError("Empty physiological_cycles.csv")
        headers = {h.strip().lower(): h for h in reader.fieldnames}
        start_col = headers.get("cycle start time") or headers.get("cycle_start_time")
        strain_col = headers.get("day strain") or headers.get("day_strain")
        if not start_col or not strain_col:
            raise RefusalError(
                "physiological_cycles.csv missing required columns 'Cycle start time' and 'Day Strain'"
            )
        for row in reader:
            day = extract_day_key(row.get(start_col) or "")
            raw_val = (row.get(strain_col) or "").strip()
            if not day or not raw_val:
                continue
            try:
                val = float(raw_val)
            except ValueError:
                continue
            if math.isfinite(val) and 0.0 <= val <= 21.0:
                by_day[day] = val
    return by_day


def load_goose_day_strain(
    db_path: Path, device_id: Optional[str] = None
) -> Dict[str, float]:
    conn = open_readonly_sqlite(db_path, missing_code="Missing SQLite database")
    try:
        cur = conn.cursor()
        devices = [
            row[0]
            for row in cur.execute(
                "SELECT DISTINCT deviceId FROM dailyMetric ORDER BY deviceId"
            ).fetchall()
        ]
        if not devices:
            raise RefusalError("No dailyMetric rows found in SQLite database")
        if device_id is None:
            if len(devices) > 1:
                raise RefusalError(
                    f"Multiple deviceId values present in dailyMetric ({len(devices)}); "
                    "pass --device explicitly so imported WHOOP history is not compared against itself"
                )
            selected_device = devices[0]
        else:
            if device_id not in devices:
                raise RefusalError("Requested device has no dailyMetric.strain rows")
            selected_device = device_id

        rows = cur.execute(
            "SELECT day, strain FROM dailyMetric WHERE deviceId = ? AND strain IS NOT NULL ORDER BY day",
            (selected_device,),
        ).fetchall()
    finally:
        conn.close()
    if not rows:
        raise RefusalError("Requested device has no dailyMetric.strain rows")

    by_day: Dict[str, float] = {}
    for day, strain in rows:
        if isinstance(day, str) and extract_day_key(day) == day and strain is not None:
            try:
                val = float(strain)
            except (TypeError, ValueError):
                continue
            if math.isfinite(val) and 0.0 <= val <= 100.0:
                by_day[day] = val * 21.0 / 100.0
    return by_day


def compare_effort(
    whoop_dir: Path,
    goose_db: Path,
    device_id: Optional[str] = None,
    min_days: int = 20,
    repo_root: Path = REPO_ROOT,
) -> dict:
    if min_days < 1:
        raise RefusalError("--min-days must be positive")
    assert_outside_repo(whoop_dir, repo_root=repo_root)
    assert_outside_repo(goose_db, repo_root=repo_root)

    whoop = load_whoop_day_strain(whoop_dir, repo_root=repo_root)
    goose = load_goose_day_strain(goose_db, device_id=device_id)

    shared_days = sorted(set(whoop.keys()) & set(goose.keys()))
    if len(shared_days) < min_days:
        raise RefusalError(
            f"Only {len(shared_days)} paired local days found (< --min-days {min_days}); refusing summary"
        )

    whoop_vals = [whoop[d] for d in shared_days]
    goose_vals = [goose[d] for d in shared_days]
    diffs = [g - w for g, w in zip(goose_vals, whoop_vals)]
    mae = sum(abs(d) for d in diffs) / len(diffs)
    bias = sum(diffs) / len(diffs)
    rho = spearman_rho(whoop_vals, goose_vals)

    return {
        "n": len(shared_days),
        "start_day": shared_days[0],
        "end_day": shared_days[-1],
        "mae": mae,
        "bias": bias,
        "spearman_rho": rho,
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = PrivateArgumentParser(
        description="Compare Goose daily Effort (0-21) against WHOOP Day Strain (read-only, offline).",
        error_message="REFUSED: invalid arguments; see --help\n",
    )
    parser.add_argument("--whoop-dir", required=True, type=Path, help="Directory containing physiological_cycles.csv")
    parser.add_argument("--goose-db", required=True, type=Path, help="Path to noop-core.sqlite (opened mode=ro)")
    parser.add_argument("--device", default=None, help="Explicit deviceId in dailyMetric (required if multiple exist)")
    parser.add_argument("--min-days", type=int, default=20, help="Minimum paired local days required (default: 20)")
    args = parser.parse_args(argv)

    try:
        summary = compare_effort(
            whoop_dir=args.whoop_dir,
            goose_db=args.goose_db,
            device_id=args.device,
            min_days=args.min_days,
        )
    except RefusalError as exc:
        print(f"REFUSED: {exc}", file=sys.stderr)
        return 2
    except (OSError, sqlite3.Error, csv.Error, UnicodeError):
        print("REFUSED: unable to read local calibration inputs", file=sys.stderr)
        return 2

    rho_str = "n/a" if summary["spearman_rho"] is None else f"{summary['spearman_rho']:.4f}"
    print(f"paired_days={summary['n']}")
    print(f"date_range={summary['start_day']}..{summary['end_day']}")
    print(f"mae_21={summary['mae']:.4f}")
    print(f"bias_goose_minus_whoop_21={summary['bias']:+.4f}")
    print(f"spearman_rho={rho_str}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
