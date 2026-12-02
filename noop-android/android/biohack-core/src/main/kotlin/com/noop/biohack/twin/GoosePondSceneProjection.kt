package com.noop.biohack.twin

import kotlin.math.floor
import kotlin.math.roundToInt

data class PondScenePoint(val x: Float, val y: Float)

data class PondSceneRect(val left: Int, val top: Int, val width: Int, val height: Int) {
    fun contains(point: PondScenePoint, minimum: Float): Boolean {
        val dx = (minimum - width).coerceAtLeast(0f) / 2
        val dy = (minimum - height).coerceAtLeast(0f) / 2
        return point.x >= left - dx && point.x < left + width + dx &&
            point.y >= top - dy && point.y < top + height + dy
    }

    companion object {
        fun centered(anchor: PondScenePoint, size: Int): PondSceneRect =
            PondSceneRect(anchor.x.roundToInt() - size / 2, anchor.y.roundToInt() - size / 2, size, size)
    }
}

sealed interface PondSceneHit {
    data object Goose : PondSceneHit
    data object Cameo : PondSceneHit
    data class Landmark(val id: PondLandmarkId) : PondSceneHit
    data class Ground(val point: PondScenePoint) : PondSceneHit
}

data class PondLandmarkHitBox(val id: PondLandmarkId, val anchor: PondScenePoint, val rect: PondSceneRect)

/** All geometry is in physical pixels except the logical grid and world coordinates. */
data class PondSceneProjection private constructor(
    val scale: Int,
    val columns: Int,
    val rows: Int,
    val playColumns: Int,
    val playRows: Int,
    val tallBlend: Double,
    val knotRows: List<Int>,
) {
    val gooseScale: Int get() = (0.45f * scale).roundToInt().coerceAtLeast(1)
    val horizonRow: Int get() = knotRows[1]

    fun project(x: Float, y: Float): PondScenePoint =
        PondScenePoint(projectColumn(x).roundToInt().toFloat() * scale, projectRow(y).roundToInt().toFloat() * scale)

    fun projectColumn(x: Float): Float = x * playColumns / WORLD_WIDTH

    fun projectRow(y: Float): Float {
        val i = segment(y, WORLD_Y)
        return interpolate(y, WORLD_Y[i], WORLD_Y[i + 1], knotRows[i], knotRows[i + 1])
    }

    fun inverse(column: Float, row: Float): PondScenePoint {
        val i = segment(row, knotRows)
        return PondScenePoint(
            column * WORLD_WIDTH / playColumns,
            interpolate(row, knotRows[i], knotRows[i + 1], WORLD_Y[i], WORLD_Y[i + 1]),
        )
    }

    // Atlas samples are indexed by texel center: world (0, 0) is the center of the first texel.
    fun worldAtCell(column: Int, row: Int): PondScenePoint = inverse(column + 0.5f, row + 0.5f).let {
        PondScenePoint(it.x - 0.5f, it.y - 0.5f)
    }

    fun isPlayable(column: Int, row: Int): Boolean =
        column in 0 until playColumns && row in horizonRow until playRows

    fun cellAt(point: PondScenePoint): Pair<Int, Int> =
        floor(point.x / scale).toInt() to floor(point.y / scale).toInt()

    fun classify(
        point: PondScenePoint,
        minimumTouchPx: Float,
        goose: PondSceneRect,
        cameos: List<PondSceneRect>,
        landmarks: List<PondLandmarkHitBox>,
    ): PondSceneHit? {
        if (!point.x.isFinite() || !point.y.isFinite()) return null
        val (column, row) = cellAt(point)
        if (!isPlayable(column, row)) return null
        if (goose.contains(point, minimumTouchPx)) return PondSceneHit.Goose
        if (cameos.any { it.contains(point, minimumTouchPx) }) return PondSceneHit.Cameo
        val landmark = landmarks.filter { it.rect.contains(point, minimumTouchPx) }.minByOrNull {
            val dx = it.anchor.x - point.x
            val dy = it.anchor.y - point.y
            dx * dx + dy * dy
        }
        return if (landmark != null) PondSceneHit.Landmark(landmark.id)
        else PondSceneHit.Ground(worldAtCell(column, row))
    }

    companion object {
        private const val WORLD_WIDTH = 192
        private const val WORLD_HEIGHT = 120
        private val WORLD_Y = listOf(0, 22, 36, 94, WORLD_HEIGHT)
        private val TALL_FRACTIONS = listOf(0.0, 0.20, 0.30, 0.76, 1.0)

        fun create(width: Int, height: Int, reserveBottom: Int = 0, reserveEnd: Int = 0): PondSceneProjection? {
            val playWidth = width - reserveEnd
            val playHeight = height - reserveBottom
            // Five distinct knots cannot fit in fewer than four rows.
            if (playWidth <= 0 || playHeight < 4) return null
            val scale = minOf(playWidth / WORLD_WIDTH, playHeight / WORLD_HEIGHT).coerceAtLeast(1)
            val playRows = playHeight / scale
            val blend = ((playHeight.toDouble() / playWidth - 1) / (19.5 / 9 - 1)).coerceIn(0.0, 1.0)
            val knots = buildList<Int> {
                for ((i, y) in WORLD_Y.withIndex()) {
                    val fraction = y.toDouble() / WORLD_HEIGHT
                    val row = (playRows * (fraction + (TALL_FRACTIONS[i] - fraction) * blend)).roundToInt()
                    add(row.coerceIn(if (i == 0) 0 else last() + 1, playRows - (WORLD_Y.lastIndex - i)))
                }
            }
            return PondSceneProjection(scale, (width - 1) / scale + 1, (height - 1) / scale + 1,
                playWidth / scale, playRows, blend, knots)
        }

        private fun segment(value: Float, knots: List<Int>): Int =
            (1 until knots.lastIndex).firstOrNull { value < knots[it] }?.minus(1) ?: knots.lastIndex - 1

        private fun interpolate(value: Float, from: Int, to: Int, start: Int, end: Int): Float =
            start + (value - from) * (end - start) / (to - from)
    }
}

object GoosePondBackdropRaster {
    private val bayer = intArrayOf(0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5)
    private val stars = listOf(14 to 6, 38 to 12, 62 to 5, 88 to 9, 114 to 4, 138 to 11,
        168 to 6, 182 to 14, 50 to 16, 154 to 15)

    /** Matches compile_pond_backdrops in tools/build_goose_pond_atlas.py at the identity projection. */
    fun rasterize(projection: PondSceneProjection, night: Boolean, checkActive: () -> Unit = {}): ByteArray {
        val pixels = ByteArray(projection.columns * projection.rows)
        for (row in 0 until projection.rows) {
            checkActive()
            for (column in 0 until projection.columns) {
                val point = projection.worldAtCell(column, row)
                val threshold = (bayer[(row and 3) * 4 + (column and 3)] + 0.5) / 16
                pixels[row * projection.columns + column] = when {
                    column >= projection.playColumns || row >= projection.playRows -> bankCode(night, 1f, 0f, threshold, false)
                    row < projection.horizonRow -> {
                        val light = if (night) (point.y - 12) / 10.0 * 0.16 else point.y / 22.0 * 0.20
                        if (light > threshold) 1 else 0
                    }
                    row == projection.horizonRow -> if ((column + row) % 2 == 0) 1 else 0
                    else -> terrainCode(point, column, row, night, threshold)
                }.toByte()
            }
        }
        stampSky(projection, night, pixels)
        return pixels
    }

    fun signedDepthAt(projection: PondSceneProjection, column: Int, row: Int): Float {
        if (!projection.isPlayable(column, row)) return -1f
        val point = projection.worldAtCell(column, row)
        return GoosePondWorldEngine.pondSignedDepth(point.x, point.y)
    }

    private fun terrainCode(point: PondScenePoint, column: Int, row: Int, night: Boolean, threshold: Double): Int {
        val depth = GoosePondWorldEngine.pondSignedDepth(point.x, point.y)
        val crest = row % 7 == 0 && (column + row * 3) % 13 < 3
        return when {
            depth <= 0f -> bankCode(night, -depth, point.y, threshold, (column + row) % 3 == 0)
            depth < 0.055f -> when {
                0.22 > threshold -> 2
                0.68 > threshold -> 1
                else -> 0
            }
            depth < 0.20f -> if ((if (night) 0.14 else 0.24) > threshold) 1 else 0
            crest -> if (night) 1 else 2
            (if (night) 0.06 else 0.12) > threshold -> 1
            else -> 0
        }
    }

    private fun bankCode(night: Boolean, distance: Float, y: Float, threshold: Double, pathPhase: Boolean): Int {
        if (y >= 34 && distance > 0.22f && distance < 0.31f && pathPhase && 0.38 > threshold) {
            return if (night) 1 else 2
        }
        val turf = (if (night) 0.10 else 0.22) + (if (distance < 0.10f) 0.14 else 0.0)
        return if (turf > threshold) 1 else 0
    }

    private fun stampSky(p: PondSceneProjection, night: Boolean, pixels: ByteArray) {
        fun pixel(x: Int, y: Int, dx: Int, dy: Int, code: Int) {
            val column = p.projectColumn(x.toFloat()).roundToInt() + dx
            val row = p.projectRow(y.toFloat()).roundToInt() + dy
            if (column in 0 until p.playColumns && row in 0 until p.horizonRow) {
                pixels[row * p.columns + column] = code.toByte()
            }
        }

        if (night) {
            for ((x, y) in stars) pixel(x, y, 0, 0, 2)
            for (dy in -4..4) for (dx in -4..4) {
                if (dx * dx + dy * dy <= 16 && (dx - 2) * (dx - 2) + (dy - 1) * (dy - 1) > 11) {
                    pixel(24, 9, dx, dy, 2)
                }
            }
        } else {
            for (dy in -4..4) for (dx in -4..4) {
                val distance = dx * dx + dy * dy
                if (distance <= 12) pixel(26, 11, dx, dy, 3)
                else if (distance <= 20 && (dx + dy) % 2 == 0) pixel(26, 11, dx, dy, 2)
            }
            for ((x, y) in listOf(78 to 8, 138 to 10)) for (dx in -5..5) {
                pixel(x, y, dx, 1, 1)
                if (dx in -3..3) pixel(x, y, dx, 0, 2)
            }
        }
    }
}
