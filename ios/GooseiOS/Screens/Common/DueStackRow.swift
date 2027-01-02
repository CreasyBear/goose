import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI

/// One due dose or one co-timed stack, ready for a single-tap check-off. Every string is engine-supplied: the row
/// formats nothing but the countdown to its own undo deadline, and computes no PK, draw volume or site.
public struct DueStackRowSpec: Sendable, Identifiable {
    public struct Item: Sendable, Equatable {
        public let compoundName: String
        /// Amount with unit, e.g. `"5 mg"`.
        public let dose: String
        /// Auto-suggested injection site, e.g. `"Abdomen UR"`.
        public let site: String?
        /// The one vial Take draws from, by name. Nil when nothing is drawn.
        public let vialName: String?
        /// Its U-100 draw as Core computed it, e.g. `"12.5"` (units).
        public let drawUnits: String?
        /// Usable vials when there is more than one: none is picked, so none is drawn.
        public let openVials: Int?
        /// What was logged by hand of this compound beside the dose, in words. Nil with nothing.
        public let loggedByHand: String?

        public init(compoundName: String, dose: String, site: String? = nil, vialName: String? = nil, drawUnits: String? = nil,
                    openVials: Int? = nil, loggedByHand: String? = nil) {
            (self.compoundName, self.dose, self.site) = (compoundName, dose, site)
            (self.vialName, self.drawUnits, self.openVials) = (vialName, drawUnits, openVials)
            self.loggedByHand = loggedByHand
        }

        /// The owner has to pick a vial, or none, before this dose can be taken (DOSES-069).
        public var needsVial: Bool { openVials != nil }

        /// `Vial A · draw 12.5 U`, or `2 vials to choose from`. Nil when the dose comes from no vial.
        public var vialText: String? {
            if let vialName { return [vialName, drawUnits.map { "draw \($0) U" }].compactMap { $0 }.joined(separator: " · ") }
            return openVials.map { "\($0) vials to choose from" }
        }
    }

    public enum State: Sendable, Equatable {
        case due, overdue
        /// Later today or later still: listed, and taking it now is taking it early.
        case upcoming
        /// Logged; undo stays offered until this monotonic uptime deadline (`SheetSpec.undoDeadline()`: 5 s, or a
        /// 15 min window for a stack).
        case logged(undoUntilUptimeMs: Int64?)
    }

    /// Where a dose set for `dueAtSec` stands at `nowSec`, by the core's one rule (`DoseDueSlots.phase`).
    static func state(dueAtSec: Int64, nowSec: Int64) -> State {
        switch DoseDueSlots.phase(dueAtSec: dueAtSec, nowSec: nowSec) {
        case .comingUp: .upcoming
        case .due: .due
        case .overdue: .overdue
        }
    }

    public let id: String
    public let title: String
    public let items: [Item]
    /// Scheduled local time, e.g. `"09:00"`.
    public let dueTime: String
    public let state: State
    public let action: CoreAction
    public let undo: CoreAction?

    public init(id: String, title: String, items: [Item], dueTime: String, state: State = .due,
                action: CoreAction, undo: CoreAction? = nil) {
        (self.id, self.title, self.items, self.dueTime, self.state) = (id, title, items, dueTime, state)
        (self.action, self.undo) = (action, undo)
    }

    /// From Swift Core's due-stack projection: names, amounts and the advisor's site, verbatim.
    public init(group: GooseDueGroupSummary, dueTime: String, state: State = .due, action: CoreAction,
                undo: CoreAction? = nil) {
        let items = group.items.map {
            Item(compoundName: $0.compoundName,
                 dose: GooseFormat.dose($0.amount, $0.unit),
                 site: $0.recommendedSite?.label)
        }
        self.init(id: group.id, title: items.count == 1 ? items[0].compoundName : group.title, items: items,
                  dueTime: dueTime, state: state, action: action, undo: undo)
    }

    var spoken: String {
        let doses = items.map { item in
            [item.compoundName, item.dose, item.site, item.vialText, item.loggedByHand].compactMap { $0 }
                .joined(separator: " ")
        }.joined(separator: ", ")
        let status: String = switch state {
        case .due: String(localized: "due \(dueTime)")
        case .overdue: String(localized: "overdue since \(dueTime)")
        case .upcoming: String(localized: "coming up at \(dueTime)")
        case .logged: String(localized: "logged")
        }
        return "\(title), \(doses), \(status)"
    }
}

public struct DueStackRow: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    /// The undo countdown ticks only under the lit door.
    @Environment(\.gooseDoorIsActive) private var doorIsActive
    private let spec: DueStackRowSpec
    private let send: Send
    private static let padding: CGFloat = 12

    public init(spec: DueStackRowSpec, send: @escaping Send) {
        self.spec = spec
        self.send = send
    }

    private var logged: Bool { if case .logged = spec.state { true } else { false } }

    public var body: some View {
        GooseSurface(tier: .slab, wash: spec.state == .overdue ? .active(.signalWarning) : .none, cornerMark: false) {
            HStack(alignment: .top, spacing: 10) {
                GooseOrb(model: OrbSpec(kind: .state, glyph: .check,
                                        action: CoreAction(spec.action.id, String(localized: "Take \(spec.title)"),
                                                           enabled: spec.action.enabled && !logged && !spec.items.contains(where: \.needsVial)),
                                        active: logged), send: send)
                    .accessibilityValue(spec.spoken)
                VStack(alignment: .leading, spacing: 6) {
                    let cleanTitle = spec.state == .overdue
                        ? spec.title.replacingOccurrences(of: " (Overdue)", with: "")
                        : spec.title
                    HStack(alignment: .firstTextBaseline, spacing: 6) {
                        Text(cleanTitle).font(.subheadline.weight(.semibold)).lineLimit(2)
                        if spec.items.count > 1 {
                            tag("×\(spec.items.count)", symbol: "square.stack.3d.up")
                        }
                    }
                    ForEach(Array(spec.items.enumerated()), id: \.offset) { _, item in
                        itemLine(item)
                    }
                }
                Spacer(minLength: 4)
                trailing
            }
            .monospacedDigit()
            .foregroundStyle(theme.color(.contentPrimary))
            .padding(Self.padding)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dueStack.\(spec.id)")
    }

    private func itemLine(_ item: DueStackRowSpec.Item) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(spec.items.count > 1 ? "\(item.compoundName) \(item.dose)" : item.dose)
                .font(.footnote.monospacedDigit())
                .foregroundStyle(theme.color(.coreMeta))
                .lineLimit(2)
                .fixedSize(horizontal: false, vertical: true)
            if item.site != nil || item.vialText != nil {
                GooseFlowLayout(spacing: 6, lineSpacing: 4) {
                    if let site = item.site { tag(site, symbol: "mappin") }
                    if let vial = item.vialText { tag(vial, symbol: "syringe") }
                }
            }
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private var trailing: some View {
        switch spec.state {
        case .due, .overdue, .upcoming:
            VStack(alignment: .trailing, spacing: 2) {
                Text(spec.dueTime).gooseRowValue(compact: true)
                if spec.state == .overdue {
                    Label("Overdue", systemImage: "exclamationmark.triangle")
                        .labelStyle(.titleAndIcon)
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(theme.color(.signalWarning))
                }
            }
        case .logged(let deadline):
            if let undo = spec.undo, let deadline {
                // Once a second until the deadline, then never again: the row keeps `.logged` after the undo is gone.
                let countdown = GooseCountdownSchedule(deadlineUptimeMs: deadline, nowUptimeMs: SheetSpec.uptimeMs, now: Date(),
                                                       running: doorIsActive)
                TimelineView(countdown) { context in
                    let remaining = countdown.remainingMs(at: context.date)
                    if remaining > 0 {
                        HStack(spacing: 6) {
                            Text(Self.countdown(remaining)).font(.footnote.monospacedDigit())
                                .foregroundStyle(theme.color(.coreMeta))
                                .accessibilityLabel(String(localized: "Undo available for \(Self.countdown(remaining))"))
                            GoosePill(model: PillSpec(kind: .glass, actions: [undo], operation: .undo(spec.id)), send: send)
                        }
                    }
                }
            }
        }
    }

    /// `m:ss` to a monotonic deadline, rounded up so the last second still reads `0:01`.
    static func countdown(_ remainingMs: Int64) -> String {
        let seconds = max(0, (remainingMs + 999) / 1_000)
        return String(format: "%d:%02d", locale: Locale(identifier: "en_US_POSIX"), seconds / 60, seconds % 60)
    }

    /// Small capsule tag: an SF Symbol (shape, never colour alone) plus tabular text.
    private func tag(_ text: String, symbol: String) -> some View {
        HStack(spacing: 3) {
            Image(systemName: symbol).imageScale(.small).accessibilityHidden(true)
            Text(text).lineLimit(1)
        }
        .font(.caption.weight(.semibold).monospacedDigit())
        .foregroundStyle(theme.color(.contentPrimary))
        .padding(.horizontal, 7)
        .padding(.vertical, 3)
        .background(theme.color(.coreRecess), in: Capsule())
        .overlay { Capsule().strokeBorder(theme.color(.coreRimOrb), lineWidth: 1 / displayScale) }
        .fixedSize()
    }
}
