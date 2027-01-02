import Foundation
import WhoopStore
import XCTest
@testable import StrandCore

/// Where the wearer was, from the first note to a store that comes back after a stop.
final class ZoneHistoryTests: XCTestCase {
    /// Somebody who never travelled has the days they had: the list changes nothing while the phone is where it always was, also
    /// for a time that is older than the list reaches. After a flight only the time before it keeps the old clock.
    func testOnlyAJourneyChangesADay() async throws {
        let store = try await WhoopStore.inMemory(), home = at("2026-12-01 12:00", perth), landed = at("2027-01-14 09:00", "Europe/London")
        HostTimeZone.configure(tzId: sydney)
        let moments = [at("2009-01-05 23:30", sydney), at("2026-07-01 00:30", sydney), at("2026-12-20 23:30", sydney)]
        let before = moments.map { HostTimeZone.dayKey(forEpoch: $0) }
        await ZoneHistory.follow(in: store, now: at("2026-12-01 12:00", sydney))
        XCTAssertEqual(moments.map { HostTimeZone.dayKey(forEpoch: $0) }, before)

        HostTimeZone.reset()
        let away = try await WhoopStore.inMemory()
        for (zone, now) in [(perth, home), ("Europe/London", landed)] {
            HostTimeZone.configure(tzId: zone)
            await ZoneHistory.follow(in: away, now: now)
        }
        XCTAssertEqual(HostTimeZone.dayKey(forEpoch: at("2027-01-12 07:00", perth)), "2027-01-12")
        XCTAssertEqual(HostTimeZone.dayKey(forEpoch: at("2027-01-20 23:30", "Europe/London")), "2027-01-20")
        XCTAssertEqual(ZoneRules.phone(at: landed).offset(at: home), 0, "the phone's own zone is asked without the list")
    }

    override func tearDown() {
        HostTimeZone.reset()
        super.tearDown()
    }

    func testAZoneIsWrittenDownWithEveryChangeOfItsClocks() {
        let now = at("2027-01-20 12:00", perth), written = rules(sydney, around: now)
        for moment in stride(from: now - 3 * 365 * 86_400, to: now + 300 * 86_400, by: 3_607) {
            XCTAssertEqual(written.offset(at: moment), offset(sydney, moment), "\(moment)")
        }
        let change = at("2026-10-04 03:00", sydney)
        XCTAssertEqual([change - 1, change].map(written.offset(at:)), [36_000, 39_600], "To the second")
        XCTAssertEqual(rules(perth, around: now).changes, [])
    }

    /// Android's core can have no zone files. Then the table that Kotlin sent is all there is, and it is enough.
    func testTheTableOfTheHostIsKeptWithTheStay() async throws {
        let now = at("2027-01-20 12:00", perth), change = at("2026-10-04 03:00", sydney)
        HostTimeZone.configure(tzId: "Synthetic/NoZoneFile", tzOffsetSec: 39_600,
                               transitions: [[Int64(now - 3_660 * 86_400), 36_000], [Int64(change), 39_600]])
        let store = try await WhoopStore.inMemory()
        try await ZoneHistory.note(.phone(at: now), seenAt: now, in: store)
        HostTimeZone.reset()
        let kept = try await ZoneHistory.read(store)
        XCTAssertEqual(kept?.stays.map(\.zone.id), ["Synthetic/NoZoneFile"])
        XCTAssertEqual([change - 1, change, now].map { kept?.offset(at: $0) }, [36_000, 39_600, 39_600])
    }

    /// Perth, Sydney, Perth. The app stops after each write, and says the same a hundred times after each start.
    func testAJourneyThereAndBackOutlivesEveryStop() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let path = folder.appendingPathComponent("clock.sqlite").path
        let start = at("2026-12-01 12:00", perth), out = at("2027-01-11 14:05", perth), home = at("2027-01-14 17:20", perth)
        for (count, (zone, seen)) in [(perth, start), (sydney, out), (perth, home)].enumerated() {
            let store = try await WhoopStore(path: path)
            let first = try await ZoneHistory.note(rules(zone, around: seen), seenAt: seen, in: store)
            let written = try store.getThrowing(ZoneHistory.key)
            XCTAssertEqual(first?.stays.count, count + 1)
            for minute in 1...100 {
                let again = seen + minute * 60
                try await ZoneHistory.note(rules(zone, around: again), seenAt: again, in: store)
            }
            XCTAssertEqual(try store.getThrowing(ZoneHistory.key), written, "Nothing new, nothing written")
        }
        let reopened = try await WhoopStore(path: path)
        let kept = try await ZoneHistory.read(reopened)
        XCTAssertEqual(kept?.stays.map(\.from), [start, out, home])
        XCTAssertEqual([0, start, out - 1, out, home - 1, home].map { kept?.offset(at: $0) },
                       [28_800, 28_800, 28_800, 39_600, 39_600, 28_800], "The first stay counts for the time before it")
    }

    func testAClockThatRanAheadLeavesNoStayThatIsStillToCome() {
        let ahead = at("2027-01-12 14:00", perth), now = at("2027-01-11 14:00", perth)
        var still = places(perth, since: "2026-12-01 12:00", (sydney, ahead))
        still.note(rules(sydney, around: now), seenAt: now)
        XCTAssertEqual(still.stays.map(\.from), [at("2026-12-01 12:00", perth), now])
        var back = places(perth, since: "2026-12-01 12:00", (sydney, ahead))
        back.note(rules(perth, around: now), seenAt: now)
        XCTAssertEqual(back.stays.map(\.zone.id), [perth], "Nothing is known to have happened in Sydney")
    }

    /// A phone that starts with an old time must not cut away the journeys there were.
    func testAClockThatIsBehindCutsNothing() async throws {
        let store = try await WhoopStore.inMemory()
        let out = at("2027-01-11 14:05", perth), home = at("2027-01-14 17:20", perth)
        for (zone, seen) in [(perth, at("2026-12-01 12:00", perth)), (sydney, out), (perth, home)] {
            try await ZoneHistory.note(rules(zone, around: seen), seenAt: seen, in: store)
        }
        let before = try await ZoneHistory.read(store)
        try await ZoneHistory.note(rules(sydney, around: 0), seenAt: 0, in: store)
        var after = try await ZoneHistory.read(store)
        XCTAssertEqual(after, before, "1970 is no time for this app")
        // The strap measured on the 14th, so it is not the 12th now.
        try await scored(["2027-01-14": 28_800], hrMaxTs: home + 3_600, in: store)
        let behind = at("2027-01-12 09:00", perth)
        try await ZoneHistory.note(rules(perth, around: behind), seenAt: behind, in: store)
        after = try await ZoneHistory.read(store)
        XCTAssertEqual(after, before)
    }

    func testTheScoredDaysSayWhereTheWearerWasBefore() async throws {
        let store = try await WhoopStore.inMemory(), now = at("2027-01-20 12:00", perth)
        try await scored(["2027-01-09": 28_800, "2027-01-10": 28_800, "2027-01-11": 39_600, "2027-01-12": 39_600, "2027-01-13": 28_800],
                         hrMaxTs: now - 3_600, in: store)
        try await ZoneHistory.note(rules(perth, around: now), seenAt: now, in: store)
        let made = try await ZoneHistory.read(store)
        XCTAssertEqual(["2027-01-01 12:00", "2027-01-10 12:00", "2027-01-11 12:00", "2027-01-12 12:00", "2027-01-13 12:00"]
            .map { made?.offset(at: at($0, perth)) }, [28_800, 28_800, 39_600, 39_600, 28_800])
        // A value that cannot be read is no list, and the days make a new one.
        for broken in ["", "{}", #"{"stays":[]}"#, #"{"stays":[{"from":5,"id":"","first":999999,"changes":[]}]}"#] {
            try store.setThrowing(ZoneHistory.key, value: broken)
            let unread = try await ZoneHistory.read(store)
            XCTAssertNil(unread, broken)
            let again = try await ZoneHistory.note(rules(perth, around: now), seenAt: now, in: store)
            XCTAssertEqual(again, made, broken)
        }
    }

    func testAChangeOfTheClocksAtHomeIsNoJourney() async throws {
        let store = try await WhoopStore.inMemory(), now = at("2026-10-10 12:00", sydney)
        try await scored(["2026-10-02": 36_000, "2026-10-03": 36_000, "2026-10-04": 39_600, "2026-10-05": 39_600],
                         hrMaxTs: now - 3_600, in: store)
        let made = try await ZoneHistory.note(rules(sydney, around: now), seenAt: now, in: store)
        XCTAssertEqual(made?.stays.count, 1)
        let change = at("2026-10-04 03:00", sydney)
        XCTAssertEqual(made.map { [$0.offset(at: change - 1), $0.offset(at: change)] }, [36_000, 39_600],
                       "The scored days know the offset at noon. The zone knows the hour")
    }

    func testAFileFillsInOnlyTheTimeBefore() async throws {
        let store = try await WhoopStore.inMemory(), start = at("2026-12-01 12:00", perth)
        let london = [("2026-08-03 23:00", 3_600), ("2026-08-04 23:00", 3_600)].map { ZoneHistory.Seen(from: at($0.0, "Europe/London"), offset: $0.1) }
        let file = [ZoneHistory.Seen(from: at("2026-08-01 23:00", perth), offset: 28_800)] + london
            + [ZoneHistory.Seen(from: at("2026-08-10 23:00", perth), offset: 28_800),
               // The phone was seen in Perth by then, and it knows better.
               ZoneHistory.Seen(from: start + 86_400, offset: 0)]
        try await ZoneHistory.add(earlier: file, in: store)
        var kept = try await ZoneHistory.read(store)
        XCTAssertNil(kept, "A file alone does not say where home is")
        try await ZoneHistory.note(rules(perth, around: start), seenAt: start, in: store)
        for _ in 1...2 {
            try await ZoneHistory.add(earlier: file, in: store)
            kept = try await ZoneHistory.read(store)
            XCTAssertEqual(kept?.stays.map(\.from), [file[0].from, file[1].from, file[3].from])
            XCTAssertEqual([file[0].from - 1, file[1].from, file[2].from, file[3].from, start + 2 * 86_400].map { kept?.offset(at: $0) },
                           [28_800, 3_600, 3_600, 28_800, 28_800])
        }
    }

    private func scored(_ days: [String: Int], hrMaxTs: Int, in store: WhoopStore) async throws {
        try await store.upsertDayScanFingerprints(days.map { day, offset in
            DayScanFingerprint(day: day, ownerId: "strap", hrCount: 1, hrMaxTs: hrMaxTs, nightlySkinC: nil,
                               semanticSignature: "height=1|tz=\(offset)|hrvEpoch=0")
        }, deviceId: "strap")
    }
}
