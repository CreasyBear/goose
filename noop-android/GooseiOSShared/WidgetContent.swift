import AppIntents
import GooseAppState
import GooseBiohack
import SwiftUI
import WidgetKit

/// Shared by the extension and the host's previews. Only the visible value is
/// retained. VoiceOver and the buttons get the same privacy decision as the text.
struct WidgetContent {
    enum Family { case small, medium, lockRect, lockCirc, gallery, compact }
    enum Rendering {
        case fullColor, accented, vibrant, host

        /// Only a full-colour Home Screen widget with its own background draws on surfaceVoid.
        func ink(_ role: GooseColorRole) -> Color {
            self == .fullColor ? Color(goose: GooseColorRoles.dark[role]) : .primary
        }
    }

    struct Snapshot {
        let title: String
        let value: String
        var unit: String?
        let spoken: String
        let signal: GooseColorRole
        var meter: MeterSpec?
        var containsCompounds = false
        var approvedIntentIds: Set<String> = []
        var stale = false
    }

    let family: Family
    let rendering: Rendering
    let numeralStyle: GooseNumeralStyle
    let visible: Snapshot?
    let intentIds: [String]
    let unavailableLabel: String

    init(family: Family, snapshot: Snapshot?, rendering: Rendering, locked: Bool, hideCompounds: Bool,
         numeralStyle: GooseNumeralStyle, intentIds: [String], unavailableLabel: String = "No data") {
        self.family = family
        self.rendering = rendering
        self.numeralStyle = numeralStyle
        let hidden = locked || (hideCompounds && snapshot?.containsCompounds == true)
        self.unavailableLabel = hidden ? "Private" : unavailableLabel
        visible = hidden || family == .gallery ? nil : snapshot
        let approved = visible?.stale == false ? visible?.approvedIntentIds ?? [] : []
        var seen = Set<String>()
        self.intentIds = intentIds.filter { approved.contains($0) && seen.insert($0).inserted }
    }
}

struct WidgetHeadline: View {
    let model: WidgetContent

    var body: some View {
        Group {
            if let data = model.visible {
                let circular = model.family == .lockCirc
                let compact = circular || model.family == .compact || model.family == .lockRect
                VStack(alignment: circular ? .center : .leading, spacing: 2) {
                    if !compact {
                        GooseNumeral(value: data.title, unit: nil, type: .dense(12), spoken: data.title,
                                     numericColor: model.rendering.ink(.contentSecondary))
                    }
                    ZStack {
                        if circular, let meter = data.meter {
                            GooseMeter(model: meter)
                        }
                        HStack(alignment: .lastTextBaseline, spacing: 5) {
                            GooseNumeral(value: data.value, unit: nil, type: .focal(compact ? 21 : 26),
                                         spoken: data.spoken, numericColor: model.rendering.ink(data.signal))
                            // GooseNumeral's built-in unit uses the dark palette even on a host surface.
                            if let unit = data.unit {
                                Text(unit).font(GooseFonts.font(GooseNumberRole.unitType))
                                    .dynamicTypeSize(...GooseFonts.maxDynamicTypeSize)
                                    .foregroundStyle(model.rendering.ink(GooseNumberRole.unitColor))
                                    .fixedSize()
                            }
                        }
                        .widgetAccentable(model.rendering == .accented)
                    }
                    if !compact, let meter = data.meter { GooseMeter(model: meter).frame(height: 13) }
                    if data.stale { Text("Last update").font(.caption2) }
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(data.stale ? "\(data.spoken). Last update" : data.spoken)
            } else {
                Text(model.unavailableLabel).font(.caption.weight(.medium)).lineLimit(3)
            }
        }
        .foregroundStyle(model.rendering.ink(.contentPrimary))
        .environment(\.gooseNumeralStyle, model.numeralStyle)
    }
}

/// Native family constraints determine which already-admitted offers fit.
struct DoseWidgetContent: View {
    let snapshot: GooseDoseWidgetSnapshot?
    let family: WidgetFamily
    let unavailableLabel: String
    let showsBackground: Bool
    @Environment(\.widgetRenderingMode) private var mode
    @Environment(\.redactionReasons) private var redaction

    private var rendering: WidgetContent.Rendering {
        switch mode {
        case .accented: .accented
        case .vibrant: .vibrant
        case .fullColor where showsBackground && (family == .systemSmall || family == .systemMedium): .fullColor
        default: .host
        }
    }

    private var size: WidgetContent.Family {
        switch family {
        case .systemMedium: .medium
        case .accessoryRectangular: .lockRect
        case .accessoryCircular: .lockCirc
        default: .small
        }
    }

    var body: some View {
        if let snapshot, !redaction.contains(.placeholder) {
            doseWidgetContent(snapshot, family: family)
        } else {
            Text(unavailableLabel).font(.caption).minimumScaleFactor(0.75)
                .foregroundStyle(rendering.ink(.contentPrimary))
        }
    }

    @ViewBuilder
    private func doseWidgetContent(_ state: GooseDoseWidgetSnapshot, family: WidgetFamily) -> some View {
        let count = state.dueNow.count
        let circular = size == .lockCirc
        let locked = redaction.contains(.privacy) && state.shut == nil
        let hidden = state.hideCompoundNames
        let headline = circular ? String(count) : state.headline
        let available: [String?] = [state.takeable?.card == nil ? nil : "take",
                                    state.snoozable?.slot == nil ? nil : "snooze",
                                    state.undo == nil ? nil : "undo"]
        let data = WidgetContent.Snapshot(title: "Doses", value: headline, unit: circular ? "due" : nil,
            spoken: circular ? "\(count) doses due" : headline, signal: .signalAmber,
            containsCompounds: !hidden && !circular && state.shut == nil, approvedIntentIds: Set(available.compactMap { $0 }),
            stale: state.isHeld == true && !circular)
        let model = WidgetContent(family: size, snapshot: data, rendering: rendering,
            locked: locked && !circular, hideCompounds: hidden, numeralStyle: .tabular,
            intentIds: circular ? [] : family == .systemMedium ? ["take", "snooze", "undo"] : ["take", "undo"])
        if circular {
            if let shut = state.shut {
                Image(systemName: "exclamationmark.circle").accessibilityLabel(shut.message)
            } else {
                WidgetHeadline(model: model)
            }
        } else {
            VStack(alignment: .leading, spacing: size == .lockRect ? 1 : 4) {
                WidgetHeadline(model: model).privacySensitive(data.containsCompounds)
                if !locked, let line = state.when(zone: .timeZone(.autoupdatingCurrent), locked: locked) {
                    Text(line).font(.caption.monospacedDigit()).lineLimit(size == .lockRect ? 1 : 2)
                        .foregroundStyle(rendering.ink(state.snoozable?.overdue == true ? .signalAmber : .contentSecondary))
                        .privacySensitive(!hidden)
                }
                if let notice = state.notice?.notice {
                    Text(notice.text).font(.caption2).lineLimit(size == .lockRect ? 1 : 3)
                        .foregroundStyle(rendering.ink(.signalAmber))
                } else if !locked, family == .systemMedium, let next = state.next, !state.due.isEmpty {
                    (Text(hidden ? "Next " : "Next \(next.name) ") + Text(Date(timeIntervalSince1970: TimeInterval(next.atSec)), style: .time))
                        .font(.caption.monospacedDigit()).lineLimit(1)
                        .foregroundStyle(rendering.ink(.contentPrimary)).privacySensitive(!hidden)
                }
                if !model.intentIds.isEmpty {
                    HStack(spacing: 10) {
                        if model.intentIds.contains("take"), let take = state.takeable, let card = take.card {
                            Button(intent: TakeDoseIntent(scheduleId: take.scheduleId, dayIso: state.dayIso, card: card)) {
                                Text("Take")
                            }.accessibilityLabel("Take \(take.name)")
                        }
                        if model.intentIds.contains("snooze"), let slot = state.snoozable?.slot {
                            Button(intent: SnoozeDoseIntent(slot: slot)) { Text("Snooze") }
                        }
                        if model.intentIds.contains("undo"), let payload = state.undoPayload, let label = state.undoLabel {
                            Button(intent: UndoDoseIntent(receiptPayload: payload)) { Text("Undo") }
                                .accessibilityLabel(hidden ? "Undo scheduled dose" : "Undo · \(label)")
                        }
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                    .font(.caption.weight(.medium))
                    .layoutPriority(1)
                }
            }
            .minimumScaleFactor(0.78)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        }
    }
}
