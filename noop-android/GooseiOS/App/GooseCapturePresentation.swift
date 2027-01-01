import GooseAppState
import GooseBiohack
import SwiftUI
import struct StrandCore.GooseClock

/// One capture sheet the bar opens: where and when it logs, and which side (`Dose | Meal`) it starts on.
struct GooseCaptureRequest: Identifiable, Equatable {
    let target: GooseEntryTarget
    let mode: GooseCaptureMode
    var recipeId: String? = nil
    /// The missed scheduled dose the sheet opens filled in with; saving it marks that slot taken.
    var missed: GooseMissedSlot? = nil
    /// An entry the app was closed on, brought back as it was left.
    var held: QuickLogDraft? = nil
    var id: String { "\(target.id)|\(mode.rawValue)|\(recipeId ?? "")|\(missed?.slot.slotKey ?? "")" }
}

/// What the capture bar says and opens for the page under it: the day it logs on, in the date bar's own words, and the
/// request for that day. Nil where no capture is offered (Trends, More).
struct GooseCaptureContext: Equatable {
    static let presentBadge = "Today"

    /// `Today`, or the past day as the date bar names it (`Yesterday · Nov 19`, `Tue, Nov 17`).
    let badge: String
    /// The same day in as few characters as name it (`Nov 19`), for when the bar is short of room.
    let shortBadge: String
    /// The past day in full for VoiceOver; nil on the present.
    let spokenDay: String?
    /// Nil while that day's read is in flight: the bar shows, and waits.
    let request: GooseCaptureRequest?

    @MainActor
    static func resolve(tab: RootTabView.Tab, segment: GooseJournalSegment, model: GooseAppModel) -> GooseCaptureContext? {
        switch tab {
        case .today:
            // Today's own rule: the present target only while the logical today is selected and its bundle is current.
            let present = model.selectedDay == model.today && model.presentBundle != nil
            return make(day: model.selectedDay, today: model.today, present: present, bundle: model.selectedBundle, mode: .dose)
        case .journal:
            return make(day: model.pageDay, today: model.today, present: !model.showsPastDay, bundle: model.pageBundle,
                        mode: segment == .food ? .meal : .dose)
        case .trends, .more:
            return nil
        }
    }

    private static func make(day: PkLocalDate, today: PkLocalDate, present: Bool, bundle: GooseSnapshotBundle?,
                             mode: GooseCaptureMode) -> GooseCaptureContext {
        let target = bundle.flatMap { present ? GooseEntryTarget.present($0.mode) : GooseEntryTarget.past($0) }
        return GooseCaptureContext(badge: day == today ? presentBadge : GooseFormat.editorialDate(day, today: today),
                                   shortBadge: day == today ? presentBadge : GooseFormat.monthDay(day),
                                   spokenDay: day == today ? nil : GooseFormat.fullDay(day),
                                   request: target.map { GooseCaptureRequest(target: $0, mode: mode) })
    }
}

/// The sheet the bar opens: the dose and meal captures behind their own `Dose | Meal` switch, starting on the side the
/// page under the bar is about.
struct GooseCaptureSheet: View {
    @Environment(GooseAppModel.self) private var model
    let request: GooseCaptureRequest
    @Environment(\.scenePhase) private var scenePhase
    @State private var mode: GooseCaptureMode
    /// The dose entry as this sheet opened it. One that was brought back counts as typed, so closing it asks.
    @State private var opened: QuickLogDraft
    /// The dose entry lives here, above the switch, so going to Food and back keeps it (DOSES-047).
    @State private var dose: QuickLogDraft
    /// Where it is held while the app is away: with the stores that showed when the sheet opened, whatever shows when it closes.
    @State private var held: URL?
    /// This sheet wrote that file. One it did not write is an entry that nobody was offered yet, and it stays.
    @State private var hasHeld = false
    /// The phone could not write it.
    @State private var isNotHeld = false
    /// Session-owned meal and activity drafts kept above the `Dose | Food | Activity` switch.
    @State private var meal: FoodCaptureSessionDraft
    @State private var activity: ActivityCaptureEntry

    init(request: GooseCaptureRequest, now: Date = GooseClock.live().commitInstant()) {
        self.request = request
        _mode = State(initialValue: request.mode)
        let fresh = QuickLogDraft(target: request.target, now: now, missed: request.missed)
        _opened = State(initialValue: fresh)
        _dose = State(initialValue: request.held ?? fresh)
        _meal = State(initialValue: FoodCaptureSessionDraft(target: request.target))
        _activity = State(initialValue: ActivityCaptureEntry(target: request.target))
        _held = State(initialValue: QuickLogHeldDraft.fileURL)
    }

    var body: some View {
        side
            .onChange(of: scenePhase) { _, phase in
                guard phase == .background else { return }
                isNotHeld = !QuickLogHeldDraft.keep(dose, target: request.target, now: model.sessionNow(), at: held)
                hasHeld = hasHeld || !isNotHeld
            }
            .onDisappear { if hasHeld { QuickLogHeldDraft.discard(at: held) } }
    }

    @ViewBuilder private var side: some View {
        switch mode {
        case .dose: QuickLogSheet(target: request.target, captureMode: $mode, entry: $dose, opened: opened, initialRecipeId: request.recipeId,
                                    isNotHeld: isNotHeld)
        case .meal: FoodCaptureSheetHost(target: request.target, captureMode: $mode, draft: $meal)
        case .activity: ActivityQuickCaptureSheet(target: request.target, captureMode: $mode, entry: $activity)
        }
    }
}
