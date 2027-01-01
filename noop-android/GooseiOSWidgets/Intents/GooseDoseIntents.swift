import AppIntents
import GooseBiohack
import WidgetKit

// The dose widget's buttons, run in the widget process (`openAppWhenRun = false`, no Intents extension: arch §4.6 keeps
// one appex). Each one hands its work to `GooseWidgetActionRunner` (an actor: SQLite never opens on the main actor or in
// a view), which commits the action, reconciles `UNUserNotificationCenter` directly through `GooseNotificationReconciler`
// (including when the host app is terminated), republishes the widget snapshot with any wearer-facing reminder status,
// and posts `GooseDarwinSync` so a running app reloads within a second.

struct TakeDoseIntent: AppIntent {
    static let title: LocalizedStringResource = "Take scheduled dose"
    static let openAppWhenRun = false
    static let isDiscoverable = false

    @Parameter(title: "Schedule") var scheduleId: String
    @Parameter(title: "Day") var dayIso: String
    /// The dose the button's card stood for, so that the dose stored is that one or none (`WidgetProjection.takeCard`).
    @Parameter(title: "Dose") var card: String?

    init() {}

    init(scheduleId: String, dayIso: String, card: String?) {
        self.scheduleId = scheduleId
        self.dayIso = dayIso
        self.card = card
    }

    func execute(using runner: GooseWidgetActionRunner) async -> (result: IntakeCommitResult?, notice: GooseTakeNotice?) {
        let result = await runner.take(scheduleId: scheduleId, dayIso: dayIso, card: card)
        let notice = await runner.notice
        return (result, notice)
    }

    func perform() async throws -> some IntentResult {
        let runner = GooseWidgetActionRunner.appGroup()
        let outcome = await execute(using: runner)
        WidgetCenter.shared.reloadTimelines(ofKind: GooseDosePrefs.widgetKind)
        #if os(iOS) && !targetEnvironment(macCatalyst)
        if let card {
            if !GooseDosePrefs.mayShowNames {
                await GooseDoseActivityAttributes.removeNamedActivities()
            } else if case .committed? = outcome.result {
                await GooseDoseActivityAttributes.retireLog(on: card)
            } else if let notice = outcome.notice {
                await GooseDoseActivityAttributes.say(notice, on: card)
            }
        }
        #endif
        return .result()
    }
}

struct SnoozeDoseIntent: AppIntent {
    static let title: LocalizedStringResource = "Snooze scheduled dose"
    static let openAppWhenRun = false
    static let isDiscoverable = false

    /// The one dose that the widget showed (`GooseDoseWidgetSnapshot.Dose.slot`), so that a button of yesterday puts off nothing of today.
    @Parameter(title: "Dose") var slot: String?

    init() {}

    init(slot: String?) { self.slot = slot }

    func execute(using runner: GooseWidgetActionRunner) async -> (snoozed: Bool, notice: GooseTakeNotice?) {
        let snoozed = await runner.snooze(slot: slot)
        let notice = await runner.notice
        return (snoozed, notice)
    }

    func perform() async throws -> some IntentResult {
        _ = await execute(using: GooseWidgetActionRunner.appGroup())
        WidgetCenter.shared.reloadTimelines(ofKind: GooseDosePrefs.widgetKind)
        return .result()
    }
}

struct UndoDoseIntent: AppIntent {
    static let title: LocalizedStringResource = "Undo dose"
    static let openAppWhenRun = false
    static let isDiscoverable = false

    /// The scoped, redacted receipt. Installed timelines can still carry old receipt JSON.
    @Parameter(title: "Receipt") var receiptPayload: String

    init() {}

    init(receiptPayload: String) { self.receiptPayload = receiptPayload }

    func execute(using runner: GooseWidgetActionRunner) async -> (answer: UndoAnswer?, notice: GooseTakeNotice?) {
        let answer = await runner.undo(receiptPayload: receiptPayload)
        let notice = await runner.notice
        return (answer, notice)
    }

    func perform() async throws -> some IntentResult {
        _ = await execute(using: GooseWidgetActionRunner.appGroup())
        WidgetCenter.shared.reloadTimelines(ofKind: GooseDosePrefs.widgetKind)
        return .result()
    }
}
