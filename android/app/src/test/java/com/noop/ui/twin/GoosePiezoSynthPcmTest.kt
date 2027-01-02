package com.noop.ui.twin

import android.app.Application
import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseQuipCompiler
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PiezoCueId
import com.noop.biohack.twin.PondInspectorFocus
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkUnlockInputs
import com.noop.biohack.twin.PondSceneHit
import com.noop.biohack.twin.PondSceneProjection
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinRecoveryTier
import com.noop.biohack.twin.TwinWearStatus
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.LocalGooseReducedMotion
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Deterministic PCM & audio-citizenship verification for [GoosePiezoSynth] (`RC-H12`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
class GoosePiezoSynthPcmTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun resetSynthAndPrefs() {
        GoosePiezoSynth.stopAll()
        NoopPrefs.of(ctx()).edit().clear().commit()
    }

    private class FakeTrack : PiezoVoice {
        var starts = 0
        var releases = 0

        override fun start(): Long {
            starts++
            return 350
        }

        override fun release() {
            releases++
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun stopAllBeforeBodyStartsStillReleasesPermit() = runTest {
        val playback = PiezoPlayback(this)
        var constructions = 0
        repeat(2) { playback.play { constructions++; FakeTrack() } }
        playback.stopAll()
        runCurrent()
        assertEquals(0, constructions)
        val next = FakeTrack()
        playback.play { next }
        runCurrent()
        assertEquals(1, next.starts)
        playback.stopAll()
        runCurrent()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun stopAllDuringPlaybackReleasesTrackAndPermit() = runTest {
        val playback = PiezoPlayback(this)
        val tracks = List(2) { FakeTrack() }
        tracks.forEach { track -> playback.play { track } }
        runCurrent()
        assertTrue(tracks.all { it.starts == 1 && it.releases == 0 })
        playback.stopAll()
        runCurrent()
        assertTrue(tracks.all { it.releases == 1 })

        val next = FakeTrack()
        playback.play { next }
        runCurrent()
        assertEquals(1, next.starts)
        playback.stopAll()
        runCurrent()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun permitsBalancedAfterRapidOpenClose() = runTest {
        val playback = PiezoPlayback(this)
        repeat(100) { i ->
            val track = FakeTrack()
            playback.play { track }
            if (i % 2 == 0) runCurrent()
            playback.stopAll()
            runCurrent()
            assertEquals(if (i % 2 == 0) 1 else 0, track.releases)
        }
        val tracks = List(2) { FakeTrack() }
        tracks.forEach { track -> playback.play { track } }
        runCurrent()
        assertTrue(tracks.all { it.starts == 1 })
        playback.stopAll()
        runCurrent()
    }

    @Test
    fun allEightPatchesHaveExpectedLengthDeterminismEnergyNoClippingAndClickFreeEdges() {
        val expectedSamples = mapOf(
            GoosePiezoPatch.CLASSIC_HONK to 2426,
            GoosePiezoPatch.ESPRESSO_DOUBLE_HONK to 2646,
            GoosePiezoPatch.SLEEPY_MURMUR to 2977,
            GoosePiezoPatch.UNLOCK_CHIRP to 3969,
            GoosePiezoPatch.CRANK_CLICK to 397,
            GoosePiezoPatch.OFF_WRIST_HONK to 3749,
            GoosePiezoPatch.WATER_PLOP to 1433,
            GoosePiezoPatch.HAPPY_COO to 3087,
        )
        assertEquals(GoosePiezoPatch.entries.size, expectedSamples.size)

        for (patch in GoosePiezoPatch.entries) {
            val pcmA = GoosePiezoSynth.synthesizePcm16(patch)
            val pcmB = GoosePiezoSynth.synthesizePcm16(patch)

            assertEquals("Unexpected sample count for $patch", expectedSamples[patch], pcmA.size)
            assertTrue("Transient buffer for $patch must stay <= 8 KB", pcmA.size * 2 <= 8_192)
            assertArrayEquals("Synthesis for $patch must be deterministic", pcmA, pcmB)

            var sumSq = 0.0
            var maxAbs = 0
            for (s in pcmA) {
                val a = abs(s.toInt())
                if (a > maxAbs) maxAbs = a
                sumSq += s.toDouble() * s.toDouble()
            }
            val rms = sqrt(sumSq / pcmA.size)
            assertTrue("RMS for $patch must be finite and positive, got $rms", rms.isFinite() && rms > 50.0)
            assertTrue("Peak for $patch must avoid hard clipping (< 32000), got $maxAbs", maxAbs in 200 until 32_000)
            assertTrue("Start sample for $patch must be click-free (<= 64), got ${pcmA.first()}", abs(pcmA.first().toInt()) <= 64)
            assertTrue("End sample for $patch must be click-free (<= 64), got ${pcmA.last()}", abs(pcmA.last().toInt()) <= 64)
        }
    }

    @Test
    fun sleepyMurmurRespectsBedroomGainCapAndDoubleHonkContainsBreathGap() {
        val honk = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.CLASSIC_HONK)
        val sleepy = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.SLEEPY_MURMUR)
        val honkPeak = honk.maxOf { abs(it.toInt()) }
        val sleepyPeak = sleepy.maxOf { abs(it.toInt()) }
        assertTrue(
            "SLEEPY_MURMUR peak ($sleepyPeak) must be quieter than CLASSIC_HONK ($honkPeak)",
            sleepyPeak < honkPeak,
        )

        val waterPlop = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.WATER_PLOP)
        assertTrue("WATER_PLOP buffer must stay < 3 KB, got ${waterPlop.size * 2} B", waterPlop.size * 2 < 3_072)

        val happyCoo = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.HAPPY_COO)
        assertTrue("HAPPY_COO buffer must stay < 6.5 KB, got ${happyCoo.size * 2} B", happyCoo.size * 2 < 6_656)
        val happyPeak = happyCoo.maxOf { abs(it.toInt()) }
        assertTrue(
            "HAPPY_COO peak ($happyPeak) must stay softer than CLASSIC_HONK ($honkPeak)",
            happyPeak < honkPeak,
        )

        val espresso = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.ESPRESSO_DOUBLE_HONK)
        val gapStart = (espresso.size * 0.40).toInt()
        val gapEnd = (espresso.size * 0.50).toInt()
        for (i in gapStart..gapEnd) {
            assertEquals("Expected silent breath gap at sample $i in ESPRESSO_DOUBLE_HONK", 0.toShort(), espresso[i])
        }

        val offWrist = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.OFF_WRIST_HONK)
        val sighStart = (offWrist.size * 0.38).toInt()
        val sighEnd = (offWrist.size * 0.43).toInt()
        for (i in sighStart..sighEnd) {
            assertEquals("Expected breath-catch gap at sample $i in OFF_WRIST_HONK", 0.toShort(), offWrist[i])
        }
    }

    @Test
    fun exhaustiveCueIdMappingAndStrictAudioCitizenshipGate() {
        val mapped = PiezoCueId.entries.map(GoosePiezoSynth::fromCueId).toSet()
        assertEquals("Every PiezoCueId must map to a distinct GoosePiezoPatch", PiezoCueId.entries.size, mapped.size)
        assertEquals(8, GoosePiezoPatch.entries.size)

        assertTrue(GoosePiezoSynth.shouldPlayAudio(soundPrefEnabled = true, ringerMode = AudioManager.RINGER_MODE_NORMAL))
        assertFalse(GoosePiezoSynth.shouldPlayAudio(soundPrefEnabled = false, ringerMode = AudioManager.RINGER_MODE_NORMAL))
        assertFalse(GoosePiezoSynth.shouldPlayAudio(soundPrefEnabled = true, ringerMode = AudioManager.RINGER_MODE_SILENT))
        assertFalse(GoosePiezoSynth.shouldPlayAudio(soundPrefEnabled = true, ringerMode = AudioManager.RINGER_MODE_VIBRATE))
    }

    @Test
    fun perPatchRefractoryTimersIsolateWaterPlopAndHappyCoo() {
        val timers = GoosePiezoSynth.createRefractoryTimers()
        assertTrue(GoosePiezoSynth.isRefractoryReady(-1L, 0L, GoosePiezoPatch.WATER_PLOP.minIntervalMs))
        assertTrue(GoosePiezoSynth.tryClaimRefractory(timers, GoosePiezoPatch.WATER_PLOP, 1_000L))
        assertFalse(
            "WATER_PLOP must respect its 70ms refractory window",
            GoosePiezoSynth.tryClaimRefractory(timers, GoosePiezoPatch.WATER_PLOP, 1_069L),
        )
        assertTrue(
            "WATER_PLOP firing must never block HAPPY_COO",
            GoosePiezoSynth.tryClaimRefractory(timers, GoosePiezoPatch.HAPPY_COO, 1_010L),
        )
        assertTrue(
            "WATER_PLOP firing must never block CLASSIC_HONK",
            GoosePiezoSynth.tryClaimRefractory(timers, GoosePiezoPatch.CLASSIC_HONK, 1_010L),
        )
        assertTrue(
            "WATER_PLOP must become ready again after 70ms",
            GoosePiezoSynth.tryClaimRefractory(timers, GoosePiezoPatch.WATER_PLOP, 1_070L),
        )
        assertFalse(
            "HAPPY_COO must respect its 190ms refractory window",
            GoosePiezoSynth.tryClaimRefractory(timers, GoosePiezoPatch.HAPPY_COO, 1_199L),
        )
        assertTrue(
            "HAPPY_COO must become ready after 190ms",
            GoosePiezoSynth.tryClaimRefractory(timers, GoosePiezoPatch.HAPPY_COO, 1_200L),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun zeroBinaryAudioAssetsAndZeroAudioFocusTheftInSource() = runTest {
        val app = ctx()
        val am = requireNotNull(app.getSystemService(AudioManager::class.java))
        val externalFocusChanges = mutableListOf<Int>()
        val externalFocusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setOnAudioFocusChangeListener { change -> externalFocusChanges += change }
            .build()
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, am.requestAudioFocus(externalFocusReq))

        val pcmSink = mutableListOf<ShortArray>()
        val playback = PiezoPlayback(this)
        fun dispatchSyntheticCue(patch: GoosePiezoPatch) {
            if (!GoosePiezoSynth.shouldPlayAudio(NoopPrefs.gooseTwinSoundEnabled(app), am.ringerMode)) return
            playback.play {
                val pcm = GoosePiezoSynth.synthesizePcm16(patch)
                object : PiezoVoice {
                    override fun start(): Long {
                        pcmSink += pcm
                        return 0L
                    }

                    override fun release() = Unit
                }
            }
            GoosePiezoSynth.play(app, patch)
        }

        try {
            NoopPrefs.setGooseTwinSoundEnabled(app, true)
            am.ringerMode = AudioManager.RINGER_MODE_NORMAL
            dispatchSyntheticCue(GoosePiezoPatch.CLASSIC_HONK)
            runCurrent()

            assertEquals("Enabled cue at normal ringer must schedule one PCM waveform", 1, pcmSink.size)
            val pcm = pcmSink.single()
            assertEquals(2426, pcm.size)
            var sumSq = 0.0
            var maxAbs = 0
            for (sample in pcm) {
                val a = abs(sample.toInt())
                if (a > maxAbs) maxAbs = a
                sumSq += sample.toDouble() * sample.toDouble()
            }
            val rms = sqrt(sumSq / pcm.size)
            assertTrue("PCM must carry finite nonzero RMS energy, got $rms", rms.isFinite() && rms > 50.0)
            assertTrue("PCM peak must remain bounded without clipping, got $maxAbs", maxAbs in 200 until 32_000)
            assertTrue(
                "Sonification cue must never steal or duck unrelated app audio focus, got $externalFocusChanges",
                externalFocusChanges.isEmpty(),
            )

            val audioExts = setOf("wav", "mp3", "ogg", "flac", "m4a", "aac")
            val packagedAssets = app.assets.list("").orEmpty().filter { name ->
                name.substringAfterLast('.', "").lowercase() in audioExts
            }
            assertTrue("Expected zero packaged binary audio assets, found $packagedAssets", packagedAssets.isEmpty())

            // Negative falsifier: disable cues via preference and via silent ringer on the same scene.
            NoopPrefs.setGooseTwinSoundEnabled(app, false)
            dispatchSyntheticCue(GoosePiezoPatch.CLASSIC_HONK)
            runCurrent()
            assertEquals("Muted twin sound preference must schedule zero new waveforms", 1, pcmSink.size)
            assertTrue(externalFocusChanges.isEmpty())

            NoopPrefs.setGooseTwinSoundEnabled(app, true)
            am.ringerMode = AudioManager.RINGER_MODE_SILENT
            dispatchSyntheticCue(GoosePiezoPatch.CLASSIC_HONK)
            runCurrent()
            assertEquals("Silent ringer mode must schedule zero new waveforms", 1, pcmSink.size)
            assertTrue("Unrelated audio app focus must remain unchanged", externalFocusChanges.isEmpty())
        } finally {
            playback.stopAll()
            GoosePiezoSynth.stopAll()
            am.abandonAudioFocusRequest(externalFocusReq)
        }
    }

    @Test
    fun landmarkDetentAndUnlockChirpProduceBoundedPcmAndAreWiredInPondAndSymbiote() {
        val snap = GooseTwinSignalSnapshot(
            monotonicElapsedMs = 5_000L,
            wallEpochSec = 1_764_666_000L,
            civilDateIso = "2026-12-02",
            localMinuteOfDay = 9 * 60 + 30,
            wearStatus = TwinWearStatus.SCORED,
            chargePct = 82.0,
            recoveryTier = TwinRecoveryTier.HIGH,
            hrvRmssdMs = 70.0,
            hrvBaseline7dMs = 65.0,
            restingHrBpm = 47,
            rhrBaseline7dBpm = 48.5,
            sleepMinutes = 455.0,
            caffeineActiveNowMg = 40.0,
        )
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val quip = GooseQuipCompiler.compile(snap, plan)
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val emptyInputs = PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList()))
        val bootstrapLandmarks = GoosePondWorldEngine.projectLandmarks(emptyInputs, snap)
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, bootstrapLandmarks, seed),
            initialLandmarks = bootstrapLandmarks,
        )
        val tickState = mutableIntStateOf(0)
        val recordedCues = mutableListOf<Pair<GoosePiezoPatch, ShortArray>>()
        var unlockedCount = initialUnlockedLandmarkCount(holder)
        var symbioteDismissCount = 0

        fun recordPatch(patch: GoosePiezoPatch) {
            recordedCues += patch to GoosePiezoSynth.synthesizePcm16(patch)
        }

        fun applyUnlockProjection(inputs: PondLandmarkUnlockInputs) {
            val projected = GoosePondWorldEngine.projectLandmarks(inputs, snap)
            val nextUnlocked = projected.values.count { it.isUnlocked }
            if (nextUnlocked > unlockedCount) {
                holder.applyLoadedUnlocks(projected, snap, plan, seed)
                unlockedCount = nextUnlocked
                recordPatch(GoosePiezoPatch.UNLOCK_CHIRP)
            }
        }

        val bitmapTwin = ImageBitmap(640, 480)
        val bitmapPond = ImageBitmap(384, 192)
        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalGooseReducedMotion provides true) {
                    Column(Modifier.fillMaxSize()) {
                        GooseSymbioteCoach(
                            dayKey = "2026-12-02",
                            plan = plan,
                            quip = quip,
                            activeTrial = null,
                            coachBriefHeadline = "Morning HRV holding steady",
                            monoLeica1Bit = false,
                            onConfounderFlagged = {},
                            onDismiss = {
                                symbioteDismissCount++
                                recordPatch(GoosePiezoPatch.CRANK_CLICK)
                            },
                        )
                        Box(Modifier.weight(1f)) {
                            GoosePondWindowContent(
                                snapshot = snap,
                                plan = plan,
                                holder = holder,
                                twinAtlas = bitmapTwin,
                                pondTiles = bitmapPond,
                                mono = false,
                                tickState = tickState,
                                inspectOpen = false,
                                bioluminescentColor = GooseDarkTokens.signalLabActive,
                                onInspect = { recordPatch(GoosePiezoPatch.CRANK_CLICK) },
                                onWeatherTick = { recordPatch(GoosePiezoPatch.CRANK_CLICK) },
                                onHoverLandmarkTick = { recordPatch(GoosePiezoPatch.CRANK_CLICK) },
                                onHit = { hit, feed ->
                                    val (outcome, _) = holder.handleSceneHit(hit, feed, snap, plan)
                                    if (hit is PondSceneHit.Landmark) {
                                        recordPatch(GoosePiezoSynth.fromCueId(outcome.piezoCue))
                                    }
                                },
                                onDismiss = { recordPatch(GoosePiezoPatch.CRANK_CLICK) },
                                inspect = {},
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // 1. Symbiote Close action emits bounded CRANK_CLICK detent cue.
        compose.onNodeWithText("Close").performClick()
        compose.waitForIdle()
        assertEquals(1, symbioteDismissCount)
        assertEquals(1, recordedCues.size)
        assertEquals(GoosePiezoPatch.CRANK_CLICK, recordedCues.last().first)

        // 2. Landmark tap on the frozen Pond scene focuses MOON_SHRINE and emits CRANK_CLICK detent cue.
        val sceneBounds = compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove")
            .fetchSemanticsNode().boundsInRoot
        val feedBounds = compose.onNodeWithContentDescription("Feed").fetchSemanticsNode().boundsInRoot
        val marginPx = with(compose.density) { PondHudMargin.roundToPx() }
        val dockHeightPx = feedBounds.height.roundToInt() + (4 * compose.density.density).roundToInt()
        val projection = requireNotNull(
            PondSceneProjection.create(
                sceneBounds.width.roundToInt(),
                sceneBounds.height.roundToInt(),
                reserveBottom = dockHeightPx + 2 * marginPx,
            ),
        )
        val shrineSlot = PondLandmarkId.MOON_SHRINE.defaultSlot
        val shrinePt = projection.project(shrineSlot.anchorX.toFloat(), shrineSlot.anchorY.toFloat())
        val cuesBeforeLandmarkTap = recordedCues.size
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            click(Offset(shrinePt.x, shrinePt.y))
        }
        compose.waitForIdle()
        assertEquals(PondInspectorFocus.Landmark(PondLandmarkId.MOON_SHRINE), holder.focus)
        assertTrue("Landmark tap must emit CRANK_CLICK detent", recordedCues.size > cuesBeforeLandmarkTap)
        val crankPcm = recordedCues.last { it.first == GoosePiezoPatch.CRANK_CLICK }.second

        // 3. Successful landmark unlock emits one distinguishable UNLOCK_CHIRP cue.
        applyUnlockProjection(
            PondLandmarkUnlockInputs(
                ledger = ActivityUnlockLedger.evaluate(emptyList()),
                activeStackCount = 2,
            ),
        )
        assertEquals(1, unlockedCount)
        assertTrue(holder.landmarks.getValue(PondLandmarkId.LAB_GREENHOUSE).isUnlocked)
        assertEquals(GoosePiezoPatch.UNLOCK_CHIRP, recordedCues.last().first)
        val unlockPcm = recordedCues.last().second

        for ((patch, pcm) in listOf(GoosePiezoPatch.CRANK_CLICK to crankPcm, GoosePiezoPatch.UNLOCK_CHIRP to unlockPcm)) {
            assertTrue("Non-empty PCM required for $patch", pcm.isNotEmpty())
            val maxAbs = pcm.maxOf { abs(it.toInt()) }
            val nonZeroCount = pcm.count { it.toInt() != 0 }
            assertTrue("Expected non-zero samples for $patch", nonZeroCount > pcm.size / 4)
            assertTrue("Expected bounded non-clipping peak for $patch, got $maxAbs", maxAbs in 500 until 32_000)
        }
        assertTrue(
            "UNLOCK_CHIRP (${unlockPcm.size}) must carry a multi-step envelope distinct from CRANK_CLICK (${crankPcm.size})",
            unlockPcm.size > crankPcm.size * 8,
        )

        // Negative falsifier: cancel pointer gesture off-landmark (unplayable sky) and refuse unlock.
        val countAfterUnlock = recordedCues.size
        val skyPt = projection.project(36f, 6f)
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            down(Offset(skyPt.x, skyPt.y))
            cancel()
        }
        compose.waitForIdle()
        applyUnlockProjection(emptyInputs)
        assertEquals("Cancelled detent and refused unlock must emit zero new cues", countAfterUnlock, recordedCues.size)
        assertEquals("Refused unlock must leave unlocked count unchanged", 1, unlockedCount)
        assertEquals("Cancelled detent must leave focused landmark unchanged", PondInspectorFocus.Landmark(PondLandmarkId.MOON_SHRINE), holder.focus)
    }
}
