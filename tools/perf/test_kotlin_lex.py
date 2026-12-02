#!/usr/bin/env python3
"""Unit tests for the unified single-pass Kotlin lexer (`tools/perf/kotlin_lex.py`)."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

_REPO_ROOT = str(Path(__file__).resolve().parents[2])
if _REPO_ROOT not in sys.path:
    sys.path.insert(0, _REPO_ROOT)

from tools.perf import kotlin_lex as kl


class KotlinLexTest(unittest.TestCase):
    def test_line_and_nested_block_comments_preserve_line_numbers(self) -> None:
        src = (
            "val a = 1 // line comment with CoreRuntime.call()\n"
            "/* outer comment\n"
            "   /* nested comment\n"
            "      CoreRead.day(\"2026-01-01\")\n"
            "   */\n"
            "   still inside outer comment\n"
            "*/\n"
            "val b = 2\n"
        )
        tokens = kl.tokenize_kotlin(src)
        self.assertEqual(
            [(t.kind, t.value, t.line) for t in tokens],
            [
                ("IDENT", "val", 1),
                ("IDENT", "a", 1),
                ("SYMBOL", "=", 1),
                ("NUMBER", "1", 1),
                ("IDENT", "val", 8),
                ("IDENT", "b", 8),
                ("SYMBOL", "=", 8),
                ("NUMBER", "2", 8),
            ],
        )

    def test_numeric_underscores_do_not_corrupt_adjacent_tokens(self) -> None:
        src = (
            "val timeout = 1_000_000L\n"
            "val mask = 0xDEAD_BEEF\n"
            "val hex = 0xFF_00\n"
            "val bits = 0b1010_0101u\n"
            "val ratio = 3.14_15f\n"
            "val sci = 1_000e-3\n"
            "val coerced = 1_000.toLong()\n"
            "val range = 1..10\n"
            "val res = 1_000L + CoreRuntime.call(\"op\", \"{}\")\n"
        )
        tokens = kl.tokenize_kotlin(src)
        numbers = [t.value for t in tokens if t.kind == "NUMBER"]
        idents = [t.value for t in tokens if t.kind == "IDENT"]

        self.assertEqual(
            numbers,
            [
                "1_000_000L",
                "0xDEAD_BEEF",
                "0xFF_00",
                "0b1010_0101u",
                "3.14_15f",
                "1_000e-3",
                "1_000",
                "1",
                "10",
                "1_000L",
            ],
        )
        # Ensure zero spurious underscore-prefixed identifiers leaked from numeric literals
        self.assertFalse(any(name.startswith("_") for name in idents), f"Leaked underscore idents: {idents}")
        self.assertIn("toLong", idents)
        self.assertIn("CoreRuntime", idents)
        self.assertIn("call", idents)

    def test_raw_triple_quoted_strings_and_escaped_quotes(self) -> None:
        src = (
            'val escaped = "hello \\"CoreRead.day()\\" \\\\ \\${CoreRuntime.call()}"\n'
            'val raw = """line1\n'
            '   /* not a comment */\n'
            '   quoted "end""""\n'
            "val ch = '\\''\n"
            "val after = ok()\n"
        )
        tokens = kl.tokenize_kotlin(src)
        idents = [t.value for t in tokens if t.kind == "IDENT"]
        self.assertEqual(idents, ["val", "escaped", "val", "raw", "val", "ch", "val", "after", "ok"])
        after_tok = next(t for t in tokens if t.value == "after")
        self.assertEqual(after_tok.line, 6)

    def test_template_expressions_expand_with_nested_strings_and_braces(self) -> None:
        src = (
            'val a = "x=${CoreRuntime.call("op", "{}")}"\n'
            'val b = """\n'
            '  y=${if (flag) { CoreRead.day("2026-01-01") } else ""}\n'
            '"""\n'
        )
        tokens = kl.tokenize_kotlin(src)
        ident_lines = [(t.value, t.line) for t in tokens if t.kind == "IDENT"]
        self.assertIn(("CoreRuntime", 1), ident_lines)
        self.assertIn(("call", 1), ident_lines)
        self.assertIn(("CoreRead", 3), ident_lines)
        self.assertIn(("day", 3), ident_lines)

    def test_backticked_identifiers(self) -> None:
        src = "val v = com.noop.core.`SwiftCore`.available\n"
        tokens = kl.tokenize_kotlin(src)
        self.assertIn(kl.Token("IDENT", "SwiftCore", 1), tokens)

    def test_strip_kotlin_comments_preserves_lines_and_literals(self) -> None:
        src = (
            'include(":app") // trailing comment\n'
            "/* outer\n"
            "   /* nested */\n"
            "*/\n"
            'val s = "/* keep me */ // keep me"\n'
            'val r = """// keep raw"""\n'
        )
        cleaned = kl.strip_kotlin_comments(src)
        self.assertEqual(cleaned.count("\n"), src.count("\n"))
        self.assertNotIn("trailing comment", cleaned)
        self.assertNotIn("nested", cleaned)
        self.assertIn('"/* keep me */ // keep me"', cleaned)
        self.assertIn('"""// keep raw"""', cleaned)

    def test_extract_imports_ignores_non_top_level_and_comments(self) -> None:
        src = (
            "// import com.noop.core.Fake\n"
            "import com.noop.core.CoreRuntime as CR\n"
            "import com.noop.core.CoreRead.*\n"
            "class Foo {\n"
            "    fun run(obj: Any) { obj.import() }\n"
            "}\n"
        )
        unit = kl.lex_kotlin(src, "Foo.kt")
        self.assertEqual(len(unit.imports), 2)
        self.assertEqual(unit.imports[0].fqn, "com.noop.core.CoreRuntime")
        self.assertEqual(unit.imports[0].alias, "CR")
        self.assertEqual(unit.imports[1].fqn, "com.noop.core.CoreRead.*")
        self.assertIsNone(unit.imports[1].alias)

    def test_single_pass_kotlin_file_cache_reuses_tokens_with_distinct_labels(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            kt_path = Path(td) / "Sample.kt"
            kt_path.write_text(
                "package com.noop.ui\nfun hello() { val x = 1_000L }\n",
                encoding="utf-8",
            )
            cache = kl.KotlinFileCache()
            first = cache.get(kt_path, "repo/Sample.kt")
            second = cache.get(kt_path, "android/Sample.kt")

            self.assertEqual(cache.lex_count, 1)
            self.assertEqual(cache.cache_hits, 1)
            self.assertEqual(len(cache), 1)
            self.assertIs(first.tokens, second.tokens)
            self.assertIs(first.imports, second.imports)
            self.assertIs(first.functions, second.functions)
            self.assertEqual(first.file_label, "repo/Sample.kt")
            self.assertEqual(second.file_label, "android/Sample.kt")

    def test_string_literal_capture_keeps_placeholder_tokens_and_skips_templates(self) -> None:
        src = (
            'val a = "noop_prefs"\n'
            'val b = "hello $a"\n'
            'val c = """noop.lastDeviceAddress"""\n'
        )
        unit = kl.lex_kotlin(src, "Strings.kt")
        string_idxs = [i for i, t in enumerate(unit.tokens) if t.kind == "STRING"]
        self.assertEqual(len(string_idxs), 3)
        # Placeholder value stays `""` so downstream `tokens_text()` checks remain unaffected
        self.assertTrue(all(unit.tokens[i].value == '""' for i in string_idxs))
        self.assertEqual(unit.string_literal_at(string_idxs[0]), "noop_prefs")
        self.assertIsNone(unit.string_literal_at(string_idxs[1]))
        self.assertEqual(unit.string_literal_at(string_idxs[2]), "noop.lastDeviceAddress")


if __name__ == "__main__":
    unittest.main()
