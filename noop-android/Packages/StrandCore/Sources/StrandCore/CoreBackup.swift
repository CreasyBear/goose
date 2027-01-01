import Foundation
import GRDB
#if canImport(Darwin)
import Darwin
#elseif canImport(Android)
import Android
#else
import Glibc
#endif
import WhoopStore

/// The `.noopbak` export and import of the core's store for the Android More screen (Android plan E-3e), through
/// the same `BackupArchive` the Apple apps use, so a backup from either platform has one format and one set of
/// checks. Goal settings use the existing Apple `goals.bundle` wire format; other host preferences are
/// not yet included.
public enum CoreBackup {
    /// How an export or import ended, as one word plus a detail for the screen to translate.
    public enum Result: Equatable, Sendable {
        case done
        /// The import needs the app restarted before the restored store is read.
        case imported
        case tooLarge(String)
        case failed(String)

        public var line: String {
            switch self {
            case .done: return "done"
            case .imported: return "imported"
            case .tooLarge(let name): return "tooLarge:\(name)"
            case .failed(let why): return "failed:\(why)"
            }
        }
    }

    /// Compacts a consistent SQLite snapshot and derives goal settings from that same snapshot before
    /// archiving and verifying it. Concurrent collection cannot make the two goal readouts disagree.
    /// `hostSettings` is the Android app's own `settings.json` (`BackupSettingsBridge.snapshotJson`, the whitelist
    /// the Apple apps write); the goal bundle from the snapshot is added to it. `platform` is the manifest's
    /// `platform` value only (`BackupManifest`: keys and kinds fixed, values platform-specific): "android" from the Android
    /// bridge, "ios" from the Goose iOS export.
    public static func export(store: WhoopStore, dbPath: String, to dest: String, scratch: String,
                              appVersion: String, appBuild: String, hostSettings: Data? = nil,
                              extraJSON: [String: Data] = [:],
                              extraFiles: [String: URL] = [:], platform: String = "android") async -> Result {
        let fm = FileManager.default
        let destURL = URL(fileURLWithPath: dest)
        // Publish only after verification. A failed or cancelled export must leave an older file intact.
        let database = URL(fileURLWithPath: dbPath).resolvingSymlinksInPath().standardizedFileURL
        guard destURL.resolvingSymlinksInPath().standardizedFileURL != database else { return .failed("write") }
        let candidate = destURL.deletingLastPathComponent().appendingPathComponent(".backup-\(UUID().uuidString)")
        defer { try? fm.removeItem(at: candidate) }
        let snapshotDirectory = URL(fileURLWithPath: scratch, isDirectory: true)
            .appendingPathComponent("export-\(UUID().uuidString)", isDirectory: true)
        defer { try? fm.removeItem(at: snapshotDirectory) }
        do {
            try fm.createDirectory(at: snapshotDirectory, withIntermediateDirectories: true)
            let snapshot = snapshotDirectory.appendingPathComponent(BackupArchive.entryName)
            let goalImage = try await store.exportCompactedBackup(to: snapshot.path)
            let preferences = try GoalPreferenceImage(serialized: goalImage)
            var values = hostSettings.map(BackupSettings.decode) ?? [:]
            if let goals = GoalBackupBundle.encode(from: preferences) { values[GoalBackupBundle.settingsKey] = goals }
            let settings = values.isEmpty ? nil : BackupSettings.encode(values)
            var manifest = BackupArchive.manifestJSON(appVersion: appVersion, appBuild: appBuild, platform: platform)
            if let hostSettings,
               let supplied = try JSONSerialization.jsonObject(with: hostSettings) as? [String: Any],
               let digest = supplied["gooseDoseJournalSha256"] as? String {
                var fields = try JSONSerialization.jsonObject(with: manifest) as? [String: Any] ?? [:]
                fields["gooseDoseJournalSha256"] = digest
                manifest = try JSONSerialization.data(withJSONObject: fields)
            }
            try Task.checkCancellation()
            guard extraFiles.values.allSatisfy({ fm.isReadableFile(atPath: $0.path) }) else { return .failed("incomplete") }
            try BackupArchive.writeVerified(
                dbURL: snapshot, to: candidate, settingsJSON: settings,
                manifestJSON: manifest,
                extraJSON: extraJSON,
                extraFiles: extraFiles,
                scratchRoot: URL(fileURLWithPath: scratch, isDirectory: true))
            try Task.checkCancellation()
            guard rename(candidate.path, destURL.path) == 0 else { return .failed("write") }
            return .done
        } catch BackupArchive.WriteError.integrity(let complaint) {
            return .failed("integrity:\(complaint)")
        } catch BackupArchive.WriteError.incomplete {
            return .failed("incomplete")
        } catch BackupArchive.WriteError.unverified {
            return .failed("unverified")
        } catch {
            return .failed("write:\(error.localizedDescription)")
        }
    }

    /// `phonePath` is the store of this phone when `dbPath` is a scratch one: the strap that this phone follows is read there.
    public static func restore(from source: String, toDatabaseAt dbPath: String, scratch: String, phonePath: String? = nil,
                               allowOversize: Bool = false,
                               wantedExtraEntries: Set<String> = [],
                               extraOutputDir: URL? = nil,
                               applyExtraEntry: ((String, Data) -> Void)? = nil) -> Result {
        var foreign = false
        var adopted: RoomStoreAdoption.Report?
        let followedStrap = WhoopStore.followedStrap(inStoreAt: phonePath ?? dbPath)
        let extrasDir = extraOutputDir ?? restoredExtrasDirectoryURL(scratch: scratch)
        let outcome = BackupArchive.restore(
            from: URL(fileURLWithPath: source), toDatabaseAt: dbPath,
            scratchRoot: URL(fileURLWithPath: scratch, isDirectory: true), allowOversize: allowOversize,
            adoptRoomStore: { room, destination in
                adopted = try RoomStoreAdoption.convert(roomPath: room.path, toStoreAt: destination.path)
            },
            prepareStagedDatabase: { database, entry in
                // A healthy SQLite file can belong to a completely different app.
                // Check the staged image before goal preparation can migrate an unrelated database.
                guard try isGooseStore(database) else {
                    foreign = true
                    throw CocoaError(.fileReadCorruptFile)
                }
                // What the app puts in place once the store is swapped is written down before the swap: a phone without room for it
                // changes nothing.
                let settings = try entry(BackupSettings.entryName)
                try settings?.write(to: restoredSettingsURL(scratch: scratch), options: .atomic)
                if applyExtraEntry == nil {
                    for name in wantedExtraEntries.sorted() {
                        guard let data = try entry(name) else { continue }
                        try FileManager.default.createDirectory(at: extrasDir, withIntermediateDirectories: true)
                        try data.write(to: extrasDir.appendingPathComponent((name as NSString).lastPathComponent), options: .atomic)
                    }
                }
                let bundle = settings.flatMap { BackupSettings.decode($0)[GoalBackupBundle.settingsKey] as? String }
                try WhoopStore.prepareRestoredGoalPreferenceState(at: database.path, sealAndroidInputs: true) { previous in
                    guard let bundle else { return previous }
                    let image = try GoalPreferenceImage(serialized: previous)
                    guard GoalBackupBundle.apply(bundle, to: image) > 0 else { return previous }
                    return try image.serialized()
                }
                try WhoopStore.keepFollowedStrap(followedStrap, inRestoredStoreAt: database.path)
                // Retain the fully prepared replacement for the Android two-store restore before the live swap.
                let pending = URL(fileURLWithPath: scratch, isDirectory: true)
                if FileManager.default.fileExists(atPath: pending.appendingPathComponent("prepare-dose-swap").path) {
                    let temp = pending.appendingPathComponent("prepared-core.tmp")
                    try BackupArchive.snapshotLiveDatabase(from: database, to: temp)
                    if let complaint = DatabaseIntegrity.quickCheckFailure(atPath: temp.path) {
                        throw NSError(domain: "CoreBackup", code: 1, userInfo: [NSLocalizedDescriptionKey: complaint])
                    }
                    try FileManager.default.moveItem(at: temp, to: pending.appendingPathComponent("prepared-core.sqlite"))
                }
            },
            wantedExtraEntries: wantedExtraEntries,
            applyExtraEntry: applyExtraEntry,
            applySettings: { _ in })
        switch outcome {
        case .imported:
            if let adopted { applyTombstones(adopted, replacing: true) }
            return .imported
        case .tooLarge(let name):
            return .tooLarge(name)
        case .failure(let failure):
            return .failed(foreign ? "foreignBackup" : reason(failure))
        }
    }

    private static func isGooseStore(_ database: URL) throws -> Bool {
        var configuration = Configuration()
        configuration.readonly = true
        let queue = try DatabaseQueue(path: database.path, configuration: configuration)
        return try queue.read { db in
            try db.tableExists("grdb_migrations") && db.tableExists("device") && db.tableExists("hrSample")
        }
    }

    /// Where a restore leaves the backup's `settings.json` for the Android app to apply.
    public static func restoredSettingsURL(scratch: String) -> URL {
        URL(fileURLWithPath: scratch, isDirectory: true).appendingPathComponent("restored-settings.json")
    }

    /// Directory where restored extra sidecar entries (e.g. `goose_biohack.sqlite`, preferences) are placed.
    public static func restoredExtrasDirectoryURL(scratch: String) -> URL {
        URL(fileURLWithPath: scratch, isDirectory: true).appendingPathComponent("restored-extras", isDirectory: true)
    }

    /// Room's tombstone tables as the defaults lists the shared code reads (`Repository.dismissedSleepDefaultsKey`,
    /// its hidden-from-list twin and `WorkoutSource.dismissedDefaultsKey`). A restore replaces the lists; adopting
    /// a live install merges into what the core already holds.
    public static func applyTombstones(_ report: RoomStoreAdoption.Report, replacing: Bool) {
        let defaults = UserDefaults.standard
        func store(_ tokens: [String], _ key: String) {
            let kept = replacing ? [] : (defaults.stringArray(forKey: key) ?? [])
            var merged = kept
            for token in tokens where !merged.contains(token) { merged.append(token) }
            if merged.isEmpty { defaults.removeObject(forKey: key) } else { defaults.set(merged, forKey: key) }
        }
        store(report.dismissedSleepTokens, "sleep.dismissedSessions")
        store(report.hiddenDismissedSleepTokens, "sleep.dismissedSessions.hiddenFromList")
        store(report.dismissedWorkoutTokens, WorkoutSource.dismissedDefaultsKey)
    }

    private static func reason(_ failure: BackupArchive.RestoreFailure) -> String {
        switch failure {
        case .archiveUnreadable: return "archiveUnreadable"
        case .noDatabaseEntry: return "noDatabaseEntry"
        case .notSQLite: return "notSQLite"
        case .foreignBackup: return "foreignBackup"
        case .damaged: return "damaged"
        case .copyFailedKept: return "copyFailedKept"
        case .postRestoreRolledBack: return "postRestoreRolledBack"
        case .postRestoreRemoved: return "postRestoreRemoved"
        case .importFailed: return "importFailed"
        }
    }
}
