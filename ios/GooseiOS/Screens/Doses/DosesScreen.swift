import GooseAppState
import struct GooseAppState.ExposureRead
import func GooseAppState.levelsAgainstMeasurements
import func GooseAppState.nightsAfterDoses
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI
import GooseScreens

/// A compound's page, pushed by value. `doseId`: the one dose a list row was tapped for; nil opens the compound alone. The shell gives it
/// its page on every tab.
struct DoseRoute: Hashable {
    let compoundId: String
    var doseId: String? = nil
}

/// Journal, Doses: page type 3. It puts the core's answers in the slots of `GooseJournalPage` and works nothing out: what stands in each
/// is in `JournalModels.swift`, the due card is Today's (`TodayDueNow`). Loading, a day that failed and a past day are this same page.
/// The twin of `SubstancesScreen.kt`.
///
/// `showWeekOverview`: the dose day and the following morning, on the Journal clock.
struct DosesScreen: View {
    @Binding var segment: GooseJournalSegment
    let showWeekOverview: Bool

    @Environment(GooseAppModel.self) private var model

    init(segment: Binding<GooseJournalSegment> = .constant(.doses), showWeekOverview: Bool = false) {
        _segment = segment
        self.showWeekOverview = showWeekOverview
    }

    var body: some View {
        if showWeekOverview {
            GooseScreen(title: "Nights after doses", subtitle: nil, isRoot: false, dateStepper: false) {
                if let bundle = model.pageBundle { GooseSubstancesWeekView(bundle: bundle) } else { GooseLoadingLine(error: model.pageRead.error) }
            }
        } else {
            JournalDosesPage(segment: $segment)
        }
    }

    static func mergedLots(_ bundle: GooseSnapshotBundle, live: [InventoryLotStatus]?, v4: GooseGoldenSnapshotV4?) -> [InventoryLotStatus] {
        var merged = JournalPage.lots(bundle, live: live)
        var seen = Set(merged.map(\.id))
        if let v4Lots = v4?.vialBench?.lots {
            for card in v4Lots where seen.insert(card.id).inserted {
                merged.append(InventoryLotStatus(
                    id: card.id,
                    compoundId: card.compoundId,
                    label: card.label,
                    mode: card.mode,
                    remainingAmount: card.remainingAmount,
                    initialAmount: card.initialAmount,
                    unitLabel: card.unitLabel,
                    concentrationMgPerMl: card.concentrationMgPerMl,
                    remainingDoses: card.remainingDoses,
                    u100UnitsPerDose: card.u100UnitsPerDose,
                    expiresAtEpochSec: card.expiresAtEpochSec,
                    isExpired: card.isExpired,
                    isLow: card.isLow,
                    isEmpty: card.remainingAmount <= 0,
                    depletionDayIso: nil
                ))
            }
        }
        return merged
    }
}

// MARK: - Doses of a day

private struct JournalDosesPage: View {
    /// What the plot shows: the day, or that many days that end with it.
    enum Span: Int, CaseIterable {
        case day = 1, week = 7, month = 30, quarter = 90

        var id: String { String(rawValue) }
        var label: String { self == .day ? "Day" : GooseFormatter.counted(rawValue, "day") }
    }

    private struct SpanKey: Equatable {
        let span: Span
        let day: PkLocalDate
        let serial: Int
        let mode: GooseDataMode
        let isRead: Bool
    }

    @Binding var segment: GooseJournalSegment

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.openURL) private var openURL

    /// The compound the user put in the plot alone. A way of looking: it goes when the app closes or the day turns.
    @State private var chosen: String?
    @State private var span = Span.day
    /// The levels over several days, with what they are of. Nothing else than that is ever drawn under its name.
    @State private var spanned: (key: SpanKey, levels: RecoveryRead<JournalLevels>)?
    @State private var reads = JournalReads()
    @State private var showsAll = false
    @State private var choosesPlot = false

    var body: some View {
        let read = model.pageRead, bundle = read.bundle, failure = read.error
        let doses = bundle.map { JournalDoses($0, chosen: chosen) }
        let key = SpanKey(span: span, day: day, serial: model.bundleSerial, mode: model.mode, isRead: bundle != nil)
        GooseJournalPage(header: JournalHeader.of(model, navigator, strap, openURL), sectionsIdentifier: "screen.doses", tabs: {
            JournalTabs(segment: $segment)
        }, card: {
            if let failure {
                notLoaded(failure)
            } else if let bundle, !bundle.isPastDay {
                TodayDueNow(bundle: bundle)
            }
        }, figure: {
            figure(doses)
        }, plot: {
            plot(doses, key: key)
        }, active: [onBoard(doses)], comingUp: comingUp(doses), logged: logged(doses), undo: {
            JournalCanBeUndone()
        }, related: [plans(doses)])
        .task(id: key) { await readSpan(key, bundle) }
        .task(id: "\(day)|\(model.bundleSerial)|\(model.mode.rawValue)|\(bundle == nil)") {
            guard let bundle else { return }
            let next = await JournalReads.read(model, bundle, now: present)
            if !Task.isCancelled { reads = next }
        }
        .onChange(of: model.today) { chosen = nil }
        .onChange(of: day) { showsAll = false }
        .sheet(isPresented: $choosesPlot) {
            if let doses {
                JournalPlotSheet(doses: doses, choose: { id in
                    chosen = id
                    choosesPlot = false
                }, close: { choosesPlot = false })
                    .environment(\.gooseTheme, theme)
                    .preferredColorScheme(.dark)
            }
        }
        .gooseFocusLifecycle()
    }

    // MARK: The day

    private var day: PkLocalDate { model.pageDay }
    private var isToday: Bool { !model.showsPastDay }
    private var hasFailed: Bool { model.pageRead.error != nil }
    /// The present, also on a past day.
    private var present: Int64 { model.sessionSnapshot().epochSeconds }
    /// A bar while the day loads, a dash when it did not.
    private var waiting: GooseShown { hasFailed ? .missing(.notLoaded) : .loading }
    /// What was read for this day, or nothing yet.
    private var readNow: JournalReads? { reads.dayIso == day.description ? reads : nil }

    private func readSpan(_ key: SpanKey, _ bundle: GooseSnapshotBundle?) async {
        guard key.span != .day, let bundle else { return }
        let days = key.span.rawValue
        let read = await Task.detached { () -> RecoveryRead<JournalLevels> in
            do { return .done(try JournalLevels(bundle, days: days)) } catch { return .notLoaded }
        }.value
        if !Task.isCancelled { spanned = (key, read) }
    }

    // MARK: Card

    private func notLoaded(_ why: String) -> some View {
        let again = GooseSheetButton(action: GooseAction(label: "Try again") { model.refresh() }, kind: .main)
        let back = GooseSheetButton(action: GooseAction(label: "Go to today") { model.resetPage() }, kind: .secondary)
        return GooseCard(title: GooseFormatter.dayDidNotLoad(day, today: model.today),
                         lines: [isToday ? why : "Goose could not read this day from the phone. Other days still work."],
                         buttons: isToday ? [again] : [back, again],
                         saved: [isToday ? nil : JournalDoses.alsoDue(model.presentBundle, by: present)].compactMap { $0 })
    }

    // MARK: Figure

    private func figure(_ doses: JournalDoses?) -> some View {
        let figure = doses?.figure ?? JournalFigure(label: "Level at bed", shown: waiting,
                                                    supporting: hasFailed ? nil : .reading(label: "", shown: .loading, line: nil))
        return VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            GooseFigure(shown: figure.shown, label: figure.label, status: figure.status.map { (text: $0, tone: .middle) }, size: .medium,
                        supporting: figure.supporting)
            // What stands there and nobody gave: the weight behind a level of alcohol, and the bedtime.
            if let doses {
                if let weight = doses.weightAssumed { GooseText(weight, role: .detail) }
                if doses.isBedAssumed { AssumedBedtimeLine(bed: doses.bed, zone: doses.zone, canBeSet: doses.isToday) }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("doses.figure")
    }

    // MARK: Plot

    private func plot(_ doses: JournalDoses?, key: SpanKey) -> some View {
        let read = spanned.flatMap { $0.key == key ? $0.levels : nil } ?? .loading
        let levels: JournalLevels? = span == .day ? doses?.levels : read.answer
        let didNotLoad = hasFailed || span != .day && read.hasFailed
        let drawn = levels.flatMap { levels in doses?.plot(levels, atBed: readNow?.atBed.answer) }
        let zone = doses?.zone ?? .timeZone(model.sessionSnapshot().zone)
        let first = day.plusDays(-Int64(span.rawValue - 1))
        let isWaiting = levels == nil && !didNotLoad
        return VStack(alignment: .leading, spacing: GooseSpacing.s16) {
            edgeToEdge {
                GooseLevelPlot(curves: drawn?.curves ?? [], others: drawn?.others ?? [],
                               start: levels?.start ?? DoseDueSlots.logicalDayWindow(first, zone: zone).start,
                               end: levels?.end ?? DoseDueSlots.logicalDayWindow(day, zone: zone).end,
                               zone: zone, now: isToday ? doses?.now : present, bed: span == .day ? doses?.bedBeam : nil, height: 226,
                               emptyReason: didNotLoad ? .notLoaded : .notLogged, loading: isWaiting,
                               loadingText: doses == nil ? GooseFormatter.loading(day, today: model.today) : nil, ownUnit: drawn?.ownUnit ?? false)
            }
            .accessibilityIdentifier("doses.river")
            VStack(alignment: .leading, spacing: 0) {
                GooseChoice(options: Span.allCases.map { GooseChoiceOption(id: $0.id, label: $0.label) }, selected: span.id, layout: .range) { id in
                    if let next = Int(id).flatMap(Span.init(rawValue:)) { span = next }
                }
                .accessibilityIdentifier("doses.span")
                if let doses, doses.inPlot.count > 1 {
                    GooseListRow(title: "In the plot", detail: doses.chosen.map { GooseFormatter.onlyInPlot($0.curve.name) },
                                 kind: .link(doses.chosen == nil ? GooseFormatter.inPlot(doses.drawnCount, of: doses.inPlot.count) : nil)) {
                        choosesPlot = true
                    }
                    .accessibilityIdentifier("doses.inThePlot")
                }
            }
        }
    }

    // MARK: On board

    private func onBoard(_ doses: JournalDoses?) -> GooseSection {
        guard let doses else {
            return GooseSection("On board") { GooseListRow(title: "Levels", kind: .reading(waiting)) }
        }
        let title = doses.isToday ? "On board" : GooseFormatter.onBoardAt(doses.bed, zone: doses.zone)
        let atBed = readNow?.atBed ?? .loading
        if !doses.isToday, atBed.answer == nil {
            return GooseSection(title) { GooseListRow(title: "Levels", kind: .reading(atBed.hasFailed ? .missing(.notLoaded) : .loading)) }
        }
        let lanes = doses.lanes(atBed: atBed.answer), shown = showsAll ? lanes : Array(lanes.prefix(JournalDoses.first))
        return GooseSection(title, count: lanes.isEmpty ? nil : lanes.count) {
            GooseListRow(title: "Body response", kind: .link("HRV, heart rate, sleep")) { navigator?.open(.dosesOverlay) }
                .accessibilityIdentifier("doses.bodyResponse")
        } note: {
            if let almostGone = doses.almostGone(atBed: atBed.answer) { GooseText(almostGone, role: .detail) }
        } above: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                if lanes.isEmpty {
                    GooseText(doses.isToday ? "Nothing is on board." : "Nothing was on board then.", role: .body)
                        .accessibilityIdentifier("doses.empty")
                } else {
                    edgeToEdge {
                        VStack(alignment: .leading, spacing: GooseSpacing.s24) {
                            ForEach(shown) { lane in
                                strip(lane, doses: doses, isLast: lane.id == shown.last?.id,
                                      rowIdentifier: lane.id == shown.first?.id ? "doses.firstCompound" : "doses.card.\(lane.id)")
                            }
                        }
                    }
                    if lanes.count > shown.count {
                        GooseButton(label: GooseFormatter.showMore(lanes.count - shown.count), kind: .quiet) { showsAll = true }
                    }
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("doses.onBoard")
        }
    }

    /// A share of its strongest phase is no amount, so such a compound has its row and no strip.
    @ViewBuilder private func strip(_ lane: JournalLane, doses: JournalDoses, isLast: Bool, rowIdentifier: String) -> some View {
        if let level = lane.level {
            GooseLane(mark: lane.mark, name: lane.name, shown: lane.shown, detail: lane.detail, measure: level.curve.measure, points: level.curve.points,
                      start: doses.levels.start, end: doses.levels.end, zone: doses.zone, now: doses.isToday ? doses.now : present, bed: doses.bedBeam,
                      showsTimes: isLast, rowIdentifier: rowIdentifier) { open(lane.id) }
        } else {
            GooseListRow(title: lane.name, detail: lane.detail, mark: lane.mark, kind: .value(lane.shown)) { open(lane.id) }
                .accessibilityIdentifier(rowIdentifier)
                .padding(.horizontal, GooseSpacing.pageMargin)
        }
    }

    private func open(_ compoundId: String, dose: String? = nil) { navigator?.path.append(DoseRoute(compoundId: compoundId, doseId: dose)) }

    // MARK: Coming up

    /// Only on today: what a past day still had to come is in its list of taken, skipped and missed doses.
    private func comingUp(_ doses: JournalDoses?) -> [GooseSection] {
        guard let doses, doses.isToday else { return [] }
        guard let coming = readNow?.comingUp else {
            return [GooseSection("Coming up") { GooseListRow(title: "Doses", kind: .reading(.loading)) }]
        }
        guard !coming.isEmpty else { return [] }
        return [GooseSection("Coming up", count: coming.count) {
            ForEach(coming) { next in
                GooseListRow(title: next.title, detail: GooseFormatter.comingUp(next.at, now: doses.now, zone: doses.zone, today: doses.day),
                             mark: next.compoundId.map { RecoveryBoard.mark($0, doses.bundle) }, kind: .value(.value(next.shown))) { open(next, doses.bundle) }
                    .accessibilityIdentifier("doses.comingUp.\(next.id)")
            }
        }]
    }

    /// One dose of today opens on the Log sheet, for its own slot: taking it early is a step of its own. Any other opens what plans it.
    private func open(_ next: JournalComing, _ bundle: GooseSnapshotBundle) {
        if let slot = next.slot {
            let record = bundle.inputs.today.schedules.first { $0.id == slot.scheduleId }, step = record?.steps.first { $0.stepIndex == slot.stepIndex }
            navigator?.modal = .capture(GooseCaptureRequest(target: .present(bundle.mode), mode: .dose, missed: GooseMissedSlot(
                slot: slot, route: step?.route ?? record?.route, formulation: step?.formulation ?? record?.formulation, programId: record?.programId)))
        } else if let programId = next.programId, bundle.substances.programs.contains(where: { $0.id == programId }) {
            navigator?.open(.stackDetail(programId: programId))
        } else if let compoundId = next.compoundId {
            open(compoundId)
        } else {
            navigator?.modal = .schedule(.list)
        }
    }

    // MARK: Logged

    private func logged(_ doses: JournalDoses?) -> [GooseSection] {
        guard let doses else { return [GooseSection("Taken") { GooseListRow(title: "Doses", kind: .reading(waiting)) }] }
        let read = readNow?.slots ?? .loading, slots = read.answer ?? []
        var sections: [GooseSection] = []
        // A day whose slots are not read says nothing of them, and a read that failed says so.
        if read.hasFailed { sections.append(GooseSection("Missed") { GooseListRow(title: "Doses", kind: .reading(.missing(.notLoaded))) }) }
        let missed = slots.filter { $0.result == .missed }, skipped = slots.filter { $0.result == .skipped }
        if !missed.isEmpty { sections.append(self.missed(missed, doses)) }
        if !skipped.isEmpty {
            sections.append(GooseSection("Skipped", count: skipped.count) { ForEach(skipped, id: \.slotKey) { wasDue($0, "Skipped", tone: .none, doses) } })
        }
        sections.append(taken(doses, late: Dictionary(slots.filter { $0.result == .takenLate }.compactMap { slot in slot.doseId.map { ($0, slot) } },
                                                      uniquingKeysWith: { one, _ in one })))
        return sections
    }

    /// One missed dose has the button under it. Several have one each, so that nobody has to guess which is logged.
    private func missed(_ slots: [DaySlot], _ doses: JournalDoses) -> GooseSection {
        GooseSection("Missed", count: slots.count) {
            ForEach(slots, id: \.slotKey) { slot in
                wasDue(slot, "Missed", tone: .middle, doses, log: slots.count > 1 ? { log(slot, doses.bundle) } : nil)
            }
        } below: {
            if slots.count == 1 {
                GooseButton(label: "Log the missed dose", kind: .secondary, enabled: !model.writing) { log(slots[0], doses.bundle) }
                    .accessibilityIdentifier("doses.logMissed")
            }
        }
    }

    private func wasDue(_ slot: DaySlot, _ word: String, tone: GooseTone, _ doses: JournalDoses, log: (() -> Void)? = nil) -> some View {
        let customs = doses.bundle.inputs.today.customCompounds
        let amount = GooseFormatter.amount(slot.amount, unit: slot.unit), name = GooseSnapshotStore.compoundName(slot.compoundId, customs: customs)
        return GooseListRow(title: name, detail: GooseFormatter.dueRow(slot.dueAtSec, amount: amount, zone: doses.zone), detailAmount: amount,
                            mark: RecoveryBoard.mark(slot.compoundId, doses.bundle), kind: .fact(word, tone: tone),
                            action: log.map { log in GooseAction(label: "Log", spoken: "Log \(name)", enabled: !model.writing) { log() } })
            .accessibilityIdentifier("doses.slot.\(slot.slotKey)")
    }

    /// Opens the Log sheet for that day, with what its program says of the dose. The time stays empty there.
    private func log(_ slot: DaySlot, _ bundle: GooseSnapshotBundle) {
        let target = isToday ? GooseEntryTarget.present(bundle.mode)
            : GooseEntryTarget(source: bundle.mode, pastDay: day, zone: GooseEntryTime.fixedZone(bundle.mode))
        let evidence = model.presentBundle ?? bundle
        let missed = GooseMissedSlot.due(on: day, in: evidence, nowSec: evidence.today.nowEpochSec).first { $0.slot.slotKey == slot.slotKey }
        navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .dose, missed: missed))
    }

    private func taken(_ doses: JournalDoses, late: [String: DaySlot]) -> GooseSection {
        let all = doses.taken
        return GooseSection("Taken", count: all.isEmpty ? nil : all.count) {
            ForEach(all, id: \.id) { row($0, doses, late: late[$0.id]) }
        } above: {
            if all.isEmpty {
                GooseEmptyState(title: doses.isToday ? "No doses today" : "No doses that day", sentence: "What you log or take shows here.",
                                button: GooseAction(label: "Log dose", enabled: !model.writing) {
                                    let target = doses.isToday ? GooseEntryTarget.present(doses.bundle.mode)
                                        : GooseEntryTarget(source: doses.bundle.mode, pastDay: day, zone: GooseEntryTime.fixedZone(doses.bundle.mode))
                                    navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .dose))
                                })
                    .accessibilityIdentifier("doses.none")
            }
        } below: {
            if doses.isToday, let last = doses.last { DosesRepeatRow(last: last, bundle: doses.bundle) }
        }
    }

    private func row(_ dose: GooseDoseRecord, _ doses: JournalDoses, late: DaySlot?) -> some View {
        let id = JournalPage.canonical(dose.compoundId), amount = JournalPage.amount(dose)
        let hasCurve = doses.bundle.compounds.spec(id).map(GoosePkSampling.isDrawn) ?? false
        let labelZone = PkZone.timeZone(doses.bundle.timeZone)
        let detail = late.map { GooseFormatter.lateDose(taken: dose.takenAtEpochSec, due: $0.dueAtSec, amount: amount,
                                                       zone: labelZone, loggedOffsetSec: dose.utcOffsetSeconds) }
            ?? GooseFormatter.takenDetail(dose.takenAtEpochSec, route: dose.route, hasVial: dose.lotId != nil, hasCurve: hasCurve, zone: labelZone,
                                          loggedOffsetSec: dose.utcOffsetSeconds)
        let isUnreadable = dose.unreadable == true
        return GooseListRow(title: GooseSnapshotStore.compoundName(id, customs: doses.bundle.inputs.today.customCompounds), detail: detail, detailAmount: late == nil ? nil : amount,
                            mark: RecoveryBoard.mark(id, doses.bundle),
                            kind: late != nil ? .link(GooseDoseMark.takenLate.text) : .value(isUnreadable ? .missing(.notLoaded) : .value(amount))) {
            open(id, dose: dose.id)
        }
        .accessibilityIdentifier("doses.taken.\(dose.id)")
    }

    // MARK: Related

    /// The pages of the plan and the supply. They open also while the day loads, and then say nothing of it.
    private func plans(_ doses: JournalDoses?) -> GooseSection {
        let bundle = doses?.bundle, reads = readNow
        return GooseSection("Plans and supply") {
            GooseListRow(title: "Schedule", kind: .link(doses.flatMap { schedule($0) })) { navigator?.modal = .schedule(.list) }
                .accessibilityIdentifier("doses.manageSchedules")
            GooseListRow(title: "Programs", kind: .link(reads?.programsRunning.map { $0 == 0 ? "None" : GooseFormatter.running($0) })) {
                navigator?.path.append(ProgramsRoute())
            }
            .accessibilityIdentifier("doses.programs.open")
            GooseListRow(title: "Vials", kind: .link(doses.map { doses in
                let open = VialRule.inUse(doses.bundle.vials, atSec: doses.now, zone: doses.zone).open.count
                return open == 0 ? "None" : GooseFormatter.inUse(open)
            })) { navigator?.path.append(VialsRoute()) }
                .accessibilityIdentifier("doses.vialBench")
            GooseListRow(title: "Recipes", kind: .link(bundle.map { Self.count($0.substances.stackRecipes.count) })) { navigator?.open(.stackRecipes) }
                .accessibilityIdentifier("doses.nav.recipes")
            GooseListRow(title: "Calendar", kind: .link(bundle.flatMap { calendar($0) })) { navigator?.open(.dosesCalendar) }
                .accessibilityIdentifier("doses.calendar")
            GooseListRow(title: "Nights after doses", kind: .link()) { navigator?.open(.substancesWeek) }
                .accessibilityIdentifier("doses.nav.week")
            GooseListRow(title: "Blood markers", kind: reads?.bloodMarkers.hasFailed == true ? .value(.missing(.notLoaded))
                             : .link(reads?.bloodMarkers.answer.map { Self.count($0) })) { navigator?.open(.bloodworkVault) }
                .accessibilityIdentifier("doses.nav.biomarkers")
        }
    }

    private static func count(_ count: Int) -> String { count == 0 ? "None" : String(count) }

    private func schedule(_ doses: JournalDoses) -> String? {
        let due = doses.bundle.today.dueCounts.due
        if doses.isToday, due > 0 { return GooseFormatter.dosesDue(due) }
        guard let coming = readNow?.comingUp else { return nil }
        return coming.first.map { GooseFormatter.nextRow($0.at, zone: doses.zone, today: DoseDueSlots.logicalDay(nowSec: present, zone: doses.zone)) } ?? "None"
    }

    /// The core's share of the last 28 days. For fewer than four doses it gives none, and then both counts stand there.
    private func calendar(_ bundle: GooseSnapshotBundle) -> String? {
        let summary = bundle.adherenceSummary, days = 28
        guard let today = PkLocalDate(iso: bundle.today.dayIso) else { return nil }
        let first = today.plusDays(-Int64(days - 1)).description
        // One of today still to be taken counts once the day is over.
        let counted = summary.days.filter { $0.dayIso >= first && $0.dayIso <= today.description }
        let taken = counted.reduce(0) { $0 + $1.takenCount }
        let due = counted.reduce(0) { $0 + ($1.dayIso == today.description ? $1.takenCount : $1.dueCount) }
        guard summary.adherence28dPct != nil || due > 0 else { return "None" }
        return GooseFormatter.takenIn(days: days, taken: taken, due: due, percent: summary.adherence28dPct)
    }
}

// MARK: - A bedtime nobody set

/// `Assumes bed at 23:00`, and the way to set it. Only on today: the sleep planner plans the night to come, so nothing there changes a day
/// that is over. Journal, the page of a compound and Today say it with this line.
struct AssumedBedtimeLine: View {
    let bed: Int64
    let zone: PkZone
    let canBeSet: Bool

    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            GooseText(GooseFormatter.assumesBedtime(bed, zone: zone), role: .detail)
            if canBeSet {
                GooseButton(label: GooseFormatter.setBedtimeButton, kind: .quiet, opensPage: true) { navigator?.open(.sleepHistoryAndPlanner) }
                    .accessibilityIdentifier("bedtime.set")
            }
        }
    }
}

// MARK: - In the plot

/// The sheet that only chooses: all together, or one compound with a curve on this day.
private struct JournalPlotSheet: View {
    let doses: JournalDoses
    let choose: (String?) -> Void
    let close: () -> Void

    var body: some View {
        GooseSheet(title: "In the plot", dismiss: close) {
            GooseRows(inSheet: true) {
                GooseListRow(title: "All together",
                             detail: doses.drawnCount == GooseLevelChoice.most ? "Four at once, each as a share of its own peak" : "Each as a share of its own peak",
                             kind: .pick(chosen: doses.chosen == nil), inSheet: true) { choose(nil) }
                ForEach(doses.inPlot) { level in
                    let moment = doses.isToday ? doses.now : doses.bed
                    GooseListRow(title: level.curve.name, detail: doses.levels.shown(level.id, at: moment).map {
                        doses.isToday ? GooseFormatter.levelNow($0) : GooseFormatter.levelAt($0, moment: moment, zone: doses.zone)
                    }, note: doses.whyNotDrawn(level), mark: level.curve.mark, kind: .pick(chosen: doses.chosen?.id == level.id), inSheet: true) {
                        choose(level.id)
                    }
                }
            }
        } footer: {
            EmptyView()
        }
        .accessibilityIdentifier("screen.inThePlot")
    }
}

// MARK: - Log again

/// "Log 120 mg Caffeine again", and under it what else that records. One tap stores the dose that the button names, at the moment of the
/// tap. It never copies the site, the vial or the meal of the last one, because the page does not show them.
struct DosesRepeatRow: View {
    let last: GooseDoseRecord
    let bundle: GooseSnapshotBundle

    @Environment(GooseAppModel.self) private var model
    @State private var request = Request()

    /// The rendered button owns one request. A confirmed save consumes it even when a
    /// tied timestamp leaves the same dose last. An uncertain retry keeps its key.
    struct Request {
        let id = "repeat-\(UUID().uuidString.lowercased())"
        private(set) var working = false
        private(set) var problem: String?

        @MainActor
        mutating func begin(_ offered: String, submit: @MainActor () -> GooseWrite?) -> GooseWrite? {
            guard offered == id, !working, let write = submit() else { return nil }
            working = true
            problem = nil
            return write
        }

        mutating func finish(_ offered: String, result: GooseWriteResult) {
            guard offered == id, working else { return }
            switch result {
            case .saved: self = Request()
            case .failed(let message), .partial(let message):
                working = false
                problem = message
            }
        }
    }

    var body: some View {
        let offered = request.id, made = built(), commit = try? made.get()
        let context = GooseCaptureWriteContext.bind(target: .present(bundle.mode), model: model)
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            GooseButton(label: GooseFormatter.logAgainButton(JournalPage.amount(last), compound: name), kind: .secondary,
                        enabled: commit != nil && context != nil && !model.writing, working: request.working) {
                if let context { log(offered, context: context) }
            }
            .accessibilityIdentifier("doses.repeat")
            if let problem = request.problem {
                GooseProblemLine(text: problem)
            } else {
                VStack(spacing: GooseSpacing.s4) {
                    ForEach(Self.lines(last, made: made, in: bundle), id: \.self) { GooseText($0, role: .detail).multilineTextAlignment(.center) }
                }
                .frame(maxWidth: .infinity)
            }
        }
        .onChange(of: last.id) { request = Request() }
        .onChange(of: model.sources.modeGeneration) { request = Request() }
        .onDisappear {
            // Scrolling a pending or uncertain save out of view must not turn a retry into a new dose.
            if !request.working && request.problem == nil { request = Request() }
        }
    }

    private var name: String {
        bundle.compounds.spec(last.compoundId)?.name ?? GooseSnapshotStore.compoundName(last.compoundId, customs: bundle.inputs.today.customCompounds)
    }

    private func built() -> Result<PendingDoseCommit, PendingDoseBlockedError> {
        Self.build(last, requestId: request.id, compounds: bundle.compounds, nowEpochSec: model.sessionSnapshot().epochSeconds, timeZone: bundle.timeZone)
    }

    private func log(_ offered: String, context: GooseCaptureWriteContext) {
        guard context.storesId == bundle.storesId, context.currentBundle(in: model) != nil,
              let commit = try? built().get(),
              let write = request.begin(offered, submit: {
                  model.commitPendingDose(commit, source: bundle.mode, allowsToday: true)
              }) else { return }
        Task {
            let result = await write.value
            request.finish(offered, result: result)
        }
    }

    /// What the tap records besides the dose on the button, and what it keeps that is not usual, by the core's own line. When the core
    /// would not store it, why.
    static func lines(_ last: GooseDoseRecord, made: Result<PendingDoseCommit, PendingDoseBlockedError>, in bundle: GooseSnapshotBundle?) -> [String] {
        switch made {
        case .success(let commit):
            // The first line of the core names the dose again, and the button has that.
            return [GooseFormatter.logAgainLine(commit.draft.route)] + (commit.alsoSaved.isEmpty ? [] : PendingDoseCommit.savedLines([commit]).suffix(1))
        case .failure(let blocked): return [QuickLogRefusal(blocked).message]
        }
    }

    /// The repeat of `last` as the core would store it now, or why it would not.
    static func build(_ last: GooseDoseRecord, requestId: String, compounds: GooseCompoundResolver, nowEpochSec: Int64,
                      timeZone: TimeZone) -> Result<PendingDoseCommit, PendingDoseBlockedError> {
        let spec = compounds.spec(last.compoundId)
        let isUnknown = last.doseUnknown == true || last.amount <= 0
        let draft = PendingDoseDraft(
            requestId: requestId,
            compoundId: spec?.id ?? last.compoundId,
            compoundName: spec?.name ?? GooseSnapshotStore.compoundName(last.compoundId, customs: compounds.customCompounds),
            amount: isUnknown ? .unrecorded : .known(value: last.amount, unit: last.unit),
            route: last.route ?? spec?.defaultRoute ?? .oral,
            formulation: last.formulation ?? spec?.defaultFormulation ?? .immediateRelease,
            overrideHalfLifeHours: last.overrideHalfLifeHours,
            zoneId: timeZone.identifier
        )
        return PendingDoseCommit.make(draft, lots: [], nowMs: nowEpochSec * 1_000, zone: .timeZone(timeZone), customCompounds: compounds.customCompounds)
    }
}

// MARK: - Can be undone

/// Every tap of the last 15 minutes that can be taken back, by the core's own list, so it is the same after the app was closed. A meal that
/// was removed stands beside them: its Undo is the strap store's.
struct JournalCanBeUndone: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @State private var operations: [UndoableOperation] = []
    /// Why the last Undo here did not work.
    @State private var problem: String?

    var body: some View {
        TimelineView(.everyMinute) { _ in
            let sample = model.sessionSnapshot(), now = sample.epochSeconds, zone = PkZone.timeZone(sample.zone)
            let items = operations.compactMap { JournalUndo.item($0, now: now, zone: zone) } + meals(at: sample.instant).map { meal in
                GooseUndoItem(id: meal.id, title: meal.label, detail: GooseFormatter.time(Int64(meal.at.timeIntervalSince1970), zone: zone),
                              minutesLeft: max(1, Int((GooseAppModel.undoWindow - sample.instant.timeIntervalSince(meal.at)) / 60) + 1))
            }
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                GooseUndoList(items: items) { undo($0) }
                if !items.isEmpty {
                    if model.visibleWriteError != nil {
                        GooseWriteErrorLine()
                    } else if let problem {
                        GooseProblemLine(text: problem)
                            .accessibilityIdentifier("write.error")
                    }
                }
            }
        }
        .onChange(of: model.mode) { problem = nil }
        .task(id: "\(model.bundleSerial)|\(model.mode.rawValue)") {
            // A fixture has no store, and one that cannot be read has nothing to offer: a list from memory could undo the wrong tap.
            operations = model.isFixtureLaunch ? [] : (try? await model.undoable()) ?? []
        }
    }

    private func meals(at time: Date) -> [GooseUndoReceipt] { model.liveReceipts(at: time).filter { $0.mealRemovalId != nil } }

    private func undo(_ id: String) {
        guard !model.writing else { return }
        problem = nil
        if let operation = operations.first(where: { $0.id == id }) {
            run(model.undo(operation), title: JournalUndo.undone(operation))
        } else if let meal = meals(at: model.sessionNow()).first(where: { $0.id == id }) {
            run(model.undo(meal, within: GooseAppModel.undoWindow), title: GooseFormatter.undone(deleted: ""))
        }
    }

    private func run(_ write: GooseWrite?, title: String) {
        guard let write else { return }
        Task {
            switch await write.value {
            case .saved: notices?.show(title: title)
            case .failed(let message), .partial(let message): problem = message
            }
        }
    }
}

/// The words of one row of "Can be undone", from what the core says the tap was (`UndoOperation.kind`).
enum JournalUndo {
    static func item(_ operation: UndoableOperation, now: Int64, zone: PkZone) -> GooseUndoItem? {
        let left = operation.endsAtMs - now * 1_000
        guard left > 0 else { return nil }
        return GooseUndoItem(id: operation.id, title: title(operation, zone: zone), detail: GooseFormatter.time(operation.madeAtMs / 1_000, zone: zone),
                             minutesLeft: Int((left + 59_999) / 60_000))
    }

    private static func act(_ operation: UndoableOperation) -> String { operation.kind.split(separator: ".").last.map(String.init) ?? "" }

    /// What the tap did.
    static func title(_ operation: UndoableOperation, zone: PkZone) -> String {
        let doses = operation.counts["doses"] ?? 1
        switch act(operation) {
        case "deleted": return operation.kind.hasPrefix("program") ? GooseFormatter.deletedProgram(operation.name) : GooseFormatter.deleted(operation.name)
        case "skipped": return GooseFormatter.skippedDoses(doses)
        case "logged", "taken":
            return doses == 1 && !operation.name.isEmpty ? GooseFormatter.doseLogged(operation.name)
                : GooseFormatter.tookDoses(doses, moment: operation.madeAtMs / 1_000, zone: zone)
        default: return GooseFormatter.savedNotice(operation.name)
        }
    }

    /// After it was taken back.
    static func undone(_ operation: UndoableOperation) -> String {
        let names = Array(repeating: operation.name, count: max(operation.counts["doses"] ?? 1, 1))
        switch act(operation) {
        case "deleted": return GooseFormatter.undone(deleted: operation.name)
        case "skipped", "taken": return GooseFormatter.undone(due: names)
        case "changed", "keptApart": return GooseFormatter.undone(changed: operation.name)
        default: return GooseFormatter.undone(added: names, areDoses: operation.kind.hasPrefix("dose"))
        }
    }
}

// MARK: - Nights after doses, the old page

/// `PkOverlapNotes`: timing windows rendered as `.windowSpan` micro-tracks with 1-tap disclosure & focus sync. They stood on Journal,
/// Doses, and stay on this old page until area 1 of F4 rebuilds it.
private struct DosesOverlaps: View {
    let overlaps: [SubstancesSnapshot.Overlap]
    let windowStartEpochSec: Int64
    let windowEndEpochSec: Int64
    let nowEpochSec: Int64
    let compoundSlots: [String: Int]
    let timeZone: TimeZone

    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?

    static func key(_ o: SubstancesSnapshot.Overlap) -> String {
        "\(o.kind)|\(o.compoundIds.joined(separator: ","))|\(o.startEpochSec)|\(o.endEpochSec)"
    }

    var body: some View {
        if !overlaps.isEmpty {
            let keyed = overlaps.keyed(by: Self.key)
            let spanSec = Double(max(1, windowEndEpochSec - windowStartEpochSec))
            let nowFrac: Double? = (windowStartEpochSec...windowEndEpochSec).contains(nowEpochSec)
                ? Double(nowEpochSec - windowStartEpochSec) / spanSec : nil
            let hasActive = overlaps.contains { $0.startEpochSec <= nowEpochSec && nowEpochSec <= $0.endEpochSec }
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                GooseNumeral(value: "Overlaps", unit: nil,
                             type: .cardTitle(primary: "Overlaps", secondary: "\(overlaps.count) \(overlaps.count == 1 ? "window" : "windows")"),
                             spoken: "Overlaps, \(overlaps.count)")
                GooseSurface(tier: .slab, wash: hasActive ? .active(.signalWarning) : .none, cornerMark: false) {
                    GooseRow<EmptyView, EmptyView>.group(keyed.map(\.id)) { itemId in
                        let row = keyed.first { $0.id == itemId }!.row
                        let startFrac = min(1, max(0, Double(row.startEpochSec - windowStartEpochSec) / spanSec))
                        let endFrac = min(1, max(startFrac, Double(row.endEpochSec - windowStartEpochSec) / spanSec))
                        let active = row.startEpochSec <= nowEpochSec && nowEpochSec <= row.endEpochSec
                        let primaryCompound = row.compoundIds.first
                        let tint = primaryCompound.map { JournalPage.role($0, slots: compoundSlots) }
                            ?? GooseSeriesTint(role: active ? .signalWarning : .coreFocus)
                        let overlapSpan = row.startEpochSec...row.endEpochSec
                        let isFocused = navigator?.focus.focusedSpan == overlapSpan
                        GooseRow(model: RowSpec(
                            title: row.headline,
                            subtitle: "\(GooseFormat.clock24(row.startEpochSec, timeZone))–\(GooseFormat.clock24(row.endEpochSec, timeZone))",
                            accessory: .disclosure(isFocused),
                            action: navigator != nil ? CoreAction("doses.overlap.\(itemId)", row.headline) : nil,
                            accent: tint,
                            microTrack: .windowSpan(startFraction: startFrac, endFraction: endFrac,
                                                    nowFraction: nowFrac, signal: tint),
                            disclosureDetail: "\(row.detail)\n\(row.citation)"
                        )) { EmptyView() } trailing: { EmptyView() } send: { _ in
                            navigator?.focusOverlap(compoundId: primaryCompound, span: overlapSpan, from: .journal)
                        }
                    }
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("doses.overlaps")
        }
    }
}

/// A logical dose day and the following morning always occupy the same row.
struct GooseSubstancesWeekView: View {
    let bundle: GooseSnapshotBundle
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @State private var span = DoseSpan.week
    @State private var hrv = false

    var body: some View {
        let compound = navigator?.focus.focusedCompoundId
        TrendLoad(read: {
            try await nightsAfterDoses(.init(input: bundle.trendInput, window: span, compoundId: compound))
        }) { read in
            let lane: GooseTrendLane = hrv ? .hrv : .recovery
            let values = read.entries.map { hrv ? $0.outcome?.hrvMs : $0.outcome?.recoveryPct }
            let rows = read.entries.enumerated().map { i, entry in
                let note = !read.comparisonsAvailable ? "Not loaded" : entry.pending ? "Pending" :
                    entry.excluded ? "Left out" : values[i] == nil ? "No reading" : "Morning after"
                return TrendFact(GooseFormat.isoDay(entry.doseDay), GooseTrendLaneWords.value(values[i], lane),
                                 note: "\(entry.doses.count) doses · \(note) · \(GooseFormat.isoDay(entry.nightDay))")
            }
            let doses = read.entries.reversed().flatMap { entry in
                entry.doses.map { TrendFact(TrendsCompoundColors.name($0.compoundId), $0.amountText,
                                            note: GooseFormat.isoDay(entry.doseDay)) }
            }
            let plot = TrendPlot(GooseTrendLaneWords.label(lane) + " the morning after", unit: GooseTrendLaneWords.unit(lane),
                                 values: values, note: "\(values.compactMap { $0 }.count) nights scored")
            DoseWeekPage(read: .init(days: span.rawValue, outcomes: plot, rows: rows, doses: doses)) { intent in
                switch intent {
                case .window(let days): span = days == 7 ? .week : .month
                case .measurement: hrv.toggle()
                case .levels: navigator?.open(.dosesOverlay)
                }
            }
            DosesOverlaps(overlaps: bundle.substances.overlaps, windowStartEpochSec: bundle.today.streamWindowStartEpochSec,
                          windowEndEpochSec: bundle.today.streamWindowEndEpochSec, nowEpochSec: bundle.today.nowEpochSec,
                          compoundSlots: bundle.compoundSlots, timeZone: bundle.timeZone)
        }.id("\(model.bundleSerial)|\(bundle.trends.endDayIso)|\(span)|\(compound ?? "")")
        .accessibilityIdentifier("screen.substancesWeek")
    }
}

/// The shorter intraday snapshots remain available to secondary composite fixtures.
struct DosesOverlayScreen: View {
    enum Window: String, CaseIterable, Identifiable {
        case hours24 = "24 h"
        case days7 = "7 d"
        case days21 = "21 d"
        case days30 = "30 d"
        case days90 = "90 d"
        var id: Self { self }
        var label: String {
            switch self {
            case .hours24: "24 h"
            case .days7: "7 d"
            case .days21: "21 d"
            case .days30: "30 d"
            case .days90: "90 d"
            }
        }
        var durationSec: Int64 {
            switch self {
            case .hours24: 86_400
            case .days7: 7 * 86_400
            case .days21: 21 * 86_400
            case .days30: 30 * 86_400
            case .days90: 90 * 86_400
            }
        }
    }
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseTheme) private var theme
    @State private var span: ExposureSpan
    @State private var compound: String?
    @State private var hrv = true

    init(initialWindow: Window = .days30) {
        _span = State(initialValue: initialWindow == .days90 ? .quarter : .month)
    }

    var body: some View {
        GooseScreen(title: "Levels against measurements", isRoot: false) {
            if let bundle = model.pageBundle {
                let ids = TrendsHistory.compoundIds(bundle: bundle)
                let selected = navigator?.focus.focusedCompoundId ?? compound ?? ids.first
                let input = bundle.trendInput
                TrendLoad(read: { () async throws -> ExposureRead? in
                    guard let selected else { return nil }
                    return try await levelsAgainstMeasurements(.init(input: input, window: span, compoundId: selected))
                }) { result in
                    LevelsPage(read: projection(result, ids: ids, input: input, roles: TrendsHistory.roles(model: model, bundle: bundle))) { intent in
                        switch intent {
                        case .window(let n): span = n == 30 ? .month : .quarter
                        case .compound(let id):
                            compound = id
                            navigator?.focusCompound(id, from: .journal)
                        case .measurement: hrv.toggle()
                        case .aligned: navigator?.open(.instrument(.alignedNights))
                        case .week: navigator?.open(.substancesWeek)
                        }
                    }
                    if let selected {
                        DoseNightsDistribution(bundle: bundle, roles: TrendsHistory.roles(model: model, bundle: bundle), selected: selected)
                    }
                }.id("\(model.bundleSerial)|\(input.endDayIso)|\(span)|\(selected ?? "")")
            } else { GooseLoadingLine(error: model.pageRead.error) }
        }.accessibilityIdentifier("screen.dosesOverlay")
    }

    private func projection(_ read: ExposureRead?, ids: [String], input: TrendsInputs, roles: [String: GooseSeriesTint]) -> GooseScreens.ExposureRead {
        var plots: [TrendPlot] = []
        var rows: [TrendFact] = []
        if let read, let summary = read.summary, !summary.days.isEmpty {
            let resolver = GooseCompoundResolver(customCompounds: input.customCompounds, compoundOverrides: input.compoundOverrides)
            let levels = summary.days.map { resolver.doseUnitLevel($0.pkMeanCanonical, compoundId: read.compoundId) }
            let values = levels.map { $0?.value }
            plots.append(.init(TrendsCompoundColors.name(read.compoundId), unit: levels.first.flatMap { $0?.unitLabel } ?? "",
                               values: values, line: values, note: "Estimated daily mean", tint: theme.color(TrendsCompoundColors.role(read.compoundId, in: roles))))
            let lane: GooseTrendLane = hrv ? .hrv : .restingHr
            let readings = summary.days.map { hrv ? $0.hrvMs : $0.restingHrBpm }
            plots.append(.init(GooseTrendLaneWords.label(lane), unit: GooseTrendLaneWords.unit(lane),
                               values: readings, note: "\(readings.compactMap { $0 }.count) days measured"))
            let before = hrv ? summary.preStartHrvDays : summary.preStartRhrDays
            let recent = hrv ? summary.recentHrvDays : summary.recentRhrDays
            if read.comparisonsAvailable {
                rows = [
                    .init("Before", GooseTrendLaneWords.value(hrv ? summary.preStartBaselineHrvMs : summary.preStartBaselineRhrBpm, lane), note: "\(before) days"),
                    .init("Last 14 days", GooseTrendLaneWords.value(hrv ? summary.recent14dMeanHrvMs : summary.recent14dMeanRhrBpm, lane), note: "\(recent) days"),
                    .init("Difference", GooseTrendLaneWords.delta(hrv ? summary.deltaHrvMs : summary.deltaRhrBpm, lane)),
                ]
            } else { rows = [.init("Comparison", "Not loaded")] }
        }
        return .init(days: span.rawValue, current: read?.compoundId,
                     options: ids.map { TrendChoice($0, TrendsCompoundColors.name($0)) }, plots: plots, comparison: rows)
    }
    /// A day is read from its own levels. Those of the longer windows stand hours apart.
    static func overlay(_ bundle: GooseSnapshotBundle, _ window: Window) -> PkOverlaySnapshot {
        window == .hours24 ? bundle.dayOverlay ?? bundle.pkOverlay : bundle.pkOverlay
    }

    /// The window in epoch seconds: the overlay's own span, ending 12 h after now for the 24 h view.
    static func range(bundle: GooseSnapshotBundle, window: Window) -> ClosedRange<Int64> {
        let overlay = bundle.pkOverlay
        let end = max(overlay.startEpochSec + 1,
                      min(overlay.endEpochSec, bundle.today.nowEpochSec + (window == .hours24 ? 12 * 3_600 : 0)))
        let start = min(max(overlay.startEpochSec, end - window.durationSec), end - 1)
        return start...end
    }

    /// Exposure ribbon, measured heart rate, then the daily HRV and resting HR (multi-day windows), on one domain.
    static func spec(bundle: GooseSnapshotBundle, window: Window, roles: [String: GooseSeriesTint],
                     hidden: Set<String>, focusedCompoundId: String? = nil) -> CompositePlotSpec {
        let range = range(bundle: bundle, window: window)
        let domain = range.lowerBound * 1_000...range.upperBound * 1_000
        var lanes: [CompositePlotSpec.Lane] = []
        if let exposure = TrendsExposureStrip.lane(overlay(bundle, window), from: range.lowerBound, to: range.upperBound,
                                                  roles: roles, hidden: hidden, weight: 1.3) {
            lanes.append(exposure)
        }
        let hr = (bundle.spacetime?.hrSamples ?? []).filter { range.contains($0.epochSec) }
        if !hr.isEmpty {
            lanes.append(.init(id: "hr", title: "Heart rate", unit: "bpm", plot: PlotSpec(
                mode: .line, domain: domain,
                lanes: [PlotSpec.Lane(samples: hr.map { PlotSpec.Sample(utcMs: $0.epochSec * 1_000, value: $0.bpm, source: "hr", unit: "bpm") },
                                      signal: .signalRecoveryLow, offWristThresholdMs: 15 * 60_000)],
                spoken: "Heart rate")))
        }
        if window != .hours24 {
            let targetDays = (window == .days30 || window == .days90) ? 90 : 21
            for (metric, lane) in [(GooseTrendMetric.hrv, GooseTrendLane.hrv), (.restingHr, .restingHr)] {
                guard let series = bundle.trends.series.first(where: { $0.metric == metric && $0.days == targetDays })
                        ?? bundle.trends.series.first(where: { $0.metric == metric && $0.days == 21 }),
                      let start = PkLocalDate(iso: series.startDayIso) else { continue }
                let samples = series.values.values.enumerated().compactMap { i, v -> PlotSpec.Sample? in
                    let ms = (start.epochDay + Int64(i)) * 86_400_000 + 43_200_000
                    guard domain.contains(ms) else { return nil }
                    return PlotSpec.Sample(utcMs: ms, value: v.isFinite ? Double(v) : nil, source: lane.rawValue,
                                           unit: GooseTrendLaneWords.unit(lane))
                }
                lanes.append(.init(id: lane.rawValue, title: GooseTrendLaneWords.shortLabel(lane), unit: GooseTrendLaneWords.unit(lane),
                                   plot: PlotSpec(mode: .line, domain: domain,
                                                  lanes: [PlotSpec.Lane(samples: samples, signal: TrendsScreen.role(lane), showsEndpoint: true)],
                                                  spoken: GooseTrendLaneWords.label(lane)), weight: 0.8))
            }
        }
        var markers: [PlotSpec.VerticalMarker] = []
        let bed = bundle.today.bedtimeEpochSec
        if range.contains(bed) { markers.append(.init(epochMs: bed * 1_000, label: "Bed", signal: .lineBedtime, dashed: true)) }
        let now = bundle.today.nowEpochSec
        if range.contains(now) { markers.append(.init(epochMs: now * 1_000, label: "Now", signal: .lineNow, dashed: false)) }
        return CompositePlotSpec(domain: domain, lanes: lanes, markers: markers,
                                 axisFormat: window == .hours24 ? .clock24h : .calendarDays, timeZone: bundle.timeZone,
                                 spoken: "Exposure overlay, \(window.rawValue)",
                                 focusedSeriesId: focusedCompoundId.map(TrendsCompoundColors.key))
    }
}

/// The nights after a dose against the other nights: how each side is spread, and the core's statistics of the difference. One compound
/// and one outcome at a time. It stood on the page of a dose, and stays here until area 1 of F4 rebuilds this page. Every number is the
/// core's (`GooseDoseDetail`), and with too few nights for the core there is no curve, only how far it is.
struct DoseNightsDistribution: View {
    let bundle: GooseSnapshotBundle
    let roles: [String: GooseSeriesTint]

    @Environment(GooseAppModel.self) private var model
    @Environment(\.gooseCoreTheme) private var theme
    let selected: String
    @State private var metricKey: String?
    /// The read that gave no answer.
    @State private var failed: String?

    var body: some View {
        // Also a compound without a curve has nights after it.
        let compounds = TrendsCompoundColors.unique(bundle.pkOverlay.lanes.map(\.compoundId) + bundle.inputs.today.doses.map(\.compoundId))
        if let id = compounds.first(where: { $0 == selected }) {
            let read = "\(id)#\(model.bundleSerial)#\(bundle.mode.rawValue)#\(bundle.trends.endDayIso)"
            GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                    GooseNumeral(value: "Nights after a dose", unit: nil,
                                 type: .cardTitle(primary: "Nights", secondary: "after a dose"), spoken: "Nights after a dose")
                    if let detail = model.doseDetail(id), !detail.daysNotLoaded {
                        nights(detail, name: GooseAppModel.unbrokenName(id),
                               tint: roles[id] ?? JournalPage.role(id, slots: bundle.compoundSlots))
                    } else {
                        Text(failed == read || model.doseDetail(id)?.daysNotLoaded == true ? GooseMissing.notLoaded.text : "Reading the nights")
                            .font(.system(size: 12))
                            .foregroundStyle(theme.inkSecondary)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(GooseSpacing.s16)
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dosesOverlay.distribution")
            .task(id: read) {
                await model.loadDoseDetail(id)
                if !Task.isCancelled { failed = model.doseDetail(id) == nil ? read : nil }
            }
        }
    }

    @ViewBuilder
    private func nights(_ detail: GooseDoseDetail, name: String, tint: GooseSeriesTint) -> some View {
        let tab = detail.tabs.first { $0.metricKey == metricKey } ?? detail.tabs.first
        let count = detail.nights.first { $0.metricKey == tab?.metricKey } ?? detail.nights.max { $0.with < $1.with }
        if detail.tabs.count > 1 {
            chips(detail.tabs.map { (id: $0.metricKey, name: $0.label) }, chosen: tab?.metricKey, prefix: "dosesOverlay.outcome") { metricKey = $0 }
        }
        if let tab, let spec = Self.plot(tab, gaps: count?.gaps ?? 0, name: name, tint: tint) {
            GooseCausalPlotView(spec: spec, height: 176) {
                if let found = detail.snapshot.tabs.first(where: { $0.metricKey == tab.metricKey }) {
                    Text(Self.statistics(found))
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundStyle(theme.inkSecondary)
                }
            }
        } else {
            let compared = ComparedNights(nWith: count?.with ?? 0, nWithout: count?.without ?? 0)
            Text(GooseFormatter.nightsCompared(needed: compared.need, without: compared.isShortWithout))
                .font(.system(size: 12))
                .foregroundStyle(theme.inkSecondary)
            Text(GooseFormatter.nightsSoFar(compared.have, need: compared.need).text)
                .font(.system(size: 13, weight: .semibold, design: .monospaced))
                .foregroundStyle(theme.inkPrimary)
        }
        if let count {
            Text(["\(count.with) with · \(count.without) without · \(count.gaps) gaps", GooseFormatter.restOrSickAmong(count.leftOut)]
                .compactMap { $0 }.joined(separator: ", "))
                .font(.system(size: 11, design: .monospaced))
                .foregroundStyle(theme.inkTertiary)
        }
    }

    private func chips(_ options: [(id: String, name: String)], chosen: String?, prefix: String, choose: @escaping (String) -> Void) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: GooseSpacing.s8) {
                ForEach(options, id: \.id) { option in
                    let isChosen = option.id == chosen
                    Button { choose(option.id) } label: {
                        Text(option.name)
                            .font(.system(size: 11.5, weight: .semibold, design: .monospaced))
                            .foregroundStyle(isChosen ? theme.void : theme.inkSecondary)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 34)
                            .background(isChosen ? theme.inkPrimary : theme.color(.coreGlass), in: Capsule())
                            .frame(minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(isChosen ? .isSelected : [])
                    .accessibilityIdentifier("\(prefix).\(option.id)")
                }
            }
        }
    }

    /// Both sides on the outcome's own scale. Nil until the core has enough nights of both.
    static func plot(_ tab: GooseDoseDetail.Tab, gaps: Int, name: String, tint: GooseSeriesTint) -> GooseCausalPlotSpec? {
        let nights = tab.interferometer
        guard nights.isPowered, !nights.withRugs.isEmpty, !nights.withoutRugs.isEmpty else { return nil }
        let lowest = Double(nights.domain.lowerBound), highest = Double(nights.domain.upperBound)
        func values(_ shares: [Float]) -> [Double] { shares.map { lowest + Double($0) * (highest - lowest) } }
        func median(_ values: [Double]) -> Double {
            let sorted = values.sorted(), middle = sorted.count / 2
            return sorted.count.isMultiple(of: 2) ? (sorted[middle - 1] + sorted[middle]) / 2 : sorted[middle]
        }
        func end(_ value: Double) -> String { "\(GooseFormat.number(value) ?? "")\(InterferometerSnapshot.unitSuffix(tab.unit))" }
        let with = values(nights.withRugs), without = values(nights.withoutRugs), sum = nights.summary
        let change = InterferometerSnapshot.signedText(sum.meanDiff) + InterferometerSnapshot.unitSuffix(tab.unit)
        return GooseCausalPlotSpec(
            title: "\(name) · \(tab.label)", withCount: sum.nWith, withoutCount: sum.nWithout, gapCount: gaps, requiredCount: ComparedNights.neededWith,
            accentTint: tint, baselineColor: .recoveryMint, domainMin: lowest, domainMax: highest,
            minAxisLabel: end(lowest), maxAxisLabel: end(highest),
            calibratedHeadline: "\(sum.nWith) WITH · \(sum.nWithout) WITHOUT · Δ \(change)",
            withDensity: nights.withNorm.map(Double.init), withoutDensity: nights.withoutNorm.map(Double.init),
            withJitterSamples: with, withoutJitterSamples: without, withMedian: median(with), withoutMedian: median(without),
            outcomeLabel: tab.label, diagnosticsSummary: "Details",
            spoken: "\(tab.label), \(sum.nWith) nights after \(name) and \(sum.nWithout) without, difference \(change)"
        )
    }

    /// `AR(1) ρ₁=0.21 · VIF 1.53 · Holm p=.012`
    static func statistics(_ tab: DoseDetailSnapshot.Tab) -> String {
        "AR(1) ρ₁=\(GooseFormat.number(Double(tab.lag1Rho), digits: 2) ?? "—") · VIF \(GooseFormat.number(Double(tab.ar1Vif), digits: 2) ?? "—")"
            + " · Holm p=\(GooseFormat.p(tab.holmP))"
    }
}
