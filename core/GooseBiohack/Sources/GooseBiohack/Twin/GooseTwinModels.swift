// `twin/GooseTwinModels.kt`: the twin's pure value contract. `SocketSlot`, `TwinPropId`, `CritterSpeciesId`,
// `SpeciationLineage`, `TwinVoiceRegister` and `GooseTwinPersistedState` already live in `Store/TwinVaultState.swift`
// (the store codec reads them); this file adds the rest of the Kotlin file and the members the engines need.

public enum TwinWearStatus: String, Sendable, Hashable, CaseIterable {
    case scored = "SCORED", settling = "SETTLING", warmingUp = "WARMING_UP", offWrist = "OFF_WRIST", unscoredOther = "UNSCORED_OTHER"
}

public enum TwinRecoveryTier: String, Sendable, Hashable, CaseIterable {
    case high = "HIGH", medium = "MEDIUM", low = "LOW", calibrating = "CALIBRATING"
}

public enum TwinModality: String, Sendable, Hashable, CaseIterable {
    case sailing = "SAILING", running = "RUNNING", cycling = "CYCLING", triathlon = "TRIATHLON", strength = "STRENGTH",
         breathwork = "BREATHWORK", otherAerobic = "OTHER_AEROBIC"
}

/// The 9 twin states on the `P0..P8` ladder: a lower `priority` preempts at once; relaxing waits `minDwellMs`.
public enum TwinStateId: String, Sendable, Hashable, CaseIterable {
    case offWrist = "OFF_WRIST", z4Z5Sprint = "Z4_Z5_SPRINT", breathworkFloat = "BREATHWORK_FLOAT",
         sailingRegatta = "SAILING_REGATTA", batemanWiredEye = "BATEMAN_WIRED_EYE", sleepLoaf = "SLEEP_LOAF",
         postMealPeckGulp = "POST_MEAL_PECK_GULP", caffeinePeak = "CAFFEINE_PEAK", idlePerch = "IDLE_PERCH"

    public var priority: Int { Self.allCases.firstIndex(of: self) ?? 0 }

    public var minDwellMs: Int64 {
        switch self {
        case .offWrist: 10_000
        case .z4Z5Sprint: 20_000
        case .breathworkFloat: 15_000
        case .sailingRegatta, .caffeinePeak, .idlePerch: 30_000
        case .batemanWiredEye, .sleepLoaf: 60_000
        case .postMealPeckGulp: 300_000
        }
    }
}

/// The 9 sprite loops on the `40x40` grid. `defaultFramePeriodMs == 0` is a halted ticker.
public enum CoreLoopId: String, Sendable, Hashable, CaseIterable {
    case idlePerch = "IDLE_PERCH", waddle = "WADDLE", z4Z5Sprint = "Z4_Z5_SPRINT", postMealPeckGulp = "POST_MEAL_PECK_GULP",
         sleepLoaf = "SLEEP_LOAF", batemanWiredEye = "BATEMAN_WIRED_EYE", breathworkFloat = "BREATHWORK_FLOAT",
         honkJump = "HONK_JUMP", offWristSignpost = "OFF_WRIST_SIGNPOST"

    public var defaultFramePeriodMs: Int64 {
        switch self {
        case .idlePerch, .offWristSignpost: 0
        case .waddle, .postMealPeckGulp, .batemanWiredEye: 200
        case .z4Z5Sprint, .honkJump: 125
        case .sleepLoaf: 400
        case .breathworkFloat: 250
        }
    }

    public var frameCount: Int {
        switch self {
        case .honkJump: 6
        case .offWristSignpost: 1
        default: 4
        }
    }
}

public enum TwinBackdropId: String, Sendable, Hashable, CaseIterable {
    case dawnCove = "DAWN_COVE", dayCove = "DAY_COVE", duskCove = "DUSK_COVE", nightCampfireCove = "NIGHT_CAMPFIRE_COVE",
         openWaterRegatta = "OPEN_WATER_REGATTA"
}

extension SocketSlot {
    public var bitSlotIndex: Int { Self.allCases.firstIndex(of: self) ?? 0 }
}

extension TwinPropId {
    public var modalityAffinity: TwinModality? {
        switch self {
        case .captainsHat, .tackingDinghyMount, .seaSprayAura, .polarizedYachtShades: .sailing
        case .carbonRunningShoes, .terrySweatband, .speedLinesAura: .running
        case .pixelRoadBicycle, .draftingTuckCape: .cycling
        case .triAeroHelmet: .triathlon
        case .tinyKettlebell, .chalkClapAura: .strength
        default: nil
        }
    }
}

extension CritterSpeciesId {
    public var wireCode: Int { Self.allCases.firstIndex(of: self) ?? 0 }
}

extension SpeciationLineage {
    public var index: Int { Self.allCases.firstIndex(of: self) ?? 0 }
}

public enum PiezoCueId: String, Sendable, Hashable, CaseIterable {
    case classicHonk = "CLASSIC_HONK", espressoDoubleHonk = "ESPRESSO_DOUBLE_HONK", sleepyLoafMurmur = "SLEEPY_LOAF_MURMUR",
         levelUpUnlockChirp = "LEVEL_UP_UNLOCK_CHIRP", gachaponCrankClick = "GACHAPON_CRANK_CLICK",
         offWristSadHonk = "OFF_WRIST_SAD_HONK"
}

public enum TwinSignalAccentRole: String, Sendable, Hashable, CaseIterable {
    case noneCopperOnly = "NONE_COPPER_ONLY", recoveryTier = "RECOVERY_TIER", labMint = "LAB_MINT", strainCobalt = "STRAIN_COBALT",
         sleepSlate = "SLEEP_SLATE", warningAmber = "WARNING_AMBER"
}

public struct TwinTrialContext: Sendable, Hashable {
    public var trialId: String
    public var compoundName: String
    public var state: ProtocolState
    public var activeDayNumber: Int
    public var loggedConfoundersToday: Set<ConfounderType>

    public init(trialId: String, compoundName: String, state: ProtocolState, activeDayNumber: Int,
                loggedConfoundersToday: Set<ConfounderType> = []) {
        self.trialId = trialId
        self.compoundName = compoundName
        self.state = state
        self.activeDayNumber = activeDayNumber
        self.loggedConfoundersToday = loggedConfoundersToday
    }

    /// True only while dosing or washing out, when trial goggles and confounder guards apply.
    public var isInActiveInterventionPhase: Bool { state == .activeStack || state == .washout }
}

public struct EquippedTwinCosmetics: Sendable, Hashable {
    public var species: CritterSpeciesId
    public var unlockedGearMask: Int64
    public var pinnedHeadOverride: TwinPropId?
    public var pinnedMountOverride: TwinPropId?
    public var finishTierByGear: [TwinPropId: Int]

    public init(species: CritterSpeciesId = .starterGoose, unlockedGearMask: Int64 = 0, pinnedHeadOverride: TwinPropId? = nil,
                pinnedMountOverride: TwinPropId? = nil, finishTierByGear: [TwinPropId: Int] = [:]) {
        self.species = species
        self.unlockedGearMask = unlockedGearMask
        self.pinnedHeadOverride = pinnedHeadOverride
        self.pinnedMountOverride = pinnedMountOverride
        self.finishTierByGear = finishTierByGear
    }

    public func isUnlocked(_ prop: TwinPropId) -> Bool { unlockedGearMask & prop.bitMask != 0 }
}

extension GooseTwinPersistedState {
    func toEquippedCosmetics() -> EquippedTwinCosmetics {
        EquippedTwinCosmetics(species: species, unlockedGearMask: unlockedGearMask, pinnedHeadOverride: pinnedHeadOverride,
                              pinnedMountOverride: pinnedMountOverride)
    }
}

/// Immutable input snapshot assembled from already-loaded Today state. The init checks the Kotlin `init` invariants;
/// a field edited afterwards is not re-checked (Kotlin `copy` would re-check), so build edited snapshots through `init`.
public struct GooseTwinSignalSnapshot: Sendable, Hashable {
    public var monotonicElapsedMs: Int64
    public var wallEpochSec: Int64
    public var civilDateIso: String
    public var localMinuteOfDay: Int
    public var plannedBedtimeMinuteOfDay: Int
    public var habitualMidsleepMinuteOfDay: Int?
    public var inSleepWindow: Bool

    // Recovery & wear
    public var wearStatus: TwinWearStatus
    public var chargePct: Double?
    public var recoveryTier: TwinRecoveryTier?
    public var hrvRmssdMs: Double?
    public var hrvBaseline7dMs: Double?
    public var restingHrBpm: Int?
    public var rhrBaseline7dBpm: Double?
    public var sleepPerfPct: Double?
    public var sleepMinutes: Double?
    public var dayStrain: Double?
    public var feverFlagged: Bool

    // Live cardiac & breathwork
    public var liveBpm: Int?
    /// Where zone 4 starts, from the core's zones. nil without zones: the goose then makes no zone judgement.
    public var z4ThresholdBpm: Int?
    public var activeWorkoutModality: TwinModality?
    public var activeWorkoutZone: Int?
    public var breathPacerActive: Bool
    public var lastBreathCompletedEpochSec: Int64?

    // Pharmacokinetics & nutrition
    public var caffeineActiveNowMg: Double
    public var caffeineAtBedtimeMg: Double
    public var caffeineDepotAtBedtimeMg: Double
    public var caffeineClearByEpochSec: Int64?
    public var ethanolActiveDuringSleep: Bool
    public var lastMealEpochSec: Int64?
    public var lastMealKcal: Int?
    public var rhrNadirOffsetHours: Double?

    // Rest, modalities, lab & coach
    public var restModeActive: Bool
    public var sailingActiveNow: Bool
    public var verifiedTodayModalities: Set<TwinModality>
    public var sailingTackCountToday: Int
    public var sailingAcwr: Double?
    public var activeTrial: TwinTrialContext?
    public var latestFalsifiedTrialId: String?
    public var hasUnseenCoachCue: Bool
    public var voiceRegister: TwinVoiceRegister
    public var honkTapImpulseId: Int64

    // Evolution & wardrobe
    public var activeLineage: SpeciationLineage
    public var activeStage: Int
    public var chimeraSecondary: SpeciationLineage?
    public var cosmetics: EquippedTwinCosmetics

    public init(monotonicElapsedMs: Int64, wallEpochSec: Int64, civilDateIso: String, localMinuteOfDay: Int,
                plannedBedtimeMinuteOfDay: Int = 1380, habitualMidsleepMinuteOfDay: Int? = nil, inSleepWindow: Bool = false,
                wearStatus: TwinWearStatus = .scored, chargePct: Double? = nil, recoveryTier: TwinRecoveryTier? = nil,
                hrvRmssdMs: Double? = nil, hrvBaseline7dMs: Double? = nil, restingHrBpm: Int? = nil, rhrBaseline7dBpm: Double? = nil,
                sleepPerfPct: Double? = nil, sleepMinutes: Double? = nil, dayStrain: Double? = nil, feverFlagged: Bool = false,
                liveBpm: Int? = nil, z4ThresholdBpm: Int? = nil, activeWorkoutModality: TwinModality? = nil,
                activeWorkoutZone: Int? = nil, breathPacerActive: Bool = false, lastBreathCompletedEpochSec: Int64? = nil,
                caffeineActiveNowMg: Double = 0.0, caffeineAtBedtimeMg: Double = 0.0, caffeineDepotAtBedtimeMg: Double = 0.0,
                caffeineClearByEpochSec: Int64? = nil, ethanolActiveDuringSleep: Bool = false, lastMealEpochSec: Int64? = nil,
                lastMealKcal: Int? = nil, rhrNadirOffsetHours: Double? = nil, restModeActive: Bool = false,
                sailingActiveNow: Bool = false, verifiedTodayModalities: Set<TwinModality> = [], sailingTackCountToday: Int = 0,
                sailingAcwr: Double? = nil, activeTrial: TwinTrialContext? = nil, latestFalsifiedTrialId: String? = nil,
                hasUnseenCoachCue: Bool = false, voiceRegister: TwinVoiceRegister = .tars70Default, honkTapImpulseId: Int64 = 0,
                activeLineage: SpeciationLineage = .zenLotus, activeStage: Int = 3, chimeraSecondary: SpeciationLineage? = nil,
                cosmetics: EquippedTwinCosmetics = EquippedTwinCosmetics()) throws {
        try pkRequire((0...1439).contains(localMinuteOfDay), "localMinuteOfDay out of range: \(localMinuteOfDay)")
        try pkRequire((0...1439).contains(plannedBedtimeMinuteOfDay),
                      "plannedBedtimeMinuteOfDay out of range: \(plannedBedtimeMinuteOfDay)")
        if let z4ThresholdBpm {
            try pkRequire((90...220).contains(z4ThresholdBpm), "z4ThresholdBpm out of physiological bounds: \(z4ThresholdBpm)")
        }
        try pkRequire(caffeineActiveNowMg.isFinite && caffeineActiveNowMg >= 0.0,
                      "caffeineActiveNowMg must be finite and non-negative: \(caffeineActiveNowMg)")
        try pkRequire(caffeineAtBedtimeMg.isFinite && caffeineAtBedtimeMg >= 0.0,
                      "caffeineAtBedtimeMg must be finite and non-negative: \(caffeineAtBedtimeMg)")
        try pkRequire(caffeineDepotAtBedtimeMg.isFinite && caffeineDepotAtBedtimeMg >= 0.0,
                      "caffeineDepotAtBedtimeMg must be finite and non-negative: \(caffeineDepotAtBedtimeMg)")
        self.monotonicElapsedMs = monotonicElapsedMs
        self.wallEpochSec = wallEpochSec
        self.civilDateIso = civilDateIso
        self.localMinuteOfDay = localMinuteOfDay
        self.plannedBedtimeMinuteOfDay = plannedBedtimeMinuteOfDay
        self.habitualMidsleepMinuteOfDay = habitualMidsleepMinuteOfDay
        self.inSleepWindow = inSleepWindow
        self.wearStatus = wearStatus
        self.chargePct = chargePct
        self.recoveryTier = recoveryTier
        self.hrvRmssdMs = hrvRmssdMs
        self.hrvBaseline7dMs = hrvBaseline7dMs
        self.restingHrBpm = restingHrBpm
        self.rhrBaseline7dBpm = rhrBaseline7dBpm
        self.sleepPerfPct = sleepPerfPct
        self.sleepMinutes = sleepMinutes
        self.dayStrain = dayStrain
        self.feverFlagged = feverFlagged
        self.liveBpm = liveBpm
        self.z4ThresholdBpm = z4ThresholdBpm
        self.activeWorkoutModality = activeWorkoutModality
        self.activeWorkoutZone = activeWorkoutZone
        self.breathPacerActive = breathPacerActive
        self.lastBreathCompletedEpochSec = lastBreathCompletedEpochSec
        self.caffeineActiveNowMg = caffeineActiveNowMg
        self.caffeineAtBedtimeMg = caffeineAtBedtimeMg
        self.caffeineDepotAtBedtimeMg = caffeineDepotAtBedtimeMg
        self.caffeineClearByEpochSec = caffeineClearByEpochSec
        self.ethanolActiveDuringSleep = ethanolActiveDuringSleep
        self.lastMealEpochSec = lastMealEpochSec
        self.lastMealKcal = lastMealKcal
        self.rhrNadirOffsetHours = rhrNadirOffsetHours
        self.restModeActive = restModeActive
        self.sailingActiveNow = sailingActiveNow
        self.verifiedTodayModalities = verifiedTodayModalities
        self.sailingTackCountToday = sailingTackCountToday
        self.sailingAcwr = sailingAcwr
        self.activeTrial = activeTrial
        self.latestFalsifiedTrialId = latestFalsifiedTrialId
        self.hasUnseenCoachCue = hasUnseenCoachCue
        self.voiceRegister = voiceRegister
        self.honkTapImpulseId = honkTapImpulseId
        self.activeLineage = activeLineage
        self.activeStage = activeStage
        self.chimeraSecondary = chimeraSecondary
        self.cosmetics = cosmetics
    }
}

/// Deterministic output of `GooseTwinStateMachine` for renderers and audio. Like a Kotlin data-class `copy`, editing
/// `sockets` or `eyeOverlay` later leaves `stackedProps` and `offWristSignLabel` as they were.
public struct TwinRenderPlan: Sendable, Hashable {
    public static let offWristSignpostLabel = "[ GONE HONKIN' ]"

    public var state: TwinStateId
    public var species: CritterSpeciesId
    public var loop: CoreLoopId
    public var backdrop: TwinBackdropId
    public var framePeriodMs: Int64
    /// Kotlin iterates an `EnumMap`; iterate `SocketSlot.allCases` when draw order matters.
    public var sockets: [SocketSlot: TwinPropId]
    public var eyeOverlay: TwinPropId?
    public var stackedProps: Set<TwinPropId>
    public var signalAccent: TwinSignalAccentRole
    public var detectedConfounderToFlag: ConfounderType?
    public var hasConfounderStack: Bool
    public var piezoCueOnTransition: PiezoCueId?
    public var honkBurstActive: Bool
    public var offWristSignLabel: String?

    public init(state: TwinStateId, species: CritterSpeciesId, loop: CoreLoopId, backdrop: TwinBackdropId, framePeriodMs: Int64,
                sockets: [SocketSlot: TwinPropId], eyeOverlay: TwinPropId? = nil, stackedProps: Set<TwinPropId>? = nil,
                signalAccent: TwinSignalAccentRole, detectedConfounderToFlag: ConfounderType?, hasConfounderStack: Bool,
                piezoCueOnTransition: PiezoCueId?, honkBurstActive: Bool = false, offWristSignLabel: String?? = nil) {
        self.state = state
        self.species = species
        self.loop = loop
        self.backdrop = backdrop
        self.framePeriodMs = framePeriodMs
        self.sockets = sockets
        self.eyeOverlay = eyeOverlay
        self.stackedProps = stackedProps ?? Set(sockets.values).union(eyeOverlay.map { [$0] } ?? [])
        self.signalAccent = signalAccent
        self.detectedConfounderToFlag = detectedConfounderToFlag
        self.hasConfounderStack = hasConfounderStack
        self.piezoCueOnTransition = piezoCueOnTransition
        self.honkBurstActive = honkBurstActive
        self.offWristSignLabel = offWristSignLabel ?? (state == .offWrist ? Self.offWristSignpostLabel : nil)
    }
}

public enum QuipPortal: String, Sendable, Hashable, CaseIterable {
    case none = "NONE", recoveryDetail = "RECOVERY_DETAIL", sleepDetail = "SLEEP_DETAIL", strainDetail = "STRAIN_DETAIL",
         pkBodyLoad = "PK_BODY_LOAD", foodEnergy = "FOOD_ENERGY", nof1Lab = "NOF1_LAB", flagTrialConfounder = "FLAG_TRIAL_CONFOUNDER",
         sailingTelemetry = "SAILING_TELEMETRY", privateCoach = "PRIVATE_COACH"
}

struct TwinQuip: Sendable, Hashable {
    var text: String
    var portal: QuipPortal
    var portalBadgeLabel: String?
    var actionableConfounder: ConfounderType?

    init(_ text: String, _ portal: QuipPortal, _ portalBadgeLabel: String?, actionableConfounder: ConfounderType? = nil) {
        self.text = text
        self.portal = portal
        self.portalBadgeLabel = portalBadgeLabel
        self.actionableConfounder = actionableConfounder
    }
}
