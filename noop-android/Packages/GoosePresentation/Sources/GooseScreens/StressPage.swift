import SwiftUI

public struct VitalPoint: Sendable {
    let second: Double
    let value: Double?
    public init(second: Double, value: Double?) {
        self.second = second
        self.value = value?.isFinite == true ? value : nil
    }
}

public struct StressRead: Sendable {
    public var mean: String?
    public var source = ""
    public var note = ""
    public var retry = false
    public var levels: [VitalPoint] = []
    public var heart: [VitalPoint] = []
    public var live: [[VitalPoint]] = []
    public var timeZone: TimeZone?
    public var bpm: Int?
    public var status = ""
    public var canOpenStrap = true
    public var baselineChoice: Bool?
    public var patterns: [String] = []
    public var selected = 0
    public var elapsed = "00:00"
    public var phase = "Ready"
    public var running = false
    public var expansion = 0.5
    public var minutes = 5
    public var vibrate = false
    public init() {}
}

/// Keep empty buckets in the domain so a missing or masked score cannot move the heart-rate trace.
struct VitalTimeAxis {
    let first: Double
    let span: Double
    let labels: [String]

    init?(points: [VitalPoint], zone: TimeZone?) {
        let seconds = points.map(\.second).filter(\.isFinite)
        guard let start = seconds.min(), let end = seconds.max(), let zone else { return nil }
        first = start
        span = end - start
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let ticks = start == end ? [start] : [start, start + (end - start) / 2, end]
        labels = ticks.map { second in
            let date = Date(timeIntervalSince1970: second)
            let time = String(format: "%02d:%02d", calendar.component(.hour, from: date), calendar.component(.minute, from: date))
            return end - start < 120 ? time + String(format: ":%02d", calendar.component(.second, from: date)) : time
        }
    }
}

/// Keep the clocks at the edges and midpoint of the trace. Stagger whole
/// labels when scaled digits (or live seconds) need more than one line.
private struct VitalClockLayout: Layout {
    private func measure(_ views: Subviews, width: CGFloat?) -> (size: CGSize, rows: Int, stride: CGFloat) {
        let clocks = views.map { $0.sizeThatFits(.unspecified) }
        let widest = clocks.map(\.width).max() ?? 0
        let stride = (clocks.map(\.height).max() ?? 0) + 4
        let gap: CGFloat = 8
        let ideal = views.count == 1 ? widest : 3 * widest + 2 * gap
        let available = width.flatMap { $0.isFinite ? $0 : nil } ?? ideal
        let rows: Int
        if views.count == 1 || available >= ideal {
            rows = 1
        } else if available >= 2 * widest + gap {
            rows = 2
        } else {
            rows = 3
        }
        return (CGSize(width: available, height: CGFloat(rows) * stride - 4), rows, stride)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        measure(subviews, width: proposal.width).size
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let layout = measure(subviews, width: bounds.width)
        for (index, clock) in subviews.enumerated() {
            let fraction: CGFloat = subviews.count == 1 ? 0.5 : CGFloat(index) / 2
            let row = index % layout.rows
            clock.place(at: CGPoint(x: bounds.minX + fraction * bounds.width,
                                    y: bounds.minY + CGFloat(row) * layout.stride),
                        anchor: UnitPoint(x: fraction, y: 0), proposal: .unspecified)
        }
    }
}

struct VitalTrace: View {
    let segments: [[VitalPoint]]
    let time: VitalTimeAxis
    var stress = false
    @ScaledMetric(relativeTo: .caption) private var gutter: CGFloat = 36
    @ScaledMetric(relativeTo: .caption) private var halfLine: CGFloat = 8

    init(segments: [[VitalPoint]], time: VitalTimeAxis, stress: Bool = false) {
        self.segments = segments
        self.time = time
        self.stress = stress
    }

    private var ticks: [Double] {
        if stress { return [3, 2, 1, 0] }
        let values = segments.flatMap { $0 }.compactMap(\.value)
        guard let low = values.min(), let high = values.max() else { return [] }
        let bottom = max(0, floor((low - 2) / 5) * 5)
        let step = max(5, ceil((high + 2 - bottom) / 10) * 5)
        return [bottom + 2 * step, bottom + step, bottom]
    }

    var body: some View {
        let scale = ticks
        if let top = scale.first, let bottom = scale.last {
            VStack(spacing: 4) {
                HStack(spacing: 0) {
                    Canvas { context, size in
                        var grid = Path()
                        for i in scale.indices {
                            let y = size.height * CGFloat(i) / CGFloat(scale.count - 1)
                            grid.move(to: CGPoint(x: 0, y: y))
                            grid.addLine(to: CGPoint(x: size.width, y: y))
                        }
                        grid.move(to: CGPoint(x: size.width / 2, y: 0))
                        grid.addLine(to: CGPoint(x: size.width / 2, y: size.height))
                        context.stroke(grid, with: .color(FoodTokens.line()), lineWidth: 1)
                        for segment in segments {
                            var path = Path()
                            var previous: Double?
                            for point in segment {
                                guard point.second.isFinite, let value = point.value else { previous = nil ; continue }
                                let x = time.span == 0 ? 0.5 : (point.second - time.first) / time.span
                                let y = (top - value) / (top - bottom)
                                let p = CGPoint(x: x * size.width, y: y * size.height)
                                // Day points cover one hour. Never connect across a missing hour or live stretch.
                                if let previous, point.second - previous <= 3600 {
                                    path.addLine(to: p)
                                } else {
                                    path.move(to: p)
                                    context.fill(Path(ellipseIn: CGRect(x: p.x - 2, y: p.y - 2, width: 4, height: 4)), with: .color(FoodTokens.textPrimary))
                                }
                                previous = point.second
                            }
                            context.stroke(path, with: .color(FoodTokens.textPrimary), lineWidth: 2)
                        }
                    }.padding(.vertical, halfLine)
                    VStack(alignment: .trailing, spacing: 0) {
                        ForEach(scale.indices, id: \.self) { i in
                            if i > 0 { Spacer(minLength: 0) }
                            Text(String(format: "%.0f", scale[i]))
                        }
                    }.frame(width: gutter, alignment: .trailing)
                }.frame(height: 112 + 2 * halfLine)
                VitalClockLayout {
                    ForEach(time.labels.indices, id: \.self) { i in
                        Text(time.labels[i])
                    }
                }.frame(maxWidth: .infinity).padding(.trailing, gutter)
            }
            .font(FoodType.axis).foregroundStyle(FoodTokens.textSecondary())
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(stress ? "Stress, scale 0 to 3" : String(format: "Heart rate, scale %.0f to %.0f bpm", bottom, top))
            .accessibilityValue(time.labels.joined(separator: ", "))
            .accessibilityIdentifier(stress ? "stress.plot" : "heart.plot")
        }
    }
}

public enum StressPageIntent { case changeBaseline, monitor, retry }

public struct StressPage: View {
    let read: StressRead
    let send: (StressPageIntent) -> Void
    public init(read: StressRead, send: @escaping (StressPageIntent) -> Void) {
        self.read = read
        self.send = send
    }
    public var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(read.source).font(FoodType.body).foregroundStyle(FoodTokens.textSecondary())
            Text("Average stress while awake").font(FoodType.rowTitle)
            FoodDotMatrixFigure(text: read.mean, unit: "/ 3", heightPt: 56)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(read.mean.map { "\($0) of 3" } ?? "Stress unavailable")
                .accessibilityIdentifier("stress.mean")
            Text(read.note).font(FoodType.body)
            if read.retry { Button("Try again") { send(.retry) }.frame(minHeight: 44) }
            let hasStress = read.levels.contains { $0.value != nil }
            let hasHeart = read.heart.contains { $0.value != nil }
            if hasStress || hasHeart, let time = VitalTimeAxis(points: read.levels + read.heart, zone: read.timeZone) {
                if hasStress {
                    Text("Stress · 0–3").font(FoodType.sectionTitle)
                    VitalTrace(segments: [read.levels], time: time, stress: true)
                }
                if hasHeart {
                    Text("Heart rate · bpm").font(FoodType.sectionTitle)
                    VitalTrace(segments: [read.heart], time: time)
                }
                Text("Gaps show missing readings or scores. During activity, heart rate may be recorded without a stress score.")
                    .font(FoodType.detail).foregroundStyle(FoodTokens.textSecondary())
            }
            if let personal = read.baselineChoice {
                Button(personal ? "Use day-relative scale" : "Use personal baseline") { send(.changeBaseline) }
                    .frame(minHeight: 44)
            }
            Button("Health monitor") { send(.monitor) }.frame(minHeight: 44)
        }.foregroundStyle(FoodTokens.textPrimary)
    }
}
