import SwiftUI

public enum MotionPageIntent { case strap }

public struct MotionPage: View {
    let read: DiagnosticsRead
    let send: (MotionPageIntent) -> Void
    public init(read: DiagnosticsRead, send: @escaping (MotionPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(title: "Movement")
            Text("Three directions, in g · Last hour").foregroundStyle(BehavioursDesign.textSecondary)
            BehavioursRowHairline()
            if read.alternateSource { Text("From another saved strap") }
            if let latest = read.latest {
                Text(latest).monospacedDigit()
                if let rate = read.rate { Text(rate).monospacedDigit() }
                if read.interrupted { Text("Gap in readings. Showing the latest continuous stretch.") }
            } else {
                Text(read.motionStatus).foregroundStyle(BehavioursDesign.textSecondary)
                    .frame(maxWidth: .infinity, minHeight: 112)
            }
            BehavioursRowHairline()
            Text("High-rate motion recording and turning data are unavailable on this phone.")
                .foregroundStyle(BehavioursDesign.textSecondary)
            Button("Strap") { send(.strap) }.frame(minHeight: BehavioursDesign.minTapTarget)
        }.foregroundStyle(BehavioursDesign.textPrimary)
    }
}
