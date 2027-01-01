import Foundation
import GooseScreenInterfaces
import SwiftUI

/// Display values cross the presentation boundary without bringing the store or
/// catalog into GooseScreens. Each slot represents one date, including gaps.
public struct MetricHistoryRead: Sendable {
    public struct Slot: Identifiable, Sendable {
        public let id: String
        public let date: String
        public let value: Double?
        public let number: String?
        public let note: String
        public let dose: Bool

        public init(id: String, date: String, value: Double?, number: String?, note: String, dose: Bool) {
            self.id = id
            self.date = date
            self.value = value
            self.number = number
            self.note = note
            self.dose = dose
        }
    }

    public let title, unit, source: String
    public let fixedScale: ClosedRange<Double>?
    public let state: LoadState
    public let slots: [Slot]
    public let days: Int
    public let canAdvance: Bool
    public let mean, delta: String?
    public let band: ClosedRange<Double>?
    public let bandText: String?
    public let highest, lowest: String?
    public let choices: [(id: String, title: String)]
    public let recovery: String?

    public init(title: String, unit: String, source: String, fixedScale: ClosedRange<Double>?, state: LoadState, slots: [Slot],
                days: Int, canAdvance: Bool, mean: String?, delta: String?, band: ClosedRange<Double>?,
                bandText: String?, highest: String?, lowest: String?, choices: [(id: String, title: String)],
                recovery: String?) {
        self.title = title
        self.unit = unit
        self.source = source
        self.fixedScale = fixedScale
        self.state = state
        self.slots = slots
        self.days = days
        self.canAdvance = canAdvance
        self.mean = mean
        self.delta = delta
        self.band = band
        self.bandText = bandText
        self.highest = highest
        self.lowest = lowest
        self.choices = choices
        self.recovery = recovery
    }
}

public enum MetricPageIntent: Sendable {
    case back, previous, next, retry
    case range(Int), day(String), metric(String)
}

public struct MetricPage: View {
    private typealias Style = BehavioursDesign
    private let read: MetricHistoryRead
    private let send: (MetricPageIntent) -> Void
    @State private var showRange = true
    @State private var showDoses = false
    @State private var expanded = false
    @State private var cursor: Int?

    public init(read: MetricHistoryRead, send: @escaping (MetricPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: Style.s24) {
                header
                if read.state == .failed {
                    Button("Couldn’t load readings. Retry") { send(.retry) }
                } else if read.state == .loading {
                    ProgressView("Loading readings")
                } else {
                    hero
                    chart
                    details
                }
            }
            .padding(.horizontal, Style.pageMargin)
            .padding(.bottom, Style.s32)
        }
        .foregroundStyle(Style.textPrimary)
        .background(Style.page)
        .buttonStyle(.plain)
        .onChange(of: read.slots.last?.id) { _ in cursor = nil }
        .onChange(of: read.days) { _ in cursor = nil }
        .onChange(of: read.title) { _ in cursor = nil }
        .accessibilityIdentifier("screen.metricHistory")
    }

    private var header: some View {
        VStack(spacing: Style.s8) {
            HStack {
                Button { send(.back) } label: {
                    Image(systemName: "chevron.left").frame(width: 44, height: 44)
                }.accessibilityLabel("Back").accessibilityIdentifier("metricHistory.back")
                Menu {
                    ForEach(read.choices, id: \.id) { choice in
                        Button(choice.title) { send(.metric(choice.id)) }
                    }
                } label: {
                    Label(read.title, systemImage: "chevron.down").font(.title2).frame(minHeight: 44)
                }.accessibilityIdentifier("metricHistory.metric")
                Spacer()
            }
            HStack {
                Text(read.slots.last?.date ?? "").accessibilityIdentifier("metricHistory.date")
                Spacer()
                Button { send(.previous) } label: {
                    Image(systemName: "chevron.left").frame(width: 44, height: 44)
                }.accessibilityLabel("Previous day").accessibilityIdentifier("metricHistory.previous")
                Button { send(.next) } label: {
                    Image(systemName: "chevron.right").frame(width: 44, height: 44)
                }.disabled(!read.canAdvance).opacity(read.canAdvance ? 1 : 0.35).accessibilityLabel("Next day")
            }.foregroundStyle(Style.textSecondary)
        }
    }

    private var hero: some View {
        VStack(alignment: .leading) {
            ViewThatFits(in: .horizontal) {
                HStack { figure.fixedSize(); Spacer(); comparison.fixedSize() }
                VStack(alignment: .leading) { figure; comparison }
            }
            if let note = read.slots.last?.note, !note.isEmpty {
                Text(note).font(.subheadline).foregroundStyle(Style.textSecondary)
                    .accessibilityIdentifier("metricHistory.note")
            }
        }
    }

    private var figure: some View {
        Group {
            if let number = read.slots.last?.number, number.hasPrefix("-") || number.count > 6 {
                Text(number + " " + read.unit).font(.largeTitle.monospacedDigit())
            } else {
                FoodDotMatrixFigure(text: read.slots.last?.number, unit: read.unit, heightPt: 56)
            }
        }.accessibilityIdentifier("metricHistory.value")
    }

    private var comparison: some View {
        VStack(alignment: .trailing, spacing: Style.s4) {
            if let delta = read.delta {
                Text("vs 7 days")
                Text(delta).font(.title2.weight(.medium)).foregroundStyle(Style.textPrimary)
            }
            if let band = read.bandText { Text("Usual " + band) }
        }.font(.footnote).foregroundStyle(Style.textSecondary)
    }

    private var chart: some View {
        VStack(alignment: .leading, spacing: Style.s8) {
            Text(read.unit).font(.caption)
            GeometryReader { proxy in
                Canvas { context, size in
                    let values = read.slots.compactMap(\.value)
                    let band = showRange ? read.band : nil
                    let floor = read.fixedScale?.lowerBound ?? min(0, values.min() ?? 0, band?.lowerBound ?? 0)
                    let ceiling = read.fixedScale?.upperBound ?? max(0, values.max() ?? 0, band?.upperBound ?? 0)
                    let pitch = size.width / CGFloat(max(1, read.slots.count))
                    func y(_ value: Double) -> CGFloat {
                        size.height - 3 - (size.height - 6) * CGFloat((value - floor) / max(0.001, ceiling - floor))
                    }
                    if let band {
                        for edge in [band.lowerBound, band.upperBound] {
                            context.fill(Path(CGRect(x: 0, y: y(edge), width: size.width, height: 1)), with: .color(Style.line))
                        }
                    }
                    for (index, slot) in read.slots.enumerated() {
                        let x = (CGFloat(index) + 0.5) * pitch
                        if let value = slot.value {
                            let width = min(12, pitch * 0.63)
                            let rect = CGRect(x: x - width / 2, y: min(y(value), y(0)) - 1,
                                              width: width, height: max(2, abs(y(value) - y(0))))
                            context.fill(Path(roundedRect: rect, cornerRadius: 2),
                                         with: .color(Style.textPrimary.opacity(index == (cursor ?? read.slots.count - 1) ? 1 : 0.48)))
                        } else {
                            var hatch = Path()
                            for top in stride(from: CGFloat.zero, to: size.height, by: 9) {
                                hatch.move(to: CGPoint(x: x - pitch / 2, y: top + 6))
                                hatch.addLine(to: CGPoint(x: x + pitch / 2, y: top))
                            }
                            context.stroke(hatch, with: .color(Style.pressed))
                        }
                        if showDoses && slot.dose {
                            context.fill(Path(ellipseIn: CGRect(x: x - 2, y: 0, width: 4, height: 4)), with: .color(Style.good))
                        }
                    }
                }
                .clipped()
                .contentShape(Rectangle())
                .simultaneousGesture(DragGesture(minimumDistance: 0).onChanged { gesture in
                    guard proxy.size.width > 0, !read.slots.isEmpty else { return }
                    let fraction = gesture.location.x / proxy.size.width
                    cursor = min(read.slots.count - 1, max(0, Int(fraction * CGFloat(read.slots.count))))
                })
            }.frame(height: 192).accessibilityHidden(true)
            if let cursor, read.slots.indices.contains(cursor) {
                let slot = read.slots[cursor]
                Button {
                    send(.day(slot.id))
                } label: {
                    HStack {
                        Text(slot.date)
                        Spacer()
                        Text(slot.number.map { $0 + " " + read.unit } ?? "No reading")
                        Image(systemName: "chevron.right")
                    }.frame(minHeight: 44)
                }.accessibilityIdentifier("metricHistory.cursor")
            }
            HStack {
                Text(read.slots.first?.date ?? "")
                Spacer()
                Text(read.slots.last?.date ?? "").foregroundStyle(Style.textPrimary)
            }.font(.caption)
            HStack {
                ForEach(read.days == 21 ? [7, 14, 21, 30, 90] : [7, 14, 30, 90], id: \.self) { days in
                    Button { send(.range(days)) } label: {
                        Text("\(days) days").frame(maxWidth: .infinity, minHeight: 44)
                            .overlay(alignment: .bottom) {
                                if read.days == days { Rectangle().frame(height: 2) }
                            }
                    }.foregroundStyle(read.days == days ? Style.textPrimary : Style.textSecondary)
                        .accessibilityIdentifier("metricHistory.range.\(days)")
                }
            }
            Text("\(recorded.count) recorded" + (read.mean.map { ", average " + $0 } ?? ""))
                .font(.footnote).accessibilityIdentifier("metricHistory.count")
        }.foregroundStyle(Style.textSecondary)
    }

    private var recorded: [MetricHistoryRead.Slot] { read.slots.filter { $0.number != nil } }

    @ViewBuilder private var details: some View {
        Text("In these \(read.days) days").font(.title3.bold())
        if let high = recorded.first(where: { $0.id == read.highest }) { row(high, title: "Highest") }
        if let low = recorded.first(where: { $0.id == read.lowest }) { row(low, title: "Lowest") }
        let gaps = read.slots.filter { $0.number == nil }
        if !gaps.isEmpty {
            Text("No reading on \(gaps.count) days").foregroundStyle(Style.textSecondary)
        }
        if !recorded.isEmpty {
            Text("Readings").font(.title3.bold())
            ForEach(Array(recorded.reversed().prefix(expanded ? recorded.count : 3))) { slot in row(slot) }
            if recorded.count > 3 {
                Button(expanded ? "Show fewer" : "All readings (\(recorded.count))") { expanded.toggle() }
                    .frame(minHeight: 44)
            }
            Text("Show in the plot").font(.title3.bold())
            if read.band != nil { Toggle("Usual range", isOn: $showRange) }
            Toggle("Doses", isOn: $showDoses)
            Text("Related").font(.title3.bold())
            if let recovery = read.recovery {
                Button("Recovery   " + recovery) { send(.metric("my-whoop:recovery")) }.frame(minHeight: 44)
            }
        }
        VStack(alignment: .leading, spacing: Style.s4) {
            Text("Where this came from")
            Text(read.source).font(.subheadline).foregroundStyle(Style.textSecondary)
                .accessibilityIdentifier("metricHistory.source")
        }
    }

    private func row(_ slot: MetricHistoryRead.Slot, title: String? = nil) -> some View {
        Button { send(.day(slot.id)) } label: {
            HStack {
                VStack(alignment: .leading, spacing: Style.s4) {
                    Text(title ?? slot.date)
                    Text(title == nil ? slot.note : slot.date).font(.footnote).foregroundStyle(Style.textSecondary)
                }
                Spacer()
                Text((slot.number ?? "—") + " " + read.unit).monospacedDigit()
                Image(systemName: "chevron.right").foregroundStyle(Style.textTertiary)
            }.frame(minHeight: 48)
        }
    }
}
