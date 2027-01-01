import GooseAppState
import GooseBiohack
import SwiftUI
import GooseScreens

/// The selected past day's publication can change independently of the present bundle serial.
struct TimelineReadKey: Equatable {
    struct Selection: Equatable {
        let store: UUID
        let generation: UInt64
        let admission: UInt64
        let mode: GooseDataMode
        let bundleMode: GooseDataMode
        let variant: SampleVariant?
        let zone: TimeZone
        let day: PkLocalDate
        let dayISO: String
    }

    let selection: Selection
    let revision: UInt64
    let serial: Int
    let present: Bool
    let today: TodaySnapshot
    let inputs: TodayInputs
    let meals: [GooseFoodEntry]
    let telemetry: GooseSpacetimeTelemetry?

    @MainActor init(model: GooseAppModel, bundle: GooseSnapshotBundle) {
        let store = model.store
        selection = Selection(store: store.id, generation: model.liveSourceGeneration,
                              admission: store.admission.generation, mode: model.mode, bundleMode: bundle.mode,
                              variant: bundle.persistedSampleVariant, zone: bundle.timeZone,
                              day: model.selectedDay, dayISO: bundle.today.dayIso)
        revision = store.revisions.revision
        serial = model.bundleSerial
        present = model.isPresent(bundle)
        today = bundle.today
        inputs = bundle.inputs.today
        meals = bundle.inputs.weekFood
        telemetry = bundle.spacetime
    }

    /// The counter itself is not observable. The stream immediately yields the current revision,
    /// including a commit that happened while the asynchronous read was suspended.
    @MainActor func waitForChange(in revisions: GooseStoreRevisions) async {
        for await next in revisions.commits() where next != revision { return }
    }
}

/// Only the task that still owns the selection can publish or invalidate its result.
struct InstrumentRead<Key: Equatable, Value> {
    private var key: Key?
    private var value: Value?

    init() {}

    mutating func begin(_ next: Key) {
        if key != next { value = nil }
        key = next
    }

    func visible(for current: Key?) -> Value? {
        key == current ? value : nil
    }

    @discardableResult
    mutating func publish(_ result: Value, for request: Key, current: Key?) -> Bool {
        guard !Task.isCancelled, key == request, request == current else { return false }
        value = result
        return true
    }

    mutating func invalidate(_ request: Key) {
        guard key == request else { return }
        self = Self()
    }
}

struct TimelineResult {
    let timeline: GooseTimelineModel
    let caffeine: CaffeineFacts?
    var cutoff: GooseBedtimeCutoff { timeline.cutoff() }
}

/// The 36h Timeline (`timeline-36h` Core-21 parity):
/// - `< 36h Timeline` header + `• Strap` pill
/// - Telemetry band (`Sun, Dec 20 · Perth AWST`, dot-matrix `02:30`, `70 bpm Ref`, `42.2 mg @ 02:30`)
/// - 3 synchronized stacked lanes (`Heart rate · bpm`, `Sleep stages · Ref`, `Caffeine · mg`)
///   sharing one x-axis, crimson `NOW 02:30` line, dashed `Bed · — mg` cutoff, right-edge `90m` hatched gap,
///   and bottom amber hatched `//// 02:30–04:00 AWST · 90m off-wrist gap · unmeasured` banner.
/// - Honesty guard: open night displays `— mg / Unscored @ cutoff` (never `66 mg`).
/// - Lower cards: `Bedtime 23:00` + `Peak HR Ref` (`R-R Intervals >`), collapsed `Bedtime Cutoff`, and `Evidence` card.
struct Timeline36hScreen: View {
    enum DisplayMode: String, Sendable {
        case timeline36h
    }

    let model: GooseAppModel
    let navigator: GooseNavigator?
    var initialDisplayMode: DisplayMode = .timeline36h
    var initialSelectedEpochSec: Int64? = nil
    var onOpenRrHour: ((Int64?) -> Void)? = nil
    var onOpenBehaviours: (() -> Void)? = nil
    @State private var loaded = InstrumentRead<TimelineReadKey, TimelineResult>()
    @State private var showingCaffeine = false
    @State private var selection: TimelineReadKey.Selection?

    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @State private var preview: GooseBedtimeCutoff?
    @State private var syncCursor = PlotSyncCursor()
    @State private var cutoffDrawerOpen = false

    private var bundle: GooseSnapshotBundle? { model.selectedBundle }
    private var readKey: TimelineReadKey? {
        guard let bundle, !model.isSwitchingSample else { return nil }
        return TimelineReadKey(model: model, bundle: bundle)
    }
    private var result: TimelineResult? { loaded.visible(for: readKey) }
    private var activeCutoff: GooseBedtimeCutoff? {
        guard let result else { return nil }
        if let context = navigator?.timelineCutoff, context.timeline == result.timeline { return context.cutoff }
        return preview ?? result.cutoff
    }

    static func shouldDismiss(for event: Event) -> Bool {
        event.id == "timeline.back" && event.operation == .activate
    }

    @State private var showKey = false

    var body: some View {
        let isStrap = model.mode == .live
        timeline36hBody(isV4: false, isStrap: isStrap)
    }

    private func timeline36hBody(isV4: Bool, isStrap: Bool) -> some View {
        let key = readKey
        let current = loaded.visible(for: key)
        let timeline = current?.timeline
        let caffeine = current?.caffeine
        return ScrollView {
            VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                if let timeline, let currentCutoff = activeCutoff {
                    let reading = currentCutoff.isAdjusted ? timeline.reading(at: currentCutoff) : nil
                    let measuredPeak = timeline.heart.runs.joined().map(\.bpm).max()
                    let peakHr: Double? = measuredPeak
                        ?? bundle?.spacetime?.hrSamples.map(\.bpm).max()
                    let minHr: Double? = timeline.heart.runs.joined().map(\.bpm).min()
                        ?? bundle?.spacetime?.hrSamples.map(\.bpm).min()

                    TimelineTelemetryBand(
                        timeline: timeline,
                        syncCursor: syncCursor,
                        bundle: bundle,
                        isV4: isV4
                    )

                    TimelineHeroInstrumentWell(
                        timeline: timeline,
                        cutoff: currentCutoff,
                        syncCursor: syncCursor,
                        bundle: bundle,
                        isOpenNight: false
                    )

                    HStack(alignment: .top, spacing: GooseSpacing.coreBentoGap) {
                        TimelineAtCutoffBento(
                            timeline: timeline,
                            cutoff: currentCutoff,
                            reading: reading,
                            bedtimeCaffeineMg: caffeine?.atBedMg,
                            leftOut: bundle.flatMap { bundle in
                                let shown = JournalPage.canonical(reading?.compoundId ?? PkCompoundCatalog.caffeine.id)
                                return JournalPage.onBoard(bundle).first { JournalPage.canonical($0.compoundId) == shown }?.dosesLeftOut
                            },
                            isOpenNight: false,
                            onOpenDrawer: openCutoffDrawer,
                            onReset: resetCutoff
                        )
                        TimelinePeakHrBento(
                            peakHr: peakHr,
                            isRef: measuredPeak == nil,
                            onOpenRrIntervals: openRrHour
                        )
                    }

                    TimelinePage(read: .init(anchor: timeline.anchorWord,
                                             latest: caffeine?.latestEpochSec.map { GooseFormat.clock24($0, timeline.timeZone) } ?? "—",
                                             showBehaviours: onOpenBehaviours != nil)) { intent in
                        switch intent {
                        case .hour: openRrHour()
                        case .timeline: break
                        case .shortTrend: navigator?.openTrends(window: .days21)
                        case .longTrend: navigator?.openTrends(window: .days90)
                        case .now: syncCursor.cursorEpochMs = nil
                        case .key: showKey.toggle()
                        case .latestCaffeine: showingCaffeine = true
                        case .behaviours: onOpenBehaviours?()
                        }
                    }

                    if showKey {
                        GooseTimelineKey(timeline: timeline)
                            .padding(.horizontal, 4)
                    }

                    TimelineCutoffHandle(cutoff: currentCutoff, timeZone: timeline.timeZone, onOpen: openCutoffDrawer)

                    let recentDays = (bundle?.inputs.trends.days ?? []).sorted { $0.dayIso < $1.dayIso }.suffix(30)
                    let windowDays = recentDays.count
                    let measuredDays = recentDays.filter {
                        ($0.restingHrBpm?.isFinite ?? false) || ($0.hrvMs?.isFinite ?? false) || ($0.sleepMinutes?.isFinite ?? false)
                    }.count
                    TimelineEvidenceCard(
                        isStrap: isStrap,
                        minHr: minHr,
                        peakHr: peakHr,
                        measuredDays: measuredDays,
                        windowDays: windowDays,
                        onOpenTrends: navigator.map { nav in { nav.openTrends(window: .days90) } }
                    )
                } else {
                    GooseLoadingLine(error: model.selectedRead.error)
                }
            }
            .padding(.horizontal, GooseSpacing.pageEdge)
            .padding(.top, 4)
            .padding(.bottom, GooseSpacing.s24 + GooseSpacing.s16)
        }
        .scrollIndicators(.hidden)
        .safeAreaInset(edge: .top, spacing: 0) {
            timelineHeader(isStrap: isStrap)
                .padding(.horizontal, GooseSpacing.pageEdge)
                .padding(.vertical, 6)
                .background(theme.void.ignoresSafeArea(edges: .top))
        }
        .background(theme.void.ignoresSafeArea())
        .environment(model)
        .onChange(of: key) { previous, next in
            if previous?.selection == next?.selection, let context = navigator?.timelineCutoff {
                preview = context.cutoff
            }
            navigator?.timelineCutoff = nil
        }
        .task(id: key) {
            guard let key, let bundle, key == readKey, !Task.isCancelled else { return }
            if selection == key.selection, let context = navigator?.timelineCutoff { preview = context.cutoff }
            let revisions = model.store.revisions
            loaded.begin(key)
            await rebuild(bundle, for: key)
            guard !Task.isCancelled else { return }
            await key.waitForChange(in: revisions)
            if !Task.isCancelled { loaded.invalidate(key) }
        }
        #if os(iOS)
        .toolbar(.hidden, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        .sheet(isPresented: $showingCaffeine) {
            if let timeline = result?.timeline, let caffeine = result?.caffeine {
                LatestCaffeineSheet(read: .init(
                    latest: caffeine.latestEpochSec.map { GooseFormat.clock24($0, timeline.timeZone) } ?? "Unavailable",
                    bedtime: GooseFormat.clock24(caffeine.bedtimeEpochSec, timeline.timeZone),
                    doseMg: caffeine.doseMg.map { GooseFormatter.amount($0, unit: .mg).text } ?? "Not recorded",
                    atBedMg: caffeine.atBedMg.map { GooseFormat.level($0) + " mg est." } ?? "Unknown",
                    halfLifeHours: caffeine.halfLifeHours.map { GooseFormat.level($0) + " h" } ?? "Unknown",
                    thresholdMg: GooseFormat.level(caffeine.thresholdMg) + " mg", passed: caffeine.passed
                )) { _ in showingCaffeine = false }
                .background(GooseInstrumentOrientation())
                .presentationDetents([.medium, .large])
            } else if result == nil {
                GooseLoadingLine(error: model.selectedRead.error)
            } else {
                Text("Caffeine estimate unavailable")
            }
        }
        .sheet(isPresented: Binding(get: { navigator == nil && cutoffDrawerOpen },
                                    set: { if navigator == nil { cutoffDrawerOpen = $0 } })) {
            if let timeline = result?.timeline, let currentCutoff = activeCutoff {
                GooseTimelineCutoffDrawerSheet(
                    timeline: timeline,
                    cutoff: Binding(get: { activeCutoff ?? currentCutoff }, set: { if key == readKey { preview = $0 } }),
                    isOpenNight: bundle?.today.metrics.sleepMinutes == nil
                )
                .environment(model)
                .environment(\.gooseTheme, theme)
                .environment(\.gooseNumeralStyle, model.prefs.numeralStyle)
                .preferredColorScheme(.dark)
            }
        }
        #endif
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.timeline36h")
    }

    private func timelineHeader(isStrap: Bool) -> some View {
        HStack(spacing: GooseSpacing.s12) {
            Button { dismiss() } label: {
                Image(systemName: "chevron.backward")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(theme.color(.contentPrimary))
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
                    .background(theme.elevated, in: Circle())
                    .overlay(Circle().strokeBorder(theme.hairlineRim, lineWidth: 1))
            }
            .buttonStyle(GoosePressButtonStyle(scale: 0.94))
            .accessibilityLabel("Back")
            .accessibilityIdentifier("timeline.back")

            Text("36h Timeline")
                .font(.system(size: 20, weight: .bold))
                .tracking(-0.3)
                .foregroundStyle(theme.color(.contentPrimary))
                .lineLimit(1)
                .minimumScaleFactor(0.85)
                .accessibilityAddTraits(.isHeader)

            Spacer(minLength: 8)

            if model.liveStrapControlsAllowed, let live = model.strap?.live {
                TimelineStrapPill(live: live, isStrap: isStrap)
            } else {
                TimelineStrapPillBody(isLiveConnected: false, isStrap: isStrap)
            }
        }
    }

    private func openRrHour() {
        let selection = syncCursor.cursorEpochMs.flatMap { ms -> Int64? in
            let instant = Date(timeIntervalSince1970: Double(ms) / 1_000)
            guard let timeline = result?.timeline, ms / 1_000 <= timeline.domain.anchorEpochSec else { return nil }
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = timeline.timeZone
            return calendar.dateInterval(of: .hour, for: instant).map { Int64($0.start.timeIntervalSince1970) }
        }
        if let onOpenRrHour { onOpenRrHour(selection) }
        else { navigator?.open(.instrument(.rrIntervals)) }
    }

    private func openCutoffDrawer() {
        guard let timeline = result?.timeline, let currentCutoff = activeCutoff else { return }
        if let navigator {
            navigator.timelineCutoff = (timeline, currentCutoff)
            navigator.modal = .timelineCutoff
        } else {
            cutoffDrawerOpen = true
        }
    }

    private func resetCutoff() {
        preview?.reset()
        navigator?.timelineCutoff?.cutoff.reset()
    }

    private func rebuild(_ bundle: GooseSnapshotBundle, for key: TimelineReadKey) async {
        let request = TimelineQuery(day: bundle.today, inputs: bundle.inputs.today,
                                    selectedEpochSec: syncCursor.cursorEpochMs.map { $0 / 1_000 })
        let projection = try? await GooseAppState.timeline(request)
        guard !Task.isCancelled, key == readKey else { return }
        let present = key.present
        let next = await Task.detached { GooseTimelineModel.build(bundle, isPresent: present) }.value
        let updated = TimelineResult(timeline: next, caffeine: projection?.caffeine)
        guard loaded.publish(updated, for: key, current: readKey) else { return }
        let fresh = updated.cutoff

        if selection != key.selection {
            syncCursor.cursorEpochMs = selection == nil ? initialSelectedEpochSec.map { $0 * 1_000 } : nil
            selection = key.selection
            preview = nil
        }
        if preview?.baselineEpochSec != fresh.baselineEpochSec || preview?.range != fresh.range { preview = nil }
        navigator?.timelineCutoff = (next, preview ?? fresh)
        let domainMs = next.domain.domainMs
        if let cursorMs = syncCursor.cursorEpochMs, !domainMs.contains(cursorMs) { syncCursor.cursorEpochMs = nil }
    }
}

// MARK: - Telemetry Header Band

struct TimelineTelemetryBand: View {
    let timeline: GooseTimelineModel
    let syncCursor: PlotSyncCursor
    let bundle: GooseSnapshotBundle?
    let isV4: Bool

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let activeEpoch = syncCursor.cursorEpochMs.map { $0 / 1_000 } ?? timeline.domain.anchorEpochSec
        let clockText = GooseFormat.clock24(activeEpoch, timeline.timeZone)
        let dateText = TodayShortDateStepper.shortDayLabel(
            dayIso: bundle?.inputs.trends.endDayIso ?? "",
            fallbackEpochSec: activeEpoch,
            timeZone: timeline.timeZone
        )
        let anchor = timeline.domain.anchorEpochSec
        let measuredThrough = min(anchor, bundle?.spacetime?.measuredThroughEpochSec ?? anchor)
        let measuredHr = Self.nearestHr(in: timeline.heart, at: activeEpoch, anchor: measuredThrough)
        let hrBpm = measuredHr
        let laneMg = timeline.lane.flatMap {
            $0.compoundId.lowercased().contains("caffeine") ? $0.level(at: activeEpoch, domain: timeline.domain) : nil
        }
        let cafMg: Double? = syncCursor.cursorEpochMs == nil
            ? (bundle?.today.caffeine.activeNowMg ?? laneMg)
            : laneMg

        HStack(alignment: .top, spacing: GooseSpacing.s12) {
            VStack(alignment: .leading, spacing: 3) {
                let tzAbbr = timeline.timeZone.abbreviation(for: Date(timeIntervalSince1970: Double(timeline.domain.anchorEpochSec))) ?? ""
                Text(tzAbbr.isEmpty ? dateText : "\(dateText) · \(tzAbbr)")
                    .font(.system(size: 11.5, weight: .medium, design: .monospaced))
                    .foregroundStyle(theme.color(.contentSecondary))
                    .lineLimit(1)
                GooseDotMatrixNumeralView(clockText, role: .heroTime, colorRole: .contentPrimary,
                                          semanticText: "Time \(clockText)", identifier: "timeline.heroClock")
            }
            Spacer(minLength: 8)
            VStack(alignment: .trailing, spacing: 4) {
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(hrBpm.map { "\(Int($0.rounded()))" } ?? GooseFormat.missing)
                        .font(.system(size: 19, weight: .bold))
                        .foregroundStyle(theme.color(.contentPrimary))
                        .monospacedDigit()
                    Text("bpm")
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(theme.color(.contentPrimary, opacity: 0.9))
                    if measuredHr == nil {
                        Text("Ref")
                            .font(.system(size: 11, weight: .medium, design: .monospaced))
                            .foregroundStyle(theme.color(.contentSecondary))
                    }
                }
                if let cafMg, cafMg.isFinite, cafMg > 0 {
                    Text("\(String(format: "%.1f", cafMg)) mg @ \(clockText)")
                        .font(.system(size: 12, weight: .semibold, design: .monospaced))
                        .foregroundStyle(theme.color(.signalAmber))
                        .monospacedDigit()
                }
            }
        }
        .padding(.top, 2)
    }

    static func nearestHr(in heart: GooseTimelineHeart, at epochSec: Int64, anchor: Int64) -> Double? {
        guard epochSec <= anchor else { return nil }
        // CoreRead.heartRateChecked returns epoch-aligned five-minute means. The first
        // timestamp may be clipped to the window start, but the bucket still ends on time.
        let bucketStart = epochSec / 300 * 300
        guard let sample = heart.runs.joined().last(where: { $0.epochSec <= epochSec }),
              sample.epochSec >= bucketStart else { return nil }
        return sample.bpm
    }
}

// MARK: - 3-Lane Synchronized Stacked Canvas (`HR`, `Sleep Stages`, `Caffeine`)

struct TimelineHeroInstrumentWell: View {
    let timeline: GooseTimelineModel
    let cutoff: GooseBedtimeCutoff
    let syncCursor: PlotSyncCursor
    var bundle: GooseSnapshotBundle? = nil
    var isOpenNight: Bool = true

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let bedTag = "Bed " + GooseFormat.clock24(timeline.plannedBedtimeEpochSec, timeline.timeZone)
        let nowClock = GooseFormat.clock24(timeline.domain.anchorEpochSec, timeline.timeZone)
        let gapSeconds = max(Int64(0), timeline.domain.range.upperBound - timeline.domain.anchorEpochSec)
        let gapMinutes = Int(gapSeconds / 60)
        let gapStart = nowClock
        let gapEnd = GooseFormat.clock24(timeline.domain.range.upperBound, timeline.timeZone)

        GooseSurface(tier: .instrument, wash: .hero(.signalAmber), cornerMark: false, washTone: .caffeine) {
            VStack(alignment: .leading, spacing: 10) {
                TimelineStackedThreeLaneCanvas(
                    timeline: timeline,
                    cutoff: cutoff,
                    bedTag: bedTag,
                    nowClock: nowClock,
                    sleepStages: timeline.stages.filter { $0.row != nil },
                    gapMinutes: gapMinutes,
                    laneTint: timeline.lane.map { GooseCompoundTints.tint($0.compoundId, slots: bundle?.compoundSlots ?? [:]) }
                        ?? GooseCompoundTints.unplaced,
                    syncCursor: syncCursor
                )
                .frame(height: 318)
                .background(theme.recessCanvas, in: RoundedRectangle(cornerRadius: GooseRadius.coreField, style: .continuous))
                .clipShape(RoundedRectangle(cornerRadius: GooseRadius.coreField, style: .continuous))
                .accessibilityIdentifier("timeline.phosphor")

                if gapMinutes > 0 {
                    let tzAbbr = timeline.timeZone.abbreviation(for: Date(timeIntervalSince1970: Double(timeline.domain.anchorEpochSec))) ?? ""
                    TimelineHatchedGapBanner(
                        leftText: tzAbbr.isEmpty ? "////  \(gapStart)–\(gapEnd)" : "////  \(gapStart)–\(gapEnd) \(tzAbbr)",
                        rightText: "projected"
                    )
                }
            }
            .padding(12)
        }
    }
}

private struct TimelineStackedThreeLaneCanvas: View {
    let timeline: GooseTimelineModel
    let cutoff: GooseBedtimeCutoff
    let bedTag: String
    let nowClock: String
    let sleepStages: [GooseTimelineStage]
    let gapMinutes: Int
    /// The drawn compound's own colour, from its place.
    let laneTint: GooseSeriesTint
    let syncCursor: PlotSyncCursor

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        GeometryReader { geo in
        Canvas { ctx, size in
            let plot = GooseTimelineDomain.plotRect(width: size.width, projected: gapMinutes > 0)
            let padL = plot.minX, plotMaxX = plot.maxX, plotW = plot.width
            let padT: CGFloat = 30, padB: CGFloat = 20
            let domainStart = Double(timeline.domain.range.lowerBound)
            let domainSpan = Double(GooseTimelineDomain.spanSeconds)
            func xFor(epochSec: Int64) -> CGFloat {
                min(plot.maxX, max(plot.minX, timeline.domain.x(epochSec, in: plot)))
            }
            let nowX = xFor(epochSec: timeline.domain.anchorEpochSec)
            let bedX = xFor(epochSec: timeline.plannedBedtimeEpochSec)

            // Lane vertical bounds
            let hrTop = padT, hrH: CGFloat = 86
            let stageTop = hrTop + hrH + 18, stageH: CGFloat = 68
            let cafTop = stageTop + stageH + 16, cafH: CGFloat = 72
            let bottomY = size.height - padB

            // Background grid
            ctx.fill(Path(CGRect(origin: .zero, size: size)), with: .color(theme.recessCanvas))
            for y in [hrTop, hrTop + hrH * 0.5, hrTop + hrH] {
                var rule = Path()
                rule.move(to: CGPoint(x: padL, y: y))
                rule.addLine(to: CGPoint(x: plotMaxX, y: y))
                ctx.stroke(rule, with: .color(Color.white.opacity(0.055)), lineWidth: 0.7)
            }

            // Lane 1 header + real HR runs (broken cleanly across dropouts)
            ctx.draw(ctx.resolve(Text("Heart rate · bpm").font(.system(size: 10.5, weight: .semibold)).foregroundStyle(theme.inkPrimary)),
                     at: CGPoint(x: padL, y: hrTop - 10), anchor: .leading)
            let allHr = timeline.heart.runs.joined()
            if allHr.count >= 2 {
                let lo = min(48.0, allHr.map(\.bpm).min() ?? 48.0)
                let hi = max(148.0, allHr.map(\.bpm).max() ?? 148.0)
                let hrRightTicks: [(CGFloat, String)] = [(0.14, "\(Int(hi.rounded()))"), (0.50, "\(Int(((lo + hi) / 2).rounded()))"), (0.86, "\(Int(lo.rounded()))")]
                for (frac, lbl) in hrRightTicks {
                    ctx.draw(ctx.resolve(Text(lbl).font(.system(size: 8.5, design: .monospaced)).foregroundStyle(theme.inkTertiary)),
                             at: CGPoint(x: size.width - 8, y: hrTop + hrH * frac), anchor: .trailing)
                }
                for gap in timeline.heart.gaps {
                    let gx1 = xFor(epochSec: gap.start)
                    let gx2 = xFor(epochSec: gap.end)
                    if gx2 > gx1 {
                        let gapRect = CGRect(x: gx1, y: hrTop, width: max(2, gx2 - gx1), height: hrH)
                        GooseCore21CanvasHelpers.fillHatchRect(
                            gapRect, in: &ctx,
                            stroke: theme.core21Color(.caffeineAmber, opacity: 0.35),
                            background: theme.core21Color(.caffeineAmber, opacity: 0.06),
                            step: 5.5
                        )
                    }
                }
                for run in timeline.heart.runs where !run.isEmpty {
                    var hrPath = Path()
                    for (i, sample) in run.enumerated() {
                        let fy = min(1, max(0, (sample.bpm - lo) / max(1, hi - lo)))
                        let pt = CGPoint(x: xFor(epochSec: sample.epochSec), y: hrTop + hrH - CGFloat(fy) * (hrH - 6) - 3)
                        if i == 0 { hrPath.move(to: pt) } else { hrPath.addLine(to: pt) }
                    }
                    if run.count >= 2 {
                        GooseCore21CanvasHelpers.strokePhosphor(hrPath, in: &ctx, color: theme.inkPrimary.opacity(0.92),
                                                                coreWidth: 1.5, haloWidth: 2.4, haloBlur: 2.0, tightBlur: 0.6,
                                                                pureOled: theme.pureOled)
                    }
                }
            } else {
                ctx.draw(ctx.resolve(Text("No heart rate samples").font(.system(size: 10, design: .monospaced)).foregroundStyle(theme.inkTertiary)),
                         at: CGPoint(x: padL + plotW * 0.5, y: hrTop + hrH * 0.5), anchor: .center)
            }

            // Lane 2: real sleep stages
            ctx.draw(ctx.resolve(Text("Sleep stages").font(.system(size: 10.5, weight: .semibold)).foregroundStyle(theme.core21Color(.sleepPeriwinkle))),
                     at: CGPoint(x: padL, y: stageTop - 9), anchor: .leading)
            let stageLabels: [(Int, String, Core21Color)] = [
                (0, "Awake", .caffeineAmber), (1, "REM", .oxygenBpc), (2, "Light", .sleepPeriwinkle), (3, "Deep", .melatoninLavender)
            ]
            let rowH = (stageH - 10) / 4
            for (row, name, col) in stageLabels {
                let y = stageTop + CGFloat(row) * rowH + rowH * 0.5
                ctx.draw(ctx.resolve(Text(name).font(.system(size: 8.5, weight: .medium)).foregroundStyle(theme.core21Color(col))),
                         at: CGPoint(x: padL - 6, y: y), anchor: .trailing)
            }
            if !sleepStages.isEmpty {
                for span in sleepStages {
                    let rowInfo: (Int, Core21Color)? = switch span.stage {
                    case .awake: (0, .caffeineAmber)
                    case .rem: (1, .oxygenBpc)
                    case .light: (2, .sleepPeriwinkle)
                    case .deep: (3, .melatoninLavender)
                    case .unknown: nil
                    }
                    guard let (row, col) = rowInfo else { continue }
                    let sx = xFor(epochSec: span.startEpochSec)
                    let ex = xFor(epochSec: span.endEpochSec)
                    guard ex > sx else { continue }
                    let bw = max(1.5, ex - sx)
                    let rect = CGRect(x: sx, y: stageTop + CGFloat(row) * rowH + 1.5, width: bw, height: max(4, rowH - 3))
                    ctx.fill(Path(roundedRect: rect, cornerRadius: 2), with: .color(theme.core21Color(col, opacity: 0.90)))
                    let rib = CGRect(x: sx, y: stageTop + stageH - 6, width: bw, height: 5)
                    ctx.fill(Path(rib), with: .color(theme.core21Color(col, opacity: 0.85)))
                }
            } else {
                ctx.draw(ctx.resolve(Text("No sleep stages scored").font(.system(size: 10, design: .monospaced)).foregroundStyle(theme.inkTertiary)),
                         at: CGPoint(x: padL + plotW * 0.5, y: stageTop + stageH * 0.5), anchor: .center)
            }

            // Lane 3: real PK curve from timeline.lane
            let laneLabel = timeline.lane.map { "\(GooseAppModel.compoundShortName($0.compoundId)) · \($0.unitLabel)" } ?? "PK Curve"
            ctx.draw(ctx.resolve(Text(laneLabel).font(.system(size: 10.5, weight: .semibold)).foregroundStyle(theme.color(laneTint))),
                     at: CGPoint(x: padL, y: cafTop - 9), anchor: .leading)
            var lastCafPt: CGPoint?
            if let lane = timeline.lane, !lane.samples.isEmpty {
                let sampleCount = 60
                let samples: [(Int64, Double)] = (0...sampleCount).compactMap { i in
                    let sec = Int64(domainStart + domainSpan * Double(i) / Double(sampleCount))
                    let level = lane.level(at: sec, domain: timeline.domain)
                    guard level.isFinite else { return nil }
                    return (sec, level)
                }
                let maxLevel = max(samples.map(\.1).max() ?? 0, 1e-6)
                let pts = samples.map { sec, level in
                    CGPoint(x: xFor(epochSec: sec), y: cafTop + cafH - CGFloat(min(1, max(0, level / maxLevel))) * (cafH - 8) - 4)
                }
                if pts.count >= 2 {
                    var cafPath = Path()
                    for (i, pt) in pts.enumerated() {
                        if i == 0 { cafPath.move(to: pt) } else { cafPath.addLine(to: pt) }
                    }
                    ctx.fill(GooseCore21CanvasHelpers.areaPath(pts, baselineY: cafTop + cafH),
                             with: .linearGradient(Gradient(colors: [theme.color(laneTint, opacity: 0.22), .clear]),
                                                   startPoint: CGPoint(x: 0, y: cafTop), endPoint: CGPoint(x: 0, y: cafTop + cafH)))
                    GooseCore21CanvasHelpers.strokePhosphor(cafPath, in: &ctx, color: theme.color(laneTint),
                                                            coreWidth: 1.9, haloWidth: 3.4, haloBlur: 3.6, tightBlur: 1.1,
                                                            pureOled: theme.pureOled)
                    let anchorLvl = lane.level(at: timeline.domain.anchorEpochSec, domain: timeline.domain)
                    if anchorLvl.isFinite {
                        lastCafPt = CGPoint(x: nowX, y: cafTop + cafH - CGFloat(min(1, max(0, anchorLvl / maxLevel))) * (cafH - 8) - 4)
                    }
                } else {
                    ctx.draw(ctx.resolve(Text("No curve samples").font(.system(size: 10, design: .monospaced)).foregroundStyle(theme.inkTertiary)),
                             at: CGPoint(x: padL + plotW * 0.5, y: cafTop + cafH * 0.5), anchor: .center)
                }
            } else {
                ctx.draw(ctx.resolve(Text("No compound on board").font(.system(size: 10, design: .monospaced)).foregroundStyle(theme.inkTertiary)),
                         at: CGPoint(x: padL + plotW * 0.5, y: cafTop + cafH * 0.5), anchor: .center)
            }

            // Softly tint the projected future window after NOW (never hatch as unmeasured off-wrist gap)
            if gapMinutes > 0 {
                let projRect = CGRect(x: nowX, y: hrTop, width: max(12, plotMaxX - nowX), height: bottomY - hrTop)
                ctx.fill(Path(projRect), with: .color(Color.white.opacity(0.025)))
            }

            // The preview can move. The bedtime marker stays at the planner instant.
            let bedPillX = min(size.width - 34, max(34, bedX))
            let nowPillX = abs(bedPillX - nowX) < 66
                ? (bedPillX + 99 > size.width || bedPillX >= nowX ? bedPillX - 66 : bedPillX + 66)
                : nowX
            if timeline.domain.range.contains(timeline.plannedBedtimeEpochSec) {
                var bedLine = Path()
                bedLine.move(to: CGPoint(x: bedPillX, y: 17))
                bedLine.addLine(to: CGPoint(x: bedX, y: hrTop - 4))
                bedLine.addLine(to: CGPoint(x: bedX, y: bottomY))
                ctx.stroke(bedLine, with: .color(theme.core21Color(.sleepPeriwinkle, opacity: 0.85)),
                           style: StrokeStyle(lineWidth: 1.1, dash: [4, 4]))
                GooseCore21CanvasHelpers.drawPillTag(
                    bedTag, at: CGPoint(x: bedPillX, y: 10), in: &ctx,
                    textColor: theme.inkPrimary, background: theme.elevated,
                    border: theme.core21Color(.sleepPeriwinkle, opacity: 0.65),
                    fontSize: 8.2, height: 15
                )
            }
            if cutoff.isAdjusted {
                let previewX = xFor(epochSec: cutoff.epochSec)
                var preview = Path()
                preview.move(to: CGPoint(x: previewX, y: cafTop))
                preview.addLine(to: CGPoint(x: previewX, y: bottomY))
                ctx.stroke(preview, with: .color(theme.color(.signalAmber)), lineWidth: 1)
            }

            // Crimson NOW playhead shaft + top pill
            GooseCore21CanvasHelpers.drawPlayheadShaft(
                x: nowX, topY: hrTop - 4, bottomY: bottomY, in: &ctx,
                color: theme.core21Color(.needleCrimson), lineWidth: 1.4, showsCap: false, pureOled: theme.pureOled
            )
            GooseCore21CanvasHelpers.drawPillTag(
                "\(timeline.anchorWord) \(nowClock)", at: CGPoint(x: min(size.width - 33, max(33, nowPillX)), y: 10), in: &ctx,
                textColor: theme.inkPrimary, background: theme.core21Color(.needleCrimson, opacity: 0.25),
                border: theme.core21Color(.needleCrimson, opacity: 0.85),
                fontSize: 8.0, height: 15
            )
            if let cursorMs = syncCursor.cursorEpochMs {
                let cursorX = xFor(epochSec: cursorMs / 1_000)
                GooseCore21CanvasHelpers.drawPlayheadShaft(
                    x: cursorX, topY: hrTop - 4, bottomY: bottomY, in: &ctx,
                    color: theme.inkPrimary.opacity(0.85), lineWidth: 1.2, showsCap: true, pureOled: theme.pureOled
                )
            }
            if let lastCafPt {
                GooseCore21CanvasHelpers.drawNode(
                    at: lastCafPt, in: &ctx,
                    ringColor: theme.color(laneTint), coreColor: theme.core21Color(.needleCrimson),
                    radius: 4.0, strokeWidth: 1.8, glow: true, pureOled: theme.pureOled
                )
            }

            // Shared bottom x-axis labels computed from actual domain
            for i in 0...4 {
                let frac = Double(i) / 4.0
                let sec = Int64(domainStart + domainSpan * frac)
                let lbl = GooseFormat.clock24(sec, timeline.timeZone)
                let x = min(max(padL + CGFloat(frac) * plotW, padL + 16), size.width - 18)
                ctx.draw(ctx.resolve(Text(lbl).font(.system(size: 8.5, weight: .regular, design: .monospaced)).foregroundStyle(theme.inkTertiary)),
                         at: CGPoint(x: x, y: size.height - 9), anchor: .center)
            }
        }
        .contentShape(Rectangle())
        .gooseScrub(isEnabled: true, onChanged: { location in
            let plot = GooseTimelineDomain.plotRect(width: geo.size.width, projected: gapMinutes > 0)
            let fraction = (location.x - plot.minX) / plot.width
            syncCursor.cursorEpochMs = timeline.domain.epochSec(atFraction: Double(fraction)) * 1_000
        }, onEnded: { cancelled in
            if cancelled { syncCursor.cursorEpochMs = nil }
        })
        }
    }
}

private struct TimelineStrapPill: View {
    @ObservedObject var live: LiveState
    let isStrap: Bool

    var body: some View {
        TimelineStrapPillBody(isLiveConnected: live.connected, isStrap: isStrap)
    }
}

private struct TimelineStrapPillBody: View {
    let isLiveConnected: Bool
    let isStrap: Bool
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let pillRole: GooseColorRole = isLiveConnected ? .signalRecoveryHigh : (isStrap ? .signalAmber : .contentSecondary)
        let pillLabel = isLiveConnected ? "Strap" : (isStrap ? "Strap · Offline" : "Sample")
        HStack(spacing: 6) {
            if isLiveConnected {
                Circle()
                    .fill(theme.color(.signalRecoveryHigh))
                    .frame(width: 7, height: 7)
            } else {
                Circle()
                    .strokeBorder(theme.color(pillRole), lineWidth: 1.5)
                    .frame(width: 7, height: 7)
            }
            Text(pillLabel)
                .font(.system(size: 11, weight: .semibold, design: .monospaced))
                .foregroundStyle(theme.color(pillRole))
                .lineLimit(1)
                .fixedSize(horizontal: true, vertical: false)
        }
        .padding(.horizontal, 10)
        .frame(minHeight: 32)
        .fixedSize(horizontal: true, vertical: false)
        .layoutPriority(1)
        .background(
            theme.color(isLiveConnected ? .signalRecoveryHigh : (isStrap ? .signalAmber : .coreRecess),
                        opacity: isLiveConnected ? 0.12 : (isStrap ? 0.08 : 1.0)),
            in: Capsule()
        )
        .overlay(
            Capsule().strokeBorder(
                theme.color(isLiveConnected ? .signalRecoveryHigh : (isStrap ? .signalAmber : .coreRimOrb),
                            opacity: isLiveConnected ? 0.35 : (isStrap ? 0.36 : 1.0)),
                lineWidth: 1
            )
        )
    }
}

private struct GooseTimelineKey: View {
    let timeline: GooseTimelineModel
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        GooseFlowLayout {
            if timeline.stages.contains(where: { $0.stage != .unknown }) {
                key(.stageAwake, GooseGlossary.stageAwake)
                key(.stageRem, GooseGlossary.stageRem)
                key(.stageLight, GooseGlossary.stageLight)
                key(.stageDeep, GooseGlossary.stageDeep)
            }
            if timeline.heart.nadir != nil { key(.signalAmber, "Lowest while asleep") }
            if !timeline.heart.gaps.isEmpty { key(.chartGapOffWrist, "Not recorded") }
            if timeline.lane != nil {
                key(.contentSecondary, "Solid: logged and past")
                key(.contentTertiary, "Dashed: modelled ahead")
            }
            key(.lineBedtime, "Planned bedtime")
            key(.signalAmber, GooseBedtimeCutoff.name)
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("timeline.key")
    }

    private func key(_ role: GooseColorRole, _ text: String) -> some View {
        HStack(spacing: 4) {
            Circle().fill(theme.color(role)).frame(width: 6, height: 6)
            Text(text).font(.system(size: 10, design: .monospaced)).foregroundStyle(theme.inkSecondary)
        }
    }
}

private struct TimelineHatchedGapBanner: View {
    let leftText: String
    let rightText: String
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) {
                Text(leftText)
                    .font(.system(size: 11, weight: .semibold, design: .monospaced))
                    .foregroundStyle(theme.color(.signalAmber))
                    .fixedSize(horizontal: true, vertical: false)
                Spacer(minLength: 4)
                Text(rightText)
                    .font(.system(size: 10.5, weight: .medium, design: .monospaced))
                    .foregroundStyle(theme.color(.signalAmber, opacity: 0.90))
                    .fixedSize(horizontal: true, vertical: false)
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(leftText)
                    .font(.system(size: 11, weight: .semibold, design: .monospaced))
                    .foregroundStyle(theme.color(.signalAmber))
                    .fixedSize(horizontal: false, vertical: true)
                Text(rightText)
                    .font(.system(size: 10, weight: .medium, design: .monospaced))
                    .foregroundStyle(theme.color(.signalAmber, opacity: 0.90))
                    .fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .frame(maxWidth: .infinity, minHeight: 34)
        .background(
            ZStack {
                theme.core21Color(.caffeineAmber, opacity: 0.08)
                Canvas { ctx, size in
                    GooseCore21CanvasHelpers.fillHatchRect(
                        CGRect(origin: .zero, size: size), in: &ctx,
                        stroke: theme.core21Color(.caffeineAmber, opacity: 0.14),
                        background: .clear, step: 7
                    )
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .strokeBorder(theme.core21Color(.caffeineAmber, opacity: 0.35), lineWidth: 1)
        )
    }
}

// MARK: - Lower Bento Cards, Cutoff Row & Evidence Card

private struct TimelineAtCutoffBento: View {
    let timeline: GooseTimelineModel
    let cutoff: GooseBedtimeCutoff
    let reading: GooseTimelineModel.CutoffReading?
    let bedtimeCaffeineMg: Double?
    /// The doses of the compound shown that its level is made without.
    var leftOut: DosesLeftOut? = nil
    var isOpenNight: Bool = true
    let onOpenDrawer: () -> Void
    let onReset: () -> Void

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let epoch = cutoff.isAdjusted ? cutoff.epochSec : timeline.plannedBedtimeEpochSec
        let clockStr = GooseFormat.clock24(epoch, timeline.timeZone)
        let level = isOpenNight ? nil : (cutoff.isAdjusted ? reading?.level : bedtimeCaffeineMg)
        let focalNumber = level.map { GooseFormat.level($0) } ?? GooseFormat.missing
        let focalUnit = reading?.unitLabel ?? "mg"
        let captionText = cutoff.isAdjusted
            ? GooseTimelineReadout.caption(reading, cutoff: cutoff, timeZone: timeline.timeZone)
            : (level == nil ? "Caffeine unknown" : "Caffeine est.")

        Button(action: onOpenDrawer) {
            GooseSurface(tier: .slab, wash: .active(.signalAmber), cornerMark: false, washTone: .caffeine) {
                VStack(alignment: .leading, spacing: 8) {
                    Text(cutoff.isAdjusted ? "Preview \(clockStr)" : "Bedtime \(clockStr)")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(theme.color(.signalAmber))
                        .lineLimit(1)
                    HStack(alignment: .bottom, spacing: 5) {
                        GooseDotMatrixNumeralView(focalNumber, role: .heroTile,
                                                  colorRole: .contentPrimary,
                                                  semanticText: "\(focalNumber) \(focalUnit)")
                        Text(focalUnit)
                            .font(.system(size: 12, weight: .medium, design: .monospaced))
                            .foregroundStyle(theme.color(.contentSecondary))
                            .padding(.bottom, 4)
                    }
                    Text(captionText)
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundStyle(theme.color(.contentSecondary))
                        .lineLimit(1)
                    if let leftOut {
                        Text(leftOut.text)
                            .font(.system(size: 11, design: .monospaced))
                            .foregroundStyle(theme.color(.contentSecondary))
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                .padding(14)
                .frame(maxWidth: .infinity, minHeight: 114, alignment: .topLeading)
            }
        }
        .buttonStyle(GoosePressButtonStyle(scale: 0.985))
        .accessibilityIdentifier("timeline.readout")
    }
}

private struct TimelinePeakHrBento: View {
    let peakHr: Double?
    let isRef: Bool
    let onOpenRrIntervals: (() -> Void)?

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        Button { onOpenRrIntervals?() } label: {
            GooseSurface(tier: .slab, wash: .active(.signalOxygen), cornerMark: false, washTone: .oxygenBpc) {
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 4) {
                        Text("Peak HR")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(theme.color(.contentPrimary))
                        if isRef {
                            Text("Ref")
                                .font(.system(size: 10.5, weight: .medium, design: .monospaced))
                                .foregroundStyle(theme.color(.contentSecondary))
                        }
                    }
                    HStack(alignment: .bottom, spacing: 5) {
                        let numText = peakHr.map { "\(Int($0.rounded()))" } ?? GooseFormat.missing
                        GooseDotMatrixNumeralView(numText, role: .heroTile, colorRole: .contentPrimary,
                                                  semanticText: "\(numText) bpm")
                        Text("bpm")
                            .font(.system(size: 12, weight: .medium, design: .monospaced))
                            .foregroundStyle(theme.color(.contentSecondary))
                            .padding(.bottom, 4)
                    }
                    HStack(spacing: 3) {
                        Text("R-R Intervals")
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(theme.color(.signalOxygen))
                        Image(systemName: "chevron.forward")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(theme.color(.signalOxygen))
                    }
                }
                .padding(14)
                .frame(maxWidth: .infinity, minHeight: 114, alignment: .topLeading)
            }
        }
        .buttonStyle(GoosePressButtonStyle(scale: 0.985))
        .disabled(onOpenRrIntervals == nil)
        .accessibilityIdentifier("timeline.peakHr")
    }
}

private struct TimelineCutoffHandle: View {
    let cutoff: GooseBedtimeCutoff
    let timeZone: TimeZone
    let onOpen: () -> Void

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        Button(action: onOpen) {
            GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                HStack(spacing: 8) {
                    Text("Bedtime Cutoff")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(theme.color(.contentPrimary))
                    Text(GooseFormat.clock24(cutoff.epochSec, timeZone))
                        .font(.system(size: 13.5, weight: .semibold, design: .monospaced))
                        .foregroundStyle(theme.color(.signalSleep))
                        .monospacedDigit()
                    Spacer(minLength: 8)
                    Text("Modelled")
                        .font(.system(size: 12))
                        .foregroundStyle(theme.color(.contentSecondary))
                    Image(systemName: "chevron.up")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(theme.color(.contentTertiary))
                }
                .padding(.horizontal, 16)
                .frame(maxWidth: .infinity, minHeight: 50)
            }
        }
        .buttonStyle(GoosePressButtonStyle(scale: 0.985))
        .accessibilityIdentifier("timeline.cutoffDrawer.open")
    }
}

private struct TimelineEvidenceCard: View {
    let isStrap: Bool
    let minHr: Double?
    let peakHr: Double?
    var measuredDays: Int = 0
    var windowDays: Int = 0
    let onOpenTrends: (() -> Void)?

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let rangeText: String = {
            guard let lo = minHr, lo.isFinite, let hi = peakHr, hi.isFinite else { return GooseFormat.missing }
            return "\(Int(lo.rounded()))–\(Int(hi.rounded())) bpm"
        }()
        let daysText = windowDays > 0 ? "\(measuredDays)/\(windowDays)d" : GooseFormat.missing
        GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    Text("Evidence")
                        .font(.system(size: 15, weight: .bold))
                        .foregroundStyle(theme.color(.contentPrimary))
                    Spacer()
                    Text("source · window")
                        .font(.system(size: 11.5, design: .monospaced))
                        .foregroundStyle(theme.color(.contentSecondary))
                }
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Heart rate & HRV history")
                            .font(.system(size: 13.5, weight: .semibold))
                            .foregroundStyle(theme.color(.contentPrimary))
                        Text("\(isStrap ? "Strap" : "Sample") · \(rangeText) · \(daysText)")
                            .font(.system(size: 11.5, design: .monospaced))
                            .foregroundStyle(theme.color(.contentSecondary))
                    }
                    Spacer()
                    Image(systemName: "chevron.forward")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(theme.color(.contentTertiary))
                }
                Divider().overlay(theme.hairlineRim)
                Button { onOpenTrends?() } label: {
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Open Trends window")
                                .font(.system(size: 13.5, weight: .semibold))
                                .foregroundStyle(theme.color(.contentPrimary))
                            Text("90d synchronized lanes")
                                .font(.system(size: 11.5, design: .monospaced))
                                .foregroundStyle(theme.color(.contentSecondary))
                        }
                        Spacer()
                        HStack(spacing: 3) {
                            Text("Trends")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(theme.color(.signalOxygen))
                            Image(systemName: "chevron.forward")
                                .font(.system(size: 10, weight: .semibold))
                                .foregroundStyle(theme.color(.signalOxygen))
                        }
                    }
                }
                .buttonStyle(.plain)
                .disabled(onOpenTrends == nil)
            }
            .padding(16)
        }
        .accessibilityIdentifier("timeline.evidence")
    }
}

struct GooseTimelineCutoffDrawerSheet: View {
    let timeline: GooseTimelineModel
    @Binding var cutoff: GooseBedtimeCutoff
    var isOpenNight: Bool = false

    @Environment(\.dismiss) private var dismiss
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let reading = isOpenNight ? nil : timeline.reading(at: cutoff)
        let clockText = GooseFormat.clock24(cutoff.epochSec, timeline.timeZone)
        let zone = timeline.timeZone
        let cutoffMgText = reading == nil ? "\(GooseFormat.missing) mg" : "≈ \(GooseTimelineReadout.focal(reading))"
        let cutoffCaption = isOpenNight
            ? "Unscored @ cutoff · open night"
            : GooseTimelineReadout.caption(reading, cutoff: cutoff, timeZone: zone)

        GoosePeekingSheetDeck(
            eyebrow: "TIMELINE CUTOFF",
            titlePrimary: "Level",
            titleSecondary: "preview",
            washTone: .sleep,
            rimAccent: .sleep,
            onDismiss: { dismiss() },
            body: {
                VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                    GooseSurface(tier: .instrument, wash: .hero(.signalSleep), cornerMark: false,
                                 washTone: .sleep, rimAccent: .sleep) {
                        HStack(alignment: .center, spacing: GooseSpacing.s12) {
                            VStack(alignment: .leading, spacing: 4) {
                                let tzAbbr = zone.abbreviation() ?? ""
                                Text(tzAbbr.isEmpty ? "CUTOFF TIME" : "CUTOFF TIME · \(tzAbbr)")
                                    .font(.system(size: 10, weight: .semibold, design: .monospaced))
                                    .tracking(0.9)
                                    .foregroundStyle(theme.core21Color(.sleepPeriwinkle))
                                GooseDotMatrixNumeralView(
                                    clockText,
                                    role: .heroBedtime,
                                    colorRole: .contentPrimary,
                                    semanticText: "\(GooseBedtimeCutoff.name) \(clockText)",
                                    identifier: "timeline.cutoffDrawer.clock"
                                )
                            }
                            Spacer(minLength: 6)
                            VStack(alignment: .trailing, spacing: 3) {
                                Text("AT CUTOFF")
                                    .font(.system(size: 9.5, weight: .semibold, design: .monospaced))
                                    .tracking(0.85)
                                    .foregroundStyle(theme.inkTertiary)
                                Text(cutoffMgText)
                                    .font(.system(size: 15, weight: .bold, design: .monospaced))
                                    .foregroundStyle(theme.core21Color(reading == nil ? .caffeineAmber : .inkPrimary))
                                    .monospacedDigit()
                                Text(isOpenNight ? "Unscored" : "Est.")
                                    .font(.system(size: 10.5, design: .monospaced))
                                    .foregroundStyle(theme.inkTertiary)
                            }
                        }
                        .padding(GooseSpacing.s16)
                    }

                    GooseSurface(tier: .graphCanvas, wash: .none, cornerMark: false, cornerRadius: GooseRadius.coreField) {
                        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                            Text(cutoffCaption)
                                .font(.system(size: 11, design: .monospaced))
                                .foregroundStyle(theme.inkSecondary)
                                .fixedSize(horizontal: false, vertical: true)
                            TimelineCutoffCaliper(cutoff: $cutoff, timeZone: zone)
                        }
                        .padding(GooseSpacing.s12)
                    }

                    if isOpenNight {
                        TimelineHatchedGapBanner(
                            leftText: "////  Open night · unscored",
                            rightText: "No bedtime estimate"
                        )
                    }
                }
            },
            footer: {
                GoosePill(model: PillSpec(kind: .glass, actions: [
                    CoreAction("timeline.cutoffDrawer.reset", "Reset", enabled: cutoff.showsReset)
                ])) { _ in cutoff.reset() }
            }
        )
        .background(GooseInstrumentOrientation())
        .presentationDetents([.height(420), .large])
        .presentationDragIndicator(.hidden)
        .presentationBackground(.clear)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("timeline.cutoffDrawer")
    }
}

/// Interactive bedtime cutoff caliper with wide, non-truncating flanking tick labels (`22:50`, `23:00`, `23:10`).
private struct TimelineCutoffCaliper: View {
    @Binding var cutoff: GooseBedtimeCutoff
    let timeZone: TimeZone

    @Environment(\.gooseTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    @State private var dragStartEpoch: Int64?

    var body: some View {
        let step = GooseBedtimeCutoff.snapSeconds
        let prevEpoch = max(cutoff.range.lowerBound, cutoff.epochSec - step * 2)
        let nextEpoch = min(cutoff.range.upperBound, cutoff.epochSec + step * 2)
        let showPrev = prevEpoch < cutoff.epochSec
        let showNext = nextEpoch > cutoff.epochSec
        let onePx = 1 / max(displayScale, 1)

        VStack(spacing: 8) {
            HStack(spacing: 8) {
                stepOrb(symbol: "minus", label: "Earlier 5 minutes", enabled: cutoff.epochSec > cutoff.range.lowerBound) {
                    cutoff.move(to: cutoff.epochSec - step)
                }

                ZStack {
                    Canvas { ctx, size in
                        let center = size.width / 2
                        let pitch: CGFloat = 10
                        let count = Int(ceil(center / pitch))
                        for i in -count...count {
                            let x = center + CGFloat(i) * pitch
                            let tickSec = cutoff.epochSec + Int64(i) * step
                            if tickSec < cutoff.range.lowerBound || tickSec > cutoff.range.upperBound { continue }
                            let major = i.isMultiple(of: 2)
                            let len: CGFloat = major ? 12 : 6
                            let col = theme.color(major ? .contentSecondary : .coreMark)
                            var top = Path(); top.move(to: CGPoint(x: x, y: 1)); top.addLine(to: CGPoint(x: x, y: len))
                            var bot = Path(); bot.move(to: CGPoint(x: x, y: size.height - 1)); bot.addLine(to: CGPoint(x: x, y: size.height - len))
                            ctx.stroke(top, with: .color(col), lineWidth: onePx)
                            ctx.stroke(bot, with: .color(col), lineWidth: onePx)
                        }
                        var topNeedle = Path()
                        topNeedle.move(to: CGPoint(x: center, y: 0))
                        topNeedle.addLine(to: CGPoint(x: center, y: 12))
                        ctx.stroke(topNeedle, with: .color(theme.core21Color(.sleepPeriwinkle)), lineWidth: 1.5)
                        var bottomNeedle = Path()
                        bottomNeedle.move(to: CGPoint(x: center, y: size.height - 12))
                        bottomNeedle.addLine(to: CGPoint(x: center, y: size.height))
                        ctx.stroke(bottomNeedle, with: .color(theme.core21Color(.sleepPeriwinkle)), lineWidth: 1.5)
                    }

                    HStack(spacing: 0) {
                        Text(showPrev ? GooseFormat.clock24(prevEpoch, timeZone) : "")
                            .font(.system(size: 13, weight: .medium, design: .monospaced))
                            .foregroundStyle(theme.inkTertiary)
                            .monospacedDigit()
                            .fixedSize(horizontal: true, vertical: false)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        Text(GooseFormat.clock24(cutoff.epochSec, timeZone))
                            .font(.system(size: 16, weight: .bold, design: .monospaced))
                            .foregroundStyle(theme.inkPrimary)
                            .monospacedDigit()
                            .fixedSize(horizontal: true, vertical: false)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3)
                            .background(theme.recessCanvas, in: Capsule())
                        Text(showNext ? GooseFormat.clock24(nextEpoch, timeZone) : "")
                            .font(.system(size: 13, weight: .medium, design: .monospaced))
                            .foregroundStyle(theme.inkTertiary)
                            .monospacedDigit()
                            .fixedSize(horizontal: true, vertical: false)
                            .frame(maxWidth: .infinity, alignment: .trailing)
                    }
                    .padding(.horizontal, 12)
                    .allowsHitTesting(false)
                }
                .frame(height: 54)
                .background(theme.recessCanvas, in: Capsule())
                .clipShape(Capsule())
                .overlay { Capsule().strokeBorder(theme.core21HairlineSoft, lineWidth: onePx) }
                .contentShape(Capsule())
                .gesture(
                    DragGesture(minimumDistance: 2)
                        .onChanged { value in
                            if dragStartEpoch == nil { dragStartEpoch = cutoff.epochSec }
                            guard let origin = dragStartEpoch else { return }
                            let deltaSteps = Int64((-value.translation.width / 12.0).rounded())
                            let next = min(max(origin + deltaSteps * step, cutoff.range.lowerBound), cutoff.range.upperBound)
                            cutoff.move(to: next)
                        }
                        .onEnded { _ in dragStartEpoch = nil }
                )
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(GooseBedtimeCutoff.name)
                .accessibilityValue(GooseFormat.clock24(cutoff.epochSec, timeZone))
                .accessibilityAdjustableAction { direction in
                    switch direction {
                    case .increment: cutoff.move(to: cutoff.epochSec + step)
                    case .decrement: cutoff.move(to: cutoff.epochSec - step)
                    @unknown default: break
                    }
                }
                .accessibilityIdentifier("timeline.cutoffDrawer.ruler")

                stepOrb(symbol: "plus", label: "Later 5 minutes", enabled: cutoff.epochSec < cutoff.range.upperBound) {
                    cutoff.move(to: cutoff.epochSec + step)
                }
            }

            HStack {
                Text("Step · 5 min")
                    .font(.system(size: 10.5, weight: .medium, design: .monospaced))
                    .foregroundStyle(theme.inkTertiary)
                Spacer()
                Text("\(GooseFormat.clock24(cutoff.range.lowerBound, timeZone)) – \(GooseFormat.clock24(cutoff.range.upperBound, timeZone))")
                    .font(.system(size: 10.5, design: .monospaced))
                    .foregroundStyle(theme.inkTertiary)
                    .monospacedDigit()
            }
            .padding(.horizontal, 4)
        }
    }

    private func stepOrb(symbol: String, label: String, enabled: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: 12, weight: .bold))
                .foregroundStyle(theme.color(enabled ? .contentPrimary : .contentTertiary))
                .frame(width: 34, height: 34)
                .background(theme.elevated, in: Circle())
                .overlay(Circle().strokeBorder(theme.core21HairlineSoft, lineWidth: 1))
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(GoosePressButtonStyle(scale: 0.92))
        .disabled(!enabled)
        .accessibilityLabel(label)
    }
}

/// Preserved readout helper contract tested by `GooseHeroCaptureTests`.
struct GooseTimelineReadout: View {
    static let height: CGFloat = 48

    let timeline: GooseTimelineModel
    let cutoff: GooseBedtimeCutoff
    let onReset: () -> Void

    static func focal(_ reading: GooseTimelineModel.CutoffReading?) -> String {
        guard let reading else { return GooseFormat.missing }
        return "\(GooseFormat.number(reading.level, digits: reading.level >= 10 ? 0 : 1) ?? "0") \(reading.unitLabel)"
    }

    static func caption(_ reading: GooseTimelineModel.CutoffReading?, cutoff: GooseBedtimeCutoff, timeZone: TimeZone) -> String {
        let at = "\(GooseBedtimeCutoff.name) \(GooseFormat.clock24(cutoff.epochSec, timeZone))"
        guard let reading else { return "\(at) · no doses in this window" }
        var parts = ["\(GooseAppModel.compoundShortName(reading.compoundId)) at \(at)"]
        if cutoff.isAdjusted, let delta = GooseFormat.signed(reading.deltaFromBaseline, digits: abs(reading.deltaFromBaseline) >= 10 ? 0 : 1) {
            parts.append("\(delta) vs \(GooseFormat.clock24(cutoff.baselineEpochSec, timeZone))")
        }
        parts.append("modelled")
        return parts.joined(separator: " · ")
    }

    var body: some View {
        let reading = timeline.reading(at: cutoff)
        HStack(alignment: .center, spacing: GooseSpacing.s12) {
            Text(Self.focal(reading))
                .gooseType(.captureReadout, color: reading == nil ? .contentTertiary : .contentPrimary)
                .monospacedDigit().lineLimit(1).minimumScaleFactor(0.7)
            Text(Self.caption(reading, cutoff: cutoff, timeZone: timeline.timeZone))
                .gooseType(.coordinate, color: .contentSecondary)
                .monospacedDigit()
            Spacer(minLength: 0)
            if cutoff.showsReset {
                GoosePill(model: PillSpec(kind: .glass, actions: [CoreAction("timeline.reset", "Reset")])) { _ in onReset() }
            }
        }
        .frame(minHeight: Self.height)
    }
}
