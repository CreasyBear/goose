import GooseAppState
import SwiftUI

/// App-level interactive focus shared across Doors 1–4 (`phase1-2-system-contract.md` §2.3.3).
/// Not persisted across relaunches and never mutates snapshot data; sets `focusedSeriesId` / `focusedSpan` on specs.
struct GooseFocusState: Equatable, Sendable {
    /// Canonical compound identifier via `GooseCompoundPalette.key`.
    var focusedCompoundId: String?
    /// Inclusive UTC epoch-second range (set when tapping an overlap window).
    var focusedSpan: ClosedRange<Int64>?
    /// The door that last set focus.
    var focusedSourceDoor: RootTabView.Tab?

    static let none = GooseFocusState()
}

extension GooseSnapshotBundle {
    /// Canonical compound keys present across Today, Doses, and Trends in this bundle.
    var availableCompoundKeys: Set<String> {
        let raw = today.channels.map(\.compoundId)
            + today.doseMarks.map(\.compoundId)
            + today.dueGroups.flatMap(\.items).map(\.compoundId)
            + substances.onBoard.map(\.compoundId)
            + substances.rivers.map(\.compoundId)
            + pkOverlay.lanes.map(\.compoundId)
            + trends.overlays.map(\.compoundId)
            + alignedNights.map(\.compoundId)
            + inputs.today.doses.map(\.compoundId)
            + inputs.trends.doses.map(\.compoundId)
        return Set(raw.map(GooseCompoundPalette.key))
    }
}

private struct GooseFocusLifecycleModifier: ViewModifier {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?

    func body(content: Content) -> some View {
        content
            .onChange(of: model.selectedDay) { _, _ in
                navigator?.clearSpan()
            }
            .onChange(of: model.mode) { _, _ in
                navigator?.clearFocus()
            }
            .onChange(of: model.bundleSerial) { _, _ in
                if let bundle = model.selectedBundle {
                    navigator?.reconcileFocus(availableCompounds: bundle.availableCompoundKeys)
                }
            }
    }
}

extension View {
    /// Synchronizes `GooseNavigator.focus` with day, data-mode, and bundle changes per §2.3.3.
    func gooseFocusLifecycle() -> some View {
        modifier(GooseFocusLifecycleModifier())
    }
}
