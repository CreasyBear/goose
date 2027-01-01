import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI

/// Tonight: when to be in bed for the wake time, what is left of the caffeine by then, and what tonight's need is made of. The twin of
/// `SleepPlannerScreen.kt`.
///
/// It always plans the coming night, whichever day the other pages show. The bedtime is the one that every page has (`GooseBedtime`), and
/// the need is the core's (`CoreTonightNeed`). Changing the wake time or the target asks for both again, and until they are there the page
/// shows none, so an old bedtime never stands beside a new wake time.
struct SleepPlannerView: View {
    private enum Sheet: String, Identifiable {
        case wake, target
        var id: Self { self }
    }

    private struct ReadKey: Equatable {
        let mode: GooseDataMode
        let serial: Int
        let tries: Int
    }

    private struct CurveKey: Equatable {
        let serial: Int
        let bed: Int64
    }

    private static let caffeine = PkCompoundCatalog.caffeine.id
    static let wakeMinutesKey = "goose.sleepPlanner.wakeMinutes"

    /// Validated minute-of-day (`0...1439`) for portable v2 `goose.sleepPlanner.wakeMinutes` (`DC-DUR-043`).
    /// Never arms or modifies `GooseWristAlarm` or local notification/BLE permissions on restore.
    struct WakeMinute: RawRepresentable, Equatable, Sendable {
        static let validRange = 0...1_439
        let rawValue: Int

        init?(rawValue: Int) {
            guard Self.validRange.contains(rawValue) else { return nil }
            self.rawValue = rawValue
        }

        static func exportPortable(from defaults: UserDefaults) -> Int? {
            guard let value = strictInt(defaults.object(forKey: SleepPlannerView.wakeMinutesKey)),
                  let minute = WakeMinute(rawValue: value) else { return nil }
            return minute.rawValue
        }

        @discardableResult
        static func applyPortable(_ raw: Any?, to defaults: UserDefaults) -> Bool {
            guard let value = strictInt(raw),
                  let minute = WakeMinute(rawValue: value) else { return false }
            defaults.set(minute.rawValue, forKey: SleepPlannerView.wakeMinutesKey)
            return true
        }

        private static func strictInt(_ raw: Any?) -> Int? {
            guard let num = raw as? NSNumber, CFGetTypeID(num) != CFBooleanGetTypeID() else { return nil }
            let dbl = num.doubleValue
            guard dbl.isFinite, dbl.rounded(.towardZero) == dbl,
                  dbl >= Double(Int.min), dbl <= Double(Int.max) else { return nil }
            return num.intValue
        }
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    // The view's own store, so the sample can have one of its own.
    /// Only read here: see `setWake`.
    @AppStorage(Self.wakeMinutesKey) private var wakeMinute = 7 * 60
    @AppStorage(SleepTarget.key) private var percent = SleepTarget.peak.rawValue

    @State private var needRead = RecoveryRead<TonightNeed>.loading
    @State private var curve: (key: CurveKey, read: RecoveryRead<JournalLevels>)?
    @State private var sheet: Sheet?
    /// The plan was changed, and what it means is still being read.
    @State private var isMoving = false
    @State private var tries = 0
    @State private var nowTick: Int64?

    private var now: Int64 { nowTick ?? Int64(model.sessionNow().timeIntervalSince1970) }

    var body: some View {
        let curveKey = bundle.map { CurveKey(serial: model.bundleSerial, bed: $0.today.bedtimeEpochSec) }
        GooseDetailPage(header: GooseHeader(title: "Sleep planner", titleShrinks: true, back: GooseAction(label: "Back") { dismiss() }),
                        card: { card }, figure: { figure }, stateLine: { stateLine }, history: { plot },
                        parts: [plan, need], source: [atBedtime], related: [related])
            .sheet(item: $sheet) { sheet in
                Group {
                    switch sheet {
                    case .wake:
                        if !model.inSample {
                            SleepWakeSheet(minute: wakeMinute, use: setWake)
                        }
                    case .target: targetSheet
                    }
                }
                .environment(\.gooseTheme, theme)
                .preferredColorScheme(.dark)
            }
            .onChange(of: model.inSample) { _, inSample in
                if inSample, sheet == .wake { sheet = nil }
            }
            .task(id: ReadKey(mode: model.mode, serial: model.bundleSerial, tries: tries)) { await readNeed() }
            .task(id: curveKey) { if let curveKey { await readCurve(curveKey) } }
            .task(id: model.mode) {
                while !Task.isCancelled {
                    nowTick = Int64(model.sessionNow().timeIntervalSince1970)
                    try? await Task.sleep(for: .seconds(60))
                }
            }
            .accessibilityIdentifier("screen.sleepPlanner")
    }

    // MARK: - The read

    private var bundle: GooseSnapshotBundle? { model.presentBundle }
    private var hasFailed: Bool { bundle == nil && model.loadError != nil }
    private var zone: PkZone { .timeZone(bundle?.timeZone ?? .current) }
    private var target: SleepTarget { SleepTarget(rawValue: percent) ?? .peak }
    /// Tonight's bedtime, while it is the one of the plan on this page.
    private var bed: Int64? { isMoving ? nil : bundle?.today.bedtimeEpochSec }
    private var wake: Int64? { bed.map { SleepWords.wake(after: $0, minute: wakeMinute, zone: zone) } }
    private var waiting: GooseShown { hasFailed ? .missing(.notLoaded) : .loading }

    private func readNeed() async {
        let read: RecoveryRead<TonightNeed>
        do { read = .done(try await model.readTonightNeed()) } catch { read = .notLoaded }
        if !Task.isCancelled { needRead = read }
    }

    private func readCurve(_ key: CurveKey) async {
        guard let bundle else { return }
        let span = SleepWords.tonightsPlot(bed: key.bed), id = Self.caffeine
        let read = await Task.detached { () -> RecoveryRead<JournalLevels> in
            do { return .done(try JournalLevels(bundle, from: span.start, to: span.end, only: id)) } catch { return .notLoaded }
        }.value
        if !Task.isCancelled { curve = (key, read) }
    }

    // MARK: - The two changes

    /// `GooseWristAlarm` alone keeps the wake time and has it on the strap, so the strap never buzzes at another time than the one here.
    private func setWake(_ minute: Int) {
        guard !model.inSample else { return }
        let alarm = GooseWristAlarm.shared
        alarm.setWake(minute: minute, for: alarm.strapInHand)
        move()
    }

    private func move() {
        isMoving = true
        model.refresh()
        Task {
            await model.settle()
            isMoving = false
        }
    }

    // MARK: - Card and figure

    @ViewBuilder private var card: some View {
        if hasFailed {
            GooseCard(title: "Tonight did not load", lines: ["Goose could not read it from the phone. Your wake time is still set."],
                      buttons: [GooseSheetButton(action: GooseAction(label: "Try again") {
                          tries += 1
                          model.refresh()
                      }, kind: .main)])
        }
    }

    private var figure: some View {
        GooseFigure(shown: bed.map { Self.clock(GooseFormatter.time($0, zone: zone)) } ?? waiting,
                    label: "Bedtime tonight",
                    status: inBed, size: .large,
                    supporting: .reading(label: "Wake up",
                                         shown: Self.clock(GooseFormatter.time(minutesAfterMidnight: wakeMinute)),
                                         line: wake.map { GooseFormatter.shortDate(PkLocalDate(epochSec: $0, zone: zone), today: model.today) }))
    }

    private var inBed: (text: String, tone: GooseTone)? {
        guard let bed, let wake else { return nil }
        return (text: GooseFormatter.inBed(minutes: Double(wake - bed) / 60), tone: GooseTone.none)
    }

    private static func clock(_ time: String) -> GooseShown { GooseShown.value(GooseReadout(parts: [GooseReadoutPart(number: time)])) }

    @ViewBuilder private var stateLine: some View {
        if let bed, let wake {
            if now > bed, now < wake {
                GooseText(GooseFormatter.bedtimePassed(sleepLeft: Double(wake - now) / 60), role: .body)
            } else if let words = bundle?.bedtimeFrom {
                GooseText(words, role: .body)
            }
        }
    }

    // MARK: - The evening and the night

    @ViewBuilder private var plot: some View {
        if let bed, let wake {
            let span = SleepWords.tonightsPlot(bed: bed), axis = GooseChartAxis.clock(start: span.start, end: span.end, zone: zone)
            let read = curve.flatMap { $0.key == CurveKey(serial: model.bundleSerial, bed: bed) ? $0.read : nil } ?? .loading
            let level = read.answer?[Self.caffeine].flatMap { $0.isOnPlot ? $0 : nil }
            let curves = level.map { [$0.curve] } ?? []
            let moment = now
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                edgeToEdge {
                    GooseStack(axis: axis, beams: [.now(moment), .bed(bed, zone: zone)], spoken: "Caffeine tonight", today: model.today) {
                        GooseLevelPlot(curves: curves, start: span.start, end: span.end, zone: zone, now: moment, bed: bed,
                                       height: GooseDayLineHeight.plot.rawValue, emptyReason: read.hasFailed ? .notLoaded : .notLogged,
                                       loading: !read.hasFailed && read.answer == nil, ownUnit: true, marksBed: true)
                    } events: {
                        GooseEventLine(events: [GooseEvent(at: bed, until: wake, kind: .plannedSleep)], start: span.start, end: span.end,
                                       spoken: "Planned sleep, \(GooseFormatter.timeRange(start: bed, end: wake, zone: zone))", zone: zone)
                    }
                }
                if let curve = curves.first {
                    HStack(spacing: GooseSpacing.s4) {
                        GooseCompoundMark(mark: curve.mark)
                        GooseText(curve.name, role: .detail)
                    }
                }
            }
        }
    }

    // MARK: - The plan

    struct PlanRow: Equatable {
        enum Style: Equatable {
            case fact(String)
            case link(String?)
            case notYet(String)
        }

        enum Action: Equatable {
            case wakeSheet
            case targetSheet
            case wristAlerts
        }

        let title: String
        let detail: String?
        let style: Style
        let enabled: Bool
        let action: Action?
    }

    static func planRows(
        inSample: Bool,
        wakeMinute: Int,
        target: SleepTarget,
        isMoving: Bool,
        now: Int64,
        zone: PkZone,
        today: PkLocalDate,
        hasNavigator: Bool = true,
        wristState: () -> (said: GooseStrapAlarm, isOn: Bool) = {
            (GooseWristAlarm.shared.said, GooseWristAlarm.shared.isOn)
        }
    ) -> [PlanRow] {
        let time = GooseFormatter.time(minutesAfterMidnight: wakeMinute)
        let targetDetail = GooseFormatter.shareOfNeed(percent: Double(target.rawValue))
        if inSample {
            // The one owner of the wake time is the real alarm, which the sample leaves alone.
            return [
                PlanRow(title: "Wake up", detail: GooseInSample.note, style: .fact(time), enabled: true, action: nil),
                PlanRow(title: "Target", detail: targetDetail, style: .link(target.text), enabled: !isMoving, action: .targetSheet),
                PlanRow(title: "Wake alarm", detail: nil, style: .notYet(GooseInSample.note), enabled: true, action: nil),
            ]
        }
        let wrist = wristState()
        let alarm = GooseFormatter.strapAlarm(wrist.said, now: now, zone: zone, today: today)
        let alarmDetail = alarm.line ?? (wrist.isOn ? nil : GooseFormatter.nothingRings(atMinute: wakeMinute))
        return [
            PlanRow(title: "Wake up", detail: "Moves bedtime by the same amount", style: .link(time), enabled: !isMoving, action: .wakeSheet),
            PlanRow(title: "Target", detail: targetDetail, style: .link(target.text), enabled: !isMoving, action: .targetSheet),
            PlanRow(title: "Wake alarm", detail: alarmDetail, style: .link(alarm.word), enabled: true, action: hasNavigator ? .wristAlerts : nil),
        ]
    }

    private var plan: GooseSection {
        let rows = Self.planRows(inSample: model.inSample, wakeMinute: wakeMinute, target: target, isMoving: isMoving,
                                 now: now, zone: zone, today: model.today, hasNavigator: navigator != nil)
        return GooseSection("Your plan") {
            ForEach(rows, id: \.title) { row in
                GooseListRow(title: row.title, detail: row.detail, kind: rowKind(row.style), enabled: row.enabled,
                             open: rowOpen(row.action))
            }
        }
    }

    private func rowKind(_ style: PlanRow.Style) -> GooseRowKind {
        switch style {
        case .fact(let word): .fact(word)
        case .link(let word): .link(word)
        case .notYet(let reason): .notYet(reason)
        }
    }

    private func rowOpen(_ action: PlanRow.Action?) -> (() -> Void)? {
        switch action {
        case nil:
            return nil
        case .wakeSheet:
            return {
                guard !model.inSample else { return }
                sheet = .wake
            }
        case .targetSheet:
            return { sheet = .target }
        case .wristAlerts:
            return navigator.map { nav in
                {
                    guard !model.inSample else { return }
                    nav.open(.wristAlerts)
                }
            }
        }
    }

    /// It only chooses, and the page behind it shows what that does.
    private var targetSheet: some View {
        GooseSheet(title: "Target", dismiss: { sheet = nil }) {
            GooseRows(inSheet: true) {
                ForEach(SleepTarget.allCases) { choice in
                    GooseListRow(title: choice.text, detail: GooseFormatter.shareOfNeed(percent: Double(choice.rawValue)),
                                 kind: .pick(chosen: choice == target), inSheet: true) {
                        sheet = nil
                        guard choice != target else { return }
                        percent = choice.rawValue
                        move()
                    }
                }
            }
        } footer: { EmptyView() }
        .presentationDetents([.medium])
    }

    // MARK: - What tonight needs

    private var need: GooseSection {
        GooseSection("What you need tonight") {
            switch needRead {
            case .done(let need):
                ForEach(SleepWords.parts(need)) { GooseListRow(title: $0.title, detail: $0.detail, kind: .reading($0.shown)) }
            case .loading: GooseListRow(title: "Tonight's need", kind: .reading(.loading))
            case .notLoaded: GooseListRow(title: "Tonight's need", kind: .reading(.missing(.notLoaded)))
            }
        }
    }

    // MARK: - At bedtime

    private var atBedtime: GooseSection {
        let shown = isMoving ? nil : bundle
        return GooseSection("At bedtime") {
            // The row of Today, so both say the same.
            if let metric = TodayMetrics.rows(shown, isToday: true, failed: hasFailed).first(where: { $0.kind == .caffeineAtBed }) {
                GooseMetricRow(name: metric.name, note: metric.note, noteTone: metric.noteTone, shown: metric.shown, track: metric.track,
                               domain: metric.domain, open: navigator.map { nav in { nav.path.append(DoseRoute(compoundId: Self.caffeine)) } })
            }
            if let shown, let limit = JournalLevels.limit(Self.caffeine, in: shown) {
                belowLimit(GooseFormatter.below(GooseFormatter.amount(limit, unit: .mg)), shown)
            }
        }
    }

    /// When what is left falls under the limit, as the core has it.
    @ViewBuilder private func belowLimit(_ title: String, _ bundle: GooseSnapshotBundle) -> some View {
        let item = JournalPage.onBoard(bundle).first { JournalPage.canonical($0.compoundId) == Self.caffeine }
        if let at = item?.clearBelowEpochSec, at > now {
            GooseListRow(title: title, detail: GooseFormatter.shortDate(PkLocalDate(epochSec: at, zone: zone), today: model.today),
                         kind: .fact(GooseFormatter.time(at, zone: zone)))
        } else if item != nil {
            GooseListRow(title: title, kind: .fact("Now"))
        } else {
            GooseListRow(title: title, kind: .reading(.missing(.notLogged)))
        }
    }

    // MARK: - Related

    private var related: GooseSection {
        let night = bundle?.nightPair
        return GooseSection("Related") {
            GooseListRow(title: "Sleep", kind: .link(nil, readout: bundle?.today.metrics.sleepMinutes.map { GooseFormatter.duration(minutes: $0) }),
                         open: navigator.map { nav in {
                             model.resetToday()
                             nav.open(.instrument(.nightBreakdown))
                         } })
            GooseListRow(title: "Sleep history", kind: .link(night.flatMap { $0.failed ? nil : GooseFormatter.counted($0.nightsRecorded, "night") }),
                         open: navigator.map { nav in { nav.open(.sleepHistoryAndPlanner) } })
        }
    }
}

/// The wake time of every day, on the phone's own wheel. Nothing changes until the button is tapped.
private struct SleepWakeSheet: View {
    let use: (Int) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var minute: Int
    private let first: Int

    init(minute: Int, use: @escaping (Int) -> Void) {
        self.use = use
        first = minute
        _minute = State(initialValue: minute)
    }

    var body: some View {
        GooseSheet(title: "Wake up", dismiss: { dismiss() }) {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                SleepMinuteWheel(label: "Wake up", minute: $minute)
                GooseText("The same time every day. Bedtime moves by the same amount.", role: .body)
            }
        } footer: {
            GooseSheetFooter(lines: [], buttons: [
                GooseSheetButton(action: GooseAction(label: GooseFormatter.useMinuteButton(minute), enabled: minute != first) {
                    use(minute)
                    dismiss()
                }, kind: .main),
            ])
        }
        .presentationDetents([.medium, .large])
    }
}

struct SleepMinuteWheel: View {
    let label: String
    @Binding var minute: Int

    var body: some View {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .gmt
        return DatePicker(label, selection: Binding(get: {
            Date(timeIntervalSince1970: TimeInterval(minute * 60))
        }, set: { minute = Int($0.timeIntervalSince1970) / 60 % 1_440 }), displayedComponents: .hourAndMinute)
            .datePickerStyle(.wheel)
            .labelsHidden()
            .environment(\.calendar, calendar)
            .environment(\.timeZone, .gmt)
            .environment(\.locale, Locale(identifier: "en_GB"))
            .frame(maxWidth: .infinity)
    }
}
