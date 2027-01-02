import Foundation
import GooseBiohack

/// The PK overlay as data: each compound's level over one window as a percentage of its own peak there. Built from the
/// doses as they were logged (route, formulation, fed state) and the wearer's own compounds and overrides, so the screen
/// only draws it.
public struct PkOverlaySnapshot: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public struct Lane: Codable, Sendable, Hashable {
        public var compoundId: String
        public var slot: Int
        /// Percent of the lane's own peak in the window, one value per `epochsSec`, 0 to 100.
        public var percentOfPeak: [Double]
        /// That peak, in `displayUnitLabel`.
        public var peakCanonical: Double
        public var displayUnitLabel: String

        public init(compoundId: String, slot: Int, percentOfPeak: [Double], peakCanonical: Double,
                    displayUnitLabel: String) {
            self.compoundId = compoundId
            self.slot = slot
            self.percentOfPeak = percentOfPeak
            self.peakCanonical = peakCanonical
            self.displayUnitLabel = displayUnitLabel
        }
    }

    public var startEpochSec: Int64
    public var endEpochSec: Int64
    public var epochsSec: [Int64]
    /// Most recently dosed first.
    public var lanes: [Lane]
    /// `Assumes 75 kg`, beside the lane of alcohol. Nil when the weight was given, or there is no such lane.
    public var weightAssumed: String?

    public init(startEpochSec: Int64, endEpochSec: Int64, epochsSec: [Int64], lanes: [Lane], weightAssumed: String? = nil) {
        self.startEpochSec = startEpochSec
        self.endEpochSec = endEpochSec
        self.epochsSec = epochsSec
        self.lanes = lanes
        self.weightAssumed = weightAssumed
    }

    /// The empty overlay: a window with nothing drawn in it.
    public static func empty(startEpochSec: Int64, endEpochSec: Int64) -> PkOverlaySnapshot {
        PkOverlaySnapshot(startEpochSec: startEpochSec, endEpochSec: endEpochSec, epochsSec: [], lanes: [])
    }

    /// The compounds a dose was logged of, most recent first, whether or not they have a curve.
    public static func compoundIds(_ input: SubstancesInputs) -> [String] {
        let resolver = GooseCompoundResolver(customCompounds: input.customCompounds, compoundOverrides: input.compoundOverrides)
        var ids: [String] = []
        for dose in input.doses.sorted(by: { $0.takenAtEpochSec > $1.takenAtEpochSec }) {
            let id = resolver.canonicalId(dose.compoundId)
            if !ids.contains(id) { ids.append(id) }
        }
        return ids
    }

    /// `compoundIds` picks and orders the lanes. Every one that has a curve gets a lane, however many there are: pages count these lanes
    /// and list them, so one left out here is missing from a number. How many a plot draws is the plot's to say (`GooseLevelChoice`).
    /// A compound with no kinetic model (creatine's tissue store, magnesium's homeostatic intake) has no curve to draw and so no
    /// lane; a dosed one that has decayed to nothing keeps its lane at 0 %. An ethanol lane uses `input.bodyContext`, like the
    /// Substances river.
    public static func build(_ input: SubstancesInputs, startEpochSec: Int64, endEpochSec: Int64, compoundIds: [String])
        throws -> PkOverlaySnapshot {
        guard endEpochSec > startEpochSec else { throw GooseSnapshotError.invalid("overlay window") }
        let resolver = GooseCompoundResolver(customCompounds: input.customCompounds, compoundOverrides: input.compoundOverrides)
        let step = max(900, (endEpochSec - startEpochSec) / 72)
        let epochs = Array(stride(from: startEpochSec, through: endEpochSec, by: Int(step)))
        let groups = GoosePkSampling.groupByCompound(try input.doses.map { try $0.pkInput() },
                                                     customCompounds: resolver.customCompounds, compoundOverrides: resolver.overrides)
        let slots = GooseCompoundPlaces.slots(input.compoundPlaces, drawing: groups, customCompounds: resolver.customCompounds)
        let lanes = try compoundIds.compactMap { id -> Lane? in
            guard let group = groups.first(where: { $0.spec.id == resolver.canonicalId(id) }), GoosePkSampling.isDrawn(group.spec) else {
                return nil
            }
            let lookback = GoosePkSampling.lookbackStart(group.spec, windowStart: startEpochSec)
            let doses = group.doses.filter { $0.takenAtEpochSec >= lookback && $0.takenAtEpochSec <= endEpochSec }
            let levels = try GoosePkSampling.levels(group.spec, doses, at: epochs, meals: input.mealEpochsSec,
                                                    bodyContext: input.bodyContext).central
            guard let peak = levels.max(), peak > 0 else { return nil }
            return Lane(compoundId: group.spec.id, slot: slots[group.spec.id] ?? 0,
                        percentOfPeak: levels.map { min(100, max(0, $0 / peak * 100)) }, peakCanonical: peak,
                        displayUnitLabel: GoosePkSampling.displayUnitLabel(group.spec))
        }
        let drawn = groups.map(\.spec).filter { spec in lanes.contains { $0.compoundId == spec.id } }
        return PkOverlaySnapshot(startEpochSec: startEpochSec, endEpochSec: endEpochSec, epochsSec: epochs, lanes: lanes,
                                 weightAssumed: input.bodyContext.weightAssumed(for: drawn))
    }
}
