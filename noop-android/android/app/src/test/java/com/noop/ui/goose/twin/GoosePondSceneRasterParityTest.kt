package com.noop.ui.goose.twin

import com.noop.biohack.twin.GoosePondBackdropRaster
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.PondSceneProjection
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
}
