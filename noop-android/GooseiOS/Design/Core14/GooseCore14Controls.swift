import GooseAppState
import GooseBiohack
import SwiftUI

public struct OrbSpec: Sendable {
    public enum Kind: Sendable { case navigation, action, capture, state }
    public enum Glyph: String, Sendable {
        case back = "chevron.backward"
        case forward = "chevron.forward"
        case close = "xmark"
        case check = "checkmark"
        case plus
        case minus
        case overflow = "ellipsis"
        case on = "ON"
        case off = "OFF"
        case live = "LIVE"

        var isWord: Bool { self == .on || self == .off || self == .live }
    }

    public let kind: Kind
    public let glyph: Glyph
    public let action: CoreAction?
    public let active: Bool

    public init(kind: Kind, glyph: Glyph, action: CoreAction?, active: Bool = false) {
        self.kind = kind
        self.glyph = glyph
        self.action = action
        self.active = active
    }
}

private typealias CorePress = GoosePressButtonStyle

public struct GooseOrb: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    @Environment(\.accessibilityReduceMotion) private var reduced
    private let model: OrbSpec
    private let send: Send

    public init(model: OrbSpec, send: @escaping Send) {
        self.model = model
        self.send = send
    }

    public var body: some View {
        if let action = model.action {
            Button {
                if let event = action.event() { send(event) }
            } label: {
                face
            }
            .buttonStyle(CorePress(dimWhenDisabled: true))
            .disabled(!action.enabled)
            .accessibilityLabel(action.label)
            .accessibilityIdentifier(action.id)
            .accessibilityValue(action.value ?? (model.kind == .state ? model.glyph.rawValue : ""))
            .accessibilityAddTraits((action.selected ?? model.active) ? .isSelected : [])
        } else {
            face
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(model.glyph.rawValue)
                .accessibilityHidden(!model.glyph.isWord)
        }
    }

    private var face: some View {
        let capture = model.kind == .capture
        let lit = model.kind == .state && model.active
        let rim = theme.color(lit ? .signalRecoveryHigh : .coreRimOrb)
        let size = GooseSpacing.coreOrbIOS
        return Group {
            if model.glyph.isWord {
                let glyphSymbol = model.glyph.rawValue
                Text(glyphSymbol).font(.system(size: 12, weight: .bold))
                    .contentTransition(.numericText())
            } else {
                Image(systemName: model.glyph.rawValue)
                    .font(.system(size: capture ? 23 : 18, weight: .medium))
            }
        }
        .foregroundStyle(capture ? theme.onActionPrimary : theme.color(.contentPrimary))
        .frame(width: size, height: size)
        .background {
            Circle()
                .fill(capture ? theme.actionPrimary : theme.color(lit ? .coreBadge : .coreGlass))
                .overlay {
                    if lit && !theme.pureOled {
                        Circle().fill(RadialGradient(colors: [theme.color(.signalRecoveryHigh, opacity: 0.32), .clear],
                                                     center: .topTrailing, startRadius: 0, endRadius: size))
                    }
                }
                .overlay {
                    Circle().strokeBorder(theme.coreRim, lineWidth: 1 / displayScale)
                    Circle().strokeBorder(rim, lineWidth: 1 / displayScale).opacity(lit ? 0.85 : 0)
                    if lit && !theme.pureOled {
                        Circle().inset(by: 1 / displayScale)
                            .strokeBorder(rim.opacity(0.42), lineWidth: 2 / displayScale)
                            .blur(radius: 1.5)
                            .transition(.opacity)
                    }
                }
        }
        .contentShape(Circle())
        .animation(GooseMotion.resolve(level: .L3, reduced: reduced, progress: nil).animation, value: lit)
        .animation(GooseMotion.resolve(level: .L3, reduced: reduced, progress: nil).animation, value: model.glyph)
    }
}

public struct PillSpec: Sendable {
    public enum Kind: Sendable { case primary, glass, destructive, segmented, chip }

    public let kind: Kind
    public let actions: [CoreAction]
    public let selectedId: String?
    public let dot: GooseColorRole?
    public let operation: Event.Operation
    let icon: String?
    let dockDoor: Bool

    public init(kind: Kind, actions: [CoreAction], selectedId: String? = nil, dot: GooseColorRole? = nil,
                operation: Event.Operation = .activate, icon: String? = nil, dockDoor: Bool = false) {
        self.kind = kind
        self.actions = actions
        self.selectedId = selectedId
        self.dot = dot
        self.operation = operation
        self.icon = icon
        self.dockDoor = dockDoor
    }
}

/// The old name for a button and a choice, for screens not rebuilt yet. New code calls the part itself.
///
/// - Primary, glass and destructive draw a `GooseButton`: same action, same label, same rule for when it is off, and the
///   height they have today.
/// - A glass pill that is on or off draws a `GooseOption`.
/// - Segmented draws a `GooseChoice`.
/// - A chip, a dock door and a glass pill with a dot have no match in the Goose UI system. They keep their old drawing until
///   their last caller goes: no fixes, no new callers.
public struct GoosePill: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    @Environment(\.gooseSheetCanCommit) private var canCommit
    private let model: PillSpec
    private let send: Send

    public init(model: PillSpec, send: @escaping Send) {
        self.model = model
        self.send = send
    }

    public var body: some View {
        if model.kind == .segmented {
            GooseChoice(options: model.actions.map { GooseChoiceOption(id: $0.id, label: $0.label, enabled: $0.enabled) },
                        selected: model.selectedId ?? model.actions.first { $0.selected == true }?.id, layout: .range) { id in
                if let event = model.actions.first(where: { $0.id == id })?.event(.select(id)) { send(event) }
            }
        } else if let action = model.actions.first {
            if let kind = buttonKind {
                if kind == .secondary, let chosen = action.selected {
                    GooseOption(label: action.label, chosen: chosen, enabled: isEnabled(action)) { press(action) }
                        .accessibilityIdentifier(action.id)
                } else {
                    button(action, kind: kind)
                }
            } else {
                pill(action)
            }
        }
    }

    /// Nothing for the kinds that keep their old drawing.
    private var buttonKind: GooseButtonKind? {
        if model.dockDoor { return nil }
        switch model.kind {
        case .primary: return .main
        case .destructive: return .destructive
        case .glass: return model.dot == nil ? .secondary : nil
        case .segmented, .chip: return nil
        }
    }

    private func button(_ action: CoreAction, kind: GooseButtonKind) -> some View {
        let fills = kind != .secondary
        return GooseButton(label: action.label, kind: kind, icon: model.icon == "plus" ? .plus : nil, enabled: isEnabled(action),
                           oldHeight: fills ? GooseSpacing.coreCTA : GooseSpacing.coreOrbIOS, fills: fills) { press(action) }
            .accessibilityIdentifier(action.id)
    }

    private func press(_ action: CoreAction) {
        if isEnabled(action), let event = action.event(model.operation) { send(event) }
    }

    /// A button that commits a sheet is also off while the sheet cannot be committed.
    private func isEnabled(_ action: CoreAction) -> Bool {
        if case .commit = model.operation { return action.enabled && canCommit }
        return action.enabled
    }

    /// Frozen: the old drawing of a chip and a dock door.
    private func pill(_ action: CoreAction) -> some View {
        let selected = model.selectedId == action.id || action.selected == true
        return Button { press(action) } label: {
            let layout = model.dockDoor ? AnyLayout(VStackLayout(spacing: 3)) : AnyLayout(HStackLayout(spacing: 6))
            layout {
                if let icon = model.icon {
                    if model.dockDoor {
                        CoreDockGlyph(symbol: icon, selected: selected)
                            .frame(width: 20, height: 20)
                            .accessibilityHidden(true)
                    } else {
                        Image(systemName: icon).font(.system(size: 15)).accessibilityHidden(true)
                    }
                }
                if let dot = model.dot {
                    Circle().fill(theme.color(dot)).frame(width: 6, height: 6).accessibilityHidden(true)
                }
                Text(action.label).font((model.dockDoor ? Font.footnote : .subheadline).weight(.semibold).monospacedDigit())
            }
            .multilineTextAlignment(.center)
            .padding(.leading, model.dockDoor ? 2 : (model.icon != nil ? 12 : 14))
            .padding(.trailing, model.dockDoor ? 2 : 14)
            .padding(.vertical, 4)
            .frame(minWidth: model.dockDoor ? 68 : GooseSpacing.coreOrbIOS, maxWidth: model.dockDoor ? .infinity : nil,
                   minHeight: GooseSpacing.coreOrbIOS)
            .foregroundStyle(theme.color(model.dockDoor && !selected ? .coreMeta : .contentPrimary))
            .background { Capsule().fill(model.dockDoor ? (selected ? theme.dockActive : .clear) : theme.elevated) }
            .overlay {
                if !model.dockDoor {
                    Capsule().strokeBorder(selected ? theme.color(.coreMark) : theme.color(.coreRimOrb),
                                           lineWidth: selected ? 1 : 1 / displayScale)
                }
            }
            .contentShape(Capsule())
        }
        .buttonStyle(CorePress())
        .disabled(!isEnabled(action))
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityIdentifier(action.id)
    }
}

private struct CoreDockGlyph: View {
    let symbol: String
    let selected: Bool

    var body: some View {
        Canvas { gc, size in
            let sx = size.width / 20
            let sy = size.height / 20
            func pt(_ x: CGFloat, _ y: CGFloat) -> CGPoint { CGPoint(x: x * sx, y: y * sy) }

            if selected {
                switch symbol {
                case "house":
                    var fill = Path()
                    fill.move(to: pt(10, 2))
                    fill.addLine(to: pt(18, 9))
                    fill.addLine(to: pt(16, 9))
                    fill.addLine(to: pt(16, 18))
                    fill.addLine(to: pt(12, 18))
                    fill.addLine(to: pt(12, 12.5))
                    fill.addLine(to: pt(8, 12.5))
                    fill.addLine(to: pt(8, 18))
                    fill.addLine(to: pt(4, 18))
                    fill.addLine(to: pt(4, 9))
                    fill.addLine(to: pt(2, 9))
                    fill.closeSubpath()
                    gc.fill(fill, with: .foreground)
                case "book.closed":
                    var cover = Path(roundedRect: CGRect(x: 4 * sx, y: 2.5 * sy, width: 12 * sx, height: 15 * sy),
                                     cornerRadius: 1.8 * min(sx, sy))
                    // Cut out spine seam and page lines using even-odd fill.
                    cover.addRect(CGRect(x: 6.4 * sx, y: 2.5 * sy, width: 1.2 * sx, height: 15 * sy))
                    cover.addRect(CGRect(x: 9.5 * sx, y: 6.3 * sy, width: 4.2 * sx, height: 1.3 * sy))
                    cover.addRect(CGRect(x: 9.5 * sx, y: 9.4 * sy, width: 4.2 * sx, height: 1.3 * sy))
                    gc.fill(cover, with: .foreground, style: FillStyle(eoFill: true))
                case "chart.line.uptrend.xyaxis":
                    var area = Path()
                    area.move(to: pt(2, 17))
                    area.addLine(to: pt(2, 15.5))
                    area.addLine(to: pt(8, 9))
                    area.addLine(to: pt(11, 12))
                    area.addLine(to: pt(18, 4))
                    area.addLine(to: pt(18, 17))
                    area.closeSubpath()
                    gc.opacity = 0.28
                    gc.fill(area, with: .foreground)
                    gc.opacity = 1
                    var line = Path()
                    line.move(to: pt(2, 16))
                    line.addLine(to: pt(8, 9))
                    line.addLine(to: pt(11, 12))
                    line.addLine(to: pt(18, 4))
                    gc.stroke(line, with: .foreground, style: StrokeStyle(lineWidth: 2.1, lineCap: .round, lineJoin: .round))
                    var head = Path()
                    head.move(to: pt(13, 4))
                    head.addLine(to: pt(18, 4))
                    head.addLine(to: pt(18, 9))
                    head.closeSubpath()
                    gc.fill(head, with: .foreground)
                default:
                    for y in [5.5, 10.0, 14.5] {
                        let bar = CGRect(x: 3.5 * sx, y: (CGFloat(y) - 1.2) * sy, width: 13 * sx, height: 2.4 * sy)
                        gc.fill(Path(roundedRect: bar, cornerRadius: 1.2 * sy), with: .foreground)
                    }
                }
            } else {
                let strokes: [[CGPoint]]
                switch symbol {
                case "house":
                    strokes = [[.init(x: 2, y: 9), .init(x: 10, y: 2), .init(x: 18, y: 9)],
                               [.init(x: 4, y: 8), .init(x: 4, y: 18), .init(x: 8, y: 18), .init(x: 8, y: 13),
                                .init(x: 12, y: 13), .init(x: 12, y: 18), .init(x: 16, y: 18), .init(x: 16, y: 8)]]
                case "book.closed":
                    strokes = [[.init(x: 4, y: 3), .init(x: 16, y: 3), .init(x: 16, y: 17), .init(x: 4, y: 17), .init(x: 4, y: 3)],
                               [.init(x: 7, y: 3), .init(x: 7, y: 17)],
                               [.init(x: 10, y: 7), .init(x: 13, y: 7)], [.init(x: 10, y: 10), .init(x: 13, y: 10)]]
                case "chart.line.uptrend.xyaxis":
                    strokes = [[.init(x: 2, y: 16), .init(x: 8, y: 9), .init(x: 11, y: 12), .init(x: 18, y: 4)],
                               [.init(x: 13, y: 4), .init(x: 18, y: 4), .init(x: 18, y: 9)]]
                default:
                    strokes = [6, 10, 14].map { [.init(x: 4, y: CGFloat($0)), .init(x: 16, y: CGFloat($0))] }
                }
                var path = Path()
                for stroke in strokes {
                    for (index, point) in stroke.enumerated() {
                        let scaled = pt(point.x, point.y)
                        if index == 0 { path.move(to: scaled) } else { path.addLine(to: scaled) }
                    }
                }
                gc.stroke(path, with: .foreground, style: StrokeStyle(lineWidth: 1.45, lineCap: .round, lineJoin: .round))
            }
        }
    }
}

public struct RowSpec: Sendable {
    public enum Mode: Sendable { case standard, compact, statColumns }
    public enum ProportionStyle: Sendable, Equatable { case led, track }
    public enum MicroTrack: Sendable, Equatable {
        case proportion(fraction: Double?, signal: GooseSeriesTint, style: ProportionStyle)
        case delta(value: Double?, domain: ClosedRange<Double>, neutralZero: Double, signal: GooseSeriesTint)
        case windowSpan(startFraction: Double, endFraction: Double, nowFraction: Double?, signal: GooseSeriesTint)
        case spark(samples: [Double?], highlightIndex: Int?, signal: GooseSeriesTint)

        var isMissing: Bool {
            switch self {
            case .proportion(let fraction, _, _):
                return fraction?.isFinite != true
            case .delta(let value, let domain, _, _):
                return value?.isFinite != true || !domain.lowerBound.isFinite
                    || !domain.upperBound.isFinite || domain.lowerBound >= domain.upperBound
            case .windowSpan(let start, let end, _, _):
                return !start.isFinite || !end.isFinite
            case .spark(let samples, _, _):
                return !samples.contains { $0?.isFinite == true }
            }
        }
    }

    public enum Accessory: Sendable {
        case none, value(String), chevron, disclosure(Bool), toggle(Bool), stepper(OrbSpec, OrbSpec), state(OrbSpec)
    }

    public struct Column: Identifiable, Sendable {
        public let id: String
        public let label: String
        public let value: String

        public init(_ id: String, _ label: String, _ value: String) {
            self.id = id
            self.label = label
            self.value = value
        }
    }

    public let mode: Mode
    public let title: String
    public let subtitle: String?
    public let timestamp: String?
    public let columns: [Column]
    public let accessory: Accessory
    public let action: CoreAction?
    public let accent: GooseSeriesTint?
    public let microTrack: MicroTrack?
    public let disclosureDetail: String?
    public let minHeight: CGFloat?

    public init(mode: Mode = .standard, title: String, subtitle: String? = nil, timestamp: String? = nil,
                columns: [Column] = [], accessory: Accessory = .none, action: CoreAction? = nil,
                accent: GooseSeriesTint? = nil, microTrack: MicroTrack? = nil, disclosureDetail: String? = nil,
                minHeight: CGFloat? = nil) {
        self.mode = mode
        self.title = title
        self.subtitle = subtitle
        self.timestamp = timestamp
        self.columns = columns
        self.accessory = accessory
        self.action = action
        self.accent = accent
        self.microTrack = microTrack
        self.disclosureDetail = disclosureDetail
        self.minHeight = minHeight
    }
}

/// The old name for a row, for screens not rebuilt yet. A standard and a compact row draw what `GooseListRow` draws: same
/// action, same label, off in the same cases. They keep what stands before the title and at the right, because the old call
/// can put any view there. New code calls `GooseListRow`.
///
/// The old call says itself whether there is a chevron, so a row here can still open something without one.
///
/// Stat columns, a stepper, a disclosure and a micro track have no match in the Goose UI system. They keep their old drawing
/// until their last caller goes: no fixes, no new callers.
public struct GooseRow<L: View, T: View>: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    @Environment(\.dynamicTypeSize) private var dynamicType
    @Environment(\.accessibilityReduceMotion) private var reduced
    @State private var localExpanded = false
    private let model: RowSpec
    private let leading: () -> L
    private let trailing: () -> T
    private let send: Send

    public init(model: RowSpec, @ViewBuilder leading: @escaping () -> L,
                @ViewBuilder trailing: @escaping () -> T, send: @escaping Send) {
        self.model = model
        self.leading = leading
        self.trailing = trailing
        self.send = send
    }

    public var body: some View {
        if isFrozen { frozen } else { listRow }
    }

    private var isFrozen: Bool {
        if model.mode == .statColumns || model.microTrack != nil || model.disclosureDetail != nil { return true }
        switch model.accessory {
        case .disclosure, .stepper: return true
        case .none, .value, .chevron, .toggle, .state: return false
        }
    }

    // MARK: The new drawing

    @ViewBuilder private var listRow: some View {
        if let action = model.action, case .toggle(let isOn) = model.accessory {
            Toggle(isOn: Binding(get: { isOn }, set: { _ in dispatch(action) })) { face }
                .toggleStyle(GooseRowToggleStyle(inSheet: true, reach: 0))
                .disabled(!action.enabled)
                .accessibilityLabel(action.label)
        } else if let action = model.action, !hasIndependentAccessory {
            Button { dispatch(action) } label: { face }
                .buttonStyle(GooseRowPressStyle(inSheet: true, reach: 0))
                .disabled(!action.enabled)
                .accessibilityLabel(action.label)
                .accessibilityValue(accessoryValue)
        } else {
            face.accessibilityElement(children: .contain)
        }
    }

    private var face: some View {
        GooseRowFace(title: model.title, muted: model.action.map { !$0.enabled } ?? false,
                     lines: model.subtitle.map { [GooseRowText(text: $0)] } ?? [], minHeight: faceHeight, centresLead: true) {
            if let accent = model.accent {
                if let place = accent.compoundSlot {
                    GooseCompoundMark(mark: .place(place))
                } else {
                    Circle().fill(theme.color(accent)).frame(width: GooseCompoundMark.size, height: GooseCompoundMark.size)
                        .accessibilityHidden(true)
                }
            }
            if let time = model.timestamp {
                GooseText(time, role: .detail, digits: true).frame(minWidth: GooseSpacing.coreTimeSlot, alignment: .leading)
            }
            leading()
        } under: {
            EmptyView()
        } trail: {
            trailing()
            faceAccessory
        }
        .padding(.horizontal, GooseSpacing.pageEdge)
    }

    /// A height the caller asks for wins.
    private var faceHeight: CGFloat {
        if let minHeight = model.minHeight { return minHeight }
        if case .toggle = model.accessory { return GooseRowHeight.toggle }
        return GooseRowHeight.of(lines: model.subtitle == nil ? 1 : 2, inSheet: false)
    }

    @ViewBuilder private var faceAccessory: some View {
        switch model.accessory {
        case .value(let value):
            GooseText(value, role: .body, color: value == GooseFormatter.noValue ? .textTertiary : .textPrimary)
        case .chevron: GooseIconView(icon: .forward, color: .textTertiary)
        case .toggle(let isOn): GooseSwitchFace(isOn: isOn, enabled: model.action?.enabled ?? true)
        case .state(let orb): GooseOrb(model: orb, send: send)
        case .none, .disclosure, .stepper: EmptyView()
        }
    }

    // MARK: Frozen

    @ViewBuilder private var frozen: some View {
        if model.mode == .statColumns {
            let stacked = dynamicType.isAccessibilitySize
            let layout = stacked ? AnyLayout(VStackLayout(spacing: 8)) : AnyLayout(HStackLayout(spacing: 0))
            let columns = Array(model.columns.prefix(4))
            layout {
                ForEach(columns) { column in
                    VStack(spacing: 3) {
                        Text(column.label).font(.footnote).foregroundStyle(theme.color(.coreMeta))
                        Text(column.value).font(.subheadline.weight(.semibold).monospacedDigit())
                    }
                    .frame(maxWidth: .infinity)
                    .overlay(alignment: .trailing) {
                        if !stacked && column.id != columns.last?.id {
                            Rectangle().fill(theme.color(.coreDivider))
                                .frame(width: 1 / displayScale)
                                .accessibilityHidden(true)
                        }
                    }
                    .accessibilityElement(children: .combine)
                }
            }
            .padding(12)
            .foregroundStyle(theme.color(.contentPrimary))
            .accessibilityElement(children: .contain)
        } else if let action = model.action, case .toggle(let active) = model.accessory {
            Toggle(isOn: Binding(get: { active }, set: { _ in dispatch(action) })) { rowHeader }
                .toggleStyle(CoreRowToggleStyle(spoken: action.label, active: active))
                .disabled(!action.enabled)
        } else if !hasIndependentAccessory && (model.action != nil || model.disclosureDetail != nil || isDisclosureAccessory) {
            VStack(alignment: .leading, spacing: 0) {
                Button { handleRowTap() } label: { rowHeader }
                    .buttonStyle(CorePress(dimWhenDisabled: true))
                    .disabled(model.action.map { !$0.enabled } ?? false)
                    .accessibilityLabel(model.action?.label ?? model.title)
                    .accessibilityValue(accessoryValue)
                expandedDetailView
            }
        } else {
            VStack(alignment: .leading, spacing: 0) {
                rowHeader
                    .accessibilityElement(children: .contain)
                expandedDetailView
            }
        }
    }

    private var isDisclosureAccessory: Bool {
        if case .disclosure = model.accessory { return true }
        return false
    }

    private var isDetailExpanded: Bool {
        if case .disclosure(let expanded) = model.accessory {
            return model.action != nil ? expanded : localExpanded
        }
        return localExpanded
    }

    private var accessoryValue: String {
        var parts: [String] = []
        switch model.accessory {
        case .value(let value): parts.append(value)
        case .disclosure:
            parts.append(isDetailExpanded ? String(localized: "Expanded") : String(localized: "Collapsed"))
        case .none where model.microTrack?.isMissing == true:
            parts.append(GooseFormat.missing)
        default: break
        }
        if model.disclosureDetail != nil && !isDisclosureAccessory {
            parts.append(isDetailExpanded ? String(localized: "Expanded") : String(localized: "Collapsed"))
        }
        return parts.joined(separator: ", ")
    }

    private var hasIndependentAccessory: Bool {
        switch model.accessory {
        case .stepper, .state: true
        default: false
        }
    }

    private var hasTrailingContent: Bool {
        if T.self != EmptyView.self { return true }
        if model.disclosureDetail != nil { return true }
        switch model.accessory {
        case .none: return model.microTrack?.isMissing == true
        default: return true
        }
    }

    private var rowHeader: some View {
        ViewThatFits(in: .horizontal) {
            HStack(alignment: .center, spacing: 8) {
                leadingCluster
                textColumn
                Spacer(minLength: 4)
                trailingCluster
                    .layoutPriority(1)
            }
            .fixedSize(horizontal: false, vertical: true)

            VStack(alignment: .leading, spacing: 6) {
                HStack(alignment: .top, spacing: 8) {
                    leadingCluster
                    textColumn
                }
                .fixedSize(horizontal: false, vertical: true)
                if hasTrailingContent {
                    HStack(spacing: 8) {
                        Spacer(minLength: 0)
                        trailingCluster
                    }
                }
            }
        }
        .font(model.mode == .compact ? .system(.footnote, design: .monospaced) : .subheadline.weight(.medium))
        .monospacedDigit()
        .foregroundStyle(theme.color(.contentPrimary))
        .padding(.vertical, rowPadding)
        .padding(.horizontal, GooseSpacing.pageEdge)
        .frame(minHeight: model.minHeight ?? (model.mode == .compact && model.action == nil ? 40 : 52))
        .contentShape(Rectangle())
    }

    @ViewBuilder
    private var leadingCluster: some View {
        if let accent = model.accent {
            if model.mode == .compact {
                Circle()
                    .fill(theme.color(accent))
                    .frame(width: 8, height: 8)
                    .accessibilityHidden(true)
            } else {
                RoundedRectangle(cornerRadius: 1.5, style: .continuous)
                    .fill(theme.color(accent))
                    .frame(width: 3)
                    .padding(.vertical, 2)
                    .accessibilityHidden(true)
            }
        }
        if let time = model.timestamp {
            Text(time).frame(minWidth: GooseSpacing.coreTimeSlot, alignment: .leading)
        }
        leading()
    }

    private var textColumn: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(model.title)
                .fixedSize(horizontal: false, vertical: true)
            if let subtitle = model.subtitle {
                Text(subtitle)
                    .font(.footnote)
                    .foregroundStyle(theme.color(.coreMeta))
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let track = model.microTrack {
                microTrackView(track)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var trailingCluster: some View {
        HStack(spacing: 8) {
            trailing()
            if case .none = model.accessory, model.microTrack?.isMissing == true {
                Text(GooseFormat.missing)
                    .foregroundStyle(theme.color(.coreMeta))
            } else {
                accessory
            }
            if model.disclosureDetail != nil && !isDisclosureAccessory {
                disclosureChevron(expanded: isDetailExpanded)
            }
        }
    }

    @ViewBuilder
    private func microTrackView(_ track: RowSpec.MicroTrack) -> some View {
        switch track {
        case .proportion(let fraction, let signal, let style):
            let valid = fraction.flatMap { $0.isFinite ? min(1, max(0, $0)) : nil }
            GooseMeter(model: MeterSpec(
                mode: style == .led ? .led : .track,
                samples: [valid],
                domain: 0...1,
                signal: signal.role,
                compoundSlot: signal.compoundSlot,
                spoken: ""
            ))
            .frame(maxWidth: .infinity)
            .frame(height: 9)
        case .delta(let value, let domain, let neutralZero, let signal):
            let span = domain.upperBound - domain.lowerBound
            let validDomain = domain.lowerBound.isFinite && domain.upperBound.isFinite && span > 0
            let normValue = validDomain
                ? value.flatMap { $0.isFinite ? min(1, max(0, ($0 - domain.lowerBound) / span)) : nil }
                : nil
            let normNeutral = validDomain && neutralZero.isFinite
                ? min(1, max(0, (neutralZero - domain.lowerBound) / span))
                : 0.5
            GooseScale(model: ScaleSpec(
                microSpectrum: .init(fraction: normValue, neutralFraction: normNeutral, tint: signal),
                action: CoreAction("row.delta", model.title, enabled: false)
            )) { _ in }
            .frame(maxWidth: .infinity)
            .frame(height: 14)
        case .windowSpan(let startFraction, let endFraction, let nowFraction, let signal):
            let lo = startFraction.isFinite ? min(1, max(0, startFraction)) : 0
            let hi = endFraction.isFinite ? min(1, max(lo, endFraction)) : lo
            GooseMeter(model: MeterSpec(
                mode: .track,
                samples: [],
                domain: 0...1,
                signal: signal.role,
                compoundSlot: signal.compoundSlot,
                spoken: "",
                span: lo...hi,
                nowFraction: nowFraction.flatMap { $0.isFinite ? min(1, max(0, $0)) : nil }
            ))
            .frame(maxWidth: .infinity)
            .frame(height: 9)
        case .spark(let samples, let highlightIndex, let signal):
            let finite = samples.compactMap { $0 }.filter(\.isFinite)
            let lo = finite.min() ?? 0
            let hi = finite.max() ?? 1
            let domain: ClosedRange<Double> = hi > lo ? lo...hi : (lo - 1)...(lo + 1)
            GooseMeter(model: MeterSpec(
                mode: .spark,
                samples: samples,
                domain: domain,
                signal: signal.role,
                compoundSlot: signal.compoundSlot,
                spoken: "",
                highlightIndex: highlightIndex
            ))
            .frame(maxWidth: .infinity)
            .frame(height: 16)
        }
    }

    @ViewBuilder
    private var expandedDetailView: some View {
        if isDetailExpanded, let detail = model.disclosureDetail, !detail.isEmpty {
            Text(detail)
                .font(.footnote)
                .foregroundStyle(theme.color(.contentSecondary))
                .lineLimit(12)
                .multilineTextAlignment(.leading)
                .fixedSize(horizontal: false, vertical: true)
                .textSelection(.enabled)
                .padding(.horizontal, GooseSpacing.pageEdge)
                .padding(.bottom, 10)
        }
    }

    private func disclosureChevron(expanded: Bool) -> some View {
        Image(systemName: expanded ? "chevron.up" : "chevron.down")
            .font(.system(size: 13, weight: .medium))
            .accessibilityLabel(expanded ? String(localized: "Expanded") : String(localized: "Collapsed"))
    }

    private var rowPadding: CGFloat {
        if case .state = model.accessory { return 10 }
        return 4
    }

    @ViewBuilder private var accessory: some View {
        switch model.accessory {
        case .none: EmptyView()
        case .value(let value): Text(value).foregroundStyle(theme.color(model.mode == .compact ? .contentPrimary : .coreMeta))
        case .chevron:
            Image(systemName: "chevron.forward")
                .font(.system(size: 13, weight: .medium))
                .accessibilityHidden(true)
        case .disclosure:
            disclosureChevron(expanded: isDetailExpanded)
        case .toggle(let on):
            GooseSwitchFace(isOn: on, enabled: model.action?.enabled ?? true)
        case .stepper(let minus, let plus):
            GooseOrb(model: minus, send: send)
            GooseOrb(model: plus, send: send)
        case .state(let orb):
            GooseOrb(model: orb, send: send)
        }
    }

    private func handleRowTap() {
        if (model.disclosureDetail != nil && !isDisclosureAccessory) || (isDisclosureAccessory && model.action == nil) {
            let animation = GooseMotion.resolve(level: .L3, reduced: reduced, progress: nil).animation
            withAnimation(animation) { localExpanded.toggle() }
        }
        if let action = model.action { dispatch(action) }
    }

    private func dispatch(_ action: CoreAction) {
        if let event = action.event() { send(event) }
    }

    /// The caller supplies the same ordered row IDs it owns and each corresponding row.
    public static func group<ID: Hashable, R: View>(_ ids: [ID], @ViewBuilder row: @escaping (ID) -> R) -> some View {
        VStack(spacing: 0) {
            ForEach(ids.indices, id: \.self) { index in
                if index > 0 { GooseRowLine().padding(.horizontal, GooseSpacing.pageEdge) }
                row(ids[index]).id(ids[index])
            }
        }
    }
}

private struct CoreRowToggleStyle: ToggleStyle {
    let spoken: String
    let active: Bool

    func makeBody(configuration: Configuration) -> some View {
        Button { configuration.isOn.toggle() } label: { configuration.label }
            .buttonStyle(CorePress(dimWhenDisabled: true))
            .accessibilityLabel(spoken)
            .accessibilityValue(active ? "On" : "Off")
            .accessibilityAddTraits(.isToggle)
    }
}

public struct FieldSpec: Sendable {
    public enum Kind: Sendable { case text, numeric, search, barcode }

    public let id: String
    public let kind: Kind
    public let value: String
    public let label: String
    public let unit: String?
    public let error: String?
    public let enabled: Bool

    public init(id: String, kind: Kind, value: String, label: String, unit: String? = nil,
                error: String? = nil, enabled: Bool = true) {
        self.id = id
        self.kind = kind
        self.value = value
        self.label = label
        self.unit = unit
        self.error = error
        self.enabled = enabled
    }
}

/// Namespaced so the core screen never clashes with the app's own `GooseScreen`. `GooseCore14.GooseField` is the old name of
/// `GooseField`, for screens not rebuilt yet.
public enum GooseCore14 {
    typealias GooseField = CoreFieldName
}

/// Inside `GooseCore14` the name `GooseField` would point at itself.
typealias CoreFieldName = GooseField
