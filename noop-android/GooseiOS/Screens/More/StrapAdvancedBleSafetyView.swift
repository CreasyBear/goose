import GooseAppState
import GooseBiohack
import GooseScreens
import StrandCore
import SwiftUI

typealias StrapAdvancedBleSafetyView = BluetoothSafetyRoute

struct BluetoothSafetyRoute: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var pending: Confirmation?

    private struct Confirmation: Identifiable {
        let id: BluetoothGate.ID
        let generation: UInt64
        let owner: StrapLinkSignals.Owner?
    }

    private var read: GooseScreens.DiagnosticsRead {
        var read = GooseScreens.DiagnosticsRead()
        read.sample = model.diagnosticsAccess.sample
        let allowed = model.diagnosticsAccess.live
        let controls = model.strapControls
        if GooseBleSafetyGates.historyAckOffered {
            read.gates.append(BluetoothGate(id: .historyAck, title: GooseFormatter.tellStrap(),
                on: allowed && model.bleGates.historyAckEnabled, enabled: allowed && controls.contains(.historyAckGate)))
        }
        read.gates.append(BluetoothGate(id: .persistentWrites, title: "Change strap settings",
            on: allowed && model.bleGates.persistentStrapWritesEnabled, enabled: allowed && controls.contains(.persistentWritesGate)))
        let historyDetail = GooseBleSafetyGates.historyAckOffered
            ? GooseFormatter.tellStrapCost(on: allowed && model.bleGates.historyAckEnabled)
            : GooseFormatter.tellStrapNotOffered()
        read.gateDetail = "\(historyDetail) Goose does not write the strap’s name or options unless you turn on Change strap settings."
        return read
    }

    var body: some View {
        GooseSettingsPage(header: GooseHeader(title: "Advanced Bluetooth", back: GooseAction(label: "Back") { dismiss() }),
                          card: { BluetoothSafetyPage(read: read, send: change) }, sections: [])
            .accessibilityIdentifier("screen.strapAdvancedBleSafety")
            .onChange(of: model.liveSourceGeneration) { _, _ in pending = nil }
            .onChange(of: model.diagnosticsAccess.live) { _, _ in pending = nil }
            .alert(item: $pending) { request in
                let history = request.id == .historyAck
                return Alert(
                    title: Text(history ? GooseFormatter.tellStrapQuestion() : "Change strap settings?"),
                    message: Text(history
                        ? "\(GooseFormatter.tellStrapCost(on: true))\n\n\(GooseFormatter.tellStrapCost(on: false))"
                        : "Goose can then write the strap’s name and options. They are stored on the strap, and stay there also when this is off again."),
                    primaryButton: .destructive(Text(history ? GooseFormatter.tellStrapButton(on: true) : "Turn on")) {
                        apply(request, on: true)
                    },
                    secondaryButton: .cancel(Text(history ? GooseFormatter.tellStrapButton(on: false) : "Keep off")))
            }
    }

    private func change(_ intent: BluetoothSafetyPageIntent) {
        guard case let .change(id, on) = intent, model.diagnosticsAccess.live else { return }
        let request = Confirmation(id: id, generation: model.liveSourceGeneration, owner: model.strap?.live.linkOwner)
        if on { pending = request } else { apply(request, on: false) }
    }

    private func apply(_ request: Confirmation, on: Bool) {
        guard model.diagnosticsAccess.live, request.generation == model.liveSourceGeneration,
              request.owner == model.strap?.live.linkOwner,
              read.gates.contains(where: { $0.id == request.id && $0.enabled && $0.on != on }) else { return }
        switch request.id {
        case .historyAck: model.bleGates.historyAckEnabled = on
        case .persistentWrites: model.bleGates.persistentStrapWritesEnabled = on
        }
    }
}
