import GooseAppState
import GooseBiohack
import SwiftUI

extension GooseTrendWindow: Identifiable {
    var id: Int { rawValue }
    var title: String { "\(rawValue)d" }
    var accessibilityId: String { "trends.window.\(rawValue)" }
}

/// The geometry of the five-lane canvas, in points.
enum TrendsLayout {
    static let laneHeight: CGFloat = 48
    static let axisHeight: CGFloat = 20
    static let summaryHeight: CGFloat = 68
    /// The floor the 7-day strip's values scale down to before they truncate: a fifth of a 375 pt screen leaves about
    /// 60 pt of text per cell, and `10h 30m` in the row value face (Inter 600 18, tabular) needs about 79 pt.
    static let summaryValueMinimumScale: CGFloat = 0.75
    /// The floor of a cell's lane name and comparison: `−180m · 7/7` needs about 72 pt at the default size.
    static let summaryWordsMinimumScale: CGFloat = 0.8
    static let topBarHeight: CGFloat = 44
    static let controlHeight: CGFloat = 44
    /// Left metric + live/latest value column (`0 ..< 78`); day axis runs `78 ..< width - 36`.
    static let gutter: CGFloat = 78
    /// Right hi/lo bounds column (`36 pt`).
    static let trailingInset: CGFloat = 36

    static func canvasHeight(lanes: Int) -> CGFloat { CGFloat(lanes) * laneHeight + axisHeight }

    /// From xLarge up the 7-day strip is one row per lane: a sleep mean of ten hours or more no longer fits a fifth of
    /// a 375 pt screen there, even at the value's floor scale.
    static func summaryUsesRows(_ typeSize: DynamicTypeSize) -> Bool { typeSize >= .xLarge }

    /// The day under `x`, on the axis every lane shares.
    static func index(x: Double, width: Double, count: Int) -> Int {
        guard count > 1 else { return 0 }
        let plot = max(width - gutter - trailingInset, 1)
        return min(max(Int(((x - gutter) / plot * Double(count - 1)).rounded()), 0), count - 1)
    }

    static func x(index: Int, width: Double, count: Int) -> Double {
        let plot = max(width - gutter - trailingInset, 1)
        return gutter + (count > 1 ? Double(index) / Double(count - 1) : 0) * plot
    }
}

struct TrendsScrubReadout: Equatable, Sendable {
    let day: String
    let values: String
    var spoken: String { "\(day). \(values.replacingOccurrences(of: " · ", with: ", "))" }
}

struct TrendsCanvasMarker: Equatable, Sendable {
    let lane: GooseTrendLane
    let dayIndex: Int
    var deltaLabel: String? = nil
}

/// The date bar at rest; the scrubbed day and its five values while scrubbing or pinned, with a `×` that lets go of a
/// pinned day and brings the date bar back. Both states are always laid out, one of them clear, so the bar keeps one
/// height and the lanes never move under the finger.
struct TrendsTopBar: View {
    let readout: TrendsScrubReadout?
    /// Clears the scrubbed or pinned day.
    var onClear: () -> Void = {}

    @Environment(\.gooseTheme) private var theme
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        ZStack {
            GooseDateStepper()
                .opacity(readout == nil ? 1 : 0)
                .allowsHitTesting(readout == nil)
                .accessibilityHidden(readout != nil)
            HStack(spacing: 0) {
                VStack(alignment: .leading, spacing: 0) {
                    Text(readout?.day ?? " ").gooseType(.cardTitle).monospacedDigit()
                        .lineLimit(1)
                        .minimumScaleFactor(0.85)
                    Text(readout?.values ?? " ").gooseType(.axisTabular, color: .contentSecondary)
                        .lineLimit(typeSize.isAccessibilitySize ? 3 : 2, reservesSpace: true)
                        .minimumScaleFactor(0.85)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityHidden(true)
                Button(action: onClear) {
                    Image(systemName: "xmark")
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(theme.color(.contentSecondary))
                        .frame(width: GooseDateStepper.controlSize, height: GooseDateStepper.controlSize)
                        .contentShape(Rectangle())
                }
                .buttonStyle(GoosePressButtonStyle(scale: 0.97))
                .accessibilityLabel("Clear selected day")
                .accessibilityIdentifier("trends.readout.clear")
            }
            .padding(.leading, GooseSpacing.pageEdge)
            .padding(.trailing, GooseSpacing.s4)
            .opacity(readout == nil ? 0 : 1)
            .allowsHitTesting(readout != nil)
            .accessibilityHidden(readout == nil)
        }
        .frame(minHeight: TrendsLayout.topBarHeight)
        .background(theme.void)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(readout?.spoken ?? TrendsTopBar.restLabel)
        .accessibilityIdentifier("trends.readout")
    }

    /// What the bar reads as with no day scrubbed.
    static let restLabel = "Trends"
}

/// Last 7 days against the 7 before for each lane: the mean, the change, and how many of the 7 days were scored.
struct TrendsSummaryStrip: View {
    let trends: TrendsSnapshot
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let cells = TrendsSummaries.cells(trends)
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            GooseNumeral(value: "7-day average", unit: nil,
                         type: .cardTitle(primary: "7-day average", secondary: trends.daysLeftOut == nil
                             ? GooseFormatter.comparisonNotLoaded(against: GooseGlossary.sevenDayLabel)
                             : "\(GooseGlossary.sevenDayLabel) · scored"),
                         spoken: "7-day average")
            GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                if TrendsLayout.summaryUsesRows(typeSize) {
                    VStack(alignment: .leading, spacing: 0) {
                        ForEach(cells) { cell in
                            // One line while it fits; past it (xxxLarge and the accessibility sizes) the comparison goes
                            // under the value, so nothing truncates.
                            ViewThatFits(in: .horizontal) {
                                HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s8) {
                                    rowLabel(cell)
                                    Spacer(minLength: GooseSpacing.s8)
                                    rowValue(cell)
                                    rowComparison(cell)
                                }
                                VStack(alignment: .trailing, spacing: 2) {
                                    HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s8) {
                                        rowLabel(cell)
                                        Spacer(minLength: GooseSpacing.s8)
                                        rowValue(cell)
                                    }
                                    rowComparison(cell)
                                }
                            }
                            .padding(.horizontal, GooseSpacing.s16)
                            .padding(.vertical, GooseSpacing.s8)
                            .accessibilityElement(children: .ignore)
                            .accessibilityLabel(cell.spoken)
                            if cell.id != cells.last?.id {
                                Divider().overlay(theme.color(.coreDivider)).padding(.leading, GooseSpacing.s16)
                            }
                        }
                    }
                } else {
                    HStack(spacing: 0) {
                        ForEach(cells) { cell in
                            VStack(alignment: .leading, spacing: 2) {
                                Text(cell.label).gooseType(.coordinate, color: TrendsScreen.role(cell.lane))
                                Text(cell.value).gooseRowValue(compact: true).minimumScaleFactor(TrendsLayout.summaryValueMinimumScale)
                                Text(cell.comparison).gooseType(.coordinate, color: .contentSecondary).monospacedDigit()
                            }
                            .lineLimit(1)
                            .minimumScaleFactor(TrendsLayout.summaryWordsMinimumScale)
                            .padding(.leading, GooseSpacing.s8)
                            .frame(maxWidth: .infinity, minHeight: TrendsLayout.summaryHeight, alignment: .leading)
                            .accessibilityElement(children: .ignore)
                            .accessibilityLabel(cell.spoken)
                            if cell.id != cells.last?.id {
                                Rectangle().fill(theme.color(.surfaceHairlineRim))
                                    .frame(width: GooseSpacing.surfaceHairlineWidth, height: TrendsLayout.summaryHeight - GooseSpacing.s24)
                            }
                        }
                    }
                }
            }
            .accessibilityIdentifier("trends.summary")
        }
    }

    private func rowLabel(_ cell: TrendsSummaries.Cell) -> some View {
        Text(cell.label).gooseType(.coordinate, color: TrendsScreen.role(cell.lane))
    }

    private func rowValue(_ cell: TrendsSummaries.Cell) -> some View {
        Text(cell.value).gooseRowValue(compact: true).lineLimit(1).minimumScaleFactor(TrendsLayout.summaryValueMinimumScale)
    }

    private func rowComparison(_ cell: TrendsSummaries.Cell) -> some View {
        Text(cell.comparison).gooseType(.coordinate, color: .contentSecondary).monospacedDigit()
    }
}

/// The summary strip's numbers and words.
enum TrendsSummaries {
    struct Cell: Identifiable, Equatable, Sendable {
        let lane: GooseTrendLane
        let label: String
        /// The last-7 mean (`62`, `7h 00m`, `96%`), or an em dash with no scored day.
        let value: String
        /// `+3 · 6/7`: the change against the prior 7 days, then the scored days of the last 7.
        let comparison: String
        var id: GooseTrendLane { lane }
        var spoken: String
    }

    /// The week mean, rounded only here, after aggregation: strain as Android prints Day Strain (`GooseFormat.strain`,
    /// half up, so a lone 5.25 reads 5.3), sleep as hours and minutes, the rest whole.
    static func meanText(_ s: TrendsSnapshot.Summary) -> String? {
        switch s.metric {
        case .sleep: GooseFormat.hoursMinutes(s.last7Mean)
        case .strain: GooseFormat.strain(s.last7Mean)
        default: GooseFormat.number(s.last7Mean)
        }
    }

    /// `6/7`: scored days of the last seven. A comparison statistic, never a chart window.
    static func scored(_ count: Int) -> String { "\(count)/7" }

    /// `+3 · 6/7 vs 5/7`: the change, then the scored days of the last 7 and of the 7 before, which the two means rest
    /// on. Without the change when a week has none. Only the words when the days to leave out could not be read.
    static func comparison(_ s: TrendsSnapshot.LaneSummary, notLoaded: Bool = false) -> String {
        if notLoaded { return GooseGlossary.sevenDayLabel }
        let counts = "\(scored(s.last7Count)) vs \(scored(s.prior7Count))"
        guard let delta = GooseFormat.signed(s.delta, digits: 0) else { return counts }
        return "\(s.lane == .sleep ? "\(delta)m" : delta) · \(counts)"
    }

    static func cells(_ trends: TrendsSnapshot) -> [Cell] {
        let notLoaded = trends.daysLeftOut == nil
        return trends.laneSummaries.map { s in
            let metricMean = s.lane.metric.flatMap { metric in trends.summaries.first { $0.metric == metric } }.flatMap(meanText)
            let value = s.lane.metric == nil ? GooseTrendLaneWords.compact(s.last7Mean, s.lane)
                : metricMean.map { s.lane == .recovery ? "\($0)%" : $0 }
            let label = GooseTrendLaneWords.shortLabel(s.lane)
            let change = s.delta == nil ? "no prior week" : "\(GooseTrendLaneWords.delta(s.delta, s.lane)) \(GooseGlossary.sevenDayLabel)"
            let counts = "\(s.last7Count) of 7 days scored, \(s.prior7Count) of the 7 before"
            let name = GooseTrendLaneWords.label(s.lane)
            let spoken: String
            if notLoaded {
                spoken = "\(name), \(GooseMissing.notLoaded.text.lowercased())"
            } else if let value {
                let unit = GooseTrendLaneWords.unit(s.lane) == "%" ? "" : GooseTrendLaneWords.unit(s.lane)
                spoken = "\(name), 7-day average \(value) \(unit), \(change), \(counts)"
            } else {
                spoken = "\(name), no data, \(counts)"
            }
            return Cell(lane: s.lane, label: label, value: value ?? GooseFormat.missing,
                        comparison: comparison(s, notLoaded: notLoaded), spoken: spoken)
        }
    }
}

/// `21d | 90d` as one hairline-rimmed switch. There is no shorter window.
struct TrendsWindowSwitch: View {
    let days: Int
    let onSelect: @MainActor (GooseTrendWindow) -> Void

    var body: some View {
        GooseSegmentedSwitch(
            options: GooseTrendWindow.allCases,
            selection: Binding(get: { TrendsScreen.window(days: days) ?? .days21 }, set: { onSelect($0) }),
            title: \.title,
            identifier: \.accessibilityId
        )
        .frame(width: 108)
    }
}

/// The compound shaded behind the lanes: one tap when a single compound has doses in the window, a menu when several
/// do, dimmed when none does.
struct TrendsOverlayControl: View {
    let compoundIds: [String]
    @Binding var selected: String?

    @Environment(\.gooseTheme) private var theme
    @Environment(GooseAppModel.self) private var model

    var body: some View {
        if compoundIds.count > 1 {
            Menu {
                Button("None") { selected = nil }
                ForEach(compoundIds, id: \.self) { id in
                    Button(GooseAppModel.compoundName(id)) { selected = selected == id ? nil : id }
                }
            } label: { chip }
                .accessibilityIdentifier("trends.overlay")
        } else {
            Button { selected = selected == nil ? compoundIds.first : nil } label: { chip }
                .buttonStyle(GoosePressButtonStyle(scale: 0.97))
                .disabled(compoundIds.isEmpty)
                .accessibilityAddTraits(selected != nil ? .isSelected : [])
                .accessibilityHint(compoundIds.isEmpty ? "No compound was dosed in this window" : "")
                .accessibilityIdentifier("trends.overlay")
        }
    }

    private var chip: some View {
        let active = selected.flatMap { id in compoundIds.contains(id) ? id : nil }
        let shape = Capsule(style: .continuous)
        let ink = active.map { model.compoundColor($0, theme) ?? theme.color(GooseCompoundTints.unplaced) }
        return HStack(spacing: GooseSpacing.s8) {
            if let active { GooseCompoundDot(compoundId: active) }
            Text(active.map { "Overlay · \(GooseAppModel.compoundShortName($0)) ✓" } ?? "Overlay")
                // Set on the text itself: the type style sets a colour of its own around it.
                .foregroundStyle(ink ?? theme.color(compoundIds.isEmpty ? .contentTertiary : .contentSecondary))
                .gooseType(.coordinate)
                .lineLimit(1)
        }
        .padding(.horizontal, GooseSpacing.s12)
        .frame(minHeight: TrendsLayout.controlHeight)
        .background(shape.fill(ink?.opacity(0.12) ?? theme.color(.surfaceSlab).opacity(0.65)))
        .overlay(
            shape.strokeBorder(
                ink?.opacity(0.32) ?? theme.color(.surfaceHairlineRim),
                lineWidth: GooseSpacing.surfaceHairlineWidth
            )
        )
        .contentShape(shape)
    }
}

/// The view identity covers every input to a read. A superseded task cannot publish into its successor.
struct TrendLoad<Value: Sendable, Content: View>: View {
    let read: @MainActor () async throws -> Value
    let content: @MainActor (Value) -> Content

    init(read: @escaping @MainActor () async throws -> Value,
         @ViewBuilder content: @escaping @MainActor (Value) -> Content) {
        self.read = read
        self.content = content
    }
    @State private var value: Value?
    @State private var failed = false
    @State private var retry = 0

    var body: some View {
        Group {
            if let value { content(value) }
            else if failed {
                Text("These days did not load")
                Button("Try again") { failed = false; retry += 1 }
            } else { GooseLoadingLine(error: nil) }
        }.task(id: retry) {
            do {
                let result = try await read()
                try Task.checkCancellation()
                value = result
            } catch {
                if !Task.isCancelled { failed = true }
            }
        }
    }
}

@MainActor
extension GooseSnapshotBundle {
    var trendInput: TrendsInputs {
        var input = inputs.trends
        input.doses = JournalPage.allDoses(self)
        return input
    }

    func trendQuery(days: Int, compound: String?) -> TrendsQuery {
        TrendsQuery(input: trendInput, snapshot: trends, window: days == 90 ? .long : .short, compoundId: compound)
    }
}

/// The palette fixture still constructs an exposure lane by value.
struct GooseTrendsLaneSpec {
    let id: String
    let title: String
    let readout: String
    let color: Core21Color
    let minBound: Double
    let maxBound: Double
    let smoothValues: [Double?]
    let breaksOnStrapGap: Bool
}

enum GooseTrendsHelpers {
    static func semanticColor(for lane: GooseTrendsLaneSpec) -> Core21Color { lane.color }
}
