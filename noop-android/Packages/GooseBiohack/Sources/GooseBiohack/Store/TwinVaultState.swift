import Foundation

// `goose_twin_state` payload: `GooseTwinPersistedState` (`biohack-core` `twin/GooseTwinModels.kt`) and its fail-closed
// `GooseTwinStateJsonCodec` (`BiohackStore.kt`). Only the enum facts the codec reads are ported here; the twin engine
// itself lands in its own slice.

public enum SocketSlot: String, Sendable, Hashable, CaseIterable {
    case head = "HEAD", beak = "BEAK", back = "BACK", feet = "FEET", mount = "MOUNT", aura = "AURA"
}

public enum TwinPropId: String, Sendable, Hashable, CaseIterable, Codable {
    case captainsHat = "CAPTAINS_HAT", tackingDinghyMount = "TACKING_DINGHY_MOUNT", seaSprayAura = "SEA_SPRAY_AURA",
         carbonRunningShoes = "CARBON_RUNNING_SHOES", terrySweatband = "TERRY_SWEATBAND", speedLinesAura = "SPEED_LINES_AURA",
         pixelRoadBicycle = "PIXEL_ROAD_BICYCLE", triAeroHelmet = "TRI_AERO_HELMET", draftingTuckCape = "DRAFTING_TUCK_CAPE",
         tinyKettlebell = "TINY_KETTLEBELL", chalkClapAura = "CHALK_CLAP_AURA", knittedBayerBlanket = "KNITTED_BAYER_BLANKET",
         campfireChair = "CAMPFIRE_CHAIR", sleepCap = "SLEEP_CAP", labGoggles = "LAB_GOGGLES", mokaEspressoPot = "MOKA_ESPRESSO_POT",
         miningHeadlamp0142 = "MINING_HEADLAMP_0142", tinfoilNootropicCrown = "TINFOIL_NOOTROPIC_CROWN",
         coachPeekBubble = "COACH_PEEK_BUBBLE", sourdoughLoaf = "SOURDOUGH_LOAF", occamsRazorCrest = "OCCAMS_RAZOR_CREST",
         polarizedYachtShades = "POLARIZED_YACHT_SHADES"

    /// Kotlin `bitIndex` is the declaration ordinal.
    public var bitIndex: Int { Self.allCases.firstIndex(of: self) ?? 0 }
    public var bitMask: Int64 { Int64(1) << Int64(bitIndex) }

    public var primarySocket: SocketSlot {
        switch self {
        case .captainsHat, .terrySweatband, .triAeroHelmet, .sleepCap, .labGoggles, .miningHeadlamp0142, .tinfoilNootropicCrown,
             .polarizedYachtShades: .head
        case .tackingDinghyMount, .pixelRoadBicycle, .campfireChair: .mount
        case .seaSprayAura, .speedLinesAura, .chalkClapAura, .coachPeekBubble: .aura
        case .carbonRunningShoes: .feet
        case .draftingTuckCape, .knittedBayerBlanket, .occamsRazorCrest: .back
        case .tinyKettlebell, .mokaEspressoPot, .sourdoughLoaf: .beak
        }
    }

    public var isEyeBridgeOverlay: Bool { self == .labGoggles || self == .polarizedYachtShades }
}

public enum CritterSpeciesId: String, Sendable, Hashable, CaseIterable {
    case starterGoose = "STARTER_GOOSE", perthBlackSwanSsr = "PERTH_BLACK_SWAN_SSR", rottnestQuokka = "ROTTNEST_QUOKKA",
         capybara = "CAPYBARA", shiba = "SHIBA", littlePenguin = "LITTLE_PENGUIN", lilypadFrog = "LILYPAD_FROG"
}

public enum SpeciationLineage: String, Sendable, Hashable, CaseIterable {
    case aeroSwan = "AERO_SWAN", zenLotus = "ZEN_LOTUS", madLab = "MAD_LAB", admiralPetrel = "ADMIRAL_PETREL",
         nocturnalGremlin = "NOCTURNAL_GREMLIN"
}

public enum TwinVoiceRegister: String, Sendable, Hashable, CaseIterable {
    case tars70Default = "TARS_70_DEFAULT", commander = "COMMANDER", guardian = "GUARDIAN", braunInstrument0 = "BRAUN_INSTRUMENT_0",
         cobraChicken100 = "COBRA_CHICKEN_100"
}

/// Compact twin persistence payload stored in `goose_twin_state` (zero PII, zero raw vitals).
public struct GooseTwinPersistedState: Sendable, Hashable {
    public static let currentSchemaVersion = 1
    public static let defaultVaultSeedHex = "9e3779b97f4a7c15"

    public let schemaVersion: Int
    public let vaultSeedHex: String
    public let genesisReplayedAtEpochSec: Int64
    public let lastEvaluatedDayIso: String?
    public let lifetimeXp: Int64
    public let level: Int
    public let activeLineage: SpeciationLineage
    public let activeStage: Int
    public let chimeraSecondary: SpeciationLineage?
    public let unlockedGearMask: Int64
    public let unlockedSpecimensMask: Int
    public let species: CritterSpeciesId
    public let pinnedHeadOverride: TwinPropId?
    public let pinnedMountOverride: TwinPropId?
    public let voiceRegister: TwinVoiceRegister
    public let updatedEpochSec: Int64

    public init(schemaVersion: Int = currentSchemaVersion, vaultSeedHex: String = defaultVaultSeedHex, genesisReplayedAtEpochSec: Int64 = 0,
                lastEvaluatedDayIso: String? = nil, lifetimeXp: Int64 = 0, level: Int = 1, activeLineage: SpeciationLineage = .zenLotus,
                activeStage: Int = 1, chimeraSecondary: SpeciationLineage? = nil, unlockedGearMask: Int64 = TwinPropId.coachPeekBubble.bitMask,
                unlockedSpecimensMask: Int = 0, species: CritterSpeciesId = .starterGoose, pinnedHeadOverride: TwinPropId? = nil,
                pinnedMountOverride: TwinPropId? = nil, voiceRegister: TwinVoiceRegister = .tars70Default, updatedEpochSec: Int64 = 0) throws {
        try pkRequire(schemaVersion >= 1, "schemaVersion must be >= 1")
        try pkRequire(lifetimeXp >= 0, "lifetimeXp must be non-negative")
        try pkRequire((1...200).contains(level), "level must be in 1..200")
        try pkRequire((1...4).contains(activeStage), "activeStage must be in 1..4")
        try pkRequireKotlinInt(schemaVersion, unlockedSpecimensMask)
        self.schemaVersion = schemaVersion
        self.vaultSeedHex = vaultSeedHex
        self.genesisReplayedAtEpochSec = genesisReplayedAtEpochSec
        self.lastEvaluatedDayIso = lastEvaluatedDayIso
        self.lifetimeXp = lifetimeXp
        self.level = level
        self.activeLineage = activeLineage
        self.activeStage = activeStage
        self.chimeraSecondary = chimeraSecondary
        self.unlockedGearMask = unlockedGearMask
        self.unlockedSpecimensMask = unlockedSpecimensMask
        self.species = species
        self.pinnedHeadOverride = pinnedHeadOverride
        self.pinnedMountOverride = pinnedMountOverride
        self.voiceRegister = voiceRegister
        self.updatedEpochSec = updatedEpochSec
    }

    /// Kotlin `GooseTwinPersistedState()`; the defaults satisfy every invariant, so no check is needed.
    public static let defaults = GooseTwinPersistedState(defaultsOnly: ())

    private init(defaultsOnly: Void) {
        schemaVersion = Self.currentSchemaVersion
        vaultSeedHex = Self.defaultVaultSeedHex
        genesisReplayedAtEpochSec = 0
        lastEvaluatedDayIso = nil
        lifetimeXp = 0
        level = 1
        activeLineage = .zenLotus
        activeStage = 1
        chimeraSecondary = nil
        unlockedGearMask = TwinPropId.coachPeekBubble.bitMask
        unlockedSpecimensMask = 0
        species = .starterGoose
        pinnedHeadOverride = nil
        pinnedMountOverride = nil
        voiceRegister = .tars70Default
        updatedEpochSec = 0
    }

    public func isUnlocked(_ prop: TwinPropId) -> Bool { unlockedGearMask & prop.bitMask != 0 }
}

/// Fail-closed codec for `goose_twin_state`: a corrupt or unknown payload decodes to `nil`, never throws.
enum GooseTwinStateJsonCodec {
    static func encode(_ state: GooseTwinPersistedState) throws -> String {
        var o = OrgJsonObject()
        o.put("v", state.schemaVersion)
        o.put("seedHex", state.vaultSeedHex)
        o.put("genesisSec", state.genesisReplayedAtEpochSec)
        if let day = state.lastEvaluatedDayIso { o.put("lastEvalDay", day) }
        o.put("xp", state.lifetimeXp)
        o.put("lv", state.level)
        o.put("lin", state.activeLineage.rawValue)
        o.put("stg", state.activeStage)
        if let chim = state.chimeraSecondary { o.put("chim", chim.rawValue) }
        let hex = String(UInt64(bitPattern: state.unlockedGearMask), radix: 16)
        o.put("gearMaskHex", String(repeating: "0", count: max(0, 16 - hex.count)) + hex)
        o.put("specMask", state.unlockedSpecimensMask)
        o.put("species", state.species.rawValue)
        if let pin = state.pinnedHeadOverride { o.put("headPin", pin.rawValue) }
        if let pin = state.pinnedMountOverride { o.put("mountPin", pin.rawValue) }
        o.put("voice", state.voiceRegister.rawValue)
        o.put("updatedSec", state.updatedEpochSec)
        return try o.toString()
    }

    static func decodeOrNull(_ rawJson: String) -> GooseTwinPersistedState? {
        if rawJson.isKotlinBlank { return nil }
        guard let o = try? OrgJson.parseObject(rawJson) else { return nil }
        let version = o.optInt("v", GooseTwinPersistedState.currentSchemaVersion)
        if version < 1 { return nil }
        let seedRaw = o.optString("seedHex", GooseTwinPersistedState.defaultVaultSeedHex)
        let seedHex = seedRaw.isKotlinBlank ? GooseTwinPersistedState.defaultVaultSeedHex : seedRaw
        let lastEvalDay = (o.has("lastEvalDay") && !o.isNull("lastEvalDay")) ? Optional(o.optString("lastEvalDay")).flatMap { $0.isKotlinBlank ? nil : $0 } : nil
        let chimera = (o.has("chim") && !o.isNull("chim")) ? SpeciationLineage(rawValue: o.optString("chim", "")) : nil
        let maskHex = o.optString("gearMaskHex", "")
        let gearMask: Int64
        if !maskHex.isKotlinBlank {
            // Java `Long.parseUnsignedLong(hex, 16)`; a malformed mask fails the whole decode, as the Kotlin `catch` does.
            guard !maskHex.hasPrefix("-"), let parsed = UInt64(maskHex, radix: 16) else { return nil }
            gearMask = Int64(bitPattern: parsed)
        } else {
            gearMask = TwinPropId.coachPeekBubble.bitMask
        }
        let headPin = (o.has("headPin") && !o.isNull("headPin"))
            ? TwinPropId(rawValue: o.optString("headPin", "")).flatMap { $0.primarySocket == .head && !$0.isEyeBridgeOverlay ? $0 : nil } : nil
        let mountPin = (o.has("mountPin") && !o.isNull("mountPin"))
            ? TwinPropId(rawValue: o.optString("mountPin", "")).flatMap { $0.primarySocket == .mount ? $0 : nil } : nil
        return try? GooseTwinPersistedState(
            schemaVersion: version,
            vaultSeedHex: seedHex,
            genesisReplayedAtEpochSec: o.optLong("genesisSec", 0).coerceAtLeast(0),
            lastEvaluatedDayIso: lastEvalDay,
            lifetimeXp: o.optLong("xp", 0).coerceAtLeast(0),
            level: min(max(o.optInt("lv", 1), 1), 200),
            activeLineage: SpeciationLineage(rawValue: o.optString("lin", "")) ?? .zenLotus,
            activeStage: min(max(o.optInt("stg", 1), 1), 4),
            chimeraSecondary: chimera,
            unlockedGearMask: gearMask,
            unlockedSpecimensMask: o.optInt("specMask", 0),
            species: CritterSpeciesId(rawValue: o.optString("species", "")) ?? .starterGoose,
            pinnedHeadOverride: headPin,
            pinnedMountOverride: mountPin,
            voiceRegister: TwinVoiceRegister(rawValue: o.optString("voice", "")) ?? .tars70Default,
            updatedEpochSec: o.optLong("updatedSec", 0).coerceAtLeast(0))
    }

    static func decodeOrDefault(_ rawJson: String?) -> GooseTwinPersistedState {
        rawJson.flatMap(decodeOrNull) ?? GooseTwinPersistedState.defaults
    }
}
