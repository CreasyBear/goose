import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore
import XCTest
@testable import NoopCore

/// The cases that every step of the one clock must hold: 03:59 and 04:00, a night across midnight, a nap after it, a dose taken in
/// one zone and read in another, a journey there and back, a change of the clocks, and a phone whose clock was wrong.
///
/// A line that is `wrong` keeps what the code says today and the step that puts it right. That step takes the mark away, and no
/// step may change what another line says. When a step replaces the function that a line asks, the line asks the new one.
/// What a phone works out for itself is in the phone's own tests.
final class ClockCaseTests: XCTestCase {
    private struct Line {
        let what: String, must: String
        /// Nil for a line that is right.
        let today: String?, step: Int?
        let says: () async throws -> String
    }

    private func right(_ what: String, _ must: String, _ says: @escaping () async throws -> String) -> Line {
        Line(what: what, must: must, today: nil, step: nil, says: says)
    }

    private func wrong(_ what: String, must: String, today: String, step: Int, _ says: @escaping () async throws -> String) -> Line {
        Line(what: what, must: must, today: today, step: step, says: says)
    }

    private func check(_ lines: Line...) async throws {
        for line in lines {
            let said = try await line.says()
            guard let today = line.today, let step = line.step else {
                XCTAssertEqual(said, line.must, line.what)
                continue
            }
            XCTAssertNotEqual(today, line.must, line.what)
            XCTAssertEqual(said, today, "\(line.what): it must be \(line.must). If step \(step) did that, take its mark away")
        }
    }

    override func tearDown() {
        HostTimeZone.reset()
        super.tearDown()
    }

    // MARK: 03:59 and 04:00

    func testAMinuteBeforeFourAndFour() async throws {
        phone(in: perth)
        let store = try await WhoopStore.inMemory(), before = at("2026-12-24 03:59", perth), four = at("2026-12-24 04:00", perth)
        func dose(_ moment: Int) -> String { DoseDueSlots.logicalDay(nowSec: Int64(moment), zone: zoneOf(perth)).description }
        func meal(_ moment: Int) -> String { FoodLog.quickEntry(name: "Toast", kcal: 90, at: date(moment)).day }
        func weighIn(_ moment: Int) async -> String {
            await CoreBody.weighIn(store: store, kg: 80, at: date(moment), note: nil, source: "manual")?.day ?? "not saved"
        }
        try await check(
            right("A dose at 03:59", "2026-12-23") { dose(before) },
            right("A dose at 04:00", "2026-12-24") { dose(four) },
            wrong("A meal at 03:59", must: "2026-12-23", today: "2026-12-24", step: 6) { meal(before) },
            right("A meal at 04:00", "2026-12-24") { meal(four) },
            wrong("A weigh-in at 03:59", must: "2026-12-23", today: "2026-12-24", step: 6) { await weighIn(before) },
            right("A weigh-in at 04:00", "2026-12-24") { await weighIn(four) },
            right("The strain so far at 03:59 begins", "2026-12-23 04:00") { self.clock(LiveEffortScore.window(now: date(before)).from, perth) },
            right("The strain so far at 10:00 begins", "2026-12-24 04:00") {
                self.clock(LiveEffortScore.window(now: date(at("2026-12-24 10:00", perth))).from, perth)
            },
            right("The strain at 03:59 and that of the day once it is over begin and end together", "yes") {
                let day = GooseDay(of: before), sofar = LiveEffortScore.window(now: date(before)), whole = day.span!
                return sofar.from == whole.lowerBound && day.ranges(until: before).last?.upperBound == before + 1
                    && whole.upperBound == four ? "yes" : "no"
            },
            right("A workout at 00:30 counts on the 23rd", "2026-12-23") { GooseDay(of: at("2026-12-24 00:30", perth)).iso })
    }

    // MARK: Nights and naps

    func testANightAcrossMidnight() async throws {
        phone(in: perth)
        let slept = try await sleeps(("2026-12-23 23:00", "2026-12-24 06:30"))
        func nightAfter(_ clock: String) -> String {
            DoseDueSlots.nightDay(afterDoseAt: Int64(at(clock, perth)), zone: zoneOf(perth)).description
        }
        try await check(
            right("The night of 23:00 to 06:30", "2026-12-24") { try await self.nights(slept).joined(separator: " ") },
            right("The night after a dose at 22:30", "2026-12-24") { nightAfter("2026-12-23 22:30") },
            right("The night after a dose at 01:00", "2026-12-24") { nightAfter("2026-12-24 01:00") },
            right("The night after a dose at 22:00 the next evening", "2026-12-25") { nightAfter("2026-12-24 22:00") },
            // Resting rate 50 in the night after the first dose and 60 in the one after the second: 55 is usual, over enough nights for a mean.
            right("What followed a dose at 01:00, when another was taken at 22:00 on the same date", "2026-12-23 -5") {
                let doses = ["2026-12-24 01:00", "2026-12-24 22:00", "2026-12-28 01:00"].map { self.caffeine(at($0, perth), offset: 28_800) }
                let days = [("22", 55.0), ("23", 55.0), ("24", 50.0), ("25", 60.0)].map { TrendsInputs.Day(dayIso: "2026-12-\($0.0)", restingHrBpm: $0.1) }
                let like = SimilarDayMatchSummary.build(compoundId: "caffeine", doses: doses, days: days, zone: zoneOf(perth)).first
                return like.map { "\($0.dayIso) \(Int($0.rhrDeltaBpm ?? 0))" } ?? "nothing"
            })
    }

    func testAnEarlyWake() async throws {
        phone(in: perth)
        let slept = try await sleeps(("2026-12-23 21:00", "2026-12-24 03:30"))
        func lastNight(_ clock: String) -> String { Today(at: at(clock, perth), in: self.places((perth, "2026-12-01 12:00"))).lastNight.wakeDate.iso }
        try await check(
            right("The night of 21:00 to 03:30", "2026-12-24") { try await self.nights(slept).joined(separator: " ") },
            right("Last night, at 03:45", "2026-12-23") { lastNight("2026-12-24 03:45") },
            right("Last night, at 04:00", "2026-12-24") { lastNight("2026-12-24 04:00") })
    }

    func testANapAfterMidnight() async throws {
        phone(in: perth)
        let apart = try await sleeps(("2026-12-24 00:20", "2026-12-24 01:10"), ("2026-12-24 03:10", "2026-12-24 09:00"))
        let joined = try await sleeps(("2026-12-24 00:20", "2026-12-24 01:10"), ("2026-12-24 02:30", "2026-12-24 09:00"))
        try await check(
            wrong("The day of a nap from 00:20 to 01:10", must: "2026-12-23", today: "2026-12-24", step: 5) { try await self.napDay(apart) },
            right("The night after it, from 03:10", "2026-12-24") { try await self.nights(apart).joined(separator: " ") },
            right("Awake for less than 90 minutes it is no nap", "no nap") { try await self.napDay(joined) })
    }

    // MARK: Another zone

    /// Taken at 02:00 in Perth on 12 January, on the day of the 11th. The phone is in Sydney now, where that was 05:00.
    func testADoseTakenInPerthAndReadInSydney() async throws {
        phone(in: sydney)
        let taken = at("2027-01-12 02:00", perth), dose = caffeine(taken, offset: 28_800)
        try await check(
            right("Its day", "2027-01-11") { dose.logicalDay(or: zoneOf(sydney)).description },
            right("Its time", "02:00 Perth time") {
                GooseFormatter.timeWithPlace(Int64(taken), loggedOffsetSec: 28_800, zone: zoneOf(sydney), place: "Perth")
            },
            right("The night after it, in Matched Nights and Aligned Nights", "2027-01-12") {
                let split = DoseNightSplit.build(compoundId: "caffeine", doses: [dose], startDayIso: "2027-01-10", days: 5, zone: zoneOf(sydney))
                return split?.exposed.map { PkLocalDate(iso: "2027-01-10")!.plusDays(Int64($0)).description }.joined(separator: " ") ?? "none"
            },
            right("Its offset, on the way to similar days on Android", "28800") {
                let event = try DoseEvent("d", "caffeine", "Caffeine", 200, Int64(taken), 5, utcOffsetSeconds: 28_800)
                return CoreBiohack.toGooseDose(event, customs: [], overrides: [:]).utcOffsetSeconds.map(String.init) ?? "dropped"
            },
            right("Its day in a trial", "2027-01-11") {
                let start = Int64(at("2027-01-09 12:00", sydney))
                var trial = try Nof1ProtocolEngine.createFrozenTrial(
                    trialId: "T-1", hypothesisId: "H-1", hypothesisStatement: "Magnesium raises HRV", competingHypothesis: "Null",
                    compound: "magnesium_glycinate", doseMg: 200, timingRule: "21:00", primaryMetric: .hrvMs, expectedDirection: .increase,
                    baselineDaysRequired: 3, activeDaysRequired: 3, washoutDays: 3, frozenAtEpochSec: start)
                trial = try Nof1ProtocolEngine.beginBaselineGate(trial, nowSec: start)
                let event = try DoseEvent("d", "magnesium_glycinate", "Magnesium", 200, Int64(taken), 12, utcOffsetSeconds: 28_800)
                let nights = (10...14).map { WearableDayObservationInput(dayIso: "2027-01-\($0)", hrvMs: 60) }
                let synced = try TrialAutoObserver.sync(trial: trial, metrics: nights, doses: [event], zone: zoneOf(sydney),
                                                        upToDayIso: "2027-01-14").trial
                return synced.baselineObservations.filter { $0.doseTaken == true }.map(\.date).joined(separator: " ")
            })
    }

    func testADinnerInPerthReadInSydney() async throws {
        phone(in: perth)
        let eaten = at("2027-01-12 19:00", perth), day = FoodLog.quickEntry(name: "Dinner", kcal: 700, at: date(eaten)).day
        phone(in: sydney)
        let been = places((perth, "2026-12-01 12:00"), (sydney, "2027-01-14 09:00"))
        try await check(
            right("Its day", "2027-01-12") { day },
            right("Its time", "19:00 local time") {
                GooseFormatter.timeWithPlace(Int64(eaten), loggedOffsetSec: been.offset(at: eaten), zone: zoneOf(sydney), place: nil)
            })
    }

    /// 07:00 in Perth is 23:00 of the evening before in London.
    func testANightInPerthReadInLondon() async throws {
        phone(in: perth)
        let slept = try await sleeps(("2027-01-11 23:00", "2027-01-12 07:00"))
        for (place, seen) in [(perth, at("2026-12-01 12:00", perth)), ("Europe/London", at("2027-01-14 09:00", "Europe/London"))] {
            phone(in: place)
            await ZoneHistory.follow(in: slept.store, now: seen)
        }
        try await check(
            right("The night of 23:00 to 07:00", "2027-01-12") { try await self.nights(slept).joined(separator: " ") },
            right("A day in London", "2027-01-20 00:00") {
                self.clock(HostTimeZone.startOfDayEpoch(forDayKey: "2027-01-20")!, "Europe/London")
            },
            right("A day in Perth", "2027-01-05 00:00") { self.clock(HostTimeZone.startOfDayEpoch(forDayKey: "2027-01-05")!, perth) })
    }

    // MARK: A journey, and a change of the clocks

    func testPerthToSydneyAndBack() async throws {
        phone(in: perth)
        let afternoon = places((perth, "2026-12-01 12:00"), (sydney, "2027-01-11 17:05"), (perth, "2027-01-14 17:20"))
        let night = places((perth, "2026-12-01 12:00"), (sydney, "2027-01-11 17:05"), (perth, "2027-01-15 01:30"))
        try await check(
            right("Out on the 11th", "21") { self.hours("2027-01-11", afternoon) },
            right("Home on the 14th", "27") { self.hours("2027-01-14", afternoon) },
            right("Home in the night to the 15th: the 14th", "24 and 2.5") { self.hours("2027-01-14", night) },
            right("Home in the night to the 15th: the 15th", "0.5 and 24") { self.hours("2027-01-15", night) },
            wrong("Minutes between two scored days, out", must: "0", today: "-180", step: 5) {
                self.gap("2027-01-11", 28_800, "2027-01-12", 39_600, now: "2027-02-01 12:00", perth)
            },
            wrong("Minutes between two scored days, home", must: "0", today: "180", step: 5) {
                self.gap("2027-01-13", 39_600, "2027-01-14", 28_800, now: "2027-02-01 12:00", perth)
            },
            right("A program at 08:00", "08:00 08:00 08:00 08:00 08:00 08:00") {
                let step = TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 365, targetLocalMin: 480)
                let program = try DoseSchedule(id: "s", compoundId: "caffeine", startEpochSec: Int64(at("2027-01-10 08:00", perth)), steps: [step],
                                               startDayIso: "2027-01-10")
                return [perth, perth, sydney, sydney, perth, perth].enumerated().flatMap { i, place in
                    DoseDueSlots.slots(day: PkLocalDate(iso: "2027-01-10")!.plusDays(Int64(i)), zone: zoneOf(place), schedules: [program], doses: [])
                        .map { GooseFormatter.time($0.atSec, zone: zoneOf(place)) }
                }.joined(separator: " ")
            })
    }

    func testAChangeOfTheClocks() async throws {
        phone(in: sydney)
        let home = places((sydney, "2026-09-01 12:00"))
        func doseDay(_ iso: String) -> String {
            let day = DoseDueSlots.logicalDayWindow(PkLocalDate(iso: iso)!, zone: zoneOf(sydney))
            return "\((day.end - day.start) / 3_600)"
        }
        try await check(
            right("3 October 2026", "23") { self.hours("2026-10-03", home) },
            right("3 April 2027", "25") { self.hours("2027-04-03", home) },
            right("3 October 2026, for doses", "23") { doseDay("2026-10-03") },
            right("3 April 2027, for doses", "25") { doseDay("2027-04-03") },
            right("Minutes between two scored days in October", "0") {
                self.gap("2026-10-03", nil, "2026-10-04", nil, now: "2026-10-20 12:00", sydney)
            },
            right("Minutes between two scored days in April", "0") {
                self.gap("2027-04-03", nil, "2027-04-04", nil, now: "2027-04-20 12:00", sydney)
            },
            right("02:30 on 4 April 2027", "twice, 60 minutes apart") {
                guard case .twice(let first, let second) = GooseDay(iso: "2027-04-03")!.moment(clock: 9_000, in: home) else { return "once" }
                return "twice, \((second - first) / 60) minutes apart"
            })
    }

    // MARK: A phone whose clock was wrong

    /// It ran a day ahead for ten minutes. A dose was logged with Now, and the zone was noted.
    func testAClockThatRanADayAhead() async throws {
        phone(in: perth)
        let now = at("2026-12-24 20:10", perth), store = try await WhoopStore.inMemory()
        var been = places((perth, "2026-12-01 12:00"), (sydney, "2026-12-25 23:00"))
        phone(in: sydney)
        been.note(.phone(at: now), seenAt: now)
        try await check(
            right("Zones noted later than now", "0") { "\(been.stays.filter { $0.from > now }.count)" },
            wrong("Who names a dose that is dated later than now", must: "the core", today: "nobody", step: 3) {
                let doses = [["id": "d", "takenAtEpochSec": at("2026-12-25 20:00", perth)] as [String: Any]]
                let json = String(decoding: try JSONSerialization.data(withJSONObject: ["now": now, "records": doses]), as: UTF8.self)
                let snapshot = GooseClock.fixed(
                    instant: Date(timeIntervalSince1970: TimeInterval(now)),
                    zone: TimeZone(identifier: sydney) ?? .gmt
                ).snapshot()
                let answer = await CoreClockOps.run("clock.laterThanNow", json: json, store: store, snapshot: snapshot)
                return answer.contains("unknownOp") ? "nobody" : "the core"
            },
            right("Whose clock is right, with the strap near", "the app asks") {
                if case .askFirst = ClockPolicy.answer(deviceClock: now, wallNow: now + 86_400, firstPaired: now - 30 * 86_400) { return "the app asks" }
                return "the app decides"
            })
    }

    // MARK: What the lines are made of

    private func phone(in zone: String) { HostTimeZone.configure(tzId: zone) }

    /// Where the phone was, by the clock there.
    private func places(_ stays: (zone: String, since: String)...) -> ZoneHistory {
        let moments = stays.map { at($0.since, $0.zone) }
        defer { phone(in: stays[stays.count - 1].zone) }
        phone(in: stays[0].zone)
        var history = ZoneHistory(phone: .phone(at: moments[0]), now: moments[0])
        for (stay, moment) in zip(stays, moments).dropFirst() {
            phone(in: stay.zone)
            history.note(.phone(at: moment), seenAt: moment)
        }
        return history
    }

    private func hours(_ iso: String, _ places: ZoneHistory) -> String {
        GooseDay(iso: iso)!.ranges(in: places).map { String(format: "%g", Double($0.count) / 3_600) }.joined(separator: " and ")
    }

    private func clock(_ moment: Int, _ place: String) -> String {
        PkLocalDate(epochSec: Int64(moment), zone: zoneOf(place)).description + " " + GooseFormatter.time(Int64(moment), zone: zoneOf(place))
    }

    /// From the end of one scored day to the start of the next, in minutes: above 0 is time that no day has, below 0 time that
    /// both have. A day is read from some hours before it begins, so two ordinary days say what 0 is.
    private func gap(_ day: String, _ offset: Int?, _ next: String, _ nextOffset: Int?, now: String, _ place: String) -> String {
        func between(_ day: String, _ offset: Int?, _ next: String, _ nextOffset: Int?) -> Int? {
            guard let one = DailyAnalysis.sleepReadWindow(forDay: day, now: at(now, place), tzOffset: offset),
                  let other = DailyAnalysis.sleepReadWindow(forDay: next, now: at(now, place), tzOffset: nextOffset) else { return nil }
            return other.from - one.to
        }
        let month = String(next.prefix(8))
        guard let found = between(day, offset, next, nextOffset), let ordinary = between(month + "08", nil, month + "09", nil) else { return "no day" }
        return "\((found - ordinary) / 60)"
    }

    private func caffeine(_ taken: Int, offset: Int) -> GooseDoseRecord {
        GooseDoseRecord(id: "dose-\(taken)", compoundId: "caffeine", amount: 200, unit: .mg, takenAtEpochSec: Int64(taken), utcOffsetSeconds: offset)
    }

    /// The nights as the strap found them, by the clock in Perth.
    private func sleeps(_ spans: (from: String, to: String)...) async throws -> StoreReader {
        let store = try await WhoopStore.inMemory()
        _ = try await store.upsertSleepSessions(spans.map { span in
            let start = at(span.from, perth), end = at(span.to, perth)
            return CachedSleepSession(startTs: start, endTs: end, efficiency: 0.9, restingHr: 52, avgHrv: 60,
                                      stagesJSON: AnalyticsEngine.encodeStages([.init(start: start, end: end, stage: "light")]),
                                      deviceId: "my-whoop-noop")
        }, deviceId: "my-whoop-noop")
        return StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
    }

    private func projected(_ slept: StoreReader) async throws -> [String: CoreRead.SleepProjection] {
        try await CoreRead.projectedSleep(from: "2026-12-20", to: "2027-01-31", reader: slept)
    }

    private func nights(_ slept: StoreReader) async throws -> [String] {
        try await projected(slept).filter { $0.value.main != nil }.keys.sorted()
    }

    private func napDay(_ slept: StoreReader) async throws -> String {
        try await projected(slept).first { !SleepNight.naps($0.value.rows, mainGroup: $0.value.group).isEmpty }?.key ?? "no nap"
    }

    func testPkLocalDateAndSchedulePauseSpanJsonAndTimezoneRoundTripsAndInvalidRejections() throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let decoder = JSONDecoder()

        let march8 = try XCTUnwrap(PkLocalDate(year: 2026, month: 3, day: 8))
        let march15 = try XCTUnwrap(PkLocalDate(year: 2026, month: 3, day: 15))
        let encodedDate = String(decoding: try encoder.encode(march8), as: UTF8.self)
        XCTAssertEqual(encodedDate, "\"2026-03-08\"", "PkLocalDate encodes as a single-value Gregorian yyyy-MM-dd scalar")
        XCTAssertEqual(try decoder.decode(PkLocalDate.self, from: Data(encodedDate.utf8)), march8)

        let span = SchedulePauseSpan(fromDay: march8, untilDay: march15)
        let encodedSpan = String(decoding: try encoder.encode(span), as: UTF8.self)
        XCTAssertEqual(encodedSpan, "{\"fromDay\":\"2026-03-08\",\"untilDay\":\"2026-03-15\"}")
        XCTAssertEqual(try decoder.decode(SchedulePauseSpan.self, from: Data(encodedSpan.utf8)), span)

        let legacySpanJson = "{\"fromDay\":{\"epochDay\":\(march8.epochDay)},\"untilDay\":{\"epochDay\":\(march15.epochDay)}}"
        XCTAssertEqual(try decoder.decode(SchedulePauseSpan.self, from: Data(legacySpanJson.utf8)), span)

        let openSpan = SchedulePauseSpan(fromDay: march8, untilDay: nil)
        let legacyOpenJson = "{\"fromDay\":{\"epochDay\":\(march8.epochDay)}}"
        XCTAssertEqual(try decoder.decode(SchedulePauseSpan.self, from: Data(legacyOpenJson.utf8)), openSpan)

        // Boundary 4-digit Gregorian dates round-trip from both ISO strings and legacy epochDay objects.
        for (iso, expectedEpochDay) in [("0000-01-01", Int64(-719_528)), ("1969-12-31", Int64(-1)), ("9999-12-31", Int64(2_932_896))] {
            let parsed = try XCTUnwrap(PkLocalDate(iso: iso))
            XCTAssertEqual(parsed.epochDay, expectedEpochDay)
            XCTAssertEqual(String(decoding: try encoder.encode(parsed), as: UTF8.self), "\"\(iso)\"")
            let fromLegacy = try decoder.decode(PkLocalDate.self, from: Data("{\"epochDay\":\(expectedEpochDay)}".utf8))
            XCTAssertEqual(fromLegacy, parsed)
        }

        // Invalid calendar dates, malformed strings, out-of-range legacy epochDays, and integer overflow must throw.
        let invalidPayloads = [
            "\"2026-02-29\"",
            "\"2026-02-30\"",
            "\"2026-13-01\"",
            "\"2026-00-10\"",
            "\"2026-3-8\"",
            "\"+10000-01-01\"",
            "\"-0001-12-31\"",
            "\"\"",
            "20520",
            "{\"epochDay\":-719529}",
            "{\"epochDay\":2932897}",
            "{\"epochDay\":9223372036854775807}",
            "{\"epochDay\":-9223372036854775808}",
            "{\"epochDay\":99999999999999999999999}",
        ]
        for bad in invalidPayloads {
            XCTAssertThrowsError(try decoder.decode(PkLocalDate.self, from: Data(bad.utf8)), "must reject \(bad)")
        }
        XCTAssertThrowsError(try encoder.encode(PkLocalDate(epochDay: 2_932_897)))
        XCTAssertNil(PkLocalDate(year: -1, month: 12, day: 31))
        XCTAssertNil(PkLocalDate(year: 10_000, month: 1, day: 1))

        // Time-zone round-tripping across UTC, Perth, Sydney spring/fall DST, New York, and Honolulu.
        for tzId in ["UTC", perth, sydney, "America/New_York", "Pacific/Honolulu"] {
            let z = zoneOf(tzId)
            for iso in ["2026-04-05", "2026-10-04", "2026-11-01", "2026-12-31"] {
                let d = try XCTUnwrap(PkLocalDate(iso: iso))
                let start = d.atStartOfDay(z)
                XCTAssertEqual(PkLocalDate(epochSec: start, zone: z), d, "\(tzId) \(iso) start")
                XCTAssertEqual(PkLocalDate(epochSec: start - 1, zone: z), d.plusDays(-1), "\(tzId) \(iso) before start")
                let roundTripped = try decoder.decode(PkLocalDate.self, from: try encoder.encode(d))
                XCTAssertEqual(roundTripped.atStartOfDay(z), start, "\(tzId) \(iso) JSON round-trip")
            }
        }

        // Sibling package access to `package func pkRequire` within the aggregate package.
        XCTAssertNoThrow(try pkRequire(true, "ok"))
        XCTAssertThrowsError(try pkRequire(false, "bad input", forTheUser: true)) { error in
            XCTAssertEqual(error as? PkInvalidArgument, PkInvalidArgument("bad input", forTheUser: true))
        }
    }
}

private let perth = "Australia/Perth", sydney = "Australia/Sydney"

/// Not `zone`: inside a test class that name is `NSObject.zone`.
private func zoneOf(_ id: String) -> PkZone { .timeZone(TimeZone(identifier: id)!) }
private func date(_ moment: Int) -> Date { Date(timeIntervalSince1970: TimeInterval(moment)) }

/// The moment at which a clock in `place` showed `clock`, such as `2027-01-11 14:05`.
private func at(_ clock: String, _ place: String) -> Int {
    let numbers = clock.split { !$0.isNumber }.map { Int64($0)! }
    let day = PkLocalDate(year: Int(numbers[0]), month: Int(numbers[1]), day: Int(numbers[2]))!
    return Int(zoneOf(place).epochSec(ofLocalSeconds: day.epochDay * 86_400 + numbers[3] * 3_600 + numbers[4] * 60))
}
