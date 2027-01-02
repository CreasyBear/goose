import GooseAppState
import GooseBiohack
import SwiftUI

// What stands above the buttons of a sheet or a card, and the buttons. The twin of `GooseSheetFooter.kt`.

/// One button of a footer, a question or a card.
struct GooseSheetButton {
    let action: GooseAction
    let kind: GooseButtonKind
    var identifier: String? = nil
}

/// The lines a button saves, exactly as the formatter gives them: one under the other, in that order. Never join, split,
/// number or reorder them. Read aloud, there is a stop after each.
struct GooseSavedLines: View {
    let lines: [String]
    var centred = false

    var body: some View {
        let alignment: HorizontalAlignment = centred ? .center : .leading
        VStack(alignment: alignment, spacing: GooseSpacing.s4) {
            ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                GooseText(line, role: .detail)
            }
        }
        .multilineTextAlignment(centred ? .center : .leading)
        .frame(maxWidth: .infinity, alignment: centred ? .center : .leading)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: lines.joined(separator: ". ")))
    }
}

/// One or two buttons. The last one stands on the right and takes the spare width. When the two do not fit beside each
/// other they stand one above the other, the last one on top.
///
/// `working` says that a write runs. The button here that was tapped last shows the ring, and the other is off until the
/// write is done. If the write began somewhere else, both are off and no ring shows.
struct GooseButtonPair: View {
    let buttons: [GooseSheetButton]
    var working = false

    @State private var tapped: Int? = nil

    var body: some View {
        let last = buttons.count - 1
        ViewThatFits(in: .horizontal) {
            HStack(spacing: GooseSpacing.s16) {
                ForEach(buttons.indices, id: \.self) { index in
                    if index == last {
                        button(index).frame(maxWidth: .infinity)
                    } else {
                        button(index).fixedSize(horizontal: true, vertical: false)
                    }
                }
            }
            VStack(spacing: GooseSpacing.s16) {
                ForEach(buttons.indices.reversed(), id: \.self) { index in
                    button(index).frame(maxWidth: .infinity)
                }
            }
        }
        .onChange(of: working) { _, runs in
            if !runs { tapped = nil }
        }
    }

    @ViewBuilder private func button(_ index: Int) -> some View {
        let given = buttons[index]
        let ring = working && index == tapped
        let action = GooseAction(label: given.action.label, spoken: given.action.spoken,
                                 enabled: given.action.enabled && (!working || ring)) {
            guard !working else { return }
            tapped = index
            given.action.run()
        }
        let button = GooseButton(action, kind: given.kind, working: ring)
        if let identifier = given.identifier { button.accessibilityIdentifier(identifier) } else { button }
    }
}

/// Pinned at the bottom of a sheet: what will be saved, what went wrong, and one or two buttons.
///
/// - `lines`: from the formatter, all of them, as they come. See `GooseSavedLines`.
/// - `problem`: a write that failed: `Not saved. The phone could not write it.` The sheet stays open with everything typed.
/// - `buttons`: the main one last. When it is off, its label says what is missing.
/// - `working`: a write runs. See `GooseButtonPair`.
///
/// With many lines, or large text, the lines scroll and the buttons stay in view.
struct GooseSheetFooter: View {
    let lines: [String]
    var problem: String?
    var retry: GooseAction?
    let buttons: [GooseSheetButton]
    var working = false

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            if !lines.isEmpty || problem != nil {
                GooseFittingScroll {
                    VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                        if !lines.isEmpty { GooseSavedLines(lines: lines, centred: true) }
                        if let problem { GooseProblemLine(text: problem, retry: retry) }
                    }
                }
            }
            GooseButtonPair(buttons: buttons, working: working)
        }
    }
}

/// One of two values side by side: its label, the value, and under it the draw or what else belongs to it. The line is drawn
/// whole, so a draw in it keeps the vial it belongs to.
struct GooseSheetCompare {
    let label: String
    let shown: GooseShown
    let line: String?

    init(label: String, shown: GooseShown, line: String? = nil) {
        self.label = label
        self.shown = shown
        self.line = line
    }
}

/// What a sheet asks before it goes on. It takes the place of the footer.
///
/// - `title`: a question, or the fact that makes the sheet ask: `2.5 mg is 10 times your usual dose`.
/// - `sentences`: what each answer keeps. For what cannot be undone: what goes, what stays, `This cannot be undone.`
/// - `compare`: empty, or two values side by side.
/// - `saved`: the footer's own lines, whole, whenever one of the buttons saves.
/// - `buttons`: each names what it does. **The safe one is `main`, and last.** Every way of closing the sheet while it asks
///   gives that answer. The button that saves takes the question away in the same step, so the footer shows the ring.
struct GooseSheetQuestion {
    let title: String
    let sentences: [String]
    let compare: [GooseSheetCompare]
    let saved: [String]
    let buttons: [GooseSheetButton]

    init(title: String, sentences: [String], compare: [GooseSheetCompare] = [], saved: [String] = [],
         buttons: [GooseSheetButton]) {
        self.title = title
        self.sentences = sentences
        self.compare = compare
        self.saved = saved
        self.buttons = buttons
    }

    /// The answer that loses nothing.
    var safe: GooseAction? { buttons.last { $0.kind == .main && $0.action.enabled }?.action }
}

/// The question, drawn where the footer was.
struct GooseSheetAsk: View {
    let question: GooseSheetQuestion

    @Environment(\.gooseCoreTheme) private var theme
    @AccessibilityFocusState private var spoken: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: question.saved.isEmpty ? GooseSpacing.s16 : GooseSpacing.s12) {
            GooseFittingScroll {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                        GooseText(question.title, role: .sectionTitle)
                            .accessibilityAddTraits(.isHeader)
                            .accessibilityFocused($spoken)
                        ForEach(Array(question.sentences.enumerated()), id: \.offset) { _, sentence in
                            GooseText(sentence, role: .body)
                        }
                    }
                    if !question.compare.isEmpty { GooseCompareRow(values: question.compare) }
                    if !question.saved.isEmpty { GooseSavedLines(lines: question.saved) }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            GooseButtonPair(buttons: question.buttons)
        }
        .padding(.horizontal, GooseSpacing.pageMargin)
        .padding(.top, GooseSpacing.s24)
        .padding(.bottom, GooseSpacing.s16)
        .background {
            UnevenRoundedRectangle(topLeadingRadius: GooseRadius.sheetCorner, topTrailingRadius: GooseRadius.sheetCorner,
                                   style: .continuous)
                .fill(theme.color(.raised))
                .ignoresSafeArea(edges: .bottom)
        }
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(.isModal)
        .onAppear { spoken = true }
    }
}

/// Two values side by side, or one above the other at larger text. On a card it goes in `rows`: `Left in Vial C` beside
/// `This dose needs`.
struct GooseCompareRow: View {
    let values: [GooseSheetCompare]

    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let layout = typeSize.isLargerThanTwoSteps
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: GooseSpacing.s16))
            : AnyLayout(HStackLayout(alignment: .top, spacing: GooseSpacing.s16))
        layout {
            ForEach(Array(values.enumerated()), id: \.offset) { _, value in
                VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                    GooseText(value.label, role: .detail)
                    shown(value.shown)
                    if let line = value.line { GooseText(line, role: .detail) }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityElement(children: .combine)
            }
        }
    }

    @ViewBuilder private func shown(_ shown: GooseShown) -> some View {
        switch shown.withReason() {
        case .value(let readout):
            GooseText(readout, role: .value)
        case .missing(let reason):
            // The dash is read aloud with its reason, so the reason is not read twice.
            GooseText(GooseFormatter.noValue, role: .value, color: .textTertiary, spoken: shown.aloud())
            GooseText(reason.text, role: .detail).accessibilityHidden(true)
        case .loading:
            GoosePlaceholder(width: 64)
        }
    }
}

/// As high as its content, and it scrolls when there is less room than that.
private struct GooseFittingScroll<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        ViewThatFits(in: .vertical) {
            content()
            ScrollView { content() }
        }
    }
}
