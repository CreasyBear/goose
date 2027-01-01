#!/usr/bin/env python3
"""W6.2 P07 — Token-aware Kotlin main-thread & composition blocking-sink static guard.

Scans production Kotlin sources (MainActivity, AppViewModel, WhoopRepository,
NoopApplication, AutomationsScreen, and com/noop/ui/{goose,strain,twin,device}/**) to detect reachable
blocking DB/JNI sinks on Main/composition paths without an explicit worker
dispatcher boundary.

Consumes the unified single-pass `tools.perf.kotlin_lex` token stream so files are
never redundantly re-tokenized.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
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
    ("CoreMath", "hrMax"): "JNI_DB",
    ("ProfileStore", "refreshHrMax"): "JNI_DB",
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

# Sinks called on an instance (`profile.refreshHrMax()`), matched by `.name(` on any receiver: the receiver's type is
# not resolved, so a same-named method on another type would also be flagged.
INSTANCE_SINK_OWNERS: Dict[str, str] = {"refreshHrMax": "ProfileStore"}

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


def _type_and_member_imports(
    unit: kl.LexedKotlin,
) -> Tuple[Dict[str, str], Dict[str, Set[str]], Set[str]]:
    """Resolve general imported type aliases, object/companion member imports, and wildcard object imports."""
    type_aliases: Dict[str, str] = {}
    member_owners: Dict[str, Set[str]] = {}
    wildcard_owners: Set[str] = set()
    for imp in unit.imports:
        parts = imp.parts
        if len(parts) < 2:
            continue
        last = parts[-1]
        if last == "*":
            prev = parts[-2]
            if prev == "Companion" and len(parts) >= 3 and parts[-3][:1].isupper():
                wildcard_owners.add(parts[-3])
            elif prev[:1].isupper():
                wildcard_owners.add(prev)
            continue
        if last[:1].isupper():
            type_aliases[imp.alias or last] = last
        else:
            prev = parts[-2]
            owner = parts[-3] if (prev == "Companion" and len(parts) >= 3) else prev
            if owner[:1].isupper():
                member_owners.setdefault(imp.alias or last, set()).add(owner)
    return type_aliases, member_owners, wildcard_owners


def _recovery_read_aliases(unit: kl.LexedKotlin) -> Tuple[Set[str], Set[str]]:
    """Local owner names and imported `of` aliases for `RecoveryRead.of` (single `Dispatchers.IO` owner)."""
    owners: Set[str] = {"RecoveryRead"}
    methods: Set[str] = set()
    for imp in unit.imports:
        parts = imp.parts
        if not parts:
            continue
        if parts[-1] == "RecoveryRead":
            owners.add(imp.alias or "RecoveryRead")
        elif len(parts) >= 2 and parts[-1] == "of":
            if parts[-2] == "RecoveryRead" or (len(parts) >= 3 and parts[-2] == "Companion" and parts[-3] == "RecoveryRead"):
                methods.add(imp.alias or "of")
    return owners, methods


def _match_recovery_read_of_block(
    tokens: Sequence[kl.Token],
    i: int,
    end: int,
    rr_owners: Set[str],
    rr_methods: Set[str],
) -> Optional[Tuple[int, int, int]]:
    """If token `i` starts `RecoveryRead.of { ... }` (or aliased / parenthesized lambda), return `(b_start, b_end, next_i)`."""
    tok = tokens[i]
    if tok.kind != "IDENT":
        return None
    j = -1
    if (
        tok.value in rr_owners
        and i + 3 < end
        and tokens[i + 1].kind == "SYMBOL"
        and tokens[i + 1].value == "."
        and tokens[i + 2].kind == "IDENT"
        and tokens[i + 2].value == "of"
    ):
        j = i + 3
    elif (
        tok.value in rr_methods
        and not (i > 0 and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value == ".")
    ):
        j = i + 1
    if j < 0 or j >= end:
        return None
    if tokens[j].kind == "SYMBOL" and tokens[j].value == "<":
        j = kl.match_balanced(tokens, j, "<", ">") + 1
    if j >= end or tokens[j].kind != "SYMBOL":
        return None
    if tokens[j].value == "{":
        b_end = kl.match_balanced(tokens, j, "{", "}")
        return (j + 1, b_end, b_end + 1)
    if tokens[j].value == "(":
        p_end = kl.match_balanced(tokens, j, "(", ")")
        if p_end + 1 < end and tokens[p_end + 1].kind == "SYMBOL" and tokens[p_end + 1].value == "{":
            b_end = kl.match_balanced(tokens, p_end + 1, "{", "}")
            return (p_end + 2, b_end, b_end + 1)
        # Parenthesized lambda `RecoveryRead.of({ ... })` or `RecoveryRead.of(read = { ... })`
        k = j + 1
        while k < p_end:
            if tokens[k].kind == "SYMBOL" and tokens[k].value == "{":
                b_end = kl.match_balanced(tokens, k, "{", "}")
                if b_end <= p_end:
                    return (k + 1, b_end, p_end + 1)
                break
            k += 1
    return None


def _enclosing_type_spans(tokens: Sequence[kl.Token]) -> List[Tuple[int, int, str, str]]:
    """Return `(body_start, body_end, kind, owner_name)` sorted narrowest-first for class/object/companion/anon_object."""
    raw: List[Tuple[int, int, str, str]] = []
    n = len(tokens)
    i = 0
    while i < n:
        tok = tokens[i]
        if tok.kind == "IDENT" and tok.value in ("class", "interface"):
            if i > 0 and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value in ("::", "."):
                i += 1
                continue
            if i + 1 < n and tokens[i + 1].kind == "IDENT":
                name = tokens[i + 1].value
                j = i + 2
                p_depth = 0
                a_depth = 0
                while j < n:
                    tj = tokens[j]
                    if tj.kind == "SYMBOL":
                        if tj.value == "(":
                            p_depth += 1
                        elif tj.value == ")":
                            p_depth = max(0, p_depth - 1)
                        elif tj.value == "<" and p_depth == 0:
                            a_depth += 1
                        elif tj.value == ">" and p_depth == 0 and a_depth > 0:
                            a_depth -= 1
                        elif tj.value == "{" and p_depth == 0 and a_depth == 0:
                            b_end = kl.match_balanced(tokens, j, "{", "}")
                            raw.append((j + 1, b_end, "class", name))
                            break
                        elif tj.value == "}" and p_depth == 0 and a_depth == 0:
                            break
                    elif (
                        p_depth == 0
                        and a_depth == 0
                        and tj.kind == "IDENT"
                        and tj.value in ("class", "interface", "object", "companion", "fun", "val", "var", "typealias")
                    ):
                        break
                    j += 1
        elif tok.kind == "IDENT" and tok.value == "object":
            is_companion = i > 0 and tokens[i - 1].kind == "IDENT" and tokens[i - 1].value == "companion"
            j = i + 1
            obj_name = ""
            if j < n and tokens[j].kind == "IDENT":
                obj_name = tokens[j].value
                j += 1
            p_depth = 0
            a_depth = 0
            while j < n:
                tj = tokens[j]
                if tj.kind == "SYMBOL":
                    if tj.value == "(":
                        p_depth += 1
                    elif tj.value == ")":
                        p_depth = max(0, p_depth - 1)
                    elif tj.value == "<" and p_depth == 0:
                        a_depth += 1
                    elif tj.value == ">" and p_depth == 0 and a_depth > 0:
                        a_depth -= 1
                    elif tj.value == "{" and p_depth == 0 and a_depth == 0:
                        b_end = kl.match_balanced(tokens, j, "{", "}")
                        if is_companion:
                            raw.append((j + 1, b_end, "companion", obj_name))
                        elif obj_name:
                            raw.append((j + 1, b_end, "object", obj_name))
                        else:
                            raw.append((j + 1, b_end, "anon_object", ""))
                        break
                    elif tj.value == "}" and p_depth == 0 and a_depth == 0:
                        break
                elif (
                    p_depth == 0
                    and a_depth == 0
                    and tj.kind == "IDENT"
                    and tj.value in ("class", "interface", "object", "companion", "fun", "val", "var", "typealias")
                ):
                    break
                j += 1
        i += 1

    resolved: List[Tuple[int, int, str, str]] = []
    for s, e, kind, name in raw:
        if kind == "companion":
            enclosing_classes = [
                (cs, ce, cname)
                for cs, ce, ckind, cname in raw
                if ckind == "class" and cs < s and e <= ce
            ]
            if enclosing_classes:
                _, _, parent_name = min(enclosing_classes, key=lambda item: item[1] - item[0])
                resolved.append((s, e, "companion", parent_name))
            elif name:
                resolved.append((s, e, "object", name))
        else:
            resolved.append((s, e, kind, name))
    resolved.sort(key=lambda item: item[1] - item[0])
    return resolved


def _innermost_type_span(
    idx: int, type_spans: Sequence[Tuple[int, int, str, str]]
) -> Optional[Tuple[int, int, str, str]]:
    for span in type_spans:
        if span[0] <= idx <= span[1]:
            return span
    return None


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
    qualified_unsafe_helpers: Optional[Set[Tuple[str, str]]] = None,
    type_aliases: Optional[Dict[str, str]] = None,
    member_owners: Optional[Dict[str, Set[str]]] = None,
    wildcard_owners: Optional[Set[str]] = None,
    type_spans: Optional[Sequence[Tuple[int, int, str, str]]] = None,
    rr_owners: Optional[Set[str]] = None,
    rr_methods: Optional[Set[str]] = None,
) -> None:
    """Recursively walk token slice tracking withContext/launch/flowOn/RecoveryRead.of/UI scopes."""
    eff_rr_owners = rr_owners if rr_owners is not None else {"RecoveryRead"}
    eff_rr_methods = rr_methods if rr_methods is not None else set()
    eff_qual_helpers = qualified_unsafe_helpers or set()
    eff_type_aliases = type_aliases or {}
    eff_member_owners = member_owners or {}
    eff_wildcard_owners = wildcard_owners or set()
    eff_type_spans = type_spans or ()

    def _recurse(sub_start: int, sub_end: int, sub_worker: bool, sub_label: str) -> None:
        _find_blocking_calls_in_tokens(
            tokens,
            sub_start,
            sub_end,
            owner_aliases,
            method_aliases,
            unsafe_helpers,
            worker_ctx=sub_worker,
            context_label=sub_label,
            file_label=file_label,
            violations=violations,
            qualified_unsafe_helpers=eff_qual_helpers,
            type_aliases=eff_type_aliases,
            member_owners=eff_member_owners,
            wildcard_owners=eff_wildcard_owners,
            type_spans=eff_type_spans,
            rr_owners=eff_rr_owners,
            rr_methods=eff_rr_methods,
        )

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

        # 0. Detect `RecoveryRead.of { ... }` (single `Dispatchers.IO` owner in RecoveryHistory.kt:40-47)
        rr_match = _match_recovery_read_of_block(tokens, i, end, eff_rr_owners, eff_rr_methods)
        if rr_match is not None:
            b_start, b_end, next_i = rr_match
            _recurse(b_start, b_end, True, f"{context_label}->RecoveryRead.of")
            i = next_i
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
                _recurse(j + 1, b_end, child_worker, f"{context_label}->{tok.value}")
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
            _recurse(i + 2, p_end, True, f"{context_label}->Thread")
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
                _recurse(j + 1, b_end, False, f"{context_label}->{tok.value}")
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
                _recurse(j + 1, b_end, worker_ctx or downstream_flow_on_worker, f"{context_label}->.{tok.value}")
                i = b_end + 1
                continue

        # 4. Direct or aliased blocking sink call: Owner.method(
        if (
            not worker_ctx
            and tok.kind == "IDENT"
            and tok.value in INSTANCE_SINK_OWNERS
            and i > start
            and tokens[i - 1].kind == "SYMBOL"
            and tokens[i - 1].value == "."
            and i + 1 < end
            and tokens[i + 1].kind == "SYMBOL"
            and tokens[i + 1].value == "("
        ):
            # Pattern D: instance sink `x.refreshHrMax(`
            key = (INSTANCE_SINK_OWNERS[tok.value], tok.value)
            sink = f"{key[0]}.{key[1]}"
            violations.append(
                kl.Violation(
                    file=file_label,
                    line=tok.line,
                    code="MAIN_THREAD_BLOCKING_SINK",
                    sink=sink,
                    context=context_label,
                    message=(
                        f"Reachable blocking {BLOCKING_SINKS[key]} sink {sink} on main/composition "
                        f"context ({context_label}) without worker dispatcher"
                    ),
                )
            )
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
            # Pattern E: Transitive call to a worker-owned qualified `Owner.read(...)` helper (e.g. StrainDay.read,
            # WorkoutRead.read) outside `RecoveryRead.of` / `withContext(Dispatchers.IO)`
            elif eff_qual_helpers:
                qual_hit: Optional[Tuple[str, str]] = None
                if (
                    i + 3 < end
                    and tokens[i + 1].kind == "SYMBOL"
                    and tokens[i + 1].value == "."
                    and tokens[i + 2].kind == "IDENT"
                ):
                    canon_owner = eff_type_aliases.get(tok.value, tok.value)
                    if (
                        tokens[i + 2].value == "Companion"
                        and i + 5 < end
                        and tokens[i + 3].kind == "SYMBOL"
                        and tokens[i + 3].value == "."
                        and tokens[i + 4].kind == "IDENT"
                        and tokens[i + 5].kind == "SYMBOL"
                        and tokens[i + 5].value == "("
                    ):
                        meth = tokens[i + 4].value
                        if (canon_owner, meth) in eff_qual_helpers:
                            qual_hit = (canon_owner, meth)
                    elif tokens[i + 3].kind == "SYMBOL" and tokens[i + 3].value == "(":
                        meth = tokens[i + 2].value
                        if (canon_owner, meth) in eff_qual_helpers:
                            qual_hit = (canon_owner, meth)
                elif (
                    i + 1 < end
                    and tokens[i + 1].kind == "SYMBOL"
                    and tokens[i + 1].value == "("
                    and not (i > start and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value == ".")
                    and not (i > start and tokens[i - 1].kind == "IDENT" and tokens[i - 1].value == "fun")
                ):
                    meth = tok.value
                    cand_owners = set(eff_member_owners.get(meth, set())) | eff_wildcard_owners
                    span = _innermost_type_span(i, eff_type_spans)
                    if span is not None and span[2] in ("object", "companion") and span[3]:
                        cand_owners.add(span[3])
                    for cand_owner in sorted(cand_owners):
                        if (cand_owner, meth) in eff_qual_helpers:
                            qual_hit = (cand_owner, meth)
                            break
                if qual_hit is not None:
                    q_sink = f"{qual_hit[0]}.{qual_hit[1]}"
                    violations.append(
                        kl.Violation(
                            file=file_label,
                            line=tok.line,
                            code="TRANSITIVE_MAIN_THREAD_BLOCKING_SINK",
                            sink=q_sink,
                            context=context_label,
                            message=(
                                f"Transitive call to worker-only helper {q_sink}() on main/composition "
                                f"context ({context_label}) without RecoveryRead.of / worker dispatcher"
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


def _worker_only_helpers(
    unit: kl.LexedKotlin,
    owner_aliases: Dict[str, str],
    method_aliases: Dict[str, Tuple[str, str]],
    helpers: Set[str],
    file_label: str,
    *,
    blocking_named_only: bool = False,
) -> Set[str]:
    """Non-composable helpers holding a blocking sink that are checked at their call sites instead of where declared:
    private ones, and any non-suspend `fun xBlocking(` (only those when `blocking_named_only`)."""
    names: Set[str] = set()
    for fn in unit.functions:
        blocking_named = fn.name.endswith("Blocking") and not fn.is_suspend
        worker_only = blocking_named if blocking_named_only else (fn.is_private or blocking_named)
        if worker_only and not fn.is_composable and fn.name not in ("onCreate", "onResume", "onStart"):
            probe: List[kl.Violation] = []
            _find_blocking_calls_in_tokens(
                unit.tokens,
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
                names.add(fn.name)
    return names


def blocking_named_helpers(units: Sequence[kl.LexedKotlin], unsafe_helpers: Optional[Set[str]] = None) -> Set[str]:
    """Every non-suspend `fun xBlocking(` holding a blocking sink across `units`, for checking callers in other files."""
    names: Set[str] = set()
    for unit in units:
        owner_aliases, method_aliases = parse_imports(unit)
        names |= _worker_only_helpers(unit, owner_aliases, method_aliases, set(unsafe_helpers or set()),
                                      unit.file_label, blocking_named_only=True)
    return names


def qualified_worker_helpers(
    units: Sequence[kl.LexedKotlin], unsafe_helpers: Optional[Set[str]] = None
) -> Set[Tuple[str, str]]:
    """Object/companion `suspend fun` helpers (such as `StrainDay.read` and `WorkoutRead.read`) that hold blocking sinks
    and are dispatched off-main by callers through `RecoveryRead.of { ... }` / `withContext(Dispatchers.IO)` — checked at
    every call site across `units` so any unprotected caller outside `RecoveryRead.of` / `Dispatchers.IO` fails."""
    candidates: Set[Tuple[str, str]] = set()
    base_helpers = set(unsafe_helpers or set())
    for unit in units:
        owner_aliases, method_aliases = parse_imports(unit)
        rr_owners, rr_methods = _recovery_read_aliases(unit)
        type_spans = _enclosing_type_spans(unit.tokens)
        for fn in unit.functions:
            if fn.is_composable or not fn.is_suspend or fn.is_private:
                continue
            span = _innermost_type_span(fn.body_start, type_spans)
            if span is None or span[2] not in ("object", "companion") or not span[3]:
                continue
            probe: List[kl.Violation] = []
            _find_blocking_calls_in_tokens(
                unit.tokens,
                fn.body_start,
                fn.body_end,
                owner_aliases,
                method_aliases,
                base_helpers,
                worker_ctx=False,
                context_label=f"suspend fun {span[3]}.{fn.name}",
                file_label=unit.file_label,
                violations=probe,
                rr_owners=rr_owners,
                rr_methods=rr_methods,
            )
            if probe:
                candidates.add((span[3], fn.name))
    if not candidates:
        return set()

    protected: Set[Tuple[str, str]] = set()
    for unit in units:
        toks = unit.tokens
        n = len(toks)
        type_aliases, member_owners, wildcard_owners = _type_and_member_imports(unit)
        rr_owners, rr_methods = _recovery_read_aliases(unit)
        scopes = _goose_scopes(toks, unit.functions, rr_owners=rr_owners, rr_methods=rr_methods)
        for i, tok in enumerate(toks):
            if tok.kind != "IDENT" or i + 1 >= n or toks[i + 1].value != "(":
                continue
            if _goose_context(i, scopes) != "WORKER":
                continue
            if i >= 2 and toks[i - 1].value == "." and toks[i - 2].kind == "IDENT":
                recv = type_aliases.get(toks[i - 2].value, toks[i - 2].value)
                if recv == "Companion" and i >= 4 and toks[i - 3].value == "." and toks[i - 4].kind == "IDENT":
                    recv = type_aliases.get(toks[i - 4].value, toks[i - 4].value)
                if (recv, tok.value) in candidates:
                    protected.add((recv, tok.value))
            elif not (i > 0 and toks[i - 1].value == "fun"):
                for cand_owner in set(member_owners.get(tok.value, set())) | wildcard_owners:
                    if (cand_owner, tok.value) in candidates:
                        protected.add((cand_owner, tok.value))
    return protected


def analyze_kotlin_source(
    src: str,
    file_label: str,
    *,
    unsafe_helpers: Optional[Set[str]] = None,
    assume_ui_file: bool = False,
    lexed: Optional[kl.LexedKotlin] = None,
    qualified_unsafe_helpers: Optional[Set[Tuple[str, str]]] = None,
) -> List[kl.Violation]:
    """Analyze one Kotlin source string for main-thread/composition blocking-sink violations."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens
    owner_aliases, method_aliases = parse_imports(unit)
    type_aliases, member_owners, wildcard_owners = _type_and_member_imports(unit)
    rr_owners, rr_methods = _recovery_read_aliases(unit)
    type_spans = _enclosing_type_spans(tokens)
    qual_helpers: Set[Tuple[str, str]] = set(qualified_unsafe_helpers or set())
    helpers: Set[str] = set(unsafe_helpers or set())
    violations: List[kl.Violation] = []

    funcs = unit.functions

    # First pass: detect private non-composable helpers that contain blocking sinks.
    # They are checked at their call sites so private helpers invoked only inside
    # withContext(Dispatchers.IO) do not false-positive while Main callers fail.
    # A plain `fun xBlocking(` declares the same worker-only contract by name (it stays non-private for tests); the
    # scan also collects those across files (`blocking_named_helpers`), so a caller in another file is checked too.
    private_helper_names = _worker_only_helpers(unit, owner_aliases, method_aliases, helpers, file_label)
    helpers |= private_helper_names

    func_ranges = [(fn.body_start, fn.body_end) for fn in funcs]

    def _scan_slice(sub_start: int, sub_end: int, sub_worker: bool, sub_label: str) -> None:
        _find_blocking_calls_in_tokens(
            tokens,
            sub_start,
            sub_end,
            owner_aliases,
            method_aliases,
            helpers,
            worker_ctx=sub_worker,
            context_label=sub_label,
            file_label=file_label,
            violations=violations,
            qualified_unsafe_helpers=qual_helpers,
            type_aliases=type_aliases,
            member_owners=member_owners,
            wildcard_owners=wildcard_owners,
            type_spans=type_spans,
            rr_owners=rr_owners,
            rr_methods=rr_methods,
        )

    for fn in funcs:
        if not fn.is_composable and fn.name in private_helper_names:
            continue
        span = _innermost_type_span(fn.body_start, type_spans)
        is_qual_worker_helper = (
            not fn.is_composable
            and span is not None
            and span[2] in ("object", "companion")
            and (span[3], fn.name) in qual_helpers
        )
        if assume_ui_file or fn.is_composable or fn.is_suspend or fn.name in ("onCreate", "onResume", "onStart"):
            _scan_slice(
                fn.body_start,
                fn.body_end,
                is_qual_worker_helper,
                f"{'@Composable ' if fn.is_composable else ''}{'suspend ' if fn.is_suspend else ''}fun {fn.name}",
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
                    _scan_slice(i + 2, b_end, False, "init")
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
                    _scan_slice(i + 4, b_end, False, "property get()")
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
                _scan_slice(i + 4, expr_end, False, "property get()")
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
                            _scan_slice(j + 3, b_end, False, f"val {prop_name} by lazy")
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
                    _scan_slice(j + 1, expr_end, False, f"val {prop_name}")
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


# R6 §2.4 frozen honest-floor gate: `GooseAppState` snapshot ops (`goose.*` through `CoreRuntime.call`/`SwiftCore.call`)
# cost 0.0 ms on Android main, recomposition and scrub frames. Unlike the scoped P07 scan above, every production Kotlin
# file of every module is checked, and `goose.benchSnapshot` (the R6-02a latency bench) may only be called from tests.
GOOSE_OP_OWNERS: Set[str] = {"CoreRuntime", "SwiftCore"}
GOOSE_OP_PREFIX = "goose."
BIOHACK_OP_PREFIX = "biohack."
PURE_PK_OP_PREFIX = "pk."
PURE_PK_CALL_METHOD = "callPure"
OFF_MAIN_OP_PREFIXES: Tuple[str, ...] = (GOOSE_OP_PREFIX, BIOHACK_OP_PREFIX)
GOOSE_BENCH_OP = "goose.benchSnapshot"
_COMPOSE_MAIN_SCOPES = ("remember", "derivedStateOf", "LaunchedEffect", "produceState", "DisposableEffect", "SideEffect")

_EXPR_PREV_CONT_SYMS = frozenset({".", "?", ":", "*", "/", "%", "=", "<", ">", "&", "|", "^", ","})
_EXPR_PREV_CONT_KWS = frozenset({"else", "in", "is", "as", "return", "throw", "try"})
_EXPR_CURR_CONT_SYMS = frozenset({".", "?", "{", ":", "+", "*", "/", "%", "&", "|", "="})
_EXPR_CURR_CONT_KWS = frozenset({
    "else",
    "catch",
    "finally",
    "and",
    "or",
    "xor",
    "shl",
    "shr",
    "ushr",
    "to",
    "until",
    "downTo",
    "step",
    "in",
    "is",
    "as",
})


@dataclass(frozen=True)
class _NestedFun:
    name: str
    is_composable: bool
    is_extension: bool
    is_anon_object_member: bool
    decl_start: int
    body_start: int
    body_end: int
    scope_end: int
    enclosing_start: int
    enclosing_end: int


def _has_modifier_before_fun(tokens: Sequence[kl.Token], fun_idx: int, modifier: str) -> bool:
    """True when `modifier` appears in the declaration header immediately preceding `fun` at `fun_idx`."""
    k = fun_idx - 1
    steps = 0
    while k >= 0 and steps < 12:
        tk = tokens[k]
        if tk.kind == "SYMBOL" and tk.value in ("{", "}", ";"):
            break
        if tk.kind == "IDENT" and tk.value == modifier:
            return True
        k -= 1
        steps += 1
    return False


def _scan_expression_body_end(tokens: Sequence[kl.Token], eq_idx: int) -> int:
    """Return exclusive end token index for a Kotlin `fun ... = <expr>` starting after `=` at `eq_idx`.

    Preserves multiline fluent call chains (`.put(...)`, `?.let { ... }`, `?: ...`), trailing lambdas,
    arithmetic/boolean continuations, and `if`/`else`/`try`/`catch`/`when` branches while terminating
    cleanly before the next sibling statement or declaration.
    """
    n = len(tokens)
    start = eq_idx + 1
    idx = start
    b_depth = 0
    p_depth = 0
    s_depth = 0
    top_paren_head: Optional[str] = None
    while idx < n:
        t = tokens[idx]
        if b_depth == 0 and p_depth == 0 and s_depth == 0:
            if t.kind == "SYMBOL" and t.value in (";", "}", ")", "]", ","):
                break
            if idx > start and t.line > tokens[idx - 1].line:
                prev = tokens[idx - 1]
                prev_continues = (
                    (prev.kind == "SYMBOL" and prev.value in _EXPR_PREV_CONT_SYMS)
                    or (
                        prev.kind == "SYMBOL"
                        and prev.value in ("+", "-", "!")
                        and not (idx >= 2 and tokens[idx - 2].kind == "SYMBOL" and tokens[idx - 2].value == prev.value)
                    )
                    or (prev.kind == "IDENT" and prev.value in _EXPR_PREV_CONT_KWS)
                    or (prev.kind == "SYMBOL" and prev.value == ")" and top_paren_head in ("if", "catch", "while", "for"))
                )
                curr_continues = (
                    (t.kind == "SYMBOL" and t.value in _EXPR_CURR_CONT_SYMS)
                    or (t.kind == "IDENT" and t.value in _EXPR_CURR_CONT_KWS)
                    or (
                        t.kind == "SYMBOL"
                        and t.value == "!"
                        and idx + 1 < n
                        and tokens[idx + 1].kind == "IDENT"
                        and tokens[idx + 1].value in ("in", "is")
                    )
                )
                if not prev_continues and not curr_continues:
                    break
        if t.kind == "SYMBOL":
            if t.value == "{":
                b_depth += 1
            elif t.value == "}":
                b_depth = max(0, b_depth - 1)
            elif t.value == "(":
                if b_depth == 0 and p_depth == 0 and s_depth == 0:
                    prev_kw = tokens[idx - 1] if idx > start else None
                    top_paren_head = prev_kw.value if (prev_kw is not None and prev_kw.kind == "IDENT") else None
                p_depth += 1
            elif t.value == ")":
                p_depth = max(0, p_depth - 1)
            elif t.value == "[":
                s_depth += 1
            elif t.value == "]":
                s_depth = max(0, s_depth - 1)
        idx += 1
    return idx


def _brace_spans(tokens: Sequence[kl.Token]) -> List[Tuple[int, int]]:
    """All `(open_idx + 1, close_idx)` `{ ... }` blocks sorted smallest-first for lexical scope lookup."""
    stack: List[int] = []
    spans: List[Tuple[int, int]] = []
    for idx, tok in enumerate(tokens):
        if tok.kind == "SYMBOL":
            if tok.value == "{":
                stack.append(idx)
            elif tok.value == "}" and stack:
                spans.append((stack.pop() + 1, idx))
    spans.sort(key=lambda s: s[1] - s[0])
    return spans


def _extract_nested_funs(
    tokens: Sequence[kl.Token],
    functions: Sequence[kl.FunctionDecl],
    type_spans: Optional[Sequence[Tuple[int, int, str, str]]] = None,
) -> List[_NestedFun]:
    """Extract nested/local `fun` declarations skipped when `kl.extract_functions` advances past outer function bodies."""
    known_fn_starts = {fn.body_start for fn in functions}
    brace_spans = _brace_spans(tokens)
    eff_type_spans = list(type_spans) if type_spans is not None else _enclosing_type_spans(tokens)
    nested: List[_NestedFun] = []
    n = len(tokens)
    for i, tok in enumerate(tokens):
        if not (tok.kind == "IDENT" and tok.value == "fun"):
            continue
        nested_comp = _has_modifier_before_fun(tokens, i, "Composable")
        j = i + 1
        if j < n and tokens[j].kind == "SYMBOL" and tokens[j].value == "<":
            j = kl.match_balanced(tokens, j, "<", ">") + 1
        name_start = j
        name = ""
        while j < n and not (tokens[j].kind == "SYMBOL" and tokens[j].value == "("):
            if tokens[j].kind == "SYMBOL" and tokens[j].value in ("{", "}", "=", ";"):
                break
            if tokens[j].kind == "IDENT":
                name = tokens[j].value
            j += 1
        if not (j < n and tokens[j].kind == "SYMBOL" and tokens[j].value == "("):
            continue
        is_extension = any(tokens[m].kind == "SYMBOL" and tokens[m].value == "." for m in range(name_start, j))
        p_end = kl.match_balanced(tokens, j, "(", ")")
        k = p_end + 1
        while k < n and not (tokens[k].kind == "SYMBOL" and tokens[k].value in ("{", "=")):
            if tokens[k].kind == "SYMBOL" and tokens[k].value == ";":
                break
            if tokens[k].kind == "IDENT" and tokens[k].value in ("fun", "val", "var", "class", "object", "interface"):
                break
            k += 1
        if k < n and tokens[k].kind == "SYMBOL" and tokens[k].value == "{":
            b_end = kl.match_balanced(tokens, k, "{", "}")
            body_start, body_end, scope_end = k + 1, b_end, b_end
        elif k < n and tokens[k].kind == "SYMBOL" and tokens[k].value == "=":
            expr_end = _scan_expression_body_end(tokens, k)
            if expr_end <= k + 1:
                continue
            body_start, body_end, scope_end = k + 1, expr_end, expr_end - 1
        else:
            continue
        if body_start in known_fn_starts:
            continue
        inner_type = _innermost_type_span(i, eff_type_spans)
        is_anon_member = inner_type is not None and inner_type[2] == "anon_object"
        enc_start, enc_end = 0, max(0, n - 1)
        for b_start, b_end in brace_spans:
            if b_start <= i < b_end:
                enc_start, enc_end = b_start, b_end
                break
        nested.append(
            _NestedFun(
                name=name,
                is_composable=nested_comp,
                is_extension=is_extension,
                is_anon_object_member=is_anon_member,
                decl_start=i,
                body_start=body_start,
                body_end=body_end,
                scope_end=scope_end,
                enclosing_start=enc_start,
                enclosing_end=enc_end,
            )
        )
    return nested


def _bounded_fn_end(tokens: Sequence[kl.Token], fn: kl.FunctionDecl) -> Tuple[int, int]:
    """Return `(exclusive_body_end, inclusive_scope_end)` for `fn`, bounding expression bodies via `_scan_expression_body_end`."""
    if fn.body_start > 0 and tokens[fn.body_start - 1].kind == "SYMBOL" and tokens[fn.body_start - 1].value == "=":
        expr_end = _scan_expression_body_end(tokens, fn.body_start - 1)
        if expr_end > fn.body_start:
            return expr_end, expr_end - 1
    return fn.body_end, fn.body_end


def _goose_scopes(
    tokens: Sequence[kl.Token],
    functions: Sequence[kl.FunctionDecl],
    *,
    rr_owners: Optional[Set[str]] = None,
    rr_methods: Optional[Set[str]] = None,
    nested_funs: Optional[Sequence[_NestedFun]] = None,
) -> List[Tuple[int, int, str]]:
    """(start, end, kind) spans; kind is MAIN, WORKER, INHERIT (dispatcher not named), COMPOSABLE or FUN."""
    eff_rr_owners = rr_owners if rr_owners is not None else {"RecoveryRead"}
    eff_rr_methods = rr_methods if rr_methods is not None else set()
    eff_nested = list(nested_funs) if nested_funs is not None else _extract_nested_funs(tokens, functions)
    scopes: List[Tuple[int, int, str]] = []
    for fn in functions:
        _, scope_end = _bounded_fn_end(tokens, fn)
        scopes.append((fn.body_start, scope_end, "COMPOSABLE" if fn.is_composable else "FUN"))
    for nf in eff_nested:
        scopes.append((nf.body_start, nf.scope_end, "COMPOSABLE" if nf.is_composable else "FUN"))
    n = len(tokens)
    for i, tok in enumerate(tokens):
        if tok.kind != "IDENT":
            continue
        if tok.value == "fun":
            continue
        rr_match = _match_recovery_read_of_block(tokens, i, n, eff_rr_owners, eff_rr_methods)
        if rr_match is not None:
            scopes.append((rr_match[0], rr_match[1], "WORKER"))
            continue
        if tok.value in ("withContext", "launch", "async", "Thread") + _COMPOSE_MAIN_SCOPES:
            j = i + 1
            paren_text = ""
            if j < n and tokens[j].kind == "SYMBOL" and tokens[j].value == "(":
                p_end = kl.match_balanced(tokens, j, "(", ")")
                paren_text = kl.tokens_text(tokens, j + 1, p_end)
                if tok.value == "Thread":
                    scopes.append((j + 1, p_end, "WORKER"))
                    continue
                j = p_end + 1
            if not (j < n and tokens[j].kind == "SYMBOL" and tokens[j].value == "{"):
                continue
            b_end = kl.match_balanced(tokens, j, "{", "}")
            io_receiver = (
                i >= 2
                and tokens[i - 1].value == "."
                and re.search(r"(?:io|worker|bg|background)scope", tokens[i - 2].value, re.IGNORECASE) is not None
            )
            if tok.value in _COMPOSE_MAIN_SCOPES or MAIN_DISPATCHER_RE.search(paren_text):
                kind = "MAIN"
            elif (tok.value == "Thread" or WORKER_DISPATCHER_RE.search(paren_text)
                  or (io_receiver and tok.value in ("launch", "async"))):
                kind = "WORKER"
            elif tok.value == "launch":
                kind = "MAIN"  # a plain `launch { }` on a UI/viewModel scope runs on Main, as in the scan above
            else:
                kind = "INHERIT"
            scopes.append((j + 1, b_end, kind))
    return scopes


def _goose_context(idx: int, scopes: Sequence[Tuple[int, int, str]]) -> Optional[str]:
    """The innermost deciding scope around token `idx`: MAIN/COMPOSABLE (on main), WORKER, FUN, or None (top level)."""
    for start, end, kind in sorted((s for s in scopes if s[0] <= idx <= s[1]), key=lambda s: s[1] - s[0]):
        if kind != "INHERIT":
            return kind
    return None


class _GooseFile:
    """Per-file facts the `goose.*` checks share: import aliases, dispatcher scopes, `goose.*` string constants, and the
    same-file call wrappers (`private fun call(op, args) = CoreRuntime.call(op, args)`, the core façade idiom)."""

    def __init__(self, unit: kl.LexedKotlin, consts: Optional[Dict[str, str]] = None) -> None:
        self.unit = unit
        self.owner_aliases, _ = parse_imports(unit)
        self.type_aliases, self.member_owners, self.wildcard_owners = _type_and_member_imports(unit)
        self.rr_owners, self.rr_methods = _recovery_read_aliases(unit)
        self.type_spans = _enclosing_type_spans(unit.tokens)
        self.nested_funs: List[_NestedFun] = _extract_nested_funs(unit.tokens, unit.functions, self.type_spans)
        self.local_funs: List[_NestedFun] = [nf for nf in self.nested_funs if not nf.is_anon_object_member and nf.name]
        self.scopes = _goose_scopes(
            unit.tokens,
            unit.functions,
            rr_owners=self.rr_owners,
            rr_methods=self.rr_methods,
            nested_funs=self.nested_funs,
        )
        local_goose_consts = goose_op_constants(unit)
        local_all_consts = _all_string_constants(unit)
        self.consts: Dict[str, str] = dict(consts or {})
        self.consts.update(local_goose_consts)
        for local_name, local_val in local_all_consts.items():
            if not local_val.startswith(OFF_MAIN_OP_PREFIXES):
                self.consts.pop(local_name, None)
        self.all_consts: Dict[str, str] = dict(self.consts)
        self.all_consts.update(local_all_consts)
        self.wrappers: Set[str] = self._call_wrappers()
        self.pure_wrappers: Set[str] = self._pure_call_wrappers()

    def _params(self, fn: kl.FunctionDecl) -> Set[str]:
        """Parameter names of `fn`: the identifiers followed by `:` at depth 1 of its `fun name(...)` list."""
        toks = self.unit.tokens
        k = fn.body_start - 1
        while k >= 0 and not (toks[k].kind == "IDENT" and toks[k].value == "fun"):
            k -= 1
        while k < fn.body_start and toks[k].value != "(":
            k += 1
        if k >= fn.body_start:
            return set()
        end = kl.match_balanced(toks, k, "(", ")")
        names: Set[str] = set()
        depth = 0
        for j in range(k, end):
            v = toks[j].value
            if toks[j].kind == "SYMBOL" and v in "(<[{":
                depth += 1
            elif toks[j].kind == "SYMBOL" and v in ")>]}":
                depth -= 1
            elif depth == 1 and toks[j].kind == "IDENT" and j + 1 < end and toks[j + 1].value == ":":
                names.add(v)
        return names

    def _call_wrappers(self) -> Set[str]:
        """Functions that forward one of their parameters as the op of `CoreRuntime/SwiftCore.call` with no dispatcher
        boundary of their own; a call `wrapper("goose.…", …)` is then a goose op. Excludes `callPure`, which enforces
        the pure `pk.*` prefix directly (ADR-002)."""
        toks = self.unit.tokens
        wrappers: Set[str] = set()
        for fn in self.unit.functions:
            if fn.name == PURE_PK_CALL_METHOD:
                continue
            params = self._params(fn)
            if not params:
                continue
            for i in range(fn.body_start, fn.body_end):
                if (self._owner_call_paren(i) is not None and toks[i + 4].kind == "IDENT" and toks[i + 4].value in params
                        and _goose_context(i, self.scopes) == "FUN"):
                    wrappers.add(fn.name)
                    break
        return wrappers

    def _pure_call_wrappers(self) -> Set[str]:
        """Functions that forward one of their parameters as the op of `CoreRuntime.callPure` (`CorePk.ask`)."""
        toks = self.unit.tokens
        wrappers: Set[str] = set()
        for fn in self.unit.functions:
            params = self._params(fn)
            if not params:
                continue
            for i in range(fn.body_start, fn.body_end):
                if (self._owner_call_pure_paren(i) is not None and toks[i + 4].kind == "IDENT"
                        and toks[i + 4].value in params):
                    wrappers.add(fn.name)
                    break
        return wrappers

    def _owner_call_paren(self, i: int) -> Optional[int]:
        """Index of `(` when `Owner.call(` starts at token `i`."""
        toks = self.unit.tokens
        if (i + 4 < len(toks) and toks[i].kind == "IDENT" and self.owner_aliases.get(toks[i].value) in GOOSE_OP_OWNERS
                and toks[i + 1].value == "." and toks[i + 2].value == "call" and toks[i + 3].value == "("):
            return i + 3
        return None

    def _owner_call_pure_paren(self, i: int) -> Optional[int]:
        """Index of `(` when `CoreRuntime.callPure(` starts at token `i`."""
        toks = self.unit.tokens
        if (i + 4 < len(toks) and toks[i].kind == "IDENT" and self.owner_aliases.get(toks[i].value) == "CoreRuntime"
                and toks[i + 1].value == "." and toks[i + 2].value == PURE_PK_CALL_METHOD and toks[i + 3].value == "("):
            return i + 3
        return None

    def _first_arg_op(self, paren: int) -> Optional[str]:
        """The `goose.*` op passed as the first argument after `paren`: a literal or a known constant (`OP`, `Ops.OP`)."""
        unit, toks = self.unit, self.unit.tokens
        j = paren + 1
        if j >= len(toks):
            return None
        if toks[j].kind == "STRING":
            literal = unit.string_literal_at(j)
            if literal is None:  # interpolated: judge by the raw source line
                line = unit.source.splitlines()[toks[j].line - 1] if toks[j].line - 1 < unit.line_count else ""
                for prefix in OFF_MAIN_OP_PREFIXES:
                    if '"' + prefix in line:
                        return prefix + "<interpolated>"
                return None
            return literal if literal.startswith(OFF_MAIN_OP_PREFIXES) else None
        last = None
        while j < len(toks) and toks[j].kind == "IDENT":
            last = toks[j].value
            if j + 1 < len(toks) and toks[j + 1].value == ".":
                j += 2
                continue
            j += 1
            break
        if last is None or j >= len(toks) or toks[j].value not in (",", ")"):
            return None
        return self.consts.get(last)

    def _any_first_arg_op(self, paren: int) -> Optional[str]:
        """Any static op string literal or constant passed as the first argument after `paren`, else None."""
        unit, toks = self.unit, self.unit.tokens
        j = paren + 1
        if j >= len(toks):
            return None
        if toks[j].kind == "STRING":
            return unit.string_literal_at(j)
        last = None
        while j < len(toks) and toks[j].kind == "IDENT":
            last = toks[j].value
            if j + 1 < len(toks) and toks[j + 1].value == ".":
                j += 2
                continue
            j += 1
            break
        if last is None or j >= len(toks) or toks[j].value not in (",", ")"):
            return None
        return self.all_consts.get(last)

    def invalid_pure_call_at(self, i: int) -> Optional[Tuple[str, str]]:
        """`(op, sink)` when `CoreRuntime.callPure` (or a same-file wrapper) is called with a non-`pk.*` op;
        `None` for pure `pk.*` arithmetic ops, which ADR-002 explicitly permits on main."""
        toks = self.unit.tokens
        if toks[i].kind != "IDENT":
            return None
        paren = self._owner_call_pure_paren(i)
        if paren is not None:
            op = self._any_first_arg_op(paren)
            if op is not None and not op.startswith(PURE_PK_OP_PREFIX):
                return (op, f"{self.owner_aliases[toks[i].value]}.{PURE_PK_CALL_METHOD}(\"{op}\")")
            return None
        if (toks[i].value in self.pure_wrappers and i + 1 < len(toks) and toks[i + 1].value == "("
                and not (i > 0 and (toks[i - 1].value == "." or toks[i - 1].value == "fun"))):
            op = self._any_first_arg_op(i + 1)
            if op is not None and not op.startswith(PURE_PK_OP_PREFIX):
                return (op, f"{toks[i].value}(\"{op}\")")
        return None

    def pk_blocking_call_at(self, i: int) -> Optional[Tuple[str, str]]:
        """`(op, sink)` when a `pk.*` op is routed through blocking `Owner.call` instead of `CoreRuntime.callPure`."""
        toks = self.unit.tokens
        if toks[i].kind != "IDENT":
            return None
        paren = self._owner_call_paren(i)
        if paren is not None:
            op = self._any_first_arg_op(paren)
            if op is not None and op.startswith(PURE_PK_OP_PREFIX):
                return (op, f"{self.owner_aliases[toks[i].value]}.call(\"{op}\")")
        return None

    def op_at(self, i: int) -> Optional[Tuple[str, str]]:
        """`(op, sink)` when token `i` starts `Owner.call(<goose op>` or `wrapper(<goose op>`, else None."""
        toks = self.unit.tokens
        if toks[i].kind != "IDENT":
            return None
        paren = self._owner_call_paren(i)
        if paren is not None:
            op = self._first_arg_op(paren)
            return (op, f"{self.owner_aliases[toks[i].value]}.call(\"{op}\")") if op else None
        if (toks[i].value in self.wrappers and i + 1 < len(toks) and toks[i + 1].value == "("
                and not (i > 0 and (toks[i - 1].value == "." or toks[i - 1].value == "fun"))):
            op = self._first_arg_op(i + 1)
            return (op, f"{toks[i].value}(\"{op}\")") if op else None
        return None

    def helper_key_for_fn(self, fn: kl.FunctionDecl) -> Optional[str]:
        """Scoped helper identifier preventing unrelated same-named methods from colliding across objects/classes:
        - top-level `fun f()` -> `'f'` (or `'*#f'` for extension `fun Receiver.f()`)
        - `object Owner` / `class Owner { companion object }` -> `'Owner.f'`
        - `class Owner { fun f() }` -> `'Owner#f'`
        - anonymous `object : Trait { override fun f() }` -> `None` (callback implementation, not a static callable)."""
        span = _innermost_type_span(fn.body_start, self.type_spans)
        if span is not None:
            _, _, kind, owner = span
            if kind == "anon_object" or not owner:
                return None
            if kind in ("object", "companion"):
                return f"{owner}.{fn.name}"
            if kind == "class":
                return f"{owner}#{fn.name}"
        toks = self.unit.tokens
        k = fn.body_start - 1
        while k >= 0 and not (toks[k].kind == "IDENT" and toks[k].value == "fun"):
            k -= 1
        j = k + 1
        if j < fn.body_start and toks[j].kind == "SYMBOL" and toks[j].value == "<":
            j = kl.match_balanced(toks, j, "<", ">") + 1
        while j < fn.body_start and not (toks[j].kind == "SYMBOL" and toks[j].value == "("):
            if toks[j].kind == "SYMBOL" and toks[j].value == ".":
                return f"*#{fn.name}"
            j += 1
        return fn.name

    def _is_package_prefix_before_dot(self, dot_idx: int) -> bool:
        """True when tokens preceding `dot_idx` form a lowercase package chain like `com.noop.core.`."""
        toks = self.unit.tokens
        j = dot_idx - 1
        segs: List[str] = []
        while j >= 0 and toks[j].kind == "IDENT":
            segs.append(toks[j].value)
            if j >= 2 and toks[j - 1].kind == "SYMBOL" and toks[j - 1].value == ".":
                j -= 2
                continue
            break
        return len(segs) >= 2 and all(s[:1].islower() for s in segs) and segs[-1] in ("com", "org", "java", "kotlin")

    def calls_helper(self, i: int, helpers: Set[str]) -> bool:
        toks = self.unit.tokens
        if not (
            toks[i].kind == "IDENT"
            and i + 1 < len(toks)
            and toks[i + 1].value == "("
            and not (i > 0 and toks[i - 1].kind == "IDENT" and toks[i - 1].value == "fun")
        ):
            return False
        fn_name = toks[i].value
        if i >= 2 and toks[i - 1].kind == "SYMBOL" and toks[i - 1].value == ".":
            recv = toks[i - 2].value if toks[i - 2].kind == "IDENT" else ""
            canon_recv = self.type_aliases.get(recv, recv)
            if canon_recv == "Companion" and i >= 4 and toks[i - 3].value == "." and toks[i - 4].kind == "IDENT":
                outer = toks[i - 4].value
                canon_recv = self.type_aliases.get(outer, outer)
            if canon_recv and f"{canon_recv}.{fn_name}" in helpers:
                return True
            if self._is_package_prefix_before_dot(i - 1) and fn_name in helpers:
                return True
            if f"*#{fn_name}" in helpers:
                return True
            # Instance helper `ClassName#fn`: matches instance receiver (`journal.kotlinSide`, `this.enterKotlinSide`),
            # never a different `UpperCamelCase` singleton/class (`BiohackAdmission.validate`).
            if not recv[:1].isupper() or recv == "this":
                suffix = f"#{fn_name}"
                if any(h.endswith(suffix) for h in helpers):
                    return True
            elif f"{canon_recv}#{fn_name}" in helpers:
                return True
            return False

        if fn_name in helpers:
            return True
        enclosing_owners: List[Tuple[str, str]] = [
            (s_kind, s_owner) for s_start, s_end, s_kind, s_owner in self.type_spans if s_start <= i <= s_end and s_owner
        ]
        for s_kind, s_owner in enclosing_owners:
            if s_kind in ("object", "companion") and f"{s_owner}.{fn_name}" in helpers:
                return True
            if s_kind == "class" and (f"{s_owner}#{fn_name}" in helpers or f"{s_owner}.{fn_name}" in helpers):
                return True
        for imp_owner in set(self.member_owners.get(fn_name, set())) | self.wildcard_owners:
            if f"{imp_owner}.{fn_name}" in helpers:
                return True
        return False

    def is_in_strictly_nested_fun(self, idx: int, parent_body_start: int, parent_body_end: int) -> bool:
        """True when token `idx` lies inside a nested `fun` declaration strictly enclosed by `[parent_body_start, parent_body_end]`."""
        for nf in self.nested_funs:
            if nf.body_start == parent_body_start:
                continue
            if parent_body_start <= nf.decl_start and nf.scope_end <= parent_body_end:
                if nf.decl_start <= idx <= nf.scope_end:
                    return True
        return False

    def calls_local_helper(self, i: int, unsafe_locals: Set[int], *, exclude_idx: Optional[int] = None) -> bool:
        """True when token `i` invokes one of `self.local_funs` indexed by `unsafe_locals` within its lexical block."""
        if not unsafe_locals:
            return False
        toks = self.unit.tokens
        if not (
            toks[i].kind == "IDENT"
            and i + 1 < len(toks)
            and toks[i + 1].value == "("
            and not (i > 0 and toks[i - 1].kind == "IDENT" and toks[i - 1].value == "fun")
        ):
            return False
        fn_name = toks[i].value
        has_dot = i > 0 and toks[i - 1].kind == "SYMBOL" and toks[i - 1].value == "."
        for idx in unsafe_locals:
            if idx == exclude_idx:
                continue
            lf = self.local_funs[idx]
            if lf.name != fn_name:
                continue
            if not (lf.enclosing_start <= i <= lf.enclosing_end):
                continue
            if lf.decl_start <= i < lf.body_start:
                continue
            if has_dot and not lf.is_extension:
                continue
            return True
        return False

    def local_op_helpers(self, known_helpers: Set[str]) -> Set[int]:
        """Indices into `self.local_funs` for non-composable local `fun`s that execute an unprotected goose/biohack op."""
        if not self.local_funs:
            return set()
        unsafe: Set[int] = set()
        while True:
            added = False
            for idx, lf in enumerate(self.local_funs):
                if idx in unsafe or lf.is_composable:
                    continue
                for i in range(lf.body_start, lf.body_end):
                    if self.is_in_strictly_nested_fun(i, lf.body_start, lf.body_end):
                        continue
                    if _goose_context(i, self.scopes) != "FUN":
                        continue
                    if (
                        self.op_at(i) is not None
                        or self.calls_helper(i, known_helpers)
                        or self.calls_local_helper(i, unsafe, exclude_idx=idx)
                    ):
                        unsafe.add(idx)
                        added = True
                        break
            if not added:
                return unsafe


def _all_string_constants(unit: kl.LexedKotlin) -> Dict[str, str]:
    """Every `[private] [const] val NAME[: String] = "…"` literal in `unit`, used to verify `callPure` arguments."""
    toks = unit.tokens
    out: Dict[str, str] = {}
    for i in range(len(toks) - 3):
        if not (toks[i].kind == "IDENT" and toks[i].value == "val" and toks[i + 1].kind == "IDENT"):
            continue
        j = i + 2
        if toks[j].value == ":" and j + 1 < len(toks) and toks[j + 1].kind == "IDENT":
            j += 2
        if j + 1 < len(toks) and toks[j].value == "=" and toks[j + 1].kind == "STRING":
            literal = unit.string_literal_at(j + 1)
            if literal is not None:
                out[toks[i + 1].value] = literal
    return out


def goose_op_constants(unit: kl.LexedKotlin) -> Dict[str, str]:
    """`[private] [const] val NAME[: String] = "goose.…"` in this file, by name."""
    toks = unit.tokens
    out: Dict[str, str] = {}
    for i in range(len(toks) - 3):
        if not (toks[i].kind == "IDENT" and toks[i].value == "val" and toks[i + 1].kind == "IDENT"):
            continue
        j = i + 2
        if toks[j].value == ":" and j + 1 < len(toks) and toks[j + 1].kind == "IDENT":
            j += 2
        if j + 1 < len(toks) and toks[j].value == "=" and toks[j + 1].kind == "STRING":
            literal = unit.string_literal_at(j + 1)
            if literal is not None and literal.startswith(OFF_MAIN_OP_PREFIXES):
                out[toks[i + 1].value] = literal
    return out


def goose_op_helpers(
    unit: kl.LexedKotlin, known: Optional[Set[str]] = None, *, consts: Optional[Dict[str, str]] = None
) -> Set[str]:
    """Non-composable functions (suspend ones included) that, with no dispatcher boundary of their own, call a `goose.*`
    op (literal, constant or through a same-file wrapper) or a `known` helper: their callers are checked instead. Feed the
    result back as `known` until it stops growing to follow helper chains (`a() -> b() -> CoreRuntime.call("goose…")`)."""
    gf = _GooseFile(unit, consts)
    known = set(known or set())
    unsafe_locals = gf.local_op_helpers(known)
    names: Set[str] = set()
    for fn in unit.functions:
        if fn.is_composable or fn.name in gf.pure_wrappers:
            continue
        key = gf.helper_key_for_fn(fn)
        if key is None:
            continue
        self_keys = {fn.name, key}
        fn_end, _ = _bounded_fn_end(unit.tokens, fn)
        for i in range(fn.body_start, fn_end):
            if gf.is_in_strictly_nested_fun(i, fn.body_start, fn_end):
                continue
            if (
                (gf.op_at(i) or gf.calls_helper(i, known - self_keys) or gf.calls_local_helper(i, unsafe_locals))
                and _goose_context(i, gf.scopes) == "FUN"
            ):
                names.add(key)
                break
    return names


def _helper_search_terms(helpers: Set[str]) -> Set[str]:
    """Identifier tokens another file must mention to reference any helper in `helpers`."""
    terms: Set[str] = set()
    for h in helpers:
        if "." in h:
            owner, _ = h.split(".", 1)
            if owner:
                terms.add(owner)
        elif "#" in h:
            _, meth = h.split("#", 1)
            if meth:
                terms.add(meth)
        else:
            terms.add(h)
    return terms


def _helper_closure(units: Sequence[kl.LexedKotlin], seed: Set[str], consts: Dict[str, str]) -> Set[str]:
    helpers = set(seed)
    while True:
        grown = set(helpers)
        for unit in units:
            grown |= goose_op_helpers(unit, helpers, consts=consts)
        if grown == helpers:
            return helpers
        helpers = grown


def analyze_goose_ops(
    src: str,
    file_label: str,
    *,
    helpers: Optional[Set[str]] = None,
    consts: Optional[Dict[str, str]] = None,
    production: bool = True,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Flag `goose.*` ops (or a helper holding one, same-file helpers found here) reachable from a @Composable or a
    Dispatchers.Main/compose scope, and, in production sources, any reference to the test-only `goose.benchSnapshot` op."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens
    gf = _GooseFile(unit, consts)
    helper_names = _helper_closure([unit], set(helpers or set()), gf.consts)
    unsafe_locals = gf.local_op_helpers(helper_names)
    violations: List[kl.Violation] = []
    if production:
        for idx, value in zip(unit.string_literal_indices, unit.string_literal_values):
            if value == GOOSE_BENCH_OP:
                violations.append(kl.Violation(
                    file=file_label, line=tokens[idx].line, code="GOOSE_BENCH_OP_IN_PRODUCTION", sink=GOOSE_BENCH_OP,
                    context="src/main", message=f"{GOOSE_BENCH_OP} is a latency bench: call it only from androidTest/"))
    for i, tok in enumerate(tokens):
        if tok.kind != "IDENT":
            continue
        bad_pure = gf.invalid_pure_call_at(i)
        if bad_pure is not None:
            violations.append(kl.Violation(
                file=file_label, line=tok.line, code="NON_PURE_OP_IN_CALL_PURE",
                sink=bad_pure[1], context="CoreRuntime.callPure",
                message=f"{bad_pure[1]} is not a pure `{PURE_PK_OP_PREFIX}*` op: callPure admits only pure PK arithmetic"))
            continue
        pk_via_call = gf.pk_blocking_call_at(i)
        if pk_via_call is not None and _goose_context(i, gf.scopes) in ("MAIN", "COMPOSABLE"):
            violations.append(kl.Violation(
                file=file_label, line=tok.line, code="PK_OP_VIA_BLOCKING_CALL_ON_MAIN",
                sink=pk_via_call[1], context="Dispatchers.Main/compose scope",
                message=f"Pure `{PURE_PK_OP_PREFIX}*` op {pk_via_call[1]} on main must use CoreRuntime.callPure, not blocking call"))
            continue
        found = gf.op_at(i)
        if found is None and not gf.calls_helper(i, helper_names) and not gf.calls_local_helper(i, unsafe_locals):
            continue
        context = _goose_context(i, gf.scopes)
        if context not in ("MAIN", "COMPOSABLE"):
            continue
        sink = found[1] if found else f"{tok.value}()"
        is_biohack = found is not None and found[0].startswith(BIOHACK_OP_PREFIX)
        code = (
            ("BIOHACK_OP_ON_MAIN" if is_biohack else "GOOSE_OP_ON_MAIN")
            if found
            else "TRANSITIVE_GOOSE_OP_ON_MAIN"
        )
        violations.append(kl.Violation(
            file=file_label, line=tok.line, code=code,
            sink=sink, context="@Composable" if context == "COMPOSABLE" else "Dispatchers.Main/compose scope",
            message=(f"Native core op {sink} reachable on main/composition without an IO/Default boundary "
                     f"(R6 §2.4 / v0.3 P07: 0.0 ms JNI on main)")))
    return violations


def scan_goose_ops(
    android_root: Path,
    *,
    repo_root: Path = REPO_ROOT,
    cache: Optional[kl.KotlinFileCache] = None,
    extra_units: Sequence[kl.LexedKotlin] = (),
) -> Tuple[List[str], List[kl.Violation]]:
    """Every `*/src/main/**/*.kt` under `android_root` that names a `goose.` op, plus every production file that names
    one of their `goose.*` constants or op-holding helpers (followed to a fixpoint), plus `extra_units` (the P07 UI files)."""
    file_cache = cache if cache is not None else kl.KotlinFileCache()
    texts: Dict[Path, str] = {}
    for path in sorted(android_root.glob("*/src/main/**/*.kt")):
        try:
            texts[path] = path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError):
            continue

    def rel_of(path: Path) -> str:
        resolved, base = path.resolve(), repo_root.resolve()
        return str(resolved.relative_to(base)) if resolved.is_relative_to(base) else str(path)

    units: Dict[str, kl.LexedKotlin] = {}
    pure_units: Dict[str, kl.LexedKotlin] = {}
    for path, text in texts.items():
        has_off_main = any('"' + prefix in text for prefix in OFF_MAIN_OP_PREFIXES)
        if has_off_main:
            units[rel_of(path)] = file_cache.get(path, rel_of(path))
        elif PURE_PK_CALL_METHOD in text:
            pure_units[rel_of(path)] = file_cache.get(path, rel_of(path))
    consts: Dict[str, str] = {}
    for unit in units.values():
        consts.update(goose_op_constants(unit))
    helpers: Set[str] = set()
    while True:
        helpers = _helper_closure(list(units.values()), helpers, consts)
        names = set(consts) | _helper_search_terms(helpers)
        if not names:
            break
        name_re = re.compile(r"\b(?:" + "|".join(sorted(map(re.escape, names))) + r")\b")
        added = False
        for path, text in texts.items():
            rel = rel_of(path)
            if rel not in units and rel not in pure_units and name_re.search(text):
                units[rel] = file_cache.get(path, rel)
                added = True
        if not added:
            break
    for rel, unit in pure_units.items():
        units.setdefault(rel, unit)
    for unit in extra_units:
        units.setdefault(unit.file_label, unit)
    violations: List[kl.Violation] = []
    for rel, unit in units.items():
        violations.extend(analyze_goose_ops(unit.source, rel, helpers=helpers, consts=consts, lexed=unit))
    return sorted(units), violations


def scan_p07_targets(
    kotlin_root: Path,
    *,
    repo_root: Path = REPO_ROOT,
    cache: Optional[kl.KotlinFileCache] = None,
    android_root: Optional[Path] = None,
) -> Dict[str, object]:
    """Scan production repository, NoopApplication, ViewModel, MainActivity, AutomationsScreen, and the Goose, Strain,
    Twin and Device UI; plus every production module for `goose.*` ops on main (`scan_goose_ops`)."""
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
        *sorted((kotlin_root / "ui").glob("AppViewModel*.kt")),
        kotlin_root / "ui" / "AutomationsScreen.kt",
    ]
    for ui_dir in ("goose", "strain", "twin", "device"):
        ui_targets.extend(sorted((kotlin_root / "ui" / ui_dir).rglob("*.kt")))

    all_violations: List[kl.Violation] = list(repo_violations)
    scanned_files: List[str] = [repo_rel]

    ui_units = [(str(t.relative_to(repo_root)), t) for t in ui_targets if t.is_file()]
    lexed_units = {rel: file_cache.get(t, rel) for rel, t in ui_units}
    ui_helpers = set(unsafe_helpers) | blocking_named_helpers(list(lexed_units.values()), unsafe_helpers)
    qual_ui_helpers = qualified_worker_helpers(list(lexed_units.values()), ui_helpers)

    for rel, _ in ui_units:
        scanned_files.append(rel)
        lexed = lexed_units[rel]
        all_violations.extend(
            analyze_kotlin_source(
                lexed.source,
                rel,
                unsafe_helpers=ui_helpers,
                assume_ui_file=True,
                lexed=lexed,
                qualified_unsafe_helpers=qual_ui_helpers,
            )
        )

    goose_root = android_root if android_root is not None else repo_root / "noop-android" / "android"
    goose_files, goose_violations = scan_goose_ops(goose_root, repo_root=repo_root, cache=file_cache,
                                                   extra_units=list(lexed_units.values()))
    all_violations.extend(goose_violations)

    # Separate pure JNI_CPU reports from blocking JNI_DB violations (per Codex P07)
    blocking_db = [
        v
        for v in all_violations
        if not (v.code == "MAIN_THREAD_BLOCKING_SINK" and BLOCKING_SINKS.get(tuple(v.sink.split("."))) == "JNI_CPU")
    ]
    cpu_jni = [v for v in all_violations if v not in blocking_db]

    return {
        "scanned_files": scanned_files,
        "goose_op_scanned_files": goose_files,
        "unsafe_repository_helpers": sorted(unsafe_helpers),
        "blocking_db_violation_count": len(blocking_db),
        "cpu_jni_advisory_count": len(cpu_jni),
        "blocking_db_violations": [v.to_dict() for v in blocking_db],
        "cpu_jni_advisories": [v.to_dict() for v in cpu_jni],
        "status": "PASS" if not blocking_db else "FAIL",
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="W6.2 P07 main-thread & composition blocking-sink guard")
    parser.add_argument("--json", action="store_true", help="Emit machine-readable JSON")
    parser.add_argument("--repo-root", type=Path, default=None, help="Repository root")
    args = parser.parse_args(argv)

    eff_repo_root = (args.repo_root or REPO_ROOT).resolve()
    eff_android_root = eff_repo_root / "noop-android" / "android"
    eff_kotlin_root = eff_android_root / "app" / "src" / "main" / "java" / "com" / "noop"
    report = scan_p07_targets(eff_kotlin_root, repo_root=eff_repo_root, android_root=eff_android_root)
    if args.json:
        print(json.dumps(report, indent=2, sort_keys=True))
    else:
        print(
            f"W6.2 P07 Main-Thread Guard: {report['status']} "
            f"(scanned={len(report['scanned_files'])} p07 / {len(report['goose_op_scanned_files'])} op files, "
            f"blocking_db_violations={report['blocking_db_violation_count']}, "
            f"cpu_jni_advisories={report['cpu_jni_advisory_count']})"
        )
        for v in report["blocking_db_violations"]:
            print(f"  FAIL {v['file']}:{v['line']} [{v['code']}] {v['sink']} — {v['message']}")
    return 0 if report["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
