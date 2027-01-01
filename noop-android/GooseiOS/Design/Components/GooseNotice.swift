import GooseAppState
import SwiftUI

/// What just happened, with one Undo for everything that one tap did. The twin of `GooseNotice.kt`.
///
/// Put it at the bottom of the shell, straight above the dock and as wide as the screen: it brings its own margins, and the
/// page fades to black above it. It covers content and never moves it. Never for an error, never for advice.
///
/// - `detail`: what changed, and where Undo is after this. The caller gives both, from the formatter.
/// - `undo`: runs once, also when it is tapped twice. When it could not put everything back, show another notice that says
///   so, with no `undo`.
/// - `gone`: called once, 5 seconds after these words appeared, also while an Undo runs.
///
/// Two taps can give the same words, so give each notice an identity of its own: `.id(operation)`.
struct GooseNotice: View {
    private static let stays: Duration = .seconds(5)

    let title: String
    var detail: String?
    var undo: GooseAction?
    let gone: () -> Void

    @Environment(\.gooseCoreTheme) private var theme
    @State private var once = GooseUndoOnce()

    init(title: String, detail: String? = nil, undo: GooseAction? = nil, gone: @escaping () -> Void) {
        self.title = title
        self.detail = detail
        self.undo = undo
        self.gone = gone
    }

    private var words: [String] { [title, detail].compactMap { $0 } }

    var body: some View {
        VStack(spacing: 0) {
            LinearGradient(colors: [theme.color(.page, opacity: 0), theme.color(.page)], startPoint: .top, endPoint: .bottom)
                .frame(height: GooseSpacing.s24)
                .allowsHitTesting(false)
                .accessibilityHidden(true)
            GooseNoticeBox(undo: undo.map { undo in
                GooseAction(label: undo.label, spoken: undo.spoken, enabled: undo.enabled) {
                    if once.start(title) { undo.run() }
                }
            }, working: once.running != nil) {
                GooseText(title, role: .rowTitle)
                if let detail { GooseText(detail, role: .detail) }
            }
            .padding(.horizontal, GooseSpacing.s16)
            .padding(.bottom, GooseSpacing.s16)
            .background(theme.color(.page))
        }
        .onChange(of: words) { once.done() }
        // The clock of a sleeping task does not follow the phone's time setting.
        .task(id: words) {
            AccessibilityNotification.Announcement(words.joined(separator: ". ")).post()
            guard (try? await Task.sleep(for: Self.stays)) != nil else { return }
            gone()
        }
    }
}

/// One Undo at a time, and each one once: the first tap starts it, and every tap until `done` does nothing.
struct GooseUndoOnce {
    private(set) var running: String?

    /// True when this tap is the one that runs it.
    mutating func start(_ id: String) -> Bool {
        guard running == nil else { return false }
        running = id
        return true
    }

    mutating func done() { running = nil }
}

/// The box of a notice: its words, and Undo at the right.
struct GooseNoticeBox<Words: View>: View {
    let undo: GooseAction?
    var working = false
    @ViewBuilder let words: () -> Words

    @Environment(\.gooseCoreTheme) private var theme

    var body: some View {
        HStack(spacing: GooseSpacing.s16) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) { words() }
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityElement(children: .combine)
            if let undo {
                GooseButton(undo, kind: .quiet, icon: .undo, working: working)
            }
        }
        .padding(GooseSpacing.s16)
        .background {
            RoundedRectangle(cornerRadius: GooseRadius.cardCorner, style: .continuous)
                .fill(theme.color(.pressed))
                .shadow(color: theme.color(.page, opacity: 0.7), radius: 24, y: 16)
        }
        .accessibilityElement(children: .contain)
    }
}
