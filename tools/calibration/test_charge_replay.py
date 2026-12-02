"""Synthetic unit tests for tools/calibration/charge_replay.py (W5.4, #68).

100% synthetic temp fixtures outside the repository; verifies C15, C16,
oracle parity against ChargeModel.recoveryV1.json, leakage canaries,
hostile-canary privacy redaction on both stdout and stderr, symlink outside-repo
enforcement, and AST purity scan.
"""

from __future__ import annotations

import ast
import io
import json
import math
import os
import random
import re
import sqlite3
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from datetime import date, timedelta
from pathlib import Path

from tools.calibration import charge_replay as cr

DATE_RE = re.compile(r"\b\d{4}-\d{2}-\d{2}\b")


def _create_synthetic_db(
    db_path: Path,
    device_id: str,
    rows: list[dict],
) -> None:
    conn = sqlite3.connect(str(db_path))
    try:
        conn.execute(
            "CREATE TABLE dailyMetric (deviceId TEXT NOT NULL, day TEXT NOT NULL, recovery REAL, PRIMARY KEY (deviceId, day))"
        )
        conn.execute(
            "CREATE TABLE metricSeries (deviceId TEXT NOT NULL, day TEXT NOT NULL, key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY (deviceId, day, key))"
        )
        for r in rows:
            day = r["day"]
            conn.execute(
                "INSERT INTO dailyMetric (deviceId, day, recovery) VALUES (?, ?, ?)",
                (device_id, day, r.get("recovery")),
            )
            for k, v in r.get("series", {}).items():
                conn.execute(
                    "INSERT INTO metricSeries (deviceId, day, key, value) VALUES (?, ?, ?, ?)",
                    (device_id, day, k, float(v)),
                )
        conn.commit()
    finally:
        conn.close()


def _create_whoop_csv(whoop_dir: Path, pairs: list[tuple[str, str]]) -> None:
    whoop_dir.mkdir(parents=True, exist_ok=True)
    lines = ["Cycle start time,Wake onset,Recovery score %"]
    for day, val in pairs:
        start = date.fromisoformat(day) - timedelta(days=1)
        lines.append(f"{start.isoformat()} 23:00:00,{day} 07:00:00,{val}")
    (whoop_dir / "physiological_cycles.csv").write_text("\n".join(lines) + "\n", encoding="utf-8")


def _build_consistent_series(day: str, hrv_ms: float, rhr_bpm: float, rest: float = 0.85, anchor_offset: int = -1) -> tuple[float, dict]:
    day_num = cr.iso_epoch_day(day)
    assert day_num is not None
    hb = {"mean": 4.0, "spread": 0.10, "status": "trusted", "domain": "ln"}
    rb = {"mean": 56.0, "spread": 2.0, "status": "trusted", "domain": "linear"}
    sc = cr.score_v1(hrv_ms=hrv_ms, rhr_bpm=rhr_bpm, hrv_base=hb, rhr_base=rb, rest_quality=rest)
    raw = sc["scoreRaw"]
    series = {
        "charge_model": 1.0,
        "charge_reason": 0.0,
        "charge_conf": 3.0,
        "charge_low_causes": 0.0,
        "charge_flags": 0.0,
        "charge_score_raw": raw,
        "charge_pre_cap_raw": sc["preCapRaw"],
        "charge_composite_z": sc["compositeZ"],
        "charge_anchor_day_num": float(day_num + anchor_offset),
        "charge_hrv_x": hrv_ms,
        "charge_hrv_q": 1.0,
        "charge_hrv_mu": 4.0,
        "charge_hrv_sd": 0.10,
        "charge_hrv_n": 20.0,
        "charge_hrv_st": 2.0,
        "charge_hrv_age": 0.0,
        "charge_hrv_dom": 1.0,
        "charge_rhr_x": rhr_bpm,
        "charge_rhr_q": 1.0,
        "charge_rhr_mu": 56.0,
        "charge_rhr_sd": 2.0,
        "charge_rhr_n": 20.0,
        "charge_rhr_st": 2.0,
        "charge_rhr_age": 0.0,
        "charge_rhr_dom": 0.0,
        "charge_rest_x": rest,
        "charge_rest_q": 3.0,
        "challenger_lnrmssd_7v60_z": sc["rawHrvZ"] * 0.5,
        "challenger_mad_dz_z": sc["compositeZ"] * 0.9,
        "challenger_mad_dz_score": raw,
    }
    return raw, series


def _run_cli(argv: list[str]) -> tuple[int, str, str]:
    out = io.StringIO()
    err = io.StringIO()
    with redirect_stdout(out), redirect_stderr(err):
        try:
            rc = cr.main(argv)
        except SystemExit as exc:
            rc = int(exc.code) if isinstance(exc.code, int) else 2
    return rc, out.getvalue(), err.getvalue()


class ChargeReplayTest(unittest.TestCase):

    def test_selftest_and_oracle_mirror(self) -> None:
        rc, out, err = _run_cli(["selftest"])
        self.assertEqual(rc, 0)
        self.assertEqual(err, "")
        payload = json.loads(out)
        self.assertEqual(payload["selftest"], "pass")
        self.assertEqual(payload["v1_fingerprint"], cr.V1_FINGERPRINT)
        self.assertGreaterEqual(payload["oracle_cases"], 15)
        self.assertIsNone(DATE_RE.search(out))

    def test_replay_identity_tamper_and_leakage_canary(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            db_ok = root / "PATH_CANARY?#.sqlite"
            start = date(2026, 1, 1)
            rows = []
            for i in range(40):
                d = (start + timedelta(days=i)).isoformat()
                raw, ser = _build_consistent_series(d, math.exp(4.0 + 0.05 * math.sin(i)), 56.0 - math.sin(i))
                rows.append({"day": d, "recovery": raw, "series": ser})
            _create_synthetic_db(db_ok, "ID_CANARY-noop", rows)

            rc, out, err = _run_cli(["replay", "--goose-db", str(db_ok)])
            self.assertEqual(rc, 0)
            self.assertEqual(err, "")
            res = json.loads(out)
            self.assertEqual(res["nights"], 40)
            self.assertLess(res["max_abs_diff"], 1e-6)
            self.assertEqual(res["nights_over_1pt"], 0)
            self.assertIsNone(DATE_RE.search(out + err))
            self.assertNotIn("PATH_CANARY", out + err)
            self.assertNotIn("ID_CANARY", out + err)

            # A stored score that cannot be replayed is a refusal, not a passing aggregate.
            rows_tamper = json.loads(json.dumps(rows))
            rows_tamper[10]["series"]["charge_hrv_mu"] = 3.0
            db_tamper = root / "tamper.sqlite"
            _create_synthetic_db(db_tamper, "strap-1-noop", rows_tamper)
            self.assertEqual(
                _run_cli(["replay", "--goose-db", str(db_tamper)]),
                (2, "", "REFUSED: REPLAY_MISMATCH\n"),
            )

            # Leakage canary: anchor_day == day -> exit 3 + REFUSED: LEAKAGE_AUDIT_FAILED
            rows_leak = json.loads(json.dumps(rows))
            rows_leak[5]["series"]["charge_anchor_day_num"] = float(cr.iso_epoch_day(rows_leak[5]["day"]))
            db_leak = root / "leak.sqlite"
            _create_synthetic_db(db_leak, "strap-1-noop", rows_leak)
            rc_l, out_l, err_l = _run_cli(["replay", "--goose-db", str(db_leak)])
            self.assertEqual(rc_l, 3)
            self.assertEqual(out_l, "")
            self.assertEqual(err_l, "REFUSED: LEAKAGE_AUDIT_FAILED\n")

    def test_c15_temporal_split_revisions_sleep_cutoff_and_suffix_invariance(self) -> None:
        # Revision resolution & ambiguity refusal
        rev1 = {"available_at": 1000, "priority": 1, "payload": "A"}
        rev_late = {"available_at": 5000, "priority": 2, "payload": "LATE"}
        self.assertEqual(cr.resolve_as_of_revisions([rev1, rev_late], cutoff_ts=2000)["payload"], "A")

        rev_conflict = {"available_at": 1000, "priority": 1, "payload": "B"}
        with self.assertRaises(cr.RefusalError) as ctx_amb:
            cr.resolve_as_of_revisions([rev1, rev_conflict], cutoff_ts=2000)
        self.assertEqual(ctx_amb.exception.code, "AMBIGUOUS_REVISION")
        with self.assertRaises(cr.RefusalError) as ctx_amb:
            cr.resolve_as_of_revisions([rev1, dict(rev1), rev_conflict], cutoff_ts=2000)
        self.assertEqual(ctx_amb.exception.code, "AMBIGUOUS_REVISION")

        # Sleep cutoff subfixture: main block Jan 20 19:00 -> Jan 21 04:00, nap Jan 21 13:00 -> 14:00
        cutoff_jan21 = 1_768_982_400  # 2026-01-21 08:00 UTC
        blocks = [
            {"id": "b_jan19", "wake_day": "2026-01-19", "end_ts": cutoff_jan21 - 2 * 86400},
            {"id": "b_jan20", "wake_day": "2026-01-20", "end_ts": cutoff_jan21 - 86400},
            {"id": "b_jan21_main", "wake_day": "2026-01-21", "end_ts": cutoff_jan21 - 4 * 3600},
            {"id": "b_jan21_nap", "wake_day": "2026-01-21", "end_ts": cutoff_jan21 + 6 * 3600},
        ]
        prior_ids, curr_ids = cr.select_sleep_blocks_as_of(blocks, "2026-01-21", cutoff_jan21)
        self.assertEqual(prior_ids, ["b_jan19", "b_jan20"])
        self.assertEqual(curr_ids, ["b_jan21_main"])

        # Temporal split guards + evaluate suffix invariance + overlap/support refusals
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            db_path = root / "c15.sqlite"
            whoop_dir1 = root / "whoop1"
            whoop_dir2 = root / "whoop2"
            start = date(2026, 1, 1)
            rows = []
            csv1, csv2 = [], []
            rng = random.Random(68)
            for i in range(30):
                d = (start + timedelta(days=i)).isoformat()
                z_sig = 0.4 * math.sin(i / 3.0)
                raw, ser = _build_consistent_series(d, math.exp(4.0 + 0.1253 * z_sig), 56.0 - 2.0 * z_sig)
                rows.append({"day": d, "recovery": raw, "series": ser})
                if i < 20:
                    lbl = f"{50.0 + rng.uniform(-1, 1):.2f}"
                    csv1.append((d, lbl))
                    csv2.append((d, lbl))
                else:
                    csv1.append((d, "50.0"))
                    csv2.append((d, "95.0"))  # test labels changed; train fit MUST stay identical!
            _create_synthetic_db(db_path, "strap-c15-noop", rows)
            _create_whoop_csv(whoop_dir1, csv1)
            _create_whoop_csv(whoop_dir2, csv2)

            rc1, out1, err1 = _run_cli([
                "evaluate", "--goose-db", str(db_path), "--whoop-dir", str(whoop_dir1),
                "--train-to", "2026-01-20", "--test-from", "2026-01-21", "--embargo", "0",
            ])
            rc2, out2, err2 = _run_cli([
                "evaluate", "--goose-db", str(db_path), "--whoop-dir", str(whoop_dir2),
                "--train-to", "2026-01-20", "--test-from", "2026-01-21", "--embargo", "0",
            ])
            self.assertEqual(rc1, 0)
            self.assertEqual(rc2, 0)
            self.assertEqual(err1, "")
            self.assertEqual(err2, "")
            j1, j2 = json.loads(out1), json.loads(out2)
            # Train-only refit parameters are 100% invariant to test label perturbation!
            self.assertEqual(j1["v1_refit_params"], j2["v1_refit_params"])
            self.assertEqual(j1["train_nights"], 20)
            self.assertEqual(j1["test_nights"], 10)
            self.assertIsNone(DATE_RE.search(out1))

            # Overlap refusal -> SPLIT_OVERLAP
            rc3, out3, err3 = _run_cli([
                "evaluate", "--goose-db", str(db_path), "--whoop-dir", str(whoop_dir1),
                "--train-to", "2026-01-20", "--test-from", "2026-01-20",
            ])
            self.assertEqual(rc3, 2)
            self.assertEqual(out3, "")
            self.assertEqual(err3, "REFUSED: SPLIT_OVERLAP\n")

            # Only 9 test dates -> INSUFFICIENT_SUPPORT
            rc4, out4, err4 = _run_cli([
                "evaluate", "--goose-db", str(db_path), "--whoop-dir", str(whoop_dir1),
                "--train-to", "2026-01-20", "--test-from", "2026-01-22", "--embargo", "0",
            ])
            self.assertEqual(rc4, 2)
            self.assertEqual(out4, "")
            self.assertEqual(err4, "REFUSED: INSUFFICIENT_SUPPORT\n")

            args = ["evaluate", "--goose-db", str(db_path), "--whoop-dir", str(whoop_dir1),
                    "--train-to", "2026-01-20", "--test-from", "2026-01-21"]
            self.assertEqual(_run_cli(args), (2, "", "REFUSED: SPLIT_EMBARGO\n"))

            _create_whoop_csv(whoop_dir1, csv1 + [csv1[-1]])
            self.assertEqual(_run_cli(args), (2, "", "REFUSED: AMBIGUOUS_REVISION\n"))

    def test_c16_privacy_hostile_canaries_and_symlink_outside_repo(self) -> None:
        # Negative 1: unknown flag carrying canary -> REFUSED: ARGS, zero canary leak on stdout/stderr
        rc1, out1, err1 = _run_cli(["replay", "--unknown-PATH_CANARY"])
        self.assertEqual(rc1, 2)
        self.assertEqual(out1, "")
        self.assertEqual(err1, "REFUSED: ARGS\n")
        self.assertNotIn("PATH_CANARY", out1 + err1)

        # Negative 2: missing path carrying canary -> REFUSED: INPUT_UNREADABLE, zero canary leak
        rc2, out2, err2 = _run_cli(["replay", "--goose-db", "/tmp/NONEXISTENT_PATH_CANARY_999.sqlite"])
        self.assertEqual(rc2, 2)
        self.assertEqual(out2, "")
        self.assertEqual(err2, "REFUSED: INPUT_UNREADABLE\n")
        self.assertNotIn("PATH_CANARY", out2 + err2)

        # Negative 3: invalid CSV cell carrying ID_CANARY / ROW_CANARY -> REFUSED: INVALID_INPUT, zero leak
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            db_path = root / "valid.sqlite"
            wdir = root / "whoop_bad"
            start = date(2026, 2, 1)
            rows = []
            for i in range(35):
                d = (start + timedelta(days=i)).isoformat()
                raw, ser = _build_consistent_series(d, math.exp(4.0), 56.0)
                rows.append({"day": d, "recovery": raw, "series": ser})
            _create_synthetic_db(db_path, "strap-ok-noop", rows)
            _create_whoop_csv(wdir, [("2026-02-01", "ID_CANARY_ROW_CANARY")])

            rc3, out3, err3 = _run_cli(["compare", "--goose-db", str(db_path), "--whoop-dir", str(wdir)])
            self.assertEqual(rc3, 2)
            self.assertEqual(out3, "")
            self.assertEqual(err3, "REFUSED: INVALID_INPUT\n")
            self.assertNotIn("ID_CANARY", out3 + err3)
            self.assertNotIn("ROW_CANARY", out3 + err3)

            # Negative 4: symlink outside repo pointing INSIDE repo -> REFUSED: INSIDE_REPO
            link_path = root / "sneaky_link.sqlite"
            os.symlink(cr.REPO_ROOT / "README.md", link_path)
            rc4, out4, err4 = _run_cli(["replay", "--goose-db", str(link_path)])
            self.assertEqual(rc4, 2)
            self.assertEqual(out4, "")
            self.assertEqual(err4, "REFUSED: INSIDE_REPO\n")

    def test_v1_constants_and_fingerprint_locked_to_canonical_oracle(self) -> None:
        """Lock Python V1_CONSTANTS & V1_FINGERPRINT to ChargeModel.recoveryV1.json and ChargeModel.kt."""
        import hashlib

        oracle_path = (
            cr.REPO_ROOT
            / "noop-android/android/app/src/test/resources/core_parity/ChargeModel.recoveryV1.json"
        )
        self.assertTrue(oracle_path.is_file(), f"Missing canonical oracle: {oracle_path}")
        oracle = json.loads(oracle_path.read_text(encoding="utf-8"))
        self.assertEqual(oracle["function"], "ChargeModel.recoveryV1")
        cases = oracle["cases"]
        self.assertGreaterEqual(len(cases), 15)

        oracle_fingerprints = {case["output"]["fingerprint"] for case in cases}
        self.assertEqual(len(oracle_fingerprints), 1)
        oracle_fp = next(iter(oracle_fingerprints))
        self.assertRegex(oracle_fp, r"^[0-9a-f]{64}$")

        # 1. Exact cryptographic lock of V1_FINGERPRINT & V1_CONSTANTS canonical digest to oracle JSON.
        self.assertEqual(cr.V1_FINGERPRINT, oracle_fp)
        self.assertEqual(cr.compute_v1_fingerprint(), oracle_fp)

        def canonical_sha256(constants: dict) -> str:
            lines = []
            for key in sorted(constants.keys()):
                val = constants[key]
                if isinstance(val, int) and not isinstance(val, bool):
                    lines.append(f"{key}={val}")
                elif isinstance(val, float):
                    lines.append(f"{key}={val:.6f}")
                else:
                    lines.append(f"{key}={val}")
            return hashlib.sha256(("\n".join(lines) + "\n").encode("utf-8")).hexdigest()

        self.assertEqual(canonical_sha256(cr.V1_CONSTANTS), oracle_fp)

        # 2. Field-for-field lock of V1_CONSTANTS against canonical Kotlin ChargeModelConstants.V1.
        kt_path = (
            cr.REPO_ROOT
            / "noop-android/android/app/src/main/java/com/noop/analytics/ChargeModel.kt"
        )
        self.assertTrue(kt_path.is_file())
        kt_src = kt_path.read_text(encoding="utf-8")
        match = re.search(r"val\s+V1\s*=\s*ChargeModelConstants\((.*?)\n\s*\)", kt_src, re.DOTALL)
        self.assertIsNotNone(match, "Could not locate ChargeModelConstants.V1 in ChargeModel.kt")
        assert match is not None
        kt_constants: dict = {}
        for raw_line in match.group(1).splitlines():
            line = raw_line.strip().rstrip(",")
            if not line or "=" not in line:
                continue
            k, v = (part.strip() for part in line.split("=", 1))
            if v == "ChargeModelVersion.RECOVERY_V1.versionId":
                kt_constants[k] = "recovery-v1"
            elif v == "ChargeModelVersion.RECOVERY_V1.ordinalCode":
                kt_constants[k] = 1
            elif "." in v:
                kt_constants[k] = float(v)
            else:
                kt_constants[k] = int(v)
        self.assertEqual(cr.V1_CONSTANTS, kt_constants)
        self.assertEqual(canonical_sha256(kt_constants), oracle_fp)

        # 3. Sensitivity lock: drifting any single constant breaks fingerprint parity immediately.
        drifted = dict(cr.V1_CONSTANTS)
        drifted["logisticK"] = cr.V1_CONSTANTS["logisticK"] + 0.01
        self.assertNotEqual(canonical_sha256(drifted), oracle_fp)

        # 4. Every oracle case matches score_v1 outputs within 1e-9.
        for case in cases:
            inp = case["input"]
            exp = case["output"]
            got = cr.score_v1(
                hrv_ms=inp.get("hrvMs"),
                rhr_bpm=inp.get("rhrBpm"),
                hrv_base=inp.get("hrvBaseline"),
                rhr_base=inp.get("rhrBaseline"),
                resp_bpm=inp.get("respBpm"),
                resp_base=inp.get("respBaseline"),
                rest_quality=inp.get("restQuality"),
                skin_dev_c=inp.get("skinTempDevC"),
                resp_rr_coverage_failed=bool(inp.get("respRrCoverageFailed", False)),
            )
            self.assertEqual(got["status"], exp["status"], inp.get("id"))
            if exp["scoreRaw"] is None:
                self.assertIsNone(got["scoreRaw"], inp.get("id"))
            else:
                self.assertAlmostEqual(got["scoreRaw"], exp["scoreRaw"], delta=1e-9, msg=inp.get("id"))
                self.assertEqual(got["displayInt"], exp["displayInt"], inp.get("id"))
                self.assertEqual(got["band"], exp["band"], inp.get("id"))
                self.assertEqual(got["discordancePredicate"], exp["discordancePredicate"], inp.get("id"))
                self.assertEqual(got["discordanceCapApplied"], exp["discordanceCapApplied"], inp.get("id"))

    def test_ast_purity_zero_network_zero_file_writes(self) -> None:
        src_path = Path(cr.__file__).resolve()
        tree = ast.parse(src_path.read_text(encoding="utf-8"))
        allowed_imports = {
            "__future__", "_common", "csv", "datetime", "hashlib", "json",
            "math", "pathlib", "random", "sqlite3", "sys", "typing",
        }
        forbidden_imports = {"socket", "urllib", "http", "subprocess", "requests", "shutil", "ssl"}
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                for alias in node.names:
                    top = alias.name.split(".")[0]
                    self.assertNotIn(top, forbidden_imports)
                    self.assertIn(top, allowed_imports)
            elif isinstance(node, ast.ImportFrom):
                top = (node.module or "").split(".")[0]
                self.assertNotIn(top, forbidden_imports)
                self.assertIn(top, allowed_imports)
            elif isinstance(node, ast.Call):
                if isinstance(node.func, ast.Name) and node.func.id == "open":
                    # Check mode argument is never write/append
                    for arg in node.args[1:]:
                        if isinstance(arg, ast.Constant) and isinstance(arg.value, str):
                            self.assertNotIn("w", arg.value)
                            self.assertNotIn("a", arg.value)
                            self.assertNotIn("x", arg.value)
                elif isinstance(node.func, ast.Attribute) and node.func.attr in ("write_text", "write_bytes"):
                    self.fail(f"Disallowed write call: {node.func.attr}")


if __name__ == "__main__":
    unittest.main()
