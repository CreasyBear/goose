import SwiftUI

public enum ECGDetailPageIntent { case requestDeletion(String) }

/// The host supplies the calibrated plot and interval instruments.
public struct ECGDetailPage: View {
    let read: ECGRead
    let send: (ECGDetailPageIntent) -> Void
    public init(read: ECGRead, send: @escaping (ECGDetailPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        if let strip = read.selected {
            VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
                Text(strip.date).font(.headline)
                HStack {
                    Text("One lead · \(strip.seconds) s")
                    Spacer()
                    Text(strip.bpm.map { "\($0) bpm" } ?? "Heart rate unavailable")
                }.foregroundStyle(BehavioursDesign.textSecondary)
                Button("Delete recording", role: .destructive) { send(.requestDeletion(strip.id)) }
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .accessibilityIdentifier("ecg.delete")
            }
        }
    }
}
