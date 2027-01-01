#!/usr/bin/env python3
"""Move the goose design tokens out of Kotlin into `noop-android/spec/design-tokens.json` and pure Swift.

The Kotlin sources stay authoritative (R6 iOS architecture §3.1): this tool parses them, fails loudly on any symbol it
cannot read, and writes three derived files that nobody edits by hand:

  noop-android/spec/design-tokens.json                                   the cross-platform token contract
  noop-android/Packages/GooseAppState/Sources/GooseAppState/Design/GooseDesignTokens.swift   the same values in Swift
  noop-android/Tools/parity_cases/design/compound_slots_1000.json        1,000 synthetic compound names -> colour slot

  --write  regenerate all three
  --check  exit 1, with a unified diff, unless all three are exactly what --write would produce
           (wired into `scripts/check design-tokens`)

Kotlin-vs-JSON drift in the other direction (a value the parser reads wrongly) is caught by the JVM test
`DesignTokensParityTest.kt`, which reads the live Kotlin objects; Swift-vs-JSON by `DesignTokensParityTests.swift`.

Stdlib only.
"""

from __future__ import annotations

import argparse
import difflib
import json
import random
import re
import struct
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
NOOP = ROOT / "noop-android"
UI = NOOP / "android/app/src/main/java/com/noop/ui"
DESIGN = NOOP / "android/design/src/main/kotlin/com/noop/ui/designsystem"
THEME_KT = DESIGN / "GooseTokenDefinitions.kt"
HOST_FONTS_KT = UI / "designsystem/GooseTokenDefinitions.kt"
TOKENS_KT = DESIGN / "Tokens.kt"
COMPOUND_KT = UI / "designsystem/GooseCompoundColors.kt"
MOTION_KT = UI / "designsystem/Motion.kt"
SOURCE_LABEL_KT = UI / "glossary/GooseSourceLabel.kt"
GLOSSARY_KT = UI / "glossary/GooseGlossary.kt"
COMPOUNDS_JSON = NOOP / "Tools/compounds.json"

JSON_OUT = NOOP / "spec/design-tokens.json"
SWIFT_OUT = NOOP / "Packages/GooseAppState/Sources/GooseAppState/Design/GooseDesignTokens.swift"
FIXTURE_OUT = NOOP / "Tools/parity_cases/design/compound_slots_1000.json"

TOKENS_FORMAT = 1
FIXTURE_FORMAT = 1
FIXTURE_SEED = 0x60053  # any fixed value: the fixture must be byte-stable, not random per run

# The one value that is not in Kotlin: on iOS the platform health store is Apple Health, not Health Connect
# (R6 iOS architecture §2.2, GooseDataSourceKind row). Every other label comes from GooseSourceLabel.kt.
IOS_SOURCE_LABEL_OVERRIDES = {"HEALTH_CONNECT": "Apple Health"}

# Compose library constants the Kotlin sources name rather than spell out (androidx.compose.ui.text.font.FontWeight,
# androidx.compose.animation.core.Spring / Easing). DesignTokensParityTest re-reads each from the live objects.
COMPOSE_FONT_WEIGHTS = {"Thin": 100, "ExtraLight": 200, "Light": 300, "Normal": 400, "Medium": 500,
                        "SemiBold": 600, "Bold": 700, "ExtraBold": 800, "Black": 900}
COMPOSE_DAMPING = {"Spring.DampingRatioNoBouncy": 1.0}
COMPOSE_EASING = {"FastOutSlowInEasing": [0.4, 0.0, 0.2, 1.0]}
COMPOSE_TWEEN_DEFAULT_EASING = "FastOutSlowInEasing"  # tween()'s default `easing` parameter

# Font family vals -> the family name both platforms register; the generator checks each val loads that resource.
FONT_FAMILIES = {
    "GooseSpaceGroteskFamily": ("SpaceGrotesk", "space_grotesk_"),
    "GoosePlusJakartaFamily": ("PlusJakartaSans", "plus_jakarta_sans_"),
    "GooseInterFamily": ("Inter", "inter"),
    "GooseMonoFamily": ("RobotoMono", "roboto_mono"),
}


class ParseError(Exception):
    pass


def fail(path: Path, what: str) -> ParseError:
    return ParseError(f"{path.relative_to(ROOT)}: cannot parse {what}")


# --------------------------------------------------------------------------------------------------------------------
# Kotlin reading helpers


def read(path: Path) -> str:
    if not path.is_file():
        raise ParseError(f"missing Kotlin source {path.relative_to(ROOT)}")
    return path.read_text(encoding="utf-8")


def balanced(text: str, open_at: int, path: Path, what: str) -> str:
    """Body between the bracket at `open_at` and its partner (string literals skipped)."""
    pairs = {"(": ")", "{": "}", "[": "]"}
    opener = text[open_at]
    closer = pairs[opener]
    depth, i, in_str = 0, open_at, False
    while i < len(text):
        c = text[i]
        if in_str:
            if c == "\\":
                i += 2
                continue
            if c == '"':
                in_str = False
        elif c == '"':
            in_str = True
        elif c == opener:
            depth += 1
        elif c == closer:
            depth -= 1
            if depth == 0:
                return text[open_at + 1:i]
        i += 1
    raise fail(path, f"{what} (unbalanced {opener})")


def block(text: str, header: str, path: Path, what: str) -> str:
    """Body of the first bracketed block whose header matches regex `header` (which must end at the bracket)."""
    m = re.search(header, text)
    if not m:
        raise fail(path, what)
    return balanced(text, m.end() - 1, path, what)


def strip_comments(body: str) -> str:
    body = re.sub(r"/\*.*?\*/", "", body, flags=re.S)
    return re.sub(r"//[^\n]*", "", body)


def kotlin_string(literal: str, path: Path) -> str:
    """Unescape a simple Kotlin string literal body (no templates)."""
    if "$" in literal:
        raise fail(path, f"string template {literal!r}")
    out, i = [], 0
    while i < len(literal):
        c = literal[i]
        if c == "\\":
            nxt = literal[i + 1]
            if nxt == "u":
                out.append(chr(int(literal[i + 2:i + 6], 16)))
                i += 6
                continue
            out.append({"n": "\n", "t": "\t", "r": "\r", '"': '"', "\\": "\\", "'": "'", "$": "$"}[nxt])
            i += 2
            continue
        out.append(c)
        i += 1
    return "".join(out)


def number(literal: str, path: Path):
    """Kotlin numeric literal (`84`, `-4.2`, `0.85f`, `(-0.96)`) -> int or float, exactly as written."""
    s = literal.strip()
    if s.startswith("(") and s.endswith(")"):
        s = s[1:-1].strip()
    m = re.fullmatch(r"(-?\d+)(\.\d+)?f?", s)
    if not m:
        raise fail(path, f"number {literal!r}")
    return float(m.group(1) + m.group(2)) if m.group(2) else int(m.group(1))


def lower_first(name: str) -> str:
    return name[0].lower() + name[1:]


def screaming_to_camel(name: str) -> str:
    head, *rest = name.lower().split("_")
    return head + "".join(p.capitalize() for p in rest)


# --------------------------------------------------------------------------------------------------------------------
# Colours


def f32(x: float) -> float:
    return struct.unpack("<f", struct.pack("<f", x))[0]


def compose_alpha8(alpha: float) -> int:
    """`Color.copy(alpha = a)` in sRGB packs alpha as `(a * 255.0f + 0.5f).toInt()` in Float32 arithmetic."""
    return int(f32(f32(f32(alpha) * f32(255.0)) + f32(0.5)))


def hex_of(argb: int) -> str:
    a, rgb = argb >> 24, argb & 0xFFFFFF
    return f"#{rgb:06X}" if a == 0xFF else f"#{rgb:06X}{a:02X}"


def parse_palette(body: str) -> dict[str, int]:
    vals = re.findall(r"^\s*val\s+(\w+)", body, re.M)
    found = re.findall(r"^\s*val\s+(\w+)\s*=\s*Color\(0x([0-9A-Fa-f]{8})\)\s*$", body, re.M)
    if not found or len(found) != len(vals) or len(set(vals)) != len(vals):
        missing = set(vals) - {n for n, _ in found}
        raise fail(THEME_KT, f"GoosePrimitives vals {sorted(missing)} (expected `val X = Color(0xAARRGGBB)`)")
    return {name: int(argb, 16) for name, argb in found}


def parse_primitives(theme: str) -> tuple[dict[str, int], dict[str, int]]:
    body = strip_comments(block(theme, r"private object GoosePrimitives \{", THEME_KT, "GoosePrimitives"))
    variant = re.search(r"\bobject HighContrast \{", body)
    if variant is None:
        raise fail(THEME_KT, "GoosePrimitives.HighContrast")
    high_contrast = balanced(body, variant.end() - 1, THEME_KT, "GoosePrimitives.HighContrast")
    base = body[:variant.start()] + body[variant.end() + len(high_contrast) + 1:]
    return parse_palette(base), {f"HighContrast.{n}": v for n, v in parse_palette(high_contrast).items()}


def color_expr(expr: str, prims: dict[str, int], path: Path) -> int:
    expr = expr.strip()
    m = re.fullmatch(r"GoosePrimitives\.((?:HighContrast\.)?\w+)(?:\.copy\(alpha\s*=\s*([\d.]+f)\))?", expr)
    if not m or m.group(1) not in prims:
        raise fail(path, f"colour expression {expr!r}")
    argb = prims[m.group(1)]
    if m.group(2):
        argb = (compose_alpha8(number(m.group(2), path)) << 24) | (argb & 0xFFFFFF)
    return argb


def split_args(body: str) -> list[str]:
    """Top-level comma split of a call's argument list."""
    out, depth, cur, in_str = [], 0, [], False
    for i, c in enumerate(body):
        if in_str:
            cur.append(c)
            if c == '"' and body[i - 1] != "\\":
                in_str = False
            continue
        if c == '"':
            in_str = True
        elif c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        elif c == "," and depth == 0:
            out.append("".join(cur).strip())
            cur = []
            continue
        cur.append(c)
    tail = "".join(cur).strip()
    if tail:
        out.append(tail)
    return [a for a in out if a]


def named_args(body: str, path: Path, what: str) -> dict[str, str]:
    args = {}
    for arg in split_args(strip_comments(body)):
        m = re.fullmatch(r"(\w+)\s*=\s*(.+)", arg, re.S)
        if not m:
            raise fail(path, f"{what} argument {arg!r}")
        name = m.group(1)
        if name in args:
            raise fail(path, f"{what} duplicate argument {name}")
        args[name] = m.group(2).strip()
    return args


def parse_roles(theme: str, prims: dict[str, int]):
    params_body = strip_comments(block(theme, r"data class GooseTokens\(", THEME_KT, "GooseTokens parameters"))
    params = []  # (name, kind, default expr)
    for p in split_args(params_body):
        if re.fullmatch(r"val\s+core21:\s*GooseCore21Tokens\s*=\s*GooseCore21Tokens\(\)", p, re.S):
            continue
        m = re.fullmatch(r"val\s+(\w+):\s*(Color|List<Color>)(?:\s*=\s*(.+))?", p, re.S)
        if not m:
            raise fail(THEME_KT, f"GooseTokens parameter {p!r}")
        params.append((m.group(1), m.group(2), m.group(3)))
    if re.search(r"data class GooseCore21Tokens\(", theme):
        core21_body = strip_comments(block(theme, r"data class GooseCore21Tokens\(", THEME_KT, "GooseCore21Tokens parameters"))
        for p in split_args(core21_body):
            m = re.fullmatch(r"val\s+(\w+):\s*(Color|List<Color>)(?:\s*=\s*(.+))?", p, re.S)
            if not m:
                raise fail(THEME_KT, f"GooseCore21Tokens parameter {p!r}")
            params.append((m.group(1), m.group(2), m.group(3)))
    dark = named_args(block(theme, r"val GooseDarkTokens = GooseTokens\(", THEME_KT, "GooseDarkTokens"),
                      THEME_KT, "GooseDarkTokens")
    unknown = set(dark) - {n for n, _, _ in params}
    if unknown:
        raise fail(THEME_KT, f"GooseDarkTokens arguments {sorted(unknown)} not in GooseTokens")
    roles, lists = {}, {}
    for name, kind, default in params:
        expr = dark.get(name, default)
        if expr is None:
            raise fail(THEME_KT, f"GooseDarkTokens.{name} (no argument and no default)")
        if kind == "Color":
            roles[name] = color_expr(expr, prims, THEME_KT)
        else:
            m = re.fullmatch(r"listOf\((.*)\)", expr.strip(), re.S)
            if not m:
                raise fail(THEME_KT, f"GooseDarkTokens.{name} list")
            lists[name] = [color_expr(e, prims, THEME_KT) for e in split_args(m.group(1))]
    return roles, lists


def parse_variants(theme: str, prims: dict[str, int], roles: dict[str, int]):
    fn = block(theme, r"fun resolveGooseTokens\([^{]*\{", THEME_KT, "resolveGooseTokens")
    m_oled = re.search(r"if \(pureOled\) \{\s*tokens\.copy\(", fn)
    m_hc = re.search(r"if \(highContrast\) \{\s*oledTokens\.copy\(", fn)
    if not m_oled or not m_hc:
        raise fail(THEME_KT, "resolveGooseTokens (expected pureOled then highContrast copy blocks)")
    oled_args = named_args(balanced(fn, m_oled.end() - 1, THEME_KT, "pureOled copy"), THEME_KT, "pureOled copy")
    hc_args = named_args(balanced(fn, m_hc.end() - 1, THEME_KT, "highContrast copy"), THEME_KT, "highContrast copy")
    pure_oled = {}
    for name, expr in oled_args.items():
        if name not in roles:
            raise fail(THEME_KT, f"pureOled override of unknown role {name}")
        pure_oled[name] = hex_of(color_expr(expr, prims, THEME_KT))
    nested = re.match(r"oledTokens\.core21\.copy\(", hc_args.get("core21", ""))
    if nested:  # the roles kept in GooseCore21Tokens are plain roles to every reader of the JSON
        body = balanced(hc_args.pop("core21"), nested.end() - 1, THEME_KT, "highContrast core21 copy")
        hc_args |= named_args(body, THEME_KT, "highContrast core21 copy")
    high_contrast = {"copyRole": {}, "set": {}}
    for name, expr in hc_args.items():
        mm = re.fullmatch(r"oledTokens\.(\w+)", expr)
        if name not in roles or (mm and mm.group(1) not in roles):
            raise fail(THEME_KT, f"highContrast override {name} = {expr}")
        if mm:
            high_contrast["copyRole"][name] = mm.group(1)
        else:
            high_contrast["set"][name] = hex_of(color_expr(expr, prims, THEME_KT))
    scheme = block(theme, r"fun gooseColorScheme\(tokens: GooseTokens\) = darkColorScheme\(", THEME_KT,
                   "gooseColorScheme")
    ms = re.search(r"\bscrim\s*=\s*tokens\.(\w+)\.copy\(alpha\s*=\s*([\d.]+f)\)", scheme)
    if not ms or ms.group(1) not in roles:
        raise fail(THEME_KT, "gooseColorScheme scrim")
    alpha = number(ms.group(2), THEME_KT)
    scrim = {"role": ms.group(1), "alpha": alpha, "alpha8": compose_alpha8(alpha)}
    return {"pureOled": {"set": pure_oled}, "highContrast": high_contrast}, scrim


def parse_colors_facade(theme: str, roles: dict[str, int], lists: dict[str, list[int]]) -> dict[str, str]:
    body = strip_comments(block(theme, r"object GooseColors \{", THEME_KT, "GooseColors"))
    facade = {}
    for name, role in re.findall(r"^\s*val\s+(\w+)\s*=\s*GooseDarkTokens\.(\w+)\s*$", body, re.M):
        if role not in roles and role not in lists:
            raise fail(THEME_KT, f"GooseColors.{name} -> unknown role {role}")
        facade[name] = role
    if len(facade) != len(re.findall(r"^\s*val\s+", body, re.M)):
        raise fail(THEME_KT, "GooseColors (every val must be `= GooseDarkTokens.<role>`)")
    return facade


# --------------------------------------------------------------------------------------------------------------------
# Type, fonts, shapes, spacing


def parse_fonts(host: str) -> dict[str, dict]:
    fonts = {}
    for val, (family, res_prefix) in FONT_FAMILIES.items():
        body = block(host, rf"val {val}: FontFamily = FontFamily\(", HOST_FONTS_KT, f"{val}")
        if val == "GooseMonoFamily":
            res = re.search(r"private val GooseMonoFontRes = R\.font\.(\w+)", host)
            resources = [res.group(1)] if res and "GooseMonoFontRes" in body else []
        else:
            resources = re.findall(r"R\.font\.(\w+)", body)
        if not resources or not all(r.startswith(res_prefix) for r in resources):
            raise fail(HOST_FONTS_KT, f"{val} resources (expected R.font.{res_prefix}*)")
        named = re.findall(r"FontWeight\.(\w+)\)", body)
        listed = re.search(r"listOf\(([\d,\s]+)\)\.map", body)
        if named and not listed:
            weights = [COMPOSE_FONT_WEIGHTS[w] for w in named]
        elif listed and not named:
            weights = [int(w) for w in listed.group(1).replace(" ", "").split(",") if w]
        else:
            raise fail(HOST_FONTS_KT, f"{val} weights")
        fonts[family] = {"weights": weights}
    return fonts


def parse_type(theme: str, tokens_kt: str, facade: dict[str, str]):
    family_by_val = {val: fam for val, (fam, _) in FONT_FAMILIES.items()}
    body = block(theme, r"\nobject SpineType \{", THEME_KT, "SpineType")
    consts = dict(re.findall(r'private const val (\w+) = "([^"]*)"', theme))
    styles = {}
    for m in re.finditer(r"val (\w+) = TextStyle\(", body):
        args = named_args(balanced(body, m.end() - 1, THEME_KT, f"GooseType.{m.group(1)}"), THEME_KT,
                          f"GooseType.{m.group(1)}")
        expected = {"fontFamily", "fontWeight", "fontSize", "lineHeight", "letterSpacing", "color"}
        if not expected <= set(args) or set(args) - expected - {"fontFeatureSettings"}:
            raise fail(THEME_KT, f"GooseType.{m.group(1)} fields {sorted(args)}")
        fam, wt = args["fontFamily"], re.fullmatch(r"FontWeight\.(\w+)", args["fontWeight"])
        col = re.fullmatch(r"GooseColors\.(\w+)", args["color"])
        if fam not in family_by_val or not wt or wt.group(1) not in COMPOSE_FONT_WEIGHTS or not col \
                or col.group(1) not in facade:
            raise fail(THEME_KT, f"GooseType.{m.group(1)} family/weight/color")
        features = args.get("fontFeatureSettings")
        if features is not None:
            fm = re.fullmatch(r'"([^"]*)"', features)
            features = fm.group(1) if fm else consts.get(features)
            if features is None:
                raise fail(THEME_KT, f"GooseType.{m.group(1)} fontFeatureSettings")
        sp = {}
        for key in ("fontSize", "lineHeight", "letterSpacing"):
            mm = re.fullmatch(r"(.+)\.sp", args[key])
            if not mm:
                raise fail(THEME_KT, f"GooseType.{m.group(1)}.{key}")
            sp[key] = number(mm.group(1), THEME_KT)
        styles[m.group(1)] = {
            "family": family_by_val[fam],
            "weight": COMPOSE_FONT_WEIGHTS[wt.group(1)],
            "size": sp["fontSize"],
            "lineHeight": sp["lineHeight"],
            "letterSpacing": sp["letterSpacing"],
            "features": [f.strip() for f in features.split(",")] if features else [],
            "colorRole": facade[col.group(1)],
        }
    roles_body = block(body, r"val roles: Map<String, TextStyle> = linkedMapOf\(", THEME_KT, "GooseType.roles")
    order = re.findall(r'"(\w+)" to (\w+)', roles_body)
    if [k for k, v in order if k != v] or {k for k, _ in order} != set(styles):
        raise fail(THEME_KT, "GooseType.roles (must list every TextStyle once, by its own name)")
    mrs = re.search(r"const val MIN_READABLE_SP = ([\d.]+f)", body)
    if not mrs:
        raise fail(THEME_KT, "GooseType.MIN_READABLE_SP")
    type_roles = {lower_first(k): styles[k] for k, _ in order}

    ds = strip_comments(block(tokens_kt, r"\nobject GooseType \{", TOKENS_KT, "designsystem GooseType"))
    public = {}
    for name, spine in re.findall(r"^\s*val\s+(\w+)\s*=\s*SpineType\.(\w+)\s*$", ds, re.M):
        if spine not in styles:
            raise fail(TOKENS_KT, f"GooseType.{name} -> SpineType.{spine}")
        public[lower_first(name)] = lower_first(spine)
    if len(public) != len(re.findall(r"^\s*val\s+", ds, re.M)):
        raise fail(TOKENS_KT, "designsystem GooseType (every val must be `= SpineType.<role>`)")
    return type_roles, public, number(mrs.group(1), THEME_KT)


def parse_shapes(theme: str, tokens_kt: str):
    body = strip_comments(block(theme, r"\nobject SpineShapes \{", THEME_KT, "SpineShapes"))
    radius = {lower_first(n): number(v, THEME_KT)
              for n, v in re.findall(r"^\s*val\s+(\w+)\s*=\s*RoundedCornerShape\(([\d.]+)\.dp\)\s*$", body, re.M)}
    if not radius or len(radius) != len(re.findall(r"^\s*val\s+", body, re.M)):
        raise fail(THEME_KT, "GooseShapes (every val must be `RoundedCornerShape(N.dp)`)")
    ds = strip_comments(block(tokens_kt, r"\nobject GooseShapes \{", TOKENS_KT, "designsystem GooseShapes"))
    public = [lower_first(n) for n in re.findall(r"^\s*val\s+(\w+)\s*=\s*SpineShapes\.\1\s*$", ds, re.M)]
    if not public or len(public) != len(re.findall(r"^\s*val\s+", ds, re.M)) or not set(public) <= set(radius):
        raise fail(TOKENS_KT, "designsystem GooseShapes (every val must be `= SpineShapes.<same name>`)")
    core = strip_comments(block(tokens_kt, r"\nobject GooseRadius \{", TOKENS_KT, "GooseRadius"))
    core_radii = re.findall(r"^\s*val\s+(\w+)\s*=\s*([\d.]+)\.dp\s*$", core, re.M)
    names = {n for n, _ in core_radii}
    if not names or len(names) != len(re.findall(r"^\s*val\s+", core, re.M)) or names & radius.keys():
        raise fail(TOKENS_KT, "GooseRadius (expected unique dp radius values)")
    radius.update({n: number(v, TOKENS_KT) for n, v in core_radii})
    return radius, public


def eval_dp(expr: str, scope: dict, extern: dict, path: Path, what: str):
    total = 0
    for term in expr.split("+"):
        term = term.strip()
        m = re.fullmatch(r"([\d.]+)\.dp", term)
        if m:
            total += number(m.group(1), path)
        elif term in scope:
            total += scope[term]
        elif term in extern:
            total += extern[term]
        else:
            raise fail(path, f"{what} term {term!r}")
    return total


def parse_spacing(theme: str, tokens_kt: str):
    spine_body = strip_comments(block(theme, r"\nobject SpineSpacing \{", THEME_KT, "spine SpineSpacing"))
    deprecated = {}
    for name, target in re.findall(r"@Deprecated\([^\n]*\n\s*val\s+(\w+)\s*=\s*(\w+)\s*$", spine_body, re.M):
        deprecated[lower_first(name)] = lower_first(target)
    spine = {}
    for name, expr in re.findall(r"^\s*val\s+(\w+)\s*=\s*([^\n]+?)\s*$", spine_body, re.M):
        if lower_first(name) in deprecated:
            continue
        spine[name] = eval_dp(expr, spine, {}, THEME_KT, f"GooseSpacing.{name}")
    steps_m = re.search(r"val steps: List<Dp> = listOf\(([^)]*)\)", spine_body)
    if not steps_m:
        raise fail(THEME_KT, "GooseSpacing.steps")
    steps = [spine[s.strip()] for s in steps_m.group(1).split(",")]
    dock = re.search(r"val GooseDockClearance = ([^\n]+)", tokens_kt)
    if not dock:
        raise fail(TOKENS_KT, "GooseDockClearance")
    extern = {"GooseDockClearance": eval_dp(dock.group(1).replace("SpineSpacing.", "").replace("GooseSpacing.", ""), spine, {}, TOKENS_KT,
                                            "GooseDockClearance")}
    ds_body = strip_comments(block(tokens_kt, r"\nobject GooseSpacing \{", TOKENS_KT, "designsystem GooseSpacing"))
    vals = re.findall(r"^\s*val\s+(\w+)\s*=\s*([^\n]+?)\s*$", ds_body, re.M)
    if len(vals) != len(re.findall(r"^\s*val\s+", ds_body, re.M)):
        raise fail(TOKENS_KT, "designsystem GooseSpacing (one `val X = <dp expr>` per line)")
    public = {}
    for name, expr in vals:
        public[name] = eval_dp(expr, public, extern, TOKENS_KT, f"GooseSpacing.{name}")
    for name, value in spine.items():
        if name in public and public[name] != value:
            raise ParseError(f"GooseSpacing.{name} differs between Tokens.kt ({public[name]}) and GooseTheme.kt ({value})")
    spine_only = {lower_first(n): v for n, v in spine.items() if n not in public}
    return ({lower_first(n): v for n, v in public.items()}, spine_only, deprecated, steps)


# --------------------------------------------------------------------------------------------------------------------
# Motion, labels, glossary, compounds


def parse_motion(motion: str):
    body = strip_comments(block(motion, r"object GooseMotion \{", MOTION_KT, "GooseMotion"))
    springs, tweens, consts = {}, {}, {}
    for name, args in re.findall(r"val (\w+) = spring<Float>\(([^)]*)\)", body):
        a = named_args(args, MOTION_KT, f"GooseMotion.{name}")
        if set(a) != {"dampingRatio", "stiffness"}:
            raise fail(MOTION_KT, f"GooseMotion.{name} spring fields")
        dr = COMPOSE_DAMPING.get(a["dampingRatio"])
        springs[name] = {"dampingRatio": float(dr if dr is not None else number(a["dampingRatio"], MOTION_KT)),
                         "stiffness": float(number(a["stiffness"], MOTION_KT))}
    for name, args in re.findall(r"val (\w+) = tween<Float>\(([^)]*)\)", body):
        a = named_args(args, MOTION_KT, f"GooseMotion.{name}")
        if not {"durationMillis"} <= set(a) <= {"durationMillis", "easing"}:
            raise fail(MOTION_KT, f"GooseMotion.{name} tween fields")
        easing = a.get("easing", COMPOSE_TWEEN_DEFAULT_EASING)
        if easing not in COMPOSE_EASING:
            raise fail(MOTION_KT, f"GooseMotion.{name} easing {easing}")
        tweens[name] = {"durationMillis": number(a["durationMillis"], MOTION_KT), "delayMillis": 0,
                        "easing": easing, "cubicBezier": COMPOSE_EASING[easing]}
    for name, value in re.findall(r"const val (\w+) = ([\d.]+f)", body):
        key = screaming_to_camel(name) if name.isupper() else name
        consts[key] = number(value, MOTION_KT)
    declared = re.findall(r"^\s*(?:const\s+)?val\s+(\w+)", body, re.M)
    if len(declared) != len(springs) + len(tweens) + len(consts):
        raise fail(MOTION_KT, "GooseMotion (every val must be spring<Float>, tween<Float> or a Float const)")
    return {"springs": springs, "tweens": tweens, **consts}


def parse_source_labels(src: str):
    enum = re.search(r"enum class GooseDataSourceKind \{([^}]*)\}", src)
    if not enum:
        raise fail(SOURCE_LABEL_KT, "GooseDataSourceKind")
    kinds = [k.strip() for k in enum.group(1).split(",") if k.strip()]
    fn = block(src, r"fun footerLabel\(kind: GooseDataSourceKind\): String\? = when \(kind\) \{", SOURCE_LABEL_KT,
               "footerLabel")
    footer = {}
    for kind, value in re.findall(r"GooseDataSourceKind\.(\w+) -> (null|\"[^\"]*\")", fn):
        footer[kind] = None if value == "null" else kotlin_string(value[1:-1], SOURCE_LABEL_KT)
    if list(footer) != kinds:
        raise fail(SOURCE_LABEL_KT, "footerLabel (one branch per GooseDataSourceKind, in enum order)")
    inline = re.search(r'fun inlineSuffix\(kind: GooseDataSourceKind\): String\? =\s*'
                       r'if \(kind == GooseDataSourceKind\.(\w+)\) "([^"]*)" else null', src)
    if not inline or inline.group(1) not in kinds:
        raise fail(SOURCE_LABEL_KT, "inlineSuffix")
    unknown = set(IOS_SOURCE_LABEL_OVERRIDES) - set(kinds)
    if unknown:
        raise ParseError(f"IOS_SOURCE_LABEL_OVERRIDES names unknown kinds {sorted(unknown)}")
    return {
        "kinds": kinds,
        "footer": footer,
        "footerIOS": {k: IOS_SOURCE_LABEL_OVERRIDES.get(k, v) for k, v in footer.items()},
        "inlineSuffix": {k: (inline.group(2) if k == inline.group(1) else None) for k in kinds},
    }


def parse_glossary(src: str) -> dict[str, str]:
    body = block(src, r"object GooseGlossary \{", GLOSSARY_KT, "GooseGlossary")
    terms = {n: kotlin_string(v, GLOSSARY_KT) for n, v in re.findall(r'^\s*const val (\w+) = "((?:[^"\\]|\\.)*)"\s*$',
                                                                        body, re.M)}
    if not terms or len(terms) != len(re.findall(r"^\s*const val ", body, re.M)):
        raise fail(GLOSSARY_KT, "GooseGlossary (every const val must be a plain string)")
    return terms


def parse_compounds(compound_kt: str, prims: dict[str, int], lists: dict[str, list[int]]):
    ids = {row["id"].upper(): row["id"] for row in json.loads(read(COMPOUNDS_JSON))["compounds"]}
    body = block(compound_kt, r"internal val fixedSlots: Map<String, Int> = linkedMapOf\(", COMPOUND_KT, "fixedSlots")
    pairs = re.findall(r"ClinicalCatalog\.(\w+)\.id to (\d+)", body)
    if not pairs or len(pairs) != len(split_args(body)) or any(c not in ids for c, _ in pairs):
        raise fail(COMPOUND_KT, "fixedSlots (every entry `ClinicalCatalog.X.id to N`, X a generated clinical profile)")
    fixed = {ids[c]: int(s) for c, s in pairs}
    fn = block(compound_kt, r"internal fun slotFor\(idOrName: String, paletteSize: Int\): Int \{", COMPOUND_KT,
               "slotFor")
    off = re.search(r"var h = (-?0x[0-9a-fA-F]+)", fn)
    prime = re.search(r"h = \(h xor ch\.code\) \* (0x[0-9a-fA-F]+)", fn)
    if not off or not prime or "(h and Int.MAX_VALUE) % paletteSize" not in fn or "for (ch in key)" not in fn:
        raise fail(COMPOUND_KT, "slotFor FNV-1a loop")
    offset = int(off.group(1), 16)
    if not -(2 ** 31) <= offset < 2 ** 31:
        raise fail(COMPOUND_KT, "FNV offset (not an Int)")
    palette = lists.get("compoundPalette")
    if not palette or len(palette) != len(fixed) or sorted(fixed.values()) != list(range(len(palette))):
        raise ParseError("compoundFixedSlots must cover each compoundPalette slot exactly once")
    return {
        "compoundPalette": [hex_of(c) for c in palette],
        "compoundFixedSlots": fixed,
        "compoundHash": {"algo": "fnv1a32-utf16", "offset": offset, "offsetUnsigned": f"0x{offset & 0xFFFFFFFF:08x}",
                         "prime": int(prime.group(1), 16), "mask": 0x7FFFFFFF},
    }


# --------------------------------------------------------------------------------------------------------------------
# Token assembly


def build_tokens() -> dict:
    theme, tokens_kt = read(THEME_KT), read(TOKENS_KT)
    prims, contrast_prims = parse_primitives(theme)
    roles, lists = parse_roles(theme, prims)
    variants, scrim = parse_variants(theme, prims | contrast_prims, roles)
    facade = parse_colors_facade(theme, roles, lists)
    type_roles, type_public, min_readable = parse_type(theme, tokens_kt, facade)
    radius, radius_public = parse_shapes(theme, tokens_kt)
    spacing, spine_only, deprecated, steps = parse_spacing(theme, tokens_kt)
    mfs = re.search(r"const val MONUMENT_MAX_FONT_SCALE = ([\d.]+f)", tokens_kt)
    if not mfs:
        raise fail(TOKENS_KT, "MONUMENT_MAX_FONT_SCALE")
    compounds = parse_compounds(read(COMPOUND_KT), prims, lists)
    return {
        "tokensFormat": TOKENS_FORMAT,
        "units": "dp == pt; sp == pt scaled by Dynamic Type; colours #RRGGBB, or #RRGGBBAA when not opaque",
        "color": {
            "primitives": {lower_first(n): hex_of(v) for n, v in prims.items()},
            "roles": {n: hex_of(v) for n, v in roles.items()},
            "zoneColors": [hex_of(c) for c in lists["zoneColors"]],
            "variants": variants,
            "materialScrim": scrim,
        },
        **compounds,
        "spacing": spacing,
        "spacingSpineOnly": spine_only,
        "spacingDeprecated": deprecated,
        "spacingSteps": steps,
        "radius": radius,
        "radiusPublic": radius_public,
        "fonts": parse_fonts(read(HOST_FONTS_KT)),
        "type": type_roles,
        "typePublic": type_public,
        "monumentMaxFontScale": number(mfs.group(1), TOKENS_KT),
        "minReadableSp": min_readable,
        "motion": parse_motion(read(MOTION_KT)),
        "sourceLabels": parse_source_labels(read(SOURCE_LABEL_KT)),
        "glossary": parse_glossary(read(GLOSSARY_KT)),
    }


def render_json(obj) -> str:
    return json.dumps(obj, indent=2, ensure_ascii=False) + "\n"


# --------------------------------------------------------------------------------------------------------------------
# Compound slot reference (Python mirror of GooseCompoundColors.canonicalKey / slotFor, used only to write the fixture;
# Kotlin and Swift each re-derive every expected value from their own production code).

# Kotlin JVM `Char.isWhitespace()` = Character.isWhitespace || Character.isSpaceChar (Zs, Zl, Zp + 9..13, 28..31).
KOTLIN_WHITESPACE = frozenset([0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0xA0, 0x1680,
                               *range(0x2000, 0x200B), 0x2028, 0x2029, 0x202F, 0x205F, 0x3000])


def kotlin_trim(s: str) -> str:
    units = s.encode("utf-16-le")
    chars = [int.from_bytes(units[i:i + 2], "little") for i in range(0, len(units), 2)]
    lo, hi = 0, len(chars)
    while lo < hi and chars[lo] in KOTLIN_WHITESPACE:
        lo += 1
    while hi > lo and chars[hi - 1] in KOTLIN_WHITESPACE:
        hi -= 1
    return b"".join(c.to_bytes(2, "little") for c in chars[lo:hi]).decode("utf-16-le")


def normalise(text: str) -> str:
    return re.sub(r"[^a-z0-9]+", "_", kotlin_trim(text).lower()).strip("_")


def fnv1a32_utf16(key: str, offset: int, prime: int) -> int:
    h = offset & 0xFFFFFFFF
    data = key.encode("utf-16-le")
    for i in range(0, len(data), 2):
        h = ((h ^ int.from_bytes(data[i:i + 2], "little")) * prime) & 0xFFFFFFFF
    return h - (1 << 32) if h & 0x80000000 else h


class SlotReference:
    def __init__(self, tokens: dict):
        catalog = json.loads(read(COMPOUNDS_JSON))["compounds"]
        self.by_id_or_alias = {}
        for spec in catalog:
            self.by_id_or_alias[spec["id"].lower()] = spec["id"]
            for alias in spec.get("aliases", []):
                self.by_id_or_alias[alias.lower()] = spec["id"]
        self.by_display = {normalise(spec["name"]): spec["id"] for spec in catalog}
        self.fixed = tokens["compoundFixedSlots"]
        self.hash = tokens["compoundHash"]
        self.palette_size = len(tokens["compoundPalette"])

    def find(self, s: str):
        return self.by_id_or_alias.get(kotlin_trim(s).lower())

    def canonical_key(self, raw: str) -> str:
        n = normalise(raw)
        for hit in (self.find(n), self.find(raw), self.by_display.get(n)):
            if hit:
                return hit
        head = n.split("_", 1)[0]
        if head and head != n and self.find(head):
            return self.find(head)
        return n

    def case(self, raw: str) -> dict:
        key = self.canonical_key(raw)
        h = fnv1a32_utf16(key, self.hash["offset"], self.hash["prime"])
        slot = self.fixed[key] if key in self.fixed else (h & self.hash["mask"]) % self.palette_size
        return {"input": raw, "canonicalKey": key, "fnv": h, "slot": slot}


def fixture_names(catalog: list[dict], rng: random.Random) -> list[str]:
    names: list[str] = []
    for spec in catalog:
        for base in [spec["id"], spec["name"], *sorted(spec.get("aliases", []))]:
            names += [base, base.upper(), f"  {base.title()}\t", f" {base} ", f"{base} 5 mg",
                      base.replace("_", " "), base.replace("_", "-"), f"({base})"]
    names += [
        "", " ", "\t\n", " ", "　", "_", "___", "-", "!!!", "...", "()", "/", "\u001c", "\u0085",
        " caffeine ", "\u001ccaffeine\u001f", "\u0085caffeine\u0085", "﻿caffeine", "​caffeine",
        "_caffeine_", "__ozempic__", "caffeine!!!", "Caffeine (coffee)", "coffee", "Coffee", "espresso", "beer",
        "Tirzepatide 5 mg", "tirzepatide-2.5mg", "Semaglutide (Oral Daily)", "semaglutide oral daily",
        "Vitamin D3 (Cholecalciferol)", "vitamin d", "Vitamin-D", "Omega-3 EPA/DHA", "omega 3", "fish oil",
        "Magnesium L-Threonate", "magnesium", "Melatonin (ER / Bimodal)", "melatonin 3mg", "L-Theanine 200mg",
        "Nicotine (Gum / Pouch)", "nicotine pouch", "Electrolytes (Na+)", "Na+", "Alpha-GPC", "alpha gpc",
        "Rhodiola rosea (Salidroside)", "Ashwagandha (Withanolides)", "KSM-66 Ashwagandha", "Creatine HCl",
        "café", "CAFÉ", "Café au lait", "naïve", "Ашваганда", "咖啡因", "カフェイン", "카페인", "קפאין", "كافيين",
        "İbuprofen", "İ", "Kava", "K", "straße", "STRASSE", "ǅ", "ﬁsh oil", "Ωmega", "ΣΊΣΥΦΟΣ",
        "☕️ coffee", "☕", "💊", "🧪 nootropic 🧠", "𝔠𝔞𝔣𝔣𝔢𝔦𝔫𝔢", "𝐂𝐚𝐟𝐟𝐞𝐢𝐧𝐞", "👨‍👩‍👧 family pack", "🏳️‍🌈",
        "magnesium💊glycinate", "caffeine🧠", "😀1", "a😀b", "𐐀𐐨", "é", "é",
        "Kava", "cafe\u0301ine", "\u037e", "caffeine\u037e", "\u2028caffeine\u2029", "\u180ecaffeine",
    ]
    syllables = ["ka", "fe", "in", "zo", "lu", "mi", "tra", "vex", "on", "gly", "ci", "nate", "pep", "tide", "ol",
                 "ex", "ra", "ny", "qu", "sta", "bo", "lin", "dex", "tor", "xi"]
    extras = ["", " ", "-", "_", ".", "/", " (", ") ", "+", "  ", "\t", "é", "ü", "ß", "ø", "😀", "🧬", " "]
    units = ["", " 5 mg", " 250mg", " 1.5 g", " 10 IU", " x2", " ER", " (IR)", " — night", "#3"]
    while len(names) < 1000:
        n = rng.randint(1, 4)
        parts = ["".join(rng.choice(syllables) for _ in range(rng.randint(1, 3))) for _ in range(n)]
        word = parts[0]
        for p in parts[1:]:
            word += rng.choice(extras) + p
        style = rng.randrange(4)
        word = word.upper() if style == 0 else word.title() if style == 1 else word
        names.append(rng.choice(["", " ", "\t", " "]) + word + rng.choice(units) + rng.choice(["", " ", "\n"]))
    seen, unique = set(), []
    for n in names:
        if n not in seen:
            seen.add(n)
            unique.append(n)
    while len(unique) < 1000:  # dedupe can drop a few; top up deterministically
        cand = f"synthetic-{len(unique)}-{rng.choice(syllables)}"
        if cand not in seen:
            seen.add(cand)
            unique.append(cand)
    return unique[:1000]


def build_fixture(tokens: dict) -> dict:
    catalog = json.loads(read(COMPOUNDS_JSON))["compounds"]
    ref = SlotReference(tokens)
    cases = [ref.case(n) for n in fixture_names(catalog, random.Random(FIXTURE_SEED))]
    slots_hit = {c["slot"] for c in cases}
    fixed_hit = {c["canonicalKey"] for c in cases} & set(tokens["compoundFixedSlots"])
    if slots_hit != set(range(ref.palette_size)) or fixed_hit != set(tokens["compoundFixedSlots"]):
        raise ParseError("fixture does not reach every slot and every fixed compound")
    # The production path only ever hashes [a-z0-9_] keys, so the raw hash also gets non-ASCII and surrogate inputs.
    raw = ["", "a", "caffeine", "CAFFEINE", "café", "é", "é", "😀", "a😀b", "𝔠𝔞𝔣𝔣𝔢𝔦𝔫𝔢", "👨‍👩‍👧",
           "咖啡因", "\u0000", "￿", "\U0010ffff", "\U00010000", " ", "tirzepatide_sc", "x" * 257]
    raw_cases = [{"input": s, "utf16Length": len(s.encode("utf-16-le")) // 2,
                  "fnv": fnv1a32_utf16(s, tokens["compoundHash"]["offset"], tokens["compoundHash"]["prime"])}
                 for s in raw]
    return {
        "fixtureFormat": FIXTURE_FORMAT,
        "generator": "tools/gen_design_tokens.py (synthetic names; expected values re-derived by Kotlin and Swift)",
        "paletteSize": ref.palette_size,
        "cases": cases,
        "rawHashCases": raw_cases,
    }


# --------------------------------------------------------------------------------------------------------------------
# Swift rendering


def swift_str(s: str | None) -> str:
    if s is None:
        return "nil"
    out = []
    for ch in s:
        o = ord(ch)
        if ch in '"\\':
            out.append("\\" + ch)
        elif o < 0x20 or 0x7F <= o < 0xA0:
            out.append(f"\\u{{{o:X}}}")
        else:
            out.append(ch)
    return '"' + "".join(out) + '"'


def swift_num(v) -> str:
    return repr(float(v)) if isinstance(v, float) else str(v)


def swift_rgba(hex_str: str) -> str:
    rgb = hex_str[1:7]
    a = hex_str[7:9] or "FF"
    return f"RGBA8(0x{rgb}{a})"


def swift_ident(name: str) -> str:
    return f"`{name}`" if name in {"default", "void", "self", "Type", "protocol", "internal"} else name


def render_swift(t: dict) -> str:
    c = t["color"]
    L = []
    w = L.append
    w("// GENERATED by tools/gen_design_tokens.py from the Kotlin design sources (GooseTheme.kt, Tokens.kt,")
    w("// GooseCompoundColors.kt, Motion.kt, GooseSourceLabel.kt, GooseGlossary.kt). Do not edit by hand: change the")
    w("// Kotlin, then run `python3 tools/gen_design_tokens.py --write`. Same values as noop-android/spec/design-tokens.json.")
    w("")
    w("// swiftlint:disable file_length type_body_length")
    w("")
    w("/// Raw colour primitives (`GoosePrimitives`, GooseTheme.kt Layer 1). Screens read `GooseColorRoles`, not these.")
    w("public enum GoosePrimitive: String, CaseIterable, Sendable {")
    for n in c["primitives"]:
        w(f"    case {swift_ident(n)}")
    w("")
    w("    public var color: RGBA8 {")
    w("        switch self {")
    for n, h in c["primitives"].items():
        w(f"        case .{n}: return {swift_rgba(h)}")
    w("        }")
    w("    }")
    w("}")
    w("")
    w("/// The semantic colour roles of `GooseTokens` (GooseTheme.kt Layer 2), by name.")
    w("public enum GooseColorRole: String, CaseIterable, Sendable {")
    for n in c["roles"]:
        w(f"    case {n}")
    w("}")
    w("")
    w("/// `GooseTokens`: one value per role plus the HR-zone ramp and the compound palette.")
    w("public struct GooseColorRoles: Sendable, Equatable {")
    for n in c["roles"]:
        w(f"    public var {n}: RGBA8")
    w("    public var zoneColors: [RGBA8]")
    w("    public var compoundPalette: [RGBA8]")
    w("")
    w("    /// `GooseDarkTokens`.")
    w("    public static let dark = GooseColorRoles(")
    for n, h in c["roles"].items():
        w(f"        {n}: {swift_rgba(h)},")
    w("        zoneColors: [" + ", ".join(swift_rgba(h) for h in c["zoneColors"]) + "],")
    w("        compoundPalette: [" + ", ".join(swift_rgba(h) for h in t["compoundPalette"]) + "]")
    w("    )")
    w("")
    w("    public subscript(role: GooseColorRole) -> RGBA8 {")
    w("        get {")
    w("            switch role {")
    for n in c["roles"]:
        w(f"            case .{n}: return {n}")
    w("            }")
    w("        }")
    w("        set {")
    w("            switch role {")
    for n in c["roles"]:
        w(f"            case .{n}: {n} = newValue")
    w("            }")
    w("        }")
    w("    }")
    w("")
    w("    /// `resolveGooseTokens(tokens, pureOled, highContrast)`: Pure OLED first, then High Contrast on top of it.")
    w("    public func resolved(pureOled: Bool, highContrast: Bool) -> GooseColorRoles {")
    w("        var t = self")
    w("        if pureOled {")
    for n, h in c["variants"]["pureOled"]["set"].items():
        w(f"            t.{n} = {swift_rgba(h)}")
    w("        }")
    w("        if highContrast {")
    for n, src in c["variants"]["highContrast"]["copyRole"].items():
        w(f"            t.{n} = t.{src}")
    for n, h in c["variants"]["highContrast"]["set"].items():
        w(f"            t.{n} = {swift_rgba(h)}")
    w("        }")
    w("        return t")
    w("    }")
    w("")
    s = c["materialScrim"]
    w(f"    /// Material `scrim`: `{s['role']}.copy(alpha = {s['alpha']}f)` (gooseColorScheme).")
    w(f"    public var materialScrim: RGBA8 {{ {s['role']}.withAlpha8({s['alpha8']}) }}")
    w("}")
    w("")
    w("/// The bundled font families and the weights each one ships.")
    w("public enum GooseFontFamily: String, CaseIterable, Sendable {")
    for fam in t["fonts"]:
        w(f"    case {lower_first(fam)} = {swift_str(fam)}")
    w("")
    w("    public var weights: [Int] {")
    w("        switch self {")
    for fam, spec in t["fonts"].items():
        w(f"        case .{lower_first(fam)}: return {spec['weights']}")
    w("        }")
    w("    }")
    w("}")
    w("")
    w("/// `GooseType` text roles (GooseTheme.kt), in `GooseType.roles` order.")
    w("public enum GooseTypeRole: String, CaseIterable, Sendable {")
    for n in t["type"]:
        w(f"    case {n}")
    w("")
    w("    public var spec: GooseTypeSpec {")
    w("        switch self {")
    for n, s in t["type"].items():
        feats = "[" + ", ".join(swift_str(f) for f in s["features"]) + "]"
        w(f"        case .{n}: return GooseTypeSpec(family: .{lower_first(s['family'])}, weight: {s['weight']}, "
          f"size: {swift_num(s['size'])}, lineHeight: {swift_num(s['lineHeight'])}, "
          f"letterSpacing: {swift_num(s['letterSpacing'])}, features: {feats}, colorRole: .{s['colorRole']})")
    w("        }")
    w("    }")
    w("")
    w("    /// The closed set a feature may use (designsystem `GooseType`), public name -> role.")
    w("    public static let publicRoles: [(name: String, role: GooseTypeRole)] = [")
    for n, r in t["typePublic"].items():
        w(f"        ({swift_str(n)}, .{r}),")
    w("    ]")
    w("}")
    w("")
    w("/// Spacing in dp (== pt). `GooseSpacing` (designsystem Tokens.kt) is the public face.")
    w("public enum GooseSpacing {")
    for n, v in t["spacing"].items():
        w(f"    public static let {swift_ident(n)}: Double = {swift_num(float(v))}")
    w("")
    w("    /// Spine-only steps (`com.noop.ui.goose.GooseSpacing`), used inside goose components, not by features.")
    for n, v in t["spacingSpineOnly"].items():
        w(f"    public static let {swift_ident(n)}: Double = {swift_num(float(v))}")
    w("")
    w("    /// The 8 dp-anchored scale, in order.")
    w("    public static let steps: [Double] = [" + ", ".join(swift_num(float(v)) for v in t["spacingSteps"]) + "]")
    w("")
    w("    /// Every named value, public then spine-only, in source order.")
    w("    public static let all: [(name: String, value: Double)] = [")
    for n in list(t["spacing"]) + list(t["spacingSpineOnly"]):
        w(f"        ({swift_str(n)}, {swift_ident(n)}),")
    w("    ]")
    w("}")
    w("")
    w("/// Corner radii in dp (`GooseShapes`). `publicNames` is the designsystem subset a feature may use.")
    w("public enum GooseRadius {")
    for n, v in t["radius"].items():
        w(f"    public static let {swift_ident(n)}: Double = {swift_num(float(v))}")
    w("")
    w("    public static let all: [(name: String, value: Double)] = [")
    for n in t["radius"]:
        w(f"        ({swift_str(n)}, {swift_ident(n)}),")
    w("    ]")
    w("    public static let publicNames: [String] = [" + ", ".join(swift_str(n) for n in t["radiusPublic"]) + "]")
    w("}")
    w("")
    m = t["motion"]
    w("/// `GooseMotion` (designsystem Motion.kt). Under Reduce Motion every spec snaps (`specOrSnap`).")
    w("public enum GooseMotionTokens {")
    for n, s in m["springs"].items():
        w(f"    public static let {n} = GooseSpring(dampingRatio: {swift_num(s['dampingRatio'])}, "
          f"stiffness: {swift_num(s['stiffness'])})")
    for n, s in m["tweens"].items():
        bz = ", ".join(swift_num(float(x)) for x in s["cubicBezier"])
        w(f"    public static let {n} = GooseTween(durationMillis: {s['durationMillis']}, delayMillis: {s['delayMillis']}, "
          f"easing: GooseCubicBezier({bz}))")
    consts = [k for k in m if k not in ("springs", "tweens")]
    for k in consts:
        w(f"    public static let {k}: Double = {swift_num(float(m[k]))}")
    w("")
    w("    public static let springs: [(name: String, spec: GooseSpring)] = [" +
      ", ".join(f"({swift_str(n)}, {n})" for n in m["springs"]) + "]")
    w("    public static let tweens: [(name: String, spec: GooseTween)] = [" +
      ", ".join(f"({swift_str(n)}, {n})" for n in m["tweens"]) + "]")
    w("    public static let constants: [(name: String, value: Double)] = [" +
      ", ".join(f"({swift_str(k)}, {k})" for k in consts) + "]")
    w("}")
    w("")
    w("/// Typography limits (designsystem Tokens.kt / GooseTheme.kt).")
    w("public enum GooseTypeLimits {")
    w(f"    /// iOS caps Monument at `min(scale, {t['monumentMaxFontScale']})` as Android does.")
    w(f"    public static let monumentMaxFontScale: Double = {swift_num(float(t['monumentMaxFontScale']))}")
    w(f"    public static let minReadableSp: Double = {swift_num(float(t['minReadableSp']))}")
    w("")
    w("    public static func clampedMonumentFontScale(_ fontScale: Double) -> Double { min(fontScale, monumentMaxFontScale) }")
    w("}")
    w("")
    sl = t["sourceLabels"]
    w("/// Where a value came from (`GooseDataSourceKind`, GooseSourceLabel.kt): strap data is silent.")
    w("public enum GooseDataSourceKind: String, CaseIterable, Sendable, Codable {")
    for k in sl["kinds"]:
        w(f"    case {screaming_to_camel(k)} = {swift_str(k)}")
    w("")
    w("    /// Page-footer label; nil for the primary strap. `.ios` says Apple Health where Android says Health Connect.")
    w("    public func footerLabel(_ platform: GoosePlatform) -> String? {")
    w("        switch (self, platform) {")
    for k in sl["kinds"]:
        a, i = sl["footer"][k], sl["footerIOS"][k]
        if a == i:
            w(f"        case (.{screaming_to_camel(k)}, _): return {swift_str(a)}")
        else:
            w(f"        case (.{screaming_to_camel(k)}, .android): return {swift_str(a)}")
            w(f"        case (.{screaming_to_camel(k)}, .ios): return {swift_str(i)}")
    w("        }")
    w("    }")
    w("")
    w("    /// Suffix for an inline value or chart call-out. Only a modelled value carries one.")
    w("    public var inlineSuffix: String? {")
    w("        switch self {")
    for k in sl["kinds"]:
        w(f"        case .{screaming_to_camel(k)}: return {swift_str(sl['inlineSuffix'][k])}")
    w("        }")
    w("    }")
    w("}")
    w("")
    w("/// One human term per concept (`GooseGlossary` consts, END-STATE §2.1).")
    w("public enum GooseGlossary {")
    for k, v in t["glossary"].items():
        w(f"    public static let {screaming_to_camel(k)} = {swift_str(v)}")
    w("")
    w("    /// Every term by its Kotlin const name, in source order.")
    w("    public static let all: [(name: String, value: String)] = [")
    for k in t["glossary"]:
        w(f"        ({swift_str(k)}, {screaming_to_camel(k)}),")
    w("    ]")
    w("}")
    w("")
    h = t["compoundHash"]
    w("/// Compound colour slots (GooseCompoundColors.kt).")
    w("public enum GooseCompoundSlots {")
    w("    /// Catalog id -> palette slot, for the compounds people see most.")
    w("    public static let fixed: [String: Int] = [")
    for k, v in t["compoundFixedSlots"].items():
        w(f"        {swift_str(k)}: {v},")
    w("    ]")
    w(f"    /// FNV-1a 32-bit offset basis as a Kotlin `Int` ({h['offsetUnsigned']}).")
    w(f"    public static let fnvOffset: Int32 = {h['offset']}")
    w(f"    public static let fnvPrime: Int32 = {h['prime']}")
    w("}")
    w("")
    w("// swiftlint:enable file_length type_body_length")
    return "\n".join(L) + "\n"


# --------------------------------------------------------------------------------------------------------------------


def outputs() -> dict[Path, str]:
    tokens = build_tokens()
    return {
        JSON_OUT: render_json(tokens),
        SWIFT_OUT: render_swift(tokens),
        FIXTURE_OUT: render_json(build_fixture(tokens)),
    }


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = ap.add_mutually_exclusive_group(required=True)
    mode.add_argument("--write", action="store_true")
    mode.add_argument("--check", action="store_true")
    args = ap.parse_args(argv)
    try:
        want = outputs()
    except ParseError as e:
        print(f"gen_design_tokens: {e}", file=sys.stderr)
        return 2
    if args.write:
        for path, text in want.items():
            path.parent.mkdir(parents=True, exist_ok=True)
            if not path.is_file() or path.read_text(encoding="utf-8") != text:
                path.write_text(text, encoding="utf-8")
                print(f"wrote {path.relative_to(ROOT)}")
        return 0
    stale = 0
    for path, text in want.items():
        rel = str(path.relative_to(ROOT))
        have = path.read_text(encoding="utf-8") if path.is_file() else ""
        if have != text:
            stale += 1
            sys.stdout.writelines(difflib.unified_diff(have.splitlines(True), text.splitlines(True),
                                                       f"a/{rel} (committed)", f"b/{rel} (from Kotlin)", n=2))
            print(f"\nstale: {rel}")
    if stale:
        print("design tokens drifted from Kotlin: run `python3 tools/gen_design_tokens.py --write`", file=sys.stderr)
        return 1
    print(f"design tokens OK ({len(want)} files match the Kotlin sources)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
