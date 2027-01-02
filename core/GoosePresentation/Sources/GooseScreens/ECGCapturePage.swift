import SwiftUI

public enum ECGCapturePageIntent { case start, retry, cancel }

public struct ECGCapturePage: View {
    @State private var consent = false
    let read: ECGRead
    let send: (ECGCapturePageIntent) -> Void
    public init(read: ECGRead, send: @escaping (ECGCapturePageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: BehavioursDesign.s20) {
                Text("Record ECG").font(.title)
                if let reason = read.capability.reason, read.capture == .idle || read.capture == .retryAvailable || read.capability == .sample {
                    Text(reason)
                } else {
                    switch read.capture {
                    case .idle, .retryAvailable:
                        approval
                    case .waiting: Text("Waiting for your finger")
                    case .recording(let seconds, let bpm):
                        Text("\(seconds) s").font(.largeTitle.monospacedDigit())
                        Text(bpm.map { "\($0) bpm" } ?? "Heart rate not measured")
                    case .saved: Text("Recording saved")
                    case .failed(let reason): Text(reason)
                    }
                }
                Button("Close") { send(.cancel) }
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .accessibilityIdentifier("ecg.close")
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(BehavioursDesign.pageMargin)
        }
    }

    @ViewBuilder private var approval: some View {
        let retry = read.capture == .retryAvailable
        if retry {
            Text("Inconclusive. This phone didn’t save the trace. You can try once more. Goose can save a second inconclusive trace on this phone.")
        }
        Text("Rest a finger of your other hand on the clasp. Keep still while the trace is recorded.")
        Toggle(isOn: $consent) {
            Text("Allow this experimental recording to save ECG data on the strap and phone.")
                .fixedSize(horizontal: false, vertical: true)
        }
        .accessibilityIdentifier("ecg.consent")
        .onDisappear { consent = false }
        Button(retry ? "Try again" : "Start recording") {
            consent = false
            send(retry ? .retry : .start)
        }
        .frame(minHeight: BehavioursDesign.minTapTarget)
        .disabled(!consent)
        .accessibilityIdentifier("ecg.start")
    }
}
