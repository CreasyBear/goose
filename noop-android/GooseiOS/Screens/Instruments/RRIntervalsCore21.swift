import GooseAppState
import GooseBiohack
import SwiftUI

/// Core-21 bridge for `RRIntervalsSheet`:
/// - Lazy `RrWindowSnapshot` construction (loaded ONLY when `RRIntervalsSheet` opens).
/// - Maps into `GooseBeatLoomPlotSpec` (`GooseBeatLoomPlotView`) with glowing cyan trace,
///   `>2.5s` diagonal hatch gaps never bridged, crimson `#FF453A` playhead, synchronized
///   `30s` `Awake / REM / Light / Deep` stage ribbon, and optional prior-night comparison lane.
enum RRIntervalsCore21 {
    static let gapThresholdSec = GooseSpacetimeMicroEngine.gapThresholdSec

    static func buildSnapshot(primary: MicroNightTrace) -> RrWindowSnapshot {
        let sorted = primary.beats.filter {
            $0.offsetSec >= 0 && $0.offsetSec < primary.windowDurationSec && (250...2_500).contains($0.rrMs)
        }.sorted { $0.offsetSec < $1.offsetSec }
        var offsets: [Int32] = []
        var rrs: [Float] = []
        var sources: [String] = []
        var gaps: [Spacetime36hSnapshot.GapSpan] = []
        let provenance = primary.isDemo ? "SAMPLE" : "PRIMARY_STRAP"
        for beat in sorted {
            offsets.append(Int32(clamping: Int64((beat.offsetSec * 1_000.0).rounded())))
            rrs.append(Float(beat.rrMs))
            sources.append(provenance)
        }
        if !sorted.isEmpty {
            gaps = primary.gaps.map { gap in
                .init(startEpochSec: primary.windowStartSec + Int64(gap.startOffsetSec.rounded(.down)),
                      endEpochSec: primary.windowStartSec + Int64(gap.endOffsetSec.rounded(.up)),
                      durationSec: gap.endOffsetSec - gap.startOffsetSec)
            }
        }
        return RrWindowSnapshot(
            windowStartEpochSec: primary.windowStartSec,
            windowDurationSec: max(60.0, primary.windowDurationSec),
            beatOffsetsMs: offsets,
            rrIntervalsMs: Float32Samples(rrs),
            sourceProvenance: sources,
            gaps: gaps
        )
    }

    static func mapStage(_ stage: MicroSleepStage) -> GooseBeatLoomPlotSpec.SleepStage? {
        switch stage {
        case .awake: .awake
        case .rem: .rem
        case .light: .light
        case .deep: .deep
        case .unknown: nil
        }
    }

    static func beatLoomSpec(
        primary: MicroNightTrace,
        snapshot: RrWindowSnapshot,
        compare: MicroNightTrace?,
        selectedOffsetSec: Double?,
        timeZone: TimeZone
    ) -> GooseBeatLoomPlotSpec {
        let windowMinutes = max(1.0, snapshot.windowDurationSec / 60.0)
        let rrs = snapshot.rrIntervalsMs.values
        let count = min(rrs.count, snapshot.beatOffsetsMs.count)
        var beats: [GooseBeatLoomPlotSpec.BeatSample] = []
        beats.reserveCapacity(count)
        for i in 0..<count {
            let rr = Double(rrs[i])
            guard rr.isFinite, rr > 0 else { continue }
            let minOff = Double(snapshot.beatOffsetsMs[i]) / 60_000.0
            beats.append(.init(minuteOffset: minOff, rrMs: rr))
        }

        let compareBeats: [GooseBeatLoomPlotSpec.BeatSample] = (compare?.beats ?? []).compactMap { b in
            guard b.rrMs.isFinite, b.rrMs > 0 else { return nil }
            return .init(minuteOffset: b.offsetSec / 60.0, rrMs: b.rrMs)
        }

        // The admitted reader includes both open ends. Use its subsecond boundaries so that
        // whole-second snapshot rounding cannot hide a real beat on either side of a dropout.
        func gapSpans(_ trace: MicroNightTrace) -> [GooseBeatLoomPlotSpec.GapSpan] {
            guard !trace.beats.isEmpty else { return [] }
            return trace.gaps.compactMap { gap in
                let start = max(0, gap.startOffsetSec / 60)
                let end = min(windowMinutes, gap.endOffsetSec / 60)
                guard end > start else { return nil }
                let secs = Int((gap.endOffsetSec - gap.startOffsetSec).rounded())
                let label = secs >= 60 ? "\(secs / 60):\(String(format: "%02d", secs % 60))" : nil
                return .init(startMinute: start, endMinute: end, label: label)
            }
        }
        let comparisonGaps = compare.map(gapSpans) ?? []
        let gaps = gapSpans(primary)

        var stages: [GooseBeatLoomPlotSpec.StageSegment] = []
        for ep in primary.epochs.sorted(by: { $0.offsetSec < $1.offsetSec }) {
            guard let mapped = mapStage(ep.stage) else { continue }
            let s = max(0, ep.offsetSec / 60.0)
            let e = min(windowMinutes, (ep.offsetSec + ep.durationSec) / 60.0)
            guard e > s else { continue }
            if let last = stages.last, last.stage == mapped, abs(s - last.endMinute) <= 0.02 {
                stages[stages.count - 1] = .init(startMinute: last.startMinute, endMinute: e, stage: mapped)
            } else {
                stages.append(.init(startMinute: s, endMinute: e, stage: mapped))
            }
        }

        let selectedMinute = selectedOffsetSec.map { min(max(0, $0 / 60.0), windowMinutes) }
        let selectedLabel: String? = selectedMinute.flatMap { sel in
            guard !gaps.contains(where: { sel > $0.startMinute && sel < $0.endMinute }) else { return nil }
            guard let hit = beats.min(by: { abs($0.minuteOffset - sel) < abs($1.minuteOffset - sel) }),
                  abs(hit.minuteOffset - sel) <= (gapThresholdSec / 60.0) else { return nil }
            return "\(Int(hit.rrMs.rounded()).formatted(.number.grouping(.automatic))) ms"
        }

        let vals = beats.map(\.rrMs) + compareBeats.map(\.rrMs)
        let minRr = min(800, vals.min().map { max(200, $0 - 60) } ?? 700)
        let maxRr = max(1_300, vals.max().map { min(2_600, $0 + 25) } ?? 1_300)
        let axisLabels: [(minute: Double, label: String)] = [0, windowMinutes / 3, windowMinutes * 2 / 3, windowMinutes].map { min in
            let epoch = primary.windowStartSec + Int64((min * 60).rounded())
            return (min, GooseFormat.clock24(epoch, timeZone))
        }

        return GooseBeatLoomPlotSpec(
            windowMinutes: windowMinutes,
            minRrMs: minRr,
            maxRrMs: maxRr,
            beats: beats,
            comparisonBeats: compareBeats,
            gaps: gaps,
            comparisonGaps: comparisonGaps,
            stages: stages,
            selectedMinute: selectedMinute,
            selectedLabel: selectedLabel,
            axisLabels: axisLabels,
            spoken: beats.isEmpty ? "No beats in this hour" : "R-R beat loom, \(beats.count) beats, \(gaps.count) gaps over 2.5 seconds"
        )
    }
}
