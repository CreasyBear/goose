#!/usr/bin/env python3
"""W6.2 P07 — Token-aware Kotlin main-thread & composition blocking-sink static guard.

Scans production Kotlin sources (MainActivity, AppViewModel, WhoopRepository,
NoopApplication, AutomationsScreen, and com/noop/ui/goose/**) to detect reachable
blocking DB/JNI sinks on Main/composition paths without an explicit worker
dispatcher boundary.

Consumes the unified single-pass `tools.perf.kotlin_lex` token stream so files are
never redundantly re-tokenized.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Set, Tuple, Union

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from tools.perf import kotlin_lex as kl

# Direct blocking JNI / SQLite sinks: (canonical_owner, method_name) -> category
BLOCKING_SINKS: Dict[Tuple[str, str], str] = {
    ("CoreRead", "open"): "JNI_DB",
    ("CoreRead", "day"): "JNI_DB",
    ("CoreRead", "nights"): "JNI_DB",
    ("CoreRead", "naps"): "JNI_DB",
    ("CoreRead", "series"): "JNI_DB",
    ("CoreRead", "heartRate"): "JNI_DB",
    ("CoreDailyRows", "rows"): "JNI_DB",
    ("CoreDailyRows", "hasAnyDay"): "JNI_DB",
    ("CoreWorkoutRows", "rows"): "JNI_DB",
    ("CoreChargeProvenance", "forDay"): "JNI_DB",
    ("CoreChargeProvenance", "forRange"): "JNI_DB",
    ("CoreMath", "restage"): "JNI_DB_AND_CPU",
    ("CoreMath", "call"): "JNI_CPU",
    ("CoreMath", "strain"): "JNI_CPU",
    ("CoreMath", "boutCalories"): "JNI_CPU",
    ("CoreMath", "readiness"): "JNI_CPU",
    ("CoreDb", "queryBlocking"): "JNI_DB",
    ("CoreDb", "queryPositionalBlocking"): "JNI_DB",
    ("CoreDb", "execPositionalBlocking"): "JNI_DB",
    ("CoreRuntime", "call"): "JNI_DB",
    ("CoreRuntime", "readDay"): "JNI_DB",
    ("CoreRuntime", "readNights"): "JNI_DB",
    ("CoreRuntime", "readNaps"): "JNI_DB",
    ("CoreRuntime", "readSeries"): "JNI_DB",
    ("CoreRuntime", "readHeartRate"): "JNI_DB",
    ("CoreRuntime", "openStore"): "JNI_DB",
    ("SwiftCore", "call"): "JNI_DB",
    ("SwiftCore", "readDay"): "JNI_DB",
    ("SwiftCore", "readNights"): "JNI_DB",
    ("SwiftCore", "readNaps"): "JNI_DB",
    ("SwiftCore", "readSeries"): "JNI_DB",
    ("SwiftCore", "readHeartRate"): "JNI_DB",
    ("SwiftCore", "openStore"): "JNI_DB",
    ("SwiftCore", "shadowStart"): "JNI_DB",
}

CANONICAL_OWNERS: Set[str] = {owner for owner, _ in BLOCKING_SINKS}

# Known worker-dispatcher expressions inside withContext(...) / launch(...) / flowOn(...)
WORKER_DISPATCHER_RE = re.compile(
    r"\b(?:Dispatchers\s*\.\s*(?:IO|Default)|ioDispatcher|defaultDispatcher|workerDispatcher)\b"
)
MAIN_DISPATCHER_RE = re.compile(r"\bDispatchers\s*\.\s*Main(?:\s*\.\s*immediate)?\b")


def parse_imports(
    src_or_lexed: Union[str, kl.LexedKotlin],
) -> Tuple[Dict[str, str], Dict[str, Tuple[str, str]]]:
    """Resolve local aliases for blocking sink owners and imported methods.

    Returns:
      owner_aliases: local_name -> canonical_owner (e.g. 'CR' -> 'CoreRead')
      method_aliases: local_func_name -> (canonical_owner, method_name)
    """
    lexed = src_or_lexed if isinstance(src_or_lexed, kl.LexedKotlin) else kl.lex_kotlin(src_or_lexed)
    owner_aliases: Dict[str, str] = {o: o for o in CANONICAL_OWNERS}
    method_aliases: Dict[str, Tuple[str, str]] = {}

    for imp in lexed.imports:
        parts = imp.parts
        if not parts:
            continue
        if parts[-1] in CANONICAL_OWNERS:
            local = imp.alias or parts[-1]
            owner_aliases[local] = parts[-1]
        elif len(parts) >= 2 and parts[-2] in CANONICAL_OWNERS:
            owner, meth = parts[-2], parts[-1]
            if (owner, meth) in BLOCKING_SINKS:
                local = imp.alias or meth
                method_aliases[local] = (owner, meth)
    return owner_aliases, method_aliases


def _has_downstream_worker_flow_on(tokens: Sequence[kl.Token], start: int, end: int) -> bool:
    """Scan forward along a dot-chained Flow expression after a lambda block for `.flowOn(worker)`."""
    i = start
    while i < end:
        tok = tokens[i]
        if tok.kind == "SYMBOL" and tok.value == ".":
            if i + 2 < end and tokens[i + 1].kind == "IDENT":
                op = tokens[i + 1].value
                if op == "flowOn" and tokens[i + 2].kind == "SYMBOL" and tokens[i + 2].value == "(":
                    p_end = kl.match_balanced(tokens, i + 2, "(", ")")
                    arg_text = kl.tokens_text(tokens, i + 3, p_end)
                    return WORKER_DISPATCHER_RE.search(arg_text) is not None
                j = i + 2
                if j < end and tokens[j].kind == "SYMBOL" and tokens[j].value == "(":
                    j = kl.match_balanced(tokens, j, "(", ")") + 1
                if j < end and tokens[j].kind == "SYMBOL" and tokens[j].value == "{":
                    j = kl.match_balanced(tokens, j, "{", "}") + 1
                i = j
                continue
        break
    return False


def _find_blocking_calls_in_tokens(
    tokens: Sequence[kl.Token],
    start: int,
    end: int,
    owner_aliases: Dict[str, str],
    method_aliases: Dict[str, Tuple[str, str]],
    unsafe_helpers: Set[str],
    *,
    worker_ctx: bool,
    context_label: str,
    file_label: str,
    violations: List[kl.Violation],
) -> None:
    """Recursively walk token slice tracking withContext/launch/flowOn/UI scopes."""
    i = start
    while i < end:
        tok = tokens[i]

        # Skip nested function declarations inside blocks (analyzed separately as functions)
        if tok.kind == "IDENT" and tok.value == "fun":
            j = i + 1
            while j < end and not (tokens[j].kind == "SYMBOL" and tokens[j].value in ("{", "=")):
                j += 1
            if j < end and tokens[j].value == "{":
                i = kl.match_balanced(tokens, j, "{", "}") + 1
                continue

        # 1. Detect `withContext(...) { ... }` or `launch(...) { ... }` (and `appIoScope.launch { ... }`)
        if tok.kind == "IDENT" and tok.value in ("withContext", "launch", "async"):
            receiver_is_io_scope = (
                i >= 2
                and tokens[i - 1].kind == "SYMBOL"
                and tokens[i - 1].value == "."
                and tokens[i - 2].kind == "IDENT"
                and re.search(r"(?:io|worker|bg|background)scope", tokens[i - 2].value, re.IGNORECASE) is not None
            )
            j = i + 1
            paren_text = ""
            if j < end and tokens[j].kind == "SYMBOL" and tokens[j].value == "(":
                p_end = kl.match_balanced(tokens, j, "(", ")")
                paren_text = kl.tokens_text(tokens, j + 1, p_end)
                j = p_end + 1
            if j < end and tokens[j].kind == "SYMBOL" and tokens[j].value == "{":
                b_end = kl.match_balanced(tokens, j, "{", "}")
                if WORKER_DISPATCHER_RE.search(paren_text):
                    child_worker = True
                elif MAIN_DISPATCHER_RE.search(paren_text):
                    child_worker = False
                elif receiver_is_io_scope and tok.value in ("launch", "async"):
                    child_worker = True
                elif tok.value == "launch":
                    # Plain `launch { ... }` on UI/viewModelScope defaults to Main!
                    child_worker = False
                else:
                    child_worker = worker_ctx
                _find_blocking_calls_in_tokens(
                    tokens,
                    j + 1,
                    b_end,
                    owner_aliases,
                    method_aliases,
                    unsafe_helpers,
                    worker_ctx=child_worker,
                    context_label=f"{context_label}->{tok.value}",
                    file_label=file_label,
                    violations=violations,
                )
                i = b_end + 1
                continue

        # 1b. Detect `Thread({ ... })` worker spawn (off-main lambda body)
        if (
            tok.kind == "IDENT"
            and tok.value == "Thread"
            and i + 1 < end
            and tokens[i + 1].kind == "SYMBOL"
            and tokens[i + 1].value == "("
        ):
            p_end = kl.match_balanced(tokens, i + 1, "(", ")")
            _find_blocking_calls_in_tokens(
                tokens,
                i + 2,
                p_end,
                owner_aliases,
                method_aliases,
                unsafe_helpers,
                worker_ctx=True,
                context_label=f"{context_label}->Thread",
                file_label=file_label,
                violations=violations,
            )
            i = p_end + 1
            continue

        # 1b-2. Skip worker-only callback hook registration `SleepStageHealer.coreRestage = { ... }`
        #       (installed once in NoopApplication.onCreate; invoked off-main by SleepStageHealer).
        if (
            tok.kind == "IDENT"
            and tok.value == "coreRestage"
            and i + 2 < end
            and tokens[i + 1].kind == "SYMBOL"
            and tokens[i + 1].value == "="
            and tokens[i + 2].kind == "SYMBOL"
            and tokens[i + 2].value == "{"
        ):
            i = kl.match_balanced(tokens, i + 2, "{", "}") + 1
            continue

        # 1c. Detect blocking `runBlocking` on Main/startup/property-getter contexts (W6.2 P2 #8)
        if (
            not worker_ctx
            and tok.kind == "IDENT"
            and tok.value == "runBlocking"
            and i + 1 < end
            and tokens[i + 1].kind == "SYMBOL"
            and tokens[i + 1].value in ("(", "{")
        ):
            violations.append(
                kl.Violation(
                    file=file_label,
                    line=tok.line,
                    code="MAIN_THREAD_RUN_BLOCKING",
                    sink="runBlocking",
                    context=context_label,
                    message=(
                        f"Blocking runBlocking call reachable on main/startup/composition context "
                        f"({context_label}) without worker boundary"
                    ),
                )
            )

        # 2. Detect Compose / UI main-thread scopes: remember, derivedStateOf, LaunchedEffect, produceState
        if tok.kind == "IDENT" and tok.value in ("remember", "derivedStateOf", "LaunchedEffect", "produceState"):
            j = i + 1
            if j < end and tokens[j].kind == "SYMBOL" and tokens[j].value == "(":
                j = kl.match_balanced(tokens, j, "(", ")") + 1
            if j < end and tokens[j].kind == "SYMBOL" and tokens[j].value == "{":
                b_end = kl.match_balanced(tokens, j, "{", "}")
                _find_blocking_calls_in_tokens(
                    tokens,
                    j + 1,
                    b_end,
                    owner_aliases,
                    method_aliases,
                    unsafe_helpers,
                    worker_ctx=False,  # Compose scopes always execute on Main!
                    context_label=f"{context_label}->{tok.value}",
                    file_label=file_label,
                    violations=violations,
                )
                i = b_end + 1
                continue

        # 3. Track Flow operator chain: `.flowOn(Dispatchers.IO)` applies ONLY upstream, NOT downstream!
        if (
            tok.kind == "IDENT"
            and tok.value in ("map", "mapLatest", "flatMapLatest", "transform")
            and i > start
            and tokens[i - 1].kind == "SYMBOL"
            and tokens[i - 1].value == "."
        ):
            j = i + 1
            if j < end and tokens[j].kind == "SYMBOL" and tokens[j].value == "{":
                b_end = kl.match_balanced(tokens, j, "{", "}")
                downstream_flow_on_worker = _has_downstream_worker_flow_on(tokens, b_end + 1, end)
                _find_blocking_calls_in_tokens(
                    tokens,
                    j + 1,
                    b_end,
                    owner_aliases,
                    method_aliases,
                    unsafe_helpers,
                    worker_ctx=worker_ctx or downstream_flow_on_worker,
                    context_label=f"{context_label}->.{tok.value}",
                    file_label=file_label,
                    violations=violations,
                )
                i = b_end + 1
                continue

        # 4. Direct or aliased blocking sink call: Owner.method(
        if not worker_ctx and tok.kind == "IDENT":
            # Pattern A: Owner.method(
            if (
                tok.value in owner_aliases
                and i + 3 < end
                and tokens[i + 1].kind == "SYMBOL"
                and tokens[i + 1].value == "."
                and tokens[i + 2].kind == "IDENT"
                and tokens[i + 3].kind == "SYMBOL"
                and tokens[i + 3].value == "("
            ):
                canon_owner = owner_aliases[tok.value]
                meth = tokens[i + 2].value
                if (canon_owner, meth) in BLOCKING_SINKS:
                    sink = f"{canon_owner}.{meth}"
                    violations.append(
                        kl.Violation(
                            file=file_label,
                            line=tok.line,
                            code="MAIN_THREAD_BLOCKING_SINK",
                            sink=sink,
                            context=context_label,
                            message=(
                                f"Reachable blocking {BLOCKING_SINKS[(canon_owner, meth)]} sink "
                                f"{sink} on main/composition context ({context_label}) without worker dispatcher"
                            ),
                        )
                    )
            # Pattern B: imported method alias `day(...)`
            elif (
                tok.value in method_aliases
                and i + 1 < end
                and tokens[i + 1].kind == "SYMBOL"
                and tokens[i + 1].value == "("
                and not (i > start and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value == ".")
            ):
                canon_owner, meth = method_aliases[tok.value]
                sink = f"{canon_owner}.{meth}"
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=tok.line,
                        code="MAIN_THREAD_BLOCKING_SINK",
                        sink=sink,
                        context=context_label,
                        message=(
                            f"Reachable aliased blocking sink {sink} (as {tok.value}) on main/composition "
                            f"context ({context_label}) without worker dispatcher"
                        ),
                    )
                )
            # Pattern C: Transitive call to a known-unsafe repository/helper suspend function
            elif (
                tok.value in unsafe_helpers
                and i + 1 < end
                and tokens[i + 1].kind == "SYMBOL"
                and tokens[i + 1].value == "("
            ):
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=tok.line,
                        code="TRANSITIVE_MAIN_THREAD_BLOCKING_SINK",
                        sink=tok.value,
                        context=context_label,
                        message=(
                            f"Transitive call to blocking helper {tok.value}() on main/composition "
                            f"context ({context_label}) without worker dispatcher"
                        ),
                    )
                )

        i += 1


def find_unsafe_suspend_helpers(
    src: str,
    file_label: str,
    *,
    lexed: Optional[kl.LexedKotlin] = None,
) -> Tuple[Set[str], List[kl.Violation]]:
    """Detect suspend functions in a repository/helper file that call blocking JNI/DB sinks
    directly on the caller's dispatcher without a worker boundary (e.g. F03 addManualNap)."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens
    owner_aliases, method_aliases = parse_imports(unit)
    unsafe_names: Set[str] = set()
    helper_violations: List[kl.Violation] = []

    for fn in unit.functions:
        if not fn.is_suspend:
            continue
        local_v: List[kl.Violation] = []
        _find_blocking_calls_in_tokens(
            tokens,
            fn.body_start,
            fn.body_end,
            owner_aliases,
            method_aliases,
            set(),
            worker_ctx=False,
            context_label=f"suspend fun {fn.name}",
            file_label=file_label,
            violations=local_v,
        )
        # Filter to blocking DB/JNI sinks (CoreMath.restage is JNI_DB_AND_CPU)
        db_v = [v for v in local_v if BLOCKING_SINKS.get(tuple(v.sink.split("."))) != "JNI_CPU"]
        if db_v:
            unsafe_names.add(fn.name)
            helper_violations.extend(db_v)

    return unsafe_names, helper_violations


def analyze_kotlin_source(
    src: str,
    file_label: str,
    *,
    unsafe_helpers: Optional[Set[str]] = None,
    assume_ui_file: bool = False,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Analyze one Kotlin source string for main-thread/composition blocking-sink violations."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens
    owner_aliases, method_aliases = parse_imports(unit)
    helpers: Set[str] = set(unsafe_helpers or set())
    violations: List[kl.Violation] = []

    funcs = unit.functions

    # First pass: detect private non-composable helpers that contain blocking sinks.
    # They are checked at their call sites so private helpers invoked only inside
    # withContext(Dispatchers.IO) do not false-positive while Main callers fail.
    private_helper_names: Set[str] = set()
    for fn in funcs:
        if fn.is_private and not fn.is_composable and fn.name not in ("onCreate", "onResume", "onStart"):
            probe: List[kl.Violation] = []
            _find_blocking_calls_in_tokens(
                tokens,
                fn.body_start,
                fn.body_end,
                owner_aliases,
                method_aliases,
                helpers,
                worker_ctx=False,
                context_label=f"private fun {fn.name}",
                file_label=file_label,
                violations=probe,
            )
            if probe:
                private_helper_names.add(fn.name)
    helpers |= private_helper_names

    func_ranges = [(fn.body_start, fn.body_end) for fn in funcs]

    for fn in funcs:
        if fn.is_private and not fn.is_composable and fn.name in private_helper_names:
            continue
        if assume_ui_file or fn.is_composable or fn.is_suspend or fn.name in ("onCreate", "onResume", "onStart"):
            _find_blocking_calls_in_tokens(
                tokens,
                fn.body_start,
                fn.body_end,
                owner_aliases,
                method_aliases,
                helpers,
                worker_ctx=False,
                context_label=f"{'@Composable ' if fn.is_composable else ''}{'suspend ' if fn.is_suspend else ''}fun {fn.name}",
                file_label=file_label,
                violations=violations,
            )

    def _in_func_body(idx: int) -> bool:
        return any(s <= idx <= e for s, e in func_ranges)

    # Also scan class/top-level property initializers & init { ... } blocks in UI/ViewModel files
    if assume_ui_file:
        n = len(tokens)
        i = 0
        while i < n:
            if _in_func_body(i):
                i += 1
                continue
            if tokens[i].kind == "IDENT" and tokens[i].value == "init":
                if i + 1 < n and tokens[i + 1].kind == "SYMBOL" and tokens[i + 1].value == "{":
                    b_end = kl.match_balanced(tokens, i + 1, "{", "}")
                    _find_blocking_calls_in_tokens(
                        tokens,
                        i + 2,
                        b_end,
                        owner_aliases,
                        method_aliases,
                        helpers,
                        worker_ctx=False,
                        context_label="init",
                        file_label=file_label,
                        violations=violations,
                    )
                    i = b_end + 1
                    continue
            # Property custom getter: `get() { ... }` or `get() = ...`
            if (
                tokens[i].kind == "IDENT"
                and tokens[i].value == "get"
                and i + 3 < n
                and tokens[i + 1].kind == "SYMBOL"
                and tokens[i + 1].value == "("
                and tokens[i + 2].kind == "SYMBOL"
                and tokens[i + 2].value == ")"
                and tokens[i + 3].kind == "SYMBOL"
                and tokens[i + 3].value in ("{", "=")
            ):
                if tokens[i + 3].value == "{":
                    b_end = kl.match_balanced(tokens, i + 3, "{", "}")
                    _find_blocking_calls_in_tokens(
                        tokens,
                        i + 4,
                        b_end,
                        owner_aliases,
                        method_aliases,
                        helpers,
                        worker_ctx=False,
                        context_label="property get()",
                        file_label=file_label,
                        violations=violations,
                    )
                    i = b_end + 1
                    continue
                expr_end = i + 4
                b_depth = 0
                p_depth = 0
                while expr_end < n:
                    t = tokens[expr_end]
                    if t.kind == "SYMBOL":
                        if t.value == "{":
                            b_depth += 1
                        elif t.value == "}":
                            if b_depth == 0:
                                break
                            b_depth -= 1
                        elif t.value == "(":
                            p_depth += 1
                        elif t.value == ")":
                            p_depth = max(0, p_depth - 1)
                    elif (
                        b_depth == 0
                        and p_depth == 0
                        and t.kind == "IDENT"
                        and t.value
                        in (
                            "val",
                            "var",
                            "fun",
                            "private",
                            "internal",
                            "public",
                            "override",
                            "init",
                            "class",
                            "object",
                            "set",
                        )
                    ):
                        break
                    expr_end += 1
                _find_blocking_calls_in_tokens(
                    tokens,
                    i + 4,
                    expr_end,
                    owner_aliases,
                    method_aliases,
                    helpers,
                    worker_ctx=False,
                    context_label="property get()",
                    file_label=file_label,
                    violations=violations,
                )
                i = expr_end
                continue
            if tokens[i].kind == "IDENT" and tokens[i].value in ("val", "var"):
                j = i + 1
                while j < n and not (tokens[j].kind == "SYMBOL" and tokens[j].value == "="):
                    if tokens[j].kind == "IDENT" and tokens[j].value == "by":
                        if (
                            j + 2 < n
                            and tokens[j + 1].kind == "IDENT"
                            and tokens[j + 1].value == "lazy"
                            and tokens[j + 2].value == "{"
                        ):
                            b_end = kl.match_balanced(tokens, j + 2, "{", "}")
                            prop_name = tokens[i + 1].value if i + 1 < n else "<prop>"
                            _find_blocking_calls_in_tokens(
                                tokens,
                                j + 3,
                                b_end,
                                owner_aliases,
                                method_aliases,
                                helpers,
                                worker_ctx=False,
                                context_label=f"val {prop_name} by lazy",
                                file_label=file_label,
                                violations=violations,
                            )
                            j = b_end + 1
                        break
                    if tokens[j].kind == "SYMBOL" and tokens[j].value in ("{", "}", "("):
                        break
                    j += 1
                if j < n and tokens[j].kind == "SYMBOL" and tokens[j].value == "=":
                    expr_end = j + 1
                    b_depth = 0
                    p_depth = 0
                    while expr_end < n:
                        t = tokens[expr_end]
                        if t.kind == "SYMBOL":
                            if t.value == "{":
                                b_depth += 1
                            elif t.value == "}":
                                if b_depth == 0:
                                    break
                                b_depth -= 1
                            elif t.value == "(":
                                p_depth += 1
                            elif t.value == ")":
                                p_depth = max(0, p_depth - 1)
                        elif (
                            b_depth == 0
                            and p_depth == 0
                            and t.kind == "IDENT"
                            and t.value
                            in (
                                "val",
                                "var",
                                "fun",
                                "private",
                                "internal",
                                "public",
                                "override",
                                "init",
                                "class",
                                "object",
                            )
                        ):
                            break
                        expr_end += 1
                    prop_name = tokens[i + 1].value if i + 1 < n else "<prop>"
                    _find_blocking_calls_in_tokens(
                        tokens,
                        j + 1,
                        expr_end,
                        owner_aliases,
                        method_aliases,
                        helpers,
                        worker_ctx=False,
                        context_label=f"val {prop_name}",
                        file_label=file_label,
                        violations=violations,
                    )
                    i = expr_end
                    continue
            i += 1

    # Deduplicate identical (file, line, sink, code)
    deduped: List[kl.Violation] = []
    seen: Set[Tuple[str, int, str, str]] = set()
    for v in violations:
        k = (v.file, v.line, v.sink, v.code)
        if k not in seen:
            seen.add(k)
            deduped.append(v)
    return deduped


def scan_p07_targets(
    kotlin_root: Path,
    *,
    repo_root: Path = REPO_ROOT,
    cache: Optional[kl.KotlinFileCache] = None,
) -> Dict[str, object]:
    """Scan production repository, NoopApplication, ViewModel, MainActivity, AutomationsScreen, and Goose UI."""
    file_cache = cache if cache is not None else kl.KotlinFileCache()

    repo_file = kotlin_root / "data" / "WhoopRepository.kt"
    repo_rel = str(repo_file.relative_to(repo_root))
    repo_lexed = file_cache.get(repo_file, repo_rel)
    unsafe_helpers, repo_violations = find_unsafe_suspend_helpers(
        repo_lexed.source,
        repo_rel,
        lexed=repo_lexed,
    )

    ui_targets: List[Path] = [
        kotlin_root / "NoopApplication.kt",
        kotlin_root / "ui" / "MainActivity.kt",
        kotlin_root / "ui" / "AppViewModel.kt",
        kotlin_root / "ui" / "AutomationsScreen.kt",
    ]
    goose_dir = kotlin_root / "ui" / "goose"
    if goose_dir.is_dir():
        ui_targets.extend(sorted(goose_dir.glob("*.kt")))

    all_violations: List[kl.Violation] = list(repo_violations)
    scanned_files: List[str] = [repo_rel]

    for target in ui_targets:
        if not target.is_file():
            continue
        rel = str(target.relative_to(repo_root))
        scanned_files.append(rel)
        lexed = file_cache.get(target, rel)
        all_violations.extend(
            analyze_kotlin_source(
                lexed.source,
                rel,
                unsafe_helpers=unsafe_helpers,
                assume_ui_file=True,
                lexed=lexed,
            )
        )

    # Separate pure JNI_CPU reports from blocking JNI_DB violations (per Codex P07)
    blocking_db = [
        v
        for v in all_violations
        if not (v.code == "MAIN_THREAD_BLOCKING_SINK" and BLOCKING_SINKS.get(tuple(v.sink.split("."))) == "JNI_CPU")
    ]
    cpu_jni = [v for v in all_violations if v not in blocking_db]

    return {
        "scanned_files": scanned_files,
        "unsafe_repository_helpers": sorted(unsafe_helpers),
        "blocking_db_violation_count": len(blocking_db),
        "cpu_jni_advisory_count": len(cpu_jni),
        "blocking_db_violations": [v.to_dict() for v in blocking_db],
        "cpu_jni_advisories": [v.to_dict() for v in cpu_jni],
        "status": "PASS" if not blocking_db else "FAIL",
    }
