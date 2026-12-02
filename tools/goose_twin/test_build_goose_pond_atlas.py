#!/usr/bin/env python3
"""Deterministic rebuild and pixel-contract tests for tools/build_goose_pond_atlas.py.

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

from tools import build_goose_pond_atlas as pond_builder  # noqa: E402
from tools import build_goose_twin_atlas as twin_builder  # noqa: E402


REQUIRED_LANDMARKS = (
    "MOON_SHRINE",
    "ESPRESSO_SHACK",
    "SAILING_PIER",
    "COZY_CAMPFIRE",
    "CEDAR_TRACK",
    "LAB_GREENHOUSE",
)

REQUIRED_COMPANION_SPRITES = (
    "PERTH_BLACK_SWAN",
    "TACKING_POND_DINGHY",
    "LANDMARK_LIGHT_HALO",
    "SURVEY_STAKE",
    "LILYPAD_FROG",
    "LOTUS_LILYPAD",
    "CATTAIL_REEDS",
    "TAP_WATER_RIPPLE",
    "CURIOSITY_PIP",
    "STEAM_WISPS",
)


class BuildGoosePondAtlasTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.built = pond_builder.build_pond_atlas()
        cls.disk_png_path = pond_builder.DEFAULT_PNG_PATH
        cls.disk_kt_path = pond_builder.DEFAULT_KT_PATH

    def test_deterministic_rebuild_is_byte_identical_across_runs(self) -> None:
        second = pond_builder.build_pond_atlas()
        self.assertEqual(self.built.png_bytes, second.png_bytes)
        self.assertEqual(self.built.sha256, second.sha256)
        self.assertEqual(self.built.kotlin_source, second.kotlin_source)

    def test_on_disk_png_and_kotlin_lut_match_fresh_build_and_twin_atlas_untouched(self) -> None:
        self.assertTrue(
            self.disk_png_path.is_file(),
            f"Missing compiled pond atlas at {self.disk_png_path}",
        )
        self.assertTrue(
            self.disk_kt_path.is_file(),
            f"Missing generated Kotlin LUT at {self.disk_kt_path}",
        )
        disk_png = self.disk_png_path.read_bytes()
        disk_sha = hashlib.sha256(disk_png).hexdigest()
        self.assertEqual(disk_sha, self.built.sha256)
        self.assertEqual(disk_png, self.built.png_bytes)

        disk_kt = self.disk_kt_path.read_text(encoding="utf-8")
        self.assertEqual(disk_kt, self.built.kotlin_source)
        match = re.search(r'const val POND_ATLAS_SHA256: String = "([0-9a-f]{64})"', disk_kt)
        self.assertIsNotNone(match, "GoosePondAtlasLut.POND_ATLAS_SHA256 constant missing")
        assert match is not None
        self.assertEqual(match.group(1), disk_sha)

        self.assertEqual(pond_builder.main(["--check"]), 0)
        # Verify primary goose_twin_atlas.png remains 100% untouched
        self.assertEqual(twin_builder.main(["--check"]), 0)

    def test_png_format_size_plte_and_zero_metadata_chunks(self) -> None:
        png = self.built.png_bytes
        self.assertLessEqual(
            len(png),
            pond_builder.MAX_POND_PNG_BYTES,
            f"Pond PNG exceeds 6 KB budget: {len(png)} bytes",
        )
        self.assertGreater(len(png), 1024, "Pond PNG unexpectedly small")

        w, h, bit_depth, color_type, plte, trns, chunks, pixels = twin_builder.decode_2bpp_png(png)
        self.assertEqual((w, h), (384, 192))
        self.assertEqual(bit_depth, 2)
        self.assertEqual(color_type, 3)
        self.assertEqual(plte, list(pond_builder.PLTE_RGB_BASIS))
        self.assertEqual(trns, b"\x00")
        self.assertEqual(chunks, [b"IHDR", b"PLTE", b"tRNS", b"IDAT", b"IEND"])
        self.assertEqual(pixels, self.built.atlas)

    def test_day_and_night_pond_backdrops_meet_sky_stipple_and_topography_gates(self) -> None:
        self.assertEqual(len(self.built.sky_metrics), 2)
        _, _, _, _, _, _, _, decoded = twin_builder.decode_2bpp_png(self.built.png_bytes)

        for spec, m in zip(pond_builder.POND_BACKDROP_SPECS, self.built.sky_metrics):
            measured = pond_builder.measure_pond_sky(decoded, spec)
            self.assertEqual(measured, m)
            self.assertLessEqual(
                m.sky_ratio,
                pond_builder.MAX_POND_SKY_STIPPLE,
                f"{m.enum_name} upper_sky={m.sky_ratio:.2%} > 22%",
            )
            non_zero = sum(
                1
                for y in range(spec.y, spec.y + 120)
                for x in range(spec.x, spec.x + 192)
                if decoded[y][x] != 0
            )
            self.assertGreater(non_zero, 2000, f"Backdrop {spec.enum_name} looks empty")

        # Keyhole spawn at (96, 77) sits on dry stepping-stone islet; cove center (96, 68) is deep water
        self.assertLessEqual(pond_builder.pond_signed_depth(96.0, 77.0), 0.08)
        self.assertGreater(pond_builder.pond_signed_depth(96.0, 68.0), 0.24)
        self.assertEqual(pond_builder.pond_signed_depth(42.0, 28.0), -1.0)

    def test_all_6_landmarks_x_3_tiers_and_companion_sprites_are_disjoint_and_contoured(self) -> None:
        lm_names = tuple(lm.enum_name for lm in pond_builder.LANDMARK_TILE_SPECS)
        self.assertEqual(lm_names, REQUIRED_LANDMARKS)

        sp_names = [sp.enum_name for sp in pond_builder.POND_SPRITE_SPECS]
        for req in REQUIRED_COMPANION_SPRITES:
            self.assertIn(req, sp_names)

        _, _, _, _, _, _, _, decoded = twin_builder.decode_2bpp_png(self.built.png_bytes)
        occupied: set[tuple[int, int]] = set()

        def check_cell(label: str, ox: int, oy: int, sz: int) -> tuple[tuple[int, ...], ...]:
            self.assertGreaterEqual(ox, 0)
            self.assertGreaterEqual(oy, 120)
            self.assertLessEqual(ox + sz, pond_builder.POND_ATLAS_W)
            self.assertLessEqual(oy + sz, pond_builder.POND_ATLAS_H)
            counts = {0: 0, 1: 0, 2: 0, 3: 0}
            for y in range(oy, oy + sz):
                for x in range(ox, ox + sz):
                    self.assertNotIn((x, y), occupied, f"Overlap at ({x},{y}) in {label}")
                    occupied.add((x, y))
                    val = decoded[y][x]
                    counts[val] += 1
                    if x in (ox, ox + sz - 1) or y in (oy, oy + sz - 1):
                        self.assertNotIn(
                            val,
                            (2, 3),
                            f"{label} places foreground code={val} on 1px border ({x - ox},{y - oy})",
                        )
            self.assertGreater(counts[1], 4, f"{label} missing Obsidian contour")
            self.assertGreater(counts[2] + counts[3], 4, f"{label} missing foreground pixels")
            return tuple(tuple(decoded[oy + dy][ox : ox + sz]) for dy in range(sz))

        for lm in pond_builder.LANDMARK_TILE_SPECS:
            tier_snaps = set()
            for tier in (1, 2, 3):
                ox, oy = pond_builder.landmark_cell_xy(lm.landmark_index, tier)
                snap = check_cell(f"{lm.enum_name} Lv.{tier}", ox, oy, 24)
                tier_snaps.add(snap)
            self.assertEqual(
                len(tier_snaps),
                3,
                f"Landmark {lm.enum_name} must have 3 visually distinct tiers",
            )

        for sp in pond_builder.POND_SPRITE_SPECS:
            frame_snaps = set()
            for f in range(sp.frames):
                snap = check_cell(f"{sp.enum_name} f{f}", sp.x + f * sp.size, sp.y, sp.size)
                frame_snaps.add(snap)
            if sp.frames > 1:
                self.assertEqual(
                    len(frame_snaps),
                    sp.frames,
                    f"Multi-frame sprite {sp.enum_name} has duplicate frames",
                )

    def test_generated_kotlin_lut_has_zero_android_imports_or_raw_hex(self) -> None:
        kt = self.built.kotlin_source
        self.assertNotIn("import android.", kt)
        self.assertNotIn("import androidx.", kt)
        self.assertNotIn("Color(0x", kt)


if __name__ == "__main__":
    unittest.main()
