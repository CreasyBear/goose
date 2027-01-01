import SwiftUI

public struct DoseWeekRead: Sendable {
    let days: Int
    let outcomes: TrendPlot
    let rows: [TrendFact]
    let doses: [TrendFact]
    public init(days: Int, outcomes: TrendPlot, rows: [TrendFact], doses: [TrendFact]) {
        self.days = days
        self.outcomes = outcomes
        self.rows = rows
        self.doses = doses
    }
}

public enum DoseWeekPageIntent { case window(Int), measurement, levels }

public struct DoseWeekPage: View {
    let read: DoseWeekRead
    let send: (DoseWeekPageIntent) -> Void
    public init(read: DoseWeekRead, send: @escaping (DoseWeekPageIntent) -> Void) { self.read = read; self.send = send }
    public var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TrendOptions(days: [7, 30], selected: read.days) { send(.window($0)) }
            TrendStrip(plot: read.outcomes)
            TrendLink(title: "Change measurement") { send(.measurement) }
            TrendFacts(rows: read.rows)
            Text("Logged doses · \(read.doses.count)").font(.headline)
            TrendFacts(rows: read.doses)
            TrendLink(title: "Levels against measurements  ›") { send(.levels) }
        }
    }
}
