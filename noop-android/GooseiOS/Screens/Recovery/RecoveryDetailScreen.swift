import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// Recovery for one day: the score, the nights before it, what moved it, the night it came from, what was on board, and the two
/// switches that keep a day out of the usual ranges. The twin of `RecoveryScreen.kt`.
///
/// It works nothing out. The day comes from `GooseAppModel.selectedRead`, the rest from the core (`RecoveryScoring`,
/// `RecoveryBoard`), and which word stands for what is missing from `RecoveryWords`. Each read belongs to one day, so nothing of
/// another day ever stands under this date.
struct RecoveryDetailScreen: View {
    static let ranges = [7, 14, 30, 90]

    private enum Flag { case rest, sick }

    /// Where the user last put a switch. It is gone once the day has been read again. With a `problem` it was not saved.
    private struct Flip {
        let day: PkLocalDate
        let flag: Flag
        let on: Bool
        /// It was the button of the card, so what went wrong stands under that.
        var isFromCard = false
        var problem: String?
        var canRetry = true
    }

    private struct ReadKey: Equatable {
        let mode: GooseDataMode
        let serial: Int
        let day: PkLocalDate
        /// The day's own doses, for what was on board. Nothing until the day is there.
        let inputs: SubstancesInputs?
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    // The view's own store, so the sample can have one of its own.
    @AppStorage(UnitPrefs.systemKey) private var storedSystem = ""
    @AppStorage(UnitPrefs.temperatureKey) private var storedTemperature = ""

    @State private var range = RecoveryDetailScreen.ranges[0]
    @State private var scoringRead: (key: ReadKey, read: RecoveryRead<RecoveryScoring>)?
    @State private var boardRead: (key: ReadKey, read: RecoveryRead<RecoveryBoard>)?
    @State private var flip: Flip?
    @State private var showsScoring = false

    private var readKey: ReadKey {
        ReadKey(mode: model.mode, serial: model.bundleSerial, day: day, inputs: bundle?.inputs.substances)
    }

    var body: some View {
        let key = readKey
        GooseDetailPage(header: header, card: { card }, figure: { figure }, stateLine: { stateLine }, history: { history },
                        parts: [contributors], source: [night, onBoard], switches: [baselines], related: [related])
            .sheet(isPresented: $showsScoring) {
                scoringSheet
                    .environment(\.gooseTheme, theme)
                    .preferredColorScheme(.dark)
            }
            .task(id: key) { await readScoring(key) }
            .task(id: key) { await readBoard(key) }
            .accessibilityIdentifier("screen.recoveryDetail")
    }

    // MARK: - The day

    private var day: PkLocalDate { model.selectedDay }
    private var isToday: Bool { day == model.today }
    private var bundle: GooseSnapshotBundle? { model.selectedRead.bundle }
    private var hasFailed: Bool { model.selectedRead.error != nil }
    private var zone: PkZone { .timeZone(bundle?.timeZone ?? model.sessionSnapshot().zone) }
    private var scoring: RecoveryRead<RecoveryScoring> { scoringRead.flatMap { $0.key == readKey ? $0.read : nil } ?? .loading }
    private var boardNow: RecoveryRead<RecoveryBoard> { boardRead.flatMap { $0.key == readKey ? $0.read : nil } ?? .loading }

    private var temperature: GooseTemperatureUnit {
        let system = UnitSystem(rawValue: storedSystem) ?? .metric
        return UnitPrefs.resolveTemperature(system: system, override: storedTemperature) == .fahrenheit ? .fahrenheit : .celsius
    }

    private func readScoring(_ key: ReadKey) async {
        let now = model.sessionNow()
        let read: RecoveryRead<RecoveryScoring>
        do {
            read = .done(try await model.readStrapStore { whoop in
                try await RecoveryScoring.read(key.day, reader: try GooseLiveInputs.reader(whoop), now: now)
            })
        } catch { read = .notLoaded }
        if !Task.isCancelled, key == readKey { scoringRead = (key, read) }
    }

    /// The bedtime is the core's for the evening before the night woken from on `day`.
    private func readBoard(_ key: ReadKey) async {
        guard let inputs = key.inputs else { return }
        let read: RecoveryRead<RecoveryBoard>
        do {
            let evening = key.day.plusDays(-1)
            let bed = try await model.readBedtime(on: evening)
            read = .done(try await Task.detached { try RecoveryBoard.read(evening: evening, planned: bed.known, inputs: inputs) }.value)
        } catch { read = .notLoaded }
        if !Task.isCancelled, key == readKey { boardRead = (key, read) }
    }

    // MARK: - Header and card

    private var header: GooseHeader {
        let openStrap: (() -> Void)? = navigator.map { nav in
            { if let strap { strap.open(nav, openURL) } else { nav.open(.strapHubAndDevices) } }
        }
        return GooseHeader(
            title: "Recovery", back: GooseAction(label: "Back") { dismiss() },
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
            GooseCard(title: GooseFormatter.dayDidNotLoad(day, today: model.today), lines: isToday ? [error] : [error, "Other days still work."],
                      buttons: isToday ? [again] : [back, again])
        } else if let bundle, bundle.night?.settled != false, scoring.answer?.drivers.feverFlagged == true,
                  !RecoveryWords.isMarkedUnwell(bundle, on: day) {
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                GooseCard(title: "Possible sign of illness",
                          lines: ["Skin temperature was well above usual in this night."]
                              + (bundle.today.metrics.recoveryPct == nil ? [] : ["The score is unchanged."]),
                          buttons: [GooseSheetButton(action: GooseAction(label: "Mark as sick", enabled: !model.writing) {
                              turn(.sick, true, fromCard: true)
                          }, kind: .main)])
                if let flip, flip.isFromCard, flip.day == day, let problem = flip.problem { GooseProblemLine(text: problem) }
            }
        }
    }

    // MARK: - The figure

    private var figureShown: GooseShown {
        if hasFailed { return .missing(.notLoaded) }
        return bundle.map { RecoveryWords.score($0) } ?? .loading
    }

    private var figure: some View {
        GooseFigure(shown: figureShown, size: .large, supporting: supporting)
    }

    /// Beside a score its band and how it compares. Beside a missing one how far a new user is, or the last score under its own date.
    private var supporting: GooseSupporting? {
        guard let bundle else { return nil }
        if let score = bundle.today.metrics.recoveryPct, let band = RecoveryWords.band(score) {
            return .reading(label: band.word, shown: RecoveryWords.against7Days(score, bundle), line: "vs 7 days", tone: band.tone)
        }
        if let calibration = bundle.calibration, calibration.nightsUntilRecovery > 0 {
            return .reading(label: "Nights so far",
                            shown: .value(GooseFormatter.nightsSoFar(calibration.validNights, need: GooseCalibrationStage.seedNights)),
                            line: GooseFormatter.moreToFirstScore(calibration.nightsUntilRecovery))
        }
        guard let last = RecoveryWords.lastScore(bundle) else { return nil }
        return .reading(label: GooseFormatter.lastScore(last.day, today: model.today), shown: .value(GooseFormatter.percent(last.score)),
                        line: isToday ? "Not for last night" : "Not for that night")
    }

    @ViewBuilder private var stateLine: some View {
        if let bundle {
            if bundle.today.metrics.recoveryPct != nil {
                // Nights whose stored scores are of an older build, the week before the day included.
                if let words = bundle.rebuildWords(for: day.plusDays(-6).description) {
                    GooseText(words, role: .body)
                } else if bundle.nightHr.isEmpty, let source = RecoveryWords.source(bundle, on: day) {
                    // The phone has nothing to work this score out from, so the page says whose it is.
                    GooseText(source, role: .body)
                }
            } else if case .missing(let reason) = figureShown {
                missingLine(reason, bundle)
            }
        }
    }

    @ViewBuilder private func missingLine(_ reason: GooseMissing, _ bundle: GooseSnapshotBundle) -> some View {
        switch reason {
        case .settling:
            GooseText("Last night is still settling", role: .body)
        case .noSleep:
            titled(isToday ? "No sleep found last night" : "No sleep found that night", "There was no stretch of sleep to score.")
        case .notWorn:
            titled(isToday ? "Not worn last night" : "Not worn that night", "The strap was off, so there is nothing to score.")
        case .watchOnly:
            titled(isToday ? "Only a watch last night" : "Only a watch that night",
                   "A watch measures another kind of HRV, so there is no Recovery from it.")
        case .noNights:
            GooseText("Wear the strap while you sleep. A score compares a night with your own usual ones.", role: .body)
        case .tooFewNights:
            GooseText("A score compares a night with your own usual ones.", role: .body)
        case .tooFewCleanBeats, .notEnoughHeartRate:
            let metrics = bundle.today.metrics
            GooseText(GooseFormatter.needs(.recovery(has: metrics.hrvMs != nil, hasRestingHeartRate: metrics.restingHrBpm != nil)), role: .body)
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
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                edgeToEdge {
                    GooseNightPlot(nights: nights, colour: .bands, chosen: day, today: model.today, guides: RecoveryWords.guides,
                                   spoken: "Recovery") { model.selectDay($0) }
                }
                GooseChoice(options: Self.ranges.map { GooseChoiceOption(id: String($0), label: GooseFormatter.counted($0, "night")) },
                            selected: String(range), layout: .range) { range = Int($0) ?? range }
            }
            VStack(alignment: .leading, spacing: 0) {
                ForEach(summary, id: \.self) { GooseText($0, role: .detail) }
            }
        }
    }

    private var nights: [GooseNight] {
        if let bundle { return RecoveryWords.nights(bundle, count: range, scoring: scoring.answer) }
        return (0..<range).reversed().map {
            GooseNight(day: day.plusDays(-Int64($0)), shown: hasFailed ? .missing(.notLoaded) : .loading, height: 0)
        }
    }

    private var summary: [String] {
        if hasFailed { return [GooseMissing.notLoaded.text] }
        return bundle.map { RecoveryWords.summary($0, count: range) } ?? [GooseFormatter.loading(day, today: model.today)]
    }

    // MARK: - Contributors

    private var contributors: GooseSection {
        if let bundle, RecoveryWords.hasNoNight(bundle) {
            return said("Contributors", "HRV, resting heart rate, sleep performance, respiratory rate and skin temperature all need a night of sleep.")
        }
        return GooseSection("Contributors") {
            ForEach(RecoveryPart.allCases, id: \.self) { contributor($0) }
        } note: {
            RecoveryTrackKey(night: isToday ? "Last night" : "This night")
        }
    }

    private func contributor(_ part: RecoveryPart) -> some View {
        let words = bundle.flatMap { bundle in
            scoring.isRead ? RecoveryPartWords(part, bundle: bundle, scoring: scoring.answer, temperature: temperature) : nil
        }
        let shown = words?.shown ?? (hasFailed ? .missing(.notLoaded) : .loading)
        return GooseContributorRow(name: part.name, shown: shown, track: words?.track ?? part.track(), points: words?.points,
                                   note: words?.note ?? "", domain: part == .sleep ? .sleep : nil) {
            navigator?.open(.metricHistory(metricKey: part.historyKey))
        }
    }

    // MARK: - The night

    private var nightTitle: String { isToday ? "Last night" : "The night before" }

    /// A section with nothing to draw keeps its title and says why.
    private func said(_ title: String, _ words: String, count: Int? = nil) -> GooseSection {
        GooseSection(title, count: count, rows: {}, above: { GooseText(words, role: .body) })
    }

    private var night: GooseSection {
        guard let bundle else {
            return hasFailed ? said(nightTitle, GooseMissing.notLoaded.text)
                : GooseSection(nightTitle, rows: {}, above: { GoosePlaceholder(width: 104) })
        }
        let status = bundle.night, pair = bundle.nightPair, isOpen = status?.settled == false
        if status?.readFailed == true || pair?.failed == true { return said(nightTitle, GooseMissing.notLoaded.text) }
        let zone = self.zone
        guard let arc = bundle.today.sleepArc else {
            if pair?.figures?.hasHours == false { return said(nightTitle, GooseFormatter.onlyNightTotals) }
            // The hours of the plot of levels under it, so an empty night has the same clock.
            let hours = bundle.nightOverlay ?? bundle.pkOverlay
            let reason: GooseMissing = isOpen ? .settling : RecoveryWords.missingScore(bundle)
            return GooseSection(nightTitle, detail: isOpen ? "Heart rate and sleep stages show when the night has settled." : nil,
                                rows: {}, above: {
                edgeToEdge {
                    GooseNightHeart(beats: [], gaps: [GooseNightGap(from: hours.startEpochSec, until: hours.endEpochSec, reason: reason)],
                                    stages: [], form: .strip, start: hours.startEpochSec, end: hours.endEpochSec, zone: zone)
                }
            })
        }
        let start = arc.startEpochSec, end = arc.endEpochSec
        let beats = bundle.nightHr.map { GooseBeat(at: $0.epochSec, bpm: $0.bpm) }
        let stages = isOpen ? [] : bundle.nightStages.compactMap { span in
            RecoveryWords.stage(span.stage).map { GooseNightStage(kind: $0, from: span.startEpochSec, until: span.endEpochSec) }
        }
        let lowest = pair?.figures?.lowestHeartRate.map { GooseBeat(at: Int64($0.at), bpm: $0.bpm) }
        return GooseSection(nightTitle, detail: "Heart rate, beats per minute",
                            fact: GooseFormatter.timeRange(start: start, end: end, zone: zone), rows: {}, above: {
            edgeToEdge {
                if stages.isEmpty, !isOpen {
                    // A night that came without its stages is a line and nothing under it.
                    GooseDayLine(lines: [GooseDayLineSeries(name: nil, readings: beats.map { GooseDayLineReading(at: $0.at, value: $0.bpm) },
                                                            colour: .textPrimary)],
                                 unit: GooseFormatter.heartRate(bpm: 0).parts.first?.unit ?? "", start: start, end: end, zone: zone,
                                 guide: { GooseFormatter.heartRate(bpm: $0).parts.first?.number ?? GooseFormatter.noValue },
                                 read: { RecoveryWords.heartRate(beats, at: $0) }, emptyReason: .notEnoughHeartRate)
                } else {
                    GooseNightHeart(beats: beats, stages: stages, form: .strip, lowest: isOpen ? nil : lowest, start: start, end: end,
                                    zone: zone)
                }
            }
        })
    }

    // MARK: - On board

    private static let boardTitle = "On board overnight"

    private var onBoard: GooseSection {
        guard let bundle, case .done(let board) = boardNow else {
            return hasFailed || boardNow.hasFailed ? said(Self.boardTitle, GooseMissing.notLoaded.text)
                : GooseSection(Self.boardTitle, rows: {}, above: { GoosePlaceholder(width: 104) })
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
                             mark: RecoveryBoard.mark(item.compoundId, bundle), kind: .value(RecoveryBoard.level(item, bundle))) {
                    navigator?.path.append(DoseRoute(compoundId: item.compoundId))
                }
            }
            ForEach(board.withoutLevel, id: \.self) { id in
                GooseListRow(title: GooseAppModel.compoundName(id), mark: RecoveryBoard.mark(id, bundle),
                             kind: .value(.missing(RecoveryBoard.whyNoLevel(id, bundle)))) {
                    navigator?.path.append(DoseRoute(compoundId: id))
                }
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

    // MARK: - The switches

    private var baselines: GooseSection {
        GooseSection("Baselines") {
            // On a past day the switch is about that day alone. Today it stays on until it is turned off.
            row(.rest, title: "Rest mode", detail: isToday ? "Keeps today out of your usual ranges" : "Keeps this day out of your usual ranges")
            row(.sick, title: isToday ? "Sick today" : "Sick that day",
                detail: "Keeps this night's heart rate and HRV out of your usual ranges. The score does not change")
        }
    }

    /// Off until the day is there, because a flip writes to that day.
    @ViewBuilder private func row(_ flag: Flag, title: String, detail: String) -> some View {
        if let bundle, flag == .rest, bundle.isRestModeUnread {
            GooseListRow(title: title, kind: .notYet(GooseMissing.notLoaded.text))
        } else if let bundle {
            let last = flip.flatMap { $0.day == day && $0.flag == flag && !$0.isFromCard ? $0 : nil }
            let stored = isOn(flag, bundle)
            GooseListRow(title: title, detail: detail,
                         kind: .toggle(isOn: last?.problem == nil ? last?.on ?? stored : stored) { turn(flag, $0) },
                         enabled: !model.writing, problem: last?.problem,
                         retry: last.flatMap { last in
                             last.canRetry ? GooseAction(label: "Try again", enabled: !model.writing) { turn(flag, last.on) } : nil
                         })
        } else if hasFailed {
            GooseListRow(title: title, kind: .notYet(GooseMissing.notLoaded.text))
        } else {
            GooseListRow(title: title, detail: detail, kind: .reading(.loading))
        }
    }

    private func isOn(_ flag: Flag, _ bundle: GooseSnapshotBundle) -> Bool {
        switch flag {
        case .rest: bundle.restModeOn
        case .sick: RecoveryWords.isSick(bundle, on: day)
        }
    }

    /// One change at a time: the rows are off while it runs, so the last position is the stored one.
    private func turn(_ flag: Flag, _ on: Bool, fromCard: Bool = false) {
        guard let write = flag == .rest ? model.setRestMode(on) : model.setSick(on) else { return }
        let written = self.day
        flip = Flip(day: written, flag: flag, on: on, isFromCard: fromCard)
        Task {
            if case .failed(let why) = await write.value {
                // A day inside a longer period cannot be changed by itself, so another try would not help.
                let inside = GooseRestModeError.insideLongerPeriod.localizedDescription, cannot = why.contains(inside)
                flip = Flip(day: written, flag: flag, on: on, isFromCard: fromCard,
                            problem: cannot ? inside : RecoveryWords.notSaved(isRest: flag == .rest, wanted: on), canRetry: !cannot)
                return
            }
            // Saved: the position holds until the day is read again, and then what is stored is shown.
            await model.settle()
            let staysSick = flag == .sick && !on && day == written && bundle.map { RecoveryWords.isSick($0, on: written) } == true
            flip = staysSick ? Flip(day: written, flag: flag, on: on, problem: "Another answer of this day still says sick.", canRetry: false) : nil
        }
    }

    // MARK: - Related

    private var related: GooseSection {
        let score = bundle?.today.metrics.recoveryPct
        let isOpen = bundle?.night?.settled == false
        let vitals = isOpen ? nil : bundle.flatMap { bundle in scoring.answer.flatMap { RecoveryWords.vitalsInRange(bundle, scoring: $0) } }
        return GooseSection("Related") {
            GooseListRow(title: "Sleep", detail: bundle.map(RecoveryWords.hasNoNight) == true ? "Add or correct sleep times" : "Stages, times and naps",
                         kind: .link(nil, readout: isOpen ? nil : bundle?.today.metrics.sleepMinutes.map { GooseFormatter.duration(minutes: $0) })) {
                navigator?.open(.instrument(.nightBreakdown))
            }
            if score != nil || isOpen {
                GooseListRow(title: "How it was scored", detail: isOpen ? GooseMissing.settling.text : howSure, kind: .link(),
                             open: isOpen ? nil : { showsScoring = true })
            }
            GooseListRow(title: "Health monitor", detail: vitals ?? "Your vitals against their usual ranges", kind: .link()) {
                navigator?.open(.healthMonitor)
            }
            GooseListRow(title: "Breathe & stress", detail: "Daytime stress, paced breathing", kind: .link()) { navigator?.open(.stressAndBreathe) }
            if let bundle, let source = RecoveryWords.source(bundle, on: day) {
                GooseListRow(title: "Where this came from", detail: source,
                             note: bundle.scores[day.description]?.isBeingWorkedOut == true ? GooseMissing.beingWorkedOut.text : nil, kind: .fact())
            }
        }
    }

    /// How sure the score is and how many nights it rests on. Nothing while it is read.
    private var howSure: String? {
        switch scoring {
        case .loading: return nil
        case .notLoaded: return GooseMissing.notLoaded.text
        case .done(let scoring):
            guard scoring.drivers.inputError == nil else { return GooseMissing.notLoaded.text }
            return GooseConfidence(rawValue: scoring.drivers.confidence).map {
                GooseFormatter.confidence($0, baselineNights: scoring.drivers.baselineNights)
            }
        }
    }

    /// A sheet that only reads: what the score is, what each part did to it, and what it was held against.
    private var scoringSheet: some View {
        GooseSheet(title: "How it was scored", dismiss: { showsScoring = false }) {
            GooseApart(gap: GooseSpacing.s40) {
                GooseRows(inSheet: true) {
                    GooseListRow(title: "Recovery", detail: howSure, kind: .reading(figureShown), inSheet: true)
                    if let bundle, let source = RecoveryWords.source(bundle, on: day) {
                        GooseListRow(title: "Where this came from", detail: source, kind: .fact(), inSheet: true)
                    }
                }
                if let bundle, let scoring = scoring.answer {
                    GooseSection("What each part did") {
                        ForEach(RecoveryPart.allCases, id: \.self) { part in
                            let words = RecoveryPartWords(part, bundle: bundle, scoring: scoring, temperature: temperature)
                            GooseListRow(title: part.name, kind: .reading(words.pointsShown), inSheet: true)
                        }
                    }
                    .drawn(inSheet: true)
                    let held = RecoveryPart.allCases.filter { scoring.baseline($0, on: day) != nil }
                    if !held.isEmpty {
                        GooseSection("Your baseline") {
                            ForEach(held, id: \.self) { part in
                                if let baseline = scoring.baseline(part, on: day) {
                                    GooseListRow(title: part.name, kind: .reading(.value(baseline)), inSheet: true)
                                }
                            }
                        }
                        .drawn(inSheet: true)
                    }
                }
                VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                    GooseText("HRV counts most, then resting heart rate and sleep performance, then respiratory rate and skin temperature.",
                              role: .body)
                    GooseText("Points say how far a part moved the score from where your baseline would have left it. Sleep performance is held "
                              + "against a good night, and skin temperature against no change.", role: .body)
                    if let bundle, bundle.scores[day.description]?.charge?.source == .imported {
                        GooseText("WHOOP worked this score out. The points are what Goose finds in the same night.", role: .body)
                    }
                }
            }
        } footer: {
            EmptyView()
        }
    }
}

/// The three things on a wide track, under the last of them. Its marks are those of `GooseRangeTrack`.
struct RecoveryTrackKey: View {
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

// MARK: - What the page reads

enum RecoveryRead<Answer: Sendable>: Sendable {
    case loading, notLoaded
    case done(Answer)

    var answer: Answer? {
        if case .done(let answer) = self { return answer }
        return nil
    }

    var hasFailed: Bool {
        if case .notLoaded = self { return true }
        return false
    }

    /// It has an answer, or it will have none.
    var isRead: Bool {
        if case .loading = self { return false }
        return true
    }
}

/// One thing that moves the score. The order is the page's, the same every day.
enum RecoveryPart: CaseIterable, Hashable, Sendable {
    case hrv, restingHeartRate, sleep, breathing, skin

    var name: String {
        switch self {
        case .hrv: "HRV"
        case .restingHeartRate: "Resting heart rate"
        case .sleep: "Sleep performance"
        case .breathing: "Respiratory rate"
        case .skin: "Skin temperature"
        }
    }

    /// `ChargeDriver.label`, the core's name for it.
    var driver: String {
        switch self {
        case .hrv: "Heart rate variability"
        case .restingHeartRate: "Resting heart rate"
        case .sleep: "Sleep quality"
        case .breathing: "Respiratory rate"
        case .skin: "Skin temperature"
        }
    }

    /// `ChargeTermProvenance.id` of the parts that are held against a baseline of the user's own.
    var term: String? {
        switch self {
        case .hrv: "hrv"
        case .restingHeartRate: "rhr"
        case .breathing: "resp"
        case .sleep, .skin: nil
        }
    }

    var metric: CoreRead.Metric {
        switch self {
        case .hrv: .hrv
        case .restingHeartRate: .restingHr
        case .sleep: .rest
        case .breathing: .respRate
        case .skin: .skinTemp
        }
    }

    /// Its history, on that measurement.
    var historyKey: String {
        switch self {
        case .hrv: "hrv"
        case .restingHeartRate: "rhr"
        case .sleep: "sleep_performance"
        case .breathing: "resp_rate"
        case .skin: "skin_temp"
        }
    }

    /// The scale is the same every day, so places can be compared from day to day. HRV has the one of Today. The other numbers stand in
    /// `RecoveryPart` of Android too.
    func track(band: GooseTrack.Band? = nil, marker: Double? = nil, earlier: [Double] = []) -> GooseTrack {
        let ends: (low: Double, high: Double) = switch self {
        case .hrv: (TodayScale.hrv.lowerBound, TodayScale.hrv.upperBound)
        case .restingHeartRate: (40, 80)
        case .sleep: (50, 100)
        case .breathing: (10, 20)
        case .skin: (-1.5, 1.5)
        }
        return GooseTrack(scaleLow: ends.low, scaleHigh: ends.high, band: band, marker: marker, earlier: earlier, tone: .good)
    }

    func readout(_ value: Double, _ unit: GooseTemperatureUnit) -> GooseReadout {
        switch self {
        case .hrv: GooseFormatter.hrv(ms: value)
        case .restingHeartRate: GooseFormatter.heartRate(bpm: value)
        case .sleep: GooseFormatter.percent(value)
        case .breathing: GooseFormatter.breathing(perMinute: value)
        case .skin: GooseFormatter.temperatureDifference(celsius: value, unit: unit)
        }
    }

    func range(_ low: Double, _ high: Double, _ unit: GooseTemperatureUnit) -> GooseReadout {
        switch self {
        case .hrv: GooseFormatter.range(low: low, high: high, unit: "ms")
        case .restingHeartRate: GooseFormatter.range(low: low, high: high, unit: "bpm")
        case .sleep: GooseFormatter.range(low: low, high: high, unit: "%")
        case .breathing: GooseFormatter.range(low: low, high: high, unit: "br/min", decimals: 1)
        case .skin: GooseFormatter.temperatureRange(low: low, high: high, unit: unit)
        }
    }
}

/// What the core says about the score of one day and the nights before it.
struct RecoveryScoring: Sendable {
    /// What is usual for one part, for this night.
    struct Usual: Sendable {
        let range: UsualRange
        /// The average of the seven days before, or nothing when too few of them have a reading.
        let before: Double?
        /// The six nights before, the newest first.
        let earlier: [Double]
    }

    var drivers: CoreRead.ChargeDriversOutput
    /// How each night was scored, or why it was not, by ISO day.
    var nights: [String: ChargeProvenance] = [:]
    var hrv: CoreRead.NightReading?
    var restingHeartRate: CoreRead.NightReading?
    var usual: [RecoveryPart: Usual] = [:]

    static func read(_ day: PkLocalDate, reader: StoreReader, now: Date) async throws -> RecoveryScoring {
        let iso = day.description, week = day.plusDays(-7).description
        let first = day.plusDays(-Int64(GooseLiveInputs.journalDays - 1)).description
        let row = try await CoreRead.dayChecked(iso, reader: reader, now: now)
        var scoring = RecoveryScoring(drivers: try await CoreRead.chargeDriversChecked(iso, reader: reader),
                                      hrv: row?.hrvReading, restingHeartRate: row?.restingHrReading)
        for night in try await CoreRead.chargeProvenanceRangeChecked(from: first, to: iso, reader: reader, now: now) {
            scoring.nights[night.day] = night
        }
        let leftOut = try await CoreRead.daysLeftOut(from: week, to: iso, reader: reader)
        for part in RecoveryPart.allCases {
            // An import holds the temperature of the skin itself, which is no difference from usual.
            func isOfThisKind(_ value: Double) -> Bool { part != .skin || SkinTempDisplay.kind(of: value) == .deviation }
            let before = try await CoreRead.seriesChecked(part.metric, from: week, to: iso, reader: reader, now: now)
                .filter { $0.day < iso && !$0.isOpen && isOfThisKind($0.value) }
            var range = try await UsualRange.read(part.metric, before: iso, reader: reader)
            if case .range(_, let high, _) = range, !isOfThisKind(high) {
                range = .tooFew(nights: 0, needed: GooseBaselineStats.usualRangeMinimum)
            }
            scoring.usual[part] = Usual(
                range: range,
                before: GooseBaselineStats.trailingMean(before.filter { !leftOut.contains($0.day) }.map(\.value), excludingNewest: false),
                earlier: Array(before.map(\.value).suffix(6).reversed())
            )
        }
        return scoring
    }

    /// What the score of `day` held this part against, for the parts that have a baseline of the user's own.
    func baseline(_ part: RecoveryPart, on day: PkLocalDate) -> GooseReadout? {
        guard let term = part.term, let held = nights[day.description]?.terms.first(where: { $0.id == term })?.baseline else { return nil }
        return part.readout(held.meanDisplay, .celsius)
    }
}

/// What was on board at bedtime before the night, as the core lists it for that moment.
struct RecoveryBoard: Sendable {
    /// The core's bedtime of that evening. Each level names the moment it is for.
    let momentEpochSec: Int64
    /// It was set, or it is the usual one. An assumed one gets no beam for bed, because nobody goes to bed then.
    let isPlanned: Bool
    let rows: [SubstancesSnapshot.OnBoard]
    let almostGone: [String]
    let withoutLevel: [String]

    var totalCount: Int { rows.count + withoutLevel.count }

    static func read(evening: PkLocalDate, planned: Int64?, inputs: SubstancesInputs) throws -> RecoveryBoard {
        let zone = inputs.zone.pkZone, window = DoseDueSlots.logicalDayWindow(evening, zone: zone)
        let bed = TodaySnapshot.bedtime(windowStart: window.start, windowEnd: window.end, zone: zone, planned: planned)
        var inputs = inputs
        inputs.nowEpochSec = bed.epochSec
        let answer = try SubstancesSnapshot.answer(inputs)
        let order = Dictionary(answer.onBoard.compoundIds.enumerated().map { ($0.element, $0.offset) }, uniquingKeysWith: min)
        return RecoveryBoard(
            momentEpochSec: bed.epochSec, isPlanned: bed.assumed == nil,
            rows: answer.snapshot.onBoard.sorted { (order[$0.compoundId] ?? .max, $0.compoundId) < (order[$1.compoundId] ?? .max, $1.compoundId) },
            almostGone: answer.onBoard.almostGoneIds, withoutLevel: answer.onBoard.withoutLevelIds
        )
    }

    /// The curves of the night. Which ones are drawn is the core's choice, made for bedtime.
    func curves(_ overlay: PkOverlaySnapshot, bundle: GooseSnapshotBundle) -> (drawn: [GooseLevelCurve], others: [String]) {
        var curves: [String: GooseLevelCurve] = [:], choices: [GooseLevelChoice.Curve] = []
        for row in rows {
            guard let lane = overlay.lanes.first(where: { $0.compoundId == row.compoundId }), let spec = bundle.compounds.spec(row.compoundId),
                  let measure = Self.measure(spec) else { continue }
            func level(_ canonical: Double) -> Double { GoosePkSampling.doseUnitLevel(canonical, spec).value }
            curves[row.compoundId] = GooseLevelCurve(
                mark: Self.mark(row.compoundId, bundle), name: GooseAppModel.compoundName(row.compoundId), measure: measure,
                points: zip(overlay.epochsSec, lane.percentOfPeak).map { GooseLevelPoint(at: $0, level: level($1 / 100 * lane.peakCanonical)) },
                peak: level(lane.peakCanonical)
            )
            choices.append(.init(compoundId: row.compoundId, slot: lane.slot,
                                 share: lane.peakCanonical > 0 ? row.activeNowCanonical / lane.peakCanonical : 0))
        }
        let choice = GooseLevelChoice(choices)
        return (choice.drawn.compactMap { curves[$0.compoundId] }, choice.notDrawn.map { GooseAppModel.compoundName($0.compoundId) })
    }

    /// A share of its strongest phase is no amount, so such a compound has its row and no curve.
    private static func measure(_ spec: PkCompoundSpec) -> GooseLevelMeasure? {
        switch spec.model {
        case .saturableEthanol: .bloodAlcohol
        case .phaseEnvelope: nil
        default: .dose(spec.defaultDose.unit)
        }
    }

    static func level(_ row: SubstancesSnapshot.OnBoard, _ bundle: GooseSnapshotBundle) -> GooseShown {
        guard let spec = bundle.compounds.spec(row.compoundId) else { return .missing(.notLoaded) }
        let level = GoosePkSampling.doseUnitLevel(row.activeNowCanonical, spec).value
        return GooseShown.value(measure(spec)?.readout(level) ?? GooseFormatter.percent(level)).withReason()
    }

    static func mark(_ id: String, _ bundle: GooseSnapshotBundle) -> GooseMark {
        guard bundle.compounds.spec(id).map(GoosePkSampling.isDrawn) == true else { return .noCurve }
        return bundle.inputs.today.compoundPlaces?[GooseCompoundPalette.key(id)].map { .place($0) } ?? .neverLogged
    }

    /// Logged that day, and nobody can give a level: no model, or no dose with an amount that can be measured.
    static func whyNoLevel(_ id: String, _ bundle: GooseSnapshotBundle) -> GooseMissing {
        bundle.compounds.spec(id).map(GoosePkSampling.isDrawn) == true ? .notMeasured : .noCurve
    }
}

// MARK: - What the page says

/// Which of the formatter's words belongs to what the core answered. No number is made here.
enum RecoveryWords {
    static let guides = [
        GooseGuide(at: 0.67, label: "High 67"), GooseGuide(at: 0.34, label: "Low 34"),
    ]

    static func score(_ bundle: GooseSnapshotBundle) -> GooseShown {
        bundle.today.metrics.recoveryPct.map { GooseShown.value(GooseFormatter.percent($0)) } ?? .missing(missingScore(bundle))
    }

    /// Why the day has no score. A night that can still change is never called too short.
    static func missingScore(_ bundle: GooseSnapshotBundle) -> GooseMissing {
        guard let night = bundle.night else { return .notLoaded }
        if night.readFailed { return .notLoaded }
        let known = why(night.reason)
        // Neither changes with more nights: a watch's are not counted among them.
        if let known, known == .notWorn || known == .watchOnly { return known }
        if !night.settled { return .settling }
        if bundle.calibration?.stage == .day0Empty { return .noNights }
        if night.rebuilding || bundle.scores[bundle.today.dayIso]?.isBeingWorkedOut == true { return .beingWorkedOut }
        if let known { return known }
        guard let calibration = bundle.calibration, !calibration.canShowRecoveryPct else { return .notLoaded }
        // After more than 14 days without a night the baseline is too old, and one night brings it back.
        return calibration.stage == .stale ? .tooFewNights(have: 0, need: 1)
            : .tooFewNights(have: calibration.validNights, need: GooseCalibrationStage.seedNights)
    }

    /// The core's own reason for a missing score, `ChargeProvenance.reason`. Nothing for one that is no reason, such as `scored`.
    static func why(_ reason: String?, detail: ChargeReasonDetail? = nil) -> GooseMissing? {
        switch reason {
        case ChargeReason.offWrist.wire: .notWorn
        case ChargeReason.noSleep.wire: .noSleep
        case ChargeReason.sleepUnsettled.wire: .settling
        case ChargeReason.hrvMissing.wire, ChargeReason.hrvTooFewBeats.wire, ChargeReason.hrvRefusedOvercount.wire,
             ChargeReason.lowConfidence.wire: .tooFewCleanBeats
        case ChargeReason.watchOnly.wire: .watchOnly
        case ChargeReason.rhrMissing.wire, ChargeReason.rhrTooFewReadings.wire: .notEnoughHeartRate
        case ChargeReason.hrvBaselineCalibrating.wire, ChargeReason.hrvBaselineRecalibrating.wire:
            detail.map { GooseMissing.tooFewNights(have: $0.have, need: $0.need) }
        default: nil
        }
    }

    /// Nothing was slept, or nothing was worn: no part of the score has anything to show.
    static func hasNoNight(_ bundle: GooseSnapshotBundle) -> Bool {
        let metrics = bundle.today.metrics
        guard metrics.recoveryPct == nil, metrics.hrvMs == nil, metrics.restingHrBpm == nil, metrics.sleepMinutes == nil else { return false }
        return [.noSleep, .notWorn, .noNights].contains(missingScore(bundle))
    }

    /// The band's word and its colour, by the core's rule. The page's title says of what.
    static func band(_ score: Double?) -> (word: String, tone: GooseTone)? {
        switch RecoveryScorer.band(score) {
        case .green: ("High", .good)
        case .yellow: ("Middle", .middle)
        case .red: ("Low", .low)
        case nil: nil
        }
    }

    /// `5 of 5 vitals in range`, as the Health monitor judges each of them. Nothing while there is no reading with a range.
    @MainActor static func vitalsInRange(_ bundle: GooseSnapshotBundle, scoring: RecoveryScoring) -> String? {
        let parts: [(key: String, part: RecoveryPart)] = [("resp", .breathing), ("temp", .skin), ("rhr", .restingHeartRate), ("hrv", .hrv)]
        var usual: [String: UsualRange] = [:]
        for (key, part) in parts { usual[key] = scoring.usual[part]?.range }
        let states = HealthMonitorScreen.monitorRows(bundle, usual: usual).map { HealthMonitorScreen.status($0) }
        let inRange = states.filter { $0 == .inRange }.count, judged = inRange + states.filter { $0 == .outOfRange }.count
        return judged > 0 ? GooseFormatter.vitalsInRange(inRange, of: judged) : nil
    }

    /// The nights of the last `count` days, a value for each.
    private static func lane(_ bundle: GooseSnapshotBundle, last count: Int) -> (first: PkLocalDate, values: [Float])? {
        guard let lane = bundle.trends.lanes(days: GooseLiveInputs.journalDays).first(where: { $0.lane == .recovery }),
              let start = PkLocalDate(iso: lane.startDayIso) else { return nil }
        let values = lane.values.values.suffix(count)
        return (start.plusDays(Int64(lane.values.values.count - values.count)), Array(values))
    }

    /// How the score compares with the average of the seven days before it. The core leaves rest and sick days out, and has no
    /// average of too few.
    static func against7Days(_ score: Double, _ bundle: GooseSnapshotBundle) -> GooseShown {
        guard bundle.trends.daysLeftOut != nil else { return .missing(.notLoaded) }
        guard let week = lane(bundle, last: 8) else { return .missing(.notLoaded) }
        let before: [Double?] = bundle.trends.compared(week.values, from: week.first.description).dropLast().map { $0.isFinite ? Double($0) : nil }
        guard let mean = GooseBaselineStats.trailingMean(before, excludingNewest: false) else {
            return .missing(.tooFewNights(have: before.compactMap { $0 }.count, need: MeanStretch.week.daysNeeded))
        }
        return .value(GooseFormatter.points(score - mean))
    }

    /// The newest score before this day, with its own date.
    static func lastScore(_ bundle: GooseSnapshotBundle) -> (day: PkLocalDate, score: Double)? {
        guard let all = lane(bundle, last: GooseLiveInputs.journalDays),
              let index = all.values.indices.dropLast().last(where: { all.values[$0].isFinite }) else { return nil }
        return (all.first.plusDays(Int64(index)), Double(all.values[index]))
    }

    static func nights(_ bundle: GooseSnapshotBundle, count: Int, scoring: RecoveryScoring?) -> [GooseNight] {
        guard let shown = lane(bundle, last: count) else { return [] }
        return shown.values.enumerated().map { index, value -> GooseNight in
            let day = shown.first.plusDays(Int64(index))
            // The column of the page's day is the figure over it.
            if index == shown.values.count - 1 {
                return GooseNight(day: day, shown: Self.score(bundle), height: (bundle.today.metrics.recoveryPct ?? 0) / 100)
            }
            let score = value.isFinite ? Double(value) : nil
            return GooseNight(day: day, shown: score.map { GooseShown.value(GooseFormatter.percent($0)) } ?? .missing(missingNight(day, bundle, scoring)),
                              height: (score ?? 0) / 100)
        }
    }

    private static func missingNight(_ day: PkLocalDate, _ bundle: GooseSnapshotBundle, _ scoring: RecoveryScoring?) -> GooseMissing {
        if bundle.scores[day.description]?.isBeingWorkedOut == true { return .beingWorkedOut }
        // A night the core has nothing about had no sleep to score, as it says for one day.
        guard let night = scoring?.nights[day.description] else { return .noSleep }
        if let known = why(night.reason, detail: night.reasonDetail) { return known }
        let nights = night.terms.first { $0.id == "hrv" }?.baseline?.nightsUsed ?? 0
        return nights < GooseCalibrationStage.seedNights ? .tooFewNights(have: nights, need: GooseCalibrationStage.seedNights) : .notLoaded
    }

    /// `7 nights scored, average 72%`, and what the average leaves out. The average is the core's (`MeanStretch`), over the nights it may
    /// compare. When the nights are of two kinds it is of those Goose scored, and the others are counted.
    static func summary(_ bundle: GooseSnapshotBundle, count: Int) -> [String] {
        guard bundle.trends.daysLeftOut != nil, let span = lane(bundle, last: count) else { return [GooseMissing.notLoaded.text] }
        let compared = bundle.trends.compared(span.values, from: span.first.description)
        var own: [Double] = [], imported: [Double] = []
        for (index, value) in compared.enumerated() where value.isFinite {
            let iso = span.first.plusDays(Int64(index)).description
            if bundle.scores[iso]?.charge?.source == .imported { imported.append(Double(value)) } else { own.append(Double(value)) }
        }
        let isMixed = !own.isEmpty && !imported.isEmpty, averaged = isMixed ? own : own + imported
        let stretch = MeanStretch(days: count)
        var lines: [String] = []
        if let mean = stretch.mean(averaged) {
            lines.append(isMixed ? GooseFormatter.nights(scored: own.count, average: GooseFormatter.percent(mean), imported: imported.count)
                : GooseFormatter.nightsScored(averaged.count, average: mean))
        } else {
            lines.append(GooseMissing.tooFewNights(have: averaged.count, need: stretch.daysNeeded).text)
            if isMixed { lines.append(GooseFormatter.nights(scored: 0, average: GooseFormatter.percent(0), imported: imported.count)) }
        }
        let leftOut = zip(span.values, compared).filter { $0.isFinite && !$1.isFinite }.count
        if let words = GooseFormatter.restOrSickLeftOut(leftOut) { lines.append(words) }
        return lines
    }

    /// Whose score it is. A day without one has nothing to name.
    static func source(_ bundle: GooseSnapshotBundle, on day: PkLocalDate) -> String? {
        guard bundle.today.metrics.recoveryPct != nil, let score = bundle.scores[day.description]?.charge else { return nil }
        return switch score.source {
        case .strap: GooseFormatter.source(.strap)
        case .imported: GooseFormatter.source(.whoopImport)
        case .otherDevice: GooseFormat.scoreWords(score.source, alsoFrom: score.alsoFrom, device: score.device)
        }
    }

    /// "Sick" is answered yes for this day, by the user or by an import. The switch shows it.
    static func isSick(_ bundle: GooseSnapshotBundle, on day: PkLocalDate) -> Bool {
        bundle.inputs.journalEntries.contains {
            $0.day == day.description && $0.answeredYes && JournalRead.normalize($0.question).contains("sick")
        }
    }

    /// The user has said so already, in any of the answers the core leaves a day out for. Then no card asks.
    static func isMarkedUnwell(_ bundle: GooseSnapshotBundle, on day: PkLocalDate) -> Bool {
        JournalRead.feverDays(from: bundle.inputs.journalEntries).contains(day.description)
    }

    /// What is true now, after a flip that was not saved.
    static func notSaved(isRest: Bool, wanted: Bool) -> String {
        switch (isRest, wanted) {
        case (true, true): "Not saved. Rest mode is still off."
        case (true, false): "Not saved. Rest mode is still on."
        case (false, true): "Not saved. This day is not marked as sick."
        case (false, false): "Not saved. This day is still marked as sick."
        }
    }

    static func stage(_ stage: MicroSleepStage) -> GooseNightStageKind? {
        switch stage {
        case .awake: .awake
        case .rem: .rem
        case .light: .light
        case .deep: .deep
        case .unknown: nil
        }
    }

    static func heartRate(_ beats: [GooseBeat], at moment: Int64) -> [(name: String, shown: GooseShown)] {
        guard let beat = beats.min(by: { abs($0.at - moment) < abs($1.at - moment) }), abs(beat.at - moment) <= GooseNightLines.longestSilence / 2
        else { return [] }
        return [(name: "", shown: .value(GooseFormatter.heartRate(bpm: beat.bpm)))]
    }
}

/// One contributor as its row shows it: the day's own number, its place on the scale, the points the core gave it, and what is usual.
struct RecoveryPartWords {
    let shown: GooseShown
    let track: GooseTrack
    let points: Double?
    let note: String

    /// The points as a value of their own, for the sheet.
    var pointsShown: GooseShown {
        if case .missing(let reason) = shown { return .missing(reason) }
        return points.map { .value(GooseFormatter.points($0)) } ?? .missing(.notLoaded)
    }

    /// `scoring` is nothing when it could not be read. The day's own numbers still stand then.
    init(_ part: RecoveryPart, bundle: GooseSnapshotBundle, scoring: RecoveryScoring?, temperature: GooseTemperatureUnit) {
        let metrics = bundle.today.metrics, isOpen = bundle.night?.settled == false
        let measured: Double? = switch part {
        case .hrv: metrics.hrvMs
        case .restingHeartRate: metrics.restingHrBpm
        case .sleep: bundle.scores[bundle.today.dayIso]?.rest?.value
        case .breathing: metrics.respRateBpm
        case .skin: metrics.skinTempDevC
        }
        // What an open night has measured so far can still change.
        let value = isOpen ? nil : measured
        shown = value.map { GooseShown.value(part.readout($0, temperature)) } ?? .missing(isOpen ? .settling : Self.missing(part, bundle, scoring))

        let usual = scoring?.usual[part]
        var band: GooseTrack.Band?
        if case .range(let low, let high, _)? = usual?.range { band = GooseTrack.Band(low: low, high: high) }
        track = part.track(band: band, marker: value, earlier: usual?.earlier ?? [])
        points = value == nil || metrics.recoveryPct == nil ? nil
            : scoring?.drivers.drivers.first { $0.label == part.driver }.map { Double($0.deltaPoints) }
        note = Self.note(part, value, usual, metrics, temperature)
    }

    private static func missing(_ part: RecoveryPart, _ bundle: GooseSnapshotBundle, _ scoring: RecoveryScoring?) -> GooseMissing {
        let whole = RecoveryWords.missingScore(bundle)
        if bundle.today.metrics.recoveryPct == nil, [.notWorn, .noSleep, .noNights, .beingWorkedOut, .settling].contains(whole) { return whole }
        if part == .hrv, whole == .watchOnly { return whole }
        let reading = part == .hrv ? scoring?.hrv : part == .restingHeartRate ? scoring?.restingHeartRate : nil
        switch reading?.missing {
        case .tooFewCleanBeats, .beatsCountedTwice: return .tooFewCleanBeats
        case .tooFewReadings, .noReadings: return .notEnoughHeartRate
        case .tooLittleOfTheSession, .tooFewHours, nil: break
        }
        if part == .sleep, bundle.scores[bundle.today.dayIso]?.isBeingWorkedOut == true { return .beingWorkedOut }
        // A difference needs nights to differ from.
        if part == .skin, let calibration = bundle.calibration, calibration.stage == .seeding {
            return .tooFewNights(have: calibration.validNights, need: GooseCalibrationStage.seedNights)
        }
        return .notMeasured
    }

    /// `Usual 66 to 86 ms. +12 vs 7 days`. Beside sleep performance stands what was slept of what was needed.
    private static func note(_ part: RecoveryPart, _ value: Double?, _ usual: RecoveryScoring.Usual?, _ metrics: GooseDayMetrics,
                             _ unit: GooseTemperatureUnit) -> String {
        var beside: GooseReadout?
        switch part {
        case .sleep:
            if let slept = metrics.sleepMinutes, let need = metrics.sleepNeedMinutes {
                beside = GooseFormatter.slept(minutes: slept, needed: need)
            }
        case .hrv, .restingHeartRate, .breathing:
            if let value, let before = usual?.before {
                beside = GooseFormatter.difference(value - before, decimals: part == .breathing ? 1 : 0, against: "7 days")
            }
        case .skin: break
        }
        switch usual?.range {
        case .range(let low, let high, _):
            let range = part.range(low, high, unit)
            return part == .skin ? GooseFormatter.usualDifference(range) : GooseFormatter.usual(range, difference: beside)
        case .tooFew(let nights, let needed): return GooseMissing.tooFewNights(have: nights, need: needed).text
        case nil: return GooseMissing.notLoaded.text
        }
    }
}
