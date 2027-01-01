import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces
#if canImport(UIKit)
import UIKit
import UIKit.UIGestureRecognizerSubclass
#endif

/// Values are in the lane's stated unit. A missing day keeps its horizontal position.
public struct TrendPlot: Sendable {
    /// Index on the uncompressed axis, independent of any user selection.
    public struct Guide: Sendable {
        public let index: Int
        public let label: String
        public init(index: Int, label: String) {
            self.index = index
            self.label = label
        }
    }

    public let title: String
    public let unit: String
    public let values: [Double?]
    public let line: [Double?]
    public let labels: [String]
    public let note: String
    public let tint: Color
    public let guides: [Guide]
    public init(_ title: String, unit: String, values: [Double?], line: [Double?] = [],
                labels: [String] = [], note: String = "", tint: Color = .white, guides: [Guide] = []) {
        self.title = title
        self.unit = unit
        self.values = values.map { $0?.isFinite == true ? $0 : nil }
        self.line = line.map { $0?.isFinite == true ? $0 : nil }
        self.labels = labels
        self.note = note
        self.tint = tint
        self.guides = guides.filter { values.indices.contains($0.index) }.sorted { $0.index < $1.index }
    }
}

public struct TrendChoice: Sendable {
    public let id: String
    public let name: String
    public init(_ id: String, _ name: String) { self.id = id; self.name = name }
}

public struct TrendFact: Sendable {
    let title: String
    let value: String
    let note: String
    public init(_ title: String, _ value: String, note: String = "") {
        self.title = title
        self.value = value
        self.note = note
    }
}

struct TrendFacts: View {
    let rows: [TrendFact]
    var body: some View {
        ForEach(rows.indices, id: \.self) { i in
            let row = rows[i]
            Divider()
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text(row.title)
                    if !row.note.isEmpty { Text(row.note).font(.caption).foregroundStyle(.secondary) }
                }
                Spacer()
                Text(row.value).monospacedDigit()
            }.padding(.vertical, 6).accessibilityElement(children: .combine)
        }
    }
}

struct TrendOptions: View {
    let days: [Int]
    let selected: Int
    var identifier = "trends.window"
    let choose: (Int) -> Void
    var body: some View {
        HStack(spacing: BehavioursDesign.s20) {
            ForEach(days, id: \.self) { day in
                Button { choose(day) } label: {
                    Text("\(day) days").font(.subheadline).frame(minHeight: BehavioursDesign.minTapTarget)
                        .foregroundStyle(day == selected ? Color.primary : Color.secondary)
                        .overlay(alignment: .bottom) { if day == selected { Rectangle().frame(height: 2) } }
                        .contentShape(Rectangle())
                }.buttonStyle(.plain).accessibilityAddTraits(day == selected ? .isSelected : [])
                    .accessibilityIdentifier("\(identifier).\(day)")
            }
        }
    }
}

struct TrendLink: View {
    let title: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title)
                .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget, alignment: .leading)
                .contentShape(Rectangle())
        }
    }
}

#if canImport(UIKit)
/// The marker supplies coordinates only. The page receives the touch directly, even
/// when its scroll view delays forwarding touches to content. One recognizer owns
/// the shared axis and decides between a tap, a horizontal scrub and page scrolling.
private struct TrendTouch: UIViewRepresentable {
    let onPoint: (CGFloat, Bool) -> Void
    let trace: ((String) -> Void)?

    func makeUIView(context: Context) -> Region {
        let region = Region(frame: .zero)
        region.isUserInteractionEnabled = false
        region.stroke.delegate = region
        region.stroke.delaysTouchesBegan = false
        region.stroke.delaysTouchesEnded = false
        region.stroke.cancelsTouchesInView = false
        return region
    }

    func updateUIView(_ region: Region, context: Context) {
        region.stroke.onPoint = onPoint
        region.stroke.trace = trace
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: Region, context: Context) -> CGSize? {
        proposal.replacingUnspecifiedDimensions()
    }

    static func dismantleUIView(_ region: Region, coordinator: ()) {
        region.detach()
    }

    final class Region: UIView, UIGestureRecognizerDelegate {
        let stroke = Stroke(target: nil, action: nil)

        override func didMoveToWindow() {
            super.didMoveToWindow()
            detach()
            guard window != nil else { return }
            var ancestor = superview
            while let view = ancestor {
                if let scroll = view as? UIScrollView {
                    scroll.addGestureRecognizer(stroke)
                    return
                }
                ancestor = view.superview
            }
        }

        func detach() { stroke.view?.removeGestureRecognizer(stroke) }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
            guard window != nil, bounds.width > 0, bounds.contains(touch.location(in: self)),
                  let scroll = gestureRecognizer.view as? UIScrollView, !scroll.isDecelerating else { return false }
            stroke.region = self
            return true
        }

        // Only the owning page's pan waits, and only until the first six points of movement.
        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                               shouldBeRequiredToFailBy other: UIGestureRecognizer) -> Bool {
            other === (gestureRecognizer.view as? UIScrollView)?.panGestureRecognizer
        }
    }

    final class Stroke: UIGestureRecognizer {
        weak var region: Region?
        var onPoint: ((CGFloat, Bool) -> Void)?
        var trace: ((String) -> Void)?
        private var origin: CGPoint?
        private var sequenceNumber = 0
        private var moves = 0

        override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
            guard origin == nil, touches.count == 1, let touch = touches.first else {
                state = state == .possible ? .failed : .cancelled
                return
            }
            sequenceNumber += 1
            origin = touch.location(in: nil)
            trace?("#\(sequenceNumber) down")
        }

        override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent) {
            moves += 1
            track(touches.first, released: false)
        }

        override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent) {
            track(touches.first, released: true)
        }

        override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent) {
            trace?("#\(sequenceNumber) cancelled after \(moves) moves")
            state = state == .possible ? .failed : .cancelled
        }

        override func reset() {
            super.reset()
            origin = nil
            moves = 0
        }

        private func track(_ touch: UITouch?, released: Bool) {
            guard let touch, let origin, let region, region.bounds.width > 0 else { return }
            // Use window displacement to lock direction once. The chart itself can move.
            let point = touch.location(in: nil)
            let dx = abs(point.x - origin.x), dy = abs(point.y - origin.y)
            let fraction = touch.location(in: region).x / region.bounds.width
            if state == .possible {
                if max(dx, dy) < 6 {
                    guard released else { return }
                    state = .recognized
                    onPoint?(fraction, true)
                    trace?("#\(sequenceNumber) tap")
                    return
                }
                guard dx > dy else {
                    state = .failed
                    trace?("#\(sequenceNumber) yielded to page pan")
                    return
                }
                state = .began
                trace?("#\(sequenceNumber) scrubbing")
            } else if state == .began || state == .changed {
                state = .changed
            } else { return }
            // A release is a final sample, never a second tap on the selected date.
            onPoint?(fraction, false)
            if released {
                state = .ended
                trace?("#\(sequenceNumber) released at \(Int((fraction * 100).rounded()))% after \(moves) moves")
            }
        }
    }
}
#endif

struct CompoundChoices: View {
    let options: [TrendChoice]
    let current: String?
    let choose: (String) -> Void
    var body: some View {
        if !options.isEmpty {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack {
                    ForEach(options, id: \.id) { item in
                        Button(item.name) { choose(item.id) }
                            .buttonStyle(.bordered).buttonBorderShape(.capsule)
                            .overlay { if item.id == current { Capsule().stroke(.primary) } }
                            .accessibilityAddTraits(item.id == current ? .isSelected : [])
                            .accessibilityIdentifier("trends.overlay.\(item.id)")
                    }
                }.padding(2)
            }
        }
    }
}

/// Give each caption its natural height. Clamp its centre at the edges without moving the guide.
private struct GuideCaptionLayout: Layout {
    let fraction: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width.flatMap { $0.isFinite ? $0 : nil }
        let size = subviews[0].sizeThatFits(.init(width: width, height: nil))
        return CGSize(width: width ?? size.width, height: size.height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let size = subviews[0].sizeThatFits(.init(width: bounds.width, height: nil))
        let x = min(max(0, bounds.width * fraction - size.width / 2), max(0, bounds.width - size.width))
        subviews[0].place(at: CGPoint(x: bounds.minX + x, y: bounds.minY), anchor: .topLeading,
                          proposal: ProposedViewSize(size))
    }
}

struct TrendStrip: View {
    let plot: TrendPlot
    var index: Int?
    var axis: [String] = []
    var select: ((Int?) -> Void)?
    private var count: Int { axis.isEmpty ? plot.values.count : axis.count }

    var body: some View {
        let i = index ?? count - 1
        let value = plot.values.indices.contains(i) ? plot.values[i] : nil
        let label = plot.labels.indices.contains(i) ? plot.labels[i] : value.map {
            $0.formatted(.number.precision(.fractionLength(0...2))) + " " + plot.unit
        } ?? "—"
        VStack(alignment: .leading, spacing: 4) {
            HStack { Text(plot.title); Spacer(); Text(label).monospacedDigit() }
            if plot.values.contains(where: { $0 != nil }) {
                ForEach(plot.guides.indices, id: \.self) { k in
                    let guide = plot.guides[k]
                    GuideCaptionLayout(fraction: CGFloat(guide.index) / CGFloat(max(1, plot.values.count - 1))) {
                        Text(guide.label).font(.caption).monospacedDigit()
                    }
                }
                Group {
                    Canvas { context, size in
                        let samples = (plot.values + plot.line).compactMap { $0 }
                        guard let low = samples.min(), let high = samples.max() else { return }
                        let step = size.width / CGFloat(max(1, plot.values.count - 1))
                        for guide in plot.guides {
                            let x = CGFloat(guide.index) * step
                            var rule = Path()
                            rule.move(to: CGPoint(x: x, y: 0))
                            rule.addLine(to: CGPoint(x: x, y: size.height))
                            context.stroke(rule, with: .color(.primary.opacity(0.7)),
                                           style: StrokeStyle(lineWidth: 1, dash: [3, 3]))
                        }
                        func point(_ k: Int, _ v: Double) -> CGPoint {
                            let y = high == low ? 0.5 : (high - v) / (high - low)
                            return CGPoint(x: CGFloat(k) * step, y: 4 + CGFloat(y) * (size.height - 8))
                        }
                        var path = Path()
                        var connected = false
                        for (k, raw) in plot.values.enumerated() {
                            guard let raw else { connected = false; continue }
                            let pt = point(k, raw)
                            context.fill(Path(ellipseIn: CGRect(x: pt.x - 1.7, y: pt.y - 1.7, width: 3.4, height: 3.4)),
                                         with: .color(plot.tint.opacity(0.7)))
                            guard plot.line.indices.contains(k), let mean = plot.line[k] else { connected = false; continue }
                            let p = point(k, mean)
                            if connected { path.addLine(to: p) } else { path.move(to: p) }
                            connected = true
                        }
                        context.stroke(path, with: .color(plot.tint.opacity(0.17)), lineWidth: 7)
                        context.stroke(path, with: .color(plot.tint), lineWidth: 1.8)
                        if let index {
                            let x = CGFloat(index) * step
                            context.fill(Path(CGRect(x: x, y: 0, width: 1, height: size.height)), with: .color(.primary))
                        }
                    }
                    .allowsHitTesting(false)
                }.frame(height: 46)
            }
            if !plot.note.isEmpty { Text(plot.note).font(.caption).foregroundStyle(.secondary) }
        }.padding(.vertical, 6)
            #if !canImport(UIKit)
            .overlay {
                if let select {
                    GeometryReader { geo in
                        Color.clear.contentShape(Rectangle())
                            .onTapGesture { point in
                                let next = trendPosition(point.x / max(1, geo.size.width), count: count)
                                select(index == next ? nil : next)
                            }
                            .simultaneousGesture(DragGesture(minimumDistance: 12).onChanged { drag in
                                if abs(drag.translation.width) > abs(drag.translation.height) {
                                    select(trendPosition(drag.location.x / max(1, geo.size.width), count: count))
                                }
                            })
                    }
                }
            }
            #endif
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(plot.title)
            .accessibilityValue(([axis.indices.contains(i) ? axis[i] : "", label] + plot.guides.map(\.label) + [plot.note])
                .filter { !$0.isEmpty }.joined(separator: ", "))
    }

}

private func trendPosition(_ fraction: CGFloat, count: Int) -> Int {
    Int((max(0, min(1, fraction)) * CGFloat(max(0, count - 1))).rounded())
}

public struct TrendsRead: Sendable {
    let days: Int
    let axis: [String]
    let plots: [TrendPlot]
    let options: [TrendChoice]
    let current: String?
    let index: Int?
    let changes: String
    public init(days: Int, axis: [String], plots: [TrendPlot], options: [TrendChoice], current: String?,
                index: Int?, changes: String) {
        self.days = days
        self.axis = axis
        self.plots = plots
        self.options = options
        self.current = current
        self.index = index
        self.changes = changes
    }
}

public enum TrendsPageIntent { case window(Int), compound(String), scrub(Int?), changes, deltas, levels, metric(Int) }

public struct TrendsPage: View {
    let read: TrendsRead
    let send: (TrendsPageIntent) -> Void
    private let accessoryInset: CGFloat = 2
    #if DEBUG && canImport(UIKit)
    @State private var lastStroke = "No chart touch"
    private static let traceTouches = ProcessInfo.processInfo.arguments.contains("-GOOSE_UITEST_TRENDS_TOUCH")
    #endif

    private var trace: ((String) -> Void)? {
        #if DEBUG && canImport(UIKit)
        if Self.traceTouches {
            return { event in
                lastStroke = "\(event), prior index \(read.index.map(String.init) ?? "none")"
            }
        }
        #endif
        return nil
    }
    public init(read: TrendsRead, send: @escaping (TrendsPageIntent) -> Void) { self.read = read; self.send = send }
    public var body: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s8) {
            Text("Exposure × physiology").font(.headline)
            TrendOptions(days: [21, 90], selected: read.days) { send(.window($0)) }
            VStack(spacing: 0) {
                ForEach(read.plots.indices, id: \.self) { i in
                    Divider()
                    TrendStrip(plot: read.plots[i], index: read.index, axis: read.axis) { send(.scrub($0)) }
                        .accessibilityIdentifier("trends.plot.\(i)")
                        .accessibilityAdjustableAction { direction in
                            let current = read.index ?? read.axis.count - 1
                            let next = current + (direction == .increment ? 1 : -1)
                            if read.axis.indices.contains(next) { send(.scrub(next)) }
                        }
                        .padding(.trailing, BehavioursDesign.minTapTarget)
                        .overlay(alignment: .topTrailing) {
                            Button { send(.metric(i)) } label: {
                                Image(systemName: "chevron.right").font(.caption)
                                    .frame(width: BehavioursDesign.minTapTarget, height: BehavioursDesign.minTapTarget)
                                    .contentShape(Rectangle())
                            }.accessibilityLabel("Open " + read.plots[i].title)
                        }.padding(.trailing, accessoryInset)
                }
            }
            #if canImport(UIKit)
            .background {
                TrendTouch(onPoint: { fraction, tap in
                    guard !read.axis.isEmpty else { return }
                    let day = trendPosition(fraction, count: read.axis.count)
                    send(.scrub(tap && day == read.index ? nil : day))
                }, trace: trace)
                .padding(.trailing, BehavioursDesign.minTapTarget + accessoryInset)
                .allowsHitTesting(false)
                .accessibilityHidden(true)
            }
            #endif
            .accessibilityElement(children: .contain).accessibilityIdentifier("trends.chart")
            #if DEBUG && canImport(UIKit)
            .accessibilityValue(Self.traceTouches ? "\(lastStroke), current index \(read.index.map(String.init) ?? "none")" : "")
            #endif
            HStack {
                Text(read.axis.first ?? "")
                Spacer()
                if let i = read.index, read.axis.indices.contains(i) { Text(read.axis[i]).bold() }
                Spacer()
                Text(read.axis.last ?? "")
            }.font(.caption)
            Text("• Each day     ━ 7-day average     Gaps have no reading").font(.caption).foregroundStyle(.secondary)
            CompoundChoices(options: read.options, current: read.current) { send(.compound($0)) }
            TrendLink(title: "Levels against measurements") { send(.levels) }
            Text("What moved").font(.headline).padding(.top, 12)
            Button { send(.changes) } label: {
                VStack(spacing: 0) {
                    TrendFacts(rows: [.init("Changes", "›", note: read.changes)])
                }
                .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                .contentShape(Rectangle())
            }.buttonStyle(.plain).accessibilityIdentifier("trends.regime.open")
            TrendLink(title: "7-day and 30-day changes  ›") { send(.deltas) }
        }
    }
}
