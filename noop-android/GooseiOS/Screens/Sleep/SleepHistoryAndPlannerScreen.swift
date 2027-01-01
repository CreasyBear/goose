import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// The way to every night of the store.
struct SleepAllNightsRoute: Hashable {
    let through: PkLocalDate
}

/// The nights up to one day: how long each was, what they came to, when the user sleeps, and each night by itself. The twin of
/// `SleepWeekScreen.kt`.
///
/// It works nothing out: every number is in `SleepHistoryRead`, and the words are in `SleepWords`. The last day is the page's own, so
/// that it stands as it was when the user comes back from a night.
struct SleepHistoryAndPlannerScreen: View {
    static let ranges = [7, 30, 90]
    /// The nights that stand on the page. The row under them opens the rest.
    private static let listed = 7

    private struct ReadKey: Equatable {
        let mode: GooseDataMode
        let serial: Int
        let day: PkLocalDate
        let tries: Int
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var range = SleepHistoryAndPlannerScreen.ranges[0]
    @State private var end: PkLocalDate?
    @State private var picks = false
    @State private var found: (day: PkLocalDate, read: RecoveryRead<SleepHistoryRead>)?
    @State private var tries = 0

    var body: some View {
        let key = ReadKey(mode: model.mode, serial: model.bundleSerial, day: day, tries: tries)
        GooseAnalysisPage(header: header, range: { rangeChoice }, card: { card }, plots: { plot },
                          findings: [averages, timeInBed, nights], related: [related])
            .navigationDestination(for: SleepAllNightsRoute.self) { SleepAllNightsScreen(through: $0.through) }
            .onAppear { if end == nil { end = model.selectedDay } }
            .sheet(isPresented: $picks) { SleepLastDaySheet(day: day, today: model.today) { end = $0 } }
            .task(id: key) { await read(key.day) }
            .accessibilityIdentifier("screen.sleepHistoryAndPlanner")
    }

    // MARK: - The read

    private var day: PkLocalDate { end ?? model.selectedDay }
    private var isToday: Bool { day == model.today }
    private var zone: PkZone { .timeZone(model.presentBundle?.timeZone ?? model.sessionSnapshot().zone) }
    private var now: RecoveryRead<SleepHistoryRead> { found.flatMap { $0.day == day ? $0.read : nil } ?? .loading }

    private func read(_ day: PkLocalDate) async {
        let time = model.sessionSnapshot(), now = time.instant
        let zone = PkZone.timeZone(model.presentBundle?.timeZone ?? time.zone)
        let read: RecoveryRead<SleepHistoryRead>
        do {
            read = .done(try await model.readStrapStore { whoop in
                try await SleepHistoryRead.read(through: day, zone: zone, reader: try GooseLiveInputs.reader(whoop), now: now)
            })
        } catch { read = .notLoaded }
        if !Task.isCancelled { found = (day, read) }
    }

    /// A value of the read, or why it is not there.
    private func shown(_ value: (SleepHistoryRead) -> GooseShown) -> GooseShown {
        switch now {
        case .loading: .loading
        case .notLoaded: .missing(.notLoaded)
        case .done(let read): value(read)
        }
    }

    // MARK: - Header, range and card

    private var header: GooseHeader {
        GooseHeader(title: "Sleep history", titleShrinks: true, back: GooseAction(label: "Back") { dismiss() },
                    trailing: .action(GooseAction(label: GooseFormatter.endsOn(day, today: model.today),
                                                  spoken: "Last day, \(GooseFormatter.longDate(day))") { picks = true }, icon: .down))
    }

    private var rangeChoice: some View {
        GooseChoice(options: Self.ranges.map { GooseChoiceOption(id: String($0), label: GooseFormatter.counted($0, "night")) },
                    selected: String(range), layout: .range) { range = Int($0) ?? range }
    }

    @ViewBuilder private var card: some View {
        if now.hasFailed {
            GooseCard(title: "The nights did not load", lines: ["Goose could not read them from the phone. They are still there."],
                      buttons: [GooseSheetButton(action: GooseAction(label: "Try again") { tries += 1 }, kind: .main)])
        }
    }

    // MARK: - The plot

    private var plot: some View {
        let shown = now.answer.map { SleepWords.columns($0, count: range) } ?? (columns: (0..<range).reversed().map {
            GooseNight(day: day.plusDays(-Int64($0)), shown: now.hasFailed ? .missing(.notLoaded) : .loading, height: 0)
        }, guides: [])
        return VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            edgeToEdge {
                GooseNightPlot(nights: shown.columns, colour: .domain(.sleep), chosen: day, today: model.today, guides: shown.guides,
                               spoken: "Time asleep") { open($0) }
            }
            VStack(alignment: .leading, spacing: 0) {
                ForEach(now.answer.map { SleepWords.summary($0, count: range) } ?? (now.hasFailed ? [GooseMissing.notLoaded.text] : []), id: \.self) {
                    GooseText($0, role: .detail)
                }
            }
        }
    }

    /// The night of `day`, on its own page. This page keeps its last day.
    private func open(_ day: PkLocalDate) {
        model.selectDay(day)
        navigator?.open(.instrument(.nightBreakdown))
    }

    // MARK: - The averages

    private var averages: GooseSection {
        GooseSection("Average of these nights") {
            ForEach(GooseNightStageKind.listed, id: \.self) { kind in
                GooseListRow(title: kind.text, detail: now.answer.map { SleepWords.usual($0.usual[kind]) { GooseFormatter.lengthRange(low: $0, high: $1) } },
                             kind: .reading(shown { SleepWords.average(kind, $0, count: range) }))
            }
            GooseListRow(title: "Sleep performance",
                         detail: now.answer.map { SleepWords.usual($0.usualPerformance) { GooseFormatter.range(low: $0, high: min(100, $1), unit: "%") } },
                         kind: .reading(shown { SleepWords.averagePerformance($0, count: range) }))
            GooseListRow(title: "Sleep debt", detail: now.answer.flatMap { SleepWords.debtNights($0.debt, today: model.today) },
                         note: now.answer?.debt.owed == nil ? nil : now.answer?.debt.defaultNeed.map {
                             GooseFormatter.defaultNeed(minutes: $0, ownAfter: AnalyticsEngine.Rest.minNeedNights)
                         },
                         kind: .reading(shown { SleepWords.debt($0.debt) }))
        }
    }

    // MARK: - The times

    private var timeInBed: GooseSection {
        GooseSection("Time in bed") {
            if case .done(let read) = now, let last = read.last, last.settled {
                GooseListRow(title: isToday ? "Last night" : "The night before", detail: GooseFormatter.shortDate(day, today: model.today),
                             kind: .fact(GooseFormatter.timeRange(start: Int64(last.startTs), end: Int64(last.endTs), zone: zone)))
            } else {
                GooseListRow(title: isToday ? "Last night" : "The night before", kind: .reading(shown { read in
                    read.last?.settled == false ? .missing(.settling) : .missing(read.nights.last?.asleep == nil ? .noSleep : .notRecorded)
                }))
            }
            clock("Usual time to bed") { $0.usualBed }
            clock("Usual time up") { $0.usualUp }
        }
    }

    /// A usual time on the clock, from the last nights whose hours are known.
    @ViewBuilder private func clock(_ title: String, _ second: @escaping (SleepHistoryRead) -> Int64?) -> some View {
        if let read = now.answer, let second = second(read) {
            GooseListRow(title: title, detail: "The middle of your last nights", kind: .fact(GooseFormatter.time(minutesAfterMidnight: Int(second / 60))))
        } else {
            GooseListRow(title: title, kind: .reading(shown { .missing(.tooFewNights(have: $0.nightsWithHours, need: CoreBedtime.nightsNeeded)) }))
        }
    }

    // MARK: - The nights

    private var nights: GooseSection {
        GooseSection("Nights") {
            if let read = now.answer {
                ForEach(read.nights.suffix(Self.listed).reversed()) { night in
                    SleepNightRow(night: night, today: model.today) { open(night.day) }
                }
                GooseListRow(title: "All nights", detail: read.firstNight.map { GooseFormatter.since($0, today: model.today) },
                             kind: .link(GooseFormatter.count(read.recorded)),
                             open: read.recorded > 0 ? navigator.map { nav in { nav.path.append(SleepAllNightsRoute(through: day)) } } : nil)
            } else if now.hasFailed {
                GooseListRow(title: "All nights", kind: .notYet(GooseMissing.notLoaded.text))
            } else {
                ForEach(0..<Self.listed, id: \.self) { back in
                    GooseListRow(title: GooseFormatter.shortDate(day.plusDays(-Int64(back)), today: model.today), kind: .reading(.loading))
                }
            }
        }
    }

    // MARK: - Related

    private var related: GooseSection {
        GooseSection("Related") {
            GooseListRow(title: "Sleep planner", kind: .link(model.presentBundle.map { GooseFormatter.bed(at: $0.today.bedtimeEpochSec, zone: zone) }),
                         open: navigator.map { nav in { nav.open(.sleepPlanner) } })
            GooseListRow(title: "Trends", kind: .link("21 or 90 days"), open: navigator.map { nav in { nav.openTrends(window: .days21) } })
        }
    }
}

/// The last day of the page, chosen in a month. Only this page turns to it: the day of Today stays where it is.
private struct SleepLastDaySheet: View {
    let day: PkLocalDate
    let today: PkLocalDate
    let choose: (PkLocalDate) -> Void

    @Environment(\.dismiss) private var dismiss
    /// The month on show. Nothing until it is turned: then it is the chosen day's.
    @State private var turned: PkLocalDate?

    var body: some View {
        GooseSheet(title: "Choose the last day", dismiss: { dismiss() }) {
            GooseMonth(month: turned ?? GooseMonthGrid.firstOfMonth(day), chosen: day, today: today, latest: today, choose: { picked in
                choose(picked)
                dismiss()
            }, turn: { turned = $0 })
        } footer: {
            if day < today {
                GooseButton(label: "Go to today", kind: .secondary) {
                    choose(today)
                    dismiss()
                }
            }
        }
        .presentationDetents([.large])
    }
}

/// One night of a list: its date, how much it was of what was needed, and how long. A day without a night says so and opens it too,
/// because a night can be missing there and a nap not.
private struct SleepNightRow: View {
    let night: SleepHistoryRead.Night
    let today: PkLocalDate
    let open: () -> Void

    var body: some View {
        GooseListRow(title: GooseFormatter.shortDate(night.day, today: today),
                     detail: night.isOpen || night.asleep == nil ? nil : night.performance.map { GooseFormatter.ofWhatYouNeeded(percent: $0) },
                     kind: .value(SleepWords.shown(night)), open: open)
    }
}

/// Every night of the store up to one day, by month, the newest first. Only a day with a night has a row here.
struct SleepAllNightsScreen: View {
    let through: PkLocalDate

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss
    @State private var all = RecoveryRead<[SleepHistoryRead.Night]>.loading
    @State private var tries = 0

    var body: some View {
        // A long list is in months, each with its year.
        let months = Dictionary(grouping: all.answer ?? []) { $0.day.components.year * 12 + $0.day.components.month - 1 }
        GooseLibraryPage(
            header: GooseHeader(title: "All nights", back: GooseAction(label: "Back") { dismiss() }),
            card: {
                if all.hasFailed {
                    GooseCard(title: "The nights did not load", lines: ["Goose could not read them from the phone. They are still there."],
                              buttons: [GooseSheetButton(action: GooseAction(label: "Try again") { tries += 1 }, kind: .main)])
                }
            },
            groups: months.keys.sorted(by: >).map { month in
                GooseLibraryGroup(GooseFormatter.month(year: month / 12, month: month % 12 + 1), count: months[month]?.count, items: months[month] ?? [])
            },
            row: { night in
                SleepNightRow(night: night, today: model.today) {
                    model.selectDay(night.day)
                    navigator?.open(.instrument(.nightBreakdown))
                }
            },
            empty: {
                if case .done = all { GooseEmptyState(title: "No nights yet", sentence: "Wear the strap while you sleep. Each night stands here.") }
            }
        )
        .task(id: "\(through)|\(model.bundleSerial)|\(model.mode.rawValue)|\(tries)") {
            let day = through, now = model.sessionNow()
            let read: RecoveryRead<[SleepHistoryRead.Night]>
            do {
                read = .done(try await model.readStrapStore { whoop in
                    try await SleepHistoryRead.all(through: day, reader: try GooseLiveInputs.reader(whoop), now: now)
                })
            } catch { read = .notLoaded }
            if !Task.isCancelled { all = read }
        }
        .accessibilityIdentifier("screen.sleepAllNights")
    }
}
