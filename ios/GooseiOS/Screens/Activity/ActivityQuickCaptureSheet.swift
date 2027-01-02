import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// What the user has set of a session or a nap. `GooseCaptureSheet` holds it above the switch, so going to Dose and back keeps it. A
/// session that runs is not in here: it goes on without the sheet (`GooseRunningWorkout`).
struct ActivityCaptureEntry: Equatable {
    /// One of the two ends is set, and the length gives the other. So the start, the end and the length never disagree.
    enum When: Equatable {
        /// It ended at the moment of the tap that saves.
        case endsNow
        case startsAt(Int64)
        case endsAt(Int64)
        /// Nobody has said it yet. `asks` is what the button says meanwhile.
        case unset(asks: String)
    }

    /// Empty while nothing is chosen.
    var sport = ""
    var isNap = false
    /// Nil until somebody says it. No length is made up.
    var minutes: Double?
    var when: When
    /// How hard it felt, 1 to 10.
    var felt: Int?
    var note = ""
    /// The start of the earlier session that the sport and the length came from.
    var filledFrom: Int64?

    init(target: GooseEntryTarget) { when = target.pastDay == nil ? .endsNow : .unset(asks: "Choose a time") }

    /// A stored session as it stands, to the second: whoever only rates it does not move it.
    init(_ edit: ActivityEdit) {
        sport = WorkoutSource.editableSport(edit.row.sport)
        minutes = Double(edit.row.endTs - edit.row.startTs) / 60
        when = .startsAt(Int64(edit.row.startTs))
        felt = edit.rating.map { Int($0.rounded()) }
        note = edit.row.notes ?? ""
    }

    var isChosen: Bool { isNap || !sport.isEmpty }
    var writtenNote: String { note.trimmingCharacters(in: .whitespacesAndNewlines) }

    /// When it was, as far as anybody knows at `now`.
    func hours(at now: Int64) -> (start: Int64, end: Int64)? {
        guard let minutes, minutes > 0 else { return nil }
        let length = Int64((minutes * 60).rounded())
        return switch when {
        case .endsNow: (now - length, now)
        case .startsAt(let start): (start, start + length)
        case .endsAt(let end): (end - length, end)
        case .unset: nil
        }
    }

    mutating func choose(_ sport: String, from earlier: WorkoutRow?) {
        self.sport = sport
        isNap = false
        guard let earlier else { return filledFrom = nil }
        filledFrom = Int64(earlier.startTs)
        minutes = max(1, ((earlier.durationS ?? Double(earlier.endTs - earlier.startTs)) / 60).rounded())
    }

    mutating func chooseNap() {
        (sport, isNap, filledFrom) = ("", true, nil)
    }
}

/// The stored session that is being changed, with the key of it.
struct ActivityEdit: Equatable {
    let key: WorkoutKey
    let row: WorkoutRow
    let rating: Double?
}

/// Log a session that is over, start one now, log a nap, or change a session. The twin of `LogActivitySheet.kt`.
///
/// It works nothing out: the energy is the core's figure for what stands here, and whether the hours can be saved is the core's answer
/// (`checkWindow`), asked while the user sets them and again by the save.
struct ActivityQuickCaptureSheet: View {
    private enum Pane: String {
        case activities, time, felt, note
    }

    private enum Ask: Equatable {
        case close
        /// Another session stands in these hours: the words that name it.
        case overlap(String)
    }

    /// Everything the energy and the core's answer depend on.
    private struct Hours: Equatable {
        let sport: String, isNap: Bool, start: Int64, end: Int64, serial: Int
    }

    static let recentLimit = 3
    /// The length of a day, in minutes. The core says when it is too long, with its own limit.
    private static let longest = 1_440.0

    let target: GooseEntryTarget
    private let captureMode: Binding<GooseCaptureMode>?
    private let held: Binding<ActivityCaptureEntry>?
    private let editing: ActivityEdit?
    /// The start and the sport a changed session has now.
    private let changed: ((Int, String) -> Void)?
    private let opened: ActivityCaptureEntry

    static func resolvedToday(source: GooseDataMode, zone: TimeZone, now: Date) -> PkLocalDate {
        GooseStoreCoordinator.today(source, now: now, in: zone)
    }

    init(target: GooseEntryTarget, captureMode: Binding<GooseCaptureMode>? = nil, entry: Binding<ActivityCaptureEntry>? = nil, editing: ActivityEdit? = nil,
         changed: ((Int, String) -> Void)? = nil) {
        self.target = target
        self.captureMode = captureMode
        self.editing = editing
        self.changed = changed
        held = entry
        opened = editing.map(ActivityCaptureEntry.init) ?? ActivityCaptureEntry(target: target)
        _own = State(initialValue: opened)
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(\.scenePhase) private var phase
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var own: ActivityCaptureEntry
    @State private var search = ""
    @State private var panes: [Pane] = []
    @State private var recents: RecoveryRead<[WorkoutRow]> = .loading
    /// The core's figure for what stands here. Nil when it has none.
    @State private var energy: WorkoutEnergyEstimate.Resolved?
    /// The core's answer to the hours, in words. Nil while they can be saved.
    @State private var refusal: String?
    /// In the pane "Time": which end is being set, and what stands on the wheel.
    @State private var setsEnd = true
    @State private var picked: GooseTimeChoice?
    @State private var pending = false
    @State private var committed = false
    @State private var failure: String?
    @State private var ask: Ask?
    /// Draws again when the minute turns, because "now" moves.
    @State private var turns = 0

    private var entry: ActivityCaptureEntry {
        get { held?.wrappedValue ?? own }
        nonmutating set {
            failure = nil
            if let held { held.wrappedValue = newValue } else { own = newValue }
        }
    }

    private var running: GooseRunningWorkout { model.runningWorkout }
    private var source: GooseDataMode { target.source }
    private var zone: PkZone { .timeZone(target.zone) }
    private var now: Int64 { model.sessionSnapshot().epochSeconds }
    private var today: PkLocalDate { Self.resolvedToday(source: source, zone: target.zone, now: model.sessionNow()) }
    private var frozen: Bool { pending || committed }
    /// The page shows other data than the sheet was opened for.
    private var shut: String? { !model.isFixtureLaunch && model.presentBundle?.mode != source ? "The data changed while this was open. Close it and log it again." : nil }
    /// A session starts now, so only from the sheet of today, and only one at a time.
    private var canStart: Bool { editing == nil && target.pastDay == nil && !entry.isNap && running.record == nil && !running.unreadable }

    // MARK: The page

    var body: some View {
        let _ = turns, entry = self.entry, now = self.now, hours = entry.hours(at: now)
        GooseCapturePage(
            title: editing == nil ? "Log" : "Edit session", name: entry.isNap ? "Nap" : entry.sport.isEmpty ? nil : entry.sport,
            question: question(hours), pane: panes.last.map { pane($0, now: now) }, dismiss: close,
            kinds: { if editing == nil { kinds } },
            stack: runningNow,
            recent: { if editing == nil { recent } },
            usual: usual,
            figure: { if entry.isChosen { figure } },
            preview: { if let hours, let energy, showsEnergy { preview(energy, hours) } },
            ruler: { if entry.isChosen { ruler } },
            settings: { if entry.isChosen { settings(hours) } },
            footer: { footer(hours) }
        )
        .onAppear {
            if model.takeLaunchRoute(.liveWorkout) != nil {
                openLive()
            }
        }
        .task(id: "\(model.mode.rawValue)|\(model.bundleSerial)") { await readRecents() }
        .task(id: hours.map { Hours(sport: entry.sport, isNap: entry.isNap, start: $0.start / 60, end: $0.end / 60, serial: model.bundleSerial) }) {
            await askCore(entry, hours)
        }
        .task(id: phase) {
            guard phase == .active else { return }
            turns += 1
            while !Task.isCancelled {
                let elapsed = model.sessionNow().timeIntervalSince1970.truncatingRemainder(dividingBy: 60)
                do { try await Task.sleep(for: .seconds(60 - elapsed), clock: .continuous) }
                catch { return }
                turns += 1
            }
        }
        .task { await running.restore() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.activityCapture")
    }

    @ViewBuilder private var kinds: some View {
        if let captureMode {
            GooseChoice(options: GooseCaptureMode.allCases.map { GooseChoiceOption(id: "capture.mode.\($0.key)", label: $0.label, enabled: !frozen) },
                        selected: "capture.mode.\(captureMode.wrappedValue.key)") { id in
                if let next = GooseCaptureMode.allCases.first(where: { id == "capture.mode.\($0.key)" }) { captureMode.wrappedValue = next }
            }
        }
    }

    /// Every way of closing comes here. Something that was typed is never dropped without a yes.
    private func close() {
        guard !pending else { return }
        if !committed, entry != opened { ask = .close } else { dismiss() }
    }

    // MARK: What it reads

    private func readRecents() async {
        guard !model.isFixtureLaunch else { return recents = .done([]) }
        let sample = model.sessionSnapshot(), zone = PkZone.timeZone(sample.zone)
        let since = sample.calendarDate.plusDays(-90).atStartOfDay(zone)
        let next: RecoveryRead<[WorkoutRow]>
        do {
            next = .done(try await model.readStrapStore { whoop in
                try await GooseSession.rows(since: since, reader: try GooseLiveInputs.reader(whoop), now: sample.instant, zone: zone)
            })
        } catch { next = .notLoaded }
        if !Task.isCancelled { recents = next }
    }

    /// The latest session of each sport, the newest first.
    private var latest: [WorkoutRow] {
        var seen: Set<String> = []
        return (recents.answer ?? []).filter { seen.insert(WorkoutSource.editableSport($0.sport).lowercased()).inserted }
    }

    private func earlier(_ sport: String) -> WorkoutRow? {
        latest.first { WorkoutSource.editableSport($0.sport).caseInsensitiveCompare(sport) == .orderedSame }
    }

    /// The energy, and whether these hours can be saved. Nothing is stored by asking.
    private func askCore(_ entry: ActivityCaptureEntry, _ hours: (start: Int64, end: Int64)?) async {
        guard let hours, !model.isFixtureLaunch else { return (energy, refusal) = (nil, nil) }
        let start = Int(hours.start), end = Int(hours.end), zone = target.zone, key = editing?.key
        let row = WorkoutRow(startTs: start, endTs: end, sport: entry.sport, source: "manual", durationS: Double(end - start), energyKcal: nil, avgHr: nil,
                             maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
        let answer = try? await model.checkWindow(entry.isNap ? .nap : .workout, start: start, end: end, replacing: key)
        var figure: WorkoutEnergyEstimate.Resolved?
        if !entry.isNap {
            figure = try? await model.readStrapStore { whoop in try await CoreRead.workoutEnergy(of: row, reader: try GooseLiveInputs.reader(whoop)) }
        }
        guard !Task.isCancelled else { return }
        energy = figure
        // An overlap with another session is a question for the button, not a reason to turn it off.
        if case .some(.askOverlap) = answer { refusal = nil } else { refusal = answer.flatMap { GooseRecordWords.window($0, zone: zone) } }
    }

    // MARK: What is offered

    /// A session that runs already. Only one can.
    private var runningNow: [GooseSection] {
        guard editing == nil, let record = running.record else { return [] }
        return [GooseSection(rows: {
            GooseListRow(title: record.sport ?? "Session", detail: "In progress",
                         kind: .link(GooseFormatter.since(Int64(record.startUnixSeconds ?? 0), zone: zone)), inSheet: true) { openLive() }
                .accessibilityIdentifier("activityCapture.running")
        })]
    }

    @ViewBuilder private var recent: some View {
        if entry.isChosen {
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                options
                if let start = entry.filledFrom { GooseText(GooseFormatter.filledFromSession(start, zone: zone, today: today), role: .detail) }
            }
        } else {
            searchField
        }
    }

    private var searchField: some View {
        GooseField(label: "Search activities", text: search, placeholder: "Search activities", kind: .search, enabled: !frozen,
                   id: "activityCapture.search") { search = $0 }
    }

    /// As many as stand on one line at the user's text size, and always "All".
    private var options: some View {
        let chosen = entry.isNap ? "Nap" : entry.sport
        let others = latest.map { WorkoutSource.editableSport($0.sport) }.filter { $0.caseInsensitiveCompare(chosen) != .orderedSame }.prefix(Self.recentLimit - 1)
        return ViewThatFits(in: .horizontal) {
            ForEach((0...others.count).reversed(), id: \.self) { count in
                HStack(spacing: GooseSpacing.s8) {
                    GooseOption(label: chosen, chosen: true, enabled: !frozen) {}
                    ForEach(others.prefix(count), id: \.self) { name in
                        GooseOption(label: name, chosen: false, enabled: !frozen) { choose(name) }
                    }
                    all
                }
                .fixedSize()
            }
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                GooseOption(label: chosen, chosen: true, enabled: !frozen) {}
                all
            }
        }
    }

    private var all: some View {
        GooseOption(label: "All", chosen: false, enabled: !frozen) { panes.append(.activities) }
            .accessibilityIdentifier("activityCapture.all")
    }

    private func choose(_ sport: String) {
        var next = entry
        next.choose(sport, from: editing == nil ? earlier(sport) : nil)
        entry = next
        search = ""
        panes = []
    }

    private func chooseNap() {
        var next = entry
        next.chooseNap()
        entry = next
        search = ""
        panes = []
    }

    private var usual: [GooseSection] {
        guard !entry.isChosen else { return [] }
        if !search.trimmingCharacters(in: .whitespaces).isEmpty { return foundSections }
        let everything = GooseSection(rows: {
            GooseListRow(title: "All activities", kind: .link(), inSheet: true) { panes.append(.activities) }
            GooseListRow(title: "Nap", kind: .link(), inSheet: true) { chooseNap() }
                .accessibilityIdentifier("activityCapture.nap")
        })
        if recents.hasFailed {
            return [GooseSection("Your recent sessions", rows: {}, above: { GooseText(GooseMissing.notLoaded.text, role: .body) }), everything]
        }
        guard !latest.isEmpty else { return [everything] }
        return [GooseSection("Your recent sessions", rows: {
            ForEach(latest.prefix(Self.recentLimit), id: \.startTs) { row in
                let session = GooseSession(row: row, energy: nil)
                GooseListRow(title: session.name, detail: GooseFormatter.dateTime(session.start, zone: zone, today: today),
                             kind: .link(readout: GooseFormatter.duration(minutes: session.minutes)), inSheet: true) { choose(session.name) }
            }
        }), everything]
    }

    /// By name. One that is in no list is taken as it is typed.
    private var foundSections: [GooseSection] {
        let words = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let found = WorkoutCatalog.all.map(\.name).filter { words.isEmpty || $0.localizedCaseInsensitiveContains(words) }
        let isListed = words.isEmpty || found.contains { $0.caseInsensitiveCompare(words) == .orderedSame }
        var sections: [GooseSection] = []
        if !found.isEmpty {
            sections.append(GooseSection(rows: {
                ForEach(found, id: \.self) { name in
                    GooseListRow(title: name, kind: .pick(chosen: name.caseInsensitiveCompare(entry.sport) == .orderedSame), inSheet: true) { choose(name) }
                }
            }))
        }
        if !isListed {
            sections.append(GooseSection(rows: {
                GooseListRow(title: words, detail: "A name of your own", kind: .link(), inSheet: true) { choose(words) }
            }))
        }
        return sections
    }

    // MARK: The figure, the preview and the ruler

    /// A stored session keeps the energy it has, so an edit shows none.
    private var showsEnergy: Bool { editing == nil && !entry.isNap }

    private var figure: some View {
        GooseFigure(shown: entry.minutes.map { GooseShown.value(GooseFormatter.duration(minutes: $0)) } ?? .missing(.notRecorded), size: .medium,
                    supporting: showsEnergy && entry.minutes != nil
                        ? .reading(label: "Energy", shown: energy.map { GooseShown.value($0.readout) } ?? .missing(.notMeasured),
                                   line: energy?.provenance == .metTable ? GooseFormatter.timesResting(ActivityMETCatalog.met(forSport: entry.sport)) : nil)
                        : nil)
            .accessibilityIdentifier("activityCapture.figure")
    }

    /// The core's one figure, from nothing at the start to the whole at the end.
    private func preview(_ energy: WorkoutEnergyEstimate.Resolved, _ hours: (start: Int64, end: Int64)) -> some View {
        let length = hours.end - hours.start
        return VStack(alignment: .leading, spacing: GooseSpacing.s4) {
            edgeToEdge {
                GooseDayLine(lines: [GooseDayLineSeries(name: nil, readings: [GooseDayLineReading(at: hours.start, value: 0),
                                                                              GooseDayLineReading(at: hours.end, value: energy.kcal)],
                                                        colour: .strain, estimatedFrom: hours.start)],
                             unit: energy.withoutHeartRate ? "kcal, est." : "kcal", start: hours.start - length / 6, end: hours.end + length / 5, zone: zone,
                             now: entry.when == .endsNow ? hours.end : nil,
                             guide: { GooseFormatter.energy(kcal: $0).parts.first?.number ?? GooseFormatter.noValue },
                             read: { _ in [(name: "At the end", shown: .value(energy.readout))] }, emptyReason: .notMeasured)
            }
            GooseText("Strain is added when heart rate arrives", role: .detail)
        }
        .accessibilityIdentifier("activityCapture.preview")
    }

    private var ruler: some View {
        GooseRuler(value: entry.minutes, tick: 1, buttonStep: 5, range: 1...Self.longest, unit: "min",
                   format: { GooseFormatter.duration(minutes: $0) }, enabled: !frozen, spoken: "Length") { entry.minutes = $0 }
            .accessibilityIdentifier("activityCapture.ruler")
    }

    // MARK: The rows

    @ViewBuilder private func settings(_ hours: (start: Int64, end: Int64)?) -> some View {
        if editing != nil {
            GooseListRow(title: "Activity", kind: .link(entry.sport), inSheet: true, enabled: !frozen) { panes.append(.activities) }
        }
        GooseListRow(title: "Time", detail: hours.flatMap { listedUnder($0.start) }.map { GooseFormatter.listedUnder($0, today: today) },
                     kind: .link(timeWords(hours)), inSheet: true, enabled: !frozen) {
            picked = nil
            setsEnd = target.pastDay == nil && editing == nil
            panes.append(.time)
        }
        if !entry.isNap {
            GooseListRow(title: "How hard it felt", kind: .link(entry.felt.map { GooseFormatter.outOf10(Double($0)) } ?? GooseMissing.notRecorded.text),
                         inSheet: true, enabled: !frozen) { panes.append(.felt) }
            GooseListRow(title: "Note", detail: entry.writtenNote.isEmpty ? nil : entry.writtenNote,
                         kind: .link(entry.writtenNote.isEmpty ? GooseMissing.notRecorded.text : nil), inSheet: true, enabled: !frozen) { panes.append(.note) }
        }
    }

    private func timeWords(_ hours: (start: Int64, end: Int64)?) -> String {
        if let hours { return GooseFormatter.sessionTimes(start: hours.start, end: hours.end, zone: zone, today: today) }
        return switch entry.when {
        case .endsNow: "Ended now"
        case .startsAt(let moment), .endsAt(let moment): GooseFormatter.dateTime(moment, zone: zone, today: today)
        case .unset(let asks): asks
        }
    }

    /// The day it is listed under, when its date is another one: from 00:00 to 04:00 it is still the day before.
    private func listedUnder(_ start: Int64) -> PkLocalDate? {
        let day = DoseDueSlots.logicalDay(nowSec: start, zone: zone)
        return day == PkLocalDate(epochSec: start, zone: zone) ? nil : day
    }

    // MARK: The panes

    private func back() { if !panes.isEmpty { panes.removeLast() } }

    private func pane(_ pane: Pane, now: Int64) -> GooseCapturePane {
        switch pane {
        case .activities:
            return GooseCapturePane(title: "All activities", back: {
                search = ""
                back()
            }, content: { searchField }, sections: foundSections)
        case .time: return timePane(now)
        case .felt:
            return GooseCapturePane(title: "How hard it felt", back: { back() }, content: {}, sections: [GooseSection(rows: {
                GooseListRow(title: "Effort", detail: "From 1 to 10", kind: .count(entry.felt, lowest: 1, step: 1, unit: nil) { entry.felt = min(10, max(1, $0)) },
                             inSheet: true)
                GooseListRow(title: GooseMissing.notRecorded.text, kind: .pick(chosen: entry.felt == nil), inSheet: true) { entry.felt = nil }
            })])
        case .note:
            return GooseCapturePane(title: "Note", back: { back() }, content: {
                GooseField(label: "Note", text: entry.note, kind: .sentence, id: "activityCapture.note") { entry.note = $0 }
            })
        }
    }

    /// Setting one end moves the other: the length stays as it is.
    private func timePane(_ now: Int64) -> GooseCapturePane {
        let isPresent = target.pastDay == nil && editing == nil
        let day = editing.map { DoseDueSlots.logicalDay(nowSec: Int64($0.row.startTs), zone: zone) } ?? target.pastDay ?? today
        let choice = picked ?? standing(now)
        var next = entry
        switch choice {
        case .now: next.when = .endsNow
        case .at(let moment): next.when = setsEnd ? .endsAt(moment) : .startsAt(moment)
        case .unset(let asks): next.when = .unset(asks: asks)
        }
        var label = "Use this time"
        if let hours = next.hours(at: now) {
            label = GooseFormatter.useTimesButton(start: hours.start, end: hours.end, zone: zone, today: today)
        } else if case .unset(let asks) = next.when { label = asks }
        var isSet = true
        if case .unset = next.when { isSet = false }
        return GooseCapturePane(title: "Time", back: { back() }, content: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                GooseChoice(options: [GooseChoiceOption(id: "start", label: "When it started"), GooseChoiceOption(id: "end", label: "When it ended")],
                            selected: setsEnd ? "end" : "start") {
                    setsEnd = $0 == "end"
                    picked = nil
                }
                GooseTimePicker(choice: standing(now), day: day, today: today, zone: zone, now: now,
                                listedUnder: { DoseDueSlots.logicalDay(nowSec: $0, zone: zone) }, offersNow: setsEnd && isPresent) { picked = $0 }
                    .id(setsEnd)
            }
        }, footer: {
            GooseSheetFooter(lines: [], buttons: [GooseSheetButton(action: GooseAction(label: label, enabled: isSet) {
                entry = next
                back()
            }, kind: .main)])
        })
    }

    /// The end that is being set, as it stands now.
    private func standing(_ now: Int64) -> GooseTimeChoice {
        let entry = self.entry
        switch entry.when {
        case .unset: return .empty
        case .endsNow where setsEnd: return .now
        case .endsAt(let end) where setsEnd: return .at(end)
        case .startsAt(let start) where !setsEnd: return .at(start)
        default:
            // The other end, on the minute.
            guard let hours = entry.hours(at: now) else { return .empty }
            let moment = setsEnd ? hours.end : hours.start
            return .at(moment - moment % 60)
        }
    }

    // MARK: The footer and the save

    private func saved(_ hours: (start: Int64, end: Int64)?) -> [String] {
        guard let hours, let minutes = entry.minutes, entry.isChosen else { return [] }
        if entry.isNap { return [GooseFormatter.savedNap(minutes: minutes, start: hours.start, end: hours.end, zone: zone, today: today)] }
        return [GooseFormatter.savedSession(entry.sport, minutes: minutes, energy: showsEnergy ? energy?.readout : nil, start: hours.start, end: hours.end,
                                            effort: entry.felt.map { GooseFormatter.outOf10(Double($0)) }, hasNote: !entry.writtenNote.isEmpty,
                                            zone: zone, today: today)]
    }

    private func footer(_ hours: (start: Int64, end: Int64)?) -> some View {
        var label = "Choose an activity", isOn = false
        if entry.isChosen {
            if case .unset(let asks) = entry.when, entry.minutes != nil {
                label = asks
            } else if let minutes = entry.minutes {
                label = editing == nil ? GooseFormatter.button(.log, amount: GooseFormatter.duration(minutes: minutes)) : "Save session"
                isOn = hours != nil && refusal == nil && shut == nil
            } else {
                label = "Choose how long"
            }
        }
        let main = GooseSheetButton(action: GooseAction(label: label, enabled: isOn) { save() }, kind: .main)
        let start = GooseSheetButton(action: GooseAction(label: "Start live", enabled: shut == nil) { startLive() }, kind: .secondary)
        return GooseSheetFooter(lines: shut == nil ? saved(hours) : [], problem: failure ?? shut ?? refusal,
                                buttons: entry.isChosen && canStart ? [start, main] : [main], working: pending)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("activityCapture.commit")
    }

    private func question(_ hours: (start: Int64, end: Int64)?) -> GooseSheetQuestion? {
        let keep = GooseSheetButton(action: GooseAction(label: "Keep editing") { ask = nil }, kind: .main)
        switch ask {
        case nil: return nil
        case .close:
            return editing == nil
                ? GooseSheetQuestion(title: "Close without logging?",
                                     sentences: ["Keep editing leaves everything as you typed it. Discard drops it. Nothing has been logged."],
                                     buttons: [GooseSheetButton(action: GooseAction(label: entry.isNap ? "Discard nap" : "Discard session") { dismiss() },
                                                                kind: .destructive), keep])
                : GooseSheetQuestion(title: "Close without saving?", sentences: ["The session stays as it was."],
                                     buttons: [GooseSheetButton(action: GooseAction(label: "Discard changes") { dismiss() }, kind: .destructive), keep])
        case .overlap(let words):
            return GooseSheetQuestion(title: "Save this session too?", sentences: [words, "Both count, each by itself."], saved: saved(hours), buttons: [
                GooseSheetButton(action: GooseAction(label: "Save both") {
                    ask = nil
                    save(keepOverlap: true)
                }, kind: .secondary), keep,
            ])
        }
    }

    private func openLive() {
        dismiss()
        navigator?.open(.liveWorkout)
    }

    private func startLive() {
        guard !frozen, canStart else { return }
        let sport = entry.sport, nowDate = model.sessionNow()
        pending = true
        failure = nil
        Task {
            defer { pending = false }
            await running.start(sport: sport, now: nowDate)
            if running.record != nil { openLive() } else { failure = running.problem ?? "Not started. Try again." }
        }
    }

    /// One tap: the hours are read again at this moment, so "now" is the time of the tap.
    private func save(keepOverlap: Bool = false) {
        let entry = self.entry, now = self.now
        guard !frozen, shut == nil, entry.isChosen, let hours = entry.hours(at: now) else { return }
        failure = nil
        pending = true
        Task {
            defer { pending = false }
            let start = Int(hours.start), end = Int(hours.end)
            do {
                let answer = try await model.checkWindow(entry.isNap ? .nap : .workout, start: start, end: end, replacing: editing?.key)
                if let words = GooseRecordWords.window(answer, zone: target.zone) {
                    guard case .askOverlap = answer else { return failure = "Not saved. \(words)" }
                    if !keepOverlap { return ask = .overlap(words) }
                }
            } catch {
                return failure = "Not saved. \(GooseJournalController.reason(error, otherwise: GooseRecordWords.notTaken))"
            }
            guard let write = store(entry, start: start, end: end, keepOverlap: keepOverlap) else {
                return failure = "Not saved. Another save is running, or the time is no longer valid."
            }
            switch await write.value {
            case .saved:
                committed = true
                changed?(start, entry.sport)
                dismiss()
            case .failed(let words), .partial(let words): failure = words
            }
        }
    }

    private func store(_ entry: ActivityCaptureEntry, start: Int, end: Int, keepOverlap: Bool) -> GooseWrite? {
        if entry.isNap { return model.logNap(startTs: start, endTs: end, source: source) }
        // A stored session may start between two minutes, and a time that was picked never does.
        var past: GoosePastInstant?
        if editing == nil, entry.when != .endsNow { past = GoosePastInstant(Int64(start), zone: target.zone) }
        let hadNote = editing?.row.notes?.isEmpty == false
        let typed = CoreWrite.TypedWorkout(start: start, end: end, sport: entry.sport, notes: entry.writtenNote.isEmpty && !hadNote ? nil : entry.writtenNote,
                                           rating: entry.felt.map(Double.init), unrated: editing?.rating != nil && entry.felt == nil ? true : nil)
        return model.logWorkout(typed, keepOverlap: keepOverlap, replacing: editing?.key, source: source, past: past, allowsToday: true)
    }
}
