import Foundation
import Testing
import GooseAppState
import GooseBiohack
import WhoopStore

struct SampleSleepTests {
    private struct Span: Decodable {
        let start: Int
        let end: Int
        let stage: String
    }

    private struct Trace: Decodable {
        struct Night: Decodable { let inBedFrom: String }
        struct HeartRate: Decodable {
            struct Stretch: Decodable {
                let from: String
                let everySec: Int
                let bpm: [Int]
            }
            let readings: [Stretch]
        }
        let lastNight: Night
        let heartRate: HeartRate
    }

    private func sampleJSON() throws -> String {
        var folder = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { folder.deleteLastPathComponent() }
        return try String(contentsOf: folder.appendingPathComponent("spec/sample-person.json"), encoding: .utf8)
    }

    // More > Sample at 21:00 Denver on the spring gap, the autumn fold and the following ordinary day.
    @Test(arguments: [Int64(1_773_025_200), 1_793_592_000, 1_793_678_400])
    func phoneSeedKeepsElapsedStagesAndLocalWake(now: Int64) async throws {
        let denver = try #require(TimeZone(identifier: "America/Denver"))
        let zone = PkZone.timeZone(denver)
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = denver
        let wake = try #require(calendar.date(bySettingHour: 6, minute: 45, second: 0,
                                              of: Date(timeIntervalSince1970: TimeInterval(now))))
        try await checkNight(clock: .phone(now: now, zone: zone), zone: zone, now: now, wake: Int(wake.timeIntervalSince1970))
    }

    @Test func fileAndPerthPhoneKeepTheOriginalNight() async throws {
        let zone = try #require(PkZone.identifier("Australia/Perth"))
        let now = SamplePerson.at("2026-12-22T21:00")
        let wake = Int(SamplePerson.at("2026-12-22T06:45"))
        for clock in [GooseSampleClock.file, .phone(now: now, zone: zone)] {
            try await checkNight(clock: clock, zone: zone, now: now, wake: wake)
        }
    }

    @Test func beforeLocalWakeTheSessionAndTodaysSleepAreStillAbsent() async throws {
        let denver = try #require(TimeZone(identifier: "America/Denver"))
        let zone = PkZone.timeZone(denver)
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = denver
        let beforeWake = try #require(calendar.date(from: DateComponents(year: 2026, month: 3, day: 8, hour: 6, minute: 44)))
        let now = Int64(beforeWake.timeIntervalSince1970)
        let journal = try SqliteBiohackStore(path: nil, zone: zone, clock: { now })
        let strap = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        _ = try await GooseSamplePerson.seed(json: sampleJSON(), journal: journal, strap: strap, clock: .phone(now: now, zone: zone))
        #expect(try await strap.sleepSessions(deviceId: "my-whoop", from: 0, to: Int.max / 2, limit: 1).isEmpty)
        let days = try await strap.dailyMetrics(deviceId: "my-whoop", from: "2026-03-07", to: "2026-03-08")
        #expect(days.map(\.day) == ["2026-03-07"])
        // The last two-minute reading before 06:44 is 06:43. The wake reading must still be absent.
        let tail = try await strap.hrSamples(deviceId: "my-whoop", from: Int(now) - 60, to: Int(now) + 86_400, limit: 2)
        #expect(tail.map(\.ts) == [Int(now) - 60])
        #expect(tail.map(\.bpm) == [65])
    }

    @Test func area5KeepsTheWakeReadingAndReplacesOnlyTheDaytimeTrace() async throws {
        let zone = try #require(PkZone.identifier("America/Denver"))
        let now: Int64 = 1_793_592_000
        let journal = try SqliteBiohackStore(path: nil, zone: zone, clock: { now })
        let strap = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        _ = try await GooseSamplePerson.seed(json: sampleJSON(), journal: journal, strap: strap,
                                             clock: .phone(now: now, zone: zone), variant: .area5)
        let sessions = try await strap.sleepSessions(deviceId: "my-whoop", from: 0, to: Int.max / 2, limit: 2)
        let wake = try #require(sessions.first?.endTs)
        let eight = wake + 75 * 60
        let edge = try await strap.hrSamples(deviceId: "my-whoop", from: wake, to: eight + 2, limit: 6)
        #expect(edge.map(\.ts) == [wake, eight, eight + 1, eight + 2])
        #expect(edge.map(\.bpm) == [67, 60, 60, 60])
    }

    @Test func aLateMealRefusalRemovesTheShiftedSleepAndTrace() async throws {
        let zone = try #require(PkZone.identifier("America/Denver"))
        let now: Int64 = 1_773_025_200
        let journal = try SqliteBiohackStore(path: nil, zone: zone, clock: { now })
        let strap = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        // The meal store refuses this after the strap has accepted the recordings.
        var file = try #require(try JSONSerialization.jsonObject(with: Data(sampleJSON().utf8)) as? [String: Any])
        var food = try #require(file["food"] as? [String: Any])
        var meals = try #require(food["meals"] as? [[String: Any]])
        meals[0]["kcal"] = -1
        food["meals"] = meals
        file["food"] = food
        let invalid = String(decoding: try JSONSerialization.data(withJSONObject: file), as: UTF8.self)
        do {
            _ = try await GooseSamplePerson.seed(json: invalid, journal: journal, strap: strap, clock: .phone(now: now, zone: zone))
            Issue.record("Seeded an invalid meal")
        } catch let error as GooseSampleError {
            #expect(error.description == "the meals were refused")
        }
        #expect(try await strap.sleepSessions(deviceId: "my-whoop", from: 0, to: Int.max / 2, limit: 1).isEmpty)
        #expect(try await strap.daoStorageCounts().hr == 0)
        #expect(try await journal.journalRevision() == 0)
    }

    @Test func aPhoneGapCannotConcealABadFileNight() async throws {
        let zone = try #require(PkZone.identifier("America/Denver"))
        let now: Int64 = 1_773_025_200
        let journal = try SqliteBiohackStore(path: nil, zone: zone, clock: { now })
        let strap = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        // This would span exactly 507 minutes across Denver's gap, but 567 on the file clock.
        let json = try sampleJSON().replacingOccurrences(of: "2026-12-21T22:18", with: "2026-12-21T21:18")
        do {
            _ = try await GooseSamplePerson.seed(json: json, journal: journal, strap: strap, clock: .phone(now: now, zone: zone))
            Issue.record("Accepted stages shorter than the original night")
        } catch let error as GooseSampleError {
            #expect(error.description == "the stages do not add up to the night")
        }
        #expect(try await journal.journalRevision() == 0)
        #expect(try await strap.sensorWriteSeq() == 0)
        #expect(try await strap.sleepSessions(deviceId: "my-whoop", from: 0, to: Int.max / 2, limit: 1).isEmpty)
        #expect(try await strap.dailyMetrics(deviceId: "my-whoop", from: "0000-01-01", to: "9999-12-31").isEmpty)
        #expect(GooseSamplePerson.sampleVariant(in: strap) == nil)
    }

    @Test func aValidFoldNightStillRefusesAnOccupiedStore() async throws {
        let zone = try #require(PkZone.identifier("America/Denver"))
        let now: Int64 = 1_793_592_000
        let journal = try SqliteBiohackStore(path: nil, zone: zone, clock: { now })
        let strap = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        let answer = JournalEntry(day: "2026-11-01", question: "Synthetic control", answeredYes: true, notes: nil)
        _ = try await strap.upsertJournal([answer], deviceId: "noop-journal")
        do {
            _ = try await GooseSamplePerson.seed(json: sampleJSON(), journal: journal, strap: strap, clock: .phone(now: now, zone: zone))
            Issue.record("Seeded an occupied store")
        } catch let error as GooseSampleError {
            #expect(error.description == "a store that is not empty")
        }
        let answers = try await strap.journalEntries(deviceId: "noop-journal", from: answer.day, to: answer.day)
        #expect(answers == [answer])
        #expect(try await journal.journalRevision() == 0)
        #expect(GooseSamplePerson.sampleVariant(in: strap) == nil)
    }

    private func checkNight(clock: GooseSampleClock, zone: PkZone, now: Int64, wake: Int) async throws {
        let journal = try SqliteBiohackStore(path: nil, zone: zone, clock: { now })
        let strap = try await WhoopStore.inMemory(clockNowMs: { now * 1_000 })
        _ = try await GooseSamplePerson.seed(json: sampleJSON(), journal: journal, strap: strap, clock: clock)
        let sessions = try await strap.sleepSessions(deviceId: "my-whoop", from: 0, to: Int.max / 2, limit: 2)
        try #require(sessions.count == 1)
        let session = sessions[0]
        #expect(session.endTs == wake)
        #expect(session.startTs == wake - 507 * 60)
        #expect(session.efficiency == 460.0 / 507.0)
        let json = try #require(session.stagesJSON)
        let spans = try JSONDecoder().decode([Span].self, from: Data(json.utf8))
        #expect(spans.map(\.stage) == ["wake", "light", "deep", "light", "rem", "wake", "light", "deep",
                                     "light", "rem", "light", "rem", "wake"])
        #expect(spans.map { $0.end - $0.start } == [8, 48, 47, 46, 40, 9, 43, 37, 60, 46, 45, 48, 30].map { $0 * 60 })
        var next = session.startTs
        for span in spans {
            #expect(span.start == next)
            next = span.end
        }
        #expect(next == session.endTs)
        #expect(try await !journal.listAllDoses().isEmpty)
        try await checkHeartRate(strap, session, zone)
    }

    private func checkHeartRate(_ strap: WhoopStore, _ session: CachedSleepSession, _ zone: PkZone) async throws {
        let trace = try JSONDecoder().decode(Trace.self, from: Data(sampleJSON().utf8))
        // The earlier ride is separated by days off the strap. Its own local 17:00 stays put.
        let ride = try #require(trace.heartRate.readings.first { $0.from == "2026-12-19T17:00" })
        let rideDay = PkLocalDate(epochSec: Int64(session.endTs), zone: zone).plusDays(-3)
        let rideStart = Int(DoseDueSlots.instant(ofLocalSecond: 17 * 3_600, onDay: rideDay, zone: zone))
        let rideRows = try await strap.hrSamples(deviceId: "my-whoop", from: rideStart, to: rideStart + 40 * 60 - 1,
                                                 limit: ride.bpm.count + 1)
        #expect(rideRows.map(\.bpm) == ride.bpm)
        #expect(rideRows.enumerated().allSatisfy { i, row in row.ts == rideStart + i * ride.everySec })
        let bed = SamplePerson.at(trace.lastNight.inBedFrom)
        // Include the evening lead-in, both sleep edges, the morning and the deliberate afternoon break.
        let source = trace.heartRate.readings.filter { $0.from >= "2026-12-21T21:00" }
        try #require(source.count == 4)
        let count = source.reduce(0) { $0 + $1.bpm.count }
        let rows = try await strap.hrSamples(deviceId: "my-whoop", from: session.startTs - 3 * 3_600,
                                              to: Int.max / 2, limit: count + 1)
        let minimum = try #require(rows.first { $0.bpm == 51 })
        #expect(minimum.ts - session.startTs == 263 * 60)
        try #require(rows.count == count)
        var index = 0
        for stretch in source {
            let start = session.startTs + Int(SamplePerson.at(stretch.from) - bed)
            let samples = rows[index..<(index + stretch.bpm.count)]
            #expect(samples.first?.ts == start)
            #expect(samples.map(\.bpm) == stretch.bpm)
            #expect(samples.enumerated().allSatisfy { offset, row in row.ts == start + offset * stretch.everySec })
            index += stretch.bpm.count
        }
        let first = source[0].bpm.count
        let after = first + source[1].bpm.count
        #expect(rows[first - 1].ts == session.startTs - 120)
        #expect(rows[first].ts == session.startTs - 60)
        #expect(rows[after - 1].ts == session.endTs)
        #expect(rows[after].ts == session.endTs + 60)
        let resumed = after + source[2].bpm.count
        #expect(rows[resumed].ts - rows[resumed - 1].ts == 78 * 60)
    }
}
