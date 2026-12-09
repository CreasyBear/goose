#!/usr/bin/env python3
"""Build the launcher, themed-monochrome, status-bar and in-app brand marks from the goose logo.

Source: `assets_src/brand/goose-logo.png` (256 px, from CreasyBear/goose `docs/screenshots/goose-logo.png`):
a slate goose head and neck on a bone disc, with a sage cheek, on the slate tile. This script traces
the goose and cheek to vector outlines (marching squares on the anti-aliased edge, then
Douglas-Peucker), so the icons stay crisp at every density and never drift from the logo.

Usage:
  python3 tools/build_goose_brand_icons.py           # write the four drawables
  python3 tools/build_goose_brand_icons.py --check   # exit 1 if any drawable is stale
"""
from __future__ import annotations

import argparse
import math
import struct
import sys
import zlib
from pathlib import Path
from typing import Callable, Dict, List, Sequence, Tuple

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "assets_src/brand/goose-logo.png"
RES = ROOT / "noop-android/android/app/src/main/res/drawable"

# The logo's three inks, which are already the brand tokens: slate tile, bone disc, sage cheek.
SLATE, BONE, SAGE = (0x13, 0x18, 0x20), (0xE7, 0xEC, 0xF2), (0x48, 0xC7, 0x8E)
# The disc, measured on the source: centre (128, 128), radius 92.25 px.
DISC_C, DISC_R = 128.0, 92.25
# The 256 px tile is the visible icon, which an adaptive icon shows as the middle 72 of its 108 units.
ADAPTIVE_SCALE, ADAPTIVE_OFFSET = 72.0 / 256.0, 18.0
TOLERANCE_PX = 0.45
# The neck ends on the disc's edge. Drawing the disc (and clipping the masks) this far inside it makes the
# goose overlap the edge (by more than the outline tolerance), so no hairline seam shows.
INSET_PX = 1.0

Point = Tuple[float, float]


def load_png(path: Path) -> List[List[Tuple[int, int, int, int]]]:
    data = path.read_bytes()
    assert data[:8] == b"\x89PNG\r\n\x1a\n", "not a PNG"
    i, idat = 8, b""
    while i < len(data):
        (n,) = struct.unpack(">I", data[i : i + 4])
        kind, body = data[i + 4 : i + 8], data[i + 8 : i + 8 + n]
        i += 12 + n
        if kind == b"IHDR":
            w, h, depth, colour, _, _, interlace = struct.unpack(">IIBBBBB", body)
            assert (depth, colour, interlace) == (8, 6, 0), "expects 8-bit RGBA, not interlaced"
        elif kind == b"IDAT":
            idat += body
    raw, stride, prev, rows, p = zlib.decompress(idat), w * 4, bytearray(w * 4), [], 0
    for _ in range(h):
        kind, line = raw[p], bytearray(raw[p + 1 : p + 1 + stride])
        p += 1 + stride
        for x in range(stride):
            a = line[x - 4] if x >= 4 else 0
            b = prev[x]
            c = prev[x - 4] if x >= 4 else 0
            if kind == 1:
                line[x] = (line[x] + a) & 255
            elif kind == 2:
                line[x] = (line[x] + b) & 255
            elif kind == 3:
                line[x] = (line[x] + (a + b) // 2) & 255
            elif kind == 4:
                pa, pb, pc = abs(b - c), abs(a - c), abs(a + b - 2 * c)
                line[x] = (line[x] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        rows.append([tuple(line[x * 4 : x * 4 + 4]) for x in range(w)])
        prev = line
    return rows


def mix(p: Tuple[int, int, int, int], dark: Tuple[int, int, int], light: Tuple[int, int, int]) -> float:
    """Where [p] sits between two inks, 0 at [light] and 1 at [dark], from its projection on that axis."""
    axis = [d - l for d, l in zip(dark, light)]
    t = sum((v - l) * a for v, l, a in zip(p[:3], light, axis)) / sum(a * a for a in axis)
    return min(1.0, max(0.0, t))


def contours(field: Callable[[int, int], float], w: int, h: int) -> List[List[Point]]:
    """Closed iso-0.5 outlines of [field] (marching squares, linked into loops)."""
    def value(x: int, y: int) -> float:
        v = field(x, y) if 0 <= x < w and 0 <= y < h else 0.0
        # A sample exactly on the threshold would put a crossing on a shared corner and fork the loop.
        return v + 1e-6 if v == 0.5 else v

    def cross(a: Point, va: float, b: Point, vb: float) -> Point:
        t = (0.5 - va) / (vb - va)
        return (a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t)

    edges: Dict[Point, Point] = {}
    for y in range(-1, h):
        for x in range(-1, w):
            corners = [(x, y), (x + 1, y), (x + 1, y + 1), (x, y + 1)]
            vals = [value(*c) for c in corners]
            inside = [v >= 0.5 for v in vals]
            # Crossing points on the four cell sides, keyed so neighbouring cells share them.
            pts = {}
            for k in range(4):
                a, b = k, (k + 1) % 4
                if inside[a] != inside[b]:
                    # Always from the lower corner, so the two cells sharing this side get the same point.
                    lo, hi = (a, b) if corners[a] < corners[b] else (b, a)
                    pts[k] = cross(corners[lo], vals[lo], corners[hi], vals[hi])
            sides = sorted(pts)
            if len(sides) == 2:
                pairs = [(sides[0], sides[1])]
            elif len(sides) == 4:
                centre = sum(vals) / 4 >= 0.5
                pairs = [(0, 1), (2, 3)] if inside[1] != centre else [(0, 3), (1, 2)]
            else:
                continue
            for s0, s1 in pairs:
                p0, p1 = pts[s0], pts[s1]
                # Orient so the inside is on the left; then each loop links head to tail.
                a = corners[s0] if inside[s0] else corners[(s0 + 1) % 4]
                if (p1[0] - p0[0]) * (a[1] - p0[1]) - (p1[1] - p0[1]) * (a[0] - p0[0]) < 0:
                    p0, p1 = p1, p0
                edges[_key(p0)] = p1
    loops = []
    while edges:
        start, nxt = edges.popitem()
        loop = [start]
        while _key(nxt) in edges and _key(nxt) != start:
            loop.append(nxt)
            nxt = edges.pop(_key(nxt))
        if len(loop) > 8:
            loops.append(loop)
    return loops


def _key(p: Point) -> Point:
    return (round(p[0], 6), round(p[1], 6))


def simplify(points: List[Point], tol: float) -> List[Point]:
    """Douglas-Peucker on a closed loop, anchored at its two farthest-apart points."""
    def dp(seg: List[Point]) -> List[Point]:
        if len(seg) < 3:
            return seg
        (ax, ay), (bx, by) = seg[0], seg[-1]
        length = math.hypot(bx - ax, by - ay) or 1e-9
        far, idx = 0.0, 0
        for i in range(1, len(seg) - 1):
            d = abs((bx - ax) * (ay - seg[i][1]) - (ax - seg[i][0]) * (by - ay)) / length
            if d > far:
                far, idx = d, i
        if far <= tol:
            return [seg[0], seg[-1]]
        return dp(seg[: idx + 1])[:-1] + dp(seg[idx:])

    split = max(range(len(points)), key=lambda i: (points[i][0] - points[0][0]) ** 2 + (points[i][1] - points[0][1]) ** 2)
    return dp(points[: split + 1])[:-1] + dp(points[split:] + [points[0]])[:-1]


def fmt(v: float) -> str:
    return f"{v:.2f}".rstrip("0").rstrip(".")


def path_data(loops: List[List[Point]], scale: float, offset: float) -> str:
    return "".join(
        "M" + "L".join(f"{fmt(offset + x * scale)},{fmt(offset + y * scale)}" for x, y in loop) + "Z" for loop in loops
    )


def disc(cx: float, cy: float, r: float) -> str:
    return f"M{fmt(cx - r)},{fmt(cy)}A{fmt(r)},{fmt(r)} 0 1,1 {fmt(cx + r)},{fmt(cy)}A{fmt(r)},{fmt(r)} 0 1,1 {fmt(cx - r)},{fmt(cy)}Z"


def trace() -> Tuple[List[List[Point]], List[List[Point]]]:
    rows = load_png(SOURCE)
    h, w = len(rows), len(rows[0])

    def in_disc(x: int, y: int) -> float:
        return min(1.0, max(0.0, DISC_R - math.hypot(x + 0.5 - DISC_C, y + 0.5 - DISC_C) + 0.5))

    def sage(p: Tuple[int, int, int, int]) -> bool:
        return p[1] - p[0] > 20

    # The goose is everything not bone inside the disc (the cheek included); its neck runs off the disc's edge.
    goose = contours(lambda x, y: min(in_disc(x, y), 1.0 if sage(rows[y][x]) else 1.0 - mix(rows[y][x], BONE, SLATE)), w, h)
    cheek = contours(lambda x, y: mix(rows[y][x], SAGE, SLATE) if sage(rows[y][x]) else 0.0, w, h)
    return [simplify(l, TOLERANCE_PX) for l in goose], [simplify(l, TOLERANCE_PX) for l in cheek]


def vector(size_dp: int, viewport: int, body: str, comment: str) -> str:
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!-- Generated by tools/build_goose_brand_icons.py from assets_src/brand/goose-logo.png. Do not edit. -->\n"
        f"<!-- {comment} -->\n"
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        f'    android:width="{size_dp}dp"\n    android:height="{size_dp}dp"\n'
        f'    android:viewportWidth="{viewport}"\n    android:viewportHeight="{viewport}">\n'
        + body
        + "</vector>\n"
    )


def path(fill: str, data: str, even_odd: bool = False) -> str:
    rule = '\n        android:fillType="evenOdd"' if even_odd else ""
    return f'    <path\n        android:fillColor="{fill}"{rule}\n        android:pathData="{data}" />\n'


def build() -> Dict[str, str]:
    goose, cheek = trace()

    def mask(fill: str, scale: float, offset: float) -> str:
        # The disc with the goose cut out and the cheek left standing, clipped to the disc: the logo in one ink.
        c = offset + DISC_C * scale
        data = disc(c, c, (DISC_R + 1) * scale) + path_data(goose, scale, offset) + path_data(cheek, scale, offset)
        return (
            f'    <group>\n        <clip-path android:pathData="{disc(c, c, (DISC_R - INSET_PX) * scale)}" />\n'
            + path(fill, data, even_odd=True).replace("\n    ", "\n        ").replace("    <path", "        <path", 1)
            + "    </group>\n"
        )

    s, o = ADAPTIVE_SCALE, ADAPTIVE_OFFSET
    c = o + DISC_C * s
    foreground = (
        path("#FFE7ECF2", disc(c, c, (DISC_R - INSET_PX) * s))
        + path("#FF131820", path_data(goose, s, o))
        + path("#FF48C78E", path_data(cheek, s, o))
    )
    # In-app mark (GooseBrandEmblem): the disc alone on a 100-unit square, clipped so the neck stops at its edge.
    m_scale = 50.0 / DISC_R
    m_offset = 50.0 - DISC_C * m_scale
    mark = (
        f'    <group>\n        <clip-path android:pathData="{disc(50, 50, 50 - INSET_PX * m_scale)}" />\n'
        + "".join(
            p.replace("    <path", "        <path", 1).replace("\n        android:", "\n            android:")
            for p in (
                path("#FFE7ECF2", disc(50, 50, 50)),
                path("#FF131820", path_data(goose, m_scale, m_offset)),
                path("#FF48C78E", path_data(cheek, m_scale, m_offset)),
            )
        )
        + "    </group>\n"
    )
    # Status bar: the disc fills 22 of the 24 units.
    status_scale = 11.0 / DISC_R
    status_offset = 12.0 - DISC_C * status_scale
    return {
        "ic_launcher_foreground.xml": vector(
            108, 108, foreground, "Adaptive launcher and splash foreground: the goose logo's disc, goose and cheek over the slate background.",
        ),
        "ic_launcher_monochrome.xml": vector(
            108, 108, mask("#FF000000", s, o), "Themed-icon mask: the disc with the goose cut out; the system tints it.",
        ),
        "goose_logo_mark.xml": vector(
            100, 100, mark, "In-app brand mark (GooseBrandEmblem): the goose logo's disc, goose and cheek.",
        ),
        "ic_stat_goose.xml": vector(
            24, 24, mask("#FFFFFFFF", status_scale, status_offset), "Status-bar small icon: the same one-ink goose disc as an alpha mask.",
        ),
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="fail if a drawable differs from a fresh build")
    args = parser.parse_args(argv)
    stale = []
    for name, text in build().items():
        target = RES / name
        if args.check:
            if not target.is_file() or target.read_text(encoding="utf-8") != text:
                stale.append(name)
        else:
            target.write_text(text, encoding="utf-8")
    if stale:
        print("stale goose icons (run tools/build_goose_brand_icons.py): " + ", ".join(stale))
        return 1
    print("goose icons " + ("up to date" if args.check else "written"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
