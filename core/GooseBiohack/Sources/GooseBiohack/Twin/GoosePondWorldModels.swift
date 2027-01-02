// `twin/GoosePondWorldModels.kt`: the `192x120` Pocket Pond value types. World coordinates are Kotlin `Float`s (R6 §1.6
// H6), kept as `Float` here.

/// The 6 shoreline landmark slots around the cove.
public enum PondSlotId: String, Sendable, Hashable, CaseIterable, Codable {
    case northRidge = "NORTH_RIDGE", northeastTerrace = "NORTHEAST_TERRACE", westBank = "WEST_BANK", eastClearing = "EAST_CLEARING",
         southwestSpit = "SOUTHWEST_SPIT", southPier = "SOUTH_PIER"

    private var row: (anchorX: Int, anchorY: Int, standX: Float, standY: Float, waterX: Float, waterY: Float, label: String) {
        switch self {
        case .northRidge: (42, 28, 54, 38, 72, 55, "N · Ridge")
        case .northeastTerrace: (148, 29, 132, 39, 120, 56, "NE · Terrace")
        case .westBank: (24, 66, 39, 71, 58, 68, "W · Cove")
        case .eastClearing: (166, 66, 149, 71, 134, 68, "E · Woods")
        case .southwestSpit: (44, 99, 59, 95, 75, 83, "SW · Spit")
        case .southPier: (108, 95, 108, 88, 102, 75, "S · Jetty")
        }
    }

    public var anchorX: Int { row.anchorX }
    public var anchorY: Int { row.anchorY }
    public var standX: Float { row.standX }
    public var standY: Float { row.standY }
    public var waterX: Float { row.waterX }
    public var waterY: Float { row.waterY }
    public var compassLabel: String { row.label }
}

/// Six real-data habit landmarks derived at read time.
public enum PondLandmarkId: String, Sendable, Hashable, CaseIterable, Codable {
    case moonShrine = "MOON_SHRINE", espressoShack = "ESPRESSO_SHACK", sailingPier = "SAILING_PIER", cozyCampfire = "COZY_CAMPFIRE",
         cedarTrack = "CEDAR_TRACK", labGreenhouse = "LAB_GREENHOUSE"

    private var row: (slot: PondSlotId, tile: PondLandmarkTile, accent: TwinSignalRole, name: String, short: String, portal: QuipPortal,
                      badge: String) {
        switch self {
        case .moonShrine: (.northRidge, .moonShrine, .sleep, "Magnesium Moon-Shrine", "Moon-Shrine", .sleepDetail, "SLEEP ›")
        case .espressoShack: (.northeastTerrace, .espressoShack, .copperWarning, "Braun Espresso Shack", "Espresso Shack", .pkBodyLoad,
                              "PK CURVE ›")
        case .sailingPier: (.southPier, .sailingPier, .strain, "Fremantle Sailing Pier", "Sailing Pier", .sailingTelemetry, "SAILING ›")
        case .cozyCampfire: (.westBank, .cozyCampfire, .copperWarning, "Cozy Campfire & Hammock", "Campfire", .recoveryDetail,
                             "RECOVERY ›")
        case .cedarTrack: (.eastClearing, .cedarTrack, .recoveryLow, "Cedar Sauna & Track", "Cedar Track", .strainDetail, "STRAIN ›")
        case .labGreenhouse: (.southwestSpit, .labGreenhouse, .labActive, "N-of-1 Lab Greenhouse", "Lab Greenhouse", .nof1Lab, "LAB ›")
        }
    }

    public var defaultSlot: PondSlotId { row.slot }
    public var tile: PondLandmarkTile { row.tile }
    public var accentRole: TwinSignalRole { row.accent }
    public var displayName: String { row.name }
    public var shortLabel: String { row.short }
    public var portal: QuipPortal { row.portal }
    public var portalBadgeLabel: String { row.badge }
}

public enum PondBehaviorMode: String, Sendable, Hashable, CaseIterable {
    case perchIdle = "PERCH_IDLE", walkToLandmark = "WALK_TO_LANDMARK", swimCove = "SWIM_COVE", dwellAtLandmark = "DWELL_AT_LANDMARK",
         napByCampfire = "NAP_BY_CAMPFIRE", steerToTap = "STEER_TO_TAP", honkBurst = "HONK_BURST"
}

public enum PondCameoSpecies: String, Sendable, Hashable, CaseIterable {
    case none = "NONE", perthBlackSwan = "PERTH_BLACK_SWAN", lilypadFrog = "LILYPAD_FROG"
}

public enum PondEcologyTier: String, Sendable, Hashable, CaseIterable {
    case rest = "REST", steady = "STEADY", high = "HIGH"
}

public enum PondTapTargetKind: String, Sendable, Hashable, CaseIterable {
    case gooseHonk = "GOOSE_HONK", landmarkSelect = "LANDMARK_SELECT", cameoSelect = "CAMEO_SELECT",
         openWaterOrShore = "OPEN_WATER_OR_SHORE"
}

/// Unlock projection inputs assembled from the store and `ActivityUnlockLedger`.
package struct PondLandmarkUnlockInputs: Sendable, Hashable {
    package var ledger: UnlockLedgerEvaluation
    package var activeStackCount: Int
    package var trialCount: Int
    package var biomarkerPanelCount: Int
    package var sailingSessionCount: Int
    package var hasCustomCaffeineHalfLife: Bool
    package var auditedVerdictCount: Int

    package init(ledger: UnlockLedgerEvaluation, activeStackCount: Int = 0, trialCount: Int = 0, biomarkerPanelCount: Int = 0,
                sailingSessionCount: Int = 0, hasCustomCaffeineHalfLife: Bool = false, auditedVerdictCount: Int? = nil) {
        self.ledger = ledger
        self.activeStackCount = activeStackCount
        self.trialCount = trialCount
        self.biomarkerPanelCount = biomarkerPanelCount
        self.sailingSessionCount = sailingSessionCount
        self.hasCustomCaffeineHalfLife = hasCustomCaffeineHalfLife
        self.auditedVerdictCount = auditedVerdictCount ?? (ledger.confirmedTrialCount + ledger.popperNullVerdictCount)
    }
}

/// Read-time landmark tier and plaque.
public struct PondLandmarkStatus: Sendable, Hashable {
    public var id: PondLandmarkId
    public var slot: PondSlotId
    public var tier: Int
    public var isAutoKindled: Bool
    public var metricSummary: String
    public var plaqueCopy: String

    public init(id: PondLandmarkId, slot: PondSlotId? = nil, tier: Int, isAutoKindled: Bool = false, metricSummary: String,
                plaqueCopy: String) {
        self.id = id
        self.slot = slot ?? id.defaultSlot
        self.tier = tier
        self.isAutoKindled = isAutoKindled
        self.metricSummary = metricSummary
        self.plaqueCopy = plaqueCopy
    }

    public var isUnlocked: Bool { tier >= 1 }
}

/// The `O(1)` overnight wildlife visitor resolved through `SplitMix64`.
struct PondNocturnalCameo: Sendable, Hashable {
    var species: PondCameoSpecies = .none
    var x: Float = 82
    var y: Float = 64
    var facingDir: Int = -1
    var fieldNote: String?
    var hasCompanionFrog = false
    var companionFrogX: Float = 64
    var companionFrogY: Float = 62

    init() {}
}

public struct PondFloraPoint: Sendable, Hashable {
    public var x: Int
    public var y: Int
    public var hasBloom: Bool

    public init(x: Int, y: Int, hasBloom: Bool = false) {
        self.x = x
        self.y = y
        self.hasBloom = hasBloom
    }
}

public enum PondInspectorFocus: Sendable, Hashable {
    case goose
    case landmark(PondLandmarkId)
    case cameo
}

struct PondInspectorCard: Sendable, Hashable {
    var kicker: String
    var title: String
    var subtitle: String
    var body: String
    var portal: QuipPortal
    var portalBadgeLabel: String?
}

/// The Pocket Pond simulation state, stepped at 5 Hz while visible. `(96, 77)` is the porthole keyhole foot anchor.
public struct PondWorldState: Sendable, Hashable {
    public var tick: Int = 0
    public var gooseX: Float = 96
    public var gooseY: Float = 77
    public var targetX: Float = 96
    public var targetY: Float = 77
    public var facingDir: Int = 1
    public var mode: PondBehaviorMode = .perchIdle
    public var modeTicksRemaining: Int = 12
    public var activeLoop: CoreLoopId = .idlePerch
    public var isSwimming = false
    public var nearLandmark: PondLandmarkId?
    public var tapRippleX: Float?
    public var tapRippleY: Float?
    public var tapRippleTicksLeft: Int = 0
    public var dinghyX: Float = 96
    public var dinghyY: Float = 66
    public var dinghyDir: Int = 1
    public var cameoSpecies: PondCameoSpecies = .none
    public var cameoX: Float = 82
    public var cameoY: Float = 64
    public var cameoFacingDir: Int = -1
    public var cameoFieldNote: String?
    public var hasCompanionFrog = false
    public var companionFrogX: Float = 64
    public var companionFrogY: Float = 62

    public init() {}
}

public struct PondTapOutcome: Sendable, Hashable {
    public var state: PondWorldState
    public var targetKind: PondTapTargetKind
    public var focus: PondInspectorFocus
    public var piezoCue: PiezoCueId
}
