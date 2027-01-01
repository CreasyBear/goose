import Foundation
import GooseAppState
import GooseBiohack
import Testing
@testable import GooseiOS

/// One meal rule for the fed state on both phones (PK parity spec §1.2): the wearer's food entries plus the last-meal
/// times their metabolic logs record, bounded by the window the doses come from, de-duplicated and sorted.
///
/// Before this the iPhone's list held food entries only, so a last-meal time the wearer logged by hand never shifted a
/// dose; the Swift core's own ops held every last-meal time ever logged, so a stale one could shift an old dose.
struct LivePkMealsTests {
    private static let day: Int64 = 1_772_942_400 // 2026-03-08 04:00 UTC, a biological day's opening
    private static let dosedAt: Int64 = day + 8 * 3_600 // 12:00
    private static let now: Int64 = dosedAt + 3 * 3_600 // 15:00
    private static let bedtime: Int64 = day + 18 * 3_600 // 22:00

    private static func reads(loggedMeals: [Int64], fed: FedState? = nil,
                              food: [GooseFoodEntry] = []) -> GooseLiveInputs.Reads {
        var r = GooseLiveInputs.Reads(
            now: Date(timeIntervalSince1970: Double(now)), timeZone: .gmt,
            doses: [GooseDoseRecord(id: "caf-1", compoundId: "caffeine", amount: 100, unit: .mg,
                                    takenAtEpochSec: dosedAt, fedState: fed)],
            schedules: [], food: food, metrics: [])
        r.loggedMealEpochsSec = loggedMeals
        r.plannedBedtimeEpochSec = bedtime
        return r
    }

    private static func caffeineNow(_ reads: GooseLiveInputs.Reads) throws -> Double {
        try TodaySnapshot.build(GooseLiveInputs.make(reads).today).caffeine.activeNowMg
    }

    /// The window: the dose read's own lookback, widened by the fed window on both sides, and nothing older or newer.
    @Test func onlyTheLastMealTimesOfTheDoseWindowJoinTheMealList() {
        let lookbackStart = Self.day, windowEnd = Self.now
        let logs = [Int64(-1), lookbackStart - PkSolver.fedLookbackBeforeDoseSec - 1,
                    lookbackStart - PkSolver.fedLookbackBeforeDoseSec,
                    lookbackStart + 60, windowEnd + PkSolver.fedLookaheadAfterDoseSec,
                    windowEnd + PkSolver.fedLookaheadAfterDoseSec + 1]
            .enumerated().map { MetabolicDayLog(date: "2026-03-0\($0.offset + 1)", lastMealEpochSec: $0.element) }
        let kept = GooseLiveInputs.loggedMealEpochs(logs + [MetabolicDayLog(date: "2026-03-09")],
                                                    lookbackStart: lookbackStart, windowEnd: windowEnd)
        #expect(kept == [lookbackStart - PkSolver.fedLookbackBeforeDoseSec, lookbackStart + 60,
                         windowEnd + PkSolver.fedLookaheadAfterDoseSec])
    }

    /// The two sources become one list on the inputs: sorted, each instant once.
    @Test func theMealListIsTheFoodEntriesAndTheLoggedTimesTogether() {
        let meal = Self.dosedAt - 3_600
        let food = [GooseFoodEntry(id: "f1", loggedAtEpochSec: meal, name: "Lunch", kcal: 600, proteinG: 30, carbsG: 60, fatG: 20),
                    GooseFoodEntry(id: "f2", loggedAtEpochSec: Self.day + 2 * 3_600, name: "Breakfast", kcal: 400,
                                   proteinG: 20, carbsG: 40, fatG: 15)]
        let inputs = GooseLiveInputs.make(Self.reads(loggedMeals: [meal, Self.dosedAt + 600], food: food))
        // The logged time that matches a food entry is not listed twice, and the list is sorted.
        #expect(inputs.today.mealEpochsSec == [Self.day + 2 * 3_600, meal, Self.dosedAt + 600])
        #expect(inputs.substances.mealEpochsSec == inputs.today.mealEpochsSec)
        #expect(inputs.trends.mealEpochsSec == inputs.today.mealEpochsSec)
    }

    /// A logged last-meal time beside an untagged dose feeds it: the peak moves later, so the level three hours on is
    /// not the fasted one. A time outside the fed window changes nothing, and an explicit tag always wins.
    @Test func aLoggedLastMealFeedsAnUntaggedDoseOnlyInsideTheFedWindow() throws {
        let inside = Self.dosedAt - PkSolver.fedLookbackBeforeDoseSec + 60
        let outside = Self.dosedAt - PkSolver.fedLookbackBeforeDoseSec - 60
        let fasted = try Self.caffeineNow(Self.reads(loggedMeals: []))
        let fed = try Self.caffeineNow(Self.reads(loggedMeals: [inside]))
        #expect(fasted > 0 && fed > 0)
        #expect(fed != fasted)
        // Fed conserves the exposure and delays the peak (caffeine's tmax doubles and a 0.25 h lag is added), so three
        // hours after the dose, past the peak, the fed curve is the higher of the two.
        #expect(fed > fasted)
        #expect(try Self.caffeineNow(Self.reads(loggedMeals: [outside])) == fasted)

        // An explicit tag is the dose's own answer: the meal beside it cannot change either one.
        let taggedFasted = try Self.caffeineNow(Self.reads(loggedMeals: [inside], fed: .fasted))
        #expect(taggedFasted == fasted)
        #expect(try Self.caffeineNow(Self.reads(loggedMeals: [], fed: .fasted)) == fasted)
        let taggedFed = try Self.caffeineNow(Self.reads(loggedMeals: [], fed: .fed))
        #expect(taggedFed == fed)
        #expect(try Self.caffeineNow(Self.reads(loggedMeals: [outside], fed: .fed)) == fed)
    }
}
