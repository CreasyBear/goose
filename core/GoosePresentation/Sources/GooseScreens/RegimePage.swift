import SwiftUI

public enum RegimePageIntent { case window(Int) }

public struct RegimePage: View {
    let read: NightComparisonRead
    let send: (RegimePageIntent) -> Void
    public init(read: NightComparisonRead, send: @escaping (RegimePageIntent) -> Void) { self.read = read; self.send = send }
    public var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TrendOptions(days: [21, 90], selected: read.days) { send(.window($0)) }
            ForEach(read.plots.indices, id: \.self) { TrendStrip(plot: read.plots[$0]) }
            Text("The step").font(.headline)
            TrendFacts(rows: read.rows)
            Text("A change in level cannot establish a cause.").font(.caption).foregroundStyle(.secondary)
        }
    }
}
