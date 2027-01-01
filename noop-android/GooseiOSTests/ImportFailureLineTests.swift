import Foundation
import GooseBiohack
import StrandCore
import Testing
import WhoopStore
@testable import GooseiOS

/// The one `GooseImportFailure` line a failed archive restore writes to the app's log: the fixed fields, in order, and
/// nothing else (no row, value, path or device identifier). Synthetic data only.
@Suite(.serialized)
struct ImportFailureLineTests {
    private final class Lines: @unchecked Sendable {
        // @unchecked: `values` is only read and written under `lock`.
        private let lock = NSLock()
        private var values: [String] = []
        func append(_ line: String) { lock.withLock { values.append(line) } }
        var all: [String] { lock.withLock { values } }
    }

    @Test func aRestoreThatFailsWritesOneLineNamingItsStepAndSQLitesCodesOnly() async throws {
        let s = try GooseBackupExportTests.Scratch()
        let fm = FileManager.default
        // An archive whose journal member is not a database: the restore fails at validate-journal with SQLITE_NOTADB.
        let corePath = s.root.appendingPathComponent("src-core.sqlite").path
        try await GooseBackupExportTests.withCore(corePath) { _ in }
        let extras = s.root.appendingPathComponent("broken-extras", isDirectory: true)
        try fm.createDirectory(at: extras, withIntermediateDirectories: true)
        try Data(repeating: 0x41, count: 4_096).write(to: extras.appendingPathComponent(NoopBakArchive.journalEntry))
        let archive = s.root.appendingPathComponent("broken-journal.noopbak")
        try NoopBakArchive.writeArchive(coreDatabasePath: corePath, extrasDirectory: extras.path,
                                        manifestJSON: BackupArchive.manifestJSON(appVersion: "test", appBuild: "1", platform: "android"),
                                        settingsJSON: nil, to: archive.path, scratchDirectory: s.root.path)

        let lines = Lines()
        let coordinator = GooseImportServiceTests.coordinator(s)
        let destination = GooseArchiveRestore.Paths(core: URL(fileURLWithPath: s.corePath), journal: URL(fileURLWithPath: s.journalPath))
        await #expect(throws: NoopBakArchive.ArchiveError.failed("The dose journal could not be read.")) {
            _ = try await coordinator.importFile(archive, allowReplacement: true, paths: destination,
                                                 scratchRoot: s.root, diagnostic: { lines.append($0) })
        }

        #expect(lines.all == [
            #"GooseImportFailure step=validate-journal member=goose_biohack.sqlite rc=26 xrc=26 sqlite="file is not a database" journal=- core=-"#,
        ])
        #expect(!(lines.all.first ?? "").contains(s.root.path))
    }

    /// A failure late in `prepare` reports each member's header as the archive had it, not the staged file as the restore
    /// left it (the core is switched to rollback mode, then reopened by a WAL pool, before the journal check).
    @Test func aLatePrepareFailureReportsTheHeadersTheArchiveHad() async throws {
        let s = try GooseBackupExportTests.Scratch()
        let fm = FileManager.default
        // A journal holding an unfinished food write (synthetic), written as the exporters write it: VACUUM INTO, 1/1.
        let live = s.root.appendingPathComponent("live-journal.sqlite").path
        let store = try SqliteBiohackStore(path: live, zone: .utc, clock: { 1_796_083_200 }, observesSuspensionNotifications: false)
        try await store.writer.write { db in
            try db.execute(sql: #"INSERT INTO pk_intake_recovery (id, payload) VALUES ('food_sync_x', '{"kind":"other"}')"#)
        }
        let journal = s.root.appendingPathComponent(NoopBakArchive.journalEntry).path
        #expect(try await store.snapshotTo(journal))
        try await store.close()
        // Today's Android exporter (a VACUUM INTO core, 1/1), with no journal digest claimed.
        let archive = s.root.appendingPathComponent("unfinished.noopbak")
        let exported = try await GooseBackupExportTests.withCore(s.corePath) { core in
            await CoreBackup.export(store: core, dbPath: s.corePath, to: archive.path,
                                    scratch: s.root.appendingPathComponent("export-scratch").path,
                                    appVersion: "test", appBuild: "1",
                                    extraFiles: [NoopBakArchive.journalEntry: URL(fileURLWithPath: journal)], platform: "android")
        }
        #expect(exported == .done)

        let scratch = s.root.appendingPathComponent("restore-scratch", isDirectory: true)
        try fm.createDirectory(at: scratch, withIntermediateDirectories: true)
        let failures = GooseImportFailure.Recorder()
        await #expect(throws: GooseArchiveRestore.Failure.self) {
            _ = try await GooseArchiveRestore.prepare(archive, in: scratch, failures: failures)
        }
        let recorded = try #require(failures.recorded)
        let line = GooseImportFailure(recorded, restoreDirectory: scratch.appendingPathComponent("restore", isDirectory: true)).line
        #expect(line == #"GooseImportFailure step=unfinished-food-write member=goose_biohack.sqlite rc=- xrc=- sqlite="-" journal=1/1 core=1/1"#)
    }

    @Test func theLineCarriesOnlyFixedNamesCodesAndHeaders() {
        let restore = URL(fileURLWithPath: "/nonexistent-goose-restore", isDirectory: true)
        // A bloodwork attachment's own file name is never printed; a missing code or header prints as `-`.
        let attachment = GooseImportFailure(NoopBakArchive.StepFailure(step: .unzip, member: "my-lab-report.pdf", error: nil),
                                            restoreDirectory: restore)
        #expect(attachment.line == #"GooseImportFailure step=unzip member=- rc=- xrc=- sqlite="-" journal=- core=-"#)

        var cantOpen = NoopBakArchive.StepFailure(step: .unfinishedFoodWrite, member: NoopBakArchive.journalEntry, error: nil,
                                                  headers: [NoopBakArchive.journalEntry: [2, 2], NoopBakArchive.coreEntry: [1, 1]])
        cantOpen.resultCode = 14
        cantOpen.extendedResultCode = 14
        #expect(GooseImportFailure(cantOpen, restoreDirectory: restore).line
                == #"GooseImportFailure step=unfinished-food-write member=goose_biohack.sqlite rc=14 xrc=14 sqlite="unable to open database file" journal=2/2 core=1/1"#)

        // Every step prints by its fixed name.
        #expect(NoopBakArchive.RestoreStep.allCases.map(\.rawValue) == [
            "unzip", "prepare", "validate-journal", "journal-digest", "food-cut-journal", "food-cut-core", "food-cut-compare",
            "pair-check", "unfinished-food-write", "install",
        ])
    }
}
