package com.noop.ui.twin

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GoosePondAtlasLut
import com.noop.biohack.twin.GoosePondBackdropRaster
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseTwinAtlasLut
import com.noop.biohack.twin.PondBehaviorMode
import com.noop.biohack.twin.PondCameoSpecies
import com.noop.biohack.twin.PondEcologyTier
import com.noop.biohack.twin.PondInspectorFocus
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
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.LocalGoosePureOled
import com.noop.ui.designsystem.LocalGooseReducedMotion
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class PondWeather { Still, Breeze, Rain }

internal enum class PondReticleMode { NONE, SURVEY_LOCKED, FOCUSED }

internal const val POND_FIREFLY_COUNT: Int = 8
private val FIREFLY_ANCHOR_X = floatArrayOf(52f, 136f, 67f, 56f, 139f, 124f, 46f, 144f)
private val FIREFLY_ANCHOR_Y = floatArrayOf(54f, 55f, 86f, 58f, 60f, 85f, 68f, 70f)

internal fun resolvePondRippleTint(
    tokens: GooseTokens,
    bioluminescentColor: Color,
    mono: Boolean,
): Color = when {
    mono -> tokens.contentPrimary
    bioluminescentColor != Color.Unspecified -> bioluminescentColor
    else -> tokens.signalLabActive
}

internal fun resolveLagoonBloomAlpha(
    tick: Int,
    mono: Boolean,
    pureOled: Boolean,
    reducedMotion: Boolean,
): Float {
    if (pureOled) return 0f
    val baseAlpha = if (mono) 0.035f else 0.085f
    return if (reducedMotion) baseAlpha else baseAlpha * (0.85f + 0.15f * cos(tick * 0.18f))
}

internal fun resolveShorelineFireflyX(
    index: Int,
    worldTick: Int,
    reducedMotion: Boolean,
): Float {
    val i = Math.floorMod(index, POND_FIREFLY_COUNT)
    val base = FIREFLY_ANCHOR_X[i]
    if (reducedMotion) return base
    val phase = worldTick * 0.22f + i * 1.15f
    return (base + cos(phase) * 2.4f).coerceIn(14f, 178f)
}

internal fun resolveShorelineFireflyY(
    index: Int,
    worldTick: Int,
    reducedMotion: Boolean,
): Float {
    val i = Math.floorMod(index, POND_FIREFLY_COUNT)
    val base = FIREFLY_ANCHOR_Y[i]
    if (reducedMotion) return base
    val phase = worldTick * 0.22f + i * 1.15f
    return (base + sin(phase * 0.78f + i * 0.6f) * 1.6f).coerceIn(36f, 108f)
}

internal fun resolveShorelineFireflyAlpha(
    index: Int,
    worldTick: Int,
    reducedMotion: Boolean,
): Float {
    if (reducedMotion) return 0.45f
    val i = Math.floorMod(index, POND_FIREFLY_COUNT)
    return (0.48f + 0.30f * sin(worldTick * 0.30f + i * 0.9f)).coerceIn(0.18f, 0.82f)
}

internal fun bakeObsidianPondTerrainArgb(
    projection: PondSceneProjection,
    codes: ByteArray,
    isNight: Boolean,
    mono: Boolean,
    pureOled: Boolean,
    topSafeRows: Int,
    tokens: GooseTokens,
    rippleTint: Color,
): IntArray {
    val cols = projection.columns
    val rows = projection.rows
    val total = cols * rows
    val out = IntArray(total)
    if (total <= 0) return out

    val safeTop = topSafeRows.coerceIn(0, rows)
    val horizon = projection.horizonRow
    val playCols = projection.playColumns.coerceAtMost(cols)
    val playRows = projection.playRows.coerceAtMost(rows)

    val graticuleArgb = lerp(
        tokens.surfaceVoid,
        tokens.borderGraticule,
        if (mono) 0.55f else 0.42f,
    ).toArgb()
    val shoreTint = if (mono) tokens.contentPrimary else rippleTint
    val shoreArgb = lerp(tokens.surfaceVoid, shoreTint, if (pureOled) 0.24f else 0.32f).toArgb()
    val crestArgb = lerp(tokens.surfaceVoid, shoreTint, if (mono) 0.22f else 0.16f).toArgb()
    val starArgb = lerp(
        tokens.surfaceVoid,
        tokens.contentSecondary,
        if (pureOled) 0.46f else 0.62f,
    ).toArgb()
    val sunCoreArgb = lerp(
        tokens.surfaceVoid,
        if (mono) tokens.contentPrimary else tokens.signalWarning,
        if (pureOled) 0.36f else 0.48f,
    ).toArgb()

    for (row in safeTop until playRows) {
        val rowOffset = row * cols
        for (col in 0 until playCols) {
            val idx = rowOffset + col
            val code = if (idx < codes.size) codes[idx].toInt() else 0
            if (row < horizon) {
                if (code >= 2) {
                    out[idx] = if (!isNight && code >= 3) sunCoreArgb else starArgb
                }
                continue
            }
            if (row == horizon) {
                if ((col and 1) == 0) out[idx] = graticuleArgb
                continue
            }
            val point = projection.worldAtCell(col, row)
            val depth = GoosePondWorldEngine.pondSignedDepth(point.x, point.y)
            out[idx] = when {
                depth in 0.001f..0.075f -> {
                    if (depth < 0.036f || ((col + row) and 1) == 0) shoreArgb else 0
                }
                depth > 0.075f -> {
                    val crest = !pureOled && row % 7 == 0 && Math.floorMod(col + row * 3, 17) < 2
                    if (crest) crestArgb else 0
                }
                else -> {
                    val neg = -depth
                    val contour = (neg in 0.14f..0.162f || neg in 0.36f..0.382f) && (col + row) % 3 == 0
                    val footpath = point.y >= 34f && neg in 0.22f..0.31f &&
                        (col + row) % 4 == 0 && Math.floorMod(col * 5 + row * 7, 5) == 0
                    val dayHighlight = !isNight && !pureOled && code >= 2 && ((col xor row) and 3) == 0
                    if (contour || footpath || dayHighlight) graticuleArgb else 0
                }
            }
        }
    }
    return out
}

internal fun buildBioluminescentRippleFilter(
    tokens: GooseTokens,
    rippleTint: Color,
): ColorFilter = ColorFilter.colorMatrix(
    buildOrthonormalBasisColorMatrix(
        rChannel = tokens.surfaceVoid,
        gChannel = lerp(tokens.contentPrimary, rippleTint, 0.72f),
        bChannel = rippleTint,
    ),
)

internal fun pondRippleProgress(
    ticksLeft: Int,
    maxTicks: Int = GoosePondWorldEngine.TAP_RIPPLE_TICKS,
): Float {
    val safeMax = maxTicks.coerceAtLeast(1)
    val clamped = ticksLeft.coerceIn(0, safeMax)
    return ((safeMax - clamped).toFloat() / safeMax.toFloat()).coerceIn(0f, 1f)
}

internal fun pondRippleAlpha(progress: Float, reducedMotion: Boolean): Float {
    val p = progress.coerceIn(0f, 1f)
    return if (reducedMotion) 0.45f else (0.85f * (1f - 0.75f * p)).coerceIn(0.15f, 0.85f)
}

internal fun resolveLandmarkReticleMode(
    landmark: PondLandmarkId,
    status: PondLandmarkStatus?,
    focusedLandmark: PondLandmarkId?,
    hoveredLandmark: PondLandmarkId?,
    nearLandmark: PondLandmarkId?,
): PondReticleMode = when {
    landmark == focusedLandmark || landmark == hoveredLandmark -> PondReticleMode.FOCUSED
    status?.isUnlocked != true || landmark == nearLandmark -> PondReticleMode.SURVEY_LOCKED
    else -> PondReticleMode.NONE
}

internal fun pondReticleAlpha(
    mode: PondReticleMode,
    tick: Int,
    reducedMotion: Boolean,
): Float = when (mode) {
    PondReticleMode.NONE -> 0f
    PondReticleMode.SURVEY_LOCKED -> if (reducedMotion) 0.65f else 0.58f + 0.12f * cos(tick * 0.25f)
    PondReticleMode.FOCUSED -> if (reducedMotion) 0.95f else 0.82f + 0.16f * cos(tick * 0.35f)
}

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
    bioluminescentColor: Color,
    hoveredLandmark: State<PondLandmarkId?>,
    topSafeInsetPx: Int = 0,
) {
    val tokens = GooseTheme.tokens
    val reducedMotion = LocalGooseReducedMotion.current
    val pureOled = LocalGoosePureOled.current
    val rippleTint = remember(tokens, bioluminescentColor, mono) {
        resolvePondRippleTint(tokens, bioluminescentColor, mono)
    }
    val topSafeRows = if (projection != null && topSafeInsetPx > 0) {
        (topSafeInsetPx + projection.scale - 1) / projection.scale
    } else {
        0
    }
    val rasterKey = projection?.run { listOf(columns, rows, playColumns, playRows, tallBlend) }
    val bitmap = remember(rasterKey, isNight, tokens, mono, pureOled, topSafeRows, rippleTint) {
        mutableStateOf<ImageBitmap?>(null)
    }
    LaunchedEffect(rasterKey, isNight, tokens, mono, pureOled, topSafeRows, rippleTint) {
        if (projection != null) {
            bitmap.value = withContext(Dispatchers.Default) {
                val codes = GoosePondBackdropRaster.rasterize(projection, isNight) { ensureActive() }
                val pixels = bakeObsidianPondTerrainArgb(
                    projection = projection,
                    codes = codes,
                    isNight = isNight,
                    mono = mono,
                    pureOled = pureOled,
                    topSafeRows = topSafeRows,
                    tokens = tokens,
                    rippleTint = rippleTint,
                )
                Bitmap.createBitmap(pixels, projection.columns, projection.rows, Bitmap.Config.ARGB_8888)
                    .asImageBitmap()
            }
        }
    }
    val roleTwinAtlases = remember(twinAtlas, tokens, mono) { preTintRoleAtlases(twinAtlas, tokens, mono) }
    val rolePondTiles = remember(pondTiles, tokens, mono) { preTintRoleAtlases(pondTiles, tokens, mono) }
    val rippleFilter = remember(tokens, rippleTint) { buildBioluminescentRippleFilter(tokens, rippleTint) }
    val ripplePondTiles = remember(pondTiles, rippleFilter) { preTintSingleAtlas(pondTiles, rippleFilter) }
    val rippleTwinAtlas = remember(twinAtlas, rippleFilter) { preTintSingleAtlas(twinAtlas, rippleFilter) }
    val latestHolder = rememberUpdatedState(holder)
    val latestPlan = rememberUpdatedState(plan)
    val latestEcology = rememberUpdatedState(ecology)
    val latestReducedMotion = rememberUpdatedState(reducedMotion)

    val drawing = remember(
        projection, isNight, tokens, mono, pureOled, topSafeRows, bioluminescentColor, twinAtlas, pondTiles,
    ) {
        Modifier.drawWithCache {
            val spriteFilters = Array(TwinSignalRole.entries.size) {
                buildTwinSpriteFilter(tokens, TwinSignalRole.entries[it], mono)
            }
            val lagoonCenter = projection?.project(GoosePondWorldEngine.COVE_CENTER_X, GoosePondWorldEngine.COVE_CENTER_Y)
            val lagoonRadius = projection?.let { (52f * it.scale).coerceAtLeast(1f) } ?: 1f
            val lagoonBrush = lagoonCenter?.let { c ->
                Brush.radialGradient(
                    colors = listOf(rippleTint, Color.Transparent),
                    center = Offset(c.x, c.y),
                    radius = lagoonRadius,
                )
            }
            onDrawBehind {
                tick.intValue
                drawRect(tokens.surfaceVoid)
                val p = projection ?: return@onDrawBehind
                val bg = bitmap.value
                if (bg != null) {
                    drawImage(
                        image = bg,
                        dstSize = IntSize(p.columns * p.scale, p.rows * p.scale),
                        filterQuality = FilterQuality.None,
                    )
                }
                val h = latestHolder.value
                drawPondPlayClipped(
                    p = p,
                    holder = h,
                    plan = latestPlan.value,
                    ecology = latestEcology.value,
                    isNight = isNight,
                    mono = mono,
                    pureOled = pureOled,
                    reducedMotion = latestReducedMotion.value,
                    twinAtlas = twinAtlas,
                    pondTiles = pondTiles,
                    roleTwinAtlases = roleTwinAtlases,
                    rolePondTiles = rolePondTiles,
                    rippleTwinAtlas = rippleTwinAtlas,
                    ripplePondTiles = ripplePondTiles,
                    weatherVal = weather.value,
                    hoveredLandmarkVal = hoveredLandmark.value,
                    tokens = tokens,
                    spriteFilters = spriteFilters,
                    rippleTint = rippleTint,
                    rippleFilter = rippleFilter,
                    lagoonCenter = lagoonCenter,
                    lagoonRadius = lagoonRadius,
                    lagoonBrush = lagoonBrush,
                )
            }
        }
    }
    Box(
        modifier
            .fillMaxSize()
            .clipToBounds()
            .graphicsLayer()
            .semantics { contentDescription = "Pocket Pond 192 by 120 biometric cove" }
            .then(drawing),
    )
}

private fun DrawScope.drawPondPlayClipped(
    p: PondSceneProjection,
    holder: PondWorldSessionHolder,
    plan: TwinRenderPlan,
    ecology: PondEcologyTier,
    isNight: Boolean,
    mono: Boolean,
    pureOled: Boolean,
    reducedMotion: Boolean,
    twinAtlas: ImageBitmap,
    pondTiles: ImageBitmap,
    roleTwinAtlases: Array<ImageBitmap>?,
    rolePondTiles: Array<ImageBitmap>?,
    rippleTwinAtlas: ImageBitmap?,
    ripplePondTiles: ImageBitmap?,
    weatherVal: PondWeather,
    hoveredLandmarkVal: PondLandmarkId?,
    tokens: GooseTokens,
    spriteFilters: Array<ColorFilter>,
    rippleTint: Color,
    rippleFilter: ColorFilter,
    lagoonCenter: PondScenePoint?,
    lagoonRadius: Float,
    lagoonBrush: Brush?,
) {
    val state = holder.worldState
    val focusedLandmark = (holder.focus as? PondInspectorFocus.Landmark)?.id
    clipRect(right = (p.playColumns * p.scale).toFloat(), bottom = (p.playRows * p.scale).toFloat()) {
        drawBioluminescentLagoonBloom(lagoonCenter, lagoonRadius, lagoonBrush, state.tick, mono, pureOled, reducedMotion)
        blitPondFloraAndRipples(
            pondTiles = pondTiles,
            rolePondTiles = rolePondTiles,
            ripplePondTiles = ripplePondTiles,
            state = state,
            ecology = ecology,
            projection = p,
            worldTick = state.tick,
            spriteFilters = spriteFilters,
            rippleFilter = rippleFilter,
            rippleTint = rippleTint,
            reducedMotion = reducedMotion,
        )
        drawPondWaterEffectsLayer(holder, p, tokens, rippleTint, mono, reducedMotion)
        blitPondLandmarksAndDinghy(pondTiles, rolePondTiles, state, holder.landmarks, isNight, p, state.tick, spriteFilters)
        drawLandmarkLeicaReticles(
            landmarks = holder.landmarks,
            focusedLandmark = focusedLandmark,
            hoveredLandmark = hoveredLandmarkVal,
            nearLandmark = state.nearLandmark,
            projection = p,
            worldTick = state.tick,
            tokens = tokens,
            rippleTint = rippleTint,
            mono = mono,
            reducedMotion = reducedMotion,
        )
        if (holder.showFeedCrumbs) {
            drawFeedCrumbs(holder, p, tokens.signalWarning, tokens.signalFoodWarm, rippleTint)
        }
        drawPondParticles(holder, p, tokens.contentPrimary, rippleTint, tokens.signalWarning)
        blitPondCameosAndGoose(
            twinAtlas = twinAtlas,
            pondTiles = pondTiles,
            roleTwinAtlases = roleTwinAtlases,
            rolePondTiles = rolePondTiles,
            rippleTwinAtlas = rippleTwinAtlas,
            state = state,
            basePlan = plan,
            landmarks = holder.landmarks,
            projection = p,
            spriteFilters = spriteFilters,
            rippleFilter = rippleFilter,
            rippleTint = rippleTint,
            reducedMotion = reducedMotion,
        )
        drawPondWeather(p, weatherVal, if (reducedMotion) 0 else state.tick, tokens.contentPrimary, rippleTint, mono)
    }
}

private fun DrawScope.drawPondWaterEffectsLayer(
    holder: PondWorldSessionHolder,
    projection: PondSceneProjection,
    tokens: GooseTokens,
    rippleTint: Color,
    mono: Boolean,
    reducedMotion: Boolean,
) {
    val activeTint = if (mono) tokens.contentPrimary else rippleTint
    drawShorelineFireflies(projection, holder.worldState.tick, activeTint, reducedMotion)
    drawPondVWakeTrails(holder, projection, activeTint, reducedMotion)
    drawDragCausticWakeTrail(holder, projection, activeTint, reducedMotion)
    drawHolderRipples(holder, projection, activeTint, reducedMotion)
}

private fun DrawScope.drawShorelineFireflies(
    p: PondSceneProjection,
    worldTick: Int,
    tint: Color,
    reducedMotion: Boolean,
) {
    val texel = p.scale.toFloat()
    for (i in 0 until POND_FIREFLY_COUNT) {
        val wx = resolveShorelineFireflyX(i, worldTick, reducedMotion)
        val wy = resolveShorelineFireflyY(i, worldTick, reducedMotion)
        val alpha = resolveShorelineFireflyAlpha(i, worldTick, reducedMotion)
        val pt = p.project(wx, wy)
        drawRect(tint.copy(alpha = alpha), Offset(pt.x, pt.y), Size(texel, texel))
    }
}

private fun DrawScope.drawPondVWakeTrails(
    holder: PondWorldSessionHolder,
    p: PondSceneProjection,
    tint: Color,
    reducedMotion: Boolean,
) {
    val texel = p.scale.toFloat()
    val maxAge = POND_WAKE_MAX_AGE_TICKS.toFloat()
    for (i in 0 until holder.wakeCapacity) {
        val age = holder.wakeAgeTicks[i]
        if (age < 0) continue
        val wx = holder.wakeX[i]
        val wy = holder.wakeY[i]
        val heading = holder.wakeHeading[i].toDouble()
        val alpha = if (reducedMotion) 0.30f else (0.68f * (1f - age / (maxAge + 1f))).coerceIn(0.10f, 0.68f)
        val armLeft = heading + PI - 0.54
        val armRight = heading + PI + 0.54
        val cLeft = cos(armLeft).toFloat()
        val sLeft = sin(armLeft).toFloat()
        val cRight = cos(armRight).toFloat()
        val sRight = sin(armRight).toFloat()
        for (step in 1..3) {
            val d = 1.6f + age * 0.45f + step * 1.25f
            val stepAlpha = alpha * (1.15f - step * 0.22f)
            val lPt = p.project((wx + cLeft * d).coerceIn(4f, 188f), (wy + sLeft * d).coerceIn(32f, 116f))
            val rPt = p.project((wx + cRight * d).coerceIn(4f, 188f), (wy + sRight * d).coerceIn(32f, 116f))
            val c = tint.copy(alpha = stepAlpha)
            drawRect(c, Offset(lPt.x, lPt.y), Size(texel, texel))
            drawRect(c, Offset(rPt.x, rPt.y), Size(texel, texel))
        }
    }
}

private fun DrawScope.drawDragCausticWakeTrail(
    holder: PondWorldSessionHolder,
    p: PondSceneProjection,
    tint: Color,
    reducedMotion: Boolean,
) {
    val texel = p.scale.toFloat()
    val cap = holder.dragWakeCapacity
    val head = holder.dragWakeHeadIndex()
    val maxAge = POND_DRAG_WAKE_MAX_AGE_TICKS.toFloat()
    var prevX = Float.NaN
    var prevY = Float.NaN
    var prevSeq = -1
    for (k in 0 until cap) {
        val idx = (head + k) % cap
        val age = holder.dragWakeAgeTicks[idx]
        if (age < 0) continue
        val wx = holder.dragWakeX[idx]
        val wy = holder.dragWakeY[idx]
        val seq = holder.dragWakeSeq[idx]
        val alpha = if (reducedMotion) 0.40f else (0.78f * (1f - age / (maxAge + 1f))).coerceIn(0.10f, 0.78f)
        val pt = p.project(wx, wy)
        val c = tint.copy(alpha = alpha)
        drawRect(c, Offset(pt.x, pt.y), Size(texel, texel))
        if (age <= 4) {
            drawRect(c.copy(alpha = alpha * 0.55f), Offset(pt.x + texel, pt.y), Size(texel, texel))
            drawRect(c.copy(alpha = alpha * 0.55f), Offset(pt.x - texel, pt.y), Size(texel, texel))
        }
        if (prevX.isFinite() && seq == prevSeq + 1 && hypot(wx - prevX, wy - prevY) <= 18f) {
            val mid1 = p.project(prevX + (wx - prevX) * 0.33f, prevY + (wy - prevY) * 0.33f)
            val mid2 = p.project(prevX + (wx - prevX) * 0.67f, prevY + (wy - prevY) * 0.67f)
            val bridgeColor = tint.copy(alpha = alpha * 0.65f)
            drawRect(bridgeColor, Offset(mid1.x, mid1.y), Size(texel, texel))
            drawRect(bridgeColor, Offset(mid2.x, mid2.y), Size(texel, texel))
        }
        prevX = wx
        prevY = wy
        prevSeq = seq
    }
}

private fun DrawScope.drawHolderRipples(
    holder: PondWorldSessionHolder,
    p: PondSceneProjection,
    rippleTint: Color,
    reducedMotion: Boolean,
) {
    for (i in 0 until holder.rippleCapacity) {
        val left = holder.rippleTicksLeft[i]
        if (left <= 0) continue
        drawBioluminescentRippleRings(
            worldX = holder.rippleX[i],
            worldY = holder.rippleY[i],
            ticksLeft = left,
            maxTicks = holder.rippleMaxTicks[i].coerceAtLeast(1),
            p = p,
            rippleTint = rippleTint,
            reducedMotion = reducedMotion,
        )
    }
}

private fun DrawScope.drawPondParticles(
    holder: PondWorldSessionHolder,
    p: PondSceneProjection,
    featherColor: Color,
    dropletColor: Color,
    sparkColor: Color,
) {
    val texel = p.scale.toFloat()
    for (i in 0 until holder.particleCapacity) {
        val left = holder.particleTicksLeft[i]
        if (left <= 0) continue
        val maxT = holder.particleMaxTicks[i].coerceAtLeast(1)
        val alpha = (left.toFloat() / maxT.toFloat()).coerceIn(0.15f, 0.92f)
        val pt = p.project(holder.particleX[i], holder.particleY[i])
        when (holder.particleKind[i]) {
            0 -> drawRect(featherColor.copy(alpha = alpha), Offset(pt.x, pt.y), Size(2f * texel, texel))
            1 -> drawRect(dropletColor.copy(alpha = alpha), Offset(pt.x, pt.y), Size(texel, texel))
            else -> drawRect(sparkColor.copy(alpha = alpha), Offset(pt.x, pt.y), Size(texel, texel))
        }
    }
}

private fun DrawScope.drawBioluminescentLagoonBloom(
    center: PondScenePoint?,
    radius: Float,
    lagoonBrush: Brush?,
    tick: Int,
    mono: Boolean,
    pureOled: Boolean,
    reducedMotion: Boolean,
) {
    val alpha = resolveLagoonBloomAlpha(tick, mono, pureOled, reducedMotion)
    if (center == null || lagoonBrush == null || alpha <= 0f) return
    drawCircle(
        brush = lagoonBrush,
        radius = radius,
        center = Offset(center.x, center.y),
        alpha = alpha,
    )
}

private fun DrawScope.drawBioluminescentRippleRings(
    worldX: Float,
    worldY: Float,
    ticksLeft: Int,
    maxTicks: Int,
    p: PondSceneProjection,
    rippleTint: Color,
    reducedMotion: Boolean,
) {
    if (!worldX.isFinite() || !worldY.isFinite() || ticksLeft <= 0) return
    val centerPoint = p.project(worldX, worldY)
    val center = Offset(centerPoint.x, centerPoint.y)
    val progress = pondRippleProgress(ticksLeft, maxTicks)
    val alpha = pondRippleAlpha(progress, reducedMotion)
    val baseRadius = (10f + 16f * progress) * p.scale
    val strokePx = 0.5.dp.toPx()

    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(rippleTint.copy(alpha = alpha * 0.28f), Color.Transparent),
            center = center,
            radius = (baseRadius * 1.4f).coerceAtLeast(1f),
        ),
        radius = (baseRadius * 1.4f).coerceAtLeast(1f),
        center = center,
    )
    drawCircle(
        color = rippleTint.copy(alpha = alpha),
        radius = baseRadius,
        center = center,
        style = Stroke(width = strokePx),
    )
    drawCircle(
        color = rippleTint.copy(alpha = alpha * 0.55f),
        radius = baseRadius * 0.58f,
        center = center,
        style = Stroke(width = strokePx),
    )
}

private fun DrawScope.drawLandmarkLeicaReticles(
    landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    focusedLandmark: PondLandmarkId?,
    hoveredLandmark: PondLandmarkId?,
    nearLandmark: PondLandmarkId?,
    projection: PondSceneProjection,
    worldTick: Int,
    tokens: GooseTokens,
    rippleTint: Color,
    mono: Boolean,
    reducedMotion: Boolean,
) {
    val strokePx = 0.5.dp.toPx()
    val focusedColor = if (mono) tokens.contentPrimary else tokens.lineNow
    val lockTint = if (mono) tokens.contentPrimary else rippleTint
    for (lm in PondLandmarkId.entries) {
        val status = landmarks[lm]
        val mode = resolveLandmarkReticleMode(lm, status, focusedLandmark, hoveredLandmark, nearLandmark)
        if (mode == PondReticleMode.NONE) continue
        val slot = status?.slot ?: lm.defaultSlot
        val anchor = projection.project(slot.anchorX.toFloat(), slot.anchorY.toFloat())
        val center = Offset(anchor.x, anchor.y)
        val alpha = pondReticleAlpha(mode, worldTick, reducedMotion)
        val baseRadius = (GoosePondAtlasLut.LANDMARK_CELL_PX * 0.62f * projection.scale).coerceAtLeast(12.dp.toPx())
        if (mode == PondReticleMode.FOCUSED) {
            drawFocusedLeicaReticle(
                center = center,
                radius = baseRadius,
                strokePx = strokePx,
                lineColor = focusedColor.copy(alpha = alpha),
                accentColor = (if (status?.isUnlocked == true) lockTint else tokens.borderGraticule).copy(alpha = alpha),
            )
        } else {
            drawSurveyLeicaTicks(
                center = center,
                radius = baseRadius * 0.78f,
                strokePx = strokePx,
                color = tokens.borderGraticule.copy(alpha = alpha),
            )
        }
    }
}

private fun DrawScope.drawFocusedLeicaReticle(
    center: Offset,
    radius: Float,
    strokePx: Float,
    lineColor: Color,
    accentColor: Color,
) {
    val tickInner = radius - 3.dp.toPx()
    val tickOuter = radius + 5.dp.toPx()
    val gap = 3.dp.toPx()
    val splitSpan = 6.dp.toPx()
    drawCircle(color = accentColor, radius = radius, center = center, style = Stroke(width = strokePx))
    drawLine(lineColor, Offset(center.x, center.y - tickOuter), Offset(center.x, center.y - tickInner), strokeWidth = strokePx)
    drawLine(lineColor, Offset(center.x, center.y + tickInner), Offset(center.x, center.y + tickOuter), strokeWidth = strokePx)
    drawLine(lineColor, Offset(center.x - tickOuter, center.y), Offset(center.x - tickInner, center.y), strokeWidth = strokePx)
    drawLine(lineColor, Offset(center.x + tickInner, center.y), Offset(center.x + tickOuter, center.y), strokeWidth = strokePx)
    drawLine(accentColor, Offset(center.x - splitSpan, center.y), Offset(center.x - gap, center.y), strokeWidth = strokePx)
    drawLine(accentColor, Offset(center.x + gap, center.y), Offset(center.x + splitSpan, center.y), strokeWidth = strokePx)
}

private fun DrawScope.drawSurveyLeicaTicks(
    center: Offset,
    radius: Float,
    strokePx: Float,
    color: Color,
) {
    val arm = 3.dp.toPx()
    drawLine(color, Offset(center.x, center.y - radius - arm), Offset(center.x, center.y - radius), strokeWidth = strokePx)
    drawLine(color, Offset(center.x, center.y + radius), Offset(center.x, center.y + radius + arm), strokeWidth = strokePx)
    drawLine(color, Offset(center.x - radius - arm, center.y), Offset(center.x - radius, center.y), strokeWidth = strokePx)
    drawLine(color, Offset(center.x + radius, center.y), Offset(center.x + radius + arm, center.y), strokeWidth = strokePx)
}

private fun DrawScope.drawFeedCrumbs(
    holder: PondWorldSessionHolder,
    p: PondSceneProjection,
    crumbColor: Color,
    highlightColor: Color,
    rippleTint: Color,
) {
    val texel = p.scale.toFloat()
    val strokePx = 0.5.dp.toPx()
    for (i in 0 until POND_FEED_CRUMB_COUNT) {
        val st = holder.crumbState[i]
        if (st == 0) continue
        val wx = holder.crumbX[i]
        val wy = holder.crumbY[i]
        val groundPt = p.project(wx, wy)
        if (st == 1) {
            drawRect(rippleTint.copy(alpha = 0.28f), Offset(groundPt.x, groundPt.y), Size(2f * texel, texel))
            val airPt = p.project(wx, (wy - holder.crumbArcHeight[i]).coerceAtLeast(18f))
            drawRect(crumbColor, Offset(airPt.x, airPt.y), Size(2f * texel, 2f * texel))
            drawRect(highlightColor, Offset(airPt.x, airPt.y), Size(texel, texel))
        } else {
            drawCircle(
                color = rippleTint.copy(alpha = 0.42f),
                radius = 5f * texel,
                center = Offset(groundPt.x, groundPt.y),
                style = Stroke(width = strokePx),
            )
            drawRect(crumbColor, Offset(groundPt.x, groundPt.y), Size(2f * texel, 2f * texel))
            drawRect(highlightColor, Offset(groundPt.x, groundPt.y), Size(texel, texel))
        }
    }
}

private fun DrawScope.drawPondWeather(
    p: PondSceneProjection,
    weather: PondWeather,
    tick: Int,
    color: Color,
    rippleTint: Color,
    mono: Boolean,
) {
    if (weather == PondWeather.Still) return
    val rain = weather == PondWeather.Rain
    val texel = p.scale.toFloat()
    val ink = color.copy(alpha = if (rain) 0.38f else 0.24f)
    val splashInk = (if (mono) color else rippleTint).copy(alpha = 0.55f)
    for (i in 0 until (if (rain) 32 else 12)) {
        val x = Math.floorMod(i * 73 + tick * (if (rain) 2 else 5), p.playColumns)
        val y = Math.floorMod(i * 47 + (if (rain) tick * 7 else 0), p.playRows)
        val start = Offset(x * texel, y * texel)
        for (step in 0..2) {
            val offset = if (rain) Offset(-step * texel, step * texel) else Offset(step * texel, 0f)
            drawRect(ink, start + offset, Size(texel, texel))
        }
        if (rain && (tick + i) % 4 == 0 && GoosePondBackdropRaster.signedDepthAt(p, x, y) > 0f) {
            drawRect(splashInk, start + Offset(-texel, texel), Size(3 * texel, texel))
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
    val boxes = buildLandmarkHitBoxes(projection, landmarks)
    return projection.classify(point, minimumTouchPx, projection.gooseRect(state, offWrist), cameos, boxes)
}

internal fun findHoveredLandmark(
    projection: PondSceneProjection,
    point: PondScenePoint,
    minimumTouchPx: Float,
    landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
): PondLandmarkId? {
    val half = (minimumTouchPx * 0.5f).coerceAtLeast(16f)
    var best: PondLandmarkId? = null
    var bestDist = Float.MAX_VALUE
    for (box in buildLandmarkHitBoxes(projection, landmarks)) {
        val dx = point.x - box.anchor.x
        val dy = point.y - box.anchor.y
        if (abs(dx) <= half && abs(dy) <= half) {
            val d2 = dx * dx + dy * dy
            if (d2 < bestDist) {
                bestDist = d2
                best = box.id
            }
        }
    }
    return best
}

private fun buildLandmarkHitBoxes(
    projection: PondSceneProjection,
    landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
): List<PondLandmarkHitBox> = PondLandmarkId.entries.map { id ->
    val status = landmarks[id]
    val slot = status?.slot ?: id.defaultSlot
    val anchor = projection.project(slot.anchorX.toFloat(), slot.anchorY.toFloat())
    val size = if (status?.isUnlocked == true) GoosePondAtlasLut.LANDMARK_CELL_PX else PondSpriteTile.SURVEY_STAKE.sizePx
    PondLandmarkHitBox(id, anchor, PondSceneRect.centered(anchor, size * projection.scale))
}

private fun PondSceneProjection.centeredSprite(x: Float, y: Float, size: Int): PondSceneRect =
    PondSceneRect.centered(project(x, y), size * scale)

private fun PondSceneProjection.gooseRect(state: PondWorldState, offWrist: Boolean): PondSceneRect {
    val anchor = project(state.gooseX, state.gooseY)
    val swimming = !offWrist && state.isSwimming
    val foot = if (swimming) 32 else 35
    val hop = if (!offWrist && state.mode == PondBehaviorMode.HONK_BURST) 4 else 0
    return PondSceneRect(
        anchor.x.toInt() - 20 * gooseScale,
        anchor.y.toInt() - (foot + hop) * gooseScale,
        GooseTwinAtlasLut.CHAR_CELL_PX * gooseScale,
        GoosePondWorldEngine.spriteSrcHeight(swimming) * gooseScale,
    )
}

private fun DrawScope.blitPondFloraAndRipples(
    pondTiles: ImageBitmap,
    rolePondTiles: Array<ImageBitmap>?,
    ripplePondTiles: ImageBitmap?,
    state: PondWorldState,
    ecology: PondEcologyTier,
    projection: PondSceneProjection,
    worldTick: Int,
    spriteFilters: Array<ColorFilter>,
    rippleFilter: ColorFilter,
    rippleTint: Color,
    reducedMotion: Boolean,
) {
    val pads = GoosePondWorldEngine.activeLilypads(ecology)
    val padTile = PondSpriteTile.LOTUS_LILYPAD
    val padRoleOrd = padTile.signalRole.ordinal
    val padAtlas = rolePondTiles?.get(padRoleOrd) ?: pondTiles
    val padFilter = if (rolePondTiles != null) null else spriteFilters[padRoleOrd]
    for (i in pads.indices) {
        val pad = pads[i]
        val frame = if (pad.hasBloom && ecology == PondEcologyTier.HIGH) 1 else 0
        blitWorldCenteredTile(
            atlas = padAtlas,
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
    val reedRoleOrd = reedTile.signalRole.ordinal
    val reedAtlas = rolePondTiles?.get(reedRoleOrd) ?: pondTiles
    val reedFilter = if (rolePondTiles != null) null else spriteFilters[reedRoleOrd]
    for (i in reeds.indices) {
        val reed = reeds[i]
        blitWorldCenteredTile(
            atlas = reedAtlas,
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
        drawBioluminescentRippleRings(
            worldX = rx,
            worldY = ry,
            ticksLeft = state.tapRippleTicksLeft,
            maxTicks = GoosePondWorldEngine.TAP_RIPPLE_TICKS,
            p = projection,
            rippleTint = rippleTint,
            reducedMotion = reducedMotion,
        )
        val rippleTile = PondSpriteTile.TAP_WATER_RIPPLE
        val rFrame = GoosePondWorldEngine.tapRippleFrameIndex(state.tapRippleTicksLeft)
        blitWorldCenteredTile(
            atlas = ripplePondTiles ?: pondTiles,
            srcX = GoosePondAtlasLut.spriteSrcX(rippleTile, rFrame),
            srcY = GoosePondAtlasLut.spriteSrcY(rippleTile),
            srcSize = rippleTile.sizePx,
            worldCenterX = rx,
            worldCenterY = ry,
            projection = projection,
            colorFilter = if (ripplePondTiles != null) null else rippleFilter,
        )
    }
}

private fun DrawScope.blitPondLandmarksAndDinghy(
    pondTiles: ImageBitmap,
    rolePondTiles: Array<ImageBitmap>?,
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
    val copperOrd = TwinSignalRole.COPPER_WARNING.ordinal
    val copperAtlas = rolePondTiles?.get(copperOrd) ?: pondTiles
    val copperFilter = if (rolePondTiles != null) null else spriteFilters[copperOrd]

    for (lm in PondLandmarkId.entries) {
        val status = landmarks[lm]
        val slot = status?.slot ?: lm.defaultSlot
        val ax = slot.anchorX.toFloat()
        val ay = slot.anchorY.toFloat()
        val tier = status?.tier ?: 0
        val lmOrd = lm.accentRole.ordinal
        val lmAtlas = rolePondTiles?.get(lmOrd) ?: pondTiles
        val lmFilter = if (rolePondTiles != null) null else spriteFilters[lmOrd]

        if (tier >= 1) {
            if (isNight || lm == PondLandmarkId.COZY_CAMPFIRE || lm == PondLandmarkId.LAB_GREENHOUSE) {
                blitWorldCenteredTile(
                    atlas = lmAtlas,
                    srcX = GoosePondAtlasLut.spriteSrcX(haloTile, haloFrame),
                    srcY = GoosePondAtlasLut.spriteSrcY(haloTile),
                    srcSize = haloTile.sizePx,
                    worldCenterX = ax,
                    worldCenterY = ay,
                    projection = projection,
                    colorFilter = lmFilter,
                )
            }
            blitWorldCenteredTile(
                atlas = lmAtlas,
                srcX = GoosePondAtlasLut.landmarkSrcX(lm.tile, tier),
                srcY = GoosePondAtlasLut.landmarkSrcY(lm.tile, tier),
                srcSize = GoosePondAtlasLut.LANDMARK_CELL_PX,
                worldCenterX = ax,
                worldCenterY = ay,
                projection = projection,
                colorFilter = lmFilter,
            )
            if (lm == PondLandmarkId.ESPRESSO_SHACK || (lm == PondLandmarkId.CEDAR_TRACK && tier >= 2)) {
                blitWorldCenteredTile(
                    atlas = copperAtlas,
                    srcX = GoosePondAtlasLut.spriteSrcX(steamTile, steamFrame),
                    srcY = GoosePondAtlasLut.spriteSrcY(steamTile),
                    srcSize = steamTile.sizePx,
                    worldCenterX = ax + 3f,
                    worldCenterY = ay - 14f,
                    projection = projection,
                    colorFilter = copperFilter,
                )
            }
        } else {
            blitWorldCenteredTile(
                atlas = copperAtlas,
                srcX = GoosePondAtlasLut.spriteSrcX(stakeTile, 0),
                srcY = GoosePondAtlasLut.spriteSrcY(stakeTile),
                srcSize = stakeTile.sizePx,
                worldCenterX = ax,
                worldCenterY = ay,
                projection = projection,
                colorFilter = copperFilter,
            )
        }
    }

    if (landmarks[PondLandmarkId.SAILING_PIER]?.isUnlocked == true) {
        val dinghyTile = PondSpriteTile.TACKING_POND_DINGHY
        val dFrame = (worldTick ushr 1) and 1
        val dinghyOrd = dinghyTile.signalRole.ordinal
        blitMirroredWorldSprite(
            atlas = rolePondTiles?.get(dinghyOrd) ?: pondTiles,
            tile = dinghyTile,
            frame = dFrame,
            worldCenterX = state.dinghyX,
            worldCenterY = state.dinghyY,
            facingDir = state.dinghyDir,
            projection = projection,
            colorFilter = if (rolePondTiles != null) null else spriteFilters[dinghyOrd],
        )
    }
}

private fun DrawScope.blitPondCameosAndGoose(
    twinAtlas: ImageBitmap,
    pondTiles: ImageBitmap,
    roleTwinAtlases: Array<ImageBitmap>?,
    rolePondTiles: Array<ImageBitmap>?,
    rippleTwinAtlas: ImageBitmap?,
    state: PondWorldState,
    basePlan: TwinRenderPlan,
    landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    projection: PondSceneProjection,
    spriteFilters: Array<ColorFilter>,
    rippleFilter: ColorFilter,
    rippleTint: Color,
    reducedMotion: Boolean,
) {
    blitPondCameoSprites(pondTiles, rolePondTiles, state, projection, spriteFilters)
    val charScale = projection.gooseScale.toFloat()
    val copperOrd = TwinSignalRole.COPPER_WARNING.ordinal
    val copperTwinAtlas = roleTwinAtlases?.get(copperOrd) ?: twinAtlas
    val copperFilter = if (roleTwinAtlases != null) null else spriteFilters[copperOrd]
    val bounds = projection.gooseRect(state, basePlan.state == TwinStateId.OFF_WRIST)

    if (basePlan.state == TwinStateId.OFF_WRIST) {
        val signAnim = TwinBaseAnim.OFF_WRIST_SIGNPOST
        withTransform({ translate(left = bounds.left.toFloat(), top = bounds.top.toFloat()) }) {
            blitScaledQuad(
                atlas = copperTwinAtlas,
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

    if (state.isSwimming) {
        val rippleFx = TwinAmbientFx.COVE_RIPPLE
        val fxFrame = (state.tick ushr 1) and 1
        drawBioluminescentRippleRings(
            worldX = state.gooseX,
            worldY = state.gooseY + 1f,
            ticksLeft = 4,
            maxTicks = GoosePondWorldEngine.TAP_RIPPLE_TICKS,
            p = projection,
            rippleTint = rippleTint,
            reducedMotion = reducedMotion,
        )
        blitWorldCenteredTile(
            atlas = rippleTwinAtlas ?: twinAtlas,
            srcX = GooseTwinAtlasLut.ambientFxSrcX(rippleFx, fxFrame),
            srcY = GooseTwinAtlasLut.ambientFxSrcY(rippleFx),
            srcSize = rippleFx.sizePx,
            worldCenterX = state.gooseX,
            worldCenterY = state.gooseY + 1f,
            projection = projection,
            colorFilter = if (rippleTwinAtlas != null) null else rippleFilter,
        )
    }

    if (state.mode == PondBehaviorMode.HONK_BURST && state.modeTicksRemaining > 0) {
        drawBioluminescentRippleRings(
            worldX = state.gooseX,
            worldY = state.gooseY,
            ticksLeft = state.modeTicksRemaining,
            maxTicks = GoosePondWorldEngine.HONK_BURST_TICKS,
            p = projection,
            rippleTint = rippleTint,
            reducedMotion = reducedMotion,
        )
    }

    val effPlan = GoosePondWorldEngine.effectivePondRenderPlan(basePlan, state, landmarks)
    val atlasAnim = when {
        state.mode == PondBehaviorMode.HONK_BURST -> TwinBaseAnim.HONK_JUMP
        effPlan.loop == CoreLoopId.HONK_JUMP -> TwinBaseAnim.IDLE_PERCH
        else -> toAtlasAnim(effPlan.loop)
    }
    val frameIdx = GoosePondWorldEngine.spriteFrameIndex(state, atlasAnim.frameCount)
    val socketWord = GooseTwinAtlasLut.socketWord(atlasAnim, frameIdx)
    val srcRows = GoosePondWorldEngine.spriteSrcHeight(state.isSwimming)
    val pivotPx = 20f * charScale

    withTransform({
        translate(left = bounds.left.toFloat(), top = bounds.top.toFloat())
        if (state.facingDir < 0) {
            scale(scaleX = -1f, scaleY = 1f, pivot = Offset(pivotPx, pivotPx))
        }
    }) {
        effPlan.sockets[SocketSlot.MOUNT]?.let { mountProp ->
            blitSocketProp(twinAtlas, toAtlasProp(mountProp), socketWord, 0, 0, frameIdx, charScale, spriteFilters, roleTwinAtlases)
        }
        blitScaledQuad(
            atlas = copperTwinAtlas,
            srcX = GooseTwinAtlasLut.animSrcX(atlasAnim, frameIdx),
            srcY = GooseTwinAtlasLut.animSrcY(atlasAnim, frameIdx),
            srcW = GooseTwinAtlasLut.CHAR_CELL_PX,
            srcH = srcRows,
            logicalX = 0,
            logicalY = 0,
            scale = charScale,
            colorFilter = copperFilter,
        )
        blitEquippedProps(twinAtlas, effPlan, socketWord, 0, 0, frameIdx, charScale, spriteFilters, roleTwinAtlases)
    }
}

private fun DrawScope.blitPondCameoSprites(
    pondTiles: ImageBitmap,
    rolePondTiles: Array<ImageBitmap>?,
    state: PondWorldState,
    projection: PondSceneProjection,
    spriteFilters: Array<ColorFilter>,
) {
    val worldTick = state.tick
    if (state.cameoSpecies == PondCameoSpecies.PERTH_BLACK_SWAN) {
        val swanTile = PondSpriteTile.PERTH_BLACK_SWAN
        val swanOrd = swanTile.signalRole.ordinal
        blitMirroredWorldSprite(
            atlas = rolePondTiles?.get(swanOrd) ?: pondTiles,
            tile = swanTile,
            frame = (worldTick ushr 1) and 1,
            worldCenterX = state.cameoX,
            worldCenterY = state.cameoY,
            facingDir = state.cameoFacingDir,
            projection = projection,
            colorFilter = if (rolePondTiles != null) null else spriteFilters[swanOrd],
        )
        if (state.hasCompanionFrog) {
            val frogTile = PondSpriteTile.LILYPAD_FROG
            val frogOrd = frogTile.signalRole.ordinal
            blitWorldCenteredTile(
                atlas = rolePondTiles?.get(frogOrd) ?: pondTiles,
                srcX = GoosePondAtlasLut.spriteSrcX(frogTile, (worldTick ushr 2) and 1),
                srcY = GoosePondAtlasLut.spriteSrcY(frogTile),
                srcSize = frogTile.sizePx,
                worldCenterX = state.companionFrogX,
                worldCenterY = state.companionFrogY,
                projection = projection,
                colorFilter = if (rolePondTiles != null) null else spriteFilters[frogOrd],
            )
        }
    } else if (state.cameoSpecies == PondCameoSpecies.LILYPAD_FROG) {
        val frogTile = PondSpriteTile.LILYPAD_FROG
        val frogOrd = frogTile.signalRole.ordinal
        blitWorldCenteredTile(
            atlas = rolePondTiles?.get(frogOrd) ?: pondTiles,
            srcX = GoosePondAtlasLut.spriteSrcX(frogTile, (worldTick ushr 2) and 1),
            srcY = GoosePondAtlasLut.spriteSrcY(frogTile),
            srcSize = frogTile.sizePx,
            worldCenterX = state.cameoX,
            worldCenterY = state.cameoY,
            projection = projection,
            colorFilter = if (rolePondTiles != null) null else spriteFilters[frogOrd],
        )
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
    colorFilter: ColorFilter?,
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
    colorFilter: ColorFilter?,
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
