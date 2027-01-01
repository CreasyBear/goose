import GooseAppState
import SwiftUI

/// How much of a whole. The twin of `GooseAmountBar.kt`: same name, same parameters.
///
/// - `whole`: with none there is no bar, and with no `part` neither: an empty bar would say that nothing is there.
/// - `wholeName`: what the row says about the whole, `9.75 of 10 mg left` or `80 of 120 g target`, from the formatter. The
///   row shows it. With an empty one there is no bar.
/// - `target`: a point inside the whole, in the same measure.
/// - `domain`: `.sleep` or `.strain` for a measurement that has a domain colour. With neither that nor a tone it is grey.
/// - `spoken`: what VoiceOver says. `wholeName` unless given. Pass an empty text where the row already says it.
///
/// It never has the white marker or a beam: those mean here, and an amount is not a place.
struct GooseAmountBar: View {
    private static let rowWidth: CGFloat = 88
    private static let height: CGFloat = 6
    private static let targetHeight: CGFloat = 16
    private static let targetWidth: CGFloat = 1.5

    @Environment(\.gooseTheme) private var theme

    private let part: Double?
    private let whole: Double?
    private let wholeName: String
    private let target: Double?
    private let tone: GooseTone
    private let domain: GooseColorRole?
    private let width: GooseTrackWidth
    private let spoken: String?

    init(part: Double?, whole: Double?, wholeName: String, target: Double? = nil, tone: GooseTone = .none,
         domain: GooseColorRole? = nil, width: GooseTrackWidth = .row, spoken: String? = nil) {
        self.part = part
        self.whole = whole
        self.wholeName = wholeName
        self.target = target
        self.tone = tone
        self.domain = domain
        self.width = width
        self.spoken = spoken
    }

    var body: some View {
        if let whole, whole.isFinite, whole > 0, let part, part.isFinite, !wholeName.isEmpty {
            let mark = target.flatMap { $0.isFinite && $0 > 0 && $0 <= whole ? $0 / whole : nil }
            let words = spoken ?? wholeName
            Canvas { context, size in draw(context, size, share: min(1, max(0, part / whole)), mark: mark) }
                .frame(minWidth: width == .row ? Self.rowWidth : nil, maxWidth: width == .row ? Self.rowWidth : .infinity)
                .frame(height: mark == nil ? Self.height : Self.targetHeight)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text(verbatim: words))
                .accessibilityHidden(words.isEmpty)
        }
    }

    private func draw(_ context: GraphicsContext, _ size: CGSize, share: Double, mark: Double?) {
        let top = (size.height - Self.height) / 2
        func bar(_ length: CGFloat) -> Path {
            Path(roundedRect: CGRect(x: 0, y: top, width: length, height: Self.height), cornerRadius: Self.height / 2)
        }
        context.fill(bar(size.width), with: .color(theme.color(.line)))
        if share > 0 {
            // As long as it is high at the least, so that a little left never looks like nothing.
            context.fill(bar(max(Self.height, size.width * share)),
                         with: .color(theme.color(domain ?? tone.bandRole ?? .textSecondary)))
        }
        if let mark {
            let x = min(size.width - Self.targetWidth, max(0, size.width * mark - Self.targetWidth / 2))
            context.fill(Path(CGRect(x: x, y: 0, width: Self.targetWidth, height: size.height)),
                         with: .color(theme.color(.textPrimary)))
        }
    }
}
