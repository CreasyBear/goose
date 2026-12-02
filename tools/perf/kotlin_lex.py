#!/usr/bin/env python3
"""Unified single-pass Kotlin lexer and structural scanner (stdlib only).

Replaces the redundant comment/string strippers, tokenizers, import parsers, and
balanced-delimiter scanners previously duplicated across source_guard.py.

Key properties:
  - Pure Python stdlib (no subprocess, no network, no third-party dependencies).
  - Handles Kotlin line comments (`//`), nested block comments (`/* /* */ */`),
    raw triple-quoted strings (`\"\"\"...\"\"\"` including trailing extra quotes),
    escaped double-quoted strings and char literals, backticked identifiers,
    `${...}` string-template expression expansion, and Kotlin numeric literals
    with underscore separators (`1_000_000L`, `0xDEAD_BEEF`, `0b1010_0101u`,
    `3.14_15f`) without corrupting adjacent identifiers or range/member dots.
  - `KotlinFileCache` lexes each Kotlin source file at most once per scan run and
    shares immutable tokens, imports, and function declarations across both P07
    main-thread checks and BLE/architecture checks.
"""

from __future__ import annotations

from bisect import bisect_left, bisect_right
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple


@dataclass(frozen=True)
class Token:
    kind: str  # IDENT, NUMBER, STRING, CHAR, SYMBOL
    value: str
    line: int


@dataclass(frozen=True)
class Violation:
    file: str
    line: int
    code: str
    sink: str
    context: str
    message: str

    def to_dict(self) -> Dict[str, object]:
        return {
            "file": self.file,
            "line": self.line,
            "code": self.code,
            "sink": self.sink,
            "context": self.context,
            "message": self.message,
        }


@dataclass(frozen=True)
class ImportDecl:
    line: int
    parts: Tuple[str, ...]
    alias: Optional[str]
    start_idx: int
    end_idx: int

    @property
    def fqn(self) -> str:
        return ".".join(self.parts)


@dataclass(frozen=True)
class FunctionDecl:
    name: str
    is_suspend: bool
    decl_line: int
    body_start: int
    body_end: int
    is_composable: bool
    is_private: bool


@dataclass(frozen=True)
class LexedKotlin:
    """Single-pass lexed representation of a Kotlin source file."""

    file_label: str
    source: str
    line_count: int
    tokens: Tuple[Token, ...]
    imports: Tuple[ImportDecl, ...]
    functions: Tuple[FunctionDecl, ...]
    import_starts: Tuple[int, ...]
    import_ends: Tuple[int, ...]
    _func_spans_by_len: Tuple[Tuple[int, int, str], ...]
    string_literal_indices: Tuple[int, ...] = ()
    string_literal_values: Tuple[str, ...] = ()

    def with_label(self, file_label: str) -> "LexedKotlin":
        if file_label == self.file_label:
            return self
        return replace(self, file_label=file_label)

    def is_in_import(self, idx: int) -> bool:
        pos = bisect_right(self.import_starts, idx) - 1
        return pos >= 0 and idx < self.import_ends[pos]

    def string_literal_at(self, idx: int) -> Optional[str]:
        """Return the unquoted value of a non-interpolated STRING token at `idx`, or None."""
        pos = bisect_left(self.string_literal_indices, idx)
        if pos < len(self.string_literal_indices) and self.string_literal_indices[pos] == idx:
            return self.string_literal_values[pos]
        return None

    def enclosing_callable(self, idx: int) -> str:
        for start, end, name in self._func_spans_by_len:
            if start <= idx <= end:
                return name
        return "<top-level>"


def _skip_line_comment(src: str, i: int) -> int:
    nl = src.find("\n", i)
    return len(src) if nl == -1 else nl


def _skip_block_comment(src: str, i: int, line: int) -> Tuple[int, int]:
    """Skip a Kotlin (potentially nested) `/* ... */` block comment starting at `i`."""
    n = len(src)
    depth = 1
    i += 2
    while i < n and depth > 0:
        if src.startswith("/*", i):
            depth += 1
            i += 2
        elif src.startswith("*/", i):
            depth -= 1
            i += 2
        else:
            if src[i] == "\n":
                line += 1
            i += 1
    return i, line


def _scan_char_literal(src: str, i: int, line: int) -> Tuple[int, int]:
    """Advance past a single-quoted char literal starting at `i`."""
    n = len(src)
    i += 1
    while i < n:
        ch = src[i]
        if ch == "\\" and i + 1 < n:
            if src[i + 1] == "\n":
                line += 1
            i += 2
            continue
        if ch == "'":
            i += 1
            break
        if ch == "\n":
            line += 1
        i += 1
    return i, line


def _scan_template_expr(src: str, i: int, line: int) -> Tuple[str, int, int]:
    """Given `i` right after `${`, return `(expr_source, next_idx, updated_line)`.

    Handles nested braces, nested double/triple-quoted strings, char literals,
    and comments inside `${ ... }`.
    """
    n = len(src)
    start = i
    depth = 1
    while i < n and depth > 0:
        if src.startswith("//", i):
            i = _skip_line_comment(src, i)
            continue
        if src.startswith("/*", i):
            i, line = _skip_block_comment(src, i, line)
            continue
        if src.startswith('"""', i):
            i += 3
            while i < n:
                if src.startswith('"""', i):
                    while i + 3 < n and src[i + 3] == '"':
                        i += 1
                    i += 3
                    break
                if src[i] == "\n":
                    line += 1
                i += 1
            continue
        ch = src[i]
        if ch == '"':
            i += 1
            while i < n:
                if src[i] == "\\" and i + 1 < n:
                    if src[i + 1] == "\n":
                        line += 1
                    i += 2
                    continue
                if src[i] == '"':
                    i += 1
                    break
                if src[i] == "\n":
                    line += 1
                i += 1
            continue
        if ch == "'":
            i, line = _scan_char_literal(src, i, line)
            continue
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                expr = src[start:i]
                return expr, i + 1, line
        elif ch == "\n":
            line += 1
        i += 1
    return src[start:i], i, line


def _scan_number_literal(src: str, i: int) -> int:
    """Scan a Kotlin numeric literal starting at digit `src[i]` and return end index.

    Handles underscore separators (`1_000_000L`, `0xDEAD_BEEF`, `0b1010_0101u`,
    `3.14_15f`, `1_000e-3`) without consuming range `..` or member calls like
    `1_000.toLong()`.
    """
    n = len(src)
    j = i + 1
    is_prefixed = j < n and src[i] == "0" and src[j] in ("x", "X", "b", "B")
    if is_prefixed:
        j += 1
        while j < n and (src[j].isalnum() or src[j] == "_"):
            j += 1
        return j

    while j < n and (src[j].isdigit() or src[j] == "_"):
        j += 1
    # Decimal fractional part only when `.` is followed by a digit (preserves `..` and `.method()`).
    if j + 1 < n and src[j] == "." and src[j + 1].isdigit():
        j += 1
        while j < n and (src[j].isdigit() or src[j] == "_"):
            j += 1
    # Optional decimal exponent (`1e5`, `1_000E-3`, `2.5e+1`).
    if j < n and src[j] in ("e", "E"):
        exp_j = j + 1
        if exp_j < n and src[exp_j] in ("+", "-"):
            exp_j += 1
        if exp_j < n and src[exp_j].isdigit():
            j = exp_j
            while j < n and (src[j].isdigit() or src[j] == "_"):
                j += 1
    # Optional Kotlin numeric suffix (`L`, `f`, `F`, `u`, `U`, `uL`, `UL`).
    while j < n and (src[j].isalnum() or src[j] == "_"):
        j += 1
    return j


def _tokenize_kotlin_impl(
    src: str,
    *,
    expand_templates: bool = True,
    _line_offset: int = 0,
    _literal_out: Optional[List[Tuple[int, str]]] = None,
) -> List[Token]:
    """Single-pass Kotlin tokenizer core optionally capturing exact non-interpolated string values."""
    tokens: List[Token] = []
    i = 0
    n = len(src)
    line = 1 + _line_offset

    while i < n:
        c = src[i]
        if c == "\n":
            line += 1
            i += 1
            continue
        if c in " \t\r":
            i += 1
            continue
        if src.startswith("//", i):
            i = _skip_line_comment(src, i)
            continue
        if src.startswith("/*", i):
            i, line = _skip_block_comment(src, i, line)
            continue
        if src.startswith('"""', i):
            i += 3
            raw_start = i
            has_interp = False
            raw_end = i
            while i < n:
                if src.startswith('"""', i):
                    while i + 3 < n and src[i + 3] == '"':
                        i += 1
                    raw_end = i
                    i += 3
                    break
                if src[i] == "$":
                    if src.startswith("${", i):
                        has_interp = True
                        if expand_templates:
                            expr_line = line
                            expr_src, i, line = _scan_template_expr(src, i + 2, line)
                            if expr_src:
                                base_len = len(tokens)
                                sub_lits: Optional[List[Tuple[int, str]]] = [] if _literal_out is not None else None
                                tokens.extend(
                                    _tokenize_kotlin_impl(
                                        expr_src,
                                        expand_templates=True,
                                        _line_offset=expr_line - 1,
                                        _literal_out=sub_lits,
                                    )
                                )
                                if _literal_out is not None and sub_lits:
                                    _literal_out.extend((base_len + idx, val) for idx, val in sub_lits)
                            continue
                    elif i + 1 < n and (src[i + 1].isalpha() or src[i + 1] == "_"):
                        has_interp = True
                if src[i] == "\n":
                    line += 1
                i += 1
            tok_idx = len(tokens)
            tokens.append(Token("STRING", '""', line))
            if _literal_out is not None and not has_interp:
                _literal_out.append((tok_idx, src[raw_start:raw_end]))
            continue
        if c == '"':
            i += 1
            chars: Optional[List[str]] = [] if _literal_out is not None else None
            has_interp = False
            while i < n:
                ch = src[i]
                if ch == "\\" and i + 1 < n:
                    nxt = src[i + 1]
                    if nxt == "\n":
                        line += 1
                    if chars is not None:
                        esc_map = {"n": "\n", "r": "\r", "t": "\t", '"': '"', "\\": "\\", "$": "$"}
                        chars.append(esc_map.get(nxt, nxt))
                    i += 2
                    continue
                if ch == "$":
                    if src.startswith("${", i):
                        has_interp = True
                        if expand_templates:
                            expr_line = line
                            expr_src, i, line = _scan_template_expr(src, i + 2, line)
                            if expr_src:
                                base_len = len(tokens)
                                sub_lits = [] if _literal_out is not None else None
                                tokens.extend(
                                    _tokenize_kotlin_impl(
                                        expr_src,
                                        expand_templates=True,
                                        _line_offset=expr_line - 1,
                                        _literal_out=sub_lits,
                                    )
                                )
                                if _literal_out is not None and sub_lits:
                                    _literal_out.extend((base_len + idx, val) for idx, val in sub_lits)
                            continue
                    elif i + 1 < n and (src[i + 1].isalpha() or src[i + 1] == "_"):
                        has_interp = True
                if ch == '"':
                    i += 1
                    break
                if ch == "\n":
                    line += 1
                if chars is not None and not has_interp:
                    chars.append(ch)
                i += 1
            tok_idx = len(tokens)
            tokens.append(Token("STRING", '""', line))
            if _literal_out is not None and chars is not None and not has_interp:
                _literal_out.append((tok_idx, "".join(chars)))
            continue
        if c == "'":
            i, line = _scan_char_literal(src, i, line)
            tokens.append(Token("CHAR", "''", line))
            continue
        if c.isalpha() or c == "_" or c == "`":
            if c == "`":
                start_line = line
                j = src.find("`", i + 1)
                if j == -1:
                    ident_val = src[i + 1 :]
                    line += ident_val.count("\n")
                    tokens.append(Token("IDENT", ident_val, start_line))
                    i = n
                else:
                    ident_val = src[i + 1 : j]
                    line += ident_val.count("\n")
                    tokens.append(Token("IDENT", ident_val, start_line))
                    i = j + 1
            else:
                j = i + 1
                while j < n and (src[j].isalnum() or src[j] == "_"):
                    j += 1
                tokens.append(Token("IDENT", src[i:j], line))
                i = j
            continue
        if c.isdigit():
            j = _scan_number_literal(src, i)
            tokens.append(Token("NUMBER", src[i:j], line))
            i = j
            continue
        tokens.append(Token("SYMBOL", c, line))
        i += 1

    return tokens


def tokenize_kotlin(src: str, *, expand_templates: bool = True, _line_offset: int = 0) -> List[Token]:
    """Single-pass Kotlin tokenizer.

    Strips `//` and nested `/* ... */` comments, replaces string/char literals with
    placeholder tokens, optionally expands executable `${...}` string-template
    expressions into normal tokens with accurate line numbers, preserves backticked
    identifiers, and handles numeric underscores cleanly.
    """
    return _tokenize_kotlin_impl(src, expand_templates=expand_templates, _line_offset=_line_offset)


def strip_kotlin_comments(src: str) -> str:
    """Strip Kotlin `//` and nested `/* ... */` comments while preserving newlines and literals."""
    out: List[str] = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]
        if src.startswith("//", i):
            nl = src.find("\n", i)
            if nl == -1:
                break
            out.append("\n")
            i = nl + 1
            continue
        if src.startswith("/*", i):
            next_i, added_lines = _skip_block_comment(src, i, 0)
            if added_lines:
                out.append("\n" * added_lines)
            i = next_i
            continue
        if src.startswith('"""', i):
            start = i
            i += 3
            while i < n:
                if src.startswith('"""', i):
                    while i + 3 < n and src[i + 3] == '"':
                        i += 1
                    i += 3
                    break
                i += 1
            out.append(src[start:i])
            continue
        if c == '"':
            start = i
            i += 1
            while i < n:
                if src[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if src[i] == '"':
                    i += 1
                    break
                i += 1
            out.append(src[start:i])
            continue
        if c == "'":
            start = i
            i, _ = _scan_char_literal(src, i, 0)
            out.append(src[start:i])
            continue
        out.append(c)
        i += 1
    return "".join(out)


def match_balanced(tokens: Sequence[Token], open_idx: int, open_sym: str, close_sym: str) -> int:
    """Return index of matching `close_sym` for `open_sym` at `open_idx`, or `len(tokens) - 1`."""
    depth = 0
    for i in range(open_idx, len(tokens)):
        if tokens[i].kind == "SYMBOL":
            if tokens[i].value == open_sym:
                depth += 1
            elif tokens[i].value == close_sym:
                depth -= 1
                if depth == 0:
                    return i
    return len(tokens) - 1


def tokens_text(tokens: Sequence[Token], start: int, end: int) -> str:
    """Render token slice back into space-separated text for lightweight pattern checks."""
    return "".join(t.value if t.kind == "SYMBOL" else f" {t.value} " for t in tokens[start:end])


def extract_imports(tokens: Sequence[Token]) -> List[ImportDecl]:
    """Extract top-level Kotlin `import ... [as Alias]` declarations from a token stream."""
    imports: List[ImportDecl] = []
    n = len(tokens)
    brace_depth = 0
    i = 0
    while i < n:
        tok = tokens[i]
        if tok.kind == "SYMBOL":
            if tok.value == "{":
                brace_depth += 1
            elif tok.value == "}":
                brace_depth = max(0, brace_depth - 1)
            i += 1
            continue
        if (
            brace_depth == 0
            and tok.kind == "IDENT"
            and tok.value == "import"
            and not (i > 0 and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value == ".")
        ):
            line = tok.line
            j = i + 1
            parts: List[str] = []
            while j < n:
                if tokens[j].kind == "IDENT":
                    parts.append(tokens[j].value)
                    j += 1
                elif tokens[j].kind == "SYMBOL" and tokens[j].value == "*":
                    parts.append("*")
                    j += 1
                    break
                else:
                    break
                if j < n and tokens[j].kind == "SYMBOL" and tokens[j].value == ".":
                    j += 1
                else:
                    break
            alias: Optional[str] = None
            if (
                parts
                and j + 1 < n
                and tokens[j].kind == "IDENT"
                and tokens[j].value == "as"
                and tokens[j + 1].kind == "IDENT"
            ):
                alias = tokens[j + 1].value
                j += 2
            if parts:
                imports.append(ImportDecl(line=line, parts=tuple(parts), alias=alias, start_idx=i, end_idx=j))
                i = j
                continue
        i += 1
    return imports


def extract_functions(tokens: Sequence[Token]) -> List[FunctionDecl]:
    """Extract Kotlin `fun` declarations (block-bodied and expression-bodied) from tokens."""
    funcs: List[FunctionDecl] = []
    n = len(tokens)
    i = 0
    while i < n:
        if tokens[i].kind == "IDENT" and tokens[i].value == "fun":
            # Look backward up to 10 tokens for suspend / @Composable / private
            lookback = tokens[max(0, i - 10) : i]
            is_suspend = any(t.kind == "IDENT" and t.value == "suspend" for t in lookback)
            is_composable = any(t.kind == "IDENT" and t.value == "Composable" for t in lookback)
            is_private = any(t.kind == "IDENT" and t.value == "private" for t in lookback)
            # Find function name (skip optional type params `<...>`)
            j = i + 1
            if j < n and tokens[j].kind == "SYMBOL" and tokens[j].value == "<":
                j = match_balanced(tokens, j, "<", ">") + 1
            # Receiver type e.g. `Foo.bar(` -> take last ident before `(`
            name = ""
            name_line = tokens[i].line
            while j < n and not (tokens[j].kind == "SYMBOL" and tokens[j].value == "("):
                if tokens[j].kind == "IDENT":
                    name = tokens[j].value
                    name_line = tokens[j].line
                j += 1
            if j >= n or not name:
                i += 1
                continue
            p_end = match_balanced(tokens, j, "(", ")")
            # Find body `{ ... }` or `= ...`
            k = p_end + 1
            while k < n and not (tokens[k].kind == "SYMBOL" and tokens[k].value in ("{", "=")):
                if tokens[k].kind == "IDENT" and tokens[k].value in (
                    "fun",
                    "val",
                    "var",
                    "class",
                    "object",
                    "interface",
                ):
                    break
                k += 1
            if k < n and tokens[k].kind == "SYMBOL" and tokens[k].value == "{":
                b_end = match_balanced(tokens, k, "{", "}")
                funcs.append(
                    FunctionDecl(
                        name=name,
                        is_suspend=is_suspend,
                        decl_line=name_line,
                        body_start=k + 1,
                        body_end=b_end,
                        is_composable=is_composable,
                        is_private=is_private,
                    )
                )
                i = b_end + 1
                continue
            if k < n and tokens[k].kind == "SYMBOL" and tokens[k].value == "=":
                expr_end = k + 1
                brace_depth = 0
                paren_depth = 0
                while expr_end < n:
                    t = tokens[expr_end]
                    if t.kind == "SYMBOL":
                        if t.value == "{":
                            brace_depth += 1
                        elif t.value == "}":
                            if brace_depth == 0:
                                break
                            brace_depth -= 1
                        elif t.value == "(":
                            paren_depth += 1
                        elif t.value == ")":
                            paren_depth = max(0, paren_depth - 1)
                    elif (
                        brace_depth == 0
                        and paren_depth == 0
                        and t.kind == "IDENT"
                        and t.value
                        in (
                            "fun",
                            "suspend",
                            "private",
                            "internal",
                            "public",
                            "override",
                            "val",
                            "var",
                            "class",
                            "object",
                        )
                    ):
                        break
                    expr_end += 1
                funcs.append(
                    FunctionDecl(
                        name=name,
                        is_suspend=is_suspend,
                        decl_line=name_line,
                        body_start=k + 1,
                        body_end=expr_end,
                        is_composable=is_composable,
                        is_private=is_private,
                    )
                )
                i = expr_end
                continue
        i += 1
    return funcs


def lex_kotlin(
    src: str,
    file_label: str = "<memory>",
    *,
    expand_templates: bool = True,
) -> LexedKotlin:
    """Lex a Kotlin source string once into a reusable `LexedKotlin` bundle."""
    literals: List[Tuple[int, str]] = []
    tokens = tuple(
        _tokenize_kotlin_impl(src, expand_templates=expand_templates, _literal_out=literals)
    )
    literals.sort(key=lambda item: item[0])
    imports = tuple(extract_imports(tokens))
    functions = tuple(extract_functions(tokens))
    import_starts = tuple(imp.start_idx for imp in imports)
    import_ends = tuple(imp.end_idx for imp in imports)
    func_spans_by_len = tuple(
        sorted(
            ((fn.body_start, fn.body_end, fn.name) for fn in functions),
            key=lambda item: item[1] - item[0],
        )
    )
    return LexedKotlin(
        file_label=file_label,
        source=src,
        line_count=len(src.splitlines()),
        tokens=tokens,
        imports=imports,
        functions=functions,
        import_starts=import_starts,
        import_ends=import_ends,
        _func_spans_by_len=func_spans_by_len,
        string_literal_indices=tuple(idx for idx, _ in literals),
        string_literal_values=tuple(val for _, val in literals),
    )


class KotlinFileCache:
    """Single-pass per-file lex cache shared across P07 and BLE/architecture checks."""

    def __init__(self) -> None:
        self._entries: Dict[Path, LexedKotlin] = {}
        self.lex_count: int = 0
        self.cache_hits: int = 0

    def get(self, path: Path, file_label: Optional[str] = None) -> LexedKotlin:
        key = path.resolve()
        label = file_label if file_label is not None else str(path)
        cached = self._entries.get(key)
        if cached is not None:
            self.cache_hits += 1
            return cached.with_label(label)
        src = path.read_text(encoding="utf-8")
        lexed = lex_kotlin(src, file_label=label)
        self._entries[key] = lexed
        self.lex_count += 1
        return lexed

    def __len__(self) -> int:
        return len(self._entries)
