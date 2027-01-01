#!/usr/bin/env python3
"""RC-H4 BLE & Android architecture static guard (Kotlin-lexer-backed).

Enforces:
  - `BLE_FACADE_SIZE` & `BLE_FACADE_STATE`: frozen `WhoopBleClient.kt` ceiling (<= 376 lines)
    and stateless delegating facade invariant.
  - `BLE_GRAPH` & `BLE_VISIBILITY`: exact Gradle project DAG (strict acyclicity),
    banned `api(project(...))` / friend-paths / cross-project `srcDirs`, compiler-enforced
    `internal` implementations, reviewed public API allowlist, and component-free library
    manifests across all 7 `:ble-*` modules.
  - `BLE_UI_INTERNAL`: UI layers may not import or reference internal BLE/native owners.
  - `BLE_ACTOR_MAIN_LOOPER`, `BLE_ACTOR_BLOCKING`, `BLE_TIMER`, `BLE_SWIFT_CORE_MAIN`,
    and `BLE_WATCHDOG_CLOCK`: dedicated BLE actor thread discipline and monotonic clock rules.

Extensibility:
  Upcoming Android entropy rounds (R5-R9) can register additional Kotlin-lexer-backed
  `KotlinFileRule` checks via `register_arch_rule(...)` or pass `extra_rules=...` into
  `scan_ble_targets(...)`, reusing the shared single-pass `KotlinFileCache` without
  bloating `tools/perf/source_guard.py`.
"""

from __future__ import annotations

from collections import Counter
from dataclasses import dataclass
from pathlib import Path
import re
import sys
from typing import Callable, Dict, List, Optional, Sequence, Set, Tuple

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from tools.perf import kotlin_lex as kl

ANDROID_ROOT = REPO_ROOT / "noop-android" / "android"

# RC-H4 Wave 3 dedicated actor thread & flattened facade ceiling (ratcheted from 376 to 250).
BLE_FACADE_REL = "app/src/main/java/com/noop/ble/WhoopBleClient.kt"
BLE_FACADE_LINE_CEILING = 250
# Round 6 anti-regression ceiling: NoopPrefs extracted to com.noop.prefs.NoopPrefs.
MAIN_ACTIVITY_REL = "app/src/main/java/com/noop/ui/MainActivity.kt"
MAIN_ACTIVITY_LINE_CEILING = 500
NOOP_PREFS_REL = "app/src/main/java/com/noop/prefs/NoopPrefs.kt"
# Round 7 monotonic ratchet ceiling: zero raw `runCatching` inside `suspend fun` bodies across `app/src/main/**/*.kt`.
SUSPEND_RUN_CATCHING_CEILING = 0
# Round 9 layer-boundary guards: non-UI production packages under `app/src/main/java/com/noop/`.
NON_UI_APP_PACKAGES: Tuple[str, ...] = (
    "ble",
    "core",
    "data",
    "analytics",
    "ingest",
    "protocol",
    "stability",
    "biohack",
    "vitals",
    "alarm",
    "notif",
    "ai",
    "prefs",
)
# Round 9 monotonic ratchet ceiling: zero `import com.noop.ui.*` statements across `NON_UI_APP_PACKAGES`.
NON_UI_TO_UI_IMPORT_CEILING = 0
BLE_PRODUCTION_SOURCE_SETS: Tuple[str, ...] = ("main", "full", "demo", "debug", "release")
BLE_SUBPROJECTS: Tuple[str, ...] = (
    "ble-clock",
    "ble-gatt",
    "ble-os",
    "ble-native",
    "ble-link",
    "ble-offload",
    "ble-control",
)

BLE_EXPECTED_SETTINGS_PROJECTS: Set[str] = {
    ":app",
    ":biohack-core",
    ":mg-core",
    ":ble-clock",
    ":ble-gatt",
    ":ble-os",
    ":ble-native",
    ":ble-link",
    ":ble-offload",
    ":ble-control",
}

BLE_EXPECTED_PROJECT_EDGES: Dict[str, Set[str]] = {
    ":ble-clock": set(),
    ":ble-native": set(),
    ":ble-gatt": {":ble-clock"},
    ":ble-os": {":ble-clock"},
    ":ble-link": {":ble-clock", ":ble-gatt", ":ble-os"},
    ":ble-offload": {":ble-clock", ":ble-gatt", ":ble-link", ":ble-native"},
    ":ble-control": {":ble-link", ":ble-offload", ":ble-os", ":ble-native", ":mg-core"},
    ":mg-core": set(),
    ":biohack-core": set(),
    ":app": {
        ":mg-core",
        ":biohack-core",
        ":ble-clock",
        ":ble-gatt",
        ":ble-os",
        ":ble-native",
        ":ble-link",
        ":ble-offload",
        ":ble-control",
    },
}

# Implementations that MUST be `internal` in their owning `:ble-*` library module (compiler-enforced).
BLE_REQUIRED_INTERNAL_IMPLS: Dict[str, Tuple[Tuple[str, str], ...]] = {
    "ble-native": (("object", "SwiftCore"), ("object", "CoreShadow")),
    "ble-gatt": (("class", "RealGattOps"), ("class", "GattOperationQueue")),
    "ble-os": (("class", "BluetoothRadioAndBondObserver"), ("class", "BleScanBudget")),
    "ble-link": (
        ("object", "LinkStateMachine"),
        ("object", "UnbondedProbeStateMachine"),
        ("object", "BondWatchdogStateMachine"),
        ("object", "CccdDrainPolicy"),
        ("class", "BondWatchdogBackoff"),
        ("object", "ReconnectPolicy"),
        ("object", "ReconnectBackoff"),
        ("class", "LinkDiscovery"),
    ),
    "ble-offload": (
        ("object", "BackfillPolicy"),
        ("class", "EmptySyncTracker"),
        ("class", "Whoop5EmptyOffloadTracker"),
        ("object", "HistoryCoreEndProof"),
    ),
    "ble-control": (("class", "StrapMaintenance"), ("object", "ConnectionServiceStateMachine")),
}

# App probe/watchdog/lease/timer files governed by BLE_WATCHDOG_CLOCK (in addition to :ble-* decision modules).
BLE_WATCHDOG_CLOCK_APP_FILES: Set[str] = {
    "app/src/main/java/com/noop/ble/WhoopConfigProbes.kt",
    "app/src/main/java/com/noop/ble/WhoopCaptureCoordinator.kt",
    "app/src/main/java/com/noop/ble/WhoopHistoryAckSender.kt",
    "app/src/main/java/com/noop/ble/BleProbeStateMachine.kt",
    "app/src/main/java/com/noop/ble/EcgCaptureStopLatch.kt",
    "app/src/main/java/com/noop/ble/EstablishTimeoutTracker.kt",
    "app/src/main/java/com/noop/ble/PostBondTimeoutLoopDetector.kt",
    "app/src/main/java/com/noop/ble/CapturePriorityReconnect.kt",
    "app/src/main/java/com/noop/ble/UnbondedOffloadProbe.kt",
}

BLE_WATCHDOG_CLOCK_MODULES: Tuple[str, ...] = (
    "ble-clock",
    "ble-gatt",
    "ble-os",
    "ble-link",
    "ble-offload",
    "ble-control",
)

BLE_UI_FORBIDDEN_OWNERS: Dict[str, str] = {
    "RealGattOps": "com.noop.ble.gatt.RealGattOps",
    "CoreShadow": "com.noop.core.CoreShadow",
    "SwiftCore": "com.noop.core.SwiftCore",
    "CoreRuntime": "com.noop.core.CoreRuntime",
    "StrapNativeSession": "com.noop.core.StrapNativeSession",
}

BLE_UI_FORBIDDEN_OWNER_PACKAGES: Dict[str, Tuple[str, ...]] = {
    "RealGattOps": ("com.noop.ble", "com.noop.ble.gatt"),
    "CoreShadow": ("com.noop.core",),
    "SwiftCore": ("com.noop.core",),
    "CoreRuntime": ("com.noop.core",),
    "StrapNativeSession": ("com.noop.core",),
}

BLE_UI_FORBIDDEN_WILDCARD_PKGS: Set[str] = {
    "com.noop.core",
    "com.noop.blenative",
    "com.noop.blegatt",
    "com.noop.bleos",
    "com.noop.blelink",
    "com.noop.bleoffload",
    "com.noop.blecontrol",
}

# Reviewed public top-level API allowlist for every `:ble-*` library (W2 L3 closure).
BLE_ALLOWED_PUBLIC_API: Dict[str, Set[str]] = {
    "ble-clock": {"LinkClock"},
    "ble-gatt": {"GattOps", "platformGattOps", "GattOpKind", "GattQueue"},
    "ble-os": {
        "BudgetedScan",
        "startPeripheral",
        "hasDeferredScanPermission",
        "RadioAndBondListener",
        "RadioAndBondSource",
    },
    "ble-native": {
        "CoreReaderScope",
        "CoreReaderSnapshot",
        "CoreRuntime",
        "CoreStoreLatch",
        "StrapActiveSelection",
        "StrapFrameWriter",
        "StrapReceiptOwner",
        "StrapLiveFrameOwner",
        "StrapNativeSession",
    },
    "ble-link": {
        "LinkInput",
        "LinkSnapshot",
        "LinkTransitionResult",
        "LinkReconnectAction",
        "LinkReconnectBond",
        "LinkReconnectDecision",
        "LinkCccdRecovery",
        "LinkController",
    },
    "ble-offload": {
        "BackfillTrigger",
        "HistoryStore",
        "HistoryOffloadInput",
        "HistoryOffloadActionKind",
        "HistoryOffloadSnapshot",
        "HistoryOffloadStepResult",
        "HistoryController",
    },
    "ble-control": {
        "ServiceStopReason",
        "ServiceLifecycleSnapshot",
        "ServiceInput",
        "ServiceDecision",
        "ConnectionServiceController",
        "StrapMaintenancePort",
        "StrapControl",
        "StrapOperationalTruth",
    },
}

# Non-actor Main-thread owners explicitly permitted by the RC-H4 plan:
# Android FGS notification/GPS/alarm UI collector + the 5 non-WHOOP peripheral adapters.
BLE_NON_ACTOR_MAIN_OWNER_FILES: Set[str] = {
    "app/src/main/java/com/noop/ble/WhoopConnectionService.kt",
    "app/src/main/java/com/noop/ble/FtmsSource.kt",
    "app/src/main/java/com/noop/ble/HrBroadcaster.kt",
    "app/src/main/java/com/noop/ble/HuamiHrSource.kt",
    "app/src/main/java/com/noop/ble/StandardHrSource.kt",
}

# Named legacy synchronous worker bridges allowed to await a Future off-Main (plan BLE_ACTOR rule).
BLE_ALLOWED_FUTURE_GET_CALLABLES: Set[Tuple[str, str]] = {
    ("app/src/main/java/com/noop/ble/WhoopCaptureCoordinator.kt", "onBleLooper"),
    ("app/src/main/java/com/noop/ble/WhoopLinkDiagnostics.kt", "awaitDiagnosticWrites"),
}

_BLE_SUBPROJECT_PREFIXES: Tuple[str, ...] = tuple(f"{sub}/" for sub in BLE_SUBPROJECTS)
_BLE_WATCHDOG_MODULE_PREFIXES: Tuple[str, ...] = tuple(f"{mod}/" for mod in BLE_WATCHDOG_CLOCK_MODULES)
_NON_UI_APP_PREFIXES: Tuple[str, ...] = tuple(
    f"app/src/main/java/com/noop/{pkg}/" for pkg in NON_UI_APP_PACKAGES
)


@dataclass(frozen=True)
class KotlinFileRule:
    """Extensible Kotlin-lexer-backed architectural rule for per-file scanning."""

    name: str
    predicate: Callable[[str, kl.LexedKotlin], bool]
    check: Callable[[kl.LexedKotlin], List[kl.Violation]]


REGISTERED_ARCH_RULES: List[KotlinFileRule] = []


def register_arch_rule(rule: KotlinFileRule) -> None:
    """Register an additional per-file architectural rule (e.g. R5-R9 Kotlin guards)."""
    for existing in REGISTERED_ARCH_RULES:
        if existing.name == rule.name:
            raise ValueError(f"Duplicate architecture rule registration: {rule.name}")
    REGISTERED_ARCH_RULES.append(rule)


def is_ui_source(rel_path: str, tokens: Sequence[kl.Token]) -> bool:
    """Return True if a Kotlin file belongs to UI/ViewModel/Compose layers."""
    if "/ui/" in rel_path or rel_path.endswith("ViewModel.kt"):
        return True
    n = len(tokens)
    for i in range(n - 1):
        if (
            tokens[i].kind == "SYMBOL"
            and tokens[i].value == "@"
            and tokens[i + 1].kind == "IDENT"
            and tokens[i + 1].value == "Composable"
        ):
            return True
        if (
            tokens[i].kind == "SYMBOL"
            and tokens[i].value == ":"
            and tokens[i + 1].kind == "IDENT"
            and tokens[i + 1].value in ("ViewModel", "AndroidViewModel")
        ):
            return True
    return False


def is_ble_actor_file(rel_path: str) -> bool:
    return (
        "/com/noop/ble/" in rel_path and rel_path not in BLE_NON_ACTOR_MAIN_OWNER_FILES
    ) or rel_path.startswith(_BLE_SUBPROJECT_PREFIXES)


def is_ble_watchdog_clock_file(rel_path: str) -> bool:
    return rel_path in BLE_WATCHDOG_CLOCK_APP_FILES or rel_path.startswith(_BLE_WATCHDOG_MODULE_PREFIXES)


def is_non_ui_app_file(rel_path: str) -> bool:
    """Return True if a Kotlin file lives under one of the non-UI production packages in :app."""
    return rel_path.startswith(_NON_UI_APP_PREFIXES)


def analyze_ble_ui_source(
    src: str,
    file_label: str,
    *,
    baseline: Optional[Dict[Tuple[str, str, str], int]] = None,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Detect forbidden UI imports or references to RealGattOps, CoreShadow, SwiftCore,
    CoreRuntime, StrapNativeSession, or internal BLE/core wildcards beyond any staged baseline."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens

    owner_aliases: Dict[str, str] = {k: k for k in BLE_UI_FORBIDDEN_OWNERS}
    member_aliases: Dict[str, str] = {}
    hits: List[Tuple[str, str, int]] = []  # (enclosing_callable, canonical_symbol, line)

    for imp in unit.imports:
        parts = imp.parts
        if not parts:
            continue
        if parts[-1] == "*":
            pkg = ".".join(parts[:-1])
            if pkg in BLE_UI_FORBIDDEN_WILDCARD_PKGS:
                hits.append(("<import>", f"import:{imp.fqn}", imp.line))
        elif parts[-1] in BLE_UI_FORBIDDEN_OWNERS:
            owner = parts[-1]
            owner_aliases[imp.alias or owner] = owner
            hits.append(("<import>", f"import:{BLE_UI_FORBIDDEN_OWNERS[owner]}", imp.line))
        elif len(parts) >= 2 and parts[-2] in BLE_UI_FORBIDDEN_OWNERS:
            owner, mem = parts[-2], parts[-1]
            member_aliases[imp.alias or mem] = f"{owner}.{mem}"
            hits.append(("<import>", f"import:{BLE_UI_FORBIDDEN_OWNERS[owner]}.{mem}", imp.line))

    n = len(tokens)
    i = 0
    while i < n:
        if unit.is_in_import(i):
            i += 1
            continue
        t = tokens[i]
        if t.kind == "IDENT":
            if t.value in owner_aliases:
                canon = owner_aliases[t.value]
                preceded_by_dot = i > 0 and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value == "."
                valid_prefix = True
                if preceded_by_dot:
                    k = i - 2
                    pref: List[str] = []
                    while k >= 0 and tokens[k].kind == "IDENT":
                        pref.append(tokens[k].value)
                        if k >= 2 and tokens[k - 1].kind == "SYMBOL" and tokens[k - 1].value == ".":
                            k -= 2
                        else:
                            break
                    pref_str = ".".join(reversed(pref))
                    allowed_pkgs = BLE_UI_FORBIDDEN_OWNER_PACKAGES.get(canon, ())
                    valid_prefix = any(
                        pref_str == pkg or pkg.startswith(pref_str + ".")
                        for pkg in allowed_pkgs
                    ) or BLE_UI_FORBIDDEN_OWNERS[canon].startswith(pref_str + ".")
                if valid_prefix:
                    if (
                        i + 2 < n
                        and tokens[i + 1].kind == "SYMBOL"
                        and tokens[i + 1].value == "."
                        and tokens[i + 2].kind == "IDENT"
                    ):
                        hits.append((unit.enclosing_callable(i), f"{canon}.{tokens[i + 2].value}", t.line))
                        i += 3
                        continue
                    if (
                        i + 3 < n
                        and tokens[i + 1].kind == "SYMBOL"
                        and tokens[i + 1].value == ":"
                        and tokens[i + 2].kind == "SYMBOL"
                        and tokens[i + 2].value == ":"
                        and tokens[i + 3].kind == "IDENT"
                    ):
                        hits.append((unit.enclosing_callable(i), f"{canon}::{tokens[i + 3].value}", t.line))
                        i += 4
                        continue
                    if i + 1 < n and tokens[i + 1].kind == "SYMBOL" and tokens[i + 1].value == "(":
                        hits.append((unit.enclosing_callable(i), canon, t.line))
                        i += 2
                        continue
                    # W1 L2: bare unimported FQ references like `synchronized(com.noop.core.CoreShadow)`
                    if preceded_by_dot:
                        hits.append((unit.enclosing_callable(i), canon, t.line))
                        i += 1
                        continue
            elif t.value in member_aliases and not (
                i > 0 and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value == "."
            ):
                hits.append((unit.enclosing_callable(i), member_aliases[t.value], t.line))
        i += 1

    allowed = baseline or {}
    seen_counts: Counter[Tuple[str, str, str]] = Counter()
    violations: List[kl.Violation] = []
    for ctx, symbol, line in hits:
        key = (file_label, ctx, symbol)
        seen_counts[key] += 1
        cap = allowed.get(key, 0)
        if seen_counts[key] > cap:
            violations.append(
                kl.Violation(
                    file=file_label,
                    line=line,
                    code="BLE_UI_INTERNAL",
                    sink=symbol,
                    context=ctx,
                    message=(
                        f"Forbidden UI reference to {symbol} in {ctx} "
                        f"(observed #{seen_counts[key]} exceeds baseline {cap})"
                    ),
                )
            )
    return violations


def analyze_ble_main_looper_source(
    src: str,
    file_label: str,
    *,
    baseline: Optional[Dict[Tuple[str, str, str], int]] = None,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Detect Main-looper / Dispatchers.Main bindings in BLE production sources beyond staged baseline."""
    if file_label in (
        "ble-native/src/main/java/com/noop/core/SwiftCore.kt",
        "ble-native/src/main/java/com/noop/core/CoreShadow.kt",
    ):
        return []

    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens

    looper_aliases: Set[str] = {"Looper"}
    dispatchers_aliases: Set[str] = {"Dispatchers"}
    direct_aliases: Dict[str, str] = {}

    for imp in unit.imports:
        parts = imp.parts
        if not parts:
            continue
        if parts[-1] == "Looper":
            looper_aliases.add(imp.alias or "Looper")
        elif parts[-1] == "Dispatchers":
            dispatchers_aliases.add(imp.alias or "Dispatchers")
        elif len(parts) >= 2 and parts[-2] == "Looper" and parts[-1] == "getMainLooper":
            direct_aliases[imp.alias or "getMainLooper"] = "Looper.getMainLooper"
        elif len(parts) >= 2 and parts[-2] == "Dispatchers" and parts[-1] == "Main":
            direct_aliases[imp.alias or "Main"] = "Dispatchers.Main"

    def _is_off_main_check_assertion(start_idx: int) -> bool:
        if not file_label.endswith("/com/noop/NoopApplication.kt"):
            return False
        left = start_idx - 1
        while (
            left >= 1
            and tokens[left].kind == "SYMBOL"
            and tokens[left].value == "."
            and tokens[left - 1].kind == "IDENT"
        ):
            left -= 2
        is_not_eq = (
            left >= 1
            and tokens[left].kind == "SYMBOL"
            and tokens[left].value == "="
            and (
                tokens[left - 1].value == "!"
                or (left >= 2 and tokens[left - 1].value == "=" and tokens[left - 2].value == "!")
            )
        )
        if not is_not_eq:
            return False
        window = [tokens[k].value for k in range(max(0, left - 12), left) if tokens[k].kind == "IDENT"]
        return "check" in window or "require" in window

    hits: List[Tuple[str, str, int]] = []
    n = len(tokens)
    i = 0
    while i < n:
        if unit.is_in_import(i):
            i += 1
            continue
        t = tokens[i]
        if t.kind == "IDENT":
            if (
                t.value in looper_aliases
                and i + 2 < n
                and tokens[i + 1].kind == "SYMBOL"
                and tokens[i + 1].value == "."
                and tokens[i + 2].kind == "IDENT"
                and tokens[i + 2].value == "getMainLooper"
            ):
                if not _is_off_main_check_assertion(i):
                    hits.append((unit.enclosing_callable(i), "Looper.getMainLooper", t.line))
                i += 3
                continue
            if (
                t.value in looper_aliases
                and i + 3 < n
                and tokens[i + 1].kind == "SYMBOL"
                and tokens[i + 1].value == ":"
                and tokens[i + 2].kind == "SYMBOL"
                and tokens[i + 2].value == ":"
                and tokens[i + 3].kind == "IDENT"
                and tokens[i + 3].value == "getMainLooper"
            ):
                hits.append((unit.enclosing_callable(i), "Looper::getMainLooper", t.line))
                i += 4
                continue
            if (
                t.value in dispatchers_aliases
                and i + 2 < n
                and tokens[i + 1].kind == "SYMBOL"
                and tokens[i + 1].value == "."
                and tokens[i + 2].kind == "IDENT"
                and tokens[i + 2].value == "Main"
            ):
                hits.append((unit.enclosing_callable(i), "Dispatchers.Main", t.line))
                i += 3
                continue
            if t.value in direct_aliases and not (
                i > 0 and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value == "."
            ):
                hits.append((unit.enclosing_callable(i), direct_aliases[t.value], t.line))
        i += 1

    allowed = baseline or {}
    seen_counts: Counter[Tuple[str, str, str]] = Counter()
    violations: List[kl.Violation] = []
    for ctx, symbol, line in hits:
        key = (file_label, ctx, symbol)
        seen_counts[key] += 1
        cap = allowed.get(key, 0)
        if seen_counts[key] > cap:
            violations.append(
                kl.Violation(
                    file=file_label,
                    line=line,
                    code="BLE_ACTOR_MAIN_LOOPER",
                    sink=symbol,
                    context=ctx,
                    message=(
                        f"Forbidden Main-looper binding {symbol} in {ctx} "
                        f"(observed #{seen_counts[key]} exceeds baseline {cap})"
                    ),
                )
            )
    return violations


def analyze_ble_actor_and_timer_source(
    src: str,
    file_label: str,
    *,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Enforce RC-H4 Wave 3 `BLE_ACTOR` and `BLE_TIMER` rules on BLE actor owners."""
    if file_label == "ble-native/src/main/java/com/noop/core/SwiftCore.kt":
        source_text = lexed.source if lexed is not None else src
        if "Looper.myLooper() == Looper.getMainLooper()" not in source_text:
            return [
                kl.Violation(
                    file=file_label,
                    line=1,
                    code="BLE_SWIFT_CORE_MAIN",
                    sink="SwiftCore.start",
                    context="SwiftCore",
                    message="SwiftCore.start must remain strictly guarded on Android Main (Looper.myLooper() == Looper.getMainLooper())",
                )
            ]
        return []

    if file_label == "ble-native/src/main/java/com/noop/core/CoreShadow.kt":
        return []

    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens

    sleep_direct_aliases: Set[str] = set()
    run_blocking_aliases: Set[str] = {"runBlocking"}
    for imp in unit.imports:
        parts = imp.parts
        if not parts:
            continue
        if len(parts) >= 2 and parts[-2] == "Thread" and parts[-1] == "sleep":
            sleep_direct_aliases.add(imp.alias or "sleep")
        elif parts[-1] == "runBlocking":
            run_blocking_aliases.add(imp.alias or "runBlocking")

    violations: List[kl.Violation] = []
    n = len(tokens)
    i = 0
    while i < n:
        if unit.is_in_import(i):
            i += 1
            continue
        t = tokens[i]
        if t.kind == "IDENT":
            # 1. `runBlocking(...)` / `runBlocking { ... }`
            if (
                t.value in run_blocking_aliases
                and i + 1 < n
                and tokens[i + 1].kind == "SYMBOL"
                and tokens[i + 1].value in ("(", "{")
            ):
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="BLE_ACTOR_BLOCKING",
                        sink="runBlocking",
                        context=ctx,
                        message=f"Blocking runBlocking is forbidden in BLE actor owner ({ctx})",
                    )
                )
                i += 1
                continue

            # 2. `Thread.sleep(...)` or statically imported `sleep(...)`
            if (
                t.value == "Thread"
                and i + 3 < n
                and tokens[i + 1].value == "."
                and tokens[i + 2].kind == "IDENT"
                and tokens[i + 2].value == "sleep"
                and tokens[i + 3].value == "("
            ):
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="BLE_ACTOR_BLOCKING",
                        sink="Thread.sleep",
                        context=ctx,
                        message=f"Blocking Thread.sleep is forbidden in BLE actor owner ({ctx})",
                    )
                )
                i += 4
                continue
            if (
                t.value in sleep_direct_aliases
                and i + 1 < n
                and tokens[i + 1].value == "("
                and not (i > 0 and tokens[i - 1].value == ".")
            ):
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="BLE_ACTOR_BLOCKING",
                        sink="Thread.sleep",
                        context=ctx,
                        message=f"Blocking Thread.sleep (as {t.value}) is forbidden in BLE actor owner ({ctx})",
                    )
                )
                i += 2
                continue

            # 3. `Future.get(...)`
            if (
                t.value == "get"
                and i > 0
                and tokens[i - 1].value == "."
                and i + 1 < n
                and tokens[i + 1].value == "("
            ):
                p_end = kl.match_balanced(tokens, i + 1, "(", ")")
                arg_text = kl.tokens_text(tokens, i + 2, p_end)
                prev_ident = tokens[i - 2].value if i >= 2 and tokens[i - 2].kind == "IDENT" else ""
                is_timed_future_get = "TimeUnit" in arg_text
                is_submit_chain_get = (
                    i >= 2
                    and tokens[i - 2].value in ("}", ")")
                    and any(
                        tokens[k].kind == "IDENT" and tokens[k].value == "submit"
                        for k in range(max(0, i - 12), i)
                    )
                )
                is_future_ident_get = prev_ident.lower().endswith("future") and (
                    p_end == i + 2 or is_timed_future_get
                )
                if is_timed_future_get or is_submit_chain_get or is_future_ident_get:
                    ctx = unit.enclosing_callable(i)
                    if (file_label, ctx) not in BLE_ALLOWED_FUTURE_GET_CALLABLES:
                        violations.append(
                            kl.Violation(
                                file=file_label,
                                line=t.line,
                                code="BLE_ACTOR_BLOCKING",
                                sink="Future.get",
                                context=ctx,
                                message=f"Blocking Future.get is forbidden in BLE actor owner ({ctx})",
                            )
                        )
                    i = p_end + 1
                    continue

            # 4. `BLE_TIMER`: forbid `postAtTime(...)` on handlers in BLE actor owners
            if t.value == "postAtTime" and i + 1 < n and tokens[i + 1].value == "(":
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="BLE_TIMER",
                        sink="Handler.postAtTime",
                        context=ctx,
                        message=f"Raw Handler.postAtTime is forbidden in BLE actor owner ({ctx}); use relative delay from LinkClock",
                    )
                )
                i += 2
                continue
        i += 1
    return violations


def check_ble_facade_size(
    facade_path: Path,
    file_label: str = BLE_FACADE_REL,
    *,
    ceiling: int = BLE_FACADE_LINE_CEILING,
    lexed: Optional[kl.LexedKotlin] = None,
) -> Tuple[int, List[kl.Violation]]:
    """Enforce BLE_FACADE_SIZE against UTF-8 splitlines() count of WhoopBleClient.kt."""
    if lexed is None and not facade_path.is_file():
        return 0, [
            kl.Violation(
                file=file_label,
                line=1,
                code="BLE_MISSING_TARGET",
                sink="WhoopBleClient.kt",
                context="BLE_FACADE_SIZE",
                message=f"Expected BLE facade file is missing: {facade_path}",
            )
        ]
    line_count = lexed.line_count if lexed is not None else len(facade_path.read_text(encoding="utf-8").splitlines())
    if line_count > ceiling:
        return line_count, [
            kl.Violation(
                file=file_label,
                line=ceiling + 1,
                code="BLE_FACADE_SIZE",
                sink="WhoopBleClient.kt",
                context="BLE_FACADE_SIZE",
                message=(
                    f"WhoopBleClient.kt has {line_count} lines, exceeding ceiling "
                    f"of {ceiling} lines (+{line_count - ceiling})"
                ),
            )
        ]
    return line_count, []


def check_ble_facade_state(
    facade_path: Path,
    file_label: str = BLE_FACADE_REL,
    *,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Enforce BLE_FACADE_STATE: WhoopBleClient holds only `assembly` and computed forwarding
    properties — zero raw BluetoothGatt?, retry counters, timer tokens, pending queues, or locks."""
    if lexed is None:
        if not facade_path.is_file():
            return []
        unit = kl.lex_kotlin(facade_path.read_text(encoding="utf-8"), file_label)
    else:
        unit = lexed.with_label(file_label)

    tokens = unit.tokens
    n = len(tokens)
    violations: List[kl.Violation] = []

    cls_open: Optional[int] = None
    ctor_open: Optional[int] = None
    ctor_close: Optional[int] = None
    for i in range(n - 1):
        if tokens[i].kind == "IDENT" and tokens[i].value == "class" and tokens[i + 1].value == "WhoopBleClient":
            j = i + 2
            while j < n and not (tokens[j].kind == "SYMBOL" and tokens[j].value in ("(", "{")):
                j += 1
            if j < n and tokens[j].value == "(":
                ctor_open = j
                ctor_close = kl.match_balanced(tokens, j, "(", ")")
                j = ctor_close + 1
            while j < n and not (tokens[j].kind == "SYMBOL" and tokens[j].value == "{"):
                j += 1
            if j < n and tokens[j].value == "{":
                cls_open = j
            break

    if cls_open is None:
        return [
            kl.Violation(
                file=file_label,
                line=1,
                code="BLE_FACADE_STATE",
                sink="WhoopBleClient",
                context="BLE_FACADE_STATE",
                message="Could not locate class WhoopBleClient declaration",
            )
        ]

    # 1. Reject constructor `var` parameters on WhoopBleClient
    if ctor_open is not None and ctor_close is not None:
        depth = 0
        for k in range(ctor_open + 1, ctor_close):
            t = tokens[k]
            if t.kind == "SYMBOL":
                if t.value in ("(", "<", "["):
                    depth += 1
                elif t.value in (")", ">", "]"):
                    depth = max(0, depth - 1)
            elif depth == 0 and t.kind == "IDENT" and t.value == "var":
                pname = tokens[k + 1].value if k + 1 < ctor_close else "<ctor-var>"
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="BLE_FACADE_STATE",
                        sink=pname,
                        context="WhoopBleClient.<init>",
                        message=f"WhoopBleClient constructor must not declare mutable var property '{pname}'",
                    )
                )

    # 2. Walk class body at brace depth 0 (skip companion object, nested classes, and method bodies)
    cls_close = kl.match_balanced(tokens, cls_open, "{", "}")
    i = cls_open + 1
    while i < cls_close:
        t = tokens[i]
        if t.kind == "IDENT" and t.value in ("companion", "class", "object", "interface", "enum", "data", "sealed"):
            j = i + 1
            while j < cls_close and not (tokens[j].kind == "SYMBOL" and tokens[j].value in ("{", "(")):
                j += 1
            if j < cls_close and tokens[j].value == "(":
                j = kl.match_balanced(tokens, j, "(", ")") + 1
            if j < cls_close and tokens[j].value == "{":
                i = kl.match_balanced(tokens, j, "{", "}") + 1
            else:
                i = j
            continue
        if t.kind == "IDENT" and t.value == "fun":
            j = i + 1
            while j < cls_close and not (tokens[j].kind == "SYMBOL" and tokens[j].value == "("):
                j += 1
            if j < cls_close:
                j = kl.match_balanced(tokens, j, "(", ")") + 1
            while j < cls_close:
                if tokens[j].kind == "SYMBOL" and tokens[j].value == "{":
                    j = kl.match_balanced(tokens, j, "{", "}") + 1
                    break
                if tokens[j].kind == "SYMBOL" and tokens[j].value == "=":
                    j += 1
                    bd = pd = 0
                    while j < cls_close:
                        tj = tokens[j]
                        if tj.kind == "SYMBOL":
                            if tj.value == "{":
                                bd += 1
                            elif tj.value == "}":
                                bd = max(0, bd - 1)
                            elif tj.value == "(":
                                pd += 1
                            elif tj.value == ")":
                                pd = max(0, pd - 1)
                        elif (
                            bd == 0
                            and pd == 0
                            and tj.kind == "IDENT"
                            and tj.value
                            in (
                                "fun",
                                "val",
                                "var",
                                "internal",
                                "private",
                                "public",
                                "suspend",
                                "companion",
                                "class",
                                "data",
                                "enum",
                            )
                        ):
                            break
                        j += 1
                    break
                j += 1
            i = j
            continue
        if t.kind == "IDENT" and t.value in ("val", "var"):
            kind = t.value
            prop_name = tokens[i + 1].value if i + 1 < cls_close and tokens[i + 1].kind == "IDENT" else "<prop>"
            j = i + 2
            angle = 0
            has_backing_init = False
            while j < cls_close:
                tj = tokens[j]
                if tj.kind == "SYMBOL":
                    if tj.value in ("<", "("):
                        angle += 1
                    elif tj.value in (">", ")"):
                        angle = max(0, angle - 1)
                    elif angle == 0 and tj.value == "=":
                        has_backing_init = True
                        break
                elif angle == 0 and tj.kind == "IDENT":
                    if tj.value == "by":
                        has_backing_init = True
                        break
                    if (
                        tj.value == "get"
                        and j + 2 < cls_close
                        and tokens[j + 1].value == "("
                        and tokens[j + 2].value == ")"
                    ):
                        break
                    if tj.value in ("val", "var", "fun", "internal", "private", "public", "companion", "class"):
                        break
                j += 1
            if has_backing_init and not (kind == "val" and prop_name == "assembly"):
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="BLE_FACADE_STATE",
                        sink=prop_name,
                        context="WhoopBleClient",
                        message=(
                            f"WhoopBleClient must not hold backing state property '{kind} {prop_name}'; "
                            f"only `internal val assembly` and computed delegating accessors are permitted"
                        ),
                    )
                )
            i = j + 1
            continue
        i += 1
    return violations


def analyze_ble_watchdog_clock(
    src: str,
    file_label: str,
    *,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Enforce BLE_WATCHDOG_CLOCK: forbid wall-clock interval sources in :ble-* decision modules
    and app watchdog/probe/lease/timer owners."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens

    system_aliases: Set[str] = {"System"}
    instant_aliases: Set[str] = {"Instant"}
    calendar_aliases: Set[str] = {"Calendar"}
    date_aliases: Set[str] = set()
    direct_aliases: Dict[str, str] = {}

    for imp in unit.imports:
        parts = imp.parts
        if not parts:
            continue
        fqn = imp.fqn
        if parts[-1] == "System":
            system_aliases.add(imp.alias or "System")
        elif parts[-1] == "Instant":
            instant_aliases.add(imp.alias or "Instant")
        elif parts[-1] == "Calendar":
            calendar_aliases.add(imp.alias or "Calendar")
        elif fqn == "java.util.Date":
            date_aliases.add(imp.alias or "Date")
        elif len(parts) >= 2 and parts[-2] == "System" and parts[-1] == "currentTimeMillis":
            direct_aliases[imp.alias or "currentTimeMillis"] = "System.currentTimeMillis"
        elif len(parts) >= 2 and parts[-2] == "Instant" and parts[-1] == "now":
            direct_aliases[imp.alias or "now"] = "Instant.now"
        elif len(parts) >= 2 and parts[-2] == "Calendar" and parts[-1] == "getInstance":
            direct_aliases[imp.alias or "getInstance"] = "Calendar.getInstance"

    violations: List[kl.Violation] = []
    n = len(tokens)
    i = 0
    while i < n:
        if unit.is_in_import(i):
            i += 1
            continue
        t = tokens[i]
        if t.kind == "IDENT":
            # System.currentTimeMillis / System::currentTimeMillis
            if t.value in system_aliases:
                if (
                    i + 2 < n
                    and tokens[i + 1].value == "."
                    and tokens[i + 2].kind == "IDENT"
                    and tokens[i + 2].value == "currentTimeMillis"
                ):
                    ctx = unit.enclosing_callable(i)
                    violations.append(
                        kl.Violation(
                            file=file_label,
                            line=t.line,
                            code="BLE_WATCHDOG_CLOCK",
                            sink="System.currentTimeMillis",
                            context=ctx,
                            message=f"Wall-clock System.currentTimeMillis() forbidden in monotonic BLE decision/watchdog code ({ctx})",
                        )
                    )
                    i += 3
                    continue
                if (
                    i + 3 < n
                    and tokens[i + 1].value == ":"
                    and tokens[i + 2].value == ":"
                    and tokens[i + 3].kind == "IDENT"
                    and tokens[i + 3].value == "currentTimeMillis"
                ):
                    ctx = unit.enclosing_callable(i)
                    violations.append(
                        kl.Violation(
                            file=file_label,
                            line=t.line,
                            code="BLE_WATCHDOG_CLOCK",
                            sink="System::currentTimeMillis",
                            context=ctx,
                            message=f"Wall-clock System::currentTimeMillis forbidden in monotonic BLE decision/watchdog code ({ctx})",
                        )
                    )
                    i += 4
                    continue
            # Instant.now / Instant::now
            if t.value in instant_aliases:
                if (
                    i + 2 < n
                    and tokens[i + 1].value == "."
                    and tokens[i + 2].kind == "IDENT"
                    and tokens[i + 2].value == "now"
                ):
                    ctx = unit.enclosing_callable(i)
                    violations.append(
                        kl.Violation(
                            file=file_label,
                            line=t.line,
                            code="BLE_WATCHDOG_CLOCK",
                            sink="Instant.now",
                            context=ctx,
                            message=f"Wall-clock Instant.now() forbidden in monotonic BLE decision/watchdog code ({ctx})",
                        )
                    )
                    i += 3
                    continue
                if (
                    i + 3 < n
                    and tokens[i + 1].value == ":"
                    and tokens[i + 2].value == ":"
                    and tokens[i + 3].kind == "IDENT"
                    and tokens[i + 3].value == "now"
                ):
                    ctx = unit.enclosing_callable(i)
                    violations.append(
                        kl.Violation(
                            file=file_label,
                            line=t.line,
                            code="BLE_WATCHDOG_CLOCK",
                            sink="Instant::now",
                            context=ctx,
                            message=f"Wall-clock Instant::now forbidden in monotonic BLE decision/watchdog code ({ctx})",
                        )
                    )
                    i += 4
                    continue
            # Calendar.getInstance
            if (
                t.value in calendar_aliases
                and i + 2 < n
                and tokens[i + 1].value == "."
                and tokens[i + 2].kind == "IDENT"
                and tokens[i + 2].value == "getInstance"
            ):
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="BLE_WATCHDOG_CLOCK",
                        sink="Calendar.getInstance",
                        context=ctx,
                        message=f"Wall-clock Calendar.getInstance() forbidden in monotonic BLE decision/watchdog code ({ctx})",
                    )
                )
                i += 3
                continue
            # java.util.Date(...) or imported Date(...)
            if (
                t.value in date_aliases
                and i + 1 < n
                and tokens[i + 1].value == "("
                and not (i > 0 and tokens[i - 1].value == ".")
            ) or (
                t.value == "Date"
                and i >= 4
                and tokens[i - 4].value == "java"
                and tokens[i - 3].value == "."
                and tokens[i - 2].value == "util"
                and tokens[i - 1].value == "."
                and i + 1 < n
                and tokens[i + 1].value == "("
            ):
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="BLE_WATCHDOG_CLOCK",
                        sink="java.util.Date",
                        context=ctx,
                        message=f"Wall-clock java.util.Date() forbidden in monotonic BLE decision/watchdog code ({ctx})",
                    )
                )
                i += 2
                continue
            # Static/aliased direct call
            if t.value in direct_aliases and not (i > 0 and tokens[i - 1].value == "."):
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="BLE_WATCHDOG_CLOCK",
                        sink=direct_aliases[t.value],
                        context=ctx,
                        message=f"Wall-clock {direct_aliases[t.value]} forbidden in monotonic BLE decision/watchdog code ({ctx})",
                    )
                )
        i += 1
    return violations


def check_ble_graph_and_visibility(
    android_root: Path,
    *,
    cache: Optional[kl.KotlinFileCache] = None,
) -> List[kl.Violation]:
    """Enforce BLE_GRAPH and BLE_VISIBILITY on settings.gradle.kts, module build.gradle.kts,
    and :ble-* Kotlin source declarations."""
    file_cache = cache if cache is not None else kl.KotlinFileCache()
    violations: List[kl.Violation] = []
    settings_path = android_root / "settings.gradle.kts"
    if not settings_path.is_file():
        return [
            kl.Violation(
                file="settings.gradle.kts",
                line=1,
                code="BLE_GRAPH",
                sink="settings.gradle.kts",
                context="BLE_GRAPH",
                message=f"Missing Gradle settings file: {settings_path}",
            )
        ]

    # 1. Parse literal `include(...)` declarations in settings.gradle.kts
    settings_clean = kl.strip_kotlin_comments(settings_path.read_text(encoding="utf-8"))
    included_projects: Set[str] = set()
    for m in re.finditer(r"\binclude\s*\(([^)]*)\)", settings_clean):
        args_str = m.group(1)
        line_no = settings_clean[: m.start()].count("\n") + 1
        for raw_arg in args_str.split(","):
            arg = raw_arg.strip()
            if not arg:
                continue
            sm = re.fullmatch(r'"([^"$]+)"', arg)
            if not sm:
                violations.append(
                    kl.Violation(
                        file="settings.gradle.kts",
                        line=line_no,
                        code="BLE_GRAPH",
                        sink=arg,
                        context="settings.include",
                        message=f"Dynamic or non-literal project include forbidden: include({arg})",
                    )
                )
            else:
                included_projects.add(sm.group(1))

    if included_projects != BLE_EXPECTED_SETTINGS_PROJECTS:
        missing = sorted(BLE_EXPECTED_SETTINGS_PROJECTS - included_projects)
        extra = sorted(included_projects - BLE_EXPECTED_SETTINGS_PROJECTS)
        violations.append(
            kl.Violation(
                file="settings.gradle.kts",
                line=1,
                code="BLE_GRAPH",
                sink="settings.gradle.kts",
                context="settings.include",
                message=f"settings.gradle.kts projects mismatch: missing={missing}, extra={extra}",
            )
        )

    # 2. Parse each project's build.gradle.kts and compare direct project edges against exact DAG table
    observed_edges: Dict[str, Set[str]] = {}
    for proj, expected_deps in BLE_EXPECTED_PROJECT_EDGES.items():
        mod_dir = proj.lstrip(":")
        build_file = android_root / mod_dir / "build.gradle.kts"
        rel_build = f"{mod_dir}/build.gradle.kts"
        if not build_file.is_file():
            violations.append(
                kl.Violation(
                    file=rel_build,
                    line=1,
                    code="BLE_GRAPH",
                    sink=proj,
                    context="BLE_GRAPH",
                    message=f"Missing module build script: {rel_build}",
                )
            )
            observed_edges[proj] = set()
            continue

        clean = kl.strip_kotlin_comments(build_file.read_text(encoding="utf-8"))

        for m in re.finditer(r"\bapi\s*\(\s*project\s*\(", clean):
            line_no = clean[: m.start()].count("\n") + 1
            violations.append(
                kl.Violation(
                    file=rel_build,
                    line=line_no,
                    code="BLE_VISIBILITY",
                    sink="api(project(...))",
                    context=proj,
                    message=f"Transitive api(project(...)) dependency is forbidden in {rel_build}",
                )
            )

        for m in re.finditer(r"-Xfriend-paths|\bfriendPaths\b", clean):
            line_no = clean[: m.start()].count("\n") + 1
            violations.append(
                kl.Violation(
                    file=rel_build,
                    line=line_no,
                    code="BLE_VISIBILITY",
                    sink=m.group(0),
                    context=proj,
                    message=f"Kotlin friend-path visibility bypass is forbidden in {rel_build}",
                )
            )

        for m in re.finditer(
            r"\b(?:srcDirs|srcDir|fileTree)\s*\([^)]*\.\./(?:app|ble-[a-z0-9-]+|mg-core|protocol-oura|biohack-core)",
            clean,
        ):
            line_no = clean[: m.start()].count("\n") + 1
            violations.append(
                kl.Violation(
                    file=rel_build,
                    line=line_no,
                    code="BLE_GRAPH",
                    sink="cross-project-src",
                    context=proj,
                    message=f"Cross-project source/fileTree traversal is forbidden in {rel_build}",
                )
            )

        deps: Set[str] = set()
        for m in re.finditer(r"\bproject\s*\(([^)]*)\)", clean):
            arg = m.group(1).strip()
            line_no = clean[: m.start()].count("\n") + 1
            sm = re.fullmatch(r'"(:[a-z0-9-]+)"', arg)
            if not sm:
                violations.append(
                    kl.Violation(
                        file=rel_build,
                        line=line_no,
                        code="BLE_GRAPH",
                        sink=f"project({arg})",
                        context=proj,
                        message=f"Dynamic or non-literal project dependency forbidden in {rel_build}: project({arg})",
                    )
                )
            else:
                deps.add(sm.group(1))
        observed_edges[proj] = deps
        if deps != expected_deps:
            missing = sorted(expected_deps - deps)
            extra = sorted(deps - expected_deps)
            violations.append(
                kl.Violation(
                    file=rel_build,
                    line=1,
                    code="BLE_GRAPH",
                    sink=proj,
                    context="BLE_GRAPH",
                    message=f"{proj} project edges mismatch: missing={missing}, extra={extra}",
                )
            )

    # 3. Topological sort (Kahn) to prove strict acyclicity of observed module DAG
    in_degree: Dict[str, int] = {p: 0 for p in observed_edges}
    rev_adj: Dict[str, List[str]] = {p: [] for p in observed_edges}
    for src_proj, deps in observed_edges.items():
        for dep in deps:
            if dep in in_degree:
                in_degree[src_proj] += 1
                rev_adj[dep].append(src_proj)
    queue = [p for p, deg in in_degree.items() if deg == 0]
    visited = 0
    while queue:
        cur = queue.pop(0)
        visited += 1
        for nxt in rev_adj[cur]:
            in_degree[nxt] -= 1
            if in_degree[nxt] == 0:
                queue.append(nxt)
    if visited != len(observed_edges):
        cycle_nodes = sorted(p for p, deg in in_degree.items() if deg > 0)
        violations.append(
            kl.Violation(
                file="settings.gradle.kts",
                line=1,
                code="BLE_GRAPH",
                sink=",".join(cycle_nodes),
                context="BLE_DAG_CYCLE",
                message=f"Cycle detected in module dependency graph involving: {cycle_nodes}",
            )
        )

    # 4. Enforce `internal` visibility on hidden implementations in :ble-* modules (single-pass cached)
    for mod_name, required_decls in BLE_REQUIRED_INTERNAL_IMPLS.items():
        mod_main = android_root / mod_name / "src" / "main"
        if not mod_main.is_dir():
            continue
        found_vis: Dict[Tuple[str, str], Tuple[str, str, int]] = {}
        for kt in sorted(mod_main.rglob("*.kt")):
            rel = kt.relative_to(android_root).as_posix()
            tokens = file_cache.get(kt, rel).tokens
            tn = len(tokens)
            for idx, tok in enumerate(tokens):
                if (
                    tok.kind == "IDENT"
                    and tok.value in ("class", "object", "interface")
                    and idx + 1 < tn
                    and tokens[idx + 1].kind == "IDENT"
                ):
                    name = tokens[idx + 1].value
                    key = (tok.value, name)
                    if key in required_decls:
                        look = [t.value for t in tokens[max(0, idx - 6) : idx] if t.kind == "IDENT"]
                        vis = "internal" if "internal" in look else ("private" if "private" in look else "public")
                        found_vis[key] = (vis, rel, tok.line)
                if (
                    mod_name == "ble-native"
                    and rel.endswith("/SwiftCore.kt")
                    and tok.kind == "IDENT"
                    and tok.value == "external"
                    and idx + 2 < tn
                    and tokens[idx + 1].value == "fun"
                ):
                    # Only modifiers belonging to this declaration. A previous private setter ends at set.
                    look = []
                    for modifier in reversed(tokens[:idx]):
                        if modifier.value not in {"public", "private", "internal", "protected", "final", "open", "override", "suspend", "actual"}:
                            break
                        look.append(modifier.value)
                    if "internal" in look or "private" in look:
                        violations.append(
                            kl.Violation(
                                file=rel,
                                line=tok.line,
                                code="BLE_VISIBILITY",
                                sink=f"SwiftCore.{tokens[idx + 2].value}",
                                context="JNI_ABI",
                                message=f"SwiftCore external JNI method '{tokens[idx + 2].value}' must remain public (unmangled)",
                            )
                        )
        for decl_kind, decl_name in required_decls:
            if (decl_kind, decl_name) not in found_vis:
                violations.append(
                    kl.Violation(
                        file=f"{mod_name}/src/main",
                        line=1,
                        code="BLE_VISIBILITY",
                        sink=decl_name,
                        context=mod_name,
                        message=f"Expected internal {decl_kind} {decl_name} in :{mod_name} was not found",
                    )
                )
            else:
                vis, rel, line_no = found_vis[(decl_kind, decl_name)]
                if vis != "internal":
                    violations.append(
                        kl.Violation(
                            file=rel,
                            line=line_no,
                            code="BLE_VISIBILITY",
                            sink=decl_name,
                            context=mod_name,
                            message=f"{decl_kind} {decl_name} in :{mod_name} must be `internal`, found `{vis}`",
                        )
                    )

    # 5. Enforce reviewed public top-level API allowlist across all 7 `:ble-*` modules (W2 L3)
    #    and enforce clean `<manifest />` with zero Android components in library manifests.
    for mod_name in BLE_SUBPROJECTS:
        allowed_public = BLE_ALLOWED_PUBLIC_API.get(mod_name, set())
        mod_main = android_root / mod_name / "src" / "main"
        if not mod_main.is_dir():
            continue
        manifest = mod_main / "AndroidManifest.xml"
        if manifest.is_file():
            mtxt = manifest.read_text(encoding="utf-8")
            for comp in ("receiver", "service", "activity", "provider"):
                if re.search(rf"<\s*{comp}\b", mtxt):
                    violations.append(
                        kl.Violation(
                            file=f"{mod_name}/src/main/AndroidManifest.xml",
                            line=1,
                            code="BLE_VISIBILITY",
                            sink=f"<{comp}>",
                            context=mod_name,
                            message=f":{mod_name} library manifest must not declare Android component <{comp}>",
                        )
                    )
        for kt in sorted(mod_main.rglob("*.kt")):
            rel = kt.relative_to(android_root).as_posix()
            tokens = file_cache.get(kt, rel).tokens
            tn = len(tokens)
            brace_depth = 0
            idx = 0
            while idx < tn:
                tok = tokens[idx]
                if tok.kind == "SYMBOL":
                    if tok.value == "{":
                        brace_depth += 1
                    elif tok.value == "}":
                        brace_depth = max(0, brace_depth - 1)
                    idx += 1
                    continue
                if brace_depth == 0 and tok.kind == "IDENT" and tok.value in (
                    "class",
                    "object",
                    "interface",
                    "fun",
                    "typealias",
                ):
                    if (
                        tok.value == "fun"
                        and idx + 1 < tn
                        and tokens[idx + 1].kind == "IDENT"
                        and tokens[idx + 1].value == "interface"
                    ):
                        idx += 1
                        continue
                    look_tokens: List[str] = []
                    k = idx - 1
                    while k >= 0 and len(look_tokens) < 10:
                        tk = tokens[k]
                        if tk.kind == "SYMBOL" and tk.value in ("}", ";"):
                            break
                        if tk.kind == "IDENT":
                            look_tokens.append(tk.value)
                        k -= 1
                    if "internal" not in look_tokens and "private" not in look_tokens:
                        j = idx + 1
                        if j < tn and tokens[j].kind == "SYMBOL" and tokens[j].value == "<":
                            j = kl.match_balanced(tokens, j, "<", ">") + 1
                        decl_name = ""
                        while j < tn and tokens[j].kind == "IDENT":
                            decl_name = tokens[j].value
                            if j + 2 < tn and tokens[j + 1].kind == "SYMBOL" and tokens[j + 1].value == ".":
                                j += 2
                            else:
                                break
                        if decl_name and decl_name not in allowed_public:
                            violations.append(
                                kl.Violation(
                                    file=rel,
                                    line=tok.line,
                                    code="BLE_VISIBILITY",
                                    sink=decl_name,
                                    context=mod_name,
                                    message=f"Unexpected public top-level {tok.value} '{decl_name}' in :{mod_name} outside reviewed API allowlist",
                                )
                            )
                idx += 1

    return violations


def enumerate_ble_production_kt_files(android_root: Path) -> List[Path]:
    """Enumerate production Kotlin files across app/src/{main,full,demo,debug,release} and any
    present :ble-* library production source sets."""
    files: List[Path] = []
    project_dirs: List[Path] = [android_root / "app"]
    for sub in BLE_SUBPROJECTS:
        sub_dir = android_root / sub
        if sub_dir.is_dir():
            project_dirs.append(sub_dir)
    for proj_dir in project_dirs:
        src_root = proj_dir / "src"
        if not src_root.is_dir():
            continue
        for child in sorted(src_root.iterdir()):
            if not child.is_dir():
                continue
            if child.name in ("test", "androidTest") or child.name.startswith(("test", "androidTest")):
                continue
            if child.name not in BLE_PRODUCTION_SOURCE_SETS:
                continue
            for lang in ("java", "kotlin"):
                lang_dir = child / lang
                if lang_dir.is_dir():
                    files.extend(sorted(lang_dir.rglob("*.kt")))
    return files


def check_main_activity_size(
    main_activity_path: Path,
    file_label: str = MAIN_ACTIVITY_REL,
    *,
    ceiling: int = MAIN_ACTIVITY_LINE_CEILING,
    lexed: Optional[kl.LexedKotlin] = None,
) -> Tuple[int, List[kl.Violation]]:
    """Enforce MAIN_ACTIVITY_LINE_CEILING against UTF-8 splitlines() count of MainActivity.kt."""
    if lexed is None and not main_activity_path.is_file():
        return 0, [
            kl.Violation(
                file=file_label,
                line=1,
                code="BLE_MISSING_TARGET",
                sink="MainActivity.kt",
                context="MAIN_ACTIVITY_LINE_CEILING",
                message=f"Expected MainActivity file is missing: {main_activity_path}",
            )
        ]
    line_count = lexed.line_count if lexed is not None else len(main_activity_path.read_text(encoding="utf-8").splitlines())
    if line_count > ceiling:
        return line_count, [
            kl.Violation(
                file=file_label,
                line=ceiling + 1,
                code="MAIN_ACTIVITY_LINE_CEILING",
                sink="MainActivity.kt",
                context="MAIN_ACTIVITY_LINE_CEILING",
                message=(
                    f"MainActivity.kt has {line_count} lines, exceeding ceiling "
                    f"of {ceiling} lines (+{line_count - ceiling})"
                ),
            )
        ]
    return line_count, []


def analyze_raw_prefs_and_key_guard(
    src: str,
    file_label: str,
    *,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Enforce RAW_PREFS_AND_KEY_GUARD on production Kotlin sources outside NoopPrefs.kt:
    - forbid literal `"noop_prefs"` (in `getSharedPreferences(...)` or local aliases),
    - forbid passing a `*.KEY` constant as the first argument to `getSharedPreferences(...)`, and
    - forbid duplicating raw `"noop.lastDeviceAddress"` outside `NoopPrefs.kt`."""
    if file_label == NOOP_PREFS_REL or file_label.endswith("/NoopPrefs.kt") or file_label == "NoopPrefs.kt":
        return []

    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens
    n = len(tokens)
    violations: List[kl.Violation] = []
    flagged_string_indices: Set[int] = set()

    i = 0
    while i < n:
        if unit.is_in_import(i):
            i += 1
            continue
        t = tokens[i]
        # 1. Inspect `getSharedPreferences(<first_arg>, ...)` calls
        if (
            t.kind == "IDENT"
            and t.value == "getSharedPreferences"
            and i + 1 < n
            and tokens[i + 1].kind == "SYMBOL"
            and tokens[i + 1].value == "("
        ):
            p_end = kl.match_balanced(tokens, i + 1, "(", ")")
            # Find first argument token slice (up to top-level comma or closing paren)
            arg_start = i + 2
            arg_end = arg_start
            depth = 0
            while arg_end < p_end:
                at = tokens[arg_end]
                if at.kind == "SYMBOL":
                    if at.value in ("(", "[", "{"):
                        depth += 1
                    elif at.value in (")", "]", "}"):
                        depth = max(0, depth - 1)
                    elif depth == 0 and at.value == ",":
                        break
                arg_end += 1
            # Skip optional named argument prefix `name =`
            expr_start = arg_start
            if (
                expr_start + 1 < arg_end
                and tokens[expr_start].kind == "IDENT"
                and tokens[expr_start + 1].kind == "SYMBOL"
                and tokens[expr_start + 1].value == "="
            ):
                expr_start += 2
            expr_len = arg_end - expr_start
            if expr_len == 1 and tokens[expr_start].kind == "STRING":
                lit = unit.string_literal_at(expr_start)
                if lit == "noop_prefs":
                    flagged_string_indices.add(expr_start)
                    ctx = unit.enclosing_callable(i)
                    violations.append(
                        kl.Violation(
                            file=file_label,
                            line=tokens[expr_start].line,
                            code="RAW_PREFS_AND_KEY_GUARD",
                            sink='getSharedPreferences("noop_prefs")',
                            context=ctx,
                            message=(
                                'Raw literal "noop_prefs" passed to getSharedPreferences(...); '
                                "use NoopPrefs.NAME or NoopPrefs.of(context)"
                            ),
                        )
                    )
            elif (
                expr_len >= 3
                and tokens[arg_end - 1].kind == "IDENT"
                and tokens[arg_end - 1].value == "KEY"
                and tokens[arg_end - 2].kind == "SYMBOL"
                and tokens[arg_end - 2].value == "."
            ):
                arg_expr = "".join(tok.value for tok in tokens[expr_start:arg_end])
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=tokens[arg_end - 1].line,
                        code="RAW_PREFS_AND_KEY_GUARD",
                        sink=f"getSharedPreferences({arg_expr})",
                        context=ctx,
                        message=(
                            f"SharedPreferences store name uses key constant {arg_expr} in "
                            f"getSharedPreferences(...); pass the store file constant (e.g. *.PREFS) instead"
                        ),
                    )
                )
        # 2. Catch raw `"noop_prefs"` aliases and duplicate `"noop.lastDeviceAddress"` literals
        if t.kind == "STRING" and i not in flagged_string_indices:
            lit = unit.string_literal_at(i)
            if lit == "noop_prefs":
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="RAW_PREFS_AND_KEY_GUARD",
                        sink='"noop_prefs"',
                        context=ctx,
                        message='Raw "noop_prefs" literal outside NoopPrefs.kt; use NoopPrefs.NAME or NoopPrefs.of(context)',
                    )
                )
            elif lit == "noop.lastDeviceAddress":
                ctx = unit.enclosing_callable(i)
                violations.append(
                    kl.Violation(
                        file=file_label,
                        line=t.line,
                        code="RAW_PREFS_AND_KEY_GUARD",
                        sink='"noop.lastDeviceAddress"',
                        context=ctx,
                        message='Duplicate raw "noop.lastDeviceAddress" literal outside NoopPrefs.kt; use NoopPrefs.KEY_LAST_DEVICE_ADDR',
                    )
                )
        i += 1
    return violations


def _decl_token_span(tokens: Sequence[kl.Token], kw_idx: int) -> int:
    """Return exclusive end token index covering a class/object/interface declaration and its body."""
    n = len(tokens)
    j = kw_idx + 2
    while j < n:
        t = tokens[j]
        if t.kind == "SYMBOL":
            if t.value == "(":
                j = kl.match_balanced(tokens, j, "(", ")") + 1
                continue
            if t.value == "<":
                j = kl.match_balanced(tokens, j, "<", ">") + 1
                continue
            if t.value == "{":
                return kl.match_balanced(tokens, j, "{", "}") + 1
            if t.value == ";":
                return j + 1
        elif t.kind == "IDENT" and t.value in (
            "class",
            "object",
            "interface",
            "fun",
            "val",
            "var",
            "typealias",
            "internal",
            "private",
            "public",
            "protected",
            "sealed",
            "data",
            "enum",
            "abstract",
        ):
            # Visibility modifier immediately preceding `constructor` belongs to the primary
            # constructor header (`class Foo private constructor(...) { ... }`), not a new decl.
            if (
                t.value in ("private", "internal", "public", "protected")
                and j + 1 < n
                and tokens[j + 1].kind == "IDENT"
                and tokens[j + 1].value == "constructor"
            ):
                j += 2
                continue
            # Body-less declaration ended before the next top-level modifier/declaration.
            return j
        j += 1
    return j


def check_ble_dead_internal_impls(
    android_root: Path,
    *,
    cache: Optional[kl.KotlinFileCache] = None,
    required_impls: Optional[Dict[str, Tuple[Tuple[str, str], ...]]] = None,
) -> List[kl.Violation]:
    """Enforce BLE_DEAD_INTERNAL_IMPL: every symbol in BLE_REQUIRED_INTERNAL_IMPLS must have
    >= 1 non-declaration production reference across `:ble-*` and `:app`."""
    file_cache = cache if cache is not None else kl.KotlinFileCache()
    targets = BLE_REQUIRED_INTERNAL_IMPLS if required_impls is None else required_impls
    prod_files = enumerate_ble_production_kt_files(android_root)
    lexed_files: List[Tuple[str, kl.LexedKotlin]] = []
    for path in prod_files:
        rel = path.relative_to(android_root).as_posix()
        lexed_files.append((rel, file_cache.get(path, rel)))

    # Map each required symbol to its declaration location and body span in its owning module.
    decls: Dict[Tuple[str, str], Tuple[str, int, int, int]] = {}  # (mod, name) -> (rel, line, start_idx, end_idx)
    required_names_by_mod: Dict[str, Set[Tuple[str, str]]] = {
        mod: set(entries) for mod, entries in targets.items()
    }
    for rel, unit in lexed_files:
        mod_name = rel.split("/", 1)[0]
        mod_reqs = required_names_by_mod.get(mod_name)
        if not mod_reqs or "/src/main/" not in f"/{rel}":
            continue
        tokens = unit.tokens
        tn = len(tokens)
        for idx, tok in enumerate(tokens):
            if (
                tok.kind == "IDENT"
                and tok.value in ("class", "object", "interface")
                and idx + 1 < tn
                and tokens[idx + 1].kind == "IDENT"
            ):
                key = (tok.value, tokens[idx + 1].value)
                if key in mod_reqs:
                    decls[(mod_name, tokens[idx + 1].value)] = (
                        rel,
                        tok.line,
                        idx,
                        _decl_token_span(tokens, idx),
                    )

    # Count non-import, non-declaration production references across all `:ble-*` and `:app` files.
    watched_names: Set[str] = {name for _, name in decls}
    ref_counts: Counter[Tuple[str, str]] = Counter()
    if watched_names:
        for rel, unit in lexed_files:
            tokens = unit.tokens
            # Find package header end so `package ...` tokens never count as references.
            pkg_end = 0
            if tokens and tokens[0].kind == "IDENT" and tokens[0].value == "package":
                pkg_end = 1
                while pkg_end < len(tokens) and (
                    tokens[pkg_end].kind == "IDENT"
                    or (tokens[pkg_end].kind == "SYMBOL" and tokens[pkg_end].value == ".")
                ):
                    pkg_end += 1
            for idx, tok in enumerate(tokens):
                if idx < pkg_end or unit.is_in_import(idx):
                    continue
                if tok.kind == "IDENT" and tok.value in watched_names:
                    for (mod_name, sym_name), (decl_rel, _line, d_start, d_end) in decls.items():
                        if sym_name != tok.value:
                            continue
                        if rel == decl_rel and d_start <= idx < d_end:
                            continue
                        ref_counts[(mod_name, sym_name)] += 1

    violations: List[kl.Violation] = []
    for mod_name, entries in targets.items():
        for decl_kind, decl_name in entries:
            decl_info = decls.get((mod_name, decl_name))
            if decl_info is None:
                continue
            decl_rel, decl_line, _, _ = decl_info
            if ref_counts[(mod_name, decl_name)] < 1:
                violations.append(
                    kl.Violation(
                        file=decl_rel,
                        line=decl_line,
                        code="BLE_DEAD_INTERNAL_IMPL",
                        sink=decl_name,
                        context=mod_name,
                        message=(
                            f"Internal {decl_kind} {decl_name} in :{mod_name} has 0 non-declaration "
                            f"production references across :ble-* and :app (dead scaffold)"
                        ),
                    )
                )
    return violations


def analyze_no_simple_date_format_daykey(
    src: str,
    file_label: str,
    *,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Enforce NO_SIMPLE_DATE_FORMAT_DAYKEY: forbid `SimpleDateFormat("yyyy-MM-dd", ...)`
    construction under `app/src/main/**/*.kt`; callers must use `com.noop.core.DayKey`."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens
    n = len(tokens)

    sdf_aliases: Set[str] = {"SimpleDateFormat"}
    for imp in unit.imports:
        parts = imp.parts
        if parts and parts[-1] == "SimpleDateFormat":
            sdf_aliases.add(imp.alias or "SimpleDateFormat")

    violations: List[kl.Violation] = []
    i = 0
    while i < n:
        if unit.is_in_import(i):
            i += 1
            continue
        t = tokens[i]
        if (
            t.kind == "IDENT"
            and t.value in sdf_aliases
            and i + 1 < n
            and tokens[i + 1].kind == "SYMBOL"
            and tokens[i + 1].value == "("
        ):
            p_end = kl.match_balanced(tokens, i + 1, "(", ")")
            arg_start = i + 2
            arg_end = arg_start
            depth = 0
            while arg_end < p_end:
                at = tokens[arg_end]
                if at.kind == "SYMBOL":
                    if at.value in ("(", "[", "{"):
                        depth += 1
                    elif at.value in (")", "]", "}"):
                        depth = max(0, depth - 1)
                    elif depth == 0 and at.value == ",":
                        break
                arg_end += 1
            expr_start = arg_start
            if (
                expr_start + 1 < arg_end
                and tokens[expr_start].kind == "IDENT"
                and tokens[expr_start + 1].kind == "SYMBOL"
                and tokens[expr_start + 1].value == "="
            ):
                expr_start += 2
            if arg_end - expr_start == 1 and tokens[expr_start].kind == "STRING":
                if unit.string_literal_at(expr_start) == "yyyy-MM-dd":
                    ctx = unit.enclosing_callable(i)
                    violations.append(
                        kl.Violation(
                            file=file_label,
                            line=t.line,
                            code="NO_SIMPLE_DATE_FORMAT_DAYKEY",
                            sink='SimpleDateFormat("yyyy-MM-dd")',
                            context=ctx,
                            message=(
                                'SimpleDateFormat("yyyy-MM-dd", ...) is forbidden in app/src/main; '
                                "use thread-safe com.noop.core.DayKey instead"
                            ),
                        )
                    )
            i = p_end + 1
            continue
        i += 1
    return violations


def _find_suspend_fun_spans(tokens: Sequence[kl.Token]) -> List[Tuple[int, int, str]]:
    """Find `(body_start, body_end, name)` spans for all `suspend fun` declarations,
    including nested local `suspend fun`s inside composables or helpers."""
    spans: List[Tuple[int, int, str]] = []
    n = len(tokens)
    i = 0
    while i < n:
        if tokens[i].kind == "IDENT" and tokens[i].value == "fun":
            k = i - 1
            is_suspend = False
            steps = 0
            while k >= 0 and steps < 10:
                tk = tokens[k]
                if tk.kind == "SYMBOL" and tk.value in ("{", "}", ";", ")"):
                    break
                if tk.kind == "IDENT" and tk.value == "suspend":
                    is_suspend = True
                    break
                k -= 1
                steps += 1
            if is_suspend:
                j = i + 1
                if j < n and tokens[j].kind == "SYMBOL" and tokens[j].value == "<":
                    j = kl.match_balanced(tokens, j, "<", ">") + 1
                name = ""
                while j < n and not (tokens[j].kind == "SYMBOL" and tokens[j].value == "("):
                    if tokens[j].kind == "IDENT":
                        name = tokens[j].value
                    j += 1
                if j < n and name:
                    p_end = kl.match_balanced(tokens, j, "(", ")")
                    m = p_end + 1
                    while m < n and not (tokens[m].kind == "SYMBOL" and tokens[m].value in ("{", "=")):
                        if tokens[m].kind == "IDENT" and tokens[m].value in (
                            "fun",
                            "val",
                            "var",
                            "class",
                            "object",
                            "interface",
                        ):
                            break
                        m += 1
                    if m < n and tokens[m].kind == "SYMBOL" and tokens[m].value == "{":
                        b_end = kl.match_balanced(tokens, m, "{", "}")
                        spans.append((m + 1, b_end, name))
                    elif m < n and tokens[m].kind == "SYMBOL" and tokens[m].value == "=":
                        expr_end = m + 1
                        bd = 0
                        pd = 0
                        while expr_end < n:
                            et = tokens[expr_end]
                            if et.kind == "SYMBOL":
                                if et.value == "{":
                                    bd += 1
                                elif et.value == "}":
                                    if bd == 0:
                                        break
                                    bd -= 1
                                elif et.value == "(":
                                    pd += 1
                                elif et.value == ")":
                                    pd = max(0, pd - 1)
                                elif bd == 0 and pd == 0 and et.value == ";":
                                    break
                            elif (
                                bd == 0
                                and pd == 0
                                and et.kind == "IDENT"
                                and et.value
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
                                    "return",
                                    "for",
                                    "while",
                                    "throw",
                                )
                            ):
                                break
                            expr_end += 1
                        spans.append((m + 1, expr_end, name))
        i += 1
    return spans


def find_suspend_run_catching_hits(
    src: str,
    file_label: str,
    *,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[Tuple[int, str]]:
    """Return `(line, suspend_fun_name)` for every raw `runCatching` invocation inside a
    `suspend fun` body in a Kotlin source file."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens
    n = len(tokens)
    spans = _find_suspend_fun_spans(tokens)
    if not spans:
        return []

    rc_aliases: Set[str] = {"runCatching"}
    for imp in unit.imports:
        parts = imp.parts
        if parts and parts[-1] == "runCatching":
            rc_aliases.add(imp.alias or "runCatching")

    hits: List[Tuple[int, str]] = []
    for i, t in enumerate(tokens):
        if unit.is_in_import(i):
            continue
        if (
            t.kind == "IDENT"
            and t.value in rc_aliases
            and i + 1 < n
            and tokens[i + 1].kind == "SYMBOL"
            and tokens[i + 1].value in ("{", "(")
            and not (i > 0 and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value == "@")
        ):
            for s, e, fn_name in spans:
                if s <= i < e:
                    hits.append((t.line, fn_name))
                    break
    return hits


def check_suspend_run_catching_ratchet(
    android_root: Path,
    *,
    ceiling: int = SUSPEND_RUN_CATCHING_CEILING,
    cache: Optional[kl.KotlinFileCache] = None,
) -> Tuple[int, List[kl.Violation]]:
    """Enforce SUSPEND_RUN_CATCHING monotonic ratchet across `app/src/main/**/*.kt`."""
    file_cache = cache if cache is not None else kl.KotlinFileCache()
    app_main = android_root / "app" / "src" / "main"
    if not app_main.is_dir():
        return 0, []

    all_hits: List[Tuple[str, int, str]] = []
    for lang in ("java", "kotlin"):
        lang_dir = app_main / lang
        if not lang_dir.is_dir():
            continue
        for kt in sorted(lang_dir.rglob("*.kt")):
            rel = kt.relative_to(android_root).as_posix()
            unit = file_cache.get(kt, rel)
            for line, fn_name in find_suspend_run_catching_hits(unit.source, rel, lexed=unit):
                all_hits.append((rel, line, fn_name))

    total = len(all_hits)
    if total > ceiling:
        sample = ", ".join(f"{rel}:{ln}({fn})" for rel, ln, fn in all_hits[:5])
        return total, [
            kl.Violation(
                file="app/src/main",
                line=1,
                code="SUSPEND_RUN_CATCHING",
                sink="runCatching",
                context="SUSPEND_RUN_CATCHING",
                message=(
                    f"Found {total} raw runCatching calls inside suspend funs in app/src/main, "
                    f"exceeding monotonic ratchet ceiling of {ceiling} (+{total - ceiling}); "
                    f"use com.noop.core.runCatchingCancellable instead (sample: {sample})"
                ),
            )
        ]
    return total, []


def analyze_no_non_ui_to_forge_import(
    src: str,
    file_label: str,
    *,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[kl.Violation]:
    """Enforce NO_NON_UI_TO_FORGE_IMPORT (baseline = 0): non-UI production packages under
    `app/src/main/java/com/noop/{ble,core,data,...}/` must never import or reference
    `com.noop.ui.forge.*`."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    tokens = unit.tokens
    n = len(tokens)
    violations: List[kl.Violation] = []

    for imp in unit.imports:
        if len(imp.parts) >= 4 and imp.parts[:4] == ("com", "noop", "ui", "forge"):
            violations.append(
                kl.Violation(
                    file=file_label,
                    line=imp.line,
                    code="NO_NON_UI_TO_FORGE_IMPORT",
                    sink=f"import:{imp.fqn}",
                    context="<import>",
                    message=(
                        f"Forbidden non-UI import of {imp.fqn}; extract shared domain/prefs helpers "
                        f"out of com.noop.ui.forge instead"
                    ),
                )
            )

    i = 0
    while i + 6 < n:
        if unit.is_in_import(i):
            i += 1
            continue
        if (
            tokens[i].kind == "IDENT"
            and tokens[i].value == "com"
            and tokens[i + 1].kind == "SYMBOL"
            and tokens[i + 1].value == "."
            and tokens[i + 2].kind == "IDENT"
            and tokens[i + 2].value == "noop"
            and tokens[i + 3].kind == "SYMBOL"
            and tokens[i + 3].value == "."
            and tokens[i + 4].kind == "IDENT"
            and tokens[i + 4].value == "ui"
            and tokens[i + 5].kind == "SYMBOL"
            and tokens[i + 5].value == "."
            and tokens[i + 6].kind == "IDENT"
            and tokens[i + 6].value == "forge"
            and not (i > 0 and tokens[i - 1].kind == "SYMBOL" and tokens[i - 1].value == ".")
        ):
            j = i + 7
            parts = ["com", "noop", "ui", "forge"]
            while (
                j + 1 < n
                and tokens[j].kind == "SYMBOL"
                and tokens[j].value == "."
                and tokens[j + 1].kind == "IDENT"
            ):
                parts.append(tokens[j + 1].value)
                j += 2
            fqn = ".".join(parts)
            ctx = unit.enclosing_callable(i)
            violations.append(
                kl.Violation(
                    file=file_label,
                    line=tokens[i].line,
                    code="NO_NON_UI_TO_FORGE_IMPORT",
                    sink=fqn,
                    context=ctx,
                    message=(
                        f"Forbidden non-UI reference to {fqn} in {ctx}; extract shared domain/prefs "
                        f"helpers out of com.noop.ui.forge instead"
                    ),
                )
            )
            i = j
            continue
        i += 1
    return violations


def find_non_ui_to_ui_imports(
    src: str,
    file_label: str,
    *,
    lexed: Optional[kl.LexedKotlin] = None,
) -> List[Tuple[int, str]]:
    """Return `(line, fqn)` for every `import com.noop.ui.*` statement in a Kotlin source file."""
    unit = lexed.with_label(file_label) if lexed is not None else kl.lex_kotlin(src, file_label)
    return [
        (imp.line, imp.fqn)
        for imp in unit.imports
        if len(imp.parts) >= 3 and imp.parts[:3] == ("com", "noop", "ui")
    ]


def check_non_ui_to_ui_import_ratchet(
    android_root: Path,
    *,
    ceiling: int = NON_UI_TO_UI_IMPORT_CEILING,
    cache: Optional[kl.KotlinFileCache] = None,
) -> Tuple[int, List[kl.Violation]]:
    """Enforce NON_UI_TO_UI_IMPORT monotonic ratchet across all `NON_UI_APP_PACKAGES` using the
    shared single-pass `KotlinFileCache`."""
    file_cache = cache if cache is not None else kl.KotlinFileCache()
    noop_root = android_root / "app" / "src" / "main" / "java" / "com" / "noop"
    if not noop_root.is_dir():
        return 0, []

    all_hits: List[Tuple[str, int, str]] = []
    for pkg in NON_UI_APP_PACKAGES:
        pkg_dir = noop_root / pkg
        if not pkg_dir.is_dir():
            continue
        for kt in sorted(pkg_dir.rglob("*.kt")):
            rel = kt.relative_to(android_root).as_posix()
            unit = file_cache.get(kt, rel)
            for line, fqn in find_non_ui_to_ui_imports(unit.source, rel, lexed=unit):
                all_hits.append((rel, line, fqn))

    total = len(all_hits)
    if total > ceiling:
        sample = ", ".join(f"{rel}:{ln}({fqn})" for rel, ln, fqn in all_hits[:5])
        return total, [
            kl.Violation(
                file="app/src/main/java/com/noop",
                line=1,
                code="NON_UI_TO_UI_IMPORT",
                sink="import com.noop.ui.*",
                context="NON_UI_TO_UI_IMPORT",
                message=(
                    f"Found {total} non-UI -> com.noop.ui.* imports across non-UI :app packages, "
                    f"exceeding monotonic ratchet ceiling of {ceiling} (+{total - ceiling}); "
                    f"extract shared stores/models out of com.noop.ui (sample: {sample})"
                ),
            )
        ]
    return total, []


def default_ble_file_rules(
    *,
    ui_baseline: Optional[Dict[Tuple[str, str, str], int]] = None,
    main_looper_baseline: Optional[Dict[Tuple[str, str, str], int]] = None,
) -> Tuple[KotlinFileRule, ...]:
    """Return the built-in RC-H4 per-file rules consuming pre-lexed `LexedKotlin` objects."""
    effective_ui = {} if ui_baseline is None else ui_baseline
    effective_main = {} if main_looper_baseline is None else main_looper_baseline
    return (
        KotlinFileRule(
            name="ble_ui_internal",
            predicate=lambda rel, unit: is_ui_source(rel, unit.tokens),
            check=lambda unit: analyze_ble_ui_source(
                unit.source, unit.file_label, baseline=effective_ui, lexed=unit
            ),
        ),
        KotlinFileRule(
            name="ble_actor_main_looper",
            predicate=lambda rel, _unit: is_ble_actor_file(rel) or rel.endswith("/com/noop/NoopApplication.kt"),
            check=lambda unit: analyze_ble_main_looper_source(
                unit.source, unit.file_label, baseline=effective_main, lexed=unit
            ),
        ),
        KotlinFileRule(
            name="ble_actor_and_timer",
            predicate=lambda rel, _unit: is_ble_actor_file(rel),
            check=lambda unit: analyze_ble_actor_and_timer_source(
                unit.source, unit.file_label, lexed=unit
            ),
        ),
        KotlinFileRule(
            name="ble_watchdog_clock",
            predicate=lambda rel, _unit: is_ble_watchdog_clock_file(rel),
            check=lambda unit: analyze_ble_watchdog_clock(
                unit.source, unit.file_label, lexed=unit
            ),
        ),
        KotlinFileRule(
            name="raw_prefs_and_key_guard",
            predicate=lambda rel, _unit: "/src/main/" in f"/{rel}" and not rel.endswith("/NoopPrefs.kt"),
            check=lambda unit: analyze_raw_prefs_and_key_guard(
                unit.source, unit.file_label, lexed=unit
            ),
        ),
        KotlinFileRule(
            name="no_simple_date_format_daykey",
            predicate=lambda rel, _unit: rel.startswith("app/src/main/"),
            check=lambda unit: analyze_no_simple_date_format_daykey(
                unit.source, unit.file_label, lexed=unit
            ),
        ),
        KotlinFileRule(
            name="no_non_ui_to_forge_import",
            predicate=lambda rel, _unit: is_non_ui_app_file(rel),
            check=lambda unit: analyze_no_non_ui_to_forge_import(
                unit.source, unit.file_label, lexed=unit
            ),
        ),
    )


def scan_ble_targets(
    android_root: Path = ANDROID_ROOT,
    *,
    facade_ceiling: int = BLE_FACADE_LINE_CEILING,
    main_activity_ceiling: int = MAIN_ACTIVITY_LINE_CEILING,
    suspend_run_catching_ceiling: int = SUSPEND_RUN_CATCHING_CEILING,
    non_ui_to_ui_import_ceiling: int = NON_UI_TO_UI_IMPORT_CEILING,
    ui_baseline: Optional[Dict[Tuple[str, str, str], int]] = None,
    main_looper_baseline: Optional[Dict[Tuple[str, str, str], int]] = None,
    cache: Optional[kl.KotlinFileCache] = None,
    extra_rules: Sequence[KotlinFileRule] = (),
) -> Dict[str, object]:
    """Run RC-H4 BLE module graph, visibility, facade, clock, boundary, and registered rules."""
    file_cache = cache if cache is not None else kl.KotlinFileCache()
    violations: List[kl.Violation] = []

    facade_path = android_root / BLE_FACADE_REL
    facade_lexed = file_cache.get(facade_path, BLE_FACADE_REL) if facade_path.is_file() else None
    facade_lines, size_v = check_ble_facade_size(
        facade_path, BLE_FACADE_REL, ceiling=facade_ceiling, lexed=facade_lexed
    )
    violations.extend(size_v)
    violations.extend(check_ble_facade_state(facade_path, BLE_FACADE_REL, lexed=facade_lexed))

    main_activity_path = android_root / MAIN_ACTIVITY_REL
    main_activity_lexed = (
        file_cache.get(main_activity_path, MAIN_ACTIVITY_REL) if main_activity_path.is_file() else None
    )
    main_activity_lines, main_size_v = check_main_activity_size(
        main_activity_path, MAIN_ACTIVITY_REL, ceiling=main_activity_ceiling, lexed=main_activity_lexed
    )
    violations.extend(main_size_v)

    violations.extend(check_ble_graph_and_visibility(android_root, cache=file_cache))
    violations.extend(check_ble_dead_internal_impls(android_root, cache=file_cache))

    scanned_paths = enumerate_ble_production_kt_files(android_root)
    if not scanned_paths:
        violations.append(
            kl.Violation(
                file=str(android_root),
                line=1,
                code="BLE_MISSING_TARGET",
                sink="android_root",
                context="BLE_SCAN",
                message=f"No production Kotlin sources found under {android_root}",
            )
        )

    rules: Tuple[KotlinFileRule, ...] = (
        *default_ble_file_rules(ui_baseline=ui_baseline, main_looper_baseline=main_looper_baseline),
        *REGISTERED_ARCH_RULES,
        *extra_rules,
    )

    scanned_rels: List[str] = []
    for path in scanned_paths:
        rel = path.relative_to(android_root).as_posix()
        scanned_rels.append(rel)
        unit = file_cache.get(path, rel)
        for rule in rules:
            if rule.predicate(rel, unit):
                violations.extend(rule.check(unit))

    suspend_rc_count, suspend_rc_v = check_suspend_run_catching_ratchet(
        android_root, ceiling=suspend_run_catching_ceiling, cache=file_cache
    )
    violations.extend(suspend_rc_v)

    non_ui_to_ui_count, non_ui_to_ui_v = check_non_ui_to_ui_import_ratchet(
        android_root, ceiling=non_ui_to_ui_import_ceiling, cache=file_cache
    )
    violations.extend(non_ui_to_ui_v)

    return {
        "ble_scanned_files": scanned_rels,
        "ble_facade_line_count": facade_lines,
        "ble_facade_line_ceiling": facade_ceiling,
        "main_activity_line_count": main_activity_lines,
        "main_activity_line_ceiling": main_activity_ceiling,
        "suspend_run_catching_count": suspend_rc_count,
        "suspend_run_catching_ceiling": suspend_run_catching_ceiling,
        "non_ui_to_ui_import_count": non_ui_to_ui_count,
        "non_ui_to_ui_import_ceiling": non_ui_to_ui_import_ceiling,
        "ble_violation_count": len(violations),
        "ble_violations": [v.to_dict() for v in violations],
        "status": "PASS" if not violations else "FAIL",
    }
