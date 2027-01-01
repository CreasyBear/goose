import GooseAppState
import GooseBiohack
import SwiftUI

/// The Bedtime Cutoff: the instant the timeline reads the lane at. It starts on the day's planned bedtime and can be
/// dragged up to three hours either side, on five-minute marks, inside the window. An adjustment is a view of the
/// model only; nothing is written. Once it is moved off the baseline, Reset puts it back.
struct GooseBedtimeCutoff: Equatable, Sendable {
    static let name = "Bedtime Cutoff"
    static let reachSeconds: Int64 = 3 * 3_600
    static let snapSeconds: Int64 = 300
    static let nudgeSeconds: Int64 = 900
    /// The drag handle's square.
    static let handleSize: CGFloat = 44

    let baselineEpochSec: Int64
    let range: ClosedRange<Int64>
    private(set) var adjustedEpochSec: Int64?

    init(baselineEpochSec: Int64, domain: GooseTimelineDomain) {
        let first = domain.range.lowerBound
        let last = max(first, Self.adding(domain.range.upperBound, -Self.snapSeconds))
        let baseline = min(max(baselineEpochSec, first), last)
        self.baselineEpochSec = baseline
        range = max(first, Self.adding(baseline, -Self.reachSeconds))...min(last, Self.adding(baseline, Self.reachSeconds))
    }

    var epochSec: Int64 { adjustedEpochSec ?? baselineEpochSec }
    var isAdjusted: Bool { adjustedEpochSec != nil }
    /// Reset is offered exactly while the cutoff is off its baseline.
    var showsReset: Bool { isAdjusted }

    /// Moves the cutoff to the five-minute mark nearest `epochSec` inside its reach; landing on the baseline is the
    /// baseline again, not an adjustment.
    mutating func move(to epochSec: Int64) {
        let remainder = epochSec % Self.snapSeconds
        let whole = epochSec - remainder
        let snapped = abs(remainder) < Self.snapSeconds / 2 ? whole :
            Self.adding(whole, remainder < 0 ? -Self.snapSeconds : Self.snapSeconds)
        let next = min(max(snapped, range.lowerBound), range.upperBound)
        adjustedEpochSec = next == baselineEpochSec ? nil : next
    }

    mutating func nudge(bySeconds seconds: Int64) { move(to: Self.adding(epochSec, seconds)) }

    private static func adding(_ value: Int64, _ offset: Int64) -> Int64 {
        let (sum, overflow) = value.addingReportingOverflow(offset)
        return overflow ? (offset < 0 ? .min : .max) : sum
    }

    mutating func reset() { adjustedEpochSec = nil }
}

/// The cutoff's 44 × 44 pt handle on the timeline. A drag along the axis moves the cutoff; VoiceOver adjusts it in
/// quarter hours.
struct GooseBedtimeCutoffHandle: View {
    @Binding var cutoff: GooseBedtimeCutoff
    let domain: GooseTimelineDomain
    /// The plot the handle rides on, in the coordinate space `position` is given in.
    let plot: CGRect
    let timeZone: TimeZone

    @Environment(\.gooseTheme) private var theme
    @GestureState private var dragOrigin: Int64?
    @State private var detentPulse = 0
    @State private var limiter = GooseHapticLimiter()

    var body: some View {
        let halfHandle = min(GooseBedtimeCutoff.handleSize, plot.width) / 2
        let x = min(max(domain.x(cutoff.epochSec, in: plot), plot.minX + halfHandle), plot.maxX - halfHandle)
        ZStack {
            Circle().fill(theme.void)
            Circle().strokeBorder(theme.color(.lineBedtime), lineWidth: 1.5)
            Image(systemName: "arrow.left.and.right")
                .font(.system(size: 10, weight: .semibold))
                .foregroundStyle(theme.color(.lineBedtime))
        }
        .frame(width: 24, height: 24)
        .frame(width: GooseBedtimeCutoff.handleSize, height: GooseBedtimeCutoff.handleSize)
        .contentShape(Rectangle())
        .gesture(DragGesture(minimumDistance: 4, coordinateSpace: .named(GooseTimelineModel.space))
            .updating($dragOrigin) { _, origin, _ in
                if origin == nil { origin = cutoff.epochSec }
            }
            .onChanged { drag in
                let before = cutoff.epochSec
                let origin = dragOrigin ?? before
                let fraction = domain.fraction(origin) + Double(drag.translation.width / max(plot.width, 1))
                cutoff.move(to: domain.epochSec(atFraction: fraction))
                if cutoff.epochSec != before, limiter.admit(at: ProcessInfo.processInfo.systemUptime) { detentPulse += 1 }
            })
        .sensoryFeedback(trigger: detentPulse) { _, _ in GooseVibration.isOn ? .selection : nil }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(GooseBedtimeCutoff.name)
        .accessibilityValue(GooseFormat.clock24(cutoff.epochSec, timeZone))
        .accessibilityAdjustableAction { direction in
            cutoff.nudge(bySeconds: direction == .increment ? GooseBedtimeCutoff.nudgeSeconds : -GooseBedtimeCutoff.nudgeSeconds)
        }
        .accessibilityIdentifier("timeline.cutoff")
        .position(x: x, y: plot.midY)
    }
}

/// Everything the 36h Timeline draws for one bundle, worked out once off the main actor: the axis, the measured heart
/// rate cut at its gaps, the night's stages, the one compound lane the model fills in, and the logged events.
struct GooseTimelineModel: Equatable, Sendable {
    /// The coordinate space of the timeline's canvas, which the cutoff's handle is dragged in.
    static let space = "goose.timeline"

    /// Where the physiology came from: the phone's stores, or the sample scenario, which has no heart-rate samples and
    /// no staged night and says so.
    enum Source: Equatable, Sendable { case measured, sample }

    struct CutoffReading: Equatable, Sendable {
        let compoundId: String
        let unitLabel: String
        /// The lane's level at the cutoff, and at the planned bedtime the cutoff started on.
        let level: Double
        let baselineLevel: Double

        var deltaFromBaseline: Double { level - baselineLevel }
    }

    let domain: GooseTimelineDomain
    let timeZone: TimeZone
    let source: Source
    /// True when the anchor is now; a past day's anchor is its own last second.
    let isPresent: Bool
    let heart: GooseTimelineHeart
    let stages: [GooseTimelineStage]
    let lane: GooseTimelineLane?
    let events: [GooseTimelineEvent]
    let mealEpochsSec: [Int64]
    let plannedBedtimeEpochSec: Int64

    var anchorWord: String { isPresent ? "Now" : "As of" }

    static func build(_ bundle: GooseSnapshotBundle, isPresent: Bool, compound: PkCompoundSpec? = nil) -> GooseTimelineModel {
        let telemetry = bundle.spacetime
        let domain = telemetry?.window.map { GooseTimelineDomain($0) } ?? GooseTimelineDomain(anchorEpochSec: bundle.today.nowEpochSec)
        let stages: [GooseTimelineStage]
        if let telemetry {
            stages = telemetry.sleepStages.compactMap { span in clipped(span.startEpochSec, span.endEpochSec, span.stage, domain) }
        } else {
            // The scenario knows when the night was, not how it was staged.
            stages = bundle.today.sleepArc.flatMap { clipped($0.startEpochSec, $0.endEpochSec, .unknown, domain) }.map { [$0] } ?? []
        }
        let runs = GooseTimelineHeart.runs((telemetry?.hrSamples ?? []).map { .init(epochSec: $0.epochSec, bpm: $0.bpm) }, in: domain)
        let nadirEpoch = bundle.today.milestones.first { $0.kind == .nadir }?.epochSec
        let doses = bundle.inputs.today.doses, meals = bundle.inputs.today.mealEpochsSec
        let compounds = bundle.compounds
        let lane = (compound ?? GooseTimelineLane.primary(doses: doses, compounds: compounds, domain: domain))
            .flatMap { GooseTimelineLane.build(spec: $0, doses: doses, compounds: compounds, meals: meals, domain: domain) }
        return GooseTimelineModel(
            domain: domain, timeZone: bundle.timeZone, source: bundle.mode == .live ? .measured : .sample, isPresent: isPresent,
            heart: GooseTimelineHeart(runs: runs, nadir: GooseTimelineHeart.nadir(atEpochSec: nadirEpoch, in: runs)),
            stages: stages, lane: lane,
            events: GooseTimelineEventsBand.events(doses: doses, meals: bundle.inputs.weekFood, laneCompoundId: lane?.compoundId, domain: domain),
            mealEpochsSec: meals, plannedBedtimeEpochSec: bundle.today.bedtimeEpochSec)
    }

    private static func clipped(_ start: Int64, _ end: Int64, _ stage: MicroSleepStage, _ domain: GooseTimelineDomain) -> GooseTimelineStage? {
        let lower = max(start, domain.range.lowerBound), upper = min(end, domain.range.upperBound)
        return upper > lower ? GooseTimelineStage(startEpochSec: lower, endEpochSec: upper, stage: stage) : nil
    }

    func cutoff() -> GooseBedtimeCutoff { GooseBedtimeCutoff(baselineEpochSec: plannedBedtimeEpochSec, domain: domain) }

    /// What the lane reads at the cutoff. Nil when the window has no lane: there is nothing to read.
    func reading(at cutoff: GooseBedtimeCutoff) -> CutoffReading? {
        lane.map {
            CutoffReading(compoundId: $0.compoundId, unitLabel: $0.unitLabel,
                          level: $0.level(at: cutoff.epochSec, domain: domain),
                          baselineLevel: $0.level(at: cutoff.baselineEpochSec, domain: domain))
        }
    }

    /// What each band says about its own data, in the band's corner.
    var heartCaption: String {
        if !heart.isEmpty { return "Heart rate · measured" }
        return source == .sample ? "Heart rate · none in sample data" : "Heart rate · no samples in this window"
    }

    var stageCaption: String {
        if stages.isEmpty { return "Sleep · no night in this window" }
        return stages.contains { $0.stage != .unknown } ? "Sleep stages" : "Sleep · not staged"
    }

    var laneCaption: String {
        guard let lane else { return "No doses in this window" }
        return "\(GooseAppModel.compoundShortName(lane.compoundId)) \(lane.unitLabel) · modelled from logged doses"
    }

    /// The whole canvas in words, for VoiceOver and for a test that asks what window is drawn.
    var spoken: String {
        let from = GooseFormat.clock24(domain.range.lowerBound, timeZone), to = GooseFormat.clock24(domain.range.upperBound, timeZone)
        var parts = ["24 hours before \(GooseFormat.clock24(domain.anchorEpochSec, timeZone)) to 12 hours after, \(from) to \(to)"]
        parts.append(heart.isEmpty ? heartCaption : "\(heart.sampleCount) heart-rate samples, \(heart.gaps.count) gaps")
        if let nadir = heart.nadir {
            parts.append("Lowest while asleep \(Int(nadir.bpm.rounded())) at \(GooseFormat.clock24(nadir.epochSec, timeZone))")
        }
        parts.append(stageCaption)
        parts.append(laneCaption)
        return parts.joined(separator: ". ")
    }
}

/// Plot exports share the on-screen domain, resolved lanes and ruler.
extension GooseTimelineModel {
    func compositeSpec(cutoff: GooseBedtimeCutoff, slots: [String: Int] = [:]) -> CompositePlotSpec {
        let timeline = self
        let domainMs = domain.domainMs
        let nowMs = timeline.domain.anchorEpochSec * 1_000
        let markers = [
            VerticalMarker(epochMs: nowMs, label: "Now", signal: .lineNow, dashed: false, pillAtTop: true),
            VerticalMarker(epochMs: cutoff.epochSec * 1_000, label: "Cutoff", signal: .lineBedtime, dashed: true, pillAtTop: true)
        ]
        let pkTitle = timeline.lane.map { GooseAppModel.compoundShortName($0.compoundId) } ?? "PK"
        let lanes = [
            CompositePlotSpec.Lane(id: "pk", title: pkTitle, unit: timeline.lane?.unitLabel,
                                   plot: pkPlotSpec(timeline: timeline, domainMs: domainMs, slots: slots), weight: 1.2, style: .pkEnvelope,
                                   valueFormat: { GooseFormat.level($0) }, scrubReading: .linear),
            CompositePlotSpec.Lane(id: "hr", title: "HR", unit: "bpm", plot: hrPlotSpec(timeline: timeline, domainMs: domainMs)),
            CompositePlotSpec.Lane(id: "sleep", title: GooseGlossary.sleep, plot: sleepPlotSpec(timeline: timeline, domainMs: domainMs),
                                   weight: 0.6)
        ]
        return CompositePlotSpec(domain: domainMs, lanes: lanes, markers: markers, axisFormat: .clock24h,
                                 timeZone: timeline.timeZone, cursor: domainMs.contains(nowMs) ? nowMs : nil,
                                 spoken: "36-hour timeline: exposure, heart rate and sleep on one time axis",
                                 action: CoreAction("timeline.scrub", "Scrub the 36-hour timeline"))
    }

    private func hrPlotSpec(timeline: GooseTimelineModel, domainMs: ClosedRange<Int64>) -> PlotSpec {
        let samples = timeline.heart.runs.flatMap { run -> [PlotSpec.Sample] in
            var chunk = run.map { PlotSpec.Sample(utcMs: $0.epochSec * 1_000, value: $0.bpm, source: "hr", unit: "bpm") }
            if let last = run.last { chunk.append(.init(utcMs: last.epochSec * 1_000 + 1, value: nil, source: "gap", unit: "bpm")) }
            return chunk
        }
        let gaps = timeline.heart.gaps.map { ($0.start * 1_000)...($0.end * 1_000) }
        return PlotSpec(
            mode: .line, domain: domainMs,
            lanes: [.init(samples: samples, signal: .signalStrain, offWristThresholdMs: GooseTimelineHeart.gapSeconds * 1_000)],
            gaps: gaps, spoken: "Heart rate 36-hour lane"
        )
    }

    private func sleepPlotSpec(timeline: GooseTimelineModel, domainMs: ClosedRange<Int64>) -> PlotSpec {
        let grouped = Dictionary(grouping: timeline.stages) { $0.stage }
        let lanes: [PlotSpec.Lane] = grouped.keys.sorted(by: { $0.rawValue < $1.rawValue }).compactMap { stage in
            guard let spans = grouped[stage] else { return nil }
            let yVal: Double = switch stage {
            case .awake: 4
            case .rem: 3
            case .light: 2
            case .deep: 1
            case .unknown: 2.5
            }
            var samples: [PlotSpec.Sample] = []
            for span in spans.sorted(by: { $0.startEpochSec < $1.startEpochSec }) {
                if !samples.isEmpty, let last = samples.last {
                    samples.append(.init(utcMs: (last.utcMs + span.startEpochSec * 1_000) / 2, value: nil, source: "sleep", unit: ""))
                }
                samples.append(.init(utcMs: span.startEpochSec * 1_000, value: yVal, source: "sleep", unit: ""))
                samples.append(.init(utcMs: span.endEpochSec * 1_000, value: yVal, source: "sleep", unit: ""))
            }
            let role = GooseTimelineStage(startEpochSec: 0, endEpochSec: 0, stage: stage).role
            return PlotSpec.Lane(samples: samples, signal: role)
        }
        return PlotSpec(
            mode: .stage, domain: domainMs, lanes: lanes, spoken: "Sleep stages 36-hour lane"
        )
    }

    private func pkPlotSpec(timeline: GooseTimelineModel, domainMs: ClosedRange<Int64>, slots: [String: Int]) -> PlotSpec {
        guard let lane = timeline.lane else {
            return PlotSpec(mode: .line, domain: domainMs, lanes: [], spoken: "Pharmacokinetics 36-hour lane")
        }
        let epochs = GooseTimelineLane.sampleEpochs(timeline.domain)
        let tint = GooseCompoundTints.tint(lane.compoundId, slots: slots)
        var pastSamples: [PlotSpec.Sample] = []
        var futureSamples: [PlotSpec.Sample] = []
        for (epoch, value) in zip(epochs, lane.samples) where value.isFinite {
            let ms = epoch * 1_000
            if epoch <= timeline.domain.anchorEpochSec {
                pastSamples.append(.init(utcMs: ms, value: value, source: "logged", unit: lane.unitLabel))
            } else {
                if futureSamples.isEmpty, let last = pastSamples.last { futureSamples.append(last) }
                futureSamples.append(.init(utcMs: ms, value: value, source: "projected", unit: lane.unitLabel))
            }
        }
        var plotLanes: [PlotSpec.Lane] = []
        if !pastSamples.isEmpty {
            plotLanes.append(.init(samples: pastSamples, tint: tint, showsEndpoint: futureSamples.isEmpty))
        }
        if !futureSamples.isEmpty {
            plotLanes.append(.init(samples: futureSamples, tint: tint, comparison: true, showsEndpoint: true))
        }
        return PlotSpec(
            mode: .line, domain: domainMs, lanes: plotLanes,
            spoken: "\(GooseAppModel.compoundShortName(lane.compoundId)) pharmacokinetics 36-hour lane",
            eventTimes: lane.doseEpochsSec.map { $0 * 1_000 }
        )
    }
}
