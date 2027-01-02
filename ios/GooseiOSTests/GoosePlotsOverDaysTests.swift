import Foundation
import GooseBiohack
import Testing
@testable import GooseiOS

/// The twin of `GoosePlotsOverDaysTest.kt`. Recovery of the sample person around Sun 29 Nov 2026, when the strap was off.
struct GoosePlotsOverDaysTests {
    private let off = PkLocalDate(iso: "2026-11-29")!

    private struct Sample: Decodable {
        struct Night: Decodable {
            let date: String
            let recovery: Double?
            let hrvMs: Double?
        }

        struct Dose: Decodable {
            let at: String
            let compound: String
        }

        struct Expected: Decodable {
            struct Step: Decodable {
                let sevenNights: Int
                let fourteenBefore: Int
                let step: Int
            }

            let recoverySince16Dec: Step
        }

        let nights: [Night]
        let earlierDays: [Night]
        let doses: [Dose]
        let expected: Expected
    }

    private func sample() throws -> (nights: [PkLocalDate: Sample.Night], file: Sample) {
        let file = try JSONDecoder().decode(Sample.self, from: Data(contentsOf: RepoFiles.url("spec/sample-person.json")))
        let nights = try (file.earlierDays + file.nights).map { (try #require(PkLocalDate(iso: $0.date)), $0) }
        return (Dictionary(uniqueKeysWithValues: nights), file)
    }

    /// Recovery since 16 Dec, as the page draws it: 21 days, a flat average for each side, and Sun 6 Dec not worn.
    @Test func aStepHasOneFlatLineForEachSide() throws {
        let (nights, file) = try sample()
        let change = try #require(PkLocalDate(iso: "2026-12-16"))
        let days = (-14 ... 6).map { offset in
            let day = change.plusDays(Int64(offset))
            guard let score = nights[day]?.recovery else { return GooseTrendDay(at: .day(day), shown: .missing(.notWorn), value: 0) }
            return GooseTrendDay(at: .day(day), shown: .value(GooseFormatter.percent(score)), value: score)
        }
        let before = days.prefix(14).compactMap(\.reading), since = days.suffix(7).compactMap(\.reading)
        let low = before.reduce(0, +) / Double(before.count), high = since.reduce(0, +) / Double(since.count)
        let expected = file.expected.recoverySince16Dec
        #expect(GooseFormatter.percent(low).text == "\(expected.fourteenBefore)%")
        #expect(GooseFormatter.percent(high).text == "\(expected.sevenNights)%")
        #expect(GooseFormatter.change(from: low, to: high, unit: nil).text == "+\(expected.step)")

        let average = Dictionary(uniqueKeysWithValues: days.enumerated().map { ($1.at, $0 < 14 ? low : high) })
        let places = GooseTrendLines.places(days)
        #expect(GooseTrendLines.have(places, aroundDose: false) == 20)
        let runs = GooseTrendLines.runs(places, average: average, startsAnew: [.day(change)])
        #expect(runs.map(\.count) == [4, 9, 7])
        #expect(runs.map { $0.map(\.average) } == [Array(repeating: low, count: 4), Array(repeating: low, count: 9), Array(repeating: high, count: 7)])
    }

    /// HRV around the six semaglutide doses. Two of their first nights were not worn, so night 0 has four readings.
    @Test func nightsAroundADoseCountEachNightByItself() throws {
        let (nights, file) = try sample()
        let doses = try file.doses.filter { $0.compound == "semaglutide_sc" }.map { try #require(PkLocalDate(iso: String($0.at.prefix(10)))) }
        #expect(doses.count == 6)
        let days = doses.flatMap { dose in
            (-3 ... 3).map { night in
                // The first night after a dose ends on the next morning.
                guard let hrv = nights[dose.plusDays(Int64(night + 1))]?.hrvMs else {
                    return GooseTrendDay(at: .night(night), shown: .missing(.noNights), value: 0)
                }
                return GooseTrendDay(at: .night(night), shown: .value(GooseFormatter.hrv(ms: hrv)), value: hrv)
            }
        }
        let places = GooseTrendLines.places(days)
        #expect(places.map(\.readings) == [6, 6, 6, 4, 6, 6, 5])
        #expect(GooseTrendLines.have(places, aroundDose: true) == 6)
        let average = Dictionary(grouping: days, by: { $0.at }).compactMapValues { night -> Double? in
            let read = night.compactMap(\.reading)
            return read.isEmpty ? nil : read.reduce(0, +) / Double(read.count)
        }
        // 83, 76, 80 and 82 on the first nights.
        #expect(average[.night(0)] == 80.25)
        #expect(GooseTrendLines.runs(places, average: average, least: 3).first?.map(\.average) == (-3 ... 3).map { average[.night($0)] ?? 0 })
        #expect(GooseTrendLines.runs(places, average: average, least: 3).map(\.count) == [7])
        #expect(GooseTrendLines.runs(places, average: average, least: 5).map(\.count) == [3, 3])
    }

    @Test func aNightWithNoReadingIsNeverJoinedAcross() {
        let scores: [(Int64, Double)] = [(-2, 66), (-1, 68), (1, 69), (2, 62)]
        var days = scores.map { offset, score in
            GooseTrendDay(at: .day(off.plusDays(offset)), shown: .value(GooseFormatter.percent(score)), value: score)
        }
        // A number left beside the reason must not bring the night back, nor may an average for that day.
        days.insert(GooseTrendDay(at: .day(off), shown: .missing(.notWorn), value: 64), at: 2)
        let average = Dictionary(uniqueKeysWithValues: days.map { ($0.at, 64.0) })

        func runs(_ days: [GooseTrendDay], startsAnew: Set<GoosePlotPosition> = []) -> [[GoosePlotPosition]] {
            GooseTrendLines.runs(GooseTrendLines.places(days), average: average, startsAnew: startsAnew).map { run in run.map { $0.at } }
        }
        let before: [GoosePlotPosition] = [.day(off.plusDays(-2)), .day(off.plusDays(-1))]
        let after: [GoosePlotPosition] = [.day(off.plusDays(1)), .day(off.plusDays(2))]
        #expect(runs(days) == [before, after])
        // The same when the night is left out of the list.
        #expect(runs(days.filter { $0.at != .day(off) }) == [before, after])
        // A step ends the line before the day of the change.
        #expect(runs(days, startsAnew: [after[1]]) == [before, [after[0]], [after[1]]])
    }

    @Test func severalReadingsOnOneDayAreOneNight() {
        let days = [0, 0, 0, 0, 1, 1, 1].map { offset in
            GooseTrendDay(at: .day(off.plusDays(offset)), shown: .value(GooseFormatter.hrv(ms: 78)), value: 78)
        }
        #expect(GooseTrendLines.have(GooseTrendLines.places(days), aroundDose: false) == 2)
    }

    @Test func aNightAroundADoseNeedsItsOwnReadings() {
        let days = [-1, -1, -1, 0, 0, 1, 1, 1].map { night in
            GooseTrendDay(at: .night(night), shown: .value(GooseFormatter.hrv(ms: 78)), value: 78)
        }
        let average = Dictionary(days.map { ($0.at, 78.0) }, uniquingKeysWith: { first, _ in first })
        // Night 0 has two dose nights, so the line breaks there.
        #expect(GooseTrendLines.runs(GooseTrendLines.places(days), average: average, least: 3).map { run in run.map { $0.at } }
            == [[.night(-1)], [.night(1)]])
    }

    @Test func aNightWithNoReadingIsNeverDrawnAsAValue() {
        #expect(GooseNightColumn(GooseNight(day: off, shown: .missing(.notWorn), height: 0.64)) == GooseNightColumn.none)
        #expect(GooseNightColumn(GooseNight(day: off, shown: .missing(.settling), height: 0.64)) == .unscored)
    }

    @Test func aSecondValueThatIsMissingOnEveryDayIsStillCompared() {
        let eaten = (0 ..< 7).map { GooseNight(day: off.plusDays($0), shown: .value(GooseFormatter.energy(kcal: 1_170)), height: 0.5) }
        #expect(GooseNightPlot.isPaired(eaten, names: (first: "Eaten", second: "Burned"), besideColour: nil))
        #expect(!GooseNightPlot.isPaired(eaten, names: nil, besideColour: nil))
    }

    /// The lines are places from the top of the plot down. A number stands on its line, or all of them stand in the key.
    @Test func theNumbersOfAPlotFitTogetherOrNotAtAll() {
        func doFit(_ lines: [CGFloat], high: CGFloat = 16, wide: CGFloat = 28, most: CGFloat = .infinity) -> Bool {
            GooseGuideNumbers.doFit(lines: lines, sizes: lines.map { _ in CGSize(width: wide, height: high) }, most: most)
        }
        #expect(doFit([120, 40]))
        #expect(doFit([100, 83]))
        // Less than one line of text apart.
        #expect(!doFit([60, 49]))
        #expect(!doFit([49, 60]))
        #expect(!doFit([188, 180]))
        // Larger text needs more, and the highest line has to leave room for its number.
        #expect(!doFit([100, 83], high: 24))
        #expect(doFit([16]))
        #expect(!doFit([16], high: 24))
        // "Need 8h 40m" beside columns: a quarter of 375 is enough for it, and a quarter of 300 is not.
        #expect(doFit([99], wide: 78, most: 375 / 4))
        #expect(!doFit([99], wide: 78, most: 300 / 4))
    }

    @Test func aColumnAndItsNumberAreNeverUnderTheNamesOfTheLines() {
        for width in [320.0, 375, 430] {
            for days in [7, 14, 30, 90] as [Int64] {
                let name = width / 4
                let layout = GooseNightLayout(first: off, last: off.plusDays(days - 1), width: width, guideRoom: name, scale: 1, isPaired: false)
                // The number over a column is about 28 wide.
                #expect(layout.x(layout.last) + max(layout.chosenWidth, days == 7 ? 28 : 0) / 2 <= width - 20 - name - 8 + 0.01)
            }
        }
    }

    @Test func aHeartRateLineStopsAtAGapAndAtALongSilence() {
        let beats = [0, 120, 240, 360, 480, 2_000].map { GooseBeat(at: $0, bpm: 53) }
        let gap = GooseNightGap(from: 130, until: 230, reason: .notWorn)
        #expect(GooseNightLines.runs(beats, gaps: [gap], start: 0, end: 3_000).map { $0.map(\.at) } == [[0, 120], [240, 360, 480], [2_000]])
    }

    @Test func aDayAfterTheLatestCannotBeChosen() {
        let today = PkLocalDate(iso: "2026-12-22")!
        #expect(GooseMonthGrid.choice(today.plusDays(1), latest: today) == nil)
        #expect(GooseMonthGrid.choice(today, latest: today) == today)
    }
}
