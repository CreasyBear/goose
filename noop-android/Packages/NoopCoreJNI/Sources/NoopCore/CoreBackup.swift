import Foundation
import StrandCore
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

    /// Writes a consistent SQLite snapshot and derives goal settings from that same snapshot before
    /// archiving and verifying it. Concurrent collection cannot make the two goal readouts disagree.
    /// `hostSettings` is the Android app's own `settings.json` (`BackupSettingsBridge.snapshotJson`, the whitelist
    /// the Apple apps write); the goal bundle from the snapshot is added to it.
    public static func export(store: WhoopStore, dbPath: String, to dest: String, scratch: String,
                              appVersion: String, appBuild: String, hostSettings: Data? = nil,
                              extraJSON: [String: Data] = [:],
                              extraFiles: [String: URL] = [:]) async -> Result {
        let fm = FileManager.default
        let destURL = URL(fileURLWithPath: dest)
        try? fm.removeItem(at: destURL)
        let snapshotDirectory = URL(fileURLWithPath: scratch, isDirectory: true)
            .appendingPathComponent("export-\(UUID().uuidString)", isDirectory: true)
        defer { try? fm.removeItem(at: snapshotDirectory) }
        do {
            try fm.createDirectory(at: snapshotDirectory, withIntermediateDirectories: true)
            let snapshot = snapshotDirectory.appendingPathComponent(BackupArchive.entryName)
            let goalImage = try await store.writeBackupSnapshot(to: snapshot.path)
            let preferences = try GoalPreferenceImage(serialized: goalImage)
            var values = hostSettings.map(BackupSettings.decode) ?? [:]
            if let goals = GoalBackupBundle.encode(from: preferences) { values[GoalBackupBundle.settingsKey] = goals }
            let settings = values.isEmpty ? nil : BackupSettings.encode(values)
            var manifest = BackupArchive.manifestJSON(appVersion: appVersion, appBuild: appBuild, platform: "android")
            if let hostSettings,
               let supplied = try JSONSerialization.jsonObject(with: hostSettings) as? [String: Any],
               let digest = supplied["gooseDoseJournalSha256"] as? String {
                var fields = try JSONSerialization.jsonObject(with: manifest) as? [String: Any] ?? [:]
                fields["gooseDoseJournalSha256"] = digest
                manifest = try JSONSerialization.data(withJSONObject: fields)
            }
            try BackupArchive.writeVerified(
                dbURL: snapshot, to: destURL, settingsJSON: settings,
                manifestJSON: manifest,
                extraJSON: extraJSON,
                extraFiles: extraFiles,
                scratchRoot: URL(fileURLWithPath: scratch, isDirectory: true))
            // Reclaim the full uncompressed snapshot immediately after archive creation & verification.
            try? fm.removeItem(at: snapshotDirectory)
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

    public static func restore(from source: String, toDatabaseAt dbPath: String, scratch: String,
                               allowOversize: Bool = false,
                               wantedExtraEntries: Set<String> = [],
                               extraOutputDir: URL? = nil,
                               applyExtraEntry: ((String, Data) -> Void)? = nil) -> Result {
        var adopted: RoomStoreAdoption.Report?
        let followedStrap = WhoopStore.followedStrap(inStoreAt: dbPath)
        let extrasDir = extraOutputDir ?? restoredExtrasDirectoryURL(scratch: scratch)
        let outcome = BackupArchive.restore(
            from: URL(fileURLWithPath: source), toDatabaseAt: dbPath,
            scratchRoot: URL(fileURLWithPath: scratch, isDirectory: true), allowOversize: allowOversize,
            adoptRoomStore: { room, destination in
                adopted = try RoomStoreAdoption.convert(roomPath: room.path, toStoreAt: destination.path)
            },
            prepareStagedDatabase: { database, settings in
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
            applyExtraEntry: { name, data in
                if let applyExtraEntry {
                    applyExtraEntry(name, data)
                } else {
                    let fm = FileManager.default
                    try? fm.createDirectory(at: extrasDir, withIntermediateDirectories: true)
                    let safeName = (name as NSString).lastPathComponent
                    try? data.write(to: extrasDir.appendingPathComponent(safeName), options: .atomic)
                }
            },
            applySettings: { settings in
                try? settings.write(to: restoredSettingsURL(scratch: scratch), options: .atomic)
            })
        switch outcome {
        case .imported:
            if let adopted { applyTombstones(adopted, replacing: true) }
            return .imported
        case .tooLarge(let name):
            return .tooLarge(name)
        case .failure(let failure):
            return .failed(reason(failure))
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
    static func applyTombstones(_ report: RoomStoreAdoption.Report, replacing: Bool) {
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
