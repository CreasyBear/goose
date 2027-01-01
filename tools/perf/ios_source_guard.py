#!/usr/bin/env python3
"""R6 iOS static source guard: the iOS mirror of `p07_main_thread.py`, a regex/line scanner with no Swift parser.

Rules (R6-UNIFIED-IOS-ARCHITECTURE.md §6.0):
  1. No GRDB read/write/execute/fetch or synchronous mutating `BiohackStore` call inside a `@MainActor` type, a `View`
     or a UIKit view/controller in `GooseiOS*/`, including `extension`s of such a type in any scanned file, or inside a
     `@MainActor func`, `@MainActor in` closure or `MainActor.run` block of any type; an awaited call on the
     `actor BiohackStore` is allowed. Closure (`{ db in`, `{ try $0.execute(`) and function-reference
     (`.read(countRows)`) forms both count.
  2. No `TimelineView(.animation ...)` without `paused:`, or with a literal `paused: false`, in `GooseiOS*/`.
  3. Bundle ids, `bundleIdPrefix`/`BUNDLE_ID_PREFIX` and App Group ids in YAML, plist, `Config/*.xcconfig` and JSON
     are lowercase ASCII (SideStore `code: 35`); keys match case-insensitively and build-setting macros are skipped.
     In `altstore-source.json` the source `identifier`, every `bundleIdentifier`, every `appPermissions.entitlements`
     entry and any `group.` string are lowercase too.
     A spec that sets `bundleIdPrefix` must give every target an explicit `PRODUCT_BUNDLE_IDENTIFIER`, because
     XcodeGen otherwise derives `<prefix>.<TargetName>`, which keeps the target name's capitals.
  4. `Packages/GooseBiohack` and `Packages/GooseAppState` sources stay pure Swift: no `TimeZone.current`,
     `Calendar.current`, `.autoupdatingCurrent`, `NSTimeZone.local`/`.system`/`.default`, `DateFormatter()` (its zone
     and locale default to the host's), `Locale.current`, `Bundle.module`, Apple UI/device framework or `os`/`os.log`/`OSLog` import;
     `GooseAppState` also never imports GRDB.
  5. No `-configuration Debug` in `scripts/ios_package_unsigned.sh`, any `.github/workflows/ios*.yml`, or any other
     script/workflow that makes an `.ipa`, and every `xcodebuild -scheme` build or archive there names
     `-configuration Release` literally. A Simulator `xcodebuild test` / `test-without-building` builds no IPA and may
     leave the configuration to the scheme. One violation per offending command, however many lines it spans.
  6. Strap writes go through one gate: in `GooseiOS*/`, `.writeValue(` appears only inside `BLEManager.send` (which
     applies the forbidden-opcode and D43 opt-in policy) or at its two fixed-frame sites in `BLEManager.swift`, the
     WHOOP 4.0 `GET_BATTERY_LEVEL` bond (`Data(bondFrame)`) and the 5/MG client hello (`Data(hello)`). In `send` the
     write must follow an enforced policy check at the top of the body (`guard …refusal(…) == nil else { return }` or
     `if let r = …refusal(…) { …; return }`) and sit in no closure, loop or nested `func`; in the delegate callback a fixed
     frame sits in no closure and no loop but the characteristic walk, and its name has exactly one binding there.
     When the check passes `isVerifiedDisableWrite: verifiedDisable`, that flag is the one binding
     `let verifiedDisable = FeatureFlagWriteGate.admitsDisableWrite(opcode: command.rawValue, payload: payload, …)` at
     the top of `send`, before the check; any other binding of the name (`let verifiedDisable = true`) voids the gate.
  7. No `@_spi` imports in `Packages/` or `GooseiOS*/`.
  8. No `-suppress-warnings` in `.unsafeFlags(...)` in SwiftPM manifests under `noop-android/`.
Paths that do not exist yet are skipped, so the guard passes before the iOS app lands.
"""

from __future__ import annotations

import argparse
import json
import os
import re
from dataclasses import asdict, dataclass
from fnmatch import filter as match_names
from pathlib import Path
from typing import Iterator, List, Optional, Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]


@dataclass(frozen=True)
class Violation:
    file: str
    line: int
    rule: str
    message: str


def strip_swift(text: str, *, keep_strings: bool = False) -> str:
    """Blank out comments and, by default, string contents, preserving offsets and line numbers."""
    out: List[str] = []
    i, n = 0, len(text)
    block = 0  # Swift block comments nest
    in_str: Optional[str] = None  # Closing delimiter, including any raw-string hashes.
    escape = "\\"
    while i < n:
        c = text[i]
        if block:
            if text.startswith("/*", i):
                block += 1; out.append("  "); i += 2
            elif text.startswith("*/", i):
                block -= 1; out.append("  "); i += 2
            else:
                out.append("\n" if c == "\n" else " "); i += 1
        elif in_str:
            if text.startswith(in_str, i):
                out.append(in_str); i += len(in_str); in_str = None
            elif text.startswith(escape, i) and i + len(escape) < n:
                end = i + len(escape) + 1
                out.append(text[i:end] if keep_strings else " " * len(escape) + ("\n" if text[end - 1] == "\n" else " "))
                i = end
            else:
                out.append(c if keep_strings or c == "\n" else " "); i += 1
        elif text.startswith("//", i):
            j = text.find("\n", i)
            j = n if j < 0 else j
            out.append(" " * (j - i)); i = j
        elif text.startswith("/*", i):
            block = 1; out.append("  "); i += 2
        elif c in '#"':
            j = i
            while j < n and text[j] == "#":
                j += 1
            if j < n and text[j] == '"':
                quote = '"""' if text.startswith('"""', j) else '"'
                in_str, escape = quote + text[i:j], "\\" + text[i:j]
                j += len(quote)
            out.append(text[i:j]); i = j
        else:
            out.append(c); i += 1
    return "".join(out)


def _rel(path: Path, root: Path) -> str:
    return path.relative_to(root).as_posix()


def _ios_dirs(root: Path) -> List[Path]:
    android = root / "noop-android"
    return sorted(p for p in android.glob("GooseiOS*") if p.is_dir()) if android.is_dir() else []


def _source_files(root: Path, pattern: str) -> Iterator[Path]:
    for directory, subdirs, files in os.walk(root):
        subdirs[:] = sorted(d for d in subdirs if d not in (".build", ".gradle", "build"))
        yield from (Path(directory) / name for name in sorted(match_names(files, pattern)))


# Rule 1 ---------------------------------------------------------------------------------------------------------

# Matched over the whole comment/string-stripped file, so a call split across lines (`pool\n.read`) still counts.
DB_SINK_RE = re.compile(
    r"\b(?:dbPool|dbQueue)\s*\.\s*(?:read|write)\b"
    r"|(?:\b\w+\s*)?\.\s*(?:read|write|unsafeRead|writeWithoutTransaction)\s*\{\s*(?:\w+\s+)?in\b"
    # GRDB's function-reference `.read(fn)` / `.write(fn)` / `.unsafeRead(fn)` / `.writeWithoutTransaction(fn)` are
    # throwing methods (`try` / `try?` / `try!`); requiring `try` avoids false positives on non-throwing in-memory
    # helpers like `snapshots.read(day)` or `GooseStrapStatus.read(live)`.
    r"|\btry[?!]?\s+(?:await\s+)?(?:[\w?!]+\s*\.\s*)+(?:read|write|unsafeRead|writeWithoutTransaction)\s*\(\s*\w+\s*\)"
    # GRDB-only names, so any closure or argument form counts (`inDatabase { try Dose.deleteAll($0) }`).
    r"|\.\s*(?:inDatabase|unsafeReentrant(?:Read|Write))\s*[({]"
    r"|(?:\bdb|\$0)\s*\.\s*execute\s*\("
    r"|\.\s*fetch(?:All|One|Count|Set|Cursor)\s*\("
    r"|\b\w*[Bb]iohackStore\w*\s*\.\s*(?:insert|update|upsert|delete|remove|save|write|commit|record|log|undo|restore|migrate|import)\w*\s*\("
)
# An awaited call on the `actor BiohackStore` hops off main, so it is allowed; GRDB sinks are always flagged.
AWAITED_RE = re.compile(r"\bawait\s+(?:try[?!]?\s+)?(?:\w+\s*\.\s*)*$")
TYPE_DECL_RE = re.compile(r"\b(?P<kind>class|struct|enum|actor|extension)\s+(?P<name>[A-Za-z_][\w.]*)(?P<rest>[^{;]*)\{")
# The attributes and modifiers written right before a declaration (looked up in the text that precedes it).
DECL_PREFIX_RE = re.compile(r"(?:@\w+(?:\s*\([^()]*\))?\s*|\b(?:public|private|fileprivate|internal|open|final|nonisolated|indirect)\s+)*\Z")
MAIN_ACTOR_ATTR_RE = re.compile(r"@MainActor\b")
# SwiftUI `View`/`App` and UIKit/AppKit view and controller classes are main-actor isolated without an attribute.
MAIN_ACTOR_BASE_RE = re.compile(r"\b(?:View|App|UI\w*(?:Controller|View|Responder)|NS\w*(?:ViewController|View))\b")
NOT_A_TYPE = {"func", "var", "let", "subscript", "init"}
# Main-actor code inside a type that is not itself main-actor isolated: an annotated method, an annotated closure, or
# a `MainActor.run`/`assumeIsolated` block. The match ends on the body's opening brace.
MAIN_ACTOR_MEMBER_RE = re.compile(
    r"@MainActor\b(?:\s*@\w+(?:\s*\([^()]*\))?)*\s*"
    r"(?:\b(?:public|private|fileprivate|internal|open|final|static|class|override|nonisolated|mutating)\s+)*"
    r"(?:func|init)\b[^{}]*\{"
    r"|\{(?=\s*(?:\[[^\]]*\]\s*)?@MainActor\b[^{}]*?\bin\b)"
    r"|\bMainActor\s*\.\s*(?:run|assumeIsolated)\s*(?:\([^()]*\)\s*)?\{")


def _brace_end(code: str, open_at: int) -> int:
    depth = 0
    for j in range(open_at, len(code)):
        if code[j] == "{":
            depth += 1
        elif code[j] == "}":
            depth -= 1
            if depth == 0:
                return j
    return len(code)


def _decls(code: str) -> Iterator[tuple]:
    """(kind, name, conformance text, prefix attributes, body start, body end) for every type/extension body."""
    for m in TYPE_DECL_RE.finditer(code):
        if m.group("name") in NOT_A_TYPE:
            continue
        prefix = DECL_PREFIX_RE.search(code[max(0, m.start() - 300):m.start()])
        open_at = m.end() - 1
        close_at = _brace_end(code, open_at)
        yield (m.group("kind"), m.group("name").split("<")[0], re.sub(r"\bwhere\b.*", "", m.group("rest"), flags=re.S),
               prefix.group(0) if prefix else "", open_at, close_at)


def _inherited(rest: str) -> List[str]:
    """Names after the `:` of a declaration (`struct V<T>: View, Equatable` -> ['View', 'Equatable'])."""
    rest = re.sub(r"^\s*<[^>]*>", "", rest)
    return re.findall(r"[A-Za-z_][\w.]*", rest.split(":", 1)[1]) if ":" in rest else []


def main_actor_types(codes: Sequence[str]) -> set:
    """Names of every @MainActor, View-like or main-actor-subclass type declared in the scanned files."""
    names: set = set()
    decls = [d for code in codes for d in _decls(code) if d[0] != "extension"]
    changed = True
    while changed:  # a subclass of a marked class is marked too
        changed = False
        for kind, name, rest, prefix, _, _ in decls:
            if name not in names and (MAIN_ACTOR_ATTR_RE.search(prefix)
                                      or any(MAIN_ACTOR_BASE_RE.fullmatch(b) or b in names for b in _inherited(rest))):
                names.add(name); changed = True
    return names


def check_main_actor_db(text: str, rel: str, marked: Optional[set] = None) -> List[Violation]:
    code = strip_swift(text)
    marked = marked if marked is not None else main_actor_types([code])
    regions = [(start, end) for kind, name, rest, prefix, start, end in _decls(code)
               if MAIN_ACTOR_ATTR_RE.search(prefix) or name in marked or name.split(".")[-1] in marked
               or any(MAIN_ACTOR_BASE_RE.fullmatch(b) or b in marked for b in _inherited(rest))
               or (kind == "extension" and MAIN_ACTOR_BASE_RE.fullmatch(name))]
    regions += [(m.end() - 1, _brace_end(code, m.end() - 1)) for m in MAIN_ACTOR_MEMBER_RE.finditer(code)]
    violations: List[Violation] = []
    for m in DB_SINK_RE.finditer(code):
        if not any(start < m.start() < end for start, end in regions):
            continue
        line_start = code.rfind("\n", 0, m.start()) + 1
        if "iohackStore" in m.group(0) and AWAITED_RE.search(code[line_start:m.start()]):
            continue
        sink = " ".join(m.group(0).split())
        violations.append(Violation(rel, code.count("\n", 0, m.start()) + 1, "IOS1",
                                    f"`{sink}` inside @MainActor code or a View: run it off main"))
    return violations


# Rule 2 ---------------------------------------------------------------------------------------------------------

TIMELINE_RE = re.compile(r"\bTimelineView\s*\(\s*\.animation\b")


def check_timeline_paused(text: str, rel: str) -> List[Violation]:
    code = strip_swift(text)
    violations: List[Violation] = []
    for m in TIMELINE_RE.finditer(code):
        start = code.index("(", m.start())
        depth, end = 0, len(code)
        for j in range(start, len(code)):
            if code[j] == "(":
                depth += 1
            elif code[j] == ")":
                depth -= 1
                if depth == 0:
                    end = j; break
        call = code[start:end]
        if not re.search(r"\bpaused\s*:", call) or re.search(r"\bpaused\s*:\s*false\b", call):
            violations.append(Violation(rel, code.count("\n", 0, m.start()) + 1, "IOS2",
                                        "TimelineView(.animation) without a live `paused:` (not `false`): "
                                        "gate it on scenePhase and Reduce Motion"))
    return violations


# Rule 3 ---------------------------------------------------------------------------------------------------------

# Matched case-insensitively as substrings, so `CFBundleIdentifier` and `ALTAppGroups` are covered.
ID_KEYS = ("PRODUCT_BUNDLE_IDENTIFIER", "AppGroupIdentifier", "ALTAppGroups", "application-groups", "bundleIdentifier",
           "bundleIdPrefix", "BUNDLE_ID_PREFIX", "APP_GROUP_ID")
MACRO_RE = re.compile(r"\$\([^)]*\)|\$\{[^}]*\}")
YML_KEY_RE = re.compile(r"^\s*-?\s*[\"']?(?P<key>[\w.\-]+)[\"']?\s*:\s*(?P<value>.*)$")
YML_ITEM_RE = re.compile(r"^\s*-\s*(?P<value>.+)$")
PLIST_ENTRY_RE = re.compile(r"<key>\s*([^<]*?)\s*</key>\s*(<array>.*?</array>|<string>.*?</string>)", re.S)
PLIST_STRING_RE = re.compile(r"<string>(.*?)</string>", re.S)


def _id_key(key: str) -> bool:
    return any(k.lower() in key.lower() for k in ID_KEYS)


def _uppercase_violation(value: str, rel: str, line: int, key: str) -> Optional[Violation]:
    literal = MACRO_RE.sub("", value.strip().strip("\"'"))
    if re.search(r"[A-Z]", literal):
        return Violation(rel, line, "IOS3", f"{key} `{value.strip()}` has uppercase letters: SideStore needs lowercase ids")
    return None


def check_ids_yml(text: str, rel: str) -> List[Violation]:
    violations: List[Violation] = []
    list_key: Optional[str] = None
    for lineno, line in enumerate(text.split("\n"), 1):
        line = re.sub(r"\s#.*$", "", line)
        item = YML_ITEM_RE.match(line)
        if list_key and item and ":" not in item.group("value"):
            v = _uppercase_violation(item.group("value"), rel, lineno, list_key)
            violations += [v] if v else []
            continue
        list_key = None
        m = YML_KEY_RE.match(line)
        if m and _id_key(m.group("key")):
            if m.group("value").strip():
                for part in m.group("value").strip().strip("[]").split(","):
                    v = _uppercase_violation(part, rel, lineno, m.group("key"))
                    violations += [v] if v else []
            else:
                list_key = m.group("key")
    return violations


YML_TARGET_RE = re.compile(r"^(?P<indent>\s+)(?P<name>[\w.\-]+)\s*:\s*$")


def check_prefix_targets(text: str, rel: str) -> List[Violation]:
    """With `bundleIdPrefix` set, each entry under top-level `targets:` must name its own PRODUCT_BUNDLE_IDENTIFIER."""
    lines = [re.sub(r"\s#.*$", "", l) for l in text.split("\n")]
    if not any(re.match(r"^\s*bundleIdPrefix\s*:", l) for l in lines):
        return []
    violations: List[Violation] = []
    in_targets, child, target, has_id = False, None, None, False

    def close() -> None:
        if target and not has_id:
            violations.append(Violation(rel, target[1], "IOS3",
                                        f"target `{target[0]}` has no PRODUCT_BUNDLE_IDENTIFIER: with bundleIdPrefix "
                                        "set, XcodeGen derives `<prefix>.<TargetName>`, which is not lowercase"))

    for lineno, line in enumerate(lines, 1):
        if not line.strip():
            continue
        if not line[0].isspace():
            close(); target = None
            in_targets = re.match(r"^targets\s*:\s*$", line) is not None
            continue
        if not in_targets:
            continue
        indent = len(line) - len(line.lstrip())
        child = indent if child is None else child
        m = YML_TARGET_RE.match(line)
        if indent == child and m:
            close(); target, has_id = (m.group("name"), lineno), False
        elif "PRODUCT_BUNDLE_IDENTIFIER" in line:
            has_id = True
    close()
    return violations


def check_ids_xcconfig(text: str, rel: str) -> List[Violation]:
    violations: List[Violation] = []
    for lineno, line in enumerate(text.split("\n"), 1):
        m = re.match(r"^\s*(?P<key>[A-Za-z_]\w*)(?:\[[^]]*\])?\s*=\s*(?P<value>.*?)\s*(?://.*)?$", line)
        if m and _id_key(m.group("key")):
            v = _uppercase_violation(m.group("value"), rel, lineno, m.group("key"))
            violations += [v] if v else []
    return violations


def check_ids_plist(text: str, rel: str) -> List[Violation]:
    violations: List[Violation] = []
    for m in PLIST_ENTRY_RE.finditer(text):
        if not _id_key(m.group(1)):
            continue
        for s in PLIST_STRING_RE.finditer(m.group(2)):
            v = _uppercase_violation(s.group(1), rel, text.count("\n", 0, m.start(2) + s.start()) + 1, m.group(1))
            violations += [v] if v else []
    return violations


def check_ids_json(text: str, rel: str) -> List[Violation]:
    try:
        data = json.loads(text)
    except ValueError as e:
        return [Violation(rel, 1, "IOS3", f"not valid JSON: {e}")]
    violations: List[Violation] = []

    def values(node: object) -> Iterator[str]:
        if isinstance(node, str):
            yield node
        elif isinstance(node, list):
            for x in node:
                yield from values(x)

    def walk(node: object) -> None:
        if isinstance(node, dict):
            for k, v in node.items():
                if _id_key(str(k)):
                    for s in values(v):
                        line = next((i for i, l in enumerate(text.split("\n"), 1) if s in l), 1)
                        found = _uppercase_violation(s, rel, line, str(k))
                        violations.extend([found] if found else [])
                walk(v)
        elif isinstance(node, list):
            for x in node:
                walk(x)

    walk(data)
    return violations


ALTSTORE_EXTRA_KEYS = ("identifier", "entitlements")


def check_altstore_ids(text: str, rel: str) -> List[Violation]:
    """Rule 3 for an AltStore / SideStore source: the generic JSON id keys, plus the keys only a source carries."""
    violations = check_ids_json(text, rel)
    try:
        data = json.loads(text)
    except ValueError:
        return violations
    seen = {(v.line, v.message) for v in violations}
    lines = text.split("\n")

    def flag(value: str, key: str) -> None:
        line = next((i for i, l in enumerate(lines, 1) if f'"{value}"' in l), 1)
        found = _uppercase_violation(value, rel, line, key)
        if found and (found.line, found.message) not in seen:
            seen.add((found.line, found.message))
            violations.append(found)

    def walk(node: object, key: str) -> None:
        if isinstance(node, dict):
            for k, v in node.items():
                walk(v, str(k))
        elif isinstance(node, list):
            for x in node:
                walk(x, key)
        elif isinstance(node, str) and (key in ALTSTORE_EXTRA_KEYS or node.lower().startswith("group.")):
            flag(node, key)

    walk(data, "")
    return violations


# Rule 4 ---------------------------------------------------------------------------------------------------------

PURE_PACKAGES = ("GooseBiohack", "GooseAppState")
# Plain `import os` exposes `Logger`/`os_log` too, so it is banned with `OSLog`/`os.log`.
FORBIDDEN_IMPORTS = ("SwiftUI", "UIKit", "AppKit", "Combine", "CoreBluetooth", "HealthKit", "OSLog", r"os\.log", "os")
PURE_API_RE = re.compile(r"\b(?:TimeZone|Calendar)\s*\.\s*(?:current|autoupdatingCurrent)\b"
                         r"|\b(?:TimeZone|Calendar)\s*\??\s*=\s*\.\s*(?:current|autoupdatingCurrent)\b"
                         r"|\bNSTimeZone\s*\.\s*(?:local|system|default)\b"
                         r"|\bDateFormatter\s*\("
                         r"|\bLocale\s*\.\s*current\b"
                         r"|\bBundle\s*\.\s*module\b")


def _import_re(modules: Sequence[str]) -> "re.Pattern[str]":
    return re.compile(r"^\s*(?:@\w+\s+)*import\s+(?:(?:typealias|struct|class|enum|protocol|let|var|func)\s+)?"
                      r"(" + "|".join(modules) + r")\b")


def check_pure_package(text: str, rel: str, package: str) -> List[Violation]:
    modules = FORBIDDEN_IMPORTS + (("GRDB",) if package == "GooseAppState" else ())
    import_re = _import_re(modules)
    violations: List[Violation] = []
    for lineno, line in enumerate(strip_swift(text).split("\n"), 1):
        m = import_re.match(line)
        if m:
            violations.append(Violation(rel, lineno, "IOS4", f"`import {m.group(1)}` in pure-Swift package {package}"))
        for api in PURE_API_RE.finditer(line):
            violations.append(Violation(rel, lineno, "IOS4",
                                        f"`{api.group(0)}` in {package}: inject the time zone, compile catalogs into Swift"))
    return violations


# Rule 5 ---------------------------------------------------------------------------------------------------------

PACKAGE_SCRIPT = "scripts/ios_package_unsigned.sh"
DEBUG_CONFIG_RE = re.compile(r"-configuration[\s=]+[\"']?debug\b", re.I)
RELEASE_CONFIG_RE = re.compile(r"-configuration[\s=]+[\"']?Release\b")
XCODEBUILD_RE = re.compile(r"\bxcodebuild\b")
YAML_ITEM_OR_KEY_RE = re.compile(r"^\s*(?:-\s|[\w-]+:(?:\s|$))")
SHELL_SEPARATOR_RE = re.compile(r"&&|\|\||;|(?<![|])\|(?![|])")


def _strip_shell_comment(line: str) -> str:
    """The line without a trailing shell comment: an unquoted `#` at the start or after whitespace (R6-04c-prep n1).
    A `#` inside quotes or a word (`a#b`, `${#x}`) is not a comment."""
    quote, k = None, 0
    while k < len(line):
        c = line[k]
        if c == "\\" and quote != "'":
            k += 2  # an escaped character, quoted or not
            continue
        if quote:
            quote = None if c == quote else quote
        elif c in "'\"":
            quote = c
        elif c == "#" and (k == 0 or line[k - 1] in " \t"):
            return line[:k].rstrip()
        k += 1
    return line


FOLDED_HEADER_RE = re.compile(r":\s*>[-+]?\d*\s*$")
PLAIN_SCALAR_KEY_RE = re.compile(r"^\s*(?:-\s+)?[\w-]+:\s")


def _folds(lines: List[str], i: int, start: int) -> bool:
    """Whether YAML folds the lines after line `i` into it: a `>` block scalar, or a plain scalar that starts on the key's
    line (`run: xcodebuild …`). In a `|` block or a shell script only a trailing `\\` continues a command (n5)."""
    if PLAIN_SCALAR_KEY_RE.match(lines[i][:start]):
        return True
    indent = len(lines[i]) - len(lines[i].lstrip())
    for prev in reversed(lines[:i]):
        if prev.strip() and len(prev) - len(prev.lstrip()) < indent:
            return bool(FOLDED_HEADER_RE.search(prev))
    return False


def _xcodebuild_commands(text: str) -> Iterator[tuple]:
    """(first line, last line, text) of each `xcodebuild` command: its line plus `\\`-continued lines, or the lines a
    folded YAML scalar joins to it, without shell comments, cut at a shell separator or the next `xcodebuild`."""
    raw = text.split("\n")
    lines = [_strip_shell_comment(line) for line in raw]
    for i, line in enumerate(lines):
        for m in XCODEBUILD_RE.finditer(line):
            parts, j = [line[m.start():]], i
            indent = len(line) - len(line.lstrip())
            folds = _folds(raw, i, m.start())
            while j + 1 < len(lines):
                nxt = lines[j + 1]
                continued = lines[j].rstrip().endswith("\\")
                folded = (folds and nxt.strip() and len(nxt) - len(nxt.lstrip()) >= indent
                          and not YAML_ITEM_OR_KEY_RE.match(nxt) and not XCODEBUILD_RE.search(nxt))
                if not (continued or folded) or not nxt.strip():
                    break
                parts.append(nxt)
                j += 1
            command = " ".join(parts)
            nested = XCODEBUILD_RE.search(command, len("xcodebuild"))
            command = command[:nested.start()] if nested else command
            sep = SHELL_SEPARATOR_RE.search(command)
            yield i + 1, j + 1, command[:sep.start()] if sep else command


IOS_WORKFLOW_RE = re.compile(r"^\.github/workflows/ios[^/]*\.ya?ml$")


# `xcodebuild` actions are bare words; a word right after a flag that takes a value is that value, not an action.
XCODEBUILD_ACTIONS = {"build", "build-for-testing", "analyze", "archive", "test", "test-without-building", "install",
                      "installsrc", "clean", "docbuild"}
XCODEBUILD_VALUE_FLAGS = {"-project", "-workspace", "-scheme", "-target", "-configuration", "-destination", "-sdk",
                          "-arch", "-derivedDataPath", "-resultBundlePath", "-archivePath", "-exportPath", "-xcconfig",
                          "-testPlan", "-only-testing", "-skip-testing", "-exportOptionsPlist"}
SIMULATOR_DESTINATION_RE = re.compile(r"-destination[\s=]+[\"']?platform=iOS Simulator\b")


def _actions(command: str) -> set:
    words = command.split()
    return {w for k, w in enumerate(words) if w in XCODEBUILD_ACTIONS and (k == 0 or words[k - 1] not in XCODEBUILD_VALUE_FLAGS)}


def _simulator_test(command: str) -> bool:
    """`xcodebuild test` / `test-without-building` on an iOS Simulator and nothing else: it builds no IPA."""
    actions = _actions(command)
    return bool(actions) and actions <= {"test", "test-without-building"} and bool(SIMULATOR_DESTINATION_RE.search(command))


def check_release_only(text: str, rel: str) -> List[Violation]:
    if rel != PACKAGE_SCRIPT and not IOS_WORKFLOW_RE.match(rel) and ".ipa" not in text:
        return []
    debug = "`-configuration Debug` in IPA packaging: SideStore re-sign needs Release"
    violations: List[Violation] = []
    reported: set = set()  # lines of commands already reported, so a `\`-continued command counts once (n-R2-1)
    for first, last, command in _xcodebuild_commands(text):
        if DEBUG_CONFIG_RE.search(command):
            violations.append(Violation(rel, first, "IOS5", debug))
        elif _simulator_test(command):
            continue
        # Positive rule (R6-05c-check n-3): every build or archive of a scheme names Release literally.
        elif re.search(r"-scheme\b", command) and not RELEASE_CONFIG_RE.search(command):
            violations.append(Violation(rel, first, "IOS5", "`xcodebuild -scheme` without a literal `-configuration "
                                                            "Release` in IPA packaging"))
        else:
            continue
        reported.update(range(first, last + 1))
    violations += [Violation(rel, lineno, "IOS5", debug) for lineno, line in enumerate(text.split("\n"), 1)
                   if lineno not in reported and DEBUG_CONFIG_RE.search(_strip_shell_comment(line))]
    return sorted(violations, key=lambda v: v.line)


def _packaging_files(root: Path) -> Iterator[Path]:
    for d, pattern in (("scripts", "*"), (".github/workflows", "*.y*ml"), ("noop-android/Tools", "*.sh")):
        base = root / d
        if base.is_dir():
            yield from sorted(p for p in base.rglob(pattern) if p.is_file() and p.suffix in ("", ".sh", ".yml", ".yaml"))


# Rule 6 ---------------------------------------------------------------------------------------------------------

BLE_MANAGER = "noop-android/GooseiOS/Transport/BLEManager.swift"
# Any bare token: `.writeValue(`, implicit-self `writeValue(`, a method reference `let w = p.writeValue`, a split call.
WRITE_VALUE_RE = re.compile(r"\bwriteValue\b")
# The one write gate: either `public func send(_ command: WhoopCommand ...)` directly, or a single private
# `transmit(_ command: WhoopCommand ...)` helper that `send` delegates to. An overload or nested helper is not it.
SEND_FUNC_RE = re.compile(r"\bpublic\s+func\s+send\s*\(\s*_\s+command\s*:\s*WhoopCommand\b")
TRANSMIT_FUNC_RE = re.compile(r"\bprivate\s+func\s+transmit\s*\(\s*_\s+command\s*:\s*WhoopCommand\b")
# The policy check must be enforced, not just called: `guard …refusal(…) == nil else { return }` or
# `if let r = …refusal(…) { …; return }`, at the top level of `send` and outside any `#if`. A discarded
# `_ = …refusal(…)` is no gate, and neither is one asked about another opcode or other gates.
# The only extra argument allowed is the verified-disable flag `send` computes itself; any other (a literal `true`)
# could wave a write through.
_GATE_CALL = (r"GooseBleSendPolicy\s*\.\s*refusal\s*(?P<paren>\()\s*opcode\s*:\s*command\s*\.\s*rawValue\s*,"
              r"\s*gates\s*:\s*\.\s*current\s*(?:\)|,\s*isVerifiedDisableWrite\s*:\s*verifiedDisable\s*\))")
GUARD_GATE_RE = re.compile(r"\bguard\s+" + _GATE_CALL)
IF_LET_GATE_RE = re.compile(r"\bif\s+let\s+\w+\s*=\s*" + _GATE_CALL)
IF_DIRECTIVE_RE = re.compile(r"^[ \t]*#if\b", re.M)
ENDIF_DIRECTIVE_RE = re.compile(r"^[ \t]*#endif\b", re.M)
NESTED_FUNC_RE = re.compile(r"\bfunc\s+\w+[^{]*\{")
# The two fixed frames, pinned to the delegate callback and to the one binding each name may have there.
DISCOVER_FUNC_RE = re.compile(r"\bfunc\s+peripheral\s*\([^{]*\bdidDiscoverCharacteristicsFor\b[^{]*\{")
FIXED_FRAME_RE = re.compile(r"\.\s*writeValue\s*\(\s*Data\s*\(\s*(?P<name>bondFrame|hello)\s*\)\s*,")
FIXED_BINDINGS = {
    "bondFrame": re.compile(r"\blet\s+bondFrame\s*=\s*WhoopCommand\s*\.\s*getBatteryLevel\s*\.\s*frame\s*\("),
    "hello": re.compile(r"\blet\s+hello\s*=\s*selectedModel\s*\.\s*deviceFamily\s*\.\s*clientHello\b"),
}
# Every way a block can bind a fixed-frame name: `let`/`var` (also later in a list: `let a = 0, hello = …`), a tuple
# (`let (hello, _)`), a `case let` pattern
# (`case let .some(hello)`), a closure parameter (`{ hello in`), a loop variable.
def _name_binding_re(names: str) -> "re.Pattern[str]":
    return re.compile(
        rf"\b(?:let|var)\s+({names})\b"
        rf"|\b(?:let|var)\s*\([^()=]*?\b({names})\b"
        rf"|\b(?:let|var)\s+[^\n;{{}}]*?,\s*({names})\s*[=:]"
        rf"|\bcase\s+(?:let|var)\s+[^:=\n]*?\b({names})\b"
        rf"|\b({names})\s+in\b"
        rf"|\bfor\s+(?:case\s+let\s+)?({names})\b")


FIXED_NAME_BINDING_RE = _name_binding_re("bondFrame|hello")
# D52 n-9: the verified-disable flag the policy check may take comes from the feature-flag write gate, bound once.
VERIFIED_DISABLE_BINDING_RE = _name_binding_re("verifiedDisable")
# The whole statement is pinned, to its end: nothing may follow the call (`|| true`, `? true : true`), and the third
# argument is the real in-flight test, not a literal or a closure (R6-05c-check N-1).
VERIFIED_DISABLE_ORIGIN_RE = re.compile(
    r"^[ \t]*let\s+verifiedDisable\s*=\s*FeatureFlagWriteGate\s*\.\s*admitsDisableWrite\s*\(\s*opcode\s*:\s*command\s*\.\s*"
    r"rawValue\s*,\s*payload\s*:\s*payload\s*,\s*disableRunInFlight\s*:\s*r22DisableRun\s*!=\s*nil\s*\)[ \t;]*$", re.M)
# `code` is comment-stripped, so the next non-blank line is the next code line. Swift reads a line that opens with an
# infix operator, `?`, `.` or `[` as the rest of the expression above it (`|| true`, `? true : true`).
CONTINUATION_HEAD_RE = re.compile(r"\s*(?:\|\||&&|\?\?|==|!=|<=|>=|[-+*/&|^<>?.\[%])")
# The one loop a fixed frame may sit in: the delegate's walk over the service's characteristics.
CHARACTERISTIC_LOOP_RE = re.compile(r"\bfor\s+\w+\s+in\s+chars\s*\{$")
CLOSURE_HEADER_RE = re.compile(r"\{\s*(?:\[[^\]{}]*\]\s*)?(?:\([^(){}]*\)|[A-Za-z_][\w\s,]*?)\s*(?:throws\s*)?(?:->\s*[^{}\n]+?)?\s*\bin\b")
CONTROL_RE = re.compile(r"^(?:\}\s*)?(?:if|else|guard|switch|do|catch|defer|case|default)\b|\belse$")
# Loops: a write in one can repeat (`for`, `while`, `repeat { } while`).
FOR_RE = re.compile(r"^(?:\}\s*)?(?:for|while|repeat)\b")
CONTINUATION_TAIL_RE = re.compile(r"(?:,|&&|\|\||\(|=)$")


def _paren_end(code: str, open_at: int) -> int:
    depth = 0
    for j in range(open_at, len(code)):
        if code[j] == "(":
            depth += 1
        elif code[j] == ")":
            depth -= 1
            if depth == 0:
                return j
    return len(code)


def _statement_head(code: str, brace: int) -> str:
    """The text of the statement a `{` opens: its line up to the brace, joined with the lines it continues."""
    line_start = code.rfind("\n", 0, brace) + 1
    head = code[line_start:brace].strip()
    while line_start > 0:
        prev_start = code.rfind("\n", 0, line_start - 1) + 1
        prev = code[prev_start:line_start - 1].strip()
        if not (CONTINUATION_TAIL_RE.search(prev) or re.match(r"^(?:&&|\|\||,|\.)", head)):
            break
        head, line_start = f"{prev} {head}".strip(), prev_start
    return head


def _block_kind(code: str, brace: int) -> str:
    """'for', 'control' or 'closure' (anything else: a trailing, argument or stored closure)."""
    if CLOSURE_HEADER_RE.match(code, brace):
        return "closure"
    before = code[:brace].rstrip()
    if before.endswith(("(", ",", "=", ":")) or re.search(r"\b(?:return|in)$", before):
        return "closure"
    head = _statement_head(code, brace)
    if FOR_RE.search(head):
        return "for"
    return "control" if CONTROL_RE.search(head) else "closure"


def _enclosing_blocks(code: str, start: int, at: int) -> List[int]:
    """Opening braces strictly between `start` (a function's `{`) and `at` that are still open at `at`."""
    stack: List[int] = []
    for j in range(start + 1, at):
        if code[j] == "{":
            stack.append(j)
        elif code[j] == "}" and stack:
            stack.pop()
    return stack


def _top_level(code: str, open_at: int, at: int) -> bool:
    """At `send`'s top level: in no nested block and in no open `#if`, where a build flag could compile it away."""
    if _enclosing_blocks(code, open_at, at):
        return False
    prefix = code[open_at:at]
    return len(IF_DIRECTIVE_RE.findall(prefix)) <= len(ENDIF_DIRECTIVE_RE.findall(prefix))


def _verified_disable_ok(code: str, sig_at: int, open_at: int, close_at: int, gate_at: int) -> bool:
    """The flag is bound exactly once in `send`, from the write gate, at the top level and before the check."""
    if re.search(r"\bverifiedDisable\b", code[sig_at:open_at]):
        return False  # a parameter of that name
    body = code[open_at:close_at]
    if sum(1 for _ in VERIFIED_DISABLE_BINDING_RE.finditer(body)) != 1:
        return False
    origin = VERIFIED_DISABLE_ORIGIN_RE.search(code, open_at, gate_at)
    if not origin or CONTINUATION_HEAD_RE.match(code, origin.end()):
        return False  # a next line that opens with an operator continues the expression (R6-05c-check N-R2-1)
    return _top_level(code, open_at, origin.start())


def _gate_end(code: str, open_at: int, close_at: int, sig_at: Optional[int] = None) -> Optional[int]:
    """Where `send`'s enforced policy check ends, if it sits at the top level of the body; else None."""
    sig_at = open_at if sig_at is None else sig_at
    for regex in (GUARD_GATE_RE, IF_LET_GATE_RE):
        for m in regex.finditer(code, open_at, close_at):
            if not _top_level(code, open_at, m.start()):
                continue
            if "isVerifiedDisableWrite" in m.group(0) and not _verified_disable_ok(code, sig_at, open_at, close_at, m.start()):
                continue
            after = _paren_end(code, m.start("paren")) + 1
            tail = re.compile(r"\s*==\s*nil\s+else\s*\{" if regex is GUARD_GATE_RE else r"\s*\{").match(code, after)
            if not tail:
                continue
            block_open = tail.end() - 1
            block_close = _brace_end(code, block_open)
            if re.search(r"\breturn(?:\s+(?:nil|false))?\s*$", code[block_open + 1:block_close]):
                return block_close
    return None


def _send_window(code: str) -> Optional[tuple]:
    """(after the enforced policy check, end of the write gate, its `{`); None unless the gate signature appears once."""
    sends = list(SEND_FUNC_RE.finditer(code))
    transmits = list(TRANSMIT_FUNC_RE.finditer(code))
    if transmits:
        if len(transmits) != 1 or len(sends) > 1:
            return None
        gate_fn = transmits[0]
    else:
        if len(sends) != 1:
            return None
        gate_fn = sends[0]
    open_at = code.find("{", gate_fn.end())
    if open_at < 0:
        return None
    close_at = _brace_end(code, open_at)
    gate = _gate_end(code, open_at, close_at, gate_fn.start())
    return None if gate is None else (gate, close_at, open_at)


def _in_send(code: str, window: Optional[tuple], at: int) -> bool:
    """After the gate, and not inside a nested `func`, closure or loop: a write that runs once, when `send` runs."""
    if not window or not window[0] < at < window[1]:
        return False
    return all(_block_kind(code, b) == "control" for b in _enclosing_blocks(code, window[2], at))


def _fixed_frame_ok(code: str, at: int) -> bool:
    dot = len(code[:at].rstrip()) - 1
    m = FIXED_FRAME_RE.match(code, dot) if dot >= 0 and code[dot] == "." else None
    if not m:
        return False
    for d in DISCOVER_FUNC_RE.finditer(code):
        start, end = d.end() - 1, _brace_end(code, d.end() - 1)
        if start < at < end:
            body = code[start:end]
            if NESTED_FUNC_RE.search(body):
                return False
            for b in _enclosing_blocks(code, start, at):
                kind = _block_kind(code, b)
                if kind == "closure" or (kind == "for" and not CHARACTERISTIC_LOOP_RE.search(_statement_head(code, b) + "{")):
                    return False
            names = [next(g for g in n.groups() if g) for n in FIXED_NAME_BINDING_RE.finditer(body)]
            binding = FIXED_BINDINGS[m.group("name")]
            return names.count(m.group("name")) == 1 and bool(binding.search(body))
    return False


def check_write_value(text: str, rel: str) -> List[Violation]:
    code = strip_swift(text)
    window = _send_window(code) if rel == BLE_MANAGER else None
    violations: List[Violation] = []
    for m in WRITE_VALUE_RE.finditer(code):
        if rel == BLE_MANAGER:
            if _in_send(code, window, m.start()):
                continue
            if _fixed_frame_ok(code, m.start()):
                continue
        violations.append(Violation(rel, code.count("\n", 0, m.start()) + 1, "IOS6",
                                    "`writeValue` outside `BLEManager.send` (after its policy check) and the two fixed "
                                    "frames in `didDiscoverCharacteristicsFor`: route strap writes through `send`"))
    return violations


# Rules 7 and 8 ---------------------------------------------------------------------------------------------------

SPI_IMPORT_RE = re.compile(
    r"@_spi\s*\([^()]*\)\s*(?:@\w+(?:\s*\([^()]*\))?\s*"
    r"|\b(?:private|fileprivate|internal|package|public|open)\s+)*\bimport\b"
)
UNSAFE_FLAGS_RE = re.compile(r"\.\s*unsafeFlags\s*\(")
SUPPRESS_WARNINGS_RE = re.compile(
    r'(?P<hashes>#*)(?:"-suppress-warnings"|"""\s*\n[ \t]*-suppress-warnings\n[ \t]*""")(?P=hashes)'
)


def _check_spi_imports(text: str, rel: str) -> List[Violation]:
    if "@_spi" not in text:
        return []
    code = strip_swift(text)
    return [Violation(rel, code.count("\n", 0, match.start()) + 1, "IOS7", "`@_spi` imports are forbidden")
            for match in SPI_IMPORT_RE.finditer(code)]


def _check_suppress_warnings(text: str, rel: str) -> List[Violation]:
    if "-suppress-warnings" not in text:
        return []
    code = strip_swift(text)
    sites = set()
    for call in UNSAFE_FLAGS_RE.finditer(code):
        end = _paren_end(code, call.end() - 1)
        for flag in SUPPRESS_WARNINGS_RE.finditer(text, call.end(), end):
            # Only count actual literals, not the same bytes in comments or a larger string.
            if code[flag.start():flag.end()] == strip_swift(flag[0]):
                sites.add(flag.start() + flag[0].index("-suppress-warnings"))
    return [Violation(rel, code.count("\n", 0, site) + 1, "IOS8",
                      "`-suppress-warnings` in `.unsafeFlags(...)` is forbidden")
            for site in sorted(sites)]


# Driver ---------------------------------------------------------------------------------------------------------

def scan(root: Path = REPO_ROOT) -> dict:
    violations: List[Violation] = []
    scanned: List[str] = []

    def read(p: Path) -> str:
        scanned.append(_rel(p, root))
        return p.read_text(encoding="utf-8", errors="replace")

    ios_dirs = _ios_dirs(root)
    sources = [(f, read(f)) for d in ios_dirs for f in sorted(_source_files(d, "*.swift"))]
    # `extension Model { ... }` in one file inherits the isolation `@MainActor class Model` declares in another.
    marked = main_actor_types([strip_swift(text) for _, text in sources])
    for f, text in sources:
        rel = _rel(f, root)
        # Rule 1 guards production iOS UI/app/widget targets; XCTest/Swift Testing fixtures legitimately open temp DBs.
        in_test_target = f.relative_to(root / "noop-android").parts[0] in ("GooseiOSTests", "GooseiOSUITests")
        violations += (([] if in_test_target else check_main_actor_db(text, rel, marked))
                       + check_timeline_paused(text, rel)
                       + check_write_value(text, rel) + _check_spi_imports(text, rel))

    android = root / "noop-android"
    for f in sorted(android.glob("GooseiOS*.yml")) if android.is_dir() else []:
        text = read(f)
        violations += check_ids_yml(text, _rel(f, root)) + check_prefix_targets(text, _rel(f, root))
    for f in sorted((android / "Config").glob("*.xcconfig")) if (android / "Config").is_dir() else []:
        violations += check_ids_xcconfig(read(f), _rel(f, root))
    for d in ios_dirs:
        for f in sorted(d.rglob("*.entitlements")) + sorted(d.rglob("Info.plist")):
            violations += check_ids_plist(read(f), _rel(f, root))
    for f in (root / "altstore-source.json", android / "altstore-source.json"):
        if f.is_file():
            violations += check_altstore_ids(read(f), _rel(f, root))

    packages = android / "Packages"
    for f in _source_files(packages, "*.swift"):
        text, rel = read(f), _rel(f, root)
        violations += _check_spi_imports(text, rel)
        parts = f.relative_to(packages).parts
        if parts[0] in PURE_PACKAGES and parts[1:2] == ("Sources",):
            violations += check_pure_package(text, rel, parts[0])

    for f in _source_files(android, "Package.swift"):
        rel = _rel(f, root)
        text = f.read_text(encoding="utf-8", errors="replace") if rel in scanned else read(f)
        violations += _check_suppress_warnings(text, rel)

    for f in _packaging_files(root):
        violations += check_release_only(read(f), _rel(f, root))

    return {
        "schema_version": "r6-ios-source-guard-v1",
        "ios_dirs": [_rel(d, root) for d in ios_dirs],
        "scanned_files": scanned,
        "violation_count": len(violations),
        "violations": [asdict(v) for v in violations],
        "status": "FAIL" if violations else "PASS",
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="R6 iOS static source guard")
    parser.add_argument("--json", action="store_true", help="Emit machine-readable JSON")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT, help="Repository root (defaults to this checkout)")
    args = parser.parse_args(argv)
    report = scan(args.repo_root.resolve())
    if args.json:
        print(json.dumps(report, indent=2, sort_keys=True))
    else:
        ios = ", ".join(report["ios_dirs"]) or "none yet"
        print(f"R6 iOS Source Guard: {report['status']} (scanned={len(report['scanned_files'])} files, "
              f"GooseiOS dirs: {ios}, violations={report['violation_count']})")
        for v in report["violations"]:
            print(f"  FAIL {v['file']}:{v['line']} [{v['rule']}] {v['message']}")
    return 0 if report["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
