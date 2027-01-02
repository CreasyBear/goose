import GooseAppState
import struct GooseAppState.TrendsRead
import func GooseAppState.nightComparisons
import GooseBiohack
import SwiftUI
import GooseScreens

/// Aligned Nights in full: for each of the five triggers, how many nights could be laid over it, where last night's HR
/// nadir fell after it, where it usually falls, and the difference. Pure values.
struct AlignedNightsReading: Equatable, Sendable {
    enum Source: Equatable, Sendable {
        /// Overnight heart rate read from the strap's store, night by night.
        case measured
        /// The sample scenario: curves rebuilt from each day's resting HR and anchors, not from recorded heart rate.
        case sampleAnchors
        /// Live data with no overnight heart rate yet.
        case none

        var text: String {
            switch self {
            case .measured: "Strap · measured heart rate"
            case .sampleAnchors: "Sample data · daily anchors"
            case .none: "No overnight heart rate recorded"
            }
        }
    }

    struct Row: Equatable, Sendable, Identifiable {
        let trigger: PhaseLockTrigger
        let result: PhaseLockResult
        /// Last night's nadir against the usual one, with the heart rate read at the nadir itself.
        var readout: AlignedNightsMath.NadirReadout { AlignedNightsMath.nadirReadout(result) }
        var id: PhaseLockTrigger { trigger }

        /// `19/21`: nights that carry this trigger and enough heart rate, of the nights in the window.
        var nights: String { "\(result.validNightCount)/\(result.totalNightCount)" }
        /// Last night's HR nadir after the trigger (`+3h 12m`).
        var latest: String { result.latestNadirRelMin.map(AlignedNightsReading.relative) ?? GooseFormat.missing }
        /// The median night's (`+2h 34m`).
        var usual: String { result.medianNadirRelMin.map(AlignedNightsReading.relative) ?? GooseFormat.missing }
        /// `+38m late`, `-12m early`, `±0m`.
        var delta: String { readout.deltaLabel ?? GooseFormat.missing }
        var isLate: Bool { readout.isLate }
        var detail: String {
            result.validNightCount == 0 ? "No nights with \(trigger.label) recorded" : "Nadir \(latest) · usual \(usual)"
        }
    }

    /// Always five, in the locked order: Clock, Sleep Onset, Dinner, Last Caffeine, HR Nadir.
    let rows: [Row]
    let source: Source
    let days: Int

    init(_ bundle: GooseSnapshotBundle, days: Int, historical: [PhaseLockNight]? = nil) {
        let measured = (historical ?? bundle.spacetime?.phaseLockNights).map {
            AlignedNightsMath.inWindow($0, through: bundle.trends.endDayIso, days: days)
        }
        rows = AlignedNightsMath.triggers.map { trigger in
            let result = AlignedNightsMath.compute(
                trends: bundle.trends, days: days, today: bundle.today, inputs: bundle.inputs.today, timeZone: bundle.timeZone,
                measuredNights: measured, mode: bundle.mode, trigger: trigger)
            return Row(trigger: trigger, result: result)
        }
        self.days = days
        if bundle.mode == .demo {
            source = .sampleAnchors
        } else if let measured, !measured.isEmpty {
            source = .measured
        } else {
            source = .none
        }
    }

    /// Minutes after (or before) a trigger as `+3h 12m`, `-45m`, `±0m`.
    static func relative(_ minutes: Int) -> String {
        guard minutes != 0 else { return "±0m" }
        let magnitude = abs(minutes)
        let body = magnitude >= 60 ? "\(magnitude / 60)h \(String(format: "%02d", magnitude % 60))m" : "\(magnitude)m"
        return (minutes > 0 ? "+" : GooseFormat.minus) + body
    }
}

/// Aligned Nights modal sheet matching Doop `aligned-nights`:
/// compact header with circular `×`, dot-matrix timing offset hero (`2h 20m after`),
/// lavender-washed `GooseAlignedNightsPlotView` with 21-night periwinkle spaghetti fan & yellow nadir pill,
/// standalone 5-option anchor segmented bar (`Clock | Sleep Onset | Dinner | Last Caffeine | HR Nadir`),
/// 5-row summary card including the clinical honesty row (`Open Dec 20 night — Excluded until scored`),
/// and bottom monospaced anchor footnote.
struct AlignedNightsDetailScreen: View {
    static let title = AlignedNightsMath.title
    static let plotHeight: CGFloat = 256

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @State private var localWindow: GooseTrendWindow?
    @State private var localTrigger: PhaseLockTrigger = .sleepOnset
    @State private var history: (key: HistoryKey, nights: [PhaseLockNight])?
    @State private var pagedCurves: (key: PagedCurvesKey, curves: [[Double?]])?
    @State private var trendsHistoryCache = TrendsHistoryCache()
    @State private var compound: String?
    @State private var showRhr = false

    private struct PagedCurvesKey: Equatable {
        let historyKey: HistoryKey
        let days: Int
        let trigger: PhaseLockTrigger
        let storeGeneration: UInt64
        let bundleSerial: Int
    }

    private struct HistoryKey: Equatable {
        let end: Date
        let zone: TimeZone

        init?(_ bundle: GooseSnapshotBundle) {
            guard bundle.mode == .live else { return nil }
            end = Date(timeIntervalSince1970: TimeInterval(bundle.today.nowEpochSec))
            zone = bundle.timeZone
        }
    }

    /// Lazily pages historical per-night curves (`limit <= 7`), binding a 2-tuple `CoreFenceToken` for
    /// core-only anchors (`CHRONO`, `SLEEP_ONSET`, `HR_NADIR`) or a 4-tuple `CompositeFenceToken` for
    /// mixed anchors (`LAST_CAF`, `DINNER`), restarting cleanly from page 1 on `staleSnapshotToken`.
    private nonisolated static func loadPagedNightCurves(
        nights: [PhaseLockNight],
        trigger: PhaseLockTrigger,
        fenceProvider: () -> CompositeFenceToken,
        maxRetries: Int = 2
    ) throws -> [[Double?]] {
        let isMixed = trigger == .lastCaffeine || trigger == .dinner
        let pageSize = PhaseLockNightCurvesPage.maxLimit
        let eligible = nights.filter { $0.triggerEpochs[trigger] != nil }
        for attempt in 0...maxRetries {
            do {
                var out: [[Double?]] = []
                var cursor = 0
                var expectedCore: CoreFenceToken?
                var expectedComposite: CompositeFenceToken?
                while cursor < eligible.count {
                    let snap = fenceProvider()
                    let coreFence = CoreFenceToken(storeGeneration: snap.storeGeneration, coreStoreRevision: snap.coreStoreRevision)
                    if cursor > 0 {
                        if isMixed {
                            guard let expectedComposite else {
                                throw SnapshotTokenError.staleSnapshotToken(expected: snap.opaqueKey, actual: "missing")
                            }
                            try expectedComposite.verify(matches: snap)
                        } else {
                            guard let expectedCore else {
                                throw SnapshotTokenError.staleSnapshotToken(expected: coreFence.opaqueKey, actual: "missing")
                            }
                            try expectedCore.verify(matches: coreFence)
                        }
                    }
                    let slice = Array(eligible.dropFirst(cursor).prefix(pageSize))
                    let curves = slice.compactMap { night -> PhaseLockNightCurvesPage.NightCurve? in
                        guard let anchor = night.triggerEpochs[trigger] else { return nil }
                        let aligned = GoosePhaseLockEngine.align(nights: [night], trigger: trigger, isSummaryAnchor: false)
                        guard aligned.latestCurve.count == PhaseLockNightCurvesPage.binCount else { return nil }
                        return PhaseLockNightCurvesPage.NightCurve(
                            dayIso: night.dayIso, anchorEpochSec: anchor, curveBpm: Float32Samples(aligned.latestCurve)
                        )
                    }
                    let next = (cursor + slice.count < eligible.count) ? String(cursor + slice.count) : nil
                    let page = PhaseLockNightCurvesPage(
                        trigger: trigger,
                        coreFence: isMixed ? nil : coreFence,
                        compositeFence: isMixed ? snap : nil,
                        cursor: String(cursor),
                        nextCursor: next,
                        limit: pageSize,
                        nights: curves
                    )
                    expectedCore = page.coreFence
                    expectedComposite = page.compositeFence
                    out += page.nights.map { $0.curveBpm.values.map { $0.isFinite ? Double($0) : nil } }
                    guard let nextStr = page.nextCursor, let nextIdx = Int(nextStr) else { break }
                    cursor = nextIdx
                }
                return out
            } catch SnapshotTokenError.staleSnapshotToken {
                if attempt == maxRetries { throw SnapshotTokenError.staleSnapshotToken(expected: "stable", actual: "stale") }
            }
        }
        return []
    }

    var body: some View {
        let days = TrendsScreen.window(requested: localWindow ?? navigator?.trendsWindow).rawValue
        let triggerBinding = Binding(
            get: { navigator?.phaseLockTrigger ?? localTrigger },
            set: { next in
                localTrigger = next
                navigator?.phaseLockTrigger = next
            }
        )
        let activeTrigger = triggerBinding.wrappedValue

        ZStack {
            theme.void.ignoresSafeArea()
            VStack(spacing: 0) {
                modalHeader(days: days)
                ScrollView(showsIndicators: false) {
                    VStack(alignment: .leading, spacing: 14) {
                        if let bundle = model.selectedBundle {
                            let key = HistoryKey(bundle)
                            let pagedKey = key.map {
                                PagedCurvesKey(historyKey: $0, days: days, trigger: activeTrigger,
                                               storeGeneration: model.liveSourceGeneration, bundleSerial: model.bundleSerial)
                            }
                            let overrideCurves: [[Double?]]? = (pagedKey != nil && pagedKey == pagedCurves?.key) ? pagedCurves?.curves : nil
                            let reading = AlignedNightsReading(
                                bundle,
                                days: days,
                                historical: key == history?.key ? history?.nights : nil
                            )
                            if let trendsHistory = trendsHistoryCache.resolve(model: model, bundle: bundle) {
                                let choices = trendsHistory.compounds
                                let selected = navigator?.focus.focusedCompoundId ?? compound ?? choices.first
                                TrendLoad(read: {
                                    try await nightComparisons(.init(selection: bundle.trendQuery(days: days, compound: selected)))
                                }) { read in
                                    AlignedNightsPage(read: alignment(read.selection, choices: choices, calibration: trendsHistory.calibration)) { intent in
                                        switch intent {
                                        case .window(let n):
                                            if let w = TrendsScreen.window(days: n) {
                                                localWindow = w
                                                navigator?.setTrendsWindow(w)
                                            }
                                        case .compound(let id):
                                            compound = id
                                            navigator?.focusCompound(id, from: .trends)
                                        case .measurement: showRhr.toggle()
                                        }
                                    }
                                }.id("\(days)|\(selected ?? "")|\(model.bundleSerial)|\(bundle.trends.endDayIso)")
                            }
                            AlignedNightsContent(
                                reading: reading,
                                trigger: triggerBinding,
                                historicalCurvesOverride: overrideCurves
                            )
                            .task(id: key) {
                                guard let key else { return }
                                do {
                                    let nights = try await model.store.historicalPhaseLockNights(through: key.end, timeZone: key.zone)
                                    try Task.checkCancellation()
                                    history = (key, nights)
                                } catch {
                                    if !Task.isCancelled { history = nil }
                                }
                            }
                            .task(id: "\(days)#\(activeTrigger.rawValue)#\(key == history?.key ? history?.nights.count ?? 0 : 0)#\(model.liveSourceGeneration)#\(model.bundleSerial)") {
                                guard let key, let pagedKey, key == history?.key, let loadedNights = history?.nights else { return }
                                let gen = model.liveSourceGeneration
                                let rev = UInt64(max(0, model.bundleSerial))
                                let selectedNights = AlignedNightsMath.inWindow(loadedNights, through: bundle.trends.endDayIso, days: days)
                                let curves = await Task.detached(priority: .userInitiated) {
                                    try? Self.loadPagedNightCurves(nights: selectedNights, trigger: activeTrigger) {
                                        CompositeFenceToken(storeGeneration: gen, coreStoreRevision: rev, journalRevision: rev, foodRevision: rev)
                                    }
                                }.value
                                if !Task.isCancelled, let curves {
                                    pagedCurves = (pagedKey, curves)
                                }
                            }
                        } else {
                            GooseLoadingLine(error: model.selectedRead.error)
                        }
                    }
                    .padding(.horizontal, GooseSpacing.pageEdge)
                    .padding(.bottom, 28)
                }
            }
        }
        .toolbar(.hidden, for: .navigationBar)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.alignedNights")
    }

    static func alignmentPlot(_ snapshot: AlignedNightsSnapshot, showRhr: Bool) -> TrendPlot? {
        guard snapshot.leftOut != nil, !snapshot.nights.isEmpty else { return nil }
        let lane: GooseTrendLane = showRhr ? .restingHr : .hrv
        let values = snapshot.nights.map { showRhr ? $0.restingHrBpm : $0.hrvMs }
        let zero = snapshot.nights.firstIndex { $0.offset == 0 }
        return TrendPlot(GooseTrendLaneWords.label(lane), unit: GooseTrendLaneWords.unit(lane), values: values,
                         line: values, note: "Two nights before to two nights after",
                         guides: zero.map { [.init(index: $0, label: "Night 0")] } ?? [])
    }

    private func alignment(_ read: TrendsRead, choices: [String], calibration: CalibrationSnapshot) -> GooseScreens.NightComparisonRead {
        let lane: GooseTrendLane = showRhr ? .restingHr : .hrv
        var rows: [TrendFact] = []
        var plots: [TrendPlot] = []
        if let a = read.alignment, a.leftOut != nil {
            rows.append(.init("Dose nights", "\(a.eventCount)", note: "\(a.requiredEvents) needed · \(a.leftOut ?? 0) left out"))
            if let plot = Self.alignmentPlot(a, showRhr: showRhr) { plots.append(plot) }
            for night in a.nights {
                let count = showRhr ? night.restingHrNights : night.hrvNights
                let value = showRhr ? night.restingHrBpm : night.hrvMs
                let label = night.offset == 0 ? "Night of the dose" : "Night \(night.offset > 0 ? "+" : "")\(night.offset)"
                rows.append(.init(label, GooseTrendLaneWords.value(value, lane), note: "\(count) nights"))
            }
            if calibration.isCalibrated {
                rows.append(.init("Against before", GooseTrendLaneWords.delta(showRhr ? a.rhrDeltaBpm : a.hrvDeltaMs, lane)))
            } else {
                rows.append(.init("Baseline", "Building", note: "\(calibration.currentNights) of \(calibration.requiredNights) nights"))
            }
        } else { rows.append(.init("Dose nights", choices.isEmpty ? "No doses" : "Not loaded")) }
        return .init(days: read.window.rawValue, plots: plots, rows: rows,
                     options: choices.map { TrendChoice($0, TrendsCompoundColors.name($0)) }, current: read.compoundId)
    }

    private func modalHeader(days: Int) -> some View {
        HStack(alignment: .center, spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(Self.title)
                    .font(.system(size: 21, weight: .bold))
                    .foregroundStyle(theme.inkPrimary)
                Text("Last \(days) nights · \(AlignedNightsContent.shortAnchorLabel(navigator?.phaseLockTrigger ?? localTrigger))")
                    .font(.system(size: 12, weight: .medium, design: .monospaced))
                    .foregroundStyle(theme.inkSecondary)
            }
            Spacer()
            Button {
                dismiss()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(theme.inkPrimary)
                    .frame(width: 40, height: 40)
                    .background(Circle().fill(theme.elevated.opacity(0.85)))
                    .overlay(Circle().strokeBorder(theme.core21HairlineSoft, lineWidth: 1))
            }
            .buttonStyle(GoosePressButtonStyle(scale: 0.95))
            .accessibilityLabel("Close Aligned Nights")
            .accessibilityIdentifier("alignedNights.close")
        }
        .padding(.horizontal, GooseSpacing.pageEdge)
        .padding(.top, 10)
        .padding(.bottom, 10)
    }
}

/// The page body from a reading alone — matches Doop `aligned-nights` modal layout.
struct AlignedNightsContent: View {
    let reading: AlignedNightsReading
    @Binding var trigger: PhaseLockTrigger
    var historicalCurvesOverride: [[Double?]]? = nil

    @Environment(\.gooseTheme) private var theme

    private static let anchorOrder: [PhaseLockTrigger] = [.chrono, .sleepOnset, .dinner, .lastCaffeine, .hrNadir]

    static func shortAnchorLabel(_ trigger: PhaseLockTrigger) -> String {
        switch trigger {
        case .chrono: "Clock"
        case .sleepOnset: "Sleep Onset"
        case .dinner: "Dinner"
        case .lastCaffeine: "Last Caffeine"
        case .hrNadir: "HR Nadir"
        }
    }

    var body: some View {
        let selected = reading.rows.first { $0.trigger == trigger } ?? reading.rows[0]
        let hasRealMeasured = reading.source == .measured && selected.result.validNightCount > 0 && selected.result.latestNadirRelMin != nil

        let heroDuration: String = hasRealMeasured
            ? (selected.result.latestNadirRelMin.map { mins in
                let m = abs(mins)
                return m >= 60 ? "\(m / 60)h \(String(format: "%02d", m % 60))m" : "\(m)m"
            } ?? "—")
            : "—"
        let heroSuffix: String = hasRealMeasured
            ? ((selected.result.latestNadirRelMin ?? 0) >= 0 ? "after" : "before")
            : ""
        let nadirBpmText: String = hasRealMeasured ? selected.readout.bpmLabel : "—"
        let nightsPair: String = hasRealMeasured ? "\(selected.result.validNightCount) of \(selected.result.totalNightCount)" : "0"
        let nightsSlash: String = hasRealMeasured ? selected.nights : "0"
        let usualText: String = hasRealMeasured ? "\(selected.usual) after" : "—"
        let deltaText: String = hasRealMeasured ? selected.delta : "—"
        let deltaFull: String = hasRealMeasured ? "\(selected.delta) than usual" : "Not enough nights yet"
        let deltaIsPositive = hasRealMeasured ? !selected.isLate : true
        let plotSpec: GooseAlignedNightsPlotSpec? = hasRealMeasured
            ? AlignedNightsMath.alignedNightsPlotSpec(
                selected.result,
                historicalOverride: historicalCurvesOverride,
                spoken: "\(selected.nights) nights aligned to \(selected.trigger.label)"
            )
            : nil

        VStack(alignment: .leading, spacing: 14) {
            // Hero timing offset readout (NOT bpm!)
            VStack(alignment: .leading, spacing: 4) {
                HStack(alignment: .firstTextBaseline, spacing: 10) {
                    GooseDotMatrixNumeralView(
                        heroDuration,
                        role: .heroTile,
                        colorOverride: theme.inkPrimary,
                        unitForSemantics: heroSuffix
                    )
                    Text(heroSuffix)
                        .font(.system(size: 19, weight: .medium))
                        .foregroundStyle(theme.inkSecondary)
                }
                Text("HR Nadir vs \(Self.shortAnchorLabel(trigger)) · latest night")
                    .font(.system(size: 12.5, weight: .medium))
                    .foregroundStyle(theme.inkSecondary)
            }
            .padding(.top, 2)

            // Lavender/indigo Slava washed chart card
            GooseSurface(
                tier: .instrument,
                wash: .hero(.signalSleep),
                cornerMark: false,
                washTone: .melatonin
            ) {
                VStack(alignment: .leading, spacing: 10) {
                    HStack(alignment: .center) {
                        Text(Self.shortAnchorLabel(trigger))
                            .font(.system(size: 13.5, weight: .semibold))
                            .foregroundStyle(theme.inkPrimary)
                        Spacer()
                        HStack(spacing: 4) {
                            Text("\(nightsSlash) nights ·")
                                .foregroundStyle(theme.inkSecondary)
                            Text(deltaText)
                                .foregroundStyle(theme.core21Color(deltaIsPositive ? .recoveryMint : .dangerRose))
                        }
                        .font(.system(size: 11.5, weight: .medium, design: .monospaced))
                    }

                    if let plotSpec {
                        GooseAlignedNightsPlotView(spec: plotSpec, height: AlignedNightsDetailScreen.plotHeight)
                    } else {
                        GooseState(model: StateSpec(kind: .empty, message: "No aligned nights yet",
                                                    emptyHint: "Score sleep nights to compare HR nadir timing")) { _ in }
                            .frame(maxWidth: .infinity, minHeight: AlignedNightsDetailScreen.plotHeight)
                    }

                    HStack(spacing: 6) {
                        Circle()
                            .fill(theme.core21Color(.indexYellow))
                            .frame(width: 7, height: 7)
                            .accessibilityHidden(true)
                        Text("HR Nadir \(nadirBpmText)")
                            .font(.system(size: 11.5, weight: .semibold, design: .monospaced))
                            .foregroundStyle(theme.inkPrimary)
                        Spacer()
                        Text("\(heroDuration) \(heroSuffix) · Raw 40–85 bpm")
                            .font(.system(size: 11, design: .monospaced))
                            .foregroundStyle(theme.inkSecondary)
                            .lineLimit(1)
                            .minimumScaleFactor(0.85)
                    }
                }
                .padding(14)
            }
            .accessibilityIdentifier("alignedNights.plot")

            // Standalone 5-option anchor segmented bar below chart
            HStack(spacing: 2) {
                ForEach(Self.anchorOrder, id: \.self) { option in
                    let active = option == trigger
                    Button {
                        withAnimation(.easeInOut(duration: 0.16)) {
                            trigger = option
                        }
                    } label: {
                        Text(Self.shortAnchorLabel(option))
                            .font(.system(size: 11.2, weight: active ? .semibold : .medium))
                            .foregroundStyle(active ? theme.inkPrimary : theme.inkSecondary)
                            .lineLimit(1)
                            .minimumScaleFactor(0.72)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 9)
                            .background(
                                Capsule(style: .continuous)
                                    .fill(active ? theme.elevated : .clear)
                            )
                            .overlay(
                                Capsule(style: .continuous)
                                    .strokeBorder(active ? theme.core21HairlineSoft : .clear, lineWidth: 1)
                            )
                            .contentShape(Capsule())
                    }
                    .buttonStyle(GoosePressButtonStyle(scale: 0.97))
                    .accessibilityAddTraits(active ? .isSelected : [])
                    .accessibilityIdentifier("alignedNights.trigger.\(option.rawValue)")
                }
            }
            .padding(4)
            .background(Capsule(style: .continuous).fill(theme.slab))
            .overlay(Capsule(style: .continuous).strokeBorder(theme.core21HairlineSoft, lineWidth: 1))

            // 5-row summary card including clinical honesty row
            GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                VStack(spacing: 0) {
                    summaryRow(label: "Nights aligned", value: nightsPair, valueColor: .inkPrimary)
                    alignedDivider
                    summaryRow(label: "HR Nadir", value: nadirBpmText, valueColor: .indexYellow)
                    alignedDivider
                    summaryRow(label: "Usual timing", value: usualText, valueColor: .inkPrimary)
                    alignedDivider
                    summaryRow(label: "Latest night", value: deltaFull, valueColor: deltaIsPositive ? .recoveryMint : .dangerRose)
                    alignedDivider
                    summaryRow(label: "Current night", value: "Excluded until scored", valueColor: .inkTertiary, monoValue: true)
                }
                .padding(.vertical, 4)
            }

            let sourceLabel: String = {
                switch reading.source {
                case .measured: "Measured nights"
                case .sampleAnchors: "Sample nights only"
                case .none: "No nights yet"
                }
            }()
            Text("15 min / bin · \(sourceLabel) · Anchor t′ = 0h \(Self.shortAnchorLabel(trigger))")
                .font(.system(size: 10.5, design: .monospaced))
                .foregroundStyle(theme.inkTertiary)
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.top, 2)
        }
    }

    private func summaryRow(label: String, value: String, valueColor: Core21Color, monoValue: Bool = false) -> some View {
        HStack(spacing: 8) {
            Text(label)
                .font(.system(size: 13.5, weight: .medium))
                .foregroundStyle(theme.inkSecondary)
            Spacer(minLength: 8)
            Text(value)
                .font(monoValue
                      ? .system(size: 12, weight: .medium, design: .monospaced)
                      : .system(size: 13.5, weight: .semibold, design: .monospaced))
                .foregroundStyle(theme.core21Color(valueColor))
                .lineLimit(1)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 12.5)
    }

    private var alignedDivider: some View {
        Rectangle()
            .fill(theme.core21HairlineSoft)
            .frame(height: 0.75)
            .padding(.horizontal, 14)
    }
}

/// The compound trigger in full: every compound in the history, the selected one's count, status, curves and table.
struct AlignedNightsCompoundSection: View {
    @Environment(\.gooseTheme) private var theme
    let history: TrendsHistory
    @Binding var compound: String?

    var body: some View {
        let selected = compound.flatMap { id in history.compounds.contains(TrendsCompoundColors.key(id)) ? id : nil }
            ?? history.compounds.first
        if !history.compounds.isEmpty {
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                GooseNumeral(
                    value: "By compound",
                    unit: nil,
                    type: .cardTitle(primary: "By compound", secondary: "\(history.compounds.count) in your history"),
                    spoken: "By compound, \(history.compounds.count) in your history"
                )
                GooseSurface(tier: .instrument, wash: .hero(.signalSleep), cornerMark: false) {
                    VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                        AlignedNightsCompoundPicker(history: history, selected: Binding(get: { selected }, set: { compound = $0 }))
                        if let selected {
                            AlignedNightsCompoundBody(reading: AlignedNightsCompoundReading(history: history, compoundId: selected),
                                                      role: TrendsCompoundColors.role(selected, in: history.roles), plotHeight: 220)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(GooseSpacing.s16)
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("alignedNights.byCompound")
        }
    }
}
