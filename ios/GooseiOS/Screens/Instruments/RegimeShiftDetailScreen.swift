import GooseAppState
import struct GooseAppState.NightComparisonRead
import func GooseAppState.nightComparisons
import GooseBiohack
import SwiftUI
import GooseScreens
import StrandCore

/// One daily series a change-point is looked for in. HRV is two series, one per method: RMSSD and SDNN share a unit and
/// nothing else, so a change-point is never run across both.
struct GooseRegimeSeries: Equatable, Sendable, Identifiable {
    let lane: GooseTrendLane
    /// Set for HRV only: which statistic every value in `values` is.
    let method: HrvMethod?
    let days: Int
    let startDayIso: String
    /// One value per day of the window, NaN where the day has none (or has the other HRV method).
    let values: [Float]
    /// `values` without the rest and sick days: what a change is looked for in. The chart draws `values`. Nil is `values`.
    var comparedValues: [Float]? = nil

    var id: String { "\(lane.rawValue)|\(method?.rawValue ?? "-")|\(days)" }

    /// Bit-exact, so two series with the same missing days (NaN) are equal.
    static func == (a: Self, b: Self) -> Bool {
        a.id == b.id && a.startDayIso == b.startDayIso && a.values.map(\.bitPattern) == b.values.map(\.bitPattern)
            && a.comparedValues?.map(\.bitPattern) == b.comparedValues?.map(\.bitPattern)
    }

    var title: String {
        let name = GooseTrendLaneWords.label(lane)
        return method.map { "\(name) · \($0.rawValue)" } ?? name
    }

    var scoredDays: Int { values.filter(\.isFinite).count }

    private func day(_ index: Int) -> PkLocalDate? {
        PkLocalDate(iso: startDayIso)?.plusDays(Int64(index))
    }

    func dayIso(_ index: Int) -> String? { day(index)?.description }

    func plot(shifts: [RegimeShifts.Shift]) -> TrendPlot {
        let readings = values.map { $0.isFinite ? Double($0) : nil }
        let guides = shifts.map { shift in
            TrendPlot.Guide(index: shift.dayIndex, label: day(shift.dayIndex).map(GooseFormat.monthDay) ?? "Step")
        }
        return TrendPlot(title, unit: GooseTrendLaneWords.unit(lane), values: readings,
                         labels: lane == .sleep ? readings.map { GooseTrendLaneWords.value($0, lane) } : [],
                         note: "\(scoredDays) days measured", guides: guides)
    }
}

/// One detected change-point with the numbers the detector returned for it, and the words the screens print.
struct GooseRegimeFinding: Equatable, Sendable, Identifiable {
    let series: GooseRegimeSeries
    let shift: RegimeShifts.Shift

    var id: String { "\(series.id)|\(shift.dayIndex)" }
    var isUp: Bool { shift.postMean > shift.preMean }
    var headline: String { "\(series.title) shifted \(isUp ? "up" : "down")" }

    /// The first day of the new level (`3 Dec 2026`).
    var day: String { series.dayIso(shift.dayIndex).map(GooseFormat.isoDay) ?? GooseFormat.missing }
    var preText: String { GooseTrendLaneWords.value(shift.preMean, series.lane) }
    var postText: String { GooseTrendLaneWords.value(shift.postMean, series.lane) }
    var changeText: String { GooseTrendLaneWords.delta(shift.postMean - shift.preMean, series.lane) }
    var pooledSDText: String { GooseTrendLaneWords.spread(shift.pooledSD, series.lane) }

    /// The mean change over the pooled SD. A step between two flat segments has no spread to divide by; the detector reports
    /// that as its largest finite number, which is printed as a bound, never as a measured ratio.
    var snrText: String {
        shift.snr >= Self.snrCeiling ? "≥ \(GooseFormat.number(Self.snrCeiling) ?? "")" : GooseFormat.number(shift.snr, digits: 1) ?? GooseFormat.missing
    }

    static let snrCeiling = 100.0

    /// `3 Dec 2026 · 58 ms → 66 ms`, the Trends row's second line.
    var summary: String { "\(day) · \(preText) → \(postText)" }
}

/// The change-points of a Trends window, one series at a time.
enum GooseRegimeReading {
    /// The fewest scored days on each side of a change-point (`PeltDetector` minimum segment).
    static let minSegmentDays = 7

    static func series(_ bundle: GooseSnapshotBundle, days: Int) -> [GooseRegimeSeries] {
        series(trends: bundle.trends, sdnn: bundle.inputs.sdnnByDay, days: days, openNight: bundle.openDays?.nightDay)
    }

    /// The canvas lanes that carry a metric, and beside HRV, which is RMSSD, the SDNN of the days that have none. `sdnn` is by
    /// ISO day (none for sample data): such a day is in no other series, whatever the lane's own holds for it.
    /// `openNight` is the day whose night is still arriving: a shift is never found on a value that is not final.
    static func series(trends: TrendsSnapshot, sdnn sdnnByDay: [String: Double], days: Int,
                       openNight: String? = nil) -> [GooseRegimeSeries] {
        let metricSeries = TrendsScreen.lanes(trends, days: days)
        var out: [GooseRegimeSeries] = []
        for lane in GooseTrendLane.allCases {
            guard let metric = lane.metric, let s = metricSeries.first(where: { $0.metric == metric }) else { continue }
            let first = PkLocalDate(iso: s.startDayIso)
            let values = s.values.values.enumerated().map { offset, value in
                openNight != nil && first?.plusDays(Int64(offset)).description == openNight ? Float.nan : value
            }
            guard lane == .hrv else {
                out.append(GooseRegimeSeries(lane: lane, method: nil, days: days, startDayIso: s.startDayIso, values: values,
                                             comparedValues: trends.compared(values, from: s.startDayIso)))
                continue
            }
            let start = PkLocalDate(iso: s.startDayIso)
            let sdnn = values.indices.map { i -> Float in
                start.flatMap { sdnnByDay[$0.plusDays(Int64(i)).description] }.map { Float($0) } ?? .nan
            }
            let rmssd = zip(values, sdnn).map { value, other in other.isFinite ? Float.nan : value }
            out.append(GooseRegimeSeries(lane: .hrv, method: .rmssd, days: days, startDayIso: s.startDayIso, values: rmssd,
                                         comparedValues: trends.compared(rmssd, from: s.startDayIso)))
            if sdnn.contains(where: \.isFinite) {
                out.append(GooseRegimeSeries(lane: .hrv, method: .sdnn, days: days, startDayIso: s.startDayIso, values: sdnn,
                                             comparedValues: trends.compared(sdnn, from: s.startDayIso)))
            }
        }
        return out
    }

    /// Exact change-point detection over each series on its own: all supported changes,
    /// strongest first within a series, series in canvas order.
    static func findings(_ series: [GooseRegimeSeries]) -> [GooseRegimeFinding] {
        series.flatMap { s -> [GooseRegimeFinding] in
            guard let metric = s.lane.metric else { return [] }
            return RegimeShifts.detect(values: s.comparedValues ?? s.values, metric: metric, maxShifts: .max)
                .map { GooseRegimeFinding(series: s, shift: $0) }
        }
    }

    static func findings(_ bundle: GooseSnapshotBundle, days: Int) -> [GooseRegimeFinding] {
        findings(series(bundle, days: days))
    }
}

/// How a lane's numbers are worded, shared by Trends and its detail pages.
enum GooseTrendLaneWords {
    static func label(_ lane: GooseTrendLane) -> String {
        switch lane {
        case .recovery: GooseGlossary.recovery
        case .sleep: GooseGlossary.sleep
        case .hrv: GooseGlossary.hrv
        case .restingHr: GooseGlossary.restingHr
        case .spo2: GooseGlossary.spo2
        }
    }

    static func shortLabel(_ lane: GooseTrendLane) -> String {
        lane == .restingHr ? GooseGlossary.restingHrShort : label(lane)
    }

    static func unit(_ lane: GooseTrendLane) -> String {
        switch lane {
        case .recovery, .spo2: "%"
        case .sleep: ""
        case .hrv: "ms"
        case .restingHr: "bpm"
        }
    }

    /// `62 ms`, `52 bpm`, `7h 12m`, `96%`.
    static func value(_ v: Double?, _ lane: GooseTrendLane) -> String {
        guard let compact = compact(v, lane) else { return GooseFormat.missing }
        switch lane {
        case .hrv, .restingHr: return "\(compact) \(unit(lane))"
        case .recovery, .sleep, .spo2: return compact
        }
    }

    /// The value as the summary strip and the scrub readout print it, unit only where it is part of the number
    /// (`62`, `52`, `7h 12m`, `96%`); nil when there is none.
    static func compact(_ v: Double?, _ lane: GooseTrendLane) -> String? {
        switch lane {
        case .sleep: GooseFormat.hoursMinutes(v)
        case .recovery, .spo2: GooseFormat.number(v).map { "\($0)%" }
        case .hrv, .restingHr: GooseFormat.number(v)
        }
    }

    /// A signed change in the lane's unit (`+8 ms`, `-2 bpm`, `+27m`, `±0%`).
    static func delta(_ d: Double?, _ lane: GooseTrendLane) -> String {
        guard let signed = GooseFormat.signed(d, digits: 0) else { return GooseFormat.missing }
        switch lane {
        case .sleep: return "\(signed)m"
        case .recovery, .spo2: return "\(signed)%"
        case .hrv, .restingHr: return "\(signed) \(unit(lane))"
        }
    }

    /// A spread in the lane's unit, to one decimal (`2.4 ms`, `22.0 min`).
    static func spread(_ sd: Double, _ lane: GooseTrendLane) -> String {
        guard let text = GooseFormat.number(sd, digits: 1) else { return GooseFormat.missing }
        switch lane {
        case .sleep: return "\(text) min"
        case .recovery, .spo2: return "\(text)%"
        case .hrv, .restingHr: return "\(text) \(unit(lane))"
        }
    }
}

/// Regime Shifts: every change-point found in the Trends window, one Slava hero card each, with the level before and after,
/// the pooled SD and their ratio; then the series it looked at and found nothing in. HRV is listed once per method.
struct RegimeShiftDetailScreen: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @State private var window: GooseTrendWindow?

    var body: some View {
        let days = TrendsScreen.window(requested: window ?? navigator?.trendsWindow).rawValue
        GooseScreen(title: Self.title, subtitle: "Last \(days) days", isRoot: false) {
            if let bundle = model.selectedBundle {
                let selected = navigator?.focus.focusedCompoundId
                TrendLoad(read: {
                    try await nightComparisons(.init(selection: bundle.trendQuery(days: days, compound: selected),
                                                      sdnnMs: bundle.inputs.sdnnByDay))
                }) { read in
                    RegimePage(read: Self.projection(read)) { intent in
                        if case .window(let n) = intent, let w = TrendsScreen.window(days: n) {
                            window = w
                            navigator?.setTrendsWindow(w)
                        }
                    }
                    Text(Self.method).font(.caption)
                }.id("\(model.bundleSerial)|\(bundle.trends.endDayIso)|\(days)|\(selected ?? "")")
            } else {
                GooseLoadingLine(error: model.selectedRead.error)
            }
        }
        .accessibilityIdentifier("screen.regimeShift")
    }

    private static func projection(_ read: NightComparisonRead) -> GooseScreens.NightComparisonRead {
        var plots: [TrendPlot] = []
        var rows: [TrendFact] = []
        let days = read.selection.window.rawValue
        for item in read.series {
            let start = read.selection.lanes.first { $0.lane == item.lane }?.startDayIso
            let series = GooseRegimeSeries(lane: item.lane, method: item.lane == .hrv ? (item.isSDNN ? .sdnn : .rmssd) : nil,
                                           days: days, startDayIso: start ?? "", values: item.values)
            if item.shifts.isEmpty {
                let need = 2 * GooseRegimeReading.minSegmentDays
                let note = series.scoredDays < need ? "\(series.scoredDays) of \(need) days needed" : "No change detected"
                rows.append(.init(series.title, "—", note: note))
            } else {
                plots.append(series.plot(shifts: item.shifts))
            }
            for shift in item.shifts {
                let f = GooseRegimeFinding(series: series, shift: shift)
                rows.append(.init(f.headline, f.changeText, note: "\(f.summary) · Pooled SD \(f.pooledSDText) · Ratio \(f.snrText)"))
            }
        }
        if !read.selection.comparisonsAvailable { rows.append(.init("Changes", "Not loaded")) }
        return .init(days: days, plots: plots, rows: rows)
    }

    static let title = "Regime Shifts"
    static let method = """
        Each daily series is checked for a lasting trend change. A shift needs \(GooseRegimeReading.minSegmentDays) scored \
        days on each side and a mean change above 2 × pooled SD. RMSSD and SDNN are separate series.
        """
}

/// The page body from values alone, so it draws the same from any window.
struct RegimeShiftContent: View {
    @Environment(\.gooseTheme) private var theme
    let series: [GooseRegimeSeries]
    let findings: [GooseRegimeFinding]

    var body: some View {
        let quiet = series.filter { s in !findings.contains { $0.series.id == s.id } }
        VStack(alignment: .leading, spacing: GooseSpacing.group) {
            if findings.isEmpty {
                GooseSurface(tier: .instrument, wash: .hero(.signalNeutralSilver), cornerMark: false, washTone: .sleep) {
                    VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                        HStack {
                            Text("TREND CHANGE · WINDOW SCAN")
                                .font(.system(size: 10.5, weight: .semibold, design: .monospaced))
                                .tracking(1.0)
                                .foregroundStyle(theme.inkSecondary)
                            Spacer()
                            Text("0 shifts")
                                .font(.system(size: 11, weight: .semibold, design: .monospaced))
                                .foregroundStyle(theme.core21Color(.sleepPeriwinkle))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 4)
                                .background(Capsule(style: .continuous).fill(theme.core21Color(.sleepPeriwinkle, opacity: 0.14)))
                        }
                        GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
                            VStack(alignment: .leading, spacing: 6) {
                                Text("No change detected")
                                    .font(.system(size: 16, weight: .semibold))
                                    .foregroundStyle(theme.inkPrimary)
                                Text("Every series held one level across this window.")
                                    .gooseType(.caption, color: .contentSecondary)
                            }
                            .frame(maxWidth: .infinity, minHeight: 88, alignment: .leading)
                            .padding(GooseSpacing.s16)
                        }
                    }
                    .padding(GooseSpacing.s16)
                }
                .accessibilityIdentifier("regimeShift.empty")
            }
            ForEach(findings) { finding in
                let washTone: GooseWashTone = finding.isUp ? .mint : .caffeine
                let accentRole: GooseColorRole = finding.isUp ? .signalRecoveryHigh : .signalAmber
                GooseSurface(tier: .instrument, wash: .hero(accentRole), cornerMark: false, washTone: washTone) {
                    VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                        HStack(alignment: .center) {
                            Text("TREND CHANGE · \(finding.series.title.uppercased())")
                                .font(.system(size: 10.5, weight: .semibold, design: .monospaced))
                                .tracking(1.0)
                                .foregroundStyle(theme.inkSecondary)
                                .lineLimit(1)
                            Spacer(minLength: 6)
                            Text(finding.day)
                                .font(.system(size: 10.5, weight: .semibold, design: .monospaced))
                                .foregroundStyle(theme.core21Color(washTone.core21))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 4)
                                .background(Capsule(style: .continuous).fill(theme.core21Color(washTone.core21, opacity: 0.14)))
                                .overlay(Capsule(style: .continuous).strokeBorder(theme.core21Color(washTone.core21, opacity: 0.36), lineWidth: 1))
                        }

                        HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s8) {
                            GooseDotMatrixNumeralView(
                                finding.changeText,
                                role: .heroTile,
                                colorOverride: theme.core21Color(washTone.core21),
                                semanticText: "\(finding.headline), change \(finding.changeText)"
                            )
                            Spacer()
                            Text("\(finding.preText) → \(finding.postText)")
                                .font(.system(size: 11.5, weight: .semibold, design: .monospaced))
                                .foregroundStyle(theme.inkSecondary)
                        }

                        GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
                            VStack(spacing: 6) {
                                RegimeShiftPlot(finding: finding)
                                    .frame(height: AlignedNightsMath.plotHeight)
                                HStack {
                                    Text(finding.series.dayIso(0).map(GooseFormat.isoDay) ?? "")
                                    Spacer()
                                    Text(finding.day)
                                        .foregroundStyle(theme.core21Color(.caffeineAmber))
                                    Spacer()
                                    Text(finding.series.dayIso(max(0, finding.series.values.count - 1)).map(GooseFormat.isoDay) ?? "")
                                }
                                .font(.system(size: 9.5, design: .monospaced))
                                .foregroundStyle(theme.inkTertiary)
                            }
                            .padding(GooseSpacing.s12)
                        }

                        VStack(spacing: 0) {
                            GooseRow(model: RowSpec(title: "Mean before", accessory: .value(finding.preText))) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                            rowDivider
                            GooseRow(model: RowSpec(title: "Mean after", accessory: .value(finding.postText))) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                            rowDivider
                            GooseRow(model: RowSpec(title: "Change", accessory: .value(finding.changeText))) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                            rowDivider
                            GooseRow(model: RowSpec(title: "Pooled SD", accessory: .value(finding.pooledSDText))) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                            rowDivider
                            GooseRow(model: RowSpec(title: "Signal to noise", accessory: .value(finding.snrText), disclosureDetail: "Change ÷ pooled SD")) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                        }
                    }
                    .padding(GooseSpacing.s16)
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("regimeShift.finding.\(finding.id)")
            }
            if !quiet.isEmpty {
                VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                    sectionHeader("No change", note: "days scored")
                    GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                        VStack(spacing: 0) {
                            ForEach(quiet) { s in
                                GooseRow(model: RowSpec(title: s.title, accessory: .value("\(s.scoredDays)/\(s.days)"))) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                                if s.id != quiet.last?.id { rowDivider }
                            }
                        }
                    }
                }
            }
            GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Reading the shift")
                        .font(.system(size: 13.5, weight: .semibold))
                        .foregroundStyle(theme.inkPrimary)
                    Text(RegimeShiftDetailScreen.method)
                        .gooseType(.coordinate, color: .contentTertiary)
                        .fixedSize(horizontal: false, vertical: true)
                    Text("Timing alone cannot establish a cause.")
                        .gooseType(.caption, color: .contentSecondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(GooseSpacing.s16)
            }
        }
    }

    private func sectionHeader(_ title: String, note: String? = nil) -> some View {
        GooseNumeral(
            value: title,
            unit: nil,
            type: .cardTitle(primary: title, secondary: note ?? ""),
            spoken: note.map { "\(title), \($0)" } ?? title
        )
    }

    private var rowDivider: some View {
        Rectangle()
            .fill(theme.color(.coreDivider))
            .frame(height: GooseSpacing.surfaceHairlineWidth)
            .padding(.leading, GooseSpacing.s16)
    }
}

/// The series with its two levels: daily values as a line broken at missing days, each segment's mean as a rule, and
/// the first day of the new level marked.
private struct RegimeShiftPlot: View {
    let finding: GooseRegimeFinding
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        Canvas { gc, size in
            let values = finding.series.values
            let finite = values.filter(\.isFinite)
            guard values.count > 1, let lo = finite.min(), let hi = finite.max() else { return }
            let span = max(hi - lo, 1e-6)
            func x(_ i: Int) -> CGFloat { CGFloat(i) / CGFloat(values.count - 1) * size.width }
            func y(_ v: Double) -> CGFloat { size.height - 4 - CGFloat((v - Double(lo)) / Double(span)) * (size.height - 8) }
            let plotWidth = size.width.isFinite ? max(0, size.width) : 0
            let candidate = x(finding.shift.dayIndex)
            let shiftX = candidate.isFinite ? min(plotWidth, max(0, candidate)) : 0

            gc.fill(Path(CGRect(x: shiftX - 0.75, y: 0, width: 1.5, height: size.height)),
                    with: .color(theme.core21Color(.caffeineAmber, opacity: 0.78)))
            let accent = theme.core21Color(finding.isUp ? .recoveryMint : .sleepPeriwinkle)
            for (range, mean) in [(0.0...shiftX, finding.shift.preMean), (shiftX...plotWidth, finding.shift.postMean)] {
                gc.fill(Path(CGRect(x: range.lowerBound, y: y(mean) - 0.75, width: max(0, range.upperBound - range.lowerBound), height: 1.5)),
                        with: .color(accent.opacity(0.60)))
            }
            var line = Path(), drawing = false
            for (i, v) in values.enumerated() {
                guard v.isFinite else { drawing = false; continue }
                let p = CGPoint(x: x(i), y: y(Double(v)))
                if drawing { line.addLine(to: p) } else { line.move(to: p); drawing = true }
            }
            GooseCore21CanvasHelpers.strokePhosphor(
                line,
                in: &gc,
                color: accent,
                coreWidth: 1.6,
                haloWidth: 2.8,
                haloBlur: 2.4,
                tightBlur: 0.8,
                haloOpacity: 0.25,
                tightOpacity: 0.42,
                pureOled: theme.pureOled
            )
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("\(finding.headline) on \(finding.day), from \(finding.preText) to \(finding.postText)")
    }
}

struct TrendsDeltasDetailView: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @State private var span = DoseSpan.month
    private let providedBundle: GooseSnapshotBundle?
    init(bundle: GooseSnapshotBundle? = nil) { providedBundle = bundle }

    var body: some View {
        GooseScreen(title: "\(span.rawValue)-day change", isRoot: false) {
            if let bundle = providedBundle ?? model.selectedRead.bundle {
                let days = TrendsScreen.window(requested: navigator?.trendsWindow).rawValue
                let selection = bundle.trendQuery(days: days, compound: navigator?.focus.focusedCompoundId)
                TrendLoad(read: {
                    let read = try await nightComparisons(.init(selection: selection, span: span))
                    if bundle.mode != .live { return read.changes }
                    let weekly = span == .week
                    let live = try await model.readStrapStore { store in
                        try await MonthChange.read(MonthChange.weekMetrics, through: bundle.trends.endDayIso,
                                                   recent: weekly ? .week : .month, earlier: weekly ? .month : .quarter,
                                                   reader: GooseLiveInputs.reader(store))
                    }
                    return Dictionary(uniqueKeysWithValues: zip(GooseTrendLane.allCases, MonthChange.weekMetrics).compactMap { lane, key in
                        live[key].map { (lane, $0) }
                    })
                }) { changes in
                    let rows = GooseTrendLane.allCases.map { lane -> TrendFact in
                        let title = GooseTrendLaneWords.label(lane)
                        guard let m = changes[lane] else { return TrendFact(title, "Not loaded") }
                        let before = GooseTrendLaneWords.value(m.earlier.mean, lane)
                        let after = GooseTrendLaneWords.value(m.recent.mean, lane)
                        let coverage = "\(m.earlier.days) days, then \(m.recent.days) · \(m.earlier.leftOut + m.recent.leftOut) left out"
                        let need = m.change == nil ? " · Need \(m.earlier.needed) then \(m.recent.needed)" : ""
                        return TrendFact(title, GooseTrendLaneWords.delta(m.change, lane),
                                         note: "\(before) → \(after) · \(coverage)\(need)")
                    }
                    DeltasPage(read: .init(days: span.rawValue, plots: [], rows: rows)) { intent in
                        if case .window(let n) = intent { span = n == 7 ? .week : .month }
                    }
                }.id("\(model.bundleSerial)|\(bundle.trends.endDayIso)|\(span)|\(days)")
            } else { GooseLoadingLine(error: model.selectedRead.error) }
        }.accessibilityIdentifier("screen.deltasDetail")
    }
}
