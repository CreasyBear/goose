import GooseAppState
import GooseBiohack
import SwiftUI

/// Everything Trends renders besides the daily series, read once from one source: the golden snapshot a fixture launch
/// carries, or the bundle a live or sample read built. Every number in it was computed by the Swift Core
/// (`AlignedNightsSnapshot`, `ProgramRollupSnapshot`, `BiomarkerIntervalSummary`, `CalibrationSnapshot`); this type only
/// gathers them, so the cards below never re-derive a baseline or a delta.
struct TrendsHistory: Sendable {
    /// Every compound in the wearer's history, catalogue ids, first-seen order. No whitelist and no cap.
    let compounds: [String]
    /// One alignment per compound, abstaining below `AlignedNightsSnapshot.requiredEvents`.
    let alignedNights: [AlignedNightsSnapshot]
    /// The doses this screen knows of, per compound (live: every logged dose; fixture: the dose marks, which have a moment and no amount).
    let doses: [String: [GooseDoseRecord]]
    let timeZone: TimeZone
    let calibration: CalibrationSnapshot
    let programRollups: [ProgramRollupSnapshot]
    /// Longitudinal lab deltas, trends' and every rollup's, de-duplicated by marker and draw dates.
    let biomarkerDeltas: [BiomarkerIntervalSummary]
    let roles: [String: GooseSeriesTint]
    /// The rest and sick days could not be read, so no night is compared.
    var nightsNotLoaded = false

    init(compounds: [String], alignedNights: [AlignedNightsSnapshot], doses: [String: [GooseDoseRecord]],
         timeZone: TimeZone, calibration: CalibrationSnapshot, programRollups: [ProgramRollupSnapshot],
         biomarkerDeltas: [BiomarkerIntervalSummary], compoundSlots: [String: Int]) {
        let ids = TrendsCompoundColors.unique(compounds)
        self.compounds = ids
        self.alignedNights = alignedNights
        self.doses = doses
        self.timeZone = timeZone
        self.calibration = calibration
        self.programRollups = programRollups
        self.biomarkerDeltas = Self.dedupe(biomarkerDeltas + programRollups.flatMap(\.biomarkerDeltas))
        roles = TrendsCompoundColors.assign(ids, slots: compoundSlots)
    }

    /// A fixture launch: the file's own alignments, rollups and lab deltas, never recomputed.
    init(golden: GooseGoldenSnapshot) {
        let zone = TimeZone(identifier: golden.timeZoneId) ?? .gmt
        let marks = golden.today.doseMarks.map {
            GooseDoseRecord(id: "", compoundId: $0.compoundId, amount: 0, unit: .mg, takenAtEpochSec: $0.takenAtEpochSec, doseUnknown: true)
        }
        self.init(compounds: Self.compoundIds(golden: golden), alignedNights: golden.alignedNights,
                  doses: Dictionary(grouping: marks) { TrendsCompoundColors.key($0.compoundId) }, timeZone: zone,
                  calibration: golden.calibration, programRollups: golden.programRollups,
                  biomarkerDeltas: golden.trends.biomarkerDeltas,
                  compoundSlots: GooseSnapshotBundle.compoundSlots(golden: golden))
    }

    /// A live or sample read: alignments, program rollups, and lab deltas come straight from `bundle` (`GooseSnapshotBuilder`).
    init(bundle: GooseSnapshotBundle) {
        let trends = bundle.inputs.trends
        let doses = trends.doses + bundle.inputs.today.doses
        let ids = Self.compoundIds(bundle: bundle)
        let status = bundle.calibration ?? GooseCalibrationStatus.seeded(from: trends.days, through: trends.endDayIso)
        self.init(compounds: ids, alignedNights: bundle.alignedNights,
                  doses: Dictionary(grouping: doses) { TrendsCompoundColors.key($0.compoundId) },
                  timeZone: bundle.timeZone, calibration: CalibrationSnapshot(status),
                  programRollups: bundle.programRollups, biomarkerDeltas: bundle.trends.biomarkerDeltas,
                  compoundSlots: bundle.compoundSlots)
        nightsNotLoaded = trends.daysLeftOutUnread
    }

    /// Every compound a fixture carries, in first-seen order.
    static func compoundIds(golden: GooseGoldenSnapshot) -> [String] {
        TrendsCompoundColors.unique(golden.alignedNights.map(\.compoundId) + golden.trends.overlays.map(\.compoundId)
            + golden.pkOverlay.lanes.map(\.compoundId) + golden.substances.rivers.map(\.compoundId)
            + golden.today.doseMarks.map(\.compoundId))
    }

    /// Every compound a live or sample bundle carries, most recently dosed first.
    static func compoundIds(bundle: GooseSnapshotBundle) -> [String] {
        let doses = bundle.inputs.trends.doses + bundle.inputs.today.doses
        return TrendsCompoundColors.unique(doses.sorted { $0.takenAtEpochSec > $1.takenAtEpochSec }.map(\.compoundId)
            + bundle.trends.overlays.map(\.compoundId) + bundle.pkOverlay.lanes.map(\.compoundId))
    }

    /// The colour roles every Trends screen uses: the same history, so the same role per compound everywhere.
    @MainActor
    static func roles(model: GooseAppModel, bundle: GooseSnapshotBundle) -> [String: GooseSeriesTint] {
        TrendsCompoundColors.assign(model.goldenFixture.map(compoundIds(golden:)) ?? compoundIds(bundle: bundle),
                                   slots: bundle.compoundSlots)
    }

    /// The alignment for any compound id at all. An id with no snapshot abstains with the events this screen knows.
    func aligned(_ compoundId: String) -> AlignedNightsSnapshot {
        let key = TrendsCompoundColors.key(compoundId)
        if let found = alignedNights.first(where: { TrendsCompoundColors.key($0.compoundId) == key }) { return found }
        let nights = Set((doses[key] ?? []).map(nightZero))
        return .abstained(compoundId: key, eventCount: nights.count)
    }

    /// Night 0 of a dose: the first sleep that ends after it, by the core's one rule, filed under the day it ends on. A
    /// `02:15` log and one at `21:00` the evening before share it.
    private func nightZero(_ dose: GooseDoseRecord) -> PkLocalDate {
        DoseDueSlots.nightDay(afterDoseOn: dose.logicalDay(or: .timeZone(timeZone)))
    }

    /// The latest logged dose of a compound and its Night 0, when this screen knows one.
    func latestNightZero(_ compoundId: String) -> (epochSec: Int64, night: PkLocalDate)? {
        guard let last = doses[TrendsCompoundColors.key(compoundId)]?.max(by: { $0.takenAtEpochSec < $1.takenAtEpochSec }) else { return nil }
        return (last.takenAtEpochSec, nightZero(last))
    }

    static func dedupe(_ deltas: [BiomarkerIntervalSummary]) -> [BiomarkerIntervalSummary] {
        var seen = Set<String>()
        return deltas.filter { seen.insert("\($0.markerKey)|\($0.previousDate ?? "")|\($0.latestDate)").inserted }
            .sorted { $0.latestDate == $1.latestDate ? $0.displayName < $1.displayName : $0.latestDate > $1.latestDate }
    }

    /// The programs whose window overlaps `[from, to]` (ISO days): the exposure a lab interval actually spans.
    func programs(overlapping from: String?, _ to: String) -> [ProgramRollupSnapshot] {
        programRollups.filter { rollup in
            rollup.startDayIso <= to && (from.map { start in (rollup.endDayIso ?? to) >= start } ?? true)
        }
    }
}

/// Builds `TrendsHistory` once per bundle, not once per frame.
@MainActor
final class TrendsHistoryCache {
    private var key: String?
    private var cached: TrendsHistory?

    func resolve(model: GooseAppModel, bundle: GooseSnapshotBundle?) -> TrendsHistory? {
        guard let bundle else { return nil }
        let next = "\(model.bundleSerial)|\(bundle.trends.endDayIso)|\(model.goldenFixture?.fixtureId ?? model.goldenFixtureV4?.fixtureId ?? "")"
        if next == key, let cached { return cached }
        let history = model.goldenFixture.map(TrendsHistory.init(golden:)) ?? TrendsHistory(bundle: bundle)
        key = next
        cached = history
        return history
    }
}
