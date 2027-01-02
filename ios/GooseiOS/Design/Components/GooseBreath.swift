import GooseAppState
import GooseBiohack
import SwiftUI
import UIKit

/// One part of a breath and how long it lasts. A part of 0 seconds is left out.
struct GooseBreathPhase: Hashable, Sendable {
    enum Kind: Hashable, Sendable { case `in`, hold, out }

    let kind: Kind
    let seconds: Int
}

enum GooseBreathState: Hashable, Sendable {
    /// Not started.
    case ready
    /// `since` is on the clock of `now`: what lies between them is how long the user has breathed.
    case running(since: Int64)
    /// `after` so many seconds of breathing.
    case paused(after: Double)
    case done(minutes: Int)
}

/// Where a breath is after some seconds. The same arithmetic as `GooseBreathClock` in `GooseBreath.kt`. It knows only the
/// clock, so after a call or a locked phone it is right.
enum GooseBreathClock {
    struct Place: Hashable, Sendable {
        let phase: GooseBreathPhase
        /// Counts the parts since the start, so that each change has a number of its own.
        let number: Int
        /// Whole seconds left, from the length of the part down to 1.
        let left: Int
        /// 0 at the smallest ring, 1 at the largest.
        let size: Double
    }

    /// `nil` for a pattern that lasts no time at all.
    static func place(_ pattern: [GooseBreathPhase], after elapsed: Double) -> Place? {
        let parts = pattern.filter { $0.seconds > 0 }
        let whole = parts.reduce(0) { $0 + $1.seconds }
        guard whole > 0 else { return nil }
        let seconds = elapsed.isFinite ? max(elapsed, 0) : 0
        let rounds = (seconds / Double(whole)).rounded(.down)
        var into = seconds - rounds * Double(whole)
        var index = 0
        while index < parts.count - 1, into >= Double(parts[index].seconds) {
            into -= Double(parts[index].seconds)
            index += 1
        }
        let part = parts[index]
        return Place(phase: part, number: Int(rounds) * parts.count + index,
                     left: min(max(Int((Double(part.seconds) - into).rounded(.up)), 1), part.seconds),
                     size: size(parts, index, into))
    }

    /// Breathing in grows the ring and breathing out takes it back. Parts of one kind in a row share the way, also from the end
    /// of one breath into the start of the next. A hold stands where the part before it ended.
    private static func size(_ parts: [GooseBreathPhase], _ index: Int, _ into: Double) -> Double {
        let kind = parts[index].kind
        if kind == .hold {
            for step in 1...parts.count {
                switch parts[(index - step + parts.count) % parts.count].kind {
                case .in: return 1
                case .out: return 0
                case .hold: continue
                }
            }
            return 0
        }
        var before = 0, after = 0
        if parts.allSatisfy({ $0.kind == kind }) {
            // Nothing turns it round, so it starts anew with each breath.
            before = parts[..<index].reduce(0) { $0 + $1.seconds }
            after = parts[(index + 1)...].reduce(0) { $0 + $1.seconds }
        } else {
            var step = index + parts.count - 1
            while parts[step % parts.count].kind == kind { before += parts[step % parts.count].seconds; step -= 1 }
            step = index + 1
            while parts[step % parts.count].kind == kind { after += parts[step % parts.count].seconds; step += 1 }
        }
        let share = min(max((Double(before) + into) / Double(before + parts[index].seconds + after), 0), 1)
        return kind == .in ? share : 1 - share
    }
}

/// Which parts the page has still to hear of. The same rule as `GooseBreathCues` in `GooseBreath.kt`.
///
/// Each part is told once, when it begins. A guide that starts, or is first shown while it runs, tells the part it stands in.
/// One that was paused or hidden tells nothing of the time between, and the part it comes back in only if it has not been told.
struct GooseBreathCues {
    private var told: Int?
    /// The last look was at this same run, with nothing hidden between.
    private var unbroken = false
    private var state: GooseBreathState = .ready
    private var pattern: [GooseBreathPhase] = []

    /// `number` is the part it stands in now, or `nil` while it is not running or cannot be seen.
    mutating func next(_ pattern: [GooseBreathPhase], _ state: GooseBreathState, number: Int?) -> [GooseBreathPhase] {
        if isNewSession(state) || pattern != self.pattern {
            told = nil
            unbroken = false
        }
        self.state = state
        self.pattern = pattern
        let parts = pattern.filter { $0.seconds > 0 }
        guard case .running = state, let number, !parts.isEmpty else {
            unbroken = false
            return []
        }
        defer {
            told = number
            unbroken = true
        }
        // A slow frame can step over a part. It is told all the same.
        if unbroken, let told, number > told { return (told + 1...number).map { parts[$0 % parts.count] } }
        return number == told ? [] : [parts[number % parts.count]]
    }

    private func isNewSession(_ next: GooseBreathState) -> Bool {
        switch (state, next) {
        case (_, .ready), (_, .done): true
        case (.running(let was), .running(let now)): was != now
        default: false
        }
    }
}

/// A guide to breathe with, on Stress: a ring that grows while the user breathes in, stands still while they hold, and goes
/// back while they breathe out. The twin of `GooseBreath.kt`: same name, same parameters, same sizes. It holds no data, so
/// it has no glow and no fill.
///
/// - `pattern`: one breath, from its first part.
/// - `now`: seconds on the clock of `running(since:)`, with their fraction. To go on after a pause without a jump, let
///   `now() - since` start at the seconds in `paused(after:)`.
/// - `changed`: called once for each part as it begins, the first one included, for the tap and the sound. See
///   `GooseBreathCues`.
///
/// The buttons, the tap, the sound and the end of the session are the page's. While it runs the screen stays on. When it cannot
/// be seen, because the user went back, to another tab or out of the app, it stops at once: no call, no word from VoiceOver, and
/// the phone may lock. The time goes on by the clock, so it is right when they come back, unless the page paused it.
///
/// With reduced motion the ring stands still at its largest, and the word, the seconds and the tap do the work.
///
/// The words stand inside the ring when every text a session shows fits in it at its smallest: the pattern, and each word with
/// its longest count. Otherwise, with a long pattern, a long part or larger text, they stand under it for the whole session. So
/// the ring never crosses them, and they never change places while it runs.
struct GooseBreath: View {
    private static let height: CGFloat = 232
    private static let smallest: CGFloat = 128
    private static let largest: CGFloat = 216
    private static let ringWidth: CGFloat = 3
    /// Often enough for the seconds, when the ring does not move.
    private static let still = 0.1

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.gooseDoorIsActive) private var doorIsActive
    /// False under a page that was pushed over it.
    @State private var onPage = false
    @State private var cues = GooseBreathCues()
    /// The word VoiceOver said last, or could read when it came.
    @State private var said: String?

    private let pattern: [GooseBreathPhase]
    private let state: GooseBreathState
    private let now: () -> Double
    private let changed: (GooseBreathPhase) -> Void

    init(pattern: [GooseBreathPhase], state: GooseBreathState, now: @escaping () -> Double,
         changed: @escaping (GooseBreathPhase) -> Void) {
        self.pattern = pattern
        self.state = state
        self.now = now
        self.changed = changed
    }

    var body: some View {
        TimelineView(.animation(minimumInterval: reduceMotion ? Self.still : nil, paused: !isLive)) { _ in
            let place = self.place
            let words = self.words(place)
            GooseBreathFace(size: reduceMotion ? 1 : place?.size ?? 0, words: words, left: place?.left, session: session,
                            height: Self.height, smallest: Self.smallest, largest: Self.largest, ringWidth: Self.ringWidth)
                .onChange(of: Look(pattern: pattern, state: state, number: isLive ? place?.number : nil, words: isSeen ? words : nil),
                          initial: true) { _, look in hear(look) }
        }
        .frame(maxWidth: .infinity)
        .modifier(GooseScreenStaysOn(on: isLive))
        .onAppear { onPage = true }
        .onDisappear { onPage = false }
    }

    /// What there is to hear. `number` and `words` are `nil` while it cannot be seen.
    private struct Look: Equatable {
        let pattern: [GooseBreathPhase]
        let state: GooseBreathState
        let number: Int?
        let words: String?
    }

    /// The one place that makes a sound: the page's tap and sound, and VoiceOver, which says each word once as it changes.
    private func hear(_ look: Look) {
        cues.next(look.pattern, look.state, number: look.number).forEach(changed)
        guard let words = look.words, words != said else { return }
        if said != nil { AccessibilityNotification.Announcement(words).post() }
        said = words
    }

    private var isSeen: Bool { onPage && doorIsActive && scenePhase == .active }

    /// It runs and the user can see it.
    private var isLive: Bool {
        guard case .running = state else { return false }
        return isSeen
    }

    /// `nil` before the start and at the end: the ring is then at its smallest.
    private var place: GooseBreathClock.Place? {
        switch state {
        case .ready, .done: nil
        case .running(let since): GooseBreathClock.place(pattern, after: now() - Double(since))
        case .paused(let after): GooseBreathClock.place(pattern, after: after)
        }
    }

    private func words(_ place: GooseBreathClock.Place?) -> String {
        switch state {
        case .ready:
            return readyWords
        case .done(let minutes):
            return "\(GooseFormatter.duration(minutes: Double(minutes)).text) done"
        case .running, .paused:
            return place.map { word($0.phase.kind) } ?? ""
        }
    }

    private func word(_ kind: GooseBreathPhase.Kind) -> String {
        switch kind {
        case .in: "Breathe in"
        case .hold: "Hold"
        case .out: "Breathe out"
        }
    }

    /// Every text a session shows before its end, each count at its longest.
    private var session: [GooseBreathText] {
        var out = [GooseBreathText(words: readyWords, left: nil)]
        for kind in [GooseBreathPhase.Kind.in, .hold, .out] {
            if let most = pattern.filter({ $0.kind == kind && $0.seconds > 0 }).map(\.seconds).max() {
                out.append(GooseBreathText(words: word(kind), left: most))
            }
        }
        return out
    }

    /// "4 in, 6 out"
    private var readyWords: String {
        pattern.filter { $0.seconds > 0 }.map { part in
            let kind = switch part.kind {
            case .in: "in"
            case .hold: "hold"
            case .out: "out"
            }
            return "\(part.seconds) \(kind)"
        }.joined(separator: ", ")
    }
}

/// What stands in the ring or under it: the words, and the seconds while it runs.
private struct GooseBreathText: Hashable {
    let words: String
    let left: Int?
}

/// The ring, the two faint ones that show how small and how large it gets, and the words.
private struct GooseBreathFace: View {
    let size: Double
    let words: String
    let left: Int?
    let session: [GooseBreathText]
    let height: CGFloat
    let smallest: CGFloat
    let largest: CGFloat
    let ringWidth: CGFloat

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        GooseBreathLayout(height: height, clear: smallest - 2 * ringWidth) {
            ZStack {
                faint(smallest)
                faint(largest)
                Circle()
                    .strokeBorder(theme.color(.textPrimary), lineWidth: ringWidth)
                    .frame(width: across, height: across)
            }
            lines(words, left)
            // What else the session shows, for the room it needs.
            ForEach(session, id: \.self) { lines($0.words, $0.left).hidden() }
        }
        // The word and no seconds. `GooseBreath` says it when it changes.
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: words))
    }

    private func lines(_ words: String, _ left: Int?) -> some View {
        VStack(spacing: GooseSpacing.s4) {
            GooseText(words, role: .rowTitle)
                .multilineTextAlignment(.center)
            if let left { GooseText(String(left), role: .pageTitle, digits: true) }
        }
    }

    private var across: CGFloat { smallest + (largest - smallest) * size }

    private func faint(_ across: CGFloat) -> some View {
        Circle().strokeBorder(theme.color(.faintLine), lineWidth: 1).frame(width: across, height: across)
    }
}

/// In order: the ring, the words that stand there now, and every other text of the session, which only says how much room is
/// needed.
private struct GooseBreathLayout: Layout {
    let height: CGFloat
    /// The open width of the ring at its smallest.
    let clear: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? height
        guard !fits(subviews) else { return CGSize(width: width, height: height) }
        let below = subviews.dropFirst().map { $0.sizeThatFits(.init(width: width, height: nil)).height }.max() ?? 0
        return CGSize(width: width, height: height + CGFloat(GooseSpacing.s12) + below)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let middle = CGPoint(x: bounds.midX, y: bounds.minY + height / 2)
        let inside = fits(subviews)
        for (index, part) in subviews.enumerated() {
            if index == 0 {
                part.place(at: middle, anchor: .center, proposal: .unspecified)
            } else if inside {
                part.place(at: middle, anchor: .center, proposal: .init(width: widest, height: nil))
            } else {
                part.place(at: CGPoint(x: middle.x, y: bounds.minY + height + CGFloat(GooseSpacing.s12)), anchor: .top,
                           proposal: .init(width: bounds.width, height: nil))
            }
        }
    }

    private var widest: CGFloat { clear - 10 }

    /// All of them inside the circle, corners too. A line of text has 4 empty above and below its letters.
    private func fits(_ subviews: Subviews) -> Bool {
        subviews.dropFirst().allSatisfy { part in
            let size = part.sizeThatFits(.init(width: widest, height: nil))
            return hypot(size.width / 2, max(size.height / 2 - 4, 0)) <= clear / 2
        }
    }
}

/// The phone does not lock itself while `on`, and does again as soon as the view is gone.
private struct GooseScreenStaysOn: ViewModifier {
    let on: Bool

    func body(content: Content) -> some View {
        content
            .onChange(of: on, initial: true) { was, now in
                if was || now { UIApplication.shared.isIdleTimerDisabled = now }
            }
            .onDisappear { if on { UIApplication.shared.isIdleTimerDisabled = false } }
    }
}
