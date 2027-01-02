import GooseAppState
import SwiftUI
import UIKit

public enum BarMode: Sendable {
    public enum Door: String, CaseIterable, Sendable {
        case today, journal, trends, more

        var label: String {
            switch self {
            case .today: String(localized: "Today")
            case .journal: String(localized: "Journal")
            case .trends: String(localized: "Trends")
            case .more: String(localized: "More")
            }
        }

        var symbol: String {
            switch self {
            case .today: "house"
            case .journal: "book.closed"
            case .trends: "chart.line.uptrend.xyaxis"
            case .more: "line.3.horizontal"
            }
        }
    }

    case top(back: CoreAction? = nil)
    case dock(selected: Door, selection: CoreAction, capture: CoreAction? = nil)
}

public struct GooseBar<L: View, T: View>: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    @Environment(\.dynamicTypeSize) private var dynamicType
    @ScaledMetric(relativeTo: .largeTitle) private var pageTitleScale = 1.0
    private let mode: BarMode
    private let title: GooseType?
    private let leading: () -> L
    private let trailing: () -> T
    private let send: Send

    public init(mode: BarMode, title: GooseType?, @ViewBuilder leading: @escaping () -> L,
                @ViewBuilder trailing: @escaping () -> T, send: @escaping Send) {
        self.mode = mode
        self.title = title
        self.leading = leading
        self.trailing = trailing
        self.send = send
    }

    public var body: some View {
        switch mode {
        case .top(let back):
            HStack(spacing: 10) {
                if let back {
                    GooseOrb(model: OrbSpec(kind: .navigation, glyph: .back, action: back), send: send)
                }
                leading()
                if let title {
                    // A standalone page heading can grow down the scroll view. Keep bars with controls compact.
                    let standalone = back == nil && L.self == EmptyView.self && T.self == EmptyView.self
                    let words = spokenTitle(title)
                    GooseNumeral(value: words, unit: nil, type: title, spoken: words)
                        .pageHeading(scale: standalone ? pageTitleScale : nil)
                        .layoutPriority(1)
                }
                Spacer(minLength: 0)
                trailing()
            }
            .frame(minHeight: GooseSpacing.coreOrbIOS)
            .accessibilityElement(children: .contain)
        case .dock(let selected, let selection, let capture):
            if dynamicType.isAccessibilitySize {
                VStack(alignment: .trailing, spacing: 6) {
                    if let capture { captureOrb(capture) }
                    doors(selected, selection)
                }
                .accessibilityElement(children: .contain)
            } else {
                HStack(spacing: 4) {
                    doors(selected, selection)
                    if let capture { captureOrb(capture) }
                }
                .accessibilityElement(children: .contain)
            }
        }
    }

    private func doors(_ selected: BarMode.Door, _ action: CoreAction) -> some View {
        HStack(spacing: 0) {
            ForEach(BarMode.Door.allCases, id: \.self) { door in
                let doorId = "\(action.id).\(door.rawValue)"
                GoosePill(model: PillSpec(kind: .glass,
                                         actions: [CoreAction(doorId, door.label, enabled: action.enabled)],
                                         selectedId: door == selected ? doorId : nil,
                                         operation: .select(door.rawValue),
                                         icon: door.symbol, dockDoor: true), send: send)
            }
        }
        .padding(4)
        .background(theme.dock, in: Capsule())
        .background(.ultraThinMaterial, in: Capsule())
        .overlay { Capsule().strokeBorder(theme.coreRim, lineWidth: 1 / displayScale).allowsHitTesting(false) }
        .overlay { leading().clipShape(Capsule()) }
        .accessibilityElement(children: .contain)
    }

    private func captureOrb(_ capture: CoreAction) -> some View {
        GooseOrb(model: OrbSpec(kind: .capture, glyph: .plus, action: capture), send: send)
    }
}

private func spokenTitle(_ type: GooseType) -> String {
    switch type {
    case .title(let primary, let secondary), .displayTitle(let primary, let secondary),
         .cardTitle(let primary, let secondary):
        [primary, secondary].filter { !$0.isEmpty }.joined(separator: " ")
    default: ""
    }
}

public enum ScreenMode: Sendable { case instrument, utility }

/// The coordinate space `GooseCore14.GooseScreen` measures its scroll sentinel in.
private let gooseScreenSpace = "goose.screen"

extension GooseCore14 {
    /// The shell's root dock at standard type: the door pills (20 pt glyph, 3 pt gap, footnote label, 4 pt insets) in
    /// a 4 pt capsule, plus the dock's 5 pt bar padding top and bottom. About 65 pt; measured 64.7 pt on iPhone 17 Pro.
    /// The root dock floats over the doors without insetting their scroll views, so a page under it adds runway itself.
    static let rootDockHeight: CGFloat = 66

    /// Runway under the last row of a page beneath the root dock: the dock, the 24 pt scrim above it and 16 pt of air,
    /// so the last row stops clear of both instead of dissolving into the scrim.
    static func rootDockRunway(dockHeight: CGFloat) -> CGFloat {
        guard dockHeight.isFinite, dockHeight > 0 else { return 0 }
        return dockHeight + GooseSpacing.s24 + GooseSpacing.s16
    }
}

extension GooseCore14 {
    public struct GooseScreen<T: View, H: View, B: View, D: View>: View {
        @Environment(\.gooseCoreTheme) private var theme
        @Environment(\.dynamicTypeSize) private var dynamicType
        @State private var topHeight: CGFloat = 0
        @State private var dockHeight: CGFloat = 0
        @State private var scrolled = false
        private let mode: ScreenMode
        private let top: () -> T
        private let hero: () -> H
        private let content: () -> B
        private let dock: () -> D

        public init(mode: ScreenMode, @ViewBuilder top: @escaping () -> T, @ViewBuilder hero: @escaping () -> H,
                    @ViewBuilder body: @escaping () -> B, @ViewBuilder dock: @escaping () -> D) {
            self.mode = mode
            self.top = top
            self.hero = hero
            self.content = body
            self.dock = dock
        }

        static func heroMinimum(usable: CGFloat) -> CGFloat { max(GooseSpacing.coreHeroMin, usable / 2) }

        static var hasTop: Bool { T.self != EmptyView.self }

        /// True only when the caller handed a real dock. `EmptyView()` (every utility page) means no dock: no inset,
        /// no scrim, nothing painted over the bottom of the page. A modified `EmptyView` collapses, so any background
        /// hung on it becomes the inset's real, flexible content and fades half the viewport.
        static var hasDock: Bool { D.self != EmptyView.self }

        /// Extra scroll runway under the last card when a floating dock is present, so the last vitals row or a bottom
        /// legend always scrolls fully clear of the dock with breathing room.
        public static var bottomDockClearance: CGFloat { 132 }

        /// Height of the void scrim that fades content out just above the dock. Never more than this: the scrim
        /// belongs to the dock and is never allowed to reach the content above it.
        static var dockScrimHeight: CGFloat { GooseSpacing.s24 }

        /// The ceiling on the dock's own backing (dock plus scrim), whatever the dock's measured height.
        static var dockBackingCeiling: CGFloat { 88 }

        /// Hairline-and-fade under the pinned header, so scrolled dials, readouts and rows dissolve before they
        /// reach the date stepper, the title or the status bar.
        static var headerFadeHeight: CGFloat { GooseSpacing.s16 }

        public var body: some View {
            GeometryReader { proxy in
                ScrollView {
                    VStack(spacing: GooseSpacing.coreBentoGap) {
                        if mode == .instrument {
                            hero()
                                .frame(maxWidth: .infinity,
                                       minHeight: Self.heroMinimum(usable: proxy.size.height - topHeight - dockHeight))
                            InstrumentBodyLayout(stacked: dynamicType.isAccessibilitySize) { content() }
                        } else {
                            if H.self != EmptyView.self { hero() }
                            content()
                        }
                    }
                    .padding(.horizontal, GooseSpacing.pageEdge)
                    .padding(.top, (mode == .utility && Self.hasTop) ? GooseSpacing.s8 : 0)
                    .padding(.bottom, Self.hasDock ? Self.bottomDockClearance : GooseSpacing.s16)
                    .background(alignment: .top) {
                        // Scroll sentinel: the header fade and hairline only appear once content runs under the bar.
                        Color.clear.frame(height: 1)
                            .onGeometryChange(for: CGFloat.self) {
                                $0.frame(in: .named(gooseScreenSpace)).minY
                            } action: { scrolled = $0 < topHeight - 1 }
                            .accessibilityHidden(true)
                    }
                }
                .safeAreaInset(edge: .top, spacing: 0) { if Self.hasTop { header } }
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    if Self.hasDock { dockWell }
                }
            }
            .coordinateSpace(.named(gooseScreenSpace))
            .accessibilityElement(children: .contain)
            .background(theme.void.ignoresSafeArea())
        }

        /// The pinned top bar on an opaque obsidian backing that runs up through the status bar, with a hairline and
        /// a short void fade underneath. The zero-height anchor keeps the stack a real view even when `top` is empty,
        /// so the backing never collapses into flexible content.
        private var header: some View {
            VStack(spacing: 0) {
                Color.clear.frame(height: 0)
                top().padding(.horizontal, GooseSpacing.pageEdge)
            }
            .frame(maxWidth: .infinity)
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { topHeight = $0 }
            .background(theme.void.ignoresSafeArea(edges: .top).allowsHitTesting(false))
            .overlay(alignment: .bottom) {
                LinearGradient(colors: [theme.void, theme.void.opacity(0)], startPoint: .top, endPoint: .bottom)
                    .frame(height: Self.headerFadeHeight)
                    .overlay(alignment: .top) {
                        Rectangle().fill(theme.color(.coreRimTop, opacity: topHeight > 1 ? 0.6 : 0)).frame(height: 0.5)
                    }
                    .offset(y: Self.headerFadeHeight)
                    .opacity(scrolled ? 1 : 0)
                    .animation(.easeOut(duration: 0.18), value: scrolled)
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
            }
            .zIndex(1)
        }

        /// The dock on an opaque void floor that runs down through the home indicator, plus a scrim no taller than
        /// `dockScrimHeight` above it, the pair capped at `dockBackingCeiling`.
        private var dockWell: some View {
            dock()
                .padding(.horizontal, GooseSpacing.pageEdge)
                .frame(maxWidth: .infinity)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { dockHeight = $0 }
                .background {
                    theme.void
                        .frame(maxHeight: Self.dockBackingCeiling)
                        .ignoresSafeArea(edges: .bottom)
                        .allowsHitTesting(false)
                }
                .background(alignment: .top) {
                    LinearGradient(colors: [theme.void.opacity(0), theme.void.opacity(0.85)],
                                   startPoint: .top, endPoint: .bottom)
                        .frame(height: min(Self.dockScrimHeight, max(0, Self.dockBackingCeiling - dockHeight)))
                        .offset(y: -min(Self.dockScrimHeight, max(0, Self.dockBackingCeiling - dockHeight)))
                        .allowsHitTesting(false)
                        .accessibilityHidden(true)
                }
        }
    }
}

/// The first two direct children are bentos. Remaining children are the handle and details at full width.
private struct InstrumentBodyLayout: Layout {
    let stacked: Bool
    private let gap = GooseSpacing.coreBentoGap

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? subviews.map { $0.sizeThatFits(.unspecified).width }.max() ?? 0
        let frames = frames(width: width, subviews: subviews)
        return CGSize(width: width, height: frames.last?.maxY ?? 0)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for (view, frame) in zip(subviews, frames(width: bounds.width, subviews: subviews)) {
            view.place(at: CGPoint(x: bounds.minX + frame.minX, y: bounds.minY + frame.minY), anchor: .topLeading,
                       proposal: ProposedViewSize(frame.size))
        }
    }

    private func frames(width: CGFloat, subviews: Subviews) -> [CGRect] {
        let paired = !stacked && subviews.count >= 2
        let half = max(0, (width - gap) / 2)
        var output: [CGRect] = []
        var y: CGFloat = 0
        if paired {
            let proposal = ProposedViewSize(width: half, height: nil)
            let height = max(subviews[0].sizeThatFits(proposal).height, subviews[1].sizeThatFits(proposal).height)
            output = [CGRect(x: 0, y: 0, width: half, height: height),
                      CGRect(x: half + gap, y: 0, width: half, height: height)]
            y = height + gap
        }
        for view in subviews.dropFirst(paired ? 2 : 0) {
            let height = view.sizeThatFits(ProposedViewSize(width: width, height: nil)).height
            output.append(CGRect(x: 0, y: y, width: width, height: height))
            y += height + gap
        }
        return output
    }
}

public struct SheetSpec: Sendable {
    public enum Kind: Sendable { case deck, drawer, confirm, picker, undo }

    public let kind: Kind
    public let sessionId: String
    public let stackKeys: [String]
    public let dirty: Bool
    public let keyboardInset: CGFloat
    public let canCommit: Bool
    public let canDismiss: Bool
    public let receiptId: String?
    public let expiryMs: Int64?
    public let titles: [String: GooseType]
    public let dirtyConfirmationKey: String?

    /// Undo expiry is a monotonic uptime deadline in milliseconds.
    public init(kind: Kind, sessionId: String, stackKeys: [String], dirty: Bool,
                keyboardInset: CGFloat, canCommit: Bool, canDismiss: Bool = true, receiptId: String? = nil,
                expiryMs: Int64? = nil, titles: [String: GooseType] = [:], dirtyConfirmationKey: String? = nil) {
        self.kind = kind
        self.sessionId = sessionId
        self.stackKeys = stackKeys
        self.dirty = dirty
        self.keyboardInset = keyboardInset
        self.canCommit = canCommit
        self.canDismiss = canDismiss
        self.receiptId = receiptId
        self.expiryMs = expiryMs
        self.titles = titles
        self.dirtyConfirmationKey = dirtyConfirmationKey
    }

    /// Scroll runway under the last control of a sheet pane, so a ruler's `Step` / `Fine` row always scrolls fully
    /// clear of the stationary footer with room to spare.
    static var footerClearance: CGFloat { 56 }

    var previewHeight: CGFloat {
        keyboardInset > 0 || kind == .picker ? GooseSpacing.corePreviewSmall : GooseSpacing.corePreview
    }

    public var commitAction: CoreAction { CoreAction(sessionId, String(localized: "Log"), enabled: canCommit) }

    var commitEvent: Event? { commitAction.event(.commit(sessionId)) }

    public static func undoDeadline() -> Int64 { uptimeMs + 5_000 }

    static var uptimeMs: Int64 { Int64(ProcessInfo.processInfo.systemUptime * 1000) }

    func undoEvent(now: Int64) -> Event? {
        guard kind == .undo, let receiptId, let expiryMs, now < expiryMs else { return nil }
        return Event(id: sessionId, operation: .undo(receiptId))
    }

    static func deck(depth: Int) -> (scale: Double, y: Double) {
        let depth = min(2, max(0, depth))
        return (1 - Double(depth) * (1 - GooseMotionTokens.coreDeckScale), -Double(depth) * GooseSpacing.corePeek)
    }
}

private struct SheetCommitKey: EnvironmentKey {
    static let defaultValue = true
}

extension EnvironmentValues {
    var gooseSheetCanCommit: Bool {
        get { self[SheetCommitKey.self] }
        set { self[SheetCommitKey.self] = newValue }
    }
}

private struct SheetPreviewHeightKey: EnvironmentKey {
    static let defaultValue = CGFloat(GooseSpacing.corePreview)
}

public extension EnvironmentValues {
    var gooseSheetPreviewHeight: CGFloat {
        get { self[SheetPreviewHeightKey.self] }
        set { self[SheetPreviewHeightKey.self] = newValue }
    }
}

public struct StateSpec: Sendable {
    public enum Status: Sendable { case sample, syncing, calibration, warning }
    public enum Kind: Sendable { case empty, loading, errorRetry, statusBanner(Status) }

    public let kind: Kind
    public let message: String
    public let action: CoreAction?
    public let progress: Double?
    public let compact: Bool
    public let calibration: CoreCalibrationProgress?
    public let emptyHint: String?

    public init(kind: Kind, message: String, action: CoreAction? = nil, progress: Double? = nil,
                compact: Bool = false, calibration: CoreCalibrationProgress? = nil, emptyHint: String? = nil) {
        self.kind = kind
        self.message = message
        self.action = action
        self.progress = progress
        self.compact = compact
        self.calibration = calibration
        self.emptyHint = emptyHint
    }

    var availableAction: CoreAction? {
        switch kind {
        case .loading, .statusBanner(.syncing): nil
        default: action
        }
    }
}

/// The old state box. `empty` is a call to `GooseEmptyState`, and `loading` draws still bars. The others are frozen: no new
/// callers.
public struct GooseState: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let model: StateSpec
    private let send: Send

    public init(model: StateSpec, send: @escaping Send) {
        self.model = model
        self.send = send
    }

    public var body: some View {
        if case .empty = model.kind, model.calibration == nil {
            empty
        } else {
            surface
        }
    }

    private var surface: some View {
        GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
            Group {
                if case .loading = model.kind {
                    VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                        placeholder(1)
                        placeholder(model.progress ?? 0.6)
                    }
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(model.message)
                    .accessibilityValue(model.progress.map { $0.formatted(.percent.precision(.fractionLength(0))) } ?? "")
                } else if let calibration = model.calibration {
                    let req = max(1, calibration.required)
                    let meterRole: GooseColorRole = calibration.isMet ? .signalRecoveryHigh : .coreIndex
                    VStack(alignment: .leading, spacing: model.compact ? 6 : 8) {
                        HStack(spacing: 8) {
                            if case .statusBanner(let status) = model.kind {
                                Circle().fill(theme.color(Self.statusColorRole(for: status)))
                                    .frame(width: 6, height: 6).accessibilityHidden(true)
                            }
                            if !model.message.isEmpty {
                                Text(model.message)
                                    .font(.subheadline.monospacedDigit())
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                            Spacer(minLength: 6)
                            Text("\(calibration.current) / \(calibration.required) \(Self.unitWord(calibration.labelKind))")
                                .font(.footnote.monospacedDigit())
                                .foregroundStyle(theme.color(.coreMeta))
                            if let action = model.availableAction {
                                GoosePill(model: PillSpec(kind: .glass, actions: [action],
                                                         operation: retryOperation), send: send)
                            }
                        }
                        if let arms = calibration.arms {
                            calibrationArmRow(label: "With", count: arms.withCount, required: req, role: meterRole)
                            calibrationArmRow(label: "Without", count: arms.withoutCount, required: req, role: meterRole)
                        } else {
                            GooseMeter(model: MeterSpec(
                                mode: .led,
                                samples: [Double(max(0, min(req, calibration.current)))],
                                domain: 0...Double(req),
                                signal: meterRole,
                                spoken: "\(calibration.current) / \(calibration.required) \(Self.unitWord(calibration.labelKind))",
                                segmentCount: req
                            ))
                            .frame(height: 9)
                        }
                    }
                } else {
                    let hint = Self.normalizedEmptyHint(model.emptyHint)
                    HStack(spacing: 8) {
                        if case .statusBanner(let status) = model.kind {
                            Circle().fill(theme.color(Self.statusColorRole(for: status)))
                                .frame(width: 6, height: 6).accessibilityHidden(true)
                        }
                        VStack(alignment: .leading, spacing: 2) {
                            if !model.message.isEmpty {
                                Text(model.message).font(.subheadline.monospacedDigit())
                            }
                            if let hint {
                                Text(hint)
                                    .font((model.message.isEmpty ? Font.subheadline : .footnote).monospacedDigit())
                                    .foregroundStyle(theme.color(model.message.isEmpty ? .contentPrimary : .coreMeta))
                                    .lineLimit(1)
                            }
                        }
                        Spacer(minLength: 6)
                        if let action = model.availableAction {
                            GoosePill(model: PillSpec(kind: .glass, actions: [action],
                                                     operation: retryOperation), send: send)
                        }
                    }
                }
            }
            .foregroundStyle(theme.color(.contentPrimary))
            .padding(.horizontal, 12)
            .padding(.vertical, model.compact ? 5 : 12)
        }
    }

    static func statusColorRole(for status: StateSpec.Status) -> GooseColorRole {
        switch status {
        case .warning: .coreDanger
        case .calibration: .coreIndex
        case .sample, .syncing: .coreFocus
        }
    }

    static func unitWord(_ kind: CoreCalibrationLabelKind) -> String {
        switch kind {
        case .baselineNights, .interferometerNights: "nights"
        case .alignedEvents: "events"
        case .programBaselineDays, .journalDays: "days"
        case .labDraws: "draws"
        }
    }

    static func normalizedEmptyHint(_ raw: String?) -> String? {
        guard let raw else { return nil }
        var trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while trimmed.hasSuffix(".") { trimmed.removeLast() }
        trimmed = trimmed.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        return trimmed.count <= 48 ? trimmed : String(trimmed.prefix(48))
    }

    private func calibrationArmRow(label: String, count: Int, required: Int, role: GooseColorRole) -> some View {
        HStack(spacing: 8) {
            Text(label)
                .font(.caption.monospacedDigit())
                .foregroundStyle(theme.color(.coreMeta))
                .frame(minWidth: 52, alignment: .leading)
            GooseMeter(model: MeterSpec(
                mode: .led,
                samples: [Double(max(0, min(required, count)))],
                domain: 0...Double(required),
                signal: role,
                spoken: "\(label) \(count) of \(required)",
                segmentCount: required
            ))
            .frame(height: 9)
            Text("\(count)/\(required)")
                .font(.caption.monospacedDigit())
                .foregroundStyle(theme.color(.coreMeta))
        }
    }

    private var retryOperation: Event.Operation {
        if case .errorRetry = model.kind { return .retry }
        return .activate
    }

    private func placeholder(_ fraction: Double) -> some View {
        GeometryReader { proxy in
            GoosePlaceholder(width: proxy.size.width * (fraction.isFinite ? max(0, min(1, fraction)) : 0))
        }
        .frame(height: GoosePlaceholder.height)
    }

    /// `empty`, drawn by `GooseEmptyState`. Many callers give the same words twice, and then they are said once.
    private var empty: some View {
        let hint = model.emptyHint?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let title = model.message.isEmpty ? hint : model.message
        return GooseEmptyState(title: title, sentence: hint == title ? "" : hint, button: model.availableAction.map { action in
            GooseAction(label: action.label, enabled: action.enabled) {
                if let event = action.event(retryOperation) { send(event) }
            }
        })
    }
}

/// The old deck, drawn by `GooseSheet`'s own panel: as high as its content, with a slot beside the title. The words above
/// the title are the line under it now. The tones and the cards behind it are not drawn any more. No new callers.
public struct GoosePeekingSheetDeck<Trailing: View, Content: View, Footer: View>: View {
    private let eyebrow: String
    private let title: String
    private let onDismiss: () -> Void
    private let trailing: () -> Trailing
    private let bodyContent: () -> Content
    private let footer: () -> Footer

    public init(
        eyebrow: String,
        titlePrimary: String,
        titleSecondary: String = "",
        washTone: GooseWashTone = .oxygenBpc,
        rimAccent: GooseWashTone? = nil,
        showPeekStack: Bool = true,
        onDismiss: @escaping () -> Void,
        @ViewBuilder trailing: @escaping () -> Trailing,
        @ViewBuilder body: @escaping () -> Content,
        @ViewBuilder footer: @escaping () -> Footer
    ) {
        self.eyebrow = eyebrow
        title = [titlePrimary, titleSecondary].filter { !$0.isEmpty }.joined(separator: " ")
        self.onDismiss = onDismiss
        self.trailing = trailing
        self.bodyContent = body
        self.footer = footer
    }

    public var body: some View {
        GooseSheetPanel(title: title, paneLine: eyebrow.isEmpty ? nil : eyebrow,
                        close: GooseSheetCorner(id: "sheet.close", run: onDismiss), hugs: true, escape: onDismiss,
                        trailing: trailing, content: { GooseSheetScroll(content: bodyContent) },
                        footer: { footer().frame(maxWidth: .infinity) })
    }
}

public extension GoosePeekingSheetDeck where Trailing == EmptyView, Footer == EmptyView {
    init(
        eyebrow: String,
        titlePrimary: String,
        titleSecondary: String = "",
        washTone: GooseWashTone = .oxygenBpc,
        rimAccent: GooseWashTone? = nil,
        showPeekStack: Bool = true,
        onDismiss: @escaping () -> Void,
        @ViewBuilder body: @escaping () -> Content
    ) {
        self.init(eyebrow: eyebrow, titlePrimary: titlePrimary, titleSecondary: titleSecondary,
                  washTone: washTone, rimAccent: rimAccent, showPeekStack: showPeekStack,
                  onDismiss: onDismiss, trailing: { EmptyView() }, body: body, footer: { EmptyView() })
    }
}

public extension GoosePeekingSheetDeck where Trailing == EmptyView {
    init(
        eyebrow: String,
        titlePrimary: String,
        titleSecondary: String = "",
        washTone: GooseWashTone = .oxygenBpc,
        rimAccent: GooseWashTone? = nil,
        showPeekStack: Bool = true,
        onDismiss: @escaping () -> Void,
        @ViewBuilder body: @escaping () -> Content,
        @ViewBuilder footer: @escaping () -> Footer
    ) {
        self.init(eyebrow: eyebrow, titlePrimary: titlePrimary, titleSecondary: titleSecondary,
                  washTone: washTone, rimAccent: rimAccent, showPeekStack: showPeekStack,
                  onDismiss: onDismiss, trailing: { EmptyView() }, body: body, footer: footer)
    }
}

public extension GoosePeekingSheetDeck where Footer == EmptyView {
    init(
        eyebrow: String,
        titlePrimary: String,
        titleSecondary: String = "",
        washTone: GooseWashTone = .oxygenBpc,
        rimAccent: GooseWashTone? = nil,
        showPeekStack: Bool = true,
        onDismiss: @escaping () -> Void,
        @ViewBuilder trailing: @escaping () -> Trailing,
        @ViewBuilder body: @escaping () -> Content
    ) {
        self.init(eyebrow: eyebrow, titlePrimary: titlePrimary, titleSecondary: titleSecondary,
                  washTone: washTone, rimAccent: rimAccent, showPeekStack: showPeekStack,
                  onDismiss: onDismiss, trailing: trailing, body: body, footer: { EmptyView() })
    }
}
