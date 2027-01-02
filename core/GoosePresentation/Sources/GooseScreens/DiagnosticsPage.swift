import SwiftUI

/// Display values only. Neither a device identifier nor a store crosses this boundary.
public struct DiagnosticsRead: Sendable {
    public var link = "Not connected"
    public var battery: String?
    public var synced: String?
    public var revision: Int?
    public var rrCount: Int?
    public var sample = false
    public var canOpenArchive = false
    public var canReviewLog = false
    public var motionCount: Int?
    public var motionStatus = "Reading…"
    public var latest: String?
    public var rate: String?
    public var interrupted = false
    public var alternateSource = false
    public var gates: [BluetoothGate] = []
    public var gateDetail = ""
    public init() {}
}

public enum DiagnosticsPageIntent { case strap, rr, archive, safeMode, log, motion, bluetooth }

public struct DiagnosticsPage: View {
    let read: DiagnosticsRead
    let send: (DiagnosticsPageIntent) -> Void
    public init(read: DiagnosticsRead, send: @escaping (DiagnosticsPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(title: "Connection")
            link("Strap", .strap, value: read.link)
            fact("Last full sync", read.synced)
            fact("Battery", read.battery)
            if let revision = read.revision { fact("Snapshot revision", String(revision)) }
            fact("Storage", read.sample ? "Sample sandbox" : "On-device store")
            BehavioursSectionHeading(title: "Readings").padding(.top, BehavioursDesign.s24)
            link("R-R intervals", .rr, value: read.rrCount.map { "\($0) in buffer" })
            link("ECG recordings", .archive).disabled(!read.canOpenArchive)
                .accessibilityIdentifier("telemetry.openEcgArchive")
            fact(read.alternateSource ? "Motion samples, other strap" : "Motion samples, last hour", read.motionCount.map(String.init) ?? read.motionStatus)
            BehavioursSectionHeading(title: "Logs").padding(.top, BehavioursDesign.s24)
            link("Strap log", .log, value: read.canReviewLog ? "Review and share" : "Unavailable")
                .disabled(!read.canReviewLog)
            link("Crash logs and Safe Mode", .safeMode)
            BehavioursSectionHeading(title: "For testing").padding(.top, BehavioursDesign.s24)
            link("Motion recording", .motion)
            link("Advanced Bluetooth", .bluetooth)
        }
        .foregroundStyle(BehavioursDesign.textPrimary)
        .buttonStyle(BehavioursPressButtonStyle())
        .accessibilityIdentifier("telemetry.diagnosticsLedger")
    }

    private func fact(_ title: String, _ value: String?) -> some View {
        VStack(spacing: 0) {
            LabeledContent(title, value: value ?? "Not known").frame(minHeight: BehavioursDesign.minTapTarget)
            BehavioursRowHairline()
        }
    }

    private func link(_ title: String, _ intent: DiagnosticsPageIntent, value: String? = nil) -> some View {
        Button { send(intent) } label: {
            HStack {
                Text(title)
                Spacer()
                if let value { Text(value).foregroundStyle(BehavioursDesign.textSecondary) }
                Image(systemName: "chevron.right").font(.caption)
            }.frame(minHeight: BehavioursDesign.minTapTarget).contentShape(Rectangle())
        }
    }
}
