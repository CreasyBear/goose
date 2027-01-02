package com.noop.ui.twin

import android.graphics.Bitmap
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asAndroidColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.R
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GooseTwinAtlasLut
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.SchmittHysteresisResolver
import com.noop.biohack.twin.SocketSlot
import com.noop.biohack.twin.TwinAmbientFx
import com.noop.biohack.twin.TwinBackdrop
import com.noop.biohack.twin.TwinBackdropId
import com.noop.biohack.twin.TwinBaseAnim
import com.noop.biohack.twin.TwinModality
import com.noop.biohack.twin.TwinProp
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinRecoveryTier
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinSignalAccentRole
import com.noop.biohack.twin.TwinSignalRole
import com.noop.biohack.twin.TwinSocket
import com.noop.biohack.twin.TwinStateId
import com.noop.biohack.twin.TwinWearStatus
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.GooseBatterySaverCadence
import com.noop.ui.designsystem.components.LocalGooseDialMiddle
import com.noop.ui.designsystem.rememberBatterySaverOn
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.designsystem.field.PkFieldSleepArc
import com.noop.ui.designsystem.field.PkMilestoneKind
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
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
internal const val IDLE_LIFE_TICK_MS: Long = 1_600L
internal const val COMBO_TAP_WINDOW_MS: Long = 900L
internal const val COMBO_TAP_TARGET_COUNT: Int = 3
internal const val COMBO_WHISPER_DURATION_MS: Long = 1_800L
internal const val CROUCH_ANTICIPATION_MS: Long = 120L
internal const val COMBO_FEATHER_DURATION_MS: Int = 520
internal const val PET_BOUNCE_DURATION_MS: Int = 480
internal const val PORTAL_RIPPLE_DURATION_MS: Int = 360
internal const val STAGE_LOGICAL_PX: Int = 96
internal const val CHAR_LOGICAL_X: Int = 28
internal const val CHAR_LOGICAL_Y: Int = 30
internal const val MONOLITH_LOGICAL_SPAN_PX: Int = 73
internal const val BEDTIME_CAFFEINE_STIMULATED_MG: Double = 50.0
internal const val RIM_COLOR_CROSSFADE_MS: Int = 400
internal const val HONK_SONAR_DURATION_MS: Int = 1_100
internal const val HONK_SONAR_REDUCED_DURATION_MS: Int = 120
internal const val HONK_WHISPER_DURATION_MS: Long = 1_600L
internal const val HONK_WHISPER_TEXT: String = "honk · Pocket Pond"
internal const val TWIN_APERTURE_OUTER_TAG: String = "twin-aperture-outer"
internal const val TWIN_SPRITE_HIT_TAG: String = "twin-sprite-hit-target"
private const val MEAL_SCRUB_LAG_FRACTION: Float = 0.03f
private const val OPAQUE_SILHOUETTE_PIXEL: Int = -1

/** The goose's own rim when it is wired. It is the goose's colour, not a compound's, so the compound palette cannot change it. */
private val WiredRimColor = Color(0xFF5469F2)

/**
 * Pure live visual state output for the borderless 10x Silly Goose monolith.
 */
internal data class TwinLiveVisualState(
    val anim: CoreLoopId,
    val prop: TwinPropId?,
    val rimColor: Color,
)

private fun isStimulantCompoundId(idOrName: String): Boolean =
    GooseCompoundColors.canonicalKey(idOrName) == ClinicalCatalog.CAFFEINE.id

private fun resolveWorkoutProp(modality: TwinModality?): TwinPropId = when (modality) {
    TwinModality.STRENGTH -> TwinPropId.TINY_KETTLEBELL
    TwinModality.RUNNING -> TwinPropId.CARBON_RUNNING_SHOES
    TwinModality.CYCLING -> TwinPropId.PIXEL_ROAD_BICYCLE
    TwinModality.TRIATHLON -> TwinPropId.TRI_AERO_HELMET
    else -> TwinPropId.TERRY_SWEATBAND
}

private fun isFractionInSleepArc(
    xFraction: Float,
    sleepArc: PkFieldSleepArc?,
): Boolean {
    if (sleepArc == null || !xFraction.isFinite()) return false
    if (sleepArc.stages.isNotEmpty()) {
        return sleepArc.stages.any { (s0, s1, _) -> s1 > s0 && xFraction in s0..s1 }
    }
    val start = sleepArc.startFraction
    val end = sleepArc.endFraction
    return when {
        end > start -> xFraction in start..end
        start > end -> xFraction >= start || xFraction <= end
        else -> false
    }
}

private fun resolveMilestoneCompoundId(
    fieldSeries: PkFieldSeries?,
    milestoneEpochSec: Long,
    milestoneId: String,
    milestoneLabel: String,
): String {
    val matchingJewel = fieldSeries?.jewels?.firstOrNull { jewel ->
        "dose_${jewel.id}" == milestoneId ||
            jewel.id == milestoneId ||
            abs(jewel.epochSec - milestoneEpochSec) <= 60L
    }
    return matchingJewel?.compoundId ?: milestoneLabel
}

private fun resolveFocusedVisualState(
    fieldSeries: PkFieldSeries?,
    fieldFocus: FieldFocusState,
    effectiveBedtimeCaffMg: Double,
    tokens: GooseTokens,
): TwinLiveVisualState? {
    val snapped = fieldFocus.snappedMilestone

    if (snapped?.kind == PkMilestoneKind.MEAL ||
        snapped?.label?.contains("meal", ignoreCase = true) == true
    ) {
        return TwinLiveVisualState(
            anim = CoreLoopId.POST_MEAL_PECK_GULP,
            prop = TwinPropId.SOURDOUGH_LOAF,
            rimColor = tokens.signalFoodWarm,
        )
    }

    val inSleepArc = isFractionInSleepArc(fieldFocus.xFraction, fieldSeries?.sleepArc)
    val isSleepMilestone = snapped != null && (
        snapped.kind == PkMilestoneKind.HR_NADIR ||
            snapped.kind == PkMilestoneKind.HRV_NADIR ||
            snapped.kind == PkMilestoneKind.WAKE ||
            (snapped.kind == PkMilestoneKind.BEDTIME && effectiveBedtimeCaffMg < BEDTIME_CAFFEINE_STIMULATED_MG) ||
            snapped.label.contains("sleep", ignoreCase = true)
        )
    if (inSleepArc || isSleepMilestone) {
        return TwinLiveVisualState(
            anim = CoreLoopId.SLEEP_LOAF,
            prop = TwinPropId.SLEEP_CAP,
            rimColor = tokens.lineBedtime,
        )
    }

    if (snapped?.kind == PkMilestoneKind.CAFFEINE_PEAK) {
        return TwinLiveVisualState(
            anim = CoreLoopId.BATEMAN_WIRED_EYE,
            prop = TwinPropId.MOKA_ESPRESSO_POT,
            rimColor = WiredRimColor,
        )
    }

    if (snapped?.kind == PkMilestoneKind.DOSE) {
        val compoundId = resolveMilestoneCompoundId(
            fieldSeries = fieldSeries,
            milestoneEpochSec = snapped.epochSec,
            milestoneId = snapped.id,
            milestoneLabel = snapped.label,
        )
        return if (isStimulantCompoundId(compoundId)) {
            TwinLiveVisualState(
                anim = CoreLoopId.BATEMAN_WIRED_EYE,
                prop = TwinPropId.MOKA_ESPRESSO_POT,
                rimColor = WiredRimColor,
            )
        } else {
            TwinLiveVisualState(
                anim = CoreLoopId.IDLE_PERCH,
                prop = TwinPropId.LAB_GOGGLES,
                rimColor = GooseCompoundColors.forCompound(compoundId, tokens),
            )
        }
    }

    val dominantChannel = fieldSeries?.sampleSummaryAt(fieldFocus.xFraction)?.first
    if (dominantChannel != null) {
        return if (isStimulantCompoundId(dominantChannel.compoundId)) {
            TwinLiveVisualState(
                anim = CoreLoopId.BATEMAN_WIRED_EYE,
                prop = TwinPropId.MOKA_ESPRESSO_POT,
                rimColor = WiredRimColor,
            )
        } else {
            TwinLiveVisualState(
                anim = CoreLoopId.IDLE_PERCH,
                prop = TwinPropId.LAB_GOGGLES,
                rimColor = GooseCompoundColors.forCompound(dominantChannel.compoundId, tokens),
            )
        }
    }

    val nearMeal = fieldSeries?.milestones?.any { m ->
        m.kind == PkMilestoneKind.MEAL && (fieldFocus.xFraction - m.xFraction) in 0f..MEAL_SCRUB_LAG_FRACTION
    } == true
    if (nearMeal) {
        return TwinLiveVisualState(
            anim = CoreLoopId.POST_MEAL_PECK_GULP,
            prop = TwinPropId.SOURDOUGH_LOAF,
            rimColor = tokens.signalFoodWarm,
        )
    }
    return null
}

private fun resolveDominantCompoundAtNow(
    snapshot: GooseTwinSignalSnapshot?,
    fieldSeries: PkFieldSeries?,
): String? {
    if (fieldSeries == null || fieldSeries.channels.isEmpty()) return null
    val span = fieldSeries.windowEndEpochSec - fieldSeries.windowStartEpochSec
    if (snapshot != null && span > 0L && snapshot.wallEpochSec in fieldSeries.windowStartEpochSec..fieldSeries.windowEndEpochSec) {
        val nowFrac = ((snapshot.wallEpochSec - fieldSeries.windowStartEpochSec).toDouble() / span)
            .toFloat().coerceIn(0f, 1f)
        return fieldSeries.sampleSummaryAt(nowFrac).first?.compoundId
    }
    if (snapshot == null) {
        return fieldSeries.channels.firstOrNull { ch -> ch.rawCanonicalSamples.any { it > 0.0 } }?.compoundId
    }
    return null
}

/**
 * Pure physiological state resolver mapping live telemetry, scrubbed 24h field focus,
 * and bedtime caffeine projection into `(anim, prop, rimColor)`.
 */
internal fun resolveTwinLiveVisualState(
    snapshot: GooseTwinSignalSnapshot?,
    fieldSeries: PkFieldSeries?,
    fieldFocus: FieldFocusState,
    tokens: GooseTokens,
    plan: TwinRenderPlan? = null,
): TwinLiveVisualState {
    val effectiveBedtimeCaffMg = (snapshot?.caffeineAtBedtimeMg ?: 0.0)
        .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

    if (fieldFocus.active) {
        resolveFocusedVisualState(
            fieldSeries = fieldSeries,
            fieldFocus = fieldFocus,
            effectiveBedtimeCaffMg = effectiveBedtimeCaffMg,
            tokens = tokens,
        )?.let { return it }
    }

    if (plan != null) {
        return TwinLiveVisualState(
            anim = plan.loop,
            prop = null,
            rimColor = resolveRimColorForPlan(plan = plan, tokens = tokens, snapshot = snapshot),
        )
    }

    // Sprint needs live Zone 4+ evidence (an active Z4+ workout or a streamed bpm at threshold);
    // a high cumulative day strain is history, not a sprint happening now.
    val liveBpm = snapshot?.liveBpm
    // Without zones there is no sprint: not from the heart rate, and not from a chosen target zone.
    val z4 = snapshot?.z4ThresholdBpm
    val isSprint = (z4 != null && ((snapshot?.activeWorkoutZone ?: 0) >= 4 || (liveBpm != null && liveBpm >= z4))) ||
        plan?.state == TwinStateId.Z4_Z5_SPRINT
    if (isSprint) {
        val workoutModality = snapshot?.activeWorkoutModality
            ?: snapshot?.verifiedTodayModalities?.firstOrNull {
                it == TwinModality.TRIATHLON ||
                    it == TwinModality.CYCLING ||
                    it == TwinModality.RUNNING ||
                    it == TwinModality.STRENGTH
            }
        return TwinLiveVisualState(
            anim = CoreLoopId.Z4_Z5_SPRINT,
            prop = resolveWorkoutProp(workoutModality),
            rimColor = tokens.signalBurnCool,
        )
    }

    val nowCompound = resolveDominantCompoundAtNow(snapshot, fieldSeries)
    val acuteStimulantDominant = (snapshot?.caffeineActiveNowMg ?: 0.0) >= SchmittHysteresisResolver.PEAK_CAFF_ENTER_MG ||
        plan?.state == TwinStateId.BATEMAN_WIRED_EYE ||
        plan?.state == TwinStateId.CAFFEINE_PEAK ||
        (nowCompound != null && isStimulantCompoundId(nowCompound))
    if (effectiveBedtimeCaffMg >= BEDTIME_CAFFEINE_STIMULATED_MG || acuteStimulantDominant) {
        return TwinLiveVisualState(
            anim = CoreLoopId.BATEMAN_WIRED_EYE,
            prop = TwinPropId.MOKA_ESPRESSO_POT,
            rimColor = WiredRimColor,
        )
    }

    if (snapshot?.wearStatus == TwinWearStatus.OFF_WRIST || plan?.state == TwinStateId.OFF_WRIST) {
        return TwinLiveVisualState(
            anim = CoreLoopId.OFF_WRIST_SIGNPOST,
            prop = null,
            rimColor = tokens.signalNeutralSilver,
        )
    }

    val isSleep = snapshot?.inSleepWindow == true ||
        snapshot?.restModeActive == true ||
        plan?.state == TwinStateId.SLEEP_LOAF
    if (isSleep) {
        return TwinLiveVisualState(
            anim = CoreLoopId.SLEEP_LOAF,
            prop = TwinPropId.SLEEP_CAP,
            rimColor = tokens.lineBedtime,
        )
    }

    val lastMealEpochSec = snapshot?.lastMealEpochSec
    val mealElapsedSec = if (snapshot != null && lastMealEpochSec != null) {
        snapshot.wallEpochSec - lastMealEpochSec
    } else {
        null
    }
    val isMealDominant = plan?.state == TwinStateId.POST_MEAL_PECK_GULP ||
        (mealElapsedSec != null && mealElapsedSec in 0L until SchmittHysteresisResolver.MEAL_ENTER_MAX_SEC)
    if (isMealDominant) {
        return TwinLiveVisualState(
            anim = CoreLoopId.POST_MEAL_PECK_GULP,
            prop = TwinPropId.SOURDOUGH_LOAF,
            rimColor = tokens.signalFoodWarm,
        )
    }

    val activeTrialCompound = snapshot?.activeTrial
        ?.takeIf { it.isInActiveInterventionPhase }
        ?.compoundName
    val compoundId = activeTrialCompound ?: nowCompound
    if (!compoundId.isNullOrBlank()) {
        return TwinLiveVisualState(
            anim = CoreLoopId.IDLE_PERCH,
            prop = TwinPropId.LAB_GOGGLES,
            rimColor = GooseCompoundColors.forCompound(compoundId, tokens),
        )
    }

    val calmAnim = if (plan?.loop == CoreLoopId.BREATHWORK_FLOAT) {
        CoreLoopId.BREATHWORK_FLOAT
    } else {
        CoreLoopId.IDLE_PERCH
    }
    return TwinLiveVisualState(
        anim = calmAnim,
        prop = null,
        rimColor = tokens.signalNeutralSilver,
    )
}

internal fun resolveTwinRimRole(
    accent: TwinSignalAccentRole,
    snapshot: GooseTwinSignalSnapshot?,
): TwinSignalRole = when (accent) {
    TwinSignalAccentRole.RECOVERY_TIER -> {
        val tier = snapshot?.recoveryTier ?: snapshot?.chargePct?.takeIf { it.isFinite() }?.let { pct ->
            when {
                pct >= 66.5 -> TwinRecoveryTier.HIGH
                pct < 33.5 -> TwinRecoveryTier.LOW
                else -> TwinRecoveryTier.MEDIUM
            }
        }
        when (tier) {
            TwinRecoveryTier.HIGH -> TwinSignalRole.RECOVERY_HIGH
            TwinRecoveryTier.LOW -> TwinSignalRole.RECOVERY_LOW
            else -> TwinSignalRole.RECOVERY_MID
        }
    }
    TwinSignalAccentRole.LAB_MINT -> TwinSignalRole.LAB_ACTIVE
    TwinSignalAccentRole.STRAIN_COBALT -> TwinSignalRole.STRAIN
    TwinSignalAccentRole.SLEEP_SLATE -> TwinSignalRole.SLEEP
    TwinSignalAccentRole.WARNING_AMBER,
    TwinSignalAccentRole.NONE_COPPER_ONLY,
    -> TwinSignalRole.COPPER_WARNING
}

internal fun resolveRimColorForPlan(
    plan: TwinRenderPlan,
    tokens: GooseTokens,
    snapshot: GooseTwinSignalSnapshot? = null,
): Color = resolveTwinSignalColor(
    tokens = tokens,
    role = resolveTwinRimRole(plan.signalAccent, snapshot),
    monoLeica1Bit = false,
)

internal fun applyLiveVisualToPlan(
    basePlan: TwinRenderPlan,
    liveVisual: TwinLiveVisualState,
    honkBurstActive: Boolean,
): TwinRenderPlan {
    if (liveVisual.anim == CoreLoopId.OFF_WRIST_SIGNPOST) {
        return basePlan.copy(
            state = TwinStateId.OFF_WRIST,
            loop = CoreLoopId.OFF_WRIST_SIGNPOST,
            framePeriodMs = 0L,
            sockets = emptyMap(),
            eyeOverlay = null,
            stackedProps = emptySet(),
            honkBurstActive = false,
            offWristSignLabel = TwinRenderPlan.OFF_WRIST_SIGNPOST_LABEL,
        )
    }

    val resolvedState = when (liveVisual.anim) {
        CoreLoopId.Z4_Z5_SPRINT -> TwinStateId.Z4_Z5_SPRINT
        CoreLoopId.BATEMAN_WIRED_EYE -> TwinStateId.BATEMAN_WIRED_EYE
        CoreLoopId.SLEEP_LOAF -> TwinStateId.SLEEP_LOAF
        CoreLoopId.POST_MEAL_PECK_GULP -> TwinStateId.POST_MEAL_PECK_GULP
        CoreLoopId.BREATHWORK_FLOAT -> TwinStateId.BREATHWORK_FLOAT
        else -> if (basePlan.state == TwinStateId.OFF_WRIST) TwinStateId.IDLE_PERCH else basePlan.state
    }

    val mergedSockets = basePlan.sockets.toMutableMap()
    var mergedEye = basePlan.eyeOverlay
    liveVisual.prop?.let { prop ->
        if (prop.isEyeBridgeOverlay) {
            mergedEye = prop
        } else {
            mergedSockets[prop.primarySocket] = prop
        }
    }
    if (liveVisual.anim == CoreLoopId.SLEEP_LOAF) {
        mergedSockets.putIfAbsent(SocketSlot.BACK, TwinPropId.KNITTED_BAYER_BLANKET)
    }
    if (liveVisual.anim == CoreLoopId.Z4_Z5_SPRINT) {
        mergedSockets.putIfAbsent(SocketSlot.AURA, TwinPropId.SPEED_LINES_AURA)
    }

    val finalLoop = if (honkBurstActive) CoreLoopId.HONK_JUMP else liveVisual.anim
    val finalPeriodMs = if (finalLoop == basePlan.loop) {
        basePlan.framePeriodMs
    } else {
        when (finalLoop) {
            CoreLoopId.IDLE_PERCH -> 0L
            else -> finalLoop.defaultFramePeriodMs
        }
    }
    val stacked = buildSet {
        addAll(mergedSockets.values)
        mergedEye?.let { add(it) }
    }

    return basePlan.copy(
        state = resolvedState,
        loop = finalLoop,
        framePeriodMs = finalPeriodMs,
        sockets = mergedSockets,
        eyeOverlay = mergedEye,
        stackedProps = stacked,
        honkBurstActive = honkBurstActive,
        offWristSignLabel = null,
    )
}

/**
 * Computes a crisp 1-texel 4-neighbor dilated alpha silhouette mask in integer sprite space.
 * Output buffer has dimensions `(width + 2) * (height + 2)` with transparent (`0`) exterior
 * and [rimPixelArgb] on every pixel within Manhattan distance <= 1 of an opaque source pixel.
 */
internal fun dilateAlphaMask4Neighbor(
    srcArgb: IntArray,
    width: Int,
    height: Int,
    rimPixelArgb: Int = OPAQUE_SILHOUETTE_PIXEL,
): IntArray {
    require(width > 0 && height > 0) { "Dimensions must be positive: ${width}x$height" }
    require(srcArgb.size >= width * height) { "Buffer too small: ${srcArgb.size} < ${width * height}" }
    val outW = width + 2
    val outH = height + 2
    val out = IntArray(outW * outH)
    for (y in 0 until height) {
        val row = y * width
        for (x in 0 until width) {
            if ((srcArgb[row + x] ushr 24) == 0) continue
            val ox = x + 1
            val oy = y + 1
            out[oy * outW + ox] = rimPixelArgb
            out[oy * outW + (ox - 1)] = rimPixelArgb
            out[oy * outW + (ox + 1)] = rimPixelArgb
            out[(oy - 1) * outW + ox] = rimPixelArgb
            out[(oy + 1) * outW + ox] = rimPixelArgb
        }
    }
    return out
}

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

internal fun preTintSingleAtlas(src: ImageBitmap, filter: ColorFilter): ImageBitmap? = try {
    if (src.width <= 0 || src.height <= 0) {
        null
    } else {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val paint = android.graphics.Paint().apply {
            isFilterBitmap = false
            colorFilter = filter.asAndroidColorFilter()
        }
        android.graphics.Canvas(out).drawBitmap(src.asAndroidBitmap(), 0f, 0f, paint)
        out.asImageBitmap()
    }
} catch (_: Throwable) {
    null
}

internal fun preTintRoleAtlases(
    atlas: ImageBitmap,
    tokens: GooseTokens,
    monoLeica1Bit: Boolean,
): Array<ImageBitmap>? {
    val roles = TwinSignalRole.entries
    val result = arrayOfNulls<ImageBitmap>(roles.size)
    for (i in roles.indices) {
        val tinted = preTintSingleAtlas(atlas, buildTwinSpriteFilter(tokens, roles[i], monoLeica1Bit))
            ?: return null
        result[i] = tinted
    }
    @Suppress("UNCHECKED_CAST")
    return result as Array<ImageBitmap>
}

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

/**
 * Pure gaze/micro-lean resolver mapping an active 24h scrub focus into bounded integer logical texel offsets
 * (`x in -2..2`, `y in -1..1`; `IntOffset.Zero` at rest).
 */
internal fun resolveTwinFocusGaze(
    fieldFocus: FieldFocusState,
    fieldSeries: PkFieldSeries? = null,
): IntOffset {
    if (!fieldFocus.active) return IntOffset.Zero
    val frac = fieldFocus.xFraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f
    val x = ((frac - 0.5f) * 4.6f).roundToInt().coerceIn(-2, 2)
    val snappedKind = fieldFocus.snappedMilestone?.kind
    val hasActiveChannel = fieldSeries?.sampleSummaryAt(frac)?.second?.let { it.isFinite() && it > 0.0 } == true
    val y = when {
        snappedKind == PkMilestoneKind.MEAL ||
            snappedKind == PkMilestoneKind.HR_NADIR ||
            snappedKind == PkMilestoneKind.HRV_NADIR -> 1
        snappedKind == PkMilestoneKind.CAFFEINE_PEAK || hasActiveChannel -> -1
        else -> 0
    }
    return IntOffset(x, y)
}

/**
 * Pure 3-tap rapid combo detector (`<= 900 ms` between consecutive taps 1->2 and 2->3).
 * Mutates [state] (`[lastTapUptimeMs, consecutiveCount]`) in place with zero allocations.
 */
internal fun recordComboTapAndCheckTrigger(
    state: LongArray,
    nowUptimeMs: Long,
    windowMs: Long = COMBO_TAP_WINDOW_MS,
    targetCount: Int = COMBO_TAP_TARGET_COUNT,
): Boolean {
    require(state.size >= 2) { "Combo state buffer must hold at least 2 Long slots" }
    val prevMs = state[0]
    val prevCount = state[1].toInt()
    val withinWindow = prevCount > 0 && prevMs >= 0L && (nowUptimeMs - prevMs) in 0L..windowMs
    val nextCount = if (withinWindow) prevCount + 1 else 1
    return if (nextCount >= targetCount) {
        state[0] = -1L
        state[1] = 0L
        true
    } else {
        state[0] = nowUptimeMs
        state[1] = nextCount.toLong()
        false
    }
}

/**
 * Compiles a concise, deadpan, metric-grounded whisper strictly from passed-in live telemetry.
 * Zero coaching imperatives, zero invented numbers when null, and 100% C16-compliant.
 */
internal fun compileDeadpanComboWhisper(
    snapshot: GooseTwinSignalSnapshot?,
    plan: TwinRenderPlan,
    fieldFocus: FieldFocusState = FieldFocusState(),
): String {
    if (snapshot == null) return "honk · no live telemetry"
    if (plan.state == TwinStateId.OFF_WRIST || snapshot.wearStatus == TwinWearStatus.OFF_WRIST) {
        return "off wrist · unscored"
    }
    if (fieldFocus.active) {
        val kind = fieldFocus.snappedMilestone?.kind
        return when (kind) {
            PkMilestoneKind.MEAL -> "meal marker · post-meal"
            PkMilestoneKind.CAFFEINE_PEAK -> {
                val mg = maxOf(snapshot.caffeineActiveNowMg, snapshot.caffeineAtBedtimeMg)
                    .takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
                if (mg != null) "$mg mg caff · scrubbed" else "caff peak · scrubbed"
            }
            PkMilestoneKind.BEDTIME -> "bedtime · scrubbed"
            PkMilestoneKind.HR_NADIR -> "HR nadir · scrubbed"
            PkMilestoneKind.HRV_NADIR -> "HRV nadir · scrubbed"
            PkMilestoneKind.WAKE -> "wake · scrubbed"
            PkMilestoneKind.DOSE -> "dose marker · scrubbed"
            PkMilestoneKind.NOW -> "now · live trace"
            null -> "scrub · 24h trace"
        }
    }
    return when (plan.state) {
        TwinStateId.Z4_Z5_SPRINT -> {
            val bpm = snapshot.liveBpm
            val strain = snapshot.dayStrain?.takeIf { it.isFinite() && it > 0.0 }
            when {
                bpm != null -> "$bpm bpm · holding pace"
                strain != null -> "${String.format(Locale.US, "%.1f", strain)} strain · hot"
                else -> "high output · active"
            }
        }
        TwinStateId.BATEMAN_WIRED_EYE,
        TwinStateId.CAFFEINE_PEAK,
        -> {
            val mg = maxOf(snapshot.caffeineActiveNowMg, snapshot.caffeineAtBedtimeMg)
                .takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
            if (mg != null) "$mg mg caff · wide awake" else "caff active · alert"
        }
        TwinStateId.SLEEP_LOAF -> {
            val sleepMin = snapshot.sleepMinutes?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
            val rhr = snapshot.restingHrBpm
            when {
                sleepMin != null -> "loaf · ${sleepMin / 60}h ${sleepMin % 60}m sleep"
                rhr != null -> "loaf · RHR $rhr bpm"
                else -> "loaf · low gear"
            }
        }
        TwinStateId.POST_MEAL_PECK_GULP -> {
            val kcal = snapshot.lastMealKcal?.takeIf { it > 0 }
            if (kcal != null) "digesting · $kcal kcal" else "digesting · post-meal"
        }
        TwinStateId.BREATHWORK_FLOAT -> {
            val hrv = snapshot.hrvRmssdMs?.takeIf { it.isFinite() }?.roundToInt()
            if (hrv != null) "0.1 Hz float · HRV $hrv ms" else "0.1 Hz float · steady"
        }
        TwinStateId.IDLE_PERCH,
        TwinStateId.SAILING_REGATTA,
        TwinStateId.OFF_WRIST,
        -> {
            val rec = snapshot.chargePct?.takeIf { it.isFinite() }?.roundToInt()
            val hrv = snapshot.hrvRmssdMs?.takeIf { it.isFinite() }?.roundToInt()
            val strain = snapshot.dayStrain?.takeIf { it.isFinite() && it > 0.0 }
            val rhr = snapshot.restingHrBpm
            when {
                rec != null && hrv != null -> "$rec% · HRV $hrv ms"
                rec != null && strain != null -> "$rec% · ${String.format(Locale.US, "%.1f", strain)} strain"
                rec != null -> "$rec% · standing by"
                hrv != null -> "HRV $hrv ms · standing by"
                rhr != null -> "RHR $rhr bpm · standing by"
                else -> "honk · no score yet"
            }
        }
    }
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
 * Borderless 16-bit holographic Silly Goose monolith hosted inside the `168.dp` center slot of
 * `ApertureDial` when `KEY_GOOSE_TWIN_ENABLED == true`. Preserves `0` parent recompositions per
 * animation tick and leaves outer rim scrubbing/ghost dragging unblocked.
 */
@Composable
internal fun BoxScope.GooseTwinDialAperture(
    plan: TwinRenderPlan,
    @Suppress("UNUSED_PARAMETER") kicker: String,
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
    rimColor: Color = Color.Unspecified,
    showHonkWhisper: Boolean = false,
    gazeOffset: IntOffset = IntOffset.Zero,
    onPetRub: (() -> Unit)? = null,
    onComboTap: (() -> Unit)? = null,
    comboWhisperText: String? = null,
    showsWhisperLine: Boolean = true,
    onWhisper: ((text: String?, isCombo: Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val tokens = GooseTheme.tokens
    val atlas = rememberTwinAtlasBitmap()
    val settingsReducedMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }
    val reducedMotion = LocalGooseReducedMotion.current || settingsReducedMotion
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
    val idleLifeTickState = remember { mutableIntStateOf(0) }
    val localTapSeq = remember { mutableIntStateOf(0) }
    val comboSeq = remember { mutableIntStateOf(0) }
    val petSeq = remember { mutableIntStateOf(0) }
    val portalRippleSeq = remember { mutableIntStateOf(0) }
    val crouchHoldState = remember { mutableStateOf(false) }
    val sonarProgress = remember { Animatable(-1f) }
    val featherProgress = remember { Animatable(-1f) }
    val petProgress = remember { Animatable(-1f) }
    val portalRippleProgress = remember { Animatable(-1f) }
    val comboTracker = remember { longArrayOf(-1L, 0L) }
    var tapWhisperVisible by remember { mutableStateOf(false) }
    var comboWhisperVisible by remember { mutableStateOf(false) }

    val activeTapPulse = honkSeq + localTapSeq.intValue
    LaunchedEffect(activeTapPulse, reducedMotion) {
        if (activeTapPulse > 0) {
            honkFramesState.intValue = if (reducedMotion || plan.state == TwinStateId.OFF_WRIST) 0 else HONK_BURST_FRAMES
            tickState.intValue = (tickState.intValue + 1) and 0x7FFF
            sonarProgress.snapTo(0f)
            val durationMs = if (reducedMotion) HONK_SONAR_REDUCED_DURATION_MS else HONK_SONAR_DURATION_MS
            sonarProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = durationMs, easing = LinearOutSlowInEasing),
            )
            sonarProgress.snapTo(-1f)
        }
    }

    LaunchedEffect(activeTapPulse) {
        if (activeTapPulse > 0) {
            tapWhisperVisible = true
            awaitComposeFrameClockMillis(HONK_WHISPER_DURATION_MS)
            tapWhisperVisible = false
            Snapshot.sendApplyNotifications()
        }
    }

    LaunchedEffect(comboSeq.intValue, reducedMotion) {
        if (comboSeq.intValue > 0) {
            honkFramesState.intValue = 0
            featherProgress.snapTo(0f)
            val durationMs = if (reducedMotion) HONK_SONAR_REDUCED_DURATION_MS else COMBO_FEATHER_DURATION_MS
            featherProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = durationMs, easing = LinearOutSlowInEasing),
            )
            featherProgress.snapTo(-1f)
        }
    }

    LaunchedEffect(comboSeq.intValue) {
        if (comboSeq.intValue > 0) {
            comboWhisperVisible = true
            awaitComposeFrameClockMillis(COMBO_WHISPER_DURATION_MS)
            comboWhisperVisible = false
            Snapshot.sendApplyNotifications()
        }
    }

    LaunchedEffect(petSeq.intValue, reducedMotion) {
        if (petSeq.intValue > 0) {
            petProgress.snapTo(0f)
            val durationMs = if (reducedMotion) HONK_SONAR_REDUCED_DURATION_MS else PET_BOUNCE_DURATION_MS
            petProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = durationMs, easing = LinearOutSlowInEasing),
            )
            petProgress.snapTo(-1f)
        }
    }

    LaunchedEffect(portalRippleSeq.intValue, reducedMotion) {
        if (portalRippleSeq.intValue > 0) {
            portalRippleProgress.snapTo(0f)
            val durationMs = if (reducedMotion) HONK_SONAR_REDUCED_DURATION_MS else PORTAL_RIPPLE_DURATION_MS
            portalRippleProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = durationMs, easing = LinearOutSlowInEasing),
            )
            portalRippleProgress.snapTo(-1f)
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
    val batterySaverOn = rememberBatterySaverOn().value
    LaunchedEffect(lifecycle, gateOpen, plan.loop, plan.framePeriodMs, activeTapPulse, batterySaverOn) {
        if (!gateOpen) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            runApertureShutterLoop(
                loop = GooseBatterySaverCadence.twinShutterLoop(plan.loop, batterySaverOn),
                framePeriodMs = plan.framePeriodMs,
                tickState = tickState,
                honkFramesState = honkFramesState,
            )
            if (GooseBatterySaverCadence.holdsTwinStill(batterySaverOn)) tickState.intValue = 0
        }
    }
    LaunchedEffect(lifecycle, gateOpen, reducedMotion, plan.state) {
        if (!gateOpen || reducedMotion || plan.state == TwinStateId.OFF_WRIST) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            runIdleLifePulseLoop(idleLifeTickState)
        }
    }

    val targetRimColor = when {
        monoLeica1Bit -> tokens.contentPrimary
        rimColor != Color.Unspecified -> rimColor
        else -> resolveRimColorForPlan(plan, tokens)
    }
    val rimColorState = animateColorAsState(
        targetValue = targetRimColor,
        animationSpec = GooseMotion.specOrSnap(reducedMotion, tween(RIM_COLOR_CROSSFADE_MS)),
        label = "goose_twin_rim_color",
    )

    val showComboWhisper = comboWhisperVisible && !comboWhisperText.isNullOrBlank()
    val activeWhisperText = when {
        showComboWhisper -> comboWhisperText
        showHonkWhisper || tapWhisperVisible -> HONK_WHISPER_TEXT
        else -> null
    }
    // A host that draws the words itself hears each change after it is applied, and null when the twin leaves.
    val latestOnWhisper by rememberUpdatedState(onWhisper)
    DisposableEffect(activeWhisperText, showComboWhisper) {
        latestOnWhisper?.invoke(activeWhisperText, showComboWhisper)
        onDispose { latestOnWhisper?.invoke(null, false) }
    }

    GooseTwinMipCanvas(
        atlas = atlas,
        plan = plan,
        monoLeica1Bit = monoLeica1Bit,
        reducedMotion = reducedMotion,
        tickState = tickState,
        honkFramesState = honkFramesState,
        idleLifeTickState = idleLifeTickState,
        crouchHoldState = crouchHoldState,
        rimColorState = rimColorState,
        sonarProgress = sonarProgress.asState(),
        featherProgress = featherProgress.asState(),
        petProgress = petProgress.asState(),
        portalRippleProgress = portalRippleProgress.asState(),
        gazeOffset = gazeOffset,
        whisperText = activeWhisperText.takeIf { showsWhisperLine },
        isComboWhisper = showComboWhisper,
        onSingleTap = { tapUptimeMs ->
            val comboTriggered = recordComboTapAndCheckTrigger(comboTracker, tapUptimeMs)
            if (comboTriggered) {
                comboSeq.intValue = comboSeq.intValue + 1
                comboWhisperVisible = true
                tapWhisperVisible = false
                if (onComboTap != null) {
                    onComboTap()
                } else {
                    localTapSeq.intValue = localTapSeq.intValue + 1
                    onHonkTap()
                }
            } else {
                comboWhisperVisible = false
                localTapSeq.intValue = localTapSeq.intValue + 1
                tapWhisperVisible = true
                onHonkTap()
            }
            Snapshot.sendApplyNotifications()
        },
        onPetRub = {
            petSeq.intValue = petSeq.intValue + 1
            onPetRub?.invoke()
            Snapshot.sendApplyNotifications()
        },
        onCrouchChanged = { holding ->
            crouchHoldState.value = holding
        },
        onHonkTap = {
            localTapSeq.intValue = localTapSeq.intValue + 1
            tapWhisperVisible = true
            onHonkTap()
            Snapshot.sendApplyNotifications()
        },
        onOpenPond = onOpenPond?.let { openPond ->
            {
                portalRippleSeq.intValue = portalRippleSeq.intValue + 1
                openPond()
                Snapshot.sendApplyNotifications()
            }
        },
        modifier = Modifier
            .align(Alignment.Center)
            .offset(y = TWIN_PORTHOLE_OFFSET_Y_DP.dp)
            .pondBehind(atlas, toAtlasBackdrop(plan.backdrop), tokens, monoLeica1Bit, LocalGooseDialMiddle.current),
    )

    if (valueText.isNotEmpty() || compactTierText.isNotEmpty()) {
        GooseTwinThroatReadout(
            valueText = valueText,
            compactTierText = compactTierText,
            onScoreTap = onScoreTap,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = TWIN_THROAT_BOTTOM_PADDING_DP.dp),
        )
    }
}

internal suspend fun runIdleLifePulseLoop(
    idleLifeTickState: MutableIntState,
    periodMs: Long = IDLE_LIFE_TICK_MS,
) {
    while (true) {
        delay(periodMs)
        idleLifeTickState.intValue = (idleLifeTickState.intValue + 1) and 0x7FFF
    }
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

private suspend fun awaitComposeFrameClockMillis(durationMs: Long) {
    if (durationMs <= 0L) return
    delay(durationMs)
}

/**
 * Where the Pond stands on the dial: the picture, twice its size in the atlas, and the circle that is seen of it. It stands round the
 * middle of the dial and not of the goose, in a circle of 105 with the scene's own middle 36 above it. See "GooseDial" in `charts.md`.
 * [size] is the goose's square, [toMiddle] how far the middle of the dial is under that of the square, and [dp] one dp, all in pixels.
 */
internal fun dialPond(size: Size, toMiddle: Float, dp: Float): Pair<Rect, Rect> {
    val middle = Offset(size.width / 2f, size.height / 2f + toMiddle)
    val half = GooseTwinAtlasLut.BACKDROP_CELL_PX * dp
    val at = Offset(middle.x, middle.y - 36f * dp)
    return Rect(at.x - half, at.y - half, at.x + half, at.y + half) to Rect(middle, 105f * dp)
}

/** The scene's colours in the skill: water and reeds, then moon, sun and stars, then the light on the water. */
private val PondWater = Color(0xFF265C56)
private val PondSky = Color(0xFFD6DEE8)
private val PondLight = Color(0xFFFFA659)

/**
 * The Pond at the hour of the dial, behind the goose. It goes on outside the goose's own layer, so the goose's clock does not draw it
 * again. In mono it has the goose's own greys. Outside a dial, with no [toMiddle], nothing is drawn.
 */
private fun Modifier.pondBehind(atlas: ImageBitmap, scene: TwinBackdrop, tokens: GooseTokens, mono: Boolean, toMiddle: Dp?): Modifier {
    if (toMiddle == null) return this
    return drawWithCache {
        val (picture, seen) = dialPond(size, toMiddle.toPx(), 1.dp.toPx())
        val circle = Path().apply { addOval(seen) }
        val tint = ColorFilter.colorMatrix(
            buildOrthonormalBasisColorMatrix(
                rChannel = if (mono) tokens.contentTertiary else PondWater,
                gChannel = if (mono) tokens.contentPrimary else PondSky,
                bChannel = if (mono) tokens.contentPrimary else PondLight,
            ),
        )
        val cell = GooseTwinAtlasLut.BACKDROP_CELL_PX
        // Whole down to 41% of the circle and gone at 51%, so nothing stands behind the figure. It fades to both sides too.
        val down = Brush.verticalGradient(0.41f to Color.Black, 0.51f to Color.Transparent, startY = seen.top, endY = seen.bottom)
        val across = Brush.horizontalGradient(
            0.06f to Color.Transparent, 0.2f to Color.Black, 0.8f to Color.Black, 0.94f to Color.Transparent,
            startX = seen.left, endX = seen.right,
        )
        onDrawBehind {
            drawIntoCanvas { it.saveLayer(seen, Paint()) }
            clipPath(circle) {
                drawImage(
                    image = atlas,
                    srcOffset = IntOffset(GooseTwinAtlasLut.backdropSrcX(scene), GooseTwinAtlasLut.backdropSrcY(scene)),
                    srcSize = IntSize(cell, cell),
                    dstOffset = IntOffset(picture.left.roundToInt(), picture.top.roundToInt()),
                    dstSize = IntSize(picture.width.roundToInt(), picture.height.roundToInt()),
                    colorFilter = tint,
                    filterQuality = FilterQuality.None,
                )
            }
            drawRect(down, seen.topLeft, seen.size, blendMode = BlendMode.DstIn)
            drawRect(across, seen.topLeft, seen.size, blendMode = BlendMode.DstIn)
            drawIntoCanvas { it.restore() }
        }
    }
}

@Composable
private fun GooseTwinMipCanvas(
    atlas: ImageBitmap,
    plan: TwinRenderPlan,
    monoLeica1Bit: Boolean,
    reducedMotion: Boolean,
    tickState: IntState,
    honkFramesState: IntState,
    idleLifeTickState: IntState,
    crouchHoldState: State<Boolean>,
    rimColorState: State<Color>,
    sonarProgress: State<Float>,
    featherProgress: State<Float>,
    petProgress: State<Float>,
    portalRippleProgress: State<Float>,
    gazeOffset: IntOffset,
    whisperText: String?,
    isComboWhisper: Boolean,
    onSingleTap: (Long) -> Unit,
    onPetRub: () -> Unit,
    onCrouchChanged: (Boolean) -> Unit,
    onHonkTap: () -> Unit,
    onOpenPond: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val a11yState = plan.state.name.lowercase().replace('_', ' ')
    val rimMaskCache = remember(atlas) { HashMap<Long, ImageBitmap?>(64) }
    val roleAtlases = remember(atlas, tokens, monoLeica1Bit) { preTintRoleAtlases(atlas, tokens, monoLeica1Bit) }
    val latestOnHonkTap by rememberUpdatedState(onHonkTap)
    val latestOnSingleTap by rememberUpdatedState(onSingleTap)
    val latestOnPetRub by rememberUpdatedState(onPetRub)
    val latestOnCrouchChanged by rememberUpdatedState(onCrouchChanged)
    val latestOnOpenPond by rememberUpdatedState(onOpenPond)
    val latestGazeOffset by rememberUpdatedState(gazeOffset)
    val hasOpenPond = onOpenPond != null

    Box(
        modifier = modifier
            .size(TWIN_PORTHOLE_DIAMETER_DP.dp)
            .testTag(TWIN_APERTURE_OUTER_TAG)
            .semantics {
                role = Role.Button
                contentDescription = "Silly Goose biometric twin, $a11yState. Honk trigger."
                onClick(label = "Honk") {
                    latestOnHonkTap()
                    true
                }
                if (hasOpenPond) {
                    onLongClick(label = "Open Pocket Pond world") {
                        latestOnOpenPond?.invoke()
                        true
                    }
                }
            }
            .graphicsLayer()
            .drawWithCache {
                val spriteFilters = Array(TwinSignalRole.entries.size) { idx ->
                    buildTwinSpriteFilter(tokens, TwinSignalRole.entries[idx], monoLeica1Bit)
                }
                val ringStrokePx = 0.5.dp.toPx()
                val ringEdgePadPx = 2.dp.toPx()
                val minRingRadiusPx = 8.dp.toPx()
                var lastRimColor = Color.Unspecified
                var cachedRimFilter: ColorFilter? = null

                onDrawBehind {
                    val tick = if (reducedMotion) 0 else tickState.intValue
                    val idleLifeTick = if (reducedMotion) 0 else idleLifeTickState.intValue
                    val honkLeft = honkFramesState.intValue
                    val currentRimColor = rimColorState.value
                    val rimFilter = if (currentRimColor == lastRimColor && cachedRimFilter != null) {
                        cachedRimFilter!!
                    } else {
                        lastRimColor = currentRimColor
                        ColorFilter.tint(currentRimColor, BlendMode.SrcIn).also { cachedRimFilter = it }
                    }
                    blitTwinMonolithQuads(
                        atlas = atlas,
                        roleAtlases = roleAtlases,
                        rimMaskCache = rimMaskCache,
                        plan = plan,
                        tick = tick,
                        idleLifeTick = idleLifeTick,
                        honkFramesLeft = honkLeft,
                        rimColor = currentRimColor,
                        rimFilter = rimFilter,
                        spriteFilters = spriteFilters,
                        tokens = tokens,
                        monoLeica1Bit = monoLeica1Bit,
                        gazeOffset = latestGazeOffset,
                        crouchHolding = crouchHoldState.value,
                        sonarProgress = sonarProgress.value,
                        featherProgress = featherProgress.value,
                        petProgress = petProgress.value,
                        portalRippleProgress = portalRippleProgress.value,
                        reducedMotion = reducedMotion,
                        ringStrokePx = ringStrokePx,
                        ringEdgePadPx = ringEdgePadPx,
                        minRingRadiusPx = minRingRadiusPx,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // Only the centered 96.dp sprite zone intercepts tap/pet/long-press; outer dial rim stays unblocked.
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(STAGE_LOGICAL_PX.dp)
                .testTag(TWIN_SPRITE_HIT_TAG)
                .pointerInput(hasOpenPond) {
                    handleTwinSpriteGestures(
                        hasLongPress = hasOpenPond,
                        onSingleTap = { uptimeMs -> latestOnSingleTap(uptimeMs) },
                        onPetRub = { latestOnPetRub() },
                        onCrouchChanged = { holding -> latestOnCrouchChanged(holding) },
                        onLongPress = if (hasOpenPond) {
                            { latestOnOpenPond?.invoke() }
                        } else {
                            null
                        },
                    )
                },
        )
        if (!whisperText.isNullOrBlank()) {
            Text(
                text = whisperText,
                style = if (isComboWhisper) {
                    GooseType.Caption.copy(color = tokens.contentSecondary)
                } else {
                    GooseType.Coordinate.copy(color = tokens.contentSecondary)
                },
                textAlign = TextAlign.Center,
                maxLines = if (isComboWhisper) 2 else 1,
                softWrap = isComboWhisper,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = TWIN_PORTHOLE_DIAMETER_DP.dp)
                    .padding(horizontal = GooseSpacing.S4)
                    .padding(bottom = GooseSpacing.S4),
            )
        }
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
    // The figure is set straight on the dial: no capsule behind it. The hit area is the 48 dp box.
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
            .clickable(role = Role.Button, onClick = onScoreTap),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.widthIn(max = TWIN_THROAT_MAX_WIDTH_DP.dp),
        ) {
            Text(
                text = valueText,
                style = GooseType.Title.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = compactTierText,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
    val dotColor = if (hasConfounderAlert || expanded) tokens.signalWarning else tokens.contentPrimary
    // Borderless whisper toggle inside an accessible 48 dp touch target (zero pill chrome).
    Box(
        modifier = modifier
            .defaultMinSize(GooseSpacing.TouchTarget, GooseSpacing.TouchTarget)
            .clickable(role = Role.Button, onClickLabel = "Toggle Coach Symbiote slab", onClick = onClick),
        contentAlignment = Alignment.TopEnd,
    ) {
        Icon(
            imageVector = if (expanded) Icons.Rounded.Close else Icons.Rounded.MoreHoriz,
            contentDescription = null,
            tint = dotColor,
            modifier = Modifier
                .padding(horizontal = GooseSpacing.S8, vertical = GooseSpacing.S4)
                .size(18.dp),
        )
    }
}

/**
 * Compact `32×32` `surfaceVoid` bezel rendering the active hat-wearing goose for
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
            .size(GooseSpacing.S32)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceVoid)
            .border(width = 0.5.dp, color = tokens.borderGraticule, shape = GooseShapes.Control)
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

/**
 * Resolves exact grounded or socketed integer logical sprite coordinates for [prop] relative to
 * `(charX, charY)`, preventing chest/beak/eye overlap for grounded props and sleeping headgear.
 */
internal fun resolvePropLogicalOffset(
    prop: TwinProp,
    socketWord: Long,
    charX: Int = 0,
    charY: Int = 0,
): IntOffset {
    val beakX = GooseTwinAtlasLut.socketX(socketWord, TwinSocket.BEAK)
    val beakY = GooseTwinAtlasLut.socketY(socketWord, TwinSocket.BEAK)
    val feetY = GooseTwinAtlasLut.socketY(socketWord, TwinSocket.FEET)
    return when (prop) {
        TwinProp.MOKA_ESPRESSO_POT -> IntOffset(
            x = charX + maxOf(28, beakX),
            y = charY + feetY - 15,
        )
        TwinProp.SOURDOUGH_LOAF -> IntOffset(
            x = charX + maxOf(31, beakX),
            y = charY + feetY - 13,
        )
        TwinProp.BREAD_BOLUS -> IntOffset(
            x = charX + beakX + 1,
            y = charY + beakY - 3,
        )
        TwinProp.TINY_KETTLEBELL -> IntOffset(
            x = charX - 10,
            y = charY + feetY - 19,
        )
        TwinProp.MICRO_BARBELL -> IntOffset(
            x = charX - 16,
            y = charY + feetY - 18,
        )
        else -> {
            val socket = GooseTwinAtlasLut.propSocket(prop)
            val sx = GooseTwinAtlasLut.socketX(socketWord, socket)
            val sy = GooseTwinAtlasLut.socketY(socketWord, socket)
            val sz = GooseTwinAtlasLut.propSizePx(prop)
            val sleepCapNudge = if (
                prop == TwinProp.SLEEP_CAP &&
                GooseTwinAtlasLut.headPitch(socketWord) == GooseTwinAtlasLut.HEAD_PITCH_SLEEP_LOW
            ) {
                -2
            } else {
                0
            }
            IntOffset(
                x = charX + sx + prop.offsetX - (sz / 2),
                y = charY + sy + prop.offsetY - (sz / 2) + sleepCapNudge,
            )
        }
    }
}

private suspend fun PointerInputScope.handleTwinSpriteGestures(
    hasLongPress: Boolean,
    onSingleTap: (Long) -> Unit,
    onPetRub: () -> Unit,
    onCrouchChanged: (Boolean) -> Unit,
    onLongPress: (() -> Unit)?,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val startPos = down.position
        val downTimeMs = down.uptimeMillis
        val touchSlop = viewConfiguration.touchSlop
        val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
        val crouchOnsetMs = minOf(CROUCH_ANTICIPATION_MS, (longPressTimeoutMs / 2L).coerceAtLeast(1L))
        var elapsedMs = 0L
        var horizontalPet = false
        var verticalAborted = false
        var longPressed = false
        var crouchArmed = false
        var done = false

        while (!done && !verticalAborted && !longPressed) {
            val nextTimeoutMs = when {
                horizontalPet -> Long.MAX_VALUE
                !crouchArmed && hasLongPress -> (crouchOnsetMs - elapsedMs).coerceAtLeast(1L)
                hasLongPress -> (longPressTimeoutMs - elapsedMs).coerceAtLeast(1L)
                else -> Long.MAX_VALUE
            }
            val event = if (nextTimeoutMs < Long.MAX_VALUE) {
                withTimeoutOrNull(nextTimeoutMs) { awaitPointerEvent() }
            } else {
                awaitPointerEvent()
            }
            if (event == null) {
                elapsedMs += nextTimeoutMs
                if (!crouchArmed && hasLongPress) {
                    crouchArmed = true
                    onCrouchChanged(true)
                } else if (hasLongPress) {
                    longPressed = true
                    crouchArmed = false
                    onCrouchChanged(false)
                    onLongPress?.invoke()
                }
                continue
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
            if (change == null || change.isConsumed) {
                verticalAborted = true
                if (crouchArmed) onCrouchChanged(false)
                continue
            }
            elapsedMs = (change.uptimeMillis - downTimeMs).coerceAtLeast(elapsedMs)
            if (!change.pressed) {
                done = true
                if (crouchArmed) onCrouchChanged(false)
                change.consume()
                if (!horizontalPet) {
                    onSingleTap(change.uptimeMillis)
                }
                continue
            }
            val dx = change.position.x - startPos.x
            val dy = change.position.y - startPos.y
            if (!horizontalPet) {
                if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                    horizontalPet = true
                    if (crouchArmed) {
                        crouchArmed = false
                        onCrouchChanged(false)
                    }
                    change.consume()
                    onPetRub()
                } else if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                    verticalAborted = true
                    if (crouchArmed) {
                        crouchArmed = false
                        onCrouchChanged(false)
                    }
                }
            } else {
                change.consume()
            }
        }

        if (longPressed) {
            while (true) {
                val upEvent = awaitPointerEvent()
                val anyPressed = upEvent.changes.any { it.pressed }
                upEvent.changes.forEach { it.consume() }
                if (!anyPressed) break
            }
        }
    }
}

private fun getOrBuildDilatedRimMask(
    atlas: ImageBitmap,
    cache: MutableMap<Long, ImageBitmap?>,
    srcX: Int,
    srcY: Int,
    width: Int,
    height: Int,
): ImageBitmap? {
    if (srcX < 0 || srcY < 0 || srcX + width > atlas.width || srcY + height > atlas.height) {
        return null
    }
    val key = ((srcX.toLong() and 0xFFFFL) shl 48) or
        ((srcY.toLong() and 0xFFFFL) shl 32) or
        ((width.toLong() and 0xFFFFL) shl 16) or
        (height.toLong() and 0xFFFFL)
    if (cache.containsKey(key)) return cache[key]
    val mask = try {
        val srcPixels = IntArray(width * height)
        atlas.readPixels(
            buffer = srcPixels,
            startX = srcX,
            startY = srcY,
            width = width,
            height = height,
        )
        val dilated = dilateAlphaMask4Neighbor(srcPixels, width, height)
        Bitmap.createBitmap(dilated, width + 2, height + 2, Bitmap.Config.ARGB_8888).asImageBitmap()
    } catch (_: Throwable) {
        null
    }
    cache[key] = mask
    return mask
}

private fun DrawScope.blitRimQuad(
    atlas: ImageBitmap,
    rimMaskCache: MutableMap<Long, ImageBitmap?>,
    srcX: Int,
    srcY: Int,
    srcW: Int,
    srcH: Int,
    originX: Int,
    originY: Int,
    logicalX: Int,
    logicalY: Int,
    texelPx: Int,
    rimFilter: ColorFilter,
) {
    val mask = getOrBuildDilatedRimMask(atlas, rimMaskCache, srcX, srcY, srcW, srcH)
    if (mask != null) {
        drawImage(
            image = mask,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(srcW + 2, srcH + 2),
            dstOffset = IntOffset(originX + (logicalX - 1) * texelPx, originY + (logicalY - 1) * texelPx),
            dstSize = IntSize((srcW + 2) * texelPx, (srcH + 2) * texelPx),
            colorFilter = rimFilter,
            filterQuality = FilterQuality.None,
        )
        return
    }
    // Fallback for test shadow bitmaps lacking readable atlas dimensions: 4-neighbor integer offsets.
    val offsets = arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
    for ((dx, dy) in offsets) {
        blitIntegerQuad(
            atlas = atlas,
            srcX = srcX,
            srcY = srcY,
            srcW = srcW,
            srcH = srcH,
            originX = originX,
            originY = originY,
            logicalX = logicalX + dx,
            logicalY = logicalY + dy,
            texelPx = texelPx,
            colorFilter = rimFilter,
        )
    }
}

private fun DrawScope.blitSocketPropRim(
    atlas: ImageBitmap,
    rimMaskCache: MutableMap<Long, ImageBitmap?>,
    prop: TwinProp,
    socketWord: Long,
    charX: Int,
    charY: Int,
    tick: Int,
    originX: Int,
    originY: Int,
    texelPx: Int,
    rimFilter: ColorFilter,
) {
    val sz = GooseTwinAtlasLut.propSizePx(prop)
    val frame = tick % GooseTwinAtlasLut.propFrameCount(prop)
    val pos = resolvePropLogicalOffset(prop, socketWord, charX, charY)
    blitRimQuad(
        atlas = atlas,
        rimMaskCache = rimMaskCache,
        srcX = GooseTwinAtlasLut.propSrcX(prop, frame),
        srcY = GooseTwinAtlasLut.propSrcY(prop),
        srcW = sz,
        srcH = sz,
        originX = originX,
        originY = originY,
        logicalX = pos.x,
        logicalY = pos.y,
        texelPx = texelPx,
        rimFilter = rimFilter,
    )
}

private fun DrawScope.drawSnapTexel(
    originX: Int,
    originY: Int,
    logicalX: Int,
    logicalY: Int,
    texelPx: Int,
    color: Color,
    widthTexels: Int = 1,
    heightTexels: Int = 1,
) {
    drawRect(
        color = color,
        topLeft = Offset(
            (originX + logicalX * texelPx).toFloat(),
            (originY + logicalY * texelPx).toFloat(),
        ),
        size = Size(
            (widthTexels * texelPx).toFloat(),
            (heightTexels * texelPx).toFloat(),
        ),
    )
}

private fun DrawScope.drawStateAuraMotes(
    plan: TwinRenderPlan,
    rimColor: Color,
    tokens: GooseTokens,
    monoLeica1Bit: Boolean,
    tick: Int,
    idleLifeTick: Int,
    reducedMotion: Boolean,
    originX: Int,
    originY: Int,
    charX: Int,
    charY: Int,
    texelPx: Int,
) {
    val phase = if (reducedMotion) 0 else (tick + idleLifeTick) and 7
    val amberAccent = if (monoLeica1Bit) tokens.contentPrimary else tokens.signalWarning
    val dreamAccent = if (monoLeica1Bit) tokens.contentPrimary else tokens.stageLight
    val labAccent = if (monoLeica1Bit) tokens.contentPrimary else tokens.signalLabActive

    when {
        plan.state == TwinStateId.BATEMAN_WIRED_EYE -> {
            val lift = phase and 3
            drawSnapTexel(originX, originY, charX + 35, charY + 18 - lift, texelPx, rimColor.copy(alpha = 0.72f))
            drawSnapTexel(originX, originY, charX + 37, charY + 15 - (lift and 1), texelPx, amberAccent.copy(alpha = 0.75f))
            drawSnapTexel(originX, originY, charX + 39, charY + 12 - ((lift + 1) and 3), texelPx, rimColor.copy(alpha = 0.48f))
            drawSnapTexel(originX, originY, charX + 31, charY + 11 + (lift and 1), texelPx, amberAccent.copy(alpha = 0.65f))
        }
        plan.state == TwinStateId.SLEEP_LOAF -> {
            val twinkleA = if (reducedMotion || (phase and 1) == 0) 0.58f else 0.30f
            val twinkleB = if (reducedMotion || (phase and 2) == 0) 0.42f else 0.66f
            drawSnapTexel(originX, originY, charX - 5, charY + 6, texelPx, rimColor.copy(alpha = twinkleA))
            drawSnapTexel(originX, originY, charX + 37, charY + 5, texelPx, dreamAccent.copy(alpha = twinkleB))
            drawSnapTexel(originX, originY, charX + 41, charY + 13, texelPx, rimColor.copy(alpha = twinkleA * 0.8f))
            drawSnapTexel(originX, originY, charX + 2, charY + 2, texelPx, dreamAccent.copy(alpha = twinkleB * 0.7f))
        }
        plan.state == TwinStateId.POST_MEAL_PECK_GULP -> {
            val rise = phase and 3
            drawSnapTexel(originX, originY, charX + 36, charY + 24 - rise, texelPx, rimColor.copy(alpha = 0.62f))
            drawSnapTexel(originX, originY, charX + 40, charY + 22 - (rise and 1), texelPx, rimColor.copy(alpha = 0.45f))
            drawSnapTexel(originX, originY, charX + 34, charY + 35, texelPx, rimColor.copy(alpha = 0.55f))
            drawSnapTexel(originX, originY, charX + 42, charY + 35, texelPx, amberAccent.copy(alpha = 0.48f))
        }
        plan.state == TwinStateId.Z4_Z5_SPRINT -> {
            val slide = if (reducedMotion) 0 else (phase and 3) * 2
            drawSnapTexel(originX, originY, charX - 6 - (slide and 2), charY + 16, texelPx, rimColor.copy(alpha = 0.72f), widthTexels = 4)
            drawSnapTexel(originX, originY, charX - 9 - ((slide + 1) and 3), charY + 21, texelPx, rimColor.copy(alpha = 0.56f), widthTexels = 5)
            drawSnapTexel(originX, originY, charX - 5 - (slide and 1), charY + 26, texelPx, rimColor.copy(alpha = 0.42f), widthTexels = 3)
        }
        plan.eyeOverlay == TwinPropId.LAB_GOGGLES -> {
            val shimmer = if (reducedMotion || (phase and 1) == 0) 0.52f else 0.32f
            drawSnapTexel(originX, originY, charX - 4, charY + 7, texelPx, rimColor.copy(alpha = shimmer))
            drawSnapTexel(originX, originY, charX + 36, charY + 6, texelPx, labAccent.copy(alpha = shimmer))
            drawSnapTexel(originX, originY, charX + 39, charY + 18, texelPx, rimColor.copy(alpha = shimmer * 0.85f))
        }
        else -> {
            // Subtle grounded shadow ellipse directly beneath Pixel Goose's feet (zero stray floating pixels).
            val shadowW = 22f * texelPx
            val shadowH = 3.5f * texelPx
            val shadowCx = originX + (charX + 20f) * texelPx
            val shadowCy = originY + (charY + 37.5f) * texelPx
            drawOval(
                color = tokens.contentPrimary.copy(alpha = 0.08f),
                topLeft = Offset(shadowCx - shadowW / 2f, shadowCy - shadowH / 2f),
                size = Size(shadowW, shadowH),
            )
        }
    }
}

private fun DrawScope.drawGestureParticlesAndRings(
    dstSide: Int,
    originX: Int,
    originY: Int,
    texelPx: Int,
    socketWord: Long,
    charX: Int,
    charY: Int,
    rimColor: Color,
    tokens: GooseTokens,
    monoLeica1Bit: Boolean,
    sonarProgress: Float,
    featherProgress: Float,
    petProgress: Float,
    portalRippleProgress: Float,
    reducedMotion: Boolean,
    ringStrokePx: Float,
    ringEdgePadPx: Float,
    minRingRadiusPx: Float,
) {
    val feetX = originX + 20f * texelPx
    val feetY = originY + 35f * texelPx
    val maxRadius = (minOf(feetX, dstSide - feetX, feetY, dstSide - feetY) - ringEdgePadPx)
        .coerceAtLeast(minRingRadiusPx)
    val minRadius = (10f * texelPx).coerceAtLeast(minRingRadiusPx)

    if (sonarProgress in 0f..1f) {
        val radius = if (reducedMotion) minRadius + (maxRadius - minRadius) * 0.55f else minRadius + (maxRadius - minRadius) * sonarProgress
        val ringAlpha = (1f - sonarProgress) * 0.85f
        if (ringAlpha > 0.01f) {
            drawCircle(
                color = rimColor.copy(alpha = ringAlpha),
                radius = radius,
                center = Offset(feetX, feetY),
                style = Stroke(width = ringStrokePx),
            )
        }
        if (!reducedMotion && sonarProgress < 0.85f) {
            val beakX = GooseTwinAtlasLut.socketX(socketWord, TwinSocket.BEAK)
            val beakY = GooseTwinAtlasLut.socketY(socketWord, TwinSocket.BEAK)
            val noteX = charX + beakX + 4 + (sonarProgress * 3f).roundToInt()
            val noteY = charY + beakY - 4 - (sonarProgress * 10f).roundToInt()
            val noteColor = rimColor.copy(alpha = (1f - sonarProgress) * 0.9f)
            drawSnapTexel(originX, originY, noteX, noteY, texelPx, noteColor, widthTexels = 2)
            drawSnapTexel(originX, originY, noteX + 1, noteY - 2, texelPx, noteColor, heightTexels = 2)
            drawSnapTexel(originX, originY, noteX + 2, noteY - 2, texelPx, noteColor)
        }
    }

    if (portalRippleProgress in 0f..1f) {
        val centerX = originX + 20f * texelPx
        val centerY = originY + 20f * texelPx
        val portalRadius = minRadius + (maxRadius - minRadius) * (if (reducedMotion) 0.65f else portalRippleProgress)
        val portalAlpha = (1f - portalRippleProgress) * 0.9f
        if (portalAlpha > 0.01f) {
            drawCircle(
                color = rimColor.copy(alpha = portalAlpha),
                radius = portalRadius,
                center = Offset(centerX, centerY),
                style = Stroke(width = ringStrokePx),
            )
        }
    }

    if (featherProgress in 0f..0.99f && !reducedMotion) {
        val alpha = (1f - featherProgress).coerceIn(0f, 1f)
        val featherColor = tokens.contentPrimary.copy(alpha = alpha)
        val step = (featherProgress * 11f).roundToInt()
        val arcDrop = (featherProgress * featherProgress * 4f).roundToInt()
        drawSnapTexel(originX, originY, charX + 12 - step, charY + 18 - step / 2 + arcDrop, texelPx, featherColor, widthTexels = 2)
        drawSnapTexel(originX, originY, charX + 26 + step, charY + 17 - step / 2 + arcDrop, texelPx, featherColor, widthTexels = 2)
        drawSnapTexel(originX, originY, charX + 9 - (step * 2) / 3, charY + 25 + arcDrop, texelPx, rimColor.copy(alpha = alpha))
        drawSnapTexel(originX, originY, charX + 29 + (step * 2) / 3, charY + 24 + arcDrop, texelPx, rimColor.copy(alpha = alpha))
    }

    if (petProgress in 0f..0.99f) {
        val headX = GooseTwinAtlasLut.socketX(socketWord, TwinSocket.HEAD)
        val headY = GooseTwinAtlasLut.socketY(socketWord, TwinSocket.HEAD)
        val sparkleAlpha = (1f - petProgress).coerceIn(0f, 1f)
        val warmSpark = (if (monoLeica1Bit) tokens.contentPrimary else tokens.signalWarning).copy(alpha = sparkleAlpha)
        val lift = if (reducedMotion) 0 else (petProgress * 5f).roundToInt()
        drawSnapTexel(originX, originY, charX + headX - 5, charY + headY - 2 - lift, texelPx, warmSpark)
        drawSnapTexel(originX, originY, charX + headX + 6, charY + headY - 3 - lift, texelPx, warmSpark)
        drawSnapTexel(originX, originY, charX + headX + 1, charY + headY - 6 - lift, texelPx, rimColor.copy(alpha = sparkleAlpha))
    }
}

private fun isAwakeEyeAnim(anim: TwinBaseAnim): Boolean = when (anim) {
    TwinBaseAnim.IDLE_PERCH,
    TwinBaseAnim.WADDLE,
    TwinBaseAnim.Z4_Z5_SPRINT,
    TwinBaseAnim.POST_MEAL_PECK_GULP,
    TwinBaseAnim.HONK_JUMP,
    TwinBaseAnim.CHALK_CLAP,
    TwinBaseAnim.DRAFTING_TUCK,
    TwinBaseAnim.SKIPPER_CAMP_PERCH,
    -> true
    TwinBaseAnim.SLEEP_LOAF,
    TwinBaseAnim.BATEMAN_WIRED_EYE,
    TwinBaseAnim.BREATHWORK_FLOAT,
    TwinBaseAnim.OFF_WRIST_SIGNPOST,
    -> false
}

private fun DrawScope.drawEyeMicroLifeOverlay(
    plan: TwinRenderPlan,
    activeAnim: TwinBaseAnim,
    socketWord: Long,
    tokens: GooseTokens,
    originX: Int,
    originY: Int,
    charX: Int,
    charY: Int,
    texelPx: Int,
    blinkActive: Boolean,
    happyClosedEye: Boolean,
    gazeOffset: IntOffset,
) {
    if (plan.eyeOverlay != null || !isAwakeEyeAnim(activeAnim)) return
    val headX = GooseTwinAtlasLut.socketX(socketWord, TwinSocket.HEAD)
    val headY = GooseTwinAtlasLut.socketY(socketWord, TwinSocket.HEAD)
    val eyeX = charX + headX
    val eyeY = charY + headY + 2
    when {
        happyClosedEye || blinkActive -> {
            drawSnapTexel(originX, originY, eyeX, eyeY, texelPx, tokens.contentPrimary)
            drawSnapTexel(originX, originY, eyeX, eyeY + 1, texelPx, tokens.surfaceInstrument)
            if (happyClosedEye) {
                drawSnapTexel(originX, originY, eyeX + 1, eyeY + 1, texelPx, tokens.surfaceInstrument)
            }
        }
        gazeOffset.x != 0 || gazeOffset.y != 0 -> {
            val gx = gazeOffset.x.coerceIn(-1, 1)
            val gy = gazeOffset.y.coerceIn(-1, 1)
            drawSnapTexel(originX, originY, eyeX, eyeY, texelPx, tokens.contentPrimary)
            drawSnapTexel(originX, originY, eyeX + gx, eyeY + gy, texelPx, tokens.surfaceInstrument)
        }
    }
}

private fun DrawScope.blitTwinMonolithQuads(
    atlas: ImageBitmap,
    roleAtlases: Array<ImageBitmap>?,
    rimMaskCache: MutableMap<Long, ImageBitmap?>,
    plan: TwinRenderPlan,
    tick: Int,
    idleLifeTick: Int,
    honkFramesLeft: Int,
    rimColor: Color,
    rimFilter: ColorFilter,
    spriteFilters: Array<ColorFilter>,
    tokens: GooseTokens,
    monoLeica1Bit: Boolean,
    gazeOffset: IntOffset,
    crouchHolding: Boolean,
    sonarProgress: Float,
    featherProgress: Float,
    petProgress: Float,
    portalRippleProgress: Float,
    reducedMotion: Boolean,
    ringStrokePx: Float,
    ringEdgePadPx: Float,
    minRingRadiusPx: Float,
) {
    val dstSide = size.minDimension.roundToInt().coerceAtLeast(STAGE_LOGICAL_PX)
    val texelPx = (dstSide / MONOLITH_LOGICAL_SPAN_PX).coerceAtLeast(1)
    val charSidePx = GooseTwinAtlasLut.CHAR_CELL_PX * texelPx
    val originX = (dstSide - charSidePx) / 2
    val originY = (dstSide - charSidePx) / 2
    val copperOrd = TwinSignalRole.COPPER_WARNING.ordinal
    val copperAtlas = roleAtlases?.get(copperOrd) ?: atlas
    val copperFilter = if (roleAtlases != null) null else spriteFilters[copperOrd]

    if (plan.state == TwinStateId.OFF_WRIST) {
        val signAnim = TwinBaseAnim.OFF_WRIST_SIGNPOST
        val signX = GooseTwinAtlasLut.animSrcX(signAnim, 0)
        val signY = GooseTwinAtlasLut.animSrcY(signAnim, 0)
        val signWord = GooseTwinAtlasLut.socketWord(signAnim, 0)
        drawGestureParticlesAndRings(
            dstSide = dstSide,
            originX = originX,
            originY = originY,
            texelPx = texelPx,
            socketWord = signWord,
            charX = 0,
            charY = 0,
            rimColor = rimColor,
            tokens = tokens,
            monoLeica1Bit = monoLeica1Bit,
            sonarProgress = sonarProgress,
            featherProgress = featherProgress,
            petProgress = petProgress,
            portalRippleProgress = portalRippleProgress,
            reducedMotion = reducedMotion,
            ringStrokePx = ringStrokePx,
            ringEdgePadPx = ringEdgePadPx,
            minRingRadiusPx = minRingRadiusPx,
        )
        blitRimQuad(
            atlas = atlas,
            rimMaskCache = rimMaskCache,
            srcX = signX,
            srcY = signY,
            srcW = GooseTwinAtlasLut.CHAR_CELL_PX,
            srcH = GooseTwinAtlasLut.CHAR_CELL_PX,
            originX = originX,
            originY = originY,
            logicalX = 0,
            logicalY = 0,
            texelPx = texelPx,
            rimFilter = rimFilter,
        )
        blitIntegerQuad(
            atlas = copperAtlas,
            srcX = signX,
            srcY = signY,
            srcW = GooseTwinAtlasLut.CHAR_CELL_PX,
            srcH = GooseTwinAtlasLut.CHAR_CELL_PX,
            originX = originX,
            originY = originY,
            logicalX = 0,
            logicalY = 0,
            texelPx = texelPx,
            colorFilter = copperFilter,
        )
        return
    }

    val comboFlapActive = !reducedMotion && featherProgress in 0f..0.99f
    val activeAnim = when {
        comboFlapActive -> TwinBaseAnim.CHALK_CLAP
        honkFramesLeft > 0 -> TwinBaseAnim.HONK_JUMP
        plan.loop == CoreLoopId.HONK_JUMP -> TwinBaseAnim.IDLE_PERCH
        else -> toAtlasAnim(plan.loop)
    }
    val frameIdx = when {
        comboFlapActive -> (featherProgress * 6f).roundToInt() and 1
        honkFramesLeft > 0 -> (HONK_BURST_FRAMES - honkFramesLeft) and 3
        tick == 0 && !reducedMotion && activeAnim == TwinBaseAnim.IDLE_PERCH && (idleLifeTick % 7 == 4) -> 3
        else -> tick % activeAnim.frameCount
    }
    val socketWord = GooseTwinAtlasLut.socketWord(activeAnim, frameIdx)
    val charX = gazeOffset.x.coerceIn(-2, 2)
    val honkJumpY = if (honkFramesLeft > 0 && !comboFlapActive) -4 else 0
    val idleBobY = if (
        !reducedMotion &&
        honkFramesLeft == 0 &&
        !comboFlapActive &&
        !crouchHolding &&
        activeAnim == TwinBaseAnim.IDLE_PERCH
    ) {
        -(idleLifeTick and 1)
    } else {
        0
    }
    val petActive = petProgress in 0f..0.99f
    val petBounceY = if (!reducedMotion && petActive && petProgress < 0.48f) -1 else 0
    val crouchY = if (crouchHolding && !reducedMotion) 2 else 0
    val charY = gazeOffset.y.coerceIn(-1, 1) + honkJumpY + idleBobY + petBounceY + crouchY
    val charSrcX = GooseTwinAtlasLut.animSrcX(activeAnim, frameIdx)
    val charSrcY = GooseTwinAtlasLut.animSrcY(activeAnim, frameIdx)

    drawStateAuraMotes(
        plan = plan,
        rimColor = rimColor,
        tokens = tokens,
        monoLeica1Bit = monoLeica1Bit,
        tick = tick,
        idleLifeTick = idleLifeTick,
        reducedMotion = reducedMotion,
        originX = originX,
        originY = originY,
        charX = charX,
        charY = charY,
        texelPx = texelPx,
    )
    drawGestureParticlesAndRings(
        dstSide = dstSide,
        originX = originX,
        originY = originY,
        texelPx = texelPx,
        socketWord = socketWord,
        charX = charX,
        charY = charY,
        rimColor = rimColor,
        tokens = tokens,
        monoLeica1Bit = monoLeica1Bit,
        sonarProgress = sonarProgress,
        featherProgress = featherProgress,
        petProgress = petProgress,
        portalRippleProgress = portalRippleProgress,
        reducedMotion = reducedMotion,
        ringStrokePx = ringStrokePx,
        ringEdgePadPx = ringEdgePadPx,
        minRingRadiusPx = minRingRadiusPx,
    )

    // Pass 1: Crisp 1-texel dilated optical chromatic rim around composite sprite + gear
    plan.sockets[SocketSlot.MOUNT]?.let { propId ->
        blitSocketPropRim(atlas, rimMaskCache, toAtlasProp(propId), socketWord, charX, charY, tick, originX, originY, texelPx, rimFilter)
    }
    blitRimQuad(
        atlas = atlas,
        rimMaskCache = rimMaskCache,
        srcX = charSrcX,
        srcY = charSrcY,
        srcW = GooseTwinAtlasLut.CHAR_CELL_PX,
        srcH = GooseTwinAtlasLut.CHAR_CELL_PX,
        originX = originX,
        originY = originY,
        logicalX = charX,
        logicalY = charY,
        texelPx = texelPx,
        rimFilter = rimFilter,
    )
    for (slot in arrayOf(SocketSlot.BACK, SocketSlot.FEET, SocketSlot.BEAK, SocketSlot.HEAD)) {
        plan.sockets[slot]?.let { propId ->
            blitSocketPropRim(atlas, rimMaskCache, toAtlasProp(propId), socketWord, charX, charY, tick, originX, originY, texelPx, rimFilter)
        }
    }

    // Pass 2: Integer-scaled 16-bit sprite & orthogonal socketed props
    plan.sockets[SocketSlot.MOUNT]?.let { propId ->
        blitSocketPropInteger(atlas, roleAtlases, toAtlasProp(propId), socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
    }
    blitIntegerQuad(
        atlas = copperAtlas,
        srcX = charSrcX,
        srcY = charSrcY,
        srcW = GooseTwinAtlasLut.CHAR_CELL_PX,
        srcH = GooseTwinAtlasLut.CHAR_CELL_PX,
        originX = originX,
        originY = originY,
        logicalX = charX,
        logicalY = charY,
        texelPx = texelPx,
        colorFilter = copperFilter,
    )
    val blinkActive = !reducedMotion && honkFramesLeft == 0 && !comboFlapActive && (idleLifeTick % 5 == 3)
    drawEyeMicroLifeOverlay(
        plan = plan,
        activeAnim = activeAnim,
        socketWord = socketWord,
        tokens = tokens,
        originX = originX,
        originY = originY,
        charX = charX,
        charY = charY,
        texelPx = texelPx,
        blinkActive = blinkActive,
        happyClosedEye = petActive,
        gazeOffset = gazeOffset,
    )
    blitEquippedPropsInteger(atlas, roleAtlases, plan, socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
}

private fun DrawScope.blitEquippedPropsInteger(
    atlas: ImageBitmap,
    roleAtlases: Array<ImageBitmap>?,
    plan: TwinRenderPlan,
    socketWord: Long,
    originX: Int,
    originY: Int,
    charX: Int,
    charY: Int,
    tick: Int,
    texelPx: Int,
    spriteFilters: Array<ColorFilter>,
) {
    plan.sockets[SocketSlot.BACK]?.let {
        blitSocketPropInteger(atlas, roleAtlases, toAtlasProp(it), socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
    }
    plan.sockets[SocketSlot.FEET]?.let {
        blitSocketPropInteger(atlas, roleAtlases, toAtlasProp(it), socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
    }
    plan.sockets[SocketSlot.BEAK]?.let {
        blitSocketPropInteger(atlas, roleAtlases, toAtlasProp(it), socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
    }
    plan.sockets[SocketSlot.HEAD]?.let {
        blitSocketPropInteger(atlas, roleAtlases, toAtlasProp(it), socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
    }
    plan.eyeOverlay?.let {
        blitSocketPropInteger(atlas, roleAtlases, toAtlasProp(it), socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
    }
    val aura = plan.sockets[SocketSlot.AURA]
    if (aura != null && aura != TwinPropId.COACH_PEEK_BUBBLE) {
        blitSocketPropInteger(atlas, roleAtlases, toAtlasProp(aura), socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
    }
    when (plan.state) {
        TwinStateId.SLEEP_LOAF ->
            blitSocketPropInteger(atlas, roleAtlases, TwinProp.SLEEP_ZZZ_AURA, socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
        TwinStateId.BREATHWORK_FLOAT ->
            blitSocketPropInteger(atlas, roleAtlases, TwinProp.BREATH_HALO_AURA, socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
        TwinStateId.BATEMAN_WIRED_EYE ->
            blitSocketPropInteger(atlas, roleAtlases, TwinProp.WIRED_EYE_SPARK, socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
        TwinStateId.POST_MEAL_PECK_GULP ->
            blitSocketPropInteger(atlas, roleAtlases, TwinProp.BREAD_BOLUS, socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
        TwinStateId.Z4_Z5_SPRINT ->
            if (aura == null) {
                blitSocketPropInteger(atlas, roleAtlases, TwinProp.SPEED_LINES_AURA, socketWord, originX, originY, charX, charY, tick, texelPx, spriteFilters)
            }
        else -> Unit
    }
}

private fun DrawScope.blitSocketPropInteger(
    atlas: ImageBitmap,
    roleAtlases: Array<ImageBitmap>?,
    prop: TwinProp,
    socketWord: Long,
    originX: Int,
    originY: Int,
    charX: Int,
    charY: Int,
    tick: Int,
    texelPx: Int,
    spriteFilters: Array<ColorFilter>,
) {
    val sz = GooseTwinAtlasLut.propSizePx(prop)
    val frame = tick % GooseTwinAtlasLut.propFrameCount(prop)
    val pos = resolvePropLogicalOffset(prop, socketWord, charX, charY)
    val role = if (GooseTwinAtlasLut.propUsesSignalAccent(prop)) prop.signalRole else TwinSignalRole.COPPER_WARNING
    blitIntegerQuad(
        atlas = roleAtlases?.get(role.ordinal) ?: atlas,
        srcX = GooseTwinAtlasLut.propSrcX(prop, frame),
        srcY = GooseTwinAtlasLut.propSrcY(prop),
        srcW = sz,
        srcH = sz,
        originX = originX,
        originY = originY,
        logicalX = pos.x,
        logicalY = pos.y,
        texelPx = texelPx,
        colorFilter = if (roleAtlases != null) null else spriteFilters[role.ordinal],
    )
}

private fun DrawScope.blitIntegerQuad(
    atlas: ImageBitmap,
    srcX: Int,
    srcY: Int,
    srcW: Int,
    srcH: Int,
    originX: Int,
    originY: Int,
    logicalX: Int,
    logicalY: Int,
    texelPx: Int,
    colorFilter: ColorFilter?,
) {
    drawImage(
        image = atlas,
        srcOffset = IntOffset(srcX, srcY),
        srcSize = IntSize(srcW, srcH),
        dstOffset = IntOffset(originX + logicalX * texelPx, originY + logicalY * texelPx),
        dstSize = IntSize(srcW * texelPx, srcH * texelPx),
        colorFilter = colorFilter,
        filterQuality = FilterQuality.None,
    )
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
    roleAtlases: Array<ImageBitmap>? = null,
) {
    plan.sockets[SocketSlot.BACK]?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
    }
    plan.sockets[SocketSlot.FEET]?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
    }
    plan.sockets[SocketSlot.BEAK]?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
    }
    plan.sockets[SocketSlot.HEAD]?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
    }
    plan.eyeOverlay?.let {
        blitSocketProp(atlas, toAtlasProp(it), socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
    }
    val aura = plan.sockets[SocketSlot.AURA]
    if (aura != null && aura != TwinPropId.COACH_PEEK_BUBBLE) {
        blitSocketProp(atlas, toAtlasProp(aura), socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
    }
    when (plan.state) {
        TwinStateId.SLEEP_LOAF ->
            blitSocketProp(atlas, TwinProp.SLEEP_ZZZ_AURA, socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
        TwinStateId.BREATHWORK_FLOAT ->
            blitSocketProp(atlas, TwinProp.BREATH_HALO_AURA, socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
        TwinStateId.BATEMAN_WIRED_EYE ->
            blitSocketProp(atlas, TwinProp.WIRED_EYE_SPARK, socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
        TwinStateId.POST_MEAL_PECK_GULP ->
            blitSocketProp(atlas, TwinProp.BREAD_BOLUS, socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
        TwinStateId.Z4_Z5_SPRINT ->
            if (aura == null) {
                blitSocketProp(atlas, TwinProp.SPEED_LINES_AURA, socketWord, charX, charY, tick, scale, spriteFilters, roleAtlases)
            }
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
    roleAtlases: Array<ImageBitmap>? = null,
) {
    val sz = GooseTwinAtlasLut.propSizePx(prop)
    val frame = tick % GooseTwinAtlasLut.propFrameCount(prop)
    val pos = resolvePropLogicalOffset(prop, socketWord, charX, charY)
    val role = if (GooseTwinAtlasLut.propUsesSignalAccent(prop)) prop.signalRole else TwinSignalRole.COPPER_WARNING
    blitScaledQuad(
        atlas = roleAtlases?.get(role.ordinal) ?: atlas,
        srcX = GooseTwinAtlasLut.propSrcX(prop, frame),
        srcY = GooseTwinAtlasLut.propSrcY(prop),
        srcW = sz,
        srcH = sz,
        logicalX = pos.x,
        logicalY = pos.y,
        scale = scale,
        colorFilter = if (roleAtlases != null) null else spriteFilters[role.ordinal],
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
    colorFilter: ColorFilter?,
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
