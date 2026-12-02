#!/usr/bin/env python3
"""Deterministic Offline 2bpp Bayer Companion Tile Atlas Compiler for Pocket Pond World (RC-H12.2).

Zero third-party dependencies (stdlib only) and zero network calls. Reuses orthonormal 4-entry
PLTE (`PLTE_RGB_BASIS`), `BAYER_4X4`, `PixelGrid`, and `decode_2bpp_png` directly from
`tools/build_goose_twin_atlas.py` so `goose_twin_atlas.png` remains 100% untouched.

Generates:
  1. noop-android/android/app/src/main/res/drawable-nodpi/goose_pond_tiles.png
     - 384x192 ISO 2bpp indexed PNG (bit_depth=2, color_type=3, 4-entry orthonormal PLTE + tRNS)
     - Metadata-free (strictly IHDR, PLTE, tRNS, IDAT, IEND) for byte-identical SHA-256
     - Band 0 (y=0..119): DAY_POND (0,0) & NIGHT_POND (192,0), 192x120 each, <= 22% sky stipple
     - Band 1 (y=120..167): 6 habit landmarks x 3 tiers (18 x 24x24) + PERTH_BLACK_SWAN (2f),
       TACKING_POND_DINGHY (2f), LANDMARK_LIGHT_HALO (2f), SURVEY_STAKE (1f)
     - Band 2 (y=168..191): 12x12 micro-sprites: LILYPAD_FROG (2f), LOTUS_LILYPAD (2f),
       CATTAIL_REEDS (2f), TAP_WATER_RIPPLE (3f), CURIOSITY_PIP (2f), STEAM_WISPS (2f)
  2. noop-android/android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GoosePondAtlasLut.kt
     - Pure Kotlin/JVM (0 Android imports, 0 heap allocations at draw time)
     - Embedded POND_ATLAS_SHA256 golden digest lock

Provenance: 100% first-party clean-room procedural pixel art (SPDX: FIRST-PARTY).
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import math
from pathlib import Path
import struct
import sys
from typing import Dict, List, Sequence, Tuple
import zlib

REPO_ROOT = Path(__file__).resolve().parent.parent
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from tools.build_goose_twin_atlas import (  # noqa: E402
    BAYER_4X4,
    PLTE_RGB_BASIS,
    PixelGrid,
    bayer_threshold,
    decode_2bpp_png,
    round_half_away,
)

POND_ATLAS_W = 384
POND_ATLAS_H = 192
POND_WORLD_W = 192
POND_WORLD_H = 120
KEYHOLE_SRC_X = 48
KEYHOLE_SRC_Y = 12
KEYHOLE_SIZE_PX = 96

LANDMARK_CELL_PX = 24
MICRO_CELL_PX = 12
HORIZON_Y = 22

MAX_POND_PNG_BYTES = 6_144
MAX_POND_SKY_STIPPLE = 0.22

DEFAULT_PNG_PATH = (
    REPO_ROOT
    / "noop-android"
    / "android"
    / "app"
    / "src"
    / "main"
    / "res"
    / "drawable-nodpi"
    / "goose_pond_tiles.png"
)
DEFAULT_KT_PATH = (
    REPO_ROOT
    / "noop-android"
    / "android"
    / "biohack-core"
    / "src"
    / "main"
    / "kotlin"
    / "com"
    / "noop"
    / "biohack"
    / "twin"
    / "GoosePondAtlasLut.kt"
)


@dataclass(frozen=True)
class PondBackdropSpec:
    enum_name: str
    code: str
    x: int
    y: int
    is_night: bool


@dataclass(frozen=True)
class PondLandmarkTileSpec:
    enum_name: str
    landmark_index: int
    signal_role: str


@dataclass(frozen=True)
class PondSpriteSpec:
    enum_name: str
    x: int
    y: int
    size: int
    frames: int
    signal_role: str


@dataclass(frozen=True)
class PondSkyMetrics:
    enum_name: str
    sky_lit: int
    sky_total: int

    @property
    def sky_ratio(self) -> float:
        return self.sky_lit / max(1, self.sky_total)


@dataclass(frozen=True)
class PondAtlasBuildResult:
    atlas: List[List[int]]
    png_bytes: bytes
    sha256: str
    kotlin_source: str
    sky_metrics: Tuple[PondSkyMetrics, ...]


POND_BACKDROP_SPECS: Tuple[PondBackdropSpec, ...] = (
    PondBackdropSpec("DAY_POND", "P0", 0, 0, False),
    PondBackdropSpec("NIGHT_POND", "P1", 192, 0, True),
)

LANDMARK_TILE_SPECS: Tuple[PondLandmarkTileSpec, ...] = (
    PondLandmarkTileSpec("MOON_SHRINE", 0, "SLEEP"),
    PondLandmarkTileSpec("ESPRESSO_SHACK", 1, "COPPER_WARNING"),
    PondLandmarkTileSpec("SAILING_PIER", 2, "STRAIN"),
    PondLandmarkTileSpec("COZY_CAMPFIRE", 3, "COPPER_WARNING"),
    PondLandmarkTileSpec("CEDAR_TRACK", 4, "RECOVERY_LOW"),
    PondLandmarkTileSpec("LAB_GREENHOUSE", 5, "LAB_ACTIVE"),
)

# Band 1 tail (24x24 cells after the 18 landmark tier cells: cell indices 18..24)
# Row 0 (y=120) holds cells 0..15; Row 1 (y=144) holds cells 16..31.
# Cell 18 -> (48, 144), Cell 20 -> (96, 144), Cell 22 -> (144, 144), Cell 24 -> (192, 144)
POND_SPRITE_SPECS: Tuple[PondSpriteSpec, ...] = (
    PondSpriteSpec("PERTH_BLACK_SWAN", 48, 144, 24, 2, "RECOVERY_LOW"),
    PondSpriteSpec("TACKING_POND_DINGHY", 96, 144, 24, 2, "COPPER_WARNING"),
    PondSpriteSpec("LANDMARK_LIGHT_HALO", 144, 144, 24, 2, "COPPER_WARNING"),
    PondSpriteSpec("SURVEY_STAKE", 192, 144, 24, 1, "COPPER_WARNING"),
    # Band 2 (y=168, 12x12 micro-sprites)
    PondSpriteSpec("LILYPAD_FROG", 0, 168, 12, 2, "RECOVERY_HIGH"),
    PondSpriteSpec("LOTUS_LILYPAD", 24, 168, 12, 2, "LAB_ACTIVE"),
    PondSpriteSpec("CATTAIL_REEDS", 48, 168, 12, 2, "COPPER_WARNING"),
    PondSpriteSpec("TAP_WATER_RIPPLE", 72, 168, 12, 3, "STRAIN"),
    PondSpriteSpec("CURIOSITY_PIP", 108, 168, 12, 2, "COPPER_WARNING"),
    PondSpriteSpec("STEAM_WISPS", 132, 168, 12, 2, "COPPER_WARNING"),
)


def pond_signed_depth(x: float, y: float) -> float:
    """Analytic 192x120 Pocket Pond signed depth matching GoosePondWorldEngine.pondSignedDepth.

    > 0.0 inside pond water (> 0.08 swim threshold), <= 0.0 on terraced shoreline land and
    on the center keyhole stepping-stone spit at (96, 77).
    """
    if y < 36.0:
        return -1.0
    dx = (x - 96.0) / 53.0
    dy = (y - 69.0) / 24.5
    theta = math.atan2(dy, dx)
    wave = 0.08 * math.sin(2.0 * theta + 0.5) + 0.05 * math.cos(3.0 * theta - 0.4)
    basin = 1.0 - (math.hypot(dx, dy) + wave)
    spit_r = math.hypot((x - 96.0) / 7.5, (y - 77.0) / 3.8)
    spit_depth = (spit_r - 1.0) * 0.75
    return min(basin, spit_depth)


def landmark_cell_xy(landmark_index: int, tier: int) -> Tuple[int, int]:
    """Map (landmark_index in 0..5, tier in 1..3) -> (atlas_x, atlas_y) in Band 1."""
    if not (0 <= landmark_index <= 5 and 1 <= tier <= 3):
        raise ValueError(f"Invalid landmark/tier: {landmark_index}, {tier}")
    cell_idx = landmark_index * 3 + (tier - 1)
    return (cell_idx % 16) * LANDMARK_CELL_PX, 120 + (cell_idx // 16) * LANDMARK_CELL_PX


def blit_pond_grid(atlas: List[List[int]], grid: PixelGrid, ox: int, oy: int) -> None:
    if ox < 0 or oy < 0 or ox + grid.w > POND_ATLAS_W or oy + grid.h > POND_ATLAS_H:
        raise ValueError(
            f"Blit rect ({ox}, {oy}, {grid.w}, {grid.h}) exceeds {POND_ATLAS_W}x{POND_ATLAS_H}"
        )
    for y in range(grid.h):
        atlas[oy + y][ox : ox + grid.w] = grid.rows[y]


def fill_rect(g: PixelGrid, x0: int, y0: int, w: int, h: int, code: int) -> None:
    for dy in range(h):
        for dx in range(w):
            g.px(x0 + dx, y0 + dy, code)


def measure_pond_sky(atlas: List[List[int]], spec: PondBackdropSpec) -> PondSkyMetrics:
    lit = tot = 0
    for y in range(HORIZON_Y):
        row = atlas[spec.y + y]
        for x in range(POND_WORLD_W):
            tot += 1
            if row[spec.x + x] != 0:
                lit += 1
    return PondSkyMetrics(spec.enum_name, lit, tot)


def compile_pond_backdrops(atlas: List[List[int]]) -> Tuple[PondSkyMetrics, ...]:
    """Compile Band 0: DAY_POND (0,0) and NIGHT_POND (192,0) 192x120 cove worlds."""
    metrics: List[PondSkyMetrics] = []
    for spec in POND_BACKDROP_SPECS:
        ox = spec.x
        oy = spec.y
        is_night = spec.is_night

        for y in range(POND_WORLD_H):
            row = atlas[oy + y]
            for x in range(POND_WORLD_W):
                by = bayer_threshold(x, y)
                code = 0

                if y < HORIZON_Y:
                    if is_night:
                        if y >= 12 and ((y - 12) / 10.0) * 0.16 > by:
                            code = 1
                    else:
                        dawn_grad = (y / float(HORIZON_Y)) * 0.20
                        if dawn_grad > by:
                            code = 1
                elif y == HORIZON_Y:
                    code = 1 if ((x + y) & 1) == 0 else 0
                else:
                    depth = pond_signed_depth(float(x), float(y))
                    if depth > 0.0:
                        if depth < 0.055:
                            # Crisp Bayer stone & shoreline foam lip
                            code = 2 if 0.22 > by else (1 if 0.68 > by else 0)
                        elif depth < 0.20:
                            # Shallow cove shelf
                            shimmer = 0.14 if is_night else 0.24
                            code = 1 if shimmer > by else 0
                        else:
                            # Deep cove water with quiet horizontal wave crests
                            crest = ((y % 7) == 0) and (((x + y * 3) % 13) < 3)
                            if crest:
                                code = 1 if is_night else 2
                            elif (0.06 if is_night else 0.12) > by:
                                code = 1
                    else:
                        # Terraced shoreline & keyhole stepping-stone islet
                        bank_dist = -depth
                        turf = (0.10 if is_night else 0.22) + (0.14 if bank_dist < 0.10 else 0.0)
                        if turf > by:
                            code = 1
                        # Subtle footpath ring connecting the 6 shoreline slots
                        if y >= 34 and 0.22 < bank_dist < 0.31 and ((x + y) % 3 == 0):
                            if 0.38 > by:
                                code = 2 if not is_night else 1

                row[ox + x] = code

        # Celestial details inside upper sky (kept well below 22% stipple ceiling)
        if is_night:
            stars = (
                (14, 6), (38, 12), (62, 5), (88, 9), (114, 4),
                (138, 11), (168, 6), (182, 14), (50, 16), (154, 15),
            )
            for sx, sy in stars:
                atlas[oy + sy][ox + sx] = 2
            # Crescent moon at (24, 9)
            for dy in range(-4, 5):
                for dx in range(-4, 5):
                    if dx * dx + dy * dy <= 16 and (dx - 2) ** 2 + (dy - 1) ** 2 > 11:
                        atlas[oy + 9 + dy][ox + 24 + dx] = 2
        else:
            # Editorial Dawn sun disc at (26, 11) + two light clouds
            for dy in range(-4, 5):
                for dx in range(-4, 5):
                    d2 = dx * dx + dy * dy
                    if d2 <= 12:
                        atlas[oy + 11 + dy][ox + 26 + dx] = 3
                    elif d2 <= 20 and ((dx + dy) & 1) == 0:
                        atlas[oy + 11 + dy][ox + 26 + dx] = 2
            for cx, cy in ((78, 8), (138, 10)):
                for d in range(-5, 6):
                    atlas[oy + cy + 1][ox + cx + d] = 1
                    if abs(d) <= 3:
                        atlas[oy + cy][ox + cx + d] = 2

        m = measure_pond_sky(atlas, spec)
        if m.sky_ratio > MAX_POND_SKY_STIPPLE:
            raise SystemExit(
                f"[POND SKY STIPPLE GATE FAILED] {spec.enum_name}: "
                f"{m.sky_ratio:.1%} > {MAX_POND_SKY_STIPPLE:.0%}"
            )
        metrics.append(m)
    return tuple(metrics)


def compile_landmark_tile(name: str, tier: int) -> PixelGrid:
    """Compile one 24x24 architectural landmark tile with clean 1px border for Obsidian contour."""
    g = PixelGrid(LANDMARK_CELL_PX, LANDMARK_CELL_PX)
    cx, cy = 12, 13

    if name == "MOON_SHRINE":
        fill_rect(g, cx - 7, cy + 5, 15, 2, 2)
        fill_rect(g, cx - 5, cy + 3, 11, 2, 1)
        if tier == 1:
            fill_rect(g, cx - 2, cy - 4, 5, 7, 2)
            fill_rect(g, cx - 4, cy - 6, 9, 2, 2)
            g.px(cx, cy - 2, 3)
            g.px(cx, cy - 1, 3)
        else:
            fill_rect(g, cx - 6, cy - 6, 2, 9, 2)
            fill_rect(g, cx + 5, cy - 6, 2, 9, 2)
            fill_rect(g, cx - 8, cy - 8, 17, 2, 2)
            fill_rect(g, cx - 6, cy - 5, 13, 1, 3)
            fill_rect(g, cx - 3, cy, 7, 3, 3)
            g.px(cx - 1, cy - 10, 2)
            g.px(cx, cy - 11, 2)
            g.px(cx + 1, cy - 10, 3)
            if tier >= 3:
                fill_rect(g, cx - 9, cy - 1, 2, 5, 3)
                fill_rect(g, cx + 8, cy - 1, 2, 5, 3)
    elif name == "ESPRESSO_SHACK":
        w = 12 if tier == 1 else 16
        x0 = cx - (w // 2)
        fill_rect(g, x0, cy - 4, w, 10, 2)
        fill_rect(g, x0 - 1, cy - 6, w + 2, 2, 3)  # Braun Copper awning
        fill_rect(g, x0 + 2, cy - 3, w - 4, 4, 1)  # Service window
        fill_rect(g, cx - 1, cy - 1, 3, 2, 2)      # Ceramic espresso cup
        g.px(cx + 2, cy - 1, 3)                    # ET66 orange switch
        fill_rect(g, x0 + w - 3, cy - 9, 2, 3, 2)  # Flue
        g.px(x0 + w - 2, cy - 11, 3)
        if tier >= 2:
            fill_rect(g, cx - 5, cy + 7, 3, 1, 2)
            fill_rect(g, cx + 1, cy + 7, 3, 1, 2)
        if tier >= 3:
            fill_rect(g, x0 + 1, cy - 11, 6, 5, 2)
            fill_rect(g, x0 + 2, cy - 10, 4, 3, 1)
            g.px(x0 + 4, cy - 9, 3)
    elif name == "SAILING_PIER":
        steps = 6 if tier == 1 else 8
        for s in range(steps):
            py = cy + 1 + s
            if py <= 21:
                fill_rect(g, cx - 3, py, 7, 1, 3 if (s % 2 == 0) else 2)
        g.seg(cx - 4, cy + 1, cx - 4, cy + 7, 0.5, 2)
        g.seg(cx + 4, cy + 1, cx + 4, cy + 7, 0.5, 2)
        if tier >= 2:
            fill_rect(g, cx - 6, cy - 5, 12, 6, 2)
            fill_rect(g, cx - 7, cy - 7, 14, 2, 3)
            fill_rect(g, cx - 4, cy - 9, 8, 2, 2)
            fill_rect(g, cx - 2, cy - 2, 4, 3, 1)
        if tier >= 3:
            fill_rect(g, cx + 6, cy - 10, 3, 10, 2)
            fill_rect(g, cx + 5, cy - 11, 5, 2, 3)
    elif name == "COZY_CAMPFIRE":
        fill_rect(g, cx - 4, cy + 3, 9, 2, 2)
        g.disk(cx, cy, 3.0, 3.6, lambda _nx, _ny, x, y: 3 if ((x + y) & 1) == 0 else 2)
        g.px(cx, cy - 5, 3)
        if tier >= 2:
            fill_rect(g, cx - 9, cy - 3, 1, 7, 2)
            for hx in range(-8, -3):
                sag = 1 if abs(hx + 5.5) < 1.8 else 0
                g.px(cx + hx, cy - 1 + sag, 2)
                g.px(cx + hx, cy + sag, 3)
        if tier >= 3:
            fill_rect(g, cx + 6, cy - 4, 1, 8, 2)
            g.px(cx + 4, cy - 5, 3)
            g.px(cx + 7, cy - 6, 3)
    elif name == "CEDAR_TRACK":
        for a in range(18):
            ang = (a / 18.0) * math.tau
            g.px(cx + math.cos(ang) * 8.5, cy + 4.0 + math.sin(ang) * 3.0, 3)
        if tier == 1:
            fill_rect(g, cx - 1, cy - 4, 3, 7, 2)
            g.px(cx, cy - 5, 3)
        else:
            fill_rect(g, cx - 6, cy - 5, 12, 8, 2)
            fill_rect(g, cx - 5, cy - 7, 10, 2, 3)
            fill_rect(g, cx - 4, cy - 5, 1, 8, 3)
            fill_rect(g, cx + 3, cy - 5, 1, 8, 3)
            fill_rect(g, cx - 2, cy - 2, 3, 3, 3)
            g.px(cx + 3, cy - 9, 2)
            if tier >= 3:
                fill_rect(g, cx - 9, cy - 1, 3, 4, 2)
                g.px(cx - 8, cy, 3)
    elif name == "LAB_GREENHOUSE":
        fill_rect(g, cx - 7, cy + 4, 15, 2, 2)
        if tier == 1:
            fill_rect(g, cx - 5, cy - 2, 4, 6, 2)
            fill_rect(g, cx + 1, cy - 2, 4, 6, 2)
            fill_rect(g, cx - 4, cy - 1, 2, 4, 3)
            fill_rect(g, cx + 2, cy - 1, 2, 4, 3)
        else:
            fill_rect(g, cx - 6, cy - 4, 13, 8, 2)
            fill_rect(g, cx - 4, cy - 6, 9, 2, 2)
            for gx in (-4, 0, 4):
                fill_rect(g, cx + gx, cy - 4, 1, 8, 1)
            fill_rect(g, cx - 3, cy - 2, 2, 4, 3)
            fill_rect(g, cx + 1, cy - 2, 2, 4, 3)
            if tier >= 3:
                fill_rect(g, cx + 4, cy - 9, 4, 4, 3)
                g.px(cx + 7, cy - 10, 2)
    else:
        raise ValueError(f"Unknown landmark tile: {name}")

    return g.apply_contour_and_mono_perf()


def compile_pond_sprite_frame(spec: PondSpriteSpec, f: int) -> PixelGrid:
    """Compile one frame of a 24x24 or 12x12 companion pond sprite."""
    g = PixelGrid(spec.size, spec.size)
    name = spec.enum_name

    if name == "PERTH_BLACK_SWAN":
        # WA Cygnus atratus (facing right in atlas; mirrored via scaleX when swimming left)
        bob = f & 1
        # Charcoal/Obsidian body with crisp Bone white primary wing stripe
        g.disk(10.5, 14.0 + bob, 5.5, 3.0, lambda _nx, ny, x, y: 2 if (-0.35 < ny < 0.15 and x < 12) else 2 if (x == 7 and y == 14 + bob) else (3 if (x == 9 and y == 14 + bob) else 2))
        # Darken body interior to code 1 after contour via explicit wing contrast while keeping outer silhouette code 2
        for bx in range(7, 15):
            g.px(bx, 15 + bob, 2)
        # Graceful S-neck & head
        g.seg(14, 13 + bob, 16, 7 + bob, 1.1, 2)
        g.disk(16.5, 6.8 + bob, 2.0, 1.6, lambda _nx, _ny, _x, _y: 2)
        g.px(16, 6 + bob, 1)  # Eye
        # Signature crimson/accent bill with white bar
        g.px(18, 7 + bob, 3)
        g.px(19, 7 + bob, 2)
        g.px(20, 7 + bob, 3)
        # Waterline wake
        for wx in (4, 6, 9, 13):
            g.px(wx + f, 18, 3 if (wx == 6) else 2)
    elif name == "TACKING_POND_DINGHY":
        bob = f & 1
        fill_rect(g, 5, 15 + bob, 13, 2, 3)
        fill_rect(g, 6, 17 + bob, 11, 1, 2)
        g.seg(12, 4 + bob, 12, 14 + bob, 0.5, 3)
        for h in range(9):
            w = max(1, int((9 - h) * 0.65))
            for sx in range(w):
                g.px(13 + sx, 13 + bob - h, 2)
        g.px(4 - f, 18, 2)
        g.px(7 + f, 19, 3)
    elif name == "LANDMARK_LIGHT_HALO":
        rad = 8.5 + f * 0.8
        for y in range(2, 22):
            for x in range(2, 22):
                d = math.hypot(x - 11.5, (y - 11.5) * 1.15)
                if d <= rad and ((1.0 - d / rad) * 0.42) > bayer_threshold(x + f, y):
                    g.px(x, y, 3)
    elif name == "SURVEY_STAKE":
        fill_rect(g, 11, 8, 2, 9, 2)
        fill_rect(g, 9, 16, 6, 1, 2)
        g.px(13, 9, 3)
        g.px(14, 9, 3)
    elif name == "LILYPAD_FROG":
        hop = 2 if f == 1 else 0
        fill_rect(g, 3, 6 - hop, 5, 3, 3)
        g.px(4, 5 - hop, 2)
        g.px(7, 5 - hop, 2)
        if f == 1:
            g.px(2, 9 - hop, 3)
            g.px(8, 9 - hop, 3)
        else:
            g.px(7, 7, 2)  # Vocal sac glint
    elif name == "LOTUS_LILYPAD":
        for dy in range(-2, 3):
            for dx in range(-4, 5):
                if (dx * dx) / 16.0 + (dy * dy) / 5.0 <= 1.0 and not (dx > 1 and dy == 0):
                    g.px(6 + dx, 7 + dy, 3 if ((dx + dy) & 1) == 0 else 2)
        if f == 1:
            g.px(5, 4, 2)
            g.px(6, 3, 2)
            g.px(7, 4, 3)
    elif name == "CATTAIL_REEDS":
        sway = f & 1
        for rx, top_y in ((3, 3), (6, 2), (8, 4)):
            for y in range(top_y + 2, 10):
                g.px(rx + (sway if y <= top_y + 3 else 0), y, 2)
            g.px(rx + sway, top_y, 3)
            g.px(rx + sway, top_y + 1, 3)
    elif name == "TAP_WATER_RIPPLE":
        rx_rad = (2.2, 3.4, 4.4)[f]
        ry_rad = (1.3, 2.0, 2.6)[f]
        steps = (8, 12, 14)[f]
        for a in range(steps):
            ang = (a / float(steps)) * math.tau
            px = round_half_away(5.5 + math.cos(ang) * rx_rad)
            py = round_half_away(6.0 + math.sin(ang) * ry_rad)
            if 1 <= px <= 10 and 1 <= py <= 10:
                g.px(px, py, 3 if (a & 1) == 0 else 2)
    elif name == "CURIOSITY_PIP":
        bob = f & 1
        fill_rect(g, 5, 2 + bob, 2, 4, 3)
        fill_rect(g, 5, 8 + bob, 2, 1, 2)
    elif name == "STEAM_WISPS":
        g.px(4 + f, 9, 2)
        g.px(5 + f, 8, 2)
        g.px(6 - f, 6, 3)
        g.px(5 - f, 5, 2)
        g.px(6 + f, 3, 2)
        g.px(7, 2 + f, 3)
    else:
        raise ValueError(f"Unknown pond sprite: {name}")

    return g.apply_contour_and_mono_perf()


def compile_landmarks_and_sprites(atlas: List[List[int]]) -> None:
    for lm in LANDMARK_TILE_SPECS:
        for tier in (1, 2, 3):
            ox, oy = landmark_cell_xy(lm.landmark_index, tier)
            blit_pond_grid(atlas, compile_landmark_tile(lm.enum_name, tier), ox, oy)

    for sp in POND_SPRITE_SPECS:
        for f in range(sp.frames):
            blit_pond_grid(atlas, compile_pond_sprite_frame(sp, f), sp.x + f * sp.size, sp.y)


def encode_pond_2bpp_png(atlas: Sequence[Sequence[int]]) -> bytes:
    """Encode 384x192 2bpp indexed ISO PNG with orthonormal 4-entry PLTE + tRNS."""
    h = len(atlas)
    w = len(atlas[0]) if h else 0
    if (w, h) != (POND_ATLAS_W, POND_ATLAS_H):
        raise ValueError(f"Pond atlas must be {POND_ATLAS_W}x{POND_ATLAS_H}, got {w}x{h}")

    def png_chunk(tag: bytes, payload: bytes) -> bytes:
        crc = zlib.crc32(payload, zlib.crc32(tag)) & 0xFFFFFFFF
        return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", w, h, 2, 3, 0, 0, 0)
    plte = bytes(ch for rgb in PLTE_RGB_BASIS for ch in rgb)
    trns = bytes([0])

    row_bytes = w // 4
    raw = bytearray()
    prev = bytearray(row_bytes)
    for y in range(h):
        row = atlas[y]
        packed = bytearray(
            ((row[bx * 4] & 3) << 6)
            | ((row[bx * 4 + 1] & 3) << 4)
            | ((row[bx * 4 + 2] & 3) << 2)
            | (row[bx * 4 + 3] & 3)
            for bx in range(row_bytes)
        )
        f0 = packed
        f1 = bytearray((packed[i] - (packed[i - 1] if i else 0)) & 0xFF for i in range(row_bytes))
        f2 = bytearray((packed[i] - prev[i]) & 0xFF for i in range(row_bytes))
        best_type, best_scan = min(
            ((0, f0), (1, f1), (2, f2)),
            key=lambda t: sum(min(v, 256 - v) for v in t[1]),
        )
        raw.append(best_type)
        raw.extend(best_scan)
        prev = packed

    compressor = zlib.compressobj(level=9, method=zlib.DEFLATED, wbits=15, memLevel=9)
    idat = compressor.compress(bytes(raw)) + compressor.flush()
    return (
        b"\x89PNG\r\n\x1a\n"
        + png_chunk(b"IHDR", ihdr)
        + png_chunk(b"PLTE", plte)
        + png_chunk(b"tRNS", trns)
        + png_chunk(b"IDAT", idat)
        + png_chunk(b"IEND", b"")
    )


def render_pond_kotlin_lut(sha256_hex: str) -> str:
    """Emit pure Kotlin/JVM GoosePondAtlasLut.kt (zero Android imports, zero heap allocs)."""
    lines: List[str] = [
        "// AUTO-GENERATED BY tools/build_goose_pond_atlas.py — DO NOT EDIT MANUALLY",
        f"// Pond Atlas SHA-256: {sha256_hex}",
        "package com.noop.biohack.twin",
        "",
        "/** Pre-baked 192x120 stationary 4x4 Bayer cove backdrops in Band 0 (y = 0..119). */",
        "enum class PondBackdropTile(",
        "    val index: Int,",
        "    val atlasX: Int,",
        "    val atlasY: Int,",
        "    val isNight: Boolean,",
        ") {",
    ]
    for idx, bd in enumerate(POND_BACKDROP_SPECS):
        night_lit = "true" if bd.is_night else "false"
        lines.append(
            f"    {bd.enum_name}(index = {idx}, atlasX = {bd.x}, atlasY = {bd.y}, isNight = {night_lit}),"
        )
    lines.extend([
        "}",
        "",
        "/** 6 real-data habit landmarks in Band 1 (each with 3 visual progression tiers, 24x24 px). */",
        "enum class PondLandmarkTile(",
        "    val landmarkIndex: Int,",
        "    val signalRole: TwinSignalRole,",
        ") {",
    ])
    for lm in LANDMARK_TILE_SPECS:
        lines.append(
            f"    {lm.enum_name}(landmarkIndex = {lm.landmark_index}, signalRole = TwinSignalRole.{lm.signal_role}),"
        )
    lines.extend([
        "}",
        "",
        "/** Companion nocturnal cameos, tacking dinghy, shoreline flora, and water ripples in Bands 1 & 2. */",
        "enum class PondSpriteTile(",
        "    val atlasX: Int,",
        "    val atlasY: Int,",
        "    val sizePx: Int,",
        "    val frameCount: Int,",
        "    val signalRole: TwinSignalRole,",
        ") {",
    ])
    for sp in POND_SPRITE_SPECS:
        lines.append(
            f"    {sp.enum_name}("
            f"atlasX = {sp.x}, "
            f"atlasY = {sp.y}, "
            f"sizePx = {sp.size}, "
            f"frameCount = {sp.frames}, "
            f"signalRole = TwinSignalRole.{sp.signal_role}),"
        )
    lines.extend([
        "}",
        "",
        "/**",
        " * Deterministic zero-allocation UV lookup table for `res/drawable-nodpi/goose_pond_tiles.png`.",
        " * Pure Kotlin/JVM (`0` Android imports). Shares `GooseTwinAtlasLut.packUvRect` bitpacking.",
        " */",
        "object GoosePondAtlasLut {",
        f"    const val POND_ATLAS_WIDTH: Int = {POND_ATLAS_W}",
        f"    const val POND_ATLAS_HEIGHT: Int = {POND_ATLAS_H}",
        f"    const val POND_WORLD_WIDTH_PX: Int = {POND_WORLD_W}",
        f"    const val POND_WORLD_HEIGHT_PX: Int = {POND_WORLD_H}",
        f"    const val KEYHOLE_SRC_X: Int = {KEYHOLE_SRC_X}",
        f"    const val KEYHOLE_SRC_Y: Int = {KEYHOLE_SRC_Y}",
        f"    const val KEYHOLE_SIZE_PX: Int = {KEYHOLE_SIZE_PX}",
        f"    const val LANDMARK_CELL_PX: Int = {LANDMARK_CELL_PX}",
        f"    const val MICRO_CELL_PX: Int = {MICRO_CELL_PX}",
        f'    const val POND_ATLAS_SHA256: String = "{sha256_hex}"',
        "",
        "    fun backdropUvRect(backdrop: PondBackdropTile): Long =",
        "        GooseTwinAtlasLut.packUvRect(backdrop.atlasX, backdrop.atlasY, POND_WORLD_WIDTH_PX, POND_WORLD_HEIGHT_PX)",
        "",
        "    fun landmarkSrcX(tile: PondLandmarkTile, tier: Int): Int {",
        "        val clampedTier = tier.coerceIn(1, 3)",
        "        val cellIdx = tile.landmarkIndex * 3 + (clampedTier - 1)",
        "        return (cellIdx % 16) * LANDMARK_CELL_PX",
        "    }",
        "",
        "    fun landmarkSrcY(tile: PondLandmarkTile, tier: Int): Int {",
        "        val clampedTier = tier.coerceIn(1, 3)",
        "        val cellIdx = tile.landmarkIndex * 3 + (clampedTier - 1)",
        "        return 120 + (cellIdx / 16) * LANDMARK_CELL_PX",
        "    }",
        "",
        "    fun landmarkUvRect(tile: PondLandmarkTile, tier: Int): Long =",
        "        GooseTwinAtlasLut.packUvRect(landmarkSrcX(tile, tier), landmarkSrcY(tile, tier), LANDMARK_CELL_PX, LANDMARK_CELL_PX)",
        "",
        "    fun spriteSrcX(sprite: PondSpriteTile, frame: Int): Int =",
        "        sprite.atlasX + GooseTwinAtlasLut.normalizeFrame(frame, sprite.frameCount) * sprite.sizePx",
        "",
        "    fun spriteSrcY(sprite: PondSpriteTile): Int = sprite.atlasY",
        "",
        "    fun spriteUvRect(sprite: PondSpriteTile, frame: Int): Long =",
        "        GooseTwinAtlasLut.packUvRect(spriteSrcX(sprite, frame), sprite.atlasY, sprite.sizePx, sprite.sizePx)",
        "}",
        "",
    ])
    return "\n".join(lines)


def build_pond_atlas() -> PondAtlasBuildResult:
    """Run the full deterministic Pocket Pond tile compiler in memory."""
    atlas: List[List[int]] = [[0] * POND_ATLAS_W for _ in range(POND_ATLAS_H)]
    sky_metrics = compile_pond_backdrops(atlas)
    compile_landmarks_and_sprites(atlas)

    png_bytes = encode_pond_2bpp_png(atlas)
    if len(png_bytes) > MAX_POND_PNG_BYTES:
        raise SystemExit(
            f"[BYTE BUDGET FAILED] goose_pond_tiles.png is {len(png_bytes)} B > {MAX_POND_PNG_BYTES} B"
        )
    sha256_hex = hashlib.sha256(png_bytes).hexdigest()
    kotlin_source = render_pond_kotlin_lut(sha256_hex)
    return PondAtlasBuildResult(
        atlas=atlas,
        png_bytes=png_bytes,
        sha256=sha256_hex,
        kotlin_source=kotlin_source,
        sky_metrics=sky_metrics,
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Build deterministic 384x192 2bpp Goose Pocket Pond tile atlas & Kotlin LUT."
    )
    parser.add_argument(
        "--out-png",
        type=Path,
        default=DEFAULT_PNG_PATH,
        help="Destination path for goose_pond_tiles.png",
    )
    parser.add_argument(
        "--out-kt",
        type=Path,
        default=DEFAULT_KT_PATH,
        help="Destination path for GoosePondAtlasLut.kt",
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="Verify on-disk PNG and Kotlin LUT match freshly built outputs byte-for-byte.",
    )
    args = parser.parse_args(argv)

    result = build_pond_atlas()

    if args.check:
        if not args.out_png.is_file():
            print(f"[MISSING] {args.out_png}", file=sys.stderr)
            return 1
        if not args.out_kt.is_file():
            print(f"[MISSING] {args.out_kt}", file=sys.stderr)
            return 1
        disk_png = args.out_png.read_bytes()
        disk_kt = args.out_kt.read_text(encoding="utf-8")
        if disk_png != result.png_bytes:
            print(
                f"[MISMATCH] {args.out_png}: disk sha256={hashlib.sha256(disk_png).hexdigest()} "
                f"!= built sha256={result.sha256}",
                file=sys.stderr,
            )
            return 1
        if disk_kt != result.kotlin_source:
            print(f"[MISMATCH] {args.out_kt} differs from generated output", file=sys.stderr)
            return 1
        print(
            f"[OK] Verified {args.out_png.name} ({len(result.png_bytes)} B, sha256={result.sha256}) "
            f"and {args.out_kt.name}"
        )
        return 0

    args.out_png.parent.mkdir(parents=True, exist_ok=True)
    args.out_kt.parent.mkdir(parents=True, exist_ok=True)
    args.out_png.write_bytes(result.png_bytes)
    args.out_kt.write_text(result.kotlin_source, encoding="utf-8")

    print(
        f"Built {args.out_png} ({POND_ATLAS_W}x{POND_ATLAS_H} 2bpp PNG, {len(result.png_bytes)} bytes, "
        f"sha256={result.sha256})"
    )
    print(f"Emitted {args.out_kt} (6 landmarks x 3 tiers, {len(POND_SPRITE_SPECS)} companion sprites)")
    for m in result.sky_metrics:
        print(f"  {m.enum_name:12s}: upper_sky={m.sky_ratio:5.1%} (max {MAX_POND_SKY_STIPPLE:.0%})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
