import SwiftUI

/// Presentation values only. Native hosts keep URLs, security scopes, prompts and journal handles.
public struct DataSettingsRead: Sendable {
    let restriction, status, notice: String?
    let canExport, canRestore, canOpenSettings: Bool

    public init(restriction: String? = nil, status: String? = nil, notice: String? = nil,
                canExport: Bool = false, canRestore: Bool = false, canOpenSettings: Bool = false) {
        self.restriction = restriction
        self.status = status
        self.notice = notice
        self.canExport = canExport
        self.canRestore = canRestore
        self.canOpenSettings = canOpenSettings
    }
}

struct DataAction: View {
    let title: String
    let id: String
    let enabled: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title).font(.body.weight(.semibold))
                .frame(maxWidth: .infinity, minHeight: BehavioursDesign.ctaHeight)
                .background(BehavioursDesign.pressed, in: Capsule())
        }
        .buttonStyle(.plain).disabled(!enabled).opacity(enabled ? 1 : 0.5)
        .accessibilityIdentifier(id)
    }
}

public enum BackupPageIntent { case export, restore }

public struct BackupPage: View {
    let read: DataSettingsRead
    let send: (BackupPageIntent) -> Void

    public init(read: DataSettingsRead, send: @escaping (BackupPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            if let restriction = read.restriction {
                Text(restriction)
            } else {
                Text("Back up").font(.title3.bold())
                Text("Save a copy to Files. Anyone with the file can read it. Choose a private location.")
                    .foregroundStyle(BehavioursDesign.textSecondary)
                DataAction(title: "Export local backup", id: "backup.export", enabled: read.canExport) { send(.export) }
                if let status = read.status { Text(status).accessibilityIdentifier("backup.status") }
                if let notice = read.notice { Text(notice).accessibilityIdentifier("source.notice") }
                Text("Restore").font(.title3.bold()).padding(.top, BehavioursDesign.s12)
                Text("Choose a backup in Files. Goose asks before replacing your data.")
                    .foregroundStyle(BehavioursDesign.textSecondary)
                DataAction(title: "Import backup", id: "backup.import", enabled: read.canRestore) { send(.restore) }
            }
        }
    }
}
