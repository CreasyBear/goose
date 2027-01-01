import SwiftUI

public enum SourcesPageIntent { case privacy }

/// The live strap, sample switch and system pickers stay bound to the native source rows.
public struct SourcesPage: View {
    let read: DataSettingsRead
    let send: (SourcesPageIntent) -> Void

    public init(read: DataSettingsRead, send: @escaping (SourcesPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            Text("Apple Health").font(.headline)
            if let restriction = read.restriction {
                Text(restriction)
            } else {
                Text("Revoking access stops new reads. Records you already imported stay on this iPhone.")
                    .foregroundStyle(BehavioursDesign.textSecondary)
                DataAction(title: "Apple Health & Privacy Disclosure", id: "sources.openPrivacy",
                           enabled: read.canOpenSettings) { send(.privacy) }
            }
        }
    }
}
