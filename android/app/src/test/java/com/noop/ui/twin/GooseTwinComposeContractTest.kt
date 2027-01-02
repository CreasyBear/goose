package com.noop.ui.twin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.NoopApplication
import com.noop.biohack.ConfounderType
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.ProtocolState
import com.noop.biohack.evaluateActiveCaffeineNowMg
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GooseQuipCompiler
import com.noop.biohack.twin.GooseTwinAtlasLut
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PiezoCueId
import com.noop.biohack.twin.TwinBaseAnim
import com.noop.biohack.twin.TwinBackdropId
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinProp
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinSignalRole
import com.noop.biohack.twin.TwinSocket
import com.noop.biohack.twin.TwinStateId
import com.noop.biohack.twin.TwinWearStatus
import com.noop.core.CoreRead
import com.noop.domain.DatasetKey
import com.noop.domain.RecoveryTier
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.ui.AppViewModel
import com.noop.ui.ChargeConfidenceLevel
import com.noop.ui.RecoveryUiState
import com.noop.ui.UnscoredRecoveryReason
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkMilestoneKind
import com.noop.ui.today.GooseTodaySnapshot
import java.time.LocalDate
import kotlin.math.abs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Contract & regression guard for `GooseTwinDialAperture`, `GooseSymbioteCoachSlab`,
 * `GooseTwinTodayHost`, and `NoopPrefs` twin flags.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class GooseTwinComposeContractTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        NoopPrefs.of(ctx()).edit().clear().commit()
    }

    private fun createAppViewModel(store: ViewModelStore, app: NoopApplication): AppViewModel =
        ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]

    private fun renderViewToBitmap(view: View): Bitmap {
        val w = view.width.coerceAtLeast(196)
        val h = view.height.coerceAtLeast(196)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        return bmp
    }

    private fun matchesArgb(pixel: Int, target: Color, tolerance: Int = 12): Boolean {
        val tr = (target.red * 255f).toInt()
        val tg = (target.green * 255f).toInt()
        val tb = (target.blue * 255f).toInt()
        return abs(android.graphics.Color.red(pixel) - tr) <= tolerance &&
            abs(android.graphics.Color.green(pixel) - tg) <= tolerance &&
            abs(android.graphics.Color.blue(pixel) - tb) <= tolerance
    }

    private fun applyColorMatrix(matrix: ColorMatrix, r: Float, g: Float, b: Float, a: Float): FloatArray {
        val m = matrix.values
        return floatArrayOf(
            m[0] * r + m[1] * g + m[2] * b + m[3] * a + m[4] / 255f,
            m[5] * r + m[6] * g + m[7] * b + m[8] * a + m[9] / 255f,
            m[10] * r + m[11] * g + m[12] * b + m[13] * a + m[14] / 255f,
            m[15] * r + m[16] * g + m[17] * b + m[18] * a + m[19] / 255f,
        )
    }

    private fun assertColorApprox(expected: Color, actual: FloatArray, label: String) {
        assertEquals("$label R", expected.red, actual[0], 1e-4f)
        assertEquals("$label G", expected.green, actual[1], 1e-4f)
        assertEquals("$label B", expected.blue, actual[2], 1e-4f)
        assertEquals("$label A", expected.alpha, actual[3], 1e-4f)
    }

    @Test
    fun noopPrefsTwinFlagsDefaultCalmAndToggleReactively() = runBlocking {
        val c = ctx()
        assertEquals("noop.gooseTwinEnabled", NoopPrefs.KEY_GOOSE_TWIN_ENABLED)
        assertEquals("noop.gooseTwinSoundEnabled", NoopPrefs.KEY_GOOSE_TWIN_SOUND_ENABLED)
        assertEquals("noop.gooseTwinMono1Bit", NoopPrefs.KEY_GOOSE_TWIN_MONO_1BIT)

        assertTrue("Digital Twin (the goose) must default ON on fresh install", NoopPrefs.gooseTwinEnabled(c))
        assertTrue(NoopPrefs.gooseTwinEnabledFlow(c).first())
        assertTrue("Piezo sound preference defaults ON (auto-muted in silent/vibrate)", NoopPrefs.gooseTwinSoundEnabled(c))
        assertTrue(NoopPrefs.gooseTwinSoundEnabledFlow(c).first())
        assertFalse("1-Bit Leica Mono defaults OFF", NoopPrefs.gooseTwinMono1Bit(c))
        assertFalse(NoopPrefs.gooseTwinMono1BitFlow(c).first())

        NoopPrefs.setGooseTwinEnabled(c, false)
        assertFalse("the one off switch still turns the goose off", NoopPrefs.gooseTwinEnabled(c))
        assertFalse(NoopPrefs.gooseTwinEnabledFlow(c).first())
        NoopPrefs.setGooseTwinEnabled(c, true)
        NoopPrefs.setGooseTwinSoundEnabled(c, false)
        NoopPrefs.setGooseTwinMono1Bit(c, true)

        assertTrue(NoopPrefs.gooseTwinEnabled(c))
        assertTrue(NoopPrefs.gooseTwinEnabledFlow(c).first())
        assertFalse(NoopPrefs.gooseTwinSoundEnabled(c))
        assertFalse(NoopPrefs.gooseTwinSoundEnabledFlow(c).first())
        assertTrue(NoopPrefs.gooseTwinMono1Bit(c))
        assertTrue(NoopPrefs.gooseTwinMono1BitFlow(c).first())
    }

    @Test
    fun orthonormalBasisColorMatrixMapsAllFourRegistersAndEnforces1BitMonoMode() {
        val tokens = GooseDarkTokens
        val matrix2bpp = buildOrthonormalBasisColorMatrix(
            rChannel = tokens.surfaceInstrument,
            gChannel = tokens.contentPrimary,
            bChannel = tokens.signalWarning,
        )
        // 0b00 Transparent -> (0, 0, 0, 0)
        assertColorApprox(Color.Transparent, applyColorMatrix(matrix2bpp, 0f, 0f, 0f, 0f), "0b00 clear")
        // 0b01 R basis -> surfaceInstrument
        assertColorApprox(tokens.surfaceInstrument, applyColorMatrix(matrix2bpp, 1f, 0f, 0f, 1f), "0b01 shadow")
        // 0b10 G basis -> contentPrimary (Bone50)
        assertColorApprox(tokens.contentPrimary, applyColorMatrix(matrix2bpp, 0f, 1f, 0f, 1f), "0b10 bone")
        // 0b11 B basis -> signalWarning (Copper500)
        assertColorApprox(tokens.signalWarning, applyColorMatrix(matrix2bpp, 0f, 0f, 1f, 1f), "0b11 copper")

        // 1-Bit Leica Mono collapses all chromatic signal roles strictly to contentPrimary
        for (role in TwinSignalRole.entries) {
            assertEquals(
                "1-Bit Leica Mono must collapse $role to contentPrimary",
                tokens.contentPrimary,
                resolveTwinSignalColor(tokens, role, monoLeica1Bit = true),
            )
        }
        assertEquals(
            tokens.signalLabActive,
            resolveTwinSignalColor(tokens, TwinSignalRole.LAB_ACTIVE, monoLeica1Bit = false),
        )
    }

    @Test
    fun exhaustiveAtlasMappingsStayWithin480x336Bounds() {
        for (backdropId in TwinBackdropId.entries) {
            val b = toAtlasBackdrop(backdropId)
            val uv = GooseTwinAtlasLut.backdropUvRect(b)
            assertTrue(GooseTwinAtlasLut.uvX(uv) + GooseTwinAtlasLut.uvWidth(uv) <= GooseTwinAtlasLut.ATLAS_WIDTH)
            assertTrue(GooseTwinAtlasLut.uvY(uv) + GooseTwinAtlasLut.uvHeight(uv) <= GooseTwinAtlasLut.ATLAS_HEIGHT)
            assertNotNull(resolveAmbientFx(b))
        }
        for (loopId in CoreLoopId.entries) {
            val anim = toAtlasAnim(loopId)
            for (f in 0 until anim.frameCount) {
                val uv = GooseTwinAtlasLut.animUvRect(anim, f)
                assertTrue(GooseTwinAtlasLut.uvX(uv) + GooseTwinAtlasLut.uvWidth(uv) <= GooseTwinAtlasLut.ATLAS_WIDTH)
                assertTrue(GooseTwinAtlasLut.uvY(uv) + GooseTwinAtlasLut.uvHeight(uv) <= GooseTwinAtlasLut.ATLAS_HEIGHT)
            }
        }
        for (propId in TwinPropId.entries) {
            val prop = toAtlasProp(propId)
            val frames = GooseTwinAtlasLut.propFrameCount(prop)
            for (f in 0 until frames) {
                val uv = GooseTwinAtlasLut.propUvRect(prop, f)
                assertTrue(GooseTwinAtlasLut.uvX(uv) + GooseTwinAtlasLut.uvWidth(uv) <= GooseTwinAtlasLut.ATLAS_WIDTH)
                assertTrue(GooseTwinAtlasLut.uvY(uv) + GooseTwinAtlasLut.uvHeight(uv) <= GooseTwinAtlasLut.ATLAS_HEIGHT)
            }
        }
    }

    @Test
    fun fourGateHardwareTickerPausesOnBackgroundScrollOffscreenReducedMotionAndOffWrist() {
        // All 4 gates open -> runs
        assertTrue(
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = true,
                isScrolling = false,
                reducedMotion = false,
                loop = CoreLoopId.WADDLE,
                honkFramesLeft = 0,
            ),
        )
        // Gate 1: Lifecycle stopped (background / screen off) -> paused
        assertFalse(
            shouldRunTwinTicker(
                lifecycleStarted = false,
                isHeroVisible = true,
                isScrolling = false,
                reducedMotion = false,
                loop = CoreLoopId.Z4_Z5_SPRINT,
                honkFramesLeft = 4,
            ),
        )
        // Gate 2: LazyColumn scrolling -> paused (0.00ms scroll tax)
        assertFalse(
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = true,
                isScrolling = true,
                reducedMotion = false,
                loop = CoreLoopId.Z4_Z5_SPRINT,
                honkFramesLeft = 4,
            ),
        )
        // Gate 3: Hero scrolled out of viewport -> paused
        assertFalse(
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = false,
                isScrolling = false,
                reducedMotion = false,
                loop = CoreLoopId.WADDLE,
                honkFramesLeft = 0,
            ),
        )
        // Gate 4A: System reduced motion -> paused
        assertFalse(
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = true,
                isScrolling = false,
                reducedMotion = true,
                loop = CoreLoopId.WADDLE,
                honkFramesLeft = 6,
            ),
        )
        // Gate 4B: OFF_WRIST static signpost with no honk -> paused (0 fps)
        assertFalse(
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = true,
                isScrolling = false,
                reducedMotion = false,
                loop = CoreLoopId.OFF_WRIST_SIGNPOST,
                honkFramesLeft = 0,
            ),
        )
    }

    @Test
    fun idlePerchEnforces14SecondZeroFpsLatchAndOffWristExitsImmediately() = runTest {
        // OFF_WRIST exits immediately with 0 ticks
        val offTick = mutableIntStateOf(0)
        val offHonk = mutableIntStateOf(0)
        runApertureShutterLoop(CoreLoopId.OFF_WRIST_SIGNPOST, 0L, offTick, offHonk)
        assertEquals(0, offTick.intValue)

        // IDLE_PERCH stays strictly at 0 ticks for 13,900 ms, then emits micro-burst after 14,000 ms
        val idleTick = mutableIntStateOf(0)
        val idleHonk = mutableIntStateOf(0)
        val job = launch {
            runApertureShutterLoop(CoreLoopId.IDLE_PERCH, 0L, idleTick, idleHonk)
        }
        advanceTimeBy(13_900L)
        runCurrent()
        assertEquals("IDLE_PERCH must stay 0 fps during 14s stillness latch", 0, idleTick.intValue)

        advanceTimeBy(1_400L)
        runCurrent()
        assertEquals("IDLE_PERCH must emit 5 micro-burst frames after 14s latch", 5, idleTick.intValue)
        job.cancel()
    }

    @Test
    fun snapshotAssemblyConvertsStoredEffortToStrainScaleAndNeverSprintsAtNightWithoutLiveHr() {
        // NEW-A1: 3:17 AM, strap disconnected, stored effort 15.2 (= 3.2 strain of 21), scored 58%.
        val day = CoreRead.Day(
            day = "2026-12-07", charge = 58.0, effort = 15.2, rest = 94.0,
            sleepMinutes = 452.0, deepMinutes = null, remMinutes = null, lightMinutes = null,
            efficiency = null, restingHr = 54, hrv = 83.0, respRate = null, spo2 = null,
            skinTempDev = null, steps = null,
        )
        val scored = RecoveryUiState.Scored(
            score = 58.0,
            tier = RecoveryTier.Medium,
            confidence = ChargeConfidenceLevel.SOLID,
            baselineNights = 14,
            feverFlagged = false,
            skinTempDevC = null,
            temp = TemperatureUnit.CELSIUS,
        )
        val snap = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 7),
            matchedSnapshot = null,
            day = day,
            recoveryState = scored,
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = false,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 150,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 1_000L,
            wallEpochSec = 1_765_077_420L,
            localMinuteOfDay = 3 * 60 + 17,
        )
        assertEquals(3.192, snap.dayStrain!!, 1e-9)
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val visual = resolveTwinLiveVisualState(
            snapshot = snap,
            fieldSeries = null,
            fieldFocus = FieldFocusState(),
            tokens = GooseDarkTokens,
            plan = plan,
        )
        val applied = applyLiveVisualToPlan(plan, visual, honkBurstActive = false)
        assertTrue("Disconnected strap at 3:17 AM must not sprint", applied.state != TwinStateId.Z4_Z5_SPRINT)
        val quip = GooseQuipCompiler.compile(snap, applied)
        assertTrue("No fabricated bpm in '${quip.text}'", !quip.text.contains("150"))
    }

    @Test
    fun snapshotAssemblyConfounderPersistenceAndCoachHandoffArePureAndFailClosed() {
        val snap = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 1),
            matchedSnapshot = null,
            day = null,
            recoveryState = RecoveryUiState.Unscored(UnscoredRecoveryReason.OFF_WRIST),
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = false,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 152,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 1_000L,
            wallEpochSec = 1_764_590_400L,
            localMinuteOfDay = 9 * 60,
        )
        assertEquals(TwinWearStatus.OFF_WRIST, snap.wearStatus)
        val offStep = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap)
        assertEquals(TwinStateId.OFF_WRIST, offStep.plan.state)
        assertEquals("Off wrist", compactDialThroatLabel(RecoveryUiState.Unscored(UnscoredRecoveryReason.OFF_WRIST)))
        assertEquals(
            "Primed",
            compactDialThroatLabel(
                RecoveryUiState.Scored(
                    score = 86.0,
                    tier = RecoveryTier.High,
                    confidence = ChargeConfidenceLevel.SOLID,
                    baselineNights = 14,
                    feverFlagged = false,
                    skinTempDevC = null,
                    temp = TemperatureUnit.CELSIUS,
                ),
            ),
        )

        // 1-tap Flag Confounder writes idempotently to BiohackStore
        val store = InMemoryBiohackStore()
        assertTrue(persistTrialConfounderFlag(store, "2026-12-01", ConfounderType.LATE_MEAL))
        assertTrue(persistTrialConfounderFlag(store, "2026-12-01", ConfounderType.LATE_MEAL))
        assertEquals(setOf(ConfounderType.LATE_MEAL), store.metabolicLog("2026-12-01")?.confounders)
    }

    @Test
    fun h1_honkJumpSettlesBackToIdlePerchZeroFpsLatchAndNeverSpinsForever() = runTest {
        // Post-burst HONK_JUMP with 0 remaining frames must NOT keep ticker open
        assertFalse(
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = true,
                isScrolling = false,
                reducedMotion = false,
                loop = CoreLoopId.HONK_JUMP,
                honkFramesLeft = 0,
            ),
        )

        // runApertureShutterLoop executes exactly HONK_BURST_FRAMES (6) ticks then exits (0 spin!)
        val honkTick = mutableIntStateOf(0)
        val honkFrames = mutableIntStateOf(HONK_BURST_FRAMES)
        val job = launch {
            runApertureShutterLoop(CoreLoopId.HONK_JUMP, 125L, honkTick, honkFrames)
        }
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals("HONK_JUMP burst must exhaust to 0 remaining frames", 0, honkFrames.intValue)
        assertEquals("HONK_JUMP must emit exactly 6 ticks and exit rather than spinning forever", HONK_BURST_FRAMES, honkTick.intValue)
        assertTrue("Shutter coroutine must terminate cleanly after HONK_JUMP burst", job.isCompleted)

        // TwinMachineHolder transitions IDLE_PERCH -> HONK_JUMP on tap -> settles back to IDLE_PERCH (0 fps) after HONK_SETTLE_DELAY_MS
        val holder = TwinMachineHolder()
        val baseSnap = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 1),
            matchedSnapshot = null,
            day = null,
            recoveryState = RecoveryUiState.Scored(
                score = 55.0,
                tier = RecoveryTier.Medium,
                confidence = ChargeConfidenceLevel.SOLID,
                baselineNights = 14,
                feverFlagged = false,
                skinTempDevC = null,
                temp = TemperatureUnit.CELSIUS,
            ),
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = false,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 152,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 1_000L,
            wallEpochSec = 1_764_590_400L,
            localMinuteOfDay = 10 * 60,
        )
        val idleStep = holder.advance(baseSnap)
        assertEquals(CoreLoopId.IDLE_PERCH, idleStep.plan.loop)
        assertEquals(0L, idleStep.plan.framePeriodMs)

        val tapOutcome = evaluateHonkTapOutcome(
            holder = holder,
            baseSnapshot = baseSnap,
            nextImpulseId = 1L,
            monotonicElapsedMs = 1_500L,
            wallEpochSec = 1_764_590_401L,
            localMinuteOfDay = 10 * 60,
        )
        assertEquals(CoreLoopId.HONK_JUMP, tapOutcome.step.plan.loop)
        assertTrue(tapOutcome.step.plan.honkBurstActive)

        val settledSnap = tapOutcome.snapshot.copy(monotonicElapsedMs = 1_500L + HONK_SETTLE_DELAY_MS)
        val settledStep = holder.advance(settledSnap)
        assertEquals("Post-honk settle tick must return plan.loop to IDLE_PERCH", CoreLoopId.IDLE_PERCH, settledStep.plan.loop)
        assertFalse(settledStep.plan.honkBurstActive)
        assertEquals("Settled IDLE_PERCH must restore 0-fps stillness latch", 0L, settledStep.plan.framePeriodMs)
    }

    @Test
    fun h2_coachToggleRendersUnpilledOutsideApertureWithAccessibleTouchTarget() {
        val snap = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 7),
            matchedSnapshot = null,
            day = null,
            recoveryState = RecoveryUiState.Scored(
                score = 82.0,
                tier = RecoveryTier.High,
                confidence = ChargeConfidenceLevel.SOLID,
                baselineNights = 14,
                feverFlagged = false,
                skinTempDevC = null,
                temp = TemperatureUnit.CELSIUS,
            ),
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = true,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 152,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 1_000L,
            wallEpochSec = 1_765_098_000L,
            localMinuteOfDay = 9 * 60,
        )
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val listState = LazyListState()
        val coachClickMatcher = SemanticsMatcher("coach symbiote toggle") { node ->
            node.config.getOrNull(SemanticsActions.OnClick)?.label == "Toggle Coach Symbiote slab"
        }

        var coachEligible by mutableStateOf(true)
        var coachExpanded by mutableStateOf(false)
        var scoreTaps = 0
        var honkTaps = 0

        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalGooseReducedMotion provides true) {
                    Box(Modifier.width(360.dp), contentAlignment = Alignment.Center) {
                        Box(
                            modifier = Modifier.requiredSize(TWIN_DIAL_OUTER_DP.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            GooseTwinDialAperture(
                                plan = plan,
                                kicker = "RECOVERY",
                                valueText = "82%",
                                compactTierText = "Primed",
                                monoLeica1Bit = false,
                                honkSeq = 0,
                                honkBurstActive = false,
                                listState = listState,
                                onHonkTap = { honkTaps++ },
                                onScoreTap = { scoreTaps++ },
                            )
                            if (coachEligible) {
                                GooseTwinCoachBubblePill(
                                    expanded = coachExpanded,
                                    hasConfounderAlert = true,
                                    onClick = { coachExpanded = !coachExpanded },
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(
                                            top = TWIN_COACH_PILL_TOP_PADDING_DP.dp,
                                            end = TWIN_COACH_PILL_END_PADDING_DP.dp,
                                        ),
                                )
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        val apertureBounds = compose.onNodeWithTag(TWIN_APERTURE_OUTER_TAG).fetchSemanticsNode().boundsInRoot
        val spriteBounds = compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val coachNode = compose.onNode(coachClickMatcher).assertIsDisplayed()
        val coachBounds = coachNode.fetchSemanticsNode().boundsInRoot
        val widthDp = coachBounds.width / compose.density.density
        val heightDp = coachBounds.height / compose.density.density
        assertTrue("Coach toggle width ($widthDp dp) must be >= 48dp", widthDp >= 47.5f)
        assertTrue("Coach toggle height ($heightDp dp) must be >= 48dp", heightDp >= 47.5f)
        assertTrue(
            "Coach toggle must sit in the outer dial corner outside the 168dp aperture and clear of the 96dp sprite hit box",
            coachBounds.right > apertureBounds.right &&
                (coachBounds.left >= spriteBounds.right || coachBounds.bottom <= spriteBounds.top + 12f),
        )

        coachNode.performClick()
        compose.waitForIdle()
        assertTrue("Clicking coach toggle must toggle visible coach state once", coachExpanded)

        // Negative falsifier: disable coach eligibility for the same fixture; no phantom toggle remains and dial hit regions still work.
        compose.runOnUiThread {
            Snapshot.withMutableSnapshot { coachEligible = false }
        }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(coachClickMatcher).fetchSemanticsNodes().size)

        compose.onNodeWithText("82%").performClick()
        compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput { click() }
        compose.waitForIdle()
        assertEquals("Score readout hit region must remain live when coach toggle is disabled", 1, scoreTaps)
        assertEquals("Sprite honk hit region must remain live when coach toggle is disabled", 1, honkTaps)
    }

    @Test
    fun m2_activeCaffeineNowEvaluatesCurrentBatemanConcentrationSeparatelyFromBedtimeResidual() {
        val store = InMemoryBiohackStore()
        val doseEpoch = 1_764_576_000L // 08:00 UTC
        val nowEpoch = doseEpoch + 45L * 60L // 08:45 UTC (Tmax = 0.75h)
        store.logDose(
            DoseEvent(
                id = "d-caff-1",
                compoundId = ClinicalCatalog.CAFFEINE.id,
                compoundName = "Caffeine",
                doseMg = 200.0,
                takenAtEpochSec = doseEpoch,
                halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
            ),
        )
        val activeNow = evaluateActiveCaffeineNowMg(store, nowEpoch)
        assertTrue("200 mg coffee at +45m must yield > 120 mg circulating now, got $activeNow", activeNow > 120.0)

        // Snapshot assembly must keep bedtime residual strictly separate from caffeineActiveNowMg
        val todaySnap = GooseTodaySnapshot(
            datasetKey = DatasetKey("strap", "today", "2026-12-01", "UTC", 1L),
            date = LocalDate.of(2026, 12, 1),
            day = null,
            baselines = emptyMap(),
            hrPoints = emptyList(),
            journalCount = 0,
            provenance = null,
            chargeProvenance = null,
            caffeineResidualMg = 22.0, // bedtime residual only
        )
        val withoutActive = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 1),
            matchedSnapshot = todaySnap,
            day = null,
            recoveryState = RecoveryUiState.Loading,
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = false,
            caffeineActiveNowMg = 0.0,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 152,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 1_000L,
            wallEpochSec = nowEpoch,
            localMinuteOfDay = 8 * 60 + 45,
        )
        assertEquals(0.0, withoutActive.caffeineActiveNowMg, 1e-6)
        assertEquals(22.0, withoutActive.caffeineAtBedtimeMg, 1e-6)

        val withActive = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 1),
            matchedSnapshot = todaySnap,
            day = null,
            recoveryState = RecoveryUiState.Loading,
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = false,
            caffeineActiveNowMg = activeNow,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 152,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 1_000L,
            wallEpochSec = nowEpoch,
            localMinuteOfDay = 8 * 60 + 45,
        )
        assertEquals(activeNow, withActive.caffeineActiveNowMg, 1e-6)
        assertEquals(22.0, withActive.caffeineAtBedtimeMg, 1e-6)
    }

    @Test
    fun m3_throatReadoutAndWhisperClearGooseFeetAndOffModeIsUnwrapped() {
        for (density in listOf(1.0, 1.5, 1.75, 2.0, 3.0, 3.5)) {
            val dstPx = (TWIN_PORTHOLE_DIAMETER_DP * density).toInt()
            val texelPx = (dstPx / MONOLITH_LOGICAL_SPAN_PX).coerceAtLeast(1)
            val charSidePx = GooseTwinAtlasLut.CHAR_CELL_PX * texelPx
            val originY = (dstPx - charSidePx) / 2
            val feetBottomDp = (originY + 36 * texelPx) / density
            val whisperTopAt130Dp = TWIN_PORTHOLE_DIAMETER_DP - 4.0 - 14.0 * 1.3
            assertTrue(
                "Honk whisper at 1.3x ($whisperTopAt130Dp dp) must clear goose feet ($feetBottomDp dp) at density $density",
                whisperTopAt130Dp > feetBottomDp,
            )
        }

        val snap = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 7),
            matchedSnapshot = null,
            day = null,
            recoveryState = RecoveryUiState.Settling(),
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = false,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 152,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 1_000L,
            wallEpochSec = 1_765_098_000L,
            localMinuteOfDay = 9 * 60,
        )
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val listState = LazyListState()
        val readinessCopy = "Recovery after sleep is processed and baseline settles across fourteen nights"

        var fontScaleState by mutableFloatStateOf(1.0f)
        var whisperEnabled by mutableStateOf(true)
        var emitHonkWhisper by mutableStateOf(true)

        compose.setContent {
            GooseTheme {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalGooseReducedMotion provides true,
                    LocalDensity provides Density(baseDensity.density, fontScale = fontScaleState),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(TWIN_PORTHOLE_DIAMETER_DP.dp)) {
                            GooseTwinDialAperture(
                                plan = plan,
                                kicker = "",
                                valueText = "",
                                compactTierText = "",
                                monoLeica1Bit = false,
                                honkSeq = 0,
                                honkBurstActive = false,
                                listState = listState,
                                onHonkTap = {},
                                onScoreTap = {},
                                showHonkWhisper = emitHonkWhisper,
                                showsWhisperLine = whisperEnabled,
                            )
                        }
                        TodayReadinessSlot(readinessCopy)
                    }
                }
            }
        }

        for (scale in listOf(1.0f, 1.3f, 1.6f)) {
            compose.runOnUiThread {
                Snapshot.withMutableSnapshot { fontScaleState = scale }
            }
            compose.waitForIdle()

            val apertureBounds = compose.onNodeWithTag(TWIN_APERTURE_OUTER_TAG).fetchSemanticsNode().boundsInRoot
            val whisperBounds = compose.onNodeWithText(HONK_WHISPER_TEXT, useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val dstPx = (TWIN_PORTHOLE_DIAMETER_DP * compose.density.density).toInt()
            val texelPx = (dstPx / MONOLITH_LOGICAL_SPAN_PX).coerceAtLeast(1)
            val originY = (dstPx - GooseTwinAtlasLut.CHAR_CELL_PX * texelPx) / 2
            val spriteFeetY = apertureBounds.top + originY + 36 * texelPx
            assertTrue(
                "Rendered whisper top (${whisperBounds.top}) must not overlap sprite feet ($spriteFeetY) at fontScale=$scale",
                whisperBounds.top >= spriteFeetY - 1f,
            )

            val readinessNode = compose.onNodeWithText(readinessCopy).assertIsDisplayed().fetchSemanticsNode()
            val slotHeightDp = readinessNode.boundsInRoot.height / compose.density.density
            val layouts = mutableListOf<TextLayoutResult>()
            readinessNode.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            val layout = requireNotNull(layouts.firstOrNull())
            assertFalse("Readiness slot must expand past 40dp without vertical clipping at scale=$scale (height=$slotHeightDp dp)", layout.didOverflowHeight)
        }

        // Turning coach/whisper treatment off unmounts the whisper line cleanly.
        compose.runOnUiThread {
            Snapshot.withMutableSnapshot { whisperEnabled = false }
        }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText(HONK_WHISPER_TEXT, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())

        // Negative falsifier: keep whisper line enabled while supplying absent whisper; no stale whisper or empty label remains.
        compose.runOnUiThread {
            Snapshot.withMutableSnapshot {
                whisperEnabled = true
                emitHonkWhisper = false
            }
        }
        compose.waitForIdle()
        assertTrue(
            "Absent whisper with coach enabled must mount zero stale whisper text",
            compose.onAllNodesWithText(HONK_WHISPER_TEXT, useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun rcH12_1_borderlessMonolithGeometryAndZeroChromeContracts() {
        assertEquals("TWIN_DIAL_OUTER_DP must remain invariant at 196.dp", 196, TWIN_DIAL_OUTER_DP)
        assertEquals("TWIN_PORTHOLE_DIAMETER_DP must remain invariant at 168.dp", 168, TWIN_PORTHOLE_DIAMETER_DP)
        assertEquals("Expanded monolith must remain concentric (offsetY = 0)", 0, TWIN_PORTHOLE_OFFSET_Y_DP)
        assertEquals(
            "40x40 goose cell must remain horizontally centered in 96x96 stage",
            (STAGE_LOGICAL_PX - GooseTwinAtlasLut.CHAR_CELL_PX) / 2,
            CHAR_LOGICAL_X,
        )
        assertEquals(30, CHAR_LOGICAL_Y)

        val tokens = GooseDarkTokens
        val snap = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 7),
            matchedSnapshot = null,
            day = null,
            recoveryState = RecoveryUiState.Scored(
                score = 84.0,
                tier = RecoveryTier.High,
                confidence = ChargeConfidenceLevel.SOLID,
                baselineNights = 14,
                feverFlagged = false,
                skinTempDevC = null,
                temp = TemperatureUnit.CELSIUS,
            ),
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = true,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 152,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 1_000L,
            wallEpochSec = 1_765_098_000L,
            localMinuteOfDay = 9 * 60,
        )
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val listState = LazyListState()
        var coachEnabled by mutableStateOf(true)
        var honkSeq by mutableIntStateOf(0)
        var hostView: View? = null

        compose.setContent {
            hostView = LocalView.current
            GooseTheme {
                CompositionLocalProvider(LocalGooseReducedMotion provides true) {
                    Box(
                        modifier = Modifier
                            .size(TWIN_DIAL_OUTER_DP.dp)
                            .background(tokens.surfaceVoid),
                        contentAlignment = Alignment.Center,
                    ) {
                        GooseTwinDialAperture(
                            plan = plan,
                            kicker = "RECOVERY",
                            valueText = "84%",
                            compactTierText = "Primed",
                            monoLeica1Bit = false,
                            honkSeq = honkSeq,
                            honkBurstActive = false,
                            listState = listState,
                            onHonkTap = { honkSeq++ },
                            onScoreTap = {},
                        )
                        if (coachEnabled) {
                            GooseTwinCoachBubblePill(
                                expanded = false,
                                hasConfounderAlert = false,
                                onClick = {},
                                modifier = Modifier.align(Alignment.TopEnd),
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        fun assertUnframedPerimeterAndVisibleSprite(bmp: Bitmap) {
            val perimeterSamples = listOf(
                4 to 4,
                4 to (bmp.height / 2),
                4 to (bmp.height - 5),
                (bmp.width / 2) to 4,
                (bmp.width - 5) to (bmp.height - 5),
            )
            for ((px, py) in perimeterSamples) {
                assertTrue(
                    "Monolith perimeter at ($px, $py) must remain unframed surfaceVoid",
                    matchesArgb(bmp.getPixel(px, py), tokens.surfaceVoid),
                )
            }
            var centerNonVoid = 0
            val cx0 = bmp.width / 3
            val cx1 = (bmp.width * 2) / 3
            val cy0 = bmp.height / 3
            val cy1 = (bmp.height * 2) / 3
            for (y in cy0 until cy1 step 2) {
                for (x in cx0 until cx1 step 2) {
                    if (!matchesArgb(bmp.getPixel(x, y), tokens.surfaceVoid)) centerNonVoid++
                }
            }
            assertTrue("Centered goose sprite must render non-void pixels ($centerNonVoid)", centerNonVoid > 25)
        }

        assertUnframedPerimeterAndVisibleSprite(renderViewToBitmap(requireNotNull(hostView)))

        val apertureBounds = compose.onNodeWithTag(TWIN_APERTURE_OUTER_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals(168f, apertureBounds.width / compose.density.density, 1.5f)
        assertEquals(168f, apertureBounds.height / compose.density.density, 1.5f)

        compose.runOnUiThread {
            Snapshot.withMutableSnapshot { coachEnabled = false }
        }
        compose.waitForIdle()
        assertUnframedPerimeterAndVisibleSprite(renderViewToBitmap(requireNotNull(hostView)))

        // Negative falsifier: invoke the accessible dial action; honk activates without adding any frame around the monolith.
        compose.onNodeWithTag(TWIN_APERTURE_OUTER_TAG).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(1, honkSeq)
        assertUnframedPerimeterAndVisibleSprite(renderViewToBitmap(requireNotNull(hostView)))
    }

    @Test
    fun l1_honkTapEvaluatesPostTapStateWithFreshTimestampAndCaffeineLatchCue() {
        val holder = TwinMachineHolder()
        val mealEpoch = 1_764_600_000L
        val preTapSnap = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 1),
            matchedSnapshot = null,
            day = null,
            recoveryState = RecoveryUiState.Scored(
                score = 72.0,
                tier = RecoveryTier.High,
                confidence = ChargeConfidenceLevel.SOLID,
                baselineNights = 14,
                feverFlagged = false,
                skinTempDevC = null,
                temp = TemperatureUnit.CELSIUS,
            ),
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = false,
            caffeineActiveNowMg = 120.0,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 152,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 2_000L,
            wallEpochSec = mealEpoch + 600L,
            localMinuteOfDay = 12 * 60 + 10, // 12:10 pre-tap
        ).copy(lastMealEpochSec = mealEpoch)
        val preStep = holder.advance(preTapSnap)
        assertEquals(TwinStateId.POST_MEAL_PECK_GULP, preStep.plan.state)

        // Tap at 14:23 while caffPeakLatch is active beneath POST_MEAL_PECK_GULP
        val outcome = evaluateHonkTapOutcome(
            holder = holder,
            baseSnapshot = preTapSnap,
            nextImpulseId = 1L,
            monotonicElapsedMs = 3_000L,
            wallEpochSec = mealEpoch + 900L,
            localMinuteOfDay = 14 * 60 + 23, // 14:23 fresh post-tap
        )
        assertEquals(
            "Post-tap evaluation must emit ESPRESSO_DOUBLE_HONK from active caffPeakLatch",
            PiezoCueId.ESPRESSO_DOUBLE_HONK,
            outcome.cue,
        )
        assertTrue(
            "Compiled quip must reflect fresh post-tap 14:23 timestamp, got: ${outcome.quip.text}",
            outcome.quip.text.contains("14:23"),
        )
    }

    @Test
    fun l2_prefFlowsSeedInitialValueFromNoopPrefsAvoidingColdStartFlash() {
        val c = ctx()
        val noopApp = c as NoopApplication
        val vmStore = ViewModelStore()
        val vm = createAppViewModel(vmStore, noopApp)
        val listState = LazyListState()
        var mountGeneration by mutableIntStateOf(1)

        try {
            // Seed twin/coach OFF before host construction and prevent asynchronous clock draining.
            NoopPrefs.setGooseTwinEnabled(c, false)
            NoopPrefs.setGooseTwinMono1Bit(c, false)
            compose.mainClock.autoAdvance = false

            compose.setContent {
                GooseTheme {
                    CompositionLocalProvider(LocalGooseReducedMotion provides true) {
                        key(mountGeneration) {
                            TodayHeroTwinHost(
                                viewModel = vm,
                                listState = listState,
                                selectedDate = LocalDate.of(2026, 12, 7),
                                matchedSnapshot = null,
                                day = null,
                                recoveryState = RecoveryUiState.Scored(
                                    score = 80.0,
                                    tier = RecoveryTier.High,
                                    confidence = ChargeConfidenceLevel.SOLID,
                                    baselineNights = 14,
                                    feverFlagged = false,
                                    skinTempDevC = null,
                                    temp = TemperatureUnit.CELSIUS,
                                ),
                                recoveryTierLabel = "Primed",
                                dayWorkouts = emptyList(),
                                isToday = false,
                                symbioteCoachOpen = false,
                                onToggleSymbioteCoach = {},
                                onCloseSymbioteCoach = {},
                                onOpenRecovery = {},
                                nowEpochSec = 1_765_098_000L,
                            )
                        }
                    }
                }
            }

            // First rendered frame and semantics tree already reflect twin/coach OFF (zero flash of active twin).
            assertEquals(
                "Cold mount with preference seeded OFF must render zero twin aperture on frame 0",
                0,
                compose.onAllNodesWithTag(TWIN_APERTURE_OUTER_TAG).fetchSemanticsNodes().size,
            )
            assertTrue(
                "Twin readout line must still mount calmly on frame 0 when twin is OFF",
                compose.onAllNodesWithTag(TWIN_READOUT_TAG).fetchSemanticsNodes().size == 1,
            )

            // Negative falsifier: seed preference ON before cold-mounting a fresh host key; frame 0 is immediately ON.
            NoopPrefs.setGooseTwinEnabled(c, true)
            NoopPrefs.setGooseTwinMono1Bit(c, true)
            compose.runOnUiThread {
                Snapshot.withMutableSnapshot { mountGeneration = 2 }
            }
            compose.mainClock.advanceTimeByFrame()

            assertEquals(
                "Cold mount with preference seeded ON must render twin aperture on its very first frame without default-off flash",
                1,
                compose.onAllNodesWithTag(TWIN_APERTURE_OUTER_TAG).fetchSemanticsNodes().size,
            )
        } finally {
            compose.mainClock.autoAdvance = true
            vmStore.clear()
        }
    }

    @Test
    fun l1_twinLiveHrFilterSuppressesRestingChurnWhilePreservingOffWristOpticalRelockOnUnscoredDays() {
        val z4Bpm = 152

        // 1. Scored resting day: resting HR ticks (60, 62, 61) all map to null -> 0/min idle recompositions
        assertEquals(null, filterRelevantTwinLiveBpm(60, isToday = true, isScored = true, hasActiveWorkout = false, z4Bpm = z4Bpm))
        assertEquals(null, filterRelevantTwinLiveBpm(62, isToday = true, isScored = true, hasActiveWorkout = false, z4Bpm = z4Bpm))
        // Z4 approach / active workout passes raw HR through
        assertEquals(147, filterRelevantTwinLiveBpm(147, isToday = true, isScored = true, hasActiveWorkout = false, z4Bpm = z4Bpm))
        assertEquals(118, filterRelevantTwinLiveBpm(118, isToday = true, isScored = true, hasActiveWorkout = true, z4Bpm = z4Bpm))
        // Historical date always null
        assertEquals(null, filterRelevantTwinLiveBpm(165, isToday = false, isScored = false, hasActiveWorkout = true, z4Bpm = z4Bpm))

        // 2. Unscored day resting HR: all resting ticks collapse to constant sentinel (0/min churn via distinctUntilChanged)
        val lock60 = filterRelevantTwinLiveBpm(60, isToday = true, isScored = false, hasActiveWorkout = false, z4Bpm = z4Bpm)
        val lock62 = filterRelevantTwinLiveBpm(62, isToday = true, isScored = false, hasActiveWorkout = false, z4Bpm = z4Bpm)
        assertEquals(TWIN_OPTICAL_LOCK_SENTINEL_BPM, lock60)
        assertEquals(lock60, lock62)
        assertEquals(null, filterRelevantTwinLiveBpm(null, isToday = true, isScored = false, hasActiveWorkout = false, z4Bpm = z4Bpm))

        // 3. End-to-end state machine proof: OFF_WRIST -> unscored SETTLING relocks cleanly after OPTICAL_RELOCK_MS
        val day = LocalDate.of(2026, 12, 1)
        val holder = TwinMachineHolder()
        val offWristStep = holder.advance(
            assembleGooseTwinSignalSnapshot(
                selectedDate = day,
                matchedSnapshot = null,
                day = null,
                recoveryState = RecoveryUiState.Unscored(UnscoredRecoveryReason.OFF_WRIST),
                dayWorkouts = emptyList(),
                liveBpm = null,
                activeWorkoutSportName = null,
                activeWorkoutZone = null,
                restModeActive = false,
                persisted = GooseTwinPersistedState(),
                activeTrial = null,
                latestFalsifiedTrialId = null,
                hasUnseenCoachCue = false,
                caffeineActiveNowMg = 0.0,
                plannedBedtimeMinutes = 23 * 60,
                habitualMidsleepMinutes = null,
                z4ThresholdBpm = z4Bpm,
                honkTapImpulseId = 0L,
                monotonicElapsedMs = 1_000L,
                wallEpochSec = 1_796_083_200L,
                localMinuteOfDay = 8 * 60,
            ),
        )
        assertEquals(TwinStateId.OFF_WRIST, offWristStep.plan.state)

        // Strap returns to wrist while still unscored (Settling) at resting HR 62 -> filtered to sentinel
        val settlingAtLockStart = holder.advance(
            assembleGooseTwinSignalSnapshot(
                selectedDate = day,
                matchedSnapshot = null,
                day = null,
                recoveryState = RecoveryUiState.Settling(),
                dayWorkouts = emptyList(),
                liveBpm = lock62,
                activeWorkoutSportName = null,
                activeWorkoutZone = null,
                restModeActive = false,
                persisted = GooseTwinPersistedState(),
                activeTrial = null,
                latestFalsifiedTrialId = null,
                hasUnseenCoachCue = false,
                caffeineActiveNowMg = 0.0,
                plannedBedtimeMinutes = 23 * 60,
                habitualMidsleepMinutes = null,
                z4ThresholdBpm = z4Bpm,
                honkTapImpulseId = 0L,
                monotonicElapsedMs = 2_000L,
                wallEpochSec = 1_796_083_201L,
                localMinuteOfDay = 8 * 60,
            ),
        )
        assertEquals(TwinStateId.OFF_WRIST, settlingAtLockStart.plan.state)

        // After OPTICAL_RELOCK_MS (10_000 ms), state machine cleanly exits OFF_WRIST!
        val relockedStep = holder.advance(
            assembleGooseTwinSignalSnapshot(
                selectedDate = day,
                matchedSnapshot = null,
                day = null,
                recoveryState = RecoveryUiState.Settling(),
                dayWorkouts = emptyList(),
                liveBpm = lock62,
                activeWorkoutSportName = null,
                activeWorkoutZone = null,
                restModeActive = false,
                persisted = GooseTwinPersistedState(),
                activeTrial = null,
                latestFalsifiedTrialId = null,
                hasUnseenCoachCue = false,
                caffeineActiveNowMg = 0.0,
                plannedBedtimeMinutes = 23 * 60,
                habitualMidsleepMinutes = null,
                z4ThresholdBpm = z4Bpm,
                honkTapImpulseId = 0L,
                monotonicElapsedMs = 12_100L,
                wallEpochSec = 1_796_083_211L,
                localMinuteOfDay = 8 * 60,
            ),
        )
        assertTrue(
            "Twin must exit OFF_WRIST after OPTICAL_RELOCK_MS on unscored day, got: ${relockedStep.plan.state}",
            relockedStep.plan.state != TwinStateId.OFF_WRIST,
        )
    }

    @Test
    fun dialFeelContractsVerifyPropResolverGazeGesturesHappyCooAndZeroNewClassesOrComposables() {
        val c = ctx()
        val store = InMemoryBiohackStore()

        // 1. Prop resolver grounds moka pot / sourdough / kettlebell clear of beak & chest and nudges sleep cap on sleep loaf.
        val idleWord = GooseTwinAtlasLut.socketWord(TwinBaseAnim.IDLE_PERCH, 0)
        val sleepWord = GooseTwinAtlasLut.socketWord(TwinBaseAnim.SLEEP_LOAF, 0)
        val beakX = GooseTwinAtlasLut.socketX(idleWord, TwinSocket.BEAK)
        val feetY = GooseTwinAtlasLut.socketY(idleWord, TwinSocket.FEET)
        val mokaOffset = resolvePropLogicalOffset(TwinProp.MOKA_ESPRESSO_POT, idleWord, CHAR_LOGICAL_X, CHAR_LOGICAL_Y)
        val loafOffset = resolvePropLogicalOffset(TwinProp.SOURDOUGH_LOAF, idleWord, CHAR_LOGICAL_X, CHAR_LOGICAL_Y)
        val bellOffset = resolvePropLogicalOffset(TwinProp.TINY_KETTLEBELL, idleWord, CHAR_LOGICAL_X, CHAR_LOGICAL_Y)
        assertEquals(CHAR_LOGICAL_X + maxOf(28, beakX), mokaOffset.x)
        assertEquals(CHAR_LOGICAL_Y + feetY - 15, mokaOffset.y)
        assertTrue("Sourdough loaf must sit grounded forward of moka pot threshold", loafOffset.x >= mokaOffset.x)
        assertEquals(CHAR_LOGICAL_X - 10, bellOffset.x)
        // The head itself drops during the loaf. Measure the cap centre relative to each frame's head.
        val cap = TwinProp.SLEEP_CAP
        val radius = GooseTwinAtlasLut.propSizePx(cap) / 2
        fun capFromHead(word: Long): IntOffset {
            val origin = resolvePropLogicalOffset(cap, word, CHAR_LOGICAL_X, CHAR_LOGICAL_Y)
            return IntOffset(
                origin.x + radius - CHAR_LOGICAL_X - GooseTwinAtlasLut.socketX(word, TwinSocket.HEAD),
                origin.y + radius - CHAR_LOGICAL_Y - GooseTwinAtlasLut.socketY(word, TwinSocket.HEAD),
            )
        }
        assertEquals(GooseTwinAtlasLut.HEAD_PITCH_UPRIGHT, GooseTwinAtlasLut.headPitch(idleWord))
        assertEquals(GooseTwinAtlasLut.HEAD_PITCH_SLEEP_LOW, GooseTwinAtlasLut.headPitch(sleepWord))
        assertEquals(IntOffset(cap.offsetX, cap.offsetY), capFromHead(idleWord))
        assertEquals("Low pitch lifts the cap two logical pixels", IntOffset(cap.offsetX, cap.offsetY - 2), capFromHead(sleepWord))

        // 2. Gaze resolver stays zero at rest and leans toward scrubbed 24h milestones.
        assertEquals(IntOffset.Zero, resolveTwinFocusGaze(FieldFocusState(active = false)))
        val peakMilestone = PkFieldMilestone(
            id = "caff-peak",
            epochSec = 1_765_101_600L,
            xFraction = 0.90f,
            label = "Caffeine peak",
            kind = PkMilestoneKind.CAFFEINE_PEAK,
        )
        val peakGaze = resolveTwinFocusGaze(
            FieldFocusState(
                active = true,
                xFraction = 0.90f,
                snappedMilestone = peakMilestone,
            ),
        )
        assertEquals(IntOffset(2, -1), peakGaze)

        // 3. Mount real GooseTwinDialAperture with prop inputs, synthetic Pond door, and bounded PCM capture.
        val baseSnap = assembleGooseTwinSignalSnapshot(
            selectedDate = LocalDate.of(2026, 12, 7),
            matchedSnapshot = null,
            day = null,
            recoveryState = RecoveryUiState.Scored(
                score = 78.0,
                tier = RecoveryTier.High,
                confidence = ChargeConfidenceLevel.SOLID,
                baselineNights = 14,
                feverFlagged = false,
                skinTempDevC = null,
                temp = TemperatureUnit.CELSIUS,
            ),
            dayWorkouts = emptyList(),
            liveBpm = null,
            activeWorkoutSportName = null,
            activeWorkoutZone = null,
            restModeActive = false,
            persisted = GooseTwinPersistedState(),
            activeTrial = null,
            latestFalsifiedTrialId = null,
            hasUnseenCoachCue = false,
            caffeineActiveNowMg = 85.0,
            plannedBedtimeMinutes = 23 * 60,
            habitualMidsleepMinutes = null,
            z4ThresholdBpm = 152,
            honkTapImpulseId = 0L,
            monotonicElapsedMs = 1_000L,
            wallEpochSec = 1_765_098_000L,
            localMinuteOfDay = 9 * 60,
        )
        val machineHolder = TwinMachineHolder()
        val initialPlan = applyLiveVisualToPlan(
            basePlan = machineHolder.advance(baseSnap).plan,
            liveVisual = resolveTwinLiveVisualState(
                snapshot = baseSnap,
                fieldSeries = null,
                fieldFocus = FieldFocusState(active = true, xFraction = 0.90f, snappedMilestone = peakMilestone),
                tokens = GooseDarkTokens,
            ),
            honkBurstActive = false,
        )
        val listState = LazyListState()
        val capturedCues = mutableListOf<Pair<GoosePiezoPatch, ShortArray>>()
        var honkSeq by mutableIntStateOf(0)
        var honkBurst by mutableStateOf(false)
        var pondDoorEnabled by mutableStateOf(true)
        var pondOpens = 0
        var petCount = 0

        val prefsSnapshotBefore = NoopPrefs.of(c).all.toMap()
        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalGooseReducedMotion provides true) {
                    Box(Modifier.size(TWIN_PORTHOLE_DIAMETER_DP.dp)) {
                        GooseTwinDialAperture(
                            plan = initialPlan,
                            kicker = "RECOVERY",
                            valueText = "78%",
                            compactTierText = "Primed",
                            monoLeica1Bit = false,
                            honkSeq = honkSeq,
                            honkBurstActive = honkBurst,
                            listState = listState,
                            gazeOffset = peakGaze,
                            onHonkTap = {
                                val next = honkSeq + 1
                                val outcome = evaluateHonkTapOutcome(
                                    holder = machineHolder,
                                    baseSnapshot = baseSnap,
                                    nextImpulseId = next.toLong(),
                                    monotonicElapsedMs = 2_000L + next * 500L,
                                    wallEpochSec = 1_765_098_010L + next,
                                    localMinuteOfDay = 9 * 60,
                                )
                                honkSeq = next
                                honkBurst = outcome.step.plan.honkBurstActive
                                val patch = GoosePiezoSynth.fromCueId(outcome.cue)
                                capturedCues += patch to GoosePiezoSynth.synthesizePcm16(patch)
                            },
                            onScoreTap = {},
                            onOpenPond = if (pondDoorEnabled) {
                                {
                                    pondOpens++
                                    capturedCues += GoosePiezoPatch.UNLOCK_CHIRP to
                                        GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.UNLOCK_CHIRP)
                                }
                            } else {
                                null
                            },
                            onPetRub = {
                                petCount++
                                capturedCues += GoosePiezoPatch.HAPPY_COO to
                                    GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.HAPPY_COO)
                            },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        // Standard tap triggers honk jump + bounded cue once without mutating user prefs or BiohackStore.
        compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput { click() }
        compose.waitForIdle()
        assertEquals(1, honkSeq)
        assertTrue("Standard tap must activate honk jump state", honkBurst)
        assertEquals(0, pondOpens)
        assertEquals(1, capturedCues.size)
        assertTrue(capturedCues.last().second.isNotEmpty())
        assertEquals("Tap on goose must not mutate user preferences", prefsSnapshotBefore, NoopPrefs.of(c).all.toMap())
        assertEquals("Tap on goose must not write user dose records", 0, store.listAllDoses().size)

        // Horizontal pet rub triggers HAPPY_COO once.
        compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput {
            swipe(Offset(left + 8f, centerY), Offset(right - 8f, centerY), durationMillis = 90L)
        }
        compose.waitForIdle()
        assertEquals(1, petCount)
        assertEquals(GoosePiezoPatch.HAPPY_COO, capturedCues.last().first)
        assertEquals(3087, capturedCues.last().second.size)

        // Long-press opens Pocket Pond once and produces UNLOCK_CHIRP once.
        compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput {
            longClick()
        }
        compose.waitForIdle()
        assertEquals("Long-press must open Pocket Pond exactly once", 1, pondOpens)
        assertEquals(GoosePiezoPatch.UNLOCK_CHIRP, capturedCues.last().first)
        assertEquals(3969, capturedCues.last().second.size)

        // Negative falsifier: abort gesture vertically and remove Pond door; no Pond open or unlock cue occurs, and standard tap still works.
        val cuesBeforeCancelled = capturedCues.size
        compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput {
            swipe(Offset(centerX, top + 6f), Offset(centerX, bottom - 6f), durationMillis = 120L)
        }
        compose.waitForIdle()
        assertEquals("Aborted vertical drag must not open Pond", 1, pondOpens)
        assertEquals("Aborted vertical drag must not emit cues", cuesBeforeCancelled, capturedCues.size)

        compose.runOnUiThread {
            Snapshot.withMutableSnapshot { pondDoorEnabled = false }
        }
        compose.waitForIdle()
        val outerSemantics = compose.onNodeWithTag(TWIN_APERTURE_OUTER_TAG).fetchSemanticsNode().config
        assertEquals("Removing Pond door must clear semantic OnLongClick action", null, outerSemantics.getOrNull(SemanticsActions.OnLongClick))

        compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput {
            longClick()
        }
        compose.waitForIdle()
        assertEquals("Long-press with Pond door removed must not navigate to Pond", 1, pondOpens)
        assertFalse(
            "Long-press with Pond door removed must not emit UNLOCK_CHIRP",
            capturedCues.drop(cuesBeforeCancelled).any { it.first == GoosePiezoPatch.UNLOCK_CHIRP },
        )

        val honksBeforeFinalTap = honkSeq
        compose.onNodeWithTag(TWIN_SPRITE_HIT_TAG, useUnmergedTree = true).performTouchInput { click() }
        compose.waitForIdle()
        assertEquals("Standard tap must still work when Pond door is removed", honksBeforeFinalTap + 1, honkSeq)

        // compileDeadpanComboWhisper stays free of C16 banned copy & never invents numbers when null
        val emptyPlan = GooseTwinStateMachine.evaluate(
            TwinMachineMemory(),
            assembleGooseTwinSignalSnapshot(
                selectedDate = LocalDate.of(2026, 12, 7),
                matchedSnapshot = null,
                day = null,
                recoveryState = RecoveryUiState.Loading,
                dayWorkouts = emptyList(),
                liveBpm = null,
                activeWorkoutSportName = null,
                activeWorkoutZone = null,
                restModeActive = false,
                persisted = GooseTwinPersistedState(),
                activeTrial = null,
                latestFalsifiedTrialId = null,
                hasUnseenCoachCue = false,
                plannedBedtimeMinutes = 23 * 60,
                habitualMidsleepMinutes = null,
                z4ThresholdBpm = 152,
                honkTapImpulseId = 0L,
                monotonicElapsedMs = 1_000L,
                wallEpochSec = 1_765_098_000L,
                localMinuteOfDay = 9 * 60,
            ),
        ).plan
        val nullWhisper = compileDeadpanComboWhisper(null, emptyPlan, FieldFocusState())
        assertFalse(Regex("""\d""").containsMatchIn(nullWhisper))
        for (banned in listOf("tap to", "CHARGE", "Charge", "PK", "Bateman", "Body Load", "Effort")) {
            assertFalse("Whisper must not contain '$banned': $nullWhisper", nullWhisper.contains(banned))
        }
    }
}
