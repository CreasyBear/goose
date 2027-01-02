import GooseCore
import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI

/// One protocol card for every program shape: Daily Stack, Stepped Titration, On/Off Cycle and N-of-1 Trial.
/// Matches Doop `doses-programs` Slava material: top-right semantic wash, mono eyebrow, split-weight title,
/// dot-matrix ratio/adherence focal readout, cadence pills, and honest `Calibrating` / `—` fallbacks.
public struct ProgramCardSpec: Sendable, Identifiable {
    public typealias Kind = ProgramEditorShape

    /// Where the dose sits in its own curve right now, as Core classified it.
    public enum Phase: Sendable { case peak, trough }

    /// The `vs 14d Baseline` body chip: a measured delta, or honest calibration while either side is empty.
    public enum Baseline: Sendable, Equatable {
        case calibrating
        case delta(Double, unit: String)
    }

    public let id: String
    public let title: String
    public let kind: Kind
    /// Phase or cadence, e.g. `"Step 2 · 5 mg"`, `"Day 3 of 5 on"`, `"Daily · 21:00"`.
    public let cadence: String?
    public let phase: Phase?
    /// `0...100`. Core gives none while fewer than four doses were due: `doses` then says what there is to say.
    public let adherencePct: Double?
    /// The doses taken, of those due. `nil` where the card has no count.
    public let doses: (taken: Int, due: Int)?
    public let baseline: Baseline?
    /// How many readings the change rests on, before the program and since. `nil` where the card has no count.
    public private(set) var baselineReadings: (before: Int, since: Int)?
    public let action: CoreAction?

    public init(id: String, title: String, kind: Kind, cadence: String? = nil, phase: Phase? = nil,
                adherencePct: Double? = nil, doses: (taken: Int, due: Int)? = nil, baseline: Baseline? = nil, action: CoreAction? = nil) {
        (self.id, self.title, self.kind, self.cadence, self.phase) = (id, title, kind, cadence, phase)
        (self.adherencePct, self.doses, self.baseline, self.action) = (adherencePct, doses, baseline, action)
    }

    /// From Core's program rollup: its adherence and its body-weight delta, `nil` meaning not yet measurable.
    public init(rollup: ProgramRollupSnapshot, kind: Kind, cadence: String? = nil, phase: Phase? = nil,
                action: CoreAction? = nil) {
        self.init(id: rollup.programId, title: rollup.title, kind: kind,
                  cadence: cadence ?? rollup.progressBanner ?? rollup.trialStatusBadge, phase: phase,
                  adherencePct: rollup.adherencePct, doses: (rollup.dosesTaken, rollup.dosesPlanned),
                  baseline: rollup.bodyWeightDeltaKg.map { .delta($0, unit: "kg") } ?? .calibrating, action: action)
        baselineReadings = (rollup.bodyWeightDelta.baselineSampleCount, rollup.bodyWeightDelta.onProgramSampleCount)
    }

    var adherenceText: String {
        guard let pct = adherencePct, pct.isFinite else { return "—" }
        return GooseFormatter.percent(min(100, max(0, pct))).parts[0].number
    }

    /// What stands large on the card: `92%`, or `2/3` while too few doses were due for a share.
    var focalText: String {
        if adherencePct != nil { return "\(adherenceText)%" }
        return doses.flatMap { $0.due > 0 ? "\($0.taken)/\($0.due)" : nil } ?? "—"
    }

    var focalSpoken: String? {
        if adherencePct != nil { return "\(adherenceText) percent adherence" }
        return doses.map { $0.due > 0 ? "\($0.taken) of \($0.due) doses taken" : GooseMissing.nothingDue.text }
    }

    /// The program has started and none of its doses was due yet. Only then does the card say so in place of a share.
    var nothingDueYet: Bool { adherencePct == nil && doses?.due == 0 }

    var baselineText: String? {
        switch baseline {
        case nil: nil
        case .calibrating: String(localized: "Calibrating")
        case .delta(let value, let unit):
            GooseFormatter.change(from: 0, to: value, unit: unit, decimals: 1).text
        }
    }

    var spoken: String {
        let body = baselineText.map { text -> String in
            guard case .delta = baseline, let counts = baselineReadings else { return "\(text) versus 14 day baseline" }
            return "\(text) versus 14 day baseline, \(GooseFormatter.counted(counts.before, "reading")) before and \(counts.since) since"
        }
        return [title, kind.label, cadence, phase.map { $0 == .peak ? "Peak" : "Trough" }, focalSpoken, body]
            .compactMap { $0 }.joined(separator: ", ")
    }
}

public struct ProgramCard: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    private let spec: ProgramCardSpec
    private let send: Send
    private static let padding: CGFloat = 14

    public init(spec: ProgramCardSpec, send: @escaping Send) {
        self.spec = spec
        self.send = send
    }

    public var body: some View {
        let well = GooseConcentricRadius.inner(outer: GooseRadius.coreSlab, padding: Self.padding)
        let accent = theme.core21Color(spec.kind.washTone.core21)
        GooseSurface(tier: .slab, wash: .active(spec.kind.wash), cornerMark: false, washTone: spec.kind.washTone) {
            VStack(alignment: .leading, spacing: 10) {
                HStack(alignment: .top, spacing: 10) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(spec.kind.label.uppercased())
                            .font(.system(size: 10, weight: .semibold, design: .monospaced))
                            .tracking(0.95)
                            .foregroundStyle(accent)
                        titleView
                    }
                    Spacer(minLength: 6)
                    VStack(alignment: .trailing, spacing: 4) {
                        if spec.nothingDueYet {
                            GooseText(GooseMissing.nothingDue.text, role: .body)
                        } else if spec.focalText != "—" {
                            GooseDotMatrixNumeralView(
                                spec.focalText,
                                role: .heroDose,
                                colorRole: .contentPrimary,
                                unitForSemantics: spec.adherencePct != nil ? "percent adherence" : "doses taken",
                                identifier: "program.\(spec.id).adherence"
                            )
                        }
                        if let phase = spec.phase { phaseBadge(phase) }
                    }
                }
                HStack(spacing: 6) {
                    if let cadence = spec.cadence, !cadence.isEmpty { tag(cadence, accent: accent) }
                    if let text = spec.baselineText {
                        tag("vs 14d · \(text)", accent: nil)
                    }
                    Spacer(minLength: 0)
                    if spec.action != nil {
                        Text("Inspect ›")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(accent)
                    }
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 8)
                .background(theme.color(.coreRecess), in: RoundedRectangle(cornerRadius: well, style: .continuous))
            }
            .monospacedDigit()
            .foregroundStyle(theme.color(.contentPrimary))
            .padding(Self.padding)
        }
        .contentShape(RoundedRectangle(cornerRadius: GooseRadius.coreSlab, style: .continuous))
        .onTapGesture {
            if let event = spec.action?.event(.push(spec.id)) { send(event) }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spec.spoken)
        .accessibilityAddTraits(spec.action == nil ? [] : .isButton)
        .accessibilityIdentifier("program.\(spec.id)")
    }

    private var titleView: some View {
        let parts = spec.title.split(separator: " ", maxSplits: 1).map(String.init)
        let primary = parts.first ?? spec.title
        let secondary = parts.count > 1 ? parts[1] : ""
        return GooseNumeral(value: spec.title, unit: nil,
                            type: .cardTitle(primary: primary, secondary: secondary),
                            spoken: spec.title)
            .lineLimit(2)
    }

    /// Peak ▲ / Trough ▼: the glyph carries the meaning, the colour only reinforces it.
    private func phaseBadge(_ phase: ProgramCardSpec.Phase) -> some View {
        Label(phase == .peak ? String(localized: "Peak") : String(localized: "Trough"),
              systemImage: phase == .peak ? "arrowtriangle.up.fill" : "arrowtriangle.down")
            .font(.caption2.weight(.semibold))
            .foregroundStyle(theme.color(phase == .peak ? .contentPrimary : .coreMeta))
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(theme.color(phase == .peak ? .coreIndex : .coreRecess, opacity: phase == .peak ? 0.22 : 1),
                        in: Capsule())
            .fixedSize()
    }

    private func tag(_ text: String, accent: Color?) -> some View {
        Text(text)
            .font(.system(size: 10.5, weight: .semibold, design: .monospaced))
            .lineLimit(1)
            .foregroundStyle(accent ?? theme.inkSecondary)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(accent?.opacity(0.10) ?? theme.color(.coreRecess), in: Capsule())
            .overlay { Capsule().strokeBorder(accent?.opacity(0.32) ?? theme.color(.coreRimOrb), lineWidth: 1 / displayScale) }
    }
}

extension ProgramEditorShape {
    var label: String {
        switch self {
        case .dailyStack: String(localized: "Daily stack")
        case .steppedTitration: String(localized: "Titration")
        case .onOffCycle: String(localized: "Cycle")
        case .nOf1Trial: String(localized: "N-of-1 trial")
        }
    }

    /// The semantic hue pooled at the card's corner: one per program kind, the same on every door.
    var wash: GooseColorRole {
        switch self {
        case .dailyStack: .signalLabActive
        case .steppedTitration: .signalPkTirzepatide
        case .onOffCycle: .signalSleep
        case .nOf1Trial: .signalAmber
        }
    }

    var washTone: GooseWashTone {
        switch self {
        case .dailyStack: .oxygenBpc
        case .steppedTitration: .sema
        case .onOffCycle: .sleep
        case .nOf1Trial: .caffeine
        }
    }

    var symbol: String {
        switch self {
        case .dailyStack: "square.stack.3d.up"
        case .steppedTitration: "stairs"
        case .onOffCycle: "arrow.triangle.2.circlepath"
        case .nOf1Trial: "flask"
        }
    }
}
