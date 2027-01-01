import Foundation
@testable import GooseAppState
import GooseBiohack
import Testing

/// Stage C seams that live in Swift Core: the Trends exposure ribbon carries every drawn compound (no top-four cap),
/// and the dose-derived behaviours are one engine for live, sample and golden data.
@Suite struct StageCSeamTests {
    private static let zone = GooseZoneRecord(offsetSec: 0)

    private static func dose(_ id: String, _ compound: String, _ iso: String, amount: Double = 100,
                             unit: DoseUnit = .mg) -> GooseDoseRecord {
        let at = Int64(ISO8601DateFormatter().date(from: iso)!.timeIntervalSince1970)
        return GooseDoseRecord(id: id, compoundId: compound, amount: amount, unit: unit, takenAtEpochSec: at)
    }

    @Test func trendsOverlaysEveryCompoundThatHasACurve() throws {
        let compounds = ["caffeine", "l_theanine", "melatonin_ir", "tirzepatide_sc", "semaglutide_sc", "nicotine_buccal"]
        var doses: [GooseDoseRecord] = []
        for (index, compound) in compounds.enumerated() {
            for day in 0..<(index + 2) {
                doses.append(Self.dose("\(compound)-\(day)", compound,
                                       String(format: "2026-03-%02dT08:00:00Z", 1 + day), amount: 1))
            }
        }
        let snapshot = try TrendsSnapshot.build(TrendsInputs(zone: Self.zone, endDayIso: "2026-03-10", days: [],
                                                             doses: doses))
        let drawn = Set(snapshot.overlays.map(\.compoundId))
        #expect(drawn.count == compounds.count, "\(drawn)")
        #expect(drawn.count > 4)
        // Most doses first, both windows each.
        #expect(snapshot.overlays.first?.compoundId == "nicotine_buccal")
        #expect(snapshot.overlays.count == compounds.count * TrendsSnapshot.windows.count)
    }

    @Test func doseDerivedBehavioursAreOneEngineForDosesAndDoseMarks() throws {
        let perth = PkZone.timeZone(TimeZone(identifier: "Australia/Perth")!)
        let doses = [
            Self.dose("c1", "caffeine", "2026-03-07T01:00:00Z", amount: 200),
            Self.dose("c1", "caffeine", "2026-03-07T01:00:00Z", amount: 200), // the same dose from a second input list
            Self.dose("e1", "ethanol", "2026-03-07T18:15:00Z", amount: 14, unit: .g),  // 02:15 next morning in Perth
            Self.dose("t1", "testosterone_cyp_im", "2026-03-07T02:00:00Z"),
            Self.dose("g1", "tirzepatide_sc", "2026-03-07T03:00:00Z", amount: 5),
        ]
        let fromDoses = BehaviourDoseDerivation.derive(BehaviourDoseDerivation.intakes(doses: doses),
                                                       dayIso: "2026-03-07", zone: perth)
        #expect(fromDoses.map(\.id) == ["caffeine", "alcohol", "glp1"])
        #expect(fromDoses.first?.doseIds == ["c1"])
        #expect(fromDoses.first?.intakes.first?.amount == 200)

        // A fixture's dose marks give the same answers, with no amount invented.
        let marks = doses.map { TodaySnapshot.DoseMark(compoundId: $0.compoundId, takenAtEpochSec: $0.takenAtEpochSec) }
        let fromMarks = BehaviourDoseDerivation.derive(BehaviourDoseDerivation.intakes(marks: marks),
                                                       dayIso: "2026-03-07", zone: perth)
        #expect(fromMarks.map(\.id) == fromDoses.map(\.id))
        #expect(fromMarks.allSatisfy { $0.intakes.allSatisfy { $0.amount == nil && $0.unit == nil } })
        #expect(BehaviourDoseDerivation.derive(BehaviourDoseDerivation.intakes(doses: doses), dayIso: "2026-03-08",
                                               zone: perth).isEmpty)
        #expect(Set(BehaviourDoseDerivation.replacedQuestions) == [
            "Did you have caffeine late in the day?", "Did you drink any alcohol?", "Did you take magnesium?",
        ])
    }
}
