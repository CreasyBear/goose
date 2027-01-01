import SwiftUI
import GooseDesignSystem

public enum TimelinePageIntent: String, CaseIterable {
    case hour = "1h", timeline = "36h", shortTrend = "21d", longTrend = "90d"
    case now, key, latestCaffeine, behaviours
}

public struct TimelinePage: View {
    public struct Read {
        let anchor: String
        let latest: String
        let showBehaviours: Bool

        public init(anchor: String, latest: String, showBehaviours: Bool) {
            self.anchor = anchor
            self.latest = latest
            self.showBehaviours = showBehaviours
        }
    }

    private let read: Read
    private let send: (TimelinePageIntent) -> Void

    public init(read: Read, send: @escaping (TimelinePageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        VStack(spacing: 8) {
            HStack {
                ForEach([TimelinePageIntent.hour, .timeline, .shortTrend, .longTrend], id: \.self) { scale in
                    Button { send(scale) } label: {
                        Text(scale.rawValue)
                            .frame(maxWidth: .infinity, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .overlay(alignment: .bottom) {
                        if scale == .timeline { Capsule().frame(height: 2).allowsHitTesting(false) }
                    }
                    .accessibilityIdentifier("timeline.scale.\(scale.rawValue)")
                    .accessibilityAddTraits(scale == .timeline ? .isSelected : [])
                }
            }
            HStack {
                Button { send(.now) } label: {
                    Text(read.anchor).frame(minWidth: 44, minHeight: 44, alignment: .leading).contentShape(Rectangle())
                }.accessibilityIdentifier("timeline.now")
                Spacer()
                Button { send(.key) } label: {
                    Text("Key").frame(minWidth: 44, minHeight: 44, alignment: .trailing).contentShape(Rectangle())
                }.accessibilityIdentifier("timeline.key")
            }
            Button { send(.latestCaffeine) } label: {
                HStack {
                    Text("Latest caffeine")
                    Spacer()
                    Text(read.latest).foregroundStyle(FoodTokens.textSecondary())
                    Image(systemName: "chevron.right").font(FoodType.detail)
                }
                .frame(maxWidth: .infinity, minHeight: 44)
                .contentShape(Rectangle())
            }.accessibilityIdentifier("timeline.latestCaffeine")
            if read.showBehaviours {
                Button { send(.behaviours) } label: {
                    Text("Behaviours").frame(maxWidth: .infinity, minHeight: 44).contentShape(Rectangle())
                }
            }
        }
        .font(FoodType.choice)
        .foregroundStyle(FoodTokens.textPrimary)
        .buttonStyle(.plain)
    }
}
