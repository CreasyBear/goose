package com.noop.ui.twin

import androidx.compose.ui.graphics.Color
import com.noop.ui.designsystem.GooseDarkTokens

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.noop.biohack.ProtocolState
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GooseTwinAtlasLut
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.SocketSlot
import com.noop.biohack.twin.TwinBaseAnim
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinModality
import com.noop.biohack.twin.TwinProp
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinSocket
import com.noop.biohack.twin.TwinStateId
import com.noop.biohack.twin.TwinTrialContext
import com.noop.biohack.twin.TwinWearStatus
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.PkFieldBuilder
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkFieldSleepArc
import com.noop.ui.designsystem.field.PkMilestoneKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
class GooseTwinDialApertureTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun calmMorningSnapshot(): GooseTwinSignalSnapshot = GooseTwinSignalSnapshot(
        monotonicElapsedMs = 5_000L,
        wallEpochSec = 1_765_098_000L, // 09:00 UTC
        civilDateIso = "2026-12-07",
        localMinuteOfDay = 9 * 60,
        wearStatus = TwinWearStatus.SCORED,
        chargePct = 78.0,
    )

    @Test
    fun physiologicalStateResolverCoversAllSixStates() {
        val tokens = GooseDarkTokens
        val baseSnap = calmMorningSnapshot()
        val windowStart = baseSnap.wallEpochSec - 3 * 3_600L // 06:00

        // 1. Calm rest / morning default -> Lunar Silver + calm baseline anim
        val calmState = resolveTwinLiveVisualState(
            snapshot = baseSnap,
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.IDLE_PERCH, calmState.anim)
        assertNull(calmState.prop)
        assertEquals(tokens.signalNeutralSilver, calmState.rimColor)

        // Sub-50mg bedtime caffeine override remains calm
        val subThreshold = resolveTwinLiveVisualState(
            snapshot = baseSnap,
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.IDLE_PERCH, subThreshold.anim)
        assertEquals(tokens.signalNeutralSilver, subThreshold.rimColor)

        // 2. A measured bedtime caffeine >= 50 mg est. -> the goose's own blue + BATEMAN_WIRED_EYE + MOKA_ESPRESSO_POT
        val wiredCaffeine = resolveTwinLiveVisualState(
            snapshot = baseSnap.copy(caffeineAtBedtimeMg = 64.0),
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.BATEMAN_WIRED_EYE, wiredCaffeine.anim)
        assertEquals(TwinPropId.MOKA_ESPRESSO_POT, wiredCaffeine.prop)
        assertEquals("the goose's own blue, whatever the compound palette holds", Color(0xFF5469F2), wiredCaffeine.rimColor)

        // 3. Scrubbing inside sleep window -> Lunar Indigo + SLEEP_LOAF + SLEEP_CAP
        val sleepSeries = PkFieldBuilder.buildDayWindowSeries(
            windowStartEpochSec = windowStart,
            doses = emptyList(),
            tokens = tokens,
            sleepArc = PkFieldSleepArc(startFraction = 0.0f, endFraction = 0.12f),
            milestones = listOf(
                PkFieldMilestone(
                    id = "hr_nadir",
                    kind = PkMilestoneKind.HR_NADIR,
                    epochSec = windowStart + 1_800L,
                    xFraction = 0.04f,
                    label = "HR nadir",
                ),
            ),
        )
        val sleepScrub = resolveTwinLiveVisualState(
            snapshot = baseSnap,
            fieldSeries = sleepSeries,
            fieldFocus = FieldFocusState(active = true, xFraction = 0.06f, strength = 1f),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.SLEEP_LOAF, sleepScrub.anim)
        assertEquals(TwinPropId.SLEEP_CAP, sleepScrub.prop)
        assertEquals(tokens.lineBedtime, sleepScrub.rimColor)

        val sleepModeRest = resolveTwinLiveVisualState(
            snapshot = baseSnap.copy(inSleepWindow = true),
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.SLEEP_LOAF, sleepModeRest.anim)
        assertEquals(TwinPropId.SLEEP_CAP, sleepModeRest.prop)
        assertEquals(tokens.lineBedtime, sleepModeRest.rimColor)

        // Split sleep stages [0.0..0.05] & [0.75..1.0] must NOT trigger sleep during daytime gap [0.40]
        val splitStageSeries = PkFieldBuilder.buildDayWindowSeries(
            windowStartEpochSec = windowStart,
            doses = emptyList(),
            tokens = tokens,
            sleepArc = PkFieldSleepArc(
                startFraction = 0.0f,
                endFraction = 1.0f,
                stages = listOf(
                    Triple(0.0f, 0.05f, tokens.stageLight),
                    Triple(0.75f, 1.0f, tokens.stageDeep),
                ),
            ),
        )
        val daytimeGapScrub = resolveTwinLiveVisualState(
            snapshot = baseSnap,
            fieldSeries = splitStageSeries,
            fieldFocus = FieldFocusState(active = true, xFraction = 0.40f, strength = 1f),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.IDLE_PERCH, daytimeGapScrub.anim)
        assertEquals(tokens.signalNeutralSilver, daytimeGapScrub.rimColor)
        val deepStageScrub = resolveTwinLiveVisualState(
            snapshot = baseSnap,
            fieldSeries = splitStageSeries,
            fieldFocus = FieldFocusState(active = true, xFraction = 0.85f, strength = 1f),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.SLEEP_LOAF, deepStageScrub.anim)
        assertEquals(tokens.lineBedtime, deepStageScrub.rimColor)

        // 4. Scrubbing meals -> Warm Ochre + POST_MEAL_PECK_GULP + SOURDOUGH_LOAF
        val mealMilestone = PkFieldMilestone(
            id = "meal_1",
            kind = PkMilestoneKind.MEAL,
            epochSec = windowStart + 6 * 3_600L,
            xFraction = 0.25f,
            label = "meal",
        )
        val mealScrub = resolveTwinLiveVisualState(
            snapshot = baseSnap,
            fieldSeries = sleepSeries,
            fieldFocus = FieldFocusState(
                active = true,
                xFraction = 0.25f,
                strength = 1f,
                snappedMilestone = mealMilestone,
            ),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.POST_MEAL_PECK_GULP, mealScrub.anim)
        assertEquals(TwinPropId.SOURDOUGH_LOAF, mealScrub.prop)
        assertEquals(tokens.signalFoodWarm, mealScrub.rimColor)

        // 5. Z4/Z5 or strain sprint active -> Strain/Burn tint + Z4_Z5_SPRINT + workout prop
        val sprintState = resolveTwinLiveVisualState(
            snapshot = baseSnap.copy(
                z4ThresholdBpm = 152,
                activeWorkoutZone = 4,
                activeWorkoutModality = TwinModality.RUNNING,
                liveBpm = 166,
            ),
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.Z4_Z5_SPRINT, sprintState.anim)
        assertEquals(TwinPropId.CARBON_RUNNING_SHOES, sprintState.prop)
        assertEquals(tokens.signalBurnCool, sprintState.rimColor)

        val strengthSprint = resolveTwinLiveVisualState(
            snapshot = baseSnap.copy(
                z4ThresholdBpm = 152,
                activeWorkoutZone = 5,
                activeWorkoutModality = TwinModality.STRENGTH,
            ),
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.Z4_Z5_SPRINT, strengthSprint.anim)
        assertEquals(TwinPropId.TINY_KETTLEBELL, strengthSprint.prop)
        assertEquals(tokens.signalBurnCool, strengthSprint.rimColor)

        // Without a zone limit there is no sprint, whatever the target zone or the heart rate.
        val noZones = resolveTwinLiveVisualState(
            snapshot = baseSnap.copy(z4ThresholdBpm = null, activeWorkoutZone = 5, liveBpm = 200),
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertTrue(noZones.anim != CoreLoopId.Z4_Z5_SPRINT)

        // 6. Peptide / nootropic compound active or focused -> GooseCompoundColors.forCompound(...) + LAB_GOGGLES
        val theanineDose = PkDoseInput(
            id = "d-theanine",
            compoundId = ClinicalCatalog.L_THEANINE.id,
            quantity = DoseQuantity(200.0, DoseUnit.MG),
            takenAtEpochSec = windowStart + 4 * 3_600L,
        )
        val peptideSeries = PkFieldBuilder.buildDayWindowSeries(
            windowStartEpochSec = windowStart,
            doses = listOf(theanineDose),
            tokens = tokens,
        )
        val theanineFocus = resolveTwinLiveVisualState(
            snapshot = baseSnap,
            fieldSeries = peptideSeries,
            fieldFocus = FieldFocusState(active = true, xFraction = 0.20f, strength = 1f),
            tokens = tokens,
        )
        assertEquals(TwinPropId.LAB_GOGGLES, theanineFocus.prop)
        assertEquals(GooseCompoundColors.forCompound(ClinicalCatalog.L_THEANINE.id, tokens), theanineFocus.rimColor)

        val trialActive = resolveTwinLiveVisualState(
            snapshot = baseSnap.copy(
                activeTrial = TwinTrialContext(
                    trialId = "T-12",
                    compoundName = ClinicalCatalog.TIRZEPATIDE_SC.id,
                    state = ProtocolState.ACTIVE_STACK,
                    activeDayNumber = 4,
                ),
            ),
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertEquals(TwinPropId.LAB_GOGGLES, trialActive.prop)
        assertEquals(GooseCompoundColors.forCompound(ClinicalCatalog.TIRZEPATIDE_SC.id, tokens), trialActive.rimColor)
    }

    @Test
    fun dilatedAlphaSilhouetteComputesCrispFourNeighborOutlineInIntegerSpriteSpace() {
        val opaque = -1
        // 3x3 source with a single opaque pixel in the center (1, 1)
        val src = intArrayOf(
            0, 0, 0,
            0, opaque, 0,
            0, 0, 0,
        )
        val out = dilateAlphaMask4Neighbor(src, width = 3, height = 3, rimPixelArgb = opaque)
        assertEquals(25, out.size) // 5x5 dilated mask
        val expected = intArrayOf(
            0, 0, 0, 0, 0,
            0, 0, opaque, 0, 0,
            0, opaque, opaque, opaque, 0,
            0, 0, opaque, 0, 0,
            0, 0, 0, 0, 0,
        )
        assertTrue("Expected crisp 4-neighbor dilated cross without diagonal fill", expected.contentEquals(out))
    }

    @Test
    fun apertureOuterBounds168dpAndCentered96dpHitTargetLeaveOuterRimUnblocked() {
        val snap = calmMorningSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        var honkCount by mutableIntStateOf(0)
        var openPondCount by mutableIntStateOf(0)

        compose.setContent {
            GooseTheme {
                Box(Modifier.size(TWIN_DIAL_OUTER_DP.dp)) {
                    GooseTwinDialAperture(
                        plan = plan,
                        kicker = "",
                        valueText = "",
                        compactTierText = "",
                        monoLeica1Bit = false,
                        honkSeq = honkCount,
                        honkBurstActive = false,
                        listState = rememberLazyListState(),
                        onHonkTap = { honkCount++ },
                        onScoreTap = {},
                        onOpenPond = { openPondCount++ },
                    )
                }
            }
        }
        compose.waitForIdle()

        val outerBounds = compose.onNode(hasContentDescription("Silly Goose", substring = true), useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        assertEquals(168f, (outerBounds.right - outerBounds.left).value, 0.5f)
        assertEquals(168f, (outerBounds.bottom - outerBounds.top).value, 0.5f)

        val hitBounds = compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        assertEquals(96f, (hitBounds.right - hitBounds.left).value, 0.5f)
        assertEquals(96f, (hitBounds.bottom - hitBounds.top).value, 0.5f)
        assertTrue((hitBounds.right - hitBounds.left).value >= 48f)
        assertEquals(outerBounds.left.value + 36f, hitBounds.left.value, 0.5f)
        assertEquals(outerBounds.top.value + 36f, hitBounds.top.value, 0.5f)

        // Touch on the outer 168dp margin outside the centered 96dp sprite must NOT trigger honk
        compose.onNodeWithTag(TWIN_APERTURE_OUTER_TAG, useUnmergedTree = true)
            .performTouchInput { click(Offset(4f, 4f)) }
        compose.waitForIdle()
        assertEquals("Outer rim touch must pass through unblocked", 0, honkCount)

        // Tap inside centered 96dp sprite triggers honk
        compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true)
            .performTouchInput { click() }
        compose.waitForIdle()
        assertEquals(1, honkCount)

        // Long-press inside centered 96dp sprite opens Pocket Pond
        compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true)
            .performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals(1, openPondCount)
    }

    @Test
    fun tapShowsCleanUnpilledHonkPocketPondWhisperAndAutoDismissesAfter1600ms() {
        val snap = calmMorningSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        var honkCount by mutableIntStateOf(0)
        var forceWhisper by mutableStateOf(false)

        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                GooseTheme {
                    Box(Modifier.size(TWIN_DIAL_OUTER_DP.dp)) {
                        GooseTwinDialAperture(
                            plan = plan,
                            kicker = "",
                            valueText = "",
                            compactTierText = "",
                            monoLeica1Bit = false,
                            honkSeq = honkCount,
                            honkBurstActive = false,
                            listState = rememberLazyListState(),
                            onHonkTap = { honkCount++ },
                            onScoreTap = {},
                            showHonkWhisper = forceWhisper,
                        )
                    }
                }
            }
            compose.mainClock.advanceTimeBy(100L)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText(HONK_WHISPER_TEXT).assertDoesNotExist()

            compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true)
                .performTouchInput { click() }
            compose.mainClock.advanceTimeBy(100L)
            compose.mainClock.advanceTimeByFrame()
            assertEquals(1, honkCount)
            compose.onNodeWithText(HONK_WHISPER_TEXT).assertExists()

            // Advance past 1.6s auto-dismiss window
            compose.mainClock.advanceTimeBy(HONK_WHISPER_DURATION_MS + 100L)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText(HONK_WHISPER_TEXT).assertDoesNotExist()

            // Explicit showHonkWhisper=true renders whisper deterministically with zero pill chrome
            compose.runOnUiThread {
                Snapshot.withMutableSnapshot { forceWhisper = true }
            }
            compose.mainClock.advanceTimeByFrame()
            val whisperNode = compose.onNodeWithText(HONK_WHISPER_TEXT).fetchSemanticsNode()
            val role = whisperNode.config.getOrNull(SemanticsProperties.Role)
            assertNull("Whisper must remain unpilled non-button text", role)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reducedMotionSnapsRimColorAndFreezesTicker() {
        val snap = calmMorningSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        assertTrue(GooseMotion.specOrSnap(reducedMotion = true, spec = tween<Float>(400)) is SnapSpec<*>)
        assertFalse(
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = true,
                isScrolling = false,
                reducedMotion = true,
                loop = CoreLoopId.BATEMAN_WIRED_EYE,
                honkFramesLeft = 4,
            ),
        )
        assertEquals(120, HONK_SONAR_REDUCED_DURATION_MS)

        var rim by mutableStateOf(GooseDarkTokens.signalNeutralSilver)
        var honks by mutableIntStateOf(0)
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                Box(Modifier.size(TWIN_DIAL_OUTER_DP.dp)) {
                    GooseTwinDialAperture(
                        plan = plan,
                        kicker = "",
                        valueText = "",
                        compactTierText = "",
                        monoLeica1Bit = false,
                        honkSeq = honks,
                        honkBurstActive = false,
                        listState = rememberLazyListState(),
                        onHonkTap = { honks++ },
                        onScoreTap = {},
                        rimColor = rim,
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.runOnUiThread {
            rim = GooseDarkTokens.compoundPalette[1]
            honks = 1
        }
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Silly Goose", substring = true), useUnmergedTree = true)
            .assertExists()
    }

    @Test
    fun thePondBehindTheGooseStandsRoundTheMiddleOfTheDial() {
        val dp = 3.5f
        val square = androidx.compose.ui.geometry.Size(168f * dp, 168f * dp)
        val (picture, seen) = dialPond(square, toMiddle = 57f * dp, dp = dp)
        val middle = square.height / 2f + 57f * dp
        assertEquals("twice its size in the atlas", 192f * dp, picture.width, 0.01f)
        assertEquals(picture.width, picture.height, 0.01f)
        assertEquals(square.width / 2f, picture.center.x, 0.01f)
        assertEquals("36 above the middle of the dial", middle - 36f * dp, picture.center.y, 0.01f)
        assertEquals(105f * 2 * dp, seen.width, 0.01f)
        assertEquals(middle, seen.center.y, 0.01f)
    }

    @Test
    fun highDailyStrainAloneNeverActivatesSprintWithoutLiveZone4Evidence() {
        // NEW-A1: a 3:17 AM disconnected strap with a hard day behind it is not sprinting.
        val tokens = GooseDarkTokens
        val nightSnap = calmMorningSnapshot().copy(
            localMinuteOfDay = 3 * 60 + 17,
            dayStrain = 18.0,
            liveBpm = null,
            activeWorkoutZone = null,
        )
        val liveVisual = resolveTwinLiveVisualState(
            snapshot = nightSnap,
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertTrue(liveVisual.anim != CoreLoopId.Z4_Z5_SPRINT)
        val basePlan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), nightSnap).plan
        assertTrue(basePlan.state != TwinStateId.Z4_Z5_SPRINT)
        assertTrue(applyLiveVisualToPlan(basePlan, liveVisual, honkBurstActive = false).state != TwinStateId.Z4_Z5_SPRINT)
    }

    @Test
    fun activeZone4WorkoutActivatesSprintVisualAndSpeedLinesAura() {
        val tokens = GooseDarkTokens
        val highStrainSnap = calmMorningSnapshot().copy(
            z4ThresholdBpm = 152,
            activeWorkoutZone = 4,
            verifiedTodayModalities = setOf(TwinModality.RUNNING),
        )
        val liveVisual = resolveTwinLiveVisualState(
            snapshot = highStrainSnap,
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = tokens,
        )
        assertEquals(CoreLoopId.Z4_Z5_SPRINT, liveVisual.anim)
        assertEquals(TwinPropId.CARBON_RUNNING_SHOES, liveVisual.prop)
        assertEquals(tokens.signalBurnCool, liveVisual.rimColor)

        val basePlan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), highStrainSnap).plan
        val planWithoutAura = basePlan.copy(sockets = basePlan.sockets - SocketSlot.AURA)
        val appliedPlan = applyLiveVisualToPlan(planWithoutAura, liveVisual, honkBurstActive = false)
        assertEquals(TwinStateId.Z4_Z5_SPRINT, appliedPlan.state)
        assertEquals(TwinPropId.SPEED_LINES_AURA, appliedPlan.sockets[SocketSlot.AURA])

        val planWithCoachAura = basePlan.copy(sockets = mapOf(SocketSlot.AURA to TwinPropId.COACH_PEEK_BUBBLE))
        val preservedAuraPlan = applyLiveVisualToPlan(planWithCoachAura, liveVisual, honkBurstActive = false)
        assertEquals(TwinPropId.COACH_PEEK_BUBBLE, preservedAuraPlan.sockets[SocketSlot.AURA])
    }

    @Test
    fun chestAndBeakPropsClearGooseBodyAndSleepingEyeAt1xAnd2x() {
        // 1. MOKA_ESPRESSO_POT (opaque x=4..12) on BATEMAN_WIRED_EYE (body x=8..30): x >= 32 > 30
        val wiredWord = GooseTwinAtlasLut.socketWord(TwinBaseAnim.BATEMAN_WIRED_EYE, 0)
        val potPos = resolvePropLogicalOffset(TwinProp.MOKA_ESPRESSO_POT, wiredWord)
        val potOpaqueLeft = potPos.x + 4
        val potOpaqueRight = potPos.x + 12
        assertTrue("Moka pot left ($potOpaqueLeft) must clear goose body (30)", potOpaqueLeft > 30)
        assertTrue("Moka pot right ($potOpaqueRight) must stay inside grounded slot", potOpaqueRight <= 44)
        assertEquals(GooseTwinAtlasLut.socketY(wiredWord, TwinSocket.FEET) - 15, potPos.y)

        // 2. SOURDOUGH_LOAF (opaque x=3..13) on POST_MEAL_PECK_GULP (pecking beak maxX=33 in f1): x >= 34 > 32/33
        for (frame in 0 until 4) {
            val mealWord = GooseTwinAtlasLut.socketWord(TwinBaseAnim.POST_MEAL_PECK_GULP, frame)
            val loafPos = resolvePropLogicalOffset(TwinProp.SOURDOUGH_LOAF, mealWord)
            val loafOpaqueLeft = loafPos.x + 3
            val beakX = GooseTwinAtlasLut.socketX(mealWord, TwinSocket.BEAK)
            assertTrue("Sourdough loaf left ($loafOpaqueLeft) must clear pecking beak ($beakX) on f$frame", loafOpaqueLeft > beakX)

            val bolusPos = resolvePropLogicalOffset(TwinProp.BREAD_BOLUS, mealWord)
            val bolusOpaqueLeft = bolusPos.x + 3
            assertTrue("Bread bolus opaque left ($bolusOpaqueLeft) must sit forward of beak ($beakX)", bolusOpaqueLeft > beakX)
        }

        // 3. TINY_KETTLEBELL (opaque x=8..16) & MICRO_BARBELL (opaque x=2..21) clear tail (x >= 8)
        for (anim in listOf(TwinBaseAnim.IDLE_PERCH, TwinBaseAnim.Z4_Z5_SPRINT)) {
            val word = GooseTwinAtlasLut.socketWord(anim, 0)
            val kbPos = resolvePropLogicalOffset(TwinProp.TINY_KETTLEBELL, word)
            assertEquals(-10, kbPos.x)
            assertTrue("Kettlebell opaque right (${kbPos.x + 16}) must clear tail (8) on $anim", kbPos.x + 16 < 8)

            val bbPos = resolvePropLogicalOffset(TwinProp.MICRO_BARBELL, word)
            assertEquals(-16, bbPos.x)
            assertTrue("Barbell opaque right (${bbPos.x + 21}) must clear tail (8) on $anim", bbPos.x + 21 < 8)
        }

        // 4. SLEEP_CAP nudges dy = -2 on SLEEP_LOAF so closed eye (y=17..18) stays 100% uncovered
        val sleepWord = GooseTwinAtlasLut.socketWord(TwinBaseAnim.SLEEP_LOAF, 0)
        val capPos = resolvePropLogicalOffset(TwinProp.SLEEP_CAP, sleepWord)
        val capOpaqueBottom = capPos.y + 14
        assertTrue("SLEEP_CAP bottom ($capOpaqueBottom) must stay strictly above closed eye (y=17..18)", capOpaqueBottom < 17)

        // 5. At 1.0x (168px) and 2.0x (336px) integer scaling, all grounded props fit inside porthole bounds
        for (density in listOf(1.0f, 2.0f)) {
            val dstSide = (TWIN_PORTHOLE_DIAMETER_DP * density).roundToInt()
            val texelPx = (dstSide / MONOLITH_LOGICAL_SPAN_PX).coerceAtLeast(1)
            val charSidePx = GooseTwinAtlasLut.CHAR_CELL_PX * texelPx
            val originX = (dstSide - charSidePx) / 2
            val originY = (dstSide - charSidePx) / 2
            val checks = listOf(
                Triple(TwinProp.MOKA_ESPRESSO_POT, potPos, 16),
                Triple(TwinProp.TINY_KETTLEBELL, resolvePropLogicalOffset(TwinProp.TINY_KETTLEBELL, wiredWord), 24),
                Triple(TwinProp.MICRO_BARBELL, resolvePropLogicalOffset(TwinProp.MICRO_BARBELL, wiredWord), 24),
                Triple(TwinProp.SOURDOUGH_LOAF, resolvePropLogicalOffset(TwinProp.SOURDOUGH_LOAF, GooseTwinAtlasLut.socketWord(TwinBaseAnim.POST_MEAL_PECK_GULP, 0)), 16),
            )
            for ((prop, pos, sz) in checks) {
                val pxLeft = originX + pos.x * texelPx
                val pxTop = originY + pos.y * texelPx
                val pxRight = pxLeft + sz * texelPx
                val pxBottom = pxTop + sz * texelPx
                assertTrue("$prop at ${density}x left=$pxLeft >= 0", pxLeft >= 0)
                assertTrue("$prop at ${density}x top=$pxTop >= 0", pxTop >= 0)
                assertTrue("$prop at ${density}x right=$pxRight <= $dstSide", pxRight <= dstSide)
                assertTrue("$prop at ${density}x bottom=$pxBottom <= $dstSide", pxBottom <= dstSide)
            }
        }
    }

    @Test
    fun resolveTwinFocusGazeAndDeadpanComboWhisperAreBoundedAndHonest() {
        val tokens = GooseDarkTokens
        val baseSnap = calmMorningSnapshot().copy(
            hrvRmssdMs = 74.0,
            dayStrain = 11.4,
            sleepMinutes = 415.0,
        )
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), baseSnap).plan

        // At rest the twin looks straight ahead: nothing but a real scrub moves its gaze.
        assertEquals(IntOffset.Zero, resolveTwinFocusGaze(FieldFocusState(), null))

        val leftGaze = resolveTwinFocusGaze(FieldFocusState(active = true, xFraction = 0.05f), null)
        val rightGaze = resolveTwinFocusGaze(FieldFocusState(active = true, xFraction = 0.95f), null)
        assertEquals(-2, leftGaze.x)
        assertEquals(2, rightGaze.x)
        assertTrue(leftGaze.y in -1..1 && rightGaze.y in -1..1)

        val mealGaze = resolveTwinFocusGaze(
            FieldFocusState(
                active = true,
                xFraction = 0.5f,
                snappedMilestone = PkFieldMilestone("m", PkMilestoneKind.MEAL, 0L, 0.5f, "Meal"),
            ),
        )
        assertEquals(1, mealGaze.y)

        // Combo tracker: <= 900ms between consecutive taps triggers on 3rd tap and resets; > 900ms resets
        val tracker = longArrayOf(-1L, 0L)
        assertFalse(recordComboTapAndCheckTrigger(tracker, 1_000L))
        assertFalse(recordComboTapAndCheckTrigger(tracker, 1_900L))
        assertTrue(recordComboTapAndCheckTrigger(tracker, 2_800L))
        // Reset cleanly after firing
        assertFalse(recordComboTapAndCheckTrigger(tracker, 2_900L))
        // Gap > 900ms expires count
        assertFalse(recordComboTapAndCheckTrigger(tracker, 3_801L))
        assertEquals(1L, tracker[1])

        // Deadpan whisper grounded strictly in real state (zero fake coaching, zero invented numbers)
        val scoredWhisper = compileDeadpanComboWhisper(baseSnap, plan)
        assertTrue("Expected real recovery/HRV metrics in whisper, got: $scoredWhisper", scoredWhisper.contains("78%") && scoredWhisper.contains("74 ms"))
        val nullMetricSnap = baseSnap.copy(chargePct = null, hrvRmssdMs = null, restingHrBpm = null, dayStrain = null)
        val honestEmptyWhisper = compileDeadpanComboWhisper(nullMetricSnap, plan)
        assertFalse("Must not invent numbers when metrics are null: $honestEmptyWhisper", Regex("""\d""").containsMatchIn(honestEmptyWhisper))
        val caffWhisper = compileDeadpanComboWhisper(
            baseSnap.copy(caffeineActiveNowMg = 110.0),
            plan.copy(state = TwinStateId.BATEMAN_WIRED_EYE),
        )
        assertTrue("the whisper reports the measured caffeine, not a simulated one: $caffWhisper",
            caffWhisper.contains("110 mg"))
        for (sample in listOf(scoredWhisper, honestEmptyWhisper, caffWhisper)) {
            for (banned in listOf("tap to", "CHARGE", "Charge", "PK", "Bateman", "Body Load", "Effort")) {
                assertFalse("Whisper must avoid banned term '$banned': $sample", sample.contains(banned))
            }
        }
        assertTrue(tokens.signalNeutralSilver != tokens.compoundPalette[1])
    }

    @Test
    fun threeTapComboAndHorizontalPetRubAndOuterRimPassThrough() {
        val snap = calmMorningSnapshot().copy(hrvRmssdMs = 76.0)
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        var honkCount by mutableIntStateOf(0)
        var comboCount by mutableIntStateOf(0)
        var petCount by mutableIntStateOf(0)
        var openPondCount by mutableIntStateOf(0)
        var comboText by mutableStateOf<String?>(null)

        RuntimeEnvironment.setFontScale(1.3f)
        try {
            compose.mainClock.autoAdvance = false
            compose.setContent {
                GooseTheme {
                    Box(Modifier.size(TWIN_DIAL_OUTER_DP.dp)) {
                        GooseTwinDialAperture(
                            plan = plan,
                            kicker = "",
                            valueText = "",
                            compactTierText = "",
                            monoLeica1Bit = false,
                            honkSeq = honkCount,
                            honkBurstActive = false,
                            listState = rememberLazyListState(),
                            onHonkTap = { honkCount++ },
                            onScoreTap = {},
                            onOpenPond = { openPondCount++ },
                            gazeOffset = IntOffset(1, 0),
                            onPetRub = {
                                petCount++
                            },
                            onComboTap = {
                                comboCount++
                                comboText = compileDeadpanComboWhisper(snap, plan)
                            },
                            comboWhisperText = comboText,
                        )
                    }
                }
            }
            compose.mainClock.advanceTimeBy(50L)
            compose.mainClock.advanceTimeByFrame()

            // Outer 168dp rim drag & click must leave all sprite gesture counters untouched
            compose.onNodeWithTag(TWIN_APERTURE_OUTER_TAG, useUnmergedTree = true)
                .performTouchInput {
                    swipeRight(startX = 2f, endX = 24f, durationMillis = 100L)
                    click(Offset(4f, 4f))
                }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(0, honkCount)
            assertEquals(0, petCount)
            assertEquals(0, comboCount)
            assertEquals(0, openPondCount)

            // Horizontal pet/rub inside 96dp triggers onPetRub without triggering honk or openPond
            compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true)
                .performTouchInput { swipeRight(startX = 20f, endX = 80f, durationMillis = 120L) }
            compose.mainClock.advanceTimeBy(50L)
            compose.mainClock.advanceTimeByFrame()
            assertEquals(1, petCount)
            assertEquals(0, honkCount)
            assertEquals(0, openPondCount)

            // Delayed 2 taps (> 900ms apart) must NOT fire combo
            compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput { click() }
            compose.mainClock.advanceTimeBy(950L)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput { click() }
            compose.mainClock.advanceTimeBy(50L)
            compose.mainClock.advanceTimeByFrame()
            assertEquals(0, comboCount)

            // Wait past expiry then execute 3 rapid taps <= 900ms apart
            compose.mainClock.advanceTimeBy(1_700L)
            compose.mainClock.advanceTimeByFrame()
            val beforeComboHonks = honkCount
            compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput { click() }
            compose.mainClock.advanceTimeBy(200L)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput { click() }
            compose.mainClock.advanceTimeBy(200L)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput { click() }
            compose.mainClock.advanceTimeBy(50L)
            compose.mainClock.advanceTimeByFrame()

            assertEquals("Single taps before 3rd must fire without 300ms delay", beforeComboHonks + 2, honkCount)
            assertEquals(1, comboCount)
            val expectedWhisper = compileDeadpanComboWhisper(snap, plan)
            val whisperNode = compose.onNodeWithText(expectedWhisper).fetchSemanticsNode()
            assertNull("Combo whisper must remain unpilled", whisperNode.config.getOrNull(SemanticsProperties.Role))
            val layouts = mutableListOf<TextLayoutResult>()
            whisperNode.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            val layout = layouts.firstOrNull()
            if (layout != null) {
                assertFalse("Combo whisper must not overflow at 1.3x font scale", layout.didOverflowHeight)
                for (line in 0 until layout.lineCount) {
                    assertFalse("Combo whisper must not ellipsize at 1.3x", layout.isLineEllipsized(line))
                }
                assertTrue(layout.layoutInput.style.fontSize.value >= GooseType.Coordinate.fontSize.value)
            }

            // Advance past 1.8s deadpan whisper auto-fade window
            compose.mainClock.advanceTimeBy(COMBO_WHISPER_DURATION_MS + 100L)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText(expectedWhisper).assertDoesNotExist()

            // Long-press inside 96dp still opens Pocket Pond cleanly with unified awaitEachGesture
            compose.mainClock.autoAdvance = true
            compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput { longClick() }
            compose.waitForIdle()
            assertEquals(1, openPondCount)
        } finally {
            compose.mainClock.autoAdvance = true
            RuntimeEnvironment.setFontScale(1.0f)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun livingIdleTicksAt1600msAndReducedMotionCompletelyFreezes() = runTest {
        val idleLifeTick = mutableIntStateOf(0)
        val job = launch { runIdleLifePulseLoop(idleLifeTick) }
        advanceTimeBy(IDLE_LIFE_TICK_MS - 50L)
        runCurrent()
        assertEquals(0, idleLifeTick.intValue)
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(1, idleLifeTick.intValue)
        advanceTimeBy(IDLE_LIFE_TICK_MS * 3L)
        runCurrent()
        assertEquals(4, idleLifeTick.intValue)
        job.cancel()

        assertFalse(
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = true,
                isScrolling = false,
                reducedMotion = true,
                loop = CoreLoopId.IDLE_PERCH,
                honkFramesLeft = 0,
            ),
        )
    }
}
