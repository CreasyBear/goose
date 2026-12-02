package com.noop.ui.goose.twin

import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.R
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GooseTwinAtlasLut
import com.noop.biohack.twin.SocketSlot
import com.noop.biohack.twin.TwinAmbientFx
import com.noop.biohack.twin.TwinBackdrop
import com.noop.biohack.twin.TwinBackdropId
import com.noop.biohack.twin.TwinBaseAnim
import com.noop.biohack.twin.TwinProp
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinSignalRole
import com.noop.biohack.twin.TwinSocket
import com.noop.biohack.twin.TwinStateId
import com.noop.ui.goose.GooseShapes
import com.noop.ui.goose.GooseTheme
import com.noop.ui.goose.GooseTokens
import com.noop.ui.goose.GooseType
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

internal const val HERO_DIAL_ITEM_KEY: String = "hero_dial"
internal const val IDLE_PERCH_LATCH_MS: Long = 14_000L
internal const val HONK_BURST_FRAMES: Int = 6
internal const val TWIN_DIAL_OUTER_DP: Int = 196
internal const val TWIN_PORTHOLE_DIAMETER_DP: Int = 168
internal const val TWIN_PORTHOLE_OFFSET_Y_DP: Int = 0
internal const val TWIN_THROAT_BOTTOM_PADDING_DP: Int = 9
internal const val TWIN_THROAT_MAX_WIDTH_DP: Int = 114
internal const val TWIN_COACH_PILL_TOP_PADDING_DP: Int = 6
internal const val TWIN_COACH_PILL_END_PADDING_DP: Int = 0
private const val HONK_FRAME_PERIOD_MS: Long = 125L
private const val IDLE_MICRO_BURST_FRAMES: Int = 5
private const val IDLE_MICRO_BURST_PERIOD_MS: Long = 240L
internal const val STAGE_LOGICAL_PX: Int = 96
internal const val CHAR_LOGICAL_X: Int = 28
internal const val CHAR_LOGICAL_Y: Int = 30

/**
 * Pure 4-Gate Hardware Ticker predicate (`G1` lifecycle, `G2` scroll-freeze, `G3` viewport
 * visibility, `G4` reduced-motion + static `OFF_WRIST` / post-burst `HONK_JUMP` pause).
 */
internal fun shouldRunTwinTicker(
    lifecycleStarted: Boolean,
    isHeroVisible: Boolean,
    isScrolling: Boolean,
    reducedMotion: Boolean,
    loop: CoreLoopId,
    honkFramesLeft: Int,
    isModalOccluded: Boolean = false,
): Boolean {
    if (!lifecycleStarted || !isHeroVisible || isScrolling || reducedMotion || isModalOccluded) return false
    if (honkFramesLeft <= 0 && (loop == CoreLoopId.OFF_WRIST_SIGNPOST || loop == CoreLoopId.HONK_JUMP)) {
        return false
    }
    return true
}

/**
 * Builds a single-pass GPU [ColorMatrix] for the 4-entry orthonormal RGB basis in
 * `res/drawable-nodpi/goose_twin_atlas.png` (`0b00=Transparent, 0b01=R, 0b10=G, 0b11=B`).
 * Zero raw hex literals; zero CPU pixel loops.
 */
internal fun buildOrthonormalBasisColorMatrix(
    rChannel: Color,
    gChannel: Color,
    bChannel: Color,
): ColorMatrix = ColorMatrix(
    floatArrayOf(
        rChannel.red, gChannel.red, bChannel.red, 0f, 0f,
        rChannel.green, gChannel.green, bChannel.green, 0f, 0f,
        rChannel.blue, gChannel.blue, bChannel.blue, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    ),
)

internal fun resolveTwinSignalColor(
    tokens: GooseTokens,
    role: TwinSignalRole,
    monoLeica1Bit: Boolean,
): Color {
    if (monoLeica1Bit) return tokens.contentPrimary
    return when (role) {
        TwinSignalRole.COPPER_WARNING -> tokens.signalWarning
        TwinSignalRole.RECOVERY_HIGH -> tokens.signalRecoveryHigh
        TwinSignalRole.RECOVERY_MID -> tokens.signalRecoveryMid
        TwinSignalRole.RECOVERY_LOW -> tokens.signalRecoveryLow
        TwinSignalRole.STRAIN -> tokens.signalStrain
        TwinSignalRole.SLEEP -> tokens.signalSleep
        TwinSignalRole.LAB_ACTIVE -> tokens.signalLabActive
    }
}

internal fun buildTwinBackdropFilter(
    tokens: GooseTokens,
    monoLeica1Bit: Boolean,
): ColorFilter {
    val mid = if (monoLeica1Bit) tokens.surfaceInstrument else tokens.contentSecondary
    val accent = if (monoLeica1Bit) tokens.contentPrimary else tokens.signalWarning
    return ColorFilter.colorMatrix(
        buildOrthonormalBasisColorMatrix(
            rChannel = mid,
            gChannel = tokens.contentPrimary,
            bChannel = accent,
        ),
    )
}

internal fun buildTwinSpriteFilter(
    tokens: GooseTokens,
    role: TwinSignalRole,
    monoLeica1Bit: Boolean,
): ColorFilter = ColorFilter.colorMatrix(
    buildOrthonormalBasisColorMatrix(
        rChannel = tokens.surfaceInstrument,
        gChannel = tokens.contentPrimary,
        bChannel = resolveTwinSignalColor(tokens, role, monoLeica1Bit),
    ),
)

internal fun toAtlasBackdrop(backdrop: TwinBackdropId): TwinBackdrop = when (backdrop) {
    TwinBackdropId.DAWN_COVE -> TwinBackdrop.DAWN_COVE
    TwinBackdropId.DAY_COVE -> TwinBackdrop.DAY_COVE
    TwinBackdropId.DUSK_COVE -> TwinBackdrop.DUSK_COVE
    TwinBackdropId.NIGHT_CAMPFIRE_COVE -> TwinBackdrop.NIGHT_CAMPFIRE
    TwinBackdropId.OPEN_WATER_REGATTA -> TwinBackdrop.SAILING_REGATTA
}

internal fun toAtlasAnim(loop: CoreLoopId): TwinBaseAnim = when (loop) {
    CoreLoopId.IDLE_PERCH -> TwinBaseAnim.IDLE_PERCH
    CoreLoopId.WADDLE -> TwinBaseAnim.WADDLE
    CoreLoopId.Z4_Z5_SPRINT -> TwinBaseAnim.Z4_Z5_SPRINT
    CoreLoopId.POST_MEAL_PECK_GULP -> TwinBaseAnim.POST_MEAL_PECK_GULP
    CoreLoopId.SLEEP_LOAF -> TwinBaseAnim.SLEEP_LOAF
    CoreLoopId.BATEMAN_WIRED_EYE -> TwinBaseAnim.BATEMAN_WIRED_EYE
    CoreLoopId.BREATHWORK_FLOAT -> TwinBaseAnim.BREATHWORK_FLOAT
    CoreLoopId.HONK_JUMP -> TwinBaseAnim.HONK_JUMP
    CoreLoopId.OFF_WRIST_SIGNPOST -> TwinBaseAnim.OFF_WRIST_SIGNPOST
}

internal fun toAtlasProp(prop: TwinPropId): TwinProp = when (prop) {
    TwinPropId.CAPTAINS_HAT -> TwinProp.CAPTAINS_HAT
    TwinPropId.TACKING_DINGHY_MOUNT -> TwinProp.TACKING_DINGHY
    TwinPropId.SEA_SPRAY_AURA -> TwinProp.SEA_SPRAY_AURA
    TwinPropId.CARBON_RUNNING_SHOES -> TwinProp.CARBON_PLATE_SHOES
    TwinPropId.TERRY_SWEATBAND -> TwinProp.SWEATBAND
    TwinPropId.SPEED_LINES_AURA -> TwinProp.SPEED_LINES_AURA
    TwinPropId.PIXEL_ROAD_BICYCLE -> TwinProp.PIXEL_ROAD_BICYCLE
    TwinPropId.TRI_AERO_HELMET -> TwinProp.TRI_AERO_HELMET
    TwinPropId.DRAFTING_TUCK_CAPE -> TwinProp.SPEED_LINES_AURA
    TwinPropId.TINY_KETTLEBELL -> TwinProp.TINY_KETTLEBELL
    TwinPropId.CHALK_CLAP_AURA -> TwinProp.CHALK_CLAP_AURA
    TwinPropId.KNITTED_BAYER_BLANKET -> TwinProp.KNITTED_BLANKET
    TwinPropId.CAMPFIRE_CHAIR -> TwinProp.CAMPFIRE_CHAIR
    TwinPropId.SLEEP_CAP -> TwinProp.SLEEP_CAP
    TwinPropId.LAB_GOGGLES -> TwinProp.LAB_GOGGLES
    TwinPropId.MOKA_ESPRESSO_POT -> TwinProp.MOKA_ESPRESSO_POT
    TwinPropId.MINING_HEADLAMP_0142 -> TwinProp.MINING_HEADLAMP_0142
    TwinPropId.TINFOIL_NOOTROPIC_CROWN -> TwinProp.TINFOIL_CROWN
    TwinPropId.COACH_PEEK_BUBBLE -> TwinProp.COACH_PEEK_BUBBLE
    TwinPropId.SOURDOUGH_LOAF -> TwinProp.SOURDOUGH_LOAF
    TwinPropId.OCCAMS_RAZOR_CREST -> TwinProp.POPPER_MOLT_AURA
    TwinPropId.POLARIZED_YACHT_SHADES -> TwinProp.POLARIZED_SHADES
}

internal fun resolveAmbientFx(backdrop: TwinBackdrop): TwinAmbientFx = when (backdrop) {
    TwinBackdrop.NIGHT_CAMPFIRE -> TwinAmbientFx.CAMPFIRE_FLAME
    TwinBackdrop.SAILING_REGATTA -> TwinAmbientFx.REGATTA_WHITECAP
    TwinBackdrop.DAWN_COVE,
    TwinBackdrop.DAY_COVE,
    TwinBackdrop.DUSK_COVE,
    -> TwinAmbientFx.COVE_RIPPLE
}

@Composable
internal fun rememberTwinAtlasBitmap(): ImageBitmap =
    ImageBitmap.imageResource(R.drawable.goose_twin_atlas)

/**
 * Leaf `@Composable` hosted inside `GooseEditorialDial`'s invariant `196.dp × 196.dp` Box when
 * `KEY_GOOSE_TWIN_ENABLED == true`. Preserves `0.0dp` vertical shift and `0` parent recompositions
 * per animation tick.
 */
@Composable
internal fun BoxScope.GooseTwinDialAperture(
    plan: TwinRenderPlan,
    kicker: String,
    valueText: String,
    compactTierText: String,
    monoLeica1Bit: Boolean,
    honkSeq: Int,
    honkBurstActive: Boolean,
    listState: LazyListState,
    onHonkTap: () -> Unit,
    onScoreTap: () -> Unit,
    isModalOccluded: Boolean = false,
    onOpenPond: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val atlas = rememberTwinAtlasBitmap()
    val reducedMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }
    val isScrolling by remember(listState) {
        derivedStateOf { listState.isScrollInProgress }
    }
    val isHeroVisible by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo.visibleItemsInfo
            info.isEmpty() || info.any { it.key == HERO_DIAL_ITEM_KEY }
        }
    }

    // Draw-phase-only states: NEVER read in @Composable body -> 0 recompositions per tick!
    val tickState = remember { mutableIntStateOf(0) }
    val honkFramesState = remember { mutableIntStateOf(0) }

    LaunchedEffect(honkSeq) {
        if (honkSeq > 0) {
            honkFramesState.intValue = if (reducedMotion || plan.state == TwinStateId.OFF_WRIST) 0 else HONK_BURST_FRAMES
            tickState.intValue = (tickState.intValue + 1) and 0x7FFF
        }
    }

    val gateOpen = shouldRunTwinTicker(
        lifecycleStarted = true,
        isHeroVisible = isHeroVisible,
        isScrolling = isScrolling,
        reducedMotion = reducedMotion,
        loop = plan.loop,
        honkFramesLeft = if (honkBurstActive && plan.state != TwinStateId.OFF_WRIST) 1 else 0,
        isModalOccluded = isModalOccluded,
    )
    LaunchedEffect(lifecycle, gateOpen, plan.loop, plan.framePeriodMs, honkSeq) {
        if (!gateOpen) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            runApertureShutterLoop(
                loop = plan.loop,
                framePeriodMs = plan.framePeriodMs,
                tickState = tickState,
                honkFramesState = honkFramesState,
            )
        }
    }

    GooseTwinMipCanvas(
        atlas = atlas,
        plan = plan,
        kicker = kicker,
        monoLeica1Bit = monoLeica1Bit,
        reducedMotion = reducedMotion,
        tickState = tickState,
        honkFramesState = honkFramesState,
        onHonkTap = onHonkTap,
        onOpenPond = onOpenPond,
        modifier = Modifier
            .align(Alignment.Center)
            .offset(y = TWIN_PORTHOLE_OFFSET_Y_DP.dp),
    )

    GooseTwinThroatReadout(
        valueText = valueText,
        compactTierText = compactTierText,
        onScoreTap = onScoreTap,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = TWIN_THROAT_BOTTOM_PADDING_DP.dp),
    )
}

internal suspend fun runApertureShutterLoop(
    loop: CoreLoopId,
    framePeriodMs: Long,
    tickState: MutableIntState,
    honkFramesState: MutableIntState,
) {
    while (true) {
        if (honkFramesState.intValue > 0) {
            delay(HONK_FRAME_PERIOD_MS)
            honkFramesState.intValue = (honkFramesState.intValue - 1).coerceAtLeast(0)
            tickState.intValue = (tickState.intValue + 1) and 0x7FFF
            continue
        }
        if (loop == CoreLoopId.OFF_WRIST_SIGNPOST || loop == CoreLoopId.HONK_JUMP) {
            return
        }
        if (loop == CoreLoopId.IDLE_PERCH) {
            // Calm Green Idle: 14.0s true 0-fps latch -> 0 Choreographer wakeups
            delay(IDLE_PERCH_LATCH_MS)
            repeat(IDLE_MICRO_BURST_FRAMES) {
                delay(IDLE_MICRO_BURST_PERIOD_MS)
                tickState.intValue = (tickState.intValue + 1) and 0x7FFF
            }
            continue
        }
        val effectivePeriod = if (framePeriodMs > 0L) framePeriodMs else loop.defaultFramePeriodMs
        if (effectivePeriod <= 0L) return
        delay(effectivePeriod)
        tickState.intValue = (tickState.intValue + 1) and 0x7FFF
    }
}

@Composable
private fun GooseTwinMipCanvas(
    atlas: ImageBitmap,
    plan: TwinRenderPlan,
    kicker: String,
    monoLeica1Bit: Boolean,
    reducedMotion: Boolean,
    tickState: IntState,
    honkFramesState: IntState,
    onHonkTap: () -> Unit,
    onOpenPond: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val a11yState = plan.state.name.lowercase().replace('_', ' ')
    Box(
        modifier = modifier
            .size(TWIN_PORTHOLE_DIAMETER_DP.dp)
            .clip(CircleShape)
            .semantics {
                role = Role.Button
                contentDescription = "Silly Goose biometric twin, $a11yState. Honk trigger."
                if (onOpenPond != null) {
                    onLongClick(label = "Open Pocket Pond world") {
                        onOpenPond()
                        true
                    }
                }
            }
            .pointerInput(onHonkTap, onOpenPond) {
                detectTapGestures(
                    onTap = { onHonkTap() },
                    onLongPress = if (onOpenPond != null) {
                        { onOpenPond() }
                    } else {
                        null
                    },
                )
            }
            .drawWithCache {
                val shadow = tokens.surfaceInstrument
                val hairline = tokens.borderHairline
                val backdropFilter = buildTwinBackdropFilter(tokens, monoLeica1Bit)
                val spriteFilters = Array(TwinSignalRole.entries.size) { idx ->
                    buildTwinSpriteFilter(tokens, TwinSignalRole.entries[idx], monoLeica1Bit)
                }
                val bevelStrokePx = 1.dp.toPx()
                val bevelStroke = Stroke(width = bevelStrokePx)

                onDrawBehind {
                    val tick = if (reducedMotion) 0 else tickState.intValue
                    val honkLeft = honkFramesState.intValue
                    drawRect(color = shadow)
                    blitTwinPortholeQuads(
                        atlas = atlas,
                        plan = plan,
                        tick = tick,
                        honkFramesLeft = honkLeft,
                        backdropFilter = backdropFilter,
                        spriteFilters = spriteFilters,
                    )
                    drawCircle(
                        color = hairline,
                        radius = (size.minDimension - bevelStrokePx) * 0.5f,
                        style = bevelStroke,
                    )
                }
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        Text(
            text = kicker.uppercase(),
            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
            maxLines = 1,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}

@Composable
private fun GooseTwinThroatReadout(
    valueText: String,
    compactTierText: String,
    onScoreTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .widthIn(max = TWIN_THROAT_MAX_WIDTH_DP.dp)
            .clip(GooseShapes.Pill)
            .background(tokens.surfaceInstrument)
            .border(width = 1.dp, color = tokens.borderHairline, shape = GooseShapes.Pill)
            .clickable(role = Role.Button, onClick = onScoreTap)
            .padding(horizontal = 12.dp, vertical = 2.dp),
    ) {
        Text(
            text = valueText,
            style = GooseType.DialNumber.copy(color = tokens.contentPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = compactTierText,
            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun GooseTwinCoachBubblePill(
    expanded: Boolean,
    hasConfounderAlert: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val borderColor = if (hasConfounderAlert || expanded) tokens.signalWarning else tokens.borderDockActive
    val dotColor = if (hasConfounderAlert) tokens.signalWarning else tokens.contentPrimary
    Box(
        modifier = modifier
            .clip(GooseShapes.Pill)
            .background(tokens.surfaceInstrument)
            .border(width = 1.dp, color = borderColor, shape = GooseShapes.Pill)
            .clickable(
                role = Role.Button,
                onClickLabel = "Toggle Coach Symbiote slab",
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (expanded) "×" else "···",
            style = GooseType.MonoLabel.copy(color = dotColor),
            maxLines = 1,
        )
    }
}

/**
 * Compact `32×32` `surfaceInstrument` bezel rendering the active hat-wearing goose for
 * [GooseSymbioteCoachSlab]. Reuses the exact cached atlas and orthonormal GPU filter.
 */
@Composable
internal fun GooseTwinAvatarBezel(
    plan: TwinRenderPlan,
    monoLeica1Bit: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val atlas = rememberTwinAtlasBitmap()
    Box(
        modifier = modifier
            .size(32.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceInstrument)
            .border(width = 1.dp, color = tokens.borderHairline, shape = GooseShapes.Control)
            .drawWithCache {
                val spriteFilters = Array(TwinSignalRole.entries.size) { idx ->
                    buildTwinSpriteFilter(tokens, TwinSignalRole.entries[idx], monoLeica1Bit)
                }
                onDrawBehind {
                    blitTwinAvatarQuads(
                        atlas = atlas,
                        plan = plan,
                        spriteFilters = spriteFilters,
                    )
                }
            },
    )
}

private fun DrawScope.blitTwinPortholeQuads(
    atlas: ImageBitmap,
    plan: TwinRenderPlan,
    tick: Int,
    honkFramesLeft: Int,
    backdropFilter: ColorFilter,
    spriteFilters: Array<ColorFilter>,
) {
    val dstSide = size.minDimension.roundToInt().coerceAtLeast(STAGE_LOGICAL_PX)
    val scale = dstSide / STAGE_LOGICAL_PX.toFloat()
    val copperFilter = spriteFilters[TwinSignalRole.COPPER_WARNING.ordinal]

    // Quad 1: 96x96 Pre-Baked Bayer Diorama Backdrop
    val atlasBackdrop = toAtlasBackdrop(plan.backdrop)
    drawImage(
        image = atlas,
        srcOffset = IntOffset(GooseTwinAtlasLut.backdropSrcX(atlasBackdrop), GooseTwinAtlasLut.backdropSrcY(atlasBackdrop)),
        srcSize = IntSize(GooseTwinAtlasLut.BACKDROP_CELL_PX, GooseTwinAtlasLut.BACKDROP_CELL_PX),
        dstOffset = IntOffset(0, 0),
        dstSize = IntSize(dstSide, dstSide),
        colorFilter = backdropFilter,
        filterQuality = FilterQuality.None,
    )

    // Quad 2: 2-frame ambient water/campfire micro-tile (24x24)
    val ambientFx = resolveAmbientFx(atlasBackdrop)
    val ambFrame = (tick ushr 1) and 1
    val ambDstX = when (ambientFx) {
        TwinAmbientFx.CAMPFIRE_FLAME -> 64
        TwinAmbientFx.REGATTA_WHITECAP -> 6
        TwinAmbientFx.COVE_RIPPLE -> 8
    }
    val ambDstY = when (ambientFx) {
        TwinAmbientFx.CAMPFIRE_FLAME -> 58
        TwinAmbientFx.REGATTA_WHITECAP -> 62
        TwinAmbientFx.COVE_RIPPLE -> 66
    }
    blitScaledQuad(
        atlas = atlas,
        srcX = GooseTwinAtlasLut.ambientFxSrcX(ambientFx, ambFrame),
        srcY = GooseTwinAtlasLut.ambientFxSrcY(ambientFx),
        srcW = ambientFx.sizePx,
        srcH = ambientFx.sizePx,
        logicalX = ambDstX,
        logicalY = ambDstY,
        scale = scale,
        colorFilter = spriteFilters[ambientFx.signalRole.ordinal],
    )

    // OFF_WRIST renders wooden [GONE HONKIN'] signpost directly from Band 1 loop 8; no props.
    if (plan.state == TwinStateId.OFF_WRIST) {
        val signAnim = TwinBaseAnim.OFF_WRIST_SIGNPOST
        blitScaledQuad(
            atlas = atlas,
            srcX = GooseTwinAtlasLut.animSrcX(signAnim, 0),
            srcY = GooseTwinAtlasLut.animSrcY(signAnim, 0),
            srcW = GooseTwinAtlasLut.CHAR_CELL_PX,
            srcH = GooseTwinAtlasLut.CHAR_CELL_PX,
            logicalX = CHAR_LOGICAL_X,
            logicalY = CHAR_LOGICAL_Y,
            scale = scale,
            colorFilter = copperFilter,
        )
        return
    }

    val activeAnim = when {
        honkFramesLeft > 0 -> TwinBaseAnim.HONK_JUMP
        plan.loop == CoreLoopId.HONK_JUMP -> TwinBaseAnim.IDLE_PERCH
        else -> toAtlasAnim(plan.loop)
    }
    val frameIdx = if (honkFramesLeft > 0) (HONK_BURST_FRAMES - honkFramesLeft) and 3 else tick % activeAnim.frameCount
    val socketWord = GooseTwinAtlasLut.socketWord(activeAnim, frameIdx)
    val hopLogicalY = if (honkFramesLeft > 0) -4 else 0
    val charY = CHAR_LOGICAL_Y + hopLogicalY

    // Quad 3: Optional MOUNT under character
    plan.sockets[SocketSlot.MOUNT]?.let { propId ->
        blitSocketProp(atlas, toAtlasProp(propId), socketWord, CHAR_LOGICAL_X, charY, tick, scale, spriteFilters)
    }

    // Quad 4: 40x40 Core Character Frame
    blitScaledQuad(
        atlas = atlas,
        srcX = GooseTwinAtlasLut.animSrcX(activeAnim, frameIdx),
        srcY = GooseTwinAtlasLut.animSrcY(activeAnim, frameIdx),
        srcW = GooseTwinAtlasLut.CHAR_CELL_PX,
        srcH = GooseTwinAtlasLut.CHAR_CELL_PX,
        logicalX = CHAR_LOGICAL_X,
        logicalY = charY,
        scale = scale,
        colorFilter = copperFilter,
    )

    // Quads 5..9: Orthogonal socketed gear + eye-bridge overlay + state FX
    blitEquippedProps(atlas, plan, socketWord, CHAR_LOGICAL_X, charY, tick, scale, spriteFilters)
}

private fun DrawScope.blitTwinAvatarQuads(
    atlas: ImageBitmap,
    plan: TwinRenderPlan,
    spriteFilters: Array<ColorFilter>,
) {
    val dstSide = size.minDimension.toInt().coerceAtLeast(32)
    val scale = dstSide / GooseTwinAtlasLut.CHAR_CELL_PX.toFloat()
    val anim = if (plan.state == TwinStateId.OFF_WRIST) TwinBaseAnim.OFF_WRIST_SIGNPOST else toAtlasAnim(plan.loop)
    val socketWord = GooseTwinAtlasLut.socketWord(anim, 0)
    val copperFilter = spriteFilters[TwinSignalRole.COPPER_WARNING.ordinal]

    drawImage(
        image = atlas,
        srcOffset = IntOffset(GooseTwinAtlasLut.animSrcX(anim, 0), GooseTwinAtlasLut.animSrcY(anim, 0)),
        srcSize = IntSize(GooseTwinAtlasLut.CHAR_CELL_PX, GooseTwinAtlasLut.CHAR_CELL_PX),
        dstOffset = IntOffset(0, 0),
        dstSize = IntSize(dstSide, dstSide),
        colorFilter = copperFilter,
        filterQuality = FilterQuality.None,
    )
    if (plan.state == TwinStateId.OFF_WRIST) return
    plan.sockets[SocketSlot.HEAD]?.let { propId ->
        blitSocketProp(atlas, toAtlasProp(propId), socketWord, 0, 0, 0, scale, spriteFilters)
    }
    plan.eyeOverlay?.let { propId ->
        blitSocketProp(atlas, toAtlasProp(propId), socketWord, 0, 0, 0, scale, spriteFilters)
    }
}

internal fun DrawScope.blitEquippedProps(
    atlas: ImageBitmap,
    plan: TwinRenderPlan,
    socketWord: Long,
    charX: Int,
    charY: Int,
    tick: Int,
    scale: Float,
    spriteFilters: Array<ColorFilter>,
) {
    plan.sockets[SocketSlot.BACK]?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters)
    }
    plan.sockets[SocketSlot.FEET]?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters)
    }
    plan.sockets[SocketSlot.BEAK]?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters)
    }
    plan.sockets[SocketSlot.HEAD]?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters)
    }
    plan.eyeOverlay?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters)
    }
    val aura = plan.sockets[SocketSlot.AURA]
    if (aura != null && aura != TwinPropId.COACH_PEEK_BUBBLE) {
        blitSocketProp(atlas, toAtlasProp(aura), socketWord, charX, charY, tick, scale, spriteFilters)
    }
    when (plan.state) {
        TwinStateId.SLEEP_LOAF ->
            blitSocketProp(atlas, TwinProp.SLEEP_ZZZ_AURA, socketWord, charX, charY, tick, scale, spriteFilters)
        TwinStateId.BREATHWORK_FLOAT ->
            blitSocketProp(atlas, TwinProp.BREATH_HALO_AURA, socketWord, charX, charY, tick, scale, spriteFilters)
        TwinStateId.BATEMAN_WIRED_EYE ->
            blitSocketProp(atlas, TwinProp.WIRED_EYE_SPARK, socketWord, charX, charY, tick, scale, spriteFilters)
        TwinStateId.POST_MEAL_PECK_GULP ->
            blitSocketProp(atlas, TwinProp.BREAD_BOLUS, socketWord, charX, charY, tick, scale, spriteFilters)
        else -> Unit
    }
}

internal fun DrawScope.blitSocketProp(
    atlas: ImageBitmap,
    prop: TwinProp,
    socketWord: Long,
    charX: Int,
    charY: Int,
    tick: Int,
    scale: Float,
    spriteFilters: Array<ColorFilter>,
) {
    val socket: TwinSocket = GooseTwinAtlasLut.propSocket(prop)
    val sx = GooseTwinAtlasLut.socketX(socketWord, socket)
    val sy = GooseTwinAtlasLut.socketY(socketWord, socket)
    val sz = GooseTwinAtlasLut.propSizePx(prop)
    val frame = tick % GooseTwinAtlasLut.propFrameCount(prop)
    val logicalX = charX + sx + prop.offsetX - (sz / 2)
    val logicalY = charY + sy + prop.offsetY - (sz / 2)
    val role = if (GooseTwinAtlasLut.propUsesSignalAccent(prop)) prop.signalRole else TwinSignalRole.COPPER_WARNING
    blitScaledQuad(
        atlas = atlas,
        srcX = GooseTwinAtlasLut.propSrcX(prop, frame),
        srcY = GooseTwinAtlasLut.propSrcY(prop),
        srcW = sz,
        srcH = sz,
        logicalX = logicalX,
        logicalY = logicalY,
        scale = scale,
        colorFilter = spriteFilters[role.ordinal],
    )
}

internal fun DrawScope.blitScaledQuad(
    atlas: ImageBitmap,
    srcX: Int,
    srcY: Int,
    srcW: Int,
    srcH: Int,
    logicalX: Int,
    logicalY: Int,
    scale: Float,
    colorFilter: ColorFilter,
) {
    val x0 = (logicalX * scale).roundToInt()
    val y0 = (logicalY * scale).roundToInt()
    val x1 = ((logicalX + srcW) * scale).roundToInt()
    val y1 = ((logicalY + srcH) * scale).roundToInt()
    val dstW = (x1 - x0).coerceAtLeast(1)
    val dstH = (y1 - y0).coerceAtLeast(1)
    drawImage(
        image = atlas,
        srcOffset = IntOffset(srcX, srcY),
        srcSize = IntSize(srcW, srcH),
        dstOffset = IntOffset(x0, y0),
        dstSize = IntSize(dstW, dstH),
        colorFilter = colorFilter,
        filterQuality = FilterQuality.None,
    )
}
