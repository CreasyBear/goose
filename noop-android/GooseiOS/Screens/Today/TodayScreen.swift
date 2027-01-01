import GooseAppState
import GooseBiohack
import StrandCore
import SwiftUI

/// Today, page type 1. It puts the core's answers in the slots of `GooseHomePage` and works nothing out: the rows and the dial are in
/// `TodayModels.swift`, the due card is `TodayDueNow`. Loading, a day that failed and a past day are this same page. The twin of
/// `TodayScreen.kt`.
struct TodayScreen: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.openURL) private var openURL

    @State private var loadedReads: (id: StressReadID, value: TodayReads)?

    private var reads: TodayReads {
        guard let loadedReads, loadedReads.id == model.stressReadID else { return TodayReads() }
        return loadedReads.value
    }
    /// The compound the user put on the dial. A way of looking: it goes when the app closes or the day turns.
    @State private var chosen: String?
    @State private var choosesCompound = false
    @State private var showsAll = false
    /// The question that was answered here. It keeps its row until the user leaves, so a second quick tap answers nothing unread.
    @State private var asked: JournalCatalogItem?
    /// What was tapped, until the day is read again. Its `answer` is nothing for a tap that cleared.
    @State private var tapped: Tap?
    @State private var answerProblem: String?
    /// The user closed the card about stress. It does not come back that day.
    @State private var stressHiddenOn: PkLocalDate?

    private struct Tap { let answer: Bool? }

    var body: some View {
        let selection = model.selectedRead, bundle = selection.bundle, failure = selection.error
        let id = model.stressReadID
        let sample = model.sessionSnapshot()
        let day = Day(bundle: bundle, failed: failure != nil, isToday: model.selectedDay >= model.today, day: model.selectedDay, today: model.today,
                      zone: bundle?.inputs.today.zone.pkZone ?? .timeZone(sample.zone), now: sample.epochSeconds,
                      chosen: chosen)
        GooseHomePage(header: header(day), card: {
            card(day, failure: failure)
        }, dial: {
            TodayDial(day: day, openTimeline: { navigator?.open(.instrument(.timeline36h)) }, openPond: { navigator?.modal = .pocketPond },
                      openRecovery: openRecovery, chooseCompound: { choosesCompound = true })
        }, dialKey: {
            // The dial has its own key. This is about the scores of the day, while the core works them out again or the night still arrives.
            // And where the bedtime is from that the beam and the figure at bed are of, or that nobody set one.
            if let bundle {
                if bundle.bedtimeAssumed != nil {
                    AssumedBedtimeLine(bed: bundle.today.bedtimeEpochSec, zone: day.zone, canBeSet: day.isToday)
                } else if let from = bundle.bedtimeFrom {
                    GooseText(from, role: .detail)
                }
                if let words = bundle.rebuildWords(for: day.day.description) { GooseText(words, role: .detail) }
                if let last = TodayMetrics.lastScore(bundle, isToday: day.isToday) {
                    GooseListRow(title: GooseFormatter.lastScore(last.day, today: day.today), kind: .value(.value(GooseFormatter.percent(last.score))),
                                 open: openRecovery)
                        .accessibilityIdentifier("today.lastScore")
                }
            }
        }, metrics: {
            ForEach(TodayMetrics.rows(bundle, isToday: day.isToday, failed: day.failed, isPaired: strap?.state != .nonePaired)) { metric in
                GooseMetricRow(name: metric.name, note: metric.note, noteTone: metric.noteTone, shown: metric.shown, track: metric.track,
                               domain: metric.domain, compound: metric.compound) { open(metric.kind) }
                    .accessibilityIdentifier("today.vital.\(metric.kind.rawValue)")
            }
        }, onBoard: onBoard(day), logged: logged(day), vitals: vitals(day), undo: {
            JournalCanBeUndone()
        }, pond: {
            edgeToEdge { TodayPond(open: { navigator?.modal = .pocketPond }) }
        }, pondRow: {
            EmptyView()
        })
        .task(id: id) {
            guard let bundle, let id else { return }
            await id.perform(in: model) {
                await TodayReads.read(model, bundle, clock: sample, id: id)
            } publish: { loadedReads = (id, $0) }
        }
        .sheet(isPresented: $choosesCompound) {
            TodayDialSheet(day: day, choose: { id in
                chosen = id
                choosesCompound = false
            }, close: { choosesCompound = false })
                .environment(\.gooseTheme, theme)
                .preferredColorScheme(.dark)
        }
        .onChange(of: model.today) { chosen = nil }
        .onChange(of: model.selectedDay) {
            model.twin.setScrubEpochSec(nil)
            forgetQuestion()
        }
        .onDisappear {
            model.twin.setScrubEpochSec(nil)
            forgetQuestion()
        }
        .gooseFocusLifecycle()
        .accessibilityIdentifier("screen.today")
    }

    /// The day on the page, and what the slots share.
    struct Day {
        let bundle: GooseSnapshotBundle?
        let failed: Bool
        let isToday: Bool
        let day: PkLocalDate
        let today: PkLocalDate
        let zone: PkZone
        /// The present, also on a past day.
        let now: Int64
        /// The moment the levels beside a beam are of. On today that is when the day was read, so a beam and its numbers agree.
        var beam: Int64 { isToday ? bundle?.today.nowEpochSec ?? now : now }
        /// Where the beam for bed stands. A bedtime nobody set has none, because nobody goes to bed then.
        var bedBeam: Int64? { bundle.flatMap { $0.bedtimeAssumed == nil ? $0.today.bedtimeEpochSec : nil } }
        let levels: JournalLevels?
        /// The compound on the dial.
        let compound: (id: String, ring: GooseDialCompound)?

        init(bundle: GooseSnapshotBundle?, failed: Bool, isToday: Bool, day: PkLocalDate, today: PkLocalDate, zone: PkZone, now: Int64, chosen: String?) {
            self.bundle = bundle
            self.failed = failed
            self.isToday = isToday
            self.day = day
            self.today = today
            self.zone = zone
            self.now = now
            let levels = bundle.map { JournalLevels($0) }
            self.levels = levels
            compound = bundle.flatMap { bundle in levels.flatMap { TodayDialModel.compound($0, in: bundle, chosen: chosen, isToday: isToday) } }
        }

        /// The compounds that can be put on the dial, in the order of "On board".
        var choices: [JournalLevels.Level] {
            guard let bundle, let levels else { return [] }
            let onBoard = isToday ? Set(JournalPage.onBoard(bundle).map { JournalPage.canonical($0.compoundId) }) : nil
            return TodayOnBoard.choice(bundle, figure: compound?.id, isToday: isToday).compactMap { levels[$0] }.filter { onBoard?.contains($0.id) ?? true }
        }

        /// A bar while the day loads, a dash when it did not.
        var waiting: GooseShown { failed ? .missing(.notLoaded) : .loading }
    }

    // MARK: Header

    private func header(_ day: Day) -> GooseHeader {
        GooseHeader(
            title: GooseFormatter.dayTitle(day.day, today: day.today),
            trailing: .strap(strap?.state ?? .nonePaired, open: openStrap),
            day: .of(day.day, today: day.today, syncedAt: strap?.syncedAt, now: day.now, zone: day.zone, select: { model.selectDay($0) },
                     openCalendar: { navigator?.modal = .calendar(.shared) })
        )
    }

    /// What the state of the strap asks for: its page, pairing, or the phone's settings.
    private var openStrap: (() -> Void)? {
        guard let navigator, let strap else { return nil }
        return { strap.open(navigator, openURL) }
    }

    // MARK: Card

    /// One card at a time. The live day can already contain a due dose while the launch presence probe still says empty.
    @ViewBuilder private func card(_ day: Day, failure: String?) -> some View {
        if let failure {
            notLoaded(day, why: failure)
        } else if day.isToday, let bundle = day.bundle {
            if bundle.today.dueCounts.due > 0 {
                TodayDueNow(bundle: bundle)
            } else if isFirstRun {
                firstRun(day)
            } else if case .known(true) = reads.isFeverish, reads.dayIso == day.day.description, !TodayMetrics.isOpen(bundle, isToday: true),
                      !RecoveryWords.isMarkedUnwell(bundle, on: day.day) {
                // Recovery has the switch that marks the day as sick, beside what it changes.
                GooseCard(title: "Possible sign of illness", lines: ["Skin temperature was well above usual in this night."],
                          buttons: [button("Open Recovery", .main, run: openRecovery)])
            } else if let since = staleSince(day) {
                stale(since, day)
            } else if case .known(let stress) = reads.stress, stress.isHigh, reads.dayIso == day.day.description, stressHiddenOn != day.day {
                GooseCard(title: "Stress is high", lines: ["Daytime stress has stayed high."], buttons: [
                    button("Not now", .secondary) { stressHiddenOn = day.day },
                    button("Breathe", .main) {
                        stressHiddenOn = day.day
                        navigator?.open(.stressAndBreathe)
                    },
                ])
            }
            // The due card says it by itself.
            if bundle.today.dueCounts.due == 0 {
                TodayProgramsNotRead(count: bundle.programsNotRead).padding(.top, GooseSpacing.s8)
            }
        }
    }

    private func notLoaded(_ day: Day, why: String) -> some View {
        let tryAgain = button("Try again", .main) { model.refresh() }
        return GooseCard(title: GooseFormatter.dayDidNotLoad(day.day, today: day.today),
                         lines: [day.isToday ? why : "Goose could not read this day from the phone. Other days still work."],
                         buttons: day.isToday ? [tryAgain] : [button("Go to today", .secondary) { model.selectDay(model.today) }, tryAgain],
                         saved: alsoDue(day))
    }

    /// Nothing is stored and no strap was ever paired.
    private var isFirstRun: Bool { !model.inSample && !model.isFixtureLaunch && strap?.state == .nonePaired && model.hasAnyLocalData == false }

    private func firstRun(_ day: Day) -> some View {
        GooseCard(title: "Pair your strap",
                  lines: ["Heart rate, sleep, strain and recovery come from your WHOOP strap. Doses work without one."],
                  buttons: [button("Import data", .secondary) { navigator?.open(.backupRestore) },
                            button("Pair strap", .main) { navigator?.open(.strapHubAndDevices) }],
                  saved: alsoDue(day))
    }

    /// No card hides a due dose: another one names it in its last line.
    private func alsoDue(_ day: Day) -> [String] {
        guard let present = model.presentBundle, let first = TodayDueLayout.due(present, atSec: day.now).first else { return [] }
        return [GooseFormatter.alsoDue(first.amount, compound: first.item.compoundName, since: first.slot.scheduledEpochSec, zone: day.zone)]
    }

    /// When data last came, when that is longer ago than a night. Nothing while a sync runs, without a strap, and in the sample.
    private func staleSince(_ day: Day) -> Int64? {
        guard !model.inSample, let status = strap?.status, status.paired, !status.syncing, let at = strap?.syncedAt, day.now - at >= TodayScreen.staleAfterSec
        else { return nil }
        return at
    }

    private static let staleAfterSec: Int64 = 12 * 3_600

    private func stale(_ since: Int64, _ day: Day) -> some View {
        let isLinked = strap?.status.link == .connected
        return GooseCard(title: "No new data from the strap", lines: [GooseFormatter.synced(since, now: day.now, zone: day.zone)], buttons: [
            button(isLinked ? "Sync now" : "Open Strap", .main) {
                if isLinked { model.strap?.ble.syncNow() } else { openStrap?() }
            },
        ])
    }

    private func button(_ label: String, _ kind: GooseButtonKind, run: @escaping @MainActor () -> Void) -> GooseSheetButton {
        GooseSheetButton(action: GooseAction(label: label, run: run), kind: kind)
    }

    // MARK: On board

    private func onBoard(_ day: Day) -> GooseSection {
        let asksBed = !day.isToday && reads.dayIso == day.day.description
        let content = day.bundle.flatMap { bundle in
            day.levels.map { TodayOnBoard(bundle, levels: $0, figure: day.compound?.id, isToday: day.isToday, atBed: asksBed ? reads.atBed.value : nil) }
        }
        let rows = content?.rows ?? [], shown = showsAll ? rows : Array(rows.prefix(TodayOnBoard.first))
        let start = DoseDueSlots.logicalDayWindow(day.day, zone: day.zone)
        return GooseSection("On board", count: content == nil || rows.isEmpty ? nil : rows.count, action: GooseAction(label: "Schedule") {
            navigator?.modal = .schedule(.list)
        }, opensPage: true) {
            ForEach(shown) { row in
                GooseListRow(title: row.name, detail: row.detail, mark: row.mark, kind: .value(row.shown)) { openCompound(row.id) }
                    .accessibilityIdentifier("today.onBoard.row.\(row.id)")
            }
        } note: {
            if let almostGone = content?.almostGone { GooseText(almostGone, role: .detail) }
        } above: {
            edgeToEdge {
                GooseLevelPlot(curves: content?.curves ?? [], others: content?.others ?? [],
                               start: day.bundle?.today.streamWindowStartEpochSec ?? start.start, end: day.bundle?.today.streamWindowEndEpochSec ?? start.end,
                               zone: day.zone, now: day.beam, bed: day.bedBeam, height: 138,
                               emptyReason: day.failed ? .notLoaded : .notLogged, loading: day.bundle == nil && !day.failed,
                               ownUnit: content.map { $0.curves.count == 1 && $0.others.isEmpty } ?? false)
            }
        } below: {
            if rows.count > shown.count {
                GooseButton(label: GooseFormatter.showMore(rows.count - shown.count), kind: .quiet) { showsAll = true }
            }
        }
    }

    // MARK: Logged

    private func logged(_ day: Day) -> GooseSection {
        let bundle = day.bundle, isRead = reads.dayIso == day.day.description
        let dayIso = day.day.description
        let items = bundle.flatMap { bundle in
            isRead ? reads.behaviours.value.map {
                BehavioursCheckInResolver.catalogItems(for: bundle, liveCustom: $0, defaults: model.pageSettings, dayIso: dayIso)
            } : nil
        }
        var answers = bundle.map {
            BehavioursCheckInResolver.dayAnswers(entries: $0.inputs.journalEntries, dayIso: dayIso, items: items ?? [])
        } ?? [:]
        // The row above counts the tap at once.
        if let asked, let tapped { answers[JournalRead.normalize(asked.canonical)] = tapped.answer }
        let count = items.map { items in items.filter { answers[JournalRead.normalize($0.canonical)] != nil }.count }
        return GooseSection(day.isToday ? "Logged today" : "Logged that day") {
            GooseListRow(title: "Doses", kind: doses(day, isRead: isRead)) { openJournal(.doses) }
                .accessibilityIdentifier("today.row.doses")
            GooseListRow(title: "Behaviours", kind: behaviours(day, isRead: isRead, count: count, of: items?.count ?? 0)) { openJournal(.behaviours) }
                .accessibilityIdentifier("today.row.behaviours")
            if day.isToday, let bundle, let items, let question = asked ?? TodayLogged.question(items, answers: answers, minuteOfDay: minuteOfDay(day)) {
                GooseListRow(title: question.displayName ?? question.canonical,
                             kind: .answer(answers[JournalRead.normalize(question.canonical)], change: { give($0, to: question, source: bundle.mode) }),
                             enabled: !model.writing, problem: answerProblem)
                    .accessibilityIdentifier("today.question")
            }
            GooseListRow(title: "Food and energy", kind: food(day)) { openJournal(.food) }
                .accessibilityIdentifier("today.row.food")
            activity(day, isRead: isRead)
        }
    }

    private func doses(_ day: Day, isRead: Bool) -> GooseRowKind {
        guard let bundle = day.bundle else { return .value(day.waiting) }
        if day.isToday { return .link(TodayLogged.doses(bundle)) }
        guard isRead else { return .value(.loading) }
        switch reads.pastDoses {
        case .loading: return .value(.loading)
        case .failed: return .value(.missing(.notLoaded))
        case .known(let past): return .link(past.flatMap { TodayLogged.doses($0) } ?? "None")
        }
    }

    private func behaviours(_ day: Day, isRead: Bool, count: Int?, of: Int) -> GooseRowKind {
        guard day.bundle != nil else { return .value(day.waiting) }
        guard isRead, let count else {
            if isRead, case .failed = reads.behaviours { return .value(.missing(.notLoaded)) }
            return .value(.loading)
        }
        return .link(of == 0 || count == 0 && !day.isToday ? "None" : GooseFormatter.answered(count, of: of))
    }

    private func food(_ day: Day) -> GooseRowKind {
        guard let bundle = day.bundle else { return .value(day.waiting) }
        guard !bundle.foodDay.mealIds.isEmpty, let kcal = bundle.foodDay.energyKcal else {
            return .link(GooseMissing.notLogged.text)
        }
        return .link(GooseFormatter.eaten(kcal: kcal))
    }

    /// A session that runs is said here, and the row goes back to it.
    @ViewBuilder private func activity(_ day: Day, isRead: Bool) -> some View {
        if day.isToday, let running = model.runningWorkout.record {
            GooseListRow(title: "Activity", detail: "In progress", kind: .link(running.sport)) { navigator?.open(.liveWorkout) }
                .accessibilityIdentifier("today.row.activity")
        } else {
            GooseListRow(title: "Activity", kind: sessions(day, isRead: isRead)) { navigator?.open(.strainAndWorkouts) }
                .accessibilityIdentifier("today.row.activity")
        }
    }

    private func sessions(_ day: Day, isRead: Bool) -> GooseRowKind {
        guard day.bundle != nil else { return .value(day.waiting) }
        switch isRead ? reads.sessions : .loading {
        case .loading: return .value(.loading)
        case .failed: return .value(.missing(.notLoaded))
        case .known(let count): return .link(count == 0 ? "None" : GooseFormatter.sessions(count))
        }
    }

    private func minuteOfDay(_ day: Day) -> Int { Int(((day.zone.localSeconds(atEpoch: day.now) % 86_400) + 86_400) % 86_400 / 60) }

    /// One tap answers, and the same tap again clears. A tap that was not stored puts the pill back and says so.
    private func give(_ next: Bool?, to question: JournalCatalogItem, source: GooseDataMode) {
        let dayIso = model.selectedDay.description
        guard let write = model.applyJournalBehaviour(.bool(question: question.canonical, answeredYes: next), dayIso: dayIso, source: source)
        else { return }
        (asked, tapped, answerProblem) = (question, Tap(answer: next), nil)
        Task {
            let outcome = await write.value
            switch outcome {
            case .saved:
                await model.settle()
                tapped = nil
            case .failed, .partial:
                tapped = nil
                answerProblem = "Not saved. The answer is as it was."
                await model.settle()
            }
        }
    }

    private func forgetQuestion() { (asked, tapped, answerProblem) = (nil, nil, nil) }

    // MARK: Vitals

    private func vitals(_ day: Day) -> GooseSection {
        let isRead = reads.dayIso == day.day.description
        return GooseSection("Vitals") {
            GooseListRow(title: "Health monitor", kind: healthMonitor(day, isRead: isRead)) { navigator?.open(.healthMonitor) }
                .accessibilityIdentifier("today.row.health")
            let shown = stress(day, isRead: isRead)
            GooseListRow(title: "Stress", detail: shown.hasValue ? "Daytime stress, paced breathing" : nil, kind: .value(shown)) {
                navigator?.open(.stressAndBreathe)
            }
            .accessibilityIdentifier("today.row.stress")
        }
    }

    /// The five measurements and their ranges as the Health monitor judges them.
    private func healthMonitor(_ day: Day, isRead: Bool) -> GooseRowKind {
        guard let bundle = day.bundle else { return .value(day.waiting) }
        guard isRead else { return .value(.loading) }
        switch reads.ranges {
        case .loading: return .value(.loading)
        case .failed: return .value(.missing(.notLoaded))
        case .known(let ranges):
            let states = HealthMonitorScreen.monitorRows(bundle, usual: ranges).map(HealthMonitorScreen.status)
            let inRange = states.filter { $0 == .inRange }.count, judged = inRange + states.filter { $0 == .outOfRange }.count
            if judged > 0 { return .link(GooseFormatter.inRange(inRange, of: judged)) }
            for case .calibrating(let nights, let needed) in states { return .value(.missing(.tooFewNights(have: nights, need: needed))) }
            return .value(.missing(TodayMetrics.whyNoNight(bundle, isToday: day.isToday)))
        }
    }

    private func stress(_ day: Day, isRead: Bool) -> GooseShown {
        guard day.bundle != nil else { return day.waiting }
        return (isRead ? reads.stress : .loading).shown { stress in
            if let mean = stress.mean { return .value(GooseFormatter.scaleEnd(mean, unit: "", decimals: 1)) }
            return .missing(stress.reason == "not_worn" ? .notWorn : .notEnoughHeartRate)
        }
    }

    // MARK: Ways out

    private func openRecovery() { navigator?.open(.recoveryDetail) }

    private func open(_ kind: TodayMetric.Kind) {
        guard let navigator else { return }
        switch kind {
        case .caffeineAtBed: openCompound(PkCompoundCatalog.caffeine.id)
        case .sleep, .strain, .hrv: Self.open(kind, in: navigator)
        }
    }

    static func open(_ kind: TodayMetric.Kind, in navigator: GooseNavigator) {
        switch kind {
        case .sleep: navigator.open(.instrument(.nightBreakdown))
        case .strain: navigator.open(.strainAndWorkouts)
        case .hrv: navigator.open(.metricHistory(metricKey: "hrv"))
        case .caffeineAtBed: navigator.path.append(DoseRoute(compoundId: PkCompoundCatalog.caffeine.id))
        }
    }

    /// Journal's pages show the day that is chosen here, whatever day they showed before.
    private func openCompound(_ id: String) {
        model.leavePage()
        navigator?.path.append(DoseRoute(compoundId: id))
    }

    private func openJournal(_ segment: GooseJournalSegment) {
        model.leavePage()
        navigator?.openJournal(segment)
    }
}

// MARK: - The dial

/// The dial of the day. A view of its own, so that a honk does not draw the page again.
private struct TodayDial: View {
    let day: TodayScreen.Day
    let openTimeline: () -> Void
    let openPond: () -> Void
    let openRecovery: () -> Void
    let chooseCompound: () -> Void

    @Environment(GooseAppModel.self) private var model
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let bundle = day.bundle, levels = day.levels, compound = day.compound
        let whisper = model.twin.dial.whisper
        GooseDial(
            zone: day.zone, dayStart: bundle?.today.streamWindowStartEpochSec ?? DoseDueSlots.logicalDayWindow(day.day, zone: day.zone).start,
            isToday: day.isToday, now: day.beam, sleep: bundle.flatMap(sleep), bedCompound: compound?.ring,
            doses: bundle.map(TodayDialModel.doses) ?? [], bed: day.bedBeam,
            recovery: bundle.map { TodayMetrics.recovery($0) } ?? day.waiting,
            band: bundle.map(TodayMetrics.band) ?? .words(day.failed ? "Recovery" : GooseFormatter.loading(day.day, today: day.today)),
            comparison: bundle.flatMap(TodayMetrics.comparison), chooseCompound: offersChoice ? chooseCompound : nil,
            says: whisper.map { TodayDialModel.says(model.twin, isCombo: $0.isCombo, isToday: day.isToday) },
            read: { moment in
                guard let bundle, let levels else { return [] }
                return TodayDialModel.read(moment, in: bundle, levels: levels, compound: compound?.id)
            },
            openTimeline: openTimeline, openPond: openPond
        ) {
            if let sprites = model.sprites(theme) {
                GooseTwinDialApertureView(model: model.twin.dial, sprites: sprites, onOpenPond: openPond, onHonk: { model.twin.honk() },
                                          onPiezoCue: { model.play($0) }, showsWhisperLine: false)
                    .accessibilityIdentifier("today.dial.twin")
            } else {
                // Its pictures are still read: at the app's first start the page is there before them.
                Color.clear
            }
        }
        .overlay(alignment: .top) { recoveryDoor }
        .onAppear { model.twin.dial.setCrouching(false) }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("today.dial")
    }

    /// A tap on the figure or its words opens Recovery. `GooseDial` has no way of its own for that, so the door stands over them, at the
    /// place its sizes give: under the goose, inside the inner ring.
    private var recoveryDoor: some View {
        GeometryReader { proxy in
            let radius = (min(proxy.size.width, GooseDialSize.widest) / 2).rounded(.down), centre = GooseDialSize.centre(radius: radius)
            let top = radius - centre + GooseDialSize.headroom - GooseDialSize.gooseTop + GooseDialSize.waterFoot
            Button(action: openRecovery) { Color.clear.contentShape(Rectangle()) }
                .buttonStyle(.plain)
                .frame(width: centre, height: GooseDialSize.tap * 2)
                .position(x: proxy.size.width / 2, y: top + GooseDialSize.tap)
                .accessibilityLabel("Open Recovery")
                .accessibilityIdentifier("today.vital.recovery")
        }
    }

    /// A night that still arrives has no end yet, so it is not on the ring.
    private func sleep(_ bundle: GooseSnapshotBundle) -> GooseDialSpan? {
        guard !TodayMetrics.isOpen(bundle, isToday: day.isToday), let arc = bundle.today.sleepArc, arc.endEpochSec > arc.startEpochSec,
              arc.endEpochSec - arc.startEpochSec < 86_400 else { return nil }
        return GooseDialSpan(start: arc.startEpochSec, end: arc.endEpochSec)
    }

    /// With two or more on board, and also with one that has no limit at bed, because the ring is then empty.
    private var offersChoice: Bool {
        let choices = day.choices.count
        return choices > 1 || choices == 1 && day.compound == nil
    }
}

/// "On the dial": one row for each compound with a curve that day. A tap chooses and closes.
private struct TodayDialSheet: View {
    let day: TodayScreen.Day
    let choose: (String) -> Void
    let close: () -> Void

    var body: some View {
        GooseSheet(title: "On the dial", dismiss: close) {
            GooseRows(inSheet: true) {
                if let bundle = day.bundle, let levels = day.levels {
                    let bed = bundle.today.bedtimeEpochSec
                    ForEach(day.choices, id: \.id) { level in
                        let limit = level.limit.map { level.curve.measure.todayAmount($0) }
                        let detail = levels.shown(level.id, at: day.isToday ? bundle.today.nowEpochSec : bed).map {
                            day.isToday ? GooseFormatter.levelNow($0, limitAtBed: limit) : GooseFormatter.levelAt($0, moment: bed, zone: day.zone)
                        }
                        GooseListRow(title: level.curve.name, detail: detail, mark: level.curve.mark, kind: .pick(chosen: level.id == day.compound?.id),
                                     inSheet: true) { choose(level.id) }
                    }
                }
            }
        } footer: {
            EmptyView()
        }
        .accessibilityIdentifier("screen.onTheDial")
    }
}

private extension GooseLevelMeasure {
    /// A limit, which is an amount and no level, so it has no `est.`
    func todayAmount(_ number: Double) -> GooseReadout {
        switch self {
        case .dose(let unit): GooseFormatter.amount(number, unit: unit)
        case .bloodAlcohol: GooseFormatter.bloodAlcohol(number, estimated: false)
        }
    }
}

// MARK: - The Pond

/// The live Pond as a band. The world is stepped here only while the band says that it is alive, and not while the full Pond is open,
/// which steps the same world.
private struct TodayPond: View {
    let open: () -> Void

    @Environment(GooseAppModel.self) private var model
    @Environment(\.gooseTheme) private var theme
    @Environment(\.gooseDoorIsActive) private var doorIsActive
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.displayScale) private var displayScale
    /// The scene's own room, which the band makes larger than itself.
    @State private var room = CGSize.zero

    /// Where the goose stands in the scene, from 0 to 1 both ways, by the projection the scene is drawn with.
    private func goose() -> UnitPoint {
        let width = room.width * displayScale, height = room.height * displayScale
        guard width > 0, height > 0,
              let world = model.twin.pond.world,
              let scene = PondSceneProjection.create(width: Int(width.rounded()), height: Int(height.rounded())) else { return UnitPoint(x: 0.5, y: 0.6) }
        let at = scene.project(world.gooseX, world.gooseY)
        return UnitPoint(x: CGFloat(at.x) / width, y: CGFloat(at.y) / height)
    }

    var body: some View {
        let twin = model.twin
        GoosePondBand(alive: doorIsActive && navigator?.modal == nil, timeOfDay: twin.pond.isNight ? "Night" : "Day",
                      mood: TodayDialModel.mood(twin.pond.plan?.state), focus: goose, open: open) { alive in
            GoosePondSceneView(model: twin.pond, sprites: model.sprites(theme), tiles: model.tiles(theme))
                .onGeometryChange(for: CGSize.self) { $0.size } action: { room = $0 }
                .task(id: alive) {
                    twin.pond.mono = model.prefs.monoTint
                    if twin.pond.world == nil { twin.enterPond() }
                    while alive, !Task.isCancelled {
                        try? await Task.sleep(for: .milliseconds(GoosePondWorldEngine.worldTickPeriodMs))
                        guard !Task.isCancelled else { return }
                        twin.pondTick()
                    }
                }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("today.pond")
    }
}
