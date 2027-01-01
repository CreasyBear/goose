import GooseAppState
import GooseBiohack
import StrandCore
import StrandAnalytics
import WhoopStore
import XCTest

/// The one usual range: the last 28 nights with a reading before a night, and how many there are when that is too few.
final class UsualRangeTests: XCTestCase {
    private func october(_ values: [Double?]) -> [(day: String, value: Double?)] {
        values.enumerated().map { (day: String(format: "2026-10-%02d", $0.offset + 1), value: $0.element) }
    }

    private func check(_ range: UsualRange, _ low: Double, _ high: Double, nights: Int, line: UInt = #line) {
        guard case let .range(foundLow, foundHigh, count) = range else { return XCTFail("\(range)", line: line) }
        XCTAssertEqual(foundLow, low, accuracy: 1e-9, line: line)
        XCTAssertEqual(foundHigh, high, accuracy: 1e-9, line: line)
        XCTAssertEqual(count, nights, line: line)
    }

    func testARangeNeedsFourNightsAndNeverTheNightItself() {
        let nights = october([60, 62, nil, 58, .nan, 60, 200])
        XCTAssertEqual(GooseBaselineStats.usualRange(nights, before: "2026-10-05"), .tooFew(nights: 3, needed: 4))
        // 60, 62, 58, 60: average 60, spread 1.41, so the floor of 3 % (1.8) counts. 200 is the night itself.
        check(GooseBaselineStats.usualRange(nights, before: "2026-10-07"), 57.3, 62.7, nights: 4)
        XCTAssertNil(GooseBaselineStats.monitorBand([60, 62, 58]), "the older door has the same rule")
        XCTAssertEqual(GooseBaselineStats.monitorBand([60, 62, 58, 60])?.lo ?? 0, 57.3, accuracy: 1e-9)
    }

    func testOnlyTheLastTwentyEightNightsCountAndRestDaysAreLeftOut() {
        let long = october(Array(repeating: 40, count: 3) + Array(repeating: 60, count: 28))
        check(GooseBaselineStats.usualRange(long, before: "2026-11-01"), 57.3, 62.7, nights: 28)
        let sick = october([60, 60, 90, 60, 60])
        check(GooseBaselineStats.usualRange(sick, before: "2026-10-06", leavingOut: ["2026-10-03"]), 57.3, 62.7, nights: 4)
    }

    private func hrvRow(_ day: String, _ value: Double) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: 420, efficiency: 0.9, deepMin: nil, remMin: nil, lightMin: nil,
                    disturbances: 0, restingHr: 52, avgHrv: value, recovery: nil, strain: nil, exerciseCount: 0)
    }

    private func history(_ reader: StoreReader, through day: PkLocalDate, days: Int) async throws -> MetricHistoryRead {
        let metric = try XCTUnwrap(MetricCatalog.metric(key: "hrv", source: "my-whoop"))
        let zone = try XCTUnwrap(TimeZone(identifier: "Australia/Perth"))
        return try await metricHistory(.init(reader: reader, metric: metric, through: day, days: days,
                                             now: Date(timeIntervalSince1970: 1_797_944_400), timeZone: zone,
                                             doseDays: [day, day.plusDays(-10)]))
    }

    func testMetricHistoryKeepsTheMonitorRangeAcrossSevenAndNinetyDays() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let day = try XCTUnwrap(PkLocalDate(iso: "2026-12-22"))
        // Sample, newest first. No reading on 6 Dec or 29 Nov. The 28th prior reading is 22 Nov.
        let values: [Double?] = [
            91, 86, 82, 76, 71, 80, 74, 84, 71, 80, 74, 68, 73, 86, 75, 77,
            nil, 94, 72, 75, 68, 76, 82, nil, 79, 76, 79, 70, 71, 58, 76, 84
        ]
        let rows = values.enumerated().compactMap { offset, value in
            value.map { hrvRow(day.plusDays(-Int64(offset)).description, $0) }
        }
        _ = try await store.upsertDailyMetrics(rows, deviceId: "my-whoop")
        let monitor = try await UsualRange.read(.hrv, before: day.description, reader: reader)
        guard case let .range(low, high, count) = monitor else { return XCTFail("\(monitor)") }
        XCTAssertEqual(count, 28)
        XCTAssertEqual(low, 65.926, accuracy: 0.001)
        XCTAssertEqual(high, 86.431, accuracy: 0.001)

        let week = try await history(reader, through: day, days: 7)
        let quarter = try await history(reader, through: day, days: 90)
        for read in [week, quarter] {
            XCTAssertEqual(read.through, day)
            XCTAssertEqual(read.metric.unit, "ms")
            XCTAssertEqual(read.points.last?.value, 91)
            XCTAssertEqual(read.changeFromWeek, 12)
            XCTAssertEqual(read.usual, monitor)
        }
        XCTAssertEqual(week.points.map(\.day), (0...6).reversed().map { day.plusDays(-Int64($0)).description })
        XCTAssertEqual(week.mean, 80)
        XCTAssertEqual(week.doseDays, [day])
        XCTAssertEqual(quarter.points.map(\.day), rows.reversed().map(\.day))
        XCTAssertEqual(quarter.mean, MeanStretch.quarter.mean(values.compactMap { $0 }))
        XCTAssertEqual(quarter.doseDays, [day, day.plusDays(-10)])
    }

    func testMetricHistoryLooksPastBothWindowsWithoutFillingMissingDays() async throws {
        let away = try await RestAndSickDays(sick: ["2026-09-04"], rest: "2026-09-05"..."2026-09-06")
        let day = try XCTUnwrap(PkLocalDate(iso: "2026-12-22"))
        let rows = (1...6).map { hrvRow("2026-09-0\($0)", $0 <= 3 ? 60 : 90) } + [hrvRow("2026-12-21", 60)]
        _ = try await away.reader.store.upsertDailyMetrics(rows, deviceId: "my-whoop")
        for days in [7, 90] {
            let read = try await history(away.reader, through: day, days: days)
            XCTAssertEqual(read.points.map(\.day), ["2026-12-21"])
            XCTAssertNil(read.changeFromWeek)
            XCTAssertNil(read.mean)
            check(try XCTUnwrap(read.usual), 57.3, 62.7, nights: 4)
        }
        try away.damage()
        let unread = try await history(away.reader, through: day, days: 7)
        XCTAssertTrue(unread.comparisonUnavailable)
        XCTAssertNil(unread.usual)
        XCTAssertEqual(unread.points.map(\.day), ["2026-12-21"])
    }

    /// From a store that holds only what the strap gave, under the computed id: the breathing rate has a range there too.
    func testTheRangeIsReadFromTheStrapsOwnNights() async throws {
        let store = try await WhoopStore.inMemory()
        _ = try await store.upsertDailyMetrics((1...6).map { d in
            DailyMetric(day: "2026-10-0\(d)", totalSleepMin: 420, efficiency: 0.9, deepMin: nil, remMin: nil, lightMin: nil,
                        disturbances: 0, restingHr: 52, avgHrv: 60, recovery: nil, strain: nil, exerciseCount: 0,
                        respRateBpm: 15)
        }, deviceId: "my-whoop-noop")
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let breathing = try await UsualRange.read(.respRate, before: "2026-10-06", reader: reader)
        check(breathing, 15 - 0.675, 15 + 0.675, nights: 5)
        let temperature = try await UsualRange.read(.skinTemp, before: "2026-10-06", reader: reader)
        XCTAssertEqual(temperature, .tooFew(nights: 0, needed: 4))
    }

    /// Last week against the week before, for a wearer who was sick on one day and in Rest mode on two: those days are in
    /// neither week, and the answer says how many days each rests on. When they cannot be read there is no number and the
    /// answer says that, and the daily values are still there.
    func testAWeekIsComparedWithoutTheRestAndSickDays() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let owner = try XCTUnwrap(SleepOverrideDevice("my-whoop")), key = owner.prefix(.restMode) + "2026-10-10"
        let window = SleepOverrideDevice.RestWindow(deviceToken: owner.token, startDay: "2026-10-10", endDay: "2026-10-11")
        try store.setThrowing(key, value: String(decoding: JSONEncoder().encode(window), as: UTF8.self))
        _ = try await store.upsertJournal([JournalEntry(day: "2026-10-03", question: "Feeling sick?", answeredYes: true, notes: nil)],
                                          deviceId: JournalRead.nativeSource)
        let days = (1...14).map { d -> TrendsInputs.Day in
            let hrv: Double = d == 3 ? 20 : (10...11).contains(d) ? 90 : d < 8 ? 60 : 66
            return TrendsInputs.Day(dayIso: String(format: "2026-10-%02d", d), hrvMs: hrv, spo2Pct: 97)
        }
        var input = TrendsInputs(zone: .utc, endDayIso: "2026-10-14", days: days)
        await input.askDaysLeftOut(reader: reader)
        let trends = try TrendsSnapshot.build(input)
        XCTAssertEqual(trends.daysLeftOut, ["2026-10-03", "2026-10-10", "2026-10-11"])
        let hrv = try XCTUnwrap(trends.summaries.first { $0.metric == .hrv })
        XCTAssertEqual([hrv.last7Mean, hrv.prior7Mean, hrv.delta], [66, 60, 6])
        XCTAssertEqual([hrv.last7Count, hrv.prior7Count], [5, 6])
        XCTAssertEqual([trends.spo2Summary?.last7Count, trends.spo2Summary?.prior7Count], [5, 6])
        let series = try XCTUnwrap(trends.series.first { $0.metric == .hrv && $0.days == 21 })
        XCTAssertEqual(series.rolling7.values.last, 66, "the average beside the chart is the same one")
        XCTAssertEqual(series.values.values.suffix(5).first, 90, "the day itself is still drawn")

        try store.setThrowing(key, value: "{")
        await input.askDaysLeftOut(reader: reader)
        let unread = try TrendsSnapshot.build(input)
        XCTAssertNil(unread.daysLeftOut)
        XCTAssertTrue(unread.laneSummaries.allSatisfy { $0.last7Mean == nil && $0.prior7Mean == nil && $0.delta == nil })
        XCTAssertTrue(unread.laneSummaries.allSatisfy { $0.last7Count == 0 && $0.prior7Count == 0 })
        XCTAssertEqual(unread.series.first { $0.metric == .hrv && $0.days == 21 }?.values, series.values)
        let text = String(decoding: try JSONEncoder().encode(unread), as: UTF8.self)
        XCTAssertTrue(text.contains(#""daysLeftOut":null"#), "not read is written, and is not an empty list")
        XCTAssertNil(try JSONDecoder().decode(TrendsSnapshot.self, from: Data(text.utf8)).daysLeftOut)
    }

    /// A week has a mean from four days on (TRENDS-041). With three there is none and no change, and the count says three. The line
    /// says the same, and the first day of the chart has the days before it in its week. The tile on Today asks the same rule.
    func testAWeekNeedsFourDays() async throws {
        let away = try await RestAndSickDays(sick: ["2026-10-25"], rest: "2026-12-01"..."2026-12-02")
        let days = (1...28).map { d in
            // The week to the 28th has four days, one of them sick. The week before it has four.
            TrendsInputs.Day(dayIso: String(format: "2026-10-%02d", d), hrvMs: d > 25 || (19...21).contains(d) ? nil : d > 21 ? 66 : 60)
        }
        var input = TrendsInputs(zone: .utc, endDayIso: "2026-10-28", days: days)
        func hrv() throws -> TrendsSnapshot.Summary { try XCTUnwrap(try TrendsSnapshot.build(input).summaries.first { $0.metric == .hrv }) }
        let four = try hrv()
        XCTAssertEqual([four.last7Mean, four.prior7Mean, four.delta], [66, 60, 6])
        await input.askDaysLeftOut(reader: away.reader)
        let three = try hrv()
        XCTAssertEqual([three.last7Mean, three.prior7Mean, three.delta], [nil, 60, nil])
        XCTAssertEqual([three.last7Count, three.prior7Count], [3, 4])
        let line = try XCTUnwrap(try TrendsSnapshot.build(input).series.first { $0.metric == .hrv && $0.days == 21 }).rolling7.values
        XCTAssertEqual(line.first, 60)
        XCTAssertEqual(line.last?.isNaN, true)
        XCTAssertNil(GooseBaselineStats.trailingMean([60, 60, 60, 70]))
        XCTAssertEqual(GooseBaselineStats.trailingMean([60, 60, 60, 60, 70]), 60)
    }

    /// The last 30 days against the 90 before them. The two stretches share no day, a rest or sick day is in neither, and a
    /// side needs 14 days. When the rest and sick days cannot be read there is an error and no number.
    func testAMonthIsComparedWithTheNinetyDaysBeforeIt() async throws {
        let away = try await RestAndSickDays(sick: ["2026-10-03"], rest: "2026-08-10"..."2026-08-12")
        let left = ["2026-10-03", "2026-08-10", "2026-08-11", "2026-08-12"], first = try XCTUnwrap(ChargeProvenanceKeys.isoEpochDay("2026-07-01"))
        // 1 July to 28 September, then 29 September to 28 October. The strap was off on 20 October. Breathing has 13 days that
        // count among the 30, because one of its 14 is the sick day. Skin temperature has 14. Sleep has 13 among the 90.
        _ = try await away.reader.store.upsertDailyMetrics((0..<120).compactMap { d in
            let day = ChargeProvenanceKeys.isoDay(fromEpochDay: first + d)
            guard day != "2026-10-20" else { return nil }
            return DailyMetric(day: day, totalSleepMin: d < 77 ? nil : 420, efficiency: 0.9, deepMin: nil, remMin: nil, lightMin: nil, disturbances: 0,
                               restingHr: 52, avgHrv: left.contains(day) ? 10 : d < 90 ? 60 : 66, recovery: nil, strain: nil, exerciseCount: 0,
                               skinTempDevC: d < 90 ? 0.25 : d < 105 ? 0.5 : nil, respRateBpm: d < 104 ? 15 : nil)
        }, deviceId: "my-whoop-noop")
        let changes = try await MonthChange.read(through: "2026-10-28", reader: away.reader)
        let hrv = try XCTUnwrap(changes[.hrv]), breathing = try XCTUnwrap(changes[.respRate]), oxygen = try XCTUnwrap(changes[.spo2])
        XCTAssertEqual([hrv.recent.mean, hrv.earlier.mean, hrv.change], [66, 60, 6])
        XCTAssertEqual([hrv.recent.days, hrv.recent.leftOut, hrv.earlier.days, hrv.earlier.leftOut], [28, 1, 87, 3])
        XCTAssertEqual([breathing.recent.mean, breathing.earlier.mean, breathing.change], [nil, 15, nil])
        XCTAssertEqual([breathing.recent.days, MonthChange.needed], [13, 14])
        let skin = try XCTUnwrap(changes[.skinTemp]), sleep = try XCTUnwrap(changes[.sleepMinutes])
        XCTAssertEqual([skin.recent.mean, skin.earlier.mean, skin.change], [0.5, 0.25, 0.25])
        XCTAssertEqual(skin.recent.days, 14)
        XCTAssertEqual([sleep.recent.mean, sleep.earlier.mean, sleep.change], [420, nil, nil])
        XCTAssertEqual(sleep.earlier.days, 13)
        XCTAssertEqual([oxygen.recent.days, oxygen.earlier.days], [0, 0])

        // The last 7 days against the 30 before them, 22 September to 21 October: 7 days of 60 and 21 of 66.
        let weeks = try await MonthChange.read(MonthChange.weekMetrics, through: "2026-10-28", recent: .week, earlier: .month, reader: away.reader)
        let week = try XCTUnwrap(weeks[.hrv])
        XCTAssertEqual([week.recent.mean, week.earlier.mean, week.change], [66, 64.5, 1.5])
        XCTAssertEqual([week.recent.days, week.recent.needed, week.recent.leftOut], [7, 4, 0])
        XCTAssertEqual([week.earlier.days, week.earlier.needed, week.earlier.leftOut], [28, 14, 1])
        XCTAssertNil(weeks[.respRate], "the sheet does not show it")

        try away.damage()
        do {
            _ = try await MonthChange.read(through: "2026-10-28", reader: away.reader)
            XCTFail("days that cannot be read are not none")
        } catch {}
    }

    /// The measurements that only Android's list shows go by the same rule: no rest or sick day, no night that is still arriving,
    /// and one kind of skin temperature. One that no day has is not in the answer.
    func testTheOtherMeasurementsOfTheListAreComparedTheSameWay() async throws {
        let away = try await RestAndSickDays(sick: ["2026-10-03"], rest: "2026-10-10"..."2026-10-11")
        let days = (1...14).map { d -> TrendsInputs.Day in
            var day = TrendsInputs.Day(dayIso: String(format: "2026-10-%02d", d), hrvMs: 60)
            day.deepMinutes = [3, 10, 11].contains(d) ? 200 : d == 14 ? 5 : d < 8 ? 60 : 66
            // The 2nd comes from an import, which holds the temperature itself.
            day.skinTempC = d == 2 ? 33.5 : d < 8 ? 0.25 : 0.5
            day.nightIsOpen = d == 14
            return day
        }
        var input = TrendsInputs(zone: .utc, endDayIso: "2026-10-14", days: days)
        await input.askDaysLeftOut(reader: away.reader)
        let measures = try TrendsSnapshot.measures(input)
        XCTAssertEqual(measures.map(\.metric), [.deepSleep, .skinTemp])
        XCTAssertEqual(measures.map(\.last7Mean), [66, 0.5])
        XCTAssertEqual(measures.map(\.prior7Mean), [60, 0.25])
        XCTAssertEqual(measures.map(\.delta), [6, 0.25])
        XCTAssertEqual(measures.map(\.last7Count), [4, 4])
        XCTAssertEqual(measures.map(\.prior7Count), [6, 5])
        let drawn = try XCTUnwrap(measures.first?.series.first { $0.days == 21 })
        XCTAssertEqual(drawn.values.values.suffix(5), [200, 200, 66, 66, 5], "every night is still drawn")

        try away.damage()
        await input.askDaysLeftOut(reader: away.reader)
        let unread = try TrendsSnapshot.measures(input)
        XCTAssertEqual(unread.map(\.metric), [.deepSleep, .skinTemp])
        XCTAssertTrue(unread.allSatisfy { $0.last7Mean == nil && $0.prior7Mean == nil && $0.delta == nil && $0.last7Count + $0.prior7Count == 0 })
    }

    /// A level that changed only because the wearer was in Rest mode is no shift, and those days are in no baseline.
    func testRestDaysMakeNoShiftAndNoBaseline() throws {
        let start = 1, sick = Set(12...21)
        let days = (start...21).map { d in
            TrendsInputs.Day(dayIso: String(format: "2026-10-%02d", d), hrvMs: sick.contains(d) ? 30 + Double(d % 2) : 60 + Double(d % 2))
        }
        var input = TrendsInputs(zone: .utc, endDayIso: "2026-10-21", days: days)
        let every = try TrendsSnapshot.build(input)
        let all = try XCTUnwrap(every.series.first { $0.metric == .hrv && $0.days == 21 })
        XCTAssertEqual(RegimeShifts.detect(for: all, in: every).map(\.dayIndex), [11])
        input.daysLeftOut = sick.sorted().map { String(format: "2026-10-%02d", $0) }
        let trends = try TrendsSnapshot.build(input)
        let series = try XCTUnwrap(trends.series.first { $0.metric == .hrv && $0.days == 21 })
        XCTAssertTrue(RegimeShifts.detect(for: series, in: trends).isEmpty)
        XCTAssertEqual(trends.compared(series.values.values, from: series.startDayIso).filter(\.isFinite).count, 11)
    }
}
