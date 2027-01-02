import GooseAppState
import SwiftUI

enum GooseButtonKind: Hashable, Sendable {
    /// White with dark text: the one thing this screen is for. At most one on a screen.
    case main
    /// The other choice.
    case secondary
    /// Delete, discard, clear, forget: whatever loses something. Its label names the thing: "Delete Vial B".
    case destructive
    /// Text only: a small action in a header, a section or a line.
    case quiet
}

/// The one button. The twin of `GooseButton.kt`: same name, same parameters.
///
/// - `label` always wraps and is never cut. When the button is off it says what is missing: "Choose how often", "Enter the
///   amount". Never pass a greyed "Save". The button keeps its full height.
/// - `opensPage` puts a chevron after a quiet button while a tap opens it; `.down` stands after the label, and any other
///   `icon` stands before one that acts at once.
/// - `working` keeps the label and puts a turning ring before it. A second tap does nothing.
/// - It asks nothing itself, a destructive one neither.
///
/// Every kind but quiet is as wide as the room it gets, so one that stands alone fills the page. Beside a main button the
/// other one keeps the width of its own words and the main one takes the rest. Two buttons stand 16 apart.
struct GooseButton: View {
    private static let height: CGFloat = 52
    /// The least a finger needs, both ways. A quiet button is laid out this large.
    private static let tapTarget: CGFloat = 44
    private static let destructiveFill = 0.16

    @Environment(\.gooseCoreTheme) private var theme

    private let label: String
    private let kind: GooseButtonKind
    private let opensPage: Bool
    private let icon: GooseIcon?
    private let enabled: Bool
    private let working: Bool
    private let spoken: String?
    private let run: @MainActor () -> Void
    private let oldHeight: CGFloat?
    private let fills: Bool

    init(label: String, kind: GooseButtonKind, opensPage: Bool = false, icon: GooseIcon? = nil, enabled: Bool = true,
         working: Bool = false, spoken: String? = nil, press: @escaping () -> Void) {
        self.init(label: label, kind: kind, opensPage: opensPage, icon: icon, enabled: enabled, working: working,
                  spoken: spoken, oldHeight: nil, fills: true, run: press)
    }

    init(_ action: GooseAction, kind: GooseButtonKind, opensPage: Bool = false, icon: GooseIcon? = nil, working: Bool = false) {
        self.init(label: action.label, kind: kind, opensPage: opensPage, icon: icon, enabled: action.enabled, working: working,
                  spoken: action.spoken, oldHeight: nil, fills: true, run: action.run)
    }

    /// For the old names only, until their last caller is rebuilt. `oldHeight` keeps the height the caller has today, and a
    /// button lower than 52 keeps smaller text with it. `fills` is false where the old button was as wide as its words.
    init(label: String, kind: GooseButtonKind, icon: GooseIcon? = nil, enabled: Bool, oldHeight: CGFloat, fills: Bool,
         press: @escaping () -> Void) {
        self.init(label: label, kind: kind, opensPage: false, icon: icon, enabled: enabled, working: false, spoken: nil,
                  oldHeight: oldHeight, fills: fills, run: press)
    }

    private init(label: String, kind: GooseButtonKind, opensPage: Bool, icon: GooseIcon?, enabled: Bool, working: Bool,
                 spoken: String?, oldHeight: CGFloat?, fills: Bool, run: @escaping @MainActor () -> Void) {
        self.label = label
        self.kind = kind
        self.opensPage = opensPage
        self.icon = icon
        self.enabled = enabled
        self.working = working
        self.spoken = spoken
        self.oldHeight = oldHeight
        self.fills = fills
        self.run = run
    }

    var body: some View {
        Button {
            if enabled && !working { run() }
        } label: {
            face
        }
        .buttonStyle(GoosePressStyle())
        .disabled(!enabled)
        .layoutPriority(kind == .main && oldHeight == nil ? 1 : 0)
    }

    @ViewBuilder private var face: some View {
        if kind == .quiet {
            words
                .frame(minWidth: Self.tapTarget, minHeight: Self.tapTarget)
                .contentShape(Rectangle())
        } else {
            GooseButtonWidth(fills: fills) {
                words
                    .padding(.horizontal, GooseSpacing.s20)
                    .padding(.vertical, GooseSpacing.s8)
                    .frame(minWidth: Self.tapTarget, minHeight: oldHeight ?? Self.height)
            }
            .background(fill, in: Capsule())
            .contentShape(Capsule())
        }
    }

    private var words: some View {
        HStack(spacing: GooseSpacing.s8) {
            if working {
                ProgressView().progressViewStyle(GooseWorkingRing(color: ink))
            } else if let icon, icon != .down {
                GooseIconView(icon: icon, color: ink)
            }
            HStack(spacing: GooseSpacing.s4) {
                // No line limit: the label wraps.
                GooseText(label, role: role, color: ink, spoken: spoken)
                    .multilineTextAlignment(.center)
                if !working, let trailingIcon {
                    GooseIconView(icon: trailingIcon, size: 16, color: kind == .quiet && enabled ? .textTertiary : ink)
                }
            }
        }
    }

    private var trailingIcon: GooseIcon? {
        if icon == .down { return .down }
        return opensPage && enabled ? .forward : nil
    }

    private var role: GooseTypeRole {
        if kind == .quiet { return .choice }
        guard let oldHeight else { return .button }
        return oldHeight < Self.height ? .choice : .button
    }

    private var ink: GooseColorRole {
        guard enabled else { return .textTertiary }
        switch kind {
        case .main: return .textOnMain
        case .destructive: return .low
        case .secondary, .quiet: return .textPrimary
        }
    }

    private var fill: Color {
        guard enabled else { return theme.color(.raised) }
        switch kind {
        case .main: return theme.color(.textPrimary)
        case .secondary: return theme.color(.pressed)
        case .destructive: return theme.color(.low, opacity: Self.destructiveFill)
        case .quiet: return .clear
        }
    }
}

/// The width of a button. One that `fills` takes what it is offered. Asked how small it can get, it answers with the width
/// of its words on one line, so a main button beside it takes only what is left over. Offered less than that, it wraps.
private struct GooseButtonWidth: Layout {
    let fills: Bool

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let label = subviews.first else { return .zero }
        let ideal = label.sizeThatFits(.unspecified)
        guard let offered = proposal.width, offered > 0 else { return ideal }
        let width = fills ? offered : min(offered, ideal.width)
        let fitted = label.sizeThatFits(ProposedViewSize(width: min(width, ideal.width), height: nil))
        return CGSize(width: fills ? width : fitted.width, height: fitted.height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: CGPoint(x: bounds.midX, y: bounds.midY), anchor: .center,
                              proposal: ProposedViewSize(width: bounds.width, height: nil))
    }
}

/// The ring before the label while a button works. It stands still with reduced motion.
private struct GooseWorkingRing: ProgressViewStyle {
    let color: GooseColorRole

    func makeBody(configuration: Configuration) -> some View { Ring(color: color) }

    private struct Ring: View {
        private static let size: CGFloat = 16

        @Environment(\.gooseCoreTheme) private var theme
        @Environment(\.accessibilityReduceMotion) private var reduced
        @State private var turned = false

        let color: GooseColorRole

        var body: some View {
            Circle()
                .trim(from: 0, to: 0.75)
                .stroke(theme.color(color), style: StrokeStyle(lineWidth: 2, lineCap: .round))
                .rotationEffect(.degrees(turned ? 360 : 0))
                .animation(turned ? .linear(duration: 1).repeatForever(autoreverses: false) : nil, value: turned)
                .frame(width: Self.size, height: Self.size)
                .onAppear { turned = !reduced }
        }
    }
}
