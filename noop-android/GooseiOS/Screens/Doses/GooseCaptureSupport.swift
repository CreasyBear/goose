import GooseAppState
import GooseBiohack
import GooseCore
import os
import SwiftUI
import UIKit

// MARK: - Geometry

/// Capture sheet geometry constants paired with Core-14 `GooseSheet` and `GooseScale`.
enum GooseCaptureMetrics {
    static let sheetRadius: CGFloat = GooseRadius.sheet
    static let grabber = CGSize(width: 36, height: 4)
    static let headerHeight: CGFloat = 44
    static let previewExpanded: CGFloat = 112
    static let previewCollapsed: CGFloat = 32
    static let chipHeight: CGFloat = 44
    static let rulerHeight: CGFloat = 76
    static let toggleHeight: CGFloat = 44
    static let takenRowHeight: CGFloat = 48
    static let optionsRowHeight: CGFloat = 52
    static let logHeight: CGFloat = 52
    static let logCornerRadius: CGFloat = 14

    static func previewCollapses(keyboard: Bool, picker: Bool, options: Bool) -> Bool { keyboard || picker || options }

    static func previewHeight(collapsed: Bool) -> CGFloat { collapsed ? previewCollapsed : previewExpanded }
}

// MARK: - Signposts

struct GooseCaptureTrace {
    static let signposter = OSSignposter(subsystem: "io.github.creasybear.goose", category: .pointsOfInterest)

    private var interval: OSSignpostIntervalState?
    var isOpen: Bool { interval != nil }

    mutating func open() {
        guard interval == nil else { return }
        interval = Self.signposter.beginInterval("capture", "open")
    }

    mutating func committed() {
        guard let interval else { return }
        Self.signposter.endInterval("capture", interval, "committed")
        self.interval = nil
    }

    mutating func dismissed() {
        guard let interval else { return }
        Self.signposter.endInterval("capture", interval, "dismissed")
        self.interval = nil
    }
}

// MARK: - Haptics

struct GooseHapticLimiter: Equatable {
    static let minInterval: TimeInterval = 0.04

    private(set) var lastTick: TimeInterval?

    mutating func admit(at time: TimeInterval) -> Bool {
        if let lastTick, time - lastTick < Self.minInterval, time >= lastTick { return false }
        lastTick = time
        return true
    }
}

// MARK: - Chips & Actions

struct GooseCaptureChip: View {
    @Environment(\.dynamicTypeSize) private var typeSize
    let title: String
    var detail: String?
    var isSelected = false
    var identifier: String?
    var spoken: String?
    let action: () -> Void

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        Button(action: action) {
            HStack(spacing: GooseSpacing.s4) {
                Text(title).gooseType(.labelMedium, color: isSelected ? .contentPrimary : .contentSecondary).lineLimit(1)
                if let detail {
                    Text(detail).gooseType(.tabularSmall, color: isSelected ? .contentPrimary : .contentTertiary).lineLimit(1)
                }
            }
            .padding(.horizontal, GooseSpacing.s12)
            .frame(minWidth: GooseCaptureMetrics.chipHeight, minHeight: GooseCaptureMetrics.chipHeight)
            .background(Capsule(style: .continuous).fill(theme.color(isSelected ? .surfaceDockActive : .surfaceSlabWash)))
            .overlay(Capsule(style: .continuous)
                .strokeBorder(theme.color(isSelected ? .borderGraticule : .surfaceHairlineRim), lineWidth: GooseSpacing.surfaceHairlineWidth))
            .contentShape(Capsule(style: .continuous))
        }
        .buttonStyle(GoosePressButtonStyle(scale: 0.97))
        .accessibilityLabel(spoken ?? title)
        .accessibilityValue(spoken == nil ? (detail ?? "") : "")
        .accessibilityAddTraits(isSelected ? .isSelected : [])
        .accessibilityIdentifier(identifier ?? title)
    }
}

@MainActor
struct GooseCaptureAction {
    var title = "Log"
    var spoken: String?
    var isEnabled: Bool
    let identifier: String
    let action: @MainActor () -> Void
}

// MARK: - Core-14 Sheet & Scale Wrappers

/// Where a capture sheet's amount ruler hands its `Step` / `Fine` row, so the sheet draws it in the footer directly
/// above Log instead of under the ruler, where the stationary footer would cut it at rest. One per capture
/// sheet; a ruler outside a capture sheet finds none and keeps its row under itself.
@Observable @MainActor
final class GooseCaptureGearSlot {
    struct Row {
        /// The ruler that owns the row, so a ruler leaving clears only its own.
        let owner: String
        let step: String
        let canFine: Bool
        let fine: Bool
        let actionId: String
        let send: Send
    }

    var row: Row?
}

@MainActor
struct GooseCaptureScaffold<Header: View, Focal: View, Controls: View>: View {
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var gearSlot = GooseCaptureGearSlot()
    let title: String
    var cancelTitle = "Cancel"
    var cancelDisabled = false
    let onCancel: @MainActor () -> Void
    var onKeyboardDone: (@MainActor () -> Void)?
    let log: GooseCaptureAction
    var logSummary: String?
    var panes: [String] = []
    var paneContent: (@MainActor (String) -> AnyView)?
    var onPop: (@MainActor () -> Void)?
    var embedded = false
    let header: @MainActor () -> Header
    let focal: @MainActor () -> Focal
    let controls: @MainActor () -> Controls

    init(
        title: String,
        cancelTitle: String = "Cancel",
        cancelDisabled: Bool = false,
        onCancel: @escaping @MainActor () -> Void,
        onKeyboardDone: (@MainActor () -> Void)? = nil,
        log: GooseCaptureAction,
        logSummary: String? = nil,
        panes: [String] = [],
        paneContent: (@MainActor (String) -> AnyView)? = nil,
        onPop: (@MainActor () -> Void)? = nil,
        embedded: Bool = false,
        @ViewBuilder header: @escaping @MainActor () -> Header,
        @ViewBuilder focal: @escaping @MainActor () -> Focal,
        @ViewBuilder controls: @escaping @MainActor () -> Controls
    ) {
        self.title = title
        self.cancelTitle = cancelTitle
        self.cancelDisabled = cancelDisabled
        self.onCancel = onCancel
        self.onKeyboardDone = onKeyboardDone
        self.log = log
        self.logSummary = logSummary
        self.panes = panes
        self.paneContent = paneContent
        self.onPop = onPop
        self.embedded = embedded
        self.header = header
        self.focal = focal
        self.controls = controls
    }

    var body: some View {
        if embedded {
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                page
                if let onKeyboardDone {
                    keyboardDoneRow(onKeyboardDone)
                }
                commit(operation: .activate)
            }
        } else {
            sheet
        }
    }

    private var sheet: some View {
        let titles = Dictionary(uniqueKeysWithValues: (["capture"] + panes).map { key in
            let words = (key == "capture" ? title : key).split(separator: " ", maxSplits: 1).map(String.init)
            return (key, GooseType.displayTitle(primary: words.first ?? key, secondary: words.dropFirst().first ?? ""))
        })
        return GooseSheet(model: SheetSpec(kind: .deck, sessionId: log.identifier, stackKeys: ["capture"] + panes,
                                    dirty: false, keyboardInset: onKeyboardDone == nil ? 0 : 1, canCommit: log.isEnabled,
                                    canDismiss: !cancelDisabled, titles: titles)) { key in
            if key == "capture" {
                page
            } else {
                paneContent?(key)
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("capture.zone2")
            }
        } footer: {
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                if let onKeyboardDone {
                    keyboardDoneRow(onKeyboardDone)
                } else if panes.isEmpty, let row = gearSlot.row {
                    // The ruler's Step / Fine row, pinned directly above Log while the capture page is the open card.
                    GooseScaleGearRow(step: row.step, canFine: row.canFine, fine: row.fine, actionId: row.actionId,
                                      send: row.send)
                }
                commit(operation: .commit(log.identifier))
            }
        } send: { event in
            switch event.operation {
            case .pop: onPop?()
            case .dismiss: onCancel()
            default: break
            }
        }
        .environment(gearSlot)
        .presentationDragIndicator(.hidden)
        .presentationBackground(.clear)
    }

    private var page: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            header()
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("capture.header")
            focal()
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("capture.zone1")
            controls()
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("capture.zone2")
        }
    }

    @ViewBuilder private func keyboardDoneRow(_ action: @escaping @MainActor () -> Void) -> some View {
        HStack {
            Spacer(minLength: 0)
            GoosePill(model: PillSpec(kind: .glass, actions: [CoreAction("entry.keyboardDone", "Done")])) { _ in
                action()
            }
        }
    }

    @ViewBuilder private func commit(operation: Event.Operation) -> some View {
        let cta = GoosePill(model: PillSpec(kind: .primary,
                                            actions: [CoreAction(log.identifier, log.title, enabled: log.isEnabled)],
                                            operation: operation)) { _ in log.action() }
            .accessibilityLabel(log.spoken ?? log.title)
        if logSummary == nil {
            cta.frame(maxWidth: .infinity)
        } else if typeSize.isAccessibilitySize {
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                if let logSummary {
                    Text(logSummary)
                        .gooseType(.tabularSmall, color: .contentSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                cta.frame(maxWidth: .infinity)
            }
        } else {
            HStack(spacing: GooseSpacing.s12) {
                if let logSummary {
                    Text(logSummary)
                        .gooseType(.tabularSmall, color: .contentSecondary)
                        .lineLimit(2)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                cta.fixedSize(horizontal: true, vertical: false)
            }
        }
    }
}

struct GooseCaptureModeHeader: View {
    let title: String
    let mode: Binding<GooseCaptureMode>?
    let current: GooseCaptureMode
    var isEnabled = true

    var body: some View {
        if let mode {
            GoosePill(model: PillSpec(kind: .segmented,
                                      actions: GooseCaptureMode.allCases.map {
                                          CoreAction("capture.mode.\($0.key)", $0.rawValue, enabled: isEnabled)
                                      }, selectedId: "capture.mode.\(current.key)")) { event in
                if case .select(let id) = event.operation,
                   let next = GooseCaptureMode.allCases.first(where: { id.hasSuffix(".\($0.key)") }) {
                    mode.wrappedValue = next
                }
            }
        }
    }
}

struct GooseCaptureAmountScale: View {
    let value: Double
    let range: ClosedRange<Double>
    let step: Double
    let fine: Bool
    let unit: String
    let id: String
    let label: String
    let setFine: (Bool) -> Void
    let adjust: (Double) -> Void

    private nonisolated static let pointScale = 40_000.0

    private func points(_ value: Double) -> Int64 {
        guard value.isFinite else { return 0 }
        return Int64(exactly: (value * Self.pointScale).rounded()) ?? (value < 0 ? Int64.min : Int64.max)
    }

    /// Present under a capture sheet: the ruler's Step / Fine row then goes to the sheet footer, above Log.
    @Environment(GooseCaptureGearSlot.self) private var gearSlot: GooseCaptureGearSlot?

    var body: some View {
        let quantum = max(4, points(step) / 4 * 4)
        let spec = ScaleSpec(mode: .pillRuler, min: points(range.lowerBound), max: points(range.upperBound),
                             value: points(value), step: quantum, fine: fine, unit: unit,
                             action: CoreAction(id, label), sessionId: id,
                             format: { points in
            (Double(points) / Self.pointScale).formatted(.number.precision(.fractionLength(0...4)))
        }, showsGearRow: gearSlot == nil)
        GooseScale(model: spec) { handle($0) }
            .accessibilityIdentifier(id)
            .onChange(of: "\(spec.gearStepText)|\(spec.canFine)|\(spec.fine)", initial: true) {
                gearSlot?.row = GooseCaptureGearSlot.Row(owner: id, step: spec.gearStepText, canFine: spec.canFine,
                                                          fine: spec.fine, actionId: spec.action.id, send: { handle($0) })
            }
            .onDisappear {
                if gearSlot?.row?.owner == id { gearSlot?.row = nil }
            }
    }

    private func handle(_ event: Event) {
        switch event.operation {
        case .adjust(let next): adjust(Double(next) / Self.pointScale)
        case .select(let gear): setFine(gear == "fine")
        default: break
        }
    }
}

// MARK: - Domain Previews

/// What a dose would do, from the core's own curve (`PkEngine.evaluateCurve`): the level with it and without it, the room that the
/// compound's half-life range gives, and what is left at bed. Every number on the sheet is read from the points that are drawn.
struct QuickLogForecast {
    let measure: GooseLevelMeasure
    let without: [GooseLevelPoint]
    let with: [GooseLevelPoint]
    /// Only for a compound whose half-life has a range, and never with the user's own half-life (DOSES-114).
    let low: [GooseLevelPoint]?
    let high: [GooseLevelPoint]?
    let start: Int64
    let end: Int64
    /// `nil` for a compound that is taken by the week, and for a dose taken after it.
    let bed: Int64?
    let byDay: Bool
    /// The moment the line speaks of: bedtime, or the highest level.
    private let told: Int64

    /// `nil` when the compound has no curve. `existing` are the doses of it that were logged, those of the same save among them.
    init?(spec: PkCompoundSpec, existing: [PkDoseInput], dose: PkDoseInput, meals: [Int64], bed: Int64, body: PkBodyContext) {
        guard let pair = try? GooseDosePreviewEngine.comparison(spec: spec, existing: existing, proposed: dose,
                                                                   meals: meals, bed: bed, body: body) else { return nil }
        let taken = dose.takenAtEpochSec
        func points(_ epochs: [(Int64, Double?)]) -> [GooseLevelPoint] { epochs.map { GooseLevelPoint(at: $0.0, level: $0.1) } }
        func unit(_ canonical: Double) -> Double { GoosePkSampling.doseUnitLevel(canonical, spec).value }
        switch (pair.before, pair.after) {
        case (.systemicMass(let base), .systemicMass(let whole)):
            measure = .dose(spec.defaultDose.unit)
            without = points(base.points.map { ($0.epochSec, unit($0.centralCanonical)) })
            with = points(whole.points.map { ($0.epochSec, unit($0.centralCanonical)) })
            low = whole.isRibbonCollapsed ? nil : points(whole.points.map { ($0.epochSec, $0.centralLowCanonical.map(unit)) })
            high = whole.isRibbonCollapsed ? nil : points(whole.points.map { ($0.epochSec, $0.centralHighCanonical.map(unit)) })
        case (.ethanolBac(let base), .ethanolBac(let whole)):
            measure = .bloodAlcohol
            without = points(base.points.map { ($0.epochSec, $0.michaelisMentenGdL) })
            with = points(whole.points.map { ($0.epochSec, $0.michaelisMentenGdL) })
            low = nil
            high = nil
        default: return nil
        }
        (start, end, byDay) = (pair.start, pair.end, pair.byDay)
        self.bed = pair.bed
        let peak = with.filter { $0.at >= taken }.max { ($0.level ?? 0) < ($1.level ?? 0) }?.at
        told = pair.bed ?? peak ?? taken
    }

    /// The level at bed with this dose. `nil` when bed is over, or on another day.
    var atBed: GooseReadout? { bed.flatMap { GooseLevelMath.level(with, at: $0) }.map(measure.readout) }

    /// What may be left at bed, by the compound's own figures: the higher limit once it is passed, else the lower one. Over the higher one
    /// it is low, over the lower one middle, and under it no tone. `nil` for a compound that has none.
    func limit(of spec: PkCompoundSpec) -> (words: String, tone: GooseTone)? {
        guard let bed, let left = GooseLevelMath.level(with, at: bed), case .dose = measure else { return nil }
        func inUnit(_ canonical: Double) -> Double { GoosePkSampling.doseUnitLevel(canonical, spec).value }
        let limits = [spec.bedtimeHighRiskCanonicalMg, spec.bedtimeCautionCanonicalMg].compactMap { $0 }
        guard let passed = limits.first(where: { left >= inUnit($0) }) ?? limits.last else { return nil }
        let isAbove = left >= inUnit(passed)
        let tone: GooseTone = !isAbove ? .none : passed == spec.bedtimeHighRiskCanonicalMg ? .low : .middle
        return (GooseFormatter.againstLimit(GooseFormatter.amount(passed, unit: spec.unitFamily.canonicalUnit), isAbove: isAbove), tone)
    }

    /// `Range at bed 106 to 190 mg est. This dose adds 95 mg est.`, or for a compound taken by the week `Peak 0.38 mg est. on Mon 28
    /// Dec, range 0.36 to 0.4 mg est.`
    func line(zone: PkZone, today: PkLocalDate) -> String? {
        guard let level = GooseLevelMath.level(with, at: told) else { return nil }
        let added = measure.readout(max(0, level - (GooseLevelMath.level(without, at: told) ?? 0)))
        let lowest = low.flatMap { GooseLevelMath.level($0, at: told) }, highest = high.flatMap { GooseLevelMath.level($0, at: told) }
        var range: GooseReadout?
        if let lowest, let highest, case .dose(let unit) = measure { range = GooseFormatter.levelRange(low: lowest, high: highest, unit: unit) }
        if bed != nil { return GooseFormatter.forecastAtBed(range: range, adds: added) }
        guard byDay else { return GooseFormatter.forecastAtBed(range: nil, adds: added) }
        return GooseFormatter.forecastPeak(measure.readout(level), day: PkLocalDate(epochSec: told, zone: zone), today: today, range: range, adds: added)
    }
}

/// The keyboard of a figure that is typed into. Nobody sees this field: what is typed stands in the figure. It refuses a change that
/// `GooseFormatter.takesDigits` refuses, so what stood there stays, and says so.
struct GooseFigureKeyboard: UIViewRepresentable {
    @Binding var isOpen: Bool
    let text: String
    let spoken: String
    let refused: @MainActor (Bool) -> Void
    let change: @MainActor (String) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> UITextField {
        let field = UITextField()
        field.keyboardType = .decimalPad
        field.textColor = .clear
        field.tintColor = .clear
        field.delegate = context.coordinator
        field.addTarget(context.coordinator, action: #selector(Coordinator.edited(_:)), for: .editingChanged)
        field.accessibilityLabel = spoken
        field.accessibilityIdentifier = "quickLog.amount"
        let bar = UIToolbar()
        let done = UIBarButtonItem(title: "Done", style: .done, target: context.coordinator, action: #selector(Coordinator.close))
        done.accessibilityIdentifier = "entry.keyboardDone"
        bar.items = [UIBarButtonItem(systemItem: .flexibleSpace), done]
        bar.sizeToFit()
        field.inputAccessoryView = bar
        return field
    }

    func updateUIView(_ field: UITextField, context: Context) {
        context.coordinator.owner = self
        if field.text != text { field.text = text }
        guard isOpen != field.isFirstResponder else { return }
        // After this pass: the keyboard changes the layout that is being made.
        DispatchQueue.main.async {
            if context.coordinator.owner.isOpen { field.becomeFirstResponder() } else { field.resignFirstResponder() }
        }
    }

    @MainActor final class Coordinator: NSObject, UITextFieldDelegate {
        var owner: GooseFigureKeyboard

        init(_ owner: GooseFigureKeyboard) { self.owner = owner }

        func textField(_ field: UITextField, shouldChangeCharactersIn range: NSRange, replacementString typed: String) -> Bool {
            let before = field.text ?? ""
            guard let place = Range(range, in: before) else { return false }
            let next = before.replacingCharacters(in: place, with: typed)
            let takes = GooseFormatter.takesDigits(next, before: before)
            if !takes { owner.refused(true) }
            return takes
        }

        // Publishing from shouldChange can feed a proposed value back through
        // updateUIView while UIKit is still applying the deletion or insertion.
        @objc func edited(_ field: UITextField) {
            owner.change(field.text ?? "")
            owner.refused(false)
        }

        func textFieldDidBeginEditing(_: UITextField) { owner.isOpen = true }

        func textFieldDidEndEditing(_: UITextField) { owner.isOpen = false }

        @objc func close() { owner.isOpen = false }
    }
}

struct GooseCaptureEnergyPreview: View {
    let eatenKcal: Double
    let draftKcal: Double
    let burnedKcal: Double
    var targetKcal: Double = 0
    var eatenProteinG: Double = 0
    var eatenCarbsG: Double = 0
    var eatenFatG: Double = 0
    var draftProteinG: Double = 0
    var draftCarbsG: Double = 0
    var draftFatG: Double = 0
    var compare = false
    var collapsed = false

    @Environment(\.gooseTheme) private var theme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    static func readout(eatenKcal: Double, draftKcal: Double, burnedKcal: Double, compare: Bool) -> String {
        let projected = eatenKcal + max(draftKcal, 0)
        var parts = ["Day \(GooseAccessibilityFormat.groupedInt(Int(projected.rounded()))) kcal"]
        if compare { parts.append("+\(GooseAccessibilityFormat.groupedInt(Int(max(draftKcal, 0).rounded()))) vs baseline") }
        else if burnedKcal > 0, let net = GooseFormat.signed(projected - burnedKcal, digits: 0) { parts.append("\(net) vs burned") }
        return parts.joined(separator: " · ")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: GooseSpacing.s8) {
                Circle().fill(theme.color(.signalFoodWarm)).frame(width: 6, height: 6).accessibilityHidden(true)
                Text(Self.readout(eatenKcal: eatenKcal, draftKcal: draftKcal, burnedKcal: burnedKcal, compare: compare))
                    .gooseType(.coordinate, color: .contentSecondary)
                    .monospacedDigit()
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                Spacer(minLength: GooseSpacing.s4)
                if draftKcal > 0 {
                    Text("+\(GooseAccessibilityFormat.groupedInt(Int(draftKcal.rounded()))) kcal")
                        .gooseType(.coordinate, color: .signalFoodWarm)
                        .monospacedDigit()
                        .lineLimit(1)
                }
            }
            .frame(height: GooseCaptureMetrics.previewCollapsed)
            Canvas { gc, size in draw(gc, size: size) }
                .padding(.horizontal, GooseSpacing.s12)
                .frame(height: GooseCaptureMetrics.previewExpanded - GooseCaptureMetrics.previewCollapsed)
                .background(
                    RoundedRectangle(cornerRadius: GooseRadius.compactCard, style: .continuous)
                        .fill(theme.color(.surfaceInstrument))
                        .overlay(
                            RoundedRectangle(cornerRadius: GooseRadius.compactCard, style: .continuous)
                                .strokeBorder(theme.color(.surfaceHairlineRim), lineWidth: GooseSpacing.surfaceHairlineWidth)
                        )
                )
                .opacity(collapsed ? 0 : 1)
                .accessibilityHidden(true)
        }
        .frame(height: GooseCaptureMetrics.previewHeight(collapsed: collapsed), alignment: .top)
        .clipped()
        .animation(GooseMotion.animation(GooseMotionTokens.sheet, reduceMotion: reduceMotion), value: collapsed)
    }

    private func draw(_ gc: GraphicsContext, size: CGSize) {
        let projected = eatenKcal + max(draftKcal, 0)
        let resolvedTarget = targetKcal
        let ceiling = max(resolvedTarget * 1.12, burnedKcal * 1.12, projected * 1.05, 1_800)
        let bar = CGRect(x: 0, y: 20, width: size.width, height: 7)
        gc.fill(Path(roundedRect: bar, cornerRadius: 3.5, style: .continuous), with: .color(theme.color(.trackSubtle)))
        let eatenW = min(max(eatenKcal / ceiling, 0), 1) * size.width
        let projectedW = min(max(projected / ceiling, 0), 1) * size.width
        if eatenW > 0 {
            gc.fill(Path(roundedRect: CGRect(x: 0, y: bar.minY, width: eatenW, height: bar.height),
                         cornerRadius: 3.5, style: .continuous),
                    with: .color(theme.color(.signalFoodWarm, opacity: 0.45)))
        }
        if projectedW > eatenW {
            gc.fill(Path(roundedRect: CGRect(x: eatenW, y: bar.minY, width: projectedW - eatenW, height: bar.height),
                         cornerRadius: 3.5, style: .continuous),
                    with: .color(theme.color(.signalFoodWarm)))
        }
        if compare, eatenW > 0 {
            gc.fill(Path(CGRect(x: eatenW - 0.5, y: bar.minY - 5, width: 1, height: bar.height + 10)),
                    with: .color(theme.color(.contentSecondary)))
        }
        let font = GooseFonts.font(GooseTypeRole.axisTabular.spec, fixedSize: 11)
        if burnedKcal > 0 {
            let x = min(max(burnedKcal / ceiling, 0), 1) * size.width
            gc.fill(Path(CGRect(x: x - 0.75, y: bar.minY - 6, width: 1.5, height: bar.height + 12)), with: .color(theme.color(.signalBurnCool)))
            let label = gc.resolve(Text("Burn \(GooseAccessibilityFormat.groupedInt(Int(burnedKcal.rounded())))").font(font).monospacedDigit()
                .foregroundStyle(theme.color(.signalBurnCool)))
            gc.draw(label, at: CGPoint(x: size.width, y: 3), anchor: .topTrailing)
        }
        let eatenLabel = resolvedTarget > 0
            ? "Saved \(GooseAccessibilityFormat.groupedInt(Int(eatenKcal.rounded()))) / \(GooseAccessibilityFormat.groupedInt(Int(resolvedTarget.rounded()))) kcal"
            : "Saved \(GooseAccessibilityFormat.groupedInt(Int(eatenKcal.rounded()))) kcal"
        let eaten = gc.resolve(Text(eatenLabel)
            .font(font).monospacedDigit().foregroundStyle(theme.color(.contentSecondary)))
        gc.draw(eaten, at: CGPoint(x: 0, y: 3), anchor: .topLeading)

        let targetP = resolvedTarget > 0 ? (resolvedTarget * 0.28 / 4).rounded() : 0
        let targetC = resolvedTarget > 0 ? (resolvedTarget * 0.44 / 4).rounded() : 0
        let targetF = resolvedTarget > 0 ? (resolvedTarget * 0.28 / 9).rounded() : 0
        let macros: [(String, Double, Double, Double, GooseColorRole)] = [
            ("P", eatenProteinG, draftProteinG, targetP, .signalMacroProtein),
            ("C", eatenCarbsG, draftCarbsG, targetC, .signalMacroCarbs),
            ("F", eatenFatG, draftFatG, targetF, .signalMacroFat),
        ]
        let gap: CGFloat = 10
        let cellW = max((size.width - gap * 2) / 3, 24)
        let macroY: CGFloat = size.height - 13
        for (idx, item) in macros.enumerated() {
            let x0 = CGFloat(idx) * (cellW + gap)
            let totalG = item.1 + max(item.2, 0)
            let cap = max(item.3, totalG * 1.05, 1)
            let savedFrac = min(max(item.1 / cap, 0), 1)
            let totalFrac = min(max(totalG / cap, 0), 1)
            let labelText = item.3 > 0
                ? "\(item.0) \(Int(totalG.rounded())) / \(Int(item.3.rounded()))g"
                : "\(item.0) \(Int(totalG.rounded()))g"
            let txt = gc.resolve(Text(labelText).font(font).monospacedDigit()
                .foregroundStyle(theme.color(item.2 > 0 ? item.4 : .contentSecondary)))
            gc.draw(txt, at: CGPoint(x: x0, y: macroY - 14), anchor: .topLeading)
            let rail = CGRect(x: x0, y: macroY, width: cellW, height: 4)
            gc.fill(Path(roundedRect: rail, cornerRadius: 2, style: .continuous), with: .color(theme.color(.trackSubtle)))
            if savedFrac > 0 {
                gc.fill(Path(roundedRect: CGRect(x: x0, y: macroY, width: cellW * savedFrac, height: 4),
                             cornerRadius: 2, style: .continuous),
                        with: .color(theme.color(item.4, opacity: 0.48)))
            }
            if totalFrac > savedFrac {
                gc.fill(Path(roundedRect: CGRect(x: x0 + cellW * savedFrac, y: macroY, width: cellW * (totalFrac - savedFrac), height: 4),
                             cornerRadius: 2, style: .continuous),
                        with: .color(theme.color(item.4)))
            }
        }
    }
}
