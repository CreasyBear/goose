// `Nof1ProtocolEngine.kt`: the N-of-1 trial lifecycle (hypothesis -> baseline -> active -> washout -> verdict) with frozen
// protocols, confounder-overlap and adherence gates, and negative results kept in the Evidence Ledger. The verdict runs
// `BlockBootstrapStats` (seeded `KotlinXorWow`, R6 §1.6 H1). The record types are the store's
// (`Store/BiohackStoreModels.swift`); this file adds their behaviour.

import StrandCore

/// Swift stand-in for Kotlin `IllegalStateException` thrown by `check(...)`.
package struct KotlinIllegalState: Error, Hashable, CustomStringConvertible, Sendable {
    package let message: String
    package init(_ message: String) { self.message = message }
    package var description: String { message }
}

@inline(__always)
func kotlinCheck(_ condition: Bool, _ message: @autoclosure () -> String) throws {
    if !condition { throw KotlinIllegalState(message()) }
}

extension ProtocolState {
    public var label: String {
        switch self {
        case .hypothesis: "HYPOTHESIS"
        case .baselineGate: "BASELINE"
        case .activeStack: "ACTIVE"
        case .washout: "WASHOUT"
        case .verdictAudit: "VERDICT"
        case .confirmed: "CONFIRMED"
        case .inconclusive: "INCONCLUSIVE"
        case .negative: "NEGATIVE"
        case .confounded: "CONFOUNDED"
        }
    }

    public var stepperIndex: Int {
        switch self {
        case .hypothesis: 0
        case .baselineGate: 1
        case .activeStack: 2
        case .washout: 3
        case .verdictAudit, .confirmed, .inconclusive, .negative, .confounded: 4
        }
    }
}

extension ConfounderType {
    public var label: String {
        switch self {
        case .fever: "Fever"
        case .alcohol: "Alcohol"
        case .extremeStrain: "Extreme Strain"
        case .lateMeal: "Late Meal"
        case .travel: "Travel / Jet Lag"
        case .illness: "Illness"
        }
    }
}

extension FrozenTrialProtocol {
    public var singleBlockWarning: Bool { requiresCrossover }
}

extension EvidenceEntry {
    public var isPreservedNegative: Bool { verdict == .negative }
}

extension TrialRecord {
    /// Active-phase adherence %: days with `doseTaken == true` over all active days.
    public var adherencePct: Double { adherence.value }

    /// Baseline days with at least one confounder, %.
    public var baselineConfounderOverlapPct: Double { baselineOverlap.value }

    /// Active days with at least one confounder, %.
    public var activeConfounderOverlapPct: Double { activeOverlap.value }

    /// Worst-phase confounder overlap % across baseline and active.
    public var confounderOverlapPct: Double { max(baselineOverlap, activeOverlap).value }

    fileprivate var adherence: Percentage { Self.percent(activeObservations) { $0.doseTaken == true } }
    fileprivate var baselineOverlap: Percentage { Self.percent(baselineObservations) { !$0.confounders.isEmpty } }
    fileprivate var activeOverlap: Percentage { Self.percent(activeObservations) { !$0.confounders.isEmpty } }

    /// Consecutive calendar days with explicit `doseTaken == false` from the end of the washout.
    public var consecutiveCleanWashoutDays: Int {
        var clean = 0
        var laterDate: CivilDate?
        // Keep wire-key ordering: an invalid key at the tail must still break the streak.
        for obs in washoutObservations.kotlinSortedBy({ String.kotlinLess($0.date, $1.date) }).reversed() {
            guard obs.doseTaken == false, let date = CivilDate(iso: obs.date) else { break }
            if let laterDate, date.days(to: laterDate) != 1 { break }
            clean += 1
            laterDate = date
        }
        return clean
    }

    var allObservedConfounders: Set<ConfounderType> {
        Set((baselineObservations + activeObservations + washoutObservations).flatMap(\.confounders))
    }

    public var canAdvanceFromBaseline: Bool { state == .baselineGate && baselineObservations.count >= protocolSpec.baselineDaysRequired }

    public var canAdvanceFromActive: Bool { state == .activeStack && activeObservations.count >= protocolSpec.activeDaysRequired }

    public var canAdvanceFromWashout: Bool { state == .washout && consecutiveCleanWashoutDays >= protocolSpec.washoutDays }

    private static func percent(_ observations: [DailyTrialObservation], _ counted: (DailyTrialObservation) -> Bool) -> Percentage {
        let count = observations.reduce(into: 0) { if counted($1) { $0 += 1 } }
        let value = observations.isEmpty ? 0 : (Double(count) / Double(observations.count)) * 100
        return Percentage(value)!
    }

    func transitionTo(_ target: ProtocolState, _ nowSec: Int64, _ note: String) -> TrialRecord {
        var copy = self
        copy.state = target
        copy.transitions.append(ProtocolTransition(from: state, to: target, timestampSec: nowSec, note: note))
        return copy
    }
}

public enum Nof1ProtocolEngine {
    /// Pairs a morning sleep/vital reading day with the preceding `04:00` biological dose day (`DoseDueSlots.nightDay` inverse).
    public static func doseDay(ofNight nightDayIso: String) -> String {
        PkLocalDate(iso: nightDayIso)?.plusDays(-1).description ?? nightDayIso
    }

    public static func createFrozenTrial(
        trialId: String, hypothesisId: String, hypothesisStatement: String, competingHypothesis: String, compound: String,
        doseMg: Double, timingRule: String, primaryMetric: PrimaryMetric, expectedDirection: EffectDirection,
        baselineDaysRequired: Int = 14, activeDaysRequired: Int = 14, washoutDays: Int = 7, minAdherencePct: Double = 80.0,
        maxConfounderOverlapPct: Double = 25.0, frozenAtEpochSec: Int64, notes: String = "", crossoverBlocks: Int = 1,
        doseUnit: DoseUnit = .mg
    ) throws -> TrialRecord {
        let spec = try FrozenTrialProtocol(
            trialId: trialId, hypothesisId: hypothesisId, hypothesisStatement: hypothesisStatement,
            competingHypothesis: competingHypothesis, compound: compound, doseMg: doseMg, timingRule: timingRule,
            primaryMetric: primaryMetric, expectedDirection: expectedDirection, baselineDaysRequired: baselineDaysRequired,
            activeDaysRequired: activeDaysRequired, washoutDays: washoutDays, minAdherencePct: minAdherencePct,
            maxConfounderOverlapPct: maxConfounderOverlapPct, frozenAtEpochSec: frozenAtEpochSec, notes: notes,
            crossoverBlocks: crossoverBlocks, doseUnit: doseUnit)
        return TrialRecord(protocolSpec: spec, state: .hypothesis)
    }

    /// Maps a journal outcome label onto a pre-registerable endpoint; total `"Sleep (min)"` is NOT deep sleep. `nil` when
    /// unsupported.
    package static func primaryMetricForJournalOutcome(_ outcome: String) -> PrimaryMetric? {
        let norm = outcome.kotlinTrim().lowercasedUS
        if norm.kotlinContains("hrv") { return .hrvMs }
        if norm.kotlinContains("resting hr") || norm.kotlinContains("rhr") { return .rhrBpm }
        if norm.kotlinContains("deep") { return .deepSleepMin }
        if norm.kotlinContains("recovery") || norm.kotlinContains("charge") { return .recoveryPct }
        return nil
    }

    /// The next `T-<N>` / `H-<N>` / `E-<N>` suffix above every stored trial and evidence id (never below `floor`).
    package static func nextMonotonicIdNumber(trials: [TrialRecord], evidence: [EvidenceEntry], floor: Int = 101) -> Int {
        var maxNum = Int32(truncatingIfNeeded: floor) &- 1
        func scanId(_ id: String) {
            let trimmed = Array(id.kotlinTrim().utf16)
            guard let dash = trimmed.lastIndex(of: UInt16(UInt8(ascii: "-"))) else { return }
            if let digits = kotlinToIntOrNull(trimmed[(dash + 1)...]), digits > maxNum { maxNum = digits }
        }
        for t in trials {
            scanId(t.protocolSpec.trialId)
            scanId(t.protocolSpec.hypothesisId)
            if let e = t.evidence {
                scanId(e.evidenceId)
                scanId(e.trialId)
                scanId(e.hypothesisId)
            }
        }
        for e in evidence {
            scanId(e.evidenceId)
            scanId(e.trialId)
            scanId(e.hypothesisId)
        }
        return Int(maxNum &+ 1)
    }

    /// Closes a still-active trial as `INCONCLUSIVE` before a replacement is frozen (one active trial at a time).
    package static func supersedeActiveTrial(_ trial: TrialRecord, nowSec: Int64, replacedByTrialId: String) throws -> TrialRecord {
        if trial.state.isTerminal { return trial }
        try pkRequire(!replacedByTrialId.isKotlinBlank, "replacedByTrialId must not be blank")
        return trial.transitionTo(.inconclusive, nowSec, "Superseded by \(replacedByTrialId) before verdict audit")
    }

    /// Ends a non-terminal trial early as `INCONCLUSIVE` without altering its frozen protocol (`DC-P3FBW-267`, `282`).
    package static func endActiveTrial(
        _ trial: TrialRecord,
        nowSec: Int64,
        reason: String = "Ended before verdict audit"
    ) throws -> TrialRecord {
        try kotlinCheck(!trial.state.isTerminal, "Cannot end terminal trial state \(trial.state.rawValue)")
        let trimmed = reason.kotlinTrim()
        return trial.transitionTo(.inconclusive, nowSec, trimmed.isEmpty ? "Ended before verdict audit" : trimmed)
    }

    /// Promotes a Ranked journal finding (`min(nYes, nNo) >= 10`, mapped outcome) into a frozen trial. It has no dose: the finding is about
    /// a yes or a no of the journal, and nobody has typed an amount.
    package static func promoteFromJournalImpact(
        _ finding: JournalImpactRow, trialId: String, hypothesisId: String, frozenAtEpochSec: Int64,
        timingRule: String? = nil, baselineDaysRequired: Int = 14, activeDaysRequired: Int = 14, washoutDays: Int = 7,
        openBaselineGate: Bool = true
    ) throws -> TrialRecord {
        let minGroup = JournalImpactEngine.minGroupSize
        guard finding.status == .ranked, let delta = finding.effectDelta else {
            throw PkInvalidArgument("Only Ranked journal findings (min(nYes, nNo) >= \(minGroup)) may be promoted")
        }
        try pkRequire(Swift.min(finding.nYes, finding.nNo) >= minGroup,
                      "Journal finding group size (\(finding.nYes)/\(finding.nNo)) is below minimum \(minGroup)")
        try pkRequire(delta.isFinite, "Journal finding effectDelta must be finite")
        guard let metric = primaryMetricForJournalOutcome(finding.outcome) else {
            throw PkInvalidArgument("Unsupported journal outcome for N-of-1 promotion: '\(finding.outcome)'")
        }
        let direction: EffectDirection = delta >= 0.0 ? .increase : .decrease
        let trimmedName = finding.displayName.kotlinTrim()
        let intervention = trimmedName.isEmpty ? finding.canonical : trimmedName
        let signedDelta = formatSigned(delta, metric.unit)
        let lagLabel = finding.lagDays == 0 ? "same day" : "lag +\(finding.lagDays)d"
        let trimmedTiming = timingRule?.kotlinTrim()
        let resolvedTiming = (trimmedTiming?.isEmpty == false ? trimmedTiming : nil) ?? "Journal behavior (\(lagLabel))"
        let trial = try createFrozenTrial(
            trialId: trialId, hypothesisId: hypothesisId,
            hypothesisStatement: "\(intervention) (\(lagLabel)) shifts \(metric.displayName) (journal obs \(signedDelta), n=\(finding.nYes)/\(finding.nNo))",
            competingHypothesis: "H0: Observational journal association reflects confounding or seasonal drift",
            compound: intervention, doseMg: 0, timingRule: resolvedTiming, primaryMetric: metric, expectedDirection: direction,
            baselineDaysRequired: baselineDaysRequired, activeDaysRequired: activeDaysRequired, washoutDays: washoutDays,
            frozenAtEpochSec: frozenAtEpochSec,
            notes: "\(FrozenTrialProtocol.promotedNotes) \(finding.canonical) -> \(finding.outcome) (\(lagLabel), Δ=\(signedDelta), fdr=\(finding.fdrSignificant))")
        return openBaselineGate ? try beginBaselineGate(trial, nowSec: frozenAtEpochSec) : trial
    }

    public static func beginBaselineGate(_ trial: TrialRecord, nowSec: Int64) throws -> TrialRecord {
        try kotlinCheck(trial.state == .hypothesis, "Cannot enter BASELINE_GATE from \(trial.state.rawValue)")
        return trial.transitionTo(.baselineGate, nowSec, "Protocol frozen; baseline gate opened")
    }

    package static func recordObservation(_ trial: TrialRecord, _ obs: DailyTrialObservation) throws -> TrialRecord {
        var copy = trial
        switch trial.state {
        case .baselineGate:
            copy.baselineObservations = upsertByDate(trial.baselineObservations, obs)
        case .activeStack:
            copy.activeObservations = upsertByDate(trial.activeObservations, obs)
        case .washout:
            let updated = upsertByDate(trial.washoutObservations, obs)
            copy.washoutObservations = updated
            copy.washoutBreachCount = updated.reduce(into: 0) { if $1.doseTaken == true { $0 += 1 } }
        default:
            throw KotlinIllegalState("Cannot record observation while in state \(trial.state.rawValue)")
        }
        return copy
    }

    static func startActiveStack(_ trial: TrialRecord, nowSec: Int64) throws -> TrialRecord {
        try kotlinCheck(trial.state == .baselineGate, "Cannot enter ACTIVE_STACK from \(trial.state.rawValue)")
        let n = trial.baselineObservations.count
        try kotlinCheck(n >= trial.protocolSpec.baselineDaysRequired,
                        "Baseline gate unmet: \(n)/\(trial.protocolSpec.baselineDaysRequired) days")
        return trial.transitionTo(.activeStack, nowSec, "Baseline gate passed (\(n) days)")
    }

    static func beginWashout(_ trial: TrialRecord, nowSec: Int64) throws -> TrialRecord {
        try kotlinCheck(trial.state == .activeStack, "Cannot enter WASHOUT from \(trial.state.rawValue)")
        let n = trial.activeObservations.count
        try kotlinCheck(n >= trial.protocolSpec.activeDaysRequired,
                        "Active phase incomplete: \(n)/\(trial.protocolSpec.activeDaysRequired) days")
        return trial.transitionTo(.washout, nowSec,
                                  "Active phase finished (\(n) days, adherence \(javaFormatFixed(trial.adherencePct, 0))%)")
    }

    package static func enterVerdictAudit(_ trial: TrialRecord, nowSec: Int64) throws -> TrialRecord {
        try kotlinCheck(trial.state == .washout,
                        "Cannot enter VERDICT_AUDIT from \(trial.state.rawValue); washout discipline is mandatory")
        let clean = trial.consecutiveCleanWashoutDays
        try kotlinCheck(clean >= trial.protocolSpec.washoutDays,
                        "Washout incomplete: \(clean)/\(trial.protocolSpec.washoutDays) consecutive clean days")
        return trial.transitionTo(.verdictAudit, nowSec, "Washout complete (\(clean) clean days)")
    }

    /// Single Swift transition machine advancing a trial one valid phase step (`DC-P3FBW-282`).
    package static func advancePhase(
        _ trial: TrialRecord,
        nowSec: Int64,
        evidenceId: String? = nil,
        fullHistorySeries: [DatedMetric] = [],
        leavingOut: Set<String>? = [],
        seed: Int64 = 42,
        bootstrapIterations: Int = 2000
    ) throws -> TrialRecord {
        switch trial.state {
        case .hypothesis:
            return try beginBaselineGate(trial, nowSec: nowSec)
        case .baselineGate:
            return try startActiveStack(trial, nowSec: nowSec)
        case .activeStack:
            return try beginWashout(trial, nowSec: nowSec)
        case .washout:
            return try enterVerdictAudit(trial, nowSec: nowSec)
        case .verdictAudit:
            guard let evidenceId else {
                throw PkInvalidArgument("evidenceId is required when finalizing VERDICT_AUDIT")
            }
            return try finalizeVerdict(
                trial,
                evidenceId: evidenceId,
                fullHistorySeries: fullHistorySeries,
                nowSec: nowSec,
                seed: seed,
                bootstrapIterations: bootstrapIterations,
                leavingOut: leavingOut
            )
        case .confirmed, .inconclusive, .negative, .confounded:
            throw KotlinIllegalState("Cannot advance terminal trial state \(trial.state.rawValue)")
        }
    }

    /// Gates confounder overlap and adherence, then assigns the bootstrap verdict and writes the Evidence Ledger entry.
    /// With `fullHistorySeries`, detrending runs over that history merged with the trial's own days.
    ///
    /// `leavingOut` are the rest and sick days (`CoreRead.daysLeftOut`). A day of the trial whose night is one of them is on
    /// neither side. nil when they could not be read: then it throws `DaysNotLoaded` and the trial waits,
    /// because a verdict is final.
    static func finalizeVerdict(
        _ trial: TrialRecord, evidenceId: String, fullHistorySeries: [DatedMetric] = [], nowSec: Int64, seed: Int64 = 42,
        bootstrapIterations: Int = 2000, leavingOut: Set<String>? = []
    ) throws -> TrialRecord {
        try kotlinCheck(trial.state == .verdictAudit,
                        "Cannot finalize verdict from \(trial.state.rawValue); must be in VERDICT_AUDIT")
        try pkRequire(!evidenceId.isKotlinBlank, "evidenceId must not be blank")
        guard let leavingOut else { throw DaysNotLoaded() }
        let spec = trial.protocolSpec
        let allObs = trial.baselineObservations + trial.activeObservations + trial.washoutObservations

        // LinkedHashMap semantics: a later duplicate date replaces the value; the combined list is then date-sorted.
        var merged: [String: Double] = [:]
        for m in fullHistorySeries { merged[m.date] = m.value }
        for o in allObs { merged[o.date] = o.metricValue }
        let combined = merged.map { DatedMetric(date: $0.key, value: $0.value) }.sorted { String.kotlinLess($0.date, $1.date) }

        let baselineDates = Set(trial.baselineObservations.map(\.date))
        let activeDates = Set(trial.activeObservations.map(\.date))
        // A day of the trial is named after its dose, and the night that answers it is filed a day later.
        let nightLeftOut = combined.map(\.date).filter { date in
            PkLocalDate(iso: date).map { leavingOut.contains(DoseDueSlots.nightDay(afterDoseOn: $0).description) } ?? false
        }
        let feverDates = Set(allObs.filter { $0.confounders.contains(.fever) }.map(\.date)).union(nightLeftOut)

        let detrended = try BlockBootstrapStats.detrendCausalTrailingMedian(combined, excludedBaselineDates: activeDates.union(feverDates))
        let baseRes = detrended.filter { !$0.abstained && baselineDates.contains($0.date) && !feverDates.contains($0.date) }.map(\.residual)
        let actRes = detrended.filter { !$0.abstained && activeDates.contains($0.date) && !feverDates.contains($0.date) }.map(\.residual)

        let stats: BlockBootstrapResult
        if !baseRes.isEmpty && !actRes.isEmpty {
            stats = try BlockBootstrapStats.movingBlockBootstrap(baselineResiduals: baseRes, activeResiduals: actRes,
                                                                 metric: spec.primaryMetric, iterations: bootstrapIterations, seed: seed)
        } else {
            stats = BlockBootstrapResult(metric: spec.primaryMetric, pointEstimate: 0.0, ciLower95: 0.0, ciUpper95: 0.0,
                                         baselineMeanResidual: 0.0, activeMeanResidual: 0.0, baselineCount: baseRes.count,
                                         activeCount: actRes.count, blockLengthDays: BlockBootstrapStats.defaultBlockLengthDays,
                                         bootstrapIterations: bootstrapIterations, practicalThreshold: spec.primaryMetric.practicalThreshold)
        }

        let evidence = auditEvidence(trial, stats: stats, evidenceId: evidenceId, nowSec: nowSec,
                                     leftOut: baselineDates.union(activeDates).intersection(nightLeftOut).count)
        var out = trial.transitionTo(evidence.verdict, nowSec, evidence.rationale)
        out.evidence = evidence
        return out
    }

    /// The journal cannot reconstruct an external wearable history inside its transaction.
    /// Apply the same verdict gates to the submitted interval and the *stored* trial days.
    static func acceptsVerdict(_ evidence: EvidenceEntry, for trial: TrialRecord) -> Bool {
        let spec = trial.protocolSpec
        let effect = evidence.effect
        guard trial.state == .verdictAudit, trial.evidence == nil,
              trial.baselineObservations.count >= spec.baselineDaysRequired,
              trial.activeObservations.count >= spec.activeDaysRequired,
              trial.consecutiveCleanWashoutDays >= spec.washoutDays,
              evidence.trialId == spec.trialId, evidence.hypothesisId == spec.hypothesisId,
              evidence.primaryMetric == spec.primaryMetric, evidence.expectedDirection == spec.expectedDirection,
              effect.metric == spec.primaryMetric, effect.practicalThreshold == spec.primaryMetric.practicalThreshold,
              (0...trial.baselineObservations.count).contains(effect.baselineCount),
              (0...trial.activeObservations.count).contains(effect.activeCount) else { return false }
        var lastDay: Int64?
        for phase in [trial.baselineObservations, trial.activeObservations, trial.washoutObservations] {
            for observation in phase.sorted(by: { $0.date < $1.date }) {
                guard let day = PkLocalDate(iso: observation.date)?.epochDay else { return false }
                if let lastDay, day <= lastDay { return false }
                lastDay = day
            }
        }
        let expected = auditEvidence(trial, stats: effect, evidenceId: evidence.evidenceId,
                                     nowSec: evidence.auditedAtEpochSec, leftOut: evidence.leftOut)
        return expected.verdict == evidence.verdict && expected.adherencePct == evidence.adherencePct
            && expected.confounderOverlapPct == evidence.confounderOverlapPct
            && expected.observedConfounders == evidence.observedConfounders
            && expected.washoutCleanDays == evidence.washoutCleanDays
    }

    private static func auditEvidence(_ trial: TrialRecord, stats: BlockBootstrapResult, evidenceId: String,
                                      nowSec: Int64, leftOut: Int) -> EvidenceEntry {
        let spec = trial.protocolSpec
        let adherence = trial.adherence
        let baselineOverlap = trial.baselineOverlap
        let activeOverlap = trial.activeOverlap
        let confounderOverlap = max(baselineOverlap, activeOverlap)
        // FrozenTrialProtocol validates these ranges when it accepts the wire values.
        let overlapCap = Percentage(spec.maxConfounderOverlapPct)!
        let adherenceFloor = Percentage(spec.minAdherencePct)!
        let observedOrdered = orderedConfounders(trial.baselineObservations + trial.activeObservations)
        let observedLabels = observedOrdered.map(\.label).joined(separator: ", ")
        let unit = spec.primaryMetric.unit
        let ci = "95% CI [\(formatSigned(stats.ciLower95)), \(formatSigned(stats.ciUpper95))]"
        let cap = javaFormatFixed(overlapCap.value, 0)

        let verdict: ProtocolState
        let rationale: String
        if baselineOverlap > overlapCap {
            verdict = .confounded
            rationale = "Baseline confounder overlap \(javaFormatFixed(baselineOverlap.value, 1))% exceeded \(cap)% cap (\(observedLabels))."
        } else if activeOverlap > overlapCap {
            verdict = .confounded
            rationale = "Active confounder overlap \(javaFormatFixed(activeOverlap.value, 1))% exceeded \(cap)% cap (\(observedLabels))."
        } else if adherence < adherenceFloor {
            verdict = .confounded
            rationale = "Adherence \(javaFormatFixed(adherence.value, 1))% fell below \(javaFormatFixed(adherenceFloor.value, 0))% pre-registered floor."
        } else if stats.baselineCount == 0 || stats.activeCount == 0 {
            verdict = .inconclusive
            rationale = "Insufficient non-abstained baseline or active nights for detrended inference."
        } else if stats.isConfirmedFor(spec.expectedDirection) {
            verdict = .confirmed
            rationale = "Detrended effect \(formatSigned(stats.pointEstimate, unit)) (\(ci)) exceeded practical threshold."
        } else if stats.isNegativeFor(spec.expectedDirection) {
            verdict = .negative
            rationale = "Preserved negative result: detrended effect \(formatSigned(stats.pointEstimate, unit)) (\(ci)) failed to support \(spec.hypothesisId)."
        } else {
            verdict = .inconclusive
            rationale = "\(ci) straddles null or practical threshold; insufficient precision."
        }

        let singleBlock = spec.requiresCrossover
        return EvidenceEntry(
            evidenceId: evidenceId, trialId: spec.trialId, hypothesisId: spec.hypothesisId, compound: spec.compound, doseMg: spec.dose?.amount ?? 0,
            doseUnit: spec.doseUnit,
            primaryMetric: spec.primaryMetric, expectedDirection: spec.expectedDirection, verdict: verdict, effect: stats,
            adherencePct: adherence.value, confounderOverlapPct: confounderOverlap.value, observedConfounders: Set(observedOrdered),
            washoutCleanDays: trial.consecutiveCleanWashoutDays, auditedAtEpochSec: nowSec, rationale: rationale,
            singleBlockWarning: singleBlock, requiresCrossover: singleBlock,
            leftOut: leftOut)
    }

    /// Kotlin `flatMap { it.confounders }.toSet()`: first-seen order across the days, each day in its own order (D37 B1).
    package static func orderedConfounders(_ observations: [DailyTrialObservation]) -> [ConfounderType] {
        DailyTrialObservation.unique(observations.flatMap(\.confounders))
    }

    private static func upsertByDate(_ list: [DailyTrialObservation], _ obs: DailyTrialObservation) -> [DailyTrialObservation] {
        var order: [String] = []
        var byDate: [String: DailyTrialObservation] = [:]
        for o in list + [obs] {
            if byDate.updateValue(o, forKey: o.date) == nil { order.append(o.date) }
        }
        return order.compactMap { byDate[$0] }.kotlinSortedBy { String.kotlinLess($0.date, $1.date) }
    }

    /// `String.format(Locale.US, "%s%.1f", sign, value)` plus an optional unit.
    static func formatSigned(_ value: Double, _ unit: String = "") -> String {
        let num = (value >= 0.0 ? "+" : "") + javaFormatFixed(value, 1)
        return unit.isEmpty ? num : "\(num) \(unit)"
    }
}

/// Kotlin `String.toIntOrNull()` on UTF-16 units: optional `+`/`-`, ASCII digits, 32-bit range.
/// shortcut: non-ASCII Unicode decimal digits (which Kotlin also accepts) are refused; upgrade if ids ever carry them.
func kotlinToIntOrNull(_ units: ArraySlice<UInt16>) -> Int32? {
    var i = units.startIndex
    var negative = false
    if i < units.endIndex, units[i] == 0x2D || units[i] == 0x2B {
        negative = units[i] == 0x2D
        i += 1
    }
    guard i < units.endIndex else { return nil }
    var value: Int64 = 0
    while i < units.endIndex {
        let u = units[i]
        guard u >= 0x30, u <= 0x39 else { return nil }
        value = value * 10 + Int64(u - 0x30)
        if value > Int64(Int32.max) + 1 { return nil }
        i += 1
    }
    if negative { value = -value }
    guard value >= Int64(Int32.min), value <= Int64(Int32.max) else { return nil }
    return Int32(value)
}

extension String {
    /// Kotlin `CharSequence.contains(other)`: a UTF-16 code-unit substring match (no Unicode canonical equivalence).
    func kotlinContains(_ other: String) -> Bool {
        let hay = Array(utf16), needle = Array(other.utf16)
        if needle.isEmpty { return true }
        if needle.count > hay.count { return false }
        for start in 0...(hay.count - needle.count) where hay[start..<(start + needle.count)].elementsEqual(needle) { return true }
        return false
    }

    /// Kotlin `trim()`: strips leading/trailing `Char.isWhitespace()` UTF-16 units.
    func kotlinTrim() -> String {
        let units = Array(utf16)
        var lo = 0, hi = units.count
        while lo < hi, kotlinIsWhitespace(units[lo]) { lo += 1 }
        while hi > lo, kotlinIsWhitespace(units[hi - 1]) { hi -= 1 }
        return String(decoding: units[lo..<hi], as: UTF16.self)
    }
}

/// Kotlin `Char.isWhitespace()` = Java `Character.isWhitespace(ch) || Character.isSpaceChar(ch)`: Unicode Zs/Zl/Zp plus
/// `\t \n \u{0B} \f \r` and `\u{1C}...\u{1F}`. A lone surrogate is not whitespace.
func kotlinIsWhitespace(_ u: UInt16) -> Bool {
    if (0x09...0x0D).contains(u) || (0x1C...0x1F).contains(u) { return true }
    guard let scalar = Unicode.Scalar(u) else { return false }
    switch scalar.properties.generalCategory {
    case .spaceSeparator, .lineSeparator, .paragraphSeparator: return true
    default: return false
    }
}
