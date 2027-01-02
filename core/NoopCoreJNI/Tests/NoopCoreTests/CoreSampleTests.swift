import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore
import XCTest
@testable import NoopCore

/// Android's way to the sample person and to the dose rules that only iOS could reach: one filled journal, asked through the ops.
final class CoreSampleTests: XCTestCase {
    private static let nowSec: Int64 = 1_797_944_400  // Tue 22 December 2026, 21:00, in Perth

    func testTheSampleIsFilledOnceAndItsDosesAnswerThroughTheBridge() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_sample")
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer {
            ShadowSession.stop()
            try? FileManager.default.removeItem(at: dir)
        }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("whoop.sqlite").path, deviceId: "my-whoop"), 0)
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }
        let sample = try String(contentsOf: root.appendingPathComponent("spec/sample-person.json"), encoding: .utf8)
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": Self.nowSec, "nowMs": Self.nowSec * 1_000]
        func call(_ op: String, _ extra: [String: Any]) async throws -> [String: Any] {
            try await CoreV3TestSupport.call(op, base.merging(extra) { $1 })
        }

        let settings = try await call("core.seedSample", ["json": sample, "clock": "file"])
        XCTAssertNil(settings["error"], "\(settings)")
        XCTAssertEqual(settings["units"] as? String, "metric")
        // A journal that holds anything is somebody's own.
        let again = try await call("core.seedSample", ["json": sample, "clock": "file"])
        XCTAssertNotNil(again["error"])

        // The evening's dose is set for 21:30. At 21:00 it is coming up, and the answer says when to ask again.
        func counts(_ answer: [String: Any]) -> [Int?] { ["dueCount", "overdueCount", "comingUpCount"].map { answer[$0] as? Int } }
        let before = try await call("biohack.dueGroups", [:])
        XCTAssertEqual(counts(before), [0, 0, 1])
        let wake = try XCTUnwrap((before["wakeAtEpochSec"] as? NSNumber)?.int64Value)
        XCTAssertEqual(wake, Self.nowSec + 1_800)
        let atItsTime = try await call("biohack.dueGroups", ["nowEpochSec": wake])
        XCTAssertEqual(counts(atItsTime), [1, 0, 0])

        // The evening's dose comes with its vial and that vial's strength.
        let due = try await call("biohack.dueGroups", ["nowEpochSec": Self.nowSec + 2_400])
        let slot = try XCTUnwrap((due["slots"] as? [[String: Any]])?.first)
        let vial = try XCTUnwrap(slot["drawLot"] as? [String: Any])
        XCTAssertEqual(vial["label"] as? String, "Vial C")
        XCTAssertEqual(vial["concentrationMgPerMl"] as? Double, 5)
        XCTAssertNotNil((vial["dosesLeft"] as? [String: Any])?["count"])
        let key = try XCTUnwrap(slot["slotKey"] as? String)
        // Snoozed at 21:35, and asked at 21:40. The end stands beside the dose, which is still due.
        let tap: [String: Any] = ["slotKey": key, "tappedAtEpochSec": Self.nowSec + 2_100, "nowEpochSec": Self.nowSec + 2_400]
        let answer = try await call("biohack.snooze", tap)
        XCTAssertEqual(answer["isSnoozed"] as? Bool, true, "\(answer)")
        XCTAssertEqual((answer["untilEpochSec"] as? NSNumber)?.int64Value, Self.nowSec + 3_000)
        // What the phone kept itself, for the same dose and for one that nobody knows.
        let kept = try await call("biohack.takeOverSnoozes", ["nowEpochSec": Self.nowSec + 2_400, "snoozes": [key: Self.nowSec + 2_700, "dose-1": Self.nowSec + 2_700]])
        XCTAssertEqual(kept["kept"] as? Int, 1, "\(kept)")
        let snoozed = try await call("biohack.dueGroups", ["nowEpochSec": Self.nowSec + 2_400])
        let still = try XCTUnwrap((snoozed["slots"] as? [[String: Any]])?.first)
        XCTAssertEqual(still["slotKey"] as? String, key)
        XCTAssertEqual((still["snoozedUntilEpochSec"] as? NSNumber)?.int64Value, Self.nowSec + 3_000)
        // At 21:00 the dose is only coming up.
        let refused = try await call("biohack.snooze", ["slotKey": key, "tappedAtEpochSec": Self.nowSec, "nowEpochSec": Self.nowSec])
        XCTAssertEqual(refused["isSnoozed"] as? Bool, false)
        XCTAssertNil(refused["untilEpochSec"])

        // 1.5 mg and 0.1 mL from the vial with 1.75 mg left.
        func draft(_ value: Double, _ unit: String) throws -> [String: Any] {
            ["requestId": UUID().uuidString, "compoundId": "bpc_157", "compoundName": "BPC-157", "amount": ["known": ["value": value, "unit": unit]],
             "route": "SUBCUTANEOUS", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO", "site": ["notRecorded": [:]],
             "lot": ["confirmed": ["lotId": try XCTUnwrap(vial["lotId"] as? String), "source": "userPicked"]], "when": ["now": [:]], "note": "",
             "zoneId": "Australia/Perth"]
        }
        let weighed = try await call("biohack.stackShortfalls", ["drafts": [try draft(1.5, "mg"), try draft(0.1, "mL")]])
        let short = try XCTUnwrap(weighed["shortfalls"] as? [[String: Any]], "\(weighed)")
        XCTAssertEqual(short.compactMap { $0["index"] as? Int }, [1])
        XCTAssertEqual(short.first?["lotLabel"] as? String, "Vial C")

        let habit = try await call("biohack.doseHabit", ["compoundId": "bpc_157"])
        let usual = try XCTUnwrap(habit["usual"] as? [String: Any], "\(habit)")
        XCTAssertEqual(usual["amount"] as? Double, 250)
        XCTAssertEqual(habit["lastUnit"] as? String, usual["unit"] as? String)

        // L-Theanine has caffeine's colour, and its two doses are weeks old. It is drawn when the page is about it.
        func ids(_ answer: [String: Any], _ key: String) throws -> [String] {
            try XCTUnwrap(answer[key] as? [[String: Any]], "\(answer)").compactMap { $0["compoundId"] as? String }
        }
        let overlay = try await call("biohack.overlay", ["endDayIso": "2026-12-22", "windowDays": 30, "figureCompoundId": "l_theanine"])
        XCTAssertEqual(try ids(overlay, "overlays"), ["l_theanine", "semaglutide_sc", "ashwagandha", "rhodiola_rosea"])
        XCTAssertEqual(try ids(overlay, "notDrawn"), ["caffeine"])
        let asked = try await call("biohack.overlay", ["endDayIso": "2026-12-22", "windowDays": 30, "compoundIds": ["l_theanine", "caffeine"]])
        XCTAssertEqual(try ids(asked, "overlays"), ["l_theanine", "caffeine"])

        // The strap scored 85 of the 90 nights and was off for five. Six of them came after a dose of ashwagandha. The dose of this
        // morning has no night yet, and one taken before a night without the strap would be a gap.
        func nights(_ compound: String) async throws -> [[Int?]] {
            let page = try await call("biohack.doseDetail", ["compoundId": compound, "nightsBack": 90])
            XCTAssertEqual((page["analysis"] as? [String: Any])?["startDayIso"] as? String, "2026-09-24")
            let list = try XCTUnwrap(page["nights"] as? [[String: Any]], "\(page)")
            let counts = try XCTUnwrap(page["nightCounts"] as? [[String: Any]], "\(page)")
            // The page's list of nights says the same as its counts, on every call here.
            XCTAssertEqual(list.count, counts.isEmpty ? 0 : 90)
            return counts.map { count in
                let metric = count["metricKey"] as? String ?? "", said = ["with", "without", "gaps", "leftOut"].map { count[$0] as? Int }
                func valued(_ kind: String) -> Int {
                    list.filter { $0["kind"] as? String == kind && ($0["values"] as? [String: Any])?[metric] != nil }.count
                }
                let with = valued("with"), without = valued("without"), gaps = list.count - with - without
                let leftOut = list.filter { $0["kind"] as? String == "leftOut" }.count
                XCTAssertEqual(said, [with, without, gaps, leftOut])
                return said
            }
        }
        let ashwagandha = try await nights("ashwagandha"), caffeine = try await nights("caffeine")
        XCTAssertEqual(ashwagandha, [[6, 79, 5, 0], [6, 79, 5, 0], [6, 79, 5, 0]])
        XCTAssertEqual(caffeine, [[8, 77, 5, 0], [8, 77, 5, 0], [8, 77, 5, 0]])

        // Which nights those are, with what the strap said of each, so that a page picks none.
        func days(_ page: [String: Any], _ kind: String) -> [String] {
            (page["nights"] as? [[String: Any]] ?? []).filter { $0["kind"] as? String == kind }.compactMap { $0["dayIso"] as? String }
        }
        func values(_ page: [String: Any], _ day: String) -> [String: Double]? {
            (page["nights"] as? [[String: Any]])?.first { $0["dayIso"] as? String == day }?["values"] as? [String: Double]
        }
        let well = try await call("biohack.doseDetail", ["compoundId": "ashwagandha", "nightsBack": 90])
        XCTAssertEqual(days(well, "with"), ["2026-11-21", "2026-11-28", "2026-12-05", "2026-12-12", "2026-12-18", "2026-12-20"])
        XCTAssertEqual(days(well, "gap"), ["2026-10-13", "2026-10-14", "2026-10-15", "2026-11-29", "2026-12-06"])
        XCTAssertEqual(values(well, "2026-12-18"), ["HRV": 71, "RHR": 55, "DEEP_SLEEP": 69])

        // Sick on the 18th, a night after ashwagandha. In Rest mode on the 6th, when the strap was off, and the 7th. All three
        // are gaps now and are named as such, one of them was a gap already, and each door asks for them by itself.
        let reader = try XCTUnwrap(ShadowSession.reader), strap = reader.store
        let owner = try XCTUnwrap(SleepOverrideDevice(reader.activeDeviceId)), restKey = owner.prefix(.restMode) + "2026-12-06"
        try strap.setThrowing(restKey, value: CoreRead.json(
            SleepOverrideDevice.RestWindow(deviceToken: owner.token, startDay: "2026-12-06", endDay: "2026-12-07")))
        _ = try await strap.upsertJournal([JournalEntry(day: "2026-12-18", question: "Feeling sick?", answeredYes: true, notes: nil)],
                                          deviceId: JournalRead.nativeSource)
        let left = try await nights("ashwagandha")
        XCTAssertEqual(left, [[5, 78, 7, 3], [5, 78, 7, 3], [5, 78, 7, 3]])
        // The night of the 18th came after a dose and has its numbers in the strap's store. The list says why it is on no side.
        let sick = try await call("biohack.doseDetail", ["compoundId": "ashwagandha", "nightsBack": 90])
        XCTAssertEqual(days(sick, "with"), ["2026-11-21", "2026-11-28", "2026-12-05", "2026-12-12", "2026-12-20"])
        XCTAssertEqual(days(sick, "leftOut"), ["2026-12-06", "2026-12-07", "2026-12-18"])
        XCTAssertEqual(days(sick, "gap"), ["2026-10-13", "2026-10-14", "2026-10-15", "2026-11-29"])
        XCTAssertEqual(values(sick, "2026-12-18"), [:])
        XCTAssertEqual([well, sick].map { $0["similarDaysLeftOut"] as? Int }, [0, 1])

        // The nights of 5, 10, 14 and 18 December answer a dose, and the last of them is the sick one.
        let first = try XCTUnwrap(PkLocalDate(iso: "2026-12-01"))
        let doseNights: [String: Any] = [
            "compoundId": "caffeine", "startDayIso": "2026-12-01", "dayCount": 20, "zone": CoreV3TestSupport.utcZone,
            "doseEpochsSec": [3, 8, 12, 16].map { first.plusDays($0).atStartOfDay(.utc) + 21 * 3_600 },
            "days": (0..<20).map { ["dayIso": first.plusDays(Int64($0)).description, "hrvMs": 50] as [String: Any] },
        ]
        func split(_ answer: [String: Any]) -> [[Int]?] {
            let split = answer["split"] as? [String: Any]
            return ["exposed", "unexposed", "leftOut"].map { split?[$0] as? [Int] }
        }
        let paired = try await CoreV3TestSupport.call("goose.doseNights", doseNights)
        XCTAssertEqual(split(paired), [[4, 9, 13], [0, 1, 2, 3, 7, 8, 11, 12, 15, 16, 19], [5, 6, 17]])
        XCTAssertEqual((paired["aligned"] as? [String: Any])?["eventCount"] as? Int, 3)
        XCTAssertEqual((paired["aligned"] as? [String: Any])?["leftOut"] as? Int, 3)
        XCTAssertNil(paired["daysNotLoaded"])

        // The Trends list: deep sleep of two weeks to the 20th, with 200 minutes on the three days left out. The key is there only for
        // a caller that sent such a measurement, because Android refuses one it does not know.
        func trends(_ field: String) async throws -> [String: Any] {
            let days = (0..<20).map { [
                "dayIso": first.plusDays(Int64($0)).description, field: [5, 6, 17].contains($0) ? 200 : $0 < 13 ? 60 : 66,
            ] as [String: Any] }
            return try await CoreV3TestSupport.call("goose.trends", [
                "zone": CoreV3TestSupport.utcZone, "endDayIso": "2026-12-20", "days": days,
            ])
        }
        let deep = try await trends("deepMinutes"), sleep = try await trends("sleepMinutes")
        let measures = try XCTUnwrap(deep["measures"] as? [[String: Any]], "\(deep)")
        XCTAssertEqual(measures.map { $0["metric"] as? String }, ["DEEP_SLEEP"])
        XCTAssertEqual(measures.map { $0["delta"] as? Double }, [6])
        XCTAssertEqual(measures.map { $0["last7Count"] as? Int }, [6])
        XCTAssertEqual(deep["daysLeftOut"] as? [String], ["2026-12-06", "2026-12-07", "2026-12-18"])
        XCTAssertNotNil(sleep["summaries"])
        XCTAssertNil(sleep["measures"])

        // The record of Rest mode is damaged. There is no number then, on any door, and each says why.
        try strap.setThrowing(restKey, value: "{")
        let unread = try await nights("ashwagandha")
        XCTAssertEqual(unread, [])
        let page = try await call("biohack.doseDetail", ["compoundId": "ashwagandha", "nightsBack": 90])
        XCTAssertEqual(page["daysNotLoaded"] as? Bool, true)
        let unpaired = try await CoreV3TestSupport.call("goose.doseNights", doseNights)
        XCTAssertEqual(split(unpaired), [[], [], nil])
        XCTAssertEqual((unpaired["aligned"] as? [String: Any])?["isAbstained"] as? Bool, true)
        XCTAssertEqual((unpaired["aligned"] as? [String: Any])?["leftOut"] is NSNull, true)
        XCTAssertEqual(unpaired["daysNotLoaded"] as? Bool, true)
        let core = try await CoreV3TestSupport.call("goose.doseDetailCore", [
            "compoundId": "caffeine", "startDayIso": "2026-12-01", "doseTaken": [true, false, true, false],
            "outcomes": [["key": "hrv", "polarity": "HIGHER_IS_FAVORABLE", "values": [80, 50, 80, 50]]],
        ])
        XCTAssertEqual((core["tabs"] as? [Any])?.count, 0)
        XCTAssertEqual(core["daysNotLoaded"] as? Bool, true)

        func curve(_ id: String, slot: Int, _ samples: [Float]) -> [String: Any] {
            ["compoundId": id, "slot": slot, "samples": Float32Base64.encode(samples)]
        }
        let held: [String: Any] = [
            "curves": [curve("caffeine", slot: 0, [0.2, 0.4]), curve("l_theanine", slot: 4, [1, 0.8])],
            "windowStartEpochSec": 0, "windowEndEpochSec": 100, "momentEpochSec": 50,
        ]
        let choice = try await CoreV3TestSupport.call("biohack.levelChoice", held)
        XCTAssertEqual(try ids(choice, "drawn"), ["l_theanine"])
        XCTAssertEqual(try ids(choice, "notDrawn"), ["caffeine"])
        let refusedChoice = try await CoreV3TestSupport.call("biohack.levelChoice", held.merging(["windowEndEpochSec": 0]) { $1 })
        XCTAssertNotNil(refusedChoice["error"])

        let routes = try await CoreV3TestSupport.call("goose.injectedRoutes", [:])
        XCTAssertEqual(Set(try XCTUnwrap(routes["routes"] as? [String])), ["SUBCUTANEOUS", "INTRAMUSCULAR"])

        // The line stands before a name is typed, and it is `NewCompound`'s own.
        let new: [String: Any] = ["requestId": "r", "name": "", "unit": "MG", "route": "ORAL", "halfLifeHours": 6.0]
        let assumed = try await CoreV3TestSupport.call("goose.newCompoundAssumes", new)
        XCTAssertEqual(assumed["assumes"] as? String, NewCompound(requestId: "r", name: "", unit: .mg, route: .oral, halfLifeHours: 6).assumes)
        XCTAssertNotNil(assumed["assumes"])
        let whole = try await CoreV3TestSupport.call("goose.newCompoundAssumes", new.merging(["timeToPeakHours": 2.0, "bioavailability": 1.0]) { $1 })
        XCTAssertTrue(whole.isEmpty)
        await CoreV3TestSupport.release(dbPath: dbPath)
    }

    private struct Area5Contract: Decodable, Equatable {
        struct Expected: Decodable, Equatable {
            struct Area5: Decodable, Equatable {
                struct DaytimeStressExpected: Decodable, Equatable {
                    struct MinutesExpected: Decodable, Equatable {
                        let low: Int
                        let medium: Int
                        let high: Int
                        let total: Int
                    }
                    let hoursScored: Int
                    let dayMean: Double
                    let minutes: MinutesExpected
                    let activityMaskedHours: Int
                    let sustainedHigh: Bool
                }
                struct RrHourExpected: Decodable, Equatable {
                    let nInput: Int
                    let nClean: Int
                    let durationMs: Int
                    let meanNN: Double
                    let rmssd: Double
                    let pnn50: Double
                }
                struct EcgStripExpected: Decodable, Equatable {
                    let recordings: Int
                    let samples: Int
                    let beatsDetected: Int
                    let irregularBeats: Int
                    let meanHeartRate: Double
                    let minHeartRate: Double
                    let maxHeartRate: Double
                    let rmssdMs: Double
                    let sdnnMs: Double
                    let pnn50: Double
                    let beatsAveraged: Int
                }
                struct BloodDrawsExpected: Decodable, Equatable {
                    let draws: Int
                    let latestValue: Double
                    let previousValue: Double
                    let absoluteDelta: Double
                    let percentDelta: Double
                    let latestBand: String
                }
                struct HealthspanExpected: Decodable, Equatable {
                    let componentsUsed: Int
                    let chronologicalAge: Double
                    let healthspanAge: Double
                    let deltaYears: Double
                    let paceOfAging: Double
                }

                let daytimeStress: DaytimeStressExpected
                let rrHour: RrHourExpected
                let ecgStrip: EcgStripExpected
                let bloodDraws: BloodDrawsExpected
                let healthspanInputs: HealthspanExpected
            }

            let area5: Area5
        }

        let expected: Expected
    }

    func testSampleRefusesUnknownHostStateTravelAndUnregisteredSourcesWithoutChangingEitherStore() async throws {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }
        let json = try String(contentsOf: root.appendingPathComponent("spec/sample-person.json"), encoding: .utf8)
        let strap = try await WhoopStore.inMemory()
        let journal = try SqliteBiohackStore(path: nil, zone: .utc, clock: { Self.nowSec })
        let now = Int(Self.nowSec)
        try await ZoneHistory.note(.phone(at: now), seenAt: now, in: strap)
        let bootstrap = try XCTUnwrap(try strap.getThrowing(ZoneHistory.key))

        func assertRefused(_ variant: SampleVariant) async throws {
            let before = strap.coreHostStateAll()
            do {
                _ = try await GooseSamplePerson.seed(json: json, journal: journal, strap: strap, clock: .file, variant: variant)
                XCTFail("A used or unrecognised store must be refused")
            } catch let error as GooseSampleError {
                XCTAssertEqual(error.description, "a store that is not empty")
            }
            XCTAssertEqual(strap.coreHostStateAll(), before)
            let revision = try await journal.journalRevision()
            let counts = try await strap.daoStorageCounts()
            XCTAssertEqual(revision, 0)
            XCTAssertEqual(counts.hr + counts.rr, 0)
        }

        try strap.setThrowing("unrelated", value: "preserve")
        try await assertRefused(.base)
        _ = try strap.deleteThrowing("unrelated")
        try strap.setThrowing(ZoneHistory.key, value: "malformed")
        try await assertRefused(.area5)
        try strap.setThrowing(ZoneHistory.key, value: #"{"unknown":1,"# + String(bootstrap.dropFirst()))
        try await assertRefused(.base)
        try strap.setThrowing(ZoneHistory.key, value: bootstrap)
        try await ZoneHistory.note(ZoneRules(offset: 3_600), seenAt: now + 1, in: strap)
        let journey = try await ZoneHistory.read(strap)
        XCTAssertEqual(journey?.stays.count, 2)
        try await assertRefused(.area5)

        try strap.setThrowing(ZoneHistory.key, value: bootstrap)
        _ = try await strap.upsertJournal(
            [JournalEntry(day: "2026-12-20", question: "Keep", answeredYes: true, notes: nil)], deviceId: "other-source")
        try await assertRefused(.base)
        let answers = try await strap.journalEntries(deviceId: "other-source", from: "2026-12-20", to: "2026-12-20")
        XCTAssertEqual(answers.map(\.question), ["Keep"])
    }

    func testFailedSampleRollsBackRecordingsAndMarkersButKeepsBootstrap() async throws {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }
        let data = try Data(contentsOf: root.appendingPathComponent("spec/sample-person.json"))
        var file = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        var food = try XCTUnwrap(file["food"] as? [String: Any])
        var meals = try XCTUnwrap(food["meals"] as? [[String: Any]])
        // The real meal store rejects this after the recordings and both Area 5 markers are written.
        meals[0]["kcal"] = -1
        food["meals"] = meals
        file["food"] = food
        let json = String(decoding: try JSONSerialization.data(withJSONObject: file), as: UTF8.self)
        let strap = try await WhoopStore.inMemory()
        let journal = try SqliteBiohackStore(path: nil, zone: .utc, clock: { Self.nowSec })
        let registry = strap.deviceRegistry
        let devices = try registry.all()
        let now = Int(Self.nowSec)
        try await ZoneHistory.note(.phone(at: now), seenAt: now, in: strap)
        let bootstrap = try XCTUnwrap(try strap.getThrowing(ZoneHistory.key))
        do {
            _ = try await GooseSamplePerson.seed(json: json, journal: journal, strap: strap, clock: .file, variant: .area5)
            XCTFail("The invalid meal must fail after writing the strap")
        } catch let error as GooseSampleError {
            XCTAssertEqual(error.description, "the meals were refused")
        }
        XCTAssertEqual(strap.coreHostStateAll(), [ZoneHistory.key: bootstrap])
        XCTAssertEqual(try registry.all(), devices)
        let counts = try await strap.daoStorageCounts()
        let ecgs = try await strap.ecgReadings()
        let metrics = try await strap.dailyMetrics(deviceId: "my-whoop", from: "0000-01-01", to: "9999-12-31")
        let entries = try await strap.foodLogEntries(from: "0000-01-01", to: "9999-12-31")
        let revision = try await journal.journalRevision()
        XCTAssertEqual(counts.hr + counts.rr, 0)
        XCTAssertTrue(ecgs.isEmpty && metrics.isEmpty && entries.isEmpty)
        XCTAssertEqual(revision, 0)
    }

    func testArea5SampleVariantMatchesExpectedOutputsAndRejectsMalformedSeedsBeforeWrites() async throws {
        var noopRoot = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { noopRoot.deleteLastPathComponent() }
        let repoRoot = noopRoot.deletingLastPathComponent()
        let specURL = noopRoot.appendingPathComponent("spec/sample-person.json")
        let refURL = repoRoot.appendingPathComponent(".claude/skills/goose-ui/references/sample-person.json")
        let specText = try String(contentsOf: specURL, encoding: .utf8)
        let refText = try String(contentsOf: refURL, encoding: .utf8)

        let specContract = try JSONDecoder().decode(Area5Contract.self, from: Data(specText.utf8))
        let refContract = try JSONDecoder().decode(Area5Contract.self, from: Data(refText.utf8))
        let expected = specContract.expected.area5
        XCTAssertEqual(specContract, refContract, "Both sample-person.json copies must agree on expected.area5")

        let specDict = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(specText.utf8)) as? [String: Any])
        let refDict = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(refText.utf8)) as? [String: Any])
        for key in ["daytimeStress", "rrHour", "ecgStrip", "bloodDraws", "healthspanInputs"] {
            let lhs = try JSONSerialization.data(withJSONObject: XCTUnwrap(specDict[key]), options: [.sortedKeys])
            let rhs = try JSONSerialization.data(withJSONObject: XCTUnwrap(refDict[key]), options: [.sortedKeys])
            XCTAssertEqual(lhs, rhs, "Area 5 input field \(key) drifted between spec and reference copies")
        }
        // Unrelated scenario differences between the two copies must remain preserved.
        let specScenarios = try XCTUnwrap(specDict["scenarios"] as? [String: Any])
        let refScenarios = try XCTUnwrap(refDict["scenarios"] as? [String: Any])
        XCTAssertNil(specScenarios["strapNotTold"])
        XCTAssertNotNil(refScenarios["strapNotTold"])

        // 1. Negative preflight controls: unknown variant, draw past asOf, and partial Area 5 payload fail before writes.
        do {
            let badDir = try CoreV3TestSupport.makeScratchDir("core_sample_preflight")
            let badDbPath = badDir.appendingPathComponent("goose_biohack.sqlite").path
            defer {
                ShadowSession.stop()
                try? FileManager.default.removeItem(at: badDir)
            }
            XCTAssertEqual(ShadowSession.start(path: badDir.appendingPathComponent("whoop.sqlite").path, deviceId: "my-whoop"), 0)
            let baseArgs: [String: Any] = [
                "dbPath": badDbPath,
                "zone": CoreV3TestSupport.perthZone,
                "nowEpochSec": Self.nowSec,
                "clock": "file",
            ]

            let unknown = try await CoreV3TestSupport.call(
                "core.seedSample",
                baseArgs.merging(["json": specText, "variant": "unknown_variant"]) { $1 }
            )
            XCTAssertNotNil(unknown["error"], "Unknown variant must fail closed")
            XCTAssertFalse(FileManager.default.fileExists(atPath: badDbPath), "Unknown variant must not open journal DB")

            for rejectedVariant in ["", " ", " base ", "BASE", "Area5"] {
                let badWire = try await CoreV3TestSupport.call(
                    "core.seedSample",
                    baseArgs.merging(["json": specText, "variant": rejectedVariant]) { $1 }
                )
                XCTAssertNotNil(badWire["error"], "Variant '\(rejectedVariant)' must fail closed before store open")
                XCTAssertFalse(FileManager.default.fileExists(atPath: badDbPath), "Rejected variant '\(rejectedVariant)' must not open journal DB")
            }

            let pastAsOfJson = specText.replacingOccurrences(of: "2026-12-18T08:00", with: "2026-12-22T21:30")
            let futureDraw = try await CoreV3TestSupport.call(
                "core.seedSample",
                baseArgs.merging(["json": pastAsOfJson, "variant": "area5"]) { $1 }
            )
            XCTAssertNotNil(futureDraw["error"], "Blood draw past asOf must be rejected before writing")

            var partialObj = specDict
            partialObj.removeValue(forKey: "ecgStrip")
            let partialJson = String(decoding: try JSONSerialization.data(withJSONObject: partialObj), as: UTF8.self)
            let partialSeed = try await CoreV3TestSupport.call(
                "core.seedSample",
                baseArgs.merging(["json": partialJson, "variant": "area5"]) { $1 }
            )
            XCTAssertNotNil(partialSeed["error"], "Partial Area 5 fields must be rejected before writing")

            let strap = try XCTUnwrap(ShadowSession.reader?.store)
            let metrics = try await strap.dailyMetrics(deviceId: "my-whoop", from: "0000-01-01", to: "9999-12-31")
            let ecgs = try await strap.ecgReadings()
            XCTAssertTrue(metrics.isEmpty && ecgs.isEmpty, "Failed preflight seeds must leave strap store empty")
            let checkJournal = try CoreBiohack.openStore(dbPath: badDbPath, zone: .utc, nowEpochSec: Self.nowSec)
            let doses = try await checkJournal.listAllDoses()
            let panels = try await checkJournal.listBiomarkerPanels()
            CoreBiohack.closeBeforeAnswering(checkJournal)
            XCTAssertTrue(doses.isEmpty && panels.isEmpty, "Failed preflight seeds must leave journal store empty")
            await CoreV3TestSupport.release(dbPath: badDbPath)
        }

        // 1b. Non-empty isolation guards: refuse a journal holding only a trial or a strap holding only a journal answer without wiping either.
        do {
            let trialDir = try CoreV3TestSupport.makeScratchDir("core_sample_trial_only")
            let trialDbPath = trialDir.appendingPathComponent("goose_biohack.sqlite").path
            defer { try? FileManager.default.removeItem(at: trialDir) }
            let trialStore = try SqliteBiohackStore(path: trialDbPath, zone: .utc, clock: { Self.nowSec })
            let existingTrial = try Nof1ProtocolEngine.createFrozenTrial(
                trialId: "T-existing",
                hypothesisId: "H-existing",
                hypothesisStatement: "Existing user trial",
                competingHypothesis: "H0",
                compound: "caffeine",
                doseMg: 100,
                timingRule: "Daily",
                primaryMetric: .hrvMs,
                expectedDirection: .increase,
                baselineDaysRequired: 3,
                activeDaysRequired: 3,
                washoutDays: 2,
                frozenAtEpochSec: Self.nowSec
            )
            try await trialStore.saveTrial(existingTrial)
            let freshStrap = try await WhoopStore(
                path: trialDir.appendingPathComponent("whoop.sqlite").path,
                clockNowMs: { Self.nowSec * 1_000 }
            )
            defer {
                try? trialStore.closeAllConnections()
                try? freshStrap.close()
            }
            do {
                _ = try await GooseSamplePerson.seed(
                    json: specText,
                    journal: trialStore,
                    strap: freshStrap,
                    clock: .file,
                    variant: .area5
                )
                XCTFail("Seed must refuse a journal that already holds a trial")
            } catch {
                let remainingTrials = try await trialStore.listTrials()
                XCTAssertEqual(remainingTrials.map { $0.protocolSpec.trialId }, ["T-existing"])
                let strapMetrics = try await freshStrap.dailyMetrics(deviceId: "my-whoop", from: "0000-01-01", to: "9999-12-31")
                XCTAssertTrue(strapMetrics.isEmpty)
            }

            let answerDir = try CoreV3TestSupport.makeScratchDir("core_sample_answer_only")
            defer { try? FileManager.default.removeItem(at: answerDir) }
            let freshJournal = try SqliteBiohackStore(
                path: answerDir.appendingPathComponent("goose_biohack.sqlite").path,
                zone: .utc,
                clock: { Self.nowSec }
            )
            let answeredStrap = try await WhoopStore(
                path: answerDir.appendingPathComponent("whoop.sqlite").path,
                clockNowMs: { Self.nowSec * 1_000 }
            )
            defer {
                try? freshJournal.closeAllConnections()
                try? answeredStrap.close()
            }
            _ = try await answeredStrap.upsertJournal(
                [JournalEntry(day: "2026-12-20", question: "Own answer", answeredYes: true, notes: nil)],
                deviceId: "noop-journal"
            )
            do {
                _ = try await GooseSamplePerson.seed(
                    json: specText,
                    journal: freshJournal,
                    strap: answeredStrap,
                    clock: .file,
                    variant: .area5
                )
                XCTFail("Seed must refuse a strap store that already holds a journal answer")
            } catch {
                let remainingAnswers = try await answeredStrap.journalEntries(
                    deviceId: "noop-journal",
                    from: "0000-01-01",
                    to: "9999-12-31"
                )
                XCTAssertEqual(remainingAnswers.map(\.question), ["Own answer"])
                let journalDoses = try await freshJournal.listAllDoses()
                XCTAssertTrue(journalDoses.isEmpty)
            }
        }

        // 2. Default / absent variant keeps .base behavior (sparse HR with no-wear gap, zero Area 5 records).
        let rrStart = Self.nowSec - 13 * 3_600 // 2026-12-22T08:00+08:00
        do {
            let baseDir = try CoreV3TestSupport.makeScratchDir("core_sample_base_default")
            let baseDbPath = baseDir.appendingPathComponent("goose_biohack.sqlite").path
            defer {
                ShadowSession.stop()
                try? FileManager.default.removeItem(at: baseDir)
            }
            HostTimeZone.configure(tzId: "Australia/Perth", tzOffsetSec: 28_800)
            defer { HostTimeZone.reset() }
            XCTAssertEqual(ShadowSession.start(path: baseDir.appendingPathComponent("whoop.sqlite").path, deviceId: "my-whoop"), 0)
            let initial = try XCTUnwrap(ShadowSession.reader?.store)
            let bootstrap = try XCTUnwrap(try initial.getThrowing(ZoneHistory.key))
            let seeded = try await CoreV3TestSupport.call("core.seedSample", [
                "dbPath": baseDbPath,
                "zone": CoreV3TestSupport.perthZone,
                "nowEpochSec": Self.nowSec,
                "clock": "file",
                "json": specText,
            ])
            XCTAssertNil(seeded["error"], "\(seeded)")
            let reader = try XCTUnwrap(ShadowSession.reader)
            let strap = reader.store
            XCTAssertEqual(try strap.getThrowing(ZoneHistory.key), bootstrap)
            XCTAssertEqual(GooseSamplePerson.sampleVariant(in: strap), .base)
            XCTAssertEqual(GooseSamplePerson.readPersistedVariant(from: strap), .base)
            XCTAssertNil(GooseSamplePerson.sampleHealthspanSource(from: strap))
            let ecgRows = try await strap.ecgReadings()
            XCTAssertTrue(ecgRows.isEmpty)
            let rrRead = await reader.rrWithProvenance(from: Int(rrStart), to: Int(rrStart + 3_600))
            XCTAssertTrue(rrRead.intervals.isEmpty)
            let gapFrom = Self.nowSec - 6 * 3_600 - 45 * 60 // 14:15
            let gapTo = Self.nowSec - 5 * 3_600 - 35 * 60   // 15:25
            let gapHr = try await reader.hrSamplesChecked(from: Int(gapFrom), to: Int(gapTo), limit: 1_000)
            XCTAssertTrue(gapHr.isEmpty, "Base variant must preserve the 14:12..15:30 no-wear HR gap")
            let journal = try CoreBiohack.openStore(dbPath: baseDbPath, zone: .utc, nowEpochSec: Self.nowSec)
            let panels = try await journal.listBiomarkerPanels()
            CoreBiohack.closeBeforeAnswering(journal)
            XCTAssertTrue(panels.isEmpty)
            await CoreV3TestSupport.release(dbPath: baseDbPath)
        }

        // 3. Explicit area5 variant: compare all five independent domain-engine readbacks to expected.area5.
        let dir = try CoreV3TestSupport.makeScratchDir("core_sample_area5")
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        HostTimeZone.configure(tzId: "Australia/Perth", tzOffsetSec: 28_800)
        defer {
            HostTimeZone.reset()
            ShadowSession.stop()
            try? FileManager.default.removeItem(at: dir)
        }
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("whoop.sqlite").path, deviceId: "my-whoop"), 0)
        let initial = try XCTUnwrap(ShadowSession.reader?.store)
        let bootstrap = try XCTUnwrap(try initial.getThrowing(ZoneHistory.key))
        let settings = try await CoreV3TestSupport.call("core.seedSample", [
            "dbPath": dbPath,
            "zone": CoreV3TestSupport.perthZone,
            "nowEpochSec": Self.nowSec,
            "clock": "file",
            "json": specText,
            "variant": "area5",
        ])
        XCTAssertNil(settings["error"], "\(settings)")

        let reader = try XCTUnwrap(ShadowSession.reader)
        let strap = reader.store
        XCTAssertEqual(try strap.getThrowing(ZoneHistory.key), bootstrap)
        XCTAssertEqual(GooseSamplePerson.sampleVariant(in: strap), .area5)
        XCTAssertEqual(GooseSamplePerson.readPersistedVariant(from: strap), .area5)
        try CoreAnalysis.saveBodyDetailsChecked(
            BodyDetails(weightKg: 60, heightCm: 175, ageYears: 30, sex: "female", maxHeartRate: 190),
            to: strap
        )

        // (a) Daytime stress: CoreStress.day(personalBaseline: false) / DaytimeStress.analyze
        let stress = await CoreStress.day(
            reader: reader,
            personalBaseline: false,
            day: "2026-12-22",
            now: Date(timeIntervalSince1970: TimeInterval(Self.nowSec))
        )
        XCTAssertNil(stress.error)
        XCTAssertEqual(stress.hoursScored, expected.daytimeStress.hoursScored)
        let stressMean = try XCTUnwrap(stress.dayMean)
        XCTAssertEqual(stressMean, expected.daytimeStress.dayMean, accuracy: 1e-6)

        // Ask the real dispatcher twice with the same store. A wall-clock default cannot satisfy both.
        let zone = try XCTUnwrap(TimeZone(identifier: "Australia/Perth"))
        let instant = Date(timeIntervalSince1970: TimeInterval(Self.nowSec))
        let pinned = GooseClock.fixed(instant: instant, zone: zone, source: .fixed, sessionRevision: 101, mode: .sample)
        try await ShadowSession.withClock(pinned) {
            // Omitting day also exercises the session's logical day default.
            let answer = try await CoreV3TestSupport.call("stress.day", ["personal": false])
            XCTAssertNil(answer["error"])
            XCTAssertEqual(try XCTUnwrap(answer["dayMean"] as? Double), stressMean, accuracy: 1e-6)
            XCTAssertEqual(answer["usesPersonalBaseline"] as? Bool, false)
            let age = try await CoreV3TestSupport.call("ageless.snapshot", [
                "age": 30, "sex": "female", "sample": true, "day": "2026-12-22",
            ])
            XCTAssertNil(age["error"])
            XCTAssertEqual(age["today"] as? String, "2026-12-22")
            let example = try XCTUnwrap(age["sampleEstimate"] as? [String: Any])
            XCTAssertEqual(example["day"] as? String, "2026-12-22")
            XCTAssertEqual(try XCTUnwrap(example["age"] as? Double), expected.healthspanInputs.healthspanAge, accuracy: 1e-6)
            XCTAssertEqual(try XCTUnwrap(example["pace"] as? Double), expected.healthspanInputs.paceOfAging, accuracy: 1e-6)
            let ordinary = try await CoreV3TestSupport.call("ageless.snapshot", [
                "age": 30, "sex": "female", "day": "2026-12-22",
            ])
            XCTAssertEqual(ordinary["today"] as? String, "2026-12-22")
            XCTAssertNil(ordinary["sampleEstimate"])
        }
        let earlier = GooseClock.fixed(instant: instant.addingTimeInterval(-86_400), zone: zone,
                                       source: .fixed, sessionRevision: 102, mode: .sample)
        try await ShadowSession.withClock(earlier) {
            let future = try await CoreV3TestSupport.call("stress.day", ["personal": false, "day": "2026-12-22"])
            XCTAssertNil(future["error"])
            XCTAssertNil(future["dayMean"])
            XCTAssertNil(future["minutes"])
            XCTAssertEqual(future["missingReason"] as? String, "not_yet")
            let age = try await CoreV3TestSupport.call("ageless.snapshot", [
                "age": 30, "sex": "female", "sample": true, "day": "2026-12-21",
            ])
            XCTAssertNil(age["error"])
            XCTAssertEqual(age["today"] as? String, "2026-12-21")
            XCTAssertNil(age["sampleEstimate"])
        }

        let minutes = try XCTUnwrap(stress.minutes)
        XCTAssertEqual(minutes.low, expected.daytimeStress.minutes.low)
        XCTAssertEqual(minutes.medium, expected.daytimeStress.minutes.medium)
        XCTAssertEqual(minutes.high, expected.daytimeStress.minutes.high)
        XCTAssertEqual(minutes.total, expected.daytimeStress.minutes.total)
        XCTAssertEqual(stress.activityMaskedHours, expected.daytimeStress.activityMaskedHours)
        XCTAssertEqual(stress.sustainedHigh, expected.daytimeStress.sustainedHigh)
        for gapHour in [14, 15] {
            let bucket = try XCTUnwrap(stress.hours.first { $0.hour == gapHour })
            XCTAssertNil(bucket.level)
        }
        let maskedBucket = try XCTUnwrap(stress.hours.first { $0.hour == 19 })
        XCTAssertTrue(maskedBucket.masked)
        XCTAssertNil(maskedBucket.level)

        // (b) R-R hour: StoreReader.rrWithProvenance -> HRVAnalyzer.analyze(rawRR:) + CoreGoose shortcut guard
        let rrRead = await reader.rrWithProvenance(from: Int(rrStart), to: Int(rrStart + 3_600))
        XCTAssertFalse(rrRead.truncated)
        XCTAssertEqual(rrRead.intervals.count, expected.rrHour.nInput)
        XCTAssertEqual(rrRead.intervals.first?.ts, Int(rrStart))
        XCTAssertEqual(rrRead.intervals.last?.ts, Int(rrStart + 3_599))
        XCTAssertEqual(rrRead.intervals.first?.rrMs, 1_010)
        XCTAssertEqual(rrRead.intervals.last?.rrMs, 990)
        let totalDurationMs = rrRead.intervals.reduce(0) { $0 + $1.rrMs }
        XCTAssertEqual(totalDurationMs, expected.rrHour.durationMs)
        let hrv = HRVAnalyzer.analyze(rawRR: rrRead.intervals.map { Double($0.rrMs) })
        XCTAssertEqual(hrv.nInput, expected.rrHour.nInput)
        XCTAssertEqual(hrv.nClean, expected.rrHour.nClean)
        XCTAssertEqual(try XCTUnwrap(hrv.meanNN), expected.rrHour.meanNN, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(hrv.rmssd), expected.rrHour.rmssd, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(hrv.pnn50), expected.rrHour.pnn50, accuracy: 1e-6)

        // CoreGoose must not synthesize buildDemoPair or invent a comparison night while a seeded sample store is open.
        let microOut = try await CoreV3TestSupport.call("goose.spacetimeMicro", [
            "demo": true,
            "windowStartSec": rrStart,
        ])
        let microPrimary = try XCTUnwrap(microOut["primary"] as? [String: Any])
        XCTAssertEqual(microPrimary["isDemo"] as? Bool, false)
        XCTAssertTrue(microOut["compare"] == nil || microOut["compare"] is NSNull)

        // (c) ECG strip: WhoopStore.ecgReadings / ecgReadingPackets -> CoreEcg.flatten + CoreEcg.analysis
        let ecgReadings = try await strap.ecgReadings()
        XCTAssertEqual(ecgReadings.count, expected.ecgStrip.recordings)
        let stripRow = ecgReadings[0]
        XCTAssertEqual(stripRow.id, "sample-ecg-01")
        XCTAssertEqual(stripRow.category, "unclassified")
        XCTAssertEqual(stripRow.status, "completed")
        let ecgPackets = try await strap.ecgReadingPackets(id: stripRow.id)
        let flatSamples = CoreEcg.flatten(ecgPackets)
        XCTAssertEqual(flatSamples.count, expected.ecgStrip.samples)
        XCTAssertTrue(flatSamples.allSatisfy { $0 != nil })
        let ecgAnalysis = try XCTUnwrap(CoreEcg.analysis(flatSamples))
        XCTAssertEqual(ecgAnalysis.beatsDetected, expected.ecgStrip.beatsDetected)
        XCTAssertEqual(ecgAnalysis.irregularBeats, expected.ecgStrip.irregularBeats)
        XCTAssertEqual(ecgAnalysis.meanHeartRate, expected.ecgStrip.meanHeartRate, accuracy: 1e-6)
        XCTAssertEqual(ecgAnalysis.minHeartRate, expected.ecgStrip.minHeartRate, accuracy: 1e-6)
        XCTAssertEqual(ecgAnalysis.maxHeartRate, expected.ecgStrip.maxHeartRate, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(ecgAnalysis.rmssdMs), expected.ecgStrip.rmssdMs, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(ecgAnalysis.sdnnMs), expected.ecgStrip.sdnnMs, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(ecgAnalysis.pnn50), expected.ecgStrip.pnn50, accuracy: 1e-6)
        XCTAssertEqual(ecgAnalysis.beatsAveraged, expected.ecgStrip.beatsAveraged)

        // (d) Blood draws: sample journal BiomarkerPanel rows -> BiomarkerVault.computeLongitudinalDeltas
        let perthZone = PkZone.timeZone(try XCTUnwrap(TimeZone(identifier: "Australia/Perth")))
        let sampleJournal = try CoreBiohack.openStore(dbPath: dbPath, zone: perthZone, nowEpochSec: Self.nowSec)
        let panels = try await sampleJournal.listBiomarkerPanels()
        CoreBiohack.closeBeforeAnswering(sampleJournal)
        XCTAssertEqual(panels.count, expected.bloodDraws.draws)
        XCTAssertEqual(panels.map(\.date), ["2026-09-25", "2026-10-23", "2026-11-20", "2026-12-18"])
        let deltas = BiomarkerVault.computeLongitudinalDeltas(panels)
        let ferritin = try XCTUnwrap(deltas.first { $0.markerKey == "ferritin" })
        XCTAssertEqual(ferritin.latestValue, expected.bloodDraws.latestValue, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(ferritin.previousValue), expected.bloodDraws.previousValue, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(ferritin.absoluteDelta), expected.bloodDraws.absoluteDelta, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(ferritin.percentDelta), expected.bloodDraws.percentDelta, accuracy: 1e-6)
        XCTAssertEqual(ferritin.latestBand.rawValue.lowercased(), expected.bloodDraws.latestBand)
        XCTAssertFalse(BiomarkerVault.areUnitsCompatible("ng/mL", "pmol/L"))

        // (e) Healthspan inputs: SampleHealthspanSource -> HealthspanEngine.compute & paceOfAging; production gate intact
        let storedAgeSeries = try await strap.metricSeries(
            deviceId: "my-whoop",
            key: DailyAnalysis.healthspanAgeKey,
            from: "0000-01-01",
            to: "9999-12-31"
        )
        XCTAssertTrue(storedAgeSeries.isEmpty, "Sample seed must never pre-write healthspan_age into metricSeries")
        let healthspanSource = try XCTUnwrap(GooseSamplePerson.sampleHealthspanSource(from: strap))
        let evaluated = try XCTUnwrap(healthspanSource.evaluate())
        XCTAssertEqual(evaluated.result.componentsUsed, expected.healthspanInputs.componentsUsed)
        XCTAssertEqual(evaluated.result.chronologicalAge, expected.healthspanInputs.chronologicalAge, accuracy: 1e-6)
        XCTAssertEqual(evaluated.result.healthspanAge, expected.healthspanInputs.healthspanAge, accuracy: 1e-6)
        XCTAssertEqual(evaluated.result.deltaYears, expected.healthspanInputs.deltaYears, accuracy: 1e-6)
        XCTAssertEqual(evaluated.paceOfAging, expected.healthspanInputs.paceOfAging, accuracy: 1e-6)
        XCTAssertTrue(evaluated.result.contributions.allSatisfy { abs($0.years) < 1e-9 })

        var missingComponent = healthspanSource.windowInputs
        missingComponent.vo2max = nil
        let partialHealthspan = try XCTUnwrap(HealthspanEngine.compute(missingComponent))
        XCTAssertEqual(partialHealthspan.componentsUsed, expected.healthspanInputs.componentsUsed - 1)
        XCTAssertFalse(partialHealthspan.isComplete)

        await CoreV3TestSupport.release(dbPath: dbPath)
    }
}
