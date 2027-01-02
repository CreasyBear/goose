package com.noop.biohack.twin

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GooseTwinAtlasLutTest {

    @Test
    fun atlasDimensionsAndSha256FormatAreValid() {
        assertEquals(480, GooseTwinAtlasLut.ATLAS_WIDTH)
        assertEquals(336, GooseTwinAtlasLut.ATLAS_HEIGHT)
        assertEquals(96, GooseTwinAtlasLut.BACKDROP_CELL_PX)
        assertEquals(40, GooseTwinAtlasLut.CHAR_CELL_PX)
        assertTrue(
            "ATLAS_SHA256 must be 64 lowercase hex characters",
            Regex("^[0-9a-f]{64}$").matches(GooseTwinAtlasLut.ATLAS_SHA256),
        )
        assertEquals(48, GooseTwinAtlasLut.GOOSE_V1_SOCKET_WORDS.size)
    }

    @Test
    fun allBackdropsResolveInsideBand0WithoutOverlap() {
        assertEquals(5, TwinBackdrop.entries.size)
        val seenX = mutableSetOf<Int>()
        for (bd in TwinBackdrop.entries) {
            val rect = GooseTwinAtlasLut.backdropUvRect(bd)
            val x = GooseTwinAtlasLut.uvX(rect)
            val y = GooseTwinAtlasLut.uvY(rect)
            val w = GooseTwinAtlasLut.uvWidth(rect)
            val h = GooseTwinAtlasLut.uvHeight(rect)

            assertEquals(GooseTwinAtlasLut.backdropSrcX(bd), x)
            assertEquals(GooseTwinAtlasLut.backdropSrcY(bd), y)
            assertEquals(96, w)
            assertEquals(96, h)
            assertEquals(0, y)
            assertTrue("Backdrop $bd out of X bounds", x >= 0 && x + w <= GooseTwinAtlasLut.ATLAS_WIDTH)
            assertTrue("Backdrop $bd out of Y bounds", y >= 0 && y + h <= 96)
            assertTrue("Duplicate backdrop X=$x for $bd", seenX.add(x))
        }
    }

    @Test
    fun allBaseAnimsResolveInsideBand1AndWrapFramesSafely() {
        val requiredStarterLoops = listOf(
            TwinBaseAnim.IDLE_PERCH,
            TwinBaseAnim.WADDLE,
            TwinBaseAnim.Z4_Z5_SPRINT,
            TwinBaseAnim.POST_MEAL_PECK_GULP,
            TwinBaseAnim.SLEEP_LOAF,
            TwinBaseAnim.BATEMAN_WIRED_EYE,
            TwinBaseAnim.BREATHWORK_FLOAT,
            TwinBaseAnim.HONK_JUMP,
            TwinBaseAnim.OFF_WRIST_SIGNPOST,
        )
        assertTrue(TwinBaseAnim.entries.containsAll(requiredStarterLoops))
        assertFalse(TwinBaseAnim.OFF_WRIST_SIGNPOST.isGoosePresent)
        assertTrue(TwinBaseAnim.IDLE_PERCH.isGoosePresent)
        assertTrue(TwinBaseAnim.IDLE_PERCH.latchIdle)

        val seenCells = mutableSetOf<Pair<Int, Int>>()
        for (anim in TwinBaseAnim.entries) {
            for (f in 0 until anim.frameCount) {
                val rect = GooseTwinAtlasLut.animUvRect(anim, f)
                val x = GooseTwinAtlasLut.uvX(rect)
                val y = GooseTwinAtlasLut.uvY(rect)
                val w = GooseTwinAtlasLut.uvWidth(rect)
                val h = GooseTwinAtlasLut.uvHeight(rect)

                assertEquals(GooseTwinAtlasLut.animSrcX(anim, f), x)
                assertEquals(GooseTwinAtlasLut.animSrcY(anim, f), y)
                assertEquals(40, w)
                assertEquals(40, h)
                assertTrue("Anim $anim f$f X=$x out of bounds", x >= 0 && x + w <= GooseTwinAtlasLut.ATLAS_WIDTH)
                assertTrue("Anim $anim f$f Y=$y out of Band 1", y >= 96 && y + h <= 256)
                assertTrue("Duplicate anim cell ($x,$y)", seenCells.add(x to y))

                // Negative and wrapped frame numbers must map identically to f
                assertEquals(rect, GooseTwinAtlasLut.animUvRect(anim, f + anim.frameCount * 3))
                assertEquals(rect, GooseTwinAtlasLut.animUvRect(anim, f - anim.frameCount))
            }
        }
    }

    @Test
    fun allPropsAndAmbientFxResolveInsideBands2And3WithoutOverlap() {
        val occupied = mutableSetOf<Int>()

        for (prop in TwinProp.entries) {
            val frames = GooseTwinAtlasLut.propFrameCount(prop)
            val sz = GooseTwinAtlasLut.propSizePx(prop)
            val socket = GooseTwinAtlasLut.propSocket(prop)
            assertTrue("Prop $prop invalid frame count $frames", frames in 1..4)
            assertTrue("Prop $prop invalid size $sz", sz in setOf(12, 16, 24))
            assertTrue("Prop $prop invalid socket $socket", socket in TwinSocket.entries)

            for (f in 0 until frames) {
                val rect = GooseTwinAtlasLut.propUvRect(prop, f)
                val x = GooseTwinAtlasLut.uvX(rect)
                val y = GooseTwinAtlasLut.uvY(rect)
                val w = GooseTwinAtlasLut.uvWidth(rect)
                val h = GooseTwinAtlasLut.uvHeight(rect)

                assertEquals(GooseTwinAtlasLut.propSrcX(prop, f), x)
                assertEquals(GooseTwinAtlasLut.propSrcY(prop), y)
                assertEquals(sz, w)
                assertEquals(sz, h)
                assertTrue("Prop $prop f$f X out of bounds", x >= 0 && x + w <= GooseTwinAtlasLut.ATLAS_WIDTH)
                assertTrue("Prop $prop f$f Y out of Bands 2-3", y >= 256 && y + h <= GooseTwinAtlasLut.ATLAS_HEIGHT)
                assertEquals(rect, GooseTwinAtlasLut.propUvRect(prop, f - frames))

                for (py in y until y + h) {
                    for (px in x until x + w) {
                        val key = py * GooseTwinAtlasLut.ATLAS_WIDTH + px
                        assertTrue("Pixel overlap at ($px,$py) in prop $prop f$f", occupied.add(key))
                    }
                }
            }
        }

        for (fx in TwinAmbientFx.entries) {
            for (f in 0 until fx.frameCount) {
                val rect = GooseTwinAtlasLut.ambientFxUvRect(fx, f)
                val x = GooseTwinAtlasLut.uvX(rect)
                val y = GooseTwinAtlasLut.uvY(rect)
                val w = GooseTwinAtlasLut.uvWidth(rect)
                val h = GooseTwinAtlasLut.uvHeight(rect)

                assertEquals(fx.sizePx, w)
                assertEquals(fx.sizePx, h)
                assertTrue("FX $fx f$f out of bounds", x >= 0 && x + w <= GooseTwinAtlasLut.ATLAS_WIDTH)
                assertTrue("FX $fx f$f Y out of Band 2", y >= 256 && y + h <= GooseTwinAtlasLut.ATLAS_HEIGHT)
                for (py in y until y + h) {
                    for (px in x until x + w) {
                        val key = py * GooseTwinAtlasLut.ATLAS_WIDTH + px
                        assertTrue("Pixel overlap at ($px,$py) in FX $fx f$f", occupied.add(key))
                    }
                }
            }
        }
    }

    @Test
    fun socketBitfieldRoundTripIsExactAcrossFullDomainIncludingSignBit() {
        val testCases = listOf(
            // Minimum bounds + headPitch=0, footPhase=0
            intArrayOf(4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 0, 0),
            // Maximum bounds + headPitch=3, footPhase=3 (sets bits 62..63 -> negative signed Long!)
            intArrayOf(35, 35, 35, 35, 35, 35, 35, 35, 35, 35, 35, 35, 3, 3),
            // Distinct prime-ish coords + footPhase=2 (sets bit 63 -> Long.MIN_VALUE sign bit)
            intArrayOf(22, 9, 28, 11, 17, 23, 19, 35, 18, 31, 11, 8, 1, 2),
            // Alternating extremes
            intArrayOf(4, 35, 35, 4, 5, 34, 34, 5, 10, 29, 29, 10, 2, 1),
        )

        for (tc in testCases) {
            val word = GooseTwinAtlasLut.packSocketWord(
                headX = tc[0], headY = tc[1],
                beakX = tc[2], beakY = tc[3],
                backX = tc[4], backY = tc[5],
                feetX = tc[6], feetY = tc[7],
                mountX = tc[8], mountY = tc[9],
                auraX = tc[10], auraY = tc[11],
                headPitch = tc[12],
                footPhase = tc[13],
            )
            assertEquals(tc[0], GooseTwinAtlasLut.socketX(word, TwinSocket.HEAD))
            assertEquals(tc[1], GooseTwinAtlasLut.socketY(word, TwinSocket.HEAD))
            assertEquals(tc[2], GooseTwinAtlasLut.socketX(word, TwinSocket.BEAK))
            assertEquals(tc[3], GooseTwinAtlasLut.socketY(word, TwinSocket.BEAK))
            assertEquals(tc[4], GooseTwinAtlasLut.socketX(word, TwinSocket.BACK))
            assertEquals(tc[5], GooseTwinAtlasLut.socketY(word, TwinSocket.BACK))
            assertEquals(tc[6], GooseTwinAtlasLut.socketX(word, TwinSocket.FEET))
            assertEquals(tc[7], GooseTwinAtlasLut.socketY(word, TwinSocket.FEET))
            assertEquals(tc[8], GooseTwinAtlasLut.socketX(word, TwinSocket.MOUNT))
            assertEquals(tc[9], GooseTwinAtlasLut.socketY(word, TwinSocket.MOUNT))
            assertEquals(tc[10], GooseTwinAtlasLut.socketX(word, TwinSocket.AURA))
            assertEquals(tc[11], GooseTwinAtlasLut.socketY(word, TwinSocket.AURA))
            assertEquals(tc[12], GooseTwinAtlasLut.headPitch(word))
            assertEquals(tc[13], GooseTwinAtlasLut.footPhase(word))
        }
    }

    @Test
    fun allGeneratedSocketWordsAreWithinSafeBoundsAndPreventPortholeClipping() {
        for (anim in TwinBaseAnim.entries) {
            for (f in 0 until anim.frameCount) {
                val word = GooseTwinAtlasLut.socketWord(anim, f)
                val pitch = GooseTwinAtlasLut.headPitch(word)
                val foot = GooseTwinAtlasLut.footPhase(word)
                assertTrue("Invalid headPitch=$pitch for $anim f$f", pitch in 0..3)
                assertTrue("Invalid footPhase=$foot for $anim f$f", foot in 0..3)

                for (socket in TwinSocket.entries) {
                    val sx = GooseTwinAtlasLut.socketX(word, socket)
                    val sy = GooseTwinAtlasLut.socketY(word, socket)
                    assertTrue(
                        "$anim f$f $socket x=$sx out of [4..35]",
                        sx in GooseTwinAtlasLut.SOCKET_COORD_MIN..GooseTwinAtlasLut.SOCKET_COORD_MAX,
                    )
                    assertTrue(
                        "$anim f$f $socket y=$sy out of [4..35]",
                        sy in GooseTwinAtlasLut.SOCKET_COORD_MIN..GooseTwinAtlasLut.SOCKET_COORD_MAX,
                    )
                }

                // Every composited prop quad must stay well inside the 96x96 porthole (dst=(28,36))
                if (anim.isGoosePresent) {
                    for (prop in TwinProp.entries) {
                        val sock = GooseTwinAtlasLut.propSocket(prop)
                        val sz = GooseTwinAtlasLut.propSizePx(prop)
                        val left = 28 + GooseTwinAtlasLut.socketX(word, sock) - sz / 2 + prop.offsetX
                        val top = 36 + GooseTwinAtlasLut.socketY(word, sock) - sz / 2 + prop.offsetY
                        assertTrue(
                            "Prop $prop clips porthole X on $anim f$f: [$left..${left + sz}]",
                            left >= 4 && left + sz <= 92,
                        )
                        assertTrue(
                            "Prop $prop clips porthole Y on $anim f$f: [$top..${top + sz}]",
                            top >= 18 && top + sz <= 92,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun onDiskDrawableNodpiAtlasMatchesGoldenSha256And2bppHeader() {
        // Resolve sibling :app drawable-nodpi resource from :biohack-core working directory
        val candidates = listOf(
            File("../app/src/main/res/drawable-nodpi/goose_twin_atlas.png"),
            File("noop-android/android/app/src/main/res/drawable-nodpi/goose_twin_atlas.png"),
        )
        val atlasFile = candidates.firstOrNull { it.isFile }
        assertTrue("Expected goose_twin_atlas.png in drawable-nodpi/", atlasFile != null)
        val bytes = atlasFile!!.readBytes()

        assertTrue("Atlas PNG exceeds 15 KB budget: ${bytes.size} B", bytes.size <= 15_360)

        // Verify ISO PNG signature and IHDR (480x336, bitDepth=2, colorType=3)
        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertTrue(bytes.copyOfRange(0, 8).contentEquals(pngMagic))
        assertEquals("IHDR", String(bytes, 12, 4, Charsets.US_ASCII))
        val ihdr = ByteBuffer.wrap(bytes, 16, 13).order(ByteOrder.BIG_ENDIAN)
        assertEquals(GooseTwinAtlasLut.ATLAS_WIDTH, ihdr.int)
        assertEquals(GooseTwinAtlasLut.ATLAS_HEIGHT, ihdr.int)
        assertEquals(2, ihdr.get().toInt() and 0xFF)
        assertEquals(3, ihdr.get().toInt() and 0xFF)

        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals(GooseTwinAtlasLut.ATLAS_SHA256, sha256)
    }
}
