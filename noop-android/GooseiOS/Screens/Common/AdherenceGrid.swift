import Foundation
import GooseAppState
import SwiftUI

/// A 90-day adherence matrix: one column per week, one row per weekday (Monday first). Every state has its own
/// shape and its own value step, so the grid reads in greyscale and for colour-blind eyes; colour only reinforces.
public struct AdherenceGridSpec: Sendable {
    public enum State: String, Sendable, CaseIterable {
        case complete, partial, missed, cycleOff, futurePlanned, stepUp, depotSpan, none

        var label: String {
            switch self {
            case .complete, .partial, .missed: String(localized: String.LocalizationValue(rawValue))
            case .cycleOff: String(localized: "cycle off")
            case .futurePlanned: String(localized: "planned")
            case .stepUp: String(localized: "step up")
            case .depotSpan: String(localized: "depot active")
            case .none: String(localized: "nothing scheduled")
            }
        }
    }

    public struct Day: Sendable, Identifiable, Equatable {
        public let id: String
        public let dayOfMonth: Int
        /// `0` Monday … `6` Sunday.
        public let weekday: Int
        /// Abbreviated month, e.g. `"Mar"`, shown over the week where the month begins.
        public let month: String
        public let state: State
        public let spoken: String

        public init(id: String, dayOfMonth: Int, weekday: Int, month: String, state: State, spoken: String) {
            (self.id, self.dayOfMonth, self.weekday, self.month) = (id, dayOfMonth, min(6, max(0, weekday)), month)
            (self.state, self.spoken) = (state, spoken)
        }
    }

    public let days: [Day]
    public let selectedId: String?
    public let action: CoreAction?

    public init(days: [Day], selectedId: String? = nil, action: CoreAction? = nil) {
        (self.days, self.selectedId, self.action) = (Array(days.suffix(90)), selectedId, action)
    }

    /// From Core's adherence calendar, verbatim: its state codes, counts and titration step-up labels.
    public init(calendar: AdherenceCalendarSnapshot, selectedId: String? = nil, action: CoreAction? = nil) {
        var gregorian = Calendar(identifier: .gregorian)
        gregorian.timeZone = TimeZone(secondsFromGMT: 0) ?? .gmt
        // A fixed English locale: a bare Gregorian calendar has none and names months `M09`, never `Sep`.
        gregorian.locale = Locale(identifier: "en_US_POSIX")
        let parser = Date.ISO8601FormatStyle(timeZone: gregorian.timeZone).year().month().day()
        let days = calendar.days.compactMap { day -> Day? in
            guard let date = try? parser.parse(day.dayIso) else { return nil }
            let codes: [String: State] = ["COMPLETE": .complete, "PARTIAL": .partial, "MISSED": .missed, "SKIPPED": .missed,
                                          "CYCLE_OFF": .cycleOff, "CLEAN_WASHOUT": .cycleOff, "FUTURE_PLANNED": .futurePlanned]
            let coded = codes[day.stateCode] ?? .none
            let state: State = day.titrationStepUpLabel != nil && coded == .complete ? .stepUp : coded
            let counts = day.dueCount > 0 ? ", \(day.takenCount) of \(day.dueCount) taken" : ""
            let month = gregorian.shortMonthSymbols[gregorian.component(.month, from: date) - 1]
            return Day(id: day.dayIso, dayOfMonth: gregorian.component(.day, from: date),
                       weekday: (gregorian.component(.weekday, from: date) + 5) % 7, month: month,
                       state: state, spoken: "\(day.dayIso), \(state.label)\(counts)")
        }
        self.init(days: days, selectedId: selectedId, action: action)
    }

    /// Column (week) and row (weekday) of every day, the first column starting on the first day's weekday.
    var cells: [(day: Day, column: Int, row: Int)] {
        days.enumerated().map { index, day in (day, ((days.first?.weekday ?? 0) + index) / 7, day.weekday) }
    }
    var columns: Int { (cells.last?.column ?? -1) + 1 }

    /// Month label per column: the first column, and every column in which a month's day 1 falls.
    var monthLabels: [Int: String] {
        var labels: [Int: String] = [:]
        for cell in cells where cell.column == 0 && labels[0] == nil || cell.day.dayOfMonth == 1 {
            labels[cell.column] = cell.day.month
        }
        return labels
    }
}

public struct AdherenceGrid: View {
    @Environment(\.gooseCoreTheme) private var theme
    private let spec: AdherenceGridSpec
    private let send: Send
    private static let gap: CGFloat = 3
    private static let weekdayLabels = ["M", "", "W", "", "F", "", "S"]

    public init(spec: AdherenceGridSpec, send: @escaping Send) {
        self.spec = spec
        self.send = send
    }

    public var body: some View {
        let cells = spec.cells
        if cells.isEmpty {
            Text("No doses scheduled in this window").font(.footnote).foregroundStyle(theme.color(.coreMeta))
                .frame(maxWidth: .infinity, minHeight: 44)
        } else {
            let months = spec.monthLabels
            Grid(horizontalSpacing: Self.gap, verticalSpacing: Self.gap) {
                GridRow {
                    Color.clear.gridCellUnsizedAxes([.horizontal, .vertical])
                    ForEach(0..<spec.columns, id: \.self) { column in
                        // Month labels overhang their week to the right instead of widening the column.
                        Color.clear.frame(height: 12).overlay(alignment: .leading) {
                            Text(months[column] ?? "").font(.system(size: 10, weight: .medium).monospacedDigit())
                                .foregroundStyle(theme.color(.coreMeta)).fixedSize()
                        }
                    }
                }
                .accessibilityHidden(true)
                ForEach(0..<7, id: \.self) { row in
                    GridRow {
                        Text(Self.weekdayLabels[row]).font(.system(size: 10, weight: .medium).monospacedDigit())
                            .foregroundStyle(theme.color(.coreMeta)).accessibilityHidden(true)
                        ForEach(0..<spec.columns, id: \.self) { column in
                            if let cell = cells.first(where: { $0.column == column && $0.row == row }) {
                                cellButton(cell.day)
                            } else {
                                Color.clear.aspectRatio(1, contentMode: .fit)
                                    .frame(maxWidth: 32, maxHeight: 32)
                            }
                        }
                    }
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityLabel(String(localized: "Adherence, last \(cells.count) days"))
        }
    }

    private func cellButton(_ day: AdherenceGridSpec.Day) -> some View {
        let selected = day.id == spec.selectedId
        return Button {
            if let event = spec.action?.event(.select(day.id)) { send(event) }
        } label: {
            Canvas { context, size in draw(day.state, context, size) }
                .aspectRatio(1, contentMode: .fit)
                .frame(maxWidth: 32, maxHeight: 32)
                .overlay {
                    if selected {
                        RoundedRectangle(cornerRadius: 4, style: .continuous)
                            .strokeBorder(theme.color(.coreNeedle), lineWidth: 1.5)
                    }
                }
        }
        .buttonStyle(.plain)
        .disabled(spec.action?.enabled != true)
        .accessibilityLabel(day.spoken)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityIdentifier("adherence.\(day.id)")
    }

    /// Shape and value per state: filled (complete, brightest), half-filled (partial), crossed outline (missed),
    /// small hollow ring (cycle off), dashed outline (planned), filled with an up-chevron (step up), a horizontal
    /// band (depot span), a faint dot (nothing scheduled).
    private func draw(_ state: AdherenceGridSpec.State, _ context: GraphicsContext, _ size: CGSize) {
        let rect = CGRect(origin: .zero, size: size).insetBy(dx: 1, dy: 1)
        guard rect.width > 2, rect.height > 2 else { return }
        let radius = min(4, rect.width / 4)
        let cell = Path(roundedRect: rect, cornerRadius: radius, style: .continuous)
        let ink = theme.color(.contentPrimary)
        let signal = theme.color(.signalRecoveryHigh)
        switch state {
        case .complete:
            context.fill(cell, with: .color(signal))
        case .stepUp:
            context.fill(cell, with: .color(signal))
            let chevron = Path { $0.addLines([CGPoint(x: rect.minX + rect.width * 0.28, y: rect.midY + rect.height * 0.12),
                                              CGPoint(x: rect.midX, y: rect.midY - rect.height * 0.16),
                                              CGPoint(x: rect.maxX - rect.width * 0.28, y: rect.midY + rect.height * 0.12)]) }
            context.stroke(chevron, with: .color(theme.void), style: StrokeStyle(lineWidth: 1.6, lineCap: .round, lineJoin: .round))
        case .partial:
            context.stroke(cell, with: .color(signal.opacity(0.8)), lineWidth: 1)
            var lower = context
            lower.clip(to: Path(CGRect(x: rect.minX, y: rect.midY, width: rect.width, height: rect.height / 2)))
            lower.fill(cell, with: .color(signal.opacity(0.75)))
        case .missed:
            context.stroke(cell, with: .color(theme.color(.coreDanger)), lineWidth: 1)
            let i = rect.insetBy(dx: rect.width * 0.3, dy: rect.height * 0.3)
            let cross = Path { $0.addLines([i.origin, CGPoint(x: i.maxX, y: i.maxY)]); $0.addLines([CGPoint(x: i.maxX, y: i.minY), CGPoint(x: i.minX, y: i.maxY)]) }
            context.stroke(cross, with: .color(ink.opacity(0.85)), style: StrokeStyle(lineWidth: 1.3, lineCap: .round))
        case .cycleOff:
            let ring = rect.insetBy(dx: rect.width * 0.3, dy: rect.height * 0.3)
            context.stroke(Path(ellipseIn: ring), with: .color(theme.color(.coreMeta)), lineWidth: 1)
        case .futurePlanned:
            context.stroke(cell, with: .color(theme.color(.coreMeta)), style: StrokeStyle(lineWidth: 1, dash: [2, 2]))
        case .depotSpan:
            let band = CGRect(x: rect.minX - 1, y: rect.midY - rect.height * 0.18, width: rect.width + 2, height: rect.height * 0.36)
            context.fill(Path(roundedRect: band, cornerRadius: band.height / 2), with: .color(theme.color(.signalSleep)))
        case .none:
            let dot = CGRect(x: rect.midX - 1.25, y: rect.midY - 1.25, width: 2.5, height: 2.5)
            context.fill(Path(ellipseIn: dot), with: .color(theme.color(.coreMark)))
        }
    }
}
