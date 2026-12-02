#!/usr/bin/env python3
"""Deterministic rebuild and pixel-contract tests for tools/build_goose_twin_atlas.py.

Stdlib only; zero network calls; zero third-party dependencies.
"""

from __future__ import annotations

import hashlib
from pathlib import Path
import re
import sys
import unittest

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from tools import build_goose_twin_atlas as builder  # noqa: E402


REQUIRED_WAVE1_ANIMS = (
    "IDLE_PERCH",
    "WADDLE",
    "Z4_Z5_SPRINT",
    "POST_MEAL_PECK_GULP",
    "SLEEP_LOAF",
    "BATEMAN_WIRED_EYE",
    "BREATHWORK_FLOAT",
    "HONK_JUMP",
    "OFF_WRIST_SIGNPOST",
)

REQUIRED_WAVE1_BACKDROPS = (
    "DAWN_COVE",
    "DAY_COVE",
    "DUSK_COVE",
    "NIGHT_CAMPFIRE",
    "SAILING_REGATTA",
)

REQUIRED_WAVE1_PROPS = (
    # Sailing
    "CAPTAINS_HAT",
    "TACKING_DINGHY",
    "SEA_SPRAY_AURA",
    # Running
    "CARBON_PLATE_SHOES",
    "SWEATBAND",
    "SPEED_LINES_AURA",
    # Cycling / Tri
    "PIXEL_ROAD_BICYCLE",
    "TRI_AERO_HELMET",
    # Strength
    "TINY_KETTLEBELL",
    # Sleep / Rest
    "KNITTED_BLANKET",
    "CAMPFIRE_CHAIR",
    "SLEEP_CAP",
    # N-of-1 / PK / Coach / Nutrition
    "LAB_GOGGLES",
    "MOKA_ESPRESSO_POT",
    "MINING_HEADLAMP_0142",
    "TINFOIL_CROWN",
    "COACH_PEEK_BUBBLE",
    "SOURDOUGH_LOAF",
)


class BuildGooseTwinAtlasTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.built = builder.build_atlas()
        cls.disk_png_path = builder.DEFAULT_PNG_PATH
        cls.disk_kt_path = builder.DEFAULT_KT_PATH

    def test_deterministic_rebuild_is_byte_identical_across_runs(self) -> None:
        second = builder.build_atlas()
        self.assertEqual(self.built.png_bytes, second.png_bytes)
        self.assertEqual(self.built.sha256, second.sha256)
        self.assertEqual(self.built.kotlin_source, second.kotlin_source)

    def test_on_disk_png_and_kotlin_lut_match_fresh_build(self) -> None:
        self.assertTrue(
            self.disk_png_path.is_file(),
            f"Missing compiled atlas at {self.disk_png_path}",
        )
        self.assertTrue(
            self.disk_kt_path.is_file(),
            f"Missing generated Kotlin LUT at {self.disk_kt_path}",
        )
        disk_png = self.disk_png_path.read_bytes()
        disk_sha = hashlib.sha256(disk_png).hexdigest()
        self.assertEqual(
            disk_sha,
            self.built.sha256,
            "On-disk drawable-nodpi/goose_twin_atlas.png is stale; run python3 tools/build_goose_twin_atlas.py",
        )
        self.assertEqual(disk_png, self.built.png_bytes)

        disk_kt = self.disk_kt_path.read_text(encoding="utf-8")
        self.assertEqual(
            disk_kt,
            self.built.kotlin_source,
            "On-disk GooseTwinAtlasLut.kt is stale; run python3 tools/build_goose_twin_atlas.py",
        )
        match = re.search(r'const val ATLAS_SHA256: String = "([0-9a-f]{64})"', disk_kt)
        self.assertIsNotNone(match, "GooseTwinAtlasLut.ATLAS_SHA256 constant missing")
        assert match is not None
        self.assertEqual(match.group(1), disk_sha)

        # CLI --check gate must return 0
        self.assertEqual(builder.main(["--check"]), 0)

    def test_png_format_size_plte_and_zero_metadata_chunks(self) -> None:
        png = self.built.png_bytes
        self.assertLess(
            len(png),
            builder.MAX_PNG_BYTES,
            f"PNG exceeds 15 KB cap: {len(png)} bytes",
        )
        self.assertGreater(len(png), 1024, "PNG unexpectedly small")

        w, h, bit_depth, color_type, plte, trns, chunks, pixels = builder.decode_2bpp_png(png)
        self.assertEqual((w, h), (480, 336))
        self.assertEqual(bit_depth, 2)
        self.assertEqual(color_type, 3)
        self.assertEqual(plte, list(builder.PLTE_RGB_BASIS))
        self.assertEqual(trns, b"\x00")
        # Metadata-free ISO chunk sequence: strictly IHDR, PLTE, tRNS, IDAT, IEND
        self.assertEqual(chunks, [b"IHDR", b"PLTE", b"tRNS", b"IDAT", b"IEND"])
        # Decoded 2bpp pixels match raw in-memory atlas exactly
        self.assertEqual(pixels, self.built.atlas)

    def test_all_5_backdrops_meet_sky_stipple_and_charge_box_gates(self) -> None:
        names = [bd.enum_name for bd in builder.BACKDROP_SPECS]
        for req in REQUIRED_WAVE1_BACKDROPS:
            self.assertIn(req, names)
        self.assertEqual(len(self.built.sky_metrics), 5)

        _, _, _, _, _, _, _, decoded = builder.decode_2bpp_png(self.built.png_bytes)
        for bd, m in zip(builder.BACKDROP_SPECS, self.built.sky_metrics):
            measured = builder.measure_backdrop_sky(decoded, bd)
            self.assertEqual(measured, m)
            self.assertLessEqual(
                m.upper_sky_ratio,
                builder.MAX_UPPER_SKY_STIPPLE,
                f"{m.enum_name} upper_sky={m.upper_sky_ratio:.2%} > 22%",
            )
            self.assertLessEqual(
                m.charge_box_ratio,
                builder.MAX_CHARGE_BOX_STIPPLE,
                f"{m.enum_name} charge_box={m.charge_box_ratio:.2%} > 8%",
            )
            # Confirm circular porthole exterior is strictly transparent (code 0)
            self.assertEqual(decoded[bd.y][bd.x], 0)
            self.assertEqual(decoded[bd.y][bd.x + 95], 0)
            self.assertEqual(decoded[bd.y + 95][bd.x], 0)
            self.assertEqual(decoded[bd.y + 95][bd.x + 95], 0)
            # Confirm backdrop has non-empty lower diorama content
            non_zero = sum(
                1
                for y in range(bd.y, bd.y + 96)
                for x in range(bd.x, bd.x + 96)
                if decoded[y][x] != 0
            )
            self.assertGreater(non_zero, 500, f"Backdrop {bd.enum_name} looks empty")

    def test_all_wave1_character_loops_and_props_present_and_non_empty(self) -> None:
        anim_names = [a.enum_name for a in builder.ANIM_LOOP_SPECS]
        for req in REQUIRED_WAVE1_ANIMS:
            self.assertIn(req, anim_names)

        prop_names = [p.enum_name for p in builder.PROP_SPECS]
        for req in REQUIRED_WAVE1_PROPS:
            self.assertIn(req, prop_names)

        _, _, _, _, _, _, _, decoded = builder.decode_2bpp_png(self.built.png_bytes)

        # Every 40x40 character frame across all 12 loops x 4 frames must be non-empty & contoured
        for anim in builder.ANIM_LOOP_SPECS:
            for f in range(anim.frame_count):
                idx = anim.loop_index * 4 + f
                ox = (idx % 12) * 40
                oy = 96 + (idx // 12) * 40
                counts = {0: 0, 1: 0, 2: 0, 3: 0}
                for y in range(oy, oy + 40):
                    for x in range(ox, ox + 40):
                        counts[decoded[y][x]] += 1
                self.assertGreater(
                    counts[1], 10, f"{anim.enum_name} f{f} missing Obsidian contour"
                )
                self.assertGreater(
                    counts[2] + counts[3], 20, f"{anim.enum_name} f{f} has no foreground pixels"
                )

        # Every prop frame & ambient FX frame must be non-empty and inside [0..480) x [256..336)
        occupied: set[tuple[int, int]] = set()
        for prop in builder.PROP_SPECS:
            for f in range(prop.frames):
                ox = prop.x + f * prop.size
                oy = prop.y
                self.assertGreaterEqual(ox, 0)
                self.assertGreaterEqual(oy, 256)
                self.assertLessEqual(ox + prop.size, builder.ATLAS_W)
                self.assertLessEqual(oy + prop.size, builder.ATLAS_H)
                fg = 0
                for y in range(oy, oy + prop.size):
                    for x in range(ox, ox + prop.size):
                        self.assertNotIn(
                            (x, y),
                            occupied,
                            f"Atlas overlap at ({x},{y}) for prop {prop.enum_name} f{f}",
                        )
                        occupied.add((x, y))
                        if decoded[y][x] != 0:
                            fg += 1
                self.assertGreater(fg, 4, f"Prop {prop.enum_name} f{f} is empty")

        for fx in builder.AMBIENT_FX_SPECS:
            for f in range(fx.frames):
                ox = fx.x + f * fx.size
                oy = fx.y
                fg = 0
                for y in range(oy, oy + fx.size):
                    for x in range(ox, ox + fx.size):
                        self.assertNotIn(
                            (x, y),
                            occupied,
                            f"Atlas overlap at ({x},{y}) for ambient FX {fx.enum_name} f{f}",
                        )
                        occupied.add((x, y))
                        if decoded[y][x] != 0:
                            fg += 1
                self.assertGreater(fg, 4, f"Ambient FX {fx.enum_name} f{f} is empty")

    def test_socket_words_bounds_and_bitfield_round_trip(self) -> None:
        self.assertEqual(len(self.built.socket_words), 48)
        for idx, word in enumerate(self.built.socket_words):
            head_pitch = (word >> 60) & 0x3
            foot_phase = (word >> 62) & 0x3
            self.assertIn(head_pitch, range(4))
            self.assertIn(foot_phase, range(4))
            unpacked = {}
            for slot_idx, name in enumerate(builder.SOCKET_NAMES):
                sx = ((word >> (slot_idx * 10 + 5)) & 0x1F) + builder.SOCKET_COORD_BIAS
                sy = ((word >> (slot_idx * 10)) & 0x1F) + builder.SOCKET_COORD_BIAS
                self.assertTrue(
                    builder.SOCKET_COORD_MIN <= sx <= builder.SOCKET_COORD_MAX,
                    f"Frame {idx} {name} x={sx} out of [4..35]",
                )
                self.assertTrue(
                    builder.SOCKET_COORD_MIN <= sy <= builder.SOCKET_COORD_MAX,
                    f"Frame {idx} {name} y={sy} out of [4..35]",
                )
                unpacked[name] = (sx, sy)
            self.assertEqual(builder.pack_socket_word(unpacked, head_pitch, foot_phase), word)

    def test_generated_kotlin_has_zero_android_imports(self) -> None:
        kt = self.built.kotlin_source
        self.assertNotIn("import android.", kt)
        self.assertNotIn("import androidx.", kt)
        self.assertNotIn("Color(0x", kt)

    def test_no_non_backdrop_sprite_clips_1px_obsidian_cell_border(self) -> None:
        _, _, _, _, _, _, _, decoded = builder.decode_2bpp_png(self.built.png_bytes)

        def assert_clean_border(label: str, ox: int, oy: int, w: int, h: int) -> None:
            for y in range(h):
                for x in range(w):
                    if x in (0, w - 1) or y in (0, h - 1):
                        val = decoded[oy + y][ox + x]
                        self.assertNotIn(
                            val,
                            (2, 3),
                            f"{label} places foreground code={val} on 1px cell edge ({x},{y}), clipping Obsidian contour",
                        )

        for anim in builder.ANIM_LOOP_SPECS:
            for f in range(anim.frame_count):
                idx = anim.loop_index * 4 + f
                ox = (idx % 12) * 40
                oy = 96 + (idx // 12) * 40
                assert_clean_border(f"{anim.enum_name} f{f}", ox, oy, 40, 40)

        for prop in builder.PROP_SPECS:
            for f in range(prop.frames):
                assert_clean_border(
                    f"{prop.enum_name} f{f}",
                    prop.x + f * prop.size,
                    prop.y,
                    prop.size,
                    prop.size,
                )

        for fx in builder.AMBIENT_FX_SPECS:
            for f in range(fx.frames):
                assert_clean_border(
                    f"{fx.enum_name} f{f}",
                    fx.x + f * fx.size,
                    fx.y,
                    fx.size,
                    fx.size,
                )

    def test_all_multiframe_props_and_fx_have_distinct_animation_frames(self) -> None:
        _, _, _, _, _, _, _, decoded = builder.decode_2bpp_png(self.built.png_bytes)

        def cell_snapshot(ox: int, oy: int, sz: int) -> tuple[tuple[int, ...], ...]:
            return tuple(tuple(decoded[oy + y][ox : ox + sz]) for y in range(sz))

        for prop in builder.PROP_SPECS:
            if prop.frames > 1:
                frames = {cell_snapshot(prop.x + f * prop.size, prop.y, prop.size) for f in range(prop.frames)}
                self.assertGreater(
                    len(frames),
                    1,
                    f"Multi-frame prop {prop.enum_name} ({prop.frames}f) has identical frames",
                )

        for fx in builder.AMBIENT_FX_SPECS:
            if fx.frames > 1:
                frames = {cell_snapshot(fx.x + f * fx.size, fx.y, fx.size) for f in range(fx.frames)}
                self.assertGreater(
                    len(frames),
                    1,
                    f"Multi-frame ambient FX {fx.enum_name} ({fx.frames}f) has identical frames",
                )

    def test_kotlin_signed_literal_formatters_handle_min_value_and_bounds(self) -> None:
        self.assertEqual(builder.format_kotlin_signed_long(0), "0x0000000000000000L")
        self.assertEqual(builder.format_kotlin_signed_long((1 << 63) - 1), "0x7FFFFFFFFFFFFFFFL")
        self.assertEqual(builder.format_kotlin_signed_long(1 << 63), "Long.MIN_VALUE")
        self.assertEqual(builder.format_kotlin_signed_long((1 << 63) + 1), "-0x7FFFFFFFFFFFFFFFL")
        self.assertEqual(builder.format_kotlin_signed_long((1 << 64) - 1), "-0x0000000000000001L")

        self.assertEqual(builder.format_kotlin_signed_int(0), "0x00000000")
        self.assertEqual(builder.format_kotlin_signed_int((1 << 31) - 1), "0x7FFFFFFF")
        self.assertEqual(builder.format_kotlin_signed_int(1 << 31), "Int.MIN_VALUE")
        self.assertEqual(builder.format_kotlin_signed_int((1 << 31) + 1), "-0x7FFFFFFF")
        self.assertEqual(builder.format_kotlin_signed_int((1 << 32) - 1), "-0x00000001")


if __name__ == "__main__":
    unittest.main()
