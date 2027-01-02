import GooseAppState
import SwiftUI

/// What went wrong, straight under the control that failed: `Not saved. Rest mode is still off.` It says what is true now,
/// and stays until the user acts. The twin of `GooseProblemLine.kt`.
///
/// `retry` is the way out: "Try again", with the icon for again. With `opensPage` it opens the place where this is fixed, such
/// as the phone's settings, and has a chevron instead.
struct GooseProblemLine: View {
    let text: String
    var retry: GooseAction?
    var opensPage = false

    var body: some View {
        GooseProblemLayout {
            HStack(alignment: .top, spacing: GooseSpacing.s8) {
                GooseToneDot(tone: .low, role: .body)
                GooseText(text, role: .body, color: .textPrimary)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .accessibilityElement(children: .combine)
            if let retry {
                GooseButton(retry, kind: .quiet, opensPage: opensPage, icon: opensPage ? nil : .again)
            }
        }
        // It appears after a tap somewhere else, so VoiceOver is told.
        .onAppear { AccessibilityNotification.Announcement(text).post() }
        .onChange(of: text) { _, now in AccessibilityNotification.Announcement(now).post() }
    }
}

/// The sentence, and the button at its right. A button that would take more than half of the width stands under the sentence, so
/// what went wrong always has room.
private struct GooseProblemLayout: Layout {
    private static let gap: CGFloat = GooseSpacing.s16
    /// The mark and its gap: a button under the sentence lines up with the words.
    private static let indent: CGFloat = 16

    private func arranged(_ width: CGFloat?, _ subviews: Subviews) -> (width: CGFloat, sentence: CGSize, button: CGSize, beside: Bool) {
        guard !subviews.isEmpty else { return (0, .zero, .zero, true) }
        let hasRetry = subviews.count > 1
        let ideal = hasRetry ? subviews[1].sizeThatFits(.unspecified) : .zero
        let taken = ideal.width > 0 ? ideal.width + Self.gap : 0
        guard let width, width.isFinite else {
            let sentence = subviews[0].sizeThatFits(.unspecified)
            return (sentence.width + taken, sentence, ideal, true)
        }
        let clamped = max(0, width)
        let beside = taken <= clamped / 2
        let sentence = subviews[0].sizeThatFits(ProposedViewSize(width: max(0, clamped - (beside ? taken : 0)), height: nil))
        let button: CGSize
        if !hasRetry {
            button = .zero
        } else if beside {
            button = ideal
        } else {
            button = subviews[1].sizeThatFits(ProposedViewSize(width: max(0, clamped - Self.indent), height: nil))
        }
        return (clamped, sentence, button, beside)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let line = arranged(proposal.width, subviews)
        return CGSize(width: line.width, height: line.beside ? max(line.sentence.height, line.button.height)
            : line.sentence.height + line.button.height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard !subviews.isEmpty else { return }
        let line = arranged(bounds.width, subviews)
        let sentenceTop = line.beside ? bounds.midY - line.sentence.height / 2 : bounds.minY
        subviews[0].place(at: CGPoint(x: bounds.minX, y: sentenceTop), anchor: .topLeading, proposal: ProposedViewSize(line.sentence))
        guard subviews.count > 1 else { return }
        let button = line.beside
            ? CGPoint(x: bounds.maxX - line.button.width, y: bounds.midY - line.button.height / 2)
            : CGPoint(x: bounds.minX + Self.indent, y: bounds.minY + line.sentence.height)
        subviews[1].place(at: button, anchor: .topLeading, proposal: ProposedViewSize(line.button))
    }
}

/// The 8 wide mark before a line that needs a look, as high as the first line of the words in `role` beside it. `none`
/// draws nothing and takes no room.
struct GooseToneDot: View {
    private static let size: CGFloat = 8

    private let tone: GooseTone
    @ScaledMetric private var line: CGFloat
    @Environment(\.gooseCoreTheme) private var theme

    init(tone: GooseTone, role: GooseTypeRole) {
        self.tone = tone
        _line = ScaledMetric(wrappedValue: CGFloat(role.spec.lineHeight), relativeTo: GooseFonts.textStyle(role))
    }

    var body: some View {
        if let color {
            Circle()
                .fill(theme.color(color))
                .frame(width: Self.size, height: Self.size)
                .frame(height: line)
                .accessibilityHidden(true)
        }
    }

    private var color: GooseColorRole? {
        switch tone {
        case .good: .good
        case .middle: .middle
        case .low: .low
        case .none: nil
        }
    }
}
