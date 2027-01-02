import SwiftUI

public enum DeltasPageIntent { case window(Int) }

public struct DeltasPage: View {
    let read: NightComparisonRead
    let send: (DeltasPageIntent) -> Void
    public init(read: NightComparisonRead, send: @escaping (DeltasPageIntent) -> Void) { self.read = read; self.send = send }
    public var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TrendOptions(days: [7, 30], selected: read.days) { send(.window($0)) }
            Text(read.days == 7 ? "Last 7 days against the previous 30" : "Last 30 days against the previous 90").font(.headline)
            TrendFacts(rows: read.rows)
            Text("Rest, sick and unfinished days are left out.").font(.caption).foregroundStyle(.secondary)
        }
    }
}
