import Foundation
import GooseBiohack
import SwiftUI
import Testing
@testable import GooseiOS

/// What a plot must never do: draw a line where nothing was measured, lose what was, or mark now on a day that is over.
@MainActor
struct GooseChartFrameTests {
    private struct Sample: Decodable {
        struct Heart: Decodable {
            struct Stretch: Decodable {
                let from: String
                let everySec: Int64
                let bpm: [Double]
            }

            struct Gap: Decodable {
                let from: String
                let to: String
            }

            let notWorn: [Gap]
            let readings: [Stretch]
        }

        struct Food: Decodable {
            struct Meal: Decodable {
                let at: String
                let kcal: Double
            }

            let meals: [Meal]
        }

        struct Strap: Decodable {
            struct Charge: Decodable {
                /// A pair in the file: the moment and the percentage.
                struct Reading: Decodable {
                    let at: String
                    let percent: Double

                    init(from decoder: Decoder) throws {
                        var pair = try decoder.unkeyedContainer()
                        at = try pair.decode(String.self)
                        percent = try pair.decode(Double.self)
                    }
                }

                let at: String
                let readings: [Reading]
            }

            let charge: Charge
        }

        let asOf: String
        let lastSync: String
        let heartRate: Heart
        let food: Food
        let strap: Strap
    }

    private func sample() throws -> Sample {
        try JSONDecoder().decode(Sample.self, from: Data(contentsOf: RepoFiles.url("spec/sample-person.json")))
    }

    /// Perth has no daylight saving.
    private let zone = PkZone.fixed(offsetSec: 8 * 3_600)

    private func moment(_ local: String) throws -> Int64 {
        let day = try #require(PkLocalDate(iso: String(local.prefix(10))))
        let clock = local.suffix(5).split(separator: ":").compactMap { Int64($0) }
        return day.atStartOfDay(zone) + clock[0] * 3_600 + clock[1] * 60
    }

    private func day(_ iso: String) throws -> GooseChartAxis {
        let start = try moment("\(iso)T04:00")
        return .clock(start: start, end: start + 86_400, zone: zone)
    }

    @Test func aGapInTheReadingsIsNeverJoined() throws {
        let sample = try sample()
        let gap = try #require(sample.heartRate.notWorn.first)
        let off = try moment(gap.from), on = try moment(gap.to)
        #expect(on - off == 78 * 60)
        let points: [GoosePlotPoint] = try sample.heartRate.readings.flatMap { stretch -> [GoosePlotPoint] in
            let from = try moment(stretch.from)
            return stretch.bpm.enumerated().map { index, bpm in
                GoosePlotPoint(at: .moment(from + Int64(index) * stretch.everySec), share: bpm / 200)
            }
        }
        let area = GoosePlotArea(size: CGSize(width: 390, height: 100), axis: try day("2026-12-22"))
        let left = area.x(.moment(off)), right = area.x(.moment(on))
        var last: CGPoint?
        var crossings = 0
        area.line(points, longestStep: 15 * 60).forEach { element in
            switch element {
            case .move(let to): last = to
            case .line(let to):
                if let last, last.x < right - 0.01, to.x > left + 0.01 { crossings += 1 }
                last = to
            default: break
            }
        }
        #expect(crossings == 0)

        // The same for a level that is missing, with no length of gap given.
        let shares: [Double?] = [0.5, nil, 0.4]
        let missing = shares.enumerated().map { GoosePlotPoint(at: .moment(off + Int64($0.offset) * 60), share: $0.element) }
        #expect(GooseStretches.of(missing).map(\.count) == [1, 1])
        let levels = [GooseLevelPoint(at: off, level: 5), GooseLevelPoint(at: off + 60, level: nil), GooseLevelPoint(at: off + 120, level: 4)]
        #expect(GooseLevelMath.level(levels, at: off + 90) == nil)
    }

    /// The day of the sample person: off the wrist from 14:12 to 15:30, the last sync at 20:40, and now is 21:00.
    @Test func aDayLineBreaksWhereNothingWasMeasuredAndATotalStands() throws {
        let sample = try sample()
        let start = try moment("2026-12-22T04:00"), now = try moment(sample.asOf), lastSync = try moment(sample.lastSync)
        let gap = try #require(sample.heartRate.notWorn.first)
        let off = try moment(gap.from), on = try moment(gap.to), middle = (off + on) / 2
        func line(_ readings: [GooseDayLineReading], inSteps: Bool = false, estimatedFrom: Int64? = nil, silence: Int64 = 900,
                  reason: GooseMissing = .notWorn, from: Int64? = nil, to: Int64? = nil) -> GooseDayLineStretches {
            GooseDayLineStretches(GooseDayLineSeries(name: nil, readings: readings, colour: .textPrimary, inSteps: inSteps,
                                                     estimatedFrom: estimatedFrom),
                                  gaps: [GooseNightGap(from: off, until: on, reason: reason)], longestSilence: silence,
                                  axis: .clock(start: from ?? start, end: to ?? start + 86_400, zone: zone), now: now)
        }
        let beats = try sample.heartRate.readings.flatMap { stretch -> [GooseDayLineReading] in
            let first = try moment(stretch.from)
            return stretch.bpm.enumerated().map { GooseDayLineReading(at: first + Int64($0.offset) * stretch.everySec, value: $0.element) }
        }
        let heart = line(beats + [GooseDayLineReading(at: now + 60, value: 64)])
        #expect(heart.value(at: off - 60) != nil)
        #expect(heart.value(at: middle) == nil)
        #expect(heart.value(at: lastSync) == 64)
        // The last reading is not now, however near it stands on a small plot. And nothing is drawn after now.
        #expect(heart.value(at: now) == nil)
        #expect(heart.all.last?.last?.at == lastSync)

        // What was eaten is known with the strap off, and stands until now. A gap in the food itself breaks it.
        var total = 0.0
        var meals = [GooseDayLineReading(at: start, value: 0)]
        for meal in sample.food.meals {
            total += meal.kcal
            meals.append(GooseDayLineReading(at: try moment(meal.at), value: total))
        }
        #expect(line(meals, inSteps: true).value(at: middle) == 1_000)
        #expect(line(meals, inSteps: true).value(at: now) == total)
        #expect(line(meals, inSteps: true).value(at: now + 1) == nil)
        #expect(line(meals, inSteps: true, reason: .notRecorded).value(at: middle) == nil)
        #expect(line(meals, inSteps: true, reason: .notRecorded).value(at: off - 60) == 1_000)
        // Nor is it known at the moment itself from which it is missing.
        #expect(line(meals, inSteps: true, reason: .notRecorded).value(at: off) == nil)
        #expect(line(meals + [GooseDayLineReading(at: now, value: nil)], inSteps: true).value(at: now) == nil)
        #expect(line(meals + [GooseDayLineReading(at: now, value: nil)], inSteps: true).value(at: now - 60) == total)

        // A clock that ends at now, with a gap in the food from there on.
        let live = GooseDayLineStretches(GooseDayLineSeries(name: nil, readings: meals, colour: .textPrimary, inSteps: true),
                                         gaps: [GooseNightGap(from: now, until: now + 600, reason: .notRecorded)], longestSilence: 900,
                                         axis: .clock(start: start, end: now, zone: zone), now: now)
        #expect(live.value(at: now - 60) == total)
        #expect(live.value(at: now) == nil)
        // Also when a value was given for that very moment.
        #expect(line(meals + [GooseDayLineReading(at: now, value: 1_200), GooseDayLineReading(at: now, value: nil)], inSteps: true)
            .value(at: now) == nil)
        let atTheGap = meals + [GooseDayLineReading(at: off, value: 1_010)]
        #expect(line(atTheGap.sorted { $0.at < $1.at }, inSteps: true, reason: .notRecorded).value(at: off) == nil)

        // Beats count in thousandths: 2.8 seconds are more than 2, and a beat within the second of now is after it.
        let two = [GooseDayLineReading(at: now - 60, value: 800, millis: 100), GooseDayLineReading(at: now - 58, value: 810, millis: 900)]
        #expect(line(two, silence: 2).all.count == 2)
        #expect(line(two, silence: 3).all.count == 1)
        #expect(line([GooseDayLineReading(at: now, value: 800, millis: 450)]).all.isEmpty)

        // What is worked out goes on from the moment the page says, and fills nothing before it.
        let since = try moment(sample.strap.charge.at), until = now + 4 * 86_400
        let charge = try sample.strap.charge.readings.map { GooseDayLineReading(at: try moment($0.at), value: $0.percent) }
        func battery(from: Int64, silence: Int64) -> GooseDayLineStretches {
            line(charge + [GooseDayLineReading(at: until, value: 58)], estimatedFrom: from, silence: silence, reason: .notRecorded,
                 from: since, to: until)
        }
        let halfDay: Int64 = 13 * 3_600
        #expect(battery(from: lastSync, silence: halfDay).value(at: now) != nil)
        #expect(battery(from: now, silence: 900).value(at: now) == nil)
        #expect(battery(from: now + 3_600, silence: 10 * 86_400).value(at: now + 1_800) == nil)
    }

    /// A level on a clock over a measurement over days, in one stack. And two beats in one second.
    @Test func aFingerReadsEachPlotOnItsOwnAxisAndEachBeat() throws {
        let first = try #require(PkLocalDate(iso: "2026-12-16")), last = try #require(PkLocalDate(iso: "2026-12-22"))
        let start = try moment("2026-12-16T04:00"), evening = try moment("2026-12-19T17:30")
        let days = GooseChartAxis.days(first: first, last: last)
        let clock = GooseChartAxis.clock(start: start, end: start + 7 * 86_400, zone: zone)
        // A finger on the one is somewhere on the other, without a point of the screen between them.
        let onTheClockAt = try #require(clock.fraction(.moment(evening)))
        let onTheClock = try #require(GoosePlotSpan(own: clock).spot(at: onTheClockAt))
        #expect(GoosePlotSpan(own: clock).position(of: onTheClock) == .moment(evening))
        #expect(GoosePlotSpan(own: days, stack: clock).position(of: onTheClock) == .day(first.plusDays(3)))
        let onADay = GoosePlotSpot.day(first.plusDays(3))
        guard case .moment(let there)? = GoosePlotSpan(own: clock, stack: days).position(of: onADay) else {
            Issue.record("a clock gave no moment")
            return
        }
        #expect(there >= start + 3 * 86_400 && there < start + 4 * 86_400)

        let hour = GooseChartAxis.clock(start: start, end: start + 3_600, zone: zone)
        func cursor(_ beats: [Int64], reach: Int64 = 2_500, gaps: [Range<Int64>] = []) -> GoosePlotCursor {
            let from = start * 1_000
            let stops = GoosePlotStops(moments: beats.map { from + $0 }, reach: reach,
                                       gaps: gaps.map { from + $0.lowerBound..<from + $0.upperBound }) {
                GoosePlotReading(title: "beat \($0)", values: [])
            }
            return GoosePlotCursor(span: GoosePlotSpan(own: hour), read: nil, part: .plot, stops: stops)
        }
        func title(_ cursor: GoosePlotCursor, _ choice: GoosePlotChoice?) -> String? { choice.flatMap { cursor.reading($0) }?.title }
        func touch(_ cursor: GoosePlotCursor, second: Double) -> GoosePlotChoice? {
            cursor.spot(at: second / 3_600).map { cursor.choice(at: $0) }
        }
        func walk(_ cursor: GoosePlotCursor, from choice: GoosePlotChoice?, _ count: Int) -> [String?] {
            var choice = choice
            return (0..<count).map { _ in
                defer { choice = cursor.step(from: choice.flatMap { cursor.spot(of: $0) }, choice, now: nil, by: 1) }
                return title(cursor, choice)
            }
        }
        let three = cursor([25_100, 25_450, 26_000])
        #expect(title(three, touch(three, second: 25.4)) == "beat 1")
        #expect(walk(three, from: touch(three, second: 24), 3) == ["beat 0", "beat 1", "beat 2"])
        #expect(title(three, touch(three, second: 60)) == nil)

        // Two at one moment each have their turn, and one beat alone in an hour is found from the edge.
        let twins = cursor([25_100, 25_100, 26_000])
        #expect(walk(twins, from: .stop(0), 3) == ["beat 0", "beat 1", "beat 2"])
        let one = cursor([25_100])
        #expect(title(one, one.step(from: nil, nil, now: nil, by: -1)) == "beat 0")
        // Too far is too far, also when the finger is asked again where it stayed.
        let near = cursor([25_100], reach: 2_000)
        #expect(title(near, touch(near, second: 27.8)) == nil)
        // A gap is not reached over, and nothing is read in it.
        let gap = cursor([25_100, 26_000], gaps: [25_200..<25_900])
        #expect(title(gap, touch(gap, second: 25.5)) == nil)
        #expect(title(gap, touch(gap, second: 25.95)) == "beat 1")

        // 4,500 beats in an hour on 390 points. A slow finger goes from one to the next, a quick one to where it is.
        let dense = cursor((0..<4_500).map { Int64($0) * 800 })
        #expect(dense.slowStep(from: .stop(1_154), by: 1, width: 390) == .stop(1_155))
        #expect(three.slowStep(from: .stop(2), by: -1, width: 390) == .stop(1))
        #expect(one.slowStep(from: .stop(0), by: 1, width: 390) == nil)
        // The run ends where the next beat is more than a point away, and at a gap. Then the finger reads where it is: nothing.
        let ends = cursor([99_200, 100_000, 400_000], reach: 2_000)
        #expect(ends.slowStep(from: .stop(1), by: 1, width: 360) == nil)
        #expect(title(ends, touch(ends, second: 110)) == nil)
        #expect(gap.slowStep(from: .stop(0), by: 1, width: 390) == nil)

        // Slow from the first moment, one step for a point, never two at once. A quick one is known at once.
        var finger = GoosePlotTouch(x: 100, time: 0)
        #expect(finger.step(to: 100.5, time: 0.05) == 0)
        #expect(finger.step(to: 101, time: 0.1) == 1)
        #expect(finger.step(to: 104, time: 0.3) == 1)
        #expect(finger.step(to: 104, time: 0.4) == 1)
        #expect(finger.step(to: 200, time: 0.45) == nil)
    }

    /// New York, from 04:00 on 31 October to 04:00 on 2 November 2026: the first day has 25 hours.
    @Test func aClockAndDaysAgreeWhereTheClocksChange() throws {
        let newYork = try #require(PkZone.identifier("America/New_York")), first = try #require(PkLocalDate(iso: "2026-10-31"))
        let days = GooseChartAxis.days(first: first, last: first.plusDays(1))
        let start = DoseDueSlots.logicalDayWindow(first, zone: newYork).start, turn = start + 25 * 3_600
        let clock = GooseChartAxis.clock(start: start, end: turn + 24 * 3_600, zone: newYork)
        // Days among a clock.
        let lane = GoosePlotSpan(own: days, stack: clock)
        #expect(lane.position(24.75 / 49) == .day(first))
        #expect(lane.position(25.25 / 49) == .day(first.plusDays(1)))
        #expect(lane.position(1) == .day(first.plusDays(1)))
        // The last moment of the stack is the first of the next day, so both read the minute before it.
        #expect(GoosePlotSpan(own: clock).position(1) == .moment(turn + 24 * 3_600 - 60))
        // A clock among days.
        let level = GoosePlotSpan(own: clock, stack: days)
        #expect(level.position(0.5) == .moment(turn))
        #expect(try #require(level.place(.moment(turn - 900))) < 0.5)

        // 30 days with a change after the third: 04:00 on the fourth is the fourth day on every plot.
        let march = try #require(PkLocalDate(iso: "2026-03-05"))
        let from = DoseDueSlots.logicalDayWindow(march, zone: newYork).start, to = DoseDueSlots.logicalDayWindow(march.plusDays(30), zone: newYork).start
        let month = GooseChartAxis.clock(start: from, end: to, zone: newYork)
        let fourth = DoseDueSlots.logicalDayWindow(march.plusDays(3), zone: newYork).start
        let spotAt = try #require(month.fraction(.moment(fourth)))
        let spot = try #require(GoosePlotSpan(own: month).spot(at: spotAt))
        #expect(GoosePlotSpan(own: month).position(of: spot) == .moment(fourth))
        #expect(GoosePlotSpan(own: .days(first: march, last: march.plusDays(29)), stack: month).position(of: spot) == .day(march.plusDays(3)))
    }

    /// A plot from 09:00 to 10:00 in a stack from 08:00 to 12:00 has its own hours and no others.
    @Test func aPlotInAStackKeepsToItsOwnHours() throws {
        let eight = try moment("2026-12-22T08:00")
        let stack = GooseChartAxis.clock(start: eight, end: eight + 4 * 3_600, zone: zone)
        let span = GoosePlotSpan(own: .clock(start: eight + 3_600, end: eight + 2 * 3_600, zone: zone), stack: stack)
        #expect(span.extent.from == 0.25 && span.extent.to == 0.5)
        #expect(span.position(0.2) == nil)
        #expect(span.position(0.375) == .moment(eight + 5_400))
        #expect(span.onPlot(eight + 5_400) == eight + 5_400)
        #expect(span.onPlot(eight + 3 * 3_600) == nil)

        // Two whole days end where the next one begins. A plot in them that ends there has no now either.
        let four = try moment("2026-12-22T04:00")
        let days = GooseChartAxis.clock(start: four - 2 * 86_400, end: four, zone: zone)
        #expect(days.onPlot(four) == nil)
        #expect(GoosePlotSpan(own: .clock(start: four - 3_600, end: four, zone: zone), stack: days).onPlot(four) == nil)
    }

    @Test func aPastDayHasNoNowBeam() throws {
        let now = try moment("2026-12-22T21:00"), bed = try moment("2026-12-21T23:00")
        let monday = try day("2026-12-21"), tuesday = try day("2026-12-22")
        #expect(tuesday.holds(.now(now)))
        #expect(!monday.holds(.now(now)))
        #expect(monday.holds(.bed(bed, zone: zone)))
        // But a clock of 24 hours that is no Goose day, such as since a charge, ends at now.
        #expect(GooseChartAxis.clock(start: now - 86_400, end: now, zone: zone).holds(.now(now)))
        // The first moment of the next day is not on the day before.
        let nextDay = try moment("2026-12-22T04:00")
        #expect(!monday.holds(.now(nextDay)))
        guard case .clock(let start, let end, _) = monday else { return }
        #expect(GooseLevelPlot(curves: [], start: start, end: end, zone: zone, now: now, height: 138).now == nil)
    }
}
