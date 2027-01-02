import SwiftUI

public struct ECGRead: Sendable {
    public struct Strip: Identifiable, Sendable {
        public let id, date: String
        public let seconds: Int
        public let bpm: Int?
        public init(id: String, date: String, seconds: Int, bpm: Int?) {
            self.id = id
            self.date = date
            self.seconds = seconds
            self.bpm = bpm
        }
    }

    public enum Capability: Sendable, Equatable {
        case sample, unavailable(String), ready
        var reason: String? {
            switch self {
            case .sample: "Recording and export are unavailable in Sample."
            case .unavailable(let reason): reason
            case .ready: nil
            }
        }
    }

    public enum Capture: Sendable, Equatable {
        case idle, waiting, recording(seconds: Int, bpm: Int?), retryAvailable, saved, failed(String)
    }

    let strips: [Strip]
    let selected: Strip?
    let capability: Capability
    let capture: Capture
    public init(strips: [Strip], selectedID: String? = nil, capability: Capability, capture: Capture = .idle) {
        self.strips = capability == .sample ? [] : strips
        self.selected = self.strips.first { $0.id == selectedID }
        self.capability = capability
        self.capture = capture
    }
}

public enum ECGArchivePageIntent { case record, open(String) }

public struct ECGArchivePage: View {
    let read: ECGRead
    let send: (ECGArchivePageIntent) -> Void
    public init(read: ECGRead, send: @escaping (ECGArchivePageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        LazyVStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            if read.strips.isEmpty && read.capability != .sample {
                Text("No recordings yet").font(.headline)
                Text("A single-lead trace from the clasp is saved on this phone.")
                    .foregroundStyle(BehavioursDesign.textSecondary)
            }
            Button("Record ECG") { send(.record) }
                .frame(maxWidth: .infinity, minHeight: BehavioursDesign.ctaHeight)
                .background(BehavioursDesign.pressed, in: Capsule())
                .disabled(read.capability != .ready)
                .opacity(read.capability == .ready ? 1 : 0.55)
                .accessibilityIdentifier("ecg.record")
            if let reason = read.capability.reason {
                Text(reason).foregroundStyle(BehavioursDesign.textSecondary)
            }
            ForEach(read.strips) { strip in
                Button { send(.open(strip.id)) } label: {
                    HStack {
                        Text(strip.date)
                        Spacer()
                        Text("\(strip.seconds) s")
                        if let bpm = strip.bpm { Text("\(bpm) bpm") }
                        Image(systemName: "chevron.right").font(.caption)
                    }.frame(minHeight: BehavioursDesign.minTapTarget).contentShape(Rectangle())
                }.accessibilityIdentifier("ecg.strip.\(strip.id)")
                BehavioursRowHairline()
            }
            BehavioursSectionHeading(title: "About these recordings").padding(.top, BehavioursDesign.s24)
            Text("Goose shows the trace. It does not look for a heart condition.")
                .foregroundStyle(BehavioursDesign.textSecondary)
        }
        .foregroundStyle(BehavioursDesign.textPrimary)
        .buttonStyle(BehavioursPressButtonStyle())
    }
}
