import GooseAppState
import GooseBiohack
import SwiftUI

// The small types the components share, the one drawing of an icon and the pressed look. The twin of
// `GooseComponentTypes.kt`: same names, same fields.

/// Something the user can press.
struct GooseAction {
    let label: String
    /// What VoiceOver says. The label unless given.
    let spoken: String
    let enabled: Bool
    let run: @MainActor () -> Void

    init(label: String, spoken: String? = nil, enabled: Bool = true, run: @escaping @MainActor () -> Void) {
        self.label = label
        self.spoken = spoken ?? label
        self.enabled = enabled
        self.run = run
    }
}

/// What a value means. A tone other than `none` always comes with a word.
enum GooseTone: Hashable, Sendable {
    case good, middle, low, none
}

/// A compound's colour and shape. `GooseCompoundMark` draws it.
enum GooseMark: Hashable, Sendable {
    /// The compound's place, from 0, as the core gives it: the first four are dots, then squares, rings and square rings.
    case place(Int)
    /// A compound with no curve: the grey ring.
    case noCurve
    /// A compound with a curve that was never logged. It has no place yet, so nothing is drawn.
    case neverLogged
}

/// The icons the components use. `GooseIconView` draws them.
enum GooseIcon: Hashable, Sendable {
    case back, forward, down, close, check, plus, minus, search, undo, again
}

/// One icon, in a square that grows with the phone's text, up to `most` when that is given. A screen reader skips it: the
/// control it stands in has the words. The Kotlin twin draws the same lines.
struct GooseIconView: View {
    @Environment(\.gooseCoreTheme) private var theme
    @ScaledMetric(relativeTo: .body) private var hundred: CGFloat = 100

    private let icon: GooseIcon
    private let size: CGFloat
    private let most: CGFloat
    private let color: GooseColorRole

    init(icon: GooseIcon, size: CGFloat = 20, most: CGFloat = .infinity, color: GooseColorRole = .textPrimary) {
        self.icon = icon
        self.size = size
        self.most = most
        self.color = color
    }

    var body: some View {
        let side = min(most, size * hundred / 100)
        GooseIconShape(icon: icon)
            .stroke(theme.color(color), style: StrokeStyle(lineWidth: side / 12, lineCap: .round, lineJoin: .round))
            .frame(width: side, height: side)
            .accessibilityHidden(true)
    }
}

/// The lines of each icon, on a square of 24.
private struct GooseIconShape: Shape {
    let icon: GooseIcon

    func path(in rect: CGRect) -> Path {
        var path = Path()
        func line(_ points: (CGFloat, CGFloat)...) { path.addLines(points.map { CGPoint(x: $0.0, y: $0.1) }) }
        switch icon {
        case .back: line((15, 5), (8, 12), (15, 19))
        case .forward: line((9, 5), (16, 12), (9, 19))
        case .down: line((5, 9), (12, 16), (19, 9))
        case .close:
            line((6, 6), (18, 18))
            line((18, 6), (6, 18))
        case .check: line((5, 13), (10, 18), (19, 7))
        case .plus:
            line((5, 12), (19, 12))
            line((12, 5), (12, 19))
        case .minus: line((5, 12), (19, 12))
        case .search:
            path.addEllipse(in: CGRect(x: 4, y: 4, width: 12, height: 12))
            line((14.5, 14.5), (20, 20))
        case .undo:
            line((9, 5), (4, 10), (9, 15))
            path.move(to: CGPoint(x: 4, y: 10))
            path.addLine(to: CGPoint(x: 15, y: 10))
            path.addArc(center: CGPoint(x: 15, y: 14.5), radius: 4.5, startAngle: .degrees(-90), endAngle: .degrees(90),
                        clockwise: false)
            path.addLine(to: CGPoint(x: 11, y: 19))
        case .again:
            path.addArc(center: CGPoint(x: 12, y: 12), radius: 7, startAngle: .degrees(30), endAngle: .degrees(330),
                        clockwise: false)
            line((18, 4), (18, 8.5), (13.5, 8.5))
        }
        return path.applying(CGAffineTransform(scaleX: rect.width / 24, y: rect.height / 24))
    }
}

/// How a button, an option or a switch looks under a finger: 0.97 of its size. With reduced motion it keeps its size and
/// only its colour dims. A row has a surface of its own instead, see `GooseListRow`.
struct GoosePressStyle: ButtonStyle {
    private static let dimmed = 0.7

    @Environment(\.accessibilityReduceMotion) private var reduced

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduced ? GooseMotionTokens.pressScale : 1)
            .opacity(configuration.isPressed && reduced ? Self.dimmed : 1)
            .animation(GooseMotion.animation(GooseMotionTokens.press, reduceMotion: reduced), value: configuration.isPressed)
    }
}

/// What stands where a value goes. A dash cannot be written without its reason.
enum GooseShown: Hashable, Sendable {
    case value(GooseReadout)
    case missing(GooseMissing)
    /// It is coming: a bar, never a dash.
    case loading

    /// The value as it must be shown. The formatter gives its dash for something that is not a number. Come as a value,
    /// that would be a dash with nothing beside it, so it is a missing value that was not loaded. Every part that shows a
    /// `GooseShown` asks this first.
    func withReason() -> GooseShown {
        guard case .value(let readout) = self, readout.parts.contains(where: { $0.number == GooseFormatter.noValue }) else { return self }
        return .missing(.notLoaded)
    }

    /// What a screen reader says for it: the value, `No value` and its reason, or `Loading`.
    func aloud() -> String {
        switch withReason() {
        case .value(let readout): readout.spoken
        case .missing(let reason): "\(GooseReadout(parts: [GooseReadoutPart(number: GooseFormatter.noValue)]).spoken), \(reason.text)"
        case .loading: "Loading"
        }
    }
}

/// A reading on its scale.
struct GooseTrack: Hashable, Sendable {
    /// The user's usual range, or a target.
    struct Band: Hashable, Sendable {
        let low: Double
        let high: Double
    }

    let scaleLow: Double
    let scaleHigh: Double
    /// `nil` while there is no usual range yet.
    let band: Band?
    /// This reading. `nil` when it is missing.
    let marker: Double?
    /// Up to six earlier readings, newest first.
    let earlier: [Double]
    let tone: GooseTone

    init(scaleLow: Double, scaleHigh: Double, band: Band? = nil, marker: Double? = nil, earlier: [Double] = [],
         tone: GooseTone = .none) {
        self.scaleLow = scaleLow
        self.scaleHigh = scaleHigh
        self.band = band
        self.marker = marker
        self.earlier = earlier
        self.tone = tone
    }
}
