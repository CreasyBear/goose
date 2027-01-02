import SwiftUI

public struct BluetoothGate: Identifiable, Sendable {
    public enum ID: String, Sendable { case historyAck, persistentWrites }
    public let id: ID
    public let title: String
    public let on, enabled: Bool
    public init(id: ID, title: String, on: Bool, enabled: Bool) {
        self.id = id
        self.title = title
        self.on = on
        self.enabled = enabled
    }
}

public enum BluetoothSafetyPageIntent { case change(BluetoothGate.ID, Bool) }

public struct BluetoothSafetyPage: View {
    let read: DiagnosticsRead
    let send: (BluetoothSafetyPageIntent) -> Void
    public init(read: DiagnosticsRead, send: @escaping (BluetoothSafetyPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            Text("Everything here is off until you turn it on. Goose never sends a command that restarts, erases, resets or updates the strap.")
                .foregroundStyle(BehavioursDesign.textSecondary)
            BehavioursSectionHeading(title: "On the strap").padding(.top, BehavioursDesign.s24)
            ForEach(read.gates) { gate in
                Toggle(gate.title, isOn: Binding(get: { gate.on }, set: { send(.change(gate.id, $0)) }))
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .disabled(!gate.enabled)
                    .accessibilityIdentifier("more.gate.\(gate.id.rawValue)")
                BehavioursRowHairline()
            }
            Text(read.gateDetail).foregroundStyle(BehavioursDesign.textSecondary)
            if read.sample {
                Text("Locked in sample data. Exit sample to edit.").accessibilityIdentifier("more.gate.sampleNote")
            }
        }.foregroundStyle(BehavioursDesign.textPrimary)
    }
}
