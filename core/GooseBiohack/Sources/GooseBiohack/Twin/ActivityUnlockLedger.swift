// `twin/ActivityUnlockLedger.kt`: the deterministic, anti-gaming activity-unlock and XP ledger (0 % pay-to-win). Its
// `SplitMix64` is `Stats/SplitMix64.swift` (R6 §1.6 H2), shared with the stats port.

/// One civil day fed into `ActivityUnlockLedger`.
package struct ArchiveDayRecord: Sendable, Hashable {
    package var civilDateIso: String
    package var wristValid: Bool
    package var chargePct: Double?
    package var hrvRmssdMs: Double?
    package var restingHrBpm: Int?
    package var sleepMinutes: Double?
    package var sleepMidpointMinuteOfDay: Int?
    package var editedSleep: Bool
    package var sleepHrCoverage: Double?
    package var dayStrain: Double
    package var restModeHonored: Bool
    package var bedtimeCaffeineMg: Double
    package var hasConfirmedPkDose: Bool
    package var awake01to05Excursion: Bool
    package var confounderFlaggedHonestly: Bool
    package var hasBiomarkerPanel: Bool
    package var activeTrialPhase: ProtocolState?
    package var auditedEvidenceEntries: [EvidenceEntry]
    package var sailingLoadScore: Double
    package var workouts: [ArchiveWorkoutInput]

    package init(civilDateIso: String, wristValid: Bool, chargePct: Double? = nil, hrvRmssdMs: Double? = nil, restingHrBpm: Int? = nil,
                sleepMinutes: Double? = nil, sleepMidpointMinuteOfDay: Int? = nil, editedSleep: Bool = false,
                sleepHrCoverage: Double? = nil, dayStrain: Double = 0.0, restModeHonored: Bool = false, bedtimeCaffeineMg: Double = 0.0,
                hasConfirmedPkDose: Bool = false, awake01to05Excursion: Bool = false, confounderFlaggedHonestly: Bool = false,
                hasBiomarkerPanel: Bool = false, activeTrialPhase: ProtocolState? = nil, auditedEvidenceEntries: [EvidenceEntry] = [],
                sailingLoadScore: Double = 0.0, workouts: [ArchiveWorkoutInput] = []) {
        self.civilDateIso = civilDateIso
        self.wristValid = wristValid
        self.chargePct = chargePct
        self.hrvRmssdMs = hrvRmssdMs
        self.restingHrBpm = restingHrBpm
        self.sleepMinutes = sleepMinutes
        self.sleepMidpointMinuteOfDay = sleepMidpointMinuteOfDay
        self.editedSleep = editedSleep
        self.sleepHrCoverage = sleepHrCoverage
        self.dayStrain = dayStrain
        self.restModeHonored = restModeHonored
        self.bedtimeCaffeineMg = bedtimeCaffeineMg
        self.hasConfirmedPkDose = hasConfirmedPkDose
        self.awake01to05Excursion = awake01to05Excursion
        self.confounderFlaggedHonestly = confounderFlaggedHonestly
        self.hasBiomarkerPanel = hasBiomarkerPanel
        self.activeTrialPhase = activeTrialPhase
        self.auditedEvidenceEntries = auditedEvidenceEntries
        self.sailingLoadScore = sailingLoadScore
        self.workouts = workouts
    }
}

package struct UnlockLedgerEvaluation: Sendable, Hashable {
    package var daysScanned: Int
    package var wornDaysCount: Int
    package var lifetimeXp: Int64
    package var level: Int
    package var unlockedGearMask: Int64
    package var firstUnlockedDateByProp: [TwinPropId: String]
    package var verifiedSailingDays: Int
    package var verifiedRunningDays: Int
    package var verifiedCyclingDays: Int
    package var verifiedTriathlonDays: Int
    package var verifiedStrengthDays: Int
    package var honoredRestDays: Int
    package var verifiedSleepNights: Int
    package var confirmedPkDays: Int
    package var popperNullVerdictCount: Int
    package var confirmedTrialCount: Int

    package init(daysScanned: Int = 0, wornDaysCount: Int = 0, lifetimeXp: Int64 = 0, level: Int = 1,
                unlockedGearMask: Int64 = TwinPropId.coachPeekBubble.bitMask, firstUnlockedDateByProp: [TwinPropId: String] = [:],
                verifiedSailingDays: Int = 0, verifiedRunningDays: Int = 0, verifiedCyclingDays: Int = 0, verifiedTriathlonDays: Int = 0,
                verifiedStrengthDays: Int = 0, honoredRestDays: Int = 0, verifiedSleepNights: Int = 0, confirmedPkDays: Int = 0,
                popperNullVerdictCount: Int = 0, confirmedTrialCount: Int = 0) {
        self.daysScanned = daysScanned
        self.wornDaysCount = wornDaysCount
        self.lifetimeXp = lifetimeXp
        self.level = level
        self.unlockedGearMask = unlockedGearMask
        self.firstUnlockedDateByProp = firstUnlockedDateByProp
        self.verifiedSailingDays = verifiedSailingDays
        self.verifiedRunningDays = verifiedRunningDays
        self.verifiedCyclingDays = verifiedCyclingDays
        self.verifiedTriathlonDays = verifiedTriathlonDays
        self.verifiedStrengthDays = verifiedStrengthDays
        self.honoredRestDays = honoredRestDays
        self.verifiedSleepNights = verifiedSleepNights
        self.confirmedPkDays = confirmedPkDays
        self.popperNullVerdictCount = popperNullVerdictCount
        self.confirmedTrialCount = confirmedTrialCount
    }

    package func isUnlocked(_ prop: TwinPropId) -> Bool { unlockedGearMask & prop.bitMask != 0 }

    /// `firstUnlockedDateByProp` in `TwinPropId` declaration order (the gear bit order). Swift `Dictionary` iteration
    /// order changes from launch to launch, so lists read this, never the map (D38 B3).
    package var firstUnlockedDatesInPropOrder: [(prop: TwinPropId, date: String)] {
        TwinPropId.allCases.compactMap { prop in firstUnlockedDateByProp[prop].map { (prop, $0) } }
    }

}

/// Gates: `G1..G4` (`WorkoutProvenanceVerifier`), `G5` verified sleep, `G6` one PK credit per civil day, `G7` audited
/// N-of-1 trials, Red-Day rest parity, and the Karl Popper null-verdict bonus.
package enum ActivityUnlockLedger {
    package static let xpWornDay: Int64 = 10
    package static let xpVerifiedSleep: Int64 = 15
    package static let xpCleanBedtimeCaffeine: Int64 = 5
    package static let xpRestHonoredParity: Int64 = 25
    package static let xpVerifiedWorkoutDay: Int64 = 20
    package static let xpPkDay: Int64 = 10
    package static let xpConfirmedTrial: Int64 = 30
    package static let xpPopperNullVerdict: Int64 = 60

    package static let minVerifiedSleepMinutes = 420.0
    package static let minEditedSleepHrCoverage = 0.75
    package static let maxRestHonoredStrain = 8.0
    package static let minPopperAdherencePct = 80.0
    package static let maxPopperConfounderPct = 25.0
    package static let minTrialPhaseDays = 3

    /// Monotonic level curve: about 900 worn days lands in Lv. 42-46.
    static func levelForXp(_ xp: Int64) -> Int {
        min(max((1.0 + 0.42 * Double(xp.coerceAtLeast(0)).squareRoot()).kotlinToInt, 1), 200)
    }

    private static func isAudited(_ e: EvidenceEntry) -> Bool {
        e.adherencePct.isFinite && e.confounderOverlapPct.isFinite && e.adherencePct >= minPopperAdherencePct
            && e.confounderOverlapPct <= maxPopperConfounderPct && e.effect.baselineCount >= minTrialPhaseDays
            && e.effect.activeCount >= minTrialPhaseDays
    }

    /// An audited entry that earns the Popper null-verdict `2x` bonus.
    static func isPopperNullVerdict(_ entry: EvidenceEntry) -> Bool { entry.isPreservedNegative && isAudited(entry) }

    /// An audited clean confirmed verdict.
    static func isCleanConfirmedVerdict(_ entry: EvidenceEntry) -> Bool { entry.verdict == .confirmed && isAudited(entry) }

    /// Order-independent: the last record per `civilDateIso` wins, then days run in UTF-16 date order.
    package static func evaluate<S: Sequence>(_ rawDays: S) -> UnlockLedgerEvaluation where S.Element == ArchiveDayRecord {
        // Keys compare as UTF-16, as Kotlin `String` does, never by Unicode canonical equivalence (H5, D38 B2).
        var byDate: [[UInt16]: ArchiveDayRecord] = [:]
        for day in rawDays { byDate[Array(day.civilDateIso.utf16)] = day }
        let orderedDays = byDate.values.sorted { String.kotlinLess($0.civilDateIso, $1.civilDateIso) }

        var xp: Int64 = 0
        var wornDays = 0
        var gearMask = TwinPropId.coachPeekBubble.bitMask
        var firstDate: [TwinPropId: String] = [:]
        var sailDays = 0, runDays = 0, bikeDays = 0, triDays = 0, strengthDays = 0
        var restHonoredDays = 0, cleanSleepNights = 0, pkDays = 0, popperNullCount = 0, confirmedCount = 0
        var seenEvidenceIds = Set<[UInt16]>()

        func unlock(_ prop: TwinPropId, _ date: String) {
            if gearMask & prop.bitMask == 0 {
                gearMask |= prop.bitMask
                firstDate[prop] = date
            }
        }

        for day in orderedDays {
            let date = day.civilDateIso
            let finiteCharge = day.chargePct.flatMap { $0.isFinite ? $0 : nil }
            let finiteSleepMin = day.sleepMinutes.flatMap { $0.isFinite ? $0 : nil }
            let finiteSleepCov = day.sleepHrCoverage.flatMap { $0.isFinite ? $0 : nil }
            let finiteHrv = day.hrvRmssdMs.flatMap { $0.isFinite ? $0 : nil }
            let modalities = WorkoutProvenanceVerifier.resolveDayModalities(day.workouts, morningChargePct: finiteCharge)

            // G5: edited sleep needs >= 75 % optical HR coverage
            let sleepVerified = (finiteSleepMin ?? 0.0) >= minVerifiedSleepMinutes
                && (!day.editedSleep || (day.sleepHrCoverage == nil && finiteHrv != nil)
                    || (finiteSleepCov ?? 0.0) >= minEditedSleepHrCoverage)

            // Rest Mode settles only with the strap worn and strain < 8.0
            let settledRestHonored = day.wristValid && day.restModeHonored && day.dayStrain.isFinite && day.dayStrain < maxRestHonoredStrain

            if day.wristValid {
                wornDays += 1
                xp += xpWornDay
            }
            if sleepVerified {
                cleanSleepNights += 1
                xp += xpVerifiedSleep
                if day.bedtimeCaffeineMg.isFinite && day.bedtimeCaffeineMg < 20.0 { xp += xpCleanBedtimeCaffeine }
            }
            if settledRestHonored {
                restHonoredDays += 1
                xp += xpRestHonoredParity
            }
            if !modalities.isEmpty { xp += xpVerifiedWorkoutDay }
            // G6: one PK credit per civil day
            if day.hasConfirmedPkDose {
                pkDays += 1
                xp += xpPkDay
            }
            if day.awake01to05Excursion { unlock(.miningHeadlamp0142, date) }

            let redDaySuppressed = finiteCharge.map { $0 < WorkoutProvenanceVerifier.redChargeThresholdPct } ?? false
            let sailingVerifiedToday = modalities.contains(.sailing)
                || (day.sailingLoadScore.isFinite && day.sailingLoadScore > 0.0 && !redDaySuppressed)

            if sailingVerifiedToday {
                sailDays += 1
                unlock(.captainsHat, date)
                if sailDays >= 3 { unlock(.polarizedYachtShades, date) }
                if sailDays >= 5 { unlock(.tackingDinghyMount, date) }
                if sailDays >= 10 { unlock(.seaSprayAura, date) }
            }
            if modalities.contains(.running) {
                runDays += 1
                unlock(.terrySweatband, date)
                if runDays >= 3 { unlock(.carbonRunningShoes, date) }
                if runDays >= 10 { unlock(.speedLinesAura, date) }
            }
            if modalities.contains(.cycling) {
                bikeDays += 1
                unlock(.pixelRoadBicycle, date)
                if bikeDays >= 5 { unlock(.draftingTuckCape, date) }
            }
            if modalities.contains(.triathlon) {
                triDays += 1
                unlock(.triAeroHelmet, date)
                unlock(.pixelRoadBicycle, date)
            }
            if modalities.contains(.strength) {
                strengthDays += 1
                unlock(.tinyKettlebell, date)
                if strengthDays >= 8 { unlock(.chalkClapAura, date) }
            }

            if restHonoredDays >= 1 { unlock(.knittedBayerBlanket, date) }
            if restHonoredDays >= 3 {
                unlock(.campfireChair, date)
                unlock(.sourdoughLoaf, date)
            }
            if cleanSleepNights >= 7 { unlock(.sleepCap, date) }
            if pkDays >= 1 { unlock(.mokaEspressoPot, date) }

            // G7: N-of-1 lab and the Popper null-verdict bonus (deduplicated by evidenceId)
            if day.activeTrialPhase == .activeStack || day.activeTrialPhase == .washout { unlock(.labGoggles, date) }
            for ev in day.auditedEvidenceEntries {
                if !seenEvidenceIds.insert(Array(ev.evidenceId.utf16)).inserted { continue }
                if ev.effect.baselineCount >= minTrialPhaseDays && ev.effect.activeCount >= minTrialPhaseDays { unlock(.labGoggles, date) }
                if isPopperNullVerdict(ev) {
                    popperNullCount += 1
                    xp += xpPopperNullVerdict
                    unlock(.occamsRazorCrest, date)
                    unlock(.tinfoilNootropicCrown, date)
                } else if isCleanConfirmedVerdict(ev) {
                    confirmedCount += 1
                    xp += xpConfirmedTrial
                }
            }
        }

        return UnlockLedgerEvaluation(
            daysScanned: orderedDays.count, wornDaysCount: wornDays, lifetimeXp: xp, level: levelForXp(xp), unlockedGearMask: gearMask,
            firstUnlockedDateByProp: firstDate, verifiedSailingDays: sailDays, verifiedRunningDays: runDays,
            verifiedCyclingDays: bikeDays, verifiedTriathlonDays: triDays, verifiedStrengthDays: strengthDays,
            honoredRestDays: restHonoredDays, verifiedSleepNights: cleanSleepNights, confirmedPkDays: pkDays,
            popperNullVerdictCount: popperNullCount, confirmedTrialCount: confirmedCount)
    }
}
