import GooseAppState
import GooseBiohack
import StrandCore
import SwiftUI
import WhoopStore

/// Every session there is, the newest first, by month. The twin of `PreviousHistoryScreen.kt`.
///
/// The list stands as soon as it is read. The energy of each session is the core's and follows, so that a long history does not
/// wait for it.
struct SessionsScreen: View {
    let route: SessionsRoute

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var rows = RecoveryRead<[WorkoutRow]>.loading
    @State private var energies = RecoveryRead<[GooseSession]>.loading
    @State private var tries = 0

    private var zone: PkZone { .timeZone(model.presentBundle?.timeZone ?? model.sessionSnapshot().zone) }

    var body: some View {
        // Until its energy is read a session is there without one.
        let sessions = energies.answer ?? (rows.answer ?? []).map { GooseSession(row: $0, energy: nil) }
        let zone = self.zone
        let months = Dictionary(grouping: sessions) { session -> Int in
            let day = DoseDueSlots.logicalDay(nowSec: session.start, zone: zone).components
            return day.year * 12 + day.month - 1
        }
        let order = months.keys.sorted(by: >)
        GooseLibraryPage(
            header: GooseHeader(title: "All sessions", back: GooseAction(label: "Back") { dismiss() },
                                trailing: .action(GooseAction(label: "Add session", enabled: rows.answer != nil) { addSession() }, icon: .plus)),
            card: {
                if rows.hasFailed {
                    GooseCard(title: "The sessions did not load", lines: ["Goose could not read them from the phone. They are still there."],
                              buttons: [GooseSheetButton(action: GooseAction(label: "Try again") {
                                  rows = .loading
                                  tries += 1
                              }, kind: .main)])
                } else if rows.answer == nil {
                    GoosePlaceholder(width: 104)
                }
            },
            groups: order.map { month in
                GooseLibraryGroup(GooseFormatter.month(year: month / 12, month: month % 12 + 1), count: months[month]?.count, items: months[month] ?? []) {
                    if month == order.last { note(sessions) }
                }
            },
            row: { session in
                GooseListRow(title: session.name,
                             detail: GooseFormatter.session(start: session.start, minutes: session.minutes, energy: session.energy?.readout, zone: zone,
                                                            today: model.today),
                             kind: .value(session.strain)) { navigator?.path.append(WorkoutRoute(session, strainLevel: route.strainLevel, isFromList: true)) }
            },
            empty: {
                if rows.answer?.isEmpty == true {
                    GooseEmptyState(title: "No sessions yet", sentence: "One you start, add or import shows here.")
                }
            },
            related: (sessions.isEmpty ? [] : [together(sessions)]) + [related]
        )
        .task(id: "\(model.mode.rawValue)|\(model.bundleSerial)|\(tries)") { await load() }
        .accessibilityIdentifier("screen.previousSessions")
    }

    private func load() async {
        guard !model.isFixtureLaunch else {
            rows = .done([])
            energies = .done([])
            return
        }
        let sample = model.sessionSnapshot(), zone = PkZone.timeZone(sample.zone)
        do {
            let read = try await model.readStrapStore { try await GooseSession.rows(since: 0, reader: GooseLiveInputs.reader($0), now: sample.instant, zone: zone) }
            if Task.isCancelled { return }
            rows = .done(read)
        } catch {
            if !Task.isCancelled { rows = .notLoaded }
            return
        }
        do {
            let read = try await model.readStrapStore { try await GooseSession.read(since: 0, reader: GooseLiveInputs.reader($0), now: sample.instant, zone: zone) }
            if !Task.isCancelled { energies = .done(read) }
        } catch {
            if !Task.isCancelled { energies = .notLoaded }
        }
    }

    /// What the number at the right is, and where the sessions are from.
    private func note(_ sessions: [GooseSession]) -> some View {
        let first = "The number at the right is strain, 0 to 21."
        let imported = GooseFormatter.sessionsImported(sessions.filter(\.isFromWhoop).count, of: sessions.count)
        return GooseText([first, imported].compactMap { $0 }.joined(separator: " "), role: .detail)
    }

    private func together(_ sessions: [GooseSession]) -> GooseSection {
        let minutes = GooseSessionSum.minutes(sessions), energy = energies.answer.flatMap { GooseSessionSum.energy($0) }
        return GooseSection("Together") {
            GooseListRow(title: "Time", detail: minutes.map { GooseFormatter.sessions($0.count) },
                         kind: .reading(minutes.map { GooseShown.value(GooseFormatter.duration(minutes: $0.value)) } ?? .missing(.notLogged)))
            GooseListRow(title: "Energy", detail: energy.map { GooseFormatter.sessions($0.count) },
                         kind: .reading(energy.map { GooseShown.value(GooseFormatter.energy(kcal: $0.value, estimated: $0.isEstimated)) }
                                        ?? (energies.isRead ? .missing(energies.hasFailed ? .notLoaded : .notMeasured) : .loading)))
        }
    }

    private var related: GooseSection {
        let strain = model.presentBundle?.today.metrics.dayStrain
        return GooseSection("Related") {
            GooseListRow(title: "Strain", kind: .link(strain.map { GooseFormatter.strainToday($0) })) {
                model.resetToday()
                if let navigator { navigator.popToStrain(level: route.strainLevel) } else { dismiss() }
            }
        }
    }

    private func addSession() {
        guard let target = model.presentBundle.map({ GooseEntryTarget.present($0.mode) }) else { return }
        navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .activity))
    }
}
