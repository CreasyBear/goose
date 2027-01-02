package com.noop.biohack.twin

import com.noop.biohack.EvidenceEntry
import com.noop.biohack.ProtocolState
import kotlin.math.sqrt

/**
 * Single civil-day record fed into [ActivityUnlockLedger].
 * Zero Android imports; 100% deterministic & order-independent when replayed.
 */
data class ArchiveDayRecord(
    val civilDateIso: String,
    val wristValid: Boolean,
    val chargePct: Double? = null,
    val hrvRmssdMs: Double? = null,
    val restingHrBpm: Int? = null,
    val sleepMinutes: Double? = null,
    val sleepMidpointMinuteOfDay: Int? = null,
    val editedSleep: Boolean = false,
    val sleepHrCoverage: Double? = null,
    val dayStrain: Double = 0.0,
    val restModeHonored: Boolean = false,
    val bedtimeCaffeineMg: Double = 0.0,
    val hasConfirmedPkDose: Boolean = false,
    val awake01to05Excursion: Boolean = false,
    val confounderFlaggedHonestly: Boolean = false,
    val hasBiomarkerPanel: Boolean = false,
    val activeTrialPhase: ProtocolState? = null,
    val auditedEvidenceEntries: List<EvidenceEntry> = emptyList(),
    val sailingLoadScore: Double = 0.0,
    val workouts: List<ArchiveWorkoutInput> = emptyList(),
)

/** Deterministic SplitMix64 bijection for anti-save-scum rolls and reproducible seeds. */
object SplitMix64 {
    fun mix(seed: Long, index: Long): Long {
        var z = seed + (index * -0x61c8864680b583ebL) // 0x9E3779B97F4A7C15UL
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L // 0xBF58476D1CE4E5B9UL
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L // 0x94D049BB133111EBUL
        return z xor (z ushr 31)
    }

    private const val INV_2_POW_53: Double = 1.0 / (1L shl 53).toDouble()

    fun unitDouble(seed: Long, index: Long): Double =
        ((mix(seed, index) ushr 11).toDouble()) * INV_2_POW_53
}

data class UnlockLedgerEvaluation(
    val daysScanned: Int,
    val wornDaysCount: Int,
    val lifetimeXp: Long,
    val level: Int,
    val unlockedGearMask: Long,
    val firstUnlockedDateByProp: Map<TwinPropId, String>,
    val verifiedSailingDays: Int,
    val verifiedRunningDays: Int,
    val verifiedCyclingDays: Int,
    val verifiedTriathlonDays: Int,
    val verifiedStrengthDays: Int,
    val honoredRestDays: Int,
    val verifiedSleepNights: Int,
    val confirmedPkDays: Int,
    val popperNullVerdictCount: Int,
    val confirmedTrialCount: Int,
) {
    fun isUnlocked(prop: TwinPropId): Boolean = (unlockedGearMask and prop.bitMask) != 0L
}

/**
 * Deterministic, anti-gaming activity-unlock & progression ledger (`0%` P2W, `100%` physiology-earned).
 *
 * Enforces:
 * - Gates `G1..G4` via [WorkoutProvenanceVerifier] (optical HR / Hevy / GPS envelope / Red-Day suppression)
 * - Gate `G5`: Nocturnal sleep verification (`>= 420 min` + `sleepHrCoverage >= 0.75` if hand-edited)
 * - Gate `G6`: Distinct civil-day PK deduplication (at most 1 credit per civil date)
 * - Gate `G7`: Pre-registered N-of-1 trial audit (`adherence >= 80%`, `confounderOverlap <= 25%`, `>= 3` baseline & active days)
 * - Red-Day RestMode parity (`morningCharge < 34%` suppresses grind while rewarding honored rest `1.5x` = `+25 XP`)
 * - Karl Popper Null-Verdict bonus (`ProtocolState.NEGATIVE` clean falsification awards `2x` = `+60 XP` + `OCCAMS_RAZOR_CREST` + `TINFOIL_NOOTROPIC_CROWN`)
 */
object ActivityUnlockLedger {
    const val XP_WORN_DAY: Long = 10L
    const val XP_VERIFIED_SLEEP: Long = 15L
    const val XP_CLEAN_BEDTIME_CAFFEINE: Long = 5L
    const val XP_REST_HONORED_PARITY: Long = 25L // 1.5x recovery parity
    const val XP_VERIFIED_WORKOUT_DAY: Long = 20L
    const val XP_PK_DAY: Long = 10L
    const val XP_CONFIRMED_TRIAL: Long = 30L
    const val XP_POPPER_NULL_VERDICT: Long = 60L // 2x confirmed trial bonus!

    const val MIN_VERIFIED_SLEEP_MINUTES: Double = 420.0
    const val MIN_EDITED_SLEEP_HR_COVERAGE: Double = 0.75
    const val MAX_REST_HONORED_STRAIN: Double = 8.0
    const val MIN_POPPER_ADHERENCE_PCT: Double = 80.0
    const val MAX_POPPER_CONFOUNDER_PCT: Double = 25.0
    const val MIN_TRIAL_PHASE_DAYS: Int = 3

    /** Monotonic non-decreasing level curve: ~900 worn/active days lands cleanly in Lv. 42-46. */
    fun levelForXp(xp: Long): Int =
        (1.0 + 0.42 * sqrt(xp.coerceAtLeast(0L).toDouble())).toInt().coerceIn(1, 200)

    /** True when an audited [EvidenceEntry] qualifies for the Karl Popper Null-Verdict `2x` epistemic bonus. */
    fun isPopperNullVerdict(entry: EvidenceEntry): Boolean =
        entry.isPreservedNegative &&
            entry.adherencePct.isFinite() &&
            entry.confounderOverlapPct.isFinite() &&
            entry.adherencePct >= MIN_POPPER_ADHERENCE_PCT &&
            entry.confounderOverlapPct <= MAX_POPPER_CONFOUNDER_PCT &&
            entry.effect.baselineCount >= MIN_TRIAL_PHASE_DAYS &&
            entry.effect.activeCount >= MIN_TRIAL_PHASE_DAYS

    /** True when an audited [EvidenceEntry] qualifies as a clean confirmed protocol verdict. */
    fun isCleanConfirmedVerdict(entry: EvidenceEntry): Boolean =
        entry.verdict == ProtocolState.CONFIRMED &&
            entry.adherencePct.isFinite() &&
            entry.confounderOverlapPct.isFinite() &&
            entry.adherencePct >= MIN_POPPER_ADHERENCE_PCT &&
            entry.confounderOverlapPct <= MAX_POPPER_CONFOUNDER_PCT &&
            entry.effect.baselineCount >= MIN_TRIAL_PHASE_DAYS &&
            entry.effect.activeCount >= MIN_TRIAL_PHASE_DAYS

    /**
     * Evaluates an archive of civil days deterministically.
     * Order-independent (sorts & deduplicates by [ArchiveDayRecord.civilDateIso]).
     */
    fun evaluate(rawDays: Sequence<ArchiveDayRecord>): UnlockLedgerEvaluation {
        val orderedDays = rawDays
            .associateBy { it.civilDateIso }
            .values
            .sortedBy { it.civilDateIso }

        var xp = 0L
        var wornDays = 0
        var gearMask = TwinPropId.COACH_PEEK_BUBBLE.bitMask
        val firstDate = LinkedHashMap<TwinPropId, String>()

        var sailDays = 0
        var runDays = 0
        var bikeDays = 0
        var triDays = 0
        var strengthDays = 0
        var restHonoredDays = 0
        var cleanSleepNights = 0
        var pkDays = 0
        var popperNullCount = 0
        var confirmedCount = 0
        val seenEvidenceIds = HashSet<String>()

        fun unlock(prop: TwinPropId, date: String) {
            if ((gearMask and prop.bitMask) == 0L) {
                gearMask = gearMask or prop.bitMask
                firstDate[prop] = date
            }
        }

        for (day in orderedDays) {
            val finiteCharge = day.chargePct?.takeIf { it.isFinite() }
            val finiteSleepMin = day.sleepMinutes?.takeIf { it.isFinite() }
            val finiteSleepCov = day.sleepHrCoverage?.takeIf { it.isFinite() }
            val finiteHrv = day.hrvRmssdMs?.takeIf { it.isFinite() }
            val modalities = WorkoutProvenanceVerifier.resolveDayModalities(day.workouts, finiteCharge)

            // Gate G5: Optical sleep continuity check (edited sleep requires >= 75% optical HR coverage)
            val sleepVerified = (finiteSleepMin ?: 0.0) >= MIN_VERIFIED_SLEEP_MINUTES &&
                (
                    !day.editedSleep ||
                        (day.sleepHrCoverage == null && finiteHrv != null) ||
                        (finiteSleepCov ?: 0.0) >= MIN_EDITED_SLEEP_HR_COVERAGE
                    )

            // Retroactive RestMode settlement requires strap wear + low strain (< 8.0) so off-wrist or high-strain days earn 0
            val settledRestHonored = day.wristValid &&
                day.restModeHonored &&
                day.dayStrain.isFinite() &&
                day.dayStrain < MAX_REST_HONORED_STRAIN

            if (day.wristValid) {
                wornDays++
                xp += XP_WORN_DAY
            }
            if (sleepVerified) {
                cleanSleepNights++
                xp += XP_VERIFIED_SLEEP
                if (day.bedtimeCaffeineMg.isFinite() && day.bedtimeCaffeineMg < 20.0) {
                    xp += XP_CLEAN_BEDTIME_CAFFEINE
                }
            }
            if (settledRestHonored) {
                restHonoredDays++
                xp += XP_REST_HONORED_PARITY
            }
            if (modalities.isNotEmpty()) {
                xp += XP_VERIFIED_WORKOUT_DAY
            }
            // Gate G6: Distinct civil-day PK deduplication (1 credit per day regardless of dose row count)
            if (day.hasConfirmedPkDose) {
                pkDays++
                xp += XP_PK_DAY
            }
            if (day.awake01to05Excursion) {
                unlock(TwinPropId.MINING_HEADLAMP_0142, day.civilDateIso)
            }

            // Modality cumulative milestones
            val redDaySuppressed = finiteCharge != null &&
                finiteCharge < WorkoutProvenanceVerifier.RED_CHARGE_THRESHOLD_PCT
            val sailingVerifiedToday = TwinModality.SAILING in modalities ||
                (day.sailingLoadScore.isFinite() && day.sailingLoadScore > 0.0 && !redDaySuppressed)

            if (sailingVerifiedToday) {
                sailDays++
                unlock(TwinPropId.CAPTAINS_HAT, day.civilDateIso)
                if (sailDays >= 3) unlock(TwinPropId.POLARIZED_YACHT_SHADES, day.civilDateIso)
                if (sailDays >= 5) unlock(TwinPropId.TACKING_DINGHY_MOUNT, day.civilDateIso)
                if (sailDays >= 10) unlock(TwinPropId.SEA_SPRAY_AURA, day.civilDateIso)
            }
            if (TwinModality.RUNNING in modalities) {
                runDays++
                unlock(TwinPropId.TERRY_SWEATBAND, day.civilDateIso)
                if (runDays >= 3) unlock(TwinPropId.CARBON_RUNNING_SHOES, day.civilDateIso)
                if (runDays >= 10) unlock(TwinPropId.SPEED_LINES_AURA, day.civilDateIso)
            }
            if (TwinModality.CYCLING in modalities) {
                bikeDays++
                unlock(TwinPropId.PIXEL_ROAD_BICYCLE, day.civilDateIso)
                if (bikeDays >= 5) unlock(TwinPropId.DRAFTING_TUCK_CAPE, day.civilDateIso)
            }
            if (TwinModality.TRIATHLON in modalities) {
                triDays++
                unlock(TwinPropId.TRI_AERO_HELMET, day.civilDateIso)
                unlock(TwinPropId.PIXEL_ROAD_BICYCLE, day.civilDateIso)
            }
            if (TwinModality.STRENGTH in modalities) {
                strengthDays++
                unlock(TwinPropId.TINY_KETTLEBELL, day.civilDateIso)
                if (strengthDays >= 8) unlock(TwinPropId.CHALK_CLAP_AURA, day.civilDateIso)
            }

            // Sleep & Rest milestones
            if (restHonoredDays >= 1) unlock(TwinPropId.KNITTED_BAYER_BLANKET, day.civilDateIso)
            if (restHonoredDays >= 3) {
                unlock(TwinPropId.CAMPFIRE_CHAIR, day.civilDateIso)
                unlock(TwinPropId.SOURDOUGH_LOAF, day.civilDateIso)
            }
            if (cleanSleepNights >= 7) unlock(TwinPropId.SLEEP_CAP, day.civilDateIso)
            if (pkDays >= 1) unlock(TwinPropId.MOKA_ESPRESSO_POT, day.civilDateIso)

            // Gate G7: N-of-1 Lab & Karl Popper Null-Verdict bonus (deduplicated by evidenceId)
            if (day.activeTrialPhase == ProtocolState.ACTIVE_STACK || day.activeTrialPhase == ProtocolState.WASHOUT) {
                unlock(TwinPropId.LAB_GOGGLES, day.civilDateIso)
            }
            for (ev in day.auditedEvidenceEntries) {
                if (!seenEvidenceIds.add(ev.evidenceId)) continue
                if (ev.effect.baselineCount >= MIN_TRIAL_PHASE_DAYS && ev.effect.activeCount >= MIN_TRIAL_PHASE_DAYS) {
                    unlock(TwinPropId.LAB_GOGGLES, day.civilDateIso)
                }
                when {
                    isPopperNullVerdict(ev) -> {
                        popperNullCount++
                        xp += XP_POPPER_NULL_VERDICT
                        unlock(TwinPropId.OCCAMS_RAZOR_CREST, day.civilDateIso)
                        unlock(TwinPropId.TINFOIL_NOOTROPIC_CROWN, day.civilDateIso)
                    }
                    isCleanConfirmedVerdict(ev) -> {
                        confirmedCount++
                        xp += XP_CONFIRMED_TRIAL
                    }
                }
            }
        }

        return UnlockLedgerEvaluation(
            daysScanned = orderedDays.size,
            wornDaysCount = wornDays,
            lifetimeXp = xp,
            level = levelForXp(xp),
            unlockedGearMask = gearMask,
            firstUnlockedDateByProp = firstDate,
            verifiedSailingDays = sailDays,
            verifiedRunningDays = runDays,
            verifiedCyclingDays = bikeDays,
            verifiedTriathlonDays = triDays,
            verifiedStrengthDays = strengthDays,
            honoredRestDays = restHonoredDays,
            verifiedSleepNights = cleanSleepNights,
            confirmedPkDays = pkDays,
            popperNullVerdictCount = popperNullCount,
            confirmedTrialCount = confirmedCount,
        )
    }

    fun evaluate(days: List<ArchiveDayRecord>): UnlockLedgerEvaluation = evaluate(days.asSequence())
}
