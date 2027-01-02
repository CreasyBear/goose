import Foundation
import SQLite3
import GooseAppState
import GooseBiohack
import Testing
import WhoopStore
@testable import GooseiOS

/// Historical logging: a missed dose or meal on a past civil journal day, at a time the owner picks. Synthetic only:
/// fixed zones for the civil date/time rules, isolated scratch or host live stores and the sample's for the writes, and
/// every live row removed by the ids this suite minted, pass or fail.
@Suite(.serialized) // the partial test holds a store lock, which would stall a parallel neighbour
struct GoosePastEntryTests {
    private func day(_ iso: String) throws -> PkLocalDate { try #require(PkLocalDate(iso: iso)) }
    private func zone(_ id: String) throws -> TimeZone { try #require(TimeZone(identifier: id)) }

    private static func local(_ iso: String, _ h: Int, _ m: Int, _ zone: TimeZone) throws -> Date {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let parts = iso.split(separator: "-").compactMap { Int($0) }
        return try #require(calendar.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2], hour: h, minute: m)))
    }

    private func exact(_ r: GooseEntryTime.Resolution) throws -> GoosePastInstant {
        guard case .exact(let instant) = r else { Issue.record("not one instant: \(r)"); throw GooseStoreError.rejected }
        return instant
    }

    // MARK: Civil date/time rules

    @Test func anOrdinaryDayNamesOneInstantIncludingItsOwnMidnight() throws {
        let perth = try zone("Australia/Perth"), d = try day("2026-12-12")
        let midnight = try exact(GooseEntryTime.resolve(day: d, hour: 0, minute: 0, zone: perth))
        #expect(midnight.epochSec == d.epochDay * 86_400 - 8 * 3_600)
        #expect(midnight.offsetSec == 8 * 3_600 && midnight.day == d && midnight.zoneId == "Australia/Perth")
        #expect(PkLocalDate(epochSec: midnight.epochSec, zone: .timeZone(perth)) == d) // the day's own midnight, not the day before's
        let late = try exact(GooseEntryTime.resolve(day: d, hour: 23, minute: 59, zone: perth))
        #expect(late.epochSec - midnight.epochSec == 23 * 3_600 + 59 * 60)
        #expect(PkLocalDate(epochSec: late.epochSec, zone: .timeZone(perth)) == d)
        // Out-of-range picks name nothing.
        #expect(GooseEntryTime.resolve(day: d, hour: 24, minute: 0, zone: perth) == .nonexistent)
        #expect(GooseEntryTime.resolve(day: d, hour: 0, minute: 60, zone: perth) == .nonexistent)
        // A half-hour zone.
        let india = try exact(GooseEntryTime.resolve(day: d, hour: 0, minute: 0, zone: try zone("Asia/Kolkata")))
        #expect(india.epochSec == d.epochDay * 86_400 - 5 * 3_600 - 1_800)
    }

    @Test func aSkippedTimeIsRefusedAndARepeatedTimeOffersBoth() throws {
        let ny = try zone("America/New_York")
        let spring = try day("2026-03-08"), fall = try day("2026-11-01")
        #expect(GooseEntryTime.resolve(day: spring, hour: 2, minute: 30, zone: ny) == .nonexistent)
        #expect(GooseEntryTime.resolve(day: spring, hour: 2, minute: 0, zone: ny) == .nonexistent)
        #expect(try exact(GooseEntryTime.resolve(day: spring, hour: 1, minute: 59, zone: ny)).offsetSec == -5 * 3_600)
        #expect(try exact(GooseEntryTime.resolve(day: spring, hour: 3, minute: 0, zone: ny)).offsetSec == -4 * 3_600)

        guard case .repeated(let both) = GooseEntryTime.resolve(day: fall, hour: 1, minute: 30, zone: ny) else {
            Issue.record("01:30 on the fall-back day is not repeated"); return
        }
        #expect(both.count == 2 && both[1].epochSec - both[0].epochSec == 3_600)
        #expect(both[0].offsetSec == -4 * 3_600 && both[1].offsetSec == -5 * 3_600)
        #expect(both.allSatisfy { PkLocalDate(epochSec: $0.epochSec, zone: .timeZone(ny)) == fall })
        #expect(try exact(GooseEntryTime.resolve(day: fall, hour: 0, minute: 59, zone: ny)).offsetSec == -4 * 3_600)
        #expect(try exact(GooseEntryTime.resolve(day: fall, hour: 2, minute: 0, zone: ny)).offsetSec == -5 * 3_600)

        // Lord Howe moves by 30 minutes.
        let lh = try zone("Australia/Lord_Howe")
        #expect(GooseEntryTime.resolve(day: try day("2026-10-04"), hour: 2, minute: 15, zone: lh) == .nonexistent)
        #expect(try exact(GooseEntryTime.resolve(day: try day("2026-10-04"), hour: 2, minute: 30, zone: lh)).offsetSec == 39_600)
        guard case .repeated(let lhBoth) = GooseEntryTime.resolve(day: try day("2026-04-05"), hour: 1, minute: 45, zone: lh) else {
            Issue.record("01:45 on Lord Howe's fall-back day is not repeated"); return
        }
        #expect(lhBoth[1].epochSec - lhBoth[0].epochSec == 1_800)
        // Santiago skips its midnight: 00:00 does not exist that day, and is never moved to 01:00.
        #expect(GooseEntryTime.resolve(day: try day("2026-09-06"), hour: 0, minute: 0, zone: try zone("America/Santiago")) == .nonexistent)
    }

    @Test func aTimePickHasNoDefaultAndARepeatedTimeNeedsAChoice() throws {
        let ny = try zone("America/New_York"), fall = try day("2026-11-01")
        var draft = GoosePastTimeDraft()
        #expect(draft.status(day: fall, zone: ny) == .incomplete && draft.instant(day: fall, zone: ny) == nil)
        draft.hour = 0
        #expect(draft.status(day: fall, zone: ny) == .incomplete) // the hour alone is not midnight
        draft.hour = nil
        draft.minute = 0
        #expect(draft.status(day: fall, zone: ny) == .incomplete)
        draft.hour = 0
        #expect(draft.instant(day: fall, zone: ny)?.epochSec == (try exact(GooseEntryTime.resolve(day: fall, hour: 0, minute: 0, zone: ny))).epochSec)

        draft.hour = 1
        draft.minute = 30
        guard case .needsChoice(let both) = draft.status(day: fall, zone: ny) else { Issue.record("no choice asked"); return }
        draft.repeatedChoice = both[0].epochSec + 1 // not one of the two
        #expect(draft.instant(day: fall, zone: ny) == nil)
        draft.repeatedChoice = both[1].epochSec
        #expect(draft.instant(day: fall, zone: ny) == both[1])

        draft = GoosePastTimeDraft(hour: 2, minute: 30)
        #expect(draft.status(day: try day("2026-03-08"), zone: ny) == .nonexistent)
        #expect(draft.instant(day: try day("2026-03-08"), zone: ny) == nil)
    }

    /// The civil date, not the 04:00 logical day: at 02:30 on D the past day D-1's 02:15 is D-1's own 02:15, and D's
    /// own times are not a past day.
    @Test func beforeFourAPastTimeIsTheCivilDaysOwn() throws {
        let perth = try zone("Australia/Perth")
        let now = try Self.local("2026-12-13", 2, 30, perth)
        let d1 = try day("2026-12-12"), d0 = try day("2026-12-13")
        let early = try exact(GooseEntryTime.resolve(day: d1, hour: 2, minute: 15, zone: perth))
        #expect(early.epochSec == Int64(try Self.local("2026-12-12", 2, 15, perth).timeIntervalSince1970))
        #expect(GooseEntryTime.refusal(early, mode: .live, now: now, zone: perth) == nil)
        let late = try exact(GooseEntryTime.resolve(day: d1, hour: 23, minute: 30, zone: perth))
        #expect(GooseEntryTime.refusal(late, mode: .live, now: now, zone: perth) == nil)
        let today = try exact(GooseEntryTime.resolve(day: d0, hour: 0, minute: 10, zone: perth))
        #expect(GooseEntryTime.refusal(today, mode: .live, now: now, zone: perth)?.contains("no longer in the past") == true)
    }

    /// A zone change between the pick and the save refuses it; nothing is re-resolved to "the same wall time" elsewhere.
    @Test func aZoneChangeRefusesInsteadOfMovingTheEntry() throws {
        let perth = try zone("Australia/Perth"), tokyo = try zone("Asia/Tokyo")
        let now = try Self.local("2026-12-13", 13, 0, perth)
        let instant = try exact(GooseEntryTime.resolve(day: try day("2026-12-12"), hour: 21, minute: 45, zone: perth))
        #expect(GooseEntryTime.refusal(instant, mode: .live, now: now, zone: perth) == nil)
        #expect(GooseEntryTime.refusal(instant, mode: .live, now: now, zone: tokyo)?.contains("time zone changed") == true)
        // The store checks again at the write: an instant from another zone never lands.
        let foreign = GoosePastInstant(day: instant.day, hour: 21, minute: 45, epochSec: instant.epochSec, offsetSec: instant.offsetSec,
                                       zoneId: "Pacific/Chatham")
        #expect(throws: GooseStoreError.zoneChanged) {
            try GooseStoreCoordinator.verify(foreign, epochSec: foreign.epochSec)
        }
        // The record must carry exactly the picked instant.
        let picked = try exact(GooseEntryTime.resolve(day: try day("2026-11-17"), hour: 12, minute: 0, zone: GooseEntryTime.fixedZone(.live)))
        #expect(throws: GooseStoreError.zoneChanged) { try GooseStoreCoordinator.verify(picked, epochSec: picked.epochSec + 60) }
        #expect(throws: Never.self) { try GooseStoreCoordinator.verify(picked, epochSec: picked.epochSec) }
    }

    // MARK: Quick log's Taken date and time (the present sheet, live)

    /// Opening on today means now; a date-only change implies no time; a partial pick saves nothing; a full pick is that
    /// exact instant; choosing today again is now; the visible line always names the full date and the time.
    @Test func takenDateOnlyOrPartialTimeNeverSavesAnUnchosenTime() throws {
        let perth = try zone("Australia/Perth")
        let now = try Self.local("2026-12-14", 13, 18, perth).addingTimeInterval(36)
        let today = try day("2026-12-14"), d2 = try day("2026-12-12")
        var taken = GooseTakenChoice(day: today)
        #expect(taken.usesNow(today: today))
        #expect(taken.commit(mode: .live, zone: perth, now: now, currentZone: perth) == .now(Int64(now.timeIntervalSince1970)))
        #expect(taken.line(mode: .live, zone: perth, now: now, frozen: false).contains(GooseFormat.fullDay(today)))
        #expect(taken.short(today: today, zone: perth, now: now) == "Now")

        taken.select(d2) // the date only
        #expect(!taken.usesNow(today: today) && taken.instant(today: today, zone: perth, now: now) == nil)
        guard case .refused(let why) = taken.commit(mode: .live, zone: perth, now: now, currentZone: perth) else {
            Issue.record("a date-only change saved a time"); return
        }
        #expect(why == "Choose the hour and the minute on \(GooseFormat.fullDay(d2)). Nothing is saved until you do.")
        #expect(taken.short(today: today, zone: perth, now: now) == "No time")
        taken.draft.hour = 13 // the hour alone
        guard case .refused = taken.commit(mode: .live, zone: perth, now: now, currentZone: perth) else {
            Issue.record("a partial time saved"); return
        }
        taken.draft.minute = 18
        let picked = try exact(GooseEntryTime.resolve(day: d2, hour: 13, minute: 18, zone: perth))
        #expect(taken.commit(mode: .live, zone: perth, now: now, currentZone: perth) == .at(picked))
        #expect(taken.line(mode: .live, zone: perth, now: now, frozen: false)
                == "Will log at 13:18 on \(GooseFormat.fullDay(d2)) (UTC+8).")
        #expect(taken.short(today: today, zone: perth, now: now) == "13:18")

        taken.select(today) // back to the present: now again, nothing carried over
        #expect(taken.usesNow(today: today) && taken.draft == GoosePastTimeDraft() && !taken.setsTime)
        taken.select(d2) // and away again: blank again
        #expect(taken.draft == GoosePastTimeDraft())
    }

    /// A same-day edit is intentional: asking to set a time starts blank, a time not yet reached is refused, an earlier
    /// one lands exactly; today's own midnight is a pick like any other.
    @Test func takenSameDayEditsAreExplicitAndNeverInTheFuture() throws {
        let perth = try zone("Australia/Perth")
        let now = try Self.local("2026-12-14", 13, 18, perth)
        let today = try day("2026-12-14")
        var taken = GooseTakenChoice(day: today)
        taken.setsTime = true
        #expect(!taken.usesNow(today: today))
        guard case .refused = taken.commit(mode: .live, zone: perth, now: now, currentZone: perth) else {
            Issue.record("set time saved without a time"); return
        }
        taken.draft = GoosePastTimeDraft(hour: 13, minute: 19)
        guard case .refused(let future) = taken.commit(mode: .live, zone: perth, now: now, currentZone: perth) else {
            Issue.record("a future same-day time saved"); return
        }
        #expect(future.contains("has not happened yet"))
        taken.draft = GoosePastTimeDraft(hour: 0, minute: 0)
        let midnight = try exact(GooseEntryTime.resolve(day: today, hour: 0, minute: 0, zone: perth))
        #expect(taken.commit(mode: .live, zone: perth, now: now, currentZone: perth) == .at(midnight))
        #expect(PkLocalDate(epochSec: midnight.epochSec, zone: .timeZone(perth)) == today)
        // The #308 past-day rule is unchanged: today is not a past day there.
        #expect(GooseEntryTime.refusal(midnight, mode: .live, now: now, zone: perth) != nil)
        #expect(GooseEntryTime.refusal(midnight, mode: .live, now: now, zone: perth, allowsToday: true) == nil)
    }

    /// New York's fall-back 01:30 needs First or Second (with offsets) and stores the chosen one; Sydney's skipped
    /// 02:30 is refused and never shifted to 03:30.
    @Test func takenDstTimesAreChosenOrRefusedNeverNormalised() throws {
        let ny = try zone("America/New_York"), sydney = try zone("Australia/Sydney")
        let nowNY = try Self.local("2026-12-14", 12, 0, ny), nowSyd = try Self.local("2026-12-14", 12, 0, sydney)
        var fold = GooseTakenChoice(day: try day("2026-12-14"))
        fold.select(try day("2026-11-01"))
        fold.draft.hour = 1
        fold.draft.minute = 30
        guard case .refused(let ask) = fold.commit(mode: .live, zone: ny, now: nowNY, currentZone: ny) else {
            Issue.record("the first 01:30 was chosen silently"); return
        }
        #expect(ask == "01:30 happened twice on \(GooseFormat.fullDay(fold.day)). Choose which one.")
        guard case .needsChoice(let both) = fold.draft.status(day: fold.day, zone: ny) else { Issue.record("no choice"); return }
        fold.draft.repeatedChoice = both[1].epochSec
        #expect(fold.commit(mode: .live, zone: ny, now: nowNY, currentZone: ny) == .at(both[1]))
        let fallDay = try day("2026-11-01")
        #expect(both[1].offsetSec == -5 * 3_600 && both[1].epochSec == fallDay.epochDay * 86_400 + 6 * 3_600 + 1_800)
        fold.draft.repeatedChoice = both[0].epochSec
        #expect(fold.commit(mode: .live, zone: ny, now: nowNY, currentZone: ny) == .at(both[0]))

        var gap = GooseTakenChoice(day: try day("2026-12-14"))
        gap.select(try day("2026-10-04"))
        gap.draft = GoosePastTimeDraft(hour: 2, minute: 30)
        guard case .refused(let skipped) = gap.commit(mode: .live, zone: sydney, now: nowSyd, currentZone: sydney) else {
            Issue.record("a skipped time saved"); return
        }
        #expect(skipped.contains("02:30 did not happen") && !skipped.contains("03:30"))
        #expect(gap.instant(today: gap.day.plusDays(71), zone: sydney, now: nowSyd) == nil)
    }

    /// The commit re-checks the clock and zone: a zone change refuses, a date that rolled into the past while now was
    /// shown needs a time, a date after today refuses, and before 04:00 the civil date is the one shown and stored.
    @Test func takenCommitRefusesStaleZoneDayAndFuture() throws {
        let perth = try zone("Australia/Perth"), tokyo = try zone("Asia/Tokyo")
        let d = try day("2026-12-14")
        var taken = GooseTakenChoice(day: d)
        let now = try Self.local("2026-12-14", 13, 0, perth)
        guard case .refused(let zoneWhy) = taken.commit(mode: .live, zone: perth, now: now, currentZone: tokyo) else {
            Issue.record("a zone change saved"); return
        }
        #expect(zoneWhy.contains("time zone changed"))
        // Opened on D showing now; the commit lands after midnight: D is past and no time was picked.
        let after = try Self.local("2026-12-15", 0, 5, perth)
        guard case .refused(let rolled) = taken.commit(mode: .live, zone: perth, now: after, currentZone: perth) else {
            Issue.record("now was saved on a day the sheet did not show"); return
        }
        #expect(rolled.contains(GooseFormat.fullDay(d)))
        taken.select(try day("2026-12-15"))
        guard case .refused = taken.commit(mode: .live, zone: perth, now: now, currentZone: perth) else {
            Issue.record("a future date saved"); return
        }
        // 02:30 civil on D (the logical day is still D-1): the sheet opens on the civil D, and D-1 23:30 is D-1's own.
        let small = try Self.local("2026-12-14", 2, 30, perth)
        let civil = GooseStoreCoordinator.calendarDay(.live, now: small, in: perth)
        #expect(civil == d)
        var early = GooseTakenChoice(day: civil)
        #expect(early.commit(mode: .live, zone: perth, now: small, currentZone: perth) == .now(Int64(small.timeIntervalSince1970)))
        early.select(d.plusDays(-1))
        early.draft = GoosePastTimeDraft(hour: 23, minute: 30)
        let late = try exact(GooseEntryTime.resolve(day: d.plusDays(-1), hour: 23, minute: 30, zone: perth))
        #expect(early.commit(mode: .live, zone: perth, now: small, currentZone: perth) == .at(late))
    }

    /// The preview draws the draft dose only where Log would save it: now; the picked instant; nothing while a time is
    /// unpicked, partial, skipped, unresolved, future or refused (never at now for a historical date); and today's own
    /// context only on today.
    @Test func thePreviewDrawsTheDraftOnlyAtTheInstantLogWouldSave() throws {
        let ny = try zone("America/New_York")
        let now = try Self.local("2026-12-14", 12, 0, ny), nowSec = Int64(now.timeIntervalSince1970)
        let today = try day("2026-12-14"), fall = try day("2026-11-01")
        var taken = GooseTakenChoice(day: today)
        let atNow = GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny)
        #expect(atNow.draftAt == nowSec && atNow.usesTodayContext)

        taken.setsTime = true // same-day edit, nothing picked: no draft, today's real context only
        var plan = GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny)
        #expect(plan.draftAt == nil && plan.usesTodayContext)
        taken.draft = GoosePastTimeDraft(hour: 13, minute: 0) // future
        #expect(GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny).draftAt == nil)
        taken.draft = GoosePastTimeDraft(hour: 9, minute: 15)
        plan = GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny)
        #expect(plan.draftAt == (try exact(GooseEntryTime.resolve(day: today, hour: 9, minute: 15, zone: ny))).epochSec)
        #expect(plan.usesTodayContext && plan.startEpochSec == plan.draftAt)

        taken.select(fall) // a historical date: never now, no present context
        plan = GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny)
        #expect(plan.draftAt == nil && !plan.usesTodayContext && plan.startEpochSec != nowSec)
        #expect(plan.summary.contains(GooseFormat.fullDay(fall)))
        taken.draft.hour = 1 // partial
        #expect(GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny).draftAt == nil)
        taken.draft.minute = 30 // repeated, unresolved
        #expect(GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny).draftAt == nil)
        guard case .needsChoice(let both) = taken.draft.status(day: fall, zone: ny) else { Issue.record("no fold"); return }
        taken.draft.repeatedChoice = both[1].epochSec
        plan = GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny)
        #expect(plan.draftAt == both[1].epochSec && !plan.usesTodayContext && plan.summary.contains("UTC−5"))
        taken.draft.repeatedChoice = both[0].epochSec
        #expect(GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny).draftAt == both[0].epochSec)
        // A zone change refuses: no draft.
        #expect(GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: try zone("Asia/Tokyo")).draftAt == nil)
        // A skipped time draws nothing (never the shifted 03:30).
        var gap = GooseTakenChoice(day: today)
        gap.select(try day("2026-03-08"))
        gap.draft = GoosePastTimeDraft(hour: 2, minute: 30)
        #expect(GooseDosePreviewPlan.present(gap, mode: .live, zone: ny, now: now, currentZone: ny).draftAt == nil)
        // Back to today is now again.
        taken.select(today)
        #expect(GooseDosePreviewPlan.present(taken, mode: .live, zone: ny, now: now, currentZone: ny) == atNow)
        // The #308 past-day sheet: only its picked instant.
        #expect(GooseDosePreviewPlan.pastDay(fall, instant: nil, zone: ny).draftAt == nil)
        #expect(GooseDosePreviewPlan.pastDay(fall, instant: both[1], zone: ny).draftAt == both[1].epochSec)
        #expect(!GooseDosePreviewPlan.pastDay(fall, instant: both[1], zone: ny).usesTodayContext)
    }

    // MARK: Writes

    private static var biohackPath: String {
        WidgetSnapshot.storeDirectory().appendingPathComponent(WidgetSnapshot.biohackFileName).path
    }

    private final class WriterLock {
        private var db: OpaquePointer?
        init(_ path: String) throws {
            guard sqlite3_open(path, &db) == SQLITE_OK, sqlite3_exec(db, "BEGIN IMMEDIATE", nil, nil, nil) == SQLITE_OK else {
                if db != nil { sqlite3_close(db); db = nil }
                throw GooseStoreError.unavailable
            }
        }
        func release() { sqlite3_exec(db, "COMMIT", nil, nil, nil); sqlite3_close(db); db = nil }
        deinit { if db != nil { release() } }
    }

    private func biohack() throws -> SqliteBiohackStore {
        try SqliteBiohackStore(path: Self.biohackPath, zone: .utc, clock: { Int64(Date().timeIntervalSince1970) })
    }

    private struct LiveStores {
        let whoopHandle: GooseWhoopStoreHandle
        let journalPath: String
        let openJournal: @Sendable () throws -> SqliteBiohackStore

        static var host: LiveStores {
            let path = GoosePastEntryTests.biohackPath
            return LiveStores(
                whoopHandle: .shared,
                journalPath: path,
                openJournal: {
                    try SqliteBiohackStore(
                        path: path,
                        zone: .utc,
                        clock: { Int64(Date().timeIntervalSince1970) },
                        observesSuspensionNotifications: false
                    )
                }
            )
        }
    }

    /// Real isolated live stores (`WhoopStore` and `SqliteBiohackStore`) wired into `GooseStoreCoordinator` and `GooseAppModel`
    /// so partial-write and retry assertions run through production `.live` paths without shared-store interference.
    @MainActor
    private final class ScratchLiveStores {
        let root: URL
        let corePath: String
        let journalPath: String
        let whoopHandle: GooseWhoopStoreHandle
        let coordinator: GooseStoreCoordinator
        let model: GooseAppModel
        let targets: LiveStores
        private let defaults: UserDefaults
        private let pages: UserDefaults
        private let defaultsSuite: String
        private let pagesSuite: String

        init(clock: Date, zone: TimeZone) throws {
            let root = FileManager.default.temporaryDirectory
                .appendingPathComponent("goose-past-partial-\(UUID().uuidString)", isDirectory: true)
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            let corePath = root.appendingPathComponent("whoop.sqlite").path
            let journalPath = root.appendingPathComponent(GooseStoreCoordinator.biohackFileName).path
            let clockSec = Int64(clock.timeIntervalSince1970)
            let whoopHandle = GooseWhoopStoreHandle { try await WhoopStore(path: corePath) }
            let ledgerURL = root.appendingPathComponent("goose-offload-ledger.json")
            let ledger = GooseOffloadLedger { ledgerURL }
            let openBiohack: @Sendable () throws -> SqliteBiohackStore = {
                try SqliteBiohackStore(
                    path: journalPath,
                    zone: .timeZone(zone),
                    clock: { clockSec },
                    observesSuspensionNotifications: false
                )
            }
            let coordinator = GooseStoreCoordinator(
                whoopHandle: whoopHandle,
                openBiohack: openBiohack,
                offloadLedger: ledger,
                admission: GooseWriterAdmission(),
                revisions: GooseStoreRevisions(),
                clock: { clock }
            )
            let defaultsSuite = "goose.tests.pastpartial.\(UUID().uuidString)"
            let pagesSuite = "\(defaultsSuite).pages"
            let defaults = try #require(UserDefaults(suiteName: defaultsSuite))
            let pages = try #require(UserDefaults(suiteName: pagesSuite))
            let model = GooseAppModel(
                arguments: ["Goose"],
                defaults: defaults,
                store: coordinator,
                liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
                now: { clock },
                readHealth: { .notRequested },
                requestHealth: { .notRequested },
                analysis: GooseAnalysisRunner(store: coordinator, ledger: ledger),
                archivePaths: GooseArchiveRestore.Paths(
                    core: URL(fileURLWithPath: corePath),
                    journal: URL(fileURLWithPath: journalPath)
                ),
                backupStagingRoot: root.appendingPathComponent("staging", isDirectory: true),
                ownPages: pages,
                ownFiles: .folder(root.appendingPathComponent("files", isDirectory: true)),
                sampleRoot: root.appendingPathComponent("sample", isDirectory: true)
            )
            self.root = root
            self.corePath = corePath
            self.journalPath = journalPath
            self.whoopHandle = whoopHandle
            self.coordinator = coordinator
            self.model = model
            self.targets = LiveStores(whoopHandle: whoopHandle, journalPath: journalPath, openJournal: openBiohack)
            self.defaults = defaults
            self.pages = pages
            self.defaultsSuite = defaultsSuite
            self.pagesSuite = pagesSuite
        }

        func listAllDoses() async throws -> [DoseEvent] {
            let store = try targets.openJournal()
            let rows = try await store.listAllDoses()
            try? await store.close()
            return rows
        }

        func close() async {
            await model.settle()
            try? await coordinator.closeForGood()
            defaults.removePersistentDomain(forName: defaultsSuite)
            pages.removePersistentDomain(forName: pagesSuite)
            try? FileManager.default.removeItem(at: root)
        }
    }

    /// The derived food-log day totals (`metricSeries`, source `food-log`) on `days`, keyed `day|key`.
    private func foodTotals(_ days: [String], in strap: WhoopStore) async throws -> [String: Double] {
        var out: [String: Double] = [:]
        for day in days {
            for key in WhoopStore.foodLogDayKeys.map(\.key) {
                for point in try await strap.metricSeries(deviceId: WhoopStore.foodLogSourceId, key: key, from: day, to: day) {
                    out["\(point.day)|\(point.key)"] = point.value
                }
            }
        }
        return out
    }

    private func foodEntriesByDay(_ days: [String], in strap: WhoopStore) async throws -> [String: [FoodLogEntry]] {
        var out: [String: [FoodLogEntry]] = [:]
        for day in days {
            out[day] = try await strap.foodLogEntries(from: day, to: day)
        }
        return out
    }

    /// Expected `metricSeries` (`food-log`) aggregates summed directly from `foodLogEntry` rows per `FoodLogStore.rebankFoodLogDay`.
    private static func expectedFoodTotals(entriesByDay: [String: [FoodLogEntry]]) -> [String: Double] {
        var out: [String: Double] = [:]
        for (day, entries) in entriesByDay where !entries.isEmpty {
            var sums: [String: Double] = [:]
            var present: Set<String> = []
            for entry in entries {
                for (nutrient, value) in entry.totals {
                    sums[nutrient, default: 0] += value
                    present.insert(nutrient)
                }
            }
            for pair in WhoopStore.foodLogDayKeys {
                if pair.nutrient == "energy_kcal" || present.contains(pair.nutrient) {
                    out["\(day)|\(pair.key)"] = sums[pair.nutrient] ?? 0
                }
            }
        }
        return out
    }

    /// Runs `body`, then removes only the dose, meal, and sentinel IDs this call minted, pass or fail.
    /// Verifies pre-write `foodLogEntry` versus `metricSeries` (`food-log`) consistency, exact removed `[FoodLogEntry]` ID sets,
    /// readback absence via `foodLogEntries(ids:)` and `foodLogIds(among:)`, unrelated same-day sentinel survival and
    /// `withSentinels` aggregate preservation, and separate post-cleanup row-set versus `metricSeries` baseline restoration.
    @MainActor
    private func owned(
        doses: [String],
        meals: [String],
        foodDays: [String] = [],
        stores: LiveStores = .host,
        expectsMealsInStore: Bool = true,
        _ body: @MainActor () async throws -> Void
    ) async throws {
        let strapStore = try await stores.whoopHandle.store()
        let startingEntriesByDay = try await foodEntriesByDay(foodDays, in: strapStore)
        let startingRowIds = startingEntriesByDay.mapValues { Set($0.map(\.id)) }
        let baseline = try await foodTotals(foodDays, in: strapStore)
        let expectedBaseline = Self.expectedFoodTotals(entriesByDay: startingEntriesByDay)
        #expect(
            baseline == expectedBaseline,
            "pre-test food-log metricSeries baseline \(baseline) inconsistent with starting foodLogEntry rows \(startingRowIds) expected \(expectedBaseline)"
        )
        let sentinels = foodDays.map { day in
            let noon = Int((PkLocalDate(iso: day)?.epochDay ?? 0) * 86_400 + 43_200)
            return FoodLogEntry(
                id: "SENTINEL-PAST-\(UUID().uuidString.prefix(8))",
                loggedAt: noon,
                day: day,
                foodId: nil,
                name: "Sentinel same-day meal",
                grams: nil,
                per100g: nil,
                totals: ["energy_kcal": 99, "protein_g": 3, "carbs_g": 4, "fat_g": 5],
                origin: .quick,
                createdAt: noon,
                updatedAt: noon
            )
        }
        let sentinelIds = sentinels.map(\.id)
        if !sentinels.isEmpty {
            let savedSentinels = try await strapStore.saveFoodLogEntries(sentinels)
            #expect(savedSentinels)
        }
        let withSentinels = try await foodTotals(foodDays, in: strapStore)
        var failure: Error?
        do { try await body() } catch { failure = error }
        let journalStore = try stores.openJournal()
        for id in doses { _ = try await journalStore.deleteDose(id) }
        // The capture record each logged dose leaves (same id) goes too, so nothing this suite minted stays behind.
        var db: OpaquePointer?
        if !doses.isEmpty, sqlite3_open(stores.journalPath, &db) == SQLITE_OK {
            sqlite3_busy_timeout(db, 5_000)
            let list = doses.map { "'\($0)'" }.joined(separator: ",")
            #expect(sqlite3_exec(db, "DELETE FROM pk_dose_captures WHERE id IN (\(list))", nil, nil, nil) == SQLITE_OK)
            var statement: OpaquePointer?
            sqlite3_prepare_v2(db, "SELECT count(*) FROM pk_dose_captures WHERE id IN (\(list))", -1, &statement, nil)
            #expect(sqlite3_step(statement) == SQLITE_ROW && sqlite3_column_int(statement, 0) == 0)
            sqlite3_finalize(statement)
        }
        sqlite3_close(db)
        let remainingDoseIds = try await journalStore.listAllDoses().filter { doses.contains($0.id) }.map(\.id)
        try? await journalStore.close()
        #expect(remainingDoseIds.isEmpty, "owned dose IDs remained after cleanup: \(remainingDoseIds)")

        let strap = try await stores.whoopHandle.store()
        if !meals.isEmpty {
            let removedMeals = try await strap.deleteFoodLogEntries(ids: meals)
            let removedMealIds = Set(removedMeals.map(\.id))
            if failure == nil {
                let expectedRemovedMeals: Set<String> = expectsMealsInStore ? Set(meals) : []
                #expect(
                    removedMealIds == expectedRemovedMeals,
                    "deleteFoodLogEntries(ids: meals) returned \(removedMealIds), expected \(expectedRemovedMeals)"
                )
            }
            let remainingMealEntries = try await strap.foodLogEntries(ids: meals)
            let remainingMealIds = try await strap.foodLogIds(among: meals)
            #expect(remainingMealEntries.isEmpty, "owned meal entries remained on readback: \(remainingMealEntries.map(\.id))")
            #expect(remainingMealIds.isEmpty, "owned meal IDs remained in foodLogEntry: \(remainingMealIds)")
        }
        if !sentinelIds.isEmpty {
            let survivingSentinelEntries = try await strap.foodLogEntries(ids: sentinelIds)
            let survivingSentinelIds = try await strap.foodLogIds(among: sentinelIds)
            #expect(
                Set(survivingSentinelEntries.map(\.id)) == Set(sentinelIds),
                "same-day sentinel entries missing after owned meal removal: expected \(Set(sentinelIds)), got \(Set(survivingSentinelEntries.map(\.id)))"
            )
            #expect(
                survivingSentinelIds == Set(sentinelIds),
                "same-day sentinel IDs missing after owned meal removal: expected \(Set(sentinelIds)), got \(survivingSentinelIds)"
            )
        }
        let afterMealTotals = try await foodTotals(foodDays, in: strap)
        if failure == nil {
            #expect(
                afterMealTotals == withSentinels,
                "food-log metricSeries totals after owned meal removal \(afterMealTotals) diverged from sentinel totals \(withSentinels)"
            )
        }
        if !sentinelIds.isEmpty {
            let removedSentinels = try await strap.deleteFoodLogEntries(ids: sentinelIds)
            let removedSentinelIds = Set(removedSentinels.map(\.id))
            #expect(
                removedSentinelIds == Set(sentinelIds),
                "deleteFoodLogEntries(ids: sentinels) returned \(removedSentinelIds), expected \(Set(sentinelIds))"
            )
            let remainingSentinelEntries = try await strap.foodLogEntries(ids: sentinelIds)
            let remainingSentinelIds = try await strap.foodLogIds(among: sentinelIds)
            #expect(remainingSentinelEntries.isEmpty, "sentinel entries remained on readback: \(remainingSentinelEntries.map(\.id))")
            #expect(remainingSentinelIds.isEmpty, "sentinel IDs remained in foodLogEntry: \(remainingSentinelIds)")
        }
        let afterCleanupEntriesByDay = try await foodEntriesByDay(foodDays, in: strap)
        let afterCleanupRowIds = afterCleanupEntriesByDay.mapValues { Set($0.map(\.id)) }
        let afterCleanupTotals = try await foodTotals(foodDays, in: strap)
        #expect(
            afterCleanupRowIds == startingRowIds,
            "post-cleanup foodLogEntry row IDs \(afterCleanupRowIds) diverged from pre-test row IDs \(startingRowIds)"
        )
        #expect(
            afterCleanupTotals == baseline,
            "post-cleanup food-log metricSeries aggregates \(afterCleanupTotals) diverged from pre-test baseline \(baseline) while post-cleanup row IDs were \(afterCleanupRowIds)"
        )
        if let failure { throw failure }
    }

    private static func mint(_ prefix: String) -> String { "\(prefix)-\(Int(Date().timeIntervalSince1970 * 1000))-past-test-\(UUID().uuidString.prefix(8))" }

    /// Before 04:00 (clock pinned at 02:30 civil Nov 18 in the host's zone): a dose at 00:00 (intentional midnight) and a
    /// meal with caffeine at 02:15 on Nov 17 land at exactly those instants, the meal's `day` is Nov 17 and its
    /// `createdAt` the real time of the write, the caffeine shares the meal's instant, a resend of the same dose stores
    /// nothing more, and the page's past day shows them after the commit while Today and the shared day stay put.
    @MainActor
    @Test func pastDayWritesLandAtThePickedInstantAndRefreshThatDay() async throws {
        let zone = GooseEntryTime.fixedZone(.live)
        let clock = try Self.local("2026-11-18", 2, 30, zone)
        let model = GooseAppModel(arguments: ["Goose"], defaults: try #require(UserDefaults(suiteName: "goose.tests.past.\(UUID().uuidString)")),
                                  now: { clock })
        model.refresh()
        await model.settle()
        let past = try day("2026-11-17")
        #expect(model.journalToday.description == "2026-11-17" && model.today.description == "2026-11-17")
        let (todayBefore, selectedBefore) = (model.today, model.selectedDay)
        let doseId = Self.mint("dose"), mealId = Self.mint("food"), caffeineId = Self.mint("dose")
        let mg = 31 + Double(Int.random(in: 1..<100_000)) / 1_000_000
        try await owned(doses: [doseId, caffeineId], meals: [mealId], foodDays: ["2026-11-17"]) { () async throws in
            let midnight = try exact(GooseEntryTime.resolve(day: past, hour: 0, minute: 0, zone: zone))
            let dose = GooseDoseRecord(id: doseId, compoundId: "creatine_monohydrate", amount: 5, unit: .g, takenAtEpochSec: midnight.epochSec)
            // A record whose instant is not the picked one, and a pick refused for its zone, are never admitted.
            var moved = dose
            moved.takenAtEpochSec += 60
            #expect(model.logDose(moved, source: .live, past: midnight) == nil)
            let foreign = GoosePastInstant(day: past, hour: 0, minute: 0, epochSec: midnight.epochSec, offsetSec: midnight.offsetSec,
                                           zoneId: zone.identifier == "Pacific/Chatham" ? "Asia/Tokyo" : "Pacific/Chatham")
            #expect(model.logDose(dose, source: .live, past: foreign) == nil)
            #expect(model.logDose(dose, source: .demo, past: midnight) == nil) // the other source
            let createdFrom = Int(Date().timeIntervalSince1970)
            #expect(await model.logDose(dose, source: .live, past: midnight)?.value == .saved)
            #expect(await model.logDose(dose, source: .live, past: midnight)?.value == .saved) // the same submission again
            let store = try biohack()
            let rows = try await store.listAllDoses().filter { $0.id == doseId }
            #expect(rows.count == 1)
            #expect(rows.first?.takenAtEpochSec == midnight.epochSec && rows.first?.utcOffsetSeconds == midnight.offsetSec)
            #expect(model.receipts.filter { $0.doseId == doseId }.count == 2) // each saved write keeps its Undo receipt
            #expect(model.receipts.last.map { Int($0.at.timeIntervalSince1970) >= createdFrom } == true) // Undo runs from now

            let early = try exact(GooseEntryTime.resolve(day: past, hour: 2, minute: 15, zone: zone))
            let entry = GooseFoodEntry(id: mealId, loggedAtEpochSec: early.epochSec, name: "Past meal \(mealId.suffix(8))", kcal: 333,
                                       proteinG: 11, carbsG: 22, fatG: 9)
            var caffeine = try #require(GooseAppModel.caffeineDose(for: entry, mg: mg))
            caffeine.id = caffeineId
            #expect(caffeine.takenAtEpochSec == early.epochSec)
            #expect(await model.logFood(entry, caffeine: caffeine, source: .live, past: early)?.value == .saved)
            let createdTo = Int(Date().timeIntervalSince1970)
            let strap = try await GooseWhoopStoreHandle.shared.store()
            let meal = try #require(try await strap.foodLogEntries(from: "2026-11-16", to: "2026-11-19").first { $0.id == mealId })
            #expect(meal.day == "2026-11-17" && meal.loggedAt == Int(early.epochSec))
            #expect(meal.createdAt >= createdFrom && meal.createdAt <= createdTo + 1) // truthful creation time
            let paired = try await store.listAllDoses().filter { $0.id == caffeineId }
            #expect(paired.count == 1 && paired.first?.takenAtEpochSec == early.epochSec)

            // The commit refreshed; Today and the shared day did not move. The page's logical today shows the new rows.
            await model.settle()
            #expect(model.today == todayBefore && model.selectedDay == selectedBefore)
            let page = try #require(model.pageBundle)
            #expect(page.trends.endDayIso == "2026-11-17" && !model.showsPastDay)
            #expect(page.inputs.foodDay.entries.contains { $0.id == mealId })
            #expect(page.inputs.substances.doses.contains { $0.id == doseId && $0.takenAtEpochSec == midnight.epochSec })
            #expect(model.today == todayBefore && model.selectedDay == selectedBefore)
        }
    }

    /// A past meal whose caffeine fails is a partial: the meal is stored once on its day, and the caffeine-only retry of
    /// the same frozen record lands at the meal's instant without a second meal.
    @MainActor
    @Test func aPastMealPartialRetriesOnlyItsCaffeineAtTheSameInstant() async throws {
        let zone = GooseEntryTime.fixedZone(.live)
        let clock = try Self.local("2025-07-16", 15, 0, zone)
        let scratch = try ScratchLiveStores(clock: clock, zone: zone)
        do {
            let model = scratch.model
            model.refresh()
            await model.settle()
            let past = try day("2025-07-15")
            #expect(model.mode == .live && model.bundle != nil && FileManager.default.fileExists(atPath: scratch.journalPath))
            #expect(model.journalToday.description == "2025-07-16" && past < model.journalToday)
            let mealId = Self.mint("food"), caffeineId = Self.mint("dose")
            let mg = 93 + Double(Int.random(in: 1..<100_000)) / 1_000_000
            try await owned(doses: [caffeineId], meals: [mealId], foodDays: [past.description], stores: scratch.targets) { () async throws in
                let at = try exact(GooseEntryTime.resolve(day: past, hour: 13, minute: 5, zone: zone))
                let entry = GooseFoodEntry(id: mealId, loggedAtEpochSec: at.epochSec, name: "Past partial \(mealId.suffix(8))", kcal: 410,
                                           proteinG: 1, carbsG: 2, fatG: 3)
                var caffeine = try #require(GooseAppModel.caffeineDose(for: entry, mg: mg))
                caffeine.id = caffeineId
                #expect(caffeine.takenAtEpochSec == at.epochSec)
                let lock = try WriterLock(scratch.journalPath)
                let first = try #require(model.logFood(entry, caffeine: caffeine, source: .live, past: at))
                let firstOutcome = await first.value
                lock.release()
                guard case .partial = firstOutcome else {
                    Issue.record("expected partial meal write while journal lock held, got \(firstOutcome)")
                    return
                }
                let strap = try await scratch.whoopHandle.store()
                let meals = try await strap.foodLogEntries(from: "2000-01-01", to: "2100-01-01").filter { $0.id == mealId }
                #expect(meals.count == 1 && meals.first?.day == past.description && meals.first?.loggedAt == Int(at.epochSec))
                let dosesBeforeRetry = try await scratch.listAllDoses().filter { $0.id == caffeineId }
                #expect(dosesBeforeRetry.isEmpty)
                let retryOutcome = await model.logDose(caffeine, source: .live, label: "Caffeine with \(entry.name)", past: at)?.value
                #expect(retryOutcome == .saved)
                let doses = try await scratch.listAllDoses().filter { $0.id == caffeineId }
                #expect(doses.count == 1 && doses.first?.takenAtEpochSec == at.epochSec && doses.first?.utcOffsetSeconds == at.offsetSec)
                let mealsAfterRetry = try await strap.foodLogEntries(from: "2000-01-01", to: "2100-01-01").filter { $0.id == mealId }
                #expect(mealsAfterRetry.count == 1)
                await model.settle()
            }
            await scratch.close()
        } catch {
            await scratch.close()
            throw error
        }
    }

    /// A past-day write in sample data goes to the sample's stores, shows on that day there, and never reaches the user's.
    @MainActor
    @Test func aPastEntryInTheSampleStaysThere() async throws {
        // The clock is pinned: this test used to read the host's, and an entry written at 00:00 on "yesterday" lands
        // on the biological day before it whenever the run itself happens before 04:00 — so it failed in the small
        // hours and passed in the afternoon (Gate 1, the disclosed wall-clock flake).
        let zone = GooseEntryTime.fixedZone(.live)
        let fixedNow = try Self.local("2026-03-10", 15, 0, zone)
        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.tests.pastdemo.\(UUID().uuidString)")),
                                       now: { fixedNow })
        model.refresh()
        await model.settle()
        #expect(model.today.description == "2026-03-10")
        let past = model.today.plusDays(-1)
        let at = try exact(GooseEntryTime.resolve(day: past, hour: 13, minute: 0, zone: zone))
        let doseId = Self.mint("dose"), mealId = Self.mint("food")
        try await owned(doses: [doseId], meals: [mealId], expectsMealsInStore: false) { () async throws in
            let dose = GooseDoseRecord(id: doseId, compoundId: "caffeine", amount: 77, unit: .mg, takenAtEpochSec: at.epochSec)
            #expect(await model.logDose(dose, source: .demo, past: at)?.value == .saved)
            let entry = GooseFoodEntry(id: mealId, loggedAtEpochSec: at.epochSec, name: "Sample past", kcal: 210, proteinG: 1, carbsG: 1, fatG: 1)
            #expect(await model.logFood(entry, caffeine: nil, source: .demo, past: at)?.value == .saved)
            await model.settle()
            model.stepPage(-1)
            await model.settle()
            let page = try #require(model.pageBundle)
            #expect(model.mode == .demo && page.storesId == model.store.id && page.trends.endDayIso == past.description)
            #expect(page.inputs.substances.doses.contains { $0.id == doseId })
            #expect(page.inputs.foodDay.entries.contains { $0.id == mealId })
            #expect(try await biohack().listAllDoses().allSatisfy { $0.id != doseId })
            let strap = try await GooseWhoopStoreHandle.shared.store()
            #expect(try await strap.foodLogEntries(from: "2000-01-01", to: "2100-01-01").allSatisfy { $0.id != mealId })
        }
    }
}
