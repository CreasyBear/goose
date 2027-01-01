import SwiftUI

public struct ExposureRead: Sendable {
    let days: Int
    let current: String?
    let options: [TrendChoice]
    let plots: [TrendPlot]
    let comparison: [TrendFact]
    public init(days: Int, current: String?, options: [TrendChoice], plots: [TrendPlot], comparison: [TrendFact]) {
        self.days = days
        self.current = current
        self.options = options
        self.plots = plots
        self.comparison = comparison
    }
}

public enum LevelsPageIntent { case window(Int), compound(String), measurement, aligned, week }

public struct LevelsPage: View {
    let read: ExposureRead
    let send: (LevelsPageIntent) -> Void
    public init(read: ExposureRead, send: @escaping (LevelsPageIntent) -> Void) { self.read = read; self.send = send }
    public var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TrendOptions(days: [30, 90], selected: read.days) { send(.window($0)) }
            if read.plots.isEmpty { Text("No estimated levels for this window") }
            ForEach(read.plots.indices, id: \.self) { TrendStrip(plot: read.plots[$0]) }
            CompoundChoices(options: read.options, current: read.current) { send(.compound($0)) }
            Text("Before the first dose and the last 14 days").font(.headline)
            TrendFacts(rows: read.comparison)
            Text("Timing alone cannot show a cause.").font(.caption).foregroundStyle(.secondary)
            TrendLink(title: "Change measurement") { send(.measurement) }
            Text("Related").font(.headline)
            TrendLink(title: "Aligned nights  ›") { send(.aligned) }
            TrendLink(title: "Nights after doses  ›") { send(.week) }
        }
    }
}
