import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// Strain for one day: the figure, the days before it, the zones and the sessions it is made of, and the day as a line. The twin of
/// `StrainDayScreen.kt`.
///
/// It works nothing out. The day comes from `GooseAppModel.selectedRead`, the rest from the core (`StrainDay`), and which word stands
/// for what is missing from `StrainWords`. Each read belongs to one day, so nothing of another day ever stands under this date.
struct StrainAndWorkoutsScreen: View {
    var body: some View { StrainPage() }

    /// Converts stored `0–100` Effort (`WorkoutRow.strain`) to WHOOP `0–21` strain.
    nonisolated static func validStrain(_ workout: WorkoutRow) -> Double? {
        guard let s = workout.strain, s.isFinite else { return nil }
        return GooseLiveInputs.whoopStrain(fromEffort: s)
    }

    nonisolated static func energyKey(_ row: WorkoutRow) -> String { "\(row.startTs)|\(row.sport)|\(row.source)" }
}

private struct StrainPage: View {
    static let ranges = [7, 14, 30, 90]

    private struct ReadKey: Equatable {
        let mode: GooseDataMode
        let serial: Int
        let day: PkLocalDate
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    // The view's own store, so the sample can have one of its own.
    @AppStorage(UnitPrefs.systemKey) private var storedSystem = ""

    @State private var range = StrainPage.ranges[0]
    @State private var dayRead: (day: PkLocalDate, read: RecoveryRead<StrainDay>)?
    @State private var showsSource = false

    var body: some View {
        let key = ReadKey(mode: model.mode, serial: model.bundleSerial, day: day)
        GooseDetailPage(header: header, card: { card }, figure: { figure }, stateLine: { stateLine }, history: { history },
                        parts: [zones, activity], source: [theDay], earlier: [earlier], related: [related])
            .navigationDestination(for: WorkoutRoute.self) { WorkoutScreen(route: $0) }
            .navigationDestination(for: SessionsRoute.self) { SessionsScreen(route: $0) }
            .sheet(isPresented: $showsSource) {
                sourceSheet
                    .environment(\.gooseTheme, theme)
                    .preferredColorScheme(.dark)
            }
            .onAppear {
                if model.takeLaunchRoute(.liveWorkout) != nil {
                    navigator?.open(.liveWorkout)
                }
            }
            .task(id: key) { await read(key.day) }
            .accessibilityIdentifier("screen.strainAndWorkouts")
    }

    // MARK: - The day

    private var day: PkLocalDate { model.selectedDay }
    private var isToday: Bool { day == model.today }
    private var bundle: GooseSnapshotBundle? { model.selectedRead.bundle }
    private var hasFailed: Bool { model.selectedRead.error != nil }
    private var timeZone: TimeZone { bundle?.timeZone ?? model.sessionSnapshot().zone }
    private var zone: PkZone { .timeZone(timeZone) }
    private var now: Int64 { model.sessionSnapshot().epochSeconds }
    private var strainDay: RecoveryRead<StrainDay> { dayRead.flatMap { $0.day == day ? $0.read : nil } ?? (hasFailed ? .notLoaded : .loading) }

    private func read(_ day: PkLocalDate) async {
        // A golden fixture has no store, so nothing is asked of one.
        guard !model.isFixtureLaunch else {
            dayRead = (day, .done(StrainDay()))
            return
        }
        let time = model.sessionSnapshot(), now = time.instant, today = model.today
        let zone = PkZone.timeZone(bundle?.timeZone ?? time.zone), body = model.analysis.entered
        let read: RecoveryRead<StrainDay>
        do {
            read = .done(try await model.readStrapStore { whoop in
                try await StrainDay.read(day, today: today, zone: zone, body: body, reader: try GooseLiveInputs.reader(whoop), now: now)
            })
        } catch { read = .notLoaded }
        if !Task.isCancelled { dayRead = (day, read) }
    }

    /// What stands in place of a value while the day is read, or when it could not be.
    private var waiting: GooseShown { strainDay.hasFailed || hasFailed ? .missing(.notLoaded) : .loading }

    // MARK: - Header and card

    private var header: GooseHeader {
        let openStrap: (() -> Void)? = navigator.map { nav in
            { if let strap { strap.open(nav, openURL) } else { nav.open(.strapHubAndDevices) } }
        }
        return GooseHeader(
            title: "Strain", back: GooseAction(label: "Back") { dismiss() },
            trailing: .strap(strap?.state ?? .nonePaired, open: openStrap),
            day: GooseHeaderDay.of(day, today: model.today, syncedAt: strap?.syncedAt, now: now, zone: zone,
                                   select: { model.selectDay($0) }, openCalendar: { navigator?.modal = .calendar(.shared) })
        )
    }

    @ViewBuilder private var card: some View {
        if let error = model.selectedRead.error {
            let again = GooseSheetButton(action: GooseAction(label: "Try again") { model.refresh() }, kind: .main)
            let back = GooseSheetButton(action: GooseAction(label: "Go to today") { model.resetToday() }, kind: .secondary)
            GooseCard(title: GooseFormatter.dayDidNotLoad(day, today: model.today), lines: isToday ? [error] : [error, "Other days still work."],
                      buttons: isToday ? [again] : [back, again])
        }
    }

    // MARK: - The figure

    private var figureShown: GooseShown {
        if hasFailed { return .missing(.notLoaded) }
        return bundle.map { StrainWords.strain($0, isToday: isToday, isPaired: strap?.state != .nonePaired) } ?? .loading
    }

    private var figure: some View {
        GooseFigure(shown: figureShown, size: .medium, supporting: supporting)
    }

    private var supporting: GooseSupporting? {
        guard let bundle, let strain = bundle.today.metrics.dayStrain else { return nil }
        return .reading(label: isToday ? "Today so far" : "The whole day", shown: StrainWords.against7Days(strain, bundle), line: "vs 7 days")
    }

    /// Why there is none when the reason beside the dash does not say it, or what the strain rests on when that is unusual.
    @ViewBuilder private var stateLine: some View {
        if let bundle {
            if let words = bundle.rebuildWords(for: day.plusDays(-6).description) {
                GooseText(words, role: .body)
            } else if let words = StrainWords.restsOn(bundle) {
                GooseText(words, role: .body)
            }
        }
    }

    // MARK: - The days before

    private var history: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                edgeToEdge {
                    GooseNightPlot(nights: days, colour: .domain(.strain), chosen: day, today: model.today, spoken: "Strain") { model.selectDay($0) }
                }
                GooseChoice(options: Self.ranges.map { GooseChoiceOption(id: String($0), label: GooseFormatter.counted($0, "day")) },
                            selected: String(range), layout: .range) { range = Int($0) ?? range }
            }
            VStack(alignment: .leading, spacing: 0) {
                ForEach(summary, id: \.self) { GooseText($0, role: .detail) }
            }
        }
    }

    private var days: [GooseNight] {
        if let bundle { return StrainWords.days(bundle, on: day, count: range, shown: figureShown) }
        return (0..<range).reversed().map {
            GooseNight(day: day.plusDays(-Int64($0)), shown: hasFailed ? .missing(.notLoaded) : .loading, height: 0)
        }
    }

    private var summary: [String] {
        if hasFailed { return [GooseMissing.notLoaded.text] }
        return bundle.map { StrainWords.summary($0, on: day, today: model.today, count: range) } ?? [GooseFormatter.loading(day, today: model.today)]
    }

    // MARK: - Zones

    /// A section with nothing to draw keeps its title and says why.
    private func said(_ title: String, _ words: String) -> GooseSection {
        GooseSection(title, rows: {}, above: { GooseText(words, role: .body) })
    }

    private func isWaiting(_ title: String) -> GooseSection {
        strainDay.hasFailed ? said(title, GooseMissing.notLoaded.text) : GooseSection(title, rows: {}, above: { GoosePlaceholder(width: 104) })
    }

    private var zones: GooseSection {
        let title = "Time in zones while active"
        guard let read = strainDay.answer else { return isWaiting(title) }
        guard !read.sessions.isEmpty else { return said(title, "There is no session on this day.") }
        let rows = GooseZoneRow.all(seconds: read.zoneSeconds, zones: read.zones)
        guard !rows.isEmpty else { return said(title, GooseMissing.notEnoughHeartRate.text) }
        return GooseSection(title) {
            ForEach(rows) { GooseZoneTime(row: $0) }
        } note: {
            if read.isZonesPartial { GooseText("A session without enough heart rate is not in these", role: .detail) }
        }
    }

    // MARK: - Activity

    private var activity: GooseSection {
        let title = "Activity"
        let add = GooseAction(label: "Add session", enabled: target != nil) { addSession() }
        guard let read = strainDay.answer else {
            return GooseSection(title, action: add, icon: .plus, rows: {}, above: {
                if strainDay.hasFailed { GooseText(GooseMissing.notLoaded.text, role: .body) } else { GoosePlaceholder(width: 104) }
            })
        }
        let running = isToday ? model.runningWorkout.record : nil
        let showsLiveDoor = running == nil && model.launchRoute == .liveWorkout
        let isEmpty = read.sessions.isEmpty && running == nil && !showsLiveDoor
        return GooseSection(title, count: read.sessions.isEmpty ? nil : read.sessions.count, action: add, icon: .plus) {
            if let running {
                GooseListRow(title: running.sport ?? "Session", detail: "In progress", kind: .link()) { navigator?.open(.liveWorkout) }
                    .accessibilityIdentifier("strain.running")
            } else if showsLiveDoor {
                GooseListRow(title: "Live session", detail: "No session is running", kind: .link()) { navigator?.open(.liveWorkout) }
                    .accessibilityIdentifier("strain.liveWorkout.open")
            }
            ForEach(read.sessions) { session in
                GooseListRow(title: session.name,
                             detail: GooseFormatter.sessionThatDay(start: session.start, end: session.end, energy: session.energy?.readout,
                                                                   peak: session.row.maxHr.map(Double.init), zone: zone),
                             kind: .value(session.strain)) { openSession(session) }
            }
        } above: {
            if isEmpty { GooseText(isToday ? "No sessions today" : "No sessions on this day", role: .body) }
        }
    }

    private func openSession(_ session: GooseSession) {
        guard let navigator else { return }
        navigator.path.append(WorkoutRoute(session, strainLevel: navigator.path.count))
    }

    /// The day a new session goes to: the one this page shows, and only once it is there.
    private var target: GooseEntryTarget? {
        GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model)?.request?.target
    }

    private func addSession() {
        guard let target else { return }
        navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .activity))
    }

    // MARK: - The day

    private var theDay: GooseSection {
        let title = "The day"
        return GooseSection(title) {
            sumRow("Active time", sum: { $0.active }, none: .notLogged) { GooseFormatter.duration(minutes: $0.value) }
            energyRow
            peakRow
            measured("Steps", value: strainDay.answer?.steps.map { GooseFormatter.steps($0) })
            sumRow("Distance", sum: { $0.metres }, none: .notMeasured) {
                GooseFormatter.distance(metres: $0.value, miles: UnitSystem(rawValue: storedSystem) == .imperial)
            }
            dosesRow
        } above: {
            line
        }
    }

    /// The strain as it climbed, with the sessions under it.
    @ViewBuilder private var line: some View {
        if let bundle, let read = strainDay.answer {
            if StrainWords.hasLine(bundle, on: day), let effort = read.effort, read.lineEnd > effort.windowStart {
                let points = read.line, start = Int64(effort.windowStart), end = Int64(read.lineEnd), present = isToday ? now : nil
                edgeToEdge {
                    GooseStack(axis: .clock(start: start, end: end, zone: zone), beams: present.map { [GooseBeam.now($0)] } ?? [],
                               spoken: "Strain through the day") {
                        GooseDayLine(lines: [GooseDayLineSeries(name: nil, readings: points, colour: .strain)], unit: "Strain, 0 to 21",
                                     scale: 0...21, valuesAtLeft: true, start: start, end: end, zone: zone, now: present,
                                     guide: { GooseFormatter.scaleEnd($0, unit: "").text }, read: { moment in Self.strain(at: moment, in: points) },
                                     emptyReason: .notEnoughHeartRate)
                    } events: {
                        GooseEventLine(events: read.sessions.map { GooseEvent(at: $0.start, until: $0.end, kind: .session(name: $0.name)) },
                                       start: start, end: end)
                    }
                }
            } else if bundle.today.metrics.dayStrain != nil {
                GooseText("The strain of this day was imported as one number, so there is no line through the day.", role: .body)
            } else {
                GooseText(GooseMissing.notEnoughHeartRate.text, role: .body)
            }
        } else if strainDay.hasFailed || hasFailed {
            GooseText(GooseMissing.notLoaded.text, role: .body)
        } else {
            GoosePlaceholder(width: 104)
        }
    }

    /// The total that stood at `moment`.
    private static func strain(at moment: Int64, in points: [GooseDayLineReading]) -> [(name: String, shown: GooseShown)] {
        guard let point = points.last(where: { $0.at <= moment }), let strain = point.value else { return [] }
        return [(name: "", shown: .value(GooseFormatter.strain(strain)))]
    }

    /// A sum over the day's sessions, and how many it rests on.
    private func sumRow(_ title: String, sum of: (StrainDay) -> GooseSessionSum?, none: GooseMissing, write: (GooseSessionSum) -> GooseReadout) -> some View {
        let sum = strainDay.answer.flatMap(of)
        return GooseListRow(title: title, detail: sum.map { GooseFormatter.inSessions($0.count) },
                            kind: .reading(sum.map { GooseShown.value(write($0)) } ?? (strainDay.answer == nil ? waiting : .missing(none))))
    }

    private var energyRow: some View {
        let sum = strainDay.answer?.energy
        let missing: GooseMissing = strainDay.answer?.sessions.isEmpty == false ? .notMeasured : .notLogged
        return GooseListRow(title: "Session energy",
                            detail: sum.map { $0.isImported ? GooseFormatter.source(.whoopImport) : GooseFormatter.inSessions($0.count) },
                            kind: .reading(sum.map { GooseShown.value(GooseFormatter.energy(kcal: $0.value, estimated: $0.isEstimated)) }
                                           ?? (strainDay.answer == nil ? waiting : .missing(missing))))
    }

    private var peakRow: some View {
        let peak = strainDay.answer?.peak
        let missing: GooseMissing = strainDay.answer?.sessions.isEmpty == false ? .notEnoughHeartRate : .notLogged
        return GooseListRow(title: "Peak heart rate", detail: peak?.name,
                            kind: .reading(peak?.row.maxHr.map { GooseShown.value(GooseFormatter.heartRate(bpm: Double($0))) }
                                           ?? (strainDay.answer == nil ? waiting : .missing(missing))))
    }

    private func measured(_ title: String, value: GooseReadout?) -> some View {
        GooseListRow(title: title, kind: .reading(value.map { GooseShown.value($0) } ?? (strainDay.answer == nil ? waiting : .missing(.notMeasured))))
    }

    @ViewBuilder private var dosesRow: some View {
        if let bundle {
            let taken = bundle.today.doseMarks.map(\.takenAtEpochSec).sorted()
            GooseListRow(title: "Doses", detail: taken.first.map { GooseFormatter.fromTo(first: $0, last: taken.last ?? $0, zone: zone) },
                         kind: .link(taken.isEmpty ? "None" : GooseFormatter.dosesTaken(taken.count))) {
                model.leavePage()
                navigator?.openJournal(.doses)
            }
        } else {
            GooseListRow(title: "Doses", kind: .value(waiting))
        }
    }

    // MARK: - Earlier sessions

    private var earlier: GooseSection {
        let title = "Earlier sessions"
        guard let read = strainDay.answer else { return isWaiting(title) }
        return GooseSection(title) {
            ForEach(read.earlier) { session in
                GooseListRow(title: session.name,
                             detail: GooseFormatter.session(start: session.start, minutes: session.minutes, energy: nil, zone: zone, today: model.today),
                             kind: .value(session.strain)) { openSession(session) }
            }
            GooseListRow(title: "All sessions", detail: "Last 30 days", kind: .link(read.inLast30Days == 0 ? "None" : String(read.inLast30Days))) {
                if let navigator { navigator.path.append(SessionsRoute(strainLevel: navigator.path.count)) }
            }
            .accessibilityIdentifier("strain.previousSessions.open")
        }
    }

    // MARK: - Related

    private var related: GooseSection {
        let highest = strainDay.answer?.zones?.maxHR
        return GooseSection("Related") {
            GooseListRow(title: "Timeline", detail: "Heart rate and doses through the day", kind: .link()) { navigator?.open(.instrument(.timeline36h)) }
            GooseListRow(title: "Live heart rate", detail: (strap?.state ?? .nonePaired).text, kind: .link()) { navigator?.open(.stressAndBreathe) }
            GooseListRow(title: "Heart rate zones", detail: highest.map { GooseFormatter.highestHeartRate(bpm: $0) } ?? "Set your age in Profile",
                         kind: .link()) { navigator?.open(.profile) }
            if let bundle, let source = StrainWords.source(bundle, on: day) {
                GooseListRow(title: "Where this came from", detail: source,
                             note: bundle.scores[day.description]?.isBeingWorkedOut == true ? GooseMissing.beingWorkedOut.text : nil,
                             kind: .link()) { showsSource = true }
            }
        }
    }

    private var sourceSheet: some View {
        GooseSheet(title: "Where this came from", dismiss: { showsSource = false }) {
            GooseApart(gap: GooseSpacing.s40) {
                if let bundle, let source = StrainWords.source(bundle, on: day) {
                    GooseRows(inSheet: true) {
                        GooseListRow(title: GooseFormatter.shortDate(day, today: model.today), detail: source,
                                     note: bundle.scores[day.description]?.isBeingWorkedOut == true ? GooseMissing.beingWorkedOut.text : nil,
                                     kind: .fact(), inSheet: true)
                    }
                    GooseText(StrainWords.hasLine(bundle, on: day)
                        ? "Goose worked this day's strain out from the heart rate on this phone."
                        : "This day's strain came as one number, without a line through the day.",
                              role: .body)
                }
            }
        } footer: {
            EmptyView()
        }
    }
}

/// One zone: its beats, its minutes of the whole, and the same as a bar.
struct GooseZoneTime: View {
    let row: GooseZoneRow

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            GooseListRow(title: GooseFormatter.zone(row.number), detail: row.beats, kind: .reading(.value(row.time)))
            GooseAmountBar(part: Double(row.seconds), whole: Double(row.whole), wholeName: row.time.text, domain: .strain, width: .full, spoken: "")
                .padding(.bottom, GooseSpacing.s16)
        }
    }
}

extension WorkoutEnergyEstimate.Resolved {
    /// In the formatter's words: `312 kcal`, and `312 kcal est.` where no heart rate went into it.
    var readout: GooseReadout { GooseFormatter.energy(kcal: kcal, estimated: withoutHeartRate) }
    var words: String { readout.text }
}
