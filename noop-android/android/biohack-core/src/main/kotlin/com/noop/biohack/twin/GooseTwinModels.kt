package com.noop.biohack.twin

import com.noop.biohack.ConfounderType
import com.noop.biohack.ProtocolState

/**
 * Mirrors recovery/wear readiness states without importing `:app` UI types.
 * Pure JVM value contract for [GooseTwinStateMachine].
 */
enum class TwinWearStatus {
    SCORED,
    SETTLING,
    WARMING_UP,
    OFF_WRIST,
    UNSCORED_OTHER,
}

enum class TwinRecoveryTier {
    HIGH,
    MEDIUM,
    LOW,
    CALIBRATING,
}

enum class TwinModality {
    SAILING,
    RUNNING,
    CYCLING,
    TRIATHLON,
    STRENGTH,
    BREATHWORK,
    OTHER_AEROBIC,
}

/**
 * Canonical 9 physiological twin states ordered along the `P0..P8` priority ladder.
 * Higher priority (`priority` closer to 0) preempts lower priority immediately;
 * relaxation to a lower priority waits for [minDwellMs] to eliminate visual flicker.
 */
enum class TwinStateId(
    val priority: Int,
    val minDwellMs: Long,
) {
    OFF_WRIST(priority = 0, minDwellMs = 10_000L),
    Z4_Z5_SPRINT(priority = 1, minDwellMs = 20_000L),
    BREATHWORK_FLOAT(priority = 2, minDwellMs = 15_000L),
    SAILING_REGATTA(priority = 3, minDwellMs = 30_000L),
    BATEMAN_WIRED_EYE(priority = 4, minDwellMs = 60_000L),
    SLEEP_LOAF(priority = 5, minDwellMs = 60_000L),
    POST_MEAL_PECK_GULP(priority = 6, minDwellMs = 300_000L),
    CAFFEINE_PEAK(priority = 7, minDwellMs = 30_000L),
    IDLE_PERCH(priority = 8, minDwellMs = 30_000L),
}

/**
 * Exact 9 sprite-sheet character animation loops on the `40x40` Braun porthole grid.
 * `defaultFramePeriodMs == 0L` denotes a halted hardware ticker (0 Choreographer wakeups).
 */
enum class CoreLoopId(
    val defaultFramePeriodMs: Long,
    val frameCount: Int,
) {
    IDLE_PERCH(defaultFramePeriodMs = 0L, frameCount = 4),
    WADDLE(defaultFramePeriodMs = 200L, frameCount = 4),
    Z4_Z5_SPRINT(defaultFramePeriodMs = 125L, frameCount = 4),
    POST_MEAL_PECK_GULP(defaultFramePeriodMs = 200L, frameCount = 4),
    SLEEP_LOAF(defaultFramePeriodMs = 400L, frameCount = 4),
    BATEMAN_WIRED_EYE(defaultFramePeriodMs = 200L, frameCount = 4),
    BREATHWORK_FLOAT(defaultFramePeriodMs = 250L, frameCount = 4),
    HONK_JUMP(defaultFramePeriodMs = 125L, frameCount = 6),
    OFF_WRIST_SIGNPOST(defaultFramePeriodMs = 0L, frameCount = 1),
}

/** Exact 5 pre-baked `96x96` Bayer porthole backdrops. */
enum class TwinBackdropId {
    DAWN_COVE,
    DAY_COVE,
    DUSK_COVE,
    NIGHT_CAMPFIRE_COVE,
    OPEN_WATER_REGATTA,
}

/** Exact 6 Chroma-Socket anatomical attachment anchors on each `40x40` sprite cell. */
enum class SocketSlot(val bitSlotIndex: Int) {
    HEAD(0),
    BEAK(1),
    BACK(2),
    FEET(3),
    MOUNT(4),
    AURA(5),
}

/**
 * Complete 22-entry activity-unlocked gear, mount, prop, and aura catalog (`0%` P2W, `100%` earned).
 * Items with [isEyeBridgeOverlay] attach to the derived `HEAD + (1, +2)` eye bridge so they stack
 * orthogonally with crown headgear (e.g., `MINING_HEADLAMP_0142` + `LAB_GOGGLES` + `MOKA_ESPRESSO_POT`).
 */
enum class TwinPropId(
    val bitIndex: Int,
    val primarySocket: SocketSlot,
    val modalityAffinity: TwinModality?,
    val isEyeBridgeOverlay: Boolean = false,
) {
    // Sailing (4)
    CAPTAINS_HAT(0, SocketSlot.HEAD, TwinModality.SAILING),
    TACKING_DINGHY_MOUNT(1, SocketSlot.MOUNT, TwinModality.SAILING),
    SEA_SPRAY_AURA(2, SocketSlot.AURA, TwinModality.SAILING),

    // Running (3)
    CARBON_RUNNING_SHOES(3, SocketSlot.FEET, TwinModality.RUNNING),
    TERRY_SWEATBAND(4, SocketSlot.HEAD, TwinModality.RUNNING),
    SPEED_LINES_AURA(5, SocketSlot.AURA, TwinModality.RUNNING),

    // Cycling / Triathlon (3)
    PIXEL_ROAD_BICYCLE(6, SocketSlot.MOUNT, TwinModality.CYCLING),
    TRI_AERO_HELMET(7, SocketSlot.HEAD, TwinModality.TRIATHLON),
    DRAFTING_TUCK_CAPE(8, SocketSlot.BACK, TwinModality.CYCLING),

    // Strength / Hevy (2)
    TINY_KETTLEBELL(9, SocketSlot.BEAK, TwinModality.STRENGTH),
    CHALK_CLAP_AURA(10, SocketSlot.AURA, TwinModality.STRENGTH),

    // Sleep / Rest (3)
    KNITTED_BAYER_BLANKET(11, SocketSlot.BACK, null),
    CAMPFIRE_CHAIR(12, SocketSlot.MOUNT, null),
    SLEEP_CAP(13, SocketSlot.HEAD, null),

    // N-of-1 / PK / Coach / Nutrition (6)
    LAB_GOGGLES(14, SocketSlot.HEAD, null, isEyeBridgeOverlay = true),
    MOKA_ESPRESSO_POT(15, SocketSlot.BEAK, null),
    MINING_HEADLAMP_0142(16, SocketSlot.HEAD, null),
    TINFOIL_NOOTROPIC_CROWN(17, SocketSlot.HEAD, null),
    COACH_PEEK_BUBBLE(18, SocketSlot.AURA, null),
    SOURDOUGH_LOAF(19, SocketSlot.BEAK, null),

    // Epistemic & Maritime Prestige (2)
    OCCAMS_RAZOR_CREST(20, SocketSlot.BACK, null),
    POLARIZED_YACHT_SHADES(21, SocketSlot.HEAD, TwinModality.SAILING, isEyeBridgeOverlay = true),
    ;

    val bitMask: Long get() = 1L shl bitIndex
}

enum class CritterSpeciesId(val wireCode: Int) {
    STARTER_GOOSE(0),
    PERTH_BLACK_SWAN_SSR(1),
    ROTTNEST_QUOKKA(2),
    CAPYBARA(3),
    SHIBA(4),
    LITTLE_PENGUIN(5),
    LILYPAD_FROG(6),
}

enum class SpeciationLineage(val index: Int) {
    AERO_SWAN(0),
    ZEN_LOTUS(1),
    MAD_LAB(2),
    ADMIRAL_PETREL(3),
    NOCTURNAL_GREMLIN(4),
}

enum class PiezoCueId {
    CLASSIC_HONK,
    ESPRESSO_DOUBLE_HONK,
    SLEEPY_LOAF_MURMUR,
    LEVEL_UP_UNLOCK_CHIRP,
    GACHAPON_CRANK_CLICK,
    OFF_WRIST_SAD_HONK,
}

enum class TwinSignalAccentRole {
    NONE_COPPER_ONLY,
    RECOVERY_TIER,
    LAB_MINT,
    STRAIN_COBALT,
    SLEEP_SLATE,
    WARNING_AMBER,
}

enum class TwinVoiceRegister {
    TARS_70_DEFAULT,
    COMMANDER,
    GUARDIAN,
    BRAUN_INSTRUMENT_0,
    COBRA_CHICKEN_100,
}

data class TwinTrialContext(
    val trialId: String,
    val compoundName: String,
    val state: ProtocolState,
    val activeDayNumber: Int,
    val loggedConfoundersToday: Set<ConfounderType> = emptySet(),
) {
    /** True strictly during active dosing or washout phases when trial goggles & confounder guards apply. */
    val isInActiveInterventionPhase: Boolean
        get() = state == ProtocolState.ACTIVE_STACK || state == ProtocolState.WASHOUT
}

data class EquippedTwinCosmetics(
    val species: CritterSpeciesId = CritterSpeciesId.STARTER_GOOSE,
    val unlockedGearMask: Long = 0L,
    val pinnedHeadOverride: TwinPropId? = null,
    val pinnedMountOverride: TwinPropId? = null,
    val finishTierByGear: Map<TwinPropId, Int> = emptyMap(),
) {
    fun isUnlocked(prop: TwinPropId): Boolean = (unlockedGearMask and prop.bitMask) != 0L
}

/**
 * Pure immutable input snapshot assembled from already-loaded Today state.
 * Zero Android, Compose, SQLite, JNI, or network dependencies.
 */
data class GooseTwinSignalSnapshot(
    val monotonicElapsedMs: Long,
    val wallEpochSec: Long,
    val civilDateIso: String,
    val localMinuteOfDay: Int,
    val plannedBedtimeMinuteOfDay: Int = 1380,
    val habitualMidsleepMinuteOfDay: Int? = null,
    val inSleepWindow: Boolean = false,

    // Recovery & Wear
    val wearStatus: TwinWearStatus = TwinWearStatus.SCORED,
    val chargePct: Double? = null,
    val recoveryTier: TwinRecoveryTier? = null,
    val hrvRmssdMs: Double? = null,
    val hrvBaseline7dMs: Double? = null,
    val restingHrBpm: Int? = null,
    val rhrBaseline7dBpm: Double? = null,
    val sleepPerfPct: Double? = null,
    val sleepMinutes: Double? = null,
    val dayStrain: Double? = null,
    val feverFlagged: Boolean = false,

    // Live Cardiac & Breathwork
    val liveBpm: Int? = null,
    /** Where zone 4 starts, from the core's zones. Null without zones: the goose then makes no zone judgement. */
    val z4ThresholdBpm: Int? = null,
    val activeWorkoutModality: TwinModality? = null,
    val activeWorkoutZone: Int? = null,
    val breathPacerActive: Boolean = false,
    val lastBreathCompletedEpochSec: Long? = null,

    // Pharmacokinetics & Nutrition
    val caffeineActiveNowMg: Double = 0.0,
    val caffeineAtBedtimeMg: Double = 0.0,
    val caffeineDepotAtBedtimeMg: Double = 0.0,
    val caffeineClearByEpochSec: Long? = null,
    val ethanolActiveDuringSleep: Boolean = false,
    val lastMealEpochSec: Long? = null,
    val lastMealKcal: Int? = null,
    val rhrNadirOffsetHours: Double? = null,

    // Rest, Modalities, Lab & Coach
    val restModeActive: Boolean = false,
    val sailingActiveNow: Boolean = false,
    val verifiedTodayModalities: Set<TwinModality> = emptySet(),
    val sailingTackCountToday: Int = 0,
    val sailingAcwr: Double? = null,
    val activeTrial: TwinTrialContext? = null,
    val latestFalsifiedTrialId: String? = null,
    val hasUnseenCoachCue: Boolean = false,
    val voiceRegister: TwinVoiceRegister = TwinVoiceRegister.TARS_70_DEFAULT,
    val honkTapImpulseId: Long = 0L,

    // Evolution & Wardrobe Context
    val activeLineage: SpeciationLineage = SpeciationLineage.ZEN_LOTUS,
    val activeStage: Int = 3,
    val chimeraSecondary: SpeciationLineage? = null,
    val cosmetics: EquippedTwinCosmetics = EquippedTwinCosmetics(),
) {
    init {
        require(localMinuteOfDay in 0..1439) { "localMinuteOfDay out of range: $localMinuteOfDay" }
        require(plannedBedtimeMinuteOfDay in 0..1439) { "plannedBedtimeMinuteOfDay out of range: $plannedBedtimeMinuteOfDay" }
        require(caffeineActiveNowMg.isFinite() && caffeineActiveNowMg >= 0.0) {
            "caffeineActiveNowMg must be finite and non-negative: $caffeineActiveNowMg"
        }
        require(caffeineAtBedtimeMg.isFinite() && caffeineAtBedtimeMg >= 0.0) {
            "caffeineAtBedtimeMg must be finite and non-negative: $caffeineAtBedtimeMg"
        }
        require(caffeineDepotAtBedtimeMg.isFinite() && caffeineDepotAtBedtimeMg >= 0.0) {
            "caffeineDepotAtBedtimeMg must be finite and non-negative: $caffeineDepotAtBedtimeMg"
        }
    }
}

/**
 * Pure deterministic output emitted by [GooseTwinStateMachine] for downstream renderers and audio.
 */
data class TwinRenderPlan(
    val state: TwinStateId,
    val species: CritterSpeciesId,
    val loop: CoreLoopId,
    val backdrop: TwinBackdropId,
    val framePeriodMs: Long,
    val sockets: Map<SocketSlot, TwinPropId>,
    val eyeOverlay: TwinPropId? = null,
    val stackedProps: Set<TwinPropId> = buildSet {
        addAll(sockets.values)
        if (eyeOverlay != null) add(eyeOverlay)
    },
    val signalAccent: TwinSignalAccentRole,
    val detectedConfounderToFlag: ConfounderType?,
    val hasConfounderStack: Boolean,
    val piezoCueOnTransition: PiezoCueId?,
    val honkBurstActive: Boolean = false,
    val offWristSignLabel: String? = if (state == TwinStateId.OFF_WRIST) OFF_WRIST_SIGNPOST_LABEL else null,
) {
    companion object {
        const val OFF_WRIST_SIGNPOST_LABEL: String = "[ GONE HONKIN' ]"
    }
}

enum class QuipPortal {
    NONE,
    RECOVERY_DETAIL,
    SLEEP_DETAIL,
    STRAIN_DETAIL,
    PK_BODY_LOAD,
    FOOD_ENERGY,
    NOF1_LAB,
    FLAG_TRIAL_CONFOUNDER,
    SAILING_TELEMETRY,
    PRIVATE_COACH,
}

data class TwinQuip(
    val text: String,
    val portal: QuipPortal,
    val portalBadgeLabel: String?,
    val actionableConfounder: ConfounderType? = null,
)

/**
 * Compact additive persistence payload stored in `goose_biohack.sqlite` (`goose_twin_state`, ~584 B JSON).
 * Zero PII, zero raw vitals, zero `noop-core.sqlite` migrations.
 */
data class GooseTwinPersistedState(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val vaultSeedHex: String = DEFAULT_VAULT_SEED_HEX,
    val genesisReplayedAtEpochSec: Long = 0L,
    val lastEvaluatedDayIso: String? = null,
    val lifetimeXp: Long = 0L,
    val level: Int = 1,
    val activeLineage: SpeciationLineage = SpeciationLineage.ZEN_LOTUS,
    val activeStage: Int = 1,
    val chimeraSecondary: SpeciationLineage? = null,
    val unlockedGearMask: Long = TwinPropId.COACH_PEEK_BUBBLE.bitMask,
    val unlockedSpecimensMask: Int = 0,
    val species: CritterSpeciesId = CritterSpeciesId.STARTER_GOOSE,
    val pinnedHeadOverride: TwinPropId? = null,
    val pinnedMountOverride: TwinPropId? = null,
    val voiceRegister: TwinVoiceRegister = TwinVoiceRegister.TARS_70_DEFAULT,
    val updatedEpochSec: Long = 0L,
) {
    init {
        require(schemaVersion >= 1) { "schemaVersion must be >= 1" }
        require(lifetimeXp >= 0L) { "lifetimeXp must be non-negative" }
        require(level in 1..200) { "level must be in 1..200" }
        require(activeStage in 1..4) { "activeStage must be in 1..4" }
    }

    fun isUnlocked(prop: TwinPropId): Boolean = (unlockedGearMask and prop.bitMask) != 0L

    fun toEquippedCosmetics(): EquippedTwinCosmetics = EquippedTwinCosmetics(
        species = species,
        unlockedGearMask = unlockedGearMask,
        pinnedHeadOverride = pinnedHeadOverride,
        pinnedMountOverride = pinnedMountOverride,
    )

    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
        const val DEFAULT_VAULT_SEED_HEX: String = "9e3779b97f4a7c15"
    }
}
