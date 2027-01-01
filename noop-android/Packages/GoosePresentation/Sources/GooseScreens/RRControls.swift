import SwiftUI
import GooseDesignSystem

public enum RRControlsIntent { case playPause, output, compare }

public struct RRControls: View {
    public struct Read {
        let playing: Bool
        let unavailable: String?
        let output: String
        let comparison: String?
        let comparing: Bool

        public init(playing: Bool, unavailable: String?, output: String, comparison: String?, comparing: Bool) {
            self.playing = playing
            self.unavailable = unavailable
            self.output = output
            self.comparison = comparison
            self.comparing = comparing
        }
    }

    private let read: Read
    private let send: (RRControlsIntent) -> Void

    public init(read: Read, send: @escaping (RRControlsIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        VStack(spacing: 4) {
            PlayButton(playing: read.playing, unavailable: read.unavailable) { send(.playPause) }
            HStack {
                Button { send(.output) } label: {
                    Text(read.output).frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
                }
                .accessibilityLabel("Open R-R transport drawer")
                .accessibilityValue(read.output)
                .accessibilityIdentifier("rr.transport.open")
                Spacer()
                Button { send(.compare) } label: {
                    Text(read.comparison.map { read.comparing ? "Comparing · " + $0 : "Compare · " + $0 }
                         ?? (read.unavailable == nil ? "No prior night" : "Compare"))
                        .frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
                }
                .disabled(read.comparison == nil)
                .accessibilityIdentifier("rr.compare")
                .accessibilityAddTraits(read.comparing ? .isSelected : [])
            }
            .foregroundStyle(FoodTokens.textSecondary())
            .font(FoodType.detail)
        }.buttonStyle(.plain)
    }

    /// Inline and drawer controls share exactly one enabled state and accessible title.
    public struct PlayButton: View {
        public static let height: CGFloat = 52
        public static let playTitle = "Play R-R Rhythm"
        private let playing: Bool
        private let unavailable: String?
        private let onToggle: () -> Void

        public init(playing: Bool, unavailable: String?, onToggle: @escaping () -> Void) {
            self.playing = playing
            self.unavailable = unavailable
            self.onToggle = onToggle
        }

        public var title: String { unavailable ?? (playing ? "Stop" : Self.playTitle) }
        public var canPlay: Bool { unavailable == nil }

        public var body: some View {
            Button(action: onToggle) {
                Text(title)
                    .font(FoodType.button)
                    .lineLimit(1)
                    .minimumScaleFactor(0.6)
                    .foregroundStyle(unavailable == nil ? FoodTokens.textOnMain : FoodTokens.textTertiary())
                    .frame(maxWidth: .infinity)
                    .frame(height: Self.height)
                    .background(unavailable == nil ? FoodTokens.textPrimary : FoodTokens.raised, in: Capsule())
            }
            .buttonStyle(.plain)
            .disabled(!canPlay)
            .accessibilityLabel(title)
            .accessibilityIdentifier("micro.phaseEngine")
        }
    }

    /// The host owns the persisted choice and resolves the caption against sound and haptic permissions.
    public struct OutputSwitch<Mode: RawRepresentable & Hashable>: View where Mode.RawValue == String {
        @Binding private var selection: Mode
        private let modes: [Mode]
        private let label: (Mode) -> String
        private let caption: String

        public init(selection: Binding<Mode>, modes: [Mode], label: @escaping (Mode) -> String, caption: String) {
            _selection = selection
            self.modes = modes
            self.label = label
            self.caption = caption
        }

        public var body: some View {
            VStack(alignment: .leading, spacing: 8) {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 24) { choices }.fixedSize(horizontal: true, vertical: false)
                    VStack(alignment: .leading, spacing: 0) { choices }
                }
                Text(caption)
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textTertiary())
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("rr.mode.caption")
            }
            .accessibilityElement(children: .contain)
        }

        private var choices: some View {
            ForEach(modes, id: \.self) { mode in
                let selected = mode == selection
                Button { selection = mode } label: {
                    Text(label(mode))
                        .font(FoodType.choice)
                        .foregroundStyle(selected ? FoodTokens.textPrimary : FoodTokens.textSecondary())
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                        .overlay(alignment: .bottom) {
                            if selected { Rectangle().fill(FoodTokens.textPrimary).frame(height: 2) }
                        }
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(selected ? .isSelected : [])
                .accessibilityIdentifier("rr.mode.\(mode.rawValue)")
            }
        }
    }
}
