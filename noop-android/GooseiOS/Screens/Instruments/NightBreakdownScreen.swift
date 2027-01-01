import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// The night that ended on one day: how long it was, the nights before it, what it was made of, its own plot, what was on board, and the
/// night before beside it. The twin of `SleepNightPage.kt`.
///
/// It works nothing out. The day comes from `GooseAppModel.selectedRead`, the rest from the core (`SleepNightRead`, `RecoveryBoard`), and
/// which word stands for what is missing from `SleepWords`. Each read belongs to one day, so nothing of another day ever stands under
/// this date.
struct NightBreakdownScreen: View {
    static let title = "Sleep"
    static let ranges = [7, 14, 30, 90]

    private struct ReadKey: Equatable {
        let mode: GooseDataMode
        let serial: Int
        let day: PkLocalDate
        let night: NightRef?
        /// The day's own doses, for what was on board. Nothing until the day is there.
        let inputs: SubstancesInputs?
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    /// The time the sleep planner plans for. The view's own store, so the sample has one of its own.
    @AppStorage("goose.sleepPlanner.wakeMinutes") private var wakeMinute = 7 * 60

    @State private var range = NightBreakdownScreen.ranges[0]
    @State private var nightRead: (day: PkLocalDate, read: RecoveryRead<SleepNightRead>)?
    @State private var boardRead: (day: PkLocalDate, read: RecoveryRead<RecoveryBoard>)?
    /// It holds from day to day while the page is open, like the range.
    @State private var compares = false
    @State private var showsSource = false
    @State private var edits: SleepEditTarget?

    var body: some View {
        let key = ReadKey(mode: model.mode, serial: model.bundleSerial, day: day, night: bundle?.nightPair?.night?.nightRef,
                          inputs: bundle?.inputs.substances)
        GooseDetailPage(header: header, card: { card }, figure: { figure }, stateLine: { stateLine }, history: { history },
                        parts: [stages], source: [night, onBoard], switches: [compare], related: [related])
            .sheet(isPresented: $showsSource) {
                sourceSheet
                    .environment(\.gooseTheme, theme)
                    .preferredColorScheme(.dark)
            }
            .sheet(item: $edits) { target in
                SleepEditSheet(target: target)
                    .environment(\.gooseTheme, theme)
                    .preferredColorScheme(.dark)
            }
            .navigationDestination(for: SleepNapsRoute.self) { _ in SleepNapsScreen() }
            .task(id: key) { await readNight(key) }
            .task(id: key) { await readBoard(key.day, key.inputs) }
            .accessibilityIdentifier("screen.nightBreakdown")
    }

    // MARK: - The day

    private var day: PkLocalDate { model.selectedDay }
    private var isToday: Bool { day == model.today }
    private var bundle: GooseSnapshotBundle? { model.selectedRead.bundle }
    private var hasFailed: Bool { model.selectedRead.error != nil }
    private var zone: PkZone { .timeZone(bundle?.timeZone ?? model.sessionSnapshot().zone) }
    private var nightNow: RecoveryRead<SleepNightRead> { nightRead.flatMap { $0.day == day ? $0.read : nil } ?? .loading }
    private var boardNow: RecoveryRead<RecoveryBoard> { boardRead.flatMap { $0.day == day ? $0.read : nil } ?? .loading }

    private func readNight(_ key: ReadKey) async {
        guard key.inputs != nil else { return }
        let time = model.sessionSnapshot(), now = time.instant, day = key.day, night = key.night
        let zone = PkZone.timeZone(bundle?.timeZone ?? time.zone)
        let read: RecoveryRead<SleepNightRead>
        do {
            read = .done(try await model.readStrapStore { whoop in
                try await SleepNightRead.read(day, night: night, zone: zone, reader: try GooseLiveInputs.reader(whoop), now: now)
            })
        } catch { read = .notLoaded }
        if !Task.isCancelled { nightRead = (day, read) }
    }

    /// The levels are for the bedtime of the evening before the night woken from on `day`, as the core gives it.
    private func readBoard(_ day: PkLocalDate, _ inputs: SubstancesInputs?) async {
        guard let inputs else { return }
        let read: RecoveryRead<RecoveryBoard>
        do {
            let evening = day.plusDays(-1)
            let planned = try await model.readBedtime(on: evening).known
            read = .done(try await Task.detached { try RecoveryBoard.read(evening: evening, planned: planned, inputs: inputs) }.value)
        } catch { read = .notLoaded }
        if !Task.isCancelled { boardRead = (day, read) }
    }

    // MARK: - Header and card

    private var header: GooseHeader {
        let openStrap: (() -> Void)? = navigator.map { nav in
            { if let strap { strap.open(nav, openURL) } else { nav.open(.strapHubAndDevices) } }
        }
        return GooseHeader(
            title: Self.title, back: GooseAction(label: "Back") { dismiss() },
            trailing: .strap(strap?.state ?? .nonePaired, open: openStrap),
            day: GooseHeaderDay.of(day, today: model.today, syncedAt: strap?.syncedAt,
                                   now: model.sessionSnapshot().epochSeconds, zone: zone,
                                   select: { model.selectDay($0) }, openCalendar: { navigator?.modal = .calendar(.shared) })
        )
    }

    @ViewBuilder private var card: some View {
        if let error = model.selectedRead.error {
            let again = GooseSheetButton(action: GooseAction(label: "Try again") { model.refresh() }, kind: .main)
            let back = GooseSheetButton(action: GooseAction(label: "Go to today") { model.resetToday() }, kind: .secondary)
            GooseCard(title: GooseFormatter.dayDidNotLoad(day, today: model.today), lines: isToday ? [error] : [error, "Other nights still work."],
                      buttons: isToday ? [again] : [back, again])
        }
    }

    // MARK: - The figure

    private var figureShown: GooseShown {
        if hasFailed { return .missing(.notLoaded) }
        return bundle.map { SleepWords.asleep($0) } ?? .loading
    }

    private var figure: some View {
        GooseFigure(shown: figureShown, size: .large, supporting: supporting)
    }

    /// Beside a time asleep how much that was of what was needed. Beside a missing one the last night's, under its own date.
    private var supporting: GooseSupporting? {
        guard let bundle else { return nil }
        let performance = SleepWords.performance(bundle)
        if case .value = figureShown, case .value = performance {
            return .reading(label: "Sleep performance", shown: performance,
                            line: SleepWords.needed(bundle, read: nightNow).map { GooseFormatter.ofNeeded(minutes: $0) })
        }
        guard let last = SleepWords.lastPerformance(bundle) else { return nil }
        return .reading(label: GooseFormatter.lastScore(last.day, today: model.today), shown: .value(GooseFormatter.percent(last.score)),
                        line: isToday ? "Not for last night" : "Not for that night")
    }

    @ViewBuilder private var stateLine: some View {
        if let bundle {
            if case .missing(let reason) = figureShown {
                missingLine(reason)
            } else if let words = bundle.rebuildWords(for: day.plusDays(-6).description) {
                // Nights whose stored scores are of an older build, the week before the day included.
                GooseText(words, role: .body)
            } else if bundle.nightHr.isEmpty, let source = SleepWords.source(bundle) {
                // The phone has nothing to work this night out from, so the page says whose it is.
                GooseText(source, role: .body)
            }
        }
    }

    @ViewBuilder private func missingLine(_ reason: GooseMissing) -> some View {
        switch reason {
        case .settling:
            GooseText("Last night is still settling", role: .body)
        case .noSleep:
            titled(isToday ? "No sleep found last night" : "No sleep found that night", "There was no stretch of sleep to score.")
        case .notWorn:
            titled(isToday ? "Not worn last night" : "Not worn that night", "The strap was off, so there is nothing to score.")
        case .noNights:
            GooseText("Wear the strap while you sleep. The night stands here once it has synced.", role: .body)
        default:
            EmptyView()
        }
    }

    private func titled(_ title: String, _ line: String) -> some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s4) {
            GooseText(title, role: .rowTitle)
            GooseText(line, role: .body)
        }
    }

    // MARK: - The nights

    private var history: some View {
        let nights = nights
        return VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                edgeToEdge {
                    GooseNightPlot(nights: nights.columns, colour: .domain(.sleep), chosen: day, today: model.today, guides: nights.guides,
                                   spoken: "Time asleep") { model.selectDay($0) }
                }
                GooseChoice(options: Self.ranges.map { GooseChoiceOption(id: String($0), label: GooseFormatter.counted($0, "night")) },
                            selected: String(range), layout: .range) { range = Int($0) ?? range }
            }
            VStack(alignment: .leading, spacing: 0) {
                ForEach(summary, id: \.self) { GooseText($0, role: .detail) }
            }
        }
    }

    private var nights: (columns: [GooseNight], guides: [GooseGuide]) {
        if let bundle { return SleepWords.nights(bundle, read: nightNow, count: range) }
        let columns = (0..<range).reversed().map {
            GooseNight(day: day.plusDays(-Int64($0)), shown: hasFailed ? .missing(.notLoaded) : .loading, height: 0)
        }
        return (columns, [])
    }

    private var summary: [String] {
        if hasFailed { return [GooseMissing.notLoaded.text] }
        return bundle.map { SleepWords.summary($0, read: nightNow, count: range) } ?? [GooseFormatter.loading(day, today: model.today)]
    }

    // MARK: - The stages

    private var stages: GooseSection {
        GooseSection("Stages") {
            if let bundle {
                ForEach(SleepWords.stages(bundle, read: nightNow), id: \.kind) { stage in
                    GooseContributorRow(name: stage.kind.text, shown: stage.shown, track: stage.track, share: stage.share, note: stage.note,
                                        domain: stage.kind.role, swatch: stage.kind.role, open: openStage(stage.kind))
                }
            } else {
                ForEach(GooseNightStageKind.listed, id: \.self) { kind in
                    GooseContributorRow(name: kind.text, shown: hasFailed ? .missing(.notLoaded) : .loading, track: kind.track(), note: "",
                                        domain: kind.role, open: openStage(kind))
                }
            }
        } note: {
            SleepTrackKey(night: isToday ? "Last night" : "This night")
        }
    }

    private func openStage(_ kind: GooseNightStageKind) -> (() -> Void)? {
        kind.historyKey.map { key in { navigator?.open(.metricHistory(metricKey: key)) } }
    }

    // MARK: - The night

    private var nightTitle: String { isToday ? "Last night" : "The night before" }

    /// A section with nothing to draw keeps its title and says why.
    private func said(_ title: String, _ words: String, count: Int? = nil) -> GooseSection {
        GooseSection(title, count: count, rows: {}, above: { GooseText(words, role: .body) })
    }

    private func waits(_ title: String) -> GooseSection { GooseSection(title, rows: {}, above: { GoosePlaceholder(width: 104) }) }

    private var night: GooseSection {
        guard let bundle else { return hasFailed ? said(nightTitle, GooseMissing.notLoaded.text) : waits(nightTitle) }
        if SleepWords.hasFailed(bundle) { return said(nightTitle, GooseMissing.notLoaded.text) }
        let isOpen = SleepWords.isOpen(bundle), zone = self.zone
        guard let night = bundle.nightPair?.night else {
            if bundle.nightPair?.figures?.hasHours == false { return said(nightTitle, GooseFormatter.onlyNightTotals) }
            // The hours of the plot of levels under it, so an empty night has the same clock.
            let hours = bundle.nightOverlay ?? bundle.pkOverlay
            return GooseSection(nightTitle, detail: isOpen ? "Heart rate and sleep stages show when the night has settled." : nil,
                                rows: {}, above: {
                edgeToEdge {
                    GooseNightHeart(beats: [], gaps: [GooseNightGap(from: hours.startEpochSec, until: hours.endEpochSec, reason: SleepWords.missing(bundle))],
                                    stages: [], form: .levels, start: hours.startEpochSec, end: hours.endEpochSec, zone: zone)
                }
            })
        }
        let start = Int64(night.startTs), end = Int64(night.endTs)
        let beats = bundle.nightHr.map { GooseBeat(at: $0.epochSec, bpm: $0.bpm) }
        let stages = isOpen ? [] : bundle.nightStages.compactMap { span in
            RecoveryWords.stage(span.stage).map { GooseNightStage(kind: $0, from: span.startEpochSec, until: span.endEpochSec) }
        }
        let lowest = isOpen ? nil : bundle.nightPair?.figures?.lowestHeartRate
        return GooseSection(nightTitle, detail: stages.isEmpty ? "Heart rate, beats per minute" : "Heart rate, beats per minute, then stages",
                            fact: GooseFormatter.timeRange(start: start, end: end, zone: zone)) {
            GooseListRow(title: "In bed", detail: isOpen ? nil : night.efficiency.map { GooseFormatter.efficient(percent: $0 * 100) },
                         kind: .reading(isOpen ? .missing(.settling) : .value(GooseFormatter.duration(minutes: Double(end - start) / 60))))
            GooseListRow(title: "Lowest heart rate", detail: lowest.flatMap { low in
                Self.fellAsleep(night).map { GooseFormatter.afterFallingAsleep(Int64(low.at), fellAsleep: $0) }
            }, kind: .reading(lowest.map { .value(GooseFormatter.heartRate(bpm: $0.bpm)) } ?? .missing(isOpen ? .settling : .notEnoughHeartRate)))
            if !isOpen, night.unstagedMinutes >= 1 {
                GooseListRow(title: "Without a stage", detail: "The strap read too little to tell",
                             kind: .reading(.value(GooseFormatter.duration(minutes: night.unstagedMinutes))))
            }
        } above: {
            edgeToEdge {
                if stages.isEmpty, !isOpen {
                    // A night that came without its stages is a line and nothing under it.
                    GooseDayLine(lines: [GooseDayLineSeries(name: nil, readings: beats.map { GooseDayLineReading(at: $0.at, value: $0.bpm) },
                                                            colour: .textPrimary)],
                                 unit: GooseFormatter.heartRate(bpm: 0).parts.first?.unit ?? "", start: start, end: end, zone: zone,
                                 guide: { GooseFormatter.heartRate(bpm: $0).parts.first?.number ?? GooseFormatter.noValue },
                                 read: { RecoveryWords.heartRate(beats, at: $0) }, emptyReason: .notEnoughHeartRate)
                } else {
                    GooseNightHeart(beats: beats, stages: stages, form: .levels, lowest: lowest.map { GooseBeat(at: Int64($0.at), bpm: $0.bpm) },
                                    start: start, end: end, zone: zone)
                }
            }
        }
    }

    /// The start of the first stage that is sleep.
    private static func fellAsleep(_ night: CoreRead.Night) -> Int64? {
        night.stages.first { ["light", "deep", "rem", "asleep"].contains($0.stage) }.map { Int64($0.start) }
    }

    // MARK: - On board

    private static let boardTitle = "On board overnight"

    private var onBoard: GooseSection {
        guard let bundle, case .done(let board) = boardNow else {
            return hasFailed || boardNow.hasFailed ? said(Self.boardTitle, GooseMissing.notLoaded.text) : waits(Self.boardTitle)
        }
        let gone = GooseFormatter.almostGone(board.almostGone.map(GooseAppModel.compoundName))
        guard !board.rows.isEmpty || !board.withoutLevel.isEmpty else {
            return said(Self.boardTitle, gone ?? "Nothing was on board that night.", count: 0)
        }
        let overlay = bundle.nightOverlay ?? bundle.pkOverlay, hasNight = bundle.today.sleepArc != nil
        let plot = board.curves(overlay, bundle: bundle), zone = self.zone
        return GooseSection(
            Self.boardTitle, count: board.totalCount,
            detail: hasNight ? nil : GooseFormatter.noSleepTimes(start: overlay.startEpochSec, end: overlay.endEpochSec, zone: zone)
        ) {
            ForEach(board.rows, id: \.compoundId) { item in
                GooseListRow(title: GooseAppModel.compoundName(item.compoundId),
                             detail: GooseFormatter.at(board.momentEpochSec, zone: zone), note: item.dosesLeftOut?.text,
                             mark: RecoveryBoard.mark(item.compoundId, bundle), kind: .value(RecoveryBoard.level(item, bundle)),
                             open: openCompound(item.compoundId))
            }
            ForEach(board.withoutLevel, id: \.self) { id in
                GooseListRow(title: GooseAppModel.compoundName(id), mark: RecoveryBoard.mark(id, bundle),
                             kind: .value(.missing(RecoveryBoard.whyNoLevel(id, bundle))), open: openCompound(id))
            }
        } note: {
            if let gone { GooseText(gone, role: .detail) }
        } above: {
            if !plot.drawn.isEmpty {
                edgeToEdge {
                    GooseLevelPlot(curves: plot.drawn, others: plot.others, start: overlay.startEpochSec, end: overlay.endEpochSec, zone: zone,
                                   now: isToday ? bundle.today.nowEpochSec : nil,
                                   bed: board.isPlanned && (overlay.startEpochSec...overlay.endEpochSec).contains(board.momentEpochSec) ? board.momentEpochSec : nil,
                                   height: GooseDayLineHeight.plot.rawValue)
                }
            }
        }
    }

    private func openCompound(_ id: String) -> (() -> Void)? {
        navigator.map { nav in { nav.path.append(DoseRoute(compoundId: id)) } }
    }

    // MARK: - The night before

    private var compare: GooseSection {
        let title = GooseFormatter.shortDate(day.plusDays(-1), today: model.today)
        return GooseSection("Compare") {
            if let bundle {
                if let why = SleepWords.whyNotCompared(bundle) {
                    GooseListRow(title: title, kind: .notYet(why))
                } else {
                    GooseListRow(title: title, detail: "Sets that night beside this one", kind: .toggle(isOn: compares) { compares = $0 })
                    if compares {
                        ForEach(SleepWords.compared(bundle, read: nightNow.answer)) { row in
                            GooseListRow(title: row.name, detail: row.line, kind: .reading(row.before))
                        }
                    }
                }
            } else if hasFailed {
                GooseListRow(title: title, kind: .notYet(GooseMissing.notLoaded.text))
            } else {
                GooseListRow(title: title, kind: .reading(.loading))
            }
        }
    }

    // MARK: - Related

    private var related: GooseSection {
        let why: String? = hasFailed ? GooseMissing.notLoaded.text : nil
        return GooseSection("Related") {
            GooseListRow(title: "Sleep planner", detail: tonight, kind: .link(), open: navigator.map { nav in { nav.open(.sleepPlanner) } })
            GooseListRow(title: "Sleep history", detail: recorded, kind: .link(), open: open(.sleepHistoryAndPlanner))
            GooseListRow(title: "Timeline", detail: "Your doses, meals and workouts", kind: .link(), open: open(.instrument(.timeline36h)))
            if let why {
                ForEach(["Edit this night", "Naps", "Where this came from"], id: \.self) { GooseListRow(title: $0, kind: .notYet(why)) }
            } else if let bundle {
                let night = bundle.nightPair?.night
                if let night, let ref = night.nightRef, ref.logicalDay == day.description,
                   ref.startTs == night.startTs, ref.endTs == night.endTs,
                   let storeId = bundle.storesId, storeId == model.store.id, bundle.mode == model.mode, !SleepWords.isOpen(bundle) {
                    GooseListRow(title: "Edit this night", detail: "Times and stages", kind: .link(), enabled: !model.writing) {
                        edits = SleepEditTarget(ref: ref, day: day, zone: bundle.timeZone, source: bundle.mode,
                                                session: model.sources.modeGeneration, storeId: storeId)
                    }
                } else {
                    GooseListRow(title: "Edit this night", kind: .notYet(night == nil ? SleepWords.missing(bundle).text
                        : SleepWords.isOpen(bundle) ? GooseMissing.settling.text : "This night cannot be edited"))
                }
                GooseListRow(title: "Naps", detail: naps, kind: .link(), open: navigator.map { nav in { nav.path.append(SleepNapsRoute()) } })
                if let source = SleepWords.source(bundle) {
                    GooseListRow(title: "Where this came from", detail: source, kind: .link()) { showsSource = true }
                }
            }
        }
    }

    private func open(_ route: GooseRoute) -> (() -> Void)? { navigator.map { nav in { nav.open(route) } } }

    private var recorded: String? {
        guard !hasFailed else { return GooseMissing.notLoaded.text }
        guard let pair = bundle?.nightPair else { return nil }
        return pair.failed ? GooseMissing.notLoaded.text : GooseFormatter.counted(pair.nightsRecorded, "night")
    }

    private var naps: String? {
        switch nightNow {
        case .loading: nil
        case .notLoaded: GooseMissing.notLoaded.text
        case .done(let read): read.naps.isEmpty ? "None" : GooseFormatter.counted(read.naps.count, "nap")
        }
    }

    /// Tonight's bedtime as the core gives it for today, and the next time the clock shows the wake time.
    private var tonight: String? {
        guard let today = model.presentBundle else { return nil }
        let bed = today.today.bedtimeEpochSec, zone = PkZone.timeZone(today.timeZone)
        return GooseFormatter.tonight(bed: bed, wake: SleepWords.wake(after: bed, minute: wakeMinute, zone: zone), zone: zone)
    }

    // MARK: - Where it came from

    /// A sheet that only reads: whose night it is, and how much of it the strap read.
    private var sourceSheet: some View {
        GooseSheet(title: "Where this came from", dismiss: { showsSource = false }) {
            GooseApart(gap: GooseSpacing.s40) {
                if let bundle {
                    GooseRows(inSheet: true) {
                        if let source = SleepWords.source(bundle) {
                            GooseListRow(title: GooseFormatter.shortDate(day, today: model.today), detail: source, kind: .fact(), inSheet: true)
                        }
                        if let recorded = nightNow.answer?.recorded, let start = recorded.detectorStartTs, let end = recorded.detectorEndTs {
                            GooseListRow(title: "Found by the strap", kind: .fact(GooseFormatter.timeRange(start: Int64(start), end: Int64(end), zone: zone)),
                                         inSheet: true)
                        }
                    }
                }
                if let coverage = nightNow.answer?.recorded?.coverage, coverage.expectedSeconds > 0 {
                    GooseSection("What the strap read") {
                        ForEach(Self.streams(coverage), id: \.name) { stream in
                            GooseListRow(title: stream.name, kind: .reading(.value(GooseFormatter.percent(
                                Double(stream.seconds) / Double(coverage.expectedSeconds) * 100))), inSheet: true)
                        }
                    }
                    .drawn(inSheet: true)
                    GooseText("Each is the share of the night in which the strap had such a reading.", role: .body)
                } else {
                    GooseText(nightNow.hasFailed ? GooseMissing.notLoaded.text : "The strap did not record this night, so there are no readings to list.",
                              role: .body)
                }
            }
        } footer: {
            EmptyView()
        }
    }

    private static func streams(_ coverage: SleepStreamCoverage) -> [(name: String, seconds: Int)] {
        [("Heart rate", coverage.hrSeconds), ("Every beat", coverage.rrSeconds), ("Movement", coverage.gravitySeconds),
         ("Skin temperature", coverage.skinTempSeconds)]
    }
}

/// The three things on a wide track, under the last of them. Its marks are those of `GooseRangeTrack`. Recovery has the same key, for
/// itself alone (`RecoveryTrackKey`).
private struct SleepTrackKey: View {
    let night: String
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        GooseFlowLayout(spacing: GooseSpacing.s16, lineSpacing: GooseSpacing.s4) {
            entry(night, width: 3, height: 12, colour: theme.color(.nowBeam))
            entry("Six nights before", width: 1.5, height: 12, colour: theme.color(.textPrimary, opacity: 0.6))
            entry("Usual range", width: 16, height: 6, colour: theme.color(.textSecondary, opacity: 0.6))
        }
    }

    private func entry(_ words: String, width: CGFloat, height: CGFloat, colour: Color) -> some View {
        HStack(spacing: GooseSpacing.s8) {
            Capsule().fill(colour).frame(width: width, height: height)
            GooseText(words, role: .detail)
        }
    }
}
