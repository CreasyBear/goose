import GooseAppState
import GooseBiohack
import SwiftUI
import WidgetKit
#if canImport(ActivityKit) && os(iOS) && !targetEnvironment(macCatalyst)
import ActivityKit
#endif

/// Draws the precomputed activity curve from its immutable snapshot.
struct GooseLiveActivityCurveView: View {
    @Environment(\.redactionReasons) private var redaction
    let curve: [UInt16]
    /// The palette slot of the compound's place, or nil while names are hidden: a colour would tell which one it is.
    let slot: Int?

    var body: some View {
        if !curve.isEmpty {
            GooseMeter(model: MeterSpec(mode: .spark,
                                       samples: curve.map { Double($0) / Double(UInt16.max) },
                                       signal: .contentPrimary, compoundSlot: redaction.contains(.privacy) ? nil : slot, spoken: ""))
        }
    }
}

private extension GooseDoseLiveActivityBuilder.Payload {
    init(_ attributes: GooseDoseActivityAttributes, _ state: GooseDoseActivityAttributes.ContentState, isStale: Bool) {
        let prefs = GooseDosePrefs.group
        guard let prefs, state.belongsTo(prefs) else {
            self = Self(attributes: .init(compoundId: "", colorSlot: nil, doseLabel: "Open Goose"),
                        state: .init(onBoardCurve: [], curveStart: .distantPast, curveEnd: .distantPast,
                                     peakCanonical: 0, unitSymbol: ""))
            return
        }
        let hidden = prefs.hideCompoundNames
        let outdated = state.dueCard != prefs.snapshot?.takeable?.card
        self = Self(attributes: attributes, state: state).presented(hidden: hidden, isStale: isStale || outdated)
    }

    /// Names are shown only when the owner opted in; the builder leaves `compoundId` empty otherwise.
    var unavailable: Bool { state.onBoardCurve.isEmpty }

    var named: Bool { !attributes.compoundId.isEmpty }

    var slot: Int? { named ? attributes.colorSlot.flatMap { $0 >= 0 ? $0 : nil } : nil }

    var tint: Color {
        let palette = GooseWidgetPalette.roles.compoundPalette
        guard let slot, !palette.isEmpty else { return GooseWidgetPalette.primary }
        return Color(goose: palette[slot % palette.count])
    }

    /// `curveStart...curveEnd`, never inverted (an inverted range would trap).
    var interval: ClosedRange<Date> { state.curveStart...max(state.curveStart, state.curveEnd) }

    /// "Peak 95 mg est." only when names are shown (the builder zeroes the peak otherwise).
    var peak: String? {
        guard named, state.peakCanonical > 0, let unit = DoseUnit(code: state.unitSymbol) else { return nil }
        return "Peak \(GooseFormatter.level(state.peakCanonical, unit: unit).text)"
    }

    /// The end of the curve is when the compound is cleared, so time can be counted down to it.
    var endsCleared: Bool { state.isCut != true }
}

#if canImport(ActivityKit) && os(iOS) && !targetEnvironment(macCatalyst)
/// The dose Live Activity (arch §4.4): the Lock Screen banner and the Dynamic Island, rendered in this extension, so it
/// ships on the free SideStore path with the one appex. Updated only by the app on a local change; it never polls.
struct GooseDoseLiveActivity: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: GooseDoseActivityAttributes.self) { context in
            doseActivityContent(.init(context.attributes, context.state, isStale: context.isStale), isStale: context.isStale)
                .widgetURL(WidgetSnapshot.dosesURL)
                .activityBackgroundTint(GooseWidgetPalette.void)
                .activitySystemActionForegroundColor(GooseWidgetPalette.primary)
        } dynamicIsland: { context in
            let model = GooseDoseLiveActivityBuilder.Payload(context.attributes, context.state, isStale: context.isStale)
            return DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    GooseDoseLabel(model: model).font(.caption).lineLimit(1)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    GooseDoseCountdown(model: model, isStale: context.isStale).font(.caption.monospacedDigit())
                }
                DynamicIslandExpandedRegion(.bottom) {
                    VStack(alignment: .leading, spacing: 6) {
                        GooseLiveActivityCurveView(curve: model.state.onBoardCurve, slot: model.slot).frame(height: 36)
                        GooseDoseWindowRow(model: model)
                    }
                }
            } compactLeading: {
                GooseLiveActivityCurveView(curve: model.state.onBoardCurve, slot: model.slot).frame(width: 28, height: 14)
            } compactTrailing: {
                Group {
                    if model.unavailable { Text("Goose") }
                    else if model.endsCleared { Text(timerInterval: model.interval, countsDown: true).monospacedDigit() }
                    else { Text("On board") }
                }
                .lineLimit(1)
                .minimumScaleFactor(0.7)
                .frame(maxWidth: 48)
                .foregroundStyle(GooseWidgetPalette.secondary)
            } minimal: {
                Group {
                    if model.unavailable { Image(systemName: "lock") }
                    else if model.endsCleared {
                        ProgressView(timerInterval: model.interval, countsDown: true) { EmptyView() } currentValueLabel: { EmptyView() }
                    } else {
                        ProgressView(value: 1)
                    }
                }
                .progressViewStyle(.circular)
                .tint(model.tint)
            }
            .keylineTint(model.tint)
            .widgetURL(WidgetSnapshot.dosesURL)
        }
    }
}

/// Lock Screen banner: label and countdown, the curve with a system-animated progress bar under it, then the next
/// window and Log.
@MainActor
private func doseActivityContent(_ model: GooseDoseLiveActivityBuilder.Payload, isStale: Bool) -> some View {
    GooseSurface(tier: .elevated, wash: .none, cornerMark: false) {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .firstTextBaseline) {
                GooseDoseLabel(model: model).font(.headline).lineLimit(1)
                Spacer(minLength: 8)
                GooseDoseCountdown(model: model, isStale: isStale).font(.caption.monospacedDigit())
            }
            GooseLiveActivityCurveView(curve: model.state.onBoardCurve, slot: model.slot).frame(height: 44)
            if !model.unavailable && model.endsCleared {
                ProgressView(timerInterval: model.interval, countsDown: false) {
                    EmptyView()
                } currentValueLabel: {
                    EmptyView()
                }
                .tint(model.tint)
            }
            GooseDoseWindowRow(model: model)
            if let notice = model.state.notice {
                Text(notice).font(.caption2).lineLimit(2).minimumScaleFactor(0.8).foregroundStyle(GooseWidgetPalette.amber)
            }
        }
        .padding(14)
    }
}

/// The dose label, marked privacy-sensitive when it carries a name so a locked device redacts it.
private struct GooseDoseLabel: View {
    let model: GooseDoseLiveActivityBuilder.Payload

    @Environment(\.redactionReasons) private var redaction

    var body: some View {
        let label = model.unavailable ? "Open Goose" : (redaction.contains(.privacy) || !model.named ? "Scheduled" : model.attributes.doseLabel)
        GooseNumeral(value: label, unit: nil, type: .dense(14), spoken: label)
            .foregroundStyle(GooseWidgetPalette.primary)
            .privacySensitive(model.named)
    }
}

/// Time left on the curve, counted down by the system; "Cleared" once the activity is past its stale date. A curve that was cut has no
/// such time.
private struct GooseDoseCountdown: View {
    let model: GooseDoseLiveActivityBuilder.Payload
    let isStale: Bool

    var body: some View {
        if model.unavailable {
            Image(systemName: "lock")
        } else if !model.endsCleared {
            Text("Still on board").foregroundStyle(GooseWidgetPalette.secondary)
        } else if isStale {
            Text("Cleared").foregroundStyle(GooseWidgetPalette.tertiary)
        } else {
            Text(timerInterval: model.interval, countsDown: true)
                .multilineTextAlignment(.trailing)
                .foregroundStyle(GooseWidgetPalette.secondary)
        }
    }
}

/// "Due 09:00" / "Next 21:00", the peak when names are shown, and Log while a dose is takeable (the honest floor).
private struct GooseDoseWindowRow: View {
    let model: GooseDoseLiveActivityBuilder.Payload
    @Environment(\.redactionReasons) private var redaction

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            if let start = model.state.nextWindowStart {
                (Text(model.state.scheduleId == nil ? "Next " : "Due ") + Text(GooseAccessibilityFormat.clock(start)))
                    .font(.caption)
                    .foregroundStyle(GooseWidgetPalette.secondary)
            }
            // The dose that Log stores. Where it is not shown there is no Log either.
            if !redaction.contains(.privacy), let due = model.state.dueLabel {
                Text(due).font(.caption).lineLimit(1).foregroundStyle(GooseWidgetPalette.primary).privacySensitive()
            } else if !redaction.contains(.privacy), let peak = model.peak {
                Text(peak).font(.caption2).foregroundStyle(GooseWidgetPalette.tertiary).privacySensitive()
            }
            Spacer(minLength: 0)
            if !redaction.contains(.privacy), model.named, model.state.dueLabel != nil, let token = model.state.scheduleId, let dayIso = model.state.dayIso, let card = model.state.dueCard {
                Button(intent: TakeDoseIntent(scheduleId: token, dayIso: dayIso, card: card)) { Text("Log") }
                    .buttonStyle(.plain)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(GooseWidgetPalette.primary)
                    // `doseLabel` names the last dose taken, whose curve this is, and never the due one that this logs.
                    .accessibilityLabel(model.state.dueLabel.map { "Log \($0)" } ?? "Log scheduled dose")
            }
        }
    }
}
#endif
