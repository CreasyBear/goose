import SwiftUI

public struct NightComparisonRead: Sendable {
    let days: Int
    let plots: [TrendPlot]
    let rows: [TrendFact]
    let options: [TrendChoice]
    let current: String?
    public init(days: Int, plots: [TrendPlot], rows: [TrendFact], options: [TrendChoice] = [], current: String? = nil) {
        self.days = days
        self.plots = plots
        self.rows = rows
        self.options = options
        self.current = current
    }
}

public enum AlignedNightsPageIntent { case window(Int), compound(String), measurement }

public struct AlignedNightsPage: View {
    let read: NightComparisonRead
    let send: (AlignedNightsPageIntent) -> Void
    public init(read: NightComparisonRead, send: @escaping (AlignedNightsPageIntent) -> Void) { self.read = read; self.send = send }
    public var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TrendOptions(days: [21, 90], selected: read.days, identifier: "alignedNights.window") { send(.window($0)) }
            ForEach(read.plots.indices, id: \.self) { TrendStrip(plot: read.plots[$0]) }
            CompoundChoices(options: read.options, current: read.current) { send(.compound($0)) }
            Text("What it shows").font(.headline)
            TrendFacts(rows: read.rows)
            Text("Timing alone cannot show a cause.").font(.caption).foregroundStyle(.secondary)
            TrendLink(title: "Change measurement") { send(.measurement) }
        }
    }
}
