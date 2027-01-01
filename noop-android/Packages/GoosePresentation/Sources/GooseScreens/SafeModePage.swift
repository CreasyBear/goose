import SwiftUI

public enum SafeModePageIntent {
    case setEnabled(Bool, Int64), backup(Int64), refresh(Int64), clear(Int64)
}

public struct SafeModePage: View {
    let read: RecoveryRead
    let send: (SafeModePageIntent) -> Void

    public init(read: RecoveryRead, send: @escaping (SafeModePageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        if case let .safeMode(enabled, logs, backup) = read.content {
            VStack(alignment: .leading, spacing: 16) {
                RecoveryCard(title: enabled ? "Safe mode on" : "Standard mode",
                             detail: "Safe mode limits optional background work on the next launch.") {
                    Toggle("Enable safe mode on next launch", isOn: Binding(
                        get: { enabled }, set: { send(.setEnabled($0, read.generation)) }
                    )).disabled(!read.enabled).accessibilityIdentifier("safeMode.toggle")
                    if enabled {
                        FoodCapsuleButton(title: "Leave safe mode", kind: .main, enabled: read.enabled) {
                            send(.setEnabled(false, read.generation))
                        }
                    }
                    if backup {
                        FoodCapsuleButton(title: "Back up", kind: .secondary, enabled: read.enabled) {
                            send(.backup(read.generation))
                        }
                    }
                }
                Text("Crash reports").font(FoodType.sectionTitle)
                Group {
                    switch logs {
                    case .unavailable: Text("Crash reports are unavailable here.")
                    case .missing: Text("No crash logs")
                    case .failed: Text("Couldn’t read the crash reports. Try again.").foregroundStyle(FoodTokens.low)
                    case .entries(let entries):
                        ForEach(entries.indices, id: \.self) { i in
                            Text(verbatim: entries[i]).font(FoodType.raw).textSelection(.enabled)
                            Divider()
                        }
                    }
                }.accessibilityIdentifier("safeMode.logsWell")
                if let notice = read.notice { Text(notice).font(FoodType.body) }
                if case .unavailable = logs {
                    EmptyView()
                } else {
                    FoodCapsuleButton(title: "Refresh logs", kind: .secondary, enabled: read.enabled,
                                      accessibilityId: "safeMode.refresh") { send(.refresh(read.generation)) }
                    if case .entries = logs {
                        FoodCapsuleButton(title: "Clear logs", kind: .destructive, enabled: read.enabled,
                                          accessibilityId: "safeMode.clear") { send(.clear(read.generation)) }
                    }
                }
            }.foregroundStyle(FoodTokens.textPrimary)
        }
    }
}
