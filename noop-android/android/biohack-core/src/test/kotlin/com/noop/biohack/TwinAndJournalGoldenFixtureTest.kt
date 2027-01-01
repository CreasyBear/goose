package com.noop.biohack

import com.noop.biohack.GoldenJson.doc
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.ArchiveDayRecord
import com.noop.biohack.twin.ArchiveWorkoutInput
import com.noop.biohack.twin.CritterSpeciesId
import com.noop.biohack.twin.EquippedTwinCosmetics
import com.noop.biohack.twin.GoosePondAtlasLut
import com.noop.biohack.twin.GoosePondBackdropRaster
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseQuipCompiler
import com.noop.biohack.twin.GooseTwinAtlasLut
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PondBackdropTile
import com.noop.biohack.twin.PondInspectorFocus
import com.noop.biohack.twin.PondLandmarkHitBox
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkStatus
import com.noop.biohack.twin.PondLandmarkTile
import com.noop.biohack.twin.PondLandmarkUnlockInputs
import com.noop.biohack.twin.PondNocturnalCameo
import com.noop.biohack.twin.PondSceneHit
import com.noop.biohack.twin.PondScenePoint
import com.noop.biohack.twin.PondSceneProjection
import com.noop.biohack.twin.PondSceneRect
import com.noop.biohack.twin.PondSpriteTile
import com.noop.biohack.twin.PondTapOutcome
import com.noop.biohack.twin.PondWorldState
import com.noop.biohack.twin.SchmittHysteresisResolver
import com.noop.biohack.twin.SpeciationLineage
import com.noop.biohack.twin.TwinAmbientFx
import com.noop.biohack.twin.TwinBackdrop
import com.noop.biohack.twin.TwinBackdropId
import com.noop.biohack.twin.TwinBaseAnim
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinModality
import com.noop.biohack.twin.TwinProp
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinQuip
import com.noop.biohack.twin.TwinRecoveryTier
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinStateId
import com.noop.biohack.twin.TwinTrialContext
import com.noop.biohack.twin.TwinVoiceRegister
import com.noop.biohack.twin.TwinWearStatus
import com.noop.biohack.twin.UnlockLedgerEvaluation
import com.noop.biohack.twin.WorkoutProvenanceResult
import com.noop.biohack.twin.WorkoutProvenanceVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.random.Random

/**
 * R6-01b-6b golden fixtures for the Swift `GooseBiohack/Twin` and `GooseBiohack/Journal` ports, computed by the real
 * Kotlin code and written to `noop-android/Tools/parity_cases/biohack_twin/`. Every input is synthetic (seeded
 * `kotlin.random.Random`, invented phrases), and each case carries its inputs so Swift never needs the generator.
 *
 * Regenerate: `GOOSE_WRITE_TWIN_GOLDEN=1 ./gradlew -p noop-android/android :biohack-core:test --tests '*TwinAndJournalGolden*'`.
 * Without the variable the committed fixtures are checked against the Kotlin code by parsed value ([GoldenJson]).
 * Encoding: [GoldenJson.j]; `Float`s are raw bits; enums are names; sets are lists in declaration order.
 */
class TwinAndJournalGoldenFixtureTest {

    @Test
    fun goldenFixtures() {
        val dir = GoldenJson.dir("biohack_twin")
        GoldenJson.writeOrVerify(
            dir,
            "GOOSE_WRITE_TWIN_GOLDEN",
            linkedMapOf("twin_golden.json" to twinFixture()),
        )
        verifyJournalAndSailingParserContractAgainstCommittedGolden(File(dir, "journal_sailing_golden.json"))
    }

    @Test
    fun parserCaffeineAssessorBoundaryAndNullBedtimeForwardingContract() {
        val date = LocalDate.of(2026, 10, 4)
        val zone = ZoneOffset.UTC
        val bedtime = date.atTime(22, 15).toEpochSecond(zone)

        // 1. Null plannedBedtimeEpochSec never invokes caffeineAssessor
        var nullBedtimeCalls = 0
        val noBedtimeDraft = JournalSentenceParser.parse(
            sentence = "300mg caffeine before noon",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = null,
            caffeineAssessor = { _, _ ->
                nullBedtimeCalls++
                error("caffeineAssessor must not be called when plannedBedtimeEpochSec is null")
            },
        )
        assertEquals(0, nullBedtimeCalls)
        assertEquals(1, noBedtimeDraft.caffeineDoses.size)
        assertFalse(
            noBedtimeDraft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }.answeredYes,
        )

        // 2. Exact 50.0 mg caution threshold boundary (49.99 mg -> false, 50.0 mg -> true) driven purely by assessor output
        val belowThresholdDraft = JournalSentenceParser.parse(
            sentence = "300mg caffeine before noon",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime,
            caffeineAssessor = { doses, _ ->
                CaffeineBedtimeAssessment(49.99, doses.sumOf { it.doseMg }, CaffeineRiskTier.LOW, 12.25, "below caution")
            },
        )
        assertFalse(
            belowThresholdDraft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }.answeredYes,
        )

        val atThresholdDraft = JournalSentenceParser.parse(
            sentence = "300mg caffeine before noon",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime,
            caffeineAssessor = { doses, _ ->
                CaffeineBedtimeAssessment(50.0, doses.sumOf { it.doseMg }, CaffeineRiskTier.MODERATE, 12.25, "at caution")
            },
        )
        assertTrue(
            atThresholdDraft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }.answeredYes,
        )
    }

    private fun <E : Enum<E>> sorted(set: Collection<E>): List<String> = set.sortedBy { it.ordinal }.map { it.name }

    // ---- encoders --------------------------------------------------------------------------------------------------

    private fun snapJson(s: GooseTwinSignalSnapshot): Map<String, Any?> = linkedMapOf(
        "monotonicElapsedMs" to s.monotonicElapsedMs, "wallEpochSec" to s.wallEpochSec, "civilDateIso" to s.civilDateIso,
        "localMinuteOfDay" to s.localMinuteOfDay, "plannedBedtimeMinuteOfDay" to s.plannedBedtimeMinuteOfDay,
        "inSleepWindow" to s.inSleepWindow, "wearStatus" to s.wearStatus, "chargePct" to s.chargePct,
        "recoveryTier" to s.recoveryTier, "hrvRmssdMs" to s.hrvRmssdMs, "hrvBaseline7dMs" to s.hrvBaseline7dMs,
        "restingHrBpm" to s.restingHrBpm, "rhrBaseline7dBpm" to s.rhrBaseline7dBpm, "sleepMinutes" to s.sleepMinutes,
        "dayStrain" to s.dayStrain, "feverFlagged" to s.feverFlagged, "liveBpm" to s.liveBpm, "z4ThresholdBpm" to s.z4ThresholdBpm,
        "activeWorkoutModality" to s.activeWorkoutModality, "activeWorkoutZone" to s.activeWorkoutZone,
        "breathPacerActive" to s.breathPacerActive, "lastBreathCompletedEpochSec" to s.lastBreathCompletedEpochSec,
        "caffeineActiveNowMg" to s.caffeineActiveNowMg, "caffeineAtBedtimeMg" to s.caffeineAtBedtimeMg,
        "ethanolActiveDuringSleep" to s.ethanolActiveDuringSleep, "lastMealEpochSec" to s.lastMealEpochSec,
        "lastMealKcal" to s.lastMealKcal, "restModeActive" to s.restModeActive, "sailingActiveNow" to s.sailingActiveNow,
        "verifiedTodayModalities" to sorted(s.verifiedTodayModalities), "sailingTackCountToday" to s.sailingTackCountToday,
        "sailingAcwr" to s.sailingAcwr,
        "activeTrial" to s.activeTrial?.let {
            linkedMapOf("trialId" to it.trialId, "compoundName" to it.compoundName, "state" to it.state,
                "activeDayNumber" to it.activeDayNumber, "logged" to sorted(it.loggedConfoundersToday))
        },
        "latestFalsifiedTrialId" to s.latestFalsifiedTrialId, "hasUnseenCoachCue" to s.hasUnseenCoachCue,
        "voiceRegister" to s.voiceRegister, "honkTapImpulseId" to s.honkTapImpulseId, "chimeraSecondary" to s.chimeraSecondary,
        "species" to s.cosmetics.species, "gearMask" to s.cosmetics.unlockedGearMask,
        "headPin" to s.cosmetics.pinnedHeadOverride, "mountPin" to s.cosmetics.pinnedMountOverride,
    )

    private fun memJson(m: TwinMachineMemory): List<Any?> = listOf(
        m.committedState, m.stateEnteredAtMs, m.committedBackdrop, m.z4AboveSinceMs, m.z4BelowSinceMs, m.opticalLockSinceMs,
        m.caffeinePeakLatch, m.espressoPropLatch, m.wiredEyeLatch, m.lowChargeLoafLatch, m.postMealLatch, m.greenWaddleLatch,
        m.lastHonkImpulseId, m.honkStartedAtMs,
    )

    private fun planJson(p: TwinRenderPlan): Map<String, Any?> = linkedMapOf(
        "state" to p.state, "species" to p.species, "loop" to p.loop, "backdrop" to p.backdrop, "framePeriodMs" to p.framePeriodMs,
        "sockets" to p.sockets.entries.sortedBy { it.key.ordinal }.map { listOf(it.key.name, it.value.name) },
        "eyeOverlay" to p.eyeOverlay, "stackedProps" to sorted(p.stackedProps), "signalAccent" to p.signalAccent,
        "confounder" to p.detectedConfounderToFlag, "hasConfounderStack" to p.hasConfounderStack,
        "piezoCue" to p.piezoCueOnTransition, "honkBurstActive" to p.honkBurstActive, "offWristSignLabel" to p.offWristSignLabel,
    )

    private fun quipJson(q: TwinQuip): List<Any?> = listOf(q.text, q.portal, q.portalBadgeLabel, q.actionableConfounder)

    private fun workoutJson(w: ArchiveWorkoutInput): Map<String, Any?> = linkedMapOf(
        "sport" to w.sport, "source" to w.source, "start" to w.startEpochSec, "end" to w.endEpochSec, "durationSec" to w.durationSec,
        "avgHr" to w.avgHr, "maxHr" to w.maxHr, "strain" to w.strain, "distanceMeters" to w.distanceMeters,
        "hasZonesJson" to w.hasZonesJson, "hasRoutePolyline" to w.hasRoutePolyline, "hrSampleCoverage" to w.hrSampleCoverage,
        "hrStdDevBpm" to w.hrStdDevBpm, "hasSailingTelemetryReport" to w.hasSailingTelemetryReport,
    )

    private fun evidenceJson(e: EvidenceEntry): Map<String, Any?> = linkedMapOf(
        "evidenceId" to e.evidenceId, "verdict" to e.verdict, "adherencePct" to e.adherencePct,
        "confounderOverlapPct" to e.confounderOverlapPct, "baselineCount" to e.effect.baselineCount,
        "activeCount" to e.effect.activeCount,
    )

    private fun dayJson(d: ArchiveDayRecord): Map<String, Any?> = linkedMapOf(
        "civilDateIso" to d.civilDateIso, "wristValid" to d.wristValid, "chargePct" to d.chargePct, "hrvRmssdMs" to d.hrvRmssdMs,
        "sleepMinutes" to d.sleepMinutes, "editedSleep" to d.editedSleep, "sleepHrCoverage" to d.sleepHrCoverage,
        "dayStrain" to d.dayStrain, "restModeHonored" to d.restModeHonored, "bedtimeCaffeineMg" to d.bedtimeCaffeineMg,
        "hasConfirmedPkDose" to d.hasConfirmedPkDose, "awake01to05Excursion" to d.awake01to05Excursion,
        "activeTrialPhase" to d.activeTrialPhase, "evidence" to d.auditedEvidenceEntries.map(::evidenceJson),
        "sailingLoadScore" to d.sailingLoadScore, "workouts" to d.workouts.map(::workoutJson),
    )

    private fun ledgerJson(e: UnlockLedgerEvaluation): Map<String, Any?> = linkedMapOf(
        "daysScanned" to e.daysScanned, "wornDaysCount" to e.wornDaysCount, "lifetimeXp" to e.lifetimeXp, "level" to e.level,
        "unlockedGearMask" to e.unlockedGearMask,
        "firstUnlocked" to e.firstUnlockedDateByProp.entries.map { listOf(it.key.name, it.value) },
        "counts" to listOf(e.verifiedSailingDays, e.verifiedRunningDays, e.verifiedCyclingDays, e.verifiedTriathlonDays,
            e.verifiedStrengthDays, e.honoredRestDays, e.verifiedSleepNights, e.confirmedPkDays, e.popperNullVerdictCount,
            e.confirmedTrialCount),
    )

    private fun stateJson(s: PondWorldState): List<Any?> = listOf(
        s.tick, s.gooseX, s.gooseY, s.targetX, s.targetY, s.facingDir, s.mode, s.modeTicksRemaining, s.activeLoop, s.isSwimming,
        s.nearLandmark, s.tapRippleX, s.tapRippleY, s.tapRippleTicksLeft, s.dinghyX, s.dinghyY, s.dinghyDir, s.cameoSpecies,
        s.cameoX, s.cameoY, s.cameoFacingDir, s.cameoFieldNote, s.hasCompanionFrog, s.companionFrogX, s.companionFrogY,
    )

    private fun focusJson(f: PondInspectorFocus): String = when (f) {
        PondInspectorFocus.Goose -> "GOOSE"
        PondInspectorFocus.Cameo -> "CAMEO"
        is PondInspectorFocus.Landmark -> "LANDMARK:${f.id.name}"
    }

    private fun outcomeJson(o: PondTapOutcome): List<Any?> = listOf(stateJson(o.state), o.targetKind, focusJson(o.focus), o.piezoCue)

    // ---- synthetic inputs -------------------------------------------------------------------------------------------

    private fun Random.chance(pct: Int) = nextInt(100) < pct
    private fun <T> Random.pick(xs: List<T>): T = xs[nextInt(xs.size)]
    private fun <E : Enum<E>> Random.pickEnum(xs: Array<E>): E = xs[nextInt(xs.size)]
    private fun Random.nullable(pct: Int, v: () -> Double): Double? = if (chance(pct)) null else v()

    private val sports = listOf("running", " Running ", "TRAIL RUNNING", "treadmill run", "cycling", "Indoor Cycle", "spinning",
        "triathlon", "multisport", "sailing", "Sailing", "strength", "Strength_Training", "weightlifting", "crossfit", "meditation",
        "breathwork", "pool swim", "rowing", "hiking", "yoga", "", "walking", "biking", "mountain biking")
    private val sources = listOf("manual", "lifting", "LIFTING", "workout-files", "apple-health", "health-connect", "my-whoop", "strap", "gpx")

    private fun randomWorkout(r: Random, dayStart: Long): ArchiveWorkoutInput {
        val start = dayStart + r.nextLong(0, 80_000)
        val duration = r.pick(listOf(r.nextDouble(60.0, 900.0), r.nextDouble(900.0, 4_000.0), r.nextDouble(4_000.0, 12_000.0),
            Double.NaN, 3_600.0))
        val avg = if (r.chance(25)) null else r.nextInt(90, 175)
        return ArchiveWorkoutInput(
            sport = r.pick(sports), source = r.pick(sources), startEpochSec = start,
            endEpochSec = start + (if (duration.isFinite()) duration.toLong() else 1_800L) + r.nextLong(-300, 300),
            durationSec = duration, avgHr = avg, maxHr = if (avg == null || r.chance(15)) null else avg + r.nextInt(0, 30),
            strain = if (r.chance(30)) null else r.pick(listOf(r.nextDouble(0.0, 21.0), -1.0, Double.NaN, 9.5)),
            distanceMeters = if (r.chance(40)) null else r.pick(listOf(r.nextDouble(100.0, 60_000.0), Double.POSITIVE_INFINITY, 0.0)),
            hasZonesJson = r.chance(20), hasRoutePolyline = r.chance(45),
            hrSampleCoverage = r.nullable(50) { r.pick(listOf(r.nextDouble(0.3, 1.0), Double.NaN, 0.65)) },
            hrStdDevBpm = r.nullable(60) { r.pick(listOf(r.nextDouble(0.0, 20.0), Double.NaN, 1.5)) },
            hasSailingTelemetryReport = r.chance(20),
        )
    }

    private fun evidence(r: Random, id: String): EvidenceEntry {
        val metric = r.pickEnum(PrimaryMetric.values())
        return EvidenceEntry(
            evidenceId = id, trialId = "T-$id", hypothesisId = "H-$id", compound = "Compound $id", doseMg = 100.0,
            primaryMetric = metric, expectedDirection = EffectDirection.INCREASE,
            verdict = r.pick(listOf(ProtocolState.NEGATIVE, ProtocolState.CONFIRMED, ProtocolState.INCONCLUSIVE, ProtocolState.CONFOUNDED)),
            effect = BlockBootstrapResult(metric, 1.0, 0.5, 1.5, 0.0, 1.0, r.nextInt(0, 20), r.nextInt(0, 20), 3, 2000, 1.0),
            adherencePct = r.pick(listOf(r.nextDouble(50.0, 100.0), 80.0, Double.NaN)),
            confounderOverlapPct = r.pick(listOf(r.nextDouble(0.0, 50.0), 25.0, Double.NaN)),
            observedConfounders = emptySet(), washoutCleanDays = 3, auditedAtEpochSec = 1_780_000_000L, rationale = "synthetic",
        )
    }

    private fun randomArchive(r: Random, size: Int): List<ArchiveDayRecord> {
        val day0 = LocalDate.of(2026, 1, 1).plusDays(r.nextLong(0, 300))
        val days = (0 until size).map { k ->
            val date = day0.plusDays(r.nextLong(0, size.toLong() + 5))
            val epoch = date.toEpochDay() * 86_400L
            ArchiveDayRecord(
                civilDateIso = date.toString(), wristValid = r.chance(85),
                chargePct = r.nullable(10) { r.pick(listOf(r.nextDouble(5.0, 99.0), Double.NaN, 34.0)) },
                hrvRmssdMs = r.nullable(20) { r.nextDouble(20.0, 120.0) },
                sleepMinutes = r.nullable(10) { r.pick(listOf(r.nextDouble(200.0, 560.0), 420.0, Double.NaN)) },
                editedSleep = r.chance(20), sleepHrCoverage = r.nullable(60) { r.nextDouble(0.4, 1.0) },
                dayStrain = r.pick(listOf(r.nextDouble(0.0, 21.0), 8.0, Double.NaN)), restModeHonored = r.chance(25),
                bedtimeCaffeineMg = r.pick(listOf(r.nextDouble(0.0, 60.0), 20.0, Double.NaN)), hasConfirmedPkDose = r.chance(40),
                awake01to05Excursion = r.chance(8),
                activeTrialPhase = if (r.chance(70)) null else r.pickEnum(ProtocolState.values()),
                auditedEvidenceEntries = if (r.chance(85)) emptyList() else List(r.nextInt(1, 3)) { evidence(r, "E${r.nextInt(6)}") },
                sailingLoadScore = r.pick(listOf(0.0, 0.0, r.nextDouble(0.0, 80.0), Double.NaN)),
                workouts = List(r.pick(listOf(0, 0, 1, 1, 2, 3))) { randomWorkout(r, epoch) }.let { ws ->
                    // a same-day cycling -> running brick every so often
                    if (k % 9 == 4) ws + listOf(
                        ArchiveWorkoutInput("cycling", "strap", epoch + 3_600, epoch + 7_200, 3_600.0, 140, 170, 12.0),
                        ArchiveWorkoutInput("running", "strap", epoch + 7_200 + r.nextLong(0, 3_000), epoch + 9_600, 2_000.0, 150, 175, 9.0),
                    ) else ws
                },
            )
        }
        return days
    }

    private fun ledgerFixture(): List<Any?> = (0 until 6).map { i ->
        val r = Random(0x1ED6E + i)
        val days = randomArchive(r, listOf(3, 12, 25, 40, 18, 33)[i])
        linkedMapOf("days" to days.map(::dayJson), "result" to ledgerJson(ActivityUnlockLedger.evaluate(days)))
    }

    private fun provenanceFixture(): Map<String, Any?> {
        val r = Random(0x9E0F)
        val workouts = List(150) { randomWorkout(r, 1_780_000_000L) to r.pick(listOf(null, 20.0, 33.9, 34.0, 60.0, Double.NaN)) }
        val days = List(30) { List(r.nextInt(0, 4)) { randomWorkout(r, 1_780_000_000L) } + if (it % 3 == 0) listOf(
            ArchiveWorkoutInput("cycling", "strap", 1_780_003_600, 1_780_007_200, 3_600.0, 140, 170, 12.0),
            ArchiveWorkoutInput("running", "strap", 1_780_007_200 + it * 120L, 1_780_010_000, 2_000.0, 150, 175, 9.0),
        ) else emptyList() }
        fun verdict(v: WorkoutProvenanceResult) = when (v) {
            is WorkoutProvenanceResult.Verified -> "VERIFIED:${v.modality}:${v.tierLabel}"
            is WorkoutProvenanceResult.Rejected -> "REJECTED:${v.reason}"
        }
        return linkedMapOf(
            "classify" to sports.map { listOf(it, WorkoutProvenanceVerifier.classifyModality(it)) },
            "verify" to workouts.map { (w, c) -> listOf(workoutJson(w), c, verdict(WorkoutProvenanceVerifier.verify(w, c))) },
            "days" to days.mapIndexed { i, ws ->
                val charge = listOf(null, 30.0, 70.0)[i % 3]
                listOf(ws.map(::workoutJson), charge, sorted(WorkoutProvenanceVerifier.resolveDayModalities(ws, charge)))
            },
            "levelForXp" to listOf(-5L, 0L, 1L, 5L, 6L, 99L, 100L, 1_000L, 9_000L, 10_000L, 225_000L, 10_000_000L, Long.MAX_VALUE)
                .map { listOf(it, ActivityUnlockLedger.levelForXp(it)) },
        )
    }

    private fun randomSnapshot(r: Random, now: Long, wall: Long, minute: Int, caff: Double, bpm: Int?, charge: Double?, honk: Long,
                               date: String): GooseTwinSignalSnapshot {
        val trial = if (r.chance(65)) null else TwinTrialContext(
            trialId = "T-${r.nextInt(1, 9)}", compoundName = r.pick(listOf("Glycine", "Taurine", "L-Theanine")),
            state = r.pickEnum(ProtocolState.values()), activeDayNumber = r.nextInt(1, 30),
            loggedConfoundersToday = ConfounderType.values().filter { r.chance(20) }.toSet(),
        )
        return GooseTwinSignalSnapshot(
            monotonicElapsedMs = now, wallEpochSec = wall, civilDateIso = date, localMinuteOfDay = minute,
            plannedBedtimeMinuteOfDay = r.pick(listOf(1380, 1380, 1100, 1250, 1300, 1439, 30)),
            inSleepWindow = r.chance(12),
            wearStatus = if (r.chance(85)) TwinWearStatus.SCORED else r.pickEnum(TwinWearStatus.values()),
            chargePct = charge, recoveryTier = if (r.chance(40)) null else r.pickEnum(TwinRecoveryTier.values()),
            hrvRmssdMs = r.nullable(25) { r.nextDouble(25.0, 110.0) }, hrvBaseline7dMs = r.nullable(30) { r.nextDouble(30.0, 100.0) },
            restingHrBpm = if (r.chance(25)) null else r.nextInt(42, 70), rhrBaseline7dBpm = r.nullable(30) { r.nextDouble(42.0, 68.0) },
            sleepMinutes = r.nullable(15) { r.pick(listOf(r.nextDouble(200.0, 560.0), 360.0, Double.NaN)) },
            dayStrain = r.nullable(20) { r.pick(listOf(r.nextDouble(0.0, 21.0), 14.5, 16.5, Double.NaN)) },
            feverFlagged = r.chance(10), liveBpm = bpm, z4ThresholdBpm = r.pick(listOf(152, 152, 160, 140)),
            activeWorkoutModality = if (r.chance(75)) null else r.pickEnum(TwinModality.values()),
            activeWorkoutZone = if (r.chance(70)) null else r.nextInt(0, 6), breathPacerActive = r.chance(6),
            lastBreathCompletedEpochSec = if (r.chance(80)) null else wall - r.nextLong(-60, 600),
            caffeineActiveNowMg = caff, caffeineAtBedtimeMg = r.pick(listOf(0.0, 22.0, 28.0, r.nextDouble(0.0, 90.0))),
            ethanolActiveDuringSleep = r.chance(10),
            lastMealEpochSec = if (r.chance(50)) null else wall - r.pick(listOf(r.nextLong(-100, 6_000), 3_599L, 3_600L, 4_499L, 4_500L)),
            lastMealKcal = if (r.chance(40)) null else r.nextInt(0, 1_200), restModeActive = r.chance(10),
            sailingActiveNow = r.chance(8), verifiedTodayModalities = TwinModality.values().filter { r.chance(12) }.toSet(),
            sailingTackCountToday = r.nextInt(0, 40), sailingAcwr = r.nullable(60) { r.pick(listOf(r.nextDouble(0.3, 2.0), 1.005, 1.015, Double.NaN)) },
            activeTrial = trial, latestFalsifiedTrialId = if (r.chance(80)) null else "T-0",
            hasUnseenCoachCue = r.chance(15), voiceRegister = r.pickEnum(TwinVoiceRegister.values()), honkTapImpulseId = honk,
            chimeraSecondary = if (r.chance(70)) null else r.pickEnum(SpeciationLineage.values()),
            cosmetics = EquippedTwinCosmetics(
                species = r.pickEnum(CritterSpeciesId.values()), unlockedGearMask = r.nextLong() and 0x3F_FFFFL,
                pinnedHeadOverride = if (r.chance(70)) null else r.pickEnum(TwinPropId.values()),
                pinnedMountOverride = if (r.chance(70)) null else r.pickEnum(TwinPropId.values()),
            ),
        )
    }

    private fun stateMachineFixture(): List<Any?> = (0 until 4).map { seq ->
        val r = Random(0x5A_25 + seq)
        var mem = TwinMachineMemory()
        var now = 1_000_000L * (seq + 1)
        var wall = 1_780_000_000L + seq * 86_400L
        var minute = r.nextInt(1440)
        var caff = r.nextDouble(0.0, 120.0)
        var bpm = 130 + r.nextInt(30)
        var charge = r.nextDouble(25.0, 75.0)
        var honk = 0L
        val steps = (0 until 30).map {
            now += if (r.nextInt(20) == 0) -r.nextLong(1, 5_000) else r.pick(listOf(r.nextLong(100, 2_000), r.nextLong(2_000, 40_000)))
            wall += r.nextLong(1, 900)
            minute = (minute + r.nextInt(0, 45)) % 1440
            caff = (caff + r.nextDouble(-18.0, 18.0)).coerceIn(0.0, 160.0)
            bpm = (bpm + r.nextInt(-9, 10)).coerceIn(50, 210)
            charge = (charge + r.nextDouble(-2.5, 2.5)).coerceIn(0.0, 100.0)
            if (r.chance(15)) honk += r.nextLong(1, 3)
            val snap = randomSnapshot(r, now, wall, minute, caff, if (r.chance(20)) null else bpm,
                if (r.chance(10)) r.pick(listOf(null, Double.NaN)) else charge, honk, "2026-0${seq + 1}-1${seq}")
            val step = GooseTwinStateMachine.evaluate(mem, snap)
            mem = step.memory
            linkedMapOf("snap" to snapJson(snap), "memory" to memJson(step.memory), "plan" to planJson(step.plan),
                "quip" to quipJson(GooseQuipCompiler.compile(snap, step.plan)))
        }
        linkedMapOf("sequence" to seq, "steps" to steps)
    }

    private fun schmittFixture(): Map<String, Any?> {
        fun bits(xs: List<Boolean>) = xs.joinToString("") { if (it) "1" else "0" }
        val minutes = (0 until 1440 step 5).toList()
        val bedtimes = listOf(0, 60, 1079, 1080, 1200, 1259, 1260, 1300, 1379, 1380, 1439)
        val dwellElapsed = listOf(-1L, 0L, 9_999L, 10_000L, 14_999L, 15_000L, 19_999L, 20_000L, 29_999L, 30_000L, 59_999L, 60_000L,
            299_999L, 300_000L)
        val values = listOf(Double.NaN, Double.NEGATIVE_INFINITY, -1.0, 0.0, 21.9, 22.0, 22.1, 27.9, 28.0, 33.99, 34.0, 35.99, 36.0,
            45.0, 64.0, 65.0, 66.9, 67.0, 85.0, 1e9)
        return linkedMapOf(
            "nightWindow" to bedtimes.map { b ->
                listOf(b, bits(minutes.map { SchmittHysteresisResolver.isInNightPreBedWindow(it, b, false) }),
                    bits(minutes.map { SchmittHysteresisResolver.isInNightPreBedWindow(it, b, true) }))
            },
            "backdrop" to TwinBackdropId.values().flatMap { prev ->
                listOf(false to false, true to false, false to true, true to true).map { (sail, rest) ->
                    listOf(prev, sail, rest, minutes.joinToString("") {
                        SchmittHysteresisResolver.resolveBackdropWithHysteresis(prev, it, sail, rest).ordinal.toString()
                    })
                }
            },
            "dwell" to TwinStateId.values().map { cur ->
                listOf(cur, TwinStateId.values().joinToString("|") { target ->
                    dwellElapsed.joinToString("") {
                        SchmittHysteresisResolver.resolveDwellLockedState(cur, target, 1_000_000L, 1_000_000L + it).ordinal.toString()
                    }
                })
            },
            "dwellElapsed" to dwellElapsed,
            "values" to values,
            "high" to listOf(false, true).map { prev ->
                bits(values.map { SchmittHysteresisResolver.schmittHigh(prev, it, 28.0, 22.0) })
            },
            "low" to listOf(false, true).map { prev ->
                bits(values.map { SchmittHysteresisResolver.schmittLow(prev, it, 34.0, 36.0) })
            },
            "meal" to listOf(null, -1L, 0L, 3_599L, 3_600L, 4_499L, 4_500L, Long.MAX_VALUE).map {
                listOf(it, SchmittHysteresisResolver.schmittMealElapsed(false, it), SchmittHysteresisResolver.schmittMealElapsed(true, it))
            },
        )
    }

    private fun landmarksJson(m: Map<PondLandmarkId, PondLandmarkStatus>): List<Any?> = m.values.map {
        listOf(it.id, it.slot, it.tier, it.isAutoKindled, it.metricSummary, it.plaqueCopy)
    }

    private fun cameoJson(c: PondNocturnalCameo): List<Any?> =
        listOf(c.species, c.x, c.y, c.facingDir, c.fieldNote, c.hasCompanionFrog, c.companionFrogX, c.companionFrogY)

    private fun pondFixture(): List<Any?> = (0 until 8).map { i ->
        val r = Random(0x90_4D + i)
        val ledger = ActivityUnlockLedger.evaluate(randomArchive(r, listOf(0, 4, 20, 45, 12, 60, 8, 30)[i]))
        val inputs = PondLandmarkUnlockInputs(
            ledger = ledger, activeStackCount = r.nextInt(0, 3), trialCount = r.nextInt(0, 3), biomarkerPanelCount = r.nextInt(0, 3),
            sailingSessionCount = r.pick(listOf(0, 0, 3, 7, 12)), hasCustomCaffeineHalfLife = r.chance(30),
        )
        val snap = randomSnapshot(r, 50_000L, 1_780_000_000L + i * 7_919L, r.nextInt(1440), r.nextDouble(0.0, 120.0),
            if (r.chance(30)) null else r.nextInt(60, 180), r.pick(listOf(null, 30.0, 50.0, 70.0, 80.0, r.nextDouble(0.0, 100.0))),
            0L, r.pick(listOf("2026-03-14", "2026-12-31", "2027-02-29", "garbage")))
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seedHex = r.pick(listOf("9e3779b97f4a7c15", "0x00000000deadbeef", "  0XFFFFFFFFFFFFFFFF ", "", "zz", "+1f", "-1",
            "123456789abcdef0123"))
        val seed = GoosePondWorldEngine.parseVaultSeed(seedHex)
        val landmarks = GoosePondWorldEngine.projectLandmarks(inputs, snap)
        var state = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)
        // Each record holds the state after it; the state before it is the previous record's (or "initial").
        val steps = ArrayList<Any?>()
        for (k in 0 until 60) {
            val action = r.nextInt(14)
            val record: Any? = when (action) {
                0 -> {
                    val x = r.nextFloat() * 200f - 4f
                    val y = r.nextFloat() * 130f - 5f
                    GoosePondWorldEngine.onTap(state, x, y, snap, plan, landmarks).also { state = it.state }
                        .let { listOf("tap", x, y, outcomeJson(it)) }
                }
                1 -> PondLandmarkId.values()[r.nextInt(6)].let { lm ->
                    GoosePondWorldEngine.selectLandmark(state, lm, snap, plan, landmarks).also { state = it.state }
                        .let { listOf("select:${lm.name}", outcomeJson(it)) }
                }
                else -> {
                    state = GoosePondWorldEngine.step(state, snap, plan, landmarks, seed)
                    listOf("step", stateJson(state))
                }
            }
            steps.add(record)
        }
        val foci = listOf(PondInspectorFocus.Goose, PondInspectorFocus.Cameo) + PondLandmarkId.values().map { PondInspectorFocus.Landmark(it) }
        linkedMapOf(
            "inputs" to linkedMapOf("ledger" to ledgerJson(ledger), "activeStackCount" to inputs.activeStackCount,
                "trialCount" to inputs.trialCount, "biomarkerPanelCount" to inputs.biomarkerPanelCount,
                "sailingSessionCount" to inputs.sailingSessionCount, "hasCustomCaffeineHalfLife" to inputs.hasCustomCaffeineHalfLife),
            "snap" to snapJson(snap), "plan" to planJson(plan), "seedHex" to seedHex, "seed" to seed,
            "landmarks" to landmarksJson(landmarks),
            "cameo" to cameoJson(GoosePondWorldEngine.resolveNocturnalCameo(snap, landmarks, seed)),
            "ecology" to GoosePondWorldEngine.resolveEcologyTier(snap),
            "isNight" to GoosePondWorldEngine.isNightBackdrop(snap, plan),
            "initial" to stateJson(GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)),
            "steps" to steps,
            "effectivePlan" to planJson(GoosePondWorldEngine.effectivePondRenderPlan(plan, state, landmarks)),
            "cards" to foci.map { f ->
                val c = GoosePondWorldEngine.compileInspectorCard(f, state, snap, plan, landmarks)
                listOf(focusJson(f), c.kicker, c.title, c.subtitle, c.body, c.portal, c.portalBadgeLabel)
            },
        )
    }

    private fun pondGeometryFixture(): Map<String, Any?> {
        val xs = (0..192 step 3).map { it.toFloat() + 0.25f }
        val ys = (30..120 step 3).map { it.toFloat() + 0.5f }
        val zooms = listOf(-1f, 0f, 0.25f, 0.5f, 0.999f, 1f, 2f, Float.NaN, Float.POSITIVE_INFINITY)
        return linkedMapOf(
            "depthXs" to xs, "depthYs" to ys,
            "depth" to ys.map { y -> xs.map { x -> GoosePondWorldEngine.pondSignedDepth(x, y) } },
            "swim" to ys.map { y -> xs.joinToString("") { x ->
                ((if (GoosePondWorldEngine.isGooseSwimmingAt(x, y, false)) 1 else 0) +
                    (if (GoosePondWorldEngine.isGooseSwimmingAt(x, y, true)) 2 else 0)).toString()
            } },
            "viewport" to zooms.map {
                listOf(it, GoosePondWorldEngine.viewportSrcX(it), GoosePondWorldEngine.viewportSrcY(it),
                    GoosePondWorldEngine.viewportSrcWidth(it), GoosePondWorldEngine.viewportSrcHeight(it))
            },
            "rippleFrames" to (-2..9).map { listOf(it, GoosePondWorldEngine.tapRippleFrameIndex(it)) },
            "seeds" to listOf("9e3779b97f4a7c15", "0x1", "0X0x1", "0x0Xff", " ff ", "", "   ", "g1", "+7", "-7", "+",
                "ffffffffffffffff", "1ffffffffffffffff", " ab").map { listOf(it, GoosePondWorldEngine.parseVaultSeed(it)) },
        )
    }

    private fun atlasFixture(): Map<String, Any?> {
        val frames = (-5..8).toList()
        return linkedMapOf(
            "anims" to TwinBaseAnim.values().map { a ->
                listOf(a, frames.map { f ->
                    val w = GooseTwinAtlasLut.socketWord(a, f)
                    listOf(f, w, (-1..8).map { s -> listOf(GooseTwinAtlasLut.socketX(w, s), GooseTwinAtlasLut.socketY(w, s)) },
                        GooseTwinAtlasLut.headPitch(w), GooseTwinAtlasLut.footPhase(w), GooseTwinAtlasLut.animUvRect(a, f))
                })
            },
            "props" to TwinProp.values().map { p ->
                listOf(p, GooseTwinAtlasLut.propBaseX(p), GooseTwinAtlasLut.propSrcY(p), GooseTwinAtlasLut.propFrameCount(p),
                    GooseTwinAtlasLut.propSizePx(p), GooseTwinAtlasLut.propSocket(p), GooseTwinAtlasLut.propUsesSignalAccent(p),
                    (-3..4).map { GooseTwinAtlasLut.propUvRect(p, it) })
            },
            "ambient" to TwinAmbientFx.values().map { fx -> listOf(fx, (-3..4).map { GooseTwinAtlasLut.ambientFxUvRect(fx, it) }) },
            "backdrops" to TwinBackdrop.values().map { listOf(it, GooseTwinAtlasLut.backdropUvRect(it)) },
            "uvUnpack" to listOf(0L, -1L, Long.MIN_VALUE, 0x0028_0028_0060_0000L, 0x1234_5678_9ABC_DEF0L).map {
                listOf(it, GooseTwinAtlasLut.uvX(it), GooseTwinAtlasLut.uvY(it), GooseTwinAtlasLut.uvWidth(it), GooseTwinAtlasLut.uvHeight(it))
            },
            "packSocketWord" to listOf(
                IntArray(14) { if (it < 12) 4 else 0 }, IntArray(14) { if (it < 12) 35 else 3 },
                intArrayOf(20, 14, 9, 22, 5, 30, 18, 35, 20, 33, 26, 11, 2, 1),
            ).map { a ->
                listOf(a, GooseTwinAtlasLut.packSocketWord(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7], a[8], a[9], a[10], a[11], a[12], a[13]))
            },
            "pondBackdrops" to PondBackdropTile.values().map { listOf(it, GoosePondAtlasLut.backdropUvRect(it)) },
            "pondLandmarks" to PondLandmarkTile.values().map { t -> listOf(t, (-1..5).map { GoosePondAtlasLut.landmarkUvRect(t, it) }) },
            "pondSprites" to PondSpriteTile.values().map { s -> listOf(s, (-2..4).map { GoosePondAtlasLut.spriteUvRect(s, it) }) },
        )
    }

    private fun sceneFixture(): List<Any?> {
        val r = Random(0x5CE7E)
        val sizes = listOf(listOf(192, 120, 0, 0), listOf(393, 852, 0, 0), listOf(1080, 2340, 200, 0), listOf(2000, 600, 0, 300),
            listOf(100, 3, 0, 0), listOf(191, 119, 0, 0), listOf(50, 400, 10, 10), listOf(0, 0, 0, 0))
        return sizes.map { (w, h, rb, re) ->
            val p = PondSceneProjection.create(w, h, rb, re)
                ?: return@map linkedMapOf("size" to listOf(w, h, rb, re), "projection" to null)
            val worldPts = List(12) { r.nextFloat() * 200f - 4f to r.nextFloat() * 130f - 5f } + listOf(0f to 0f, 192f to 120f, 96f to 36f)
            val goose = PondSceneRect.centered(p.project(96f, 77f), 12 * p.scale)
            val cameos = listOf(PondSceneRect.centered(p.project(82f, 64f), 10 * p.scale))
            val hits = PondLandmarkId.values().map { lm ->
                val anchor = p.project(lm.defaultSlot.anchorX.toFloat(), lm.defaultSlot.anchorY.toFloat())
                PondLandmarkHitBox(lm, anchor, PondSceneRect.centered(anchor, 24 * p.scale))
            }
            val taps = List(24) { PondScenePoint(r.nextFloat() * w, r.nextFloat() * h) } + listOf(PondScenePoint(Float.NaN, 1f))
            fun hitJson(hit: PondSceneHit?): Any? = when (hit) {
                null -> null
                PondSceneHit.Goose -> "GOOSE"
                PondSceneHit.Cameo -> "CAMEO"
                is PondSceneHit.Landmark -> "LANDMARK:${hit.id.name}"
                is PondSceneHit.Ground -> listOf(hit.point.x, hit.point.y)
            }
            val rasters = listOf(false, true).map { night ->
                val px = GoosePondBackdropRaster.rasterize(p, night)
                val sha = MessageDigest.getInstance("SHA-256").digest(px).joinToString("") { "%02x".format(it) }
                listOf(night, sha, (0..3).map { c -> px.count { it.toInt() == c } },
                    if (w == 192 && h == 120) px.joinToString("") { it.toString() } else null)
            }
            linkedMapOf(
                "size" to listOf(w, h, rb, re),
                "projection" to listOf(p.scale, p.columns, p.rows, p.playColumns, p.playRows, p.tallBlend, p.knotRows, p.gooseScale,
                    p.horizonRow),
                "project" to worldPts.map { (x, y) ->
                    val pt = p.project(x, y)
                    listOf(x, y, pt.x, pt.y, p.projectColumn(x), p.projectRow(y))
                },
                "inverse" to List(10) { r.nextFloat() * p.columns to r.nextFloat() * p.rows }.map { (c, row) ->
                    val pt = p.inverse(c, row)
                    listOf(c, row, pt.x, pt.y)
                },
                "cells" to List(10) { r.nextInt(-2, p.columns + 2) to r.nextInt(-2, p.rows + 2) }.map { (c, row) ->
                    val pt = p.worldAtCell(c, row)
                    listOf(c, row, pt.x, pt.y, p.isPlayable(c, row), GoosePondBackdropRaster.signedDepthAt(p, c, row))
                },
                "classify" to taps.map { t ->
                    listOf(t.x, t.y, p.cellAt(t).toList(), hitJson(p.classify(t, 44f, goose, cameos, hits)))
                },
                "goose" to listOf(goose.left, goose.top, goose.width, goose.height),
                "rasters" to rasters,
            )
        }
    }

    private fun twinFixture(): String = doc(linkedMapOf(
        "generator" to "biohack-core twin/* (TwinAndJournalGoldenFixtureTest)",
        "ledger" to ledgerFixture(),
        "provenance" to provenanceFixture(),
        "stateMachine" to stateMachineFixture(),
        "schmitt" to schmittFixture(),
        "pond" to pondFixture(),
        "pondGeometry" to pondGeometryFixture(),
        "atlas" to atlasFixture(),
        "scene" to sceneFixture(),
    ))

    // ---- journal + sailing ------------------------------------------------------------------------------------------

    private val sentences = listOf(
        "2 coffees before noon, late dinner at 9:30, felt stressed after work, took 400mg magnesium",
        "no alcohol, 2 coffees before noon, didn't view a screen in bed, used sauna",
        "sober, no caffeine, early dinner at 6.30 pm, felt calm, took magnesium, read before bed",
        "espresso at 4:30pm and 2 glasses of wine, scrolled in bed",
        "matcha in the morning, energy drink at 13:30, snack before bed",
        "coffee at 9 p.m.", "late dinner at 9:30 p.m.", "meal at 11 a.m.", "0mg caffeine", "300mg caffeine before noon",
        "2 large iced coffees before noon, couple of beers", "5g creatine monohydrate, ice bath in the morning, cold plunge skipped? no just ice bath",
        "great sailing session on the harbor, took magnesium, stretched hamstrings", "ate sushi with friends, took magnesium",
        "decaf latte at 3pm", "three espressos then a double shot at 2", "had a flu shot", "energy drinks x2 at 8",
        "Red Bull at 10 and a cold brew at 4", "a cappuccino and an americano", "green tea at 15:00; black tea at 7",
        "1.5g caffeine powder", "0.0mg caffeine", "caffeinated gum at 11.30 am", "no coffee today",
        "shared bed with partner, slept alone after 2am", "slept alone", "phone in bed till 1", "doomscrolling in bed",
        "felt sick with a sore throat", "cold plunge at 7", "cold shower", "caught a cold", "headache and runny nose",
        "infrared sauna 20 minutes", "sauna for 15 mins", "steam room", "not stressed, relaxed evening",
        "stress-free day", "burnt out and anxious", "high pressure meeting", "mood 4/5", "mood 8 out of 10",
        "mood is 3", "felt great", "not feeling great", "feeling exhausted", "felt okay", "rough mood", "mood 7/10 felt great",
        "fasted all day", "early dinner", "ate late", "dinner at 8", "snack at 11 pm", "dessert close to bedtime",
        "breakfast at 7:15", "no late meal", "didn’t eat after 6", "4 beers, 2 wines and a cocktail", "sports drink after the run",
        "protein drinks at 4", "water drinks", "dry day", "alcohol-free beer at 7", "teetotal", "2 drinks",
        "took 2 glycinate at 21:00", "mag 300 mg", "zero magnesium", "read a book", "reading in bed for 30 minutes",
        "creatine 5g, ashwagandha 600mg at 9", "cold plunge 3 min", "meditated 20 min at 6.45am",
        "   \n\t  ", "", "...", "coffee.tea.beer", "9.30pm coffee", "at 25:00 coffee", "at 12 coffee", "at 0:30 coffee",
        "coffee at 12am", "coffee at 12pm", "coffee then beer plus sauna but no tv in bed", "Coffee\nBeer\r\nSauna",
        "nap at 13:30 pm", "2 cups of coffee and one tea late", "coffee at 1", "shots at the bar", "half a coffee",
        "21 coffees", "20 coffees", "coffee x 3", "Did you take creatine? yes 5g", "ice bath 10 minutes at 6",
        "coffee in the afternoon", "coffee early afternoon", "coffee before bed", "coffee pre-bed", "coffee tonight",
    )

    private fun journalCatalog(variant: Int): List<JournalCatalogDescriptor> = when (variant) {
        0 -> emptyList()
        1 -> JournalSentenceParser.STARTER_CANONICALS.map {
            if (it == JournalSentenceParser.CANONICAL_MAGNESIUM) JournalCatalogDescriptor(it, "Magnesium", isNumeric = true, unit = "mg")
            else JournalCatalogDescriptor(it)
        }
        else -> listOf(
            JournalCatalogDescriptor("Did you take creatine?", "Creatine", aliases = listOf("creatine monohydrate"), isNumeric = true, unit = "g"),
            JournalCatalogDescriptor("Did you do a cold plunge?", "Cold plunge", aliases = listOf("ice bath", "cold exposure"), isNumeric = true, unit = "min"),
            JournalCatalogDescriptor("Did you meditate?", "  ", aliases = listOf("meditated", "x"), isNumeric = true),
            JournalCatalogDescriptor("Did you take ashwagandha?", "Ashwagandha", isNumeric = true, unit = "mg"),
            JournalCatalogDescriptor("Did you nap?", "Nap"),
            JournalCatalogDescriptor("did  you   feel   SICK or ill?", "Sick override"),
            JournalCatalogDescriptor("Did you take creatine?", "Duplicate creatine"),
        )
    }

    private data class JournalZone(val name: String, val zone: ZoneId)

    private val journalZones = listOf(
        JournalZone("UTC", ZoneOffset.UTC), JournalZone("+10:00", ZoneOffset.ofHours(10)),
        JournalZone("-03:30", ZoneOffset.ofHoursMinutes(-3, -30)), JournalZone("Australia/Sydney", ZoneId.of("Australia/Sydney")),
    )

    /** A zone as `[initialOffsetSec, [[epochSec, offsetSec], ...]]` over the fixture window, so Swift never reads host tzdata. */
    private fun zoneTable(zone: ZoneId): List<Any?> {
        val from = Instant.parse("2025-12-01T00:00:00Z")
        val rules = zone.rules
        val transitions = ArrayList<List<Long>>()
        var t = rules.nextTransition(from)
        while (t != null && t.instant.isBefore(Instant.parse("2027-02-01T00:00:00Z"))) {
            transitions.add(listOf(t.instant.epochSecond, t.offsetAfter.totalSeconds.toLong()))
            t = rules.nextTransition(t.instant)
        }
        return listOf(rules.getOffset(from).totalSeconds, transitions)
    }

    private fun draftJson(d: ParsedCheckInDraft): Map<String, Any?> = linkedMapOf(
        "proposals" to d.journalProposals.map {
            listOf(it.canonical, it.displayName, it.answeredYes, it.numericValue, it.noteSnippet, it.sourceClause, it.origin)
        },
        "caffeine" to d.caffeineDoses.map { listOf(it.count, it.doseMgEach, it.inferredEpochSec, it.label) },
        "meal" to d.mealTiming?.let { listOf(it.inferredEpochSec, it.classification, it.countsAsConfounder) },
        "unmatched" to d.unmatchedClauses,
    )

    /**
     * Pure-JVM verification of `journal_sailing_golden.json` without JNI, without duplicated PK decay math, and
     * without case-index branching: checks `sailing`, `zones`, `catalogs`, all non-PK parser outputs across every
     * golden sentence, exact `(doseEvents, bedtimeEpochSec)` forwarding to `caffeineAssessor`, and monotonic response
     * across uniform `0.0 mg` vs `60.0 mg` assessor outputs. End-to-end verification with the real `CorePk` assessor
     * across all 102 unchanged golden sentences runs in `:app` (`CorePkTest`).
     */
    @Suppress("UNCHECKED_CAST")
    private fun verifyJournalAndSailingParserContractAgainstCommittedGolden(committedFile: File) {
        assertTrue("missing ${committedFile.path}", committedFile.isFile)
        val root = GoldenJson.parse(committedFile.readText(Charsets.UTF_8)) as Map<String, Any?>
        GoldenJson.assertSameValues(
            "journal_sailing_golden.json:sailing",
            GoldenJson.j(root["sailing"]),
            GoldenJson.j(sailingFixture()),
        )

        val committedJournal = root["journal"] as Map<String, Any?>
        GoldenJson.assertSameValues(
            "journal_sailing_golden.json:zones",
            GoldenJson.j(committedJournal["zones"]),
            GoldenJson.j(journalZones.map { listOf(it.name, zoneTable(it.zone)) }),
        )
        GoldenJson.assertSameValues(
            "journal_sailing_golden.json:catalogs",
            GoldenJson.j(committedJournal["catalogs"]),
            GoldenJson.j((0..2).map { v ->
                journalCatalog(v).map { listOf(it.canonical, it.displayName, it.aliases, it.isNumeric, it.unit) }
            }),
        )

        val committedCases = committedJournal["cases"] as List<Map<String, Any?>>
        assertEquals(sentences.size, committedCases.size)

        val dates = listOf(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 4, 5), LocalDate.of(2026, 10, 4), LocalDate.of(2026, 1, 31))
        var flippedByCautionCount = 0

        for (i in sentences.indices) {
            val s = sentences[i]
            val z = journalZones[i % journalZones.size]
            val date = dates[(i / 4) % dates.size]
            val variant = i % 3
            val bedtime = date.atTime(listOf(23, 22, 0, 21)[i % 4] % 24, listOf(0, 30, 15, 45)[(i / 3) % 4]).atZone(z.zone)
                .toEpochSecond() + if (i % 4 == 2) 86_400L else 0L
            val catalog = journalCatalog(variant)
            val committedCase = committedCases[i]

            var clearCalls = 0
            var clearForwardedDoses: List<DoseEvent>? = null
            var clearForwardedBedtime: Long? = null
            val parsedClear = JournalSentenceParser.parse(s, date, z.zone, bedtime, catalog) { doses, bed ->
                clearCalls++
                clearForwardedDoses = doses
                clearForwardedBedtime = bed
                CaffeineBedtimeAssessment(
                    residualMgAtBedtime = 0.0,
                    totalDailyMg = doses.filter { !it.doseUnknown }.sumOf { it.doseMg },
                    riskTier = CaffeineRiskTier.LOW,
                    hoursSinceLastDose = null,
                    summary = "",
                )
            }

            var cautionCalls = 0
            var cautionForwardedDoses: List<DoseEvent>? = null
            var cautionForwardedBedtime: Long? = null
            val parsedCaution = JournalSentenceParser.parse(s, date, z.zone, bedtime, catalog) { doses, bed ->
                cautionCalls++
                cautionForwardedDoses = doses
                cautionForwardedBedtime = bed
                CaffeineBedtimeAssessment(
                    residualMgAtBedtime = 60.0,
                    totalDailyMg = doses.filter { !it.doseUnknown }.sumOf { it.doseMg },
                    riskTier = CaffeineRiskTier.MODERATE,
                    hoursSinceLastDose = null,
                    summary = "",
                )
            }

            // 1. Pure parser metadata & auxiliary helpers match committed golden verbatim
            val pureExpected = linkedMapOf(
                "sentence" to committedCase["sentence"],
                "date" to committedCase["date"],
                "zone" to committedCase["zone"],
                "bedtime" to committedCase["bedtime"],
                "catalog" to committedCase["catalog"],
                "clauses" to committedCase["clauses"],
                "negated" to committedCase["negated"],
                "normalizeKey" to committedCase["normalizeKey"],
                "mood" to committedCase["mood"],
                "isMood" to committedCase["isMood"],
            )
            val pureGenerated = linkedMapOf(
                "sentence" to s,
                "date" to date,
                "zone" to z.name,
                "bedtime" to bedtime,
                "catalog" to variant,
                "clauses" to JournalSentenceParser.segmentClauses(s),
                "negated" to JournalSentenceParser.segmentClauses(s).map(JournalSentenceParser::hasClauseNegation),
                "normalizeKey" to JournalSentenceParser.normalizeKey(s),
                "mood" to JournalSentenceParser.extractMoodScore(s),
                "isMood" to JournalSentenceParser.isMoodClause(s),
            )
            GoldenJson.assertSameValues("case[$i].meta", GoldenJson.j(pureExpected), GoldenJson.j(pureGenerated))

            val committedDraft = committedCase["draft"] as Map<String, Any?>
            val clearDraft = draftJson(parsedClear)
            val cautionDraft = draftJson(parsedCaution)

            // 2. Extracted caffeine doses, meal timing, and unmatched clauses are independent of caffeineAssessor
            for (field in listOf("caffeine", "meal", "unmatched")) {
                GoldenJson.assertSameValues("case[$i].draft.$field(clear)", GoldenJson.j(committedDraft[field]), GoldenJson.j(clearDraft[field]))
                GoldenJson.assertSameValues("case[$i].draft.$field(caution)", GoldenJson.j(committedDraft[field]), GoldenJson.j(cautionDraft[field]))
            }

            // 3. Non-late-caffeine proposals match committed golden identically under both probes
            val committedProposals = committedDraft["proposals"] as List<List<Any?>>
            val nonCafCommitted = committedProposals.filter { it[0] != JournalSentenceParser.CANONICAL_LATE_CAFFEINE }
            val nonCafClear = (clearDraft["proposals"] as List<List<Any?>>).filter { it[0] != JournalSentenceParser.CANONICAL_LATE_CAFFEINE }
            val nonCafCaution = (cautionDraft["proposals"] as List<List<Any?>>).filter { it[0] != JournalSentenceParser.CANONICAL_LATE_CAFFEINE }
            GoldenJson.assertSameValues("case[$i].nonCaf(clear)", GoldenJson.j(nonCafCommitted), GoldenJson.j(nonCafClear))
            GoldenJson.assertSameValues("case[$i].nonCaf(caution)", GoldenJson.j(nonCafCommitted), GoldenJson.j(nonCafCaution))

            // 4. Input-forwarding & late-caffeine proposal contract
            if (parsedClear.caffeineDoses.isEmpty()) {
                assertEquals("case[$i]: assessor must not run without caffeine doses", 0, clearCalls)
                assertEquals("case[$i]: assessor must not run without caffeine doses", 0, cautionCalls)
                assertNull(clearForwardedDoses)
                GoldenJson.assertSameValues("case[$i].proposals(noDose)", GoldenJson.j(committedProposals), GoldenJson.j(clearDraft["proposals"]))
            } else {
                assertEquals("case[$i]: assessor must run once when caffeine doses exist", 1, clearCalls)
                assertEquals("case[$i]: assessor must run once when caffeine doses exist", 1, cautionCalls)
                assertEquals(bedtime, clearForwardedBedtime)
                assertEquals(bedtime, cautionForwardedBedtime)
                assertEquals(clearForwardedDoses, cautionForwardedDoses)
                val forwarded = clearForwardedDoses!!
                assertEquals(parsedClear.caffeineDoses.size, forwarded.size)
                for ((idx, doseProposal) in parsedClear.caffeineDoses.withIndex()) {
                    val ev = forwarded[idx]
                    assertEquals("parsed_caf_$idx", ev.id)
                    assertEquals(Pharmacokinetics.CAFFEINE.id, ev.compoundId)
                    assertEquals(doseProposal.label, ev.compoundName)
                    assertEquals(doseProposal.totalMg, ev.doseMg, 1e-9)
                    assertEquals(doseProposal.inferredEpochSec, ev.takenAtEpochSec)
                    assertEquals(Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS, ev.halfLifeHours, 1e-9)
                }

                val committedLate = committedProposals.single { it[0] == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }
                val clearLate = parsedClear.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }
                val cautionLate = parsedCaution.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }

                assertTrue("case[$i]: 60 mg >= 50 mg caution must flag late caffeine YES", cautionLate.answeredYes)
                // Proposal metadata (canonical, displayName, numericValue, noteSnippet, sourceClause, origin) matches golden
                val committedMeta = listOf(committedLate[0], committedLate[1], committedLate[3], committedLate[4], committedLate[5], committedLate[6])
                val clearMeta = listOf(clearLate.canonical, clearLate.displayName, clearLate.numericValue, clearLate.noteSnippet, clearLate.sourceClause, clearLate.origin)
                val cautionMeta = listOf(cautionLate.canonical, cautionLate.displayName, cautionLate.numericValue, cautionLate.noteSnippet, cautionLate.sourceClause, cautionLate.origin)
                GoldenJson.assertSameValues("case[$i].lateMeta(clear)", GoldenJson.j(committedMeta), GoldenJson.j(clearMeta))
                GoldenJson.assertSameValues("case[$i].lateMeta(caution)", GoldenJson.j(committedMeta), GoldenJson.j(cautionMeta))

                val goldenYes = committedLate[2] as Boolean
                if (clearLate.answeredYes) {
                    assertTrue("case[$i]: post-cutoff/explicit late cue must remain YES in golden", goldenYes)
                } else {
                    flippedByCautionCount++
                }
            }
        }
        assertTrue("Expected multiple pre-cutoff caffeine cases driven strictly by caffeineAssessor output", flippedByCautionCount >= 20)
    }

    private fun reportJson(rep: SailingSessionReport): Map<String, Any?> = linkedMapOf(
        "sessionId" to rep.sessionId, "title" to rep.title, "startedAtSec" to rep.startedAtSec, "durationSec" to rep.durationSec,
        "avgHr" to rep.avgHr, "peakHr" to rep.peakHr, "zoneMinutes" to (1..5).map { rep.zoneMinutes.getValue(it) },
        "isometric" to rep.isometricZ1Z2BasePct, "anaerobic" to rep.anaerobicZ4Z5Pct,
        "bursts" to rep.tackBursts.map { listOf(it.startSec, it.endSec, it.durationSec, it.peakHr, it.avgHr) },
        "peakBurstHr" to rep.peakBurstHr, "firstHr" to rep.firstWindowBaselineHr, "finalHr" to rep.finalWindowBaselineHr,
        "drift" to rep.cardiacDriftPct, "driftSeverity" to rep.driftSeverity, "driftLabel" to rep.driftSeverity.label,
        "fluid" to rep.estimatedFluidLossLiters, "sodium" to rep.estimatedSodiumLossMg, "load" to rep.sessionLoadScore,
        "acute" to rep.acuteLoad7d, "chronic" to rep.chronicLoad28d, "acwr" to rep.acwr, "acwrBand" to rep.acwrBand,
        "acwrLabel" to rep.acwrBand.label, "distanceNm" to rep.distanceNm, "avgKnots" to rep.avgSpeedKnots,
        "maxKnots" to rep.maxSpeedKnots, "durationMinutes" to rep.durationMinutes, "burstCount" to rep.tackBurstCount,
    )

    private fun sailingFixture(): Map<String, Any?> {
        val sessions = (0 until 8).map { i ->
            val r = Random(0x5A11 + i)
            val n = listOf(2, 40, 180, 400, 900, 120, 600, 60)[i]
            var t = 1_780_000_000L + i * 50_000L
            var bpm = r.nextDouble(70.0, 120.0)
            val hr = List(n) {
                t += r.pick(listOf(1L, 1L, 2L, 5L, 10L, 15L, 0L))
                bpm = (bpm + r.nextDouble(-6.0, 6.0) + if (r.chance(4)) 35.0 else 0.0).coerceIn(45.0, 205.0)
                if (bpm > 175 && r.chance(30)) bpm -= 30.0
                HrRrSample(t, Math.round(bpm * 10) / 10.0, if (r.chance(50)) null else r.nextDouble(300.0, 1_300.0))
            }.let { if (i % 2 == 1) it.shuffled(r) else it }
            var lat = -32.05 + r.nextDouble(-0.01, 0.01)
            var lon = 115.74 + r.nextDouble(-0.01, 0.01)
            val gpx = List(if (i % 3 == 0) 0 else r.nextInt(1, 60)) { k ->
                lat += r.nextDouble(-0.001, 0.001); lon += r.nextDouble(-0.001, 0.001)
                GpxTrackPoint(1_780_000_000L + i * 50_000L + k * r.nextLong(0, 30), lat, lon,
                    if (r.chance(50)) null else r.nextDouble(0.0, 12.0))
            }
            val params = listOf(listOf(190, 24.0, 900.0), listOf(120, 35.0, 3_000.0), listOf(230, 10.0, 100.0))[i % 3]
            val prior = List(listOf(0, 2, 6, 27, 40, 5, 10, 1)[i]) { r.nextDouble(0.0, 200.0) }
            val minBurst = listOf(5L, 1L, 20L)[i % 3]
            val mergeGap = listOf(10L, 0L, 60L)[i % 3]
            val rep = SailingTelemetryEngine.analyze("S$i", "Synthetic session $i", hr, gpx, params[0] as Int, params[1] as Double,
                params[2] as Double, prior, minBurst, mergeGap)
            linkedMapOf(
                "hr" to hr.map { listOf(it.timestampSec, it.bpm, it.rrMs) },
                "gpx" to gpx.map { listOf(it.timestampSec, it.lat, it.lon, it.speedKnots) },
                "maxHr" to params[0], "ambientTempC" to params[1], "sodiumMgPerLiter" to params[2], "prior" to prior,
                "minBurst" to minBurst, "mergeGap" to mergeGap, "report" to reportJson(rep),
            )
        }
        val gpxDocs = listOf(
            """<gpx><trk><trkseg><trkpt lat="-32.05" lon="115.74"><time>2026-03-01T01:02:03Z</time><speed>2.5</speed></trkpt>
               <trkpt lat='-32.051' lon='115.741'><time>2026-03-01T01:02:00.250Z</time></trkpt></trkseg></trk></gpx>""",
            """<TRKPT LAT="1.5" LON="2.5"></TRKPT><trkpt lat="x" lon="1"></trkpt><trkpt lon="1" lat="2"></trkpt>
               <trkpt  data="q" lat="3e1" lon="-4" extra="y"><time> 2026-12-31T23:59:60Z </time><speed>bad</speed></trkpt>""",
            """<trkpt lat="1" lon="2"><time>2026-01-01T24:00Z</time></trkpt><trkpt lat="1" lon="2"><time>2026-01-01T10:00+02:00</time></trkpt>
               <trkpt lat="1" lon="2"><time>2026-02-30T10:00:00Z</time></trkpt><trkpt lat="1" lon="2"><TIME>2026-06-01t05:06:07z</TIME></trkpt>
               <trkpt lat="0x1p3" lon="NaN"><speed> 3 </speed></trkpt><trkpt lat=" 7 " lon="8d"></trkpt>""",
            "", "<trkpt lat=\"1\" lon=\"2\">\n<time>2026-01-01T00:00:00.123456789Z</time>\n</trkpt>",
            listOf("2026-01-01T10:00:00+02:00", "2026-01-01T10:00:00.5-03:30", "2026-01-01T24:00:00Z", "2026-12-31T23:59:60Z",
                "2026-01-01T10:00:00+19:00", "2026-01-01T10:00:00+05:30:15", "2026-01-01T23:00:60Z", "2026-01-01T24:00:00.1Z",
                "2026-01-01T10:00:00.1234567891Z", "2026-01-01T10:00:00").joinToString("") {
                "<trkpt lat=\"1\" lon=\"2\"><time>$it</time></trkpt>"
            },
        )
        return linkedMapOf(
            "sessions" to sessions,
            "gpx" to gpxDocs.map { d ->
                listOf(d, SailingTelemetryEngine.parseGpxTrack(d).map { listOf(it.timestampSec, it.lat, it.lon, it.speedKnots) })
            },
            "formatDurationHm" to listOf(0L, 29L, 30L, 59L, 89L, 90L, 3_570L, 3_600L, 5_400L, 36_000L, 86_399L, -30L, -90L)
                .map { listOf(it, SailingTelemetryEngine.formatDurationHm(it)) },
            "zoneForBpm" to listOf(0.0, 94.9, 95.0, 113.9, 114.0, 133.0, 152.0, 171.0, 190.0, 250.0, Double.NaN)
                .map { listOf(it, SailingTelemetryEngine.zoneForBpm(it, 190.0)) },
        )
    }
}
