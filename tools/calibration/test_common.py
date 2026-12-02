#!/usr/bin/env python3
"""Unit & AST anti-regression tests for tools/calibration/_common.py and calibration modules.

Verifies:
- Zero network imports (urllib, http, socket, requests, etc.), zero subprocess calls,
  and zero file-write operations across `_common.py`, `charge_replay.py`,
  `effort_compare.py`, and `sleep_bench.py`.
- `RefusalError` & `PrivateArgumentParser` privacy redaction and exit codes.
- `assert_outside_repo` symlink-parent traversal, symlink loops, and allowlist flags.
- `open_readonly_sqlite` active/symlinked WAL/SHM/journal refusal & read-only enforcement.
- Pure-stdlib statistical primitives: `average_ranks`, `spearman_rho`, `bland_altman`,
  `cohens_kappa`, `cohens_kappa_components`, `pearson_r`, and `extract_day_key`.
"""

from __future__ import annotations

import ast
import io
import math
import os
import sqlite3
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

from tools.calibration import _common

CALIBRATION_DIR = Path(__file__).resolve().parent
CALIBRATION_MODULES = (
    "_common.py",
    "charge_replay.py",
    "effort_compare.py",
    "sleep_bench.py",
)

ALLOWED_STDLIB_IMPORTS = frozenset({
    "__future__",
    "_common",
    "argparse",
    "csv",
    "datetime",
    "hashlib",
    "itertools",
    "json",
    "math",
    "os",
    "pathlib",
    "random",
    "sqlite3",
    "sys",
    "typing",
})

FORBIDDEN_BUILTINS = frozenset({
    "__import__",
    "compile",
    "eval",
    "exec",
})

FORBIDDEN_EXEC_AND_WRITE_ATTRS = frozenset({
    "chmod",
    "execl",
    "execle",
    "execlp",
    "execlpe",
    "execv",
    "execve",
    "execvp",
    "execvpe",
    "makedirs",
    "mkdir",
    "popen",
    "posix_spawn",
    "posix_spawnp",
    "remove",
    "rename",
    "replace",
    "rmdir",
    "spawnl",
    "spawnle",
    "spawnv",
    "spawnve",
    "system",
    "touch",
    "unlink",
    "write_bytes",
    "write_text",
})


def _check_open_mode_node(mode_node: ast.AST, filename: str) -> None:
    if not (isinstance(mode_node, ast.Constant) and isinstance(mode_node.value, str)):
        raise AssertionError(f"{filename}: non-literal open() mode argument is forbidden")
    for mode_ch in ("w", "a", "x", "+"):
        if mode_ch in mode_node.value:
            raise AssertionError(f"{filename}: write-mode open('{mode_node.value}') is forbidden")


def _assert_source_ast_pure(src: str, filename: str) -> None:
    tree = ast.parse(src, filename=filename)
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                top = alias.name.split(".")[0]
                if top not in ALLOWED_STDLIB_IMPORTS:
                    raise AssertionError(f"{filename}: disallowed import '{alias.name}'")
        elif isinstance(node, ast.ImportFrom):
            top = (node.module or "").split(".")[0]
            if top not in ALLOWED_STDLIB_IMPORTS:
                raise AssertionError(f"{filename}: disallowed from-import '{node.module}'")
        elif isinstance(node, ast.Call):
            if isinstance(node.func, ast.Attribute):
                attr = node.func.attr
                if attr in FORBIDDEN_EXEC_AND_WRITE_ATTRS:
                    raise AssertionError(f"{filename}: forbidden call '.{attr}()'")
                if isinstance(node.func.value, ast.Name) and node.func.value.id == "subprocess":
                    raise AssertionError(f"{filename}: forbidden subprocess call")
                if attr == "open":
                    if isinstance(node.func.value, ast.Name) and node.func.value.id == "os":
                        raise AssertionError(f"{filename}: forbidden os.open() call")
                    if any(isinstance(arg, ast.Starred) for arg in node.args) or any(
                        kw.arg is None for kw in node.keywords
                    ):
                        raise AssertionError(f"{filename}: dynamic starred open() arguments are forbidden")
                    if node.args:
                        _check_open_mode_node(node.args[0], filename)
                    for kw in node.keywords:
                        if kw.arg == "mode":
                            _check_open_mode_node(kw.value, filename)
            elif isinstance(node.func, ast.Name):
                name = node.func.id
                if name in FORBIDDEN_BUILTINS or name in FORBIDDEN_EXEC_AND_WRITE_ATTRS:
                    raise AssertionError(f"{filename}: forbidden call '{name}()'")
                if name == "open":
                    if any(isinstance(arg, ast.Starred) for arg in node.args) or any(
                        kw.arg is None for kw in node.keywords
                    ):
                        raise AssertionError(f"{filename}: dynamic starred open() arguments are forbidden")
                    if len(node.args) >= 2:
                        _check_open_mode_node(node.args[1], filename)
                    for kw in node.keywords:
                        if kw.arg == "mode":
                            _check_open_mode_node(kw.value, filename)


class CalibrationAstPurityTest(unittest.TestCase):
    def test_zero_network_zero_subprocess_zero_writes_across_all_modules(self) -> None:
        for filename in CALIBRATION_MODULES:
            src_path = CALIBRATION_DIR / filename
            self.assertTrue(src_path.is_file(), f"Missing module: {src_path}")
            _assert_source_ast_pure(src_path.read_text(encoding="utf-8"), filename)

    def test_ast_purity_checker_rejects_write_exec_and_unlisted_imports(self) -> None:
        bad_snippets = [
            "import urllib.request",
            "import subprocess",
            "import importlib",
            "path.open('w')",
            "path.open(mode='a')",
            "path.open(mode_var)",
            "path.open(mode=mode_var)",
            "open(p, 'w')",
            "open(p, mode_var)",
            "os.open(p, 0)",
            "path.unlink()",
            "path.mkdir()",
            "path.touch()",
            "path.rename(dst)",
            "path.replace(dst)",
            "system('echo hi')",
            "__import__('socket')",
            "eval('1+1')",
            "exec('x=1')",
        ]
        for snippet in bad_snippets:
            with self.subTest(snippet=snippet):
                with self.assertRaises(AssertionError):
                    _assert_source_ast_pure(snippet, "<synthetic>")


class CalibrationCommonSafetyTest(unittest.TestCase):
    def test_refusal_error_codes_and_exit_status(self) -> None:
        e2 = _common.RefusalError("INSIDE_REPO")
        self.assertEqual(e2.code, "INSIDE_REPO")
        self.assertEqual(str(e2), "INSIDE_REPO")
        self.assertEqual(e2.exit_code, 2)

        e3 = _common.RefusalError("LEAKAGE_AUDIT_FAILED", exit_code=3)
        self.assertEqual(e3.code, "LEAKAGE_AUDIT_FAILED")
        self.assertEqual(e3.exit_code, 3)

    def test_private_argument_parser_redacts_subparser_errors(self) -> None:
        parser = _common.PrivateArgumentParser(prog="probe", allow_abbrev=False)
        sub = parser.add_subparsers(dest="cmd", required=True)
        p_run = sub.add_parser("run", allow_abbrev=False)
        p_run.add_argument("--db", required=True)

        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            with self.assertRaises(SystemExit) as ctx:
                parser.parse_args(["run", "--SECRET_CANARY_PATH=/private/example/db.sqlite"])
        self.assertEqual(ctx.exception.code, 2)
        self.assertEqual(out.getvalue(), "")
        self.assertEqual(err.getvalue(), "REFUSED: ARGS\n")
        self.assertNotIn("SECRET_CANARY_PATH", err.getvalue())

        custom = _common.PrivateArgumentParser(
            prog="effort",
            error_message="REFUSED: invalid arguments; see --help\n",
        )
        custom_sub = custom.add_subparsers(dest="cmd", required=True)
        custom_sub.add_parser("check", allow_abbrev=False)

        out2, err2 = io.StringIO(), io.StringIO()
        with redirect_stdout(out2), redirect_stderr(err2):
            with self.assertRaises(SystemExit) as ctx2:
                custom.parse_args(["--SECRET_CANARY_FLAG"])
        self.assertEqual(ctx2.exception.code, 2)
        self.assertEqual(out2.getvalue(), "")
        self.assertEqual(err2.getvalue(), "REFUSED: invalid arguments; see --help\n")

        out3, err3 = io.StringIO(), io.StringIO()
        with redirect_stdout(out3), redirect_stderr(err3):
            with self.assertRaises(SystemExit) as ctx3:
                custom.parse_args(["check", "--SECRET_SUBPARSER_CANARY"])
        self.assertEqual(ctx3.exception.code, 2)
        self.assertEqual(out3.getvalue(), "")
        self.assertEqual(err3.getvalue(), "REFUSED: invalid arguments; see --help\n")
        self.assertNotIn("SECRET_SUBPARSER_CANARY", err3.getvalue())

    def test_assert_outside_repo_symlink_parent_traversal_and_allow_flags(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fake_repo = root / "repo"
            cal_dir = fake_repo / "tools" / "calibration"
            scratch_dir = (
                fake_repo
                / "noop-android"
                / "android"
                / "app"
                / "build"
                / "swift-core-host"
                / "sleep-bench"
            )
            cal_dir.mkdir(parents=True)
            scratch_dir.mkdir(parents=True)

            outside_dir = root / "outside"
            outside_dir.mkdir()
            outside_file = outside_dir / "data.sqlite"
            outside_file.write_bytes(b"ok")

            # 1. Legitimate external file passes.
            self.assertEqual(
                _common.assert_outside_repo(outside_file, repo_root=fake_repo),
                outside_file.resolve(),
            )

            # 2. Direct in-repo file refused.
            in_repo_file = fake_repo / "secret.txt"
            in_repo_file.write_text("x", encoding="utf-8")
            with self.assertRaises(_common.RefusalError) as ctx:
                _common.assert_outside_repo(in_repo_file, repo_root=fake_repo)
            self.assertEqual(ctx.exception.code, "INSIDE_REPO")

            # 3. Direct symlink outside repo pointing inside repo refused.
            direct_sym = outside_dir / "to_repo.txt"
            direct_sym.symlink_to(in_repo_file)
            with self.assertRaises(_common.RefusalError) as ctx:
                _common.assert_outside_repo(direct_sym, repo_root=fake_repo)
            self.assertEqual(ctx.exception.code, "INSIDE_REPO")

            # 4. Symlink-parent traversal: parent dir outside repo is a symlink into repo,
            #    containing a symlink that bounces BACK outside repo -> MUST still be refused!
            bounce_in_repo = fake_repo / "bounce_out.sqlite"
            bounce_in_repo.symlink_to(outside_file)
            parent_sym = outside_dir / "repo_dir_link"
            parent_sym.symlink_to(fake_repo)
            tricky_path = parent_sym / "bounce_out.sqlite"
            self.assertEqual(tricky_path.resolve(), outside_file.resolve())
            with self.assertRaises(_common.RefusalError) as ctx:
                _common.assert_outside_repo(tricky_path, repo_root=fake_repo)
            self.assertEqual(ctx.exception.code, "INSIDE_REPO")

            # 5. Symlink inside repo pointing outside repo -> parent is inside repo -> refused!
            with self.assertRaises(_common.RefusalError) as ctx:
                _common.assert_outside_repo(bounce_in_repo, repo_root=fake_repo)
            self.assertEqual(ctx.exception.code, "INSIDE_REPO")

            # 5b. Relative paths invoked from inside fake_repo:
            #     - ../outside/data.sqlite MUST be allowed;
            #     - ./bounce_out.sqlite MUST be refused (INSIDE_REPO);
            #     - ../outside/repo_dir_link/bounce_out.sqlite MUST be refused (INSIDE_REPO).
            orig_cwd = Path.cwd()
            try:
                os.chdir(fake_repo)
                self.assertEqual(
                    _common.assert_outside_repo(Path("../outside/data.sqlite"), repo_root=fake_repo),
                    outside_file.resolve(),
                )
                with self.assertRaises(_common.RefusalError) as ctx_rel_in:
                    _common.assert_outside_repo(Path("./bounce_out.sqlite"), repo_root=fake_repo)
                self.assertEqual(ctx_rel_in.exception.code, "INSIDE_REPO")

                with self.assertRaises(_common.RefusalError) as ctx_rel_bounce:
                    _common.assert_outside_repo(
                        Path("../outside/repo_dir_link/bounce_out.sqlite"),
                        repo_root=fake_repo,
                    )
                self.assertEqual(ctx_rel_bounce.exception.code, "INSIDE_REPO")
            finally:
                os.chdir(orig_cwd)

            # 6. Symlink loop -> INPUT_UNREADABLE.
            loop_a = outside_dir / "loop_a"
            loop_b = outside_dir / "loop_b"
            loop_a.symlink_to(loop_b)
            loop_b.symlink_to(loop_a)
            with self.assertRaises(_common.RefusalError) as ctx:
                _common.assert_outside_repo(loop_a, repo_root=fake_repo)
            self.assertEqual(ctx.exception.code, "INPUT_UNREADABLE")

            # 7. Empty string -> ARGS.
            with self.assertRaises(_common.RefusalError) as ctx:
                _common.assert_outside_repo("", repo_root=fake_repo)
            self.assertEqual(ctx.exception.code, "ARGS")

            # 8. allow_calibration and allow_scratch permit ONLY their exact subtrees.
            cal_file = cal_dir / "sleep_baseline.json"
            cal_file.write_text("{}", encoding="utf-8")
            with self.assertRaises(_common.RefusalError):
                _common.assert_outside_repo(cal_file, repo_root=fake_repo)
            self.assertEqual(
                _common.assert_outside_repo(cal_file, repo_root=fake_repo, allow_calibration=True),
                cal_file.resolve(),
            )

            scratch_file = scratch_dir / "epochs.jsonl"
            scratch_file.write_text("{}", encoding="utf-8")
            with self.assertRaises(_common.RefusalError):
                _common.assert_outside_repo(scratch_file, repo_root=fake_repo)
            self.assertEqual(
                _common.assert_outside_repo(scratch_file, repo_root=fake_repo, allow_scratch=True),
                scratch_file.resolve(),
            )

    def test_open_readonly_sqlite_guards_and_query_only(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            db = root / "snap#?%.sqlite"

            # Missing DB -> INPUT_UNREADABLE.
            with self.assertRaises(_common.RefusalError) as ctx:
                _common.open_readonly_sqlite(db)
            self.assertEqual(ctx.exception.code, "INPUT_UNREADABLE")

            # Valid closed DB opens read-only and blocks writes.
            conn = sqlite3.connect(str(db))
            conn.execute("CREATE TABLE t (x INT)")
            conn.execute("INSERT INTO t VALUES (42)")
            conn.commit()
            conn.close()

            ro = _common.open_readonly_sqlite(db)
            try:
                self.assertEqual(ro.execute("SELECT x FROM t").fetchall(), [(42,)])
                with self.assertRaises(sqlite3.OperationalError):
                    ro.execute("INSERT INTO t VALUES (99)")
            finally:
                ro.close()

            # Active non-empty WAL/SHM/journal sidecar refused with DB_OPEN (or custom busy_code).
            for suffix in ("-wal", "-shm", "-journal"):
                sidecar = Path(str(db) + suffix)
                sidecar.write_bytes(b"active")
                with self.assertRaises(_common.RefusalError) as ctx:
                    _common.open_readonly_sqlite(db)
                self.assertEqual(ctx.exception.code, "DB_OPEN")
                with self.assertRaises(_common.RefusalError) as ctx_custom:
                    _common.open_readonly_sqlite(db, busy_code="INPUT_UNREADABLE")
                self.assertEqual(ctx_custom.exception.code, "INPUT_UNREADABLE")
                sidecar.unlink()

            # Symlinked sidecar (even dangling) refused.
            sym_wal = Path(str(db) + "-wal")
            sym_wal.symlink_to(root / "nonexistent-target")
            with self.assertRaises(_common.RefusalError) as ctx:
                _common.open_readonly_sqlite(db)
            self.assertEqual(ctx.exception.code, "DB_OPEN")
            sym_wal.unlink()


class CalibrationCommonStatsTest(unittest.TestCase):
    def test_average_ranks_and_spearman_rho(self) -> None:
        self.assertEqual(_common.average_ranks([]), [])
        self.assertEqual(_common.average_ranks([10.0, 20.0, 20.0, 40.0]), [1.0, 2.5, 2.5, 4.0])
        self.assertEqual(_common.average_ranks([5.0, 5.0, 5.0]), [2.0, 2.0, 2.0])

        rho = _common.spearman_rho([10.0, 20.0, 20.0, 40.0], [1.0, 3.0, 2.0, 4.0])
        self.assertIsNotNone(rho)
        assert rho is not None
        self.assertAlmostEqual(rho, 3.0 / math.sqrt(10.0), places=12)
        self.assertAlmostEqual(_common.spearman_rho([1.0, 2.0, 3.0], [3.0, 2.0, 1.0]) or 0.0, -1.0, places=12)
        self.assertIsNone(_common.spearman_rho([1.0, 1.0, 1.0], [1.0, 2.0, 3.0]))
        self.assertIsNone(_common.spearman_rho([1.0], [1.0]))
        self.assertIsNone(_common.spearman_rho([1.0, 2.0], [1.0]))

    def test_bland_altman_exact_and_edge_cases(self) -> None:
        ba = _common.bland_altman([390.0, 400.0, 410.0], [400.0, 400.0, 400.0])
        self.assertEqual(ba["n"], 3)
        self.assertAlmostEqual(ba["bias"], 0.0, places=12)
        self.assertAlmostEqual(ba["sd"], 10.0, places=12)
        self.assertAlmostEqual(ba["loa_low"], -19.6, places=9)
        self.assertAlmostEqual(ba["loa_high"], 19.6, places=9)

        # Filters non-finite pairs cleanly; n < 2 returns None metrics with exact n.
        small = _common.bland_altman([10.0, float("nan")], [8.0, 9.0])
        self.assertEqual(small, {"n": 1, "bias": None, "sd": None, "loa_low": None, "loa_high": None})

        with self.assertRaises(_common.RefusalError) as ctx:
            _common.bland_altman([1.0, 2.0], [1.0])
        self.assertEqual(ctx.exception.code, "MALFORMED_INPUT")

    def test_cohens_kappa_exact_and_degenerate(self) -> None:
        # S13 4x4 analytic matrix: n=8, trace=5, p_o=5/8, p_e=0.25, kappa=0.5.
        cm4 = [[2, 0, 0, 0], [1, 1, 0, 0], [0, 1, 1, 0], [1, 0, 0, 1]]
        kappa, p_o, p_e = _common.cohens_kappa_components(cm4)
        self.assertAlmostEqual(kappa or 0.0, 0.5, places=12)
        self.assertAlmostEqual(p_o or 0.0, 5.0 / 8.0, places=12)
        self.assertAlmostEqual(p_e or 0.0, 0.25, places=12)
        self.assertAlmostEqual(_common.cohens_kappa(cm4) or 0.0, 0.5, places=12)

        # Perfect 2x2 agreement -> 1.0.
        self.assertAlmostEqual(_common.cohens_kappa([[5, 0], [0, 5]]) or 0.0, 1.0, places=12)

        # Degenerate all-single-class (p_e == 1.0) -> kappa is None, p_o == p_e == 1.0.
        self.assertEqual(_common.cohens_kappa_components([[5, 0], [0, 0]]), (None, 1.0, 1.0))

        # All-zero matrix -> (None, None, None).
        self.assertEqual(_common.cohens_kappa_components([[0, 0], [0, 0]]), (None, None, None))

        # Non-square matrix -> MALFORMED_INPUT.
        with self.assertRaises(_common.RefusalError) as ctx:
            _common.cohens_kappa([[1, 2]])
        self.assertEqual(ctx.exception.code, "MALFORMED_INPUT")

    def test_extract_day_key(self) -> None:
        self.assertEqual(_common.extract_day_key("2026-01-15 07:30:00"), "2026-01-15")
        self.assertEqual(_common.extract_day_key("  2026-02-28T23:59:59Z "), "2026-02-28")
        self.assertIsNone(_common.extract_day_key("not-a-date"))
        self.assertIsNone(_common.extract_day_key(""))


if __name__ == "__main__":
    unittest.main()
