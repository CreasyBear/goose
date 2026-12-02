package com.noop.biohack.twin

import org.junit.Assert.*
import org.junit.Test

class GoosePondSceneProjectionTest {
    @Test fun workedExamplesMatchSpecTable() {
        val cases = listOf(
            listOf(1440,3120,350,0,7,206,446,205,395,78,119,302,120),
            listOf(1080,2340,262,0,5,216,468,216,415,82,125,317,80),
            listOf(1080,2400,262,0,5,216,480,216,427,84,128,326,80),
            listOf(3120,1440,0,300,12,260,120,235,120,22,36,94,200),
            listOf(1000,1000,120,0,5,200,200,200,176,32,53,138,80),
            listOf(1440,3120,0,0,7,206,446,205,445,89,134,338,120),
        )
        for (example in cases) {
            val (w, h, bottom, end) = example
            val p = PondSceneProjection.create(w, h, bottom, end)!!
            assertEquals(example.drop(4), listOf(p.scale, p.columns, p.rows, p.playColumns, p.playRows,
                p.knotRows[1], p.knotRows[2], p.knotRows[3], 40 * p.gooseScale))
        }
    }
    @Test fun knotsAreStrictlyIncreasingForAllAspectRatios() {
        for (w in 120..4000 step 37) for (h in 120..4000 step 37) {
            val p = PondSceneProjection.create(w, h)!!
            assertTrue(p.knotRows.zipWithNext().all { (a, b) -> a < b })
            assertEquals(0, p.knotRows.first())
            assertEquals(p.playRows, p.knotRows.last())
        }
    }

    @Test fun projectThenInverseRoundTripsAtEveryKnotAndAnchor() {
        val slots = PondLandmarkId.entries.map { it.defaultSlot }
        val flora = GoosePondWorldEngine.activeLilypads(PondEcologyTier.HIGH) +
            GoosePondWorldEngine.activeReeds(PondEcologyTier.HIGH)
        val anchors = slots.flatMap { listOf(it.anchorX.toFloat() to it.anchorY.toFloat(), it.standX to it.standY) } +
            flora.map { it.x.toFloat() to it.y.toFloat() } +
            listOf(0, 22, 36, 94, 120).map { 96f to it.toFloat() } +
            listOf(12f to 36f, 180f to 112f)
        for (p in listOf(PondSceneProjection.create(1440, 3120, 350)!!,
            PondSceneProjection.create(3120, 1440, reserveEnd = 300)!!)) {
            for ((x, y) in anchors) {
                val drawn = p.project(x, y)
                val restored = p.inverse(drawn.x / p.scale, drawn.y / p.scale)
                assertEquals(p.projectColumn(x), p.projectColumn(restored.x), 0.501f)
                assertEquals(p.projectRow(y), p.projectRow(restored.y), 0.501f)
            }
        }
    }

    @Test fun gridCoversWindowWithNoLetterbox() {
        for ((width, height) in listOf(1440 to 3120, 2340 to 1080, 191 to 119, 331 to 931)) {
            val p = PondSceneProjection.create(width, height)!!
            assertTrue(width in (p.columns - 1) * p.scale + 1..p.columns * p.scale)
            assertTrue(height in (p.rows - 1) * p.scale + 1..p.rows * p.scale)
        }
    }

    @Test fun playfieldExcludesReserve() {
        val portrait = PondSceneProjection.create(1440, 3120, 350)!!
        val landscape = PondSceneProjection.create(3120, 1440, reserveEnd = 300)!!
        assertTrue(portrait.project(96f, 112f).y < 2770f)
        for (id in PondLandmarkId.entries) {
            val x = id.defaultSlot.anchorX
            val y = id.defaultSlot.anchorY
            assertTrue(portrait.project(x.toFloat(), y.toFloat()).y < 2770f)
            assertTrue(landscape.project(x.toFloat(), y.toFloat()).x < 2820f)
        }
    }

    @Test fun quadsAreIntegerSquareMultiples() {
        val p = PondSceneProjection.create(1440, 3120, 350)!!
        val anchor = p.project(96f, 62f)
        for (size in PondSpriteTile.entries.map { it.sizePx } + GoosePondAtlasLut.LANDMARK_CELL_PX) {
            val box = PondSceneRect.centered(anchor, p.scale * size)
            assertEquals(p.scale * size, box.width)
            assertEquals(box.width, box.height)
            assertEquals(0, box.left % p.scale)
            assertEquals(0, box.top % p.scale)
        }
    }

    @Test fun zeroAndTinyWindowsAreSafe() {
        assertNull(PondSceneProjection.create(0, 0))
        assertEquals(1, PondSceneProjection.create(191, 119)!!.scale)
        val tiny = PondSceneProjection.create(1, 4)!!
        assertEquals(4, GoosePondBackdropRaster.rasterize(tiny, false).size)
    }

    @Test fun skyAndOutOfPlayfieldCellsRejectTaps() {
        val p = PondSceneProjection.create(1000, 1000, 120, 60)!!
        val goose = PondSceneRect(0, 0, 1000, 1000)
        for (point in listOf(PondScenePoint(5f, 20f), PondScenePoint(30f, 880f), PondScenePoint(941f, 300f))) {
            assertNull(p.classify(point, 48f, goose, emptyList(), emptyList()))
        }
    }

    @Test fun hitPriorityIsGooseThenCameoThenLandmarkThenGround() {
        val p = PondSceneProjection.create(192, 120)!!
        val tap = PondScenePoint(80f, 60f)
        val box = PondSceneRect(75, 55, 12, 12)
        val away = PondSceneRect(0, 0, 2, 2)
        val landmarks = PondLandmarkId.entries.take(2).mapIndexed { i, id ->
            PondLandmarkHitBox(id, PondScenePoint(77f + 2 * i, 60f), box)
        }
        assertEquals(PondSceneHit.Goose, p.classify(tap, 48f, box, listOf(box), landmarks))
        assertEquals(PondSceneHit.Cameo, p.classify(tap, 48f, away, listOf(box), landmarks))
        assertEquals(PondSceneHit.Landmark(landmarks.last().id), p.classify(tap, 48f, away, emptyList(), landmarks))
        assertEquals(PondSceneHit.Ground(tap), p.classify(tap, 48f, away, emptyList(), emptyList()))
    }

    @Test fun minimumTouchRectIs48Dp() {
        val box = PondSceneRect(98, 98, 4, 4)
        assertTrue(box.contains(PondScenePoint(76f, 76f), 48f))
        assertTrue(box.contains(PondScenePoint(123.9f, 123.9f), 48f))
        assertFalse(box.contains(PondScenePoint(124f, 100f), 48f))
    }

    @Test fun swimDepthAgreesOnBothSidesOfFoamLine() {
        val p = PondSceneProjection.create(1080, 2340, 262)!!
        val shoreProfile = (p.horizonRow until p.playRows).map { row ->
            val point = p.worldAtCell(p.playColumns / 2, row)
            val depth = GoosePondBackdropRaster.signedDepthAt(p, p.playColumns / 2, row)
            assertEquals(depth > GoosePondWorldEngine.SWIM_DEPTH_THRESHOLD,
                GoosePondWorldEngine.isGooseSwimmingAt(point.x, point.y))
            depth
        }
        assertTrue(shoreProfile.any { it <= 0f })
        assertTrue(shoreProfile.any { it in 0f..0.055f })
        assertTrue(shoreProfile.any { it > GoosePondWorldEngine.SWIM_DEPTH_THRESHOLD })
    }
}
