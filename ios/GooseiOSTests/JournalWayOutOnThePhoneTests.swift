import Foundation
import GooseAppState
import GooseBiohack
import Testing
import WhoopStore
@testable import GooseiOS

/// The iPhone's half of the way out of a journal that stays shut (`GooseStoreCoordinator.wayOut`), on real files: it never needs
/// the journal open, nothing is stored meanwhile, and what does not read the journal goes on. Made-up records.
@MainActor
@Suite(.serialized)
struct JournalWayOutOnThePhoneTests {
    typealias Fixtures = GooseBackupExportTests

    @Test func aShutJournalStoresNothingOffersNothingToTakeAndComesBackFromABackup() async throws {
        let phone = try Fixtures.Scratch()
        let journalFile = URL(fileURLWithPath: phone.journalPath), coreFile = URL(fileURLWithPath: phone.corePath)
        try await Fixtures.withCore(phone.corePath) { core in
            try #require(try await core.saveFoodLogEntries([Fixtures.meal("meal", at: 1_793_725_800, day: "2026-11-03", kcal: 640, created: 1_793_726_000)]))
        }
        let journal = try phone.journal()
        try await journal.logDose(try Fixtures.dose("in-the-backup", "l_theanine", 200, .mg, at: 1_792_498_500))
        let backup = try await Fixtures.stage(phone, journal: journal).url
        try await journal.close()

        // While Goose is closed, the file is damaged.
        let shut = Data(repeating: 0x41, count: 4_096)
        for suffix in ["-wal", "-shm"] { try? FileManager.default.removeItem(atPath: phone.journalPath + suffix) }
        try shut.write(to: journalFile)
        let paths = GooseArchiveRestore.Paths(core: coreFile, journal: journalFile)
        // Pin the coordinator clock 1 day after Scratch.journal()'s 2026-12-01 clock so kept copies stay inside the 30-day window.
        let clock = Date(timeIntervalSince1970: 1_796_169_600)
        let goose = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: phone.corePath) },
                                          openBiohack: { try phone.journal() },
                                          offloadLedger: GooseOffloadLedger { phone.root.appendingPathComponent("revision.json") },
                                          clock: { clock })
        func meals() async throws -> [String] {
            try await goose.withStrapStore { core, _ in try await core.foodLogEntries(from: "0001-01-01", to: "9999-12-31").map(\.id) }
        }

        guard case .journalShut(let hold) = await goose.resolvedLiveDataPresence() else {
            Issue.record("a damaged journal is not known to be shut")
            return
        }
        #expect(try await meals() == ["meal"])
        do {
            _ = try await goose.log(GooseDoseRecord(id: "while-shut", compoundId: "caffeine", amount: 100, unit: .mg,
                                                    takenAtEpochSec: 1_793_725_800))
            Issue.record("a dose was stored while the journal was shut")
        } catch { #expect(GooseJournalController.reason(error) == hold.message) }

        let suite = "goose.tests.shut.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
        try GooseDosePrefs(defaults: defaults, directory: phone.root).setNativeAvailable(true)
        let widget = GooseWidgetActionRunner(storeDirectory: phone.root, prefs: GooseDosePrefs(defaults: defaults))
        let drawn = try #require(await widget.snapshot())
        #expect(drawn.headline == hold.outsideTitle && drawn.takeable == nil && drawn.due.isEmpty && drawn.undo == nil)
        #expect(await widget.take(scheduleId: "any", dayIso: "2026-11-03", card: nil) == nil)

        guard case .toSave(let files) = await goose.wayOut(.askWhatToSave, paths: paths) else {
            Issue.record("the journal file cannot be saved")
            return
        }
        #expect(files.paths.first == phone.journalPath)
        guard case .offer = await goose.wayOut(.check(backup), paths: paths) else {
            Issue.record("the backup was not offered")
            return
        }
        #expect(try Data(contentsOf: journalFile) == shut)  // nothing is replaced before the user says yes
        guard case .restored = await goose.wayOut(.restore, paths: paths) else {
            Issue.record("the backup was not restored")
            return
        }
        #expect(await goose.wayOut(.open, paths: paths) == .opened)
        #expect(try await goose.withJournal { journal, _ in try await journal.listAllDoses().map(\.id) } == ["in-the-backup"])
        #expect(try await meals() == ["meal"])
        let kept = try SqliteBiohackStore.journalCopies(beside: phone.journalPath).filter(\.didNotOpen)
        #expect(try kept.map { try Data(contentsOf: URL(fileURLWithPath: $0.path)) } == [shut])
    }

    /// From the Backup page: the journal is open, and the app goes on with the kept one and keeps the one that was in use.
    @Test func goingBackToAKeptJournalClosesTheOpenOneFirst() async throws {
        let phone = try Fixtures.Scratch()
        try await Fixtures.withCore(phone.corePath) { _ in }
        let journal = try phone.journal()
        try await journal.logDose(try Fixtures.dose("early", "l_theanine", 200, .mg, at: 1_792_498_500))
        _ = try await journal.importBackupJson(try await journal.exportVault(nowMs: 1_792_500_000_000).json)  // which keeps the journal first
        try await journal.logDose(try Fixtures.dose("since", "l_theanine", 200, .mg, at: 1_792_599_000))
        try await journal.close()
        let kept = try #require(try SqliteBiohackStore.journalCopies(beside: phone.journalPath).first)

        let paths = GooseArchiveRestore.Paths(core: URL(fileURLWithPath: phone.corePath), journal: URL(fileURLWithPath: phone.journalPath))
        // Pin the coordinator clock 1 day after Scratch.journal()'s 2026-12-01 clock so `.beforeVault` stays inside the 30-day window
        // and `.beforeGoingBack` sorts newest-first ahead of it regardless of the host wall clock.
        let clock = Date(timeIntervalSince1970: 1_796_169_600)
        let goose = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: phone.corePath) },
                                          openBiohack: { try phone.journal() },
                                          offloadLedger: GooseOffloadLedger { phone.root.appendingPathComponent("revision.json") },
                                          clock: { clock })
        func doses() async throws -> Set<String> {
            try await goose.withJournal { journal, _ in try await Set(journal.listAllDoses().map(\.id)) }
        }
        let initialDoses = try await doses()
        #expect(initialDoses == ["early", "since"])
        guard case .offer = await goose.wayOut(.checkKept(kept.path), paths: paths) else {
            Issue.record("the kept journal was not offered")
            return
        }
        let checkedDoses = try await doses()
        #expect(checkedDoses == ["early", "since"])
        guard case .restored = await goose.wayOut(.restore, paths: paths) else {
            Issue.record("the kept journal was not put back")
            return
        }
        let restoredDoses = try await doses()
        #expect(restoredDoses == ["early"])
        #expect(try SqliteBiohackStore.journalCopies(beside: phone.journalPath).map(\.kind) == [.beforeGoingBack, .beforeVault])
    }
}
