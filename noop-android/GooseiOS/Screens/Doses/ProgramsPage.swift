import GooseAppState
import GooseBiohack
import GooseCore
import struct StrandCore.GooseClock
import SwiftUI

/// The programs, pushed by value from any tab.
struct ProgramsRoute: Hashable {}

/// One program, or one schedule of no program, by its id.
struct ProgramRoute: Hashable {
    let id: String
}

/// How every program stands by the core, with what the rows beside them say.
struct ProgramsRead: Sendable {
    let programs: [ProgramOverview]
    let supply: VialsRead
    /// Of every program together.
    let last28: AdherenceScopeWindow?

    static let empty = ProgramsRead(programs: [], supply: .empty, last28: nil)

    static func read(_ journal: SqliteBiohackStore, now: Int64, zone: PkZone) async throws -> ProgramsRead {
        ProgramsRead(programs: try await journal.programOverview(nowEpochSec: now, zone: zone), supply: try await VialsRead.read(journal, now: now, zone: zone),
                     last28: try await CalendarRead.recent(journal, only: nil, now: now, zone: zone).scope28d)
    }

    @MainActor static func load(_ model: GooseAppModel, zone: PkZone) async -> RecoveryRead<ProgramsRead> {
        // A picture of a fixture has no journal behind it.
        if model.isFixtureLaunch { return .done(.empty) }
        let now = model.sessionSnapshot().epochSeconds
        do { return .done(try await model.readJournal { journal in try await read(journal, now: now, zone: zone) }) } catch { return .notLoaded }
    }
}

/// What both pages say of one program, from the core's answer. The twin of `ProgramWords` in `ProgramsPage.kt`.
struct ProgramWords {
    let program: ProgramOverview
    let zone: PkZone
    let today: PkLocalDate

    /// It moves through amounts. A trial has parts, and several compounds have a row each.
    var isTitration: Bool { program.steps.count > 1 && program.trialParts.isEmpty && program.doses.count == 1 }
    var stepNow: ProgramOverview.Step? { isTitration ? program.steps.first(where: \.isNow) : nil }
    var compoundIds: [String] {
        program.doses.reduce(into: []) { ids, dose in if !ids.contains(dose.compoundId) { ids.append(dose.compoundId) } }
    }

    static func amount(_ dose: ProgramOverview.Dose) -> GooseReadout { GooseFormatter.amount(dose.amount, unit: dose.unit) }
    static func amount(_ step: ProgramOverview.Step) -> GooseReadout { GooseFormatter.amount(step.amount, unit: step.unit) }

    /// `250 µg`, or `2 compounds`.
    var what: String { program.doses.count == 1 ? Self.amount(program.doses[0]).text : GooseFormatter.compounds(compoundIds.count) }

    /// `onDay`: with the day of the cycle that today is. A program that does not run has none.
    func often(onDay: Bool) -> GooseHowOften {
        let often = program.howOften
        if let on = often.cycleOnDays, let off = often.cycleOffDays, off > 0 { return .cycle(on: on, off: off, day: onDay ? often.cycleDay : nil) }
        if let days = often.weekdays, !days.isEmpty { return .weekdays(Set(days)) }
        return .interval(hours: often.intervalHours)
    }

    var next: Int64? { program.stands == .running ? program.nextAtEpochSec : nil }

    /// The line under its name: the dose first, then when it is taken.
    var detail: String {
        if let step = stepNow { return GooseFormatter.stepLine(step: step.number, of: program.steps.count, amount: Self.amount(step)) }
        if program.stands == .startsLater { return program.firstDoseAtEpochSec.map { GooseFormatter.programRow(what, .starts($0), zone: zone, today: today) } ?? what }
        return GooseFormatter.programRow(what, .running(often(onDay: program.stands == .running), times: program.timesMinutes, next: next), zone: zone, today: today)
    }

    /// The line under that one.
    var note: String? {
        switch program.stands {
        case .running: return isTitration ? GooseFormatter.programWhen(often(onDay: true), times: program.timesMinutes, next: next, zone: zone, today: today) : nil
        case .startsLater: return isTitration ? program.firstDoseAtEpochSec.map { GooseMissing.starts(dateTime: GooseFormatter.dateTime($0, zone: zone, today: today)).text } : nil
        // Nothing in the journal stores that day.
        case .paused: return "The day it was paused was not kept"
        case .ended: return program.lastDayIso.flatMap(PkLocalDate.init(iso:)).map { GooseFormatter.lastDay($0, today: today) }
        }
    }

    /// `92% in 28 days`. Nothing for one that does not run.
    var share: GooseShown? {
        guard program.stands == .running else { return nil }
        let scope = program.taken28
        guard scope.due > 0 else { return .missing(.nothingDue) }
        return .value(GooseFormatter.takenInValue(days: 28, taken: scope.taken, due: scope.due, percent: scope.percent))
    }

    /// What moves the step on, or why it has not moved. A dose taken on another day moves nothing here: the step waits for as many doses as before.
    var state: String? {
        guard let step = stepNow else { return nil }
        let current = Self.amount(step)
        guard let after = program.steps.first(where: { $0.number == step.number + 1 }) else { return GooseFormatter.stepState(.last(current: current), today: today) }
        let left = max(0, step.doses - step.logged), next = Self.amount(after)
        guard left > 0 else { return nil }
        let day = program.stepStateDayIso.flatMap(PkLocalDate.init(iso:))
        switch program.stepState {
        case .missed:
            guard let day else { return GooseFormatter.stepState(.onTime(next: next, left: left, day: nil), today: today) }
            return GooseFormatter.stepState(.missed(current: current, day: day, left: left, next: next), today: today)
        case .skipped: return GooseFormatter.stepState(.skipped(current: current, left: left, next: next), today: today)
        case .onTime:
            let projected = program.nextStepDayIso.flatMap(PkLocalDate.init(iso:))
            return GooseFormatter.stepState(.onTime(next: next, left: left, day: projected), today: today)
        case .moved, .last: return GooseFormatter.stepState(.onTime(next: next, left: left, day: nil), today: today)
        }
    }

    /// The step waits for something that did not happen.
    var stateTone: GooseTone { program.stepState == .missed && state != nil && stepNow?.number != program.steps.count ? .middle : .none }

    /// Why the form cannot hold it, or nothing.
    var notEditable: String? { ProgramEditorRead.editingLimit(program) }
}

/// The programs: page type 5. Four groups by how they stand, each row with its dose, when it is taken and what became of the last 28 days. A
/// titration has its step with the doses that move it. The twin of `ProgramsPage.kt`.
struct ProgramsPage: View {
    private struct Item: Identifiable {
        let id: String
        let program: ProgramOverview?
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss
    @State private var read = RecoveryRead<ProgramsRead>.loading
    @State private var tries = 0

    private var bundle: GooseSnapshotBundle? { model.presentBundle }
    private var zone: PkZone { bundle?.inputs.today.zone.pkZone ?? .timeZone(model.sessionSnapshot().zone) }

    var body: some View {
        GooseLibraryPage(
            header: GooseHeader(title: "Programs", back: GooseAction(label: "Back") { dismiss() },
                                trailing: .action(GooseAction(label: "Add program", enabled: read.answer != nil && !model.writing) { add() }, icon: .plus)),
            card: {
                if read.hasFailed {
                    GooseCard(title: "Your programs did not load", lines: ["Goose could not read them from the phone. No program or dose was changed."],
                              buttons: [GooseSheetButton(action: GooseAction(label: "Try again") {
                                  read = .loading
                                  tries += 1
                              }, kind: .main)])
                }
            },
            groups: groups,
            row: { row($0) },
            empty: {
                if read.answer != nil {
                    GooseEmptyState(title: "No programs yet", sentence: "A program plans doses ahead. Goose then says when each is due and how many were taken.",
                                    button: GooseAction(label: "Add program") { add() })
                        .accessibilityIdentifier("programs.empty")
                }
            },
            related: [related]
        )
        .task(id: "\(model.bundleSerial)|\(model.mode.rawValue)|\(tries)") {
            let next = await ProgramsRead.load(model, zone: zone)
            if !Task.isCancelled { read = next }
        }
        .accessibilityIdentifier("screen.programs")
    }

    private func open(_ id: String) { navigator?.path.append(ProgramRoute(id: id)) }
    private func add() { navigator?.modal = .schedule(.new) }

    private var groups: [GooseLibraryGroup<Item>] {
        guard let read = read.answer else { return [GooseLibraryGroup("Running", items: [Item(id: "waiting", program: nil)])] }
        let titles: [(ProgramOverview.Stands, String)] = [(.running, "Running"), (.startsLater, "Starting later"), (.paused, "Paused"), (.ended, "Ended")]
        return titles.compactMap { stands, title in
            let items = read.programs.filter { $0.stands == stands }.map { Item(id: $0.id, program: $0) }
            return items.isEmpty ? nil : GooseLibraryGroup(title, count: items.count, items: items)
        }
    }

    @ViewBuilder private func row(_ item: Item) -> some View {
        if let program = item.program {
            let words = ProgramWords(program: program, zone: zone, today: model.today)
            let mark = words.compoundIds.count == 1 ? bundle.map { RecoveryBoard.mark(words.compoundIds[0], $0) } : nil
            if program.stands == .running, let step = words.stepNow, step.number < program.steps.count {
                SupplyBarRow(title: program.title, detail: words.detail, note: words.note, mark: mark,
                             kind: .value(.value(GooseFormatter.stepDosesValue(logged: step.logged, of: step.doses))), part: Double(step.logged), whole: Double(step.doses),
                             wholeName: "the step", open: { open(program.id) }) {
                    if let state = words.state { SupplyDotLine(text: state, tone: words.stateTone) }
                }
                .accessibilityIdentifier("programs.program.\(program.id)")
            } else {
                GooseListRow(title: program.title, detail: words.detail, note: words.note, mark: mark, kind: words.share.map { GooseRowKind.value($0) } ?? .link()) { open(program.id) }
                    .accessibilityIdentifier("programs.program.\(program.id)")
            }
        } else {
            GooseListRow(title: "Programs", kind: .reading(read.hasFailed ? .missing(.notLoaded) : .loading))
        }
    }

    private var related: GooseSection {
        let answer = read.answer
        return GooseSection("Related") {
            GooseListRow(title: "Calendar", kind: .link(answer.map { read in
                read.last28.flatMap { $0.due > 0 ? GooseFormatter.takenIn(days: 28, taken: $0.taken, due: $0.due, percent: $0.percent) : nil } ?? "None"
            })) { navigator?.open(.dosesCalendar) }
                .accessibilityIdentifier("programs.calendar")
            GooseListRow(title: "Vials", kind: .link(answer.map { $0.supply.open.isEmpty ? "None" : GooseFormatter.inUse($0.supply.open.count) })) {
                navigator?.path.append(VialsRoute())
            }
            .accessibilityIdentifier("programs.vials")
            GooseListRow(title: "Recipes", kind: .link(answer.map { $0.supply.recipes == 0 ? "None" : GooseFormatter.count($0.supply.recipes) })) {
                navigator?.open(.stackRecipes)
            }
            .accessibilityIdentifier("programs.recipes")
        }
    }
}
