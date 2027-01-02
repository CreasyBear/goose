import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

/// A standalone schedule and a stored program have separate ID spaces.
enum CalendarProgramRoute: Hashable, Sendable {
    case program(String)
    case schedule(String)
}

/// One program as the calendar's choice names it.
struct CalendarProgram: Identifiable, Hashable, Sendable {
    let id: CalendarProgramRoute
    let title: String
    let scheduleIds: Set<String>
}

/// A month of doses by the core's own answers: what became of each slot, and the doses that fill none.
struct CalendarRead: Sendable {
    let days: [AdherenceCalendarDay]
    let slots: [DaySlot]
    let doses: [DoseEvent]
    let month: AdherenceScopeWindow?
    let last28: AdherenceScopeWindow?
    let last7: AdherenceScopeWindow?

    static let empty = CalendarRead(days: [], slots: [], doses: [], month: nil, last28: nil, last7: nil)

    /// `only`: the schedules of one program, or nothing for all of them.
    static func read(_ journal: SqliteBiohackStore, month: PkLocalDate, only: Set<String>?, now: Int64, zone: PkZone) async throws -> CalendarRead {
        let grid = GooseMonthGrid(month: month)
        let first = grid.first, last = grid.next.plusDays(-1), today = DoseDueSlots.logicalDay(nowSec: now, zone: zone)
        let schedules = try await journal.listSchedules()
        let skipped = DoseDueSlots.skippedSlotKeys(try await journal.listFoodSuppressions(), schedules: schedules, zone: zone)
        func evaluated(_ from: PkLocalDate, _ to: PkLocalDate, _ doses: [DoseEvent]) throws -> AdherenceCalendarSummary {
            try AdherenceCalendarEvaluator.evaluate(schedules: schedules, doses: doses, fromDayIso: from.description, toDayIso: to.description,
                                                    todayIso: today.description, nowEpochSec: now, zone: zone, skippedSlotKeys: skipped, only: only)
        }
        let due = try await journal.slotDoses(schedules, from: first, to: last, nowSec: now, zone: zone)
        let slots = DoseDueSlots.days(from: first, to: last, nowSec: now, zone: zone, schedules: schedules, doses: due.map(DoseDueSlots.DoseEvidence.init),
                                      skippedSlotKeys: skipped)
        let shown = try evaluated(first, last, due)
        let recent = try await Self.recent(journal, only: only, now: now, zone: zone)
        let taken = try await journal.dosesForWindow(startEpochSec: DoseDueSlots.logicalDayWindow(first, zone: zone).start - 86_400,
                                                     endEpochSec: DoseDueSlots.logicalDayWindow(last, zone: zone).end + 86_400)
        // A linked dose can have been moved outside the displayed month.
        let linked = Set(slots.compactMap(\.doseId)).subtracting(taken.map(\.id))
        return CalendarRead(days: shown.days, slots: slots.filter { only?.contains($0.scheduleId) ?? true },
                            doses: taken + due.filter { linked.contains($0.id) },
                            month: shown.scopeProgram, last28: recent.scope28d, last7: recent.scope7d)
    }

    /// The last 28 days up to today, whatever month shows.
    static func recent(_ journal: SqliteBiohackStore, only: Set<String>?, now: Int64, zone: PkZone) async throws -> AdherenceCalendarSummary {
        let today = DoseDueSlots.logicalDay(nowSec: now, zone: zone), first = today.plusDays(-27), schedules = try await journal.listSchedules()
        let skipped = DoseDueSlots.skippedSlotKeys(try await journal.listFoodSuppressions(), schedules: schedules, zone: zone)
        let doses = try await journal.slotDoses(schedules, from: first, to: today, nowSec: now, zone: zone)
        return try AdherenceCalendarEvaluator.evaluate(schedules: schedules, doses: doses, fromDayIso: first.description, toDayIso: today.description,
                                                       todayIso: today.description, nowEpochSec: now, zone: zone, skippedSlotKeys: skipped, only: only)
    }

    /// Resolve membership on each read. An unavailable ID must never turn into All programs.
    static func scoped(_ journal: SqliteBiohackStore, month: PkLocalDate, program: CalendarProgramRoute?, now: Int64,
                       zone: PkZone) async throws -> (choices: [CalendarProgram], calendar: CalendarRead?) {
        let schedules = try await journal.listSchedules()
        var programs: [CalendarProgram] = []
        for program in try await journal.listPrograms(activeOnly: false) {
            programs.append(CalendarProgram(id: .program(program.id), title: program.title, scheduleIds: Set(schedules.filter { $0.programId == program.id }.map(\.id))))
        }
        for schedule in schedules where schedule.programId == nil {
            programs.append(CalendarProgram(id: .schedule(schedule.id), title: try await journal.compoundName(schedule.compoundId), scheduleIds: [schedule.id]))
        }
        let only = programs.first { $0.id == program }?.scheduleIds
        guard program == nil || only != nil else { return (programs, nil) }
        return (programs, try await read(journal, month: month, only: only, now: now, zone: zone))
    }
}

/// The dose calendar: page type 7, about one month. The grid says which day went wrong, the chosen day lists its doses, and the shares
/// stand last. What a day and a dose are called is the core's answer. The twin of `CalendarPage.kt`.
struct DosesCalendarScreen: View {
    private struct Key: Equatable {
        let month: PkLocalDate
        let program: CalendarProgramRoute?
        let serial: Int
        let source: DoseHistory.Source
        let tries: Int
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    /// The first day of the month on the page. Nothing until the user turns it: then it is today's.
    @State private var turned: PkLocalDate?
    @State private var picked: PkLocalDate?
    @State private var program: CalendarProgramRoute?
    @State private var read: (key: Key, answer: RecoveryRead<CalendarRead>, programs: [CalendarProgram]?)?
    @State private var choosesProgram = false
    @State private var tries = 0
    @State private var origin: DoseHistory.Origin?

    init(program: CalendarProgramRoute? = nil) {
        _program = State(initialValue: program)
    }

    private var bundle: GooseSnapshotBundle? { model.presentBundle }
    private var zone: PkZone { bundle?.inputs.today.zone.pkZone ?? .timeZone(model.sessionSnapshot().zone) }
    private var labelZone: PkZone { bundle.map { PkZone.timeZone($0.timeZone) } ?? zone }
    private var today: PkLocalDate { model.today }
    private var month: PkLocalDate { GooseMonthGrid(month: turned ?? today).first }
    private var key: Key { Key(month: month, program: program, serial: model.bundleSerial, source: DoseHistory.Source(model), tries: tries) }
    private var programs: [CalendarProgram] {
        guard let read, read.key.source == DoseHistory.Source(model) else { return [] }
        return read.programs ?? []
    }
    private var programTitle: String? {
        guard let program else { return "All programs" }
        return programs.first { $0.id == program }?.title
    }
    /// Another month's answer never stands under this one's title.
    private var answer: RecoveryRead<CalendarRead> {
        guard let read, read.key.month == month, read.key.program == program, read.key.source == DoseHistory.Source(model) else { return .loading }
        return read.answer
    }
    /// The day under the grid: the one that was tapped, else today, else the last day of a month that is over.
    private var day: PkLocalDate {
        let grid = GooseMonthGrid(month: month), last = grid.next.plusDays(-1)
        if let picked, picked >= grid.first, picked <= last { return picked }
        return today >= grid.first && today <= last ? today : last
    }

    var body: some View {
        let request = key
        GooseAnalysisPage(
            header: GooseHeader(title: "Calendar", back: GooseAction(label: "Back") { dismiss() },
                                trailing: .action(GooseAction(label: programTitle ?? "Program", spoken: programTitle.map { "Program, \($0)" },
                                                              enabled: program != nil || !programs.isEmpty) { choosesProgram = true }, icon: .down),
                                day: .month(month, today: today) { turned = $0 }),
            card: {
                if answer.hasFailed, program != nil, read?.programs != nil {
                    GooseCard(title: "This program is no longer available", lines: ["Choose another program or show all programs."],
                              buttons: [GooseSheetButton(action: GooseAction(label: "Show all programs") { choose(nil) }, kind: .main)])
                } else if answer.hasFailed {
                    GooseCard(title: "The calendar did not load", lines: ["Goose could not read your doses from the phone. They are still there."],
                              buttons: [GooseSheetButton(action: GooseAction(label: "Try again") {
                                  read = nil
                                  tries += 1
                              }, kind: .main)])
                }
            },
            plots: {
                VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                    GooseMonth(month: month, marks: marks, chosen: day, today: today, choose: { picked = $0 }, turn: { turned = $0 })
                        .accessibilityIdentifier("dosesCalendar.month")
                    GooseText("A day with no mark had nothing due", role: .detail)
                }
            },
            findings: [chosenDay, shares]
        )
        .onAppear {
            origin?.restore(model)
            origin = nil
        }
        .task(id: request) { await load(request) }
        .sheet(isPresented: $choosesProgram) {
            programSheet
                .environment(\.gooseTheme, theme)
                .preferredColorScheme(.dark)
        }
        .accessibilityIdentifier("screen.dosesCalendar")
    }

    private func load(_ key: Key) async {
        let next: RecoveryRead<CalendarRead>
        var choices: [CalendarProgram]?
        // A picture of a fixture has no journal behind it.
        if model.isFixtureLaunch { next = .done(CalendarRead.empty) } else {
            let month = key.month, program = key.program, time = model.sessionSnapshot()
            let now = time.epochSeconds, zone = bundle?.inputs.today.zone.pkZone ?? .timeZone(time.zone)
            do {
                let (list, found) = try await model.readJournal { journal in
                    try await CalendarRead.scoped(journal, month: month, program: program, now: now, zone: zone)
                }
                choices = list
                if let found { next = .done(found) } else { next = .notLoaded }
            } catch { next = .notLoaded }
        }
        if !Task.isCancelled, key == self.key { read = (key, next, choices) }
    }

    // MARK: The grid

    /// Every day of the month has an entry, also one with no mark: a grid with none at all would be a date picker.
    private var marks: [PkLocalDate: GooseMonthDay] {
        let grid = GooseMonthGrid(month: month)
        var out: [PkLocalDate: GooseMonthDay] = [:]
        for week in grid.weeks { for case let day? in week { out[day] = GooseMonthDay(marks: [], spoken: nil) } }
        for one in answer.answer?.days ?? [] {
            guard let day = PkLocalDate(iso: one.dayIso) else { continue }
            let missed = max(0, one.dueCount - one.takenCount - one.skippedCount - one.openCount)
            out[day] = GooseMonthDay(marks: Self.marks(one), spoken: GooseFormatter.dayCounts(
                day, today: today, taken: one.takenCount, late: one.lateCount, skipped: one.skippedCount, missed: missed, planned: one.openCount))
        }
        return out
    }

    /// The table of `dose-entry.md`, "Which mark a day gets", from the core's state of the day.
    static func marks(_ day: AdherenceCalendarDay) -> [GooseDoseMark] {
        let taken: GooseDoseMark = day.lateCount > 0 ? .takenLate : .taken
        return switch day.state {
        case .complete: day.skippedCount > 0 ? [taken, .skipped] : [taken]
        case .partial: [.partTaken]
        case .missed: [.missed]
        case .skipped: [.skipped]
        case .futurePlanned: day.takenCount > 0 ? [taken, .planned] : day.skippedCount > 0 ? [.skipped, .planned] : [.planned]
        case .cycleOff, .cleanWashout, .unscheduledExtra, .inactive: []
        }
    }

    // MARK: The chosen day

    private var chosenDay: GooseSection {
        let title = GooseFormatter.shortDate(day, today: today)
        guard let found = answer.answer else {
            return GooseSection(title) { GooseListRow(title: "Doses", kind: .reading(answer.hasFailed ? .missing(.notLoaded) : .loading)) }
        }
        let iso = day.description, slots = found.slots.filter { $0.dayIso == iso }.sorted { ($0.dueAtSec, $0.slotKey) > ($1.dueAtSec, $1.slotKey) }
        let filling = Set(found.slots.compactMap(\.doseId))
        // Logged that day and due on no day. A choice of one program has only its own.
        let extra = program != nil ? [] : found.doses.filter { !filling.contains($0.id) && DoseDueSlots.logicalDay(nowSec: $0.takenAtEpochSec, zone: $0.captureZoneOr(zone)) == day }
            .sorted { ($0.takenAtEpochSec, $0.id) > ($1.takenAtEpochSec, $1.id) }
        let missed = slots.filter { $0.result == .missed }
        let opens = day <= today ? GooseAction(label: "Open day", spoken: "Open \(title)") { openDay() } : nil
        return GooseSection(title, action: opens, opensPage: true) {
            ForEach(slots, id: \.slotKey) { slot in row(slot, found) }
            ForEach(extra, id: \.id) { dose in row(dose) }
            ForEach(missed, id: \.slotKey) { slot in
                GooseListRow(title: "Log the missed dose", detail: GooseFormatter.missedDose(GooseFormatter.amount(slot.amount, unit: slot.unit), compound: name(slot.compoundId),
                                                                                             day: day, today: today), kind: .link(), enabled: !model.writing) { log(slot) }
                    .accessibilityIdentifier("dosesCalendar.logMissed.\(slot.slotKey)")
            }
        } above: {
            if slots.isEmpty, extra.isEmpty { GooseText("Nothing was due.", role: .body) }
        }
    }

    private func name(_ id: String) -> String { bundle?.compounds.spec(id)?.name ?? GooseAppModel.compoundName(id) }
    private func mark(_ id: String) -> GooseMark? { bundle.map { RecoveryBoard.mark(JournalPage.canonical(id), $0) } }

    private func row(_ slot: DaySlot, _ found: CalendarRead) -> some View {
        let amount = GooseFormatter.amount(slot.amount, unit: slot.unit), dose = slot.doseId.flatMap { id in found.doses.first { $0.id == id } }
        let word: GooseDoseMark = switch slot.result {
        case .taken: .taken
        case .takenLate: .takenLate
        case .skipped: .skipped
        case .missed: .missed
        case .due, .comingUp: .planned
        }
        let detail: String
        if let dose, slot.result == .takenLate {
            detail = GooseFormatter.lateDose(taken: dose.takenAtEpochSec, due: slot.dueAtSec, amount: Self.amount(dose),
                                            zone: labelZone, loggedOffsetSec: dose.utcOffsetSeconds)
        } else if let dose {
            detail = GooseFormatter.takenSlot(dose.takenAtEpochSec, amount: Self.amount(dose), site: dose.injectionSite?.rawValue, zone: labelZone,
                                              loggedOffsetSec: dose.utcOffsetSeconds)
        } else {
            detail = GooseFormatter.dueRow(slot.dueAtSec, amount: amount, zone: zone)
        }
        // Passing a nil ID to the ordinary compound route would show a different dose.
        return GooseListRow(title: name(slot.compoundId), detail: detail, detailAmount: dose.map(Self.amount) ?? amount,
                            mark: mark(slot.compoundId), kind: dose == nil ? .fact(word.text) : .link(word.text),
                            open: dose.map { openRecord($0) })
        .accessibilityIdentifier("dosesCalendar.slot.\(slot.slotKey)")
    }

    private func row(_ dose: DoseEvent) -> some View {
        let id = JournalPage.canonical(dose.compoundId)
        return GooseListRow(title: name(id), detail: GooseFormatter.takenSlot(dose.takenAtEpochSec, amount: Self.amount(dose), site: dose.injectionSite?.rawValue, zone: labelZone,
                                                                              loggedOffsetSec: dose.utcOffsetSeconds),
                            detailAmount: Self.amount(dose), mark: mark(id), kind: .link("Not planned"), open: openRecord(dose))
        .accessibilityIdentifier("dosesCalendar.dose.\(dose.id)")
    }

    private func openRecord(_ dose: DoseEvent) -> () -> Void {
        let source = DoseHistory.Source(model), zone = self.zone
        return {
            origin = DoseHistory.open(GooseLiveInputs.dose(dose), zone: zone, source: source, model: model, navigator: navigator)
        }
    }

    private static func amount(_ dose: DoseEvent) -> GooseReadout {
        if dose.unreadable == nil, let words = dose.journalQuantity { return words.readout }
        return dose.doseUnknown ? GooseFormatter.amount(nil, unit: nil) : GooseFormatter.amount(dose.doseAmount, unit: dose.doseUnit)
    }

    /// The day everywhere: Journal opens on it.
    private func openDay() {
        model.stepPage(day.epochDay - model.pageDay.epochDay)
        navigator?.openJournal(.doses)
    }

    /// The Log sheet for that day, with what the program says of the dose. The time stays empty there.
    private func log(_ slot: DaySlot) {
        guard let bundle, let day = PkLocalDate(iso: slot.dayIso) else { return }
        // Today by the app's clock: on a page showing a past day, that day is still a past day to log on.
        let target = day == today ? GooseEntryTarget.present(bundle.mode)
            : GooseEntryTarget(source: bundle.mode, pastDay: day, zone: GooseEntryTime.fixedZone(bundle.mode))
        let missed = GooseMissedSlot.due(on: day, in: bundle, nowSec: bundle.today.nowEpochSec).first { $0.slot.slotKey == slot.slotKey }
        navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .dose, missed: missed))
    }

    // MARK: Doses taken

    private var shares: GooseSection {
        let found = answer.answer
        return GooseSection("Doses taken") {
            share(GooseFormatter.monthSoFar(month, today: today), found?.month)
            share("Last 28 days", found?.last28)
            share("Last 7 days", found?.last7)
        }
    }

    /// With fewer than four due there is no share, and both counts stand in its place.
    private func share(_ title: String, _ scope: AdherenceScopeWindow?) -> some View {
        let counts = scope.flatMap { $0.due > 0 ? GooseFormatter.stepDoses(logged: $0.taken, of: $0.due) : nil }
        let kind: GooseRowKind = if let percent = scope?.percent {
            .reading(.value(GooseFormatter.percent(percent)))
        } else if let counts {
            .fact(counts)
        } else if answer.answer == nil {
            .reading(answer.hasFailed ? .missing(.notLoaded) : .loading)
        } else {
            .reading(.missing(.nothingDue))
        }
        return GooseListRow(title: title, detail: scope?.percent == nil ? nil : counts, kind: kind)
    }

    // MARK: The program

    /// A sheet that only chooses.
    private var programSheet: some View {
        GooseSheet(title: "Program", dismiss: { choosesProgram = false }) {
            GooseRows(inSheet: true) {
                GooseListRow(title: "All programs", kind: .pick(chosen: program == nil), inSheet: true) { choose(nil) }
                ForEach(programs) { one in
                    GooseListRow(title: one.title, kind: .pick(chosen: program == one.id), inSheet: true) { choose(one.id) }
                }
            }
        } footer: {
            EmptyView()
        }
        .accessibilityIdentifier("sheet.calendarProgram")
    }

    private func choose(_ next: CalendarProgramRoute?) {
        program = next
        choosesProgram = false
    }
}

// MARK: - What the old page of programs still asks

extension DosesCalendarScreen {
    /// The day the page opens on: today, or the last day of a grid that does not hold it.
    static func openingIndex(_ days: [AdherenceDaySnapshot], today: String?) -> Int? {
        days.firstIndex { $0.dayIso == today } ?? days.indices.last
    }

    /// What became of a day's doses, from the core's code for it, in the formatter's words (`GooseDoseMark`). Nil for a
    /// day with no dose due, which the formatter has no word for.
    static func mark(_ stateCode: String) -> GooseDoseMark? {
        switch stateCode {
        case "COMPLETE": .taken
        case "PARTIAL": .partTaken
        case "MISSED": .missed
        case "SKIPPED": .skipped
        case "FUTURE_PLANNED": .planned
        default: nil
        }
    }

    static func monthTitle(_ iso: String?) -> String {
        let parts = (iso ?? "").split(separator: "-").compactMap { Int($0) }
        guard parts.count == 3, (1...12).contains(parts[1]) else { return "" }
        var gregorian = Calendar(identifier: .gregorian)
        gregorian.locale = Locale(identifier: "en_US_POSIX")
        return "\(gregorian.standaloneMonthSymbols[parts[1] - 1]) \(parts[0])"
    }

    static func heatmapSpec(_ cal: AdherenceCalendarSnapshot) -> GooseAdherenceHeatmapSpec {
        heatmapSpec(cal.days)
    }

    static func heatmapSpec(_ days: [AdherenceDaySnapshot]) -> GooseAdherenceHeatmapSpec {
        let states: [GooseAdherenceCellState] = days.map { d in
            switch d.stateCode.uppercased() {
            case "COMPLETE", "COMP": return .complete
            case "RESTORED", "REST": return .restored
            case "PARTIAL", "PART": return .partial
            case "MISSED", "MISS": return .missed
            case "SKIPPED", "SKIP": return .skipped
            case "WASHOUT", "WASH", "CLEAN_WASHOUT": return .washout
            case "CYCLE_OFF": return .cycleOff
            // The core's names for a day on which nothing was due. Android draws them so too.
            case "GAP", "INACTIVE", "UNSCHEDULED_EXTRA": return .gap
            case "FUTURE", "FUT", "FUTURE_PLANNED": return .future
            default:
                return d.dueCount > 0 && d.takenCount >= d.dueCount ? .complete : (d.takenCount > 0 ? .partial : (d.dueCount > 0 ? .missed : .cycleOff))
            }
        }
        let cols = min(13, max(1, states.count))
        let rows = max(1, (states.count + cols - 1) / cols)
        return GooseAdherenceHeatmapSpec(
            columns: cols, rows: rows, states: states, showsLegend: true,
            spoken: "Adherence heatmap for \(days.count) days"
        )
    }
}
