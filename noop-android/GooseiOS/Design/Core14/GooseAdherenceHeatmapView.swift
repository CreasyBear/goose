import GooseAppState
import SwiftUI

/// 7×13 9-state adherence heatmap grid (`91` cells) with compact legend.
/// Pure presentation primitive — zero DB imports, zero raw hex literals.
///
/// Frozen: no fixes and no new callers. A month of doses is `GooseMonth`. This goes with its last caller.
public enum GooseAdherenceCellState: String, CaseIterable, Sendable {
    case complete
    case restored
    case partial
    case missed
    case skipped
    case cycleOff
    case washout
    case gap
    case future

    public var shortLabel: String {
        switch self {
        case .complete: "COMP"
        case .restored: "REST"
        case .partial: "PART"
        case .missed: "MISS"
        case .skipped: "SKIP"
        case .cycleOff: "OFF"
        case .washout: "WASH"
        case .gap: "GAP"
        case .future: "FUT"
        }
    }

    func fillColor(_ theme: GooseSwiftUITheme) -> Color {
        switch self {
        case .complete: theme.core21Color(.recoveryMint)
        case .restored: theme.core21Color(.oxygenBpc)
        case .partial: theme.core21Color(.indexYellow)
        case .missed: theme.core21Color(.dangerRose)
        case .skipped: theme.inkTertiary.opacity(0.42)
        case .cycleOff: theme.core21Color(.caffeineAmber, opacity: 0.30)
        case .washout: theme.core21Color(.sleepPeriwinkle, opacity: 0.30)
        case .gap: theme.core21Color(.inkTertiary, opacity: 0.18)
        case .future: Color.white.opacity(0.06)
        }
    }

    func legendColor(_ theme: GooseSwiftUITheme) -> Color {
        switch self {
        case .cycleOff: theme.core21Color(.caffeineAmber, opacity: 0.55)
        case .washout: theme.core21Color(.sleepPeriwinkle, opacity: 0.55)
        case .gap: theme.core21Color(.inkTertiary, opacity: 0.45)
        case .future: Color.white.opacity(0.18)
        default: fillColor(theme)
        }
    }
}

public struct GooseAdherenceHeatmapSpec: Sendable, Equatable {
    public let columns: Int
    public let rows: Int
    /// Column-major order (`column * rows + row`). Missing trailing entries render as `.future`.
    public let states: [GooseAdherenceCellState]
    public let showsLegend: Bool
    public let spoken: String

    public init(
        columns: Int = 13,
        rows: Int = 7,
        states: [GooseAdherenceCellState],
        showsLegend: Bool = true,
        spoken: String = "90 day adherence heatmap"
    ) {
        self.columns = max(1, columns)
        self.rows = max(1, rows)
        self.states = states
        self.showsLegend = showsLegend
        self.spoken = spoken
    }

    public func state(column: Int, row: Int) -> GooseAdherenceCellState {
        let index = column * rows + row
        return states.indices.contains(index) ? states[index] : .future
    }
}

public struct GooseAdherenceHeatmapView: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let spec: GooseAdherenceHeatmapSpec
    private let cellSize: CGFloat
    private let spacing: CGFloat
    private let selectedIndex: Int?
    private let onSelectIndex: ((Int) -> Void)?

    public init(
        spec: GooseAdherenceHeatmapSpec,
        cellSize: CGFloat = 12,
        spacing: CGFloat = 3,
        selectedIndex: Int? = nil,
        onSelectIndex: ((Int) -> Void)? = nil
    ) {
        self.spec = spec
        self.cellSize = cellSize
        self.spacing = spacing
        self.selectedIndex = selectedIndex
        self.onSelectIndex = onSelectIndex
    }

    public var body: some View {
        let width = CGFloat(spec.columns) * (cellSize + spacing) - spacing
        let height = CGFloat(spec.rows) * (cellSize + spacing) - spacing
        VStack(alignment: .leading, spacing: 8) {
            Canvas { context, _ in
                for col in 0..<spec.columns {
                    for row in 0..<spec.rows {
                        let st = spec.state(column: col, row: row)
                        let rect = CGRect(
                            x: CGFloat(col) * (cellSize + spacing),
                            y: CGFloat(row) * (cellSize + spacing),
                            width: cellSize,
                            height: cellSize
                        )
                        let path = Path(roundedRect: rect, cornerRadius: 3, style: .continuous)
                        context.fill(path, with: .color(st.fillColor(theme)))
                        let idx = col * spec.rows + row
                        if selectedIndex == idx {
                            context.stroke(path, with: .color(theme.inkPrimary), lineWidth: 1.5)
                        } else if st == .gap {
                            context.stroke(path, with: .color(theme.core21Color(.neutralSilver, opacity: 0.45)),
                                           style: StrokeStyle(lineWidth: 0.8, dash: [2, 2]))
                        }
                    }
                }
            }
            .frame(width: width, height: height)
            .contentShape(Rectangle())
            .gesture(
                SpatialTapGesture().onEnded { value in
                    guard let onSelectIndex else { return }
                    let step = cellSize + spacing
                    let col = Int(value.location.x / step)
                    let row = Int(value.location.y / step)
                    guard (0..<spec.columns).contains(col), (0..<spec.rows).contains(row) else { return }
                    let idx = col * spec.rows + row
                    if spec.states.indices.contains(idx) { onSelectIndex(idx) }
                },
                including: onSelectIndex == nil ? .none : .all
            )

            if spec.showsLegend {
                legend
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(spec.spoken)
    }

    private var legend: some View {
        let items = GooseAdherenceCellState.allCases
        return ViewThatFits(in: .horizontal) {
            HStack(spacing: 6) {
                ForEach(items, id: \.self) { st in
                    legendChip(st)
                }
            }
            LazyVGrid(
                columns: [GridItem(.adaptive(minimum: 42), spacing: 6, alignment: .leading)],
                alignment: .leading,
                spacing: 4
            ) {
                ForEach(items, id: \.self) { st in
                    legendChip(st)
                }
            }
        }
    }

    private func legendChip(_ st: GooseAdherenceCellState) -> some View {
        HStack(spacing: 3) {
            RoundedRectangle(cornerRadius: 2, style: .continuous)
                .fill(st.legendColor(theme))
                .frame(width: 6, height: 6)
            Text(st.shortLabel)
                .font(.system(size: 7.8, weight: .medium, design: .monospaced))
                .foregroundStyle(theme.inkTertiary)
                .lineLimit(1)
                .fixedSize(horizontal: true, vertical: false)
        }
    }
}

#Preview("GooseAdherenceHeatmapView") {
    let states: [GooseAdherenceCellState] = (0..<91).map { idx in
        if idx >= 85 { return .future }
        if idx == 26 || idx == 58 { return .gap }
        if idx == 78 { return .restored }
        if idx >= 70 { return idx.isMultiple(of: 2) ? .cycleOff : .washout }
        if idx.isMultiple(of: 17) { return .missed }
        if idx.isMultiple(of: 11) { return .partial }
        return .complete
    }
    GooseAdherenceHeatmapView(spec: GooseAdherenceHeatmapSpec(states: states))
        .padding()
        .background(Core21Color.obsidianGraph.color)
}
