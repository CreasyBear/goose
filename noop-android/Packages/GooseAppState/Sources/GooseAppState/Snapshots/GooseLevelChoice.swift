import Foundation
import GooseBiohack

/// Which compounds one plot of levels draws, and which it only names. The palette has four colours and repeats them, so a plot
/// has at most four curves and never two of one colour. Every page and both phones ask here, so two pages about one moment draw
/// the same curves.
public struct GooseLevelChoice: Encodable, Sendable, Hashable {
    public struct Curve: Encodable, Sendable, Hashable {
        public let compoundId: String
        /// The palette slot, as every snapshot gives it (`GooseCompoundPlaces`).
        public let slot: Int
        /// The level as a share of the compound's own peak: at the moment the choice is for, or the highest of a past day.
        public let share: Double

        public init(compoundId: String, slot: Int, share: Double) {
            self.compoundId = compoundId
            self.slot = slot
            self.share = share.isFinite ? max(0, share) : 0
        }

        /// `samples` are shares of the compound's peak, evenly over the window (`GooseStreamChannel.samples`). `moment` is now, or
        /// bedtime on Recovery. A past day has none.
        public init(compoundId: String, slot: Int, samples: Float32Samples, windowStart: Int64, windowEnd: Int64, moment: Int64?) {
            let levels = samples.values.map { $0.isFinite ? max(0, Double($0)) : 0 }
            let highest = levels.max() ?? 0
            var level = highest
            if let moment, levels.count > 1 {
                let epochs = GoosePkSampling.sampleEpochs(start: windowStart, span: windowEnd - windowStart, count: levels.count)
                level = GoosePkSampling.interpolate(Array(zip(epochs, levels)), at: [moment])[0]
            }
            // The peak is read every 15 minutes, so a sample between two readings can lie a little above it.
            self.init(compoundId: compoundId, slot: slot, share: level / max(1, highest))
        }
    }

    public static let most = 4

    /// In the order they were chosen. The lanes under the plot begin with these, in this order.
    public private(set) var drawn: [Curve] = []
    /// The rest, the highest share first: the names under the plot, and the lanes after the drawn ones.
    public private(set) var notDrawn: [Curve] = []

    /// `figure` is the compound the page's figure is about. It comes first whatever its share, and is left out only when it has no
    /// curve here. Then the highest share, and on a tie the lower place. One whose colour is on the plot is passed over.
    public init(_ curves: [Curve], figure: String? = nil) {
        func isFigure(_ curve: Curve) -> Bool {
            figure.map { curve.compoundId.caseInsensitiveCompare($0) == .orderedSame } ?? false
        }
        let ordered = curves.sorted { one, other in
            if isFigure(one) != isFigure(other) { return isFigure(one) }
            if one.share != other.share { return one.share > other.share }
            return one.slot == other.slot ? one.compoundId < other.compoundId : one.slot < other.slot
        }
        let palette = GooseColorRoles.dark.compoundPalette
        var colours = Set<RGBA8>()
        for curve in ordered {
            let colour = palette[Int(GooseScheduleSlots.floorMod(Int64(curve.slot), Int64(palette.count)))]
            if drawn.count < Self.most, colours.insert(colour).inserted { drawn.append(curve) } else { notDrawn.append(curve) }
        }
    }

    /// From the curves a page holds, over the window they were sampled in.
    public init(_ channels: [GooseStreamChannel], windowStart: Int64, windowEnd: Int64, moment: Int64?, figure: String? = nil) {
        self.init(channels.map {
            Curve(compoundId: $0.compoundId, slot: $0.slot, samples: $0.samples, windowStart: windowStart, windowEnd: windowEnd, moment: moment)
        }, figure: figure)
    }
}
