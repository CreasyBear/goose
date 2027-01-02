import Foundation
import GooseAppState
import GooseBiohack
import Testing
import WhoopStore
@testable import GooseiOS

/// The `utcOffsetSeconds` an iPhone dose is saved with: the phone's offset at the dose's own instant, on every path that
/// writes one, so a dose keeps the clock time it was taken at wherever and whenever it is read.
@Suite(.serialized)
struct DoseCaptureOffsetTests {
    /// A due slot as the snapshot hands it to `take` (the type's memberwise init is internal to `GooseAppState`).
    private static func slot(at scheduledEpochSec: Int64, day: String) throws -> GooseDueCheckIn {
        let json = """
            {"slotKey":"sched:s1:\(day)","scheduleId":"s1","compoundId":"caffeine","doseAmount":100,"doseUnit":"MG",\
            "scheduledEpochSec":\(scheduledEpochSec),"stepIndex":0,"isWeeklyOrMultiDay":false}
            """
        return try JSONDecoder().decode(GooseDueCheckIn.self, from: Data(json.utf8))
    }

    @Test func aDoseTakenFromADueSlotCarriesThePhonesOffsetAtItsInstant() async throws {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("goose-slot-offset-\(UUID().uuidString)",
                                                                                 isDirectory: true)
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmp) }
        let corePath = tmp.appendingPathComponent("whoop_core.sqlite").path
        let journalPath = tmp.appendingPathComponent("biohack.sqlite").path
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: corePath) },
            openBiohack: {
                try SqliteBiohackStore(path: journalPath, zone: .timeZone(.gmt), clock: { 1_796_083_200 },
                                       observesSuspensionNotifications: false)
            },
            offloadLedger: GooseOffloadLedger { tmp.appendingPathComponent("revision.json") })
        let at: Int64 = 1_796_112_000  // 2026-12-01 08:00 UTC
        // Due for hours in every zone, so the core finds it open wherever the test runs.
        try await coordinator.withJournal { journal, _ in
            try await journal.upsertSchedule(try DoseSchedule(id: "s1", compoundId: "caffeine", startEpochSec: at - 3 * 86_400, steps: [
                TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: 30, targetLocalMin: 4 * 60),
            ]))
        }
        let day = DoseDueSlots.logicalDay(nowSec: at, zone: .timeZone(.autoupdatingCurrent)).description
        let slot = try Self.slot(at: at, day: day)

        let shown = ShownDose(compoundId: "caffeine", amount: 100, unit: .mg, route: .oral, formulation: .immediateRelease, dueAtSec: nil)
        let taken = try await coordinator.takeDue([slot], shown: [slot.slotKey: shown], atMs: at * 1_000)
        let id = try #require(taken.doseIds.first)
        // Read through the coordinator's own open store: a reopen would run the open-time back-fill and stamp the dose
        // there, which is what this test must not mistake for a stamp at write time.
        let saved = try await coordinator.withJournal { journal, _ in try await journal.getDoseById(id) }

        let phone = TimeZone.autoupdatingCurrent.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(at)))
        #expect(saved?.externalRefId == slot.slotKey)
        #expect(saved?.utcOffsetSeconds == phone)
    }

    /// A dose an older build archived without `utcOffsetSeconds`: the restore keeps it as it is. The phone can be anywhere when it restores, and
    /// its zone in the dose would be read as the place where it was taken. The page says "time zone not recorded".
    @Test func anArchivedDoseWithoutATimeZoneGetsNoneFromTheRestore() async throws {
        let s = try GooseBackupExportTests.Scratch()
        try await GooseImportServiceTests.seed(s, id: "src")
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        let takenAt: Int64 = 1_793_664_000  // 2026-11-03 00:00 UTC = 08:00 Perth
        let payload = #"{"id":"perth-0800","compoundId":"caffeine","compoundName":"Caffeine","doseMg":100,"takenAtEpochSec":1793664000,"halfLifeHours":5}"#
        let journal = try s.journal()
        // Written past the store's own writers (which stamp), as an older build left it.
        try await journal.writer.write { db in
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, compound_id) VALUES (?, ?, ?, 100.0, 'caffeine')",
                           arguments: ["perth-0800", takenAt, payload])
        }
        let staged = try await GooseBackupExportTests.stage(s, journal: journal)
        try await journal.close()
        let archived = try GooseBackupExportTests.rows(
            GooseBackupExportTests.unpack(staged, into: s.root.appendingPathComponent("rx"))
                .appendingPathComponent("restored-extras/goose_biohack.sqlite").path,
            "SELECT payload FROM dose_logs WHERE id = 'perth-0800'")
        #expect(archived == [[payload]])

        let scratch = s.root.appendingPathComponent("restore-scratch", isDirectory: true)
        try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
        let prepared = try await GooseArchiveRestore.prepare(staged.url, in: scratch, zone: .timeZone(perth))

        // Nor does a later open give it one.
        let restored = try SqliteBiohackStore(path: prepared.journal.path, zone: .utc, clock: { 0 },
                                              observesSuspensionNotifications: false)
        let dose = try await restored.getDoseById("perth-0800")
        try await restored.close()
        #expect(dose?.takenAtEpochSec == takenAt && dose?.utcOffsetSeconds == nil && dose?.timeZoneNote == "time zone not recorded")
    }
}
