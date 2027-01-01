import Foundation
import GooseBiohack
import StrandCore
import WhoopStore

/// The outbound half of a `.noopbak` (Android `CoreBackup.export` + `exportArchive`, `CoreBackup.kt:91-151`): the live core
/// store with its meals, a `VACUUM INTO` snapshot of the dose journal, `goose_prefs.json` with the journal digest and food
/// cut, and the manifest, written by the same Swift `CoreBackup.export` Android's bridge calls and checked by
/// `NoopBakArchive.validate` (the Swift twin of `DoseArchive.validate`) before anyone sees it. Import and live database
/// replacement are not here.
///
/// Everything is staged under one directory this type owns (`directoryPrefix` in the temporary directory). When staging
/// succeeds only the archive is left in it, for the Files sheet to copy out; every other exit deletes the directory, and a
/// later launch or export sweeps any directory a killed process left behind. Only the place the owner picks keeps a copy.
enum GooseBackupExport {
    static let directoryPrefix = "goose-backup-export-"

    /// A validated archive waiting for the Files sheet. `directory` holds nothing else and is deleted once the sheet ends.
    struct Staged: Sendable, Equatable, Identifiable {
        let directory: URL
        let fileName: String
        let bytes: Int64
        let journalDigest: String
        var id: String { directory.path }
        var url: URL { directory.appendingPathComponent(fileName) }
    }

    enum Failure: Error, Equatable, LocalizedError {
        /// The journal or the strap store could not be opened.
        case storeUnavailable
        /// The journal has no file to snapshot (the store never opened on this install).
        case journalMissing
        /// A meal change is half done (`CoreBackup.unfinishedFoodExport`): finishing it first is the only fix.
        case unfinishedFoodWrite
        /// The core store could not be archived (`CoreBackup.export`'s failure line).
        case coreExport(String)
        case bloodworkUnreadable(String)
        /// The archive did not pass `NoopBakArchive.validate` against its own digest.
        case unverified(String)
        /// The meals changed between the journal snapshot and the core snapshot; trying again reads them together.
        case foodChanged

        var errorDescription: String? {
            switch self {
            case .storeUnavailable: "The store is not available right now."
            case .journalMissing: "The dose journal could not be saved."
            case .unfinishedFoodWrite: "A meal change is half done. Finish or undo it, then back up again."
            case .bloodworkUnreadable: "Bloodwork files could not be read. No backup was made."
            case .coreExport(let why): "The strap and food store could not be saved (\(why))."
            case .unverified(let why): "The backup could not be verified (\(why)). Your data is still on this phone."
            case .foodChanged: "Food changed while the backup was being made. Try again."
            }
        }
    }

    /// `BackupSync.snapshotName`: `noop-backup-YYYYMMDD-HHMMSS.noopbak` in UTC, the name Android writes and lists.
    static func fileName(at date: Date) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "UTC") ?? .gmt
        let c = calendar.dateComponents([.year, .month, .day, .hour, .minute, .second], from: date)
        return String(format: "noop-backup-%04d%02d%02d-%02d%02d%02d.noopbak",
                      c.year ?? 0, c.month ?? 0, c.day ?? 0, c.hour ?? 0, c.minute ?? 0, c.second ?? 0)
    }

    /// Deletes every staging directory under `root` except `keeping` (a killed export leaves one behind).
    static func sweep(root: URL, keeping: Set<URL> = []) {
        let fm = FileManager.default
        guard let names = try? fm.contentsOfDirectory(atPath: root.path) else { return }
        for name in names where name.hasPrefix(directoryPrefix) {
            let url = root.appendingPathComponent(name, isDirectory: true)
            if !keeping.contains(where: { $0.standardizedFileURL.path == url.standardizedFileURL.path }) { try? fm.removeItem(at: url) }
        }
    }

    /// Deletes a staged archive's directory (the Files sheet copied it out, or the owner cancelled).
    static func discard(_ staged: Staged) {
        try? FileManager.default.removeItem(at: staged.directory)
    }

    /// Stages and verifies one archive of the live stores. Nonisolated and synchronous inside, so it runs on the global
    /// executor, never on the main actor or the store coordinator's. The caller admits only one export at a time and holds
    /// the app's writes off while this runs, so no meal and its caffeine are split across the two snapshots; the widget's
    /// dose writes are single transactions, which `VACUUM INTO` takes whole or not at all.
    static let customBehaviorsKey = "journal.customBehaviors"

    static func snapshotGoosePrefs(from defaults: UserDefaults) -> [String: any Sendable] {
        var out: [String: any Sendable] = [:]
        for key in GooseBackupPrefsCodec.whitelist {
            guard let num = defaults.object(forKey: key) as? NSNumber,
                  CFGetTypeID(num) == CFBooleanGetTypeID() else { continue }
            out[key] = num.boolValue
        }
        return out
    }

    static func stage(journal: SqliteBiohackStore, core: WhoopStore, corePath: String, root: URL, now: Date,
                      appVersion: String, appBuild: String, directory: URL? = nil,
                      defaults: UserDefaults = WidgetSnapshot.sharedDefaults(), pages: UserDefaults = .standard,
                      bloodworkDirectory: URL? = nil,
                      didCreateDirectory: @Sendable () async -> Void = {}) async throws -> Staged {
        let fm = FileManager.default
        let directory = directory ?? root.appendingPathComponent(directoryPrefix + UUID().uuidString.lowercased(), isDirectory: true)
        var succeeded = false
        defer { if !succeeded { try? fm.removeItem(at: directory) } }
        try fm.createDirectory(at: directory, withIntermediateDirectories: true,
                               attributes: [.posixPermissions: 0o700, .protectionKey: FileProtectionType.complete])
        await didCreateDirectory()
        try Task.checkCancellation()
        let extras = directory.appendingPathComponent("export-extras", isDirectory: true)
        let scratch = directory.appendingPathComponent("scratch", isDirectory: true)
        let check = directory.appendingPathComponent("check", isDirectory: true)
        let name = fileName(at: now)
        let archive = directory.appendingPathComponent(name)

        // 1. The journal: a consistent snapshot, its digest, the food cut against the live core, and real goose_prefs.json.
        let prefs = snapshotGoosePrefs(from: defaults)
        guard let digest = try await NoopBakArchive.stageExportSidecars(journal: journal, coreDatabasePath: corePath, prefs: prefs,
                                                                        linkLedgerPath: nil, into: extras.path) else {
            throw Failure.journalMissing  // never a silent core-only backup
        }
        if try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: extras.appendingPathComponent(NoopBakArchive.journalEntry).path) {
            throw Failure.unfinishedFoodWrite
        }
        try Task.checkCancellation()

        // 2. The core, settings.json, Bloodwork PDFs, and the archive: Android's own writer (`CoreBackup.export`),
        //    carrying full BackupSettings + customBehaviors + goals.bundle + journal digest + Bloodwork PDF attachments.
        var files: [String: URL] = [:]
        for file in try fm.contentsOfDirectory(atPath: extras.path) where !file.hasPrefix(".") {
            files[file] = extras.appendingPathComponent(file)
        }
        do {
            let bwDir = try bloodworkDirectory ?? GooseBloodworkVault.directory()
            if fm.fileExists(atPath: bwDir.path) {
                for name in try fm.contentsOfDirectory(atPath: bwDir.path).sorted() where !name.hasPrefix(".") {
                    let url = bwDir.appendingPathComponent(name)
                    let values = try url.resourceValues(forKeys: [.isRegularFileKey])
                    if values.isRegularFile == true, url.pathExtension.lowercased() == "pdf" {
                        files[NoopBakArchive.bloodworkAttachmentPrefix + name] = url
                    }
                }
            }
        } catch {
            throw Failure.bloodworkUnreadable(error.localizedDescription)
        }
        // The pages keep these in settings of their own. What the app group has of them is from an earlier restore.
        var hostValues = BackupSettings.snapshot(from: defaults).merging(BackupSettings.snapshot(from: pages)) { _, onThePage in onThePage }
        if let age = GooseBody.entered([pages, defaults], now: now).ageYears { hostValues["profile.age"] = age }
        if let customBehaviors = defaults.string(forKey: customBehaviorsKey), !customBehaviors.isEmpty {
            hostValues[customBehaviorsKey] = customBehaviors
        }
        if let goalBundle = GoalBackupBundle.encode(from: defaults) {
            hostValues[GoalBackupBundle.settingsKey] = goalBundle
        }
        hostValues[GooseBackupPrefsCodec.journalDigestKey] = digest
        let host = try JSONSerialization.data(withJSONObject: hostValues)
        try fm.createDirectory(at: scratch, withIntermediateDirectories: true)
        let result = await CoreBackup.export(store: core, dbPath: corePath, to: archive.path, scratch: scratch.path,
                                             appVersion: appVersion, appBuild: appBuild, hostSettings: host,
                                             extraFiles: files, platform: "ios")
        guard result == .done else {
            if case .failed(let why) = result { throw Failure.coreExport(why) }
            throw Failure.coreExport(result.line)
        }
        try Task.checkCancellation()

        // 3. Verify the archive exactly as a receiver would, against the digest this export recorded (Android's
        //    `DoseArchive.validate(staged, check, true, digest)`): every member, the digest claims and the food cut.
        do {
            guard try NoopBakArchive.validate(archiveAt: archive.path, into: check.path, allowOversize: true, expectedDigest: digest) else {
                throw Failure.unverified("no dose journal")
            }
        } catch NoopBakArchive.ArchiveError.failed(let why) where why == "The food and dose journal come from different saves." {
            throw Failure.foodChanged
        } catch let error as NoopBakArchive.ArchiveError {
            throw Failure.unverified(error.description)
        }
        for leftover in [extras, scratch, check] { try? fm.removeItem(at: leftover) }
        let bytes = (try fm.attributesOfItem(atPath: archive.path)[.size] as? NSNumber)?.int64Value ?? 0
        guard bytes > 0, try fm.contentsOfDirectory(atPath: directory.path) == [name] else {
            throw Failure.unverified("staging left extra files")
        }
        succeeded = true
        return Staged(directory: directory, fileName: name, bytes: bytes, journalDigest: digest)
    }
}

/// Admission protects staging and sweep, and the registry keeps a handed-off Files copy alive
/// after staging releases the writer.
private actor GooseExportStaging {
    static let shared = GooseExportStaging()
    private var active: Set<URL> = []

    func reserve(in root: URL) -> URL {
        let directory = root.appendingPathComponent(GooseBackupExport.directoryPrefix + UUID().uuidString,
                                                     isDirectory: true)
        active.insert(directory)
        return directory
    }

    func discard(_ directory: URL) {
        try? FileManager.default.removeItem(at: directory)
        active.remove(directory)
    }

    func sweep(_ root: URL) { GooseBackupExport.sweep(root: root, keeping: active) }
}

extension GooseStoreCoordinator {
    static var backupStagingRoot: URL { FileManager.default.temporaryDirectory }

    func stageBackup(now: Date, appVersion: String, appBuild: String,
                     root: URL = backupStagingRoot,
                     defaults: UserDefaults = WidgetSnapshot.sharedDefaults(), pages: UserDefaults = .standard,
                     bloodworkDirectory: URL? = nil,
                     didCreateDirectory: @escaping @Sendable () async -> Void = {}) async throws -> GooseBackupExport.Staged {
        let staging = GooseExportStaging.shared
        let directory = await staging.reserve(in: root)
        do {
            return try await withBothStores(.archiveExport) { core, journal, _ in
                await staging.sweep(root)
                return try await GooseBackupExport.stage(journal: journal, core: core, corePath: core.databasePath,
                                                        root: root, now: now, appVersion: appVersion, appBuild: appBuild,
                                                        directory: directory, defaults: defaults, pages: pages,
                                                        bloodworkDirectory: bloodworkDirectory,
                                                        didCreateDirectory: didCreateDirectory)
            }
        } catch {
            await staging.discard(directory)
            throw error
        }
    }

    nonisolated func discardBackup(_ staged: GooseBackupExport.Staged) async {
        await GooseExportStaging.shared.discard(staged.directory)
    }

    nonisolated func sweepBackupStaging(root: URL = backupStagingRoot) async {
        _ = try? await GooseWriterAdmission.shared.withSendableWriter(.archiveExport) { _ in
            await GooseExportStaging.shared.sweep(root)
        }
    }
}
