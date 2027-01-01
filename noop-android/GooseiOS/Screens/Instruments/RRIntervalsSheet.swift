import GooseAppState
import GooseBiohack
import SwiftUI
import GooseScreens

/// Pure `2×3` autonomic facts computed in a single `O(n)` pass over the full `MicroNightTrace`
/// BEFORE any visual envelope thinning so decimation never distorts physiological statistics.
struct RRAutonomicFacts: Equatable, Sendable {
    let meanRrText: String
    let rmssdTitle: String
    let rmssdText: String
    let hrRangeText: String
    let deepRemShareText: String
    let gapsText: String
    let coverageText: String

    nonisolated init(primary: MicroNightTrace, compare: MicroNightTrace?, comparing: Bool) {
        // Every number is the engine's (`GooseSpacetimeMicroEngine.summary`); this only words it.
        let facts = GooseSpacetimeMicroEngine.summary(of: primary)

        guard let meanRr = facts.meanRrMs else {
            meanRrText = GooseFormat.missing
            rmssdTitle = "RMSSD"
            rmssdText = GooseFormat.missing
            hrRangeText = GooseFormat.missing
            deepRemShareText = GooseFormat.missing
            gapsText = GooseFormat.missing
            coverageText = "0.0%"
            return
        }

        meanRrText = "\(GooseAccessibilityFormat.groupedInt(Int(meanRr.rounded()))) ms"

        let primaryRmssd = primary.summaryRmssdMs.flatMap { GooseFormat.number($0) }
        let priorRmssd = (comparing ? compare : nil)?.summaryRmssdMs.flatMap { GooseFormat.number($0) }
        if let primaryRmssd, let priorRmssd {
            rmssdTitle = "RMSSD vs prior"
            rmssdText = "\(primaryRmssd) / \(priorRmssd) ms"
        } else {
            rmssdTitle = "RMSSD"
            rmssdText = primaryRmssd.map { "\($0) ms" } ?? GooseFormat.missing
        }

        if let low = facts.lowHeartRateBpm, let high = facts.highHeartRateBpm {
            hrRangeText = "\(Int(low.rounded())) – \(Int(high.rounded())) bpm"
        } else {
            hrRangeText = GooseFormat.missing
        }

        if let deep = facts.deepShare, let rem = facts.remShare {
            deepRemShareText = "\(Int((deep * 100.0).rounded()))% / \(Int((rem * 100.0).rounded()))%"
        } else {
            deepRemShareText = "Unstaged"
        }

        gapsText = facts.gapCount == 0 ? "0" : "\(facts.gapCount) · \(RRIntervalsSheet.duration(facts.totalGapSec))"
        // Account for trailing right-edge gaps without double-subtracting them past the last beat offset.
        let duration = max(primary.windowDurationSec, 1.0)
        let effectiveCoverage = max(0.0, min(1.0, (duration - facts.totalGapSec) / duration))
        coverageText = "\(GooseFormat.number(effectiveCoverage * 100.0, digits: 1) ?? "0.0")%"
    }
}

/// One hour of R-R as the page shows it: the measured night, an optional prior night, where the beats came from, and
/// whether the read behind them was complete.
struct RRIntervalsReading: Equatable, Sendable {
    enum Source: Equatable, Sendable { case strap, sample, none }

    static let coverageRefusal = "R-R coverage unavailable for one or more sources"
    static let notRead = "Goose could not read this hour"

    let primary: MicroNightTrace
    let compare: MicroNightTrace?
    let truncated: Bool
    let source: Source
    let scoredDays: Int

    init(primary: MicroNightTrace, compare: MicroNightTrace?, truncated: Bool, source: Source, scoredDays: Int) {
        self.primary = primary
        self.compare = primary.beats.isEmpty ? nil : compare.flatMap { $0.beats.isEmpty ? nil : $0 }
        self.truncated = truncated
        self.source = source
        self.scoredDays = scoredDays
    }

    init(traces: (primary: MicroNightTrace, compare: MicroNightTrace?), bundle: GooseSnapshotBundle) {
        let primary = traces.primary
        self.init(primary: primary, compare: traces.compare,
                  truncated: !primary.isDemo && primary.beats.isEmpty && primary.subtitle == Self.coverageRefusal,
                  source: primary.beats.isEmpty ? .none : (primary.isDemo || bundle.persistedSampleVariant != nil ? .sample : .strap),
                  scoredDays: bundle.trends.laneSummaries.first { $0.lane == .hrv }?.last7Count ?? 0)
    }

    /// Nobody knows whether there are beats in this hour.
    var isUnread: Bool { !primary.isDemo && primary.beats.isEmpty && primary.subtitle == Self.notRead }
    var unavailable: String? {
        guard primary.beats.isEmpty else { return nil }
        return isUnread || truncated ? emptyText : "No beats in this hour"
    }
    var measuredBeats: Int { primary.beats.count }
    var segments: [[MicroRrBeat]] { GooseSpacetimeMicroEngine.runs(primary.beats) }
    var gapCount: Int { measuredBeats == 0 ? 0 : primary.gaps.count }

    var beatsLine: String {
        let count = GooseAccessibilityFormat.groupedInt(measuredBeats)
        switch source {
        case .strap: return "\(count) \(measuredBeats == 1 ? "beat" : "beats") measured"
        case .sample: return "\(count) sample beats"
        case .none: return isUnread ? "Not read" : "No beats measured"
        }
    }

    var gapsLine: String {
        switch source {
        case .none: return truncated ? "The read was incomplete" : primary.subtitle
        case .sample: return "Sample data · \(Self.gapWords(gapCount))"
        case .strap: return "0 synthesized · \(Self.gapWords(gapCount))"
        }
    }

    static func gapWords(_ count: Int) -> String { "\(count) \(count == 1 ? "gap" : "gaps") over 2.5 s" }

    var sourceText: String {
        switch source {
        case .strap: "Strap · measured R-R"
        case .sample: "Sample data"
        case .none: isUnread ? "Not read" : "No R-R in this hour"
        }
    }

    var truncationNotice: (title: String, detail: String)? {
        guard truncated else { return nil }
        return ("R-R read incomplete",
                "A source held more beats than the read returned for this hour. No trace is drawn, because a clipped one would hide the hour's last beats.")
    }

    var emptyText: String { isUnread ? Self.notRead : truncated ? "R-R read incomplete" : "No R-R recorded in this hour" }
    var rmssdText: String { primary.summaryRmssdMs.flatMap { GooseFormat.number($0) }.map { "\($0) ms" } ?? GooseFormat.missing }

    func autonomicFacts(comparing: Bool) -> RRAutonomicFacts {
        RRAutonomicFacts(primary: primary, compare: compare, comparing: comparing)
    }

    func readout(cursorOffsetSec: Double?, comparing: Bool, timeZone: TimeZone) -> RRIntervalsReadout {
        let end = primary.windowStartSec + Int64(primary.windowDurationSec.rounded())
        guard let cursorOffsetSec else {
            let hour = "\(GooseRROscilloscopePlot.clockHHMM(primary.windowStartSec, timeZone: timeZone)) – \(GooseRROscilloscopePlot.clockHHMM(end, timeZone: timeZone))"
            return RRIntervalsReadout(focal: primary.summaryRmssdMs.flatMap { GooseFormat.number($0) } ?? GooseFormat.missing,
                                      unit: "ms RMSSD", time: hour, context: Self.stageSummary(primary))
        }
        let print = GooseSpacetimeMicroEngine.contactPrint(primary: primary, compare: comparing ? compare : nil, offsetSec: cursorOffsetSec)
        let display = GooseRRPresentation.formatContactPrint(print, isDemo: primary.isDemo, timeZone: timeZone)
        guard !display.isNoSignal, let beat = GooseRROscilloscopePlot.beat(in: primary, at: cursorOffsetSec) else {
            return RRIntervalsReadout(focal: GooseFormat.missing, unit: "ms R-R", time: display.clockText,
                                      context: "No signal · nothing synthesized")
        }
        let currentBpm = Int((60_000.0 / beat.rrMs).rounded())
        var context = "\(Self.stageWord(print.stage)) · \(currentBpm) bpm"
        if comparing, let priorBeat = compare.flatMap({ GooseRROscilloscopePlot.beat(in: $0, at: cursorOffsetSec) }) {
            let priorBpm = Int((60_000.0 / priorBeat.rrMs).rounded())
            let delta = currentBpm - priorBpm
            let deltaText = delta > 0 ? "+\(delta)" : (delta < 0 ? "\(GooseFormat.minus)\(abs(delta))" : "0")
            context += " · prior \(priorBpm) (\(deltaText))"
        } else if let prior = display.compareHrText {
            context += " · prior \(prior)"
        }
        return RRIntervalsReadout(focal: GooseFormat.number(beat.rrMs) ?? GooseFormat.missing, unit: "ms R-R",
                                  time: display.clockText, context: context)
    }

    static func stageWord(_ stage: MicroSleepStage) -> String {
        switch stage {
        case .deep: GooseGlossary.stageDeep
        case .rem: GooseGlossary.stageRem
        case .light: GooseGlossary.stageLight
        case .awake: GooseGlossary.stageAwake
        case .unknown: "Unstaged"
        }
    }

    static func stageSummary(_ trace: MicroNightTrace) -> String {
        var seen: [MicroSleepStage] = []
        for epoch in trace.epochs where epoch.stage != .unknown && !seen.contains(epoch.stage) { seen.append(epoch.stage) }
        return seen.isEmpty ? stageWord(.unknown) : seen.map(stageWord).joined(separator: " · ")
    }
}

struct RRIntervalsReadout: Equatable, Sendable {
    let focal: String
    let unit: String
    let time: String
    let context: String
}

struct RRWindowKey: Equatable {
    let day: TimelineReadKey
    let startSec: Int64

    func sameSelection(as other: Self?) -> Bool {
        day.selection == other?.day.selection && startSec == other?.startSec
    }

    /// The scheduler checks this before and after sleeping. A source change must silence
    /// the next pulse even before SwiftUI handles its change notification.
    @MainActor func play(primary: MicroNightTrace, compare: MicroNightTrace?, from: Double,
                         activeWindow: () -> Self?, onBeat: (Bool, Double) -> Void, onSkip: (Double) -> Void) async {
        await GooseRRPlayback.play(primary: primary, compare: compare, startOffset: from,
                                   isPlaying: { activeWindow() == self }, onBeat: onBeat, onSkip: onSkip)
    }
}

struct RRWindowResult {
    let reading: RRIntervalsReading
    let snapshot: RrWindowSnapshot

    init(reading: RRIntervalsReading) {
        self.reading = reading
        snapshot = RRIntervalsCore21.buildSnapshot(primary: reading.primary)
    }
}

/// R-R Intervals on Core-14: linked `GoosePlot` lanes (beat-to-beat primary + Carbon Paper prior-night dashed overlay
/// + 30s sleep-stage strip) with `AxisFormat.minutesSeconds`, shared `PlotSyncCursor`, Core-14 autonomic bento,
/// and guaranteed `GooseRRPlayback` + piezo cleanup on dismiss / `onDisappear`.
struct RRIntervalsSheet: View {
    static let title = "R-R Intervals"
    static let closeSize = GooseDateStepper.controlSize
    static let skipNoteBeats = 6

    private let onWindowChanged: ((Int64) -> Void)?
    private let fixedBundle: GooseSnapshotBundle?
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.gooseTheme) private var theme
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @Environment(\.scenePhase) private var scenePhase

    @State private var steppedStartSec: Int64?
    @State private var selection: TimelineReadKey.Selection?
    @State private var loaded = InstrumentRead<RRWindowKey, RRWindowResult>()
    @State private var comparing: Bool
    @State private var syncCursor = PlotSyncCursor()
    @State private var playOffsetSec: Double?
    @State private var skippedSec: Double?
    @State private var beatsSinceSkip = 0
    @State private var playingKey: RRWindowKey?
    @State private var playTask: Task<Void, Never>?
    @State private var outputPreference: GooseRROutputPreference
    @State private var showTransportDrawer = false
    @State private var showSleepNightSheet = false
    @State private var viewportHeight: CGFloat = 0
    @State private var heightAroundPlot: CGFloat = 0

    init(bundle: GooseSnapshotBundle? = nil, initialCompare: Bool = true, outputStore: GooseRROutputStore? = nil,
         initialWindowStartSec: Int64? = nil, onWindowChanged: ((Int64) -> Void)? = nil) {
        fixedBundle = bundle
        self.onWindowChanged = onWindowChanged
        _steppedStartSec = State(initialValue: initialWindowStartSec)
        _outputPreference = State(initialValue: GooseRROutputPreference(liveStore: { outputStore ?? .launch }))
        _comparing = State(initialValue: initialCompare)
    }

    private func outputMode(for source: GooseDataMode) -> Binding<PhaseOutputMode> {
        func preferenceSource() -> GooseDataMode { source == .live && model.liveSourcesAllowed ? .live : .demo }
        return Binding {
            outputPreference.load(source: preferenceSource(), session: model.store,
                                  soundEnabled: model.prefs.soundEnabled, hapticsEnabled: model.prefs.hapticsEnabled)
        } set: { mode in
            outputPreference.save(mode, source: preferenceSource(), session: model.store)
        }
    }

    private var bundle: GooseSnapshotBundle? { fixedBundle ?? model.selectedBundle }

    private var readKey: RRWindowKey? {
        guard let bundle, !model.isSwitchingSample else { return nil }
        let day = TimelineReadKey(model: model, bundle: bundle)
        let chosen = selection == nil || selection == day.selection ? steppedStartSec : nil
        return RRWindowKey(day: day, startSec: chosen ?? GooseRRPresentation.resolveWindowStartSec(bundle: bundle))
    }

    private var isPlaying: Bool { playingKey != nil && playingKey == readKey }

    var body: some View {
        let key = readKey
        Group {
            if let bundle, let key {
                page(bundle, key: key)
            } else {
                GooseLoadingLine(error: model.selectedRead.error).frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .background(theme.void.ignoresSafeArea())
        #if os(iOS)
        .toolbar(.hidden, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        #endif
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.rrIntervals")
        .onDisappear(perform: stop)
        .onChange(of: scenePhase) { _, phase in if phase != .active { stop() } }
        .onChange(of: key) { previous, next in
            stop(preservingCursor: previous?.sameSelection(as: next) == true)
            if next == nil {
                navigator?.rrTransport = nil
                showTransportDrawer = false
            }
        }
        .onChange(of: showSleepNightSheet) { _, open in if open { stop() } }
        .onChange(of: navigator?.modal) { _, modal in if modal != nil { stop() } }
    }

    private func page(_ bundle: GooseSnapshotBundle, key: RRWindowKey) -> some View {
        let startSec = key.startSec
        let result = loaded.visible(for: key)
        let reading = result?.reading
        let shownCompare = comparing && reading?.compare != nil
        let domainStartMs = (reading?.primary.windowStartSec ?? startSec) * 1_000
        let scrubOffsetSec: Double? = isPlaying ? nil : syncCursor.cursorEpochMs.map { Double($0 - domainStartMs) / 1_000.0 }
        let cursor = playOffsetSec ?? scrubOffsetSec
        let mode = outputMode(for: bundle.mode)
        let hour = Int64(GooseSpacetimeMicroEngine.defaultWindowSec)
        let stepper = RRPage(read: .init(window: GooseRRPresentation.windowText(startSec: startSec, timeZone: bundle.timeZone),
                                         canStepLater: startSec + hour < bundle.today.nowEpochSec)) { intent in
            step(to: startSec + (intent == .earlier ? -hour : hour))
        }
        let compact = verticalSizeClass == .compact
        // Measure the stepper, readout, legend and facts at the current text size. Keep a
        // readable plot and let the page scroll when the full group cannot fit.
        let room = viewportHeight - heightAroundPlot - CGFloat(GooseSpacing.s8)
        let portraitHeight: CGFloat = reading?.measuredBeats == 0 ? 300 : max(210, min(300, room))
        let plotHeight: CGFloat = compact ? 210 : portraitHeight
        let layout = compact
            ? AnyLayout(HStackLayout(alignment: .top, spacing: GooseSpacing.s12))
            : AnyLayout(VStackLayout(spacing: GooseSpacing.s8))

        return VStack(spacing: 0) {
            header(bundle, startSec: startSec)
            // The play control stays reachable while the trace and its evidence scroll independently.
            layout {
                ScrollViewReader { scroll in
                    ScrollView {
                        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                            if let result {
                                let reading = result.reading
                                let tzAbbr = bundle.timeZone.abbreviation(for: Date(timeIntervalSince1970: Double(startSec + hour))) ?? ""
                                VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                                    if !compact { stepper }
                                    GooseSurface(tier: .instrument, wash: .hero(.signalOxygen), cornerMark: false, washTone: .oxygenBpc) {
                                        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                                            rrHeroReadout(reading: reading, cursor: cursor, comparing: shownCompare, timeZone: bundle.timeZone)
                                            rrLinkedPlots(reading: reading, snapshot: result.snapshot, compare: shownCompare ? reading.compare : nil,
                                                          timeZone: bundle.timeZone, plotHeight: plotHeight)
                                                .id("rr.trace")
                                        }
                                        .padding(.horizontal, GooseSpacing.s16)
                                        .padding(.vertical, GooseSpacing.s12)
                                    }
                                    if let notice = reading.truncationNotice { truncation(notice) }

                                    if reading.measuredBeats > 0 {
                                        autonomicFactsBento(reading.autonomicFacts(comparing: shownCompare))
                                    }
                                }
                                .onGeometryChange(for: CGFloat.self) { ($0.size.height - plotHeight).rounded() } action: {
                                    heightAroundPlot = $0
                                }
                                let windowEndSec = reading.primary.windowStartSec + Int64(reading.primary.windowDurationSec.rounded())
                                Text(tzAbbr.isEmpty
                                     ? "\(reading.beatsLine) · window ends \(GooseFormat.clock24(windowEndSec, bundle.timeZone))"
                                     : "\(reading.beatsLine) · window ends \(GooseFormat.clock24(windowEndSec, bundle.timeZone)) \(tzAbbr)")
                                    .font(.system(size: 11, design: .monospaced))
                                    .foregroundStyle(theme.color(.contentTertiary))
                                    .multilineTextAlignment(.center)
                                    .frame(maxWidth: .infinity)
                                    .padding(.top, 4)
                                    .accessibilityIdentifier("rr.evidence")
                                evidence(reading).padding(.top, GooseSpacing.s4)
                            } else {
                                GooseLoadingLine(error: nil).frame(maxWidth: .infinity, minHeight: GooseRROscilloscopePlot.height)
                            }
                        }
                        .padding(.bottom, GooseSpacing.s16)
                    }
                    .scrollIndicators(.hidden)
                    .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { viewportHeight = $0 }
                    .onChange(of: isPlaying) { _, active in
                        if active { scroll.scrollTo("rr.trace", anchor: .top) }
                    }
                }
                if let reading {
                    VStack(spacing: GooseSpacing.s8) {
                        if compact { stepper }
                        rrTransportCard(reading: reading, bundle: bundle, key: key,
                                        shownCompare: shownCompare, mode: mode)
                    }
                    .frame(maxWidth: compact ? 260 : .infinity)
                    .fixedSize(horizontal: false, vertical: true)
                }
            }
            .padding(.horizontal, GooseSpacing.pageEdge)
        }
        #if os(iOS)
        .sheet(isPresented: Binding(get: { navigator == nil && showTransportDrawer },
                                    set: { if navigator == nil { showTransportDrawer = $0 } })) {
            GooseRRTransportDrawerSheet(context: makeTransportContext(
                bundle: bundle, key: key, reading: reading, shownCompare: shownCompare, mode: mode
            ))
            .environment(model)
            .environment(\.gooseTheme, theme)
        }
        .sheet(isPresented: Binding(get: { navigator == nil && showSleepNightSheet },
                                    set: { if navigator == nil { showSleepNightSheet = $0 } })) {
            NavigationStack {
                NightBreakdownScreen()
                    .toolbar {
                        ToolbarItem(placement: .topBarTrailing) {
                            Button("Done") { showSleepNightSheet = false }
                                .foregroundStyle(theme.color(.contentPrimary))
                        }
                    }
            }
            .environment(model)
            .environment(\.gooseTheme, theme)
            .presentationBackground(theme.void)
        }
        #endif
        .onChange(of: isPlaying) { _, playing in navigator?.rrTransport?.isPlaying = playing }
        .onChange(of: shownCompare) { _, cmp in navigator?.rrTransport?.comparing = cmp }
        .task(id: key) {
            guard !Task.isCancelled, key == readKey else { return }
            let revisions = model.store.revisions
            selection = key.day.selection
            steppedStartSec = key.startSec
            loaded.begin(key)
            syncTransport(bundle: bundle, key: key, reading: reading, shownCompare: shownCompare, mode: mode)
            await loadHour(bundle, key: key, mode: mode)
            guard !Task.isCancelled else { return }
            await key.day.waitForChange(in: revisions)
            if !Task.isCancelled { loaded.invalidate(key) }
        }
    }

    private func loadHour(_ bundle: GooseSnapshotBundle, key: RRWindowKey, mode: Binding<PhaseOutputMode>) async {
        let traces = await model.loadMicroTraces(for: bundle, windowStartSec: key.startSec)
        guard !Task.isCancelled, key == readKey,
              let hour = try? await GooseAppState.rrHour(.init(dayISO: key.day.selection.dayISO, startEpochSec: key.startSec,
                                                              primary: traces.primary, prior: traces.compare)),
              let controls = try? await GooseAppState.rrTransport(.init(hour: hour, comparing: comparing)) else { return }
        let next = RRIntervalsReading(traces: (hour.primary, hour.prior), bundle: bundle)
        guard loaded.publish(RRWindowResult(reading: next), for: key, current: readKey) else { return }
        syncTransport(bundle: bundle, key: key, reading: next, shownCompare: controls.comparing, mode: mode)
    }

    @ViewBuilder
    private func rrLinkedPlots(reading: RRIntervalsReading, snapshot: RrWindowSnapshot,
                               compare: MicroNightTrace?, timeZone: TimeZone, plotHeight: CGFloat) -> some View {
        let startMs = reading.primary.windowStartSec * 1_000
        let selectedOffsetSec = isPlaying ? playOffsetSec : syncCursor.cursorEpochMs.map { Double($0 - startMs) / 1_000.0 }
        let baseSpec = RRIntervalsCore21.beatLoomSpec(
            primary: reading.primary,
            snapshot: snapshot,
            compare: compare,
            selectedOffsetSec: selectedOffsetSec,
            timeZone: timeZone
        )
        let loomSpec = GooseBeatLoomPlotSpec(
            windowMinutes: baseSpec.windowMinutes,
            minRrMs: baseSpec.minRrMs,
            maxRrMs: baseSpec.maxRrMs,
            beats: baseSpec.beats,
            comparisonBeats: baseSpec.comparisonBeats,
            gaps: baseSpec.gaps,
            comparisonGaps: baseSpec.comparisonGaps,
            stages: baseSpec.stages,
            selectedMinute: baseSpec.selectedMinute,
            selectedLabel: baseSpec.selectedLabel,
            comparisonLabel: compare.map { "\($0.title) · \(GooseAccessibilityFormat.groupedInt($0.beats.count)) beats  Compare sync" } ?? "Compare sync",
            axisLabels: baseSpec.axisLabels,
            spoken: baseSpec.spoken
        )

        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            if reading.primary.beats.isEmpty {
                ZStack {
                    GooseBeatLoomPlotView(spec: loomSpec, height: plotHeight)
                        .accessibilityIdentifier("rr.beatLoom")
                    Text(reading.unavailable ?? reading.emptyText)
                        .gooseType(.coordinate, color: .contentSecondary)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, GooseSpacing.s16)
                }
            } else {
                GooseBeatLoomPlotView(spec: loomSpec, height: plotHeight) { minute in
                    if let minute {
                        syncCursor.cursorEpochMs = startMs + Int64((minute * 60_000).rounded())
                    } else {
                        syncCursor.cursorEpochMs = nil
                    }
                }
                .accessibilityIdentifier("rr.beatLoom")
            }

            let hasAwake = reading.primary.epochs.contains { $0.stage == .awake }
            let legendStages: [(String, GooseBeatLoomPlotSpec.SleepStage)] = hasAwake
                ? [("Deep", .deep), ("REM", .rem), ("Light", .light), ("Awake", .awake)]
                : [("Deep", .deep), ("REM", .rem), ("Light", .light)]
            let title = Text("30s stages").gooseType(.caption, color: .contentTertiary).fixedSize()
            let keys = ForEach(legendStages, id: \.0) { label, stage in
                HStack(spacing: 3) {
                    RoundedRectangle(cornerRadius: 1.5)
                        .fill(theme.core21Color(stage.color, opacity: stage.fillOpacity))
                        .frame(width: 7, height: 7)
                    Text(label).font(.caption2).foregroundStyle(theme.color(.contentSecondary))
                }.fixedSize()
            }
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 10) {
                    title
                    Spacer(minLength: 4)
                    keys
                }
                VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                    title
                    GooseFlowLayout(spacing: 10, lineSpacing: GooseSpacing.s4) { keys }
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("micro.beatLoom")
    }

    // MARK: - Header (`< R-R Intervals    ☾ Night breakdown`)

    private func header(_ bundle: GooseSnapshotBundle, startSec: Int64) -> some View {
        HStack(spacing: GooseSpacing.s12) {
            Button {
                stop()
                dismiss()
            } label: {
                Image(systemName: "chevron.backward")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(theme.color(.contentPrimary))
                    .frame(width: Self.closeSize, height: Self.closeSize)
                    .background(theme.elevated, in: Circle())
                    .overlay(Circle().strokeBorder(theme.hairlineRim, lineWidth: 1))
            }
            .buttonStyle(GoosePressButtonStyle(scale: 0.94))
            .accessibilityLabel("Back")
            .accessibilityIdentifier("micro.close")

            Text(Self.title)
                .font(.system(size: 19, weight: .bold))
                .tracking(-0.3)
                .foregroundStyle(theme.color(.contentPrimary))
                .lineLimit(1)
                .minimumScaleFactor(0.85)
                .accessibilityAddTraits(.isHeader)

            Spacer(minLength: GooseSpacing.s8)

            Button {
                stop()
                if let navigator {
                    navigator.open(.instrument(.nightBreakdown))
                } else {
                    showSleepNightSheet = true
                }
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: "moon.fill")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(theme.color(.contentPrimary))
                    Text("Night breakdown")
                        .font(.system(size: 11.5, weight: .semibold))
                        .foregroundStyle(theme.color(.contentPrimary))
                        .lineLimit(1)
                        .fixedSize(horizontal: true, vertical: false)
                }
                .padding(.horizontal, 11)
                .frame(minHeight: 34)
                .background(theme.elevated, in: Capsule())
                .overlay(Capsule().strokeBorder(theme.hairlineRim, lineWidth: 1))
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(GoosePressButtonStyle(scale: 0.96))
            .accessibilityIdentifier("rr.sleepNight")
        }
        .padding(.horizontal, GooseSpacing.pageEdge)
        .padding(.vertical, 6)
    }

    private func rrHeroReadout(reading: RRIntervalsReading, cursor: Double?, comparing: Bool, timeZone: TimeZone) -> some View {
        let readout = reading.readout(cursorOffsetSec: reading.measuredBeats > 0 ? cursor : nil,
                                      comparing: comparing, timeZone: timeZone)
        let beatText = GooseAccessibilityFormat.groupedInt(reading.measuredBeats)
        let totalGapSec = reading.primary.gaps.reduce(0.0) { $0 + ($1.endOffsetSec - $1.startOffsetSec) }
        let gapBadge = totalGapSec > 0 ? "\(Self.duration(totalGapSec)) gap in 1h view" : "0 gaps in 1h view"

        let displayFocal: String = {
            if readout.unit == "ms R-R", let raw = Int(readout.focal), raw >= 1_000 {
                return GooseAccessibilityFormat.groupedInt(raw)
            }
            return readout.focal
        }()

        return HStack(alignment: .top, spacing: 8) {
            VStack(alignment: .leading, spacing: 4) {
                HStack(alignment: .bottom, spacing: 5) {
                    GooseDotMatrixNumeralView(
                        displayFocal,
                        role: .heroRr,
                        colorRole: readout.focal == GooseFormat.missing ? .contentTertiary : .contentPrimary,
                        unitForSemantics: readout.unit
                    )
                    Text(readout.unit)
                        .font(.system(size: 12.5, weight: .medium, design: .monospaced))
                        .foregroundStyle(theme.color(.contentSecondary))
                        .padding(.bottom, 5)
                }
                Text(reading.unavailable ?? "\(beatText) beats")
                    .font(.system(size: 11.5, weight: .medium, design: .monospaced))
                    .foregroundStyle(theme.color(.contentSecondary))
                    .accessibilityIdentifier("rr.beats")
            }
            Spacer(minLength: 6)
            VStack(alignment: .trailing, spacing: 3) {
                Text(readout.time)
                    .font(.system(size: 12.5, weight: .semibold, design: .monospaced))
                    .foregroundStyle(theme.color(.contentPrimary))
                Text(readout.context)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(theme.color(.contentSecondary))
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                Text(skippedSec.map { "Skipped \(Self.duration($0)) without signal" } ?? (reading.measuredBeats > 0 ? gapBadge : ""))
                    .font(.system(size: 11, weight: .semibold, design: .monospaced))
                    .foregroundStyle(theme.color(totalGapSec > 0 ? .signalAmber : .contentTertiary))
                    .padding(.top, 2)
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("micro.contactPrint")
    }

    private func rrTransportCard(
        reading: RRIntervalsReading,
        bundle: GooseSnapshotBundle,
        key: RRWindowKey,
        shownCompare: Bool,
        mode: Binding<PhaseOutputMode>
    ) -> some View {
        RRControls(read: .init(playing: isPlaying, unavailable: reading.unavailable, output: mode.wrappedValue.label,
                               comparison: reading.compare?.title, comparing: shownCompare)) { intent in
            guard key == readKey else { return }
            switch intent {
            case .playPause: togglePlay(reading, key: key, comparing: shownCompare, mode: mode)
            case .output:
                stop()
                if let navigator {
                    navigator.rrTransport = makeTransportContext(bundle: bundle, key: key, reading: reading,
                                                               shownCompare: shownCompare, mode: mode)
                    navigator.modal = .rrTransport
                } else { showTransportDrawer = true }
            case .compare:
                stop()
                comparing.toggle()
            }
        }
    }

    private func step(to startSec: Int64) {
        stop()
        comparing = false
        steppedStartSec = startSec
        onWindowChanged?(startSec)
    }

    // MARK: - Readout, counts, autonomic facts, notice, evidence

    private func autonomicFactsBento(_ facts: RRAutonomicFacts) -> some View {
        GooseSurface(tier: .slab, wash: .active(.signalOxygen), cornerMark: false, washTone: .oxygenBpc) {
            VStack(spacing: 0) {
                factPairRow(leftTitle: "Mean R-R", leftValue: facts.meanRrText, leftHighlight: nil,
                            rightTitle: facts.rmssdTitle, rightValue: facts.rmssdText, rightHighlight: nil)
                rrDivider
                factPairRow(leftTitle: "HR range", leftValue: facts.hrRangeText, leftHighlight: nil,
                            rightTitle: "Deep / REM beats", rightValue: facts.deepRemShareText, rightHighlight: nil)
                rrDivider
                factPairRow(leftTitle: "Gaps >2.5 s", leftValue: facts.gapsText,
                            leftHighlight: facts.gapsText == "0" ? nil : .signalAmber,
                            rightTitle: "Coverage", rightValue: facts.coverageText, rightHighlight: nil)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("rr.facts")
    }

    private func factPairRow(leftTitle: String, leftValue: String, leftHighlight: GooseColorRole?,
                             rightTitle: String, rightValue: String, rightHighlight: GooseColorRole?) -> some View {
        HStack(spacing: 0) {
            factCell(title: leftTitle, value: leftValue, highlight: leftHighlight)
            Rectangle()
                .fill(theme.color(.borderGraticuleFaint))
                .frame(width: GooseSpacing.surfaceHairlineWidth, height: 34)
            factCell(title: rightTitle, value: rightValue, highlight: rightHighlight)
        }
    }

    private func factCell(title: String, value: String, highlight: GooseColorRole? = nil) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title).gooseType(.coordinate, color: .contentSecondary)
            Text(value)
                .gooseType(.cardTitle, color: highlight ?? (value == GooseFormat.missing ? .contentTertiary : .contentPrimary))
                .monospacedDigit().minimumScaleFactor(0.75)
        }
        .fixedSize(horizontal: false, vertical: true)
        .padding(.horizontal, GooseSpacing.s16)
        .padding(.vertical, 9)
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }

    private func makeTransportContext(
        bundle: GooseSnapshotBundle,
        key: RRWindowKey,
        reading: RRIntervalsReading?,
        shownCompare: Bool,
        mode: Binding<PhaseOutputMode>
    ) -> GooseRRTransportContext {
        let startSec = key.startSec
        let hour = Int64(GooseSpacetimeMicroEngine.defaultWindowSec)
        let endSec = startSec + hour
        let windowText = GooseRRPresentation.windowText(startSec: startSec, timeZone: bundle.timeZone)
        let context = GooseRRTransportContext(
            windowText: windowText,
            canStepLater: endSec < bundle.today.nowEpochSec,
            isPlaying: isPlaying,
            canPlay: (reading?.measuredBeats ?? 0) > 0,
            comparing: shownCompare,
            outputMode: { mode.wrappedValue },
            setOutputMode: { if key == readKey { mode.wrappedValue = $0 } },
            onEarlier: { if key == readKey { step(to: startSec - hour) } },
            onLater: { if key == readKey { step(to: endSec) } },
            onTogglePlay: {
                if let reading { togglePlay(reading, key: key, comparing: shownCompare, mode: mode) }
            }
        )
        context.isCurrent = { key == readKey }
        context.disabledReason = reading?.unavailable ?? "Reading beat intervals"
        return context
    }

    private func syncTransport(
        bundle: GooseSnapshotBundle,
        key: RRWindowKey,
        reading: RRIntervalsReading?,
        shownCompare: Bool,
        mode: Binding<PhaseOutputMode>
    ) {
        guard key == readKey, let existing = navigator?.rrTransport else { return }
        let updated = makeTransportContext(bundle: bundle, key: key, reading: reading,
                                           shownCompare: shownCompare, mode: mode)
        existing.isCurrent = updated.isCurrent
        existing.windowText = updated.windowText
        existing.canStepLater = updated.canStepLater
        existing.isPlaying = updated.isPlaying
        existing.canPlay = updated.canPlay
        existing.disabledReason = updated.disabledReason
        existing.comparing = updated.comparing
        existing.outputMode = updated.outputMode
        existing.setOutputMode = updated.setOutputMode
        existing.onEarlier = updated.onEarlier
        existing.onLater = updated.onLater
        existing.onTogglePlay = updated.onTogglePlay
    }

    private func truncation(_ notice: (title: String, detail: String)) -> some View {
        GooseSurface(tier: .slab, wash: .active(.signalWarning), cornerMark: false) {
            HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s8) {
                Circle().fill(theme.color(.signalWarning)).frame(width: GooseSpacing.s8, height: GooseSpacing.s8)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(notice.title).gooseType(.labelMedium)
                    Text(notice.detail).gooseType(.coordinate, color: .contentSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .padding(GooseSpacing.s16)
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("rr.truncated")
    }

    private func evidence(_ reading: RRIntervalsReading) -> some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            GooseNumeral(
                value: "Evidence",
                unit: nil,
                type: .cardTitle(primary: "Evidence", secondary: "source · days scored"),
                spoken: "Evidence, source, days scored"
            )
            GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                VStack(spacing: 0) {
                    GooseRow(model: RowSpec(title: "Source", accessory: .value(reading.sourceText))) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                    rrDivider
                    GooseRow(model: RowSpec(title: "RMSSD this hour", accessory: .value(reading.rmssdText))) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                    rrDivider
                    GooseRow(model: RowSpec(title: "HRV scored", accessory: .value(TrendsSummaries.scored(reading.scoredDays)),
                                            disclosureDetail: "RMSSD, last 7 days")) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                    rrDivider
                    GooseRow(model: RowSpec(title: "Prior night", accessory: .value(reading.compare?.title ?? "None at this hour"))) { EmptyView() } trailing: { EmptyView() } send: { _ in }
                }
            }
            .accessibilityIdentifier("rr.evidence")
        }
    }

    private var rrDivider: some View {
        Rectangle()
            .fill(theme.color(.coreDivider))
            .frame(height: GooseSpacing.surfaceHairlineWidth)
            .padding(.leading, GooseSpacing.s16)
    }

    nonisolated static func duration(_ seconds: Double) -> String {
        let whole = Int(seconds.rounded())
        return whole >= 60 ? "\(whole / 60)m \(String(format: "%02d", whole % 60))s" : "\(GooseFormat.number(seconds, digits: 1) ?? "") s"
    }

    // MARK: - Output mode and playback

    private func togglePlay(_ reading: RRIntervalsReading, key: RRWindowKey, comparing: Bool, mode: Binding<PhaseOutputMode>) {
        guard key == readKey, loaded.visible(for: key) != nil else { return }
        if isPlaying {
            stop()
            return
        }
        guard reading.measuredBeats > 0 else { return }
        playingKey = key
        skippedSec = nil
        let primary = reading.primary
        let compare = comparing ? reading.compare : nil
        let startMs = primary.windowStartSec * 1_000
        let cursor = syncCursor.cursorEpochMs.map { Double($0 - startMs) / 1_000.0 } ?? 0
        let from = cursor <= (primary.beats.last?.offsetSec ?? 0) ? cursor : 0
        playTask = Task { @MainActor in
            await key.play(
                primary: primary,
                compare: compare,
                from: from,
                activeWindow: { playingKey == key ? readKey : nil },
                onBeat: { isPrimary, offsetSec in
                    let output = GooseRROutput(
                        mode: mode.wrappedValue,
                        soundAllowed: model.prefs.soundEnabled,
                        hapticsAllowed: model.prefs.hapticsEnabled,
                        comparing: compare != nil
                    )
                    model.playPhaseBeat(isPrimary: isPrimary, soundEnabled: output.sound, hapticsEnabled: output.haptic)
                    if isPrimary {
                        playOffsetSec = offsetSec
                        syncCursor.cursorEpochMs = startMs + Int64((offsetSec * 1_000).rounded())
                        beatsSinceSkip += 1
                        if beatsSinceSkip > Self.skipNoteBeats { skippedSec = nil }
                    }
                },
                onSkip: {
                    skippedSec = $0
                    beatsSinceSkip = 0
                }
            )
            guard !Task.isCancelled, playingKey == key else { return }
            playingKey = nil
            playOffsetSec = nil
            skippedSec = nil
            model.stopPhasePlayback()
        }
    }

    private func stop() { stop(preservingCursor: false) }

    private func stop(preservingCursor: Bool) {
        playingKey = nil
        playTask?.cancel()
        playTask = nil
        playOffsetSec = nil
        skippedSec = nil
        if !preservingCursor { syncCursor.cursorEpochMs = nil }
        model.stopPhasePlayback()
    }
}

@Observable @MainActor
final class GooseRRTransportContext {
    var windowText: String
    var canStepLater: Bool
    var isPlaying: Bool
    var canPlay: Bool
    var isCurrent: () -> Bool = { true }
    var disabledReason = "No beats in this hour"
    var comparing: Bool
    var outputMode: () -> PhaseOutputMode
    var setOutputMode: (PhaseOutputMode) -> Void
    var onEarlier: () -> Void
    var onLater: () -> Void
    var onTogglePlay: () -> Void

    init(windowText: String, canStepLater: Bool, isPlaying: Bool, canPlay: Bool, comparing: Bool,
         outputMode: @escaping () -> PhaseOutputMode, setOutputMode: @escaping (PhaseOutputMode) -> Void,
         onEarlier: @escaping () -> Void, onLater: @escaping () -> Void, onTogglePlay: @escaping () -> Void) {
        self.windowText = windowText
        self.canStepLater = canStepLater
        self.isPlaying = isPlaying
        self.canPlay = canPlay
        self.comparing = comparing
        self.outputMode = outputMode
        self.setOutputMode = setOutputMode
        self.onEarlier = onEarlier
        self.onLater = onLater
        self.onTogglePlay = onTogglePlay
    }
}

struct GooseRRTransportDrawerSheet: View {
    let context: GooseRRTransportContext

    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @Environment(\.gooseTheme) private var theme

    var outputSelection: Binding<PhaseOutputMode> {
        Binding(get: { context.outputMode() }, set: { context.setOutputMode($0) })
    }

    var playbackButton: RRControls.PlayButton {
        RRControls.PlayButton(playing: context.isPlaying, unavailable: context.canPlay ? nil : context.disabledReason) {
            dismiss()
            context.onTogglePlay()
        }
    }

    @ViewBuilder
    private var hourButtons: some View {
        GoosePill(model: PillSpec(kind: .glass, actions: [CoreAction("rr.earlier", "Earlier hour")])) { _ in
            context.onEarlier()
        }
        GoosePill(model: PillSpec(kind: .glass, actions: [
            CoreAction("rr.later", "Later hour", enabled: context.canStepLater)
        ])) { _ in context.onLater() }
    }

    var transportFooter: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: GooseSpacing.s8) {
                HStack(spacing: GooseSpacing.s8) { hourButtons }.fixedSize()
                playbackButton.frame(minWidth: 240)
            }
            VStack(spacing: GooseSpacing.s8) {
                HStack(spacing: GooseSpacing.s8) { hourButtons }
                playbackButton
            }
        }
    }

    func outputSwitch(soundAllowed: Bool, hapticsAllowed: Bool) -> RRControls.OutputSwitch<PhaseOutputMode> {
        let mode = outputSelection
        let output = GooseRROutput(mode: mode.wrappedValue, soundAllowed: soundAllowed,
                                  hapticsAllowed: hapticsAllowed, comparing: context.comparing)
        return RRControls.OutputSwitch(selection: mode, modes: PhaseOutputMode.allCases,
                                       label: { $0.label }, caption: output.caption)
    }

    var body: some View {
        if context.isCurrent() {
            drawer
        } else {
            GooseLoadingLine(error: model.selectedRead.error)
        }
    }

    private var drawer: some View {
        let mint = theme.core21Color(.recoveryMint)

        let lastBeatLabel: String = context.canPlay ? "Measured beats in window" : context.disabledReason
        let displayWindowText = context.windowText

        return GoosePeekingSheetDeck(
            eyebrow: "STRAP SIGNAL",
            titlePrimary: "R-R",
            titleSecondary: "transport",
            washTone: .oxygenBpc,
            rimAccent: .oxygenBpc,
            onDismiss: { dismiss() },
            body: {
                VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                    GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
                        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                            HStack {
                                Text("Hour")
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(theme.inkSecondary)
                                Spacer()
                                Text(displayWindowText)
                                    .font(.system(size: 11.5, weight: .semibold, design: .monospaced))
                                    .foregroundStyle(theme.inkPrimary)
                            }
                            Divider().overlay(theme.core21HairlineSoft)
                            HStack {
                                Text("Beat capture")
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(theme.inkSecondary)
                                Spacer()
                                Text(lastBeatLabel)
                                    .font(.system(size: 11.5, weight: .semibold, design: .monospaced))
                                    .foregroundStyle(context.canPlay ? mint : theme.inkTertiary)
                            }
                        }
                        .padding(GooseSpacing.s12)
                    }

                    outputSwitch(soundAllowed: model.prefs.soundEnabled, hapticsAllowed: model.prefs.hapticsEnabled)
                }
            },
            footer: { transportFooter }
        )
        .background(GooseInstrumentOrientation())
        .presentationDetents([.height(480), .large])
        .presentationDragIndicator(.hidden)
        .presentationBackground(.clear)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("sheet.rrTransport")
    }
}
