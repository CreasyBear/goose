import CryptoKit
import Darwin
import Foundation
import GooseBiohack
import GRDB
import StrandCore
import StrandImport
import WhoopStore

extension GooseStoreCoordinator {
    enum ImportReceipt: Sendable {
        case imported(ImportSummary, changedRows: Int)
        case restored
        /// A vault joined the dose journal. What was in it stays, so nothing is asked first.
        case vault(BiohackRestoreSummary)
    }

    /// The caller must confirm full replacement before passing allowReplacement. A failed archive restore writes one
    /// `GooseImportFailure` line to `diagnostic` (the app's log) before the error is thrown.
    func importFile(_ source: URL, allowReplacement: Bool = false, expectedWriter: UInt64? = nil,
                    onReplacement: @escaping @MainActor @Sendable () -> Void = {},
                    paths: GooseArchiveRestore.Paths? = nil, scratchRoot: URL = FileManager.default.temporaryDirectory,
                    afterCoreSwap: @escaping @Sendable () throws -> Void = {},
                    diagnostic: @escaping @Sendable (String) -> Void = { GooseHost.diagnostic($0) }) async throws -> ImportReceipt {
        let initialWriter = await admission.generation
        let confirmed = expectedWriter ?? initialWriter
        let scratch = try GooseImportService.scratch(in: scratchRoot)
        defer { try? FileManager.default.removeItem(at: scratch) }
        let copy = try GooseImportService.stage(source, in: scratch)
        switch try GooseImportService.preflight(copy, in: scratch) {
        case .backup:
            guard allowReplacement else {
                throw GooseArchiveRestore.Failure.confirmReplacement(
                    withoutDoses: NoopBakArchive.dosesLeftOut(ofArchiveAt: copy.path, scratch: scratch))
            }
            let failures = GooseImportFailure.Recorder()
            let resolvedPaths: GooseArchiveRestore.Paths
            do {
                resolvedPaths = try paths ?? GooseArchiveRestore.Paths.standard()
                let prepared = try await GooseArchiveRestore.prepare(copy, in: scratch, phoneCore: resolvedPaths.core, failures: failures)
                // Ensure the normal stores exist before they are quiesced, including on a clean install.
                try await withBothStores(.archiveImport) { core, _, _ in
                    guard core.databasePath == resolvedPaths.core.path else { throw GooseArchiveRestore.Failure.wrongStore }
                }
                _ = try await quiesceAndReopenForRestore(
                    expectedWriter: confirmed,
                    lockDirectory: resolvedPaths.journal.deletingLastPathComponent(),
                    decideRecovery: { try GooseArchiveRestore.recoverDecision(resolvedPaths) },
                    reconcileUncertain: { try GooseArchiveRestore.recoverBeforeOpen(resolvedPaths) },
                    commit: { try GooseArchiveRestore.commitStores(resolvedPaths) },
                    settle: { _ = try GooseArchiveRestore.finish(resolvedPaths, expectedOperationID: $0) },
                    onReplacement: onReplacement
                ) {
                    try GooseArchiveRestore.swap(prepared, into: resolvedPaths, afterCoreSwap: afterCoreSwap)
                }
            } catch let failure as GooseArchiveRestore.Failure where failure.afterCommit {
                throw failure
            } catch {
                // `prepare` records every failure of its own, so one it did not record is the install's: resolving the live
                // stores' paths, the live-store check, quiesce or the swap.
                let failure = failures.recorded ?? NoopBakArchive.StepFailure(step: .install, member: nil, error: error)
                diagnostic(GooseImportFailure(failure, restoreDirectory: scratch.appendingPathComponent("restore", isDirectory: true)).line)
                throw error
            }
            return .restored
        case .vault(let json):
            do {
                return .vault(try await withJournal(.archiveImport) { journal, _ in try await journal.importBackupJson(json) })
            } catch is BiohackBackupError {
                throw GooseImportService.Failure.invalid
            }
        case let input:
            let rows = scratch.appendingPathComponent("rows.sqlite")
            let summary = try await GooseImportService.prepareRows(input, into: rows)
            let changed = try await withStrapStore(.archiveImport) { core, generation in
                let changed = try await GooseImportService.persist(rows, into: core)
                if changed > 0 {
                    try await self.markExternalAnalysisDirty(whoop: core)
                    await self.onStoreCommitted(generation: generation)
                }
                return changed
            }
            return .imported(summary, changedRows: changed)
        }
    }
}

/// One technical line about a failed archive restore, for the app's own log, so the gate can place a failure without
/// opening the archive or any store. Format (one line, fields in this order, `-` for a missing value):
///
///     GooseImportFailure step=<step> member=<name> rc=<int> xrc=<int> sqlite="<text>" journal=<b18>/<b19> core=<b18>/<b19>
///
/// `step` is a fixed name (`NoopBakArchive.RestoreStep`); `member` is one of the archive's fixed member names; `rc`/`xrc`
/// are SQLite's result and extended result codes; `sqlite` is SQLite's own text for the code (`sqlite3_errstr`, which names
/// no file and no statement); `journal`/`core` are header bytes 18 and 19 of the staged members (1 rollback, 2 WAL). Never a
/// row, a value, a path or a device identifier.
struct GooseImportFailure: Equatable, Sendable {
    static let prefix = "GooseImportFailure"
    /// The member names a line may carry. Anything else (a bloodwork attachment's own file name) prints as `-`.
    static let memberNames: Set<String> = [NoopBakArchive.journalEntry, NoopBakArchive.coreEntry, NoopBakArchive.prefsEntry,
                                           NoopBakArchive.manifestEntry, NoopBakArchive.settingsEntry,
                                           NoopBakArchive.linkLedgerEntry, NoopBakArchive.defaultsEntry]

    var failure: NoopBakArchive.StepFailure
    var journalHeader: [UInt8]?
    var coreHeader: [UInt8]?

    /// Each member's header as `validate` read it when it unpacked the member, else the staged file as it is now.
    init(_ failure: NoopBakArchive.StepFailure, restoreDirectory: URL) {
        self.failure = failure
        let journal = restoreDirectory.appendingPathComponent(NoopBakArchive.restoredExtrasName)
            .appendingPathComponent(NoopBakArchive.journalEntry)
        let core = restoreDirectory.appendingPathComponent(NoopBakArchive.coreEntry)
        journalHeader = failure.headers[NoopBakArchive.journalEntry] ?? NoopBakArchive.headerVersions(journal.path)
        coreHeader = failure.headers[NoopBakArchive.coreEntry] ?? NoopBakArchive.headerVersions(core.path)
    }

    var line: String {
        func number(_ value: Int32?) -> String { value.map { String($0) } ?? "-" }
        func header(_ bytes: [UInt8]?) -> String { bytes.map { $0.map { String($0) }.joined(separator: "/") } ?? "-" }
        let member = failure.member.flatMap { Self.memberNames.contains($0) ? $0 : nil } ?? "-"
        let text = (failure.extendedResultCode ?? failure.resultCode).map { String(cString: sqlite3_errstr($0)) } ?? "-"
        return "\(Self.prefix) step=\(failure.step.rawValue) member=\(member) rc=\(number(failure.resultCode))"
            + " xrc=\(number(failure.extendedResultCode)) sqlite=\"\(text)\""
            + " journal=\(header(journalHeader)) core=\(header(coreHeader))"
    }

    /// The first failure a restore records. `prepare` runs off the coordinator, so the box is locked.
    final class Recorder: @unchecked Sendable {
        // @unchecked: `first` is only read and written under `lock`.
        private let lock = NSLock()
        private var first: NoopBakArchive.StepFailure?

        func record(_ failure: NoopBakArchive.StepFailure) { lock.withLock { if first == nil { first = failure } } }
        var recorded: NoopBakArchive.StepFailure? { lock.withLock { first } }
    }
}

enum GooseArchiveRestore {
    struct Paths: Sendable {
        let core: URL
        let journal: URL
        let defaultsSuiteName: String?
        let bloodworkDirectory: URL?
        /// Set on what came out of a backup that has no doses in it, or a journal without an entry. The ones on this phone then stay, as on
        /// Android.
        var journalStays = false

        init(core: URL, journal: URL, defaultsSuiteName: String? = nil, bloodworkDirectory: URL? = nil) {
            self.core = core
            self.journal = journal
            self.defaultsSuiteName = defaultsSuiteName
            self.bloodworkDirectory = bloodworkDirectory
        }

        var pending: URL {
            journal.deletingLastPathComponent().appendingPathComponent(GooseStoreFileLock.pendingName, isDirectory: true)
        }

        /// What is still to be put in place of a restore whose two stores are: the settings and the reports.
        var settled: URL {
            journal.deletingLastPathComponent().appendingPathComponent(GooseStoreFileLock.settledName, isDirectory: true)
        }

        var oldCore: URL {
            core.deletingLastPathComponent().appendingPathComponent(".goose-core-rollback")
        }

        /// Atomic versioned preferences backing file verified before defaults projection (`DC-DUR-006`).
        var durablePreferencesFile: URL {
            journal.deletingLastPathComponent().appendingPathComponent("goose-restored-preferences-v2.json")
        }

        static func standard() throws -> Paths {
            Paths(core: URL(fileURLWithPath: try StorePaths.defaultDatabasePath()),
                  journal: GooseStoreCoordinator.journalFile)
        }
    }

    enum RestorePhase: String, Codable, Equatable, Sendable {
        case prepared
        case commitUncertain
        case storesCommitted
        case settled
    }

    enum RecoveryDecision: Equatable, Sendable {
        case noRestoreStaged
        case rolledBackConfirmed
        case committedConfirmed(String)
        case uncertainCommit
    }

    struct SidecarOwed: Codable, Equatable, Hashable, Sendable {
        let kind: String
        let relativePath: String
        let sha256: String
    }

    struct SidecarReceipt: Codable, Equatable, Hashable, Sendable {
        let operationID: String
        let kind: String
        let sha256: String
    }

    struct OperationRecord: Codable, Equatable, Sendable {
        var schemaVersion: Int = 2
        var operationID: String
        var phase: RestorePhase
        var priorStoreRevision: UInt64?
        var intendedStoreRevision: UInt64?
        var priorCoreInode: UInt64? = nil
        var priorJournalInode: UInt64? = nil
        var intendedCoreInode: UInt64? = nil
        var intendedJournalInode: UInt64? = nil
        var coreFileName: String? = nil
        var journalFileName: String? = nil
        var sharesStoreDirectory: Bool? = nil
        var ledgerFileName: String?
        var hadLedger: Bool
        var sidecarsOwed: [SidecarOwed]
        var receipts: [SidecarReceipt]
        var chosenReportDestinations: [String: String]
        var settingsReport: BackupSettings.FieldReport?

        static let fileName = "restore-operation.json"
        static let legacySettledID = "legacy-settled"
        static let legacyPendingID = "legacy-pending"
    }

    struct Settlement: Equatable, Sendable {
        let operationID: String
        let settingsReport: BackupSettings.FieldReport
        let completedSidecars: Set<String>
        let pendingSidecars: Set<String>
    }

    private struct DurablePreferencesBacking: Codable, Equatable, Sendable {
        struct Entry: Codable, Equatable, Sendable {
            let operationID: String
            let kind: String
            let sha256: String
            let payloadBase64: String
        }
        var schemaVersion: Int = 2
        var entries: [String: Entry] = [:]
    }

    enum Failure: LocalizedError, Equatable {
        /// `withoutDoses` is why the doses of this phone stay, when they do.
        case confirmReplacement(withoutDoses: String?)
        case wrongStore, invalidCore, pending
        case sidecars(String)
        case operationMismatch(expected: String, found: String)
        case changedDestination(String)
        case committedPending(Settlement)
        case committedUnfinished

        var afterCommit: Bool {
            switch self {
            case .committedPending, .committedUnfinished, .changedDestination: true
            default: false
            }
        }

        var errorDescription: String? {
            switch self {
            case .confirmReplacement: "Confirm replacing the current stores with this backup."
            case .wrongStore: "The backup destination differs from the open store."
            case .sidecars(let context): "A database still has pending writes (\(context)). Try again after it closes."
            case .invalidCore: "The backup's core database is damaged or uses an unsupported schema."
            case .pending: "Goose needs to finish recovering an earlier restore."
            case .operationMismatch: "A different restore operation is still pending recovery."
            case .changedDestination: "A destination report changed while finishing the restore."
            case .committedPending, .committedUnfinished: "The backup stores are restored, and remaining settings or reports will finish on reopen."
            }
        }
    }

    /// `zone` is the phone's, for what an older journal keeps as a moment only and no dose tells the zone of, when the staged journal is
    /// opened below. A dose with no `utcOffsetSeconds` keeps none.
    ///
    /// `phoneCore` is the strap's store of this phone, for the strap that it follows. It is read only.
    ///
    /// `failures` gets the first step that failed (`GooseImportFailure`), in technical fields only; the error thrown is the
    /// same with or without it.
    static func prepare(_ archive: URL, in scratch: URL, zone: PkZone = .timeZone(.autoupdatingCurrent), phoneCore: URL? = nil,
                        failures: GooseImportFailure.Recorder? = nil) async throws -> Paths {
        let dir = scratch.appendingPathComponent("restore", isDirectory: true)
        var step = NoopBakArchive.RestoreStep.unzip
        var member: String?
        // Each staged member's header bytes 18-19 as the archive had it, read before this restore changes the file (the
        // core is switched to rollback mode below, then sealed): the `GooseImportFailure` line reports these.
        var headers: [String: [UInt8]] = [:]
        do {
            let hasJournal = try NoopBakArchive.validate(archiveAt: archive.path, into: dir.path,
                                                         allowOversize: false, requireCompletePair: false,
                                                         onFailure: { failures?.record($0) })
            let paths = Paths(core: dir.appendingPathComponent(NoopBakArchive.coreEntry),
                              journal: dir.appendingPathComponent(NoopBakArchive.restoredExtrasName)
                                .appendingPathComponent(NoopBakArchive.journalEntry))
            headers[NoopBakArchive.journalEntry] = NoopBakArchive.headerVersions(paths.journal.path)
            step = .prepare
            member = NoopBakArchive.coreEntry
            let coreScratch = dir.appendingPathComponent("core-restore-scratch", isDirectory: true)
            try FileManager.default.createDirectory(at: coreScratch, withIntermediateDirectories: true)
            defer { try? FileManager.default.removeItem(at: coreScratch) }
            let coreResult = CoreBackup.restore(
                from: archive.path,
                toDatabaseAt: paths.core.path,
                scratch: coreScratch.path,
                phonePath: phoneCore?.path,
                allowOversize: false,
                wantedExtraEntries: [NoopBakArchive.journalEntry, NoopBakArchive.linkLedgerEntry],
                applyExtraEntry: { _, _ in }
            )
            switch coreResult {
            case .imported: break
            case .tooLarge: throw GooseImportService.Failure.oversized
            case .failed: throw Failure.invalidCore
            default: throw Failure.invalidCore
            }
            // `BackupArchive.restore` copied the member here and opened it read-write only, which keeps its header.
            headers[NoopBakArchive.coreEntry] = NoopBakArchive.headerVersions(paths.core.path)
            let stagedSettings = dir.appendingPathComponent(NoopBakArchive.restoredSettingsName)
            let fallbackSettings = CoreBackup.restoredSettingsURL(scratch: coreScratch.path)
            if !FileManager.default.fileExists(atPath: stagedSettings.path),
               FileManager.default.fileExists(atPath: fallbackSettings.path) {
                try FileManager.default.copyItem(at: fallbackSettings, to: stagedSettings)
            }
            guard DatabaseIntegrity.quickCheckFailure(atPath: paths.core.path) == nil else { throw Failure.invalidCore }
            let expected = try await WhoopStore(path: ":memory:")
            defer { try? expected.close() }
            let expectedMigrations = try expected.appliedMigrationIdentifiers()
            let expectedTables = try await Set(expected.tableNames())
            let candidateMigrations = try restoredCoreMigrations(at: paths.core)
            guard !candidateMigrations.isEmpty, candidateMigrations.isSubset(of: expectedMigrations) else {
                throw Failure.invalidCore
            }
            let core = try await WhoopStore(path: paths.core.path)
            do {
                let tables = try await Set(core.tableNames())
                guard expectedTables.isSubset(of: tables) else { throw Failure.invalidCore }
                _ = try await core.foodLogEntries(from: "0001-01-01", to: "0001-01-01")
                try await core.checkpointWAL()
                try core.close()
            } catch {
                try? core.close()
                throw error
            }
            step = .unfinishedFoodWrite
            member = NoopBakArchive.journalEntry
            if hasJournal {
                guard try !NoopBakArchive.hasUnfinishedFoodWrite(journalAt: paths.journal.path) else {
                    throw Failure.sidecars("unfinished food entry")
                }
            } else {
                try FileManager.default.createDirectory(at: paths.journal.deletingLastPathComponent(),
                                                        withIntermediateDirectories: true)
            }
            step = .prepare
            member = NoopBakArchive.journalEntry
            let hasEntries = try hasJournal && NoopBakArchive.hasEntries(journalAt: paths.journal.path)
            let journal = try SqliteBiohackStore(path: paths.journal.path, zone: zone, clock: { 0 })
            do {
                _ = try await journal.listSchedules()
                _ = try await journal.listAllDoses()
                try await journal.close()
            } catch {
                try? await journal.close()
                throw error
            }
            step = .prepare
            member = nil
            try sealStandalone(paths)
            var prepared = paths
            prepared.journalStays = !hasEntries
            return prepared
        } catch {
            failures?.record(NoopBakArchive.StepFailure(step: step, member: member, error: error, headers: headers))
            throw error
        }
    }

    /// The migrations the restored core at `core` has applied, read through `WhoopStore.readOnly`. The restore owns that
    /// file: if its header says WAL (a core an older exporter wrote with the backup API), a read-only open with no `-shm`
    /// fails with SQLITE_CANTOPEN on Apple's SQLite (`DatabaseIntegrity`, #18), so it is switched to rollback mode first,
    /// as `sealStandalone` does before the install. An open failure is thrown as it is; a failed read is `invalidCore`.
    static func restoredCoreMigrations(at core: URL) throws -> Set<String> {
        try rollbackModeInPlace(core)
        let candidate = try WhoopStore.readOnly(path: core.path)
        do {
            let applied = try candidate.appliedMigrationIdentifiers()
            try candidate.close()
            return applied
        } catch {
            try? candidate.close()
            throw Failure.invalidCore
        }
    }

    /// Switches a WAL-mode file this restore owns to rollback mode in place, through a read-write connection (which can
    /// create the `-shm` a read-only one cannot). The switch checkpoints any `-wal`; no row changes. A rollback-mode file is
    /// left alone.
    private static func rollbackModeInPlace(_ file: URL) throws {
        guard NoopBakArchive.isWalModeFile(file.path) else { return }
        let queue = try DatabaseQueue(path: file.path)
        do {
            try queue.writeWithoutTransaction { db in _ = try String.fetchOne(db, sql: "PRAGMA journal_mode=DELETE") }
            try queue.close()
        } catch {
            try? queue.close()
            throw error
        }
    }

    @TaskLocal static var recoveringInsideRestore = false
    @TaskLocal static var restoreRevision: GooseOffloadLedger.RestoreRevision?

    private static let oldJournalName = "old-journal"

    private struct RevisionMarker: Codable {
        let ledgerFileName: String
        let priorStoreRevision: UInt64
        let intendedStoreRevision: UInt64
        let hadLedger: Bool

        static let name = "ledger-revision.json"
        static let image = "old-ledger"

        func ledger(in paths: Paths) throws -> URL {
            guard !ledgerFileName.isEmpty, ledgerFileName != ".", ledgerFileName != "..",
                  ledgerFileName == (ledgerFileName as NSString).lastPathComponent else { throw Failure.pending }
            return paths.pending.deletingLastPathComponent().appendingPathComponent(ledgerFileName)
        }
    }

    private static func revisionMarker(in paths: Paths) throws -> RevisionMarker? {
        let marker = paths.pending.appendingPathComponent(RevisionMarker.name)
        guard try exists(marker) else { return nil }  // restores staged by an earlier build
        return try JSONDecoder().decode(RevisionMarker.self, from: Data(contentsOf: marker))
    }

    /// Production openers call this before opening either database. The widget refuses a pending pair
    /// until the app can recover both halves.
    static func recoverDefaultStores() throws {
        guard !recoveringInsideRestore else { return }
        try recoverBeforeOpen(Paths.standard())
    }

    /// Acquires the exclusive store directory file lock BEFORE examining either `pending` or `settled` (`DC-DUR-004`).
    /// Rolls back only `prepared` operations (recording `takenBackKey` only then), blocks reopening on `.commitUncertain`
    /// until live pair and on-disk ledger revision agree, upgrades legacy `pending`/`settled` directories, rejects mismatched
    /// operation IDs, and resumes committed sidecar debt via throwing `finish`.
    static func recoverBeforeOpen(_ paths: Paths) throws {
        if recoveringInsideRestore { return try recoverBeforeOpenLocked(paths) }
        let lockDir = paths.journal.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: lockDir, withIntermediateDirectories: true)
        let lock = try GooseStoreFileLock(directory: lockDir, exclusive: true)
        defer { withExtendedLifetime(lock) {} }
        try recoverBeforeOpenLocked(paths)
    }

    /// Reconciles an uncertain restore directory when only `lockDirectory` was supplied to the legacy restore API.
    static func reconcileUncertainDirectory(_ lockDirectory: URL) throws {
        try FileManager.default.createDirectory(at: lockDirectory, withIntermediateDirectories: true)
        let lock = try GooseStoreFileLock(directory: lockDirectory, exclusive: true)
        defer { withExtendedLifetime(lock) {} }

        let pendingDir = lockDirectory.appendingPathComponent(GooseStoreFileLock.pendingName, isDirectory: true)
        let settledDir = lockDirectory.appendingPathComponent(GooseStoreFileLock.settledName, isDirectory: true)
        let record = (try? readOperationRecordIfPresent(in: settledDir))
            ?? (try? readOperationRecordIfPresent(in: pendingDir))
        if let record,
           record.sharesStoreDirectory == true,
           let coreName = record.coreFileName,
           let journalName = record.journalFileName {
            let resolved = Paths(
                core: lockDirectory.appendingPathComponent(coreName),
                journal: lockDirectory.appendingPathComponent(journalName)
            )
            try recoverBeforeOpenLocked(resolved)
            return
        }
        let defaultPaths = try Paths.standard()
        if defaultPaths.journal.deletingLastPathComponent().standardizedFileURL.path == lockDirectory.standardizedFileURL.path {
            try recoverBeforeOpenLocked(defaultPaths)
            return
        }
        throw Failure.pending
    }

    private static func recoverBeforeOpenLocked(_ paths: Paths) throws {
        let hasPending = try exists(paths.pending)
        let hasSettled = try exists(paths.settled)
        guard hasPending || hasSettled else { return }

        if hasPending, hasSettled {
            let pRec = try readOperationRecordIfPresent(in: paths.pending)
            let sRec = try readOperationRecordIfPresent(in: paths.settled)
            if let pID = pRec?.operationID, let sID = sRec?.operationID, pID != sID {
                throw Failure.operationMismatch(expected: sID, found: pID)
            }
            throw Failure.pending
        }

        if hasSettled {
            let record = try upgradeLegacySettledIfNeeded(paths)
            if try record.phase == .commitUncertain || exists(paths.oldCore) {
                try resolveUncertainCommitOrBlock(paths, record: record, markerDirectory: paths.settled)
                return
            }
            let hasPairExpectations = record.intendedCoreInode != nil
                || record.intendedJournalInode != nil
                || record.intendedStoreRevision != nil
            if hasPairExpectations {
                guard verifyLivePairAgreesWithIntended(paths, record: record, markerDirectory: paths.settled) else {
                    throw Failure.pending
                }
            }
            _ = try finish(paths, expectedOperationID: record.operationID)
            return
        }

        // `paths.pending` exists. Inspect its durable phase under the file lock before deciding rollback vs forward finish.
        if let record = try readOperationRecordIfPresent(in: paths.pending) {
            switch record.phase {
            case .commitUncertain:
                try resolveUncertainCommitOrBlock(paths, record: record, markerDirectory: paths.pending)
                return
            case .storesCommitted, .settled:
                guard verifyLivePairAgreesWithIntended(paths, record: record, markerDirectory: paths.pending) else {
                    throw Failure.pending
                }
                try promotePendingToSettled(paths, record: record)
                takenBackWasRead(paths.defaultsSuiteName.flatMap(UserDefaults.init(suiteName:)) ?? WidgetSnapshot.sharedDefaults())
                _ = try finish(paths, expectedOperationID: record.operationID)
                return
            case .prepared:
                break
            }
        }

        // Phase is `.prepared` (or legacy `pending` without `restore-operation.json`): roll back to pre-swap images.
        (paths.defaultsSuiteName.flatMap(UserDefaults.init(suiteName:)) ?? WidgetSnapshot.sharedDefaults()).set(true, forKey: takenBackKey)
        try rollbackPreparedStoresLocked(paths)
    }

    private static let takenBackKey = "goose.restoreTakenBack"

    /// The app died inside a restore, and a start since has put the data from before it back. The user asked for a backup and finds
    /// their old data, so the first page says it once (`GooseFormatter.restoreTakenBack`).
    static func wasTakenBack(_ defaults: UserDefaults = WidgetSnapshot.sharedDefaults()) -> Bool { defaults.bool(forKey: takenBackKey) }
    static func takenBackWasRead(_ defaults: UserDefaults = WidgetSnapshot.sharedDefaults()) { defaults.removeObject(forKey: takenBackKey) }

    /// Optional test seams allowing Gate fault-injection tests to fail directory sync, backing publication, or UserDefaults sync.
    nonisolated(unsafe) static var beforeCommitDirectorySyncHook: (() throws -> Void)?
    nonisolated(unsafe) static var preferencesDiskPublicationHook: ((URL) throws -> Void)?
    nonisolated(unsafe) static var defaultsSynchronizeHook: ((UserDefaults, String) throws -> Bool)?

    /// Hard links retain both pre-swap files without allocating a second database on rollback.
    /// Rejects any new operation while `pending`, `settled`, or unverified sidecar debt exists (`DC-DUR-001`),
    /// and syncs all staged descendants plus `prepared(operationID, priorRevision, intendedRevision, sidecarsOwed)`
    /// before either store rename (`DC-DUR-002`).
    static func swap(_ prepared: Paths, into live: Paths,
                     revision: GooseOffloadLedger.RestoreRevision? = restoreRevision,
                     afterCoreSwap: () throws -> Void) throws {
        try Task.checkCancellation()
        if try exists(live.settled) {
            _ = try upgradeLegacySettledIfNeeded(live)
            throw Failure.pending
        }
        guard try !exists(live.pending) else { throw Failure.pending }
        try sealStandalone(live)
        let fm = FileManager.default
        if prepared.journalStays {
            // Both stores are closed, so this is the whole journal. The meals are the backup's from now on, and the doses that meals give
            // are worked out from them again.
            try fm.removeItem(at: prepared.journal)
            try fm.copyItem(at: live.journal, to: prepared.journal)
            try SqliteBiohackStore.forgetMealDoses(inJournalAt: prepared.journal.path)
        }
        try sealStandalone(prepared)
        let operationUUID = UUID().uuidString.lowercased()
        let operation = live.pending.deletingLastPathComponent().appendingPathComponent(".goose-restore-\(operationUUID)", isDirectory: true)
        let newCore = temporaryNeighbor(live.core)
        let newJournal = temporaryNeighbor(live.journal)
        var marked = false
        defer {
            for disposable in [operation, newCore, newJournal] { try? fm.removeItem(at: disposable) }
            if !marked { try? fm.removeItem(at: live.oldCore) }
        }
        try fm.createDirectory(at: operation, withIntermediateDirectories: false)
        if try exists(live.oldCore) { try fm.removeItem(at: live.oldCore) }
        try fm.linkItem(at: live.core, to: live.oldCore)
        try fm.linkItem(at: live.journal, to: operation.appendingPathComponent(oldJournalName))
        var hadLedger = false
        if let revision {
            let ledgerDirectory = revision.file.deletingLastPathComponent().standardizedFileURL
            guard ledgerDirectory.path == live.pending.deletingLastPathComponent().standardizedFileURL.path,
                  try GooseOffloadLedger.storedRevision(at: revision.file) == revision.priorStoreRevision else {
                throw Failure.wrongStore
            }
            hadLedger = try exists(revision.file)
            if hadLedger {
                try fm.linkItem(at: revision.file, to: operation.appendingPathComponent(RevisionMarker.image))
                try sync(revision.file)
            }
            let marker = RevisionMarker(ledgerFileName: revision.file.lastPathComponent,
                                        priorStoreRevision: revision.priorStoreRevision,
                                        intendedStoreRevision: revision.intendedStoreRevision,
                                        hadLedger: hadLedger)
            let markerFile = operation.appendingPathComponent(RevisionMarker.name)
            try JSONEncoder().encode(marker).write(to: markerFile, options: .completeFileProtectionUntilFirstUserAuthentication)
            try sync(markerFile)
        }
        try fm.copyItem(at: prepared.core, to: newCore)
        try fm.copyItem(at: prepared.journal, to: newJournal)
        let preparedRoot = prepared.core.deletingLastPathComponent()
        let preparedExtras = prepared.journal.deletingLastPathComponent()
        let preparedSettings = preparedRoot.appendingPathComponent(NoopBakArchive.restoredSettingsName)
        if try exists(preparedSettings) {
            try fm.copyItem(at: preparedSettings,
                            to: operation.appendingPathComponent(NoopBakArchive.restoredSettingsName))
        }
        let preparedPrefs = preparedExtras.appendingPathComponent(NoopBakArchive.prefsEntry)
        if try exists(preparedPrefs) {
            try fm.copyItem(at: preparedPrefs, to: operation.appendingPathComponent(NoopBakArchive.prefsEntry))
        }
        let preparedBloodwork = preparedExtras.appendingPathComponent(NoopBakArchive.restoredBloodworkName, isDirectory: true)
        if try exists(preparedBloodwork) {
            try fm.copyItem(at: preparedBloodwork,
                            to: operation.appendingPathComponent(NoopBakArchive.restoredBloodworkName, isDirectory: true))
        }

        let manifest = try buildSidecarManifest(in: operation)
        let priorCoreInode = try fileInode(live.oldCore)
        let priorJournalInode = try fileInode(operation.appendingPathComponent(oldJournalName))
        let intendedCoreInode = try fileInode(newCore)
        let intendedJournalInode = try fileInode(newJournal)
        let sharesDir = live.core.deletingLastPathComponent().standardizedFileURL.path
            == live.journal.deletingLastPathComponent().standardizedFileURL.path
        let record = OperationRecord(
            operationID: operationUUID,
            phase: .prepared,
            priorStoreRevision: revision?.priorStoreRevision,
            intendedStoreRevision: revision?.intendedStoreRevision,
            priorCoreInode: priorCoreInode,
            priorJournalInode: priorJournalInode,
            intendedCoreInode: intendedCoreInode,
            intendedJournalInode: intendedJournalInode,
            coreFileName: live.core.lastPathComponent,
            journalFileName: live.journal.lastPathComponent,
            sharesStoreDirectory: sharesDir,
            ledgerFileName: revision?.file.lastPathComponent,
            hadLedger: hadLedger,
            sidecarsOwed: manifest,
            receipts: [],
            chosenReportDestinations: [:],
            settingsReport: nil
        )
        try writeOperationRecordAtomic(record, in: operation)
        try syncTree(operation)
        for file in [live.core, live.journal, newCore, newJournal, live.oldCore, live.oldCore.deletingLastPathComponent()] {
            try sync(file)
        }
        try Task.checkCancellation()
        try renameFile(operation, live.pending)
        marked = true
        try sync(live.pending.deletingLastPathComponent())
        try renameFile(newCore, live.core)
        try afterCoreSwap()
        try Task.checkCancellation()
        try renameFile(newJournal, live.journal)
        for directory in Set([live.core.deletingLastPathComponent(), live.journal.deletingLastPathComponent()]) {
            try sync(directory)
        }
        try Task.checkCancellation()
    }

    /// Single locked recovery decision (`DC-DUR-003`, `DC-DUR-004`):
    /// - Acquires `GooseStoreFileLock` unless `recoveringInsideRestore` already holds it.
    /// - Rolls back stores and on-disk ledger ONLY when durable phase is `.prepared` (or legacy pre-commit `pending`),
    ///   returning `.rolledBackConfirmed` only after every file and ledger restoration succeeds.
    /// - Never rolls back `.commitUncertain`, `.storesCommitted`, or `.settled`; retains the marker on `.commitUncertain`
    ///   (or any failed rollback / mismatched pair-vs-revision) and returns `.uncertainCommit`.
    static func recoverDecision(_ paths: Paths) throws -> RecoveryDecision {
        if recoveringInsideRestore {
            return try recoverDecisionLocked(paths)
        }
        let lockDir = paths.journal.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: lockDir, withIntermediateDirectories: true)
        let lock = try GooseStoreFileLock(directory: lockDir, exclusive: true)
        defer { withExtendedLifetime(lock) {} }
        return try recoverDecisionLocked(paths)
    }

    private static func recoverDecisionLocked(_ paths: Paths) throws -> RecoveryDecision {
        let hasPending = try exists(paths.pending)
        let hasSettled = try exists(paths.settled)
        if !hasPending && !hasSettled {
            return .noRestoreStaged
        }
        if hasPending && hasSettled {
            return .uncertainCommit
        }
        if hasSettled {
            guard let record = try? readOperationRecordIfPresent(in: paths.settled) else {
                return .uncertainCommit
            }
            if record.phase == .commitUncertain || ((try? exists(paths.oldCore)) ?? true) {
                return .uncertainCommit
            }
            guard verifyLivePairAgreesWithIntended(paths, record: record, markerDirectory: paths.settled) else {
                return .uncertainCommit
            }
            return .committedConfirmed(record.operationID)
        }

        // Only `paths.pending` exists.
        let record: OperationRecord?
        do {
            record = try readOperationRecordIfPresent(in: paths.pending)
        } catch {
            return .uncertainCommit
        }
        if let record, record.phase != .prepared {
            return .uncertainCommit
        }
        do {
            try rollbackPreparedStoresLocked(paths)
            return .rolledBackConfirmed
        } catch {
            return .uncertainCommit
        }
    }

    /// Rolls back a `.prepared` restore or throws `Failure.pending` if the operation has already crossed into
    /// `.commitUncertain` / `.storesCommitted` / `.settled` (`DC-DUR-003`, `DC-DUR-004`).
    static func recover(_ paths: Paths) throws {
        switch try recoverDecision(paths) {
        case .noRestoreStaged, .rolledBackConfirmed:
            return
        case .committedConfirmed, .uncertainCommit:
            throw Failure.pending
        }
    }

    private static func rollbackPreparedStoresLocked(_ paths: Paths) throws {
        let fm = FileManager.default
        let oldJournal = paths.pending.appendingPathComponent(oldJournalName)
        let oldLedger = paths.pending.appendingPathComponent(RevisionMarker.image)
        let revision = try revisionMarker(in: paths)
        guard try exists(paths.oldCore), try exists(oldJournal) else { throw Failure.pending }
        let ledger = try revision?.ledger(in: paths)
        if let revision, revision.hadLedger {
            guard try exists(oldLedger),
                  try GooseOffloadLedger.storedRevision(at: oldLedger) == revision.priorStoreRevision else {
                throw Failure.pending
            }
        }
        for (file, image) in [(paths.core, paths.oldCore), (paths.journal, oldJournal)] {
            for sidecar in sidecars(file) where try exists(sidecar) { try fm.removeItem(at: sidecar) }
            try restoreImage(image, to: file)
        }
        if let ledger, let revision {
            if revision.hadLedger {
                try restoreImage(oldLedger, to: ledger)
                guard try GooseOffloadLedger.storedRevision(at: ledger) == revision.priorStoreRevision else {
                    throw Failure.pending
                }
            } else if try exists(ledger) {
                try fm.removeItem(at: ledger)
                try sync(ledger.deletingLastPathComponent())
                guard try !exists(ledger) else { throw Failure.pending }
            }
        }
        try retirePreparedRollbackDirectory(paths)
    }

    private static func restoreImage(_ image: URL, to file: URL) throws {
        let fm = FileManager.default
        let temp = temporaryNeighbor(file)
        defer { try? fm.removeItem(at: temp) }
        try fm.linkItem(at: image, to: temp)
        try renameFile(temp, file)
        try sync(file.deletingLastPathComponent())
    }

    /// Transitions `paths.pending` (`prepared`) through `.commitUncertain` into `paths.settled` (`storesCommitted`)
    /// after both stores and the offload ledger verify (`DC-DUR-003`).
    /// If directory sync fails after commit marker write or rename, `.commitUncertain` and rollback images stay on disk
    /// so recovery blocks reopening until pair and ledger revision agree rather than reversing the ledger onto new stores.
    static func commitStores(_ paths: Paths) throws -> String {
        if try exists(paths.settled) {
            throw Failure.pending
        }
        guard try exists(paths.pending) else {
            throw Failure.pending
        }
        if let revision = try revisionMarker(in: paths) {
            let ledger = try revision.ledger(in: paths)
            guard try GooseOffloadLedger.storedRevision(at: ledger) == revision.intendedStoreRevision else {
                throw Failure.pending
            }
            try sync(ledger)
            try sync(ledger.deletingLastPathComponent())
        }

        var record: OperationRecord
        if let existing = try readOperationRecordIfPresent(in: paths.pending) {
            guard existing.phase == .prepared else { throw Failure.pending }
            record = existing
        } else {
            let manifest = try buildSidecarManifest(in: paths.pending)
            let rev = try revisionMarker(in: paths)
            record = OperationRecord(
                operationID: OperationRecord.legacyPendingID,
                phase: .prepared,
                priorStoreRevision: rev?.priorStoreRevision,
                intendedStoreRevision: rev?.intendedStoreRevision,
                coreFileName: paths.core.lastPathComponent,
                journalFileName: paths.journal.lastPathComponent,
                sharesStoreDirectory: paths.core.deletingLastPathComponent().standardizedFileURL.path
                    == paths.journal.deletingLastPathComponent().standardizedFileURL.path,
                ledgerFileName: rev?.ledgerFileName,
                hadLedger: rev?.hadLedger ?? false,
                sidecarsOwed: manifest,
                receipts: [],
                chosenReportDestinations: [:],
                settingsReport: nil
            )
        }

        record.phase = .commitUncertain
        try writeOperationRecordAtomic(record, in: paths.pending)
        try promotePendingToSettled(paths, record: record)
        takenBackWasRead(paths.defaultsSuiteName.flatMap(UserDefaults.init(suiteName:)) ?? WidgetSnapshot.sharedDefaults())
        return record.operationID
    }

    private static func promotePendingToSettled(_ paths: Paths, record: OperationRecord) throws {
        if try exists(paths.pending) {
            try renameFile(paths.pending, paths.settled)
        }
        try beforeCommitDirectorySyncHook?()
        try sync(paths.pending.deletingLastPathComponent())

        var committed = record
        committed.phase = .storesCommitted
        try writeOperationRecordAtomic(committed, in: paths.settled)
        try unlinkRollbackImages(in: paths.settled, oldCore: paths.oldCore)
    }

    private static func unlinkRollbackImages(in directory: URL, oldCore: URL) throws {
        let fm = FileManager.default
        var removedInDir = false
        for image in [directory.appendingPathComponent(oldJournalName), directory.appendingPathComponent(RevisionMarker.image)] {
            if (try? exists(image)) == true {
                try fm.removeItem(at: image)
                removedInDir = true
            }
        }
        if removedInDir {
            try sync(directory)
        }
        if try exists(oldCore) {
            try fm.removeItem(at: oldCore)
            try sync(oldCore.deletingLastPathComponent())
        }
    }

    private static func resolveUncertainCommitOrBlock(
        _ paths: Paths,
        record: OperationRecord,
        markerDirectory: URL
    ) throws {
        if verifyLivePairAgreesWithIntended(paths, record: record, markerDirectory: markerDirectory) {
            try promotePendingToSettled(paths, record: record)
            takenBackWasRead(paths.defaultsSuiteName.flatMap(UserDefaults.init(suiteName:)) ?? WidgetSnapshot.sharedDefaults())
            _ = try finish(paths, expectedOperationID: record.operationID)
            return
        }
        if verifyLivePairAgreesWithPrior(paths, record: record, markerDirectory: markerDirectory) {
            try beforeCommitDirectorySyncHook?()
            try unlinkRollbackImages(in: markerDirectory, oldCore: paths.oldCore)
            try FileManager.default.removeItem(at: markerDirectory)
            try sync(markerDirectory.deletingLastPathComponent())
            return
        }
        // Pair and ledger revision disagree (or a database fails integrity); retain marker and block reopening.
        throw Failure.pending
    }

    private static func verifyLivePairAgreesWithIntended(
        _ paths: Paths,
        record: OperationRecord,
        markerDirectory: URL
    ) -> Bool {
        guard (try? exists(paths.core)) == true,
              (try? exists(paths.journal)) == true,
              DatabaseIntegrity.quickCheckFailure(atPath: paths.core.path) == nil,
              DatabaseIntegrity.quickCheckFailure(atPath: paths.journal.path) == nil,
              let coreInode = try? fileInode(paths.core),
              let journalInode = try? fileInode(paths.journal) else {
            return false
        }
        if let expectedCore = record.intendedCoreInode, coreInode != expectedCore { return false }
        if let expectedJournal = record.intendedJournalInode, journalInode != expectedJournal { return false }
        if record.intendedCoreInode == nil,
           (try? exists(paths.oldCore)) == true,
           let oldCoreInode = try? fileInode(paths.oldCore),
           coreInode == oldCoreInode {
            return false
        }
        let oldJournalURL = markerDirectory.appendingPathComponent(oldJournalName)
        if record.intendedJournalInode == nil,
           (try? exists(oldJournalURL)) == true,
           let oldJournalInode = try? fileInode(oldJournalURL),
           journalInode == oldJournalInode {
            return false
        }
        if let expectedRev = record.intendedStoreRevision,
           let ledgerName = record.ledgerFileName,
           !ledgerName.isEmpty {
            let ledgerURL = paths.pending.deletingLastPathComponent().appendingPathComponent(ledgerName)
            guard (try? exists(ledgerURL)) == true,
                  (try? GooseOffloadLedger.storedRevision(at: ledgerURL)) == expectedRev else {
                return false
            }
        }
        return true
    }

    private static func verifyLivePairAgreesWithPrior(
        _ paths: Paths,
        record: OperationRecord,
        markerDirectory: URL
    ) -> Bool {
        guard (try? exists(paths.core)) == true,
              (try? exists(paths.journal)) == true,
              DatabaseIntegrity.quickCheckFailure(atPath: paths.core.path) == nil,
              DatabaseIntegrity.quickCheckFailure(atPath: paths.journal.path) == nil,
              let coreInode = try? fileInode(paths.core),
              let journalInode = try? fileInode(paths.journal) else {
            return false
        }
        let oldJournalURL = markerDirectory.appendingPathComponent(oldJournalName)
        if let priorCore = record.priorCoreInode {
            guard coreInode == priorCore else { return false }
        } else if (try? exists(paths.oldCore)) == true, let oldCoreInode = try? fileInode(paths.oldCore) {
            guard coreInode == oldCoreInode else { return false }
        } else {
            return false
        }
        if let priorJournal = record.priorJournalInode {
            guard journalInode == priorJournal else { return false }
        } else if (try? exists(oldJournalURL)) == true, let oldJournalInode = try? fileInode(oldJournalURL) {
            guard journalInode == oldJournalInode else { return false }
        } else {
            return false
        }
        if let priorRev = record.priorStoreRevision,
           let ledgerName = record.ledgerFileName,
           !ledgerName.isEmpty {
            let ledgerURL = paths.pending.deletingLastPathComponent().appendingPathComponent(ledgerName)
            if record.hadLedger {
                guard (try? exists(ledgerURL)) == true,
                      (try? GooseOffloadLedger.storedRevision(at: ledgerURL)) == priorRev else {
                    return false
                }
            } else {
                guard (try? exists(ledgerURL)) == false else { return false }
            }
        }
        return true
    }

    /// Commits both stores (`storesCommitted`) and drains owed sidecars (`finish`), throwing `Failure.committedPending`
    /// if a post-commit sidecar cannot settle immediately (`DC-DUR-003`, `DC-DUR-005`).
    static func commit(_ paths: Paths) throws {
        let operationID = try commitStores(paths)
        _ = try finish(paths, expectedOperationID: operationID)
    }

    static func finishUnderLock(_ paths: Paths, expectedOperationID: String? = nil) throws -> Settlement {
        let lockDir = paths.journal.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: lockDir, withIntermediateDirectories: true)
        let lock = try GooseStoreFileLock(directory: lockDir, exclusive: true)
        defer { withExtendedLifetime(lock) {} }
        return try finish(paths, expectedOperationID: expectedOperationID)
    }

    /// Two stores that open at once both ask for this.
    private static let finishing = NSLock()

    /// Drains committed sidecar debt for `expectedOperationID`, persisting a verified receipt under `(id, kind, sha256)`
    /// after each sidecar, syncing `.settled` before removing staged files, and surfacing `Failure.committedPending`
    /// if any owed sidecar fails (`DC-DUR-004`, `DC-DUR-005`).
    @discardableResult
    static func finish(_ paths: Paths, expectedOperationID: String? = nil) throws -> Settlement {
        try finishing.withLock {
            guard try exists(paths.settled) else {
                return Settlement(
                    operationID: expectedOperationID ?? "",
                    settingsReport: BackupSettings.FieldReport(),
                    completedSidecars: [],
                    pendingSidecars: []
                )
            }
            var record = try upgradeLegacySettledIfNeeded(paths)
            if let expectedOperationID, record.operationID != expectedOperationID {
                throw Failure.operationMismatch(expected: expectedOperationID, found: record.operationID)
            }

            if record.phase == .settled {
                if record.sidecarsOwed.allSatisfy({ owed in
                    record.receipts.contains(SidecarReceipt(operationID: record.operationID, kind: owed.kind, sha256: owed.sha256))
                        && ((try? verifyCommittedSidecarOnDisk(owed, record: record, in: paths)) == true)
                }) {
                    let report = record.settingsReport ?? BackupSettings.FieldReport()
                    let completed = Set(record.receipts.map(\.kind))
                    try retireSettledDirectory(paths)
                    return Settlement(
                        operationID: record.operationID,
                        settingsReport: report,
                        completedSidecars: completed,
                        pendingSidecars: []
                    )
                }
                record.phase = .storesCommitted
            }

            var settingsReport = record.settingsReport ?? BackupSettings.FieldReport()
            for owed in record.sidecarsOwed {
                let expectedReceipt = SidecarReceipt(operationID: record.operationID, kind: owed.kind, sha256: owed.sha256)
                if record.receipts.contains(expectedReceipt),
                   (try? verifyCommittedSidecarOnDisk(owed, record: record, in: paths)) == true {
                    continue
                }
                let hadStaleReceipt = record.receipts.contains { $0.kind == owed.kind }
                record.receipts.removeAll { $0.kind == owed.kind }
                if hadStaleReceipt {
                    try? writeOperationRecordAtomic(record, in: paths.settled)
                }

                do {
                    if let updatedReport = try applySingleSidecar(owed, record: &record, in: paths) {
                        settingsReport = updatedReport
                        record.settingsReport = updatedReport
                    }
                    record.receipts.append(expectedReceipt)
                    try writeOperationRecordAtomic(record, in: paths.settled)
                } catch let error as Failure {
                    if case .changedDestination = error { throw error }
                    if case .operationMismatch = error { throw error }
                    let completed = Set(record.receipts.map(\.kind))
                    let pending = Set(record.sidecarsOwed.map(\.kind)).subtracting(completed)
                    throw Failure.committedPending(
                        Settlement(
                            operationID: record.operationID,
                            settingsReport: settingsReport,
                            completedSidecars: completed,
                            pendingSidecars: pending
                        )
                    )
                } catch {
                    let completed = Set(record.receipts.map(\.kind))
                    let pending = Set(record.sidecarsOwed.map(\.kind)).subtracting(completed)
                    throw Failure.committedPending(
                        Settlement(
                            operationID: record.operationID,
                            settingsReport: settingsReport,
                            completedSidecars: completed,
                            pendingSidecars: pending
                        )
                    )
                }
            }

            // Persist and sync `settled` phase BEFORE retiring staged sidecar files (`DC-DUR-005`).
            record.phase = .settled
            record.settingsReport = settingsReport
            try writeOperationRecordAtomic(record, in: paths.settled)
            try sync(paths.settled)
            let completed = Set(record.receipts.map(\.kind))
            try retireSettledDirectory(paths)
            return Settlement(
                operationID: record.operationID,
                settingsReport: settingsReport,
                completedSidecars: completed,
                pendingSidecars: []
            )
        }
    }

    private static func retireSettledDirectory(_ paths: Paths) throws {
        try FileManager.default.removeItem(at: paths.settled)
        try sync(paths.settled.deletingLastPathComponent())
    }

    // MARK: - Sidecar Manifest, Durable Receipts & Replay (`DC-DUR-001`, `002`, `005..007`)

    private static func buildSidecarManifest(in folder: URL) throws -> [SidecarOwed] {
        var manifest: [SidecarOwed] = []
        let settingsURL = folder.appendingPathComponent(NoopBakArchive.restoredSettingsName)
        if try exists(settingsURL) {
            manifest.append(
                SidecarOwed(
                    kind: "settings",
                    relativePath: NoopBakArchive.restoredSettingsName,
                    sha256: try fileSHA256(settingsURL)
                )
            )
        }
        let prefsURL = folder.appendingPathComponent(NoopBakArchive.prefsEntry)
        if try exists(prefsURL) {
            manifest.append(
                SidecarOwed(
                    kind: "prefs",
                    relativePath: NoopBakArchive.prefsEntry,
                    sha256: try fileSHA256(prefsURL)
                )
            )
        }
        let bloodworkDir = folder.appendingPathComponent(NoopBakArchive.restoredBloodworkName, isDirectory: true)
        if try exists(bloodworkDir) {
            let names = try FileManager.default.contentsOfDirectory(atPath: bloodworkDir.path).sorted()
            for name in names where !name.hasPrefix(".") && (name as NSString).pathExtension.lowercased() == "pdf" {
                let pdfURL = bloodworkDir.appendingPathComponent(name)
                let values = try pdfURL.resourceValues(forKeys: [.isRegularFileKey])
                guard values.isRegularFile == true else { continue }
                manifest.append(
                    SidecarOwed(
                        kind: "bloodwork:\(name)",
                        relativePath: "\(NoopBakArchive.restoredBloodworkName)/\(name)",
                        sha256: try fileSHA256(pdfURL)
                    )
                )
            }
        }
        return manifest
    }

    private static func upgradeLegacySettledIfNeeded(_ paths: Paths) throws -> OperationRecord {
        if var existing = try readOperationRecordIfPresent(in: paths.settled) {
            if existing.phase == .prepared {
                existing.phase = .commitUncertain
                try writeOperationRecordAtomic(existing, in: paths.settled)
            }
            return existing
        }
        let manifest = try buildSidecarManifest(in: paths.settled)
        let upgraded = OperationRecord(
            operationID: OperationRecord.legacySettledID,
            phase: .storesCommitted,
            priorStoreRevision: nil,
            intendedStoreRevision: nil,
            ledgerFileName: nil,
            hadLedger: false,
            sidecarsOwed: manifest,
            receipts: [],
            chosenReportDestinations: [:],
            settingsReport: nil
        )
        try writeOperationRecordAtomic(upgraded, in: paths.settled)
        try syncTree(paths.settled)
        return upgraded
    }

    private static func verifyCommittedSidecarOnDisk(
        _ owed: SidecarOwed,
        record: OperationRecord,
        in paths: Paths
    ) throws -> Bool {
        switch owed.kind {
        case "settings", "prefs":
            guard try exists(paths.durablePreferencesFile) else { return false }
            let raw = try Data(contentsOf: paths.durablePreferencesFile)
            let backing = try JSONDecoder().decode(DurablePreferencesBacking.self, from: raw)
            guard let entry = backing.entries[owed.kind],
                  entry.operationID == record.operationID,
                  entry.sha256 == owed.sha256,
                  let decodedBytes = Data(base64Encoded: entry.payloadBase64),
                  dataSHA256(decodedBytes) == owed.sha256 else {
                return false
            }
            let (verifyPages, verifyGroup) = try openDestinationSuites(in: paths)
            try synchronizeSuite(verifyPages, label: "pages.verify")
            if verifyGroup !== verifyPages {
                try synchronizeSuite(verifyGroup, label: "group.verify")
            }
            if owed.kind == "settings" {
                return verifyProjectedSettings(decodedBytes, pages: verifyPages, groupDefaults: verifyGroup)
            } else {
                return verifyProjectedPrefs(decodedBytes, groupDefaults: verifyGroup)
            }
        default:
            guard owed.kind.hasPrefix("bloodwork:") else { return false }
            let name = String(owed.kind.dropFirst("bloodwork:".count))
            guard let chosenName = record.chosenReportDestinations[name] else { return false }
            let destDir = try resolveBloodworkDestinationDirectory(in: paths)
            let destURL = destDir.appendingPathComponent(chosenName)
            guard try exists(destURL),
                  try fileSHA256(destURL) == owed.sha256 else { return false }
            let attrs = try FileManager.default.attributesOfItem(atPath: destURL.path)
            if let prot = attrs[.protectionKey] as? FileProtectionType, prot != .complete {
                return false
            }
            return true
        }
    }

    private static func applySingleSidecar(
        _ owed: SidecarOwed,
        record: inout OperationRecord,
        in paths: Paths
    ) throws -> BackupSettings.FieldReport? {
        let (pages, defaults) = try openDestinationSuites(in: paths)
        let stagedURL = paths.settled.appendingPathComponent(owed.relativePath)
        guard try exists(stagedURL), try fileSHA256(stagedURL) == owed.sha256 else {
            throw POSIXError(.ENOENT)
        }

        switch owed.kind {
        case "settings":
            let settingsBytes = try Data(contentsOf: stagedURL)
            guard !settingsBytes.isEmpty,
                  (try? JSONSerialization.jsonObject(with: settingsBytes)) is [String: Any] else {
                throw POSIXError(.EINVAL)
            }
            // 1. Commit to atomic versioned backing file, reopen and verify bytes on disk (`DC-DUR-006`).
            try commitAndVerifyDurablePreferencesEntry(
                operationID: record.operationID,
                kind: "settings",
                sha256: owed.sha256,
                payload: settingsBytes,
                backingFile: paths.durablePreferencesFile
            )
            // 2. Project verified payload to matching defaults suites (`pages` and App Group `defaults`),
            //    require successful persistence sync on both suites, and verify projected keys in both suites
            //    before recording a receipt.
            let report = BackupSettings.applyWithReport(
                settingsBytes,
                to: pages,
                groupDefaults: defaults,
                externalHandlers: [
                    GooseBackupExport.customBehaviorsKey: { value in
                        guard let customBehaviors = value as? String else { return false }
                        defaults.set(customBehaviors, forKey: GooseBackupExport.customBehaviorsKey)
                        return true
                    },
                    GoalBackupBundle.settingsKey: { value in
                        guard let goalBundle = value as? String else { return false }
                        return applyAndVerifyGoalBundle(goalBundle, to: defaults)
                    },
                ]
            )
            guard report.pending.isEmpty else {
                throw POSIXError(.EIO)
            }
            try synchronizeSuite(pages, label: "pages")
            if defaults !== pages {
                try synchronizeSuite(defaults, label: "group")
            }
            let (verifyPages, verifyGroup) = try openDestinationSuites(in: paths)
            try synchronizeSuite(verifyPages, label: "pages.verify")
            if verifyGroup !== verifyPages {
                try synchronizeSuite(verifyGroup, label: "group.verify")
            }
            guard verifyProjectedSettings(settingsBytes, pages: verifyPages, groupDefaults: verifyGroup) else {
                throw POSIXError(.EIO)
            }
            return report

        case "prefs":
            let prefsBytes = try Data(contentsOf: stagedURL)
            guard let json = String(data: prefsBytes, encoding: .utf8),
                  (try? JSONSerialization.jsonObject(with: prefsBytes)) is [String: Any] else {
                throw POSIXError(.EINVAL)
            }
            try commitAndVerifyDurablePreferencesEntry(
                operationID: record.operationID,
                kind: "prefs",
                sha256: owed.sha256,
                payload: prefsBytes,
                backingFile: paths.durablePreferencesFile
            )
            for (key, value) in GooseBackupPrefsCodec.decode(json) {
                defaults.set(value, forKey: key)
            }
            try synchronizeSuite(defaults, label: "group")
            if pages !== defaults {
                try synchronizeSuite(pages, label: "pages")
            }
            let (verifyPages, verifyGroup) = try openDestinationSuites(in: paths)
            try synchronizeSuite(verifyGroup, label: "group.verify")
            if verifyPages !== verifyGroup {
                try synchronizeSuite(verifyPages, label: "pages.verify")
            }
            guard verifyProjectedPrefs(prefsBytes, groupDefaults: verifyGroup) else {
                throw POSIXError(.EIO)
            }
            return nil

        default:
            guard owed.kind.hasPrefix("bloodwork:") else { return nil }
            let name = String(owed.kind.dropFirst("bloodwork:".count))
            try applyBloodworkReport(
                name: name,
                sourceURL: stagedURL,
                expectedSHA256: owed.sha256,
                record: &record,
                in: paths
            )
            return nil
        }
    }

    private static func openDestinationSuites(in paths: Paths) throws -> (pages: UserDefaults, group: UserDefaults) {
        if let suiteName = paths.defaultsSuiteName {
            guard let suite = UserDefaults(suiteName: suiteName) else {
                throw POSIXError(.EIO)
            }
            return (suite, suite)
        }
        return (.standard, WidgetSnapshot.sharedDefaults())
    }

    private static func synchronizeSuite(_ suite: UserDefaults, label: String) throws {
        if let hook = defaultsSynchronizeHook {
            guard try hook(suite, label) else {
                throw POSIXError(.EIO)
            }
        }
        guard suite.synchronize() else {
            throw POSIXError(.EIO)
        }
    }

    private static func applyAndVerifyGoalBundle(_ bundle: String, to defaults: UserDefaults) -> Bool {
        guard let expectedEntries = decodeGoalBundleEntries(bundle) else { return false }
        let written = GoalBackupBundle.apply(bundle, to: defaults)
        guard written == expectedEntries.count else { return false }
        return verifyProjectedGoalEntries(expectedEntries, in: defaults)
    }

    private static func decodeGoalBundleEntries(_ bundle: String) -> [String: Data]? {
        guard let data = bundle.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let entries = object["entries"] as? [String: String] else {
            return nil
        }
        var expected: [String: Data] = [:]
        for (key, encoded) in entries where key.hasPrefix("goals.") || GoalBackupBundle.fixedKeys.contains(key) {
            guard let plist = Data(base64Encoded: encoded),
                  let wrapped = try? PropertyListSerialization.propertyList(from: plist, format: nil) as? [Any],
                  let value = wrapped.first,
                  let canonical = try? PropertyListSerialization.data(fromPropertyList: [value], format: .binary, options: 0) else {
                return nil
            }
            expected[key] = canonical
        }
        return expected
    }

    private static func verifyProjectedGoalEntries(_ expected: [String: Data], in defaults: UserDefaults) -> Bool {
        for (key, expectedCanonical) in expected {
            guard let stored = defaults.object(forKey: key),
                  let actualCanonical = try? PropertyListSerialization.data(fromPropertyList: [stored], format: .binary, options: 0),
                  actualCanonical == expectedCanonical else {
                return false
            }
        }
        return true
    }

    private static func verifyProjectedSettings(
        _ settingsBytes: Data,
        pages: UserDefaults,
        groupDefaults: UserDefaults
    ) -> Bool {
        guard !settingsBytes.isEmpty,
              (try? JSONSerialization.jsonObject(with: settingsBytes)) is [String: Any] else {
            return false
        }
        let decoded = BackupSettings.decodeWithReport(settingsBytes)
        guard decoded.report.pending.isEmpty else { return false }
        let pagesSnapshot = BackupSettings.snapshot(from: pages)
        let groupSnapshot = BackupSettings.snapshot(from: groupDefaults)

        for (key, expectedValue) in decoded.values {
            if key == GooseBackupExport.customBehaviorsKey {
                guard let expected = expectedValue as? String,
                      groupDefaults.string(forKey: key) == expected else {
                    return false
                }
                continue
            }
            if key == GoalBackupBundle.settingsKey {
                guard let bundle = expectedValue as? String,
                      let expectedGoals = decodeGoalBundleEntries(bundle),
                      verifyProjectedGoalEntries(expectedGoals, in: groupDefaults) else {
                    return false
                }
                continue
            }
            if BackupSettings.dualSuitePortableV2Keys.contains(key) {
                guard let actualPage = pagesSnapshot[key],
                      portableValuesEqual(actualPage, expectedValue),
                      let actualGroup = groupSnapshot[key],
                      portableValuesEqual(actualGroup, expectedValue) else {
                    return false
                }
                continue
            }
            guard let actualPage = pagesSnapshot[key],
                  portableValuesEqual(actualPage, expectedValue) else {
                return false
            }
        }

        if decoded.values["profile.age"] != nil {
            let pagesHasExactDOB = hasExactCivilDate(pages.string(forKey: BackupSettings.birthDateDefaultsKey))
            let groupHasExactDOB = hasExactCivilDate(groupDefaults.string(forKey: BackupSettings.birthDateDefaultsKey))
            if pages.object(forKey: BackupSettings.birthYearDefaultsKey) != nil {
                return false
            }
            if !pagesHasExactDOB, !groupHasExactDOB,
               groupDefaults.object(forKey: BackupSettings.birthYearDefaultsKey) != nil {
                return false
            }
        }
        return true
    }

    private static func verifyProjectedPrefs(_ prefsBytes: Data, groupDefaults: UserDefaults) -> Bool {
        guard let json = String(data: prefsBytes, encoding: .utf8),
              (try? JSONSerialization.jsonObject(with: prefsBytes)) is [String: Any] else {
            return false
        }
        for (key, expectedBool) in GooseBackupPrefsCodec.decode(json) {
            guard let num = groupDefaults.object(forKey: key) as? NSNumber,
                  CFGetTypeID(num) == CFBooleanGetTypeID(),
                  num.boolValue == expectedBool else {
                return false
            }
        }
        return true
    }

    private static func portableValuesEqual(_ lhs: Any, _ rhs: Any) -> Bool {
        if let lNum = lhs as? NSNumber, let rNum = rhs as? NSNumber {
            let lIsBool = CFGetTypeID(lNum) == CFBooleanGetTypeID()
            let rIsBool = CFGetTypeID(rNum) == CFBooleanGetTypeID()
            guard lIsBool == rIsBool else { return false }
            if lIsBool { return lNum.boolValue == rNum.boolValue }
            return abs(lNum.doubleValue - rNum.doubleValue) <= 1e-9
        }
        if let lStr = lhs as? String, let rStr = rhs as? String {
            return lStr == rStr
        }
        guard JSONSerialization.isValidJSONObject([lhs]),
              JSONSerialization.isValidJSONObject([rhs]),
              let lData = try? JSONSerialization.data(withJSONObject: [lhs], options: [.sortedKeys]),
              let rData = try? JSONSerialization.data(withJSONObject: [rhs], options: [.sortedKeys]) else {
            return false
        }
        return lData == rData
    }

    private static func hasExactCivilDate(_ raw: String?) -> Bool {
        guard let text = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else { return false }
        let parts = text.split(separator: " ")
        guard parts.count == 1 else { return false }
        let ymd = parts[0].split(separator: "-")
        guard ymd.count == 3,
              ymd[0].count == 4, ymd[1].count == 2, ymd[2].count == 2,
              Int(ymd[0]) != nil, Int(ymd[1]) != nil, Int(ymd[2]) != nil else { return false }
        return true
    }

    /// Commits a sidecar preferences payload into the atomic versioned backing file, syncs file + parent directory,
    /// reopens from disk, and verifies exact byte hash before any completion receipt is recorded (`DC-DUR-006`).
    private static func commitAndVerifyDurablePreferencesEntry(
        operationID: String,
        kind: String,
        sha256: String,
        payload: Data,
        backingFile: URL
    ) throws {
        if let hook = preferencesDiskPublicationHook {
            try hook(backingFile)
        }
        var current = DurablePreferencesBacking()
        if try exists(backingFile) {
            let existingBytes = try Data(contentsOf: backingFile)
            if let decoded = try? JSONDecoder().decode(DurablePreferencesBacking.self, from: existingBytes) {
                current = decoded
            }
        }
        current.schemaVersion = 2
        current.entries[kind] = DurablePreferencesBacking.Entry(
            operationID: operationID,
            kind: kind,
            sha256: sha256,
            payloadBase64: payload.base64EncodedString()
        )
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let serialized = try encoder.encode(current)
        let expectedBackingHash = dataSHA256(serialized)

        let temp = temporaryNeighbor(backingFile)
        defer { try? FileManager.default.removeItem(at: temp) }
        try serialized.write(to: temp, options: .completeFileProtectionUntilFirstUserAuthentication)
        try FileManager.default.setAttributes(
            [.posixPermissions: 0o600, .protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
            ofItemAtPath: temp.path
        )
        try sync(temp)
        try renameFile(temp, backingFile)
        try sync(backingFile.deletingLastPathComponent())

        // Reopen from disk and verify bytes match (`DC-DUR-006`).
        let reopenedBytes = try Data(contentsOf: backingFile)
        guard dataSHA256(reopenedBytes) == expectedBackingHash,
              let reopened = try? JSONDecoder().decode(DurablePreferencesBacking.self, from: reopenedBytes),
              let entry = reopened.entries[kind],
              entry.operationID == operationID,
              entry.sha256 == sha256,
              let decodedPayload = Data(base64Encoded: entry.payloadBase64),
              dataSHA256(decodedPayload) == sha256 else {
            throw POSIXError(.EIO)
        }
    }

    private static func resolveBloodworkDestinationDirectory(in paths: Paths) throws -> URL {
        let fm = FileManager.default
        if let custom = paths.bloodworkDirectory {
            try fm.createDirectory(
                at: custom,
                withIntermediateDirectories: true,
                attributes: [.protectionKey: FileProtectionType.complete]
            )
            return custom
        }
        return try GooseBloodworkVault.directory(of: .users)
    }

    /// Persists the chosen collision path per PDF report BEFORE copying, writes with `FileProtectionType.complete`,
    /// `fsync`s destination + directory, verifies SHA-256 on replay, and refuses changed destinations (`DC-DUR-007`).
    private static func applyBloodworkReport(
        name: String,
        sourceURL: URL,
        expectedSHA256: String,
        record: inout OperationRecord,
        in paths: Paths
    ) throws {
        let fm = FileManager.default
        let values = try sourceURL.resourceValues(forKeys: [.isRegularFileKey])
        guard values.isRegularFile == true else { throw POSIXError(.EINVAL) }
        let destDir = try resolveBloodworkDestinationDirectory(in: paths)

        let chosenName: String
        if let recordedName = record.chosenReportDestinations[name] {
            guard !recordedName.isEmpty,
                  recordedName == (recordedName as NSString).lastPathComponent,
                  recordedName != ".", recordedName != ".." else {
                throw Failure.changedDestination(name)
            }
            chosenName = recordedName
            let target = destDir.appendingPathComponent(chosenName)
            if try exists(target) {
                let actualHash = try fileSHA256(target)
                guard actualHash == expectedSHA256 else {
                    throw Failure.changedDestination(name)
                }
                try fm.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: target.path)
                try sync(target)
                try sync(destDir)
                return
            }
        } else {
            let defaultTarget = destDir.appendingPathComponent(name)
            if try exists(defaultTarget) {
                if try fileSHA256(defaultTarget) == expectedSHA256 {
                    chosenName = name
                } else {
                    chosenName = GooseBloodworkVault.anotherName(for: defaultTarget).lastPathComponent
                }
            } else {
                chosenName = name
            }
            // Persist chosen destination BEFORE copying so crash replay converges on the exact same file (`DC-DUR-007`).
            record.chosenReportDestinations[name] = chosenName
            try writeOperationRecordAtomic(record, in: paths.settled)
        }

        let target = destDir.appendingPathComponent(chosenName)
        if try exists(target) {
            guard try fileSHA256(target) == expectedSHA256 else {
                throw Failure.changedDestination(name)
            }
            try fm.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: target.path)
            try sync(target)
            try sync(destDir)
            return
        }

        let tempDest = destDir.appendingPathComponent(".goose-pdf-\(UUID().uuidString.lowercased()).tmp")
        defer { try? fm.removeItem(at: tempDest) }
        try fm.copyItem(at: sourceURL, to: tempDest)
        try fm.setAttributes(
            [.posixPermissions: 0o600, .protectionKey: FileProtectionType.complete],
            ofItemAtPath: tempDest.path
        )
        try sync(tempDest)
        if try exists(target) {
            guard try fileSHA256(target) == expectedSHA256 else {
                throw Failure.changedDestination(name)
            }
        } else {
            try renameFile(tempDest, target)
        }
        try fm.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: target.path)
        try sync(target)
        try sync(destDir)
        guard try fileSHA256(target) == expectedSHA256 else {
            throw POSIXError(.EIO)
        }
    }

    private static func readOperationRecordIfPresent(in directory: URL) throws -> OperationRecord? {
        let file = directory.appendingPathComponent(OperationRecord.fileName)
        guard try exists(file) else { return nil }
        return try JSONDecoder().decode(OperationRecord.self, from: Data(contentsOf: file))
    }

    private static func writeOperationRecordAtomic(_ record: OperationRecord, in directory: URL) throws {
        let target = directory.appendingPathComponent(OperationRecord.fileName)
        let temp = directory.appendingPathComponent(".\(OperationRecord.fileName).\(UUID().uuidString.lowercased()).tmp")
        defer { try? FileManager.default.removeItem(at: temp) }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let bytes = try encoder.encode(record)
        try bytes.write(to: temp, options: .completeFileProtectionUntilFirstUserAuthentication)
        try sync(temp)
        try renameFile(temp, target)
        try sync(directory)
    }

    private static func syncTree(_ directory: URL) throws {
        let fm = FileManager.default
        let names = try fm.contentsOfDirectory(atPath: directory.path).sorted()
        for name in names {
            let child = directory.appendingPathComponent(name)
            let values = try child.resourceValues(forKeys: [.isDirectoryKey, .isRegularFileKey])
            if values.isDirectory == true {
                try syncTree(child)
            } else if values.isRegularFile == true {
                try sync(child)
            }
        }
        try sync(directory)
    }

    private static func fileSHA256(_ url: URL) throws -> String {
        dataSHA256(try Data(contentsOf: url))
    }

    private static func dataSHA256(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    /// Retires `paths.pending` and removes rollback images after a `.prepared` rollback has restored the prior pair and ledger.
    private static func retirePreparedRollbackDirectory(_ paths: Paths) throws {
        let retired = temporaryNeighbor(paths.pending)
        try renameFile(paths.pending, retired)
        do {
            try sync(paths.pending.deletingLastPathComponent())
        } catch {
            try? renameFile(retired, paths.pending)
            throw error
        }
        try? FileManager.default.removeItem(at: retired)
        if (try? exists(paths.oldCore)) == true {
            try? FileManager.default.removeItem(at: paths.oldCore)
            try? sync(paths.oldCore.deletingLastPathComponent())
        }
    }

    private static func sidecars(_ file: URL) -> [URL] {
        ["-wal", "-shm", "-journal"].map { URL(fileURLWithPath: file.path + $0) }
    }

    /// GRDB closes the writer before its readers. SQLite can leave the WAL and SHM
    /// behind in that order. Checkpoint and leave WAL mode under SQLite's own lock.
    /// An orphan SHM has no database pages and can be removed once that succeeds.
    private static func sealStandalone(_ paths: Paths) throws {
        for file in [paths.core, paths.journal] {
            guard try exists(file) else { throw Failure.wrongStore }
            let queue = try DatabaseQueue(path: file.path)
            do {
                try queue.writeWithoutTransaction { db in
                    let checkpoint = try Row.fetchOne(db, sql: "PRAGMA wal_checkpoint(TRUNCATE)")
                    let busy: Int? = checkpoint?[0]
                    guard busy == 0 else { throw Failure.sidecars(file.lastPathComponent + " checkpoint") }
                    let mode = try String.fetchOne(db, sql: "PRAGMA journal_mode=DELETE")?.lowercased()
                    // Some system SQLite builds retain TRUNCATE or PERSIST. All three use
                    // the main file once SQLite has checkpointed the WAL and left WAL mode.
                    guard let mode, ["delete", "truncate", "persist"].contains(mode) else {
                        throw Failure.sidecars(file.lastPathComponent + " journal mode " + (mode ?? "unknown"))
                    }
                }
                try queue.close()
            } catch {
                try? queue.close()
                throw error
            }
            for sidecar in sidecars(file) where try exists(sidecar) {
                let size = try sidecar.resourceValues(forKeys: [.fileSizeKey]).fileSize
                guard sidecar.path.hasSuffix("-shm") || size == 0 else {
                    throw Failure.sidecars(sidecar.lastPathComponent)
                }
                try FileManager.default.removeItem(at: sidecar)
            }
        }
    }

    private static func temporaryNeighbor(_ file: URL) -> URL {
        file.deletingLastPathComponent().appendingPathComponent(".goose-restore-\(UUID())")
    }

    private static func exists(_ file: URL) throws -> Bool {
        do {
            _ = try FileManager.default.attributesOfItem(atPath: file.path)
            return true
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile { return false }
    }

    private static func fileInode(_ url: URL) throws -> UInt64 {
        var st = stat()
        guard lstat(url.path, &st) == 0 else {
            throw POSIXError(.init(rawValue: errno) ?? .ENOENT)
        }
        return UInt64(st.st_ino)
    }

    private static func renameFile(_ source: URL, _ destination: URL) throws {
        guard rename(source.path, destination.path) == 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
    }

    private static func sync(_ path: URL) throws {
        let fd = open(path.path, O_RDONLY | O_CLOEXEC)
        guard fd >= 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        defer { close(fd) }
        guard fsync(fd) == 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
    }
}
