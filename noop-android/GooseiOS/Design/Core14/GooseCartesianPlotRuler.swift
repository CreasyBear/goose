import GooseAppState
import SwiftUI

/// Graduated bottom tick ruler for every Cartesian lane stack: one baseline, major/minor ticks on logical time
/// boundaries (local hours or local midnights), and tabular labels that are laid out so they never collide or clip.
enum GooseCartesianPlotRuler {
    struct Tick: Equatable {
        let x: CGFloat
        let major: Bool
    }

    struct Label: Equatable {
        let text: String
        /// Label box in ruler space (x in plot points, y from the ruler's top edge).
        let frame: CGRect
        /// A midnight date chip on a 36 h axis.
        let chip: Bool
    }

    struct Layout: Equatable {
        let ticks: [Tick]
        let labels: [Label]
    }

    static let tickTop: CGFloat = 0
    static let majorLength: CGFloat = 6
    static let minorLength: CGFloat = 3
    static let labelTop: CGFloat = 10
    static let labelHeight: CGFloat = 15
    /// Clearance kept between neighbouring labels.
    static let labelGap: CGFloat = 6

    /// Conservative width of fixed 11 pt tabular digits (`.monospacedDigit()`), so the collision test is honest.
    static func estimatedWidth(_ text: String, chip: Bool) -> CGFloat {
        CGFloat(text.count) * 6.8 + (chip ? 12 : 2)
    }

    static func layout(domain: ClosedRange<Int64>, width: CGFloat, format: AxisFormat, timeZone: TimeZone,
                       explicit: [String] = []) -> Layout {
        guard width.isFinite, width > 0, domain.lowerBound < domain.upperBound else { return Layout(ticks: [], labels: []) }
        let span = Double(domain.upperBound) - Double(domain.lowerBound)
        let hour = 3_600_000.0
        func x(_ utc: Int64) -> CGFloat { plotFraction(utc, domain: domain) * width }

        if !explicit.isEmpty {
            let ticks = (0...20).map { Tick(x: width * CGFloat($0) / 20, major: $0.isMultiple(of: 5)) }
            let count = max(1, explicit.count - 1)
            let candidates = explicit.enumerated().map { index, text in
                (text, width * CGFloat(index) / CGFloat(count), false, index == 0 || index == explicit.count - 1 ? 0 : 1)
            }
            return Layout(ticks: ticks, labels: place(candidates, width: width))
        }

        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let start = Date(timeIntervalSince1970: TimeInterval(domain.lowerBound) / 1_000)
        let end = Date(timeIntervalSince1970: TimeInterval(domain.upperBound) / 1_000)
        func ms(_ date: Date) -> Int64 { Int64((date.timeIntervalSince1970 * 1_000).rounded()) }

        if format == .clock24h, span >= 3 * hour, span <= 48 * hour {
            // Hours: a minor tick every local hour, a major every six, a date chip at each local midnight.
            var ticks: [Tick] = []
            var candidates: [(String, CGFloat, Bool, Int)] = []
            var cursor = calendar.dateInterval(of: .hour, for: start)?.end ?? start
            if calendar.component(.minute, from: start) == 0 && calendar.component(.second, from: start) == 0 { cursor = start }
            while cursor <= end {
                let utc = ms(cursor)
                let hourOfDay = calendar.component(.hour, from: cursor)
                let major = hourOfDay.isMultiple(of: 6)
                ticks.append(Tick(x: x(utc), major: major))
                if hourOfDay == 0 {
                    candidates.append((AxisFormat.calendarDays.format(epochMs: utc, timeZone: timeZone), x(utc), true, 0))
                } else if major {
                    candidates.append((AxisFormat.clock24h.format(epochMs: utc, timeZone: timeZone), x(utc), false, 1))
                }
                guard let next = calendar.date(byAdding: .hour, value: 1, to: cursor), next > cursor else { break }
                cursor = next
            }
            return Layout(ticks: ticks, labels: place(candidates, width: width))
        }

        if format == .calendarDays || (format == .clock24h && span > 48 * hour) {
            // Days: a minor tick at every local midnight, a major every 7 (or 14) days and at the midpoint label.
            let startDay = calendar.startOfDay(for: start)
            let days = max(1, calendar.dateComponents([.day], from: startDay, to: end).day ?? 1)
            let majorEvery = days <= 35 ? 7 : 14
            let midDay = calendar.startOfDay(for: Date(timeIntervalSince1970: (start.timeIntervalSince1970
                + end.timeIntervalSince1970) / 2))
            var ticks: [Tick] = []
            for offset in 0...days {
                guard let day = calendar.date(byAdding: .day, value: offset, to: startDay), day >= start, day <= end
                else { continue }
                ticks.append(Tick(x: x(ms(day)), major: offset.isMultiple(of: majorEvery) || day == midDay))
            }
            let label = { (utc: Int64) in AxisFormat.calendarDays.format(epochMs: utc, timeZone: timeZone) }
            let candidates: [(String, CGFloat, Bool, Int)] = [(label(domain.lowerBound), 0, false, 0), (label(domain.upperBound), width, false, 0),
                              (label(ms(midDay)), x(ms(midDay)), false, 1)]
            return Layout(ticks: ticks, labels: place(candidates, width: width))
        }

        // Continuous exposure, short, or relative spans: twenty even divisions, start/mid/end labels.
        let ticks = (0...20).map { Tick(x: width * CGFloat($0) / 20, major: $0.isMultiple(of: 5)) }
        let mid = Int64((Double(domain.lowerBound) + span / 2).rounded())
        let candidates = [(domain.lowerBound, CGFloat(0), 0), (domain.upperBound, width, 0), (mid, width / 2, 1)].map {
            (format.format(epochMs: $0.0, domainStartMs: domain.lowerBound, timeZone: timeZone), $0.1, false, $0.2)
        }
        return Layout(ticks: ticks, labels: place(candidates, width: width))
    }

    /// Greedy placement by priority: each label is centred on its tick, shifted inside `[0, width]` (so the first and
    /// last are flush with the plot edges), and dropped if it would come within `labelGap` of one already placed.
    static func place(_ candidates: [(String, CGFloat, Bool, Int)], width: CGFloat) -> [Label] {
        var placed: [Label] = []
        for (text, anchor, chip, _) in candidates.enumerated().sorted(by: {
            ($0.element.3, $0.offset) < ($1.element.3, $1.offset)
        }).map(\.element) where !text.isEmpty {
            let w = min(width, estimatedWidth(text, chip: chip))
            let left = min(max(0, anchor - w / 2), width - w)
            let frame = CGRect(x: left, y: labelTop, width: w, height: labelHeight)
            let crowded = placed.contains { $0.frame.insetBy(dx: -labelGap / 2, dy: 0).intersects(frame.insetBy(dx: -labelGap / 2, dy: 0)) }
            if !crowded { placed.append(Label(text: text, frame: frame, chip: chip)) }
        }
        return placed.sorted { $0.frame.minX < $1.frame.minX }
    }

    /// Draws the ruler into `rect` (its top edge is the plot's baseline).
    static func draw(_ layout: Layout, in rect: CGRect, context: GraphicsContext, theme: GooseSwiftUITheme,
                     displayScale: CGFloat) {
        let hair = 1 / max(1, displayScale)
        func crisp(_ x: CGFloat) -> CGFloat { min(rect.maxX - hair / 2, (floor((rect.minX + x) * displayScale) + 0.5) / displayScale) }
        context.stroke(coreLine(CGPoint(x: rect.minX, y: rect.minY + hair / 2), CGPoint(x: rect.maxX, y: rect.minY + hair / 2)),
                       with: .color(theme.color(.coreDivider)), lineWidth: hair)
        var minor = Path(), major = Path()
        for tick in layout.ticks {
            let x = crisp(tick.x)
            if tick.major {
                major.move(to: CGPoint(x: x, y: rect.minY))
                major.addLine(to: CGPoint(x: x, y: rect.minY + majorLength))
            } else {
                minor.move(to: CGPoint(x: x, y: rect.minY))
                minor.addLine(to: CGPoint(x: x, y: rect.minY + minorLength))
            }
        }
        context.stroke(minor, with: .color(theme.color(.coreMark)), lineWidth: hair)
        context.stroke(major, with: .color(theme.color(.coreMeta)), lineWidth: max(hair, 1))
        guard rect.height >= labelTop + labelHeight - 2 else { return }
        for label in layout.labels {
            let frame = label.frame.offsetBy(dx: rect.minX, dy: rect.minY)
            if label.chip {
                let chip = Path(roundedRect: frame, cornerRadius: frame.height / 2, style: .continuous)
                context.fill(chip, with: .color(theme.elevated))
                context.stroke(chip, with: .color(theme.color(.coreDivider)), lineWidth: hair)
            }
            let text = Text(label.text)
                .font(.system(size: 11, weight: label.chip ? .semibold : .regular).monospacedDigit())
                .foregroundStyle(theme.color(label.chip ? .contentPrimary : .coreMeta))
            context.draw(text, at: CGPoint(x: frame.midX, y: frame.midY), anchor: .center)
        }
    }
}
