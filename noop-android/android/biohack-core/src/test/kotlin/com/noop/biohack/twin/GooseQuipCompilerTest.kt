package com.noop.biohack.twin

import com.noop.biohack.ConfounderType
import com.noop.biohack.ProtocolState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class GooseQuipCompilerTest {

    // Exact C16 patterns mirrored from GooseNoForgeBounceGuardTest + wellness-bro imperative scanner
    private val bannedPatterns = listOf(
        Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
        Regex("""stage\s+totals\s+stored\s+without""", RegexOption.IGNORE_CASE),
        Regex("""stored\s+locally\s+only""", RegexOption.IGNORE_CASE),
        Regex("""zero\s+cloud\s+upload""", RegexOption.IGNORE_CASE),
        Regex("""prioritize\s+rest\s+and\s+monitor\s+next\s+overnight\s+reading""", RegexOption.IGNORE_CASE),
        Regex("""\bscrub\s+trace\b""", RegexOption.IGNORE_CASE),
        Regex("""sync\s+your\s+strap""", RegexOption.IGNORE_CASE),
        Regex("""wear\s+and\s+sync""", RegexOption.IGNORE_CASE),
        Regex("""\byou\s+should\b""", RegexOption.IGNORE_CASE),
        Regex("""\bmake\s+sure\b""", RegexOption.IGNORE_CASE),
        Regex("""\bprioritize\b""", RegexOption.IGNORE_CASE),
        Regex("""\brecommended\b""", RegexOption.IGNORE_CASE),
        Regex("""\bdon't\s+forget\b""", RegexOption.IGNORE_CASE),
    )

    @Test
    fun cartesianSweepAcrossAll9StatesAnd5VoiceRegistersPassesC16ZeroPreachyCopyGuard() {
        val trialNull: TwinTrialContext? = null
        val trialActive = TwinTrialContext("T-104", "Mg L-Threonate", ProtocolState.ACTIVE_STACK, 8)
        val trialConfounded = TwinTrialContext("T-104", "Mg L-Threonate", ProtocolState.ACTIVE_STACK, 8)

        var compiledCount = 0
        val headSocketVariants = listOf(
            emptyMap(),
            mapOf(SocketSlot.HEAD to TwinPropId.MINING_HEADLAMP_0142),
        )
        for (state in TwinStateId.entries) {
            for (voice in TwinVoiceRegister.entries) {
                for (trialMode in listOf(0, 1, 2)) {
                    for (caffMg in listOf(0.0, 140.0)) {
                        for (sockets in headSocketVariants) {
                            val trial = when (trialMode) {
                                1 -> trialActive
                                2 -> trialConfounded
                                else -> trialNull
                            }
                            val snap = GooseTwinSignalSnapshot(
                                monotonicElapsedMs = 0L,
                                wallEpochSec = 1_800_000_000L,
                                civilDateIso = "2026-12-01",
                                localMinuteOfDay = when {
                                    sockets[SocketSlot.HEAD] == TwinPropId.MINING_HEADLAMP_0142 -> 102 // 01:42
                                    state == TwinStateId.BATEMAN_WIRED_EYE -> 1350
                                    else -> 720
                                },
                                wearStatus = if (state == TwinStateId.OFF_WRIST) TwinWearStatus.OFF_WRIST else TwinWearStatus.SCORED,
                                chargePct = if (state == TwinStateId.SLEEP_LOAF) 28.0 else 84.2,
                                hrvRmssdMs = 74.0,
                                hrvBaseline7dMs = 68.0,
                                liveBpm = if (state == TwinStateId.Z4_Z5_SPRINT) 168 else 64,
                                caffeineActiveNowMg = caffMg,
                                caffeineAtBedtimeMg = if (caffMg > 0.0) 42.0 else 0.0,
                                lastMealEpochSec = 1_799_999_000L,
                                lastMealKcal = 640,
                                sailingAcwr = 1.14,
                                sailingTackCountToday = 14,
                                activeTrial = trial,
                                hasUnseenCoachCue = trialMode == 1,
                                voiceRegister = voice,
                            )
                            val plan = TwinRenderPlan(
                                state = state,
                                species = CritterSpeciesId.STARTER_GOOSE,
                                loop = CoreLoopId.IDLE_PERCH,
                                backdrop = if (state == TwinStateId.SAILING_REGATTA) {
                                    TwinBackdropId.OPEN_WATER_REGATTA
                                } else {
                                    TwinBackdropId.DAY_COVE
                                },
                                framePeriodMs = 0L,
                                sockets = sockets,
                                signalAccent = TwinSignalAccentRole.NONE_COPPER_ONLY,
                                detectedConfounderToFlag = if (trialMode == 2) ConfounderType.ALCOHOL else null,
                                hasConfounderStack = trialMode == 2,
                                piezoCueOnTransition = null,
                            )
                            val quip = GooseQuipCompiler.compile(snap, plan)
                            compiledCount++
                            assertTrue("Quip text must be non-blank", quip.text.isNotBlank())
                            for (rx in bannedPatterns) {
                                assertTrue(
                                    "Banned C16/preachy pattern '${rx.pattern}' matched in '${quip.text}' ($state/$voice)",
                                    !rx.containsMatchIn(quip.text),
                                )
                            }
                        }
                    }
                }
            }
        }
        assertEquals(540, compiledCount)
    }

    @Test
    fun quipsPinLocaleUsTabularFormattingEvenUnderGermanDefaultLocale() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val snap = GooseTwinSignalSnapshot(
                monotonicElapsedMs = 0L,
                wallEpochSec = 1_800_000_000L,
                civilDateIso = "2026-12-01",
                localMinuteOfDay = 855, // 14:15
                chargePct = 84.2,
                hrvRmssdMs = 74.0,
                hrvBaseline7dMs = 68.0,
                caffeineActiveNowMg = 184.6,
                caffeineAtBedtimeMg = 38.4,
                sailingAcwr = 1.14,
            )

            val sailQuip = GooseQuipCompiler.compile(
                snap,
                TwinRenderPlan(
                    state = TwinStateId.SAILING_REGATTA,
                    species = CritterSpeciesId.STARTER_GOOSE,
                    loop = CoreLoopId.WADDLE,
                    backdrop = TwinBackdropId.OPEN_WATER_REGATTA,
                    framePeriodMs = 200L,
                    sockets = emptyMap(),
                    signalAccent = TwinSignalAccentRole.RECOVERY_TIER,
                    detectedConfounderToFlag = null,
                    hasConfounderStack = false,
                    piezoCueOnTransition = null,
                ),
            )
            assertTrue("Expected Locale.US dot decimal in '${sailQuip.text}'", sailQuip.text.contains("ACWR 1.14"))
            assertEquals(QuipPortal.SAILING_TELEMETRY, sailQuip.portal)

            val caffQuip = GooseQuipCompiler.compile(
                snap,
                TwinRenderPlan(
                    state = TwinStateId.CAFFEINE_PEAK,
                    species = CritterSpeciesId.STARTER_GOOSE,
                    loop = CoreLoopId.WADDLE,
                    backdrop = TwinBackdropId.DAY_COVE,
                    framePeriodMs = 166L,
                    sockets = emptyMap(),
                    signalAccent = TwinSignalAccentRole.RECOVERY_TIER,
                    detectedConfounderToFlag = null,
                    hasConfounderStack = false,
                    piezoCueOnTransition = null,
                ),
            )
            assertTrue("Expected rounded 185 mg in '${caffQuip.text}'", caffQuip.text.contains("185 mg"))
            assertEquals(QuipPortal.PK_BODY_LOAD, caffQuip.portal)

            val idleQuip = GooseQuipCompiler.compile(
                snap.copy(caffeineActiveNowMg = 0.0),
                TwinRenderPlan(
                    state = TwinStateId.IDLE_PERCH,
                    species = CritterSpeciesId.STARTER_GOOSE,
                    loop = CoreLoopId.IDLE_PERCH,
                    backdrop = TwinBackdropId.DAY_COVE,
                    framePeriodMs = 0L,
                    sockets = emptyMap(),
                    signalAccent = TwinSignalAccentRole.RECOVERY_TIER,
                    detectedConfounderToFlag = null,
                    hasConfounderStack = false,
                    piezoCueOnTransition = null,
                ),
            )
            assertTrue("Expected 'Charge 84%' in '${idleQuip.text}'", idleQuip.text.contains("Charge 84%"))
            assertTrue("Expected '+6 vs 7d' in '${idleQuip.text}'", idleQuip.text.contains("+6 vs 7d"))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun confounderQuipRoutesToOneTapFlagTrialConfounderPortalAndOffWristRefusesMetrics() {
        val snap = GooseTwinSignalSnapshot(
            monotonicElapsedMs = 0L,
            wallEpochSec = 1_800_000_000L,
            civilDateIso = "2026-12-01",
            localMinuteOfDay = 1350, // 22:30
            ethanolActiveDuringSleep = true,
            activeTrial = TwinTrialContext("T-104", "Mg L-Threonate", ProtocolState.ACTIVE_STACK, 10),
        )
        val step = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap)
        val quip = GooseQuipCompiler.compile(snap, step.plan)
        assertEquals(QuipPortal.FLAG_TRIAL_CONFOUNDER, quip.portal)
        assertEquals(ConfounderType.ALCOHOL, quip.actionableConfounder)
        assertTrue(quip.text.contains("T-104"))
        assertTrue(quip.text.contains("Alcohol"))

        // Off-wrist refusal routes to NONE with zero fabricated numbers
        val offSnap = snap.copy(wearStatus = TwinWearStatus.OFF_WRIST, chargePct = null)
        val offStep = GooseTwinStateMachine.evaluate(TwinMachineMemory(), offSnap)
        val offQuip = GooseQuipCompiler.compile(offSnap, offStep.plan)
        assertEquals(QuipPortal.NONE, offQuip.portal)
        assertNull(offQuip.portalBadgeLabel)
        assertTrue(offQuip.text.contains("zero metrics fabricated"))
    }

    @Test
    fun nonFiniteMetricsFailClosedAndNonActiveTrialsDoNotEmitGoggleQuip() {
        val nanSnap = GooseTwinSignalSnapshot(
            monotonicElapsedMs = 0L,
            wallEpochSec = 1_800_000_000L,
            civilDateIso = "2026-12-01",
            localMinuteOfDay = 720,
            chargePct = Double.NaN,
            hrvRmssdMs = Double.NaN,
            hrvBaseline7dMs = Double.POSITIVE_INFINITY,
            sailingAcwr = Double.POSITIVE_INFINITY,
            sailingTackCountToday = 11,
            activeTrial = TwinTrialContext("T-105", "Glycine", ProtocolState.HYPOTHESIS, 1),
        )
        val idleStep = GooseTwinStateMachine.evaluate(TwinMachineMemory(), nanSnap)
        val idleQuip = GooseQuipCompiler.compile(nanSnap, idleStep.plan)
        assertTrue("Expected em-dash fallback for NaN Charge in '${idleQuip.text}'", idleQuip.text.contains("Charge —"))
        assertTrue("Expected em-dash fallback for NaN HRV in '${idleQuip.text}'", idleQuip.text.contains("HRV —"))
        assertTrue("Non-active trial must not emit goggles copy", !idleQuip.text.contains("goggles"))
        assertEquals(QuipPortal.RECOVERY_DETAIL, idleQuip.portal)

        val sailQuip = GooseQuipCompiler.compile(
            nanSnap.copy(chargePct = Double.POSITIVE_INFINITY, sailingActiveNow = true),
            idleStep.plan.copy(state = TwinStateId.SAILING_REGATTA, backdrop = TwinBackdropId.OPEN_WATER_REGATTA),
        )
        assertTrue("Infinite ACWR must fall back to tack count in '${sailQuip.text}'", sailQuip.text.contains("11 tacks"))
        assertTrue(!sailQuip.text.contains("Infinity"))
        assertTrue(!sailQuip.text.contains("NaN"))
        assertTrue(!sailQuip.text.contains("2147483647"))
    }

    @Test
    fun sprintQuipWithoutLiveHeartRateNeverQuotesTheZ4ThresholdAsAReading() {
        val plan = TwinRenderPlan(
            state = TwinStateId.Z4_Z5_SPRINT,
            species = CritterSpeciesId.STARTER_GOOSE,
            loop = CoreLoopId.Z4_Z5_SPRINT,
            backdrop = TwinBackdropId.DAY_COVE,
            framePeriodMs = 0L,
            sockets = emptyMap(),
            signalAccent = TwinSignalAccentRole.NONE_COPPER_ONLY,
            detectedConfounderToFlag = null,
            hasConfounderStack = false,
            piezoCueOnTransition = null,
        )
        for (voice in TwinVoiceRegister.entries.filter { it != TwinVoiceRegister.COBRA_CHICKEN_100 }) {
            val disconnected = GooseTwinSignalSnapshot(
                monotonicElapsedMs = 0L,
                wallEpochSec = 1_800_000_000L,
                civilDateIso = "2026-12-07",
                localMinuteOfDay = 3 * 60 + 17,
                liveBpm = null,
                z4ThresholdBpm = 150,
                voiceRegister = voice,
            )
            val quip = GooseQuipCompiler.compile(disconnected, plan)
            assertTrue("No bpm may be quoted without a live reading ($voice): '${quip.text}'", !Regex("""\d+\s*bpm""", RegexOption.IGNORE_CASE).containsMatchIn(quip.text))
            assertTrue("Threshold must not masquerade as a reading ($voice): '${quip.text}'", !quip.text.contains("150"))

            val live = GooseQuipCompiler.compile(disconnected.copy(liveBpm = 168), plan)
            assertTrue("Live bpm must be quoted when streamed ($voice): '${live.text}'", live.text.contains("168"))
        }
    }

    @Test
    fun sprintQuipBelowTheThresholdReportsTheLiveBpmWithoutClaimingZone4() {
        val plan = TwinRenderPlan(
            state = TwinStateId.Z4_Z5_SPRINT,
            species = CritterSpeciesId.STARTER_GOOSE,
            loop = CoreLoopId.Z4_Z5_SPRINT,
            backdrop = TwinBackdropId.DAY_COVE,
            framePeriodMs = 0L,
            sockets = emptyMap(),
            signalAccent = TwinSignalAccentRole.NONE_COPPER_ONLY,
            detectedConfounderToFlag = null,
            hasConfounderStack = false,
            piezoCueOnTransition = null,
        )
        val z4 = 152
        for (voice in TwinVoiceRegister.entries.filter { it != TwinVoiceRegister.COBRA_CHICKEN_100 }) {
            val easing = GooseTwinSignalSnapshot(
                monotonicElapsedMs = 0L,
                wallEpochSec = 1_800_000_000L,
                civilDateIso = "2026-12-07",
                localMinuteOfDay = 18 * 60,
                liveBpm = z4 - 5,
                z4ThresholdBpm = z4,
                voiceRegister = voice,
            )
            val text = GooseQuipCompiler.compile(easing, plan).text
            assertTrue("Live bpm must be quoted ($voice): '$text'", text.contains("${z4 - 5}"))
            for (claim in listOf("exceeded", ">=", "Z4+", "Zone 4+", "$z4")) {
                assertTrue("'$claim' claimed below threshold ($voice): '$text'", !text.contains(claim))
            }
        }
    }
}
