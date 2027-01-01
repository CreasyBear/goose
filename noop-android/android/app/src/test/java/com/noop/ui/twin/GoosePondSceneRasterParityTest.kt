package com.noop.ui.twin

import com.noop.ui.designsystem.GooseDarkTokens

import com.noop.biohack.twin.GoosePondBackdropRaster
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkStatus
import com.noop.biohack.twin.PondSceneProjection
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GoosePondSceneRasterParityTest {
    @Test fun identityProjectionReproducesShippedBackdrop() {
        val relative = "src/main/res/drawable-nodpi/goose_pond_tiles.png"
        val atlas = listOf(File(relative), File("app", relative),
            File("noop-android/android/app", relative)).first(File::isFile)
        // Android unit-test compilation hides java.desktop, which the host JVM supplies at runtime.
        val image = Class.forName("javax.imageio.ImageIO").getMethod("read", File::class.java).invoke(null, atlas)
        val raster = Class.forName("java.awt.image.RenderedImage").getMethod("getData").invoke(image)
        val int = Int::class.javaPrimitiveType
        val samples = Class.forName("java.awt.image.Raster")
            .getMethod("getSamples", int, int, int, int, int, IntArray::class.java)
            .invoke(raster, 0, 0, 384, 120, 0, null) as IntArray
        val p = PondSceneProjection.create(192 * 4, 120 * 4)!!
        for (night in listOf(false, true)) {
            val offset = if (night) 192 else 0
            val expected = ByteArray(192 * 120) { i ->
                samples[i / 192 * 384 + offset + i % 192].toByte()
            }
            assertArrayEquals(if (night) "Night" else "Day", expected, GoosePondBackdropRaster.rasterize(p, night))
        }
    }

    @Test fun ditherPhaseUsesOutputGrid() {
        val p = PondSceneProjection.create(1440, 3120, 350)!!
        val raster = GoosePondBackdropRaster.rasterize(p, false)
        val firstBankBlock = (p.playRows + 3) / 4 * 4
        val pattern = (0..3).map { row ->
            (0..3).map { column -> raster[(row + firstBankBlock) * p.columns + column].toInt() }
        }
        assertEquals(listOf(listOf(1, 0, 1, 0), listOf(0, 0, 0, 0),
            listOf(1, 0, 1, 0), listOf(0, 0, 0, 0)), pattern)
    }

    @Test fun tallRasterKeepsWaterInsideProjectedShoreline() {
        val p = PondSceneProjection.create(1440, 3120, 350)!!
        for (row in 0 until p.rows) for (column in 0 until p.columns) {
            val point = p.worldAtCell(column, row)
            val water = p.isPlayable(column, row) && GoosePondWorldEngine.pondSignedDepth(point.x, point.y) > 0f
            assertEquals(water, GoosePondBackdropRaster.signedDepthAt(p, column, row) > 0f)
        }
    }

    @Test fun bioluminescentRipplesAndLeicaReticlesRespectCompoundTintAndReducedMotion() {
        val tokens = GooseDarkTokens
        val caffeineTint = tokens.compoundPalette[1]
        assertEquals(caffeineTint, resolvePondRippleTint(tokens, caffeineTint, mono = false))
        assertEquals(tokens.contentPrimary, resolvePondRippleTint(tokens, caffeineTint, mono = true))
        assertNotEquals(caffeineTint, resolvePondRippleTint(tokens, caffeineTint, mono = true))

        val pStart = pondRippleProgress(GoosePondWorldEngine.TAP_RIPPLE_TICKS)
        val pEnd = pondRippleProgress(0)
        assertEquals(0f, pStart, 1e-5f)
        assertEquals(1f, pEnd, 1e-5f)
        assertTrue(pondRippleAlpha(pStart, reducedMotion = false) > pondRippleAlpha(pEnd, reducedMotion = false))
        assertEquals(
            pondRippleAlpha(pStart, reducedMotion = true),
            pondRippleAlpha(pEnd, reducedMotion = true),
            1e-5f,
        )

        val locked = PondLandmarkStatus(PondLandmarkId.MOON_SHRINE, tier = 0, metricSummary = "", plaqueCopy = "")
        val unlocked = PondLandmarkStatus(PondLandmarkId.MOON_SHRINE, tier = 1, metricSummary = "", plaqueCopy = "")
        assertEquals(
            PondReticleMode.SURVEY_LOCKED,
            resolveLandmarkReticleMode(PondLandmarkId.MOON_SHRINE, locked, null, null, null),
        )
        assertEquals(
            PondReticleMode.NONE,
            resolveLandmarkReticleMode(PondLandmarkId.MOON_SHRINE, unlocked, null, null, null),
        )
        assertEquals(
            PondReticleMode.FOCUSED,
            resolveLandmarkReticleMode(PondLandmarkId.MOON_SHRINE, unlocked, PondLandmarkId.MOON_SHRINE, null, null),
        )
        assertEquals(
            PondReticleMode.FOCUSED,
            resolveLandmarkReticleMode(PondLandmarkId.MOON_SHRINE, locked, null, PondLandmarkId.MOON_SHRINE, null),
        )
        assertEquals(
            pondReticleAlpha(PondReticleMode.FOCUSED, tick = 0, reducedMotion = true),
            pondReticleAlpha(PondReticleMode.FOCUSED, tick = 9, reducedMotion = true),
            1e-5f,
        )
    }

    @Test fun obsidianTerrainBakerEnforcesSafeTopInsetAndLowLuminanceStippleCeiling() {
        val tokens = GooseDarkTokens
        val rippleTint = tokens.compoundPalette[1]
        val projections = listOf(
            PondSceneProjection.create(192 * 4, 120 * 4)!!,
            PondSceneProjection.create(1440, 3120, 350)!!,
        )
        for (p in projections) {
            val topSafeRows = (72 + p.scale - 1) / p.scale
            for (night in listOf(true, false)) {
                val codes = GoosePondBackdropRaster.rasterize(p, night)
                for (mono in listOf(true, false)) {
                    for (pureOled in listOf(true, false)) {
                        val baked = bakeObsidianPondTerrainArgb(
                            projection = p,
                            codes = codes,
                            isNight = night,
                            mono = mono,
                            pureOled = pureOled,
                            topSafeRows = topSafeRows,
                            tokens = tokens,
                            rippleTint = rippleTint,
                        )
                        assertEquals(p.columns * p.rows, baked.size)

                        for (row in 0 until topSafeRows.coerceAtMost(p.rows)) {
                            for (col in 0 until p.columns) {
                                assertEquals(
                                    "Expected 0 transparent pixel in top safe bar row=$row col=$col",
                                    0,
                                    baked[row * p.columns + col],
                                )
                            }
                        }

                        val nonVoidCount = baked.count { (it ushr 24) != 0 }
                        val ratio = nonVoidCount.toDouble() / baked.size.toDouble()
                        assertTrue(
                            "Expected <= 12% non-void stipple (got ${(ratio * 100.0)}% for night=$night mono=$mono pureOled=$pureOled)",
                            ratio <= 0.12,
                        )

                        var interiorWater = 0
                        var interiorCrests = 0
                        var shorelineLit = 0
                        for (row in (p.horizonRow + 1) until p.playRows) {
                            for (col in 0 until p.playColumns) {
                                val pt = p.worldAtCell(col, row)
                                val depth = GoosePondWorldEngine.pondSignedDepth(pt.x, pt.y)
                                val px = baked[row * p.columns + col]
                                if (depth > 0.075f) {
                                    interiorWater++
                                    if ((px ushr 24) != 0) interiorCrests++
                                } else if (depth in 0.001f..0.075f && (px ushr 24) != 0) {
                                    shorelineLit++
                                }
                            }
                        }
                        if (interiorWater > 0) {
                            val crestRatio = interiorCrests.toDouble() / interiorWater.toDouble()
                            assertTrue(
                                "Expected interior wave crests <= 5% (got ${crestRatio * 100.0}%)",
                                crestRatio <= 0.05,
                            )
                        }
                        if (topSafeRows < p.horizonRow) {
                            assertTrue("Expected subtle shoreline caustics", shorelineLit > 0)
                        }
                    }
                }
            }
        }
    }

    @Test fun ambientLagoonAlphaAndFirefliesRespectPureOledAndReducedMotion() {
        for (tick in 0..40) {
            assertEquals(0f, resolveLagoonBloomAlpha(tick, mono = false, pureOled = true, reducedMotion = false), 1e-6f)
            assertTrue(resolveLagoonBloomAlpha(tick, mono = false, pureOled = false, reducedMotion = false) <= 0.09f)
            assertTrue(resolveLagoonBloomAlpha(tick, mono = true, pureOled = false, reducedMotion = false) <= 0.09f)
        }
        assertEquals(
            resolveLagoonBloomAlpha(0, mono = false, pureOled = false, reducedMotion = true),
            resolveLagoonBloomAlpha(17, mono = false, pureOled = false, reducedMotion = true),
            1e-6f,
        )

        assertTrue("Firefly count must stay within 6..10", POND_FIREFLY_COUNT in 6..10)
        for (i in 0 until POND_FIREFLY_COUNT) {
            assertEquals(
                resolveShorelineFireflyX(i, 0, reducedMotion = true),
                resolveShorelineFireflyX(i, 19, reducedMotion = true),
                1e-5f,
            )
            assertEquals(
                resolveShorelineFireflyY(i, 0, reducedMotion = true),
                resolveShorelineFireflyY(i, 19, reducedMotion = true),
                1e-5f,
            )
            assertEquals(
                resolveShorelineFireflyAlpha(i, 0, reducedMotion = true),
                resolveShorelineFireflyAlpha(i, 19, reducedMotion = true),
                1e-5f,
            )
        }
        val movedX = (0 until POND_FIREFLY_COUNT).any {
            kotlin.math.abs(resolveShorelineFireflyX(it, 7, reducedMotion = false) - resolveShorelineFireflyX(it, 0, reducedMotion = false)) > 0.05f
        }
        assertTrue("Non-reduced-motion fireflies should drift gently on worldTick", movedX)
    }
}
