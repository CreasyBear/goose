import Foundation
import GooseAppState
import GooseBiohack
import Testing
@testable import GooseiOS

/// "Caffeine at bed" on Today: the core's own amount, against what may be left at bed, and never a zero that nobody took.
@MainActor
struct TodayCaffeineAtBedTests {
    private func row(_ doses: [(mg: Double, hoursBeforeBed: Double)]) async throws -> (row: TodayMetric, mg: Double) {
        let bed = try await SamplePerson.bundle().today.bedtimeEpochSec
        let bundle = try await SamplePerson.bundle { inputs in
            inputs.today.mealEpochsSec = []
            inputs.today.doses = doses.enumerated().map {
                GooseDoseRecord(id: "caf-\($0.offset)", compoundId: "caffeine", amount: $0.element.mg, unit: .mg,
                                takenAtEpochSec: bed - Int64($0.element.hoursBeforeBed * 3_600))
            }
        }
        let row = try #require(TodayMetrics.rows(bundle, isToday: true).last)
        #expect(row.kind == .caffeineAtBed)
        return (row, bundle.today.caffeine.atBedtimeMg)
    }

    @Test func itIsTheCoresAmountAndSaysWhichSideOfTheLimitItIsOn() async throws {
        let limit = try #require(try await JournalLevels.limit("caffeine", in: SamplePerson.bundle()))
        for (dose, isAbove) in [(300.0, true), (20.0, false)] {
            let (row, mg) = try await row([(dose, 6.1)])
            #expect(mg > 0 && (mg > limit) == isAbove, "\(mg) mg of \(dose)")
            #expect(row.shown == .value(GooseFormatter.level(mg, unit: .mg)) && row.track.marker == mg)
            #expect(row.note == GooseFormatter.againstLimit(GooseFormatter.amount(limit, unit: .mg), isAbove: isAbove))
            #expect(row.noteTone == (isAbove ? .middle : .none))
        }
    }

    @Test func withNoCaffeineItSaysNotLogged() async throws {
        let (row, _) = try await row([])
        #expect(row.shown == .missing(.notLogged) && row.track.marker == nil)
    }

    /// The Doses row is the shell's own way to a named page: Journal on Doses, whatever segment it was last left on, with nothing pushed.
    @Test func theDosesRowOpensJournalOnDoses() {
        let nav = GooseNavigator()
        nav.selectJournal(.food)
        nav.openJournal(.doses)
        #expect(nav.tab == .journal && nav.journalSegment == .doses && nav.path.isEmpty)
    }
}
