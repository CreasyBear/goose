import GooseAppState
import GooseBiohack
import SwiftUI

/// Measured heart rate on the timeline: the samples the store holds inside the domain, cut into runs wherever the strap
/// recorded nothing, and the lowest reading taken while asleep. Nothing is drawn across a gap and nothing is made up.
struct GooseTimelineHeart: Equatable, Sendable {
    struct Sample: Equatable, Sendable {
        let epochSec: Int64
        let bpm: Double
    }

    /// The store's heart-rate rows are five-minute buckets; two missing in a row is a gap.
    static let gapSeconds: Int64 = 900

    let runs: [[Sample]]
    /// The lowest measured reading inside sleep, or nil when the night has none.
    let nadir: Sample?

    var isEmpty: Bool { runs.isEmpty }
    var sampleCount: Int { runs.reduce(0) { $0 + $1.count } }

    /// The `(start, end)` of every stretch with no reading between two runs.
    var gaps: [(start: Int64, end: Int64)] {
        zip(runs, runs.dropFirst()).compactMap { before, after in
            guard let last = before.last, let first = after.first else { return nil }
            return (last.epochSec, first.epochSec)
        }
    }

    static let empty = GooseTimelineHeart(runs: [], nadir: nil)

    /// Sorted, plausible samples inside `domain`, split wherever two neighbours are more than `gapSeconds` apart.
    static func runs(_ samples: [Sample], in domain: GooseTimelineDomain) -> [[Sample]] {
        let inside = samples.filter { domain.range.contains($0.epochSec) && $0.bpm.isFinite && (25...220).contains($0.bpm) }
            .sorted { $0.epochSec < $1.epochSec }
        var out: [[Sample]] = []
        for sample in inside {
            if let last = out.last?.last, sample.epochSec - last.epochSec <= gapSeconds {
                out[out.count - 1].append(sample)
            } else {
                out.append([sample])
            }
        }
        return out
    }

    /// The measured sample at the night's own nadir instant, which the live read finds among whole five-minute buckets
    /// that were asleep from end to end. No such instant, or no sample at it, is no nadir: the day's lowest waking
    /// reading never stands in for it.
    static func nadir(atEpochSec epochSec: Int64?, in runs: [[Sample]]) -> Sample? {
        guard let epochSec else { return nil }
        return runs.joined().first { $0.epochSec == epochSec }
    }
}

/// One stretch of the night as the store staged it. A stretch the strap could not stage stays unknown: it is never
/// drawn or counted as Light.
struct GooseTimelineStage: Equatable, Sendable {
    let startEpochSec: Int64
    let endEpochSec: Int64
    let stage: MicroSleepStage

    var role: GooseColorRole {
        switch stage {
        case .awake: .stageAwake
        case .rem: .stageRem
        case .light: .stageLight
        case .deep: .stageDeep
        case .unknown: .stageUnknown
        }
    }

    var label: String {
        switch stage {
        case .awake: GooseGlossary.stageAwake
        case .rem: GooseGlossary.stageRem
        case .light: GooseGlossary.stageLight
        case .deep: GooseGlossary.stageDeep
        case .unknown: "Asleep, not staged"
        }
    }

    /// The row a stage is drawn on, top to bottom: Awake, REM, Light, Deep. An unstaged stretch spans the band.
    var row: Int? {
        switch stage {
        case .awake: 0
        case .rem: 1
        case .light: 2
        case .deep: 3
        case .unknown: nil
        }
    }
}

/// The sleep-stage band and the heart-rate band for the 36h Timeline (`implementation-spec.md` §02).
enum GooseTimelineSleepHrBand {
    static let stageHeight: CGFloat = 58
    static let heartHeight: CGFloat = 86

    static func drawStages(_ gc: GraphicsContext, in rect: CGRect, stages: [GooseTimelineStage], domain: GooseTimelineDomain,
                           theme: GooseSwiftUITheme) {
        let ribbonH: CGFloat = 8
        let lanesBottom = max(rect.maxY - ribbonH - 3, rect.minY + 16)
        let rowHeight = (lanesBottom - rect.minY) / 4
        let leftInset: CGFloat = 38
        let stageRows: [(String, GooseColorRole)] = [
            (GooseGlossary.stageAwake, .stageAwake),
            (GooseGlossary.stageRem, .stageRem),
            (GooseGlossary.stageLight, .stageLight),
            (GooseGlossary.stageDeep, .stageDeep),
        ]
        let labelFont = GooseFonts.font(GooseTypeRole.axisTabular.spec, fixedSize: 10)
        for (idx, item) in stageRows.enumerated() {
            let y = rect.minY + CGFloat(idx) * rowHeight
            gc.fill(Path(CGRect(x: rect.minX + leftInset, y: y + rowHeight * 0.5, width: max(rect.width - leftInset, 0), height: 0.5)),
                    with: .color(theme.color(.borderGraticuleFaint)))
            let text = gc.resolve(Text(item.0).font(labelFont).foregroundStyle(theme.color(item.1)))
            gc.draw(text, at: CGPoint(x: rect.minX, y: y + rowHeight * 0.5), anchor: .leading)
        }

        let plotRect = CGRect(x: rect.minX + leftInset, y: rect.minY, width: max(rect.width - leftInset, 1), height: rect.height)
        for stage in stages {
            let x0 = max(domain.x(stage.startEpochSec, in: rect), plotRect.minX)
            let x1 = min(domain.x(stage.endEpochSec, in: rect), rect.maxX)
            guard x1 > x0 else { continue }
            let segW = max(x1 - x0, 1.5)
            // Bottom summary ribbon across the stage track
            gc.fill(Path(CGRect(x: x0, y: rect.maxY - ribbonH, width: segW, height: ribbonH)),
                    with: .color(theme.color(stage.role, opacity: stage.stage == .unknown ? 0.55 : 0.92)))

            if let row = stage.row {
                let block = CGRect(x: x0, y: rect.minY + CGFloat(row) * rowHeight + 1, width: segW, height: max(rowHeight - 2, 2))
                gc.fill(Path(roundedRect: block, cornerRadius: 2, style: .continuous), with: .color(theme.color(stage.role)))
            } else {
                // Not staged: a hatched span of the whole band, so it can never be read as one of the four stages.
                let block = CGRect(x: x0, y: rect.minY + 1, width: segW, height: max(lanesBottom - rect.minY - 2, 4))
                gc.fill(Path(roundedRect: block, cornerRadius: 2, style: .continuous), with: .color(theme.color(.stageUnknown, opacity: 0.25)))
                gc.stroke(Path(roundedRect: block, cornerRadius: 2, style: .continuous), with: .color(theme.color(.stageUnknown)),
                          style: StrokeStyle(lineWidth: 1, dash: [2, 2]))
            }
        }
    }

    static func drawHeart(_ gc: GraphicsContext, in rect: CGRect, heart: GooseTimelineHeart, domain: GooseTimelineDomain,
                          timeZone: TimeZone, theme: GooseSwiftUITheme) {
        for r in 0...2 {
            let gy = rect.minY + CGFloat(r) / 2 * rect.height
            gc.fill(Path(CGRect(x: rect.minX, y: gy, width: rect.width, height: 0.5)),
                    with: .color(theme.color(.borderGraticuleFaint)))
        }
        let axisFont = GooseFonts.font(GooseTypeRole.axisTabular.spec, fixedSize: 10)
        let nowX = domain.x(domain.anchorEpochSec, in: rect)
        let all = heart.runs.joined()
        guard let low = all.map(\.bpm).min(), let high = all.map(\.bpm).max() else {
            for (idx, mark) in [140, 100, 60].enumerated() {
                let gy = rect.minY + 14 + CGFloat(idx) / 2 * max(rect.height - 22, 12)
                let lbl = gc.resolve(Text("\(mark)").font(axisFont).monospacedDigit().foregroundStyle(theme.color(.contentTertiary, opacity: 0.75)))
                let lx = min(nowX + 5, rect.maxX - 24)
                gc.draw(lbl, at: CGPoint(x: max(lx, rect.minX), y: gy), anchor: .leading)
            }
            return
        }
        let floor = min(low - 4, 48), ceiling = max(high + 6, max(140, floor + 24))
        func point(_ sample: GooseTimelineHeart.Sample) -> CGPoint {
            CGPoint(x: domain.x(sample.epochSec, in: rect),
                    y: rect.maxY - 4 - CGFloat((sample.bpm - floor) / (ceiling - floor)) * (rect.height - 20))
        }

        for mark in [140.0, 100.0, 60.0] where mark >= floor && mark <= ceiling {
            let y = rect.maxY - 4 - CGFloat((mark - floor) / (ceiling - floor)) * (rect.height - 20)
            let lbl = gc.resolve(Text("\(Int(mark))").font(axisFont).monospacedDigit().foregroundStyle(theme.color(.contentTertiary)))
            let lx = min(nowX + 5, rect.maxX - 24)
            gc.draw(lbl, at: CGPoint(x: max(lx, rect.minX), y: min(max(y, rect.minY + 6), rect.maxY - 6)), anchor: .leading)
        }

        // The stretches with no reading are marked as such, so an empty span reads as "not recorded", not as zero.
        for gap in heart.gaps {
            let x0 = domain.x(gap.start, in: rect), x1 = domain.x(gap.end, in: rect)
            gc.fill(Path(CGRect(x: x0, y: rect.minY, width: max(x1 - x0, 1), height: rect.height)),
                    with: .color(theme.color(.chartGapOffWrist)))
        }
        for run in heart.runs {
            guard let first = run.first else { continue }
            if run.count == 1 {
                let p = point(first)
                gc.fill(Path(ellipseIn: CGRect(x: p.x - 1.5, y: p.y - 1.5, width: 3, height: 3)), with: .color(theme.core21Color(.recoveryMint)))
                continue
            }
            var trace = Path()
            trace.move(to: point(first))
            for sample in run.dropFirst() { trace.addLine(to: point(sample)) }
            var drawGc = gc
            GooseCore21CanvasHelpers.strokePhosphor(trace, in: &drawGc, color: theme.core21Color(.recoveryMint),
                                                    coreWidth: 1.7, haloWidth: 3.0, haloBlur: 3.2, tightBlur: 1.0,
                                                    pureOled: theme.pureOled)
        }
        if let nadir = heart.nadir {
            let p = point(nadir)
            gc.fill(Path(ellipseIn: CGRect(x: p.x - 3.5, y: p.y - 3.5, width: 7, height: 7)), with: .color(theme.color(.signalAmber)))
            let text = gc.resolve(Text("\(Int(nadir.bpm.rounded())) · \(GooseFormat.clock24(nadir.epochSec, timeZone))")
                .font(GooseFonts.font(GooseTypeRole.coordinate.spec, fixedSize: 11)).monospacedDigit()
                .foregroundStyle(theme.color(.signalAmber)))
            let width = text.measure(in: rect.size).width
            gc.draw(text, at: CGPoint(x: min(max(p.x, rect.minX + width / 2), rect.maxX - width / 2), y: min(p.y + 5, rect.maxY - 14)),
                    anchor: .top)
        }
    }
}
