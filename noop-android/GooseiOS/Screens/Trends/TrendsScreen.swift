import GooseAppState
import func GooseAppState.trends
import GooseBiohack
import SwiftUI
import GooseScreens

/// Trends (Real Body Response): ONE `Exposure × Physiology` composite (exposure ribbon over every scored
/// physiology lane, one scrub needle, one day ruler, `21d | 90d`), then the empirical body-response cards — Aligned
/// Nights for any compound in the history, Matched Nights, Program Rollups against the 14-day pre-program baseline and
/// Bloodwork deltas paired with the exposure between draws — then the 7-day averages and plain-words trend changes.
/// Every number is the Swift Core's; this page lays them out and is honest where a number does not exist yet.
struct TrendsScreen: View {
    /// The canvas, top to bottom.
    nonisolated static let canvasLanes = GooseTrendLane.allCases

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    /// The window picked on this page when it stands outside the shell; inside it the navigator holds the window.
    @State private var picked: GooseTrendWindow?
    /// The compound Aligned Nights and Matched Nights read.
    @State private var compound: String?
    @Environment(\.gooseTheme) private var theme
    /// The scrubbed (or pinned) index belongs to the selected day and window.
    @State private var index: Int?
    @State private var findingsCache = TrendsFindingsCache()
    @State private var historyCache = TrendsHistoryCache()
    private let onIndexChanged: ((Int?) -> Void)?

    init(initialIndex: Int? = nil, onIndexChanged: ((Int?) -> Void)? = nil) {
        _index = State(initialValue: initialIndex)
        self.onIndexChanged = onIndexChanged
    }

    var body: some View {
        let window = Self.window(requested: navigator?.trendsWindow ?? picked)
        let days = window.rawValue
        let bundle = model.selectedBundle
        let findings = findingsCache.resolve(bundle: bundle, selectedDay: model.selectedDay, days: days)
        let history = historyCache.resolve(model: model, bundle: bundle)
        let chosen = navigator?.focus.focusedCompoundId ?? compound ?? history?.compounds.first
        GooseScreen(title: nil) {
            if let bundle, let history {
                TrendLoad(read: { try await trends(bundle.trendQuery(days: days, compound: chosen)) }) { read in
                    let exposure = ExposurePhysiologyModel(trends: bundle.trends, read: read, days: days, compounds: history.compounds, roles: history.roles,
                                    calibrated: history.calibration.isCalibrated, shifts: Self.markers(findings),
                                    baselineComparisons: bundle.baselineComparisons, focusedCompoundId: chosen,
                                    openDays: bundle.openDays, sourceWords: Self.sourceWords(bundle), waitingWords: Self.waitingWords(bundle))
                    let activeReadout = index.flatMap { exposure.readout(at: $0, hidden: Set(exposure.compounds.filter { $0 != chosen })) }
                    VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                        GooseRebuildLine(words: bundle.rebuildWords)
                        let changes = read.comparisonsAvailable ? findings.first?.summary ?? "View coverage" : "Not loaded"
                        TrendsPage(read: ExposurePhysiologyCard.projection(exposure, read: read, index: index,
                                                                           changes: changes, theme: theme)) { intent in
                            switch intent {
                            case .window(let n): if let w = Self.window(days: n) { select(w) }
                            case .compound(let id):
                                compound = id
                                navigator?.focusCompound(id, from: .trends)
                            case .scrub(let day): index = day
                            case .changes: navigator?.open(.instrument(.regimeShift))
                            case .deltas: navigator?.open(.deltasDetail)
                            case .levels: navigator?.open(.dosesOverlay)
                            case .metric(let i):
                                let offset = i - (read.compoundId == nil ? 0 : 1)
                                if exposure.physiology.indices.contains(offset) {
                                    navigator?.open(.metricHistory(metricKey: ExposurePhysiologyCard.metricKey(exposure.physiology[offset])))
                                } else { navigator?.open(.dosesOverlay) }
                            }
                        }
                        AlignedNightsCard(history: history, compoundId: Binding(get: { chosen }, set: {
                            compound = $0
                            navigator?.focusCompound($0, from: .trends)
                        }), onOpenDetail: { navigator?.open(.instrument(.alignedNights)) }, alignment: read.alignment)
                        MatchedNightsCard(reading: MatchedNightsReading(model: exposure,
                                                                        compoundId: chosen,
                                                                        doses: JournalPage.allDoses(bundle), zone: bundle.inputs.today.zone.pkZone,
                                                                        calibration: history.calibration,
                                                                        leavingOut: bundle.trends.daysLeftOut.map(Set.init)))
                        ProgramRollupsCard(readings: history.programRollups.map { ProgramRollupReading(rollup: $0) },
                                           onOpenProgram: { id in navigator?.open(.stackDetail(programId: id)) })
                        BloodworkExposureCard(readings: history.biomarkerDeltas.map { BloodworkReading(summary: $0, history: history) },
                                              onOpenVault: navigator.map { nav in { nav.open(.bloodworkVault) } })
                        TrendsSummaryStrip(trends: bundle.trends)
                        Button { navigator?.open(.instrument(.timeline36h)) } label: {
                            Text("Timeline  ›")
                                .frame(maxWidth: .infinity, minHeight: GooseSpacing.touchTarget, alignment: .leading)
                                .contentShape(Rectangle())
                        }
                    }
                    .safeAreaInset(edge: .top, spacing: 0) {
                        ZStack {
                            TrendsTopBar(readout: activeReadout) {
                                index = nil
                            }
                        }
                    }
                }.id("\(model.bundleSerial)|\(days)|\(bundle.trends.endDayIso)|\(chosen ?? "")")
            } else {
                GooseLoadingLine(error: model.selectedRead.error)
            }
        }
        .accessibilityIdentifier("screen.trends")
        .gooseFocusLifecycle()
        .onChange(of: days) { index = nil }
        .onChange(of: model.selectedDay) { index = nil }
        .onChange(of: index) { _, newValue in onIndexChanged?(newValue) }
    }

    private struct ChartIdentity: Hashable {
        let day: PkLocalDate
        let days: Int
    }

    /// `Mar 8`, or the pinned day while scrubbing.
    static func dayTitle(_ model: ExposurePhysiologyModel, index: Int?) -> String {
        let day = index.map { model.startDay.plusDays(Int64($0)) } ?? model.startDay.plusDays(Int64(model.count - 1))
        return GooseFormat.monthDay(day)
    }

    /// Inside the shell the navigator records the window, so Today's `21d` and `90d` and this switch agree.
    private func select(_ window: GooseTrendWindow) {
        if let navigator { navigator.setTrendsWindow(window) }
        picked = window
    }

    /// Opens the instrument in the shell navigation stack.
    private func open(_ route: GooseInstrumentRoute) -> (() -> Void)? {
        guard let navigator else { return nil }
        return { navigator.open(.instrument(route)) }
    }

    // MARK: - Window

    /// The window Trends shows: the one a scale control asked for, else 21 days.
    nonisolated static func window(requested: GooseTrendWindow?) -> GooseTrendWindow { requested ?? .days21 }

    /// A day count as a window: 21 or 90, nothing else. There is no 7-day window.
    nonisolated static func window(days: Int) -> GooseTrendWindow? {
        TrendsSnapshot.windows.contains(days) ? GooseTrendWindow(rawValue: days) : nil
    }

    // MARK: - Series and words

    /// The metric series of one window, by `GooseTrendMetric` (the four canvas metrics and Day Strain). SpO₂ has no
    /// metric case; the canvas takes all five lanes from `TrendsSnapshot.lanes(days:)`.
    nonisolated static func lanes(_ trends: TrendsSnapshot, days: Int) -> [TrendsSnapshot.Series] {
        trends.series.filter { $0.days == days }
    }

    /// Change-point day indices in one series of daily values, by Core's change-point detector (`RegimeShifts`).
    nonisolated static func regimeShifts(values: [Float], maxShifts: Int = 2) -> Set<Int> {
        Set(RegimeShifts.detect(values: values, metric: .hrv, maxShifts: maxShifts).map(\.dayIndex))
    }

    /// `62 ms`, `6h 40m`, `12.0`: a metric's value in the same words Today uses.
    nonisolated static func value(_ v: Double?, _ metric: GooseTrendMetric) -> String? {
        let words = GooseMetricWords.trend(metric)
        switch metric {
        case .sleep: return GooseFormat.hoursMinutes(v)
        case .strain: return GooseFormat.strain(v)
        default: return GooseFormat.number(v).map { words.unit.isEmpty ? $0 : "\($0) \(words.unit)" }
        }
    }

    /// Distinct physiological lane roles:
    /// Recovery -> emerald, Sleep -> lavender, HRV -> cyan, RHR -> neutral silver, SpO₂ -> sky oxygen.
    nonisolated static func role(_ lane: GooseTrendLane) -> GooseColorRole {
        switch lane {
        case .recovery: .signalRecoveryHigh
        case .sleep: .signalSleep
        case .hrv: .signalLabActive
        case .restingHr: .signalNeutralSilver
        case .spo2: .signalOxygen
        }
    }

    /// Compact bound string for the right-hand hi/lo column (`92`, `9` hours, `95`, `56`, `100`).
    nonisolated static func boundLabel(_ value: Double, _ lane: GooseTrendLane) -> String {
        switch lane {
        case .sleep:
            let hours = (value / 60.0).rounded()
            return GooseFormat.number(hours) ?? ""
        default:
            return GooseFormat.number(value) ?? ""
        }
    }

    /// Core's own band (`GooseBaselineStats.personalBand`): the quantiles and the fallback both live there.
    nonisolated static func personalBand(_ finite: [Float]) -> (low: Double, high: Double) {
        GooseBaselineStats.personalBand(finite.map(Double.init))
    }

    /// Where the canvas marks a change-point: the lane and the first day of its new level. The HRV lane draws RMSSD,
    /// so an SDNN change-point is listed under the lanes and never marked on them.
    nonisolated static func markers(_ findings: [GooseRegimeFinding]) -> [TrendsCanvasMarker] {
        findings.filter { $0.series.method != .sdnn }
            .map {
                let delta = Double($0.shift.postMean - $0.shift.preMean)
                return TrendsCanvasMarker(
                    lane: $0.series.lane,
                    dayIndex: $0.shift.dayIndex,
                    deltaLabel: GooseTrendLaneWords.delta(delta, $0.series.lane)
                )
            }
    }

    /// What stands for a missing score on the days that wait for their first pass.
    static func waitingWords(_ bundle: GooseSnapshotBundle) -> [String: String] {
        bundle.scores.keys.reduce(into: [:]) { $0[$1] = bundle.waitingWords($1) }
    }

    /// Where the score of each day says it comes from, by the lane it is drawn on.
    static func sourceWords(_ bundle: GooseSnapshotBundle) -> [String: [String: String]] {
        func words(_ metric: GooseMetricKind) -> [String: String] {
            Dictionary(bundle.inputs.trends.days.compactMap { day in
                bundle.scoreSourceWords(metric, on: day.dayIso).map { (day.dayIso, $0) }
            }, uniquingKeysWith: { first, _ in first })
        }
        return [GooseTrendLane.recovery.rawValue: words(.recovery), GooseTrendMetric.strain.rawValue: words(.strain)]
    }

    /// The top bar while a day is scrubbed or pinned: the day, then every lane's value on it.
    nonisolated static func readout(
        lanes: [TrendsSnapshot.Lane],
        index: Int,
        findings: [GooseRegimeFinding] = [],
        overlay: TrendsSnapshot.Overlay? = nil
    ) -> TrendsScrubReadout? {
        guard let first = lanes.first, let start = PkLocalDate(iso: first.startDayIso), index >= 0,
              index < first.values.values.count else { return nil }
        var day = GooseFormat.isoDay(start.plusDays(Int64(index)).description)
        if let finding = findings.first(where: { $0.shift.dayIndex == index }) { day += " · \(finding.headline)" }
        if let overlay, index < overlay.pkMeanCanonical.values.count, overlay.pkMeanCanonical.values[index] > 0 {
            day += " · \(GooseAppModel.compoundShortName(overlay.compoundId)) on board"
        }
        let values = lanes.map { lane -> String in
            let v = index < lane.values.values.count ? lane.values.values[index] : .nan
            let text = v.isFinite ? GooseTrendLaneWords.compact(Double(v), lane.lane) : nil
            return "\(GooseTrendLaneWords.shortLabel(lane.lane)) \(text ?? GooseFormat.missing)"
        }
        return TrendsScrubReadout(day: day, values: values.joined(separator: " · "))
    }
}

/// The change-points of the Trends window, kept until what PELT reads changes. The key is the day, the window and the
/// daily series PELT scans (`GooseRegimeReading.series`, bit-exact), never a bundle serial: a strap commit rebuilds the
/// bundle about every 30 s without touching a single daily value, and must not re-run PELT.
@MainActor
final class TrendsFindingsCache {
    private struct Key: Equatable {
        let selectedDay: PkLocalDate
        let days: Int
        let series: [GooseRegimeSeries]
    }

    private var cachedKey: Key?
    private var cachedFindings: [GooseRegimeFinding] = []
    private let detect: ([GooseRegimeSeries]) -> [GooseRegimeFinding]

    init(detect: @escaping ([GooseRegimeSeries]) -> [GooseRegimeFinding] = { GooseRegimeReading.findings($0) }) {
        self.detect = detect
    }

    func resolve(bundle: GooseSnapshotBundle?, selectedDay: PkLocalDate, days: Int) -> [GooseRegimeFinding] {
        guard let bundle else { return [] }
        let key = Key(selectedDay: selectedDay, days: days, series: GooseRegimeReading.series(bundle, days: days))
        if cachedKey == key { return cachedFindings }
        let computed = detect(key.series)
        cachedKey = key
        cachedFindings = computed
        return computed
    }
}
