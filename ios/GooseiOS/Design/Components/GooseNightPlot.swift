import GooseAppState
import GooseBiohack
import StrandAnalytics
import SwiftUI

/// One night, or one day, of a `GooseNightPlot`.
struct GooseNight {
    let day: PkLocalDate
    let shown: GooseShown
    /// The share of the full height, 0 to 1, on the scale of the guides. For Recovery it is the score over 100. It counts
    /// only when `shown` is a value.
    let height: Double
    let beside: GooseNightBeside?

    init(day: PkLocalDate, shown: GooseShown, height: Double, beside: GooseNightBeside? = nil) {
        self.day = day
        self.shown = shown
        self.height = height
        self.beside = beside
    }
}

/// The second value of a day, in the same unit and on the same scale as the first: burned beside eaten.
struct GooseNightBeside {
    let shown: GooseShown
    let height: Double
}

/// The doses of one compound, as a row over the nights that followed them.
struct GooseNightDoses {
    let name: String
    let mark: GooseMark
    /// The Goose day of each dose, 04:00 to 04:00. A day with two doses is there twice.
    let days: [PkLocalDate]
    /// The compound's page. Without it there is no chevron.
    var open: (() -> Void)?
}

enum GooseNightColour {
    /// Recovery only: the colour of its band.
    case bands
    /// Any other measurement: its domain colour, or `.textPrimary` for a vital, which has none.
    case domain(GooseColorRole)
}

/// How a night is drawn. What is shown decides it, so a night without a reading never becomes a low column.
enum GooseNightColumn: Equatable {
    case bar(Double)
    /// Not scored yet: an empty dashed column.
    case unscored
    /// No night: the dash at the base line.
    case none
    /// It is coming: a bar in place of the number.
    case waiting

    init(_ night: GooseNight) { self.init(night.shown, height: night.height) }

    init(_ shown: GooseShown, height: Double) {
        switch shown.withReason() {
        case .value: self = height.isFinite ? .bar(min(max(height, 0), 1)) : .none
        case .missing(.settling): self = .unscored
        case .missing: self = .none
        case .loading: self = .waiting
        }
    }
}

/// Recovery's three bands, by the whole number that is printed, so a colour never belongs to another number.
enum GooseRecoveryBands {
    /// The core's cuts: a score this high prints as 67 or as 34.
    static let goodFrom = RecoveryScorer.bandGreenFrom, middleFrom = RecoveryScorer.bandYellowFrom

    static func role(_ score: Double) -> GooseColorRole {
        switch RecoveryScorer.band(score) {
        case "green": .good
        case "yellow": .middle
        default: .low
        }
    }
}

/// The height `GooseChartFrame` takes for its top line, and as much for its times.
let gooseFrameLine: Double = 20

/// The days named under a plot over many days: four at most, evenly apart, back from the last.
func gooseTickDays(from first: PkLocalDate, to last: PkLocalDate) -> [PkLocalDate] {
    let count = max(1, last.epochDay - first.epochDay + 1), step = (count + 3) / 4
    return stride(from: last.epochDay, through: first.epochDay, by: -Int(step)).reversed().map { PkLocalDate(epochDay: $0) }
}

/// How the numbers of a plot's lines across are read, from their sizes as they are drawn.
struct GooseGuideFit: Equatable {
    /// All of them stand in the key under the plot, because one has no place at its line.
    var isInKey = false
    /// The widest one.
    var widest: CGFloat = 0
}

/// The numbers of up to two lines across a plot, over its data. A number stands at its own line, at the right and on it, or in the
/// key under the plot. It is never moved, and all of a plot's numbers go together. This is the one place that asks whether they
/// fit. The frame draws the lines, from `lines(_:)`.
///
/// `most` is the width that a number may have. A plot with columns leaves the widest one free at its right, up to a quarter.
struct GooseGuideNumbers: View {
    @Environment(\.goosePlotIsReading) private var isReading

    private let area: GoosePlotArea
    private let guides: [GooseGuide]
    private let most: CGFloat
    private let hidden: Bool
    @Binding private var fit: GooseGuideFit
    @State private var sizes: [Int: CGSize] = [:]

    init(area: GoosePlotArea, guides: [GooseGuide], most: CGFloat = .infinity, hidden: Bool = false, fit: Binding<GooseGuideFit>) {
        self.area = area
        self.guides = guides
        self.most = most
        self.hidden = hidden
        _fit = fit
    }

    var body: some View {
        let now = measured
        ZStack {
            ForEach(guides.indices, id: \.self) { index in
                GoosePlotLabel(x: area.size.width, y: area.y(guides[index].at), edge: .bottom) {
                    GooseText(guides[index].label, role: .axis, lines: 1).goosePlotRim()
                        .onGeometryChange(for: CGSize.self) { $0.size } action: { sizes[index] = $0 }
                }
            }
        }
        // Not known before they have been drawn once, and hidden while a finger readout stands over the plot.
        .opacity(now?.isInKey == false && !hidden && !isReading ? 1 : 0)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
        .onChange(of: now, initial: true) { _, now in
            if let now { fit = now }
        }
    }

    private var measured: GooseGuideFit? {
        let known = guides.indices.compactMap { sizes[$0] }
        guard known.count == guides.count else { return nil }
        return GooseGuideFit(isInKey: !Self.doFit(lines: guides.map { area.y($0.at) }, sizes: known, most: most),
                             widest: known.map(\.width).max() ?? 0)
    }

    /// The same lines without their numbers, for the frame.
    static func lines(_ guides: [GooseGuide]) -> [GooseGuide] { guides.map { GooseGuide(at: $0.at, label: "") } }

    /// Do all the numbers of a plot fit at their lines? They do when two lines are at least one line of text apart, when none is
    /// cut off at the top, and when none is wider than `most`.
    static func doFit(lines: [CGFloat], sizes: [CGSize], most: CGFloat) -> Bool {
        let high = sizes.map(\.height).max() ?? 0, widest = sizes.map(\.width).max() ?? 0
        let areApart = lines.count < 2 || abs(lines[0] - lines[1]) >= high
        return areApart && lines.allSatisfy { $0 >= high } && widest <= most
    }
}

/// One entry of the key for a line across: a piece of the line, then its name and its value, `Need 8h 30m`.
struct GooseGuideKeyEntry: View {
    @Environment(\.gooseTheme) private var theme

    private let text: String

    init(text: String) { self.text = text }

    var body: some View {
        HStack(spacing: GooseSpacing.s8) {
            Rectangle().fill(theme.color(.textTertiary)).frame(width: 12, height: 1)
            GooseText(text, role: .detail)
        }
    }
}

/// One text or bar at a point of a plot, never nearer to the screen edge than the margin.
struct GoosePlotLabel: Layout {
    enum Edge { case bottom, centre, top }

    let x: CGFloat
    let y: CGFloat
    /// Which edge of the text stands on `y`.
    var edge: Edge = .centre

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        proposal.replacingUnspecifiedDimensions()
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for subview in subviews {
            let size = subview.sizeThatFits(.unspecified)
            let anchor: UnitPoint = switch edge {
            case .bottom: .bottom
            case .centre: .center
            case .top: .top
            }
            subview.place(at: CGPoint(x: bounds.minX + Self.middle(x, wide: size.width, in: bounds.width), y: bounds.minY + y),
                          anchor: anchor, proposal: .unspecified)
        }
    }

    /// The middle of a label that is `wide`, in a plot of this width.
    static func middle(_ x: CGFloat, wide: CGFloat, in width: CGFloat) -> CGFloat {
        let least: CGFloat = GooseSpacing.pageMargin + wide / 2
        return least > width / 2 ? width / 2 : min(max(x, least), width - least)
    }
}

/// Where the columns stand. Widths are points.
struct GooseNightLayout {
    /// Up to this many columns carry their number, their weekday and their date.
    static let numbered = 7

    let first: PkLocalDate
    let count: Int
    let left: Double
    let pitch: Double
    let columnWidth: Double
    let chosenWidth: Double
    /// Of each of two columns side by side.
    let pairWidth: Double
    /// From the middle of the day to the middle of either.
    let pairOffset: Double
    /// Columns nearer to each other than this have no room for the dash.
    let hasRoomForDash: Bool
    private let width: Double

    /// `guideRoom` is the width of the widest name of the guides, which stands free at the right, `scale` how much larger than
    /// standard text is, and `isPaired` says that a day has two columns.
    init(first: PkLocalDate, last: PkLocalDate, width: Double, guideRoom: Double, scale: Double, isPaired: Bool) {
        self.first = first
        self.width = width
        count = Int(max(0, last.epochDay - first.epochDay)) + 1
        let widest = 22.0, half = isPaired ? 16 : widest / 2
        // The names under the first and the last column keep the margin, and the number over the last one keeps clear of the guides.
        let name = count <= Self.numbered ? max(half, 14 * scale) : half
        left = GooseSpacing.pageMargin + name
        let right = width - GooseSpacing.pageMargin - (guideRoom > 0 ? guideRoom + GooseSpacing.s8 : 0) - name
        pitch = min(56, max(1, (right - left) / Double(max(1, count - 1))))
        columnWidth = min(16, pitch * 0.6)
        chosenWidth = min(widest, max(columnWidth * 1.4, columnWidth + 2))
        pairWidth = min(14, pitch * 0.3)
        pairOffset = (pairWidth + min(4, pitch * 0.1)) / 2
        hasRoomForDash = (isPaired ? 2 * pairOffset : pitch) >= 12
    }

    var isNumbered: Bool { count <= Self.numbered }
    var last: PkLocalDate { first.plusDays(Int64(count - 1)) }

    func x(_ day: PkLocalDate) -> Double { left + pitch * Double(day.epochDay - first.epochDay) }

    /// The day whose column is nearest to `x`.
    func day(at x: Double) -> PkLocalDate {
        first.plusDays(Int64(min(max(((x - left) / pitch).rounded(), 0), Double(count - 1))))
    }

    // The frame's clock axis, so that the columns can keep clear of the margin and of the guides' names. A day stands at
    // its noon.
    private var secondsPerPoint: Double { 86_400 / pitch }
    static func moment(_ day: PkLocalDate) -> Int64 { day.epochDay * 86_400 + 43_200 }
    var start: Int64 { Self.moment(first) - Int64(left * secondsPerPoint) }
    var end: Int64 { start + Int64(width * secondsPerPoint) }

    func day(at position: GoosePlotPosition) -> PkLocalDate {
        switch position {
        case .day(let day): day
        case .moment(let moment): day(at: Double(moment - start) / secondsPerPoint)
        // This plot has a clock, and a clock never gives a night counted from a dose.
        case .night: first
        }
    }
}

/// One value for each of 7, 14, 30 or 90 nights or days, as columns. The twin of `GooseNightPlot.kt`: same name, same
/// parameters.
///
/// - `nights`: every day of the range, from the oldest to the newest. A day without a night is given as missing.
/// - `chosen`: the day of the page. Its column is wider, brighter and glows.
/// - `today`: the day of the app's one clock. A date far from it has its year.
/// - `guides`: up to two named lines, `High 67`, `Need 8h`, on the same scale as `height`. Where the names do not fit in the plot,
///   both stand in the key under it.
/// - `doses`: a row for each compound over the columns, with its mark over each day it was taken. A night's `day` is then the
///   day of the doses, and its value is the score of the next morning.
/// - `besideColour`, `names`: for two values a day, eaten and burned. The colour of the second column, and the key under the
///   plot. With either of them a day has two columns, also when no day has a second value. The two stand side by side without numbers, and the chosen day is brighter and not wider.
/// - `saysUnit`: the unit stands over the plot. Only for two values a day with no figure over them, such as eaten and burned:
///   under a figure of the same measurement the figure has said it.
/// - `spoken`: what a screen reader calls the measurement, such as `Recovery`. Without it a night is its date and its value.
///   With doses it also stands over the columns, `Recovery the morning after`. Without it `The morning after` stands there.
/// - `open`: a tap on a night opens that day. With doses it gets the day of the doses.
///
/// The line under it, `6 nights scored, average 72%`, is the page's: only the caller knows the average.
struct GooseNightPlot: View {
    private static let morningAfter = "the morning after"
    /// A column of 100%.
    private static let fullHeight: Double = 180

    @Environment(\.gooseTheme) private var theme
    /// One line of `axis`.
    @ScaledMetric(relativeTo: .caption) private var line: Double = 16
    @State private var width: Double = 390
    @State private var fit = GooseGuideFit()
    @State private var numberWidths: [PkLocalDate: Double] = [:]

    private let nights: [GooseNight]
    private let colour: GooseNightColour
    private let chosen: PkLocalDate
    private let today: PkLocalDate
    private let guides: [GooseGuide]
    private let doses: [GooseNightDoses]
    private let besideColour: GooseColorRole?
    private let names: (first: String, second: String)?
    private let saysUnit: Bool
    private let spoken: String?
    private let open: (PkLocalDate) -> Void

    init(nights: [GooseNight], colour: GooseNightColour, chosen: PkLocalDate, today: PkLocalDate, guides: [GooseGuide] = [],
         doses: [GooseNightDoses] = [], besideColour: GooseColorRole? = nil,
         names: (first: String, second: String)? = nil, saysUnit: Bool = false, spoken: String? = nil,
         open: @escaping (PkLocalDate) -> Void) {
        self.nights = nights
        self.colour = colour
        self.chosen = chosen
        self.today = today
        self.guides = Array(guides.prefix(2))
        self.doses = doses
        self.besideColour = besideColour
        self.names = names
        self.saysUnit = saysUnit
        self.spoken = spoken
        self.open = open
    }

    var body: some View {
        let guidesInKey = areGuidesInKey
        let layout = GooseNightLayout(first: nights.first?.day ?? chosen, last: nights.last?.day ?? chosen, width: width,
                                      guideRoom: guides.isEmpty || guidesInKey ? 0 : Double(fit.widest), scale: line / 16, isPaired: isPaired)
        VStack(alignment: .leading, spacing: GooseSpacing.s20) {
            // Without a night there is no range, and no day to stand over.
            if !doses.isEmpty, !nights.isEmpty {
                VStack(spacing: GooseSpacing.s4) {
                    ForEach(doses.indices, id: \.self) { doseRow(doses[$0], layout: layout) }
                }
            }
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                if !doses.isEmpty { title }
                plot(layout, guidesInKey: guidesInKey)
                if !nights.isEmpty, isPaired && names != nil || !linesInKey(guidesInKey).isEmpty { key(guidesInKey).padding(.top, GooseSpacing.s8) }
            }
        }
        .onGeometryChange(for: Double.self) { $0.size.width } action: { width = $0 }
    }

    private var areGuidesInKey: Bool {
        guard !guides.isEmpty else { return false }
        if fit.isInKey { return true }
        guard fit.widest > 0, !nights.isEmpty else { return false }
        let textScale = line / 16
        let inlineLayout = GooseNightLayout(first: nights.first?.day ?? chosen, last: nights.last?.day ?? chosen,
                                            width: width, guideRoom: Double(fit.widest), scale: textScale, isPaired: isPaired)
        guard inlineLayout.isNumbered else { return false }
        if textScale <= 1.2, inlineLayout.pitch < 28 * textScale { return true }
        guard !isPaired else { return false }
        let minNumberWidth = 16 * textScale
        for (leftNight, rightNight) in zip(nights, nights.dropFirst()) {
            if case .bar = GooseNightColumn(leftNight), case .bar = GooseNightColumn(rightNight) {
                let leftWide = max(numberWidths[leftNight.day] ?? 0, minNumberWidth)
                let rightWide = max(numberWidths[rightNight.day] ?? 0, minNumberWidth)
                if (leftWide + rightWide) / 2 + GooseSpacing.s8 > inlineLayout.pitch { return true }
            }
        }
        if let lastNight = nights.last, case .bar = GooseNightColumn(lastNight) {
            let lastWide = max(numberWidths[lastNight.day] ?? 0, minNumberWidth)
            let rightEdge = max(GooseSpacing.pageMargin + lastWide, inlineLayout.x(lastNight.day) + lastWide / 2)
            if rightEdge + GooseSpacing.s8 > width - GooseSpacing.pageMargin - Double(fit.widest) { return true }
        }
        return false
    }

    /// From the top down.
    private func linesInKey(_ inKey: Bool) -> [String] { inKey ? guides.sorted { $0.at > $1.at }.map(\.label) : [] }

    private var isPaired: Bool { Self.isPaired(nights, names: names, besideColour: besideColour) }

    /// The page asks for two values a day by naming them, and not by having the second. So a week without any burned energy is
    /// still a comparison, with a dash and a reason for each day.
    static func isPaired(_ nights: [GooseNight], names: (first: String, second: String)?, besideColour: GooseColorRole?) -> Bool {
        names != nil || besideColour != nil || nights.contains { $0.beside != nil }
    }

    // MARK: - The doses

    /// The row has 8 above and below its words, so 12 stand between two rows, and its marks come 4 under the name.
    @ViewBuilder
    private func doseRow(_ doses: GooseNightDoses, layout: GooseNightLayout) -> some View {
        let days = doses.days.filter { $0 >= layout.first && $0 <= layout.last }
        let count = GooseFormatter.counted(Int64(days.count), "dose")
        let face = VStack(spacing: -GooseSpacing.s4) {
            GooseRowFace(title: doses.name, muted: false, lines: [], minHeight: 0, opens: doses.open != nil) {
                GooseCompoundMark(mark: doses.mark)
            } under: {
                EmptyView()
            } trail: {
                GooseText(count, role: .body)
            }
            .padding(.horizontal, GooseSpacing.pageMargin)
            // The clock of the columns, so a mark stands over its night at every width.
            GooseEventLine(events: days.map { GooseEvent(at: GooseNightLayout.moment($0), kind: .dose(doses.mark)) },
                           start: layout.start, end: layout.end)
        }
        .contentShape(Rectangle())
        if let open = doses.open {
            Button { open() } label: { face }
                .buttonStyle(GooseRowPressStyle(inSheet: false, reach: 0))
                .accessibilityLabel(Text(verbatim: "\(doses.name), \(count)"))
        } else {
            face
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text(verbatim: "\(doses.name), \(count)"))
        }
    }

    /// `Recovery the morning after`, or without a name `The morning after`, between the doses and the nights, where a page cannot
    /// put anything. It always stands there: without it a score reads as the one of the day of the doses.
    private var title: some View {
        HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s4) {
            if let spoken {
                GooseText(spoken, role: .rowTitle)
                GooseText(Self.morningAfter, role: .detail)
            } else {
                GooseText("The morning after", role: .rowTitle)
            }
        }
        .padding(.horizontal, GooseSpacing.pageMargin)
        .accessibilityElement(children: .combine)
    }

    // MARK: - The plot

    private func plot(_ layout: GooseNightLayout, guidesInKey: Bool) -> some View {
        // The numbers stand over the columns, so the scale ends below the top of the plot: 4 and one line of number, or two for
        // lengths of time. That room and the room for the names are always there, so nothing moves when another range is chosen.
        let height = Self.fullHeight + GooseSpacing.s4 + (hasTwoLines ? 2 : 1) * line
        let names = GooseSpacing.s4 + 2 * line
        // The frame keeps a line free at the top for the number of a line across, or 6 for the glow, and `scale` takes that back.
        let scale = Self.fullHeight / (height - (guides.isEmpty || nights.isEmpty ? 6 : line))
        let hasNames = layout.isNumbered && !nights.isEmpty
        let shownGuides = guides.map { GooseGuide(at: $0.at * scale, label: $0.label) }
        let unit = !saysUnit ? "" : Self.sharedUnit(nights.map(\.shown)) ?? Self.sharedUnit(nights.compactMap { $0.beside?.shown }) ?? ""
        let ticks = layout.isNumbered || nights.isEmpty ? [] : gooseTickDays(from: layout.first, to: nights.last?.day ?? chosen).map {
            GooseTick(at: .moment(GooseNightLayout.moment($0)), label: GooseFormatter.axisDate($0))
        }
        return VStack(spacing: GooseSpacing.s4) {
            GooseChartFrame(
                unit: unit,
                height: height + (unit.isEmpty ? 0 : gooseFrameLine) + (ticks.isEmpty ? 0 : gooseFrameLine),
                axis: .clock(start: layout.start, end: layout.end, zone: .utc),
                // Without a night there is no scale either.
                guides: nights.isEmpty ? [] : GooseGuideNumbers.lines(shownGuides),
                ticks: ticks,
                read: { reading(at: $0, layout: layout) },
                emptyReason: nights.isEmpty ? .noNights : nil
            ) { area in
                ZStack {
                    columns(area, layout: layout, scale: scale)
                    GooseGuideNumbers(area: area, guides: shownGuides, most: area.size.width / 4, hidden: guidesInKey, fit: $fit)
                }
            }
            if hasNames { dayNames(layout) }
        }
        // The base line stands where it does with names under it.
        .padding(.bottom, hasNames ? 0 : names - (ticks.isEmpty ? 0 : gooseFrameLine))
        .contentShape(Rectangle())
        // Beside the frame's own reading finger: a tap opens, a finger moved sideways reads.
        .simultaneousGesture(SpatialTapGesture().onEnded { tap in
            // The plot is one area: a tap anywhere takes the nearest night.
            if !nights.isEmpty { open(layout.day(at: tap.location.x)) }
        })
        .accessibilityRepresentation {
            VStack {
                if nights.isEmpty {
                    Text(verbatim: GooseMissing.noNights.text)
                } else if !guides.isEmpty {
                    Text(verbatim: guides.map(\.label).joined(separator: ", "))
                }
                ForEach(nights, id: \.day) { night in
                    Button(words(night)) { open(night.day) }
                        .accessibilityAddTraits(night.day == chosen ? .isSelected : [])
                }
            }
        }
    }

    // MARK: - Drawing

    @ViewBuilder
    private func columns(_ area: GoosePlotArea, layout: GooseNightLayout, scale: Double) -> some View {
        let base = area.y(0)
        ZStack {
            Canvas { context, _ in
                for night in nights {
                    draw(night, area: area, layout: layout, scale: scale, in: &context)
                }
            }
            ForEach(nights, id: \.day) { night in
                let pair = columns(of: night, layout)
                ForEach(pair.indices, id: \.self) { index in
                    let x = area.x(.moment(GooseNightLayout.moment(night.day))) + pair[index].offset
                    switch pair[index].column {
                    // Two numbers side by side do not fit. A finger reads them.
                    case .bar(let share) where layout.isNumbered && !isPaired:
                        GoosePlotLabel(x: x, y: area.y(share * scale) - GooseSpacing.s4, edge: .bottom) {
                            number(night)
                                .onGeometryChange(for: Double.self) { Double($0.size.width) } action: { numberWidths[night.day] = $0 }
                        }
                    case .none where layout.hasRoomForDash:
                        GoosePlotLabel(x: x, y: base - GooseSpacing.s4, edge: .bottom) {
                            GooseText(GooseFormatter.noValue, role: .axis)
                        }
                    case .waiting where layout.isNumbered:
                        GoosePlotLabel(x: x, y: base - GooseSpacing.s4, edge: .bottom) { GoosePlaceholder(width: pair[index].width) }
                    default:
                        EmptyView()
                    }
                }
            }
        }
    }

    /// One column of a day: what it shows, how far its middle is from the middle of the day, and how wide it is.
    private struct Column {
        let column: GooseNightColumn
        let offset: CGFloat
        let width: CGFloat
        let isSecond: Bool
    }

    private func columns(of night: GooseNight, _ layout: GooseNightLayout) -> [Column] {
        guard isPaired else {
            return [Column(column: GooseNightColumn(night), offset: 0,
                           width: night.day == chosen ? layout.chosenWidth : layout.columnWidth, isSecond: false)]
        }
        let second = night.beside.map { GooseNightColumn($0.shown, height: $0.height) } ?? GooseNightColumn.none
        return [Column(column: GooseNightColumn(night), offset: -layout.pairOffset, width: layout.pairWidth, isSecond: false),
                Column(column: second, offset: layout.pairOffset, width: layout.pairWidth, isSecond: true)]
    }

    private func draw(_ night: GooseNight, area: GoosePlotArea, layout: GooseNightLayout, scale: Double, in context: inout GraphicsContext) {
        let isChosen = night.day == chosen, base = area.y(0)
        for one in columns(of: night, layout) {
            let width = one.width
            let x: CGFloat = area.x(.moment(GooseNightLayout.moment(night.day))) + one.offset - width / 2
            switch one.column {
            case .bar(let share):
                let hue = theme.color(one.isSecond ? besideColour ?? .textSecondary : tone(share)), top = area.y(share * scale)
                context.fill(Path(CGRect(x: x, y: top, width: width, height: base - top)),
                             with: .linearGradient(Gradient(colors: [hue.opacity(isChosen ? 0.9 : 0.6), hue.opacity(0.04)]),
                                                   startPoint: CGPoint(x: x, y: top), endPoint: CGPoint(x: x, y: base)))
                if isChosen {
                    var edge = Path()
                    edge.move(to: CGPoint(x: x, y: top))
                    edge.addLine(to: CGPoint(x: x + width, y: top))
                    drawGlowingCurve(edge, colour: hue, in: &context)
                } else {
                    context.fill(Path(CGRect(x: x, y: top - 1, width: width, height: 2)), with: .color(hue.opacity(0.6)))
                }
            case .unscored:
                let top = area.y(scale)
                context.stroke(Path(CGRect(x: x, y: top, width: width, height: base - top)), with: .color(theme.color(.textTertiary)),
                               style: StrokeStyle(lineWidth: 1.25, dash: [3, 4]))
            case .none:
                // Too narrow for the dash itself.
                if !layout.hasRoomForDash {
                    context.fill(Path(CGRect(x: x, y: base - line / 2, width: width, height: 1.5)), with: .color(theme.color(.textTertiary)))
                }
            case .waiting:
                break
            }
        }
    }

    /// The names of two values a day, and the lines whose numbers do not fit in the plot.
    private func key(_ guidesInKey: Bool) -> some View {
        let first: GooseColorRole = if case .domain(let role) = colour { role } else { .textPrimary }
        return GooseFlowLayout(spacing: GooseSpacing.s16, lineSpacing: GooseSpacing.s4) {
            if isPaired, let names {
                keyEntry(names.first, first)
                keyEntry(names.second, besideColour ?? .textSecondary)
            }
            ForEach(linesInKey(guidesInKey), id: \.self) { GooseGuideKeyEntry(text: $0) }
        }
        .padding(.horizontal, GooseSpacing.pageMargin)
        // Each day says both names with their values, and the plot says its lines in either form.
        .accessibilityHidden(true)
    }

    private func keyEntry(_ name: String, _ colour: GooseColorRole) -> some View {
        HStack(spacing: GooseSpacing.s8) {
            Circle().fill(theme.color(colour)).frame(width: 8, height: 8)
            GooseText(name, role: .detail)
        }
    }

    private func tone(_ share: Double) -> GooseColorRole {
        switch colour {
        case .bands: GooseRecoveryBands.role(share * 100)
        case .domain(let role): role
        }
    }

    // MARK: - Words

    /// Lengths of time: `7h` over `40m`. Two values a day have no numbers.
    private var hasTwoLines: Bool {
        !isPaired && nights.contains { if case .value(let readout) = $0.shown { readout.parts.count > 1 } else { false } }
    }

    /// A length of time takes two lines, `7h` over `40m`. A number whose unit is the same on every night stands alone: the unit
    /// is said once, by the figure over the plot, or by the plot itself with `saysUnit`.
    private func number(_ night: GooseNight) -> some View {
        let color: GooseColorRole = night.day == chosen ? .textPrimary : .textSecondary
        return VStack(spacing: 0) {
            if case .value(let readout) = night.shown {
                if Self.sharedUnit(nights.map(\.shown)) != nil, let part = readout.parts.first {
                    GooseText(GooseReadout(parts: [GooseReadoutPart(number: part.number)]), role: .axis, color: color)
                } else {
                    ForEach(readout.parts.indices, id: \.self) { index in
                        GooseText(GooseReadout(parts: [readout.parts[index]]), role: .axis, color: color)
                    }
                }
            }
        }
    }

    /// The unit that every number has, and nothing when they differ, have none or come in two parts.
    static func sharedUnit(_ values: [GooseShown]) -> String? {
        var unit: String?
        for shown in values {
            guard case .value(let readout) = shown.withReason() else { continue }
            guard readout.parts.count == 1, let own = readout.parts[0].unit, unit == nil || unit == own else { return nil }
            unit = own
        }
        return unit
    }

    /// The weekday and the date under each column. In very large text every second or third one, back from the last.
    private func dayNames(_ layout: GooseNightLayout) -> some View {
        let step = max(1, Int((28 * line / 16 / layout.pitch).rounded(.up)))
        return ZStack {
            ForEach(nights.indices, id: \.self) { index in
                if (nights.count - 1 - index) % step == 0 {
                    let day = nights[index].day, color: GooseColorRole = day == chosen ? .textPrimary : .textTertiary
                    GoosePlotLabel(x: layout.x(day), y: 0, edge: .top) {
                        VStack(spacing: 0) {
                            GooseText(GooseFormatter.weekday(day), role: .axis, color: color)
                            GooseText(String(day.components.day), role: .axis, color: color)
                        }
                    }
                }
            }
        }
        .frame(height: line * 2)
    }

    private func reading(at position: GoosePlotPosition, layout: GooseNightLayout) -> GoosePlotReading? {
        let day = layout.day(at: position)
        guard let night = nights.first(where: { $0.day == day }) else { return nil }
        return GoosePlotReading(title: GooseFormatter.shortDate(day, today: today), values: values(night))
    }

    /// One value, or both with their names.
    private func values(_ night: GooseNight) -> [(name: String, shown: GooseShown)] {
        guard isPaired else { return [(name: "", shown: night.shown.withReason())] }
        // A day that has no second value was given none.
        return [(name: names?.first ?? "", shown: night.shown.withReason()),
                (name: names?.second ?? "", shown: (night.beside?.shown ?? .missing(.notLoaded)).withReason())]
    }

    /// `Sat 19 Dec, Caffeine, Semaglutide (SC Weekly), Recovery 72% the morning after`
    private func words(_ night: GooseNight) -> String {
        let taken = doses.filter { $0.days.contains(night.day) }.map(\.name)
        var value = values(night).map { [$0.name, $0.shown.aloud()].filter { !$0.isEmpty }.joined(separator: " ") }.joined(separator: ", ")
        if let spoken { value = "\(spoken) \(value)" }
        if !doses.isEmpty, case .value = night.shown.withReason() { value += " \(Self.morningAfter)" }
        return ([GooseFormatter.shortDate(night.day, today: today)] + taken + [value]).joined(separator: ", ")
    }
}
