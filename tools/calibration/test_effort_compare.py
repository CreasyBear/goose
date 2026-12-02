#!/usr/bin/env python3
"""Unit tests for tools/calibration/effort_compare.py using 100% synthetic temp fixtures."""

from __future__ import annotations

import csv
import sqlite3
import tempfile
import unittest
from pathlib import Path

from tools.calibration import effort_compare


def _write_synthetic_fixture(
    root: Path,
    rows: list[tuple[str, float, float]],
    extra_device_rows: list[tuple[str, str, float]] | None = None,
) -> tuple[Path, Path]:
    whoop_dir = root / "whoop_export"
    whoop_dir.mkdir(parents=True, exist_ok=True)
    csv_path = whoop_dir / "physiological_cycles.csv"
    with csv_path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["Cycle start time", "Day Strain"])
        for day, whoop_strain, _ in rows:
            writer.writerow([f"{day} 07:00:00", f"{whoop_strain:.4f}"])

    db_path = root / "noop-core.sqlite"
    conn = sqlite3.connect(str(db_path))
    try:
        conn.execute(
            "CREATE TABLE dailyMetric (deviceId TEXT NOT NULL, day TEXT NOT NULL, strain REAL, PRIMARY KEY (deviceId, day))"
        )
        for day, _, goose_effort_100 in rows:
            conn.execute(
                "INSERT INTO dailyMetric (deviceId, day, strain) VALUES (?, ?, ?)",
                ("mg-synth-noop", day, goose_effort_100),
            )
        for dev, day, effort_100 in (extra_device_rows or []):
            conn.execute(
                "INSERT INTO dailyMetric (deviceId, day, strain) VALUES (?, ?, ?)",
                (dev, day, effort_100),
            )
        conn.commit()
    finally:
        conn.close()
    return whoop_dir, db_path


class EffortCompareTest(unittest.TestCase):
    def test_hand_computed_spearman_rho_with_ties(self) -> None:
        # xs = [10, 20, 20, 40] -> average ranks = [1.0, 2.5, 2.5, 4.0], mean = 2.5
        # ys = [1,  3,  2,  4]  -> average ranks = [1.0, 3.0, 2.0, 4.0], mean = 2.5
        # num = (-1.5)(-1.5) + (0)(0.5) + (0)(-0.5) + (1.5)(1.5) = 4.5
        # dx = 2.25 + 0 + 0 + 2.25 = 4.5
        # dy = 2.25 + 0.25 + 0.25 + 2.25 = 5.0
        # rho = 4.5 / sqrt(4.5 * 5.0) = 3 / sqrt(10) = 0.9486832980505138
        rho = effort_compare.spearman_rho([10.0, 20.0, 20.0, 40.0], [1.0, 3.0, 2.0, 4.0])
        self.assertIsNotNone(rho)
        self.assertAlmostEqual(rho, 3.0 / (10.0 ** 0.5), places=12)

    def test_valid_comparison_summary_metrics(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # 20 synthetic paired days where Goose 0-21 = WHOOP + 0.5 (constant bias +0.5, MAE 0.5, rho 1.0)
            rows = []
            for i in range(1, 21):
                day = f"2026-01-{i:02d}"
                whoop_21 = 5.0 + 0.5 * i
                goose_21 = whoop_21 + 0.5
                goose_100 = goose_21 * 100.0 / 21.0
                rows.append((day, whoop_21, goose_100))
            whoop_dir, db_path = _write_synthetic_fixture(root, rows)

            summary = effort_compare.compare_effort(whoop_dir, db_path, min_days=20)
            self.assertEqual(summary["n"], 20)
            self.assertEqual(summary["start_day"], "2026-01-01")
            self.assertEqual(summary["end_day"], "2026-01-20")
            self.assertAlmostEqual(summary["mae"], 0.5, places=6)
            self.assertAlmostEqual(summary["bias"], 0.5, places=6)
            self.assertAlmostEqual(summary["spearman_rho"], 1.0, places=12)

            rc = effort_compare.main(["--whoop-dir", str(whoop_dir), "--goose-db", str(db_path)])
            self.assertEqual(rc, 0)

    def test_refuses_fewer_than_min_days(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rows = [(f"2026-02-{i:02d}", 8.0 + i * 0.2, (8.0 + i * 0.2) * 100.0 / 21.0) for i in range(1, 11)]
            whoop_dir, db_path = _write_synthetic_fixture(root, rows)
            with self.assertRaises(effort_compare.RefusalError):
                effort_compare.compare_effort(whoop_dir, db_path, min_days=20)
            rc = effort_compare.main(["--whoop-dir", str(whoop_dir), "--goose-db", str(db_path), "--min-days", "20"])
            self.assertEqual(rc, 2)

    def test_refuses_in_repo_paths(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fake_repo = root / "repo"
            fake_repo.mkdir()
            rows = [(f"2026-03-{i:02d}", 10.0, 50.0) for i in range(1, 22)]
            whoop_dir, db_path = _write_synthetic_fixture(fake_repo, rows)
            with self.assertRaises(effort_compare.RefusalError):
                effort_compare.compare_effort(whoop_dir, db_path, min_days=20, repo_root=fake_repo)

    def test_refuses_multiple_devices_without_explicit_flag_and_accepts_explicit(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rows = [(f"2026-04-{i:02d}", 6.0 + i * 0.3, (6.5 + i * 0.3) * 100.0 / 21.0) for i in range(1, 22)]
            extra = [("my-whoop", f"2026-04-{i:02d}", (6.0 + i * 0.3) * 100.0 / 21.0) for i in range(1, 22)]
            whoop_dir, db_path = _write_synthetic_fixture(root, rows, extra_device_rows=extra)

            with self.assertRaises(effort_compare.RefusalError):
                effort_compare.compare_effort(whoop_dir, db_path, device_id=None, min_days=20)

            summary = effort_compare.compare_effort(whoop_dir, db_path, device_id="mg-synth-noop", min_days=20)
            self.assertEqual(summary["n"], 21)
            self.assertAlmostEqual(summary["bias"], 0.5, places=6)

    def test_literal_sqlite_path_and_refusal_do_not_echo_input(self) -> None:
        from contextlib import redirect_stderr
        from io import StringIO

        with tempfile.TemporaryDirectory() as tmp:
            whoop_dir, db_path = _write_synthetic_fixture(Path(tmp), [("2026-04-01", 10.0, 50.0)])
            literal_db = db_path.with_name("literal #?%.sqlite")
            db_path.rename(literal_db)
            summary = effort_compare.compare_effort(whoop_dir, literal_db, min_days=1)
            self.assertEqual(summary["n"], 1)
            error = StringIO()
            with redirect_stderr(error):
                rc = effort_compare.main(["--whoop-dir", str(whoop_dir), "--goose-db", str(literal_db),
                                          "--device", "synthetic-private-id", "--min-days", "1"])
            self.assertEqual(rc, 2)
            self.assertEqual(error.getvalue(), "REFUSED: Requested device has no dailyMetric.strain rows\n")
            with self.assertRaisesRegex(effort_compare.RefusalError, "must be positive"):
                effort_compare.compare_effort(whoop_dir, literal_db, min_days=0)


if __name__ == "__main__":
    unittest.main()
