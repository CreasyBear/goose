package com.noop.biohack.twin

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoosePondAtlasLutTest {

    @Test
    fun pondAtlasDimensionsKeyholeGeometryAndSha256FormatAreValid() {
        assertEquals(384, GoosePondAtlasLut.POND_ATLAS_WIDTH)
        assertEquals(192, GoosePondAtlasLut.POND_ATLAS_HEIGHT)
        assertEquals(192, GoosePondAtlasLut.POND_WORLD_WIDTH_PX)
        assertEquals(120, GoosePondAtlasLut.POND_WORLD_HEIGHT_PX)
        assertEquals(48, GoosePondAtlasLut.KEYHOLE_SRC_X)
        assertEquals(12, GoosePondAtlasLut.KEYHOLE_SRC_Y)
        assertEquals(96, GoosePondAtlasLut.KEYHOLE_SIZE_PX)
        assertTrue(
            "POND_ATLAS_SHA256 must be 64 lowercase hex characters",
            Regex("^[0-9a-f]{64}$").matches(GoosePondAtlasLut.POND_ATLAS_SHA256),
        )
    }

    @Test
    fun dayAndNightPondBackdropsResolveInsideBand0WithoutOverlap() {
        assertEquals(2, PondBackdropTile.entries.size)
        assertFalse(PondBackdropTile.DAY_POND.isNight)
        assertTrue(PondBackdropTile.NIGHT_POND.isNight)

        val dayRect = GoosePondAtlasLut.backdropUvRect(PondBackdropTile.DAY_POND)
        val nightRect = GoosePondAtlasLut.backdropUvRect(PondBackdropTile.NIGHT_POND)

        assertEquals(0, GooseTwinAtlasLut.uvX(dayRect))
        assertEquals(0, GooseTwinAtlasLut.uvY(dayRect))
        assertEquals(192, GooseTwinAtlasLut.uvWidth(dayRect))
        assertEquals(120, GooseTwinAtlasLut.uvHeight(dayRect))

        assertEquals(192, GooseTwinAtlasLut.uvX(nightRect))
        assertEquals(0, GooseTwinAtlasLut.uvY(nightRect))
        assertEquals(192, GooseTwinAtlasLut.uvWidth(nightRect))
        assertEquals(120, GooseTwinAtlasLut.uvHeight(nightRect))
    }

    @Test
    fun allSixLandmarksAcrossThreeTiersAndCompanionSpritesResolveWithoutPixelOverlap() {
        val expectedLandmarks = setOf(
            PondLandmarkTile.MOON_SHRINE,
            PondLandmarkTile.ESPRESSO_SHACK,
            PondLandmarkTile.SAILING_PIER,
            PondLandmarkTile.COZY_CAMPFIRE,
            PondLandmarkTile.CEDAR_TRACK,
            PondLandmarkTile.LAB_GREENHOUSE,
        )
        assertEquals(expectedLandmarks, PondLandmarkTile.entries.toSet())
        assertTrue(PondSpriteTile.entries.contains(PondSpriteTile.PERTH_BLACK_SWAN))
        assertTrue(PondSpriteTile.entries.contains(PondSpriteTile.LILYPAD_FROG))
        assertTrue(PondSpriteTile.entries.contains(PondSpriteTile.TAP_WATER_RIPPLE))

        val occupied = HashSet<Int>()

        for (tile in PondLandmarkTile.entries) {
            for (tier in 1..3) {
                val rect = GoosePondAtlasLut.landmarkUvRect(tile, tier)
                val x = GooseTwinAtlasLut.uvX(rect)
                val y = GooseTwinAtlasLut.uvY(rect)
                val w = GooseTwinAtlasLut.uvWidth(rect)
                val h = GooseTwinAtlasLut.uvHeight(rect)
                assertEquals(24, w)
                assertEquals(24, h)
                assertTrue("Landmark $tile Lv.$tier out of X bounds", x >= 0 && x + w <= GoosePondAtlasLut.POND_ATLAS_WIDTH)
                assertTrue("Landmark $tile Lv.$tier out of Band 1", y >= 120 && y + h <= 168)

                for (py in y until y + h) {
                    for (px in x until x + w) {
                        assertTrue("Pixel overlap at ($px,$py) in $tile Lv.$tier", occupied.add(py * 384 + px))
                    }
                }
            }
            // Out-of-range tier inputs clamp cleanly to [1..3]
            assertEquals(GoosePondAtlasLut.landmarkUvRect(tile, 1), GoosePondAtlasLut.landmarkUvRect(tile, 0))
            assertEquals(GoosePondAtlasLut.landmarkUvRect(tile, 3), GoosePondAtlasLut.landmarkUvRect(tile, 99))
        }

        for (sp in PondSpriteTile.entries) {
            for (f in 0 until sp.frameCount) {
                val rect = GoosePondAtlasLut.spriteUvRect(sp, f)
                val x = GooseTwinAtlasLut.uvX(rect)
                val y = GooseTwinAtlasLut.uvY(rect)
                val w = GooseTwinAtlasLut.uvWidth(rect)
                val h = GooseTwinAtlasLut.uvHeight(rect)
                assertEquals(sp.sizePx, w)
                assertEquals(sp.sizePx, h)
                assertTrue("Sprite $sp f$f out of X bounds", x >= 0 && x + w <= GoosePondAtlasLut.POND_ATLAS_WIDTH)
                assertTrue("Sprite $sp f$f out of Y bounds", y >= 120 && y + h <= GoosePondAtlasLut.POND_ATLAS_HEIGHT)
                assertEquals(rect, GoosePondAtlasLut.spriteUvRect(sp, f + sp.frameCount * 2))
                assertEquals(rect, GoosePondAtlasLut.spriteUvRect(sp, f - sp.frameCount))

                for (py in y until y + h) {
                    for (px in x until x + w) {
                        assertTrue("Pixel overlap at ($px,$py) in sprite $sp f$f", occupied.add(py * 384 + px))
                    }
                }
            }
        }
    }

    @Test
    fun onDiskPondTilesPngMatchesGoldenSha256And2bppHeaderAndStaysUnder6Kb() {
        val candidates = listOf(
            File("../app/src/main/res/drawable-nodpi/goose_pond_tiles.png"),
            File("noop-android/android/app/src/main/res/drawable-nodpi/goose_pond_tiles.png"),
        )
        val pngFile = candidates.firstOrNull { it.isFile }
        assertTrue("Expected goose_pond_tiles.png in drawable-nodpi/", pngFile != null)
        val bytes = pngFile!!.readBytes()

        assertTrue("Pond tile PNG exceeds 6 KB budget: ${bytes.size} B", bytes.size <= 6_144)

        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertTrue(bytes.copyOfRange(0, 8).contentEquals(pngMagic))
        assertEquals("IHDR", String(bytes, 12, 4, Charsets.US_ASCII))
        val ihdr = ByteBuffer.wrap(bytes, 16, 13).order(ByteOrder.BIG_ENDIAN)
        assertEquals(GoosePondAtlasLut.POND_ATLAS_WIDTH, ihdr.int)
        assertEquals(GoosePondAtlasLut.POND_ATLAS_HEIGHT, ihdr.int)
        assertEquals(2, ihdr.get().toInt() and 0xFF)
        assertEquals(3, ihdr.get().toInt() and 0xFF)

        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals(GoosePondAtlasLut.POND_ATLAS_SHA256, sha256)
    }
}
