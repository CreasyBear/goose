#!/usr/bin/env python3
"""Tests for tools/perf/bench_1000d.py (P01-P12 report contract & mutation negative tests)."""

from __future__ import annotations

import copy
import json
import sys
import tempfile
import unittest
from pathlib import Path

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

import bench_1000d as bench
import test_query_plans as qp


class Bench1000dTest(unittest.TestCase):
    def test_selftest_emits_valid_gate_and_gap_reports(self) -> None:
        with tempfile.TemporaryDirectory(prefix="w62_selftest_") as td:
            out = Path(td)
            report = bench.run_suite(days_list=(1000, 3650), density="compact", out_dir=out)
            self.assertEqual(report["status"], "PASS", f"Unexpected failures: {report.get('gate_failures')}")
            self.assertGreater(report["tier2_gap_count"], 0)
            self.assertEqual(report["p01_p12_verdicts"]["P01_fixture_determinism"], "PASS")
            self.assertEqual(report["p01_p12_verdicts"]["P02_sql_inventory_and_schema"], "PASS")
            self.assertEqual(report["p01_p12_verdicts"]["P03_required_indexed_eqp"], "PASS")
            self.assertEqual(report["p01_p12_verdicts"]["P04_residual_gap_classification"], "PASS")
            self.assertEqual(report["p01_p12_verdicts"]["P06_vm_step_envelopes"], "PASS")
            self.assertEqual(report["p01_p12_verdicts"]["P07_main_thread_source_guard"], "ENFORCED_BY_COMPILER")
            self.assertEqual(report["p01_p12_verdicts"]["P10_wall_clock_and_memory_smoke"], "PASS")
            self.assertEqual(report["p01_p12_verdicts"]["P12_android_rendered_frame_acceptance"], "PENDING")

            gap_file = out / "gap_plan_report.json"
            gate_file = out / "gate_report.json"
            self.assertTrue(gap_file.is_file())
            self.assertTrue(gate_file.is_file())

            gap_data = json.loads(gap_file.read_text(encoding="utf-8"))
            self.assertEqual(gap_data["required_failures"], [])
            self.assertEqual(gap_data["hash_drift_failures"], [])
            self.assertFalse(gap_data["all_hot_queries_zero_temp_satisfied"])

    def test_mutation_lowering_vm_step_budget_flips_overall_to_fail(self) -> None:
        mutated_budgets = copy.deepcopy(qp.load_budgets())
        mutated_budgets["vm_step_envelopes"]["point_or_exists_max_steps"] = 1
        report = bench.run_suite(
            days_list=(1000, 3650),
            density="compact",
            out_dir=None,
            budgets_override=mutated_budgets,
        )
        self.assertEqual(report["p01_p12_verdicts"]["P06_vm_step_envelopes"], "FAIL")
        self.assertTrue(report["gate_failures"]["P06"])
        self.assertEqual(report["status"], "FAIL")

    def test_mutation_tier2_gap_sql_hash_drift_is_fatal(self) -> None:
        mutated_manifest = copy.deepcopy(qp.load_query_manifest())
        gap_entry = next(q for q in mutated_manifest["queries"] if q["policy"] == "TIER2_GAP")
        gap_entry["source_sha256"] = "0" * 64
        report = bench.run_suite(
            days_list=(1000, 3650),
            density="compact",
            out_dir=None,
            manifest_override=mutated_manifest,
        )
        self.assertEqual(report["p01_p12_verdicts"]["P02_sql_inventory_and_schema"], "FAIL")
        self.assertEqual(report["p01_p12_verdicts"]["P04_residual_gap_classification"], "FAIL")
        self.assertTrue(any(gap_entry["id"] in msg for msg in report["gate_failures"]["P02"]))
        self.assertEqual(report["status"], "FAIL")

    def test_mutation_diagnostic_background_sql_hash_drift_is_fatal(self) -> None:
        mutated_manifest = copy.deepcopy(qp.load_query_manifest())
        diag_entry = next(q for q in mutated_manifest["queries"] if q["policy"] == "DIAGNOSTIC_BACKGROUND")
        diag_entry["source_sha256"] = "f" * 64
        report = bench.run_suite(
            days_list=(1000, 3650),
            density="compact",
            out_dir=None,
            manifest_override=mutated_manifest,
        )
        self.assertEqual(report["p01_p12_verdicts"]["P02_sql_inventory_and_schema"], "FAIL")
        self.assertEqual(report["p01_p12_verdicts"]["P04_residual_gap_classification"], "FAIL")
        self.assertEqual(report["status"], "FAIL")

    def test_mutation_payload_budget_violation_flips_p10_and_overall_to_fail(self) -> None:
        mutated_budgets = copy.deepcopy(qp.load_budgets())
        mutated_budgets["memory_smoke_mib"]["1000"]["compact_payload_max_mib"] = 0.0001
        report = bench.run_suite(
            days_list=(1000, 3650),
            density="compact",
            out_dir=None,
            budgets_override=mutated_budgets,
        )
        self.assertEqual(report["p01_p12_verdicts"]["P10_wall_clock_and_memory_smoke"], "FAIL")
        self.assertTrue(report["gate_failures"]["P10"])
        self.assertEqual(report["status"], "FAIL")


if __name__ == "__main__":
    unittest.main()
