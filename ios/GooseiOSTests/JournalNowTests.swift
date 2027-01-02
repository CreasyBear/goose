import CoreGraphics
import Foundation
import GooseAppState
import GooseBiohack
import Testing
@testable import GooseiOS

/// The caffeine at bed, against the golden fixtures: it is the number Today prints, and never a zero.
@MainActor
struct JournalNowTests {
    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<2 { root.deleteLastPathComponent() }
        return root
    }

    private static let fixtures = ["00_zero_compounds", "01_twelve_simultaneous_multi_route",
                                   "02_sparse_90d_gaps_missing_spo2", "03_dst_transition_week",
                                   "04_uncalibrated_night2_baseline", "05_late_night_0215_log"]

    private func bundle(_ id: String) throws -> GooseSnapshotBundle {
        let path = Self.repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json").path
        return GooseSnapshotBundle(golden: try GooseGoldenFixtureBoot.load(path))
    }

    /// Today's row and the hero read one field of the core, so neither can say another amount than the other. The hero is not there under
    /// its floor.
    private func expectHeroMatchesToday(_ bundle: GooseSnapshotBundle, _ note: String) throws {
        let mg = bundle.today.caffeine.atBedtimeMg, row = try #require(TodayMetrics.rows(bundle, isToday: true).last)
        if row.shown.hasValue { #expect(row.shown == .value(GooseFormatter.level(mg, unit: .mg)), "\(note): \(row.shown)") }
        if let hero = JournalPage.bedHero(bundle) {
            #expect(hero.amount == TodayHorologyDial.atBedAmount(mg) && row.shown.hasValue, "\(note): hero \(hero.amount), Today \(row.shown)")
            #expect(!JournalPage.printsZero(hero.amount), "\(note): a zero hero")
        } else {
            #expect(mg < JournalPage.bedHeroFloorMg, "\(note): no hero, Today \(row.shown)")
        }
    }

    // MARK: - J1: the hero is Today's number

    @Test func theHeroIsTheAtBedNumberTodayPrintsForEveryFixture() throws {
        for id in Self.fixtures {
            try expectHeroMatchesToday(try bundle(id), id)
        }
        // Twelve compounds: 47.7 mg of caffeine at bed is Today's `48 mg est.`, solved at the snapshot's bedtime.
        let twelve = try bundle("01_twelve_simultaneous_multi_route")
        let hero = try #require(JournalPage.bedHero(twelve))
        #expect(hero.amount == "48" && hero.unit == "mg")
        #expect(hero.caption == "Caffeine at bed · \(GooseFormat.clock24(twelve.today.bedtimeEpochSec, twelve.timeZone))")
        // Nothing logged: no hero at all, never a zero one.
        #expect(JournalPage.bedHero(try bundle("00_zero_compounds")) == nil)
    }

    @Test func theHeroAndTodayAgreeAcrossTheFloorAndNeverShowZero() throws {
        let base = try bundle("01_twelve_simultaneous_multi_route")
        for mg in [0, 0.2, 0.49, 0.5, 0.51, 0.9, 1.5, 2.4, 9.36, 47.7, 199.5] {
            var snapshot = base
            snapshot.today.caffeine.atBedtimeMg = mg
            try expectHeroMatchesToday(snapshot, "\(mg) mg")
            if mg < JournalPage.bedHeroFloorMg { #expect(JournalPage.bedHero(snapshot) == nil, "\(mg) mg") }
        }
    }

}
