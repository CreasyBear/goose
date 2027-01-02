import GooseAppState
import SwiftUI
import UIKit

/// What stands at the top of a sheet beside its title.
enum GooseSheetLeading {
    case close
    /// A pane inside the sheet: back stands in place of close.
    case back(() -> Void)
}

/// The one sheet. The twin of `GooseSheet.kt`. Give it to `.sheet(…)`: it brings its own look.
///
/// - `paneLine` says which dose or compound a pane is for: `For 0.25 mg Semaglutide (SC Weekly)`. `paneMark` is that
///   compound's mark before it.
/// - `content` scrolls, 20 from the sides and 24 under the title. `footer` is pinned, normally a `GooseSheetFooter`. With
///   the keyboard open it stands on top of it.
/// - `action`: one quiet button at the right of the title, such as "Add vial" with `actionIcon` before it. Without room it goes
///   under the title, at the left.
/// - `startsAnew`: when it changes, the content is new and stands at its top, as when a pane opens. The sheet itself stays open.
///
/// **It never closes by itself.** The close button, a swipe down, a tap outside and VoiceOver's escape all call `dismiss`,
/// once. When something was typed, `dismiss` sets `question`. Otherwise it takes the sheet away. While `question` stands,
/// each of the four gives its safe answer instead, so nothing typed is lost without a yes.
public struct GooseSheet<P: View, F: View>: View {
    private enum Call {
        case new(New)
        case old(model: SheetSpec, pane: (String) -> P, send: Send)
    }

    private struct New {
        let title: String
        let paneLine: String?
        let paneMark: GooseMark?
        let leading: GooseSheetLeading
        let action: GooseAction?
        let actionIcon: GooseIcon?
        let closing: GooseSheetClosing
        let startsAnew: String?
        let content: () -> P
    }

    @Environment(\.gooseCoreTheme) private var theme
    /// True for what is in the sheet when it opens, and false for whatever comes later.
    @State private var opens = true

    private let call: Call
    private let footer: () -> F

    init(title: String, paneLine: String? = nil, paneMark: GooseMark? = nil, leading: GooseSheetLeading = .close,
         action: GooseAction? = nil, actionIcon: GooseIcon? = nil,
         question: GooseSheetQuestion? = nil, startsAnew: String? = nil, dismiss: @escaping () -> Void,
         @ViewBuilder content: @escaping () -> P, @ViewBuilder footer: @escaping () -> F) {
        call = .new(New(title: title, paneLine: paneLine, paneMark: paneMark, leading: leading, action: action, actionIcon: actionIcon,
                        closing: GooseSheetClosing(question: question, dismiss: dismiss), startsAnew: startsAnew,
                        content: content))
        self.footer = footer
    }

    /// The old call, in the new look. It closes as its caller says, and asks nothing: no new callers.
    public init(model: SheetSpec, @ViewBuilder pane: @escaping (String) -> P,
                @ViewBuilder footer: @escaping () -> F, send: @escaping Send) {
        call = .old(model: model, pane: pane, send: send)
        self.footer = footer
    }

    public var body: some View {
        switch call {
        case .new(let sheet): panel(sheet)
        case .old(let model, let pane, let send): GooseOldSheet(model: model, pane: pane, footer: footer, send: send)
        }
    }

    private func panel(_ sheet: New) -> some View {
        let closing = sheet.closing
        var back: GooseSheetCorner?
        var close: GooseSheetCorner?
        switch sheet.leading {
        case .close: close = GooseSheetCorner(id: "sheet.close", run: closing.close)
        case .back(let run): back = GooseSheetCorner(id: "sheet.back", run: run)
        }
        return GooseSheetPanel(title: sheet.title, paneLine: sheet.paneLine, paneMark: sheet.paneMark, back: back, close: close,
                               action: sheet.action, actionIcon: sheet.actionIcon, question: closing.question,
                               escape: closing.question == nil ? (back?.run ?? closing.close) : closing.close,
                               trailing: { EmptyView() },
                               content: {
                                   GooseSheetScroll(content: sheet.content).id(sheet.startsAnew).environment(\.gooseSheetOpens, opens)
                               }, footer: footer)
            .task { opens = false }
            .background(GooseSheetGate(attempted: closing.close))
            .interactiveDismissDisabled()
            .presentationDragIndicator(.hidden)
            .presentationCornerRadius(GooseRadius.sheetCorner)
            .presentationBackground(theme.color(.sheet))
    }
}

private struct GooseSheetOpensKey: EnvironmentKey {
    static let defaultValue = false
}

private struct GooseSheetScrolledKey: EnvironmentKey {
    static var defaultValue: ((Bool) -> Void)? { nil }
}

extension EnvironmentValues {
    /// This view is there as its sheet opens. Only then may a field take the keyboard by itself: nobody is typing yet. False on a
    /// page, in a pane that comes later, and for a view that goes and comes back.
    var gooseSheetOpens: Bool {
        get { self[GooseSheetOpensKey.self] }
        set { self[GooseSheetOpensKey.self] = newValue }
    }

    /// The sheet's panel sets it, and what scrolls in the sheet tells it whether it has.
    fileprivate var gooseSheetScrolled: ((Bool) -> Void)? {
        get { self[GooseSheetScrolledKey.self] }
        set { self[GooseSheetScrolledKey.self] = newValue }
    }
}

/// What every way of closing a sheet does. There is one, so none of them can skip the question.
struct GooseSheetClosing {
    let question: GooseSheetQuestion?
    let dismiss: () -> Void

    @MainActor func close() {
        guard let question else { return dismiss() }
        question.safe?.run()
    }
}

/// Back or close, at a top corner of the sheet.
struct GooseSheetCorner {
    let id: String
    var enabled = true
    let run: @MainActor () -> Void
}

// MARK: - The drawing

/// The one drawing of a sheet, for `GooseSheet` in both its calls and for the old deck. `hugs`: it is as high as its content
/// and not as high as the room it gets. Once its content has scrolled, a hairline stands under the title.
struct GooseSheetPanel<Trailing: View, Content: View, Footer: View>: View {
    /// The text above a question stays readable: 4.5 to 1 and more for what is in primary.
    private static var dimmed: Double { 0.6 }
    /// Two taps in a row are this far apart at most.
    private static var secondTap: Duration { .milliseconds(350) }

    let title: String
    var paneLine: String?
    var paneMark: GooseMark?
    var back: GooseSheetCorner?
    var close: GooseSheetCorner?
    var action: GooseAction?
    var actionIcon: GooseIcon?
    var question: GooseSheetQuestion?
    var hugs = false
    let escape: @MainActor () -> Void
    @ViewBuilder let trailing: () -> Trailing
    @ViewBuilder let content: () -> Content
    @ViewBuilder let footer: () -> Footer

    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.accessibilityReduceMotion) private var reduced
    @ScaledMetric(relativeTo: .footnote) private var paneLineHeight: CGFloat = 18
    @State private var settling = false
    @State private var scrolled = false

    init(title: String, paneLine: String? = nil, paneMark: GooseMark? = nil, back: GooseSheetCorner? = nil,
         close: GooseSheetCorner? = nil, action: GooseAction? = nil, actionIcon: GooseIcon? = nil,
         question: GooseSheetQuestion? = nil, hugs: Bool = false,
         escape: @escaping @MainActor () -> Void,
         @ViewBuilder trailing: @escaping () -> Trailing, @ViewBuilder content: @escaping () -> Content,
         @ViewBuilder footer: @escaping () -> Footer) {
        self.title = title
        self.paneLine = paneLine
        self.paneMark = paneMark
        self.back = back
        self.close = close
        self.action = action
        self.actionIcon = actionIcon
        self.question = question
        self.hugs = hugs
        self.escape = escape
        self.trailing = trailing
        self.content = content
        self.footer = footer
    }

    var body: some View {
        let asks = question != nil
        GooseSheetColumn(hugs: hugs, asks: asks) {
            VStack(spacing: 0) {
                header.zIndex(1)
                content().environment(\.gooseSheetScrolled, { scrolled = $0 })
            }
            .opacity(asks ? Self.dimmed : 1)
            .allowsHitTesting(!asks)
            .accessibilityHidden(asks)
            // It stays while the sheet asks, so the ring comes back to the button that was tapped.
            VStack(spacing: 0) { footer() }
                .opacity(asks ? 0 : 1)
                .allowsHitTesting(!asks && !settling)
                .accessibilityHidden(asks)
            if let question {
                GooseSheetAsk(question: question)
                    .allowsHitTesting(!settling)
                    .transition(.move(edge: .bottom))
            }
        }
        .animation(GooseMotion.animation(GooseMotionTokens.sheet, reduceMotion: reduced), value: asks)
        .environment(\.goosePlotGround, .sheet)
        .background {
            UnevenRoundedRectangle(topLeadingRadius: GooseRadius.sheetCorner, topTrailingRadius: GooseRadius.sheetCorner,
                                   style: .continuous)
                .fill(theme.color(.sheet))
                .ignoresSafeArea(edges: .bottom)
        }
        .onChange(of: asks) { _, asks in
            if asks {
                UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
            }
            // The question's buttons stand where the footer's stood. The second tap of two must not land on the other: "Keep
            // editing" would then save.
            settling = true
            Task {
                try? await Task.sleep(for: Self.secondTap)
                settling = false
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(.isModal)
        .accessibilityAction(.escape) { escape() }
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s4) {
            Capsule()
                .fill(theme.color(.textTertiary, opacity: 0.6))
                .frame(width: 36, height: 5)
                .frame(maxWidth: .infinity)
                .padding(.top, GooseSpacing.s8)
                .accessibilityHidden(true)
            if let action {
                ViewThatFits(in: .horizontal) {
                    titleLine {
                        GooseText(title, role: .pageTitle, lines: 1).fixedSize().accessibilityAddTraits(.isHeader)
                        Spacer(minLength: GooseSpacing.s12)
                        GooseButton(action, kind: .quiet, icon: actionIcon).fixedSize()
                    }
                    VStack(alignment: .leading, spacing: 0) {
                        titleLine { wholeTitle }
                        GooseButton(action, kind: .quiet, icon: actionIcon)
                    }
                }
            } else {
                titleLine { wholeTitle }
            }
            if let paneLine {
                HStack(alignment: .top, spacing: GooseSpacing.s8) {
                    if let paneMark, paneMark.isDrawn {
                        GooseCompoundMark(mark: paneMark).frame(height: paneLineHeight)
                    }
                    GooseText(paneLine, role: .detail)
                }
            }
        }
        .padding(.horizontal, GooseSpacing.pageMargin)
        .padding(.bottom, GooseSpacing.s4)
        // Nothing that has scrolled shows behind it.
        .background {
            UnevenRoundedRectangle(topLeadingRadius: GooseRadius.sheetCorner, topTrailingRadius: GooseRadius.sheetCorner,
                                   style: .continuous)
                .fill(theme.color(.sheet))
        }
        .overlay(alignment: .bottom) {
            if scrolled {
                Rectangle().fill(theme.color(.line)).frame(height: GooseSpacing.surfaceHairlineWidth).accessibilityHidden(true)
            }
        }
    }

    /// 28, then 24, then 20, then two lines at 20: it can be a compound's name, and that is never cut.
    private var wholeTitle: some View {
        GooseShrinkingTitle(title: title)
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityAddTraits(.isHeader)
    }

    /// Back, the title with what stands beside it, and close.
    private func titleLine<Words: View>(@ViewBuilder _ words: () -> Words) -> some View {
        HStack(spacing: 0) {
            if let back { corner(back, icon: .back, label: "Back", alignment: .leading) }
            words()
            trailing()
            if let close { corner(close, icon: .close, label: "Close", alignment: .trailing) }
        }
        .frame(minHeight: 44)
    }

    /// The icon stands on the margin, and the 44 a finger needs goes inwards.
    private func corner(_ corner: GooseSheetCorner, icon: GooseIcon, label: String, alignment: Alignment) -> some View {
        Button { corner.run() } label: {
            GooseIconView(icon: icon, color: corner.enabled ? .textPrimary : .textTertiary)
                .frame(width: 44, height: 44, alignment: alignment)
                .contentShape(Rectangle())
        }
        .buttonStyle(GoosePressStyle())
        .disabled(!corner.enabled)
        .accessibilityLabel(label)
        .accessibilityIdentifier(corner.id)
    }
}

/// What scrolls in a sheet: 24 under the title, 20 from the sides, and it fades out over 24 above the footer.
struct GooseSheetScroll<Content: View>: View {
    @ViewBuilder let content: () -> Content

    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.gooseSheetScrolled) private var tellScrolled

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) { content() }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, GooseSpacing.pageMargin)
                .padding(.vertical, GooseSpacing.s24)
                // A pane that opens is new, and tells it at its top.
                .onGeometryChange(for: Bool.self) { $0.frame(in: .scrollView).minY < -1 } action: { tellScrolled?($0) }
        }
        .scrollBounceBehavior(.basedOnSize)
        .scrollDismissesKeyboard(.interactively)
        .accessibilityIdentifier("sheet.scroll")
        .overlay(alignment: .bottom) {
            LinearGradient(colors: [theme.color(.sheet, opacity: 0), theme.color(.sheet)], startPoint: .top, endPoint: .bottom)
                .frame(height: GooseSpacing.s24)
                .allowsHitTesting(false)
                .accessibilityHidden(true)
        }
    }
}

/// Title and content on top, the footer or the question under them. The bottom is measured first and gets the room it wants,
/// so its buttons are in view on any phone, with the keyboard open and at any text size. The content gets what is left.
private struct GooseSheetColumn: Layout {
    private static let footer = EdgeInsets(top: GooseSpacing.s8, leading: GooseSpacing.pageMargin,
                                           bottom: GooseSpacing.s16, trailing: GooseSpacing.pageMargin)
    /// The title and a first row stay in view above a tall footer.
    private static let least: CGFloat = 120

    let hugs: Bool
    let asks: Bool

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? subviews[0].sizeThatFits(.unspecified).width
        if !hugs, let height = proposal.height { return CGSize(width: width, height: height) }
        let top = subviews[0].sizeThatFits(ProposedViewSize(width: width, height: nil)).height
        let wanted = top + bottomHeight(subviews, width: width, height: proposal.height)
        return CGSize(width: width, height: min(wanted, proposal.height ?? wanted))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let bottom = bottomHeight(subviews, width: bounds.width, height: bounds.height)
        subviews[0].place(at: bounds.origin, proposal: ProposedViewSize(width: max(0, bounds.width), height: max(0, bounds.height - bottom)))
        let footer = asks ? footerHeight(subviews, width: bounds.width, height: bounds.height) : bottom
        subviews[1].place(at: CGPoint(x: bounds.minX + Self.footer.leading, y: bounds.maxY - footer + Self.footer.top),
                          proposal: ProposedViewSize(width: max(0, bounds.width - Self.footer.leading - Self.footer.trailing),
                                                     height: max(0, footer - Self.footer.top - Self.footer.bottom)))
        // It is still here for a moment after the answer, while it goes down.
        if subviews.count > 2 {
            let question = questionHeight(subviews, width: bounds.width, height: bounds.height)
            subviews[2].place(at: CGPoint(x: bounds.minX, y: bounds.maxY - question),
                              proposal: ProposedViewSize(width: bounds.width, height: question))
        }
    }

    private func bottomHeight(_ subviews: Subviews, width: CGFloat, height: CGFloat?) -> CGFloat {
        asks ? questionHeight(subviews, width: width, height: height) : footerHeight(subviews, width: width, height: height)
    }

    private func questionHeight(_ subviews: Subviews, width: CGFloat, height: CGFloat?) -> CGFloat {
        guard subviews.count > 2 else { return 0 }
        return subviews[2].sizeThatFits(ProposedViewSize(width: width, height: height.map { max(0, $0 - Self.least) })).height
    }

    /// A sheet with no footer has no space for one either.
    private func footerHeight(_ subviews: Subviews, width: CGFloat, height: CGFloat?) -> CGFloat {
        let around = Self.footer.top + Self.footer.bottom
        let inside = subviews[1].sizeThatFits(ProposedViewSize(
            width: max(0, width - Self.footer.leading - Self.footer.trailing),
            height: height.map { max(0, $0 - Self.least - around) }
        )).height
        return inside > 0 ? inside + around : 0
    }
}

// MARK: - Swipe down and a tap outside

/// The system closes a sheet by itself after a swipe down or a tap outside, and tells nobody first. This takes that over:
/// the sheet stays where it is, and `attempted` runs.
private struct GooseSheetGate: UIViewControllerRepresentable {
    let attempted: @MainActor () -> Void

    func makeUIViewController(context: Context) -> GooseSheetGateController { GooseSheetGateController() }

    func updateUIViewController(_ controller: GooseSheetGateController, context: Context) {
        controller.gate.attempted = attempted
        controller.takeOver()
    }
}

final class GooseSheetGateController: UIViewController {
    let gate = GooseSheetGateDelegate()

    override func didMove(toParent parent: UIViewController?) {
        super.didMove(toParent: parent)
        takeOver()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        takeOver()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        takeOver()
    }

    /// SwiftUI sets a delegate of its own on the presentation. The gate stands in front of it and passes everything else on.
    func takeOver() {
        var root: UIViewController = self
        while let parent = root.parent { root = parent }
        guard root !== self, root.presentingViewController != nil, let presentation = root.presentationController else { return }
        root.isModalInPresentation = true
        guard presentation.delegate !== gate else { return }
        gate.next = presentation.delegate
        presentation.delegate = gate
    }
}

final class GooseSheetGateDelegate: NSObject, UIAdaptivePresentationControllerDelegate {
    var attempted: @MainActor () -> Void = {}
    /// Set on the main thread only, before this becomes the delegate, and read there.
    nonisolated(unsafe) weak var next: (any UIAdaptivePresentationControllerDelegate)?

    func presentationControllerShouldDismiss(_ presentationController: UIPresentationController) -> Bool { false }

    /// UIKit calls this for a swipe down and for a tap outside, when the sheet may not close by itself.
    func presentationControllerDidAttemptToDismiss(_ presentationController: UIPresentationController) { attempted() }

    override func responds(to selector: Selector!) -> Bool {
        super.responds(to: selector) || next?.responds(to: selector) == true
    }

    override func forwardingTarget(for selector: Selector!) -> Any? {
        if let next, next.responds(to: selector) { return next }
        return super.forwardingTarget(for: selector)
    }
}

// MARK: - The old call

/// `GooseSheet(model:…)`: a stack of panes over a page that shows through. Panes under the top one keep what they hold.
private struct GooseOldSheet<P: View, F: View>: View {
    @Environment(\.gooseCoreTheme) private var theme
    @State private var dismissedReceipt: String?

    let model: SheetSpec
    let pane: (String) -> P
    let footer: () -> F
    let send: Send

    init(model: SheetSpec, pane: @escaping (String) -> P, footer: @escaping () -> F, send: @escaping Send) {
        self.model = model
        self.pane = pane
        self.footer = footer
        self.send = send
    }

    var body: some View {
        Group {
            if model.kind == .undo {
                undo
            } else if !model.stackKeys.isEmpty {
                GeometryReader { proxy in
                    ZStack(alignment: .bottom) {
                        theme.color(.coreScrim)
                            .ignoresSafeArea()
                            .accessibilityHidden(true)
                            .onTapGesture { back(close: true) }
                        stack
                            .frame(height: max(0, proxy.size.height - min(108, proxy.size.height * 0.12)))
                    }
                }
            }
        }
        .environment(\.gooseInsideSurface, false)
        .environment(\.gooseSheetPreviewHeight, model.previewHeight)
    }

    private var stack: some View {
        let visible = Array(model.stackKeys.suffix(3))
        let top = model.stackKeys.last
        return GooseSheetPanel(
            title: Self.words(top.flatMap { model.titles[$0] }),
            back: model.stackKeys.count > 1 ? GooseSheetCorner(id: "\(model.sessionId).back") { back(close: false) } : nil,
            close: GooseSheetCorner(id: "\(model.sessionId).close", enabled: model.canDismiss) { back(close: true) },
            escape: { back(close: false) },
            trailing: { EmptyView() }
        ) {
            ZStack(alignment: .top) {
                ForEach(visible, id: \.self) { key in
                    GooseSheetScroll {
                        pane(key)
                            .frame(maxWidth: .infinity)
                            .padding(.bottom, SheetSpec.footerClearance - GooseSpacing.s24)
                    }
                        .opacity(key == top ? 1 : 0)
                        .allowsHitTesting(key == top)
                        .accessibilityHidden(key != top)
                }
            }
            .frame(maxHeight: .infinity, alignment: .top)
        } footer: {
            footer()
                .frame(maxWidth: .infinity)
                .environment(\.gooseSheetCanCommit, model.canCommit)
        }
    }

    private static func words(_ title: GooseType?) -> String {
        switch title {
        case .title(let primary, let secondary), .displayTitle(let primary, let secondary), .cardTitle(let primary, let secondary):
            [primary, secondary].filter { !$0.isEmpty }.joined(separator: " ")
        default: ""
        }
    }

    private var undo: some View {
        VStack {
            Spacer()
            if model.receiptId != dismissedReceipt, model.undoEvent(now: SheetSpec.uptimeMs) != nil,
               let key = model.stackKeys.last {
                GooseNoticeBox(undo: GooseAction(label: "Undo") {
                    guard dismissedReceipt != model.receiptId, let event = model.undoEvent(now: SheetSpec.uptimeMs) else { return }
                    dismissedReceipt = model.receiptId
                    send(event)
                }) {
                    pane(key)
                }
                .padding(.horizontal, GooseSpacing.s16)
                .padding(.bottom, GooseSpacing.coreOrbIOS + 12)
            }
        }
        .task(id: model.expiryMs) {
            guard let deadline = model.expiryMs else { return }
            let remaining = deadline - SheetSpec.uptimeMs
            if remaining <= 0 {
                dismissedReceipt = model.receiptId
                return
            }
            let delay = min(5_000, remaining)
            do { try await Task.sleep(for: .milliseconds(delay)) }
            catch { return }
            dismissedReceipt = model.receiptId
        }
    }

    private func back(close: Bool) {
        guard model.canDismiss else { return }
        if model.keyboardInset > 0 {
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
            return
        }
        let operation: Event.Operation
        if model.kind == .picker || (!close && model.stackKeys.count > 1) {
            operation = .pop
        } else if model.dirty, let key = model.dirtyConfirmationKey, key != model.stackKeys.last {
            operation = .push(key)
        } else {
            operation = .dismiss
        }
        send(Event(id: model.sessionId, operation: operation))
    }
}
