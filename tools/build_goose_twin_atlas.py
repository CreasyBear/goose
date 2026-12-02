#!/usr/bin/env python3
"""Deterministic Offline 2bpp Bayer Sprite Atlas Compiler for Silly Goose Digital Twin (RC-H12).

Zero third-party dependencies (stdlib only: argparse, dataclasses, hashlib, math, pathlib,
struct, sys, zlib) and zero network calls.

Generates:
  1. noop-android/android/app/src/main/res/drawable-nodpi/goose_twin_atlas.png
     - 480x336 ISO 2bpp indexed PNG (bit_depth=2, color_type=3, 4-entry orthonormal PLTE + tRNS)
     - Metadata-free (no tIME/tEXt/iTXt/pHYs) for byte-identical SHA-256 across macOS & Linux
     - Stationary 4x4 Bayer ordered dithering + phase-locked Sub(1) row filtering (< 15 KB)
     - Automatic 1px 4-connected cardinal Obsidian contour pass + 1-Bit Leica Mono accent perf
     - Verified <= 22% upper-sky stipple & <= 8% CHARGE kicker safe-box density on all 5 backdrops
  2. noop-android/android/biohack-core/src/main/kotlin/com/noop/biohack/twin/GooseTwinAtlasLut.kt
     - Pure Kotlin/JVM (0 Android imports, preserving :biohack-core leaf boundary)
     - Typed enums (TwinBaseAnim, TwinBackdrop, TwinProp, TwinAmbientFx, TwinSocket, TwinSignalRole)
     - Packed 64-bit LongArray 6-socket anchor table (48 frames) + 0-alloc UV rect accessors
     - Embedded ATLAS_SHA256 golden digest lock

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
import zlib
from typing import Callable, Dict, List, Sequence, Tuple

ATLAS_W = 480
ATLAS_H = 336
BACKDROP_CELL_PX = 96
CHAR_CELL_PX = 40

MAX_PNG_BYTES = 15_360
MAX_UPPER_SKY_STIPPLE = 0.22
MAX_CHARGE_BOX_STIPPLE = 0.08

SOCKET_COORD_BIAS = 4
SOCKET_COORD_MIN = 4
SOCKET_COORD_MAX = 35

# Orthonormal RGB basis in PLTE so Compose ColorFilter.colorMatrix remaps all 4 registers
# directly from LocalGooseTokens in one GPU pass with zero raw hexes.
PLTE_RGB_BASIS: Tuple[Tuple[int, int, int], ...] = (
    (0, 0, 0),      # 0b00 -> Transparent (tRNS alpha=0); backdrops fill opaque surfaceInstrument
    (255, 0, 0),    # 0b01 -> R basis: Obsidian contour/shadow (sprites) or contentSecondary (backdrops)
    (0, 255, 0),    # 0b10 -> G basis: Bone50 contentPrimary (plumage, moon, stars, clouds)
    (0, 0, 255),    # 0b11 -> B basis: Copper500 signalWarning or dynamic ActiveSignal accent
)

BAYER_4X4: Tuple[Tuple[int, int, int, int], ...] = (
    (0, 8, 2, 10),
    (12, 4, 14, 6),
    (3, 11, 1, 9),
    (15, 7, 13, 5),
)

SOCKET_NAMES: Tuple[str, ...] = ("HEAD", "BEAK", "BACK", "FEET", "MOUNT", "AURA")

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_PNG_PATH = (
    REPO_ROOT
    / "noop-android"
    / "android"
    / "app"
    / "src"
    / "main"
    / "res"
    / "drawable-nodpi"
    / "goose_twin_atlas.png"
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
    / "GooseTwinAtlasLut.kt"
)


@dataclass(frozen=True)
class BackdropSpec:
    enum_name: str
    code: str
    display_name: str
    x: int
    y: int


@dataclass(frozen=True)
class AnimLoopSpec:
    enum_name: str
    code: str
    loop_index: int
    frame_count: int
    default_fps: float
    latch_idle: bool
    goose_present: bool


@dataclass(frozen=True)
class PropSpec:
    enum_name: str
    item_key: str
    x: int
    y: int
    size: int
    frames: int
    socket_slot: int
    offset_x: int
    offset_y: int
    signal_role: str
    uses_signal_accent: bool


@dataclass(frozen=True)
class AmbientFxSpec:
    enum_name: str
    fx_key: str
    x: int
    y: int
    size: int
    frames: int
    signal_role: str


@dataclass(frozen=True)
class SkyMetrics:
    enum_name: str
    code: str
    upper_sky_lit: int
    upper_sky_total: int
    charge_box_lit: int
    charge_box_total: int

    @property
    def upper_sky_ratio(self) -> float:
        return self.upper_sky_lit / max(1, self.upper_sky_total)

    @property
    def charge_box_ratio(self) -> float:
        return self.charge_box_lit / max(1, self.charge_box_total)


@dataclass(frozen=True)
class AtlasBuildResult:
    atlas: List[List[int]]
    png_bytes: bytes
    sha256: str
    kotlin_source: str
    socket_words: Tuple[int, ...]
    sky_metrics: Tuple[SkyMetrics, ...]


# Band 0: 5 x 96x96 Pre-Baked Diorama Backdrops (y = 0..95)
BACKDROP_SPECS: Tuple[BackdropSpec, ...] = (
    BackdropSpec("DAWN_COVE", "B0", "Dawn Cove", 0, 0),
    BackdropSpec("DAY_COVE", "B1", "Day Cove", 96, 0),
    BackdropSpec("DUSK_COVE", "B2", "Dusk Cove", 192, 0),
    BackdropSpec("NIGHT_CAMPFIRE", "B3", "Night Campfire Cove", 288, 0),
    BackdropSpec("SAILING_REGATTA", "B4", "Open-Water Regatta", 384, 0),
)

# Band 1: 12 x 4f = 48 x 40x40 Character Loops (y = 96..255)
# Loops 0..8 are the 9 Wave-1 Starter Goose loops; 9..11 are the Wave-1 modality/mount loops.
ANIM_LOOP_SPECS: Tuple[AnimLoopSpec, ...] = (
    AnimLoopSpec("IDLE_PERCH", "C0", 0, 4, 4.0, True, True),
    AnimLoopSpec("WADDLE", "C1", 1, 4, 5.0, False, True),
    AnimLoopSpec("Z4_Z5_SPRINT", "C2", 2, 4, 8.0, False, True),
    AnimLoopSpec("POST_MEAL_PECK_GULP", "C3", 3, 4, 5.0, False, True),
    AnimLoopSpec("SLEEP_LOAF", "C4", 4, 4, 2.5, False, True),
    AnimLoopSpec("BATEMAN_WIRED_EYE", "C5", 5, 4, 5.0, False, True),
    AnimLoopSpec("BREATHWORK_FLOAT", "C6", 6, 4, 4.0, False, True),
    AnimLoopSpec("HONK_JUMP", "C7", 7, 4, 6.0, False, True),
    AnimLoopSpec("OFF_WRIST_SIGNPOST", "C8", 8, 4, 0.0, True, False),
    AnimLoopSpec("DRAFTING_TUCK", "C9", 9, 4, 6.0, False, True),
    AnimLoopSpec("CHALK_CLAP", "C10", 10, 4, 6.0, False, True),
    AnimLoopSpec("SKIPPER_CAMP_PERCH", "C11", 11, 4, 4.0, False, True),
)

# Bands 2 & 3: All 27 Activity-Unlocked Gear, Mounts, Auras & Micro-Props
PROP_SPECS: Tuple[PropSpec, ...] = (
    # Sailing
    PropSpec("CAPTAINS_HAT", "captainHat", 0, 304, 16, 2, 0, 0, -3, "COPPER_WARNING", False),
    PropSpec("TACKING_DINGHY", "dinghy", 0, 256, 24, 2, 4, 0, -2, "COPPER_WARNING", False),
    PropSpec("SEA_SPRAY_AURA", "seaSpray", 144, 256, 24, 2, 5, 6, 8, "STRAIN", True),
    PropSpec("ADMIRAL_BICORNE", "bicorne", 192, 304, 16, 2, 0, 0, -4, "COPPER_WARNING", False),
    # Running
    PropSpec("CARBON_PLATE_SHOES", "carbonShoes", 48, 320, 12, 4, 3, 0, -1, "RECOVERY_LOW", True),
    PropSpec("SWEATBAND", "sweatband", 24, 320, 12, 2, 0, 1, 1, "RECOVERY_LOW", True),
    PropSpec("SPEED_LINES_AURA", "speedLines", 192, 256, 24, 2, 5, -3, 6, "RECOVERY_LOW", True),
    # Cycling / Tri
    PropSpec("PIXEL_ROAD_BICYCLE", "roadBike", 48, 256, 24, 2, 4, 1, -1, "STRAIN", True),
    PropSpec("TRI_AERO_HELMET", "aeroHelmet", 32, 304, 16, 2, 0, -1, -2, "STRAIN", True),
    # Strength / Hevy
    PropSpec("TINY_KETTLEBELL", "kettlebell", 384, 256, 24, 2, 2, 3, 1, "COPPER_WARNING", False),
    PropSpec("MICRO_BARBELL", "barbell", 432, 256, 24, 2, 2, 1, -2, "STRAIN", True),
    PropSpec("CHALK_CLAP_AURA", "chalkCloud", 240, 256, 24, 2, 5, 4, 4, "RECOVERY_HIGH", True),
    # Sleep / Rest
    PropSpec("KNITTED_BLANKET", "blanket", 0, 280, 24, 2, 2, -1, 1, "SLEEP", True),
    PropSpec("CAMPFIRE_CHAIR", "campChair", 96, 256, 24, 2, 4, -2, -2, "COPPER_WARNING", False),
    PropSpec("SLEEP_CAP", "sleepCap", 96, 304, 16, 2, 0, -2, -3, "SLEEP", True),
    PropSpec("SLEEP_ZZZ_AURA", "sleepZzz", 336, 256, 24, 2, 5, 2, -2, "SLEEP", True),
    # N-of-1 / PK / Coach / Nutrition
    PropSpec("LAB_GOGGLES", "labGoggles", 0, 320, 12, 2, 0, 1, 2, "LAB_ACTIVE", True),
    PropSpec("MOKA_ESPRESSO_POT", "mokaPot", 128, 304, 16, 2, 2, 4, 0, "COPPER_WARNING", False),
    PropSpec("MINING_HEADLAMP_0142", "headlamp0142", 48, 280, 24, 2, 0, 4, -1, "RECOVERY_MID", True),
    PropSpec("TINFOIL_CROWN", "tinFoil", 64, 304, 16, 2, 0, 0, -4, "LAB_ACTIVE", True),
    PropSpec("COACH_PEEK_BUBBLE", "coachBubble", 96, 280, 24, 4, 5, -1, 0, "COPPER_WARNING", False),
    PropSpec("SOURDOUGH_LOAF", "sourdough", 160, 304, 16, 2, 1, 2, 1, "COPPER_WARNING", False),
    PropSpec("BREAD_BOLUS", "breadBolus", 96, 320, 12, 2, 1, 0, 0, "COPPER_WARNING", False),
    PropSpec("WIRED_EYE_SPARK", "wiredSpark", 120, 320, 12, 2, 0, 1, 2, "RECOVERY_MID", True),
    PropSpec("BREATH_HALO_AURA", "breathHalo", 288, 256, 24, 2, 5, 0, 0, "LAB_ACTIVE", True),
    PropSpec("POPPER_MOLT_AURA", "popperMolt", 336, 280, 24, 2, 5, 0, 0, "COPPER_WARNING", False),
    PropSpec("POLARIZED_SHADES", "sunglasses", 224, 304, 16, 2, 0, 1, 2, "RECOVERY_HIGH", True),
)

# Band 2 Row 1 ambient 2f diorama micro-tiles (y = 280)
AMBIENT_FX_SPECS: Tuple[AmbientFxSpec, ...] = (
    AmbientFxSpec("CAMPFIRE_FLAME", "campfireFlame", 192, 280, 24, 2, "COPPER_WARNING"),
    AmbientFxSpec("REGATTA_WHITECAP", "regattaWhitecap", 240, 280, 24, 2, "STRAIN"),
    AmbientFxSpec("COVE_RIPPLE", "coveRipple", 288, 280, 24, 2, "RECOVERY_MID"),
)


def bayer_threshold(x: int, y: int) -> float:
    """Normalized stationary 4x4 Bayer threshold in (0, 1)."""
    return (BAYER_4X4[y & 3][x & 3] + 0.5) / 16.0


def round_half_away(val: float) -> int:
    """Deterministic integer rounding matching JS Math.round for non-negative sprite coords."""
    return int(math.floor(val + 0.5))


class PixelGrid:
    """Small mutable 2bpp pixel buffer for procedural cell rasterization."""

    __slots__ = ("w", "h", "rows")

    def __init__(self, w: int, h: int) -> None:
        self.w = w
        self.h = h
        self.rows: List[List[int]] = [[0] * w for _ in range(h)]

    def px(self, x: float, y: float, code: int) -> None:
        ix = round_half_away(x)
        iy = round_half_away(y)
        if 0 <= ix < self.w and 0 <= iy < self.h:
            self.rows[iy][ix] = code & 3

    def disk(
        self,
        cx: float,
        cy: float,
        rx: float,
        ry: float,
        fn: Callable[[float, float, int, int], int],
    ) -> None:
        y0 = math.floor(cy - ry - 1.0)
        y1 = math.ceil(cy + ry + 1.0)
        x0 = math.floor(cx - rx - 1.0)
        x1 = math.ceil(cx + rx + 1.0)
        for y in range(y0, y1 + 1):
            for x in range(x0, x1 + 1):
                nx = (x - cx) / rx
                ny = (y - cy) / ry
                if nx * nx + ny * ny <= 1.0:
                    self.px(x, y, fn(nx, ny, x, y))

    def seg(self, x0: float, y0: float, x1: float, y1: float, radius: float, code: int) -> None:
        steps = max(int(math.ceil(abs(x1 - x0))), int(math.ceil(abs(y1 - y0))), 1) * 2
        r_lim = int(math.ceil(radius))
        r_sq = radius * radius + 0.15
        for i in range(steps + 1):
            t = i / steps
            cx = x0 + (x1 - x0) * t
            cy = y0 + (y1 - y0) * t
            for dy in range(-r_lim, r_lim + 1):
                for dx in range(-r_lim, r_lim + 1):
                    if dx * dx + dy * dy <= r_sq:
                        self.px(cx + dx, cy + dy, code)

    def apply_contour_and_mono_perf(self) -> "PixelGrid":
        """Apply 1-Bit Leica Mono accent perforation + automatic 1px cardinal Obsidian contour."""
        # 1. 1-Bit Leica Mono readability pass: perforate large solid accent fills (>=6 px)
        c3 = sum(1 for row in self.rows for v in row if v == 3)
        if c3 >= 6:
            snap3 = [row[:] for row in self.rows]
            for y in range(1, self.h - 1):
                b_row = BAYER_4X4[y & 3]
                for x in range(1, self.w - 1):
                    if snap3[y][x] == 3 and b_row[x & 3] in (0, 10):
                        if snap3[y - 1][x] == 3 or snap3[y + 1][x] == 3:
                            self.rows[y][x] = 1

        # 2. Automatic 1px 4-connected cardinal Obsidian (code 1) silhouette contour pass
        src = [row[:] for row in self.rows]
        for y in range(self.h):
            for x in range(self.w):
                if src[y][x] != 0:
                    continue
                for dx, dy in ((-1, 0), (1, 0), (0, -1), (0, 1)):
                    nx, ny = x + dx, y + dy
                    if 0 <= nx < self.w and 0 <= ny < self.h and src[ny][nx] in (2, 3):
                        self.rows[y][x] = 1
                        break
        return self


def blit_to_atlas(atlas: List[List[int]], grid: PixelGrid, ox: int, oy: int) -> None:
    if ox < 0 or oy < 0 or ox + grid.w > ATLAS_W or oy + grid.h > ATLAS_H:
        raise ValueError(
            f"Blit rect ({ox}, {oy}, {grid.w}, {grid.h}) exceeds {ATLAS_W}x{ATLAS_H}"
        )
    for y in range(grid.h):
        dst_row = atlas[oy + y]
        src_row = grid.rows[y]
        dst_row[ox : ox + grid.w] = src_row


def clamp_socket(val: float) -> int:
    return max(SOCKET_COORD_MIN, min(SOCKET_COORD_MAX, round_half_away(val)))


def pack_socket_word(
    sockets: Dict[str, Tuple[int, int]],
    head_pitch: int,
    foot_phase: int,
) -> int:
    """Pack 6 (x,y) socket coords in [4..35] + 2b headPitch + 2b footPhase into unsigned 64-bit int."""
    if not (0 <= head_pitch <= 3 and 0 <= foot_phase <= 3):
        raise ValueError(f"Invalid pitch/foot phase: {head_pitch}, {foot_phase}")
    word = ((foot_phase & 0x3) << 62) | ((head_pitch & 0x3) << 60)
    for slot_idx, name in enumerate(SOCKET_NAMES):
        sx, sy = sockets[name]
        if not (SOCKET_COORD_MIN <= sx <= SOCKET_COORD_MAX and SOCKET_COORD_MIN <= sy <= SOCKET_COORD_MAX):
            raise ValueError(
                f"Socket {name}=({sx},{sy}) outside safe box [{SOCKET_COORD_MIN}..{SOCKET_COORD_MAX}]"
            )
        packed_10b = (((sx - SOCKET_COORD_BIAS) & 0x1F) << 5) | ((sy - SOCKET_COORD_BIAS) & 0x1F)
        word |= packed_10b << (slot_idx * 10)
    return word


def pack_prop_descriptor(prop: PropSpec) -> int:
    """Pack 32-bit unsigned prop descriptor matching GooseTwinAtlasLut.packProp."""
    if not (0 <= prop.x <= 1023 and 0 <= prop.y <= 1023):
        raise ValueError(f"Prop {prop.enum_name} coords out of 10-bit range")
    if not (1 <= prop.frames <= 4):
        raise ValueError(f"Prop {prop.enum_name} frame count must be 1..4")
    if not (0 <= prop.size <= 63):
        raise ValueError(f"Prop {prop.enum_name} size out of 6-bit range")
    if not (0 <= prop.socket_slot <= 5):
        raise ValueError(f"Prop {prop.enum_name} socket slot out of range")
    return (
        ((1 << 31) if prop.uses_signal_accent else 0)
        | ((prop.socket_slot & 0x7) << 28)
        | ((prop.size & 0x3F) << 22)
        | (((prop.frames - 1) & 0x3) << 20)
        | ((prop.y & 0x3FF) << 10)
        | (prop.x & 0x3FF)
    )


def format_kotlin_signed_long(u64: int) -> str:
    """Emit a pure Kotlin signed Long literal (handling Long.MIN_VALUE safely)."""
    u64 &= 0xFFFFFFFFFFFFFFFF
    if u64 == (1 << 63):
        return "Long.MIN_VALUE"
    if u64 > (1 << 63):
        signed = u64 - (1 << 64)
        return f"-0x{(-signed):016X}L"
    return f"0x{u64:016X}L"


def format_kotlin_signed_int(u32: int) -> str:
    """Emit a pure Kotlin signed Int literal (handling Int.MIN_VALUE safely)."""
    u32 &= 0xFFFFFFFF
    if u32 == (1 << 31):
        return "Int.MIN_VALUE"
    if u32 > (1 << 31):
        signed = u32 - (1 << 32)
        return f"-0x{(-signed):08X}"
    return f"0x{u32:08X}"


def measure_backdrop_sky(atlas: List[List[int]], spec: BackdropSpec) -> SkyMetrics:
    ox = spec.x
    sky_lit = sky_tot = box_lit = box_tot = 0
    for y in range(52):
        dy = y - 47.5
        dy2 = dy * dy
        row = atlas[spec.y + y]
        for x in range(BACKDROP_CELL_PX):
            dx = x - 47.5
            if dx * dx + dy2 > 47.5 * 47.5:
                continue
            sky_tot += 1
            lit = row[ox + x] != 0
            if lit:
                sky_lit += 1
            if 24 <= x <= 71 and 6 <= y <= 20:
                box_tot += 1
                if lit:
                    box_lit += 1
    return SkyMetrics(
        enum_name=spec.enum_name,
        code=spec.code,
        upper_sky_lit=sky_lit,
        upper_sky_total=sky_tot,
        charge_box_lit=box_lit,
        charge_box_total=box_tot,
    )


def compile_backdrops(atlas: List[List[int]]) -> Tuple[SkyMetrics, ...]:
    """Compile Band 0: 5 x 96x96 circular porthole backdrops with strict sky stipple gates."""
    metrics: List[SkyMetrics] = []
    for b_idx, spec in enumerate(BACKDROP_SPECS):
        ox = spec.x
        water_y = 52 if b_idx == 4 else 54

        for y in range(BACKDROP_CELL_PX):
            dy = y - 47.5
            dy2 = dy * dy
            for x in range(BACKDROP_CELL_PX):
                dx = x - 47.5
                if dx * dx + dy2 > 47.5 * 47.5:
                    continue
                by = bayer_threshold(x, y)
                in_charge_box = 24 <= x <= 71 and 6 <= y <= 20
                code = 0

                if y < water_y:
                    if not in_charge_box:
                        if b_idx == 0:  # Dawn Cove
                            if y >= 34:
                                band = (y - 34) / (water_y - 34)
                                if band * 0.52 > by:
                                    code = 3 if band > 0.62 else 1
                            d_sun = math.hypot(x - 68, y - 48)
                            if d_sun <= 5.2:
                                code = 3
                            elif d_sun <= 9.5 and ((9.5 - d_sun) / 4.5) * 0.45 > by:
                                code = 2
                        elif b_idx in (1, 4):  # Day Cove / Regatta
                            if y >= 30:
                                dens = min(0.24, ((y - 30) / (water_y - 30)) * 0.32)
                                if dens > by:
                                    code = 1
                            if b_idx == 1 and math.hypot(x - 72, y - 24) <= 4.0:
                                code = 2
                        elif b_idx == 2:  # Dusk Cove
                            if y >= 28:
                                band = (y - 28) / (water_y - 28)
                                if band * 0.56 > by:
                                    code = 3 if band > 0.45 else 1
                            if x == 20 and y == 24:
                                code = 2
                        elif b_idx == 3:  # Night Campfire Cove
                            mx = x - 22.0
                            my = y - 25.0
                            if mx * mx + my * my <= 22.0 and (mx - 3.0) ** 2 + (my - 1.5) ** 2 > 15.0:
                                code = 2
                else:
                    wy = (y - water_y) / (BACKDROP_CELL_PX - water_y)
                    if b_idx < 4:
                        left_b = 22.0 - math.sin(wy * math.pi) * 9.0 + (
                            (wy - 0.66) * 65.0 if wy > 0.66 else 0.0
                        )
                        right_b = 74.0 + math.sin(wy * math.pi) * 9.0 - (
                            (wy - 0.66) * 65.0 if wy > 0.66 else 0.0
                        )
                        if x < left_b or x > right_b or y >= 84:
                            if abs(x - left_b) < 1.2 or abs(x - right_b) < 1.2 or y == 84:
                                code = 1
                            elif b_idx == 3:
                                df = math.hypot(x - 74, y - 78)
                                if df < 16.0 and ((16.0 - df) / 16.0) * 0.62 > by:
                                    code = 3
                                else:
                                    code = 1 if 0.18 > by else 0
                            else:
                                bank_dens = 0.28 if b_idx == 2 else 0.42
                                code = 1 if bank_dens > by else 0
                        else:
                            df_water = math.hypot(x - 74, y - 78)
                            if b_idx == 3 and df_water < 12.0 and ((12.0 - df_water) / 12.0) * 0.38 > by:
                                code = 3
                            else:
                                sun_x = 68 if b_idx == 0 else (22 if b_idx == 3 else 72)
                                if abs(x - sun_x) < 3.0 + wy * 6.0 and (y & 1) == 0:
                                    code = 3 if b_idx in (0, 2) else 1
                                elif 0.18 > by:
                                    code = 1
                    else:
                        # B4 Open-Water Regatta Swells
                        crest = ((x + y * 5) % 15 < 3) and (y % 4 == 0)
                        code = 2 if crest else (1 if 0.24 > by else 0)

                atlas[y][ox + x] = code

        # Deterministic landmarks (stars, campfire, clouds, reeds, lighthouse)
        if b_idx == 3:
            stars = (
                (12, 18), (16, 35), (34, 31), (54, 27), (74, 18),
                (82, 30), (65, 39), (20, 44), (84, 21), (44, 26), (60, 23),
            )
            for sx, sy in stars:
                atlas[sy][ox + sx] = 2
            for lx in range(70, 79):
                atlas[79][ox + lx] = 1
            atlas[77][ox + 73] = 3
            atlas[76][ox + 74] = 2
            atlas[77][ox + 74] = 3
            atlas[77][ox + 75] = 3
            atlas[78][ox + 73] = 3
            atlas[78][ox + 74] = 3
            atlas[78][ox + 75] = 3

        if b_idx in (1, 4):
            for cx, cy in ((18, 31), (54, 36)):
                for d in range(-5, 6):
                    atlas[cy + 1][ox + cx + d] = 1
                    if abs(d) <= 3:
                        atlas[cy][ox + cx + d] = 2

        if b_idx < 4:
            # Cattail reeds on left bank
            for rx in (14, 17, 20):
                for ry in range(46, 62):
                    atlas[ry][ox + rx] = 1
                atlas[44][ox + rx] = 3
                atlas[45][ox + rx] = 3
            if b_idx in (0, 1):
                for lx in range(61, 68):
                    atlas[73][ox + lx] = 1
        else:
            # South Mole / Rottnest 1-bit pixel lighthouse on B4
            for hx in range(70, 85):
                atlas[water_y - 1][ox + hx] = 1
            for hy in range(water_y - 12, water_y - 1):
                atlas[hy][ox + 76] = 1
                atlas[hy][ox + 77] = 2
            atlas[water_y - 13][ox + 76] = 3
            atlas[water_y - 13][ox + 77] = 3

        m = measure_backdrop_sky(atlas, spec)
        if m.upper_sky_ratio > MAX_UPPER_SKY_STIPPLE or m.charge_box_ratio > MAX_CHARGE_BOX_STIPPLE:
            raise SystemExit(
                f"[SKY STIPPLE GATE FAILED] {spec.code} {spec.enum_name}: "
                f"upper_sky={m.upper_sky_ratio:.1%} (max {MAX_UPPER_SKY_STIPPLE:.0%}), "
                f"charge_box={m.charge_box_ratio:.1%} (max {MAX_CHARGE_BOX_STIPPLE:.0%})"
            )
        metrics.append(m)
    return tuple(metrics)


def compile_goose_frame(anim: int, frame: int) -> Tuple[PixelGrid, Dict[str, Tuple[int, int]], int, int]:
    """Compile one 40x40 Starter Goose frame + its 6 Chroma-Sockets, headPitch, and footPhase."""
    g = PixelGrid(CHAR_CELL_PX, CHAR_CELL_PX)

    if anim == 8:
        # C8: OFF_WRIST_SIGNPOST (Epistemic refusal: goose absent, footprints + wooden signpost)
        for fx, fy in ((18, 35), (24, 34), (30, 35), (35, 34)):
            g.px(fx, fy, 3)
            g.px(fx + 1, fy, 3)
            g.px(fx + 1, fy - 1, 3)
        g.seg(13, 21, 13, 35, 0.8, 3)
        for sy in range(15, 24):
            for sx in range(6, 21):
                border = sx in (6, 20) or sy in (15, 23)
                g.px(sx, sy, 3 if border else 2)
        for sx in range(8, 19, 2):
            g.px(sx, 18, 1)
            g.px(sx, 20, 1)
        # Subtle reed blade beside signpost post (slight sway on f1..f3, static latch on f0)
        sway = (0, 1, 0, -1)[frame]
        g.px(9, 35, 1)
        g.px(9, 34, 1)
        g.px(9 + sway, 33, 2)
        g.apply_contour_and_mono_perf()
        sock = {
            "HEAD": (20, 14),
            "BEAK": (24, 18),
            "BACK": (16, 24),
            "FEET": (19, 35),
            "MOUNT": (19, 31),
            "AURA": (12, 10),
        }
        return g, sock, 0, 3

    def shade_plumage(nx: float, ny: float, x: int, y: int) -> int:
        return 1 if (ny * 0.7 - nx * 0.2 > 0.36 and bayer_threshold(x, y) > 0.5) else 2

    head_x = 22.0
    head_y = 10.0
    body_x = 16.5
    body_y = 25.0
    head_pitch = 0
    foot_phase = 0
    aura_x = 11.0
    aura_y = 8.0

    bob = frame & 1
    is_loaf = anim in (4, 5)
    is_float = anim == 6
    is_sprint = anim == 2
    is_tuck = anim == 9
    is_honk = anim == 7
    is_peck = anim == 3
    is_chalk = anim == 10
    is_mounted = anim == 11

    if anim == 0:
        if frame == 1:
            body_y -= 0.5  # Subtle +1px chest inhale
        elif frame == 3:
            head_y -= 4.0  # +4px giraffe neck-peek!
    elif anim == 1:
        head_y -= bob
        body_y -= bob
        head_x += 1.0 if frame == 1 else (-1.0 if frame == 3 else 0.0)
        foot_phase = 1 if bob else 2
    elif is_sprint:
        head_x = 29.0
        head_y = 15.0 + bob
        body_y = 23.0 + bob
        head_pitch = 1
        foot_phase = 1 if bob else 2
    elif is_tuck:
        head_x = 27.0
        head_y = 14.0 + bob
        body_y = 22.0
        head_pitch = 1
        foot_phase = 1 if bob else 2
    elif is_peck:
        if frame == 0:
            head_x = 25.0
            head_y = 19.0
        elif frame == 1:
            head_x = 26.0
            head_y = 21.0
        else:
            head_x = 22.0
            head_y = 10.0
    elif is_loaf:
        head_x = 23.0
        head_y = 17.0 + (1.0 if frame >= 2 else 0.0)
        body_x = 18.0
        body_y = 27.0
        head_pitch = 2
        foot_phase = 3
    elif is_float:
        fy = (0, -2, -3, -1)[frame]
        head_x = 23.0
        head_y = 10.0 + fy
        body_y = 24.0 + fy
        foot_phase = 3
        aura_x = 18.0
        aura_y = 16.0 + fy
        for sx in range(13 - fy, 23 + fy):
            if (sx + frame) & 1:
                g.px(sx, 35, 1)
    elif is_honk:
        head_x = 23.0
        head_y = 6.0 + bob
        body_y = 23.0
        head_pitch = 3
        foot_phase = 1
    elif is_mounted:
        head_y = 11.0 + (2.0 if frame >= 2 else 0.0)
        body_y = 25.0 + (1.0 if frame >= 2 else 0.0)
        foot_phase = 3

    # 1. Feet / Legs (unless tucked)
    if foot_phase != 3:
        if foot_phase == 0:
            g.seg(body_x - 2, body_y + 4, body_x - 2, 35, 0.7, 3)
            g.px(body_x - 1, 35, 3)
            g.px(body_x, 35, 3)
            g.seg(body_x + 2, body_y + 4, body_x + 2, 35, 0.7, 3)
            g.px(body_x + 3, 35, 3)
            g.px(body_x + 4, 35, 3)
        else:
            la = (body_x + 5, 35) if foot_phase == 1 else (body_x - 5, 33)
            lb = (body_x - 5, 33) if foot_phase == 1 else (body_x + 5, 35)
            g.seg(body_x - 1, body_y + 3, la[0], la[1], 0.7, 3)
            g.px(la[0] + 1, la[1], 3)
            g.seg(body_x + 2, body_y + 3, lb[0], lb[1], 0.7, 3)
            g.px(lb[0] + 1, lb[1], 3)

    # 2. Torso & Tail
    torso_rx = 9.0 if is_loaf else 7.5
    torso_ry = 4.8 if not (anim == 0 and frame == 1) else 5.2
    g.disk(body_x, body_y, torso_rx, torso_ry, shade_plumage)
    g.px(body_x - 8, body_y - 2, 2)
    g.px(body_x - 7, body_y - 2, 2)

    # 3. Neck & Head
    g.seg(body_x + 4, body_y - 2, head_x, head_y + 2, 1.8, 2)
    g.disk(head_x + 0.5, head_y + 0.8, 3.1, 2.6, lambda _nx, _ny, _x, _y: 2)

    # 4. Waterfowl Bill (or 45-degree scissor V-beak + ))) acoustic chevrons on HONK!)
    if is_honk:
        g.seg(head_x + 3, head_y, head_x + 7, head_y - 2, 0.7, 3)
        g.seg(head_x + 3, head_y + 1, head_x + 7, head_y + 3, 0.7, 3)
        g.px(head_x + 9 + bob, head_y - 2, 2)
        g.px(head_x + 10 + bob, head_y, 2)
        g.px(head_x + 9 + bob, head_y + 2, 2)
    else:
        for bx in range(int(head_x) + 3, int(head_x) + 7):
            g.px(bx, head_y + 1, 3)
            if bx <= int(head_x) + 5:
                g.px(bx, head_y + 2, 3)
    beak_x = head_x + 6.0
    beak_y = head_y + 1.0

    # 5. +2px Esophageal Bread Bolus travel on C3 (POST_MEAL_PECK_GULP) frames 2 & 3
    if is_peck and frame in (2, 3):
        lump_y = head_y + (5.0 if frame == 2 else 9.0)
        lump_x = head_x - (1.0 if frame == 2 else 3.0)
        g.disk(lump_x, lump_y, 2.4, 2.0, lambda _nx, _ny, _x, _y: 2)
        g.px(lump_x + 1, lump_y, 3)

    # 6. Wings & Chalk-Clap
    wing_x = round_half_away(body_x + 0.5)
    wing_y = round_half_away(body_y - 1.0)
    if is_honk or (is_sprint and bob == 0):
        g.seg(body_x, body_y - 2, body_x - 5, body_y - 9, 1.6, 1)
        wing_x = round_half_away(body_x - 2.0)
        wing_y = round_half_away(body_y - 5.0)
    elif is_chalk:
        if frame == 0:
            g.seg(body_x, body_y - 2, body_x - 6, body_y - 7, 1.6, 2)
        else:
            g.seg(body_x + 1, body_y - 2, body_x + 6, body_y - 4, 1.6, 2)
            if frame >= 2:
                for cx, cy in ((25, 18), (27, 16), (28, 20), (26, 22), (30, 18)):
                    g.px(cx, cy, 2)
        wing_x = round_half_away(body_x + 3.0)
        wing_y = round_half_away(body_y - 3.0)
    else:
        g.disk(
            body_x,
            body_y - 0.5,
            4.4,
            2.3,
            lambda _nx, _ny, x, y: 1 if bayer_threshold(x, y) > 0.45 else 2,
        )

    # 7. Eyes (Blink on C0.f2, Closed on C4/C6, Bateman Wired-Eye ◉ ⚡ on C5)
    if anim == 5:
        g.disk(head_x + 1.5, head_y + 0.5, 2.1, 2.1, lambda _nx, _ny, _x, _y: 2)
        g.px(head_x + 2, head_y + 1, 1)
        if bob:
            g.px(head_x + 4, head_y - 2, 3)
            g.px(head_x + 3, head_y - 1, 3)
            g.px(head_x + 5, head_y - 3, 3)
    elif anim in (4, 6) or (anim == 0 and frame == 2):
        g.px(head_x + 1, head_y + 1, 1)
        g.px(head_x + 2, head_y + 1, 1)
    else:
        g.px(head_x + 1, head_y, 1)

    g.apply_contour_and_mono_perf()

    sock = {
        "HEAD": (clamp_socket(head_x + 0.5), clamp_socket(head_y - 2.0)),
        "BEAK": (clamp_socket(beak_x), clamp_socket(beak_y)),
        "BACK": (clamp_socket(wing_x), clamp_socket(wing_y)),
        "FEET": (clamp_socket(body_x + 1.0), 35),
        "MOUNT": (clamp_socket(body_x + 1.5), 31),
        "AURA": (clamp_socket(aura_x), clamp_socket(aura_y)),
    }
    return g, sock, head_pitch, foot_phase


def compile_character_loops(atlas: List[List[int]]) -> Tuple[int, ...]:
    """Compile Band 1: 12 x 4f = 48 x 40x40 Starter Goose frames + packed 64-bit socket words."""
    words: List[int] = []
    for spec in ANIM_LOOP_SPECS:
        for f in range(spec.frame_count):
            idx = spec.loop_index * 4 + f
            grid, sock, head_pitch, foot_phase = compile_goose_frame(spec.loop_index, f)
            ax = (idx % 12) * CHAR_CELL_PX
            ay = BACKDROP_CELL_PX + (idx // 12) * CHAR_CELL_PX
            blit_to_atlas(atlas, grid, ax, ay)
            words.append(pack_socket_word(sock, head_pitch, foot_phase))
    return tuple(words)


def compile_prop_frame(prop: PropSpec, f: int) -> PixelGrid:
    """Rasterize one frame of a gear, mount, aura, or micro-prop cell."""
    g = PixelGrid(prop.size, prop.size)
    key = prop.item_key

    if key == "captainHat":
        for x in range(3, 13):
            g.px(x, 6, 2)
            g.px(x, 7, 2)
            g.px(x, 8, 2)
        for x in range(4, 15):
            g.px(x, 9, 1)
        g.px(8, 6, 3)
        g.px(8, 7, 3)
        if f == 1:
            g.px(11, 6, 3)
    elif key == "bicorne":
        g.seg(3, 9, 8, 5, 1.2, 2)
        g.seg(8, 5, 13, 9, 1.2, 2)
        for x in range(3, 14):
            g.px(x, 9, 3)
        g.px(7, 3 + f, 3)
        g.px(8, 2 + f, 3)
    elif key == "dinghy":
        for y in range(13, 20):
            x_start = 3 + (y - 13)
            x_end = int(21 - (y - 13) * 0.6)
            for x in range(x_start, x_end + 1):
                g.px(x, y, 3 if y == 13 else 2)
        g.seg(15, 3, 15, 13, 0.6, 3)
        for y in range(4, 12):
            for x in range(16, int(16 + (y - 4) * 0.7) + 1):
                g.px(x, y, 2)
        for x in range(2, 23, 3):
            g.px(x + f, 20, 2)
    elif key == "seaSpray":
        for px0, py0 in ((4, 16), (7, 13), (11, 17), (16, 14), (19, 17)):
            g.px(px0 + f, py0 - f, 3)
            g.px(px0 + 1, py0, 2)
    elif key == "carbonShoes":
        # 4 distinct non-empty stride phases (planted, stride A, mid-lift, stride B)
        if f == 0:
            shoes = ((2, 7), (6, 7))
        elif f == 1:
            shoes = ((1, 6), (7, 8))
        elif f == 2:
            shoes = ((3, 6), (6, 7))
        else:
            shoes = ((7, 6), (1, 8))
        for ox, oy in shoes:
            for dx in range(3):
                g.px(ox + dx, oy, 2)
                g.px(ox + dx, oy + 1, 3)
    elif key == "sweatband":
        for x in range(2, 10):
            g.px(x, 5, 3)
            g.px(x, 6, 2)
        if f == 1:
            g.px(1, 4, 3)
            g.px(10, 3, 2)
    elif key == "speedLines":
        for y in range(5, 20, 4):
            g.seg(2 + ((y + f * 3) & 3), y, 13, y, 0.5, 3 if (y & 4) else 2)
    elif key == "roadBike":
        for wx in (6, 18):
            for a in range(12):
                ang = (a / 12.0) * math.tau + f * 0.4
                g.px(wx + math.cos(ang) * 4.0, 17.0 + math.sin(ang) * 4.0, 2)
            g.px(wx, 17, 3)
        g.seg(6, 17, 11, 11, 0.6, 3)
        g.seg(11, 11, 17, 11, 0.6, 3)
        g.seg(11, 17, 17, 11, 0.6, 3)
        g.seg(6, 17, 11, 17, 0.6, 3)
        g.seg(17, 9, 18, 17, 0.6, 2)
        g.px(19, 9, 2)
        g.px(19, 10, 3)
    elif key == "aeroHelmet":
        g.seg(3, 8, 12, 7, 1.8, 2)
        for x in range(4, 13):
            g.px(x, 7, 3)
        g.px(13, 8, 3)
        g.px(13, 9, 1)
        if f == 1:
            g.px(11, 7, 2)
    elif key == "kettlebell":
        g.disk(12, 15 - f, 4.2, 4.0, lambda _nx, _ny, _x, _y: 1)
        for x in range(10, 15):
            g.px(x, 15 - f, 3)
        g.seg(10, 11 - f, 10, 8 - f, 0.6, 2)
        g.seg(14, 11 - f, 14, 8 - f, 0.6, 2)
        g.seg(10, 8 - f, 14, 8 - f, 0.6, 2)
    elif key == "barbell":
        g.seg(3, 13 - f, 20, 13 - f, 0.6, 2)
        for px0 in (4, 6, 17, 19):
            g.seg(px0, 9 - f, px0, 17 - f, 0.8, 3 if px0 in (4, 19) else 2)
    elif key == "chalkCloud":
        g.disk(
            12,
            12 - f,
            6.5,
            5.0,
            lambda _nx, _ny, x, y: 2 if bayer_threshold(x, y) > 0.42 else 0,
        )
    elif key == "blanket":
        g.disk(12, 13, 7.2, 4.6, lambda _nx, _ny, x, y: 3 if ((x + y + f) & 1) else 2)
    elif key == "campChair":
        g.seg(5, 6, 9, 20, 0.8, 3)
        g.seg(18, 12, 14, 20, 0.8, 3)
        g.seg(6, 9 + (f & 1), 17, 15, 1.1, 2)
    elif key == "sleepCap":
        g.seg(5, 8, 11, 4, 1.8, 3)
        g.seg(5, 8, 3, 11 + f, 1.1, 3)
        g.disk(3, 12 + f, 1.3, 1.3, lambda _nx, _ny, _x, _y: 2)
    elif key == "sleepZzz":
        for zx, zy in ((6, 16 - f), (12, 11 - f), (17, 6 - f)):
            g.px(zx, zy, 3)
            g.px(zx + 1, zy, 3)
            g.px(zx + 1, zy + 1, 2)
            g.px(zx, zy + 2, 3)
            g.px(zx + 1, zy + 2, 3)
    elif key == "labGoggles":
        for x in range(2, 10):
            for y in range(4, 8):
                g.px(x, y, 2)
        g.px(4, 5, 3)
        g.px(4, 6, 3)
        g.px(7, 5, 3)
        g.px(7, 6, 3)
        if f == 1:
            g.px(7, 5, 2)
    elif key == "sunglasses":
        for x in range(3, 13):
            g.px(x, 6, 1)
        for lx in (5, 9):
            for dx in range(3):
                g.px(lx + dx, 7, 1)
                g.px(lx + dx, 8, 1)
        g.px(6 + f, 7, 2)
    elif key == "mokaPot":
        for y in range(7, 14):
            for x in range(5, 11):
                g.px(x, y, 3 if y == 10 else 2)
        g.px(11, 8, 1)
        g.px(12, 9, 1)
        g.px(11, 10, 1)
        g.px(7, 4 - f, 2)
        g.px(8, 3, 3)
    elif key == "headlamp0142":
        for x in range(5, 12):
            g.px(x, 11, 2)
        g.px(11, 10, 3)
        g.px(11, 11, 3)
        for x in range(12, 23):
            span = (x - 11) * 0.48
            for y in range(math.floor(11 - span), math.ceil(11 + span) + 1):
                if bayer_threshold(x + f, y) > 0.42:
                    g.px(x, y, 3)
    elif key == "tinFoil":
        g.seg(4, 10, 8, 3, 1.2, 2)
        g.seg(12, 10, 8, 3, 1.2, 2)
        for x in range(4, 13):
            g.px(x, 10, 2)
        g.px(8, 2 - (f & 1), 3)
    elif key == "coachBubble":
        for y in range(5, 15):
            for x in range(3, 21):
                g.px(x, y, 3 if f == 3 else 2)
        g.px(6, 15, 2)
        g.px(5, 16, 2)
        for d in range(min(2, f) + 1):
            bx = 7 + d * 4
            g.px(bx, 9, 1)
            g.px(bx + 1, 9, 1)
            g.px(bx, 10, 1)
            g.px(bx + 1, 10, 1)
    elif key == "sourdough":
        g.disk(8, 9, 4.6, 3.4, lambda _nx, _ny, _x, _y: 3)
        g.px(7, 7, 2)
        g.px(8, 7, 2)
        g.px(9, 8, 2)
        if f == 1:
            g.px(13, 7, 2)
            g.px(14, 9, 3)
    elif key == "breadBolus":
        g.disk(6, 6 - f, 2.6, 2.2, lambda _nx, _ny, x, y: 3 if ((x + y + f) & 1) else 2)
    elif key == "wiredSpark":
        g.disk(5, 6, 2.6, 2.6, lambda _nx, _ny, _x, _y: 2)
        g.px(5, 6, 1)
        if f == 1:
            g.px(9, 3, 3)
            g.px(8, 5, 3)
            g.px(10, 6, 3)
    elif key in ("breathHalo", "popperMolt"):
        for a in range(16):
            ang = (a / 16.0) * math.tau + f * 0.25
            g.px(
                12.0 + math.cos(ang) * (8.0 + f),
                12.0 + math.sin(ang) * (6.0 + f),
                3 if (a & 1) else 2,
            )
    else:
        raise ValueError(f"Unknown prop key: {key}")

    return g.apply_contour_and_mono_perf()


def compile_ambient_fx_frame(fx: AmbientFxSpec, f: int) -> PixelGrid:
    g = PixelGrid(fx.size, fx.size)
    if fx.fx_key == "campfireFlame":
        g.disk(12, 14 - f, 3.5, 4.5, lambda _nx, _ny, x, y: 3 if ((x + y + f) & 1) else 2)
        g.px(12 + (1 if f else -1), 7, 3)
        g.px(10, 8 - f, 2)
    elif fx.fx_key == "regattaWhitecap":
        for wx in range(3, 21, 5):
            g.px(wx + f, 12, 2)
            g.px(wx + f + 1, 11, 2)
            g.px(wx + f + 2, 12, 3)
        for wx in range(5, 19, 6):
            g.px(wx - f, 16, 2)
            g.px(wx - f + 1, 16, 2)
    elif fx.fx_key == "coveRipple":
        g.seg(5 + f, 12, 18 - f, 12, 0.5, 2)
        g.seg(8 - f, 15, 15 + f, 15, 0.5, 3)
        g.px(16 + f, 7 - f, 2)
    else:
        raise ValueError(f"Unknown ambient FX key: {fx.fx_key}")
    return g.apply_contour_and_mono_perf()


def compile_props_and_fx(atlas: List[List[int]]) -> None:
    """Compile Bands 2 & 3 (24x24 mounts/auras/FX, 16x16 gear, 12x12 micro-gear)."""
    for prop in PROP_SPECS:
        for f in range(prop.frames):
            grid = compile_prop_frame(prop, f)
            blit_to_atlas(atlas, grid, prop.x + f * prop.size, prop.y)
    for fx in AMBIENT_FX_SPECS:
        for f in range(fx.frames):
            grid = compile_ambient_fx_frame(fx, f)
            blit_to_atlas(atlas, grid, fx.x + f * fx.size, fx.y)


def encode_deterministic_2bpp_png(atlas: Sequence[Sequence[int]]) -> bytes:
    """Write metadata-free ISO PNG (bit_depth=2, color_type=3) with orthonormal 4-entry PLTE."""
    h = len(atlas)
    w = len(atlas[0]) if h else 0
    if (w, h) != (ATLAS_W, ATLAS_H):
        raise ValueError(f"Atlas must be {ATLAS_W}x{ATLAS_H}, got {w}x{h}")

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
        # Phase-locked None(0) vs Sub(1) vs Up(2) minimum-entropy row filter selection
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


def decode_2bpp_png(png_bytes: bytes) -> Tuple[int, int, int, int, List[Tuple[int, int, int]], bytes, List[bytes], List[List[int]]]:
    """Pure-stdlib 2bpp indexed PNG decoder for deterministic test verification."""
    if not png_bytes.startswith(b"\x89PNG\r\n\x1a\n"):
        raise ValueError("Invalid PNG signature")
    pos = 8
    chunks: List[bytes] = []
    ihdr_fields: Tuple[int, int, int, int, int, int, int] | None = None
    plte_entries: List[Tuple[int, int, int]] = []
    trns = b""
    idat_parts: List[bytes] = []

    while pos < len(png_bytes):
        length = struct.unpack(">I", png_bytes[pos : pos + 4])[0]
        tag = png_bytes[pos + 4 : pos + 8]
        payload = png_bytes[pos + 8 : pos + 8 + length]
        crc_actual = struct.unpack(">I", png_bytes[pos + 8 + length : pos + 12 + length])[0]
        crc_expect = zlib.crc32(payload, zlib.crc32(tag)) & 0xFFFFFFFF
        if crc_actual != crc_expect:
            raise ValueError(f"CRC mismatch in chunk {tag!r}")
        chunks.append(tag)
        pos += 12 + length

        if tag == b"IHDR":
            ihdr_fields = struct.unpack(">IIBBBBB", payload)
        elif tag == b"PLTE":
            if len(payload) % 3 != 0:
                raise ValueError("Invalid PLTE length")
            plte_entries = [
                (payload[i], payload[i + 1], payload[i + 2]) for i in range(0, len(payload), 3)
            ]
        elif tag == b"tRNS":
            trns = payload
        elif tag == b"IDAT":
            idat_parts.append(payload)
        elif tag == b"IEND":
            break

    if ihdr_fields is None:
        raise ValueError("Missing IHDR chunk")
    w, h, bit_depth, color_type, comp, flt, interlace = ihdr_fields
    if (bit_depth, color_type, comp, flt, interlace) != (2, 3, 0, 0, 0):
        raise ValueError(f"Unexpected PNG mode: {ihdr_fields}")

    raw = zlib.decompress(b"".join(idat_parts))
    row_bytes = (w + 3) // 4
    expected_len = h * (1 + row_bytes)
    if len(raw) != expected_len:
        raise ValueError(f"Unexpected raw scanline byte length: {len(raw)} != {expected_len}")

    pixels: List[List[int]] = []
    prev = bytearray(row_bytes)
    offset = 0
    for _ in range(h):
        ftype = raw[offset]
        scan = raw[offset + 1 : offset + 1 + row_bytes]
        offset += 1 + row_bytes
        recon = bytearray(row_bytes)
        if ftype == 0:
            recon[:] = scan
        elif ftype == 1:
            for i in range(row_bytes):
                recon[i] = (scan[i] + (recon[i - 1] if i else 0)) & 0xFF
        elif ftype == 2:
            for i in range(row_bytes):
                recon[i] = (scan[i] + prev[i]) & 0xFF
        else:
            raise ValueError(f"Unsupported PNG filter type {ftype}")
        prev = recon

        row_px: List[int] = []
        for b in recon:
            row_px.append((b >> 6) & 3)
            row_px.append((b >> 4) & 3)
            row_px.append((b >> 2) & 3)
            row_px.append(b & 3)
        pixels.append(row_px[:w])

    return w, h, bit_depth, color_type, plte_entries, trns, chunks, pixels


def render_kotlin_lut(sha256_hex: str, socket_words: Sequence[int]) -> str:
    """Emit pure Kotlin/JVM GooseTwinAtlasLut.kt (zero Android imports, zero draw-time allocations)."""
    lines: List[str] = [
        "// AUTO-GENERATED BY tools/build_goose_twin_atlas.py — DO NOT EDIT MANUALLY",
        f"// Atlas SHA-256: {sha256_hex}",
        "package com.noop.biohack.twin",
        "",
        "/** Canonical 6 Chroma-Socket anatomical attachment slots on every 40x40 character frame. */",
        "enum class TwinSocket(val slotIndex: Int) {",
        "    HEAD(0),",
        "    BEAK(1),",
        "    BACK(2),",
        "    FEET(3),",
        "    MOUNT(4),",
        "    AURA(5),",
        "}",
        "",
        "/** Semantic GooseTokens accent role bound to 2bpp Register 0b11 at GPU draw time. */",
        "enum class TwinSignalRole {",
        "    COPPER_WARNING,",
        "    RECOVERY_HIGH,",
        "    RECOVERY_MID,",
        "    RECOVERY_LOW,",
        "    STRAIN,",
        "    SLEEP,",
        "    LAB_ACTIVE,",
        "}",
        "",
        "/** Pre-baked 96x96 circular porthole diorama backdrops in Band 0 (<= 22% upper-sky stipple). */",
        "enum class TwinBackdrop(val index: Int) {",
    ]
    for idx, bd in enumerate(BACKDROP_SPECS):
        lines.append(f"    {bd.enum_name}({idx}),")
    lines.extend([
        "}",
        "",
        "/** 40x40 character animation loops in Band 1 (9 Wave-1 starter loops + 3 modality/mount loops). */",
        "enum class TwinBaseAnim(",
        "    val loopIndex: Int,",
        "    val frameCount: Int,",
        "    val defaultFps: Float,",
        "    val latchIdle: Boolean,",
        "    val isGoosePresent: Boolean,",
        ") {",
    ])
    for spec in ANIM_LOOP_SPECS:
        latch_lit = "true" if spec.latch_idle else "false"
        present_lit = "true" if spec.goose_present else "false"
        lines.append(
            f"    {spec.enum_name}("
            f"loopIndex = {spec.loop_index}, "
            f"frameCount = {spec.frame_count}, "
            f"defaultFps = {spec.default_fps}f, "
            f"latchIdle = {latch_lit}, "
            f"isGoosePresent = {present_lit}),"
        )
    lines.extend([
        "}",
        "",
        "/** Activity-unlocked gear, mounts, auras, and micro-props in Bands 2 & 3. */",
        "enum class TwinProp(",
        "    val descriptor: Int,",
        "    val offsetX: Int,",
        "    val offsetY: Int,",
        "    val signalRole: TwinSignalRole,",
        ") {",
    ])
    for prop in PROP_SPECS:
        desc_lit = format_kotlin_signed_int(pack_prop_descriptor(prop))
        lines.append(
            f"    {prop.enum_name}("
            f"descriptor = {desc_lit}, "
            f"offsetX = {prop.offset_x}, "
            f"offsetY = {prop.offset_y}, "
            f"signalRole = TwinSignalRole.{prop.signal_role}),"
        )
    lines.extend([
        "}",
        "",
        "/** Ambient 24x24 2-frame diorama overlay micro-tiles in Band 2 Row 1. */",
        "enum class TwinAmbientFx(",
        "    val atlasX: Int,",
        "    val atlasY: Int,",
        "    val sizePx: Int,",
        "    val frameCount: Int,",
        "    val signalRole: TwinSignalRole,",
        ") {",
    ])
    for fx in AMBIENT_FX_SPECS:
        lines.append(
            f"    {fx.enum_name}("
            f"atlasX = {fx.x}, "
            f"atlasY = {fx.y}, "
            f"sizePx = {fx.size}, "
            f"frameCount = {fx.frames}, "
            f"signalRole = TwinSignalRole.{fx.signal_role}),"
        )
    lines.extend([
        "}",
        "",
        "/**",
        " * Deterministic zero-allocation lookup table for `res/drawable-nodpi/goose_twin_atlas.png`.",
        " * Pure Kotlin/JVM (`0` Android imports). All UV rectangle and socket accessors operate on",
        " * primitive `Int` / `Long` values with zero heap allocations at draw time.",
        " */",
        "object GooseTwinAtlasLut {",
        f"    const val ATLAS_WIDTH: Int = {ATLAS_W}",
        f"    const val ATLAS_HEIGHT: Int = {ATLAS_H}",
        f"    const val BACKDROP_CELL_PX: Int = {BACKDROP_CELL_PX}",
        f"    const val CHAR_CELL_PX: Int = {CHAR_CELL_PX}",
        f"    const val SOCKET_COORD_BIAS: Int = {SOCKET_COORD_BIAS}",
        f"    const val SOCKET_COORD_MIN: Int = {SOCKET_COORD_MIN}",
        f"    const val SOCKET_COORD_MAX: Int = {SOCKET_COORD_MAX}",
        f'    const val ATLAS_SHA256: String = "{sha256_hex}"',
        "",
        "    const val HEAD_PITCH_UPRIGHT: Int = 0",
        "    const val HEAD_PITCH_AERO_FWD: Int = 1",
        "    const val HEAD_PITCH_SLEEP_LOW: Int = 2",
        "    const val HEAD_PITCH_HONK_UP: Int = 3",
        "",
        "    const val FOOT_PHASE_PLANTED: Int = 0",
        "    const val FOOT_PHASE_STRIDE_A: Int = 1",
        "    const val FOOT_PHASE_STRIDE_B: Int = 2",
        "    const val FOOT_PHASE_TUCKED: Int = 3",
        "",
        "    // 48 frames (12 loops x 4 frames) packed as 64-bit Longs:",
        "    // bits [0..59] = 6 sockets x (5b X-4, 5b Y-4), bits [60..61] = headPitch, bits [62..63] = footPhase",
        "    val GOOSE_V1_SOCKET_WORDS: LongArray = longArrayOf(",
    ])

    for spec in ANIM_LOOP_SPECS:
        base = spec.loop_index * 4
        row_lits = ", ".join(format_kotlin_signed_long(socket_words[base + f]) for f in range(4))
        lines.append(f"        // {spec.code}: {spec.enum_name} (f0..f3)")
        lines.append(f"        {row_lits},")

    lines.extend([
        "    )",
        "",
        "    private val SOCKETS_BY_INDEX: Array<TwinSocket> = TwinSocket.entries.toTypedArray()",
        "",
        "    fun normalizeFrame(frame: Int, frameCount: Int): Int {",
        "        val rem = frame % frameCount",
        "        return if (rem < 0) rem + frameCount else rem",
        "    }",
        "",
        "    /** Packs 6 socket coords in [4..35], headPitch (0..3), and footPhase (0..3) into one Long. */",
        "    fun packSocketWord(",
        "        headX: Int, headY: Int,",
        "        beakX: Int, beakY: Int,",
        "        backX: Int, backY: Int,",
        "        feetX: Int, feetY: Int,",
        "        mountX: Int, mountY: Int,",
        "        auraX: Int, auraY: Int,",
        "        headPitch: Int,",
        "        footPhase: Int,",
        "    ): Long {",
        "        fun packPair(x: Int, y: Int): Long {",
        "            require(x in SOCKET_COORD_MIN..SOCKET_COORD_MAX) { \"socket x=$x out of [4..35]\" }",
        "            require(y in SOCKET_COORD_MIN..SOCKET_COORD_MAX) { \"socket y=$y out of [4..35]\" }",
        "            return (((x - SOCKET_COORD_BIAS).toLong() and 0x1FL) shl 5) or",
        "                ((y - SOCKET_COORD_BIAS).toLong() and 0x1FL)",
        "        }",
        "        require(headPitch in 0..3) { \"headPitch=$headPitch out of 0..3\" }",
        "        require(footPhase in 0..3) { \"footPhase=$footPhase out of 0..3\" }",
        "        return ((footPhase.toLong() and 0x3L) shl 62) or",
        "            ((headPitch.toLong() and 0x3L) shl 60) or",
        "            (packPair(auraX, auraY) shl 50) or",
        "            (packPair(mountX, mountY) shl 40) or",
        "            (packPair(feetX, feetY) shl 30) or",
        "            (packPair(backX, backY) shl 20) or",
        "            (packPair(beakX, beakY) shl 10) or",
        "            packPair(headX, headY)",
        "    }",
        "",
        "    fun socketWord(anim: TwinBaseAnim, frame: Int): Long {",
        "        val f = normalizeFrame(frame, anim.frameCount)",
        "        return GOOSE_V1_SOCKET_WORDS[anim.loopIndex * 4 + f]",
        "    }",
        "",
        "    fun socketX(word: Long, slotIndex: Int): Int =",
        "        (((word ushr (slotIndex * 10 + 5)) and 0x1FL).toInt()) + SOCKET_COORD_BIAS",
        "",
        "    fun socketY(word: Long, slotIndex: Int): Int =",
        "        (((word ushr (slotIndex * 10)) and 0x1FL).toInt()) + SOCKET_COORD_BIAS",
        "",
        "    fun socketX(word: Long, socket: TwinSocket): Int = socketX(word, socket.slotIndex)",
        "",
        "    fun socketY(word: Long, socket: TwinSocket): Int = socketY(word, socket.slotIndex)",
        "",
        "    fun headPitch(word: Long): Int = ((word ushr 60) and 0x3L).toInt()",
        "",
        "    fun footPhase(word: Long): Int = ((word ushr 62) and 0x3L).toInt()",
        "",
        "    // Packed 64-bit UV rect: [63..48: h] [47..32: w] [31..16: y] [15..0: x] (0 heap allocations)",
        "    fun packUvRect(x: Int, y: Int, width: Int, height: Int): Long =",
        "        ((height.toLong() and 0xFFFFL) shl 48) or",
        "            ((width.toLong() and 0xFFFFL) shl 32) or",
        "            ((y.toLong() and 0xFFFFL) shl 16) or",
        "            (x.toLong() and 0xFFFFL)",
        "",
        "    fun uvX(packedRect: Long): Int = (packedRect and 0xFFFFL).toInt()",
        "    fun uvY(packedRect: Long): Int = ((packedRect ushr 16) and 0xFFFFL).toInt()",
        "    fun uvWidth(packedRect: Long): Int = ((packedRect ushr 32) and 0xFFFFL).toInt()",
        "    fun uvHeight(packedRect: Long): Int = ((packedRect ushr 48) and 0xFFFFL).toInt()",
        "",
        "    // Backdrop UV accessors (Band 0: 5 x 96x96)",
        "    fun backdropSrcX(backdrop: TwinBackdrop): Int = backdrop.index * BACKDROP_CELL_PX",
        '    fun backdropSrcY(@Suppress("UNUSED_PARAMETER") backdrop: TwinBackdrop): Int = 0',
        "    fun backdropUvRect(backdrop: TwinBackdrop): Long =",
        "        packUvRect(backdropSrcX(backdrop), backdropSrcY(backdrop), BACKDROP_CELL_PX, BACKDROP_CELL_PX)",
        "",
        "    // Character animation UV accessors (Band 1: 48 x 40x40)",
        "    fun animSrcX(anim: TwinBaseAnim, frame: Int): Int {",
        "        val idx = anim.loopIndex * 4 + normalizeFrame(frame, anim.frameCount)",
        "        return (idx % 12) * CHAR_CELL_PX",
        "    }",
        "",
        "    fun animSrcY(anim: TwinBaseAnim, frame: Int): Int {",
        "        val idx = anim.loopIndex * 4 + normalizeFrame(frame, anim.frameCount)",
        "        return BACKDROP_CELL_PX + (idx / 12) * CHAR_CELL_PX",
        "    }",
        "",
        "    fun animUvRect(anim: TwinBaseAnim, frame: Int): Long =",
        "        packUvRect(animSrcX(anim, frame), animSrcY(anim, frame), CHAR_CELL_PX, CHAR_CELL_PX)",
        "",
        "    // Prop descriptor bitfield: [31: signal] [30..28: socket] [27..22: size] [21..20: frames-1] [19..10: y] [9..0: x]",
        "    fun propBaseX(prop: TwinProp): Int = prop.descriptor and 0x3FF",
        "    fun propSrcY(prop: TwinProp): Int = (prop.descriptor ushr 10) and 0x3FF",
        "    fun propFrameCount(prop: TwinProp): Int = ((prop.descriptor ushr 20) and 0x3) + 1",
        "    fun propSizePx(prop: TwinProp): Int = (prop.descriptor ushr 22) and 0x3F",
        "    fun propSocket(prop: TwinProp): TwinSocket = SOCKETS_BY_INDEX[(prop.descriptor ushr 28) and 0x7]",
        "    fun propUsesSignalAccent(prop: TwinProp): Boolean = (prop.descriptor ushr 31) != 0",
        "",
        "    fun propSrcX(prop: TwinProp, frame: Int): Int =",
        "        propBaseX(prop) + normalizeFrame(frame, propFrameCount(prop)) * propSizePx(prop)",
        "",
        "    fun propUvRect(prop: TwinProp, frame: Int): Long {",
        "        val sz = propSizePx(prop)",
        "        return packUvRect(propSrcX(prop, frame), propSrcY(prop), sz, sz)",
        "    }",
        "",
        "    // Ambient diorama FX UV accessors (Band 2 Row 1: 24x24 x 2f)",
        "    fun ambientFxSrcX(fx: TwinAmbientFx, frame: Int): Int =",
        "        fx.atlasX + normalizeFrame(frame, fx.frameCount) * fx.sizePx",
        "",
        "    fun ambientFxSrcY(fx: TwinAmbientFx): Int = fx.atlasY",
        "",
        "    fun ambientFxUvRect(fx: TwinAmbientFx, frame: Int): Long =",
        "        packUvRect(ambientFxSrcX(fx, frame), fx.atlasY, fx.sizePx, fx.sizePx)",
        "}",
        "",
    ])
    return "\n".join(lines)


def build_atlas() -> AtlasBuildResult:
    """Run the full deterministic pipeline in memory and return PNG bytes + Kotlin LUT source."""
    atlas: List[List[int]] = [[0] * ATLAS_W for _ in range(ATLAS_H)]
    sky_metrics = compile_backdrops(atlas)
    socket_words = compile_character_loops(atlas)
    compile_props_and_fx(atlas)

    png_bytes = encode_deterministic_2bpp_png(atlas)
    if len(png_bytes) > MAX_PNG_BYTES:
        raise SystemExit(
            f"[BYTE BUDGET FAILED] goose_twin_atlas.png is {len(png_bytes)} B > {MAX_PNG_BYTES} B"
        )
    sha256_hex = hashlib.sha256(png_bytes).hexdigest()
    kotlin_source = render_kotlin_lut(sha256_hex, socket_words)
    return AtlasBuildResult(
        atlas=atlas,
        png_bytes=png_bytes,
        sha256=sha256_hex,
        kotlin_source=kotlin_source,
        socket_words=socket_words,
        sky_metrics=sky_metrics,
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Build deterministic 480x336 2bpp Goose Digital Twin sprite atlas & Kotlin LUT."
    )
    parser.add_argument(
        "--out-png",
        type=Path,
        default=DEFAULT_PNG_PATH,
        help="Destination path for goose_twin_atlas.png",
    )
    parser.add_argument(
        "--out-kt",
        type=Path,
        default=DEFAULT_KT_PATH,
        help="Destination path for GooseTwinAtlasLut.kt",
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="Verify on-disk PNG and Kotlin LUT are byte-identical to freshly built outputs without writing.",
    )
    args = parser.parse_args(argv)

    result = build_atlas()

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
        f"Built {args.out_png} ({ATLAS_W}x{ATLAS_H} 2bpp PNG, {len(result.png_bytes)} bytes, "
        f"sha256={result.sha256})"
    )
    print(f"Emitted {args.out_kt} ({len(result.socket_words)} socket words, {len(PROP_SPECS)} props)")
    for m in result.sky_metrics:
        print(
            f"  {m.code} {m.enum_name:16s}: upper_sky={m.upper_sky_ratio:5.1%} "
            f"(max {MAX_UPPER_SKY_STIPPLE:.0%}), charge_box={m.charge_box_ratio:4.1%} "
            f"(max {MAX_CHARGE_BOX_STIPPLE:.0%})"
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
