import GooseAppState
import SwiftUI

/// The four tabs.
enum GooseDockTab: String, CaseIterable, Hashable, Sendable {
    case today, journal, trends, more

    var label: String {
        switch self {
        case .today: "Today"
        case .journal: "Journal"
        case .trends: "Trends"
        case .more: "More"
        }
    }
}

/// Four tabs and a separate white add button, 60 high. On tab pages only, and never with a badge. The twin of
/// `GooseDock.kt`.
///
/// `add` opens the capture sheet for the day on screen. It is off while that day loads.
struct GooseDock: View {
    static let height: CGFloat = 60
    /// From the sides of the screen.
    static let side = CGFloat(GooseSpacing.s16)
    /// From the bottom of the screen. The home indicator stands below it.
    static let bottom = CGFloat(GooseSpacing.s24)
    /// The page is black this far above the dock.
    static let fade = CGFloat(GooseSpacing.s24)
    /// From the bottom of the screen to the top of the dock.
    static let top = height + bottom

    private static let inset = CGFloat(GooseSpacing.s4)
    private static let icon: CGFloat = 20

    @Environment(\.gooseTheme) private var theme

    let selected: GooseDockTab
    let select: (GooseDockTab) -> Void
    let add: GooseAction
    var addValue: String? = nil

    var body: some View {
        HStack(spacing: GooseSpacing.s12) {
            HStack(spacing: 0) {
                ForEach(GooseDockTab.allCases, id: \.self) { tab($0) }
            }
            .padding(Self.inset)
            .frame(height: Self.height)
            .background(theme.color(.raised), in: Capsule())
            addButton
        }
        // Dock labels do not grow. Holding a finger on one shows the system's large preview.
        .dynamicTypeSize(.large)
        .accessibilityElement(children: .contain)
    }

    private func tab(_ tab: GooseDockTab) -> some View {
        let chosen = tab == selected
        let ink: GooseColorRole = chosen ? .textPrimary : .textSecondary
        return Button {
            select(tab)
        } label: {
            VStack(spacing: GooseSpacing.s4) {
                GooseDockGlyph(tab: tab)
                    .stroke(theme.color(ink), style: StrokeStyle(lineWidth: Self.icon / 12, lineCap: .round, lineJoin: .round))
                    .frame(width: Self.icon, height: Self.icon)
                    .accessibilityHidden(true)
                GooseText(tab.label, role: .axis, color: ink, lines: 1)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(theme.color(.pressed).opacity(chosen ? 1 : 0), in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(GoosePressStyle())
        .accessibilityLabel(Text(verbatim: tab.label))
        .accessibilityAddTraits(chosen ? .isSelected : [])
        .accessibilityIdentifier("tab.\(tab.rawValue)")
        .accessibilityShowsLargeContentViewer {
            Label { Text(verbatim: tab.label) } icon: { GooseDockGlyph(tab: tab).stroke(lineWidth: 2) }
        }
    }

    private var addButton: some View {
        let button = Button {
            add.run()
        } label: {
            GooseIconView(icon: .plus, size: GooseSpacing.s24, color: add.enabled ? .textOnMain : .textTertiary)
                .frame(width: Self.height, height: Self.height)
                .background(theme.color(add.enabled ? .textPrimary : .raised), in: Circle())
                .contentShape(Circle())
        }
        .buttonStyle(GoosePressStyle())
        .disabled(!add.enabled)
        .accessibilityLabel(Text(verbatim: add.spoken))
        .accessibilityIdentifier("capture.bar")
        return Group {
            if let addValue {
                button.accessibilityValue(Text(verbatim: addValue))
            } else {
                button
            }
        }
    }
}

/// The lines of each tab's icon, on a square of 24. The Kotlin twin draws the same ones.
private struct GooseDockGlyph: Shape {
    let tab: GooseDockTab

    func path(in rect: CGRect) -> Path {
        var path = Path()
        func line(_ points: (CGFloat, CGFloat)...) { path.addLines(points.map { CGPoint(x: $0.0, y: $0.1) }) }
        switch tab {
        case .today:
            line((4, 11), (12, 4), (20, 11), (20, 20), (4, 20), (4, 11))
            line((12, 20), (12, 14))
        case .journal:
            line((6, 4), (18, 4), (18, 20), (6, 20), (6, 4))
            line((10, 9), (15, 9))
            line((10, 13), (15, 13))
        case .trends:
            line((4, 17), (9, 11), (13, 15), (20, 6))
            line((15, 6), (20, 6), (20, 11))
        case .more:
            line((4, 7), (20, 7))
            line((4, 12), (20, 12))
            line((4, 17), (20, 17))
        }
        return path.applying(CGAffineTransform(scaleX: rect.width / 24, y: rect.height / 24))
    }
}

/// The page fades to black over 24 above the dock, and is black under it. It takes no touches.
struct GooseDockFade: View {
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        VStack(spacing: 0) {
            LinearGradient(colors: [theme.color(.page, opacity: 0), theme.color(.page)], startPoint: .top, endPoint: .bottom)
                .frame(height: GooseDock.fade)
            theme.color(.page).frame(height: GooseDock.top)
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}
