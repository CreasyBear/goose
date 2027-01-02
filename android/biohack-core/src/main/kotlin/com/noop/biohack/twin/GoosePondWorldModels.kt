package com.noop.biohack.twin

/**
 * Canonical 6 shoreline landmark slots around the `192×120` Pocket Pond cove.
 * Pure Kotlin/JVM (`0` Android imports).
 */
enum class PondSlotId(
    val anchorX: Int,
    val anchorY: Int,
    val standX: Float,
    val standY: Float,
    val waterX: Float,
    val waterY: Float,
    val compassLabel: String,
) {
    NORTH_RIDGE(42, 28, 54f, 38f, 72f, 55f, "N · Ridge"),
    NORTHEAST_TERRACE(148, 29, 132f, 39f, 120f, 56f, "NE · Terrace"),
    WEST_BANK(24, 66, 39f, 71f, 58f, 68f, "W · Cove"),
    EAST_CLEARING(166, 66, 149f, 71f, 134f, 68f, "E · Woods"),
    SOUTHWEST_SPIT(44, 99, 59f, 95f, 75f, 83f, "SW · Spit"),
    SOUTH_PIER(108, 95, 108f, 88f, 102f, 75f, "S · Jetty"),
}

/**
 * Six real-data habit landmarks derived purely at read time (`0` tap-farming, `0` DDL migrations).
 */
enum class PondLandmarkId(
    val defaultSlot: PondSlotId,
    val tile: PondLandmarkTile,
    val accentRole: TwinSignalRole,
    val displayName: String,
    val shortLabel: String,
    val portal: QuipPortal,
    val portalBadgeLabel: String,
) {
    MOON_SHRINE(
        defaultSlot = PondSlotId.NORTH_RIDGE,
        tile = PondLandmarkTile.MOON_SHRINE,
        accentRole = TwinSignalRole.SLEEP,
        displayName = "Magnesium Moon-Shrine",
        shortLabel = "Moon-Shrine",
        portal = QuipPortal.SLEEP_DETAIL,
        portalBadgeLabel = "SLEEP ›",
    ),
    ESPRESSO_SHACK(
        defaultSlot = PondSlotId.NORTHEAST_TERRACE,
        tile = PondLandmarkTile.ESPRESSO_SHACK,
        accentRole = TwinSignalRole.COPPER_WARNING,
        displayName = "Braun Espresso Shack",
        shortLabel = "Espresso Shack",
        portal = QuipPortal.PK_BODY_LOAD,
        portalBadgeLabel = "PK CURVE ›",
    ),
    SAILING_PIER(
        defaultSlot = PondSlotId.SOUTH_PIER,
        tile = PondLandmarkTile.SAILING_PIER,
        accentRole = TwinSignalRole.STRAIN,
        displayName = "Fremantle Sailing Pier",
        shortLabel = "Sailing Pier",
        portal = QuipPortal.SAILING_TELEMETRY,
        portalBadgeLabel = "SAILING ›",
    ),
    COZY_CAMPFIRE(
        defaultSlot = PondSlotId.WEST_BANK,
        tile = PondLandmarkTile.COZY_CAMPFIRE,
        accentRole = TwinSignalRole.COPPER_WARNING,
        displayName = "Cozy Campfire & Hammock",
        shortLabel = "Campfire",
        portal = QuipPortal.RECOVERY_DETAIL,
        portalBadgeLabel = "RECOVERY ›",
    ),
    CEDAR_TRACK(
        defaultSlot = PondSlotId.EAST_CLEARING,
        tile = PondLandmarkTile.CEDAR_TRACK,
        accentRole = TwinSignalRole.RECOVERY_LOW,
        displayName = "Cedar Sauna & Track",
        shortLabel = "Cedar Track",
        portal = QuipPortal.STRAIN_DETAIL,
        portalBadgeLabel = "STRAIN ›",
    ),
    LAB_GREENHOUSE(
        defaultSlot = PondSlotId.SOUTHWEST_SPIT,
        tile = PondLandmarkTile.LAB_GREENHOUSE,
        accentRole = TwinSignalRole.LAB_ACTIVE,
        displayName = "N-of-1 Lab Greenhouse",
        shortLabel = "Lab Greenhouse",
        portal = QuipPortal.NOF1_LAB,
        portalBadgeLabel = "LAB ›",
    ),
}

enum class PondBehaviorMode {
    PERCH_IDLE,
    WALK_TO_LANDMARK,
    SWIM_COVE,
    DWELL_AT_LANDMARK,
    NAP_BY_CAMPFIRE,
    STEER_TO_TAP,
    HONK_BURST,
}

enum class PondCameoSpecies {
    NONE,
    PERTH_BLACK_SWAN,
    LILYPAD_FROG,
}

enum class PondEcologyTier {
    REST,
    STEADY,
    HIGH,
}

enum class PondTapTargetKind {
    GOOSE_HONK,
    LANDMARK_SELECT,
    CAMEO_SELECT,
    OPEN_WATER_OR_SHORE,
}

/**
 * Pure off-Main unlock projection inputs assembled from `BiohackStore` + [ActivityUnlockLedger].
 */
data class PondLandmarkUnlockInputs(
    val ledger: UnlockLedgerEvaluation,
    val activeStackCount: Int = 0,
    val trialCount: Int = 0,
    val biomarkerPanelCount: Int = 0,
    val sailingSessionCount: Int = 0,
    val hasCustomCaffeineHalfLife: Boolean = false,
    val auditedVerdictCount: Int = ledger.confirmedTrialCount + ledger.popperNullVerdictCount,
)

/**
 * Read-time projected landmark tier & epistemic plaque (`0` PII, `100%` `C16`-clean).
 */
data class PondLandmarkStatus(
    val id: PondLandmarkId,
    val slot: PondSlotId = id.defaultSlot,
    val tier: Int,
    val isAutoKindled: Boolean = false,
    val metricSummary: String,
    val plaqueCopy: String,
) {
    val isUnlocked: Boolean get() = tier >= 1
}

/**
 * Analytic `O(1)` overnight wildlife visitor resolved via [SplitMix64].
 */
data class PondNocturnalCameo(
    val species: PondCameoSpecies = PondCameoSpecies.NONE,
    val x: Float = 82f,
    val y: Float = 64f,
    val facingDir: Int = -1,
    val fieldNote: String? = null,
    val hasCompanionFrog: Boolean = false,
    val companionFrogX: Float = 64f,
    val companionFrogY: Float = 62f,
)

data class PondFloraPoint(
    val x: Int,
    val y: Int,
    val hasBloom: Boolean = false,
)

sealed interface PondInspectorFocus {
    data object Goose : PondInspectorFocus
    data class Landmark(val id: PondLandmarkId) : PondInspectorFocus
    data object Cameo : PondInspectorFocus
}

data class PondInspectorCard(
    val kicker: String,
    val title: String,
    val subtitle: String,
    val body: String,
    val portal: QuipPortal,
    val portalBadgeLabel: String?,
)

/**
 * Immutable `192×120` Pocket Pond simulation state stepped at `5.0 Hz` (`200 ms`) while visible.
 * Default `(96f, 77f)` matches the exact translated `168dp` porthole keyhole foot anchor `(48+48, 12+65)`.
 */
data class PondWorldState(
    val tick: Int = 0,
    val gooseX: Float = 96f,
    val gooseY: Float = 77f,
    val targetX: Float = 96f,
    val targetY: Float = 77f,
    val facingDir: Int = 1,
    val mode: PondBehaviorMode = PondBehaviorMode.PERCH_IDLE,
    val modeTicksRemaining: Int = 12,
    val activeLoop: CoreLoopId = CoreLoopId.IDLE_PERCH,
    val isSwimming: Boolean = false,
    val nearLandmark: PondLandmarkId? = null,
    val tapRippleX: Float? = null,
    val tapRippleY: Float? = null,
    val tapRippleTicksLeft: Int = 0,
    val dinghyX: Float = 96f,
    val dinghyY: Float = 66f,
    val dinghyDir: Int = 1,
    val cameoSpecies: PondCameoSpecies = PondCameoSpecies.NONE,
    val cameoX: Float = 82f,
    val cameoY: Float = 64f,
    val cameoFacingDir: Int = -1,
    val cameoFieldNote: String? = null,
    val hasCompanionFrog: Boolean = false,
    val companionFrogX: Float = 64f,
    val companionFrogY: Float = 62f,
)

data class PondTapOutcome(
    val state: PondWorldState,
    val targetKind: PondTapTargetKind,
    val focus: PondInspectorFocus,
    val piezoCue: PiezoCueId,
)
