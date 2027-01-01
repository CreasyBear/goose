import GooseAppState
import GooseCore
import GooseScreens
import SwiftUI

/// The same retry owner serves the lock check and an explicit retry. The controller
/// owns the only probe and invalidates older answers when its source changes.
struct LockedRecoveryView: View {
    @Environment(GooseAppModel.self) private var model
    @State private var pending: EntrySession?
    @State private var failure: (session: EntrySession, time: String)?

    var body: some View {
        let session = EntrySession(model)
        let state = GooseCore.recoveryState(.init(generation: session.generation, kind: .locked, busy: pending != nil))
        let failedAt = failure?.session == session ? failure?.time : nil
        GooseSettingsPage(header: GooseHeader(title: "Goose"), card: {
            LockedPage(read: .init(generation: state.generation, content: .locked(failedAt: failedAt),
                                   enabled: state.canRetry && session.current(model, locked: true))) { intent in
                switch intent {
                case .retry(let generation), .checkStatus(let generation):
                    guard generation == state.generation, session.current(model, locked: true),
                          state.admits(.init(generation: EntrySession(model).generation, kind: .locked, busy: pending != nil))
                    else { return }
                    pending = session
                    failure = nil
                    Task { @MainActor in
                        defer { pending = nil }
                        guard session.current(model, locked: true) else { return }
                        await model.reloadDataPresence()
                        guard session.current(model, locked: true) else { return }
                        let now = model.sessionSnapshot()
                        failure = (session, GooseFormat.clock24(Int64(now.instant.timeIntervalSince1970), now.zone))
                    }
                }
            }
        }, sections: [])
        .accessibilityIdentifier("arrival.locked")
    }
}

/// The native host supplies the actual restart operation and its current offer.
/// iOS has no generic programmatic process restart.
struct RestartRecoveryView: View {
    let snapshot: RecoverySnapshot
    let title: String
    let detail: String
    let current: () -> RecoverySnapshot?
    let restart: () -> Void
    @State private var sent: Int64?

    var body: some View {
        let state = GooseCore.recoveryState(snapshot)
        if state.kind == .restart {
            GooseSettingsPage(header: GooseHeader(title: "Goose"), card: {
                RestartPage(read: .init(generation: state.generation, content: .restart(title: title, detail: detail),
                                        enabled: state.canRestart && sent != state.generation)) { intent in
                    guard case .restart(let generation) = intent, generation == state.generation,
                          sent != generation, state.admits(current()) else { return }
                    sent = generation
                    restart()
                }
            }, sections: [])
        }
    }
}

extension SafeModeDiagnosticsStore {
    /// A failed file must not look like a successful read of an empty directory.
    static func reports(in directory: URL) -> GooseScreens.RecoveryRead.Logs {
        do {
            let files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil,
                                                                     options: .skipsHiddenFiles)
                .filter { ["log", "txt", "ips", "crash"].contains($0.pathExtension.lowercased()) }
                .sorted { $0.lastPathComponent > $1.lastPathComponent }.prefix(5)
            guard !files.isEmpty else { return .missing }
            var entries = [String]()
            for url in files {
                let file = try FileHandle(forReadingFrom: url)
                defer { try? file.close() }
                guard let data = try file.read(upToCount: 8_192), !data.isEmpty else { return .failed }
                entries.append(redact(String(decoding: data, as: UTF8.self)))
            }
            return .entries(entries)
        } catch {
            return .failed
        }
    }
}

struct CrashSafeModeView: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss
    @AppStorage(SafeModeDiagnosticsStore.safeModeKey) private var safeModeEnabled = false
    @State private var logs: GooseScreens.RecoveryRead.Logs = .unavailable
    @State private var loaded: EntrySession?
    @State private var note: String?

    var body: some View {
        let session = EntrySession(model)
        let live = session.current(model)
        let state = GooseCore.recoveryState(.init(generation: session.generation, kind: .safeMode, busy: !live))
        let content = GooseScreens.RecoveryRead.Content.safeMode(
            enabled: live && safeModeEnabled, logs: live && loaded == session ? logs : .unavailable,
            backup: live && navigator != nil
        )
        GooseSettingsPage(header: GooseHeader(title: "Safe mode", back: GooseAction(label: "Back") { dismiss() }), card: {
            SafeModePage(read: .init(generation: state.generation, content: content, enabled: state.canRestart,
                                     notice: live && loaded == session ? note : nil)) { intent in
                guard session.current(model), state.admits(.init(generation: EntrySession(model).generation, kind: .safeMode))
                else { return }
                switch intent {
                case .setEnabled(let next, _):
                    safeModeEnabled = next
                    note = next ? "Safe mode armed for next launch." : "Standard startup restored."
                case .backup: navigator?.open(.backupRestore)
                case .refresh: readLogs(session)
                case .clear:
                    SafeModeDiagnosticsStore.clearLogs()
                    readLogs(session)
                    if case .missing = logs { note = "Local diagnostic logs cleared." }
                    else { note = "Couldn’t clear all the reports." }
                }
            }
        }, sections: [])
        .toolbar(.hidden, for: .navigationBar)
        .accessibilityIdentifier("screen.crashSafeMode")
        .task(id: live ? session : nil) { readLogs(session) }
    }

    private func readLogs(_ session: EntrySession) {
        note = nil
        loaded = session
        guard session.current(model) else { logs = .unavailable; return }
        do {
            logs = SafeModeDiagnosticsStore.reports(in: try SafeModeDiagnosticsStore.diagnosticsDirectory())
        } catch { logs = .failed }
    }
}

struct DataUpdateView: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss
    @State private var refreshing = false
    @State private var failed: EntrySession?

    var body: some View {
        let session = EntrySession(model)
        let live = session.current(model)
        let state = GooseCore.recoveryState(.init(generation: session.generation, kind: .update, busy: refreshing))
        GooseSettingsPage(header: GooseHeader(title: "Data update", back: GooseAction(label: "Back") { dismiss() }), card: {
            UpdatePage(read: .init(generation: state.generation,
                                   content: .update(status(session), diagnostics: live && navigator != nil),
                                   enabled: live && !refreshing)) { intent in
                guard session.current(model), !refreshing else { return }
                switch intent {
                case .diagnostics: navigator?.open(.hardwareTelemetryTab(.diagnostics))
                case .refresh:
                    refreshing = true
                    failed = nil
                    Task { @MainActor in
                        defer { refreshing = false }
                        guard session.current(model) else { return }
                        model.refresh()
                        model.refreshHealthStatus()
                        await model.settle()
                        guard session.current(model) else { return }
                        await model.reloadDataPresence()
                        guard session.current(model) else { return }
                        if model.loadError != nil || model.selectedRead.bundle == nil { failed = session }
                    }
                }
            }
        }, sections: [])
        .toolbar(.hidden, for: .navigationBar)
        .accessibilityIdentifier("screen.dataUpdate")
    }

    private func status(_ session: EntrySession) -> GooseScreens.RecoveryRead.Update {
        guard session.current(model) else {
            return .paused(model.inSample ? GooseInSample.note : "Wait for your data to open.")
        }
        if refreshing { return .working("Refreshing the local snapshot.") }
        if failed == session || model.loadError != nil { return .failed("Couldn’t refresh the local snapshot.") }
        guard let bundle = model.selectedRead.bundle else { return .paused("Waiting for a local snapshot.") }
        return .snapshot(revision: String(model.bundleSerial), day: GooseFormat.isoDay(bundle.trends.endDayIso),
                         zone: bundle.timeZone.identifier)
    }
}
