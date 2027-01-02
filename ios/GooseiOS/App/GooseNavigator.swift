import GooseAppState
import Observation
import SwiftUI

/// The shell's one history: the lit dock door, the pages pushed over it, Journal's sticky segment, and the shell's one
/// modal (the capture sheet or the date bar's calendar). Pushed pages hide the dock, so the history never spans two doors. A root has no back and
/// no back-to-Today chrome: a door changes only through `select`, from the dock or from a control that names its
/// destination (the strap pill opens More, Today's 21d and 90d open Trends).
@Observable @MainActor
final class GooseNavigator {
    private(set) var tab: RootTabView.Tab = .today
    /// Per-door pushed stacks (`[Tab: NavigationPath]`), retained across tab switches.
    private var paths: [RootTabView.Tab: NavigationPath] = [:]
    /// The pages pushed over `tab`'s root, oldest first.
    var path: NavigationPath {
        get { paths[tab] ?? NavigationPath() }
        set { paths[tab] = newValue }
    }
    /// Journal's page. It changes only by `selectJournal` or `openJournal`, never by a tab change, a push or a sheet.
    private(set) var journalSegment = GooseJournalSegment.doses
    /// The one sheet the shell has up, or nil. The shell presents it from this value alone, so a button, a pick and an
    /// interactive swipe all dismiss by clearing it, and the capture bar is gone for exactly as long as it is set.
    var modal: GooseShellModal?
    /// The window a scale control last asked Trends for, kept for Trends & Regime Shift to stay synchronized.
    private(set) var trendsWindow: GooseTrendWindow?
    /// Synced Phase Lock trigger between Trends and Aligned Nights detail.
    var phaseLockTrigger: PhaseLockTrigger = .sleepOnset
    /// Active 36h Timeline cutoff context when `modal == .timelineCutoff`.
    var timelineCutoff: (timeline: GooseTimelineModel, cutoff: GooseBedtimeCutoff)?
    /// Active R-R transport context when `modal == .rrTransport`.
    var rrTransport: GooseRRTransportContext?
    /// App-level interactive compound/span focus shared across Doors 1–4.
    private(set) var focus: GooseFocusState = .none
    /// Optional notification hook fired when switching away from Journal to another door. The shell keeps Journal's
    /// selected biological date and sticky segment intact across tab switches (`M:323`).
    @ObservationIgnored var onJournalLeft: (() -> Void)?

    var chrome: GooseShellChrome { .resolve(tab: tab, depth: path.count, modal: modal != nil) }

    /// A dock tap. Switching to another door retains both doors' stacks and focus; re-tapping the already active door
    /// pops it to root and clears interactive focus.
    func select(_ next: RootTabView.Tab) {
        let previous = tab
        if previous == next {
            paths[next] = NavigationPath()
            clearFocus()
        } else {
            tab = next
        }
        if previous == .journal, next != .journal { onJournalLeft?() }
    }

    /// Toggles focus on `id` (canonicalized via `GooseCompoundPalette.key`) while keeping `focusedSpan` unchanged.
    func focusCompound(_ id: String?, from door: RootTabView.Tab) {
        guard let id else {
            focus.focusedCompoundId = nil
            return
        }
        let canonical = GooseCompoundPalette.key(id)
        if focus.focusedCompoundId == canonical {
            focus.focusedCompoundId = nil
        } else {
            focus.focusedCompoundId = canonical
            focus.focusedSourceDoor = door
        }
    }

    /// Sets or clears `focusedSpan` from `door` while keeping `focusedCompoundId` intact.
    func focusSpan(_ span: ClosedRange<Int64>?, from door: RootTabView.Tab) {
        focus.focusedSpan = span
        if span != nil { focus.focusedSourceDoor = door }
    }

    /// Focuses an overlap's primary compound and epoch span together; tapping the same span again toggles both off.
    func focusOverlap(compoundId: String?, span: ClosedRange<Int64>, from door: RootTabView.Tab) {
        if focus.focusedSpan == span {
            clearFocus()
            return
        }
        focus.focusedCompoundId = compoundId.map(GooseCompoundPalette.key)
        focus.focusedSpan = span
        focus.focusedSourceDoor = door
    }

    /// Clears all interactive focus (dock re-tap, mode switch, or missing compound reconciliation).
    func clearFocus() {
        focus = .none
    }

    /// Clears only `focusedSpan` on day changes while keeping `focusedCompoundId`.
    func clearSpan() {
        focus.focusedSpan = nil
    }

    /// Reconciles active focus when `bundleSerial` changes; clears focus if the focused compound is no longer present.
    func reconcileFocus(availableCompounds: Set<String>) {
        guard let focused = focus.focusedCompoundId else { return }
        let canonical = Set(availableCompounds.map(GooseCompoundPalette.key))
        if !canonical.contains(GooseCompoundPalette.key(focused)) {
            clearFocus()
        }
    }

    /// The Doses | Food switch: the segment alone. The door, the pushed pages and Journal's day stay as they are.
    func selectJournal(_ segment: GooseJournalSegment) { journalSegment = segment }

    /// Journal on one segment's root, for a link that names a page (a widget, a shortcut).
    func openJournal(_ segment: GooseJournalSegment) {
        paths[.journal] = NavigationPath()
        journalSegment = segment
        if tab != .journal { select(.journal) }
    }

    /// Trends on its root with the window a scale control named.
    func openTrends(window: GooseTrendWindow) {
        modal = nil
        trendsWindow = window
        paths[.trends] = NavigationPath()
        if tab != .trends { select(.trends) }
    }

    /// Updates the Trends window without resetting the active navigation stack.
    func setTrendsWindow(_ window: GooseTrendWindow) {
        trendsWindow = window
    }

    /// Pushes `route` over the lit door.
    func open(_ route: GooseRoute) {
        var current = paths[tab] ?? NavigationPath()
        current.append(route)
        paths[tab] = current
    }

    /// The navigation path for `stackTab`'s stack: each door keeps its own stack; only the active door accepts writes.
    func path(for stackTab: RootTabView.Tab) -> Binding<NavigationPath> {
        Binding(get: { self.paths[stackTab] ?? NavigationPath() },
                set: { if stackTab == self.tab { self.paths[stackTab] = $0 } })
    }
}
