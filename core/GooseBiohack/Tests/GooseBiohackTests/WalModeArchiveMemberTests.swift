import Foundation
import GRDB
@testable import GooseBiohack
import StrandCore
import Testing
import WhoopStore

// A journal member in WAL mode (header bytes 18-19 = 2) with no `-wal` and no `-shm` beside it, as a restore unpacks it.
// A read-only connection to such a file must open or create its `-shm`; where it cannot, SQLite answers SQLITE_CANTOPEN
// (code 14). The read-only checks of a restore must still read it, and must leave the member's bytes as the archive held them.

/// A synthetic WAL-mode journal holding one dose: written through the store (a WAL pool), checkpointed into the main file,
/// then left without sidecars.
func makeWalModeJournal(_ path: String) async throws {
    let store = try SqliteBiohackStore(path: path, zone: .utc, clock: fixedClock)
    try await store.logDose(try makeDose("wal-dose"))
    try await store.writer.writeWithoutTransaction { db in try db.execute(sql: "PRAGMA wal_checkpoint(TRUNCATE)") }
    try await store.close()
    for suffix in ["-wal", "-shm"] { try? FileManager.default.removeItem(atPath: path + suffix) }
}

/// A `-shm` SQLite can neither create nor open (a dangling link; SQLite opens it with `O_NOFOLLOW`): the condition a
/// read-only connection meets when the `-shm` is missing and cannot be created.
private func blockSharedMemory(of path: String) throws {
    try FileManager.default.createSymbolicLink(atPath: path + "-shm", withDestinationPath: path + "-nowhere")
}

/// An archive shaped as the Android app writes it: StrandCore `CoreBackup.export` (`platform: "android"`, the core's own
/// compacted snapshot) with the journal and `goose_prefs.json` as extra files and the journal digest in the host settings.
func makeAndroidShapedArchive(journal: String, in dir: URL, to archive: String) async throws -> String {
    let digest = try Sha256.hex(fileAtPath: journal)
    let extras = dir.appendingPathComponent("android-extras", isDirectory: true)
    try FileManager.default.createDirectory(at: extras, withIntermediateDirectories: true)
    let prefs = extras.appendingPathComponent(NoopBakArchive.prefsEntry)
    try Data(try #require(GooseBackupPrefsCodec.encode([:], journalDigest: digest)).utf8).write(to: prefs)
    let corePath = dir.appendingPathComponent("android-core.sqlite").path
    let core = try await WhoopStore(path: corePath)
    let result = await CoreBackup.export(
        store: core, dbPath: corePath, to: archive, scratch: dir.appendingPathComponent("android-scratch").path,
        appVersion: "test", appBuild: "1", hostSettings: Data(#"{"gooseDoseJournalSha256":"\#(digest)"}"#.utf8),
        extraFiles: [NoopBakArchive.journalEntry: URL(fileURLWithPath: journal), NoopBakArchive.prefsEntry: prefs],
        platform: "android")
    try core.close()
    #expect(result == .done)
    return digest
}

@Test func readOnlyChecksReadAWalModeJournalWhoseSharedMemoryCannotBeCreated() async throws {
    try await withScratch { dir in
        let journal = dir.path("goose_biohack.sqlite")
        try await makeWalModeJournal(journal)
        #expect(NoopBakArchive.isWalModeFile(journal))
        try blockSharedMemory(of: journal)
        let before = try Sha256.hex(fileAtPath: journal)
        let listing = try FileManager.default.contentsOfDirectory(atPath: dir.url.path).sorted()

        // What the checks did before: a plain read-only connection fails with SQLITE_CANTOPEN.
        let probe = dir.path("probe.sqlite")
        try FileManager.default.copyItem(atPath: journal, toPath: probe)
        try blockSharedMemory(of: probe)
        var readOnly = Configuration()
        readOnly.readonly = true
        var refusal: ResultCode?
        do {
            let q = try DatabaseQueue(path: probe, configuration: readOnly)
            defer { try? q.close() }
            _ = try await q.read { db in try Int.fetchOne(db, sql: "PRAGMA user_version") }
        } catch let error as DatabaseError {
            refusal = error.resultCode
        }
        #expect(refusal == .SQLITE_CANTOPEN)
        for name in ["probe.sqlite", "probe.sqlite-shm", "probe.sqlite-wal"] { try? FileManager.default.removeItem(atPath: dir.path(name)) }

        // Now: both checks read the journal.
        #expect(try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: journal) == false)
        #expect(throws: Never.self) { try NoopBakArchive.validateJournal(atPath: journal) }
        // The member was never opened: same bytes, still WAL mode, and no copy or sidecar left beside it.
        #expect(try Sha256.hex(fileAtPath: journal) == before)
        #expect(NoopBakArchive.isWalModeFile(journal))
        #expect(try FileManager.default.contentsOfDirectory(atPath: dir.url.path).sorted() == listing)
    }
}

@Test func anAndroidShapedArchiveWithAWalModeJournalVerifies() async throws {
    try await withScratch { dir in
        let journal = dir.path("wal-journal.sqlite")
        try await makeWalModeJournal(journal)
        let archive = dir.path("android.noopbak")
        let digest = try await makeAndroidShapedArchive(journal: journal, in: dir.url, to: archive)
        // The `-shm` the unpacked journal would need cannot be created.
        let into = dir.path("restore")
        let extras = into + "/" + NoopBakArchive.restoredExtrasName
        try FileManager.default.createDirectory(atPath: extras, withIntermediateDirectories: true)
        try blockSharedMemory(of: extras + "/" + NoopBakArchive.journalEntry)

        #expect(try NoopBakArchive.validate(archiveAt: archive, into: into, allowOversize: false))
        let staged = extras + "/" + NoopBakArchive.journalEntry
        #expect(try Sha256.hex(fileAtPath: staged) == digest)
        #expect(NoopBakArchive.isWalModeFile(staged))
        #expect(try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: staged) == false)
    }
}

@Test func validateReportsTheStepAndSQLiteCodesOfAFailureAndThrowsTheSameError() async throws {
    try await withScratch { dir in
        // A journal member that is not a database (synthetic bytes).
        let journal = dir.path("not-a-journal.sqlite")
        try Data(repeating: 0x41, count: 4_096).write(to: URL(fileURLWithPath: journal))
        let archive = dir.path("broken.noopbak")
        _ = try await makeAndroidShapedArchive(journal: journal, in: dir.url, to: archive)

        var reported: [NoopBakArchive.StepFailure] = []
        #expect(throws: NoopBakArchive.ArchiveError.failed("The dose journal could not be read.")) {
            try NoopBakArchive.validate(archiveAt: archive, into: dir.path("restore"), allowOversize: false,
                                        onFailure: { reported.append($0) })
        }
        var expected = NoopBakArchive.StepFailure(step: .validateJournal, member: NoopBakArchive.journalEntry, error: nil)
        expected.resultCode = 26  // SQLITE_NOTADB
        expected.extendedResultCode = 26
        #expect(reported == [expected])
    }
}
