package com.noop.ui.twin

import com.noop.prefs.TemperatureUnit
import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import com.noop.biohack.ConfounderType
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.ProtocolState
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GooseQuipCompiler
import com.noop.biohack.twin.GooseTwinAtlasLut
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PiezoCueId
import com.noop.biohack.twin.TwinBackdropId
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinSignalRole
import com.noop.biohack.twin.TwinStateId
import com.noop.biohack.twin.TwinTrialContext
import com.noop.biohack.twin.TwinWearStatus
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.prefs.NoopPrefs
import com.noop.ui.ChargeConfidenceLevel
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.GooseDarkTokens
import com.noop.ui.goose.GooseNoForgeBounceGuardTest
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.goose.GooseTokenBoundaryTest
import com.noop.ui.RecoveryTier
import com.noop.core.CoreRead
import com.noop.ui.RecoveryUiState
import com.noop.ui.UnscoredRecoveryReason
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.time.LocalDate

/**
 * Contract & regression guard for `GooseTwinDialAperture`, `GooseSymbioteCoachSlab`,
 * `GooseTwinTodayHost`, and `NoopPrefs` twin flags.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GooseTwinComposeContractTest {

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        NoopPrefs.of(ctx()).edit().clear().commit()
    }

    private fun locateAppDir(): File {
        val candidates = listOf(
            File("."),
            File("app"),
            File("android/app"),
            File("noop-android/android/app"),
        )
        return requireNotNull(candidates.firstOrNull { File(it, "src/main/java/com/noop/ui/twin").isDirectory }) {
            "Unable to locate android/app directory"
        }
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
            bedtimeCaffeineOverrideMg = null,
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

        val trial = TwinTrialContext(
            trialId = "T-7",
            compoundName = "Magnesium",
            state = ProtocolState.ACTIVE_STACK,
            activeDayNumber = 5,
        )
        val quip = GooseQuipCompiler.compile(snap, offStep.plan)
        val (title, summary) = buildSymbioteCoachHandoffCard("2026-12-01", offStep.plan, quip, trial)
        assertTrue(title.contains("2026-12-01"))
        assertTrue(summary.contains("T-7"))
    }

    @Test
    fun twinSourcesPassTokenBoundaryC16CopyAndFourGateContracts() {
        val appDir = locateAppDir()
        val twinDir = File(appDir, "src/main/java/com/noop/ui/twin")
        val ktFiles = twinDir.listFiles { f -> f.isFile && f.extension == "kt" }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected twin Kotlin sources in ${twinDir.path}", ktFiles.size >= 4)

        val tokenGuard = GooseTokenBoundaryTest()
        val copyGuard = GooseNoForgeBounceGuardTest()
        for (file in ktFiles) {
            val src = file.readText(Charsets.UTF_8)
            val colorViolations = tokenGuard.scanFileForRawColorViolations(
                fileName = file.name,
                source = src,
                allowInsideGoosePrimitives = false,
            )
            assertTrue("Raw color violations in ${file.name}: $colorViolations", colorViolations.isEmpty())
            assertEquals(
                "Zero raw fontSize = ...sp overrides allowed in ${file.name}",
                0,
                tokenGuard.countRawFontSizeSpOverrides(src, allowInsideGooseType = false),
            )
            val copyViolations = copyGuard.scanStringLiteralsForBannedCopy(file.name, src)
            assertTrue("C16 banned copy in ${file.name}: $copyViolations", copyViolations.isEmpty())
        }

        val apertureSrc = File(twinDir, "GooseTwinDialAperture.kt").readText(Charsets.UTF_8)
        assertTrue(apertureSrc.contains("FilterQuality.None"))
        assertTrue(apertureSrc.contains("drawWithCache"))
        assertTrue(apertureSrc.contains("repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertTrue(apertureSrc.contains("isScrollInProgress"))
        assertTrue(apertureSrc.contains("dilateAlphaMask4Neighbor"))
        assertTrue(apertureSrc.contains("GooseMotion.specOrSnap"))
        assertTrue(apertureSrc.contains("HONK_WHISPER_TEXT"))

        val hostSrc = File(twinDir, "GooseTwinTodayHost.kt").readText(Charsets.UTF_8)
        assertTrue(hostSrc.contains("bioluminescentColor ="))
        val monoRoleRegex = Regex("""\b(?:GooseMonoFamily|MonoMetric|MonoValue|MonoValueStrong|MonoLabel|MonoCaption|MonoTick)\b""")
        for ((name, src) in listOf("GooseTwinDialAperture.kt" to apertureSrc, "GooseTwinTodayHost.kt" to hostSrc)) {
            assertFalse("$name must contain zero Mono* references", monoRoleRegex.containsMatchIn(src))
            assertFalse("$name must contain zero CircleShape porthole clips", src.contains("CircleShape"))
            assertFalse("$name must contain zero GooseShapes.Pill chrome", src.contains("GooseShapes.Pill"))
            assertFalse("$name must contain zero GooseEditorialDial wrappers", src.contains("GooseEditorialDial"))
            assertFalse("$name must contain zero legacy CHARGE copy", src.contains("\"CHARGE\""))
        }

        val slabSrc = File(twinDir, "GooseSymbioteCoachSlab.kt").readText(Charsets.UTF_8)
        assertTrue("Symbiote slab must gate Ask Coach behind rememberAskCoachAllowed", slabSrc.contains("rememberAskCoachAllowed()"))
        assertTrue("Symbiote slab must route Ask Coach via CoachHandoff", slabSrc.contains("CoachHandoff.pendingCard"))
        assertTrue("Symbiote slab must write confounders on Dispatchers.IO", slabSrc.contains("Dispatchers.IO"))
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
        val appDir = locateAppDir()
        val apertureSrc = File(appDir, "src/main/java/com/noop/ui/twin/GooseTwinDialAperture.kt").readText(Charsets.UTF_8)
        val hostSrc = File(appDir, "src/main/java/com/noop/ui/twin/GooseTwinTodayHost.kt").readText(Charsets.UTF_8)
        assertFalse(
            "GooseTwinDialAperture must not draw GooseTwinCoachBubblePill directly",
            apertureSrc.substringBefore("internal fun GooseTwinCoachBubblePill").contains("GooseTwinCoachBubblePill("),
        )
        val coachFn = apertureSrc.substringAfter("internal fun GooseTwinCoachBubblePill(")
            .substringBefore("internal fun GooseTwinAvatarBezel(")
        assertTrue("Coach toggle must maintain 48dp minimum touch target", coachFn.contains("GooseSpacing.TouchTarget"))
        for (chrome in listOf("GooseShapes.Pill", ".background(", ".border(", ".clip(")) {
            assertFalse("Coach toggle must draw no pill/container chrome: found $chrome", coachFn.contains(chrome))
        }
        assertTrue(
            "GooseTwinTodayHost must host GooseTwinCoachBubblePill in borderless GooseTwinDialOverlayShell",
            hostSrc.contains("private fun GooseTwinDialOverlayShell(") && hostSrc.contains("GooseTwinCoachBubblePill("),
        )
    }

    @Test
    fun m1_coachCueSidecarObeysCoachTodayPrefsVisibilityGates() {
        for (coach in listOf(false, true)) {
            for (shown in listOf(false, true)) {
                for (banner in listOf(false, true)) {
                    assertEquals(
                        "Gate mismatch for ($coach, $shown, $banner)",
                        coach && shown && banner,
                        shouldSurfaceTwinCoachCue(coach, shown, banner),
                    )
                }
            }
        }
        val hostSrc = File(locateAppDir(), "src/main/java/com/noop/ui/twin/GooseTwinTodayHost.kt").readText(Charsets.UTF_8)
        assertTrue(hostSrc.contains("CoachTodayPrefs.shown(context)"))
        assertTrue(hostSrc.contains("CoachTodayPrefs.banner(context)"))
        assertTrue(hostSrc.contains("CoachTodayPrefs.version"))
    }

    @Test
    fun m2_activeCaffeineNowEvaluatesCurrentBatemanConcentrationSeparatelyFromBedtimeResidual() {
        val store = InMemoryBiohackStore()
        val doseEpoch = 1_764_576_000L // 08:00 UTC
        val nowEpoch = doseEpoch + 45L * 60L // 08:45 UTC (Tmax = 0.75h)
        store.logDose(
            DoseEvent(
                id = "d-caff-1",
                compoundId = PkCompoundCatalog.CAFFEINE.id,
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

        val hostSrc = File(locateAppDir(), "src/main/java/com/noop/ui/twin/GooseTwinTodayHost.kt").readText(Charsets.UTF_8)
        assertTrue("TodayReadinessSlot must use heightIn(min = 40.dp) for fontScale safety", hostSrc.contains(".heightIn(min = 40.dp)"))
        assertFalse("TodayReadinessSlot must not clip with fixed .height(40.dp)", hostSrc.contains(".height(40.dp)"))
    }

    @Test
    fun rcH12_1_borderlessMonolithGeometryAndZeroChromeContracts() {
        assertEquals("TWIN_DIAL_OUTER_DP must remain invariant at 196.dp", 196, TWIN_DIAL_OUTER_DP)
        assertEquals("TWIN_PORTHOLE_DIAMETER_DP must remain invariant at 168.dp", 168, TWIN_PORTHOLE_DIAMETER_DP)
        assertEquals("Expanded monolith must remain concentric (offsetY = 0)", 0, TWIN_PORTHOLE_OFFSET_Y_DP)
        assertEquals("40x40 goose cell must remain horizontally centered in 96x96 stage",
            (STAGE_LOGICAL_PX - GooseTwinAtlasLut.CHAR_CELL_PX) / 2,
            CHAR_LOGICAL_X,
        )
        assertEquals(30, CHAR_LOGICAL_Y)

        // The figure and whisper sit borderless on the void: no porthole ring, card, or pill behind them.
        val apertureSrc = File(locateAppDir(), "src/main/java/com/noop/ui/twin/GooseTwinDialAperture.kt").readText(Charsets.UTF_8)
        val throatFn = apertureSrc.substringAfter("private fun GooseTwinThroatReadout(")
            .substringBefore("internal fun GooseTwinCoachBubblePill(")
        for (pill in listOf("GooseShapes.Pill", ".background(", ".border(", ".clip(")) {
            assertFalse("Throat readout must draw no pill/container: found $pill", throatFn.contains(pill))
        }
        val mipFn = apertureSrc.substringAfter("private fun GooseTwinMipCanvas(")
            .substringBefore("private fun GooseTwinThroatReadout(")
        for (chrome in listOf("CircleShape", "drawCircle(", "drawRect(", "GooseShapes.Pill", "Card(")) {
            assertFalse("GooseTwinMipCanvas must be borderless with zero porthole ring/Card/Pill chrome: found $chrome", mipFn.contains(chrome))
        }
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
        val hostSrc = File(locateAppDir(), "src/main/java/com/noop/ui/twin/GooseTwinTodayHost.kt").readText(Charsets.UTF_8)
        assertTrue(hostSrc.contains("val initialTwinEnabled = remember(context) { NoopPrefs.gooseTwinEnabled(context) }"))
        assertTrue(hostSrc.contains(".collectAsStateWithLifecycle(initialValue = initialTwinEnabled)"))
        assertTrue(hostSrc.contains("val initialMono1Bit = remember(context) { NoopPrefs.gooseTwinMono1Bit(context) }"))
        assertTrue(hostSrc.contains(".collectAsStateWithLifecycle(initialValue = initialMono1Bit)"))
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
        val appDir = locateAppDir()
        val twinDir = File(appDir, "src/main/java/com/noop/ui/twin")
        val apertureSrc = File(twinDir, "GooseTwinDialAperture.kt").readText(Charsets.UTF_8)
        val hostSrc = File(twinDir, "GooseTwinTodayHost.kt").readText(Charsets.UTF_8)

        // Prop resolver shared across all three blit paths
        assertTrue(apertureSrc.contains("internal fun resolvePropLogicalOffset("))
        val rimFn = apertureSrc.substringAfter("private fun DrawScope.blitSocketPropRim(")
            .substringBefore("private fun DrawScope.drawSnapTexel(")
        val intFn = apertureSrc.substringAfter("private fun DrawScope.blitSocketPropInteger(")
            .substringBefore("private fun DrawScope.blitIntegerQuad(")
        val scaledFn = apertureSrc.substringAfter("internal fun DrawScope.blitSocketProp(")
            .substringBefore("internal fun DrawScope.blitScaledQuad(")
        assertTrue("blitSocketPropRim must use resolvePropLogicalOffset", rimFn.contains("resolvePropLogicalOffset("))
        assertTrue("blitSocketPropInteger must use resolvePropLogicalOffset", intFn.contains("resolvePropLogicalOffset("))
        assertTrue("blitSocketProp must use resolvePropLogicalOffset", scaledFn.contains("resolvePropLogicalOffset("))

        // Unified zero-delay awaitEachGesture + semantic onLongPress preservation
        assertTrue(apertureSrc.contains("awaitEachGesture"))
        assertTrue(apertureSrc.contains("onLongPress"))
        assertFalse("detectTapGestures must be replaced by zero-delay awaitEachGesture", apertureSrc.contains("detectTapGestures"))

        // Living idle pulse helper & host tactile/gaze wiring
        assertTrue(apertureSrc.contains("internal suspend fun runIdleLifePulseLoop("))
        assertTrue(apertureSrc.contains("internal fun resolveTwinFocusGaze("))
        assertTrue(apertureSrc.contains("internal fun compileDeadpanComboWhisper("))
        assertTrue(hostSrc.contains("GoosePiezoPatch.HAPPY_COO"))
        assertTrue(hostSrc.contains("GoosePiezoPatch.UNLOCK_CHIRP"))
        assertTrue(hostSrc.contains("resolveTwinFocusGaze("))
        assertTrue(hostSrc.contains("compileDeadpanComboWhisper("))

        // 01_twin_isolated named class/enum/object & @Composable ceiling guard across all twin sources
        val twinFiles = twinDir.listFiles { f -> f.isFile && f.extension == "kt" }?.sortedBy { it.name }.orEmpty()
        val declRegex = Regex("""^\s*(?:internal |private |public |open |data |enum |sealed )*(?:class|object)\s+\w+""")
        val compRegex = Regex("""^\s*@Composable\b""")
        var classCount = 0
        var composableCount = 0
        for (f in twinFiles) {
            for (line in f.readLines(Charsets.UTF_8)) {
                if (declRegex.containsMatchIn(line)) classCount++
                if (compRegex.containsMatchIn(line)) composableCount++
            }
        }
        assertTrue("01_twin_isolated class count ($classCount) must stay <= 13", classCount <= 13)
        assertTrue("01_twin_isolated @Composable count ($composableCount) must stay <= 38", composableCount <= 38)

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
        val nullWhisper = compileDeadpanComboWhisper(null, emptyPlan, FieldFocusState(), null)
        assertFalse(Regex("""\d""").containsMatchIn(nullWhisper))
        for (banned in listOf("tap to", "CHARGE", "Charge", "PK", "Bateman", "Body Load", "Effort")) {
            assertFalse("Whisper must not contain '$banned': $nullWhisper", nullWhisper.contains(banned))
        }
    }
}
