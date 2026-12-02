package com.noop.ui.goose.twin

import android.graphics.Bitmap
import android.graphics.Color as BasisColor
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GoosePondAtlasLut
import com.noop.biohack.twin.GoosePondBackdropRaster
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseTwinAtlasLut
import com.noop.biohack.twin.PondBehaviorMode
import com.noop.biohack.twin.PondCameoSpecies
import com.noop.biohack.twin.PondEcologyTier
import com.noop.biohack.twin.PondLandmarkHitBox
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkStatus
import com.noop.biohack.twin.PondSceneHit
import com.noop.biohack.twin.PondScenePoint
import com.noop.biohack.twin.PondSceneProjection
import com.noop.biohack.twin.PondSceneRect
import com.noop.biohack.twin.PondSpriteTile
import com.noop.biohack.twin.PondWorldState
import com.noop.biohack.twin.SocketSlot
import com.noop.biohack.twin.TwinAmbientFx
import com.noop.biohack.twin.TwinBaseAnim
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinSignalRole
import com.noop.biohack.twin.TwinStateId
import com.noop.ui.goose.GooseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class PondWeather { Still, Breeze, Rain }

@Composable
internal fun GoosePondScene(
    modifier: Modifier,
    projection: PondSceneProjection?,
    holder: PondWorldSessionHolder,
    plan: TwinRenderPlan,
    ecology: PondEcologyTier,
    isNight: Boolean,
    mono: Boolean,
    twinAtlas: ImageBitmap,
    pondTiles: ImageBitmap,
    tick: IntState,
    weather: State<PondWeather>,
) {
    val tokens = GooseTheme.tokens
    val rasterKey = projection?.run { listOf(columns, rows, playColumns, playRows, tallBlend) }
    val bitmap = remember(rasterKey, isNight) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(rasterKey, isNight) {
        if (projection != null) {
            bitmap.value = withContext(Dispatchers.Default) {
                val codes = GoosePondBackdropRaster.rasterize(projection, isNight) { ensureActive() }
                val basis = intArrayOf(BasisColor.TRANSPARENT, BasisColor.RED, BasisColor.GREEN, BasisColor.BLUE)
                val pixels = IntArray(codes.size) { basis[codes[it].toInt()] }
                Bitmap.createBitmap(pixels, projection.columns, projection.rows, Bitmap.Config.ARGB_8888)
                    .asImageBitmap()
            }
        }
    }
    val drawing = remember(projection, tokens, mono, bitmap, holder, plan, ecology, isNight, twinAtlas, pondTiles, tick, weather) {
        Modifier.drawWithCache {
            val backdropFilter = buildTwinBackdropFilter(tokens, mono)
            val spriteFilters = Array(TwinSignalRole.entries.size) {
                buildTwinSpriteFilter(tokens, TwinSignalRole.entries[it], mono)
            }
            onDrawBehind {
                drawRect(tokens.surfaceInstrument)
                val p = projection ?: return@onDrawBehind
                tick.intValue
                val state = holder.worldState
                val background = bitmap.value
                if (background == null) {
                    val horizon = (p.horizonRow * p.scale).toFloat()
                    val shore = (p.knotRows[2] * p.scale).toFloat()
                    drawRect(tokens.surfaceCanvas, size = Size(size.width, horizon))
                    drawRect(tokens.surfaceSlab, topLeft = Offset(0f, horizon),
                        size = Size(size.width, shore - horizon))
                } else {
                    drawImage(
                        image = background,
                        dstSize = IntSize(p.columns * p.scale, p.rows * p.scale),
                        filterQuality = FilterQuality.None,
                        colorFilter = backdropFilter,
                    )
                }
                clipRect(right = (p.playColumns * p.scale).toFloat(), bottom = (p.playRows * p.scale).toFloat()) {
                    blitPondFloraAndRipples(pondTiles, state, ecology, p, state.tick, spriteFilters)
                    blitPondLandmarksAndDinghy(pondTiles, state, holder.landmarks, isNight, p, state.tick, spriteFilters)
                    if (holder.showFeedCrumbs) drawFeedCrumbs(p, tokens.signalWarning)
                    blitPondCameosAndGoose(twinAtlas, pondTiles, state, plan, holder.landmarks, p, spriteFilters)
                    drawPondWeather(p, weather.value, state.tick, tokens.contentPrimary)
                }
            }
        }
    }
    Box(modifier.fillMaxSize().clipToBounds().semantics {
        contentDescription = "Pocket Pond 192 by 120 biometric cove"
    }.then(drawing))
}

private fun DrawScope.drawFeedCrumbs(p: PondSceneProjection, color: Color) {
    val anchor = p.project(96f, 62f)
    val texel = p.scale.toFloat()
    for (i in 0..4) {
        drawRect(color, Offset(anchor.x + (i - 2) * 2 * texel, anchor.y + (i % 3 - 1) * texel),
            Size(texel, texel))
    }
}

private fun DrawScope.drawPondWeather(p: PondSceneProjection, weather: PondWeather, tick: Int, color: Color) {
    if (weather == PondWeather.Still) return
    val rain = weather == PondWeather.Rain
    val texel = p.scale.toFloat()
    val ink = color.copy(alpha = if (rain) 0.38f else 0.24f)
    for (i in 0 until (if (rain) 32 else 12)) {
        val x = Math.floorMod(i * 73 + tick * (if (rain) 2 else 5), p.playColumns)
        val y = Math.floorMod(i * 47 + (if (rain) tick * 7 else 0), p.playRows)
        val start = Offset(x * texel, y * texel)
        for (step in 0..2) {
            val offset = if (rain) Offset(-step * texel, step * texel) else Offset(step * texel, 0f)
            drawRect(ink, start + offset, Size(texel, texel))
        }
        if (rain && (tick + i) % 4 == 0 && GoosePondBackdropRaster.signedDepthAt(p, x, y) > 0f) {
            drawRect(ink, start + Offset(-texel, texel), Size(3 * texel, texel))
        }
    }
}

internal fun classifyPondSceneTap(
    projection: PondSceneProjection,
    point: PondScenePoint,
    minimumTouchPx: Float,
    state: PondWorldState,
    landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    offWrist: Boolean,
): PondSceneHit? {
    val cameos = buildList {
        val tile = when (state.cameoSpecies) {
            PondCameoSpecies.PERTH_BLACK_SWAN -> PondSpriteTile.PERTH_BLACK_SWAN
            PondCameoSpecies.LILYPAD_FROG -> PondSpriteTile.LILYPAD_FROG
            PondCameoSpecies.NONE -> null
        }
        if (tile != null) add(projection.centeredSprite(state.cameoX, state.cameoY, tile.sizePx))
        if (state.cameoSpecies == PondCameoSpecies.PERTH_BLACK_SWAN && state.hasCompanionFrog) {
            add(projection.centeredSprite(state.companionFrogX, state.companionFrogY, PondSpriteTile.LILYPAD_FROG.sizePx))
        }
    }
    val boxes = PondLandmarkId.entries.map { id ->
        val status = landmarks[id]
        val slot = status?.slot ?: id.defaultSlot
        val anchor = projection.project(slot.anchorX.toFloat(), slot.anchorY.toFloat())
        val size = if (status?.isUnlocked == true) GoosePondAtlasLut.LANDMARK_CELL_PX else PondSpriteTile.SURVEY_STAKE.sizePx
        PondLandmarkHitBox(id, anchor, PondSceneRect.centered(anchor, size * projection.scale))
    }
    return projection.classify(point, minimumTouchPx, projection.gooseRect(state, offWrist), cameos, boxes)
}

private fun PondSceneProjection.centeredSprite(x: Float, y: Float, size: Int): PondSceneRect =
    PondSceneRect.centered(project(x, y), size * scale)

private fun PondSceneProjection.gooseRect(state: PondWorldState, offWrist: Boolean): PondSceneRect {
    val anchor = project(state.gooseX, state.gooseY)
    val swimming = !offWrist && state.isSwimming
    val foot = if (swimming) 32 else 35
    val hop = if (!offWrist && state.mode == PondBehaviorMode.HONK_BURST) 4 else 0
    return PondSceneRect(anchor.x.toInt() - 20 * gooseScale, anchor.y.toInt() - (foot + hop) * gooseScale,
        GooseTwinAtlasLut.CHAR_CELL_PX * gooseScale, GoosePondWorldEngine.spriteSrcHeight(swimming) * gooseScale)
}

private fun DrawScope.blitPondFloraAndRipples(
    pondTiles: ImageBitmap,
    state: PondWorldState,
    ecology: PondEcologyTier,
    projection: PondSceneProjection,
    worldTick: Int,
    spriteFilters: Array<ColorFilter>,
) {
    val pads = GoosePondWorldEngine.activeLilypads(ecology)
    val padTile = PondSpriteTile.LOTUS_LILYPAD
    val padFilter = spriteFilters[padTile.signalRole.ordinal]
    for (i in pads.indices) {
        val pad = pads[i]
        val frame = if (pad.hasBloom && ecology == PondEcologyTier.HIGH) 1 else 0
        blitWorldCenteredTile(
            atlas = pondTiles,
            srcX = GoosePondAtlasLut.spriteSrcX(padTile, frame),
            srcY = GoosePondAtlasLut.spriteSrcY(padTile),
            srcSize = padTile.sizePx,
            worldCenterX = pad.x.toFloat(),
            worldCenterY = pad.y.toFloat(),
            projection = projection,
            colorFilter = padFilter,
        )
    }

    val reeds = GoosePondWorldEngine.activeReeds(ecology)
    val reedTile = PondSpriteTile.CATTAIL_REEDS
    val reedFrame = if (ecology == PondEcologyTier.REST) 0 else (worldTick ushr 2) and 1
    val reedFilter = spriteFilters[reedTile.signalRole.ordinal]
    for (i in reeds.indices) {
        val reed = reeds[i]
        blitWorldCenteredTile(
            atlas = pondTiles,
            srcX = GoosePondAtlasLut.spriteSrcX(reedTile, reedFrame),
            srcY = GoosePondAtlasLut.spriteSrcY(reedTile),
            srcSize = reedTile.sizePx,
            worldCenterX = reed.x.toFloat(),
            worldCenterY = (reed.y - 3).toFloat(),
            projection = projection,
            colorFilter = reedFilter,
        )
    }

    val rx = state.tapRippleX
    val ry = state.tapRippleY
    if (rx != null && ry != null && state.tapRippleTicksLeft > 0) {
        val rippleTile = PondSpriteTile.TAP_WATER_RIPPLE
        val rFrame = GoosePondWorldEngine.tapRippleFrameIndex(state.tapRippleTicksLeft)
        blitWorldCenteredTile(
            atlas = pondTiles,
            srcX = GoosePondAtlasLut.spriteSrcX(rippleTile, rFrame),
            srcY = GoosePondAtlasLut.spriteSrcY(rippleTile),
            srcSize = rippleTile.sizePx,
            worldCenterX = rx,
            worldCenterY = ry,
            projection = projection,
            colorFilter = spriteFilters[rippleTile.signalRole.ordinal],
        )
    }
}

private fun DrawScope.blitPondLandmarksAndDinghy(
    pondTiles: ImageBitmap,
    state: PondWorldState,
    landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    isNight: Boolean,
    projection: PondSceneProjection,
    worldTick: Int,
    spriteFilters: Array<ColorFilter>,
) {
    val haloTile = PondSpriteTile.LANDMARK_LIGHT_HALO
    val haloFrame = (worldTick ushr 1) and 1
    val stakeTile = PondSpriteTile.SURVEY_STAKE
    val steamTile = PondSpriteTile.STEAM_WISPS
    val steamFrame = (worldTick ushr 1) and 1

    for (lm in PondLandmarkId.entries) {
        val status = landmarks[lm]
        val slot = status?.slot ?: lm.defaultSlot
        val ax = slot.anchorX.toFloat()
        val ay = slot.anchorY.toFloat()
        val tier = status?.tier ?: 0

        if (tier >= 1) {
            if (isNight || lm == PondLandmarkId.COZY_CAMPFIRE || lm == PondLandmarkId.LAB_GREENHOUSE) {
                blitWorldCenteredTile(
                    atlas = pondTiles,
                    srcX = GoosePondAtlasLut.spriteSrcX(haloTile, haloFrame),
                    srcY = GoosePondAtlasLut.spriteSrcY(haloTile),
                    srcSize = haloTile.sizePx,
                    worldCenterX = ax,
                    worldCenterY = ay,
                    projection = projection,
                    colorFilter = spriteFilters[lm.accentRole.ordinal],
                )
            }
            blitWorldCenteredTile(
                atlas = pondTiles,
                srcX = GoosePondAtlasLut.landmarkSrcX(lm.tile, tier),
                srcY = GoosePondAtlasLut.landmarkSrcY(lm.tile, tier),
                srcSize = GoosePondAtlasLut.LANDMARK_CELL_PX,
                worldCenterX = ax,
                worldCenterY = ay,
                projection = projection,
                colorFilter = spriteFilters[lm.accentRole.ordinal],
            )
            if (lm == PondLandmarkId.ESPRESSO_SHACK || (lm == PondLandmarkId.CEDAR_TRACK && tier >= 2)) {
                blitWorldCenteredTile(
                    atlas = pondTiles,
                    srcX = GoosePondAtlasLut.spriteSrcX(steamTile, steamFrame),
                    srcY = GoosePondAtlasLut.spriteSrcY(steamTile),
                    srcSize = steamTile.sizePx,
                    worldCenterX = ax + 3f,
                    worldCenterY = ay - 14f,
                    projection = projection,
                    colorFilter = spriteFilters[TwinSignalRole.COPPER_WARNING.ordinal],
                )
            }
        } else {
            blitWorldCenteredTile(
                atlas = pondTiles,
                srcX = GoosePondAtlasLut.spriteSrcX(stakeTile, 0),
                srcY = GoosePondAtlasLut.spriteSrcY(stakeTile),
                srcSize = stakeTile.sizePx,
                worldCenterX = ax,
                worldCenterY = ay,
                projection = projection,
                colorFilter = spriteFilters[TwinSignalRole.COPPER_WARNING.ordinal],
            )
        }
    }

    if (landmarks[PondLandmarkId.SAILING_PIER]?.isUnlocked == true) {
        val dinghyTile = PondSpriteTile.TACKING_POND_DINGHY
        val dFrame = (worldTick ushr 1) and 1
        blitMirroredWorldSprite(
            atlas = pondTiles,
            tile = dinghyTile,
            frame = dFrame,
            worldCenterX = state.dinghyX,
            worldCenterY = state.dinghyY,
            facingDir = state.dinghyDir,
            projection = projection,
            colorFilter = spriteFilters[dinghyTile.signalRole.ordinal],
        )
    }
}

private fun DrawScope.blitPondCameosAndGoose(
    twinAtlas: ImageBitmap,
    pondTiles: ImageBitmap,
    state: PondWorldState,
    basePlan: TwinRenderPlan,
    landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    projection: PondSceneProjection,
    spriteFilters: Array<ColorFilter>,
) {
    val worldTick = state.tick
    if (state.cameoSpecies == PondCameoSpecies.PERTH_BLACK_SWAN) {
        val swanTile = PondSpriteTile.PERTH_BLACK_SWAN
        blitMirroredWorldSprite(
            atlas = pondTiles,
            tile = swanTile,
            frame = (worldTick ushr 1) and 1,
            worldCenterX = state.cameoX,
            worldCenterY = state.cameoY,
            facingDir = state.cameoFacingDir,
            projection = projection,
            colorFilter = spriteFilters[swanTile.signalRole.ordinal],
        )
        if (state.hasCompanionFrog) {
            val frogTile = PondSpriteTile.LILYPAD_FROG
            blitWorldCenteredTile(
                atlas = pondTiles,
                srcX = GoosePondAtlasLut.spriteSrcX(frogTile, (worldTick ushr 2) and 1),
                srcY = GoosePondAtlasLut.spriteSrcY(frogTile),
                srcSize = frogTile.sizePx,
                worldCenterX = state.companionFrogX,
                worldCenterY = state.companionFrogY,
                projection = projection,
                colorFilter = spriteFilters[frogTile.signalRole.ordinal],
            )
        }
    } else if (state.cameoSpecies == PondCameoSpecies.LILYPAD_FROG) {
        val frogTile = PondSpriteTile.LILYPAD_FROG
        blitWorldCenteredTile(
            atlas = pondTiles,
            srcX = GoosePondAtlasLut.spriteSrcX(frogTile, (worldTick ushr 2) and 1),
            srcY = GoosePondAtlasLut.spriteSrcY(frogTile),
            srcSize = frogTile.sizePx,
            worldCenterX = state.cameoX,
            worldCenterY = state.cameoY,
            projection = projection,
            colorFilter = spriteFilters[frogTile.signalRole.ordinal],
        )
    }

    val charScale = projection.gooseScale.toFloat()
    val copperFilter = spriteFilters[TwinSignalRole.COPPER_WARNING.ordinal]
    val gx = state.gooseX
    val gy = state.gooseY
    val bounds = projection.gooseRect(state, basePlan.state == TwinStateId.OFF_WRIST)

    if (basePlan.state == TwinStateId.OFF_WRIST) {
        val signAnim = TwinBaseAnim.OFF_WRIST_SIGNPOST
        withTransform({ translate(left = bounds.left.toFloat(), top = bounds.top.toFloat()) }) {
            blitScaledQuad(
                atlas = twinAtlas,
                srcX = GooseTwinAtlasLut.animSrcX(signAnim, 0),
                srcY = GooseTwinAtlasLut.animSrcY(signAnim, 0),
                srcW = GooseTwinAtlasLut.CHAR_CELL_PX,
                srcH = GooseTwinAtlasLut.CHAR_CELL_PX,
                logicalX = 0,
                logicalY = 0,
                scale = charScale,
                colorFilter = copperFilter,
            )
        }
        return
    }

    // Breast waterline COVE_RIPPLE from goose_twin_atlas when swimming in pond water
    if (state.isSwimming) {
        val rippleFx = TwinAmbientFx.COVE_RIPPLE
        val fxFrame = (worldTick ushr 1) and 1
        blitWorldCenteredTile(
            atlas = twinAtlas,
            srcX = GooseTwinAtlasLut.ambientFxSrcX(rippleFx, fxFrame),
            srcY = GooseTwinAtlasLut.ambientFxSrcY(rippleFx),
            srcSize = rippleFx.sizePx,
            worldCenterX = gx,
            worldCenterY = gy + 1f,
            projection = projection,
            colorFilter = spriteFilters[rippleFx.signalRole.ordinal],
        )
    }

    val effPlan = GoosePondWorldEngine.effectivePondRenderPlan(basePlan, state, landmarks)
    val atlasAnim = if (state.mode == PondBehaviorMode.HONK_BURST) {
        TwinBaseAnim.HONK_JUMP
    } else if (effPlan.loop == CoreLoopId.HONK_JUMP) {
        TwinBaseAnim.IDLE_PERCH
    } else {
        toAtlasAnim(effPlan.loop)
    }
    val frameIdx = GoosePondWorldEngine.spriteFrameIndex(state, atlasAnim.frameCount)
    val socketWord = GooseTwinAtlasLut.socketWord(atlasAnim, frameIdx)
    val srcRows = GoosePondWorldEngine.spriteSrcHeight(state.isSwimming)
    val originLeft = bounds.left.toFloat()
    val originTop = bounds.top.toFloat()
    val pivotPx = 20f * charScale

    withTransform({
        translate(left = originLeft, top = originTop)
        if (state.facingDir < 0) {
            scale(scaleX = -1f, scaleY = 1f, pivot = Offset(pivotPx, pivotPx))
        }
    }) {
        effPlan.sockets[SocketSlot.MOUNT]?.let { mountProp ->
            blitSocketProp(twinAtlas, toAtlasProp(mountProp), socketWord, 0, 0, frameIdx, charScale, spriteFilters)
        }
        blitScaledQuad(
            atlas = twinAtlas,
            srcX = GooseTwinAtlasLut.animSrcX(atlasAnim, frameIdx),
            srcY = GooseTwinAtlasLut.animSrcY(atlasAnim, frameIdx),
            srcW = GooseTwinAtlasLut.CHAR_CELL_PX,
            srcH = srcRows,
            logicalX = 0,
            logicalY = 0,
            scale = charScale,
            colorFilter = copperFilter,
        )
        blitEquippedProps(twinAtlas, effPlan, socketWord, 0, 0, frameIdx, charScale, spriteFilters)
    }
}

private fun DrawScope.blitWorldCenteredTile(
    atlas: ImageBitmap,
    srcX: Int,
    srcY: Int,
    srcSize: Int,
    worldCenterX: Float,
    worldCenterY: Float,
    projection: PondSceneProjection,
    colorFilter: ColorFilter,
) {
    if (!worldCenterX.isFinite() || !worldCenterY.isFinite()) return
    val bounds = projection.centeredSprite(worldCenterX, worldCenterY, srcSize)
    drawImage(
        image = atlas,
        srcOffset = IntOffset(srcX, srcY),
        srcSize = IntSize(srcSize, srcSize),
        dstOffset = IntOffset(bounds.left, bounds.top),
        dstSize = IntSize(bounds.width, bounds.height),
        colorFilter = colorFilter,
        filterQuality = FilterQuality.None,
    )
}

private fun DrawScope.blitMirroredWorldSprite(
    atlas: ImageBitmap,
    tile: PondSpriteTile,
    frame: Int,
    worldCenterX: Float,
    worldCenterY: Float,
    facingDir: Int,
    projection: PondSceneProjection,
    colorFilter: ColorFilter,
) {
    if (!worldCenterX.isFinite() || !worldCenterY.isFinite()) return
    val center = projection.project(worldCenterX, worldCenterY)
    withTransform({
        if (facingDir < 0) {
            scale(scaleX = -1f, scaleY = 1f, pivot = Offset(center.x, center.y))
        }
    }) {
        blitWorldCenteredTile(
            atlas = atlas,
            srcX = GoosePondAtlasLut.spriteSrcX(tile, frame),
            srcY = GoosePondAtlasLut.spriteSrcY(tile),
            srcSize = tile.sizePx,
            worldCenterX = worldCenterX,
            worldCenterY = worldCenterY,
            projection = projection,
            colorFilter = colorFilter,
        )
    }
}
