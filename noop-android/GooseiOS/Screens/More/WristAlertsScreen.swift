import GooseAppState
import GooseBiohack
import SwiftUI

/// Wrist alerts: the wake alarm on the strap, what else the strap buzzes for, and the reminders of the phone. The twin of
/// `SettingsWristAlerts.kt`.
///
/// The alarm is `GooseWristAlarm`'s, and the core decides what is sent. This page passes the taps on, says what the strap said, and asks
/// what the core wants to know before it sends anything. What the iPhone's app cannot do yet stands here with the reason.
struct WristAlertsScreen: View {
    /// What the alarm waits for. `strap` is the one that the page showed when it asked: a yes counts for no other.
    private struct Question: Equatable {
        enum About { case set, clear, strap }
        let about: About
        let strap: String
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strapNow: GooseStrapNow?
    @Environment(\.dismiss) private var dismiss

    @State private var question: Question?
    /// The way the switch went at the last tap, until the question of that tap has come up.
    @State private var justTurned: Bool?

    /// The Sleep planner's wake time, of whoever's data shows.
    @AppStorage("goose.sleepPlanner.wakeMinutes") private var plannedMinutes = 7 * 60

    private let reminders = GooseDoseReminders.shared
    private let alarm: GooseWristAlarm

    init(alarm: GooseWristAlarm = .shared) { self.alarm = alarm }

    var body: some View {
        // A word about an alarm whose time is over is old, so the page is drawn again with the clock.
        TimelineView(.periodic(from: .now, by: 15)) { _ in page(now: Int64(model.sessionNow().timeIntervalSince1970)) }
            .gooseQuestion(asked)
            .onAppear { reminders.refresh(model) }
            .onChange(of: waiting) { askAfterTap() }
            .onChange(of: justTurned) { askAfterTap() }
            // The planner stores the time and tells the alarm nothing yet. Without this the strap would keep the time from before.
            .onChange(of: plannedMinutes, initial: true) { takePlannedTime() }
            .accessibilityIdentifier("screen.wristAlerts")
    }

    // MARK: - What the page goes by

    private var status: GooseStrapStatus { strapNow?.shown(inSample: model.inSample) ?? .unlinked }

    private var zone: PkZone { .timeZone(model.sessionSnapshot().zone) }

    /// Why a row that needs the strap cannot be used.
    private var noStrap: String? {
        if model.inSample { return GooseInSample.note }
        return status.state == .nonePaired ? "Needs a strap" : nil
    }

    private var waiting: Question? {
        guard noStrap == nil, !alarm.strapInHand.isEmpty else { return nil }
        switch alarm.state {
        case .needsPermission: return Question(about: .set, strap: alarm.strapInHand)
        // A yes is still taken after a no.
        case .clearQuestion, .leftOnStrap: return Question(about: .clear, strap: alarm.strapInHand)
        case .forNoStrapYet: return Question(about: .strap, strap: alarm.strapInHand)
        default: return nil
        }
    }

    /// Only the tap that needs the answer brings the question up. The one about which strap never comes by itself.
    private func askAfterTap() {
        guard let justTurned, let waiting, waiting.about == (justTurned ? .set : .clear) else { return }
        self.justTurned = nil
        question = waiting
    }

    private func takePlannedTime() {
        guard !model.inSample else { return }
        reminders.refresh(model)
        guard plannedMinutes != alarm.wakeMinute else { return }
        alarm.setWake(minute: plannedMinutes, for: alarm.strapInHand)
    }

    // MARK: - The page

    private func page(now: Int64) -> some View {
        GooseSettingsPage(
            header: GooseHeader(title: "Wrist alerts", back: GooseAction(label: "Back") { dismiss() }),
            card: {
                if noStrap == nil, status.link != .connected {
                    GooseText("The strap is not connected. What you change here reaches it when it connects.", role: .body)
                }
            },
            sections: [wakeAlarm(now: now), buzzFor, onThisPhone]
        )
    }

    private func wakeAlarm(now: Int64) -> GooseSection {
        GooseSection("Wake alarm") {
            if let noStrap {
                GooseListRow(title: "Buzz at the wake time", kind: .notYet(noStrap))
            } else {
                GooseListRow(title: "Buzz at the wake time", detail: "Set on the strap, so it works without the phone",
                             kind: .toggle(isOn: alarm.isOn, change: { on in
                                 justTurned = on
                                 alarm.turn(on: on, for: alarm.strapInHand)
                             }))
                .accessibilityIdentifier("wrist.alarm")
            }
            GooseListRow(title: "Wake time", detail: "From Sleep planner",
                         kind: .link(GooseFormatter.time(minutesAfterMidnight: plannedMinutes))) { navigator?.open(.sleepPlanner) }
                .accessibilityIdentifier("wrist.wakeTime")
            if noStrap == nil { onTheStrap(now: now) }
        }
    }

    /// Never "On": it says what the strap said, and what it did not.
    private func onTheStrap(now: Int64) -> some View {
        let text = GooseFormatter.strapAlarm(alarm.said, now: now, zone: zone, today: model.today)
        let kind: GooseRowKind = waiting == nil ? .fact(text.value, tone: text.needsLook ? .middle : .none)
            : .link(text.word)
        return GooseListRow(title: "On the strap", detail: text.line, kind: kind) { question = waiting }
            .accessibilityIdentifier("wrist.onStrap")
    }

    private var buzzFor: GooseSection {
        GooseSection("Buzz for") {
            switchRow(.doseBuzz)
            switchRow(.calls)
            GooseListRow(title: "Messages and other apps", kind: .notYet("The iPhone shows no app what the others send"))
            switchRow(.lowBattery)
        }
    }

    private func switchRow(_ kind: GooseDoseReminders.Kind) -> some View {
        let row = reminders.row(kind, model: model)
        let control = row.unavailable.map { GooseRowKind.notYet($0) } ?? .toggle(isOn: row.isOn, change: { on in
            Task { await reminders.set(kind, on: on, model: model) }
        })
        return GooseListRow(title: row.title, detail: row.detail, kind: control, enabled: !reminders.asking)
            .accessibilityIdentifier("wrist." + kind.rawValue)
    }

    private var onThisPhone: GooseSection {
        GooseSection("On this phone") {
            switchRow(.dose)
            switchRow(.bedtime)
            switchRow(.inactivity)
        } note: {
            if let problem = reminders.problem, !model.inSample { GooseProblemLine(text: problem) }
        }
    }

    // MARK: - The questions

    private var asked: GooseSheetQuestion? {
        guard let question else { return nil }
        func answer(_ label: String, _ kind: GooseButtonKind, run: @escaping @MainActor () -> Void = {}) -> GooseSheetButton {
            GooseSheetButton(action: GooseAction(label: label) {
                self.question = nil
                run()
            }, kind: kind)
        }
        switch question.about {
        case .set:
            return GooseSheetQuestion(title: GooseWristAlarm.Permission.title, sentences: [GooseWristAlarm.Permission.message], buttons: [
                answer(GooseWristAlarm.Permission.allow, .destructive) { alarm.allow(for: question.strap) },
                answer(GooseWristAlarm.Permission.cancel, .main) { alarm.decline() },
            ])
        case .clear:
            return GooseSheetQuestion(title: GooseWristAlarm.ClearPermission.title, sentences: [GooseWristAlarm.ClearPermission.message], buttons: [
                answer(GooseWristAlarm.ClearPermission.clear, .destructive) { alarm.allow(for: question.strap) },
                answer(GooseWristAlarm.ClearPermission.leave, .main) { alarm.leave(for: question.strap) },
            ])
        case .strap:
            return GooseSheetQuestion(title: "Is your alarm for this strap?", sentences: [
                "The alarm is on, and Goose does not know which strap you set it for. So it goes to none. "
                    + "Say yes, and it goes to this strap and to no other.",
            ], buttons: [
                answer("Use this strap", .secondary) { alarm.turn(on: true, for: question.strap) },
                answer("Not now", .main),
            ])
        }
    }
}

extension GooseStrapAlarmText {
    /// For a row that opens something, which has no dot of its own.
    var word: String { needsLook ? "• \(value)" : value }
}

/// Phone reminders remain available without a paired device.
struct WristAlertsRow: View {
    let identifier: String
    var detail: String?

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strapNow: GooseStrapNow?

    var body: some View {
        if model.inSample {
            GooseListRow(title: "Wrist alerts", kind: .notYet(GooseInSample.note))
        } else if (strapNow?.status ?? .unlinked).state == .nonePaired {
            GooseListRow(title: "Wrist alerts", detail: "Reminders on this phone", kind: .link()) { navigator?.open(.wristAlerts) }
                .accessibilityIdentifier(identifier)
        } else {
            let text = GooseFormatter.strapAlarm(GooseWristAlarm.shared.said, now: Int64(model.sessionNow().timeIntervalSince1970),
                                                 zone: .timeZone(model.sessionSnapshot().zone), today: model.today)
            GooseListRow(title: "Wrist alerts", detail: detail, kind: .link(text.word)) { navigator?.open(.wristAlerts) }
                .accessibilityIdentifier(identifier)
        }
    }
}
