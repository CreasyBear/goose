import Foundation
import WidgetKit

/// The marker belongs to this installation. It never travels in portable preferences
/// or in the archive's database files. Tests supply the directory of their own journal.
struct GooseWidgetSession: Sendable {
    let prefs: GooseDosePrefs
    let directory: URL?
    @TaskLocal static var replacement: GooseWidgetSession?

    init(defaults: UserDefaults, directory: URL?) {
        self.directory = directory
        prefs = GooseDosePrefs(defaults: defaults, directory: directory)
    }

    static func replacing(in directory: URL?) -> Self? {
        guard let directory else { return nil }
        if let replacement, replacement.directory?.standardizedFileURL.path == directory.standardizedFileURL.path {
            return replacement
        }
        guard directory.standardizedFileURL.path == WidgetSnapshot.sharedContainer()?.standardizedFileURL.path,
              let group = GooseDosePrefs.group else { return nil }
        return Self(defaults: group.defaults, directory: directory)
    }

    func invalidate(live: Bool) throws {
        guard directory != nil else { return }
        try prefs.publishGeneration(live ? Int64.random(in: 1 ... .max) : -1)
        WidgetCenter.shared.reloadTimelines(ofKind: GooseDosePrefs.widgetKind)
    }

    func restoreAfterRollback(_ previous: Int64) throws {
        guard let directory, prefs.restoreSettled else { return }
        let file = directory.appendingPathComponent(".goose-widget-generation")
        if previous == 0 { try FileManager.default.removeItem(at: file) }
        else { try GooseDosePrefs.publish(Data(String(previous).utf8), to: file) }
        WidgetCenter.shared.reloadTimelines(ofKind: GooseDosePrefs.widgetKind)
    }

    /// Only a deliberate pause may be repaired. Corrupt or unreadable markers stay closed.
    func resumeIfPaused() throws {
        guard let directory, prefs.liveGeneration == nil else { return }
        guard try Data(contentsOf: directory.appendingPathComponent(".goose-widget-generation")) == Data("-1".utf8)
        else { throw GooseWriterAdmission.Refusal.stale }
        try invalidate(live: true)
    }

    func revokeNativeAccess() {
        guard directory != nil else { return }
        do { try prefs.setNativeAvailable(false) }
        catch { try? invalidate(live: false) }
        WidgetCenter.shared.reloadTimelines(ofKind: GooseDosePrefs.widgetKind)
    }

    func transition(live: Bool, admission: GooseWriterAdmission, expected: UInt64? = nil) async throws {
        guard let directory else { return }
        try await admission.withSendableWriter(.liveJournal, expected: expected) { _ in
            let lock = try GooseStoreFileLock(directory: directory, exclusive: true)
            defer { withExtendedLifetime(lock) {} }
            if live {
                guard prefs.restoreSettled else { throw POSIXError(.EBUSY) }
                try resumeIfPaused()
                try prefs.setNativeAvailable(true)
                WidgetCenter.shared.reloadTimelines(ofKind: GooseDosePrefs.widgetKind)
            } else { try invalidate(live: false) }
        }
    }
}
