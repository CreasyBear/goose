import GooseAppState
import GooseBiohack
import SwiftUI

/// Where the Taken time of a draft stands.
enum GooseTakenState: Equatable {
    case now
    case unselected
    case gap
    case repeated
    case resolved(hour: Int, minute: Int)
    case stale

    var canSave: Bool {
        switch self {
        case .now, .resolved: true
        case .unselected, .gap, .repeated, .stale: false
        }
    }

    var short: String {
        switch self {
        case .now: "Now"
        case .unselected: "No time"
        case .gap: "Skipped"
        case .repeated: "Twice"
        case .resolved(let hour, let minute): GooseEntryTime.clock(hour, minute)
        case .stale: "Not saved"
        }
    }

    static func resolve(_ draft: GoosePastTimeDraft, day: PkLocalDate, zone: TimeZone, refusal: String?) -> GooseTakenState {
        if refusal != nil { return .stale }
        switch draft.status(day: day, zone: zone) {
        case .incomplete: return .unselected
        case .nonexistent: return .gap
        case .needsChoice: return .repeated
        case .ready(let instant): return .resolved(hour: instant.hour, minute: instant.minute)
        }
    }
}

/// The 48 pt Taken row of a capture slab.
struct GooseTakenRow: View {
    let state: GooseTakenState
    var isOpen: Bool?
    var action: (() -> Void)?

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let label = HStack(alignment: .center, spacing: GooseSpacing.s8) {
            Text("Taken").gooseType(.labelMedium, color: .contentPrimary)
            Spacer(minLength: GooseSpacing.s8)
            Text(state.short)
                .gooseType(.tabularSmall, color: state.canSave ? .contentPrimary : .signalWarning)
                .lineLimit(1)
            if let isOpen {
                Image(systemName: "chevron.forward")
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(theme.color(.contentTertiary))
                    .rotationEffect(.degrees(isOpen ? 90 : 0))
                    .accessibilityHidden(true)
            }
        }
        .padding(.horizontal, GooseSpacing.s16)
        .frame(maxWidth: .infinity, minHeight: GooseCaptureMetrics.takenRowHeight, alignment: .leading)
        .contentShape(Rectangle())
        if let isOpen, let action {
            Button(action: action) { label }
                .buttonStyle(.plain)
                .accessibilityLabel("Taken, \(state.short)")
                .accessibilityValue(isOpen ? "Open" : "Closed")
                .accessibilityIdentifier("capture.takenRow")
        } else {
            label
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Taken, \(state.short)")
                .accessibilityIdentifier("capture.takenRow")
        }
    }
}

/// A past day's time pick under the Taken row: day in full words, hour/minute wheels (no default), and confirmation line.
struct GoosePastTakenBlock: View {
    let day: PkLocalDate
    let zone: TimeZone
    @Binding var draft: GoosePastTimeDraft
    let state: GooseTakenState
    let frozen: Bool
    var hourFocus: FocusState<Bool>.Binding? = nil
    var minuteFocus: FocusState<Bool>.Binding? = nil
    var onConfirm: (() -> Void)? = nil

    var body: some View {
        let words = GooseFormat.fullDay(day)
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            Text(words)
                .gooseType(.labelMedium, color: .contentPrimary)
                .accessibilityLabel("Logging on \(words), a past day")
                .accessibilityIdentifier("entry.day")
            GooseCaptureTimeRows(day: day, zone: zone, draft: $draft,
                                 hourFocus: hourFocus, minuteFocus: minuteFocus, onConfirm: onConfirm)
            Text(GooseEntryTime.confirmation(draft, day: day, zone: zone, frozen: frozen))
                .gooseType(.label, color: state.canSave ? .contentPrimary : .contentSecondary)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier("entry.confirm")
        }
        .padding(.horizontal, GooseSpacing.s16)
        .padding(.bottom, GooseSpacing.s12)
    }
}

/// The capture sheet's wheels and the two explicit choices for a repeated wall time.
struct GooseCaptureTimeRows: View {
    let day: PkLocalDate
    let zone: TimeZone
    @Binding var draft: GoosePastTimeDraft
    var hourFocus: FocusState<Bool>.Binding? = nil
    var minuteFocus: FocusState<Bool>.Binding? = nil
    var onConfirm: (() -> Void)? = nil
    @Environment(\.isEnabled) private var enabled

    private var clockModel: ScaleSpec {
        let offset = (draft.hour ?? 0) * 60 + (draft.minute ?? 0)
        let context = "\(day)|\(offset)|\(zone.identifier)"
        let choices = repeated.enumerated().map { index, instant in
            ScaleSpec.Choice(id: String(instant.epochSec),
                             label: "\(index == 0 ? "First" : "Second") \(GooseEntryTime.offsetLabel(instant.offsetSec))",
                             utcMs: instant.epochSec * 1_000, context: context)
        }
        let resolution: ScaleSpec.Clock.Resolution
        if !choices.isEmpty { resolution = .chooseOffset }
        else if let instant = draft.instant(day: day, zone: zone) { resolution = .unique(instant.epochSec * 1_000) }
        else { resolution = .unavailable }
        let explicitlySet = draft.hour != nil && draft.minute != nil
        return ScaleSpec(mode: .radialDial, min: 0, max: 1439, value: Int64(offset), step: 1,
                         choices: choices, enabled: enabled, action: CoreAction("entry.time", "Time"),
                         clock: .init(context: context, resolution: resolution,
                                      selectedId: draft.repeatedChoice.map(String.init)),
                         cyclic: true, sessionId: context, format: { value in
            guard explicitlySet || value != offset else { return "––:––" }
            return GooseFormatter.time(minutesAfterMidnight: Int(value))
        })
    }

    var body: some View {
        GooseTimeFields(hour: $draft.hour, minute: $draft.minute, hourFocus: hourFocus, minuteFocus: minuteFocus)
            .onChange(of: draft.hour) { draft.repeatedChoice = nil }
            .onChange(of: draft.minute) { draft.repeatedChoice = nil }
        GooseScale(model: clockModel) { event in
            switch event.operation {
            case .adjust(let next):
                draft.hour = Int(next / 60)
                draft.minute = Int(next % 60)
                draft.repeatedChoice = nil
            case .select(let offset):
                draft.repeatedChoice = Int64(offset)
            case .commit:
                onConfirm?()
            case .dismiss:
                draft = GoosePastTimeDraft()
            default: break
            }
        }
    }

    private var repeated: [GoosePastInstant] {
        guard let hour = draft.hour, let minute = draft.minute,
              case .repeated(let instants) = GooseEntryTime.resolve(day: day, hour: hour, minute: minute, zone: zone)
        else { return [] }
        return instants
    }
}
