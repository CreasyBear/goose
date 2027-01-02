import GooseAppState
import SwiftUI

/// N synchronized Cartesian lanes over one time domain: one canvas, one top `Now`/`Cutoff` pill rail, one bottom
/// tick ruler and one shared red scrub needle that crosses every lane.
public struct CompositePlotSpec: Sendable {
    public enum Style: Sendable, Equatable {
        /// Draw what the lane's `PlotSpec.Mode` says (line, stage blocks, bars).
        case auto
        /// A smooth area wash under a crisp line, for engine-computed PK concentration curves.
        case pkEnvelope
    }

    public struct Lane: Sendable, Identifiable {
        public let id: String
        public let title: String?
        public let unit: String?
        public let plot: PlotSpec
        public let weight: CGFloat
        public let style: Style
        /// The caption's ink. Nil draws the plot's meta grey, as every caption did before; a screen sets it to say
        /// whose lane this is in that series' own colour (a compound's lane in its compound ink).
        public let captionColor: RGBA8?
        /// How this lane's values are printed in the scrub readout. Nil is the plot's own number
        /// (`CorePlotTrace.defaultValueFormat`, nought to two fraction digits), which is what every lane in the app
        /// used before this and what every lane but one still uses. A lane whose samples are a level in a compound's
        /// own unit sets `GooseFormat.level` here, so a blood alcohol reads `0.016 g/dL` and not `0.02`.
        public let valueFormat: (@Sendable (Double) -> String)?
        /// Which value the scrub readout reads at an instant between two samples (`CorePlotTrace.value`).
        public let scrubReading: ScrubReading

        /// How a scrub reads a lane between two samples. Either way an exact hit is the sample, and nothing is read
        /// across a gap, an off-wrist span or a missing sample.
        public enum ScrubReading: Sendable, Equatable {
            /// The nearer of the two samples, as every plot in the app has always read: a heart rate, an HRV, a sleep
            /// stage is a measurement taken at a sample's instant, and the readout prints one that was taken.
            case nearerSample
            /// Linear between the two samples: a PK level is a curve, and a reading that names a time prints the level
            /// at that time (`TodayHorologyDial.levelAt`, Android's `valueAtCursor`). The Doses chart's lanes.
            case linear
        }

        public init(id: String, title: String? = nil, unit: String? = nil, plot: PlotSpec, weight: CGFloat = 1,
                    style: Style = .auto, captionColor: RGBA8? = nil,
                    valueFormat: (@Sendable (Double) -> String)? = nil, scrubReading: ScrubReading = .nearerSample) {
            (self.id, self.title, self.unit, self.plot) = (id, title, unit, plot)
            self.weight = weight.isFinite ? max(0.1, weight) : 1
            self.style = style
            self.captionColor = captionColor
            self.valueFormat = valueFormat
            self.scrubReading = scrubReading
        }

        /// The same lane with its caption in `color` (nil: the plot's grey). Its value formatter travels with it: the
        /// Doses chart re-captions every lane in its compound's ink after building it.
        public func captioned(_ color: RGBA8?) -> Lane {
            Lane(id: id, title: title, unit: unit, plot: plot, weight: weight, style: style, captionColor: color,
                 valueFormat: valueFormat, scrubReading: scrubReading)
        }

        /// The words the plot prints in the lane's caption strip: `title · unit`. Nil when the lane has no title.
        var caption: String? { title.map { GooseCartesianPlotCaption.text(title: $0, unit: unit) } }

        /// The caption's ink on `theme`: the lane's own, else the plot's meta grey (`theme.color(.coreMeta)`).
        func captionInk(_ theme: GooseSwiftUITheme) -> RGBA8 { captionColor ?? theme.roles[.coreMeta] }

        /// A finite value inside the domain. A lane without one (no SpO2 on this strap) collapses, never draws zero.
        public var hasData: Bool {
            plot.lanes.contains { lane in
                lane.samples.contains { plot.domain.contains($0.utcMs) && $0.value?.isFinite == true }
                    || (lane.rawSamples?.contains { plot.domain.contains($0.utcMs) && $0.value?.isFinite == true } == true)
                    || (lane.envelope?.points.contains { plot.domain.contains($0.epochMs) && $0.low.isFinite && $0.high.isFinite } == true)
            } || plot.envelopeBands.contains {
                $0.points.contains { plot.domain.contains($0.epochMs) && $0.low.isFinite && $0.high.isFinite }
            }
        }
    }

    public let domain: ClosedRange<Int64>
    public let lanes: [Lane]
    public let markers: [PlotSpec.VerticalMarker]
    public let axisFormat: AxisFormat
    public let axisLabels: [String]
    public let showsRuler: Bool
    public let timeZone: TimeZone
    public let cursor: Int64?
    public let spoken: String
    public let action: CoreAction?
    public let focusedSeriesId: String?
    /// What joins the scrub readout's clauses. `", "`, the plot's own, for every plot but the Doses charts, which pass
    /// `levelReadingSeparator`: Today's separator, the one Android's Doses chart reading uses too.
    public let readoutSeparator: String
    /// True leaves out of the scrub readout every value that prints as zero (`0`): a chart of levels lists only what is
    /// on board at the needle, as Android's Doses chart reading does (`CompositePlotSpec.omitsZeroReadings`, its
    /// `compositeReading`). False, the default, reads every lane, as every other plot does.
    public let omitsZeroReadings: Bool
    /// True joins a clause's name, number and unit with no-break spaces (`Alcohol 0.016 g/dL` never wraps inside), the
    /// rule Today's lines follow and Android's Doses reading too (`CompositePlotSpec.keepsClausesWhole`). False, the
    /// default, joins them with plain spaces, as every other plot does.
    public let keepsClausesWhole: Bool

    /// ` · ` with a no-break space before the dot, so a wrapped reading never starts a line with it: Android's
    /// `TodayDialLogic.SEPARATOR`, which both phones' Doses chart readings use.
    public static let levelReadingSeparator = "\u{00A0}· "

    public init(domain: ClosedRange<Int64>, lanes: [Lane], markers: [PlotSpec.VerticalMarker] = [],
                axisFormat: AxisFormat = .clock24h, axisLabels: [String] = [], showsRuler: Bool = true,
                timeZone: TimeZone = .current, cursor: Int64? = nil, spoken: String, action: CoreAction? = nil,
                readoutSeparator: String = ", ", omitsZeroReadings: Bool = false, keepsClausesWhole: Bool = false,
                focusedSeriesId: String? = nil) {
        self.readoutSeparator = readoutSeparator
        self.omitsZeroReadings = omitsZeroReadings
        self.keepsClausesWhole = keepsClausesWhole
        self.focusedSeriesId = focusedSeriesId
        self.domain = domain
        self.lanes = lanes.map { lane in
            guard lane.plot.domain != domain else { return lane }
            let p = lane.plot
            let rebased = PlotSpec(mode: p.mode, domain: domain, lanes: p.lanes, quartiles: p.quartiles, gaps: p.gaps,
                                   cursor: p.cursor, spoken: p.spoken, action: p.action, axisLabels: p.axisLabels,
                                   eventTimes: p.eventTimes, verticalMarkers: p.verticalMarkers,
                                   envelopeBands: p.envelopeBands, axisFormat: p.axisFormat,
                                   showsAxisLabels: p.showsAxisLabels, circularDialConfig: p.circularDialConfig,
                                   focusedSeriesId: p.focusedSeriesId, phaseBands: p.phaseBands)
            // Rebasing a lane's domain must not drop what the lane knows about itself, its value formatter included.
            return Lane(id: lane.id, title: lane.title, unit: lane.unit, plot: rebased, weight: lane.weight, style: lane.style,
                        captionColor: lane.captionColor, valueFormat: lane.valueFormat, scrubReading: lane.scrubReading)
        }
        (self.markers, self.axisFormat, self.axisLabels, self.showsRuler) = (markers, axisFormat, axisLabels, showsRuler)
        (self.timeZone, self.cursor, self.spoken, self.action) = (timeZone, cursor, spoken, action)
    }

    /// One legacy `GoosePlot` is a composite of one lane: its markers move to the rail, its labels to the ruler.
    init(legacy model: PlotSpec) {
        let labels = model.resolvedAxisLabels()
        self.init(domain: model.domain, lanes: [Lane(id: "plot", plot: model)], markers: model.verticalMarkers,
                  axisFormat: model.axisFormat, axisLabels: model.axisLabels, showsRuler: !labels.isEmpty,
                  cursor: model.cursor, spoken: model.spoken, action: model.action,
                  focusedSeriesId: model.focusedSeriesId)
    }

    /// The same plot with each lane (and its index) passed through `transform`: how a screen sets what only it knows,
    /// such as a lane's caption colour, on a spec a model built.
    func mapLanes(_ transform: (Int, Lane) -> Lane) -> CompositePlotSpec {
        CompositePlotSpec(domain: domain, lanes: lanes.enumerated().map { transform($0.offset, $0.element) },
                          markers: markers, axisFormat: axisFormat, axisLabels: axisLabels, showsRuler: showsRuler,
                          timeZone: timeZone, cursor: cursor, spoken: spoken, action: action,
                          readoutSeparator: readoutSeparator, omitsZeroReadings: omitsZeroReadings,
                          keepsClausesWhole: keepsClausesWhole, focusedSeriesId: focusedSeriesId)
    }

    var showsRail: Bool {
        markers.contains { $0.pillAtTop && $0.label?.isEmpty == false && domain.contains($0.epochMs) }
    }

    func effectiveFocusedId(for lane: Lane) -> String? {
        guard let focused = focusedSeriesId ?? lane.plot.focusedSeriesId else { return nil }
        if lane.plot.lanes.contains(where: { $0.seriesId != nil }) { return focused }
        if lanes.contains(where: { $0.id == focused }) && lane.id != focused { return "__unfocused_peer__" }
        return nil
    }

    func shouldDrawCaption(for lane: Lane) -> Bool {
        guard let focused = focusedSeriesId ?? lane.plot.focusedSeriesId else { return true }
        if lane.plot.lanes.contains(where: { $0.seriesId != nil }) {
            return lane.plot.lanes.contains { $0.seriesId == focused }
        }
        if lanes.contains(where: { $0.id == focused }) { return lane.id == focused }
        return true
    }

    /// `"21:07, HR 52 bpm, HRV 48 ms"`: the scrub time, then every lane that has an honest value there (focused first).
    func readout(at cursor: Int64?, lanes resolved: [CartesianResolvedLane]) -> String {
        guard let cursor, domain.contains(cursor) else { return "" }
        let time = axisFormat.format(epochMs: cursor, domainStartMs: domain.lowerBound, timeZone: timeZone)
        let space = keepsClausesWhole ? "\u{00A0}" : " "
        let ordered: [CartesianResolvedLane]
        if let focused = focusedSeriesId {
            let matching = resolved.filter {
                $0.lane.id == focused || $0.lane.plot.lanes.contains { $0.seriesId == focused }
            }
            let peers = resolved.filter {
                $0.lane.id != focused && !$0.lane.plot.lanes.contains { $0.seriesId == focused }
            }
            ordered = matching + peers
        } else {
            ordered = resolved
        }
        let values = ordered.compactMap { lane -> String? in
            let text = laneReadout(lane, at: cursor, space: space)
            guard !text.isEmpty else { return nil }
            return lane.lane.title.map { "\($0)\(space)\(text)" } ?? text
        }
        return ([time] + values).joined(separator: readoutSeparator)
    }

    private func laneReadout(_ lane: CartesianResolvedLane, at cursor: Int64, space: String) -> String {
        let effectiveFocus = focusedSeriesId ?? lane.lane.plot.focusedSeriesId
        guard let effectiveFocus, lane.trace.lanes.count > 1 else {
            return lane.trace.readout(at: cursor, domain: domain, format: lane.lane.valueFormat,
                                      reading: lane.lane.scrubReading, separator: readoutSeparator,
                                      omitsZero: omitsZeroReadings, space: space)
        }
        if lane.trace.isOffWrist(cursor) { return String(localized: "Off wrist") }
        let number = lane.lane.valueFormat ?? CorePlotTrace.defaultValueFormat
        let specs = lane.lane.plot.lanes
        let indices = Array(lane.trace.lanes.indices)
        let orderedIndices = indices.filter { specs[$0].seriesId == effectiveFocus }
            + indices.filter { specs[$0].seriesId != effectiveFocus }
        return orderedIndices.compactMap { index -> String? in
            guard let point = lane.trace.value(in: lane.trace.lanes[index], at: cursor, domain: domain,
                                               reading: lane.lane.scrubReading) else { return nil }
            let text = number(point.value)
            if omitsZeroReadings, !text.isEmpty, text.allSatisfy({ $0 == "0" || $0 == "." || $0 == "," }) { return nil }
            return point.unit.isEmpty ? text : "\(text)\(space)\(point.unit)"
        }.joined(separator: readoutSeparator)
    }
}

/// The lane caption's one style: its face, its words and where it starts in the strip. A screen that measures a
/// caption, or lays its own words beside one, reads these rather than copying them.
enum GooseCartesianPlotCaption {
    static let font = Font.system(size: 10, weight: .semibold).monospacedDigit()
    static let separator = " · "
    /// From the strip's left edge to the first letter.
    static let inset: CGFloat = 2

    static func text(title: String, unit: String?) -> String {
        [title, unit].compactMap { $0 }.joined(separator: separator)
    }
}
