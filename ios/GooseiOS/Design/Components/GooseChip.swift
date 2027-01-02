import GooseAppState
import GooseBiohack
import SwiftUI

/// The strap's state: a mark and one to three words, 32 high on Raised. One per page, in the header of a day page and of
/// the Strap page. The twin of `GooseChip.kt`.
///
/// `state` comes from the shell, which reads the strap once, and brings its own words and mark. `open` is what a tap does.
/// Leave it out on the Strap page, where there is nothing further to open. In sample data `GooseHeader` draws it on every page.
///
/// `hugs`: the chip takes only the height that is drawn, and its tap area reaches past it. For a place that counts its gaps
/// from the drawing.
struct GooseChip: View {
    private static let height: CGFloat = 32
    private static let markSize: CGFloat = 8
    /// The least a finger needs, both ways.
    private static let tapTarget: CGFloat = 44
    /// How far the tap area reaches past the drawing, above and below.
    private static let reach: CGFloat = 6

    @Environment(\.gooseTheme) private var theme

    let state: GooseStrapState
    var hugs = false
    var open: (() -> Void)?

    var body: some View {
        if let open {
            Button(action: open) {
                face.frame(minWidth: Self.tapTarget, minHeight: hugs ? nil : Self.tapTarget)
                    .padding(.vertical, hugs ? Self.reach : 0)
                    .contentShape(Rectangle())
            }
            .buttonStyle(GoosePressStyle())
            .padding(.vertical, hugs ? -Self.reach : 0)
            .accessibilityLabel(Text(verbatim: spoken))
            .accessibilityHint(Text(verbatim: hint))
            .accessibilityIdentifier("strap.chip")
        } else {
            face
                .frame(minHeight: Self.tapTarget)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text(verbatim: spoken))
                .accessibilityIdentifier("strap.chip")
        }
    }

    private var face: some View {
        HStack(spacing: GooseSpacing.s8) {
            GooseChipMark(mark: state.mark)
                .frame(width: Self.markSize, height: Self.markSize)
            GooseText(state.text, role: .detail, color: .textPrimary)
        }
        .padding(.horizontal, GooseSpacing.s12)
        .frame(minHeight: Self.height)
        .background(theme.color(.raised), in: Capsule())
    }

    /// Sample data is about the whole app, and stands on pages that have nothing to do with the strap.
    private var spoken: String {
        if case .sample = state { return state.text }
        return "Strap, \(state.text)"
    }

    private var hint: String {
        if case .sample = state { return "Opens the place where sample data is turned off" }
        switch state.tapOpens {
        case .strapPage: return "Opens Strap"
        case .bluetooth, .permission: return "Opens Settings"
        case .pairing: return "Opens pairing"
        }
    }
}

private struct GooseChipMark: View {
    private static let lineWidth: CGFloat = 1.5
    /// The part of the turning ring that is drawn.
    private static let arc: CGFloat = 0.75

    @Environment(\.gooseTheme) private var theme
    @Environment(\.accessibilityReduceMotion) private var reduced
    @Environment(\.gooseDoorIsActive) private var doorIsActive
    @Environment(\.gooseLowPowerMode) private var lowPower

    let mark: GooseStrapMark

    var body: some View {
        switch mark {
        case .filledGood: Circle().fill(theme.color(.good))
        case .filledMiddle: Circle().fill(theme.color(.middle))
        case .hollowRing: Circle().strokeBorder(theme.color(.textSecondary), lineWidth: Self.lineWidth)
        case .turningRing:
            // One turn a second. It stands still behind another door, in Low Power Mode and with reduced motion.
            TimelineView(.animation(minimumInterval: 1 / 30, paused: reduced || lowPower || !doorIsActive)) { context in
                Circle()
                    .inset(by: Self.lineWidth / 2)
                    .trim(from: 0, to: Self.arc)
                    .stroke(theme.color(.strain), style: StrokeStyle(lineWidth: Self.lineWidth, lineCap: .round))
                    .rotationEffect(.degrees(context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1) * 360))
            }
        }
    }
}
