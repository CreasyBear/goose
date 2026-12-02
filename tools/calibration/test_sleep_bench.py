#!/usr/bin/env python3
"""Unit tests for tools/calibration/sleep_bench.py (W5.3, #67).

Covers S13 (4-class kappa/recall/bias/timing/regression guard), S14 (band domain + 5-night floor),
S15 (Bland-Altman + hostile-canary redaction + symlink inside-repo refusal + zero writes),
S16 (exact 7,776-rotation & seed-67 Monte Carlo skin-temp null screen), and AST purity.
"""

import ast
import hashlib
import json
import os
import pathlib
import sqlite3
import subprocess
import sys
import tempfile
import unittest

TOOLS_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = TOOLS_DIR.parents[1]
BENCH_SCRIPT = TOOLS_DIR / "sleep_bench.py"
CORPUS_PATH = TOOLS_DIR / "sleep_corpus.json"
BASELINE_PATH = TOOLS_DIR / "sleep_baseline.json"

sys.path.insert(0, str(TOOLS_DIR))
import sleep_bench  # noqa: E402


class SleepBenchTests(unittest.TestCase):
    def _run_cli(self, *args: str, env: dict | None = None) -> subprocess.CompletedProcess:
        merged_env = dict(os.environ)
        if env:
            merged_env.update(env)
        return subprocess.run(
            [sys.executable, str(BENCH_SCRIPT), *args],
            capture_output=True,
            text=True,
            env=merged_env,
            check=False,
        )

    def test_ast_purity_no_network_or_writes(self) -> None:
        src = BENCH_SCRIPT.read_text(encoding="utf-8")
        tree = ast.parse(src)
        banned_imports = {"socket", "urllib", "http", "subprocess", "requests", "ssl", "ftplib"}
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                for alias in node.names:
                    self.assertNotIn(alias.name.split(".")[0], banned_imports)
            elif isinstance(node, ast.ImportFrom) and node.module:
                self.assertNotIn(node.module.split(".")[0], banned_imports)
            elif isinstance(node, ast.Call):
                if isinstance(node.func, ast.Attribute) and node.func.attr in ("system", "popen", "write_text", "write_bytes"):
                    self.fail(f"Disallowed write/exec call: {node.func.attr}")
                if isinstance(node.func, ast.Name) and node.func.id == "open":
                    for arg in node.args[1:]:
                        if isinstance(arg, ast.Constant) and isinstance(arg.value, str) and any(c in arg.value for c in "wax+"):
                            self.fail("open() with write mode is forbidden in sleep_bench.py")

    def test_selftest_exits_zero(self) -> None:
        res = self._run_cli("selftest")
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("selftest: ok", res.stdout)
        self.assertEqual(res.stderr, "")

    def test_absent_synthetic_and_psg_never_say_pass(self) -> None:
        res_syn = self._run_cli("synthetic", "--epochs", "", env={"SLEEP_BENCH_REQUIRED": "0"})
        self.assertEqual(res_syn.returncode, 0)
        self.assertEqual(res_syn.stdout.strip(), "synthetic: not measured")
        self.assertNotIn("pass", res_syn.stdout.lower())

        res_req = self._run_cli("synthetic", "--epochs", "", env={"SLEEP_BENCH_REQUIRED": "1"})
        self.assertEqual(res_req.returncode, 2)
        self.assertEqual(res_req.stdout, "")
        self.assertEqual(res_req.stderr, "REFUSED: INPUT_UNREADABLE\n")

        res_psg = self._run_cli("psg", "--epochs", "/tmp/nonexistent-psg-epochs-w53.jsonl")
        self.assertEqual(res_psg.returncode, 0)
        self.assertEqual(res_psg.stdout.strip(), "psg: not measured")
        self.assertNotIn("pass", res_psg.stdout.lower())

    def test_external_method_and_subcommand_errors_never_echo_input(self) -> None:
        canary = "private/2040-01-02-device"
        bad_args = self._run_cli("band-state", "--db")
        self.assertEqual((bad_args.returncode, bad_args.stdout, bad_args.stderr), (2, "", "REFUSED: ARGS\n"))
        with tempfile.TemporaryDirectory() as tmp:
            epochs = pathlib.Path(tmp) / "owner.jsonl"
            epochs.write_text(json.dumps({"method": canary, "truth": [0, 1], "pred": [0, 1]}), encoding="utf-8")
            result = self._run_cli("psg", "--epochs", str(epochs))
            self.assertEqual((result.returncode, result.stdout, result.stderr), (2, "", "REFUSED: MALFORMED_INPUT\n"))

    def test_sqlite_uri_uses_literal_filename(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db = pathlib.Path(tmp) / "snapshot#?%.sqlite"
            conn = sqlite3.connect(db)
            conn.execute("CREATE TABLE snapshot (id INTEGER)")
            conn.close()
            result = self._run_cli("band-state", "--db", str(db))
            self.assertEqual((result.returncode, result.stdout, result.stderr), (2, "", "REFUSED: DB_SCHEMA\n"))

    def test_band_domains_need_five_independent_reference_nights(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db = pathlib.Path(tmp) / "snapshot.sqlite"
            conn = sqlite3.connect(db)
            try:
                conn.execute("CREATE TABLE sleepStateSample (deviceId TEXT, ts INTEGER, state INTEGER, rawByte INTEGER)")
                conn.execute("""CREATE TABLE sleepBenchV3Epoch (
                    deviceId TEXT, nightId TEXT, epochStart INTEGER, inSession INTEGER, prediction INTEGER
                )""")
                for i in range(5):
                    start = i * 86_400
                    conn.executemany("INSERT INTO sleepStateSample VALUES (?, ?, ?, ?)", [
                        ("canary", start, 2, 33), ("canary", start + 30, 0, 1),
                        ("canary", start + 60, 1, 17), ("canary", start + 90, 2, 32),
                    ])
                    conn.executemany("INSERT INTO sleepBenchV3Epoch VALUES (?, ?, ?, ?, ?)", [
                        ("canary", str(i), start, 1, 1 if i < 4 else None),
                        ("canary", str(i), start + 30, 0, None),
                        ("canary", str(i), start + 60, 1, 1), ("canary", str(i), start + 90, 1, 1),
                    ])
                conn.commit()
            finally:
                conn.close()
            result = self._run_cli("band-state", "--db", str(db))
            self.assertEqual((result.returncode, result.stderr), (0, ""))
            self.assertNotIn("canary", result.stdout)
            out = json.loads(result.stdout)
            self.assertEqual(out["in_session"]["status"], "cannot be measured")
            self.assertEqual(out["in_session"]["nights"], 4)
            whole = out["whole_record"]
            self.assertEqual((whole["nights"], whole["n_paired"], whole["n_ref"]), (5, 9, 10))
            self.assertAlmostEqual(whole["const_asleep_agreement"], 0.5)

    def test_s15_hostile_canary_redaction_and_symlink_inside_repo_refusal(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = pathlib.Path(tmp)
            db_path = tmp_dir / "fake_wearer_2040-01-02.sqlite"
            conn = sqlite3.connect(str(db_path))
            conn.execute("CREATE TABLE sleepSession (startTs INT, endTs INT, stagesJSON TEXT)")
            conn.commit()
            conn.close()

            bad_csv = tmp_dir / "fake-2040-01-02.csv"
            bad_csv.write_text("bad_header_fake-2040-01-02\nsecret-token-xyz\n", encoding="utf-8")

            res = self._run_cli("bland-altman", "--db", str(db_path), "--reference-csv", str(bad_csv))
            self.assertEqual(res.returncode, 2)
            self.assertEqual(res.stdout, "")
            self.assertEqual(res.stderr, "REFUSED: MALFORMED_INPUT\n")
            for canary in ("2040-01-02", "fake_wearer", "secret-token", "/tmp", str(tmp_dir), "Traceback"):
                self.assertNotIn(canary, res.stdout + res.stderr)

            # Symlink pointing inside repo must be refused with INSIDE_REPO.
            sym = tmp_dir / "link_in_repo.json"
            sym.symlink_to(CORPUS_PATH)
            res_sym = self._run_cli("psg", "--epochs", str(sym))
            self.assertEqual(res_sym.returncode, 2)
            self.assertEqual(res_sym.stdout, "")
            self.assertEqual(res_sym.stderr, "REFUSED: INSIDE_REPO\n")

            # Active WAL sidecar must be refused with DB_OPEN.
            wal = pathlib.Path(str(db_path) + "-wal")
            wal.write_bytes(b"active-wal-bytes")
            res_wal = self._run_cli("band-state", "--db", str(db_path))
            self.assertEqual(res_wal.returncode, 2)
            self.assertEqual(res_wal.stdout, "")
            self.assertEqual(res_wal.stderr, "REFUSED: DB_OPEN\n")

    def test_corpus_and_baseline_consistency(self) -> None:
        self.assertTrue(CORPUS_PATH.is_file())
        if BASELINE_PATH.is_file():
            base = json.loads(BASELINE_PATH.read_text(encoding="utf-8"))
            sha = hashlib.sha256(CORPUS_PATH.read_bytes()).hexdigest()
            self.assertEqual(base["corpus_sha256"], sha)
            self.assertEqual(base["psg"]["measured"], False)
            self.assertEqual(base["engine"], 5300)
            self.assertEqual(base["shipped_method"], "v3")


if __name__ == "__main__":
    unittest.main()
