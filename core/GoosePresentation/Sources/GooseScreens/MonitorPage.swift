import SwiftUI

/// The shell owns navigation, scrolling and the clock. No store or transport is
/// reachable from these value-only rows.
public struct VitalLine: Identifiable, Sendable {
    public let id: String
    let title: String
    let value: String
    let detail: String
    let metric: String?
    let track: [Double]
    let inside: Bool?
    let better: Bool

    public init(id: String, title: String, value: String, detail: String, metric: String? = nil,
                inside: Bool? = nil, better: Bool = false, track: [Double] = []) {
        self.id = id
        self.title = title
        self.value = value
        self.detail = detail
        self.metric = metric
        self.inside = inside
        self.better = better
        self.track = track
    }
}

struct VitalRow: View {
    let line: VitalLine
    var open: ((String) -> Void)?

    var body: some View {
        if let key = line.metric, let open {
            Button { open(key) } label: { content }
                .buttonStyle(.plain)
                .accessibilityIdentifier("healthMonitor.row.\(line.id)")
        } else {
            content
        }
    }

    private var content: some View {
        VStack(alignment: .leading, spacing: 8) {
            ViewThatFits(in: .horizontal) {
                HStack { title.fixedSize() ; Spacer() ; value.fixedSize() }
                VStack(alignment: .leading) { title ; value }
            }
            if line.track.count == 3 {
                Canvas { context, size in
                    let x = line.track.map { CGFloat($0) * size.width }
                    context.fill(Path(roundedRect: CGRect(x: 0, y: 7, width: size.width, height: 2), cornerRadius: 1),
                                 with: .color(FoodTokens.line()))
                    context.fill(Path(roundedRect: CGRect(x: x[0], y: 5, width: max(2, x[1] - x[0]), height: 6), cornerRadius: 3),
                                 with: .color(FoodTokens.good.opacity(0.55)))
                    context.fill(Path(roundedRect: CGRect(x: x[2] - 1.5, y: 0, width: 3, height: 16), cornerRadius: 1.5),
                                 with: .color(FoodTokens.textPrimary))
                }.frame(height: 16).accessibilityHidden(true)
            }
            if !line.detail.isEmpty {
                Text(line.detail).font(FoodType.detail).foregroundStyle(FoodTokens.textSecondary())
            }
            Divider().padding(.top, 8)
        }
        .padding(.top, 12)
        .contentShape(Rectangle())
    }

    private var title: some View { Text(line.title).font(FoodType.rowTitle) }
    private var value: some View {
        HStack {
            Text(line.value).font(FoodType.value)
                .foregroundStyle(line.inside == false ? FoodTokens.middle : FoodTokens.textPrimary)
                .accessibilityIdentifier("healthMonitor.value.\(line.id)")
            if line.metric != nil && open != nil {
                Image(systemName: "chevron.right").font(.caption).foregroundStyle(FoodTokens.textTertiary())
            }
        }
    }
}

public struct HealthMonitorRead: Sendable {
    let rows: [VitalLine]
    let source: String
    let sample: Bool
    public init(rows: [VitalLine], source: String, sample: Bool) {
        self.rows = rows
        self.source = source
        self.sample = sample
    }
}

public enum MonitorPageIntent { case metric(String), stress, live, ecg, bloodwork, backup, levels }

public struct MonitorPage: View {
    let read: HealthMonitorRead
    let send: (MonitorPageIntent) -> Void
    public init(read: HealthMonitorRead, send: @escaping (MonitorPageIntent) -> Void) {
        self.read = read
        self.send = send
    }

    public var body: some View {
        let measured = read.rows.compactMap(\.inside)
        let better = read.rows.filter(\.better)
        VStack(alignment: .leading, spacing: 12) {
            Text(read.source).font(FoodType.body).foregroundStyle(FoodTokens.textSecondary())
            Text(better.isEmpty ? "In range" : "In range or better").font(FoodType.body)
            if measured.isEmpty {
                Text("No measurements with a range yet").font(FoodType.rowTitle)
            } else {
                FoodDotMatrixFigure(text: String(measured.filter { $0 }.count),
                                    unit: "of \(measured.count) assessed", heightPt: 56)
            }
            if !better.isEmpty {
                Text("Better than usual · " + better.map(\.title).joined(separator: ", ")).font(FoodType.detail)
            }
            Text("Vitals").font(FoodType.sectionTitle).padding(.top)
            if read.rows.contains(where: { $0.track.count == 3 }) {
                Text("Bar = range · Marker = reading")
                    .font(FoodType.detail).foregroundStyle(FoodTokens.textSecondary())
            }
            VStack(spacing: 0) {
                ForEach(read.rows) { line in VitalRow(line: line) { send(.metric($0)) } }
            }
            Text("Your heart").font(FoodType.sectionTitle).padding(.top)
            link("Live heart rate", .live)
            link("Stress", .stress)
            link("ECG recordings", .ecg)
            Text("Related").font(FoodType.sectionTitle).padding(.top)
            link("Blood markers", .bloodwork)
            link("Levels against measurements", .levels)
            if read.sample {
                Text("Live capture and export are unavailable in Sample.").font(FoodType.detail)
            } else {
                link("Backup", .backup)
            }
        }.foregroundStyle(FoodTokens.textPrimary)
    }

    private func link(_ label: String, _ intent: MonitorPageIntent) -> some View {
        Button { send(intent) } label: {
            HStack { Text(label).font(FoodType.rowTitle) ; Spacer() ; Image(systemName: "chevron.right").font(.caption) }
                .frame(minHeight: 44).contentShape(Rectangle())
        }.buttonStyle(.plain)
    }
}
